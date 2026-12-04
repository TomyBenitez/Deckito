//! RaceRoom: mapeo `$R3E`, struct fijo de `r3e.h` (sector3studios/r3e-api, versión 3.x,
//! `#pragma pack(1)`). Los offsets salen del header oficial; si el juego cambia de versión mayor,
//! no se lee nada (mejor nada que datos corridos).

use super::{shm::Shm, FuelTracker, Telemetry};

const MAP_NAME: &str = "$R3E";
const VERSION_MAJOR: i32 = 3;
/// rad/s → RPM.
const RPS_TO_RPM: f32 = 60.0 / std::f32::consts::TAU;

// Offsets en r3e_shared (r3e.h 3.6).
const OFF_VERSION_MAJOR: usize = 0;
const OFF_VERSION_MINOR: usize = 4;
const OFF_POSITION: usize = 988;
const OFF_COMPLETED_LAPS: usize = 1028;
const OFF_LAP_TIME_BEST_SELF: usize = 1068;
const OFF_LAP_TIME_CURRENT_SELF: usize = 1100;
const OFF_TIME_DELTA_BEST_SELF: usize = 1132;
const OFF_CAR_SPEED: usize = 1392;
const OFF_ENGINE_RPS: usize = 1396;
const OFF_MAX_ENGINE_RPS: usize = 1400;
const OFF_UPSHIFT_RPS: usize = 1404;
const OFF_GEAR: usize = 1408;
const OFF_FUEL_LEFT: usize = 1456;
const OFF_FUEL_PER_LAP: usize = 1464;
const OFF_ENGINE_TEMP: usize = 1480;
const OFF_ENGINE_OIL_TEMP: usize = 1484;

pub struct R3e {
    shm: Shm,
    fuel: FuelTracker,
    warned: bool,
}

impl R3e {
    pub fn open() -> Option<Self> {
        let shm = Shm::open(MAP_NAME)?;
        let minor = shm.read::<i32>(OFF_VERSION_MINOR).unwrap_or(-1);
        println!("RaceRoom: memoria compartida v{}.{minor}", shm.read::<i32>(OFF_VERSION_MAJOR).unwrap_or(-1));
        Some(Self { shm, fuel: FuelTracker::default(), warned: false })
    }

    fn f(&self, off: usize) -> Option<f32> {
        self.shm.read::<f32>(off).filter(|v| v.is_finite())
    }

    fn i(&self, off: usize) -> Option<i32> {
        self.shm.read::<i32>(off)
    }

    /// None si la versión no es la conocida.
    pub fn read(&mut self) -> Option<Telemetry> {
        let major = self.i(OFF_VERSION_MAJOR)?;
        if major != VERSION_MAJOR {
            if !self.warned {
                self.warned = true;
                eprintln!("RaceRoom: versión {major} de la memoria compartida no soportada (se espera {VERSION_MAJOR})");
            }
            return None;
        }
        // No se filtra por menús/pausa: en el garage `game_in_menus` es 1 con el auto en pantalla, y
        // quieto el JSON no cambia, así que no se manda nada de más.
        let rpm = self.f(OFF_ENGINE_RPS).unwrap_or(0.0).max(0.0) * RPS_TO_RPM;
        let max = self.f(OFF_MAX_ENGINE_RPS).filter(|v| *v > 0.0).map(|v| v * RPS_TO_RPM);
        let shift = self.f(OFF_UPSHIFT_RPS).filter(|v| *v > 0.0).map(|v| v * RPS_TO_RPM);
        let rpm_max = max.or(shift.map(|s| s * 1.05)).unwrap_or(8000.0);
        let fuel = self.f(OFF_FUEL_LEFT).filter(|v| *v >= 0.0);
        let laps = self.i(OFF_COMPLETED_LAPS).filter(|l| *l >= 0);

        // Consumo por vuelta: el del juego (estimado hasta tener datos); si no da, el nuestro.
        let ours = match (laps, fuel) {
            (Some(l), Some(f)) => self.fuel.update(l, f),
            _ => None,
        };
        let per_lap = self.f(OFF_FUEL_PER_LAP).filter(|v| *v > 0.0).or(ours);

        Some(Telemetry {
            // -2 = sin dato.
            gear: self.i(OFF_GEAR).filter(|g| *g >= -1).unwrap_or(0),
            rpm,
            rpm_max,
            shift_rpm: shift.unwrap_or(rpm_max * 0.95),
            sl_first: None,
            sl_last: None,
            sl_blink: None,
            inc: None,
            inc_limit: None,
            thr: None,
            brk: None,
            abs: None,
            lr: None,
            ahead: None,
            behind: None,
            speed: self.f(OFF_CAR_SPEED).unwrap_or(0.0).abs() * 3.6,
            water: self.f(OFF_ENGINE_TEMP).filter(|v| *v > 0.0),
            oil: self.f(OFF_ENGINE_OIL_TEMP).filter(|v| *v > 0.0),
            fuel,
            fuel_laps: fuel.zip(per_lap).map(|(f, p)| f / p),
            delta: self.f(OFF_TIME_DELTA_BEST_SELF).filter(|d| *d > -999.0),
            lap: self.f(OFF_LAP_TIME_CURRENT_SELF).filter(|v| *v >= 0.0),
            best: self.f(OFF_LAP_TIME_BEST_SELF).filter(|v| *v > 0.0),
            pos: self.i(OFF_POSITION).filter(|p| *p >= 1),
        })
    }
}
