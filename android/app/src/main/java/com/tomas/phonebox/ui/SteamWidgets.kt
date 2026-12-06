package com.tomas.phonebox.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tomas.phonebox.SteamAchGame
import com.tomas.phonebox.SteamDeal
import com.tomas.phonebox.SteamDeals
import com.tomas.phonebox.SteamDownload
import com.tomas.phonebox.SteamFriend
import com.tomas.phonebox.SteamGame
import com.tomas.phonebox.SteamList
import com.tomas.phonebox.SteamLocal
import com.tomas.phonebox.SteamAchGame as AchGame
import com.tomas.phonebox.WEB_IMAGE_PREFIX
import com.tomas.phonebox.steamCapsule
import com.tomas.phonebox.steamHeader
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.Locale

/*
 * Widgets de Steam (los datos los arma steam.rs en el agente). Tocar un juego lo abre en la PC;
 * las ofertas abren la tienda de Steam en la PC.
 */

private val SteamBlue = Color(0xFF66C0F4)

private fun steamCmd(cmd: String, vararg extra: Pair<String, Any>): String =
    JSONObject().put("t", "steam_cmd").put("cmd", cmd).apply { extra.forEach { (k, v) -> put(k, v) } }.toString()

private fun ago(at: Long): String {
    if (at <= 0) return "nunca"
    val d = (System.currentTimeMillis() / 1000 - at).coerceAtLeast(0)
    return when {
        d < 3600 -> "hace ${(d / 60).coerceAtLeast(1)} min"
        d < 86400 -> "hace ${d / 3600} h"
        d < 2 * 86400 -> "ayer"
        d < 30 * 86400 -> "hace ${d / 86400} días"
        d < 365 * 86400 -> "hace ${d / (30 * 86400)} meses"
        else -> "hace más de un año"
    }
}

private fun hours(min: Long) = when {
    min <= 0 -> "sin jugar"
    min < 60 -> "$min min"
    else -> "${min / 60} h"
}

private fun bytes(b: Long): String = when {
    b >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", b / 1073741824.0)
    b >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", b / 1048576.0)
    else -> "${b / 1024} KB"
}

/** Imagen de Steam (la baja el celular); mientras tanto, un cuadro con el nombre. */
@Composable
private fun SteamImage(url: String, name: String?, modifier: Modifier, ratio: Float = 460f / 215f) {
    val img = LocalTextures.current[WEB_IMAGE_PREFIX + url]
    Box(modifier.aspectRatio(ratio).clip(RoundedCornerShape(6.dp)).background(Color(0xFF1B2838)), contentAlignment = Alignment.Center) {
        if (img != null) {
            Image(img, name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else if (name != null) {
            Text(name, color = Color.White.copy(alpha = 0.8f), fontSize = 11.sp, textAlign = TextAlign.Center, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(4.dp))
        }
    }
}

@Composable
private fun Section(text: String) {
    Text(text, color = TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
}

@Composable
private fun SmallButton(text: String, color: Color = TextMain.copy(alpha = 0.10f), textColor: Color = TextMain, onClick: () -> Unit) {
    Text(
        text, color = textColor, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(color).clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun Waiting(local: SteamLocal?): Boolean {
    if (local == null) {
        AutoText("Buscando Steam…", Modifier.fillMaxSize(0.8f), TextDim, FontWeight.Normal, mono = false)
        return true
    }
    local.error?.let {
        EmptyHint("Steam", it)
        return true
    }
    return false
}

// ---------- Steam: juego abierto, descargas, recientes ----------

@Composable
internal fun SteamMain(local: SteamLocal?) {
    if (Waiting(local)) return
    val s = local!!
    val send = LocalSend.current
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        s.running?.let { r -> item(key = "run") { Running(r.appid, r.name, r.since) } }
        if (s.downloads.isNotEmpty()) {
            item(key = "dlh") { Section("DESCARGAS") }
            items(s.downloads, key = { "d" + it.appid }) { DownloadRow(it) }
        }
        item(key = "btn") {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 2.dp)) {
                val b = listOf("Steam" to "main", "Big Picture" to "bigpicture", "Biblioteca" to "library", "Descargas" to "downloads", "Amigos" to "friends")
                items(b) { (label, what) -> SmallButton(label) { send(steamCmd("open", "what" to what)) } }
            }
        }
        if (s.recent.isNotEmpty()) {
            item(key = "rh") { Section("JUGADOS HACE POCO") }
            items(s.recent, key = { "r" + it.appid }) { g -> RecentRow(g) }
        }
    }
}

@Composable
private fun Running(appid: Long, name: String?, since: Long) {
    val send = LocalSend.current
    var ask by remember(appid) { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis() / 1000
        }
    }
    val mins = ((now - since) / 60).coerceAtLeast(0)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(SteamBlue.copy(alpha = 0.12f)).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SteamImage(steamHeader(appid), name, Modifier.height(54.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("JUGANDO", color = SteamBlue, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            Text(name ?: "Juego $appid", color = TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (mins < 60) "$mins min" else "${mins / 60} h ${mins % 60} min", color = TextDim, fontSize = 12.sp)
        }
        if (ask) {
            SmallButton("Sí, cerrar", Bad, Color.White) { ask = false; send(steamCmd("quit")) }
            Spacer(Modifier.width(6.dp))
            SmallButton("No") { ask = false }
        } else {
            SmallButton("Cerrar", Bad.copy(alpha = 0.85f), Color.White) { ask = true }
        }
    }
}

@Composable
private fun DownloadRow(d: SteamDownload) {
    val f = if (d.total > 0) d.done.toFloat() / d.total else 0f
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(d.name, color = TextMain, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(
                if (d.paused) "en pausa" else "${(f * 100).toInt()} %" + (if (d.rate > 0) " · ${bytes(d.rate)}/s" else ""),
                color = if (d.paused) Warn else TextDim, fontSize = 12.sp,
            )
        }
        Spacer(Modifier.height(3.dp))
        Bar(f, if (d.paused) Warn else SteamBlue, height = 6.dp)
        Text("${bytes(d.done)} de ${bytes(d.total)}", color = TextDim, fontSize = 11.sp)
    }
}

@Composable
private fun RecentRow(g: SteamGame) {
    val send = LocalSend.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .clickable { send(steamCmd(if (g.installed) "launch" else "store", "appid" to g.appid)) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SteamImage(steamCapsule(g.appid), g.name, Modifier.height(36.dp), ratio = 231f / 87f)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(g.name ?: "Juego ${g.appid}", color = if (g.installed) TextMain else TextDim, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${ago(g.last)} · ${hours(g.minutes)}" + (if (g.installed) "" else " · no instalado"), color = TextDim, fontSize = 12.sp, maxLines = 1)
        }
    }
}

// ---------- Biblioteca ----------

@Composable
internal fun SteamLibrary(local: SteamLocal?) {
    if (Waiting(local)) return
    val lib = local!!.library
    if (lib.isEmpty()) return EmptyHint("Sin juegos", "No hay juegos de Steam instalados en esta PC.")
    val send = LocalSend.current
    LazyVerticalGrid(GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(lib, key = { it.appid }) { g ->
            Column(Modifier.clip(RoundedCornerShape(8.dp)).clickable { send(steamCmd("launch", "appid" to g.appid)) }) {
                SteamImage(steamHeader(g.appid), g.name, Modifier.fillMaxWidth())
                Text(g.name ?: "", color = TextMain, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
                Text(if (g.last > 0) "${ago(g.last)} · ${hours(g.minutes)}" else bytes(g.size), color = TextDim, fontSize = 11.sp, maxLines = 1)
            }
        }
    }
}

// ---------- Ofertas ----------

@Composable
internal fun SteamDealsView(d: SteamDeals?) {
    if (d == null) return AutoText("Buscando ofertas…", Modifier.fillMaxSize(0.8f), TextDim, FontWeight.Normal, mono = false)
    var tab by rememberSaveable { mutableStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(TextMain.copy(alpha = 0.07f)).padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            listOf("Ofertas", "Gratis", "Deseados").forEachIndexed { i, t ->
                val on = i == tab
                Box(
                    Modifier.weight(1f).clip(RoundedCornerShape(50)).background(if (on) SteamBlue else Color.Transparent).clickable { tab = i }.padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) { Text(t, color = if (on) Color(0xFF0B1A26) else TextDim, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium) }
            }
        }
        Spacer(Modifier.height(8.dp))
        val (list, empty) = when (tab) {
            0 -> d.specials to "No hay ofertas destacadas ahora."
            1 -> d.free to "No hay juegos gratis por tiempo limitado ahora."
            else -> d.wishlist.orEmpty() to (d.wishlistError ?: "Nada de tu lista de deseados está en oferta.")
        }
        if (list.isEmpty()) {
            Box(Modifier.weight(1f)) { EmptyHint(if (tab == 2 && d.wishlistError != null) "Lista de deseados" else "Nada por ahora", empty) }
        } else {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(list, key = { "${tab}_${it.appid}" }) { DealRow(it, free = tab == 1) }
            }
        }
    }
}

@Composable
private fun DealRow(x: SteamDeal, free: Boolean) {
    val send = LocalSend.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { send(steamCmd("store", "appid" to x.appid)) }.padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SteamImage(steamCapsule(x.appid), x.name, Modifier.height(38.dp), ratio = 231f / 87f)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(x.name, color = TextMain, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                x.original?.takeIf { !free }?.let {
                    Text(it, color = TextDim, fontSize = 11.sp, textDecoration = TextDecoration.LineThrough)
                    Spacer(Modifier.width(6.dp))
                }
                Text(if (free) "Gratis por tiempo limitado" else x.final ?: "", color = if (free) Good else TextMain, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (x.discount > 0 && !free) {
            Text(
                "-${x.discount}%", color = Color(0xFFBEEE11), fontSize = 13.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(Color(0xFF4C6B22)).padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }
    }
}

// ---------- Amigos ----------

@Composable
private fun <T> NeedsKey(list: SteamList<T>?, what: String): Boolean {
    when {
        list == null -> AutoText("Cargando $what…", Modifier.fillMaxSize(0.8f), TextDim, FontWeight.Normal, mono = false)
        list.error == "no_key" -> EmptyHint("Falta la clave de Steam", "Para ver $what, cargá tu clave de la API de Steam en el panel de la PC (sección Steam).")
        list.error != null -> EmptyHint("No se pudo leer", list.error)
        else -> return false
    }
    return true
}

private fun friendState(f: SteamFriend): Pair<String, Color?> = when {
    f.game != null -> "Jugando ${f.game}" to Color(0xFF90BA3C)
    f.state == 1 || f.state == 5 || f.state == 6 -> "Conectado" to SteamBlue
    f.state == 2 -> "Ocupado" to Color(0xFFE5A50A)
    f.state == 3 || f.state == 4 -> "Ausente" to Color(0xFFE5A50A).copy(alpha = 0.7f)
    else -> "Desconectado" to null
}

@Composable
internal fun SteamFriends(list: SteamList<SteamFriend>?) {
    if (NeedsKey(list, "a tus amigos")) return
    val items = list!!.items.orEmpty()
    if (items.isEmpty()) return EmptyHint("Sin amigos visibles", "Tu lista de amigos está vacía o es privada (Steam → Perfil → Privacidad).")
    val online = items.count { it.state > 0 || it.game != null }
    Column(Modifier.fillMaxSize()) {
        Text("$online conectados de ${items.size}", color = TextDim, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(items, key = { it.id }) { f ->
                val (text, color) = friendState(f)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(f.avatar, 34.dp, color)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(f.name, color = if (color != null) TextMain else TextDim, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(text, color = color ?: TextDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun Avatar(url: String?, size: Dp, ring: Color?) {
    val img = url?.let { LocalTextures.current[WEB_IMAGE_PREFIX + it] }
    Box(
        Modifier.size(size).clip(RoundedCornerShape(6.dp)).background(ring ?: TextDim.copy(alpha = 0.3f)).padding(2.dp)
            .clip(RoundedCornerShape(5.dp)).background(Color(0xFF1B2838)),
    ) {
        if (img != null) Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

// ---------- Logros ----------

@Composable
internal fun SteamAchievements(list: SteamList<SteamAchGame>?) {
    if (NeedsKey(list, "tus logros")) return
    val games = list!!.items.orEmpty()
    if (games.isEmpty()) return EmptyHint("Sin logros recientes", "No jugaste juegos con logros en las últimas 2 semanas (o tus detalles de juego son privados).")
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(games, key = { it.appid }) { g -> AchRow(g) }
    }
}

@Composable
private fun AchRow(g: AchGame) {
    val f = if (g.total > 0) g.done.toFloat() / g.total else 0f
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SteamImage(steamCapsule(g.appid), g.name, Modifier.height(30.dp), ratio = 231f / 87f)
            Spacer(Modifier.width(8.dp))
            Text(g.name, color = TextMain, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text("${g.done}/${g.total} · ${(f * 100).toInt()} %", color = TextDim, fontSize = 12.sp)
        }
        Spacer(Modifier.height(4.dp))
        Bar(f, Good, height = 6.dp)
        if (g.recent.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (a in g.recent) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        val img = a.icon?.let { LocalTextures.current[WEB_IMAGE_PREFIX + it] }
                        Box(Modifier.size(30.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xFF1B2838))) {
                            if (img != null) Image(img, a.name, Modifier.fillMaxSize())
                        }
                        Spacer(Modifier.width(5.dp))
                        Column {
                            Text(a.name, color = TextMain, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(ago(a.at), color = TextDim, fontSize = 10.sp, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}
