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

log "PC -> phone: text lands on the phone"
"$CLI" send --to 127.0.0.1:54000 --identity "$W/pc-id" --name "CI-PC" --text "hello from CI https://example.com/x" > "$W/text.log" 2>&1 &
SENDER=$!
sleep 3
shot "offer-text"
tap_text "Accept" || fail "no Accept button for the text"
wait $SENDER || fail "text send failed: $(cat "$W/text.log")"
grep -q '"completed"' "$W/text.log" || fail "text not completed: $(cat "$W/text.log")"
sleep 1
shot "text-received"
tap_text "Copy" || fail "the received text was not shown on the phone"
echo "   ok: phone accepted and showed the text"

log "trusted device with auto-accept: the second send needs no tap"
"$CLI" send --to 127.0.0.1:54000 --identity "$W/pc-id" --name "CI-PC" "$W/beach.jpg" > "$W/send4.log" 2>&1 &
SENDER=$!
sleep 3
tap_text "Remember this device" || fail "no Remember checkbox"
sleep 1
shot "offer-remember"
tap_text "Accept" || fail "no Accept button when trusting"
wait $SENDER || fail "trusted send failed: $(cat "$W/send4.log")"
"$CLI" send --to 127.0.0.1:54000 --identity "$W/pc-id" --name "CI-PC" "$W/beach.jpg" > "$W/send5.log" 2>&1 &
SENDER=$!
for _ in $(seq 1 40); do kill -0 $SENDER 2>/dev/null || break; sleep 1; done
kill -0 $SENDER 2>/dev/null && { kill $SENDER; fail "auto-accept didn't happen (still waiting for a tap)"; }
grep -q '"completed"' "$W/send5.log" || fail "auto-accepted send not completed: $(cat "$W/send5.log")"
echo "   ok: the trusted PC's send was accepted without a tap"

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

log "phone -> PC: share text from another app"
"$CLI" receive --dir "$W/pc-inbox" --port 54001 --once --identity "$W/pc-id" --name "CI-PC" > "$W/recv2.log" 2>&1 &
RECEIVER=$!
sleep 1
adb shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "'note from the phone'" -n $PKG/.MainActivity > /dev/null
sleep 2
shot "share-text"
tap_text "Send to CI-PC" || fail "the text sheet didn't offer the PC"
for _ in $(seq 1 30); do kill -0 $RECEIVER 2>/dev/null || break; sleep 1; done
kill -0 $RECEIVER 2>/dev/null && fail "PC never received the text: $(cat "$W/recv2.log")"
grep -q 'note from the phone' "$W/recv2.log" || fail "text didn't arrive: $(cat "$W/recv2.log")"
echo "   ok: text shared from another app reached the PC"
log "browser link: a computer with no app sends a file through its browser"
tap_text "Link" || fail "no Link button"
sleep 3
shot "link-sheet"
adb forward tcp:54010 tcp:53874
L="http://127.0.0.1:54010"
ok=0
for _ in $(seq 1 15); do curl -sf --noproxy 127.0.0.1 "$L/" | grep -q "Allow this computer" && { ok=1; break; }; sleep 1; done
if [ $ok = 0 ]; then
  curl -sv --noproxy 127.0.0.1 "$L/" 2>&1 | head -20 || true
  adb shell "netstat -ltn 2>/dev/null || ss -ltn" | head -30 || true
  adb logcat -d -t 400 | tail -60 || true
  fail "the link page didn't load from the phone"
fi
curl -sf --noproxy 127.0.0.1 -c "$W/jar" -X POST -H "content-type: application/json" -d '{}' "$L/api/hello" > "$W/hello.json" || fail "hello failed"
grep -q '"waiting"' "$W/hello.json" || fail "the browser wasn't asked to wait: $(cat "$W/hello.json")"
sleep 2
shot "link-ask"
tap_text "Allow" || fail "the phone didn't ask whether to allow the computer"
sleep 1
curl -sf --noproxy 127.0.0.1 -b "$W/jar" "$L/api/state" | grep -q '"allowed"' || fail "the computer wasn't allowed"
head -c 12000000 /dev/urandom > "$W/from-pc.bin"
SIZE=$(stat -c %s "$W/from-pc.bin")
curl -sf --noproxy 127.0.0.1 -b "$W/jar" -X POST -H "content-type: application/json" -d "{\"p\":\"from-pc.bin\",\"s\":$SIZE,\"m\":0}" "$L/api/up" > "$W/up.json" || fail "upload start failed"
U=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["u"])' "$W/up.json")
head -c 5000000 "$W/from-pc.bin" > "$W/part1"; tail -c +5000001 "$W/from-pc.bin" > "$W/part2"
curl -sf --noproxy 127.0.0.1 -b "$W/jar" -X PUT --data-binary @"$W/part1" "$L/api/up/$U?o=0" > /dev/null || fail "first piece failed"
curl -sf --noproxy 127.0.0.1 -b "$W/jar" -X PUT --data-binary @"$W/part2" "$L/api/up/$U?o=5000000" > "$W/up2.json" || fail "second piece failed"
grep -q '"done":true' "$W/up2.json" || fail "upload not finished: $(cat "$W/up2.json")"
want=$(sha256sum "$W/from-pc.bin" | cut -d' ' -f1)
got=$(adb shell sha256sum /sdcard/Download/Nearbox/from-pc.bin | cut -d' ' -f1)
[ "$want" = "$got" ] || fail "the browser's file differs on the phone ($got vs $want)"
sleep 1
shot "link-received"
echo "   ok: the phone asked, the browser was allowed, and its 12 MB file is in Download/Nearbox, byte-identical"
adb shell input keyevent KEYCODE_BACK; sleep 1

log "phone -> PC: show the phone's screen on the PC"
"$CLI" receive --dir "$W/pc-inbox" --port 54001 --once --watch --stop-mirror-after 10 --identity "$W/pc-id" --name "CI-PC" > "$W/mirror.log" 2>&1 &
RECEIVER=$!
adb shell pm grant $PKG android.permission.RECORD_AUDIO 2>/dev/null || true
# Lets the test skip Android's "start sharing your screen?" question where the system allows that.
adb shell appops set $PKG PROJECT_MEDIA allow 2>/dev/null || true
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell am start -W -n $PKG/.MainActivity > /dev/null
sleep 2
tap_text "Screen" || fail "no Screen button"
for _ in $(seq 1 25); do
  grep -q mirror-started "$W/mirror.log" && break
  # Android's own question, when it still asks: pick the whole screen and start.
  adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 || true
  adb pull /sdcard/ui.xml "$W/ui.xml" > /dev/null 2>&1 || true
  if grep -q 'text="A single app"' "$W/ui.xml" 2>/dev/null; then tap_text "A single app" || true; sleep 1; tap_text "Entire screen" || true; sleep 1; continue; fi
  for b in "Start now" "Start" "Share screen"; do grep -q "text=\"$b\"" "$W/ui.xml" 2>/dev/null && { tap_text "$b" || true; break; }; done
  sleep 1
done
shot "mirror-asked"
grep -q mirror-started "$W/mirror.log" || fail "the PC never got the screen: $(cat "$W/mirror.log")"
sleep 4
shot "mirror-live"
for _ in $(seq 1 30); do kill -0 $RECEIVER 2>/dev/null || break; sleep 1; done
kill -0 $RECEIVER 2>/dev/null && { kill $RECEIVER; fail "mirroring didn't end: $(cat "$W/mirror.log")"; }
python3 -I - "$W/mirror.log" <<'PY' || fail "the PC didn't get a picture stream: $(cat "$W/mirror.log")"
import json, sys
v = [json.loads(l) for l in open(sys.argv[1]) if l.startswith("{")]
view = [e for e in v if e.get("event") == "mirror-view"][-1]
start = [e for e in v if e.get("event") == "mirror-started"][-1]
print("   PC got:", start["info"], "pictures", view["video"], "key frames", view["keys"], "sound packets", view["audio"], "end", view["end"])
assert view["config"] >= 1 and view["keys"] >= 1 and view["video"] >= 20, view
PY
sleep 2
adb shell pidof $PKG > /dev/null || fail "the app stopped after mirroring"
shot "mirror-ended"
echo "   ok: the phone's screen streamed to the PC engine and stopped when the PC stopped it"
echo "ANDROID E2E PASSED"
