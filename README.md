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

Pause and resume from the transfer list. If the Wi-Fi drops, press **Retry** and it carries on
from where it stopped.

**Phone to phone:** two Android phones with Nearbox on the same Wi-Fi can send to each other the
same way. This is the newest part and has had the least real-world testing.

**No shared Wi-Fi?** Use **Connect directly**: the PC can start its own small Wi-Fi network
and show a QR code for the phone to scan, or the phone can start a hotspot for the PC to join.

More tips and what to try first: [testing guide](docs/testing-guide.md).
