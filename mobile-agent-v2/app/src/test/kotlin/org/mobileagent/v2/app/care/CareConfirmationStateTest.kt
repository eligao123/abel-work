package org.mobileagent.v2.app.care

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CareConfirmationStateTest {
    @Test
    fun `confirmation times out after thirty seconds`() {
        assertEquals(30_000L, CareConfirmationPolicy.CONFIRM_TIMEOUT_MS)
        assertFalse(CareConfirmationPolicy.timedOut(startedAtMs = 1_000L, nowMs = 30_999L))
        assertTrue(CareConfirmationPolicy.timedOut(startedAtMs = 1_000L, nowMs = 31_000L))
        val state = CareConfirmationState()
        state.start(5_000L)
        assertFalse(state.timedOut(34_999L))
        assertTrue(state.timedOut(35_000L))
    }

    @Test
    fun `user rejection and silent audio are rejected outcomes`() {
        assertEquals(
            CareConfirmationOutcome.REJECTED,
            CareConfirmationPolicy.outcomeForAnswer(accepted = false, played = true, requireAudio = true, active = true),
        )
        assertEquals(CareConfirmationOutcome.SILENCED, CareConfirmationPolicy.mutedOutcome(played = false, requireAudio = true))
        assertNull(CareConfirmationPolicy.mutedOutcome(played = false, requireAudio = false))
        assertEquals(
            CareConfirmationOutcome.REJECTED,
            CareConfirmationPolicy.outcomeForAnswer(accepted = true, played = false, requireAudio = true, active = true),
        )
        assertTrue(CareConfirmationPolicy.acceptanceAllowed(played = false, requireAudio = false, active = true))
        assertFalse(CareConfirmationPolicy.acceptanceAllowed(played = true, requireAudio = true, active = false))
    }

    @Test
    fun `missing record audio permission blocks voice reply`() {
        assertEquals(CareConfirmationOutcome.NO_PERMISSION, CareConfirmationPolicy.voicePermissionOutcome(hasRecordAudioPermission = false))
        assertNull(CareConfirmationPolicy.voicePermissionOutcome(hasRecordAudioPermission = true))
        assertFalse(CareConfirmationPolicy.canRequestVoiceReply(enableVoiceReply = true, hasRecordAudioPermission = false))
        assertTrue(CareConfirmationPolicy.canRequestVoiceReply(enableVoiceReply = true, hasRecordAudioPermission = true))
    }

    @Test
    fun `mode switch cancels pending confirmation and clears activity`() {
        val state = CareConfirmationState()
        val generation = Any()
        state.start(0L)
        state.cancelForModeChange()
        assertTrue(state.cancelled)
        assertFalse(state.active)
        assertFalse(state.isActiveInMode(elderCare = true, startGeneration = generation, currentGeneration = generation))
        assertEquals(CareConfirmationOutcome.MODE_CHANGED, CareConfirmationPolicy.outcomeForModeChange())
    }

    @Test
    fun `emergency stop generation change invalidates confirmation`() {
        val startGeneration = Any()
        val state = CareConfirmationState()
        state.start(100L)
        assertTrue(state.isActiveInMode(elderCare = true, startGeneration, startGeneration))
        state.invalidateForEmergency(startGeneration, Any())
        assertFalse(state.active)
        assertFalse(state.isActiveInMode(elderCare = true, startGeneration, startGeneration))
        assertEquals(
            CareConfirmationOutcome.EMERGENCY_INVALIDATED,
            state.outcomeForAnswer(accepted = true, played = true, requireAudio = true),
        )
        assertEquals(
            CareConfirmationOutcome.EMERGENCY_INVALIDATED,
            CareConfirmationPolicy.outcomeForAnswer(accepted = true, played = true, requireAudio = true, active = false),
        )
    }

    @Test
    fun `current generation keeps confirmation active only in elder care mode`() {
        val generation = Any()
        val state = CareConfirmationState()
        state.start(0L)
        assertTrue(state.isActiveInMode(elderCare = true, startGeneration = generation, currentGeneration = generation))
        assertFalse(state.isActiveInMode(elderCare = false, startGeneration = generation, currentGeneration = generation))
        assertFalse(CareConfirmationPolicy.isGenerationCurrent(null, null))
        assertTrue(CareConfirmationPolicy.isGenerationCurrent(generation, generation))
        assertEquals(CareConfirmationOutcome.ACCEPTED, state.outcomeForAnswer(accepted = true, played = true, requireAudio = true))
    }

    @Test
    fun `retryable ASR errors respect retry budget`() {
        assertTrue(CareConfirmationPolicy.retryableListenError(attempt = 0, error = "NO_SPEECH_DETECTED", maxRetries = 2))
        assertTrue(CareConfirmationPolicy.retryableListenError(attempt = 1, error = "ASR_ERR_6", maxRetries = 2))
        assertFalse(CareConfirmationPolicy.retryableListenError(attempt = 2, error = "ASR_ERR_7", maxRetries = 2))
        assertFalse(CareConfirmationPolicy.retryableListenError(attempt = 0, error = "NETWORK", maxRetries = 2))
        assertFalse(CareConfirmationPolicy.retryableListenError(attempt = 0, error = null, maxRetries = 2))
    }

    @Test
    fun `prompt visibility requires active elder care surface`() {
        assertTrue(CareConfirmationPolicy.canShowPrompt(active = true, activityAvailable = true, canShowCareConfirmation = true))
        assertFalse(CareConfirmationPolicy.canShowPrompt(active = true, activityAvailable = false, canShowCareConfirmation = true))
        assertFalse(CareConfirmationPolicy.canShowPrompt(active = false, activityAvailable = true, canShowCareConfirmation = true))
    }
}