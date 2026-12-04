//! % de CPU total. En Windows con `GetSystemTimes` (kernel32): sysinfo usa PDH para esto, y
//! cargar PDH le suma varios MB de RAM al agente. En otros sistemas, sysinfo.

#[cfg(windows)]
pub struct Cpu {
    prev: Option<(u64, u64)>, // (idle, total) en unidades de 100 ns
}

#[cfg(windows)]
impl Cpu {
    pub fn new() -> Self {
        let mut c = Self { prev: None };
        c.prev = c.times();
        c
    }

    fn times(&self) -> Option<(u64, u64)> {
        use windows::Win32::Foundation::FILETIME;
        use windows::Win32::System::Threading::GetSystemTimes;
        let (mut idle, mut kernel, mut user) = (FILETIME::default(), FILETIME::default(), FILETIME::default());
        unsafe { GetSystemTimes(Some(&mut idle), Some(&mut kernel), Some(&mut user)).ok()? };
        let v = |f: FILETIME| (f.dwHighDateTime as u64) << 32 | f.dwLowDateTime as u64;
        // El tiempo de kernel ya incluye el idle.
        Some((v(idle), v(kernel) + v(user)))
    }

    /// % de uso desde la llamada anterior.
    pub fn usage(&mut self) -> f32 {
        let Some(now) = self.times() else { return 0.0 };
        let pct = match self.prev {
            Some((idle0, total0)) if now.1 > total0 => {
                let (idle, total) = (now.0 - idle0, now.1 - total0);
                (1.0 - idle as f64 / total as f64) * 100.0
            }
            _ => 0.0,
        };
        self.prev = Some(now);
        pct.clamp(0.0, 100.0) as f32
    }
}

#[cfg(not(windows))]
pub struct Cpu(sysinfo::System);

#[cfg(not(windows))]
impl Cpu {
    pub fn new() -> Self {
        let mut s = sysinfo::System::new();
        s.refresh_cpu_usage();
        Self(s)
    }

    pub fn usage(&mut self) -> f32 {
        self.0.refresh_cpu_usage();
        self.0.global_cpu_usage()
    }
}
