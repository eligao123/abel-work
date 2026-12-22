package org.mobileagent.v2.app.feedback

import org.mobileagent.v2.spi.feedback.EarconToneSpec
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure-Kotlin in-memory earcon synthesizer generating 16-bit signed little-endian mono PCM
 * with smooth raised-cosine fade-in/fade-out envelopes (zero binary audio asset files, zero clicks).
 */
object PureKotlinEarconSynthesizer {
    const val DEFAULT_FADE_MS = 8
    private const val HEADROOM_SCALE = 0.92 * 32767.0
    private const val FUNDAMENTAL_WEIGHT = 0.88
    private const val SECOND_HARMONIC_WEIGHT = 0.12

    /** Synthesizes the [EarconToneSpec] into a 16-bit signed PCM sample array. */
    fun synthesizeSamples(
        spec: EarconToneSpec,
        fadeMs: Int = DEFAULT_FADE_MS,
    ): ShortArray {
        require(fadeMs >= 0) { "fadeMs must be non-negative, got $fadeMs" }
        val sampleRate = spec.sampleRateHz
        val totalSamples = sampleRate * spec.totalDurationMs / 1_000
        val output = ShortArray(totalSamples)
        val requestedFadeSamples = (sampleRate.toLong() * fadeMs / 1_000L).coerceAtMost(totalSamples.toLong()).toInt()

        var cursor = 0
        var elapsedMs = 0
        for (seg in spec.segments) {
            elapsedMs += seg.durationMs
            val count = sampleRate * elapsedMs / 1_000 - cursor
            if (seg.frequencyHz <= 0 || seg.gain <= 0f) {
                cursor += count
                continue
            }
            val fadeSamples = requestedFadeSamples.coerceAtMost(count / 2)
            val twoPiFreqOverRate = 2.0 * PI * seg.frequencyHz.toDouble() / sampleRate.toDouble()
            val scale = seg.gain.toDouble() * HEADROOM_SCALE

            for (i in 0 until count) {
                val env = raisedCosineEnvelope(index = i, total = count, fadeSamples = fadeSamples)
                val phase = twoPiFreqOverRate * i.toDouble()
                val wave = FUNDAMENTAL_WEIGHT * sin(phase) + SECOND_HARMONIC_WEIGHT * sin(2.0 * phase)
                val scaled = (wave * env * scale).roundToInt().coerceIn(-32767, 32767)
                output[cursor + i] = scaled.toShort()
            }
            cursor += count
        }
        return output
    }

    /** Synthesizes the [EarconToneSpec] into a 16-bit signed little-endian mono PCM byte array. */
    fun synthesizePcm16(
        spec: EarconToneSpec,
        fadeMs: Int = DEFAULT_FADE_MS,
    ): ByteArray {
        val samples = synthesizeSamples(spec = spec, fadeMs = fadeMs)
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val sample = samples[i].toInt()
            val offset = i * 2
            bytes[offset] = (sample and 0xFF).toByte()
            bytes[offset + 1] = ((sample ushr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun raisedCosineEnvelope(index: Int, total: Int, fadeSamples: Int): Double {
        if (total <= 2) return 0.0
        if (index == 0 || index == total - 1) return 0.0
        if (fadeSamples <= 0) return 1.0
        if (index < fadeSamples) {
            val ratio = index.toDouble() / fadeSamples.toDouble()
            return 0.5 * (1.0 - cos(PI * ratio))
        }
        val tailIndex = total - 1 - index
        if (tailIndex < fadeSamples) {
            val ratio = tailIndex.toDouble() / fadeSamples.toDouble()
            return 0.5 * (1.0 - cos(PI * ratio))
        }
        return 1.0
    }
}
