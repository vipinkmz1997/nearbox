// Screenshots of the website (site/) on a desktop and a phone, for review (CI: pages.yml).
import { chromium } from "playwright";
import { mkdirSync } from "fs";
import { resolve } from "path";
const out = process.argv[2] || "site-screens";
mkdirSync(out, { recursive: true });
const page = `file://${resolve("site/index.html")}`;
const browser = await chromium.launch();
for (const [name, opts] of [
  ["desktop", { viewport: { width: 1366, height: 860 } }],
  ["desktop-dark", { viewport: { width: 1366, height: 860 }, colorScheme: "dark" }],
  ["phone", { viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, userAgent: "Mozilla/5.0 (Linux; Android 14) Mobile" }],
]) {
  const ctx = await browser.newContext(opts);
  const p = await ctx.newPage();
  await p.goto(page, { waitUntil: "networkidle" });
  await p.waitForTimeout(1200);
  await p.screenshot({ path: `${out}/site-${name}.png` });
  await p.screenshot({ path: `${out}/site-${name}-full.png`, fullPage: true });
  await ctx.close();
}
await browser.close();
console.log("site screenshots in", out);
