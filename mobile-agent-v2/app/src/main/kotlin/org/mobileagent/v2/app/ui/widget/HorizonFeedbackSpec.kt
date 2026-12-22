package org.mobileagent.v2.app.ui.widget

import kotlin.math.PI
import kotlin.math.sin

/** Pure JVM cue policy and short, windowed PCM synthesis for Horizon micro feedback. */
internal object HorizonFeedbackSpec {
    enum class HorizonCue {
        COLD_START_BLOOM, SPHERE_SCATTER, SPHERE_GATHER, IME_SINK, PLUS_OPEN,
        TOOL_TAP, RIPPLE_TOUCH, FIRST_TOKEN, VOICE_START, VOICE_END, WAIT_HUMAN, EMERGENCY_STOP,
    }

    data class Policy(val durationMs: Int, val frequencyHz: Double, val amplitude: Double, val haptic: Boolean, val audio: Boolean)

    fun policy(cue: HorizonCue, reducedMotion: Boolean = false, elderCare: Boolean = false): Policy {
        val motionDisabled = reducedMotion || elderCare
        val base = when (cue) {
            HorizonCue.COLD_START_BLOOM -> Policy(110, 523.0, 0.10, true, true)
            HorizonCue.SPHERE_SCATTER -> Policy(75, 392.0, 0.08, true, true)
            HorizonCue.SPHERE_GATHER -> Policy(80, 440.0, 0.08, true, true)
            HorizonCue.IME_SINK, HorizonCue.RIPPLE_TOUCH -> Policy(0, 0.0, 0.0, false, false)
            HorizonCue.PLUS_OPEN -> Policy(55, 587.0, 0.07, true, true)
            HorizonCue.TOOL_TAP -> Policy(40, 784.0, 0.06, true, true)
            HorizonCue.FIRST_TOKEN -> Policy(35, 659.0, 0.045, false, true)
            HorizonCue.VOICE_START -> Policy(90, 523.0, 0.07, true, true)
            HorizonCue.VOICE_END -> Policy(65, 392.0, 0.06, true, true)
            HorizonCue.WAIT_HUMAN -> Policy(120, 659.0, 0.0, true, false)
            HorizonCue.EMERGENCY_STOP -> Policy(160, 220.0, 0.0, true, false)
        }
        return if (motionDisabled && cue !in setOf(HorizonCue.TOOL_TAP, HorizonCue.WAIT_HUMAN, HorizonCue.EMERGENCY_STOP))
            base.copy(haptic = false, audio = false)
        else base
    }

    fun synthesizePcm16(cue: HorizonCue, sampleRate: Int = 24_000): ShortArray {
        require(sampleRate in 8_000..192_000)
        val spec = policy(cue)
        if (!spec.audio || spec.durationMs <= 0) return ShortArray(0)
        val count = sampleRate * spec.durationMs / 1_000
        return ShortArray(count) { index ->
            val t = index.toDouble() / sampleRate
            val phase = 2.0 * PI * spec.frequencyHz * t
            val envelope = (sin(PI * index / (count - 1).coerceAtLeast(1))).coerceAtLeast(0.0)
            (sin(phase) * envelope * spec.amplitude * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
