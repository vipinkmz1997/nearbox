//! Command-line send/receive for tests and power users. Prints one JSON object per line.
//!
//!   nearbox-cli id       [--identity DIR]
//!   nearbox-cli receive  --dir DIR [--port P] [--accept|--decline] [--once] [--cancel-after BYTES] [--pause-after BYTES]
//!   nearbox-cli send     --to HOST:PORT [--expect ID] [--id TRANSFER_ID] [--pause-after BYTES] [--cancel-after BYTES] PATH...
//!   nearbox-cli discover [--secs N]
//!   gesture sharing: send --gesture GRAB_ID (releases on the receiver's claim); receive --claim-after MS
//!   nearbox-cli mirror-send --to HOST:PORT [--expect ID] [--h264 FILE] [--fps N] [--secs N] [--audio]
//!   (receive also accepts mirroring; --watch reads the stream like the viewer and prints counts)
//! Common: [--identity DIR] [--name NAME]

use std::net::{SocketAddr, ToSocketAddrs};
use std::path::PathBuf;
use std::sync::atomic::AtomicU16;
use std::sync::{Arc, RwLock};

use nearbox_engine::identity::Identity;
use nearbox_engine::{items, receiver, sender, Controls, Decision, DevType, Event, LocalInfo, DEFAULT_TCP_PORT, DEFAULT_UDP_PORT};
use serde_json::json;

fn arg(args: &[String], name: &str) -> Option<String> {
    args.iter().position(|a| a == name).and_then(|i| args.get(i + 1).cloned())
}

fn flag(args: &[String], name: &str) -> bool {
    args.iter().any(|a| a == name)
}

fn out(v: serde_json::Value) {
    println!("{v}");
}

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().collect();
    let cmd = args.get(1).cloned().unwrap_or_default();
    let idir = PathBuf::from(arg(&args, "--identity").unwrap_or_else(|| ".nearbox-cli".into()));
    let identity = Arc::new(Identity::load_or_create(&idir).expect("identity"));
    let name = arg(&args, "--name").unwrap_or_else(|| "nearbox-cli".into());
    let local = |dir: PathBuf| LocalInfo { name: name.clone(), dev: DevType::Pc, receive_dir: dir, qr_token: arg(&args, "--token").unwrap_or_default(), ..Default::default() };

    match cmd.as_str() {
        "id" => out(json!({"event":"id","id":identity.device_id})),
        "receive" => {
            let dir = PathBuf::from(arg(&args, "--dir").expect("--dir"));
            let port: u16 = arg(&args, "--port").and_then(|p| p.parse().ok()).unwrap_or(DEFAULT_TCP_PORT);
            let decline = flag(&args, "--decline");
            let once = flag(&args, "--once");
            let cancel_after: Option<u64> = arg(&args, "--cancel-after").and_then(|v| v.parse().ok());
            let pause_after: Option<u64> = arg(&args, "--pause-after").and_then(|v| v.parse().ok());
            let shared = Arc::new(RwLock::new(local(dir)));
            let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
            let controls = Controls::default();
            let r = receiver::start(identity.clone(), shared, tx, controls.clone(), port).await.expect("listen");
            out(json!({"event":"listening","port":r.port,"id":identity.device_id}));
            while let Some(ev) = rx.recv().await {
                match ev {
                    Event::Offer(o) => {
                        out(json!({"event":"offer","id":o.transfer_id,"from":o.peer,"sas":o.sas,"files":o.files.len(),"bytes":o.total_bytes,"have":o.already_have_bytes,"qr":o.qr_verified,"text":o.text,"sync":o.sync,"chat":o.chat,"gesture":o.gesture}));
                        let _ = o.responder.send(if decline { Decision::Decline } else { Decision::Accept });
                        // Gesture sharing: catch the held file after a moment, like an open palm.
                        if let (Some(_), Some(ms), false) = (&o.gesture, arg(&args, "--claim-after").and_then(|v| v.parse::<u64>().ok()), decline) {
                            let (c, id) = (controls.clone(), o.transfer_id.clone());
                            tokio::spawn(async move {
                                tokio::time::sleep(std::time::Duration::from_millis(ms)).await;
                                c.claim(&id);
                            });
                        }
                    }
                    Event::Progress(p) => {
                        if let Some(n) = cancel_after.or(pause_after) {
                            if p.bytes_done >= n {
                                controls.cancel(&p.transfer_id, pause_after.is_some());
                            }
                        }
                    }
                    Event::Finished(rep) => {
                        out(json!({"event":"finished","report":rep}));
                        if once {
                            break;
                        }
                    }
                    Event::OfferWithdrawn { transfer_id } => out(json!({"event":"withdrawn","id":transfer_id})),
                    Event::MirrorStarted { transfer_id, peer, info, url, view } => {
                        out(json!({"event":"mirror-started","id":transfer_id,"from":peer,"info":info,"url":url,"view":view}));
                        if let Some(secs) = arg(&args, "--stop-mirror-after").and_then(|v| v.parse::<u64>().ok()) {
                            let (c, id) = (controls.clone(), transfer_id.clone());
                            tokio::spawn(async move {
                                tokio::time::sleep(std::time::Duration::from_secs(secs)).await;
                                c.cancel(&id, false);
                            });
                        }
                        if flag(&args, "--watch") {
                            std::thread::spawn(move || watch(&url));
                        }
                    }
                    Event::MirrorEnded { transfer_id, reason, elapsed_ms, .. } => {
                        out(json!({"event":"mirror-ended","id":transfer_id,"reason":reason,"ms":elapsed_ms}));
                        if once {
                            // Give the watcher a moment to print its counts.
                            tokio::time::sleep(std::time::Duration::from_millis(500)).await;
                            break;
                        }
                    }
                    _ => {}
                }
            }
        }
        "send" => {
            let to = arg(&args, "--to").expect("--to HOST:PORT");
            let addr: SocketAddr = to.to_socket_addrs().expect("address").next().expect("address");
            let mut paths = Vec::new();
            let mut i = 2;
            while i < args.len() {
                let a = &args[i];
                if a.starts_with("--") {
                    if !matches!(a.as_str(), "--once" | "--accept" | "--decline") {
                        i += 1;
                    }
                } else {
                    paths.push(PathBuf::from(a));
                }
                i += 1;
            }
            let sel = items::collect(&paths).expect("read files");
            let transfer_id = arg(&args, "--id").unwrap_or_else(sender::new_transfer_id);
            let req = sender::SendRequest {
                addr,
                expected_id: arg(&args, "--expect"),
                qr_token: arg(&args, "--token"),
                transfer_id: transfer_id.clone(),
                files: sel.files,
                empty_dirs: sel.empty_dirs,
                text: arg(&args, "--text"),
                sync: arg(&args, "--sync"),
                chat: args.iter().any(|a| a == "--chat"),
                gesture: arg(&args, "--gesture"),
            };
            let cancel_after: Option<u64> = arg(&args, "--cancel-after").and_then(|v| v.parse().ok());
            let pause_after: Option<u64> = arg(&args, "--pause-after").and_then(|v| v.parse().ok());
            let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
            let control = nearbox_engine::Control::new();
            let c2 = control.clone();
            let printer = tokio::spawn(async move {
                let mut last_print = std::time::Instant::now();
                while let Some(ev) = rx.recv().await {
                    match ev {
                        Event::Connected { peer, sas, .. } => out(json!({"event":"connected","peer":peer,"sas":sas})),
                        Event::Accepted { .. } => out(json!({"event":"accepted"})),
                        Event::GestureClaim { .. } => {
                            out(json!({"event":"claimed"}));
                            c2.release();
                        }
                        Event::Progress(p) => {
                            if let Some(n) = cancel_after.or(pause_after) {
                                if p.bytes_done >= n {
                                    c2.cancel(pause_after.is_some());
                                }
                            }
                            if last_print.elapsed().as_millis() > 1000 {
                                last_print = std::time::Instant::now();
                                eprintln!("{:.1}% {:.1} MB/s", 100.0 * p.bytes_done as f64 / p.bytes_total.max(1) as f64, p.speed_bps / 1e6);
                            }
                        }
                        _ => {}
                    }
                }
            });
            let l = local(PathBuf::new());
            let rep = sender::send(&identity, &l, req, Some(tx), control).await;
            printer.abort();
            out(json!({"event":"finished","report":rep}));
            let ok = matches!(rep.outcome, nearbox_engine::Outcome::Completed);
            std::process::exit(if ok { 0 } else { 1 });
        }
        "mirror-send" => {
            use nearbox_engine::mirror::{self, MirrorSender, FLAG_KEY, KIND_AUDIO, KIND_CONFIG, KIND_VIDEO};
            let to = arg(&args, "--to").expect("--to HOST:PORT");
            let addr: SocketAddr = to.to_socket_addrs().expect("address").next().expect("address");
            let fps: u64 = arg(&args, "--fps").and_then(|v| v.parse().ok()).unwrap_or(30);
            let secs: u64 = arg(&args, "--secs").and_then(|v| v.parse().ok()).unwrap_or(3);
            let audio = flag(&args, "--audio");
            // Access units to send: a real H.264 file, or small made-up frames.
            let aus: Vec<(bool, bool, Vec<u8>)> = match arg(&args, "--h264") {
                Some(f) => mirror::split_annexb(&std::fs::read(f).expect("read --h264")),
                None => {
                    let mut v = vec![(true, false, vec![0, 0, 0, 1, 0x67, 0x42, 0xc0, 0x1f, 0, 0, 0, 1, 0x68, 0xce])];
                    for i in 0..30u8 {
                        v.push((false, i == 0, [vec![0, 0, 0, 1, if i == 0 { 0x65 } else { 0x41 }, 0x88], vec![i; 2000]].concat()));
                    }
                    v
                }
            };
            let (w, h) = (arg(&args, "--w").and_then(|v| v.parse().ok()).unwrap_or(720), arg(&args, "--h").and_then(|v| v.parse().ok()).unwrap_or(1280));
            let offer = nearbox_engine::messages::MirrorOffer { w, h, audio, rate: 48_000, ch: 2 };
            let control = nearbox_engine::Control::new();
            let l = local(PathBuf::new());
            let tid = sender::new_transfer_id();
            let mut ms = match MirrorSender::connect(&identity, &l, addr, arg(&args, "--expect").as_deref(), &tid, offer, None, &control).await {
                Ok(m) => m,
                Err(e) => {
                    out(json!({"event":"failed","error":e.to_string()}));
                    std::process::exit(1);
                }
            };
            out(json!({"event":"accepted","peer":ms.peer,"sas":ms.sas}));
            let t0 = std::time::Instant::now();
            let (mut video, mut audio_n, mut i, mut frame) = (0u64, 0u64, 0usize, 0u64);
            let mut tick = tokio::time::interval(std::time::Duration::from_micros(1_000_000 / fps.max(1)));
            let mut ok = true;
            'outer: while t0.elapsed().as_secs() < secs {
                tick.tick().await;
                // Send everything up to and including the next picture.
                loop {
                    let (cfg, key, data) = &aus[i % aus.len()];
                    i += 1;
                    let pts = frame * 1_000_000 / fps.max(1);
                    let r = if *cfg { ms.send(KIND_CONFIG, 0, pts, data).await } else { ms.send(KIND_VIDEO, if *key { FLAG_KEY } else { 0 }, pts, data).await };
                    if r.is_err() {
                        ok = false;
                        break 'outer;
                    }
                    if !*cfg {
                        video += 1;
                        frame += 1;
                        break;
                    }
                }
                if audio {
                    // A quiet 440 Hz tone, one frame's worth.
                    let n = (48_000 / fps.max(1)) as usize;
                    let mut pcm = Vec::with_capacity(n * 4);
                    for k in 0..n {
                        let t = (audio_n as usize * n + k) as f32 / 48_000.0;
                        let v = ((t * 440.0 * std::f32::consts::TAU).sin() * 3000.0) as i16;
                        pcm.extend_from_slice(&v.to_le_bytes());
                        pcm.extend_from_slice(&v.to_le_bytes());
                    }
                    if ms.send(KIND_AUDIO, 0, frame * 1_000_000 / fps.max(1), &pcm).await.is_err() {
                        ok = false;
                        break;
                    }
                    audio_n += 1;
                }
            }
            let stopped = ms.is_stopped();
            if ok {
                ms.finish().await;
            }
            out(json!({"event":"mirror-sent","video":video,"audio":audio_n,"stopped_by_pc":stopped || !ok}));
        }
        "discover" => {
            let secs: u64 = arg(&args, "--secs").and_then(|v| v.parse().ok()).unwrap_or(6);
            let udp: u16 = arg(&args, "--udp").and_then(|v| v.parse().ok()).unwrap_or(DEFAULT_UDP_PORT);
            let shared = Arc::new(RwLock::new(local(PathBuf::new())));
            let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
            let port = Arc::new(AtomicU16::new(arg(&args, "--port").and_then(|v| v.parse().ok()).unwrap_or(0)));
            let _d = nearbox_engine::discovery::start(identity.device_id.clone(), shared, port, udp, tx).expect("discovery");
            let deadline = tokio::time::sleep(std::time::Duration::from_secs(secs));
            tokio::pin!(deadline);
            loop {
                tokio::select! {
                    _ = &mut deadline => break,
                    ev = rx.recv() => if let Some(Event::Peers(p)) = ev { out(json!({"event":"peers","peers":p})) },
                }
            }
        }
        _ => {
            eprintln!("usage: nearbox-cli id|receive|send|discover ... (see source header)");
            std::process::exit(2);
        }
    }
}

/// Reads a mirror stream like the viewer does and prints what arrived.
fn watch(url: &str) {
    use std::io::{Read, Write};
    let rest = url.strip_prefix("http://").unwrap_or(url);
    let (host, path) = rest.split_once('/').unwrap_or((rest, ""));
    let Ok(mut c) = std::net::TcpStream::connect(host) else { return };
    let _ = write!(c, "GET /{path} HTTP/1.1\r\nHost: {host}\r\n\r\n");
    let mut all = Vec::new();
    let _ = c.read_to_end(&mut all);
    let Some(p) = all.windows(4).position(|w| w == b"\r\n\r\n") else { return };
    let status = String::from_utf8_lossy(&all[..all.len().min(12)]).to_string();
    let mut b = &all[p + 4..];
    let mut counts = [0u64; 5];
    let (mut keys, mut audio_bytes, mut end) = (0u64, 0u64, String::new());
    let mut first_kind = None;
    while b.len() >= 4 {
        let len = u32::from_be_bytes([b[0], b[1], b[2], b[3]]) as usize;
        if b.len() < 4 + len || len < 10 {
            break;
        }
        let (kind, flags) = (b[4], b[5]);
        first_kind.get_or_insert(kind);
        let data = &b[14..4 + len];
        if (kind as usize) < counts.len() {
            counts[kind as usize] += 1;
        }
        if kind == 2 && flags & 1 != 0 {
            keys += 1;
        }
        if kind == 3 {
            audio_bytes += data.len() as u64;
        }
        if kind == 4 {
            end = String::from_utf8_lossy(data).to_string();
        }
        b = &b[4 + len..];
    }
    out(json!({"event":"mirror-view","status":status,"first":first_kind,"info":counts[0],"config":counts[1],"video":counts[2],"keys":keys,"audio":counts[3],"audio_bytes":audio_bytes,"end":end}));
}
