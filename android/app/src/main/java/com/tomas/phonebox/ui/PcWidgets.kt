package com.tomas.phonebox.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tomas.phonebox.AppState
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Qué datos tiene que calcular el agente para mostrar estos widgets ({"t":"watch"}). */
internal fun widgetNeeds(ids: Collection<String>): Set<String> = buildSet {
    for (id in ids) when (id) {
        "stats", "cpu", "gpu", "ram", "vram", "net" -> add("pc")
        "media" -> add("media")
        "processes" -> add("procs")
        "claude", "claude_5h", "claude_week" -> add("claude")
        "discord_call", "discord_voice", "discord_chat" -> add("discord")
        "batteries" -> add("batteries")
        "steam", "steam_library" -> add("steam")
        "steam_deals" -> add("steam_deals")
        "steam_friends" -> add("steam_friends")
        "steam_ach" -> add("steam_ach")
    }
}

private fun temp(c: Float?) = c?.let { "${it.toInt()} °C" }

internal fun gb(b: Long) = String.format(Locale.US, "%.1f", b / 1073741824.0)

private fun rate(bytesPerSec: Long): String = when {
    bytesPerSec >= 1_048_576 -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / 1_048_576.0)
    bytesPerSec >= 1024 -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
    else -> "$bytesPerSec B/s"
}

@Composable
internal fun PcWidget(id: String, state: AppState, hide: Set<String> = emptySet()) {
    // Los que no usan las estadísticas de la PC.
    when (id) {
        "home_clock" -> return Tile(null) { HomeClock(state) }
        "weather" -> return Tile(null) { HomeWeather() }
        "media" -> return Tile(null) { HomeMedia(state.media) }
        "clock" -> return Tile(null) { Clock() }
        "shortcuts" -> return Tile(null) { ShortcutsGrid(state.shortcuts) }
        "processes" -> return Tile(null) { ProcessList(state.procs, state.procKilled) }
        "claude" -> return Tile(null) { ClaudeUsageView(state.claude) }
        "claude_sessions" -> return Tile(null) { ClaudeSessions(state.claudeLive) }
        "steam" -> return Tile("STEAM") { SteamMain(state.steam.local) }
        "steam_library" -> return Tile("BIBLIOTECA") { SteamLibrary(state.steam.local) }
        "steam_deals" -> return Tile(null) { SteamDealsView(state.steam.deals) }
        "steam_friends" -> return Tile("AMIGOS") { SteamFriends(state.steam.friends) }
        "steam_ach" -> return Tile("LOGROS") { SteamAchievements(state.steam.ach) }
        "claude_5h" -> return Tile("CLAUDE · 5 HORAS") { ClaudeWindowView(state.claude?.fiveHour, state.claude, weekly = false) }
        "claude_week" -> return Tile("CLAUDE · SEMANA") { ClaudeWindowView(state.claude?.week, state.claude, weekly = true) }
        "discord_voice" -> return Tile(null) { DiscordVoicePanel(state.discord) }
        "discord_chat" -> return Tile(null) { DiscordChatPanel(state.discord) }
        "discord_call" -> return Tile(null) { DiscordCallBar(state.discord) }
        "news" -> return Tile(null) { NewsPanel(state.newsFeeds) }
        "batteries" -> return Tile("BATERÍAS", action = { BatteryRefresh(state.batteries) }) { BatteryList(state.batteries) }
    }
    val pc = state.pc ?: return Tile(null) { AutoText("Esperando datos de la PC…", Modifier.fillMaxSize(0.8f), TextDim, FontWeight.Normal, mono = false) }
    val history = state.pcHistory
    when (id) {
        "stats" -> Tile(null) { HomeStats(pc, history, ::gb, ::rate, hide) }
        "cpu" -> Tile("CPU") {
            val f = pc.cpu / 100f
            RingGauge(f, "${pc.cpu.toInt()}%", temp(pc.cpuTemp), loadColor(f))
        }
        "gpu" -> Tile("GPU") {
            val f = pc.gpu?.div(100f)
            RingGauge(f, pc.gpu?.let { "${it.toInt()}%" } ?: "–", temp(pc.gpuTemp), loadColor(f ?: 0f))
        }
        "ram" -> Tile("RAM") {
            val f = if (pc.ramTotal > 0) pc.ramUsed.toFloat() / pc.ramTotal else 0f
            RingGauge(f, "${(f * 100).toInt()}%", "${gb(pc.ramUsed)} / ${gb(pc.ramTotal)} GB", loadColor(f))
        }
        "vram" -> Tile("VRAM") {
            val used = pc.vramUsed
            val total = pc.vramTotal
            val f = if (used != null && total != null && total > 0) used.toFloat() / total else null
            RingGauge(
                f,
                f?.let { "${(it * 100).toInt()}%" } ?: "–",
                if (used != null && total != null) "${gb(used)} / ${gb(total)} GB" else null,
                loadColor(f ?: 0f),
            )
        }
        "net" -> Tile("RED") {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    AutoText("↓ " + rate(pc.netRx), Modifier.weight(1f).fillMaxWidth(), Accent, align = Alignment.CenterStart)
                    AutoText("↑ " + rate(pc.netTx), Modifier.weight(1f).fillMaxWidth(), Good, align = Alignment.CenterStart)
                }
                Spacer(Modifier.width(12.dp))
                Sparkline(
                    listOf(
                        history.map { it.netRx.toFloat() } to Accent,
                        history.map { it.netTx.toFloat() } to Good,
                    ),
                    Modifier
                        .weight(1.4f)
                        .fillMaxHeight(),
                )
            }
        }
        else -> Tile(id) {}
    }
}

@Composable
private fun Clock() {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000 - now % 1000)
        }
    }
    val date = Date(now)
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        AutoText(SimpleDateFormat("HH:mm", Locale.getDefault()).format(date), Modifier.weight(2f).fillMaxWidth())
        AutoText(
            SimpleDateFormat("EEE d MMM", Locale("es", "AR")).format(date),
            Modifier.weight(1f).fillMaxWidth(),
            TextDim,
            FontWeight.Normal,
            mono = false,
        )
    }
}
