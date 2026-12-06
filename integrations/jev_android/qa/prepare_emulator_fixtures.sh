#!/usr/bin/env bash
set -euo pipefail

serial="${1:-emulator-5564}"
root="$(cd "$(dirname "$0")/.." && pwd)"
remote_dir="/sdcard/Download/goutoujunshi-qa"

adb -s "$serial" shell mkdir -p "$remote_dir"
adb -s "$serial" push "$root/qa/fixtures/chatlab/multi_member_group.json" "$remote_dir/" >/dev/null
adb -s "$serial" push "$root/qa/fixtures/chatlab/multi_member_group.jsonl" "$remote_dir/" >/dev/null
adb -s "$serial" push "$root/qa/fixtures/chatlab/mixed_conversation.json" "$remote_dir/" >/dev/null

printf 'Prepared fixtures on %s:%s\n' "$serial" "$remote_dir"
adb -s "$serial" shell ls -l "$remote_dir"
