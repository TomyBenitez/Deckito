//! iRacing: mapeo `Local\IRSDKMemMapFileName` (irsdk_defines.h, versión 2).
//!
//! Cabecera fija + lista de variables con nombre, tipo y offset + hasta 4 buffers rotativos que
//! el sim escribe a 60 Hz. Se copia el buffer más nuevo y se verifica que no lo hayan pisado
//! mientras se copiaba (mismo método que `irsdk_getNewData`). El redline y el punto de cambio
//! salen del YAML de la sesión (`DriverCarRedLine`, `DriverCarSLShiftRPM`).

use super::{shm::Shm, FuelTracker, Telemetry};

const MAP_NAME: &str = "Local\\IRSDKMemMapFileName";
const SDK_VER: i32 = 2;
const ST_CONNECTED: i32 = 1;
const MAX_BUFS: usize = 4;

// irsdk_header
const H_VER: usize = 0;
const H_STATUS: usize = 4;
const H_SESSION_INFO_UPDATE: usize = 12;
const H_SESSION_INFO_LEN: usize = 16;
const H_SESSION_INFO_OFFSET: usize = 20;
const H_NUM_VARS: usize = 24;
const H_VAR_HEADER_OFFSET: usize = 28;
const H_NUM_BUF: usize = 32;
const H_BUF_LEN: usize = 36;
const H_VAR_BUF: usize = 48; // irsdk_varBuf[4] { tickCount, bufOffset, pad[2] }
const VAR_BUF_SIZE: usize = 16;

// irsdk_varHeader { type, offset, count, countAsTime+pad, name[32], desc[64], unit[32] }
const VAR_HEADER_SIZE: usize = 144;
const VAR_NAME_OFF: usize = 16;
const VAR_NAME_LEN: usize = 32;
/// Tope de cordura (hoy son ~300 variables).
const MAX_VARS: usize = 4096;
const MAX_BUF_LEN: usize = 1 << 20;
const MAX_SESSION_INFO: usize = 4 << 20;

// irsdk_VarType
const T_BOOL: i32 = 1;
const T_INT: i32 = 2;
const T_BITFIELD: i32 = 3;
const T_FLOAT: i32 = 4;
const T_DOUBLE: i32 = 5;

#[derive(Clone, Copy)]
struct Var {
    ty: i32,
    off: usize,
}

#[derive(Default)]
struct Vars {
    gear: Option<Var>,
    rpm: Option<Var>,
    speed: Option<Var>,
    water: Option<Var>,
    oil: Option<Var>,
    fuel: Option<Var>,
    delta: Option<Var>,
    delta_ok: Option<Var>,
    lap_cur: Option<Var>,
    lap_best: Option<Var>,
    pos: Option<Var>,
    lap_completed: Option<Var>,
    sl_shift: Option<Var>,
}

pub struct Iracing {
    shm: Shm,
    vars: Vars,
    num_vars: i32,
    buf: Vec<u8>,
    last_tick: i32,
    session_update: i32,
    redline: Option<f32>,
    yaml_shift: Option<f32>,
    fuel: FuelTracker,
}

impl Iracing {
    pub fn open() -> Option<Self> {
        let shm = Shm::open(MAP_NAME)?;
        if shm.read::<i32>(H_VER)? != SDK_VER {
            eprintln!("iRacing: versión del SDK no soportada");
            return None;
        }
        println!("iRacing: memoria compartida abierta");
        Some(Self {
            shm,
            vars: Vars::default(),
            num_vars: -1,
            buf: Vec::new(),
            last_tick: -1,
            session_update: -1,
            redline: None,
            yaml_shift: None,
            fuel: FuelTracker::default(),
        })
    }

    /// Busca las variables que usamos (cambian solo si el sim rearma la lista).
    fn load_vars(&mut self, num: i32) {
        self.num_vars = num;
        self.vars = Vars::default();
        let Some(base) = self.shm.read::<i32>(H_VAR_HEADER_OFFSET) else { return };
        let (base, num) = (base.max(0) as usize, (num.max(0) as usize).min(MAX_VARS));
        let mut name = [0u8; VAR_NAME_LEN];
        for k in 0..num {
            let h = base + k * VAR_HEADER_SIZE;
            let (Some(ty), Some(off)) = (self.shm.read::<i32>(h), self.shm.read::<i32>(h + 4)) else { return };
            if !self.shm.copy(h + VAR_NAME_OFF, &mut name) {
                return;
            }
            let end = name.iter().position(|b| *b == 0).unwrap_or(VAR_NAME_LEN);
            let var = Some(Var { ty, off: off.max(0) as usize });
            let slot = match &name[..end] {
                b"Gear" => &mut self.vars.gear,
                b"RPM" => &mut self.vars.rpm,
                b"Speed" => &mut self.vars.speed,
                b"WaterTemp" => &mut self.vars.water,
                b"OilTemp" => &mut self.vars.oil,
                b"FuelLevel" => &mut self.vars.fuel,
                b"LapDeltaToBestLap" => &mut self.vars.delta,
                b"LapDeltaToBestLap_OK" => &mut self.vars.delta_ok,
                b"LapCurrentLapTime" => &mut self.vars.lap_cur,
                b"LapBestLapTime" => &mut self.vars.lap_best,
                b"PlayerCarPosition" => &mut self.vars.pos,
                b"LapCompleted" => &mut self.vars.lap_completed,
                b"PlayerCarSLShiftRPM" => &mut self.vars.sl_shift,
                _ => continue,
            };
            *slot = var;
        }
    }

    /// Relee redline y punto de cambio del YAML cuando el sim lo actualiza.
    fn load_session_info(&mut self, update: i32) {
        self.session_update = update;
        let (Some(off), Some(len)) = (self.shm.read::<i32>(H_SESSION_INFO_OFFSET), self.shm.read::<i32>(H_SESSION_INFO_LEN))
        else {
            return;
        };
        let len = (len.max(0) as usize).min(MAX_SESSION_INFO);
        let mut yaml = vec![0u8; len];
        if !self.shm.copy(off.max(0) as usize, &mut yaml) {
            return;
        }
        let yaml = String::from_utf8_lossy(&yaml);
        self.redline = yaml_f32(&yaml, "DriverCarRedLine:").filter(|v| *v > 0.0);
        self.yaml_shift = yaml_f32(&yaml, "DriverCarSLShiftRPM:").filter(|v| *v > 0.0);
    }

    /// None si no hay datos nuevos (mismo tick) o el sim no está en sesión.
    pub fn read(&mut self) -> Option<Telemetry> {
        let status = self.shm.read::<i32>(H_STATUS)?;
        if status & ST_CONNECTED == 0 {
            self.last_tick = -1;
            return None;
        }
        let num_vars = self.shm.read::<i32>(H_NUM_VARS)?;
        if num_vars != self.num_vars {
            self.load_vars(num_vars);
        }
        let update = self.shm.read::<i32>(H_SESSION_INFO_UPDATE)?;
        if update != self.session_update {
            self.load_session_info(update);
        }

        // Buffer más nuevo.
        let num_buf = (self.shm.read::<i32>(H_NUM_BUF)?.max(1) as usize).min(MAX_BUFS);
        let buf_len = (self.shm.read::<i32>(H_BUF_LEN)?.max(0) as usize).min(MAX_BUF_LEN);
        let (mut latest, mut tick) = (0usize, i32::MIN);
        for k in 0..num_buf {
            let t = self.shm.read::<i32>(H_VAR_BUF + k * VAR_BUF_SIZE)?;
            if t > tick {
                (latest, tick) = (k, t);
            }
        }
        if tick == self.last_tick {
            return None;
        }
        let at = H_VAR_BUF + latest * VAR_BUF_SIZE;
        let off = self.shm.read::<i32>(at + 4)?.max(0) as usize;
        self.buf.resize(buf_len, 0);
        if !self.shm.copy(off, &mut self.buf) {
            return None;
        }
        // Si lo pisaron mientras copiábamos, se lee en la próxima vuelta.
        if self.shm.read::<i32>(at)? != tick {
            return None;
        }
        self.last_tick = tick;

        let v = &self.vars;
        let rpm = self.f(v.rpm).unwrap_or(0.0).max(0.0);
        let shift = self.f(v.sl_shift).filter(|s| *s > 0.0).or(self.yaml_shift);
        let rpm_max = self.redline.or(shift.map(|s| s * 1.05)).unwrap_or(8000.0);
        let fuel = self.f(v.fuel).filter(|f| *f >= 0.0);
        let fuel_laps = match (self.i(v.lap_completed), fuel) {
            (Some(l), Some(f)) if l >= 0 => self.fuel.update(l, f).map(|per_lap| f / per_lap),
            _ => None,
        };
        let v = &self.vars;
        Some(Telemetry {
            gear: self.i(v.gear).unwrap_or(0).max(-1),
            rpm,
            rpm_max,
            shift_rpm: shift.unwrap_or(rpm_max * 0.95),
            speed: self.f(v.speed).unwrap_or(0.0).abs() * 3.6,
            water: self.f(v.water).filter(|t| *t > 0.0),
            oil: self.f(v.oil).filter(|t| *t > 0.0),
            fuel,
            fuel_laps,
            delta: if self.b(v.delta_ok) == Some(false) { None } else { self.f(v.delta) },
            lap: self.f(v.lap_cur).filter(|t| *t >= 0.0),
            best: self.f(v.lap_best).filter(|t| *t > 0.0),
            pos: self.i(v.pos).filter(|p| *p >= 1),
        })
    }

    fn raw<const N: usize>(&self, off: usize) -> Option<[u8; N]> {
        self.buf.get(off..off + N)?.try_into().ok()
    }

    fn f(&self, var: Option<Var>) -> Option<f32> {
        let var = var?;
        let v = match var.ty {
            T_FLOAT => f32::from_le_bytes(self.raw(var.off)?),
            T_DOUBLE => f64::from_le_bytes(self.raw(var.off)?) as f32,
            T_INT | T_BITFIELD => i32::from_le_bytes(self.raw(var.off)?) as f32,
            _ => return None,
        };
        v.is_finite().then_some(v)
    }

    fn i(&self, var: Option<Var>) -> Option<i32> {
        let var = var?;
        match var.ty {
            T_INT | T_BITFIELD => Some(i32::from_le_bytes(self.raw(var.off)?)),
            T_FLOAT => Some(f32::from_le_bytes(self.raw(var.off)?) as i32),
            _ => None,
        }
    }

    fn b(&self, var: Option<Var>) -> Option<bool> {
        let var = var?;
        (var.ty == T_BOOL).then(|| self.buf.get(var.off).map(|b| *b != 0)).flatten()
    }
}

/// `DriverCarRedLine: 7300.000` → 7300.0 (primera aparición: la del auto del jugador).
fn yaml_f32(yaml: &str, key: &str) -> Option<f32> {
    let rest = &yaml[yaml.find(key)? + key.len()..];
    rest.split_whitespace().next()?.parse().ok()
}
