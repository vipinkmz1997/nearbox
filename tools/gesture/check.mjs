// CI check for gesture sharing on the PC: the real MediaPipe hand tracker, as the app loads it, must
// see an open hand, a fist and "something else" in MediaPipe's own test pictures (Apache 2.0).
//   node tools/gesture/check.mjs        (after tools/gesture/fetch-mediapipe.sh and npm i playwright)
import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import { chromium } from "playwright";

const ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../../windows/ui");
const types = { ".js": "text/javascript", ".wasm": "application/wasm", ".html": "text/html", ".task": "application/octet-stream" };
const server = http.createServer((req, res) => {
  const u = decodeURIComponent(new URL(req.url, "http://x").pathname);
  if (u === "/test.html") {
    res.writeHead(200, { "content-type": "text/html" });
    return res.end('<!doctype html><body><div id="heldPanel"></div><script type="module" src="gesture.js"></script></body>');
  }
  const f = path.join(ROOT, path.normalize(u));
  if (!f.startsWith(ROOT) || !fs.existsSync(f)) { res.writeHead(404); return res.end(); }
  res.writeHead(200, { "content-type": types[path.extname(f)] || "application/octet-stream" });
  fs.createReadStream(f).pipe(res);
});
await new Promise((r) => server.listen(0, "127.0.0.1", r));
const base = `http://127.0.0.1:${server.address().port}`;

async function picture(name) {
  const r = await fetch(`https://storage.googleapis.com/mediapipe-assets/${name}`);
  if (!r.ok) throw new Error(`can't get ${name}: ${r.status}`);
  return Buffer.from(await r.arrayBuffer()).toString("base64");
}
// [picture, crop (share of the width to keep: [from, to]), expected pose]
const cases = [["right_hands.jpg", [0.5, 1], "open"], ["fist.jpg", [0, 1], "fist"], ["victory.jpg", [0, 1], "other"]];

const browser = await chromium.launch();
const page = await browser.newPage();
page.on("console", (m) => console.log("  page:", m.text()));
await page.goto(`${base}/test.html`);
await page.waitForFunction(() => typeof window.nbGestureSelfTest === "function");
let bad = 0;
for (const [name, crop, want] of cases) {
  const b64 = await picture(name);
  const got = await page.evaluate(async ([b64, crop]) => {
    const img = new Image();
    img.src = "data:image/jpeg;base64," + b64;
    await img.decode();
    const c = document.createElement("canvas");
    const x0 = Math.round(img.width * crop[0]);
    c.width = Math.round(img.width * (crop[1] - crop[0])); c.height = img.height;
    c.getContext("2d").drawImage(img, x0, 0, c.width, c.height, 0, 0, c.width, c.height);
    return await window.nbGestureSelfTest(c);
  }, [b64, crop]);
  console.log(`${name}: ${got} (want ${want})`);
  if (got !== want) bad++;
}
await browser.close();
server.close();
if (bad) { console.log(`::error::gesture check: ${bad} picture(s) classified wrong`); process.exit(1); }
console.log("gesture check passed");
