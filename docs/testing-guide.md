# Testing Nearbox on your PC and phone

About 15 minutes. You need: a Windows 10 (21H2+) or 11 PC, an Android 10+ phone, and
(for the first part) both on the same Wi-Fi.

## 1. Install

**Windows**

1. On GitHub, open the repository's **Actions** tab, click the newest green **build** run on
   `main`, and download the artifact **nearbox-windows** (a zip). Inside is
   `Nearbox_0.1.0_x64-setup.exe`. (You need to be signed in to GitHub to download artifacts.)
2. Run it. Windows SmartScreen will say it doesn't recognise the app, because the build isn't
   code-signed (a certificate costs money): click **More info → Run anyway**.
3. The installer asks for administrator permission once. It uses it to install for all users
   and to add one Windows Firewall rule so the phone can reach Nearbox.

**Android**

1. From the same run, download **nearbox-android**, unzip it and copy `Nearbox.apk` to the
   phone (or download it on the phone directly), then open it.
2. Allow "Install unknown apps" for your browser or Files app when Android asks.
3. Open Nearbox and allow notifications (used for incoming files and progress).

> Until a signing key is added (see `android-signing.md`), each build has its own key: to
> install a newer build, uninstall the old one first.

## 2. First tests (same Wi-Fi) — try these first

| # | Do this | Expect |
|---|---|---|
| 1 | Open Nearbox on both. | Within ~3 seconds the phone appears under **Nearby devices** on the PC and the PC appears on the phone. |
| 2 | On the PC, click the phone, then drag a photo onto the window. | The phone shows "*PC* wants to send you 1 file" with a 6-digit code. The PC shows the same code. Tap **Accept**. |
| 3 | Check the phone's **Downloads/Nearbox** folder. | The photo is there. Sending it again creates `photo (1).jpg` (no overwrite). |
| 4 | On the phone, tap **Files** (or **Photos**, or **Folder**), pick something. | The PC shows the offer (window pops up). Accept. Files land in `Downloads\Nearbox` on the PC; **Open folder** in the list shows them. |
| 5 | Send a big video (1 GB+) PC → phone. Watch speed and time left. | Speed in MB/s and an estimate. Note the speed for me (see section 5). |
| 6 | During a big transfer press **Pause**, then **Resume** in the list. | It continues from where it stopped instead of starting over. |
| 7 | During a big transfer turn the phone's Wi-Fi off for 10 s, then on. Press **Retry**. | The transfer resumes; the file is complete and opens fine. |
| 8 | Tick **Remember this device** when accepting, then send again. | No code the second time; the device shows **TRUSTED**. |
| 9 | Share a photo from the Gallery app → **Nearbox**. | It sends straight to the PC (or asks which device if several). |
| 10 | Put the phone in airplane mode, turn only Wi-Fi back on, repeat test 2. | Works exactly the same: no internet is used. |

## 3. Connect directly (no shared Wi-Fi)

These depend on your hardware, so they are the least tested parts.

- **PC makes a network**: on the PC, **Receive → No shared Wi-Fi? Connect directly → Start PC
  network**. On the phone: **Nearby → Connect directly → Scan** and scan the code. Android asks
  once to allow joining. Then both should see each other.
  If the PC says its Wi-Fi couldn't start a network, your Wi-Fi adapter or driver doesn't
  support it; use the next option. Please tell me which it was.
- **Phone hotspot**: on the phone, **Connect directly → Phone hotspot → Start**. On the PC,
  join the network it shows (Wi-Fi menu, or scan the code with the Windows Camera app). The
  PC appears on the phone within a few seconds.
- **Typed address**: if devices don't appear on a network (some routers block devices from
  seeing each other), type the address from the other device's settings into
  **Add by address** (PC) or **Connect directly → Or type the PC's address** (phone).

## 4. Things that are expected

- The phone receives only while Nearbox is open, or for 10 minutes after you switch on
  **Keep receiving in the background** (Android doesn't allow apps to listen all day).
- Closing the PC window keeps Nearbox in the system tray so it can still receive; quit from
  the tray icon.
- Empty folders inside a folder sent *to the phone* are skipped (Android's Downloads
  storage has no empty folders). Everything else keeps its structure.

## 5. What to send me

For each test: worked / didn't work, and what you saw. For speed: file size, time, the
speed shown, whether the PC was on Wi-Fi or Ethernet, and your phone model. If something
fails, a screenshot of both screens helps most.
