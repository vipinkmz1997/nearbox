//! Command-line send/receive for tests and power users. Prints one JSON object per line.
//!
//!   nearbox-cli id       [--identity DIR]
//!   nearbox-cli receive  --dir DIR [--port P] [--accept|--decline] [--once] [--cancel-after BYTES] [--pause-after BYTES]
//!   nearbox-cli send     --to HOST:PORT [--expect ID] [--id TRANSFER_ID] [--pause-after BYTES] [--cancel-after BYTES] PATH...
//!   nearbox-cli discover [--secs N]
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
    let local = |dir: PathBuf| LocalInfo { name: name.clone(), dev: DevType::Pc, receive_dir: dir, qr_token: arg(&args, "--token").unwrap_or_default(), point_tokens: arg(&args, "--point").into_iter().collect(), ..Default::default() };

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
                        out(json!({"event":"offer","id":o.transfer_id,"from":o.peer,"sas":o.sas,"files":o.files.len(),"bytes":o.total_bytes,"have":o.already_have_bytes,"qr":o.qr_verified,"text":o.text,"sync":o.sync,"chat":o.chat,"point":o.point}));
                        let _ = o.responder.send(if decline { Decision::Decline } else { Decision::Accept });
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
