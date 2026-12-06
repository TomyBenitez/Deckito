//! Widgets de Steam. Cada parte trabaja solo mientras un celular la mira (`watch`):
//!
//! - `steam` (local, sin internet): juego abierto (`HKCU\Software\Valve\Steam\RunningAppID`),
//!   descargas/actualizaciones en curso (`appmanifest_*.acf`: `StateFlags`, `BytesDownloaded`/
//!   `BytesToDownload`), jugados hace poco y horas (`userdata\<cuenta>\config\localconfig.vdf`:
//!   `LastPlayed`, `Playtime` en minutos) y la biblioteca instalada. Cada 3 s; el `localconfig`
//!   solo se relee si cambió. Nombres de juegos no instalados: tienda (`GetItems`), en caché.
//!   → `{"t":"steam","running","downloads","recent","library","has_key","user"}`
//! - `steam_deals` (tienda pública, sin clave): ofertas destacadas (`featuredcategories`), gratis
//!   por tiempo limitado (búsqueda `maxprice=free&specials=1`) y la lista de deseados en oferta
//!   (`IWishlistService/GetWishlist`, necesita la lista pública, + precios con `GetItems`). Cada 30 min.
//!   → `{"t":"steam_deals","specials","free","wishlist","wishlist_error"}`
//! - `steam_friends` y `steam_ach` (API web con la clave **de cada usuario**, cargada solo en el
//!   panel, `%APPDATA%\Deckito\steam.json`; nunca sale del agente ni va en la línea de comandos de
//!   curl): amigos conectados y a qué juegan (cada 60 s), logros de los juegos recientes (cada 10 min).
//!
//! Celular → agente: `{"t":"steam_cmd","cmd":"launch|store","appid"}`, `{"cmd":"open","what":
//! "main|bigpicture|library|downloads"}`, `{"cmd":"quit"}` (cierra el juego abierto: los procesos
//! cuyo .exe está en la carpeta del juego).

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};
use tokio::sync::broadcast;

use crate::Shared;

const LOCAL_EVERY: Duration = Duration::from_secs(3);
const DEALS_EVERY: Duration = Duration::from_secs(30 * 60);
const FRIENDS_EVERY: Duration = Duration::from_secs(60);
const ACH_EVERY: Duration = Duration::from_secs(10 * 60);
const RECENT_MAX: usize = 12;
/// SteamID64 = cuenta + esto.
const ID64_BASE: u64 = 76_561_197_960_265_728;

fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs()
}

// ---------- VDF (formato de texto de Steam) ----------

/// VDF a JSON: claves → texto u objeto. Lo justo para `localconfig.vdf`, `loginusers.vdf` y `.acf`.
fn vdf(text: &str) -> Value {
    fn tokens(s: &str) -> Vec<Tok> {
        let mut out = Vec::new();
        let b = s.as_bytes();
        let mut i = 0;
        while i < b.len() {
            match b[i] {
                b'"' => {
                    let mut v = Vec::new();
                    i += 1;
                    while i < b.len() && b[i] != b'"' {
                        if b[i] == b'\\' && i + 1 < b.len() {
                            i += 1;
                            v.push(match b[i] {
                                b'n' => b'\n',
                                b't' => b'\t',
                                c => c,
                            });
                        } else {
                            v.push(b[i]);
                        }
                        i += 1;
                    }
                    out.push(Tok::Str(String::from_utf8_lossy(&v).into_owned()));
                }
                b'{' => out.push(Tok::Open),
                b'}' => out.push(Tok::Close),
                b'/' if b.get(i + 1) == Some(&b'/') => {
                    while i < b.len() && b[i] != b'\n' {
                        i += 1;
                    }
                }
                _ => {}
            }
            i += 1;
        }
        out
    }
    enum Tok {
        Str(String),
        Open,
        Close,
    }
    fn obj(t: &[Tok], i: &mut usize) -> Value {
        let mut m = serde_json::Map::new();
        while *i < t.len() {
            match &t[*i] {
                Tok::Close => {
                    *i += 1;
                    break;
                }
                Tok::Open => *i += 1,
                Tok::Str(k) => {
                    let k = k.clone();
                    *i += 1;
                    match t.get(*i) {
                        Some(Tok::Str(v)) => {
                            m.insert(k, Value::String(v.clone()));
                            *i += 1;
                        }
                        Some(Tok::Open) => {
                            *i += 1;
                            let v = obj(t, i);
                            m.insert(k, v);
                        }
                        _ => break,
                    }
                }
            }
        }
        Value::Object(m)
    }
    let t = tokens(text);
    let mut i = 0;
    obj(&t, &mut i)
}

/// Busca una clave sin importar mayúsculas (Steam mezcla "Software"/"software", "apps"/"Apps").
fn get_ci<'a>(v: &'a Value, key: &str) -> &'a Value {
    v.as_object()
        .and_then(|m| m.iter().find(|(k, _)| k.eq_ignore_ascii_case(key)).map(|(_, v)| v))
        .unwrap_or(&Value::Null)
}

fn num(v: &Value) -> u64 {
    v.as_str().and_then(|s| s.parse().ok()).unwrap_or(0)
}

// ---------- datos locales ----------

struct Game {
    appid: u32,
    name: String,
    dir: PathBuf,
    flags: u64,
    size: u64,
    to_dl: u64,
    dl: u64,
}

fn libraries(steam: &Path) -> Vec<PathBuf> {
    let mut libs = vec![steam.to_path_buf()];
    if let Ok(t) = std::fs::read_to_string(steam.join(r"steamapps\libraryfolders.vdf")) {
        let v = vdf(&t);
        if let Some(m) = get_ci(&v, "libraryfolders").as_object() {
            for l in m.values() {
                if let Some(p) = get_ci(l, "path").as_str() {
                    let p = PathBuf::from(p.replace("\\\\", "\\"));
                    if !libs.iter().any(|x| x.to_string_lossy().eq_ignore_ascii_case(&p.to_string_lossy())) {
                        libs.push(p);
                    }
                }
            }
        }
    }
    libs
}

fn installed_games(steam: &Path) -> Vec<Game> {
    let mut out: Vec<Game> = Vec::new();
    for lib in libraries(steam) {
        let Ok(rd) = std::fs::read_dir(lib.join("steamapps")) else { continue };
        for e in rd.flatten() {
            let n = e.file_name().to_string_lossy().into_owned();
            if !(n.starts_with("appmanifest_") && n.ends_with(".acf")) {
                continue;
            }
            let Ok(t) = std::fs::read_to_string(e.path()) else { continue };
            let v = vdf(&t);
            let a = get_ci(&v, "AppState");
            let Some(appid) = get_ci(a, "appid").as_str().and_then(|s| s.parse::<u32>().ok()) else { continue };
            let name = get_ci(a, "name").as_str().unwrap_or_default().to_string();
            // Redistribuibles y runtimes no son juegos.
            if appid == 228980 || name.starts_with("Proton") || name.starts_with("Steam Linux Runtime") || out.iter().any(|g| g.appid == appid) {
                continue;
            }
            out.push(Game {
                appid,
                name,
                dir: lib.join(r"steamapps\common").join(get_ci(a, "installdir").as_str().unwrap_or_default()),
                flags: num(get_ci(a, "StateFlags")),
                size: num(get_ci(a, "SizeOnDisk")),
                to_dl: num(get_ci(a, "BytesToDownload")),
                dl: num(get_ci(a, "BytesDownloaded")),
            });
        }
    }
    out
}

/// Cuenta de Steam con la que se entró la última vez: (SteamID64, nombre).
fn current_user(steam: &Path) -> Option<(u64, String)> {
    let t = std::fs::read_to_string(steam.join(r"config\loginusers.vdf")).ok()?;
    let v = vdf(&t);
    let users = get_ci(&v, "users").as_object()?;
    let pick = users
        .iter()
        .find(|(_, u)| get_ci(u, "MostRecent").as_str() == Some("1"))
        .or_else(|| users.iter().max_by_key(|(_, u)| num(get_ci(u, "Timestamp"))))?;
    let id = pick.0.parse::<u64>().ok()?;
    Some((id, get_ci(pick.1, "PersonaName").as_str().unwrap_or_default().to_string()))
}

/// (appid, último uso, minutos jugados) de `localconfig.vdf`.
fn played(steam: &Path, id64: u64) -> Vec<(u32, u64, u64)> {
    let acc = id64.saturating_sub(ID64_BASE);
    let Ok(t) = std::fs::read_to_string(steam.join(format!(r"userdata\{acc}\config\localconfig.vdf"))) else { return Vec::new() };
    let v = vdf(&t);
    let apps = get_ci(get_ci(get_ci(get_ci(get_ci(&v, "UserLocalConfigStore"), "Software"), "Valve"), "Steam"), "apps");
    let Some(m) = apps.as_object() else { return Vec::new() };
    m.iter()
        .filter_map(|(k, a)| {
            let last = num(get_ci(a, "LastPlayed"));
            (last > 0).then(|| Some((k.parse().ok()?, last, num(get_ci(a, "Playtime")))))?
        })
        .collect()
}

fn running_appid() -> u32 {
    #[cfg(windows)]
    {
        use windows::core::w;
        use windows::Win32::System::Registry::{RegGetValueW, HKEY_CURRENT_USER, RRF_RT_REG_DWORD};
        let mut v = 0u32;
        let mut len = 4u32;
        let ok = unsafe {
            RegGetValueW(HKEY_CURRENT_USER, w!(r"Software\Valve\Steam"), w!("RunningAppID"), RRF_RT_REG_DWORD, None, Some((&mut v as *mut u32).cast()), Some(&mut len))
        };
        if ok.is_ok() {
            return v;
        }
    }
    0
}

/// StateFlags de Steam: bajando, actualizando, preparando, aplicando…
const FLAG_UPDATE_RUNNING: u64 = 256;
const FLAG_UPDATE_PAUSED: u64 = 512;
const FLAG_UPDATE_STARTED: u64 = 1024;
const FLAG_DOWNLOADING: u64 = 1_048_576;
const FLAG_STAGING: u64 = 2_097_152;
const FLAG_COMMITTING: u64 = 4_194_304;

#[derive(Default)]
struct Local {
    /// Caché del localconfig (se relee si cambia la fecha).
    played: Vec<(u32, u64, u64)>,
    played_mtime: Option<SystemTime>,
    /// Nombres de juegos no instalados (tienda).
    names: HashMap<u32, String>,
    names_asked: HashMap<u32, Instant>,
    /// Juego abierto y desde cuándo.
    running: (u32, u64),
    /// Para la velocidad de descarga: bytes bajados y cuándo.
    dl_prev: HashMap<u32, (u64, Instant, f64)>,
}

fn local_msg(st: &mut Local, has_key: bool) -> (String, Vec<u32>) {
    let Some(steam) = crate::shortcuts::steam_path() else {
        return (json!({ "t": "steam", "error": "Steam no está instalado en esta PC." }).to_string(), Vec::new());
    };
    let games = installed_games(&steam);
    let user = current_user(&steam);
    if let Some((id, _)) = &user {
        let f = steam.join(format!(r"userdata\{}\config\localconfig.vdf", id.saturating_sub(ID64_BASE)));
        let mtime = std::fs::metadata(&f).and_then(|m| m.modified()).ok();
        if mtime != st.played_mtime {
            st.played = played(&steam, *id);
            st.played_mtime = mtime;
        }
    }
    let name_of = |st: &Local, appid: u32| -> Option<String> {
        games.iter().find(|g| g.appid == appid).map(|g| g.name.clone()).or_else(|| st.names.get(&appid).cloned())
    };

    // Juego abierto.
    let run = running_appid();
    if run != st.running.0 {
        st.running = (run, now());
    }
    let running = (run != 0).then(|| json!({ "appid": run, "name": name_of(st, run), "since": st.running.1 }));

    // Descargas.
    let mut downloads = Vec::new();
    for g in &games {
        let active = g.flags & (FLAG_UPDATE_RUNNING | FLAG_UPDATE_STARTED | FLAG_DOWNLOADING | FLAG_STAGING | FLAG_COMMITTING) != 0;
        let paused = g.flags & FLAG_UPDATE_PAUSED != 0;
        if !(active || paused) || g.to_dl == 0 || g.dl >= g.to_dl && !active {
            st.dl_prev.remove(&g.appid);
            continue;
        }
        let rate = match st.dl_prev.get(&g.appid) {
            Some(&(b, t, _)) if g.dl > b => {
                let r2 = (g.dl - b) as f64 / t.elapsed().as_secs_f64().max(0.5);
                st.dl_prev.insert(g.appid, (g.dl, Instant::now(), r2));
                r2
            }
            Some(&(_, _, r)) => r,
            None => {
                st.dl_prev.insert(g.appid, (g.dl, Instant::now(), 0.0));
                0.0
            }
        };
        downloads.push(json!({ "appid": g.appid, "name": g.name, "done": g.dl, "total": g.to_dl, "paused": paused && !active, "rate": rate as u64 }));
    }

    // Jugados hace poco (también los que ya no están instalados).
    let mut recent = st.played.clone();
    recent.sort_by(|a, b| b.1.cmp(&a.1));
    recent.truncate(RECENT_MAX);
    let mut missing = Vec::new();
    let recent: Vec<Value> = recent
        .iter()
        .map(|&(appid, last, mins)| {
            let name = name_of(st, appid);
            if name.is_none() {
                missing.push(appid);
            }
            json!({ "appid": appid, "name": name, "last": last, "minutes": mins, "installed": games.iter().any(|g| g.appid == appid) })
        })
        .collect();

    // Biblioteca instalada: lo último jugado primero.
    let last_of = |appid: u32| st.played.iter().find(|p| p.0 == appid).map(|p| (p.1, p.2)).unwrap_or((0, 0));
    let mut lib: Vec<&Game> = games.iter().collect();
    lib.sort_by(|a, b| last_of(b.appid).0.cmp(&last_of(a.appid).0).then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase())));
    let library: Vec<Value> = lib
        .iter()
        .map(|g| {
            let (last, mins) = last_of(g.appid);
            json!({ "appid": g.appid, "name": g.name, "last": last, "minutes": mins, "size": g.size })
        })
        .collect();

    let m = json!({ "t": "steam", "running": running, "downloads": downloads, "recent": recent, "library": library,
                    "has_key": has_key, "user": user.map(|u| u.1) });
    (m.to_string(), missing)
}

// ---------- tienda e API web ----------

fn get_json(url: &str) -> Result<Value, String> {
    let (code, body) = crate::curl::run(&format!("url = {}\n", crate::curl::quote(url)))?;
    if code == 401 || code == 403 {
        return Err("Steam rechazó el pedido (¿clave inválida o perfil privado?)".into());
    }
    if code != 200 {
        return Err(format!("Steam contestó HTTP {code}"));
    }
    serde_json::from_slice(&body).map_err(|_| "respuesta inesperada de Steam".into())
}

/// Nombre y mejor precio de varios juegos (tienda, sin clave).
fn store_items(appids: &[u32]) -> Vec<Value> {
    let mut out = Vec::new();
    for chunk in appids.chunks(50) {
        let ids: Vec<Value> = chunk.iter().map(|a| json!({ "appid": a })).collect();
        let input = json!({ "ids": ids, "context": { "language": "spanish", "country_code": "AR" }, "data_request": { "include_basic_info": false } });
        let url = format!("https://api.steampowered.com/IStoreBrowseService/GetItems/v1/?input_json={}", urlenc(&input.to_string()));
        if let Ok(v) = get_json(&url) {
            out.extend(v["response"]["store_items"].as_array().cloned().unwrap_or_default());
        }
    }
    out
}

fn urlenc(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => (b as char).to_string(),
            _ => format!("%{b:02X}"),
        })
        .collect()
}

fn cents(v: &Value) -> Option<u64> {
    v.as_u64().or_else(|| v.as_str().and_then(|s| s.parse().ok()))
}

fn money(c: u64, cur: &str) -> String {
    let sym = if cur == "USD" { "US$ " } else { "$ " };
    format!("{sym}{}.{:02}", c / 100, c % 100)
}

fn deals(steamid: Option<u64>) -> Value {
    let mut specials = Vec::new();
    if let Ok(v) = get_json("https://store.steampowered.com/api/featuredcategories?l=spanish") {
        for it in v["specials"]["items"].as_array().into_iter().flatten() {
            let cur = it["currency"].as_str().unwrap_or("USD");
            specials.push(json!({
                "appid": it["id"], "name": it["name"], "discount": it["discount_percent"],
                "final": cents(&it["final_price"]).map(|c| money(c, cur)), "original": cents(&it["original_price"]).map(|c| money(c, cur)),
                "until": it["discount_expiration"],
            }));
        }
    }
    // Gratis por tiempo limitado: la búsqueda no da el appid suelto, sale de la URL de la imagen.
    let mut free = Vec::new();
    if let Ok(v) = get_json("https://store.steampowered.com/search/results/?json=1&maxprice=free&specials=1&l=spanish") {
        for it in v["items"].as_array().into_iter().flatten().take(12) {
            let appid = it["logo"].as_str().and_then(|l| l.split("/apps/").nth(1)).and_then(|r| r.split('/').next()).and_then(|a| a.parse::<u32>().ok());
            if let Some(appid) = appid {
                free.push(json!({ "appid": appid, "name": it["name"] }));
            }
        }
    }
    let (wishlist, wishlist_error) = match steamid {
        None => (Value::Null, Some("No encuentro la cuenta de Steam de esta PC.".to_string())),
        Some(id) => match get_json(&format!("https://api.steampowered.com/IWishlistService/GetWishlist/v1/?steamid={id}")) {
            Err(e) => (Value::Null, Some(e)),
            Ok(v) => {
                let ids: Vec<u32> = v["response"]["items"].as_array().into_iter().flatten().filter_map(|i| i["appid"].as_u64().map(|a| a as u32)).take(200).collect();
                if ids.is_empty() {
                    (json!([]), Some("La lista de deseados está vacía o es privada (Steam → Perfil → Privacidad → Detalles del juego: Público).".into()))
                } else {
                    let mut out: Vec<Value> = store_items(&ids)
                        .into_iter()
                        .filter_map(|it| {
                            let p = &it["best_purchase_option"];
                            let pct = p["discount_pct"].as_u64().unwrap_or(0);
                            (pct > 0).then(|| {
                                json!({ "appid": it["appid"], "name": it["name"], "discount": pct,
                                        "final": p["formatted_final_price"], "original": p["formatted_original_price"] })
                            })
                        })
                        .collect();
                    out.sort_by_key(|x| std::cmp::Reverse(x["discount"].as_u64().unwrap_or(0)));
                    (Value::Array(out), None)
                }
            }
        },
    };
    json!({ "t": "steam_deals", "specials": specials, "free": free, "wishlist": wishlist, "wishlist_error": wishlist_error })
}

fn friends(key: &str, id: u64) -> Value {
    let list = match get_json(&format!("https://api.steampowered.com/ISteamUser/GetFriendList/v1/?key={key}&steamid={id}&relationship=friend")) {
        Ok(v) => v,
        Err(e) => return json!({ "t": "steam_friends", "error": e }),
    };
    let ids: Vec<String> = list["friendslist"]["friends"].as_array().into_iter().flatten().filter_map(|f| f["steamid"].as_str().map(str::to_string)).collect();
    let mut out = Vec::new();
    for chunk in ids.chunks(100) {
        match get_json(&format!("https://api.steampowered.com/ISteamUser/GetPlayerSummaries/v2/?key={key}&steamids={}", chunk.join(","))) {
            Ok(v) => {
                for p in v["response"]["players"].as_array().into_iter().flatten() {
                    out.push(json!({
                        "id": p["steamid"], "name": p["personaname"], "avatar": p["avatarmedium"],
                        // 0 desconectado, 1 conectado, 2 ocupado, 3 ausente, 4 durmiendo, 5 quiere intercambiar, 6 quiere jugar
                        "state": p["personastate"].as_u64().unwrap_or(0), "game": p["gameextrainfo"], "appid": p["gameid"],
                        "last": p["lastlogoff"],
                    }));
                }
            }
            Err(e) => return json!({ "t": "steam_friends", "error": e }),
        }
    }
    // Jugando > conectados > desconectados; después por nombre.
    out.sort_by_key(|f| {
        let rank = if f["game"].is_string() { 0 } else if f["state"].as_u64().unwrap_or(0) > 0 { 1 } else { 2 };
        (rank, f["name"].as_str().unwrap_or_default().to_lowercase())
    });
    json!({ "t": "steam_friends", "friends": out })
}

fn achievements(key: &str, id: u64, schemas: &mut HashMap<u32, HashMap<String, (String, String, String)>>) -> Value {
    let recent = match get_json(&format!("https://api.steampowered.com/IPlayerService/GetRecentlyPlayedGames/v1/?key={key}&steamid={id}&count=5")) {
        Ok(v) => v,
        Err(e) => return json!({ "t": "steam_ach", "error": e }),
    };
    let mut games = Vec::new();
    for g in recent["response"]["games"].as_array().into_iter().flatten() {
        let Some(appid) = g["appid"].as_u64().map(|a| a as u32) else { continue };
        let Ok(p) = get_json(&format!("https://api.steampowered.com/ISteamUserStats/GetPlayerAchievements/v1/?key={key}&steamid={id}&appid={appid}&l=spanish")) else {
            continue; // juego sin logros
        };
        let list = p["playerstats"]["achievements"].as_array().cloned().unwrap_or_default();
        if list.is_empty() {
            continue;
        }
        if !schemas.contains_key(&appid) {
            let mut m = HashMap::new();
            if let Ok(s) = get_json(&format!("https://api.steampowered.com/ISteamUserStats/GetSchemaForGame/v2/?key={key}&appid={appid}&l=spanish")) {
                for a in s["game"]["availableGameStats"]["achievements"].as_array().into_iter().flatten() {
                    if let Some(api) = a["name"].as_str() {
                        m.insert(
                            api.to_string(),
                            (
                                a["displayName"].as_str().unwrap_or(api).to_string(),
                                a["description"].as_str().unwrap_or_default().to_string(),
                                a["icon"].as_str().unwrap_or_default().to_string(),
                            ),
                        );
                    }
                }
            }
            schemas.insert(appid, m);
        }
        let schema = &schemas[&appid];
        let done = list.iter().filter(|a| a["achieved"].as_u64() == Some(1)).count();
        let mut unlocked: Vec<&Value> = list.iter().filter(|a| a["achieved"].as_u64() == Some(1)).collect();
        unlocked.sort_by_key(|a| std::cmp::Reverse(a["unlocktime"].as_u64().unwrap_or(0)));
        let last: Vec<Value> = unlocked
            .iter()
            .take(4)
            .map(|a| {
                let api = a["apiname"].as_str().unwrap_or_default();
                let (name, desc, icon) = schema.get(api).cloned().unwrap_or_else(|| (a["name"].as_str().unwrap_or(api).to_string(), String::new(), String::new()));
                json!({ "name": name, "desc": desc, "icon": icon, "at": a["unlocktime"] })
            })
            .collect();
        games.push(json!({ "appid": appid, "name": g["name"], "done": done, "total": list.len(), "recent": last,
                           "minutes_2w": g["playtime_2weeks"], "minutes": g["playtime_forever"] }));
    }
    json!({ "t": "steam_ach", "games": games })
}

// ---------- configuración (clave de la API) ----------

fn config_path() -> Option<PathBuf> {
    Some(crate::data_dir()?.join("steam.json"))
}

/// Clave de la API web de Steam del usuario (32 caracteres hex), si la cargó en el panel.
pub fn api_key() -> Option<String> {
    let v: Value = serde_json::from_str(&std::fs::read_to_string(config_path()?).ok()?).ok()?;
    v["api_key"].as_str().filter(|k| valid_key(k)).map(str::to_string)
}

pub fn valid_key(k: &str) -> bool {
    k.len() == 32 && k.bytes().all(|b| b.is_ascii_hexdigit())
}

pub fn save_key(k: Option<&str>) -> std::io::Result<()> {
    let Some(p) = config_path() else { return Ok(()) };
    match k {
        None => match std::fs::remove_file(&p) {
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(e),
            _ => Ok(()),
        },
        Some(k) => {
            if let Some(d) = p.parent() {
                std::fs::create_dir_all(d)?;
            }
            std::fs::write(p, json!({ "api_key": k.to_ascii_uppercase() }).to_string())
        }
    }
}

/// Para el panel: `{"has_key","user","steamid"}` (la clave nunca sale).
pub fn status() -> Value {
    let user = crate::shortcuts::steam_path().and_then(|s| current_user(&s));
    json!({ "has_key": api_key().is_some(), "user": user.as_ref().map(|u| u.1.clone()), "steamid": user.map(|u| u.0.to_string()) })
}

// ---------- bucle ----------

pub async fn steam_loop(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>) {
    let st = Arc::new(Mutex::new(Local::default()));
    let mut tick = tokio::time::interval(Duration::from_secs(1));
    let (mut last_local, mut last_deals, mut last_friends, mut last_ach): (Option<Instant>, Option<Instant>, Option<Instant>, Option<Instant>) = (None, None, None, None);
    let mut last_key: Option<String> = None;
    let schemas = Arc::new(Mutex::new(HashMap::new()));
    loop {
        tick.tick().await;
        if tx.receiver_count() == 0 {
            continue;
        }
        let w = |what: &str| crate::watching(&shared, what);
        let due = |t: &Option<Instant>, every: Duration| t.is_none_or(|t| t.elapsed() >= every);
        // La clave cambió en el panel: amigos y logros se piden de nuevo.
        let key = api_key();
        if key != last_key {
            last_key = key.clone();
            last_friends = None;
            last_ach = None;
        }

        if w("steam") && due(&last_local, LOCAL_EVERY) {
            last_local = Some(Instant::now());
            let st2 = st.clone();
            let has_key = key.is_some();
            let (m, missing) = tokio::task::spawn_blocking(move || local_msg(&mut st2.lock().unwrap(), has_key)).await.unwrap_or_default();
            publish(&shared, &tx, "steam", m);
            // Nombres de juegos que ya no están instalados (una vez por hora cada uno).
            let ask: Vec<u32> = {
                let mut s = st.lock().unwrap();
                let ask: Vec<u32> = missing.into_iter().filter(|a| s.names_asked.get(a).is_none_or(|t| t.elapsed() > Duration::from_secs(3600))).collect();
                for a in &ask {
                    s.names_asked.insert(*a, Instant::now());
                }
                ask
            };
            if !ask.is_empty() {
                let items = tokio::task::spawn_blocking(move || store_items(&ask)).await.unwrap_or_default();
                let mut s = st.lock().unwrap();
                for it in items {
                    if let (Some(a), Some(n)) = (it["appid"].as_u64(), it["name"].as_str()) {
                        s.names.insert(a as u32, n.to_string());
                    }
                }
                last_local = None; // volver a mandar con los nombres
            }
        } else if !w("steam") {
            last_local = None;
        }

        let steamid = || crate::shortcuts::steam_path().and_then(|s| current_user(&s)).map(|u| u.0);
        if w("steam_deals") && due(&last_deals, DEALS_EVERY) {
            last_deals = Some(Instant::now());
            let id = steamid();
            let m = tokio::task::spawn_blocking(move || deals(id)).await.unwrap_or_default();
            publish(&shared, &tx, "steam_deals", m.to_string());
        }
        for (what, every, last) in [("steam_friends", FRIENDS_EVERY, &mut last_friends), ("steam_ach", ACH_EVERY, &mut last_ach)] {
            if !w(what) || !due(last, every) {
                continue;
            }
            *last = Some(Instant::now());
            let m = match (key.clone(), steamid()) {
                (None, _) => json!({ "t": what, "error": "no_key" }),
                (_, None) => json!({ "t": what, "error": "No encuentro la cuenta de Steam de esta PC." }),
                (Some(k), Some(id)) => {
                    let schemas = schemas.clone();
                    let what = what.to_string();
                    tokio::task::spawn_blocking(move || if what == "steam_friends" { friends(&k, id) } else { achievements(&k, id, &mut schemas.lock().unwrap()) })
                        .await
                        .unwrap_or_default()
                }
            };
            publish(&shared, &tx, what, m.to_string());
        }
    }
}

fn publish(shared: &Mutex<Shared>, tx: &broadcast::Sender<String>, kind: &str, m: String) {
    if m.is_empty() {
        return;
    }
    let mut s = shared.lock().unwrap();
    if s.last_mod.get(kind) == Some(&m) {
        return;
    }
    s.last_mod.insert(kind.into(), m.clone());
    drop(s);
    let _ = tx.send(m);
}

/// `{"t":"steam_cmd",…}` del celular.
pub fn command(v: &Value) {
    let appid = v["appid"].as_u64().or_else(|| v["appid"].as_str().and_then(|s| s.parse().ok())).filter(|a| *a > 0 && *a < 100_000_000);
    let url = match (v["cmd"].as_str().unwrap_or_default(), appid) {
        ("launch", Some(a)) => format!("steam://rungameid/{a}"),
        ("store", Some(a)) => format!("steam://store/{a}"),
        ("open", _) => match v["what"].as_str().unwrap_or_default() {
            "bigpicture" => "steam://open/bigpicture".into(),
            "library" => "steam://open/games".into(),
            "downloads" => "steam://open/downloads".into(),
            "friends" => "steam://open/friends".into(),
            _ => "steam://open/main".into(),
        },
        ("quit", _) => {
            std::thread::spawn(quit_running);
            return;
        }
        _ => return,
    };
    crate::shortcuts::shell_open(url);
}

/// Cierra el juego abierto: los procesos cuyo .exe está dentro de la carpeta del juego.
fn quit_running() {
    let run = running_appid();
    if run == 0 {
        return;
    }
    let Some(steam) = crate::shortcuts::steam_path() else { return };
    let Some(dir) = installed_games(&steam).into_iter().find(|g| g.appid == run).map(|g| g.dir) else { return };
    let dir = dir.to_string_lossy().to_lowercase();
    if dir.len() < 10 {
        return;
    }
    use sysinfo::{ProcessRefreshKind, ProcessesToUpdate, System, UpdateKind};
    let mut sys = System::new();
    sys.refresh_processes_specifics(ProcessesToUpdate::All, true, ProcessRefreshKind::nothing().with_exe(UpdateKind::Always));
    for p in sys.processes().values() {
        if p.exe().is_some_and(|e| e.to_string_lossy().to_lowercase().starts_with(&dir)) {
            println!("Steam: cierro {}", p.name().to_string_lossy());
            let _ = p.kill();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_vdf() {
        let t = r#""UserLocalConfigStore"
{
	"Software" { "Valve" { "Steam" { "apps" {
		"730" { "LastPlayed" "1796000000" "Playtime" "55376" "cloud" { "x" "y" } }
		"7" { "cloud" { "a" "b" } }
	} } } }
}"#;
        let v = vdf(t);
        let apps = get_ci(get_ci(get_ci(get_ci(get_ci(&v, "UserLocalConfigStore"), "software"), "valve"), "steam"), "apps");
        assert_eq!(num(get_ci(&apps["730"], "Playtime")), 55376);
        assert!(get_ci(&apps["7"], "LastPlayed").is_null());
        let acf = vdf("\"AppState\"\n{\n\t\"appid\"\t\t\"227300\"\n\t\"name\"\t\t\"Euro \\\"Truck\\\"\"\n}");
        assert_eq!(get_ci(&acf["AppState"], "name").as_str(), Some("Euro \"Truck\""));
    }

    #[test]
    fn keys() {
        assert!(valid_key("0123456789ABCDEF0123456789abcdef"));
        assert!(!valid_key("xyz"));
        assert_eq!(urlenc("{\"a\":1}"), "%7B%22a%22%3A1%7D");
        assert_eq!(money(1039, "USD"), "US$ 10.39");
    }

    /// Prueba con el Steam de la PC: `cargo test --release steam_real -- --ignored --nocapture`.
    #[test]
    #[ignore]
    fn steam_real() {
        let (m, missing) = local_msg(&mut Local::default(), false);
        let v: Value = serde_json::from_str(&m).unwrap();
        println!("abierto: {}", v["running"]);
        println!("descargas: {}", v["downloads"]);
        println!("recientes: {} (sin nombre: {})", v["recent"].as_array().map_or(0, |a| a.len()), missing.len());
        println!("biblioteca: {}", v["library"].as_array().map_or(0, |a| a.len()));
        let d = deals(crate::shortcuts::steam_path().and_then(|s| current_user(&s)).map(|u| u.0));
        println!("ofertas: {}, gratis: {}, deseados en oferta: {} {}", d["specials"].as_array().map_or(0, |a| a.len()),
            d["free"].as_array().map_or(0, |a| a.len()), d["wishlist"].as_array().map_or(0, |a| a.len()), d["wishlist_error"]);
    }
}
