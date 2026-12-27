use std::path::{Path, PathBuf};
use std::process::Command;

/// Gesture sharing on the PC: MediaPipe's hand tracker for the web (Apache 2.0) and its hand model.
/// They are fetched once at build time, checked against fixed checksums, and built into the app, so
/// the app itself never goes online. They are not kept in the repository (about 22 MB).
const TASKS_VISION: &str = "https://registry.npmjs.org/@mediapipe/tasks-vision/-/tasks-vision-1.5.0.tgz";
const MODEL: &str = "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task";
const FILES: &[(&str, &str, &str)] = &[
    // (file in the npm package, name in ui/vendor/mediapipe, sha256)
    ("package/vision_bundle.mjs", "vision_bundle.js", "841243fae6e875aabc14ee1578edb8ca3eb718aaa2914685dedb9ad198a5e43e"),
    ("package/wasm/vision_wasm_internal.js", "vision_wasm_internal.js", "67b4ad679449712b3711f2979a580f893980e05e6ccec74c89149094387ed8b4"),
    ("package/wasm/vision_wasm_internal.wasm", "vision_wasm_internal.wasm", "19a52123f13011bc106556d5c40f5deda922e01220ebb9acca9b2c7292bd0122"),
];
const MODEL_SHA: &str = "fbc2a30080c3c557093b5ddfc334698132eb341044ccee322ccf8bcf3607cde1";

fn sha(p: &Path) -> Option<String> {
    let b = std::fs::read(p).ok()?;
    Some(ring::digest::digest(&ring::digest::SHA256, &b).as_ref().iter().map(|x| format!("{x:02x}")).collect())
}

fn fetch(url: &str, to: &Path) {
    let ok = Command::new("curl").args(["-sSfL", "--retry", "3", "-o"]).arg(to).arg(url).status().map(|s| s.success()).unwrap_or(false);
    assert!(ok, "could not download {url} (needed once to build gesture sharing)");
}

fn vendor() {
    let dir = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap()).join("../ui/vendor/mediapipe");
    std::fs::create_dir_all(&dir).unwrap();
    let have = |name: &str, want: &str| sha(&dir.join(name)).as_deref() == Some(want);
    if !FILES.iter().all(|(_, n, h)| have(n, h)) {
        let tmp = std::env::temp_dir().join(format!("nearbox-mp-{}", std::process::id()));
        std::fs::create_dir_all(&tmp).unwrap();
        let tgz = tmp.join("tv.tgz");
        fetch(TASKS_VISION, &tgz);
        let ok = Command::new("tar").arg("-xzf").arg(&tgz).arg("-C").arg(&tmp).status().map(|s| s.success()).unwrap_or(false);
        assert!(ok, "could not unpack {}", tgz.display());
        for (src, name, h) in FILES {
            let from = tmp.join(src);
            assert_eq!(sha(&from).as_deref(), Some(*h), "{src} doesn't match its checksum");
            std::fs::copy(&from, dir.join(name)).unwrap();
        }
        let _ = std::fs::remove_dir_all(&tmp);
    }
    if !have("hand_landmarker.task", MODEL_SHA) {
        let to = dir.join("hand_landmarker.task");
        fetch(MODEL, &to);
        assert!(have("hand_landmarker.task", MODEL_SHA), "the hand model doesn't match its checksum");
    }
}

fn main() {
    vendor();
    // Build time (Unix seconds), shown in Settings next to the version.
    let secs = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    println!("cargo:rustc-env=NEARBOX_BUILD_TIME={secs}");
    tauri_build::build()
}
