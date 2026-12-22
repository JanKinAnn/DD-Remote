<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Transport and remote use

[简体中文概览](../zh-CN/remote.md) · [Back to README](../../README.md)

## Host and controllers

The Android host runs its engine as Android shell and opens allowed apps on a separate virtual
display. The physical screen can stay locked. Wireless debugging, network debugging, Shizuku
and Root are ways to start the same engine. The Root path switches to shell at startup.

The host requires Android 13 or later. Text typed on the controller reaches the phone's cursor through
DD-Remote's own keyboard: text still being composed, such as pinyin, shows in the phone's field as it
changes, and finished Chinese, English, emoji and pasted long text are written in order, as if typed on
the phone. The engine switches to this keyboard when a remote session starts and switches back to the
owner's keyboard when it ends, or as soon as the owner types on the phone's own screen.

The owner starts and stops remote access from the Android app and can see the active session
through its notification. Controllers share one core and one set of pages across platforms.

![Android engine, virtual display and controller](../../assets/images/how-it-works.en.svg)

## Pairing and network paths

- **Local network.** Enable local access on the Android host. On the same Wi-Fi, open the host's
  pairing page to show a 5-minute `IP:port` and QR code. Scan it or enter the IP and port manually,
  verify the full TLS certificate fingerprint, and enter the host access password once. Later
  connections need no password. The default port is 47820 and switches automatically if occupied.
- **Tailcat.** In Add device on Android, choose No sign-in and create a one-time invitation.
  Scan or paste it on the controller. Compare the short verification code on both devices and
  approve the request on Android. The controller can connect across networks without signing in.
  A public relay carries encrypted traffic when a direct connection is unavailable.
- **Tailscale account.** Sign in to the same account on both devices through the built-in client.
  The Android host admits devices owned by that account. Shared-in, tagged and other users'
  nodes are refused. Complete pairing by verifying the full host key fingerprint and entering the
  host access password if needed. A host setting allows password-free pairing in a trusted environment.

The controller can recover after a network switch. **All three connection methods share the same pairing trust**: controllers pin the Android host's TLS public key and pairing token rather than a single route, so once paired, Local network, Tailcat, and Tailscale reuse the same trust and access password. Connections automatically prefer Local network → direct WebRTC P2P → Tailcat / Tailscale encrypted relay. Direct and relayed paths may differ in latency and throughput.

![Local, direct and relayed connections](../../assets/images/network-paths.en.svg)

## Access and privacy

Pairing is revocable and remote control requires the host's access password. A second
controller needs to confirm takeover before it can replace the active controller. The host
requires notifications while remote access is active and alerts the owner when a remote app
uses the camera, microphone or location.

The owner selects apps that can be launched remotely. Android may restrict capture of protected
content or playback, and app-to-app navigation follows the system's rules. Audio is scoped to
eligible app playback on the virtual display. The controller does not receive phone notifications
or a microphone stream from the phone.

Connection records stay on the Android device and can be exported by its owner. The apps
protect pairing and network state at rest. See [Security](../../SECURITY.md) for trust
boundaries, implementation references and vulnerability reporting.
