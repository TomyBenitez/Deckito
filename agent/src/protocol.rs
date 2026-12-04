//! Mensajes que viajan del agente al celular (JSON por WebSocket).
//!
//! Todos llevan el campo `t` con el tipo:
//!   {"t":"hello","version":"0.1.0"}
//!   {"t":"mode","mode":"iracing"}
//!   {"t":"pc","cpu":12.5,"ram_used":8123456789,"ram_total":34359738368,
//!    "gpu":40.2,"vram_used":4123456789,"vram_total":17179869184,"net_rx":123456,"net_tx":4567}
//!   {"t":"layouts","layouts":{...}}   (ver default_layouts.json)

use serde::Serialize;

use crate::detect::Mode;

#[derive(Serialize, Debug, Clone)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum Msg {
    /// Primer mensaje al conectar.
    Hello { version: &'static str },
    /// El celular tiene que cambiar a la pantalla de este modo.
    Mode { mode: Mode },
    /// Stats generales de la PC (modo escritorio).
    Pc {
        /// Uso total de CPU en %.
        cpu: f32,
        /// RAM usada en bytes.
        ram_used: u64,
        /// RAM total en bytes.
        ram_total: u64,
        /// Uso de la GPU en % (motor más cargado), si se pudo leer.
        gpu: Option<f32>,
        /// VRAM usada / total en bytes.
        vram_used: Option<u64>,
        vram_total: Option<u64>,
        /// Red: bytes por segundo recibidos / enviados (todas las interfaces).
        net_rx: u64,
        net_tx: u64,
        /// Temperaturas en °C (solo con HWiNFO o LibreHardwareMonitor abiertos, ver temps.rs).
        #[serde(skip_serializing_if = "Option::is_none")]
        cpu_temp: Option<f32>,
        #[serde(skip_serializing_if = "Option::is_none")]
        gpu_temp: Option<f32>,
    },
}

impl Msg {
    pub fn to_json(&self) -> String {
        // Serializar estos structs no puede fallar.
        serde_json::to_string(self).expect("serializar Msg")
    }
}
