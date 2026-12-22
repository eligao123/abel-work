package org.mobileagent.v2.app.tool.approval.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.tool.approval.voice.AndroidApprovalAudioCapture.Companion.FRAME_SAMPLES
import org.mobileagent.v2.app.tool.approval.voice.AndroidApprovalAudioCapture.Companion.MAX_CAPTURE_MS
import org.mobileagent.v2.app.tool.approval.voice.AndroidApprovalAudioCapture.Companion.MIN_VOICED_DURATION_MS
import org.mobileagent.v2.app.tool.approval.voice.AndroidApprovalAudioCapture.Companion.SAMPLE_RATE_HZ
import org.mobileagent.v2.app.tool.approval.voice.EnrollmentCaptureResult.Failed

/** Short, local-only capture path shared by enrollment and approval verification. */
class AndroidApprovalAudioCapture(
    private val context: Context,
    private val leases: ApprovalAudioCaptureLeaseCoordinator = ApprovalAudioCaptureLeaseCoordinator.PROCESS,
    private val recorderFactory: (bufferBytes: Int) -> AudioRecord = { bufferBytes ->
        AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes,
        )
    },
) : VoiceEnrollmentCapturePort {
    fun tryAcquireApprovalLease(): ApprovalAudioCaptureLease? = leases.tryAcquire()

    override fun capture(prompt: CharArray, cancellation: ApprovalVoiceCancellation): EnrollmentCaptureResult =
        captureInternal(leaseAlreadyHeld = false, cancellation::isCancelled)

    /** Captures while an ApprovalVoiceSession owns the process-wide lease. */
    fun captureApproval(@Suppress("UNUSED_PARAMETER") prompt: CharArray, isCancelled: () -> Boolean): EnrollmentCaptureResult =
        captureInternal(leaseAlreadyHeld = true, isCancelled)

    private fun captureInternal(
        leaseAlreadyHeld: Boolean,
        isCancelled: () -> Boolean,
    ): EnrollmentCaptureResult {
        val stopBus = EmergencyStopBus.GLOBAL
        val generation = stopBus.dispatchGeneration() ?: return rejected(Failed.CANCELLED)
        fun cancelled() = Thread.currentThread().isInterrupted ||
            stopBus.dispatchGeneration() !== generation || isCancelled()
        if (cancelled()) return rejected(Failed.CANCELLED)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return rejected(Failed.PERMISSION_DENIED)
        }
        val lease = if (leaseAlreadyHeld) {
            if (!leases.isHeld()) return rejected(Failed.MICROPHONE_BUSY)
            null
        } else {
            leases.tryAcquire() ?: return rejected(Failed.MICROPHONE_BUSY)
        }
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return rejected(Failed.DEVICE_ERROR)
            if (audioManager.isMicrophoneMute) return rejected(Failed.SYSTEM_MUTED)
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuffer <= 0) return rejected(Failed.DEVICE_ERROR)
            if (cancelled()) return rejected(Failed.CANCELLED)
            val record = try {
                recorderFactory(maxOf(minBuffer, FRAME_SAMPLES * Short.SIZE_BYTES * 2))
            } catch (_: SecurityException) {
                return rejected(Failed.PERMISSION_DENIED)
            } catch (_: Exception) {
                return rejected(Failed.MICROPHONE_BUSY)
            }
            return recordApprovalPcm(
                source = object : ApprovalPcmSource {
                    override fun start(): Boolean {
                        if (record.state != AudioRecord.STATE_INITIALIZED) return false
                        record.startRecording()
                        return record.recordingState == AudioRecord.RECORDSTATE_RECORDING
                    }

                    override fun read(samples: ShortArray, offset: Int, size: Int): Int =
                        record.read(samples, offset, size, AudioRecord.READ_NON_BLOCKING)

                    override fun close() {
                        try {
                            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
                        } finally {
                            record.release()
                        }
                    }
                },
                nowMs = SystemClock::elapsedRealtime,
                waitForData = { Thread.sleep(5L) },
                isCancelled = ::cancelled,
                isMuted = { audioManager.isMicrophoneMute },
                minFrameRms = if (leaseAlreadyHeld) 420.0 else 250.0,
            )
        } finally {
            lease?.close()
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ: Int = 16_000
        const val FRAME_SAMPLES: Int = 320
        const val MAX_CAPTURE_MS: Int = 10_000
        const val MIN_VOICED_DURATION_MS: Int = 600
    }
}

/** Single-owner recorder. The loop closes it on every exit, including a failed start. */
internal interface ApprovalPcmSource : AutoCloseable {
    fun start(): Boolean
    fun read(samples: ShortArray, offset: Int, size: Int): Int
}

internal fun recordApprovalPcm(
    source: ApprovalPcmSource,
    nowMs: () -> Long,
    waitForData: () -> Unit,
    isCancelled: () -> Boolean,
    isMuted: () -> Boolean,
    minFrameRms: Double,
): EnrollmentCaptureResult {
    val samples = ShortArray(MAX_CAPTURE_MS * SAMPLES_PER_MS)
    try {
        if (isCancelled()) return rejected(Failed.CANCELLED)
        if (!source.start()) return rejected(Failed.DEVICE_ERROR)
        val start = nowMs()
        var lastDataAt = start
        var count = 0
        var frameStart = 0
        var voicedSamples = 0
        var consecutiveVoicedFrames = 0
        var speechStart = -1
        var lastVoiceEnd = 0
        var clippedSamples = 0
        while (count < samples.size) {
            if (isCancelled()) return rejected(Failed.CANCELLED)
            if (isMuted()) return rejected(Failed.SYSTEM_MUTED)
            val now = nowMs()
            if (speechStart < 0 && now - start >= SPEECH_START_MS) return rejected(Failed.NO_SPEECH)
            if (now - start >= MAX_CAPTURE_MS) break
            if (count > 0 && now - lastDataAt >= DATA_STALL_MS) return rejected(Failed.DEVICE_ERROR)

            // A non-blocking read may only fill part of a 20 ms frame. Classify each full frame once.
            val requested = minOf(frameStart + FRAME_SAMPLES, samples.size) - count
            val read = source.read(samples, count, requested)
            if (read !in 0..requested) return rejected(Failed.DEVICE_ERROR)
            if (read == 0) {
                waitForData()
                continue
            }
            lastDataAt = nowMs()
            for (index in count until count + read) {
                val value = samples[index].toInt()
                if (value <= Short.MIN_VALUE + 1 || value >= Short.MAX_VALUE - 1) clippedSamples++
            }
            count += read
            if (count - frameStart < FRAME_SAMPLES) continue
            var energy = 0.0
            for (index in frameStart until count) {
                val value = samples[index].toDouble()
                energy += value * value
            }
            if (energy >= FRAME_SAMPLES * minFrameRms * minFrameRms) {
                consecutiveVoicedFrames++
                if (speechStart < 0 && consecutiveVoicedFrames == ONSET_FRAMES) {
                    speechStart = count - ONSET_FRAMES * FRAME_SAMPLES
                    voicedSamples = ONSET_FRAMES * FRAME_SAMPLES
                } else if (speechStart >= 0) {
                    voicedSamples += FRAME_SAMPLES
                }
                if (speechStart >= 0) lastVoiceEnd = count
            } else {
                consecutiveVoicedFrames = 0
                if (voicedSamples >= MIN_VOICED_SAMPLES && count - lastVoiceEnd >= TAIL_SILENCE_SAMPLES) break
            }
            frameStart = count
        }
        if (isCancelled()) return rejected(Failed.CANCELLED)
        if (speechStart < 0) return rejected(Failed.NO_SPEECH)
        if (voicedSamples < MIN_VOICED_SAMPLES || clippedSamples.toDouble() / count > MAX_CLIPPED_RATIO) {
            return rejected(Failed.AUDIO_REJECTED)
        }
        // Keep context for ASR without passing seconds of opening/endpoint silence into inference.
        val from = (speechStart - EDGE_PADDING_SAMPLES).coerceAtLeast(0)
        val to = (lastVoiceEnd + EDGE_PADDING_SAMPLES).coerceAtMost(count)
        return EnrollmentCaptureResult.Captured(samples.copyOfRange(from, to))
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        return rejected(Failed.CANCELLED)
    } catch (_: SecurityException) {
        return rejected(Failed.PERMISSION_DENIED)
    } catch (_: Exception) {
        return rejected(Failed.DEVICE_ERROR)
    } finally {
        runCatching { source.close() }
        samples.fill(0)
    }
}

private fun rejected(reason: Failed) = EnrollmentCaptureResult.Rejected(reason)

private const val SAMPLES_PER_MS = SAMPLE_RATE_HZ / 1_000
private const val SPEECH_START_MS = 6_500L
private const val DATA_STALL_MS = 1_000L
private const val ONSET_FRAMES = 3
private const val MIN_VOICED_SAMPLES = MIN_VOICED_DURATION_MS * SAMPLES_PER_MS
private const val TAIL_SILENCE_SAMPLES = 1_400 * SAMPLES_PER_MS
private const val EDGE_PADDING_SAMPLES = 240 * SAMPLES_PER_MS
private const val MAX_CLIPPED_RATIO = 0.01
