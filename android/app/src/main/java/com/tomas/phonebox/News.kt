package com.tomas.phonebox

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Xml
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.text.HtmlCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Una noticia. `time` = milisegundos Unix (0 = sin fecha). */
data class NewsItem(val title: String, val link: String, val source: String, val host: String, val time: Long, val image: String?)

/**
 * Noticias del widget "news". Las fuentes las define el panel de la PC ({"t":"news_feeds"}); acá se
 * bajan directo de internet (la PC no hace nada). Acepta el RSS/Atom o la página común del sitio:
 * en ese caso busca el feed en sus `<link rel="alternate">` o en `/feed`, `/rss`… Cada fuente se
 * actualiza cada 15 min mientras el widget está en pantalla, y las noticias van apareciendo a medida
 * que llega cada una.
 */
object NewsRepo {
    private const val FRESH_MS = 15 * 60_000L
    private const val RETRY_MS = 2 * 60_000L
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val PER_FEED = 25
    private const val MAX_ITEMS = 120
    private const val MAX_IMAGES = 80
    private const val UA = "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130 Mobile Safari/537.36 Deckito"

    private val _items = MutableStateFlow<List<NewsItem>>(emptyList())
    val items: StateFlow<List<NewsItem>> = _items

    /** Fuentes que todavía no llegaron (para "Cargando…"). */
    private val _pending = MutableStateFlow(0)
    val pending: StateFlow<Int> = _pending

    /** Fuentes que fallaron: url → motivo. */
    private val _errors = MutableStateFlow<Map<String, String>>(emptyMap())
    val errors: StateFlow<Map<String, String>> = _errors

    /** Miniaturas ya bajadas (reducidas), por url. */
    private val _images = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    val images: StateFlow<Map<String, ImageBitmap>> = _images

    /** Cuándo se actualizó por última vez alguna fuente (elapsedRealtime). */
    private val _updated = MutableStateFlow(0L)
    val updated: StateFlow<Long> = _updated

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).addInterceptor(PcNet).build()
    }
    private val pool by lazy { Executors.newFixedThreadPool(3) }
    private val main = Handler(Looper.getMainLooper())

    // Solo se tocan en el hilo principal.
    private var feeds: List<NewsFeed> = emptyList()
    private val byFeed = LinkedHashMap<String, List<NewsItem>>()
    private val lastTry = HashMap<String, Long>()
    private val lastOk = HashMap<String, Long>()
    private val busy = HashSet<String>()
    /** Página común → feed encontrado (para no buscarlo cada vez). */
    private val resolved = HashMap<String, String>()
    private val loadingImages = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Actualiza las fuentes que hagan falta. Hilo principal. `force` = el botón de actualizar. */
    fun refresh(list: List<NewsFeed>, force: Boolean = false) {
        if (list != feeds) {
            feeds = list
            val urls = list.map { it.url }.toSet()
            byFeed.keys.retainAll(urls)
            _errors.update { e -> e.filterKeys { it in urls } }
            publish()
        }
        val now = SystemClock.elapsedRealtime()
        for (f in list) {
            if (f.url in busy) continue
            val ok = lastOk[f.url]
            val tried = lastTry[f.url]
            val stale = when {
                force -> true
                ok != null && now - ok < FRESH_MS -> false
                tried != null && ok != tried && now - tried < RETRY_MS -> false
                else -> true
            }
            if (!stale) continue
            busy += f.url
            lastTry[f.url] = now
            _pending.value = busy.size
            pool.execute {
                val result = runCatching { load(f) }
                main.post {
                    busy -= f.url
                    _pending.value = busy.size
                    if (f !in feeds) return@post
                    result.onSuccess {
                        byFeed[f.url] = it
                        lastOk[f.url] = SystemClock.elapsedRealtime()
                        lastTry[f.url] = lastOk[f.url]!!
                        _errors.update { e -> e - f.url }
                    }.onFailure { e ->
                        _errors.update { m -> m + (f.url to (e.message ?: "no se pudo bajar")) }
                    }
                    _updated.value = SystemClock.elapsedRealtime()
                    publish()
                }
            }
        }
    }

    /** Junta todas las fuentes: las más nuevas primero, sin repetidas. */
    private fun publish() {
        val seen = HashSet<String>()
        val all = byFeed.values.flatten()
            .sortedByDescending { it.time }
            .filter { seen.add(it.link) && seen.add(it.title.lowercase()) }
            .take(MAX_ITEMS)
        _items.value = all
    }

    /** Baja la miniatura (una vez). Se llama cuando la noticia aparece en pantalla. */
    fun loadImage(url: String) {
        if (_images.value.containsKey(url) || !loadingImages.add(url)) return
        pool.execute {
            val bmp = runCatching { get(url)?.let { (bytes, _) -> decodeSmall(bytes, 360) } }.getOrNull()
            if (bmp != null) {
                _images.update { m ->
                    val keep = if (m.size >= MAX_IMAGES) m.entries.drop(m.size - MAX_IMAGES + 1).associate { it.key to it.value } else m
                    keep + (url to bmp.asImageBitmap())
                }
            }
            // Si falló no se reintenta hasta reabrir la app.
        }
    }

    // ---------- red (hilos del pool) ----------

    /** GET con tope de tamaño. Devuelve los bytes y la URL final (después de redirecciones). */
    private fun get(url: String): Pair<ByteArray, HttpUrl>? {
        val req = Request.Builder().url(url).header("User-Agent", UA)
            .header("Accept", "application/rss+xml, application/atom+xml, application/xml, text/xml, text/html, image/*;q=0.9, */*;q=0.8")
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw java.io.IOException("la página respondió ${r.code}")
            val body = r.body ?: return null
            val src = body.source()
            src.request(MAX_BYTES.toLong() + 1)
            if (src.buffer.size > MAX_BYTES) throw java.io.IOException("la página es demasiado grande")
            return src.buffer.readByteArray() to r.request.url
        }
    }

    private fun load(f: NewsFeed): List<NewsItem> {
        // El celular no deja texto plano (http) salvo a la PC: se prueba con https.
        val start = f.url.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
        val known = resolved[start]
        val (bytes, url) = get(known ?: start) ?: throw java.io.IOException("respuesta vacía")
        if (looksLikeFeed(bytes)) return parseFeed(bytes, f, url)
        // Página común: buscar su feed.
        val html = String(bytes, Charsets.UTF_8)
        val candidates = discover(html, url) + listOf("/feed", "/rss", "/feed.xml", "/rss.xml", "/index.xml", "/atom.xml")
            .mapNotNull { url.resolve(it)?.toString() }
        for (c in candidates.distinct()) {
            val got = runCatching { get(c) }.getOrNull() ?: continue
            if (looksLikeFeed(got.first)) {
                main.post { resolved[start] = c }
                return parseFeed(got.first, f, got.second)
            }
        }
        throw java.io.IOException("no encontré el RSS de esa página")
    }

    private fun looksLikeFeed(b: ByteArray): Boolean {
        val head = String(b, 0, minOf(b.size, 1500), Charsets.ISO_8859_1).lowercase()
        return "<rss" in head || "<feed" in head || "<rdf:rdf" in head
    }

    private val linkTag = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)
    private fun attr(tag: String, name: String) =
        Regex("\\b$name\\s*=\\s*([\"'])(.*?)\\1", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.get(2)

    /** `<link rel="alternate" type="application/rss+xml" href="…">` de la página. */
    private fun discover(html: String, base: HttpUrl): List<String> =
        linkTag.findAll(html).map { it.value }.filter { t ->
            val type = attr(t, "type")?.lowercase() ?: ""
            attr(t, "rel")?.lowercase()?.contains("alternate") == true && ("rss" in type || "atom" in type)
        }.mapNotNull { t -> attr(t, "href")?.replace("&amp;", "&")?.let { base.resolve(it)?.toString() } }.toList()

    // ---------- RSS / Atom ----------

    private fun parseFeed(bytes: ByteArray, f: NewsFeed, url: HttpUrl): List<NewsItem> {
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        // Muchos feeds traen `&nbsp;` y otras entidades de HTML: modo relajado de KXml.
        runCatching { p.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) }
        p.setInput(ByteArrayInputStream(bytes), null)
        var feedTitle: String? = null
        val out = mutableListOf<NewsItem>()
        var inItem = false
        var title = ""
        var link = ""
        var date = ""
        var image: String? = null
        var body = ""
        val pendingSource = f.name
        val items = mutableListOf<Array<Any?>>()
        // XML roto a mitad de camino: se queda con las noticias que ya leyó.
        try { while (p.eventType != XmlPullParser.END_DOCUMENT && items.size < PER_FEED) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> {
                    val name = p.name.lowercase()
                    if (name == "item" || name == "entry") {
                        inItem = true
                        title = ""; link = ""; date = ""; image = null; body = ""
                    } else if (inItem) {
                        when (name) {
                            "title" -> title = readText(p)
                            "link" -> {
                                val href = p.getAttributeValue(null, "href")
                                val rel = p.getAttributeValue(null, "rel")
                                if (href != null) {
                                    if ((rel == null || rel == "alternate") && link.isEmpty()) link = href
                                } else if (link.isEmpty()) {
                                    link = readText(p).trim()
                                }
                            }
                            "pubdate", "published", "updated", "dc:date" -> if (date.isEmpty()) date = readText(p)
                            "media:content", "media:thumbnail" -> if (image == null) {
                                val u = p.getAttributeValue(null, "url")
                                val type = p.getAttributeValue(null, "type") ?: ""
                                val medium = p.getAttributeValue(null, "medium") ?: ""
                                if (u != null && (type.isEmpty() || type.startsWith("image") || medium == "image") && medium != "video") image = u
                            }
                            "enclosure" -> if (image == null) {
                                val u = p.getAttributeValue(null, "url")
                                if (u != null && (p.getAttributeValue(null, "type") ?: "").startsWith("image")) image = u
                            }
                            "description", "content:encoded", "content", "summary" -> {
                                val t = readText(p)
                                if (body.isEmpty() || name == "content:encoded") body = t
                            }
                        }
                    } else if (name == "title" && feedTitle == null) {
                        feedTitle = readText(p)
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = p.name.lowercase()
                    if ((name == "item" || name == "entry") && inItem) {
                        inItem = false
                        if (image == null) image = firstImg(body)
                        items += arrayOf(title, link, date, image)
                    }
                }
            }
            p.next()
        } } catch (e: Exception) {
            if (items.isEmpty()) throw java.io.IOException("el RSS está mal armado")
        }
        val source = pendingSource.ifEmpty { feedTitle?.let(::clean)?.take(40) ?: url.host.removePrefix("www.") }
        for (it in items) {
            val t = clean(it[0] as String)
            val l = (it[1] as String).let { s -> url.resolve(s)?.toString() } ?: continue
            if (t.isEmpty() || !(l.startsWith("https://") || l.startsWith("http://"))) continue
            val img = (it[3] as String?)?.replace("&amp;", "&")?.let { s -> url.resolve(s)?.toString() }
                ?.replaceFirst(Regex("^http://"), "https://")
            val host = l.toHttpUrlOrNull()?.host?.removePrefix("www.") ?: url.host
            out += NewsItem(t, l, source, host, parseDate(it[2] as String), img)
        }
        return out
    }

    /** Texto de un elemento aunque tenga etiquetas adentro (se juntan solo los textos). */
    private fun readText(p: XmlPullParser): String {
        val depth = p.depth
        val sb = StringBuilder()
        while (true) {
            val e = p.next()
            if (e == XmlPullParser.TEXT || e == XmlPullParser.CDSECT) sb.append(p.text)
            else if (e == XmlPullParser.END_TAG && p.depth == depth) break
            else if (e == XmlPullParser.END_DOCUMENT) break
        }
        return sb.toString()
    }

    private val imgTag = Regex("<img\\b[^>]*?\\bsrc\\s*=\\s*([\"'])(.*?)\\1", RegexOption.IGNORE_CASE)
    private fun firstImg(html: String) = imgTag.find(html)?.groupValues?.get(2)?.takeIf { it.startsWith("http") || it.startsWith("//") }

    /** Saca etiquetas y entidades HTML (algunos títulos vienen con `&#8220;` y similares). */
    private fun clean(s: String) =
        HtmlCompat.fromHtml(s, HtmlCompat.FROM_HTML_MODE_LEGACY).toString().replace(Regex("\\s+"), " ").trim()

    // ---------- fechas: RFC 822 (RSS) e ISO 8601 (Atom) ----------

    private val rfc822 = listOf("EEE, d MMM yyyy HH:mm:ss Z", "EEE, d MMM yyyy HH:mm:ss zzz", "d MMM yyyy HH:mm:ss Z", "EEE, d MMM yyyy HH:mm Z")
    private val iso = Regex("(\\d{4})-(\\d\\d)-(\\d\\d)(?:[T ](\\d\\d):(\\d\\d)(?::(\\d\\d))?(?:\\.\\d+)?)?\\s*(Z|[+-]\\d\\d:?\\d\\d)?")

    fun parseDate(s: String): Long {
        val t = s.trim()
        if (t.isEmpty()) return 0
        iso.matchEntire(t)?.let { m ->
            val g = m.groupValues
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            cal.clear()
            cal.set(g[1].toInt(), g[2].toInt() - 1, g[3].toInt(), g[4].toIntOrNull() ?: 0, g[5].toIntOrNull() ?: 0, g[6].toIntOrNull() ?: 0)
            var ms = cal.timeInMillis
            val z = g[7]
            if (z.isNotEmpty() && z != "Z") {
                val sign = if (z[0] == '-') -1 else 1
                val d = z.substring(1).replace(":", "")
                ms -= sign * (d.substring(0, 2).toLong() * 3600_000 + d.substring(2).toLong() * 60_000)
            }
            return ms
        }
        for (f in rfc822) {
            val r = runCatching { SimpleDateFormat(f, Locale.US).apply { isLenient = true }.parse(t)?.time }.getOrNull()
            if (r != null) return r
        }
        return 0
    }

    private fun decodeSmall(bytes: ByteArray, max: Int): Bitmap? {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
        if (b.outWidth <= 0) return null
        var sample = 1
        while (maxOf(b.outWidth, b.outHeight) / (sample * 2) >= max) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
