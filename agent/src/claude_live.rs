//! Sesiones de Claude Code en el celular (widget "claude_sessions"): qué sesiones hay, qué está
//! haciendo cada una, aprobar/denegar permisos y dejarle un mensaje en cola.
//!
//! Funciona con los hooks de Claude Code (corren igual en la terminal, VS Code y la app de
//! escritorio). En `~/.claude/settings.json` se agregan hooks que corren `deckito.exe --claude-hook`:
//! ese modo lee el JSON del evento por stdin, lo pasa al agente (`POST /api/claude/hook`) y escribe
//! lo que contesta (si contesta algo). Si el agente no está andando, termina en el acto sin decir
//! nada y Claude sigue como siempre. Se instalan y se sacan desde el panel; los nuestros se
//! reconocen por `--claude-hook` (los de otros programas no se tocan).
//!
//! - **Permisos** (`PermissionRequest`): si algún celular está conectado (pide `claude_perm` en su
//!   watch, también con la pantalla atenuada), se le manda el pedido y se espera hasta 2 min la
//!   respuesta. Mientras tanto Claude no muestra su cuadro en la PC. Sin celular, sin respuesta o si
//!   el celular se desconecta, no se contesta nada y aparece el cuadro de siempre en la PC.
//! - **Mensajes en cola** (`Stop`): los hooks no pueden escribir en una sesión que está esperando.
//!   El mensaje queda en cola y se entrega cuando Claude termina el turno que está haciendo: el hook
//!   `Stop` contesta `{"decision":"block","reason":…}` y Claude sigue con ese pedido.
//! - El resto de los eventos (inicio, mensaje, herramienta usada, aviso, fin) solo actualizan el
//!   estado; son `async` (no frenan a Claude).
//!
//! Todo en memoria: al reiniciar el agente, las sesiones aparecen de nuevo con su próximo evento.

use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::path::PathBuf;
use std::sync::{LazyLock, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};
use tokio::sync::{broadcast, oneshot};

use crate::Shared;

/// Cuánto se espera la respuesta del celular a un pedido de permiso.
const PERM_WAIT: Duration = Duration::from_secs(120);
/// Timeout del hook de permisos en Claude Code (un poco más que la espera).
const PERM_HOOK_TIMEOUT: u64 = 150;
/// Sesiones sin eventos por más de esto se olvidan.
const FORGET_SECS: u64 = 24 * 3600;
const MAX_SESSIONS: usize = 20;
const MAX_TEXT: usize = 2000;
const MAX_MSG: usize = 4000;

#[derive(Clone, Default)]
struct Session {
    id: String,
    cwd: String,
    title: Option<String>,
    /// working | permission | waiting | new
    status: &'static str,
    /// Última respuesta de Claude.
    last: Option<String>,
    /// Último pedido del usuario.
    prompt: Option<String>,
    /// Última herramienta que usó.
    tool: Option<String>,
    /// Mensaje del celular esperando que termine el turno.
    queued: Option<String>,
    at: u64,
}

struct Perm {
    id: u64,
    session: String,
    tool: String,
    detail: String,
    at: u64,
    answer: Option<oneshot::Sender<bool>>,
}

#[derive(Default)]
struct Live {
    sessions: HashMap<String, Session>,
    perms: Vec<Perm>,
    next_id: u64,
}

static LIVE: LazyLock<Mutex<Live>> = LazyLock::new(|| Mutex::new(Live::default()));

fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs()
}

fn clip(s: &str, max: usize) -> String {
    let s = s.trim();
    if s.chars().count() > max {
        s.chars().take(max).collect::<String>() + "…"
    } else {
        s.to_string()
    }
}

fn project(cwd: &str) -> String {
    cwd.trim_end_matches(['\\', '/']).rsplit(['\\', '/']).next().unwrap_or(cwd).to_string()
}

/// Lo que se muestra del pedido: el comando, el archivo, la página… o el JSON recortado.
fn perm_detail(tool: &str, input: &Value) -> String {
    let s = |k: &str| input[k].as_str().map(str::to_string);
    let d = match tool {
        "Bash" | "PowerShell" => s("command"),
        "Edit" | "Write" | "Read" | "NotebookEdit" | "MultiEdit" => s("file_path").or_else(|| s("notebook_path")),
        "WebFetch" => s("url"),
        "WebSearch" => s("query"),
        "Glob" | "Grep" => s("pattern"),
        _ => None,
    };
    clip(&d.unwrap_or_else(|| input.to_string()), 400)
}

fn msg(l: &Live) -> String {
    let mut ss: Vec<&Session> = l.sessions.values().collect();
    ss.sort_by(|a, b| b.at.cmp(&a.at));
    let sessions: Vec<Value> = ss
        .iter()
        .map(|s| {
            json!({ "id": s.id, "project": project(&s.cwd), "cwd": s.cwd, "title": s.title, "status": s.status,
                    "last": s.last, "prompt": s.prompt, "tool": s.tool, "queued": s.queued, "at": s.at })
        })
        .collect();
    let perms: Vec<Value> = l
        .perms
        .iter()
        .map(|p| {
            let s = l.sessions.get(&p.session);
            json!({ "id": p.id, "session": p.session, "project": s.map(|s| project(&s.cwd)), "tool": p.tool,
                    "detail": p.detail, "at": p.at })
        })
        .collect();
    json!({ "t": "claude_live", "sessions": sessions, "perms": perms }).to_string()
}

fn publish(l: &mut Live, shared: &Mutex<Shared>, tx: &broadcast::Sender<String>) {
    let cutoff = now().saturating_sub(FORGET_SECS);
    l.sessions.retain(|_, s| s.at >= cutoff);
    while l.sessions.len() > MAX_SESSIONS {
        let Some(old) = l.sessions.values().min_by_key(|s| s.at).map(|s| s.id.clone()) else { break };
        l.sessions.remove(&old);
    }
    let m = msg(l);
    shared.lock().unwrap().last_mod.insert("claude_live".into(), m.clone());
    let _ = tx.send(m);
}

fn session<'a>(l: &'a mut Live, v: &Value) -> Option<&'a mut Session> {
    let id = v["session_id"].as_str().filter(|s| !s.is_empty() && s.len() <= 128)?.to_string();
    let s = l.sessions.entry(id.clone()).or_insert_with(|| Session { id, status: "new", ..Default::default() });
    if let Some(cwd) = v["cwd"].as_str() {
        s.cwd = clip(cwd, 300);
    }
    if let Some(t) = v["session_title"].as_str().filter(|t| !t.is_empty()) {
        s.title = Some(clip(t, 120));
    }
    s.at = now();
    Some(s)
}

/// Evento de un hook. Devuelve lo que el hook tiene que escribir en stdout (vacío = nada).
pub async fn on_hook(v: Value, shared: &Mutex<Shared>, tx: &broadcast::Sender<String>) -> String {
    let event = v["hook_event_name"].as_str().unwrap_or_default().to_string();
    if event == "PermissionRequest" {
        return permission(v, shared, tx).await;
    }
    let mut l = LIVE.lock().unwrap();
    let mut out = String::new();
    match event.as_str() {
        "SessionEnd" => {
            if let Some(id) = v["session_id"].as_str() {
                l.sessions.remove(id);
            }
        }
        _ => {
            let Some(s) = session(&mut l, &v) else { return out };
            match event.as_str() {
                "SessionStart" => {}
                "UserPromptSubmit" => {
                    s.status = "working";
                    s.prompt = v["prompt"].as_str().map(|p| clip(p, MAX_TEXT));
                }
                "PostToolUse" => {
                    s.status = "working";
                    s.tool = v["tool_name"].as_str().map(str::to_string);
                }
                "Notification" => {
                    if v["notification_type"] == "idle_prompt" {
                        s.status = "waiting";
                    }
                }
                "Stop" => {
                    if let Some(m) = v["last_assistant_message"].as_str() {
                        s.last = Some(clip(m, MAX_TEXT));
                    }
                    if let Some(q) = s.queued.take() {
                        // Mensaje en cola: Claude sigue con él en vez de quedarse esperando.
                        s.status = "working";
                        s.prompt = Some(clip(&q, MAX_TEXT));
                        out = json!({ "decision": "block", "reason": format!("Mensaje del usuario, enviado desde el celular (Deckito):\n\n{q}") }).to_string();
                    } else {
                        s.status = "waiting";
                    }
                }
                _ => {}
            }
        }
    }
    publish(&mut l, shared, tx);
    out
}

async fn permission(v: Value, shared: &Mutex<Shared>, tx: &broadcast::Sender<String>) -> String {
    // Sin un celular conectado no se espera: el cuadro de siempre en la PC.
    if !crate::watching(shared, "claude_perm") {
        let mut l = LIVE.lock().unwrap();
        if let Some(s) = session(&mut l, &v) {
            s.status = "permission";
        }
        publish(&mut l, shared, tx);
        return String::new();
    }
    let tool = v["tool_name"].as_str().unwrap_or("?").to_string();
    let (atx, mut arx) = oneshot::channel();
    let id = {
        let mut l = LIVE.lock().unwrap();
        let Some(s) = session(&mut l, &v) else { return String::new() };
        s.status = "permission";
        let sid = s.id.clone();
        l.next_id += 1;
        let id = l.next_id;
        let detail = perm_detail(&tool, &v["tool_input"]);
        l.perms.push(Perm { id, session: sid, tool: tool.clone(), detail, at: now(), answer: Some(atx) });
        publish(&mut l, shared, tx);
        id
    };
    // Se espera la respuesta; si el celular deja de estar conectado más de 10 s, se larga.
    let deadline = tokio::time::Instant::now() + PERM_WAIT;
    let mut gone = 0;
    let answer = loop {
        tokio::select! {
            a = &mut arx => break a.ok(),
            _ = tokio::time::sleep(Duration::from_secs(1)) => {
                gone = if crate::watching(shared, "claude_perm") { 0 } else { gone + 1 };
                if gone > 10 || tokio::time::Instant::now() >= deadline {
                    break None;
                }
            }
        }
    };
    let mut l = LIVE.lock().unwrap();
    let sid = l.perms.iter().find(|p| p.id == id).map(|p| p.session.clone());
    l.perms.retain(|p| p.id != id);
    if let Some(s) = sid.and_then(|sid| l.sessions.get_mut(&sid)) {
        // Sin respuesta: queda pidiendo permiso en la PC.
        if answer.is_some() {
            s.status = "working";
        }
    }
    publish(&mut l, shared, tx);
    match answer {
        Some(true) => json!({ "hookSpecificOutput": { "hookEventName": "PermissionRequest", "decision": { "behavior": "allow" } } }).to_string(),
        Some(false) => json!({ "hookSpecificOutput": { "hookEventName": "PermissionRequest",
            "decision": { "behavior": "deny", "message": "El usuario lo denegó desde el celular (Deckito)." } } })
        .to_string(),
        None => String::new(),
    }
}

/// Mensajes del celular: `claude_perm {id, allow}`, `claude_msg {session, text}`, `claude_msg_cancel {session}`.
pub fn on_phone(t: &str, v: &Value, shared: &Mutex<Shared>, tx: &broadcast::Sender<String>) {
    let mut l = LIVE.lock().unwrap();
    match t {
        "claude_perm" => {
            let Some(id) = v["id"].as_u64() else { return };
            let allow = v["allow"].as_bool().unwrap_or(false);
            if let Some(a) = l.perms.iter_mut().find(|p| p.id == id).and_then(|p| p.answer.take()) {
                let _ = a.send(allow);
            }
            return; // `permission` publica al terminar
        }
        "claude_msg" => {
            let (Some(id), Some(text)) = (v["session"].as_str(), v["text"].as_str()) else { return };
            let text = text.trim();
            if text.is_empty() {
                return;
            }
            let Some(s) = l.sessions.get_mut(id) else { return };
            s.queued = Some(match s.queued.take() {
                Some(old) => clip(&format!("{old}\n\n{text}"), MAX_MSG),
                None => clip(text, MAX_MSG),
            });
        }
        "claude_msg_cancel" => {
            let Some(s) = v["session"].as_str().and_then(|id| l.sessions.get_mut(id)) else { return };
            s.queued = None;
        }
        _ => return,
    }
    publish(&mut l, shared, tx);
}

// ---------- el hook (lo corre Claude Code) ----------

/// `deckito --claude-hook`: stdin → agente → stdout. Si el agente no está, no hace nada.
pub fn hook_main(port: u16) {
    let mut input = String::new();
    let _ = std::io::stdin().take(1024 * 1024).read_to_string(&mut input);
    let perm = input.contains("\"PermissionRequest\"");
    let wait = if perm { Duration::from_secs(PERM_HOOK_TIMEOUT - 5) } else { Duration::from_secs(3) };
    if let Ok(body) = post(port, &input, wait) {
        if !body.trim().is_empty() {
            let mut out = std::io::stdout();
            let _ = out.write_all(body.as_bytes());
            let _ = out.flush();
        }
    }
}

fn post(port: u16, body: &str, wait: Duration) -> std::io::Result<String> {
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let mut s = TcpStream::connect_timeout(&addr, Duration::from_millis(300))?;
    s.set_write_timeout(Some(Duration::from_secs(2)))?;
    s.set_read_timeout(Some(wait))?;
    write!(
        s,
        "POST /api/claude/hook HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        body.len(),
        body
    )?;
    let mut resp = Vec::new();
    s.take(1024 * 1024).read_to_end(&mut resp)?;
    let resp = String::from_utf8_lossy(&resp);
    let (head, body) = resp.split_once("\r\n\r\n").unwrap_or((&resp, ""));
    if !head.starts_with("HTTP/1.1 200") {
        return Ok(String::new());
    }
    Ok(body.to_string())
}

// ---------- instalar / sacar los hooks ----------

fn settings_path() -> Option<PathBuf> {
    let dir = match std::env::var_os("CLAUDE_CONFIG_DIR") {
        Some(d) => PathBuf::from(d),
        None => PathBuf::from(std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME"))?).join(".claude"),
    };
    Some(dir.join("settings.json"))
}

fn ours(group: &Value) -> bool {
    group["hooks"].as_array().is_some_and(|hs| !hs.is_empty() && hs.iter().all(|h| h["command"].as_str().is_some_and(|c| c.contains("--claude-hook"))))
}

fn read_settings() -> Result<Value, String> {
    let p = settings_path().ok_or("no encuentro la carpeta del usuario")?;
    match std::fs::read_to_string(&p) {
        Ok(s) if s.trim().is_empty() => Ok(json!({})),
        Ok(s) => serde_json::from_str(&s).map_err(|e| format!("~/.claude/settings.json no es JSON válido: {e}")),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(json!({})),
        Err(e) => Err(e.to_string()),
    }
}

/// ¿Están instalados nuestros hooks?
pub fn installed() -> bool {
    read_settings().is_ok_and(|v| v["hooks"].as_object().is_some_and(|h| h.values().filter_map(Value::as_array).flatten().any(ours)))
}

/// Pone (o saca) nuestros hooks en `~/.claude/settings.json` sin tocar lo demás.
pub fn set_installed(on: bool) -> Result<(), String> {
    let mut v = read_settings()?;
    if !v.is_object() {
        return Err("~/.claude/settings.json no es un objeto JSON".into());
    }
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    let cmd = format!("\"{}\" --claude-hook", exe.display());
    let hooks = v.as_object_mut().unwrap().entry("hooks").or_insert_with(|| json!({}));
    let Some(map) = hooks.as_object_mut() else { return Err("\"hooks\" no es un objeto".into()) };
    // Primero se sacan los nuestros (de una versión anterior o de otra ruta del .exe).
    for arr in map.values_mut().filter_map(Value::as_array_mut) {
        arr.retain(|g| !ours(g));
    }
    if on {
        let quick = |async_: bool, matcher: Option<&str>, timeout: u64| {
            let mut h = json!({ "type": "command", "command": cmd, "timeout": timeout });
            if async_ {
                h["async"] = json!(true);
            }
            let mut g = json!({ "hooks": [h] });
            if let Some(m) = matcher {
                g["matcher"] = json!(m);
            }
            g
        };
        let add = |map: &mut serde_json::Map<String, Value>, ev: &str, g: Value| {
            let arr = map.entry(ev).or_insert_with(|| json!([]));
            if let Some(a) = arr.as_array_mut() {
                a.push(g);
            }
        };
        add(map, "SessionStart", quick(true, None, 5));
        add(map, "UserPromptSubmit", quick(true, None, 5));
        add(map, "PostToolUse", quick(true, Some("*"), 5));
        add(map, "Notification", quick(true, None, 5));
        add(map, "PermissionRequest", quick(false, Some("*"), PERM_HOOK_TIMEOUT));
        add(map, "Stop", quick(false, None, 10));
        add(map, "SessionEnd", quick(false, None, 2));
    }
    map.retain(|_, arr| arr.as_array().is_none_or(|a| !a.is_empty()));
    if map.is_empty() {
        v.as_object_mut().unwrap().remove("hooks");
    }
    let p = settings_path().ok_or("no encuentro la carpeta del usuario")?;
    if let Some(dir) = p.parent() {
        std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    }
    let text = serde_json::to_string_pretty(&v).map_err(|e| e.to_string())?;
    std::fs::write(&p, text + "\n").map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detail() {
        assert_eq!(perm_detail("Bash", &json!({ "command": "npm test" })), "npm test");
        assert_eq!(perm_detail("Edit", &json!({ "file_path": "C:\\a\\b.rs" })), "C:\\a\\b.rs");
        assert_eq!(project("D:\\CoreBitStudios\\phonebox"), "phonebox");
        assert_eq!(project("/home/x/proj/"), "proj");
    }

    #[test]
    fn ours_only() {
        let mine = json!({ "hooks": [{ "type": "command", "command": "\"C:\\d\\deckito.exe\" --claude-hook" }] });
        let other = json!({ "hooks": [{ "type": "command", "command": "curl.exe -s http://127.0.0.1:8765/api/hooks/claude/stop" }] });
        assert!(ours(&mine));
        assert!(!ours(&other));
    }
}
