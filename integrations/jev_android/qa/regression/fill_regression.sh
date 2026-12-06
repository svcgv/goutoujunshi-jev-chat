#!/usr/bin/env bash
set -euo pipefail

qa_root="$(cd "$(dirname "$0")/.." && pwd)"
adb_bin="${ADB_BIN:-$HOME/Library/Android/sdk/platform-tools/adb}"
serial="${ANDROID_SERIAL:-emulator-5566}"
out="$qa_root/evidence/20261205-regression/$(date +%Y%m%dT%H%M%SZ)-$$-fill"
mkdir -p "$out"
failures=0
last_ocr=""

capture() {
  "$adb_bin" -s "$serial" exec-out screencap -p >"$out/$1.png"
  last_ocr="$out/$1.txt"
  swift "$qa_root/regression/ocr_text.swift" "$out/$1.png" >"$last_ocr"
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

assert_contains() {
  if grep -Fq "$2" "$last_ocr"; then
    printf 'PASS %s: contains %s\n' "$1" "$2"
  else
    printf 'FAIL %s: missing %s\n' "$1" "$2"
    failures=$((failures + 1))
  fi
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
    "$adb_bin" -s "$serial" shell dumpsys window windows >"$out/windows-$attempt.txt"
    local count
    count="$(python3 "$qa_root/regression/count_overlay_windows.py" <"$out/windows-$attempt.txt")"
    if [[ "$count" -ge 2 ]]; then
      capture "menu-open-$attempt"
      if grep -Fxq "狗头军师" "$last_ocr"; then return 0; fi
    fi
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

open_open_prompt() {
  open_menu
  "$adb_bin" -s "$serial" shell dumpsys window windows >"$out/prompt-menu-window.txt"
  local geometry sx sy ey
  geometry="$(python3 "$qa_root/regression/window_point.py" panel-swipe "$out/prompt-menu-window.txt" || true)"
  capture prompt-menu-before
  if ! grep -Fxq "发起聊天" "$last_ocr" && [[ -n "$geometry" ]]; then
    read -r sx sy ey <<<"$geometry"
    "$adb_bin" -s "$serial" shell input touchscreen swipe "$sx" "$sy" "$sx" "$ey" 1000
    sleep 1
    capture prompt-menu-scrolled
  fi
  tap_text "发起聊天" prompt-open
  sleep 1
  capture prompt
  tap_text "开始生成" prompt-start
  local attempt
  for attempt in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
    sleep 0.5
    capture result
    if grep -Fq "首选话术" "$last_ocr" || grep -Fq "出错了" "$last_ocr"; then
      break
    fi
  done
  assert_contains "OPEN result ready" "首选话术"
  "$adb_bin" -s "$serial" shell dumpsys window windows >"$out/result-window.txt"
  geometry="$(python3 "$qa_root/regression/window_point.py" panel-swipe "$out/result-window.txt" || true)"
  if ! grep -Fxq "填入草稿" "$last_ocr" && [[ -n "$geometry" ]]; then
    read -r sx sy ey <<<"$geometry"
    "$adb_bin" -s "$serial" shell input touchscreen swipe "$sx" "$sy" "$sx" "$ey" 1000
    sleep 1
    capture result-scrolled
  fi
}

dump_editor() {
  "$adb_bin" -s "$serial" shell uiautomator dump /sdcard/qa-fill-tree.xml >/dev/null
  "$adb_bin" -s "$serial" pull /sdcard/qa-fill-tree.xml "$out/qa-fill-tree.xml" >/dev/null
  python3 - "$out/qa-fill-tree.xml" "$out/editor.txt" <<'PY'
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
root = ET.parse(sys.argv[1]).getroot()
for node in root.iter('node'):
    if node.get('resource-id') == 'com.tencent.mm:id/bkk':
        Path(sys.argv[2]).write_text(node.get('text') or '')
        raise SystemExit(0)
raise SystemExit(1)
PY
}

# Empty composer -> exact OPEN candidate.
launch_chat
open_open_prompt
tap_text "填入草稿" fill-empty
sleep 1
dump_editor
editor="$(cat "$out/editor.txt")"
if [[ "$editor" == "嗨，最近怎么样？这周有空一起走走吗？" ]]; then
  printf 'PASS empty composer exact fill\n'
else
  printf 'FAIL empty composer fill: %s\n' "$editor"
  failures=$((failures + 1))
fi
sleep 2
capture filled-chat
assert_contains "focus back in synthetic WeChat" "小林"

# Clear composer, seed a KEEP_ME draft, then request another OPEN result.
"$adb_bin" -s "$serial" shell input keyevent 123
for _ in $(seq 1 30); do "$adb_bin" -s "$serial" shell input keyevent 67 >/dev/null; done
"$adb_bin" -s "$serial" shell input text KEEP_ME
sleep 0.5
dump_editor
seeded="$(cat "$out/editor.txt")"
if [[ "$seeded" == "KEEP_ME" ]]; then
  printf 'PASS synthetic draft seeded\n'
else
  printf 'FAIL synthetic draft seed: %s\n' "$seeded"
  failures=$((failures + 1))
fi
open_open_prompt
tap_text "填入草稿" fill-draft
sleep 1
dump_editor
after="$(cat "$out/editor.txt")"
if [[ "$after" == "KEEP_ME" ]]; then
  printf 'PASS existing draft preserved\n'
else
  printf 'FAIL existing draft changed: %s\n' "$after"
  failures=$((failures + 1))
fi
capture after-draft-fill
assert_contains "draft preservation returns to chat" "小林"
bubble_count="$(grep -o 'resource-id="com.tencent.mm:id/bkl"' "$out/qa-fill-tree.xml" | wc -l | tr -d ' ')"
if [[ "$bubble_count" == 3 ]]; then
  printf 'PASS fill never adds or sends a chat message
'
else
  printf 'FAIL unexpected message count after fill: %s
' "$bubble_count"
  failures=$((failures + 1))
fi

printf 'Evidence: %s\n' "$out"
if [[ "$failures" -ne 0 ]]; then
  printf 'Fill regression failed with %s failure(s).\n' "$failures"
  exit 1
fi
printf 'Fill regression passed.\n'
