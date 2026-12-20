// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

/**
 * Picks how many frames per second and how many bits per second the stream may use.
 *
 * It steps down one level as soon as a viewer cannot keep up (the send queue overflowed) and steps back up one
 * level after a long quiet stretch, so a bad link settles at a lower, steady rate instead of stuttering at a high one.
 * The ceiling is 30 fps: the virtual display refreshes at 60 Hz and half-rate capture keeps encoder and send queues
 * short, while the viewer can still cap the rate lower.
 */
internal class QualityController(private val now: () -> Long) {
    data class Level(val fps: Int, val bitrateScale: Double)

    private var level = 0
    private var cap = 60
    private var lastChange = Long.MIN_VALUE / 2
    private var lastCongestion = Long.MIN_VALUE / 2

    @Synchronized fun current(): Level = LEVELS[maxOf(level, floorLevel())]

    /** The viewer's cap in frames per second; 60 means automatic. Returns true when the level changed. */
    @Synchronized fun setCap(fps: Int): Boolean {
        val before = current()
        cap = fps.coerceIn(1, 60)
        level = maxOf(level, floorLevel())
        return current() != before
    }

    /** A viewer's queue overflowed. Returns true when the level changed. */
    @Synchronized fun onCongestion(): Boolean {
        val t = now()
        lastCongestion = t
        if (t - lastChange < STEP_DOWN_GAP_MS || level >= LEVELS.lastIndex) return false
        level++
        lastChange = t
        return true
    }

    /** Call regularly. Returns true when a quiet stretch lets the level step back up. */
    @Synchronized fun tick(): Boolean {
        val t = now()
        if (level <= floorLevel() || t - lastCongestion < STEP_UP_QUIET_MS || t - lastChange < STEP_UP_QUIET_MS) return false
        level--
        lastChange = t
        return true
    }

    @Synchronized fun reset() {
        level = 0
        cap = 60
        lastChange = Long.MIN_VALUE / 2
        lastCongestion = Long.MIN_VALUE / 2
    }

    private fun floorLevel() = LEVELS.indexOfFirst { it.fps <= cap }.coerceAtLeast(0)

    companion object {
        val LEVELS = listOf(Level(30, 1.0), Level(20, 0.72), Level(15, 0.55), Level(10, 0.4), Level(5, 0.28))
        const val STEP_DOWN_GAP_MS = 2_000L
        const val STEP_UP_QUIET_MS = 20_000L
    }
}
