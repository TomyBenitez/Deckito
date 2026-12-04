//! Telemetría de sims de carreras (Fase 3): lee la memoria compartida del juego y arma
//! {"t":"race", ...}. Sin dependencias extra: `OpenFileMappingW` + `MapViewOfFile`.
//!   - iRacing: `iracing.rs`
//!   - RaceRoom: `r3e.rs`

mod iracing;
mod r3e;
pub mod shm;

use std::collections::VecDeque;

use serde_json::json;

use crate::detect::Mode;

/// Datos de un cuadro, en las unidades del protocolo (km/h, °C, litros, segundos).
#[derive(Debug, Clone, PartialEq)]
pub struct Telemetry {
    /// -1 = R, 0 = N.
    pub gear: i32,
    pub rpm: f32,
    pub rpm_max: f32,
    pub shift_rpm: f32,
    pub speed: f32,
    pub water: Option<f32>,
    pub oil: Option<f32>,
    pub fuel: Option<f32>,
    pub fuel_laps: Option<f32>,
    pub delta: Option<f32>,
    /// Vuelta actual y mejor vuelta, en segundos.
    pub lap: Option<f32>,
    pub best: Option<f32>,
    pub pos: Option<i32>,
}

impl Telemetry {
    /// Redondeado a lo que muestra la app: así, si el auto está quieto, el JSON no cambia y no se manda.
    pub fn to_json(&self) -> String {
        let r = |v: f32, d: i32| {
            let k = 10f64.powi(d);
            (v as f64 * k).round() / k
        };
        let ro = |v: Option<f32>, d: i32| v.map(|v| r(v, d));
        json!({
            "t": "race",
            "gear": self.gear,
            "rpm": r(self.rpm, 0),
            "rpm_max": r(self.rpm_max, 0),
            "shift_rpm": r(self.shift_rpm, 0),
            "speed": r(self.speed, 1),
            "water": ro(self.water, 1),
            "oil": ro(self.oil, 1),
            "fuel": ro(self.fuel, 2),
            "fuel_laps": ro(self.fuel_laps, 1),
            "delta": ro(self.delta, 3),
            "lap": self.lap.map(lap_time),
            "best": self.best.map(lap_time),
            "pos": self.pos,
        })
        .to_string()
    }
}

/// 62.345 → "1:02.345".
pub fn lap_time(secs: f32) -> String {
    let ms = (secs as f64 * 1000.0).round() as u64;
    format!("{}:{:02}.{:03}", ms / 60_000, ms / 1000 % 60, ms % 1000)
}

/// Sim abierto.
pub enum Source {
    Iracing(iracing::Iracing),
    R3e(r3e::R3e),
}

impl Source {
    /// None si el modo no es un sim o el juego todavía no publicó la memoria (cargando).
    pub fn open(mode: Mode) -> Option<Self> {
        match mode {
            Mode::Iracing => iracing::Iracing::open().map(Self::Iracing),
            Mode::R3e => r3e::R3e::open().map(Self::R3e),
            _ => None,
        }
    }

    pub fn mode(&self) -> Mode {
        match self {
            Self::Iracing(_) => Mode::Iracing,
            Self::R3e(_) => Mode::R3e,
        }
    }

    /// None = nada nuevo (mismo cuadro, menú, pausa).
    pub fn read(&mut self) -> Option<Telemetry> {
        match self {
            Self::Iracing(s) => s.read(),
            Self::R3e(s) => s.read(),
        }
    }
}

/// Consumo por vuelta medido: combustible al cruzar la línea menos el de la vuelta siguiente.
/// Promedio de las últimas vueltas válidas (sin recargar en el medio y sin saltos de vuelta).
#[derive(Default)]
pub struct FuelTracker {
    lap: Option<i32>,
    start: f32,
    valid: bool,
    used: VecDeque<f32>,
}

impl FuelTracker {
    const KEEP: usize = 5;

    /// `lap` = vueltas completadas. Devuelve litros por vuelta si ya hay alguna medida.
    pub fn update(&mut self, lap: i32, fuel: f32) -> Option<f32> {
        match self.lap {
            Some(prev) if prev == lap => {
                // Recargó en boxes: esta vuelta no cuenta.
                if fuel > self.start + 0.1 {
                    self.start = fuel;
                    self.valid = false;
                }
            }
            prev => {
                if prev == Some(lap - 1) && self.valid {
                    let used = self.start - fuel;
                    if used > 0.01 {
                        if self.used.len() == Self::KEEP {
                            self.used.pop_front();
                        }
                        self.used.push_back(used);
                    }
                }
                // La primera vuelta que vemos arranca a la mitad: no se mide.
                self.valid = prev == Some(lap - 1);
                self.lap = Some(lap);
                self.start = fuel;
            }
        }
        if self.used.is_empty() {
            return None;
        }
        Some(self.used.iter().sum::<f32>() / self.used.len() as f32)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formato_vuelta() {
        assert_eq!(lap_time(62.345), "1:02.345");
        assert_eq!(lap_time(101.9), "1:41.900");
        assert_eq!(lap_time(5.0), "0:05.000");
    }

    #[test]
    fn consumo() {
        let mut t = FuelTracker::default();
        assert_eq!(t.update(3, 50.0), None); // vuelta a medias
        assert_eq!(t.update(3, 49.0), None);
        assert_eq!(t.update(4, 48.0), None); // arranca la primera vuelta completa
        assert_eq!(t.update(4, 46.0), None);
        assert_eq!(t.update(5, 45.0), Some(3.0));
        // Recarga a mitad de vuelta: no cuenta.
        t.update(5, 80.0);
        assert_eq!(t.update(6, 78.0), Some(3.0));
        assert_eq!(t.update(7, 76.0), Some(2.5));
    }
}
