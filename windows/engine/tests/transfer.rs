//! End-to-end tests over real TCP + TLS on loopback.

use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, RwLock};
use std::time::Duration;

use nearbox_engine::identity::Identity;
use nearbox_engine::{
    crypto, items, receiver, sender, Control, Controls, Decision, DevType, Event, LocalInfo, Outcome, TransferReport,
};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::mpsc;

#[derive(Clone, Copy, PartialEq)]
enum Policy {
    Accept,
    Decline,
    /// Accept, then cancel (pause = true keeps partial data) after N bytes.
    StopAfter(u64, bool),
}

struct Rx {
    addr: SocketAddr,
    id: String,
    dir: PathBuf,
    reports: mpsc::UnboundedReceiver<TransferReport>,
    sas: Arc<std::sync::Mutex<Vec<String>>>,
    policy: Arc<std::sync::Mutex<Policy>>,
    _r: receiver::Receiver,
    _tmp: Option<tempfile::TempDir>,
}

async fn start_rx(policy: Policy) -> Rx {
    let tmp = tempfile::tempdir().unwrap();
    let dir = tmp.path().join("inbox");
    let mut rx = start_rx_in(&dir, policy).await;
    rx._tmp = Some(tmp);
    rx
}

async fn start_rx_in(dir: &Path, policy: Policy) -> Rx {
    let id = Arc::new(Identity::generate().unwrap());
    let local = Arc::new(RwLock::new(LocalInfo {
        name: "Test PC".into(),
        dev: DevType::Pc,
        receive_dir: dir.to_path_buf(),
        qr_token: "00112233445566778899aabbccddeeff".into(),
        ..Default::default()
    }));
    let (tx, mut ev) = mpsc::unbounded_channel();
    let controls = Controls::default();
    let r = receiver::start(id.clone(), local, tx, controls.clone(), 0).await.unwrap();
    let (rep_tx, reports) = mpsc::unbounded_channel();
    let sas = Arc::new(std::sync::Mutex::new(Vec::new()));
    let policy = Arc::new(std::sync::Mutex::new(policy));
    let (sas2, policy2) = (sas.clone(), policy.clone());
    tokio::spawn(async move {
        while let Some(e) = ev.recv().await {
            match e {
                Event::Offer(o) => {
                    sas2.lock().unwrap().push(o.sas.clone());
                    let d = if *policy2.lock().unwrap() == Policy::Decline { Decision::Decline } else { Decision::Accept };
                    let _ = o.responder.send(d);
                }
                Event::Progress(p) => {
                    if let Policy::StopAfter(n, pause) = *policy2.lock().unwrap() {
                        if p.bytes_done >= n {
                            controls.cancel(&p.transfer_id, pause);
                        }
                    }
                }
                Event::Finished(rep) => {
                    let _ = rep_tx.send(rep);
                }
                _ => {}
            }
        }
    });
    Rx { addr: format!("127.0.0.1:{}", r.port).parse().unwrap(), id: id.device_id.clone(), dir: dir.to_path_buf(), reports, sas, policy, _r: r, _tmp: None }
}

struct Tx {
    id: Identity,
    local: LocalInfo,
}

fn tx() -> Tx {
    Tx {
        id: Identity::generate().unwrap(),
        local: LocalInfo { name: "Test Phone".into(), dev: DevType::Android, receive_dir: PathBuf::new(), qr_token: String::new(), ..Default::default() },
    }
}

async fn send_paths(t: &Tx, addr: SocketAddr, paths: &[PathBuf], tid: Option<String>, expected: Option<String>) -> (TransferReport, Vec<String>) {
    let sel = items::collect(paths).unwrap();
    let req = sender::SendRequest {
        addr,
        expected_id: expected,
        qr_token: None,
        transfer_id: tid.unwrap_or_else(sender::new_transfer_id),
        files: sel.files,
        empty_dirs: sel.empty_dirs,
        text: None,
        sync: None,
        chat: false,
        gesture: None,
    };
    let (etx, mut erx) = mpsc::unbounded_channel();
    // A hung transfer must fail the test with a clear message, not stall CI.
    let rep = tokio::time::timeout(Duration::from_secs(150), sender::send(&t.id, &t.local, req, Some(etx), Control::new()))
        .await
        .expect("sender did not finish within 150 s");
    let mut sas = Vec::new();
    while let Ok(e) = erx.try_recv() {
        if let Event::Connected { sas: s, .. } = e {
            sas.push(s);
        }
    }
    (rep, sas)
}

async fn next_report(rx: &mut Rx) -> TransferReport {
    tokio::time::timeout(Duration::from_secs(60), rx.reports.recv()).await.expect("receiver report").unwrap()
}

fn write_random(p: &Path, size: usize, seed: u8) {
    std::fs::create_dir_all(p.parent().unwrap()).unwrap();
    let mut data = vec![0u8; size];
    let mut x: u32 = 0x9e3779b9 ^ seed as u32;
    for b in data.iter_mut() {
        x ^= x << 13;
        x ^= x >> 17;
        x ^= x << 5;
        *b = x as u8;
    }
    std::fs::write(p, data).unwrap();
}

fn hash_file(p: &Path) -> String {
    crypto::sha256_hex(&std::fs::read(p).unwrap())
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn files_and_folders_arrive_intact() {
    let mut rx = start_rx(Policy::Accept).await;
    let src = tempfile::tempdir().unwrap();
    let s = src.path();
    write_random(&s.join("photo.jpg"), 300_000, 1);
    write_random(&s.join("Trip/day 1/a.bin"), 2_500_000, 2);
    write_random(&s.join("Trip/day 2/b.bin"), 1, 3);
    std::fs::write(s.join("Trip/empty.txt"), b"").unwrap();
    std::fs::create_dir_all(s.join("Trip/nothing here")).unwrap();
    let t = tx();
    let (rep, sender_sas) = send_paths(&t, rx.addr, &[s.join("photo.jpg"), s.join("Trip")], None, Some(rx.id.clone())).await;
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    let rrep = next_report(&mut rx).await;
    assert!(matches!(rrep.outcome, Outcome::Completed));
    for rel in ["photo.jpg", "Trip/day 1/a.bin", "Trip/day 2/b.bin", "Trip/empty.txt"] {
        assert_eq!(hash_file(&s.join(rel)), hash_file(&rx.dir.join(rel)), "{rel}");
    }
    assert!(rx.dir.join("Trip/nothing here").is_dir());
    // Both screens show the same pairing code.
    assert_eq!(sender_sas, *rx.sas.lock().unwrap());
    assert_eq!(sender_sas[0].len(), 6);
    // Staging is empty afterwards.
    let left: Vec<_> = std::fs::read_dir(rx.dir.join(".nearbox-parts")).unwrap().collect();
    assert!(left.is_empty(), "staging not clean: {left:?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn never_overwrites() {
    let mut rx = start_rx(Policy::Accept).await;
    let src = tempfile::tempdir().unwrap();
    let s = src.path();
    write_random(&s.join("photo.jpg"), 1000, 1);
    write_random(&s.join("Trip/a.jpg"), 1000, 2);
    let t = tx();
    for _ in 0..3 {
        let (rep, _) = send_paths(&t, rx.addr, &[s.join("photo.jpg"), s.join("Trip")], None, None).await;
        assert!(matches!(rep.outcome, Outcome::Completed));
        next_report(&mut rx).await;
    }
    for n in ["photo.jpg", "photo (1).jpg", "photo (2).jpg", "Trip/a.jpg", "Trip (1)/a.jpg", "Trip (2)/a.jpg"] {
        assert!(rx.dir.join(n).is_file(), "missing {n}");
    }
    // The sender is told the saved names.
    let (rep, _) = send_paths(&t, rx.addr, &[s.join("photo.jpg")], None, None).await;
    assert_eq!(rep.files[0].saved_as.as_deref(), Some("photo (3).jpg"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn decline_writes_nothing() {
    let mut rx = start_rx(Policy::Decline).await;
    let src = tempfile::tempdir().unwrap();
    write_random(&src.path().join("x.bin"), 5000, 1);
    let (rep, _) = send_paths(&tx(), rx.addr, &[src.path().join("x.bin")], None, None).await;
    assert!(matches!(rep.outcome, Outcome::Declined(ref r) if r == "declined"), "{:?}", rep.outcome);
    next_report(&mut rx).await;
    assert!(!rx.dir.join("x.bin").exists());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn wrong_device_is_refused() {
    let rx = start_rx(Policy::Accept).await;
    let src = tempfile::tempdir().unwrap();
    write_random(&src.path().join("x.bin"), 10, 1);
    let impostor_expected = "ab".repeat(32);
    let (rep, _) = send_paths(&tx(), rx.addr, &[src.path().join("x.bin")], None, Some(impostor_expected)).await;
    assert!(matches!(rep.outcome, Outcome::Failed(_)), "{:?}", rep.outcome);
    assert!(rx.sas.lock().unwrap().is_empty(), "no offer may reach the receiver");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn receiver_cancel_deletes_partials() {
    let mut rx = start_rx(Policy::StopAfter(3 << 20, false)).await;
    let slow = slow_proxy(rx.addr, 20 << 20).await;
    let src = tempfile::tempdir().unwrap();
    write_random(&src.path().join("big.bin"), 20 << 20, 7);
    let (rep, _) = send_paths(&tx(), slow, &[src.path().join("big.bin")], None, None).await;
    assert!(matches!(rep.outcome, Outcome::Cancelled), "{:?}", rep.outcome);
    let rrep = next_report(&mut rx).await;
    assert!(matches!(rrep.outcome, Outcome::Cancelled));
    assert!(!rx.dir.join("big.bin").exists());
    assert_eq!(std::fs::read_dir(rx.dir.join(".nearbox-parts")).unwrap().count(), 0);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn pause_then_resume_sends_only_the_rest() {
    let mut rx = start_rx(Policy::StopAfter(6 << 20, true)).await;
    let slow = slow_proxy(rx.addr, 20 << 20).await;
    let src = tempfile::tempdir().unwrap();
    let s = src.path();
    write_random(&s.join("Album/first.bin"), 2 << 20, 1);
    write_random(&s.join("Album/second.bin"), 16 << 20, 2);
    let t = tx();
    let tid = sender::new_transfer_id();
    let (rep, _) = send_paths(&t, slow, &[s.join("Album")], Some(tid.clone()), None).await;
    assert!(matches!(rep.outcome, Outcome::Paused), "{:?}", rep.outcome);
    assert!(matches!(next_report(&mut rx).await.outcome, Outcome::Paused));
    *rx.policy.lock().unwrap() = Policy::Accept;
    let (rep2, _) = send_paths(&t, rx.addr, &[s.join("Album")], Some(tid), None).await;
    assert!(matches!(rep2.outcome, Outcome::Completed), "{:?}", rep2.outcome);
    assert!(rep2.bytes_transferred < (18 << 20) - (3 << 20), "resent too much: {}", rep2.bytes_transferred);
    next_report(&mut rx).await;
    assert_eq!(hash_file(&s.join("Album/first.bin")), hash_file(&rx.dir.join("Album/first.bin")));
    assert_eq!(hash_file(&s.join("Album/second.bin")), hash_file(&rx.dir.join("Album/second.bin")));
    // The finished first file was not duplicated by the resend.
    assert!(!rx.dir.join("Album/first (1).bin").exists());
    assert!(!rx.dir.join("Album (1)").exists());
}

/// A proxy that forwards to `target` and drops the first connection after `cut` bytes.
async fn cutting_proxy(target: SocketAddr, cut: u64, flip_instead: bool) -> SocketAddr {
    proxy(target, Some(cut), flip_instead, None).await
}

/// Throttled pass-through proxy (bytes per second), so cancel tests are deterministic.
async fn slow_proxy(target: SocketAddr, rate: u64) -> SocketAddr {
    proxy(target, None, false, Some(rate)).await
}

async fn proxy(target: SocketAddr, cut: Option<u64>, flip_instead: bool, rate: Option<u64>) -> SocketAddr {
    let cut = cut.unwrap_or(u64::MAX);
    let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = l.local_addr().unwrap();
    tokio::spawn(async move {
        let mut first = true;
        loop {
            let Ok((c, _)) = l.accept().await else { return };
            let fault = first;
            first = false;
            tokio::spawn(async move {
                let s = TcpStream::connect(target).await.unwrap();
                let (mut cr, mut cw) = c.into_split();
                let (mut sr, mut sw) = s.into_split();
                let up = tokio::spawn(async move {
                    let mut buf = vec![0u8; 65536];
                    let mut total = 0u64;
                    let t0 = std::time::Instant::now();
                    loop {
                        if let Some(r) = rate {
                            let due = Duration::from_secs_f64(total as f64 / r as f64);
                            if due > t0.elapsed() {
                                tokio::time::sleep(due - t0.elapsed()).await;
                            }
                        }
                        let n = match cr.read(&mut buf).await {
                            Ok(0) | Err(_) => break,
                            Ok(n) => n,
                        };
                        if fault && total < cut && total + n as u64 >= cut {
                            if flip_instead {
                                let k = (cut - total) as usize;
                                buf[k] ^= 0xff;
                                let _ = sw.write_all(&buf[..n]).await;
                                total += n as u64;
                                continue;
                            }
                            let _ = sw.write_all(&buf[..(cut - total) as usize]).await;
                            break;
                        }
                        total += n as u64;
                        if sw.write_all(&buf[..n]).await.is_err() {
                            break;
                        }
                    }
                    let _ = sw.shutdown().await;
                });
                let _ = tokio::io::copy(&mut sr, &mut cw).await;
                up.abort();
            });
        }
    });
    addr
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn dropped_connection_resumes() {
    let mut rx = start_rx(Policy::Accept).await;
    let proxy = cutting_proxy(rx.addr, 9 << 20, false).await;
    let src = tempfile::tempdir().unwrap();
    write_random(&src.path().join("video.mp4"), 24 << 20, 9);
    let t = tx();
    let tid = sender::new_transfer_id();
    let (rep, _) = send_paths(&t, proxy, &[src.path().join("video.mp4")], Some(tid.clone()), None).await;
    assert!(matches!(rep.outcome, Outcome::Failed(_)), "{:?}", rep.outcome);
    assert!(matches!(next_report(&mut rx).await.outcome, Outcome::Failed(_)));
    assert!(!rx.dir.join("video.mp4").exists(), "an incomplete file must not appear");
    // Retry (a new transfer id works too: partial data is keyed by file, not by transfer).
    let (rep2, _) = send_paths(&t, proxy, &[src.path().join("video.mp4")], None, None).await;
    assert!(matches!(rep2.outcome, Outcome::Completed), "{:?}", rep2.outcome);
    assert!(rep2.bytes_transferred < 17 << 20, "resent {} bytes", rep2.bytes_transferred);
    next_report(&mut rx).await;
    assert_eq!(hash_file(&src.path().join("video.mp4")), hash_file(&rx.dir.join("video.mp4")));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn corrupted_bytes_never_reach_disk() {
    let mut rx = start_rx(Policy::Accept).await;
    let proxy = cutting_proxy(rx.addr, 5 << 20, true).await;
    let src = tempfile::tempdir().unwrap();
    write_random(&src.path().join("doc.pdf"), 12 << 20, 4);
    let (rep, _) = send_paths(&tx(), proxy, &[src.path().join("doc.pdf")], None, None).await;
    assert!(!matches!(rep.outcome, Outcome::Completed), "TLS must reject tampering");
    next_report(&mut rx).await;
    assert!(!rx.dir.join("doc.pdf").exists());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn many_small_files() {
    let mut rx = start_rx(Policy::Accept).await;
    let src = tempfile::tempdir().unwrap();
    let root = src.path().join("Many");
    for i in 0..2000 {
        let p = root.join(format!("d{}/e{}/f{i}.txt", i % 10, i % 7));
        std::fs::create_dir_all(p.parent().unwrap()).unwrap();
        std::fs::write(&p, format!("file {i}")).unwrap();
    }
    let (rep, _) = send_paths(&tx(), rx.addr, &[root.clone()], None, None).await;
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    assert_eq!(rep.files.len(), 2000);
    next_report(&mut rx).await;
    for i in (0..2000).step_by(97) {
        let rel = format!("Many/d{}/e{}/f{i}.txt", i % 10, i % 7);
        assert_eq!(std::fs::read_to_string(rx.dir.join(&rel)).unwrap(), format!("file {i}"));
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn malicious_paths_are_rejected() {
    use nearbox_engine::frame::{read_msg, write_msg};
    use nearbox_engine::messages::{Msg, WireFile};
    let rx = start_rx(Policy::Accept).await;
    let outside = rx.dir.parent().unwrap().to_path_buf();
    for evil in ["../evil.txt", "a/../../evil.txt", "/etc/evil.txt", "C:\\evil.txt", "..\\evil.txt"] {
        let id = Identity::generate().unwrap();
        let cfg = nearbox_engine::tls::client_config(&id).unwrap();
        let tcp = TcpStream::connect(rx.addr).await.unwrap();
        let tls = tokio_rustls::TlsConnector::from(cfg).connect(nearbox_engine::tls::server_name(), tcp).await.unwrap();
        let (mut rd, mut wr) = tokio::io::split(tls);
        let na = crypto::random_bytes::<32>();
        write_msg(&mut wr, &Msg::Hello { v: 1, name: "evil".into(), dev: "pc".into(), commit: Some(crypto::sha256_hex(&na)), nonce: None, token: None }).await.unwrap();
        let _ = read_msg(&mut rd, 5, "hello").await.unwrap();
        write_msg(&mut wr, &Msg::Reveal { nonce: hex::encode(na) }).await.unwrap();
        write_msg(&mut wr, &Msg::Offer { id: "0".repeat(32), files: vec![WireFile { p: evil.into(), s: 4, m: 0 }], dirs: vec![], text: None, sync: None, chat: false, mirror: None, gesture: None }).await.unwrap();
        match read_msg(&mut rd, 5, "answer").await.unwrap() {
            Msg::Decline { reason } => assert_eq!(reason, "invalid", "{evil}"),
            m => panic!("{evil}: expected decline, got {}", m.name()),
        }
    }
    assert!(!outside.join("evil.txt").exists());
    assert!(rx.sas.lock().unwrap().is_empty(), "the user must never be asked about an invalid offer");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn bad_commitment_is_refused() {
    use nearbox_engine::frame::{read_msg, write_msg};
    use nearbox_engine::messages::Msg;
    let rx = start_rx(Policy::Accept).await;
    let id = Identity::generate().unwrap();
    let tcp = TcpStream::connect(rx.addr).await.unwrap();
    let tls = tokio_rustls::TlsConnector::from(nearbox_engine::tls::client_config(&id).unwrap())
        .connect(nearbox_engine::tls::server_name(), tcp)
        .await
        .unwrap();
    let (mut rd, mut wr) = tokio::io::split(tls);
    write_msg(&mut wr, &Msg::Hello { v: 1, name: "mitm".into(), dev: "pc".into(), commit: Some("00".repeat(32)), nonce: None, token: None }).await.unwrap();
    let _ = read_msg(&mut rd, 5, "hello").await.unwrap();
    write_msg(&mut wr, &Msg::Reveal { nonce: "11".repeat(32) }).await.unwrap();
    let r = read_msg(&mut rd, 5, "anything").await;
    assert!(r.is_err(), "receiver must hang up on a broken commitment");
}

/// Run with: cargo test --release -- --ignored big_file --nocapture
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore]
async fn big_file_1gb() {
    let mut rx = start_rx(Policy::Accept).await;
    let src = tempfile::tempdir().unwrap();
    let p = src.path().join("big.mkv");
    {
        use std::io::Write;
        let mut f = std::io::BufWriter::new(std::fs::File::create(&p).unwrap());
        let mut block = vec![0u8; 1 << 20];
        for i in 0..1024u32 {
            for (j, b) in block.iter_mut().enumerate() {
                *b = (j as u32).wrapping_mul(31).wrapping_add(i) as u8;
            }
            f.write_all(&block).unwrap();
        }
    }
    let start = std::time::Instant::now();
    let (rep, _) = send_paths(&tx(), rx.addr, &[p.clone()], None, None).await;
    let secs = start.elapsed().as_secs_f64();
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    next_report(&mut rx).await;
    println!("1 GiB in {secs:.2} s = {:.0} MB/s (loopback, TLS, hashing both sides)", 1073.741824 / secs);
    assert_eq!(hash_file(&p), hash_file(&rx.dir.join("big.mkv")));
}

async fn send_extra(t: &Tx, addr: SocketAddr, files: Vec<items::SendItem>, text: Option<String>, sync: Option<String>) -> TransferReport {
    let req = sender::SendRequest {
        addr,
        expected_id: None,
        qr_token: None,
        transfer_id: sender::new_transfer_id(),
        files,
        empty_dirs: vec![],
        text,
        sync,
        chat: false,
        gesture: None,
    };
    tokio::time::timeout(Duration::from_secs(150), sender::send(&t.id, &t.local, req, None, Control::new()))
        .await
        .expect("sender did not finish within 150 s")
}

fn item(path: &Path, rel: &str) -> items::SendItem {
    items::SendItem { rel: rel.into(), path: path.to_path_buf(), size: std::fs::metadata(path).unwrap().len(), mtime_ms: 1 }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn text_arrives_without_files() {
    let mut rx = start_rx(Policy::Accept).await;
    let t = tx();
    let text = "https://example.com/a?b=1\nsecond line ✓".to_string();
    let rep = send_extra(&t, rx.addr, vec![], Some(text.clone()), None).await;
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    let rrep = next_report(&mut rx).await;
    assert!(matches!(rrep.outcome, Outcome::Completed));
    assert_eq!(rrep.text.as_deref(), Some(text.as_str()));
    // Nothing was written apart from the (empty) staging folder.
    let names: Vec<_> = std::fs::read_dir(&rx.dir).map(|d| d.flatten().map(|e| e.file_name()).collect()).unwrap_or_default();
    assert!(names.iter().all(|n| n == ".nearbox-parts"), "{names:?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn empty_text_is_refused() {
    let mut rx = start_rx(Policy::Accept).await;
    let t = tx();
    let rep = send_extra(&t, rx.addr, vec![], Some(String::new()), None).await;
    assert!(matches!(rep.outcome, Outcome::Declined(ref r) if r == "invalid"), "{:?}", rep.outcome);
    let _ = next_report(&mut rx).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn sync_merges_into_one_folder() {
    let mut rx = start_rx(Policy::Accept).await;
    let src = tempfile::tempdir().unwrap();
    write_random(&src.path().join("a.jpg"), 50_000, 7);
    write_random(&src.path().join("b.jpg"), 60_000, 8);
    let t = tx();
    let rep = send_extra(&t, rx.addr, vec![item(&src.path().join("a.jpg"), "Camera/a.jpg")], None, Some("Camera".into())).await;
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    let _ = next_report(&mut rx).await;
    // A second sync adds to the same folder instead of making "Camera (1)".
    let rep = send_extra(&t, rx.addr, vec![item(&src.path().join("b.jpg"), "Camera/b.jpg")], None, Some("Camera".into())).await;
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    let rrep = next_report(&mut rx).await;
    assert_eq!(rrep.files[0].saved_as.as_deref(), Some("Camera/b.jpg"));
    assert_eq!(hash_file(&src.path().join("a.jpg")), hash_file(&rx.dir.join("Camera/a.jpg")));
    assert_eq!(hash_file(&src.path().join("b.jpg")), hash_file(&rx.dir.join("Camera/b.jpg")));
    assert!(!rx.dir.join("Camera (1)").exists());
    // A normal send of a folder with the same name still gets its own folder.
    std::fs::create_dir_all(src.path().join("Camera")).unwrap();
    std::fs::copy(src.path().join("a.jpg"), src.path().join("Camera/a.jpg")).unwrap();
    let (rep, _) = send_paths(&t, rx.addr, &[src.path().join("Camera")], None, None).await;
    assert!(matches!(rep.outcome, Outcome::Completed));
    let _ = next_report(&mut rx).await;
    assert!(rx.dir.join("Camera (1)/a.jpg").exists());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn sync_refuses_files_outside_its_folder() {
    let mut rx = start_rx(Policy::Accept).await;
    let src = tempfile::tempdir().unwrap();
    write_random(&src.path().join("a.jpg"), 1000, 9);
    let t = tx();
    for (rel, label) in [("Other/a.jpg", "Camera"), ("a.jpg", "Camera"), ("Camera/a.jpg", "Camera/x"), ("../a.jpg", "..")] {
        let rep = send_extra(&t, rx.addr, vec![item(&src.path().join("a.jpg"), rel)], None, Some(label.into())).await;
        assert!(matches!(rep.outcome, Outcome::Declined(ref r) if r == "invalid"), "{rel} {label}: {:?}", rep.outcome);
        let _ = next_report(&mut rx).await;
    }
}

/// Forwards to `target`. On the first connection, after `cut` bytes it hangs up on the sender but
/// keeps the receiver's side open and silent, like Wi-Fi that dropped without the receiver noticing.
async fn half_dead_proxy(target: SocketAddr, cut: u64) -> SocketAddr {
    let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = l.local_addr().unwrap();
    tokio::spawn(async move {
        let mut first = true;
        loop {
            let Ok((c, _)) = l.accept().await else { return };
            let fault = first;
            first = false;
            tokio::spawn(async move {
                let s = TcpStream::connect(target).await.unwrap();
                let (mut cr, mut cw) = c.into_split();
                let (mut sr, mut sw) = s.into_split();
                if !fault {
                    let up = tokio::spawn(async move {
                        let _ = tokio::io::copy(&mut cr, &mut sw).await;
                        let _ = sw.shutdown().await;
                    });
                    let _ = tokio::io::copy(&mut sr, &mut cw).await;
                    up.abort();
                    return;
                }
                let down = tokio::spawn(async move {
                    let mut buf = vec![0u8; 65536];
                    while let Ok(n) = sr.read(&mut buf).await {
                        if n == 0 || cw.write_all(&buf[..n]).await.is_err() {
                            break;
                        }
                    }
                    (sr, cw)
                });
                let mut buf = vec![0u8; 65536];
                let mut total = 0u64;
                loop {
                    let n = match cr.read(&mut buf).await {
                        Ok(0) | Err(_) => break,
                        Ok(n) => n,
                    };
                    let take = (cut.saturating_sub(total) as usize).min(n);
                    let _ = sw.write_all(&buf[..take]).await;
                    total += take as u64;
                    if total >= cut {
                        break;
                    }
                }
                // Hang up on the sender; the receiver's side stays open and hears nothing more.
                down.abort();
                drop(cr);
                tokio::time::sleep(Duration::from_secs(120)).await;
                drop(sw);
            });
        }
    });
    addr
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn reconnect_takes_over_a_stale_session() {
    let mut rx = start_rx(Policy::Accept).await;
    let proxy = half_dead_proxy(rx.addr, 7 << 20).await;
    let src = tempfile::tempdir().unwrap();
    write_random(&src.path().join("movie.mkv"), 20 << 20, 21);
    let t = tx();
    let tid = sender::new_transfer_id();
    let (rep, _) = send_paths(&t, proxy, &[src.path().join("movie.mkv")], Some(tid.clone()), None).await;
    assert!(matches!(rep.outcome, Outcome::Failed(_)), "{:?}", rep.outcome);
    // Same transfer again while the receiver still holds the dead connection: it hands over
    // within seconds (not after the 60 s idle timeout) and only the missing part is sent.
    let t0 = std::time::Instant::now();
    let (rep2, _) = send_paths(&t, proxy, &[src.path().join("movie.mkv")], Some(tid.clone()), None).await;
    assert!(matches!(rep2.outcome, Outcome::Completed), "{:?}", rep2.outcome);
    assert!(t0.elapsed() < Duration::from_secs(20), "took {:?}", t0.elapsed());
    assert!(rep2.bytes_transferred < 15 << 20, "resent {} bytes", rep2.bytes_transferred);
    // The receiver reports one outcome for the transfer: the completed one.
    let r = next_report(&mut rx).await;
    assert!(matches!(r.outcome, Outcome::Completed), "{:?}", r.outcome);
    assert_eq!(r.transfer_id, tid);
    assert_eq!(hash_file(&src.path().join("movie.mkv")), hash_file(&rx.dir.join("movie.mkv")));
    assert!(tokio::time::timeout(Duration::from_secs(2), rx.reports.recv()).await.is_err(), "the stale session must not report");
}

/// 0.4.0: chat messages are text only and are flagged as chat.
#[tokio::test]
async fn chat_messages_are_text_only() {
    let tmp = tempfile::tempdir().unwrap();
    let id = Arc::new(Identity::generate().unwrap());
    let local = Arc::new(RwLock::new(LocalInfo {
        name: "Test PC".into(),
        receive_dir: tmp.path().to_path_buf(),
        qr_token: "00112233445566778899aabbccddeeff".into(),
        ..Default::default()
    }));
    let (etx, mut ev) = mpsc::unbounded_channel();
    let r = receiver::start(id.clone(), local, etx, Controls::default(), 0).await.unwrap();
    let flags = Arc::new(std::sync::Mutex::new(Vec::new()));
    let f2 = flags.clone();
    tokio::spawn(async move {
        while let Some(e) = ev.recv().await {
            if let Event::Offer(o) = e {
                f2.lock().unwrap().push((o.chat, o.text.clone()));
                let _ = o.responder.send(Decision::Accept);
            }
        }
    });
    let addr: SocketAddr = format!("127.0.0.1:{}", r.port).parse().unwrap();
    let t = tx();
    let mk = |text: Option<&str>, files: Vec<items::SendItem>, chat: bool, token: Option<String>| sender::SendRequest {
        addr,
        expected_id: Some(id.device_id.clone()),
        qr_token: token,
        transfer_id: sender::new_transfer_id(),
        files,
        empty_dirs: vec![],
        text: text.map(|s| s.to_string()),
        sync: None,
        chat,
        gesture: None,
    };
    let rep = sender::send(&t.id, &t.local, mk(Some("hi there"), vec![], true, None), None, Control::new()).await;
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    // A chat message can't carry files.
    let p = tmp.path().join("a.txt");
    std::fs::write(&p, b"abcd").unwrap();
    let sel = items::collect(&[p]).unwrap();
    let rep = sender::send(&t.id, &t.local, mk(Some("x"), sel.files.clone(), true, None), None, Control::new()).await;
    assert!(matches!(rep.outcome, Outcome::Declined(ref r) if r == "invalid"), "{:?}", rep.outcome);
    let f = flags.lock().unwrap().clone();
    assert_eq!(f, vec![(true, Some("hi there".into()))]);
}

async fn http_get(port: u16, path: &str, extra: &str) -> (String, Vec<u8>) {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let mut s = tokio::net::TcpStream::connect(("127.0.0.1", port)).await.unwrap();
    s.write_all(format!("GET {path} HTTP/1.1\r\nHost: x\r\n{extra}\r\n").as_bytes()).await.unwrap();
    let mut buf = Vec::new();
    s.read_to_end(&mut buf).await.unwrap();
    let end = buf.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
    (String::from_utf8_lossy(&buf[..end]).into_owned(), buf[end + 4..].to_vec())
}

/// 0.4.0: room broadcast serves only its own files, by number, under its token, with ranges.
#[tokio::test]
async fn room_serves_files_with_ranges() {
    use nearbox_engine::room;
    let tmp = tempfile::tempdir().unwrap();
    let p = tmp.path().join("notes week 1.pdf");
    let data: Vec<u8> = (0..300_000u32).map(|i| (i % 251) as u8).collect();
    std::fs::write(&p, &data).unwrap();
    let files = vec![room::RoomFile { rel: "Physics/notes week 1.pdf".into(), path: p, size: data.len() as u64, mtime_ms: 0 }];
    let r = room::start("Physics".into(), files, 0).await.unwrap();
    let base = format!("/r/{}/", r.token);

    let (h, body) = http_get(r.port, &base, "").await;
    assert!(h.starts_with("HTTP/1.1 200"), "{h}");
    assert!(String::from_utf8_lossy(&body).contains("Nearbox room"));
    let (h, body) = http_get(r.port, &format!("{base}list"), "").await;
    assert!(h.starts_with("HTTP/1.1 200"));
    let v: serde_json::Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(v["name"], "Physics");
    assert_eq!(v["files"][0]["p"], "Physics/notes week 1.pdf");
    assert_eq!(v["files"][0]["s"], 300_000);

    let (h, body) = http_get(r.port, &format!("{base}f/0/x"), "").await;
    assert!(h.starts_with("HTTP/1.1 200"), "{h}");
    assert!(h.contains("filename*=UTF-8''notes%20week%201.pdf"), "{h}");
    assert_eq!(body, data);
    let etag = h.lines().find_map(|l| l.strip_prefix("ETag: ")).unwrap().to_string();

    let (h, body) = http_get(r.port, &format!("{base}f/0/x"), &format!("Range: bytes=1000-\r\nIf-Range: {etag}\r\n")).await;
    assert!(h.starts_with("HTTP/1.1 206"), "{h}");
    assert!(h.contains("Content-Range: bytes 1000-299999/300000"));
    assert_eq!(body, &data[1000..]);
    // A changed file (other validator) is sent whole.
    let (h, _) = http_get(r.port, &format!("{base}f/0/x"), "Range: bytes=1000-\r\nIf-Range: \"other\"\r\n").await;
    assert!(h.starts_with("HTTP/1.1 200"), "{h}");

    // Wrong token, other paths and other files are refused.
    for bad in [format!("/r/{}/list", "0".repeat(32)), format!("{base}f/1/x"), format!("{base}f/../x"), "/".to_string(), format!("{base}../etc")] {
        let (h, _) = http_get(r.port, &bad, "").await;
        assert!(h.starts_with("HTTP/1.1 404"), "{bad}: {h}");
    }
    assert_eq!(r.stats.downloads.load(std::sync::atomic::Ordering::Relaxed), 3);
    assert_eq!(r.stats.visitor_count(), 1);
}

/// Reads a mirror stream from the hub like the viewer window: (kind, flags, data) per packet.
fn read_view(url: &str, want: usize) -> Vec<(u8, u8, Vec<u8>)> {
    use std::io::{Read, Write};
    let rest = url.strip_prefix("http://").unwrap();
    let (host, path) = rest.split_once('/').unwrap();
    let mut c = std::net::TcpStream::connect(host).unwrap();
    c.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
    write!(c, "GET /{path} HTTP/1.1\r\nHost: {host}\r\n\r\n").unwrap();
    let mut all = Vec::new();
    let mut buf = [0u8; 65536];
    let mut out = Vec::new();
    let mut body_at = None;
    while out.len() < want {
        let n = c.read(&mut buf).unwrap();
        if n == 0 {
            break;
        }
        all.extend_from_slice(&buf[..n]);
        if body_at.is_none() {
            if let Some(p) = all.windows(4).position(|w| w == b"\r\n\r\n") {
                assert!(all.starts_with(b"HTTP/1.1 200"), "{}", String::from_utf8_lossy(&all));
                body_at = Some(p + 4);
                all.drain(..p + 4);
            } else {
                continue;
            }
        }
        while all.len() >= 4 {
            let len = u32::from_be_bytes([all[0], all[1], all[2], all[3]]) as usize;
            if all.len() < 4 + len {
                break;
            }
            out.push((all[4], all[5], all[14..4 + len].to_vec()));
            all.drain(..4 + len);
        }
    }
    out
}

#[tokio::test]
async fn mirror_streams_to_the_viewer_and_either_side_can_stop() {
    use nearbox_engine::messages::MirrorOffer;
    use nearbox_engine::mirror::{MirrorSender, FLAG_KEY, KIND_AUDIO, KIND_CONFIG, KIND_END, KIND_INFO, KIND_VIDEO};
    let id = Arc::new(Identity::generate().unwrap());
    let tmp = tempfile::tempdir().unwrap();
    let local = Arc::new(RwLock::new(LocalInfo { name: "PC".into(), dev: DevType::Pc, receive_dir: tmp.path().into(), ..Default::default() }));
    let (tx, mut ev) = mpsc::unbounded_channel();
    let controls = Controls::default();
    let r = receiver::start(id.clone(), local, tx, controls.clone(), 0).await.unwrap();
    let addr: SocketAddr = format!("127.0.0.1:{}", r.port).parse().unwrap();
    let decline_next = Arc::new(std::sync::atomic::AtomicBool::new(true));
    let (url_tx, mut urls) = mpsc::unbounded_channel();
    let (end_tx, mut ends) = mpsc::unbounded_channel();
    let d2 = decline_next.clone();
    tokio::spawn(async move {
        while let Some(e) = ev.recv().await {
            match e {
                Event::Offer(o) => {
                    assert!(o.mirror.is_some() && o.files.is_empty());
                    let d = if d2.swap(false, std::sync::atomic::Ordering::SeqCst) { Decision::Decline } else { Decision::Accept };
                    let _ = o.responder.send(d);
                }
                Event::MirrorStarted { transfer_id, url, info, .. } => {
                    assert_eq!((info.w, info.h, info.audio), (720, 1280, true));
                    let _ = url_tx.send((transfer_id, url));
                }
                Event::MirrorEnded { reason, .. } => {
                    let _ = end_tx.send(reason);
                }
                _ => {}
            }
        }
    });
    let phone_id = Identity::generate().unwrap();
    let phone = LocalInfo { name: "Phone".into(), dev: DevType::Android, ..Default::default() };
    let offer = MirrorOffer { w: 720, h: 1280, audio: true, rate: 48_000, ch: 2 };

    // Declined: nothing streams.
    let e = MirrorSender::connect(&phone_id, &phone, addr, Some(&id.device_id), &sender::new_transfer_id(), offer.clone(), None, &Control::new()).await;
    assert!(matches!(e, Err(nearbox_engine::Error::Declined(_))), "{:?}", e.err());

    // Accepted: a viewer joining late starts at the parameter sets and a key frame.
    let tid = sender::new_transfer_id();
    let mut ms = MirrorSender::connect(&phone_id, &phone, addr, Some(&id.device_id), &tid, offer.clone(), None, &Control::new()).await.unwrap();
    let (got_tid, url) = urls.recv().await.unwrap();
    assert_eq!(got_tid, tid);
    // The viewer page and its script come from the same local address as the stream.
    let get = |u: String| {
        use std::io::{Read, Write};
        let rest = u.strip_prefix("http://").unwrap().to_string();
        let (host, path) = rest.split_once('/').unwrap();
        let mut c = std::net::TcpStream::connect(host).unwrap();
        write!(c, "GET /{path} HTTP/1.1\r\nHost: {host}\r\n\r\n").unwrap();
        let mut s = String::new();
        let _ = c.read_to_string(&mut s);
        s
    };
    let view = url.replacen('?', "/view?", 1);
    let page = tokio::task::spawn_blocking({ let v = view.clone(); move || get(v) }).await.unwrap();
    assert!(page.starts_with("HTTP/1.1 200") && page.contains("/mirror.js"), "{page}");
    let host = url.split('/').nth(2).unwrap().to_string();
    let js = tokio::task::spawn_blocking(move || get(format!("http://{host}/mirror.js"))).await.unwrap();
    assert!(js.starts_with("HTTP/1.1 200") && js.contains("VideoDecoder"));
    let wrong = tokio::task::spawn_blocking(move || get(view.replace("?k=", "?k=0"))).await.unwrap();
    assert!(wrong.starts_with("HTTP/1.1 404"));
    ms.send(KIND_CONFIG, 0, 0, b"\0\0\0\x01\x67cfg").await.unwrap();
    ms.send(KIND_VIDEO, FLAG_KEY, 0, b"\0\0\0\x01\x65key0").await.unwrap();
    ms.send(KIND_VIDEO, 0, 33_000, b"\0\0\0\x01\x41p1").await.unwrap();
    tokio::time::sleep(Duration::from_millis(200)).await;
    let view = tokio::task::spawn_blocking(move || read_view(&url, 6));
    tokio::time::sleep(Duration::from_millis(300)).await;
    ms.send(KIND_VIDEO, 0, 66_000, b"\0\0\0\x01\x41p2").await.unwrap(); // skipped: the viewer waits for a key frame
    ms.send(KIND_VIDEO, FLAG_KEY, 99_000, b"\0\0\0\x01\x65key1").await.unwrap();
    ms.send(KIND_AUDIO, 0, 99_000, &[1, 0, 2, 0]).await.unwrap();
    ms.send(KIND_VIDEO, 0, 132_000, b"\0\0\0\x01\x41p3").await.unwrap();
    ms.ping().await.unwrap();
    ms.finish().await;
    let got = view.await.unwrap();
    let kinds: Vec<u8> = got.iter().map(|p| p.0).collect();
    assert_eq!(kinds, vec![KIND_INFO, KIND_CONFIG, KIND_VIDEO, KIND_AUDIO, KIND_VIDEO, KIND_END], "{got:?}");
    assert_eq!(got[2].2, b"\0\0\0\x01\x65key1");
    assert_eq!(got[2].1, FLAG_KEY);
    assert_eq!(ends.recv().await.unwrap(), "finished");

    // The PC stops it (the window's Stop button posts to the stream server): the phone notices.
    let tid = sender::new_transfer_id();
    let mut ms = MirrorSender::connect(&phone_id, &phone, addr, Some(&id.device_id), &tid, offer, None, &Control::new()).await.unwrap();
    let (_, url) = urls.recv().await.unwrap();
    ms.send(KIND_VIDEO, FLAG_KEY, 0, b"\0\0\0\x01\x65k").await.unwrap();
    let stop = url.replacen('?', "/cmd?", 1) + "&a=stop";
    let r = tokio::task::spawn_blocking(move || {
        use std::io::{Read, Write};
        let rest = stop.strip_prefix("http://").unwrap().to_string();
        let (host, path) = rest.split_once('/').unwrap();
        let mut c = std::net::TcpStream::connect(host).unwrap();
        write!(c, "POST /{path} HTTP/1.1\r\nHost: {host}\r\nContent-Length: 0\r\n\r\n").unwrap();
        let mut s = String::new();
        let _ = c.read_to_string(&mut s);
        s
    })
    .await
    .unwrap();
    assert!(r.starts_with("HTTP/1.1 204"), "{r}");
    let t0 = std::time::Instant::now();
    while !ms.is_stopped() && t0.elapsed() < Duration::from_secs(5) {
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert!(ms.is_stopped());
    assert_eq!(ends.recv().await.unwrap(), "stopped");
    assert_eq!(nearbox_engine::mirror::hub().active(), 0);
}

#[test]
fn annexb_splits_into_pictures() {
    let mut s = Vec::new();
    s.extend_from_slice(&[0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2]); // SPS, PPS
    s.extend_from_slice(&[0, 0, 0, 1, 0x65, 0x88, 9]); // IDR slice, first in picture
    s.extend_from_slice(&[0, 0, 1, 0x65, 0x08, 9]); // second slice of the same picture
    s.extend_from_slice(&[0, 0, 0, 1, 0x41, 0x88, 7]); // P picture
    let aus = nearbox_engine::mirror::split_annexb(&s);
    assert_eq!(aus.len(), 3);
    assert!(aus[0].0 && !aus[0].1);
    assert!(!aus[1].0 && aus[1].1 && aus[1].2.len() == 11 + 7 + 6);
    assert!(!aus[2].0 && !aus[2].1);
}

/// Gesture sharing: the copy stays hidden until the sender releases it; a cancelled grab leaves nothing.
#[tokio::test]
async fn gesture_hold_claim_release_and_cancel() {
    let tmp = tempfile::tempdir().unwrap();
    let dir = tmp.path().join("inbox");
    let id = Arc::new(Identity::generate().unwrap());
    let local = Arc::new(RwLock::new(LocalInfo { name: "PC".into(), dev: DevType::Pc, receive_dir: dir.clone(), gesture: true, ..Default::default() }));
    let (etx, mut ev) = mpsc::unbounded_channel();
    let controls = Controls::default();
    let r = receiver::start(id.clone(), local, etx, controls.clone(), 0).await.unwrap();
    // Receiver: accept gesture offers; claim the one whose grab id ends in "c1" after a moment.
    let (rep_tx, mut reports) = mpsc::unbounded_channel::<TransferReport>();
    let (c2, seen) = (controls.clone(), Arc::new(std::sync::Mutex::new(Vec::<String>::new())));
    let seen2 = seen.clone();
    tokio::spawn(async move {
        while let Some(e) = ev.recv().await {
            match e {
                Event::Offer(o) => {
                    seen2.lock().unwrap().push(o.gesture.clone().unwrap_or_default());
                    let claim = o.gesture.as_deref().is_some_and(|g| g.ends_with("c1"));
                    let tid = o.transfer_id.clone();
                    let _ = o.responder.send(Decision::Accept);
                    if claim {
                        let c = c2.clone();
                        tokio::spawn(async move {
                            tokio::time::sleep(Duration::from_millis(600)).await;
                            assert!(c.claim(&tid));
                        });
                    }
                }
                Event::Finished(rep) => {
                    let _ = rep_tx.send(rep);
                }
                _ => {}
            }
        }
    });
    let addr: SocketAddr = format!("127.0.0.1:{}", r.port).parse().unwrap();
    let src = tmp.path().join("src");
    write_random(&src.join("photo.jpg"), 3 << 20, 7);
    let visible = |d: &Path| -> Vec<String> {
        std::fs::read_dir(d).map(|it| it.flatten().map(|e| e.file_name().to_string_lossy().to_string()).filter(|n| !n.starts_with('.')).collect()).unwrap_or_default()
    };
    let t = tx();
    let send = |grab: &str, control: Control| {
        let sel = items::collect(&[src.join("photo.jpg")]).unwrap();
        let req = sender::SendRequest {
            addr,
            expected_id: Some(id.device_id.clone()),
            qr_token: None,
            transfer_id: sender::new_transfer_id(),
            files: sel.files,
            empty_dirs: vec![],
            text: None,
            sync: None,
            chat: false,
            gesture: Some(grab.to_string()),
        };
        let (etx, mut erx) = mpsc::unbounded_channel();
        let l = t.local.clone();
        let c = control.clone();
        // Like the app: the first claim wins and gets the file.
        tokio::spawn(async move {
            while let Some(e) = erx.recv().await {
                if let Event::GestureClaim { .. } = e {
                    c.release();
                }
            }
        });
        let idn = Identity::load_or_create(&tmp.path().join("sender-id")).unwrap();
        async move { sender::send(&idn, &l, req, Some(etx), control).await }
    };

    // 1. Held until the receiver claims it, then saved.
    let control = Control::new();
    let fut = send("0123456789abc0c1", control.clone());
    let h = tokio::spawn(fut);
    tokio::time::sleep(Duration::from_millis(400)).await;
    assert!(visible(&dir).is_empty(), "held file must stay hidden: {:?}", visible(&dir));
    let rep = tokio::time::timeout(Duration::from_secs(30), h).await.unwrap().unwrap();
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    let rrep = tokio::time::timeout(Duration::from_secs(10), reports.recv()).await.unwrap().unwrap();
    assert!(matches!(rrep.outcome, Outcome::Completed), "{:?}", rrep.outcome);
    assert_eq!(visible(&dir), vec!["photo.jpg".to_string()]);
    assert_eq!(std::fs::read(dir.join("photo.jpg")).unwrap(), std::fs::read(src.join("photo.jpg")).unwrap());

    // 2. Nobody claims and the grab is let go: nothing is saved and the hidden copy is deleted.
    let control = Control::new();
    let h = tokio::spawn(send("0123456789abc0c2", control.clone()));
    tokio::time::sleep(Duration::from_millis(500)).await;
    control.cancel(false);
    let rep = tokio::time::timeout(Duration::from_secs(30), h).await.unwrap().unwrap();
    assert!(matches!(rep.outcome, Outcome::Cancelled), "{:?}", rep.outcome);
    let rrep = tokio::time::timeout(Duration::from_secs(10), reports.recv()).await.unwrap().unwrap();
    assert!(matches!(rrep.outcome, Outcome::Cancelled), "{:?}", rrep.outcome);
    assert_eq!(visible(&dir), vec!["photo.jpg".to_string()]);
    let parts = dir.join(".nearbox-parts");
    let left: usize = std::fs::read_dir(&parts).map(|it| it.count()).unwrap_or(0);
    assert_eq!(left, 0, "staging must be empty after a cancelled grab");

    // 3. The sender swipes to this device (release without a claim), even before the data is done.
    let control = Control::new();
    control.release();
    let rep = tokio::time::timeout(Duration::from_secs(30), tokio::spawn(send("0123456789abc0c3", control))).await.unwrap().unwrap();
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    let rrep = tokio::time::timeout(Duration::from_secs(10), reports.recv()).await.unwrap().unwrap();
    assert!(matches!(rrep.outcome, Outcome::Completed), "{:?}", rrep.outcome);
    let mut v = visible(&dir);
    v.sort();
    assert_eq!(v, vec!["photo (1).jpg".to_string(), "photo.jpg".to_string()]);
    assert_eq!(seen.lock().unwrap().len(), 3);
}
