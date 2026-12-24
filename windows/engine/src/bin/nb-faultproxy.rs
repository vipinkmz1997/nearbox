//! TCP fault proxy for tests: forwards `listen` -> `target`, and can cut the
//! connection after N bytes, slow it down, or flip a byte.
//!
//! nb-faultproxy <listen addr> <target addr> [--cut-after BYTES] [--flip-at BYTES] [--rate BYTES_PER_SEC] [--once]

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

#[derive(Clone, Copy)]
struct Opts {
    cut_after: Option<u64>,
    flip_at: Option<u64>,
    rate: Option<u64>,
}

#[tokio::main]
async fn main() -> std::io::Result<()> {
    let args: Vec<String> = std::env::args().collect();
    if args.len() < 3 {
        eprintln!("usage: nb-faultproxy LISTEN TARGET [--cut-after N] [--flip-at N] [--rate N] [--once]");
        std::process::exit(2);
    }
    let mut o = Opts { cut_after: None, flip_at: None, rate: None };
    let mut once = false;
    let mut i = 3;
    while i < args.len() {
        match args[i].as_str() {
            "--cut-after" => { o.cut_after = args.get(i + 1).and_then(|v| v.parse().ok()); i += 1; }
            "--flip-at" => { o.flip_at = args.get(i + 1).and_then(|v| v.parse().ok()); i += 1; }
            "--rate" => { o.rate = args.get(i + 1).and_then(|v| v.parse().ok()); i += 1; }
            "--once" => once = true,
            a => { eprintln!("unknown option {a}"); std::process::exit(2); }
        }
        i += 1;
    }
    let listener = TcpListener::bind(&args[1]).await?;
    eprintln!("faultproxy listening on {}", listener.local_addr()?);
    let faulted = Arc::new(AtomicBool::new(false));
    loop {
        let (client, _) = listener.accept().await?;
        let target = args[2].clone();
        // After one fault, later connections pass through cleanly (so resume can succeed).
        let opts = if once && faulted.load(Ordering::SeqCst) { Opts { cut_after: None, flip_at: None, rate: o.rate } } else { o };
        let faulted = faulted.clone();
        tokio::spawn(async move {
            let Ok(server) = TcpStream::connect(&target).await else { return };
            let (mut cr, mut cw) = client.into_split();
            let (mut sr, mut sw) = server.into_split();
            let up = tokio::spawn(async move {
                let mut buf = vec![0u8; 64 * 1024];
                let mut total = 0u64;
                let start = std::time::Instant::now();
                loop {
                    let n = match cr.read(&mut buf).await { Ok(0) | Err(_) => break, Ok(n) => n };
                    let mut n = n;
                    if let Some(cut) = opts.cut_after {
                        if total + n as u64 >= cut {
                            n = (cut - total) as usize;
                            let _ = sw.write_all(&buf[..n]).await;
                            faulted.store(true, Ordering::SeqCst);
                            eprintln!("faultproxy: cut after {cut} bytes");
                            break;
                        }
                    }
                    if let Some(f) = opts.flip_at {
                        if f >= total && f < total + n as u64 {
                            buf[(f - total) as usize] ^= 0x5a;
                            faulted.store(true, Ordering::SeqCst);
                            eprintln!("faultproxy: flipped byte {f}");
                        }
                    }
                    total += n as u64;
                    if sw.write_all(&buf[..n]).await.is_err() { break; }
                    if let Some(rate) = opts.rate {
                        let should = std::time::Duration::from_secs_f64(total as f64 / rate as f64);
                        let el = start.elapsed();
                        if should > el { tokio::time::sleep(should - el).await; }
                    }
                }
                let _ = sw.shutdown().await;
            });
            let _ = tokio::io::copy(&mut sr, &mut cw).await;
            let _ = cw.shutdown().await;
            up.abort();
        });
    }
}
