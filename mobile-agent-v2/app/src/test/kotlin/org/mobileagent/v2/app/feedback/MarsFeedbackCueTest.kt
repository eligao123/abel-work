package org.mobileagent.v2.app.feedback

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MarsFeedbackCueTest {

    @Test
    fun sevenTierCueMatrixMatchesS24MotorTimingsAndSynthesizesClickFreeAudio() {
        // 1. MIC_OPEN: 12ms -> 40ms -> 22ms; C5 -> G5 (90ms)
        val micOpen = MarsFeedbackCueResolver.resolve(MarsFeedbackCue.MIC_OPEN, FeedbackOutputMode.FULL)
        assertArrayEquals(longArrayOf(0L, 12L, 40L, 22L), micOpen.hapticPattern!!.timingsMs)
        assertEquals(90, micOpen.earconSpec!!.totalDurationMs)
        assertEquals(MarsFeedbackCueResolver.C5, micOpen.earconSpec!!.segments.first().frequencyHz)
        assertEquals(MarsFeedbackCueResolver.G5, micOpen.earconSpec!!.segments.last().frequencyHz)

        // 2. ACK_TICK: 15ms crisp tick + faint click
        val ack = MarsFeedbackCueResolver.resolve(MarsFeedbackCue.ACK_TICK, FeedbackOutputMode.FULL)
        assertArrayEquals(longArrayOf(0L, 15L), ack.hapticPattern!!.timingsMs)
        assertTrue(ack.shouldPlaySound)

        // 3. MICRO_DETENT: 10ms subtle detent, silent audio
        val detent = MarsFeedbackCueResolver.resolve(MarsFeedbackCue.MICRO_DETENT, FeedbackOutputMode.FULL)
        assertArrayEquals(longArrayOf(0L, 10L), detent.hapticPattern!!.timingsMs)
        assertFalse(detent.shouldPlaySound)
        assertNull(detent.earconSpec)

        // 4. SILENT_SELF_HEAL: zero vibration, zero audio
        val selfHeal = MarsFeedbackCueResolver.resolve(MarsFeedbackCue.SILENT_SELF_HEAL, FeedbackOutputMode.FULL)
        assertFalse(selfHeal.shouldVibrate)
        assertNull(selfHeal.hapticPattern)
        assertFalse(selfHeal.shouldPlaySound)
        assertNull(selfHeal.earconSpec)

        // 5. ATTENTION_HANDOFF: 35 -> 80 -> 35 -> 80 -> 55 rising pulses; E5 -> C5
        val handoff = MarsFeedbackCueResolver.resolve(MarsFeedbackCue.ATTENTION_HANDOFF, FeedbackOutputMode.FULL)
        assertArrayEquals(longArrayOf(0L, 35L, 80L, 35L, 80L, 55L), handoff.hapticPattern!!.timingsMs)
        val amps = handoff.hapticPattern!!.amplitudes
        assertTrue(amps[1] < amps[3] && amps[3] < amps[5], "Three-pulse wakeup must rise in amplitude")
        assertEquals(MarsFeedbackCueResolver.E5, handoff.earconSpec!!.segments.first().frequencyHz)
        assertEquals(MarsFeedbackCueResolver.C5, handoff.earconSpec!!.segments.last().frequencyHz)

        // 6. TASK_COMPLETE: 18 -> 60 -> 40 settle; C5-E5-G5 (160ms)
        val done = MarsFeedbackCueResolver.resolve(MarsFeedbackCue.TASK_COMPLETE, FeedbackOutputMode.FULL)
        assertArrayEquals(longArrayOf(0L, 18L, 60L, 40L), done.hapticPattern!!.timingsMs)
        assertEquals(160, done.earconSpec!!.totalDurationMs)
        assertEquals(
            listOf(MarsFeedbackCueResolver.C5, MarsFeedbackCueResolver.E5, MarsFeedbackCueResolver.G5),
            done.earconSpec!!.segments.map { it.frequencyHz },
        )

        // 7. HARD_STOP: 90 -> 50 -> 90 heavy brake at max 255; A3 -> F3
        val stop = MarsFeedbackCueResolver.resolve(MarsFeedbackCue.HARD_STOP, FeedbackOutputMode.FULL)
        assertArrayEquals(longArrayOf(0L, 90L, 50L, 90L), stop.hapticPattern!!.timingsMs)
        assertArrayEquals(intArrayOf(0, 255, 0, 255), stop.hapticPattern!!.amplitudes)
        assertEquals(MarsFeedbackCueResolver.A3, stop.earconSpec!!.segments.first().frequencyHz)
        assertEquals(MarsFeedbackCueResolver.F3, stop.earconSpec!!.segments.last().frequencyHz)

        // Every non-null earcon synthesizes cleanly with raised-cosine zero endpoints (no speaker pop).
        for (cue in MarsFeedbackCue.entries) {
            val spec = MarsFeedbackCueResolver.earconFor(cue) ?: continue
            val pcm = PureKotlinEarconSynthesizer.synthesizeSamples(spec)
            assertTrue(pcm.isNotEmpty())
            assertEquals(0, pcm.first().toInt())
            assertEquals(0, pcm.last().toInt())
        }
    }

    @Test
    fun antiCrosstalkRuleMutesAllEarconsDuringListeningAndDuplexWindowsWhilePreservingHaptics() {
        for (window in listOf(MicCaptureWindow.LISTENING, MicCaptureWindow.DUPLEX_ACTIVE)) {
            val ctx = CueDispatchContext(micWindow = window)
            for (cue in MarsFeedbackCue.entries) {
                val decision = MarsFeedbackCueResolver.resolve(cue, FeedbackOutputMode.FULL, ctx)
                assertFalse(decision.shouldPlaySound, "$cue must never play audio during $window")
                assertNull(decision.earconSpec)
                if (cue != MarsFeedbackCue.SILENT_SELF_HEAL) {
                    assertTrue(decision.shouldVibrate, "$cue must keep X-axis tactile cue during $window")
                    assertNotNull(decision.hapticPattern)
                    assertEquals(MarsFeedbackCueResolver.SUPPRESSED_MIC_CAPTURING, decision.suppressedReason)
                }
            }
        }
    }

    @Test
    fun threeWayOutputSwitchHonorsFullHapticOnlyAndSilentWithSafetyHardStopHaptic() {
        for (cue in MarsFeedbackCue.entries) {
            val hapticOnly = MarsFeedbackCueResolver.resolve(cue, FeedbackOutputMode.HAPTIC_ONLY)
            assertFalse(hapticOnly.shouldPlaySound)
            if (cue != MarsFeedbackCue.SILENT_SELF_HEAL) assertTrue(hapticOnly.shouldVibrate)

            val silent = MarsFeedbackCueResolver.resolve(cue, FeedbackOutputMode.SILENT)
            assertFalse(silent.shouldPlaySound, "SILENT must always suppress audio for $cue")
            assertNull(silent.earconSpec)
            if (cue == MarsFeedbackCue.HARD_STOP) {
                assertTrue(silent.shouldVibrate, "SILENT must preserve HARD_STOP heavy double-thud haptic by default")
                assertArrayEquals(longArrayOf(0L, 90L, 50L, 90L), silent.hapticPattern!!.timingsMs)
                assertArrayEquals(intArrayOf(0, 255, 0, 255), silent.hapticPattern!!.amplitudes)
            } else {
                assertFalse(silent.shouldVibrate, "SILENT must suppress non-critical haptics for $cue")
                assertNull(silent.hapticPattern)
            }
        }

        // Explicit opt-out override still suppresses HARD_STOP haptic when requested.
        val silentHardOptOut = MarsFeedbackCueResolver.resolve(
            MarsFeedbackCue.HARD_STOP,
            FeedbackOutputMode.SILENT,
            CueDispatchContext(keepSafetyHapticWhenSilent = false),
        )
        assertFalse(silentHardOptOut.shouldVibrate)
        assertFalse(silentHardOptOut.shouldPlaySound)
    }
}
