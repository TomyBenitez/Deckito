package com.tomas.phonebox.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tomas.phonebox.ClaudeLive
import com.tomas.phonebox.ClaudePerm
import com.tomas.phonebox.ClaudeSession
import org.json.JSONObject

/*
 * Sesiones de Claude Code (widget "claude_sessions") y el aviso de permisos (en cualquier pantalla).
 * Los datos los arma el agente con los hooks de Claude Code (claude_live.rs).
 */

private val ClaudeOrange = Color(0xFFD97757)

private fun statusText(s: String) = when (s) {
    "working" -> "Trabajando"
    "permission" -> "Pide permiso"
    "waiting" -> "Esperando tu mensaje"
    else -> "Recién abierta"
}

@Composable
private fun statusColor(s: String) = when (s) {
    "working" -> Accent
    "permission" -> Warn
    "waiting" -> Good
    else -> TextDim
}

private fun ago(at: Long): String {
    val d = (System.currentTimeMillis() / 1000 - at).coerceAtLeast(0)
    return when {
        d < 60 -> "recién"
        d < 3600 -> "hace ${d / 60} min"
        d < 86400 -> "hace ${d / 3600} h"
        else -> "hace ${d / 86400} d"
    }
}

private fun permMsg(id: Long, allow: Boolean) = JSONObject().put("t", "claude_perm").put("id", id).put("allow", allow).toString()

@Composable
internal fun ClaudeSessions(live: ClaudeLive?) {
    val sessions = live?.sessions.orEmpty()
    if (sessions.isEmpty()) {
        return EmptyHint(
            "Sin sesiones de Claude",
            "Activá «Claude Code» en el panel de la PC (General) y abrí una sesión. Las que ya estaban abiertas aparecen con su próximo mensaje.",
        )
    }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val current = sessions.firstOrNull { it.id == selected } ?: sessions.first()
    Row(Modifier.fillMaxSize().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LazyColumn(Modifier.weight(0.4f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(sessions, key = { it.id }) { s ->
                SessionRow(s, s.id == current.id, live?.perms.orEmpty().count { it.session == s.id }) { selected = s.id }
            }
        }
        SessionDetail(current, live?.perms.orEmpty().filter { it.session == current.id }, Modifier.weight(0.6f).fillMaxHeight())
    }
}

@Composable
private fun SessionRow(s: ClaudeSession, on: Boolean, perms: Int, onClick: () -> Unit) {
    val c = statusColor(if (perms > 0) "permission" else s.status)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (on) ClaudeOrange.copy(alpha = 0.16f) else TextMain.copy(alpha = 0.05f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(c))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(s.title ?: s.project, color = TextMain, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val sub = when {
                perms > 0 -> "Pide permiso"
                s.status == "working" && s.tool != null -> "${statusText(s.status)} · ${s.tool}"
                else -> statusText(s.status)
            }
            Text("$sub · ${ago(s.at)}", color = c, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (s.queued != null) Text("✉", color = ClaudeOrange, fontSize = 15.sp)
    }
}

@Composable
private fun SessionDetail(s: ClaudeSession, perms: List<ClaudePerm>, modifier: Modifier) {
    val send = LocalSend.current
    val focus = LocalFocusManager.current
    var text by rememberSaveable(s.id) { mutableStateOf("") }
    fun submit() {
        val t = text.trim()
        if (t.isEmpty()) return
        send(JSONObject().put("t", "claude_msg").put("session", s.id).put("text", t.take(1500)).toString())
        text = ""
        focus.clearFocus()
    }
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.title ?: s.project, color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(statusText(if (perms.isNotEmpty()) "permission" else s.status), color = statusColor(if (perms.isNotEmpty()) "permission" else s.status),
                fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(6.dp))
        for (p in perms) {
            PermCard(p)
            Spacer(Modifier.height(6.dp))
        }
        // Conversación: tu último pedido y la última respuesta.
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            s.prompt?.let { Bubble("Vos", it, mine = true) }
            s.last?.let { Bubble("Claude", it, mine = false) }
            if (s.prompt == null && s.last == null) Text("Todavía no hay mensajes en esta sesión.", color = TextDim, fontSize = 14.sp)
        }
        Spacer(Modifier.height(6.dp))
        s.queued?.let { q ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(ClaudeOrange.copy(alpha = 0.14f)).padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("✉ En cola: $q", color = TextMain, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text("Cancelar", color = Bad, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clip(RoundedCornerShape(50)).clickable {
                        send(JSONObject().put("t", "claude_msg_cancel").put("session", s.id).toString())
                    }.padding(horizontal = 8.dp, vertical = 4.dp))
            }
            Spacer(Modifier.height(6.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                text, { text = it },
                Modifier.weight(1f),
                placeholder = { Text("Mensaje para Claude…", fontSize = 14.sp) },
                maxLines = 3,
                textStyle = androidx.compose.ui.text.TextStyle(color = TextMain, fontSize = 15.sp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submit() }),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = ClaudeOrange, unfocusedBorderColor = TextDim.copy(alpha = 0.4f), cursorColor = ClaudeOrange),
            )
            Spacer(Modifier.width(8.dp))
            Pill("Enviar") { submit() }
        }
        Text(
            if (s.status == "working") "Le llega cuando termine lo que está haciendo."
            else "Queda en cola: le llega cuando termine su próximo turno (una sesión que espera no se despierta desde acá).",
            color = TextDim, fontSize = 11.sp, maxLines = 2, modifier = Modifier.padding(top = 3.dp),
        )
    }
}

@Composable
private fun Bubble(who: String, text: String, mine: Boolean) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (mine) TextMain.copy(alpha = 0.07f) else ClaudeOrange.copy(alpha = 0.10f))
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Text(who, color = if (mine) TextDim else ClaudeOrange, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        // Claude responde en markdown: negritas, código, listas… sin los asteriscos.
        val codeBg = TextMain.copy(alpha = 0.10f)
        val styled = androidx.compose.runtime.remember(text, codeBg) { markdown(text, ClaudeOrange, codeBg) }
        Text(styled, color = TextMain, fontSize = 14.sp)
    }
}

@Composable
private fun PermCard(p: ClaudePerm) {
    val send = LocalSend.current
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).border(1.dp, Warn, RoundedCornerShape(12.dp))
            .background(Warn.copy(alpha = 0.08f)).padding(10.dp),
    ) {
        Text("Pide permiso · ${p.tool}", color = Warn, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        Text(p.detail, color = TextMain, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 4, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PermButton("Permitir", Good) { send(permMsg(p.id, true)) }
            PermButton("Denegar", Bad) { send(permMsg(p.id, false)) }
        }
    }
}

@Composable
private fun PermButton(text: String, color: Color, onClick: () -> Unit) {
    Text(
        text, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(color).clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 7.dp),
    )
}

/** Aviso arriba en cualquier pantalla cuando una sesión pide permiso (despierta la pantalla). */
@Composable
internal fun BoxScope.ClaudePermBanner(live: ClaudeLive?) {
    val p = live?.perms?.firstOrNull()
    LaunchedEffect(p?.id) { if (p != null) CareState.touch() }
    val send = LocalSend.current
    AnimatedVisibility(
        p != null,
        Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
    ) {
        // Mientras sale, `p` ya es null: se muestra el último.
        var last by androidx.compose.runtime.remember { mutableStateOf(p) }
        if (p != null) last = p
        val q = last ?: return@AnimatedVisibility
        Row(
            Modifier.widthIn(max = 760.dp).clip(RoundedCornerShape(22.dp)).background(T.wallpaper.base.copy(alpha = 0.96f))
                .border(1.dp, Warn, RoundedCornerShape(22.dp))
                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f, fill = false)) {
                Text("Claude${q.project?.let { " · $it" } ?: ""} pide permiso · ${q.tool}", color = Warn, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(q.detail, color = TextMain, fontSize = 14.sp, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            PermButton("Permitir", Good) { send(permMsg(q.id, true)) }
            PermButton("Denegar", Bad) { send(permMsg(q.id, false)) }
        }
    }
}
