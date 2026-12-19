#!/bin/sh
# SPDX-FileCopyrightText: 2026 ybblab
# SPDX-License-Identifier: Apache-2.0
#
# Builds the Windows controller into build/windows/DD-Remote/: a small C# window (WebView2) around the shared Go
# core, as on macOS. DD-Remote.exe is self-contained (no .NET to install); ddremote-core.exe sits next to it.
# Runs on Windows, macOS or Linux; needs Go and the .NET 10 SDK (set DOTNET to its dotnet if it is not on PATH).
# The app needs the Microsoft Edge WebView2 Runtime, which Windows 11 and current Windows 10 already have.
# scripts/dist.sh packages it for release.
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
version=$(tr -d '[:space:]' < "$root/VERSION")
dotnet=${DOTNET:-dotnet}
arch=${1:-x64}
case "$arch" in x64) goarch=amd64 ;; arm64) goarch=arm64 ;; *) echo "usage: $0 [x64|arm64]" >&2; exit 2 ;; esac
out="$root/build/windows/DD-Remote"
publish="$root/build/windows/publish-$arch"
rm -rf "$out" "$publish"
mkdir -p "$out/licenses"

cp "$root/design/ui.css" "$root/controller/core/shell/"; cp "$root/design/logo-controller.svg" "$root/controller/core/shell/logo.svg"
(cd "$root/controller/core" &&
  CGO_ENABLED=0 GOOS=windows GOARCH=$goarch go build -trimpath -ldflags "-s -w -H windowsgui" -o "$out/ddremote-core.exe" ./cmd/ddremote-core)

DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1 "$dotnet" publish "$root/controller/windows/DDRemote.csproj" \
  -c Release -r "win-$arch" --self-contained -nologo -v quiet \
  -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true \
  -p:DebugType=none -p:Version="${version%%-*}" -p:InformationalVersion="$version" \
  -p:IncludeSourceRevisionInInformationalVersion=false -o "$publish"
cp "$publish/DD-Remote.exe" "$out/"

"$root/scripts/fetch-easytier.sh" windows-x86_64 "$out"
"$root/scripts/sign-windows.sh" "$out/DD-Remote.exe"
"$root/scripts/sign-windows.sh" "$out/ddremote-core.exe"
"$root/scripts/sign-windows.sh" "$out/easytier-core.exe"

# Licences for what the app ships: ours, the core's Go modules, the .NET runtime and the WebView2 SDK.
cp "$root/LICENSE" "$root/NOTICE" "$root/controller/core/THIRD_PARTY_LICENSES.txt" "$root/LICENSES/EasyTier-LICENSE.txt" "$root/LICENSES/EasyTier-NOTICE.txt" "$out/licenses/"
nuget=${NUGET_PACKAGES:-$HOME/.nuget/packages}
first() { for f in "$@"; do [ -f "$f" ] && { printf '%s\n' "$f"; return; }; done; echo "missing licence: $1" >&2; exit 1; }
cp "$(first "$nuget"/microsoft.netcore.app.runtime.win-$arch/*/LICENSE.TXT)" "$out/licenses/dotnet-runtime-LICENSE.txt"
cp "$(first "$nuget"/microsoft.netcore.app.runtime.win-$arch/*/THIRD-PARTY-NOTICES.TXT)" "$out/licenses/dotnet-runtime-THIRD-PARTY-NOTICES.txt"
cp "$(first "$nuget"/microsoft.windowsdesktop.app.runtime.win-$arch/*/LICENSE)" "$out/licenses/windows-desktop-runtime-LICENSE.txt"
cp "$(first "$nuget"/microsoft.web.webview2/*/LICENSE.txt)" "$out/licenses/WebView2-SDK-LICENSE.txt"
printf 'Built %s\n' "$out"
