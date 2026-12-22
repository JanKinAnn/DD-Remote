// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Expiring pairing window and per-device revocable controller credentials.
 *
 * The pairing window is opened only while the owner is looking at the pairing page. It accepts a single successful
 * pairing after the controller proves the on-screen TLS key fingerprint and, unless the trusted-environment option is
 * enabled, the access password checked by [AccessLock]. [now] is a monotonic clock used for expiry;
 * [wallClock] stamps when a device was paired and last seen, which the phone shows as dates.
 */
class PairingRegistry(
    private val now: () -> Long,
    private val loadRaw: () -> String,
    private val saveRaw: (String) -> Unit,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    /** What a controller says about itself when it pairs. Every field may be empty. */
    data class DeviceInfo(
        val name: String = "",
        val platform: String = "",
        val model: String = "",
        val os: String = "",
        val client: String = "",
    )

    /** How the controller reached this phone. CODE is kept only to read old paired-device records. */
    enum class Via(val wire: String) {
        CODE("code"), LINK("link"), QR("qr"), IP("ip");

        companion object {
            fun of(wire: String?): Via = entries.firstOrNull { it.wire == wire } ?: IP
        }
    }

    data class TrustedDevice(
        val id: String,
        val name: String,
        val tokenHash: String,
        val pairedAtMs: Long,
        val lastSeenAtMs: Long,
        val platform: String = "",
        val model: String = "",
        val os: String = "",
        val client: String = "",
        val via: Via = Via.CODE,
        val accountlessKey: String = "",
    )

    data class PairResult(val id: String, val name: String, val token: String, val device: TrustedDevice)

    /** An open pairing window. [generation] changes on every begin, refresh, cancel and successful pairing. */
    data class WindowState(val generation: Long, val expiresAtMs: Long)

    private var windowGeneration = 0L
    private var windowExpiresAt = 0L
    private var windowOpen = false
    private var windowEnded = WindowEnd.CLOSED

    enum class WindowEnd { EXPIRED, CLOSED, CONSUMED }

    /** Why the last window ended, for telling an expired window from one that was never opened or was cancelled. */
    @Synchronized
    fun lastWindowEnd(): WindowEnd = windowEnded

    /** Opens a fresh five-minute pairing window, replacing any previous one. */
    @Synchronized
    fun beginWindow(): WindowState {
        windowGeneration++
        windowOpen = true
        windowExpiresAt = now() + PAIRING_WINDOW_MS
        return WindowState(windowGeneration, windowExpiresAt)
    }

    /** Closes any open pairing window and invalidates requests that were using its generation. */
    @Synchronized
    fun cancelWindow() {
        if (!windowOpen) return
        windowOpen = false
        windowExpiresAt = 0L
        windowGeneration++
        windowEnded = WindowEnd.CLOSED
    }

    /** The current open window, clearing it on expiry; null when pairing is not currently available. */
    @Synchronized
    fun windowState(): WindowState? {
        if (!windowOpen) return null
        if (now() >= windowExpiresAt) {
            windowOpen = false
            windowExpiresAt = 0L
            windowGeneration++
            windowEnded = WindowEnd.EXPIRED
            return null
        }
        return WindowState(windowGeneration, windowExpiresAt)
    }

    /**
     * Creates a device only if [generation] still names the current unexpired, unconsumed window and
     * [policyValid] still holds while holding the registry lock.
     */
    @Synchronized
    fun consumeWindow(
        generation: Long,
        info: DeviceInfo,
        via: Via,
        accountlessKey: String = "",
        policyValid: () -> Boolean = { true },
    ): PairResult? {
        val current = windowState() ?: return null
        if (current.generation != generation || !policyValid()) return null
        val devices = readDevices() ?: return null
        val result = addDeviceLocked(info, via, accountlessKey, devices)
        windowOpen = false
        windowExpiresAt = 0L
        windowGeneration++
        windowEnded = WindowEnd.CONSUMED
        return result
    }

    /** Called by the Tailcat pairing listener after the owner approves its authenticated peer. */
    @Synchronized
    internal fun addDevice(info: DeviceInfo, via: Via, accountlessKey: String): PairResult =
        addDeviceLocked(info, via, accountlessKey, checkNotNull(readDevices()) { "Pairing storage unavailable" })

    private fun addDeviceLocked(info: DeviceInfo, via: Via, accountlessKey: String, devices: List<TrustedDevice>): PairResult {
        val token = randomValue(32)
        val timestamp = wallClock()
        val device = TrustedDevice(
            id = randomValue(9),
            name = sanitizeName(info.name),
            tokenHash = hash(token),
            pairedAtMs = timestamp,
            lastSeenAtMs = timestamp,
            platform = sanitizeField(info.platform),
            model = sanitizeField(info.model),
            os = sanitizeField(info.os),
            client = sanitizeField(info.client),
            via = via,
            accountlessKey = accountlessKey,
        )
        writeDevices(devices + device)
        return PairResult(device.id, device.name, token, device)
    }

    @Synchronized
    fun authenticate(token: String): TrustedDevice? {
        if (token.length !in 32..128) return null
        val candidate = hash(token).toByteArray(Charsets.US_ASCII)
        return readDevices()?.firstOrNull {
            MessageDigest.isEqual(it.tokenHash.toByteArray(Charsets.US_ASCII), candidate)
        }
    }

    @Synchronized
    fun accepts(token: String): Boolean = authenticate(token) != null

    @Synchronized
    fun touch(deviceId: String) {
        val current = wallClock()
        var changed = false
        val updated = (readDevices() ?: return).map { device ->
            if (device.id == deviceId && current - device.lastSeenAtMs >= 15_000L) {
                changed = true
                device.copy(lastSeenAtMs = current)
            } else {
                device
            }
        }
        if (changed) writeDevices(updated)
    }

    @Synchronized
    fun listDevices(): List<TrustedDevice> = readDevices().orEmpty().sortedByDescending { it.lastSeenAtMs }

    @Synchronized
    fun storageAvailable(): Boolean = readDevices() != null

    @Synchronized
    fun device(deviceId: String): TrustedDevice? = readDevices()?.firstOrNull { it.id == deviceId }

    @Synchronized
    fun rename(deviceId: String, rawName: String): Boolean {
        val devices = readDevices() ?: return false
        if (devices.none { it.id == deviceId }) return false
        writeDevices(devices.map { if (it.id == deviceId) it.copy(name = sanitizeName(rawName)) else it })
        return true
    }

    @Synchronized
    fun revokeDevice(deviceId: String): TrustedDevice? {
        val devices = readDevices() ?: return null
        val removed = devices.firstOrNull { it.id == deviceId } ?: return null
        writeDevices(devices - removed)
        return removed
    }

    @Synchronized
    fun revokeAll(): List<TrustedDevice> {
        windowOpen = false
        windowExpiresAt = 0L
        windowGeneration++
        windowEnded = WindowEnd.CLOSED
        val devices = readDevices().orEmpty()
        writeDevices(emptyList())
        return devices
    }

    private var cachedDevices: List<TrustedDevice>? = null

    private fun readDevices(): List<TrustedDevice>? {
        cachedDevices?.let { return it }
        return runCatching {
            val raw = loadRaw().trim()
            if (raw.isEmpty()) return@runCatching emptyList<TrustedDevice>()
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val id = obj.optString("id")
                    val hash = obj.optString("tokenHash")
                    if (id.isNotEmpty() && hash.isNotEmpty()) {
                        add(
                            TrustedDevice(
                                id = id,
                                name = obj.optString("name", DEFAULT_DEVICE_NAME),
                                tokenHash = hash,
                                pairedAtMs = wallTime(obj.optLong("pairedAtMs", 0L)),
                                lastSeenAtMs = wallTime(obj.optLong("lastSeenAtMs", 0L)),
                                platform = obj.optString("platform"),
                                model = obj.optString("model"),
                                os = obj.optString("os"),
                                client = obj.optString("client"),
                                via = Via.of(obj.optString("via")),
                                accountlessKey = obj.optString("accountlessKey"),
                            )
                        )
                    }
                }
            }
        }.getOrNull()?.also { cachedDevices = it }
    }

    /**
     * A stored date, or 0 when unknown. Records written before dates used the wall clock counted from the phone's
     * boot instead; those small numbers are not dates and read as unknown.
     */
    private fun wallTime(value: Long): Long = if (value >= EARLIEST_DATE_MS) value else 0L

    private fun writeDevices(devices: List<TrustedDevice>) {
        val array = JSONArray()
        devices.forEach { d ->
            array.put(
                JSONObject()
                    .put("id", d.id)
                    .put("name", d.name)
                    .put("tokenHash", d.tokenHash)
                    .put("pairedAtMs", d.pairedAtMs)
                    .put("lastSeenAtMs", d.lastSeenAtMs)
                    .put("platform", d.platform)
                    .put("model", d.model)
                    .put("os", d.os)
                    .put("client", d.client)
                    .put("via", d.via.wire)
                    .put("accountlessKey", d.accountlessKey)
            )
        }
        saveRaw(array.toString())
        cachedDevices = devices
    }

    private fun randomValue(bytes: Int): String = ByteArray(bytes).also(random::nextBytes).let {
        Base64.getUrlEncoder().withoutPadding().encodeToString(it)
    }

    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    companion object {
        const val PAIRING_WINDOW_MS = 5 * 60_000L
        private const val EARLIEST_DATE_MS = 1_577_836_800_000L // 2020-01-01
        private const val DEFAULT_DEVICE_NAME = "Controller"

        fun sanitizeName(raw: String?): String = sanitizeField(raw).ifEmpty { DEFAULT_DEVICE_NAME }

        fun sanitizeField(raw: String?): String = raw.orEmpty()
            .replace(Regex("[\\p{Cntrl}]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(48)
    }
}
