#!/usr/bin/env bash
set -euo pipefail

serial="${1:-emulator-5564}"
package="com.goutoujunshi.chat"
root="$(cd "$(dirname "$0")/.." && pwd)"
src="$root/qa/fixtures/contacts_comparison.json"
remote="/data/local/tmp/contacts_comparison.json"

adb -s "$serial" shell am force-stop "$package"
adb -s "$serial" push "$src" "$remote" >/dev/null
adb -s "$serial" shell run-as "$package" mkdir -p files/kb
adb -s "$serial" shell run-as "$package" cp "$remote" files/kb/contacts.json
adb -s "$serial" shell rm -f "$remote"
printf 'Seeded contacts fixture in %s/files/kb/contacts.json\n' "$package"
