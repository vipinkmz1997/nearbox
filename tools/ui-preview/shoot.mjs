// Renders the Windows UI with sample data and saves screenshots (CI: ui-preview job).
import { chromium } from "playwright";
import { mkdirSync } from "fs";
import { resolve } from "path";
const out = process.argv[2] || "screens";
mkdirSync(out, { recursive: true });
const page = resolve("windows/ui/preview.html");
const browser = await chromium.launch();
const ctx = await browser.newContext({ viewport: { width: 1100, height: 740 }, deviceScaleFactor: 1 });
for (const scene of ["home", "empty", "offer", "home-dark", "offer-dark"]) {
  const p = await ctx.newPage();
  await p.goto(`file://${page}?scene=${scene}`);
  await p.waitForTimeout(600);
  if (scene.includes("settings")) await p.click("#settingsBtn");
  await p.screenshot({ path: `${out}/windows-${scene}.png` });
  await p.close();
}
const p = await ctx.newPage();
await p.goto(`file://${page}?scene=home`);
await p.waitForTimeout(400);
await p.click("#settingsBtn");
await p.waitForTimeout(400);
await p.screenshot({ path: `${out}/windows-settings.png` });
await browser.close();
console.log("screenshots in", out);
