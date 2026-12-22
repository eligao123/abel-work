package org.mobileagent.v2.app

import android.os.VibrationAttributes
import android.os.VibrationEffect
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HapticFeedbackTest {
    @Test
    fun allFiveCuesHaveValidAndMutuallyDistinctWaveforms() {
        val cues = HapticCue.entries
        assertEquals(
            setOf(
                HapticCue.L1_EXECUTED,
                HapticCue.L2_AWAITING_APPROVAL,
                HapticCue.GATE1_BLOCKED,
                HapticCue.EMERGENCY_STOP,
                HapticCue.TASK_COMPLETED,
            ),
            cues.toSet(),
        )

        val l1 = HapticWaveforms.forCue(HapticCue.L1_EXECUTED)
        assertArrayEquals(longArrayOf(25L), l1.timings)
        assertArrayEquals(intArrayOf(160), l1.amplitudes)

        val waveforms = cues.map { cue -> cue to HapticWaveforms.forCue(cue) }
        for ((_, waveform) in waveforms) {
            assertTrue(waveform.timings.isNotEmpty())
            assertEquals(waveform.timings.size, waveform.amplitudes.size)
            assertTrue(waveform.timings.all { it > 0L })
            assertTrue(waveform.amplitudes.all { it in 0..HapticWaveform.MAX_AMPLITUDE })
            assertTrue(waveform.amplitudes.any { it > 0 })
        }

        // Every cue must map to a unique waveform signature so tactile signals are distinguishable.
        assertEquals(cues.size, waveforms.map { it.second }.toSet().size)
    }

    @Test
    fun dispatchPolicyUsesAccessibilityUsageAndHandlesMissingAmplitudeControl() {
        assertEquals(VibrationAttributes.USAGE_ACCESSIBILITY, HapticDispatchPolicy.VIBRATION_USAGE)

        val raw = HapticWaveforms.forCue(HapticCue.L2_AWAITING_APPROVAL).amplitudes
        assertArrayEquals(intArrayOf(180, 0, 180), HapticDispatchPolicy.resolveAmplitudes(raw, hasAmplitudeControl = true))
        assertArrayEquals(
            intArrayOf(VibrationEffect.DEFAULT_AMPLITUDE, 0, VibrationEffect.DEFAULT_AMPLITUDE),
            HapticDispatchPolicy.resolveAmplitudes(raw, hasAmplitudeControl = false),
        )
    }

    @Test
    fun waveformValidationRejectsIllegalArguments() {
        assertThrows(IllegalArgumentException::class.java) {
            HapticWaveform(longArrayOf(), intArrayOf())
        }
        assertThrows(IllegalArgumentException::class.java) {
            HapticWaveform(longArrayOf(20L, 30L), intArrayOf(128))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HapticWaveform(longArrayOf(0L), intArrayOf(128))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HapticWaveform(longArrayOf(20L), intArrayOf(256))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HapticWaveform(longArrayOf(20L), intArrayOf(0))
        }
    }

    @Test
    fun androidSinkRespectsToggleAndIsSilentNoOpWhenDisabled() {
        var persistedEnabled = true
        val dispatched = mutableListOf<HapticWaveform>()
        val sink = AndroidHapticFeedbackSink(
            readEnabled = { persistedEnabled },
            writeEnabled = { persistedEnabled = it },
            dispatch = { dispatched += it },
        )

        assertTrue(sink.enabled)
        sink.emit(HapticCue.L1_EXECUTED)
        assertEquals(listOf(HapticWaveforms.forCue(HapticCue.L1_EXECUTED)), dispatched)

        sink.enabled = false
        assertFalse(persistedEnabled)
        assertFalse(sink.enabled)

        HapticCue.entries.forEach(sink::emit)
        assertEquals(1, dispatched.size)

        sink.enabled = true
        assertTrue(persistedEnabled)
        sink.emit(HapticCue.TASK_COMPLETED)
        assertEquals(
            listOf(
                HapticWaveforms.forCue(HapticCue.L1_EXECUTED),
                HapticWaveforms.forCue(HapticCue.TASK_COMPLETED),
            ),
            dispatched,
        )
    }

    @Test
    fun androidSinkSilentlyDegradesWhenVibratorThrows() {
        val sink = AndroidHapticFeedbackSink(
            readEnabled = { true },
            writeEnabled = {},
            dispatch = { throw SecurityException("VIBRATE permission denied by OEM policy") },
        )

        HapticCue.entries.forEach { cue ->
            assertDoesNotThrow { sink.emit(cue) }
        }
        HapticCue.entries.forEach { cue ->
            assertDoesNotThrow { HapticFeedbackSink.NO_OP.emit(cue) }
        }
    }
}
