//! Nearbox transfer engine (protocol v1).
//!
//! The engine is UI-agnostic: the Windows app (Tauri) and the `nearbox-cli`
//! test tool both drive it through [`Event`]s and the functions in
//! [`receiver`], [`sender`] and [`discovery`].

pub mod crypto;
pub mod discovery;
pub mod error;
pub mod frame;
pub mod identity;
pub mod items;
pub mod messages;
pub mod mirror;
pub mod paths;
pub mod progress;
pub mod receiver;
pub mod room;
pub mod sender;
pub mod space;
pub mod store;
pub mod tls;

use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, RwLock};

use serde::Serialize;
use tokio::sync::oneshot;
use tokio_util::sync::CancellationToken;

pub use error::{Error, Result};

pub const PROTOCOL_VERSION: u32 = 1;
pub const DEFAULT_TCP_PORT: u16 = 53870;
pub const DEFAULT_UDP_PORT: u16 = 53871;
pub const MULTICAST_GROUP: std::net::Ipv4Addr = std::net::Ipv4Addr::new(239, 255, 53, 87);
/// Data chunk size and the size of the per-transfer IO buffer.
pub const CHUNK: usize = 1 << 20;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, serde::Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum DevType {
    #[default]
    Pc,
    Android,
}

impl DevType {
    pub fn as_str(&self) -> &'static str {
        match self {
            DevType::Pc => "pc",
            DevType::Android => "android",
        }
    }
    pub fn parse(s: &str) -> DevType {
        if s == "android" {
            DevType::Android
        } else {
            DevType::Pc
        }
    }
}

/// Settings of this device that may change while the app runs.
#[derive(Debug, Clone, Default)]
pub struct LocalInfo {
    pub name: String,
    pub dev: DevType,
    pub receive_dir: PathBuf,
    /// Token shown in this device's QR code (16 bytes hex).
    pub qr_token: String,
    /// Room this device is broadcasting, announced in discovery.
    pub room: Option<discovery::RoomAd>,
    /// Accepts gesture sharing (announced as `"g":true`).
    pub gesture: bool,
}

pub type Shared<T> = Arc<RwLock<T>>;

#[derive(Debug, Clone, Serialize)]
pub struct PeerInfo {
    pub id: String,
    pub name: String,
    pub dev: DevType,
    pub addr: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct OfferFile {
    pub path: String,
    pub size: u64,
}

/// What the user decided about an incoming offer.
#[derive(Debug, Clone)]
pub enum Decision {
    Accept,
    Decline,
}

/// An incoming offer waiting for the user's decision.
pub struct IncomingOffer {
    pub transfer_id: String,
    pub peer: PeerInfo,
    pub sas: String,
    pub qr_verified: bool,
    pub files: Vec<OfferFile>,
    pub empty_dirs: usize,
    pub total_bytes: u64,
    pub already_have_bytes: u64,
    /// Text or clipboard sent with the offer.
    pub text: Option<String>,
    /// Folder sync label (top folder name the files share).
    pub sync: Option<String>,
    /// A chat message (the text is the message).
    pub chat: bool,
    /// Screen mirroring: the other device wants to show its screen here.
    pub mirror: Option<messages::MirrorOffer>,
    /// Gesture sharing: the grab id. Accepting only starts the hidden early copy; nothing is saved
    /// until the sender releases the file to this device.
    pub gesture: Option<String>,
    pub responder: oneshot::Sender<Decision>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, serde::Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Direction {
    Send,
    Receive,
}

#[derive(Debug, Clone, Serialize)]
pub struct Progress {
    pub transfer_id: String,
    pub direction: Direction,
    pub bytes_done: u64,
    pub bytes_total: u64,
    pub files_done: usize,
    pub files_total: usize,
    pub current_file: String,
    pub speed_bps: f64,
}

#[derive(Debug, Clone, Serialize)]
#[serde(tag = "kind", content = "detail", rename_all = "lowercase")]
pub enum Outcome {
    Completed,
    /// Some files arrived, others failed (see `files`).
    Partial,
    Declined(String),
    Cancelled,
    Paused,
    Failed(String),
}

#[derive(Debug, Clone, Serialize)]
pub struct FileResult {
    pub path: String,
    /// Final name on the receiver, relative to its receive folder.
    pub saved_as: Option<String>,
    pub size: u64,
    pub ok: bool,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct TransferReport {
    pub transfer_id: String,
    pub direction: Direction,
    pub peer: Option<PeerInfo>,
    pub outcome: Outcome,
    pub files: Vec<FileResult>,
    pub bytes_total: u64,
    pub bytes_transferred: u64,
    pub elapsed_ms: u64,
    /// Receive side: the text that came with the transfer.
    pub text: Option<String>,
}

/// Longest text accepted in one offer.
pub const MAX_TEXT: usize = 1 << 20;
/// Longest chat message.
pub const MAX_CHAT: usize = 16 << 10;

/// Events the engine reports to the app.
pub enum Event {
    /// Current list of nearby devices (complete list, replaces the previous one).
    Peers(Vec<discovery::Peer>),
    /// The receiver got an offer; answer through `responder`.
    Offer(IncomingOffer),
    /// The sender gave up on an offer before the user answered.
    OfferWithdrawn { transfer_id: String },
    /// Sender side: connected and paired; shows `sas` while waiting.
    Connected { transfer_id: String, peer: PeerInfo, sas: String },
    /// Sender side: the receiver accepted.
    Accepted { transfer_id: String },
    /// Receiver side: data is flowing for an accepted offer.
    Started { transfer_id: String, peer: PeerInfo, direction: Direction, bytes_total: u64, files_total: usize },
    Progress(Progress),
    Finished(TransferReport),
    /// Receiver side: a mirrored screen is streaming: `view` is its viewer page, `url` the raw stream.
    MirrorStarted { transfer_id: String, peer: PeerInfo, info: messages::MirrorOffer, url: String, view: String },
    /// Receiver side: the mirrored screen stopped.
    MirrorEnded { transfer_id: String, peer: PeerInfo, reason: String, elapsed_ms: u64 },
    /// Receiver side: the viewer page asked its window to go full screen or close.
    MirrorWindow { transfer_id: String, action: String },
    /// Sender side, gesture sharing: the receiver claimed the held file (open palm or Catch).
    /// Answer with `Controls::release` for the winner and cancel the others.
    GestureClaim { transfer_id: String },
}

pub type EventTx = tokio::sync::mpsc::UnboundedSender<Event>;

/// Per-transfer controls so the UI can cancel or pause a running transfer.
#[derive(Clone)]
pub struct Control {
    pub token: CancellationToken,
    pub pause: Arc<std::sync::atomic::AtomicBool>,
    /// A newer connection for the same transfer took over (the old one is stale): end quietly.
    pub superseded: Arc<std::sync::atomic::AtomicBool>,
    /// Device on the other end (empty when unknown), so only that device can take a transfer over.
    pub peer: Arc<str>,
    /// Gesture sharing: the sender released the held file to this receiver.
    pub released: Arc<std::sync::atomic::AtomicBool>,
    /// Gesture sharing: this receiver's user wants the held file (palm or Catch).
    pub claimed: Arc<std::sync::atomic::AtomicBool>,
    /// Wakes a running session when `released` or `claimed` was set.
    pub poke: Arc<tokio::sync::Notify>,
}

impl Control {
    pub fn new() -> Self {
        Self::for_peer("")
    }
    pub fn for_peer(peer: &str) -> Self {
        Control {
            token: CancellationToken::new(),
            pause: Arc::new(std::sync::atomic::AtomicBool::new(false)),
            superseded: Arc::new(std::sync::atomic::AtomicBool::new(false)),
            peer: Arc::from(peer),
            released: Arc::new(std::sync::atomic::AtomicBool::new(false)),
            claimed: Arc::new(std::sync::atomic::AtomicBool::new(false)),
            poke: Arc::new(tokio::sync::Notify::new()),
        }
    }
    /// Sender side: give the held file to this receiver.
    pub fn release(&self) {
        self.released.store(true, std::sync::atomic::Ordering::SeqCst);
        self.poke.notify_one();
    }
    pub fn is_released(&self) -> bool {
        self.released.load(std::sync::atomic::Ordering::SeqCst)
    }
    /// Receiver side: tell the sender we want the held file.
    pub fn claim(&self) {
        self.claimed.store(true, std::sync::atomic::Ordering::SeqCst);
        self.poke.notify_one();
    }
    pub fn is_claimed(&self) -> bool {
        self.claimed.load(std::sync::atomic::Ordering::SeqCst)
    }
    pub fn is_superseded(&self) -> bool {
        self.superseded.load(std::sync::atomic::Ordering::SeqCst)
    }
    fn same(&self, other: &Control) -> bool {
        Arc::ptr_eq(&self.pause, &other.pause)
    }
    pub fn cancel(&self, pause: bool) {
        self.pause.store(pause, std::sync::atomic::Ordering::SeqCst);
        self.token.cancel();
    }
    pub fn is_pause(&self) -> bool {
        self.pause.load(std::sync::atomic::Ordering::SeqCst)
    }
}

impl Default for Control {
    fn default() -> Self {
        Self::new()
    }
}

/// Registry of running transfers, keyed by transfer id.
#[derive(Clone, Default)]
pub struct Controls(Arc<Mutex<HashMap<String, Control>>>);

impl Controls {
    pub fn register(&self, id: &str) -> Control {
        let c = Control::new();
        self.0.lock().unwrap().insert(id.to_string(), c.clone());
        c
    }
    pub fn register_for(&self, id: &str, peer: &str) -> Control {
        let c = Control::for_peer(peer);
        self.0.lock().unwrap().insert(id.to_string(), c.clone());
        c
    }
    pub fn remove(&self, id: &str) {
        self.0.lock().unwrap().remove(id);
    }
    /// Removes `id` only if it still belongs to `c` (a newer session may have registered since).
    pub fn remove_same(&self, id: &str, c: &Control) {
        let mut m = self.0.lock().unwrap();
        if m.get(id).is_some_and(|x| x.same(c)) {
            m.remove(id);
        }
    }
    pub fn contains(&self, id: &str) -> bool {
        self.0.lock().unwrap().contains_key(id)
    }
    /// The same device reconnected for a transfer that is still running here (its old connection
    /// died without us noticing yet): stop the old session quietly, keeping its partial data.
    /// Returns true if there was one.
    pub fn take_over(&self, id: &str, peer: &str) -> bool {
        match self.0.lock().unwrap().get(id) {
            Some(c) if &*c.peer == peer => {
                c.superseded.store(true, std::sync::atomic::Ordering::SeqCst);
                c.cancel(true);
                true
            }
            _ => false,
        }
    }
    /// Cancel (or pause) a running transfer. Returns false if it isn't running.
    pub fn cancel(&self, id: &str, pause: bool) -> bool {
        match self.0.lock().unwrap().get(id) {
            Some(c) => {
                c.cancel(pause);
                true
            }
            None => false,
        }
    }
    /// Gesture sharing, sender side: release the held file to this transfer's receiver.
    pub fn release(&self, id: &str) -> bool {
        match self.0.lock().unwrap().get(id) {
            Some(c) => {
                c.release();
                true
            }
            None => false,
        }
    }
    /// Gesture sharing, receiver side: claim the held file of this transfer.
    pub fn claim(&self, id: &str) -> bool {
        match self.0.lock().unwrap().get(id) {
            Some(c) => {
                c.claim();
                true
            }
            None => false,
        }
    }
    pub fn get(&self, id: &str) -> Option<Control> {
        self.0.lock().unwrap().get(id).cloned()
    }
    pub fn active(&self) -> usize {
        self.0.lock().unwrap().len()
    }
}

pub fn addr_string(a: &SocketAddr) -> String {
    a.ip().to_string()
}
