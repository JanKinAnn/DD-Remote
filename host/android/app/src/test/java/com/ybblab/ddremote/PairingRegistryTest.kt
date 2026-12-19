// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingRegistryTest {
    private class Harness {
        var time = 1_000L
        var stored = ""
        val registry = PairingRegistry(
            now = { time },
            loadRaw = { stored },
            saveRaw = { stored = it },
            wallClock = { 10_000L },
        )
    }

    @Test
    fun windowExpiresAfterFiveMinutes() {
        val h = Harness()
        val window = h.registry.beginWindow()
        assertEquals(window, h.registry.windowState())
        h.time += 5 * 60_000L
        assertNull(h.registry.windowState())
        assertEquals(PairingRegistry.WindowEnd.EXPIRED, h.registry.lastWindowEnd())
        assertNull(h.registry.consumeWindow(window.generation, PairingRegistry.DeviceInfo(), PairingRegistry.Via.IP))
    }

    @Test
    fun refreshInvalidatesOldGenerationAndCancelClosesWindow() {
        val h = Harness()
        val first = h.registry.beginWindow()
        val second = h.registry.beginWindow()
        assertTrue(second.generation > first.generation)
        assertNull(h.registry.consumeWindow(first.generation, PairingRegistry.DeviceInfo(), PairingRegistry.Via.IP))
        assertNotNull(h.registry.windowState())
        h.registry.cancelWindow()
        assertNull(h.registry.windowState())
        assertEquals(PairingRegistry.WindowEnd.CLOSED, h.registry.lastWindowEnd())
    }

    @Test
    fun pairingConsumesWindowExactlyOnceAndRevocationInvalidatesToken() {
        val h = Harness()
        val window = h.registry.beginWindow()
        val result = h.registry.consumeWindow(
            window.generation,
            PairingRegistry.DeviceInfo(name = "Laptop", platform = "windows"),
            PairingRegistry.Via.IP,
        )
        assertNotNull(result)
        assertNull(h.registry.windowState())
        assertEquals(PairingRegistry.WindowEnd.CONSUMED, h.registry.lastWindowEnd())
        assertNull(h.registry.consumeWindow(window.generation, PairingRegistry.DeviceInfo(), PairingRegistry.Via.IP))
        assertTrue(h.registry.accepts(result!!.token))
        assertFalse(h.registry.accepts("wrong"))
        val device = h.registry.authenticate(result.token)
        assertEquals("Laptop", device?.name)
        assertTrue(h.registry.revokeDevice(result.id) != null)
        assertFalse(h.registry.accepts(result.token))
    }

    @Test
    fun rejectedPolicyDoesNotCreateDeviceOrConsumeWindow() {
        val h = Harness()
        val window = h.registry.beginWindow()
        val none = h.registry.consumeWindow(window.generation, PairingRegistry.DeviceInfo(), PairingRegistry.Via.QR) { false }
        assertNull(none)
        assertNotNull(h.registry.windowState())
        assertTrue(h.registry.listDevices().isEmpty())
    }

    @Test
    fun devicesPersistAcrossInstances() {
        val h = Harness()
        val window = h.registry.beginWindow()
        val result = h.registry.consumeWindow(window.generation, PairingRegistry.DeviceInfo(name = "Phone"), PairingRegistry.Via.IP)!!
        val reloaded = PairingRegistry({ h.time }, { h.stored }, { h.stored = it }, { 10_000L })
        assertEquals(result.id, reloaded.device(result.id)?.id)
        assertTrue(reloaded.accepts(result.token))
        assertEquals(PairingRegistry.Via.IP, reloaded.device(result.id)?.via)
    }
}