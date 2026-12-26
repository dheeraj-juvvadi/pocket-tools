#!/bin/bash
# Build locally with the active Xcode toolchain. Never install or restart the app here.
set -euo pipefail
if [[ "$(uname -s)" != Darwin ]]; then
    printf '%s\n' 'Pocket Bar requires macOS and the Xcode command line tools.' >&2
    exit 1
fi
root="$(cd "$(dirname "$0")/.." && pwd -P)"
package="$root/Mac"
out="$root/dist"
app="$out/Pocket Bar.app"
identifier="dev.dheeraj.pocket.bar"
mkdir -p "$out"
stage="$(mktemp -d "$out/.pocket-build.XXXXXXXX")"
proposed="$stage/Pocket Bar.app"
backup="$stage/previous.app"
finish() {
    if [[ -d "$backup" && ! -e "$app" ]]; then
        mv "$backup" "$app" || return
    fi
    rm -rf -- "$stage"
}
trap finish EXIT
if [[ -e "$app" || -L "$app" ]]; then
    if [[ -L "$app" || ! -d "$app" || "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$app/Contents/Info.plist" 2>/dev/null || true)" != "$identifier" ]]; then
        printf 'Refusing to replace an unrelated item at %s\n' "$app" >&2
        exit 1
    fi
fi
swift build --package-path "$package" -c release --product PocketBar -j "${SWIFT_JOBS:-3}"
binary="$(swift build --package-path "$package" -c release --show-bin-path)/PocketBar"
mkdir -p "$proposed/Contents/MacOS" "$proposed/Contents/Resources"
install -m 755 "$binary" "$proposed/Contents/MacOS/PocketBar"
install -m 644 "$package/Packaging/Info.plist" "$proposed/Contents/Info.plist"
for voice in "$package"/Resources/Voices/*.m4a; do
    [[ -f "$voice" && ! -L "$voice" ]] || continue
    mkdir -p "$proposed/Contents/Resources/Voices"
    install -m 644 "$voice" "$proposed/Contents/Resources/Voices/"
done
python3 "$package/Packaging/Updates.py" "$package" "$proposed"
plutil -lint "$proposed/Contents/Info.plist"
swift "$package/Packaging/Icon.swift" "$stage/PocketBar.iconset"
iconutil --convert icns --output "$proposed/Contents/Resources/PocketBar.icns" "$stage/PocketBar.iconset"
codesign --force --sign - --timestamp=none --identifier "$identifier" "$proposed"
codesign --verify --deep --strict --verbose=2 "$proposed"
ditto -c -k --norsrc --keepParent "$proposed" "$stage/Pocket-Bar-macOS.zip"
if [[ -d "$app" ]]; then mv "$app" "$backup"; fi
mv "$proposed" "$app"
mv "$stage/Pocket-Bar-macOS.zip" "$out/Pocket-Bar-macOS.zip"
printf 'Built %s\n' "$app"
