package com.tomas.phonebox.ui

import android.content.Intent
import android.net.Uri
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tomas.phonebox.NewsFeed
import com.tomas.phonebox.NewsItem
import com.tomas.phonebox.NewsRepo
import kotlinx.coroutines.delay
import org.json.JSONObject

/** Noticias que ya aparecieron con su animación (para no repetirla al volver a verlas). */
private val shown = HashSet<String>()

private fun ago(time: Long, now: Long): String {
    if (time <= 0) return ""
    val min = ((now - time) / 60_000).coerceAtLeast(0)
    return when {
        min < 1 -> "ahora"
        min < 60 -> "hace $min min"
        min < 24 * 60 -> "hace ${min / 60} h"
        else -> "hace ${min / (24 * 60)} d"
    }
}

private fun favicon(host: String) = "https://www.google.com/s2/favicons?domain=$host&sz=64"

/**
 * Widget "news": noticias de las fuentes del panel. Grande = lista (la primera, destacada con su
 * foto); chico = una noticia por vez que va rotando. Tocar = abrir en la PC; mantener = en el celular.
 */
@Composable
internal fun NewsPanel(feeds: List<NewsFeed>?) {
    if (feeds == null) return EmptyHint("Noticias", "Actualizá el programa de la PC para usar este widget.")
    LaunchedEffect(feeds) {
        while (true) {
            NewsRepo.refresh(feeds)
            delay(60_000)
        }
    }
    if (feeds.isEmpty()) {
        return EmptyHint("Sin fuentes", "En el panel de la PC, sección Noticias, pegá el link de un diario, un blog o su RSS.")
    }
    val items by NewsRepo.items.collectAsState()
    val pending by NewsRepo.pending.collectAsState()
    val errors by NewsRepo.errors.collectAsState()
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis()
        }
    }

    val send = LocalSend.current
    val ctx = LocalContext.current
    val view = LocalView.current
    var toast by remember { mutableLongStateOf(0L) }
    val onPc = { n: NewsItem ->
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        send("""{"t":"open_url","url":${JSONObject.quote(n.link)}}""")
        toast = System.currentTimeMillis()
    }
    val onPhone = { n: NewsItem ->
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(n.link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        Unit
    }

    if (items.isEmpty()) {
        when {
            pending > 0 -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Cargando noticias…", color = TextDim, fontSize = 15.sp)
            }
            errors.isNotEmpty() -> EmptyHint("No se pudieron cargar", errors.values.first().replaceFirstChar { it.uppercase() })
            else -> EmptyHint("Sin noticias", "Las fuentes no tienen noticias por ahora.")
        }
        return
    }

    // Mantener apretado abre en el celular: con el tiempo normal (~400 ms, menos en algunos Xiaomi)
    // un toque un poco largo sobre la foto grande abría la noticia en el celular en vez de la PC.
    val baseConfig = LocalViewConfiguration.current
    val slowLongPress = remember(baseConfig) {
        object : ViewConfiguration by baseConfig {
            override val longPressTimeoutMillis: Long get() = 800L
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides slowLongPress) {
    Box(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            when {
                maxHeight < 150.dp -> Ticker(items, now, onPc, onPhone)
                // Pantalla entera (horizontal): la destacada grande a la izquierda y la lista al lado.
                maxWidth >= 600.dp && maxWidth > maxHeight * 1.3f -> {
                    val top = items.firstOrNull { it.image != null }
                    Row(Modifier.fillMaxSize()) {
                        if (top != null) {
                            Hero(top, now, onPc, onPhone, Modifier.weight(1f).fillMaxHeight(), big = true)
                            Spacer(Modifier.width(10.dp))
                        }
                        Box(Modifier.weight(1.15f).fillMaxHeight()) {
                            NewsList(items.filter { it !== top }, feeds, pending, errors.size, now, false, onPc, onPhone)
                        }
                    }
                }
                else -> NewsList(items, feeds, pending, errors.size, now, maxHeight >= 300.dp, onPc, onPhone)
            }
        }
        var visible by remember { mutableStateOf(false) }
        LaunchedEffect(toast) {
            if (toast == 0L) return@LaunchedEffect
            visible = true
            delay(1500)
            visible = false
        }
        AnimatedVisibility(visible, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp), enter = fadeIn(), exit = fadeOut()) {
            Text(
                "Abriendo en la PC…", color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.background(T.wallpaper.base.copy(alpha = 0.85f), RoundedCornerShape(50)).padding(horizontal = 14.dp, vertical = 5.dp),
            )
        }
    }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NewsList(
    items: List<NewsItem>, feeds: List<NewsFeed>, pending: Int, failed: Int, now: Long, hero: Boolean,
    onPc: (NewsItem) -> Unit, onPhone: (NewsItem) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(titleText("Noticias"), color = TextDim, fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = titleSpacing)
            Spacer(Modifier.weight(1f))
            val status = when {
                pending > 0 -> "Cargando ${feeds.size - pending}/${feeds.size}…"
                failed > 0 -> "$failed fuente${if (failed > 1) "s" else ""} sin cargar"
                else -> "${items.size} noticias"
            }
            Text(status, color = if (failed > 0 && pending == 0) Warn else TextDim, fontSize = 11.sp)
            Text(
                "↻", color = Accent, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 6.dp).clip(RoundedCornerShape(50))
                    .clickable { NewsRepo.refresh(feeds, force = true) }.padding(horizontal = 6.dp),
            )
        }
        val list = rememberLazyListState()
        LazyColumn(Modifier.fillMaxSize(), state = list, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(items, key = { _, n -> n.link }) { i, n ->
                Appear(n.link, i, Modifier.animateItem()) {
                    if (i == 0 && hero && n.image != null) Hero(n, now, onPc, onPhone, Modifier.fillMaxWidth().aspectRatio(2.1f))
                    else NewsRow(n, now, onPc, onPhone)
                }
            }
        }
    }
}

/** Entrada de a poco: cada noticia nueva aparece subiendo, una tras otra. */
@Composable
private fun Appear(key: String, index: Int, modifier: Modifier, content: @Composable () -> Unit) {
    val first = remember(key) { shown.add(key) }
    val a = remember(key) { Animatable(if (first) 0f else 1f) }
    LaunchedEffect(key) {
        if (first) a.animateTo(1f, tween(380, delayMillis = (index.coerceAtMost(10)) * 70))
    }
    Box(modifier.graphicsLayer { alpha = a.value; translationY = (1f - a.value) * 24.dp.toPx() }) { content() }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NewsRow(n: NewsItem, now: Long, onPc: (NewsItem) -> Unit, onPhone: (NewsItem) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(TextMain.copy(alpha = 0.05f))
            .combinedClickable(onClick = { onPc(n) }, onLongClick = { onPhone(n) })
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (n.image != null) {
            WebImage(n.image, Modifier.width(104.dp).aspectRatio(16f / 10f).clip(RoundedCornerShape(8.dp)))
            Spacer(Modifier.width(10.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(n.title, color = TextMain, fontSize = 15.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Meta(n, now, TextDim)
        }
    }
}

/** La primera noticia, grande: foto de fondo con el título encima. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Hero(n: NewsItem, now: Long, onPc: (NewsItem) -> Unit, onPhone: (NewsItem) -> Unit, modifier: Modifier, big: Boolean = false) {
    // Se cruza suave cuando cambia la destacada (llega una más nueva).
    Crossfade(n, modifier.clip(RoundedCornerShape(14.dp)), label = "destacada") { cur ->
    Box(Modifier.fillMaxSize().combinedClickable(onClick = { onPc(cur) }, onLongClick = { onPhone(cur) })) {
        WebImage(cur.image!!, Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.85f))))
        Column(Modifier.align(Alignment.BottomStart).padding(if (big) 16.dp else 12.dp)) {
            Text(cur.title, color = Color.White, fontSize = if (big) 24.sp else 19.sp, lineHeight = if (big) 29.sp else 23.sp,
                fontWeight = FontWeight.Bold, maxLines = if (big) 4 else 3, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Meta(cur, now, Color.White.copy(alpha = 0.8f))
        }
    }
    }
}

/** Una noticia por vez (widget chico): cambia cada 7 s; tocar la abre. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Ticker(items: List<NewsItem>, now: Long, onPc: (NewsItem) -> Unit, onPhone: (NewsItem) -> Unit) {
    var index by remember { mutableIntStateOf(0) }
    LaunchedEffect(items.size) {
        while (true) {
            delay(7000)
            index = (index + 1) % items.size.coerceAtLeast(1)
        }
    }
    val n = items[index % items.size]
    Crossfade(n, Modifier.fillMaxSize(), label = "noticia") { cur ->
        Row(
            Modifier.fillMaxSize().combinedClickable(onClick = { onPc(cur) }, onLongClick = { onPhone(cur) }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (cur.image != null) {
                WebImage(cur.image, Modifier.fillMaxHeight().aspectRatio(1.3f).clip(RoundedCornerShape(8.dp)))
                Spacer(Modifier.width(10.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(cur.title, color = TextMain, fontSize = 15.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(2.dp))
                Meta(cur, now, TextDim)
            }
        }
    }
}

@Composable
private fun Meta(n: NewsItem, now: Long, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        WebImage(favicon(n.host), Modifier.size(14.dp).clip(RoundedCornerShape(3.dp)), placeholder = false)
        Spacer(Modifier.width(5.dp))
        val when_ = ago(n.time, now)
        Text(if (when_.isEmpty()) n.source else "${n.source} · $when_", color = color, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Imagen de internet (la baja NewsRepo recién cuando aparece en pantalla). */
@Composable
private fun WebImage(url: String, modifier: Modifier, placeholder: Boolean = true) {
    LaunchedEffect(url) { NewsRepo.loadImage(url) }
    val images by NewsRepo.images.collectAsState()
    val bmp = images[url]
    val a = remember(url) { Animatable(0f) }
    LaunchedEffect(bmp != null) { if (bmp != null) a.animateTo(1f, tween(250)) }
    Box(modifier.background(if (placeholder) Track else Color.Transparent)) {
        if (bmp != null) Image(bmp, null, Modifier.fillMaxSize().alpha(a.value), contentScale = ContentScale.Crop)
    }
}
