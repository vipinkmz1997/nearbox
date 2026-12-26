// Fake Tauri bridge with sample data, so the Windows UI can be rendered in a normal browser
// (used by tools/ui-preview/shoot.mjs in CI to take screenshots).
(function () {
  const scene = new URLSearchParams(location.search).get("scene") || "home";
  const now = Date.now();
  const qr = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 29 29"><rect width="29" height="29" fill="#fff"/>' +
    Array.from({ length: 140 }, (_, i) => `<rect x="${(i * 7) % 27 + 1}" y="${Math.floor(i / 5.2) % 27 + 1}" width="1" height="1" fill="#0b1220"/>`).join("") +
    '<rect x="1" y="1" width="7" height="7" fill="none" stroke="#0b1220"/><rect x="21" y="1" width="7" height="7" fill="none" stroke="#0b1220"/><rect x="1" y="21" width="7" height="7" fill="none" stroke="#0b1220"/></svg>';
  const state = {
    me: { id: "ab".repeat(32), short_id: "abab-abab", name: "Vipin-PC", port: 53870, addresses: ["192.168.1.23"] },
    settings: { name: "Vipin-PC", receive_dir: "C:\\Users\\Vipin\\Downloads\\Nearbox", receive_mode: "everyone", theme: scene.includes("dark") ? "dark" : "light", trusted: [{ id: "cd".repeat(32), name: "Pixel 8", dev: "android", auto_accept: true }] },
    devices: scene === "empty" ? [] : [
      { id: "cd".repeat(32), name: "Pixel 8", dev: "android", ip: "192.168.1.42", port: 53870, trusted: true, manual: false, receiving: true, unread: scene === "home" ? 2 : 0 },
      { id: "ef".repeat(32), name: "Galaxy Tab S9", dev: "android", ip: "192.168.1.51", port: 53870, trusted: false, manual: false, receiving: true,
        room: scene === "home" ? { name: "Physics class notes", url: "http://192.168.1.51:53872/r/" + "a".repeat(32) + "/", files: 12 } : null },
    ],
    offers: scene === "offer-mirror" ? [{ id: "9".repeat(32), peer_id: "ef".repeat(32), peer_name: "Galaxy Tab S9", peer_dev: "android", peer_short_id: "efef-efef", sas: "530118", trusted: false, qr_verified: false, files: 0, bytes: 0, have_bytes: 0, sample: [], folders: [], text: null, text_len: 0, sync: null, mirror: true }]
      : scene === "offer-text" ? [{ id: "7".repeat(32), peer_id: "cd".repeat(32), peer_name: "Pixel 8", peer_dev: "android", peer_short_id: "cdcd-cdcd", sas: "000000", trusted: true, qr_verified: false, files: 0, bytes: 0, have_bytes: 0, sample: [], folders: [], text: "https://maps.app.goo.gl/abc123 meet here at 7", text_len: 45, sync: null }]
      : scene.startsWith("offer") ? [{ id: "1".repeat(32), peer_id: "ef".repeat(32), peer_name: "Galaxy Tab S9", peer_dev: "android", peer_short_id: "efef-efef", sas: "482913", trusted: false, qr_verified: false, files: 14, bytes: 1834000000, have_bytes: 0, sample: ["Goa trip/IMG_2041.jpg", "Goa trip/IMG_2042.jpg", "Goa trip/VID_2043.mp4", "Goa trip/IMG_2044.jpg", "Goa trip/IMG_2045.jpg", "Goa trip/IMG_2046.jpg"], folders: ["Goa trip"], text: null, text_len: 0, sync: null }] : [],
    transfers: scene === "empty" ? [] : [
      { id: "2".repeat(32), direction: "send", peer_id: "cd".repeat(32), peer_name: "Pixel 8", peer_dev: "android", status: "transferring", sas: null, bytes_done: 1288000000, bytes_total: 2140000000, files_done: 2, files_total: 5, current_file: "Videos/Wedding 4K.mp4", speed_bps: 61400000 },
      scene.startsWith("multi")
        ? { id: "3".repeat(32), direction: "send", peer_id: "ef".repeat(32), peer_name: "Galaxy Tab S9", peer_dev: "android", status: "reconnecting", sas: null, bytes_done: 640000000, bytes_total: 2140000000, files_done: 1, files_total: 5, current_file: "", speed_bps: 0 }
        : { id: "3".repeat(32), direction: "send", peer_id: "ef".repeat(32), peer_name: "Galaxy Tab S9", peer_dev: "android", status: "waiting", sas: "107365", bytes_done: 0, bytes_total: 52000000, files_done: 0, files_total: 3, current_file: "", speed_bps: 0 },
    ],
    history: scene === "empty" ? [] : [
      { id: "4".repeat(32), direction: "receive", peer_id: "cd".repeat(32), peer_name: "Pixel 8", peer_dev: "android", files: 23, bytes: 412000000, outcome: "completed", detail: null, time_ms: now - 5 * 60000, names: ["Camera/IMG_1024.jpg", "Camera/IMG_1025.jpg"], folder: "C:\\Users\\Vipin\\Downloads\\Nearbox", paths: [], addr: null, resumable: false },
      { id: "5".repeat(32), direction: "send", peer_id: "cd".repeat(32), peer_name: "Pixel 8", peer_dev: "android", files: 1, bytes: 98000000, outcome: "paused", detail: null, time_ms: now - 40 * 60000, names: [], folder: null, paths: ["C:\\x.apk"], addr: "192.168.1.42:53870", resumable: true },
      { id: "8".repeat(32), direction: "receive", peer_id: "cd".repeat(32), peer_name: "Pixel 8", peer_dev: "android", files: 0, bytes: 0, outcome: "completed", detail: null, time_ms: now - 9 * 60000, names: [], folder: null, paths: [], addr: null, resumable: false, text: "https://example.com/menu for tonight", sync: null },
      { id: "6".repeat(32), direction: "send", peer_id: "ef".repeat(32), peer_name: "Galaxy Tab S9", peer_dev: "android", files: 2, bytes: 5300000, outcome: "completed", detail: null, time_ms: now - 26 * 3600000, names: ["Invoice March.pdf", "Notes.docx"], folder: null, paths: [], addr: null, resumable: false },
    ],
    pair: { link: "nearbox://pair?v=1", svg: qr },
    share: scene === "share" ? ["C:\\Users\\Vipin\\Pictures\\Goa\\IMG_2041.jpg", "C:\\Users\\Vipin\\Pictures\\Goa\\IMG_2042.jpg", "C:\\Users\\Vipin\\Documents\\Trip plan.pdf"] : [],
    sync: scene === "empty" ? null : { folder: "C:\\Users\\Vipin\\Pictures\\Camera", name: "Camera", device_id: "cd".repeat(32), device_name: "Pixel 8", paused: scene === "sync-paused", online: true,
      status: { running: null, last_ms: now - 2 * 60000, last_files: 4, synced: 1284, error: null } },
    hotspot: null, hotspot_supported: true,
    chats: scene === "empty" ? [] : [{ peer_id: "cd".repeat(32), name: "Pixel 8", dev: "android", unread: 2, last: "On my way, 5 min", last_out: false, time_ms: now - 60000, online: true }],
    mirrors: scene === "mirror" ? [{ id: "a".repeat(32), peer_id: "cd".repeat(32), peer_name: "Pixel 8", w: 1080, h: 2400, audio: true, url: "", started_ms: now - 3 * 60000 }] : [],
    room: scene === "room" ? { name: "Team offsite photos", files: 248, bytes: 3120000000 } : null,
    app: { version: "0.4.0", built: Math.floor(now / 1000) - 3600 },
  };
  const handlers = {};
  window.__TAURI__ = {
    core: { invoke: async (cmd) => (cmd === "get_state" ? JSON.parse(JSON.stringify(state)) : cmd === "pick_files" ? [] : cmd === "read_clipboard" ? "https://example.com/copied-link"
      : cmd === "room_info" && state.room ? { name: state.room.name, files: 248, bytes: 3120000000, port: 53872, token: "b".repeat(32), url: "http://192.168.1.20:53872/r/" + "b".repeat(32) + "/",
          urls: ["http://192.168.1.20:53872/r/" + "b".repeat(32) + "/"], visitors: 17, downloads: 63, active: 3, sent: 1840000000, svg: state.pair.svg }
      : cmd === "chat_get" ? { peer_id: "cd".repeat(32), name: "Pixel 8", dev: "android", online: true, msgs: [
          { id: "1", out: true, text: "Are you still at the venue?", time_ms: now - 600000, status: "sent" },
          { id: "2", out: false, text: "Yes, near the stage on the left", time_ms: now - 540000, status: "received" },
          { id: "3", out: true, text: "Coming over. Sending you the slides too", time_ms: now - 120000, status: "sent" },
          { id: "4", out: false, text: "On my way, 5 min", time_ms: now - 60000, status: "received" },
          { id: "5", out: true, text: "Great", time_ms: now - 20000, status: "failed" }] }
      : null) },
    event: { listen: async (name, fn) => { (handlers[name] ||= []).push(fn); return () => {}; } },
  };
  // Lets tests fire backend events, e.g. __emit("nb-progress", {...}).
  window.__emit = (name, payload) => (handlers[name] || []).forEach((fn) => fn({ payload }));
  window.__STATE__ = state;
  window.__SCENE__ = scene;
})();
