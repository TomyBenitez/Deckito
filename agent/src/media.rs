//! Lo que suena en la PC (Spotify, YouTube en el navegador, etc.) y el volumen general.
//!
//! - Tema, artista, carátula, progreso y controles: los "controles de transporte de medios" de
//!   Windows (`GlobalSystemMediaTransportControlsSessionManager`, lo mismo que muestra el panel
//!   de volumen de Windows 11).
//! - Volumen: Core Audio (`IAudioEndpointVolume` del dispositivo de salida por defecto).
//!
//! Hilo propio: las llamadas de WinRT bloquean y el runtime de tokio tiene un solo hilo. Duerme
//! hasta que algún celular mire una pantalla con el widget de música ({"t":"watch"}); COM/WinRT
//! se cargan recién ahí.
//! Cada 1 s (o en el acto después de un comando) arma {"t":"media"} y lo manda solo si cambió.

use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};
use std::sync::mpsc::{self, RecvTimeoutError};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use base64::Engine;
use serde_json::{json, Value};
use tokio::sync::broadcast;
use windows::Media::Control::{
    GlobalSystemMediaTransportControlsSession as Session,
    GlobalSystemMediaTransportControlsSessionManager as Manager,
    GlobalSystemMediaTransportControlsSessionPlaybackStatus as Status,
};
use windows::Storage::Streams::DataReader;
use windows::Win32::Media::Audio::Endpoints::IAudioEndpointVolume;
use windows::Win32::Media::Audio::{eMultimedia, eRender, IMMDeviceEnumerator, MMDeviceEnumerator};
use windows::Win32::System::Com::{CoCreateInstance, CoInitializeEx, CLSCTX_ALL, COINIT_MULTITHREADED};

use crate::Shared;

/// Pedidos del celular: {"t":"media_cmd","cmd":"toggle|next|prev"}, {"cmd":"seek","to":segundos},
/// {"cmd":"seek_by","d":±segundos}, {"cmd":"volume","v":0–100}, {"cmd":"mute","on":bool}.
pub enum Cmd {
    Toggle,
    Next,
    Prev,
    Seek(f64),
    SeekBy(f64),
    Volume(f32),
    Mute(bool),
    /// Acceso directo "Silenciar": invierte el silencio.
    MuteToggle,
}

impl Cmd {
    pub fn parse(v: &Value) -> Option<Self> {
        Some(match v.get("cmd")?.as_str()? {
            "toggle" => Self::Toggle,
            "next" => Self::Next,
            "prev" => Self::Prev,
            "seek" => Self::Seek(v.get("to")?.as_f64()?.max(0.0)),
            "seek_by" => Self::SeekBy(v.get("d")?.as_f64()?.clamp(-3600.0, 3600.0)),
            "volume" => Self::Volume((v.get("v")?.as_f64()? / 100.0).clamp(0.0, 1.0) as f32),
            "mute" => Self::Mute(v.get("on")?.as_bool()?),
            _ => return None,
        })
    }
}

/// Carátulas más grandes que esto no se mandan (suelen ser de 300×300, ~30 KB).
const ART_MAX: u64 = 1024 * 1024;
/// Intentos para leer la carátula de un tema (algunas apps la publican un rato después).
const ART_TRIES: u32 = 5;

pub fn spawn(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>) -> mpsc::Sender<Cmd> {
    let (cmd_tx, cmd_rx) = mpsc::channel();
    let _ = std::thread::Builder::new()
        .name("media".into())
        .stack_size(256 * 1024)
        .spawn(move || run(tx, shared, cmd_rx));
    cmd_tx
}

fn run(tx: broadcast::Sender<String>, shared: Arc<Mutex<Shared>>, cmds: mpsc::Receiver<Cmd>) {
    let mut win: Option<Win> = None;
    let mut last = String::new();
    let mut art = ArtState::default();
    loop {
        let cmd = match cmds.recv_timeout(Duration::from_secs(1)) {
            Ok(c) => Some(c),
            Err(RecvTimeoutError::Timeout) => None,
            Err(RecvTimeoutError::Disconnected) => return,
        };
        // Un comando (play/pausa desde otra pantalla) también cuenta como mirar.
        if tx.receiver_count() == 0 || (cmd.is_none() && !crate::watching(&shared, "media")) {
            // Al volver se manda todo de nuevo.
            last.clear();
            art = ArtState::default();
            continue;
        }
        let w = match &mut win {
            Some(w) => w,
            None => match Win::new() {
                Some(w) => win.insert(w),
                None => continue,
            },
        };
        if let Some(c) = cmd {
            w.command(c);
            // Las apps tardan un poco en reflejar el cambio.
            std::thread::sleep(Duration::from_millis(150));
        }
        let (msg, art_msg) = w.read(&mut art);
        if let Some(a) = art_msg {
            shared.lock().unwrap().last_mod.insert("media_art".into(), a.clone());
            let _ = tx.send(a);
        }
        let msg = msg.to_string();
        if msg != last {
            shared.lock().unwrap().last_mod.insert("media".into(), msg.clone());
            let _ = tx.send(msg.clone());
            last = msg;
        }
    }
}

#[derive(Default)]
struct ArtState {
    /// Tema (app + título + artista + álbum) de la última carátula mandada o intentada.
    key: u64,
    id: Option<String>,
    tries: u32,
}

struct Win {
    mgr: Option<Manager>,
}

impl Win {
    fn new() -> Option<Self> {
        // MTA: sirve para COM (volumen) y WinRT (medios). Si ya estaba iniciado, da igual.
        unsafe {
            let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        }
        Some(Self { mgr: Manager::RequestAsync().and_then(|a| a.get()).ok() })
    }

    fn session(&self) -> Option<Session> {
        self.mgr.as_ref()?.GetCurrentSession().ok()
    }

    fn command(&mut self, c: Cmd) {
        match c {
            Cmd::Volume(v) => {
                if let Some(vol) = endpoint_volume() {
                    unsafe {
                        let _ = vol.SetMasterVolumeLevelScalar(v, std::ptr::null());
                        if v > 0.0 {
                            let _ = vol.SetMute(false, std::ptr::null());
                        }
                    }
                }
            }
            Cmd::Mute(on) => {
                if let Some(vol) = endpoint_volume() {
                    unsafe {
                        let _ = vol.SetMute(on, std::ptr::null());
                    }
                }
            }
            Cmd::MuteToggle => {
                if let Some(vol) = endpoint_volume() {
                    unsafe {
                        let on = vol.GetMute().map(|m| m.as_bool()).unwrap_or(false);
                        let _ = vol.SetMute(!on, std::ptr::null());
                    }
                }
            }
            Cmd::Toggle | Cmd::Next => {
                let Some(s) = self.session() else { return };
                let op = if matches!(c, Cmd::Toggle) { s.TryTogglePlayPauseAsync() } else { s.TrySkipNextAsync() };
                let _ = op.and_then(|o| o.get());
            }
            // Anterior: si la app no tiene "anterior" (un video suelto de YouTube), vuelve al principio.
            Cmd::Prev => {
                let Some(s) = self.session() else { return };
                let can_prev = s
                    .GetPlaybackInfo()
                    .and_then(|i| i.Controls())
                    .and_then(|c| c.IsPreviousEnabled())
                    .unwrap_or(false);
                if can_prev {
                    let _ = s.TrySkipPreviousAsync().and_then(|o| o.get());
                } else {
                    seek_to(&s, 0.0);
                }
            }
            Cmd::Seek(to) => {
                if let Some(s) = self.session() {
                    seek_to(&s, to);
                }
            }
            Cmd::SeekBy(d) => {
                if let Some(s) = self.session() {
                    if let Some((pos, _)) = position(&s) {
                        seek_to(&s, (pos + d).max(0.0));
                    }
                }
            }
        }
    }

    /// Estado actual y, si cambió el tema, la carátula ({"t":"media_art"}).
    fn read(&mut self, art: &mut ArtState) -> (Value, Option<String>) {
        let (volume, muted) = endpoint_volume()
            .and_then(|v| unsafe { Some((v.GetMasterVolumeLevelScalar().ok()?, v.GetMute().ok()?.as_bool())) })
            .map_or((None, false), |(v, m)| (Some((v * 100.0).round() as i64), m));

        let none = json!({ "t": "media", "title": null, "volume": volume, "muted": muted });
        let Some(s) = self.session() else {
            *art = ArtState::default();
            return (none, None);
        };
        let Ok(props) = s.TryGetMediaPropertiesAsync().and_then(|a| a.get()) else { return (none, None) };
        let text = |r: windows::core::Result<windows::core::HSTRING>| r.map(|h| h.to_string()).unwrap_or_default();
        let title = text(props.Title());
        if title.is_empty() {
            return (none, None);
        }
        let artist = text(props.Artist());
        let album = text(props.AlbumTitle());
        let app = app_name(&text(s.SourceAppUserModelId()));

        let info = s.GetPlaybackInfo().ok();
        let playing = info.as_ref().and_then(|i| i.PlaybackStatus().ok()) == Some(Status::Playing);
        let controls = info.as_ref().and_then(|i| i.Controls().ok());
        let can = |f: &dyn Fn(&windows::Media::Control::GlobalSystemMediaTransportControlsSessionPlaybackControls) -> windows::core::Result<bool>| {
            controls.as_ref().and_then(|c| f(c).ok()).unwrap_or(false)
        };

        let (pos, dur) = match position(&s) {
            Some((p, d)) => (Some(p as i64), Some(d as i64)),
            None => (None, None),
        };

        // Carátula: una vez por tema (con reintentos si la app todavía no la publicó).
        let mut h = DefaultHasher::new();
        (&app, &title, &artist, &album).hash(&mut h);
        let key = h.finish();
        if key != art.key {
            *art = ArtState { key, id: None, tries: 0 };
        }
        let mut art_msg = None;
        if art.id.is_none() && art.tries < ART_TRIES {
            art.tries += 1;
            if let Some(bytes) = thumbnail(&props) {
                let id = format!("{key:016x}");
                art_msg = Some(
                    json!({
                        "t": "media_art",
                        "id": id,
                        "data": base64::engine::general_purpose::STANDARD.encode(bytes),
                    })
                    .to_string(),
                );
                art.id = Some(id);
            }
        }

        let msg = json!({
            "t": "media",
            "app": app,
            "title": title,
            "artist": artist,
            "album": album,
            "playing": playing,
            "pos": pos,
            "dur": dur,
            "art": art.id,
            "can_prev": can(&|c| c.IsPreviousEnabled()),
            "can_next": can(&|c| c.IsNextEnabled()),
            "can_toggle": can(&|c| c.IsPlayPauseToggleEnabled()),
            "can_seek": dur.is_some() && can(&|c| c.IsPlaybackPositionEnabled()),
            "volume": volume,
            "muted": muted,
        });
        (msg, art_msg)
    }
}

const TICKS: f64 = 10_000_000.0; // TimeSpan de WinRT: 100 ns

/// Posición y duración en segundos: la última posición que informó la app más lo que pasó desde
/// entonces si está sonando (las apps la informan cada tanto, no todo el tiempo).
fn position(s: &Session) -> Option<(f64, f64)> {
    let tl = s.GetTimelineProperties().ok()?;
    let start = tl.StartTime().map(|t| t.Duration).unwrap_or(0);
    let end = tl.EndTime().map(|t| t.Duration).unwrap_or(0);
    if end <= start {
        return None;
    }
    let mut p = tl.Position().map(|t| t.Duration).unwrap_or(0) - start;
    let playing = s.GetPlaybackInfo().and_then(|i| i.PlaybackStatus()).ok() == Some(Status::Playing);
    let updated = tl.LastUpdatedTime().map(|t| t.UniversalTime).unwrap_or(0);
    if playing && updated > 0 {
        p += (filetime_now() - updated).max(0);
    }
    Some((p.clamp(0, end - start) as f64 / TICKS, (end - start) as f64 / TICKS))
}

/// Salta a `secs` desde el principio (si la app lo permite; YouTube en Chrome sí).
fn seek_to(s: &Session, secs: f64) {
    let Ok(tl) = s.GetTimelineProperties() else { return };
    let start = tl.StartTime().map(|t| t.Duration).unwrap_or(0);
    let end = tl.EndTime().map(|t| t.Duration).unwrap_or(0);
    let mut to = start + (secs * TICKS) as i64;
    if end > start {
        // Un poco antes del final: justo en el final algunas apps pasan al siguiente.
        to = to.min(end - TICKS as i64);
    }
    let _ = s.TryChangePlaybackPositionAsync(to.max(start)).and_then(|o| o.get());
}

/// Volumen del dispositivo de salida por defecto (se busca cada vez: puede cambiar, p. ej. auriculares).
fn endpoint_volume() -> Option<IAudioEndpointVolume> {
    unsafe {
        let en: IMMDeviceEnumerator = CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL).ok()?;
        let dev = en.GetDefaultAudioEndpoint(eRender, eMultimedia).ok()?;
        dev.Activate(CLSCTX_ALL, None).ok()
    }
}

fn thumbnail(props: &windows::Media::Control::GlobalSystemMediaTransportControlsSessionMediaProperties) -> Option<Vec<u8>> {
    let stream = props.Thumbnail().ok()?.OpenReadAsync().ok()?.get().ok()?;
    let size = stream.Size().ok()?;
    if size == 0 || size > ART_MAX {
        return None;
    }
    let reader = DataReader::CreateDataReader(&stream).ok()?;
    let n = reader.LoadAsync(size as u32).ok()?.get().ok()?;
    let mut buf = vec![0u8; n as usize];
    reader.ReadBytes(&mut buf).ok()?;
    Some(buf)
}

/// Ahora en el formato de `DateTime` de WinRT (intervalos de 100 ns desde 1601).
fn filetime_now() -> i64 {
    let unix = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default();
    (unix.as_nanos() / 100) as i64 + 116_444_736_000_000_000
}

/// "Spotify.exe" → "Spotify", "SpotifyAB.SpotifyMusic_…!Spotify" → "Spotify", "MSEdge" → "Edge".
fn app_name(aumid: &str) -> String {
    let lower = aumid.to_ascii_lowercase();
    if lower.contains("msedge") {
        return "Edge".into();
    }
    if lower.contains("chrome") {
        return "Chrome".into();
    }
    if lower.contains("firefox") || aumid == "308046B0AF4A39CB" {
        return "Firefox".into();
    }
    if lower.contains("opera") {
        return "Opera".into();
    }
    let s = aumid.rsplit('!').next().unwrap_or(aumid);
    let s = s.strip_suffix(".exe").or_else(|| s.strip_suffix(".EXE")).unwrap_or(s);
    let s = s.rsplit(['\\', '/']).next().unwrap_or(s);
    let s = s.rsplit('.').next().unwrap_or(s);
    s.to_string()
}
