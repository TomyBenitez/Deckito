//! iRacing: mapeo `Local\IRSDKMemMapFileName` (irsdk_defines.h, versión 2).
//!
//! Cabecera fija + lista de variables con nombre, tipo y offset + hasta 4 buffers rotativos que
//! el sim escribe a 60 Hz. Se copia el buffer más nuevo y se verifica que no lo hayan pisado
//! mientras se copiaba (mismo método que `irsdk_getNewData`). El redline y el punto de cambio
//! salen del YAML de la sesión (`DriverCarRedLine`, `DriverCarSL*RPM`). Las luces de cambio usan
//! `PlayerCarSLFirstRPM`/`LastRPM`/`BlinkRPM` (por marcha, las mismas que dibuja el juego).

use super::{shm::Shm, FuelTracker, Rel, Telemetry};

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
    /// Elementos (los `CarIdx…` son vectores de 64, uno por auto).
    count: usize,
}

/// Auto de la sesión (YAML `DriverInfo: Drivers:`).
#[derive(Default, Clone)]
struct Driver {
    name: String,
    num: String,
    /// Pace car o espectador: no se cuenta.
    skip: bool,
}

/// Tope de autos de `CarIdx…`.
const MAX_CARS: usize = 64;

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
    sl_first: Option<Var>,
    sl_last: Option<Var>,
    sl_blink: Option<Var>,
    incidents: Option<Var>,
    throttle: Option<Var>,
    brake: Option<Var>,
    abs: Option<Var>,
    left_right: Option<Var>,
    player_idx: Option<Var>,
    car_pct: Option<Var>,
    car_est: Option<Var>,
    car_laps: Option<Var>,
    car_pos: Option<Var>,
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
    yaml_first: Option<f32>,
    yaml_last: Option<f32>,
    yaml_blink: Option<f32>,
    inc_limit: Option<i32>,
    est_lap: Option<f32>,
    drivers: Vec<Option<Driver>>,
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
            yaml_first: None,
            yaml_last: None,
            yaml_blink: None,
            inc_limit: None,
            est_lap: None,
            drivers: Vec::new(),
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
            let (Some(ty), Some(off), Some(count)) = (self.shm.read::<i32>(h), self.shm.read::<i32>(h + 4), self.shm.read::<i32>(h + 8))
            else {
                return;
            };
            if !self.shm.copy(h + VAR_NAME_OFF, &mut name) {
                return;
            }
            let end = name.iter().position(|b| *b == 0).unwrap_or(VAR_NAME_LEN);
            let var = Some(Var { ty, off: off.max(0) as usize, count: count.max(1) as usize });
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
                b"PlayerCarSLFirstRPM" => &mut self.vars.sl_first,
                b"PlayerCarSLLastRPM" => &mut self.vars.sl_last,
                b"PlayerCarSLBlinkRPM" => &mut self.vars.sl_blink,
                b"PlayerCarMyIncidentCount" => &mut self.vars.incidents,
                b"Throttle" => &mut self.vars.throttle,
                b"Brake" => &mut self.vars.brake,
                b"BrakeABSactive" => &mut self.vars.abs,
                b"CarLeftRight" => &mut self.vars.left_right,
                b"PlayerCarIdx" => &mut self.vars.player_idx,
                b"CarIdxLapDistPct" => &mut self.vars.car_pct,
                b"CarIdxEstTime" => &mut self.vars.car_est,
                b"CarIdxLapCompleted" => &mut self.vars.car_laps,
                b"CarIdxPosition" => &mut self.vars.car_pos,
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
        // El YAML de iRacing viene en Latin-1 (nombres con acentos).
        let yaml: String = yaml.iter().take_while(|b| **b != 0).map(|b| *b as char).collect();
        self.redline = yaml_f32(&yaml, "DriverCarRedLine:").filter(|v| *v > 0.0);
        self.yaml_shift = yaml_f32(&yaml, "DriverCarSLShiftRPM:").filter(|v| *v > 0.0);
        self.yaml_first = yaml_f32(&yaml, "DriverCarSLFirstRPM:").filter(|v| *v > 0.0);
        self.yaml_last = yaml_f32(&yaml, "DriverCarSLLastRPM:").filter(|v| *v > 0.0);
        self.yaml_blink = yaml_f32(&yaml, "DriverCarSLBlinkRPM:").filter(|v| *v > 0.0);
        self.est_lap = yaml_f32(&yaml, "DriverCarEstLapTime:").filter(|v| *v > 0.0);
        // "17" o "unlimited".
        self.inc_limit = yaml_f32(&yaml, "IncidentLimit:").map(|v| v as i32).filter(|v| *v > 0);
        self.drivers = yaml_drivers(&yaml);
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
        let sl_first = self.f(v.sl_first).filter(|s| *s > 0.0).or(self.yaml_first);
        let sl_last = self.f(v.sl_last).filter(|s| *s > 0.0).or(self.yaml_last);
        let sl_blink = self.f(v.sl_blink).filter(|s| *s > 0.0).or(self.yaml_blink);
        let rpm_max = self.redline.or(shift.map(|s| s * 1.05)).unwrap_or(8000.0);
        let fuel = self.f(v.fuel).filter(|f| *f >= 0.0);
        let fuel_laps = match (self.i(v.lap_completed), fuel) {
            (Some(l), Some(f)) if l >= 0 => self.fuel.update(l, f).map(|per_lap| f / per_lap),
            _ => None,
        };
        let v = &self.vars;
        let (ahead, behind) = self.relative().unwrap_or((None, None));
        Some(Telemetry {
            gear: self.i(v.gear).unwrap_or(0).max(-1),
            rpm,
            rpm_max,
            shift_rpm: shift.unwrap_or(rpm_max * 0.95),
            sl_first,
            sl_last,
            sl_blink,
            speed: self.f(v.speed).unwrap_or(0.0).abs() * 3.6,
            water: self.f(v.water).filter(|t| *t > 0.0),
            oil: self.f(v.oil).filter(|t| *t > 0.0),
            fuel,
            fuel_laps,
            delta: if self.b(v.delta_ok) == Some(false) { None } else { self.f(v.delta) },
            lap: self.f(v.lap_cur).filter(|t| *t >= 0.0),
            best: self.f(v.lap_best).filter(|t| *t > 0.0),
            pos: self.i(v.pos).filter(|p| *p >= 1),
            inc: self.i(v.incidents).filter(|n| *n >= 0),
            inc_limit: self.inc_limit,
            thr: self.f(v.throttle),
            brk: self.f(v.brake),
            abs: self.b(v.abs),
            lr: self.i(v.left_right),
            ahead,
            behind,
        })
    }

    /// Autos más cercanos adelante y atrás en la pista (como el "Relative" del juego).
    fn relative(&self) -> Option<(Option<Rel>, Option<Rel>)> {
        let v = &self.vars;
        let me = usize::try_from(self.i(v.player_idx)?).ok()?;
        let my_pct = self.f_at(v.car_pct, me).filter(|p| *p >= 0.0)?;
        let my_est = self.f_at(v.car_est, me)?;
        let my_laps = self.i_at(v.car_laps, me).unwrap_or(0);
        let lap = self.est_lap.or(self.f(v.lap_best).filter(|t| *t > 0.0)).unwrap_or(90.0);
        let n = v.car_pct?.count.min(MAX_CARS);
        // (distancia en fracción de vuelta, auto)
        let (mut ahead, mut behind): (Option<(f32, usize)>, Option<(f32, usize)>) = (None, None);
        for k in 0..n {
            if k == me || !self.drivers.get(k).is_some_and(|d| d.as_ref().is_some_and(|d| !d.skip)) {
                continue;
            }
            // -1 = no está en la pista (garage).
            let Some(p) = self.f_at(v.car_pct, k).filter(|p| *p >= 0.0) else { continue };
            let d = wrap_half(p - my_pct);
            if d > 0.0 && ahead.is_none_or(|(b, _)| d < b) {
                ahead = Some((d, k));
            } else if d < 0.0 && behind.is_none_or(|(b, _)| d > b) {
                behind = Some((d, k));
            }
        }
        let rel = |(d, k): (f32, usize)| -> Option<Rel> {
            let driver = self.drivers.get(k)?.as_ref()?;
            let mut gap = self.f_at(v.car_est, k).map(|e| e - my_est).unwrap_or(d * lap);
            if d > 0.0 && gap < 0.0 {
                gap += lap;
            } else if d < 0.0 && gap > 0.0 {
                gap -= lap;
            }
            if !gap.is_finite() || gap.abs() > lap {
                gap = d * lap;
            }
            let p = self.f_at(v.car_pct, k)?;
            let their = self.i_at(v.car_laps, k).unwrap_or(0) as f32 + p;
            let laps = (their - (my_laps as f32 + my_pct) - d).round() as i32;
            Some(Rel {
                gap: gap.abs(),
                name: driver.name.clone(),
                num: driver.num.clone(),
                pos: self.i_at(v.car_pos, k).filter(|p| *p >= 1),
                laps,
            })
        };
        Some((ahead.and_then(rel), behind.and_then(rel)))
    }

    fn elem(&self, var: Option<Var>, k: usize) -> Option<Var> {
        let var = var?;
        let size = if var.ty == T_DOUBLE { 8 } else { 4 };
        (k < var.count).then_some(Var { off: var.off + k * size, count: 1, ..var })
    }

    fn f_at(&self, var: Option<Var>, k: usize) -> Option<f32> {
        self.f(self.elem(var, k))
    }

    fn i_at(&self, var: Option<Var>, k: usize) -> Option<i32> {
        self.i(self.elem(var, k))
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

/// Diferencia de posición en la pista llevada a (-0,5, 0,5] vueltas.
fn wrap_half(d: f32) -> f32 {
    if d > 0.5 {
        d - 1.0
    } else if d <= -0.5 {
        d + 1.0
    } else {
        d
    }
}

/// Autos de `DriverInfo: Drivers:` por `CarIdx`.
fn yaml_drivers(yaml: &str) -> Vec<Option<Driver>> {
    let mut out: Vec<Option<Driver>> = Vec::new();
    let Some(start) = yaml.find("DriverInfo:") else { return out };
    let mut in_list = false;
    let mut cur: Option<usize> = None;
    for line in yaml[start..].lines().skip(1) {
        if !line.is_empty() && !line.starts_with(' ') {
            break; // otra sección
        }
        let t = line.trim();
        if t == "Drivers:" {
            in_list = true;
            continue;
        }
        if !in_list {
            continue;
        }
        let val = |key: &str| t.strip_prefix(key).map(|v| v.trim().trim_matches('"').to_string());
        if let Some(idx) = t.strip_prefix("- CarIdx:").and_then(|v| v.trim().parse::<usize>().ok()) {
            if idx < MAX_CARS {
                if out.len() <= idx {
                    out.resize(idx + 1, None);
                }
                out[idx] = Some(Driver::default());
                cur = Some(idx);
            } else {
                cur = None;
            }
            continue;
        }
        let Some(d) = cur.and_then(|i| out[i].as_mut()) else { continue };
        if let Some(v) = val("UserName:") {
            d.name = v;
        } else if let Some(v) = val("CarNumber:") {
            d.num = v;
        } else if let Some(v) = val("CarIsPaceCar:") {
            d.skip |= v == "1";
        } else if let Some(v) = val("IsSpectator:") {
            d.skip |= v == "1";
        }
    }
    out
}

/// `DriverCarRedLine: 7300.000` → 7300.0 (primera aparición: la del auto del jugador).
fn yaml_f32(yaml: &str, key: &str) -> Option<f32> {
    let rest = &yaml[yaml.find(key)? + key.len()..];
    rest.split_whitespace().next()?.parse().ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pilotos() {
        let yaml = "WeekendInfo:\n WeekendOptions:\n  IncidentLimit: 17\nDriverInfo:\n DriverCarIdx: 1\n Drivers:\n - CarIdx: 0\n   UserName: Pace Car\n   CarNumber: \"0\"\n   CarIsPaceCar: 1\n - CarIdx: 1\n   UserName: Tomás Benitez\n   CarNumber: \"12\"\n   CarIsPaceCar: 0\n   IsSpectator: 0\nSplitTimeInfo:\n - CarIdx: 5\n";
        let d = yaml_drivers(yaml);
        assert_eq!(d.len(), 2);
        assert!(d[0].as_ref().unwrap().skip);
        let me = d[1].as_ref().unwrap();
        assert_eq!((me.name.as_str(), me.num.as_str(), me.skip), ("Tomás Benitez", "12", false));
        assert_eq!(yaml_f32(yaml, "IncidentLimit:"), Some(17.0));
        assert_eq!(yaml_f32("IncidentLimit: unlimited", "IncidentLimit:"), None);
        assert!((wrap_half(0.9) - -0.1).abs() < 1e-6);
        assert!((wrap_half(-0.8) - 0.2).abs() < 1e-6);
    }
}
