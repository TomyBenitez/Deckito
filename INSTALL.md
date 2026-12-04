# Instalar Deckito

Son dos partes: el **programa de la PC** (Windows 10/11) y la **app del celular** (Android 5.0 o más nuevo).
El mod de Minecraft es opcional.

## 1. Bajar los archivos

Entrá a [**Releases**](https://github.com/TomyBenitez/Deckito/releases/latest) y bajá:

| Archivo | Dónde va |
|---|---|
| `deckito.exe` | En la PC |
| `deckito-<versión>.apk` | En el celular |
| `deckito-minecraft-fabric-<versión>.jar` | En Minecraft (opcional) |

## 2. PC

1. Poné `deckito.exe` en la carpeta que quieras (es un solo archivo, no se instala).
2. Hacé **doble clic**. Aparece un ícono junto al reloj y se abre el **panel** en el navegador
   (`http://127.0.0.1:8765`).
   - Clic en el ícono: abre el panel. Clic derecho: **Iniciar con Windows** o **Salir**.

> Windows puede mostrar **"Windows protegió su PC"** porque el programa no está firmado por una empresa:
> **Más información → Ejecutar de todas formas**.
>
> Después Windows pregunta por el **firewall**: permitilo en **redes privadas** (hace falta para conectar el
> celular por Wi-Fi).

Desde el panel armás las pantallas, los accesos directos y el diseño. Los cambios llegan al celular en el acto.

## 3. Celular

**Opción A: desde el celular.**
1. Pasá el `.apk` al celular (o bajalo directo desde el celular) y abrilo desde **Descargas**.
2. Android te pide permitir **"instalar apps desconocidas"** para el navegador o el administrador de archivos:
   permitilo y tocá **Instalar**. La app se llama **Deckito**.

**Opción B: con el cable, desde el panel de la PC.**
1. En el celular activá la **Depuración USB**: Ajustes → Acerca del teléfono → tocá 7 veces **Número de
   compilación** → Opciones de desarrollador → **Depuración USB** (en Xiaomi/POCO también **Instalar vía USB**).
2. Conectá el cable y aceptá **¿Permitir depuración USB?** en el celular.
3. En el panel, sección **Celular por USB**: la primera vez tocá **Preparar** (baja las herramientas de Android,
   unos 7 MB) y después **Instalar app**. Se instala, se abre y queda conectada por el cable, sin escanear nada.

## 4. Conectar el celular con la PC

El celular y la PC tienen que estar en la **misma red Wi-Fi**, con el programa de la PC abierto.

1. En el panel de la PC (`http://127.0.0.1:8765`), arriba a la derecha, está el **QR de vinculación**.
2. Escanealo con la **cámara del celular**, o en la app mantené apretado en cualquier lado → **Escanear QR**.
3. Listo. La conexión va cifrada y solo funciona con el código de ese QR. Para invalidarlo, en el panel tocá
   **Generar código nuevo** (después hay que volver a escanear).

La vinculación se hace una sola vez: después, cada vez que abrís la app, se conecta sola.

### Usar la app

- **Deslizá** a los costados para pasar de pantalla. Al abrir un juego, salta sola a su pantalla.
- **Mantené apretado** en cualquier lado para ver la conexión o cambiar el **diseño y los colores**.
- El clima pide la ubicación aproximada la primera vez que lo tocás.

### Actualizaciones

- **PC:** el programa busca versiones nuevas solo (cada 6 horas) y se actualiza y reinicia en un par de segundos.
  También podés buscar a mano en el panel, sección **Versión**.
- **Celular:** cuando hay una versión nueva aparece un aviso arriba: tocá **Actualizar** y después **Instalar**.
  La primera vez Android pide permitir que Deckito instale apps: activalo y volvé.

---

## Extras (opcionales)

### Uso de Claude

La pantalla **Claude** muestra tu uso (5 horas y semanal) si tenés **Claude Code** con sesión iniciada en la
PC. No hay que configurar nada.

Si además querés que se actualice al instante en cada respuesta, en `%USERPROFILE%\.claude\settings.json` agregá
(con la ruta donde guardaste `deckito.exe`):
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
a compartir se elige en el **selector de Discord en la PC**. Desde el celular se comparten directo solo los
**juegos que Discord reconoce**; con cualquier otra ventana, o con la pantalla completa, Discord abre su selector
en la PC y ahí se elige (Discord no deja hacerlo desde otra app).

### Temperatura de CPU y GPU

Windows no da la temperatura del procesador por sí solo. Para verla en el celular, dejá abierto uno de estos
(gratis):

- **LibreHardwareMonitor**: abrilo como administrador y listo.
- **HWiNFO**: en *Settings* activá **Shared Memory Support** y dejalo abierto en modo *Sensors-only*.

Sin ninguno de los dos, los widgets de CPU y GPU muestran solo el uso.

### Sin internet en el celular

Si el celular no tiene internet (datos apagados o Wi-Fi sin salida), la app usa el de la PC para las noticias,
el clima y las actualizaciones, mientras esté conectada (por cable o por Wi-Fi).

### Mod de Minecraft

Para Minecraft Java con **Fabric Loader** (no necesita Fabric API).

Copiá el `.jar` a la carpeta `mods` de tu instancia (`%APPDATA%\.minecraft\mods`, o la de tu launcher; en
CurseForge: clic derecho en la instancia → *Abrir carpeta* → `mods`).

Con el programa de la PC abierto, al entrar a un mundo el celular muestra el HUD y tu jugador en vivo.

### iRacing y RaceRoom

No hace falta instalar nada: abrí el simulador y el celular cambia solo a la pantalla de carreras.

---

## Problemas comunes

| Problema | Qué probar |
|---|---|
| La app dice "Conectando con la PC…" | Fijate que el programa de la PC esté abierto (ícono junto al reloj), que estén en la misma red y que el firewall lo permita en redes privadas |
| "La PC generó un código nuevo" | Escaneá el QR del panel otra vez |
| No aparece el ícono junto al reloj | Puede estar escondido en la flechita **^** de la barra de tareas |
| Discord: "Falta configurar" | Cargá el Client ID y el Secret en el panel (ver arriba) |
| Discord: "Discord está cerrado" | Abrí la app de escritorio de Discord (no la del navegador) |
| Claude: "Todavía no hay datos" | Iniciá sesión en Claude Code en la PC |
