package com.tomas.phonebox.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Elegir tema y color de acento. Panel abajo, sin oscurecer el resto: el cambio se ve en vivo en
 * los widgets de arriba. Tocar fuera del panel lo cierra.
 */
@Composable
internal fun ThemePicker(close: () -> Unit) {
    val send = LocalSend.current
    val current = T
    val def = ThemeState.def
    val light = ThemeState.light
    val accent = ThemeState.accent
    // Se aplica acá en el acto y se manda al agente, que lo guarda y se lo pasa al panel y a los demás.
    fun choose(d: ThemeDef, l: Boolean, a: Color?) {
        ThemeState.apply(d, l, a)
        send(ThemeState.setMessage(d, l, a))
    }
    Box(
        Modifier
            .fillMaxSize()
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = close),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .background(if (current.light) Color(0xF2FFFFFF) else Color(0xF2101116))
                // Los toques dentro del panel no lo cierran.
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .padding(vertical = 14.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Diseño", color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text("Modo claro", color = TextDim, fontSize = 14.sp)
                Spacer(Modifier.width(8.dp))
                Switch(checked = light, onCheckedChange = { choose(def, it, accent) })
                Spacer(Modifier.width(20.dp))
                Button(onClick = close) { Text("Listo") }
            }
            Spacer(Modifier.height(10.dp))
            LazyRow(
                contentPadding = PaddingValues(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(Themes.all, key = { it.id }) { d ->
                    ThemeCard(d.name, d.variant(light), selected = d.id == def.id) { choose(d, light, accent) }
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Acento", color = TextDim, fontSize = 14.sp, modifier = Modifier.width(64.dp))
                for (a in Themes.accents) {
                    AccentDot(a ?: current.accent, auto = a == null, selected = a == accent) {
                        choose(def, light, a)
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemeCard(name: String, t: PbTheme, selected: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(168.dp, 96.dp)
                .clip(RoundedCornerShape(14.dp))
                .border(if (selected) 3.dp else 1.dp, if (selected) Accent else TextDim.copy(alpha = 0.3f), RoundedCornerShape(14.dp))
                .clickable(onClick = onClick),
        ) {
            Canvas(Modifier.fillMaxSize()) { preview(t) }
        }
        Spacer(Modifier.height(6.dp))
        Text(name, color = if (selected) TextMain else TextDim, fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
    }
}

/** Miniatura del tema: fondo y tres tarjetas con un número, una barra y un gráfico. */
private fun DrawScope.preview(t: PbTheme) {
    drawWallpaper(t.wallpaper, size)
    val pad = size.height * 0.1f
    val r = CornerRadius((t.radius.toPx() * 0.45f).coerceAtMost(size.height * 0.15f))
    val cardH = size.height - pad * 2
    val bigW = size.width * 0.5f
    val smallW = size.width - bigW - pad * 3
    val smallH = (cardH - pad) / 2
    val cards = listOf(
        Offset(pad, pad) to Size(bigW, cardH),
        Offset(pad * 2 + bigW, pad) to Size(smallW, smallH),
        Offset(pad * 2 + bigW, pad * 2 + smallH) to Size(smallW, smallH),
    )
    for ((o, s) in cards) {
        when (t.style) {
            CardStyle.GLASS -> {
                drawRoundRect(t.card.copy(alpha = (t.card.alpha * 2f).coerceAtMost(0.6f)), o, s, r)
                drawRoundRect(Color.White.copy(alpha = 0.45f), o, s, r, style = Stroke(1.dp.toPx()))
            }
            CardStyle.NEON -> {
                drawRoundRect(t.card, o, s, r)
                drawRoundRect(t.accent, o, s, r, style = Stroke(1.dp.toPx()))
            }
            CardStyle.OUTLINE -> {
                drawRoundRect(t.card, o, s, r)
                drawRoundRect(t.border, o, s, r, style = Stroke(1.dp.toPx()))
            }
            CardStyle.FLAT -> drawRoundRect(t.card, o, s, r)
        }
        if (t.stripe) drawRect(t.accent, o + Offset(r.x * 0.5f, 0f), Size(s.width - r.x, 1.5f.dp.toPx()))
    }
    // Contenido: "número" grande, barra con acento y una línea de gráfico.
    val (o0, s0) = cards[0]
    drawRoundRect(t.text, o0 + Offset(s0.width * 0.15f, s0.height * 0.25f), Size(s0.width * 0.5f, s0.height * 0.18f), CornerRadius(3f))
    drawRoundRect(t.textDim, o0 + Offset(s0.width * 0.15f, s0.height * 0.52f), Size(s0.width * 0.35f, s0.height * 0.07f), CornerRadius(3f))
    drawRoundRect(t.track, o0 + Offset(s0.width * 0.15f, s0.height * 0.72f), Size(s0.width * 0.7f, s0.height * 0.07f), CornerRadius(6f))
    drawRoundRect(t.accent, o0 + Offset(s0.width * 0.15f, s0.height * 0.72f), Size(s0.width * 0.45f, s0.height * 0.07f), CornerRadius(6f))
    val (o1, s1) = cards[1]
    drawCircle(t.track, s1.height * 0.3f, o1 + Offset(s1.width / 2, s1.height / 2), style = Stroke(2.dp.toPx()))
    drawArc(t.accent, 135f, 180f, false, o1 + Offset(s1.width / 2 - s1.height * 0.3f, s1.height * 0.2f),
        Size(s1.height * 0.6f, s1.height * 0.6f), style = Stroke(2.dp.toPx()))
    val (o2, s2) = cards[2]
    val pts = listOf(0.6f, 0.4f, 0.55f, 0.3f, 0.45f, 0.25f)
    for (i in 0 until pts.size - 1) {
        val a = o2 + Offset(s2.width * (0.12f + 0.76f * i / (pts.size - 1)), s2.height * pts[i] + s2.height * 0.15f)
        val b = o2 + Offset(s2.width * (0.12f + 0.76f * (i + 1) / (pts.size - 1)), s2.height * pts[i + 1] + s2.height * 0.15f)
        drawLine(t.chart[0], a, b, 1.5f.dp.toPx())
    }
}

@Composable
private fun AccentDot(color: Color, auto: Boolean, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(32.dp)
            .clip(CircleShape)
            .border(if (selected) 3.dp else 0.dp, if (selected) TextMain else Color.Transparent, CircleShape)
            .padding(if (selected) 5.dp else 2.dp)
            .clip(CircleShape)
            .background(
                if (auto) Brush.sweepGradient(listOf(color, color.copy(alpha = 0.35f), color))
                else Brush.linearGradient(listOf(color, color)),
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (auto) Text("A", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}
