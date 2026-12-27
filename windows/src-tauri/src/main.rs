// Nearbox for Windows: a thin Tauri shell around `nearbox-app`.
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod hotspot;

use std::path::PathBuf;
use std::sync::{Arc, Mutex};

use nearbox_app::{App, Options, Ui};
use serde_json::{json, Value};
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Emitter, Manager, State, UserAttentionType, WindowEvent};
use tauri_plugin_clipboard_manager::ClipboardExt;
use tauri_plugin_dialog::DialogExt;

struct TauriUi(AppHandle);

impl Ui for TauriUi {
    fn emit(&self, event: &str, payload: Value) {
        let _ = self.0.emit(event, payload);
    }
    fn attention(&self) {
        show_main(&self.0, true);
    }
    fn set_clipboard(&self, text: &str) -> bool {
        self.0.clipboard().write_text(text.to_string()).is_ok()
    }
    fn notify_chat(&self, from: &str, _text: &str) {
        // Flash the taskbar button; the window shows the message and an unread count.
        if let Some(w) = self.0.get_webview_window("main") {
            if !w.is_focused().unwrap_or(false) {
                let _ = w.request_user_attention(Some(UserAttentionType::Informational));
            }
        }
        if let Some(t) = self.0.tray_by_id("main") {
            let _ = t.set_tooltip(Some(format!("Nearbox: new message from {from}")));
        }
    }
    fn open_mirror(&self, id: &str, name: &str, url: &str, w: u32, h: u32) {
        let app = self.0.clone();
        let label = format!("mirror-{id}");
        let title = format!("{name} · Nearbox");
        let (w, h) = (w.max(1) as f64, h.max(1) as f64);
        // The page comes from Nearbox's own local stream server (127.0.0.1), so it reads the stream
        // from its own address. Only that page, with its random key, is ever opened here.
        let Ok(url) = url.parse::<tauri::Url>() else { return };
        if url.host_str() != Some("127.0.0.1") {
            return;
        }
        tauri::async_runtime::spawn(async move {
            if app.get_webview_window(&label).is_some() {
                return;
            }
            // Fit the phone's picture in most of the screen, keeping its shape.
            let (mut max_w, mut max_h) = (1600.0, 900.0);
            if let Ok(Some(m)) = app.primary_monitor() {
                let s = m.size().to_logical::<f64>(m.scale_factor());
                max_w = s.width * 0.9;
                max_h = s.height * 0.85;
            }
            let scale = (max_w / w).min(max_h / h).min(1.0);
            let built = tauri::WebviewWindowBuilder::new(&app, &label, tauri::WebviewUrl::External(url))
                .title(title)
                .inner_size((w * scale).max(320.0), (h * scale).max(320.0))
                .min_inner_size(240.0, 240.0)
                .center()
                .focused(true)
                .build();
            if let Err(e) = built {
                log::warn!("can't open the mirroring window: {e}");
            }
        });
    }
    fn mirror_window(&self, id: &str, action: &str) {
        let Some(w) = self.0.get_webview_window(&format!("mirror-{id}")) else { return };
        match action {
            "fullscreen" => {
                let on = w.is_fullscreen().unwrap_or(false);
                let _ = w.set_fullscreen(!on);
            }
            "exit-fullscreen" => {
                let _ = w.set_fullscreen(false);
            }
            "close" => {
                let _ = w.close();
            }
            _ => {}
        }
    }
}

/// Paths after `--send` (Explorer's "Send with Nearbox" passes the selected items).
fn share_args(args: &[String]) -> Vec<PathBuf> {
    match args.iter().position(|a| a == "--send") {
        Some(i) => args[i + 1..].iter().filter(|a| !a.starts_with("--")).map(PathBuf::from).collect(),
        None => vec![],
    }
}

fn show_main(app: &AppHandle, attention: bool) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.unminimize();
        let _ = w.show();
        let _ = w.set_focus();
        if attention {
            let _ = w.request_user_attention(Some(UserAttentionType::Critical));
        }
    }
}

struct AppState {
    app: Arc<App>,
    hotspot: Mutex<Option<hotspot::Hotspot>>,
}

type Res<T> = Result<T, String>;

#[tauri::command]
async fn get_state(app: AppHandle, st: State<'_, AppState>) -> Res<Value> {
    let a = &st.app;
    let link = a.pair_link(None);
    let mut v = a.snapshot();
    v["pair"] = json!({ "link": link, "svg": a.qr_svg(&link) });
    v["hotspot"] = st.hotspot.lock().unwrap().as_ref().map(|h| h.info()).unwrap_or(Value::Null);
    v["hotspot_supported"] = json!(hotspot::SUPPORTED);
    v["app"] = json!({
        "version": app.package_info().version.to_string(),
        "built": env!("NEARBOX_BUILD_TIME").parse::<u64>().unwrap_or(0),
    });
    Ok(v)
}

#[tauri::command]
async fn pick_files(app: AppHandle) -> Res<Vec<String>> {
    let picked = app.dialog().file().set_title("Choose files to send").blocking_pick_files();
    Ok(picked.unwrap_or_default().into_iter().filter_map(|p| p.into_path().ok()).map(|p| p.to_string_lossy().into_owned()).collect())
}

#[tauri::command]
async fn pick_folder(app: AppHandle, title: Option<String>) -> Res<Option<String>> {
    let picked = app.dialog().file().set_title(title.unwrap_or_else(|| "Choose a folder".into())).blocking_pick_folder();
    Ok(picked.and_then(|p| p.into_path().ok()).map(|p| p.to_string_lossy().into_owned()))
}

#[tauri::command]
async fn send_paths(st: State<'_, AppState>, peer_id: Option<String>, address: Option<String>, paths: Vec<String>) -> Res<String> {
    st.app.send(peer_id, address, paths.into_iter().map(PathBuf::from).collect(), None)
}

#[tauri::command]
async fn respond(st: State<'_, AppState>, id: String, accept: bool, remember: bool, auto: Option<bool>) -> Res<()> {
    st.app.respond_with(&id, accept, remember, auto.unwrap_or(false));
    Ok(())
}

#[tauri::command]
async fn send_text(st: State<'_, AppState>, peer_id: Option<String>, address: Option<String>, text: String) -> Res<String> {
    st.app.send_text(peer_id, address, text)
}

#[tauri::command]
async fn chat_send(st: State<'_, AppState>, peer_id: String, text: String) -> Res<String> {
    st.app.send_chat(&peer_id, text)
}

#[tauri::command]
async fn chat_get(app: AppHandle, st: State<'_, AppState>, peer_id: String) -> Res<Value> {
    if let Some(t) = app.tray_by_id("main") {
        let _ = t.set_tooltip(Some("Nearbox"));
    }
    Ok(st.app.chat_get(&peer_id))
}

#[tauri::command]
async fn chat_retry(st: State<'_, AppState>, peer_id: String, msg_id: String) -> Res<String> {
    st.app.chat_retry(&peer_id, &msg_id)
}

#[tauri::command]
async fn chat_clear(st: State<'_, AppState>, peer_id: String) -> Res<()> {
    st.app.chat_clear(&peer_id);
    Ok(())
}

#[tauri::command]
async fn room_start(st: State<'_, AppState>, paths: Vec<String>, name: Option<String>) -> Res<()> {
    st.app.room_start(paths.into_iter().map(PathBuf::from).collect(), name).await
}

#[tauri::command]
async fn room_stop(st: State<'_, AppState>) -> Res<()> {
    st.app.room_stop();
    Ok(())
}

/// The open room with a QR code for its page. On the PC's own network the code uses that address,
/// and a second code lets phones join the network first.
#[tauri::command]
async fn room_info(st: State<'_, AppState>, host: Option<String>) -> Res<Value> {
    let a = &st.app;
    let mut v = a.room_info();
    if v.is_null() {
        return Ok(v);
    }
    let hs = st.hotspot.lock().unwrap().as_ref().map(|h| (h.ssid.clone(), h.password.clone()));
    let first = v["urls"].get(0).and_then(|u| u.as_str()).and_then(|u| u.strip_prefix("http://")).and_then(|u| u.split(':').next()).map(String::from);
    let ip = host.or_else(|| hs.as_ref().map(|_| hotspot::HOST_IP.to_string())).or(first).unwrap_or_else(|| "127.0.0.1".into());
    let url = a.room_url(&ip).unwrap_or_default();
    v["svg"] = json!(a.qr_svg(&url));
    v["url"] = json!(url);
    if let Some((s, k)) = hs {
        let e = |x: &str| x.replace('\\', "\\\\").replace(';', "\\;").replace(',', "\\,").replace(':', "\\:").replace('"', "\\\"");
        let wifi = format!("WIFI:T:WPA;S:{};P:{};;", e(&s), e(&k));
        v["wifi"] = json!({ "ssid": s, "password": k, "svg": a.qr_svg(&wifi) });
    }
    Ok(v)
}

#[tauri::command]
async fn read_clipboard(app: AppHandle) -> Res<String> {
    Ok(app.clipboard().read_text().unwrap_or_default())
}

#[tauri::command]
async fn copy_text(app: AppHandle, text: String) -> Res<()> {
    app.clipboard().write_text(text).map_err(|e| e.to_string())
}

#[tauri::command]
async fn set_auto_accept(st: State<'_, AppState>, id: String, on: bool) -> Res<()> {
    st.app.set_auto_accept(&id, on);
    Ok(())
}

#[tauri::command]
async fn trust(st: State<'_, AppState>, id: String, auto: bool) -> Res<()> {
    st.app.trust(&id, auto)
}

#[tauri::command]
async fn send_share(st: State<'_, AppState>, peer_id: Option<String>) -> Res<Option<String>> {
    st.app.send_share(peer_id)
}

#[tauri::command]
async fn sync_set(st: State<'_, AppState>, folder: String, device_id: String) -> Res<()> {
    st.app.set_sync(PathBuf::from(folder), &device_id)
}

#[tauri::command]
async fn sync_pause(st: State<'_, AppState>, paused: bool) -> Res<()> {
    st.app.pause_sync(paused);
    Ok(())
}

#[tauri::command]
async fn sync_stop(st: State<'_, AppState>) -> Res<()> {
    st.app.stop_sync();
    Ok(())
}

#[tauri::command]
async fn sync_now(st: State<'_, AppState>) -> Res<()> {
    st.app.sync_now();
    Ok(())
}

/// Opens a link from received text in the default browser (http and https only).
#[tauri::command]
async fn open_link(url: String) -> Res<()> {
    if !(url.starts_with("https://") || url.starts_with("http://")) || url.chars().any(|c| c.is_whitespace() || c == '"') {
        return Err("That isn't a web link.".into());
    }
    #[cfg(windows)]
    std::process::Command::new("rundll32").args(["url.dll,FileProtocolHandler", &url]).spawn().map_err(|e| e.to_string())?;
    #[cfg(not(windows))]
    std::process::Command::new("xdg-open").arg(&url).spawn().map_err(|e| e.to_string())?;
    Ok(())
}

#[tauri::command]
async fn mirror_stop(st: State<'_, AppState>, id: String) -> Res<bool> {
    Ok(st.app.mirror_stop(&id))
}

/// Gesture sharing: catch a file a trusted device is holding (webcam palm or the Catch button).
#[tauri::command]
async fn gesture_claim(st: State<'_, AppState>, id: Option<String>) -> Res<bool> {
    Ok(st.app.gesture_claim(id.as_deref()))
}

#[tauri::command]
async fn cancel(st: State<'_, AppState>, id: String, pause: bool) -> Res<bool> {
    Ok(st.app.cancel(&id, pause))
}

#[tauri::command]
async fn resume(st: State<'_, AppState>, id: String) -> Res<String> {
    st.app.resume(&id)
}

#[tauri::command]
async fn add_manual(st: State<'_, AppState>, input: String) -> Res<()> {
    st.app.add_manual(&input)
}

#[tauri::command]
async fn update_settings(st: State<'_, AppState>, patch: Value) -> Res<()> {
    st.app.update_settings(patch).await
}

#[tauri::command]
async fn forget(st: State<'_, AppState>, id: String) -> Res<()> {
    st.app.forget(&id);
    Ok(())
}

#[tauri::command]
async fn clear_history(st: State<'_, AppState>) -> Res<()> {
    st.app.clear_history();
    Ok(())
}

/// Opens a folder, or shows a file selected in Explorer.
#[tauri::command]
async fn open_path(path: String, select: bool) -> Res<()> {
    let p = PathBuf::from(&path);
    #[cfg(windows)]
    {
        let mut c = std::process::Command::new("explorer");
        if select {
            c.arg(format!("/select,{}", p.display()));
        } else {
            c.arg(&p);
        }
        c.spawn().map_err(|e| e.to_string())?;
    }
    #[cfg(not(windows))]
    {
        let _ = select;
        std::process::Command::new("xdg-open").arg(&p).spawn().map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tauri::command]
async fn hotspot_start(st: State<'_, AppState>) -> Res<Value> {
    let mut guard = st.hotspot.lock().unwrap();
    if guard.is_none() {
        *guard = Some(hotspot::Hotspot::start()?);
    }
    let h = guard.as_ref().unwrap();
    let link = format!("{}&s={}&k={}", st.app.pair_link(Some(hotspot::HOST_IP)), h.ssid, h.password);
    let mut info = h.info();
    info["link"] = json!(link);
    info["svg"] = json!(st.app.qr_svg(&link));
    Ok(info)
}

#[tauri::command]
async fn hotspot_stop(st: State<'_, AppState>) -> Res<()> {
    st.hotspot.lock().unwrap().take();
    Ok(())
}

fn device_name() -> String {
    std::env::var("COMPUTERNAME")
        .ok()
        .filter(|n| !n.is_empty())
        .map(|n| {
            // DESKTOP-AB12CD -> keep as is, but make all-caps names friendlier.
            let lower = n.to_lowercase();
            let mut c = lower.chars();
            match c.next() {
                Some(f) => f.to_uppercase().collect::<String>() + c.as_str(),
                None => n,
            }
        })
        .unwrap_or_else(|| "My PC".into())
}

fn main() {
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, args, _cwd| {
            show_main(app, false);
            let paths = share_args(&args);
            if !paths.is_empty() {
                if let Some(st) = app.try_state::<AppState>() {
                    st.app.queue_share(paths);
                }
            }
        }))
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_clipboard_manager::init())
        .setup(|app| {
            let handle = app.handle().clone();
            let data_dir = app.path().app_data_dir()?;
            let downloads = app.path().download_dir().unwrap_or_else(|_| data_dir.clone());
            let opts = Options::new(data_dir, downloads.join("Nearbox"), device_name());
            let ui = Arc::new(TauriUi(handle.clone()));
            let core = tauri::async_runtime::block_on(App::start(opts, ui)).map_err(|e| -> Box<dyn std::error::Error> { e.into() })?;
            let first = share_args(&std::env::args().collect::<Vec<_>>());
            if !first.is_empty() {
                core.queue_share(first);
            }
            app.manage(AppState { app: core, hotspot: Mutex::new(None) });

            let open = MenuItem::with_id(app, "open", "Open Nearbox", true, None::<&str>)?;
            let quit = MenuItem::with_id(app, "quit", "Quit", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&open, &quit])?;
            let mut tray = TrayIconBuilder::with_id("main").tooltip("Nearbox").menu(&menu).show_menu_on_left_click(false);
            if let Some(icon) = app.default_window_icon() {
                tray = tray.icon(icon.clone());
            }
            tray.on_menu_event(|app, e| match e.id.as_ref() {
                "open" => show_main(app, false),
                "quit" => app.exit(0),
                _ => {}
            })
            .on_tray_icon_event(|tray, e| {
                if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = e {
                    show_main(tray.app_handle(), false);
                }
            })
            .build(app)?;
            Ok(())
        })
        .on_window_event(|window, event| {
            if let Some(id) = window.label().strip_prefix("mirror-") {
                // Closing a phone's screen stops the mirroring.
                if let WindowEvent::Destroyed = event {
                    if let Some(st) = window.app_handle().try_state::<AppState>() {
                        st.app.mirror_stop(id);
                    }
                }
                return;
            }
            // Closing the window keeps Nearbox in the tray so it can still receive.
            if let WindowEvent::CloseRequested { api, .. } = event {
                let _ = window.hide();
                api.prevent_close();
            }
        })
        .invoke_handler(tauri::generate_handler![
            get_state,
            pick_files,
            pick_folder,
            send_paths,
            respond,
            cancel,
            resume,
            add_manual,
            update_settings,
            gesture_claim,
            forget,
            clear_history,
            open_path,
            hotspot_start,
            hotspot_stop,
            send_text,
            read_clipboard,
            copy_text,
            set_auto_accept,
            trust,
            send_share,
            sync_set,
            sync_pause,
            sync_stop,
            sync_now,
            chat_send,
            chat_get,
            chat_retry,
            chat_clear,
            room_start,
            room_stop,
            room_info,
            open_link,
            mirror_stop
        ])
        .run(tauri::generate_context!())
        .expect("error while running Nearbox");
}
