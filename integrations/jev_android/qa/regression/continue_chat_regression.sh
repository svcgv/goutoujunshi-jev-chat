#!/usr/bin/env bash
set -euo pipefail

qa_root="$(cd "$(dirname "$0")/.." && pwd)"
adb_bin="${ADB_BIN:-$HOME/Library/Android/sdk/platform-tools/adb}"
serial="${ANDROID_SERIAL:-emulator-5566}"
out="$qa_root/evidence/20261205-regression/$(date +%Y%m%dT%H%M%SZ)-$$-continue"
mkdir -p "$out"
failures=0
last_ocr=""

capture() {
  "$adb_bin" -s "$serial" exec-out screencap -p >"$out/$1.png"
  last_ocr="$out/$1.txt"
  swift "$qa_root/regression/ocr_text.swift" "$out/$1.png" >"$last_ocr"
}

tap_exact_text() {
  local needle="$1"
  local stem="$2"
  "$adb_bin" -s "$serial" exec-out screencap -p >"$out/$stem.png"
  swift "$qa_root/regression/ocr_text.swift" "$out/$stem.png" --boxes >"$out/$stem.tsv"
  local point
  point="$(python3 - "$out/$stem.tsv" "$needle" <<'PY'
import sys
from pathlib import Path

path = Path(sys.argv[1])
needle = sys.argv[2]
for line in path.read_text(encoding="utf-8").splitlines():
    parts = line.split("\t")
    if len(parts) != 2 or parts[0] != needle:
        continue
    x, y, w, h = [float(value) for value in parts[1].split(", ")]
    print(round((x + w / 2) * 1080), round((1 - y - h / 2) * 2340))
    break
PY
)"
  if [[ -z "$point" ]]; then
    echo "FAIL exact tap target missing: $needle" >&2
    failures=$((failures + 1))
    return 1
  fi
  "$adb_bin" -s "$serial" shell input tap $point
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

launch_chat() {
  "$adb_bin" -s "$serial" shell am force-stop com.tencent.mm
  "$adb_bin" -s "$serial" shell wm size 1079x2340
  "$adb_bin" -s "$serial" shell wm size reset
  "$adb_bin" -s "$serial" shell am start \
    -n com.tencent.mm/com.jev.qa.chat.MainActivity --es qa_title 小林 >/dev/null
  local attempt
  for attempt in 1 2 3 4 5 6 7 8; do
    sleep 0.6
    capture "launch-$attempt"
    if grep -Fxq "小林" "$last_ocr" && grep -Fxq "输入消息" "$last_ocr"; then
      sleep 1
      return 0
    fi
  done
  echo "FAIL synthetic WeChat did not become visible" >&2
  failures=$((failures + 1))
  return 1
}

tap_bubble() {
  "$adb_bin" -s "$serial" shell dumpsys window windows >"$out/windows-bubble.txt"
  local point
  point="$(python3 "$qa_root/regression/window_point.py" bubble "$out/windows-bubble.txt" || true)"
  if [[ -z "$point" ]]; then
    echo "FAIL synthetic WeChat has no visible bubble" >&2
    failures=$((failures + 1))
    return 1
  fi
  "$adb_bin" -s "$serial" shell input tap $point
}

open_menu() {
  local attempt
  for attempt in 1 2 3 4 5; do
    capture "menu-$attempt"
    if grep -Fxq "狗头军师" "$last_ocr"; then return 0; fi
    tap_bubble || return 1
    sleep 1
  done
  return 1
}

scroll_panel_up() {
  "$adb_bin" -s "$serial" shell dumpsys window windows >"$out/panel-windows.txt"
  local geometry
  geometry="$(python3 "$qa_root/regression/window_point.py" panel-swipe "$out/panel-windows.txt" || true)"
  if [[ -z "$geometry" ]]; then return 1; fi
  local x start_y end_y
  read -r x start_y end_y <<<"$geometry"
  "$adb_bin" -s "$serial" shell input touchscreen swipe "$x" "$start_y" "$x" "$end_y" 1000
}

tap_bubble_or_fail() {
  "$adb_bin" -s "$serial" shell dumpsys window windows >"$out/windows-bubble.txt"
  local point
  point="$(python3 "$qa_root/regression/window_point.py" bubble "$out/windows-bubble.txt" || true)"
  if [[ -z "$point" ]]; then
    echo "FAIL no visible bubble" >&2
    failures=$((failures + 1))
    return 1
  fi
  local x y
  read -r x y <<<"$point"
  # A tiny directional movement is still inside the bubble's touch slop but
  # reliably produces a complete DOWN/MOVE/UP sequence on API 35 headless.
  "$adb_bin" -s "$serial" shell input swipe "$x" "$y" "$((x + 1))" "$y" 100
  sleep 0.2
}

open_menu() {
  local attempt
  for attempt in 1 2 3 4 5 6; do
    tap_bubble_or_fail || return 1
    sleep 0.8
    capture "menu-$attempt-after"
    if grep -Fxq "狗头军师" "$last_ocr"; then return 0; fi
  done
  return 1
}

# Open the menu with a verified visible bubble, then bind exact target text.
open_menu
for attempt in 1 2 3 4; do
  if python3 "$qa_root/regression/window_point.py" ocr "$out/binding-open.tsv" "绑定对象／记忆设置" 1 >"$out/binding-target.xy" 2>/dev/null; then break; fi
  sleep 1
  "$adb_bin" -s "$serial" exec-out screencap -p >"$out/binding-open.png"
  swift "$qa_root/regression/ocr_text.swift" "$out/binding-open.png" --boxes >"$out/binding-open.tsv"
done
read -r bind_x bind_y <"$out/binding-target.xy"
"$adb_bin" -s "$serial" shell input tap "$bind_x" "$bind_y"
for attempt in 1 2 3 4 5; do
  sleep 0.7
  capture binding-editor
  if grep -Fq "确认这是同一对象" "$last_ocr"; then break; fi
done
assert_contains "binding editor reachable" "绑定："
assert_contains "binding has explicit consent" "确认这是同一对象"
assert_not_contains "binding editor has no legacy failure" "当前会话无法确认"
tap_exact_text "确认这是同一对象的一对一会话；同名会" binding-check
sleep 0.5
capture binding-checked
tap_exact_text "确认绑定" binding-submit
sleep 2
capture binding-result
if grep -Fq "对象：小林" "$last_ocr" || grep -Fq "核对本轮对话" "$last_ocr"; then
  printf 'PASS binding confirmation reached saved object or review
'
else
  printf 'FAIL binding confirmation did not reach saved object or review
'
  failures=$((failures + 1))
fi

printf 'Evidence: %s
' "$out"
if [[ "$failures" -ne 0 ]]; then
  printf 'Binding continuation failed with %s failure(s).
' "$failures"
  exit 1
fi
printf 'Binding continuation passed.
'
