//! Tema de la app del celular (diseño, modo claro y color de acento). Lo elige el panel web o el
//! celular; el agente lo guarda en `%APPDATA%\Deckito\theme.json` y se lo manda a todos.

use std::path::PathBuf;

use serde_json::{json, Value};

fn path() -> Option<PathBuf> {
    Some(crate::data_dir()?.join("theme.json"))
}

/// Valida y deja el tema en forma canónica: `{"theme":"glass","light":false,"accent":"#7DD3FC"|null}`.
/// Solo se copian estos tres campos (con formato controlado), nada más del JSON recibido.
pub fn normalize(v: &Value) -> Option<Value> {
    let id = v.get("theme")?.as_str()?;
    if id.is_empty() || id.len() > 32 || !id.bytes().all(|b| b.is_ascii_lowercase() || b == b'_') {
        return None;
    }
    let light = v.get("light").and_then(Value::as_bool).unwrap_or(false);
    let accent = match v.get("accent") {
        None | Some(Value::Null) => Value::Null,
        Some(Value::String(s)) if s.len() == 7 && s.starts_with('#') && s[1..].bytes().all(|b| b.is_ascii_hexdigit()) => {
            Value::String(s.to_ascii_uppercase())
        }
        _ => return None,
    };
    Some(json!({ "theme": id, "light": light, "accent": accent }))
}

pub fn default() -> Value {
    json!({ "theme": "grafito", "light": false, "accent": null })
}

pub fn load() -> Value {
    path()
        .and_then(|p| std::fs::read_to_string(p).ok())
        .and_then(|s| serde_json::from_str::<Value>(&s).ok())
        .and_then(|v| normalize(&v))
        .unwrap_or_else(default)
}

pub fn save(theme: &Value) -> std::io::Result<()> {
    let Some(p) = path() else { return Ok(()) };
    if let Some(dir) = p.parent() {
        std::fs::create_dir_all(dir)?;
    }
    std::fs::write(p, theme.to_string())
}

/// Mensaje para los celulares (y el panel): `{"t":"theme", …}`.
pub fn msg(theme: &Value) -> String {
    let mut m = theme.clone();
    if let Some(o) = m.as_object_mut() {
        o.insert("t".into(), Value::String("theme".into()));
    }
    m.to_string()
}
