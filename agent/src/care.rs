//! Cuidado de la pantalla y la batería del celular (pixel shift, atenuar, apagar con la PC apagada,
//! avisos de carga). Se elige en el celular o en el panel web; el agente lo guarda en
//! `%APPDATA%\Deckito\care.json` y se lo manda a todos. Si nunca se guardó, no se manda nada al
//! conectar (cada celular sigue con lo suyo).

use std::path::PathBuf;

use serde_json::{json, Value};

fn path() -> Option<PathBuf> {
    Some(crate::data_dir()?.join("care.json"))
}

fn int(v: &Value, key: &str, def: i64, min: i64, max: i64) -> i64 {
    v.get(key).and_then(Value::as_i64).unwrap_or(def).clamp(min, max)
}

fn flag(v: &Value, key: &str, def: bool) -> bool {
    v.get(key).and_then(Value::as_bool).unwrap_or(def)
}

/// Forma canónica: `{"shift","dim","sleep","alerts","low","high"}` con valores acotados.
pub fn normalize(v: &Value) -> Option<Value> {
    if !v.is_object() {
        return None;
    }
    let low = int(v, "low", 20, 5, 50);
    let high = int(v, "high", 80, 50, 100).max(low + 10);
    Some(json!({
        "shift": flag(v, "shift", true),
        "dim": int(v, "dim", 5, 0, 120),
        "sleep": flag(v, "sleep", true),
        "alerts": flag(v, "alerts", true),
        "low": low,
        "high": high,
    }))
}

pub fn default() -> Value {
    normalize(&json!({})).unwrap()
}

/// None si nunca se guardó.
pub fn load() -> Option<Value> {
    let s = std::fs::read_to_string(path()?).ok()?;
    normalize(&serde_json::from_str::<Value>(&s).ok()?)
}

pub fn save(care: &Value) -> std::io::Result<()> {
    let Some(p) = path() else { return Ok(()) };
    if let Some(dir) = p.parent() {
        std::fs::create_dir_all(dir)?;
    }
    std::fs::write(p, care.to_string())
}

/// `{"t":"care", …}` para los celulares y el panel.
pub fn msg(care: &Value) -> String {
    let mut m = care.clone();
    if let Some(o) = m.as_object_mut() {
        o.insert("t".into(), Value::String("care".into()));
    }
    m.to_string()
}
