//! Procesos de la PC para la pantalla "Procesos" del celular (como el administrador de tareas).
//!
//! Solo trabaja mientras algún celular está mirando esa pantalla ({"t":"watch","what":["procs"]}):
//! cada 2 s lee todos los procesos (CPU y memoria), los agrupa por nombre (Chrome con 20 procesos =
//! una fila) y manda {"t":"procs"}. Al dejar de mirar se suelta la lista (memoria).
//! {"t":"proc_kill","name":"chrome.exe"} finaliza todos los procesos con ese nombre, salvo los del
//! sistema (ver `PROTECTED`) y el propio agente.

use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use base64::Engine;
use serde_json::json;
use sysinfo::{ProcessRefreshKind, ProcessesToUpdate, System, UpdateKind};
use tokio::sync::broadcast;

use crate::Shared;

const EVERY: Duration = Duration::from_secs(2);
/// Filas que se mandan (las que más memoria usan; el resto no entra en la pantalla igual).
const MAX_ROWS: usize = 80;

/// Procesos que no se dejan finalizar desde el celular: cerrarlos cuelga o reinicia Windows (o
/// apaga el escritorio, o al propio Deckito).
const PROTECTED: &[&str] = &[
    "system", "system idle process", "registry", "memory compression", "secure system", "smss.exe",
    "csrss.exe", "wininit.exe", "services.exe", "lsass.exe", "lsaiso.exe", "winlogon.exe",
    "svchost.exe", "dwm.exe", "fontdrvhost.exe", "sihost.exe", "ctfmon.exe", "msmpeng.exe",
    "explorer.exe", "conhost.exe", "runtimebroker.exe", "taskhostw.exe", "audiodg.exe",
    "deckito.exe",
];

fn protected(name: &str) -> bool {
    PROTECTED.contains(&name.to_ascii_lowercase().as_str())
}

pub async fn procs_loop(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>) {
    let mut sys: Option<System> = None;
    let cores = std::thread::available_parallelism().map_or(1, |n| n.get()) as f32;
    let mut tick = tokio::time::interval(EVERY);
    loop {
        tick.tick().await;
        if tx.receiver_count() == 0 || !crate::watching(&shared, "procs") {
            sys = None;
            continue;
        }
        let s = sys.get_or_insert_with(System::new);
        s.refresh_processes_specifics(
            ProcessesToUpdate::All,
            true,
            ProcessRefreshKind::nothing().with_cpu().with_memory().with_exe(UpdateKind::OnlyIfNotSet),
        );
        s.refresh_memory();

        // Agrupados por nombre: (cantidad, cpu, memoria, un ejecutable para el ícono).
        let mut groups: HashMap<String, (u32, f32, u64, Option<&std::path::Path>)> = HashMap::new();
        for p in s.processes().values() {
            let name = p.name().to_string_lossy().into_owned();
            if name.is_empty() {
                continue;
            }
            let g = groups.entry(name).or_default();
            g.0 += 1;
            g.1 += p.cpu_usage();
            g.2 += p.memory();
            if g.3.is_none() {
                g.3 = p.exe();
            }
        }
        let total = groups.values().map(|g| g.0).sum::<u32>();
        let cpu_total = (groups.values().map(|g| g.1).sum::<f32>() / cores).min(100.0);
        let mut rows: Vec<_> = groups.into_iter().collect();
        rows.sort_by(|a, b| b.1 .2.cmp(&a.1 .2));
        rows.truncate(MAX_ROWS);
        let list: Vec<_> = rows
            .iter()
            .map(|(name, (count, cpu, mem, _))| {
                json!({
                    "name": name,
                    "count": count,
                    // sysinfo da el % de un núcleo (puede pasar de 100): como el administrador de tareas, sobre el total.
                    "cpu": ((cpu / cores) * 10.0).round() / 10.0,
                    "mem": mem,
                    "sys": protected(name),
                })
            })
            .collect();
        let msg = json!({
            "t": "procs", "n": total, "list": list,
            "cpu": (cpu_total * 10.0).round() / 10.0,
            "ram_used": s.used_memory(), "ram_total": s.total_memory(),
        })
        .to_string();
        // Íconos de los que todavía no se buscaron.
        let todo: Vec<(String, String)> = {
            let mut sh = shared.lock().unwrap();
            sh.last_mod.insert("procs".into(), msg.clone());
            let mut todo = Vec::new();
            for (name, g) in &rows {
                if sh.proc_icons.contains_key(name) {
                    continue;
                }
                sh.proc_icons.insert(name.clone(), None);
                if let Some(exe) = g.3 {
                    todo.push((name.clone(), exe.to_string_lossy().into_owned()));
                }
            }
            todo
        };
        let _ = tx.send(msg);
        if !todo.is_empty() {
            icons(tx.clone(), shared.clone(), todo);
        }
    }
}

/// Ícono de cada ejecutable (miniatura de Windows de 48 px, sacada en un proceso aparte como los de
/// los accesos), desde un hilo que termina al acabar. Se mandan {"t":"proc_icon","name","data"}.
fn icons(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>, todo: Vec<(String, String)>) {
    let _ = std::thread::Builder::new().name("proc-icons".into()).stack_size(128 * 1024).spawn(move || {
        let paths: Vec<String> = todo.iter().map(|(_, p)| p.clone()).collect();
        for ((name, _), data) in todo.into_iter().zip(crate::shortcuts::extract_icons(&paths, 48)) {
            let Some(data) = data else { continue };
            let m = json!({ "t": "proc_icon", "name": name, "data": base64::engine::general_purpose::STANDARD.encode(data) }).to_string();
            shared.lock().unwrap().proc_icons.insert(name, Some(m.clone()));
            let _ = tx.send(m);
        }
    });
}

/// Finaliza todos los procesos con ese nombre y avisa cuántos cerró. Hilo aparte (lee la lista
/// completa de procesos: unos milisegundos).
pub fn kill(tx: broadcast::Sender<String>, name: String) {
    if name.is_empty() || name.len() > 260 {
        return;
    }
    tokio::task::spawn_blocking(move || {
        let (mut killed, mut failed) = (0u32, 0u32);
        if !protected(&name) {
            let me = std::process::id();
            let mut sys = System::new();
            sys.refresh_processes_specifics(ProcessesToUpdate::All, true, ProcessRefreshKind::nothing());
            for p in sys.processes().values() {
                if p.pid().as_u32() == me || !p.name().to_string_lossy().eq_ignore_ascii_case(&name) {
                    continue;
                }
                if p.kill() {
                    killed += 1;
                } else {
                    failed += 1;
                }
            }
        }
        println!("Finalizar {name}: {killed} cerrados, {failed} sin permiso");
        let _ = tx.send(json!({ "t": "proc_killed", "name": name, "killed": killed, "failed": failed, "protected": protected(&name) }).to_string());
    });
}
