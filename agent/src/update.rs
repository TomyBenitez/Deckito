//! Actualización automática del agente desde los Releases de GitHub.
//!
//! 20 s después de arrancar y cada 6 h pregunta por el último Release (`releases/latest`, con
//! `curl.exe` como el resto de los pedidos a internet). Si hay una versión más nueva:
//! 1. baja `deckito.exe` al lado del actual (`deckito.new.exe`) y verifica su SHA-256 con el que
//!    publica GitHub (`digest` del asset);
//! 2. renombra el que está corriendo a `deckito.old.exe` (Windows deja renombrar un .exe en uso),
//!    pone el nuevo en su lugar y lo arranca con `--updated`;
//! 3. este proceso sale. El nuevo espera a que se libere el puerto, borra el viejo y avisa.
//!
//! Solo se baja de `github.com/TomyBenitez/Deckito/releases/download/…`. Si el .exe es uno
//! compilado a mano (`target\release`), solo avisa: no pisa lo que se está desarrollando.

use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::Duration;

use serde_json::{json, Value};

const REPO: &str = "TomyBenitez/Deckito";
const EXE_ASSET: &str = "deckito.exe";
const FIRST_CHECK: Duration = Duration::from_secs(20);
const EVERY: Duration = Duration::from_secs(6 * 3600);

pub const CURRENT: &str = env!("CARGO_PKG_VERSION");

#[derive(Default, Clone)]
struct Info {
    /// idle, checking, up_to_date, available, downloading, error
    status: &'static str,
    latest: Option<String>,
    msg: String,
    /// Release encontrado: url del .exe y su sha256 (si GitHub lo publica).
    exe: Option<(String, Option<String>)>,
    /// El .apk del mismo Release (para instalarlo por cable desde el panel, ver adb.rs).
    apk: Option<(String, Option<String>)>,
    page: Option<String>,
}

/// Última versión publicada que se conoce (sin salir a internet).
pub fn cached_latest() -> Option<String> {
    get().latest
}

/// El APK del último Release: (versión, url, sha256). Si todavía no se buscó, busca (bloquea).
pub fn latest_apk() -> Option<(String, String, Option<String>)> {
    if get().apk.is_none() {
        check();
    }
    let i = get();
    let (url, sha) = i.apk?;
    Some((i.latest?, url, sha))
}

static INFO: Mutex<Option<Info>> = Mutex::new(None);

fn set(f: impl FnOnce(&mut Info)) {
    let mut g = INFO.lock().unwrap();
    f(g.get_or_insert_with(Info::default));
}

fn get() -> Info {
    INFO.lock().unwrap().clone().unwrap_or_default()
}

/// El .exe es uno compilado a mano (cargo): no se reemplaza solo.
pub fn is_dev_build() -> bool {
    std::env::current_exe()
        .map(|p| {
            let s = p.to_string_lossy().to_ascii_lowercase();
            s.contains("\\target\\release\\") || s.contains("\\target\\debug\\")
        })
        .unwrap_or(true)
}

/// Estado para el panel (`GET /api/update`).
pub fn status_json() -> Value {
    let i = get();
    json!({
        "current": CURRENT,
        "latest": i.latest,
        "status": if i.status.is_empty() { "idle" } else { i.status },
        "msg": i.msg,
        "page": i.page,
        "dev": is_dev_build(),
    })
}

fn parse_version(s: &str) -> Option<(u32, u32, u32)> {
    let s = s.trim().trim_start_matches(['v', 'V']);
    let mut it = s.split(['.', '-', '+']).map(|p| p.parse::<u32>().ok());
    Some((it.next()??, it.next().flatten().unwrap_or(0), it.next().flatten().unwrap_or(0)))
}

fn newer(latest: &str, current: &str) -> bool {
    matches!((parse_version(latest), parse_version(current)), (Some(l), Some(c)) if l > c)
}

/// Pregunta por el último Release. Bloquea (curl): llamar desde `spawn_blocking`.
/// Devuelve true si hay una versión más nueva con .exe para bajar.
pub fn check() -> bool {
    set(|i| {
        i.status = "checking";
        i.msg.clear();
    });
    let conf = format!(
        "url = {}\nheader = \"Accept: application/vnd.github+json\"\nheader = \"User-Agent: Deckito/{CURRENT}\"\n",
        crate::curl::quote(&format!("https://api.github.com/repos/{REPO}/releases/latest"))
    );
    let res = crate::curl::run(&conf).and_then(|(code, body)| {
        if code != 200 {
            return Err(format!("GitHub respondió {code}"));
        }
        serde_json::from_slice::<Value>(&body).map_err(|e| e.to_string())
    });
    let v = match res {
        Ok(v) => v,
        Err(e) => {
            set(|i| {
                i.status = "error";
                i.msg = format!("No se pudo buscar actualizaciones: {e}");
            });
            return false;
        }
    };
    let tag = v["tag_name"].as_str().unwrap_or("").to_string();
    let prefix = format!("https://github.com/{REPO}/releases/download/");
    let asset = |pick: &dyn Fn(&str) -> bool| {
        v["assets"].as_array().into_iter().flatten().find(|a| a["name"].as_str().is_some_and(pick)).and_then(|a| {
            let url = a["browser_download_url"].as_str()?.to_string();
            if !url.starts_with(&prefix) {
                return None;
            }
            let sha = a["digest"].as_str().and_then(|d| d.strip_prefix("sha256:")).map(str::to_ascii_lowercase);
            Some((url, sha))
        })
    };
    let exe = asset(&|n| n == EXE_ASSET);
    let apk = asset(&|n| n.ends_with(".apk"));
    let is_newer = newer(&tag, CURRENT) && exe.is_some();
    set(|i| {
        i.latest = parse_version(&tag).map(|(a, b, c)| format!("{a}.{b}.{c}"));
        i.page = v["html_url"].as_str().map(str::to_string);
        i.exe = exe;
        i.apk = apk;
        i.status = if is_newer { "available" } else { "up_to_date" };
    });
    is_newer
}

/// Baja el .exe nuevo, lo pone en lugar del actual y lo arranca. Si sale bien, este proceso termina.
/// Bloquea: llamar desde `spawn_blocking`.
pub fn apply() -> Result<(), String> {
    if is_dev_build() {
        return Err("Este Deckito está compilado a mano (target\\release): actualizalo con git pull y cargo build.".into());
    }
    let Some((url, sha)) = get().exe else { return Err("No hay una versión nueva para bajar.".into()) };
    set(|i| {
        i.status = "downloading";
        i.msg.clear();
    });
    let r = download_and_swap(&url, sha.as_deref());
    if let Err(e) = &r {
        set(|i| {
            i.status = "error";
            i.msg = e.clone();
        });
    }
    r
}

fn sibling(exe: &Path, name: &str) -> PathBuf {
    exe.with_file_name(name)
}

fn download_and_swap(url: &str, sha: Option<&str>) -> Result<(), String> {
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    let new = sibling(&exe, "deckito.new.exe");
    let old = sibling(&exe, "deckito.old.exe");
    let _ = std::fs::remove_file(&new);
    let conf = format!(
        "url = {}\nlocation\nmax-time = 300\noutput = {}\nheader = \"User-Agent: Deckito/{CURRENT}\"\n",
        crate::curl::quote(url),
        crate::curl::quote(&new.to_string_lossy())
    );
    let (code, _) = crate::curl::run(&conf)?;
    if code != 200 {
        let _ = std::fs::remove_file(&new);
        return Err(format!("La descarga falló (código {code})."));
    }
    let bytes = std::fs::read(&new).map_err(|e| format!("No se pudo leer la descarga: {e}"))?;
    // Un .exe de verdad (MZ) y de un tamaño razonable.
    if bytes.len() < 200_000 || !bytes.starts_with(b"MZ") {
        let _ = std::fs::remove_file(&new);
        return Err("La descarga no es un programa válido.".into());
    }
    if let Some(want) = sha {
        let got: String = ring::digest::digest(&ring::digest::SHA256, &bytes).as_ref().iter().map(|b| format!("{b:02x}")).collect();
        if got != want {
            let _ = std::fs::remove_file(&new);
            return Err("La descarga no coincide con la publicada (SHA-256 distinto).".into());
        }
    }
    drop(bytes);
    // Cambiar: el que corre pasa a .old (se puede renombrar aunque esté en uso) y el nuevo a su lugar.
    let _ = std::fs::remove_file(&old);
    std::fs::rename(&exe, &old).map_err(|e| format!("No se pudo reemplazar el programa ({e}). ¿Está en una carpeta protegida?"))?;
    if let Err(e) = std::fs::rename(&new, &exe) {
        let _ = std::fs::rename(&old, &exe);
        return Err(format!("No se pudo poner la versión nueva: {e}"));
    }
    let mut cmd = std::process::Command::new(&exe);
    cmd.arg("--updated").arg("--autostart");
    if let Err(e) = cmd.spawn() {
        // Volver atrás para no quedar sin programa que arranque.
        let _ = std::fs::rename(&exe, &new);
        let _ = std::fs::rename(&old, &exe);
        return Err(format!("No se pudo arrancar la versión nueva: {e}"));
    }
    println!("Actualizado: arrancó la versión nueva, cierro esta.");
    crate::tray::remove();
    std::process::exit(0);
}

/// Al arrancar: borra lo que quedó de una actualización (el viejo todavía puede estar cerrándose).
pub fn cleanup(just_updated: bool) {
    let Ok(exe) = std::env::current_exe() else { return };
    let old = sibling(&exe, "deckito.old.exe");
    let new = sibling(&exe, "deckito.new.exe");
    let _ = std::fs::remove_file(&new);
    if !old.exists() {
        return;
    }
    let _ = std::thread::Builder::new().name("limpieza".into()).stack_size(64 * 1024).spawn(move || {
        for _ in 0..20 {
            if std::fs::remove_file(&old).is_ok() || !old.exists() {
                break;
            }
            std::thread::sleep(Duration::from_millis(500));
        }
    });
    if just_updated {
        crate::tray::notify("Deckito se actualizó", &format!("Ahora tenés la versión {CURRENT}."));
    }
}

/// Busca actualizaciones de vez en cuando y, si no es una versión compilada a mano, se actualiza sola.
pub async fn run_loop() {
    tokio::time::sleep(FIRST_CHECK).await;
    loop {
        let available = tokio::task::spawn_blocking(check).await.unwrap_or(false);
        if available {
            let v = get().latest.unwrap_or_default();
            if is_dev_build() {
                println!("Hay una versión nueva de Deckito ({v}); esta es compilada a mano, no se reemplaza.");
            } else {
                println!("Versión nueva {v}: actualizando…");
                if let Ok(Err(e)) = tokio::task::spawn_blocking(apply).await {
                    eprintln!("{e}");
                    crate::tray::notify("No se pudo actualizar Deckito", &e);
                }
            }
        }
        tokio::time::sleep(EVERY).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn versions() {
        assert!(newer("v0.3.0", "0.2.0"));
        assert!(newer("v1.0", "0.9.9"));
        assert!(!newer("v0.2.0", "0.2.0"));
        assert!(!newer("v0.1.9", "0.2.0"));
        assert!(!newer("algo", "0.2.0"));
    }
}
