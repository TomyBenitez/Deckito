//! Accesos directos de la pantalla "Accesos" del celular: abrir apps, páginas o juegos de Steam
//! con un toque.
//!
//! Se definen **solo en el panel web** (127.0.0.1) y se guardan en `%APPDATA%\Deckito\shortcuts.json`.
//! El celular nunca manda qué abrir: manda el id ({"t":"launch","id":"…"}) y el agente abre lo que
//! el panel guardó para ese id. Se abre con `ShellExecuteW` (como Win+R: programas, carpetas,
//! páginas y direcciones `ms-settings:`, `spotify:`, `steam://`…), en un hilo aparte.
//!
//! Si no hay `shortcuts.json` se usan los de fábrica (`defaults`, los mismos que el PhoneBox
//! original): terminal, archivos, VS Code, navegador, Spotify, calculadora, configuración, recorte,
//! administrador de tareas y las acciones de `builtin` (silenciar, apagar pantalla, bloquear).
//!
//! Íconos: las apps toman el ícono del archivo con la miniatura de Windows (WinRT
//! `StorageFile.GetThumbnailAsync`, sin cargar gdi32), en un hilo aparte, guardado en
//! `%APPDATA%\Deckito\icons`. Las páginas usan su favicon y los juegos de Steam la imagen de la
//! tienda: esas las baja el celular. Cada acceso puede tener además un emoji (`icon`) para cuando
//! no hay imagen.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::mpsc;
use std::sync::{Arc, Mutex};

use base64::Engine;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::sync::broadcast;

use crate::Shared;

const MAX_ITEMS: usize = 48;
/// Íconos más grandes que esto no se mandan.
const ICON_MAX: u64 = 256 * 1024;

#[derive(Clone, Serialize, Deserialize, PartialEq)]
pub struct Shortcut {
    pub id: String,
    pub name: String,
    /// "app" (archivo o carpeta, ruta completa), "cmd" (programa o dirección: `calc.exe`,
    /// `ms-settings:`, `shell:AppsFolder\…`), "url" (http/https), "steam" (target = appid) o
    /// "builtin" (target = `BUILTINS`).
    pub kind: String,
    pub target: String,
    pub color: String,
    /// Emoji que se muestra si no hay ícono ni imagen.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub icon: String,
}

/// Acciones propias (no abren nada): silenciar/activar el sonido, apagar la pantalla, bloquear.
const BUILTINS: &[&str] = &["mute", "monitor_off", "lock"];

/// Los de fábrica, como el PhoneBox original (después se cambian desde el panel).
fn defaults() -> Vec<Shortcut> {
    let d = |id: &str, name: &str, icon: &str, color: &str, kind: &str, target: &str| Shortcut {
        id: id.into(),
        name: name.into(),
        kind: kind.into(),
        target: target.into(),
        color: color.into(),
        icon: icon.into(),
    };
    vec![
        d("terminal", "Terminal", "💻", "#64748B", "cmd", "wt.exe"),
        d("files", "Archivos", "📁", "#F59E0B", "cmd", "explorer.exe"),
        d("vscode", "VS Code", "🧩", "#3B82F6", "cmd", r"shell:AppsFolder\Microsoft.VisualStudioCode"),
        d("browser", "Navegador", "🌐", "#22D3EE", "url", "https://www.google.com"),
        d("spotify", "Spotify", "🎵", "#1DB954", "cmd", "spotify:"),
        d("calc", "Calculadora", "🧮", "#A78BFA", "cmd", "calc.exe"),
        d("settings", "Configuración", "⚙️", "#94A3B8", "cmd", "ms-settings:"),
        d("snip", "Recorte", "✂️", "#F472B6", "cmd", "ms-screenclip:"),
        d("taskmgr", "Admin. de tareas", "📊", "#4F8CFF", "cmd", "taskmgr.exe"),
        d("mute", "Silenciar", "🔇", "#FB923C", "builtin", "mute"),
        d("screenoff", "Apagar pantalla", "🌙", "#6366F1", "builtin", "monitor_off"),
        d("lock", "Bloquear", "🔒", "#EF4444", "builtin", "lock"),
    ]
}

fn dir() -> Option<PathBuf> {
    crate::data_dir()
}

/// Los guardados; si nunca se guardó nada, los de fábrica (una lista vacía guardada queda vacía).
pub fn load() -> Vec<Shortcut> {
    let Some(text) = dir().and_then(|d| std::fs::read_to_string(d.join("shortcuts.json")).ok()) else {
        return defaults();
    };
    serde_json::from_str::<Value>(&text)
        .ok()
        .and_then(|v| validate(&v).ok())
        .unwrap_or_default()
}

pub fn save(items: &[Shortcut]) -> std::io::Result<()> {
    let Some(d) = dir() else { return Ok(()) };
    std::fs::create_dir_all(&d)?;
    std::fs::write(d.join("shortcuts.json"), serde_json::to_string_pretty(items).unwrap_or_default())
}

/// Valida lo que manda el panel: ids simples, nombres cortos, destinos con formato controlado.
pub fn validate(v: &Value) -> Result<Vec<Shortcut>, String> {
    let arr = v.as_array().ok_or("se esperaba una lista")?;
    if arr.len() > MAX_ITEMS {
        return Err(format!("como mucho {MAX_ITEMS} accesos"));
    }
    let mut out = Vec::new();
    for it in arr {
        let s: Shortcut = serde_json::from_value(it.clone()).map_err(|e| e.to_string())?;
        if s.id.is_empty() || s.id.len() > 16 || !s.id.bytes().all(|b| b.is_ascii_alphanumeric()) {
            return Err("id inválido".into());
        }
        if s.name.trim().is_empty() || s.name.chars().count() > 40 {
            return Err(format!("nombre inválido: {}", s.name));
        }
        if !(s.color.len() == 7 && s.color.starts_with('#') && s.color[1..].bytes().all(|b| b.is_ascii_hexdigit())) {
            return Err("color inválido".into());
        }
        let ok = match s.kind.as_str() {
            "url" => (s.target.starts_with("https://") || s.target.starts_with("http://")) && s.target.len() < 2048,
            "steam" => !s.target.is_empty() && s.target.len() <= 10 && s.target.bytes().all(|b| b.is_ascii_digit()),
            "app" => Path::new(&s.target).is_absolute() && s.target.len() < 1024,
            "cmd" => !s.target.trim().is_empty() && s.target.len() < 1024 && !s.target.chars().any(|c| c.is_control() || c == '"'),
            "builtin" => BUILTINS.contains(&s.target.as_str()),
            _ => false,
        };
        if s.icon.chars().count() > 4 || s.icon.chars().any(char::is_control) {
            return Err(format!("ícono inválido en «{}»", s.name));
        }
        if !ok {
            return Err(format!("destino inválido en «{}»", s.name));
        }
        out.push(s);
    }
    Ok(out)
}

/// Lo que ve el celular (sin el destino de las apps).
pub fn msg(items: &[Shortcut]) -> String {
    let list: Vec<_> = items
        .iter()
        .map(|s| {
            let img = match s.kind.as_str() {
                "steam" => Some(format!("https://cdn.cloudflare.steamstatic.com/steam/apps/{}/header.jpg", s.target)),
                "url" => host(&s.target).map(|h| format!("https://www.google.com/s2/favicons?domain={h}&sz=128")),
                _ => None,
            };
            json!({ "id": s.id, "name": s.name, "kind": s.kind, "color": s.color, "img": img, "icon": s.icon })
        })
        .collect();
    json!({ "t": "shortcuts", "items": list }).to_string()
}

fn host(url: &str) -> Option<&str> {
    let rest = url.split_once("://")?.1;
    let h = rest.split(['/', '?', '#']).next()?;
    let h = h.rsplit('@').next()?.split(':').next()?;
    (!h.is_empty()).then_some(h)
}

/// Abre el acceso con ese id (solo los que guardó el panel).
pub fn launch(shared: &Mutex<Shared>, media: &mpsc::Sender<crate::media::Cmd>, id: &str) {
    let Some(s) = shared.lock().unwrap().shortcuts.iter().find(|s| s.id == id).cloned() else { return };
    println!("Abrir: {} ({})", s.name, s.target);
    if s.kind == "builtin" {
        builtin(&s.target, media);
        return;
    }
    let target = match s.kind.as_str() {
        "steam" => format!("steam://rungameid/{}", s.target),
        _ => s.target.clone(),
    };
    shell_open(target);
}

/// Abre algo como Win+R (programa, carpeta, página…). El que llama valida qué se abre.
pub fn shell_open(target: String) {
    // ShellExecute puede tardar (y usa COM): hilo aparte, que se termina al abrir.
    let _ = std::thread::Builder::new().name("abrir".into()).stack_size(512 * 1024).spawn(move || {
        use windows::core::{w, HSTRING};
        use windows::Win32::UI::Shell::ShellExecuteW;
        use windows::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;
        unsafe {
            let _ = windows::Win32::System::Com::CoInitializeEx(
                None,
                windows::Win32::System::Com::COINIT_APARTMENTTHREADED | windows::Win32::System::Com::COINIT_DISABLE_OLE1DDE,
            );
            let r = ShellExecuteW(None, w!("open"), &HSTRING::from(target.as_str()), None, None, SW_SHOWNORMAL);
            // Menor o igual a 32 = error.
            if r.0 as usize <= 32 {
                eprintln!("No se pudo abrir {target} (código {})", r.0 as usize);
            }
        }
    });
}

fn builtin(what: &str, media: &mpsc::Sender<crate::media::Cmd>) {
    use windows::Win32::Foundation::{HWND, LPARAM, WPARAM};
    use windows::Win32::UI::WindowsAndMessaging::{PostMessageW, SC_MONITORPOWER, WM_SYSCOMMAND};
    match what {
        "mute" => {
            let _ = media.send(crate::media::Cmd::MuteToggle);
        }
        // 2 = apagar; se prende sola al mover el mouse o tocar una tecla.
        "monitor_off" => unsafe {
            let _ = PostMessageW(Some(HWND(0xffff as _)), WM_SYSCOMMAND, WPARAM(SC_MONITORPOWER as usize), LPARAM(2));
        },
        "lock" => unsafe {
            let _ = windows::Win32::System::Shutdown::LockWorkStation();
        },
        _ => {}
    }
}

// ---------- íconos de las apps ----------

fn icon_file(target: &str) -> Option<PathBuf> {
    use std::hash::{Hash, Hasher};
    let mut h = std::collections::hash_map::DefaultHasher::new();
    target.hash(&mut h);
    Some(dir()?.join("icons").join(format!("{:016x}.img", h.finish())))
}

pub fn icon_msg(id: &str, data: &[u8]) -> String {
    json!({ "t": "sc_icon", "id": id, "data": base64::engine::general_purpose::STANDARD.encode(data) }).to_string()
}

/// Íconos de las apps que todavía no están en memoria: del disco o de Windows (proceso aparte, ver
/// `extract_icons`). Hilo aparte; cada ícono nuevo se manda a los celulares en el acto.
pub fn refresh_icons(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>) {
    let todo: Vec<(String, String)> = {
        let s = shared.lock().unwrap();
        s.shortcuts
            .iter()
            .filter(|x| (x.kind == "app" || x.kind == "cmd") && !s.sc_icons.contains_key(&x.id))
            .filter_map(|x| Some((x.id.clone(), icon_source(x)?)))
            .collect()
    };
    if todo.is_empty() {
        return;
    }
    let _ = std::thread::Builder::new().name("icons".into()).stack_size(128 * 1024).spawn(move || {
        // Primero los guardados en disco; los que faltan, todos juntos en un proceso aparte.
        let mut missing = Vec::new();
        for (id, path) in todo {
            match icon_file(&path).and_then(|f| std::fs::read(f).ok()) {
                Some(d) => publish(&tx, &shared, &id, &d),
                None => missing.push((id, path)),
            }
        }
        let paths: Vec<String> = missing.iter().map(|(_, p)| p.clone()).collect();
        for ((id, path), data) in missing.iter().zip(extract_icons(&paths, 96)) {
            let Some(d) = data else { continue };
            if let Some(f) = icon_file(path) {
                let _ = f.parent().map(std::fs::create_dir_all);
                let _ = std::fs::write(f, &d);
            }
            publish(&tx, &shared, id, &d);
        }
    });
}

fn publish(tx: &broadcast::Sender<String>, shared: &Mutex<Shared>, id: &str, data: &[u8]) {
    let m = icon_msg(id, data);
    shared.lock().unwrap().sc_icons.insert(id.to_string(), m.clone());
    let _ = tx.send(m);
}

/// Íconos de varios archivos, sacados en un proceso aparte (`deckito --icons <px>`) que
/// termina al acabar: la miniatura de Windows carga extensiones del shell que, en el agente, dejarían
/// ~7 MB ocupados para siempre. Bloquea (llamar desde un hilo). Un `None` por archivo sin ícono.
pub fn extract_icons(paths: &[String], px: u32) -> Vec<Option<Vec<u8>>> {
    use std::io::{BufRead, Write};
    use std::os::windows::process::CommandExt;
    use std::process::{Command, Stdio};
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;

    let mut out = vec![None; paths.len()];
    if paths.is_empty() {
        return out;
    }
    let Ok(exe) = std::env::current_exe() else { return out };
    let Ok(mut child) = Command::new(exe)
        .arg("--icons")
        .arg(px.to_string())
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .creation_flags(CREATE_NO_WINDOW)
        .spawn()
    else {
        return out;
    };
    if let Some(mut stdin) = child.stdin.take() {
        // Una ruta por línea; al cerrar la entrada, el hijo sabe que no hay más.
        let _ = stdin.write_all(paths.join("\n").as_bytes());
    }
    if let Some(stdout) = child.stdout.take() {
        for (slot, line) in out.iter_mut().zip(std::io::BufReader::new(stdout).lines()) {
            let Ok(line) = line else { break };
            *slot = base64::engine::general_purpose::STANDARD.decode(line.trim()).ok().filter(|d| !d.is_empty());
        }
    }
    let _ = child.wait();
    out
}

/// `deckito --icons <px>`: lee rutas (una por línea) y escribe, una línea por ruta, el ícono
/// en base64 (vacía si no tiene). Lo usa `extract_icons`.
pub fn icons_main(px: u32) {
    use std::io::{BufRead, Write};
    unsafe {
        let _ = windows::Win32::System::Com::CoInitializeEx(None, windows::Win32::System::Com::COINIT_MULTITHREADED);
    }
    let stdin = std::io::stdin();
    let mut stdout = std::io::stdout().lock();
    for line in stdin.lock().lines() {
        let Ok(path) = line else { break };
        let b64 = thumbnail_at(path.trim(), px.clamp(16, 256))
            .map(|d| base64::engine::general_purpose::STANDARD.encode(d))
            .unwrap_or_default();
        if writeln!(stdout, "{b64}").and_then(|_| stdout.flush()).is_err() {
            break;
        }
    }
}

/// De qué archivo sacar el ícono: la ruta de la app o, si es un programa suelto (`calc.exe`), dónde
/// está en el PATH (como lo busca Windows). Las direcciones (`ms-settings:`) no tienen: usan el emoji.
fn icon_source(s: &Shortcut) -> Option<String> {
    if s.kind == "app" {
        return Some(s.target.clone());
    }
    let t = s.target.trim();
    if !t.to_ascii_lowercase().ends_with(".exe") || t.contains(['\\', '/', ':']) {
        return None;
    }
    let mut dirs: Vec<PathBuf> = std::env::var_os("PATH").map(|p| std::env::split_paths(&p).collect()).unwrap_or_default();
    if let Some(w) = std::env::var_os("SystemRoot") {
        dirs.insert(0, PathBuf::from(&w).join("System32"));
        dirs.insert(1, PathBuf::from(w));
    }
    dirs.into_iter().map(|d| d.join(t)).find(|p| p.is_file()).map(|p| p.to_string_lossy().into_owned())
}

/// Miniatura de Windows del archivo (el ícono de la app, PNG o BMP). Solo en el proceso `--icons`.
fn thumbnail_at(path: &str, px: u32) -> Option<Vec<u8>> {
    use windows::core::HSTRING;
    use windows::Storage::FileProperties::ThumbnailMode;
    use windows::Storage::Streams::DataReader;
    use windows::Storage::{StorageFile, StorageFolder};

    let thumb = if Path::new(path).is_dir() {
        StorageFolder::GetFolderFromPathAsync(&HSTRING::from(path)).ok()?.get().ok()?
            .GetThumbnailAsyncOverloadDefaultOptions(ThumbnailMode::SingleItem, px).ok()?.get().ok()?
    } else {
        StorageFile::GetFileFromPathAsync(&HSTRING::from(path)).ok()?.get().ok()?
            .GetThumbnailAsyncOverloadDefaultOptions(ThumbnailMode::SingleItem, px).ok()?.get().ok()?
    };
    let size = thumb.Size().ok()?;
    if size == 0 || size > ICON_MAX {
        return None;
    }
    // Windows suele dar un BMP sin comprimir (9 KB a 48 px): como PNG pesa 3–4 veces menos.
    if let Some(png) = to_png(&thumb) {
        return Some(png);
    }
    thumb.Seek(0).ok()?;
    let reader = DataReader::CreateDataReader(&thumb).ok()?;
    let n = reader.LoadAsync(size as u32).ok()?.get().ok()?;
    let mut buf = vec![0u8; n as usize];
    reader.ReadBytes(&mut buf).ok()?;
    Some(buf)
}

fn to_png(src: &windows::Storage::FileProperties::StorageItemThumbnail) -> Option<Vec<u8>> {
    use windows::Graphics::Imaging::{BitmapDecoder, BitmapEncoder};
    use windows::Storage::Streams::{DataReader, InMemoryRandomAccessStream};

    let dec = BitmapDecoder::CreateAsync(src).ok()?.get().ok()?;
    let bmp = dec.GetSoftwareBitmapAsync().ok()?.get().ok()?;
    let out = InMemoryRandomAccessStream::new().ok()?;
    let enc = BitmapEncoder::CreateAsync(BitmapEncoder::PngEncoderId().ok()?, &out).ok()?.get().ok()?;
    enc.SetSoftwareBitmap(&bmp).ok()?;
    enc.FlushAsync().ok()?.get().ok()?;
    let size = out.Size().ok()? as u32;
    let reader = DataReader::CreateDataReader(&out.GetInputStreamAt(0).ok()?).ok()?;
    let n = reader.LoadAsync(size).ok()?.get().ok()?;
    let mut buf = vec![0u8; n as usize];
    reader.ReadBytes(&mut buf).ok()?;
    Some(buf)
}

// ---------- apps instaladas (para elegir en el panel) ----------

/// Programas del menú Inicio (accesos .lnk/.url) y juegos de Steam instalados.
pub fn installed() -> Value {
    let mut apps: HashMap<String, String> = HashMap::new();
    for base in [std::env::var_os("ProgramData"), std::env::var_os("APPDATA")].into_iter().flatten() {
        let root = PathBuf::from(base).join(r"Microsoft\Windows\Start Menu\Programs");
        walk(&root, 0, &mut apps);
    }
    let mut apps: Vec<_> = apps.into_iter().map(|(name, path)| json!({ "name": name, "path": path })).collect();
    apps.sort_by_key(|a| a["name"].as_str().unwrap_or_default().to_lowercase());
    let mut steam = steam_games();
    steam.sort_by_key(|g| g["name"].as_str().unwrap_or_default().to_lowercase());
    json!({ "apps": apps, "steam": steam })
}

fn walk(dir: &Path, depth: u32, out: &mut HashMap<String, String>) {
    if depth > 4 {
        return;
    }
    let Ok(rd) = std::fs::read_dir(dir) else { return };
    for e in rd.flatten() {
        let p = e.path();
        if p.is_dir() {
            walk(&p, depth + 1, out);
            continue;
        }
        let ext = p.extension().and_then(|e| e.to_str()).unwrap_or_default().to_ascii_lowercase();
        if ext != "lnk" && ext != "url" {
            continue;
        }
        let name = p.file_stem().and_then(|s| s.to_str()).unwrap_or_default().to_string();
        let low = name.to_lowercase();
        if low.contains("uninstall") || low.contains("desinstalar") || low.contains("readme") {
            continue;
        }
        out.entry(name).or_insert_with(|| p.to_string_lossy().into_owned());
    }
}

fn steam_games() -> Vec<Value> {
    let Some(steam) = steam_path() else { return Vec::new() };
    let mut libs = vec![steam.clone()];
    if let Ok(vdf) = std::fs::read_to_string(steam.join(r"steamapps\libraryfolders.vdf")) {
        for (k, v) in vdf_pairs(&vdf) {
            if k == "path" {
                libs.push(PathBuf::from(v.replace("\\\\", "\\")));
            }
        }
    }
    let mut seen = std::collections::HashSet::new();
    let mut out = Vec::new();
    for lib in libs {
        let Ok(rd) = std::fs::read_dir(lib.join("steamapps")) else { continue };
        for e in rd.flatten() {
            let n = e.file_name().to_string_lossy().into_owned();
            if !(n.starts_with("appmanifest_") && n.ends_with(".acf")) {
                continue;
            }
            let Ok(acf) = std::fs::read_to_string(e.path()) else { continue };
            let pairs = vdf_pairs(&acf);
            let get = |key: &str| pairs.iter().find(|(k, _)| k == key).map(|(_, v)| v.clone());
            let (Some(id), Some(name)) = (get("appid"), get("name")) else { continue };
            // Redistribuibles y runtimes de Steam no son juegos.
            if id == "228980" || name.starts_with("Proton") || name.starts_with("Steam Linux Runtime") || !seen.insert(id.clone()) {
                continue;
            }
            out.push(json!({ "name": name, "appid": id }));
        }
    }
    out
}

/// Pares "clave" "valor" de un archivo VDF/ACF de Steam (lo justo para leer rutas, ids y nombres).
fn vdf_pairs(text: &str) -> Vec<(String, String)> {
    text.lines()
        .filter_map(|l| {
            let parts: Vec<&str> = l.split('"').collect();
            // ["\t\t", "clave", "\t\t", "valor", ""]
            (parts.len() >= 5).then(|| (parts[1].to_string(), parts[3].to_string()))
        })
        .collect()
}

pub fn steam_path() -> Option<PathBuf> {
    use windows::core::w;
    use windows::Win32::System::Registry::{RegGetValueW, HKEY_CURRENT_USER, RRF_RT_REG_SZ};
    let mut buf = [0u16; 520];
    let mut len = (buf.len() * 2) as u32;
    let ok = unsafe {
        RegGetValueW(HKEY_CURRENT_USER, w!(r"Software\Valve\Steam"), w!("SteamPath"), RRF_RT_REG_SZ, None, Some(buf.as_mut_ptr().cast()), Some(&mut len))
    };
    if ok.is_err() {
        let def = PathBuf::from(r"C:\Program Files (x86)\Steam");
        return def.exists().then_some(def);
    }
    let s = String::from_utf16_lossy(&buf[..(len as usize / 2).saturating_sub(1)]);
    Some(PathBuf::from(s.replace('/', "\\")))
}
