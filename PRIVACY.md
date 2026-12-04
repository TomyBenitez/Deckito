# Privacidad

Deckito corre entero en tus dispositivos: la PC y tu celular. **No tiene servidores propios, no tiene cuentas,
no manda estadísticas de uso ni telemetría**, y no comparte nada con terceros. Lo que sigue detalla qué datos
toca, dónde quedan y con quién se conecta.

## Qué se conecta con qué

### Entre la PC y el celular

- **Por USB**: el agente escucha solo en `127.0.0.1:8765` (esta PC). El celular llega por el túnel de
  `adb reverse`. El panel web y las APIs (`/api/*`) solo responden ahí, y rechazan pedidos de otras páginas
  web (se controlan el `Host` y el `Origin`).
- **Por Wi-Fi**: el agente escucha en el puerto `8766` de tu red local, **solo** para la app vinculada:
  - La conexión va cifrada con TLS, con un certificado propio de tu PC. La app guarda su huella y rechaza
    cualquier otro (nadie en la red puede hacerse pasar por tu PC).
  - Hace falta un token secreto de 256 bits, que va en el QR del panel. Sin token, el agente rechaza la conexión.
  - "Generar código nuevo" en el panel invalida el token anterior.
  - Por ese puerto solo existe la conexión del celular: el panel, la configuración y el mod no se exponen a la red.

### Con internet

| Quién | Con qué servicio | Para qué | Cuándo |
|---|---|---|---|
| Celular | `api.open-meteo.com` | Clima | Cada 15 min mientras se ve el widget de clima. Manda la ubicación **aproximada** (latitud y longitud con 2 decimales, ~1 km) |
| Celular | Geocoder de Android (Google) | Nombre de la ciudad del clima | Junto con el clima |
| Celular | `www.google.com/s2/favicons` | Ícono de los accesos directos a páginas web | Al mostrar esos accesos (Google ve qué dominio) |
| Celular | `cdn.cloudflare.steamstatic.com` | Imagen de los accesos a juegos de Steam | Al mostrar esos accesos |
| Celular | `cdn.discordapp.com` | Avatares y los íconos de servidores de Discord | Al mostrar la pantalla de Discord |
| PC | `api.anthropic.com` | Tu uso de Claude (5 horas y semanal) | Cada 3 min, solo mientras el celular muestra la pantalla de Claude |
| PC | `discord.com` | Iniciar sesión en Discord y renovarla | Al autorizar Deckito y cuando el permiso vence |

Los pedidos de la PC a internet los hace el `curl.exe` de Windows. Los tokens y secretos van por la entrada
estándar del programa, no por su línea de comandos (que otros programas de la PC podrían leer).

Si no usás un widget, Deckito no se conecta al servicio de ese widget.

## Qué datos lee la PC

- **Rendimiento**: uso de CPU, GPU, RAM y red. Solo mientras el celular muestra un widget que lo use.
- **Procesos**: nombre, CPU, memoria y el ícono del programa, para la pantalla Procesos. Solo mientras se ve.
  Los procesos del sistema no se pueden finalizar desde el celular.
- **Lo que suena**: título, artista, carátula y app, del control de medios de Windows, y el volumen general.
- **Juegos**: qué juego está abierto (por el nombre del proceso). La telemetría de iRacing y RaceRoom se lee
  de la memoria compartida que publican los simuladores.
  En Minecraft, el mod manda los datos de tu partida: vida, hambre, ítems, coordenadas, la skin y la imagen
  de tu jugador.
- **Claude**: lee el token de sesión de Claude Code (`~/.claude/.credentials.json`) solo para pedir tu uso a
  Anthropic. No lo guarda, no lo renueva y no lo manda a ningún otro lado (tampoco al celular).
- **Discord**: habla con la app de Discord de tu PC por su conexión local:
  - Ve tu llamada (quién está y quién habla), tus servidores y sus canales.
  - Lee los mensajes de los canales que abrís en el celular, y la lista de programas con ventana (solo
    nombres, sin títulos de ventana) cuando abrís la pestaña "Pantalla".
  - Los mensajes **solo quedan en memoria**: no se guardan en archivos y se borran al cortar la conexión con
    Discord.
  - Deckito no puede escribir mensajes.

## Qué se guarda y dónde

**En la PC**, en `%APPDATA%\Deckito`:

| Archivo | Contenido |
|---|---|
| `layouts.json`, `theme.json`, `shortcuts.json` | Tus pantallas, diseño y accesos directos |
| `icons\` | Íconos de los accesos (caché) |
| `token.txt`, `cert.der`, `key.der` | Token y certificado de la vinculación por Wi-Fi |
| `claude.json` | El último uso de Claude que se vio (porcentajes y horario de reinicio) |
| `discord.json` | El Client ID y el Client Secret de **tu** aplicación de Discord |
| `discord-token.json` | El permiso que le diste en Discord (se puede revocar: ver abajo) |

Nada de esto se sube a ningún lado. El Client Secret de Discord nunca se manda al celular, y el panel no lo
muestra.

**En el celular**, en el almacenamiento privado de la app:
- La vinculación con la PC: direcciones IP, puerto, token y huella del certificado.
- El último tema elegido.

Desinstalar la app lo borra.

## Permisos de la app

| Permiso | Para qué |
|---|---|
| Internet | Conectarse a la PC y a los servicios de la tabla de arriba |
| Cámara | Escanear el QR de vinculación (solo cuando tocás "Escanear QR") |
| Ubicación aproximada | El clima (se pide la primera vez que tocás el widget de clima; podés negarlo) |

## Cómo borrar todo

- **PC**: cerrá Deckito (clic derecho en el ícono → Salir) y borrá `deckito.exe` y la carpeta `%APPDATA%\Deckito`.
  Si activaste "Iniciar con Windows", desactivalo antes desde el mismo menú.
- **Celular**: desinstalá la app.
- **Discord**: en Discord → Configuración de usuario → **Aplicaciones autorizadas**, quitá tu aplicación.
- **Mod de Minecraft**: borrá el `.jar` de la carpeta `mods`.
