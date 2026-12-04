//! Temperatura de CPU y GPU.
//!
//! Windows no da la temperatura real del procesador sin un driver de kernel (en Ryzen hay que leer
//! registros SMN), y el agente no instala drivers. Se toma de programas que ya lo hacen, si están
//! abiertos:
//! 1. **HWiNFO** con "Shared Memory Support" activado: memoria compartida `Global\HWiNFO_SENS_SM2`
//!    (lectura directa, no carga nada).
//! 2. **LibreHardwareMonitor**: publica los sensores en WMI (`root\LibreHardwareMonitor`). WMI se
//!    carga recién si el programa está corriendo (lo ve `detect.rs`).
//!
//! 3. Placas **AMD**: el driver trae ADL (`atiadlxx.dll`), que da la temperatura de la GPU sin
//!    permisos especiales. Se carga recién si 1 y 2 no la dieron.
//!
//! La del CPU sin 1 o 2 no se puede (el celular muestra solo el uso).

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

/// Lo marca `detect.rs` cada 2 s.
pub static LHM_RUNNING: AtomicBool = AtomicBool::new(false);

#[derive(Clone, Copy, Default, Debug, PartialEq)]
pub struct Temps {
    pub cpu: Option<f32>,
    pub gpu: Option<f32>,
}

struct Shared {
    temps: Temps,
    asked: Instant,
    started: bool,
}

static STATE: Mutex<Option<Shared>> = Mutex::new(None);
const EVERY: Duration = Duration::from_secs(2);
/// Si nadie pregunta en este tiempo, el hilo se duerme.
const IDLE: Duration = Duration::from_secs(10);

/// Última lectura (y pide que se siga leyendo). El hilo arranca la primera vez.
pub fn get() -> Temps {
    let mut g = STATE.lock().unwrap();
    let s = g.get_or_insert_with(|| Shared { temps: Temps::default(), asked: Instant::now(), started: false });
    s.asked = Instant::now();
    if !s.started {
        s.started = true;
        let _ = std::thread::Builder::new().name("temps".into()).stack_size(256 * 1024).spawn(run);
    }
    s.temps
}

fn run() {
    let mut lhm: Option<imp::Lhm> = None;
    let mut lhm_failed_at: Option<Instant> = None;
    let mut adl: Option<imp::Adl> = None;
    let mut adl_tried: Option<Instant> = None;
    loop {
        let idle = STATE.lock().unwrap().as_ref().is_none_or(|s| s.asked.elapsed() > IDLE);
        if idle {
            std::thread::sleep(EVERY);
            continue;
        }
        let mut t = imp::hwinfo();
        if t.cpu.is_none() && t.gpu.is_none() {
            if LHM_RUNNING.load(Ordering::Relaxed) {
                // Si falló hace poco, no reintentar enseguida (WMI tarda en conectar).
                if lhm.is_none() && lhm_failed_at.is_none_or(|at| at.elapsed() > Duration::from_secs(30)) {
                    lhm = imp::Lhm::connect();
                    if lhm.is_none() {
                        lhm_failed_at = Some(Instant::now());
                    }
                }
                if let Some(l) = &lhm {
                    match l.read() {
                        Some(r) => t = r,
                        None => lhm = None,
                    }
                }
            } else {
                lhm = None;
            }
        }
        // Placa AMD sin HWiNFO/LHM: la temperatura la da el propio driver (ADL).
        if t.gpu.is_none() {
            if adl.is_none() && adl_tried.is_none_or(|at| at.elapsed() > Duration::from_secs(300)) {
                adl_tried = Some(Instant::now());
                adl = imp::adl_open();
            }
            t.gpu = adl.as_ref().and_then(imp::adl_temp).and_then(sane);
        }
        if let Some(s) = STATE.lock().unwrap().as_mut() {
            s.temps = t;
        }
        std::thread::sleep(EVERY);
    }
}

/// Elige la temperatura de CPU entre los sensores (nombre en minúsculas, valor en °C).
fn pick_cpu(readings: &[(String, f32)]) -> Option<f32> {
    const PREFERRED: &[&str] = &["cpu (tctl/tdie)", "core (tctl/tdie)", "cpu package", "cpu (tdie)", "cpu (tctl)", "core (tdie)", "core (tctl)", "package"];
    for p in PREFERRED {
        if let Some((_, v)) = readings.iter().find(|(n, _)| n == p) {
            return Some(*v);
        }
    }
    readings.iter().filter(|(n, _)| n.contains("cpu") || n.contains("core")).map(|(_, v)| *v).reduce(f32::max)
}

fn sane(v: f32) -> Option<f32> {
    (v.is_finite() && v > 1.0 && v < 150.0).then_some((v * 10.0).round() / 10.0)
}

#[cfg(windows)]
mod imp {
    use super::{pick_cpu, sane, Temps};
    use crate::race::shm::Shm;

    const SIG_ACTIVE: u32 = u32::from_le_bytes(*b"HWiS");

    fn cstr(sh: &Shm, off: usize, len: usize) -> String {
        let mut buf = vec![0u8; len];
        if !sh.copy(off, &mut buf) {
            return String::new();
        }
        let end = buf.iter().position(|&b| b == 0).unwrap_or(len);
        String::from_utf8_lossy(&buf[..end]).trim().to_ascii_lowercase()
    }

    /// Memoria compartida de HWiNFO (`HWiNFO_SENSORS_SHARED_MEM2`, pack(1)).
    pub fn hwinfo() -> Temps {
        let Some(sh) = Shm::open("Global\\HWiNFO_SENS_SM2") else { return Temps::default() };
        if sh.read::<u32>(0) != Some(SIG_ACTIVE) {
            return Temps::default();
        }
        let (Some(off), Some(size), Some(n)) = (sh.read::<u32>(32), sh.read::<u32>(36), sh.read::<u32>(40)) else {
            return Temps::default();
        };
        let (off, size, n) = (off as usize, size as usize, (n as usize).min(4096));
        if size < 292 {
            return Temps::default();
        }
        let mut cpu = Vec::new();
        let mut gpu: Option<f32> = None;
        for i in 0..n {
            let base = off + i * size;
            if sh.read::<u32>(base) != Some(1) {
                continue; // 1 = temperatura
            }
            let Some(mut v) = sh.read::<f64>(base + 284).map(|v| v as f32) else { continue };
            if cstr(&sh, base + 268, 16).contains('f') {
                v = (v - 32.0) * 5.0 / 9.0;
            }
            let label = cstr(&sh, base + 12, 128);
            if label == "gpu temperature" {
                gpu = Some(gpu.map_or(v, |g| g.max(v))); // con iGPU + placa, la más caliente es la placa
            } else {
                cpu.push((label, v));
            }
        }
        Temps { cpu: pick_cpu(&cpu).and_then(sane), gpu: gpu.and_then(sane) }
    }

    use windows::core::{BSTR, PCWSTR};
    use windows::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoSetProxyBlanket, CLSCTX_INPROC_SERVER, COINIT_MULTITHREADED, EOAC_NONE,
        RPC_C_AUTHN_LEVEL_CALL, RPC_C_IMP_LEVEL_IMPERSONATE,
    };
    use windows::Win32::System::Rpc::{RPC_C_AUTHN_WINNT, RPC_C_AUTHZ_NONE};
    use windows::Win32::System::Variant::{VARIANT, VT_BSTR, VT_R4, VT_R8};
    use windows::Win32::System::Wmi::{
        IWbemLocator, IWbemServices, WbemLocator, WBEM_FLAG_FORWARD_ONLY, WBEM_FLAG_RETURN_IMMEDIATELY, WBEM_INFINITE,
    };

    pub struct Lhm {
        svc: IWbemServices,
    }

    pub use adl::Adl;
    pub fn adl_open() -> Option<Adl> {
        Adl::open()
    }
    pub fn adl_temp(a: &Adl) -> Option<f32> {
        a.temp()
    }

    /// Temperatura de placas AMD con ADL (`atiadlxx.dll`, viene con el driver; no pide admin).
    pub mod adl {
        use std::ffi::c_void;
        use windows::core::{s, w};
        use windows::Win32::System::LibraryLoader::{GetProcAddress, LoadLibraryExW, LOAD_LIBRARY_SEARCH_SYSTEM32};

        type Malloc = unsafe extern "system" fn(i32) -> *mut c_void;
        type Create = unsafe extern "C" fn(Malloc, i32, *mut *mut c_void) -> i32;
        type NumAdapters = unsafe extern "C" fn(*mut c_void, *mut i32) -> i32;
        type AdapterInfoGet = unsafe extern "C" fn(*mut c_void, *mut AdapterInfo, i32) -> i32;
        type PmLog = unsafe extern "C" fn(*mut c_void, i32, *mut PmLogOutput) -> i32;

        /// `AdapterInfo` de adl_structures.h (Windows).
        #[repr(C)]
        #[derive(Clone, Copy)]
        pub struct AdapterInfo {
            size: i32,
            index: i32,
            udid: [u8; 256],
            bus: i32,
            device: i32,
            function: i32,
            vendor: i32,
            name: [u8; 256],
            display: [u8; 256],
            present: i32,
            exist: i32,
            driver_path: [u8; 256],
            driver_path_ext: [u8; 256],
            pnp: [u8; 256],
            os_display: i32,
        }

        #[repr(C)]
        #[derive(Clone, Copy, Default)]
        pub struct Sensor {
            pub supported: i32,
            pub value: i32,
        }

        #[repr(C)]
        pub struct PmLogOutput {
            size: i32,
            pub sensors: [Sensor; 256],
        }

        /// ADL pide memoria con esto en algunas funciones (no en las que usamos): se deja pasar.
        unsafe extern "system" fn alloc(size: i32) -> *mut c_void {
            let v = vec![0u8; size.max(0) as usize].into_boxed_slice();
            Box::into_raw(v) as *mut c_void
        }

        /// Índices de `ADL_PMLOG_SENSORS`: 8 = borde (la de Adrenalin), 9 = memoria, 27 = hotspot.
        pub const TEMP_EDGE: usize = 8;

        pub struct Adl {
            ctx: *mut c_void,
            pmlog: PmLog,
            /// Índice ADL de la placa (la que no es el iGPU).
            adapter: i32,
            #[allow(dead_code)] // solo para la prueba a mano
            pub name: String,
        }

        unsafe impl Send for Adl {}

        impl Adl {
            pub fn open() -> Option<Self> {
                unsafe {
                    let lib = LoadLibraryExW(w!("atiadlxx.dll"), None, LOAD_LIBRARY_SEARCH_SYSTEM32).ok()?;
                    let create: Create = std::mem::transmute(GetProcAddress(lib, s!("ADL2_Main_Control_Create"))?);
                    let num: NumAdapters = std::mem::transmute(GetProcAddress(lib, s!("ADL2_Adapter_NumberOfAdapters_Get"))?);
                    let info_get: AdapterInfoGet = std::mem::transmute(GetProcAddress(lib, s!("ADL2_Adapter_AdapterInfo_Get"))?);
                    let pmlog: PmLog = std::mem::transmute(GetProcAddress(lib, s!("ADL2_New_QueryPMLogData_Get"))?);
                    let mut ctx = std::ptr::null_mut();
                    if create(alloc, 1, &mut ctx) != 0 || ctx.is_null() {
                        return None;
                    }
                    let mut n = 0;
                    if num(ctx, &mut n) != 0 || n <= 0 || n > 64 {
                        return None;
                    }
                    let mut infos = vec![std::mem::zeroed::<AdapterInfo>(); n as usize];
                    let bytes = (std::mem::size_of::<AdapterInfo>() * infos.len()) as i32;
                    if info_get(ctx, infos.as_mut_ptr(), bytes) != 0 {
                        return None;
                    }
                    // Una entrada por salida de video: se toma una por placa (bus) que dé temperatura.
                    let mut best: Option<(i32, String, bool)> = None;
                    let mut seen = Vec::new();
                    for a in &infos {
                        if seen.contains(&a.bus) {
                            continue;
                        }
                        seen.push(a.bus);
                        let mut out: PmLogOutput = std::mem::zeroed();
                        out.size = std::mem::size_of::<PmLogOutput>() as i32;
                        if pmlog(ctx, a.index, &mut out) != 0 || out.sensors[TEMP_EDGE].supported == 0 {
                            continue;
                        }
                        let end = a.name.iter().position(|&b| b == 0).unwrap_or(256);
                        let name = String::from_utf8_lossy(&a.name[..end]).trim().to_string();
                        // El iGPU de los Ryzen se llama "AMD Radeon(TM) Graphics": mejor la placa.
                        let igpu = name.contains("(TM) Graphics");
                        if best.as_ref().is_none_or(|(_, _, b_igpu)| *b_igpu && !igpu) {
                            best = Some((a.index, name, igpu));
                        }
                    }
                    let (adapter, name, _) = best?;
                    Some(Self { ctx, pmlog, adapter, name })
                }
            }

            pub fn sensors(&self) -> Option<[Sensor; 256]> {
                unsafe {
                    let mut out: PmLogOutput = std::mem::zeroed();
                    out.size = std::mem::size_of::<PmLogOutput>() as i32;
                    ((self.pmlog)(self.ctx, self.adapter, &mut out) == 0).then_some(out.sensors)
                }
            }

            /// Temperatura del chip (borde), como la que muestra Adrenalin.
            pub fn temp(&self) -> Option<f32> {
                let s = self.sensors()?;
                (s[TEMP_EDGE].supported != 0).then_some(s[TEMP_EDGE].value as f32)
            }
        }
    }

    fn get_prop(o: &windows::Win32::System::Wmi::IWbemClassObject, name: &str) -> Option<VARIANT> {
        let w: Vec<u16> = name.encode_utf16().chain(Some(0)).collect();
        let mut v = VARIANT::default();
        unsafe { o.Get(PCWSTR(w.as_ptr()), 0, &mut v, None, None).ok()? };
        Some(v)
    }

    fn as_string(v: &VARIANT) -> Option<String> {
        unsafe {
            let a = &v.Anonymous.Anonymous;
            (a.vt == VT_BSTR).then(|| a.Anonymous.bstrVal.to_string())
        }
    }

    fn as_f32(v: &VARIANT) -> Option<f32> {
        unsafe {
            let a = &v.Anonymous.Anonymous;
            match a.vt {
                VT_R4 => Some(a.Anonymous.fltVal),
                VT_R8 => Some(a.Anonymous.dblVal as f32),
                _ => None,
            }
        }
    }

    impl Lhm {
        pub fn connect() -> Option<Self> {
            unsafe {
                // Este hilo es solo de temperaturas: COM MTA una vez (repetirlo no hace daño).
                let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
                let loc: IWbemLocator = CoCreateInstance(&WbemLocator, None, CLSCTX_INPROC_SERVER).ok()?;
                let svc = loc
                    .ConnectServer(&BSTR::from("ROOT\\LibreHardwareMonitor"), &BSTR::new(), &BSTR::new(), &BSTR::new(), 0, &BSTR::new(), None)
                    .ok()?;
                CoSetProxyBlanket(&svc, RPC_C_AUTHN_WINNT, RPC_C_AUTHZ_NONE, None, RPC_C_AUTHN_LEVEL_CALL, RPC_C_IMP_LEVEL_IMPERSONATE, None, EOAC_NONE)
                    .ok()?;
                Some(Self { svc })
            }
        }

        /// None = se cortó (LibreHardwareMonitor se cerró).
        pub fn read(&self) -> Option<Temps> {
            let rows = unsafe {
                let e = self
                    .svc
                    .ExecQuery(
                        &BSTR::from("WQL"),
                        &BSTR::from("SELECT Name, Identifier, Value FROM Sensor WHERE SensorType='Temperature'"),
                        WBEM_FLAG_FORWARD_ONLY | WBEM_FLAG_RETURN_IMMEDIATELY,
                        None,
                    )
                    .ok()?;
                let mut rows = Vec::new();
                loop {
                    let mut objs = [None];
                    let mut got = 0u32;
                    if e.Next(WBEM_INFINITE, &mut objs, &mut got).is_err() || got == 0 {
                        break;
                    }
                    let Some(o) = objs[0].take() else { break };
                    let name = get_prop(&o, "Name").and_then(|v| as_string(&v)).unwrap_or_default().to_ascii_lowercase();
                    let id = get_prop(&o, "Identifier").and_then(|v| as_string(&v)).unwrap_or_default().to_ascii_lowercase();
                    if let Some(val) = get_prop(&o, "Value").and_then(|v| as_f32(&v)) {
                        rows.push((id, name, val));
                    }
                }
                rows
            };
            // Identificadores: "/amdcpu/0/temperature/2", "/gpu-amd/0/temperature/0", "/intelcpu/0/…"
            let cpu: Vec<(String, f32)> =
                rows.iter().filter(|(id, _, _)| id.contains("cpu/")).map(|(_, n, v)| (n.clone(), *v)).collect();
            let gpu = rows
                .iter()
                .filter(|(id, n, _)| id.starts_with("/gpu") && (n == "gpu core" || n == "gpu temperature"))
                .map(|(_, _, v)| *v)
                .reduce(f32::max);
            Some(Temps { cpu: pick_cpu(&cpu).and_then(sane), gpu: gpu.and_then(sane) })
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use super::Temps;
    pub fn hwinfo() -> Temps {
        Temps::default()
    }
    pub struct Adl;
    pub fn adl_open() -> Option<Adl> {
        None
    }
    pub fn adl_temp(_: &Adl) -> Option<f32> {
        None
    }
    pub struct Lhm;
    impl Lhm {
        pub fn connect() -> Option<Self> {
            None
        }
        pub fn read(&self) -> Option<Temps> {
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Prueba a mano en una PC con AMD: `cargo test --release adl_real -- --ignored --nocapture`
    #[cfg(windows)]
    #[test]
    #[ignore]
    fn adl_real() {
        let a = imp::adl::Adl::open().expect("ADL no abrió");
        println!("placa: {}", a.name);
        let s = a.sensors().expect("sin sensores");
        for (i, x) in s.iter().enumerate().filter(|(_, x)| x.supported != 0) {
            println!("sensor {i}: {}", x.value);
        }
        println!("temp: {:?}", a.temp());
    }

    #[test]
    fn picks_cpu() {
        let r = vec![("core #1".to_string(), 50.0), ("cpu (tctl/tdie)".to_string(), 61.5)];
        assert_eq!(pick_cpu(&r), Some(61.5));
        let r = vec![("core max".to_string(), 70.0), ("cpu ccd1".to_string(), 64.0)];
        assert_eq!(pick_cpu(&r), Some(70.0));
        assert_eq!(sane(0.0), None);
        assert_eq!(sane(55.04), Some(55.0));
    }
}
