# Deckito – agente de la PC

Programa en Rust (Windows) que junta los datos de la PC y de los juegos y se los manda al celular. Usa ~3–5 MB
de RAM: un solo hilo, y nada de trabajo mientras ningún celular mira esos datos.

Instalación y uso: ver [INSTALL.md](../INSTALL.md).

```
cargo build --release                    # → target\release\deckito.exe
cargo run --release -- --demo race       # datos falsos de carreras
cargo run --release -- --demo mc         # datos falsos de Minecraft
deckito.exe --no-wifi                    # solo USB (sin el puerto de Wi-Fi)
```

Puertos: `DECKITO_PORT` (8765, solo 127.0.0.1) y `DECKITO_LAN_PORT` (8766, Wi-Fi con TLS y token).

| Archivo | Qué hace |
|---|---|
| `main.rs` | Servidor (axum): `/ws` celulares, `/mod` mods de juegos, `/` panel web, `/api/*` |
| `pair.rs` | Vinculación por Wi-Fi: certificado propio, token, QR |
| `detect.rs` | Qué juego está abierto |
| `race/` | Telemetría de iRacing y RaceRoom (memoria compartida) |
| `cpu.rs`, `gpu.rs` | CPU y GPU sin PDH ni DXGI (para no sumar RAM) |
| `media.rs` | Lo que suena en Windows y el volumen |
| `procs.rs` | Procesos (lista y finalizar) |
| `shortcuts.rs` | Accesos directos e íconos (en un proceso aparte) |
| `claude.rs` | Uso de Claude |
| `discord.rs` | Discord por su conexión local (RPC) |
| `curl.rs` | Pedidos HTTPS con el `curl.exe` de Windows |
| `tray.rs`, `startup.rs` | Ícono junto al reloj e inicio con Windows |
| `panel.html` | Panel web: editor de pantallas, accesos, tema, Discord |
