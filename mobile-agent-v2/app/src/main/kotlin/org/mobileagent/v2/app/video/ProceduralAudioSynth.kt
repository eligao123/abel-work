package org.mobileagent.v2.app.video

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure-Kotlin warm procedural background music & transition accent synthesizer with
 * RMS voice-activity ducking and `tanh` soft limiting (zero external codecs, zero harsh waves).
 */
object ProceduralAudioSynth {
    private val LOFI_CHORDS = arrayOf(
        doubleArrayOf(174.61, 207.65, 261.63, 311.13, 392.00), // Fm9
        doubleArrayOf(116.54, 174.61, 207.65, 261.63, 349.23), // Bbm9
        doubleArrayOf(155.56, 196.00, 233.08, 293.66, 349.23), // Eb9
        doubleArrayOf(103.83, 155.56, 196.00, 246.94, 311.13), // Abmaj7
    )
    private val PIANO_CHORDS = arrayOf(
        doubleArrayOf(261.63, 329.63, 392.00, 493.88), // Cmaj7
        doubleArrayOf(220.00, 261.63, 329.63, 392.00), // Am7
        doubleArrayOf(174.61, 220.00, 261.63, 329.63), // Fmaj7
        doubleArrayOf(196.00, 246.94, 293.66, 392.00), // G6
    )
    private val TECH_CHORDS = arrayOf(
        doubleArrayOf(146.83, 220.00, 261.63, 329.63), // Dm7
        doubleArrayOf(130.81, 196.00, 246.94, 329.63), // Cmaj7
        doubleArrayOf(116.54, 174.61, 220.00, 293.66), // Bbmaj7
        doubleArrayOf(110.00, 164.81, 196.00, 261.63), // Am7
    )

    fun synthesizeBgm(
        mood: VideoBgmMood,
        totalDurationMs: Long,
        sampleRateHz: Int = WavPcmParser.TARGET_SAMPLE_RATE,
    ): ShortArray {
        if (mood == VideoBgmMood.NONE || totalDurationMs <= 0L || sampleRateHz <= 0) {
            return ShortArray(0)
        }
        val totalSamples = ((totalDurationMs.coerceAtMost(VideoStoryboardPolicy.MAX_TOTAL_DURATION_MS) * sampleRateHz.toLong()) / 1_000L)
            .toInt()
            .coerceAtLeast(1)
        val out = FloatArray(totalSamples)
        val bpm = when (mood) {
            VideoBgmMood.LOFI_RHODES -> 78.0
            VideoBgmMood.WARM_PIANO -> 84.0
            VideoBgmMood.TECH_PULSE -> 104.0
            VideoBgmMood.NONE -> 78.0
        }
        val beatSec = 60.0 / bpm
        val barSec = beatSec * 4.0
        val chords = when (mood) {
            VideoBgmMood.LOFI_RHODES -> LOFI_CHORDS
            VideoBgmMood.WARM_PIANO -> PIANO_CHORDS
            VideoBgmMood.TECH_PULSE -> TECH_CHORDS
            VideoBgmMood.NONE -> LOFI_CHORDS
        }

        // Single-pole warm low-pass filter state.
        var lpState = 0.0
        val cutoffHz = when (mood) {
            VideoBgmMood.LOFI_RHODES -> 1_150.0
            VideoBgmMood.WARM_PIANO -> 1_650.0
            VideoBgmMood.TECH_PULSE -> 1_400.0
            VideoBgmMood.NONE -> 1_150.0
        }
        val alpha = 1.0 - exp(-2.0 * PI * cutoffHz / sampleRateHz.toDouble())
        val fadeInSamples = (sampleRateHz * 0.45).toInt().coerceAtLeast(1)
        val fadeOutSamples = (sampleRateHz * 1.2).toInt().coerceAtLeast(1)

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / sampleRateHz.toDouble()
            val progress = if (totalSamples <= 1) 0.0 else i.toDouble() / (totalSamples - 1).toDouble()
            val arc = emotionalArcAt(progress)
            val barIdx = (t / barSec).toInt() % chords.size
            val barT = t % barSec
            val beatT = t % beatSec
            val chord = chords[barIdx]

            var sample = when (mood) {
                VideoBgmMood.LOFI_RHODES -> {
                    val env = (1.0 - exp(-barT * 12.0)) * exp(-barT * 0.55)
                    var sum = 0.0
                    for (n in chord.indices) {
                        val f = chord[n]
                        sum += sin(2.0 * PI * f * t) * 0.22 + sin(4.0 * PI * f * t) * 0.045
                    }
                    // Gentle warm sub-bass thump on beats 1 and 3, scaled by the build/climax arc.
                    val kick = if ((barT < beatSec) || (barT >= beatSec * 2.0 && barT < beatSec * 3.0)) {
                        val kt = if (barT < beatSec) barT else barT - beatSec * 2.0
                        sin(2.0 * PI * (58.0 + 42.0 * exp(-kt * 28.0)) * kt) * exp(-kt * 13.0) * 0.22 * arc.rhythmAmount
                    } else 0.0
                    val shimmer = sin(2.0 * PI * chord[chord.size - 1] * 2.0 * t) * 0.035 * arc.shimmerAmount
                    sum * env * (0.82 + 0.18 * arc.rhythmAmount) + kick + shimmer
                }
                VideoBgmMood.WARM_PIANO -> {
                    var sum = 0.0
                    for (n in chord.indices) {
                        val noteStart = n * (beatSec * 0.55)
                        val nt = barT - noteStart
                        if (nt >= 0.0) {
                            val env = (1.0 - exp(-nt * 45.0)) * exp(-nt * 1.35)
                            val f = chord[n]
                            sum += (sin(2.0 * PI * f * nt) * 0.30 + sin(4.0 * PI * f * nt) * 0.06) * env
                        }
                    }
                    // Soft sustained pad underneath + gentle climax octave shimmer.
                    val pad = sin(2.0 * PI * (chord[0] * 0.5) * t) * (1.0 - exp(-barT * 5.0)) * exp(-barT * 0.35) * 0.14
                    val shimmer = sin(2.0 * PI * chord[chord.size - 1] * 2.0 * t) * 0.03 * arc.shimmerAmount
                    (sum + pad) * (0.85 + 0.15 * arc.rhythmAmount) + shimmer
                }
                VideoBgmMood.TECH_PULSE -> {
                    val padEnv = 0.55 + 0.45 * sin(2.0 * PI * (t / beatSec) * 0.5)
                    val pad = (sin(2.0 * PI * chord[0] * t) + sin(2.0 * PI * chord[1] * t) * 0.7) * 0.16 * padEnv
                    val pluckFreq = chord[((barT / (beatSec * 0.5)).toInt()) % chord.size] * 2.0
                    val pt = barT % (beatSec * 0.5)
                    val pluck = sin(2.0 * PI * pluckFreq * pt) * exp(-pt * 10.0) * 0.15 * arc.rhythmAmount
                    val pulse = sin(2.0 * PI * 72.0 * beatT) * exp(-beatT * 18.0) * 0.14 * arc.rhythmAmount
                    val shimmer = sin(2.0 * PI * chord[chord.size - 1] * 4.0 * t) * 0.03 * arc.shimmerAmount
                    pad + pluck + pulse + shimmer
                }
                VideoBgmMood.NONE -> 0.0
            }

            // Four-act cinematic emotional arc gain: 0–14% gentle intro, 14–55% build, 55–82% climax, 82–100% warm tail.
            sample *= arc.gain
            lpState += alpha * (sample - lpState)
            var outSample = lpState

            if (i < fadeInSamples) outSample *= i.toDouble() / fadeInSamples.toDouble()
            val remaining = totalSamples - 1 - i
            if (remaining < fadeOutSamples) outSample *= remaining.toDouble() / fadeOutSamples.toDouble()

            out[i] = outSample.toFloat()
        }

        val result = ShortArray(totalSamples)
        for (i in 0 until totalSamples) {
            val limited = tanh(out[i].toDouble() * 1.15)
            result[i] = (limited * 16_000.0).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return result
    }

    private data class EmotionalArc(
        val gain: Double,
        val rhythmAmount: Double,
        val shimmerAmount: Double,
    )

    private fun emotionalArcAt(progress: Double): EmotionalArc = when {
        progress < 0.14 -> {
            val u = (progress / 0.14).coerceIn(0.0, 1.0)
            EmotionalArc(gain = 0.58 + 0.34 * u, rhythmAmount = 0.30 + 0.15 * u, shimmerAmount = 0.0)
        }
        progress < 0.55 -> {
            val u = ((progress - 0.14) / 0.41).coerceIn(0.0, 1.0)
            EmotionalArc(gain = 0.92 + 0.08 * u, rhythmAmount = 0.45 + 0.55 * u, shimmerAmount = 0.20 * u)
        }
        progress < 0.82 -> {
            val u = ((progress - 0.55) / 0.27).coerceIn(0.0, 1.0)
            EmotionalArc(gain = 1.0, rhythmAmount = 1.0, shimmerAmount = 0.35 + 0.45 * sin(PI * u))
        }
        else -> {
            val u = ((progress - 0.82) / 0.18).coerceIn(0.0, 1.0)
            EmotionalArc(
                gain = 1.0 - 0.38 * u,
                rhythmAmount = 0.50 * (1.0 - u),
                shimmerAmount = 0.25 * (1.0 - u),
            )
        }
    }

    /** Loops or trims imported mono PCM BGM to exact target sample count with fade-in/out. */
    fun fitBgmToLength(rawBgm: ShortArray, targetSamples: Int, sampleRateHz: Int = WavPcmParser.TARGET_SAMPLE_RATE): ShortArray {
        if (rawBgm.isEmpty() || targetSamples <= 0) return ShortArray(0)
        val out = ShortArray(targetSamples)
        val fadeIn = (sampleRateHz * 0.35).toInt().coerceAtLeast(1)
        val fadeOut = (sampleRateHz * 1.2).toInt().coerceAtLeast(1)
        for (i in 0 until targetSamples) {
            var s = rawBgm[i % rawBgm.size].toDouble()
            if (i < fadeIn) s *= i.toDouble() / fadeIn.toDouble()
            val rem = targetSamples - 1 - i
            if (rem < fadeOut) s *= rem.toDouble() / fadeOut.toDouble()
            out[i] = s.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    /**
     * Mixes voice narration + warm BGM with RMS envelope ducking (-17dB under speech)
     * plus soft scene-transition swell accents and `tanh` soft limiting.
     */
    fun mixVoiceAndBgm(
        voicePcm: ShortArray,
        bgmPcm: ShortArray,
        boundaryMsList: List<Long>,
        sampleRateHz: Int = WavPcmParser.TARGET_SAMPLE_RATE,
        duckGain: Float = 0.14f,
        idleGain: Float = 0.40f,
    ): ShortArray {
        val totalSamples = maxOf(voicePcm.size, bgmPcm.size)
        if (totalSamples <= 0) return ShortArray(0)
        val hasVoice = voicePcm.any { it.toInt() != 0 }
        val mix = FloatArray(totalSamples)

        val windowSamples = ((sampleRateHz * 20L) / 1_000L).toInt().coerceAtLeast(1)
        val attackCoeff = exp(-1.0 / (sampleRateHz * 0.08)).toFloat()
        val releaseCoeff = exp(-1.0 / (sampleRateHz * 0.32)).toFloat()
        var currentGain = if (hasVoice) idleGain else 0.52f

        var i = 0
        while (i < totalSamples) {
            val end = minOf(i + windowSamples, totalSamples)
            var sumSq = 0.0
            if (hasVoice) {
                for (j in i until end) {
                    val v = if (j < voicePcm.size) voicePcm[j].toDouble() / 32_768.0 else 0.0
                    sumSq += v * v
                }
            }
            val rms = if (hasVoice) sqrt(sumSq / (end - i).coerceAtLeast(1)) else 0.0
            val targetGain = if (!hasVoice) 0.52f else if (rms > 0.018) duckGain else idleGain

            for (j in i until end) {
                val coeff = if (targetGain < currentGain) attackCoeff else releaseCoeff
                currentGain = coeff * currentGain + (1f - coeff) * targetGain
                val v = if (j < voicePcm.size) voicePcm[j] / 32_768f else 0f
                val b = if (j < bgmPcm.size) (bgmPcm[j] / 32_768f) * currentGain else 0f
                mix[j] = v * 0.96f + b
            }
            i = end
        }

        addTransitionAccents(mix, boundaryMsList, sampleRateHz)

        val out = ShortArray(totalSamples)
        for (idx in 0 until totalSamples) {
            val sample = mix[idx]
            val safe = if (sample.isFinite()) tanh(sample.toDouble() * 1.08) else 0.0
            out[idx] = (safe * 31_000.0).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    /**
     * Deterministic-seed cinematic transition accent: a low-pass filtered wind "whoosh" that
     * swells into the boundary plus a soft 60 Hz → 38 Hz sub-bass boom. Volume is tightly capped
     * (peak contribution well below the voice level) so it never blasts the listener's ears.
     */
    internal fun addTransitionAccents(
        pcm: FloatArray,
        boundaryMsList: List<Long>,
        sampleRateHz: Int,
    ) {
        if (pcm.isEmpty() || boundaryMsList.isEmpty() || sampleRateHz <= 0) return
        val whooshLeadSamples = ((sampleRateHz * 130L) / 1_000L).toInt().coerceAtLeast(1)
        val whooshLength = ((sampleRateHz * 360L) / 1_000L).toInt().coerceAtLeast(1)
        val boomLength = ((sampleRateHz * 420L) / 1_000L).toInt().coerceAtLeast(1)
        val whooshCenter = 130.0 / 360.0

        boundaryMsList.forEachIndexed { index, ms ->
            if (ms <= 0L) return@forEachIndexed
            val boundarySample = ((ms * sampleRateHz.toLong()) / 1_000L).toInt()
            if (boundarySample >= pcm.size) return@forEachIndexed

            // Deterministic LCG noise state seeded by boundary time + index (no Math.random).
            var state = (ms * 0x9E3779B1L) xor (index.toLong() * 0x85EBCA6BL) xor 0x2545F4914F6CDD1DL

            // Whoosh: band-swept low-passed wind noise (420 Hz → 1500 Hz → 520 Hz).
            val whooshStart = boundarySample - whooshLeadSamples
            var lp = 0.0
            for (k in 0 until whooshLength) {
                val pos = whooshStart + k
                if (pos < 0) continue
                if (pos >= pcm.size) break
                val u = k.toDouble() / whooshLength.toDouble()
                val env = if (u < whooshCenter) {
                    sin(PI * 0.5 * (u / whooshCenter)).pow(1.8)
                } else {
                    sin(PI * 0.5 * ((1.0 - u) / (1.0 - whooshCenter))).pow(2.2)
                }
                val cutoffHz = 420.0 + 1_080.0 * sin(PI * u)
                val alpha = 1.0 - exp(-2.0 * PI * cutoffHz / sampleRateHz.toDouble())
                state = state * 6364136223846793005L + 1442695040888963407L
                val noise = ((state shr 33).toInt()).toDouble() / 1_073_741_824.0
                lp += alpha * (noise - lp)
                pcm[pos] += (lp * env * 0.045).toFloat()
            }

            // Sub-boom: gentle 60 Hz → 38 Hz sweep decaying over ~420 ms.
            var phase = 0.0
            for (k in 0 until boomLength) {
                val pos = boundarySample + k
                if (pos >= pcm.size) break
                val t = k.toDouble() / sampleRateHz.toDouble()
                val u = k.toDouble() / boomLength.toDouble()
                val freq = 60.0 - 22.0 * u
                phase += 2.0 * PI * freq / sampleRateHz.toDouble()
                val env = (1.0 - exp(-t * 32.0)) * exp(-t * 6.5)
                pcm[pos] += (sin(phase) * env * 0.085).toFloat()
            }
        }
    }

    /**
     * Mixes narration + warm BGM + real-shot clip ambient audio. The ambient bed is preserved at
     * [clipAmbientGain] and ducks intelligently (~-10 dB) whenever the voice is speaking; transition
     * accents are layered on top and the output goes through the same `tanh` soft limiter so it
     * can never clip.
     */
    fun mixVoiceBgmAndClipAudio(
        voicePcm: ShortArray,
        bgmPcm: ShortArray,
        clipAmbientPcm: ShortArray,
        boundaryMsList: List<Long>,
        sampleRateHz: Int = WavPcmParser.TARGET_SAMPLE_RATE,
        clipAmbientGain: Float = 0.25f,
    ): ShortArray {
        val totalSamples = maxOf(voicePcm.size, bgmPcm.size, clipAmbientPcm.size)
        if (totalSamples <= 0 || sampleRateHz <= 0) return ShortArray(0)
        val hasVoice = voicePcm.any { it.toInt() != 0 }
        val ambientGain = if (clipAmbientGain.isFinite()) clipAmbientGain.coerceIn(0f, 1f) else 0.25f
        val mix = FloatArray(totalSamples)

        val windowSamples = ((sampleRateHz * 20L) / 1_000L).toInt().coerceAtLeast(1)
        val attackCoeff = exp(-1.0 / (sampleRateHz * 0.08)).toFloat()
        val releaseCoeff = exp(-1.0 / (sampleRateHz * 0.32)).toFloat()
        var currentGain = if (hasVoice) 0.40f else 0.52f
        var currentAmbientGain = ambientGain

        var i = 0
        while (i < totalSamples) {
            val end = minOf(i + windowSamples, totalSamples)
            var sumSq = 0.0
            if (hasVoice) {
                for (j in i until end) {
                    val v = if (j < voicePcm.size) voicePcm[j].toDouble() / 32_768.0 else 0.0
                    sumSq += v * v
                }
            }
            val rms = if (hasVoice) sqrt(sumSq / (end - i).coerceAtLeast(1)) else 0.0
            val speechActive = hasVoice && rms > 0.018
            val targetGain = if (!hasVoice) 0.52f else if (speechActive) 0.14f else 0.40f
            val targetAmbientGain = if (speechActive) ambientGain * 0.32f else ambientGain

            for (j in i until end) {
                val coeff = if (targetGain < currentGain) attackCoeff else releaseCoeff
                currentGain = coeff * currentGain + (1f - coeff) * targetGain
                val ambientCoeff = if (targetAmbientGain < currentAmbientGain) attackCoeff else releaseCoeff
                currentAmbientGain = ambientCoeff * currentAmbientGain + (1f - ambientCoeff) * targetAmbientGain

                val v = if (j < voicePcm.size) voicePcm[j] / 32_768f else 0f
                val b = if (j < bgmPcm.size) (bgmPcm[j] / 32_768f) * currentGain else 0f
                val amb = if (j < clipAmbientPcm.size) (clipAmbientPcm[j] / 32_768f) * currentAmbientGain else 0f
                mix[j] = v * 0.96f + b + amb
            }
            i = end
        }

        addTransitionAccents(mix, boundaryMsList, sampleRateHz)

        val out = ShortArray(totalSamples)
        for (idx in 0 until totalSamples) {
            val sample = mix[idx]
            val safe = if (sample.isFinite()) tanh(sample.toDouble() * 1.08) else 0.0
            out[idx] = (safe * 31_000.0).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }
}
