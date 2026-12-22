package org.mobileagent.v2.app.tool.approval.voice

import kotlin.math.abs
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.tool.approval.voice.AndroidApprovalAudioCapture.Companion.FRAME_SAMPLES
import org.mobileagent.v2.app.tool.approval.voice.AndroidApprovalAudioCapture.Companion.SAMPLE_RATE_HZ
import org.mobileagent.v2.app.tool.approval.voice.EnrollmentCaptureResult.Failed

class AndroidApprovalAudioCaptureTest {
    @Test
    fun `opening silence and a short pause preserve both sides of the utterance with partial reads`() {
        val source = SyntheticRecorder { frame ->
            when (frame) {
                in 140..159 -> 300     // 2.8 seconds of opening silence, then 400 ms of soft speech
                in 210..244 -> 1_000   // resume after 1 second, for another 700 ms
                else -> 0
            }
        }
        val result = source.capture() as EnrollmentCaptureResult.Captured
        assertEquals((12 + 20 + 50 + 35 + 12) * FRAME_SAMPLES, result.pcm.size)
        assertEquals(20 * FRAME_SAMPLES, result.pcm.count { abs(it.toInt()) == 300 })
        assertEquals(35 * FRAME_SAMPLES, result.pcm.count { abs(it.toInt()) == 1_000 })
        assertEquals(6_300L, source.elapsedMs)
        assertEquals(1, source.closed)
        assertTrue(source.workingBuffer!!.all { it == 0.toShort() })
    }

    @Test
    fun `silence and zero reads time out without keeping the microphone`() {
        val silence = SyntheticRecorder { 0 }
        val emptyReads = SyntheticRecorder { 0 }.apply { hasData = false }
        for (source in listOf(silence, emptyReads)) {
            assertEquals(EnrollmentCaptureResult.Rejected(Failed.NO_SPEECH), source.capture())
            assertEquals(6_500L, source.elapsedMs)
            assertEquals(1, source.closed)
        }
    }

    @Test
    fun `speech starting around five seconds is captured under the relaxed opening timeout`() {
        val lateStart = SyntheticRecorder { frame -> if (frame in 250..310) 900 else 0 }
        val result = lateStart.capture() as EnrollmentCaptureResult.Captured
        assertTrue(result.pcm.count { abs(it.toInt()) == 900 } > 0)
        assertTrue(lateStart.elapsedMs < 10_000L)
        assertEquals(1, lateStart.closed)
    }

    @Test
    fun `minimum voiced duration clipping and maximum buffer remain enforced`() {
        val tooShort = SyntheticRecorder { if (it < 29) 800 else 0 }
        val clipped = SyntheticRecorder { Short.MAX_VALUE.toInt() }
        val continuous = SyntheticRecorder { 900 }
        assertEquals(EnrollmentCaptureResult.Rejected(Failed.AUDIO_REJECTED), tooShort.capture())
        assertEquals(EnrollmentCaptureResult.Rejected(Failed.AUDIO_REJECTED), clipped.capture())
        assertEquals(SAMPLE_RATE_HZ * 10, (continuous.capture() as EnrollmentCaptureResult.Captured).pcm.size)
        assertEquals(10_000L, continuous.elapsedMs)
        assertEquals(listOf(1, 1, 1), listOf(tooShort.closed, clipped.closed, continuous.closed))
    }

    @Test
    fun `emergency stop followed by reset still cancels the recording and closes the source`() {
        val bus = EmergencyStopBus()
        val generation = bus.dispatchGeneration()
        val source = SyntheticRecorder { 900 }.apply {
            onRead = {
                if (elapsedMs >= 800L) {
                    bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
                    bus.reset()
                }
            }
        }
        assertEquals(EnrollmentCaptureResult.Rejected(Failed.CANCELLED), source.capture {
            bus.dispatchGeneration() !== generation
        })
        assertEquals(1, source.closed)
        assertTrue(source.workingBuffer!!.all { it == 0.toShort() })
    }

    @Test
    fun `start or read failure closes the source and an interrupted wait preserves interrupt status`() {
        val badStart = SyntheticRecorder { 0 }.apply { canStart = false }
        val badRead = SyntheticRecorder { 0 }.apply { onRead = { error("read failed") } }
        assertEquals(EnrollmentCaptureResult.Rejected(Failed.DEVICE_ERROR), badStart.capture())
        assertEquals(EnrollmentCaptureResult.Rejected(Failed.DEVICE_ERROR), badRead.capture())
        val interrupted = SyntheticRecorder { 0 }.apply { hasData = false }
        try {
            assertEquals(EnrollmentCaptureResult.Rejected(Failed.CANCELLED), recordApprovalPcm(
                interrupted, { 0L }, { throw InterruptedException() }, { false }, { false }, 250.0,
            ))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals(listOf(1, 1, 1), listOf(badStart.closed, badRead.closed, interrupted.closed))
    }

    private class SyntheticRecorder(private val levelAtFrame: (Int) -> Int) : ApprovalPcmSource {
        var elapsedMs = 0L
        var canStart = true
        var hasData = true
        var onRead: () -> Unit = {}
        var closed = 0
        var workingBuffer: ShortArray? = null
        private var samplesRead = 0

        override fun start() = canStart

        override fun read(samples: ShortArray, offset: Int, size: Int): Int {
            onRead()
            workingBuffer = samples
            if (!hasData) return 0
            assertEquals(samplesRead, offset)
            assertTrue(size > 0 && offset + size <= samples.size)
            val read = minOf(size, FRAME_SAMPLES / 2)
            for (index in offset until offset + read) {
                val level = levelAtFrame(index / FRAME_SAMPLES)
                samples[index] = (if (index % 2 == 0) level else -level).toShort()
            }
            samplesRead += read
            elapsedMs += 10L
            return read
        }

        override fun close() { closed++ }

        fun capture(cancelled: () -> Boolean = { false }): EnrollmentCaptureResult = recordApprovalPcm(
            this, { elapsedMs }, { elapsedMs += 5L }, cancelled, { false }, 250.0,
        )
    }
}
