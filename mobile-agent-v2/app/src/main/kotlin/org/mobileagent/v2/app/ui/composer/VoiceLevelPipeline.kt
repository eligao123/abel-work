package org.mobileagent.v2.app.ui.composer

import kotlin.math.sin
import kotlin.math.sqrt

enum class VoiceLevelDirection {
    INPUT,
    OUTPUT,
}

data class VoiceLevelSignal(
    val level: Float,
    val direction: VoiceLevelDirection,
    val isTerminal: Boolean = false,
    val isBargeIn: Boolean = false,
    val noPcmTtsActive: Boolean = false,
)

data class ResolvedVoiceAudio(
    val isSpeaking: Boolean,
    val effectiveLevel: Float,
    val direction: VoiceLevelDirection,
)

/** Pure-Kotlin RMS math matching /tmp/mars_voiceprint_plan_c_demo.html SSOT. */
object VoiceAudioRmsMath {
    const val RMS_FLOOR: Double = 100.0
    const val RMS_MAX: Double = 32767.0
    const val RMS_GAIN: Double = 4.0
    const val THROTTLE_MS: Long = 33L
    const val OUTPUT_HOLD_MS: Long = 300L

    fun clamp01(value: Double): Double {
        if (!value.isFinite()) return 0.0
        return when {
            value < 0.0 -> 0.0
            value > 1.0 -> 1.0
            else -> value
        }
    }

    fun clamp01(value: Float): Float {
        if (!value.isFinite()) return 0f
        return value.coerceIn(0f, 1f)
    }

    /** Continuous soft-threshold RMS -> perceptual 0f..1f level (eliminates jump at rms=100). */
    fun pcmRmsToLevel(rms: Double): Float {
        if (!rms.isFinite() || rms <= RMS_FLOOR) return 0f
        val effective = clamp01((rms - RMS_FLOOR) / (RMS_MAX - RMS_FLOOR))
        return clamp01(sqrt(effective * RMS_GAIN)).toFloat()
    }

    fun pcm16ShortRms(samples: ShortArray, count: Int = samples.size): Double {
        val n = count.coerceIn(0, samples.size)
        if (n <= 0) return 0.0
        var sumSq = 0.0
        for (i in 0 until n) {
            val s = samples[i].toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / n)
    }

    /** Maps Android SpeechRecognizer onRmsChanged(rmsdB) (-2f..10f typical) to 0f..1f. */
    fun speechRecognizerRmsDbToLevel(rmsdB: Float): Float {
        if (!rmsdB.isFinite()) return 0f
        return ((rmsdB - (-2f)) / 12f).coerceIn(0f, 1f)
    }

    /** Lightweight rhythmic envelope ONLY for no-PCM TTS paths (never used when PCM exists). */
    fun noPcmTtsEnvelopeLevel(timeSec: Double): Float {
        val rms = 1400.0 + maxOf(0.0, sin(timeSec * 3.1)) * 1650.0 + sin(timeSec * 7.8) * 420.0
        return pcmRmsToLevel(rms)
    }
}

/**
 * Thread-safe ~30Hz (33ms) audio level throttler.
 * Terminal 0f always bypasses interval throttling and deduplicates repeated 0f emissions.
 */
class VoiceLevelThrottler(
    private val minIntervalMs: Long = VoiceAudioRmsMath.THROTTLE_MS,
) {
    private val lock = Any()
    private var lastEmitMs: Long = Long.MIN_VALUE / 4
    private var lastVal: Float = -1f

    fun tryEmit(rawLevel: Float, nowMs: Long, isTerminal: Boolean = false): Float? = synchronized(lock) {
        val clamped = VoiceAudioRmsMath.clamp01(rawLevel)
        if (clamped == 0f) {
            if (lastVal == 0f) return null
            if (isTerminal || lastVal > 0f) {
                lastEmitMs = nowMs
                lastVal = 0f
                return 0f
            }
        }
        if (lastEmitMs == Long.MIN_VALUE / 4 || nowMs - lastEmitMs >= minIntervalMs) {
            lastEmitMs = nowMs
            lastVal = clamped
            return clamped
        }
        null
    }

    fun reset() = synchronized(lock) {
        lastEmitMs = Long.MIN_VALUE / 4
        lastVal = -1f
    }
}

/**
 * Thread-safe INPUT/OUTPUT level arbiter with 300ms OUTPUT hold window and instant Barge-in release.
 * While OUTPUT hold is active, concurrent INPUT echo/noise floor is ignored so particles do not flicker.
 */
class VoiceDuplexLevelArbiter(
    private val outputHoldMs: Long = VoiceAudioRmsMath.OUTPUT_HOLD_MS,
) {
    private val lock = Any()
    private var lastOutputActiveMs: Long = Long.MIN_VALUE / 4
    private var noPcmTtsActive: Boolean = false
    private var latestOutputLevel: Float = 0f
    private var latestInputLevel: Float = 0f

    fun onSignal(signal: VoiceLevelSignal, nowMs: Long, isMuted: Boolean) = synchronized(lock) {
        if (signal.isBargeIn) {
            if (!isMuted) {
                lastOutputActiveMs = Long.MIN_VALUE / 4
                noPcmTtsActive = false
                latestOutputLevel = 0f
            } else {
                latestOutputLevel = 0f
            }
            return@synchronized
        }
        when (signal.direction) {
            VoiceLevelDirection.OUTPUT -> {
                noPcmTtsActive = signal.noPcmTtsActive
                if (signal.isTerminal && signal.level <= 0f && !signal.noPcmTtsActive) {
                    lastOutputActiveMs = Long.MIN_VALUE / 4
                    latestOutputLevel = 0f
                } else if (signal.noPcmTtsActive || signal.level > 0f) {
                    lastOutputActiveMs = nowMs
                    latestOutputLevel = VoiceAudioRmsMath.clamp01(signal.level)
                }
            }
            VoiceLevelDirection.INPUT -> {
                latestInputLevel = if (isMuted || (signal.isTerminal && signal.level <= 0f)) {
                    0f
                } else {
                    VoiceAudioRmsMath.clamp01(signal.level)
                }
            }
        }
    }

    fun isSpeaking(nowMs: Long): Boolean = synchronized(lock) {
        isOutputHoldActiveLocked(nowMs)
    }

    fun resolve(nowMs: Long, isMuted: Boolean, timeSecForNoPcmTts: Double = 0.0): ResolvedVoiceAudio = synchronized(lock) {
        if (isOutputHoldActiveLocked(nowMs)) {
            val level = if (noPcmTtsActive) {
                VoiceAudioRmsMath.noPcmTtsEnvelopeLevel(timeSecForNoPcmTts)
            } else {
                latestOutputLevel
            }
            ResolvedVoiceAudio(
                isSpeaking = true,
                effectiveLevel = level,
                direction = VoiceLevelDirection.OUTPUT,
            )
        } else {
            ResolvedVoiceAudio(
                isSpeaking = false,
                effectiveLevel = if (isMuted) 0f else latestInputLevel,
                direction = VoiceLevelDirection.INPUT,
            )
        }
    }

    fun reset() = synchronized(lock) {
        lastOutputActiveMs = Long.MIN_VALUE / 4
        noPcmTtsActive = false
        latestOutputLevel = 0f
        latestInputLevel = 0f
    }

    private fun isOutputHoldActiveLocked(nowMs: Long): Boolean {
        if (noPcmTtsActive) return true
        if (lastOutputActiveMs == Long.MIN_VALUE / 4) return false
        val elapsed = nowMs - lastOutputActiveMs
        return elapsed in 0L..outputHoldMs
    }
}
