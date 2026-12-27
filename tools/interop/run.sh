#!/usr/bin/env bash
# Interop test: the Rust engine (Windows app) and the Kotlin engine (Android app)
# send real files to each other over TLS on loopback, in both directions.
#
#   tools/interop/run.sh [BIG_MB]      (default 256; use 1024 for the 1 GB test)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
BIG_MB="${1:-256}"
W="$(mktemp -d)"
trap 'kill $(jobs -p) 2>/dev/null || true; rm -rf "$W"' EXIT
PEAK="python3 -I $ROOT/tools/bench/peak_rss.py"
export LC_ALL=C.UTF-8 LANG=C.UTF-8
export JAVA_OPTS="-Dsun.jnu.encoding=UTF-8 -Dfile.encoding=UTF-8"

echo "== building"
(cd "$ROOT/windows" && cargo build --release -q -p nearbox-engine --bins)
(cd "$ROOT/android/core" && ../gradlew -q --console=plain installDist)
RUST="$ROOT/windows/target/release/nearbox-cli"
JVM="$ROOT/android/core/build/install/nearbox-jvm/bin/nearbox-jvm"

echo "== preparing files"
mkdir -p "$W/src/Trip/day 1" "$W/src/Trip/empty"
head -c 3000000 /dev/urandom > "$W/src/Trip/day 1/IMG_0001.jpg"
printf 'hello' > "$W/src/Trip/note é.txt"
: > "$W/src/Trip/zero.bin"
head -c $((BIG_MB * 1024 * 1024)) /dev/urandom > "$W/src/big.mkv"

fail() { echo "FAIL: $*"; exit 1; }
wait_listen() { for _ in $(seq 1 100); do grep -q listening "$1" 2>/dev/null && return 0; sleep 0.1; done; fail "receiver did not start ($1)"; }
same() { cmp -s "$1" "$2" || fail "$2 differs from $1"; }
field() { python3 -I -c "import json,sys
for l in open(sys.argv[1]):
    d=json.loads(l)
    if d.get('event')==sys.argv[2]: print(eval(sys.argv[3], {'d': d}))" "$@" | tail -1; }

run_pair() { # name rx_cmd tx_cmd port extra_tx_args...
  local name="$1" rx="$2" tx="$3" port="$4"; shift 4
  rm -rf "$W/in-$name"; mkdir -p "$W/in-$name"
  $PEAK timeout 300 $rx receive --dir "$W/in-$name" --port "$port" --once --identity "$W/id-rx-$name" > "$W/$name.rx" 2> "$W/$name.rx.err" &
  wait_listen "$W/$name.rx"
  local t0=$(date +%s.%N)
  $PEAK $tx send --to "127.0.0.1:$port" --identity "$W/id-tx-$name" "$@" > "$W/$name.tx" 2> "$W/$name.tx.err" || true
  wait
  local t1=$(date +%s.%N)
  echo "   $name: sender=$(field "$W/$name.tx" finished "d['report']['outcome'] if isinstance(d['report']['outcome'],str) else d['report']['outcome']['kind']") secs=$(python3 -c "print(round($t1-$t0,2))") tx[$(tail -1 "$W/$name.tx.err")] rx[$(tail -1 "$W/$name.rx.err")]"
}

for dir in rust-to-kotlin kotlin-to-rust; do
  if [ $dir = rust-to-kotlin ]; then RX=$JVM; TX=$RUST; else RX=$RUST; TX=$JVM; fi
  echo "== $dir: folder + ${BIG_MB} MB file"
  run_pair "$dir" "$RX" "$TX" 54100 "$W/src/Trip" "$W/src/big.mkv"
  same "$W/src/big.mkv" "$W/in-$dir/big.mkv"
  same "$W/src/Trip/day 1/IMG_0001.jpg" "$W/in-$dir/Trip/day 1/IMG_0001.jpg"
  same "$W/src/Trip/note é.txt" "$W/in-$dir/Trip/note é.txt"
  [ -f "$W/in-$dir/Trip/zero.bin" ] || fail "empty file missing"
  [ -d "$W/in-$dir/Trip/empty" ] || fail "empty folder missing"
  sas_tx=$(field "$W/$dir.tx" connected "d['sas']"); sas_rx=$(field "$W/$dir.rx" offer "d['sas']")
  [ "$sas_tx" = "$sas_rx" ] || fail "pairing codes differ: $sas_tx vs $sas_rx"
  echo "   ok: files identical, both sides showed pairing code $sas_tx"

  echo "== $dir: pause on the receiver, then resume"
  rm -rf "$W/in-p-$dir"; mkdir -p "$W/in-p-$dir"
  TID=$(python3 -c "import secrets;print(secrets.token_hex(16))")
  timeout 300 $RX receive --dir "$W/in-p-$dir" --port 54101 --once --pause-after $((BIG_MB * 1024 * 1024 / 3)) --identity "$W/id-prx-$dir" > "$W/p1.rx" 2>/dev/null &
  wait_listen "$W/p1.rx"
  $TX send --to 127.0.0.1:54101 --id "$TID" --identity "$W/id-ptx-$dir" "$W/src/big.mkv" > "$W/p1.tx" 2>/dev/null || true
  wait
  grep -q paused "$W/p1.tx" || fail "sender did not report paused: $(cat "$W/p1.tx")"
  timeout 300 $RX receive --dir "$W/in-p-$dir" --port 54101 --once --identity "$W/id-prx-$dir" > "$W/p2.rx" 2>/dev/null &
  wait_listen "$W/p2.rx"
  $TX send --to 127.0.0.1:54101 --id "$TID" --identity "$W/id-ptx-$dir" "$W/src/big.mkv" > "$W/p2.tx" 2>/dev/null || fail "resume failed: $(cat "$W/p2.tx")"
  wait
  same "$W/src/big.mkv" "$W/in-p-$dir/big.mkv"
  sent=$(field "$W/p2.tx" finished "d['report']['bytes_transferred']")
  have=$(field "$W/p2.rx" offer "d['have']")
  echo "   ok: resumed with $((have / 1048576)) MB already there, sent only $((sent / 1048576)) MB more; file identical"
  [ "$sent" -lt $((BIG_MB * 1024 * 1024)) ] || fail "resume re-sent everything"

  echo "== $dir: receiver declines"
  timeout 300 $RX receive --dir "$W/in-d-$dir" --port 54102 --once --decline --identity "$W/id-drx-$dir" > "$W/d.rx" 2>/dev/null &
  wait_listen "$W/d.rx"
  $TX send --to 127.0.0.1:54102 --identity "$W/id-dtx-$dir" "$W/src/Trip" > "$W/d.tx" 2>/dev/null || true
  wait
  grep -q declined "$W/d.tx" || fail "decline not reported"
  [ ! -e "$W/in-d-$dir/Trip" ] || fail "declined files were written"
  echo "   ok: declined, nothing written"

  echo "== $dir: text, then folder sync twice into one folder"
  timeout 120 $RX receive --dir "$W/in-t-$dir" --port 54103 --once --identity "$W/id-trx-$dir" > "$W/t.rx" 2>/dev/null &
  wait_listen "$W/t.rx"
  $TX send --to 127.0.0.1:54103 --identity "$W/id-ttx-$dir" --text "Link: https://example.com/é?x=1" > "$W/t.tx" 2>/dev/null || fail "text send failed: $(cat "$W/t.tx")"
  wait
  got=$(field "$W/t.rx" finished "d['report']['text']")
  [ "$got" = "Link: https://example.com/é?x=1" ] || fail "text arrived as '$got'"
  timeout 120 $RX receive --dir "$W/in-c-$dir" --port 54105 --once --identity "$W/id-crx-$dir" > "$W/c.rx" 2>/dev/null &
  wait_listen "$W/c.rx"
  $TX send --to 127.0.0.1:54105 --identity "$W/id-ctx-$dir" --text "On my way" --chat > "$W/c.tx" 2>/dev/null || fail "chat send failed: $(cat "$W/c.tx")"
  wait
  [ "$(field "$W/c.rx" offer "d['chat']")" = "True" ] || fail "chat flag lost"
  [ "$(field "$W/c.rx" finished "d['report']['text']")" = "On my way" ] || fail "chat message lost"
  for round in 1 2; do
    timeout 120 $RX receive --dir "$W/in-s-$dir" --port 54104 --once --identity "$W/id-srx-$dir" > "$W/s.rx" 2>/dev/null &
    wait_listen "$W/s.rx"
    $TX send --to 127.0.0.1:54104 --identity "$W/id-stx-$dir" --sync Trip "$W/src/Trip" > "$W/s.tx" 2>/dev/null || fail "sync send failed: $(cat "$W/s.tx")"
    wait
  done
  same "$W/src/Trip/day 1/IMG_0001.jpg" "$W/in-s-$dir/Trip/day 1/IMG_0001.jpg"
  [ ! -e "$W/in-s-$dir/Trip (1)" ] || fail "sync made a second folder"
  echo "   ok: text arrived intact; sync merged into the same folder"

  echo "== $dir: gesture sharing (held copy, claimed by the receiver, then released)"
  timeout 120 $RX receive --dir "$W/in-g-$dir" --port 54107 --once --claim-after 500 --identity "$W/id-grx-$dir" > "$W/g.rx" 2>/dev/null &
  wait_listen "$W/g.rx"
  $TX send --to 127.0.0.1:54107 --identity "$W/id-gtx-$dir" --gesture 0123456789abcdef "$W/src/Trip/day 1/IMG_0001.jpg" > "$W/g.tx" 2>/dev/null || fail "gesture send failed: $(cat "$W/g.tx")"
  wait
  grep -q claimed "$W/g.tx" || fail "the claim didn't reach the sender: $(cat "$W/g.tx")"
  [ "$(field "$W/g.rx" offer "d['gesture']")" = "0123456789abcdef" ] || fail "gesture id lost"
  same "$W/src/Trip/day 1/IMG_0001.jpg" "$W/in-g-$dir/IMG_0001.jpg"
  echo "   ok: claimed, released and saved intact"
done
echo "== screen mirroring: phone engine (Kotlin) to PC engine (Rust)"
timeout 60 $RUST receive --dir "$W/in-m" --port 54106 --once --watch --identity "$W/id-mrx" > "$W/m.rx" 2>/dev/null &
wait_listen "$W/m.rx"
$JVM mirror-send --to 127.0.0.1:54106 --secs 3 --stop --identity "$W/id-mtx" > "$W/m.tx" 2>/dev/null || fail "mirror send failed: $(cat "$W/m.tx")"
wait
sent=$(field "$W/m.tx" mirror-sent "d['sent_pictures']")
seen=$(field "$W/m.rx" mirror-view "d['video']")
[ "$(field "$W/m.rx" mirror-view "d['config']")" = "1" ] || fail "parameter sets didn't reach the viewer: $(cat "$W/m.rx")"
[ "$sent" -gt 60 ] && [ "$seen" -ge $((sent - 31)) ] || fail "viewer got $seen of $sent pictures"
[ "$(field "$W/m.rx" mirror-view "d['audio']")" -gt 60 ] || fail "sound didn't reach the viewer"
[ "$(field "$W/m.rx" mirror-ended "d['reason']")" = "finished" ] || fail "end not reported"
[ "$(field "$W/m.tx" connected "d['sas']")" = "$(field "$W/m.rx" offer "d['sas']")" ] || fail "pairing codes differ"
timeout 60 $RUST receive --dir "$W/in-m" --port 54107 --once --stop-mirror-after 1 --identity "$W/id-mrx" > "$W/m2.rx" 2>/dev/null &
wait_listen "$W/m2.rx"
$JVM mirror-send --to 127.0.0.1:54107 --secs 6 --identity "$W/id-mtx" > "$W/m2.tx" 2>/dev/null || true
wait
[ "$(field "$W/m2.tx" ended "d['reason']")" = "stopped on the PC" ] || fail "phone didn't notice the PC stopping: $(cat "$W/m2.tx")"
echo "   ok: $seen pictures, sound and the end reached the viewer; stopping on the PC stops the phone"
echo "ALL INTEROP TESTS PASSED"
