//! Discord desde el celular: llamada actual (quién está, quién habla), silenciarse, ensordecerse,
//! salir, entrar a canales de voz de tus servidores, compartir pantalla y leer chats.
//!
//! Habla con la **app de Discord de esta PC** por su conexión local (tubería `\\.\pipe\discord-ipc-N`,
//! el "RPC" de Discord). Nada pasa por servidores de Deckito. Discord exige una aplicación propia
//! (Developer Portal → New Application → OAuth2: redirect `http://127.0.0.1`, client id y secret):
//! cada usuario crea la suya y la carga en el panel; queda en `%APPDATA%\Deckito\discord.json` (nunca
//! hay una en el código ni se manda al celular). La primera vez Discord muestra
//! en la PC "Deckito quiere acceder…" (AUTHORIZE); el código se cambia por un token en
//! discord.com con `curl.exe` (`curl.rs`) y se guarda en `discord-token.json` (se renueva solo).
//!
//! Límites de Discord: el chat es **solo lectura** (el RPC no deja escribir); compartir pantalla
//! abre el selector de Discord en la PC (las pantallas se eligen ahí) o comparte directo una app que
//! Discord reconozca (juegos). Los comandos de compartir no están documentados.
//!
//! Consumo: la conexión se abre recién cuando un celular mira una pantalla con Discord
//! ({"t":"watch","what":["discord"]}) y se cierra 5 min después de que deja de mirar. Todo en una
//! tarea de tokio (la tubería es asíncrona); los textos de los chats solo quedan en memoria.

use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::io::{AsyncReadExt, AsyncWriteExt, ReadHalf, WriteHalf};
use tokio::sync::{broadcast, mpsc, oneshot};

use crate::Shared;

const REDIRECT: &str = "http://127.0.0.1";
const SCOPES: &[&str] =
    &["rpc", "rpc.voice.read", "rpc.voice.write", "rpc.screenshare.read", "rpc.screenshare.write", "messages.read"];
/// Sin nadie mirando, la conexión se cierra después de esto.
const LINGER: Duration = Duration::from_secs(300);
const CHAT_MAX: usize = 40;
const FRAME_MAX: usize = 8 * 1024 * 1024;
/// Cuánto se espera a que Discord empiece a compartir una app antes de suponer que abrió su selector.
const SHARE_WAIT: Duration = Duration::from_millis(3500);

// ---------- configuración y token ----------

#[derive(Clone, Default, Serialize, Deserialize, PartialEq)]
pub struct Config {
    pub client_id: String,
    pub client_secret: String,
}

#[derive(Clone, Serialize, Deserialize)]
struct Tokens {
    client_id: String,
    access: String,
    refresh: String,
    /// Segundos Unix.
    expires: i64,
    scope: String,
}

fn path(name: &str) -> Option<std::path::PathBuf> {
    Some(crate::data_dir()?.join(name))
}

/// La aplicación de Discord que cargó el usuario en el panel. Cada usuario usa la suya: no hay
/// ninguna de fábrica en el código.
pub fn load_config() -> Option<Config> {
    let c: Config = serde_json::from_str(&std::fs::read_to_string(path("discord.json")?).ok()?).ok()?;
    Some(c).filter(|c| !c.client_id.is_empty() && !c.client_secret.is_empty())
}

pub fn save_config(c: &Config) -> std::io::Result<()> {
    let p = path("discord.json").ok_or_else(|| std::io::Error::other("sin APPDATA"))?;
    if let Some(d) = p.parent() {
        std::fs::create_dir_all(d)?;
    }
    std::fs::write(p, serde_json::to_string_pretty(c).unwrap_or_default())
}

fn load_tokens(client_id: &str) -> Option<Tokens> {
    let t: Tokens = serde_json::from_str(&std::fs::read_to_string(path("discord-token.json")?).ok()?).ok()?;
    (t.client_id == client_id).then_some(t)
}

fn save_tokens(t: &Tokens) {
    if let Some(p) = path("discord-token.json") {
        let _ = std::fs::write(p, serde_json::to_string(t).unwrap_or_default());
    }
}

pub fn forget_tokens() {
    if let Some(p) = path("discord-token.json") {
        let _ = std::fs::remove_file(p);
    }
}

fn now() -> i64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_secs() as i64
}

/// Código de autorización o refresh token → token, en discord.com (bloquea: `spawn_blocking`).
fn exchange(cfg: &Config, grant: &[(&str, &str)]) -> Result<Tokens, String> {
    use crate::curl::quote;
    let mut conf = String::from("url = \"https://discord.com/api/oauth2/token\"\n");
    for (k, v) in [("client_id", cfg.client_id.as_str()), ("client_secret", cfg.client_secret.as_str())].iter().chain(grant) {
        conf += &format!("data-urlencode = {}\n", quote(&format!("{k}={v}")));
    }
    let (code, body) = crate::curl::run(&conf)?;
    let v: Value = serde_json::from_slice(&body).unwrap_or_default();
    if code != 200 {
        let why = v["error_description"].as_str().or(v["error"].as_str()).unwrap_or("sin detalle");
        return Err(format!("Discord rechazó el login (HTTP {code}: {why}). Revisá el client secret y el redirect {REDIRECT}"));
    }
    let access = v["access_token"].as_str().unwrap_or_default().to_string();
    if access.is_empty() {
        return Err("Discord no devolvió el token".into());
    }
    Ok(Tokens {
        client_id: cfg.client_id.clone(),
        access,
        refresh: v["refresh_token"].as_str().unwrap_or_default().to_string(),
        expires: now() + v["expires_in"].as_i64().unwrap_or(3600),
        scope: v["scope"].as_str().unwrap_or_default().to_string(),
    })
}

// ---------- tubería ----------

type Pipe = tokio::net::windows::named_pipe::NamedPipeClient;
type Pending = Arc<Mutex<HashMap<String, oneshot::Sender<Value>>>>;

enum Incoming {
    Event(Value),
    Closed(String),
}

async fn open_pipe() -> Option<Pipe> {
    for i in 0..10 {
        if let Ok(p) = tokio::net::windows::named_pipe::ClientOptions::new().open(format!(r"\\.\pipe\discord-ipc-{i}")) {
            return Some(p);
        }
    }
    None
}

async fn write_frame(w: &mut WriteHalf<Pipe>, op: u32, v: &Value) -> std::io::Result<()> {
    let body = v.to_string();
    let mut buf = Vec::with_capacity(8 + body.len());
    buf.extend_from_slice(&op.to_le_bytes());
    buf.extend_from_slice(&(body.len() as u32).to_le_bytes());
    buf.extend_from_slice(body.as_bytes());
    w.write_all(&buf).await
}

/// Lee frames: las respuestas van a quien las pidió (por `nonce`), los eventos al canal.
async fn read_loop(mut r: ReadHalf<Pipe>, pending: Pending, events: mpsc::UnboundedSender<Incoming>) {
    let mut head = [0u8; 8];
    loop {
        if r.read_exact(&mut head).await.is_err() {
            let _ = events.send(Incoming::Closed("Discord cerró la conexión".into()));
            return;
        }
        let op = u32::from_le_bytes(head[..4].try_into().unwrap());
        let len = u32::from_le_bytes(head[4..].try_into().unwrap()) as usize;
        if len > FRAME_MAX {
            let _ = events.send(Incoming::Closed("mensaje de Discord demasiado grande".into()));
            return;
        }
        let mut body = vec![0u8; len];
        if r.read_exact(&mut body).await.is_err() {
            let _ = events.send(Incoming::Closed("Discord cerró la conexión".into()));
            return;
        }
        let v: Value = serde_json::from_slice(&body).unwrap_or_default();
        match op {
            1 => {
                let waiter = v["nonce"].as_str().and_then(|n| pending.lock().unwrap().remove(n));
                match waiter {
                    Some(tx) => {
                        let _ = tx.send(v);
                    }
                    None => {
                        let _ = events.send(Incoming::Event(v));
                    }
                }
            }
            2 => {
                let why = v["message"].as_str().unwrap_or("Discord cerró la conexión").to_string();
                let _ = events.send(Incoming::Closed(why));
                return;
            }
            _ => {}
        }
    }
}

struct Conn {
    w: WriteHalf<Pipe>,
    pending: Pending,
    nonce: u64,
}

impl Conn {
    async fn request(&mut self, cmd: &str, args: Value, evt: Option<&str>, wait: Duration) -> Result<Value, String> {
        self.nonce += 1;
        let nonce = self.nonce.to_string();
        let (tx, rx) = oneshot::channel();
        self.pending.lock().unwrap().insert(nonce.clone(), tx);
        let mut msg = json!({ "cmd": cmd, "nonce": nonce, "args": args });
        if let Some(e) = evt {
            msg["evt"] = json!(e);
        }
        if let Err(e) = write_frame(&mut self.w, 1, &msg).await {
            self.pending.lock().unwrap().remove(&nonce);
            return Err(format!("se cortó la conexión con Discord ({e})"));
        }
        match tokio::time::timeout(wait, rx).await {
            Ok(Ok(v)) if v["evt"] == "ERROR" => Err(v["data"]["message"].as_str().unwrap_or("error de Discord").to_string()),
            Ok(Ok(v)) => Ok(v["data"].clone()),
            Ok(Err(_)) => Err("se cortó la conexión con Discord".into()),
            Err(_) => {
                self.pending.lock().unwrap().remove(&nonce);
                Err(format!("Discord no respondió ({cmd})"))
            }
        }
    }

    async fn req(&mut self, cmd: &str, args: Value) -> Result<Value, String> {
        self.request(cmd, args, None, Duration::from_secs(5)).await
    }

    async fn sub(&mut self, evt: &str, args: Value, on: bool) -> Result<Value, String> {
        self.request(if on { "SUBSCRIBE" } else { "UNSUBSCRIBE" }, args, Some(evt), Duration::from_secs(5)).await
    }
}

// ---------- estado que se manda al celular ----------

#[derive(Default)]
struct State {
    status: &'static str,
    msg: String,
    user: String,
    avatar: Option<String>,
    mute: bool,
    deaf: bool,
    voice: Option<Value>,
    voice_id: Option<String>,
    speaking: HashSet<String>,
    sharing: Option<bool>,
    share_name: Option<String>,
    can_share: bool,
    can_chat: bool,
    /// Ids que el celular puede pedir (solo los que listó el agente).
    guilds: HashSet<String>,
    channels: HashMap<String, (String, i64)>,
    chat: Option<(String, String, Vec<Value>)>,
    apps: Vec<(u32, String)>,
    /// App que se pidió compartir directo y cuándo: si Discord no empieza enseguida, es que no la
    /// reconoce como juego y abrió su selector.
    pending_share: Option<(String, Instant)>,
    /// Por nombre de app: true = Discord la comparte directo, false = pide elegir en la PC.
    share_direct: HashMap<String, bool>,
    last_sent: String,
}

/// Lo que sobrevive a una reconexión con Discord.
fn keep(st: &mut State) -> State {
    State { last_sent: std::mem::take(&mut st.last_sent), share_direct: std::mem::take(&mut st.share_direct), ..Default::default() }
}

fn avatar_url(user: &Value) -> Option<String> {
    let id = user["id"].as_str()?;
    let hash = user["avatar"].as_str()?;
    Some(format!("https://cdn.discordapp.com/avatars/{id}/{hash}.png?size=64"))
}

fn user_name(user: &Value, nick: Option<&str>) -> String {
    nick.filter(|n| !n.is_empty())
        .or(user["global_name"].as_str())
        .or(user["username"].as_str())
        .unwrap_or("?")
        .to_string()
}

impl State {
    fn msg(&self) -> String {
        let voice = self.voice.clone().map(|mut v| {
            if let Some(ms) = v["members"].as_array_mut() {
                for m in ms {
                    let sp = m["id"].as_str().is_some_and(|id| self.speaking.contains(id));
                    m["speaking"] = json!(sp);
                }
            }
            v
        });
        json!({
            "t": "discord", "status": self.status, "msg": self.msg,
            "user": self.user, "avatar": self.avatar,
            "mute": self.mute, "deaf": self.deaf, "voice": voice,
            "sharing": self.sharing, "share_name": self.share_name,
            "can_share": self.can_share, "can_chat": self.can_chat,
        })
        .to_string()
    }

    fn set(&mut self, status: &'static str, msg: impl Into<String>) {
        self.status = status;
        self.msg = msg.into();
    }

    /// Manda el estado si cambió (y lo deja para los celulares que conecten después).
    fn publish(&mut self, tx: &broadcast::Sender<String>, shared: &Mutex<Shared>) {
        let m = self.msg();
        if m != self.last_sent {
            shared.lock().unwrap().last_mod.insert("discord".into(), m.clone());
            let _ = tx.send(m.clone());
            self.last_sent = m;
        }
    }

    fn apply_voice_settings(&mut self, v: &Value) {
        if let Some(m) = v["mute"].as_bool() {
            self.mute = m;
        }
        if let Some(d) = v["deaf"].as_bool() {
            self.deaf = d;
        }
    }

    /// GET_SELECTED_VOICE_CHANNEL → canal actual con sus miembros.
    fn apply_selected(&mut self, sel: &Value) {
        if sel.is_null() || sel["id"].as_str().is_none() {
            self.voice = None;
            self.voice_id = None;
            self.speaking.clear();
            return;
        }
        let id = sel["id"].as_str().unwrap_or_default().to_string();
        let members: Vec<Value> = sel["voice_states"]
            .as_array()
            .into_iter()
            .flatten()
            .map(|s| {
                let u = &s["user"];
                let vs = &s["voice_state"];
                json!({
                    "id": u["id"], "name": user_name(u, s["nick"].as_str()), "avatar": avatar_url(u),
                    "mute": vs["self_mute"].as_bool().unwrap_or(false) || vs["mute"].as_bool().unwrap_or(false) || s["mute"].as_bool().unwrap_or(false),
                    "deaf": vs["self_deaf"].as_bool().unwrap_or(false) || vs["deaf"].as_bool().unwrap_or(false),
                })
            })
            .collect();
        let name = sel["name"].as_str().filter(|n| !n.is_empty()).unwrap_or(match sel["type"].as_i64() {
            Some(1) => "Llamada",
            Some(3) => "Llamada grupal",
            _ => "Canal de voz",
        });
        self.channels.insert(id.clone(), (name.to_string(), sel["type"].as_i64().unwrap_or(2)));
        self.voice = Some(json!({ "id": id, "name": name, "guild": sel["guild_id"], "members": members }));
        self.voice_id = Some(id);
    }
}

// ---------- tarea principal ----------

pub type Sender = mpsc::Sender<Value>;

pub fn spawn(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>) -> Sender {
    let (cmd_tx, cmd_rx) = mpsc::channel(32);
    tokio::spawn(run(tx, shared, cmd_rx));
    cmd_tx
}

fn watched(shared: &Mutex<Shared>) -> bool {
    crate::watching(shared, "discord")
}

async fn run(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>, mut cmds: mpsc::Receiver<Value>) {
    let mut st = State::default();
    // Después de un "no" (o de no contestar) en Discord no se vuelve a preguntar solo: hasta que se
    // toque "Reintentar" o cambie la configuración.
    let mut may_prompt = true;
    // Se cortó porque nadie miraba (no por un error): el celular sigue mostrando lo último y al volver
    // se reconecta sin pasar por "Conectando…" (el primer estado que se manda ya es el completo).
    let mut quiet = false;
    loop {
        // Esperar a que alguien mire.
        while !watched(&shared) {
            tokio::select! {
                c = cmds.recv() => match c {
                    Some(c) if c["cmd"] == "retry" || c["cmd"] == "config" => may_prompt = true,
                    Some(_) => {}
                    None => return,
                },
                _ = tokio::time::sleep(Duration::from_secs(1)) => {}
            }
        }
        let Some(cfg) = load_config() else {
            st.set("no_config", "Falta configurar la aplicación de Discord en el panel de la PC (client id y secret).");
            st.publish(&tx, &shared);
            wait_or_cmd(&mut cmds, &mut may_prompt, Duration::from_secs(5)).await;
            continue;
        };
        let Some(pipe) = open_pipe().await else {
            st = keep(&mut st);
            st.set("not_running", "Discord no está abierto en la PC.");
            st.publish(&tx, &shared);
            wait_or_cmd(&mut cmds, &mut may_prompt, Duration::from_secs(5)).await;
            continue;
        };
        if !quiet {
            st.set("connecting", "Conectando con Discord…");
            st.publish(&tx, &shared);
        }
        quiet = false;
        let res = session(pipe, &cfg, &mut st, &tx, &shared, &mut cmds, &mut may_prompt).await;
        let was_ready = st.status == "ready";
        // Lo de los chats no sobrevive a la conexión.
        st = keep(&mut st);
        match res {
            Ok(()) if was_ready && !watched(&shared) => {
                quiet = true;
                continue;
            }
            Ok(()) => st.set("idle", ""),
            Err(e) => {
                println!("Discord: {e}");
                st.set("error", e);
            }
        }
        st.publish(&tx, &shared);
        wait_or_cmd(&mut cmds, &mut may_prompt, Duration::from_secs(3)).await;
    }
}

async fn wait_or_cmd(cmds: &mut mpsc::Receiver<Value>, may_prompt: &mut bool, d: Duration) {
    let until = tokio::time::Instant::now() + d;
    loop {
        tokio::select! {
            c = cmds.recv() => match c {
                Some(c) if c["cmd"] == "retry" || c["cmd"] == "config" => { *may_prompt = true; return; }
                Some(_) => {}
                None => return,
            },
            _ = tokio::time::sleep_until(until) => return,
        }
    }
}

async fn session(
    pipe: Pipe,
    cfg: &Config,
    st: &mut State,
    tx: &broadcast::Sender<String>,
    shared: &Mutex<Shared>,
    cmds: &mut mpsc::Receiver<Value>,
    may_prompt: &mut bool,
) -> Result<(), String> {
    let (r, w) = tokio::io::split(pipe);
    let pending: Pending = Arc::new(Mutex::new(HashMap::new()));
    let (ev_tx, mut events) = mpsc::unbounded_channel();
    let reader = tokio::spawn(read_loop(r, pending.clone(), ev_tx));
    let mut c = Conn { w, pending, nonce: 0 };
    let res = session_inner(&mut c, &mut events, cfg, st, tx, shared, cmds, may_prompt).await;
    reader.abort();
    res
}

#[allow(clippy::too_many_arguments)]
async fn session_inner(
    c: &mut Conn,
    events: &mut mpsc::UnboundedReceiver<Incoming>,
    cfg: &Config,
    st: &mut State,
    tx: &broadcast::Sender<String>,
    shared: &Mutex<Shared>,
    cmds: &mut mpsc::Receiver<Value>,
    may_prompt: &mut bool,
) -> Result<(), String> {
    // Saludo: Discord contesta READY (o cierra si el client id no sirve).
    write_frame(&mut c.w, 0, &json!({ "v": 1, "client_id": cfg.client_id })).await.map_err(|e| e.to_string())?;
    match tokio::time::timeout(Duration::from_secs(5), events.recv()).await {
        Ok(Some(Incoming::Event(v))) if v["evt"] == "READY" => {}
        Ok(Some(Incoming::Closed(why))) => return Err(format!("Discord rechazó la aplicación: {why}")),
        _ => return Err("Discord no respondió".into()),
    }

    // Login: el token guardado (renovado si vence) o pedir permiso en Discord.
    let mut auth: Option<Value> = None;
    if let Some(mut t) = load_tokens(&cfg.client_id).filter(|t| SCOPES.iter().all(|s| t.scope.split(' ').any(|x| x == *s))) {
        if t.expires < now() + 300 {
            let (cfg2, refresh) = (cfg.clone(), t.refresh.clone());
            match tokio::task::spawn_blocking(move || exchange(&cfg2, &[("grant_type", "refresh_token"), ("refresh_token", &refresh)])).await {
                Ok(Ok(n)) => {
                    save_tokens(&n);
                    t = n;
                }
                _ => forget_tokens(),
            }
        }
        if let Ok(a) = c.req("AUTHENTICATE", json!({ "access_token": t.access })).await {
            auth = Some(a);
        }
    }
    if auth.is_none() {
        if !*may_prompt {
            return Err("Discord no autorizó a Deckito. Tocá Reintentar para que pregunte de nuevo.".into());
        }
        st.set("authorize", "Aceptá a Deckito en la ventana de Discord de la PC.");
        st.publish(tx, shared);
        let granted = c
            .request("AUTHORIZE", json!({ "client_id": cfg.client_id, "scopes": SCOPES, "response_type": "code" }), None, Duration::from_secs(120))
            .await;
        let code = match granted {
            Ok(g) => g["code"].as_str().unwrap_or_default().to_string(),
            Err(e) => {
                *may_prompt = false;
                return Err(format!("No se autorizó en Discord ({e}). Tocá Reintentar para que pregunte de nuevo."));
            }
        };
        let cfg2 = cfg.clone();
        let t = tokio::task::spawn_blocking(move || exchange(&cfg2, &[("grant_type", "authorization_code"), ("code", &code), ("redirect_uri", REDIRECT)]))
            .await
            .map_err(|e| e.to_string())?
            .inspect_err(|_| *may_prompt = false)?;
        let a = c.req("AUTHENTICATE", json!({ "access_token": t.access })).await?;
        save_tokens(&t);
        auth = Some(a);
    }
    let auth = auth.unwrap_or_default();
    let granted: HashSet<String> = auth["scopes"].as_array().into_iter().flatten().filter_map(|s| s.as_str().map(String::from)).collect();
    st.user = user_name(&auth["user"], None);
    st.avatar = avatar_url(&auth["user"]);
    st.can_share = granted.contains("rpc.screenshare.write");
    st.can_chat = granted.contains("messages.read");
    println!("Discord: conectado como {}", st.user);

    // Lo que avisa Discord solo.
    let _ = c.sub("VOICE_SETTINGS_UPDATE", json!({}), true).await;
    let _ = c.sub("VOICE_CHANNEL_SELECT", json!({}), true).await;
    if st.can_share && c.sub("SCREENSHARE_STATE_UPDATE", json!({}), true).await.is_err() {
        st.can_share = false;
    }
    if let Ok(vs) = c.req("GET_VOICE_SETTINGS", json!({})).await {
        st.apply_voice_settings(&vs);
    }
    send_guilds(c, st, tx, shared).await;
    let mut following: Option<String> = None;
    refresh_voice(c, st, &mut following).await;
    st.set("ready", "");
    st.publish(tx, shared);

    let mut last_watch = Instant::now();
    let mut dirty = false;
    let mut last_refresh = Instant::now();
    let mut tick = tokio::time::interval(Duration::from_millis(700));
    loop {
        tokio::select! {
            e = events.recv() => match e {
                Some(Incoming::Event(v)) => on_event(&v, st, tx, &mut dirty),
                Some(Incoming::Closed(why)) => return Err(why),
                None => return Err("se cortó la conexión con Discord".into()),
            },
            cmd = cmds.recv() => match cmd {
                Some(cmd) => {
                    if cmd["cmd"] == "config" {
                        return Ok(()); // cambió la aplicación: reconectar con la nueva
                    }
                    if let Err(e) = on_cmd(&cmd, c, st, tx, shared, &mut following).await {
                        let _ = tx.send(json!({ "t": "discord_error", "msg": e }).to_string());
                    }
                }
                None => return Ok(()),
            },
            _ = tick.tick() => {
                if watched(shared) {
                    last_watch = Instant::now();
                } else if last_watch.elapsed() > LINGER {
                    return Ok(());
                }
                // Cambios de quién está en el canal: se relee el canal (como mucho cada 0,7 s), y cada 15 s por las dudas.
                // Se pidió compartir una app y Discord no empezó: no la toma como juego y abrió su
                // selector. Traerlo adelante y avisar (y recordarlo para la lista).
                if let Some((name, at)) = st.pending_share.clone() {
                    if st.sharing == Some(true) {
                        st.pending_share = None;
                    } else if at.elapsed() > SHARE_WAIT {
                        st.pending_share = None;
                        st.share_direct.insert(name.clone(), false);
                        show_discord();
                        let _ = tx.send(json!({ "t": "discord_error", "msg": format!(
                            "Discord solo comparte directo los juegos que reconoce. Elegí «{name}» o la pantalla en el selector que se abrió en la PC."
                        ) }).to_string());
                        send_apps(st, tx);
                    }
                }
                if dirty || last_refresh.elapsed() > Duration::from_secs(15) {
                    dirty = false;
                    last_refresh = Instant::now();
                    refresh_voice(c, st, &mut following).await;
                }
            },
        }
        st.publish(tx, shared);
    }
}

fn on_event(v: &Value, st: &mut State, tx: &broadcast::Sender<String>, dirty: &mut bool) {
    let d = &v["data"];
    match v["evt"].as_str().unwrap_or_default() {
        "VOICE_SETTINGS_UPDATE" => st.apply_voice_settings(d),
        "VOICE_CHANNEL_SELECT" | "VOICE_STATE_CREATE" | "VOICE_STATE_UPDATE" | "VOICE_STATE_DELETE" => *dirty = true,
        "SPEAKING_START" => {
            if let Some(id) = d["user_id"].as_str() {
                st.speaking.insert(id.to_string());
            }
        }
        "SPEAKING_STOP" => {
            if let Some(id) = d["user_id"].as_str() {
                st.speaking.remove(id);
            }
        }
        "SCREENSHARE_STATE_UPDATE" => {
            let active = d["active"].as_bool();
            st.sharing = active;
            if active == Some(true) {
                if let Some((name, _)) = st.pending_share.take() {
                    st.share_direct.insert(name, true);
                }
            }
            st.share_name = if active == Some(true) {
                d["application"]["name"].as_str().map(String::from).or_else(|| {
                    let pid = d["pid"].as_u64()? as u32;
                    st.apps.iter().find(|(p, _)| *p == pid).map(|(_, n)| n.clone())
                })
            } else {
                None
            };
        }
        "MESSAGE_CREATE" => {
            let ch = d["channel_id"].as_str().unwrap_or_default();
            if let Some((id, name, msgs)) = &mut st.chat {
                if id == ch {
                    msgs.push(message(&d["message"]));
                    if msgs.len() > CHAT_MAX {
                        msgs.remove(0);
                    }
                    let _ = tx.send(json!({ "t": "discord_chat", "channel": id, "name": name, "messages": msgs }).to_string());
                }
            }
        }
        _ => {}
    }
}

/// Relee el canal de voz actual y sigue sus eventos (quién habla, quién entra o sale).
async fn refresh_voice(c: &mut Conn, st: &mut State, following: &mut Option<String>) {
    let Ok(sel) = c.req("GET_SELECTED_VOICE_CHANNEL", json!({})).await else { return };
    st.apply_selected(&sel);
    if *following != st.voice_id {
        const EVTS: &[&str] = &["SPEAKING_START", "SPEAKING_STOP", "VOICE_STATE_CREATE", "VOICE_STATE_UPDATE", "VOICE_STATE_DELETE"];
        if let Some(old) = following.take() {
            for e in EVTS {
                let _ = c.sub(e, json!({ "channel_id": old }), false).await;
            }
        }
        st.speaking.clear();
        if let Some(new) = st.voice_id.clone() {
            for e in EVTS {
                let _ = c.sub(e, json!({ "channel_id": new }), true).await;
            }
            *following = Some(new);
        }
    }
}

async fn send_guilds(c: &mut Conn, st: &mut State, tx: &broadcast::Sender<String>, shared: &Mutex<Shared>) {
    let Ok(g) = c.req("GET_GUILDS", json!({})).await else { return };
    let guilds: Vec<Value> = g["guilds"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|g| Some(json!({ "id": g["id"].as_str()?, "name": g["name"], "icon": g["icon_url"] })))
        .collect();
    st.guilds = guilds.iter().filter_map(|g| g["id"].as_str().map(String::from)).collect();
    let m = json!({ "t": "discord_guilds", "guilds": guilds }).to_string();
    shared.lock().unwrap().last_mod.insert("discord_guilds".into(), m.clone());
    let _ = tx.send(m);
}

fn message(m: &Value) -> Value {
    let a = &m["author"];
    let mut text = m["content"].as_str().unwrap_or_default().to_string();
    if text.chars().count() > 600 {
        text = text.chars().take(600).collect::<String>() + "…";
    }
    let files = m["attachments"].as_array().map_or(0, |a| a.len());
    let embeds = m["embeds"].as_array().map_or(0, |a| a.len());
    if text.is_empty() && files > 0 {
        text = format!("📎 {files} archivo{}", if files > 1 { "s" } else { "" });
    } else if text.is_empty() && embeds > 0 {
        text = "🔗 enlace".into();
    }
    json!({
        "id": m["id"], "author": user_name(a, m["nick"].as_str()), "avatar": avatar_url(a),
        "color": m["author_color"], "text": text,
        "ts": m["timestamp"].as_str().and_then(crate::curl::iso_to_unix),
    })
}

async fn on_cmd(
    cmd: &Value,
    c: &mut Conn,
    st: &mut State,
    tx: &broadcast::Sender<String>,
    shared: &Mutex<Shared>,
    following: &mut Option<String>,
) -> Result<(), String> {
    let id = cmd["id"].as_str().unwrap_or_default().to_string();
    match cmd["cmd"].as_str().unwrap_or_default() {
        "mute" => {
            let r = c.req("SET_VOICE_SETTINGS", json!({ "mute": !st.mute })).await?;
            st.apply_voice_settings(&r);
        }
        "deaf" => {
            let r = c.req("SET_VOICE_SETTINGS", json!({ "deaf": !st.deaf })).await?;
            st.apply_voice_settings(&r);
        }
        "leave" => {
            c.req("SELECT_VOICE_CHANNEL", json!({ "channel_id": null })).await?;
            refresh_voice(c, st, following).await;
        }
        "join" => {
            if !st.channels.contains_key(&id) {
                return Err("Ese canal no está en la lista".into());
            }
            c.request("SELECT_VOICE_CHANNEL", json!({ "channel_id": id, "force": true }), None, Duration::from_secs(10)).await?;
            refresh_voice(c, st, following).await;
        }
        "guilds" => send_guilds(c, st, tx, shared).await,
        "channels" => {
            if !st.guilds.contains(&id) {
                return Err("Ese servidor no está en la lista".into());
            }
            let r = c.req("GET_CHANNELS", json!({ "guild_id": id })).await?;
            let mut list = Vec::new();
            for ch in r["channels"].as_array().into_iter().flatten() {
                let (Some(cid), Some(kind)) = (ch["id"].as_str(), ch["type"].as_i64()) else { continue };
                // 0 texto, 5 anuncios, 2 voz, 13 escenario.
                if ![0, 2, 5, 13].contains(&kind) {
                    continue;
                }
                let name = ch["name"].as_str().unwrap_or("?").to_string();
                st.channels.insert(cid.to_string(), (name.clone(), kind));
                list.push(json!({ "id": cid, "name": name, "voice": kind == 2 || kind == 13 }));
            }
            let _ = tx.send(json!({ "t": "discord_channels", "guild": id, "channels": list }).to_string());
        }
        "chat" => {
            if !st.can_chat {
                return Err("Discord no le dio permiso a Deckito para leer mensajes".into());
            }
            let Some((name, _)) = st.channels.get(&id).cloned() else {
                return Err("Ese canal no está en la lista".into());
            };
            let r = c.req("GET_CHANNEL", json!({ "channel_id": id })).await?;
            let mut msgs: Vec<Value> = r["messages"].as_array().into_iter().flatten().map(message).collect();
            if msgs.len() > CHAT_MAX {
                msgs.drain(..msgs.len() - CHAT_MAX);
            }
            // Seguir los mensajes nuevos de este canal (y dejar el anterior).
            if let Some((old, _, _)) = st.chat.take() {
                if old != id {
                    let _ = c.sub("MESSAGE_CREATE", json!({ "channel_id": old }), false).await;
                }
            }
            let _ = c.sub("MESSAGE_CREATE", json!({ "channel_id": id }), true).await;
            let _ = tx.send(json!({ "t": "discord_chat", "channel": id, "name": name, "messages": msgs }).to_string());
            st.chat = Some((id, name, msgs));
        }
        "chat_close" => {
            if let Some((old, _, _)) = st.chat.take() {
                let _ = c.sub("MESSAGE_CREATE", json!({ "channel_id": old }), false).await;
            }
        }
        "open" => {
            let Some((_, kind)) = st.channels.get(&id).cloned() else {
                return Err("Ese canal no está en la lista".into());
            };
            if kind == 0 || kind == 5 {
                c.req("SELECT_TEXT_CHANNEL", json!({ "channel_id": id })).await?;
            }
            show_discord();
        }
        "apps" => {
            st.apps = tokio::task::spawn_blocking(windows_apps).await.unwrap_or_default();
            send_apps(st, tx);
        }
        "share" | "share_app" | "share_stop" => {
            if !st.can_share {
                return Err("Discord no le dio permiso a Deckito para compartir pantalla".into());
            }
            let action = cmd["cmd"].as_str().unwrap_or_default();
            // Es el mismo comando para empezar y terminar: solo se manda si se sabe cuál de los dos hace.
            match (action, st.sharing) {
                (_, None) => return Err("Discord todavía no avisó si estás compartiendo".into()),
                ("share_stop", Some(false)) => return Ok(()),
                ("share" | "share_app", Some(true)) => return Err("Ya estás compartiendo".into()),
                ("share" | "share_app", _) if st.voice_id.is_none() => return Err("Primero entrá a un canal de voz".into()),
                _ => {}
            }
            let args = if action == "share_app" {
                let pid = cmd["pid"].as_u64().unwrap_or(0) as u32;
                let Some((_, name)) = st.apps.iter().find(|(p, _)| *p == pid) else {
                    return Err("Esa app ya no está en la lista".into());
                };
                st.pending_share = Some((name.clone(), Instant::now()));
                json!({ "pid": pid })
            } else {
                json!({})
            };
            if let Err(e) = c.request("TOGGLE_SCREENSHARE", args, None, Duration::from_secs(10)).await {
                st.pending_share = None;
                return Err(e);
            }
            if action == "share" {
                // El selector de Discord aparece dentro de su ventana: traerla adelante.
                show_discord();
            }
            if action == "share_stop" {
                st.sharing = None;
            }
        }
        _ => {}
    }
    Ok(())
}

/// Programas para compartir, con lo que ya se sabe de cada uno: `direct` true = Discord lo
/// comparte directo (juego), false = abre el selector en la PC, null = no se probó.
fn send_apps(st: &State, tx: &broadcast::Sender<String>) {
    let list: Vec<Value> = st
        .apps
        .iter()
        .map(|(pid, name)| json!({ "pid": pid, "name": name, "direct": st.share_direct.get(name) }))
        .collect();
    let _ = tx.send(json!({ "t": "discord_apps", "apps": list }).to_string());
}

/// Trae la ventana de Discord adelante: su `Update.exe --processStart` muestra la que ya está abierta.
fn show_discord() {
    let Some(base) = std::env::var_os("LOCALAPPDATA").map(std::path::PathBuf::from) else { return };
    for (folder, exe) in [("Discord", "Discord.exe"), ("DiscordPTB", "DiscordPTB.exe"), ("DiscordCanary", "DiscordCanary.exe")] {
        let update = base.join(folder).join("Update.exe");
        if !update.exists() {
            continue;
        }
        let mut cmd = std::process::Command::new(update);
        cmd.args(["--processStart", exe]);
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        if let Ok(mut child) = cmd.spawn() {
            // Termina enseguida; se espera en otro hilo para no dejar un zombi.
            std::thread::spawn(move || {
                let _ = child.wait();
            });
            return;
        }
    }
}

/// Programas con una ventana visible (por nombre, sin títulos de ventana), para compartirlos.
fn windows_apps() -> Vec<(u32, String)> {
    #[cfg(windows)]
    {
        use windows::core::BOOL;
        use windows::Win32::Foundation::{HWND, LPARAM};
        use windows::Win32::UI::WindowsAndMessaging::{
            EnumWindows, GetWindow, GetWindowTextLengthW, GetWindowThreadProcessId, IsWindowVisible, GW_OWNER,
        };
        unsafe extern "system" fn each(hwnd: HWND, lp: LPARAM) -> BOOL {
            let pids = &mut *(lp.0 as *mut HashSet<u32>);
            if IsWindowVisible(hwnd).as_bool() && GetWindowTextLengthW(hwnd) > 0 && GetWindow(hwnd, GW_OWNER).is_err() {
                let mut pid = 0u32;
                GetWindowThreadProcessId(hwnd, Some(&mut pid));
                if pid != 0 {
                    pids.insert(pid);
                }
            }
            BOOL(1)
        }
        let mut pids: HashSet<u32> = HashSet::new();
        unsafe {
            let _ = EnumWindows(Some(each), LPARAM(&mut pids as *mut _ as isize));
        }
        let me = std::process::id();
        let list: Vec<sysinfo::Pid> = pids.iter().filter(|p| **p != me).map(|p| sysinfo::Pid::from_u32(*p)).collect();
        let mut sys = sysinfo::System::new();
        sys.refresh_processes_specifics(sysinfo::ProcessesToUpdate::Some(&list), true, sysinfo::ProcessRefreshKind::nothing());
        const SKIP: &[&str] = &[
            "discord.exe", "discordptb.exe", "discordcanary.exe", "explorer.exe", "textinputhost.exe",
            "shellexperiencehost.exe", "searchhost.exe", "startmenuexperiencehost.exe", "lockapp.exe",
            "applicationframehost.exe", "systemsettings.exe", "deckito.exe",
        ];
        let mut out: Vec<(u32, String)> = sys
            .processes()
            .values()
            .filter_map(|p| {
                let exe = p.name().to_string_lossy().into_owned();
                if SKIP.contains(&exe.to_ascii_lowercase().as_str()) {
                    return None;
                }
                let name = exe.strip_suffix(".exe").or(exe.strip_suffix(".EXE")).unwrap_or(&exe).to_string();
                Some((p.pid().as_u32(), name))
            })
            .collect();
        out.sort_by(|a, b| a.1.to_lowercase().cmp(&b.1.to_lowercase()).then(a.0.cmp(&b.0)));
        out.truncate(30);
        out
    }
    #[cfg(not(windows))]
    Vec::new()
}
