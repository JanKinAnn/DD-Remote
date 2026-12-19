// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Stores the access-password verifier and checks it only during first-time pairing.
 *
 * The verifier combines a salted PBKDF2 hash with [seal], a key held in Android Keystore. Password guesses are
 * serialized so slow PBKDF2 hashing also bounds CPU use. Failures are throttled per real peer source and globally;
 * they never remove an already paired device. Paired controllers authenticate afterwards with their device token.
 */
class AccessLock(
    private val read: () -> String,
    private val write: (String) -> Unit,
    private val seal: (ByteArray) -> ByteArray,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long,
    private val onChanged: () -> Unit = {},
) {
    sealed interface PairCheck {
        /** The password matched. Callers must still re-check their pairing window generation before creating a token. */
        data object Verified : PairCheck
        data class Wrong(val retryAfterMs: Long) : PairCheck
        data class Throttled(val retryAfterMs: Long) : PairCheck
        data object Unavailable : PairCheck
    }

    private data class SourceFailures(val count: Int, val blockedUntilMs: Long = 0L)

    private var state: JSONObject = runCatching { JSONObject(read()) }.getOrDefault(JSONObject())
    @Volatile private var passwordGeneration = 0L
    private val pairingLock = Any()
    private val sourceFailures = HashMap<String, SourceFailures>()
    private var globalFailures = 0
    private var globalWindowStartedMs = 0L
    private var globalBlockedUntilMs = 0L
    private val _isSet = MutableStateFlow(state.has(MAC))

    /** Whether a password is set, for pages on the phone. */
    val isSet: StateFlow<Boolean> = _isSet.asStateFlow()

    /** Sets or changes the password and clears pairing-attempt throttling; existing paired tokens are untouched. */
    fun set(password: String, initialOnly: Boolean = false) {
        require(problem(password) == null) { "password is too short or too easy to guess" }
        val next = verifier(password, JSONObject())
        synchronized(this) {
            check(!initialOnly || !state.has(MAC)) { "access password is already set" }
            passwordGeneration++
            save(next)
            onChanged()
        }
        synchronized(pairingLock) {
            sourceFailures.clear()
            globalFailures = 0
            globalBlockedUntilMs = 0L
            globalWindowStartedMs = 0L
        }
    }

    private fun verifier(password: String, next: JSONObject): JSONObject {
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        return next.put(SALT, encode(salt))
            .put(ITER, ITERATIONS)
            .put(MAC, encode(sealed(password, salt, ITERATIONS)))
            .put(NUMERIC, password.all { it in '0'..'9' })
    }

    /**
     * Checks [password] for a pairing request from [source]. Runs one PBKDF2 check at a time. A request that arrives
     * while its source or the global budget is cooling down is refused without hashing.
     */
    fun verifyForPairing(source: String, password: String): PairCheck = synchronized(pairingLock) {
        val cleanSource = source.take(128)
        val (currentState, generation) = synchronized(this) { state to passwordGeneration }
        if (!currentState.has(MAC)) return PairCheck.Unavailable

        val wall = wallClock()
        val mono = elapsed()
        expireOldThrottle(wall, mono)
        if (globalBlockedUntilMs > mono) {
            return PairCheck.Throttled((globalBlockedUntilMs - mono).coerceAtMost(MAX_RETRY_AFTER_MS))
        }
        val sourceWait = (sourceFailures[cleanSource]?.blockedUntilMs ?: 0L) - wall
        if (sourceWait > 0L) {
            return PairCheck.Throttled(sourceWait.coerceAtMost(MAX_RETRY_AFTER_MS))
        }

        if (mono - globalWindowStartedMs >= GLOBAL_WINDOW_MS) {
            globalWindowStartedMs = mono
            globalFailures = 0
        }
        val ok = password.codePointCount(0, password.length) <= MAX_LENGTH && matches(currentState, password)
        synchronized(this) {
            if (!state.has(MAC)) return PairCheck.Unavailable
            if (passwordGeneration != generation) return PairCheck.Unavailable
            if (ok) {
                if (state.optInt(ITER) < ITERATIONS) {
                    val next = verifier(password, JSONObject(state.toString()))
                    save(next)
                }
                sourceFailures.remove(cleanSource)
                return PairCheck.Verified
            }
        }

        globalFailures++
        if (globalFailures >= GLOBAL_MAX_FAILURES) {
            globalBlockedUntilMs = mono + GLOBAL_COOLDOWN_MS
            globalFailures = 0
            return PairCheck.Throttled(GLOBAL_COOLDOWN_MS)
        }
        val count = (sourceFailures[cleanSource]?.count ?: 0) + 1
        val wait = delayAfter(count)
        sourceFailures[cleanSource] = SourceFailures(count, wall + wait)
        return PairCheck.Wrong(wait.coerceAtMost(MAX_RETRY_AFTER_MS))
    }

    /** Goes up whenever the password changes, invalidating probes and in-flight pairing checks. */
    fun passwordVersion(): Long = passwordGeneration

    /** Clears expired blocks and failed counters when a fresh window opens after a cooldown. */
    @Synchronized
    fun onPairingWindowOpened() {
        val wall = wallClock()
        val mono = elapsed()
        expireOldThrottle(wall, mono)
        // A new UI window after all blocks have expired starts with a clean per-source budget. Active blocks remain.
        sourceFailures.entries.removeIf { it.value.blockedUntilMs <= wall && globalBlockedUntilMs <= mono }
    }

    private fun expireOldThrottle(wall: Long, mono: Long) {
        sourceFailures.entries.removeIf { it.value.blockedUntilMs > 0L && it.value.blockedUntilMs <= wall && it.value.count >= SOURCE_BACKOFF_START }
        if (globalBlockedUntilMs > 0L && globalBlockedUntilMs <= mono) {
            globalBlockedUntilMs = 0L
            globalFailures = 0
            globalWindowStartedMs = mono
        }
    }

    private fun matches(currentState: JSONObject, password: String): Boolean {
        val salt = runCatching { decode(currentState.getString(SALT)) }.getOrNull() ?: return false
        val expected = runCatching { decode(currentState.getString(MAC)) }.getOrNull() ?: return false
        val rounds = currentState.optInt(ITER).takeIf { it > 0 } ?: return false
        return MessageDigest.isEqual(expected, sealed(password, salt, rounds))
    }

    private fun sealed(password: String, salt: ByteArray, rounds: Int): ByteArray {
        val chars = Normalizer.normalize(password, Normalizer.Form.NFC).toCharArray()
        val spec = PBEKeySpec(chars, salt, rounds, 256)
        try {
            val stretched = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try {
                return seal(stretched)
            } finally {
                stretched.fill(0)
            }
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    private fun save(next: JSONObject) {
        write(next.toString())
        state = next
        _isSet.value = next.has(MAC)
    }

    /** Why a new password can't be used. */
    enum class Problem { LENGTH, SIMPLE }

    companion object {
        const val MIN_LENGTH = 6
        const val MAX_LENGTH = 64
        const val ITERATIONS = 600_000
        private const val SOURCE_BACKOFF_START = 5
        private const val GLOBAL_MAX_FAILURES = 20
        private const val GLOBAL_WINDOW_MS = 5 * 60_000L
        private const val GLOBAL_COOLDOWN_MS = 2 * 60_000L
        private const val MAX_RETRY_AFTER_MS = 10 * 60_000L
        private const val SALT = "salt"
        private const val ITER = "iter"
        private const val MAC = "mac"
        private const val NUMERIC = "numeric"

        /** What is wrong with [password] as a new access password, or null when it can be used. */
        fun problem(password: String): Problem? {
            if (password.codePointCount(0, password.length) > MAX_LENGTH) return Problem.LENGTH
            val normalized = Normalizer.normalize(password, Normalizer.Form.NFC)
            val length = normalized.codePointCount(0, normalized.length)
            if (length !in MIN_LENGTH..MAX_LENGTH || normalized.isBlank()) return Problem.LENGTH
            return if (isSimple(normalized.lowercase())) Problem.SIMPLE else null
        }

        /** Repeats, paired digits, runs like 123456 or fedcba, one keyboard row, or a password everyone tries first. */
        private fun isSimple(password: String): Boolean {
            val chars = password.codePoints().toArray()
            for (unit in 1..chars.size / 2) {
                if (chars.size % unit == 0 && chars.indices.all { chars[it] == chars[it % unit] }) return true
            }
            val steps = chars.toList().zipWithNext { a, b -> b - a }.toSet()
            if (steps == setOf(1) || steps == setOf(-1)) return true
            val digitsOnly = chars.all { it in '0'.code..'9'.code }
            if (digitsOnly) {
                // Reject two-digit-only codes like 111222 / 112211 and paired runs like 112233.
                if (chars.toSet().size <= 2) return true
                if (chars.size % 2 == 0 && (0 until chars.size step 2).all { chars[it] == chars[it + 1] }) return true
            }
            if (KEYBOARD_RUNS.any { it.contains(password) || it.reversed().contains(password) }) return true
            return password in COMMON
        }

        private val KEYBOARD_RUNS = listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm")
        private val COMMON = setOf(
            "password", "password1", "password123", "passw0rd", "iloveyou", "welcome", "welcome1", "admin123",
            "qwerty123", "qwer1234", "1q2w3e4r", "1q2w3e4r5t", "1qaz2wsx", "zaq12wsx", "q1w2e3r4", "a1b2c3d4",
            "abc123", "abc12345", "a123456", "a1234567", "aa123456", "qq123456", "woaini", "woaini1314",
            "520131", "5201314", "52013140", "131452", "131420", "13145200", "147258", "258369", "147852",
            "159753", "147258369", "123321", "123654", "654123", "102030", "123450",
            "123456789a", "12345678a", "1234qwer", "123qwe", "123abc", "abcd1234", "11223344", "12341234",
            "12344321", "87654321", "123454321", "11111111a",
            "monkey", "dragon", "letmein", "sunshine", "princess", "football", "baseball", "superman",
            "trustno1", "shadow", "master", "michael", "jennifer", "starwars", "whatever", "changeme",
        )

        /** Wait after the [count]th consecutive wrong password from one source. */
        fun delayAfter(count: Int): Long = when {
            count < SOURCE_BACKOFF_START -> 0L
            count == 5 -> 10_000L
            count == 6 -> 30_000L
            count == 7 -> 2 * 60_000L
            else -> MAX_RETRY_AFTER_MS
        }

        private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        private fun decode(text: String) = Base64.getUrlDecoder().decode(text)
    }
}