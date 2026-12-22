package org.mobileagent.v2.spi.feedback

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** Pure-JVM contract invariant tests for `:core-spi` feedback models. */
class FeedbackSpiTest {

    @Test
    fun hapticPatternSpecValidatesLengthsNonNegativeTimingsAndAmplitudeRange() {
        val a = HapticPatternSpec(longArrayOf(0L, 20L, 40L), intArrayOf(0, 128, 255))
        val b = HapticPatternSpec(longArrayOf(0L, 20L, 40L), intArrayOf(0, 128, 255))
        val c = HapticPatternSpec(longArrayOf(0L, 20L, 45L), intArrayOf(0, 128, 255))

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
        assertEquals(60L, a.totalDurationMs)
        assertEquals(255, a.maxAmplitude)

        assertThrows(IllegalArgumentException::class.java) {
            HapticPatternSpec(longArrayOf(), intArrayOf())
        }
        assertThrows(IllegalArgumentException::class.java) {
            HapticPatternSpec(longArrayOf(0L, 20L), intArrayOf(0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HapticPatternSpec(longArrayOf(-1L, 20L), intArrayOf(0, 100))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HapticPatternSpec(longArrayOf(0L, 20L), intArrayOf(0, -1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HapticPatternSpec(longArrayOf(0L, 20L), intArrayOf(0, 256))
        }
        val timings = longArrayOf(0L, 20L)
        val amplitudes = intArrayOf(0, 128)
        val immutable = HapticPatternSpec(timings, amplitudes)
        timings[1] = -1L
        amplitudes[1] = 256
        immutable.amplitudes[1] = 256
        assertEquals(20L, immutable.timingsMs[1])
        assertEquals(128, immutable.amplitudes[1])
    }

    @Test
    fun earconToneSpecEnforcesSegmentBoundsAnd350msDurationCap() {
        val valid = EarconToneSpec(
            segments = listOf(
                ToneSegment(659, 120, 0.4f),
                ToneSegment(0, 30, 0f),
                ToneSegment(988, 200, 0.5f),
            ),
        )
        assertEquals(350, valid.totalDurationMs)
        assertEquals(EarconToneSpec.DEFAULT_SAMPLE_RATE_HZ, valid.sampleRateHz)

        assertThrows(IllegalArgumentException::class.java) {
            EarconToneSpec(emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            EarconToneSpec(
                segments = listOf(
                    ToneSegment(440, 200, 0.5f),
                    ToneSegment(880, 151, 0.5f),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToneSegment(-10, 50, 0.5f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToneSegment(440, 0, 0.5f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToneSegment(440, 50, 1.05f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToneSegment(440, 50, Float.NaN)
        }
        assertThrows(IllegalArgumentException::class.java) {
            EarconToneSpec(listOf(ToneSegment(440, Int.MAX_VALUE, 0.5f), ToneSegment(440, Int.MAX_VALUE, 0.5f),
                ToneSegment(440, 10, 0.5f)))
        }
    }
}
