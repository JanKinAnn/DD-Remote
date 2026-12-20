// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboundQueueTest {
    @Test
    fun controlLeavesBeforeQueuedVideoAndAudio() {
        val queue = OutboundQueue()
        val jpeg = byteArrayOf(1, 2, 3)
        val audio = byteArrayOf(4, 5)
        val control = byteArrayOf(9)
        assertEquals(OutboundQueue.Offer.QUEUED, queue.offerJpeg(jpeg))
        assertEquals(OutboundQueue.Offer.QUEUED, queue.offerAudio(audio))
        assertEquals(OutboundQueue.Offer.QUEUED, queue.offerControl(0x1, control))
        assertEquals(3, queue.size)

        val first = queue.take()!!
        assertEquals(OutboundQueue.Kind.CONTROL, first.kind)
        assertEquals(0x1, first.opcode)
        assertEquals(OutboundQueue.Kind.AUDIO, queue.take()!!.kind)
        assertEquals(OutboundQueue.Kind.JPEG, queue.take()!!.kind)
        assertEquals(0, queue.size)
        queue.close()
        assertNull(queue.take())
    }

    @Test
    fun h264OverflowRequestsKeyFrameAndWaitsForIt() {
        val queue = OutboundQueue(maxQueuedVideo = 3)
        assertEquals(OutboundQueue.Offer.QUEUED, queue.offerH264(byteArrayOf(1), key = true))
        assertEquals(OutboundQueue.Offer.QUEUED, queue.offerH264(byteArrayOf(2), key = false))
        assertEquals(OutboundQueue.Offer.QUEUED, queue.offerH264(byteArrayOf(3), key = false))
        assertEquals(OutboundQueue.Offer.RESYNC, queue.offerH264(byteArrayOf(4), key = false))
        assertTrue(queue.isAwaitingKeyFrame)
        assertEquals(0, queue.size)
        assertEquals(OutboundQueue.Offer.DROPPED, queue.offerH264(byteArrayOf(5), key = false))
        assertEquals(OutboundQueue.Offer.QUEUED, queue.offerH264(byteArrayOf(6), key = true))
        assertFalse(queue.isAwaitingKeyFrame)
        assertEquals(OutboundQueue.Kind.H264_KEY, queue.take()!!.kind)
        queue.close()
    }

    @Test
    fun controlBufferOverflowClosesQueue() {
        val queue = OutboundQueue(maxControlBytes = 4, maxControlMessages = 2)
        assertEquals(OutboundQueue.Offer.QUEUED, queue.offerControl(1, byteArrayOf(1, 2)))
        assertEquals(OutboundQueue.Offer.OVERFLOW, queue.offerControl(1, byteArrayOf(3, 4, 5)))
        assertTrue(queue.size == 0)
        assertNull(queue.take())
    }
}
