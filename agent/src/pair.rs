//! Vinculación del celular por Wi-Fi.
//!
//! - Token secreto (256 bits) y certificado TLS propio, guardados en `%APPDATA%\Deckito`.
//! - El celular escanea un QR con `deckito://pair?h=<ip>,<ip>&p=<puerto>&t=<token>&f=<sha256 cert>`.
//!   Se conecta por `wss://` al puerto LAN, fija la huella del certificado (nadie en la red puede
//!   hacerse pasar por la PC) y manda el token en `Authorization: Bearer`.
//! - En el puerto LAN solo existe `/ws`; el panel y `/mod` siguen escuchando únicamente en 127.0.0.1.

use std::{
    io,
    net::{IpAddr, SocketAddr, UdpSocket},
    path::PathBuf,
    sync::Arc,
    time::Duration,
};

use axum::serve::Listener;
use ring::rand::{SecureRandom, SystemRandom};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use tokio::net::{TcpListener, TcpStream};
use tokio_rustls::{server::TlsStream, TlsAcceptor};

pub const DEFAULT_LAN_PORT: u16 = 8766;

/// Datos de vinculación (lo que va en el QR, salvo las IP, que se miran en cada pedido).
pub struct Pairing {
    pub token: String,
    pub fingerprint: String,
    pub port: u16,
    cert: CertificateDer<'static>,
    key: Vec<u8>,
}

pub fn config_dir() -> Option<PathBuf> {
    crate::data_dir()
}

fn random_hex(bytes: usize) -> String {
    let mut b = vec![0u8; bytes];
    SystemRandom::new().fill(&mut b).expect("generador de números aleatorios del sistema");
    hex(&b)
}

fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

impl Pairing {
    /// Lee el token y el certificado de disco, o los crea la primera vez.
    /// Devuelve también si es la primera vez (para abrir el panel y mostrar el QR).
    pub fn load_or_create(port: u16) -> io::Result<(Self, bool)> {
        let dir = config_dir().ok_or_else(|| io::Error::other("no hay APPDATA"))?;
        std::fs::create_dir_all(&dir)?;
        let (tok_p, cert_p, key_p) = (dir.join("token.txt"), dir.join("cert.der"), dir.join("key.der"));

        let mut first = false;
        let token = match std::fs::read_to_string(&tok_p) {
            Ok(t) if t.trim().len() == 64 => t.trim().to_string(),
            _ => {
                first = true;
                let t = random_hex(32);
                std::fs::write(&tok_p, &t)?;
                t
            }
        };
        let (cert, key) = match (std::fs::read(&cert_p), std::fs::read(&key_p)) {
            (Ok(c), Ok(k)) if !c.is_empty() && !k.is_empty() => (c, k),
            _ => {
                let ck = rcgen::generate_simple_self_signed(vec!["deckito".to_string()])
                    .map_err(|e| io::Error::other(format!("certificado: {e}")))?;
                let c = ck.cert.der().to_vec();
                let k = ck.signing_key.serialize_der();
                std::fs::write(&cert_p, &c)?;
                std::fs::write(&key_p, &k)?;
                (c, k)
            }
        };
        let fingerprint = hex(ring::digest::digest(&ring::digest::SHA256, &cert).as_ref());
        Ok((Self { token, fingerprint, port, cert: CertificateDer::from(cert), key }, first))
    }

    /// Token nuevo: los celulares vinculados tienen que volver a escanear.
    pub fn reset_token(&mut self) -> io::Result<()> {
        let t = random_hex(32);
        if let Some(dir) = config_dir() {
            std::fs::write(dir.join("token.txt"), &t)?;
        }
        self.token = t;
        Ok(())
    }

    pub fn acceptor(&self) -> io::Result<TlsAcceptor> {
        let key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(self.key.clone()));
        let config = rustls::ServerConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
            .with_safe_default_protocol_versions()
            .map_err(io::Error::other)?
            .with_no_client_auth()
            .with_single_cert(vec![self.cert.clone()], key)
            .map_err(io::Error::other)?;
        Ok(TlsAcceptor::from(Arc::new(config)))
    }

    /// URL del QR.
    pub fn url(&self, hosts: &[IpAddr]) -> String {
        let h: Vec<String> = hosts.iter().map(|h| h.to_string()).collect();
        format!("deckito://pair?h={}&p={}&t={}&f={}", h.join(","), self.port, self.token, self.fingerprint)
    }

    /// Comparación en tiempo constante (no da pistas del token por cuánto tarda).
    pub fn token_ok(&self, given: &str) -> bool {
        let (a, b) = (self.token.as_bytes(), given.as_bytes());
        a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
    }
}

/// IPv4 privadas de la PC, la de la ruta por defecto primero (el celular prueba en orden).
pub fn lan_hosts() -> Vec<IpAddr> {
    let mut out = Vec::new();
    // "Conectar" un socket UDP no manda nada: solo pregunta qué interfaz usaría.
    if let Ok(s) = UdpSocket::bind("0.0.0.0:0") {
        if s.connect("192.0.2.1:9").is_ok() {
            if let Ok(a) = s.local_addr() {
                out.push(a.ip());
            }
        }
    }
    let nets = sysinfo::Networks::new_with_refreshed_list();
    for (_, data) in nets.iter() {
        for n in data.ip_networks() {
            if let IpAddr::V4(v4) = n.addr {
                if v4.is_private() && !out.contains(&n.addr) {
                    out.push(n.addr);
                }
            }
        }
    }
    out.retain(|ip| matches!(ip, IpAddr::V4(v) if v.is_private()));
    out
}

/// QR como SVG (para el panel).
pub fn qr_svg(url: &str) -> String {
    match qrcode::QrCode::new(url.as_bytes()) {
        Ok(code) => code
            .render::<qrcode::render::svg::Color>()
            .min_dimensions(240, 240)
            .quiet_zone(true)
            .dark_color(qrcode::render::svg::Color("#000000"))
            .light_color(qrcode::render::svg::Color("#ffffff"))
            .build(),
        Err(_) => String::new(),
    }
}

/// QR en texto para la consola.
pub fn qr_text(url: &str) -> String {
    match qrcode::QrCode::new(url.as_bytes()) {
        Ok(code) => code
            .render::<qrcode::render::unicode::Dense1x2>()
            .dark_color(qrcode::render::unicode::Dense1x2::Light)
            .light_color(qrcode::render::unicode::Dense1x2::Dark)
            .quiet_zone(true)
            .build(),
        Err(_) => String::new(),
    }
}

/// Listener TLS para axum: acepta TCP y hace el handshake (máx. 3 s, para que un cliente lento
/// no trabe a los demás).
pub struct TlsListener {
    pub tcp: TcpListener,
    pub acceptor: TlsAcceptor,
}

impl Listener for TlsListener {
    type Io = TlsStream<TcpStream>;
    type Addr = SocketAddr;

    async fn accept(&mut self) -> (Self::Io, Self::Addr) {
        loop {
            let (stream, addr) = match self.tcp.accept().await {
                Ok(x) => x,
                Err(_) => {
                    tokio::time::sleep(Duration::from_millis(100)).await;
                    continue;
                }
            };
            let _ = stream.set_nodelay(true);
            if let Ok(Ok(tls)) = tokio::time::timeout(Duration::from_secs(3), self.acceptor.accept(stream)).await {
                return (tls, addr);
            }
        }
    }

    fn local_addr(&self) -> io::Result<Self::Addr> {
        self.tcp.local_addr()
    }
}
