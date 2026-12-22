package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceCaptureLeaseSlotTest {
    @Test
    fun releasesOldLeaseBeforeAcquiringAndDoesNotSelfLock() {
        val slot = VoiceCaptureLeaseSlot<FakeLease>()
        var oldClosed = false
        assertNotNull(slot.acquireIfIdle(false) { FakeLease { oldClosed = true } })

        var oldWasClosedBeforeAcquire = false
        val nextGeneration = slot.acquireIfIdle(false) {
            oldWasClosedBeforeAcquire = oldClosed
            FakeLease {}
        }

        assertTrue(oldWasClosedBeforeAcquire)
        assertNotNull(nextGeneration)
        assertTrue(slot.isHeld())
    }

    @Test
    fun activeSessionBlocksDuplicateAcquireAndStaleCallbackCannotReleaseNewLease() {
        val slot = VoiceCaptureLeaseSlot<FakeLease>()
        var acquisitions = 0
        val first = slot.acquireIfIdle(false) { acquisitions++; FakeLease {} }!!
        assertNull(slot.acquireIfIdle(true) { acquisitions++; FakeLease {} })
        val second = slot.acquireIfIdle(false) { acquisitions++; FakeLease {} }!!

        slot.release(first)

        assertEquals(2, acquisitions)
        assertTrue(slot.isHeld())
        slot.release(second)
        assertFalse(slot.isHeld())
    }

    private class FakeLease(private val onClose: () -> Unit) : AutoCloseable {
        override fun close() = onClose()
    }
}
