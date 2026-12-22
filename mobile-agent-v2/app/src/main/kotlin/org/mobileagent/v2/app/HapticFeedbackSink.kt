package org.mobileagent.v2.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import java.util.concurrent.Executors

/** Semantic haptic cues emitted on settled orchestration milestones. */
enum class HapticCue {
    /** Single crisp light tap when an action finishes executing. */
    L1_EXECUTED,

    /** Medium-strong double pulse when entering L2 approval wait. */
    L2_AWAITING_APPROVAL,

    /** Triple urgent short pulses when Gate 1 blocks prompt injection. */
    GATE1_BLOCKED,

    /** Single strong long confirmation pulse on emergency stop. */
    EMERGENCY_STOP,

    /** Light-then-heavy double beat when a task completes normally. */
    TASK_COMPLETED,
}

/** Pure-Kotlin waveform definition compatible with Android VibrationEffect.createWaveform(..., -1). */
data class HapticWaveform(
    val timings: LongArray,
    val amplitudes: IntArray,
) {
    init {
        require(timings.isNotEmpty()) { "timings must not be empty" }
        require(timings.size == amplitudes.size) { "timings and amplitudes must have identical length" }
        require(timings.all { it > 0L }) { "every timing segment must be positive" }
        require(amplitudes.all { it in 0..MAX_AMPLITUDE }) { "every amplitude must be within 0..$MAX_AMPLITUDE" }
        require(amplitudes.any { it > 0 }) { "waveform must contain at least one active vibration pulse" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HapticWaveform) return false
        return timings.contentEquals(other.timings) && amplitudes.contentEquals(other.amplitudes)
    }

    override fun hashCode(): Int = 31 * timings.contentHashCode() + amplitudes.contentHashCode()

    companion object {
        const val MAX_AMPLITUDE = 255
    }
}

/** Deterministic mapping from each semantic cue to its distinct waveform parameters. */
object HapticWaveforms {
    fun forCue(cue: HapticCue): HapticWaveform = when (cue) {
        HapticCue.L1_EXECUTED -> HapticWaveform(
            timings = longArrayOf(25L),
            amplitudes = intArrayOf(160),
        )
        HapticCue.L2_AWAITING_APPROVAL -> HapticWaveform(
            timings = longArrayOf(40L, 60L, 40L),
            amplitudes = intArrayOf(180, 0, 180),
        )
        HapticCue.GATE1_BLOCKED -> HapticWaveform(
            timings = longArrayOf(25L, 35L, 25L, 35L, 25L),
            amplitudes = intArrayOf(220, 0, 220, 0, 220),
        )
        HapticCue.EMERGENCY_STOP -> HapticWaveform(
            timings = longArrayOf(80L),
            amplitudes = intArrayOf(255),
        )
        HapticCue.TASK_COMPLETED -> HapticWaveform(
            timings = longArrayOf(20L, 50L, 45L),
            amplitudes = intArrayOf(110, 0, 200),
        )
    }
}

/** Pure-Kotlin dispatch policy for accessibility-usage vibration and amplitude fallback. */
internal object HapticDispatchPolicy {
    @SuppressLint("InlinedApi")
    const val VIBRATION_USAGE: Int = VibrationAttributes.USAGE_ACCESSIBILITY

    fun resolveAmplitudes(amplitudes: IntArray, hasAmplitudeControl: Boolean): IntArray {
        if (hasAmplitudeControl) return amplitudes.copyOf()
        return IntArray(amplitudes.size) { index ->
            if (amplitudes[index] == 0) 0 else VibrationEffect.DEFAULT_AMPLITUDE
        }
    }
}

/** Decoupled sink for semantic haptic feedback; defaults to no-op in JVM tests. */
fun interface HapticFeedbackSink {
    fun emit(cue: HapticCue)

    companion object {
        val NO_OP: HapticFeedbackSink = HapticFeedbackSink {}
    }
}

/**
 * Android hardware haptic sink backed by API 31+ VibratorManager (with API 30 fallback),
 * a locally persisted enabled toggle (default true), and non-blocking silent degradation.
 */
class AndroidHapticFeedbackSink internal constructor(
    private val readEnabled: () -> Boolean,
    private val writeEnabled: (Boolean) -> Unit,
    private val dispatch: (HapticWaveform) -> Unit,
) : HapticFeedbackSink {
    constructor(context: Context) : this(
        readEnabled = { preferences(context.applicationContext).getBoolean(KEY_HAPTICS_ENABLED, true) },
        writeEnabled = { enabled ->
            preferences(context.applicationContext).edit().putBoolean(KEY_HAPTICS_ENABLED, enabled).apply()
        },
        dispatch = androidDispatcher(context.applicationContext),
    )

    var enabled: Boolean
        get() = runCatching { readEnabled() }.getOrDefault(true)
        set(value) {
            runCatching { writeEnabled(value) }
        }

    override fun emit(cue: HapticCue) {
        if (!enabled) return
        runCatching { dispatch(HapticWaveforms.forCue(cue)) }
    }

    private companion object {
        private const val LOG_TAG = "V2Haptics"
        private const val PREFS_NAME = "v2_semantic_haptics"
        private const val KEY_HAPTICS_ENABLED = "semantic_haptics_enabled"

        private val hapticExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "v2-semantic-haptics").apply { isDaemon = true }
        }

        private fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        private fun androidDispatcher(appContext: Context): (HapticWaveform) -> Unit = { waveform ->
            try {
                hapticExecutor.execute {
                    try {
                        val vibrator = resolveVibrator(appContext) ?: return@execute
                        if (!vibrator.hasVibrator()) return@execute
                        val amplitudes = HapticDispatchPolicy.resolveAmplitudes(
                            waveform.amplitudes,
                            vibrator.hasAmplitudeControl(),
                        )
                        val effect = VibrationEffect.createWaveform(waveform.timings, amplitudes, -1)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val attributes = VibrationAttributes.Builder()
                                .setUsage(HapticDispatchPolicy.VIBRATION_USAGE)
                                .build()
                            vibrator.vibrate(effect, attributes)
                        } else {
                            @Suppress("DEPRECATION")
                            vibrator.vibrate(effect)
                        }
                    } catch (error: Throwable) {
                        runCatching { Log.w(LOG_TAG, "Haptic dispatch failed: ${error::class.simpleName}") }
                    }
                }
            } catch (error: Throwable) {
                runCatching { Log.w(LOG_TAG, "Haptic dispatch failed: ${error::class.simpleName}") }
            }
        }

        private fun resolveVibrator(context: Context): Vibrator? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Vibrator::class.java)
            }
    }
}
