package org.mobileagent.v2.spi.feedback

import java.util.Collections

/**
 * High-value semantic feedback events emitted only at meaningful state boundaries.
 * Pure Kotlin & UniFFI-friendly (zero Android or JSON dependencies).
 */
enum class FeedbackEvent {
    FAST_BRAIN_DONE,
    SLOW_BRAIN_HANDOFF,
    INTERVENTION_REQUIRED,
    L2_BLOCKED,
    EMERGENCY_STOP,
    VOICE_MIC_OPEN,
    VOICE_MIC_CLOSED,
    VOICE_BARGE_IN,
}

/**
 * User-selectable tactile & earcon feedback strategy, designed for seamless extension
 * to full accessibility modes and future Rust-side dispatch.
 */
enum class FeedbackProfile {
    STANDARD_LIGHT,
    HAPTIC_ONLY,
    ACCESSIBLE_ENHANCED,
    OFF,
}

/**
 * Flat waveform descriptor for physical tactile motors.
 * Enforces non-empty equal-length arrays, non-negative timings, and amplitudes in `[0, 255]`.
 */
class HapticPatternSpec(
    timingsMs: LongArray,
    amplitudes: IntArray,
) {
    private val durations = timingsMs.copyOf()
    private val levels = amplitudes.copyOf()

    init {
        require(durations.isNotEmpty()) { "timingsMs must not be empty" }
        require(durations.size == levels.size) {
            "timingsMs (${durations.size}) and amplitudes (${levels.size}) must have identical length"
        }
        require(durations.all { it >= 0L }) { "timingsMs must contain only non-negative values" }
        require(levels.all { it in 0..255 }) { "amplitudes must be within 0..255" }
    }

    val timingsMs: LongArray get() = durations.copyOf()
    val amplitudes: IntArray get() = levels.copyOf()
    val totalDurationMs: Long = durations.fold(0L) { total, duration ->
        require(duration <= Long.MAX_VALUE - total) { "haptic duration overflows" }
        total + duration
    }
    val maxAmplitude: Int get() = levels.max()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HapticPatternSpec) return false
        return durations.contentEquals(other.durations) && levels.contentEquals(other.levels)
    }

    override fun hashCode(): Int = 31 * durations.contentHashCode() + levels.contentHashCode()
}

/**
 * Single tone or silence segment (`frequencyHz == 0` represents an inter-note pause).
 */
data class ToneSegment(
    val frequencyHz: Int,
    val durationMs: Int,
    val gain: Float,
) {
    init {
        require(frequencyHz in 0..MAX_FREQUENCY_HZ) {
            "frequencyHz must be within 0..$MAX_FREQUENCY_HZ, got $frequencyHz"
        }
        require(durationMs > 0) { "durationMs must be positive, got $durationMs" }
        require(gain.isFinite() && gain in 0f..1f) { "gain must be finite and within 0..1, got $gain" }
    }

    companion object {
        const val MAX_FREQUENCY_HZ = 12_000
    }
}

/**
 * Compact synthesized earcon descriptor (single note or short chord/sequence) bounded to `<= 350ms`.
 */
class EarconToneSpec(
    segments: List<ToneSegment>,
    val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
) {
    val segments: List<ToneSegment> = Collections.unmodifiableList(segments.toList())
    private val durationMs: Long = this.segments.sumOf { it.durationMs.toLong() }

    init {
        require(segments.isNotEmpty()) { "segments must not be empty" }
        require(sampleRateHz in MIN_SAMPLE_RATE_HZ..MAX_SAMPLE_RATE_HZ) {
            "sampleRateHz must be within $MIN_SAMPLE_RATE_HZ..$MAX_SAMPLE_RATE_HZ, got $sampleRateHz"
        }
        require(durationMs in 1L..MAX_TOTAL_DURATION_MS.toLong()) {
            "Earcon total duration must be within 1..$MAX_TOTAL_DURATION_MS ms, got $durationMs ms"
        }
    }

    val totalDurationMs: Int get() = durationMs.toInt()

    override fun equals(other: Any?): Boolean =
        other is EarconToneSpec && sampleRateHz == other.sampleRateHz && segments == other.segments

    override fun hashCode(): Int = 31 * segments.hashCode() + sampleRateHz

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 24_000
        const val MIN_SAMPLE_RATE_HZ = 8_000
        const val MAX_SAMPLE_RATE_HZ = 48_000
        const val MAX_TOTAL_DURATION_MS = 350
    }
}

/** Runtime audio/system context evaluated before rendering any tactile or sound cue. */
data class FeedbackDispatchContext(
    val isVoiceAudioActive: Boolean = false,
    val isSystemMutedOrDnd: Boolean = false,
)

/** Deterministic resolution output describing what physical outputs are permitted. */
data class FeedbackDecision(
    val shouldVibrate: Boolean,
    val hapticPattern: HapticPatternSpec? = null,
    val shouldPlaySound: Boolean,
    val earconSpec: EarconToneSpec? = null,
    val suppressedReason: String? = null,
)

/** Pure-Kotlin feedback dispatcher contract shared across UI, orchestrators, and future native bridges. */
interface MarsFeedbackDispatcher {
    fun currentProfile(): FeedbackProfile

    fun setProfile(profile: FeedbackProfile)

    fun emit(
        event: FeedbackEvent,
        context: FeedbackDispatchContext = FeedbackDispatchContext(),
    ): FeedbackDecision
}
