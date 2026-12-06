#!/usr/bin/env bash
set -euo pipefail

serial="${1:-emulator-5564}"
package="com.goutoujunshi.chat"
root="$(cd "$(dirname "$0")/.." && pwd)"
src="$root/qa/fixtures/coach_memory_with_undo.json"
remote="/data/local/tmp/coach_memory_with_undo.json"

adb -s "$serial" shell am force-stop "$package"
adb -s "$serial" push "$src" "$remote" >/dev/null
adb -s "$serial" shell run-as "$package" mkdir -p files/coach
adb -s "$serial" shell run-as "$package" cp "$remote" files/coach/coach_memory.json
adb -s "$serial" shell rm -f "$remote"
printf 'Seeded memory fixture in %s/files/coach/coach_memory.json\n' "$package"
