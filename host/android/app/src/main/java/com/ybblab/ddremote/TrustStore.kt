// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.ybblab.ddremote.vault.Sealer
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Stores named controller credential hashes in private, non-backed-up preferences, sealed by [cipher] so the list
 * of paired devices is ciphertext outside this app, and writes every pairing, refusal and removal to the
 * connection log.
 */
class TrustStore(
    context: Context,
    private val log: ConnectionLog,
    private val cipher: Sealer,
    preferencesName: String = "trusted_controllers",
) {
    fun interface RevocationListener {
        fun onRevoked(deviceId: String?)
    }

    /** A pairing window as shown on the phone: its generation and wall-clock expiry. */
    data class WindowInfo(val generation: Long, val expiresAtMs: Long)

    private val appContext = context.applicationContext ?: context
    private val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private val listeners = CopyOnWriteArraySet<RevocationListener>()
    private val registry = PairingRegistry(
        now = SystemClock::elapsedRealtime,
        loadRaw = {
            preferences.getString(KEY_DEVICES, null)?.let { sealed -> cipher.openText(sealed).also { check(it.isNotBlank()) } } ?: ""
        },
        saveRaw = { check(preferences.edit().putString(KEY_DEVICES, cipher.sealText(it)).commit()) },
    )

    init {
        // An earlier build kept this list in the clear; it is dropped, never read.
        if (preferences.contains(CLEAR_DEVICES)) preferences.edit().remove(CLEAR_DEVICES).commit()
    }
    private val _version = MutableStateFlow(0)
    private val _trustedEnvironment = MutableStateFlow(preferences.getBoolean(KEY_TRUSTED_ENVIRONMENT, false))
    @Volatile private var lastRefusalLogMs = 0L
    @Volatile private var lastKeyMismatchLogMs = 0L
    @Volatile private var policyVersion = 0L

    /** Goes up whenever the list of devices changes, so pages showing it read it again. */
    val version: StateFlow<Int> = _version.asStateFlow()

    /**
     * Whether pairing in a trusted environment may skip the access password. Off by default and only changed by the
     * owner; the app never guesses from the network whether an environment is trusted.
     */
    val trustedEnvironment: StateFlow<Boolean> = _trustedEnvironment.asStateFlow()

    fun setTrustedEnvironment(enabled: Boolean) {
        if (preferences.edit().putBoolean(KEY_TRUSTED_ENVIRONMENT, enabled).commit()) {
            _trustedEnvironment.value = enabled
            invalidatePairingPolicy()
        }
    }

    /** Whether a pairing window is open, its generation and expiry; also reports an expired/closed window as null. */
    fun pairingWindowInfo(): WindowInfo? = pairingWindow()

    /** Increments the pairing policy version and closes any window, invalidating probes from before the change. */
    fun invalidatePairingPolicy() {
        policyVersion++
        registry.cancelWindow()
    }

    fun pairingPolicyVersion(): Long = policyVersion

    /** Human-readable reason when no window is open: "expired" or "closed". */
    fun windowUnavailableReason(): String = when (registry.lastWindowEnd()) {
        PairingRegistry.WindowEnd.EXPIRED -> "expired"
        else -> "closed"
    }

    fun addRevocationListener(listener: RevocationListener) {
        listeners.add(listener)
    }

    fun removeRevocationListener(listener: RevocationListener) {
        listeners.remove(listener)
    }

    /** Opens a new five-minute pairing window and returns it. */
    fun beginPairingWindow(): WindowInfo = publish(registry.beginWindow())

    /** Replaces the open window with a fresh five-minute one. */
    fun refreshPairingWindow(): WindowInfo = publish(registry.beginWindow())

    /** Closes the pairing window; any in-flight verification can no longer create a device. */
    fun cancelPairingWindow() {
        registry.cancelWindow()
    }

    /** The current open window, or null when closed or expired. */
    fun pairingWindow(): WindowInfo? = registry.windowState()?.let { state ->
        val remaining = (state.expiresAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        WindowInfo(state.generation, System.currentTimeMillis() + remaining)
    }

    private fun publish(state: PairingRegistry.WindowState): WindowInfo {
        val remaining = (state.expiresAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        return WindowInfo(state.generation, System.currentTimeMillis() + remaining)
    }

    fun recordKeyMismatch(info: PairingRegistry.DeviceInfo) {
        val cleanName = PairingRegistry.sanitizeField(info.name)
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyMismatchLogMs >= KEY_MISMATCH_LOG_INTERVAL_MS) {
            lastKeyMismatchLogMs = now
            log.append(
                ConnectionLog.Type.PAIR_REFUSED,
                JSONObject()
                    .put("reason", "key_mismatch").put("triesLeft", 0)
                    .put("device", refusalDevice(info))
            )
        }
        SecurityAlerts.pairRefused(appContext, cleanName, "key_mismatch", 0)
    }

    /** Records a refused pairing attempt, throttled so probing cannot flood the connection log. */
    fun recordPairingRefusal(info: PairingRegistry.DeviceInfo, reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRefusalLogMs >= REFUSAL_LOG_INTERVAL_MS) {
            lastRefusalLogMs = now
            runCatching {
                log.append(
                    ConnectionLog.Type.PAIR_REFUSED,
                    JSONObject().put("reason", reason).put("triesLeft", 0).put("device", refusalDevice(info))
                )
            }
        }
    }

    private fun refusalDevice(info: PairingRegistry.DeviceInfo): JSONObject = JSONObject()
        .put("name", PairingRegistry.sanitizeField(info.name))
        .put("platform", PairingRegistry.sanitizeField(info.platform))
        .put("model", PairingRegistry.sanitizeField(info.model))
        .put("client", PairingRegistry.sanitizeField(info.client))

    internal fun pairApprovedController(info: PairingRegistry.DeviceInfo, via: PairingRegistry.Via, peer: String): String {
        val result = registry.addDevice(info, via, peer)
        recordPaired(result, via)
        return result.token
    }

    /**
     * Creates a controller token for [generation] only when that exact window is still open and unused, then closes
     * it. Returns null when the window was cancelled, refreshed, expired or already used.
     */
    fun consumePairingWindow(
        generation: Long,
        info: PairingRegistry.DeviceInfo,
        via: PairingRegistry.Via,
        accountlessKey: String = "",
        policyValid: () -> Boolean = { true },
    ): PairingRegistry.PairResult? {
        val result = registry.consumeWindow(generation, info, via, accountlessKey, policyValid) ?: return null
        recordPaired(result, via)
        return result
    }

    private fun recordPaired(result: PairingRegistry.PairResult, via: PairingRegistry.Via) {
        log.append(
            ConnectionLog.Type.PAIRED,
            JSONObject().put("device", ConnectionLog.device(result.device)).put("via", via.wire)
        )
        SecurityAlerts.paired(appContext, result.device.name)
        _version.value++
    }

    fun authenticate(token: String): PairingRegistry.TrustedDevice? = registry.authenticate(token)
    fun accepts(token: String): Boolean = registry.accepts(token)
    fun touch(deviceId: String) = registry.touch(deviceId)
    fun storageAvailable() = registry.storageAvailable()
    fun listDevices(): List<PairingRegistry.TrustedDevice> = registry.listDevices()
    fun device(deviceId: String): PairingRegistry.TrustedDevice? = registry.device(deviceId)

    fun rename(deviceId: String, name: String) {
        if (registry.rename(deviceId, name)) _version.value++
    }

    fun revokeDevice(deviceId: String): Boolean {
        val removed = registry.revokeDevice(deviceId) ?: return false
        announceRevocation(deviceId)
        writeRevocationLog(ConnectionLog.Type.REMOVED, JSONObject().put("device", ConnectionLog.device(removed)))
        return true
    }

    fun revokeAll() {
        val removed = registry.revokeAll()
        announceRevocation(null)
        writeRevocationLog(ConnectionLog.Type.REMOVED_ALL, JSONObject().put("count", removed.size))
    }

    private fun announceRevocation(deviceId: String?) {
        listeners.forEach { listener ->
            runCatching { listener.onRevoked(deviceId) }.onFailure {
                android.util.Log.e("DDRemote", "Could not complete a revocation listener", it)
            }
        }
        _version.value++
    }

    private fun writeRevocationLog(type: String, fields: JSONObject) {
        runCatching { log.append(type, fields) }.onFailure {
            android.util.Log.e("DDRemote", "Could not record a pairing revocation", it)
        }
    }

    private companion object {
        const val KEY_DEVICES = "devices_sealed"
        const val CLEAR_DEVICES = "devices_json"
        const val KEY_TRUSTED_ENVIRONMENT = "trusted_environment_pairing"
        const val REFUSAL_LOG_INTERVAL_MS = 5_000L
        const val KEY_MISMATCH_LOG_INTERVAL_MS = 30_000L
    }
}
