package org.mobileagent.v2.app.video

import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Timeline span (normalized slide progress) assigned to one subtitle chunk. */
data class SubtitleChunkSpan(
    val text: String,
    val startProgress: Float,
    val endProgress: Float,
)

/**
 * Pure-Kotlin RMS energy-valley subtitle aligner (zero Android dependency).
 * Computes a 20 ms windowed RMS envelope of the slide narration PCM, then snaps each expected
 * character-count boundary to the quietest silence valley within ±18% progress so subtitles cut
 * on real pauses. Falls back to proportional-by-character-count spans when audio is missing or
 * the energy envelope is flat. Output spans are strictly monotonic and cover `[0f..1f]`.
 */
object SubtitleVadAligner {
    private const val WINDOW_MS = 20
    private const val SEARCH_RADIUS_PROGRESS = 0.18f
    private const val MIN_BOUNDARY_GAP = 0.004f
    private const val FLATNESS_RATIO = 0.06f
    private const val VALLEY_FLOOR_TOLERANCE = 0.08f

    fun alignChunksToPcm(
        chunks: List<String>,
        slidePcm: ShortArray?,
        sampleRateHz: Int = WavPcmParser.TARGET_SAMPLE_RATE,
    ): List<SubtitleChunkSpan> {
        val clean = chunks.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) return emptyList()
        if (clean.size == 1) return listOf(SubtitleChunkSpan(clean[0], 0f, 1f))

        val proportional = proportionalBoundaries(clean)
        val envelope = slidePcm
            ?.takeIf { it.isNotEmpty() && sampleRateHz > 0 }
            ?.let { computeWindowRmsEnvelope(it, sampleRateHz) }
        if (envelope == null || envelope.size < 3 || isFlatEnergy(envelope)) {
            return spansFromBoundaries(clean, proportional)
        }

        var minVal = Float.MAX_VALUE
        var maxVal = Float.MIN_VALUE
        for (v in envelope) {
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
        }

        val boundaries = FloatArray(clean.size + 1)
        boundaries[0] = 0f
        boundaries[clean.size] = 1f
        for (i in 1 until clean.size) {
            val expected = proportional[i]
            val lowerBound = boundaries[i - 1] + MIN_BOUNDARY_GAP
            val upperBound = 1f - (clean.size - i) * MIN_BOUNDARY_GAP
            val lo = maxOf(lowerBound, expected - SEARCH_RADIUS_PROGRESS)
            val hi = minOf(upperBound, expected + SEARCH_RADIUS_PROGRESS)
            val chosen = if (hi > lo) {
                findValleyProgress(envelope, lo, hi, expected, minVal, maxVal)
            } else {
                expected
            }
            boundaries[i] = chosen.coerceIn(lowerBound, upperBound)
        }
        boundaries[clean.size] = 1f
        return spansFromBoundaries(clean, boundaries)
    }

    /** 20 ms window RMS envelope (smoothed with a [1,2,1]/4 kernel for stable valley centers). */
    fun computeWindowRmsEnvelope(
        pcm: ShortArray,
        sampleRateHz: Int = WavPcmParser.TARGET_SAMPLE_RATE,
        windowMs: Int = WINDOW_MS,
    ): FloatArray {
        if (pcm.isEmpty() || sampleRateHz <= 0) return FloatArray(0)
        val windowSamples = ((sampleRateHz.toLong() * windowMs.coerceAtLeast(1)) / 1_000L).toInt().coerceAtLeast(1)
        val windowCount = (pcm.size + windowSamples - 1) / windowSamples
        if (windowCount <= 0) return FloatArray(0)
        val raw = FloatArray(windowCount)
        for (w in 0 until windowCount) {
            val start = w * windowSamples
            val end = minOf(start + windowSamples, pcm.size)
            var sum = 0.0
            for (i in start until end) {
                val v = pcm[i].toDouble() / 32_768.0
                sum += v * v
            }
            raw[w] = sqrt(sum / (end - start).coerceAtLeast(1).toDouble()).toFloat()
        }
        if (windowCount < 3) return raw
        val smoothed = FloatArray(windowCount)
        for (w in 0 until windowCount) {
            val prev = raw[(w - 1).coerceAtLeast(0)]
            val cur = raw[w]
            val next = raw[(w + 1).coerceAtMost(windowCount - 1)]
            smoothed[w] = (prev + 2f * cur + next) / 4f
        }
        return smoothed
    }

    private fun isFlatEnergy(envelope: FloatArray): Boolean {
        if (envelope.isEmpty()) return true
        var min = Float.MAX_VALUE
        var max = Float.MIN_VALUE
        for (v in envelope) {
            if (v < min) min = v
            if (v > max) max = v
        }
        if (max <= 1e-5f) return true
        return (max - min) <= max * FLATNESS_RATIO
    }

    private fun findValleyProgress(
        envelope: FloatArray,
        lo: Float,
        hi: Float,
        expectedProgress: Float,
        minVal: Float,
        maxVal: Float,
    ): Float {
        val lastIndex = envelope.size - 1
        if (lastIndex <= 0) return (lo + hi) * 0.5f
        val startIdx = (lo * lastIndex).roundToInt().coerceIn(0, lastIndex)
        val endIdx = (hi * lastIndex).roundToInt().coerceIn(startIdx, lastIndex)
        var bestIdx = startIdx
        var bestVal = Float.MAX_VALUE
        for (i in startIdx..endIdx) {
            val v = envelope[i]
            if (v < bestVal) {
                bestVal = v
                bestIdx = i
            }
        }
        // Collect contiguous valley-floor plateaus inside the window and pick the one whose center
        // is closest to the expected char-count cut point (avoids re-picking a previous wide valley).
        val floorThreshold = minVal + (maxVal - minVal) * VALLEY_FLOOR_TOLERANCE
        var bestCenterIdx = bestIdx.toFloat()
        var bestDistance = Float.MAX_VALUE
        var i = startIdx
        while (i <= endIdx) {
            if (envelope[i] <= floorThreshold) {
                var j = i
                while (j + 1 <= endIdx && envelope[j + 1] <= floorThreshold) j++
                val center = (i + j) / 2.0f
                val distance = kotlin.math.abs(center / lastIndex.toFloat() - expectedProgress)
                if (distance < bestDistance) {
                    bestDistance = distance
                    bestCenterIdx = center
                }
                i = j + 1
            } else {
                i++
            }
        }
        if (bestDistance == Float.MAX_VALUE) bestCenterIdx = bestIdx.toFloat()
        return (bestCenterIdx / lastIndex.toFloat()).coerceIn(0f, 1f)
    }

    private fun proportionalBoundaries(clean: List<String>): FloatArray {
        val total = clean.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)
        val out = FloatArray(clean.size + 1)
        var acc = 0
        for (i in clean.indices) {
            acc += clean[i].length.coerceAtLeast(1)
            out[i + 1] = (acc.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        }
        out[0] = 0f
        out[clean.size] = 1f
        return out
    }

    private fun spansFromBoundaries(clean: List<String>, boundaries: FloatArray): List<SubtitleChunkSpan> {
        val out = ArrayList<SubtitleChunkSpan>(clean.size)
        for (i in clean.indices) {
            val start = boundaries[i].coerceIn(0f, 1f)
            val end = boundaries[i + 1].coerceIn(start, 1f)
            out += SubtitleChunkSpan(clean[i], start, end)
        }
        return out
    }
}