package com.tomas.phonebox.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import android.os.Build
import androidx.compose.foundation.border
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

// ---------- colores (salen del tema elegido, ver Theme.kt) ----------
internal val Track: Color get() = T.track
internal val TextMain: Color get() = T.text
internal val TextDim: Color get() = T.textDim
internal val Accent: Color get() = ThemeState.accent ?: T.accent
internal val Good: Color get() = T.good
internal val Warn: Color get() = T.warn
internal val Bad: Color get() = T.bad

/** Título de tarjeta según el tema (algunos van en mayúsculas). */
internal fun titleText(s: String) = if (T.titleCaps) s.uppercase() else s
internal val titleSpacing get() = if (T.titleCaps) 1.5.sp else 0.sp

internal fun fmt(v: Float?, decimals: Int = 0, unit: String = ""): String =
    if (v == null) "–" else String.format(Locale.US, "%.${decimals}f", v) + unit

internal fun loadColor(frac: Float) = when {
    frac >= 0.85f -> Bad
    frac >= 0.6f -> Warn
    else -> Accent
}

/**
 * Texto de una línea que ocupa todo el lugar que tiene: el tamaño de letra sale del alto y del
 * ancho disponibles. Los widgets cambian de tamaño según la grilla, así que no hay tamaños fijos.
 */
@Composable
internal fun AutoText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = TextMain,
    weight: FontWeight = FontWeight.Bold,
    mono: Boolean = true,
    maxSp: Float = 400f,
    align: Alignment = Alignment.Center,
) {
    BoxWithConstraints(modifier, contentAlignment = align) {
        val density = LocalDensity.current
        val chars = text.length.coerceAtLeast(1)
        val byH = if (constraints.hasBoundedHeight) constraints.maxHeight * 0.8f else Float.MAX_VALUE
        val byW = if (constraints.hasBoundedWidth) constraints.maxWidth / (chars * if (mono) 0.66f else 0.58f) else Float.MAX_VALUE
        val px = minOf(byH, byW)
        val sp = if (px == Float.MAX_VALUE) 16f else with(density) { px.toSp().value }.coerceIn(6f, maxSp)
        Text(
            text,
            color = color,
            fontSize = sp.sp,
            lineHeight = sp.sp,
            fontWeight = weight,
            fontFamily = if (mono) T.numFont else FontFamily.Default,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.Center,
        )
    }
}

/** Tarjeta de un widget: título chico arriba y el contenido ocupando el resto. */
@Composable
internal fun Tile(
    title: String?, modifier: Modifier = Modifier,
    /** Botón chico a la derecha del título (p. ej. ↻). */
    action: (@Composable () -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    CardSurface(modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            if (title != null && action != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(titleText(title), color = TextDim, fontSize = 11.sp, maxLines = 1, fontWeight = FontWeight.Medium,
                        letterSpacing = titleSpacing, modifier = Modifier.weight(1f))
                    action()
                }
            } else if (title != null) {
                Text(titleText(title), color = TextDim, fontSize = 11.sp, maxLines = 1, fontWeight = FontWeight.Medium, letterSpacing = titleSpacing)
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
                content = content,
            )
        }
    }
}

/**
 * Fondo de tarjeta con el estilo del tema. En vidrio dibuja el fondo de pantalla que queda detrás
 * de la tarjeta, desenfocado (Android 12+; antes queda solo el velo), con brillo y borde de luz.
 */
@Composable
internal fun CardSurface(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val t = T
    val shape = RoundedCornerShape(t.radius)
    val accent = Accent
    var pos by remember { mutableStateOf(Offset.Zero) }
    Box(
        modifier
            .then(
                if (t.style == CardStyle.NEON) Modifier.shadow(12.dp, shape, ambientColor = accent, spotColor = accent)
                else Modifier
            )
            .clip(shape)
            .then(if (t.style == CardStyle.GLASS) Modifier.onGloballyPositioned { pos = it.positionInRoot() } else Modifier),
    ) {
        if (t.style == CardStyle.GLASS) {
            val screen = LocalScreenSize.current
            Canvas(Modifier.matchParentSize().blur(28.dp, BlurredEdgeTreatment.Rectangle)) {
                translate(-pos.x, -pos.y) { drawWallpaper(t.wallpaper, screen) }
            }
            // Sin desenfoque (Android < 12) el velo tiene que tapar más.
            val veil = if (Build.VERSION.SDK_INT >= 31) t.card else t.card.copy(alpha = (t.card.alpha * 2.5f).coerceAtMost(0.85f))
            Box(
                Modifier
                    .matchParentSize()
                    .background(veil)
                    // Brillo de arriba, como luz que entra por el vidrio.
                    .background(Brush.verticalGradient(0f to Color.White.copy(alpha = if (t.light) 0.35f else 0.10f), 0.45f to Color.Transparent))
                    .border(
                        1.dp,
                        Brush.linearGradient(
                            listOf(Color.White.copy(alpha = 0.55f), Color.White.copy(alpha = 0.06f), Color.White.copy(alpha = 0.22f)),
                        ),
                        shape,
                    ),
            )
        } else {
            Box(Modifier.matchParentSize().background(t.card))
            when (t.style) {
                CardStyle.OUTLINE -> Box(Modifier.matchParentSize().border(1.dp, t.border, shape))
                CardStyle.NEON -> Box(
                    Modifier
                        .matchParentSize()
                        .background(Brush.verticalGradient(listOf(accent.copy(alpha = 0.10f), Color.Transparent)))
                        .border(1.5.dp, accent.copy(alpha = 0.9f), shape),
                )
                else -> {}
            }
        }
        if (t.stripe) Box(Modifier.fillMaxWidth().height(2.dp).background(accent))
        content()
    }
}

/** Fondo de toda la pantalla según el tema. */
@Composable
internal fun WallpaperBackground(modifier: Modifier = Modifier) {
    val t = T
    Canvas(modifier) { drawWallpaper(t.wallpaper, size) }
}

@Composable
internal fun Bar(frac: Float, color: Color, modifier: Modifier = Modifier, height: Dp = 10.dp) {
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(50))
            .background(Track)
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(frac.coerceIn(0f, 1f))
                .background(color)
        )
    }
}

/** Anillo de 270° con el valor en el centro. Se ajusta al lado más chico del lugar que tiene. */
@Composable
internal fun RingGauge(frac: Float?, value: String, sub: String?, color: Color) {
    val animated by animateFloatAsState((frac ?: 0f).coerceIn(0f, 1f), tween(400), label = "gauge")
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val d = minOf(maxWidth, maxHeight)
        Box(Modifier.size(d), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.minDimension * 0.09f
                val stroke = Stroke(width = w, cap = StrokeCap.Round)
                val inset = Offset(w / 2, w / 2)
                val arc = androidx.compose.ui.geometry.Size(size.width - w, size.height - w)
                drawArc(Track, 135f, 270f, false, topLeft = inset, size = arc, style = stroke)
                if (frac != null) drawArc(color, 135f, 270f * animated, false, topLeft = inset, size = arc, style = stroke)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                AutoText(value, Modifier.size(d * 0.6f, d * 0.3f))
                if (sub != null) AutoText(sub, Modifier.size(d * 0.6f, d * 0.12f), TextDim, FontWeight.Normal, mono = false)
            }
        }
    }
}

/**
 * Gráfico de líneas chico (sin ejes). Cada serie se dibuja con su color, escaladas juntas: hasta
 * `max` si se da (p. ej. 100 para porcentajes) o hasta el valor más alto.
 */
@Composable
internal fun Sparkline(series: List<Pair<List<Float>, Color>>, modifier: Modifier = Modifier, max: Float? = null) {
    Canvas(modifier) {
        val max = max ?: series.maxOfOrNull { s -> s.first.maxOrNull() ?: 0f }?.coerceAtLeast(1f) ?: 1f
        for ((values, color) in series) {
            if (values.size < 2) continue
            val step = size.width / (values.size - 1)
            val path = Path()
            values.forEachIndexed { i, v ->
                val p = Offset(i * step, size.height - v / max * size.height * 0.95f)
                if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
            }
            drawPath(path, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
internal fun Centered(title: String, subtitle: String) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, color = TextMain, fontSize = 28.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(subtitle, color = TextDim, fontSize = 16.sp, textAlign = TextAlign.Center)
    }
}
