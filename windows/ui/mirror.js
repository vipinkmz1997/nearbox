// Nearbox for Windows: shows a phone's mirrored screen.
// This page is served by the app's local stream server (http://127.0.0.1/m/<id>/view?k=<key>), and
// reads the stream from the same address (/m/<id>?k=<key>) as length-prefixed packets:
// u32 length | kind u8 | flags u8 | pts u64 (microseconds) | data.
// Kinds: 0 info (JSON), 1 H.264 parameter sets, 2 H.264 picture (flag 1 = key frame),
// 3 PCM sound (s16le, interleaved), 4 end (JSON).
"use strict";

const $ = (id) => document.getElementById(id);
const query = new URLSearchParams(location.search);
const streamId = (location.pathname.match(/^\/m\/([0-9a-f]+)\//) || [])[1] || "";
const key = query.get("k") || "";
const cfg = { id: streamId, u: `/m/${streamId}?k=${key}`, n: query.get("n") || "" };
/** Window buttons go back to the app on this PC: stop, fullscreen, exit-fullscreen, close. */
const command = (a) => fetch(`/m/${streamId}/cmd?k=${key}&a=${a}`, { method: "POST" }).catch(() => {});

const SOUND_ON = '<svg viewBox="0 0 24 24"><path d="M11 5 6 9H3v6h3l5 4V5Z"/><path d="M15.5 8.5a5 5 0 0 1 0 7M18.5 5.5a9 9 0 0 1 0 13"/></svg>';
const SOUND_OFF = '<svg viewBox="0 0 24 24"><path d="M11 5 6 9H3v6h3l5 4V5Z"/><path d="m16 9 5 6M21 9l-5 6"/></svg>';

const canvas = $("screen");
const g = canvas.getContext("2d", { alpha: false, desynchronized: true });
// Test hooks read these (tools/ui-preview/mirror-test.mjs).
const stats = (window.__nbStats = { packets: 0, config: 0, video: 0, keys: 0, decoded: 0, skipped: 0, audio: 0, errors: 0, codec: "", stage: "", ended: "" });

let decoder = null;
let codec = "";
let params = null; // last parameter sets, put in front of key frames that lack them
let waitKey = true;
let ended = false;
let muted = localStorage.getItem("nb-mirror-muted") === "1";
let info = { audio: false, rate: 48000, ch: 2 };

function center(msg, sub, button) {
  $("center").classList.toggle("hidden", !msg);
  $("msg").textContent = msg || "";
  $("sub").textContent = sub || "";
  $("spinner").classList.toggle("hidden", !!button || ended);
  const b = $("centerBtn");
  b.classList.toggle("hidden", !button);
  if (button) { b.textContent = button.label; b.onclick = button.run; }
}

// ---------- video ----------

function hex2(n) { return n.toString(16).padStart(2, "0"); }

/** Finds NAL units (type, offset of the header byte) in Annex B data. */
function nals(d) {
  const out = [];
  for (let i = 0; i + 3 < d.length; i++) {
    if (d[i] === 0 && d[i + 1] === 0 && d[i + 2] === 1) { out.push([d[i + 3] & 0x1f, i + 3]); i += 2; }
  }
  return out;
}

function codecFrom(d) {
  const sps = nals(d).find((n) => n[0] === 7);
  if (!sps) return "";
  const o = sps[1];
  return "avc1." + hex2(d[o + 1]) + hex2(d[o + 2]) + hex2(d[o + 3]);
}

let softwareOnly = false; // hardware decoding failed once on this PC
let failures = 0; // decoder errors since the last picture

/** isConfigSupported, but never waiting long (some systems take ages to answer for hardware). */
async function supported(conf) {
  try {
    const r = await Promise.race([VideoDecoder.isConfigSupported(conf), new Promise((res) => setTimeout(() => res({ supported: false, slow: true }), 700))]);
    return !!r.supported;
  } catch (_) {
    return false;
  }
}

async function makeDecoder(c) {
  if (decoder && decoder.state !== "closed") { try { decoder.close(); } catch (_) {} }
  decoder = null;
  waitKey = true;
  stats.stage = "checking " + c;
  const hw = { codec: c, optimizeForLatency: true, hardwareAcceleration: "prefer-hardware" };
  const sw = { codec: c, optimizeForLatency: true };
  const conf = !softwareOnly && (await supported(hw)) ? hw : sw;
  if (codec !== c) return; // newer parameter sets arrived meanwhile
  const dec = new VideoDecoder({
    output: draw,
    error: (e) => {
      stats.errors++;
      console.warn("decoder:", e && e.message);
      if (conf === hw) softwareOnly = true;
      if (++failures > 4) {
        decoder = null;
        center("This PC can't play the phone's screen", "Its video decoder keeps failing (" + c + "). Updating Windows or its graphics driver usually helps.");
        return;
      }
      // Start again at the next key frame.
      if (decoder === dec) makeDecoder(codec);
    },
  });
  try {
    dec.configure(conf);
  } catch (e) {
    stats.errors++;
    if (conf === hw) { softwareOnly = true; return makeDecoder(c); }
    center("This PC can't play the phone's screen", "Its video decoder doesn't support this picture format (" + c + "). Updating Windows usually helps.");
    return;
  }
  decoder = dec;
  stats.codec = c;
  stats.stage = conf === hw ? "hardware" : "software";
  if (pendingKey) { const k = pendingKey; pendingKey = null; waitKey = false; decode(true, k.pts, k.data); }
}

function draw(frame) {
  if (canvas.width !== frame.displayWidth || canvas.height !== frame.displayHeight) {
    canvas.width = frame.displayWidth;
    canvas.height = frame.displayHeight;
  }
  g.drawImage(frame, 0, 0, canvas.width, canvas.height);
  frame.close();
  failures = 0;
  stats.decoded++;
  frames++;
  if (stats.decoded === 1) { center(null); $("dot").classList.add("live"); }
}

let pendingKey = null; // a key frame that arrived before the decoder was ready

/** The SPS and PPS at the front of a key frame (with start codes), or null. */
function inBandParams(d, list) {
  const i = list.findIndex((n) => n[0] === 7);
  if (i < 0) return null;
  const startOf = (n) => (n[1] >= 4 && d[n[1] - 4] === 0 ? n[1] - 4 : n[1] - 3);
  const j = list.findIndex((n, k) => k > i && n[0] !== 7 && n[0] !== 8);
  return d.slice(startOf(list[i]), j < 0 ? d.length : startOf(list[j]));
}

function decode(key, pts, data) {
  let d = data;
  if (key && params && !nals(data).some((n) => n[0] === 7)) {
    d = new Uint8Array(params.length + data.length);
    d.set(params, 0);
    d.set(data, params.length);
  }
  try {
    decoder.decode(new EncodedVideoChunk({ type: key ? "key" : "delta", timestamp: pts, data: d }));
  } catch (e) {
    stats.errors++;
    waitKey = true;
  }
}

function video(flags, pts, data) {
  stats.video++;
  const list = nals(data);
  // Some phones don't mark key frames, so look for a key picture (NAL type 5) too.
  const key = (flags & 1) === 1 || list.some((n) => n[0] === 5);
  if (key) stats.keys++;
  if (!decoder || decoder.state !== "configured") {
    // No separate picture settings came: take them from the key frame itself.
    if (key) {
      const p = inBandParams(data, list);
      const c = p && codecFrom(p);
      if (c && (!codec || !params)) { params = p; codec = c; makeDecoder(c); }
      if (codec) pendingKey = { pts, data };
    }
    return;
  }
  // Too far behind (a slow PC): drop until the next key frame rather than lag.
  if (decoder.decodeQueueSize > 6 && !key) waitKey = true;
  if (waitKey && !key) { stats.skipped++; return; }
  waitKey = false;
  pendingKey = null;
  decode(key, pts, data);
}

// ---------- sound ----------

let actx = null;
let nextAt = 0;

function setupSound() {
  if (!info.audio) { $("soundBtn").style.display = "none"; return; }
  try {
    actx = new AudioContext({ latencyHint: "interactive", sampleRate: info.rate });
  } catch (_) {
    actx = new AudioContext({ latencyHint: "interactive" });
  }
  soundButtons();
  actx.onstatechange = soundButtons;
}

function soundButtons() {
  $("soundBtn").innerHTML = muted ? SOUND_OFF : SOUND_ON;
  $("soundBtn").classList.toggle("off", muted);
  // Browsers start sound only after a click in the window.
  $("soundHint").classList.toggle("hidden", !actx || muted || actx.state === "running" || ended);
}

function sound(data) {
  stats.audio++;
  if (!actx || muted || actx.state !== "running") return;
  const ch = info.ch;
  const n = Math.floor(data.length / 2 / ch);
  if (!n) return;
  const buf = actx.createBuffer(ch, n, info.rate);
  const dv = new DataView(data.buffer, data.byteOffset, data.byteLength);
  for (let c = 0; c < ch; c++) {
    const out = buf.getChannelData(c);
    for (let i = 0; i < n; i++) out[i] = dv.getInt16((i * ch + c) * 2, true) / 32768;
  }
  const src = actx.createBufferSource();
  src.buffer = buf;
  src.connect(actx.destination);
  const now = actx.currentTime;
  // Keep about 60 ms queued: enough to cover Wi-Fi jitter, little enough to stay in step with the picture.
  if (nextAt < now + 0.01 || nextAt > now + 0.25) nextAt = now + 0.06;
  src.start(nextAt);
  nextAt += buf.duration;
}

function toggleSound() {
  muted = !muted;
  localStorage.setItem("nb-mirror-muted", muted ? "1" : "0");
  if (!muted && actx && actx.state !== "running") actx.resume();
  soundButtons();
}

// ---------- stream ----------

let frames = 0;
let bytes = 0;
let total = 0;
const t0 = Date.now();
setInterval(() => {
  if (ended) return;
  // While nothing is shown yet, say what is (or isn't) arriving, so a problem can be told apart.
  if (!stats.decoded && !$("center").classList.contains("hidden") && $("spinner") && !$("spinner").classList.contains("hidden")) {
    const s = (Date.now() - t0) / 1000;
    const mb = `${(total / 1e6).toFixed(1)} MB arrived`;
    $("sub").textContent = !total ? (s > 4 ? "Nothing has arrived from the phone yet. Check that it shows “Showing your screen”." : "")
      : !stats.video ? (s > 4 ? `${mb}, only sound so far: the phone isn't sending pictures yet.` : "")
      : stats.codec ? `${mb}, ${stats.video} pictures, waiting for the first one to show (${stats.stage}, ${stats.errors} errors)…`
      : `${mb}, ${stats.video} pictures (${stats.keys} key), ${stats.config ? "starting the video decoder…" : "no picture settings yet…"}`;
  }
  const mbps = (bytes * 8) / 1e6;
  $("stat").textContent = stats.decoded ? `${frames} fps · ${mbps.toFixed(1)} Mbps` : "";
  frames = 0;
  bytes = 0;
}, 1000);

function handle(kind, flags, pts, data) {
  stats.packets++;
  bytes += data.length;
  total += data.length;
  if (kind === 0) {
    try { info = Object.assign(info, JSON.parse(new TextDecoder().decode(data))); } catch (_) {}
    if (info.name) { $("name").textContent = info.name; document.title = info.name + " · Nearbox"; }
    setupSound();
  } else if (kind === 1) {
    stats.config++;
    // New parameter sets (the phone turned, or its encoder restarted): start a fresh decoder.
    const changed = !params || params.length !== data.length || params.some((b, i) => b !== data[i]);
    params = data;
    const c = codecFrom(data);
    if (c && (changed || !decoder)) { codec = c; makeDecoder(c); } else waitKey = true;
  } else if (kind === 2) {
    video(flags, pts, data);
  } else if (kind === 3) {
    sound(data);
  } else if (kind === 4) {
    let r = "ended";
    try { r = JSON.parse(new TextDecoder().decode(data)).reason || r; } catch (_) {}
    finish(r);
  }
}

function finish(reason) {
  if (ended) return;
  ended = true;
  stats.ended = reason;
  $("dot").classList.remove("live");
  $("stat").textContent = "";
  soundButtons();
  const byPhone = reason === "finished" || reason === "stopped on the phone";
  const byPc = reason === "stopped";
  const close = { label: "Close", run: () => command("close") };
  if (byPhone || byPc) {
    center(byPc ? "You stopped mirroring" : "The phone stopped mirroring", "This window closes by itself.", close);
    setTimeout(() => command("close"), 3500);
  } else {
    center("The phone's screen stopped coming through", reason === "connection lost" ? "The Wi-Fi connection dropped. Start mirroring again on the phone." : reason, close);
  }
}

async function run() {
  if (!("VideoDecoder" in window)) {
    center("This PC can't play the phone's screen", "Microsoft Edge WebView2 is too old. Updating Windows or WebView2 fixes this.");
    return;
  }
  if (cfg.n) $("name").textContent = cfg.n;
  let res;
  try {
    res = await fetch(cfg.u, { cache: "no-store" });
  } catch (e) {
    finish("Nearbox couldn't open the stream.");
    return;
  }
  if (!res.ok) { finish("This screen isn't showing any more."); return; }
  const reader = res.body.getReader();
  let buf = new Uint8Array(1 << 21);
  let start = 0;
  let end = 0;
  for (;;) {
    let chunk;
    try { chunk = await reader.read(); } catch (_) { break; }
    if (chunk.done) break;
    const v = chunk.value;
    if (end + v.length > buf.length) {
      // Move what is left to the front, growing the buffer when a packet is bigger than it.
      const left = end - start;
      const nb = left + v.length > buf.length ? new Uint8Array(Math.max(buf.length * 2, left + v.length)) : buf;
      if (nb === buf) buf.copyWithin(0, start, end); else nb.set(buf.subarray(start, end), 0);
      buf = nb;
      start = 0;
      end = left;
    }
    buf.set(v, end);
    end += v.length;
    while (end - start >= 4) {
      const dv = new DataView(buf.buffer, start);
      const n = dv.getUint32(0);
      if (end - start < 4 + n) break;
      if (n >= 10) {
        const pts = Number(dv.getBigUint64(6));
        // Copy: the decoder may keep the data while this buffer is reused.
        handle(buf[start + 4], buf[start + 5], pts, buf.slice(start + 14, start + 4 + n));
      }
      start += 4 + n;
    }
    if (start === end) { start = 0; end = 0; }
  }
  finish("connection lost");
}

// ---------- window controls ----------

$("soundBtn").onclick = toggleSound;
$("soundHint").onclick = () => { if (actx) actx.resume(); };
$("fullBtn").onclick = () => command("fullscreen");
canvas.ondblclick = () => command("fullscreen");
$("stopBtn").onclick = () => {
  command("stop");
  finish("stopped");
};
document.addEventListener("keydown", (e) => {
  if (e.key === "F11") { e.preventDefault(); command("fullscreen"); }
  if (e.key === "Escape") command("exit-fullscreen");
});
// Any click counts as permission to play sound.
document.addEventListener("pointerdown", () => { if (actx && !muted && actx.state !== "running") actx.resume(); });

let idle = null;
function wake() {
  document.body.classList.remove("idle");
  clearTimeout(idle);
  idle = setTimeout(() => { if (stats.decoded && !ended) document.body.classList.add("idle"); }, 2500);
}
document.addEventListener("mousemove", wake);
wake();
$("soundBtn").innerHTML = muted ? SOUND_OFF : SOUND_ON;
run();
