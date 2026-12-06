package com.tomas.phonebox

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.tomas.phonebox.ui.Actions
import com.tomas.phonebox.ui.DeckitoApp
import com.tomas.phonebox.ui.ThemeState

class MainActivity : ComponentActivity() {

    private lateinit var agent: AgentClient

    /** Escáner del QR del panel del agente. */
    private val scan = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let(::pairWith)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeState.load(this)
        com.tomas.phonebox.ui.CareState.load(this)
        PcNet.init(this)
        agent =AgentClient(Pairing.load(this))
        // Conectado por USB: el agente pasa los datos del QR y queda vinculado para Wi-Fi solo.
        agent.onPaired = { Pairing.save(this, it) }

        // Panel siempre prendido y a pantalla completa.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        val actions = Actions(
            scan = ::startScan,
            forget = {
                Pairing.save(this, null)
                agent.setPairing(null)
            },
            send = agent::send,
        )
        setContent {
            val state by agent.state.collectAsState()
            val textures by agent.textures.collectAsState()
            DeckitoApp(state, textures, actions, agent.liveView)
        }
        handleLink(intent)
    }

    // QR escaneado con la cámara del sistema (deckito://pair?...).
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLink(intent)
    }

    private fun handleLink(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) intent.dataString?.let(::pairWith)
    }

    private fun startScan() {
        scan.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Escaneá el QR del panel de Deckito (http://127.0.0.1:8765 en la PC)")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
        )
    }

    private fun pairWith(text: String) {
        val p = Pairing.parse(text)
        if (p == null) {
            Toast.makeText(this, "Ese QR no es de Deckito", Toast.LENGTH_LONG).show()
            return
        }
        Pairing.save(this, p)
        agent.setPairing(p)
        Toast.makeText(this, "Vinculado con la PC (${p.hosts.first()})", Toast.LENGTH_SHORT).show()
    }

    override fun onStart() {
        super.onStart()
        agent.start()
    }

    override fun onStop() {
        agent.stop()
        super.onStop()
    }
}
