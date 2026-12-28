# Testing Nearbox on your PC and phone

About 15 minutes. You need: a Windows 10 (21H2+) or 11 PC, an Android 10+ phone, and
(for the first part) both on the same Wi-Fi.

## 1. Install

**Windows**

1. In the repository, open the **downloads** folder and download the `Nearbox-Setup-<version>.exe` file
   (open it, then press the download button). The folder always holds the newest build.
2. Run it. Windows SmartScreen will say it doesn't recognise the app, because the installer isn't
   code-signed yet: click **More info → Run anyway**.
3. The installer asks for administrator permission once. It uses it to install for all users
   and to add one Windows Firewall rule so the phone can reach Nearbox.

**Android**

1. From the same **downloads** folder, download the `Nearbox-<version>.apk` file (easiest on the phone itself, in
   its browser), then open it.
2. Allow "Install unknown apps" for your browser or Files app when Android asks.
3. Open Nearbox and allow notifications (used for incoming files and progress).

> To install a newer test build over an older one, uninstall the old one first.

## 2. First tests (same Wi-Fi) — try these first

| # | Do this | Expect |
|---|---|---|
| 1 | Open Nearbox on both. | Within ~3 seconds the phone appears under **Nearby devices** on the PC and the PC appears on the phone. |
| 2 | On the PC, click the phone, then drag a photo onto the window. | The phone shows "*PC* wants to send you 1 file" with a 6-digit code. The PC shows the same code. Tap **Accept**. |
| 3 | Check the phone's **Downloads/Nearbox** folder. | The photo is there. Sending it again creates `photo (1).jpg` (no overwrite). |
| 4 | On the phone, tap **Files** (or **Photos**, or **Folder**), pick something. | The PC shows the offer (window pops up). Accept. Files land in `Downloads\Nearbox` on the PC; **Open folder** in the list shows them. |
| 5 | Send a big video (1 GB+) PC → phone. Watch speed and time left. | Speed in MB/s and an estimate. Note the speed for me (see section 7). |
| 6 | During a big transfer press **Pause**, then **Resume** in the list. | It continues from where it stopped instead of starting over. |
| 7 | During a big transfer turn the phone's Wi-Fi off for 10 s, then on. | The transfer continues by itself (or press **Retry** if it shows Interrupted); the file is complete and opens fine. |
| 8 | Tick **Remember this device** when accepting, then send again. | No code the second time; the device shows **TRUSTED**. |
| 9 | Share a photo from the Gallery app → **Nearbox**. | It sends straight to the PC (or asks which device if several). |
| 10 | Put the phone in airplane mode, turn only Wi-Fi back on, repeat test 2. | Works exactly the same: no internet is used. |

## 3. New in 0.2.0

| # | Do this | Expect |
|---|---|---|
| 11 | In Explorer, right-click one or more files → **Send with Nearbox** (Windows 11: **Show more options** first). | Nearbox opens and asks which device. Pick the phone; it sends. |
| 12 | After test 8, share a photo from Gallery and look at the top row of the share menu. | Your PC is listed there. Tapping it sends straight to the PC. |
| 13 | Copy a link on the PC, click **Send text**, then send. | The phone shows the text with **Copy** and **Open link**; it's already on the phone's clipboard. |
| 14 | On the phone, copy something, tap **Text**, send to the PC. Also share a link from Chrome → Nearbox. | The PC shows a toast and the text is on its clipboard. |
| 15 | Accept once with **Remember this device** and **Accept without asking** ticked, then send again. | The second transfer starts with no prompt. In **Settings → Trusted devices** the switch turns it off again. |
| 16 | On the phone, **Folder sync → Choose a folder**, pick your camera folder and the PC. On the PC, allow the phone to send without asking (test 15). | Photos appear in `Downloads\Nearbox\<folder name>` on the PC. Take a new photo: it follows within about 20 seconds while Nearbox is open. |
| 17 | Press **Pause** in Folder sync, take a photo, wait, then **Resume**. | Nothing is copied while paused; after Resume only the new photo goes across. |
| 18 | Two phones, Wi-Fi off on both: phone A **Connect directly → Start a hotspot here**; phone B **Connect directly → Scan a code**, scan A's code. | B joins A's hotspot (Android asks once), A appears on B, and files and text go both ways. |

## 4. New in 0.3.0

| # | Do this | Expect |
|---|---|---|
| 19 | Send a big video (1 GB+) PC → phone. Halfway, turn the phone's Wi-Fi off for about 20 seconds, then on again. Don't touch anything else. | The PC shows **Reconnecting to *phone*…**, then carries on by itself from where it stopped (the bar doesn't go back to zero) and no new Accept appears. The video plays fine. Then try it the other way, phone → PC, turning the PC's Wi-Fi off. |
| 20 | During a transfer, turn the receiving device's Wi-Fi off and leave it off. Press **Stop trying** on the sender. | The transfer moves to the list as **Paused** with **Resume**. Turn Wi-Fi back on, press **Resume**: it continues from where it stopped. |
| 21 | With two other devices nearby, Ctrl+click both on the PC (or tap the circle on both cards on the phone), then send a few photos. | The title says **Send to *A* and *B***. Each device asks on its own; both get the photos. |
| 22 | Repeat test 21, but decline on one device. | The other device still gets everything; the declined one shows **Declined** in the list. |
| 23 | No shared Wi-Fi: start the PC network (or a phone hotspot) and have two devices join it, then send to both at once as in test 21. | Both joined devices appear and both get the files. |
| 24 | Phone in dark mode: look at **Recent**, the device names and the Nearbox title. | All text is readable. |

## 5. New in 0.4 (room and chat)

| # | Do this | Expect |
|---|---|---|
| 25 | PC: **Share with a room → Share a folder**, name it. On a phone *without* Nearbox (same Wi-Fi), scan the code with the Camera app. | The browser opens the room with the folder's files. Tick a few and press **Download**: they arrive in the phone's Downloads. The PC's counters go up. |
| 26 | Same room, on a phone *with* Nearbox. | The PC's card shows **Room: *name***. Tapping it opens the same page. |
| 27 | Phone: **Room → Share files**, then open it from the PC's device card or another phone. | Same as 25, the other way round. Lock the phone for a minute: the room stays open. |
| 28 | PC: **Connect directly → Start PC network**, then open a room. | The room shows two codes: join the Wi-Fi first, then open the room. A phone with no other Wi-Fi can download. |
| 29 | Phone: **Chat**, pick the PC, send "hi". | The PC asks once (with a code), then shows the conversation. Reply from the PC: it appears on the phone with no question. Later messages need no Accept either way. |
| 30 | Turn the other device's Wi-Fi off and send a message. | It shows **Not delivered · tap to try again**. Turn Wi-Fi on and tap it: it arrives. |

## 6. New in 0.5 (phone screen on the PC)

| # | Do this | Expect |
|---|---|---|
| 31 | Phone: tap **Screen**, pick the PC. Allow sound recording (first time only) and screen sharing. | The PC asks whether to show the phone's screen, with a code. Accept: a window opens with the phone's screen, moving live. |
| 32 | Play a video or a game on the phone. Click the window once if it shows **Click to turn on sound**. | The picture is smooth and the sound plays on the PC. The top bar shows about 60 fps. Note how far the PC lags behind the phone (tap something and watch). |
| 33 | Turn the phone sideways while mirroring, then back upright, a few times. | The window's picture turns too (it may black out for a moment) and fills the window each time, upright as well as sideways. |
| 34 | Press **Stop** on the PC window, then start again and stop from the phone's notification instead. Then start once more and close the PC window. | Each time both sides stop. Started again, a remembered phone opens straight away without asking. |
| 35 | Double-click the picture (or press F11), then use the full screen button and **Stop** while a video plays. | Full screen. Esc goes back. The buttons keep working, and the picture keeps moving. After Stop the window closes by itself. |
| 36 | Mirror over **Connect directly** (PC network or phone hotspot). | Same as 31 and 32. |

## 6b. Link a computer without Nearbox (test build)

| # | Do this | You should see |
|---|---|---|
| 37 | Phone: tap **Link**. On a computer on the same Wi-Fi, type the address the phone shows into Chrome, Edge or Firefox. | The page says **Allow this computer on your phone** with a 4-digit code. The phone asks **Let this computer connect?** with the same code. |
| 38 | Tap **Allow**. | The page opens by itself: **Connected to *your phone***. |
| 39 | On the phone tap **Add files** and pick a photo and a video. | Both show up on the computer's page under **From the phone** within a second or two. **Download** saves them; check they open. |
| 40 | On the computer, drag a folder and a 1 GB+ file onto the page. | Progress and speed on the page and on the phone. Everything lands in Download/Nearbox on the phone, the folder kept as a folder. |
| 41 | During the big upload, turn the phone's Wi-Fi off for 10 seconds, then on. | The page shows **Reconnecting…** and carries on from where it stopped. |
| 42 | Open the address in a second browser, and tap **Turn away** on the phone. | That browser shows **This browser was turned away**. The first one keeps working. |
| 43 | Turn off the phone's Wi-Fi. In **Link**, tap **No shared Wi-Fi? Use this phone's hotspot**. Join that Wi-Fi on the computer with the password shown, then open the address. | Same as 37 to 40, with no router. |
| 44 | Tap **Close the link** (or close Nearbox). | The page says the phone can't be reached. |
| 45 | Phone A on one Wi-Fi, phone B on another (or on mobile data). On A: **Connect directly → Show this phone's code**; on B: **Scan a code**. | B says it can't reach A and suggests **Start a hotspot here**. Doing that on A and scanning the hotspot code on B works. |

## 7. Connect directly (no shared Wi-Fi)

These depend on your hardware, so they are the least tested parts.

- **PC makes a network**: on the PC, **Receive → No shared Wi-Fi? Connect directly → Start PC
  network**. On the phone: **Nearby → Connect directly → Scan** and scan the code. Android asks
  once to allow joining. Then both should see each other.
  If the PC says its Wi-Fi couldn't start a network, your Wi-Fi adapter or driver doesn't
  support it; use the next option. Please tell me which it was.
- **Phone hotspot**: on the phone, **Connect directly → Start a hotspot here → Start**. Another
  phone scans the code shown. For a PC, tap **Code for a PC** and join the network it shows (Wi-Fi
  menu, or scan the code with the Windows Camera app). The
  PC appears on the phone within a few seconds.
- **Typed address**: if devices don't appear on a network (some routers block devices from
  seeing each other), type the address from the other device's settings into
  **Add by address** (PC) or **Connect directly → Or type the other device's address** (phone).

## 8. Things that are expected

- The phone stays visible to the PC and keeps receiving from when you open Nearbox until you close
  it (back button, swipe it away from recent apps, or **Close Nearbox** in its notification), also
  with the screen off.
- Closing the PC window keeps Nearbox in the system tray so it can still receive; quit from
  the tray icon.
- Empty folders inside a folder sent *to the phone* are skipped (Android's Downloads
  storage has no empty folders). Everything else keeps its structure.
- An interrupted transfer keeps trying to reconnect for 10 minutes after it last moved data. After
  that it shows **Interrupted** with **Retry**, which still continues from where it stopped.
- Sending to several devices at once shares your Wi-Fi between them, so each one is slower than a
  single send.
- Folder sync copies new and changed files only; deleting a photo on the phone doesn't delete
  the copy on the PC. It runs while Nearbox is open (or receiving in the background) on both.
- Nearbox never starts a hotspot by itself. Starting one is a tap under **Connect directly**.
- Some apps (banking, some video apps) block screen capture or their sound; they show black or
  silent on the PC. The phone also keeps playing its own sound while it's mirrored.
- Android asks to allow screen sharing every time mirroring starts. That's Android's rule.
- A busy 2.4 GHz Wi-Fi can make mirroring stutter; 5 GHz works best.
- A room is for people on the same network. If a phone's browser can't open the room page, turning
  off that phone's mobile data for a moment usually helps (some phones send pages over mobile data
  when the Wi-Fi has no internet).

## 9. What to send me

For each test: worked / didn't work, and what you saw. For speed: file size, time, the
speed shown, whether the PC was on Wi-Fi or Ethernet, and your phone model. If something
fails, a screenshot of both screens helps most.
