// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

using System;

namespace DDRemote;

/// <summary>The window's own few words; everything else is in the pages.</summary>
sealed record Strings(
    string AppName, string Pin, string MissingCore, string StartCoreFailed, string NoWebView,
    string WebViewFailed, string WebViewDirectory, string CoreDirectory, string CoreExitCode, string InvalidDataDirectory)
{
    public static string Resolve(string? pref)
    {
        if (string.IsNullOrEmpty(pref))
            return (Native.GetUserDefaultUILanguage() & 0x03ff) == 0x04 ? "zh-CN" : "en";
        return pref.StartsWith("zh", StringComparison.OrdinalIgnoreCase) ? "zh-CN" : "en";
    }

    public static Strings For(string? pref) => Resolve(pref) == "zh-CN"
        ? new Strings("DD远程", "窗口置顶\tCtrl+Shift+P", "本应用缺少网络组件。", "无法启动网络组件。",
            "需要 Microsoft Edge WebView2 运行时。请从 Microsoft 安装后再打开 DD远程。",
            "无法初始化 Microsoft Edge WebView2。", "浏览器数据目录", "网络组件状态目录", "退出代码",
            "DDREMOTE_DATA_DIR 需要填写绝对路径。")
        : new Strings("DD-Remote", "Keep on top\tCtrl+Shift+P", "This app is missing its network component.",
            "Could not start the network component.",
            "DD-Remote needs the Microsoft Edge WebView2 Runtime. Install it from Microsoft, then open DD-Remote again.",
            "Could not initialize Microsoft Edge WebView2.",
            "Browser data folder", "Network component state folder", "Exit code", "DDREMOTE_DATA_DIR requires an absolute path.");
}
