package org.mobileagent.v2.app.voice

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceBackgroundTaskDispatchTest {
    @Test
    fun missingGenerationRejectsDispatchBeforeAnyAttempt() {
        val policy = VoiceBackgroundTaskDispatchPolicy { null }
        assertNull(policy.begin { true })
    }

    @Test
    fun admissionRejectionDoesNotInvokeBridgeAttempt() {
        val generation = Any()
        val policy = VoiceBackgroundTaskDispatchPolicy { generation }
        val session = policy.begin { false }
        assertNotNull(session)
        val attemptCalls = AtomicInteger(0)
        val rejection = session!!.readinessRejection {
            attemptCalls.incrementAndGet()
            VoiceDispatchAttempt.ACCEPTED
        }
        assertNotNull(rejection)
        assertEquals("HALTED_USER_KILL", rejection!!.code)
        assertEquals(0, attemptCalls.get())
        assertFalse(session.admit())
    }

    @Test
    fun acceptedFakeAttemptDispatchesOnceAndReturnsNoRejection() {
        val generation = Any()
        val policy = VoiceBackgroundTaskDispatchPolicy { generation }
        val session = policy.begin { true }!!
        val attemptCalls = AtomicInteger(0)
        val rejection = session.readinessRejection {
            attemptCalls.incrementAndGet()
            VoiceDispatchAttempt.ACCEPTED
        }
        assertNull(rejection)
        assertEquals(1, attemptCalls.get())
        assertTrue(session.admit())
    }

    @Test
    fun rejectedAttemptForwardsStructuredCodeAndSpeechHint() {
        val generation = Any()
        val policy = VoiceBackgroundTaskDispatchPolicy { generation }
        val session = policy.begin { true }!!
        val rejection = session.readinessRejection { VoiceDispatchAttempt.CHANNEL_UNAVAILABLE }
        assertNotNull(rejection)
        assertEquals(VoiceDispatchAttempt.CHANNEL_UNAVAILABLE.code, rejection!!.code)
        assertEquals(VoiceDispatchAttempt.CHANNEL_UNAVAILABLE.speechHint, rejection.message)

        val busy = session.readinessRejection { VoiceDispatchAttempt.TASK_BUSY }
        assertEquals("MODE1_TASK_BUSY", busy!!.code)
        assertEquals(VoiceDispatchAttempt.TASK_BUSY.speechHint, busy.message)
    }

    @Test
    fun generationChangeCancelsSessionAndBlocksBridgeAttempt() {
        val current = AtomicReference<Any?>(Any())
        val policy = VoiceBackgroundTaskDispatchPolicy { current.get() }
        val session = policy.begin { true }!!
        assertTrue(session.canContinue())
        current.set(Any())
        assertFalse(session.canContinue())
        assertFalse(session.admit())
        val attemptCalls = AtomicInteger(0)
        val rejection = session.readinessRejection {
            attemptCalls.incrementAndGet()
            VoiceDispatchAttempt.ACCEPTED
        }
        assertEquals("HALTED_USER_KILL", rejection!!.code)
        assertEquals(0, attemptCalls.get())
    }
}