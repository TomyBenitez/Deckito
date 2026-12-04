//! Batería de mouse y teclados con receptor 2.4 GHz, que Windows no conoce: cada familia de chips
//! la da por un canal HID propio del fabricante. Se habla con la colección HID "vendor" del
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
//!
//! Probado en la PC de Tomás: K1NG Pro (3554:F5D5) 80 %, Eisa Pro (3554:FA09) 95 %.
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

/// No preguntar más seguido que esto (cada pedido despierta al dispositivo y gasta batería).
const MIN_EVERY: Duration = Duration::from_secs(120);
/// Último valor que contestó cada receptor: se muestra mientras duerme.
const KEEP: Duration = Duration::from_secs(2 * 3600);

struct Known {
    reading: Reading,
    at: Instant,
    asked: Instant,
}

static CACHE: Mutex<Option<HashMap<String, Known>>> = Mutex::new(None);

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

/// Todos los receptores conocidos: (clave, lectura). Bloquea hasta unos segundos.
pub fn scan() -> Vec<Reading> {
    let devices = imp::list();
    let mut cache = CACHE.lock().unwrap();
    let cache = cache.get_or_insert_with(HashMap::new);
    let mut out = Vec::new();
    let mut counts: HashMap<&'static str, usize> = HashMap::new();
    for d in devices {
        let (family, kind) = if d.out_len == 17 && COMPX_VIDS.contains(&d.vid) && !AULA.contains(&(d.vid, d.pid)) {
            ("compx", "mouse")
        } else if d.out_len == 20 && AULA.contains(&(d.vid, d.pid)) {
            ("aula", "keyboard")
        } else {
            continue;
        };
        let key = format!("{:04x}:{:04x}", d.vid, d.pid);
        let n = counts.entry(kind).or_default();
        *n += 1;
        let base = if kind == "mouse" { "Mouse inalámbrico" } else { "Teclado inalámbrico" };
        let name = if *n > 1 { format!("{base} {n}") } else { base.to_string() };

        let fresh = cache.get(&key).is_some_and(|k| k.asked.elapsed() < MIN_EVERY);
        let mut asleep = false;
        if !fresh {
            let got = match family {
                "compx" => imp::query_compx(&d.path),
                _ => imp::query_aula(&d.path).ok_or(false),
            };
            let now = Instant::now();
            match got {
                Ok((level, charging)) => {
                    let reading = Reading { name: name.clone(), level: Some(level), charging, kind };
                    cache.insert(key.clone(), Known { reading, at: now, asked: now });
                }
                Err(receiver_ok) => {
                    if let Some(k) = cache.get_mut(&key) {
                        k.asked = now;
                    } else {
                        // Nunca contestó: si el receptor sí, el mouse está dormido (se muestra sin %).
                        asleep = receiver_ok;
                    }
                }
            }
        }
        if let Some(k) = cache.get(&key).filter(|k| k.at.elapsed() < KEEP) {
            out.push(Reading { name, ..k.reading.clone() });
        } else if asleep {
            out.push(Reading { name, level: None, charging: false, kind });
        }
    }
    out
}

pub struct Dev {
    path: String,
    vid: u16,
    pid: u16,
    out_len: u16,
}

#[cfg(windows)]
mod imp {
    use super::{aula_parse, aula_req, compx_ok, compx_req, Dev};
    use std::time::{Duration, Instant};
    use windows::core::PCWSTR;
    use windows::Win32::Devices::DeviceAndDriverInstallation::{
        SetupDiDestroyDeviceInfoList, SetupDiEnumDeviceInterfaces, SetupDiGetClassDevsW, SetupDiGetDeviceInterfaceDetailW,
        DIGCF_DEVICEINTERFACE, DIGCF_PRESENT, SP_DEVICE_INTERFACE_DATA, SP_DEVICE_INTERFACE_DETAIL_DATA_W,
    };
    use windows::Win32::Devices::HumanInterfaceDevice::{
        HidD_FlushQueue, HidD_FreePreparsedData, HidD_GetHidGuid, HidD_GetPreparsedData, HidP_GetCaps, HIDP_CAPS,
        PHIDP_PREPARSED_DATA,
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

    /// Colecciones HID "vendor" (FF02/FF04, uso 0002) con reports de 17 o 20 bytes.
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
                if !super::COMPX_VIDS.contains(&vid) && !super::AULA.iter().any(|(v, _)| *v == vid) {
                    continue;
                }
                let Some(caps) = caps(&path) else { continue };
                let vendor_page = caps.UsagePage == 0xFF02 || caps.UsagePage == 0xFF04;
                if vendor_page && caps.Usage == 0x0002 && matches!(caps.OutputReportByteLength, 17 | 20) {
                    out.push(Dev { path, vid, pid, out_len: caps.OutputReportByteLength });
                }
            }
            let _ = SetupDiDestroyDeviceInfoList(set);
        }
        out
    }

    fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(Some(0)).collect()
    }

    fn caps(path: &str) -> Option<HIDP_CAPS> {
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
            let _ = CloseHandle(h);
            ok.then_some(c)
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
}

#[cfg(not(windows))]
mod imp {
    use super::Dev;
    pub fn list() -> Vec<Dev> {
        Vec::new()
    }
    pub fn query_compx(_: &str) -> Result<(u8, bool), bool> {
        Err(false)
    }
    pub fn query_aula(_: &str) -> Option<(u8, bool)> {
        None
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

    /// A mano (mover el mouse mientras corre): `cargo test --release hid_real -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn hid_real() {
        for r in scan() {
            println!("{r:?}");
        }
    }
}
