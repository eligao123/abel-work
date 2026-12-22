package org.mobileagent.v2.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import androidx.core.content.ContextCompat
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.spi.voice.AudioFormatSpec
import org.mobileagent.v2.spi.voice.VoicePcmFrame
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/** Result of evaluating a single PCM-16 frame with [LocalEnergyVad]. */
data class VadEvaluation(
    val rmsEnergy: Double,
    val isSpeechFrame: Boolean,
    val speechBurstTriggered: Boolean,
    val consecutiveSpeechFrames: Int,
)

/**
 * Lightweight pure-Kotlin energy VAD (RMS energy + consecutive frame threshold) used for
 * Barge-in speech detection and silence-timeout activity tracking with zero native dependencies.
 */
class LocalEnergyVad(
    private val rmsThreshold: Double = DEFAULT_RMS_THRESHOLD,
    private val minConsecutiveFrames: Int = DEFAULT_MIN_CONSECUTIVE_FRAMES,
) {
    private var consecutiveSpeech: Int = 0

    init {
        require(rmsThreshold > 0.0) { "rmsThreshold must be positive" }
        require(minConsecutiveFrames >= 1) { "minConsecutiveFrames must be >= 1" }
    }

    fun reset() {
        consecutiveSpeech = 0
    }

    fun evaluate(pcm16LittleEndian: ByteArray): VadEvaluation {
        val rms = computeRmsPcm16(pcm16LittleEndian)
        val isSpeech = rms >= rmsThreshold
        if (isSpeech) {
            consecutiveSpeech += 1
        } else {
            consecutiveSpeech = 0
        }
        return VadEvaluation(
            rmsEnergy = rms,
            isSpeechFrame = isSpeech,
            speechBurstTriggered = consecutiveSpeech >= minConsecutiveFrames,
            consecutiveSpeechFrames = consecutiveSpeech,
        )
    }

    companion object {
        const val DEFAULT_RMS_THRESHOLD: Double = 650.0
        const val DEFAULT_MIN_CONSECUTIVE_FRAMES: Int = 3

        fun computeRmsPcm16(pcm16LittleEndian: ByteArray): Double {
            val sampleCount = pcm16LittleEndian.size / 2
            if (sampleCount <= 0) return 0.0
            var sumSq = 0.0
            var i = 0
            while (i + 1 < pcm16LittleEndian.size) {
                val lo = pcm16LittleEndian[i].toInt() and 0xFF
                val hi = pcm16LittleEndian[i + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort().toDouble()
                sumSq += sample * sample
                i += 2
            }
            return sqrt(sumSq / sampleCount)
        }
    }
}

/** Pure-JVM testable abstraction for full-duplex microphone capture & low-latency speech playback. */
interface FullDuplexAudioIO {
    fun isCapturing(): Boolean
    fun isMuted(): Boolean
    fun setMuted(muted: Boolean)

    fun startCapture(
        format: AudioFormatSpec = AudioFormatSpec.DEFAULT_UPLINK_PCM_16K,
        onFrame: (VoicePcmFrame) -> Unit,
        onAudioFocusLost: () -> Unit = {},
    ): Boolean

    /** Synchronously releases capture, audio focus and PCM playback. */
    fun stopCaptureAndRelease()

    fun playPcmFrame(frame: VoicePcmFrame)

    /** Millisecond-grade playback mute & buffer flush used for Barge-in interruptions. */
    fun flushPlaybackImmediately()

    /** Highest-priority emergency kill hook: synchronously stops and releases mic & speaker hardware. */
    fun emergencyStopAndRelease()
}

/**
 * Production Android full-duplex audio engine (`minSdk = 28` compatible):
 * - Captures 16kHz / 16-bit / Mono PCM via `MediaRecorder.AudioSource.VOICE_COMMUNICATION`
 * - Binds hardware [AcousticEchoCanceler] and [NoiseSuppressor] to the active `audioSessionId`
 *   when supported (gracefully degrading on devices that lack hardware effects)
 * - Streams 24kHz / 16kHz adaptive downlink PCM through low-latency [AudioTrack]
 *   (`USAGE_VOICE_COMMUNICATION` + `CONTENT_TYPE_SPEECH`) with millisecond `flushPlaybackImmediately()`
 * - Registers on [EmergencyStopBus] so emergency kill synchronously stops and releases hardware
 */
class AndroidFullDuplexAudioEngine(
    context: Context,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) : FullDuplexAudioIO {
    private val appContext = context.applicationContext
    private val audioManager: AudioManager? = appContext.getSystemService(AudioManager::class.java)
    private val captureLock = Any()
    private val playbackLock = Any()

    private val capturing = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)

    @Volatile
    private var captureThread: Thread? = null
    @Volatile private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var focusRequest: AudioFocusRequest? = null

    private var audioTrack: AudioTrack? = null
    private var activePlaybackSampleRateHz: Int = 0

    private val emergencyListener: () -> Unit = {
        if (emergencyStopBus.isKilled()) {
            emergencyStopAndRelease()
        }
    }

    init {
        emergencyStopBus.addListener(emergencyListener)
    }

    override fun isCapturing(): Boolean = capturing.get()

    override fun isMuted(): Boolean = muted.get()

    override fun setMuted(muted: Boolean) {
        this.muted.set(muted)
    }

    override fun startCapture(
        format: AudioFormatSpec,
        onFrame: (VoicePcmFrame) -> Unit,
        onAudioFocusLost: () -> Unit,
    ): Boolean {
        if (emergencyStopBus.isKilled()) return false
        val permission = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
        if (permission != PackageManager.PERMISSION_GRANTED) return false

        synchronized(captureLock) {
            if (capturing.get()) return true
            if (emergencyStopBus.isKilled()) return false

            val minBuf = AudioRecord.getMinBufferSize(
                format.sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) return false
            val frameBytes = format.bytesPerFrame.coerceAtLeast(320)
            val recordBufferBytes = maxOf(minBuf * 2, frameBytes * 4)

            val record = try {
                @Suppress("MissingPermission")
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    format.sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    recordBufferBytes,
                )
            } catch (_: SecurityException) {
                return false
            } catch (_: IllegalArgumentException) {
                return false
            }

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record.release() }
                return false
            }

            audioRecord = record
            attachAudioEffectsSafely(record.audioSessionId)
            requestAudioFocusSafely(onAudioFocusLost)

            try {
                record.startRecording()
            } catch (_: IllegalStateException) {
                releaseCaptureLocked()
                return false
            }

            capturing.set(true)
            val worker = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val readBuffer = ByteArray(frameBytes)
                while (capturing.get() && !emergencyStopBus.isKilled() && !Thread.currentThread().isInterrupted) {
                    val read = try {
                        record.read(readBuffer, 0, readBuffer.size)
                    } catch (_: Exception) {
                        break
                    }
                    if (read <= 0) {
                        if (read < 0) break
                        continue
                    }
                    if (audioRecord !== record || Thread.currentThread().isInterrupted) break
                    if (muted.get() || emergencyStopBus.isKilled()) continue
                    val slice = readBuffer.copyOf(read)
                    runCatching {
                        onFrame(
                            VoicePcmFrame(
                                pcm16Bytes = slice,
                                sampleRateHz = format.sampleRateHz,
                                channels = format.channels,
                                timestampMs = nowEpochMs(),
                            ),
                        )
                    }
                }
            }, "v2-voice-capture").apply {
                isDaemon = true
                start()
            }
            captureThread = worker
            return true
        }
    }

    override fun stopCaptureAndRelease() {
        capturing.set(false)
        captureThread?.interrupt()
        captureThread = null
        synchronized(captureLock) {
            releaseCaptureLocked()
        }
        synchronized(playbackLock) {
            releasePlaybackLocked()
        }
    }

    override fun playPcmFrame(frame: VoicePcmFrame) {
        if (emergencyStopBus.isKilled() || frame.pcm16Bytes.isEmpty()) return
        var output: AudioTrack? = null
        try {
            synchronized(playbackLock) {
                if (!capturing.get() || emergencyStopBus.isKilled()) return
                output = ensureAudioTrackLocked(frame.sampleRateHz) ?: return
                output?.let { if (it.playState != AudioTrack.PLAYSTATE_PLAYING) it.play() }
            }
            // stop/pause can unblock a write. Only hold playbackLock while acquiring the track.
            output?.write(frame.pcm16Bytes, 0, frame.pcm16Bytes.size, AudioTrack.WRITE_BLOCKING)
        } catch (_: Exception) {
            synchronized(playbackLock) {
                if (audioTrack === output) releasePlaybackLocked()
            }
        }
    }

    override fun flushPlaybackImmediately() {
        synchronized(playbackLock) {
            val track = audioTrack ?: return
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
            }
        }
    }

    override fun emergencyStopAndRelease() = stopCaptureAndRelease()

    fun destroy() {
        emergencyStopBus.removeListener(emergencyListener)
        emergencyStopAndRelease()
    }

    private fun attachAudioEffectsSafely(audioSessionId: Int) {
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(audioSessionId)?.apply {
                    enabled = true
                }
            }
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(audioSessionId)?.apply {
                    enabled = true
                }
            }
        }
    }

    private fun requestAudioFocusSafely(onAudioFocusLost: () -> Unit) {
        val am = audioManager ?: return
        val record = audioRecord ?: return
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { change ->
                    if (audioRecord === record &&
                        (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                    ) {
                        flushPlaybackImmediately()
                        onAudioFocusLost()
                    }
                }
                .build()
            focusRequest = req
            am.requestAudioFocus(req)
        }
    }

    private fun ensureAudioTrackLocked(sampleRateHz: Int): AudioTrack? {
        val current = audioTrack
        if (current != null &&
            current.state == AudioTrack.STATE_INITIALIZED &&
            activePlaybackSampleRateHz == sampleRateHz
        ) {
            return current
        }
        releasePlaybackLocked()
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRateHz)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        }.getOrNull() ?: return null
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            return null
        }
        audioTrack = track
        activePlaybackSampleRateHz = sampleRateHz
        return track
    }

    private fun releaseCaptureLocked() {
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
            runCatching { rec.release() }
        }
        val req = focusRequest
        focusRequest = null
        if (req != null) {
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
    }

    private fun releasePlaybackLocked() {
        val track = audioTrack
        audioTrack = null
        activePlaybackSampleRateHz = 0
        if (track != null) {
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
                track.stop()
            }
            runCatching { track.release() }
        }
    }
}
