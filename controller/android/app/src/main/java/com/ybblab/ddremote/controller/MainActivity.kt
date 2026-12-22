// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote.controller

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Html
import android.util.Base64
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.ybblab.ddremote.controller.ddcore.Ddcore
import com.ybblab.ddremote.controller.ddcore.Host
import com.ybblab.ddremote.update.ApkInstaller
import com.ybblab.ddremote.update.stableReleaseVersion
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * The Android window around the shared core and pages, the counterpart of controller/macos: it starts the core
 * (linked in as a library), shows its pages and the phone's in a WebView, and does for the pages what only the
 * system can (controller/README.md lists the messages).
 */
class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private lateinit var frame: FrameLayout
    private lateinit var keys: SealedKeys
    private lateinit var network: NetworkWatch
    private val worker = Executors.newSingleThreadExecutor()
    private val apkInstaller by lazy { ApkInstaller(this) }
    private val prefs by lazy { getSharedPreferences("window", MODE_PRIVATE) }
    @Volatile private var shellUrl: Uri? = null
    @Volatile private var tunnelPort = 0
    private var listening = false
    private var showingMessage = false
    private var fullScreenView: View? = null
    private var fullScreenCallback: WebChromeClient.CustomViewCallback? = null
    private var lanDiscovery: LanDiscovery? = null
    private var remoteKeyboard = false
    private var keyboardInset = 0
    private var edgeToEdge = false
    private var publishedEdgeToEdge = false
    private var safeArea = IntArray(4) { -1 }
    private var statusBarRevision = 0L
    private var autoOrientationActive = false
    private var autoLandscapeTarget = false
    private var savedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var statusBarHidden = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        keys = SealedKeys(this)
        network = NetworkWatch(this)
        web = try {
            WebView(this)
        } catch (e: Exception) { // no usable WebView on this device
            setContentView(FrameLayout(this))
            android.app.AlertDialog.Builder(this).setMessage(R.string.no_webview).setOnDismissListener { finish() }.show()
            return
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            setContentView(FrameLayout(this))
            android.app.AlertDialog.Builder(this).setMessage(R.string.no_webview).setOnDismissListener { finish() }.show()
            return
        }
        frame = FrameLayout(this).apply { addView(web, FrameLayout.LayoutParams(-1, -1)) }
        setContentView(frame)
        if (savedInstanceState != null && savedInstanceState.getBoolean("dd_auto_orientation_active", false)) {
            autoOrientationActive = true
            autoLandscapeTarget = savedInstanceState.getBoolean("dd_landscape_target", false)
            savedOrientation = savedInstanceState.getInt("dd_saved_orientation", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
            requestedOrientation = if (autoLandscapeTarget) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (savedInstanceState != null) statusBarHidden = savedInstanceState.getBoolean("dd_status_bar_hidden", false)
        applySystemBars()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val typing = !remoteKeyboard && ime.bottom > bars.bottom
            if (edgeToEdge) {
                // Let the page paint behind the system bars and keep its controls inside the safe area.
                v.setPadding(0, 0, 0, if (typing) ime.bottom else 0)
                publishSafeArea(bars.top, bars.left, if (typing) 0 else bars.bottom, bars.right)
            } else {
                v.setPadding(bars.left, bars.top, bars.right, if (remoteKeyboard) bars.bottom else maxOf(bars.bottom, ime.bottom))
                publishSafeArea(0, 0, 0, 0)
            }
            val overlap = if (edgeToEdge && ime.bottom > bars.bottom) ime.bottom
                else (ime.bottom - bars.bottom).coerceAtLeast(0)
            if (keyboardInset != overlap) {
                keyboardInset = overlap
                publishKeyboardInset()
            }
            WindowInsetsCompat.CONSUMED
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(true) // so window.open asks, and is refused, instead of replacing the page
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }
        // An app, not a browser: keep text selection/paste working inside inputs, suppress callouts elsewhere.
        web.setOnLongClickListener {
            web.hitTestResult.type != WebView.HitTestResult.EDIT_TEXT_TYPE
        }
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.webViewClient = Client()
        web.webChromeClient = Chrome()
        useLightAppearance()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (fullScreenView != null) { web.webChromeClient?.onHideCustomView(); return }
                web.evaluateJavascript("window.ddBack ? window.ddBack() : false") { handled ->
                    if (isDestroyed || isFinishing) return@evaluateJavascript
                    if (handled != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })
        network.start()
        startCore()
    }


    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (isInMultiWindowMode && edgeToEdge) setEdgeToEdge(false)
        publishMultiWindow(isInMultiWindowMode)
    }

    override fun onResume() {
        super.onResume()
        if (::network.isInitialized) runWorker { network.publish() }
        if (::web.isInitialized && shellUrl != null && isShell(Uri.parse(web.url.orEmpty()))) {
            eval("window.ddRefreshState?.()")
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::frame.isInitialized) frame.post {
            applySystemBars()
            ViewCompat.requestApplyInsets(frame)
            publishSafeArea(force = true)
            publishKeyboardInset()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("dd_auto_orientation_active", autoOrientationActive)
        outState.putBoolean("dd_landscape_target", autoLandscapeTarget)
        outState.putInt("dd_saved_orientation", savedOrientation)
        outState.putBoolean("dd_status_bar_hidden", statusBarHidden)
    }

    override fun onDestroy() {
        if (isFinishing && autoOrientationActive) restoreAutoOrientation()
        lanDiscovery?.stop()
        lanDiscovery = null
        cameraRequest?.deny()
        cameraRequest = null
        pendingFileChooser?.onReceiveValue(null)
        pendingFileChooser = null
        if (::network.isInitialized) network.stop()
        if (isFinishing) runWorker { Ddcore.stop() }
        worker.shutdown()
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }

    private fun runWorker(task: () -> Unit) {
        if (worker.isShutdown) return
        try { worker.execute(task) } catch (_: RejectedExecutionException) {}
    }

    // ---- core

    private val host = object : Host {
        override fun loadKey(account: String): ByteArray = keys.load(account) ?: ByteArray(0)
        override fun saveKey(account: String, key: ByteArray) = keys.save(account, key)
        override fun deleteKey(account: String) = keys.delete(account)
        // Signing out or restarting ends the core; start it again cleanly.
        override fun restart() { runOnUiThread { if (!isDestroyed) startCore() } }
    }

    private fun startCore() {
        val dir = File(noBackupFilesDir, "tailnet")
        val licenses = File(filesDir, "licenses")
        runWorker {
            val result = runCatching {
                copyLicenses(licenses)
                network.publish()
                Ddcore.startWithNativeDir(dir.path, versionName(), licenses.path, apkInstaller.directory.path, deviceName(), "android", deviceModel(), "Android ${Build.VERSION.RELEASE}", applicationInfo.nativeLibraryDir, host)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.onSuccess { url ->
                    shellUrl = Uri.parse(url)
                    listen()
                    showShell()
                }.onFailure { showText(getString(R.string.start_core_failed, it.message.orEmpty())) }
            }
        }
    }

    private fun versionName(): String = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty()

    private fun deviceName(): String =
        Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    private fun deviceModel(): String {
        val maker = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        return if (Build.MODEL.startsWith(maker, ignoreCase = true)) Build.MODEL else "$maker ${Build.MODEL}"
    }

    /** The core lists and reads the licences as files. */
    private fun copyLicenses(dir: File) {
        dir.mkdirs()
        for (name in assets.list("licenses").orEmpty()) {
            assets.open("licenses/$name").use { input -> File(dir, name).outputStream().use { input.copyTo(it) } }
        }
    }

    private fun shellOrigin(): String? = shellUrl?.let { "${it.scheme}://${it.host}:${it.port}" }

    /** The pages' bridge: messages only from the app's own pages, on the core's loopback origin. */
    private fun listen() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val origin = shellOrigin() ?: return
        if (listening) WebViewCompat.removeWebMessageListener(web, "ddremote")
        WebViewCompat.addWebMessageListener(web, "ddremote", setOf(origin)) { _, message, source, isMainFrame, _ ->
            if (!isMainFrame || source.toString().trimEnd('/') != origin) return@addWebMessageListener
            val m = runCatching { JSONObject(message.data ?: return@addWebMessageListener) }.getOrNull() ?: return@addWebMessageListener
            onPageMessage(m)
        }
        listening = true
    }

    private fun showShell() {
        val url = shellUrl ?: return
        restoreAutoOrientation()
        tunnelPort = 0
        setRemoteKeyboard(false)
        setEdgeToEdge(false)
        showingMessage = false
        web.loadUrl(url.toString())
    }

    private fun showText(message: String) {
        showingMessage = true
        val html = "<meta name='color-scheme' content='light'><meta name='viewport' content='width=device-width'>" +
            "<body style='margin:0;padding:24px;font:15px/1.5 system-ui,sans-serif;color:#7C8492;background:transparent;" +
            "display:grid;place-items:center;text-align:center;height:100vh;box-sizing:border-box'><div>" +
            Html.escapeHtml(message) + "</div></body>"
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    private fun isShell(url: Uri?): Boolean =
        url != null && url.scheme == "http" && url.host == "127.0.0.1" && url.port == shellUrl?.port

    private fun isTunnel(url: Uri): Boolean = url.scheme == "http" && url.host == "127.0.0.1" &&
        tunnelPort != 0 && url.port == tunnelPort

    private fun isAllowedExternal(url: Uri): Boolean {
        if (!url.scheme.equals("https", ignoreCase = true)) return false
        if (!url.userInfo.isNullOrEmpty()) return false
        if (url.port != -1 && url.port != 443) return false
        val host = url.host?.lowercase().orEmpty()
        if (host == "dd-remote.ybblab.com") return true
        if (host == "github.com") {
            val raw = url.toString().lowercase()
            if (raw.contains("/..") || raw.contains("%2e")) return false
            val path = runCatching { URI(url.toString()).normalize().path }.getOrNull().orEmpty()
            return path == "/ybblab/DD-Remote" || path.startsWith("/ybblab/DD-Remote/")
        }
        return host == "login.tailscale.com" || host.endsWith(".tailscale.com")
    }

    private inner class Client : WebViewClient() {
        override fun onPageFinished(view: WebView, url: String) {
            if (isShell(Uri.parse(url))) {
                publishKeyboardInset()
                publishSafeArea(force = true)
                eval("window.ddOrientationCapability?.(true)")
                publishMultiWindow(isInMultiWindowMode)
            } else {
                restoreAutoOrientation()
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url
            if (request.isForMainFrame) return !isShell(url)
            return !isTunnel(url)
        }

        // Everything the pages load comes from the core on this device's loopback.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url
            if (isShell(url) || isTunnel(url)) return null
            return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), null)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
            // A phone that went away: back to the list, which says why.
            if (request.isForMainFrame && !showingMessage && !isShell(request.url)) showShell()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            recreate()
            return true
        }
    }

    private fun lanDiscoveryOrCreate(): LanDiscovery = lanDiscovery ?: LanDiscovery(this) { ip, port ->
        if (!isDestroyed && isShell(Uri.parse(web.url.orEmpty()))) {
            eval("window.ddLanFound?.(${JSONObject.quote(ip)}, $port)")
        }
    }.also { lanDiscovery = it }
    private var cameraRequest: PermissionRequest? = null
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraRequest?.let { request ->
            if (granted && isShell(request.origin) && isShell(Uri.parse(web.url.orEmpty()))) {
                request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
            } else request.deny()
        }
        cameraRequest = null
    }
    private fun decodeQrBitmap(uri: Uri): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val size = info.size
                check(size.width.toLong() * size.height <= 40_000_000)
                val scale = minOf(1.0, 960.0 / maxOf(size.width, size.height))
                decoder.setTargetSize(maxOf(1, (size.width * scale).toInt()), maxOf(1, (size.height * scale).toInt()))
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        check(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth.toLong() * bounds.outHeight <= 40_000_000)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 960) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: error("decode failed")
        val maxSide = maxOf(decoded.width, decoded.height)
        if (maxSide <= 960) return decoded
        val scale = 960.0 / maxSide
        val scaled = Bitmap.createScaledBitmap(decoded, maxOf(1, (decoded.width * scale).toInt()), maxOf(1, (decoded.height * scale).toInt()), true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private var pendingFileChooser: ValueCallback<Array<Uri>>? = null
    private val pickWebImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val callback = pendingFileChooser
        pendingFileChooser = null
        callback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
    }

    private val pickQrImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runWorker {
            val image = runCatching {
                val bitmap = decodeQrBitmap(uri)
                val bytes = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, bytes)
                bitmap.recycle()
                Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
            }.getOrDefault("")
            runOnUiThread {
                if (!isDestroyed && isShell(Uri.parse(web.url.orEmpty()))) eval("window.ddLanImage?.('$image')")
            }
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            if (!isShell(url?.let(Uri::parse))) { result?.cancel(); return true }
            return super.onJsAlert(view, url, message, result)
        }

        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            if (!isShell(url?.let(Uri::parse))) { result?.cancel(); return true }
            return super.onJsConfirm(view, url, message, result)
        }

        override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
            if (!isShell(url?.let(Uri::parse))) { result?.cancel(); return true }
            return super.onJsPrompt(view, url, message, defaultValue, result)
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            if (!isShell(request.origin) || !isShell(Uri.parse(web.url.orEmpty())) ||
                !request.resources.contentEquals(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) || cameraRequest != null) {
                request.deny()
                return
            }
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
            } else {
                cameraRequest = request
                cameraPermission.launch(Manifest.permission.CAMERA)
            }
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest) {
            if (cameraRequest === request) cameraRequest = null
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?,
        ): Boolean {
            if (filePathCallback == null) return false
            val current = webView?.url?.let(Uri::parse)
            if (!isShell(current) && (current == null || !isTunnel(current))) {
                filePathCallback.onReceiveValue(null)
                return false
            }
            pendingFileChooser?.onReceiveValue(null)
            pendingFileChooser = filePathCallback
            val launched = runCatching { pickWebImage.launch(arrayOf("image/*")) }.isSuccess
            if (!launched) {
                pendingFileChooser = null
                filePathCallback.onReceiveValue(null)
            }
            return launched
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean = false

        // The page's own full screen.
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (fullScreenView != null) {
                callback.onCustomViewHidden()
                return
            }
            fullScreenView = view
            fullScreenCallback = callback
            (window.decorView as FrameLayout).addView(view, FrameLayout.LayoutParams(-1, -1))
            WindowCompat.getInsetsController(window, window.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }

        override fun onHideCustomView() {
            fullScreenView?.let { (window.decorView as FrameLayout).removeView(it) }
            fullScreenView = null
            val cb = fullScreenCallback
            fullScreenCallback = null
            cb?.onCustomViewHidden()
            WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
            applySystemBars()
        }
    }

    private fun eval(script: String) = web.evaluateJavascript(script, null)

    private fun publishSafeArea(top: Int = safeArea[0], left: Int = safeArea[1], bottom: Int = safeArea[2], right: Int = safeArea[3],
                                force: Boolean = false) {
        val next = intArrayOf(top, left, bottom, right)
        if (next.any { it < 0 } || (!force && next.contentEquals(safeArea) && publishedEdgeToEdge == edgeToEdge)) return
        safeArea = next
        publishedEdgeToEdge = edgeToEdge
        val d = resources.displayMetrics.density
        eval("window.ddSafeArea?.({top:${top / d},left:${left / d},bottom:${bottom / d},right:${right / d},edgeToEdge:$edgeToEdge})")
    }

    private fun publishMultiWindow(active: Boolean) {
        if (::web.isInitialized && isShell(Uri.parse(web.url.orEmpty()))) {
            eval("window.ddMultiWindow?.($active)")
        }
    }

    private fun setEdgeToEdge(on: Boolean) {
        val effective = on && !isInMultiWindowMode
        if (edgeToEdge == effective) return
        edgeToEdge = effective
        statusBarRevision++
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !on
            isAppearanceLightNavigationBars = !on
        }
        ViewCompat.requestApplyInsets(frame)
    }

    private fun updateStatusBar(darkIcons: Boolean) {
        if (!edgeToEdge) return
        // Apply the icon colour when WebView has the matching background ready to draw.
        web.postVisualStateCallback(++statusBarRevision, object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (requestId != statusBarRevision || isDestroyed) return
                WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = darkIcons
            }
        })
    }

    private fun publishKeyboardInset() =
        eval("window.ddKeyboardInset?.(${keyboardInset / resources.displayMetrics.density})")

    // ---- view orientation: Android only; desktop shells ignore view_orientation and just reshape the picture.
    // During a remote session the page asks for the controller's physical screen shape; the status bar is hidden
    // while the remote picture fills the window, and shown again when the session or full-screen view ends.
    private fun applySystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (statusBarHidden) controller.hide(WindowInsetsCompat.Type.statusBars())
        else controller.show(WindowInsetsCompat.Type.statusBars())
    }

    private fun rememberOrientationBaseline() {
        if (autoOrientationActive) return
        autoOrientationActive = true
        savedOrientation = requestedOrientation
    }

    private fun applyViewOrientation(value: String) {
        when (value) {
            "landscape" -> {
                rememberOrientationBaseline()
                autoLandscapeTarget = true
                if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE) {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
                statusBarHidden = true
                applySystemBars()
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            "portrait" -> {
                rememberOrientationBaseline()
                autoLandscapeTarget = false
                if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                statusBarHidden = true
                applySystemBars()
            }
            "restore" -> restoreAutoOrientation()
        }
    }

    private fun restoreAutoOrientation() {
        statusBarHidden = false
        if (autoOrientationActive) {
            autoOrientationActive = false
            autoLandscapeTarget = false
            val target = savedOrientation
            if (requestedOrientation != target) requestedOrientation = target
        }
        applySystemBars()
        if (::frame.isInitialized) ViewCompat.requestApplyInsets(frame)
    }

    private fun setRemoteKeyboard(enabled: Boolean) {
        if (remoteKeyboard == enabled) return
        remoteKeyboard = enabled
        ViewCompat.requestApplyInsets(frame)
    }

    // ---- the pages' messages

    private fun onPageMessage(m: JSONObject) {
        when (m.optString("type")) {
            "tunnel" -> {
                val port = m.optInt("port")
                tunnelPort = port.takeIf { it in 1024..65535 && it != shellUrl?.port } ?: 0
                if (tunnelPort != 0) eval("window.ddTunnelReady?.($tunnelPort)")
            }
            // While a phone is shown the screen stays on, as when holding the phone itself.
            "screen" -> {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                setEdgeToEdge(m.optBoolean("edgeToEdge"))
            }
            "status_bar" -> updateStatusBar(m.optBoolean("darkIcons"))
            "system_bars" -> {
                statusBarHidden = !m.optBoolean("visible", true)
                applySystemBars()
                ViewCompat.requestApplyInsets(frame)
            }
            "view_orientation" -> applyViewOrientation(m.optString("value", "restore"))
            "pair", "plain" -> {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                setRemoteKeyboard(false)
                restoreAutoOrientation()
                setEdgeToEdge(false)
            }
            "haptic" -> frame.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            "remote_keyboard" -> {
                setRemoteKeyboard(m.optBoolean("active"))
                val controller = WindowCompat.getInsetsController(window, web)
                if (m.optBoolean("dismiss")) controller.hide(WindowInsetsCompat.Type.ime())
                else if (m.optBoolean("show")) controller.show(WindowInsetsCompat.Type.ime())
            }
            "phones" -> showShell()
            "lan_discover" -> lanDiscoveryOrCreate().browse()
            "lan_qr_file" -> if (runCatching { pickQrImage.launch(arrayOf("image/*")) }.isFailure) {
                eval("window.ddLanImage?.('')")
            }
            "language" -> prefs.edit().putString("language", m.optString("pref", m.optString("lang"))).apply()
            "open" -> Uri.parse(m.optString("url")).takeIf(::isAllowedExternal)?.let { url ->
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE)) }
            }
            "open_update" -> openUpdate(m.optString("name"), m.optString("version"))
            "copy" -> m.optString("text").takeIf { it.isNotEmpty() && it.length <= 8192 }?.let {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("DD-Remote", it))
            }
        }
    }

    private fun openUpdate(name: String, version: String) {
        if (!stableReleaseVersion.matches(version) || name != "DD-Remote-Controller-$version-android.apk") {
            eval("window.ddUpdateOpened?.('open_failed')")
            return
        }
        val apk = File(apkInstaller.directory, name)
        val fromShell = shellUrl
        runWorker {
            val verified = apkInstaller.verifies(apk, version)
            val exists = apk.isFile
            if (!verified && exists) apk.delete()
            runOnUiThread {
                if (isDestroyed || fromShell != shellUrl || !isShell(Uri.parse(web.url.orEmpty()))) return@runOnUiThread
                val result = when {
                    !exists -> "open_failed"
                    !verified -> "invalid_apk"
                    !hasWindowFocus() -> "ready"
                    !apkInstaller.canInstall -> if (apkInstaller.requestPermission()) "permission" else "open_failed"
                    apkInstaller.open(apk) -> "opened"
                    else -> "open_failed"
                }
                eval("window.ddUpdateOpened?.('$result')")
            }
        }
    }

    // ---- appearance: DD-Remote has one light appearance. The pages draw themselves; the window matches their
    // canvas (design/ui.css) and the system bars show dark icons over it.

    private fun useLightAppearance() {
        val canvas = Color.rgb(0xF5, 0xF6, 0xF8)
        window.decorView.setBackgroundColor(canvas)
        if (::web.isInitialized) web.setBackgroundColor(canvas)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
    }

}
