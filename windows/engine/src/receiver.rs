//! Receiving side: TLS server, pairing, approval, integrity-checked writes.

use std::collections::HashSet;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use tokio::io::{AsyncWriteExt, ReadHalf, WriteHalf};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{oneshot, Semaphore};
use tokio_rustls::server::TlsStream;
use tokio_rustls::TlsAcceptor;
use tokio_util::sync::CancellationToken;

use crate::crypto::{eq_hex, random_hex, sas_code, sha256_hex, Hasher};
use crate::error::{proto, Error, Result};
use crate::frame::{read_frame, read_msg, write_msg, Frame, MAX_DATA};
use crate::identity::Identity;
use crate::messages::{AcceptFile, DoneFile, Msg};
use crate::paths::sanitize;
use crate::progress::Meter;
use crate::store::{Existing, FsStore};
use crate::{
    tls, Control, Controls, Decision, DevType, Direction, Event, EventTx, FileResult, IncomingOffer, LocalInfo, OfferFile,
    Outcome, PeerInfo, Shared, TransferReport, PROTOCOL_VERSION,
};

pub const MAX_FILES: usize = 100_000;
pub const MAX_DIRS: usize = 10_000;
const APPROVAL_SECS: u64 = 120;
const MSG_SECS: u64 = 60;
const SPACE_MARGIN: u64 = 64 << 20;

pub struct Receiver {
    pub port: u16,
    shutdown: CancellationToken,
}

impl Receiver {
    pub fn stop(&self) {
        self.shutdown.cancel();
    }
}

impl Drop for Receiver {
    fn drop(&mut self) {
        self.shutdown.cancel();
    }
}

struct Ctx {
    identity: Arc<Identity>,
    local: Shared<LocalInfo>,
    tx: EventTx,
    controls: Controls,
    acceptor: TlsAcceptor,
    pending: Mutex<HashSet<String>>,
}

/// Starts listening. Uses `port`, or any free port if it is taken.
pub async fn start(identity: Arc<Identity>, local: Shared<LocalInfo>, tx: EventTx, controls: Controls, port: u16) -> Result<Receiver> {
    let listener = match TcpListener::bind(("0.0.0.0", port)).await {
        Ok(l) => l,
        Err(_) => TcpListener::bind(("0.0.0.0", 0)).await?,
    };
    let port = listener.local_addr()?.port();
    {
        let dir = local.read().unwrap().receive_dir.clone();
        if let Ok(store) = FsStore::new(&dir) {
            store.cleanup_old();
        }
    }
    let ctx = Arc::new(Ctx {
        acceptor: TlsAcceptor::from(tls::server_config(&identity)?),
        identity,
        local,
        tx,
        controls,
        pending: Mutex::new(HashSet::new()),
    });
    let shutdown = CancellationToken::new();
    let sd = shutdown.clone();
    let limit = Arc::new(Semaphore::new(16));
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
            let Ok(permit) = limit.clone().try_acquire_owned() else {
                drop(tcp); // too many connections at once
                continue;
            };
            let ctx = ctx.clone();
            let sd = sd.clone();
            tokio::spawn(async move {
                tokio::select! {
                    _ = sd.cancelled() => {}
                    _ = handle(ctx, tcp, addr) => {}
                }
                drop(permit);
            });
        }
    });
    Ok(Receiver { port, shutdown })
}

type Rd = ReadHalf<TlsStream<TcpStream>>;
type Wr = WriteHalf<TlsStream<TcpStream>>;

async fn handle(ctx: Arc<Ctx>, tcp: TcpStream, addr: SocketAddr) {
    let _ = tcp.set_nodelay(true);
    let tls = match tokio::time::timeout(Duration::from_secs(15), ctx.acceptor.accept(tcp)).await {
        Ok(Ok(t)) => t,
        _ => return,
    };
    let Some(peer_id) = tls::peer_id(tls.get_ref().1.peer_certificates()) else { return };
    let (mut rd, mut wr) = tokio::io::split(tls);
    let mut pending_key: Option<String> = None;
    let res = session(&ctx, &mut rd, &mut wr, &peer_id, addr, &mut pending_key).await;
    if let Some(k) = pending_key {
        ctx.pending.lock().unwrap().remove(&k);
    }
    if let Err(e) = &res {
        log::debug!("receive from {addr}: {e}");
    }
    let _ = wr.shutdown().await;
}

struct Pairing {
    peer: PeerInfo,
    sas: String,
    qr_verified: bool,
}

async fn pair(ctx: &Ctx, rd: &mut Rd, wr: &mut Wr, peer_id: &str, addr: SocketAddr) -> Result<Pairing> {
    let (name, dev, commit, token) = match read_msg(rd, MSG_SECS, "hello").await? {
        Msg::Hello { v, name, dev, commit: Some(c), token, .. } if v == PROTOCOL_VERSION => (name, dev, c, token),
        Msg::Hello { .. } => return proto("unsupported hello"),
        m => return proto(format!("expected hello, got {}", m.name())),
    };
    let (my_name, my_dev, qr_token) = {
        let l = ctx.local.read().unwrap();
        (l.name.clone(), l.dev, l.qr_token.clone())
    };
    let nonce_b = random_hex(32);
    write_msg(wr, &Msg::Hello { v: PROTOCOL_VERSION, name: my_name, dev: my_dev.as_str().into(), commit: None, nonce: Some(nonce_b.clone()), token: None })
        .await?;
    let nonce_a = match read_msg(rd, MSG_SECS, "reveal").await? {
        Msg::Reveal { nonce } => nonce,
        m => return proto(format!("expected reveal, got {}", m.name())),
    };
    let na_bytes = hex::decode(&nonce_a).map_err(|_| Error::Protocol("bad nonce".into()))?;
    if na_bytes.len() != 32 || !eq_hex(&sha256_hex(&na_bytes), &commit) {
        return proto("pairing commitment mismatch");
    }
    let sas = sas_code(peer_id, &ctx.identity.device_id, &nonce_a, &nonce_b).ok_or_else(|| Error::Protocol("bad ids".into()))?;
    let qr_verified = token.map(|t| !qr_token.is_empty() && eq_hex(&t, &qr_token)).unwrap_or(false);
    let name: String = name.chars().filter(|c| !c.is_control()).take(64).collect();
    Ok(Pairing {
        peer: PeerInfo { id: peer_id.to_string(), name, dev: DevType::parse(&dev), addr: addr.ip().to_string() },
        sas,
        qr_verified,
    })
}

async fn session(ctx: &Ctx, rd: &mut Rd, wr: &mut Wr, peer_id: &str, addr: SocketAddr, pending_key: &mut Option<String>) -> Result<()> {
    let pairing = pair(ctx, rd, wr, peer_id, addr).await?;
    let (transfer_id, wire_files, wire_dirs, text, sync, chat, mirror, gesture) = match read_msg(rd, MSG_SECS, "offer").await? {
        Msg::Offer { id, files, dirs, text, sync, chat, mirror, gesture } => (id, files, dirs, text, sync, chat, mirror, gesture),
        m => return proto(format!("expected offer, got {}", m.name())),
    };
    let decline = |reason: &str| Msg::Decline { reason: reason.to_string() };
    if let Some(m) = mirror {
        let valid = wire_files.is_empty()
            && wire_dirs.is_empty()
            && text.is_none()
            && sync.is_none()
            && !chat
            && gesture.is_none()
            && m.is_valid()
            && transfer_id.len() == 32
            && transfer_id.chars().all(|c| c.is_ascii_hexdigit());
        if !valid {
            write_msg(wr, &decline("invalid")).await?;
            return Ok(());
        }
        return mirror_session(ctx, rd, wr, peer_id, pairing, transfer_id, m, pending_key).await;
    }

    // Validate.
    let mut files = Vec::with_capacity(wire_files.len());
    let mut dirs = Vec::new();
    let mut valid = !wire_files.is_empty() || !wire_dirs.is_empty() || text.as_deref().is_some_and(|t| !t.is_empty());
    valid &= text.as_ref().map_or(true, |t| t.len() <= crate::MAX_TEXT);
    // A chat message is text only.
    valid &= !chat || (wire_files.is_empty() && wire_dirs.is_empty() && sync.is_none() && text.as_deref().is_some_and(|t| t.len() <= crate::MAX_CHAT));
    // A sync label is one safe folder name; every file must sit inside it.
    let sync = match sync {
        Some(label) => match sanitize(&label) {
            Some(l) if !l.contains('/') => Some(l),
            _ => {
                valid = false;
                None
            }
        },
        None => None,
    };
    // A gesture offer carries files only, and nothing is saved until the sender releases them.
    valid &= gesture.as_ref().map_or(true, |g| g.is_valid() && !wire_files.is_empty() && text.is_none() && sync.is_none() && !chat);
    let gesture = gesture.map(|g| g.g);
    valid &= wire_files.len() <= MAX_FILES && wire_dirs.len() <= MAX_DIRS;
    valid &= transfer_id.len() == 32 && transfer_id.chars().all(|c| c.is_ascii_hexdigit());
    if valid {
        for f in &wire_files {
            match sanitize(&f.p) {
                Some(p) if sync.as_ref().map_or(true, |l| p.starts_with(&format!("{l}/"))) => files.push((p, f.s, f.m)),
                Some(_) => {
                    valid = false;
                    break;
                }
                None => {
                    valid = false;
                    break;
                }
            }
        }
        for d in &wire_dirs {
            match sanitize(d) {
                Some(p) => dirs.push(p),
                None => {
                    valid = false;
                    break;
                }
            }
        }
    }
    let total: u64 = files.iter().map(|f| f.1).fold(0u64, |a, b| a.saturating_add(b));
    let report = |outcome: Outcome| TransferReport {
        transfer_id: transfer_id.clone(),
        direction: Direction::Receive,
        peer: Some(pairing.peer.clone()),
        outcome,
        files: vec![],
        bytes_total: total,
        bytes_transferred: 0,
        elapsed_ms: 0,
        text: None,
    };
    if !valid {
        write_msg(wr, &decline("invalid")).await?;
        let _ = ctx.tx.send(Event::Finished(report(Outcome::Declined("invalid".into()))));
        return Ok(());
    }

    // One pending offer per device.
    let fresh = ctx.pending.lock().unwrap().insert(peer_id.to_string());
    if !fresh {
        write_msg(wr, &decline("busy")).await?;
        return Ok(());
    }
    *pending_key = Some(peer_id.to_string());

    // The sender reconnected after its connection dropped, while our side of the old connection
    // hasn't noticed yet: end the old session (keeping its data) before looking at what we hold.
    if ctx.controls.take_over(&transfer_id, peer_id) {
        let t0 = tokio::time::Instant::now();
        while ctx.controls.contains(&transfer_id) && t0.elapsed() < Duration::from_secs(5) {
            tokio::time::sleep(Duration::from_millis(40)).await;
        }
    }

    let root = ctx.local.read().unwrap().receive_dir.clone();
    let store = FsStore::new(&root)?;
    let files2 = files.clone();
    let dirs2 = dirs.clone();
    let sender = peer_id.to_string();
    let tid = transfer_id.clone();
    let merge = sync.is_some();
    let (session, existing) = tokio::task::spawn_blocking(move || -> std::io::Result<_> {
        let s = store.session(&sender, &tid, &files2, &dirs2, merge)?;
        let ex = (0..s.len()).map(|i| s.existing(i).unwrap_or(Existing::None)).collect::<Vec<_>>();
        Ok((s, ex))
    })
    .await
    .map_err(|e| Error::Protocol(e.to_string()))??;
    let mut session = session;

    let have: Vec<u64> = existing
        .iter()
        .enumerate()
        .map(|(i, e)| match e {
            Existing::None => 0,
            Existing::Partial { len, .. } => *len,
            Existing::Done { .. } => files[i].1,
        })
        .collect();
    let have_total: u64 = have.iter().sum();
    let need = total - have_total;
    if let Some(free) = crate::space::available(&root) {
        if free < need.saturating_add(SPACE_MARGIN) {
            write_msg(wr, &decline("no_space")).await?;
            let _ = ctx.tx.send(Event::Finished(report(Outcome::Declined("no_space".into()))));
            return Ok(());
        }
    }

    // Ask the user.
    let (resp_tx, resp_rx) = oneshot::channel();
    let _ = ctx.tx.send(Event::Offer(IncomingOffer {
        transfer_id: transfer_id.clone(),
        peer: pairing.peer.clone(),
        sas: pairing.sas.clone(),
        qr_verified: pairing.qr_verified,
        files: files.iter().map(|f| OfferFile { path: f.0.clone(), size: f.1 }).collect(),
        empty_dirs: dirs.len(),
        total_bytes: total,
        already_have_bytes: have_total,
        text: text.clone(),
        sync: sync.clone(),
        chat,
        mirror: None,
        gesture: gesture.clone(),
        responder: resp_tx,
    }));
    let decision = tokio::select! {
        d = resp_rx => d.unwrap_or(Decision::Decline),
        r = read_msg(rd, APPROVAL_SECS + 10, "approval") => {
            // The sender cancelled or disconnected while waiting.
            let _ = ctx.tx.send(Event::OfferWithdrawn { transfer_id: transfer_id.clone() });
            return match r { Ok(_) => Ok(()), Err(e) => Err(e) };
        }
        _ = tokio::time::sleep(Duration::from_secs(APPROVAL_SECS)) => {
            let _ = ctx.tx.send(Event::OfferWithdrawn { transfer_id: transfer_id.clone() });
            write_msg(wr, &decline("timeout")).await?;
            return Ok(());
        }
    };
    if let Decision::Decline = decision {
        write_msg(wr, &decline("declined")).await?;
        let _ = ctx.tx.send(Event::Finished(report(Outcome::Declined("declined".into()))));
        return Ok(());
    }
    if let Some(k) = pending_key.take() {
        ctx.pending.lock().unwrap().remove(&k);
    }

    let accept_files: Vec<AcceptFile> = existing
        .iter()
        .enumerate()
        .map(|(i, e)| match e {
            Existing::None => AcceptFile { o: 0, h: None },
            Existing::Partial { hasher, .. } => AcceptFile { o: have[i], h: Some(hasher.clone().hex()) },
            Existing::Done { hash, .. } => AcceptFile { o: have[i], h: Some(hash.clone()) },
        })
        .collect();
    write_msg(wr, &Msg::Accept { files: accept_files }).await?;

    let control = ctx.controls.register_for(&transfer_id, peer_id);
    let _ = ctx.tx.send(Event::Started {
        transfer_id: transfer_id.clone(),
        peer: pairing.peer.clone(),
        direction: Direction::Receive,
        bytes_total: total,
        files_total: files.len(),
    });
    let mut meter = Meter::new(&transfer_id, Direction::Receive, total, files.len(), Some(ctx.tx.clone()));
    let held = gesture.is_some();
    let result = receive_data(rd, wr, &mut session, existing, &files, &control, &mut meter, held).await;
    if control.is_superseded() {
        // A newer connection carries on with this transfer; it reports the outcome.
        ctx.controls.remove_same(&transfer_id, &control);
        return Ok(());
    }

    let (outcome, results) = match result {
        Ok(results) => {
            let all_ok = results.iter().all(|r| r.ok);
            if all_ok {
                session.complete();
            }
            (if all_ok { Outcome::Completed } else { Outcome::Partial }, results)
        }
        Err(Error::Cancelled { pause }) => {
            if !pause {
                session.discard_all();
            }
            (if pause { Outcome::Paused } else { Outcome::Cancelled }, vec![])
        }
        Err(Error::PeerCancelled(r)) => {
            if r == "pause" {
                (Outcome::Paused, vec![])
            } else {
                session.discard_all();
                (Outcome::Cancelled, vec![])
            }
        }
        Err(e) => {
            // A held gesture file that never got released must not linger: it was never shared.
            if held {
                session.discard_all();
            }
            (Outcome::Failed(e.to_string()), vec![])
        }
    };
    // Same for a gesture copy that was paused: there is no resuming a grab.
    if held && matches!(outcome, Outcome::Paused) {
        session.discard_all();
    }
    meter.maybe_emit(true);
    let _ = ctx.tx.send(Event::Finished(TransferReport {
        transfer_id: transfer_id.clone(),
        direction: Direction::Receive,
        peer: Some(pairing.peer.clone()),
        outcome,
        files: results,
        bytes_total: total,
        bytes_transferred: meter.bytes_done,
        elapsed_ms: meter.elapsed_ms(),
        text,
    }));
    // Removed only after the report is queued, so a reconnecting sender that waits for this
    // session to end sees its events in order.
    ctx.controls.remove_same(&transfer_id, &control);
    Ok(())
}

/// A phone offered its screen: ask, then pass the stream to the viewer until it ends.
#[allow(clippy::too_many_arguments)]
async fn mirror_session(
    ctx: &Ctx,
    rd: &mut Rd,
    wr: &mut Wr,
    peer_id: &str,
    pairing: Pairing,
    transfer_id: String,
    offer: crate::messages::MirrorOffer,
    pending_key: &mut Option<String>,
) -> Result<()> {
    let decline = |reason: &str| Msg::Decline { reason: reason.to_string() };
    if !ctx.pending.lock().unwrap().insert(peer_id.to_string()) {
        write_msg(wr, &decline("busy")).await?;
        return Ok(());
    }
    *pending_key = Some(peer_id.to_string());
    let (resp_tx, resp_rx) = oneshot::channel();
    let _ = ctx.tx.send(Event::Offer(IncomingOffer {
        transfer_id: transfer_id.clone(),
        peer: pairing.peer.clone(),
        sas: pairing.sas.clone(),
        qr_verified: pairing.qr_verified,
        files: vec![],
        empty_dirs: 0,
        total_bytes: 0,
        already_have_bytes: 0,
        text: None,
        sync: None,
        chat: false,
        mirror: Some(offer.clone()),
        gesture: None,
        responder: resp_tx,
    }));
    let decision = tokio::select! {
        d = resp_rx => d.unwrap_or(Decision::Decline),
        r = read_msg(rd, APPROVAL_SECS + 10, "approval") => {
            let _ = ctx.tx.send(Event::OfferWithdrawn { transfer_id: transfer_id.clone() });
            return match r { Ok(_) => Ok(()), Err(e) => Err(e) };
        }
        _ = tokio::time::sleep(Duration::from_secs(APPROVAL_SECS)) => {
            let _ = ctx.tx.send(Event::OfferWithdrawn { transfer_id: transfer_id.clone() });
            write_msg(wr, &decline("timeout")).await?;
            return Ok(());
        }
    };
    if let Decision::Decline = decision {
        write_msg(wr, &decline("declined")).await?;
        return Ok(());
    }
    if let Some(k) = pending_key.take() {
        ctx.pending.lock().unwrap().remove(&k);
    }
    write_msg(wr, &Msg::Accept { files: vec![] }).await?;
    let control = ctx.controls.register_for(&transfer_id, peer_id);
    let hub = crate::mirror::hub();
    let info = serde_json::json!({ "w": offer.w, "h": offer.h, "audio": offer.audio, "rate": offer.rate, "ch": offer.ch, "name": pairing.peer.name });
    let publisher = hub.open(&transfer_id, &info);
    let _ = ctx.tx.send(Event::MirrorStarted { transfer_id: transfer_id.clone(), peer: pairing.peer.clone(), info: offer, url: hub.url(&transfer_id), view: hub.view_url(&transfer_id) });
    let t0 = std::time::Instant::now();
    let (tx, tid) = (ctx.tx.clone(), transfer_id.clone());
    let on_window = move |a: &str| {
        let _ = tx.send(Event::MirrorWindow { transfer_id: tid.clone(), action: a.to_string() });
    };
    let reason = match crate::mirror::receive(rd, wr, &control, &publisher, on_window).await {
        Ok(r) => r,
        Err(Error::Timeout(_)) | Err(Error::Io(_)) => "connection lost".into(),
        Err(e) => e.to_string(),
    };
    publisher.set_end(&reason);
    drop(publisher);
    ctx.controls.remove_same(&transfer_id, &control);
    let _ = ctx.tx.send(Event::MirrorEnded { transfer_id, peer: pairing.peer, reason, elapsed_ms: t0.elapsed().as_millis() as u64 });
    Ok(())
}

struct Current {
    i: usize,
    file: Option<tokio::fs::File>,
    hasher: Hasher,
    remaining: u64,
    /// Already complete from an earlier attempt: (saved name, hash).
    done: Option<(String, String)>,
}

async fn receive_data(
    rd: &mut Rd,
    wr: &mut Wr,
    session: &mut crate::store::Session,
    existing: Vec<Existing>,
    files: &[(String, u64, u64)],
    control: &Control,
    meter: &mut Meter,
    gesture: bool,
) -> Result<Vec<FileResult>> {
    let mut existing: Vec<Option<Existing>> = existing.into_iter().map(Some).collect();
    let mut results: Vec<Option<FileResult>> = vec![None; files.len()];
    let mut buf = vec![0u8; MAX_DATA];
    let mut cur: Option<Current> = None;
    // Gesture sharing: complete, checked files waiting for the sender's release (index, hash).
    let mut released = !gesture;
    let mut held: Vec<(usize, String)> = Vec::new();
    let mut claim_sent = false;
    loop {
        if gesture && !claim_sent && control.is_claimed() {
            claim_sent = true;
            write_msg(wr, &Msg::Claim).await?;
        }
        // The read is kept alive while we answer a claim, so no frame is ever cut in half.
        let frame = {
            let mut read = Box::pin(tokio::time::timeout(Duration::from_secs(MSG_SECS), read_frame(rd, &mut buf)));
            loop {
                tokio::select! {
                    _ = control.poke.notified(), if gesture && !claim_sent => {
                        if control.is_claimed() {
                            claim_sent = true;
                            write_msg(wr, &Msg::Claim).await?;
                        }
                    }
                    _ = control.token.cancelled() => break None,
                    f = &mut read => break Some(match f {
                        Err(_) => Err(Error::Timeout("data")),
                        Ok(r) => r,
                    }),
                }
            }
        };
        let Some(frame) = frame else {
            let pause = control.is_pause();
            if let Some(c) = cur.as_mut() {
                if let Some(f) = c.file.as_mut() {
                    let _ = f.flush().await;
                }
            }
            if control.is_superseded() {
                // This connection is dead; a new one takes over. Nothing to tell anyone.
                return Err(Error::Cancelled { pause: true });
            }
            let _ = write_msg(wr, &Msg::Cancel { reason: if pause { "pause".into() } else { "user".into() } }).await;
            // Keep reading briefly so the sender sees our cancel before the connection closes
            // (closing with unread data makes some systems, notably Windows, reset the connection
            // and drop the cancel message).
            let deadline = tokio::time::Instant::now() + Duration::from_secs(2);
            while let Ok(Ok(_)) = tokio::time::timeout_at(deadline, read_frame(rd, &mut buf)).await {}
            return Err(Error::Cancelled { pause });
        };
        let frame = match frame {
            Ok(f) => f,
            Err(e) => {
                if let Some(c) = cur.as_mut() {
                    if let Some(f) = c.file.as_mut() {
                        let _ = f.flush().await;
                    }
                }
                return Err(e);
            }
        };
        match frame {
            Frame::Data(n) => {
                let Some(c) = cur.as_mut() else { return proto("data outside a file") };
                if n as u64 > c.remaining || c.file.is_none() {
                    return proto("more data than the file size");
                }
                c.file.as_mut().unwrap().write_all(&buf[..n]).await?;
                c.hasher.update(&buf[..n]);
                c.remaining -= n as u64;
                meter.add(n as u64);
            }
            Frame::Msg(Msg::File { i, o }) => {
                if cur.is_some() || i >= files.len() || results[i].is_some() {
                    return proto("unexpected file header");
                }
                let size = files[i].1;
                if o > size {
                    return proto("offset beyond file size");
                }
                meter.current_file = files[i].0.clone();
                let ex = existing[i].take().unwrap_or(Existing::None);
                let c = match ex {
                    Existing::Done { name, hash } if o == size => {
                        meter.skip(size);
                        Current { i, file: None, hasher: Hasher::new(), remaining: 0, done: Some((name, hash)) }
                    }
                    Existing::Partial { len, hasher } if o == len && o > 0 => {
                        meter.skip(o);
                        let file = session.open(i, o).await?;
                        Current { i, file: Some(file), hasher, remaining: size - o, done: None }
                    }
                    _ if o == 0 => {
                        let file = session.open(i, 0).await?;
                        Current { i, file: Some(file), hasher: Hasher::new(), remaining: size, done: None }
                    }
                    _ => return proto("offset does not match what we hold"),
                };
                cur = Some(c);
                meter.maybe_emit(true);
            }
            Frame::Msg(Msg::End { i, h }) => {
                let Some(mut c) = cur.take() else { return proto("end without file") };
                if c.i != i || c.remaining != 0 {
                    return proto("file ended early");
                }
                let size = files[i].1;
                let res = if let Some((name, hash)) = c.done.take() {
                    if eq_hex(&hash, &h) {
                        FileResult { path: files[i].0.clone(), saved_as: Some(name), size, ok: true, error: None }
                    } else {
                        FileResult { path: files[i].0.clone(), saved_as: None, size, ok: false, error: Some("hash_mismatch".into()) }
                    }
                } else {
                    let mut f = c.file.take().unwrap();
                    f.flush().await?;
                    drop(f);
                    let got = c.hasher.hex();
                    if eq_hex(&got, &h) && !released {
                        // Checked, but stays hidden in the staging folder until released.
                        held.push((i, got));
                        FileResult { path: files[i].0.clone(), saved_as: None, size, ok: true, error: None }
                    } else if eq_hex(&got, &h) {
                        let name = {
                            // finalize does blocking filesystem work; it is short.
                            session.finalize(i, &got)
                        };
                        match name {
                            Ok(n) => FileResult { path: files[i].0.clone(), saved_as: Some(n), size, ok: true, error: None },
                            Err(e) => FileResult {
                                path: files[i].0.clone(),
                                saved_as: None,
                                size,
                                ok: false,
                                error: Some(format!("save_failed: {e}")),
                            },
                        }
                    } else {
                        session.discard(i);
                        FileResult { path: files[i].0.clone(), saved_as: None, size, ok: false, error: Some("hash_mismatch".into()) }
                    }
                };
                results[i] = Some(res);
                meter.files_done += 1;
                meter.maybe_emit(true);
            }
            Frame::Msg(Msg::Release) if gesture && !released => {
                released = true;
                for (i, hash) in std::mem::take(&mut held) {
                    let size = files[i].1;
                    results[i] = Some(match session.finalize(i, &hash) {
                        Ok(n) => FileResult { path: files[i].0.clone(), saved_as: Some(n), size, ok: true, error: None },
                        Err(e) => FileResult { path: files[i].0.clone(), saved_as: None, size, ok: false, error: Some(format!("save_failed: {e}")) },
                    });
                }
            }
            Frame::Msg(Msg::Ping) if gesture => {}
            Frame::Msg(Msg::Fin) => {
                if !released {
                    return proto("finished before the file was released");
                }
                if cur.is_some() || results.iter().any(|r| r.is_none()) {
                    return proto("finished before all files were sent");
                }
                let _ = session.create_dirs();
                let results: Vec<FileResult> = results.into_iter().map(|r| r.unwrap()).collect();
                let done: Vec<DoneFile> = results
                    .iter()
                    .enumerate()
                    .map(|(i, r)| DoneFile { i, ok: r.ok, name: r.saved_as.clone(), err: r.error.clone() })
                    .collect();
                write_msg(wr, &Msg::Done { files: done }).await?;
                return Ok(results);
            }
            Frame::Msg(Msg::Cancel { reason }) => {
                if let Some(c) = cur.as_mut() {
                    if let Some(f) = c.file.as_mut() {
                        let _ = f.flush().await;
                    }
                }
                return Err(Error::PeerCancelled(reason));
            }
            Frame::Msg(m) => return proto(format!("unexpected {}", m.name())),
            Frame::Media(_) => return proto("unexpected media frame"),
        }
    }
}
