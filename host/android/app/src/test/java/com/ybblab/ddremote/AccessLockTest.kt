// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessLockTest {
    private val password = "Bl4ckbird!River-92"

    private fun lock(state: MutableList<String>, wall: () -> Long = { 100_000L }, mono: () -> Long = { 1_000L }): AccessLock =
        AccessLock(
            read = { state.firstOrNull().orEmpty() },
            write = { state.add(it); if (state.size > 1) state.removeAt(0) },
            seal = { bytes -> ByteArray(bytes.size) { (bytes[it].toInt() xor 0x5a).toByte() } },
            wallClock = wall,
            elapsed = mono,
        )

    @Test
    fun passwordRoundTripAndUnsetState() {
        var stored = ""
        val lock = AccessLock({ stored }, { stored = it }, { bytes -> bytes.reversedArray() }, elapsed = { 0L })
        assertEquals(AccessLock.PairCheck.Unavailable, lock.verifyForPairing("1.2.3.4", password))
        assertNull(AccessLock.problem(password))
        lock.set(password)
        assertTrue(lock.isSet.value)
        assertEquals(AccessLock.PairCheck.Verified, lock.verifyForPairing("1.2.3.4", password))
        assertNotNull(AccessLock.problem("123456"))
    }

    @Test
    fun wrongPasswordBackoffIsPerSourceAndCorrectPasswordStillWorksAfterWait() {
        val stored = ArrayList<String>()
        var wall = 100_000L
        var mono = 1_000L
        val lock = lock(stored, { wall }, { mono })
        lock.set(password)
        val wrong = "Wr0ng!Password-99"
        repeat(4) { i ->
            val check = lock.verifyForPairing("10.0.0.2", wrong)
            assertTrue("attempt $i: $check", check is AccessLock.PairCheck.Wrong && check.retryAfterMs == 0L)
        }
        val fifth = lock.verifyForPairing("10.0.0.2", wrong)
        assertEquals(AccessLock.PairCheck.Wrong(10_000L), fifth)
        assertTrue(lock.verifyForPairing("10.0.0.2", password) is AccessLock.PairCheck.Throttled)
        // Another source is not blocked by the first source's failures.
        assertEquals(AccessLock.PairCheck.Verified, lock.verifyForPairing("10.0.0.3", password))
        wall += 10_000L
        mono += 10_000L
        assertEquals(AccessLock.PairCheck.Verified, lock.verifyForPairing("10.0.0.2", password))
    }

    @Test
    fun changingPasswordInvalidatesOldPasswordWithoutDroppingThrottleLogic() {
        val stored = ArrayList<String>()
        val lock = lock(stored)
        lock.set(password)
        val next = "Sec0nd!Harbor-Wave-77"
        lock.set(next)
        assertTrue(lock.verifyForPairing("10.0.0.4", password) is AccessLock.PairCheck.Wrong)
        assertEquals(AccessLock.PairCheck.Verified, lock.verifyForPairing("10.0.0.4", next))
        assertTrue(lock.passwordVersion() > 0L)
    }
}