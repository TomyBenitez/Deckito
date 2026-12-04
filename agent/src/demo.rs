//! Datos falsos para probar las pantallas del celular sin tener el juego/mod.
//!   cargo run --release -- --demo race
//!   cargo run --release -- --demo mc

use std::time::{Duration, Instant};

use serde_json::json;
use tokio::sync::broadcast;

use crate::detect::Mode;

#[derive(Clone, Copy, Debug)]
pub enum Demo {
    Race,
    Minecraft,
}

impl Demo {
    pub fn parse(s: &str) -> Option<Self> {
        match s {
            "race" | "iracing" => Some(Self::Race),
            "mc" | "minecraft" => Some(Self::Minecraft),
            _ => None,
        }
    }

    pub fn mode(self) -> Mode {
        match self {
            Self::Race => Mode::Iracing,
            Self::Minecraft => Mode::Minecraft,
        }
    }
}

pub async fn run(demo: Demo, tx: broadcast::Sender<String>) {
    match demo {
        Demo::Race => race(tx).await,
        Demo::Minecraft => minecraft(tx).await,
    }
}

fn lap_time(secs: f64) -> String {
    let m = (secs / 60.0).floor();
    format!("{}:{:06.3}", m as u32, secs - m * 60.0)
}

/// Auto acelerando y pasando cambios, a 30 Hz.
async fn race(tx: broadcast::Sender<String>) {
    const RPM_MAX: f64 = 8500.0;
    const SHIFT: f64 = 8000.0;
    let start = Instant::now();
    let mut tick = tokio::time::interval(Duration::from_millis(33));
    let (mut gear, mut rpm) = (1i32, 3000.0f64);

    loop {
        tick.tick().await;
        let t = start.elapsed().as_secs_f64();

        // Sube RPM; un poco después del punto de cambio, pasa de marcha.
        rpm += 2600.0 / 30.0 / (gear as f64 * 0.35 + 0.6);
        if rpm > SHIFT + 250.0 {
            if gear < 6 {
                gear += 1;
                rpm = 5600.0;
            } else {
                gear = 2;
                rpm = 4500.0;
            }
        }
        let speed = rpm / RPM_MAX * (45.0 + gear as f64 * 42.0);
        let lap = t % 102.0;
        let lr = [1, 2, 1, 3, 4, 1, 5][(t / 3.0) as usize % 7];

        let msg = json!({
            "t": "race",
            "gear": gear,
            "rpm": rpm.round(),
            "rpm_max": RPM_MAX,
            "shift_rpm": SHIFT,
            "sl_first": 6200.0,
            "sl_last": SHIFT,
            "sl_blink": SHIFT + 150.0,
            "speed": speed.round(),
            "water": 88.0 + (t / 20.0).sin() * 6.0,
            "oil": 104.0 + (t / 25.0).sin() * 8.0,
            "fuel": (60.0 - t * 0.05).max(0.0),
            "fuel_laps": ((60.0 - t * 0.05).max(0.0) / 2.6),
            "delta": (t / 3.0).sin() * 0.4,
            "lap": lap_time(lap),
            "best": "1:41.900",
            "pos": 3,
            "inc": (t / 15.0) as i32 % 20,
            "inc_limit": 17,
            // Frena cada 6 s un segundo y medio; si no, acelera.
            "thr": if t % 6.0 < 1.5 { 0 } else { ((t % 6.0 - 1.5) * 60.0).min(100.0) as i32 },
            "brk": if t % 6.0 < 1.5 { (100.0 - (t % 6.0) * 55.0).max(10.0) as i32 } else { 0 },
            "abs": t % 6.0 < 0.4,
            "lr": lr,
            "ahead": {"gap": ((1.2 + (t / 5.0).sin()) * 10.0).round() / 10.0, "name": "Max Rossi", "num": "44", "pos": 2, "laps": 0},
            "behind": {"gap": ((0.8 + (t / 7.0).cos() * 0.5) * 10.0).round() / 10.0, "name": "Lucía Pérez", "num": "7", "pos": 4, "laps": -1}
        });
        let _ = tx.send(msg.to_string());
    }
}

/// Jugador caminando y gastando la armadura, a 2 Hz.
async fn minecraft(tx: broadcast::Sender<String>) {
    let start = Instant::now();
    let mut tick = tokio::time::interval(Duration::from_millis(500));

    loop {
        tick.tick().await;
        let t = start.elapsed().as_secs_f64();
        let wear = (t * 2.0) as i64;

        // Ciclo de 20 s: los últimos 8 bajo el agua (el aire baja y después se recupera).
        let cycle = t % 20.0;
        let air = if cycle < 12.0 { 300 } else { (300.0 - (cycle - 12.0) * 40.0).max(0.0) as i64 };
        let weather = ["clear", "rain", "thunder"][(t as usize / 20) % 3];
        // Estados del HUD, 6 s cada uno: normal, veneno, wither, congelado, absorción, hardcore,
        // efecto de hambre. La comida y la saturación cambian en cada uno para ver el borde dorado.
        let phase = (t as i64 / 6) % 7;
        let (food, sat): (i64, f64) = [(20, 20.0), (20, 9.5), (18, 4.0), (14, 14.0), (20, 1.5), (9, 0.0), (16, 6.75)][phase as usize];
        let hp = [20.0, 15.0, 11.0, 13.0, 17.0, 7.0, 19.0][phase as usize];
        // Hora, clima, luz, velocidad y muerte (aparte: todo junto pasa el límite del macro json!).
        let world = json!({
            "sat": sat,
            // Un día del juego cada 2 minutos.
            "clock": ((t * 12.0) as i64 + 6 * 60) % 1440,
            "day": (t / 120.0) as i64,
            "weather": weather,
            "light_block": (t as i64 / 3) % 16,
            // Bajo tierra (sin cielo): la luz total es la de bloque.
            "light_sky": 0,
            "light": (t as i64 / 3) % 16,
            "spawn": (t as i64 / 3) % 16 == 0,
            "speed": 4.3 + (t / 2.0).sin() * 1.2,
            "hspeed": 4.3 + (t / 2.0).sin() * 1.2,
            "yaw": (t * 30.0) as i64 % 360,
            "death": {"dim": "minecraft:overworld", "pos": [180, 63, -250]}
        });
        let mut msg = json!({
            "t": "mc",
            "pos": [124.5 + t * 1.5, 64.0 + (t / 4.0).sin() * 3.0, -310.2 + t * 0.7],
            "dim": "minecraft:overworld",
            "biome": "minecraft:plains",
            "hp": hp,
            "hp_max": 20.0,
            "absorb": if phase == 4 { 8.0 } else { 0.0 },
            "food": food,
            "air": air,
            "air_max": 300,
            "underwater": cycle >= 12.0,
            "armor_pts": 17,
            "poison": phase == 1,
            "hunger_fx": phase == 6,
            "wither": phase == 2,
            "frozen": phase == 3,
            "hardcore": phase == 5,
            "xp_level": 12,
            "xp_progress": (t / 10.0) % 1.0,
            "slim": false,
            // "tex": la app muestra el ícono si alguien (el mod) mandó esa textura; si no, el nombre.
            "armor": [
                {"slot": "head",  "item": "minecraft:diamond_helmet",     "tex": "minecraft:item/diamond_helmet",     "dmg": (40 + wear) % 363, "max": 363},
                {"slot": "chest", "item": "minecraft:diamond_chestplate", "tex": "minecraft:item/diamond_chestplate", "dmg": (300 + wear) % 528, "max": 528},
                {"slot": "legs",  "item": "minecraft:iron_leggings",      "tex": "minecraft:item/iron_leggings",      "dmg": (180 + wear) % 225, "max": 225},
                {"slot": "feet",  "item": "minecraft:diamond_boots",      "tex": "minecraft:item/diamond_boots",      "dmg": (380 + wear) % 429, "max": 429}
            ],
            "held": {"slot": "mainhand", "item": "minecraft:netherite_pickaxe", "tex": "minecraft:item/netherite_pickaxe", "count": 1, "dmg": (900 + wear) % 2031, "max": 2031},
            "offhand": {"slot": "offhand", "item": "minecraft:torch", "name": "Antorcha", "tex": "minecraft:block/torch", "count": 48, "dmg": 0, "max": 0},
            "effects": [
                {"id": "minecraft:speed", "name": "Velocidad", "tex": "minecraft:mob_effect/speed",
                 "amp": 1, "secs": (180.0 - t).max(0.0) as i64, "ambient": false, "good": true},
                {"id": "minecraft:night_vision", "name": "Visión nocturna", "tex": "minecraft:mob_effect/night_vision",
                 "amp": 0, "secs": -1, "ambient": true, "good": true},
                {"id": "minecraft:poison", "name": "Veneno", "tex": "minecraft:mob_effect/poison",
                 "amp": 0, "secs": 45 - (t as i64 % 45), "ambient": false, "good": false}
            ],
            "fps": 144
        });
        if let (Some(m), serde_json::Value::Object(w)) = (msg.as_object_mut(), world) {
            m.extend(w);
        }
        let _ = tx.send(msg.to_string());
    }
}
