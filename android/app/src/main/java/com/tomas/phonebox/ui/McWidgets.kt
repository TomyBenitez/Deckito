package com.tomas.phonebox.ui

import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tomas.phonebox.Effect
import com.tomas.phonebox.Item
import com.tomas.phonebox.McData
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val HUD = "minecraft:gui/sprites/hud/"
private val XpGreen = Color(0xFF80FF20)

private fun prettyId(id: String) =
    id.substringAfter(':').replace('_', ' ').replaceFirstChar { it.uppercase() }

/** El nombre que muestra el juego (traducido); si el mod no lo manda, el id prolijo. */
private fun itemName(item: Item) = item.name?.takeIf { it.isNotBlank() } ?: prettyId(item.id)

private fun dimName(dim: String) = when (dim.substringAfter(':')) {
    "overworld" -> "Overworld"
    "the_nether" -> "Nether"
    "the_end" -> "End"
    else -> prettyId(dim)
}

@Composable
internal fun McWidget(id: String, d: McData) {
    when (id) {
        "coords" -> Tile("COORDENADAS") { Coords(d) }
        "place" -> Tile(null) {
            Column(Modifier.fillMaxSize()) {
                AutoText(dimName(d.dim), Modifier.weight(1.2f).fillMaxWidth(), mono = false)
                AutoText(d.biome?.let(::prettyId) ?: "–", Modifier.weight(1f).fillMaxWidth(), TextDim, FontWeight.Normal, mono = false)
            }
        }
        "hearts" -> Tile(null) { HudRow(heartSlots(d), fallback = "♥ ${ceil(d.hp).toInt()}/${d.hpMax.toInt()}") }
        "hunger" -> Tile(null) { HudRow(hungerSlots(d), rightToLeft = true, fallback = "Hambre ${d.food}/20") }
        "air" -> Tile(null) { HudRow(airSlots(d), rightToLeft = true, fallback = "Aire ${d.air}/${d.airMax}") }
        "armor_pts" -> Tile(null) { HudRow(armorSlots(d), fallback = "Armadura ${d.armorPts}") }
        "xp" -> Tile(null) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                AutoText("${d.xpLevel}", Modifier.weight(2f).fillMaxWidth(), XpGreen)
                XpBar(d.xpProgress, Modifier.weight(1f).fillMaxWidth())
            }
        }
        "fps" -> Tile("FPS") { AutoText(d.fps?.toString() ?: "–", Modifier.fillMaxSize()) }
        "armor" -> Tile("ARMADURA") { ArmorRow(d.armor) }
        "held" -> Tile(null) { ItemTile(d.held, "MANO") }
        "offhand" -> Tile(null) { ItemTile(d.offhand, "MANO SECUNDARIA", iconPad = 0.03f) }
        "effects" -> Tile("EFECTOS") { Effects(d.effects) }
        "skin" -> Tile(null) { LiveSkin(d.slim) }
        "time" -> Tile("HORA DEL JUEGO") { GameTime(d) }
        "saturation" -> Tile("SATURACIÓN") { Saturation(d) }
        "light" -> Tile("LUZ") { Light(d) }
        "speed" -> Tile("VELOCIDAD") { Speed(d) }
        "death" -> Tile("ÚLTIMA MUERTE") { Death(d) }
        else -> Tile(id) {}
    }
}

/** Para cuando el mod es viejo y no manda el dato. */
@Composable
private fun NoData() = AutoText("–", Modifier.fillMaxSize(0.6f), TextDim)

// ---------- hora, saturación, luz, velocidad, muerte ----------

@Composable
private fun GameTime(d: McData) {
    val clock = d.clock ?: return NoData()
    val night = clock < 6 * 60 || clock >= 18 * 60
    val weather = when (d.weather) {
        "thunder" -> "⚡ Tormenta"
        "rain" -> "☂ Lluvia"
        else -> if (night) "☾ Despejado" else "☀ Despejado"
    }
    Column(Modifier.fillMaxSize()) {
        AutoText("%d:%02d".format(clock / 60, clock % 60), Modifier.weight(2f).fillMaxWidth(), if (night) Accent else TextMain)
        AutoText(listOfNotNull(d.day?.let { "Día ${it + 1}" }, weather).joinToString(" · "),
            Modifier.weight(1f).fillMaxWidth(), TextDim, FontWeight.Normal, mono = false)
    }
}

@Composable
private fun Saturation(d: McData) {
    val sat = d.sat ?: return NoData()
    Column(Modifier.fillMaxSize()) {
        AutoText(fmt(sat, 1), Modifier.weight(2f).fillMaxWidth(), Warn)
        Box(Modifier.weight(0.6f).fillMaxWidth(), contentAlignment = Alignment.Center) { Bar(sat / 20f, Warn, height = 6.dp) }
        AutoText("comida ${d.food}/20", Modifier.weight(1f).fillMaxWidth(), TextDim, FontWeight.Normal, mono = false)
    }
}

/**
 * Luz de bloque en los pies (la que dan antorchas y demás) en verde o rojo según si pueden aparecer
 * monstruos. La regla la aplica el mod con los valores de la dimensión: en el Overworld alcanza con
 * luz de bloque 1 o más.
 */
@Composable
private fun Light(d: McData) {
    val block = d.lightBlock ?: return NoData()
    val spawn = d.spawn == true
    val color = if (spawn) Bad else Good
    Column(Modifier.fillMaxSize()) {
        AutoText("$block", Modifier.weight(2f).fillMaxWidth(), color)
        AutoText(if (spawn) "Aparecen mobs" else "No aparecen mobs", Modifier.weight(1f).fillMaxWidth(), color,
            FontWeight.Medium, mono = false)
        AutoText("de bloque · cielo ${d.lightSky ?: "–"} · total ${d.light ?: "–"}", Modifier.weight(0.8f).fillMaxWidth(),
            TextDim, FontWeight.Normal, mono = false)
    }
}

@Composable
private fun Speed(d: McData) {
    val v = d.speed ?: return NoData()
    Column(Modifier.fillMaxSize()) {
        AutoText(fmt(v, 1), Modifier.weight(2f).fillMaxWidth())
        AutoText("bloques/s · ${fmt(v * 3.6f)} km/h", Modifier.weight(1f).fillMaxWidth(), TextDim, FontWeight.Normal, mono = false)
    }
}

/** Coordenadas de la última muerte y, si es en la misma dimensión, flecha y distancia. */
@Composable
private fun Death(d: McData) {
    val death = d.death ?: run {
        AutoText("Sin muertes", Modifier.fillMaxSize(0.6f), TextDim, FontWeight.Normal, mono = false)
        return
    }
    val same = death.dim == d.dim
    val dx = death.x + 0.5 - d.x
    val dz = death.z + 0.5 - d.z
    val dist = sqrt(dx * dx + dz * dz)
    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        val yaw = d.yaw
        if (same && yaw != null && dist >= 2) {
            // Mismo sistema que el yaw del juego (0 = +Z, 90 = -X): ángulo hacia la muerte menos
            // hacia dónde mira = cuánto girar (positivo a la derecha, como rotate()).
            val target = Math.toDegrees(atan2(-dx, dz)).toFloat()
            Arrow(target - yaw, Warn, Modifier.fillMaxHeight().aspectRatio(1f))
            Spacer(Modifier.width(8.dp))
        }
        Column(Modifier.weight(1f).fillMaxHeight()) {
            AutoText("${death.x} ${death.y} ${death.z}", Modifier.weight(1.2f).fillMaxWidth(), align = Alignment.CenterStart)
            val sub = when {
                !same -> "En ${dimName(death.dim)}"
                dist < 2 -> "Acá"
                else -> "${dist.roundToInt()} bloques"
            }
            AutoText(sub, Modifier.weight(1f).fillMaxWidth(), TextDim, FontWeight.Normal, mono = false, align = Alignment.CenterStart)
        }
    }
}

/** Flecha que apunta hacia arriba (= adelante) girada `deg` grados en sentido horario. */
@Composable
private fun Arrow(deg: Float, color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val s = size.minDimension
        val c = center
        rotate(deg) {
            val path = Path().apply {
                moveTo(c.x, c.y - s * 0.42f)
                lineTo(c.x + s * 0.3f, c.y + s * 0.36f)
                lineTo(c.x, c.y + s * 0.2f)
                lineTo(c.x - s * 0.3f, c.y + s * 0.36f)
                close()
            }
            drawPath(path, color)
        }
    }
}

// ---------- dibujo de píxeles ----------

/**
 * Dibuja una textura sin suavizar (pixel art). Si es una tira animada (más alta que ancha),
 * usa solo el primer cuadro.
 */
private fun DrawScope.pixelImage(
    img: ImageBitmap,
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    alpha: Float = 1f,
    src: IntOffset = IntOffset.Zero,
    srcSize: IntSize = IntSize(img.width, if (img.height > img.width) img.width else img.height),
    colorFilter: ColorFilter? = null,
) {
    if (srcSize.width <= 0 || srcSize.height <= 0) return
    drawImage(
        img,
        srcOffset = src,
        srcSize = srcSize,
        dstOffset = IntOffset(x.roundToInt(), y.roundToInt()),
        dstSize = IntSize(w.roundToInt().coerceAtLeast(1), h.roundToInt().coerceAtLeast(1)),
        alpha = alpha,
        colorFilter = colorFilter,
        filterQuality = FilterQuality.None,
    )
}

private val SaturationGold = Color(0xFFFFC21A)

/** Contorno de un sprite: píxeles vacíos (en coordenadas de la textura) pegados a uno lleno. */
private class Outline(val width: Int, val pixels: List<IntOffset>)

private val outlines = java.util.WeakHashMap<ImageBitmap, Outline>()

private fun outline(img: ImageBitmap): Outline = outlines.getOrPut(img) {
    val w = img.width
    val h = if (img.height > img.width) img.width else img.height // tira animada: primer cuadro
    val argb = IntArray(w * h)
    img.readPixels(argb, 0, 0, w, h)
    fun solid(x: Int, y: Int) = x in 0 until w && y in 0 until h && (argb[y * w + x] ushr 24) > 0
    val ring = buildList {
        for (y in -1..h) for (x in -1..w) {
            if (!solid(x, y) && (solid(x - 1, y) || solid(x + 1, y) || solid(x, y - 1) || solid(x, y + 1))) add(IntOffset(x, y))
        }
    }
    Outline(w, ring)
}

// ---------- HUD (corazones, comida, aire, armadura) ----------

/**
 * Una casilla del HUD: sprites que se dibujan uno encima del otro. `glow` (0–1, de a cuartos):
 * borde dorado detrás del primer sprite, de izquierda a derecha (la saturación, como AppleSkin).
 */
private class Slot(val layers: List<String>, val alpha: Float = 1f, val glow: Float = 0f, val glowSprite: String? = null)

/**
 * Fila de íconos como en el juego: sprites de 9 px cada 8 px (se pisan 1 px), 10 por fila y las
 * filas extra hacia arriba. Escala entera cuando entra, para que los píxeles queden nítidos.
 */
@Composable
private fun HudRow(slots: List<Slot>, rightToLeft: Boolean = false, perRow: Int = 10, fallback: String) {
    val tex = LocalTextures.current
    if (slots.none { s -> s.layers.any { tex[it] != null } }) {
        AutoText(fallback, Modifier.fillMaxSize(), mono = false)
        return
    }
    Canvas(Modifier.fillMaxSize()) {
        val rows = (slots.size + perRow - 1) / perRow
        val cols = minOf(slots.size, perRow)
        val unitsW = 8f * cols + 1f
        val unitsH = 10f * (rows - 1) + 9f
        var scale = minOf(size.width / unitsW, size.height / unitsH)
        if (scale >= 2f) scale = floor(scale)
        val ox = (size.width - unitsW * scale) / 2
        val oy = (size.height - unitsH * scale) / 2
        fun pos(i: Int): Offset {
            val col = i % perRow
            val c = if (rightToLeft) cols - 1 - col else col
            return Offset(ox + c * 8 * scale, oy + (rows - 1 - i / perRow) * 10 * scale)
        }
        // Primero todos los contornos dorados: los íconos se pisan 1 px, así que si se dibujaran
        // junto con cada ícono, el siguiente taparía el borde derecho del anterior.
        slots.forEachIndexed { i, slot ->
            val glowImg = slot.glowSprite?.let { tex[it] } ?: return@forEachIndexed
            if (slot.glow <= 0f) return@forEachIndexed
            val (x, y) = pos(i)
            // Píxeles vacíos pegados al dibujo del sprite, de izquierda a derecha según el
            // porcentaje de saturación de este ícono.
            val ring = outline(glowImg)
            val n = ring.width
            val p = 9 * scale / n
            // El contorno ocupa las columnas -1..n (n + 2 en total): se muestran las primeras.
            val shown = (n + 2) * slot.glow
            for (o in ring.pixels) {
                if (o.x + 1 >= shown) continue
                drawRect(SaturationGold, Offset(x + o.x * p, y + o.y * p), Size(p, p))
            }
        }
        slots.forEachIndexed { i, slot ->
            val (x, y) = pos(i)
            for (id in slot.layers) tex[id]?.let { pixelImage(it, x, y, 9 * scale, 9 * scale, slot.alpha) }
        }
    }
}

private fun heartSlots(d: McData): List<Slot> {
    val hp = ceil(d.hp).toInt()
    val containers = ceil(d.hpMax / 2f).toInt().coerceIn(1, 50)
    // Mismo orden de prioridad que el juego.
    val variant = when {
        d.poison -> "poisoned_"
        d.wither -> "withered_"
        d.frozen -> "frozen_"
        else -> ""
    }
    val hc = if (d.hardcore) "hardcore_" else ""
    val container = HUD + "heart/container" + if (d.hardcore) "_hardcore" else ""
    fun fill(v: String, half: Boolean) = HUD + "heart/" + v + hc + if (half) "half" else "full"

    val out = ArrayList<Slot>()
    for (i in 0 until containers) {
        val f = when {
            hp >= 2 * i + 2 -> fill(variant, false)
            hp == 2 * i + 1 -> fill(variant, true)
            else -> null
        }
        out += Slot(listOfNotNull(container, f))
    }
    // Absorción: corazones amarillos después de los normales.
    val abs = ceil(d.absorb).toInt().coerceAtMost(100)
    for (j in 0 until (abs + 1) / 2) out += Slot(listOf(container, fill("absorbing_", abs < 2 * j + 2)))
    return out
}

/**
 * Comida con la saturación encima, como el mod AppleSkin: cada ícono vale 2 puntos de saturación,
 * mostrados de a cuartos con un borde dorado. La saturación nunca supera a la comida, así que el
 * borde siempre rodea muslos llenos.
 */
private fun hungerSlots(d: McData): List<Slot> {
    val sfx = if (d.hungerFx) "_hunger" else ""
    val sat = d.sat ?: 0f
    return (0 until 10).map { i ->
        val f = when {
            d.food >= 2 * i + 2 -> HUD + "food_full" + sfx
            d.food == 2 * i + 1 -> HUD + "food_half" + sfx
            else -> null
        }
        val glow = (((sat - 2 * i).coerceIn(0f, 2f) / 2f) * 4).roundToInt() / 4f
        // El contorno sale de food_empty (el muslo con su borde negro); el de food_full es solo el relleno.
        Slot(listOfNotNull(HUD + "food_empty" + sfx, f), glow = glow, glowSprite = HUD + "food_empty")
    }
}

/**
 * Burbujas con las reglas del juego (se van reventando). Con el aire lleno el juego las oculta;
 * acá se muestran llenas para que el widget no parezca vacío.
 */
private fun airSlots(d: McData): List<Slot> {
    if (!d.underwater && d.air >= d.airMax) return List(10) { Slot(listOf(HUD + "air")) }
    val max = d.airMax.coerceAtLeast(1).toDouble()
    val full = ceil((d.air - 2) * 10.0 / max).toInt().coerceIn(0, 10)
    val popping = (ceil(d.air * 10.0 / max).toInt() - full).coerceIn(0, 10 - full)
    return (0 until 10).map { i ->
        Slot(listOf(HUD + when {
            i < full -> "air"
            i < full + popping -> "air_bursting"
            else -> "air_empty"
        }))
    }
}

private fun armorSlots(d: McData): List<Slot> = (0 until 10).map { i ->
    Slot(listOf(HUD + when {
        d.armorPts >= 2 * i + 2 -> "armor_full"
        d.armorPts == 2 * i + 1 -> "armor_half"
        else -> "armor_empty"
    }))
}

@Composable
private fun XpBar(progress: Float, modifier: Modifier) {
    val tex = LocalTextures.current
    val bg = tex[HUD + "experience_bar_background"]
    val fg = tex[HUD + "experience_bar_progress"]
    if (bg == null || fg == null) {
        Box(modifier, contentAlignment = Alignment.Center) { Bar(progress, XpGreen, height = 8.dp) }
        return
    }
    Canvas(modifier) {
        val scale = minOf(size.width / bg.width, size.height / bg.height)
        val w = bg.width * scale
        val h = bg.height * scale
        val x = (size.width - w) / 2
        val y = (size.height - h) / 2
        pixelImage(bg, x, y, w, h, srcSize = IntSize(bg.width, bg.height))
        val pw = (fg.width * progress.coerceIn(0f, 1f)).toInt()
        if (pw > 0) pixelImage(fg, x, y, pw * scale, h, srcSize = IntSize(pw, fg.height))
    }
}

// ---------- coordenadas ----------

@Composable
private fun Coords(d: McData) {
    Column(Modifier.fillMaxSize()) {
        for ((axis, v) in listOf("X" to d.x, "Y" to d.y, "Z" to d.z)) {
            Row(
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AutoText(axis, Modifier.weight(0.3f).fillMaxHeight(), TextDim)
                // Coordenada de bloque, igual que la pantalla F3.
                AutoText(floor(v).toLong().toString(), Modifier.weight(1f).fillMaxHeight(), align = Alignment.CenterEnd)
            }
        }
    }
}

// ---------- ítems ----------

private fun durabilityColor(frac: Float) = Color.hsv(120f * frac.coerceIn(0f, 1f), 1f, 1f)

/**
 * Ícono del ítem sobre un casillero, con la barra de durabilidad del juego. `pad` = margen entre
 * el borde del casillero y el ícono (fracción del lado).
 */
@Composable
private fun ItemIcon(item: Item?, modifier: Modifier, pad: Float = 0.12f) {
    val img = item?.tex?.let { LocalTextures.current[it] }
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val s = size.minDimension
            val x0 = (size.width - s) / 2
            val y0 = (size.height - s) / 2
            drawRoundRect(Track.copy(alpha = 0.6f), Offset(x0, y0), Size(s, s), CornerRadius(s * 0.08f))
            if (img != null) {
                val p = s * pad
                pixelImage(img, x0 + p, y0 + p, s - 2 * p, s - 2 * p)
            }
            if (item != null && item.max > 0 && item.dmg > 0) {
                val frac = (item.max - item.dmg).toFloat() / item.max
                val bw = s * 13f / 16f
                val bh = s / 16f
                val bx = x0 + (s - bw) / 2
                val by = y0 + s * 13f / 16f
                drawRect(Color.Black, Offset(bx, by), Size(bw, bh * 2))
                drawRect(durabilityColor(frac), Offset(bx, by), Size(bw * frac, bh))
            }
        }
        if (item != null && img == null) AutoText(itemName(item), Modifier.fillMaxSize(0.85f), mono = false)
    }
}

private fun itemDetail(item: Item): String = when {
    item.max > 0 -> "${(item.max - item.dmg).coerceAtLeast(0)}/${item.max}"
    item.count > 1 -> "×${item.count}"
    else -> ""
}

/**
 * Casillero de mano / mano secundaria. Va en un `Tile(null)`: el título lo pone acá, para que en
 * formato ancho y bajo el ícono use toda la altura (con el título arriba quedaba chiquito).
 */
@Composable
private fun ItemTile(item: Item?, title: String, iconPad: Float = 0.12f) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= maxHeight * 2.2f
        if (item == null) {
            Column(Modifier.fillMaxSize()) {
                TileTitle(title)
                AutoText("Vacía", Modifier.weight(1f).fillMaxWidth(0.6f), TextDim, FontWeight.Normal, mono = false,
                    align = if (wide) Alignment.CenterStart else Alignment.Center)
            }
            return@BoxWithConstraints
        }
        val detail = itemDetail(item)
        val color = if (item.max > 0) durabilityColor((item.max - item.dmg).toFloat() / item.max) else TextMain
        if (wide) {
            // Ancho: ícono de toda la altura a la izquierda (con la cantidad encima, como en el
            // juego); título, nombre y durabilidad a la derecha.
            val countOnIcon = item.max == 0 && item.count > 1
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.fillMaxHeight().aspectRatio(1f)) {
                    ItemIcon(item, Modifier.fillMaxSize(), iconPad)
                    if (countOnIcon) {
                        AutoText("${item.count}", Modifier.align(Alignment.BottomEnd).fillMaxSize(0.42f).padding(end = 2.dp),
                            align = Alignment.BottomEnd, mono = false)
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Center) {
                    TileTitle(title)
                    AutoText(itemName(item), Modifier.weight(1f).fillMaxWidth(), TextMain, FontWeight.Medium, mono = false,
                        align = Alignment.CenterStart)
                    if (!countOnIcon && detail.isNotEmpty()) {
                        AutoText(detail, Modifier.weight(1f).fillMaxWidth(), color, align = Alignment.CenterStart)
                    }
                }
            }
        } else {
            // Cuadrado o alto: título, ícono y durabilidad abajo.
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                TileTitle(title)
                ItemIcon(item, Modifier.weight(3f).fillMaxWidth(), iconPad)
                if (detail.isNotEmpty()) AutoText(detail, Modifier.weight(1f).fillMaxWidth(), color)
            }
        }
    }
}

/** El mismo título chico que pone `Tile`. */
@Composable
private fun TileTitle(title: String) {
    androidx.compose.material3.Text(titleText(title), Modifier.fillMaxWidth(), color = TextDim, fontSize = 11.sp, maxLines = 1,
        fontWeight = FontWeight.Medium, letterSpacing = titleSpacing)
}

@Composable
private fun ArmorRow(armor: List<Item>) {
    val bySlot = armor.associateBy { it.slot }
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (slot in listOf("head", "chest", "legs", "feet")) {
            val item = bySlot[slot]
            Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                ItemIcon(item, Modifier.weight(3f).fillMaxWidth())
                val detail = item?.let(::itemDetail).orEmpty()
                val color = if (item != null && item.max > 0) durabilityColor((item.max - item.dmg).toFloat() / item.max) else TextDim
                AutoText(detail.ifEmpty { if (item == null) "–" else "∞" }, Modifier.weight(1f).fillMaxWidth(), color)
            }
        }
    }
}

// ---------- efectos de poción ----------

private fun roman(n: Int): String =
    if (n in 1..10) listOf("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X")[n - 1] else n.toString()

private fun effectTime(secs: Int): String = when {
    secs < 0 -> "∞"
    secs >= 3600 -> "${secs / 3600}h ${(secs % 3600) / 60}m"
    else -> "%d:%02d".format(secs / 60, secs % 60)
}

/**
 * Efectos activos como en el inventario: ícono sobre su marco, nombre con nivel y tiempo restante.
 * Se reparten en columnas según el lugar (filas de ~44 dp como mínimo).
 */
@Composable
private fun Effects(effects: List<Effect>) {
    if (effects.isEmpty()) {
        AutoText("Sin efectos", Modifier.fillMaxSize(0.6f), TextDim, FontWeight.Normal, mono = false)
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val fit = (maxHeight / 44.dp).toInt().coerceAtLeast(1)
        val cols = (effects.size + fit - 1) / fit
        val rows = (effects.size + cols - 1) / cols
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (c in 0 until cols) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    for (r in 0 until rows) {
                        val e = effects.getOrNull(c * rows + r)
                        Box(Modifier.weight(1f).fillMaxWidth()) { if (e != null) EffectRow(e) }
                    }
                }
            }
        }
    }
}

@Composable
private fun EffectRow(e: Effect) {
    val tex = LocalTextures.current
    val frame = tex[HUD + if (e.ambient) "effect_background_ambient" else "effect_background"]
    val icon = e.tex?.let { tex[it] }
    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.fillMaxHeight().aspectRatio(1f)) {
            val s = size.minDimension
            if (frame != null) pixelImage(frame, 0f, 0f, s, s)
            // El ícono es de 18 px dentro de un marco de 24.
            if (icon != null) pixelImage(icon, s * 3 / 24, s * 3 / 24, s * 18 / 24, s * 18 / 24)
        }
        Spacer(Modifier.width(6.dp))
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Center) {
            val name = if (e.amp > 0) "${e.name} ${roman(e.amp + 1)}" else e.name
            AutoText(name, Modifier.weight(1f).fillMaxWidth(), if (e.good) TextMain else Bad, FontWeight.Medium,
                mono = false, align = Alignment.CenterStart)
            AutoText(effectTime(e.secs), Modifier.weight(1f).fillMaxWidth(), TextDim, FontWeight.Normal,
                align = Alignment.CenterStart)
        }
    }
}
