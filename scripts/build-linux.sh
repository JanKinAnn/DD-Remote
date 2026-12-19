#!/bin/sh
# SPDX-FileCopyrightText: 2026 ybblab
# SPDX-License-Identifier: Apache-2.0
#
# Builds the Linux controller into build/linux/DD-Remote/: a small GTK window (WebKitGTK) around the shared Go core,
# as on macOS and Windows, with install.sh to add it to the user's applications menu. Runs on Linux; needs a C
# compiler, pkg-config, Go, and the GTK 3 and WebKitGTK 4.1 development files
# (Debian/Ubuntu: apt install build-essential pkg-config libgtk-3-dev libwebkit2gtk-4.1-dev).
# scripts/dist.sh packages it for release.
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
version=$(tr -d '[:space:]' < "$root/VERSION")
out="$root/build/linux/DD-Remote"
case "$(uname -m)" in x86_64|amd64) goarch=amd64 ;; aarch64|arm64) goarch=arm64 ;; *) echo "unsupported machine" >&2; exit 2 ;; esac
rm -rf "$out"
mkdir -p "$out/licenses"

cc -O2 -Wall -Wno-deprecated-declarations -fstack-protector-strong -D_FORTIFY_SOURCE=2 -fPIE -pie \
  -Wl,-z,relro,-z,now -DDD_VERSION="\"$version\"" "$root/controller/linux/ddremote.c" \
  $(pkg-config --cflags --libs gtk+-3.0 webkit2gtk-4.1) -lm -o "$out/dd-remote"
strip "$out/dd-remote"

cp "$root/design/ui.css" "$root/controller/core/shell/"; cp "$root/design/logo-controller.svg" "$root/controller/core/shell/logo.svg"
(cd "$root/controller/core" &&
  CGO_ENABLED=0 GOOS=linux GOARCH=$goarch go build -trimpath -ldflags "-s -w" -o "$out/ddremote-core" ./cmd/ddremote-core)

case "$goarch" in amd64) et_arch=x86_64 ;; arm64) et_arch=aarch64 ;; esac
"$root/scripts/fetch-easytier.sh" "linux-$et_arch" "$out"
cp "$root/controller/linux/install.sh" "$root/controller/linux/com.ybblab.ddremote.controller.desktop" "$out/"
cp "$root/design/logo-controller.svg" "$out/com.ybblab.ddremote.controller.svg"
cp "$root/LICENSE" "$root/NOTICE" "$root/controller/core/THIRD_PARTY_LICENSES.txt" "$root/LICENSES/EasyTier-LICENSE.txt" "$root/LICENSES/EasyTier-NOTICE.txt" "$out/licenses/"
printf 'Built %s\n' "$out"
