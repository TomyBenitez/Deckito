package com.tomas.phonebox.ui

import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import java.util.Locale

private const val DEFAULT_YAW = 0f
private const val DEFAULT_PITCH = 10f
/** Sin cuadros nuevos durante este tiempo, se vuelve a la skin 3D de la app. */
private const val STALE_MS = 1500L
/** Grados de giro por píxel arrastrado. */
private const val YAW_PER_PX = 0.6f
/** Pedidos de giro al mod como mucho cada 16 ms (60 Hz, lo que dibuja el mod). */
private const val SEND_MS = 16L
/** Frenado de la inercia (por segundo): más alto = frena antes. */
private const val FLING_FRICTION = 4f

private fun wrapYaw(y: Float) = (y % 360f + 360f) % 360f

/**
 * El jugador como lo dibuja el juego (armadura, ítems, elytra, animaciones, emotes), 20 cuadros
 * por segundo. Mientras este widget está en pantalla le pide la vista al mod cada segundo
 * ({"t":"mc_view"}); si nadie la pide, el mod deja de dibujarla. Se gira arrastrando (el giro lo
 * aplica el juego) y doble toque vuelve al frente. Si no llegan cuadros (otro juego, mod viejo o
 * menú), queda la skin 3D armada en la app.
 */
@Composable
internal fun LiveSkin(slim: Boolean) {
    val send by rememberUpdatedState(LocalSend.current)
    val frame by LocalLiveView.current.collectAsState()
    var yaw by remember { mutableFloatStateOf(DEFAULT_YAW) }
    var pitch by remember { mutableFloatStateOf(DEFAULT_PITCH) }
    var stale by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    var fling by remember { mutableStateOf<Job?>(null) }

    fun request() = send(String.format(Locale.ROOT, "{\"t\":\"mc_view\",\"yaw\":%.1f,\"pitch\":%.1f}", yaw, pitch))

    // Pedido periódico: el mod dibuja solo si alguien está mirando.
    LaunchedEffect(Unit) {
        while (true) {
            request()
            delay(1000)
        }
    }
    // ¿Siguen llegando cuadros?
    LaunchedEffect(frame) {
        val f = frame
        stale = f == null || SystemClock.elapsedRealtime() - f.at > STALE_MS
        if (!stale) {
            delay(STALE_MS)
            stale = true
        }
    }

    val current = frame
    if (current == null || stale) {
        // Respaldo: la skin armada en la app con la textura que manda el mod.
        val img = LocalTextures.current["skin"]
        if (img == null) AutoText("Skin", Modifier.fillMaxSize(0.5f), TextDim, FontWeight.Normal, mono = false)
        else Skin3D(img, slim)
        return
    }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                val tracker = VelocityTracker()
                var lastSent = 0L
                // Como mucho un pedido por cuadro del celular (~60 Hz): el mod dibuja a 60 cuadros/s.
                fun throttled() {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastSent >= SEND_MS) {
                        lastSent = now
                        request()
                    }
                }
                detectDragGestures(
                    onDragStart = {
                        fling?.cancel()
                        tracker.resetTracking()
                    },
                    onDragEnd = {
                        // Inercia: al soltar sigue girando y frena solo.
                        var v = -tracker.calculateVelocity().x * YAW_PER_PX
                        fling = scope.launch {
                            var last = withFrameNanos { it }
                            while (abs(v) > 15f) {
                                val now = withFrameNanos { it }
                                val dt = (now - last) / 1e9f
                                last = now
                                yaw = wrapYaw(yaw + v * dt)
                                v *= exp(-FLING_FRICTION * dt)
                                throttled()
                            }
                            request()
                        }
                    },
                    onDragCancel = { request() },
                ) { change, drag ->
                    tracker.addPosition(change.uptimeMillis, change.position)
                    yaw = wrapYaw(yaw - drag.x * YAW_PER_PX)
                    pitch = (pitch + drag.y * 0.4f).coerceIn(-30f, 60f)
                    throttled()
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = { fling?.cancel() },
                    onDoubleTap = {
                        yaw = DEFAULT_YAW
                        pitch = DEFAULT_PITCH
                        request()
                    },
                )
            },
    ) {
        Image(
            current.image,
            contentDescription = "Jugador",
            // El JPEG no tiene transparencia: recuadro redondeado para que el fondo quede prolijo.
            modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)),
            contentScale = ContentScale.Fit,
            filterQuality = FilterQuality.Medium,
        )
    }
}
