//! Deckito: agente de la PC (antes se llamaba PhoneBox).
//!
//! - 127.0.0.1:8765 (solo esta PC):
//!   - `/ws`   celulares por USB (`adb reverse`).
//!   - `/mod`  mods de juegos (WebSocket): reenvía al celular los tipos de `MOD_MSG_TYPES`.
//!   - `/`     panel web: estado en vivo, QR para vincular y editor de la grilla.
//!   - `/api/layouts` (GET/PUT), `/api/layouts/default` (GET), `/api/pair` (GET), `/api/pair/qr.svg`,
//!     `/api/pair/reset` (POST), `/api/theme` (GET/PUT: tema de la app, se manda en el acto),
//!     `/api/care` (GET/PUT: cuidado de pantalla y batería del celular).
//!   - `/fetch?url=` internet de la PC para el celular (ver fetch.rs).
//! - 0.0.0.0:8766 (Wi-Fi): solo `/ws` y `/fetch`, con TLS (certificado propio) y token. Ver `pair.rs`.
//! - Cada 2 s revisa los procesos y avisa al celular si cambia el modo (escritorio, iRacing, R3E, Minecraft).
//! - Cada 1 s manda CPU/GPU/RAM/red (solo en escritorio y con celulares conectados).
//!
//! Doble clic en el .exe: queda en la bandeja del sistema (junto al reloj) y abre el panel.
//! Uso: `deckito [--autostart | --demo race|mc | --no-wifi]`
//!   --autostart   lo usa "Iniciar con Windows": arranca callado (sin abrir el panel).
//! Variables de entorno opcionales: DECKITO_PORT (8765), DECKITO_LAN_PORT (8766).

// Sin ventana de consola al hacer doble clic (desde una terminal se engancha a ella: ver tray.rs).
#![cfg_attr(windows, windows_subsystem = "windows")]

mod claude;
mod claude_live;
mod steam;
mod cpu;
mod curl;
mod demo;
mod detect;
mod discord;
mod gpu;
mod media;
mod pair;
mod procs;
mod protocol;
mod race;
mod shortcuts;
mod startup;
mod adb;
mod news;
mod theme;
mod care;
mod update;
mod tray;
mod temps;
mod battery;
mod hidbat;
mod fetch;

use std::{
    collections::HashMap,
    net::SocketAddr,
    path::PathBuf,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use axum::{
    body::Bytes,
    extract::{
        ws::{Message, WebSocket, WebSocketUpgrade},
        Query, RawQuery, State,
    },
    http::{header, HeaderMap, StatusCode},
    response::{Html, IntoResponse, Response},
    routing::{get, post},
    serve::ListenerExt,
    Router,
};
use sysinfo::{MemoryRefreshKind, Networks, System};
use tokio::sync::{broadcast, watch};

use detect::{Detector, Mode};
use protocol::Msg;

const DEFAULT_PORT: u16 = 8765;
const DETECT_EVERY: Duration = Duration::from_secs(2);
const PC_STATS_EVERY: Duration = Duration::from_secs(1);
/// Lectura de la telemetría de carreras (iRacing publica a 60 Hz; RaceRoom más rápido).
const RACE_EVERY: Duration = Duration::from_millis(16);
/// Tipos de mensaje (`t`) que un mod puede mandar por `/mod` y se reenvían al celular.
const MOD_MSG_TYPES: &[&str] = &["mc", "mc_tex"];
/// Tipos de mod que son texturas: se guardan para mandárselas a los celulares que conecten después.
const TEXTURE_MSG_TYPES: &[&str] = &["mc_tex"];
/// Tope de un mensaje de mod (las texturas van en base64; una skin ocupa ~5 KB).
const MOD_MSG_MAX: usize = 512 * 1024;
/// Tope total de la caché de texturas.
const TEX_CACHE_MAX: usize = 16 * 1024 * 1024;
const LAYOUTS_MAX: usize = 64 * 1024;
const DEFAULT_LAYOUTS: &str = include_str!("default_layouts.json");
/// Pedidos del celular que se reenvían a los mods ({"t":"mc_view"}: girar/mantener la vista del jugador).
const PHONE_TO_MOD_TYPES: &[&str] = &["mc_view"];
/// Primer byte de los mensajes binarios del mod: 1 = cuadro del jugador en vivo (JPEG).
const BIN_PLAYER_VIEW: u8 = 1;

#[derive(Clone)]
struct AppState {
    /// Mensajes en vivo para todos los clientes conectados.
    tx: broadcast::Sender<String>,
    /// Modo actual: se lo mandamos a cada cliente nuevo apenas conecta.
    mode: watch::Receiver<Mode>,
    shared: Arc<Mutex<Shared>>,
    port: u16,
    /// Vinculación por Wi-Fi (None si no se pudo crear el certificado o se usó `--no-wifi`).
    pairing: Option<Arc<Mutex<pair::Pairing>>>,
    /// Avisa a los celulares por USB que cambió el código de vinculación.
    pair_changed: Arc<watch::Sender<()>>,
    /// Último cuadro del jugador en vivo (binario, tal cual lo mandó el mod). Solo el último: si un
    /// celular se atrasa, se saltea cuadros en vez de acumularlos.
    frame: Arc<watch::Sender<Option<Bytes>>>,
    /// Pedidos del celular para los mods.
    to_mod: broadcast::Sender<String>,
    /// Controles de música/video y volumen de la PC (hilo de `media.rs`).
    media: std::sync::mpsc::Sender<media::Cmd>,
    /// Pedidos para Discord (`discord.rs`).
    discord: discord::Sender,
}

/// Lo que un celular recién conectado necesita además del modo.
struct Shared {
    /// Layouts actuales (JSON).
    layouts: String,
    /// Tema de la app (ver theme.rs).
    theme: serde_json::Value,
    /// Cuidado de pantalla/batería (ver care.rs); None = nunca se guardó.
    care: Option<serde_json::Value>,
    /// Texturas que mandaron los mods, por id (mensaje completo).
    textures: HashMap<String, String>,
    textures_bytes: usize,
    /// Último mensaje de cada tipo que mandó un mod (para no esperar al próximo).
    last_mod: HashMap<String, String>,
    /// Qué datos está mirando algún celular ("pc", "media", "procs") y hasta cuándo: los celulares
    /// lo repiten cada pocos segundos mientras la pantalla está a la vista ({"t":"watch"}).
    watch: HashMap<String, Instant>,
    /// Accesos directos (los define el panel).
    shortcuts: Vec<shortcuts::Shortcut>,
    /// Fuentes de noticias (las define el panel; las baja el celular).
    news: Vec<news::Feed>,
    /// Íconos de los accesos de apps ya calculados, por id (mensaje {"t":"sc_icon"} completo).
    sc_icons: HashMap<String, String>,
    /// Íconos de los procesos por nombre ({"t":"proc_icon"}); `None` = no tiene (no se reintenta).
    proc_icons: HashMap<String, Option<String>>,
}

/// Cuánto dura un {"t":"watch"} si el celular no lo repite (la app lo manda cada 2 s).
const WATCH_TTL: Duration = Duration::from_secs(5);
/// Lo que un celular puede pedir que se calcule.
/// `claude_perm`: hay un celular para aprobar permisos de Claude Code (la app lo pide siempre).
const WATCHABLE: &[&str] = &["pc", "media", "procs", "claude", "discord", "batteries", "claude_perm", "steam", "steam_deals", "steam_friends", "steam_ach"];

/// ¿Algún celular está mirando estos datos?
fn watching(shared: &Mutex<Shared>, what: &str) -> bool {
    shared.lock().unwrap().watch.get(what).is_some_and(|until| Instant::now() < *until)
}

// Un solo hilo: el agente hace poco trabajo y así ocupa menos RAM.
#[tokio::main(flavor = "current_thread")]
async fn main() {
    let port = env_port("DECKITO_PORT", DEFAULT_PORT);
    let lan_port = env_port("DECKITO_LAN_PORT", pair::DEFAULT_LAN_PORT);
    let args: Vec<String> = std::env::args().collect();
    // Línea de estado de Claude Code: pasa el uso al agente que está andando y termina.
    if args.iter().any(|a| a == "--statusline") {
        claude::statusline_main(port);
        return;
    }
    // Hooks de Claude Code (sesiones, permisos y mensajes en cola; ver claude_live.rs).
    if args.iter().any(|a| a == "--claude-hook") {
        claude_live::hook_main(port);
        return;
    }
    // Proceso auxiliar para sacar íconos (ver shortcuts::extract_icons).
    if let Some(i) = args.iter().position(|a| a == "--icons") {
        shortcuts::icons_main(args.get(i + 1).and_then(|p| p.parse().ok()).unwrap_or(48));
        return;
    }
    let has = |a: &str| args.iter().any(|x| x == a);
    // Desde una terminal, los mensajes van ahí; con doble clic no hay consola.
    let from_terminal = tray::attach_console();
    // Arranque con Windows: sin abrir el panel ni mostrar el aviso.
    let quiet = has("--autostart") || from_terminal;

    // `--demo race` / `--demo mc`: datos falsos en vez de detectar juegos.
    let demo = args
        .iter()
        .position(|a| a == "--demo")
        .map(|i| args.get(i + 1).and_then(|s| demo::Demo::parse(s)));
    let demo = match demo {
        Some(Some(d)) => Some(d),
        Some(None) => {
            eprintln!("Uso: --demo race | --demo mc");
            std::process::exit(2);
        }
        None => None,
    };

    // Solo localhost: panel, mods y celular por USB (`adb reverse`).
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    // Recién actualizado: la versión anterior puede tardar un momento en soltar el puerto.
    let updated = has("--updated");
    let mut bound = tokio::net::TcpListener::bind(addr).await;
    if updated {
        for _ in 0..40 {
            if !matches!(&bound, Err(e) if e.kind() == std::io::ErrorKind::AddrInUse) {
                break;
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
            bound = tokio::net::TcpListener::bind(addr).await;
        }
    }
    let listener = match bound {
        Ok(l) => l,
        Err(e) if e.kind() == std::io::ErrorKind::AddrInUse => {
            // Doble clic con el agente ya andando: mostrar el panel y listo.
            println!("Deckito ya está corriendo. Abriendo el panel…");
            if !has("--autostart") {
                startup::open_panel(port);
            }
            return;
        }
        Err(e) => {
            eprintln!("No se pudo abrir {addr}: {e}");
            std::process::exit(1);
        }
    };
    migrate_old_name();
    tray::spawn(port, !quiet);
    update::cleanup(updated);

    // Vinculación por Wi-Fi.
    let mut first_run = false;
    let pairing = if has("--no-wifi") {
        None
    } else {
        match pair::Pairing::load_or_create(lan_port) {
            Ok((p, first)) => {
                first_run = first;
                Some(Arc::new(Mutex::new(p)))
            }
            Err(e) => {
                eprintln!("Sin Wi-Fi (no se pudo preparar la vinculación: {e}). Sigue andando por USB.");
                None
            }
        }
    };

    // Las texturas llegan en ráfaga al conectar el mod: el canal tiene que aguantarlas.
    let (tx, _) = broadcast::channel::<String>(512);
    let initial = demo.map(|d| d.mode()).unwrap_or(Mode::Desktop);
    let (mode_tx, mode_rx) = watch::channel(initial);

    let shared = Arc::new(Mutex::new(Shared {
        layouts: load_layouts(),
        theme: theme::load(),
        care: care::load(),
        textures: HashMap::new(),
        textures_bytes: 0,
        // El último uso de Claude que se vio (aunque Claude Code no esté abierto ahora).
        last_mod: claude::load().map(|m| ("claude".to_string(), m)).into_iter().collect(),
        watch: HashMap::new(),
        shortcuts: shortcuts::load(),
        news: news::load(),
        sc_icons: HashMap::new(),
        proc_icons: HashMap::new(),
    }));

    if let Some(d) = demo {
        println!("Modo demo: {d:?}");
        tokio::spawn(demo::run(d, tx.clone()));
        // Mantener vivo el watch (no hay detección en demo).
        std::mem::forget(mode_tx);
    } else {
        tokio::spawn(detect_loop(tx.clone(), mode_tx, shared.clone()));
        tokio::spawn(race_loop(tx.clone(), mode_rx.clone(), shared.clone()));
    }
    tokio::spawn(pc_stats_loop(tx.clone(), shared.clone()));
    tokio::spawn(procs::procs_loop(tx.clone(), shared.clone()));
    tokio::spawn(battery::battery_loop(tx.clone(), shared.clone()));
    tokio::spawn(steam::steam_loop(tx.clone(), shared.clone()));
    tokio::spawn(claude::poll_loop(tx.clone(), shared.clone()));
    if !has("--no-update") {
        tokio::spawn(update::run_loop());
    }
    shortcuts::refresh_icons(tx.clone(), shared.clone());
    let media = media::spawn(tx.clone(), shared.clone());
    let discord = discord::spawn(tx.clone(), shared.clone());

    let (pair_changed, _) = watch::channel(());
    let (frame, _) = watch::channel(None);
    let (to_mod, _) = broadcast::channel(16);
    let state = AppState {
        tx,
        mode: mode_rx,
        shared,
        port,
        pairing: pairing.clone(),
        pair_changed: Arc::new(pair_changed),
        frame: Arc::new(frame),
        to_mod,
        media,
        discord,
    };

    if let Some(p) = &pairing {
        start_lan(state.clone(), p.clone(), lan_port).await;
    }

    let app = Router::new()
        .route("/", get(panel_page))
        .route("/ws", get(ws_handler))
        .route("/mod", get(mod_handler))
        .route("/api/layouts", get(get_layouts).put(put_layouts))
        .route("/api/layouts/default", get(get_default_layouts))
        .route("/api/pair", get(get_pair))
        .route("/api/pair/qr.svg", get(get_pair_qr))
        .route("/api/pair/reset", post(reset_pair))
        .route("/api/settings", get(get_settings).put(put_settings))
        .route("/api/theme", get(get_theme).put(put_theme))
        .route("/api/care", get(get_care).put(put_care))
        .route("/api/shortcuts", get(get_shortcuts).put(put_shortcuts))
        .route("/api/apps", get(get_apps))
        .route("/api/news", get(get_news).put(put_news))
        .route("/api/update", get(get_update).post(post_update))
        .route("/api/usb", get(get_usb).post(post_usb))
        .route("/api/claude", post(post_claude))
        .route("/api/claude/hook", post(post_claude_hook))
        .route("/api/claude/hooks", get(get_claude_hooks).put(put_claude_hooks))
        .route("/api/steam", get(get_steam).put(put_steam))
        .route("/api/discord", get(get_discord).put(put_discord))
        .route("/favicon.ico", get(favicon))
        .route("/fetch", get(local_fetch))
        .with_state(state);

    // Sin Nagle: cada mensaje chico sale en el acto (la telemetría no espera a juntar paquetes).
    let listener = listener.tap_io(|tcp| {
        let _ = tcp.set_nodelay(true);
    });
    println!("Deckito escuchando en http://{addr}  (panel: http://{addr}/)");
    if let Some(p) = &pairing {
        let url = p.lock().unwrap().url(&pair::lan_hosts());
        println!("\nPara vincular el celular por Wi-Fi, escaneá este QR con la app Deckito:\n");
        println!("{}", pair::qr_text(&url));
    }
    // Doble clic: abrir el panel. Desde la terminal, solo la primera vez (para el QR).
    if !has("--autostart") && (!from_terminal || first_run) {
        startup::open_panel(port);
    }

    axum::serve(listener, app)
        .with_graceful_shutdown(async {
            let _ = tokio::signal::ctrl_c().await;
        })
        .await
        .expect("servidor");
    tray::remove();
}

fn env_port(var: &str, default: u16) -> u16 {
    std::env::var(var).ok().and_then(|p| p.parse().ok()).unwrap_or(default)
}

// ---------- configuración ----------

async fn get_settings(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    json_response(serde_json::json!({ "autostart": startup::autostart_enabled() }).to_string())
}

/// `{"autostart": true|false}`: agrega o saca a PhoneBox del inicio de Windows.
async fn put_settings(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let v: serde_json::Value = match serde_json::from_slice(&body) {
        Ok(v) => v,
        Err(_) => return (StatusCode::BAD_REQUEST, "JSON inválido").into_response(),
    };
    if let Some(on) = v.get("autostart").and_then(|a| a.as_bool()) {
        if let Err(e) = startup::set_autostart(on) {
            return (StatusCode::INTERNAL_SERVER_ERROR, e).into_response();
        }
    }
    get_settings(headers, State(state)).await
}

async fn favicon() -> Response {
    ([(header::CONTENT_TYPE, "image/x-icon")], &include_bytes!("../assets/deckito.ico")[..]).into_response()
}

// ---------- Wi-Fi ----------

/// Escucha en todas las interfaces, pero solo `/ws` con TLS y token.
async fn start_lan(state: AppState, pairing: Arc<Mutex<pair::Pairing>>, lan_port: u16) {
    let acceptor = match pairing.lock().unwrap().acceptor() {
        Ok(a) => a,
        Err(e) => {
            eprintln!("Sin Wi-Fi (TLS: {e}). Sigue andando por USB.");
            return;
        }
    };
    let addr = SocketAddr::from(([0, 0, 0, 0], lan_port));
    let tcp = match tokio::net::TcpListener::bind(addr).await {
        Ok(t) => t,
        Err(e) => {
            eprintln!("Sin Wi-Fi (no se pudo abrir {addr}: {e}). Sigue andando por USB.");
            return;
        }
    };
    println!("Wi-Fi: wss://<ip de la PC>:{lan_port}/ws (con token)");
    let app = Router::new().route("/ws", get(lan_ws_handler)).route("/fetch", get(lan_fetch)).with_state(state);
    tokio::spawn(async move {
        let _ = axum::serve(pair::TlsListener { tcp, acceptor }, app).await;
    });
}

async fn lan_ws_handler(
    ws: WebSocketUpgrade,
    headers: HeaderMap,
    RawQuery(query): RawQuery,
    State(state): State<AppState>,
) -> Response {
    if let Err(r) = lan_auth(&headers, query.as_deref(), &state) {
        return r;
    }
    ws.on_upgrade(move |socket| client(socket, state, false))
}

/// Token de la vinculación en `Authorization: Bearer …` (la app) o en `?t=…`.
fn lan_auth(headers: &HeaderMap, query: Option<&str>, state: &AppState) -> Result<(), Response> {
    let Some(pairing) = &state.pairing else { return Err(forbidden()) };
    let given = headers
        .get(header::AUTHORIZATION)
        .and_then(|h| h.to_str().ok())
        .and_then(|h| h.strip_prefix("Bearer "))
        .map(str::to_string)
        .or_else(|| query?.split('&').find_map(|kv| kv.strip_prefix("t=").map(str::to_string)))
        .unwrap_or_default();
    if !pairing.lock().unwrap().token_ok(&given) {
        return Err((StatusCode::UNAUTHORIZED, "token inválido: volvé a escanear el QR").into_response());
    }
    Ok(())
}

/// Internet de la PC para el celular por Wi-Fi (ver fetch.rs).
async fn lan_fetch(
    headers: HeaderMap,
    RawQuery(query): RawQuery,
    Query(q): Query<HashMap<String, String>>,
    State(state): State<AppState>,
) -> Response {
    if let Err(r) = lan_auth(&headers, query.as_deref(), &state) {
        return r;
    }
    let Some(url) = q.get("url") else { return StatusCode::BAD_REQUEST.into_response() };
    fetch::get(url.clone(), &headers).await
}

/// Internet de la PC para el celular por USB. `X-Deckito` hace que un navegador tenga que pedir
/// permiso (preflight) antes, y el agente no se lo da: solo la app llega.
async fn local_fetch(headers: HeaderMap, Query(q): Query<HashMap<String, String>>, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) || !headers.contains_key("x-deckito") {
        return forbidden();
    }
    let Some(url) = q.get("url") else { return StatusCode::BAD_REQUEST.into_response() };
    fetch::get(url.clone(), &headers).await
}

async fn get_pair(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Some(p) = &state.pairing else {
        return json_response(r#"{"enabled":false}"#.to_string());
    };
    let hosts = pair::lan_hosts();
    let p = p.lock().unwrap();
    let body = serde_json::json!({
        "enabled": true,
        "url": p.url(&hosts),
        "hosts": hosts.iter().map(|h| h.to_string()).collect::<Vec<_>>(),
        "port": p.port,
    });
    json_response(body.to_string())
}

async fn get_pair_qr(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Some(p) = &state.pairing else { return StatusCode::NOT_FOUND.into_response() };
    let url = p.lock().unwrap().url(&pair::lan_hosts());
    ([(header::CONTENT_TYPE, "image/svg+xml"), (header::CACHE_CONTROL, "no-store")], pair::qr_svg(&url)).into_response()
}

async fn reset_pair(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Some(p) = &state.pairing else { return StatusCode::NOT_FOUND.into_response() };
    let r = p.lock().unwrap().reset_token();
    match r {
        Ok(()) => {
            // Los celulares por USB se re-vinculan solos con el código nuevo.
            state.pair_changed.send_replace(());
            StatusCode::NO_CONTENT.into_response()
        }
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()).into_response(),
    }
}

/// Revisa procesos y publica el modo solo cuando cambia.
async fn detect_loop(tx: broadcast::Sender<String>, mode_tx: watch::Sender<Mode>, shared: Arc<Mutex<Shared>>) {
    let mut detector = Detector::new();
    let mut tick = tokio::time::interval(DETECT_EVERY);
    loop {
        tick.tick().await;
        let mode = detector.detect();
        if *mode_tx.borrow() != mode {
            println!("Modo -> {mode:?}");
            // Los datos del juego anterior ya no sirven (las texturas, la música, etc. sí).
            {
                let mut s = shared.lock().unwrap();
                s.last_mod.remove("race");
                s.last_mod.remove("mc");
            }
            let _ = mode_tx.send(mode);
            let _ = tx.send(Msg::Mode { mode }.to_json());
        }
    }
}

/// Telemetría de iRacing/RaceRoom: solo con el sim abierto y celulares conectados. Lee la memoria
/// compartida a ~60 Hz y manda {"t":"race"} solo cuando cambia (en pausa o en menús no sale nada).
async fn race_loop(tx: broadcast::Sender<String>, mut mode: watch::Receiver<Mode>, shared: Arc<Mutex<Shared>>) {
    let mut src: Option<race::Source> = None;
    let mut last = String::new();
    let mut next_try = Instant::now();
    let mut tick = tokio::time::interval(RACE_EVERY);
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    loop {
        let m = *mode.borrow_and_update();
        if !matches!(m, Mode::Iracing | Mode::R3e) {
            // Sin sim: se suelta la memoria y se duerme hasta que cambie el modo.
            src = None;
            last.clear();
            if mode.changed().await.is_err() {
                return;
            }
            continue;
        }
        if tx.receiver_count() == 0 {
            tokio::select! {
                r = mode.changed() => if r.is_err() { return },
                _ = tokio::time::sleep(Duration::from_millis(500)) => {}
            }
            continue;
        }
        tick.tick().await;
        if src.as_ref().map(|s| s.mode()) != Some(m) {
            // El sim crea la memoria recién al entrar a la pista/cargar: se reintenta cada 1 s.
            src = None;
            if Instant::now() < next_try {
                continue;
            }
            next_try = Instant::now() + Duration::from_secs(1);
            src = race::Source::open(m);
        }
        let Some(t) = src.as_mut().and_then(|s| s.read()) else { continue };
        let json = t.to_json();
        if json == last {
            continue;
        }
        shared.lock().unwrap().last_mod.insert("race".into(), json.clone());
        let _ = tx.send(json.clone());
        last = json;
    }
}

/// CPU/GPU/RAM/red de la PC. Solo mientras algún celular (o el panel) mira una pantalla que los usa.
async fn pc_stats_loop(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>) {
    let mut sys = System::new();
    // Todo se crea recién la primera vez que hace falta (sin celulares, el agente no carga nada).
    let mut cpu: Option<cpu::Cpu> = None;
    let mut nets: Option<Networks> = None;
    let mut gpu: Option<Option<gpu::Gpu>> = None;
    let mut last = Instant::now();
    let mut tick = tokio::time::interval(PC_STATS_EVERY);
    loop {
        tick.tick().await;
        // Sin clientes conectados no hacemos trabajo.
        if tx.receiver_count() == 0 || !watching(&shared, "pc") {
            continue;
        }
        sys.refresh_memory_specifics(MemoryRefreshKind::nothing().with_ram());

        let now = Instant::now();
        let secs = now.duration_since(last).as_secs_f64().max(0.001);
        last = now;
        let (mut rx, mut txb) = (0u64, 0u64);
        match nets.as_mut() {
            None => nets = Some(Networks::new_with_refreshed_list()), // primera vez: sin tasa
            Some(n) => {
                n.refresh(true);
                for (name, data) in n.iter() {
                    if name.to_ascii_lowercase().contains("loopback") {
                        continue;
                    }
                    rx += data.received();
                    txb += data.transmitted();
                }
            }
        }

        let g = gpu.get_or_insert_with(gpu::Gpu::new).as_mut().and_then(|g| g.read());
        let temps = temps::get();
        // La primera vez solo se toma la muestra de base.
        let cpu_pct = match cpu.as_mut() {
            Some(c) => c.usage(),
            None => {
                cpu = Some(cpu::Cpu::new());
                continue;
            }
        };
        let msg = Msg::Pc {
            cpu: cpu_pct,
            ram_used: sys.used_memory(),
            ram_total: sys.total_memory(),
            gpu: g.as_ref().map(|g| g.usage),
            vram_used: g.as_ref().map(|g| g.vram_used),
            vram_total: g.as_ref().map(|g| g.vram_total),
            net_rx: (rx as f64 / secs) as u64,
            net_tx: (txb as f64 / secs) as u64,
            cpu_temp: temps.cpu,
            gpu_temp: temps.gpu,
        };
        let _ = tx.send(msg.to_json());
    }
}

// ---------- seguridad ----------

/// Solo pedidos a 127.0.0.1/localhost (contra DNS rebinding) y, si vienen de un navegador
/// (traen Origin), solo desde el propio panel. Así una página web cualquiera no puede tocar el agente.
fn allowed(headers: &HeaderMap, port: u16) -> bool {
    let local = |v: &str| v == format!("127.0.0.1:{port}") || v == format!("localhost:{port}");
    // Host: alcanza con el nombre (el puerto puede no coincidir, p. ej. `adb reverse 8765→8766`).
    let host_ok = headers
        .get(header::HOST)
        .and_then(|h| h.to_str().ok())
        .map(|h| h.rsplit_once(':').map_or(h, |(name, _)| name))
        .is_some_and(|name| name == "127.0.0.1" || name == "localhost");
    let origin_ok = match headers.get(header::ORIGIN) {
        None => true,
        Some(o) => o
            .to_str()
            .ok()
            .and_then(|o| o.strip_prefix("http://"))
            .is_some_and(local),
    };
    host_ok && origin_ok
}

fn forbidden() -> Response {
    (StatusCode::FORBIDDEN, "origen no permitido").into_response()
}

// ---------- celulares ----------

async fn ws_handler(ws: WebSocketUpgrade, headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    // Por 127.0.0.1 (USB con adb reverse): el celular recibe además los datos de vinculación.
    ws.on_upgrade(move |socket| client(socket, state, true))
}

/// {"t":"pair","url":"phonebox://pair?..."}: lo mismo que el QR, para vincular por USB sin escanear.
fn pair_msg(state: &AppState) -> Option<String> {
    let url = state.pairing.as_ref()?.lock().unwrap().url(&pair::lan_hosts());
    Some(serde_json::json!({ "t": "pair", "url": url }).to_string())
}

/// `usb`: conexión por 127.0.0.1. Solo a esas se les mandan los datos de vinculación (a las de
/// Wi-Fi no, así "Generar código nuevo" sirve para sacarle el acceso a un celular).
async fn client(mut socket: WebSocket, state: AppState, usb: bool) {
    println!("Cliente conectado ({})", if usb { "USB" } else { "Wi-Fi" });
    // Suscribirse antes de armar el estado inicial para no perder mensajes.
    let mut rx = state.tx.subscribe();
    let mut pair_rx = state.pair_changed.subscribe();
    let mut frame_rx = state.frame.subscribe();
    // Un cuadro viejo no sirve: se espera al próximo.
    frame_rx.borrow_and_update();

    let mut initial = vec![
        Msg::Hello { version: env!("CARGO_PKG_VERSION") }.to_json(),
        Msg::Mode { mode: *state.mode.borrow() }.to_json(),
    ];
    {
        let s = state.shared.lock().unwrap();
        initial.push(layouts_msg(&s.layouts));
        initial.push(theme::msg(&s.theme));
        initial.extend(s.care.as_ref().map(care::msg));
        initial.push(shortcuts::msg(&s.shortcuts));
        initial.push(news::msg(&s.news));
        initial.extend(s.sc_icons.values().cloned());
        initial.extend(s.proc_icons.values().flatten().cloned());
        initial.extend(s.textures.values().cloned());
        initial.extend(s.last_mod.values().cloned());
    }
    if usb {
        initial.extend(pair_msg(&state));
    }
    for m in initial {
        if socket.send(Message::Text(m.into())).await.is_err() {
            return;
        }
    }

    loop {
        tokio::select! {
            msg = rx.recv() => match msg {
                Ok(text) => {
                    if socket.send(Message::Text(text.into())).await.is_err() {
                        break;
                    }
                }
                // El cliente es lento: salteamos los mensajes viejos y seguimos.
                Err(broadcast::error::RecvError::Lagged(_)) => continue,
                Err(broadcast::error::RecvError::Closed) => break,
            },
            changed = pair_rx.changed(), if usb => {
                if changed.is_err() {
                    break;
                }
                if let Some(m) = pair_msg(&state) {
                    if socket.send(Message::Text(m.into())).await.is_err() {
                        break;
                    }
                }
            },
            changed = frame_rx.changed() => {
                if changed.is_err() {
                    break;
                }
                let frame = frame_rx.borrow_and_update().clone();
                if let Some(f) = frame {
                    if socket.send(Message::Binary(f)).await.is_err() {
                        break;
                    }
                }
            },
            incoming = socket.recv() => match incoming {
                Some(Ok(Message::Text(t))) => from_phone(&state, &t),
                Some(Ok(Message::Close(_))) | None | Some(Err(_)) => break,
                Some(Ok(_)) => {}
            },
        }
    }
    println!("Cliente desconectado");
}

// ---------- mods ----------

async fn mod_handler(ws: WebSocketUpgrade, headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    ws.max_message_size(MOD_MSG_MAX)
        .on_upgrade(move |socket| mod_client(socket, state))
}

/// Pedido del celular: controles de medios de la PC ({"t":"media_cmd"}) o algo para el mod (solo
/// los tipos de `PHONE_TO_MOD_TYPES`). Lo demás se descarta.
fn from_phone(state: &AppState, text: &str) {
    if text.len() > 4096 {
        return;
    }
    let Ok(v) = serde_json::from_str::<serde_json::Value>(text) else { return };
    let Some(t) = v.get("t").and_then(|t| t.as_str()) else { return };
    if t == "media_cmd" {
        if let Some(c) = media::Cmd::parse(&v) {
            let _ = state.media.send(c);
        }
    } else if t == "watch" {
        // La pantalla que está a la vista necesita estos datos: se calculan mientras se repita.
        let until = Instant::now() + WATCH_TTL;
        let mut s = state.shared.lock().unwrap();
        for w in v["what"].as_array().into_iter().flatten().filter_map(|w| w.as_str()) {
            if let Some(k) = WATCHABLE.iter().find(|k| **k == w) {
                s.watch.insert(k.to_string(), until);
            }
        }
    } else if t == "proc_kill" {
        if let Some(name) = v["name"].as_str() {
            procs::kill(state.tx.clone(), name.to_string());
        }
    } else if t == "discord_cmd" {
        let _ = state.discord.try_send(v);
    } else if t == "launch" {
        if let Some(id) = v["id"].as_str() {
            shortcuts::launch(&state.shared, &state.media, id);
        }
    } else if t == "open_url" {
        // Noticia tocada en el celular: solo páginas web (http/https), en el navegador de la PC.
        if let Some(url) = v["url"].as_str().filter(|u| news::is_web_url(u)) {
            println!("Abrir: {url}");
            shortcuts::shell_open(url.to_string());
        }
    } else if t == "steam_cmd" {
        steam::command(&v);
    } else if matches!(t, "claude_perm" | "claude_msg" | "claude_msg_cancel") {
        claude_live::on_phone(t, &v, &state.shared, &state.tx);
    } else if t == "batteries_refresh" {
        battery::refresh();
    } else if t == "theme_set" {
        // Tema elegido en el celular: se guarda y se manda a los demás (y al panel).
        if let Some(th) = theme::normalize(&v) {
            let _ = set_theme(state, th);
        }
    } else if t == "care_set" {
        // Cuidado de pantalla/batería elegido en un celular: se guarda y se manda a los demás (y al panel).
        if let Some(c) = care::normalize(&v) {
            let _ = set_care(state, c);
        }
    } else if PHONE_TO_MOD_TYPES.contains(&t) {
        let _ = state.to_mod.send(text.to_string());
    }
}

/// Entrada de los mods de juegos: valida el `t` y reenvía el JSON tal cual a los celulares.

async fn mod_client(mut socket: WebSocket, state: AppState) {
    println!("Mod conectado");
    let mut from_phone = state.to_mod.subscribe();
    loop {
        let msg = tokio::select! {
            m = socket.recv() => match m {
                Some(Ok(m)) => m,
                _ => break,
            },
            cmd = from_phone.recv() => {
                match cmd {
                    Ok(c) => {
                        if socket.send(Message::Text(c.into())).await.is_err() {
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => {}
                    Err(broadcast::error::RecvError::Closed) => break,
                }
                continue;
            }
        };
        let text = match msg {
            Message::Text(t) => t,
            // Cuadro del jugador en vivo: se pasa tal cual (sin decodificar) a los celulares.
            Message::Binary(b) => {
                if b.first() == Some(&BIN_PLAYER_VIEW) {
                    state.frame.send_replace(Some(b));
                }
                continue;
            }
            Message::Close(_) => break,
            _ => continue,
        };
        let Ok(v) = serde_json::from_str::<serde_json::Value>(&text) else { continue };
        let Some(t) = v.get("t").and_then(|t| t.as_str()) else { continue };
        if !MOD_MSG_TYPES.contains(&t) {
            continue;
        }
        let text = text.to_string();
        {
            let mut s = state.shared.lock().unwrap();
            if TEXTURE_MSG_TYPES.contains(&t) {
                let id = v.get("id").and_then(|i| i.as_str()).unwrap_or_default().to_string();
                let old = s.textures.get(&id).map_or(0, |o| o.len());
                if s.textures_bytes - old + text.len() <= TEX_CACHE_MAX {
                    s.textures_bytes = s.textures_bytes - old + text.len();
                    s.textures.insert(id, text.clone());
                }
            } else {
                s.last_mod.insert(t.to_string(), text.clone());
            }
        }
        let _ = state.tx.send(text);
    }
    println!("Mod desconectado");
}

// ---------- layouts ----------

fn layouts_path() -> Option<PathBuf> {
    Some(data_dir()?.join("layouts.json"))
}

// ---------- carpeta de datos ----------

/// `%APPDATA%\Deckito`: layouts, tema, accesos, íconos, token y certificado.
pub fn data_dir() -> Option<PathBuf> {
    Some(PathBuf::from(std::env::var_os("APPDATA")?).join("Deckito"))
}

/// Archivos nuestros que pueden haber quedado en `%APPDATA%\PhoneBox` (nombre viejo de la app).
const OLD_DATA: &[&str] =
    &["layouts.json", "theme.json", "shortcuts.json", "claude.json", "token.txt", "cert.der", "key.der", "icons", "layouts.backup.json"];

/// La app se llamaba PhoneBox: si todavía no hay `%APPDATA%\Deckito`, se mueven ahí nuestros
/// archivos de `%APPDATA%\PhoneBox` (layouts, tema, accesos, vinculación). **Solo los nuestros**:
/// el PhoneBox original usa la misma carpeta (config.json, data.json…) y eso no se toca.
/// También pasa el inicio con Windows al nombre nuevo.
fn migrate_old_name() {
    if let (Some(new), Some(base)) = (data_dir(), std::env::var_os("APPDATA")) {
        let old = PathBuf::from(base).join("PhoneBox");
        if !new.exists() && old.is_dir() && std::fs::create_dir_all(&new).is_ok() {
            for name in OLD_DATA {
                let from = old.join(name);
                if from.exists() {
                    if let Err(e) = std::fs::rename(&from, new.join(name)) {
                        eprintln!("No se pudo mover {}: {e}", from.display());
                    }
                }
            }
            // Si quedó vacía (no estaba el PhoneBox original), se borra.
            let _ = std::fs::remove_dir(&old);
        }
    }
    startup::migrate_old_name();
}

fn valid_layouts(s: &str) -> bool {
    s.len() <= LAYOUTS_MAX
        && serde_json::from_str::<serde_json::Value>(s)
            .is_ok_and(|v| v.get("screens").is_some_and(|s| s.is_object()))
}

/// Layouts guardados con una versión anterior: se suman las páginas y pantallas de fábrica que
/// falten (las que el usuario ya tiene no se tocan).
fn fill_layout_defaults(s: &str) -> String {
    let (Ok(mut v), Ok(def)) = (serde_json::from_str::<serde_json::Value>(s), serde_json::from_str::<serde_json::Value>(DEFAULT_LAYOUTS)) else {
        return s.to_string();
    };
    if let (Some(screens), Some(def_screens)) = (v["screens"].as_object_mut(), def["screens"].as_object()) {
        for (k, d) in def_screens {
            screens.entry(k.clone()).or_insert_with(|| d.clone());
        }
    }
    if !v["pages"].is_array() {
        v["pages"] = def["pages"].clone();
    }
    // Versión 2: pantalla de Discord (se suma una vez; si después se borra, no vuelve).
    if v["version"].as_i64().unwrap_or(1) < 2 {
        if let Some(pages) = v["pages"].as_array_mut() {
            if !pages.iter().any(|p| p["id"] == "discord") {
                let at = pages.iter().position(|p| p["id"] == "race").unwrap_or(pages.len());
                pages.insert(at, serde_json::json!({ "id": "discord", "name": "Discord" }));
            }
        }
        v["version"] = serde_json::json!(2);
    }
    // Versión 3: pantalla de noticias, después de Inicio.
    if v["version"].as_i64().unwrap_or(1) < 3 {
        if let Some(pages) = v["pages"].as_array_mut() {
            if !pages.iter().any(|p| p["id"] == "news") {
                let at = pages.iter().position(|p| p["id"] == "desktop").map_or(0, |i| i + 1);
                pages.insert(at, serde_json::json!({ "id": "news", "name": "Noticias" }));
            }
        }
        v["version"] = serde_json::json!(3);
    }
    // Versión 4: el widget "discord" (todo junto) ya no existe: donde esté se pone la llamada (40 %) y
    // servidores y chat (60 %) en el mismo lugar; si es muy angosto, solo la llamada.
    if let Some(screens) = v["screens"].as_object_mut() {
        for screen in screens.values_mut() {
            if let Some(ws) = screen["widgets"].as_array_mut() {
                split_old_discord(ws);
            }
        }
    }
    v["version"] = serde_json::json!(v["version"].as_i64().unwrap_or(1).max(4));
    v.to_string()
}

fn split_old_discord(ws: &mut Vec<serde_json::Value>) {
    let mut out = Vec::with_capacity(ws.len() + 1);
    for w in ws.drain(..) {
        if w["w"] != "discord" {
            out.push(w);
            continue;
        }
        let n = |k: &str, d: i64| w[k].as_i64().unwrap_or(d);
        let (x, y, cw, ch) = (n("x", 0), n("y", 0), n("cw", 12).max(1), n("ch", 6).max(1));
        if cw < 6 {
            out.push(serde_json::json!({ "w": "discord_voice", "x": x, "y": y, "cw": cw, "ch": ch }));
            continue;
        }
        let left = (cw * 2 + 2) / 5; // 40 %, redondeado
        out.push(serde_json::json!({ "w": "discord_voice", "x": x, "y": y, "cw": left, "ch": ch }));
        out.push(serde_json::json!({ "w": "discord_chat", "x": x + left, "y": y, "cw": cw - left, "ch": ch }));
    }
    *ws = out;
}

fn load_layouts() -> String {
    if let Some(p) = layouts_path() {
        if let Ok(s) = std::fs::read_to_string(&p) {
            if valid_layouts(&s) {
                println!("Layouts: {}", p.display());
                return fill_layout_defaults(&s);
            }
            eprintln!("Layouts inválidos en {}; uso los de fábrica", p.display());
        }
    }
    DEFAULT_LAYOUTS.to_string()
}

fn layouts_msg(layouts: &str) -> String {
    format!("{{\"t\":\"layouts\",\"layouts\":{layouts}}}")
}

fn json_response(body: String) -> Response {
    ([(header::CONTENT_TYPE, "application/json"), (header::CACHE_CONTROL, "no-store")], body).into_response()
}

async fn get_layouts(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    json_response(state.shared.lock().unwrap().layouts.clone())
}

async fn get_default_layouts(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    json_response(DEFAULT_LAYOUTS.to_string())
}

/// Guarda los layouts y se los manda en el acto a los celulares.
async fn put_layouts(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Ok(text) = std::str::from_utf8(&body) else {
        return (StatusCode::BAD_REQUEST, "no es UTF-8").into_response();
    };
    if !valid_layouts(text) {
        return (StatusCode::BAD_REQUEST, "layouts inválidos").into_response();
    }
    if let Some(p) = layouts_path() {
        let saved = p.parent().map_or(Ok(()), std::fs::create_dir_all).and_then(|_| std::fs::write(&p, text));
        if let Err(e) = saved {
            return (StatusCode::INTERNAL_SERVER_ERROR, format!("no se pudo guardar: {e}")).into_response();
        }
    }
    state.shared.lock().unwrap().layouts = text.to_string();
    let _ = state.tx.send(layouts_msg(text));
    StatusCode::NO_CONTENT.into_response()
}

// ---------- tema de la app ----------

/// Guarda el tema y se lo manda en el acto a todos los celulares (y al panel).
fn set_theme(state: &AppState, th: serde_json::Value) -> std::io::Result<()> {
    let mut s = state.shared.lock().unwrap();
    if s.theme == th {
        return Ok(());
    }
    theme::save(&th)?;
    let _ = state.tx.send(theme::msg(&th));
    s.theme = th;
    Ok(())
}

async fn get_theme(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    json_response(state.shared.lock().unwrap().theme.to_string())
}

async fn put_theme(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Some(th) = serde_json::from_slice::<serde_json::Value>(&body).ok().and_then(|v| theme::normalize(&v)) else {
        return (StatusCode::BAD_REQUEST, "tema inválido").into_response();
    };
    if let Err(e) = set_theme(&state, th) {
        return (StatusCode::INTERNAL_SERVER_ERROR, format!("no se pudo guardar: {e}")).into_response();
    }
    StatusCode::NO_CONTENT.into_response()
}

// ---------- cuidado de pantalla y batería ----------

fn set_care(state: &AppState, c: serde_json::Value) -> std::io::Result<()> {
    let mut s = state.shared.lock().unwrap();
    if s.care.as_ref() == Some(&c) {
        return Ok(());
    }
    care::save(&c)?;
    let _ = state.tx.send(care::msg(&c));
    s.care = Some(c);
    Ok(())
}

async fn get_care(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let c = state.shared.lock().unwrap().care.clone().unwrap_or_else(care::default);
    json_response(c.to_string())
}

async fn put_care(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Some(c) = serde_json::from_slice::<serde_json::Value>(&body).ok().and_then(|v| care::normalize(&v)) else {
        return (StatusCode::BAD_REQUEST, "configuración inválida").into_response();
    };
    if let Err(e) = set_care(&state, c) {
        return (StatusCode::INTERNAL_SERVER_ERROR, format!("no se pudo guardar: {e}")).into_response();
    }
    StatusCode::NO_CONTENT.into_response()
}

// ---------- accesos directos ----------

async fn get_shortcuts(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    json_response(serde_json::to_string(&state.shared.lock().unwrap().shortcuts).unwrap_or_default())
}

/// Guarda la lista que arma el panel, se la manda a los celulares y calcula los íconos nuevos.
async fn put_shortcuts(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let items = match serde_json::from_slice::<serde_json::Value>(&body).map_err(|e| e.to_string()).and_then(|v| shortcuts::validate(&v)) {
        Ok(i) => i,
        Err(e) => return (StatusCode::BAD_REQUEST, e).into_response(),
    };
    if let Err(e) = shortcuts::save(&items) {
        return (StatusCode::INTERNAL_SERVER_ERROR, format!("no se pudo guardar: {e}")).into_response();
    }
    {
        let mut s = state.shared.lock().unwrap();
        // Íconos de accesos que ya no están o cambiaron de destino: se recalculan.
        let old = std::mem::take(&mut s.shortcuts);
        s.sc_icons.retain(|id, _| {
            let before = old.iter().find(|o| &o.id == id);
            let now = items.iter().find(|n| &n.id == id);
            matches!((before, now), (Some(b), Some(n)) if b.target == n.target)
        });
        s.shortcuts = items;
        let _ = state.tx.send(shortcuts::msg(&s.shortcuts));
    }
    shortcuts::refresh_icons(state.tx.clone(), state.shared.clone());
    StatusCode::NO_CONTENT.into_response()
}

// ---------- actualizaciones ----------

async fn get_update(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    json_response(update::status_json().to_string())
}

/// `{"action":"check"}` busca ahora; `{"action":"apply"}` baja la nueva y se reinicia.
async fn post_update(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let v: serde_json::Value = serde_json::from_slice(&body).unwrap_or_default();
    match v["action"].as_str() {
        Some("check") => {
            let _ = tokio::task::spawn_blocking(update::check).await;
        }
        Some("apply") => {
            // Si sale bien el proceso termina y el panel ve que se cortó y vuelve.
            if let Ok(Err(e)) = tokio::task::spawn_blocking(update::apply).await {
                return (StatusCode::BAD_REQUEST, e).into_response();
            }
        }
        _ => return (StatusCode::BAD_REQUEST, "acción inválida").into_response(),
    }
    json_response(update::status_json().to_string())
}

// ---------- celular por cable (adb) ----------

/// Celulares conectados con depuración USB (se consulta mientras el panel está abierto).
async fn get_usb(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let port = state.port;
    let v = tokio::task::spawn_blocking(move || adb::status(port)).await.unwrap_or_default();
    json_response(v.to_string())
}

/// `{"action":"setup"}` baja adb; `{"action":"install|reinstall|open","serial":"…"}`.
async fn post_usb(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let v: serde_json::Value = serde_json::from_slice(&body).unwrap_or_default();
    let action = v["action"].as_str().unwrap_or("").to_string();
    let serial = v["serial"].as_str().unwrap_or("").to_string();
    let r = tokio::task::spawn_blocking(move || if action == "setup" { adb::setup() } else { adb::action(&action, &serial) })
        .await
        .unwrap_or_else(|e| Err(e.to_string()));
    match r {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(e) => (StatusCode::BAD_REQUEST, e).into_response(),
    }
}

// ---------- noticias ----------

async fn get_news(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    json_response(serde_json::to_string(&state.shared.lock().unwrap().news).unwrap_or_default())
}

/// Guarda las fuentes que arma el panel y se las manda a los celulares.
async fn put_news(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let feeds = match serde_json::from_slice::<serde_json::Value>(&body).map_err(|e| e.to_string()).and_then(|v| news::validate(&v)) {
        Ok(f) => f,
        Err(e) => return (StatusCode::BAD_REQUEST, e).into_response(),
    };
    if let Err(e) = news::save(&feeds) {
        return (StatusCode::INTERNAL_SERVER_ERROR, format!("no se pudo guardar: {e}")).into_response();
    }
    let mut s = state.shared.lock().unwrap();
    let _ = state.tx.send(news::msg(&feeds));
    s.news = feeds;
    StatusCode::NO_CONTENT.into_response()
}

/// Programas del menú Inicio y juegos de Steam, para elegir en el panel.
async fn get_apps(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let v = tokio::task::spawn_blocking(shortcuts::installed).await.unwrap_or_default();
    json_response(v.to_string())
}

// ---------- uso de Claude ----------

/// Lo manda `deckito --statusline` (lo corre Claude Code después de cada respuesta).
async fn post_claude(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Ok(v) = serde_json::from_slice::<serde_json::Value>(&body) else {
        return (StatusCode::BAD_REQUEST, "JSON inválido").into_response();
    };
    if let Some(msg) = claude::from_statusline(&v) {
        claude::publish(&state.shared, &state.tx, msg);
    }
    StatusCode::NO_CONTENT.into_response()
}

/// Evento de un hook de Claude Code (`deckito --claude-hook`). Lo que se contesta, el hook lo
/// escribe en stdout (permiso decidido en el celular o mensaje en cola).
async fn post_claude_hook(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Ok(v) = serde_json::from_slice::<serde_json::Value>(&body) else {
        return (StatusCode::BAD_REQUEST, "JSON inválido").into_response();
    };
    let out = claude_live::on_hook(v, &state.shared, &state.tx).await;
    if out.is_empty() {
        StatusCode::NO_CONTENT.into_response()
    } else {
        json_response(out)
    }
}

async fn get_claude_hooks(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let on = tokio::task::spawn_blocking(claude_live::installed).await.unwrap_or(false);
    json_response(serde_json::json!({ "installed": on }).to_string())
}

/// `{"installed":true|false}`: pone o saca los hooks en `~/.claude/settings.json`.
async fn put_claude_hooks(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Some(on) = serde_json::from_slice::<serde_json::Value>(&body).ok().and_then(|v| v["installed"].as_bool()) else {
        return (StatusCode::BAD_REQUEST, "falta installed").into_response();
    };
    match tokio::task::spawn_blocking(move || claude_live::set_installed(on)).await {
        Ok(Ok(())) => StatusCode::NO_CONTENT.into_response(),
        Ok(Err(e)) => (StatusCode::INTERNAL_SERVER_ERROR, e).into_response(),
        Err(e) => (StatusCode::INTERNAL_SERVER_ERROR, e.to_string()).into_response(),
    }
}

// ---------- Steam ----------

/// `{"has_key","user","steamid"}`: la clave de la API nunca sale del agente.
async fn get_steam(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let v = tokio::task::spawn_blocking(steam::status).await.unwrap_or_default();
    json_response(v.to_string())
}

/// `{"api_key":"…"}` guarda la clave (32 caracteres hex); `{"api_key":null}` o `""` la borra.
async fn put_steam(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Ok(v) = serde_json::from_slice::<serde_json::Value>(&body) else {
        return (StatusCode::BAD_REQUEST, "JSON inválido").into_response();
    };
    let key = v["api_key"].as_str().map(str::trim).filter(|k| !k.is_empty());
    if key.is_some_and(|k| !steam::valid_key(k)) {
        return (StatusCode::BAD_REQUEST, "La clave tiene que tener 32 caracteres (0-9 y A-F).").into_response();
    }
    if let Err(e) = steam::save_key(key) {
        return (StatusCode::INTERNAL_SERVER_ERROR, format!("no se pudo guardar: {e}")).into_response();
    }
    StatusCode::NO_CONTENT.into_response()
}

// ---------- Discord ----------

/// Configuración de la aplicación de Discord para el panel (el secreto nunca sale: solo si hay).
async fn get_discord(headers: HeaderMap, State(state): State<AppState>) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let cfg = tokio::task::spawn_blocking(discord::load_config).await.ok().flatten().unwrap_or_default();
    let status = state.shared.lock().unwrap().last_mod.get("discord").cloned();
    let status: serde_json::Value = status.and_then(|s| serde_json::from_str(&s).ok()).unwrap_or_default();
    json_response(
        serde_json::json!({
            "client_id": cfg.client_id, "has_secret": !cfg.client_secret.is_empty(),
            "status": status["status"], "msg": status["msg"], "user": status["user"],
        })
        .to_string(),
    )
}

/// {"client_id","client_secret"} (secreto vacío = dejar el que estaba) o {"reset":true} (olvidar el login).
async fn put_discord(headers: HeaderMap, State(state): State<AppState>, body: Bytes) -> Response {
    if !allowed(&headers, state.port) {
        return forbidden();
    }
    let Ok(v) = serde_json::from_slice::<serde_json::Value>(&body) else {
        return (StatusCode::BAD_REQUEST, "JSON inválido").into_response();
    };
    if v["reset"] == true {
        discord::forget_tokens();
    } else {
        let old = discord::load_config().unwrap_or_default();
        let id = v["client_id"].as_str().unwrap_or_default().trim().to_string();
        let secret = v["client_secret"].as_str().unwrap_or_default().trim().to_string();
        if id.is_empty() || id.len() > 32 || !id.bytes().all(|b| b.is_ascii_digit()) || secret.len() > 128 {
            return (StatusCode::BAD_REQUEST, "client id inválido").into_response();
        }
        let cfg = discord::Config { client_secret: if secret.is_empty() { old.client_secret.clone() } else { secret }, client_id: id };
        if cfg.client_secret.is_empty() {
            return (StatusCode::BAD_REQUEST, "falta el client secret").into_response();
        }
        if cfg.client_id != old.client_id || cfg.client_secret != old.client_secret {
            discord::forget_tokens();
        }
        if let Err(e) = discord::save_config(&cfg) {
            return (StatusCode::INTERNAL_SERVER_ERROR, format!("no se pudo guardar: {e}")).into_response();
        }
    }
    let _ = state.discord.try_send(serde_json::json!({ "cmd": "config" }));
    StatusCode::NO_CONTENT.into_response()
}

/// Panel web: estado en vivo + editor de la grilla.
async fn panel_page() -> Html<&'static str> {
    Html(include_str!("panel.html"))
}
