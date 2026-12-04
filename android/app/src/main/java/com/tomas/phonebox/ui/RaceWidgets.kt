package com.tomas.phonebox.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tomas.phonebox.RaceData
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

private fun deltaColor(d: Float?) = when {
    d == null || abs(d) < 0.005f -> TextMain
    d < 0 -> Good
    else -> Bad
}

@Composable
internal fun RaceWidget(id: String, d: RaceData) {
    val shift = d.rpm >= d.shiftRpm
    when (id) {
        "shift_lights" -> Tile(null) { ShiftLights(d.rpm, d.shiftRpm) }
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
        else -> Tile(id) {}
    }
}

@Composable
private fun ShiftLights(rpm: Float, shiftRpm: Float) {
    val count = 10
    val start = shiftRpm * 0.75f
    val frac = ((rpm - start) / (shiftRpm - start)).coerceIn(0f, 1f)
    val lit = (frac * count).toInt()
    val shiftNow = rpm >= shiftRpm
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val dot = minOf(maxHeight * 0.85f, maxWidth / (count * 1.4f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            for (k in 0 until count) {
                val on = shiftNow || k < lit
                val color: Color = when {
                    !on -> Track
                    shiftNow -> Accent // todas azules: ¡cambiá!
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
