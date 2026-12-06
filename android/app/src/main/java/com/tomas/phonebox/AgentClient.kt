package com.tomas.phonebox

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.tomas.phonebox.ui.ThemeState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Conexión WebSocket con el agente de la PC. Prueba en orden:
 *  1. USB: `ws://127.0.0.1:8765/ws` (con `adb reverse tcp:8765 tcp:8765`).
 *  2. Wi-Fi, si hay vinculación (QR): `wss://<ip>:<puerto>/ws` por cada IP, con el certificado
 *     de la PC fijado y el token en `Authorization`.
 * Si se corta, vuelve a empezar desde USB.
 */
class AgentClient(private var pairing: Pairing?) {

    private class Endpoint(val url: String, val client: OkHttpClient, val token: String?, val label: String)

    private val http = OkHttpClient.Builder()
        .pingInterval(5, TimeUnit.SECONDS)
        .connectTimeout(2, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(AppState(paired = pairing != null))
    val state: StateFlow<AppState> = _state

    /**
     * Texturas que manda el mod (íconos de ítems, sprites del HUD, skin), por id.
     * Aparte del estado: cambian poco y así no se copian en cada tick.
     */
    private val _textures = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    val textures: StateFlow<Map<String, ImageBitmap>> = _textures

    /** Se vinculó solo por USB (el agente mandó {"t":"pair"}): la Activity lo guarda. */
    var onPaired: ((Pairing) -> Unit)? = null

    /** Último cuadro del jugador en vivo que dibuja el mod (widget "skin"). */
    private val _liveView = MutableStateFlow<LiveFrame?>(null)
    val liveView: StateFlow<LiveFrame?> = _liveView

    private val main = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null
    private var running = false
    private var endpoints: List<Endpoint> = buildEndpoints()
    private var next = 0
    /** El destino de la conexión abierta es USB (solo por ahí se acepta {"t":"pair"}). */
    @Volatile private var onUsb = false

    fun start() {
        if (running) return
        running = true
        next = 0
        connect()
    }

    fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        socket?.close(1000, null)
        socket = null
    }

    /** Nueva vinculación (o null para olvidarla): se reconecta en el acto. */
    fun setPairing(p: Pairing?) {
        pairing = p
        endpoints = buildEndpoints()
        _state.update { it.copy(paired = p != null, authError = false) }
        val wasRunning = running
        stop()
        _state.update { it.copy(connected = false, via = null) }
        if (wasRunning) start()
    }

    /** Vinculación recibida por USB: se guarda sin cortar la conexión que ya anda. Hilo principal. */
    private fun adoptPairing(p: Pairing) {
        if (p == pairing) return
        pairing = p
        endpoints = buildEndpoints()
        _state.update { it.copy(paired = true, authError = false) }
        onPaired?.invoke(p)
    }

    private fun buildEndpoints(): List<Endpoint> {
        val list = mutableListOf(Endpoint("ws://127.0.0.1:8765/ws", http, null, "USB"))
        val p = pairing ?: return list
        val pinned = pinnedClient(p.fingerprint)
        for (h in p.hosts) {
            val host = if (':' in h) "[$h]" else h // IPv6
            list += Endpoint("wss://$host:${p.port}/ws", pinned, p.token, "Wi-Fi · $h")
        }
        return list
    }

    /** Cliente TLS que solo acepta el certificado con esa huella SHA-256 (la del QR). */
    private fun pinnedClient(fingerprint: String): OkHttpClient {
        val expected = fingerprint.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val trust = object : X509TrustManager {
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val got = MessageDigest.getInstance("SHA-256").digest(chain.first().encoded)
                if (!MessageDigest.isEqual(got, expected)) {
                    throw CertificateException("El certificado no es el de la PC vinculada")
                }
            }

            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                throw CertificateException("sin certificados de cliente")

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return http.newBuilder()
            .sslSocketFactory(ssl.socketFactory, trust)
            // El nombre no importa: la identidad la garantiza la huella fijada.
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    private fun connect() {
        if (!running) return
        val ep = endpoints[next % endpoints.size]
        val request = Request.Builder().url(ep.url).apply {
            if (ep.token != null) header("Authorization", "Bearer ${ep.token}")
        }.build()
        socket = ep.client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onUsb = ep.token == null
                // Por la misma vía se usa el internet de la PC si el celular no tiene (PcNet).
                val base = ep.url.removeSuffix("/ws").replaceFirst("ws://", "http://").replaceFirst("wss://", "https://")
                PcNet.route = PcNet.Route(base, ep.client, ep.token)
                _state.update { it.copy(connected = true, via = ep.label, authError = false) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handle(text)
            }

            // Binario: primer byte = tipo. 1 = cuadro del jugador (JPEG).
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size < 2 || bytes[0].toInt() != BIN_PLAYER_VIEW) return
                val bmp = decodePlayerView(bytes.toByteArray()) ?: return
                _liveView.value = LiveFrame(bmp.asImageBitmap(), SystemClock.elapsedRealtime())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            // Se pasa al hilo principal: así `socket` ya quedó asignado cuando se compara.
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { dropped(webSocket, wasOpen = true) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 401) _state.update { it.copy(authError = true) }
                val wasOpen = _state.value.connected
                main.post { dropped(webSocket, wasOpen) }
            }
        })
    }

    /** Manda un mensaje al agente (p. ej. {"t":"mc_view"} para el mod). Sin conexión, se pierde. */
    fun send(text: String) {
        socket?.send(text)
    }

    private fun dropped(webSocket: WebSocket, wasOpen: Boolean) {
        if (!running) return
        // Ignorar avisos de sockets viejos.
        if (webSocket !== socket) return
        socket = null
        PcNet.route = null
        _state.update { it.copy(connected = false, via = null) }
        if (wasOpen) {
            // Se cortó una conexión que andaba: volver a probar desde USB.
            next = 0
            main.postDelayed({ connect() }, 500)
        } else {
            // Falló este destino: probar el siguiente; tras una vuelta completa, esperar 1 s.
            next = (next + 1) % endpoints.size
            main.postDelayed({ connect() }, if (next == 0) 1000L else 0L)
        }
    }

    private fun handle(text: String) {
        try {
            val o = JSONObject(text)
            when (o.optString("t")) {
                "hello" -> _state.update { it.copy(agentVersion = o.optString("version")) }
                // Al cambiar de modo se limpian los datos del juego anterior.
                "mode" -> _state.update {
                    it.copy(mode = Mode.from(o.optString("mode")), race = null, mc = null)
                }
                "layouts" -> {
                    val l = o.getJSONObject("layouts")
                    val layouts = parseLayouts(l)
                    val pages = parsePages(l)
                    _state.update { it.copy(layouts = layouts, pages = pages) }
                }
                "procs" -> _state.update { it.copy(procs = parseProcs(o)) }
                "proc_killed" -> _state.update {
                    it.copy(procKilled = ProcKilled(o.optString("name"), o.optInt("killed"), o.optInt("failed"),
                        o.optBoolean("protected"), SystemClock.elapsedRealtime()))
                }
                "shortcuts" -> {
                    val items = parseShortcuts(o)
                    _state.update { it.copy(shortcuts = items) }
                    for (s in items) s.img?.let(::fetchWebImage)
                }
                // Ícono de un acceso a una app (miniatura de Windows, PNG o BMP).
                "sc_icon" -> {
                    val data = Base64.decode(o.getString("data"), Base64.DEFAULT)
                    val bmp = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return
                    _textures.update { it + (SHORTCUT_ICON_PREFIX + o.getString("id") to bmp.asImageBitmap()) }
                }
                "proc_icon" -> {
                    val data = Base64.decode(o.getString("data"), Base64.DEFAULT)
                    val bmp = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return
                    _textures.update { it + (PROC_ICON_PREFIX + o.getString("name") to bmp.asImageBitmap()) }
                }
                "claude" -> _state.update { it.copy(claude = parseClaude(o)) }
                "claude_live" -> _state.update { it.copy(claudeLive = parseClaudeLive(o)) }
                // Steam: las imágenes las baja el celular del CDN de Steam (chicas en listas, grandes en la biblioteca).
                "steam" -> {
                    val s = parseSteam(o)
                    _state.update { it.copy(steam = it.steam.copy(local = s)) }
                    s.running?.let { fetchWebImage(steamHeader(it.appid)) }
                    s.recent.forEach { fetchWebImage(steamCapsule(it.appid)) }
                    s.library.forEach { fetchWebImage(steamHeader(it.appid)) }
                }
                "steam_deals" -> {
                    val d = parseSteamDeals(o)
                    _state.update { it.copy(steam = it.steam.copy(deals = d)) }
                    (d.specials + d.free + d.wishlist.orEmpty().take(30)).forEach { fetchWebImage(steamCapsule(it.appid)) }
                }
                "steam_friends" -> {
                    val f = parseSteamFriends(o)
                    _state.update { it.copy(steam = it.steam.copy(friends = f)) }
                    f.items?.take(60)?.forEach { x -> x.avatar?.let(::fetchWebImage) }
                }
                "steam_ach" -> {
                    val a = parseSteamAch(o)
                    _state.update { it.copy(steam = it.steam.copy(ach = a)) }
                    a.items?.forEach { g -> g.recent.forEach { x -> x.icon?.let(::fetchWebImage) } }
                }
                "news_feeds" -> _state.update { it.copy(newsFeeds = parseNewsFeeds(o)) }
                "batteries" -> _state.update { it.copy(batteries = parseBatteries(o)) }
                // Discord: avatares e íconos de servidores los baja el celular (como las imágenes de los accesos).
                "discord" -> {
                    val d = parseDiscord(o)
                    _state.update { it.copy(discord = it.discord.copy(state = d)) }
                    d.avatar?.let(::fetchWebImage)
                    d.voice?.members?.forEach { m -> m.avatar?.let(::fetchWebImage) }
                }
                "discord_guilds" -> {
                    val g = parseDcGuilds(o)
                    _state.update { it.copy(discord = it.discord.copy(guilds = g)) }
                    g.forEach { x -> x.icon?.let(::fetchWebImage) }
                }
                "discord_channels" -> {
                    val c = parseDcChannels(o)
                    _state.update { it.copy(discord = it.discord.copy(channels = it.discord.channels + (o.optString("guild") to c))) }
                }
                "discord_chat" -> {
                    val c = parseDcChat(o)
                    _state.update { it.copy(discord = it.discord.copy(chat = c)) }
                    c.messages.mapNotNull { it.avatar }.distinct().forEach(::fetchWebImage)
                }
                "discord_apps" -> _state.update { it.copy(discord = it.discord.copy(apps = parseDcApps(o))) }
                "discord_error" -> _state.update { it.copy(discord = it.discord.copy(error = o.optString("msg") to SystemClock.elapsedRealtime())) }
                "pc" -> {
                    val pc = parsePc(o)
                    _state.update { it.copy(pc = pc, pcHistory = (it.pcHistory + pc).takeLast(HISTORY)) }
                }
                "race" -> _state.update { it.copy(race = parseRace(o)) }
                // Tema elegido en el panel web o en otro celular: se aplica en el acto.
                "theme" -> main.post { ThemeState.fromAgent(o) }
                "care" -> main.post { com.tomas.phonebox.ui.CareState.fromAgent(o) }
                "media" -> _state.update { it.copy(media = parseMedia(o, SystemClock.elapsedRealtime())) }
                // Carátula del tema: se reduce a ≤ 512 px y se guarda solo la última.
                "media_art" -> {
                    val data = Base64.decode(o.getString("data"), Base64.DEFAULT)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 512) sample *= 2
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, opts) ?: return
                    val key = MEDIA_ART_PREFIX + o.getString("id")
                    _textures.update { t -> t.filterKeys { !it.startsWith(MEDIA_ART_PREFIX) } + (key to bmp.asImageBitmap()) }
                }
                "mc" -> _state.update { it.copy(mc = parseMc(o)) }
                // Por USB el agente manda lo mismo que el QR: queda vinculado para Wi-Fi sin escanear.
                "pair" -> if (onUsb) {
                    val p = Pairing.parse(o.optString("url")) ?: return
                    main.post { adoptPairing(p) }
                }
                "mc_tex" -> {
                    val id = o.getString("id")
                    val png = Base64.decode(o.getString("png"), Base64.DEFAULT)
                    val bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return
                    _textures.update { it + (id to bmp.asImageBitmap()) }
                }
            }
        } catch (_: Exception) {
            // Mensaje mal formado: se ignora.
        }
    }

    // ---------- imágenes de internet (favicon de las páginas, imagen de los juegos de Steam) ----------

    /** Cliente común (certificados normales): no es el de la PC, que fija la huella. */
    private val web by lazy {
        OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).addInterceptor(PcNet).build()
    }
    private val fetching = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun fetchWebImage(url: String) {
        val key = WEB_IMAGE_PREFIX + url
        if (_textures.value.containsKey(key) || !fetching.add(url)) return
        web.newCall(Request.Builder().url(url).build()).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                fetching.remove(url)
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                response.use { r ->
                    val bytes = r.body?.takeIf { r.isSuccessful }?.bytes()
                    val bmp = bytes?.takeIf { it.size < 2 * 1024 * 1024 }?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    if (bmp != null) _textures.update { it + (key to bmp.asImageBitmap()) } else fetching.remove(url)
                }
            }
        })
    }

    private companion object {
        const val HISTORY = 60
        const val BIN_PLAYER_VIEW = 1
        const val FRAME_FORMAT_ALPHA = 2

        /** Alfa = canal rojo de la máscara gris (los otros canales en 0). */
        private val maskToAlpha = Paint().apply {
            colorFilter = ColorMatrixColorFilter(
                ColorMatrix(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f)),
            )
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }

        /**
         * Cuadro del jugador. Formato nuevo: [1][2][largo del color][JPEG color][JPEG máscara] →
         * bitmap con transparencia. Formato viejo (mod anterior): [1][JPEG] sobre fondo gris.
         */
        fun decodePlayerView(data: ByteArray): Bitmap? {
            if (data[1].toInt() != FRAME_FORMAT_ALPHA) {
                val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
                return BitmapFactory.decodeByteArray(data, 1, data.size - 1, opts)
            }
            if (data.size < 6) return null
            val n = (data[2].toInt() and 0xFF shl 24) or (data[3].toInt() and 0xFF shl 16) or
                (data[4].toInt() and 0xFF shl 8) or (data[5].toInt() and 0xFF)
            if (n <= 0 || 6 + n >= data.size) return null
            val colorOpts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = true
            }
            val color = BitmapFactory.decodeByteArray(data, 6, n, colorOpts) ?: return null
            val mask = BitmapFactory.decodeByteArray(data, 6 + n, data.size - 6 - n) ?: return color
            color.setHasAlpha(true)
            Canvas(color).drawBitmap(mask, 0f, 0f, maskToAlpha)
            mask.recycle()
            return color
        }
    }
}
