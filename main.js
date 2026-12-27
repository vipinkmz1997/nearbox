(() => {
  const REPO = "vipinkmz1997/nearbox";
  const RAW = `https://raw.githubusercontent.com/${REPO}/main/downloads/`;

  // Put the download that fits this device first and make it the main button.
  const ua = navigator.userAgent || "";
  const isAndroid = /Android/i.test(ua);
  const win = document.querySelector(".dl-win");
  const android = document.querySelector(".dl-android");
  if (isAndroid) {
    android.classList.add("primary");
    android.parentNode.insertBefore(android, win);
  } else {
    win.classList.add("primary");
  }

  // Live details: the current file names (they carry the version), exact sizes, date and SHA-256.
  const fmtMB = (bytes) => `${(bytes / 1e6).toFixed(1)} MB`;
  fetch(`${RAW}latest.json`, { cache: "no-cache" })
    .then((r) => (r.ok ? r.json() : Promise.reject()))
    .then((l) => {
      for (const [os, name, sha] of [["windows", l.windows, l.windows_sha256], ["android", l.android, l.android_sha256]]) {
        const a = document.querySelector(`.dl[data-os="${os}"]`);
        if (a && name) { a.href = RAW + name; a.setAttribute("download", name); }
        document.querySelectorAll(`[data-file="${os}"]`).forEach((el) => (el.textContent = name));
        document.querySelectorAll(`[data-size="${os}"]`).forEach((el) => (el.dataset.name = name));
        document.querySelectorAll(`[data-sha="${os}"]`).forEach((el) => (el.textContent = sha || "Not available right now"));
      }
      return fetch(`https://api.github.com/repos/${REPO}/contents/downloads?ref=main`);
    })
    .then((r) => (r.ok ? r.json() : Promise.reject()))
    .then((items) => {
      for (const it of items) {
        document.querySelectorAll(`[data-size]`).forEach((el) => { if (el.dataset.name === it.name) el.textContent = fmtMB(it.size); });
      }
    })
    .catch(() => {
      document.querySelectorAll("[data-sha]").forEach((el) => { if (el.textContent === "Loading…") el.textContent = "Not available right now"; });
    });

  fetch(`${RAW}README.md`, { cache: "no-cache" })
    .then((r) => (r.ok ? r.text() : Promise.reject()))
    .then((md) => {
      const v = md.match(/Version (\d+\.\d+\.\d+)/);
      if (v) document.getElementById("versionNum").textContent = v[1];
      // "Updated on 2026-12-25 at 05:15 UTC" (older builds only give the day).
      const m = md.match(/on (\d{4}-\d{2}-\d{2})(?: at (\d{2}:\d{2}) UTC)?/);
      if (m) {
        const when = new Date(`${m[1]}T${m[2] || "00:00"}:00Z`);
        const day = when.toLocaleDateString(undefined, { day: "numeric", month: "long", year: "numeric", timeZone: m[2] ? undefined : "UTC" });
        const time = m[2] ? when.toLocaleTimeString(undefined, { hour: "numeric", minute: "2-digit" }) : "";
        document.getElementById("versionDate").textContent = `Updated ${day}${time ? ", " + time : ""}`;
        document.getElementById("versionDate").title = m[2] ? `${m[1]} ${m[2]} UTC` : m[1];
      }
    })
    .catch(() => {});

  // The beam: pieces of a file travel PC -> phone and get checked one by one.
  const svgNS = "http://www.w3.org/2000/svg";
  const fig = document.querySelector(".beam");
  const arc = document.getElementById("arc");
  const fill = document.getElementById("arcFill");
  const packets = document.getElementById("packets");
  const checks = document.getElementById("checks");
  const pct = document.getElementById("pct");
  const bar = document.getElementById("bar");
  const status = document.getElementById("status");
  const fileName = document.getElementById("fileName");
  const fileSize = document.getElementById("fileSize");
  if (!arc || !arc.getTotalLength) return;

  const L = arc.getTotalLength();
  fill.style.strokeDasharray = `${L}`;
  fill.style.strokeDashoffset = `${L}`;

  const PIECES = 12;
  const boxes = [];
  for (let i = 0; i < PIECES; i++) {
    const r = document.createElementNS(svgNS, "rect");
    r.setAttribute("x", (i % 6) * 12.6);
    r.setAttribute("y", Math.floor(i / 6) * 13);
    r.setAttribute("width", 9);
    r.setAttribute("height", 9);
    r.setAttribute("rx", 2);
    r.setAttribute("class", "chk");
    checks.appendChild(r);
    boxes.push(r);
  }

  const files = [
    ["trip-video.mp4", "1.4 GB"],
    ["Wedding photos", "312 files"],
    ["design-final.psd", "860 MB"],
  ];

  const setProgress = (n) => {
    const p = n / PIECES;
    pct.textContent = `${Math.round(p * 100)}%`;
    bar.setAttribute("width", (72 * p).toFixed(1));
    boxes.forEach((b, i) => b.classList.toggle("ok", i < n));
  };

  const reduce = window.matchMedia("(prefers-reduced-motion: reduce)");
  if (reduce.matches) {
    fill.style.strokeDashoffset = "0";
    setProgress(PIECES);
    status.textContent = "All verified";
    status.classList.add("done");
    return;
  }
  fig.classList.add("live");

  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const fly = (dur) =>
    new Promise((resolve) => {
      const c = document.createElementNS(svgNS, "rect");
      c.setAttribute("width", 10);
      c.setAttribute("height", 10);
      c.setAttribute("rx", 2.5);
      c.setAttribute("class", "packet");
      packets.appendChild(c);
      const t0 = performance.now();
      const step = (t) => {
        const k = Math.min(1, (t - t0) / dur);
        const e = k < 0.5 ? 2 * k * k : 1 - Math.pow(-2 * k + 2, 2) / 2;
        const pt = arc.getPointAtLength(e * L);
        c.setAttribute("x", pt.x - 5);
        c.setAttribute("y", pt.y - 5);
        c.style.opacity = k > 0.92 ? String((1 - k) / 0.08) : "1";
        if (k < 1) requestAnimationFrame(step);
        else { c.remove(); resolve(); }
      };
      requestAnimationFrame(step);
    });

  let visible = true;
  new IntersectionObserver(([e]) => (visible = e.isIntersecting)).observe(fig);

  (async function loop() {
    let f = 0;
    for (;;) {
      const [name, size] = files[f++ % files.length];
      fileName.textContent = name;
      fileSize.textContent = size;
      setProgress(0);
      status.textContent = "Verifying";
      status.classList.remove("done");
      fill.style.transition = "stroke-dashoffset .6s ease";
      fill.style.strokeDashoffset = `${L}`;
      await sleep(700);
      fill.style.strokeDashoffset = "0";
      await sleep(500);
      let done = 0;
      const flights = [];
      for (let i = 0; i < PIECES; i++) {
        while (!visible || document.hidden) await sleep(300);
        flights.push(fly(900).then(() => setProgress(++done)));
        await sleep(230);
      }
      await Promise.all(flights);
      status.textContent = "All verified";
      status.classList.add("done");
      await sleep(2600);
    }
  })();
})();
