// Renders the Windows UI with sample data and saves screenshots (CI: ui-preview job).
import { chromium } from "playwright";
import { mkdirSync } from "fs";
import { resolve } from "path";
const out = process.argv[2] || "screens";
mkdirSync(out, { recursive: true });
const page = resolve("windows/ui/preview.html");
const browser = await chromium.launch();
const ctx = await browser.newContext({ viewport: { width: 1100, height: 740 }, deviceScaleFactor: 1 });
for (const scene of ["home", "empty", "offer", "home-dark", "offer-dark", "offer-text", "share", "sync-paused", "multi", "multi-dark", "room", "chat", "chat-dark", "mirror", "offer-mirror"]) {
  const p = await ctx.newPage();
  await p.goto(`file://${page}?scene=${scene}`);
  await p.waitForTimeout(600);
  if (scene.includes("settings")) await p.click("#settingsBtn");
  if (scene === "room") await p.locator("#roomPanel").scrollIntoViewIfNeeded();
  if (scene.startsWith("chat")) {
    await p.click("#chatBtn");
    await p.waitForTimeout(200);
    await p.locator(".conv").first().click();
    await p.waitForTimeout(300);
    if (!(await p.locator(".bubble").count())) { console.error("::error::conversation didn't open"); process.exit(1); }
  }
  if (scene.startsWith("multi")) {
    // Pick both devices: click the first, Ctrl+click the second.
    await p.locator(".device").nth(0).click();
    await p.locator(".device").nth(1).click({ modifiers: ["Control"] });
    await p.mouse.move(5, 5);
    await p.waitForTimeout(300);
    const title = await p.textContent("#dropTitle");
    if (!title.includes(" and ")) { console.error("::error::multi-select didn't pick two devices: " + title); process.exit(1); }
  }
  await p.screenshot({ path: `${out}/windows-${scene}.png` });
  await p.close();
}
const p = await ctx.newPage();
await p.goto(`file://${page}?scene=home`);
await p.waitForTimeout(400);
await p.click("#settingsBtn");
await p.waitForTimeout(400);
await p.screenshot({ path: `${out}/windows-settings.png` });

// Regression check: progress and state updates must update rows in place, not
// rebuild them (rebuilding replays the entrance animation, which blinks).
{
  const t = await ctx.newPage();
  await t.goto(`file://${page}?scene=home`);
  await t.waitForTimeout(800);
  const result = await t.evaluate(async () => {
    const id = "2".repeat(32);
    const row = document.getElementById("t-" + id);
    const dev = document.querySelector(".device");
    const hist = document.querySelector(".hist");
    for (let i = 1; i <= 20; i++) {
      window.__emit("nb-progress", { id, bytes_done: 1288000000 + i * 4000000, speed_bps: 61400000 + i });
      if (i % 5 === 3) window.__emit("nb-state", { state: JSON.parse(JSON.stringify(window.__STATE__)) });
      await new Promise((r) => setTimeout(r, 50));
    }
    const now = document.getElementById("t-" + id);
    const running = [...document.querySelectorAll(".transfer, .device")]
      .flatMap((el) => el.getAnimations()).filter((a) => a.playState === "running" && a.animationName === "pop").length;
    return {
      sameRow: row === now, sameDevice: dev === document.querySelector(".device"),
      sameHistory: hist === document.querySelector(".hist"), runningPop: running,
      text: now?.querySelector(".t-sub")?.textContent || "",
    };
  });
  console.log("flicker check:", JSON.stringify(result));
  if (!result.sameRow || !result.sameDevice || !result.sameHistory || result.runningPop || !result.text.includes("1.37 GB")) {
    console.error("::error::Windows UI redraws rows on progress updates (blinking)");
    process.exit(1);
  }
  await t.close();
}
await browser.close();
console.log("screenshots in", out);
