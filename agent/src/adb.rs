//! Celular por cable desde el panel: ver qué celulares hay conectados (con depuración USB),
//! instalarles/actualizarles la app y dejar hecho el `adb reverse` para que se conecten por USB.
//!
//! Usa `adb.exe`: el que ya haya (Android Studio, PATH) o, si no hay, las platform-tools de Google
//! bajadas una sola vez a `%APPDATA%\Deckito\platform-tools` (solo cuando se toca "Preparar").
//! Nada corre solo: se consulta mientras el panel está abierto (`GET /api/usb`).
//!
//! El APK es el del último Release de GitHub (`update::latest_apk`), verificado con su SHA-256 y
//! guardado en `%APPDATA%\Deckito\apk`. Android además exige que esté firmado igual que la app
//! que ya tenga instalada.

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use serde_json::{json, Value};

const PACKAGE: &str = "com.tomas.deckito";
const ACTIVITY: &str = "com.tomas.deckito/com.tomas.phonebox.MainActivity";
const TOOLS_URL: &str = "https://dl.google.com/android/repository/platform-tools-latest-windows.zip";

#[derive(Default)]
struct St {
    /// "" (sin buscar), "missing", "downloading", "ready", "error"
    setup: &'static str,
    setup_msg: String,
    adb: Option<PathBuf>,
    /// Último listado (para validar los serial que pide el panel).
    devices: Vec<Device>,
    /// Versión instalada por serial (y cuándo se miró).
    installed: HashMap<String, (Option<String>, Instant)>,
    /// Qué se está haciendo con cada celular ("Instalando…") o el último resultado.
    busy: HashMap<String, String>,
    result: HashMap<String, (bool, String)>,
    /// Celulares a los que ya se les hizo `adb reverse`.
    reversed: HashSet<String>,
    /// Nombre comercial por serial ("POCO F7 Pro" en vez de "24117RK2CG").
    names: HashMap<String, String>,
}

/// Nombre comercial (Xiaomi/Samsung/… lo guardan en distintas propiedades).
fn market_name(adb: &PathBuf, serial: &str) -> Option<String> {
    for prop in ["ro.product.marketname", "ro.config.marketing_name", "ro.product.vendor.marketname"] {
        let v = adb_cmd(adb, &["-s", serial, "shell", "getprop", prop], Duration::from_secs(5)).ok()?;
        let v = v.trim();
        if !v.is_empty() && v.len() < 60 && !v.contains("error") {
            return Some(v.to_string());
        }
    }
    None
}

#[derive(Clone)]
struct Device {
    serial: String,
    state: String,
    model: String,
}

static ST: Mutex<Option<St>> = Mutex::new(None);

fn with<R>(f: impl FnOnce(&mut St) -> R) -> R {
    let mut g = ST.lock().unwrap();
    f(g.get_or_insert_with(St::default))
}

fn tools_dir() -> Option<PathBuf> {
    Some(crate::data_dir()?.join("platform-tools"))
}

/// El adb que haya: el de Deckito, el de Android Studio o el del PATH.
fn find_adb() -> Option<PathBuf> {
    // Primero el que ya use la persona (dos adb de versiones distintas se cierran el servidor entre sí).
    let mut c: Vec<PathBuf> = Vec::new();
    if let Ok(l) = std::env::var("LOCALAPPDATA") {
        c.push(PathBuf::from(l).join("Android\\Sdk\\platform-tools\\adb.exe"));
    }
    for v in ["ANDROID_HOME", "ANDROID_SDK_ROOT"] {
        if let Ok(h) = std::env::var(v) {
            c.push(PathBuf::from(h).join("platform-tools\\adb.exe"));
        }
    }
    if let Ok(path) = std::env::var("PATH") {
        c.extend(std::env::split_paths(&path).map(|p| p.join("adb.exe")));
    }
    if let Some(d) = tools_dir() {
        c.push(d.join("adb.exe"));
    }
    c.into_iter().find(|p| p.is_file())
}

fn adb_cmd(adb: &PathBuf, args: &[&str], timeout: Duration) -> Result<String, String> {
    let mut cmd = Command::new(adb);
    cmd.args(args).stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::piped());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    let mut child = cmd.spawn().map_err(|e| format!("no se pudo correr adb: {e}"))?;
    // La salida se lee en hilos aparte: si nadie lee, adb se traba con el pipe lleno.
    let read = |r: Option<Box<dyn std::io::Read + Send>>| {
        std::thread::Builder::new().stack_size(64 * 1024).spawn(move || {
            let mut v = Vec::new();
            if let Some(mut r) = r {
                let _ = r.read_to_end(&mut v);
            }
            v
        })
    };
    let out_t = read(child.stdout.take().map(|s| Box::new(s) as Box<dyn std::io::Read + Send>)).map_err(|e| e.to_string())?;
    let err_t = read(child.stderr.take().map(|s| Box::new(s) as Box<dyn std::io::Read + Send>)).map_err(|e| e.to_string())?;
    // Esperar con tope (un celular colgado no tiene que trabar el panel).
    let start = Instant::now();
    loop {
        match child.try_wait() {
            Ok(Some(_)) => break,
            Ok(None) if start.elapsed() > timeout => {
                let _ = child.kill();
                return Err("adb no respondió a tiempo".into());
            }
            Ok(None) => std::thread::sleep(Duration::from_millis(50)),
            Err(e) => return Err(e.to_string()),
        }
    }
    let mut text = String::from_utf8_lossy(&out_t.join().unwrap_or_default()).into_owned();
    text.push_str(&String::from_utf8_lossy(&err_t.join().unwrap_or_default()));
    Ok(text)
}

/// "SERIAL  device product:x model:POCO_F7_Pro device:y transport_id:1"
fn parse_devices(text: &str) -> Vec<Device> {
    text.lines()
        .skip_while(|l| !l.starts_with("List of devices"))
        .skip(1)
        .filter_map(|l| {
            let mut it = l.split_whitespace();
            let serial = it.next()?.to_string();
            let state = it.next()?.to_string();
            let model = l.split_whitespace().find_map(|w| w.strip_prefix("model:")).unwrap_or("").replace('_', " ");
            Some(Device { serial, state, model })
        })
        .collect()
}

fn kind(serial: &str) -> &'static str {
    if serial.starts_with("emulator-") {
        "emulador"
    } else if serial.contains(':') || serial.contains("._adb-tls") {
        "wifi"
    } else {
        "usb"
    }
}

/// Versión de Deckito instalada en ese celular (None = no está).
fn installed_version(adb: &PathBuf, serial: &str) -> Option<String> {
    let out = adb_cmd(adb, &["-s", serial, "shell", "dumpsys", "package", PACKAGE], Duration::from_secs(8)).ok()?;
    out.lines().find_map(|l| l.trim().strip_prefix("versionName=")).map(|v| v.trim().to_string())
}

/// Estado para el panel. Lista los celulares (bloquea: `spawn_blocking`).
pub fn status(agent_port: u16) -> Value {
    let adb = with(|s| {
        if s.adb.is_none() {
            s.adb = find_adb();
        }
        s.adb.clone()
    });
    let Some(adb) = adb else {
        let (setup, msg) = with(|s| (if s.setup.is_empty() || s.setup == "ready" { "missing" } else { s.setup }, s.setup_msg.clone()));
        return json!({ "adb": setup, "msg": msg, "devices": [] });
    };
    let devices = match adb_cmd(&adb, &["devices", "-l"], Duration::from_secs(15)) {
        Ok(t) => parse_devices(&t),
        Err(e) => return json!({ "adb": "error", "msg": e, "devices": [] }),
    };
    let mut list = Vec::new();
    for d in &devices {
        let ready = d.state == "device";
        // Celular nuevo: túnel para que la app se conecte por cable (y se vincule para Wi-Fi sola).
        if ready && with(|s| s.reversed.insert(d.serial.clone())) {
            let _ = adb_cmd(&adb, &["-s", &d.serial, "reverse", "tcp:8765", &format!("tcp:{agent_port}")], Duration::from_secs(5));
        }
        let installed = if ready {
            let cached = with(|s| s.installed.get(&d.serial).filter(|(_, t)| t.elapsed() < Duration::from_secs(15)).map(|(v, _)| v.clone()));
            cached.unwrap_or_else(|| {
                let v = installed_version(&adb, &d.serial);
                with(|s| s.installed.insert(d.serial.clone(), (v.clone(), Instant::now())));
                v
            })
        } else {
            None
        };
        let (busy, result) = with(|s| (s.busy.get(&d.serial).cloned(), s.result.get(&d.serial).cloned()));
        let mut model = if d.model.is_empty() { "Android".to_string() } else { d.model.clone() };
        if ready {
            let known = with(|s| s.names.get(&d.serial).cloned());
            let name = known.unwrap_or_else(|| {
                let n = market_name(&adb, &d.serial).unwrap_or_default();
                with(|s| s.names.insert(d.serial.clone(), n.clone()));
                n
            });
            if !name.is_empty() {
                model = name;
            }
        }
        list.push(json!({
            "serial": d.serial,
            "model": model,
            "state": d.state,
            "kind": kind(&d.serial),
            "installed": installed,
            "busy": busy,
            "result": result.map(|(ok, msg)| json!({ "ok": ok, "msg": msg })),
        }));
    }
    with(|s| {
        // Los que se desconectaron: olvidar el túnel (al volver se rehace).
        s.reversed.retain(|r| devices.iter().any(|d| &d.serial == r && d.state == "device"));
        s.devices = devices;
    });
    let apk = crate::update::cached_latest();
    json!({ "adb": "ready", "devices": list, "apk": apk })
}

/// Baja las platform-tools de Google (solo adb y sus DLL). Bloquea.
pub fn setup() -> Result<(), String> {
    let dir = tools_dir().ok_or("sin carpeta de datos")?;
    with(|s| {
        s.setup = "downloading";
        s.setup_msg.clear();
    });
    let r = (|| {
        let base = crate::data_dir().ok_or("sin carpeta de datos")?;
        std::fs::create_dir_all(&base).map_err(|e| e.to_string())?;
        let zip = base.join("platform-tools.zip");
        let conf = format!("url = {}\nlocation\nmax-time = 300\noutput = {}\n", crate::curl::quote(TOOLS_URL), crate::curl::quote(&zip.to_string_lossy()));
        let (code, _) = crate::curl::run(&conf)?;
        if code != 200 {
            return Err(format!("no se pudo bajar adb de Google (código {code})"));
        }
        // tar.exe viene con Windows 10/11 y abre .zip. Solo lo necesario.
        // Por ruta completa: el `tar` de Git (si está en el PATH) no abre .zip.
        let sys = std::env::var("SystemRoot").unwrap_or_else(|_| "C:\\Windows".into());
        let mut cmd = Command::new(PathBuf::from(sys).join("System32\\tar.exe"));
        cmd.arg("-xf").arg(&zip).arg("-C").arg(&base)
            .args(["platform-tools/adb.exe", "platform-tools/AdbWinApi.dll", "platform-tools/AdbWinUsbApi.dll"])
            .stdout(Stdio::null()).stderr(Stdio::null());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        let ok = cmd.status().map(|s| s.success()).unwrap_or(false);
        let _ = std::fs::remove_file(&zip);
        if !ok || !dir.join("adb.exe").is_file() {
            return Err("no se pudo descomprimir adb".into());
        }
        Ok(())
    })();
    with(|s| match &r {
        Ok(()) => {
            s.setup = "ready";
            s.adb = Some(dir.join("adb.exe"));
        }
        Err(e) => {
            s.setup = "error";
            s.setup_msg = e.clone();
        }
    });
    r
}

/// Baja (o reusa) el APK del último Release, verificado. Bloquea.
fn get_apk() -> Result<PathBuf, String> {
    let (version, url, sha) = crate::update::latest_apk().ok_or("no encontré el APK en el último Release de GitHub")?;
    let dir = crate::data_dir().ok_or("sin carpeta de datos")?.join("apk");
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let file = dir.join(format!("deckito-{version}.apk"));
    let hash = |b: &[u8]| ring::digest::digest(&ring::digest::SHA256, b).as_ref().iter().map(|x| format!("{x:02x}")).collect::<String>();
    if let (Ok(b), Some(want)) = (std::fs::read(&file), sha.as_deref()) {
        if hash(&b) == want {
            return Ok(file);
        }
    }
    // Versiones viejas: afuera.
    if let Ok(rd) = std::fs::read_dir(&dir) {
        for e in rd.flatten() {
            let _ = std::fs::remove_file(e.path());
        }
    }
    let conf = format!("url = {}\nlocation\nmax-time = 300\noutput = {}\n", crate::curl::quote(&url), crate::curl::quote(&file.to_string_lossy()));
    let (code, _) = crate::curl::run(&conf)?;
    if code != 200 {
        return Err(format!("no se pudo bajar la app de GitHub (código {code})"));
    }
    let b = std::fs::read(&file).map_err(|e| e.to_string())?;
    if !b.starts_with(b"PK") || sha.as_deref().is_some_and(|w| hash(&b) != w) {
        let _ = std::fs::remove_file(&file);
        return Err("la app bajada no coincide con la publicada".into());
    }
    Ok(file)
}

/// Explica los errores típicos de `adb install`.
fn install_error(out: &str) -> String {
    if out.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE") || out.contains("signatures do not match") {
        "La app que tiene el celular está firmada distinto (instalada desde Android Studio). Usá «Reinstalar»: se borra y se instala de nuevo (hay que volver a vincular).".into()
    } else if out.contains("INSTALL_FAILED_USER_RESTRICTED") {
        "El celular no deja instalar por USB. En Xiaomi/POCO: Opciones de desarrollador → activá «Instalar vía USB» (y aceptá el aviso en el celular).".into()
    } else if out.contains("INSTALL_FAILED_VERSION_DOWNGRADE") {
        "El celular ya tiene una versión más nueva.".into()
    } else if out.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE") {
        "El celular no tiene espacio.".into()
    } else {
        let line = out.lines().rev().find(|l| l.contains("Failure") || l.contains("failed") || l.contains("error")).unwrap_or(out.trim());
        format!("No se pudo instalar: {}", line.chars().take(200).collect::<String>())
    }
}

/// Acción sobre un celular del último listado: "install", "reinstall" (desinstalar primero), "open".
/// Corre en un hilo aparte; el resultado se ve en `status`.
pub fn action(action: &str, serial: &str) -> Result<(), String> {
    let (adb, known) = with(|s| (s.adb.clone(), s.devices.iter().any(|d| d.serial == serial && d.state == "device")));
    let adb = adb.ok_or("adb no está listo")?;
    if !known {
        return Err("ese celular no está conectado".into());
    }
    if with(|s| s.busy.contains_key(serial)) {
        return Err("ya se está instalando".into());
    }
    let serial = serial.to_string();
    let action = action.to_string();
    if action == "open" {
        adb_cmd(&adb, &["-s", &serial, "shell", "am", "start", "-n", ACTIVITY], Duration::from_secs(8))?;
        return Ok(());
    }
    if action != "install" && action != "reinstall" {
        return Err("acción inválida".into());
    }
    with(|s| {
        s.busy.insert(serial.clone(), "Bajando la app…".into());
        s.result.remove(&serial);
    });
    let _ = std::thread::Builder::new().name("instalar".into()).stack_size(256 * 1024).spawn(move || {
        let r = (|| {
            let apk = get_apk()?;
            if action == "reinstall" {
                with(|s| s.busy.insert(serial.clone(), "Desinstalando la anterior…".into()));
                let _ = adb_cmd(&adb, &["-s", &serial, "uninstall", PACKAGE], Duration::from_secs(60));
            }
            with(|s| s.busy.insert(serial.clone(), "Instalando… (mirá el celular por si pide confirmar)".into()));
            let apk_s = apk.to_string_lossy().into_owned();
            let out = adb_cmd(&adb, &["-s", &serial, "install", "-r", &apk_s], Duration::from_secs(180))?;
            if !out.contains("Success") {
                return Err(install_error(&out));
            }
            let _ = adb_cmd(&adb, &["-s", &serial, "shell", "am", "start", "-n", ACTIVITY], Duration::from_secs(8));
            Ok(())
        })();
        with(|s| {
            s.busy.remove(&serial);
            s.installed.remove(&serial);
            // Que se rehaga el túnel (al reinstalar se pierde).
            s.reversed.remove(&serial);
            s.result.insert(serial.clone(), match r {
                Ok(()) => (true, "App instalada y abierta.".into()),
                Err(e) => (false, e),
            });
        });
    });
    Ok(())
}

#[cfg(test)]
mod tests {
    #[test]
    fn devices() {
        let t = "* daemon started successfully\nList of devices attached\n\
                 abc123   device product:x model:POCO_F7_Pro device:y transport_id:1\n\
                 192.168.1.9:37673 unauthorized transport_id:2\n\n";
        let d = super::parse_devices(t);
        assert_eq!(d.len(), 2);
        assert_eq!(d[0].model, "POCO F7 Pro");
        assert_eq!(d[1].state, "unauthorized");
        assert_eq!(super::kind(&d[1].serial), "wifi");
        assert_eq!(super::kind(&d[0].serial), "usb");
    }
}
