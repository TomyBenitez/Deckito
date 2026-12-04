package com.tomas.phonebox.ui

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tomas.phonebox.ClaudeUsage
import com.tomas.phonebox.ClaudeWindow
import com.tomas.phonebox.PROC_ICON_PREFIX
import com.tomas.phonebox.ProcKilled
import com.tomas.phonebox.ProcRow
import com.tomas.phonebox.Procs
import com.tomas.phonebox.SHORTCUT_ICON_PREFIX
import com.tomas.phonebox.Shortcut
import com.tomas.phonebox.WEB_IMAGE_PREFIX
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

// ---------- accesos directos ----------

/** Botones para abrir apps, páginas o juegos en la PC. Se acomodan solos para usar todo el lugar. */
@Composable
internal fun ShortcutsGrid(items: List<Shortcut>) {
    if (items.isEmpty()) {
        EmptyHint("Sin accesos directos", "Agregalos en el panel de la PC (http://127.0.0.1:8765): apps, páginas o juegos de Steam.")
        return
    }
    val send = LocalSend.current
    BoxWithConstraints(Modifier.fillMaxSize().padding(vertical = 4.dp)) {
        val gap = 10.dp
        // Columnas que dan los botones más grandes (un poco más anchos que altos).
        val n = items.size
        var cols = 1
        var best = 0f
        for (c in 1..n) {
            val r = ceil(n / c.toFloat()).toInt()
            val w = (maxWidth.value - gap.value * (c - 1)) / c
            val h = (maxHeight.value - gap.value * (r - 1)) / r
            val s = minOf(w, h * 1.3f)
            if (s > best) {
                best = s
                cols = c
            }
        }
        val rows = ceil(n / cols.toFloat()).toInt()
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(gap)) {
            for (r in 0 until rows) {
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (c in 0 until cols) {
                        val item = items.getOrNull(r * cols + c)
                        Box(Modifier.weight(1f).fillMaxHeight()) {
                            if (item != null) ShortcutButton(item) { send("""{"t":"launch","id":"${item.id}"}""") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShortcutButton(s: Shortcut, onClick: () -> Unit) {
    val tex = LocalTextures.current
    val color = Color(s.color)
    val shape = RoundedCornerShape((T.radius * 0.8f).coerceAtLeast(8.dp))
    var launchedAt by remember { mutableLongStateOf(0L) }
    val img = s.img?.let { tex[WEB_IMAGE_PREFIX + it] }
    val icon = tex[SHORTCUT_ICON_PREFIX + s.id]
    Box(
        Modifier
            .fillMaxSize()
            .pressable(true, onClick = {
                launchedAt = SystemClock.elapsedRealtime()
                onClick()
            }, shape = shape, pressed = 0.93f)
            .background(Brush.linearGradient(listOf(color.copy(alpha = 0.32f), color.copy(alpha = 0.12f))))
            .border(1.dp, color.copy(alpha = 0.45f), shape),
        contentAlignment = Alignment.Center,
    ) {
        if (s.kind == "steam" && img != null) {
            // Juego de Steam: la imagen de la tienda de fondo y el nombre abajo.
            Image(img, s.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Brush.verticalGradient(0.45f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.75f))),
            )
            Text(
                s.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomStart).padding(horizontal = 10.dp, vertical = 6.dp),
            )
        } else {
            BoxWithConstraints(Modifier.fillMaxSize().padding(8.dp)) {
                val side = minOf(maxWidth, maxHeight * 0.62f)
                Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    val pic = icon ?: img
                    if (pic != null) {
                        Image(pic, null, Modifier.size(side * 0.8f), contentScale = ContentScale.Fit)
                    } else if (s.icon != null) {
                        // Emoji sobre un cuadrado del color del acceso.
                        Box(
                            Modifier.size(side * 0.8f).clip(RoundedCornerShape(side * 0.22f)).background(color.copy(alpha = 0.28f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            AutoText(s.icon, Modifier.fillMaxSize(0.62f), TextMain, mono = false)
                        }
                    } else {
                        // Sin ícono: la inicial en un círculo del color del acceso.
                        Box(Modifier.size(side * 0.8f).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
                            AutoText(s.name.take(1).uppercase(), Modifier.fillMaxSize(0.6f), Color.White, mono = false)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(s.name, color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 2,
                        lineHeight = 16.sp, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        // "Abriendo…" un momento después de tocarlo.
        var showing by remember { mutableStateOf(false) }
        LaunchedEffect(launchedAt) {
            if (launchedAt == 0L) return@LaunchedEffect
            showing = true
            delay(1200)
            showing = false
        }
        if (showing) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) {
                Text("Abriendo…", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// ---------- procesos ----------

private enum class ProcSort { NAME, CPU, MEM }

/**
 * Lista de procesos de la PC agrupados por nombre, como el administrador de tareas: ícono del
 * programa, columnas que se tocan para ordenar, celdas teñidas según cuánto usan y totales arriba.
 * Tocar una fila pide confirmación para finalizarla (los del sistema no se pueden).
 */
@Composable
internal fun ProcessList(procs: Procs?, killed: ProcKilled?) {
    if (procs == null) {
        EmptyHint("Procesos", "Cargando la lista de la PC…")
        return
    }
    val send = LocalSend.current
    var sort by remember { mutableStateOf(ProcSort.MEM) }
    var confirm by remember { mutableStateOf<ProcRow?>(null) }
    val rows = when (sort) {
        ProcSort.MEM -> procs.list.sortedByDescending { it.mem }
        ProcSort.CPU -> procs.list.sortedWith(compareByDescending<ProcRow> { it.cpu }.thenByDescending { it.mem })
        ProcSort.NAME -> procs.list.sortedBy { prettyProc(it.name).lowercase() }
    }
    val maxMem = procs.list.maxOfOrNull { it.mem }?.coerceAtLeast(1) ?: 1
    Column(Modifier.fillMaxSize()) {
        // Título y totales.
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text(titleText("Procesos"), color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold, letterSpacing = titleSpacing)
                Text("${procs.total} en ejecución · ${procs.list.size} programas", color = TextDim, fontSize = 13.sp)
            }
            Spacer(Modifier.weight(1f))
            val chart = T.chart
            SummaryPill("CPU", String.format(Locale.US, "%.0f%%", procs.cpu), procs.cpu / 100f, chart[0])
            if (procs.ramTotal > 0) {
                Spacer(Modifier.width(10.dp))
                SummaryPill("RAM", "${gb(procs.ramUsed)} / ${gb(procs.ramTotal)} GB", procs.ramUsed.toFloat() / procs.ramTotal, chart[2])
            }
        }
        KillBanner(killed)
        // Encabezados: se tocan para ordenar.
        Row(Modifier.fillMaxWidth().height(30.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(46.dp))
            SortHeader("Nombre", sort == ProcSort.NAME, Modifier.weight(1f), Alignment.CenterStart) { sort = ProcSort.NAME }
            SortHeader("CPU", sort == ProcSort.CPU, Modifier.width(CPU_W), Alignment.Center) { sort = ProcSort.CPU }
            Spacer(Modifier.width(CELL_GAP))
            SortHeader("Memoria", sort == ProcSort.MEM, Modifier.width(MEM_W), Alignment.Center) { sort = ProcSort.MEM }
            Spacer(Modifier.width(KILL_W))
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Track))
        LazyColumn(
            Modifier.fillMaxSize().padding(top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(rows, key = { it.name }) { p ->
                ProcRowView(p, maxMem) { confirm = p }
            }
        }
    }
    confirm?.let { p ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            containerColor = T.wallpaper.base,
            icon = { ProcIcon(p.name, 44.dp) },
            title = { Text("¿Finalizar ${prettyProc(p.name)}?", color = TextMain, textAlign = TextAlign.Center) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "${if (p.count > 1) "${p.count} procesos" else "1 proceso"} · CPU ${cpuText(p.cpu)} · ${memText(p.mem)}",
                        color = TextMain, fontSize = 15.sp, fontFamily = T.numFont,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        (if (p.count > 1) "Se cierran todos los procesos de ${p.name}." else "Se cierra ${p.name}.") +
                            " Lo que no esté guardado se pierde.",
                        color = TextDim, fontSize = 14.sp, textAlign = TextAlign.Center,
                    )
                }
            },
            confirmButton = {
                Text(
                    "Finalizar", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Bad)
                        .clickable {
                            send("""{"t":"proc_kill","name":${org.json.JSONObject.quote(p.name)}}""")
                            confirm = null
                        }
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                )
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancelar", color = TextDim) } },
        )
    }
}

private val CPU_W = 76.dp
private val MEM_W = 100.dp
private val CELL_GAP = 4.dp
private val KILL_W = 44.dp

@Composable
private fun SummaryPill(label: String, value: String, frac: Float, color: Color) {
    Column(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .width(IntrinsicSize.Max),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(label, color = color, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            Spacer(Modifier.width(8.dp))
            Text(value, color = TextMain, fontSize = 14.sp, fontFamily = T.numFont, fontWeight = FontWeight.SemiBold)
        }
        Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50)).background(Track)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(frac.coerceIn(0.02f, 1f)).clip(RoundedCornerShape(50)).background(color))
        }
    }
}

@Composable
private fun SortHeader(label: String, selected: Boolean, modifier: Modifier, align: Alignment, onClick: () -> Unit) {
    Box(
        modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = align,
    ) {
        Text(
            label + if (selected) (if (label == "Nombre") "  ▲" else "  ▼") else "",
            color = if (selected) Accent else TextDim, fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        )
    }
}

@Composable
private fun KillBanner(k: ProcKilled?) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(k?.at) {
        if (k == null) return@LaunchedEffect
        visible = true
        delay(4000)
        visible = false
    }
    if (!visible || k == null) return
    val (text, color) = when {
        k.protected -> "${prettyProc(k.name)} es del sistema: no se finaliza desde acá." to Warn
        k.killed > 0 && k.failed == 0 -> "${prettyProc(k.name)} finalizado" + (if (k.killed > 1) " (${k.killed} procesos)" else "") to Good
        k.killed > 0 -> "Se cerraron ${k.killed} de ${k.killed + k.failed}: el resto necesita permisos de administrador." to Warn
        else -> "No se pudo finalizar ${prettyProc(k.name)} (ya no estaba o necesita permisos de administrador)." to Bad
    }
    Text(
        text, color = color, fontSize = 14.sp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun ProcRowView(p: ProcRow, maxMem: Long, onKill: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(50.dp)
            .clip(shape)
            .background(TextMain.copy(alpha = 0.035f))
            .then(if (p.sys) Modifier else Modifier.clickable(onClick = onKill))
            .padding(start = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ProcIcon(p.name, 30.dp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(prettyProc(p.name), color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(
                (if (p.count > 1) "${p.count} procesos" else "1 proceso") + if (p.sys) " · sistema" else "",
                color = TextDim, fontSize = 12.sp, maxLines = 1,
            )
        }
        // Celdas teñidas como en el administrador de tareas: más fuerte = usa más.
        HeatCell(cpuText(p.cpu), (p.cpu / 50f).coerceIn(0f, 1f), CPU_W)
        Spacer(Modifier.width(CELL_GAP))
        HeatCell(memText(p.mem), p.mem.toFloat() / maxMem, MEM_W)
        Box(Modifier.width(KILL_W).fillMaxHeight(), contentAlignment = Alignment.Center) {
            if (p.sys) LockGlyph(TextDim.copy(alpha = 0.45f)) else CloseGlyph(Bad)
        }
    }
}

@Composable
private fun HeatCell(text: String, frac: Float, width: Dp) {
    val f = frac.coerceIn(0f, 1f)
    val heat = lerp(Warn, Bad, f)
    Box(
        Modifier
            .width(width)
            .fillMaxHeight()
            .clip(RoundedCornerShape(8.dp))
            .background(heat.copy(alpha = 0.04f + 0.42f * f)),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Text(text, color = TextMain, fontSize = 14.sp, fontFamily = T.numFont, modifier = Modifier.padding(end = 10.dp))
    }
}

/** Ícono del programa (lo manda el agente) o la inicial en un cuadrado de color fijo por nombre. */
@Composable
private fun ProcIcon(name: String, size: Dp) {
    val bmp = LocalTextures.current[PROC_ICON_PREFIX + name]
    if (bmp != null) {
        Image(bmp, null, Modifier.size(size), contentScale = ContentScale.Fit)
        return
    }
    val hue = ((name.lowercase().hashCode() and 0x7fffffff) % 360).toFloat()
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * 0.28f)).background(Color.hsv(hue, 0.55f, 0.75f)),
        contentAlignment = Alignment.Center,
    ) {
        AutoText(prettyProc(name).take(1).uppercase(), Modifier.fillMaxSize(0.6f), Color.White, mono = false)
    }
}

@Composable
private fun CloseGlyph(c: Color) {
    Box(Modifier.size(30.dp).clip(CircleShape).background(c.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(11.dp)) {
            val w = 2.dp.toPx()
            drawLine(c, Offset.Zero, Offset(size.width, size.height), w, StrokeCap.Round)
            drawLine(c, Offset(size.width, 0f), Offset(0f, size.height), w, StrokeCap.Round)
        }
    }
}

@Composable
private fun LockGlyph(c: Color) {
    Canvas(Modifier.size(14.dp)) {
        val w = 1.6.dp.toPx()
        val bodyTop = size.height * 0.45f
        drawRoundRect(c, Offset(0f, bodyTop), Size(size.width, size.height - bodyTop), androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()))
        drawArc(
            c, 180f, 180f, false,
            Offset(size.width * 0.2f, size.height * 0.05f), Size(size.width * 0.6f, size.height * 0.75f),
            style = Stroke(w),
        )
    }
}

private fun cpuText(cpu: Float) = if (cpu < 0.1f) "0%" else String.format(Locale.US, "%.1f%%", cpu)

/** "chrome.exe" → "Chrome". */
private fun prettyProc(name: String): String =
    name.removeSuffix(".exe").removeSuffix(".EXE").replaceFirstChar { it.uppercase() }

private fun memText(b: Long): String = when {
    b >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", b / 1073741824.0)
    else -> String.format(Locale.US, "%.0f MB", b / 1048576.0)
}

// ---------- uso de Claude ----------

/** Los dos límites de Claude (sesión de 5 horas y semana) con lo que queda disponible y cuándo se reinicia. */
@Composable
internal fun ClaudeUsageView(c: ClaudeUsage?) {
    if (c == null || (c.fiveHour == null && c.week == null)) {
        EmptyHint(
            "Uso de Claude",
            "Todavía no hay datos. La PC lo pide cada 3 minutos con la sesión de Claude Code (si nunca iniciaste sesión en Claude Code en la PC, no hay de dónde sacarlo).",
        )
        return
    }
    val now = rememberNow()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(titleText("CLAUDE"), color = Accent, fontSize = 14.sp, letterSpacing = 2.sp, fontWeight = FontWeight.Bold)
            c.model?.let { Text("  ·  $it", color = TextDim, fontSize = 14.sp) }
            Spacer(Modifier.weight(1f))
            Text("Actualizado ${ago(now / 1000 - c.at)}", color = TextDim, fontSize = 13.sp)
        }
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Box(Modifier.weight(1f).fillMaxHeight()) { WindowGauge("Sesión de 5 horas", c.fiveHour, weekly = false, now) }
            Box(Modifier.weight(1f).fillMaxHeight()) { WindowGauge("Semana", c.week, weekly = true, now) }
        }
    }
}

/** Un solo límite (widget chico). */
@Composable
internal fun ClaudeWindowView(w: ClaudeWindow?, c: ClaudeUsage?, weekly: Boolean) {
    if (c == null) {
        AutoText("Sin datos", Modifier.fillMaxSize(0.6f), TextDim, FontWeight.Normal, mono = false)
        return
    }
    WindowGauge(null, w, weekly, rememberNow())
}

@Composable
private fun WindowGauge(title: String?, w: ClaudeWindow?, weekly: Boolean, nowMs: Long) {
    val nowS = nowMs / 1000
    // Si ya pasó la hora de reinicio, el límite arrancó de cero.
    val reset = w != null && w.resetsAt in 1..nowS
    val used = if (w == null || reset) 0f else w.used.coerceIn(0f, 100f)
    val left = 100f - used
    val color = when {
        left > 50f -> Good
        left > 20f -> Warn
        else -> Bad
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (title != null) Text(title, color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val d = minOf(maxWidth, maxHeight)
                Box(Modifier.size(d), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxSize().padding(d * 0.04f)) {
                        val sw = size.minDimension * 0.085f
                        val inset = Offset(sw / 2, sw / 2)
                        val arc = Size(size.width - sw, size.height - sw)
                        drawArc(Track, 135f, 270f, false, inset, arc, style = Stroke(sw, cap = StrokeCap.Round))
                        // Lo que queda disponible.
                        if (left > 0f) drawArc(color, 135f, 270f * left / 100f, false, inset, arc, style = Stroke(sw, cap = StrokeCap.Round))
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        AutoText("${left.roundToInt()}%", Modifier.size(d * 0.5f, d * 0.22f), mono = false)
                        AutoText("disponible", Modifier.size(d * 0.45f, d * 0.09f), TextDim, FontWeight.Normal, mono = false)
                        Spacer(Modifier.height(d * 0.02f))
                        AutoText("${used.roundToInt()}% usado", Modifier.size(d * 0.45f, d * 0.08f), color, FontWeight.Medium, mono = false)
                    }
                }
            }
        }
        val sub = when {
            w == null -> "Sin datos de este límite"
            reset -> "Se reinició (todavía sin datos nuevos)"
            else -> "Se reinicia en ${until(w.resetsAt - nowS)} · ${resetClock(w.resetsAt, weekly)}"
        }
        Text(sub, color = TextDim, fontSize = 14.sp, textAlign = TextAlign.Center, maxLines = 2)
    }
}

private fun until(secs: Long): String {
    val m = (secs / 60).coerceAtLeast(0)
    return when {
        m >= 24 * 60 -> "${m / (24 * 60)} d ${(m / 60) % 24} h"
        m >= 60 -> "${m / 60} h ${m % 60} min"
        else -> "$m min"
    }
}

private fun resetClock(epoch: Long, weekly: Boolean): String {
    val f = SimpleDateFormat(if (weekly) "EEE d, HH:mm" else "HH:mm", Locale("es", "AR"))
    return f.format(Date(epoch * 1000))
}

private fun ago(secs: Long): String = when {
    secs < 60 -> "recién"
    secs < 3600 -> "hace ${secs / 60} min"
    secs < 86400 -> "hace ${secs / 3600} h"
    else -> "hace ${secs / 86400} d"
}

// ---------- común ----------

@Composable
internal fun EmptyHint(title: String, text: String) {
    Column(Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(title, color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(text, color = TextDim, fontSize = 15.sp, textAlign = TextAlign.Center)
    }
}
