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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tomas.phonebox.DcChannel
import com.tomas.phonebox.DcMember
import com.tomas.phonebox.DiscordData
import com.tomas.phonebox.DiscordState
import com.tomas.phonebox.WEB_IMAGE_PREFIX
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Color de Discord (para los botones activos). */
private val Blurple = Color(0xFF5865F2)

private fun dcCmd(send: (String) -> Unit, cmd: String, vararg extra: Pair<String, Any>) {
    val o = JSONObject().put("t", "discord_cmd").put("cmd", cmd)
    for ((k, v) in extra) o.put(k, v)
    send(o.toString())
}

// ---------- pantalla completa ----------

private enum class DcTab(val label: String) { SERVERS("Servidores"), CHAT("Chat") }

/** Llamada (quién está, quién habla) con micrófono, auriculares, colgar y compartir pantalla (se elige acá mismo). */
@Composable
internal fun DiscordVoicePanel(d: DiscordData) {
    val st = d.state
    if (st == null || st.status != "ready") {
        DiscordStatus(st)
        return
    }
    var screen by rememberSaveable { mutableStateOf(false) }
    // Empezó a compartir (o se cortó la llamada): de vuelta a la llamada.
    LaunchedEffect(st.sharing, st.voice == null) { if (st.sharing == true || st.voice == null) screen = false }
    Box(Modifier.fillMaxSize()) {
        if (screen) {
            Column(Modifier.fillMaxSize().padding(vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Compartir pantalla", color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Pill("Volver", Blurple) { screen = false }
                }
                Spacer(Modifier.height(8.dp))
                Box(Modifier.weight(1f).fillMaxWidth()) { ScreenTab(d) }
            }
        } else {
            CallColumn(st, Modifier.fillMaxSize().padding(vertical = 4.dp)) { screen = true }
        }
        ErrorBanner(d.error)
    }
}

/** Servidores y canales (voz = entrar, texto = leer) y el chat (solo lectura). */
@Composable
internal fun DiscordChatPanel(d: DiscordData) {
    val st = d.state
    if (st == null || st.status != "ready") {
        DiscordStatus(st)
        return
    }
    val send = LocalSend.current
    var tab by rememberSaveable { mutableStateOf(DcTab.SERVERS) }
    DisposableEffect(Unit) { onDispose { dcCmd(send, "chat_close") } }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(vertical = 4.dp)) {
            Tabs(tab) { tab = it }
            Spacer(Modifier.height(8.dp))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (tab == DcTab.CHAT) ChatTab(d) else ServersTab(d) { tab = DcTab.CHAT }
            }
        }
        ErrorBanner(d.error)
    }
}

/** Sin conexión, esperando permiso, sin configurar… con "Reintentar" cuando sirve. */
@Composable
private fun DiscordStatus(st: DiscordState?) {
    val send = LocalSend.current
    val (title, text) = when (st?.status) {
        null, "idle", "connecting" -> "Discord" to "Conectando con Discord…"
        "authorize" -> "Aceptá en la PC" to "Discord muestra una ventana en la PC pidiendo permiso para Deckito. Tocá Autorizar."
        "not_running" -> "Discord está cerrado" to "Abrí Discord en la PC (la app, no el navegador)."
        "no_config" -> "Falta configurar" to st.msg
        else -> "No se pudo conectar" to st.msg
    }
    Column(Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        DiscordLogo(Modifier.size(44.dp), Blurple)
        Spacer(Modifier.height(10.dp))
        Text(title, color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(text, color = TextDim, fontSize = 15.sp, textAlign = TextAlign.Center)
        if (st?.status == "error" || st?.status == "authorize") {
            Spacer(Modifier.height(14.dp))
            Pill("Reintentar", Blurple) { dcCmd(send, "retry") }
        }
    }
}

@Composable
private fun Tabs(current: DcTab, select: (DcTab) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(TextMain.copy(alpha = 0.07f)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for (t in DcTab.entries) {
            val on = t == current
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(50))
                    .background(if (on) Blurple else Color.Transparent)
                    .clickable { select(t) }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(t.label, color = if (on) Color.White else TextDim, fontSize = 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium)
            }
        }
    }
}

// ---------- llamada ----------

@Composable
private fun CallColumn(st: DiscordState, modifier: Modifier, openScreen: () -> Unit) {
    val voice = st.voice
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(st.avatar, st.user, 26.dp)
            Spacer(Modifier.width(8.dp))
            Text(st.user, color = TextDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(8.dp))
        if (voice == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("No estás en ningún canal de voz.\nElegí uno en el widget de servidores.", color = TextDim, fontSize = 15.sp, textAlign = TextAlign.Center)
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SpeakerGlyph(Good, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(voice.name, color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (st.sharing == true) {
                Text("● En vivo" + (st.shareName?.let { ": $it" } ?: ""), color = Bad, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            Spacer(Modifier.height(6.dp))
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(voice.members, key = { it.id }) { MemberRow(it) }
            }
        }
        Spacer(Modifier.height(8.dp))
        CallButtons(st, Modifier.fillMaxWidth().height(52.dp), openScreen)
    }
}

@Composable
private fun MemberRow(m: DcMember) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(if (m.speaking) Good.copy(alpha = 0.10f) else Color.Transparent)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(m.avatar, m.name, 34.dp, ring = if (m.speaking) Good else null)
        Spacer(Modifier.width(10.dp))
        Text(m.name, color = TextMain, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (m.deaf) HeadsetGlyph(Bad, Modifier.size(16.dp), slashed = true)
        else if (m.mute) MicGlyph(Bad, Modifier.size(16.dp), slashed = true)
    }
}

/** Micrófono, auriculares, compartir y colgar. */
@Composable
private fun CallButtons(st: DiscordState, modifier: Modifier, openScreen: () -> Unit) {
    val send = LocalSend.current
    val idle = TextMain.copy(alpha = 0.10f)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RoundButton(if (st.mute) Bad else idle, Modifier.weight(1f), { dcCmd(send, "mute") }) {
            MicGlyph(if (st.mute) Color.White else TextMain, Modifier.fillMaxHeight(0.5f).width(24.dp), slashed = st.mute)
        }
        RoundButton(if (st.deaf) Bad else idle, Modifier.weight(1f), { dcCmd(send, "deaf") }) {
            HeadsetGlyph(if (st.deaf) Color.White else TextMain, Modifier.fillMaxHeight(0.5f).width(24.dp), slashed = st.deaf)
        }
        if (st.canShare && st.voice != null) {
            val live = st.sharing == true
            RoundButton(if (live) Good else idle, Modifier.weight(1f), { if (live) dcCmd(send, "share_stop") else openScreen() }) {
                ScreenGlyph(if (live) Color.White else TextMain, Modifier.fillMaxHeight(0.5f).width(26.dp))
            }
        }
        if (st.voice != null) {
            RoundButton(Bad, Modifier.weight(1f), { dcCmd(send, "leave") }) {
                HangupGlyph(Color.White, Modifier.fillMaxHeight(0.45f).width(28.dp))
            }
        }
    }
}

// ---------- botones (contenido dibujado) ----------

@Composable
private fun RoundButton(bg: Color, modifier: Modifier, onClick: () -> Unit, content: @Composable () -> Unit = {}) {
    Box(
        modifier.fillMaxHeight().clip(RoundedCornerShape(50)).background(bg).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun Pill(text: String, color: Color, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(50)).background(color).clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

// ---------- servidores y canales ----------

@Composable
private fun ServersTab(d: DiscordData, openChat: () -> Unit) {
    val send = LocalSend.current
    val st = d.state ?: return
    if (d.guilds.isEmpty()) {
        EmptyHint("Sin servidores", "Discord todavía no pasó tus servidores.")
        return
    }
    var guild by rememberSaveable { mutableStateOf(st.voice?.guild ?: d.guilds.first().id) }
    if (d.guilds.none { it.id == guild }) guild = d.guilds.first().id
    LaunchedEffect(guild) { dcCmd(send, "channels", "id" to guild) }
    Column(Modifier.fillMaxSize()) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(d.guilds, key = { it.id }) { g ->
                val on = g.id == guild
                Column(Modifier.width(64.dp).clickable { guild = g.id }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Avatar(g.icon, g.name, 46.dp, ring = if (on) Blurple else null, square = true)
                    Text(g.name, color = if (on) TextMain else TextDim, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        val channels = d.channels[guild]
        if (channels == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Cargando canales…", color = TextDim, fontSize = 15.sp) }
            return@Column
        }
        val voice = channels.filter { it.voice }
        val text = channels.filter { !it.voice }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (voice.isNotEmpty()) item { Section("CANALES DE VOZ · tocá para entrar") }
            items(voice, key = { "v" + it.id }) { c ->
                ChannelRow(c, here = c.id == st.voice?.id) { if (c.id != st.voice?.id) dcCmd(send, "join", "id" to c.id) }
            }
            if (text.isNotEmpty()) item { Section("CANALES DE TEXTO · tocá para leer") }
            items(text, key = { "t" + it.id }) { c ->
                ChannelRow(c, here = c.id == d.chat?.channel) {
                    dcCmd(send, "chat", "id" to c.id)
                    openChat()
                }
            }
        }
    }
}

@Composable
private fun Section(text: String) {
    Text(text, color = TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
}

@Composable
private fun ChannelRow(c: DcChannel, here: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(if (here) Blurple.copy(alpha = 0.22f) else TextMain.copy(alpha = 0.05f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (c.voice) SpeakerGlyph(if (here) Good else TextDim, Modifier.size(16.dp))
        else Text("#", color = TextDim, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.width(10.dp))
        Text(c.name, color = TextMain, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (here && c.voice) Text("Estás acá", color = Good, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

// ---------- chat ----------

private val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault())

@Composable
private fun ChatTab(d: DiscordData) {
    val send = LocalSend.current
    val st = d.state ?: return
    if (!st.canChat) {
        EmptyHint("Chat no disponible", "Discord no le dio permiso a Deckito para leer mensajes.")
        return
    }
    val chat = d.chat
    if (chat == null) {
        EmptyHint("Elegí un canal", "En Servidores, tocá un canal de texto para leerlo acá.")
        return
    }
    val list = rememberLazyListState()
    LaunchedEffect(chat.channel, chat.messages.size) {
        if (chat.messages.isNotEmpty()) list.scrollToItem(chat.messages.size - 1)
    }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("# " + chat.name, color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(
                "Abrir en la PC", color = Blurple, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clip(RoundedCornerShape(50)).clickable { dcCmd(send, "open", "id" to chat.channel) }.padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(chat.messages, key = { it.id }) { m ->
                Row {
                    Avatar(m.avatar, m.author, 30.dp)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(m.author, color = m.color?.let { Color(it) } ?: TextMain, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                            m.ts?.let {
                                Spacer(Modifier.width(6.dp))
                                Text(hhmm.format(Date(it * 1000)), color = TextDim, fontSize = 11.sp)
                            }
                        }
                        Text(m.text, color = TextMain, fontSize = 14.sp)
                    }
                }
            }
        }
        Text("Solo lectura: Discord no deja escribir desde otras apps.", color = TextDim, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

// ---------- compartir pantalla ----------

@Composable
private fun ScreenTab(d: DiscordData) {
    val send = LocalSend.current
    val st = d.state ?: return
    if (!st.canShare) {
        EmptyHint("No disponible", "Discord no le dio permiso a Deckito para compartir pantalla.")
        return
    }
    if (st.sharing == true) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            ScreenGlyph(Bad, Modifier.size(44.dp))
            Spacer(Modifier.height(8.dp))
            Text("Estás compartiendo", color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            st.shareName?.let { Text(it, color = TextDim, fontSize = 15.sp) }
            Spacer(Modifier.height(14.dp))
            Pill("Dejar de compartir", Bad) { dcCmd(send, "share_stop") }
        }
        return
    }
    if (st.voice == null) {
        EmptyHint("Primero entrá a un canal", "Para compartir pantalla tenés que estar en un canal de voz o en una llamada.")
        return
    }
    // La lista de programas se pide mientras esta pestaña está a la vista.
    LaunchedEffect(Unit) {
        while (true) {
            dcCmd(send, "apps")
            delay(10_000)
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Blurple).clickable { dcCmd(send, "share") }.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ScreenGlyph(Color.White, Modifier.size(26.dp))
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Pantalla completa u otra ventana", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text("Se elige en el selector de Discord, en la PC: Discord no deja elegirla desde el celular",
                    color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
            }
        }
        Spacer(Modifier.height(8.dp))
        Section("JUEGOS: DIRECTO DESDE ACÁ (OTRAS APPS ABREN EL SELECTOR EN LA PC)")
        val apps = d.apps
        if (apps == null) {
            Text("Buscando programas abiertos…", color = TextDim, fontSize = 14.sp)
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(apps, key = { it.pid }) { a ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(TextMain.copy(alpha = 0.05f))
                            .clickable { dcCmd(send, "share_app", "pid" to a.pid) }.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(a.name, color = TextMain, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        // Lo que ya se probó: Discord la compartió directo (juego) o abrió el selector.
                        when (a.direct) {
                            true -> Text("Compartir directo", color = Blurple, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            false -> Text("Se elige en la PC", color = TextDim, fontSize = 13.sp)
                            null -> Text("Compartir", color = Blurple, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

// ---------- barra chica (para cualquier pantalla) ----------

/** La llamada en una barra: canal, quién está y los botones. */
@Composable
internal fun DiscordCallBar(d: DiscordData) {
    val st = d.state
    if (st == null || st.status != "ready") {
        AutoText(if (st?.status == "not_running") "Discord cerrado" else "Discord…", Modifier.fillMaxSize(0.7f), TextDim, FontWeight.Normal, mono = false)
        return
    }
    val voice = st.voice
    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(voice?.name ?: "Sin llamada", color = if (voice != null) TextMain else TextDim, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (voice != null) Row(horizontalArrangement = Arrangement.spacedBy((-6).dp)) {
                for (m in voice.members.take(6)) Avatar(m.avatar, m.name, 24.dp, ring = if (m.speaking) Good else null)
            }
        }
        CallButtons(st, Modifier.weight(1.3f).fillMaxHeight(0.8f)) { }
    }
}

// ---------- piezas ----------

/** Imagen redonda (o cuadrada redondeada) de internet; si no hay, la inicial en un color fijo por nombre. */
@Composable
private fun Avatar(url: String?, name: String, size: Dp, ring: Color? = null, square: Boolean = false) {
    val bmp = url?.let { LocalTextures.current[WEB_IMAGE_PREFIX + it] }
    val shape = if (square) RoundedCornerShape(size * 0.3f) else CircleShape
    var m = Modifier.size(size)
    if (ring != null) m = m.border(2.dp, ring, shape).padding(3.dp)
    Box(m.clip(shape), contentAlignment = Alignment.Center) {
        if (bmp != null) {
            Image(bmp, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            val hue = ((name.hashCode() and 0x7fffffff) % 360).toFloat()
            Box(Modifier.fillMaxSize().background(Color.hsv(hue, 0.5f, 0.7f)), contentAlignment = Alignment.Center) {
                AutoText(name.take(1).uppercase(), Modifier.fillMaxSize(0.6f), Color.White, mono = false)
            }
        }
    }
}

/** Aviso de un pedido que falló (desaparece solo). */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.ErrorBanner(err: Pair<String, Long>?) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    // Los avisos largos (p. ej. "elegí en la PC") quedan más tiempo.
    val shown = 4000L + (err?.first?.length ?: 0) * 30L
    LaunchedEffect(err) {
        now = SystemClock.elapsedRealtime()
        delay(shown)
        now = SystemClock.elapsedRealtime()
    }
    if (err == null || now - err.second > shown - 100) return
    Text(
        err.first, color = Color.White, fontSize = 14.sp, textAlign = TextAlign.Center,
        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 64.dp).clip(RoundedCornerShape(12.dp)).background(Bad.copy(alpha = 0.92f)).padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

// Íconos dibujados a mano (sin la librería de íconos, que pesa varios MB).

private fun DrawScope.slash(c: Color, w: Float) {
    drawLine(c, Offset(size.width * 0.12f, size.height * 0.08f), Offset(size.width * 0.88f, size.height * 0.92f), w * 1.2f, StrokeCap.Round)
}

@Composable
private fun MicGlyph(c: Color, modifier: Modifier, slashed: Boolean = false) {
    Canvas(modifier) {
        val w = size.minDimension * 0.1f
        val cx = size.width / 2
        drawRoundRect(c, Offset(cx - size.width * 0.16f, size.height * 0.05f), Size(size.width * 0.32f, size.height * 0.55f), androidx.compose.ui.geometry.CornerRadius(size.width * 0.16f))
        drawArc(c, 0f, 180f, false, Offset(size.width * 0.2f, size.height * 0.2f), Size(size.width * 0.6f, size.height * 0.55f), style = Stroke(w, cap = StrokeCap.Round))
        drawLine(c, Offset(cx, size.height * 0.75f), Offset(cx, size.height * 0.95f), w, StrokeCap.Round)
        if (slashed) slash(c, w)
    }
}

@Composable
private fun HeadsetGlyph(c: Color, modifier: Modifier, slashed: Boolean = false) {
    Canvas(modifier) {
        val w = size.minDimension * 0.1f
        drawArc(c, 180f, 180f, false, Offset(size.width * 0.1f, size.height * 0.1f), Size(size.width * 0.8f, size.height * 0.8f), style = Stroke(w, cap = StrokeCap.Round))
        drawRoundRect(c, Offset(size.width * 0.06f, size.height * 0.5f), Size(size.width * 0.22f, size.height * 0.4f), androidx.compose.ui.geometry.CornerRadius(w))
        drawRoundRect(c, Offset(size.width * 0.72f, size.height * 0.5f), Size(size.width * 0.22f, size.height * 0.4f), androidx.compose.ui.geometry.CornerRadius(w))
        if (slashed) slash(c, w)
    }
}

@Composable
private fun ScreenGlyph(c: Color, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.minDimension * 0.09f
        drawRoundRect(c, Offset(size.width * 0.05f, size.height * 0.12f), Size(size.width * 0.9f, size.height * 0.6f), androidx.compose.ui.geometry.CornerRadius(w * 1.5f), style = Stroke(w))
        drawLine(c, Offset(size.width * 0.5f, size.height * 0.72f), Offset(size.width * 0.5f, size.height * 0.88f), w, StrokeCap.Round)
        drawLine(c, Offset(size.width * 0.3f, size.height * 0.9f), Offset(size.width * 0.7f, size.height * 0.9f), w, StrokeCap.Round)
    }
}

@Composable
private fun HangupGlyph(c: Color, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.minDimension * 0.16f
        drawArc(c, 200f, 140f, false, Offset(size.width * 0.08f, size.height * 0.3f), Size(size.width * 0.84f, size.height * 0.7f), style = Stroke(w, cap = StrokeCap.Round))
    }
}

@Composable
private fun SpeakerGlyph(c: Color, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.minDimension * 0.1f
        val p = androidx.compose.ui.graphics.Path().apply {
            moveTo(size.width * 0.08f, size.height * 0.38f)
            lineTo(size.width * 0.28f, size.height * 0.38f)
            lineTo(size.width * 0.5f, size.height * 0.15f)
            lineTo(size.width * 0.5f, size.height * 0.85f)
            lineTo(size.width * 0.28f, size.height * 0.62f)
            lineTo(size.width * 0.08f, size.height * 0.62f)
            close()
        }
        drawPath(p, c)
        drawArc(c, -50f, 100f, false, Offset(size.width * 0.42f, size.height * 0.25f), Size(size.width * 0.4f, size.height * 0.5f), style = Stroke(w, cap = StrokeCap.Round))
    }
}

@Composable
private fun DiscordLogo(modifier: Modifier, c: Color) {
    Canvas(modifier) {
        drawRoundRect(c, Offset.Zero, size, androidx.compose.ui.geometry.CornerRadius(size.minDimension * 0.3f))
        val e = size.minDimension * 0.11f
        drawCircle(Color.White, e, Offset(size.width * 0.36f, size.height * 0.52f))
        drawCircle(Color.White, e, Offset(size.width * 0.64f, size.height * 0.52f))
    }
}
