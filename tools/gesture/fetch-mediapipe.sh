#!/usr/bin/env bash
# Puts MediaPipe's web hand tracker and hand model into windows/ui/vendor/mediapipe, checked against
# the same checksums as windows/src-tauri/build.rs (which does this by itself for app builds).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$ROOT/windows/ui/vendor/mediapipe"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
mkdir -p "$OUT"
curl -sSfL --retry 3 -o "$T/tv.tgz" https://registry.npmjs.org/@mediapipe/tasks-vision/-/tasks-vision-1.5.0.tgz
tar -xzf "$T/tv.tgz" -C "$T"
cp "$T/package/vision_bundle.mjs" "$OUT/vision_bundle.js"
cp "$T/package/wasm/vision_wasm_internal.js" "$T/package/wasm/vision_wasm_internal.wasm" "$OUT/"
curl -sSfL --retry 3 -o "$OUT/hand_landmarker.task" https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task
cd "$OUT"
sha256sum -c - <<SUM
841243fae6e875aabc14ee1578edb8ca3eb718aaa2914685dedb9ad198a5e43e  vision_bundle.js
67b4ad679449712b3711f2979a580f893980e05e6ccec74c89149094387ed8b4  vision_wasm_internal.js
19a52123f13011bc106556d5c40f5deda922e01220ebb9acca9b2c7292bd0122  vision_wasm_internal.wasm
fbc2a30080c3c557093b5ddfc334698132eb341044ccee322ccf8bcf3607cde1  hand_landmarker.task
SUM
