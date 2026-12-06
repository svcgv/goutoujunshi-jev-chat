#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
project_root="$(cd "$root/../.." && pwd)"
dist_dir="${DIST_DIR:-$project_root/dist}"
stamp="$(date -u +%Y%m%dT%H%M%SZ)"
short_sha="$(git -C "$project_root" rev-parse --short HEAD)"

if [[ -n "$(git -C "$project_root" status --porcelain)" ]]; then
  worktree_tag="dirty"
else
  worktree_tag="clean"
fi

cd "$root"
./gradlew testDebugUnitTest assembleDebug --rerun-tasks --console=plain

version_name="$(sed -n 's/^val appVersionName = "\(.*\)"/\1/p' "$root/app/build.gradle.kts" | head -1)"
[[ -n "$version_name" ]] || { echo 'Could not read appVersionName' >&2; exit 1; }
apk="$root/app/build/outputs/apk/debug/goutoujunshi-jev-chat-${version_name}-debug.apk"
[[ -f "$apk" ]] || { echo "Debug APK not found: $apk" >&2; exit 1; }

mkdir -p "$dist_dir"
target="$dist_dir/goutoujunshi-jev-chat-${version_name}-${worktree_tag}-${short_sha}-${stamp}-debug.apk"
[[ ! -e "$target" ]] || { echo "Refusing to overwrite $target" >&2; exit 1; }
cp "$apk" "$target"
sum_line="$(cd "$dist_dir" && shasum -a 256 "$(basename "$target")")"
printf '%s\n' "$sum_line" > "$target.sha256"
sums_file="$dist_dir/SHA256SUMS.txt"
touch "$sums_file"
if ! grep -Fqx "$sum_line" "$sums_file"; then
  printf '%s\n' "$sum_line" >> "$sums_file"
fi
printf '%s\n' "$sum_line"
printf '%s\n' "$target"
