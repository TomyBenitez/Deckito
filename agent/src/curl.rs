//! Pedidos HTTPS con `curl.exe` (viene con Windows 10/11) en un proceso aparte: el agente no carga
//! TLS ni un cliente HTTP para las pocas veces que habla con internet (uso de Claude, login de
//! Discord). Todo va en la configuración por stdin (`-K -`): tokens y secretos nunca quedan en la
//! línea de comandos, que otros programas pueden leer.

use std::io::Write;
use std::process::{Command, Stdio};

/// Comillas y barras escapadas para un valor de la configuración de curl.
pub fn quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' | '\r' => {}
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

/// Corre curl con esta configuración (líneas `url = "…"`, `header = "…"`, `data-urlencode = "…"`).
/// Devuelve el código HTTP y el cuerpo. Bloquea: llamar desde `spawn_blocking`.
pub fn run(config: &str) -> Result<(u16, Vec<u8>), String> {
    let mut cmd = Command::new("curl.exe");
    cmd.args(["-s", "-m", "15", "-w", "\n%{http_code}", "-K", "-"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    let mut child = cmd.spawn().map_err(|e| format!("no se pudo correr curl.exe: {e}"))?;
    if let Some(mut stdin) = child.stdin.take() {
        let _ = stdin.write_all(config.as_bytes());
    }
    let out = child.wait_with_output().map_err(|e| e.to_string())?;
    let body = out.stdout;
    // La última línea es el código HTTP (`-w`).
    let cut = body.iter().rposition(|&b| b == b'\n').ok_or("sin respuesta")?;
    let code = std::str::from_utf8(&body[cut + 1..]).ok().and_then(|s| s.trim().parse::<u16>().ok()).unwrap_or(0);
    if code == 0 {
        return Err(format!("sin conexión (curl {})", out.status.code().unwrap_or(-1)));
    }
    Ok((code, body[..cut].to_vec()))
}

/// Como `run`, pero sin el límite de 15 s (lo pone la configuración) y devuelve también el
/// Content-Type: (código, tipo, cuerpo). Bloquea.
pub fn fetch(config: &str) -> Result<(u16, String, Vec<u8>), String> {
    let mut cmd = Command::new("curl.exe");
    cmd.args(["-s", "-w", "\n%{content_type}\n%{http_code}", "-K", "-"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    let mut child = cmd.spawn().map_err(|e| format!("no se pudo correr curl.exe: {e}"))?;
    if let Some(mut stdin) = child.stdin.take() {
        let _ = stdin.write_all(config.as_bytes());
    }
    let out = child.wait_with_output().map_err(|e| e.to_string())?;
    let mut body = out.stdout;
    let cut = body.iter().rposition(|&b| b == b'\n').ok_or("sin respuesta")?;
    let code = std::str::from_utf8(&body[cut + 1..]).ok().and_then(|s| s.trim().parse::<u16>().ok()).unwrap_or(0);
    body.truncate(cut);
    let cut = body.iter().rposition(|&b| b == b'\n').ok_or("sin respuesta")?;
    let ctype = String::from_utf8_lossy(&body[cut + 1..]).trim().to_string();
    body.truncate(cut);
    // Cualquier error de curl (también pasarse del tamaño o del tiempo) = nada: un cuerpo cortado
    // por la mitad no sirve.
    if code == 0 || !out.status.success() {
        return Err(format!("sin conexión (curl {})", out.status.code().unwrap_or(-1)));
    }
    Ok((code, ctype, body))
}

/// "2026-12-04T01:30:00.255006+00:00" (o con "Z") → segundos Unix.
pub fn iso_to_unix(s: &str) -> Option<i64> {
    let b = s.as_bytes();
    if b.len() < 19 || b[4] != b'-' || b[7] != b'-' || b[10] != b'T' {
        return None;
    }
    let n = |r: std::ops::Range<usize>| s.get(r)?.parse::<i64>().ok();
    let (y, m, d) = (n(0..4)?, n(5..7)?, n(8..10)?);
    let (hh, mm, ss) = (n(11..13)?, n(14..16)?, n(17..19)?);
    // Días desde 1970-01-01 (algoritmo de Howard Hinnant).
    let y2 = if m <= 2 { y - 1 } else { y };
    let era = y2.div_euclid(400);
    let yoe = y2 - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146097 + doe - 719468;
    // Zona: lo que sigue a los segundos (y a las fracciones).
    let tz = s[19..].trim_start_matches(|c: char| c == '.' || c.is_ascii_digit());
    let offset = match tz.as_bytes().first() {
        Some(b'+') | Some(b'-') if tz.len() >= 6 => {
            let sign = if tz.starts_with('-') { -1 } else { 1 };
            sign * (tz.get(1..3)?.parse::<i64>().ok()? * 3600 + tz.get(4..6)?.parse::<i64>().ok()? * 60)
        }
        _ => 0,
    };
    Some(days * 86400 + hh * 3600 + mm * 60 + ss - offset)
}

#[cfg(test)]
mod tests {
    #[test]
    fn iso() {
        assert_eq!(super::iso_to_unix("1970-01-01T00:00:00Z"), Some(0));
        assert_eq!(super::iso_to_unix("2026-12-04T01:30:00.255006+00:00"), Some(1796347800));
        assert_eq!(super::iso_to_unix("2026-12-03T22:30:00-03:00"), Some(1796347800));
    }

    #[test]
    fn quoting() {
        assert_eq!(super::quote(r#"a"b\c"#), r#""a\"b\\c""#);
    }
}
