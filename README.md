# Deckito

Usá tu celular como panel táctil para la PC: estadísticas, música, accesos directos, procesos, Discord y
pantallas para juegos (Minecraft, iRacing, RaceRoom). Agente en Rust de ~4 MB y app nativa para Android.

Inspirado en [PhoneBox](https://github.com/ersinkoc/phonebox), con tres objetivos:

1. **Mucha menos RAM.** El agente de la PC usa ~3–5 MB (el original, en .NET, ~200 MB).
2. **Mejor UI.** App nativa en Jetpack Compose, no una página web.
3. **Pantallas de juegos.** El agente detecta el juego y el celular cambia solo de pantalla.

## Qué hace

| Pantalla | Qué muestra |
|---|---|
| **Inicio** | Hora, clima, lo que suena en la PC (Spotify, YouTube…) con controles y volumen, CPU/GPU/RAM/red |
| **Accesos** | Botones para abrir apps, páginas, juegos de Steam o acciones (silenciar, apagar pantalla, bloquear) |
| **Procesos** | Lista estilo administrador de tareas: CPU, memoria, finalizar procesos |
| **Claude** | Uso de Claude (límite de 5 horas y semanal) de tu sesión de Claude Code |
| **Discord** | Tu llamada (quién está y quién habla), silenciarte, ensordecerte, entrar a canales, leer chats y compartir pantalla |
| **Minecraft** | HUD real del juego: vida, hambre, armadura, ítems, efectos, coordenadas, luz, y tu jugador en 3D en vivo (con el mod) |
| **Carreras** | iRacing y RaceRoom: luces de cambio, marcha, velocidad, RPM, temperaturas, combustible, delta y tiempos |

Las pantallas se pasan deslizando y se arman desde el **panel web** de la PC (`http://127.0.0.1:8765`):
grilla con widgets que se arrastran, orden y nombres de las pantallas, accesos directos y temas
(Grafito, Liquid glass, Atardecer, AMOLED, Neón, Carbono, Nórdico, en oscuro o claro).

El celular se conecta por **USB** (`adb reverse`) o por **Wi-Fi** (vinculado con un QR, con TLS y token).

## Instalación

Ver **[INSTALL.md](INSTALL.md)**: agente en la PC, app en Android y mod de Minecraft.

## Privacidad

Deckito no tiene servidores propios ni telemetría. Ver **[PRIVACY.md](PRIVACY.md)**.

## Estructura

```
agent/                    agente de la PC (Rust, Windows)
android/                  app (Kotlin + Jetpack Compose, Android 5.0+)
mods/minecraft-fabric/    mod de cliente para Minecraft Java (Fabric)
```

Protocolo: mensajes JSON por WebSocket con un campo `t` (`pc`, `media`, `procs`, `mc`, `race`, `discord`…).
