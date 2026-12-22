// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.app.Application
import com.ybblab.ddremote.adb.AdbPairingHost
import com.ybblab.ddremote.adb.AirModeNotificationController
import com.ybblab.ddremote.adb.AirModePairingManager
import com.ybblab.ddremote.adb.NetworkAdb
import com.ybblab.ddremote.adb.PairingLog
import com.ybblab.ddremote.access.Access
import com.ybblab.ddremote.rtc.RtcTransport
import com.ybblab.ddremote.tailnet.TailnetManager
import com.ybblab.ddremote.vault.KeystoreVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.security.SecureRandom

class RemoteApp : Application(), AdbPairingHost {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Per-process 256-bit secret shared over pipe with tsnet-helper to block other local apps on loopback. */
    val bridgeSecret: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    lateinit var bridge: EngineBridge
        private set
    lateinit var connectionLog: ConnectionLog
        private set
    lateinit var trust: TrustStore
        private set
    lateinit var lock: AccessLock
        private set
    lateinit var appPolicy: AppPolicyStore
        private set
    lateinit var sensitiveUse: SensitiveUseMonitor
        private set
    lateinit var access: Access
        private set
    internal val lan by lazy { LanAccess(this) }
    @Volatile private var bridgeServer: RemoteHttpServer? = null
    /** Actual loopback target of the running server that tunnel helpers should forward to, if any. */
    fun bridgeAddress(): String? = bridgeServer?.takeIf { it.isRunning() }?.bridgeAddress()
    internal fun onServerStarted(server: RemoteHttpServer) { bridgeServer = server }
    internal fun onServerClosed(server: RemoteHttpServer) { if (bridgeServer === server) bridgeServer = null }
    lateinit var rtc: RtcTransport
        private set
    lateinit var tailnet: TailnetManager
        private set
    lateinit var accountless: TailnetManager
        private set
    lateinit var easytier: EasyTierManager
        private set
    lateinit var networkAdb: NetworkAdb
        private set
    override lateinit var pairingManager: AirModePairingManager
        private set
    lateinit var accessController: com.ybblab.ddremote.access.AccessController
        private set
    lateinit var sessions: Sessions
        private set
    val inputDiagnostics = InputDiagnostics()
    private val uiPrefs by lazy { getSharedPreferences("ui", MODE_PRIVATE) }

    /** The guided setup was finished once; later the app opens on its home page. */
    var setupDone: Boolean
        get() = uiPrefs.getBoolean("setup_done", false)
        set(value) = uiPrefs.edit().putBoolean("setup_done", value).apply()

    /** Pictures a controller sent for the virtual home screen. */
    val customWallpapers by lazy { CustomWallpapers(this) }

    /**
     * The wallpaper of the isolated virtual home screen, chosen from the controller: one of the atmospheric presets,
     * or a saved picture (falling back to the default preset when that picture was deleted).
     */
    fun virtualWallpaperDrawable(): android.graphics.drawable.Drawable {
        val id = uiPrefs.getString("virtual_wallpaper", null)
        if (CustomWallpapers.isId(id)) customWallpapers.drawable(id!!)?.let { return it }
        return VirtualWallpaper.fromId(id).drawable()
    }

    override fun onCreate() {
        super.onCreate()
        access = Access(this)
        rtc = RtcTransport(this)
        tailnet = TailnetManager(this, bridgeSecret, bridgeAddress = { bridgeAddress() })
        val vaultDir = File(noBackupFilesDir, "vault")
        connectionLog = ConnectionLog(
            File(filesDir, "connection-log.sealed"),
            HardwareSeal("dd-remote-connection-log"),
            KeystoreVault(vaultDir, "connection-log"),
        )
        scope.launch(Dispatchers.IO) {
            runCatching { connectionLog.warmUp() }.onFailure {
                android.util.Log.w("DDRemote", "Could not index connection records", it)
            }
        }
        trust = TrustStore(this, connectionLog, KeystoreVault(vaultDir, "trusted-controllers"))
        accountless = TailnetManager(this, bridgeSecret, {
            trust.listDevices().map { it.accountlessKey }.filter { it.isNotEmpty() }.distinct()
        }, bridgeAddress = { bridgeAddress() })
        trust.addRevocationListener { accountless.syncAllowedControllers() }
        // The application context uses Android's default credential-encrypted storage.
        val lockPrefs = getSharedPreferences("access_lock", MODE_PRIVATE)
        lock = AccessLock(
            read = { lockPrefs.getString("state", "") ?: "" },
            write = { check(lockPrefs.edit().putString("state", it).commit()) },
            seal = HardwareSeal(
                "dd-remote-access-password",
                canResetBrokenKey = { lockPrefs.getString("state", "").isNullOrEmpty() },
            ),
            elapsed = android.os.SystemClock::elapsedRealtime,
            onChanged = { trust.invalidatePairingPolicy() },
        )
        appPolicy = AppPolicyStore(this)
        bridge = EngineBridge(this).apply { register() }
        sensitiveUse = SensitiveUseMonitor(this, connectionLog)
        bridge.addStateListener(sensitiveUse)
        val log = PairingLog(File(filesDir, "wireless-debugging.log"))
        pairingManager = AirModePairingManager(this, scope, AirModeNotificationController(this, log, R.drawable.ic_mark), log)
        networkAdb = NetworkAdb(this, scope, log)
        if (pairingManager.isPreviouslyPaired) pairingManager.reconnect(false)
        watchWifiForWirelessAdb()
        accessController = com.ybblab.ddremote.access.AccessController(access, pairingManager, networkAdb, scope)
        sessions = Sessions(this)
        easytier = EasyTierManager(this)
        tailnet.onPeerRejected = ::recordRejectedPeer
        scope.launch {
            lan.state.map { it.address }.distinctUntilChanged().collect { easytier.updateNetwork(it) }
        }
        // Tunnel helpers start only after RemoteService's server has bound its actual bridge port.
        keepRemoteOn()
    }

    @Volatile private var lastRejectedPeerAt = 0L

    private fun watchWifiForWirelessAdb() {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val request = android.net.NetworkRequest.Builder()
            .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val activeWifi = java.util.concurrent.ConcurrentHashMap.newKeySet<android.net.Network>()
        runCatching {
            cm.registerNetworkCallback(request, object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    activeWifi.add(network)
                    pairingManager.onWifiNetworkChanged("wifi_available", true)
                }

                override fun onLost(network: android.net.Network) {
                    activeWifi.remove(network)
                    pairingManager.onWifiNetworkChanged("wifi_lost", activeWifi.isNotEmpty())
                }
            })
        }
    }

    /** Another person's device in the tailnet tried the port; it is logged and shown like any refused connection. */
    private fun recordRejectedPeer() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastRejectedPeerAt != 0L && now - lastRejectedPeerAt < REJECTED_PEER_LOG_INTERVAL_MS) return
        lastRejectedPeerAt = now
        scope.launch(Dispatchers.IO) {
            runCatching {
                connectionLog.append(ConnectionLog.Type.AUTH_FAILED, org.json.JSONObject().put("transport", "tailnet_peer"))
            }
            SecurityAlerts.authFailed(this@RemoteApp)
        }
    }

    /** Keeps the session recovering automatically while the owner's Home switch is turned on. */
    private fun keepRemoteOn() {
        scope.launch {
            accessController.state.map { it.ready }.distinctUntilChanged().collect {
                if (it && sessions.enabled.value) sessions.retry()
            }
        }
        scope.launch {
            while (true) {
                if (sessions.enabled.value) sessions.keepOn()
                delay(KEEP_ON_MS)
            }
        }
    }

    private companion object {
        const val KEEP_ON_MS = 5_000L
        const val REJECTED_PEER_LOG_INTERVAL_MS = 10_000L
    }
}
