#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 || $# -gt 2 ]]; then
  echo "usage: $0 APK [--expect-broken|--expect-fixed]" >&2
  exit 2
fi

apk="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
expectation="${2:---expect-fixed}"
if [[ "$expectation" != "--expect-broken" && "$expectation" != "--expect-fixed" ]]; then
  echo "unknown expectation: $expectation" >&2
  exit 2
fi

qa_root="$(cd "$(dirname "$0")/.." && pwd)"
android_root="$(cd "$qa_root/.." && pwd)"
repo_root="$(cd "$android_root/../.." && pwd)"
adb_bin="${ADB_BIN:-$HOME/Library/Android/sdk/platform-tools/adb}"
serial="${ANDROID_SERIAL:-emulator-5566}"
run_id="$(date +%Y%m%dT%H%M%SZ)-$$"
out="$qa_root/evidence/20261205-regression/$run_id"
mkdir -p "$out"

if [[ ! -x "$adb_bin" ]]; then
  echo "adb not found: $adb_bin" >&2
  exit 2
fi
if [[ ! -f "$apk" ]]; then
  echo "APK not found: $apk" >&2
  exit 2
fi

"$adb_bin" -s "$serial" shell settings put global window_animation_scale 0
"$adb_bin" -s "$serial" shell settings put global transition_animation_scale 0
"$adb_bin" -s "$serial" shell settings put global animator_duration_scale 0
"$adb_bin" -s "$serial" shell input keyevent 82
"$adb_bin" -s "$serial" shell wm dismiss-keyguard
"$adb_bin" -s "$serial" logcat -c

"$adb_bin" -s "$serial" install -r "$apk" >/dev/null
"$adb_bin" -s "$serial" install -r \
  "$qa_root/chat_harness/app/build/outputs/apk/wechat/debug/app-wechat-debug.apk" >/dev/null
"$adb_bin" -s "$serial" install -r \
  "$qa_root/chat_harness/app/build/outputs/apk/qq/debug/app-qq-debug.apk" >/dev/null
"$adb_bin" -s "$serial" install -r \
  "$qa_root/chat_harness/app/build/outputs/apk/taobao/debug/app-taobao-debug.apk" >/dev/null
"$adb_bin" -s "$serial" install -r \
  "$qa_root/chat_harness/app/build/outputs/apk/douyin/debug/app-douyin-debug.apk" >/dev/null

prefs="$out/jev_assistant.xml"
python3 "$qa_root/regression/seed_test_prefs.py" "$prefs"
"$adb_bin" -s "$serial" shell am start \
  -n com.goutoujunshi.chat/com.jev.probe.MainActivity >/dev/null
sleep 1
"$adb_bin" -s "$serial" shell am force-stop com.goutoujunshi.chat
"$adb_bin" -s "$serial" push "$prefs" /data/local/tmp/jev_assistant.xml >/dev/null
"$adb_bin" -s "$serial" shell run-as com.goutoujunshi.chat mkdir -p shared_prefs
"$adb_bin" -s "$serial" shell run-as com.goutoujunshi.chat \
  cp /data/local/tmp/jev_assistant.xml shared_prefs/jev_assistant.xml
"$adb_bin" -s "$serial" shell am start \
  -n com.goutoujunshi.chat/com.jev.probe.MainActivity >/dev/null
sleep 1

"$adb_bin" -s "$serial" shell appops set com.goutoujunshi.chat SYSTEM_ALERT_WINDOW allow
"$adb_bin" -s "$serial" shell settings put secure enabled_accessibility_services \
  com.goutoujunshi.chat/com.google.android.accessibility.selecttospeak.SelectToSpeakService
"$adb_bin" -s "$serial" shell settings put secure accessibility_enabled 1
"$adb_bin" -s "$serial" shell pm grant com.goutoujunshi.chat android.permission.POST_NOTIFICATIONS || true
sleep 2

accessibility_ready() {
  "$adb_bin" -s "$serial" shell dumpsys accessibility \
    | grep -Eq 'Bound services:\{[^}]*狗头军师 Jev Chat'
}

for attempt in 1 2 3 4 5; do
  if accessibility_ready; then
    break
  fi
  "$adb_bin" -s "$serial" shell settings put secure accessibility_enabled 0
  sleep 1
  "$adb_bin" -s "$serial" shell settings put secure accessibility_enabled 1
  sleep 2
done
if ! accessibility_ready; then
  printf 'FAIL accessibility service did not bind\n'
  "$adb_bin" -s "$serial" logcat -d -v threadtime >"$out/startup-logcat.txt"
  printf 'Evidence: %s\n' "$out"
  exit 1
fi

mock_pid=""
if ! nc -z 127.0.0.1 8765 2>/dev/null; then
  python3 "$qa_root/mock_openai_server.py" --host 127.0.0.1 --port 8765 \
    >"$out/mock-server.log" 2>&1 &
  mock_pid=$!
fi
cleanup() {
  if [[ -n "$mock_pid" ]]; then
    kill "$mock_pid" 2>/dev/null || true
    wait "$mock_pid" 2>/dev/null || true
  fi
}
trap cleanup EXIT

failures=0
last_ocr=""

capture() {
  local name="$1"
  local image="$out/$name.png"
  "$adb_bin" -s "$serial" exec-out screencap -p >"$image"
  last_ocr="$out/$name.txt"
  swift "$qa_root/regression/ocr_text.swift" "$image" >"$last_ocr"
}

assert_contains() {
  local label="$1"
  local needle="$2"
  if rg -Fq "$needle" "$last_ocr"; then
    printf 'PASS %s: contains %s\n' "$label" "$needle"
  else
    printf 'FAIL %s: missing %s\n' "$label" "$needle"
    failures=$((failures + 1))
  fi
}

assert_not_contains() {
  local label="$1"
  local needle="$2"
  if rg -Fq "$needle" "$last_ocr"; then
    printf 'FAIL %s: unexpected %s\n' "$label" "$needle"
    failures=$((failures + 1))
  else
    printf 'PASS %s: absent %s\n' "$label" "$needle"
  fi
}

launch_surface() {
  local pkg="$1"
  local title="$2"
  local previous
  previous="$("$adb_bin" -s "$serial" shell dumpsys activity activities \
    | sed -n 's/.*topResumedActivity=.* u0 \([^/]*\).*/\1/p' | head -1)"
  if [[ -n "$previous" && "$previous" != "$pkg" ]]; then
    # Force-stopping the active chat can briefly hand focus to another stale
    # synthetic task. Leave the destination only; the accessibility host must
    # remain alive so it can observe the next app window.
    "$adb_bin" -s "$serial" shell input keyevent 3
    sleep 1
  fi
  "$adb_bin" -s "$serial" shell am force-stop "$pkg"
  # A geometry change clears retained Activity state so every case starts on
  # the same synthetic conversation and never inherits the previous title.
  "$adb_bin" -s "$serial" shell wm size 1079x2340
  "$adb_bin" -s "$serial" shell wm size reset
  "$adb_bin" -s "$serial" shell am start \
    -n "$pkg/com.jev.qa.chat.MainActivity" --es qa_title "$title" >/dev/null
  # Wait for the synthetic title and chat compositor before testing overlay
  # behavior; otherwise we can screenshot the launcher's previous host frame.
  local attempt
  for attempt in 1 2 3 4 5 6 7 8; do
    "$adb_bin" -s "$serial" exec-out screencap -p >"$out/launch-surface.png"
    swift "$qa_root/regression/ocr_text.swift" "$out/launch-surface.png" >"$out/launch-surface.txt"
    if grep -Fxq "$title" "$out/launch-surface.txt" &&
       grep -Fxq "输入消息" "$out/launch-surface.txt"; then
      sleep 1
      return 0
    fi
    sleep 0.5
  done
  printf 'FAIL surface did not reach %s\n' "$title" >&2
  failures=$((failures + 1))
  return 1
  # The accessibility process can be rebound after an APK replacement. Its
  # cold-launch window event may therefore precede a readable root. Touch the
  # empty composer on a few probes, mirroring a user beginning to use the chat,
  # until the service has had time to emit a content event.
  if overlay_windows | rg -qx 0; then
    "$adb_bin" -s "$serial" shell input tap 540 2260
    sleep 1
    # Add and immediately delete a harmless character. A bare tap can be
    # swallowed while the accessibility process is rebinding; a text event
    # wakes it without changing an existing draft.
    "$adb_bin" -s "$serial" shell input text q
    sleep 2
    "$adb_bin" -s "$serial" shell input keyevent 67
    sleep 1
    "$adb_bin" -s "$serial" shell input keyevent 4
    sleep 2
  fi
  local probe
  for probe in 1 2 3 4 5 6; do
    if [[ "$(overlay_windows)" =~ ^[1-9][0-9]*$ ]]; then
      return 0
    fi
    sleep 1
  done
}

overlay_windows() {
  "$adb_bin" -s "$serial" shell dumpsys window windows \
    | python3 "$qa_root/regression/count_overlay_windows.py"
}

assert_chat_bubble() {
  local label="$1"
  local count=0
  local probe
  for probe in $(seq 1 30); do
    count="$(overlay_windows)"
    if [[ "$count" -gt 0 ]]; then
      printf 'PASS %s: %s visible overlay window(s) after %s probe(s)\n' "$label" "$count" "$probe"
      return 0
    fi
    sleep 0.4
  done
  printf 'FAIL %s: no visible overlay window\n' "$label"
  failures=$((failures + 1))
}

assert_no_chat_bubble() {
  local label="$1"
  local count=0
  local maximum=0
  local probe
  for probe in 1 2 3 4 5 6 7 8 9 10; do
    count="$(overlay_windows)"
    if [[ "$count" -gt "$maximum" ]]; then maximum="$count"; fi
    if [[ "$probe" -lt 10 ]]; then sleep 0.3; fi
  done
  if [[ "$maximum" -eq 0 ]]; then
    printf 'PASS %s: no visible overlay window in 10 probes\n' "$label"
  else
    printf 'FAIL %s: %s visible overlay window(s) during 3s\n' "$label" "$maximum"
    failures=$((failures + 1))
  fi
}

tap_bubble() {
  local windows="$out/windows-bubble.txt"
  "$adb_bin" -s "$serial" shell dumpsys window windows >"$windows"
  local point
  point="$(python3 "$qa_root/regression/window_point.py" bubble "$windows")"
  if [[ -z "$point" ]]; then
    return 1
  fi
  "$adb_bin" -s "$serial" shell input touchscreen tap $point
}

open_bubble_menu() {
  local attempt
  local maximum=0
  for attempt in 1 2 3 4 5 6 7 8 9 10 11 12; do
    capture "pre-open-$attempt"
    if grep -Fxq "狗头军师" "$last_ocr"; then
      return 0
    fi
    local count
    count="$(overlay_windows)"
    if [[ "$count" -gt "$maximum" ]]; then maximum="$count"; fi
    if [[ "$count" -gt 0 ]]; then
      if tap_bubble; then
        sleep 0.8
        capture "post-open-$attempt"
        if grep -Fxq "狗头军师" "$last_ocr"; then
          return 0
        fi
      fi
    else
      echo "surface has no visible bubble; waiting for service"
      sleep 0.5
    fi
  done
  printf 'menu-open result: visible=%s last_ocr=%s\n' "$maximum" "$last_ocr" >"$out/menu-open-failure.txt"
  if [[ "$maximum" -gt 0 ]]; then
    "$adb_bin" -s "$serial" shell dumpsys accessibility >"$out/menu-open-accessibility.txt"
  fi
  return 1
}

swipe_panel_up() {
  local windows="$out/windows-panel.txt"
  "$adb_bin" -s "$serial" shell dumpsys window windows >"$windows"
  local geometry
  geometry="$(python3 "$qa_root/regression/window_point.py" panel-swipe "$windows")" || return 1
  local x start_y end_y
  read -r x start_y end_y <<<"$geometry"
  "$adb_bin" -s "$serial" shell input touchscreen swipe "$x" "$start_y" "$x" "$end_y" 1200
}

tap_text_point() {
  local needle="$1"
  local stem="$2"
  local occurrence="${3:-1}"
  local image="$out/$stem.png"
  local boxes="$out/$stem.tsv"
  "$adb_bin" -s "$serial" exec-out screencap -p >"$image"
  swift "$qa_root/regression/ocr_text.swift" "$image" --boxes >"$boxes"
  python3 "$qa_root/regression/window_point.py" ocr "$boxes" "$needle" "$occurrence"
}

tap_text() {
  local needle="$1"
  local stem="${2:-tap-text}"
  local point
  point="$(tap_text_point "$needle" "$stem" 1)" || true
  if [[ -z "$point" ]]; then
    # Lower entries can sit outside the short scrolling overlay. Reveal them
    # in the panel (not over the chat beneath it) before declaring them absent.
    swift "$qa_root/regression/ocr_text.swift" "$out/$stem.png" >"$out/$stem.txt"
    if grep -Fxq "狗头军师" "$out/$stem.txt"; then
      local scroll_attempt
      for scroll_attempt in 1 2 3 4; do
        if swipe_panel_up; then
          echo "scrolled overlay panel for $needle ($scroll_attempt)" >&2
          sleep 0.8
        else
          echo "panel swipe geometry unavailable for $needle" >&2
          break
        fi
        sleep 1
        point="$(tap_text_point "$needle" "$stem-scrolled-$scroll_attempt" 1)" || true
        if [[ -n "$point" ]]; then
          break
        fi
      done
    fi
  fi
  if [[ -z "$point" ]]; then
    echo "FAIL could not find tappable UI text: $needle" >&2
    failures=$((failures + 1))
    return 1
  fi
  "$adb_bin" -s "$serial" shell input tap $point
}

# Binding entry from a synthetic WeChat one-to-one conversation.
launch_surface com.tencent.mm 小林
open_bubble_menu
capture 02-overlay-menu
assert_contains "overlay menu" 狗头军师
tap_text "记忆设置" tap-binding
sleep 1
capture 02-binding-entry-retry
if grep -Fxq "分析当前对话" "$last_ocr"; then
  tap_text "记忆设置" tap-binding-again
  sleep 1
fi
capture 02-binding-entry
if [[ "$expectation" == "--expect-broken" ]]; then
  assert_contains "binding failure" 当前会话无法确认
else
  assert_not_contains "binding failure" 当前会话无法确认
  assert_contains "binding editor" 确认绑定
  assert_contains "binding title key" 绑定：小林
fi

# Foreign apps must not expose the floating helper. Start from a fresh chat
# where the overlay is known to be active, then switch to each foreign surface.
launch_surface com.tencent.mm 小林
capture 03-wechat-initial
assert_chat_bubble "wechat initial bubble"
"$adb_bin" -s "$serial" shell settings put secure accessibility_enabled 0
sleep 1
"$adb_bin" -s "$serial" shell settings put secure accessibility_enabled 1
sleep 3
capture 03-wechat-reconnected
assert_chat_bubble "wechat reconnect bubble"
launch_surface com.taobao.taobao 商品浏览
capture 03-taobao
if [[ "$expectation" == "--expect-broken" ]]; then
  assert_contains "taobao leak" 军师
else
  assert_no_chat_bubble "taobao leak"
  assert_not_contains "taobao panel" 分析当前对话
fi

launch_surface com.tencent.mm 小林
capture 04-wechat-restored
assert_chat_bubble "wechat bubble restored"
assert_not_contains "wechat panel remains collapsed" 分析当前对话
launch_surface com.ss.android.ugc.aweme 视频浏览
capture 05-douyin
if [[ "$expectation" == "--expect-broken" ]]; then
  assert_contains "douyin leak" 军师
else
  assert_no_chat_bubble "douyin leak"
  assert_not_contains "douyin panel" 分析当前对话
fi

launch_surface com.tencent.mobileqq 小周
capture 06-qq-restored
assert_chat_bubble "qq bubble restored"
assert_not_contains "qq panel remains collapsed" 分析当前对话
launch_surface com.tencent.mm 小林
capture 07-wechat-restored-again
assert_chat_bubble "wechat bubble restored again"
assert_not_contains "wechat panel remains collapsed again" 分析当前对话

# Title calibration from a fresh synthetic WeChat one-to-one conversation.
open_bubble_menu
capture 08-title-menu
tap_text "设置标题识别区域" tap-title
for title_probe in 1 2 3 4 5 6 7 8 9 10; do
  sleep 0.6
  capture 08-title-entry
  if rg -Fq "框选会话标题" "$last_ocr" ||
     rg -Fq "请先进入微信" "$last_ocr" ||
     rg -Fq "标题区域" "$last_ocr" ||
     rg -Fq "暂时找不到" "$last_ocr"; then
    break
  fi
done
"$adb_bin" -s "$serial" shell dumpsys activity activities \
  | rg 'topResumedActivity|mResumedActivity' >"$out/08-title-activity.txt" || true
if [[ "$expectation" == "--expect-broken" ]]; then
  assert_contains "title failure" 请先进入微信
else
  assert_contains "title selector" 框选会话标题
  assert_not_contains "title entry no error" 请先进入微信
  if rg -Fq "TitleCalibrationActivity" "$out/08-title-activity.txt"; then
    printf 'PASS title activity: TitleCalibrationActivity resumed\n'
  else
    printf 'FAIL title activity: TitleCalibrationActivity not resumed\n'
    failures=$((failures + 1))
  fi
fi

"$adb_bin" -s "$serial" shell dumpsys window windows >"$out/windows.txt"
rg -n 'visible windows|com.goutoujunshi.chat|com.taobao.taobao|com.ss.android.ugc.aweme' \
  "$out/windows.txt" >"$out/windows-summary.txt" || true
"$adb_bin" -s "$serial" logcat -d -v threadtime >"$out/logcat.txt"

printf 'Evidence: %s\n' "$out"
if [[ "$failures" -ne 0 ]]; then
  printf 'Regression failed with %s assertion failure(s).\n' "$failures"
  exit 1
fi
printf 'Regression passed (%s).\n' "$expectation"
