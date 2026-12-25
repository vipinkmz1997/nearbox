# Nearbox

Fast, private, offline file sharing between a Windows PC and Android phones. No internet,
no cloud, no account: files go straight from one device to the other over Wi-Fi, encrypted.

- **Windows app**: Rust + Tauri 2 (one small installer, uses the WebView2 already in Windows 10/11).
- **Android app**: Kotlin + Jetpack Compose (Android 10 and newer).
- **One protocol** both apps speak: [`docs/protocol.md`](docs/protocol.md).

## Download

The newest builds are always in the [`downloads`](downloads) folder: `Nearbox-Setup.exe`
(Windows) and `Nearbox.apk` (Android). Every push to `main` rebuilds and tests both apps in
GitHub Actions and updates that folder once everything passes. Pushing a `v*` tag also creates
a draft GitHub release with both files.

- How to install and what to try first: [`docs/testing-guide.md`](docs/testing-guide.md)
- What's done, what's tested, what's next: [`docs/progress.md`](docs/progress.md)

## How it works

1. Both apps announce themselves on the local network (UDP multicast and broadcast) while open.
2. Picking a device opens one TLS 1.3 connection. Both sides prove their identity with a key
   made on first run; the first time, both screens show the same 6-digit code.
3. The receiver sees who is sending what and taps **Accept**. Nothing is written before that.
4. Files stream disk to disk through a 1 MB buffer. Each file is hashed (SHA-256) on both
   sides and only appears under its final name once the hash matches.
5. If the connection drops or someone pauses, sending again resumes where it stopped.

No shared Wi-Fi? **Connect directly**: the PC can host its own small Wi-Fi network and show a
QR code for the phone, or the phone can start a hotspot for the PC to join.

## Repository

```
docs/                 protocol.md, progress.md, testing-guide.md
protocol/test-vectors shared cases both engines must pass (safe names, codes, identities)
windows/engine        Rust transfer engine + nearbox-cli test tool
windows/app-core      desktop app logic (devices, approval, trust, history), no UI
windows/src-tauri     Windows shell: window, tray, PC hotspot, installer
windows/ui            HTML/CSS/JS interface
android/core          Kotlin transfer engine (pure JVM, tested on Linux) + nearbox-jvm tool
android/app           Android app (Compose)
tools/interop         Rust <-> Kotlin transfers in both directions
tools/android-e2e     emulator test: real Android app against the PC engine
```

## Develop

```sh
# Rust engine and desktop logic (Linux, macOS or Windows)
cd windows && cargo test -p nearbox-engine -p nearbox-app
# Kotlin engine (no Android SDK needed)
cd android/core && ../gradlew test
# Both engines against each other
tools/interop/run.sh 256
# Windows installer (on Windows): npm i -g @tauri-apps/cli@2 && cd windows && tauri build
# Android APK (with the Android SDK): cd android && ./gradlew :app:assembleRelease
```
