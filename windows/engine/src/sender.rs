//! Sending side: TLS client, pairing, offer, streaming with resume.

use std::net::SocketAddr;
use std::time::Duration;

use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::mpsc;
use tokio_rustls::TlsConnector;

use crate::crypto::{eq_hex, random_bytes, sas_code, sha256_hex, Hasher};
use crate::error::{proto, Error, Result};
use crate::frame::{read_frame, read_msg, write_data, write_msg, Frame};
use crate::identity::Identity;
use crate::items::SendItem;
use crate::messages::{DoneFile, Msg, WireFile};
use crate::progress::Meter;
use crate::{
    tls, Control, DevType, Direction, Event, EventTx, FileResult, LocalInfo, Outcome, PeerInfo, TransferReport, CHUNK,
    PROTOCOL_VERSION,
};

pub struct SendRequest {
    pub addr: SocketAddr,
    /// Abort if the receiver is not this device (from discovery, QR or trust list).
    pub expected_id: Option<String>,
    /// Token from the receiver's QR code, if it was scanned.
    pub qr_token: Option<String>,
    pub transfer_id: String,
    pub files: Vec<SendItem>,
    pub empty_dirs: Vec<String>,
    pub text: Option<String>,
    pub sync: Option<String>,
    /// Send `text` as a chat message.
    pub chat: bool,
    /// Gesture sharing: the grab id. The files are copied early and the receiver keeps them hidden
    /// until `Controls::release` is called for this transfer (or deletes them on cancel).
    pub gesture: Option<String>,
}

/// Longest a gesture copy waits for a release after all data is sent. The app gives up much sooner.
const GESTURE_HOLD: Duration = Duration::from_secs(60);

pub fn new_transfer_id() -> String {
    hex::encode(random_bytes::<16>())
}

/// Runs a whole transfer and always returns a report (errors are folded into the outcome).
pub async fn send(identity: &Identity, local: &LocalInfo, req: SendRequest, tx: Option<EventTx>, control: Control) -> TransferReport {
    let total: u64 = req.files.iter().map(|f| f.size).sum();
    let mut meter = Meter::new(&req.transfer_id, Direction::Send, total, req.files.len(), tx.clone());
    let mut peer: Option<PeerInfo> = None;
    let r = run(identity, local, &req, tx.as_ref(), &control, &mut meter, &mut peer).await;
    meter.maybe_emit(true);
    let (outcome, files) = match r {
        Ok(files) => (if files.iter().all(|f| f.ok) { Outcome::Completed } else { Outcome::Partial }, files),
        Err(Error::Cancelled { pause }) => (if pause { Outcome::Paused } else { Outcome::Cancelled }, vec![]),
        Err(Error::Declined(r)) => (Outcome::Declined(r), vec![]),
        Err(Error::PeerCancelled(r)) => (if r == "pause" { Outcome::Paused } else { Outcome::Cancelled }, vec![]),
        Err(e) => (Outcome::Failed(e.to_string()), vec![]),
    };
    TransferReport {
        transfer_id: req.transfer_id.clone(),
        direction: Direction::Send,
        peer,
        outcome,
        files,
        bytes_total: total,
        bytes_transferred: meter.bytes_done,
        elapsed_ms: meter.elapsed_ms(),
        text: None,
    }
}

async fn hash_prefix(path: &std::path::Path, len: u64) -> Result<Hasher> {
    let mut f = tokio::fs::File::open(path).await?;
    let mut h = Hasher::new();
    let mut buf = vec![0u8; CHUNK];
    let mut left = len;
    while left > 0 {
        let want = (left as usize).min(buf.len());
        let n = f.read(&mut buf[..want]).await?;
        if n == 0 {
            return Err(Error::Protocol("file is shorter than expected".into()));
        }
        h.update(&buf[..n]);
        left -= n as u64;
    }
    Ok(h)
}

/// Fails fast if the user cancelled or the receiver sent a cancel.
fn check(
    control: &Control,
    peer_msgs: &mut mpsc::UnboundedReceiver<Result<Msg>>,
    early: &mut Option<Result<Msg>>,
    tx: Option<&EventTx>,
    transfer_id: &str,
) -> Result<()> {
    if control.token.is_cancelled() {
        return Err(Error::Cancelled { pause: control.is_pause() });
    }
    while early.is_none() {
        let Ok(m) = peer_msgs.try_recv() else { break };
        match m {
            Ok(Msg::Cancel { reason }) => return Err(Error::PeerCancelled(reason)),
            Ok(Msg::Claim) => claimed(tx, transfer_id),
            other => *early = Some(other),
        }
    }
    if let Some(Err(_)) = early {
        return Err(early.take().unwrap().unwrap_err());
    }
    Ok(())
}


fn claimed(tx: Option<&EventTx>, transfer_id: &str) {
    if let Some(tx) = tx {
        let _ = tx.send(Event::GestureClaim { transfer_id: transfer_id.to_string() });
    }
}

pub(crate) type ClientRd = tokio::io::ReadHalf<tokio_rustls::client::TlsStream<TcpStream>>;
pub(crate) type ClientWr = tokio::io::WriteHalf<tokio_rustls::client::TlsStream<TcpStream>>;

/// Connects, checks the receiver's identity and runs the pairing exchange. Returns the pairing code.
pub(crate) async fn connect_and_pair(
    identity: &Identity,
    local: &LocalInfo,
    addr: SocketAddr,
    expected_id: Option<&str>,
    qr_token: Option<&str>,
    control: &Control,
) -> Result<(ClientRd, ClientWr, PeerInfo, String)> {
    let tcp = tokio::select! {
        _ = control.token.cancelled() => return Err(Error::Cancelled { pause: control.is_pause() }),
        r = tokio::time::timeout(Duration::from_secs(10), TcpStream::connect(addr)) => match r {
            Err(_) => return Err(Error::Timeout("the other device to answer")),
            Ok(r) => r?,
        },
    };
    tcp.set_nodelay(true)?;
    let connector = TlsConnector::from(tls::client_config(identity)?);
    let tls_stream = tokio::time::timeout(Duration::from_secs(15), connector.connect(tls::server_name(), tcp))
        .await
        .map_err(|_| Error::Timeout("secure connection"))?
        .map_err(|e| Error::Tls(e.to_string()))?;
    let peer_id = tls::peer_id(tls_stream.get_ref().1.peer_certificates()).ok_or_else(|| Error::Tls("no peer certificate".into()))?;
    if let Some(exp) = expected_id {
        if !eq_hex(exp, &peer_id) {
            return Err(Error::WrongPeer { expected: exp.to_string(), got: peer_id });
        }
    }
    let (mut rd, mut wr) = tokio::io::split(tls_stream);

    // Pairing.
    let nonce_a_bytes = random_bytes::<32>();
    let nonce_a = hex::encode(nonce_a_bytes);
    write_msg(
        &mut wr,
        &Msg::Hello {
            v: PROTOCOL_VERSION,
            name: local.name.clone(),
            dev: local.dev.as_str().into(),
            commit: Some(sha256_hex(&nonce_a_bytes)),
            nonce: None,
            token: qr_token.map(|t| t.to_string()),
        },
    )
    .await?;
    let (peer_name, peer_dev, nonce_b) = match read_msg(&mut rd, 60, "hello").await? {
        Msg::Hello { v, name, dev, nonce: Some(n), .. } if v == PROTOCOL_VERSION => (name, dev, n),
        m => return proto(format!("expected hello, got {}", m.name())),
    };
    write_msg(&mut wr, &Msg::Reveal { nonce: nonce_a.clone() }).await?;
    let sas = sas_code(&identity.device_id, &peer_id, &nonce_a, &nonce_b).ok_or_else(|| Error::Protocol("bad nonce".into()))?;
    let peer = PeerInfo {
        id: peer_id.clone(),
        name: peer_name.chars().filter(|c| !c.is_control()).take(64).collect(),
        dev: DevType::parse(&peer_dev),
        addr: addr.ip().to_string(),
    };
    Ok((rd, wr, peer, sas))
}

async fn run(
    identity: &Identity,
    local: &LocalInfo,
    req: &SendRequest,
    tx: Option<&EventTx>,
    control: &Control,
    meter: &mut Meter,
    peer_out: &mut Option<PeerInfo>,
) -> Result<Vec<FileResult>> {
    let (mut rd, mut wr, peer, sas) = connect_and_pair(identity, local, req.addr, req.expected_id.as_deref(), req.qr_token.as_deref(), control).await?;
    *peer_out = Some(peer.clone());
    if let Some(tx) = tx {
        let _ = tx.send(Event::Connected { transfer_id: req.transfer_id.clone(), peer: peer.clone(), sas });
    }

    // Offer.
    write_msg(
        &mut wr,
        &Msg::Offer {
            id: req.transfer_id.clone(),
            files: req.files.iter().map(|f| WireFile { p: f.rel.clone(), s: f.size, m: f.mtime_ms }).collect(),
            dirs: req.empty_dirs.clone(),
            text: req.text.clone(),
            sync: req.sync.clone(),
            chat: req.chat,
            mirror: None,
            gesture: req.gesture.clone().map(|g| crate::messages::GestureOffer { g }),
        },
    )
    .await?;
    let answer = tokio::select! {
        _ = control.token.cancelled() => {
            let _ = write_msg(&mut wr, &Msg::Cancel { reason: "user".into() }).await;
            return Err(Error::Cancelled { pause: control.is_pause() });
        }
        m = read_msg(&mut rd, 135, "approval on the other device") => m?,
    };
    let accept = match answer {
        Msg::Accept { files } if files.len() == req.files.len() => files,
        Msg::Accept { .. } => return proto("accept does not match the offer"),
        Msg::Decline { reason } => return Err(Error::Declined(reason)),
        Msg::Cancel { reason } => return Err(Error::PeerCancelled(reason)),
        m => return proto(format!("expected accept, got {}", m.name())),
    };
    if let Some(tx) = tx {
        let _ = tx.send(Event::Accepted { transfer_id: req.transfer_id.clone() });
    }

    // Read the receiver's direction concurrently (cancel or final result).
    let (peer_tx, mut peer_msgs) = mpsc::unbounded_channel::<Result<Msg>>();
    let reader = tokio::spawn(async move {
        let mut none = [0u8; 0];
        loop {
            match read_frame(&mut rd, &mut none).await {
                Ok(Frame::Msg(m)) => {
                    let last = matches!(m, Msg::Done { .. } | Msg::Cancel { .. });
                    if peer_tx.send(Ok(m)).is_err() || last {
                        break;
                    }
                }
                Ok(Frame::Data(_) | Frame::Media(_)) => {
                    let _ = peer_tx.send(Err(Error::Protocol("unexpected data".into())));
                    break;
                }
                Err(e) => {
                    let _ = peer_tx.send(Err(e));
                    break;
                }
            }
        }
    });

    let mut early: Option<Result<Msg>> = None;
    let mut buf = vec![0u8; CHUNK];
    let gesture = req.gesture.is_some();
    let mut release_sent = !gesture;
    let tid = req.transfer_id.as_str();
    let result = async {
        for (i, item) in req.files.iter().enumerate() {
            check(control, &mut peer_msgs, &mut early, tx, tid)?;
            meter.current_file = item.rel.clone();
            let a = &accept[i];
            let mut offset = 0u64;
            let mut hasher = Hasher::new();
            if a.o > 0 && a.o <= item.size {
                if let Some(h) = &a.h {
                    if let Ok(pre) = hash_prefix(&item.path, a.o).await {
                        if eq_hex(&pre.clone().hex(), h) {
                            offset = a.o;
                            hasher = pre;
                        }
                    }
                }
            }
            stall(write_msg(&mut wr, &Msg::File { i, o: offset })).await?;
            meter.skip(offset);
            let mut left = item.size - offset;
            if left > 0 {
                let mut f = tokio::fs::File::open(&item.path).await?;
                if offset > 0 {
                    f.seek(std::io::SeekFrom::Start(offset)).await?;
                }
                while left > 0 {
                    let want = (left as usize).min(buf.len());
                    let n = f.read(&mut buf[..want]).await?;
                    if n == 0 {
                        return Err(Error::Protocol(format!("{} got shorter while sending", item.rel)));
                    }
                    hasher.update(&buf[..n]);
                    stall(write_data(&mut wr, &buf[..n])).await?;
                    left -= n as u64;
                    meter.add(n as u64);
                    check(control, &mut peer_msgs, &mut early, tx, tid)?;
                    if !release_sent && control.is_released() {
                        release_sent = true;
                        stall(write_msg(&mut wr, &Msg::Release)).await?;
                    }
                }
            }
            stall(write_msg(&mut wr, &Msg::End { i, h: hasher.hex() })).await?;
            meter.files_done += 1;
            meter.maybe_emit(true);
        }
        // Gesture sharing: everything is there but hidden; wait for the user to pick this device.
        if !release_sent {
            let deadline = tokio::time::Instant::now() + GESTURE_HOLD;
            let mut ping = tokio::time::interval_at(tokio::time::Instant::now() + Duration::from_secs(15), Duration::from_secs(15));
            while !control.is_released() {
                if let Some(m) = early.take() {
                    match m? {
                        Msg::Claim => claimed(tx, tid),
                        Msg::Cancel { reason } => return Err(Error::PeerCancelled(reason)),
                        m => return proto(format!("unexpected {} while holding", m.name())),
                    }
                    continue;
                }
                tokio::select! {
                    _ = control.token.cancelled() => return Err(Error::Cancelled { pause: control.is_pause() }),
                    _ = control.poke.notified() => {}
                    _ = ping.tick() => stall(write_msg(&mut wr, &Msg::Ping)).await?,
                    _ = tokio::time::sleep_until(deadline) => return Err(Error::Cancelled { pause: false }),
                    m = peer_msgs.recv() => match m {
                        None => return proto("connection closed while holding"),
                        Some(m) => early = Some(m),
                    },
                }
            }
            stall(write_msg(&mut wr, &Msg::Release)).await?;
        }
        stall(write_msg(&mut wr, &Msg::Fin)).await?;
        // Wait for the receiver's result.
        let done = loop {
            let m = match early.take() {
                Some(m) => m?,
                None => tokio::select! {
                    _ = control.token.cancelled() => return Err(Error::Cancelled { pause: control.is_pause() }),
                    m = tokio::time::timeout(Duration::from_secs(120), peer_msgs.recv()) => match m {
                        Err(_) => return Err(Error::Timeout("the other device to confirm")),
                        Ok(None) => return proto("connection closed before confirmation"),
                        Ok(Some(m)) => m?,
                    },
                },
            };
            // A late claim (palm shown just as we released) changes nothing.
            if !matches!(m, Msg::Claim) {
                break m;
            }
        };
        let files: Vec<DoneFile> = match done {
            Msg::Done { files } => files,
            Msg::Cancel { reason } => return Err(Error::PeerCancelled(reason)),
            m => return proto(format!("expected done, got {}", m.name())),
        };
        let mut out: Vec<FileResult> = req
            .files
            .iter()
            .map(|f| FileResult { path: f.rel.clone(), saved_as: None, size: f.size, ok: false, error: Some("missing".into()) })
            .collect();
        for d in files {
            if let Some(r) = out.get_mut(d.i) {
                r.ok = d.ok;
                r.saved_as = d.name;
                r.error = if d.ok { None } else { d.err.or(Some("failed".into())) };
            }
        }
        Ok(out)
    }
    .await;

    // A write error is often just the receiver hanging up after it cancelled:
    // look for its cancel message before calling it a failure.
    let result = match result {
        Err(e @ (Error::Io(_) | Error::Tls(_))) => {
            let mut mapped = Err(e);
            let deadline = tokio::time::Instant::now() + Duration::from_millis(1500);
            while let Ok(Some(m)) = tokio::time::timeout_at(deadline, peer_msgs.recv()).await {
                if let Ok(Msg::Cancel { reason }) = m {
                    mapped = Err(Error::PeerCancelled(reason));
                    break;
                }
            }
            mapped
        }
        r => r,
    };
    if let Err(Error::Cancelled { pause }) = &result {
        let reason = if *pause { "pause" } else { "user" };
        let _ = write_msg(&mut wr, &Msg::Cancel { reason: reason.into() }).await;
    }
    let _ = wr.shutdown().await;
    reader.abort();
    result
}

/// How long a single write may stay blocked. A receiver that stops reading (frozen app,
/// broken network path that keeps the connection open) must not hang the sender forever.
const WRITE_STALL: Duration = Duration::from_secs(45);

async fn stall<F: std::future::Future<Output = Result<()>>>(f: F) -> Result<()> {
    match tokio::time::timeout(WRITE_STALL, f).await {
        Ok(r) => r,
        Err(_) => Err(Error::Timeout("the other device to keep receiving")),
    }
}
