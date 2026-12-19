#!/bin/sh
# SPDX-FileCopyrightText: 2026 ybblab
# SPDX-License-Identifier: Apache-2.0
#
# Builds the bundled EasyTier core (LGPL-3.0, upstream https://github.com/EasyTier/EasyTier) for Android.
# The same executable is installed as libeasytier.so in both the host and controller APKs (arm64-v8a and x86_64)
# and is started as a normal child process without TUN. Run before Gradle on Linux or macOS with the Android NDK
# and Rust installed. Outputs are cached by version; set EASYTIER_FORCE=1 to rebuild.
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
version=2.6.4
commit=8428a89d2dabc94c97d370ec607c6ca142473626
source_dir="$root/build/cache/easytier/EasyTier-$version"
cache="$root/build/cache/easytier/out-$version"
ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/28.2.13676358}}
which=${1:-all}
case "$which" in all|arm64|x86_64) ;; *) echo "usage: $0 [all|arm64|x86_64]" >&2; exit 2 ;; esac

# Prefer the caller's rustup/cargo installation.
for d in "$HOME/.cargo/bin" /usr/local/bin /usr/bin /bin; do
  case ":$PATH:" in *":$d:"*) ;; *) PATH="$PATH:$d" ;; esac
done
export PATH

prebuilt="$ndk/toolchains/llvm/prebuilt"
host_tag=""
case "$(uname -s)-$(uname -m)" in
  Darwin-arm64) candidates="darwin-arm64 darwin-x86_64" ;;
  Darwin-x86_64) candidates="darwin-x86_64 darwin-arm64" ;;
  Linux-x86_64) candidates="linux-x86_64" ;;
  *) candidates="" ;;
esac
for candidate in $candidates; do
  if [ -x "$prebuilt/$candidate/bin/clang" ]; then host_tag=$candidate; break; fi
done
test -n "$host_tag" || { echo "Android NDK LLVM toolchain not found under $prebuilt for $(uname -s)-$(uname -m)" >&2; exit 1; }
toolchain="$prebuilt/$host_tag"
test -d "$toolchain/bin" || { echo "Android NDK not found at $ndk" >&2; exit 1; }
clang_dir=$(ls "$toolchain/lib/clang" | sort | tail -1)
git_hash=8428a89d2dabc94c97d370ec607c6ca142473626

if [ ! -f "$source_dir/Cargo.toml" ]; then
  mkdir -p "$(dirname "$source_dir")"
  git clone --depth 1 --branch "v$version" https://github.com/EasyTier/EasyTier.git "$source_dir"
fi
test "$(git -C "$source_dir" rev-parse HEAD)" = "$commit" || { echo "EasyTier source is not at v$version ($commit)" >&2; exit 1; }
test "$git_hash" = "$commit"

if ! command -v protoc >/dev/null 2>&1; then
  protoc_dir="$root/build/cache/easytier/protoc-29.3"
  if [ ! -x "$protoc_dir/bin/protoc" ]; then
    mkdir -p "$protoc_dir"
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    curl -fsSL -o "$tmp/protoc.zip" https://github.com/protocolbuffers/protobuf/releases/download/v29.3/protoc-29.3-linux-x86_64.zip
    echo "3e866620c5be27664f3d2fa2d656b5f3e09b5152b42f1bedbf427b333e90021a  $tmp/protoc.zip" | sha256sum -c -
    unzip -oq "$tmp/protoc.zip" -d "$protoc_dir"
  fi
  PROTOC="$protoc_dir/bin/protoc"; export PROTOC
fi

build_one() {
  abi=$1 target=$2 api=$3
  out="$cache/$abi/libeasytier.so"
  if [ -s "$out" ] && [ "${EASYTIER_FORCE:-0}" != 1 ]; then
    echo "EasyTier $abi is cached"
    return
  fi
  case "$target" in aarch64-linux-android) upper=AARCH64_LINUX_ANDROID; cc=aarch64-linux-android${api}-clang ;; x86_64-linux-android) upper=X86_64_LINUX_ANDROID; cc=x86_64-linux-android${api}-clang ;; *) echo "bad target" >&2; exit 2 ;; esac
  echo "Building EasyTier $version for $target (API $api)"
  (
    cd "$source_dir"
    env \
      "CC_$target=$toolchain/bin/$cc" \
      "AR_$target=$toolchain/bin/llvm-ar" \
      "CARGO_TARGET_${upper}_LINKER=$toolchain/bin/$cc" \
      KCP_SYS_EXTRA_HEADER_PATH="$toolchain/lib/clang/$clang_dir/include" \
      LIBCLANG_PATH="$toolchain/lib" \
      BINDGEN_EXTRA_CLANG_ARGS="--target=$target$api --sysroot=$toolchain/sysroot -I$toolchain/lib/clang/$clang_dir/include" \
      RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
      CARGO_NET_GIT_FETCH_WITH_CLI=true \
      cargo build --release --locked --target "$target" --package easytier --bin easytier-core
    mkdir -p "$cache/$abi"
    cp "target/$target/release/easytier-core" "$out.tmp"
    "$toolchain/bin/llvm-strip" --strip-unneeded "$out.tmp" 2>/dev/null || true
    chmod 755 "$out.tmp"
    mv "$out.tmp" "$out"
  )
  # Basic checks: Android ELF executable, executable bit, 16 KB segment alignment.
  "$toolchain/bin/llvm-readelf" -h "$out" | grep -Eq 'Type:.*(EXEC|DYN)' || { echo "$abi is not an ELF executable" >&2; exit 1; }
  if "$toolchain/bin/llvm-readelf" -l "$out" | awk '/LOAD/ {print $NF}' | grep -qv '^0x4000$'; then
    echo "EasyTier $abi is not aligned to 16 KB" >&2; exit 1
  fi
}

if [ "$which" = all ] || [ "$which" = arm64 ]; then build_one arm64-v8a aarch64-linux-android 26; fi
if [ "$which" = all ] || [ "$which" = x86_64 ]; then build_one x86_64 x86_64-linux-android 26; fi

for abi in arm64-v8a x86_64; do
  [ -s "$cache/$abi/libeasytier.so" ] || continue
  mkdir -p "$root/host/android/app/src/main/jniLibs/$abi" "$root/controller/android/app/src/main/jniLibs/$abi"
  cp "$cache/$abi/libeasytier.so" "$root/host/android/app/src/main/jniLibs/$abi/libeasytier.so"
  cp "$cache/$abi/libeasytier.so" "$root/controller/android/app/src/main/jniLibs/$abi/libeasytier.so"
done
echo "EasyTier Android libraries ready"