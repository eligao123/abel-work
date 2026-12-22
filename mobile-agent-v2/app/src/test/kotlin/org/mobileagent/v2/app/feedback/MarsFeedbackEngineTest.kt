package org.mobileagent.v2.app.feedback

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.feedback.EarconToneSpec
import org.mobileagent.v2.spi.feedback.FeedbackDispatchContext
import org.mobileagent.v2.spi.feedback.FeedbackEvent
import org.mobileagent.v2.spi.feedback.FeedbackProfile
import org.mobileagent.v2.spi.feedback.ToneSegment
import kotlin.math.abs

/** Pure-JVM unit tests for feedback policy resolution and in-memory PCM earcon synthesis (zero .so). */
class MarsFeedbackEngineTest {

    @Test
    fun allEightEventsResolveCorrectlyAcrossAllFourProfilesWithEnhancedDistinction() {
        val normalCtx = FeedbackDispatchContext(isVoiceAudioActive = false, isSystemMutedOrDnd = false)

        for (event in FeedbackEvent.entries) {
            val off = MarsFeedbackPolicyResolver.resolve(FeedbackProfile.OFF, event, normalCtx)
            assertFalse(off.shouldVibrate, "OFF must suppress vibration for $event")
            assertFalse(off.shouldPlaySound, "OFF must suppress sound for $event")
            assertNull(off.hapticPattern)
            assertNull(off.earconSpec)
            assertEquals(MarsFeedbackPolicyResolver.SUPPRESSED_PROFILE_OFF, off.suppressedReason)

            val hapticOnly = MarsFeedbackPolicyResolver.resolve(FeedbackProfile.HAPTIC_ONLY, event, normalCtx)
            assertTrue(hapticOnly.shouldVibrate, "HAPTIC_ONLY must keep vibration for $event")
            assertNotNull(hapticOnly.hapticPattern)
            assertFalse(hapticOnly.shouldPlaySound, "HAPTIC_ONLY must suppress sound for $event")
            assertNull(hapticOnly.earconSpec)
            assertEquals(MarsFeedbackPolicyResolver.SUPPRESSED_HAPTIC_ONLY, hapticOnly.suppressedReason)

            val standard = MarsFeedbackPolicyResolver.resolve(FeedbackProfile.STANDARD_LIGHT, event, normalCtx)
            assertTrue(standard.shouldVibrate, "STANDARD_LIGHT must vibrate for $event")
            assertTrue(standard.shouldPlaySound, "STANDARD_LIGHT must play sound for $event")
            assertNull(standard.suppressedReason)
            val stdHaptic = checkNotNull(standard.hapticPattern)
            val stdEarcon = checkNotNull(standard.earconSpec)
            assertTrue(stdEarcon.totalDurationMs <= EarconToneSpec.MAX_TOTAL_DURATION_MS)

            val enhanced = MarsFeedbackPolicyResolver.resolve(FeedbackProfile.ACCESSIBLE_ENHANCED, event, normalCtx)
            assertTrue(enhanced.shouldVibrate, "ACCESSIBLE_ENHANCED must vibrate for $event")
            assertTrue(enhanced.shouldPlaySound, "ACCESSIBLE_ENHANCED must play sound for $event")
            assertNull(enhanced.suppressedReason)
            val enhHaptic = checkNotNull(enhanced.hapticPattern)
            val enhEarcon = checkNotNull(enhanced.earconSpec)
            assertTrue(enhEarcon.totalDurationMs <= EarconToneSpec.MAX_TOTAL_DURATION_MS)

            assertTrue(
                enhHaptic.maxAmplitude > stdHaptic.maxAmplitude,
                "ACCESSIBLE_ENHANCED peak amplitude (${enhHaptic.maxAmplitude}) must exceed STANDARD_LIGHT (${stdHaptic.maxAmplitude}) for $event",
            )
            assertTrue(
                enhHaptic.totalDurationMs > stdHaptic.totalDurationMs,
                "ACCESSIBLE_ENHANCED tactile duration (${enhHaptic.totalDurationMs}) must exceed STANDARD_LIGHT (${stdHaptic.totalDurationMs}) for $event",
            )
            val enhMaxGain = enhEarcon.segments.maxOf { it.gain }
            val stdMaxGain = stdEarcon.segments.maxOf { it.gain }
            assertTrue(
                enhMaxGain > stdMaxGain,
                "ACCESSIBLE_ENHANCED earcon gain ($enhMaxGain) must exceed STANDARD_LIGHT ($stdMaxGain) for $event",
            )
        }
    }

    @Test
    fun activeVoiceAudioForciblySuppressesAllSoundsWhilePreservingHaptics() {
        val voiceActiveCtx = FeedbackDispatchContext(isVoiceAudioActive = true, isSystemMutedOrDnd = false)

        for (profile in listOf(FeedbackProfile.STANDARD_LIGHT, FeedbackProfile.ACCESSIBLE_ENHANCED)) {
            for (event in FeedbackEvent.entries) {
                val decision = MarsFeedbackPolicyResolver.resolve(profile, event, voiceActiveCtx)
                assertFalse(decision.shouldPlaySound, "Sound must be suppressed while voice audio is active ($profile / $event)")
                assertNull(decision.earconSpec)
                assertEquals(MarsFeedbackPolicyResolver.SUPPRESSED_VOICE_AUDIO_ACTIVE, decision.suppressedReason)
                assertTrue(decision.shouldVibrate, "Haptics must remain active during voice call ($profile / $event)")
                assertNotNull(decision.hapticPattern)
            }
        }
    }

    @Test
    fun systemMutedOrDndSuppressesSoundButRetainsEmergencyStopAndL2BlockedVibration() {
        val mutedCtx = FeedbackDispatchContext(isVoiceAudioActive = false, isSystemMutedOrDnd = true)

        for (profile in listOf(FeedbackProfile.STANDARD_LIGHT, FeedbackProfile.ACCESSIBLE_ENHANCED)) {
            for (event in FeedbackEvent.entries) {
                val decision = MarsFeedbackPolicyResolver.resolve(profile, event, mutedCtx)
                assertFalse(decision.shouldPlaySound, "Muted/DND must suppress sound ($profile / $event)")
                assertNull(decision.earconSpec)
                assertEquals(MarsFeedbackPolicyResolver.SUPPRESSED_SYSTEM_MUTED_OR_DND, decision.suppressedReason)
            }

            val eStop = MarsFeedbackPolicyResolver.resolve(profile, FeedbackEvent.EMERGENCY_STOP, mutedCtx)
            assertTrue(eStop.shouldVibrate, "EMERGENCY_STOP must retain physical vibration when muted ($profile)")
            assertNotNull(eStop.hapticPattern)

            val l2 = MarsFeedbackPolicyResolver.resolve(profile, FeedbackEvent.L2_BLOCKED, mutedCtx)
            assertTrue(l2.shouldVibrate, "L2_BLOCKED must retain physical vibration when muted ($profile)")
            assertNotNull(l2.hapticPattern)
        }
    }

    @Test
    fun pureKotlinEarconSynthesizerProducesExactLengthSmoothEnvelopeAndZeroClipping() {
        val spec = EarconToneSpec(
            segments = listOf(
                ToneSegment(frequencyHz = 659, durationMs = 80, gain = 1.0f),
                ToneSegment(frequencyHz = 0, durationMs = 20, gain = 0f),
                ToneSegment(frequencyHz = 988, durationMs = 100, gain = 1.0f),
            ),
            sampleRateHz = 24_000,
        )

        val expectedSamples = 24_000 * 200 / 1000
        val samples = PureKotlinEarconSynthesizer.synthesizeSamples(spec)
        val pcmBytes = PureKotlinEarconSynthesizer.synthesizePcm16(spec)

        assertEquals(expectedSamples, samples.size)
        assertEquals(expectedSamples * 2, pcmBytes.size)

        // Smooth fade-in/fade-out guarantees zero boundary samples (prevents speaker click/pop).
        assertEquals(0, samples.first().toInt(), "First sample must be 0 to prevent onset click")
        assertEquals(0, samples.last().toInt(), "Last sample must be 0 to prevent release click")

        // Segment boundary between first tone (1920 samples) and silence gap (480 samples).
        val firstSegEnd = 24_000 * 80 / 1000
        assertEquals(0, samples[firstSegEnd - 1].toInt(), "First tone release boundary must be 0")
        for (i in firstSegEnd until firstSegEnd + (24_000 * 20 / 1000)) {
            assertEquals(0, samples[i].toInt(), "Silence gap sample $i must be exact zero")
        }

        // Verify steady interior has audible energy and never hits 16-bit signed saturation/overflow.
        val peak = samples.maxOf { abs(it.toInt()) }
        assertTrue(peak > 15_000, "Audible interior peak ($peak) should have healthy dynamic range")
        assertTrue(peak <= 32_767, "Peak ($peak) must never clip or overflow 16-bit signed PCM")

        // Verify little-endian byte encoding round-trip on a non-zero interior sample.
        val probeIdx = 24_000 * 40 / 1000
        val lo = pcmBytes[probeIdx * 2].toInt() and 0xFF
        val hi = pcmBytes[probeIdx * 2 + 1].toInt()
        val reconstructed = ((hi shl 8) or lo).toShort()
        assertEquals(samples[probeIdx], reconstructed)

        // Ensure every single policy earcon synthesizes cleanly with exact byte length and zero clicks.
        for (event in FeedbackEvent.entries) {
            for (enhanced in listOf(false, true)) {
                val earcon = MarsFeedbackPolicyResolver.earconFor(event, enhanced)
                val expectedLen = earcon.segments.sumOf { (earcon.sampleRateHz.toLong() * it.durationMs / 1000L).toInt() } * 2
                val out = PureKotlinEarconSynthesizer.synthesizePcm16(earcon)
                assertEquals(expectedLen, out.size, "Exact PCM byte size mismatch for $event (enhanced=$enhanced)")
                assertEquals(0, out[0].toInt() or out[1].toInt(), "Start boundary must be zero for $event")
                assertEquals(0, out[out.size - 2].toInt() or out[out.size - 1].toInt(), "End boundary must be zero for $event")
            }
        }
    }
}
