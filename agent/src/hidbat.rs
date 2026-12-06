//! Batería de mouse, teclados y auriculares con receptor 2.4 GHz, que Windows no conoce: cada
//! familia la da por un canal HID propio del fabricante. Se habla con la colección HID "vendor" del
//! receptor (sin drivers ni permisos especiales) y **solo se mandan pedidos de lectura**.
//!
//! Familias (la misma familia la usan muchas marcas):
//! - **Compx, 17 bytes** (mouse: Redragon K1NG Pro/M913/M916, VXE, ATK, Lamzu, MCHOSE…): página
//!   FF02 uso 0002, report 0x08. `08 03 …` = estado del receptor; `08 04 …` = batería. Los 17
//!   bytes suman 0x55. Respuesta `08 04`: byte 6 = %, byte 7 = enchufado, 8–9 = mV.
//!   (Protocolo de crian/ampere, anany1702/lamzu-ctl y ferloom/Wireless-Device-Battery-Monitor.)
//! - **Aula, 20 bytes** (teclados: Redragon Eisa Pro, Aula F99, RK R75, MCHOSE…): página FF02/FF04
//!   uso 0002, report 0x13, comando 0x4A; byte 19 = suma de los anteriores. Respuesta: byte 5 = %,
//!   byte 6 >> 4 = cargando. (ferloom/Wireless-Device-Battery-Monitor, `aula.rs`.)
//! - **Logitech HID++ 2.0** (receptores Lightspeed/Unifying/Bolt y equipos por cable): página FF00
//!   uso 0002, report largo 0x11 `[11, equipo, feature, función<<4 | sw, …]`. Root (feature 0)
//!   función 0 = índice de una feature por su número. Batería: 0x1004 (unificada, función 1),
//!   0x1000 (estado, %), 0x1001 (voltaje en mV → % aproximado). Nombre y tipo: 0x0005.
//!   (Mismo protocolo que Solaar / libratbag.) Equipo 1–6 detrás de un receptor, 0xFF por cable.
//! - **Corsair VOID / HS** (auriculares): página FFC5 uso 0001, se manda `C9 64` y contesta el
//!   report 0x64: byte 2 = % (bit 7 = batería baja), byte 4 = estado (1–2 normal, 3 cargando,
//!   0/4 apagado). (HeadsetControl, `corsair_void.c`.)
//! - **GameSir** (joysticks con receptor: Nova Lite 2 = 3537:1098 en modo XInput): página FF7A,
//!   reports de 65 bytes con id 0. Se manda `00 01 01 00…`; contesta un frame con byte 1 = 01 y
//!   byte 19 = % (0xFF = cargando, sin %). El receptor también manda solo frames `F4 00` (se
//!   ignoran). Sin respuesta = joystick apagado. (AJAY0406/Gamesir-Nova-2-Lite-Battery-Detection y
//!   ferloom/Wireless-Device-Battery-Monitor #826.)
//!
//! Probado en la PC de Tomás: K1NG Pro (3554:F5D5) 80 %, Eisa Pro (3554:FA09) 95 %.
//! GameSir Nova Lite 2 (3537:1098): 31 %.
//! Logitech y Corsair: sin probar con el equipo real (marcos verificados contra las fuentes).
//! Un mouse quieto se duerme y no contesta: se muestra el último valor conocido (hasta 2 h).

use std::collections::HashMap;
use std::sync::Mutex;
use std::time::{Duration, Instant};

#[derive(Clone, Debug)]
pub struct Reading {
    pub name: String,
    /// None = dormido sin un valor conocido todavía (moverlo lo despierta).
    pub level: Option<u8>,
    pub charging: bool,
    pub kind: &'static str,
}

/// Fabricantes con el protocolo Compx de 17 bytes.
const COMPX_VIDS: &[u16] = &[0x3554, 0x373B, 0x260D, 0x33E4, 0x37B0];
/// Receptores de teclado con el protocolo Aula (algunos tienen VID de Compx).
const AULA: &[(u16, u16)] = &[(0x3554, 0xFA09), (0x3554, 0xFB40), (0x41E4, 0x2001), (0x41E4, 0x2004), (0x258A, 0x01BB)];
const LOGITECH: u16 = 0x046D;
const CORSAIR: u16 = 0x1B1C;
const GAMESIR: u16 = 0x3537;
/// Auriculares Corsair con el protocolo VOID (además, cualquiera cuyo nombre diga "void").
const CORSAIR_VOID: &[u16] = &[
    0x1B27, 0x1B23, 0x1B2A, 0x0A14, 0x0A16, 0x0A17, 0x0A1A, 0x0A1C, 0x0A38, 0x0A4F, 0x0A51, 0x0A52, 0x0A55, 0x0A56,
];

/// No preguntar más seguido que esto (cada pedido despierta al dispositivo y gasta batería).
const MIN_EVERY: Duration = Duration::from_secs(120);
/// Joysticks: preguntar no los despierta (o están prendidos o no contestan), así que se mira más
/// seguido para que aparezcan enseguida al prenderlos.
const MIN_EVERY_GAMEPAD: Duration = Duration::from_secs(20);
/// Último valor que contestó cada dispositivo: se muestra mientras duerme.
const KEEP: Duration = Duration::from_secs(2 * 3600);

#[derive(Clone, Copy, PartialEq, Debug)]
enum Family {
    Compx,
    Aula,
    Logitech,
    Corsair,
    GameSir,
}

/// Lo que contestó un dispositivo.
#[derive(Debug, PartialEq)]
pub enum Got {
    Level(u8, bool),
    /// El receptor contestó pero el dispositivo no (dormido).
    Asleep,
    /// Apagado o desconectado: no se muestra.
    Off,
    /// Cargando sin decir cuánto: queda el último % conocido, marcado como cargando.
    Charging,
    /// Nada (no se sabe): queda el último valor.
    Nothing,
}

/// Respuesta de un dispositivo detrás de un receptor (`sub` = número de equipo).
pub struct Answer {
    sub: u8,
    name: Option<String>,
    kind: Option<&'static str>,
    got: Got,
}

impl Answer {
    fn one(got: Got) -> Vec<Answer> {
        vec![Answer { sub: 0, name: None, kind: None, got }]
    }
}

struct Known {
    name: Option<String>,
    kind: &'static str,
    level: Option<u8>,
    charging: bool,
    at: Instant,
}

#[derive(Default)]
struct Cache {
    known: HashMap<String, Known>,
    asked: HashMap<String, Instant>,
}

static CACHE: Mutex<Option<Cache>> = Mutex::new(None);

fn compx_req(cmd: u8) -> [u8; 17] {
    let mut q = [0u8; 17];
    q[0] = 0x08;
    q[1] = cmd;
    let sum: u8 = q[..16].iter().fold(0u8, |a, b| a.wrapping_add(*b));
    q[16] = 0x55u8.wrapping_sub(sum);
    q
}

fn compx_ok(r: &[u8], cmd: u8) -> bool {
    r.len() >= 17 && r[0] == 0x08 && r[1] == cmd && r[..17].iter().fold(0u8, |a, b| a.wrapping_add(*b)) == 0x55
}

fn aula_req(packets: u8) -> [u8; 20] {
    let mut q = [0u8; 20];
    q[0] = 0x13;
    q[1] = 0x4A;
    q[2] = packets;
    q[19] = q[..19].iter().fold(0u8, |a, b| a.wrapping_add(*b));
    q
}

/// (%, cargando) de una respuesta Aula.
fn aula_parse(r: &[u8]) -> Option<(u8, bool)> {
    if r.len() < 20 || r[0] != 0x13 || r[1] & 0x7F != 0x4A || r[2..19].iter().all(|b| *b == 0) {
        return None;
    }
    let sum = r[..19].iter().fold(0u8, |a, b| a.wrapping_add(*b));
    let mchose = r[19] == 0 && r[2] == 1 && r[3] == 0;
    if r[19] != sum && !mchose {
        return None;
    }
    (1..=100).contains(&r[5]).then_some((r[5], r[6] >> 4 == 1))
}

/// Pedido HID++ 2.0 largo.
const LOGI_SW: u8 = 0x0D;

fn logi_req(idx: u8, feat: u8, func: u8, params: &[u8]) -> [u8; 20] {
    let mut q = [0u8; 20];
    q[0] = 0x11;
    q[1] = idx;
    q[2] = feat;
    q[3] = (func << 4) | LOGI_SW;
    let n = params.len().min(16);
    q[4..4 + n].copy_from_slice(&params[..n]);
    q
}

/// Respuesta (o error 0xFF) a un pedido `q`.
fn logi_answers(q: &[u8; 20], r: &[u8]) -> bool {
    r.len() >= 7 && r[0] == 0x11 && r[1] == q[1] && ((r[2] == q[2] && r[3] == q[3]) || (r[2] == 0xFF && r[3] == q[2] && r[4] == q[3]))
}

/// % aproximado por el voltaje (feature 0x1001). Pila AA (< 2,5 V) o batería de litio.
fn volt_pct(mv: u16) -> u8 {
    const AA: &[(u16, u8)] = &[(1500, 100), (1400, 80), (1300, 55), (1200, 30), (1100, 10), (1000, 0)];
    const LIPO: &[(u16, u8)] = &[
        (4186, 100), (4067, 90), (3989, 80), (3922, 70), (3859, 60), (3811, 50), (3778, 40),
        (3751, 30), (3717, 20), (3671, 10), (3646, 5), (3579, 2), (3500, 0),
    ];
    let t = if mv < 2500 { AA } else { LIPO };
    if mv >= t[0].0 {
        return 100;
    }
    for w in t.windows(2) {
        let ((hi_v, hi_p), (lo_v, lo_p)) = (w[0], w[1]);
        if mv >= lo_v {
            let f = (mv - lo_v) as f32 / (hi_v - lo_v) as f32;
            return (lo_p as f32 + f * (hi_p - lo_p) as f32).round() as u8;
        }
    }
    0
}

/// Tipo de equipo de la feature 0x0005 → ícono.
fn logi_kind(t: u8) -> &'static str {
    match t {
        0 | 2 => "keyboard",
        8 => "headphones",
        11 | 12 => "gamepad",
        14 => "speaker",
        _ => "mouse",
    }
}

/// "G305 LIGHTSPEED Wireless Gaming Mouse" → "Logitech G305 LIGHTSPEED".
fn logi_name(raw: &str) -> String {
    let mut s = raw.trim().to_string();
    for suffix in ["wireless gaming mouse", "gaming mouse", "wireless mouse", "wireless gaming keyboard", "gaming keyboard", "wireless keyboard"] {
        if s.to_lowercase().ends_with(suffix) {
            s.truncate(s.len() - suffix.len());
            break;
        }
    }
    let s = s.trim();
    if s.to_lowercase().starts_with("logitech") {
        s.to_string()
    } else {
        format!("Logitech {s}")
    }
}

fn corsair_parse(r: &[u8]) -> Got {
    if r.len() < 5 || r[0] != 0x64 {
        return Got::Nothing;
    }
    let level = r[2] & 0x7F;
    match r[4] {
        1 | 2 if level <= 100 => Got::Level(level, false),
        3 | 5 if (1..=100).contains(&level) => Got::Level(level, true),
        0 | 4 => Got::Off,
        _ => Got::Nothing,
    }
}

/// "CORSAIR VOID ELITE Wireless Gaming Dongle" → "Corsair VOID ELITE".
fn corsair_name(product: &str) -> String {
    let mut s = product.trim().to_string();
    for w in ["wireless gaming dongle", "gaming dongle", "gaming headset", "wireless", "dongle", "usb"] {
        if let Some(i) = s.to_lowercase().find(w) {
            s.truncate(i);
        }
    }
    let s = s.trim();
    let rest = if s.to_lowercase().starts_with("corsair") { s[7..].trim() } else { s };
    if rest.is_empty() {
        "Auriculares Corsair".into()
    } else {
        format!("Corsair {rest}")
    }
}

fn gamesir_parse(r: &[u8]) -> Got {
    if r.len() < 20 || r[1] != 0x01 {
        return Got::Nothing;
    }
    match r[19] {
        0xFF => Got::Charging,
        v @ 0..=100 => Got::Level(v, false),
        _ => Got::Nothing,
    }
}

/// Nombre del producto del receptor ("GameSir-Nova Lite 2" → tal cual), o uno genérico (en modo
/// XInput el receptor se presenta como "XBOX 360 For Windows").
fn gamesir_name(product: &str) -> String {
    let s = product.trim();
    let low = s.to_lowercase();
    if s.is_empty() || ["receiver", "dongle", "xbox", "controller"].iter().any(|w| low.contains(w)) {
        "Joystick GameSir".into()
    } else if s.to_lowercase().starts_with("gamesir") {
        s.to_string()
    } else {
        format!("GameSir {s}")
    }
}

fn family(d: &Dev) -> Option<(Family, &'static str)> {
    let vendor = matches!(d.page, 0xFF02 | 0xFF04) && d.usage == 0x0002;
    let aula = AULA.contains(&(d.vid, d.pid));
    if vendor && d.out_len == 20 && aula {
        Some((Family::Aula, "keyboard"))
    } else if vendor && d.out_len == 17 && COMPX_VIDS.contains(&d.vid) && !aula {
        Some((Family::Compx, "mouse"))
    } else if d.vid == LOGITECH && d.page == 0xFF00 && d.usage == 0x0002 && d.out_len == 20 {
        Some((Family::Logitech, "mouse"))
    } else if d.vid == CORSAIR
        && d.page == 0xFFC5
        && d.usage == 0x0001
        && (CORSAIR_VOID.contains(&d.pid) || d.product.to_lowercase().contains("void"))
    {
        Some((Family::Corsair, "headphones"))
    } else if d.vid == GAMESIR && d.page == 0xFF7A && d.out_len >= 65 && d.in_len >= 20 {
        Some((Family::GameSir, "gamepad"))
    } else {
        None
    }
}

/// Con `forced` (botón ↻) se pregunta aunque haya sido hace poco, pero no más de una vez cada 3 s.
const MIN_FORCED: Duration = Duration::from_secs(3);

/// Todos los dispositivos conocidos. Bloquea hasta unos segundos.
pub fn scan(forced: bool) -> Vec<Reading> {
    let devices = imp::list();
    let mut guard = CACHE.lock().unwrap();
    let c = guard.get_or_insert_with(Cache::default);
    let mut present: Vec<String> = Vec::new();
    for d in &devices {
        let Some((fam, kind)) = family(d) else { continue };
        let ckey = format!("{:04x}:{:04x}", d.vid, d.pid);
        if present.contains(&ckey) {
            continue;
        }
        present.push(ckey.clone());
        let every = if forced { MIN_FORCED } else if fam == Family::GameSir { MIN_EVERY_GAMEPAD } else { MIN_EVERY };
        if c.asked.get(&ckey).is_some_and(|t| t.elapsed() < every) {
            continue;
        }
        c.asked.insert(ckey.clone(), Instant::now());
        let answers = match fam {
            Family::Compx => Answer::one(match imp::query_compx(&d.path) {
                Ok((l, ch)) => Got::Level(l, ch),
                Err(true) => Got::Asleep,
                Err(false) => Got::Nothing,
            }),
            Family::Aula => Answer::one(imp::query_aula(&d.path).map_or(Got::Nothing, |(l, ch)| Got::Level(l, ch))),
            Family::Logitech => imp::query_logitech(&d.path, d.pid),
            Family::Corsair => vec![Answer {
                sub: 0,
                name: Some(corsair_name(&d.product)),
                kind: None,
                got: imp::query_corsair(&d.path, d.out_len, d.in_len),
            }],
            Family::GameSir => vec![Answer {
                sub: 0,
                name: Some(gamesir_name(&d.product)),
                kind: None,
                got: imp::query_gamesir(&d.path, d.out_len, d.in_len),
            }],
        };
        let now = Instant::now();
        for a in answers {
            let key = format!("{ckey}/{}", a.sub);
            let kind = a.kind.unwrap_or(kind);
            match a.got {
                Got::Level(level, charging) => {
                    let name = a.name.or_else(|| c.known.get(&key).and_then(|k| k.name.clone()));
                    c.known.insert(key, Known { name, kind, level: Some(level), charging, at: now });
                }
                Got::Asleep => {
                    c.known.entry(key).or_insert(Known { name: a.name, kind, level: None, charging: false, at: now });
                }
                Got::Charging => {
                    let old = c.known.get(&key);
                    let level = old.and_then(|k| k.level);
                    let name = a.name.or_else(|| old.and_then(|k| k.name.clone()));
                    c.known.insert(key, Known { name, kind, level, charging: true, at: now });
                }
                Got::Off => {
                    c.known.remove(&key);
                }
                Got::Nothing => {}
            }
        }
    }
    // Receptores desenchufados o valores viejos: afuera.
    c.known.retain(|k, v| present.iter().any(|p| k.starts_with(&format!("{p}/"))) && v.at.elapsed() < KEEP);
    c.asked.retain(|k, _| present.contains(k));

    let mut keys: Vec<&String> = c.known.keys().collect();
    keys.sort();
    let mut counts: HashMap<&'static str, usize> = HashMap::new();
    keys.into_iter()
        .map(|k| {
            let v = &c.known[k];
            let name = v.name.clone().unwrap_or_else(|| {
                let n = counts.entry(v.kind).or_default();
                *n += 1;
                let base = match v.kind {
                    "keyboard" => "Teclado inalámbrico",
                    "headphones" => "Auriculares inalámbricos",
                    _ => "Mouse inalámbrico",
                };
                if *n > 1 { format!("{base} {n}") } else { base.to_string() }
            });
            Reading { name, level: v.level, charging: v.charging, kind: v.kind }
        })
        .collect()
}

pub struct Dev {
    path: String,
    vid: u16,
    pid: u16,
    page: u16,
    usage: u16,
    out_len: u16,
    in_len: u16,
    product: String,
}

#[cfg(windows)]
mod imp {
    use super::{aula_parse, aula_req, compx_ok, compx_req, corsair_parse, gamesir_parse, logi_answers, logi_kind, logi_name, logi_req, volt_pct, Answer, Dev, Got};
    use std::time::{Duration, Instant};
    use windows::core::PCWSTR;
    use windows::Win32::Devices::DeviceAndDriverInstallation::{
        SetupDiDestroyDeviceInfoList, SetupDiEnumDeviceInterfaces, SetupDiGetClassDevsW, SetupDiGetDeviceInterfaceDetailW,
        DIGCF_DEVICEINTERFACE, DIGCF_PRESENT, SP_DEVICE_INTERFACE_DATA, SP_DEVICE_INTERFACE_DETAIL_DATA_W,
    };
    use windows::Win32::Devices::HumanInterfaceDevice::{
        HidD_FlushQueue, HidD_FreePreparsedData, HidD_GetHidGuid, HidD_GetPreparsedData, HidD_GetProductString, HidP_GetCaps,
        HIDP_CAPS, PHIDP_PREPARSED_DATA,
    };
    use windows::Win32::Foundation::{CloseHandle, HANDLE};
    use windows::Win32::Storage::FileSystem::{
        CreateFileW, ReadFile, WriteFile, FILE_FLAG_OVERLAPPED, FILE_SHARE_READ, FILE_SHARE_WRITE, OPEN_EXISTING,
    };
    use windows::Win32::System::Threading::{CreateEventW, WaitForSingleObject};
    use windows::Win32::System::IO::{CancelIoEx, GetOverlappedResult, OVERLAPPED};

    const GENERIC_READ: u32 = 0x8000_0000;
    const GENERIC_WRITE: u32 = 0x4000_0000;

    fn hex(s: &str, tag: &str) -> Option<u16> {
        let i = s.find(tag)? + tag.len();
        u16::from_str_radix(s.get(i..i + 4)?, 16).ok()
    }

    /// Colecciones HID de los fabricantes conocidos (la familia la decide `super::family`).
    pub fn list() -> Vec<Dev> {
        let mut out = Vec::new();
        unsafe {
            let guid = HidD_GetHidGuid();
            let Ok(set) = SetupDiGetClassDevsW(Some(&guid), PCWSTR::null(), None, DIGCF_PRESENT | DIGCF_DEVICEINTERFACE) else {
                return out;
            };
            let mut i = 0;
            loop {
                let mut data = SP_DEVICE_INTERFACE_DATA { cbSize: std::mem::size_of::<SP_DEVICE_INTERFACE_DATA>() as u32, ..Default::default() };
                if SetupDiEnumDeviceInterfaces(set, None, &guid, i, &mut data).is_err() {
                    break;
                }
                i += 1;
                let mut need = 0u32;
                let _ = SetupDiGetDeviceInterfaceDetailW(set, &data, None, 0, Some(&mut need), None);
                if need == 0 || need > 4096 {
                    continue;
                }
                let mut buf = vec![0u64; (need as usize).div_ceil(8)];
                let detail = buf.as_mut_ptr() as *mut SP_DEVICE_INTERFACE_DETAIL_DATA_W;
                (*detail).cbSize = std::mem::size_of::<SP_DEVICE_INTERFACE_DETAIL_DATA_W>() as u32;
                if SetupDiGetDeviceInterfaceDetailW(set, &data, Some(detail), need, None, None).is_err() {
                    continue;
                }
                let path = PCWSTR((*detail).DevicePath.as_ptr()).to_string().unwrap_or_default();
                let low = path.to_ascii_lowercase();
                let (Some(vid), Some(pid)) = (hex(&low, "vid_"), hex(&low, "pid_")) else { continue };
                // Solo los fabricantes que conocemos: no abrir otros dispositivos.
                let known = super::COMPX_VIDS.contains(&vid)
                    || super::AULA.iter().any(|(v, _)| *v == vid)
                    || vid == super::LOGITECH
                    || vid == super::CORSAIR
                    || vid == super::GAMESIR;
                if !known {
                    continue;
                }
                let Some((caps, product)) = caps(&path, vid == super::CORSAIR || vid == super::GAMESIR) else { continue };
                out.push(Dev {
                    path,
                    vid,
                    pid,
                    page: caps.UsagePage,
                    usage: caps.Usage,
                    out_len: caps.OutputReportByteLength,
                    in_len: caps.InputReportByteLength,
                    product,
                });
            }
            let _ = SetupDiDestroyDeviceInfoList(set);
        }
        out
    }

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(Some(0)).collect()
    }

    fn caps(path: &str, want_name: bool) -> Option<(HIDP_CAPS, String)> {
        unsafe {
            let w = wide(path);
            // Sin permisos de lectura/escritura: alcanza para leer la descripción.
            let h = CreateFileW(PCWSTR(w.as_ptr()), 0, FILE_SHARE_READ | FILE_SHARE_WRITE, None, OPEN_EXISTING, Default::default(), None).ok()?;
            let mut pp = PHIDP_PREPARSED_DATA::default();
            let mut c = HIDP_CAPS::default();
            let ok = HidD_GetPreparsedData(h, &mut pp) && HidP_GetCaps(pp, &mut c).is_ok();
            if ok {
                let _ = HidD_FreePreparsedData(pp);
            }
            let mut name = String::new();
            if ok && want_name {
                let mut b = [0u16; 128];
                if HidD_GetProductString(h, b.as_mut_ptr().cast(), (b.len() * 2) as u32) {
                    let end = b.iter().position(|c| *c == 0).unwrap_or(b.len());
                    name = String::from_utf16_lossy(&b[..end]);
                }
            }
            let _ = CloseHandle(h);
            ok.then_some((c, name))
        }
    }

    struct Hid {
        h: HANDLE,
        ev: HANDLE,
    }

    impl Drop for Hid {
        fn drop(&mut self) {
            unsafe {
                let _ = CloseHandle(self.h);
                let _ = CloseHandle(self.ev);
            }
        }
    }

    impl Hid {
        fn open(path: &str) -> Option<Self> {
            unsafe {
                let w = wide(path);
                let h = CreateFileW(
                    PCWSTR(w.as_ptr()),
                    GENERIC_READ | GENERIC_WRITE,
                    FILE_SHARE_READ | FILE_SHARE_WRITE,
                    None,
                    OPEN_EXISTING,
                    FILE_FLAG_OVERLAPPED,
                    None,
                )
                .ok()?;
                let Ok(ev) = CreateEventW(None, true, false, PCWSTR::null()) else {
                    let _ = CloseHandle(h);
                    return None;
                };
                let _ = HidD_FlushQueue(h);
                Some(Self { h, ev })
            }
        }

        /// Escribe o lee con tiempo máximo. El buffer vive hasta que la operación terminó o se canceló.
        fn io(&self, buf: &mut [u8], write: bool, ms: u32) -> Option<usize> {
            unsafe {
                let mut ov = OVERLAPPED { hEvent: self.ev, ..Default::default() };
                let started = if write {
                    WriteFile(self.h, Some(buf), None, Some(&mut ov))
                } else {
                    ReadFile(self.h, Some(buf), None, Some(&mut ov))
                };
                if let Err(e) = started {
                    if e.code() != windows::Win32::Foundation::ERROR_IO_PENDING.to_hresult() {
                        return None;
                    }
                }
                let mut n = 0u32;
                if WaitForSingleObject(self.ev, ms).0 != 0 {
                    let _ = CancelIoEx(self.h, Some(&ov));
                    let _ = GetOverlappedResult(self.h, &ov, &mut n, true);
                    return None;
                }
                GetOverlappedResult(self.h, &ov, &mut n, false).ok()?;
                Some(n as usize)
            }
        }

        fn write(&self, data: &[u8]) -> bool {
            let mut b = data.to_vec();
            self.io(&mut b, true, 500).is_some()
        }

        /// Lee reports hasta que uno cumpla `want` o pase el tiempo.
        fn read_until(&self, len: usize, deadline: Instant, want: impl Fn(&[u8]) -> bool) -> Option<Vec<u8>> {
            loop {
                let left = deadline.checked_duration_since(Instant::now())?;
                let mut b = vec![0u8; len];
                if let Some(n) = self.io(&mut b, false, left.as_millis().max(1) as u32) {
                    b.truncate(n);
                    if want(&b) {
                        return Some(b);
                    }
                }
            }
        }
    }

    /// Compx: estado del receptor y después la batería (el mouse contesta solo si está despierto).
    /// Err(true) = el receptor contestó pero el mouse no (dormido); Err(false) = nada.
    pub fn query_compx(path: &str) -> Result<(u8, bool), bool> {
        let d = Hid::open(path).ok_or(false)?;
        let receiver = d.write(&compx_req(0x03))
            && d.read_until(17, Instant::now() + Duration::from_millis(400), |r| compx_ok(r, 0x03)).is_some();
        for _ in 0..2 {
            if !d.write(&compx_req(0x04)) {
                break;
            }
            if let Some(r) = d.read_until(17, Instant::now() + Duration::from_millis(900), |r| compx_ok(r, 0x04)) {
                let level = r[6];
                if level <= 100 {
                    return Ok((level, r[7] != 0 && level < 100));
                }
            }
        }
        Err(receiver)
    }

    /// Aula: pide la batería (reenvía cada 1,3 s, hasta 4 s).
    pub fn query_aula(path: &str) -> Option<(u8, bool)> {
        let d = Hid::open(path)?;
        let end = Instant::now() + Duration::from_secs(4);
        let mut packets = 0u8;
        while Instant::now() < end {
            if !d.write(&aula_req(packets)) {
                return None;
            }
            packets ^= 1;
            let step = (Instant::now() + Duration::from_millis(1300)).min(end);
            if let Some(r) = d.read_until(20, step, |r| aula_parse(r).is_some()) {
                return aula_parse(&r);
            }
        }
        None
    }

    /// Un pedido HID++ 2.0; None si no contestó o devolvió error.
    fn logi_call(d: &Hid, idx: u8, feat: u8, func: u8, params: &[u8], ms: u64) -> Option<Vec<u8>> {
        let q = logi_req(idx, feat, func, params);
        if !d.write(&q) {
            return None;
        }
        let r = d.read_until(20, Instant::now() + Duration::from_millis(ms), |r| logi_answers(&q, r))?;
        (r[2] != 0xFF).then_some(r)
    }

    /// Índice de una feature (Some(0) = no la tiene; None = el equipo no contestó).
    fn logi_feature(d: &Hid, idx: u8, id: u16, ms: u64) -> Option<u8> {
        logi_call(d, idx, 0x00, 0, &id.to_be_bytes(), ms).map(|r| r[4])
    }

    /// (%, cargando). None = no contestó o no informa batería.
    fn logi_battery(d: &Hid, idx: u8) -> Option<(u8, bool)> {
        // El primer pedido corto: si no hay equipo en ese lugar, no se espera de más.
        let f = logi_feature(d, idx, 0x1004, 350)?;
        if f != 0 {
            let r = logi_call(d, idx, f, 1, &[], 800)?;
            return (r[4] <= 100).then_some((r[4], matches!(r[6], 1 | 2)));
        }
        let f = logi_feature(d, idx, 0x1000, 800)?;
        if f != 0 {
            let r = logi_call(d, idx, f, 0, &[], 800)?;
            return (1..=100).contains(&r[4]).then_some((r[4], matches!(r[6], 1 | 2 | 4)));
        }
        let f = logi_feature(d, idx, 0x1001, 800)?;
        if f != 0 {
            let r = logi_call(d, idx, f, 0, &[], 800)?;
            let mv = u16::from_be_bytes([r[4], r[5]]);
            return (mv > 0).then_some((volt_pct(mv), r[6] & 0x80 != 0));
        }
        None
    }

    /// Nombre y tipo (feature 0x0005).
    fn logi_info(d: &Hid, idx: u8) -> (Option<String>, Option<&'static str>) {
        let Some(f) = logi_feature(d, idx, 0x0005, 800).filter(|f| *f != 0) else { return (None, None) };
        let kind = logi_call(d, idx, f, 2, &[], 800).map(|r| logi_kind(r[4]));
        let Some(len) = logi_call(d, idx, f, 0, &[], 800).map(|r| r[4] as usize) else { return (None, kind) };
        let mut name = Vec::new();
        while name.len() < len.min(64) {
            let Some(r) = logi_call(d, idx, f, 1, &[name.len() as u8], 800) else { break };
            let take = (len - name.len()).min(16);
            let chunk: Vec<u8> = r[4..4 + take].iter().copied().take_while(|b| *b != 0).collect();
            if chunk.is_empty() {
                break;
            }
            name.extend(chunk);
        }
        let name = String::from_utf8_lossy(&name).trim().to_string();
        ((!name.is_empty()).then(|| logi_name(&name)), kind)
    }

    /// Logitech: equipos 1–6 de un receptor (PID C5xx) o el equipo por cable (0xFF).
    pub fn query_logitech(path: &str, pid: u16) -> Vec<Answer> {
        let Some(d) = Hid::open(path) else { return Vec::new() };
        let idxs: Vec<u8> = if (0xC500..=0xC5FF).contains(&pid) { (1..=6).collect() } else { vec![0xFF] };
        let mut out = Vec::new();
        for idx in idxs {
            let Some((level, charging)) = logi_battery(&d, idx) else { continue };
            let (name, kind) = logi_info(&d, idx);
            out.push(Answer { sub: idx, name, kind, got: Got::Level(level, charging) });
        }
        out
    }

    /// Corsair VOID/HS: `C9 64` → report 0x64.
    pub fn query_corsair(path: &str, out_len: u16, in_len: u16) -> Got {
        let Some(d) = Hid::open(path) else { return Got::Nothing };
        let mut q = vec![0u8; (out_len as usize).max(2)];
        q[0] = 0xC9;
        q[1] = 0x64;
        for _ in 0..2 {
            if !d.write(&q) {
                return Got::Nothing;
            }
            if let Some(r) = d.read_until((in_len as usize).max(5), Instant::now() + Duration::from_millis(1000), |r| r.len() >= 5 && r[0] == 0x64) {
                return corsair_parse(&r);
            }
        }
        Got::Nothing
    }

    /// GameSir: `00 01 01 00…` (65 bytes) → frame con byte 1 = 01. Sin respuesta = apagado.
    pub fn query_gamesir(path: &str, out_len: u16, in_len: u16) -> Got {
        let Some(d) = Hid::open(path) else { return Got::Nothing };
        let mut q = vec![0u8; (out_len as usize).max(65)];
        q[1] = 0x01;
        q[2] = 0x01;
        if !d.write(&q) {
            return Got::Nothing;
        }
        match d.read_until((in_len as usize).max(65), Instant::now() + Duration::from_millis(1500), |r| r.len() >= 20 && r[1] == 0x01) {
            Some(r) => gamesir_parse(&r),
            None => Got::Off,
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use super::{Answer, Dev, Got};
    pub fn list() -> Vec<Dev> {
        Vec::new()
    }
    pub fn query_compx(_: &str) -> Result<(u8, bool), bool> {
        Err(false)
    }
    pub fn query_aula(_: &str) -> Option<(u8, bool)> {
        None
    }
    pub fn query_logitech(_: &str, _: u16) -> Vec<Answer> {
        Vec::new()
    }
    pub fn query_corsair(_: &str, _: u16, _: u16) -> Got {
        Got::Nothing
    }
    pub fn query_gamesir(_: &str, _: u16, _: u16) -> Got {
        Got::Nothing
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frames() {
        assert_eq!(compx_req(0x04)[16], 0x49);
        assert_eq!(compx_req(0x03)[16], 0x4A);
        // Respuestas reales de la PC de Tomás.
        let mouse = [0x08, 0x04, 0, 0, 0, 0x02, 0x50, 0x00, 0x0F, 0xAA, 0, 0, 0, 0, 0, 0, 0x3E];
        assert!(compx_ok(&mouse, 0x04));
        assert_eq!(mouse[6], 80);
        assert_eq!(aula_req(0)[19], 0x5D);
        let kb = [0x13, 0x4A, 0x01, 0x00, 0x02, 0x5F, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xC0];
        assert_eq!(aula_parse(&kb), Some((95, false)));
    }

    #[test]
    fn gamesir() {
        // Frames de ferloom/Wireless-Device-Battery-Monitor #826 (3537:1098).
        let bat = [0x00, 0x01, 0xC1, 0x77, 0xAB, 0x55, 0x03, 0x01, 0, 0, 0, 0x28, 0, 0, 0, 0, 0, 0x04, 0x02, 0x16, 0x00];
        assert_eq!(gamesir_parse(&bat), Got::Level(22, false));
        let mut cable = bat;
        cable[19] = 0xFF;
        assert_eq!(gamesir_parse(&cable), Got::Charging);
        let status = [0x00, 0xF4, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x16, 0];
        assert_eq!(gamesir_parse(&status), Got::Nothing);
        assert_eq!(gamesir_name("GameSir-Nova Lite 2"), "GameSir-Nova Lite 2");
        assert_eq!(gamesir_name("2.4G Receiver"), "Joystick GameSir");
        assert_eq!(gamesir_name("XBOX 360 For Windows"), "Joystick GameSir");
    }

    /// Prueba a mano con el joystick prendido: `cargo test --release gamesir_real -- --ignored --nocapture`.
    #[test]
    #[ignore]
    fn gamesir_real() {
        for d in imp::list().iter().filter(|d| d.vid == GAMESIR) {
            println!("{:04x}:{:04x} página {:04X} uso {:04X} in {} out {} «{}» → {:?}", d.vid, d.pid, d.page, d.usage, d.in_len, d.out_len, d.product, family(d));
        }
        for r in scan(true) {
            println!("{} [{}]: {:?} cargando={}", r.name, r.kind, r.level, r.charging);
        }
    }

    #[test]
    fn logitech() {
        // GetFeature(0x1001) al equipo 1.
        let q = logi_req(1, 0, 0, &[0x10, 0x01]);
        assert_eq!(&q[..6], &[0x11, 0x01, 0x00, 0x0D, 0x10, 0x01]);
        let mut ok = [0u8; 20];
        ok[..5].copy_from_slice(&[0x11, 0x01, 0x00, 0x0D, 0x06]);
        assert!(logi_answers(&q, &ok));
        let mut err = [0u8; 20];
        err[..6].copy_from_slice(&[0x11, 0x01, 0xFF, 0x00, 0x0D, 0x05]);
        assert!(logi_answers(&q, &err));
        let mut other = ok;
        other[1] = 2;
        assert!(!logi_answers(&q, &other));
        assert_eq!(volt_pct(4200), 100);
        assert_eq!(volt_pct(3811), 50);
        assert_eq!(volt_pct(3400), 0);
        assert_eq!(volt_pct(1350), 68);
        assert_eq!(logi_name("G305 LIGHTSPEED Wireless Gaming Mouse"), "Logitech G305 LIGHTSPEED");
        assert_eq!(logi_name("G305"), "Logitech G305");
    }

    #[test]
    fn corsair() {
        assert_eq!(corsair_parse(&[0x64, 0, 77, 177, 1]), Got::Level(77, false));
        assert_eq!(corsair_parse(&[0x64, 0, 0x80 | 12, 177, 2]), Got::Level(12, false));
        assert_eq!(corsair_parse(&[0x64, 0, 40, 177, 3]), Got::Level(40, true));
        assert_eq!(corsair_parse(&[0x64, 0, 0, 0, 4]), Got::Off);
        assert_eq!(corsair_name("CORSAIR VOID ELITE Wireless Gaming Dongle"), "Corsair VOID ELITE");
        assert_eq!(corsair_name(""), "Auriculares Corsair");
    }

    /// A mano (mover el mouse mientras corre): `cargo test --release hid_real -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn hid_real() {
        for r in scan(true) {
            println!("{r:?}");
        }
    }
}
