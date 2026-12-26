#!/bin/sh
# Pinned upstream zipapp. The Android library reads this resource on first use.
set -eu
cd "$(dirname "$0")/.."
version=2026.12.12
expected=64dc23fcd1838b1c085d20b4e60c63add7d8847f93348f58f28dc91ddf9a07cf
output=Android/app/src/full/res/raw/ytdlp
check() { printf '%s  %s\n' "$expected" "$1" | shasum -a 256 -c - >/dev/null; }
if [ -f "$output" ] && check "$output"; then exit 0; fi
mkdir -p "$(dirname "$output")"
temp=$(mktemp)
trap 'rm -f "$temp"' EXIT
curl -fL --retry 3 --max-time 120 -o "$temp" "https://github.com/yt-dlp/yt-dlp/releases/download/$version/yt-dlp"
check "$temp"
install -m 644 "$temp" "$output"
