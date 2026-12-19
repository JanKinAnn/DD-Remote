#!/bin/sh
# SPDX-FileCopyrightText: 2026 ybblab
# SPDX-License-Identifier: Apache-2.0
#
# Builds the macOS controller into build/macos/DD-Remote.app. Both the Swift window and the shared Go core
# are universal (arm64 + x86_64).
# Needs Xcode command line tools and Go. scripts/dist.sh packages it for release.
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
version=$(tr -d '[:space:]' < "$root/VERSION")
app="$root/build/macos/DD-Remote.app"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$root/controller/macos/Info.plist" "$app/Contents/Info.plist"
# The bundle's version is the release number without any "-dev" suffix, as macOS expects.
build_num=$(sed -n 's/.*versionCode = \([0-9][0-9]*\).*/\1/p' "$root/controller/android/app/build.gradle.kts" | head -1)
/usr/libexec/PlistBuddy -c "Set :CFBundleShortVersionString ${version%%-*}" "$app/Contents/Info.plist"
/usr/libexec/PlistBuddy -c "Set :CFBundleVersion ${build_num:-1}" "$app/Contents/Info.plist"
/usr/libexec/PlistBuddy -c "Add :DDRemoteVersion string $version" "$app/Contents/Info.plist"
cp "$root/controller/macos/AppIcon.icns" "$app/Contents/Resources/AppIcon.icns"
cp -R "$root/controller/macos/en.lproj" "$root/controller/macos/zh-Hans.lproj" "$app/Contents/Resources/"
# Licences for what the app ships.
mkdir -p "$app/Contents/Resources/licenses"
cp "$root/LICENSE" "$root/NOTICE" "$root/controller/core/THIRD_PARTY_LICENSES.txt" "$root/LICENSES/EasyTier-LICENSE.txt" "$root/LICENSES/EasyTier-NOTICE.txt" "$app/Contents/Resources/licenses/"
"$root/scripts/fetch-easytier.sh" macos-arm64 "$tmp/et-arm64"
"$root/scripts/fetch-easytier.sh" macos-x86_64 "$tmp/et-x86_64"
lipo -create "$tmp/et-arm64/easytier-core" "$tmp/et-x86_64/easytier-core" -output "$app/Contents/MacOS/easytier-core"
chmod 755 "$app/Contents/MacOS/easytier-core"
minimum=$(/usr/libexec/PlistBuddy -c "Print :LSMinimumSystemVersion" "$app/Contents/Info.plist")
for arch in arm64 x86_64; do
  xcrun --sdk macosx swiftc -target "$arch-apple-macos$minimum" -swift-version 5 -O \
    "$root/controller/macos/DDRemote.swift" -o "$tmp/window-$arch" \
    -framework AppKit -framework AVFoundation -framework Vision -framework WebKit -framework LocalAuthentication -framework Security
done
lipo -create "$tmp/window-arm64" "$tmp/window-x86_64" -output "$app/Contents/MacOS/DDRemote"

cp "$root/design/ui.css" "$root/controller/core/shell/"; cp "$root/design/logo-controller.svg" "$root/controller/core/shell/logo.svg"
(cd "$root/controller/core" &&
  CGO_ENABLED=0 GOOS=darwin GOARCH=arm64 go build -trimpath -ldflags "-s -w" -o "$tmp/arm64" ./cmd/ddremote-core &&
  CGO_ENABLED=0 GOOS=darwin GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o "$tmp/amd64" ./cmd/ddremote-core)
lipo -create "$tmp/arm64" "$tmp/amd64" -output "$app/Contents/MacOS/ddremote-core"
identity=${DDREMOTE_MACOS_IDENTITY:--}
case "$identity" in
  -)
    codesign --force --sign - "$app/Contents/MacOS/easytier-core" >/dev/null
    codesign --force --sign - "$app/Contents/MacOS/ddremote-core" >/dev/null
    codesign --force --sign - --entitlements "$root/controller/macos/Camera.entitlements" "$app" >/dev/null
    ;;
  ybblab)
    : "${DDREMOTE_DESKTOP_SELF_SIGNED_CERT:?Set the ybblab signing certificate}"
    codesign --force --options runtime --timestamp=none --sign "$identity" "$app/Contents/MacOS/easytier-core"
    codesign --force --options runtime --timestamp=none --sign "$identity" "$app/Contents/MacOS/ddremote-core"
    codesign --force --options runtime --timestamp=none --sign "$identity" --entitlements "$root/controller/macos/Camera.entitlements" "$app"
    codesign --verify --deep --strict "$app"
    ;;
  "Developer ID Application:"*)
    codesign --force --options runtime --timestamp --sign "$identity" "$app/Contents/MacOS/easytier-core"
    codesign --force --options runtime --timestamp --sign "$identity" "$app/Contents/MacOS/ddremote-core"
    codesign --force --options runtime --timestamp --sign "$identity" --entitlements "$root/controller/macos/Camera.entitlements" "$app"
    codesign --verify --deep --strict "$app"
    ;;
  *) echo "Use a Developer ID Application signing identity" >&2; exit 1 ;;
esac
printf 'Built %s\n' "$app"
