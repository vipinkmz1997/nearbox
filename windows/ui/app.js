// Nearbox for Windows: UI. Talks to the Rust side through Tauri commands and events.
"use strict";

const T = window.__TAURI__;
const invoke = (cmd, args) => T.core.invoke(cmd, args || {});
const listen = (ev, f) => T.event.listen(ev, f);

const $ = (id) => document.getElementById(id);
const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

const ICONS = {
  pc: '<svg viewBox="0 0 24 24"><rect x="3" y="4" width="18" height="12" rx="2"/><path d="M8 20h8M12 16v4"/></svg>',
  android: '<svg viewBox="0 0 24 24"><rect x="6" y="2" width="12" height="20" rx="3"/><path d="M11 18h2"/></svg>',
  up: '<svg viewBox="0 0 24 24"><path d="M12 19V5M5 12l7-7 7 7"/></svg>',
  down: '<svg viewBox="0 0 24 24"><path d="M12 5v14M19 12l-7 7-7-7"/></svg>',
  screen: '<svg viewBox="0 0 24 24"><rect x="2" y="4" width="13" height="10" rx="2"/><rect x="15" y="8" width="7" height="13" rx="2"/><path d="M6 18h5"/></svg>',
};

let S = null; // last state from Rust
let selected = new Set(); // devices to send to: one by a click, several with Ctrl+click or the tick
let pendingPaths = []; // chosen files waiting for a device
let hoverDevice = null;

function fmtBytes(n) {
  if (!n && n !== 0) return "";
  const u = ["B", "KB", "MB", "GB", "TB"];
  let i = 0;
  let v = n;
  while (v >= 1000 && i < u.length - 1) { v /= 1000; i++; }
  return (i === 0 ? v : v.toFixed(v < 10 ? 2 : v < 100 ? 1 : 0)) + " " + u[i];
}
function fmtSpeed(bps) { return bps > 0 ? (bps / 1e6).toFixed(bps < 1e7 ? 1 : 0) + " MB/s" : ""; }
function fmtEta(left, bps) {
  if (!(bps > 0) || left <= 0) return "";
  const s = Math.round(left / bps);
  if (s < 60) return s + " s left";
  if (s < 3600) return Math.floor(s / 60) + " min " + (s % 60) + " s left";
  return Math.floor(s / 3600) + " h " + Math.floor((s % 3600) / 60) + " min left";
}
function ago(ms) {
  const s = Math.max(0, (Date.now() - ms) / 1000);
  if (s < 60) return "just now";
  if (s < 3600) return Math.floor(s / 60) + " min ago";
  if (s < 86400) return Math.floor(s / 3600) + " h ago";
  return new Date(ms).toLocaleDateString();
}
function code(sas) { return sas ? sas.slice(0, 3) + " " + sas.slice(3) : ""; }

function toast(msg, ms = 3800) {
  const el = document.createElement("div");
  el.className = "toast";
  el.textContent = msg;
  $("toasts").appendChild(el);
  setTimeout(() => el.remove(), ms);
}

function applyTheme() {
  const t = S?.settings?.theme || "system";
  const dark = t === "dark" || (t === "system" && matchMedia("(prefers-color-scheme: dark)").matches);
  document.documentElement.classList.toggle("dark", dark);
}
matchMedia("(prefers-color-scheme: dark)").addEventListener("change", applyTheme);

// ---------- rendering ----------

function renderTop() {
  const me = S.me;
  const addr = me.addresses?.[0] ? " · " + me.addresses[0] : "";
  $("me").textContent = me.name + addr;
  const mode = S.settings.receive_mode;
  const label = { everyone: "Ready to receive", trusted: "Trusted devices only", off: "Not receiving" }[mode];
  const dot = { everyone: "dot", trusted: "dot trusted", off: "dot off" }[mode];
  $("statusPill").innerHTML = `<span class="${dot}"></span>${esc(label)}`;
  $("recvMode").textContent = mode === "off" ? "Receiving is off" : "";
  $("saveDirBtn").textContent = S.settings.receive_dir;
  $("saveDirBtn").title = S.settings.receive_dir;
  setHtml($("qr"), S.pair?.svg || "");
  const unread = (S.chats || []).reduce((a, c) => a + (c.unread || 0), 0);
  $("chatCount").textContent = unread > 99 ? "99+" : String(unread);
  $("chatCount").classList.toggle("hidden", !unread);
}

function renderDevices() {
  const el = $("devices");
  const list = S.devices || [];
  for (const id of [...selected]) if (!list.some((d) => d.id === id)) selected.delete(id);
  if (!selected.size && list.length === 1) selected.add(list[0].id);
  if (!list.length) {
    setHtml(el, `<div class="empty"><div class="radar"><span></span><span></span><span></span><i></i></div>
      <div><div class="strong" style="color:var(--text)">Looking for devices…</div>
      <div class="small">Open Nearbox on your phone. Both need to be on the same Wi-Fi, or use “Connect directly”.</div></div></div>`);
  } else {
    const changed = setHtml(el, list.map((d) => `
      <div class="device ${selected.has(d.id) ? "selected" : ""}" data-id="${esc(d.id)}" title="${esc(d.ip)}">
        ${list.length > 1 ? `<span class="tick" role="checkbox" aria-checked="${selected.has(d.id)}" title="Also send to ${esc(d.name)}"></span>` : ""}
        ${d.trusted ? '<span class="badge">TRUSTED</span>' : ""}
        <div class="avatar">${d.dev === "android" ? ICONS.android : ICONS.pc}</div>
        <div class="name">${esc(d.name)}</div>
        <div class="sub">${d.receiving ? '<span class="dot"></span> Ready' : '<span class="dot off"></span> Not receiving'}</div>
        ${d.room ? `<div class="room-line" title="${esc(d.room.name)}">Room: ${esc(d.room.name)}</div>` : ""}
        ${d.unread ? `<span class="unread">${d.unread}</span>` : ""}
        <div class="dev-actions">
          ${d.receiving ? `<button data-chat="${esc(d.id)}" title="Send a message">${d.room ? "Chat" : "Message"}</button>` : ""}
          ${d.room ? `<button data-link="${esc(d.room.url)}" title="Open ${esc(d.name)}'s room in your browser">Room</button>` : ""}
        </div>
      </div>`).join(""));
    if (changed) el.querySelectorAll(".device").forEach((c) => c.addEventListener("click", (e) => {
      if (e.target.closest(".dev-actions button")) return;
      const id = c.dataset.id;
      // Ctrl+click or the tick adds or removes a device; a plain click picks just that one.
      if (e.ctrlKey || e.metaKey || e.shiftKey || e.target.closest(".tick")) {
        if (selected.has(id)) selected.delete(id); else selected.add(id);
        renderDevices();
        return;
      }
      selected = new Set([id]);
      renderDevices();
      if (pendingPaths.length) sendNow(pendingPaths);
    }));
  }
  const devs = targets();
  $("dropTitle").textContent = devs.length ? `Send to ${targetNames(devs)}` : "Drop files or folders to send";
  $("dropSub").textContent = devs.length
    ? (list.length > 1 ? "Drop files or folders here, or choose them. Ctrl+click devices to send to several at once." : "Drop files or folders here, or choose them.")
    : list.length ? "Pick a device above, then drop anything here." : "Nearby devices will appear above.";
}

// Devices picked to send to, in the order they are listed.
function targets() { return (S?.devices || []).filter((d) => selected.has(d.id)); }
function targetNames(devs) {
  if (devs.length === 1) return devs[0].name;
  if (devs.length === 2) return `${devs[0].name} and ${devs[1].name}`;
  return `${devs.length} devices`;
}

function transferParts(t) {
  const send = t.direction === "send";
  const pct = t.bytes_total ? Math.min(100, (100 * t.bytes_done) / t.bytes_total) : 0;
  let title, sub;
  const what = t.kind === "text" ? "text" : `${t.files_total} file${t.files_total === 1 ? "" : "s"} · ${fmtBytes(t.bytes_total)}`;
  if (t.status === "connecting") { title = `Connecting to ${t.peer_name}…`; sub = what; }
  else if (t.status === "reconnecting") {
    title = `Reconnecting to ${t.peer_name}…`;
    sub = `The connection dropped at ${fmtBytes(t.bytes_done)} of ${fmtBytes(t.bytes_total)}. It carries on from there by itself when ${esc(t.peer_name)} is back.`;
  }
  else if (t.status === "waiting") { title = `Waiting for ${t.peer_name} to accept`; sub = `Code <span class="code">${esc(code(t.sas))}</span> should match the other screen`; }
  else {
    title = t.kind === "sync" ? `${send ? "Syncing to" : "Sync from"} ${t.peer_name}` : t.kind === "text" ? `${send ? "Sending text to" : "Text from"} ${t.peer_name}` : `${send ? "Sending to" : "Receiving from"} ${t.peer_name}`;
    const left = t.bytes_total - t.bytes_done;
    sub = [esc(t.current_file || ""), `${fmtBytes(t.bytes_done)} of ${fmtBytes(t.bytes_total)}`, fmtSpeed(t.speed_bps), fmtEta(left, t.speed_bps)].filter(Boolean).join(" · ");
  }
  const actions = `${t.status === "transferring" ? `<button class="btn small" data-pause="${esc(t.id)}">Pause</button>` : ""}${t.status === "reconnecting" ? `<button class="btn small" data-pause="${esc(t.id)}">Stop trying</button>` : ""}
      <button class="btn small danger" data-cancel="${esc(t.id)}">Cancel</button>`;
  return { send, pct, title, sub, actions };
}

// Builds a new row. Rows are then updated in place (patchTransferRow) so the
// entrance animation plays once and progress updates never redraw the row.
function createTransferRow(t) {
  const p = transferParts(t);
  const row = document.createElement("div");
  row.className = "transfer";
  row.id = "t-" + t.id;
  row.innerHTML = `
    <div class="t-icon ${p.send ? "" : "recv"}">${p.send ? ICONS.up : ICONS.down}</div>
    <div style="min-width:0">
      <div class="t-title"></div>
      <div class="bar"><div></div></div>
      <div class="t-sub"></div>
    </div>
    <div class="t-actions"></div>`;
  patchTransferRow(row, t);
  return row;
}

function patchTransferRow(row, t) {
  const p = transferParts(t);
  const title = row.querySelector(".t-title");
  if (title.textContent !== p.title) title.textContent = p.title;
  const bar = row.querySelector(".bar > div");
  const w = p.pct.toFixed(1) + "%";
  if (bar.style.width !== w) bar.style.width = w;
  const sub = row.querySelector(".t-sub");
  if (sub.dataset.key !== p.sub) { sub.dataset.key = p.sub; sub.innerHTML = p.sub; }
  const acts = row.querySelector(".t-actions");
  if (acts.dataset.key !== p.actions) { acts.dataset.key = p.actions; acts.innerHTML = p.actions; }
}

// Phones showing their screen on this PC (each in its own window).
function renderMirrors() {
  const list = (S.mirrors || []).slice().sort((a, b) => a.started_ms - b.started_ms);
  setHtml($("mirrors"), list.map((m) => `<div class="transfer mirror-row">
      <div class="t-icon">${ICONS.screen}</div>
      <div style="min-width:0"><div class="t-title">${esc(m.peer_name)}</div>
        <div class="t-sub">Screen showing on this PC · view only${m.audio ? ", with sound" : ""} · started ${esc(ago(m.started_ms))}</div></div>
      <div class="t-actions"><button class="btn small" data-mstop="${esc(m.id)}">Stop</button></div></div>`).join(""));
}

// Gesture sharing: a trusted device is holding a file for this PC (copied early, hidden until released).
const HAND = '<svg viewBox="0 0 24 24"><path d="M18 11V6a2 2 0 0 0-4 0v5M14 10V4a2 2 0 0 0-4 0v6M10 10.5V6a2 2 0 0 0-4 0v8M18 8a2 2 0 1 1 4 0v6a8 8 0 0 1-8 8h-2c-2.8 0-4.5-.9-6-2.4l-3.6-3.6a2 2 0 0 1 2.8-2.8L7 15"/></svg>';
let gestureNote = "";
function renderHeld() {
  const list = (S.held || []).slice().sort((a, b) => a.started_ms - b.started_ms);
  const panel = $("heldPanel");
  const h = list[list.length - 1];
  const webcam = !!S.settings?.gesture_webcam;
  window.dispatchEvent(new CustomEvent("nb-held", { detail: { waiting: list.some((x) => !x.claimed), webcam } }));
  if (!h) { panel.classList.add("hidden"); panel.dataset.key = ""; return; }
  const t = (S.transfers || []).find((x) => x.id === h.id);
  const what = h.files > 1 ? `${h.names[0]} and ${h.files - 1} more` : (h.names[0] || "a file");
  const key = [h.id, h.claimed, webcam, gestureNote, t ? Math.floor(100 * t.bytes_done / Math.max(1, t.bytes_total)) : -1].join("|");
  panel.classList.remove("hidden");
  if (panel.dataset.key === key) return;
  panel.dataset.key = key;
  const video = $("gestureCam");
  if (video) video.remove(); // keep the live camera element across redraws
  panel.innerHTML = `<div class="held-icon">${HAND}</div>
    <div class="held-text"><div class="held-title">${h.claimed ? "Catching from " + esc(h.peer_name) + "…" : esc(h.peer_name) + " is holding " + esc(what) + " for you"}</div>
      <div class="muted small">${h.claimed ? "It's yours once it arrives." : (webcam ? esc(gestureNote || "Show an open hand to your webcam, or press Catch.") : "Press Catch to take it. " + esc(fmtBytes(h.bytes)))}${t && t.bytes_total ? " · " + Math.floor(100 * t.bytes_done / t.bytes_total) + "% here" : ""}</div></div>
    <div class="t-actions">${h.claimed ? "" : `<button class="btn primary" data-hcatch="${esc(h.id)}">Catch</button>`}
      <button class="btn small" data-hcam="${webcam ? "off" : "on"}">${webcam ? "Webcam off" : "Catch with webcam"}</button></div>`;
  if (video) panel.insertBefore(video, panel.querySelector(".t-actions"));
  panel.querySelector("[data-hcatch]")?.addEventListener("click", (e) => invoke("gesture_claim", { id: e.currentTarget.dataset.hcatch }));
  panel.querySelector("[data-hcam]").addEventListener("click", (e) => invoke("update_settings", { patch: { gesture_webcam: e.currentTarget.dataset.hcam === "on" } }).catch((x) => toast(String(x))));
}
window.nbGestureNote = (n) => { gestureNote = n; if (S) renderHeld(); };

function renderTransfers() {
  const list = (S.transfers || []).filter((t) => t.kind !== "chat" && t.kind !== "gesture").sort((a, b) => a.id.localeCompare(b.id));
  const box = $("transfers");
  const keep = new Set(list.map((t) => "t-" + t.id));
  [...box.children].forEach((el) => { if (!keep.has(el.id)) el.remove(); });
  list.forEach((t, i) => {
    let row = document.getElementById("t-" + t.id);
    if (row) patchTransferRow(row, t);
    else row = createTransferRow(t);
    if (box.children[i] !== row) box.insertBefore(row, box.children[i] || null);
  });
  const hist = S.history || [];
  if (!hist.length && !list.length) {
    setHtml($("history"), `<div class="hist-empty">Nothing yet. Files you send and receive will show up here.</div>`);
    return;
  }
  setHtml($("history"), hist.slice(0, 30).map((h) => {
    const send = h.direction === "send";
    const pill = {
      completed: ["ok", send ? "Sent" : "Received"], partial: ["warn", "Some files failed"], declined: ["bad", h.detail === "no_space" ? "Not enough space" : "Declined"],
      cancelled: ["", "Cancelled"], paused: ["warn", "Paused"], failed: ["bad", "Interrupted"],
    }[h.outcome] || ["", h.outcome];
    const plural = (n) => `${n} file${n === 1 ? "" : "s"}`;
    const what = h.text ? "“" + h.text.slice(0, 90) + (h.text.length > 90 ? "…" : "") + "”"
      : h.sync ? `Folder sync: ${h.sync} (${plural(h.files)})`
      : h.names?.length ? h.names.slice(0, 2).join(", ") + (h.files > 2 ? ` +${h.files - 2}` : "") : plural(h.files);
    const actions = [];
    if (h.text && h.outcome === "completed") actions.push(`<button class="btn small" data-copy="${esc(h.id)}">Copy</button>`);
    const link = h.text && linkIn(h.text);
    if (link && !send && h.outcome === "completed") actions.push(`<button class="btn small" data-link="${esc(link)}">Open link</button>`);
    if (!send && !h.text && h.outcome === "completed" && h.folder) actions.push(`<button class="btn small" data-open="${esc(h.folder)}">Open folder</button>`);
    if (h.resumable) actions.push(`<button class="btn small" data-resume="${esc(h.id)}">${h.outcome === "paused" ? "Resume" : "Retry"}</button>`);
    return `<div class="hist" title="${esc(h.detail || "")}">
      <div class="h-icon">${send ? ICONS.up : ICONS.down}</div>
      <div style="min-width:0"><div class="t-title">${esc(what)}</div>
        <div class="t-sub">${send ? "To" : "From"} ${esc(h.peer_name)}${h.text ? "" : " · " + fmtBytes(h.bytes)} · ${ago(h.time_ms)}</div></div>
      <span class="pill ${pill[0]}">${esc(pill[1])}</span>
      <div class="t-actions">${actions.join("")}</div></div>`;
  }).join(""));
}

// Replaces an element's content only when it actually changed, so periodic
// state updates don't redraw (and re-animate) what is already on screen.
function setHtml(el, html) {
  if (el.dataset.html === html) return false;
  el.dataset.html = html;
  el.innerHTML = html;
  return true;
}

function renderOffer() {
  const offers = S.offers || [];
  const ov = $("offerOverlay");
  if (!offers.length) { ov.classList.add("hidden"); return; }
  const o = offers[0];
  if (ov.dataset.id === o.id && !ov.classList.contains("hidden")) return;
  ov.dataset.id = o.id;
  const folders = o.folders?.length && !o.sync ? `<div class="small muted" style="margin-top:6px">Folders: ${o.folders.map(esc).join(", ")}</div>` : "";
  const isText = o.text != null && o.files === 0;
  const headline = o.mirror ? `${esc(o.peer_name)} wants to show its screen on this PC`
    : isText ? `${esc(o.peer_name)} wants to send you text`
    : o.sync ? `${esc(o.peer_name)} wants to sync ${o.files} new file${o.files === 1 ? "" : "s"} from “${esc(o.sync)}”`
    : `${esc(o.peer_name)} wants to send you ${o.files} file${o.files === 1 ? "" : "s"}`;
  const body = o.mirror ? `<div class="files-box">The phone's screen opens in its own window, with its sound. You can only watch: nothing is saved and this PC can't control the phone.</div>`
    : isText ? `<div class="text-preview">${esc(o.text)}${o.text_len > o.text.length ? "…" : ""}</div><div class="small muted" style="margin-top:6px">It will be copied to your clipboard.</div>`
    : `<div class="files-box">${o.sample.map((f) => `<div>${esc(f)}</div>`).join("")}${o.files > o.sample.length ? `<div class="muted">and ${o.files - o.sample.length} more…</div>` : ""}</div>`;
  const sizeLine = o.mirror ? "Screen mirroring" : isText ? `${o.text_len} characters` : `${fmtBytes(o.bytes)}${o.have_bytes ? ` · ${fmtBytes(o.have_bytes)} already here, will resume` : ""}`;
  const verify = o.trusted ? `<div class="small muted" style="margin-top:12px">✓ ${esc(o.peer_name)} is a trusted device.</div>`
    : o.qr_verified ? `<div class="small muted" style="margin-top:12px">✓ Connected by scanning this PC's code.</div>`
    : `<div class="codebox"><div><div class="strong">Check this code</div><div class="small muted">It must match the one on ${esc(o.peer_name)}.</div></div><div class="code">${esc(code(o.sas))}</div></div>`;
  $("offerModal").innerHTML = `
    <div class="who"><div class="avatar">${o.peer_dev === "android" ? ICONS.android : ICONS.pc}</div>
      <div><h3>${headline}</h3>
      <div class="muted">${sizeLine} · device ${esc(o.peer_short_id)}</div></div></div>
    ${body}
    ${folders}${verify}
    ${o.mirror ? `<label class="check"><input type="checkbox" id="rememberChk" /> Remember this phone (its screen then opens without asking)</label>`
      : o.trusted ? `<label class="check"><input type="checkbox" id="autoChk" /> Accept from ${esc(o.peer_name)} without asking from now on</label>`
      : `<label class="check"><input type="checkbox" id="rememberChk" /> Remember this device</label>
         <label class="check hidden" id="autoRow"><input type="checkbox" id="autoChk" checked /> Accept from it without asking from now on</label>`}
    <div class="row"><button class="btn" id="declineBtn">Decline</button><button class="btn primary" id="acceptBtn">Accept</button></div>`;
  ov.classList.remove("hidden");
  const rem = $("rememberChk");
  if (rem && $("autoRow")) rem.onchange = () => $("autoRow").classList.toggle("hidden", !rem.checked);
  $("declineBtn").onclick = () => { ov.classList.add("hidden"); invoke("respond", { id: o.id, accept: false, remember: false }); };
  $("acceptBtn").onclick = () => {
    const remember = !!rem?.checked;
    const auto = !!$("autoChk")?.checked && (o.trusted || remember);
    ov.classList.add("hidden");
    invoke("respond", { id: o.id, accept: true, remember, auto });
    if (o.trusted && auto) invoke("set_auto_accept", { id: o.peer_id, on: true });
  };
}

function render() {
  applyTheme();
  renderTop();
  renderDevices();
  renderMirrors();
  renderHeld();
  renderTransfers();
  renderOffer();
  renderSync();
  renderRoom();
  renderShare();
  if (!$("chatOverlay").classList.contains("hidden") && !chatPeer) renderChatList();
  if (!$("settingsOverlay").classList.contains("hidden")) renderSettings();
}

// ---------- text, Explorer share, folder sync ----------

function linkIn(text) {
  const m = String(text || "").match(/https?:\/\/[^\s"<>]+/);
  return m ? m[0] : null;
}
function devIcon(d) { return d.dev === "android" ? ICONS.android : ICONS.pc; }
function pickList(devs, attr) {
  if (!devs.length) return `<div class="muted small" style="margin-top:12px">No devices nearby yet. Open Nearbox on your phone.</div>`;
  return `<div class="pick-list">${devs.map((d) => `<button class="pick" ${attr}="${esc(d.id)}" ${d.receiving ? "" : "disabled"}>
    <div class="avatar">${devIcon(d)}</div><div><div class="strong">${esc(d.name)}</div>
    <div class="small muted">${d.receiving ? (d.trusted ? "Trusted · ready" : "Ready") : "Not receiving"}</div></div></button>`).join("")}</div>`;
}

function renderShare() {
  const ov = $("shareOverlay");
  const items = S.share || [];
  if (!items.length) { ov.classList.add("hidden"); return; }
  const names = items.map((p) => p.split(/[\\/]/).pop());
  setHtml($("shareModal"), `<h3>Send ${items.length} item${items.length === 1 ? "" : "s"} to…</h3>
    <div class="files-box" style="margin-top:10px">${names.slice(0, 6).map((n) => `<div>${esc(n)}</div>`).join("")}${names.length > 6 ? `<div class="muted">and ${names.length - 6} more…</div>` : ""}</div>
    ${pickList(S.devices || [], "data-share-to")}
    <div class="row"><button class="btn" id="shareCancel">Cancel</button></div>`);
  ov.classList.remove("hidden");
  $("shareCancel").onclick = () => invoke("send_share", { peerId: null });
}

async function openSendText() {
  const list = S?.devices || [];
  const picked = targets();
  const target = picked.length ? picked : list.length === 1 ? [list[0]] : null;
  let clip = "";
  try { clip = await invoke("read_clipboard"); } catch (e) { /* no clipboard text */ }
  const m = $("genericModal");
  m.innerHTML = `<h3>Send text</h3>
    <div class="muted small">It lands on the other device's clipboard. ${clip ? "Your copied text is filled in." : ""}</div>
    <div class="field" style="margin-top:12px"><textarea class="textbox" id="textInput" maxlength="1000000" placeholder="Type or paste a link, a note, a code…"></textarea></div>
    <div class="small muted" id="textTarget"></div>
    ${target ? "" : pickList(list, "data-text-to")}
    <div class="row"><button class="btn" id="textCancel">Cancel</button>${target ? `<button class="btn primary" id="textSend">Send to ${esc(targetNames(target))}</button>` : ""}</div>`;
  $("textInput").value = clip || "";
  $("genericOverlay").classList.remove("hidden");
  $("textInput").focus();
  $("textCancel").onclick = () => $("genericOverlay").classList.add("hidden");
  const go = async (ids) => {
    const text = $("textInput").value;
    if (!text.trim()) { toast("Type something to send first."); return; }
    $("genericOverlay").classList.add("hidden");
    for (const id of ids) {
      try { await invoke("send_text", { peerId: id, address: null, text }); } catch (e) { toast(String(e)); }
    }
  };
  if (target) $("textSend").onclick = () => go(target.map((d) => d.id));
  m.querySelectorAll("[data-text-to]").forEach((b) => b.addEventListener("click", () => go([b.dataset.textTo])));
}

function renderSync() {
  const c = S.sync;
  const body = $("syncBody");
  if (!c) {
    $("syncHint").textContent = "";
    setHtml(body, `<div class="sync-row"><div class="sync-info"><div class="strong">Keep a folder copied to your phone or another PC</div>
      <div class="muted small">New and changed files are copied whenever both devices are nearby. Nothing is deleted on either side.</div></div>
      <div class="sync-actions"><button class="btn primary" id="syncSetup">Set up</button></div></div>`);
    $("syncSetup").onclick = openSyncSetup;
    return;
  }
  const st = c.status || {};
  const state = c.paused ? "Paused"
    : st.running != null ? "Copying new files…"
    : st.error ? st.error
    : !c.online ? `Waiting for ${c.device_name} to be nearby`
    : st.last_ms ? `Up to date · checked ${ago(st.last_ms)}` : "Checking…";
  $("syncHint").textContent = `${st.synced || 0} file${st.synced === 1 ? "" : "s"} copied so far`;
  setHtml(body, `<div class="sync-row"><div class="sync-info"><div class="strong">${esc(c.name)} → ${esc(c.device_name)}</div>
    <div class="muted small" title="${esc(c.folder)}">${esc(state)}</div></div>
    <div class="sync-actions">
      ${c.paused ? `<button class="btn primary" data-sync="resume">Resume</button>` : `<button class="btn" data-sync="pause">Pause</button>`}
      ${c.paused ? "" : `<button class="btn" data-sync="now">Sync now</button>`}
      <button class="btn danger" data-sync="stop">Stop syncing</button></div></div>`);
}

async function openSyncSetup() {
  const folder = await invoke("pick_folder", { title: "Choose the folder to keep in sync" });
  if (!folder) return;
  const name = folder.split(/[\\/]/).pop();
  const m = $("genericModal");
  m.innerHTML = `<h3>Sync “${esc(name)}” to…</h3>
    <div class="muted small">Pick the device that should always get a copy. It becomes a trusted device on this PC. On the other device, allow this PC to send without asking, or it will ask each time.</div>
    ${pickList(S.devices || [], "data-sync-to")}
    <div class="row"><button class="btn" id="syncCancel">Cancel</button></div>`;
  $("genericOverlay").classList.remove("hidden");
  $("syncCancel").onclick = () => $("genericOverlay").classList.add("hidden");
  m.querySelectorAll("[data-sync-to]").forEach((b) => b.addEventListener("click", async () => {
    const id = b.dataset.syncTo;
    try {
      const d = (S.devices || []).find((x) => x.id === id);
      if (d && !d.trusted) await invoke("trust", { id, auto: false });
      await invoke("sync_set", { folder, deviceId: id });
      $("genericOverlay").classList.add("hidden");
      toast(`Syncing ${name} to ${d?.name || "the device"}`);
    } catch (e) { toast(String(e)); }
  }));
}

// ---------- actions ----------

// Sends the same files to every picked device at once. Each device gets its own transfer, with its
// own progress and its own Accept or Decline, so one device failing doesn't stop the others.
async function sendNow(paths) {
  if (!paths?.length) return;
  const list = S?.devices || [];
  const devs = targets();
  if (!devs.length) {
    pendingPaths = paths;
    toast(list.length ? "Now pick the device to send to." : "No devices nearby yet. Open Nearbox on your phone.");
    document.querySelectorAll(".device").forEach((c) => { c.animate([{ transform: "scale(1)" }, { transform: "scale(1.05)" }, { transform: "scale(1)" }], { duration: 500 }); });
    return;
  }
  pendingPaths = [];
  await Promise.all(devs.map((d) => invoke("send_paths", { peerId: d.id, address: null, paths })
    .catch((e) => toast(devs.length > 1 ? `${d.name}: ${e}` : String(e)))));
}

async function refresh() {
  try { S = await invoke("get_state"); render(); } catch (e) { console.error(e); }
}

document.addEventListener("click", async (e) => {
  const b = e.target.closest("button");
  if (!b) return;
  try {
    if (b.dataset.cancel) await invoke("cancel", { id: b.dataset.cancel, pause: false });
    else if (b.dataset.pause) await invoke("cancel", { id: b.dataset.pause, pause: true });
    else if (b.dataset.resume) await invoke("resume", { id: b.dataset.resume });
    else if (b.dataset.open) await invoke("open_path", { path: b.dataset.open, select: false });
    else if (b.dataset.forget) { await invoke("forget", { id: b.dataset.forget }); }
    else if (b.dataset.copy) { const h = (S.history || []).find((x) => x.id === b.dataset.copy); if (h?.text) { await invoke("copy_text", { text: h.text }); toast("Copied"); } }
    else if (b.dataset.link) await invoke("open_link", { url: b.dataset.link });
    else if (b.dataset.chat) openChat(b.dataset.chat);
    else if (b.dataset.retry) await invoke("chat_retry", { peerId: chatPeer, msgId: b.dataset.retry });
    else if (b.dataset.room === "files") { const p = await invoke("pick_files"); if (p.length) await startRoom(p); }
    else if (b.dataset.room === "folder") { const p = await invoke("pick_folder", { title: "Choose a folder to share with the room" }); if (p) await startRoom([p]); }
    else if (b.dataset.room === "stop") { await invoke("room_stop"); roomInfo = null; renderRoom(); }
    else if (b.dataset.room === "copy") { await invoke("copy_text", { text: roomInfo?.url || "" }); toast("Room link copied"); }
    else if (b.dataset.shareTo) await invoke("send_share", { peerId: b.dataset.shareTo });
    else if (b.dataset.sync === "pause") await invoke("sync_pause", { paused: true });
    else if (b.dataset.sync === "resume") await invoke("sync_pause", { paused: false });
    else if (b.dataset.sync === "now") await invoke("sync_now");
    else if (b.dataset.sync === "stop") { if (confirm("Stop syncing this folder? Files already copied stay where they are.")) await invoke("sync_stop"); }
  } catch (err) { toast(String(err)); }
});

$("pickFilesBtn").onclick = async () => { const p = await invoke("pick_files"); if (p.length) sendNow(p); };
$("sendTextBtn").onclick = () => openSendText();
$("pickFolderBtn").onclick = async () => { const p = await invoke("pick_folder", { title: "Choose a folder to send" }); if (p) sendNow([p]); };
$("saveDirBtn").onclick = async () => {
  const p = await invoke("pick_folder", { title: "Save received files to" });
  if (p) try { await invoke("update_settings", { patch: { receive_dir: p } }); } catch (e) { toast(String(e)); }
};
$("clearHistoryBtn").onclick = () => invoke("clear_history");
$("statusPill").onclick = () => openSettings();
$("settingsBtn").onclick = () => openSettings();
$("addDeviceBtn").onclick = () => openAddDevice();
$("directBtn").onclick = () => openDirect();
$("chatBtn").onclick = () => openChat(null);
document.querySelectorAll(".overlay").forEach((o) => o.addEventListener("mousedown", (e) => {
  if (e.target === o && o.id !== "offerOverlay") o.classList.add("hidden");
}));
document.addEventListener("keydown", (e) => {
  if (e.key === "Escape") ["settingsOverlay", "genericOverlay", "chatOverlay"].forEach((id) => $(id).classList.add("hidden"));
});

// ---------- settings ----------

function openSettings() { $("settingsOverlay").classList.remove("hidden"); renderSettings(); }

function renderSettings() {
  const s = S.settings;
  const seg = (name, val, opts) => `<div class="seg" data-seg="${name}">${opts.map(([v, l]) => `<button class="${v === val ? "on" : ""}" data-v="${v}">${l}</button>`).join("")}</div>`;
  const drawer = $("settingsDrawer");
  if (drawer.contains(document.activeElement) && document.activeElement.tagName === "INPUT") return; // don't clobber typing
  drawer.innerHTML = `
    <div class="drawer-head"><h3>Settings</h3><button class="icon-btn" id="closeSettings" aria-label="Close"><svg viewBox="0 0 24 24"><path d="M6 6l12 12M18 6 6 18"/></svg></button></div>
    <div class="field"><label>Device name</label><input class="input" id="nameInput" maxlength="40" value="${esc(s.name)}" /></div>
    <div class="field"><label>Who can send you files</label>${seg("receive_mode", s.receive_mode, [["everyone", "Everyone"], ["trusted", "Trusted only"], ["off", "No one"]])}</div>
    <div class="field"><label>Save received files to</label><button class="chip" id="saveDir2">${esc(s.receive_dir)}</button></div>
    <div class="field"><label>Theme</label>${seg("theme", s.theme, [["system", "System"], ["light", "Light"], ["dark", "Dark"]])}</div>
    <div class="field"><label>Gesture sharing</label>
      <label class="switch"><input type="checkbox" id="gestureOn" ${s.gesture ? "checked" : ""}/> Trusted devices can hand me files with a grab and a toss</label>
      <label class="switch"><input type="checkbox" id="gestureCamOn" ${s.gesture_webcam ? "checked" : ""}/> Catch with an open hand to the webcam (only while a file is held for me)</label>
      <div class="muted small">Nothing is saved unless it's sent to this PC. The webcam picture stays on this PC.</div></div>
    <div class="field"><label>Trusted devices</label>${s.trusted.length ? s.trusted.map((t) => `<div class="trusted-row"><span>${esc(t.name)}</span>
      <span class="right"><label class="switch" title="Accept files and text from this device without asking"><input type="checkbox" data-auto="${esc(t.id)}" ${t.auto_accept ? "checked" : ""}/> Accept without asking</label>
      <button class="btn small" data-forget="${esc(t.id)}">Forget</button></span></div>`).join("") : '<div class="muted small">None yet. Tick “Remember this device” when you accept a transfer.</div>'}</div>
    <div class="field"><label>This PC</label><div class="mono">ID ${esc(S.me.short_id)} · port ${esc(S.me.port || "off")}<br/>${(S.me.addresses || []).map(esc).join("<br/>")}</div></div>
    <div class="field"><label>About</label><div class="small">Nearbox ${esc(S.app?.version || "")}${S.app?.built ? " · built " + esc(new Date(S.app.built * 1000).toLocaleString(undefined, { dateStyle: "medium", timeStyle: "short" })) : ""}</div></div>
    <div class="muted small">Nearbox works without internet. Files go straight between your devices over an encrypted connection.</div>`;
  const nameInput = $("nameInput");
  nameInput.addEventListener("change", () => invoke("update_settings", { patch: { name: nameInput.value } }).catch((e) => toast(String(e))));
  drawer.querySelectorAll("[data-seg] button").forEach((b) => b.addEventListener("click", () => {
    const key = b.parentElement.dataset.seg;
    invoke("update_settings", { patch: { [key]: b.dataset.v } }).catch((e) => toast(String(e)));
  }));
  $("saveDir2").onclick = () => $("saveDirBtn").click();
  drawer.querySelectorAll("[data-auto]").forEach((c) => c.addEventListener("change", () => invoke("set_auto_accept", { id: c.dataset.auto, on: c.checked }).catch((e) => toast(String(e)))));
  $("closeSettings").onclick = () => $("settingsOverlay").classList.add("hidden");
  $("gestureOn").onchange = (e) => invoke("update_settings", { patch: { gesture: e.target.checked } }).catch((x) => toast(String(x)));
  $("gestureCamOn").onchange = (e) => invoke("update_settings", { patch: { gesture_webcam: e.target.checked } }).catch((x) => toast(String(x)));
}

// ---------- add device / connect directly ----------

function openAddDevice() {
  $("genericModal").innerHTML = `
    <h3>Add a device</h3>
    <div class="muted">Type the address shown on your phone in Nearbox (for example 192.168.1.42), or paste a Nearbox link.</div>
    <div class="field" style="margin-top:14px"><input class="input" id="addrInput" placeholder="192.168.1.42" /></div>
    <div class="muted small">This PC: ${(S.me.addresses || []).map(esc).join(", ") || "no network"}</div>
    <div class="row"><button class="btn" id="cancelAdd">Cancel</button><button class="btn primary" id="doAdd">Add</button></div>`;
  $("genericOverlay").classList.remove("hidden");
  $("addrInput").focus();
  $("cancelAdd").onclick = () => $("genericOverlay").classList.add("hidden");
  $("doAdd").onclick = async () => {
    try { await invoke("add_manual", { input: $("addrInput").value }); $("genericOverlay").classList.add("hidden"); toast("Looking for that device…"); }
    catch (e) { toast(String(e)); }
  };
}

async function openDirect() {
  const m = $("genericModal");
  m.innerHTML = `
    <h3>Connect directly</h3>
    <div class="muted">For places with no shared Wi-Fi. No internet is needed.</div>
    <div class="field" style="margin-top:14px">
      <div class="strong">Option 1: this PC makes a network</div>
      <div class="muted small">Your PC starts a small private Wi-Fi network and shows a code. Scan it with Nearbox on your phone.</div>
      <div id="hsArea" style="margin-top:10px"><button class="btn primary" id="hsStart" ${S.hotspot_supported ? "" : "disabled"}>Start PC network</button></div>
    </div>
    <div class="field">
      <div class="strong">Option 2: use your phone's hotspot</div>
      <div class="muted small">In Nearbox on your phone, tap “Connect directly” and then “Phone hotspot”. Join the network it shows from this PC's Wi-Fi menu. Nearbox finds your phone by itself.</div>
    </div>
    <div class="row"><button class="btn" id="closeDirect">Close</button></div>`;
  $("genericOverlay").classList.remove("hidden");
  $("closeDirect").onclick = () => $("genericOverlay").classList.add("hidden");
  const show = (h) => {
    $("hsArea").innerHTML = `<div class="receive-body"><div class="qr">${h.svg}</div><div class="receive-text">
      <div class="strong">Scan with Nearbox on your phone</div>
      <div class="small">Network <span class="mono">${esc(h.ssid)}</span><br/>Password <span class="mono">${esc(h.password)}</span></div>
      <button class="btn small" id="hsStop">Stop network</button></div></div>`;
    $("hsStop").onclick = async () => { await invoke("hotspot_stop"); openDirect(); };
  };
  if (S.hotspot) { try { show(await invoke("hotspot_start")); } catch (e) { toast(String(e)); } }
  const btn = $("hsStart");
  if (btn) btn.onclick = async () => {
    btn.textContent = "Starting…";
    btn.disabled = true;
    try { show(await invoke("hotspot_start")); } catch (e) { toast(String(e), 7000); btn.textContent = "Start PC network"; btn.disabled = false; }
  };
}

// ---------- room broadcast ----------

let roomInfo = null; // last room_info from Rust
let roomHost = null; // address picked for the room's code
let roomTimer = null;

function startRoom(paths) {
  const names = paths.map((p) => p.split(/[\\/]/).pop());
  $("genericModal").innerHTML = `
    <h3>Share with a room</h3>
    <div class="muted">Everyone on this network can open the room and download these. You can stop sharing at any time.</div>
    <div class="files-box" style="margin-top:12px">${names.slice(0, 5).map((n) => `<div>${esc(n)}</div>`).join("")}${names.length > 5 ? `<div class="muted">and ${names.length - 5} more…</div>` : ""}</div>
    <div class="field" style="margin-top:14px"><div class="small muted" style="margin-bottom:6px">Room name (people see this)</div>
      <input class="input" id="roomName" maxlength="60" value="${esc(names.length === 1 ? names[0] : `Files from ${S.me.name}`)}" /></div>
    <div class="row"><button class="btn" id="roomCancel">Cancel</button><button class="btn primary" id="roomGo">Open room</button></div>`;
  $("genericOverlay").classList.remove("hidden");
  $("roomName").select();
  $("roomCancel").onclick = () => $("genericOverlay").classList.add("hidden");
  $("roomGo").onclick = async () => {
    const btn = $("roomGo");
    btn.disabled = true;
    try { await invoke("room_start", { paths, name: $("roomName").value }); $("genericOverlay").classList.add("hidden"); await pollRoom(); }
    catch (e) { toast(String(e)); btn.disabled = false; }
  };
}

async function pollRoom() {
  try { roomInfo = await invoke("room_info", { host: roomHost }); } catch (e) { roomInfo = null; }
  renderRoom();
}

function renderRoom() {
  if (!S) return;
  const open = !!S.room;
  if (open && !roomTimer) { roomTimer = setInterval(pollRoom, 3000); if (!roomInfo) pollRoom(); }
  if (!open && roomTimer) { clearInterval(roomTimer); roomTimer = null; roomInfo = null; }
  $("roomHint").textContent = open ? "Open: anyone nearby can download" : "";
  if (!open || !roomInfo) {
    setHtml($("roomBody"), `<div class="room-empty"><div class="muted">Let everyone nearby pick files from this PC, like a class or a meeting.
      They scan a code with their phone camera and download in the browser. No app or account needed.</div>
      <div class="drop-actions" style="margin:0"><button class="btn primary" data-room="files">Share files</button><button class="btn" data-room="folder">Share a folder</button></div></div>`);
    return;
  }
  const r = roomInfo;
  const hosts = (r.urls || []).map((u) => u.replace(/^http:\/\//, "").split(":")[0]);
  const chooser = hosts.length > 1 && !r.wifi ? `<select class="select" id="roomHost" title="Which network the code is for">${hosts.map((h) =>
    `<option value="${esc(h)}" ${r.url.includes("//" + h + ":") ? "selected" : ""}>${esc(h)}</option>`).join("")}</select>` : "";
  const codes = r.wifi
    ? `<div class="room-steps"><div class="step"><div class="qr">${r.wifi.svg}</div><div class="small"><b>1.</b> Join Wi-Fi <span class="mono">${esc(r.wifi.ssid)}</span></div></div>
       <div class="step"><div class="qr">${r.svg}</div><div class="small"><b>2.</b> Open the room</div></div></div>`
    : `<div class="qr">${r.svg}</div>`;
  setHtml($("roomBody"), `<div class="room-body">${codes}<div class="room-info">
      <div class="title">${esc(r.name)}</div>
      <div class="muted small">${r.files} file${r.files === 1 ? "" : "s"} · ${fmtBytes(r.bytes)} · scan the code with a phone camera</div>
      <div class="room-url"><span class="mono" title="${esc(r.url)}">${esc(r.url)}</span><button class="btn small" data-room="copy">Copy</button>${chooser}</div>
      <div class="stats"><div><b>${r.visitors}</b>opened it</div><div><b>${r.downloads}</b>downloads</div><div><b>${r.active}</b>downloading now</div><div><b>${fmtBytes(r.sent)}</b>sent</div></div>
      <div class="muted small">People need to be on the same Wi-Fi as this PC${r.wifi ? ", or join the network in step 1" : `, or on this PC's own network (“Connect directly”)`}.
      If the page won't open on a phone, turning off its mobile data for a moment usually helps.</div>
      <div style="margin-top:12px"><button class="btn" data-room="stop">Stop sharing</button></div>
    </div></div>`);
  const sel = $("roomHost");
  if (sel) sel.onchange = () => { roomHost = sel.value; pollRoom(); };
}

// ---------- messages ----------

let chatPeer = null; // device whose conversation is open
let chatData = null;

function openChat(peerId) {
  chatPeer = peerId;
  $("chatOverlay").classList.remove("hidden");
  if (peerId) loadChat(); else renderChatList();
}

function renderChatList() {
  const convs = S.chats || [];
  const nearby = (S.devices || []).filter((d) => d.receiving && !convs.some((c) => c.peer_id === d.id));
  const row = (id, name, dev, sub, unread) => `<button class="conv" data-chat="${esc(id)}"><div class="avatar">${dev === "android" ? ICONS.android : ICONS.pc}</div>
    <div class="meta"><div class="strong">${esc(name)}</div><div class="small muted">${esc(sub)}</div></div>${unread ? `<span class="count">${unread}</span>` : ""}</button>`;
  setHtml($("chatDrawer"), `<div class="chat-head"><h3>Messages</h3><button class="icon-btn" id="chatClose" aria-label="Close">✕</button></div>
    <div class="chat-list">
      ${convs.map((c) => row(c.peer_id, c.name, c.dev, (c.last_out ? "You: " : "") + (c.last || ""), c.unread)).join("")}
      ${nearby.length ? `<div class="small muted" style="margin:14px 10px 6px">Nearby</div>${nearby.map((d) => row(d.id, d.name, d.dev, "Start a conversation", 0)).join("")}` : ""}
      ${!convs.length && !nearby.length ? `<div class="muted small" style="padding:10px">Send quick messages to phones and PCs nearby, with no internet. Open Nearbox on the other device first.</div>` : ""}
    </div>`);
  $("chatClose").onclick = () => $("chatOverlay").classList.add("hidden");
}

async function loadChat() {
  if (!chatPeer) return;
  try { chatData = await invoke("chat_get", { peerId: chatPeer }); } catch (e) { toast(String(e)); return; }
  renderChat();
}

function renderChat() {
  const c = chatData;
  if (!c) return;
  const dev = (S.devices || []).find((d) => d.id === c.peer_id);
  const online = !!dev?.receiving;
  const day = (ms) => new Date(ms).toLocaleDateString(undefined, { weekday: "short", day: "numeric", month: "short" });
  const time = (ms) => new Date(ms).toLocaleTimeString(undefined, { hour: "numeric", minute: "2-digit" });
  let last = "";
  const parts = (c.msgs || []).map((m) => {
    let h = "";
    if (day(m.time_ms) !== last) { last = day(m.time_ms); h += `<div class="day">${esc(last)}</div>`; }
    h += `<div class="bubble ${m.out ? "out" : "in"}">${esc(m.text)}</div>`;
    const st = !m.out ? time(m.time_ms)
      : m.status === "sent" ? time(m.time_ms)
      : m.status === "waiting" ? (m.code ? `Waiting for ${esc(c.name)} to accept · code <b>${esc(code(m.code))}</b>` : `Waiting for ${esc(c.name)}…`)
      : m.status === "sending" ? "Sending…"
      : m.status === "declined" ? `${esc(c.name)} declined · <button data-retry="${esc(m.id)}">Try again</button>`
      : `Not delivered · <button data-retry="${esc(m.id)}">Try again</button>`;
    const warn = m.out && (m.status === "failed" || m.status === "declined");
    h += `<div class="msg-meta ${m.out ? "out" : ""} ${warn ? "warn" : ""}">${st}</div>`;
    return h;
  }).join("");
  const drawer = $("chatDrawer");
  const draft = $("chatInput")?.value || "";
  drawer.innerHTML = `<div class="chat-head"><button class="icon-btn" id="chatBack" aria-label="All messages">‹</button>
      <h3>${esc(c.name || dev?.name || "Device")}</h3><span class="small muted">${online ? "Nearby" : "Not nearby"}</span></div>
    <div class="msgs" id="msgs">${parts || `<div class="muted small" style="margin:auto;text-align:center">No messages yet. Messages go straight to ${esc(c.name || "the device")} over your local network.</div>`}</div>
    <div class="composer"><textarea id="chatInput" placeholder="${online ? "Message" : "This device isn't nearby right now"}" ${online ? "" : "disabled"} maxlength="4000"></textarea>
      <button class="btn primary" id="chatSend" ${online ? "" : "disabled"}>Send</button></div>`;
  const input = $("chatInput");
  input.value = draft;
  const box = $("msgs");
  box.scrollTop = box.scrollHeight;
  const send = async () => {
    const text = input.value.trim();
    if (!text) return;
    input.value = "";
    try { await invoke("chat_send", { peerId: c.peer_id, text }); } catch (e) { toast(String(e)); input.value = text; }
  };
  $("chatSend").onclick = send;
  input.onkeydown = (e) => { if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); send(); } };
  $("chatBack").onclick = () => { chatPeer = null; chatData = null; renderChatList(); };
  if (online) input.focus();
}

listen("nb-chat", (e) => {
  const p = e.payload || {};
  const open = !$("chatOverlay").classList.contains("hidden");
  if (open && chatPeer === p.peer_id) loadChat();
  else if (p.incoming) toast(`${p.name}: ${p.text}`, 6000);
});

// ---------- drag and drop (Tauri gives real file paths) ----------

function deviceAt(pos) {
  if (!pos) return null;
  const r = window.devicePixelRatio || 1;
  const el = document.elementFromPoint(pos.x / r, pos.y / r);
  return el?.closest?.(".device")?.dataset.id || null;
}
listen("tauri://drag-enter", () => { $("drop").classList.add("over"); $("dropVeil").classList.remove("hidden"); });
listen("tauri://drag-over", (e) => {
  const id = deviceAt(e.payload?.position);
  if (id !== hoverDevice) {
    document.querySelectorAll(".device").forEach((c) => c.classList.toggle("dragover", c.dataset.id === id));
    hoverDevice = id;
  }
});
listen("tauri://drag-leave", () => {
  $("drop").classList.remove("over");
  $("dropVeil").classList.add("hidden");
  document.querySelectorAll(".device.dragover").forEach((c) => c.classList.remove("dragover"));
  hoverDevice = null;
});
listen("tauri://drag-drop", (e) => {
  $("drop").classList.remove("over");
  $("dropVeil").classList.add("hidden");
  const id = deviceAt(e.payload?.position);
  if (id) { selected = new Set([id]); renderDevices(); } // dropped on one device: just that one
  document.querySelectorAll(".device.dragover").forEach((c) => c.classList.remove("dragover"));
  hoverDevice = null;
  sendNow(e.payload?.paths || []);
});

// ---------- events from Rust ----------

listen("nb-state", (e) => { const st = e.payload.state; S = Object.assign(S || {}, st); render(); });
listen("nb-progress", (e) => {
  const t = e.payload;
  if (!S) return;
  const i = (S.transfers || []).findIndex((x) => x.id === t.id);
  if (i >= 0) S.transfers[i] = Object.assign(S.transfers[i], t);
  const row = document.getElementById("t-" + t.id);
  if (i >= 0 && S.transfers[i].kind === "gesture") { renderHeld(); return; }
  if (row && i >= 0) patchTransferRow(row, S.transfers[i]);
  else renderTransfers();
});
listen("nb-finished", (e) => {
  const r = e.payload;
  const who = r.peer?.name || "the other device";
  const n = r.files?.length || 0;
  const k = r.outcome?.kind;
  if (r.kind === "sync" && r.direction === "send") return; // the sync panel shows it
  if (k === "completed" && r.text != null && r.direction === "receive") toast(r.copied ? `Text from ${who} copied to your clipboard` : `Text from ${who} is in the list below`);
  else if (k === "completed" && r.kind === "text") toast(`Text sent to ${who}`);
  else if (k === "completed") toast(r.direction === "send" ? `Sent ${n} file${n === 1 ? "" : "s"} to ${who}` : `Received ${n} file${n === 1 ? "" : "s"} from ${who}`);
  else if (k === "declined" && r.direction === "send") toast(r.outcome.detail === "no_space" ? `${who} doesn't have enough space` : `${who} declined`);
  else if (k === "failed") toast(`Transfer with ${who} was interrupted. You can resume it from the list.`, 6000);
  else if (k === "partial") toast(`Some files didn't arrive intact. Try sending them again.`, 6000);
});

refresh();
document.addEventListener("click", (e) => {
  const b = e.target.closest("[data-mstop]");
  if (b) invoke("mirror_stop", { id: b.dataset.mstop });
});
setInterval(() => { if (S) { renderTransfers(); renderMirrors(); } }, 30000); // keep "x min ago" fresh
