package com.tomas.phonebox.ui

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Cómo se dibuja la tarjeta de cada widget. */
enum class CardStyle {
    /** Color sólido. */
    FLAT,
    /** Color sólido con borde fino. */
    OUTLINE,
    /** Vidrio: el fondo de pantalla desenfocado detrás, un velo, brillo arriba y borde de luz. */
    GLASS,
    /** Borde del color de acento que brilla. */
    NEON,
}

/** Mancha de color del fondo de pantalla: centro y radio en fracciones de la pantalla. */
class Blob(val x: Float, val y: Float, val r: Float, val color: Color)

enum class Pattern { NONE, CARBON, GRID }

/** Fondo de pantalla: color base, manchas de color (degradés radiales) y un dibujo opcional. */
class Wallpaper(val base: Color, val blobs: List<Blob> = emptyList(), val pattern: Pattern = Pattern.NONE)

class PbTheme(
    val wallpaper: Wallpaper,
    val card: Color,
    val style: CardStyle,
    val radius: Dp,
    val text: Color,
    val textDim: Color,
    val track: Color,
    val accent: Color,
    val border: Color = Color.Transparent,
    val good: Color = Color(0xFF3DDC84),
    val warn: Color = Color(0xFFFFC23D),
    val bad: Color = Color(0xFFFF4D4D),
    /** Colores de CPU, GPU, RAM y red en la pantalla de inicio. */
    val chart: List<Color> = listOf(Color(0xFF35D0BA), Color(0xFF8BD450), Color(0xFFA78BFA), Color(0xFFFFA94D)),
    /** Letra de los números. */
    val numFont: FontFamily = FontFamily.Monospace,
    /** Títulos de las tarjetas en mayúsculas y espaciados. */
    val titleCaps: Boolean = false,
    /** Raya del color de acento arriba de cada tarjeta. */
    val stripe: Boolean = false,
    /** Tema claro (letras oscuras). */
    val light: Boolean = false,
)

private val Condensed = FontFamily(Typeface.create("sans-serif-condensed", Typeface.BOLD))

/** Un diseño con su versión oscura (la de siempre) y la clara (solo si se activa el modo claro). */
class ThemeDef(val id: String, val name: String, val dark: PbTheme, val light: PbTheme) {
    fun variant(light: Boolean) = if (light) this.light else dark
}

// Estados para fondos claros (más oscuros, para que se lean sobre blanco).
private val GoodL = Color(0xFF16A34A)
private val WarnL = Color(0xFFD97706)
private val BadL = Color(0xFFDC2626)
private val ChartL = listOf(Color(0xFF0D9488), Color(0xFF65A30D), Color(0xFF7C3AED), Color(0xFFEA580C))

object Themes {
    val GRAFITO = ThemeDef(
        "grafito", "Grafito",
        dark = PbTheme(
            wallpaper = Wallpaper(Color(0xFF0E0F12)),
            card = Color(0xFF181A20), style = CardStyle.FLAT, radius = 14.dp,
            text = Color(0xFFF2F3F5), textDim = Color(0xFF8A8F9C), track = Color(0xFF2A2D35),
            accent = Color(0xFF4F8CFF),
        ),
        light = PbTheme(
            wallpaper = Wallpaper(Color(0xFFEDEEF2)),
            card = Color.White, style = CardStyle.FLAT, radius = 14.dp,
            text = Color(0xFF111318), textDim = Color(0xFF5F6573), track = Color(0xFFE1E3E8),
            accent = Color(0xFF2F6FEB), good = GoodL, warn = WarnL, bad = BadL, chart = ChartL, light = true,
        ),
    )

    val GLASS = ThemeDef(
        "glass", "Liquid glass",
        dark = PbTheme(
            wallpaper = Wallpaper(
                Color(0xFF0A0F24),
                listOf(
                    Blob(0.12f, 0.15f, 0.55f, Color(0xFF4F46E5)),
                    Blob(0.92f, 0.95f, 0.60f, Color(0xFF0891B2)),
                    Blob(0.70f, 0.05f, 0.40f, Color(0xFFDB2777)),
                    Blob(0.35f, 1.00f, 0.45f, Color(0xFF7C3AED)),
                ),
            ),
            card = Color.White.copy(alpha = 0.07f), style = CardStyle.GLASS, radius = 24.dp,
            text = Color.White, textDim = Color.White.copy(alpha = 0.62f), track = Color.White.copy(alpha = 0.16f),
            accent = Color(0xFF7DD3FC), numFont = FontFamily.SansSerif,
        ),
        light = PbTheme(
            wallpaper = Wallpaper(
                Color(0xFFE8EDF7),
                listOf(
                    Blob(0.10f, 0.10f, 0.55f, Color(0xFFA5B4FC)),
                    Blob(0.95f, 0.90f, 0.55f, Color(0xFF99F6E4)),
                    Blob(0.75f, 0.10f, 0.40f, Color(0xFFF9A8D4)),
                    Blob(0.30f, 0.95f, 0.40f, Color(0xFFFDE68A)),
                ),
            ),
            card = Color.White.copy(alpha = 0.42f), style = CardStyle.GLASS, radius = 24.dp,
            text = Color(0xFF111827), textDim = Color(0xFF4B5563), track = Color.Black.copy(alpha = 0.10f),
            accent = Color(0xFF2563EB), good = GoodL, warn = WarnL, bad = BadL, chart = ChartL,
            numFont = FontFamily.SansSerif, light = true,
        ),
    )

    val SUNSET = ThemeDef(
        "sunset", "Atardecer",
        dark = PbTheme(
            wallpaper = Wallpaper(
                Color(0xFF1A0B1F),
                listOf(
                    Blob(0.05f, 0.95f, 0.60f, Color(0xFFF97316)),
                    Blob(0.55f, 0.75f, 0.45f, Color(0xFFDB2777)),
                    Blob(0.95f, 0.10f, 0.55f, Color(0xFF6D28D9)),
                    Blob(0.30f, 0.10f, 0.30f, Color(0xFFF59E0B)),
                ),
            ),
            card = Color.Black.copy(alpha = 0.18f), style = CardStyle.GLASS, radius = 24.dp,
            text = Color.White, textDim = Color.White.copy(alpha = 0.65f), track = Color.White.copy(alpha = 0.16f),
            accent = Color(0xFFFDBA74), numFont = FontFamily.SansSerif,
        ),
        light = PbTheme(
            wallpaper = Wallpaper(
                Color(0xFFFFF1E8),
                listOf(
                    Blob(0.05f, 0.95f, 0.60f, Color(0xFFFDBA74)),
                    Blob(0.55f, 0.75f, 0.45f, Color(0xFFF9A8D4)),
                    Blob(0.95f, 0.10f, 0.55f, Color(0xFFC4B5FD)),
                    Blob(0.30f, 0.10f, 0.30f, Color(0xFFFDE68A)),
                ),
            ),
            card = Color.White.copy(alpha = 0.40f), style = CardStyle.GLASS, radius = 24.dp,
            text = Color(0xFF2A1630), textDim = Color(0xFF6B4E5E), track = Color.Black.copy(alpha = 0.10f),
            accent = Color(0xFFEA580C), good = GoodL, warn = WarnL, bad = BadL, chart = ChartL,
            numFont = FontFamily.SansSerif, light = true,
        ),
    )

    val AMOLED = ThemeDef(
        "amoled", "AMOLED",
        dark = PbTheme(
            wallpaper = Wallpaper(Color.Black),
            card = Color.Black, style = CardStyle.OUTLINE, radius = 12.dp, border = Color(0xFF26282F),
            text = Color.White, textDim = Color(0xFF7D828E), track = Color(0xFF1E2026),
            accent = Color(0xFF22D3EE),
        ),
        light = PbTheme(
            wallpaper = Wallpaper(Color.White),
            card = Color.White, style = CardStyle.OUTLINE, radius = 12.dp, border = Color(0xFFE4E4E7),
            text = Color.Black, textDim = Color(0xFF6B7280), track = Color(0xFFEEEEF0),
            accent = Color(0xFF0891B2), good = GoodL, warn = WarnL, bad = BadL, chart = ChartL, light = true,
        ),
    )

    val NEON = ThemeDef(
        "neon", "Neón",
        dark = PbTheme(
            wallpaper = Wallpaper(Color(0xFF06060B), pattern = Pattern.GRID),
            card = Color(0xFF0B0B14), style = CardStyle.NEON, radius = 10.dp,
            text = Color(0xFFF5F3FF), textDim = Color(0xFF9D8FC2), track = Color(0xFF1F1A33),
            accent = Color(0xFF00F0FF),
            good = Color(0xFF39FF88), warn = Color(0xFFFFE14D), bad = Color(0xFFFF2E88),
            chart = listOf(Color(0xFF00F0FF), Color(0xFF39FF88), Color(0xFFFF2EC4), Color(0xFFFFE14D)),
            titleCaps = true,
        ),
        light = PbTheme(
            wallpaper = Wallpaper(Color(0xFFF7F5FF), pattern = Pattern.GRID),
            card = Color.White, style = CardStyle.NEON, radius = 10.dp,
            text = Color(0xFF1E1B4B), textDim = Color(0xFF6D6A8A), track = Color(0xFFE9E5FF),
            accent = Color(0xFF00A3C4),
            good = Color(0xFF059669), warn = Color(0xFFCA8A04), bad = Color(0xFFDB2777),
            chart = listOf(Color(0xFF00A3C4), Color(0xFF059669), Color(0xFFC026D3), Color(0xFFCA8A04)),
            titleCaps = true, light = true,
        ),
    )

    val CARBON = ThemeDef(
        "carbon", "Carbono",
        dark = PbTheme(
            wallpaper = Wallpaper(Color(0xFF0B0B0C), pattern = Pattern.CARBON),
            card = Color(0xFF141416), style = CardStyle.OUTLINE, radius = 6.dp, border = Color(0xFF2A2A2E),
            text = Color(0xFFF4F4F5), textDim = Color(0xFF9A9AA3), track = Color(0xFF2A2A2E),
            accent = Color(0xFFE10600),
            chart = listOf(Color(0xFFE10600), Color(0xFFF4F4F5), Color(0xFF9A9AA3), Color(0xFFFFB800)),
            numFont = Condensed, titleCaps = true, stripe = true,
        ),
        light = PbTheme(
            wallpaper = Wallpaper(Color(0xFFE9E9EB), pattern = Pattern.CARBON),
            card = Color.White, style = CardStyle.OUTLINE, radius = 6.dp, border = Color(0xFFD4D4D8),
            text = Color(0xFF18181B), textDim = Color(0xFF52525B), track = Color(0xFFE4E4E7),
            accent = Color(0xFFE10600), good = GoodL, warn = WarnL, bad = BadL,
            chart = listOf(Color(0xFFE10600), Color(0xFF18181B), Color(0xFF71717A), Color(0xFFD97706)),
            numFont = Condensed, titleCaps = true, stripe = true, light = true,
        ),
    )

    val NORD = ThemeDef(
        "nord", "Nórdico",
        dark = PbTheme(
            wallpaper = Wallpaper(Color(0xFF2E3440)),
            card = Color(0xFF3B4252), style = CardStyle.FLAT, radius = 16.dp,
            text = Color(0xFFECEFF4), textDim = Color(0xFFA3ABB9), track = Color(0xFF4C566A),
            accent = Color(0xFF88C0D0),
            good = Color(0xFFA3BE8C), warn = Color(0xFFEBCB8B), bad = Color(0xFFBF616A),
            chart = listOf(Color(0xFF88C0D0), Color(0xFFA3BE8C), Color(0xFFB48EAD), Color(0xFFD08770)),
            numFont = FontFamily.SansSerif,
        ),
        light = PbTheme(
            wallpaper = Wallpaper(Color(0xFFE5E9F0)),
            card = Color(0xFFF4F6F9), style = CardStyle.FLAT, radius = 16.dp,
            text = Color(0xFF2E3440), textDim = Color(0xFF4C566A), track = Color(0xFFD8DEE9),
            accent = Color(0xFF5E81AC),
            good = Color(0xFF6A8F4E), warn = Color(0xFFB7862B), bad = Color(0xFFBF616A),
            chart = listOf(Color(0xFF5E81AC), Color(0xFF6A8F4E), Color(0xFF9D6E96), Color(0xFFC0714F)),
            numFont = FontFamily.SansSerif, light = true,
        ),
    )

    val all = listOf(GRAFITO, GLASS, SUNSET, AMOLED, NEON, CARBON, NORD)

    /** Acentos para elegir encima del tema (null = el del tema). */
    val accents = listOf(
        null, Color(0xFF4F8CFF), Color(0xFF22D3EE), Color(0xFF3DDC84), Color(0xFFA78BFA),
        Color(0xFFF472B6), Color(0xFFFB923C), Color(0xFFFACC15), Color(0xFFFF4D4D),
    )

    fun byId(id: String?) = all.firstOrNull { it.id == id } ?: GRAFITO
}

/**
 * Tema elegido. Lo decide el agente (se elige en el panel web o en el celular, y el agente se lo
 * manda a todos con {"t":"theme"}); acá queda una copia para arrancar con el último sin esperar.
 * Es estado de Compose: todo lo que lee los colores (también al dibujar) se actualiza solo.
 */
object ThemeState {
    var def by mutableStateOf(Themes.GRAFITO)
        private set
    /** Modo claro: apagado salvo que se elija. */
    var light by mutableStateOf(false)
        private set
    var accent by mutableStateOf<Color?>(null)
        private set
    val theme: PbTheme get() = def.variant(light)

    private const val PREFS = "phonebox_ui"
    private var prefs: SharedPreferences? = null

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        def = Themes.byId(p.getString("theme", null))
        light = p.getBoolean("light", false)
        accent = if (p.contains("accent")) Color(p.getInt("accent", 0)) else null
    }

    /** Aplica un tema (del agente o elegido acá) y lo guarda. Hilo principal. */
    fun apply(d: ThemeDef, l: Boolean, a: Color?) {
        def = d
        light = l
        accent = a
        prefs?.edit()?.apply {
            putString("theme", d.id)
            putBoolean("light", l)
            if (a == null) remove("accent") else putInt("accent", a.toArgb())
        }?.apply()
    }

    /** Mensaje {"t":"theme_set"} para el agente. */
    fun setMessage(d: ThemeDef, l: Boolean, a: Color?): String {
        val hex = a?.let { String.format("\"#%06X\"", it.toArgb() and 0xFFFFFF) } ?: "null"
        return """{"t":"theme_set","theme":"${d.id}","light":$l,"accent":$hex}"""
    }

    /** {"t":"theme","theme":"glass","light":false,"accent":"#7DD3FC"|null} del agente. */
    fun fromAgent(o: org.json.JSONObject) {
        val a = o.optString("accent", "").takeIf { it.length == 7 && it.startsWith("#") }
            ?.let { runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull() }
        apply(Themes.byId(o.optString("theme")), o.optBoolean("light", false), a)
    }
}

internal val T: PbTheme get() = ThemeState.theme

/** Tamaño de la pantalla en px: las tarjetas de vidrio lo usan para alinear el fondo desenfocado. */
internal val LocalScreenSize = staticCompositionLocalOf { Size.Zero }

/** Dibuja el fondo de pantalla ocupando `screen` (en px) desde el origen actual. */
internal fun DrawScope.drawWallpaper(w: Wallpaper, screen: Size) {
    drawRect(w.base, Offset.Zero, screen)
    val unit = maxOf(screen.width, screen.height)
    for (b in w.blobs) {
        val c = Offset(b.x * screen.width, b.y * screen.height)
        val r = b.r * unit
        drawCircle(Brush.radialGradient(listOf(b.color.copy(alpha = 0.85f), b.color.copy(alpha = 0f)), c, r), r, c)
    }
    when (w.pattern) {
        Pattern.NONE -> {}
        Pattern.GRID -> {
            // Grilla tenue que se desvanece hacia arriba (estilo synthwave).
            val step = 48.dp.toPx()
            val line = Color(0xFF7C3AED)
            var x = 0f
            while (x <= screen.width) {
                drawLine(line.copy(alpha = 0.10f), Offset(x, 0f), Offset(x, screen.height), 1f)
                x += step
            }
            var y = screen.height
            while (y >= 0f) {
                val a = 0.04f + 0.14f * (y / screen.height)
                drawLine(line.copy(alpha = a), Offset(0f, y), Offset(screen.width, y), 1f)
                y -= step
            }
        }
        Pattern.CARBON -> {
            // Trama de fibra de carbono: cuadritos que alternan claro/oscuro en diagonal.
            val s = 6.dp.toPx()
            // Sobre fondo claro la trama va oscura.
            val light = if (w.base.luminance() > 0.5f) Color.Black.copy(alpha = 0.045f) else Color.White.copy(alpha = 0.035f)
            var j = 0
            var y = 0f
            while (y < screen.height) {
                var i = 0
                var x = 0f
                while (x < screen.width) {
                    if ((i + j) % 2 == 0) drawRect(light, Offset(x, y), Size(s, s / 2))
                    else drawRect(light, Offset(x, y + s / 2), Size(s, s / 2))
                    x += s
                    i++
                }
                y += s
                j++
            }
        }
    }
}
