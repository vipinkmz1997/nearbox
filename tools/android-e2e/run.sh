#!/usr/bin/env bash
# End-to-end test on a real Android system (emulator) against the Windows app's engine
# (the Rust nearbox-cli playing the PC). Run inside an emulator session:
#   tools/android-e2e/run.sh <Nearbox.apk> <nearbox-cli> <screens-dir>
set -euo pipefail
APK="$1"; CLI="$2"; SHOTS="$3"
mkdir -p "$SHOTS"
W="$(mktemp -d)"
PKG=app.nearbox
log() { echo "== $*"; }
shot() { adb exec-out screencap -p > "$SHOTS/android-$1.png" || true; }
fail() { echo "FAIL: $*"; shot "failure"; adb logcat -d -t 300 | grep -iE "nearbox|AndroidRuntime" | tail -60 || true; exit 1; }

tap_text() { # tap the first UI element whose text matches $1
  for _ in $(seq 1 30); do
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 || true
    adb pull /sdcard/ui.xml "$W/ui.xml" > /dev/null 2>&1 || true
    local b
    b=$(python3 - "$W/ui.xml" "$1" <<'PY'
import re, sys
xml = open(sys.argv[1], encoding="utf-8", errors="replace").read()
for m in re.finditer(r'<node [^>]*?text="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
    if m.group(1) == sys.argv[2]:
        x1, y1, x2, y2 = map(int, m.groups()[1:])
        print((x1 + x2) // 2, (y1 + y2) // 2); break
PY
)
    if [ -n "$b" ]; then adb shell input tap $b; return 0; fi
    sleep 1
  done
  return 1
}

log "install and start"
adb install -r "$APK" > /dev/null
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb shell am start -W -n $PKG/.MainActivity > /dev/null
sleep 6
shot "home"
adb shell pidof $PKG > /dev/null || fail "app is not running"

log "PC -> phone: 3 MB photo + 40 MB video, with approval on the phone"
head -c 3000000 /dev/urandom > "$W/beach.jpg"
head -c 40000000 /dev/urandom > "$W/trip.mp4"
adb forward tcp:54000 tcp:53870
"$CLI" send --to 127.0.0.1:54000 --identity "$W/pc-id" --name "CI-PC" "$W/beach.jpg" "$W/trip.mp4" > "$W/send.log" 2>"$W/send.err" &
SENDER=$!
sleep 4
shot "offer"
tap_text "Accept" || fail "no Accept button appeared on the phone"
wait $SENDER || fail "sender failed: $(cat "$W/send.log" "$W/send.err")"
grep -q '"completed"' "$W/send.log" || fail "transfer not completed: $(cat "$W/send.log")"
sleep 2
shot "after-receive"
for f in beach.jpg trip.mp4; do
  want=$(sha256sum "$W/$f" | cut -d' ' -f1)
  got=$(adb shell sha256sum "/sdcard/Download/Nearbox/$f" | cut -d' ' -f1)
  [ "$want" = "$got" ] || fail "$f differs on the phone ($got vs $want)"
done
echo "   ok: both files are in Download/Nearbox and byte-identical"
echo "   sender says: $(grep -o '"bytes_transferred":[0-9]*' "$W/send.log"), $(grep -o '"elapsed_ms":[0-9]*' "$W/send.log")"

log "PC -> phone again: no overwrite"
"$CLI" send --to 127.0.0.1:54000 --identity "$W/pc-id" --name "CI-PC" "$W/beach.jpg" > "$W/send2.log" 2>&1 &
SENDER=$!
sleep 3
tap_text "Accept" || fail "no Accept button for the second transfer"
wait $SENDER || fail "second send failed: $(cat "$W/send2.log")"
adb shell ls /sdcard/Download/Nearbox/ | tee "$W/ls.txt"
grep -q "beach (1).jpg" "$W/ls.txt" || fail "second copy was not renamed"
echo "   ok: second copy saved as 'beach (1).jpg'"

log "PC -> phone: phone declines"
"$CLI" send --to 127.0.0.1:54000 --identity "$W/pc-id" --name "CI-PC" "$W/beach.jpg" > "$W/send3.log" 2>&1 &
SENDER=$!
sleep 3
tap_text "Decline" || fail "no Decline button"
wait $SENDER || true
grep -q declined "$W/send3.log" || fail "decline not reported: $(cat "$W/send3.log")"
echo "   ok: PC was told the phone declined"

log "phone -> PC: share a file into Nearbox, PC receives"
mkdir -p "$W/pc-inbox"
"$CLI" receive --dir "$W/pc-inbox" --port 54001 --once --identity "$W/pc-id" --name "CI-PC" > "$W/recv.log" 2>&1 &
RECEIVER=$!
sleep 1
# Add the PC by address (as a QR code would), then share the received video to Nearbox.
adb shell am start -a android.intent.action.VIEW -d "'nearbox://pair?v=1&h=10.0.2.2&p=54001&n=CI-PC'" > /dev/null
sleep 3
ID=$(adb shell content query --uri content://media/external/downloads --projection _id:_display_name | grep "_display_name=trip.mp4" | head -1 | sed -E 's/.*_id=([0-9]+).*/\1/')
[ -n "$ID" ] || fail "could not find trip.mp4 in MediaStore"
adb shell am start -a android.intent.action.SEND -t video/mp4 --eu android.intent.extra.STREAM "content://media/external/downloads/$ID" -n $PKG/.MainActivity > /dev/null
for _ in $(seq 1 60); do kill -0 $RECEIVER 2>/dev/null || break; sleep 1; done
shot "after-send"
kill -0 $RECEIVER 2>/dev/null && fail "PC never received the file: $(cat "$W/recv.log")"
grep -q '"completed"' "$W/recv.log" || fail "receive not completed: $(cat "$W/recv.log")"
cmp "$W/trip.mp4" "$W/pc-inbox/trip.mp4" || fail "file differs on the PC side"
echo "   ok: phone sent trip.mp4 to the PC, byte-identical; pairing code on PC: $(grep -o '"sas":"[0-9]*"' "$W/recv.log")"
echo "ANDROID E2E PASSED"
