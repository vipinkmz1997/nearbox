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

  // Live build details: exact sizes, build date, commit and SHA-256 from the downloads folder.
  const fmtMB = (bytes) => `${(bytes / 1e6).toFixed(1)} MB`;
  fetch(`https://api.github.com/repos/${REPO}/contents/downloads?ref=main`)
    .then((r) => (r.ok ? r.json() : Promise.reject()))
    .then((items) => {
      for (const it of items) {
        document.querySelectorAll(`[data-size="${it.name}"]`).forEach((el) => (el.textContent = fmtMB(it.size)));
      }
    })
    .catch(() => {});

  fetch(`${RAW}README.md`, { cache: "no-cache" })
    .then((r) => (r.ok ? r.text() : Promise.reject()))
    .then((md) => {
      const m = md.match(/commit `([0-9a-f]{6,40})` on (\d{4}-\d{2}-\d{2})/);
      if (m) {
        const date = new Date(`${m[2]}T00:00:00Z`).toLocaleDateString(undefined, {
          day: "numeric", month: "long", year: "numeric", timeZone: "UTC",
        });
        const build = document.getElementById("build");
        build.textContent = `Free and open source. Latest build from ${date}, `;
        const a = document.createElement("a");
        a.href = `https://github.com/${REPO}/commit/${m[1]}`;
        a.textContent = `commit ${m[1]}`;
        build.append(a, ", tested before release.");
      }
      for (const name of ["Nearbox-Setup.exe", "Nearbox.apk"]) {
        const esc = name.replace(/[.]/g, "\\.");
        const h = md.match(new RegExp(`${esc}\\][^\\n]*\`([0-9a-f]{64})\``));
        const el = document.querySelector(`[data-sha="${name}"]`);
        if (el) el.textContent = h ? h[1] : "See the downloads folder on GitHub";
      }
    })
    .catch(() => {
      document.querySelectorAll("[data-sha]").forEach((el) => (el.textContent = "See the downloads folder on GitHub"));
    });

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
