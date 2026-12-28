//! Room broadcast: a small read-only web server that lists the files one device shares and serves
//! them by number, so anyone nearby can pick and download them in a browser, with no app needed.
//!
//! Only the files chosen for the room can be reached (by index, never by path), and only under
//! `/r/<token>/`, where the token is random for each room.

use std::collections::HashSet;
use std::io::SeekFrom;
use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, UNIX_EPOCH};

use serde_json::json;
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Semaphore;
use tokio_util::sync::CancellationToken;

use crate::crypto::{eq_hex, random_hex};

/// Port the room's web page uses (any free port when it is taken).
pub const DEFAULT_ROOM_PORT: u16 = 53872;
/// Most files one room lists.
pub const MAX_ROOM_FILES: usize = 20_000;
/// The page every browser gets (the same file the Android app serves).
pub const PAGE: &str = include_str!("../../../protocol/room/index.html");

#[derive(Debug, Clone)]
pub struct RoomFile {
    /// Path shown in the room (`Notes/week1.pdf`).
    pub rel: String,
    pub path: PathBuf,
    pub size: u64,
    pub mtime_ms: u64,
}

/// What people did in the room, for the host's screen.
#[derive(Default)]
pub struct RoomStats {
    /// Files downloaded to the end.
    pub downloads: AtomicU64,
    /// Bytes sent.
    pub bytes: AtomicU64,
    /// Downloads running now.
    pub active: AtomicUsize,
    /// Addresses that opened the room.
    pub visitors: Mutex<HashSet<IpAddr>>,
}

impl RoomStats {
    pub fn visitor_count(&self) -> usize {
        self.visitors.lock().unwrap().len()
    }
}

struct RoomData {
    name: String,
    token: String,
    files: Vec<RoomFile>,
    stats: Arc<RoomStats>,
}

pub struct Room {
    pub port: u16,
    pub token: String,
    pub name: String,
    pub files: usize,
    pub bytes: u64,
    pub stats: Arc<RoomStats>,
    shutdown: CancellationToken,
}

impl Room {
    pub fn stop(&self) {
        self.shutdown.cancel();
    }
    /// Address of the room's page on this device at `ip`.
    pub fn url(&self, ip: &str) -> String {
        format!("http://{ip}:{}/r/{}/", self.port, self.token)
    }
}

impl Drop for Room {
    fn drop(&mut self) {
        self.shutdown.cancel();
    }
}

/// Starts a room serving `files`. Uses `port`, or any free port if it is taken.
pub async fn start(name: String, mut files: Vec<RoomFile>, port: u16) -> std::io::Result<Room> {
    files.truncate(MAX_ROOM_FILES);
    let listener = match TcpListener::bind(("0.0.0.0", port)).await {
        Ok(l) => l,
        Err(_) => TcpListener::bind(("0.0.0.0", 0)).await?,
    };
    let port = listener.local_addr()?.port();
    let token = random_hex(16);
    let name: String = name.chars().filter(|c| !c.is_control()).take(60).collect();
    let stats = Arc::new(RoomStats::default());
    let room = Room {
        port,
        token: token.clone(),
        name: name.clone(),
        files: files.len(),
        bytes: files.iter().map(|f| f.size).sum(),
        stats: stats.clone(),
        shutdown: CancellationToken::new(),
    };
    let data = Arc::new(RoomData { name, token, files, stats });
    let sd = room.shutdown.clone();
    let limit = Arc::new(Semaphore::new(64));
    tokio::spawn(async move {
        loop {
            let accepted = tokio::select! {
                _ = sd.cancelled() => break,
                a = listener.accept() => a,
            };
            let Ok((tcp, addr)) = accepted else {
                tokio::time::sleep(Duration::from_millis(50)).await;
                continue;
            };
            if !crate::net::is_local(addr.ip()) {
                continue;
            }
            let Ok(permit) = limit.clone().try_acquire_owned() else { continue };
            let data = data.clone();
            let sd = sd.clone();
            tokio::spawn(async move {
                tokio::select! {
                    _ = sd.cancelled() => {}
                    _ = handle(&data, tcp, addr) => {}
                }
                drop(permit);
            });
        }
    });
    Ok(room)
}

struct Request {
    method: String,
    path: String,
    range: Option<String>,
    if_range: Option<String>,
}

async fn read_head(tcp: &mut TcpStream) -> Option<Request> {
    let mut buf = Vec::with_capacity(1024);
    let mut chunk = [0u8; 1024];
    loop {
        let n = tokio::time::timeout(Duration::from_secs(15), tcp.read(&mut chunk)).await.ok()?.ok()?;
        if n == 0 {
            return None;
        }
        buf.extend_from_slice(&chunk[..n]);
        if let Some(end) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            buf.truncate(end);
            break;
        }
        if buf.len() > 16 * 1024 {
            return None;
        }
    }
    let head = String::from_utf8_lossy(&buf);
    let mut lines = head.split("\r\n");
    let mut first = lines.next()?.split(' ');
    let method = first.next()?.to_string();
    let target = first.next()?.to_string();
    let mut range = None;
    let mut if_range = None;
    for l in lines {
        if let Some((k, v)) = l.split_once(':') {
            let k = k.trim().to_ascii_lowercase();
            if k == "range" {
                range = Some(v.trim().to_string());
            } else if k == "if-range" {
                if_range = Some(v.trim().to_string());
            }
        }
    }
    let path = target.split(['?', '#']).next().unwrap_or("").to_string();
    Some(Request { method, path, range, if_range })
}

const SECURITY: &str = "X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nCache-Control: no-store\r\nConnection: close\r\n";

async fn simple(tcp: &mut TcpStream, status: &str, ctype: &str, body: &[u8], head_only: bool, extra: &str) {
    let h = format!("HTTP/1.1 {status}\r\nContent-Type: {ctype}\r\nContent-Length: {}\r\n{SECURITY}{extra}\r\n", body.len());
    let _ = tcp.write_all(h.as_bytes()).await;
    if !head_only {
        let _ = tcp.write_all(body).await;
    }
    let _ = tcp.flush().await;
}

fn closed_page() -> &'static [u8] {
    b"<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'><title>Nearbox</title><body style='font:16px system-ui;padding:40px;text-align:center'><h2>This room isn't open</h2><p>Ask the person sharing to show you the code again.</p>"
}

/// `bytes=a-b`, `bytes=a-` or `bytes=-n` for a file of `size` bytes. None if it can't be served.
pub fn parse_range(v: &str, size: u64) -> Option<(u64, u64)> {
    let r = v.strip_prefix("bytes=")?.trim();
    if r.contains(',') {
        return None;
    }
    let (a, b) = r.split_once('-')?;
    let (start, end) = if a.is_empty() {
        let n: u64 = b.parse().ok()?;
        if n == 0 {
            return None;
        }
        (size.saturating_sub(n), size.checked_sub(1)?)
    } else {
        let start: u64 = a.parse().ok()?;
        let end: u64 = if b.is_empty() { size.checked_sub(1)? } else { b.parse::<u64>().ok()?.min(size.checked_sub(1)?) };
        (start, end)
    };
    (start <= end && end < size).then_some((start, end))
}

fn pct(s: &str) -> String {
    s.bytes()
        .map(|b| if b.is_ascii_alphanumeric() || b"-._~".contains(&b) { (b as char).to_string() } else { format!("%{b:02X}") })
        .collect()
}

fn http_date(ms: u64) -> String {
    // RFC 7231 IMF-fixdate, computed without a date library.
    let secs = ms / 1000;
    let days = (secs / 86400) as i64;
    let rem = secs % 86400;
    let (h, m, s) = (rem / 3600, (rem % 3600) / 60, rem % 60);
    let wd = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"][(days % 7) as usize];
    // Days to civil date (Howard Hinnant's algorithm).
    let z = days + 719468;
    let era = z.div_euclid(146097);
    let doe = z - era * 146097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let mo = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if mo <= 2 { y + 1 } else { y };
    let mon = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"][(mo - 1) as usize];
    format!("{wd}, {d:02} {mon} {y} {h:02}:{m:02}:{s:02} GMT")
}

async fn handle(room: &RoomData, mut tcp: TcpStream, addr: SocketAddr) {
    let _ = tcp.set_nodelay(true);
    let Some(req) = read_head(&mut tcp).await else { return };
    let head_only = req.method == "HEAD";
    if req.method != "GET" && !head_only {
        simple(&mut tcp, "405 Method Not Allowed", "text/plain", b"", false, "Allow: GET, HEAD\r\n").await;
        return;
    }
    let mut parts = req.path.trim_start_matches('/').splitn(4, '/');
    let ok = parts.next() == Some("r") && parts.next().is_some_and(|t| t.len() == room.token.len() && eq_hex(t, &room.token));
    if !ok {
        simple(&mut tcp, "404 Not Found", "text/html; charset=utf-8", closed_page(), head_only, "").await;
        return;
    }
    match (parts.next(), parts.next()) {
        (None, _) => {
            let loc = format!("Location: /r/{}/\r\n", room.token);
            simple(&mut tcp, "301 Moved Permanently", "text/plain", b"", head_only, &loc).await;
        }
        (Some(""), _) => {
            room.stats.visitors.lock().unwrap().insert(addr.ip());
            let csp = "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; img-src data:\r\n";
            simple(&mut tcp, "200 OK", "text/html; charset=utf-8", PAGE.as_bytes(), head_only, csp).await;
        }
        (Some("list"), None) => {
            room.stats.visitors.lock().unwrap().insert(addr.ip());
            let files: Vec<_> = room.files.iter().enumerate().map(|(i, f)| json!({ "i": i, "p": f.rel, "s": f.size })).collect();
            let body = json!({ "name": room.name, "files": files }).to_string();
            simple(&mut tcp, "200 OK", "application/json", body.as_bytes(), head_only, "").await;
        }
        (Some("f"), Some(rest)) => {
            let idx = rest.split('/').next().and_then(|i| i.parse::<usize>().ok());
            match idx.and_then(|i| room.files.get(i)) {
                Some(f) => serve_file(room, &mut tcp, f, &req, head_only).await,
                None => simple(&mut tcp, "404 Not Found", "text/plain", b"not found", head_only, "").await,
            }
        }
        _ => simple(&mut tcp, "404 Not Found", "text/plain", b"not found", head_only, "").await,
    }
}

async fn serve_file(room: &RoomData, tcp: &mut TcpStream, f: &RoomFile, req: &Request, head_only: bool) {
    let Ok(mut file) = tokio::fs::File::open(&f.path).await else {
        simple(tcp, "410 Gone", "text/plain", b"This file isn't available any more.", head_only, "").await;
        return;
    };
    let meta = file.metadata().await.ok();
    let size = meta.as_ref().map(|m| m.len()).unwrap_or(f.size);
    let mtime = meta
        .and_then(|m| m.modified().ok())
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as u64)
        .unwrap_or(f.mtime_ms);
    let etag = format!("\"{size:x}-{mtime:x}\"");
    let base = f.rel.rsplit('/').next().unwrap_or("file");
    let ascii: String = base.chars().map(|c| if c.is_ascii_graphic() && c != '"' && c != '\\' || c == ' ' { c } else { '_' }).collect();
    let disp = format!("Content-Disposition: attachment; filename=\"{ascii}\"; filename*=UTF-8''{}\r\n", pct(base));
    let validators = format!("ETag: {etag}\r\nLast-Modified: {}\r\nAccept-Ranges: bytes\r\n", http_date(mtime));
    // Resume only if the file is still the one the browser started (If-Range).
    let range_ok = req.if_range.as_deref().map_or(true, |v| v == etag || v == http_date(mtime));
    let range = if range_ok { req.range.as_deref().map(|r| parse_range(r, size)) } else { None };
    let (status, start, end) = match range {
        Some(Some((a, b))) => ("206 Partial Content", a, b),
        Some(None) => {
            let h = format!("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{size}\r\nContent-Length: 0\r\n{SECURITY}\r\n");
            let _ = tcp.write_all(h.as_bytes()).await;
            return;
        }
        None => ("200 OK", 0, size.saturating_sub(1)),
    };
    let len = if size == 0 { 0 } else { end - start + 1 };
    let cr = if status.starts_with("206") { format!("Content-Range: bytes {start}-{end}/{size}\r\n") } else { String::new() };
    let h = format!(
        "HTTP/1.1 {status}\r\nContent-Type: application/octet-stream\r\nContent-Length: {len}\r\n{cr}{disp}{validators}X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
    );
    if tcp.write_all(h.as_bytes()).await.is_err() || head_only || len == 0 {
        if len == 0 && !head_only {
            room.stats.downloads.fetch_add(1, Ordering::Relaxed);
        }
        return;
    }
    if start > 0 && file.seek(SeekFrom::Start(start)).await.is_err() {
        return;
    }
    room.stats.active.fetch_add(1, Ordering::Relaxed);
    let mut left = len;
    let mut buf = vec![0u8; 256 * 1024];
    while left > 0 {
        let want = (left as usize).min(buf.len());
        let n = match file.read(&mut buf[..want]).await {
            Ok(0) | Err(_) => break,
            Ok(n) => n,
        };
        match tokio::time::timeout(Duration::from_secs(60), tcp.write_all(&buf[..n])).await {
            Ok(Ok(())) => {}
            _ => break,
        }
        left -= n as u64;
        room.stats.bytes.fetch_add(n as u64, Ordering::Relaxed);
    }
    let _ = tcp.flush().await;
    room.stats.active.fetch_sub(1, Ordering::Relaxed);
    if left == 0 && end + 1 == size {
        room.stats.downloads.fetch_add(1, Ordering::Relaxed);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ranges() {
        assert_eq!(parse_range("bytes=0-9", 100), Some((0, 9)));
        assert_eq!(parse_range("bytes=90-", 100), Some((90, 99)));
        assert_eq!(parse_range("bytes=-10", 100), Some((90, 99)));
        assert_eq!(parse_range("bytes=50-500", 100), Some((50, 99)));
        assert_eq!(parse_range("bytes=100-", 100), None);
        assert_eq!(parse_range("bytes=5-1", 100), None);
        assert_eq!(parse_range("bytes=0-1,4-5", 100), None);
        assert_eq!(parse_range("items=0-1", 100), None);
    }

    #[test]
    fn dates() {
        assert_eq!(http_date(0), "Thu, 01 Jan 1970 00:00:00 GMT");
        assert_eq!(http_date(1_735_000_000_000), "Tue, 24 Dec 2024 00:26:40 GMT");
    }
}
