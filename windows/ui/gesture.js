// Gesture sharing on the PC: catch a file a trusted phone is holding by showing an open hand to the
// webcam. MediaPipe's hand tracker runs inside the app (no internet); the webcam is on only while a
// file is held for this PC and "Catch with webcam" is on. Same rules as the phone (android/core Gesture.kt).

const TIPS = [8, 12, 16, 20];
const PIPS = [6, 10, 14, 18];

/** "open", "fist" or "other" for 21 hand points ({x, y}, 0 to 1). */
export function classify(pts) {
  if (!pts || pts.length < 21) return "other";
  const d = (a, b) => Math.hypot(a.x - b.x, a.y - b.y);
  const w = pts[0];
  if (d(w, pts[9]) < 1e-4) return "other";
  let extended = 0, curled = 0;
  for (let k = 0; k < 4; k++) {
    const r = d(w, pts[TIPS[k]]) / Math.max(d(w, pts[PIPS[k]]), 1e-6);
    if (r > 1.25) extended++; else if (r < 1.05) curled++;
  }
  if (extended === 4 || (extended === 3 && curled === 0)) return "open";
  if (curled >= 3 && extended === 0) return "fist";
  return "other";
}

/** An open hand held this long (ms) catches. */
const STEADY_MS = 250;

let landmarker = null;
let loading = null;
let stream = null;
let video = null;
let running = false;
let openSince = 0;
let caught = false;
let want = { waiting: false, webcam: false };

const note = (n) => window.nbGestureNote && window.nbGestureNote(n);

async function loadTracker() {
  if (landmarker) return landmarker;
  if (!loading) {
    loading = (async () => {
      const mp = await import("./vendor/mediapipe/vision_bundle.js");
      const fileset = await mp.FilesetResolver.forVisionTasks("vendor/mediapipe");
      landmarker = await mp.HandLandmarker.createFromOptions(fileset, {
        baseOptions: { modelAssetPath: "vendor/mediapipe/hand_landmarker.task", delegate: "CPU" },
        runningMode: "VIDEO",
        numHands: 1,
        minHandDetectionConfidence: 0.5,
        minHandPresenceConfidence: 0.5,
        minTrackingConfidence: 0.5,
      });
      return landmarker;
    })().catch((e) => { loading = null; throw e; });
  }
  return loading;
}

async function start() {
  if (running) return;
  running = true;
  caught = false;
  openSince = 0;
  note("Starting the webcam…");
  try {
    stream = await navigator.mediaDevices.getUserMedia({ video: { width: 640, height: 480, facingMode: "user" }, audio: false });
    if (!running) { stop(); return; }
    video = document.getElementById("gestureCam") || Object.assign(document.createElement("video"), { id: "gestureCam", muted: true, playsInline: true, autoplay: true });
    video.srcObject = stream;
    const panel = document.getElementById("heldPanel");
    if (!video.parentElement && panel) panel.insertBefore(video, panel.querySelector(".t-actions"));
    await video.play();
    const lm = await loadTracker();
    note("Show an open hand to your webcam to catch it");
    loop(lm);
  } catch (e) {
    running = false;
    stopStream();
    note(e && e.name === "NotAllowedError" ? "Windows didn't allow the webcam. Press Catch instead." :
      e && e.name === "NotFoundError" ? "No webcam found. Press Catch instead." : "The webcam couldn't start. Press Catch instead.");
    console.error(e);
  }
}

function loop(lm) {
  if (!running || !video) return;
  let last = -1;
  const step = () => {
    if (!running || !video) return;
    if (video.readyState >= 2 && video.currentTime !== last) {
      last = video.currentTime;
      const now = performance.now();
      let pose = "none";
      try {
        const r = lm.detectForVideo(video, now);
        pose = r.landmarks && r.landmarks[0] ? classify(r.landmarks[0]) : "none";
      } catch (e) { console.error(e); }
      if (pose === "open") {
        if (!openSince) openSince = now;
        if (!caught && now - openSince >= STEADY_MS) {
          caught = true;
          note("Caught!");
          window.__TAURI__.core.invoke("gesture_claim", { id: null }).catch(console.error);
          setTimeout(stop, 600);
          return;
        }
      } else openSince = 0;
    }
    requestAnimationFrame(step);
  };
  requestAnimationFrame(step);
}

function stopStream() {
  if (stream) stream.getTracks().forEach((t) => t.stop());
  stream = null;
  if (video) { video.srcObject = null; video.remove(); video = null; }
}

function stop() {
  running = false;
  stopStream();
}

window.addEventListener("nb-held", (e) => {
  want = e.detail;
  if (want.waiting && want.webcam) start(); else if (running) stop();
});

// For the CI check: classify the hand in a picture with the real tracker (tools/ui-preview).
window.nbGestureSelfTest = async (img) => {
  const mp = await import("./vendor/mediapipe/vision_bundle.js");
  const fileset = await mp.FilesetResolver.forVisionTasks("vendor/mediapipe");
  const t = await mp.HandLandmarker.createFromOptions(fileset, {
    baseOptions: { modelAssetPath: "vendor/mediapipe/hand_landmarker.task", delegate: "CPU" }, runningMode: "IMAGE", numHands: 1,
  });
  const r = t.detect(img);
  t.close();
  return r.landmarks && r.landmarks[0] ? classify(r.landmarks[0]) : "none";
};
