package com.tomas.phonebox

import androidx.compose.ui.graphics.ImageBitmap
import org.json.JSONObject

/** Pantalla que tiene que mostrar el celular (viene del agente en {"t":"mode"}). */
enum class Mode {
    DESKTOP, IRACING, R3E, MINECRAFT;

    /** Clave del layout en {"t":"layouts"}: iRacing y RaceRoom comparten la pantalla de carreras. */
    val screen: String
        get() = when (this) {
            DESKTOP -> "desktop"
            IRACING, R3E -> "race"
            MINECRAFT -> "minecraft"
        }

    companion object {
        fun from(s: String): Mode = when (s) {
            "iracing" -> IRACING
            "r3e" -> R3E
            "minecraft" -> MINECRAFT
            else -> DESKTOP
        }
    }
}

/** {"t":"pc",...}. Red en bytes por segundo. GPU/VRAM son null si el agente no las pudo leer. */
data class PcStats(
    val cpu: Float,
    val ramUsed: Long,
    val ramTotal: Long,
    val gpu: Float?,
    val vramUsed: Long?,
    val vramTotal: Long?,
    val netRx: Long,
    val netTx: Long,
    /** °C; null si la PC no tiene HWiNFO o LibreHardwareMonitor abiertos. */
    val cpuTemp: Float? = null,
    val gpuTemp: Float? = null,
)

/** {"t":"batteries"}: dispositivos inalámbricos de la PC. kind: pc|headphones|gamepad|mouse|keyboard|watch|speaker. */
/** level null = dormido sin valor conocido todavía (se despierta al usarlo). */
data class DeviceBattery(val name: String, val level: Int?, val kind: String, val charging: Boolean)

fun parseBatteries(o: JSONObject): List<DeviceBattery> {
    val a = o.optJSONArray("list") ?: return emptyList()
    return List(a.length()) { k ->
        a.getJSONObject(k).let {
            DeviceBattery(it.optString("name"), if (it.isNull("level")) null else it.optInt("level"), it.optString("kind"), it.optBoolean("charging"))
        }
    }
}

/**
 * {"t":"race", ...}: lo va a mandar el proveedor de iRacing/RaceRoom (Fase 3).
 * gear: -1 = R, 0 = N. Temperaturas en °C, combustible en litros, delta en segundos.
 */
data class RaceData(
    val gear: Int,
    val rpm: Float,
    val rpmMax: Float,
    val shiftRpm: Float,
    /** Luces de cambio del auto (iRacing, por marcha): primera luz, todas prendidas, parpadeo. */
    val slFirst: Float? = null,
    val slLast: Float? = null,
    val slBlink: Float? = null,
    val speed: Float,
    val water: Float?,
    val oil: Float?,
    val fuel: Float?,
    val fuelLaps: Float?,
    val delta: Float?,
    val lap: String?,
    val best: String?,
    val pos: Int?,
    /** Incidentes propios y límite (null = sin límite). Solo iRacing. */
    val inc: Int? = null,
    val incLimit: Int? = null,
    /** Pedales 0–100 y ABS actuando. */
    val thr: Int? = null,
    val brk: Int? = null,
    val abs: Boolean = false,
    /** Autos al costado: 0 apagado, 1 libre, 2 izq., 3 der., 4 ambos, 5 dos izq., 6 dos der. */
    val lr: Int? = null,
    val ahead: RelCar? = null,
    val behind: RelCar? = null,
)

/** Auto más cercano en la pista: segundos, nombre, número, posición y vueltas de diferencia (+1 = te lleva una). */
data class RelCar(val gap: Float, val name: String, val num: String, val pos: Int?, val laps: Int)

private fun parseRel(o: JSONObject?): RelCar? = o?.let {
    RelCar(
        gap = it.f("gap") ?: return null,
        name = it.optString("name"),
        num = it.optString("num"),
        pos = it.i("pos"),
        laps = it.optInt("laps"),
    )
}

/**
 * Ítem de Minecraft. `name` = como lo muestra el juego (traducido); `tex` = id de su ícono
 * (ver {"t":"mc_tex"}); `max` = 0 si no tiene durabilidad.
 */
data class Item(
    val slot: String,
    val id: String,
    val name: String?,
    val tex: String?,
    val count: Int,
    val dmg: Int,
    val max: Int,
)

/** Efecto de poción activo. `secs` = segundos restantes (-1 = infinito); `amp` 0 = nivel I. */
data class Effect(
    val id: String,
    val name: String,
    val tex: String?,
    val amp: Int,
    val secs: Int,
    val ambient: Boolean,
    val good: Boolean,
)

/** {"t":"mc", ...}: lo manda el mod de Minecraft en cada tick que algo cambia. */
data class McData(
    val x: Double,
    val y: Double,
    val z: Double,
    val dim: String,
    val biome: String?,
    val hp: Float,
    val hpMax: Float,
    val absorb: Float,
    val food: Int,
    val air: Int,
    val airMax: Int,
    val underwater: Boolean,
    val armorPts: Int,
    val xpLevel: Int,
    val xpProgress: Float,
    val hardcore: Boolean,
    val poison: Boolean,
    val wither: Boolean,
    val hungerFx: Boolean,
    val frozen: Boolean,
    val armor: List<Item>,
    val held: Item?,
    val offhand: Item?,
    val effects: List<Effect>,
    val slim: Boolean,
    val fps: Int?,
    // Los de abajo son null si el mod es viejo y no los manda.
    /** Saturación (la comida "oculta"), 0–20. */
    val sat: Float?,
    /** Hora del Overworld en minutos desde las 0:00 (0–1439) y número de día (desde 0). */
    val clock: Int?,
    val day: Long?,
    /** "clear", "rain" o "thunder". */
    val weather: String?,
    /** Luz en el bloque de los pies: de bloques, de cielo y combinada (como la usa el juego). */
    val lightBlock: Int?,
    val lightSky: Int?,
    val light: Int?,
    /** Con esta luz pueden aparecer monstruos (regla del juego, la calcula el mod). */
    val spawn: Boolean?,
    /** Bloques por segundo: total y horizontal. */
    val speed: Float?,
    val hspeed: Float?,
    /** Hacia dónde mira, en grados como F3 (0 = sur, 90 = oeste). */
    val yaw: Float?,
    val death: DeathPos?,
)

/** Dónde murió por última vez. */
data class DeathPos(val dim: String, val x: Int, val y: Int, val z: Int)

/** Prefijo de la carátula del tema en el mapa de texturas (solo se guarda la última). */
const val MEDIA_ART_PREFIX = "media:"

/**
 * {"t":"media"}: lo que suena en la PC (Spotify, YouTube en el navegador…). `title` null = nada.
 * `pos`/`dur` en segundos; `at` = SystemClock.elapsedRealtime() al llegar, para que el progreso
 * avance entre mensajes. `volume` 0–100 (volumen general de Windows).
 */
data class MediaState(
    val app: String?,
    val title: String?,
    val artist: String?,
    val album: String?,
    val playing: Boolean,
    val pos: Int?,
    val dur: Int?,
    val art: String?,
    val canPrev: Boolean,
    val canNext: Boolean,
    val canToggle: Boolean,
    /** Se puede adelantar/atrasar (la app acepta cambiar la posición). */
    val canSeek: Boolean,
    val volume: Int?,
    val muted: Boolean,
    val at: Long,
)

/** Cuadro del jugador dibujado por el juego; `at` = SystemClock.elapsedRealtime() al llegar. */
class LiveFrame(val image: ImageBitmap, val at: Long)

/** Posición de un widget en la grilla (en celdas). `hide`: partes que no se muestran (tira de estadísticas). */
data class WidgetPos(val w: String, val x: Int, val y: Int, val cw: Int, val ch: Int, val hide: Set<String> = emptySet())

data class ScreenLayout(val cols: Int, val rows: Int, val widgets: List<WidgetPos>)

/**
 * Una pantalla de las que se pasan deslizando. El orden, los nombres y cuáles se ocultan se arman
 * en el panel web. `race` y `minecraft` aparecen solo con ese juego abierto.
 */
data class Page(val id: String, val name: String, val hidden: Boolean = false) {
    /** Modo de juego al que pertenece (null = pantalla de siempre). */
    val game: String? get() = id.takeIf { it == "race" || it == "minecraft" }
}

val DEFAULT_PAGES = listOf(
    Page("desktop", "Inicio"), Page("news", "Noticias"), Page("shortcuts", "Accesos"), Page("processes", "Procesos"),
    Page("claude", "Claude"), Page("discord", "Discord"), Page("race", "Carreras"), Page("minecraft", "Minecraft"),
)

/** Un grupo de procesos con el mismo nombre (como el administrador de tareas). `sys` = no se puede finalizar. */
data class ProcRow(val name: String, val count: Int, val cpu: Float, val mem: Long, val sys: Boolean)

/** `cpu`: uso total (%); `ramUsed`/`ramTotal` en bytes (0 si el agente es viejo). */
data class Procs(val total: Int, val list: List<ProcRow>, val cpu: Float, val ramUsed: Long, val ramTotal: Long)

/** Resultado de finalizar un proceso, para avisar en pantalla. */
data class ProcKilled(val name: String, val killed: Int, val failed: Int, val protected: Boolean, val at: Long)

/** Claves en el mapa de texturas: ícono de un acceso a una app ("sc:<id>") e imagen bajada de internet ("web:<url>"). */
const val SHORTCUT_ICON_PREFIX = "sc:"
const val WEB_IMAGE_PREFIX = "web:"
/** Ícono del ejecutable de un proceso ("proc:<nombre>"). */
const val PROC_ICON_PREFIX = "proc:"

/** Acceso directo (se define en el panel). `img`: favicon o imagen de Steam que se baja el celular; `icon`: emoji. */
data class Shortcut(val id: String, val name: String, val kind: String, val color: Long, val img: String?, val icon: String?)

/** Uso de Claude: porcentaje usado y cuándo se reinicia (segundos Unix) de cada ventana. `at` = cuándo se midió. */
data class ClaudeWindow(val used: Float, val resetsAt: Long)
// ---------- Steam (steam.rs en el agente) ----------

data class SteamGame(val appid: Long, val name: String?, val last: Long, val minutes: Long, val installed: Boolean = true, val size: Long = 0)
data class SteamDownload(val appid: Long, val name: String, val done: Long, val total: Long, val paused: Boolean, val rate: Long)
data class SteamRunning(val appid: Long, val name: String?, val since: Long)
data class SteamLocal(
    val running: SteamRunning?, val downloads: List<SteamDownload>, val recent: List<SteamGame>, val library: List<SteamGame>,
    val hasKey: Boolean, val user: String?, val error: String?,
)
data class SteamDeal(val appid: Long, val name: String, val discount: Int, val final: String?, val original: String?, val until: Long = 0)
data class SteamDeals(val specials: List<SteamDeal>, val free: List<SteamDeal>, val wishlist: List<SteamDeal>?, val wishlistError: String?)
/** state: 0 desconectado, 1 conectado, 2 ocupado, 3 ausente, 4 durmiendo, 5/6 quiere intercambiar/jugar. */
data class SteamFriend(val id: String, val name: String, val avatar: String?, val state: Int, val game: String?)
data class SteamAchievement(val name: String, val desc: String, val icon: String?, val at: Long)
data class SteamAchGame(val appid: Long, val name: String, val done: Int, val total: Int, val recent: List<SteamAchievement>)
/** `error` = "no_key" (falta la clave en el panel) u otro texto. */
data class SteamList<T>(val items: List<T>?, val error: String?)

data class SteamData(
    val local: SteamLocal? = null,
    val deals: SteamDeals? = null,
    val friends: SteamList<SteamFriend>? = null,
    val ach: SteamList<SteamAchGame>? = null,
)

/** Imagen chica (231×87) y grande (460×215) de un juego, del CDN de Steam. */
fun steamCapsule(appid: Long) = "https://cdn.cloudflare.steamstatic.com/steam/apps/$appid/capsule_231x87.jpg"
fun steamHeader(appid: Long) = "https://cdn.cloudflare.steamstatic.com/steam/apps/$appid/header.jpg"

private fun steamGames(a: org.json.JSONArray?): List<SteamGame> = (0 until (a?.length() ?: 0)).map { k ->
    val g = a!!.getJSONObject(k)
    SteamGame(g.optLong("appid"), g.str("name"), g.optLong("last"), g.optLong("minutes"), g.optBoolean("installed", true), g.optLong("size"))
}

fun parseSteam(o: JSONObject): SteamLocal {
    val d = o.optJSONArray("downloads")
    return SteamLocal(
        running = o.optJSONObject("running")?.let { SteamRunning(it.optLong("appid"), it.str("name"), it.optLong("since")) },
        downloads = (0 until (d?.length() ?: 0)).map { k ->
            val x = d!!.getJSONObject(k)
            SteamDownload(x.optLong("appid"), x.optString("name"), x.optLong("done"), x.optLong("total"), x.optBoolean("paused"), x.optLong("rate"))
        },
        recent = steamGames(o.optJSONArray("recent")),
        library = steamGames(o.optJSONArray("library")),
        hasKey = o.optBoolean("has_key"), user = o.str("user"), error = o.str("error"),
    )
}

private fun steamDeals(a: org.json.JSONArray?): List<SteamDeal> = (0 until (a?.length() ?: 0)).map { k ->
    val x = a!!.getJSONObject(k)
    SteamDeal(x.optLong("appid"), x.optString("name"), x.optInt("discount"), x.str("final"), x.str("original"), x.optLong("until"))
}

fun parseSteamDeals(o: JSONObject) = SteamDeals(
    steamDeals(o.optJSONArray("specials")), steamDeals(o.optJSONArray("free")),
    if (o.isNull("wishlist")) null else steamDeals(o.optJSONArray("wishlist")), o.str("wishlist_error"),
)

fun parseSteamFriends(o: JSONObject): SteamList<SteamFriend> {
    val a = o.optJSONArray("friends")
    return SteamList(a?.let { (0 until it.length()).map { k ->
        val f = it.getJSONObject(k)
        SteamFriend(f.optString("id"), f.optString("name"), f.str("avatar"), f.optInt("state"), f.str("game"))
    } }, o.str("error"))
}

fun parseSteamAch(o: JSONObject): SteamList<SteamAchGame> {
    val a = o.optJSONArray("games")
    return SteamList(a?.let { (0 until it.length()).map { k ->
        val g = it.getJSONObject(k)
        val r = g.optJSONArray("recent")
        SteamAchGame(g.optLong("appid"), g.optString("name"), g.optInt("done"), g.optInt("total"),
            (0 until (r?.length() ?: 0)).map { j -> r!!.getJSONObject(j).let { x -> SteamAchievement(x.optString("name"), x.optString("desc"), x.str("icon"), x.optLong("at")) } })
    } }, o.str("error"))
}

/** Sesión de Claude Code (hooks; ver claude_live.rs en el agente). status: working | permission | waiting | new. */
data class ClaudeSession(
    val id: String, val project: String, val title: String?, val status: String,
    val last: String?, val prompt: String?, val tool: String?, val queued: String?, val at: Long,
)

data class ClaudePerm(val id: Long, val session: String, val project: String?, val tool: String, val detail: String, val at: Long)

data class ClaudeLive(val sessions: List<ClaudeSession> = emptyList(), val perms: List<ClaudePerm> = emptyList())

data class ClaudeUsage(val fiveHour: ClaudeWindow?, val week: ClaudeWindow?, val model: String?, val at: Long)

// ---------- Discord ----------

data class DcMember(val id: String, val name: String, val avatar: String?, val mute: Boolean, val deaf: Boolean, val speaking: Boolean)
data class DcVoice(val id: String, val name: String, val guild: String?, val members: List<DcMember>)

/**
 * {"t":"discord"}. `status`: ready, connecting, authorize (esperando que se acepte en la PC),
 * not_running, no_config, error, idle. `sharing` null = Discord todavía no dijo.
 */
data class DiscordState(
    val status: String,
    val msg: String,
    val user: String,
    val avatar: String?,
    val mute: Boolean,
    val deaf: Boolean,
    val voice: DcVoice?,
    val sharing: Boolean?,
    val shareName: String?,
    val canShare: Boolean,
    val canChat: Boolean,
)

data class DcGuild(val id: String, val name: String, val icon: String?)
data class DcChannel(val id: String, val name: String, val voice: Boolean)
data class DcMessage(val id: String, val author: String, val avatar: String?, val color: Long?, val text: String, val ts: Long?)
data class DcChat(val channel: String, val name: String, val messages: List<DcMessage>)
/** direct: true = Discord la comparte directo (juego), false = abre el selector en la PC, null = no se sabe. */
data class DcApp(val pid: Int, val name: String, val direct: Boolean? = null)

/** Lo de Discord junto (cambia seguido: así no se mezcla con lo demás). `error`: último pedido que falló. */
data class DiscordData(
    val state: DiscordState? = null,
    val guilds: List<DcGuild> = emptyList(),
    val channels: Map<String, List<DcChannel>> = emptyMap(),
    val chat: DcChat? = null,
    val apps: List<DcApp>? = null,
    val error: Pair<String, Long>? = null,
)

private fun JSONObject.str(key: String): String? = if (has(key) && !isNull(key)) optString(key).ifEmpty { null } else null

fun parseDiscord(o: JSONObject): DiscordState {
    val v = o.optJSONObject("voice")
    val voice = v?.let {
        val ms = it.optJSONArray("members")
        DcVoice(
            it.optString("id"), it.optString("name"), it.str("guild"),
            List(ms?.length() ?: 0) { k ->
                val m = ms!!.getJSONObject(k)
                DcMember(m.optString("id"), m.optString("name"), m.str("avatar"), m.optBoolean("mute"), m.optBoolean("deaf"), m.optBoolean("speaking"))
            },
        )
    }
    return DiscordState(
        o.optString("status"), o.optString("msg"), o.optString("user"), o.str("avatar"),
        o.optBoolean("mute"), o.optBoolean("deaf"), voice,
        if (o.has("sharing") && !o.isNull("sharing")) o.getBoolean("sharing") else null,
        o.str("share_name"), o.optBoolean("can_share"), o.optBoolean("can_chat"),
    )
}

fun parseDcGuilds(o: JSONObject): List<DcGuild> {
    val a = o.optJSONArray("guilds") ?: return emptyList()
    return List(a.length()) { k -> a.getJSONObject(k).let { DcGuild(it.optString("id"), it.optString("name"), it.str("icon")) } }
}

fun parseDcChannels(o: JSONObject): List<DcChannel> {
    val a = o.optJSONArray("channels") ?: return emptyList()
    return List(a.length()) { k -> a.getJSONObject(k).let { DcChannel(it.optString("id"), it.optString("name"), it.optBoolean("voice")) } }
}

fun parseDcChat(o: JSONObject): DcChat {
    val a = o.optJSONArray("messages")
    val msgs = List(a?.length() ?: 0) { k ->
        val m = a!!.getJSONObject(k)
        val color = if (m.has("color") && !m.isNull("color")) runCatching {
            val c = m.get("color")
            if (c is Number) (c.toLong() or 0xFF000000) and 0xFFFFFFFF else android.graphics.Color.parseColor(c.toString()).toLong() and 0xFFFFFFFF
        }.getOrNull() else null
        DcMessage(m.optString("id"), m.optString("author"), m.str("avatar"), color, m.optString("text"), if (m.has("ts") && !m.isNull("ts")) m.getLong("ts") else null)
    }
    return DcChat(o.optString("channel"), o.optString("name"), msgs)
}

fun parseDcApps(o: JSONObject): List<DcApp> {
    val a = o.optJSONArray("apps") ?: return emptyList()
    return List(a.length()) { k ->
        a.getJSONObject(k).let { DcApp(it.optInt("pid"), it.optString("name"), if (it.isNull("direct")) null else it.optBoolean("direct")) }
    }
}

data class AppState(
    val connected: Boolean = false,
    /** Por dónde está conectado: "USB" o "Wi-Fi · <ip>". */
    val via: String? = null,
    /** Hay una PC vinculada por QR. */
    val paired: Boolean = false,
    /** La PC rechazó el token (se generó un código nuevo): hay que volver a escanear. */
    val authError: Boolean = false,
    val agentVersion: String? = null,
    val mode: Mode = Mode.DESKTOP,
    val layouts: Map<String, ScreenLayout> = emptyMap(),
    val pages: List<Page> = DEFAULT_PAGES,
    val procs: Procs? = null,
    val procKilled: ProcKilled? = null,
    val shortcuts: List<Shortcut> = emptyList(),
    /** Fuentes de noticias del panel (null = el agente no las mandó: versión vieja). */
    val newsFeeds: List<NewsFeed>? = null,
    val claude: ClaudeUsage? = null,
    /** Sesiones de Claude Code y pedidos de permiso (null = el agente no mandó nada). */
    val claudeLive: ClaudeLive? = null,
    val steam: SteamData = SteamData(),
    val discord: DiscordData = DiscordData(),
    val pc: PcStats? = null,
    /** Batería de los inalámbricos de la PC (null = todavía no llegó). */
    val batteries: List<DeviceBattery>? = null,
    /** Últimas muestras de PC (1 por segundo) para los gráficos chicos. */
    val pcHistory: List<PcStats> = emptyList(),
    val race: RaceData? = null,
    val mc: McData? = null,
    val media: MediaState? = null,
)

// ---------- parseo ----------

private fun JSONObject.f(key: String): Float? =
    if (has(key) && !isNull(key)) getDouble(key).toFloat() else null

private fun JSONObject.i(key: String): Int? =
    if (has(key) && !isNull(key)) getInt(key) else null

private fun JSONObject.l(key: String): Long? =
    if (has(key) && !isNull(key)) getLong(key) else null

private fun JSONObject.s(key: String): String? =
    if (has(key) && !isNull(key)) getString(key) else null

fun parsePc(o: JSONObject) = PcStats(
    cpu = o.f("cpu") ?: 0f,
    ramUsed = o.optLong("ram_used"),
    ramTotal = o.optLong("ram_total"),
    gpu = o.f("gpu"),
    vramUsed = o.l("vram_used"),
    vramTotal = o.l("vram_total"),
    netRx = o.optLong("net_rx"),
    netTx = o.optLong("net_tx"),
    cpuTemp = o.f("cpu_temp"),
    gpuTemp = o.f("gpu_temp"),
)

fun parseRace(o: JSONObject) = RaceData(
    gear = o.i("gear") ?: 0,
    rpm = o.f("rpm") ?: 0f,
    rpmMax = o.f("rpm_max") ?: 8000f,
    shiftRpm = o.f("shift_rpm") ?: (o.f("rpm_max") ?: 8000f) * 0.95f,
    slFirst = o.f("sl_first")?.takeIf { it > 0f },
    slLast = o.f("sl_last")?.takeIf { it > 0f },
    slBlink = o.f("sl_blink")?.takeIf { it > 0f },
    speed = o.f("speed") ?: 0f,
    water = o.f("water"),
    oil = o.f("oil"),
    fuel = o.f("fuel"),
    fuelLaps = o.f("fuel_laps"),
    delta = o.f("delta"),
    lap = o.s("lap"),
    best = o.s("best"),
    pos = o.i("pos"),
    inc = o.i("inc"),
    incLimit = o.i("inc_limit"),
    thr = o.i("thr"),
    brk = o.i("brk"),
    abs = o.optBoolean("abs"),
    lr = o.i("lr"),
    ahead = parseRel(o.optJSONObject("ahead")),
    behind = parseRel(o.optJSONObject("behind")),
)

private fun parseEffect(o: JSONObject) = Effect(
    id = o.s("id") ?: "",
    name = o.s("name") ?: "",
    tex = o.s("tex"),
    amp = o.i("amp") ?: 0,
    secs = o.i("secs") ?: -1,
    ambient = o.optBoolean("ambient"),
    good = o.optBoolean("good", true),
)

private fun parseItem(o: JSONObject) = Item(
    slot = o.s("slot") ?: "",
    id = o.s("item") ?: "",
    name = o.s("name"),
    tex = o.s("tex"),
    count = o.i("count") ?: 1,
    dmg = o.i("dmg") ?: 0,
    max = o.i("max") ?: 0,
)

fun parseMc(o: JSONObject): McData {
    val pos = o.optJSONArray("pos")
    val armorJson = o.optJSONArray("armor")
    val armor = buildList {
        if (armorJson != null) {
            for (k in 0 until armorJson.length()) add(parseItem(armorJson.getJSONObject(k)))
        }
    }
    return McData(
        x = pos?.optDouble(0) ?: 0.0,
        y = pos?.optDouble(1) ?: 0.0,
        z = pos?.optDouble(2) ?: 0.0,
        dim = o.s("dim") ?: "overworld",
        biome = o.s("biome"),
        hp = o.f("hp") ?: 0f,
        hpMax = o.f("hp_max") ?: 20f,
        absorb = o.f("absorb") ?: 0f,
        food = o.i("food") ?: 0,
        air = o.i("air") ?: 300,
        airMax = o.i("air_max") ?: 300,
        underwater = o.optBoolean("underwater"),
        armorPts = o.i("armor_pts") ?: 0,
        xpLevel = o.i("xp_level") ?: 0,
        xpProgress = o.f("xp_progress") ?: 0f,
        hardcore = o.optBoolean("hardcore"),
        poison = o.optBoolean("poison"),
        wither = o.optBoolean("wither"),
        hungerFx = o.optBoolean("hunger_fx"),
        frozen = o.optBoolean("frozen"),
        armor = armor,
        held = o.optJSONObject("held")?.let(::parseItem),
        offhand = o.optJSONObject("offhand")?.let(::parseItem),
        effects = o.optJSONArray("effects")?.let { a -> List(a.length()) { parseEffect(a.getJSONObject(it)) } }.orEmpty(),
        slim = o.optBoolean("slim"),
        fps = o.i("fps"),
        sat = o.f("sat"),
        clock = o.i("clock"),
        day = o.l("day"),
        weather = o.s("weather"),
        lightBlock = o.i("light_block"),
        lightSky = o.i("light_sky"),
        light = o.i("light"),
        spawn = if (o.has("spawn") && !o.isNull("spawn")) o.getBoolean("spawn") else null,
        speed = o.f("speed"),
        hspeed = o.f("hspeed"),
        yaw = o.f("yaw"),
        death = o.optJSONObject("death")?.let { d ->
            val p = d.optJSONArray("pos")
            DeathPos(d.s("dim") ?: "", p?.optInt(0) ?: 0, p?.optInt(1) ?: 0, p?.optInt(2) ?: 0)
        },
    )
}

fun parseMedia(o: JSONObject, at: Long) = MediaState(
    app = o.s("app")?.takeIf { it.isNotBlank() },
    title = o.s("title")?.takeIf { it.isNotBlank() },
    artist = o.s("artist")?.takeIf { it.isNotBlank() },
    album = o.s("album")?.takeIf { it.isNotBlank() },
    playing = o.optBoolean("playing"),
    pos = o.i("pos"),
    dur = o.i("dur"),
    art = o.s("art"),
    canPrev = o.optBoolean("can_prev"),
    canNext = o.optBoolean("can_next"),
    canToggle = o.optBoolean("can_toggle", true),
    canSeek = o.optBoolean("can_seek"),
    volume = o.i("volume"),
    muted = o.optBoolean("muted"),
    at = at,
)

fun parsePages(o: JSONObject): List<Page> {
    val arr = o.optJSONArray("pages") ?: return DEFAULT_PAGES
    val out = buildList {
        for (k in 0 until arr.length()) {
            val p = arr.optJSONObject(k) ?: continue
            val id = p.optString("id")
            if (id.isNotEmpty()) add(Page(id, p.optString("name", id), p.optBoolean("hidden")))
        }
    }
    return out.ifEmpty { DEFAULT_PAGES }
}

fun parseProcs(o: JSONObject): Procs {
    val arr = o.optJSONArray("list")
    val list = buildList {
        if (arr != null) for (k in 0 until arr.length()) {
            val p = arr.getJSONObject(k)
            add(ProcRow(p.optString("name"), p.optInt("count", 1), p.optDouble("cpu", 0.0).toFloat(), p.optLong("mem"), p.optBoolean("sys")))
        }
    }
    return Procs(
        o.optInt("n", list.sumOf { it.count }), list,
        o.optDouble("cpu", list.sumOf { it.cpu.toDouble() }).toFloat(), o.optLong("ram_used"), o.optLong("ram_total"),
    )
}

fun parseShortcuts(o: JSONObject): List<Shortcut> {
    val arr = o.optJSONArray("items") ?: return emptyList()
    return buildList {
        for (k in 0 until arr.length()) {
            val s = arr.getJSONObject(k)
            val color = runCatching { android.graphics.Color.parseColor(s.optString("color", "#4F8CFF")).toLong() and 0xFFFFFFFF }
                .getOrDefault(0xFF4F8CFF)
            add(Shortcut(s.optString("id"), s.optString("name"), s.optString("kind"), color, s.optString("img").takeIf { it.startsWith("https://") }, s.optString("icon").ifEmpty { null }))
        }
    }
}

/** Fuente de noticias: link de un diario/blog o su RSS. `name` vacío = el título del feed. */
data class NewsFeed(val url: String, val name: String)

fun parseNewsFeeds(o: JSONObject): List<NewsFeed> {
    val a = o.optJSONArray("feeds") ?: return emptyList()
    return List(a.length()) { k -> a.getJSONObject(k).let { NewsFeed(it.optString("url"), it.optString("name")) } }
        .filter { it.url.startsWith("http://") || it.url.startsWith("https://") }
}

fun parseClaudeLive(o: JSONObject): ClaudeLive {
    val ss = o.optJSONArray("sessions")
    val ps = o.optJSONArray("perms")
    return ClaudeLive(
        sessions = (0 until (ss?.length() ?: 0)).map { k ->
            val s = ss!!.getJSONObject(k)
            ClaudeSession(
                s.optString("id"), s.str("project") ?: "?", s.str("title"), s.optString("status"),
                s.str("last"), s.str("prompt"), s.str("tool"), s.str("queued"), s.optLong("at"),
            )
        },
        perms = (0 until (ps?.length() ?: 0)).map { k ->
            val p = ps!!.getJSONObject(k)
            ClaudePerm(p.optLong("id"), p.optString("session"), p.str("project"), p.optString("tool"), p.optString("detail"), p.optLong("at"))
        },
    )
}

fun parseClaude(o: JSONObject): ClaudeUsage {
    fun w(key: String) = o.optJSONObject(key)?.let { ClaudeWindow(it.optDouble("used", 0.0).toFloat(), it.optLong("resets_at")) }
    return ClaudeUsage(w("five_hour"), w("seven_day"), o.optString("model").ifEmpty { null }, o.optLong("at"))
}

fun parseLayouts(o: JSONObject): Map<String, ScreenLayout> {
    val screens = o.optJSONObject("screens") ?: return emptyMap()
    val out = HashMap<String, ScreenLayout>()
    for (name in screens.keys()) {
        val s = screens.getJSONObject(name)
        val ws = s.optJSONArray("widgets")
        val widgets = buildList {
            if (ws != null) for (k in 0 until ws.length()) {
                val w = ws.getJSONObject(k)
                val hide = w.optJSONArray("hide")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet()
                add(WidgetPos(w.optString("w"), w.optInt("x"), w.optInt("y"), w.optInt("cw", 1), w.optInt("ch", 1), hide))
            }
        }
        out[name] = ScreenLayout(s.optInt("cols", 12).coerceAtLeast(1), s.optInt("rows", 6).coerceAtLeast(1), widgets)
    }
    return out
}
