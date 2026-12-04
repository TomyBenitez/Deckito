//! Detección del juego activo según los procesos que están corriendo.

use serde::Serialize;
use sysinfo::{ProcessRefreshKind, ProcessesToUpdate, System, UpdateKind};

#[derive(Serialize, Debug, Clone, Copy, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum Mode {
    Desktop,
    Iracing,
    R3e,
    Minecraft,
}

/// Ejecutables que identifican a cada juego (en minúsculas).
const IRACING_EXES: &[&str] = &["iracingsim64dx11.exe", "iracingsim64.exe"];
const R3E_EXES: &[&str] = &["rrre64.exe", "rrre.exe"];
/// Minecraft Java corre dentro de javaw/java: hay que mirar la línea de comandos.
const JAVA_EXES: &[&str] = &["javaw.exe", "java.exe", "javaw", "java"];
const MINECRAFT_HINTS: &[&str] = &["net.minecraft", "fabric", ".minecraft", "minecraft"];

pub struct Detector {
    sys: System,
}

impl Detector {
    pub fn new() -> Self {
        Self { sys: System::new() }
    }

    /// Refresca la lista de procesos y devuelve el modo que corresponde.
    /// Prioridad: sims de carreras > Minecraft > escritorio.
    pub fn detect(&mut self) -> Mode {
        // Solo pedimos nombre + línea de comandos: nada de CPU/memoria por proceso,
        // así el refresco es barato.
        self.sys.refresh_processes_specifics(
            ProcessesToUpdate::All,
            true,
            ProcessRefreshKind::nothing().with_cmd(UpdateKind::OnlyIfNotSet),
        );

        let mut found_minecraft = false;
        let lhm = self.sys.processes().values().any(|p| p.name().eq_ignore_ascii_case("LibreHardwareMonitor.exe"));
        crate::temps::LHM_RUNNING.store(lhm, std::sync::atomic::Ordering::Relaxed);

        for proc_ in self.sys.processes().values() {
            let name = proc_.name().to_string_lossy().to_lowercase();

            if IRACING_EXES.contains(&name.as_str()) {
                return Mode::Iracing;
            }
            if R3E_EXES.contains(&name.as_str()) {
                return Mode::R3e;
            }
            if !found_minecraft && JAVA_EXES.contains(&name.as_str()) {
                found_minecraft = proc_.cmd().iter().any(|arg| {
                    let arg = arg.to_string_lossy().to_lowercase();
                    MINECRAFT_HINTS.iter().any(|hint| arg.contains(hint))
                });
            }
        }

        if found_minecraft {
            Mode::Minecraft
        } else {
            Mode::Desktop
        }
    }
}
