package com.tomas.phonebox.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tomas.phonebox.RaceData
import com.tomas.phonebox.RelCar
import kotlinx.coroutines.delay
import kotlin.math.abs

private fun gearText(g: Int) = when {
    g < 0 -> "R"
    g == 0 -> "N"
    else -> g.toString()
}

private fun tempColor(v: Float?, hot: Float) = when {
    v == null -> TextMain
    v >= hot -> Bad
    v >= hot - 10 -> Warn
    else -> TextMain
}

/** RPM en la que el juego pide cambiar: cuando parpadean sus luces (iRacing) o el punto de cambio. */
private val RaceData.cueRpm get() = slBlink ?: slLast ?: shiftRpm

private fun deltaColor(d: Float?) = when {
    d == null || abs(d) < 0.005f -> TextMain
    d < 0 -> Good
    else -> Bad
}

@Composable
internal fun RaceWidget(id: String, d: RaceData) {
    val shift = d.rpm >= d.cueRpm
    when (id) {
        "shift_lights" -> Tile(null) { ShiftLights(d) }
        "rpm_bar" -> Tile(null) {
            // Suavizado de la barra entre paquetes.
            val frac by animateFloatAsState(d.rpm / d.rpmMax, tween(50), label = "rpm")
            Bar(frac, if (shift) Accent else Good, height = 14.dp)
        }
        "gear" -> Tile(null) { AutoText(gearText(d.gear), Modifier.fillMaxSize(), if (shift) Accent else TextMain, FontWeight.Black) }
        "speed" -> Tile("KM/H") { AutoText("${d.speed.toInt()}", Modifier.fillMaxSize()) }
        "rpm" -> Tile("RPM") { AutoText("${d.rpm.toInt()}", Modifier.fillMaxSize(), if (shift) Accent else TextMain) }
        "water" -> Tile("AGUA") { AutoText(fmt(d.water, 0, "°"), Modifier.fillMaxSize(), tempColor(d.water, 105f)) }
        "oil" -> Tile("ACEITE") { AutoText(fmt(d.oil, 0, "°"), Modifier.fillMaxSize(), tempColor(d.oil, 125f)) }
        "fuel" -> Tile("COMBUSTIBLE") {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                AutoText(fmt(d.fuel, 1, " L"), Modifier.weight(2f).fillMaxWidth())
                if (d.fuelLaps != null) {
                    AutoText("${fmt(d.fuelLaps, 1)} vueltas", Modifier.weight(1f).fillMaxWidth(), TextDim, FontWeight.Normal)
                }
            }
        }
        "delta" -> Tile("DELTA") {
            AutoText(d.delta?.let { (if (it > 0) "+" else "") + fmt(it, 3) } ?: "–", Modifier.fillMaxSize(), deltaColor(d.delta))
        }
        "lap" -> Tile("VUELTA") { AutoText(d.lap ?: "–", Modifier.fillMaxSize()) }
        "best" -> Tile("MEJOR") { AutoText(d.best ?: "–", Modifier.fillMaxSize(), Good) }
        "pos" -> Tile("POS") { AutoText(d.pos?.let { "P$it" } ?: "–", Modifier.fillMaxSize()) }
        "incidents" -> Tile("INCIDENTES") {
            val n = d.inc
            val lim = d.incLimit
            val color = when {
                n == null || lim == null -> TextMain
                n >= lim -> Bad
                n >= lim * 0.75f -> Warn
                else -> TextMain
            }
            AutoText(n?.let { if (lim != null) "${it}x / ${lim}x" else "${it}x" } ?: "–", Modifier.fillMaxSize(), color)
        }
        "pedals" -> Tile("PEDALES") { Pedals(d) }
        "radar" -> Tile(null) { Radar(d.lr) }
        "relative" -> Tile(null) {
            Column(Modifier.fillMaxSize()) {
                RelRow("▲", d.ahead, Modifier.weight(1f))
                RelRow("▼", d.behind, Modifier.weight(1f))
            }
        }
        else -> Tile(id) {}
    }
}

/**
 * Luces como las del juego: con los puntos del auto (iRacing manda primera luz, todas prendidas y
 * parpadeo, por marcha) se prenden igual que en el sim y parpadean cuando hay que cambiar. Sin esos
 * datos (RaceRoom), del 75 % del punto de cambio hasta el punto de cambio.
 */
@Composable
private fun ShiftLights(d: RaceData) {
    val count = 10
    val last = d.slLast ?: d.shiftRpm
    val first = d.slFirst?.takeIf { it < last } ?: (last * 0.75f)
    val rpm = d.rpm
    val lit = when {
        rpm < first -> 0
        rpm >= last -> count
        else -> (1 + ((rpm - first) / (last - first) * (count - 1)).toInt()).coerceAtMost(count)
    }
    val blinking = rpm >= d.cueRpm
    var flashOn by remember { mutableStateOf(true) }
    LaunchedEffect(blinking) {
        flashOn = true
        while (blinking) {
            delay(90)
            flashOn = !flashOn
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val dot = minOf(maxHeight * 0.85f, maxWidth / (count * 1.4f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            for (k in 0 until count) {
                val on = if (blinking) flashOn else k < lit
                val color: Color = when {
                    !on -> Track
                    k < 4 -> Good
                    k < 7 -> Warn
                    else -> Bad
                }
                Box(
                    Modifier
                        .size(dot)
                        .clip(CircleShape)
                        .background(color)
                )
            }
        }
    }
}

/** Traza de acelerador (verde) y freno (rojo; amarillo con ABS) de los últimos 5 s, y barras del valor actual. */
@Composable
private fun Pedals(d: RaceData) {
    val cur by rememberUpdatedState(d)
    val n = 150 // 5 s a 30 Hz
    val thr = remember { FloatArray(n) }
    val brk = remember { FloatArray(n) }
    val abs = remember { BooleanArray(n) }
    var head by remember { mutableIntStateOf(0) }
    // Muestras a ritmo fijo (no por paquete: si el auto está quieto no llegan datos y la traza igual corre).
    LaunchedEffect(Unit) {
        while (true) {
            delay(33)
            val i = head % n
            thr[i] = (cur.thr ?: 0) / 100f
            brk[i] = (cur.brk ?: 0) / 100f
            abs[i] = cur.abs
            head++
        }
    }
    val thrColor = Good
    val brkColor = Bad
    val absColor = Warn
    val grid = Track
    Row(Modifier.fillMaxSize()) {
        Canvas(
            Modifier
                .weight(1f)
                .fillMaxHeight()
        ) {
            val h0 = head // leer el estado acá redibuja solo el Canvas
            val w = size.width
            val h = size.height
            for (k in 0..2) {
                val y = h * k / 2f
                drawLine(grid, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
            }
            val stroke = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            fun trace(values: FloatArray): Path = Path().apply {
                for (j in 0 until n) {
                    val v = values[(h0 + j) % n]
                    val x = w * j / (n - 1)
                    val y = h - v * h
                    if (j == 0) moveTo(x, y) else lineTo(x, y)
                }
            }
            drawPath(trace(thr), thrColor, style = stroke)
            drawPath(trace(brk), brkColor, style = stroke)
            // ABS: tramos del freno en amarillo.
            for (j in 1 until n) {
                val a = (h0 + j - 1) % n
                val b = (h0 + j) % n
                if (abs[b]) {
                    drawLine(
                        absColor,
                        Offset(w * (j - 1) / (n - 1), h - brk[a] * h),
                        Offset(w * j / (n - 1), h - brk[b] * h),
                        strokeWidth = 3.5.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        PedalBar((d.brk ?: 0) / 100f, if (d.abs) absColor else brkColor)
        Spacer(Modifier.width(4.dp))
        PedalBar((d.thr ?: 0) / 100f, thrColor)
    }
}

@Composable
private fun PedalBar(frac: Float, color: Color) {
    val track = Track
    Canvas(
        Modifier
            .width(12.dp)
            .fillMaxHeight()
    ) {
        val r = CornerRadius(3.dp.toPx())
        drawRoundRect(track, cornerRadius = r)
        val fh = size.height * frac.coerceIn(0f, 1f)
        drawRoundRect(color, topLeft = Offset(0f, size.height - fh), size = Size(size.width, fh), cornerRadius = r)
    }
}

/** Tu auto en el medio y los costados en rojo cuando hay alguien (CarLeftRight de iRacing). */
@Composable
private fun Radar(lr: Int?) {
    val on = lr != null && lr > 0
    val left = lr == 2 || lr == 4 || lr == 5
    val right = lr == 3 || lr == 4 || lr == 6
    val carColor = if (on) TextMain else TextDim
    val busy = Bad
    val free = Track
    Canvas(Modifier.fillMaxSize()) {
        val h = size.height
        val w = size.width
        val carW = minOf(w * 0.16f, h * 0.3f)
        val carH = h * 0.8f
        val cx = w / 2f
        val top = (h - carH) / 2f
        val r = CornerRadius(carW * 0.3f)
        drawRoundRect(carColor, Offset(cx - carW / 2f, top), Size(carW, carH), r)
        val gap = carW * 0.35f
        val zoneW = minOf(carW * 0.7f, (w / 2f - carW / 2f - gap) / 2.2f)
        // Por lado: zona de al lado y, si hay dos autos, también la de más afuera.
        fun side(dir: Float, busyNear: Boolean, two: Boolean) {
            val x1 = cx + dir * (carW / 2f + gap + zoneW / 2f) - zoneW / 2f
            val x2 = cx + dir * (carW / 2f + gap * 2f + zoneW * 1.5f) - zoneW / 2f
            drawRoundRect(if (busyNear) busy else free, Offset(x1, top), Size(zoneW, carH), r)
            drawRoundRect(if (two) busy else free.copy(alpha = free.alpha * 0.5f), Offset(x2, top), Size(zoneW, carH), r)
        }
        side(-1f, left, lr == 5)
        side(1f, right, lr == 6)
    }
}

/** "▲ P2 #44 Max Rossi   1.2": rojo si te lleva vuelta, azul si vos se la llevás. */
@Composable
private fun RelRow(arrow: String, c: RelCar?, modifier: Modifier) {
    val color = when {
        c == null -> TextDim
        c.laps > 0 -> Bad
        c.laps < 0 -> Accent
        else -> TextMain
    }
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        AutoText(arrow, Modifier.weight(0.5f).fillMaxHeight(), TextDim)
        val label = c?.let {
            val lap = if (it.laps != 0) " (${if (it.laps > 0) "+" else ""}${it.laps}V)" else ""
            "${it.pos?.let { p -> "P$p " } ?: ""}#${it.num} ${it.name}$lap"
        } ?: "–"
        AutoText(label, Modifier.weight(4f).fillMaxHeight(), color, FontWeight.Normal, mono = false, align = Alignment.CenterStart)
        AutoText(c?.let { fmt(it.gap, 1) } ?: "", Modifier.weight(1.4f).fillMaxHeight(), color, align = Alignment.CenterEnd)
    }
}
