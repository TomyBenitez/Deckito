# Instalar Deckito

Son dos partes: el **agente** en la PC (Windows 10/11) y la **app** en el celular (Android 5.0 o más nuevo).
El mod de Minecraft es opcional.

## La forma fácil: bajarlo listo

En [**Releases**](https://github.com/TomyBenitez/Deckito/releases/latest) están los tres archivos ya compilados:

| Archivo | Dónde va |
|---|---|
| `deckito.exe` | En la PC. Doble clic y listo (seguí con [Usarlo](#usarlo)) |
| `deckito-<versión>.apk` | En el celular. Abrilo desde Descargas; Android te pide permitir "instalar apps desconocidas" para el navegador o el administrador de archivos |
| `deckito-minecraft-fabric-<versión>.jar` | En la carpeta `mods` de Minecraft (opcional, ver [Mod de Minecraft](#mod-de-minecraft)) |

> Windows puede mostrar **"Windows protegió su PC"** porque el `.exe` no está firmado por una empresa:
> **Más información → Ejecutar de todas formas**.

Después seguí con [Conectarla con la PC](#conectarla-con-la-pc). Si preferís compilar todo vos, seguí leyendo.

---

## 1. PC: el agente

### Compilarlo

1. Instalá Rust desde https://rustup.rs. Si te lo pide, instalá también las **Build Tools de Visual Studio**
   (carga de trabajo "Desarrollo para el escritorio con C++"): hacen falta para compilar en Windows.
2. Bajá este repositorio (botón **Code → Download ZIP**, o `git clone https://github.com/TomyBenitez/Deckito.git`).
3. En una terminal, dentro de la carpeta `agent`:
   ```
   cargo build --release
   ```
4. El programa queda en `agent\target\release\deckito.exe`. Podés copiarlo a donde quieras (es un solo archivo).

### Usarlo

- Hacé **doble clic en `deckito.exe`**. Aparece un ícono junto al reloj y se abre el **panel** en el navegador
  (`http://127.0.0.1:8765`).
  - Clic en el ícono: abre el panel. Clic derecho: **Iniciar con Windows** o **Salir**.
- La primera vez Windows pregunta por el **firewall**: permitilo en redes privadas si vas a usar el celular por Wi-Fi.
- Desde el panel armás las pantallas, los accesos directos y el diseño. Los cambios llegan al celular en el acto.

> Antes de recompilar, cerrá el agente (clic derecho en el ícono → Salir): si está abierto, Windows no deja
> reemplazar el `.exe`.

---

## 2. Celular: la app

### Compilarla e instalarla

1. Instalá [Android Studio](https://developer.android.com/studio).
2. En el celular, activá las **opciones de desarrollador**: Ajustes → Acerca del teléfono → tocá 7 veces
   **Número de compilación**. Después, en Opciones de desarrollador, activá **Depuración USB**.
3. Conectá el celular por USB y aceptá el aviso **¿Permitir depuración USB?**.
4. En Android Studio, abrí la carpeta `android` del repositorio y esperá a que termine el *Gradle sync*.
   Si te sugiere actualizar Gradle o el plugin de Android, **no hace falta**.
5. Elegí tu celular arriba y tocá **Run ▶**. La app se instala como **Deckito**.

### Conectarla con la PC

Hay dos formas. Las dos pueden usarse a la vez; la app prueba primero USB y después Wi-Fi.

**Por USB** (la más simple). Con el agente corriendo y el celular conectado:
```
adb reverse tcp:8765 tcp:8765
```
`adb` viene con Android Studio (`%LOCALAPPDATA%\Android\Sdk\platform-tools`). Hay que repetirlo cada vez que
reconectás el cable. La primera vez que se conecta por USB, la app queda **vinculada para Wi-Fi sola**.

**Por Wi-Fi** (sin cable). El celular y la PC tienen que estar en la misma red:
1. Abrí el panel de la PC (`http://127.0.0.1:8765`): arriba a la derecha está el **QR de vinculación**.
2. En la app, mantené apretado en cualquier lado → **Escanear QR** (o escanealo con la cámara del celular).
3. Listo: la conexión va cifrada (TLS) y solo funciona con el código de ese QR. Si querés invalidarlo,
   en el panel tocá **Generar código nuevo**.

> **El cable no conecta?** Algunos celulares fallan en los puertos USB 3 (azules). Probá otro puerto, o usá
> la depuración inalámbrica: Opciones de desarrollador → **Depuración inalámbrica** → `adb connect <ip>:<puerto>`
> (el puerto de conexión, no el de vinculación) y después el mismo `adb reverse`.

### Usar la app

- **Deslizá** a los costados para pasar de pantalla. Al abrir un juego, salta sola a su pantalla.
- **Mantené apretado** en cualquier lado para ver la conexión o cambiar el **diseño y los colores**.
- El clima pide la ubicación aproximada la primera vez que lo tocás.

---

## 3. Extras (opcionales)

### Uso de Claude

La pantalla **Claude** muestra tu uso (5 horas y semanal) si tenés **Claude Code** con sesión iniciada en la
PC. No hay que configurar nada: el agente usa esa sesión mientras mirás esa pantalla.

Si además querés que se actualice al instante en cada respuesta, en `%USERPROFILE%\.claude\settings.json` agregá:
```json
"statusLine": { "type": "command", "command": "\"C:\\ruta\\a\\deckito.exe\" --statusline" }
```

### Discord

Necesitás la **app de escritorio de Discord** abierta en la PC y una **aplicación de Discord propia** (es gratis,
unos 5 minutos; Discord no permite usar una compartida):

1. Entrá a https://discord.com/developers/applications → **New Application**. El nombre que le pongas
   (por ejemplo, `Deckito`) es el que muestra Discord al pedir permiso.
2. En **OAuth2** → **Redirects** → **Add Redirect**: `http://127.0.0.1` (exacto, sin barra al final) → **Save Changes**.
3. En la misma página copiá el **Client ID**. Tocá **Reset Secret** y copiá el **Client Secret**.
4. En el panel de Deckito, sección **Discord**, pegá los dos y tocá **Guardar**.
5. Abrí la pantalla Discord en el celular: en la PC, Discord pide permiso → **Autorizar**. Es una sola vez.

Si Discord rechaza el permiso, en el Developer Portal agregá tu cuenta en **App Testers**.

Limitaciones de Discord: el chat es **solo lectura** (Discord no deja escribir desde otras apps) y la pantalla
a compartir se elige en el **selector de Discord en la PC** (desde el celular se puede compartir directo solo
lo que Discord reconoce, como juegos).

### Mod de Minecraft

Para Minecraft Java con **Fabric Loader** (no necesita Fabric API).

1. Instalá un **JDK 25** (por ejemplo, [Eclipse Temurin](https://adoptium.net)).
2. En la carpeta `mods/minecraft-fabric`:
   ```
   gradlew.bat build
   ```
3. Copiá `build\libs\deckito-0.1.0.jar` a la carpeta `mods` de tu instancia
   (`%APPDATA%\.minecraft\mods`, o la de tu launcher, por ejemplo CurseForge: *Abrir carpeta → mods*).

Con el agente corriendo, al entrar a un mundo el celular muestra el HUD y tu jugador en vivo.

### iRacing y RaceRoom

No hace falta instalar nada: el agente lee la telemetría que publican los simuladores. Abrí el simulador y
el celular cambia a la pantalla de carreras.

### Probar sin jugar

```
cd agent
cargo run --release -- --demo race    # datos falsos de carreras
cargo run --release -- --demo mc      # datos falsos de Minecraft
```

---

## Problemas comunes

| Problema | Qué probar |
|---|---|
| La app dice "Conectando con la PC…" | Fijate que el agente esté corriendo (ícono junto al reloj). Por USB: repetí `adb reverse tcp:8765 tcp:8765`. Por Wi-Fi: misma red y firewall permitido |
| "La PC generó un código nuevo" | Escaneá el QR del panel otra vez |
| Discord: "Falta configurar" | Cargá el Client ID y el Secret en el panel (ver arriba) |
| Discord: "Discord está cerrado" | Abrí la app de escritorio de Discord (no la del navegador) |
| Claude: "Todavía no hay datos" | Iniciá sesión en Claude Code en la PC |
| No se puede compilar el agente | Cerrá `deckito.exe` (clic derecho en el ícono → Salir) y volvé a compilar |
