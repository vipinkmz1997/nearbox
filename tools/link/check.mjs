// Checks the phone's browser link page (protocol/link/index.html) in Chromium against the Kotlin
// engine's link server (the same code the phone runs): asking, being allowed, downloading from the
// phone, uploading files and a folder to it, and being turned away (CI: link-check job).
//   node tools/link/check.mjs <nearbox-jvm> <screens dir>
import { chromium } from "playwright";
import { spawn } from "child_process";
import { createInterface } from "readline";
import { mkdirSync, writeFileSync, readFileSync, existsSync, rmSync } from "fs";
import { randomBytes, createHash } from "crypto";

const jvm = process.argv[2];
const out = process.argv[3] || "link-screens";
mkdirSync(out, { recursive: true });
const fail = (m) => { console.error("::error::browser link: " + m); process.exit(1); };
const sha = (b) => createHash("sha256").update(b).digest("hex");

const W = "/tmp/link-check";
rmSync(W, { recursive: true, force: true });
mkdirSync(`${W}/share`, { recursive: true });
mkdirSync(`${W}/pc/Album`, { recursive: true });
const video = randomBytes(5_000_000), notes = Buffer.from("Meeting notes\nfrom the phone\n");
writeFileSync(`${W}/share/holiday.mp4`, video);
writeFileSync(`${W}/share/notes.txt`, notes);
const big = randomBytes(21_000_000), small = Buffer.from("hello phone");
writeFileSync(`${W}/pc/presentation.pptx`, big);
writeFileSync(`${W}/pc/hello.txt`, small);
writeFileSync(`${W}/pc/Album/one.jpg`, randomBytes(300_000));
writeFileSync(`${W}/pc/Album/two.jpg`, randomBytes(200_000));

const port = 53990;
const srv = spawn(jvm, ["link", "--dir", `${W}/in`, "--port", String(port), "--name", "Vipin's phone", `${W}/share/holiday.mp4`, `${W}/share/notes.txt`],
  { stdio: ["pipe", "pipe", "inherit"] });
const visitors = [];
const received = [];
let listening;
const ready = new Promise((r) => { listening = r; });
createInterface({ input: srv.stdout }).on("line", (l) => {
  console.log("phone:", l.slice(0, 200));
  let e; try { e = JSON.parse(l); } catch { return; }
  if (e.event === "listening") listening();
  if (e.event === "visitor") visitors.push(e);
  if (e.event === "received") received.push(e);
});
await Promise.race([ready, new Promise((_, rej) => setTimeout(() => rej(new Error("no start")), 60000))]).catch(() => fail("the link server didn't start"));
const until = async (what, f, ms = 15000) => { const t = Date.now() + ms; while (Date.now() < t) { if (await f()) return; await new Promise((r) => setTimeout(r, 200)); } fail(what); };

const browser = await chromium.launch();
const url = `http://127.0.0.1:${port}/`;
try {
  // 1. The computer opens the link and is asked to wait for the phone.
  const ctx = await browser.newContext({ acceptDownloads: true, viewport: { width: 1100, height: 760 } });
  const page = await ctx.newPage();
  page.on("pageerror", (e) => fail("page error: " + e.message));
  page.on("console", (m) => console.log("page:", m.text()));
  await page.goto(url);
  await page.getByText("Allow this computer on your phone").waitFor({ timeout: 10000 });
  await until("the phone was never asked", () => visitors.length === 1);
  const code = (await page.locator("#code").textContent()).trim();
  if (code !== visitors[0].code) fail(`codes differ: page ${code}, phone ${visitors[0].code}`);
  console.log(`ok: waiting, same code ${code} on both, phone sees "${visitors[0].agent}"`);
  await page.screenshot({ path: `${out}/link-waiting.png` });

  // 2. The phone allows it: the page opens by itself with the phone's files.
  srv.stdin.write("allow\n");
  await page.getByText("Connected to Vipin's phone").waitFor({ timeout: 10000 });
  await page.getByText("holiday.mp4").waitFor({ timeout: 5000 });
  console.log("ok: allowed, files from the phone listed");

  // 3. Download from the phone.
  const row = page.locator(".row", { hasText: "notes.txt" });
  const [dl] = await Promise.all([page.waitForEvent("download"), row.getByRole("button", { name: "Download" }).click()]);
  const dlPath = `${W}/dl-notes.txt`;
  await dl.saveAs(dlPath);
  if (sha(readFileSync(dlPath)) !== sha(notes)) fail("downloaded notes.txt differs");
  if (dl.suggestedFilename() !== "notes.txt") fail("download name is " + dl.suggestedFilename());
  const [dl2] = await Promise.all([page.waitForEvent("download"), page.locator(".row", { hasText: "holiday.mp4" }).getByRole("button", { name: "Download" }).click()]);
  await dl2.saveAs(`${W}/dl-holiday.mp4`);
  if (sha(readFileSync(`${W}/dl-holiday.mp4`)) !== sha(video)) fail("downloaded holiday.mp4 differs");
  console.log("ok: both downloads are byte-identical");

  // 4. Upload two files (one in several pieces) and a folder.
  await page.setInputFiles("#files", [`${W}/pc/presentation.pptx`, `${W}/pc/hello.txt`]);
  let folder = true;
  try { await page.setInputFiles("#dir", `${W}/pc/Album`); } catch (e) { folder = false; console.log("note: this Playwright can't pick a folder: " + e.message); }
  await page.screenshot({ path: `${out}/link-uploading.png` });
  const want = folder ? 4 : 2;
  await until(`uploads didn't finish (${received.length} of ${want})`, async () => received.length >= want && (await page.getByText("Saved on the phone").count()) >= want, 60000);
  const check = (rel, buf) => { const f = `${W}/in/${rel}`; if (!existsSync(f) || sha(readFileSync(f)) !== sha(buf)) fail(`${rel} didn't arrive intact`); };
  check("presentation.pptx", big);
  check("hello.txt", small);
  if (folder) { check("Album/one.jpg", readFileSync(`${W}/pc/Album/one.jpg`)); check("Album/two.jpg", readFileSync(`${W}/pc/Album/two.jpg`)); }
  console.log(`ok: ${want} uploads saved on the phone, byte-identical` + (folder ? ", folder kept" : ""));
  await page.screenshot({ path: `${out}/link-connected.png` });
  await page.emulateMedia({ colorScheme: "dark" });
  await page.screenshot({ path: `${out}/link-connected-dark.png` });

  // 5. The same file again is a second copy, not an overwrite.
  await page.setInputFiles("#files", [`${W}/pc/hello.txt`]);
  await until("second copy didn't arrive", () => received.some((r) => r.saved_as === "hello (1).txt"), 20000);
  console.log("ok: sending the same file again made hello (1).txt");

  // 6. A narrow window (a phone's browser) still works.
  const narrow = await browser.newPage({ viewport: { width: 390, height: 800 } });
  // 7. Another browser asks too, and the phone turns it away.
  await narrow.goto(url);
  await narrow.getByText("Allow this computer on your phone").waitFor({ timeout: 10000 });
  await until("the phone wasn't asked about the second browser", () => visitors.length === 2);
  srv.stdin.write("block\n");
  await narrow.getByText("This browser was turned away").waitFor({ timeout: 10000 });
  await narrow.screenshot({ path: `${out}/link-blocked-narrow.png` });
  console.log("ok: a second browser had to ask, and was turned away");
  // The first browser is still connected.
  if ((await page.getByText("Connected to Vipin's phone").count()) !== 1) fail("first browser lost its connection");
  console.log("browser link: all checks passed");
} finally {
  await browser.close();
  srv.kill();
}
process.exit(0);
