//! Nearbox desktop app logic. The Tauri shell (`src-tauri`) only forwards UI
//! commands here and implements [`Ui`] to push events to the window, so all of
//! this is testable without a window.

use std::collections::{HashMap, HashSet};
use std::net::{SocketAddr, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

use nearbox_engine::discovery::{self, Discovery, Peer};
use nearbox_engine::identity::{short_id, Identity};
use nearbox_engine::{
    items, receiver, sender, Controls, Decision, DevType, Direction, Event, LocalInfo, Outcome, PeerInfo, TransferReport,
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
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Settings {
    pub name: String,
    pub receive_dir: PathBuf,
    pub receive_mode: ReceiveMode,
    /// "system", "light" or "dark".
    pub theme: String,
    pub trusted: Vec<TrustedDevice>,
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
}

#[derive(Debug, Clone, Serialize)]
pub struct TransferView {
    pub id: String,
    pub direction: Direction,
    pub peer_id: String,
    pub peer_name: String,
    pub peer_dev: DevType,
    /// connecting | waiting | transferring
    pub status: String,
    pub sas: Option<String>,
    pub bytes_done: u64,
    pub bytes_total: u64,
    pub files_done: usize,
    pub files_total: usize,
    pub current_file: String,
    pub speed_bps: f64,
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
}

struct Inner {
    settings: Settings,
    peers: Vec<Peer>,
    manual: HashMap<String, Peer>,
    offers: HashMap<String, (OfferView, oneshot::Sender<Decision>)>,
    transfers: HashMap<String, TransferView>,
    history: Vec<HistoryItem>,
    /// Transfer ids the user already approved (so a resume of a paused transfer needs no new approval).
    approved: HashSet<String>,
    /// Sends: transfer id -> (paths, addr) for history/resume.
    send_meta: HashMap<String, (Vec<PathBuf>, String)>,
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
        });
        let history: Vec<HistoryItem> = read_json(&opts.data_dir.join("history.json")).unwrap_or_default();
        let local = Arc::new(RwLock::new(LocalInfo {
            name: settings.name.clone(),
            dev: DevType::Pc,
            receive_dir: settings.receive_dir.clone(),
            qr_token: nearbox_engine::crypto::random_hex(16),
        }));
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
                approved: HashSet::new(),
                send_meta: HashMap::new(),
            }),
            data_dir: opts.data_dir,
            ui,
            tx,
            receiver: Mutex::new(None),
            discovery: Mutex::new(None),
            tcp_port: opts.tcp_port,
            udp_port: opts.udp_port,
        });
        tokio::spawn(pump(app.clone(), rx));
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
            if let Some(t) = patch.get("theme").and_then(|v| v.as_str()) {
                if ["system", "light", "dark"].contains(&t) {
                    s.theme = t.into();
                }
            }
            let mut l = self.local.write().unwrap();
            l.name = s.name.clone();
            l.receive_dir = s.receive_dir.clone();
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
            "nearbox://pair?v=1&h={ip}&p={}&id={}&n={name}&t={}",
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
        };
        {
            let mut inner = self.inner.lock().unwrap();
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
        };
        let app = self.clone();
        tokio::spawn(async move {
            let local = app.local.read().unwrap().clone();
            let rep = sender::send(&app.identity, &local, req, Some(app.tx.clone()), control).await;
            app.controls.remove(&rep.transfer_id);
            let _ = app.tx.send(Event::Finished(rep));
        });
        Ok(tid)
    }

    /// Answer an incoming offer.
    pub fn respond(&self, transfer_id: &str, accept: bool, remember: bool) {
        let entry = self.inner.lock().unwrap().offers.remove(transfer_id);
        if let Some((view, tx)) = entry {
            if accept {
                let mut inner = self.inner.lock().unwrap();
                inner.approved.insert(transfer_id.to_string());
                if remember && !inner.settings.trusted.iter().any(|t| t.id == view.peer_id) {
                    inner.settings.trusted.push(TrustedDevice { id: view.peer_id.clone(), name: view.peer_name.clone(), dev: view.peer_dev });
                    let s = inner.settings.clone();
                    drop(inner);
                    self.save_settings(&s);
                }
            }
            let _ = tx.send(if accept { Decision::Accept } else { Decision::Decline });
        }
        self.push("offer");
    }

    pub fn cancel(&self, transfer_id: &str, pause: bool) -> bool {
        let ok = self.controls.cancel(transfer_id, pause);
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
            inner.manual.insert(id.clone(), Peer { id, name: host.clone(), dev: DevType::Android, ip: host, port });
        }
        self.push("devices");
        Ok(())
    }

    pub fn forget(&self, device_id: &str) {
        {
            let mut inner = self.inner.lock().unwrap();
            inner.settings.trusted.retain(|t| t.id != device_id);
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

    fn finish(&self, rep: TransferReport) {
        let mut inner = self.inner.lock().unwrap();
        let view = inner.transfers.remove(&rep.transfer_id);
        let meta = inner.send_meta.remove(&rep.transfer_id);
        inner.offers.remove(&rep.transfer_id);
        let (outcome, detail) = outcome_str(&rep.outcome);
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
        let resumable = rep.direction == Direction::Send && matches!(outcome.as_str(), "paused" | "failed" | "cancelled");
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
        };
        inner.history.retain(|h| h.id != item.id);
        inner.history.insert(0, item);
        inner.history.truncate(100);
        let h = inner.history.clone();
        drop(inner);
        self.save_history(&h);
        self.ui.emit("nb-finished", serde_json::to_value(&rep).unwrap_or(Value::Null));
        self.push("finished");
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
                let mut inner = app.inner.lock().unwrap();
                // Refresh names of trusted devices that renamed themselves.
                for p in &list {
                    if let Some(t) = inner.settings.trusted.iter_mut().find(|t| t.id == p.id) {
                        t.name = p.name.clone();
                    }
                    inner.manual.remove(&p.id);
                }
                inner.peers = list;
                drop(inner);
                app.push("devices");
            }
            Event::Offer(o) => {
                let (mode, trusted, resume) = {
                    let inner = app.inner.lock().unwrap();
                    (
                        inner.settings.receive_mode.clone(),
                        inner.settings.trusted.iter().any(|t| t.id == o.peer.id),
                        inner.approved.contains(&o.transfer_id),
                    )
                };
                if mode == ReceiveMode::Off || (mode == ReceiveMode::Trusted && !trusted) {
                    let _ = o.responder.send(Decision::Decline);
                    continue;
                }
                if resume {
                    // The user already approved this transfer before it was paused.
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
                };
                app.inner.lock().unwrap().offers.insert(o.transfer_id.clone(), (view, o.responder));
                app.ui.attention();
                app.push("offer");
            }
            Event::OfferWithdrawn { transfer_id } => {
                app.inner.lock().unwrap().offers.remove(&transfer_id);
                app.push("offer");
            }
            Event::Connected { transfer_id, peer, sas } => {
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
                app.inner.lock().unwrap().transfers.insert(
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
                    },
                );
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
        }
    }
}
pub use nearbox_engine::crypto::random_hex;
