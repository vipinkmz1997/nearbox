// Plays a real H.264 stream through the PC engine into the phone-screen window (windows/ui/mirror.html)
// in Chromium, and checks that pictures are decoded and drawn (CI: ui-preview job). Twice: once as most
// phones send it, and once like phones that send no separate picture settings and don't mark key frames.
//   node tools/ui-preview/mirror-test.mjs <nearbox-cli> <out dir>
import { chromium } from "playwright";
import { spawn } from "child_process";
import { createInterface } from "readline";
import { mkdirSync } from "fs";

const cli = process.argv[2];
const out = process.argv[3] || "screens";
mkdirSync(out, { recursive: true });
const fail = (m) => { console.error("::error::mirror viewer: " + m); process.exit(1); };
const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });

async function play(name, port, extra) {
  const rx = spawn(cli, ["receive", "--identity", "/tmp/mt-r", "--dir", "/tmp/mt-in", "--port", String(port), "--once"]);
  let listening;
  const ready = new Promise((r) => { listening = r; });
  const started = new Promise((resolve) => {
    createInterface({ input: rx.stdout }).on("line", (l) => {
      console.log(`pc (${name}):`, l.slice(0, 200));
      const e = JSON.parse(l);
      if (e.event === "listening") listening();
      if (e.event === "mirror-started") resolve(e);
    });
  });
  await ready;
  const tx = spawn(cli, ["mirror-send", "--identity", "/tmp/mt-s", "--to", `127.0.0.1:${port}`, "--h264", "tools/ui-preview/mirror-test.h264",
    "--fps", "30", "--secs", "9", "--audio", "--w", "360", "--h", "640", ...extra], { stdio: ["ignore", "inherit", "inherit"] });
  const ev = await Promise.race([started, new Promise((r) => setTimeout(() => r(null), 15000))]);
  if (!ev) fail(`${name}: the PC never started showing the stream`);

  const page = await browser.newPage({ viewport: { width: 420, height: 760 } });
  page.on("console", (m) => console.log("page:", m.text()));
  page.on("pageerror", (e) => console.log("page error:", e.message));
  // The page as the Windows app opens it: served by the PC engine's local stream server.
  await page.goto(ev.view);
  let st = null;
  for (let i = 0; i < 80; i++) {
    await page.waitForTimeout(100);
    st = await page.evaluate(() => window.__nbStats);
    if (st.decoded >= 60) break;
  }
  console.log(`${name}: viewer after start:`, JSON.stringify(st));
  await page.mouse.move(200, 200);
  await page.waitForTimeout(150);
  await page.screenshot({ path: `${out}/windows-mirror-viewer${name === "usual" ? "" : "-" + name}.png` });
  // The picture is not blank: the test pattern has bright colours.
  const lit = await page.evaluate(() => {
    const c = document.getElementById("screen");
    const d = c.getContext("2d").getImageData(0, 0, c.width, c.height).data;
    let n = 0;
    for (let i = 0; i < d.length; i += 4 * 97) if (d[i] + d[i + 1] + d[i + 2] > 120) n++;
    return { w: c.width, h: c.height, lit: n };
  });
  console.log(`${name}: canvas:`, JSON.stringify(lit));
  await new Promise((r) => tx.on("exit", r));
  await page.waitForTimeout(800);
  st = await page.evaluate(() => window.__nbStats);
  console.log(`${name}: viewer at end:`, JSON.stringify(st));
  await page.close();
  rx.kill();
  if (!st.codec.startsWith("avc1.")) fail(`${name}: no decoder was set up: ` + JSON.stringify(st));
  if (st.decoded < 60) fail(`${name}: only ${st.decoded} pictures were decoded`);
  if (lit.w !== 360 || lit.h !== 640 || lit.lit < 50) fail(`${name}: the picture is blank or the wrong size: ` + JSON.stringify(lit));
  if (st.audio < 30) fail(`${name}: sound packets didn't arrive: ` + st.audio);
  if (st.ended !== "finished") fail(`${name}: the end of the stream wasn't shown: ` + st.ended);
}

await play("usual", 54990, []);
await play("in-band", 54991, ["--no-config", "--no-key-flag"]);
await browser.close();
console.log("mirror viewer ok");
