//! Ícono en la bandeja del sistema (junto al reloj) y consola.
//!
//! - Clic izquierdo: abre el panel. Clic derecho: menú (Abrir panel, Iniciar con Windows, Salir).
//! - Corre en su propio hilo con un bucle de mensajes de Win32; el resto del agente sigue en tokio.
//! - El .exe es de subsistema "windows" (doble clic = sin ventana de consola). Si se lo corre desde
//!   una terminal (`cargo run`), se engancha a esa consola para que se vean los mensajes.

#[cfg(windows)]
mod imp {
    use std::sync::atomic::{AtomicIsize, AtomicU16, AtomicU32, Ordering};

    use windows::core::{w, PCWSTR};
    use windows::Win32::Foundation::{HANDLE, HINSTANCE, HWND, LPARAM, LRESULT, POINT, WPARAM};
    use windows::Win32::Storage::FileSystem::{
        CreateFileW, FILE_FLAGS_AND_ATTRIBUTES, FILE_GENERIC_WRITE, FILE_SHARE_WRITE, OPEN_EXISTING,
    };
    use windows::Win32::System::Console::{
        AttachConsole, GetStdHandle, SetStdHandle, ATTACH_PARENT_PROCESS, STD_ERROR_HANDLE, STD_OUTPUT_HANDLE,
    };
    use windows::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows::Win32::UI::Shell::{
        Shell_NotifyIconW, NIF_ICON, NIF_INFO, NIF_MESSAGE, NIF_TIP, NIIF_USER, NIM_ADD, NIM_DELETE, NIM_MODIFY,
        NOTIFYICONDATAW,
    };
    use windows::Win32::UI::WindowsAndMessaging::{
        AppendMenuW, CreatePopupMenu, CreateWindowExW, DefWindowProcW, DestroyMenu, DispatchMessageW, GetCursorPos,
        GetMessageW, GetSystemMetrics, LoadImageW, RegisterClassW, RegisterWindowMessageW, SetForegroundWindow,
        TrackPopupMenu, TranslateMessage, HICON, IMAGE_ICON, LR_DEFAULTCOLOR, MF_CHECKED, MF_SEPARATOR, MF_STRING,
        MSG, SM_CXSMICON, SM_CYSMICON, TPM_BOTTOMALIGN, TPM_RETURNCMD, TPM_RIGHTBUTTON, WINDOW_EX_STYLE,
        WINDOW_STYLE, WM_APP, WM_CONTEXTMENU, WM_LBUTTONUP, WM_RBUTTONUP, WNDCLASSW,
    };

    use crate::startup;

    const WM_TRAY: u32 = WM_APP + 1;
    const ID_OPEN: usize = 1;
    const ID_AUTOSTART: usize = 2;
    const ID_QUIT: usize = 3;

    static PORT: AtomicU16 = AtomicU16::new(0);
    static HWND_VAL: AtomicIsize = AtomicIsize::new(0);
    static HICON_VAL: AtomicIsize = AtomicIsize::new(0);
    /// Mensaje que manda el Explorador cuando se reinicia (hay que volver a poner el ícono).
    static TASKBAR_CREATED: AtomicU32 = AtomicU32::new(0);

    /// Si el proceso se lanzó desde una terminal (o con la salida redirigida), escribir ahí.
    /// Devuelve true en ese caso; false con doble clic (sin consola).
    pub fn attach_console() -> bool {
        unsafe {
            let has_out = GetStdHandle(STD_OUTPUT_HANDLE).is_ok_and(|h| !h.is_invalid() && !h.0.is_null());
            if has_out {
                return true;
            }
            if AttachConsole(ATTACH_PARENT_PROCESS).is_err() {
                return false;
            }
            if let Ok(h) = CreateFileW(
                w!("CONOUT$"),
                FILE_GENERIC_WRITE.0,
                FILE_SHARE_WRITE,
                None,
                OPEN_EXISTING,
                FILE_FLAGS_AND_ATTRIBUTES(0),
                None,
            ) {
                let _ = SetStdHandle(STD_OUTPUT_HANDLE, h);
                let _ = SetStdHandle(STD_ERROR_HANDLE, h);
            }
            true
        }
    }

    /// Pone el ícono en la bandeja. `greet`: mostrar un aviso ("Deckito está acá").
    pub fn spawn(port: u16, greet: bool) {
        PORT.store(port, Ordering::Relaxed);
        let _ = std::thread::Builder::new()
            .name("bandeja".into())
            .stack_size(256 * 1024)
            .spawn(move || unsafe { run(greet) });
    }

    /// Saca el ícono (al salir con Ctrl+C, para que no quede un "fantasma").
    pub fn remove() {
        let hwnd = HWND_VAL.load(Ordering::Relaxed);
        if hwnd != 0 {
            let nid = NOTIFYICONDATAW {
                cbSize: size_of::<NOTIFYICONDATAW>() as u32,
                hWnd: HWND(hwnd as _),
                uID: 1,
                ..Default::default()
            };
            unsafe {
                let _ = Shell_NotifyIconW(NIM_DELETE, &nid);
            }
        }
    }

    /// Aviso (globo) junto al ícono. Si la bandeja todavía no arrancó, espera un poco.
    pub fn notify(title: &str, text: &str) {
        let (title, text) = (title.to_string(), text.to_string());
        let _ = std::thread::Builder::new().name("aviso".into()).stack_size(64 * 1024).spawn(move || {
            for _ in 0..50 {
                let hwnd = HWND_VAL.load(Ordering::Relaxed);
                if hwnd != 0 {
                    let mut nid = NOTIFYICONDATAW {
                        cbSize: size_of::<NOTIFYICONDATAW>() as u32,
                        hWnd: HWND(hwnd as _),
                        uID: 1,
                        uFlags: NIF_INFO,
                        dwInfoFlags: NIIF_USER,
                        ..Default::default()
                    };
                    copy_wide(&mut nid.szInfoTitle, &title);
                    copy_wide(&mut nid.szInfo, &text);
                    unsafe {
                        let _ = Shell_NotifyIconW(NIM_MODIFY, &nid);
                    }
                    return;
                }
                std::thread::sleep(std::time::Duration::from_millis(100));
            }
        });
    }

    fn copy_wide(dst: &mut [u16], s: &str) {
        for (d, c) in dst.iter_mut().zip(s.encode_utf16().chain(Some(0))) {
            *d = c;
        }
        if let Some(last) = dst.last_mut() {
            *last = 0;
        }
    }

    unsafe fn add_icon(greet: bool) {
        let mut nid = NOTIFYICONDATAW {
            cbSize: size_of::<NOTIFYICONDATAW>() as u32,
            hWnd: HWND(HWND_VAL.load(Ordering::Relaxed) as _),
            uID: 1,
            uFlags: NIF_ICON | NIF_MESSAGE | NIF_TIP,
            uCallbackMessage: WM_TRAY,
            hIcon: HICON(HICON_VAL.load(Ordering::Relaxed) as _),
            ..Default::default()
        };
        copy_wide(&mut nid.szTip, "Deckito");
        let _ = Shell_NotifyIconW(NIM_ADD, &nid);
        if greet {
            nid.uFlags = NIF_INFO;
            copy_wide(&mut nid.szInfoTitle, "Deckito está andando");
            copy_wide(&mut nid.szInfo, "Queda acá, junto al reloj. Clic para abrir el panel; clic derecho para más opciones.");
            nid.dwInfoFlags = NIIF_USER;
            let _ = Shell_NotifyIconW(NIM_MODIFY, &nid);
        }
    }

    unsafe fn run(greet: bool) {
        let Ok(module) = GetModuleHandleW(None) else { return };
        let hinst = HINSTANCE(module.0);
        let class = w!("DeckitoTray");
        let wc = WNDCLASSW { lpfnWndProc: Some(wndproc), hInstance: hinst, lpszClassName: class, ..Default::default() };
        RegisterClassW(&wc);
        // Ventana oculta (no "message-only": esas no reciben el aviso de reinicio del Explorador).
        let Ok(hwnd) = CreateWindowExW(
            WINDOW_EX_STYLE(0),
            class,
            w!("Deckito"),
            WINDOW_STYLE(0),
            0,
            0,
            0,
            0,
            None,
            None,
            Some(hinst),
            None,
        ) else {
            return;
        };
        HWND_VAL.store(hwnd.0 as isize, Ordering::Relaxed);
        TASKBAR_CREATED.store(RegisterWindowMessageW(w!("TaskbarCreated")), Ordering::Relaxed);

        // Ícono id 1 de los recursos del .exe (assets/deckito.rc), en el tamaño chico del sistema.
        let icon = LoadImageW(
            Some(hinst),
            PCWSTR(1 as _),
            IMAGE_ICON,
            GetSystemMetrics(SM_CXSMICON),
            GetSystemMetrics(SM_CYSMICON),
            LR_DEFAULTCOLOR,
        )
        .map(|h: HANDLE| h.0 as isize)
        .unwrap_or(0);
        HICON_VAL.store(icon, Ordering::Relaxed);
        add_icon(greet);

        let mut msg = MSG::default();
        while GetMessageW(&mut msg, None, 0, 0).as_bool() {
            let _ = TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    }

    unsafe fn menu(hwnd: HWND) {
        let Ok(m) = CreatePopupMenu() else { return };
        let auto = if startup::autostart_enabled() { MF_CHECKED } else { MF_STRING };
        let _ = AppendMenuW(m, MF_STRING, ID_OPEN, w!("Abrir panel"));
        let _ = AppendMenuW(m, MF_STRING | auto, ID_AUTOSTART, w!("Iniciar con Windows"));
        let _ = AppendMenuW(m, MF_SEPARATOR, 0, PCWSTR::null());
        let _ = AppendMenuW(m, MF_STRING, ID_QUIT, w!("Salir"));
        let mut pt = POINT::default();
        let _ = GetCursorPos(&mut pt);
        // Sin esto el menú no se cierra al hacer clic afuera.
        let _ = SetForegroundWindow(hwnd);
        let cmd = TrackPopupMenu(m, TPM_RETURNCMD | TPM_RIGHTBUTTON | TPM_BOTTOMALIGN, pt.x, pt.y, None, hwnd, None);
        let _ = DestroyMenu(m);
        match cmd.0 as usize {
            ID_OPEN => startup::open_panel(PORT.load(Ordering::Relaxed)),
            ID_AUTOSTART => {
                let _ = startup::set_autostart(!startup::autostart_enabled());
            }
            ID_QUIT => {
                remove();
                std::process::exit(0);
            }
            _ => {}
        }
    }

    unsafe extern "system" fn wndproc(hwnd: HWND, msg: u32, wparam: WPARAM, lparam: LPARAM) -> LRESULT {
        if msg == WM_TRAY {
            match (lparam.0 & 0xFFFF) as u32 {
                WM_LBUTTONUP => startup::open_panel(PORT.load(Ordering::Relaxed)),
                WM_RBUTTONUP | WM_CONTEXTMENU => menu(hwnd),
                _ => {}
            }
            return LRESULT(0);
        }
        let tc = TASKBAR_CREATED.load(Ordering::Relaxed);
        if tc != 0 && msg == tc {
            add_icon(false);
            return LRESULT(0);
        }
        DefWindowProcW(hwnd, msg, wparam, lparam)
    }
}

#[cfg(windows)]
pub use imp::{attach_console, notify, remove, spawn};

#[cfg(not(windows))]
pub fn attach_console() -> bool {
    true
}
#[cfg(not(windows))]
pub fn spawn(_port: u16, _greet: bool) {}
#[cfg(not(windows))]
pub fn remove() {}
#[cfg(not(windows))]
pub fn notify(_title: &str, _text: &str) {}
