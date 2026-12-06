package com.tomas.phonebox.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.rotate
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tomas.phonebox.DeviceBattery

private fun icon(kind: String) = when (kind) {
    "pc" -> "💻"
    "gamepad" -> "🎮"
    "mouse" -> "🖱️"
    "keyboard" -> "⌨️"
    "watch" -> "⌚"
    "speaker" -> "🔊"
    else -> "🎧"
}

/**
 * ↻ al lado del título: el agente lee en el acto (también los receptores 2.4 GHz). Gira hasta que
 * llega la lista (como mucho 6 s).
 */
@Composable
internal fun BatteryRefresh(list: List<DeviceBattery>?) {
    val send = LocalSend.current
    var since by remember { mutableLongStateOf(0L) }
    val spinning = since != 0L
    // Llegó la lista: se deja de girar (no antes de 0,6 s, para que se vea que hizo algo).
    LaunchedEffect(list) {
        if (since != 0L) {
            delay((600 - (System.currentTimeMillis() - since)).coerceAtLeast(0))
            since = 0L
        }
    }
    LaunchedEffect(since) {
        if (since != 0L) {
            delay(6000)
            since = 0L
        }
    }
    val angle by if (spinning) {
        rememberInfiniteTransition(label = "refresh").animateFloat(
            0f, 360f, infiniteRepeatable(tween(800, easing = LinearEasing)), label = "angle",
        )
    } else {
        remember { mutableFloatStateOf(0f) }
    }
    Box(
        Modifier
            .size(30.dp)
            .clip(CircleShape)
            .clickable(enabled = !spinning) {
                since = System.currentTimeMillis()
                send("""{"t":"batteries_refresh"}""")
            },
        contentAlignment = Alignment.Center,
    ) {
        Text("↻", color = if (spinning) Accent else TextDim, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.rotate(angle))
    }
}

/**
 * Widget "batteries": batería de los inalámbricos de la PC (lo Bluetooth que Windows informa y la
 * propia batería si es una notebook). Lo calcula el agente (battery.rs) mientras se ve.
 */
@Composable
internal fun BatteryList(list: List<DeviceBattery>?) {
    if (list == null) {
        return AutoText("Buscando dispositivos…", Modifier.fillMaxSize(0.8f), TextDim, FontWeight.Normal, mono = false)
    }
    if (list.isEmpty()) {
        return EmptyHint(
            "Sin dispositivos",
            "Acá aparecen los auriculares, joysticks, teclados y mouse de la PC que informan su batería (Bluetooth y receptores 2.4 GHz compatibles).",
        )
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(list, key = { it.name }) { d ->
            val level = d.level
            val color = when {
                d.charging -> Good
                level == null -> TextDim
                level <= 15 -> Bad
                level <= 30 -> Warn
                else -> Accent
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(icon(d.kind), fontSize = 22.sp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(d.name, color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(
                            when {
                                level != null -> (if (d.charging) "⚡ " else "") + "$level%"
                                d.charging -> "⚡ cargando"
                                else -> "dormido · movelo"
                            },
                            color = color, fontSize = if (level == null) 13.sp else 15.sp, fontWeight = FontWeight.Bold,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(Track)) {
                        if (level != null) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth(level.coerceIn(0, 100) / 100f).clip(RoundedCornerShape(50)).background(color))
                        }
                    }
                }
            }
        }
    }
}
