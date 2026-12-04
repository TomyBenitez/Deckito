# Deckito – app Android

App nativa en Kotlin + Jetpack Compose (Android 5.0+), en horizontal y a pantalla completa. Se conecta al agente
de la PC por USB (`ws://127.0.0.1:8765` con `adb reverse`) o por Wi-Fi (`wss://`, certificado fijado y token del QR).

Instalación: ver [INSTALL.md](../INSTALL.md). Abrí esta carpeta en Android Studio y tocá **Run ▶**.

| Archivo | Qué hace |
|---|---|
| `MainActivity.kt` | Pantalla completa, escáner de QR, enlace `deckito://pair` |
| `AgentClient.kt` | WebSocket con el agente (USB y después Wi-Fi), reconexión, texturas e imágenes |
| `Pairing.kt` | Vinculación por QR |
| `Model.kt` | Modelos y lectura de los mensajes JSON |
| `Weather.kt` | Clima (Open-Meteo, ubicación aproximada) |
| `ui/Screens.kt` | Pantallas deslizables y grilla de widgets |
| `ui/*Widgets.kt` | Widgets: PC, inicio, accesos/procesos/Claude, Discord, carreras, Minecraft |
| `ui/Theme.kt`, `ui/ThemePicker.kt` | Temas |
| `ui/Skin3D.kt`, `ui/LiveSkin.kt` | Jugador de Minecraft en 3D y en vivo |
