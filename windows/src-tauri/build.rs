fn main() {
    // Build time (Unix seconds), shown in Settings next to the version.
    let secs = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    println!("cargo:rustc-env=NEARBOX_BUILD_TIME={secs}");
    tauri_build::build()
}
