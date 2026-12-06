package com.tomas.phonebox.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tomas.phonebox.AppUpdater
import kotlinx.coroutines.delay

/**
 * Aviso arriba cuando hay una versión nueva de la app en GitHub: Actualizar (baja e instala) o
 * Más tarde (no vuelve a avisar hasta la próxima versión). Busca al abrir y cada 6 h.
 */
@Composable
internal fun BoxScope.UpdateBanner() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        while (true) {
            AppUpdater.checkIfDue(ctx)
            delay(3600_000)
        }
    }
    val st by AppUpdater.state.collectAsState()
    val dismissed by AppUpdater.dismissed.collectAsState()
    val show = when (val s = st) {
        is AppUpdater.State.Available -> s.version != dismissed
        is AppUpdater.State.Downloading, is AppUpdater.State.Ready -> true
        is AppUpdater.State.Error -> s.retry != null
        else -> false
    }
    AnimatedVisibility(
        show,
        Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
    ) {
        Row(
            Modifier.widthIn(max = 640.dp).clip(RoundedCornerShape(50)).background(T.wallpaper.base.copy(alpha = 0.94f))
                .padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when (val s = st) {
                is AppUpdater.State.Available -> {
                    Msg("Hay una versión nueva de Deckito: ${s.version}")
                    Pill("Más tarde", primary = false) { AppUpdater.dismiss(ctx, s.version) }
                    Pill("Actualizar") { AppUpdater.download(ctx, s) }
                }
                is AppUpdater.State.Downloading -> {
                    Msg("Bajando Deckito ${s.version}… ${(s.progress * 100).toInt()}%")
                    Spacer(Modifier.width(12.dp))
                }
                is AppUpdater.State.Ready -> {
                    Msg(if (s.needsPermission) "Permití instalar apps para Deckito y tocá Instalar" else "Deckito ${s.version} listo para instalar")
                    Pill("Instalar") { AppUpdater.install(ctx, s.version, s.file) }
                }
                is AppUpdater.State.Error -> {
                    Msg(s.msg, warn = true)
                    s.retry?.let { a ->
                        Pill("Cerrar", primary = false) { AppUpdater.dismiss(ctx, a.version) }
                        Pill("Reintentar") { AppUpdater.download(ctx, a) }
                    }
                }
                else -> {}
            }
        }
    }
}

@Composable
internal fun Msg(text: String, warn: Boolean = false) {
    Text(
        text, color = if (warn) Warn else TextMain, fontSize = 14.sp, fontWeight = FontWeight.Medium,
        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 420.dp).padding(end = 6.dp),
    )
}

@Composable
internal fun Pill(text: String, primary: Boolean = true, onClick: () -> Unit) {
    Text(
        text, color = if (primary) androidx.compose.ui.graphics.Color.White else TextMain, fontSize = 14.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(RoundedCornerShape(50))
            .background(if (primary) Accent else TextMain.copy(alpha = 0.1f))
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp),
    )
}
