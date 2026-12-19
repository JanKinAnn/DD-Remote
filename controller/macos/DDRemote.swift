// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

import AppKit
import AVFoundation
import ImageIO
import LocalAuthentication
import Darwin
import Security
import UniformTypeIdentifiers
import Vision
import WebKit

private struct Strings {
    let appName: String
    let settings: String
    let reload: String
    let switchPhone: String
    let quit: String
    let edit: String
    let cut: String
    let copy: String
    let paste: String
    let selectAll: String
    let windowMenu: String
    let minimize: String
    let zoom: String
    let pin: String
    let unpin: String
    let pinTip: String
    let unpinTip: String
    let ok: String
    let cancel: String
    let missingCore: String
    let startCoreFailed: String
    let scanCode: String
    let scanGuide: String

    static func resolve(_ raw: String?) -> String {
        let code = (raw ?? Locale.preferredLanguages.first ?? "en").lowercased()
        if code.hasPrefix("zh") { return "zh-CN" }
        return "en"
    }

    static func forCode(_ raw: String?) -> Strings {
        switch resolve(raw) {
        case "zh-CN":
            return Strings(
                appName: "DD远程", settings: "设置…", reload: "刷新页面", switchPhone: "切换 Android 设备",
                quit: "退出DD远程", edit: "编辑", cut: "剪切", copy: "复制", paste: "粘贴", selectAll: "全选",
                windowMenu: "窗口", minimize: "最小化", zoom: "缩放",
                pin: "窗口置顶", unpin: "取消置顶", pinTip: "窗口置顶 (⇧⌘P)", unpinTip: "取消置顶 (⇧⌘P)",
                ok: "确定", cancel: "取消", missingCore: "本应用缺少网络组件。", startCoreFailed: "无法启动网络组件。",
                scanCode: "扫描二维码", scanGuide: "将 Android 设备上的配对二维码对准摄像头。"
            )
        default:
            return Strings(
                appName: "DD-Remote", settings: "Settings…", reload: "Reload", switchPhone: "Switch Android device",
                quit: "Quit DD-Remote", edit: "Edit", cut: "Cut", copy: "Copy", paste: "Paste", selectAll: "Select All",
                windowMenu: "Window", minimize: "Minimize", zoom: "Zoom",
                pin: "Keep window on top", unpin: "Unpin window", pinTip: "Keep window on top (⇧⌘P)", unpinTip: "Unpin window (⇧⌘P)",
                ok: "OK", cancel: "Cancel", missingCore: "The network component is missing from this app.", startCoreFailed: "Could not start the network component.",
                scanCode: "Scan QR code", scanGuide: "Point the camera at the pairing QR code on Android."
            )
        }
    }
}

/// Matches the design/ui.css canvas (#F5F6F8) so the transparent titlebar blends seamlessly. DD-Remote has one
/// light appearance on every platform.
private let canvasColor = NSColor(srgbRed: 0xF5 / 255.0, green: 0xF6 / 255.0, blue: 0xF8 / 255.0, alpha: 1)

/// Sculpted native capsule pin toggle for the macOS titlebar, visually aligned with design/ui.css tokens:
/// quiet frosted pill when unpinned, crisp tinted focus capsule when pinned, reactive to hover and press.
private final class TitlebarPinButton: NSControl {
    private let iconView = NSImageView()
    private var tracking: NSTrackingArea?
    private var hovered = false { didSet { updateAppearance() } }
    private var pressed = false { didSet { updateAppearance() } }
    var pinned = false {
        didSet {
            updateAppearance()
            setAccessibilityValue(pinned ? 1 : 0)
        }
    }
    var onToggle: (() -> Void)?

    override init(frame frameRect: NSRect) {
        super.init(frame: frameRect)
        wantsLayer = true
        translatesAutoresizingMaskIntoConstraints = false
        layer?.cornerCurve = .continuous
        iconView.translatesAutoresizingMaskIntoConstraints = false
        iconView.imageScaling = .scaleNone
        addSubview(iconView)
        NSLayoutConstraint.activate([
            widthAnchor.constraint(equalToConstant: 28),
            heightAnchor.constraint(equalToConstant: 22),
            iconView.centerXAnchor.constraint(equalTo: centerXAnchor),
            iconView.centerYAnchor.constraint(equalTo: centerYAnchor),
        ])
        setAccessibilityRole(.checkBox)
        setAccessibilityValue(0)
        updateAppearance()
    }

    required init?(coder: NSCoder) { nil }

    override func layout() {
        super.layout()
        layer?.cornerRadius = bounds.height / 2
    }

    override func updateTrackingAreas() {
        super.updateTrackingAreas()
        if let tracking { removeTrackingArea(tracking) }
        let area = NSTrackingArea(
            rect: bounds,
            options: [.mouseEnteredAndExited, .activeAlways, .inVisibleRect],
            owner: self,
            userInfo: nil
        )
        addTrackingArea(area)
        tracking = area
    }

    override func mouseEntered(with event: NSEvent) { hovered = true }
    override func mouseExited(with event: NSEvent) { hovered = false; pressed = false }

    override func mouseDown(with event: NSEvent) {
        pressed = true
        window?.trackEvents(matching: [.leftMouseUp, .leftMouseDragged], timeout: .greatestFiniteMagnitude, mode: .eventTracking) { event, stop in
            guard let event else { return }
            let inside = self.bounds.contains(self.convert(event.locationInWindow, from: nil))
            if event.type == .leftMouseDragged {
                self.pressed = inside
            } else if event.type == .leftMouseUp {
                self.pressed = false
                if inside { self.onToggle?() }
                stop.pointee = true
            }
        }
    }

    private func updateAppearance() {
        let symbolName = pinned ? "pin.fill" : "pin"
        let config = NSImage.SymbolConfiguration(pointSize: 11.5, weight: pinned ? .semibold : .medium)
        let image = NSImage(systemSymbolName: symbolName, accessibilityDescription: nil)?.withSymbolConfiguration(config)
        iconView.image = image

        let fill: NSColor
        let border: NSColor
        let tint: NSColor
        if pinned {
            tint = NSColor(srgbRed: 0x25 / 255.0, green: 0x63 / 255.0, blue: 0xEB / 255.0, alpha: 1)
            fill = tint.withAlphaComponent(pressed ? 0.20 : hovered ? 0.16 : 0.12)
            border = tint.withAlphaComponent(0.26)
        } else {
            let ink = NSColor(srgbRed: 0x16 / 255.0, green: 0x18 / 255.0, blue: 0x1D / 255.0, alpha: 1)
            let ink2 = NSColor(srgbRed: 0x68 / 255.0, green: 0x70 / 255.0, blue: 0x7E / 255.0, alpha: 1)
            tint = (hovered || pressed) ? ink : ink2
            fill = NSColor(srgbRed: 0x16 / 255.0, green: 0x18 / 255.0, blue: 0x1D / 255.0, alpha: pressed ? 0.11 : hovered ? 0.08 : 0.048)
            border = NSColor(srgbRed: 0x10 / 255.0, green: 0x18 / 255.0, blue: 0x28 / 255.0, alpha: hovered ? 0.09 : 0.055)
        }

        iconView.contentTintColor = tint
        layer?.backgroundColor = fill.cgColor
        layer?.borderColor = border.cgColor
        layer?.borderWidth = pinned ? 0.75 : 0.5
    }
}

/// The shared core (Tailscale, the phone tunnels and the app's own pages), a program inside the app. It tells
/// where its pages are on stdout, one JSON object per line, and exits when its stdin closes.
final class Core {
    private let process = Process()
    private let input = Pipe()
    private let output = Pipe()
    private let errPipe = Pipe()
    private var buffer = Data()
    private var errBuffer = Data()
    private let errLock = NSLock()
    var onEvent: (([String: Any]) -> Void)?
    var onExit: ((Int32, String) -> Void)?

    func start(executable: String, directory: String, version: String, licensesDir: String) throws {
        process.executableURL = URL(fileURLWithPath: executable)
        var args = ["-dir", directory]
        if !version.isEmpty { args.append(contentsOf: ["-version", version]) }
        if !licensesDir.isEmpty { args.append(contentsOf: ["-licenses-dir", licensesDir]) }
        process.arguments = args
        process.standardInput = input
        process.standardOutput = output
        process.standardError = errPipe
        process.terminationHandler = { [weak self] proc in
            guard let self else { return }
            self.output.fileHandleForReading.readabilityHandler = nil
            self.errPipe.fileHandleForReading.readabilityHandler = nil
            let rest = self.errPipe.fileHandleForReading.readDataToEndOfFile()
            self.errLock.lock()
            if self.errBuffer.count < 4096 { self.errBuffer.append(rest.prefix(4096 - self.errBuffer.count)) }
            let stderrText = String(data: self.errBuffer, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            self.errLock.unlock()
            let code = proc.terminationStatus
            DispatchQueue.main.async { self.onExit?(code, stderrText) }
        }
        output.fileHandleForReading.readabilityHandler = { [weak self] handle in
            let data = handle.availableData
            if data.isEmpty {
                handle.readabilityHandler = nil
                return
            }
            guard let self else { return }
            self.buffer.append(data)
            while let newline = self.buffer.firstIndex(of: 0x0A) {
                let line = self.buffer.subdata(in: self.buffer.startIndex..<newline)
                self.buffer.removeSubrange(self.buffer.startIndex...newline)
                if let object = try? JSONSerialization.jsonObject(with: line) as? [String: Any] {
                    DispatchQueue.main.async { self.onEvent?(object) }
                }
            }
        }
        errPipe.fileHandleForReading.readabilityHandler = { [weak self] handle in
            let data = handle.availableData
            if data.isEmpty {
                handle.readabilityHandler = nil
                return
            }
            guard let self else { return }
            self.errLock.lock()
            if self.errBuffer.count < 4096 { self.errBuffer.append(data.prefix(4096 - self.errBuffer.count)) }
            self.errLock.unlock()
        }
        try process.run()
    }

    func stop() {
        onExit = nil
        onEvent = nil
        process.terminationHandler = nil
        output.fileHandleForReading.readabilityHandler = nil
        errPipe.fileHandleForReading.readabilityHandler = nil
        try? input.fileHandleForWriting.close() // the core exits when its stdin closes
        guard process.isRunning else { return }
        let pid = process.processIdentifier
        let stdinDeadline = Date().addingTimeInterval(0.3)
        while process.isRunning && Date() < stdinDeadline {
            Thread.sleep(forTimeInterval: 0.02)
        }
        if process.isRunning {
            process.terminate()
            let deadline = Date().addingTimeInterval(0.7)
            while process.isRunning && Date() < deadline {
                Thread.sleep(forTimeInterval: 0.025)
            }
        }
        if process.isRunning && pid > 1 {
            kill(pid, SIGKILL)
            let killDeadline = Date().addingTimeInterval(0.5)
            while process.isRunning && Date() < killDeadline {
                Thread.sleep(forTimeInterval: 0.025)
            }
        }
    }
}

/// The Mac window around the shared pages: it starts the core, shows its pages and the phone's, and takes the
/// phone's shape while a phone is shown, like a mirrored iPhone.
/// Rounded live camera preview with minimalist corner viewfinder brackets for QR pairing.
private final class PairingPreviewView: NSView {
    private let previewLayer: AVCaptureVideoPreviewLayer
    private let bracketsLayer = CAShapeLayer()

    init(session: AVCaptureSession) {
        previewLayer = AVCaptureVideoPreviewLayer(session: session)
        super.init(frame: .zero)
        wantsLayer = true
        translatesAutoresizingMaskIntoConstraints = false
        layer?.backgroundColor = NSColor(srgbRed: 0x11 / 255.0, green: 0x13 / 255.0, blue: 0x18 / 255.0, alpha: 1).cgColor
        layer?.cornerRadius = 14
        layer?.cornerCurve = .continuous
        layer?.masksToBounds = true
        layer?.borderWidth = 0.5
        layer?.borderColor = NSColor(srgbRed: 0x10 / 255.0, green: 0x18 / 255.0, blue: 0x28 / 255.0, alpha: 0.14).cgColor

        previewLayer.videoGravity = .resizeAspectFill
        layer?.addSublayer(previewLayer)

        bracketsLayer.fillColor = NSColor.clear.cgColor
        bracketsLayer.strokeColor = NSColor.white.withAlphaComponent(0.92).cgColor
        bracketsLayer.lineWidth = 3
        bracketsLayer.lineCap = .round
        bracketsLayer.lineJoin = .round
        bracketsLayer.shadowColor = NSColor.black.cgColor
        bracketsLayer.shadowOpacity = 0.35
        bracketsLayer.shadowRadius = 3
        bracketsLayer.shadowOffset = .zero
        layer?.addSublayer(bracketsLayer)
    }

    required init?(coder: NSCoder) { nil }

    override func layout() {
        super.layout()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        previewLayer.frame = bounds
        bracketsLayer.frame = bounds
        let side = min(bounds.width, bounds.height) * 0.64
        let rect = NSRect(x: (bounds.width - side) / 2, y: (bounds.height - side) / 2, width: side, height: side)
        let arm: CGFloat = 22
        let path = CGMutablePath()
        // Bottom-left, top-left, top-right, bottom-right brackets.
        path.move(to: CGPoint(x: rect.minX, y: rect.minY + arm))
        path.addLine(to: CGPoint(x: rect.minX, y: rect.minY))
        path.addLine(to: CGPoint(x: rect.minX + arm, y: rect.minY))
        path.move(to: CGPoint(x: rect.minX, y: rect.maxY - arm))
        path.addLine(to: CGPoint(x: rect.minX, y: rect.maxY))
        path.addLine(to: CGPoint(x: rect.minX + arm, y: rect.maxY))
        path.move(to: CGPoint(x: rect.maxX - arm, y: rect.maxY))
        path.addLine(to: CGPoint(x: rect.maxX, y: rect.maxY))
        path.addLine(to: CGPoint(x: rect.maxX, y: rect.maxY - arm))
        path.move(to: CGPoint(x: rect.maxX - arm, y: rect.minY))
        path.addLine(to: CGPoint(x: rect.maxX, y: rect.minY))
        path.addLine(to: CGPoint(x: rect.maxX, y: rect.minY + arm))
        bracketsLayer.path = path
        CATransaction.commit()
    }
}

/// A Mac camera stays in the native window. Only the decoded invitation goes back to the pairing page.
private final class PairingCamera: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    private static let queue = DispatchQueue(label: "com.ybblab.ddremote.qr-camera")
    private let session = AVCaptureSession()
    private let barcodeRequest = VNDetectBarcodesRequest()
    private let prefix: String
    private var nextScan: TimeInterval = 0
    private var sheet: NSWindow?
    private var runtimeErrorObserver: NSObjectProtocol?
    private var completion: ((String, String) -> Void)?

    init(prefix: String, completion: @escaping (String, String) -> Void) {
        self.prefix = prefix
        self.completion = completion
        super.init()
        barcodeRequest.symbologies = [.qr]
    }

    func open(in window: NSWindow, strings: Strings) {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            show(in: window, strings: strings)
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self, weak window] granted in
                DispatchQueue.main.async {
                    guard let self, self.completion != nil else { return }
                    if granted, let window { self.show(in: window, strings: strings) }
                    else { self.finish(granted ? "cancelled" : "denied") }
                }
            }
        case .denied:
            finish("denied")
        case .restricted:
            finish("unavailable")
        @unknown default:
            finish("unavailable")
        }
    }

    private func show(in window: NSWindow, strings: Strings) {
        let panel = NSPanel(
            contentRect: NSRect(x: 0, y: 0, width: 356, height: 356),
            styleMask: [.titled, .fullSizeContentView],
            backing: .buffered,
            defer: false
        )
        panel.titleVisibility = .hidden
        panel.titlebarAppearsTransparent = true
        panel.isMovable = false
        panel.backgroundColor = canvasColor
        panel.appearance = NSApp.appearance

        let root = NSView()
        root.translatesAutoresizingMaskIntoConstraints = false
        panel.contentView = root

        let ink = NSColor(srgbRed: 0x16 / 255.0, green: 0x18 / 255.0, blue: 0x1D / 255.0, alpha: 1)
        let ink2 = NSColor(srgbRed: 0x68 / 255.0, green: 0x70 / 255.0, blue: 0x7E / 255.0, alpha: 1)

        let title = NSTextField(labelWithString: strings.scanCode)
        title.translatesAutoresizingMaskIntoConstraints = false
        title.font = .systemFont(ofSize: 15, weight: .semibold)
        title.textColor = ink
        title.alignment = .center

        let preview = PairingPreviewView(session: session)

        let guide = NSTextField(wrappingLabelWithString: strings.scanGuide)
        guide.translatesAutoresizingMaskIntoConstraints = false
        guide.font = .systemFont(ofSize: 12, weight: .regular)
        guide.textColor = ink2
        guide.alignment = .center

        let cancel = NSButton(title: strings.cancel, target: self, action: #selector(cancelSheet))
        cancel.translatesAutoresizingMaskIntoConstraints = false
        cancel.bezelStyle = .rounded
        cancel.controlSize = .large
        cancel.keyEquivalent = "\u{1b}"

        root.addSubview(title)
        root.addSubview(preview)
        root.addSubview(guide)
        root.addSubview(cancel)

        NSLayoutConstraint.activate([
            root.widthAnchor.constraint(equalToConstant: 356),
            title.topAnchor.constraint(equalTo: root.topAnchor, constant: 18),
            title.leadingAnchor.constraint(equalTo: root.leadingAnchor, constant: 18),
            title.trailingAnchor.constraint(equalTo: root.trailingAnchor, constant: -18),
            preview.topAnchor.constraint(equalTo: title.bottomAnchor, constant: 14),
            preview.leadingAnchor.constraint(equalTo: root.leadingAnchor, constant: 18),
            preview.trailingAnchor.constraint(equalTo: root.trailingAnchor, constant: -18),
            preview.heightAnchor.constraint(equalToConstant: 220),
            guide.topAnchor.constraint(equalTo: preview.bottomAnchor, constant: 12),
            guide.leadingAnchor.constraint(equalTo: root.leadingAnchor, constant: 20),
            guide.trailingAnchor.constraint(equalTo: root.trailingAnchor, constant: -20),
            cancel.topAnchor.constraint(equalTo: guide.bottomAnchor, constant: 14),
            cancel.centerXAnchor.constraint(equalTo: root.centerXAnchor),
            cancel.widthAnchor.constraint(greaterThanOrEqualToConstant: 120),
            cancel.bottomAnchor.constraint(equalTo: root.bottomAnchor, constant: -18),
        ])

        sheet = panel
        window.beginSheet(panel) { [weak self] _ in self?.finish("cancelled") }
        runtimeErrorObserver = NotificationCenter.default.addObserver(forName: .AVCaptureSessionRuntimeError,
            object: session, queue: .main) { [weak self] _ in self?.finish("unavailable") }
        Self.queue.async { [self] in
            guard let camera = AVCaptureDevice.default(for: .video),
                  let input = try? AVCaptureDeviceInput(device: camera) else {
                DispatchQueue.main.async { self.finish("unavailable") }
                return
            }
            let output = AVCaptureVideoDataOutput()
            output.alwaysDiscardsLateVideoFrames = true
            guard session.canAddInput(input), session.canAddOutput(output) else {
                DispatchQueue.main.async { self.finish("unavailable") }
                return
            }
            session.beginConfiguration()
            session.addInput(input)
            session.addOutput(output)
            output.setSampleBufferDelegate(self, queue: Self.queue)
            session.commitConfiguration()
            session.startRunning()
            if !session.isRunning { DispatchQueue.main.async { self.finish("unavailable") } }
        }
    }

    @objc private func cancelSheet() {
        finish("cancelled")
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        let now = CMSampleBufferGetPresentationTimeStamp(sampleBuffer).seconds
        guard now >= nextScan, let pixels = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        nextScan = now + 0.25
        let handler = VNImageRequestHandler(cvPixelBuffer: pixels)
        guard (try? handler.perform([barcodeRequest])) != nil,
              let invitation = barcodeRequest.results?.compactMap(\.payloadStringValue).first(where: { $0.hasPrefix(prefix) }) else { return }
        nextScan = .infinity
        DispatchQueue.main.async { self.finish("found", invitation) }
    }

    func finish(_ status: String, _ invitation: String = "") {
        guard let completion else { return }
        self.completion = nil
        if let observer = runtimeErrorObserver { NotificationCenter.default.removeObserver(observer) }
        if let sheetWindow = sheet { sheetWindow.sheetParent?.endSheet(sheetWindow) }
        sheet = nil
        Self.queue.async { [session] in if session.isRunning { session.stopRunning() } }
        completion(status, invitation)
    }
}

final class Controller: NSObject, NSApplicationDelegate, WKNavigationDelegate, WKScriptMessageHandler, WKUIDelegate, NSWindowDelegate {
    private static let prefLanguageKey = "ddremote.language"

    private var window: NSWindow!
    private var web: WKWebView!
    private var pinButton: TitlebarPinButton!
    private var pinMenuItem: NSMenuItem?
    private var strings = Strings.forCode(nil)
    private var core = Core()
    private var shellURL: URL?
    private var tunnelPort: Int?
    private var quitting = false
    /// The phone picture's width over height while it is shown, and the height of the page's bar under it.
    private var screenAspect: CGFloat?
    private var barHeight: CGFloat = 44
    private var changingFullScreen = false
    private var pairingCamera: PairingCamera?

    func applicationDidFinishLaunching(_ notification: Notification) {
        let savedLang = UserDefaults.standard.string(forKey: Self.prefLanguageKey)
        strings = Strings.forCode(savedLang)
        NSApp.appearance = NSAppearance(named: .aqua)
        buildMenu()
        buildWindow()
        startCore()
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }
    func applicationWillTerminate(_ notification: Notification) { quitting = true; pairingCamera?.finish("cancelled"); core.stop() }

    // MARK: core

    private var supportDirectory: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("DDRemote/tailnet", isDirectory: true)
    }

    private func startCore() {
        core.stop()
        shellURL = nil
        tunnelPort = nil
        guard let executable = Bundle.main.path(forAuxiliaryExecutable: "ddremote-core") else {
            showMessage(strings.missingCore)
            return
        }
        try? FileManager.default.createDirectory(at: supportDirectory, withIntermediateDirectories: true,
                                                 attributes: [.posixPermissions: 0o700])
        let version = Bundle.main.object(forInfoDictionaryKey: "DDRemoteVersion") as? String ?? ""
        let licensesDir = Bundle.main.resourceURL?.appendingPathComponent("licenses", isDirectory: true).path ?? ""
        var receivedShell = false
        var startupError = ""
        core = Core()
        core.onEvent = { [weak self] event in
            if (event["type"] as? String) == "shell" { receivedShell = true }
            if (event["type"] as? String) == "error" { startupError = (event["message"] as? String) ?? "" }
            self?.handle(event)
        }
        // Signing out or restarting ends a running core; start it again cleanly.
        // If it exited before serving the shell, stop retrying and surface the reason.
        core.onExit = { [weak self] code, stderrText in
            guard let self, !self.quitting else { return }
            if !receivedShell {
                let reason = !startupError.isEmpty ? startupError : (!stderrText.isEmpty ? stderrText : "exit \(code)")
                self.showMessage("\(self.strings.startCoreFailed)\n\n\(reason)")
                return
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                guard let self, !self.quitting else { return }
                self.startCore()
            }
        }
        do {
            try core.start(
                executable: executable,
                directory: supportDirectory.path,
                version: version,
                licensesDir: licensesDir
            )
        } catch {
            showMessage(strings.startCoreFailed)
        }
    }

    private func handle(_ event: [String: Any]) {
        switch event["type"] as? String {
        case "shell":
            if let value = event["url"] as? String, let url = URL(string: value),
               url.scheme == "http", url.host == "127.0.0.1", url.port != nil {
                shellURL = url
                showShell()
            }
        case "error":
            showMessage((event["message"] as? String) ?? "")
        default:
            break
        }
    }

    private func showShell() {
        guard let url = shellURL else { return }
        pairingCamera?.finish("cancelled")
        tunnelPort = nil
        web.load(URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20))
    }

    private func showMessage(_ message: String) {
        let escaped = message
            .replacingOccurrences(of: "&", with: "&amp;")
            .replacingOccurrences(of: "<", with: "&lt;")
            .replacingOccurrences(of: ">", with: "&gt;")
            .replacingOccurrences(of: "\"", with: "&quot;")
            .replacingOccurrences(of: "'", with: "&#39;")
        web.loadHTMLString(
            "<meta name='color-scheme' content='light'>" +
            "<body style='margin:0;padding:24px;font:13.5px/1.5 -apple-system,system-ui,sans-serif;color:#7C8492;background:transparent;display:grid;place-items:center;text-align:center;height:100vh'><div>\(escaped)</div></body>",
            baseURL: nil
        )
    }

    // MARK: language

    private func applyLanguage(_ lang: String, pref: String?) {
        if let pref {
            if pref.isEmpty { UserDefaults.standard.removeObject(forKey: Self.prefLanguageKey) }
            else { UserDefaults.standard.set(pref, forKey: Self.prefLanguageKey) }
        }
        strings = Strings.forCode(lang)
        updateWindowTitle()
        buildMenu()
        updatePinButton()
    }

    /// The window is always titled with the app's name; which Android device is open shows inside the window.
    private func updateWindowTitle() {
        window?.title = strings.appName
    }

    // MARK: window

    private func buildMenu() {
        let menu = NSMenu()
        let item = NSMenuItem()
        menu.addItem(item)
        let app = NSMenu()
        app.addItem(withTitle: strings.settings, action: #selector(openSettings), keyEquivalent: ",")
        app.addItem(.separator())
        app.addItem(withTitle: strings.reload, action: #selector(reloadPage), keyEquivalent: "r")
        app.addItem(withTitle: strings.switchPhone, action: #selector(backToPhones), keyEquivalent: "[")
        app.addItem(.separator())
        app.addItem(withTitle: strings.quit, action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        item.submenu = app

        let editItem = NSMenuItem()
        menu.addItem(editItem)
        // Copy and paste reach the pages only through an Edit menu.
        let edit = NSMenu(title: strings.edit)
        edit.addItem(withTitle: strings.cut, action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        edit.addItem(withTitle: strings.copy, action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        edit.addItem(withTitle: strings.paste, action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        edit.addItem(withTitle: strings.selectAll, action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        editItem.submenu = edit

        let winItem = NSMenuItem()
        menu.addItem(winItem)
        let win = NSMenu(title: strings.windowMenu)
        win.addItem(withTitle: strings.minimize, action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")
        win.addItem(withTitle: strings.zoom, action: #selector(NSWindow.performZoom(_:)), keyEquivalent: "")
        win.addItem(.separator())
        let pinItem = NSMenuItem(title: strings.pin, action: #selector(togglePinned), keyEquivalent: "p")
        pinItem.keyEquivalentModifierMask = [.command, .shift]
        pinItem.state = (window?.level == .floating) ? .on : .off
        win.addItem(pinItem)
        pinMenuItem = pinItem
        winItem.submenu = win

        NSApp.mainMenu = menu
        NSApp.windowsMenu = win
    }

    private func buildWindow() {
        window = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 460, height: 660),
            styleMask: [.titled, .closable, .miniaturizable, .resizable],
            backing: .buffered, defer: false
        )
        updateWindowTitle()
        window.titlebarAppearsTransparent = true
        window.titlebarSeparatorStyle = .none
        window.backgroundColor = canvasColor
        window.appearance = NSApp.appearance
        window.delegate = self
        window.collectionBehavior.insert(.fullScreenPrimary)
        window.contentMinSize = NSSize(width: 300, height: 380)
        addPinButton()
        window.center()
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default()
        configuration.userContentController.add(self, name: "ddremote")
        configuration.userContentController.addUserScript(WKUserScript(
            source: "window.ddNativePairingQR = true",
            injectionTime: .atDocumentStart, forMainFrameOnly: true))
        configuration.preferences.isElementFullscreenEnabled = true
        web = WKWebView(frame: .zero, configuration: configuration)
        web.navigationDelegate = self
        web.uiDelegate = self
        web.setValue(false, forKey: "drawsBackground")
        window.contentView = web
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    private func addPinButton() {
        pinButton = TitlebarPinButton(frame: .zero)
        pinButton.onToggle = { [weak self] in self?.togglePinned() }
        let container = NSView(frame: NSRect(x: 0, y: 0, width: 42, height: 28))
        container.addSubview(pinButton)
        NSLayoutConstraint.activate([
            pinButton.centerYAnchor.constraint(equalTo: container.centerYAnchor),
            pinButton.trailingAnchor.constraint(equalTo: container.trailingAnchor, constant: -10),
        ])
        let accessory = NSTitlebarAccessoryViewController()
        accessory.view = container
        accessory.layoutAttribute = .right
        window.addTitlebarAccessoryViewController(accessory)
        updatePinButton()
    }

    @objc private func togglePinned() {
        let nextFloating = window.level != .floating
        window.level = nextFloating ? .floating : .normal
        updatePinButton()
    }

    private func updatePinButton() {
        guard let window, let pinButton else { return }
        let pinned = window.level == .floating
        pinButton.pinned = pinned
        pinButton.toolTip = pinned ? strings.unpinTip : strings.pinTip
        pinButton.setAccessibilityLabel(pinned ? strings.unpin : strings.pin)
        pinMenuItem?.state = pinned ? .on : .off
        pinMenuItem?.title = pinned ? strings.unpin : strings.pin
    }

    @objc private func openSettings() {
        web.evaluateJavaScript("window.ddOpenSettings && window.ddOpenSettings()", completionHandler: nil)
    }

    @objc private func reloadPage() { web.reload() }
    @objc private func backToPhones() {
        // The page goes back to its list itself; loading it again would reopen the last phone.
        web.evaluateJavaScript("window.ddShowPhones ? (window.ddShowPhones(), true) : false") { [weak self] result, _ in
            if (result as? Bool) != true { self?.showShell() }
        }
    }

    /// Like a mirrored phone: the window takes the picture's shape, plus the page's bar under it.
    private func fitWindow(width: CGFloat, height: CGFloat, bar: CGFloat) {
        guard width.isFinite, height.isFinite, width > 0, height > 0 else { return }
        let aspect = width / height
        let turned = screenAspect.map { ($0 > 1) != (aspect > 1) } ?? true
        let sameAspect = screenAspect.map { abs($0 - aspect) < 0.001 } ?? false
        if sameAspect, bar == barHeight { return }
        let content = window.contentRect(forFrameRect: window.frame)
        let pictureHeight = sameAspect ? content.width / aspect : content.height - barHeight
        screenAspect = aspect
        barHeight = bar
        guard !changingFullScreen, !window.styleMask.contains(.fullScreen) else { return }
        resizeToScreen(aspect: aspect, pictureHeight: turned ? nil : pictureHeight)
    }

    private var visibleFrame: NSRect {
        (window.screen ?? NSScreen.main)?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1440, height: 900)
    }

    private func pictureHeightLimits(aspect: CGFloat) -> ClosedRange<CGFloat> {
        let chrome = window.frame.height - window.contentRect(forFrameRect: window.frame).height
        let maximum = max(1, min(visibleFrame.height - chrome - barHeight, visibleFrame.width / aspect))
        let minimum = min(maximum, max(180, 238 / aspect))
        return minimum...maximum
    }

    private func fittedContentSize(pictureHeight: CGFloat, aspect: CGFloat) -> NSSize {
        let limits = pictureHeightLimits(aspect: aspect)
        let height = min(max(pictureHeight, limits.lowerBound), limits.upperBound)
        return NSSize(width: height * aspect, height: height + barHeight)
    }

    private func resizeToScreen(aspect: CGFloat, pictureHeight: CGFloat?) {
        let limits = pictureHeightLimits(aspect: aspect)
        window.contentMinSize = fittedContentSize(pictureHeight: limits.lowerBound, aspect: aspect)
        let preferred = pictureHeight ?? limits.upperBound * 0.94
        let size = fittedContentSize(pictureHeight: preferred, aspect: aspect)
        place(window.frameRect(forContentRect: NSRect(origin: .zero, size: size)), within: visibleFrame)
    }

    /// Back to an ordinary window for the app's own pages.
    private func releaseShape() {
        guard screenAspect != nil else { return }
        screenAspect = nil
        window.contentMinSize = NSSize(width: 300, height: 380)
        guard !changingFullScreen, !window.styleMask.contains(.fullScreen) else { return }
        place(window.frameRect(forContentRect: NSRect(x: 0, y: 0, width: 460, height: 660)), within: visibleFrame)
    }

    private func place(_ size: NSRect, within visible: NSRect) {
        let old = window.frame
        var frame = size
        frame.origin.x = max(visible.minX, min(old.midX - frame.width / 2, visible.maxX - frame.width))
        frame.origin.y = max(visible.minY, min(old.maxY - frame.height, visible.maxY - frame.height))
        window.setFrame(frame, display: true, animate: true)
    }

    func windowWillResize(_ sender: NSWindow, to frameSize: NSSize) -> NSSize {
        guard let aspect = screenAspect, !changingFullScreen, !sender.styleMask.contains(.fullScreen) else { return frameSize }
        let proposed = sender.contentRect(forFrameRect: NSRect(origin: .zero, size: frameSize)).size
        let current = sender.contentRect(forFrameRect: sender.frame).size
        // Follow whichever edge the user is dragging.
        let horizontal = abs(proposed.width - current.width) > abs(proposed.height - current.height)
        let height = horizontal ? proposed.width / aspect : proposed.height - barHeight
        let size = fittedContentSize(pictureHeight: height, aspect: aspect)
        return sender.frameRect(forContentRect: NSRect(origin: .zero, size: size)).size
    }

    func windowWillEnterFullScreen(_ notification: Notification) { changingFullScreen = true }
    func windowDidEnterFullScreen(_ notification: Notification) { changingFullScreen = false }
    func windowWillExitFullScreen(_ notification: Notification) { changingFullScreen = true }

    func windowDidExitFullScreen(_ notification: Notification) {
        changingFullScreen = false
        if let aspect = screenAspect {
            let width = window.contentRect(forFrameRect: window.frame).width
            resizeToScreen(aspect: aspect, pictureHeight: width / aspect)
        }
    }

    // MARK: security & pages

    private static func isTrustedUpdate(_ file: URL) -> Bool {
        var installed: SecStaticCode?
        var info: CFDictionary?
        guard SecStaticCodeCreateWithPath(Bundle.main.bundleURL as CFURL, [], &installed) == errSecSuccess,
              let installed,
              SecCodeCopySigningInformation(installed, SecCSFlags(rawValue: kSecCSSigningInformation), &info) == errSecSuccess,
              let team = (info as? [String: Any])?[kSecCodeInfoTeamIdentifier as String] as? String,
              team.range(of: #"\A[A-Z0-9]{10}\z"#, options: .regularExpression) != nil else { return false }
        let text = "anchor apple generic and certificate leaf[subject.OU] = \"\(team)\""
        var requirement: SecRequirement?
        var image: SecStaticCode?
        guard SecRequirementCreateWithString(text as CFString, [], &requirement) == errSecSuccess,
              let requirement,
              SecStaticCodeCreateWithPath(file as CFURL, [], &image) == errSecSuccess,
              let image else { return false }
        return SecStaticCodeCheckValidity(image, SecCSFlags(rawValue: kSecCSStrictValidate), requirement) == errSecSuccess
    }

    private func openUpdate(_ name: String) {
        guard name.range(of: #"\ADD-Remote-Controller-[0-9]+\.[0-9]+\.[0-9]+-macos-universal\.dmg\z"#, options: .regularExpression) != nil else {
            web.evaluateJavaScript("window.ddUpdateOpened?.('open_failed')", completionHandler: nil)
            return
        }
        let file = supportDirectory.appendingPathComponent("updates", isDirectory: true).appendingPathComponent(name)
        guard FileManager.default.fileExists(atPath: file.path) else {
            web.evaluateJavaScript("window.ddUpdateOpened?.('open_failed')", completionHandler: nil)
            return
        }
        let source = web.url
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let trusted = Controller.isTrustedUpdate(file)
            DispatchQueue.main.async { [weak self] in
                guard let self, self.web.url == source else { return }
                let result: String
                if !trusted { result = "invalid_publisher" }
                else if !NSApp.isActive { result = "ready" }
                else { result = NSWorkspace.shared.open(file) ? "opened" : "open_failed" }
                self.web.evaluateJavaScript("window.ddUpdateOpened?.('\(result)')", completionHandler: nil)
            }
        }
    }

    private func isAllowedExternalURL(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == "https",
              url.user == nil, url.password == nil,
              url.port == nil || url.port == 443,
              let host = url.host?.lowercased() else { return false }
        if host == "dd-remote.ybblab.com" { return true }
        if host == "github.com" {
            let raw = url.absoluteString.lowercased()
            if raw.contains("/..") || raw.contains("%2e") { return false }
            let path = url.standardized.path
            return path == "/ybblab/DD-Remote" || path.hasPrefix("/ybblab/DD-Remote/")
        }
        if host == "login.tailscale.com" || host.hasSuffix(".tailscale.com") { return true }
        return false
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse,
                 decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        decisionHandler(navigationResponse.canShowMIMEType ? .allow : .cancel)
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let url = navigationAction.request.url else {
            decisionHandler(.cancel)
            return
        }
        if url.absoluteString == "about:blank" {
            decisionHandler(.allow)
            return
        }
        let isMain = navigationAction.targetFrame?.isMainFrame ?? true
        if isMain {
            if url.scheme == "http", url.host == "127.0.0.1", let port = shellURL?.port, url.port == port {
                decisionHandler(.allow)
            } else {
                decisionHandler(.cancel)
            }
            return
        }
        // Embedded phone controller iframe may only load loopback proxy tunnels managed by ddremote-core.
        if url.scheme == "http", url.host == "127.0.0.1", let port = tunnelPort, url.port == port {
            decisionHandler(.allow)
        } else {
            decisionHandler(.cancel)
        }
    }

    private func isShellFrame(_ frame: WKFrameInfo) -> Bool {
        let origin = frame.securityOrigin
        return frame.isMainFrame && origin.protocol == "http" && origin.host == "127.0.0.1" && origin.port == shellURL?.port
    }

    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                 initiatedByFrame frame: WKFrameInfo, type: WKMediaCaptureType,
                 decisionHandler: @escaping (WKPermissionDecision) -> Void) {
        decisionHandler(.deny)
    }

    private func choosePairingImage(request: Int, prefix: String) {
        guard window.attachedSheet == nil else {
            reportPairingQR(request: request, status: "invalid", invitation: "")
            return
        }
        let panel = NSOpenPanel()
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = false
        panel.allowedContentTypes = [.png, .jpeg, .webP, .heic, .heif]
        panel.beginSheetModal(for: window) { [weak self] result in
            guard let self else { return }
            guard result == .OK, let imageURL = panel.url else {
                self.reportPairingQR(request: request, status: "cancelled", invitation: "")
                return
            }
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                let invitation = Controller.readPairingImage(imageURL, prefix: prefix)
                DispatchQueue.main.async {
                    self?.reportPairingQR(request: request, status: invitation == nil ? "invalid" : "found", invitation: invitation ?? "")
                }
            }
        }
    }

    private static func readPairingImage(_ url: URL, prefix: String) -> String? {
        guard let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size <= 32 * 1024 * 1024,
              let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return nil }
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                        kCGImageSourceCreateThumbnailWithTransform: true,
                                        kCGImageSourceThumbnailMaxPixelSize: 1920]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        let request = VNDetectBarcodesRequest()
        request.symbologies = [.qr]
        guard (try? VNImageRequestHandler(cgImage: image).perform([request])) != nil else { return nil }
        return request.results?.compactMap(\.payloadStringValue).first { $0.hasPrefix(prefix) }
    }

    private func startPairingCamera(request: Int, prefix: String) {
        guard pairingCamera == nil, window.attachedSheet == nil else {
            reportPairingQR(request: request, status: "unavailable", invitation: "")
            return
        }
        let scanner = PairingCamera(prefix: prefix) { [weak self] status, invitation in
            guard let self else { return }
            self.pairingCamera = nil
            self.reportPairingQR(request: request, status: status, invitation: invitation)
        }
        pairingCamera = scanner
        scanner.open(in: window, strings: strings)
    }

    private func reportPairingQR(request: Int, status: String, invitation: String) {
        guard !quitting else { return }
        web.callAsyncJavaScript("window.ddMacPairingQRResult?.(request, status, invitation)",
            arguments: ["request": request, "status": status, "invitation": invitation], in: nil,
            in: .page, completionHandler: nil)
    }

    private func isShellOrTunnelFrame(_ frame: WKFrameInfo) -> Bool {
        let origin = frame.securityOrigin
        guard origin.protocol == "http", origin.host == "127.0.0.1" else { return false }
        if frame.isMainFrame, let port = shellURL?.port, origin.port == port { return true }
        if !frame.isMainFrame, let port = tunnelPort, origin.port == port { return true }
        return false
    }

    func webView(_ webView: WKWebView, runOpenPanelWith parameters: WKOpenPanelParameters,
                 initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping ([URL]?) -> Void) {
        guard isShellOrTunnelFrame(frame), window.attachedSheet == nil else {
            completionHandler(nil)
            return
        }
        let panel = NSOpenPanel()
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = false
        panel.allowedContentTypes = [.png, .jpeg, .webP, .heic, .heif, .gif]
        panel.beginSheetModal(for: window) { result in
            if result == .OK, let url = panel.url { completionHandler([url]) }
            else { completionHandler(nil) }
        }
    }

    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        nil
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        // Strictly allow native bridge messages only from the main desktop shell frame on the exact loopback port.
        guard isShellFrame(message.frameInfo),
              let shellPort = shellURL?.port,
              let body = message.body as? [String: Any] else { return }
        switch body["type"] as? String {
        case "tunnel":
            tunnelPort = nil
            if let port = body["port"] as? Int, (1024...65535).contains(port), port != shellPort {
                tunnelPort = port
                web.evaluateJavaScript("window.ddTunnelReady?.(\(port))", completionHandler: nil)
            }
        case "screen":
            let width = (body["width"] as? NSNumber)?.doubleValue ?? 0
            let height = (body["height"] as? NSNumber)?.doubleValue ?? 0
            let bar = (body["bar"] as? NSNumber)?.doubleValue ?? 44
            fitWindow(width: width, height: height, bar: min(max(bar, 0), 120))
        case "pair", "plain":
            releaseShape()
            updateWindowTitle()
        case "phones":
            showShell()
        case "language":
            if let lang = body["lang"] as? String { applyLanguage(lang, pref: body["pref"] as? String) }
        case "open":
            if let value = body["url"] as? String, let url = URL(string: value), isAllowedExternalURL(url) {
                NSWorkspace.shared.open(url)
            }
        case "open_update":
            if let name = body["name"] as? String {
                openUpdate(name)
            }
        case "copy":
            if let value = body["text"] as? String, value.count <= 8192 {
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(value, forType: .string)
            }
        case "lan_qr_read":
            guard let request = body["request"] as? Int, let channel = body["channel"] as? String,
                  ["lan", "tailcat"].contains(channel) else { return }
            let prefix = "ddremote://\(channel)?"
            switch body["source"] as? String {
            case "camera": startPairingCamera(request: request, prefix: prefix)
            case "image": choosePairingImage(request: request, prefix: prefix)
            default: break
            }
        case "lan_qr_camera_cancel":
            pairingCamera?.finish("cancelled")
        default:
            break
        }
    }

    func webView(_ webView: WKWebView, runJavaScriptConfirmPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo,
                 completionHandler: @escaping (Bool) -> Void) {
        guard isShellFrame(frame) else { completionHandler(false); return }
        let box = NSAlert()
        box.messageText = message
        box.addButton(withTitle: strings.ok)
        box.addButton(withTitle: strings.cancel)
        completionHandler(box.runModal() == .alertFirstButtonReturn)
    }

    func webView(_ webView: WKWebView, runJavaScriptAlertPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo,
                 completionHandler: @escaping () -> Void) {
        guard isShellFrame(frame) else { completionHandler(); return }
        let box = NSAlert()
        box.messageText = message
        box.addButton(withTitle: strings.ok)
        box.runModal()
        completionHandler()
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if (error as NSError).code == NSURLErrorCancelled { return }
        // A phone that went away: back to the list, which says why.
        if let failing = (error as NSError).userInfo[NSURLErrorFailingURLErrorKey] as? URL, failing.port == shellURL?.port { return }
        if webView.url?.port != shellURL?.port { showShell() }
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { showShell() }
}

let application = NSApplication.shared
let controller = Controller()
application.delegate = controller
application.setActivationPolicy(.regular)
application.run()
