package com.tomas.phonebox.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tomas.phonebox.AppState
import com.tomas.phonebox.Mode
import kotlinx.coroutines.delay

/**
 * Cuidado de la pantalla y de la batería de un celular que queda siempre prendido y enchufado.
 * Se elige acá o en el panel web: el agente lo guarda (care.json) y lo reparte con {"t":"care"}; acá queda una
 * copia en SharedPreferences para arrancar sin esperar.
 *
 * - Pixel shift: todo el contenido se corre 2–3 dp cada 2 min (los bordes no quedan siempre en los mismos píxeles).
 * - Atenuar sin uso: tras N minutos sin tocarla (nunca en juegos) baja el brillo, pide 60 Hz, deja de pedirle
 *   datos a la PC y oscurece; el primer toque solo la despierta.
 * - Con la PC apagada o desconectada > 2 min deja que el celular se apague solo.
 * - Avisos de carga: una app no puede cortar la carga (eso lo hace el sistema: en HyperOS, Batería →
 *   Protección de la batería); avisa al llegar al máximo enchufado y al bajar del mínimo.
 */
object CareState {
    var pixelShift by mutableStateOf(true)
        private set
    /** 0 = nunca. */
    var dimMinutes by mutableIntStateOf(5)
        private set
    var sleepWhenPcOff by mutableStateOf(true)
        private set
    var chargeAlerts by mutableStateOf(true)
        private set
    var chargeLow by mutableIntStateOf(20)
        private set
    var chargeHigh by mutableIntStateOf(80)
        private set

    /** Último toque (no se guarda). */
    var lastTouch by mutableLongStateOf(System.currentTimeMillis())
        private set
    /** Atenuada ahora (no se guarda). */
    var dimmed by mutableStateOf(false)
        internal set

    private var prefs: SharedPreferences? = null

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences("phonebox_ui", Context.MODE_PRIVATE)
        prefs = p
        pixelShift = p.getBoolean("care_shift", true)
        dimMinutes = p.getInt("care_dim", 5)
        sleepWhenPcOff = p.getBoolean("care_sleep", true)
        chargeAlerts = p.getBoolean("care_charge", true)
        chargeLow = p.getInt("care_low", 20)
        chargeHigh = p.getInt("care_high", 80)
    }

    fun set(
        shift: Boolean = pixelShift, dim: Int = dimMinutes, sleep: Boolean = sleepWhenPcOff,
        alerts: Boolean = chargeAlerts, low: Int = chargeLow, high: Int = chargeHigh,
    ) {
        store(shift, dim, sleep, alerts, low, high)
        touch()
    }

    private fun store(shift: Boolean, dim: Int, sleep: Boolean, alerts: Boolean, low: Int, high: Int) {
        pixelShift = shift; dimMinutes = dim; sleepWhenPcOff = sleep
        chargeAlerts = alerts; chargeLow = low; chargeHigh = high
        prefs?.edit()?.putBoolean("care_shift", shift)?.putInt("care_dim", dim)?.putBoolean("care_sleep", sleep)
            ?.putBoolean("care_charge", alerts)?.putInt("care_low", low)?.putInt("care_high", high)?.apply()
    }

    /** {"t":"care_set"} para el agente (lo guarda y se lo pasa al panel y a los demás celulares). */
    fun setMessage(): String =
        """{"t":"care_set","shift":$pixelShift,"dim":$dimMinutes,"sleep":$sleepWhenPcOff,"alerts":$chargeAlerts,"low":$chargeLow,"high":$chargeHigh}"""

    /** {"t":"care",…} del agente (elegido en el panel o en otro celular). Hilo principal. */
    fun fromAgent(o: org.json.JSONObject) {
        store(
            o.optBoolean("shift", pixelShift), o.optInt("dim", dimMinutes), o.optBoolean("sleep", sleepWhenPcOff),
            o.optBoolean("alerts", chargeAlerts), o.optInt("low", chargeLow), o.optInt("high", chargeHigh),
        )
    }

    fun touch() {
        lastTouch = System.currentTimeMillis()
        dimmed = false
    }
}

/** Ve todos los toques sin consumirlos (para saber cuándo se usó por última vez). */
internal fun Modifier.trackTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(PointerEventPass.Initial)
            CareState.touch()
        }
    }
}

/** Corrimiento actual del contenido (pixel shift), animado despacio. */
@Composable
internal fun rememberPixelShift(): DpOffset {
    var step by remember { mutableIntStateOf(0) }
    val on = CareState.pixelShift
    LaunchedEffect(on) {
        if (!on) return@LaunchedEffect
        while (true) {
            delay(120_000)
            step++
        }
    }
    val (x, y) = if (on) SHIFTS[step % SHIFTS.size] else 0 to 0
    val ax by animateDpAsState(x.dp, tween(4000), label = "shiftX")
    val ay by animateDpAsState(y.dp, tween(4000), label = "shiftY")
    return DpOffset(ax, ay)
}

private val SHIFTS = listOf(0 to 0, 2 to 1, 3 to -1, 1 to -3, -2 to -2, -3 to 1, -1 to 3, 1 to 2)

/**
 * Brillo, Hz y "mantener prendida" según el uso. Va una vez, arriba de todo.
 * Atenúa solo en el escritorio y conectado (en un juego no se toca el celular).
 */
@Composable
internal fun ScreenCare(state: AppState) {
    val activity = LocalContext.current as? Activity ?: return
    val canDim = CareState.dimMinutes > 0 && state.connected && state.mode == Mode.DESKTOP
    // Se abrió o cerró un juego: despertar.
    LaunchedEffect(state.mode) { CareState.touch() }
    LaunchedEffect(canDim, CareState.lastTouch, CareState.dimMinutes) {
        if (!canDim) {
            CareState.dimmed = false
            return@LaunchedEffect
        }
        val wait = CareState.lastTouch + CareState.dimMinutes * 60_000L - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        CareState.dimmed = true
    }
    val dimmed = CareState.dimmed
    LaunchedEffect(dimmed) {
        val w = activity.window
        w.attributes = w.attributes.apply {
            screenBrightness = if (dimmed) 0.02f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            // 60 Hz atenuada (el POCO va a 120): pide menos a la GPU y a la pantalla.
            preferredRefreshRate = if (dimmed) 60f else 0f
        }
    }
    // PC apagada o desconectada un rato: dejar que el celular se apague solo.
    LaunchedEffect(state.connected, CareState.sleepWhenPcOff) {
        val w = activity.window
        if (state.connected || !CareState.sleepWhenPcOff) {
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            return@LaunchedEffect
        }
        delay(120_000)
        w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}

/** Velo de la pantalla atenuada: el primer toque solo la despierta (no aprieta lo de abajo). */
@Composable
internal fun DimOverlay() {
    AnimatedVisibility(CareState.dimmed, enter = fadeIn(tween(1500)), exit = fadeOut(tween(250))) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.6f))
                .pointerInput(Unit) { detectTapGestures(onPress = { CareState.touch() }) },
        )
    }
}

/** Aviso arriba al llegar al máximo enchufado o al bajar del mínimo. */
@Composable
internal fun BoxScope.ChargeBanner() {
    val ctx = LocalContext.current
    val b = rememberBattery()
    val high = CareState.chargeAlerts && b != null && b.charging && b.pct >= CareState.chargeHigh
    val low = CareState.chargeAlerts && b != null && !b.charging && b.pct <= CareState.chargeLow
    var closedHigh by remember { mutableStateOf(false) }
    var closedLow by remember { mutableStateOf(false) }
    // Vuelve a avisar la próxima vez que se cruce el límite.
    LaunchedEffect(high) { if (!high) closedHigh = false }
    LaunchedEffect(low) { if (!low) closedLow = false }
    val show = (high && !closedHigh) || (low && !closedLow)
    LaunchedEffect(show) { if (show) CareState.touch() }
    AnimatedVisibility(
        show,
        Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
    ) {
        Row(
            Modifier.widthIn(max = 680.dp).clip(RoundedCornerShape(50)).background(T.wallpaper.base.copy(alpha = 0.94f))
                .padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val pct = b?.pct ?: 0
            if (high) {
                Msg("🔋 $pct %: desenchufá el cargador para cuidar la batería")
                Pill("Ajustes", primary = false) { openBatterySettings(ctx) }
                Pill("Listo") { closedHigh = true }
            } else {
                Msg("🪫 $pct %: enchufá el celular", warn = true)
                Pill("Listo") { closedLow = true }
            }
        }
    }
}

/** Ajustes de batería del sistema (en HyperOS ahí está "Protección de la batería", que corta en 80 %). */
internal fun openBatterySettings(ctx: Context) {
    val tries = listOf(
        Intent(Intent.ACTION_POWER_USAGE_SUMMARY),
        Intent("android.settings.BATTERY_SAVER_SETTINGS"),
        Intent(android.provider.Settings.ACTION_SETTINGS),
    )
    for (i in tries) {
        try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: Exception) {
        }
    }
}

/** Panel abajo con los ajustes (toque largo → Pantalla y batería). */
@Composable
internal fun CarePicker(close: () -> Unit) {
    val ctx = LocalContext.current
    val send = LocalSend.current
    val c = CareState
    // Se aplica acá en el acto y se manda al agente.
    fun save(
        shift: Boolean = c.pixelShift, dim: Int = c.dimMinutes, sleep: Boolean = c.sleepWhenPcOff,
        alerts: Boolean = c.chargeAlerts, low: Int = c.chargeLow, high: Int = c.chargeHigh,
    ) {
        c.set(shift, dim, sleep, alerts, low, high)
        send(c.setMessage())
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
                .background(if (T.light) Color(0xF2FFFFFF) else Color(0xF2101116))
                .clickable(remember { MutableInteractionSource() }, indication = null) {}
                .padding(horizontal = 20.dp, vertical = 14.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Pantalla y batería", color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Button(onClick = close) { Text("Listo") }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                // ---- pantalla ----
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Section("PANTALLA (AMOLED)")
                    Toggle("Mover el contenido de a poco", "2–3 px cada 2 min, para no marcar la pantalla", c.pixelShift) { save(shift = it) }
                    Text("Atenuar si no la tocás (nunca en juegos)", color = TextMain, fontSize = 15.sp)
                    Chips(listOf(0 to "Nunca", 2 to "2 min", 5 to "5 min", 10 to "10 min", 30 to "30 min"), c.dimMinutes) { save(dim = it) }
                    Toggle("Apagar con la PC apagada", "Si se desconecta más de 2 min, el celular se apaga solo", c.sleepWhenPcOff) { save(sleep = it) }
                }
                // ---- batería ----
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Section("BATERÍA")
                    Toggle("Avisos de carga", "Avisa al llegar al máximo enchufado y al bajar del mínimo", c.chargeAlerts) { save(alerts = it) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Mínimo", color = TextDim, fontSize = 14.sp, modifier = Modifier.width(70.dp))
                        Chips(listOf(15 to "15 %", 20 to "20 %", 30 to "30 %", 40 to "40 %"), c.chargeLow) { save(low = it) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Máximo", color = TextDim, fontSize = 14.sp, modifier = Modifier.width(70.dp))
                        Chips(listOf(60 to "60 %", 70 to "70 %", 80 to "80 %", 90 to "90 %"), c.chargeHigh) { save(high = it) }
                    }
                    Text(
                        "Una app no puede cortar la carga: eso lo hace el sistema. En HyperOS: Batería → Protección de la batería (carga hasta 80 %).",
                        color = TextDim, fontSize = 13.sp,
                    )
                    Pill("Abrir ajustes de batería", primary = false) { openBatterySettings(ctx) }
                }
            }
        }
    }
}

@Composable
private fun Section(text: String) {
    Text(text, color = TextDim, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
}

@Composable
private fun Toggle(title: String, sub: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = TextMain, fontSize = 15.sp)
            Text(sub, color = TextDim, fontSize = 12.sp)
        }
        Spacer(Modifier.width(10.dp))
        Switch(checked = value, onCheckedChange = onChange)
    }
}

@Composable
private fun Chips(options: List<Pair<Int, String>>, selected: Int, onPick: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((v, label) in options) {
            val on = v == selected
            Text(
                label, color = if (on) Color.White else TextMain, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.clip(RoundedCornerShape(50))
                    .background(if (on) Accent else TextMain.copy(alpha = 0.1f))
                    .clickable { onPick(v) }.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}
