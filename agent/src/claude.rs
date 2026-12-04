//! Uso de Claude (límite de 5 horas y semanal) para la pantalla "Claude" del celular.
//!
//! Claude Code solo da esos porcentajes en el JSON que le pasa a su línea de estado (statusline).
//! En `~/.claude/settings.json` se configura `"statusLine": {"type":"command","command":
//! "\"…\\deckito.exe\" --statusline"}`: Claude Code corre este mismo .exe después de cada
//! respuesta, con el JSON por stdin. Este modo se lo pasa al agente (`POST /api/claude`) y escribe
//! la línea de estado ("5h 23% · semana 41%"). El agente arma {"t":"claude"}, lo guarda en
//! `%APPDATA%\Deckito\claude.json` (para mostrar el último después de reiniciar) y lo reparte.
//!
//! Además, mientras un celular mira la pantalla de Claude ({"t":"watch","what":["claude"]}), cada
//! `POLL_EVERY` se pide lo mismo que muestra `/usage` de Claude Code: `GET
//! api.anthropic.com/api/oauth/usage` con el token con el que Claude Code inició sesión
//! (`~/.claude/.credentials.json`). Así anda sin ningún chat abierto. El pedido lo hace `curl.exe`
//! (viene con Windows) en un proceso aparte: el agente no carga TLS/HTTP para esto. El token va por
//! stdin (`-K -`), no en la línea de comandos. Si el token venció no se renueva (eso lo hace Claude
//! Code; renovarlo acá le cambiaría la sesión): se espera a que Claude Code lo renueve.

use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};
use tokio::sync::broadcast;

use crate::Shared;

/// Cada cuánto se pide el uso mientras alguien mira (es un endpoint con límite de pedidos).
const POLL_EVERY: Duration = Duration::from_secs(180);

fn file() -> Option<PathBuf> {
    Some(crate::data_dir()?.join("claude.json"))
}

/// El último mensaje guardado (o None).
pub fn load() -> Option<String> {
    let s = std::fs::read_to_string(file()?).ok()?;
    serde_json::from_str::<Value>(&s).ok().filter(|v| v["t"] == "claude").map(|v| v.to_string())
}

pub fn save(msg: &str) {
    if let Some(f) = file() {
        let _ = f.parent().map(std::fs::create_dir_all);
        let _ = std::fs::write(f, msg);
    }
}

fn window(rl: &Value, key: &str) -> Value {
    let w = &rl[key];
    match (w["used_percentage"].as_f64(), w["resets_at"].as_f64()) {
        (Some(u), Some(r)) => json!({ "used": (u * 10.0).round() / 10.0, "resets_at": r as i64 }),
        _ => Value::Null,
    }
}

/// Del JSON de la statusline a {"t":"claude","five_hour":{used,resets_at}|null,"seven_day":…,"at":…}.
/// None si no trae `rate_limits` (sin suscripción, o antes de la primera respuesta): se deja el anterior.
pub fn from_statusline(v: &Value) -> Option<String> {
    let rl = v.get("rate_limits")?;
    let five = window(rl, "five_hour");
    let week = window(rl, "seven_day");
    if five.is_null() && week.is_null() {
        return None;
    }
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs();
    let model = v["model"]["display_name"].as_str().unwrap_or_default();
    Some(json!({ "t": "claude", "five_hour": five, "seven_day": week, "model": model, "at": now }).to_string())
}

/// `deckito --statusline`: lo corre Claude Code. Rápido y sin ventanas: lee stdin, se lo
/// pasa al agente (si está andando) y escribe la línea de estado.
pub fn statusline_main(port: u16) {
    let mut input = String::new();
    let _ = std::io::stdin().take(256 * 1024).read_to_string(&mut input);
    let v: Value = serde_json::from_str(&input).unwrap_or(Value::Null);
    let _ = post(port, &input);

    let pct = |k: &str| v["rate_limits"][k]["used_percentage"].as_f64().map(|p| format!("{p:.0}%"));
    let mut parts = Vec::new();
    if let Some(m) = v["model"]["display_name"].as_str() {
        parts.push(m.to_string());
    }
    if let Some(p) = pct("five_hour") {
        parts.push(format!("5h {p}"));
    }
    if let Some(p) = pct("seven_day") {
        parts.push(format!("semana {p}"));
    }
    let mut out = std::io::stdout();
    let _ = writeln!(out, "{}", parts.join(" · "));
    let _ = out.flush();
}

/// Guarda y reparte un {"t":"claude"} (solo si cambió algo más que la hora).
pub fn publish(shared: &Mutex<Shared>, tx: &broadcast::Sender<String>, msg: String) {
    let changed = {
        let mut s = shared.lock().unwrap();
        let same = s.last_mod.get("claude").is_some_and(|old| strip_at(old) == strip_at(&msg));
        s.last_mod.insert("claude".into(), msg.clone());
        !same
    };
    save(&msg);
    if changed {
        let _ = tx.send(msg);
    }
}

/// El mensaje sin la hora en que llegó.
fn strip_at(msg: &str) -> String {
    let mut v: Value = serde_json::from_str(msg).unwrap_or_default();
    if let Some(o) = v.as_object_mut() {
        o.remove("at");
    }
    v.to_string()
}

/// Pide el uso cada `POLL_EVERY` mientras alguien mira la pantalla de Claude (y en el acto cuando
/// alguien la empieza a mirar, si el último dato tiene más de un minuto).
pub async fn poll_loop(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>) {
    let mut last: Option<Instant> = None;
    let mut was_watching = false;
    let mut tick = tokio::time::interval(Duration::from_secs(5));
    loop {
        tick.tick().await;
        let watching = crate::watching(&shared, "claude");
        let due = match last {
            None => true,
            Some(t) if !was_watching => t.elapsed() > Duration::from_secs(60),
            Some(t) => t.elapsed() >= POLL_EVERY,
        };
        was_watching = watching;
        if !watching || !due {
            continue;
        }
        last = Some(Instant::now());
        let model = {
            let s = shared.lock().unwrap();
            s.last_mod.get("claude").and_then(|m| serde_json::from_str::<Value>(m).ok()).and_then(|v| v["model"].as_str().map(String::from))
        };
        let res = tokio::task::spawn_blocking(fetch_usage).await;
        match res {
            Ok(Ok(v)) => {
                if let Some(msg) = from_usage(&v, model.as_deref().unwrap_or_default()) {
                    publish(&shared, &tx, msg);
                }
            }
            Ok(Err(e)) => println!("Uso de Claude: {e}"),
            Err(_) => {}
        }
    }
}

fn credentials_file() -> Option<PathBuf> {
    let dir = match std::env::var_os("CLAUDE_CONFIG_DIR") {
        Some(d) => PathBuf::from(d),
        None => PathBuf::from(std::env::var_os("USERPROFILE").or_else(|| std::env::var_os("HOME"))?).join(".claude"),
    };
    Some(dir.join(".credentials.json"))
}

/// `GET /api/oauth/usage` con el token de Claude Code, por `curl.exe`.
fn fetch_usage() -> Result<Value, String> {
    let text = std::fs::read_to_string(credentials_file().ok_or("sin carpeta de usuario")?)
        .map_err(|_| "no hay sesión de Claude Code (~/.claude/.credentials.json)".to_string())?;
    let cred: Value = serde_json::from_str(&text).map_err(|_| "credenciales ilegibles")?;
    let o = &cred["claudeAiOauth"];
    let token = o["accessToken"].as_str().filter(|t| !t.is_empty() && t.chars().all(|c| c.is_ascii_graphic() && c != '"' && c != '\\'))
        .ok_or("sin token de Claude Code")?;
    let now_ms = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as i64;
    if o["expiresAt"].as_i64().is_some_and(|e| e <= now_ms) {
        return Err("el acceso de Claude Code venció; se renueva solo al usar Claude Code".into());
    }
    let config = format!(
        "url = \"https://api.anthropic.com/api/oauth/usage\"\nheader = {}\nheader = \"anthropic-beta: oauth-2025-04-20\"\n",
        crate::curl::quote(&format!("Authorization: Bearer {token}"))
    );
    let (code, body) = crate::curl::run(&config)?;
    if code != 200 {
        return Err(format!("el pedido falló (HTTP {code})"));
    }
    serde_json::from_slice(&body).map_err(|_| "respuesta inesperada".into())
}

/// De la respuesta de `/api/oauth/usage` al mismo {"t":"claude"} que arma la statusline.
fn from_usage(v: &Value, model: &str) -> Option<String> {
    let window = |key: &str| -> Value {
        let w = &v[key];
        let used = w["utilization_precise"].as_f64().or_else(|| w["utilization"].as_f64());
        match (used, w["resets_at"].as_str().and_then(crate::curl::iso_to_unix)) {
            (Some(u), Some(r)) => json!({ "used": (u * 10.0).round() / 10.0, "resets_at": r }),
            (Some(u), None) => json!({ "used": (u * 10.0).round() / 10.0, "resets_at": null }),
            _ => Value::Null,
        }
    };
    let five = window("five_hour");
    let week = window("seven_day");
    if five.is_null() && week.is_null() {
        return None;
    }
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs();
    Some(json!({ "t": "claude", "five_hour": five, "seven_day": week, "model": model, "at": now }).to_string())
}

fn post(port: u16, body: &str) -> std::io::Result<()> {
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let mut s = TcpStream::connect_timeout(&addr, Duration::from_millis(300))?;
    s.set_write_timeout(Some(Duration::from_millis(500)))?;
    s.set_read_timeout(Some(Duration::from_millis(500)))?;
    write!(
        s,
        "POST /api/claude HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        body.len(),
        body
    )?;
    let mut sink = [0u8; 256];
    let _ = s.read(&mut sink);
    Ok(())
}
