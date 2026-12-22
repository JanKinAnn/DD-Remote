<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Changelog

[简体中文](../zh-CN/CHANGELOG.md) · English

All notable changes to DD-Remote are recorded here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and versions follow [Semantic Versioning](https://semver.org/).

## [0.3.9]

- **Merged upstream DD-Remote v0.3.3 fixes:**
  - Fixed cold-start crashes, lost pairings after reboot, access password setup or change failures, and Root / Shizuku engine launch issues on affected devices; the home screen now explains when Wireless debugging was turned off and links to Developer options.
  - Improved streaming smoothness and decoder recovery: raised the outbound video queue limit, checked allowed content before redrawing, and tightened decoder backlog handling plus touch coordinate validation across display size changes.
  - Android 14 and later now prefer a VirtualDevice display with a virtual touchscreen, improving locked-screen touch response.
  - Fixed blank screens caused by system proxies on the Windows controller and touch-screen PCs being misdetected as mobile layouts.
  - Added small-window / split-screen support to the Android controller (leaving fill-screen controller view while multi-window is active), and the bottom bar now shows the active route and latency.
  - Improved host LAN compatibility with VPN / Ethernet and virtual LANs; this fork keeps its `IP:port` + certificate-fingerprint pairing flow and its 5-second on-demand keyframe policy.
- Protocol-compatible; update both host and controller together.

## [0.3.8]

- **Collapsible, draggable floating ball:** the control bar in both portrait and landscape can collapse into a floating ball that can be dragged and remembers its position. Portrait shows the overlaying bottom bar by default with the system status bar hidden; in landscape the floating ball summons the bottom bar and system status bar over the picture. The collapse button no longer uses a bright background that made its icon hard to see.
- **Merged landscape and full-screen button:** the former "Restart in landscape" and "Full screen / Exit full screen" buttons are now one rotate button. In portrait it rotates to landscape, switches to the controller's landscape resolution, and restarts the current app; in landscape it restores portrait and the controller's portrait resolution.
- **Video stream quality and latency improvements:** the default frame-rate ceiling is now 30 fps, the Ultra preset uses 2/3 resolution at about 4 Mbps to reduce encode/decode load and spend more bits per frame, and the keyframe interval is 5 seconds with immediate on-demand keyframes to avoid periodic stalls. The WebRTC video send buffer limit drops from 512 KB to 128 KB and the data-channel retransmit lifetime is 400 ms. The controller prefers hardware decoding and resets a backlogged decoder while requesting a fresh keyframe. Quality recovery waits longer before stepping back up to avoid oscillation.
- Protocol-compatible; update both host and controller together.

## [0.3.7]

- **Controller landscape is now manual and fills the screen:** opening an app no longer rotates automatically. Portrait sessions hide the system status bar and match the remote resolution to the controller's portrait physical display, with the bottom bar overlaying the picture at a lower height.
- **New "Restart in landscape" and "Full screen" buttons in the bottom bar:** "Restart in landscape" first switches to the controller's landscape resolution and then restarts the current app so it can relayout for the larger screen. Landscape hides the status bar and bottom bar by default; a floating button in the bottom-right corner summons them over the picture without squeezing it, and a collapse button on the expanded bar hides them back into the floating button. In landscape the full-screen button becomes "Exit full screen", returning to portrait and the controller's portrait resolution.
- **Task manager:** tapping any blank area of the virtual desktop task manager now dismisses it, instead of requiring the close button in the top-right corner.
- Removed the "Rotate with apps" setting. Protocol-compatible; update both host and controller together.

## [0.3.6]

- **Fixed controller route misreporting:** the controller now records which transport actually reaches a LAN address. When a mobile-network connection goes through the EasyTier network, the device status and connection route show "EasyTier network" instead of "Same Wi‑Fi"; a successful direct LAN connection switches back to "Same Wi‑Fi". Current-device IP matching against the device list was also fixed.
- **Fixed the screen blinking loop and latency spikes after host screen-off:** removed the 0.3.5 zero-brightness foreground keep-alive activity and all heartbeat/screen-off relaunch logic. Only when the device has no secure lock screen, a controller connection performs a single wake → simulated swipe/key unlock of the non-secure keyguard → screen-off while keeping the session unlocked; the display is never woken again during that connection. Disconnecting restores the original keyguard setting and locks/turns the screen off; the next connection repeats the sequence. Devices with a secure lock screen password or biometrics are never woken or auto-unlocked and remain remotely usable.
- Kept the Wi-Fi low-latency/high-performance locks, Doze/standby bucket and Xiaomi allowlist tuning.
- Protocol-compatible; update both host and controller together.

## [0.3.5]

- **No system screen lock or biometric checks:** the host only verifies its own access password, and leftover screen-lock/biometric auth strings were removed. Devices without a screen lock password can turn on remote control, pair and connect normally.
- **Fixed Wi-Fi latency jumping from single digits to 100–200 ms after screen-off (especially on Xiaomi tablets/HyperOS):** while a controller is connected and the host screen is off, a black, zero-brightness foreground activity above the keyguard keeps the system interactive and the app in the foreground, so Android 14/15 no longer invalidates the low-latency Wi-Fi lock after screen-off. Touching the black screen dismisses it; disconnecting all controllers also dismisses it automatically. It never asks for or uses a screen lock password or fingerprint, and never forces the screen to lock. At engine startup the app also requests Doze/standby active-bucket exemptions and, on Xiaomi HyperOS, low-latency network, network-priority and memory-freeze allowlist entries where supported.
- **Performance and smoothness fixes:** cached reflection objects for system task queries and removed duplicate per-frame allowed-content checks, cutting binder calls on render and encode threads; moved control messages to a dedicated priority lane instead of queueing them behind video; cached empty allowlist results and reduced per-frame set comparisons; coalesced controller touch moves to one per animation frame and enlarged the host input queue with logging when an input must be dropped.
- Protocol-compatible; update both host and controller together.

## [0.3.4]

- **Automatic landscape reworked:** automatic mode now sizes the remote display to the controller's available area so the picture fills it. Android controllers only rotate the UI and picture and no longer enter immersive full screen or hide the system status bar and bottom control bar; desktop controllers also fill the available area.
- **Settings UI reworked:** the host's EasyTier entry moved into the Connection & access group, and network settings now use the same cards and inputs as the access-password page, with the secret hidden by default and a show/hide toggle. The controller's EasyTier settings moved to its own Network group with consistent inputs, button and status styling.
- **Fixed frozen picture, unresponsive Home and LAN latency spikes after screen lock:** the host now declares Wi-Fi low-latency/high-performance lock permissions and keeps those locks held across screen-off transitions, preventing Wi-Fi power-save latency spikes. The virtual display wake lock no longer expires after 10 minutes and is renewed on each health check with automatic wake recovery. Home reuses the existing home task instead of blocking on a launch command, and the automatic back-to-home fallback waits longer so slow-loading pages are not misread as an unresponsive Back.
- **Automatic connection by default:** turning remote control on now enables LAN access by default; LAN direct is tried first, with automatic fallback to EasyTier or configured cross-network methods.
- The lock-screen issue is fixed through the Wi-Fi and virtual-display keep-alive root causes rather than storing or typing the system lock-screen password (secure keyguards cannot stay unlocked while the screen is off, and behavior varies by vendor).

When upgrading from 0.3.3, update both the host and controller apps. The host requires Android 13 or later and supports 64-bit `arm64-v8a` and `x86_64`. Self-signed Windows and macOS installers may trigger system warnings, and the macOS installer has not been notarized by Apple.

## [0.3.3]

- **New pairing flow:** The 6-digit pairing code is removed. The host pairing page shows its actual `IP:port` and a QR code valid for 5 minutes. The controller scans the code or enters the IP and port manually, verifies the complete TLS certificate fingerprint, and enters the host access password once; after pairing, connections no longer ask for the password. A setting allows password-free pairing inside a trusted environment.
- **Default port and automatic fallback:** The LAN remote port defaults to 47820 and automatically switches to a free port when occupied, with the pairing page, QR code and LAN discovery updated accordingly. Update both ends together.
- **Automatic landscape:** Entering a landscape app adjusts the remote aspect ratio automatically. Android controllers enter immersive full-screen landscape (hiding system bars and toolbars), while desktop controllers only adjust the aspect ratio and keep manual fixed resolution controls.
- **EasyTier networking (no TUN):** Both controller and host bundle EasyTier (automatic multi-threading, KCP proxy, QUIC proxy and private mode) with user-configured network name, secret and nodes (default port 11010). LAN direct is always tried first, then EasyTier, then the existing routed path; either side may run EasyTier alone. The network secret is stored encrypted and never logged or passed on the command line.
- **System lock-screen/biometric verification removed:** Remote unlock no longer uses the system lock-screen password, fingerprint or face recognition.
- The iOS package is removed; this release does not provide an iOS/iPadOS build.

When upgrading from 0.3.2, update both the host and controller apps (the port and pairing flow changed). The host requires Android 13 or later and supports 64-bit `arm64-v8a` and `x86_64`. Self-signed Windows and macOS installers may trigger system warnings, and the macOS installer has not been notarized by Apple.

## [0.3.2]

- Improved reachability while locked or in Doze sleep: the Android host stays reachable across idle periods and recovers video cleanly when woken.
- Fixed cases where the remote view stayed on the virtual desktop or went black after opening an app; closing an app from Task Manager now also force-stops it on the host.
- Hardened security boundaries: restricted forwarded key events to safe typing and editing keys, isolated the Network ADB keypair from Wireless debugging, enforced strict proxy response header checks, and strengthened Wi-Fi reattach verification.
- Improved cross-platform and device compatibility: fixed Unpair confirmation across all controllers, custom wallpaper picking on Android and macOS, high-refresh/foldable/tablet H.264 encoding and software-decode fallback, older WebView layouts, and audio resume after reconnect.

When upgrading from 0.3.1, update both the host and controller apps. The iPhone and iPad package requires self-signing. Self-signed Windows and macOS installers may trigger system warnings, and the macOS installer has not been notarized by Apple.

## [0.3.1]

- Paired devices show more accurate online status. The controller verifies the device and checks for a working route before connecting.
- The controller tries to recover automatically when video is missing, frozen, or unexpectedly black.
- Improved remote Pinyin input, text selection, and cursor movement. Tap a remote text field to open the iPhone or iPad keyboard.

When upgrading from 0.3.0, update both the Android host and the controller. The iPhone and iPad package requires self-signing. The self-signed Windows and macOS installers may trigger system warnings. The macOS installer has not been notarized by Apple.

## [0.3.0]

- **Automatic online status for paired devices.** The controller checks when you open it, return to it, or regain network access. Each device updates as soon as it responds. You can select Connect while the check is in progress.
- **Faster first picture and automatic recovery after network changes.** The app prefers a direct connection when both devices are on the same Wi‑Fi network. After a switch between Wi‑Fi and mobile data, it keeps a working direct connection or tries to re-establish it within the current session. Tailcat reconnects sooner after detecting a network change, and the iPhone controller now detects network changes as they happen.
- **Smoother video and more responsive touch on weak connections.** The controller lowers the frame rate and bitrate during repeated latency spikes and raises them gradually as the connection stabilizes. If video stalls, it can switch to a fallback while touch continues over a working direct connection.
- **Type directly into Android apps.** Remote input supports live Pinyin composition, emoji, and pasting long text. The host restores your usual keyboard when the session ends. Touch responds sooner when opening apps, and failures show a clearer reason.
- **Clearer pairing, connection status, and access password verification.** Both devices show the signed-in Tailscale account and network. The host indicates when it is waiting for approval or reconnecting. You can switch to screen lock verification if the system prompt does not appear. Fixed a premature disconnect when access password verification took too long.

When upgrading from 0.2.2, update both the host and the controller. The host requires Android 13 or later and supports 64-bit `arm64-v8a` and `x86_64` devices. The iPhone and iPad package requires self-signing. Self-signed Windows and macOS installers may trigger system warnings. The macOS installer has not been notarized by Apple.

## [0.2.2] - 2026-12-09

- More reliable connections: the controller reconnects after the Android device idles, sleeps, or reopens DD-Remote.
- If the host loses access, the controller asks you to re-authorize, and the picture returns once you do.
- Fixed the controller layout breaking on some Windows computers.
- Offline devices can still be tried, with tips when the connection fails.
- Remote turns on when host setup finishes. Update the host and controller together.

## [0.2.1] - 2026-12-08

- The controller shows a device online after the host confirms the existing pairing. After clearing the host app's data, the old pairing shows as offline. Pair again to resume access.
- Improved recovery after locking, unlocking, and switching networks. Reconnecting resynchronizes the virtual desktop, and failed or timed-out app launches show a message. Improved video recovery on foldable devices.
- Fixed video, audio, and input issues across controller platforms. Windows, macOS, and Linux show core startup errors. Windows can use a specified writable data directory.
- The Windows and macOS controllers can open the official releases page for a manual update if publisher verification fails. Both packages retain the ybblab self-signed certificate, which may trigger system warnings. The macOS package has not been notarized by Apple.
- Update the host and controller together. The Android host APK supports `arm64-v8a` and `x86_64`. Devices that can only run 32-bit apps should stay on `0.2.0`. The iPhone and iPad package requires self-signing.

## [0.2.0]

- Added Tailcat for remote access across networks without signing in. Scan a QR code or paste a one-time invitation, then have the Android device owner verify and approve the pairing.
- Simplified Add device and first-time setup on the Android host. The Mac controller can scan with the system camera or read QR codes from screenshots and photos.
- Improved video quality adjustment on Tailcat relays and recovery from frozen frames. Fixed an issue that could make the virtual display unresponsive after the Android host locked.

## [0.1.0] - 2026-12-05

The first public release of DD-Remote. Install Host on the Android 13+ phone you want to control and
Controller on the device you use to control it. The iPhone and iPad package requires self-signing.

### Added
- Over Tailscale the phone lets through only devices signed in as the same user. Other members of a shared
  tailnet, nodes shared in from another tailnet and tagged nodes are turned away before reaching the app, and the
  attempt shows in the log and as a security alert.
- Check for stable GitHub Releases from Settings › About on the Android host and every controller, with localized
  release notes, download progress and a verified package for the current platform.
- Controllers for Windows, Linux, Android and iOS beside macOS, all running one core and showing the same pages:
  the core (Tailscale, phone tunnels, sealed state, the app's own pages) runs as a program next to the desktop
  windows and is linked in as a library on Android and iOS; each platform adds only a thin window (WebView2,
  WebKitGTK, Android WebView, WKWebView). Windows Hello, the Android screen lock and Face ID unlock the page's
  lock; system Back works on Android. Release files for the Windows, Linux and Android controllers.
- Controllers are named `dd-remote-ctl-<platform>-<name>` on the tailnet, so phones and controllers never mix in
  the phone list; a Mac controller signed in before takes the new name when it starts.
- Owner protection on the phone: remote only runs while its notifications can be shown. Turning off DD-Remote's
  notifications, or its session, security or privacy channel, stops remote at once and logs why; the session
  notification comes back if swiped away and still shows on a lock screen that hides notification content.
- A notification and a log entry each time an app on the virtual screen uses the camera, microphone or location,
  live while the use lasts (with Close app and Stop remote) and then kept as a record of how long it lasted.
- Security and activity notifications stand on their own, fully expanded and time-stamped, instead of being folded
  into one bundle.
- The connection log, the list of paired devices and the Wireless debugging key are encrypted at rest with
  AES-256-GCM under keys held in Android Keystore (TEE or StrongBox); earlier unencrypted copies are erased.
- The embedded Tailscale state (node and machine keys, login) is encrypted at rest on the phone (Android
  Keystore) and on the desktop (macOS Keychain, Windows DPAPI, Linux Secret Service), and so are the desktop's
  pairing tokens. Earlier clear copies are erased, so the phone and the desktop sign in to Tailscale and pair once
  more after updating.
- The embedded Tailscale nodes no longer upload logs to Tailscale's log server.
- Android host: use the phone's apps from other devices on a separate virtual screen while the phone stays
  locked; a home screen of its own with search and pages of apps; choose which apps controllers may open.
- Four ways to get the shell identity the engine needs: wireless debugging, network debugging, Shizuku and Root.
- A guided setup on the phone, and a home page with the session's running time, connected controllers and
  their routes.
- Pairing with a single-use code or QR code; each controller can be removed at any time.
- Built-in Tailscale on the phone and in the desktop app: sign in once and reach the phone from anywhere,
  with no Tailscale app and no server of ours.
- The fastest route by itself: the same Wi-Fi directly, WebRTC point to point, or Tailscale; reconnects by
  itself when the network changes.
- macOS controller: a phone list, a window that takes the phone's shape, switching between phones, and clear
  connecting, retrying and error states.
- Controller page: multi-touch, trackpad scrolling and pinch, edge swipes, a keyboard line for any input method
  including Chinese, picture quality presets, screen size and orientation, and live latency, frame rate and
  bitrate.
- Portrait keeps the phone's own sizes; landscape switches to common tablet sizes so apps use their large-screen
  layouts.
- Virtual desktop wallpapers: four quiet presets (Morning mist, Terracotta, Pine shade, Night reading) that keep
  text on an even ground, plus up to six of your own pictures, sent from the controller.
- A one-time note explaining the virtual desktop, with Got it and Don't show again.
- Network changes restart the WebRTC path in place instead of starting over, and the route shows whether it is
  the local network or a direct Internet path.
- Devices are named "Name (Model)" on both ends, such as "Y (MacBook Air)"; the desktop app's home card shows this
  computer and small phones in each Android device's wallpaper instead of Tailscale host names.
- Clear all in Task manager closes the panel at once.
- A sign-in style access password page that names the device being opened; the desktop app's home card offers
  the Android device to continue with, and its settings open with this computer.
- The settings card shows one status, such as "Connected · Stable", and the live route; All Android devices moves
  under it, and the bar's switch button becomes Lock (the access password again, or Touch ID / the login password
  in the desktop app).
- The controller draws the virtual desktop itself while the Android device shows it, so it stays sharp at any
  network quality and uses no video bandwidth; installing, removing or updating an app refreshes the list.
- The drawn desktop has an Icons or List layout (Settings › Virtual desktop): List files apps A to Z (Chinese names
  by pinyin initial) in glass rows with an index; Icons shows a "More apps" hint when apps continue below.
