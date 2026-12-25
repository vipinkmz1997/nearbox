# Nearbox development progress

Newest first. Architecture and the original plan: the Claude Doc "Offline file sharing app:
architecture and roadmap" (kept in sync with this file). Byte-level protocol: `protocol.md`.

## Status on 2026-12-25 (0.1.0)

| Area | State | How it was checked |
|---|---|---|
| 2026-12-25 | fix | CI build #8 hung for 30 minutes in the Windows engine test `corrupted_bytes_never_reach_disk`: the Windows sender waited forever on a write the other side never read. The sender now gives up after 45 s of a blocked write, the test proxy no longer breaks after its fault, tests fail after 150 s, and every CI job has a time limit. |
| 2026-12-25 | fix | Windows app: the transfer row blinked during transfers (every progress update rebuilt it and replayed its fade-in). Rows now update in place; the UI preview job checks it. Latest installer and APK live in `downloads/`. |
| Transfer engine, Windows side (Rust) | Done | 20 automated tests on Linux and on Windows (GitHub runner) |
| Transfer engine, Android side (Kotlin) | Done | 12 automated tests on the JVM |
| Both engines talking to each other | Done | Interop script: real TLS transfers in both directions |
| Windows app (Tauri) | Built, not yet run by a person | Type-checked for Windows, installer builds in CI, UI rendered and screenshotted |
| Android app (Compose) | Built and run on an emulator | End-to-end test on an Android 14 emulator against the PC engine |
| Installers | Done | `Nearbox_0.1.0_x64-setup.exe` and `Nearbox.apk` as artifacts of every CI run on `main` |
| Real Wi-Fi, real phone, real PC | **Not tested yet** | Needs Vipin's devices: `testing-guide.md` |
| Connect directly (PC network, phone hotspot) | Written, **untested** | Depends on the PC's Wi-Fi driver; needs real hardware |

## Test results (measured, not estimated)

All in GitHub Actions or the build container; none of these involve real Wi-Fi.

**Engine speed and memory (loopback, TLS 1.3 on, SHA-256 on both sides)**
- Rust → Rust: 1 GiB in 1.92 s (560 MB/s); 5 GiB in 9.2 s, peak memory 11 MB sender and
  11 MB receiver. The engine is far faster than any Wi-Fi link, so Wi-Fi will be the limit.
- Rust → Kotlin (JVM): 1 GiB in 2.6 s. Kotlin → Rust: 1 GiB in 3.1 s. (JVM process memory
  ~160 MB is the desktop JVM itself; Android's runtime is much leaner.)

**Correctness (automated, in both engines unless noted)**
- Files and nested folders arrive byte-identical, including empty files and empty folders.
- Both screens show the same 6-digit pairing code; a broken commitment is refused (Rust).
- Sending to a device whose identity changed is refused before anything is offered.
- Decline writes nothing. Cancel deletes partial data. Nothing is ever overwritten
  (`photo (1).jpg`, `Trip (1)/...`), also across repeated sends.
- Pause, then resend: only the missing part is sent; finished files aren't duplicated.
- Connection cut mid-file (fault proxy): no incomplete file appears; retry resumes.
- Bytes flipped on the wire: TLS rejects the connection; nothing bad reaches disk.
- 2,000 small files in nested folders (Rust).
- Malicious names (`../`, absolute paths, `C:\`, reserved names, control characters, 300-byte
  names, 65-level paths): 54 shared test vectors pass identically in Rust, Kotlin and the
  Python reference; hostile offers are declined before the user is even asked.

**Android 14 emulator against the PC engine (tools/android-e2e)**
- PC → phone: a 3 MB photo and a 40 MB video, accepted by tapping **Accept** on the phone,
  arrive in Download/Nearbox byte-identical.
- Same photo again: saved as `beach (1).jpg`.
- Phone taps **Decline**: the PC is told it was declined.
- Phone → PC: a file shared into Nearbox from another app goes to the PC, byte-identical.

## Platform decisions and limits found while building

- **Android storage**: received files go to `Download/Nearbox` through MediaStore pending
  entries, so no storage permission is needed and partial files survive for resume. Android
  chooses unique names itself. Limit: empty folders sent to the phone are skipped.
- **Android target**: minSdk 29 (Android 10), targetSdk 35. Targeting API 37 would need the
  new local network permission; planned for a later version.
- **Android background**: receives while the app is open, or for 10 minutes with a visible
  notification when switched on. Transfers run in a connected-device foreground service with
  Wi-Fi and CPU locks held only while active.
- **Windows firewall**: the installer adds one inbound rule for Nearbox (private and public
  networks), which is why it asks for administrator permission once.
- **Connect directly**: PC side uses Windows' Wi-Fi Direct "legacy" access point (works only
  if the Wi-Fi driver supports it); phone side uses Android's local-only hotspot and shows a
  standard Wi-Fi QR code the PC can scan or type.
- **Signing**: builds aren't code-signed (certificates cost money): Windows shows SmartScreen,
  Android needs "install unknown apps". The APK uses a one-off key per build until a key is
  added as a repository secret (`android-signing.md`).

## Next

1. Vipin runs `testing-guide.md` on real devices; record real Wi-Fi speeds here.
2. Fix whatever real hardware shows (expected areas: discovery on some routers, the PC
   hotspot on some Wi-Fi adapters, Windows firewall prompts).
3. If one TLS connection can't fill fast Wi-Fi 6 links, add parallel streams (designed for).
4. Android ↔ Android (same protocol, phone hotspot + QR), LocalSend compatibility (optional).

## Log

| Date (UTC) | Stage | What happened |
|---|---|---|
| 2026-12-24 | 5 | CI publishes Windows UI screenshots and runs the Android emulator end-to-end test; testing guide and docs written. Installers are CI artifacts (pushing a version tag from here was refused, so no release yet; a `v*` tag creates a draft release). |
| 2026-12-24 | 3 | Android app: Compose UI, MediaStore receiving with resume, share-to-Nearbox, foreground service, notifications with Accept/Decline, QR scanning, PC-network join, phone hotspot. APK builds in CI. |
| 2026-12-24 | 3 | Windows app: Tauri shell, tray, drag and drop, approval dialog, trusted devices, history, settings, light/dark, PC hotspot, NSIS installer with firewall rule. App logic in its own tested crate. Installer builds in CI; engine tests pass on Windows. |
| 2026-12-24 | 2 | Kotlin engine (pure JVM) with tests; Rust ↔ Kotlin interop script passes both ways including pause/resume and decline. |
| 2026-12-24 | 2 | Protocol v1 spec, shared test vectors (Python reference), Rust engine with 19 tests, CLI and fault proxy. |
| 2026-12-24 | 1 | Architecture approved (Kotlin + Compose, Rust + Tauri 2, one encrypted streaming protocol). |
