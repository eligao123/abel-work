package org.mobileagent.v2.app.feedback

import org.mobileagent.v2.spi.feedback.EarconToneSpec
import org.mobileagent.v2.spi.feedback.FeedbackDecision
import org.mobileagent.v2.spi.feedback.FeedbackEvent
import org.mobileagent.v2.spi.feedback.FeedbackProfile
import org.mobileagent.v2.spi.feedback.HapticPatternSpec
import org.mobileagent.v2.spi.feedback.ToneSegment
import kotlin.math.roundToInt

/**
 * Seven-tier visual–haptic–audio cue matrix tuned for the Galaxy S24 X-axis linear motor.
 * Waveforms use `VibrationEffect.createWaveform` layout: timings alternate off/on starting with an off delay.
 */
enum class MarsFeedbackCue {
    /** Tap to start realtime call / open mic: double flick 12ms → 40ms gap → 22ms, C5→G5 90ms. */
    MIC_OPEN,
    /** Hang-up / mic closed: mirrored flick 22ms → 40ms gap → 12ms, G5→C5 90ms. */
    MIC_CLOSE,
    /** Fast brain accepted / steering note pinned: single 15ms tick + faint click. */
    ACK_TICK,
    /** Edge handle detent / theme switch: 10ms micro tick, silent. */
    MICRO_DETENT,
    /** Ad-shake self-heal skip: deliberately zero haptic and zero sound (visual corner hint only). */
    SILENT_SELF_HEAL,
    /** Human handoff / L2 biometric: three rising pulses 35-80-35-80-55, E5→C5. */
    ATTENTION_HANDOFF,
    /** Task done / price table ready: 18ms → 60ms gap → 40ms settle, C5-E5-G5 arpeggio 160ms. */
    TASK_COMPLETE,
    /** Gate 1 block / physical or key e-stop: 90ms → 50ms → 90ms hard brake, A3→F3 low double. */
    HARD_STOP,
    ;

    val safetyCritical: Boolean get() = this == HARD_STOP

    companion object {
        /** Bridge from the legacy 8-event SPI so existing call sites can adopt the cue matrix gradually. */
        fun fromLegacy(event: FeedbackEvent): MarsFeedbackCue = when (event) {
            FeedbackEvent.FAST_BRAIN_DONE -> ACK_TICK
            FeedbackEvent.SLOW_BRAIN_HANDOFF -> ACK_TICK
            FeedbackEvent.INTERVENTION_REQUIRED -> ATTENTION_HANDOFF
            FeedbackEvent.L2_BLOCKED -> HARD_STOP
            FeedbackEvent.EMERGENCY_STOP -> HARD_STOP
            FeedbackEvent.VOICE_MIC_OPEN -> MIC_OPEN
            FeedbackEvent.VOICE_MIC_CLOSED -> MIC_CLOSE
            FeedbackEvent.VOICE_BARGE_IN -> MICRO_DETENT
        }
    }
}

/** User-facing three-way switch: 完整 / 仅振动 / 静音. */
enum class FeedbackOutputMode {
    FULL,
    HAPTIC_ONLY,
    SILENT,
    ;

    companion object {
        fun fromProfile(profile: FeedbackProfile): FeedbackOutputMode = when (profile) {
            FeedbackProfile.STANDARD_LIGHT, FeedbackProfile.ACCESSIBLE_ENHANCED -> FULL
            FeedbackProfile.HAPTIC_ONLY -> HAPTIC_ONLY
            FeedbackProfile.OFF -> SILENT
        }
    }
}

/** Realtime voice capture window as seen by the feedback layer (anti-crosstalk input). */
enum class MicCaptureWindow {
    CLOSED,
    LISTENING,
    DUPLEX_ACTIVE,
    ;

    val capturing: Boolean get() = this != CLOSED
}

data class CueDispatchContext(
    val micWindow: MicCaptureWindow = MicCaptureWindow.CLOSED,
    val systemMutedOrDnd: Boolean = false,
    /** Accessibility boost: +25% amplitude, +30% gain (both clamped). */
    val enhanced: Boolean = false,
    /** Keep HARD_STOP 90ms-50ms-90ms safety haptic even in SILENT mode so emergency stop is never ambiguous. */
    val keepSafetyHapticWhenSilent: Boolean = true,
)

object MarsFeedbackCueResolver {
    const val SUPPRESSED_SILENT_MODE = "SILENT_MODE"
    const val SUPPRESSED_HAPTIC_ONLY = "HAPTIC_ONLY_MODE"
    const val SUPPRESSED_MIC_CAPTURING = "MIC_CAPTURE_WINDOW"
    const val SUPPRESSED_SYSTEM_MUTED_OR_DND = "SYSTEM_MUTED_OR_DND"
    const val SUPPRESSED_BY_DESIGN = "SILENT_BY_DESIGN"

    // Equal-tempered pitches (Hz).
    const val A3 = 220
    const val F3 = 175
    const val C5 = 523
    const val E5 = 659
    const val G5 = 784
    const val G6 = 1568

    fun resolve(cue: MarsFeedbackCue, mode: FeedbackOutputMode, context: CueDispatchContext = CueDispatchContext()): FeedbackDecision {
        if (cue == MarsFeedbackCue.SILENT_SELF_HEAL) {
            return FeedbackDecision(false, null, false, null, SUPPRESSED_BY_DESIGN)
        }
        val haptic = hapticFor(cue)?.let { if (context.enhanced) boost(it) else it }
        val vibrate = haptic != null && when (mode) {
            FeedbackOutputMode.FULL, FeedbackOutputMode.HAPTIC_ONLY -> true
            FeedbackOutputMode.SILENT -> cue.safetyCritical && context.keepSafetyHapticWhenSilent
        }
        // Anti-crosstalk iron rule: while the mic is capturing, *every* earcon is muted (including HARD_STOP —
        // the e-stop tears the capture down itself, and the haptic already confirms it).
        val audioSuppressed = when {
            mode == FeedbackOutputMode.SILENT -> SUPPRESSED_SILENT_MODE
            context.micWindow.capturing -> SUPPRESSED_MIC_CAPTURING
            mode == FeedbackOutputMode.HAPTIC_ONLY -> SUPPRESSED_HAPTIC_ONLY
            context.systemMutedOrDnd -> SUPPRESSED_SYSTEM_MUTED_OR_DND
            else -> null
        }
        val earcon = if (audioSuppressed == null) earconFor(cue)?.let { if (context.enhanced) louder(it) else it } else null
        return FeedbackDecision(
            shouldVibrate = vibrate,
            hapticPattern = if (vibrate) haptic else null,
            shouldPlaySound = earcon != null,
            earconSpec = earcon,
            suppressedReason = audioSuppressed ?: if (earcon == null) SUPPRESSED_BY_DESIGN else null,
        )
    }

    fun hapticFor(cue: MarsFeedbackCue): HapticPatternSpec? = when (cue) {
        MarsFeedbackCue.MIC_OPEN -> wave(0L to 0, 12L to 110, 40L to 0, 22L to 200)
        MarsFeedbackCue.MIC_CLOSE -> wave(0L to 0, 22L to 170, 40L to 0, 12L to 100)
        MarsFeedbackCue.ACK_TICK -> wave(0L to 0, 15L to 150)
        MarsFeedbackCue.MICRO_DETENT -> wave(0L to 0, 10L to 90)
        MarsFeedbackCue.SILENT_SELF_HEAL -> null
        MarsFeedbackCue.ATTENTION_HANDOFF -> wave(0L to 0, 35L to 120, 80L to 0, 35L to 170, 80L to 0, 55L to 230)
        MarsFeedbackCue.TASK_COMPLETE -> wave(0L to 0, 18L to 100, 60L to 0, 40L to 190)
        MarsFeedbackCue.HARD_STOP -> wave(0L to 0, 90L to 255, 50L to 0, 90L to 255)
    }

    fun earconFor(cue: MarsFeedbackCue): EarconToneSpec? = when (cue) {
        MarsFeedbackCue.MIC_OPEN -> tones(Triple(C5, 40, 0.28f), Triple(0, 10, 0f), Triple(G5, 40, 0.30f))
        MarsFeedbackCue.MIC_CLOSE -> tones(Triple(G5, 40, 0.26f), Triple(0, 10, 0f), Triple(C5, 40, 0.24f))
        MarsFeedbackCue.ACK_TICK -> tones(Triple(G6, 18, 0.14f))
        MarsFeedbackCue.MICRO_DETENT, MarsFeedbackCue.SILENT_SELF_HEAL -> null
        MarsFeedbackCue.ATTENTION_HANDOFF -> tones(Triple(E5, 80, 0.32f), Triple(0, 30, 0f), Triple(C5, 110, 0.34f))
        MarsFeedbackCue.TASK_COMPLETE -> tones(Triple(C5, 50, 0.26f), Triple(E5, 50, 0.28f), Triple(G5, 60, 0.30f))
        MarsFeedbackCue.HARD_STOP -> tones(Triple(A3, 110, 0.42f), Triple(0, 30, 0f), Triple(F3, 140, 0.45f))
    }

    private fun wave(vararg steps: Pair<Long, Int>): HapticPatternSpec =
        HapticPatternSpec(LongArray(steps.size) { steps[it].first }, IntArray(steps.size) { steps[it].second })

    private fun tones(vararg segments: Triple<Int, Int, Float>): EarconToneSpec =
        EarconToneSpec(segments.map { (hz, ms, gain) -> ToneSegment(hz, ms, gain) })

    private fun boost(spec: HapticPatternSpec): HapticPatternSpec {
        val amps = spec.amplitudes
        return HapticPatternSpec(spec.timingsMs, IntArray(amps.size) { (amps[it] * 1.25f).roundToInt().coerceIn(0, 255) })
    }

    private fun louder(spec: EarconToneSpec): EarconToneSpec = EarconToneSpec(
        spec.segments.map { it.copy(gain = (it.gain * 1.3f).coerceAtMost(1f)) },
        spec.sampleRateHz,
    )
}
