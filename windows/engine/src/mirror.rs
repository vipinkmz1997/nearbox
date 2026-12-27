//! Screen mirroring, phone to PC (view only, with sound).
//!
//! The phone connects like a sender, pairs as usual and offers `mirror` instead of files. After the
//! PC accepts, the phone sends media frames (`frame::T_MEDIA`): H.264 in Annex B form and PCM sound.
//! The PC hands every frame to the [`Hub`], a tiny web server on `127.0.0.1`. It serves the viewer
//! page itself (`/m/<id>/view?k=<key>`), so the page reads the stream (`/m/<id>?k=<key>`) from its own
//! origin: browsers hold back or block requests from an app's own pages to local addresses. The
//! page's buttons post commands back (`/m/<id>/cmd?k=<key>&a=stop|fullscreen|exit-fullscreen|close`).
//! Nothing is stored.

use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt};
use tokio::sync::broadcast;

use crate::error::{proto, Error, Result};
use crate::frame::{read_frame, read_msg, write_media, write_msg, Frame, MAX_MEDIA, MEDIA_HDR};
use crate::identity::Identity;
use crate::messages::{MirrorOffer, Msg};
use crate::{Control, EventTx, LocalInfo, PeerInfo};

/// Stream info (JSON), always the first packet a viewer reads.
pub const KIND_INFO: u8 = 0;
/// H.264 parameter sets (SPS and PPS with start codes).
pub const KIND_CONFIG: u8 = 1;
/// One H.264 access unit with start codes. `FLAG_KEY` marks a key frame.
pub const KIND_VIDEO: u8 = 2;
/// PCM sound, signed 16-bit little endian, interleaved.
pub const KIND_AUDIO: u8 = 3;
/// The stream ended (JSON with a reason). Viewer only.
pub const KIND_END: u8 = 4;
pub const FLAG_KEY: u8 = 1;

/// A mirroring connection that sends nothing for this long is treated as gone.
pub const IDLE_SECS: u64 = 15;
/// The phone sends a ping when it has sent nothing else for this long.
pub const PING_SECS: u64 = 2;

impl MirrorOffer {
    /// Sizes and sound settings a receiver accepts.
    pub fn is_valid(&self) -> bool {
        (16..=8192).contains(&self.w) && (16..=8192).contains(&self.h) && (8000..=96_000).contains(&self.rate) && (1..=2).contains(&self.ch)
    }
}

fn encode(kind: u8, flags: u8, pts: u64, data: &[u8]) -> Arc<Vec<u8>> {
    let mut v = Vec::with_capacity(4 + MEDIA_HDR + data.len());
    v.extend_from_slice(&((MEDIA_HDR + data.len()) as u32).to_be_bytes());
    v.push(kind);
    v.push(flags);
    v.extend_from_slice(&pts.to_be_bytes());
    v.extend_from_slice(data);
    Arc::new(v)
}

struct Stream {
    tx: broadcast::Sender<Arc<Vec<u8>>>,
    info: Arc<Vec<u8>>,
    config: Mutex<Option<Arc<Vec<u8>>>>,
    /// "stop" from the viewer page's button, for the connection.
    cmd: tokio::sync::mpsc::UnboundedSender<String>,
    /// Window commands from the viewer page (full screen, close). They go straight to the app, so the
    /// window still answers after the stream ended.
    on_window: Box<dyn Fn(&str) + Send + Sync>,
    /// When the stream ended. The entry stays a while so its window can still be closed.
    ended: Mutex<Option<Instant>>,
}

/// Ended streams are forgotten after this long.
const KEEP_ENDED: Duration = Duration::from_secs(600);

/// The viewer page, served by the hub (see the module notes).
const VIEW_HTML: &str = include_str!("../../ui/mirror.html");
const VIEW_JS: &str = include_str!("../../ui/mirror.js");
const VIEW_CSS: &str = include_str!("../../ui/mirror.css");
/// Tried first, so the viewer page keeps the same origin (and its sound setting) between runs.
pub const HUB_PORT: u16 = 53873;

/// Hands mirrored screens to viewer windows on this PC.
pub struct Hub {
    port: u16,
    key: String,
    streams: Mutex<HashMap<String, Arc<Stream>>>,
}

/// The hub of this process. Its web server starts on first use, on its own threads.
pub fn hub() -> &'static Hub {
    static HUB: OnceLock<&'static Hub> = OnceLock::new();
    HUB.get_or_init(|| {
        let listener = TcpListener::bind(("127.0.0.1", HUB_PORT)).or_else(|_| TcpListener::bind(("127.0.0.1", 0))).ok();
        let port = listener.as_ref().and_then(|l| l.local_addr().ok()).map(|a| a.port()).unwrap_or(0);
        let hub: &'static Hub = Box::leak(Box::new(Hub { port, key: crate::crypto::random_hex(16), streams: Mutex::new(HashMap::new()) }));
        if let Some(l) = listener {
            std::thread::Builder::new()
                .name("nearbox-mirror-hub".into())
                .spawn(move || {
                    for c in l.incoming().flatten() {
                        let _ = std::thread::Builder::new().name("nearbox-mirror-view".into()).spawn(move || serve(hub, c));
                    }
                })
                .ok();
        } else {
            log::warn!("mirroring viewer server unavailable");
        }
        hub
    })
}

impl Hub {
    /// Address of the raw stream.
    pub fn url(&self, transfer_id: &str) -> String {
        format!("http://127.0.0.1:{}/m/{}?k={}", self.port, transfer_id, self.key)
    }

    /// Address of the viewer page for a stream.
    pub fn view_url(&self, transfer_id: &str) -> String {
        format!("http://127.0.0.1:{}/m/{}/view?k={}", self.port, transfer_id, self.key)
    }

    /// Starts a stream. It ends (and viewers are told) when the returned publisher is dropped.
    /// `on_window` gets the viewer page's window commands (fullscreen, exit-fullscreen, close).
    pub fn open(&'static self, transfer_id: &str, info: &serde_json::Value, on_window: impl Fn(&str) + Send + Sync + 'static) -> Publisher {
        let (tx, _) = broadcast::channel(512);
        let (cmd, cmd_rx) = tokio::sync::mpsc::unbounded_channel();
        let stream = Arc::new(Stream {
            tx,
            info: encode(KIND_INFO, 0, 0, &serde_json::to_vec(info).unwrap_or_default()),
            config: Mutex::new(None),
            cmd,
            on_window: Box::new(on_window),
            ended: Mutex::new(None),
        });
        let mut m = self.streams.lock().unwrap();
        m.retain(|_, s| s.ended.lock().unwrap().is_none_or(|t| t.elapsed() < KEEP_ENDED));
        m.insert(transfer_id.to_string(), stream.clone());
        drop(m);
        Publisher { stream, end: Mutex::new("ended".into()), commands: Mutex::new(Some(cmd_rx)) }
    }

    /// Streams still running.
    pub fn active(&self) -> usize {
        self.streams.lock().unwrap().values().filter(|s| s.ended.lock().unwrap().is_none()).count()
    }
}

/// Feeds one stream.
pub struct Publisher {
    stream: Arc<Stream>,
    end: Mutex<String>,
    commands: Mutex<Option<tokio::sync::mpsc::UnboundedReceiver<String>>>,
}

impl Publisher {
    /// Commands from the viewer page (taken once).
    pub fn commands(&self) -> tokio::sync::mpsc::UnboundedReceiver<String> {
        self.commands.lock().unwrap().take().unwrap_or_else(|| tokio::sync::mpsc::unbounded_channel().1)
    }
    pub fn push(&self, kind: u8, flags: u8, pts: u64, data: &[u8]) {
        let p = encode(kind, flags, pts, data);
        if kind == KIND_CONFIG {
            *self.stream.config.lock().unwrap() = Some(p.clone());
        }
        let _ = self.stream.tx.send(p);
    }
    /// Why the stream ended, told to viewers when it closes.
    pub fn set_end(&self, reason: &str) {
        *self.end.lock().unwrap() = reason.to_string();
    }
}

impl Drop for Publisher {
    fn drop(&mut self) {
        let reason = self.end.lock().unwrap().clone();
        let _ = self.stream.tx.send(encode(KIND_END, 0, 0, &serde_json::to_vec(&serde_json::json!({ "reason": reason })).unwrap_or_default()));
        // Kept for a while (see `KEEP_ENDED`), so the ended window's buttons still work.
        *self.stream.ended.lock().unwrap() = Some(Instant::now());
    }
}

const CORS: &str = "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Private-Network: true\r\nAccess-Control-Allow-Methods: GET, POST\r\n";

fn file(c: &mut TcpStream, ctype: &str, body: &str) {
    let csp = "Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self'; img-src 'self' data:\r\n";
    let _ = write!(c, "HTTP/1.1 200 OK\r\nContent-Type: {ctype}\r\nCache-Control: no-store\r\n{csp}Content-Length: {}\r\nConnection: close\r\n\r\n{body}", body.len());
}

/// One viewer connection: answers with the stream until it ends or the viewer goes away.
fn serve(hub: &'static Hub, mut c: TcpStream) {
    let _ = c.set_nodelay(true);
    let _ = c.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = c.set_write_timeout(Some(Duration::from_secs(10)));
    let mut head = Vec::new();
    let mut buf = [0u8; 2048];
    while !head.windows(4).any(|w| w == b"\r\n\r\n") {
        match c.read(&mut buf) {
            Ok(0) | Err(_) => return,
            Ok(n) => head.extend_from_slice(&buf[..n]),
        }
        if head.len() > 16 << 10 {
            return;
        }
    }
    let head = String::from_utf8_lossy(&head);
    let mut first = head.lines().next().unwrap_or("").split(' ');
    let (method, target) = (first.next().unwrap_or(""), first.next().unwrap_or(""));
    if method == "OPTIONS" {
        let _ = write!(c, "HTTP/1.1 204 No Content\r\n{CORS}Access-Control-Allow-Headers: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
        return;
    }
    let not_found = |c: &mut TcpStream| {
        let _ = write!(c, "HTTP/1.1 404 Not Found\r\n{CORS}Content-Length: 0\r\nConnection: close\r\n\r\n");
    };
    let (path, query) = target.split_once('?').unwrap_or((target, ""));
    let q = |name: &str| query.split('&').find_map(|kv| kv.strip_prefix(name).and_then(|v| v.strip_prefix('='))).unwrap_or("");
    match (method, path) {
        ("GET", "/mirror.js") => return file(&mut c, "text/javascript; charset=utf-8", VIEW_JS),
        ("GET", "/mirror.css") => return file(&mut c, "text/css; charset=utf-8", VIEW_CSS),
        _ => {}
    }
    let Some(rest) = path.strip_prefix("/m/") else { return not_found(&mut c) };
    let (id, sub) = rest.split_once('/').unwrap_or((rest, ""));
    if !crate::crypto::eq_hex(q("k"), &hub.key) {
        return not_found(&mut c);
    }
    let Some(stream) = hub.streams.lock().unwrap().get(id).cloned() else { return not_found(&mut c) };
    let ended = stream.ended.lock().unwrap().is_some();
    match (method, sub) {
        ("GET", "") if !ended => {}
        ("GET", "view") => return file(&mut c, "text/html; charset=utf-8", VIEW_HTML),
        ("POST", "cmd") => {
            let a = q("a");
            match a {
                "stop" => {
                    let _ = stream.cmd.send(a.to_string());
                }
                "fullscreen" | "exit-fullscreen" | "close" => (stream.on_window)(a),
                _ => {}
            }
            let _ = write!(c, "HTTP/1.1 204 No Content\r\n{CORS}Content-Length: 0\r\nConnection: close\r\n\r\n");
            return;
        }
        _ => return not_found(&mut c),
    }
    // Subscribe before reading the parameter sets, so nothing between them is missed.
    let mut rx = stream.tx.subscribe();
    let info = stream.info.clone();
    let config = stream.config.lock().unwrap().clone();
    drop(stream);
    let hdr = format!("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nCache-Control: no-store\r\n{CORS}Connection: close\r\n\r\n");
    if c.write_all(hdr.as_bytes()).is_err() || c.write_all(&info).is_err() {
        return;
    }
    if let Some(cfg) = config {
        if c.write_all(&cfg).is_err() {
            return;
        }
    }
    let mut wait_key = true;
    loop {
        match rx.blocking_recv() {
            Ok(p) => {
                let (kind, flags) = (p[4], p[5]);
                if kind == KIND_VIDEO {
                    // Some phones don't mark key frames: look for a key picture in the data too.
                    if wait_key && flags & FLAG_KEY == 0 && !has_nal(&p[14..], 5) {
                        continue;
                    }
                    wait_key = false;
                }
                if c.write_all(&p).is_err() {
                    return;
                }
                if kind == KIND_END {
                    return;
                }
            }
            // The viewer fell behind: skip to the next key frame.
            Err(broadcast::error::RecvError::Lagged(_)) => wait_key = true,
            Err(broadcast::error::RecvError::Closed) => return,
        }
    }
}

/// Receives a stream after the offer was accepted, until it ends. Returns why it ended.
pub(crate) async fn receive<R: AsyncRead + Unpin, W: AsyncWrite + Unpin>(
    rd: &mut R,
    wr: &mut W,
    control: &Control,
    publisher: &Publisher,
) -> Result<String> {
    let mut buf = vec![0u8; MAX_MEDIA];
    let mut cmds = publisher.commands();
    loop {
        // The read must never be dropped half way (that loses bytes and breaks the stream), so a
        // command that arrives meanwhile is handled while the same read goes on.
        let next = {
            let read = tokio::time::timeout(Duration::from_secs(IDLE_SECS), read_frame(rd, &mut buf));
            tokio::pin!(read);
            loop {
                tokio::select! {
                    biased;
                    _ = control.token.cancelled() => break None,
                    Some(a) = cmds.recv() => {
                        if a == "stop" {
                            control.cancel(false);
                        }
                    }
                    f = &mut read => break Some(f),
                }
            }
        };
        let frame = match next {
            None => {
                let _ = write_msg(wr, &Msg::Cancel { reason: "user".into() }).await;
                let deadline = tokio::time::Instant::now() + Duration::from_secs(1);
                while let Ok(Ok(_)) = tokio::time::timeout_at(deadline, read_frame(rd, &mut buf)).await {}
                return Ok("stopped".into());
            }
            Some(Err(_)) => return Err(Error::Timeout("the phone's screen")),
            Some(Ok(r)) => r?,
        };
        match frame {
            Frame::Media(n) => {
                let kind = buf[0];
                let flags = buf[1];
                let pts = u64::from_be_bytes(buf[2..10].try_into().unwrap());
                if !matches!(kind, KIND_CONFIG | KIND_VIDEO | KIND_AUDIO) {
                    return proto("unknown media kind");
                }
                publisher.push(kind, flags, pts, &buf[MEDIA_HDR..n]);
            }
            Frame::Msg(Msg::Ping) => {}
            Frame::Msg(Msg::Fin) => return Ok("finished".into()),
            Frame::Msg(Msg::Cancel { .. }) => return Ok("stopped on the phone".into()),
            Frame::Msg(m) => return proto(format!("unexpected {} while mirroring", m.name())),
            Frame::Data(_) => return proto("file data while mirroring"),
        }
    }
}

/// Sending side (the phone does this in Kotlin; this one is for tests and `nearbox-cli`).
pub struct MirrorSender {
    wr: crate::sender::ClientWr,
    stopped: tokio_util::sync::CancellationToken,
    pub peer: PeerInfo,
    pub sas: String,
}

impl MirrorSender {
    /// Connects, pairs and offers the screen; returns once the PC accepted.
    pub async fn connect(
        identity: &Identity,
        local: &LocalInfo,
        addr: SocketAddr,
        expected_id: Option<&str>,
        transfer_id: &str,
        offer: MirrorOffer,
        tx: Option<&EventTx>,
        control: &Control,
    ) -> Result<MirrorSender> {
        let (mut rd, mut wr, peer, sas) = crate::sender::connect_and_pair(identity, local, addr, expected_id, None, control).await?;
        if let Some(tx) = tx {
            let _ = tx.send(crate::Event::Connected { transfer_id: transfer_id.to_string(), peer: peer.clone(), sas: sas.clone() });
        }
        write_msg(
            &mut wr,
            &Msg::Offer { id: transfer_id.into(), files: vec![], dirs: vec![], text: None, sync: None, chat: false, mirror: Some(offer) },
        )
        .await?;
        let answer = tokio::select! {
            _ = control.token.cancelled() => {
                let _ = write_msg(&mut wr, &Msg::Cancel { reason: "user".into() }).await;
                return Err(Error::Cancelled { pause: false });
            }
            m = read_msg(&mut rd, 135, "approval on the other device") => m?,
        };
        match answer {
            Msg::Accept { .. } => {}
            Msg::Decline { reason } => return Err(Error::Declined(reason)),
            Msg::Cancel { reason } => return Err(Error::PeerCancelled(reason)),
            m => return proto(format!("expected accept, got {}", m.name())),
        }
        let stopped = tokio_util::sync::CancellationToken::new();
        let s2 = stopped.clone();
        tokio::spawn(async move {
            let mut none = [0u8; 0];
            // Anything from the PC (a cancel) or the connection closing ends the stream.
            let _ = read_frame(&mut rd, &mut none).await;
            s2.cancel();
        });
        Ok(MirrorSender { wr, stopped, peer, sas })
    }

    pub fn is_stopped(&self) -> bool {
        self.stopped.is_cancelled()
    }

    pub async fn send(&mut self, kind: u8, flags: u8, pts_us: u64, data: &[u8]) -> Result<()> {
        if self.stopped.is_cancelled() {
            return Err(Error::PeerCancelled("user".into()));
        }
        write_media(&mut self.wr, kind, flags, pts_us, data).await
    }

    pub async fn ping(&mut self) -> Result<()> {
        write_msg(&mut self.wr, &Msg::Ping).await
    }

    pub async fn finish(mut self) {
        let _ = write_msg(&mut self.wr, &Msg::Fin).await;
        let _ = tokio::time::timeout(Duration::from_secs(2), self.stopped.cancelled()).await;
        let _ = self.wr.shutdown().await;
    }
}

/// Whether H.264 Annex B data holds a NAL unit of `t` (5 = key picture, 7 = SPS).
pub fn has_nal(d: &[u8], t: u8) -> bool {
    d.windows(4).any(|w| w[0] == 0 && w[1] == 0 && w[2] == 1 && w[3] & 0x1f == t)
}

/// Splits an H.264 Annex B byte stream into access units: (parameter sets?, key frame?, bytes).
/// Used by tests and `nearbox-cli mirror-send` to stream a file like a phone would.
pub fn split_annexb(data: &[u8]) -> Vec<(bool, bool, Vec<u8>)> {
    let mut starts = Vec::new();
    let mut i = 0;
    while i + 3 <= data.len() {
        if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            let s = if i > 0 && data[i - 1] == 0 { i - 1 } else { i };
            starts.push((s, i + 3));
            i += 3;
        } else {
            i += 1;
        }
    }
    let mut out: Vec<(bool, bool, Vec<u8>)> = Vec::new();
    let mut cur: Vec<u8> = Vec::new();
    let (mut cur_vcl, mut cur_key, mut cfg) = (false, false, Vec::new());
    for (k, &(s, h)) in starts.iter().enumerate() {
        let e = starts.get(k + 1).map(|x| x.0).unwrap_or(data.len());
        let nal = &data[s..e];
        let t = data.get(h).map(|b| b & 0x1f).unwrap_or(0);
        match t {
            7 | 8 => cfg.extend_from_slice(nal),
            1 | 5 => {
                // first_mb_in_slice == 0 (top bit of the next byte set) starts a new picture.
                let first = data.get(h + 1).is_some_and(|b| b & 0x80 != 0);
                if first && cur_vcl {
                    out.push((false, cur_key, std::mem::take(&mut cur)));
                    cur_key = false;
                }
                if !cfg.is_empty() {
                    out.push((true, false, cfg.clone()));
                    cur.extend_from_slice(&cfg);
                    cfg.clear();
                }
                cur_vcl = true;
                cur_key |= t == 5;
                cur.extend_from_slice(nal);
            }
            9 => {}
            _ => cur.extend_from_slice(nal),
        }
    }
    if cur_vcl {
        out.push((false, cur_key, cur));
    }
    out
}
