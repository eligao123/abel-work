package org.mobileagent.v2.app.feedback

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.feedback.FeedbackEvent
import org.mobileagent.v2.spi.feedback.FeedbackProfile

class FeedbackRuntimeTest {
    @Test
    fun cueToFeedbackEventMappingCoversEveryCue() {
        val table = listOf(
            MarsFeedbackCue.MIC_OPEN to FeedbackEvent.VOICE_MIC_OPEN,
            MarsFeedbackCue.MIC_CLOSE to FeedbackEvent.VOICE_MIC_CLOSED,
            MarsFeedbackCue.ACK_TICK to FeedbackEvent.FAST_BRAIN_DONE,
            MarsFeedbackCue.MICRO_DETENT to FeedbackEvent.VOICE_BARGE_IN,
            MarsFeedbackCue.SILENT_SELF_HEAL to null,
            MarsFeedbackCue.ATTENTION_HANDOFF to FeedbackEvent.INTERVENTION_REQUIRED,
            MarsFeedbackCue.TASK_COMPLETE to FeedbackEvent.FAST_BRAIN_DONE,
            MarsFeedbackCue.HARD_STOP to FeedbackEvent.EMERGENCY_STOP,
        )
        assertEquals(MarsFeedbackCue.entries.toSet(), table.map { it.first }.toSet())
        table.forEach { (cue, expected) ->
            assertEquals(expected, FeedbackRoutingPolicy.eventForCue(cue), "unexpected mapping for $cue")
        }
    }

    @Test
    fun cueWindowSwitchesBetweenClosedAndDuplexActive() {
        assertEquals(
            MicCaptureWindow.DUPLEX_ACTIVE,
            FeedbackRoutingPolicy.cueWindow(voiceAudioActive = true, emergencyKilled = false),
        )
        assertEquals(
            MicCaptureWindow.CLOSED,
            FeedbackRoutingPolicy.cueWindow(voiceAudioActive = false, emergencyKilled = false),
        )
        assertEquals(
            MicCaptureWindow.CLOSED,
            FeedbackRoutingPolicy.cueWindow(voiceAudioActive = true, emergencyKilled = true),
        )
        assertEquals(
            MicCaptureWindow.CLOSED,
            FeedbackRoutingPolicy.cueWindow(voiceAudioActive = true, emergencyKilled = false, systemMutedOrDnd = true),
        )
    }

    @Test
    fun offProfileBlocksNormalCuesButNeverHardStop() {
        MarsFeedbackCue.entries.forEach { cue ->
            if (cue == MarsFeedbackCue.HARD_STOP) {
                assertFalse(FeedbackRoutingPolicy.blockedByProfile(FeedbackProfile.OFF, cue))
            } else {
                assertTrue(FeedbackRoutingPolicy.blockedByProfile(FeedbackProfile.OFF, cue))
            }
            FeedbackProfile.entries.filter { it != FeedbackProfile.OFF }.forEach { profile ->
                assertFalse(FeedbackRoutingPolicy.blockedByProfile(profile, cue), "$profile must not block $cue")
            }
        }
    }

    @Test
    fun eventContextCarriesVoiceActivityAndMutedFlags() {
        val duplex = FeedbackRoutingPolicy.eventContext(voiceAudioActive = true)
        assertTrue(duplex.isVoiceAudioActive)
        assertFalse(duplex.isSystemMutedOrDnd)
        val muted = FeedbackRoutingPolicy.eventContext(voiceAudioActive = false, systemMutedOrDnd = true)
        assertFalse(muted.isVoiceAudioActive)
        assertTrue(muted.isSystemMutedOrDnd)
    }

    @Test
    fun onlyHardStopIsSafetyCriticalAndSilentSelfHealHasNoDecisionEvent() {
        assertTrue(MarsFeedbackCue.HARD_STOP.safetyCritical)
        assertTrue(MarsFeedbackCue.entries.filter { it != MarsFeedbackCue.HARD_STOP }.none { it.safetyCritical })
        assertNull(FeedbackRoutingPolicy.eventForCue(MarsFeedbackCue.SILENT_SELF_HEAL))
        assertEquals(FeedbackEvent.EMERGENCY_STOP, FeedbackRoutingPolicy.eventForCue(MarsFeedbackCue.HARD_STOP))
    }
}