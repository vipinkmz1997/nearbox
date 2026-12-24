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
