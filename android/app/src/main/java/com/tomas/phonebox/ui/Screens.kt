package com.tomas.phonebox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.geometry.Size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tomas.phonebox.AppState
import com.tomas.phonebox.AppUpdater
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import com.tomas.phonebox.LiveFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.tomas.phonebox.Mode
import com.tomas.phonebox.Page
import com.tomas.phonebox.ScreenLayout
import com.tomas.phonebox.WidgetPos
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay

/** Texturas del mod de Minecraft (id de sprite → imagen). */
internal val LocalTextures = staticCompositionLocalOf<Map<String, ImageBitmap>> { emptyMap() }

/** Cuadros del jugador en vivo (los dibuja el mod). Un Flow: solo el widget "skin" lo observa. */
internal val LocalLiveView = staticCompositionLocalOf<StateFlow<LiveFrame?>> { MutableStateFlow(null) }

/** Manda un mensaje al agente (lo usa el widget "skin" para pedir/girar la vista del jugador). */
internal val LocalSend = staticCompositionLocalOf<(String) -> Unit> { {} }

/** Lo que la UI le puede pedir a la Activity. */
class Actions(val scan: () -> Unit, val forget: () -> Unit, val send: (String) -> Unit)

@Composable
fun DeckitoApp(state: AppState, textures: Map<String, ImageBitmap>, actions: Actions, liveView: StateFlow<LiveFrame?>) {
    var menu by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf(false) }
    var carePicker by remember { mutableStateOf(false) }
    ScreenCare(state)
    val scheme = if (T.light) lightColorScheme(primary = Accent) else darkColorScheme(primary = Accent)
    MaterialTheme(colorScheme = scheme) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .trackTouches()
                // Toque largo en cualquier lado: menú de conexión y diseño.
                .pointerInput(Unit) { detectTapGestures(onLongPress = { menu = true }) }
        ) {
            val screen = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
            CompositionLocalProvider(
                LocalTextures provides textures,
                LocalLiveView provides liveView,
                LocalSend provides actions.send,
                LocalScreenSize provides screen,
            ) {
                WallpaperBackground(Modifier.fillMaxSize())
                // Pixel shift: el contenido (no el fondo, que no tiene bordes fijos) se corre de a poco.
                val shift = rememberPixelShift()
                Box(Modifier.fillMaxSize().offset(shift.x, shift.y)) {
                    if (state.connected) Content(state) else Disconnected(state, actions)
                }
                UpdateBanner()
                Box(Modifier.fillMaxSize()) { ChargeBanner() }
                Box(Modifier.fillMaxSize()) { ClaudePermBanner(state.claudeLive) }
                DimOverlay()
                if (menu) ConnectionMenu(
                    state, actions,
                    design = { menu = false; picker = true },
                    care = { menu = false; carePicker = true },
                ) { menu = false }
                if (picker) ThemePicker { picker = false }
                if (carePicker) CarePicker { carePicker = false }
            }
        }
    }
}

@Composable
private fun Disconnected(state: AppState, actions: Actions) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Conectando con la PC…", color = TextMain, fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        val msg = when {
            state.authError -> "La PC generó un código nuevo: escaneá el QR otra vez."
            state.paired -> "Buscando la PC por USB y por Wi-Fi. Fijate que el agente esté corriendo y que estén en la misma red."
            else -> "Escaneá el QR del panel de la PC (http://127.0.0.1:8765),\n" +
                "o conectá el celular por USB una vez (adb reverse tcp:8765 tcp:8765) y se vincula solo."
        }
        Text(msg, color = if (state.authError) Warn else TextDim, fontSize = 16.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = actions.scan) { Text(if (state.paired) "Escanear otro QR" else "Escanear QR") }
            if (state.paired) OutlinedButton(onClick = actions.forget) { Text("Olvidar PC") }
        }
    }
}

@Composable
private fun ConnectionMenu(state: AppState, actions: Actions, design: () -> Unit, care: () -> Unit, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Deckito") },
        text = {
            Column {
                Text(
                    (if (state.connected) "Conectado por ${state.via}" else "Sin conexión") +
                        (state.agentVersion?.let { "\nAgente $it" } ?: "") +
                        (if (state.paired) "\nPC vinculada por QR" else "\nSin vincular por Wi-Fi"),
                )
                val ctx = LocalContext.current
                val up by AppUpdater.state.collectAsState()
                val dev = AppUpdater.isDevBuild(ctx)
                Text(
                    "App ${AppUpdater.currentVersion(ctx)}" + when {
                        dev -> " (Android Studio: no se actualiza sola)"
                        up is AppUpdater.State.Checking -> " · buscando…"
                        up is AppUpdater.State.UpToDate -> " · al día"
                        up is AppUpdater.State.Available -> " · hay una nueva: ${(up as AppUpdater.State.Available).version}"
                        up is AppUpdater.State.Error -> " · ${(up as AppUpdater.State.Error).msg}"
                        else -> ""
                    },
                    color = TextDim, fontSize = 13.sp,
                )
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = design) { Text("Diseño y colores") }
                    OutlinedButton(onClick = care) { Text("Pantalla y batería") }
                    if (!dev) OutlinedButton(onClick = {
                        val s = up
                        if (s is AppUpdater.State.Available) {
                            close()
                            AppUpdater.download(ctx, s)
                        } else {
                            AppUpdater.checkIfDue(ctx, force = true)
                        }
                    }) { Text(if (up is AppUpdater.State.Available) "Actualizar" else "Buscar actualizaciones") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { close(); actions.scan() }) { Text("Escanear QR") }
        },
        dismissButton = {
            Row {
                if (state.paired) TextButton(onClick = { close(); actions.forget() }) { Text("Olvidar PC") }
                TextButton(onClick = close) { Text("Cerrar") }
            }
        },
    )
}

/** Las pantallas que se pasan deslizando: las del panel, sin las ocultas ni las de juegos cerrados. */
private fun visiblePages(state: AppState): List<Page> =
    state.pages.filter { p -> !p.hidden && (p.game == null || p.game == state.mode.screen) }
        .ifEmpty { listOf(Page("desktop", "Inicio")) }

/**
 * Las pantallas son un carrusel: el pager tiene las pantallas repetidas [LOOPS] veces y arranca en el medio,
 * así después de la última viene la primera (y antes de la primera, la última).
 */
private const val LOOPS = 1000

private fun loopCount(n: Int) = if (n > 1) n * LOOPS else n

/** Qué pantalla real muestra la página [v] del pager. */
private fun realPage(v: Int, n: Int) = if (n > 0) Math.floorMod(v, n) else 0

/** La página del pager que muestra la pantalla [i] más cerca de [from] (para animar por el camino corto). */
private fun nearestPage(from: Int, i: Int, n: Int): Int {
    if (n <= 1) return i
    val base = from - Math.floorMod(from, n) + i
    return listOf(base - n, base, base + n)
        .filter { it in 0 until loopCount(n) }
        .minByOrNull { kotlin.math.abs(it - from) }
        ?: (LOOPS / 2 * n + i)
}

@Composable
private fun Content(state: AppState) {
    val pages = visiblePages(state)
    val latest by rememberUpdatedState(pages)
    val pager = rememberPagerState(initialPage = if (pages.size > 1) LOOPS / 2 * pages.size else 0) {
        loopCount(latest.size)
    }
    // Pantalla en la que está el usuario (por id: la lista cambia cuando se abre o cierra un juego).
    var currentId by rememberSaveable { mutableStateOf(pages.first().id) }
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { v ->
            latest.getOrNull(realPage(v, latest.size))?.let { currentId = it.id }
        }
    }
    // Si se agrega o saca una pantalla, quedarse en la misma (no en la que caiga en ese lugar).
    LaunchedEffect(pages.map { it.id }) {
        val n = pages.size
        val i = pages.indexOfFirst { it.id == currentId }
        val cur = pager.currentPage
        if (i >= 0) {
            if (realPage(cur, n) != i || cur >= loopCount(n)) pager.scrollToPage(nearestPage(cur, i, n))
        } else {
            pages.indexOfFirst { it.id == "desktop" }.takeIf { it >= 0 }
                ?.let { pager.animateScrollToPage(nearestPage(cur, it, n)) }
        }
    }
    // Se abrió un juego: ir a su pantalla (después se puede deslizar a otra).
    LaunchedEffect(state.mode) {
        val game = state.mode.screen.takeIf { state.mode != Mode.DESKTOP } ?: return@LaunchedEffect
        val i = latest.indexOfFirst { it.id == game }
        if (i >= 0) pager.animateScrollToPage(nearestPage(pager.currentPage, i, latest.size))
    }
    // Pedirle al agente lo que usa la pantalla a la vista (estadísticas, música, procesos).
    val send = LocalSend.current
    val needs = widgetNeeds(state.layouts[currentId]?.widgets?.map { it.w }.orEmpty())
    // Atenuada (ahorro de energía): no pedir nada; al despertar se vuelve a pedir en el acto.
    val dimmed = CareState.dimmed
    LaunchedEffect(needs, dimmed) {
        // "claude_perm" siempre (también atenuada): así los permisos de Claude Code se contestan acá.
        val what = if (dimmed) setOf("claude_perm") else needs + "claude_perm"
        val msg = what.joinToString(",", """{"t":"watch","what":[""", "]}") { "\"$it\"" }
        while (true) {
            send(msg)
            delay(2000)
        }
    }

    Box(Modifier.fillMaxSize()) {
        // Clave = página del pager (no el id): con 2 pantallas, la misma aparece cada 2 páginas.
        HorizontalPager(pager, Modifier.fillMaxSize()) { v ->
            latest.getOrNull(realPage(v, latest.size))?.let { PageContent(it, state) }
        }
        if (pages.size > 1) PageDots(pages, realPage(pager.currentPage, pages.size), pager.currentPageOffsetFraction)
    }
}

/** Puntitos abajo; el nombre de la pantalla aparece un momento al cambiar. */
@Composable
private fun BoxScope.PageDots(pages: List<Page>, current: Int, offset: Float) {
    var showName by remember { mutableStateOf(false) }
    LaunchedEffect(current) {
        showName = true
        delay(1200)
        showName = false
    }
    Column(
        Modifier.align(Alignment.BottomCenter).padding(bottom = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        androidx.compose.animation.AnimatedVisibility(showName, enter = fadeIn(), exit = fadeOut()) {
            Text(
                pages.getOrNull(current)?.name ?: "",
                color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .padding(bottom = 4.dp)
                    .background(T.wallpaper.base.copy(alpha = 0.75f), RoundedCornerShape(50))
                    .padding(horizontal = 12.dp, vertical = 3.dp),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            pages.forEachIndexed { i, _ ->
                // El punto de la pantalla actual se estira mientras se desliza.
                // Distancia circular: de la última a la primera también se estira.
                val d = kotlin.math.abs(i - (current + offset))
                val near = (1f - minOf(d, pages.size - d)).coerceIn(0f, 1f)
                Box(
                    Modifier
                        .size(width = (5 + 9 * near).dp, height = 5.dp)
                        .background(TextMain.copy(alpha = 0.25f + 0.6f * near), RoundedCornerShape(50)),
                )
            }
        }
    }
}

@Composable
private fun PageContent(page: Page, state: AppState) {
    when (page.game) {
        "race" -> if (state.race == null) {
            Centered(if (state.mode == Mode.IRACING) "iRacing" else "RaceRoom", "Juego detectado. Esperando telemetría…")
            return
        }
        "minecraft" -> if (state.mc == null) {
            Centered("Minecraft", "Juego detectado. Esperando datos del mod…")
            return
        }
    }
    val layout = state.layouts[page.id]
    if (layout == null || layout.widgets.isEmpty()) {
        Centered(page.name, if (state.layouts.isEmpty()) "Esperando el layout del agente…" else "Esta pantalla está vacía: agregale widgets en el panel de la PC.")
        return
    }
    Grid(layout) { w -> Widget(page, w, state) }
}

/** Ubica cada widget en su celda. El layout se arma en el panel web del agente (http://127.0.0.1:8765/). */
@Composable
private fun Grid(layout: ScreenLayout, widget: @Composable (WidgetPos) -> Unit) {
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            // Abajo un poco más: ahí van los puntitos de las pantallas.
            .padding(start = 6.dp, top = 6.dp, end = 6.dp, bottom = 12.dp)
    ) {
        val cw = maxWidth / layout.cols
        val ch = maxHeight / layout.rows
        for (w in layout.widgets) {
            Box(
                Modifier
                    .offset(cw * w.x, ch * w.y)
                    .size(cw * w.cw, ch * w.ch)
                    .padding(4.dp)
            ) { widget(w) }
        }
    }
}

/** Las pantallas de juegos usan sus widgets; las demás (inicio, accesos, procesos, Claude, las propias) los generales. */
@Composable
private fun Widget(page: Page, w: WidgetPos, state: AppState) {
    when (page.game) {
        "race" -> state.race?.let { RaceWidget(w.w, it) }
        "minecraft" -> state.mc?.let { McWidget(w.w, it) }
        else -> PcWidget(w.w, state, w.hide)
    }
}
