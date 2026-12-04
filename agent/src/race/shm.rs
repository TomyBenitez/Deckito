//! Memoria compartida de solo lectura (la que publican los sims con `CreateFileMapping`).

#[cfg(windows)]
mod imp {
    use std::mem::size_of;

    use windows::core::PCWSTR;
    use windows::Win32::Foundation::{CloseHandle, HANDLE};
    use windows::Win32::System::Memory::{
        MapViewOfFile, OpenFileMappingW, UnmapViewOfFile, VirtualQuery, FILE_MAP_READ, MEMORY_BASIC_INFORMATION,
        MEMORY_MAPPED_VIEW_ADDRESS,
    };

    pub struct Shm {
        handle: HANDLE,
        view: MEMORY_MAPPED_VIEW_ADDRESS,
        len: usize,
    }

    // La vista y el handle valen para todo el proceso; solo se lee (de un hilo a la vez).
    unsafe impl Send for Shm {}

    impl Shm {
        /// None si el sim todavía no creó el mapeo.
        pub fn open(name: &str) -> Option<Self> {
            let wide: Vec<u16> = name.encode_utf16().chain(Some(0)).collect();
            unsafe {
                let handle = OpenFileMappingW(FILE_MAP_READ.0, false, PCWSTR(wide.as_ptr())).ok()?;
                let view = MapViewOfFile(handle, FILE_MAP_READ, 0, 0, 0);
                if view.Value.is_null() {
                    let _ = CloseHandle(handle);
                    return None;
                }
                // Tamaño real de la vista, para no leer fuera aunque el sim cambie de versión.
                let mut info = MEMORY_BASIC_INFORMATION::default();
                let n = VirtualQuery(Some(view.Value), &mut info, size_of::<MEMORY_BASIC_INFORMATION>());
                let len = if n == 0 { 0 } else { info.RegionSize };
                Some(Self { handle, view, len })
            }
        }

        fn base(&self) -> *const u8 {
            self.view.Value as *const u8
        }

        /// Lee un valor en `off`. Volátil cuando está alineado: el sim escribe mientras leemos y
        /// el compilador no tiene que reusar lecturas anteriores.
        pub fn read<T: Copy>(&self, off: usize) -> Option<T> {
            if off.checked_add(size_of::<T>())? > self.len {
                return None;
            }
            unsafe {
                let p = self.base().add(off) as *const T;
                Some(if p.is_aligned() { p.read_volatile() } else { p.read_unaligned() })
            }
        }

        /// Copia `out.len()` bytes desde `off`.
        pub fn copy(&self, off: usize, out: &mut [u8]) -> bool {
            match off.checked_add(out.len()) {
                Some(end) if end <= self.len => {
                    unsafe { std::ptr::copy_nonoverlapping(self.base().add(off), out.as_mut_ptr(), out.len()) };
                    true
                }
                _ => false,
            }
        }
    }

    impl Drop for Shm {
        fn drop(&mut self) {
            unsafe {
                let _ = UnmapViewOfFile(self.view);
                let _ = CloseHandle(self.handle);
            }
        }
    }
}

#[cfg(not(windows))]
mod imp {
    pub struct Shm;

    impl Shm {
        pub fn open(_name: &str) -> Option<Self> {
            None
        }
        pub fn read<T: Copy>(&self, _off: usize) -> Option<T> {
            None
        }
        pub fn copy(&self, _off: usize, _out: &mut [u8]) -> bool {
            false
        }
    }
}

pub use imp::Shm;
