#!/usr/bin/env bash
set -euo pipefail
adb_bin="${ADB_BIN:-$HOME/Library/Android/sdk/platform-tools/adb}"
serial="${ANDROID_SERIAL:-emulator-5566}"
out="integrations/jev_android/qa/evidence/20261205-regression/$(date +%Y%m%dT%H%M%SZ)-$$-titlecrypto"
mkdir -p "$out"
qa="$out/title-picker"
"$adb_bin" -s "$serial" exec-out screencap -p >"$qa.png"
swift integrations/jev_android/qa/regression/ocr_text.swift "$qa.png" --boxes >"$qa.tsv"

save_point=$(python3 integrations/jev_android/qa/regression/window_point.py ocr "$qa.tsv" 保存 1)
echo "save_point=$save_point"
"$adb_bin" -s "$serial" shell input tap $save_point
sleep 1
capture="$out/saved"
"$adb_bin" -s "$serial" exec-out screencap -p >"$capture.png"
swift integrations/jev_android/qa/regression/ocr_text.swift "$capture.png" >"$capture.txt"
cat "$capture.txt" | tail -n 20

back_point=$(python3 integrations/jev_android/qa/regression/window_point.py ocr "$qa.tsv" 取消 1)
echo "user_back_point=$back_point"
