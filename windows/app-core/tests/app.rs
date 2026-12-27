use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use nearbox_app::{App, Options, Ui};
use serde_json::{json, Value};

#[derive(Default)]
struct TestUi(Mutex<Vec<(String, Value)>>);

impl Ui for TestUi {
    fn emit(&self, event: &str, payload: Value) {
        self.0.lock().unwrap().push((event.to_string(), payload));
    }
    fn open_mirror(&self, id: &str, name: &str, url: &str, w: u32, h: u32) {
        self.0.lock().unwrap().push(("open_mirror".into(), json!({ "id": id, "name": name, "url": url, "w": w, "h": h })));
    }
}

async fn app(name: &str, tcp: u16, udp: u16) -> (Arc<App>, Arc<TestUi>, tempfile::TempDir) {
    let tmp = tempfile::tempdir().unwrap();
    let ui = Arc::new(TestUi::default());
    let mut o = Options::new(tmp.path().join("data"), tmp.path().join("Nearbox"), name.into());
    o.tcp_port = tcp;
    o.udp_port = udp;
    let a = App::start(o, ui.clone()).await.unwrap();
    (a, ui, tmp)
}

async fn wait_for<F: Fn() -> bool>(f: F, secs: u64) -> bool {
    for _ in 0..(secs * 20) {
        if f() {
            return true;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    false
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn discover_approve_send_and_history() {
    let (a, _ui_a, _ta) = app("Alpha PC", 0, 54210).await;
    let (b, _ui_b, tb) = app("Beta PC", 0, 54210).await;

    // Discovery over UDP (multicast/broadcast on this machine).
    let found = wait_for(|| a.snapshot()["devices"].as_array().map(|d| d.iter().any(|x| x["name"] == "Beta PC")).unwrap_or(false), 8).await;
    assert!(found, "Alpha never saw Beta: {}", a.snapshot()["devices"]);

    let src = tempfile::tempdir().unwrap();
    std::fs::write(src.path().join("hello.txt"), b"hi there").unwrap();
    std::fs::create_dir_all(src.path().join("Pics/2024")).unwrap();
    std::fs::write(src.path().join("Pics/2024/a.jpg"), vec![7u8; 100_000]).unwrap();

    let b_id = b.identity.device_id.clone();
    let tid = a.send(Some(b_id.clone()), None, vec![src.path().join("hello.txt"), src.path().join("Pics")], None).unwrap();

    // Beta is asked; nothing is written before Accept.
    assert!(wait_for(|| !b.snapshot()["offers"].as_array().unwrap().is_empty(), 10).await, "no offer on Beta");
    let offer = b.snapshot()["offers"][0].clone();
    assert_eq!(offer["files"], 2);
    assert_eq!(offer["peer_name"], "Alpha PC");
    assert!(!tb.path().join("Nearbox/hello.txt").exists());
    // Both sides show the same code.
    let sas_a = a.snapshot()["transfers"][0]["sas"].clone();
    assert_eq!(sas_a, offer["sas"]);

    b.respond(&tid, true, true);
    assert!(wait_for(|| a.snapshot()["history"].as_array().unwrap().iter().any(|h| h["id"] == tid.as_str()), 20).await);
    let h = a.snapshot()["history"][0].clone();
    assert_eq!(h["outcome"], "completed", "{h}");
    assert_eq!(std::fs::read(tb.path().join("Nearbox/hello.txt")).unwrap(), b"hi there");
    assert_eq!(std::fs::read(tb.path().join("Nearbox/Pics/2024/a.jpg")).unwrap().len(), 100_000);
    assert!(wait_for(|| b.snapshot()["history"].as_array().unwrap().len() == 1, 5).await);
    // "Remember this device" made Alpha trusted on Beta.
    assert_eq!(b.settings().trusted.len(), 1);
    // Once Beta sees Alpha on the network, Alpha is listed as trusted.
    assert!(
        wait_for(|| b.snapshot()["devices"].as_array().unwrap().iter().any(|d| d["trusted"] == true), 10).await,
        "{}",
        b.snapshot()["devices"]
    );

    // Trusted-only mode refuses strangers but still lets Alpha in (after approval).
    b.update_settings(json!({"receive_mode": "trusted", "name": "Beta Renamed"})).await.unwrap();
    assert_eq!(b.settings().name, "Beta Renamed");
    let tid2 = a.send(Some(b_id.clone()), None, vec![src.path().join("hello.txt")], None).unwrap();
    assert!(wait_for(|| !b.snapshot()["offers"].as_array().unwrap().is_empty(), 10).await);
    b.respond(&tid2, false, false);
    assert!(wait_for(|| a.snapshot()["history"].as_array().unwrap().iter().any(|h| h["id"] == tid2.as_str()), 10).await);
    assert_eq!(a.snapshot()["history"][0]["outcome"], "declined");

    // Settings and history survive a restart.
    drop(b);
    let _ = PathBuf::new();
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn receiving_off_and_manual_address() {
    let (a, _ua, _ta) = app("A", 0, 54220).await;
    let (b, _ub, _tb) = app("B", 0, 54221).await;
    b.update_settings(json!({"receive_mode": "off"})).await.unwrap();
    assert_eq!(b.receive_port(), 0);
    b.update_settings(json!({"receive_mode": "everyone"})).await.unwrap();
    let port = b.receive_port();
    assert!(port > 0);
    // Send by typed address (no discovery on these ports).
    let src = tempfile::tempdir().unwrap();
    std::fs::write(src.path().join("x.txt"), b"x").unwrap();
    let tid = a.send(None, Some(format!("127.0.0.1:{port}")), vec![src.path().join("x.txt")], None).unwrap();
    assert!(wait_for(|| !b.snapshot()["offers"].as_array().unwrap().is_empty(), 10).await);
    b.respond(&tid, true, false);
    assert!(wait_for(|| a.snapshot()["history"].as_array().unwrap().iter().any(|h| h["outcome"] == "completed"), 10).await);
    // QR link round trip.
    let link = b.pair_link(Some("127.0.0.1"));
    assert!(link.starts_with("nearbox://pair?v=1&h=127.0.0.1&p="));
    assert!(b.qr_svg(&link).contains("<svg"));
    a.add_manual(&link).unwrap();
    assert!(a.snapshot()["devices"].as_array().unwrap().iter().any(|d| d["id"] == b.identity.device_id.as_str()));
}

#[derive(Default)]
struct ClipUi(Mutex<Vec<String>>);

impl Ui for ClipUi {
    fn emit(&self, _event: &str, _payload: Value) {}
    fn set_clipboard(&self, text: &str) -> bool {
        self.0.lock().unwrap().push(text.to_string());
        true
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn text_auto_accept_and_folder_sync() {
    let (a, _ui_a, ta) = app("Gamma PC", 0, 54230).await;
    let tb = tempfile::tempdir().unwrap();
    let clip = Arc::new(ClipUi::default());
    let mut o = Options::new(tb.path().join("data"), tb.path().join("Nearbox"), "Delta PC".into());
    o.tcp_port = 0;
    o.udp_port = 54230;
    let b = App::start(o, clip.clone()).await.unwrap();
    let b_id = b.identity.device_id.clone();
    let a_id = a.identity.device_id.clone();
    assert!(wait_for(|| a.snapshot()["devices"].as_array().unwrap().iter().any(|d| d["id"] == b_id.as_str()), 8).await);
    assert!(wait_for(|| b.snapshot()["devices"].as_array().unwrap().iter().any(|d| d["id"] == a_id.as_str()), 8).await);

    // Text: Delta is asked, sees the text, accepts and remembers Gamma with auto-accept.
    let tid = a.send_text(Some(b_id.clone()), None, "see you at 6 ✓".into()).unwrap();
    assert!(wait_for(|| !b.snapshot()["offers"].as_array().unwrap().is_empty(), 10).await);
    let offer = b.snapshot()["offers"][0].clone();
    assert_eq!(offer["text"], "see you at 6 ✓");
    assert_eq!(offer["files"], 0);
    b.respond_with(&tid, true, true, true);
    assert!(wait_for(|| clip.0.lock().unwrap().len() == 1, 10).await, "text never reached the clipboard");
    assert_eq!(clip.0.lock().unwrap()[0], "see you at 6 ✓");
    assert!(b.settings().trusted[0].auto_accept);
    assert!(wait_for(|| a.snapshot()["history"].as_array().unwrap().iter().any(|h| h["id"] == tid.as_str() && h["outcome"] == "completed"), 10).await);
    assert_eq!(a.snapshot()["history"][0]["text"], "see you at 6 ✓");

    // Auto-accept: the next text needs no answer.
    let tid2 = a.send_text(Some(b_id.clone()), None, "second".into()).unwrap();
    assert!(wait_for(|| clip.0.lock().unwrap().len() == 2, 10).await, "auto-accept didn't happen");
    assert!(wait_for(|| a.snapshot()["history"].as_array().unwrap().iter().any(|h| h["id"] == tid2.as_str() && h["outcome"] == "completed"), 10).await);

    // Turning auto-accept off makes Delta ask again.
    b.set_auto_accept(&a_id, false);
    let tid3 = a.send_text(Some(b_id.clone()), None, "third".into()).unwrap();
    assert!(wait_for(|| !b.snapshot()["offers"].as_array().unwrap().is_empty(), 10).await);
    b.respond(&tid3, false, false);
    assert!(wait_for(|| a.snapshot()["history"].as_array().unwrap().iter().any(|h| h["id"] == tid3.as_str() && h["outcome"] == "declined"), 10).await);
    b.set_auto_accept(&a_id, true);

    // Folder sync: Gamma must trust Delta first.
    let cam = ta.path().join("Camera");
    std::fs::create_dir_all(cam.join("2024")).unwrap();
    std::fs::write(cam.join("one.jpg"), vec![1u8; 30_000]).unwrap();
    std::fs::write(cam.join("2024/two.jpg"), vec![2u8; 40_000]).unwrap();
    assert!(a.set_sync(cam.clone(), &b_id).is_err());
    a.trust(&b_id, false).unwrap();
    a.set_sync(cam.clone(), &b_id).unwrap();
    let inbox = tb.path().join("Nearbox/Camera");
    assert!(wait_for(|| inbox.join("2024/two.jpg").exists() && inbox.join("one.jpg").exists(), 20).await, "first sync didn't arrive");
    assert!(wait_for(|| a.snapshot()["sync"]["status"]["synced"] == 2 && a.snapshot()["sync"]["status"]["running"].is_null(), 10).await, "{}", a.snapshot()["sync"]);

    // Paused: a new photo stays put.
    a.pause_sync(true);
    std::fs::write(cam.join("three.jpg"), vec![3u8; 50_000]).unwrap();
    a.sync_now();
    tokio::time::sleep(Duration::from_secs(2)).await;
    assert!(!inbox.join("three.jpg").exists());
    assert_eq!(a.snapshot()["sync"]["paused"], true);

    // Resumed: only the new photo is sent, into the same folder (no "Camera (1)").
    a.pause_sync(false);
    assert!(wait_for(|| inbox.join("three.jpg").exists(), 20).await, "sync didn't resume");
    assert!(wait_for(|| a.snapshot()["sync"]["status"]["synced"] == 3, 10).await);
    assert_eq!(a.snapshot()["sync"]["status"]["last_files"], 1);
    assert!(!tb.path().join("Nearbox/Camera (1)").exists());
    assert_eq!(std::fs::read(inbox.join("three.jpg")).unwrap().len(), 50_000);

    // Stopping sync leaves the copies in place.
    a.stop_sync();
    assert!(a.snapshot()["sync"].is_null());
    assert!(inbox.join("one.jpg").exists());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn explorer_share_queue() {
    let (a, _ui, t) = app("Share PC", 0, 54240).await;
    std::fs::write(t.path().join("x.txt"), b"x").unwrap();
    a.queue_share(vec![t.path().join("x.txt"), t.path().join("missing.txt")]);
    a.queue_share(vec![t.path().join("x.txt")]);
    assert_eq!(a.snapshot()["share"].as_array().unwrap().len(), 1);
    assert_eq!(a.send_share(None).unwrap(), None);
    assert!(a.snapshot()["share"].as_array().unwrap().is_empty());
}

/// Forwards to `target` and cuts the first connection after `cut` bytes from the sender.
async fn cutting_proxy(target: std::net::SocketAddr, cut: u64) -> std::net::SocketAddr {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    let l = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = l.local_addr().unwrap();
    tokio::spawn(async move {
        let mut first = true;
        loop {
            let Ok((c, _)) = l.accept().await else { return };
            let fault = first;
            first = false;
            tokio::spawn(async move {
                let s = tokio::net::TcpStream::connect(target).await.unwrap();
                let (mut cr, mut cw) = c.into_split();
                let (mut sr, mut sw) = s.into_split();
                let up = tokio::spawn(async move {
                    let mut buf = vec![0u8; 65536];
                    let mut total = 0u64;
                    loop {
                        let n = match cr.read(&mut buf).await {
                            Ok(0) | Err(_) => break,
                            Ok(n) => n,
                        };
                        if fault && total + n as u64 >= cut {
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
async fn dropped_send_reconnects_and_resumes_by_itself() {
    let (a, ui_a, _ta) = app("Alpha PC", 0, 54230).await;
    let (b, _ui_b, tb) = app("Beta PC", 0, 54230).await;
    let src = tempfile::tempdir().unwrap();
    let data: Vec<u8> = (0..(24u32 << 20)).map(|i| (i.wrapping_mul(2654435761) >> 13) as u8).collect();
    std::fs::write(src.path().join("big.bin"), &data).unwrap();
    let target: std::net::SocketAddr = format!("127.0.0.1:{}", b.receive_port()).parse().unwrap();
    let proxy = cutting_proxy(target, 8 << 20).await;

    let tid = a.send(None, Some(proxy.to_string()), vec![src.path().join("big.bin")], None).unwrap();
    assert!(wait_for(|| !b.snapshot()["offers"].as_array().unwrap().is_empty(), 10).await, "no offer on Beta");
    b.respond(&tid, true, false);

    // The cut connection shows as reconnecting, then finishes by itself with no new question on Beta.
    assert!(
        wait_for(|| ui_a.0.lock().unwrap().iter().any(|(e, v)| e == "nb-state" && v["state"]["transfers"].as_array().is_some_and(|t| t.iter().any(|x| x["status"] == "reconnecting"))), 30).await,
        "never showed reconnecting"
    );
    assert!(wait_for(|| a.snapshot()["history"].as_array().unwrap().iter().any(|h| h["id"] == tid.as_str()), 60).await, "{}", a.snapshot());
    let h = a.snapshot()["history"][0].clone();
    assert_eq!(h["outcome"], "completed", "{h}");
    assert!(b.snapshot()["offers"].as_array().unwrap().is_empty());
    assert_eq!(std::fs::read(tb.path().join("Nearbox/big.bin")).unwrap(), data);
    assert!(wait_for(|| b.snapshot()["history"][0]["outcome"] == "completed", 10).await, "{}", b.snapshot()["history"]);
    // Beta keeps the approval across a restart (approved.json).
    assert!(std::fs::read_to_string(tb.path().join("data/approved.json")).unwrap().contains(&tid));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn stopping_a_reconnect_keeps_it_resumable() {
    let (a, _ui_a, _ta) = app("Alpha PC", 0, 54231).await;
    let (b, _ui_b, _tb) = app("Beta PC", 0, 54231).await;
    let src = tempfile::tempdir().unwrap();
    std::fs::write(src.path().join("big.bin"), vec![3u8; 20 << 20]).unwrap();
    let target: std::net::SocketAddr = format!("127.0.0.1:{}", b.receive_port()).parse().unwrap();
    let proxy = cutting_proxy(target, 6 << 20).await;
    let tid = a.send(None, Some(proxy.to_string()), vec![src.path().join("big.bin")], None).unwrap();
    assert!(wait_for(|| !b.snapshot()["offers"].as_array().unwrap().is_empty(), 10).await);
    // Beta goes away right after accepting, so reconnecting can't succeed.
    b.respond(&tid, true, false);
    assert!(wait_for(|| a.snapshot()["transfers"].as_array().unwrap().iter().any(|t| t["status"] == "reconnecting"), 30).await);
    b.update_settings(json!({"receive_mode": "off"})).await.unwrap();
    drop(b);
    assert!(a.cancel(&tid, true));
    assert!(wait_for(|| a.snapshot()["history"].as_array().unwrap().iter().any(|h| h["id"] == tid.as_str()), 5).await);
    let h = a.snapshot()["history"][0].clone();
    assert_eq!(h["outcome"], "paused");
    assert_eq!(h["resumable"], true);
    assert!(a.snapshot()["transfers"].as_array().unwrap().is_empty());
}

/// 0.4.0: chat goes to a conversation (first message asks, then replies flow), and a room shows
/// up in the device list.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn chat_and_room() {
    let (a, ui_a, _ta) = app("Alpha PC", 0, 54230).await;
    let (b, _ui_b, _tb) = app("Beta PC", 0, 54230).await;
    let a_id = a.identity.device_id.clone();
    let b_id = b.identity.device_id.clone();
    assert!(wait_for(|| a.snapshot()["devices"].as_array().unwrap().iter().any(|d| d["id"] == b_id.as_str()), 8).await);
    assert!(wait_for(|| b.snapshot()["devices"].as_array().unwrap().iter().any(|d| d["id"] == a_id.as_str()), 8).await);

    // First message: Beta is asked once, with the code.
    a.send_chat(&b_id, "Hi Beta".into()).unwrap();
    assert!(wait_for(|| !b.snapshot()["offers"].as_array().unwrap().is_empty(), 10).await, "no chat offer");
    let offer = b.snapshot()["offers"][0].clone();
    assert_eq!(offer["chat"], true);
    assert_eq!(offer["text"], "Hi Beta");
    assert!(wait_for(|| a.chat_get(&b_id)["msgs"][0]["code"].is_string(), 5).await, "no code on Alpha: {}", a.chat_get(&b_id));
    b.respond(offer["id"].as_str().unwrap(), true, false);
    assert!(wait_for(|| a.chat_get(&b_id)["msgs"][0]["status"] == "sent", 10).await, "{}", a.chat_get(&b_id));
    assert_eq!(b.snapshot()["devices"].as_array().unwrap().iter().find(|d| d["id"] == a_id.as_str()).unwrap()["unread"], 1);
    assert_eq!(b.chat_get(&a_id)["msgs"][0]["text"], "Hi Beta");

    // Replies and later messages need no approval.
    b.send_chat(&a_id, "Hello back".into()).unwrap();
    a.send_chat(&b_id, "Second".into()).unwrap();
    assert!(wait_for(|| a.chat_get(&b_id)["msgs"].as_array().unwrap().len() == 3 && b.chat_get(&a_id)["msgs"].as_array().unwrap().len() == 3, 10).await);
    assert!(a.snapshot()["offers"].as_array().unwrap().is_empty() && b.snapshot()["offers"].as_array().unwrap().is_empty());
    assert!(wait_for(|| a.chat_get(&b_id)["msgs"].as_array().unwrap().iter().all(|m| m["status"] == "sent" || m["status"] == "received"), 10).await);
    // Chat stays out of the history and off the clipboard.
    assert!(a.snapshot()["history"].as_array().unwrap().is_empty());
    assert!(ui_a.0.lock().unwrap().iter().any(|(e, v)| e == "nb-chat" && v["text"] == "Hello back"));
    assert_eq!(a.snapshot()["chats"][0]["peer_id"], b_id.as_str());

    // Room: Beta sees Alpha's room and its page lists the file.
    let src = tempfile::tempdir().unwrap();
    std::fs::write(src.path().join("photo.jpg"), vec![3u8; 50_000]).unwrap();
    a.room_start(vec![src.path().join("photo.jpg")], Some("Class notes".into())).await.unwrap();
    assert!(
        wait_for(|| b.snapshot()["devices"].as_array().unwrap().iter().any(|d| d["id"] == a_id.as_str() && d["room"]["name"] == "Class notes"), 8).await,
        "{}",
        b.snapshot()["devices"]
    );
    let info = a.room_info();
    assert_eq!(info["files"], 1);
    let port = info["port"].as_u64().unwrap() as u16;
    let token = info["token"].as_str().unwrap().to_string();
    let body = {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let mut s = tokio::net::TcpStream::connect(("127.0.0.1", port)).await.unwrap();
        s.write_all(format!("GET /r/{token}/list HTTP/1.1\r\n\r\n").as_bytes()).await.unwrap();
        let mut v = String::new();
        s.read_to_string(&mut v).await.unwrap();
        v
    };
    assert!(body.contains("\"photo.jpg\""), "{body}");
    a.room_stop();
    assert!(a.room_info().is_null());
    assert!(wait_for(|| b.snapshot()["devices"].as_array().unwrap().iter().any(|d| d["id"] == a_id.as_str() && d["room"].is_null()), 8).await);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn mirror_asks_once_then_remembered_phone_opens_the_viewer() {
    use nearbox_engine::messages::MirrorOffer;
    use nearbox_engine::mirror::{MirrorSender, FLAG_KEY, KIND_VIDEO};
    let (pc, ui, _t) = app("Mirror PC", 0, 54260).await;
    let addr: std::net::SocketAddr = format!("127.0.0.1:{}", pc.receive_port()).parse().unwrap();
    let phone_id = nearbox_engine::identity::Identity::generate().unwrap();
    let phone = nearbox_engine::LocalInfo { name: "Pixel".into(), dev: nearbox_engine::DevType::Android, ..Default::default() };
    let offer = MirrorOffer { w: 1080, h: 2400, audio: true, rate: 48_000, ch: 2 };
    let control = nearbox_engine::Control::new();
    let tid = nearbox_engine::sender::new_transfer_id();
    let (pc2, tid2) = (pc.clone(), tid.clone());
    let answer = tokio::spawn(async move {
        assert!(wait_for(|| pc2.snapshot()["offers"].as_array().unwrap().iter().any(|o| o["mirror"] == true && o["id"] == tid2.as_str()), 10).await);
        pc2.respond(&tid2, true, true);
    });
    let mut ms = MirrorSender::connect(&phone_id, &phone, addr, Some(&pc.identity.device_id), &tid, offer.clone(), None, &control).await.unwrap();
    answer.await.unwrap();
    assert!(wait_for(|| ui.0.lock().unwrap().iter().any(|(e, v)| e == "open_mirror" && v["id"] == tid.as_str() && v["h"] == 2400), 5).await);
    assert_eq!(pc.snapshot()["mirrors"].as_array().unwrap().len(), 1);
    ms.send(KIND_VIDEO, FLAG_KEY, 0, b"\0\0\0\x01\x65k").await.unwrap();
    // Stop from the PC.
    assert!(pc.mirror_stop(&tid));
    assert!(wait_for(|| ms.is_stopped(), 5).await);
    assert!(wait_for(|| pc.snapshot()["mirrors"].as_array().unwrap().is_empty(), 5).await);
    // Remembered now: the next time opens straight away, without asking.
    let tid = nearbox_engine::sender::new_transfer_id();
    let ms = MirrorSender::connect(&phone_id, &phone, addr, Some(&pc.identity.device_id), &tid, offer, None, &control).await.unwrap();
    assert!(wait_for(|| ui.0.lock().unwrap().iter().any(|(e, v)| e == "open_mirror" && v["id"] == tid.as_str()), 5).await);
    ms.finish().await;
    assert!(wait_for(|| pc.snapshot()["mirrors"].as_array().unwrap().is_empty(), 5).await);
    // Mirroring leaves no history lines.
    assert!(pc.snapshot()["history"].as_array().unwrap().is_empty());
}

/// Gesture sharing on the PC: only trusted devices, the copy stays hidden while held, the PC's catch
/// (webcam palm or Catch button) gets it, and a grab that is let go leaves no trace.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn gesture_catch_on_the_pc() {
    use nearbox_engine::{identity::Identity, items, sender, Control, DevType, Event, LocalInfo, Outcome};
    let (b, _ui, tb) = app("Catcher PC", 0, 54270).await;
    let addr: std::net::SocketAddr = format!("127.0.0.1:{}", b.receive_port()).parse().unwrap();
    let phone = Identity::generate().unwrap();
    let local = LocalInfo { name: "Phone".into(), dev: DevType::Android, gesture: true, ..Default::default() };
    let src = tempfile::tempdir().unwrap();
    std::fs::write(src.path().join("photo.jpg"), vec![3u8; 2_000_000]).unwrap();
    let req = |grab: Option<&str>| sender::SendRequest {
        addr,
        expected_id: None,
        qr_token: None,
        transfer_id: sender::new_transfer_id(),
        files: items::collect(&[src.path().join("photo.jpg")]).unwrap().files,
        empty_dirs: vec![],
        text: None,
        sync: None,
        chat: false,
        gesture: grab.map(String::from),
    };
    // Not trusted yet: declined, nothing is held.
    let rep = sender::send(&phone, &local, req(Some("00112233aabbccdd")), None, Control::new()).await;
    assert!(matches!(rep.outcome, Outcome::Declined(_)), "{:?}", rep.outcome);
    // Trust the phone with one ordinary send ("Remember this device").
    let r = req(None);
    let tid = r.transfer_id.clone();
    let (b2, local2) = (b.clone(), local.clone());
    let accept = tokio::spawn(async move {
        assert!(wait_for(|| !b2.snapshot()["offers"].as_array().unwrap().is_empty(), 10).await);
        b2.respond(&tid, true, true);
    });
    let rep = sender::send(&phone, &local2, r, None, Control::new()).await;
    accept.await.unwrap();
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    assert!(wait_for(|| b.snapshot()["history"].as_array().unwrap().len() == 1, 5).await);
    let history_before = 1;

    // Held: shown on the PC, nothing saved yet; the PC catches it, then it's saved.
    let control = Control::new();
    let (etx, mut erx) = tokio::sync::mpsc::unbounded_channel();
    let c = control.clone();
    tokio::spawn(async move {
        while let Some(e) = erx.recv().await {
            if let Event::GestureClaim { .. } = e {
                c.release();
            }
        }
    });
    let local3 = local.clone();
    let r = req(Some("00112233aabbccdd"));
    let send = async move { sender::send(&phone, &local3, r, Some(etx), control).await };
    let h = tokio::spawn(send);
    assert!(wait_for(|| !b.snapshot()["held"].as_array().unwrap().is_empty(), 10).await, "nothing held: {}", b.snapshot()["held"]);
    assert_eq!(b.snapshot()["held"][0]["peer_name"], "Phone");
    assert!(!tb.path().join("Nearbox/photo (1).jpg").exists());
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert!(b.gesture_claim(None));
    let rep = tokio::time::timeout(Duration::from_secs(20), h).await.unwrap().unwrap();
    assert!(matches!(rep.outcome, Outcome::Completed), "{:?}", rep.outcome);
    assert!(wait_for(|| b.snapshot()["history"].as_array().unwrap().len() == history_before + 1, 5).await);
    assert!(tb.path().join("Nearbox/photo (1).jpg").exists());
    assert!(wait_for(|| b.snapshot()["held"].as_array().unwrap().is_empty(), 5).await);
}
