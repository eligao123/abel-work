package org.mobileagent.v2.app.ui.composer

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure waveform envelope for the voice bar: smooths raw mic/playback RMS into per-bar heights.
 * Time-based (not frame-based) so 60Hz and 120Hz panels animate identically.
 */
class WaveformEnvelope(
    val barCount: Int = DEFAULT_BARS,
    private val attackMs: Float = 28f,
    private val releaseMs: Float = 160f,
) {
    init {
        require(barCount in 3..64) { "barCount must be within 3..64" }
    }

    private var level = 0f
    private var target = 0f
    private var phase = 0.0
    private val heights = FloatArray(barCount) { MIN_FRACTION }

    /** Feed a normalized level (0..1). Non-finite input is treated as silence. */
    fun push(rawLevel: Float) {
        target = if (rawLevel.isFinite()) rawLevel.coerceIn(0f, 1f) else 0f
    }

    /** Convert 16-bit PCM RMS into a perceptual 0..1 level using continuous soft threshold. */
    fun pushPcmRms(rms: Double) {
        push(VoiceAudioRmsMath.pcmRmsToLevel(rms))
    }

    /**
     * Advance by [dtMs] and return bar heights as fractions in [MIN_FRACTION]..1.
     * When [active] is false the bars ease down to a calm flat line.
     */
    fun step(dtMs: Float, active: Boolean): FloatArray {
        val dt = if (dtMs.isFinite()) dtMs.coerceIn(0f, 100f) else 0f
        val goal = if (active) target else 0f
        val tau = if (goal > level) attackMs else releaseMs
        level += (goal - level) * (1f - exp(-dt / tau))
        phase = (phase + dt / 1000.0 * 2.0 * PI * 1.6) % (2.0 * PI * 1000.0)
        val center = (barCount - 1) / 2f
        for (i in 0 until barCount) {
            val distance = kotlin.math.abs(i - center) / (center.coerceAtLeast(1f))
            val taper = 1f - 0.55f * distance * distance
            val shimmer = 0.78f + 0.22f * sin(phase + i * 0.9).toFloat()
            heights[i] = (MIN_FRACTION + (1f - MIN_FRACTION) * level * taper * shimmer).coerceIn(MIN_FRACTION, 1f)
        }
        return heights.copyOf()
    }

    /** True once the envelope has visually settled (lets the view stop requesting frames). */
    fun isSettled(active: Boolean): Boolean = !active && level < 0.004f

    companion object {
        const val DEFAULT_BARS = 21
        const val MIN_FRACTION = 0.12f
    }
}
