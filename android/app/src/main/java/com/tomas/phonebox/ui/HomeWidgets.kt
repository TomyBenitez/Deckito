package com.tomas.phonebox.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.tomas.phonebox.AppState
import com.tomas.phonebox.MEDIA_ART_PREFIX
import com.tomas.phonebox.MediaState
import com.tomas.phonebox.PcStats
import com.tomas.phonebox.WeatherInfo
import com.tomas.phonebox.WeatherRepo
import com.tomas.phonebox.weatherText
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val Es = Locale("es", "AR")

/** Hora actual que se actualiza justo al cambiar cada segundo. */
@Composable
internal fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000 - now % 1000)
        }
    }
    return now
}

// ---------- reloj, fecha y batería ----------

internal class Battery(val pct: Int, val charging: Boolean)

/** Batería del celular (el aviso del sistema es "pegajoso": llega el valor actual en el acto). */
@Composable
internal fun rememberBattery(): Battery? {
    val ctx = LocalContext.current
    var battery by remember { mutableStateOf<Battery?>(null) }
    DisposableEffect(ctx) {
        fun parse(i: Intent): Battery? {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level < 0 || scale <= 0) return null
            val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            return Battery(level * 100 / scale, status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                battery = parse(i)
            }
        }
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
            ?.let { battery = parse(it) }
        onDispose { ctx.unregisterReceiver(receiver) }
    }
    return battery
}

/** Hora grande con los segundos chiquitos al lado, fecha larga y arriba conexión + batería. */
@Composable
internal fun HomeClock(state: AppState) {
    val now = rememberNow()
    val battery = rememberBattery()
    val date = Date(now)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.weight(0.6f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(8.dp)) { drawCircle(if (state.connected) Good else Bad) }
            Spacer(Modifier.width(8.dp))
            Text(if (state.connected) "PC conectada · ${state.via ?: ""}" else "PC no conectada", color = TextDim, fontSize = 14.sp, maxLines = 1)
            if (battery != null) {
                Text("  ·  ", color = TextDim, fontSize = 14.sp)
                BatteryIcon(battery, Modifier.size(22.dp, 12.dp))
                Spacer(Modifier.width(6.dp))
                Text("${battery.pct}%", color = TextDim, fontSize = 14.sp)
            }
        }
        BigTime(
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(date),
            SimpleDateFormat("ss", Locale.getDefault()).format(date),
            Modifier.weight(3f).fillMaxWidth(),
        )
        AutoText(
            SimpleDateFormat("EEEE, d 'de' MMMM", Es).format(date),
            Modifier.weight(0.9f).fillMaxWidth(),
            TextMain,
            FontWeight.Normal,
            mono = false,
            align = Alignment.CenterStart,
        )
    }
}

/** "17:55" del tamaño que entre, con los segundos al 30 % arriba a la derecha. */
@Composable
private fun BigTime(hm: String, ss: String, modifier: Modifier) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.CenterStart) {
        val density = LocalDensity.current
        // Ancho aproximado por carácter de la fuente fina: 0,58 em; los segundos ocupan ~0,4 del total.
        val byW = constraints.maxWidth / (hm.length * 0.58f + 2 * 0.58f * 0.3f + 0.3f)
        val px = minOf(constraints.maxHeight * 0.95f, byW)
        val big = with(density) { px.toSp() }
        Row(verticalAlignment = Alignment.Top) {
            Text(hm, color = TextMain, fontSize = big, lineHeight = big, fontWeight = FontWeight.Light, maxLines = 1, softWrap = false)
            Text(
                ss,
                color = TextDim,
                fontSize = big * 0.3f,
                lineHeight = big * 0.3f,
                fontWeight = FontWeight.Light,
                modifier = Modifier.padding(start = 6.dp, top = with(density) { (px * 0.12f).toDp() }),
            )
        }
    }
}

@Composable
private fun BatteryIcon(b: Battery, modifier: Modifier) {
    val color = when {
        b.charging -> Good
        b.pct <= 15 -> Bad
        else -> TextDim
    }
    Canvas(modifier) {
        val nub = size.width * 0.1f
        val w = size.width - nub
        val stroke = 1.5.dp.toPx()
        drawRoundRect(color, Offset(stroke / 2, stroke / 2), Size(w - stroke, size.height - stroke), CornerRadius(3.dp.toPx()), style = Stroke(stroke))
        drawRect(color, Offset(w, size.height * 0.3f), Size(nub, size.height * 0.4f))
        val pad = stroke * 2
        drawRect(color, Offset(pad, pad), Size((w - 2 * pad) * b.pct / 100f, size.height - 2 * pad))
    }
}

// ---------- clima ----------

@Composable
internal fun HomeWeather() {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(WeatherRepo.hasPermission(ctx)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        val activity = ctx as? android.app.Activity
        if (ok) {
            WeatherRepo.refreshIfStale(ctx, force = true)
        } else if (activity != null &&
            !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(activity, android.Manifest.permission.ACCESS_COARSE_LOCATION)
        ) {
            // Rechazado para siempre (o el sistema ya no muestra el cartel): a la configuración de la app.
            runCatching {
                ctx.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(android.net.Uri.fromParts("package", ctx.packageName, null)),
                )
            }
        }
    }
    val info by WeatherRepo.state.collectAsState()
    val error by WeatherRepo.error.collectAsState()
    // El permiso se puede dar después desde la configuración: se vuelve a mirar seguido.
    LaunchedEffect(Unit) {
        var tick = 0
        while (true) {
            val now = WeatherRepo.hasPermission(ctx)
            if (now && !granted) WeatherRepo.refreshIfStale(ctx, force = true)
            granted = now
            if (tick % 30 == 0) WeatherRepo.refreshIfStale(ctx)
            tick++
            delay(2_000)
        }
    }
    val w = info
    // Tocar: sin permiso lo pide (para la ubicación exacta en vez de la de la IP); con la ubicación
    // apagada abre esa configuración.
    val onTap = {
        when {
            !granted -> ask.launch(android.Manifest.permission.ACCESS_COARSE_LOCATION)
            !WeatherRepo.locationEnabled(ctx) -> runCatching {
                ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }.let { }
            else -> WeatherRepo.refreshIfStale(ctx, force = true)
        }
    }
    Box(Modifier.fillMaxSize().clickable(onClick = onTap)) {
        when {
            w == null -> AutoText(
                error ?: if (!granted) "Buscando el clima… (tocá para usar tu ubicación)" else "Buscando el clima…",
                Modifier.fillMaxSize(0.8f), TextDim, FontWeight.Normal, mono = false, align = Alignment.CenterStart,
            )
            else -> WeatherRow(w)
        }
    }
}

@Composable
private fun WeatherRow(w: WeatherInfo) {
    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        WeatherIcon(w.code, w.day, Modifier.fillMaxHeight(0.9f).aspectRatio(1f))
        Spacer(Modifier.width(10.dp))
        AutoText("${w.temp.roundToInt()}°", Modifier.fillMaxHeight(0.85f).width(IntrinsicTempWidth), weight = FontWeight.Light,
            mono = false, align = Alignment.CenterStart)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Center) {
            val head = listOfNotNull(weatherText(w.code), w.city).joinToString(" · ")
            AutoText(head, Modifier.weight(1f).fillMaxWidth(), TextMain, FontWeight.Normal, mono = false, align = Alignment.CenterStart)
            val sub = listOfNotNull(
                if (w.max != null && w.min != null) "↑${w.max.roundToInt()}° ↓${w.min.roundToInt()}°" else null,
                w.feels?.let { "Sensación ${it.roundToInt()}°" },
            ).joinToString(" · ")
            AutoText(sub, Modifier.weight(0.8f).fillMaxWidth(), TextDim, FontWeight.Normal, mono = false, align = Alignment.CenterStart)
        }
    }
}

private val IntrinsicTempWidth = 62.dp

private enum class Sky { SUN, PARTLY, CLOUD, FOG, RAIN, SNOW, STORM }

private fun sky(code: Int) = when (code) {
    0, 1 -> Sky.SUN
    2 -> Sky.PARTLY
    3 -> Sky.CLOUD
    45, 48 -> Sky.FOG
    in 51..67, in 80..82 -> Sky.RAIN
    in 71..77, 85, 86 -> Sky.SNOW
    in 95..99 -> Sky.STORM
    else -> Sky.CLOUD
}

/** Íconos de línea dibujados a mano (sol/luna, nubes, lluvia, nieve, tormenta, niebla). */
@Composable
private fun WeatherIcon(code: Int, day: Boolean, modifier: Modifier) {
    val kind = sky(code)
    Canvas(modifier.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)) {
        val s = size.minDimension
        val stroke = Stroke(width = s * 0.06f, cap = StrokeCap.Round)
        val c = TextMain
        when (kind) {
            Sky.SUN -> if (day) sun(Offset(s / 2, s / 2), s * 0.2f, c, stroke) else moon(Offset(s / 2, s / 2), s * 0.28f, c, stroke)
            Sky.PARTLY -> {
                if (day) sun(Offset(s * 0.35f, s * 0.35f), s * 0.14f, c, stroke) else moon(Offset(s * 0.38f, s * 0.35f), s * 0.2f, c, stroke)
                cloud(Offset(s * 0.58f, s * 0.64f), s * 0.62f, c, stroke)
            }
            Sky.CLOUD -> cloud(Offset(s / 2, s * 0.55f), s * 0.8f, c, stroke)
            Sky.FOG -> for (k in 0..2) {
                val y = s * (0.35f + k * 0.15f)
                drawLine(c, Offset(s * (0.15f + k * 0.05f), y), Offset(s * (0.85f - k * 0.05f), y), stroke.width, StrokeCap.Round)
            }
            Sky.RAIN, Sky.SNOW, Sky.STORM -> {
                cloud(Offset(s / 2, s * 0.42f), s * 0.8f, c, stroke)
                for (k in 0..2) {
                    val x = s * (0.32f + k * 0.18f)
                    when (kind) {
                        Sky.RAIN -> drawLine(c, Offset(x, s * 0.7f), Offset(x - s * 0.06f, s * 0.88f), stroke.width, StrokeCap.Round)
                        Sky.SNOW -> drawCircle(c, s * 0.035f, Offset(x - s * 0.03f, s * 0.8f))
                        else -> {}
                    }
                }
                if (kind == Sky.STORM) {
                    val bolt = Path().apply {
                        moveTo(s * 0.54f, s * 0.62f)
                        lineTo(s * 0.44f, s * 0.8f)
                        lineTo(s * 0.56f, s * 0.8f)
                        lineTo(s * 0.46f, s * 0.97f)
                    }
                    drawPath(bolt, Warn, style = stroke)
                }
            }
        }
    }
}

private fun DrawScope.sun(c: Offset, r: Float, color: Color, stroke: Stroke) {
    drawCircle(color, r, c, style = stroke)
    for (k in 0 until 8) {
        val a = k * PI.toFloat() / 4
        val d = Offset(cos(a), sin(a))
        drawLine(color, c + d * (r * 1.5f), c + d * (r * 2.1f), stroke.width, StrokeCap.Round)
    }
}

private fun DrawScope.moon(c: Offset, r: Float, color: Color, stroke: Stroke) {
    val full = Path().apply { addOval(Rect(c, r)) }
    val bite = Path().apply { addOval(Rect(c + Offset(r * 0.55f, -r * 0.35f), r * 0.85f)) }
    drawPath(Path.combine(PathOperation.Difference, full, bite), color, style = stroke)
}

/**
 * Nube centrada en `c`, de ancho `w`. Borra lo que tenga detrás (el sol) para que se vea el fondo de
 * la tarjeta, sea cual sea el tema: el Canvas del ícono va en una capa propia (Offscreen).
 */
private fun DrawScope.cloud(c: Offset, w: Float, color: Color, stroke: Stroke) {
    val h = w * 0.42f
    val left = c.x - w / 2
    val bottom = c.y + h / 2
    val shape = Path().apply {
        addRoundRect(androidx.compose.ui.geometry.RoundRect(left, bottom - h * 0.55f, left + w, bottom, CornerRadius(h * 0.28f)))
    }
    val puff1 = Path().apply { addOval(Rect(Offset(left + w * 0.33f, bottom - h * 0.5f), w * 0.2f)) }
    val puff2 = Path().apply { addOval(Rect(Offset(left + w * 0.62f, bottom - h * 0.6f), w * 0.25f)) }
    val cloud = Path.combine(PathOperation.Union, Path.combine(PathOperation.Union, shape, puff1), puff2)
    drawPath(cloud, Color.Black, blendMode = BlendMode.Clear)
    drawPath(cloud, color, style = stroke)
}

// ---------- multimedia de la PC ----------

/** Lo que suena en la PC (Spotify, YouTube…), con carátula, progreso, controles y volumen. */
@Composable
internal fun HomeMedia(m: MediaState?) {
    val send = LocalSend.current
    fun cmd(c: String) = send("""{"t":"media_cmd","cmd":"$c"}""")
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val unit = (maxHeight.value / 16f).coerceIn(11f, 26f)
        Column(Modifier.fillMaxSize()) {
            if (m?.title == null) {
                Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .fillMaxHeight(0.8f)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Track),
                        contentAlignment = Alignment.Center,
                    ) { Canvas(Modifier.fillMaxSize(0.4f)) { noteIcon(TextDim) } }
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text("MULTIMEDIA", color = TextDim, fontSize = (unit * 0.7f).sp, letterSpacing = 2.sp)
                        Text("No suena nada", color = TextMain, fontSize = (unit * 1.4f).sp, fontWeight = FontWeight.Bold)
                        Text("Poné música o un video en la PC", color = TextDim, fontSize = unit.sp)
                    }
                }
            } else {
                Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val art = m.art?.let { LocalTextures.current[MEDIA_ART_PREFIX + it] }
                    Box(
                        Modifier
                            .fillMaxHeight(0.92f)
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Track),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (art != null) {
                            androidx.compose.foundation.Image(art, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        } else {
                            Canvas(Modifier.fillMaxSize(0.4f)) { noteIcon(TextDim) }
                        }
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text((m.app ?: "Multimedia").uppercase(), color = Accent, fontSize = (unit * 0.7f).sp, letterSpacing = 2.sp, maxLines = 1)
                        Text(m.title, color = TextMain, fontSize = (unit * 1.3f).sp, lineHeight = (unit * 1.5f).sp,
                            fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val sub = listOfNotNull(m.artist, m.album).joinToString(" · ")
                        if (sub.isNotEmpty()) Text(sub, color = TextDim, fontSize = unit.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Progress(m, unit) { secs -> send("""{"t":"media_cmd","cmd":"seek","to":$secs}""") }
            }
            Spacer(Modifier.height(4.dp))
            Controls(
                m, unit, ::cmd,
                seekBy = { d -> send("""{"t":"media_cmd","cmd":"seek_by","d":$d}""") },
                setVolume = { v -> send("""{"t":"media_cmd","cmd":"volume","v":$v}""") },
                setMute = { on -> send("""{"t":"media_cmd","cmd":"mute","on":$on}""") },
            )
        }
    }
}

private fun mmss(s: Int) = "%d:%02d".format(s / 60, s % 60)

/**
 * Progreso. Si la app lo permite, se toca o se arrastra para adelantar/atrasar: mientras se
 * arrastra muestra el tiempo elegido, y después lo mantiene hasta que llega la posición nueva.
 */
@Composable
private fun Progress(m: MediaState, unit: Float, seek: (Int) -> Unit) {
    val dur = m.dur ?: return
    rememberNow() // para que avance cada segundo
    var dragging by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<Int?>(null) }
    var chosenAt by remember { mutableLongStateOf(0L) }
    if (!dragging && chosen != null && m.at != chosenAt) chosen = null
    val elapsed = if (m.playing) ((SystemClock.elapsedRealtime() - m.at) / 1000).toInt() else 0
    val pos = chosen ?: ((m.pos ?: 0) + elapsed).coerceIn(0, dur)
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        if (m.canSeek && dur > 0) {
            ThinSlider(
                value = pos * 100f / dur,
                onChange = { pct ->
                    dragging = true
                    chosen = (pct / 100f * dur).roundToInt()
                },
                onDone = {
                    chosen?.let(seek)
                    chosenAt = m.at
                    dragging = false
                },
                modifier = Modifier.fillMaxWidth(),
                thumb = 6.dp,
            )
        } else {
            Bar(if (dur > 0) pos.toFloat() / dur else 0f, TextMain, height = 4.dp)
        }
        Row(Modifier.fillMaxWidth()) {
            Text(mmss(pos), color = TextDim, fontSize = (unit * 0.75f).sp)
            Spacer(Modifier.weight(1f))
            Text(mmss(dur), color = TextDim, fontSize = (unit * 0.75f).sp)
        }
    }
}

@Composable
private fun Controls(
    m: MediaState?,
    unit: Float,
    cmd: (String) -> Unit,
    seekBy: (Int) -> Unit,
    setVolume: (Int) -> Unit,
    setMute: (Boolean) -> Unit,
) {
    val btn = (unit * 2.6f).dp
    val has = m?.title != null
    val seek = has && m!!.canSeek
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        // Anterior: si la app no tiene "anterior", el agente vuelve al principio.
        RoundButton(btn * 0.8f, has && (m!!.canPrev || m.canSeek), null, { cmd("prev") }) { prevIcon(TextMain) }
        SkipButton(btn * 0.8f, "-10", seek, unit) { seekBy(-10) }
        RoundButton(btn, has && m!!.canToggle, Track, { cmd("toggle") }) {
            if (m?.playing == true) pauseIcon(TextMain) else playIcon(TextMain)
        }
        SkipButton(btn * 0.8f, "+10", seek, unit) { seekBy(10) }
        RoundButton(btn * 0.8f, has && m!!.canNext, null, { cmd("next") }) { nextIcon(TextMain) }
        Spacer(Modifier.width(16.dp))
        Volume(m, unit, setVolume, setMute, Modifier.weight(1f))
    }
}

/**
 * Toque de botón: se achica y rebota (aunque el toque sea cortito) y da una vibración mínima
 * (CLOCK_TICK, la más suave; respeta si la vibración táctil está apagada en el sistema).
 */
@Composable
internal fun Modifier.pressable(
    enabled: Boolean,
    onClick: () -> Unit,
    onPop: (suspend () -> Unit)? = null,
    shape: androidx.compose.ui.graphics.Shape = CircleShape,
    pressed: Float = 0.82f,
): Modifier {
    val scale = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    return this
        .graphicsLayer {
            scaleX = scale.value
            scaleY = scale.value
        }
        .clip(shape)
        .clickable(enabled = enabled) {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onClick()
            scope.launch {
                scale.animateTo(pressed, tween(70))
                scale.animateTo(1f, spring(dampingRatio = 0.4f, stiffness = 500f))
            }
            onPop?.let { scope.launch { it() } }
        }
}

@Composable
private fun RoundButton(size: androidx.compose.ui.unit.Dp, enabled: Boolean, bg: Color?, onClick: () -> Unit, icon: DrawScope.() -> Unit) {
    Box(
        Modifier
            .size(size)
            .pressable(enabled, onClick)
            .then(if (bg != null) Modifier.background(bg, CircleShape) else Modifier)
            .alpha(if (enabled) 1f else 0.3f),
        contentAlignment = Alignment.Center,
    ) { Canvas(Modifier.fillMaxSize(0.42f), onDraw = icon) }
}

/** Botón redondo con texto ("-10" / "+10"): atrasa o adelanta 10 segundos. */
@Composable
private fun SkipButton(diameter: androidx.compose.ui.unit.Dp, label: String, enabled: Boolean, unit: Float, onClick: () -> Unit) {
    val back = label.startsWith("-")
    // Al tocarlo, la flecha circular gira un poco hacia su lado y vuelve.
    val spin = remember { Animatable(0f) }
    Box(
        Modifier
            .size(diameter)
            .pressable(enabled, onClick, onPop = {
                spin.animateTo(if (back) -50f else 50f, tween(110))
                spin.animateTo(0f, spring(dampingRatio = 0.5f, stiffness = 300f))
            })
            .alpha(if (enabled) 1f else 0.3f),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize(0.8f).graphicsLayer { rotationZ = spin.value }) {
            val stroke = 1.5.dp.toPx()
            // Arco de 300° abierto arriba, con punta de flecha al final: antihorario para atrasar,
            // horario para adelantar. La punta sigue la tangente del arco.
            val r = size.minDimension / 2 - stroke
            val start = if (back) 255f else 285f
            val sweep = if (back) -300f else 300f
            drawArc(TextDim, start, sweep, false, Offset(center.x - r, center.y - r), Size(2 * r, 2 * r),
                style = Stroke(stroke, cap = StrokeCap.Round))
            val a = Math.toRadians((start + sweep).toDouble())
            val tip = center + Offset((cos(a) * r).toFloat(), (sin(a) * r).toFloat())
            val s = if (back) -1f else 1f
            val tx = (-sin(a) * s).toFloat()
            val ty = (cos(a) * s).toFloat()
            val len = r * 0.35f
            for (deg in listOf(150.0, -150.0)) {
                val c = cos(Math.toRadians(deg)).toFloat()
                val n = sin(Math.toRadians(deg)).toFloat()
                drawLine(TextDim, tip, tip + Offset((tx * c - ty * n) * len, (tx * n + ty * c) * len), stroke, StrokeCap.Round)
            }
        }
        Text(label, color = TextMain, fontSize = (unit * 0.7f).sp, fontWeight = FontWeight.Medium)
    }
}

/** Volumen general de la PC. Mientras se arrastra manda como mucho cada 80 ms. */
@Composable
private fun Volume(m: MediaState?, unit: Float, setVolume: (Int) -> Unit, setMute: (Boolean) -> Unit, modifier: Modifier) {
    val remote = m?.volume ?: return
    var dragging by remember { mutableStateOf(false) }
    var local by remember { mutableFloatStateOf(remote.toFloat()) }
    var lastSent by remember { mutableLongStateOf(0L) }
    val shown = if (dragging) local else remote.toFloat()
    val muted = m.muted
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size((unit * 1.8f).dp)
                .pressable(true, { setMute(!muted) }),
            contentAlignment = Alignment.Center,
        ) { Canvas(Modifier.fillMaxSize(0.7f)) { speakerIcon(TextDim, if (muted) 0 else remote) } }
        ThinSlider(
            value = shown,
            onChange = { v ->
                dragging = true
                local = v
                val now = SystemClock.elapsedRealtime()
                if (now - lastSent >= 80) {
                    lastSent = now
                    setVolume(v.roundToInt())
                }
            },
            onDone = {
                setVolume(local.roundToInt())
                dragging = false
            },
            modifier = Modifier.weight(1f),
        )
        Text("${shown.roundToInt()}", color = TextDim, fontSize = (unit * 0.8f).sp, modifier = Modifier.width((unit * 2.2f).dp).padding(start = 6.dp))
    }
}

/** Barra fina (0–100) con tirador redondo, como la del progreso. Se toca o se arrastra. */
@Composable
private fun ThinSlider(
    value: Float,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier,
    thumb: androidx.compose.ui.unit.Dp = 7.dp,
) {
    val change by rememberUpdatedState(onChange)
    val done by rememberUpdatedState(onDone)
    val density = LocalDensity.current
    val r = with(density) { thumb.toPx() }
    fun at(x: Float, width: Int) = ((x - r) / (width - 2 * r)).coerceIn(0f, 1f) * 100f
    Canvas(
        modifier
            .height(32.dp)
            .pointerInput(Unit) {
                detectTapGestures { o ->
                    change(at(o.x, size.width))
                    done()
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { o -> change(at(o.x, size.width)) },
                    onDragEnd = { done() },
                    onDragCancel = { done() },
                ) { c, _ ->
                    c.consume()
                    change(at(c.position.x, size.width))
                }
            },
    ) {
        val y = size.height / 2
        val h = 4.dp.toPx()
        val x = r + (size.width - 2 * r) * value.coerceIn(0f, 100f) / 100f
        drawRoundRect(Track, Offset(r, y - h / 2), Size(size.width - 2 * r, h), CornerRadius(h / 2))
        drawRoundRect(TextMain, Offset(r, y - h / 2), Size(x - r, h), CornerRadius(h / 2))
        drawCircle(TextMain, r, Offset(x, y))
    }
}

// Íconos de los controles (dibujados: los de Material que vienen con Compose no los tienen).

private fun DrawScope.playIcon(c: Color) {
    drawPath(Path().apply {
        moveTo(size.width * 0.18f, 0f)
        lineTo(size.width, size.height / 2)
        lineTo(size.width * 0.18f, size.height)
        close()
    }, c)
}

private fun DrawScope.pauseIcon(c: Color) {
    val w = size.width * 0.3f
    drawRect(c, Offset(size.width * 0.08f, 0f), Size(w, size.height))
    drawRect(c, Offset(size.width * 0.92f - w, 0f), Size(w, size.height))
}

private fun DrawScope.nextIcon(c: Color) {
    drawPath(Path().apply {
        moveTo(0f, 0f)
        lineTo(size.width * 0.75f, size.height / 2)
        lineTo(0f, size.height)
        close()
    }, c)
    drawRect(c, Offset(size.width * 0.8f, 0f), Size(size.width * 0.18f, size.height))
}

private fun DrawScope.prevIcon(c: Color) {
    drawRect(c, Offset(size.width * 0.02f, 0f), Size(size.width * 0.18f, size.height))
    drawPath(Path().apply {
        moveTo(size.width, 0f)
        lineTo(size.width * 0.25f, size.height / 2)
        lineTo(size.width, size.height)
        close()
    }, c)
}

private fun DrawScope.speakerIcon(c: Color, volume: Int) {
    val w = size.width
    val h = size.height
    drawPath(Path().apply {
        moveTo(0f, h * 0.35f)
        lineTo(w * 0.22f, h * 0.35f)
        lineTo(w * 0.5f, h * 0.1f)
        lineTo(w * 0.5f, h * 0.9f)
        lineTo(w * 0.22f, h * 0.65f)
        lineTo(0f, h * 0.65f)
        close()
    }, c)
    val stroke = Stroke(w * 0.08f, cap = StrokeCap.Round)
    if (volume == 0) {
        drawLine(c, Offset(w * 0.65f, h * 0.35f), Offset(w * 0.95f, h * 0.65f), stroke.width, StrokeCap.Round)
        drawLine(c, Offset(w * 0.95f, h * 0.35f), Offset(w * 0.65f, h * 0.65f), stroke.width, StrokeCap.Round)
        return
    }
    drawArc(c, -45f, 90f, false, Offset(w * 0.35f, h * 0.3f), Size(w * 0.4f, h * 0.4f), style = stroke)
    if (volume > 50) drawArc(c, -45f, 90f, false, Offset(w * 0.25f, h * 0.12f), Size(w * 0.7f, h * 0.76f), style = stroke)
}

private fun DrawScope.noteIcon(c: Color) {
    val w = size.width
    val h = size.height
    drawCircle(c, w * 0.17f, Offset(w * 0.3f, h * 0.8f))
    drawRect(c, Offset(w * 0.4f, h * 0.1f), Size(w * 0.08f, h * 0.7f))
    drawPath(Path().apply {
        moveTo(w * 0.4f, h * 0.1f)
        lineTo(w * 0.85f, h * 0.25f)
        lineTo(w * 0.85f, h * 0.4f)
        lineTo(w * 0.48f, h * 0.27f)
        close()
    }, c)
}

// ---------- estadísticas en una tira ----------

private val CpuColor get() = T.chart[0]
private val GpuColor get() = T.chart[1]
private val RamColor get() = T.chart[2]
private val NetColor get() = T.chart[3]

/** CPU, GPU, RAM y red en columnas: título de color, valor grande, detalle y gráfico chico. */
@Composable
internal fun HomeStats(
    pc: PcStats, history: List<PcStats>, gb: (Long) -> String, rate: (Long) -> String,
    hide: Set<String> = emptySet(),
) {
    // `hide` (del panel web): "cpu", "gpu", "ram", "net". Si se ocultaron todas, se muestran todas.
    val show = { k: String -> k !in hide || hide.containsAll(STAT_KEYS) }
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        if (show("cpu")) StatColumn("CPU", CpuColor, "${pc.cpu.roundToInt()}%", pc.cpuTemp?.let { "${it.roundToInt()} °C" }, history.map { it.cpu }, 100f, Modifier.weight(1f))
        if (show("gpu")) StatColumn(
            "GPU", GpuColor, pc.gpu?.let { "${it.roundToInt()}%" } ?: "–",
            listOfNotNull(
                pc.gpuTemp?.let { "${it.roundToInt()} °C" },
                if (pc.vramUsed != null && pc.vramTotal != null) "VRAM ${gb(pc.vramUsed)} / ${gb(pc.vramTotal)} GB" else null,
            ).joinToString(" · ").ifEmpty { null },
            history.map { it.gpu ?: 0f }, 100f, Modifier.weight(1f),
        )
        val ramPct = if (pc.ramTotal > 0) pc.ramUsed * 100f / pc.ramTotal else 0f
        if (show("ram")) StatColumn(
            "RAM", RamColor, "${ramPct.roundToInt()}%", "${gb(pc.ramUsed)} / ${gb(pc.ramTotal)} GB",
            history.map { if (it.ramTotal > 0) it.ramUsed * 100f / it.ramTotal else 0f }, 100f, Modifier.weight(1f),
        )
        // La red no tiene techo: se escala a lo más alto del último minuto.
        if (show("net")) StatColumn(
            "RED", NetColor, "↓ ${rate(pc.netRx)}", "↑ ${rate(pc.netTx)}",
            history.map { it.netRx.toFloat() }, null, Modifier.weight(1f),
        )
    }
}

private val STAT_KEYS = setOf("cpu", "gpu", "ram", "net")

@Composable
private fun StatColumn(label: String, color: Color, value: String, sub: String?, values: List<Float>, max: Float?, modifier: Modifier) {
    Column(modifier.fillMaxHeight()) {
        Text(label, color = color, fontSize = 13.sp, letterSpacing = 3.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        AutoText(value, Modifier.weight(1.3f).fillMaxWidth(), mono = false, align = Alignment.CenterStart)
        if (sub != null) {
            AutoText(sub, Modifier.weight(0.55f).fillMaxWidth(), TextDim, FontWeight.Normal, mono = false, align = Alignment.CenterStart)
        }
        Sparkline(listOf(values to color), Modifier.weight(0.9f).fillMaxWidth(), max)
    }
}
