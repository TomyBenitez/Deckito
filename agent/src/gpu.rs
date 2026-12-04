//! Uso de GPU y VRAM en Windows, con las mismas estadísticas del kernel gráfico que usa el
//! Administrador de tareas (`D3DKMTQueryStatistics`).
//!
//! Por qué así y no con PDH o gdi32/DXGI: PDH carga sus proveedores de contadores, e importar
//! gdi32 inicializa la parte gráfica de Win32 en el proceso. Las dos cosas le suman 5–6 MB de RAM
//! al agente desde que arranca. En cambio, `win32u.dll` (donde vive la implementación real,
//! `NtGdiDdDDI*`) se carga recién la primera vez que hace falta, y no suma casi nada.
//!
//! - Uso: por cada motor ("node": 3D, copy, video…) el tiempo acumulado de ejecución; el % es
//!   Δtiempo/Δreloj y el de la GPU es el del motor más cargado.
//! - VRAM: segmentos de memoria propia de la placa (no "aperture"): usada = bytes residentes,
//!   total = límite de commit.
//! - Se mira solo la placa con más VRAM, para no mezclar con el iGPU del procesador.

#[cfg(windows)]
mod imp {
    use std::time::Instant;

    use windows::core::{s, w};
    use windows::Wdk::Graphics::Direct3D::{
        D3DKMT_ADAPTERINFO, D3DKMT_CLOSEADAPTER, D3DKMT_ENUMADAPTERS2, D3DKMT_QUERYSTATISTICS,
        D3DKMT_QUERYSTATISTICS_ADAPTER, D3DKMT_QUERYSTATISTICS_NODE, D3DKMT_QUERYSTATISTICS_SEGMENT,
        D3DKMT_QUERYSTATISTICS_TYPE,
    };
    use windows::Win32::Foundation::{LUID, NTSTATUS};
    use windows::Win32::System::LibraryLoader::{GetProcAddress, LoadLibraryExW, LOAD_LIBRARY_SEARCH_SYSTEM32};

    type QueryFn = unsafe extern "system" fn(*const D3DKMT_QUERYSTATISTICS) -> NTSTATUS;
    type EnumFn = unsafe extern "system" fn(*mut D3DKMT_ENUMADAPTERS2) -> NTSTATUS;
    type CloseFn = unsafe extern "system" fn(*const D3DKMT_CLOSEADAPTER) -> NTSTATUS;

    pub struct Gpu {
        query_fn: QueryFn,
        luid: LUID,
        nodes: u32,
        segments: Vec<u32>,
        vram_total: u64,
        /// Tiempo de ejecución de cada motor en la muestra anterior (unidades de 100 ns).
        prev: Vec<i64>,
        prev_at: Instant,
    }

    pub struct Reading {
        pub usage: f32,
        pub vram_used: u64,
        pub vram_total: u64,
    }

    impl Gpu {
        pub fn new() -> Option<Self> {
            let (query_fn, enum_fn, close_fn) = unsafe {
                let lib = LoadLibraryExW(w!("win32u.dll"), None, LOAD_LIBRARY_SEARCH_SYSTEM32).ok()?;
                let q = GetProcAddress(lib, s!("NtGdiDdDDIQueryStatistics"))?;
                let e = GetProcAddress(lib, s!("NtGdiDdDDIEnumAdapters2"))?;
                let c = GetProcAddress(lib, s!("NtGdiDdDDICloseAdapter"))?;
                (
                    std::mem::transmute::<_, QueryFn>(q),
                    std::mem::transmute::<_, EnumFn>(e),
                    std::mem::transmute::<_, CloseFn>(c),
                )
            };

            // Elegir la placa con más VRAM propia.
            let mut best: Option<Gpu> = None;
            for luid in adapters(enum_fn, close_fn) {
                let Some(q) = query(query_fn, luid, D3DKMT_QUERYSTATISTICS_ADAPTER, |_| {}) else { continue };
                let info = unsafe { q.QueryResult.AdapterInformation };
                let (mut segments, mut vram_total) = (Vec::new(), 0u64);
                for id in 0..info.NbSegments {
                    let Some(s) = query(query_fn, luid, D3DKMT_QUERYSTATISTICS_SEGMENT, |q| {
                        q.Anonymous.QuerySegment.SegmentId = id;
                    }) else { continue };
                    let s = unsafe { s.QueryResult.SegmentInformation };
                    if s.Aperture == 0 {
                        segments.push(id);
                        vram_total += s.CommitLimit;
                    }
                }
                if vram_total > best.as_ref().map_or(0, |b| b.vram_total) {
                    best = Some(Gpu {
                        query_fn,
                        luid,
                        nodes: info.NodeCount,
                        segments,
                        vram_total,
                        prev: Vec::new(),
                        prev_at: Instant::now(),
                    });
                }
            }
            let mut gpu = best?;
            gpu.prev = gpu.running_times();
            Some(gpu)
        }

        pub fn read(&mut self) -> Option<Reading> {
            let now = Instant::now();
            let wall = now.duration_since(self.prev_at).as_nanos() as f64 / 100.0;
            let times = self.running_times();
            let mut usage = 0.0f64;
            if wall > 0.0 {
                for (t, p) in times.iter().zip(&self.prev) {
                    usage = usage.max((t - p).max(0) as f64 / wall * 100.0);
                }
            }
            self.prev = times;
            self.prev_at = now;

            let mut vram_used = 0u64;
            for &id in &self.segments {
                if let Some(q) = query(self.query_fn, self.luid, D3DKMT_QUERYSTATISTICS_SEGMENT, |q| {
                    q.Anonymous.QuerySegment.SegmentId = id;
                }) {
                    vram_used += unsafe { q.QueryResult.SegmentInformation.BytesResident };
                }
            }
            Some(Reading { usage: usage.min(100.0) as f32, vram_used, vram_total: self.vram_total })
        }

        fn running_times(&self) -> Vec<i64> {
            (0..self.nodes)
                .map(|id| {
                    query(self.query_fn, self.luid, D3DKMT_QUERYSTATISTICS_NODE, |q| {
                        q.Anonymous.QueryNode.NodeId = id;
                    })
                    .map_or(0, |q| unsafe { q.QueryResult.NodeInformation.GlobalInformation.RunningTime })
                })
                .collect()
        }
    }

    /// LUID de cada placa (los handles que abre la enumeración se cierran enseguida).
    fn adapters(enum_fn: EnumFn, close_fn: CloseFn) -> Vec<LUID> {
        unsafe {
            let mut e = D3DKMT_ENUMADAPTERS2::default();
            if enum_fn(&mut e).0 < 0 || e.NumAdapters == 0 {
                return Vec::new();
            }
            let mut list = vec![D3DKMT_ADAPTERINFO::default(); e.NumAdapters as usize];
            e.pAdapters = list.as_mut_ptr();
            if enum_fn(&mut e).0 < 0 {
                return Vec::new();
            }
            list.truncate(e.NumAdapters as usize);
            for a in &list {
                let _ = close_fn(&D3DKMT_CLOSEADAPTER { hAdapter: a.hAdapter });
            }
            list.into_iter().map(|a| a.AdapterLuid).collect()
        }
    }

    fn query(
        f: QueryFn,
        luid: LUID,
        kind: D3DKMT_QUERYSTATISTICS_TYPE,
        set: impl FnOnce(&mut D3DKMT_QUERYSTATISTICS),
    ) -> Option<Box<D3DKMT_QUERYSTATISTICS>> {
        // El struct pesa ~1 KB: va en el heap.
        let mut q = Box::<D3DKMT_QUERYSTATISTICS>::default();
        q.Type = kind;
        q.AdapterLuid = luid;
        set(&mut q);
        let status = unsafe { f(&*q) };
        (status.0 >= 0).then_some(q)
    }
}

#[cfg(windows)]
pub use imp::Gpu;

#[cfg(not(windows))]
pub struct Gpu;
#[cfg(not(windows))]
pub struct Reading {
    pub usage: f32,
    pub vram_used: u64,
    pub vram_total: u64,
}
#[cfg(not(windows))]
impl Gpu {
    pub fn new() -> Option<Self> {
        None
    }
    pub fn read(&mut self) -> Option<Reading> {
        None
    }
}
