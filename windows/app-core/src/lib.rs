//! Nearbox desktop app logic. The Tauri shell (`src-tauri`) only forwards UI
//! commands here and implements [`Ui`] to push events to the window, so all of
//! this is testable without a window.

use std::collections::{HashMap, HashSet};
use std::net::{SocketAddr, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

use nearbox_engine::discovery::{self, Discovery, Peer, RoomAd};
use nearbox_engine::identity::{short_id, Identity};
use nearbox_engine::{
    items, receiver, room, sender, Controls, Decision, DevType, Direction, Event, LocalInfo, Outcome, PeerInfo, TransferReport,
    DEFAULT_TCP_PORT, DEFAULT_UDP_PORT,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::sync::{mpsc, oneshot};

/// Implemented by the window layer.
pub trait Ui: Send + Sync + 'static {
    fn emit(&self, event: &str, payload: Value);
    /// Bring the window forward (incoming offer).
    fn attention(&self) {}
    /// Put received text on the clipboard. Returns true if it worked.
    fn set_clipboard(&self, _text: &str) -> bool {
        false
    }
    /// A chat message arrived (flash the taskbar button if the window isn't in front).
    fn notify_chat(&self, _from: &str, _text: &str) {}
    /// A phone started mirroring its screen: open a viewer window that reads `url`.
    fn open_mirror(&self, _id: &str, _name: &str, _url: &str, _w: u32, _h: u32) {}
    /// The viewer page asked for full screen (`fullscreen`, `exit-fullscreen`) or to `close` its window.
    fn mirror_window(&self, _id: &str, _action: &str) {}
}

/// Longest text kept in the history list.
const HISTORY_TEXT: usize = 4000;
/// Most files offered in one sync round; the rest follow in the next round.
const SYNC_BATCH: usize = 1000;
/// How often the sync folder is checked while the target device is nearby.
pub const SYNC_EVERY_SECS: u64 = 20;
/// A send whose connection drops keeps trying to reconnect for this long after it last moved data.
pub const RECONNECT_WINDOW_MS: u64 = 10 * 60_000;
/// Give up early if this many reconnects in a row reach the other device but move nothing.
const RECONNECT_MAX_STUCK: u32 = 4;
/// Messages kept per conversation.
const CHAT_KEEP: usize = 300;
/// Approvals are remembered this long, so a resumed transfer isn't asked about again
/// (the same as how long partial data is kept).
const APPROVED_KEEP_MS: u64 = 7 * 24 * 3600 * 1000;

fn approval_key(peer_id: &str, transfer_id: &str) -> String {
    format!("{peer_id}:{transfer_id}")
}

/// Wait before the next reconnect attempt.
fn reconnect_backoff_ms(attempts: u32) -> u64 {
    match attempts {
        0 => 2_000,
        1 => 4_000,
        2 => 8_000,
        _ => 15_000,
    }
}

/// A send that lost its connection and is reconnecting by itself.
struct Reconnect {
    paths: Vec<PathBuf>,
    peer_id: String,
    addr: String,
    deadline_ms: u64,
    next_ms: u64,
    attempts: u32,
    stuck: u32,
    running: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "lowercase")]
pub enum ReceiveMode {
    Everyone,
    Trusted,
    Off,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TrustedDevice {
    pub id: String,
    pub name: String,
    pub dev: DevType,
    /// Accept files, text and sync from this device without asking.
    #[serde(default)]
    pub auto_accept: bool,
}

/// One folder on this PC kept copied to one trusted device.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncConfig {
    pub folder: PathBuf,
    pub device_id: String,
    pub device_name: String,
    #[serde(default)]
    pub paused: bool,
}

#[derive(Debug, Clone, Serialize, Default)]
pub struct SyncStatus {
    /// Transfer id of the sync round that is running now.
    pub running: Option<String>,
    pub last_ms: u64,
    /// Files copied in the last round.
    pub last_files: usize,
    /// Files already copied in total.
    pub synced: usize,
    pub error: Option<String>,
    /// Don't try again before this time (after a decline or failure).
    #[serde(skip)]
    retry_after_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Settings {
    pub name: String,
    pub receive_dir: PathBuf,
    pub receive_mode: ReceiveMode,
    /// "system", "light" or "dark".
    pub theme: String,
    pub trusted: Vec<TrustedDevice>,
    #[serde(default)]
    pub sync: Option<SyncConfig>,
    /// Gesture sharing: trusted devices may hand files over with a grab and swipe.
    #[serde(default = "yes")]
    pub gesture: bool,
    /// Gesture sharing: catch a held file by showing an open palm to the webcam.
    #[serde(default)]
    pub gesture_webcam: bool,
}

fn yes() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HistoryItem {
    pub id: String,
    pub direction: Direction,
    pub peer_id: String,
    pub peer_name: String,
    pub peer_dev: DevType,
    pub files: usize,
    pub bytes: u64,
    pub outcome: String,
    pub detail: Option<String>,
    pub time_ms: u64,
    /// A few saved names (receive) or sent names (send) to show in the list.
    pub names: Vec<String>,
    /// Receive: folder the files went to. Send: none.
    pub folder: Option<PathBuf>,
    /// Send: what was selected, so the transfer can be resumed.
    #[serde(default)]
    pub paths: Vec<PathBuf>,
    /// Send: address used.
    #[serde(default)]
    pub addr: Option<String>,
    pub resumable: bool,
    /// Text that was sent or received (shortened).
    #[serde(default)]
    pub text: Option<String>,
    /// Folder sync round: the folder's name.
    #[serde(default)]
    pub sync: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct TransferView {
    pub id: String,
    pub direction: Direction,
    pub peer_id: String,
    pub peer_name: String,
    pub peer_dev: DevType,
    /// connecting | waiting | transferring | reconnecting
    pub status: String,
    pub sas: Option<String>,
    pub bytes_done: u64,
    pub bytes_total: u64,
    pub files_done: usize,
    pub files_total: usize,
    pub current_file: String,
    pub speed_bps: f64,
    /// files | text | sync
    pub kind: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct OfferView {
    pub id: String,
    pub peer_id: String,
    pub peer_name: String,
    pub peer_dev: DevType,
    pub peer_short_id: String,
    pub sas: String,
    pub trusted: bool,
    pub qr_verified: bool,
    pub files: usize,
    pub bytes: u64,
    pub have_bytes: u64,
    pub sample: Vec<String>,
    pub folders: Vec<String>,
    /// Text sent with the offer (first 2000 characters).
    pub text: Option<String>,
    pub text_len: usize,
    pub sync: Option<String>,
    /// A chat message from a device that hasn't been allowed to message yet.
    pub chat: bool,
    /// The device wants to show its screen on this PC.
    pub mirror: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct DeviceView {
    pub id: String,
    pub name: String,
    pub dev: DevType,
    pub ip: String,
    pub port: u16,
    pub trusted: bool,
    pub manual: bool,
    pub receiving: bool,
    /// A room this device is broadcasting: its name, page and file count.
    pub room: Option<Value>,
    /// Unread chat messages from this device.
    pub unread: usize,
}

/// One chat message.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatMsg {
    pub id: String,
    /// Sent from this PC.
    pub out: bool,
    pub text: String,
    pub time_ms: u64,
    /// sending | waiting | sent | declined | failed (received messages: received)
    pub status: String,
    /// Pairing code to compare while the other device decides (first message only).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub code: Option<String>,
}

/// Messages with one device.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Conversation {
    pub peer_id: String,
    pub name: String,
    pub dev: DevType,
    /// Messages from this device arrive without asking (the user accepted one, or wrote first).
    pub allowed: bool,
    pub unread: usize,
    pub msgs: Vec<ChatMsg>,
}

struct Inner {
    settings: Settings,
    peers: Vec<Peer>,
    manual: HashMap<String, Peer>,
    offers: HashMap<String, (OfferView, oneshot::Sender<Decision>)>,
    transfers: HashMap<String, TransferView>,
    history: Vec<HistoryItem>,
    /// "sender id:transfer id" -> when the user approved it, so a resumed transfer (after a pause,
    /// a dropped connection or a restart) needs no new approval. Saved in approved.json.
    approved: HashMap<String, u64>,
    /// Sends reconnecting after their connection dropped.
    reconnect: HashMap<String, Reconnect>,
    /// Reports for these sends are final (the user stopped them, or reconnecting gave up).
    no_retry: HashSet<String>,
    /// Sends: transfer id -> (paths, addr) for history/resume.
    send_meta: HashMap<String, (Vec<PathBuf>, String)>,
    /// Files handed over from Explorer ("Send with Nearbox"), waiting for a device.
    share: Vec<PathBuf>,
    sync_status: SyncStatus,
    /// Files already copied by folder sync: "rel\0size\0mtime".
    sync_sent: HashSet<String>,
    /// Running sync round: offered path -> key.
    sync_batch: HashMap<String, String>,
    /// Sends of text: transfer id -> text (for the history line).
    sent_text: HashMap<String, String>,
    /// Receives: transfer id -> files | text | sync | chat (for the progress row).
    recv_kind: HashMap<String, String>,
    /// Conversations by device id (chats.json).
    chats: HashMap<String, Conversation>,
    /// Chat sends: transfer id -> (device id, message id).
    chat_sends: HashMap<String, (String, String)>,
    /// Phones mirroring their screen here, by transfer id.
    mirrors: HashMap<String, Value>,
    /// Gesture sharing: files a trusted device is holding for us (copied early, still hidden).
    held: HashMap<String, Value>,
    /// Gesture offers this PC turned away (not trusted, or gestures off): no history line.
    gesture_declined: HashSet<String>,
}

pub struct App {
    pub identity: Arc<Identity>,
    local: Arc<RwLock<LocalInfo>>,
    port: Arc<AtomicU16>,
    controls: Controls,
    inner: Mutex<Inner>,
    data_dir: PathBuf,
    ui: Arc<dyn Ui>,
    tx: mpsc::UnboundedSender<Event>,
    receiver: Mutex<Option<receiver::Receiver>>,
    discovery: Mutex<Option<Discovery>>,
    room: Mutex<Option<room::Room>>,
    tcp_port: u16,
    udp_port: u16,
}

pub fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

fn read_json<T: for<'de> Deserialize<'de>>(p: &Path) -> Option<T> {
    std::fs::read(p).ok().and_then(|b| serde_json::from_slice(&b).ok())
}

fn write_json<T: Serialize>(p: &Path, v: &T) {
    if let Ok(b) = serde_json::to_vec_pretty(v) {
        let tmp = p.with_extension("tmp");
        if std::fs::write(&tmp, b).is_ok() {
            let _ = std::fs::rename(&tmp, p);
        }
    }
}

fn outcome_str(o: &Outcome) -> (String, Option<String>) {
    match o {
        Outcome::Completed => ("completed".into(), None),
        Outcome::Partial => ("partial".into(), None),
        Outcome::Declined(r) => ("declined".into(), Some(r.clone())),
        Outcome::Cancelled => ("cancelled".into(), None),
        Outcome::Paused => ("paused".into(), None),
        Outcome::Failed(e) => ("failed".into(), Some(e.clone())),
    }
}

pub struct Options {
    pub data_dir: PathBuf,
    pub default_receive_dir: PathBuf,
    pub default_name: String,
    pub tcp_port: u16,
    pub udp_port: u16,
}

impl Options {
    pub fn new(data_dir: PathBuf, default_receive_dir: PathBuf, default_name: String) -> Self {
        Options { data_dir, default_receive_dir, default_name, tcp_port: DEFAULT_TCP_PORT, udp_port: DEFAULT_UDP_PORT }
    }
}

impl App {
    /// Must be called inside a Tokio runtime.
    pub async fn start(opts: Options, ui: Arc<dyn Ui>) -> Result<Arc<App>, String> {
        std::fs::create_dir_all(&opts.data_dir).map_err(|e| e.to_string())?;
        let identity = Arc::new(Identity::load_or_create(&opts.data_dir).map_err(|e| e.to_string())?);
        let settings: Settings = read_json(&opts.data_dir.join("settings.json")).unwrap_or(Settings {
            name: opts.default_name.clone(),
            receive_dir: opts.default_receive_dir.clone(),
            receive_mode: ReceiveMode::Everyone,
            theme: "system".into(),
            trusted: vec![],
            sync: None,
            gesture: true,
            gesture_webcam: false,
        });
        let sync_sent: HashSet<String> = read_json(&opts.data_dir.join("sync-state.json")).unwrap_or_default();
        let history: Vec<HistoryItem> = read_json(&opts.data_dir.join("history.json")).unwrap_or_default();
        let mut approved: HashMap<String, u64> = read_json(&opts.data_dir.join("approved.json")).unwrap_or_default();
        let cutoff = now_ms().saturating_sub(APPROVED_KEEP_MS);
        approved.retain(|_, t| *t >= cutoff);
        let local = Arc::new(RwLock::new(LocalInfo {
            name: settings.name.clone(),
            dev: DevType::Pc,
            receive_dir: settings.receive_dir.clone(),
            qr_token: nearbox_engine::crypto::random_hex(16),
            gesture: settings.gesture,
            ..Default::default()
        }));
        let chats: HashMap<String, Conversation> = read_json(&opts.data_dir.join("chats.json")).unwrap_or_default();
        let (tx, rx) = mpsc::unbounded_channel();
        let app = Arc::new(App {
            identity,
            local,
            port: Arc::new(AtomicU16::new(0)),
            controls: Controls::default(),
            inner: Mutex::new(Inner {
                settings,
                peers: vec![],
                manual: HashMap::new(),
                offers: HashMap::new(),
                transfers: HashMap::new(),
                history,
                approved,
                reconnect: HashMap::new(),
                no_retry: HashSet::new(),
                send_meta: HashMap::new(),
                share: vec![],
                sync_status: SyncStatus { synced: sync_sent.len(), ..Default::default() },
                sync_sent,
                sync_batch: HashMap::new(),
                sent_text: HashMap::new(),
                recv_kind: HashMap::new(),
                chats,
                chat_sends: HashMap::new(),
                mirrors: HashMap::new(),
                held: HashMap::new(),
                gesture_declined: HashSet::new(),
            }),
            data_dir: opts.data_dir,
            ui,
            tx,
            receiver: Mutex::new(None),
            discovery: Mutex::new(None),
            room: Mutex::new(None),
            tcp_port: opts.tcp_port,
            udp_port: opts.udp_port,
        });
        tokio::spawn(pump(app.clone(), rx));
        tokio::spawn(sync_loop(Arc::downgrade(&app)));
        tokio::spawn(reconnect_loop(Arc::downgrade(&app)));
        app.apply_receive_mode().await;
        match discovery::start(app.identity.device_id.clone(), app.local.clone(), app.port.clone(), app.udp_port, app.tx.clone()) {
            Ok(d) => *app.discovery.lock().unwrap() = Some(d),
            Err(e) => log::warn!("discovery unavailable: {e}"),
        }
        Ok(app)
    }

    async fn apply_receive_mode(&self) {
        let mode = self.inner.lock().unwrap().settings.receive_mode.clone();
        let running = self.receiver.lock().unwrap().is_some();
        if mode == ReceiveMode::Off {
            if let Some(r) = self.receiver.lock().unwrap().take() {
                r.stop();
            }
            self.port.store(0, Ordering::Relaxed);
        } else if !running {
            match receiver::start(self.identity.clone(), self.local.clone(), self.tx.clone(), self.controls.clone(), self.tcp_port).await {
                Ok(r) => {
                    self.port.store(r.port, Ordering::Relaxed);
                    *self.receiver.lock().unwrap() = Some(r);
                }
                Err(e) => log::warn!("cannot receive: {e}"),
            }
        }
    }

    pub fn receive_port(&self) -> u16 {
        self.port.load(Ordering::Relaxed)
    }

    fn save_settings(&self, s: &Settings) {
        write_json(&self.data_dir.join("settings.json"), s);
    }

    fn save_history(&self, h: &[HistoryItem]) {
        write_json(&self.data_dir.join("history.json"), &h);
    }

    fn devices(&self, inner: &Inner) -> Vec<DeviceView> {
        let trusted: HashSet<&str> = inner.settings.trusted.iter().map(|t| t.id.as_str()).collect();
        let mut out: Vec<DeviceView> = inner
            .peers
            .iter()
            .map(|p| (p, false))
            .chain(inner.manual.values().filter(|m| !inner.peers.iter().any(|p| p.id == m.id)).map(|p| (p, true)))
            .map(|(p, manual)| DeviceView {
                id: p.id.clone(),
                name: p.name.clone(),
                dev: p.dev,
                ip: p.ip.clone(),
                port: p.port,
                trusted: trusted.contains(p.id.as_str()),
                manual,
                receiving: p.port != 0,
                room: p.room.as_ref().map(|r| json!({ "name": r.n, "url": r.url(&p.ip), "files": r.c })),
                unread: inner.chats.get(&p.id).map(|c| c.unread).unwrap_or(0),
            })
            .collect();
        out.sort_by(|a, b| b.trusted.cmp(&a.trusted).then(a.name.to_lowercase().cmp(&b.name.to_lowercase())));
        out
    }

    /// Everything the window needs to draw itself.
    pub fn snapshot(&self) -> Value {
        let inner = self.inner.lock().unwrap();
        json!({
            "me": {
                "id": self.identity.device_id,
                "short_id": short_id(&self.identity.device_id),
                "name": inner.settings.name,
                "port": self.receive_port(),
                "addresses": discovery::local_ipv4().iter().map(|(ip, _)| ip.to_string()).collect::<Vec<_>>(),
            },
            "settings": inner.settings,
            "devices": self.devices(&inner),
            "offers": inner.offers.values().map(|o| &o.0).collect::<Vec<_>>(),
            "transfers": inner.transfers.values().collect::<Vec<_>>(),
            "history": inner.history,
            "chats": self.chat_list(&inner),
            "mirrors": inner.mirrors.values().collect::<Vec<_>>(),
            "held": inner.held.values().collect::<Vec<_>>(),
            "room": self.room.lock().unwrap().as_ref().map(|r| json!({ "name": r.name, "files": r.files, "bytes": r.bytes })),
            "share": inner.share.iter().map(|p| p.to_string_lossy().into_owned()).collect::<Vec<_>>(),
            "sync": inner.settings.sync.as_ref().map(|c| json!({
                "folder": c.folder,
                "name": c.folder.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default(),
                "device_id": c.device_id,
                "device_name": c.device_name,
                "paused": c.paused,
                "online": inner.peers.iter().any(|p| p.id == c.device_id && p.port != 0),
                "status": inner.sync_status,
            })),
        })
    }

    fn push(&self, what: &str) {
        let v = self.snapshot();
        self.ui.emit("nb-state", json!({ "reason": what, "state": v }));
    }

    pub async fn update_settings(&self, patch: Value) -> Result<(), String> {
        {
            let mut inner = self.inner.lock().unwrap();
            let s = &mut inner.settings;
            if let Some(n) = patch.get("name").and_then(|v| v.as_str()) {
                let n: String = n.trim().chars().filter(|c| !c.is_control()).take(40).collect();
                if !n.is_empty() {
                    s.name = n;
                }
            }
            if let Some(d) = patch.get("receive_dir").and_then(|v| v.as_str()) {
                let p = PathBuf::from(d);
                std::fs::create_dir_all(&p).map_err(|e| format!("can't use that folder: {e}"))?;
                s.receive_dir = p;
            }
            if let Some(m) = patch.get("receive_mode") {
                if let Ok(m) = serde_json::from_value::<ReceiveMode>(m.clone()) {
                    s.receive_mode = m;
                }
            }
            if let Some(g) = patch.get("gesture").and_then(|v| v.as_bool()) {
                s.gesture = g;
            }
            if let Some(g) = patch.get("gesture_webcam").and_then(|v| v.as_bool()) {
                s.gesture_webcam = g;
            }
            if let Some(t) = patch.get("theme").and_then(|v| v.as_str()) {
                if ["system", "light", "dark"].contains(&t) {
                    s.theme = t.into();
                }
            }
            let mut l = self.local.write().unwrap();
            l.name = s.name.clone();
            l.receive_dir = s.receive_dir.clone();
            l.gesture = s.gesture;
            let s = s.clone();
            drop(l);
            drop(inner);
            self.save_settings(&s);
        }
        self.apply_receive_mode().await;
        self.push("settings");
        Ok(())
    }

    /// Link for the QR code shown on this PC (protocol: nearbox://pair).
    pub fn pair_link(&self, host: Option<&str>) -> String {
        let l = self.local.read().unwrap();
        let ip = host.map(|h| h.to_string()).or_else(|| discovery::local_ipv4().first().map(|a| a.0.to_string())).unwrap_or_default();
        let name: String = l
            .name
            .bytes()
            .map(|b| if b.is_ascii_alphanumeric() { (b as char).to_string() } else { format!("%{b:02X}") })
            .collect();
        format!(
            "nearbox://pair?v=1&h={ip}&p={}&id={}&n={name}&t={}&d=pc",
            self.receive_port(),
            self.identity.device_id,
            l.qr_token
        )
    }

    pub fn qr_svg(&self, text: &str) -> String {
        match qrcode::QrCode::with_error_correction_level(text.as_bytes(), qrcode::EcLevel::M) {
            Ok(code) => code
                .render::<qrcode::render::svg::Color>()
                .min_dimensions(220, 220)
                .quiet_zone(true)
                .dark_color(qrcode::render::svg::Color("#0b1220"))
                .light_color(qrcode::render::svg::Color("#ffffff"))
                .build(),
            Err(_) => String::new(),
        }
    }

    fn target(&self, peer_id: Option<&str>, address: Option<&str>) -> Result<(SocketAddr, Option<String>, PeerInfo), String> {
        let inner = self.inner.lock().unwrap();
        if let Some(id) = peer_id {
            let p = inner
                .peers
                .iter()
                .find(|p| p.id == id)
                .or_else(|| inner.manual.get(id))
                .cloned()
                .ok_or_else(|| "That device isn't nearby any more.".to_string())?;
            if p.port == 0 {
                return Err(format!("{} isn't receiving files right now.", p.name));
            }
            let addr: SocketAddr = format!("{}:{}", p.ip, p.port).parse().map_err(|_| "bad address".to_string())?;
            return Ok((addr, Some(p.id.clone()), PeerInfo { id: p.id, name: p.name, dev: p.dev, addr: p.ip }));
        }
        let a = address.ok_or("no device chosen")?;
        let addr = parse_addr(a)?;
        Ok((addr, None, PeerInfo { id: String::new(), name: a.to_string(), dev: DevType::Pc, addr: addr.ip().to_string() }))
    }

    /// Starts sending `paths` and returns the transfer id.
    pub fn send(self: &Arc<Self>, peer_id: Option<String>, address: Option<String>, paths: Vec<PathBuf>, transfer_id: Option<String>) -> Result<String, String> {
        if paths.is_empty() {
            return Err("Nothing to send.".into());
        }
        let (addr, expected, peer) = self.target(peer_id.as_deref(), address.as_deref())?;
        let sel = items::collect(&paths).map_err(|e| format!("Can't read the selected files: {e}"))?;
        if sel.files.is_empty() && sel.empty_dirs.is_empty() {
            return Err("The selection has no files.".into());
        }
        Ok(self.start_send(addr, expected, peer, sel, paths, transfer_id, None, None, false))
    }

    /// Sends a piece of text (for example the clipboard). It lands on the other device's clipboard.
    pub fn send_text(self: &Arc<Self>, peer_id: Option<String>, address: Option<String>, text: String) -> Result<String, String> {
        if text.trim().is_empty() {
            return Err("There's no text to send.".into());
        }
        if text.len() > nearbox_engine::MAX_TEXT {
            return Err("That text is too long to send (1 MB at most).".into());
        }
        let (addr, expected, peer) = self.target(peer_id.as_deref(), address.as_deref())?;
        let tid = sender::new_transfer_id();
        self.inner.lock().unwrap().sent_text.insert(tid.clone(), text.clone());
        Ok(self.start_send(addr, expected, peer, items::Selection::default(), vec![], Some(tid), Some(text), None, false))
    }

    #[allow(clippy::too_many_arguments)]
    fn start_send(
        self: &Arc<Self>,
        addr: SocketAddr,
        expected: Option<String>,
        peer: PeerInfo,
        sel: items::Selection,
        paths: Vec<PathBuf>,
        transfer_id: Option<String>,
        text: Option<String>,
        sync: Option<String>,
        chat: bool,
    ) -> String {
        let kind = if chat { "chat" } else if sync.is_some() { "sync" } else if text.is_some() && sel.files.is_empty() { "text" } else { "files" };
        let tid = transfer_id.unwrap_or_else(sender::new_transfer_id);
        let view = TransferView {
            id: tid.clone(),
            direction: Direction::Send,
            peer_id: peer.id.clone(),
            peer_name: peer.name.clone(),
            peer_dev: peer.dev,
            status: "connecting".into(),
            sas: None,
            bytes_done: 0,
            bytes_total: sel.total_bytes(),
            files_done: 0,
            files_total: sel.files.len(),
            current_file: String::new(),
            speed_bps: 0.0,
            kind: kind.into(),
        };
        {
            let mut inner = self.inner.lock().unwrap();
            let mut view = view;
            // A reconnect keeps showing how far it got.
            if let Some(old) = inner.transfers.get(&tid).filter(|t| t.status == "reconnecting") {
                view.bytes_done = old.bytes_done.min(view.bytes_total);
                view.files_done = old.files_done;
            }
            inner.transfers.insert(tid.clone(), view);
            inner.send_meta.insert(tid.clone(), (paths.clone(), addr.to_string()));
        }
        self.push("transfer");
        let control = self.controls.register(&tid);
        let req = sender::SendRequest {
            addr,
            expected_id: expected,
            qr_token: None,
            transfer_id: tid.clone(),
            files: sel.files,
            empty_dirs: sel.empty_dirs,
            text,
            sync,
            chat,
            gesture: None,
        };
        let app = self.clone();
        tokio::spawn(async move {
            let local = app.local.read().unwrap().clone();
            let rep = sender::send(&app.identity, &local, req, Some(app.tx.clone()), control).await;
            app.controls.remove(&rep.transfer_id);
            let _ = app.tx.send(Event::Finished(rep));
        });
        tid
    }

    /// Answer an incoming offer.
    pub fn respond(&self, transfer_id: &str, accept: bool, remember: bool) {
        self.respond_with(transfer_id, accept, remember, false)
    }

    /// Answer an incoming offer. `auto`: with `remember`, also accept from this device without asking from now on.
    pub fn respond_with(&self, transfer_id: &str, accept: bool, remember: bool, auto: bool) {
        let entry = self.inner.lock().unwrap().offers.remove(transfer_id);
        if let Some((view, tx)) = entry {
            if accept {
                let mut inner = self.inner.lock().unwrap();
                inner.approved.insert(approval_key(&view.peer_id, transfer_id), now_ms());
                if inner.approved.len() > 500 {
                    let cutoff = now_ms().saturating_sub(APPROVED_KEEP_MS);
                    inner.approved.retain(|_, t| *t >= cutoff);
                }
                write_json(&self.data_dir.join("approved.json"), &inner.approved);
                if view.chat {
                    Self::conversation(&mut inner, &view.peer_id, &view.peer_name, view.peer_dev).allowed = true;
                    self.save_chats(&inner);
                }
                if remember && !inner.settings.trusted.iter().any(|t| t.id == view.peer_id) {
                    inner.settings.trusted.push(TrustedDevice { id: view.peer_id.clone(), name: view.peer_name.clone(), dev: view.peer_dev, auto_accept: auto });
                    let s = inner.settings.clone();
                    drop(inner);
                    self.save_settings(&s);
                }
            }
            let _ = tx.send(if accept { Decision::Accept } else { Decision::Decline });
        }
        self.push("offer");
    }

    /// Stop a phone's screen showing here.
    /// Gesture sharing: catch a file a trusted device is holding (open palm or the Catch button).
    /// With no id, catches the newest one.
    pub fn gesture_claim(&self, transfer_id: Option<&str>) -> bool {
        let id = {
            let inner = self.inner.lock().unwrap();
            match transfer_id {
                Some(t) => inner.held.contains_key(t).then(|| t.to_string()),
                None => inner.held.values().max_by_key(|v| v["started_ms"].as_u64().unwrap_or(0)).and_then(|v| v["id"].as_str().map(String::from)),
            }
        };
        match id {
            Some(id) => {
                let ok = self.controls.claim(&id);
                if let Some(v) = self.inner.lock().unwrap().held.get_mut(&id) {
                    v["claimed"] = json!(true);
                }
                self.push("held");
                ok
            }
            None => false,
        }
    }

    pub fn mirror_stop(&self, transfer_id: &str) -> bool {
        self.controls.cancel(transfer_id, false)
    }

    pub fn cancel(self: &Arc<Self>, transfer_id: &str, pause: bool) -> bool {
        let ok = self.controls.cancel(transfer_id, pause);
        if !ok && self.stop_reconnect(transfer_id, if pause { Outcome::Paused } else { Outcome::Cancelled }) {
            return true;
        }
        if !ok {
            // Not running: maybe an offer we haven't answered yet.
            self.respond(transfer_id, false, false);
        }
        ok
    }

    /// Resend a paused or failed send with the same id (the receiver resumes).
    pub fn resume(self: &Arc<Self>, history_id: &str) -> Result<String, String> {
        let item = {
            let inner = self.inner.lock().unwrap();
            inner.history.iter().find(|h| h.id == history_id).cloned()
        }
        .ok_or("That transfer isn't in the history.")?;
        if item.direction != Direction::Send || item.paths.is_empty() {
            return Err("Only sends from this PC can be resumed here.".into());
        }
        let peer_online = {
            let inner = self.inner.lock().unwrap();
            inner.peers.iter().chain(inner.manual.values()).any(|p| p.id == item.peer_id && p.port != 0)
        };
        if peer_online {
            self.send(Some(item.peer_id.clone()), None, item.paths.clone(), Some(item.id.clone()))
        } else {
            let addr = item.addr.clone().ok_or("The other device isn't nearby.")?;
            self.send(None, Some(addr), item.paths.clone(), Some(item.id.clone()))
        }
    }

    /// Ends a send that is waiting to reconnect, with `outcome` in the history. False if there is none
    /// (or an attempt is running right now; cancel that through its control instead).
    fn stop_reconnect(self: &Arc<Self>, tid: &str, outcome: Outcome) -> bool {
        let view = {
            let mut inner = self.inner.lock().unwrap();
            match inner.reconnect.get(tid) {
                Some(r) if !r.running => {}
                _ => return false,
            }
            inner.reconnect.remove(tid);
            inner.no_retry.insert(tid.to_string());
            inner.transfers.get(tid).cloned()
        };
        let Some(v) = view else { return false };
        self.finish(TransferReport {
            transfer_id: tid.to_string(),
            direction: Direction::Send,
            peer: Some(PeerInfo { id: v.peer_id.clone(), name: v.peer_name.clone(), dev: v.peer_dev, addr: String::new() }),
            outcome,
            files: vec![],
            bytes_total: v.bytes_total,
            bytes_transferred: 0,
            elapsed_ms: 0,
            text: None,
        });
        true
    }

    /// Runs every second: retries sends whose connection dropped, and gives up on old ones.
    fn reconnect_tick(self: &Arc<Self>) {
        let now = now_ms();
        let mut due = vec![];
        let mut expired = vec![];
        {
            let mut inner = self.inner.lock().unwrap();
            if inner.reconnect.is_empty() {
                return;
            }
            let online: HashMap<String, Peer> =
                inner.peers.iter().chain(inner.manual.values()).filter(|p| p.port != 0).map(|p| (p.id.clone(), p.clone())).collect();
            for (tid, r) in inner.reconnect.iter_mut() {
                if r.running {
                    continue;
                }
                if now >= r.deadline_ms {
                    expired.push(tid.clone());
                } else if now >= r.next_ms {
                    r.running = true;
                    r.attempts += 1;
                    // Nearby again: use its current address. Otherwise try the last one (discovery
                    // can be blocked on some networks while the device is still reachable).
                    let addr = match online.get(&r.peer_id) {
                        Some(p) => format!("{}:{}", p.ip, p.port),
                        None => r.addr.clone(),
                    };
                    due.push((tid.clone(), addr, r.peer_id.clone(), r.paths.clone()));
                }
            }
        }
        for tid in expired {
            self.stop_reconnect(&tid, Outcome::Failed("The connection was lost and didn't come back.".into()));
        }
        for (tid, addr, peer_id, paths) in due {
            let started = (|| -> Result<(), String> {
                let addr = parse_addr(&addr)?;
                let sel = items::collect(&paths).map_err(|e| format!("Can't read the selected files: {e}"))?;
                let (name, dev) = {
                    let inner = self.inner.lock().unwrap();
                    let v = inner.transfers.get(&tid);
                    (v.map(|v| v.peer_name.clone()).unwrap_or_default(), v.map(|v| v.peer_dev).unwrap_or(DevType::Pc))
                };
                let peer = PeerInfo { id: peer_id.clone(), name, dev, addr: addr.ip().to_string() };
                // Always check it is the same device as before.
                self.start_send(addr, Some(peer_id.clone()).filter(|p| !p.is_empty()), peer, sel, paths.clone(), Some(tid.clone()), None, None, false);
                Ok(())
            })();
            if started.is_err() {
                if let Some(r) = self.inner.lock().unwrap().reconnect.get_mut(&tid) {
                    r.running = false;
                }
                self.stop_reconnect(&tid, Outcome::Failed("The files can't be read any more.".into()));
            }
        }
    }

    /// Add a device by typed address or QR link; it is probed with a discovery packet.
    pub fn add_manual(&self, input: &str) -> Result<(), String> {
        let (host, port, id) = if let Some(rest) = input.trim().strip_prefix("nearbox://pair?") {
            let mut h = None;
            let mut p = None;
            let mut id = None;
            for kv in rest.split('&') {
                match kv.split_once('=') {
                    Some(("h", v)) => h = Some(v.to_string()),
                    Some(("p", v)) => p = v.parse::<u16>().ok(),
                    Some(("id", v)) => id = Some(v.to_string()),
                    _ => {}
                }
            }
            (h.ok_or("The code has no address.")?, p.unwrap_or(DEFAULT_TCP_PORT), id)
        } else {
            let a = parse_addr(input)?;
            (a.ip().to_string(), a.port(), None)
        };
        let ip: std::net::IpAddr = host.parse().map_err(|_| "That isn't an IP address.".to_string())?;
        if let Some(d) = self.discovery.lock().unwrap().as_ref() {
            d.announce_to(SocketAddr::new(ip, self.udp_port));
        }
        if let Some(id) = id {
            let mut inner = self.inner.lock().unwrap();
            inner.manual.insert(id.clone(), Peer { id, name: host.clone(), dev: DevType::Android, ip: host, port, room: None, gesture: false });
        }
        self.push("devices");
        Ok(())
    }

    /// Accept from a trusted device without asking (or ask again).
    pub fn set_auto_accept(&self, device_id: &str, on: bool) {
        {
            let mut inner = self.inner.lock().unwrap();
            if let Some(t) = inner.settings.trusted.iter_mut().find(|t| t.id == device_id) {
                t.auto_accept = on;
            }
            let s = inner.settings.clone();
            drop(inner);
            self.save_settings(&s);
        }
        self.push("settings");
    }

    /// Trust a device that is nearby (from its card), optionally with auto-accept.
    pub fn trust(&self, device_id: &str, auto: bool) -> Result<(), String> {
        {
            let mut inner = self.inner.lock().unwrap();
            let p = inner
                .peers
                .iter()
                .find(|p| p.id == device_id)
                .cloned()
                .ok_or_else(|| "That device isn't nearby any more.".to_string())?;
            match inner.settings.trusted.iter_mut().find(|t| t.id == device_id) {
                Some(t) => t.auto_accept = auto,
                None => inner.settings.trusted.push(TrustedDevice { id: p.id, name: p.name, dev: p.dev, auto_accept: auto }),
            }
            let s = inner.settings.clone();
            drop(inner);
            self.save_settings(&s);
        }
        self.push("settings");
        Ok(())
    }

    /// Files handed over from Explorer's "Send with Nearbox". They wait until a device is picked.
    pub fn queue_share(&self, paths: Vec<PathBuf>) {
        let paths: Vec<PathBuf> = paths.into_iter().filter(|p| p.exists()).collect();
        if paths.is_empty() {
            return;
        }
        {
            let mut inner = self.inner.lock().unwrap();
            for p in paths {
                if !inner.share.contains(&p) {
                    inner.share.push(p);
                }
            }
        }
        self.ui.attention();
        self.push("share");
    }

    /// Sends the queued Explorer files to a device (or drops them when `peer_id` is None).
    pub fn send_share(self: &Arc<Self>, peer_id: Option<String>) -> Result<Option<String>, String> {
        let paths = std::mem::take(&mut self.inner.lock().unwrap().share);
        let r = match peer_id {
            Some(id) if !paths.is_empty() => self.send(Some(id), None, paths.clone(), None).map(Some),
            _ => Ok(None),
        };
        if r.is_err() {
            self.inner.lock().unwrap().share = paths;
        }
        self.push("share");
        r
    }

    /// Keep `folder` copied to the trusted device `device_id` whenever it is nearby.
    pub fn set_sync(self: &Arc<Self>, folder: PathBuf, device_id: &str) -> Result<(), String> {
        if !folder.is_dir() {
            return Err("Choose a folder to keep in sync.".into());
        }
        {
            let mut inner = self.inner.lock().unwrap();
            let t = inner
                .settings
                .trusted
                .iter()
                .find(|t| t.id == device_id)
                .cloned()
                .ok_or("Sync works with trusted devices. Trust the device first.")?;
            let same_folder = inner.settings.sync.as_ref().map(|c| c.folder == folder).unwrap_or(false);
            if !same_folder {
                inner.sync_sent.clear();
                write_json(&self.data_dir.join("sync-state.json"), &inner.sync_sent);
            }
            inner.settings.sync = Some(SyncConfig { folder, device_id: t.id, device_name: t.name, paused: false });
            inner.sync_status = SyncStatus { synced: inner.sync_sent.len(), ..Default::default() };
            let s = inner.settings.clone();
            drop(inner);
            self.save_settings(&s);
        }
        self.push("sync");
        self.maybe_sync();
        Ok(())
    }

    /// Pause or resume folder sync. Pausing also pauses a round that is running.
    pub fn pause_sync(self: &Arc<Self>, paused: bool) {
        let running = {
            let mut inner = self.inner.lock().unwrap();
            if let Some(c) = inner.settings.sync.as_mut() {
                c.paused = paused;
            }
            inner.sync_status.retry_after_ms = 0;
            inner.sync_status.error = None;
            let s = inner.settings.clone();
            let running = inner.sync_status.running.clone();
            drop(inner);
            self.save_settings(&s);
            running
        };
        if paused {
            if let Some(tid) = running.filter(|t| !t.is_empty()) {
                self.controls.cancel(&tid, true);
            }
        }
        self.push("sync");
        if !paused {
            self.maybe_sync();
        }
    }

    /// Stop syncing altogether (files already copied stay where they are).
    pub fn stop_sync(&self) {
        let running = {
            let mut inner = self.inner.lock().unwrap();
            let r = inner.sync_status.running.take();
            inner.settings.sync = None;
            inner.sync_sent.clear();
            inner.sync_batch.clear();
            inner.sync_status = SyncStatus::default();
            write_json(&self.data_dir.join("sync-state.json"), &inner.sync_sent);
            let s = inner.settings.clone();
            drop(inner);
            self.save_settings(&s);
            r
        };
        if let Some(tid) = running.filter(|t| !t.is_empty()) {
            self.controls.cancel(&tid, true);
        }
        self.push("sync");
    }

    /// Check the folder now instead of waiting for the next round.
    pub fn sync_now(self: &Arc<Self>) {
        self.inner.lock().unwrap().sync_status.retry_after_ms = 0;
        self.maybe_sync();
    }

    /// Starts a sync round (off the async threads, since it reads the folder) if sync is on,
    /// the device is nearby and something is new.
    pub fn maybe_sync(self: &Arc<Self>) {
        let app = self.clone();
        tokio::task::spawn_blocking(move || app.sync_round());
    }

    fn sync_round(self: &Arc<Self>) {
        let (cfg, sent) = {
            let mut inner = self.inner.lock().unwrap();
            let Some(cfg) = inner.settings.sync.clone() else { return };
            if cfg.paused || inner.sync_status.running.is_some() || now_ms() < inner.sync_status.retry_after_ms {
                return;
            }
            if !inner.peers.iter().chain(inner.manual.values()).any(|p| p.id == cfg.device_id && p.port != 0) {
                return;
            }
            // Claim the round ("" = still reading the folder) so two checks can't both start one.
            inner.sync_status.running = Some(String::new());
            (cfg, inner.sync_sent.clone())
        };
        let release = |err: Option<String>, retry_ms: u64| {
            let mut inner = self.inner.lock().unwrap();
            inner.sync_status.running = None;
            inner.sync_status.error = err;
            inner.sync_status.last_ms = now_ms();
            if retry_ms > 0 {
                inner.sync_status.retry_after_ms = now_ms() + retry_ms;
            }
            drop(inner);
            self.push("sync");
        };
        let Some(label) = cfg.folder.file_name().map(|n| n.to_string_lossy().into_owned()) else {
            return release(Some("Choose a folder, not a whole drive.".into()), 60_000);
        };
        let sel = match items::collect(&[cfg.folder.clone()]) {
            Ok(s) => s,
            Err(e) => return release(Some(format!("Can't read the folder: {e}")), 60_000),
        };
        let key = |f: &items::SendItem| format!("{}\0{}\0{}", f.rel, f.size, f.mtime_ms);
        let mut files: Vec<items::SendItem> = sel.files.into_iter().filter(|f| !sent.contains(&key(f))).collect();
        files.truncate(SYNC_BATCH);
        if files.is_empty() {
            return release(None, 0);
        }
        let Ok((addr, expected, peer)) = self.target(Some(&cfg.device_id), None) else {
            return release(None, 0);
        };
        let tid = sender::new_transfer_id();
        {
            let mut inner = self.inner.lock().unwrap();
            if inner.settings.sync.as_ref().map(|c| c.paused || c.folder != cfg.folder).unwrap_or(true) {
                // Paused or changed while the folder was being read.
                inner.sync_status.running = None;
                return;
            }
            inner.sync_batch = files.iter().map(|f| (f.rel.clone(), key(f))).collect();
            inner.sync_status.running = Some(tid.clone());
            inner.sync_status.error = None;
        }
        let sel = items::Selection { files, empty_dirs: vec![] };
        self.start_send(addr, expected, peer, sel, vec![], Some(tid), None, Some(label), false);
        self.push("sync");
    }

    pub fn forget(&self, device_id: &str) {
        {
            let mut inner = self.inner.lock().unwrap();
            inner.settings.trusted.retain(|t| t.id != device_id);
            if inner.settings.sync.as_ref().is_some_and(|c| c.device_id == device_id) {
                inner.settings.sync = None;
            }
            let s = inner.settings.clone();
            drop(inner);
            self.save_settings(&s);
        }
        self.push("settings");
    }

    pub fn clear_history(&self) {
        let mut inner = self.inner.lock().unwrap();
        inner.history.clear();
        self.save_history(&inner.history);
        drop(inner);
        self.push("history");
    }

    pub fn settings(&self) -> Settings {
        self.inner.lock().unwrap().settings.clone()
    }

    // ---------------- chat ----------------

    fn chat_list(&self, inner: &Inner) -> Vec<Value> {
        let mut v: Vec<&Conversation> = inner.chats.values().filter(|c| !c.msgs.is_empty()).collect();
        v.sort_by_key(|c| std::cmp::Reverse(c.msgs.last().map(|m| m.time_ms).unwrap_or(0)));
        v.iter()
            .map(|c| {
                let last = c.msgs.last();
                json!({
                    "peer_id": c.peer_id, "name": c.name, "dev": c.dev, "unread": c.unread,
                    "last": last.map(|m| m.text.chars().take(80).collect::<String>()),
                    "last_out": last.map(|m| m.out), "time_ms": last.map(|m| m.time_ms),
                    "online": inner.peers.iter().any(|p| p.id == c.peer_id && p.port != 0),
                })
            })
            .collect()
    }

    fn save_chats(&self, inner: &Inner) {
        write_json(&self.data_dir.join("chats.json"), &inner.chats);
    }

    fn conversation<'a>(inner: &'a mut Inner, peer_id: &str, name: &str, dev: DevType) -> &'a mut Conversation {
        let c = inner.chats.entry(peer_id.to_string()).or_insert_with(|| Conversation {
            peer_id: peer_id.to_string(),
            name: name.to_string(),
            dev,
            allowed: false,
            unread: 0,
            msgs: vec![],
        });
        if !name.is_empty() {
            c.name = name.to_string();
        }
        c
    }

    fn chat_changed(&self, peer_id: &str) {
        self.ui.emit("nb-chat", json!({ "peer_id": peer_id }));
        self.push("chat");
    }

    /// Sends a chat message to a nearby device. Returns the message id.
    pub fn send_chat(self: &Arc<Self>, peer_id: &str, text: String) -> Result<String, String> {
        let text = text.trim().to_string();
        if text.is_empty() {
            return Err("Type a message first.".into());
        }
        if text.len() > nearbox_engine::MAX_CHAT {
            return Err("That message is too long. Send it as text instead.".into());
        }
        let (addr, expected, peer) = self.target(Some(peer_id), None)?;
        let tid = sender::new_transfer_id();
        let mid = nearbox_engine::crypto::random_hex(8);
        {
            let mut inner = self.inner.lock().unwrap();
            let c = Self::conversation(&mut inner, peer_id, &peer.name, peer.dev);
            // Replies to a conversation this PC started come in without asking.
            c.allowed = true;
            c.msgs.push(ChatMsg { id: mid.clone(), out: true, text: text.clone(), time_ms: now_ms(), status: "sending".into(), code: None });
            let n = c.msgs.len();
            if n > CHAT_KEEP {
                c.msgs.drain(..n - CHAT_KEEP);
            }
            inner.chat_sends.insert(tid.clone(), (peer_id.to_string(), mid.clone()));
            self.save_chats(&inner);
        }
        self.chat_changed(peer_id);
        self.start_send(addr, expected, peer, items::Selection::default(), vec![], Some(tid), Some(text), None, true);
        Ok(mid)
    }

    /// Sends a message that didn't arrive again.
    pub fn chat_retry(self: &Arc<Self>, peer_id: &str, msg_id: &str) -> Result<String, String> {
        let text = {
            let mut inner = self.inner.lock().unwrap();
            let c = inner.chats.get_mut(peer_id).ok_or("No conversation.")?;
            let i = c.msgs.iter().position(|m| m.id == msg_id && m.out && m.status != "sent").ok_or("That message can't be sent again.")?;
            c.msgs.remove(i).text
        };
        self.send_chat(peer_id, text)
    }

    /// Messages with one device (marks them read).
    pub fn chat_get(&self, peer_id: &str) -> Value {
        let mut inner = self.inner.lock().unwrap();
        let had_unread = inner.chats.get(peer_id).is_some_and(|c| c.unread > 0);
        let online = inner.peers.iter().any(|p| p.id == peer_id && p.port != 0);
        let (name, dev) = inner.peers.iter().find(|p| p.id == peer_id).map(|p| (p.name.clone(), p.dev)).unwrap_or_default();
        let v = match inner.chats.get_mut(peer_id) {
            Some(c) => {
                c.unread = 0;
                json!({ "peer_id": peer_id, "name": if name.is_empty() { c.name.clone() } else { name }, "dev": c.dev, "online": online, "msgs": c.msgs })
            }
            None => json!({ "peer_id": peer_id, "name": name, "dev": dev, "online": online, "msgs": [] }),
        };
        if had_unread {
            self.save_chats(&inner);
            drop(inner);
            self.push("chat");
        }
        v
    }

    pub fn chat_clear(&self, peer_id: &str) {
        let mut inner = self.inner.lock().unwrap();
        if let Some(c) = inner.chats.get_mut(peer_id) {
            c.msgs.clear();
            c.unread = 0;
        }
        self.save_chats(&inner);
        drop(inner);
        self.chat_changed(peer_id);
    }

    // ---------------- room broadcast ----------------

    /// Shares `paths` with everyone nearby: they open the room in a browser and pick files.
    pub async fn room_start(&self, paths: Vec<PathBuf>, name: Option<String>) -> Result<(), String> {
        let sel = items::collect(&paths).map_err(|e| format!("Can't read the selected files: {e}"))?;
        if sel.files.is_empty() {
            return Err("The selection has no files.".into());
        }
        let name = name.map(|n| n.trim().to_string()).filter(|n| !n.is_empty()).unwrap_or_else(|| {
            if paths.len() == 1 {
                paths[0].file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default()
            } else {
                format!("Files from {}", self.local.read().unwrap().name)
            }
        });
        let files: Vec<room::RoomFile> =
            sel.files.into_iter().map(|f| room::RoomFile { rel: f.rel, path: f.path, size: f.size, mtime_ms: f.mtime_ms }).collect();
        if let Some(old) = self.room.lock().unwrap().take() {
            old.stop();
        }
        let r = room::start(name, files, room::DEFAULT_ROOM_PORT).await.map_err(|e| format!("Can't open the room: {e}"))?;
        self.local.write().unwrap().room = Some(RoomAd { n: r.name.chars().take(40).collect(), p: r.port, t: r.token.clone(), c: r.files as u64 });
        *self.room.lock().unwrap() = Some(r);
        self.push("room");
        Ok(())
    }

    pub fn room_stop(&self) {
        if let Some(r) = self.room.lock().unwrap().take() {
            r.stop();
        }
        self.local.write().unwrap().room = None;
        self.push("room");
    }

    /// The open room: its page on each of this PC's addresses and what people did.
    pub fn room_info(&self) -> Value {
        let g = self.room.lock().unwrap();
        let Some(r) = g.as_ref() else { return Value::Null };
        let urls: Vec<String> = discovery::local_ipv4().iter().map(|(ip, _)| r.url(&ip.to_string())).collect();
        json!({
            "name": r.name, "files": r.files, "bytes": r.bytes, "port": r.port, "token": r.token, "urls": urls,
            "visitors": r.stats.visitor_count(), "downloads": r.stats.downloads.load(Ordering::Relaxed),
            "active": r.stats.active.load(Ordering::Relaxed), "sent": r.stats.bytes.load(Ordering::Relaxed),
        })
    }

    pub fn room_url(&self, ip: &str) -> Option<String> {
        self.room.lock().unwrap().as_ref().map(|r| r.url(ip))
    }

    fn finish(self: &Arc<Self>, rep: TransferReport) {
        let mut inner = self.inner.lock().unwrap();
        // Chat messages go to their conversation, not to the history.
        if let Some((peer_id, mid)) = inner.chat_sends.remove(&rep.transfer_id) {
            inner.transfers.remove(&rep.transfer_id);
            inner.send_meta.remove(&rep.transfer_id);
            inner.sent_text.remove(&rep.transfer_id);
            if let Some(m) = inner.chats.get_mut(&peer_id).and_then(|c| c.msgs.iter_mut().find(|m| m.id == mid)) {
                m.code = None;
                m.status = match &rep.outcome {
                    Outcome::Completed => "sent",
                    Outcome::Declined(_) => "declined",
                    _ => "failed",
                }
                .into();
            }
            self.save_chats(&inner);
            drop(inner);
            self.chat_changed(&peer_id);
            return;
        }
        if rep.direction == Direction::Receive && inner.recv_kind.get(&rep.transfer_id).map(|k| k.as_str()) == Some("chat")
            || inner.transfers.get(&rep.transfer_id).is_some_and(|t| t.kind == "chat")
        {
            inner.recv_kind.remove(&rep.transfer_id);
            inner.transfers.remove(&rep.transfer_id);
            let (Some(p), Outcome::Completed, Some(text)) = (&rep.peer, &rep.outcome, &rep.text) else {
                drop(inner);
                self.push("transfer");
                return;
            };
            let c = Self::conversation(&mut inner, &p.id, &p.name, p.dev);
            c.allowed = true;
            c.unread += 1;
            c.msgs.push(ChatMsg { id: rep.transfer_id.clone(), out: false, text: text.clone(), time_ms: now_ms(), status: "received".into(), code: None });
            let n = c.msgs.len();
            if n > CHAT_KEEP {
                c.msgs.drain(..n - CHAT_KEEP);
            }
            self.save_chats(&inner);
            drop(inner);
            self.ui.emit("nb-chat", json!({ "peer_id": p.id, "name": p.name, "text": text.chars().take(200).collect::<String>(), "incoming": true }));
            self.ui.notify_chat(&p.name, text);
            self.push("chat");
            return;
        }
        if inner.gesture_declined.remove(&rep.transfer_id) {
            return;
        }
        // Gesture sharing: a held copy that was never released was never shared. Leave no trace.
        if inner.held.remove(&rep.transfer_id).is_some() && !matches!(rep.outcome, Outcome::Completed | Outcome::Partial) {
            inner.transfers.remove(&rep.transfer_id);
            inner.recv_kind.remove(&rep.transfer_id);
            drop(inner);
            self.push("held");
            return;
        }
        let view = inner.transfers.remove(&rep.transfer_id);
        let meta = inner.send_meta.remove(&rep.transfer_id);
        inner.offers.remove(&rep.transfer_id);

        // The connection dropped after the other device had accepted: keep the transfer on screen and
        // reconnect by itself. The receiver keeps what arrived, so it continues where it stopped.
        let final_report = inner.no_retry.remove(&rep.transfer_id);
        let retrying = inner.reconnect.contains_key(&rep.transfer_id);
        if rep.direction == Direction::Send && !final_report {
            if let (Outcome::Failed(msg), Some(v), Some(m)) = (&rep.outcome, view.as_ref(), meta.as_ref()) {
                let is_sync = inner.sync_status.running.as_deref() == Some(rep.transfer_id.as_str());
                let accepted = v.status == "transferring";
                if (accepted || retrying) && v.kind == "files" && !m.0.is_empty() && !is_sync && !msg.contains("identity changed") {
                    let now = now_ms();
                    let r = inner.reconnect.entry(rep.transfer_id.clone()).or_insert_with(|| Reconnect {
                        paths: m.0.clone(),
                        peer_id: v.peer_id.clone(),
                        addr: m.1.clone(),
                        deadline_ms: now + RECONNECT_WINDOW_MS,
                        next_ms: 0,
                        attempts: 0,
                        stuck: 0,
                        running: false,
                    });
                    r.running = false;
                    if rep.bytes_transferred > 0 {
                        r.deadline_ms = now + RECONNECT_WINDOW_MS;
                        r.stuck = 0;
                    } else if accepted {
                        r.stuck += 1;
                    }
                    if now < r.deadline_ms && r.stuck < RECONNECT_MAX_STUCK {
                        r.next_ms = now + reconnect_backoff_ms(r.attempts);
                        let mut v = v.clone();
                        v.status = "reconnecting".into();
                        v.speed_bps = 0.0;
                        v.sas = None;
                        inner.transfers.insert(rep.transfer_id.clone(), v);
                        inner.send_meta.insert(rep.transfer_id.clone(), m.clone());
                        drop(inner);
                        self.push("transfer");
                        return;
                    }
                }
            }
        }
        let resumed = inner.reconnect.remove(&rep.transfer_id).is_some();
        let (outcome, mut detail) = outcome_str(&rep.outcome);
        if resumed && outcome == "completed" {
            detail = Some("Picked up where it stopped after the connection dropped.".into());
        }
        let (pid, pname, pdev) = match (&rep.peer, &view) {
            (Some(p), _) => (p.id.clone(), p.name.clone(), p.dev),
            (None, Some(v)) => (v.peer_id.clone(), v.peer_name.clone(), v.peer_dev),
            _ => (String::new(), "Unknown device".into(), DevType::Pc),
        };
        if rep.direction == Direction::Receive && outcome == "declined" && detail.as_deref() == Some("declined") {
            // The user pressed Decline; no history line needed beyond this one.
        }
        let names: Vec<String> = rep
            .files
            .iter()
            .filter(|f| f.ok)
            .take(4)
            .map(|f| f.saved_as.clone().unwrap_or_else(|| f.path.clone()))
            .collect();
        let sent_text = inner.sent_text.remove(&rep.transfer_id);
        let text = if rep.direction == Direction::Receive { rep.text.clone() } else { sent_text };
        let kind = view.as_ref().map(|v| v.kind.clone()).unwrap_or_default();
        let is_sync_round = inner.sync_status.running.as_deref() == Some(rep.transfer_id.as_str());
        let sync_label = if is_sync_round || kind == "sync" {
            rep.files.first().and_then(|f| f.path.split('/').next()).map(|s| s.to_string()).or_else(|| Some("Folder".into()))
        } else {
            None
        };
        if is_sync_round {
            let batch = std::mem::take(&mut inner.sync_batch);
            let mut copied = 0;
            for f in rep.files.iter().filter(|f| f.ok) {
                if let Some(k) = batch.get(&f.path) {
                    inner.sync_sent.insert(k.clone());
                    copied += 1;
                }
            }
            write_json(&self.data_dir.join("sync-state.json"), &inner.sync_sent);
            let st = &mut inner.sync_status;
            st.running = None;
            st.last_ms = now_ms();
            st.last_files = copied;
            st.error = match &rep.outcome {
                Outcome::Declined(r) if r == "declined" => Some("The other device declined. Turn on auto-accept for this PC there.".into()),
                Outcome::Declined(r) if r == "no_space" => Some("The other device is out of space.".into()),
                Outcome::Declined(r) => Some(format!("The other device refused ({r}).")),
                Outcome::Failed(_) => Some("The connection dropped. Nearbox will try again.".into()),
                _ => None,
            };
            st.retry_after_ms = match &rep.outcome {
                Outcome::Declined(_) => now_ms() + 10 * 60_000,
                Outcome::Failed(_) => now_ms() + 60_000,
                _ => 0,
            };
            inner.sync_status.synced = inner.sync_sent.len();
        }
        // A sync round that finished in full may have more to send.
        let more_sync = is_sync_round && matches!(rep.outcome, Outcome::Completed);
        let resumable = rep.direction == Direction::Send && !is_sync_round && kind != "text" && matches!(outcome.as_str(), "paused" | "failed" | "cancelled");
        let files = if rep.files.is_empty() { view.as_ref().map(|v| v.files_total).unwrap_or(0) } else { rep.files.len() };
        let item = HistoryItem {
            id: rep.transfer_id.clone(),
            direction: rep.direction,
            peer_id: pid,
            peer_name: pname,
            peer_dev: pdev,
            files,
            bytes: rep.bytes_total,
            outcome,
            detail,
            time_ms: now_ms(),
            names,
            folder: if rep.direction == Direction::Receive { Some(inner.settings.receive_dir.clone()) } else { None },
            paths: meta.as_ref().map(|m| m.0.clone()).unwrap_or_default(),
            addr: meta.map(|m| m.1),
            resumable,
            text: text.as_ref().map(|t| t.chars().take(HISTORY_TEXT).collect()),
            sync: sync_label,
        };
        inner.history.retain(|h| h.id != item.id);
        inner.history.insert(0, item);
        inner.history.truncate(100);
        let h = inner.history.clone();
        drop(inner);
        self.save_history(&h);
        let mut copied = false;
        if rep.direction == Direction::Receive && matches!(rep.outcome, Outcome::Completed) {
            if let Some(t) = &rep.text {
                copied = self.ui.set_clipboard(t);
            }
        }
        let mut v = serde_json::to_value(&rep).unwrap_or(Value::Null);
        v["copied"] = json!(copied);
        v["kind"] = json!(kind);
        self.ui.emit("nb-finished", v);
        self.push("finished");
        if more_sync {
            // Runs from the event pump; start the next round shortly.
            let app = self.clone();
            tokio::spawn(async move {
                tokio::time::sleep(std::time::Duration::from_millis(500)).await;
                app.maybe_sync();
            });
        }
    }
}

fn parse_addr(a: &str) -> Result<SocketAddr, String> {
    let a = a.trim();
    let with_port = if a.contains(':') { a.to_string() } else { format!("{a}:{DEFAULT_TCP_PORT}") };
    with_port
        .to_socket_addrs()
        .ok()
        .and_then(|mut i| i.next())
        .ok_or_else(|| "Type an address like 192.168.1.23".to_string())
}

async fn pump(app: Arc<App>, mut rx: mpsc::UnboundedReceiver<Event>) {
    while let Some(ev) = rx.recv().await {
        match ev {
            Event::Peers(list) => {
                let sync_target_back = {
                    let inner = app.inner.lock().unwrap();
                    inner.settings.sync.as_ref().is_some_and(|c| {
                        !inner.peers.iter().any(|p| p.id == c.device_id && p.port != 0) && list.iter().any(|p| p.id == c.device_id && p.port != 0)
                    })
                };
                let mut inner = app.inner.lock().unwrap();
                // Refresh names of trusted devices that renamed themselves.
                for p in &list {
                    if let Some(t) = inner.settings.trusted.iter_mut().find(|t| t.id == p.id) {
                        t.name = p.name.clone();
                    }
                    inner.manual.remove(&p.id);
                }
                // A device that came back: reconnect its interrupted sends now.
                let back: Vec<String> = list.iter().filter(|p| p.port != 0 && !inner.peers.iter().any(|o| o.id == p.id && o.port != 0)).map(|p| p.id.clone()).collect();
                for r in inner.reconnect.values_mut() {
                    if back.contains(&r.peer_id) {
                        r.next_ms = 0;
                    }
                }
                inner.peers = list;
                drop(inner);
                app.push("devices");
                if sync_target_back {
                    // The sync device just came nearby: copy what's new right away.
                    app.maybe_sync();
                }
            }
            Event::Offer(o) => {
                let (mode, trusted, auto, resume) = {
                    let mut inner = app.inner.lock().unwrap();
                    let kind = if o.mirror.is_some() { "mirror" } else if o.chat { "chat" } else if o.sync.is_some() { "sync" } else if o.text.is_some() && o.files.is_empty() { "text" } else { "files" };
                    inner.recv_kind.insert(o.transfer_id.clone(), kind.into());
                    let t = inner.settings.trusted.iter().find(|t| t.id == o.peer.id);
                    (
                        inner.settings.receive_mode.clone(),
                        t.is_some(),
                        t.map(|t| t.auto_accept).unwrap_or(false),
                        inner.approved.contains_key(&approval_key(&o.peer.id, &o.transfer_id))
                            // A device that is allowed to message this PC.
                            || (o.chat && inner.chats.get(&o.peer.id).is_some_and(|c| c.allowed)),
                    )
                };
                if mode == ReceiveMode::Off || (mode == ReceiveMode::Trusted && !trusted) {
                    let _ = o.responder.send(Decision::Decline);
                    continue;
                }
                if let Some(grab) = o.gesture.clone() {
                    // Gesture sharing: only trusted devices, and only an early hidden copy. Nothing is
                    // saved unless the sender releases it to this PC (palm, Catch, or its swipe).
                    let on = app.inner.lock().unwrap().settings.gesture;
                    if !trusted || !on {
                        let mut inner = app.inner.lock().unwrap();
                        inner.recv_kind.remove(&o.transfer_id);
                        inner.gesture_declined.insert(o.transfer_id.clone());
                        drop(inner);
                        let _ = o.responder.send(Decision::Decline);
                        continue;
                    }
                    let v = json!({
                        "id": o.transfer_id, "grab": grab, "peer_id": o.peer.id, "peer_name": o.peer.name,
                        "files": o.files.len(), "bytes": o.total_bytes,
                        "names": o.files.iter().take(3).map(|f| f.path.rsplit('/').next().unwrap_or(&f.path).to_string()).collect::<Vec<_>>(),
                        "started_ms": now_ms(), "claimed": false,
                    });
                    {
                        let mut inner = app.inner.lock().unwrap();
                        inner.recv_kind.insert(o.transfer_id.clone(), "gesture".into());
                        inner.held.insert(o.transfer_id.clone(), v);
                    }
                    let _ = o.responder.send(Decision::Accept);
                    app.push("held");
                    continue;
                }
                if o.mirror.is_some() && trusted {
                    // A remembered phone showing its screen: the phone's user just chose this PC.
                    let _ = o.responder.send(Decision::Accept);
                    continue;
                }
                if resume || auto {
                    // Approved before it was paused, or a trusted device the user lets in without asking.
                    let _ = o.responder.send(Decision::Accept);
                    continue;
                }
                let mut folders: Vec<String> = o.files.iter().filter_map(|f| f.path.split_once('/').map(|x| x.0.to_string())).collect();
                folders.dedup();
                folders.truncate(5);
                let view = OfferView {
                    id: o.transfer_id.clone(),
                    peer_id: o.peer.id.clone(),
                    peer_name: o.peer.name.clone(),
                    peer_dev: o.peer.dev,
                    peer_short_id: short_id(&o.peer.id),
                    sas: o.sas.clone(),
                    trusted,
                    qr_verified: o.qr_verified,
                    files: o.files.len(),
                    bytes: o.total_bytes,
                    have_bytes: o.already_have_bytes,
                    sample: o.files.iter().take(6).map(|f| f.path.clone()).collect(),
                    folders,
                    text: o.text.as_ref().map(|t| t.chars().take(2000).collect()),
                    text_len: o.text.as_ref().map(|t| t.chars().count()).unwrap_or(0),
                    sync: o.sync.clone(),
                    chat: o.chat,
                    mirror: o.mirror.is_some(),
                };
                app.inner.lock().unwrap().offers.insert(o.transfer_id.clone(), (view, o.responder));
                app.ui.attention();
                app.push("offer");
            }
            Event::OfferWithdrawn { transfer_id } => {
                let mut inner = app.inner.lock().unwrap();
                inner.offers.remove(&transfer_id);
                inner.recv_kind.remove(&transfer_id);
                drop(inner);
                app.push("offer");
            }
            Event::Connected { transfer_id, peer, sas } => {
                let chat = {
                    let mut inner = app.inner.lock().unwrap();
                    let trusted = inner.settings.trusted.iter().any(|t| t.id == peer.id);
                    match inner.chat_sends.get(&transfer_id).cloned() {
                        Some((pid, mid)) => {
                            if let Some(m) = inner.chats.get_mut(&pid).and_then(|c| c.msgs.iter_mut().find(|m| m.id == mid)) {
                                m.status = "waiting".into();
                                m.code = (!trusted).then(|| sas.clone());
                            }
                            Some(pid)
                        }
                        None => None,
                    }
                };
                if let Some(pid) = chat {
                    app.ui.emit("nb-chat", json!({ "peer_id": pid }));
                }
                if let Some(t) = app.inner.lock().unwrap().transfers.get_mut(&transfer_id) {
                    t.status = "waiting".into();
                    t.sas = Some(sas);
                    t.peer_id = peer.id;
                    t.peer_name = peer.name;
                    t.peer_dev = peer.dev;
                }
                app.push("transfer");
            }
            Event::Accepted { transfer_id } => {
                if let Some(t) = app.inner.lock().unwrap().transfers.get_mut(&transfer_id) {
                    t.status = "transferring".into();
                }
                app.push("transfer");
            }
            Event::Started { transfer_id, peer, direction, bytes_total, files_total } => {
                let mut inner = app.inner.lock().unwrap();
                let kind = inner.recv_kind.remove(&transfer_id).unwrap_or_else(|| "files".into());
                inner.transfers.insert(
                    transfer_id.clone(),
                    TransferView {
                        id: transfer_id,
                        direction,
                        peer_id: peer.id,
                        peer_name: peer.name,
                        peer_dev: peer.dev,
                        status: "transferring".into(),
                        sas: None,
                        bytes_done: 0,
                        bytes_total,
                        files_done: 0,
                        files_total,
                        current_file: String::new(),
                        speed_bps: 0.0,
                        kind,
                    },
                );
                drop(inner);
                app.push("transfer");
            }
            Event::Progress(p) => {
                let mut inner = app.inner.lock().unwrap();
                if let Some(t) = inner.transfers.get_mut(&p.transfer_id) {
                    t.bytes_done = p.bytes_done;
                    t.bytes_total = p.bytes_total;
                    t.files_done = p.files_done;
                    t.files_total = p.files_total;
                    t.current_file = p.current_file.clone();
                    t.speed_bps = p.speed_bps;
                    let v = serde_json::to_value(&*t).unwrap_or(Value::Null);
                    drop(inner);
                    // Progress is frequent: send just this transfer, not the whole state.
                    app.ui.emit("nb-progress", v);
                }
            }
            Event::Finished(rep) => app.finish(rep),
            Event::MirrorStarted { transfer_id, peer, info, view: url, .. } => {
                let v = json!({
                    "id": transfer_id, "peer_id": peer.id, "peer_name": peer.name, "w": info.w, "h": info.h,
                    "audio": info.audio, "url": url, "started_ms": now_ms(),
                });
                {
                    let mut inner = app.inner.lock().unwrap();
                    inner.recv_kind.remove(&transfer_id);
                    inner.mirrors.insert(transfer_id.clone(), v);
                }
                app.ui.open_mirror(&transfer_id, &peer.name, &url, info.w, info.h);
                app.push("mirror");
            }
            Event::MirrorWindow { transfer_id, action } => app.ui.mirror_window(&transfer_id, &action),
            // This PC doesn't send by gesture (it only catches), so no claim can arrive here.
            Event::GestureClaim { .. } => {}
            Event::MirrorEnded { transfer_id, peer, reason, elapsed_ms } => {
                log::info!("mirroring from {} ended after {} s: {reason}", peer.name, elapsed_ms / 1000);
                app.inner.lock().unwrap().mirrors.remove(&transfer_id);
                app.push("mirror");
            }
        }
    }
}
async fn reconnect_loop(app: std::sync::Weak<App>) {
    loop {
        tokio::time::sleep(std::time::Duration::from_secs(1)).await;
        match app.upgrade() {
            Some(a) => a.reconnect_tick(),
            None => return,
        }
    }
}

/// Checks the sync folder every few seconds while the app runs.
async fn sync_loop(app: std::sync::Weak<App>) {
    loop {
        tokio::time::sleep(std::time::Duration::from_secs(SYNC_EVERY_SECS)).await;
        match app.upgrade() {
            Some(a) => a.maybe_sync(),
            None => return,
        }
    }
}

pub use nearbox_engine::crypto::random_hex;
