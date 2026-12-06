//! Batería de los dispositivos inalámbricos de la PC (widget "batteries").
//!
//! Windows guarda la batería que informan los dispositivos Bluetooth (auriculares, joysticks,
//! teclados y mouse BLE) en una propiedad del dispositivo ({104EA319-…},2: lo mismo que muestra
//! Configuración → Bluetooth). Se lee con SetupAPI, sin permisos de administrador. Si la PC es una
//! notebook, también su propia batería. Los receptores 2.4 GHz usan protocolos de cada familia de
//! chips: los que se conocen están en `hidbat.rs` (Compx, Aula).
//!
//! Solo trabaja mientras algún celular mira el widget ({"t":"watch","what":["batteries"]}): lee al
//! empezar a mirar y cada 30 s, y manda {"t":"batteries","list":[{name,level,kind,charging}]} si cambió.
//! El botón ↻ del widget manda {"t":"batteries_refresh"}: se lee en el acto, también los receptores
//! 2.4 GHz aunque se les haya preguntado hace poco (como mucho cada 3 s).

use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use tokio::sync::{broadcast, Notify};

use crate::Shared;

const EVERY: Duration = Duration::from_secs(30);

static REFRESH: Notify = Notify::const_new();

/// Leer ya (botón ↻ del celular).
pub fn refresh() {
    REFRESH.notify_one();
}

pub async fn battery_loop(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>) {
    let mut tick = tokio::time::interval(Duration::from_secs(2));
    let mut last_scan: Option<Instant> = None;
    let mut last = String::new();
    loop {
        let forced = tokio::select! {
            _ = tick.tick() => false,
            _ = REFRESH.notified() => true,
        };
        if tx.receiver_count() == 0 || !crate::watching(&shared, "batteries") {
            last_scan = None; // al volver a mirar, se lee en el acto
            continue;
        }
        if !forced && last_scan.is_some_and(|t| t.elapsed() < EVERY) {
            continue;
        }
        last_scan = Some(Instant::now());
        let list = tokio::task::spawn_blocking(move || scan(forced)).await.unwrap_or_default();
        let m = json!({ "t": "batteries", "list": list }).to_string();
        // Pedido a mano: se manda aunque no haya cambiado (el celular deja de girar el botón).
        if m != last || forced {
            shared.lock().unwrap().last_mod.insert("batteries".into(), m.clone());
            let _ = tx.send(m.clone());
            last = m;
        }
    }
}

fn scan(forced: bool) -> Vec<Value> {
    let mut out = Vec::new();
    if let Some((level, charging)) = imp::own_battery() {
        out.push(json!({ "name": "Esta PC", "level": level, "kind": "pc", "charging": charging }));
    }
    let mut devices = imp::bluetooth();
    devices.sort_by(|a, b| a.0.to_lowercase().cmp(&b.0.to_lowercase()));
    // Un auricular aparece varias veces (manos libres, audio estéreo…): uno por nombre.
    devices.dedup_by(|a, b| a.0.eq_ignore_ascii_case(&b.0));
    for (name, level) in devices {
        out.push(json!({ "name": name, "level": level, "kind": kind(&name), "charging": false }));
    }
    // Receptores 2.4 GHz con protocolo propio (ver hidbat.rs).
    for r in crate::hidbat::scan(forced) {
        out.push(json!({ "name": r.name, "level": r.level, "kind": r.kind, "charging": r.charging }));
    }
    out
}

/// Ícono que muestra el celular, por el nombre.
fn kind(name: &str) -> &'static str {
    let n = name.to_lowercase();
    let has = |ks: &[&str]| ks.iter().any(|k| n.contains(k));
    if has(&["controller", "gamepad", "dualsense", "dualshock", "joy-con", "xbox", "joystick", "mando", "control"]) {
        "gamepad"
    } else if has(&["mouse", "mx master", "mx anywhere", "trackpad"]) {
        "mouse"
    } else if has(&["keyboard", "teclado", "keys", "mx keys"]) {
        "keyboard"
    } else if has(&["watch", "band", "reloj"]) {
        "watch"
    } else if has(&["speaker", "parlante", "soundlink", "jbl flip", "jbl charge", "boom"]) {
        "speaker"
    } else {
        "headphones"
    }
}

#[cfg(windows)]
mod imp {
    use windows::core::GUID;
    use windows::Win32::Devices::DeviceAndDriverInstallation::{
        SetupDiDestroyDeviceInfoList, SetupDiEnumDeviceInfo, SetupDiGetClassDevsW, SetupDiGetDevicePropertyW,
        DIGCF_ALLCLASSES, DIGCF_PRESENT, SP_DEVINFO_DATA,
    };
    use windows::Win32::Devices::Properties::{DEVPKEY_Device_FriendlyName, DEVPKEY_NAME, DEVPROPTYPE};
    use windows::Win32::Foundation::DEVPROPKEY;
    use windows::Win32::System::Power::{GetSystemPowerStatus, SYSTEM_POWER_STATUS};

    const BATTERY: DEVPROPKEY = DEVPROPKEY { fmtid: GUID::from_u128(0x104ea319_6ee2_4701_bd47_8ddbf425bbe5), pid: 2 };

    pub fn own_battery() -> Option<(u8, bool)> {
        let mut s = SYSTEM_POWER_STATUS::default();
        unsafe { GetSystemPowerStatus(&mut s).ok()? };
        // 128 = sin batería, 255 = desconocido.
        if s.BatteryFlag == 128 || s.BatteryFlag == 255 || s.BatteryLifePercent > 100 {
            return None;
        }
        Some((s.BatteryLifePercent, s.ACLineStatus == 1))
    }

    fn prop(set: windows::Win32::Devices::DeviceAndDriverInstallation::HDEVINFO, dev: &SP_DEVINFO_DATA, key: &DEVPROPKEY, buf: &mut [u8]) -> Option<usize> {
        let mut ty = DEVPROPTYPE::default();
        let mut size = 0u32;
        unsafe { SetupDiGetDevicePropertyW(set, dev, key, &mut ty, Some(buf), Some(&mut size), 0).ok()? };
        Some(size as usize)
    }

    fn text(set: windows::Win32::Devices::DeviceAndDriverInstallation::HDEVINFO, dev: &SP_DEVINFO_DATA, key: &DEVPROPKEY) -> Option<String> {
        let mut buf = [0u8; 512];
        let n = prop(set, dev, key, &mut buf)?.min(buf.len());
        let wide: Vec<u16> = buf[..n].chunks_exact(2).map(|c| u16::from_le_bytes([c[0], c[1]])).take_while(|&c| c != 0).collect();
        let s = String::from_utf16_lossy(&wide).trim().to_string();
        (!s.is_empty()).then_some(s)
    }

    /// (nombre, %) de los dispositivos presentes que informan batería.
    pub fn bluetooth() -> Vec<(String, u8)> {
        let mut out = Vec::new();
        unsafe {
            let Ok(set) = SetupDiGetClassDevsW(None, None, None, DIGCF_ALLCLASSES | DIGCF_PRESENT) else { return out };
            let mut i = 0;
            loop {
                let mut dev = SP_DEVINFO_DATA { cbSize: std::mem::size_of::<SP_DEVINFO_DATA>() as u32, ..Default::default() };
                if SetupDiEnumDeviceInfo(set, i, &mut dev).is_err() {
                    break;
                }
                i += 1;
                let mut b = [0u8; 4];
                if prop(set, &dev, &BATTERY, &mut b) != Some(1) {
                    continue;
                }
                let level = b[0];
                if level > 100 {
                    continue;
                }
                if let Some(name) = text(set, &dev, &DEVPKEY_Device_FriendlyName).or_else(|| text(set, &dev, &DEVPKEY_NAME)) {
                    out.push((name, level));
                }
            }
            let _ = SetupDiDestroyDeviceInfoList(set);
        }
        out
    }
}

#[cfg(not(windows))]
mod imp {
    pub fn own_battery() -> Option<(u8, bool)> {
        None
    }
    pub fn bluetooth() -> Vec<(String, u8)> {
        Vec::new()
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn kinds() {
        assert_eq!(super::kind("Xbox Wireless Controller"), "gamepad");
        assert_eq!(super::kind("MX Master 3S"), "mouse");
        assert_eq!(super::kind("WH-1000XM5"), "headphones");
    }
}
