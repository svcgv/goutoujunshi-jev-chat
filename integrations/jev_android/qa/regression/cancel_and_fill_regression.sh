#!/usr/bin/env bash
set -euo pipefail

qa_root="$(cd "$(dirname "$0")/.." && pwd)"
adb_bin="${ADB_BIN:-$HOME/Library/Android/sdk/platform-tools/adb}"
serial="${ANDROID_SERIAL:-emulator-5566}"
out="$qa_root/evidence/20261205-regression/$(date +%Y%m%dT%H%M%SZ)-$$-cancel-fill"
mkdir -p "$out"
failures=0
last_ocr=""

capture() {
  "$adb_bin" -s "$serial" exec-out screencap -p >"$out/$1.png"
  last_ocr="$out/$1.txt"
  swift "$qa_root/regression/ocr_text.swift" "$out/$1.png" >"$last_ocr"
}

assert_contains() {
  if grep -Fq "$2" "$last_ocr"; then
    printf 'PASS %s: contains %s\n' "$1" "$2"
  else
    printf 'FAIL %s: missing %s\n' "$1" "$2"
    failures=$((failures + 1))
  fi
}

assert_not_contains() {
  if grep -Fq "$2" "$last_ocr"; then
    printf 'FAIL %s: unexpected %s\n' "$1" "$2"
    failures=$((failures + 1))
  else
    printf 'PASS %s: absent %s\n' "$1" "$2"
  fi
}

tap_text() {
  local needle="$1"
  local stem="$2"
  local occurrence="${3:-1}"
  "$adb_bin" -s "$serial" exec-out screencap -p >"$out/$stem.png"
  swift "$qa_root/regression/ocr_text.swift" "$out/$stem.png" --boxes >"$out/$stem.tsv"
  local point
  point="$(python3 "$qa_root/regression/window_point.py" ocr "$out/$stem.tsv" "$needle" "$occurrence" || true)"
  if [[ -z "$point" ]]; then
    printf 'FAIL tap target missing: %s\n' "$needle"
    failures=$((failures + 1))
    return 1
  fi
  "$adb_bin" -s "$serial" shell input tap $point
}

launch_chat() {
  "$adb_bin" -s "$serial" shell am force-stop com.tencent.mm
  "$adb_bin" -s "$serial" shell wm size 1079x2340
  "$adb_bin" -s "$serial" shell wm size reset
  "$adb_bin" -s "$serial" shell am start -n com.tencent.mm/com.jev.qa.chat.MainActivity --es qa_title 小林 >/dev/null
  sleep 3
}

open_menu() {
  local attempt
  for attempt in 1 2 3 4 5 6; do
    capture "open-$attempt"
    if grep -Fxq "狗头军师" "$last_ocr"; then return 0; fi
    "$adb_bin" -s "$serial" shell dumpsys window windows >"$out/windows-$attempt.txt"
    local point
    point="$(python3 "$qa_root/regression/window_point.py" bubble "$out/windows-$attempt.txt" || true)"
    if [[ -n "$point" ]]; then
      local px py
      read -r px py <<<"$point"
      "$adb_bin" -s "$serial" shell input touchscreen swipe "$px" "$py" "$((px + 1))" "$py" 100
    fi
    sleep 1
  done
  return 1
}

# Trigger OPEN, then cancel while the local delayed stub is still in flight.
launch_chat
open_menu
if ! grep -Fq "发起聊天" "$last_ocr"; then
  "$adb_bin" -s "$serial" shell dumpsys window windows >"$out/menu-window.txt"
  geometry="$(python3 "$qa_root/regression/window_point.py" panel-swipe "$out/menu-window.txt" || true)"
  if [[ -n "$geometry" ]]; then
    read -r sx sy ey <<<"$geometry"
    "$adb_bin" -s "$serial" shell input touchscreen swipe "$sx" "$sy" "$sx" "$ey" 1000
    sleep 1
    capture menu-scrolled
  fi
fi
tap_text "发起聊天" open-entry
sleep 1
capture open-prompt
tap_text "开始生成" open-start
sleep 1
capture cancel-loading-before
assert_contains "OPEN request is loading" "取消本轮"
tap_text "取消本轮" cancel-loading
sleep 2
capture cancel-after-2s
assert_contains "cancel acknowledgement visible" "本轮已取消"
assert_not_contains "no candidate two seconds after cancel" "首选话术"
sleep 8
capture cancel-after-10s
assert_contains "cancel state remains stable" "本轮已取消"
assert_not_contains "no late candidate ten seconds after cancel" "首选话术"
assert_contains "cancel page offers a return action" "返回菜单"
tap_text "返回菜单" cancel-return
sleep 1
capture cancel-returned-menu
assert_contains "return from cancelled run reaches menu" "发起聊天"

# Generate a normal result and verify exact fill into an empty composer.
tap_text "发起聊天" open-entry-2
sleep 1
capture open-prompt-2
tap_text "开始生成" open-start-2
for result_attempt in $(seq 1 18); do
  sleep 0.5
  capture open-result-empty
  if grep -Fq "首选话术" "$last_ocr" || grep -Fq "填入草稿" "$last_ocr"; then
    break
  fi
done
for top_attempt in 1 2 3 4; do
  if grep -Fq "首选话术" "$last_ocr"; then break; fi
  "$adb_bin" -s "$serial" shell input touchscreen swipe 621 500 621 1200 800
  sleep 0.5
  capture "open-result-top-$top_attempt"
done
"$adb_bin" -s "$serial" shell input touchscreen swipe 621 1092 621 363 1000
sleep 1
capture open-result-empty-scroll
if grep -Fq "首选话术" "$last_ocr" || grep -Fq "填入草稿" "$last_ocr"; then
  printf 'PASS OPEN result ready\n'
else
  printf 'FAIL OPEN result ready\n'
  failures=$((failures + 1))
fi
tap_text "填入草稿" fill-empty
sleep 1
"$adb_bin" -s "$serial" shell uiautomator dump /sdcard/qa-empty-filled.xml >/dev/null
"$adb_bin" -s "$serial" pull /sdcard/qa-empty-filled.xml "$out/empty-filled.xml" >/dev/null
if grep -Fq 'text="嗨，最近怎么样？这周有空一起走走吗？"' "$out/empty-filled.xml" ||
   grep -Fq 'text="最近看到你之前提过的那家展，还想去看吗？"' "$out/empty-filled.xml"; then
  printf 'PASS empty composer contains a deterministic OPEN candidate\n'
else
  printf 'FAIL empty composer does not contain a deterministic OPEN candidate\n'
  failures=$((failures + 1))
fi
assert_contains "focus returned to original chat" "小林"

printf 'Evidence: %s\n' "$out"
if [[ "$failures" -ne 0 ]]; then
  printf 'Cancel/fill regression failed with %s failure(s).\n' "$failures"
  exit 1
fi
printf 'Cancel/fill regression passed.\n'
