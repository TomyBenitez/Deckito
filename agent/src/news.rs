//! Noticias (widget "news" del celular).
//!
//! Las fuentes se cargan **solo en el panel** (link de un diario, un blog o directamente su RSS/Atom)
//! y se guardan en `%APPDATA%\Deckito\news.json`. El agente no baja nada: le pasa la lista al
//! celular ({"t":"news_feeds"}) y el celular baja y lee los feeds (así la PC no gasta RAM en eso).
//! Tocar una noticia en el celular la abre en el navegador de la PC ({"t":"open_url"}).

use std::path::PathBuf;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

pub const MAX_FEEDS: usize = 20;

#[derive(Clone, Serialize, Deserialize, PartialEq)]
pub struct Feed {
    pub url: String,
    /// Nombre que se muestra; vacío = el del feed.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub name: String,
}

fn path() -> Option<PathBuf> {
    Some(crate::data_dir()?.join("news.json"))
}

pub fn load() -> Vec<Feed> {
    path()
        .and_then(|p| std::fs::read_to_string(p).ok())
        .and_then(|s| serde_json::from_str::<Value>(&s).ok())
        .and_then(|v| validate(&v).ok())
        .unwrap_or_default()
}

pub fn save(feeds: &[Feed]) -> std::io::Result<()> {
    let Some(p) = path() else { return Ok(()) };
    if let Some(dir) = p.parent() {
        std::fs::create_dir_all(dir)?;
    }
    std::fs::write(p, serde_json::to_string_pretty(feeds).unwrap_or_default())
}

/// Dirección web común (http/https), sin espacios ni caracteres raros.
pub fn is_web_url(u: &str) -> bool {
    let lower = u.get(..8).unwrap_or(u).to_ascii_lowercase();
    (lower.starts_with("https://") || lower.starts_with("http://"))
        && u.len() < 2048
        && !u.chars().any(|c| c.is_control() || c.is_whitespace() || c == '"')
}

/// Valida la lista que manda el panel.
pub fn validate(v: &Value) -> Result<Vec<Feed>, String> {
    let arr = v.as_array().ok_or("se esperaba una lista")?;
    if arr.len() > MAX_FEEDS {
        return Err(format!("como mucho {MAX_FEEDS} fuentes"));
    }
    let mut out: Vec<Feed> = Vec::new();
    for it in arr {
        let f: Feed = serde_json::from_value(it.clone()).map_err(|e| e.to_string())?;
        if !is_web_url(&f.url) {
            return Err(format!("link inválido: {}", f.url));
        }
        if f.name.chars().count() > 40 || f.name.chars().any(char::is_control) {
            return Err("nombre inválido".into());
        }
        if !out.iter().any(|o| o.url == f.url) {
            out.push(f);
        }
    }
    Ok(out)
}

pub fn msg(feeds: &[Feed]) -> String {
    json!({ "t": "news_feeds", "feeds": feeds }).to_string()
}
