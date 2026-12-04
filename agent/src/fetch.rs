//! Internet de la PC para el celular (`GET /fetch?url=…`).
//!
//! Si el celular no tiene internet (datos apagados, Wi-Fi sin salida, solo el cable), la app pide
//! acá lo que iba a bajar (noticias, clima, imágenes, actualizaciones) y el agente lo baja con
//! `curl.exe`. Solo:
//! - el celular: por USB (127.0.0.1 + header `X-Deckito`, que un navegador no puede mandar sin
//!   preflight CORS, y el agente no lo contesta) o por Wi-Fi con el token de la vinculación;
//! - `https://` a nombres públicos (nada de IPs, `localhost` ni nombres de la red local), también en
//!   las redirecciones;
//! - GET, hasta 20 MB y 2 minutos.

use axum::http::{header, HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};

const MAX_BYTES: u64 = 20 * 1024 * 1024;

/// ¿Se puede bajar esta URL por la PC?
pub fn url_ok(url: &str) -> bool {
    if url.len() > 4096 || url.chars().any(|c| c.is_whitespace() || c.is_control() || c == '"' || c == '\\') {
        return false;
    }
    let Some(rest) = url.strip_prefix("https://") else { return false };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    if authority.contains('@') || authority.starts_with('[') {
        return false; // usuario en la URL o IPv6 literal
    }
    let host = authority.rsplit_once(':').map_or(authority, |(h, _)| h).trim_end_matches('.').to_ascii_lowercase();
    if host.is_empty() || !host.contains('.') || host.parse::<std::net::IpAddr>().is_ok() {
        return false;
    }
    // Ningún número suelto como último tramo (p. ej. "10.0.0.1" escrito raro).
    if host.rsplit('.').next().is_some_and(|tld| tld.chars().all(|c| c.is_ascii_digit())) {
        return false;
    }
    const LOCAL: &[&str] = &[".local", ".lan", ".home", ".internal", ".localdomain", ".localhost", ".home.arpa", ".corp"];
    !LOCAL.iter().any(|s| host.ends_with(s))
}

/// Baja `url` y la devuelve tal cual (código, tipo y cuerpo).
pub async fn get(url: String, headers: &HeaderMap) -> Response {
    if !url_ok(&url) {
        return (StatusCode::BAD_REQUEST, "solo https a sitios públicos").into_response();
    }
    let ua = headers
        .get(header::USER_AGENT)
        .and_then(|v| v.to_str().ok())
        .filter(|v| v.len() < 300)
        .unwrap_or("Deckito")
        .to_string();
    let accept = headers.get(header::ACCEPT).and_then(|v| v.to_str().ok()).filter(|v| v.len() < 300).map(str::to_string);
    let mut conf = format!(
        "url = {}\nlocation\nmax-redirs = 5\nproto = \"=https\"\nproto-redir = \"=https\"\nmax-filesize = {MAX_BYTES}\nmax-time = 120\nconnect-timeout = 10\nheader = {}\n",
        crate::curl::quote(&url),
        crate::curl::quote(&format!("User-Agent: {ua}")),
    );
    if let Some(a) = accept {
        conf.push_str(&format!("header = {}\n", crate::curl::quote(&format!("Accept: {a}"))));
    }
    match tokio::task::spawn_blocking(move || crate::curl::fetch(&conf)).await {
        Ok(Ok((code, ctype, body))) => {
            let status = StatusCode::from_u16(code).unwrap_or(StatusCode::BAD_GATEWAY);
            let mut r = (status, body).into_response();
            if let Ok(v) = HeaderValue::from_str(&ctype) {
                if !ctype.is_empty() {
                    r.headers_mut().insert(header::CONTENT_TYPE, v);
                }
            }
            r
        }
        Ok(Err(e)) => (StatusCode::BAD_GATEWAY, format!("la PC tampoco pudo: {e}")).into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

#[cfg(test)]
mod tests {
    use super::url_ok;

    #[test]
    fn urls() {
        assert!(url_ok("https://www.infobae.com/arc/outboundfeeds/rss/"));
        assert!(url_ok("https://api.open-meteo.com/v1/forecast?latitude=-34.60"));
        assert!(url_ok("https://github.com:443/a"));
        assert!(!url_ok("http://example.com/"));
        assert!(!url_ok("https://127.0.0.1/"));
        assert!(!url_ok("https://192.168.1.1:8080/"));
        assert!(!url_ok("https://[::1]/"));
        assert!(!url_ok("https://localhost/"));
        assert!(!url_ok("https://router.local/"));
        assert!(!url_ok("https://user@example.com/"));
        assert!(!url_ok("https://intranet/"));
        assert!(!url_ok("file:///c:/windows"));
    }
}
