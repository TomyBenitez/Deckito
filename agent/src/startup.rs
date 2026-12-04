//! Inicio con Windows y abrir el panel.
//!
//! "Iniciar con Windows" = valor `Deckito` en `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`
//! con la ruta de este .exe y `--autostart` (arranca callado: sin abrir el panel). Se activa y
//! desactiva desde el panel (`/api/settings`) o desde el menú del ícono de la bandeja.

use std::process::Command;

/// Abre el panel en el navegador predeterminado (explorer, para no cargar shell32 en el agente).
pub fn open_panel(port: u16) {
    let _ = Command::new("explorer").arg(format!("http://127.0.0.1:{port}/")).spawn();
}

#[cfg(windows)]
mod imp {
    use windows::core::{w, PCWSTR};
    use windows::Win32::System::Registry::{
        RegDeleteKeyValueW, RegGetValueW, RegSetKeyValueW, HKEY_CURRENT_USER, REG_SZ, RRF_RT_REG_SZ,
    };

    const RUN: PCWSTR = w!(r"Software\Microsoft\Windows\CurrentVersion\Run");
    const NAME: PCWSTR = w!("Deckito");
    /// Nombre viejo de la app.
    const OLD_NAME: PCWSTR = w!("PhoneBox");

    pub fn enabled() -> bool {
        unsafe { RegGetValueW(HKEY_CURRENT_USER, RUN, NAME, RRF_RT_REG_SZ, None, None, None).is_ok() }
    }

    /// Si estaba activado con el nombre viejo (y la ruta del .exe viejo), pasa al nuevo.
    pub fn migrate_old_name() {
        unsafe {
            if RegGetValueW(HKEY_CURRENT_USER, RUN, OLD_NAME, RRF_RT_REG_SZ, None, None, None).is_ok() {
                let _ = RegDeleteKeyValueW(HKEY_CURRENT_USER, RUN, OLD_NAME);
                if let Err(e) = set(true) {
                    eprintln!("{e}");
                }
            }
        }
    }

    pub fn set(on: bool) -> Result<(), String> {
        unsafe {
            if on {
                let exe = std::env::current_exe().map_err(|e| e.to_string())?;
                let cmd = format!("\"{}\" --autostart", exe.display());
                let wide: Vec<u16> = cmd.encode_utf16().chain(Some(0)).collect();
                RegSetKeyValueW(
                    HKEY_CURRENT_USER,
                    RUN,
                    NAME,
                    REG_SZ.0,
                    Some(wide.as_ptr().cast()),
                    (wide.len() * 2) as u32,
                )
                .ok()
                .map_err(|e| format!("no se pudo agregar al inicio de Windows: {e}"))
            } else {
                let r = RegDeleteKeyValueW(HKEY_CURRENT_USER, RUN, NAME);
                // Si no estaba, ya está desactivado.
                if r.is_ok() || !enabled() {
                    Ok(())
                } else {
                    Err(format!("no se pudo sacar del inicio de Windows: {}", r.0))
                }
            }
        }
    }
}

#[cfg(windows)]
pub use imp::{enabled as autostart_enabled, migrate_old_name, set as set_autostart};

#[cfg(not(windows))]
pub fn migrate_old_name() {}

#[cfg(not(windows))]
pub fn autostart_enabled() -> bool {
    false
}

#[cfg(not(windows))]
pub fn set_autostart(_on: bool) -> Result<(), String> {
    Err("solo en Windows".into())
}
