# Nearbox

Send files between your Windows PC and your Android phone over Wi-Fi. They go straight from one
device to the other, encrypted. No internet, no cloud and no account needed.

## Download

- **Windows 10 and 11:** [Nearbox-Setup.exe](downloads/Nearbox-Setup.exe)
- **Android 10 and newer:** [Nearbox.apk](downloads/Nearbox.apk)

Open a file and press the download button. On a phone, download the APK in the phone's browser.

## Install

**Windows:** run `Nearbox-Setup.exe`. If Windows says it protected your PC, click **More info**,
then **Run anyway** (the installer isn't code-signed yet). Allow administrator access once, so
the installer can let your phone reach the PC through Windows Firewall.

**Android:** open `Nearbox.apk` and allow **Install unknown apps** for your browser or Files app
when Android asks. To update from an older test build, uninstall the old one first.

## Use it

1. Open Nearbox on both devices, on the same Wi-Fi. They find each other in a few seconds.
2. Pick the device, then drop files or folders on the window (PC), or tap **Files**, **Photos**
   or **Folder** (phone). You can also share to Nearbox from any Android app.
3. The first time, both screens show the same 6-digit code. Check it matches, then tap
   **Accept** on the receiving side. Tick **Remember this device** to skip the code next time.
4. Received files go to **Downloads/Nearbox**. Sending the same file again never overwrites:
   you get `photo (1).jpg` next to the original.

**Share from anywhere.** On Android, use **Share** in any app and pick Nearbox; trusted devices
show up right in the share menu. On Windows, right-click files or folders in Explorer and choose
**Send with Nearbox** (on Windows 11 it's under **Show more options**).

**Send text.** Tap **Text** (phone) or **Send text** (PC) to send a link, a note or whatever
you copied. It arrives on the other device's clipboard.

**Trusted devices.** When accepting, tick **Remember this device** and **Accept without asking**,
and your own devices no longer need a tap. Switch it off or forget a device in **Settings**.

**Folder sync.** Under **Folder sync**, choose a folder (for example your camera photos) and the
device to copy it to. New files go across whenever both are nearby and Nearbox is open. Use
**Pause** and **Resume** to stop and start it. Nothing is deleted on either side.

**Send to several devices at once.** Pick more than one device (Ctrl+click on the PC, or tap the
circle on each device card on the phone), then send. Each device gets its own copy, its own
progress bar and its own Accept, and if one says no or goes away the others carry on.

**Transfers pick up where they stopped.** If the Wi-Fi drops in the middle of a big file, the
transfer shows **Reconnecting** and carries on by itself when the other device is back, from where
it stopped, with no new Accept needed. Every file is checked when it arrives, so a resumed file is
exactly the same as the original. You can also **Pause** and **Resume** from the transfer list.

**Gesture sharing (test build).** Tap **Gesture** on the phone, pick a photo or file, show your open
hand to the front camera and close it into a fist to grab the file. Toss your fist sideways towards
the other device and open your hand, or drag the file card to that edge of the screen. The other
device can also catch it: an open hand to its camera (phone, or a PC with a webcam) or **Catch**.
Only trusted devices can catch, and nothing is saved there unless the file is sent to them.

**Phone to phone:** two Android phones with Nearbox on the same Wi-Fi can send to each other the
same way. With no Wi-Fi around, one phone taps **Connect directly → Start a hotspot here** and
the other scans its code from **Connect directly → Scan a code**. This is the newest part and has
had the least real-world testing.

**Share with a room.** Under **Share with a room** (PC) or **Room** (phone), pick files or a
folder and give the room a name. Everyone nearby scans the code with their phone camera and picks
what they want in the browser, with no app or account. Nearbox users also see the room on your
device card. Press **Stop sharing** when you're done.

**Offline chat.** Tap **Chat** (phone) or the message button (PC) to send quick messages to
nearby devices. The first message from a new device asks once; after that, messages just arrive.

**Show your phone's screen on the PC.** On the phone, tap **Screen** and pick the PC. Android
asks to allow screen sharing, and the PC asks once whether to show it (with the usual code). The
screen opens in its own window on the PC, with the phone's sound, smooth enough for videos and
games on good Wi-Fi. The PC can only watch, not control the phone. Press **Stop** on either side,
or close the window. It stays on your own Wi-Fi or direct link, never the internet.

**No shared Wi-Fi?** Use **Connect directly**: the PC can start its own small Wi-Fi network
and show a QR code for the phone to scan, or the phone can start a hotspot for the PC (or another
phone) to join. Nearbox doesn't turn a hotspot on by itself; it's one tap when you need it.

More tips and what to try first: [testing guide](docs/testing-guide.md).
