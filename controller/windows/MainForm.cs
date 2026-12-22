// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Net;
using System.Reflection;
using System.Text.Json;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;
using Windows.Security.Credentials.UI;

namespace DDRemote;

/// <summary>
/// The Windows window around the shared pages, the counterpart of controller/macos: it starts the core, shows its
/// pages and the phone's, takes the phone's shape while a phone is shown, and does for the pages what only the
/// system can (controller/README.md lists the messages).
/// </summary>
sealed class MainForm : Form
{
    public static readonly int ShowMessage = Native.RegisterWindowMessage("DDRemote.Controller.Show");
    const int PinCommand = 0x1000;
    static readonly Size PlainSize = new(460, 660);
    static readonly Size PlainMinimum = new(300, 380);

    readonly WebView2 web = new();
    readonly Core core = new();
    readonly string coreDir;
    readonly string webViewDir;
    readonly string prefsFile;
    readonly Prefs prefs;
    Strings strings;
    Uri? shellUrl;
    int tunnelPort;
    bool quitting;
    bool showingMessage;
    // The phone picture's width over height while it is shown, and the height of the page's bar under it (CSS px).
    double? screenAspect;
    double barHeight = 44;
    bool fullScreen;
    FormWindowState restoreState;
    Rectangle restoreBounds;

    public MainForm(string dataDir)
    {
        coreDir = Path.Combine(dataDir, "tailnet");
        webViewDir = Path.Combine(dataDir, "webview");
        prefsFile = Path.Combine(dataDir, "window.json");
        prefs = Prefs.Load(prefsFile);
        strings = Strings.For(prefs.Language);
        Text = strings.AppName;
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = Scale(PlainSize);
        MinimumSize = SizeFromClientSize(Scale(PlainMinimum));
        web.Dock = DockStyle.Fill;
        Controls.Add(web);
        // One light appearance on every platform: the design/ui.css canvas behind the pages.
        BackColor = Canvas;
        web.DefaultBackgroundColor = Canvas;
    }

    Size Scale(Size logical) => new((int)Math.Round(logical.Width * DeviceDpi / 96.0), (int)Math.Round(logical.Height * DeviceDpi / 96.0));

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        AddPinMenuItem();
    }

    protected override async void OnShown(EventArgs e)
    {
        base.OnShown(e);
        var envWebViewDir = Environment.GetEnvironmentVariable("WEBVIEW2_USER_DATA_FOLDER");
        var dataDir = string.IsNullOrWhiteSpace(envWebViewDir) ? webViewDir : envWebViewDir.Trim();
        try
        {
            Directory.CreateDirectory(dataDir);
            // WebView2 only ever loads the local core on 127.0.0.1; bypass system proxies/PAC so they cannot time out loopback.
            var envOptions = new CoreWebView2EnvironmentOptions("--no-proxy-server");
            var env = await CoreWebView2Environment.CreateAsync(null, dataDir, envOptions);
            if (quitting) return;
            dataDir = env.UserDataFolder;
            await web.EnsureCoreWebView2Async(env);
            if (quitting) return;
            ConfigureWebView(web.CoreWebView2);
        }
        catch (Exception ex)
        {
            if (quitting) return;
            var message = ex is WebView2RuntimeNotFoundException ? strings.NoWebView : strings.WebViewFailed;
            MessageBox.Show(this, $"{message}\n\n{strings.WebViewDirectory}: {dataDir}\nHRESULT: 0x{ex.HResult:X8}\n{ex.Message}",
                strings.AppName, MessageBoxButtons.OK, MessageBoxIcon.Error);
            Close();
            return;
        }
        await RunCoreAsync();
    }

    void ConfigureWebView(CoreWebView2 cw)
    {
        var settings = cw.Settings;
        settings.AreDevToolsEnabled = false;
        settings.AreDefaultContextMenusEnabled = false;
        settings.IsStatusBarEnabled = false;
        settings.IsZoomControlEnabled = false; // Ctrl + scroll is the phone's pinch
        settings.IsPinchZoomEnabled = false;
        settings.IsSwipeNavigationEnabled = false;
        settings.AreBrowserAcceleratorKeysEnabled = false;
        settings.IsGeneralAutofillEnabled = false;
        settings.IsPasswordAutosaveEnabled = false;
        cw.NavigationStarting += OnNavigationStarting;
        cw.FrameNavigationStarting += OnFrameNavigationStarting;
        cw.NewWindowRequested += (_, a) => a.Handled = true;
        cw.DownloadStarting += (_, a) => a.Cancel = true;
        cw.NavigationCompleted += OnNavigationCompleted;
        cw.WebMessageReceived += OnWebMessage;
        cw.PermissionRequested += (_, args) => {
            if (args.PermissionKind == CoreWebView2PermissionKind.Camera && IsShell(args.Uri) && args.IsUserInitiated)
                args.State = CoreWebView2PermissionState.Default;
            else
                args.State = CoreWebView2PermissionState.Deny;
        };
        cw.ContainsFullScreenElementChanged += (_, _) => SetFullScreen(cw.ContainsFullScreenElement);
        cw.Profile.PreferredColorScheme = CoreWebView2PreferredColorScheme.Light;
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        quitting = true;
        core.Stop();
        base.OnFormClosing(e);
    }

    // ---- core

    async Task RunCoreAsync()
    {
        var executable = Path.Combine(AppContext.BaseDirectory, "ddremote-core.exe");
        if (!File.Exists(executable))
        {
            ShowText(strings.MissingCore);
            return;
        }
        var version = AppVersion();
        var licensesDir = Path.Combine(AppContext.BaseDirectory, "licenses");
        while (!quitting)
        {
            string? startupError = null;
            try
            {
                Directory.CreateDirectory(coreDir);
                var (exitCode, stderr) = await core.RunAsync(executable, coreDir, version, licensesDir, ev =>
                {
                    if (quitting) return;
                    switch (Str(ev, "type"))
                    {
                        case "shell":
                            if (Uri.TryCreate(Str(ev, "url"), UriKind.Absolute, out var url) && url.Scheme == "http" && url.Host == "127.0.0.1")
                            {
                                shellUrl = url;
                                ShowShell();
                            }
                            break;
                        case "error":
                            startupError = Str(ev, "message");
                            break;
                    }
                });
                if (quitting) return;
                if (shellUrl == null)
                {
                    var reason = string.IsNullOrWhiteSpace(startupError) ? stderr : startupError;
                    ShowCoreError($"{strings.CoreExitCode}: {exitCode}\n{reason}".TrimEnd());
                    return;
                }
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or Win32Exception or InvalidOperationException or ArgumentException or NotSupportedException)
            {
                if (!quitting) ShowCoreError(ex.Message);
                return;
            }

            // A running core can exit on sign-out, on request, or after a crash.
            shellUrl = null;
            tunnelPort = 0;
            await Task.Delay(500);
        }
    }

    void ShowCoreError(string reason) => ShowText($"{strings.StartCoreFailed}\n\n{strings.CoreDirectory}: {coreDir}\n{reason}");

    static string AppVersion()
    {
        var v = Assembly.GetExecutingAssembly().GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion ?? "";
        var plus = v.IndexOf('+');
        return plus >= 0 ? v[..plus] : v;
    }

    void ShowShell()
    {
        if (shellUrl == null || web.CoreWebView2 == null) return;
        tunnelPort = 0;
        showingMessage = false;
        web.CoreWebView2.Navigate(shellUrl.AbsoluteUri);
    }

    void ShowText(string message)
    {
        if (web.CoreWebView2 == null) return;
        showingMessage = true;
        web.CoreWebView2.NavigateToString(
            "<meta name='color-scheme' content='light'>" +
            "<body style='margin:0;padding:24px;font:14px/1.5 \"Segoe UI\",system-ui,sans-serif;color:#7C8492;background:transparent;display:grid;place-items:center;text-align:center;min-height:100vh;box-sizing:border-box'><div style='white-space:pre-wrap;overflow-wrap:anywhere'>" +
            WebUtility.HtmlEncode(message) + "</div></body>");
    }

    // ---- what may load

    bool IsShell(string uri) =>
        shellUrl != null && Uri.TryCreate(uri, UriKind.Absolute, out var u) && u.Scheme == "http" && u.Host == "127.0.0.1" && u.Port == shellUrl.Port;

    void OnNavigationStarting(object? sender, CoreWebView2NavigationStartingEventArgs e)
    {
        var uri = e.Uri ?? "";
        if (uri == "about:blank" || IsShell(uri)) return;
        if (showingMessage && uri.StartsWith("data:text/html", StringComparison.Ordinal)) return;
        e.Cancel = true;
    }

    // The embedded phone page may only load the tunnel reported by the trusted shell.
    void OnFrameNavigationStarting(object? sender, CoreWebView2NavigationStartingEventArgs e)
    {
        var uri = e.Uri ?? "";
        if (uri == "about:blank" || uri == "about:srcdoc") return;
        if (tunnelPort != 0 && Uri.TryCreate(uri, UriKind.Absolute, out var u) && u.Scheme == "http" && u.Host == "127.0.0.1" && u.Port == tunnelPort) return;
        e.Cancel = true;
    }

    void OnNavigationCompleted(object? sender, CoreWebView2NavigationCompletedEventArgs e)
    {
        if (e.IsSuccess || e.WebErrorStatus == CoreWebView2WebErrorStatus.OperationCanceled) return;
        // A phone that went away: back to the list, which says why.
        if (!showingMessage && web.CoreWebView2 != null && !IsShell(web.CoreWebView2.Source)) ShowShell();
    }

    static bool IsAllowedExternal(Uri url)
    {
        if (!string.Equals(url.Scheme, "https", StringComparison.OrdinalIgnoreCase)) return false;
        if (!string.IsNullOrEmpty(url.UserInfo) || !url.IsDefaultPort) return false;
        var host = url.Host.ToLowerInvariant();
        if (host == "dd-remote.ybblab.com") return true;
        if (host == "github.com")
        {
            var raw = url.OriginalString;
            if (raw.Contains("/..", StringComparison.Ordinal) || raw.Contains("%2e", StringComparison.OrdinalIgnoreCase)) return false;
            return url.AbsolutePath == "/ybblab/DD-Remote" || url.AbsolutePath.StartsWith("/ybblab/DD-Remote/", StringComparison.Ordinal);
        }
        return host == "login.tailscale.com" || host.EndsWith(".tailscale.com", StringComparison.Ordinal);
    }

    // ---- the pages' messages

    void OnWebMessage(object? sender, CoreWebView2WebMessageReceivedEventArgs e)
    {
        // Only the app's own pages, in the top frame, on the core's loopback port.
        if (!IsShell(e.Source)) return;
        Dictionary<string, JsonElement>? m;
        try
        {
            string json;
            try { json = e.TryGetWebMessageAsString(); }
            catch (ArgumentException) { json = e.WebMessageAsJson; }
            m = JsonSerializer.Deserialize<Dictionary<string, JsonElement>>(json);
        }
        catch (JsonException) { return; }
        if (m == null) return;
        switch (Str(m, "type"))
        {
            case "tunnel":
                tunnelPort = 0;
                if (m.TryGetValue("port", out var value) && value.ValueKind == JsonValueKind.Number &&
                    value.TryGetInt32(out var port) && port is >= 1024 and <= 65535 && port != shellUrl?.Port)
                {
                    tunnelPort = port;
                    Eval($"window.ddTunnelReady?.({port})");
                }
                break;
            case "screen":
                FitWindow(Num(m, "width"), Num(m, "height"), Math.Clamp(Num(m, "bar", 44), 0, 120));
                break;
            case "pair":
            case "plain":
                ReleaseShape();
                break;
            case "phones":
                ShowShell();
                break;
            case "language":
                ApplyLanguage(Str(m, "lang"), m.ContainsKey("pref") ? Str(m, "pref") : null);
                break;
            case "open":
                if (Uri.TryCreate(Str(m, "url"), UriKind.Absolute, out var url) && IsAllowedExternal(url))
                {
                    try { Process.Start(new ProcessStartInfo(url.AbsoluteUri) { UseShellExecute = true }); }
                    catch (Exception ex) when (ex is Win32Exception or InvalidOperationException) { }
                }
                break;
            case "open_update":
                OpenUpdate(Str(m, "name"), Str(m, "version"));
                break;
            case "copy":
                var text = Str(m, "text");
                if (text.Length is > 0 and <= 8192)
                {
                    try { Clipboard.SetText(text); }
                    catch (System.Runtime.InteropServices.ExternalException) { }
                }
                break;
        }
    }

    async void OpenUpdate(string name, string version)
    {
        if (!System.Text.RegularExpressions.Regex.IsMatch(version, @"\A[0-9]+\.[0-9]+\.[0-9]+\z") ||
            name != $"DD-Remote-Controller-{version}-windows-x64.exe")
        {
            Eval("window.ddUpdateOpened?.('open_failed')");
            return;
        }
        var file = Path.Combine(coreDir, "updates", name);
        if (!File.Exists(file))
        {
            Eval("window.ddUpdateOpened?.('open_failed')");
            return;
        }
        var source = shellUrl;
        bool verified;
        try { verified = await Task.Run(() => Native.IsTrustedUpdate(Application.ExecutablePath, file)); }
        catch { verified = false; }
        if (quitting || IsDisposed || web.CoreWebView2 == null || source != shellUrl || !IsShell(web.CoreWebView2.Source)) return;
        if (!verified)
        {
            Eval("window.ddUpdateOpened?.('invalid_publisher')");
            return;
        }
        if (ActiveForm != this)
        {
            Eval("window.ddUpdateOpened?.('ready')");
            return;
        }
        try
        {
            using var installer = Process.Start(new ProcessStartInfo(file) { UseShellExecute = true });
            if (installer != null)
            {
                Close();
                return;
            }
        }
        catch (Exception ex) when (ex is Win32Exception or IOException or InvalidOperationException or ObjectDisposedException) { }
        Eval("window.ddUpdateOpened?.('open_failed')");
    }

    static string Str(Dictionary<string, JsonElement> m, string key) =>
        m.TryGetValue(key, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() ?? "" : "";

    static double Num(Dictionary<string, JsonElement> m, string key, double fallback = 0) =>
        m.TryGetValue(key, out var v) && v.ValueKind == JsonValueKind.Number ? v.GetDouble() : fallback;

    void Eval(string script) => web.CoreWebView2?.ExecuteScriptAsync(script);

    // ---- keys the window handles, as the Mac's menu does

    // The web view hands its accelerator keys to the form first.
    protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
    {
        var cw = web.CoreWebView2;
        if (cw != null)
        {
            switch (keyData)
            {
                case Keys.Control | Keys.Shift | Keys.P: TogglePinned(); return true;
                case Keys.Control | Keys.OemOpenBrackets: BackToPhones(); return true;
                case Keys.Control | Keys.Oemcomma: Eval("window.ddOpenSettings && window.ddOpenSettings()"); return true;
                case Keys.Control | Keys.R:
                case Keys.F5: cw.Reload(); return true;
                case Keys.F11: SetFullScreen(!fullScreen); return true;
            }
        }
        return base.ProcessCmdKey(ref msg, keyData);
    }

    async void BackToPhones()
    {
        var cw = web.CoreWebView2;
        if (quitting || IsDisposed || cw == null) return;
        try
        {
            // The page goes back to its list itself; loading it again would reopen the last phone.
            var result = await cw.ExecuteScriptAsync("window.ddShowPhones ? (window.ddShowPhones(), true) : false");
            if (!quitting && !IsDisposed && result != "true") ShowShell();
        }
        catch (Exception ex) when (ex is InvalidOperationException or ObjectDisposedException) { }
    }

    // ---- keep on top (the window menu and Ctrl+Shift+P)

    void AddPinMenuItem()
    {
        var menu = Native.GetSystemMenu(Handle, false);
        Native.AppendMenu(menu, Native.MF_SEPARATOR, UIntPtr.Zero, null);
        Native.AppendMenu(menu, Native.MF_STRING, (UIntPtr)PinCommand, strings.Pin);
    }

    void UpdatePinMenuItem()
    {
        var menu = Native.GetSystemMenu(Handle, false);
        Native.ModifyMenu(menu, PinCommand, Native.MF_BYCOMMAND | Native.MF_STRING | (TopMost ? Native.MF_CHECKED : Native.MF_UNCHECKED),
            (UIntPtr)PinCommand, strings.Pin);
    }

    void TogglePinned()
    {
        TopMost = !TopMost;
        UpdatePinMenuItem();
    }

    protected override void WndProc(ref Message m)
    {
        if (m.Msg == Native.WM_SYSCOMMAND && ((int)m.WParam & 0xFFF0) == PinCommand)
        {
            TogglePinned();
            return;
        }
        if (m.Msg == ShowMessage)
        {
            if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
            Show();
            Activate();
            Native.SetForegroundWindow(Handle);
            return;
        }
        if (m.Msg == Native.WM_SIZING && screenAspect is double aspect && !fullScreen)
        {
            KeepShape(ref m, aspect);
            return;
        }
        base.WndProc(ref m);
    }

    protected override void OnDpiChanged(DpiChangedEventArgs e)
    {
        base.OnDpiChanged(e);
        if (screenAspect is double aspect)
        {
            var (min, _) = PictureHeightLimits(aspect);
            MinimumSize = SizeFromClientSize(FittedClientSize(min, aspect));
            if (!fullScreen && WindowState == FormWindowState.Normal)
            {
                ResizeToScreen(aspect, ClientSize.Height - BarPixels);
            }
        }
        else
        {
            MinimumSize = SizeFromClientSize(Scale(PlainMinimum));
        }
    }

    // ---- the phone's shape: the window takes the picture's shape, plus the page's bar under it

    int BarPixels => (int)Math.Round(barHeight * DeviceDpi / 96.0);
    Rectangle WorkArea => Screen.FromControl(this).WorkingArea;
    Size Chrome => Size - ClientSize;

    void FitWindow(double width, double height, double bar)
    {
        if (!(width > 0) || !(height > 0) || double.IsInfinity(width) || double.IsInfinity(height)) return;
        var aspect = width / height;
        var turned = screenAspect is not double current || (current > 1) != (aspect > 1);
        var sameAspect = screenAspect is double same && Math.Abs(same - aspect) < 0.001;
        if (sameAspect && bar == barHeight) return;
        // The width preserves the picture size even when restoring from a maximized window.
        var pictureHeight = sameAspect ? ClientSize.Width / aspect : ClientSize.Height - BarPixels;
        screenAspect = aspect;
        barHeight = bar;
        if (fullScreen || WindowState != FormWindowState.Normal) return;
        ResizeToScreen(aspect, turned ? null : pictureHeight);
    }

    (double Min, double Max) PictureHeightLimits(double aspect)
    {
        var chrome = Chrome;
        var area = WorkArea;
        var max = Math.Max(1, Math.Min(area.Height - chrome.Height - BarPixels, (area.Width - chrome.Width) / aspect));
        var scale = DeviceDpi / 96.0;
        var min = Math.Min(max, Math.Max(180 * scale, 238 * scale / aspect));
        return (min, max);
    }

    Size FittedClientSize(double pictureHeight, double aspect)
    {
        var (min, max) = PictureHeightLimits(aspect);
        var h = Math.Min(Math.Max(pictureHeight, min), max);
        return new Size((int)Math.Round(h * aspect), (int)Math.Round(h) + BarPixels);
    }

    void ResizeToScreen(double aspect, double? pictureHeight)
    {
        var (min, max) = PictureHeightLimits(aspect);
        MinimumSize = SizeFromClientSize(FittedClientSize(min, aspect));
        var preferred = pictureHeight ?? max * 0.94;
        Place(SizeFromClientSize(FittedClientSize(preferred, aspect)));
    }

    /// <summary>Back to an ordinary window for the app's own pages.</summary>
    void ReleaseShape()
    {
        if (screenAspect == null) return;
        screenAspect = null;
        MinimumSize = SizeFromClientSize(Scale(PlainMinimum));
        if (fullScreen || WindowState != FormWindowState.Normal) return;
        Place(SizeFromClientSize(Scale(PlainSize)));
    }

    void Place(Size size)
    {
        var area = WorkArea;
        var old = Bounds;
        var x = Math.Max(area.Left, Math.Min(old.Left + old.Width / 2 - size.Width / 2, area.Right - size.Width));
        var y = Math.Max(area.Top, Math.Min(old.Top, area.Bottom - size.Height));
        Bounds = new Rectangle(x, y, size.Width, size.Height);
    }

    /// <summary>Follow whichever edge the user drags, keeping the picture's shape.</summary>
    void KeepShape(ref Message m, double aspect)
    {
        var r = System.Runtime.InteropServices.Marshal.PtrToStructure<Native.RECT>(m.LParam);
        var edge = (int)m.WParam;
        var chrome = Chrome;
        var proposed = new Size(r.Right - r.Left - chrome.Width, r.Bottom - r.Top - chrome.Height);
        var current = ClientSize;
        bool sideways = edge is Native.WMSZ_LEFT or Native.WMSZ_RIGHT;
        bool upright = edge is Native.WMSZ_TOP or Native.WMSZ_BOTTOM;
        bool horizontal = sideways ||
            (!upright && Math.Abs(proposed.Width - current.Width) > Math.Abs(proposed.Height - current.Height));
        var height = horizontal ? proposed.Width / aspect : proposed.Height - BarPixels;
        var size = FittedClientSize(height, aspect) + chrome;
        if (edge is Native.WMSZ_LEFT or Native.WMSZ_TOPLEFT or Native.WMSZ_BOTTOMLEFT) r.Left = r.Right - size.Width;
        else r.Right = r.Left + size.Width;
        if (edge is Native.WMSZ_TOP or Native.WMSZ_TOPLEFT or Native.WMSZ_TOPRIGHT) r.Top = r.Bottom - size.Height;
        else r.Bottom = r.Top + size.Height;
        System.Runtime.InteropServices.Marshal.StructureToPtr(r, m.LParam, false);
        m.Result = (IntPtr)1;
    }

    void SetFullScreen(bool on)
    {
        if (on == fullScreen) return;
        fullScreen = on;
        if (on)
        {
            restoreState = WindowState;
            restoreBounds = Bounds;
            FormBorderStyle = FormBorderStyle.None;
            WindowState = FormWindowState.Normal;
            Bounds = Screen.FromControl(this).Bounds;
        }
        else
        {
            FormBorderStyle = FormBorderStyle.Sizable;
            Bounds = restoreBounds;
            WindowState = restoreState;
            if (restoreState == FormWindowState.Normal && screenAspect is double aspect)
                ResizeToScreen(aspect, ClientSize.Width / aspect);
        }
    }

    // ---- appearance: one light look on every platform, the design/ui.css canvas behind the pages

    static readonly Color Canvas = Color.FromArgb(0xF5, 0xF6, 0xF8);

    // ---- language

    void ApplyLanguage(string lang, string? pref)
    {
        if (pref != null) { prefs.Language = pref; prefs.Save(prefsFile); }
        strings = Strings.For(lang);
        Text = strings.AppName;
        UpdatePinMenuItem();
    }
}

/// <summary>The window's language, as the pages last set it.</summary>
sealed class Prefs
{
    public string Language { get; set; } = "";

    public static Prefs Load(string file)
    {
        try { return JsonSerializer.Deserialize<Prefs>(File.ReadAllText(file)) ?? new Prefs(); }
        catch (Exception ex) when (ex is IOException or JsonException or UnauthorizedAccessException or ArgumentException or NotSupportedException) { return new Prefs(); }
    }

    public void Save(string file)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(file)!);
            File.WriteAllText(file, JsonSerializer.Serialize(this));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException) { }
    }
}
