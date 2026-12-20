<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

<div align="center">

<img src="../../design/logo-mark.svg" alt="DD-Remote" width="84" />

# DD-Remote

Use the apps on your Android phone from a computer, tablet, or another phone, wherever you are.<br />
No root required · Leaves your VPN slot free · No server to set up

[Download 0.3.5](https://github.com/JanKinAnn/DD-Remote/releases) · [Website](https://dd-remote.ybblab.com)

[![License](https://img.shields.io/badge/license-Apache--2.0-2563EB?style=flat-square)](../../LICENSE)
![Host](https://img.shields.io/badge/host-Android_13%2B-22A06B?style=flat-square)
![Controller](https://img.shields.io/badge/controller-macOS_%C2%B7_Windows_%C2%B7_Linux_%C2%B7_Android-16181D?style=flat-square)

[简体中文](../../README.md) · **English** · [日本語](README.ja.md) · [한국어](README.ko.md) · [Español](README.es.md) · [Deutsch](README.de.md) · [Français](README.fr.md) · [हिन्दी](README.hi.md) · [Bahasa Indonesia](README.id.md) · [Português (Brasil)](README.pt-BR.md) · [Русский](README.ru.md)

<br />

<img src="../../assets/images/host-home.zh.png" width="250" alt="Android Host" />&nbsp;&nbsp;&nbsp;&nbsp;<img src="../../assets/images/controller-home.zh.png" width="250" alt="Virtual desktop in the Controller" />

</div>

## Features

- **Remote access with the phone locked.** Apps run on an isolated virtual display while the physical screen stays dark and media audio stays off the phone’s speakers.
- **No root required.** Choose wireless debugging, network debugging, Shizuku, or root.
- **Only the apps you allow.** Apps you leave unselected are neither streamed nor available for remote input.
- **Direct connections when available.** Connect over the same Wi-Fi network or peer to peer over the internet with WebRTC, with an encrypted relay as a fallback.
- **No server to set up.** Tailscale is built in, so there’s no separate app to install. Your VPN slot stays free, and you don’t need a DD-Remote account.
- **One interface across four platforms.** The Controller uses the same interface on macOS, Windows, Linux, and Android (0.3.5 has no iOS build).
- **Automatic landscape and EasyTier networking.** Landscape apps adjust the remote aspect ratio automatically to fill the screen (Android controllers do not enter immersive full screen). Both ends bundle no-TUN EasyTier and fall back to it after LAN direct fails.

## How it works

<p align="center"><img src="../../assets/images/how-it-works.zh.svg" width="880" alt="Input and video paths between the Controller and Android Host" /></p>

<p align="center"><img src="../../assets/images/network-paths.zh.svg" width="880" alt="Three network paths, from same-Wi-Fi and peer-to-peer connections to an encrypted relay" /></p>

The Host runs the engine as Android’s shell user. The engine creates a virtual display, uses hardware video encoding, and injects input. Tailscale helps the devices find each other, and the video stream is encrypted between them. See the [architecture guide](../en/remote.md).

## Security

- Pairing verifies the full TLS certificate fingerprint: the host pairing page shows its actual `IP:port` and a QR code valid for 5 minutes; scan it or enter the IP and port manually, then enter the host access password once.
- The access password is only used for first-time pairing; later connections need no password. A setting on the host allows password-free pairing in a trusted environment (off by default).
- A persistent notification on the phone lets you disconnect with one tap. Dismissing it stops remote access.
- Connection and sensitive permission logs are encrypted on the phone and cannot be edited or deleted.

Report vulnerabilities privately as described in [SECURITY.md](../../SECURITY.md).

## Getting started

1. Download 0.3.5 from [Releases](https://github.com/JanKinAnn/DD-Remote/releases). Install `Host` on the phone (Android 13+) and `Controller` on the device you’ll use to control it. Android APKs support 64-bit `arm64-v8a` and `x86_64`.
2. The host uses remote port 47820 by default (it switches automatically if occupied); update both ends together. 0.3.5 does not provide an iOS/iPadOS package.

## Building from source

```sh
scripts/build-tsnet.sh                                    # Tailscale
host/android/gradlew -p host/android :app:assembleDebug   # Android Host
scripts/build-macos.sh                                    # macOS Controller
```

See the [build guide](../en/build.md) for other platforms and tests.

| Directory | Contents |
| --- | --- |
| `host/android/` | Host app, engine, virtual desktop, and embedded Tailscale |
| `controller/web/` | Control page shared by all Controllers |
| `controller/core/` | Shared Go core |
| `controller/*/` | Platform-specific window shells |
| `design/` | Brand assets and shared styles |

## Contributing

Issues and pull requests are welcome. Read the [contribution guide](../../CONTRIBUTING.md) before getting started. See the [changelog](../en/CHANGELOG.md) for version history.

## License

[Apache-2.0](../../LICENSE) · [Third-party notices](../../NOTICE)

Tailscale is a trademark of Tailscale Inc. This project is unaffiliated with Tailscale Inc.
