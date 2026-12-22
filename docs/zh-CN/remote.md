<!-- SPDX-FileCopyrightText: 2026 ybblab -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# DD远程的架构与使用边界

[English transport and remote-use guide](../en/remote.md) · [返回 README](../../README.md)

## 被控端与控制端

Android 被控端以 Android shell 身份运行引擎，在独立虚拟屏幕创建桌面和启动允许的应用。手机实体屏幕可以保持锁定。控制端接收画面及符合系统条件的音频，并把触控、按键等输入送回虚拟屏幕。

被控端需要 Android 13 或更高版本。控制端打出的文字经 DD远程 自带的键盘送到手机光标处：拼音等输入过程中的候选会实时显示在手机输入框里，确定后的中文、英文、表情和粘贴的长文本逐段写入，就像在手机上直接打字。远程会话开始时引擎自动切换到这个键盘，会话结束后换回机主原来的键盘；机主在手机实体屏幕上打字时，也会立即换回原来的键盘。

引擎支持无线调试、网络调试、Shizuku 和 Root 四种启动方式。无线调试适合一般未 Root 的手机。Root 方式仅用于启动时切换到 shell 身份。

被控端在 `host/android/`。各平台共用 `controller/web/` 的控制页面和 `controller/core/` 的 Go 核心，各平台窗口负责显示页面和处理系统交互。共用样式和标志来自 `design/`。

![Android 引擎、虚拟屏幕与控制端的关系示意](../../assets/images/how-it-works.zh.svg)

## 连接、配对与隐私

被控端启动远程后，可以让同一 Wi-Fi 上的控制端发现并连接。选择 Tailscale 方式跨网时，使用两端内置的 Tailscale 登录并发现设备（手机只接受与自己登录同一用户的设备：同一 tailnet 里其他人的设备、从别的 tailnet 共享进来的设备和带标签的设备会被直接拒绝，并记为已拦截的连接），再尝试 WebRTC 点对点传输，必要时回退到经 Tailscale 的加密连接。网络切换时控制端尝试恢复会话。DD远程无需自建中转服务器。

使用局域网时，两端连接同一 Wi‑Fi。打开被控端配对页后会显示 5 分钟有效的本机 `IP:端口` 与二维码，控制端扫码或手动输入 IP 与端口，核对完整 TLS 证书指纹后输入访问密码完成首次配对；配对后连接无需再次输入密码。默认端口为 47820，占用时自动切换。使用 Tailscale 账号时，两端登录同一账号并在 Android 上开启远程控制，设备会自动出现在「我的设备」，首次连接按同样的流程核对并配对。

在 Android 上选择「添加设备」→「免登录」，生成 Tailcat 一次性邀请。控制端可以跨网扫码或粘贴邀请码，两端核对短校验码后，由 Android 机主允许配对。临时配对入口只接受配对请求，3 分钟后失效。配对成功后，控制端的公钥会加入常规连接的放行名单。

**三种连接方式共享同一份配对信任**：控制端记录的是 Android 设备的 TLS 公钥指纹（安全校验码）与配对令牌，而不是某一条网络线路。完成一次配对后，局域网、Tailcat 免登录与 Tailscale 账号均可复用同一份配对记录和访问密码；连接时自动按“同一局域网直连 → 跨网 WebRTC 点对点直连 → Tailcat / Tailscale 加密中转”择优切换。如果无法打通直连，公共中继会转发加密流量。

被控端可在设置中开启“可信环境内免访问密码配对”，开启后仍要求配对窗口打开并核对 TLS 指纹。已配对的控制端可以撤销。被控端要求远程通知可用，并可在首页停止会话。受 Android 系统保护的内容可能无法出现在远程画面，音频转发也受播放策略及虚拟屏幕的应用运行状态限制。漏洞报告请见 [SECURITY.md](../../SECURITY.md)。

![从局域网直连到经 Tailscale 回退的连接路线示意](../../assets/images/network-paths.zh.svg)

## 界面示例

以下配图使用示例数据。

| 被控端首页 | 控制端虚拟桌面 |
| --- | --- |
| ![安卓被控端首页](../../assets/images/host-home.zh.png) | ![控制端虚拟桌面](../../assets/images/controller-home.zh.png) |

- [设备列表](../../assets/images/controller-devices.zh.png)和[链路与画质设置](../../assets/images/controller-settings.zh.png)
- [静默媒体播放](../../assets/images/quiet-media.zh.png)
- [安全配对](../../assets/images/security-pair.zh.png)、[访问解锁](../../assets/images/security-unlock.zh.png)和[安全提醒](../../assets/images/security-alerts.zh.png)

更多技术细节见[英文传输与使用指南](../en/remote.md)和[控制端架构](../../controller/README.md)。
