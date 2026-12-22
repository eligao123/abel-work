package org.mobileagent.v2.app.feedback

import org.mobileagent.v2.spi.feedback.EarconToneSpec
import org.mobileagent.v2.spi.feedback.FeedbackDecision
import org.mobileagent.v2.spi.feedback.FeedbackDispatchContext
import org.mobileagent.v2.spi.feedback.FeedbackEvent
import org.mobileagent.v2.spi.feedback.FeedbackProfile
import org.mobileagent.v2.spi.feedback.HapticPatternSpec
import org.mobileagent.v2.spi.feedback.ToneSegment

/**
 * Pure-Kotlin semantic policy resolver mapping `(FeedbackProfile, FeedbackEvent, FeedbackDispatchContext)`
 * to deterministic tactile waveforms and short synthesized earcons.
 */
object MarsFeedbackPolicyResolver {
    const val SUPPRESSED_PROFILE_OFF = "PROFILE_OFF"
    const val SUPPRESSED_HAPTIC_ONLY = "HAPTIC_ONLY_PROFILE"
    const val SUPPRESSED_VOICE_AUDIO_ACTIVE = "VOICE_AUDIO_ACTIVE"
    const val SUPPRESSED_SYSTEM_MUTED_OR_DND = "SYSTEM_MUTED_OR_DND"

    fun resolve(
        profile: FeedbackProfile,
        event: FeedbackEvent,
        context: FeedbackDispatchContext = FeedbackDispatchContext(),
    ): FeedbackDecision {
        if (profile == FeedbackProfile.OFF) {
            return FeedbackDecision(
                shouldVibrate = false,
                hapticPattern = null,
                shouldPlaySound = false,
                earconSpec = null,
                suppressedReason = SUPPRESSED_PROFILE_OFF,
            )
        }

        val enhanced = profile == FeedbackProfile.ACCESSIBLE_ENHANCED
        val haptic = patternFor(event, enhanced)
        val suppressedReason = when {
            context.isVoiceAudioActive -> SUPPRESSED_VOICE_AUDIO_ACTIVE
            profile == FeedbackProfile.HAPTIC_ONLY -> SUPPRESSED_HAPTIC_ONLY
            context.isSystemMutedOrDnd -> SUPPRESSED_SYSTEM_MUTED_OR_DND
            else -> null
        }

        return FeedbackDecision(
            shouldVibrate = true,
            hapticPattern = haptic,
            shouldPlaySound = suppressedReason == null,
            earconSpec = if (suppressedReason == null) earconFor(event, enhanced) else null,
            suppressedReason = suppressedReason,
        )
    }

    internal fun patternFor(event: FeedbackEvent, enhanced: Boolean): HapticPatternSpec = when (event) {
        // Crisp short single pulse
        FeedbackEvent.FAST_BRAIN_DONE -> if (enhanced) {
            HapticPatternSpec(longArrayOf(0L, 34L), intArrayOf(0, 230))
        } else {
            HapticPatternSpec(longArrayOf(0L, 18L), intArrayOf(0, 150))
        }

        // Gentle soft two-tap pulse
        FeedbackEvent.SLOW_BRAIN_HANDOFF -> if (enhanced) {
            HapticPatternSpec(longArrayOf(0L, 26L, 52L, 56L), intArrayOf(0, 195, 0, 215))
        } else {
            HapticPatternSpec(longArrayOf(0L, 14L, 42L, 18L), intArrayOf(0, 110, 0, 130))
        }

        // Morse-like "short-long" rhythm for human handoff / comparison ready
        FeedbackEvent.INTERVENTION_REQUIRED -> if (enhanced) {
            HapticPatternSpec(longArrayOf(0L, 35L, 55L, 95L, 50L, 35L), intArrayOf(0, 225, 0, 255, 0, 225))
        } else {
            HapticPatternSpec(longArrayOf(0L, 22L, 46L, 62L), intArrayOf(0, 160, 0, 195))
        }

        // Heavy double thud for L2 security block
        FeedbackEvent.L2_BLOCKED -> if (enhanced) {
            HapticPatternSpec(longArrayOf(0L, 75L, 65L, 115L), intArrayOf(0, 255, 0, 255))
        } else {
            HapticPatternSpec(longArrayOf(0L, 45L, 55L, 55L), intArrayOf(0, 200, 0, 220))
        }

        // Decisive strong cut-off pulse for physical emergency stop
        FeedbackEvent.EMERGENCY_STOP -> if (enhanced) {
            HapticPatternSpec(longArrayOf(0L, 140L, 50L, 80L), intArrayOf(0, 255, 0, 255))
        } else {
            HapticPatternSpec(longArrayOf(0L, 85L), intArrayOf(0, 235))
        }

        // Light tick on voice mic open
        FeedbackEvent.VOICE_MIC_OPEN -> if (enhanced) {
            HapticPatternSpec(longArrayOf(0L, 28L), intArrayOf(0, 205))
        } else {
            HapticPatternSpec(longArrayOf(0L, 15L), intArrayOf(0, 120))
        }

        // Light tick on voice mic closed
        FeedbackEvent.VOICE_MIC_CLOSED -> if (enhanced) {
            HapticPatternSpec(longArrayOf(0L, 24L, 40L, 24L), intArrayOf(0, 195, 0, 185))
        } else {
            HapticPatternSpec(longArrayOf(0L, 11L, 16L, 9L), intArrayOf(0, 115, 0, 100))
        }

        // Ultra-light transient tick on barge-in
        FeedbackEvent.VOICE_BARGE_IN -> if (enhanced) {
            HapticPatternSpec(longArrayOf(0L, 20L, 30L, 20L), intArrayOf(0, 185, 0, 185))
        } else {
            HapticPatternSpec(longArrayOf(0L, 10L), intArrayOf(0, 95))
        }
    }

    internal fun earconFor(event: FeedbackEvent, enhanced: Boolean): EarconToneSpec = when (event) {
        // Light crisp single note (enhanced: crisp two-note sparkle)
        FeedbackEvent.FAST_BRAIN_DONE -> if (enhanced) {
            EarconToneSpec(
                listOf(
                    ToneSegment(880, 55, 0.52f),
                    ToneSegment(0, 18, 0f),
                    ToneSegment(1175, 75, 0.58f),
                ),
            )
        } else {
            EarconToneSpec(listOf(ToneSegment(880, 65, 0.30f)))
        }

        // Subtle soft ascending two-note handoff cue
        FeedbackEvent.SLOW_BRAIN_HANDOFF -> if (enhanced) {
            EarconToneSpec(
                listOf(
                    ToneSegment(587, 55, 0.45f),
                    ToneSegment(0, 22, 0f),
                    ToneSegment(784, 70, 0.50f),
                ),
            )
        } else {
            EarconToneSpec(
                listOf(
                    ToneSegment(587, 45, 0.22f),
                    ToneSegment(0, 18, 0f),
                    ToneSegment(698, 50, 0.24f),
                ),
            )
        }

        // Rising dual chime for human intervention / price-compare ready
        FeedbackEvent.INTERVENTION_REQUIRED -> if (enhanced) {
            EarconToneSpec(
                listOf(
                    ToneSegment(659, 80, 0.58f),
                    ToneSegment(0, 28, 0f),
                    ToneSegment(1047, 115, 0.65f),
                ),
            )
        } else {
            EarconToneSpec(
                listOf(
                    ToneSegment(659, 65, 0.36f),
                    ToneSegment(0, 24, 0f),
                    ToneSegment(988, 95, 0.40f),
                ),
            )
        }

        // Low warning dual tone for L2 security block
        FeedbackEvent.L2_BLOCKED -> if (enhanced) {
            EarconToneSpec(
                listOf(
                    ToneSegment(349, 95, 0.65f),
                    ToneSegment(0, 32, 0f),
                    ToneSegment(220, 130, 0.70f),
                ),
            )
        } else {
            EarconToneSpec(
                listOf(
                    ToneSegment(330, 75, 0.40f),
                    ToneSegment(0, 28, 0f),
                    ToneSegment(247, 105, 0.44f),
                ),
            )
        }

        // Descending cut-off tone for emergency stop
        FeedbackEvent.EMERGENCY_STOP -> if (enhanced) {
            EarconToneSpec(
                listOf(
                    ToneSegment(587, 70, 0.68f),
                    ToneSegment(0, 20, 0f),
                    ToneSegment(185, 150, 0.74f),
                ),
            )
        } else {
            EarconToneSpec(
                listOf(
                    ToneSegment(523, 55, 0.45f),
                    ToneSegment(0, 18, 0f),
                    ToneSegment(196, 125, 0.50f),
                ),
            )
        }

        // Short ascending tone on voice mic open
        FeedbackEvent.VOICE_MIC_OPEN -> if (enhanced) {
            EarconToneSpec(
                listOf(
                    ToneSegment(622, 55, 0.48f),
                    ToneSegment(0, 18, 0f),
                    ToneSegment(932, 65, 0.54f),
                ),
            )
        } else {
            EarconToneSpec(
                listOf(
                    ToneSegment(622, 42, 0.26f),
                    ToneSegment(0, 14, 0f),
                    ToneSegment(880, 52, 0.30f),
                ),
            )
        }

        // Short descending tone on voice mic closed
        FeedbackEvent.VOICE_MIC_CLOSED -> if (enhanced) {
            EarconToneSpec(
                listOf(
                    ToneSegment(784, 55, 0.48f),
                    ToneSegment(0, 18, 0f),
                    ToneSegment(494, 65, 0.52f),
                ),
            )
        } else {
            EarconToneSpec(
                listOf(
                    ToneSegment(784, 42, 0.26f),
                    ToneSegment(0, 14, 0f),
                    ToneSegment(523, 52, 0.28f),
                ),
            )
        }

        // Ultra-short subtle transient cue (suppressed to haptic-only whenever voice audio is active)
        FeedbackEvent.VOICE_BARGE_IN -> if (enhanced) {
            EarconToneSpec(listOf(ToneSegment(740, 40, 0.38f)))
        } else {
            EarconToneSpec(listOf(ToneSegment(740, 30, 0.18f)))
        }
    }
}
