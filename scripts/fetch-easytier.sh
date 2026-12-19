#!/bin/sh
# SPDX-FileCopyrightText: 2026 ybblab
# SPDX-License-Identifier: Apache-2.0
#
# Downloads a pinned EasyTier (LGPL-3.0) official desktop release and extracts easytier-core into a staging directory.
# Usage: scripts/fetch-easytier.sh <windows-x86_64|linux-x86_64|linux-aarch64|macos-arm64|macos-x86_64> <dest-dir>
# For macOS universal bundles, build-macos.sh calls this twice (arm64 and x86_64) and merges the two binaries with lipo.
set -eu
version=2.6.4
platform=${1:?usage: fetch-easytier.sh <platform> <dest-dir>}
dest=${2:?usage: fetch-easytier.sh <platform> <dest-dir>}
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cache="$root/build/cache/easytier"
mkdir -p "$cache" "$dest"

case "$platform" in
  windows-x86_64)
    asset=easytier-windows-x86_64-v$version.zip
    dir=easytier-windows-x86_64
    sum=27af91e270e554709b048bd32327fefd2dfce5062ae1e8701af7550c6f525f84
    binary=easytier-core.exe ;;
  linux-x86_64)
    asset=easytier-linux-x86_64-v$version.zip
    dir=easytier-linux-x86_64
    sum=61b659eaedba658fa66fe47d17e1426cdd77e5d02fa15fed447bb4357c09dfd6
    binary=easytier-core ;;
  linux-aarch64)
    asset=easytier-linux-aarch64-v$version.zip
    dir=easytier-linux-aarch64
    sum=f533ec25a7ea714e09f645615012200278058525795cc3bb690ff011aec1a70f
    binary=easytier-core ;;
  macos-arm64)
    asset=easytier-macos-aarch64-v$version.zip
    dir=easytier-macos-aarch64
    sum=4be1882d1aa36d31c1d6ba0596f2cf8a097e371f8da124212324b2e0f8df7e4b
    binary=easytier-core ;;
  macos-x86_64)
    asset=easytier-macos-x86_64-v$version.zip
    dir=easytier-macos-x86_64
    sum=89fc28a6e6995259d76ce3f11775220e8a21c760e94df91a6a9db30a69b6982e
    binary=easytier-core ;;
  *) echo "usage: $0 <windows-x86_64|linux-x86_64|linux-aarch64|macos-arm64|macos-x86_64> <dest-dir>" >&2; exit 2 ;;
esac

archive="$cache/$asset"
if [ ! -f "$archive" ]; then
  curl -fsSL -o "$archive.tmp" "https://github.com/EasyTier/EasyTier/releases/download/v$version/$asset"
  mv "$archive.tmp" "$archive"
fi
if command -v shasum >/dev/null 2>&1; then
  echo "$sum  $archive" | shasum -a 256 -c - >/dev/null
else
  echo "$sum  $archive" | sha256sum -c - >/dev/null
fi
rm -f "$dest/$binary"
unzip -jo "$archive" "$dir/$binary" -d "$dest" >/dev/null
chmod 755 "$dest/$binary"
test -s "$dest/$binary"