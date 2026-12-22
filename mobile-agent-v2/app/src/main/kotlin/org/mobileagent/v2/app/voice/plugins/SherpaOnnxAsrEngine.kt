package org.mobileagent.v2.app.voice.plugins

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuation
import com.k2fsa.sherpa.onnx.OfflinePunctuationConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuationModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.ui.composer.VoiceAudioRmsMath
import org.mobileagent.v2.app.ui.composer.VoiceLevelThrottler
import org.mobileagent.v2.app.ui.input.OfflineAsrRoutingMode
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import org.mobileagent.v2.app.voice.VoiceEstopAudioHealthMonitor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Records an in-flight native model load so an abrupt native exit prevents startup warmup loops. */
internal class NativeLoadCrashSentinel(private val sentinelFile: File) {
    fun shouldSkipWarmup(packId: String): Boolean {
        if (!sentinelFile.isFile) return false
        val recorded = runCatching { sentinelFile.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return false
        return recorded.substringBefore('|') == packId
    }

    fun markInFlight(packId: String, digest: String) {
        runCatching {
            sentinelFile.parentFile?.mkdirs()
            sentinelFile.writeText("$packId|$digest", Charsets.UTF_8)
        }
    }

    fun clear() {
        runCatching {
            if (sentinelFile.exists()) sentinelFile.delete()
        }
    }

    fun clearIfMatching(packId: String) {
        if (shouldSkipWarmup(packId)) clear()
    }

    inline fun <T> guard(packId: String, digest: String, block: () -> T): T {
        markInFlight(packId, digest)
        return try {
            block()
        } finally {
            clear()
        }
    }
}

/** Bounded FIFO pre-roll PCM buffer capturing opening speech while offline ASR models load. */
internal class ColdStartAudioBuffer(
    private val maxSamples: Int = SherpaOnnxAsrEngine.MAX_COLD_START_BUFFER_SAMPLES,
) {
    private val chunks = ArrayDeque<FloatArray>()
    private var sampleCount = 0

    fun append(chunk: FloatArray) {
        if (chunk.isEmpty()) return
        val copy = chunk.copyOf()
        chunks.addLast(copy)
        sampleCount += copy.size
        while (sampleCount > maxSamples && chunks.isNotEmpty()) {
            sampleCount -= chunks.removeFirst().size
        }
    }

    fun drainTo(consumer: (FloatArray) -> Unit) {
        while (chunks.isNotEmpty()) {
            val next = chunks.removeFirst()
            sampleCount -= next.size
            consumer(next)
        }
    }

    fun totalSamples(): Int = sampleCount
}

/** Pure-JVM testable abstraction for an on-device offline ASR engine (e.g. sherpa-onnx). */
interface LocalOfflineAsrEngine {
    fun isReady(): Boolean
    fun activePackId(): String?
    fun startListening(
        canListen: () -> Boolean,
        elderCare: Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
    ): Boolean

    fun startListening(
        canListen: () -> Boolean,
        elderCare: Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        onStatusHint: (String) -> Unit,
    ): Boolean = startListening(canListen, elderCare, onPartial, onFinal, onError, onSpeechStarted)

    fun startListening(
        canListen: () -> Boolean,
        elderCare: Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        onStatusHint: (String) -> Unit,
        onAudioLevel: (Float) -> Unit = {},
    ): Boolean = startListening(canListen, elderCare, onPartial, onFinal, onError, onSpeechStarted, onStatusHint)

    fun stopListening()
    fun startContinuousEstopGuard(
        onPartialImmediate: (String, Long) -> Unit,
        onDegraded: (String) -> Unit,
    ): Boolean = false
    fun stopContinuousEstopGuard() = stopListening()
    fun releaseModel()
}

/** Deterministic, pure-JVM testable routing policy between system SpeechRecognizer and local sherpa-onnx. */
internal object AsrEngineRoutingPolicy {
    enum class InitialChoice {
        LOCAL_SHERPA,
        SYSTEM_RECOGNIZER,
    }

    private val FALLBACK_ERROR_CODES = setOf(
        1,  // ERROR_NETWORK_TIMEOUT
        2,  // ERROR_NETWORK
        12, // ERROR_LANGUAGE_NOT_SUPPORTED (missing SODA pack)
        13, // ERROR_LANGUAGE_UNAVAILABLE
    )

    fun chooseInitialEngine(
        routingMode: OfflineAsrRoutingMode,
        localReady: Boolean,
        networkAvailable: Boolean?,
        systemRecognitionAvailable: Boolean,
    ): InitialChoice {
        if (!localReady) return InitialChoice.SYSTEM_RECOGNIZER
        if (routingMode == OfflineAsrRoutingMode.LOCAL_FIRST) return InitialChoice.LOCAL_SHERPA
        if (networkAvailable == false || !systemRecognitionAvailable) return InitialChoice.LOCAL_SHERPA
        return InitialChoice.SYSTEM_RECOGNIZER
    }

    fun shouldFallbackToLocalOnSystemError(
        errorCode: Int,
        localReady: Boolean,
        alreadyUsingLocal: Boolean,
    ): Boolean = !alreadyUsingLocal && localReady && errorCode in FALLBACK_ERROR_CODES
}

/**
 * Production on-device sherpa-onnx ASR engine supporting both:
 * - [OfflineAsrModelType.STREAMING_PARAFORMER] via [OnlineRecognizer] (true streaming partial results)
 * - [OfflineAsrModelType.OFFLINE_SENSE_VOICE] via [OfflineRecognizer] + Silero [Vad] (chunked high-accuracy)
 *
 * Strictly bound to [EmergencyStopBus] for synchronous microphone hardware teardown and automatic
 * idle memory release after [IDLE_UNLOAD_MS].
 */
class SherpaOnnxAsrEngine(
    context: Context,
    private val packManager: OfflineVoicePackManager,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val hotwordTermsProvider: () -> List<String> = { emptyList() },
) : LocalOfflineAsrEngine {

    private sealed class LoadedRuntime(val packId: String, val elderCare: Boolean) {
        open val hotwordsDigest: String = ""

        class StreamingParaformer(
            packId: String,
            elderCare: Boolean,
            val recognizer: OnlineRecognizer,
        ) : LoadedRuntime(packId, elderCare) {
            override fun close() {
                runCatching { recognizer.release() }
            }
        }

        class StreamingZipformerPunct(
            packId: String,
            elderCare: Boolean,
            override val hotwordsDigest: String,
            val recognizer: OnlineRecognizer,
            val punctuation: OfflinePunctuation?,
        ) : LoadedRuntime(packId, elderCare) {
            override fun close() {
                runCatching { punctuation?.release() }
                runCatching { recognizer.release() }
            }
        }

        class OfflineSenseVoice(
            packId: String,
            elderCare: Boolean,
            val recognizer: OfflineRecognizer,
            val vad: Vad,
        ) : LoadedRuntime(packId, elderCare) {
            override fun close() {
                runCatching { vad.release() }
                runCatching { recognizer.release() }
            }
        }

        class TwoPassHybrid(
            packId: String,
            elderCare: Boolean,
            val onlineRecognizer: OnlineRecognizer,
            val offlineRecognizer: OfflineRecognizer,
            val vad: Vad,
        ) : LoadedRuntime(packId, elderCare) {
            override fun close() {
                runCatching { vad.release() }
                runCatching { offlineRecognizer.release() }
                runCatching { onlineRecognizer.release() }
            }
        }

        abstract fun close()
    }

    private class CaptureSession(
        val stopRequested: AtomicBoolean = AtomicBoolean(false),
        val continuousEstop: Boolean = false,
        val onPartialImmediate: ((String, Long) -> Unit)? = null,
        onDegraded: ((String) -> Unit)? = null,
    ) {
        @Volatile var audioRecord: AudioRecord? = null
        @Volatile var aec: AcousticEchoCanceler? = null
        @Volatile var ns: NoiseSuppressor? = null
        @Volatile var worker: Thread? = null
        @Volatile var audioManager: AudioManager? = null
        @Volatile var focusListener: AudioManager.OnAudioFocusChangeListener? = null
        @Volatile var focusRequest: AudioFocusRequest? = null
        @Volatile var recordingCallback: AudioManager.AudioRecordingCallback? = null
        @Volatile var onDegraded: ((String) -> Unit)? = onDegraded
        val healthMonitor = VoiceEstopAudioHealthMonitor()
        val degraded = AtomicBoolean(false)

        fun degrade(reason: String) {
            if (degraded.compareAndSet(false, true)) onDegraded?.invoke(reason)
        }

        fun stopCaptureOnly() {
            val manager = audioManager
            val listener = focusListener
            val request = focusRequest
            if (manager != null && listener != null) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && request != null) {
                        manager.abandonAudioFocusRequest(request)
                    } else {
                        @Suppress("DEPRECATION")
                        manager.abandonAudioFocus(listener)
                    }
                }
            }
            focusListener = null
            focusRequest = null
            val callback = recordingCallback
            recordingCallback = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && manager != null && callback != null) {
                runCatching { manager.unregisterAudioRecordingCallback(callback) }
            }
            val rec = audioRecord
            audioRecord = null
            runCatching {
                if (rec != null && rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
            runCatching { aec?.release() }
            aec = null
            runCatching { ns?.release() }
            ns = null
            runCatching { rec?.release() }
            audioManager = null
        }

        fun stopHardware() {
            stopRequested.set(true)
            stopCaptureOnly()
            worker?.takeUnless { it === Thread.currentThread() }?.interrupt()
        }
    }

    private val appContext = context.applicationContext
    private val runtimeLock = Any()
    private val sessionRef = AtomicReference<CaptureSession?>(null)
    private var loadedRuntime: LoadedRuntime? = null
    private val idleUnloadTask = Runnable { releaseModel() }
    private val crashSentinel = NativeLoadCrashSentinel(
        File(File(appContext.filesDir, OfflineVoicePackManager.ROOT_DIR_NAME), NATIVE_LOAD_SENTINEL_FILE),
    )

    init {
        emergencyStopBus.addKillHook {
            stopListening()
        }
    }

    override fun isReady(): Boolean = packManager.activeInstalledPack() != null || packManager.twoPassPacks() != null

    override fun activePackId(): String? = if (packManager.twoPassPacks() != null) {
        OfflineVoicePackManager.TWO_PASS_RUNTIME_ID
    } else packManager.activeInstalledPack()?.descriptor?.id

    override fun startListening(
        canListen: () -> Boolean,
        elderCare: Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
    ): Boolean = startListeningInternal(
        canListen = canListen,
        elderCare = elderCare,
        onPartial = onPartial,
        onFinal = onFinal,
        onError = onError,
        onSpeechStarted = onSpeechStarted,
    )

    override fun startListening(
        canListen: () -> Boolean,
        elderCare: Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        onStatusHint: (String) -> Unit,
    ): Boolean = startListeningInternal(
        canListen = canListen,
        elderCare = elderCare,
        onPartial = onPartial,
        onFinal = onFinal,
        onError = onError,
        onSpeechStarted = onSpeechStarted,
        onStatusHint = onStatusHint,
    )

    override fun startListening(
        canListen: () -> Boolean,
        elderCare: Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        onStatusHint: (String) -> Unit,
        onAudioLevel: (Float) -> Unit,
    ): Boolean = startListeningInternal(
        canListen = canListen,
        elderCare = elderCare,
        onPartial = onPartial,
        onFinal = onFinal,
        onError = onError,
        onSpeechStarted = onSpeechStarted,
        onStatusHint = onStatusHint,
        onAudioLevel = onAudioLevel,
    )

    private fun startListeningInternal(
        canListen: () -> Boolean,
        elderCare: Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        onStatusHint: (String) -> Unit = {},
        onAudioLevel: (Float) -> Unit = {},
        continuousEstop: Boolean = false,
        onPartialImmediate: ((String, Long) -> Unit)? = null,
        onDegraded: ((String) -> Unit)? = null,
    ): Boolean {
        if (emergencyStopBus.isKilled() || !canListen()) return false
        val granted = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            mainHandler.post { if (canListen()) onError("ASR_ERR_9") }
            return true
        }
        val pair = packManager.twoPassPacks()
        val pack = packManager.activeInstalledPack() ?: pair?.first ?: return false
        mainHandler.removeCallbacks(idleUnloadTask)
        stopListening()

        val session = CaptureSession(
            continuousEstop = continuousEstop,
            onPartialImmediate = onPartialImmediate,
            onDegraded = onDegraded,
        )
        if (!sessionRef.compareAndSet(null, session)) {
            stopListening()
            sessionRef.set(session)
        }
        val thread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            runCaptureLoop(
                session = session,
                pack = pack,
                elderCare = elderCare,
                canListen = canListen,
                onPartial = onPartial,
                onFinal = onFinal,
                onError = onError,
                onSpeechStarted = onSpeechStarted,
                onStatusHint = onStatusHint,
                onAudioLevel = onAudioLevel,
            )
        }, "mars-sherpa-asr").apply { isDaemon = true }
        session.worker = thread
        thread.start()
        return true
    }

    override fun stopListening() {
        val current = sessionRef.getAndSet(null)
        current?.stopHardware()
        scheduleIdleUnload()
    }

    override fun startContinuousEstopGuard(
        onPartialImmediate: (String, Long) -> Unit,
        onDegraded: (String) -> Unit,
    ): Boolean {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onDegraded("RECORD_AUDIO_PERMISSION")
            return false
        }
        return startListeningInternal(
            canListen = { !emergencyStopBus.isKilled() },
            elderCare = false,
            onPartial = {},
            onFinal = {},
            onError = onDegraded,
            onSpeechStarted = {},
            continuousEstop = true,
            onPartialImmediate = onPartialImmediate,
            onDegraded = onDegraded,
        )
    }

    override fun stopContinuousEstopGuard() {
        stopListening()
    }

    private fun emitPartial(session: CaptureSession, stillActive: () -> Boolean, onPartial: (String) -> Unit, text: String) {
        val guard = session.onPartialImmediate
        if (guard != null) {
            if (stillActive()) guard(text, System.nanoTime())
        } else {
            mainHandler.post { if (stillActive()) onPartial(text) }
        }
    }

    override fun releaseModel() {
        mainHandler.removeCallbacks(idleUnloadTask)
        val current = sessionRef.getAndSet(null)
        current?.stopHardware()
        synchronized(runtimeLock) {
            loadedRuntime?.close()
            loadedRuntime = null
        }
    }

    /** Preloads the active local Sherpa runtime in the background so cold-start latency is near zero. */
    fun warmUpAsync(elderCare: Boolean) {
        if (emergencyStopBus.isKilled()) return
        val twoPassPacks = packManager.twoPassPacks()
        val pack = packManager.activeInstalledPack() ?: twoPassPacks?.first ?: return
        val runtimeId = if (twoPassPacks != null) OfflineVoicePackManager.TWO_PASS_RUNTIME_ID else pack.descriptor.id
        if (crashSentinel.shouldSkipWarmup(runtimeId)) {
            MarsDiagLog.asrLocalTakeover("NATIVE_LOAD_SENTINEL_BLOCKED", runtimeId, "WARMUP")
            return
        }
        CompletableFuture.runAsync {
            if (emergencyStopBus.isKilled()) return@runAsync
            runCatching {
                if (twoPassPacks != null) {
                    if (getLoadedRuntimeIfMatching(runtimeId, elderCare) == null) {
                        ensureTwoPassRuntimeLoaded(twoPassPacks.first, twoPassPacks.second, elderCare)
                    }
                } else {
                    val prepared = if (pack.descriptor.modelType == OfflineAsrModelType.STREAMING_ZIPFORMER_PUNCT) {
                        prepareHotwords(pack)
                    } else null
                    val expectedDigest = prepared?.second ?: ""
                    if (getLoadedRuntimeIfMatching(runtimeId, elderCare, expectedDigest) == null) {
                        ensureRuntimeLoaded(pack, elderCare, prepared)
                    }
                }
                scheduleIdleUnload()
            }
        }
    }

    private fun runCaptureLoop(
        session: CaptureSession,
        pack: InstalledOfflineVoicePack,
        elderCare: Boolean,
        canListen: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        onStatusHint: (String) -> Unit,
        onAudioLevel: (Float) -> Unit,
    ) {
        fun stillActive(): Boolean = !session.stopRequested.get() &&
            sessionRef.get() === session &&
            !emergencyStopBus.isKilled() &&
            canListen()

        val levelThrottler = VoiceLevelThrottler(VoiceAudioRmsMath.THROTTLE_MS)
        fun emitPcmLevel(pcm: ShortArray, count: Int) {
            if (session.continuousEstop) return
            val level = VoiceAudioRmsMath.pcmRmsToLevel(VoiceAudioRmsMath.pcm16ShortRms(pcm, count))
            levelThrottler.tryEmit(level, System.currentTimeMillis(), isTerminal = level == 0f)?.let(onAudioLevel)
        }

        try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                finishSession(session) { if (canListen()) onError("ASR_LOCAL_AUDIO_UNAVAILABLE") }
                return
            }
            val bufferBytes = maxOf(minBuf * 2, CHUNK_SAMPLES * 2 * 4)
            val preferredRecord = runCatching { AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
            ) }.getOrNull()
            val record = if (preferredRecord?.state == AudioRecord.STATE_INITIALIZED) preferredRecord else {
                runCatching { preferredRecord?.release() }
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes,
                )
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { record.release() }
                finishSession(session) { if (canListen()) onError("ASR_LOCAL_AUDIO_INIT_FAILED") }
                return
            }
            session.audioRecord = record
            if (session.onDegraded != null) installEstopAudioMonitoring(session, record)
            if (runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)) {
                session.aec = runCatching {
                    AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            }
            if (!stillActive()) {
                session.stopHardware()
                return
            }
            if (packManager.currentConfig().noiseSuppressionEnabled && runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false)) {
                session.ns = runCatching {
                    NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            }
            // Start mic capture BEFORE loading models so opening syllables are buffered, not clipped.
            record.startRecording()

            val coldBuffer = ColdStartAudioBuffer()
            val twoPassPacks = packManager.twoPassPacks()
            val runtimeId = if (twoPassPacks != null) OfflineVoicePackManager.TWO_PASS_RUNTIME_ID else pack.descriptor.id
            val preparedHotwords = if (twoPassPacks == null &&
                pack.descriptor.modelType == OfflineAsrModelType.STREAMING_ZIPFORMER_PUNCT
            ) {
                prepareHotwords(pack)
            } else null
            val expectedHotwordsDigest = preparedHotwords?.second ?: ""
            var runtime = getLoadedRuntimeIfMatching(runtimeId, elderCare, expectedHotwordsDigest)
            if (runtime == null) {
                val runtimeFuture = CompletableFuture.supplyAsync {
                    if (twoPassPacks != null) ensureTwoPassRuntimeLoaded(twoPassPacks.first, twoPassPacks.second, elderCare)
                    else ensureRuntimeLoaded(pack, elderCare, preparedHotwords)
                }
                val prePcm = ShortArray(VAD_WINDOW_SAMPLES)
                val preFloats = FloatArray(VAD_WINDOW_SAMPLES)
                while (!runtimeFuture.isDone && stillActive()) {
                    val read = record.read(prePcm, 0, prePcm.size)
                    if (read > 0) {
                        if (!checkEstopPcm(session, prePcm, read)) return
                        emitPcmLevel(prePcm, read)
                        for (i in 0 until read) {
                            preFloats[i] = prePcm[i] / 32768.0f
                        }
                        coldBuffer.append(if (read == preFloats.size) preFloats else preFloats.copyOf(read))
                    } else if (read < 0) {
                        session.degrade("AUDIO_READ_ERROR_$read")
                        break
                    }
                }
                if (!stillActive()) {
                    session.stopHardware()
                    return
                }
                runtime = try {
                    runtimeFuture.get()
                } catch (e: ExecutionException) {
                    throw (e.cause ?: e)
                }
                if (!stillActive()) {
                    session.stopHardware()
                    return
                }
            }

            when (runtime) {
                is LoadedRuntime.StreamingParaformer -> runStreamingParaformer(
                    session = session,
                    record = record,
                    recognizer = runtime.recognizer,
                    elderCare = elderCare,
                    coldBuffer = coldBuffer,
                    stillActive = ::stillActive,
                    onPartial = onPartial,
                    onFinal = onFinal,
                    onError = onError,
                    onSpeechStarted = onSpeechStarted,
                    emitPcmLevel = ::emitPcmLevel,
                )
                is LoadedRuntime.StreamingZipformerPunct -> runStreamingZipformerPunct(
                    session = session,
                    record = record,
                    recognizer = runtime.recognizer,
                    punctuation = runtime.punctuation,
                    coldBuffer = coldBuffer,
                    stillActive = ::stillActive,
                    onPartial = onPartial,
                    onFinal = onFinal,
                    onError = onError,
                    onSpeechStarted = onSpeechStarted,
                    emitPcmLevel = ::emitPcmLevel,
                )
                is LoadedRuntime.OfflineSenseVoice -> runOfflineSenseVoice(
                    session = session,
                    record = record,
                    recognizer = runtime.recognizer,
                    vad = runtime.vad,
                    elderCare = elderCare,
                    coldBuffer = coldBuffer,
                    stillActive = ::stillActive,
                    onPartial = onPartial,
                    onFinal = onFinal,
                    onError = onError,
                    onSpeechStarted = onSpeechStarted,
                    onStatusHint = onStatusHint,
                    emitPcmLevel = ::emitPcmLevel,
                )
                is LoadedRuntime.TwoPassHybrid -> runTwoPassHybrid(
                    session = session,
                    record = record,
                    runtime = runtime,
                    elderCare = elderCare,
                    coldBuffer = coldBuffer,
                    stillActive = ::stillActive,
                    onPartial = onPartial,
                    onFinal = onFinal,
                    onError = onError,
                    onSpeechStarted = onSpeechStarted,
                    emitPcmLevel = ::emitPcmLevel,
                )
            }
        } catch (t: Throwable) {
            if (t is SecurityException) session.degrade("AUDIO_SECURITY_EXCEPTION")
            if (!session.stopRequested.get() && !emergencyStopBus.isKilled()) {
                finishSession(session) {
                    if (canListen()) onError("ASR_LOCAL_${t.javaClass.simpleName.uppercase()}")
                }
            }
        } finally {
            if (!session.continuousEstop) {
                levelThrottler.tryEmit(0f, System.currentTimeMillis(), isTerminal = true)?.let(onAudioLevel)
            }
            session.stopHardware()
            sessionRef.compareAndSet(session, null)
            scheduleIdleUnload()
        }
    }

    private fun installEstopAudioMonitoring(session: CaptureSession, record: AudioRecord) {
        val manager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: run {
            session.degrade("AUDIO_FOCUS_UNAVAILABLE")
            return
        }
        session.audioManager = manager
        val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                session.degrade("AUDIO_FOCUS_LOST")
                session.stopHardware()
            }
        }
        session.focusListener = focusListener
        val focusResult = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            session.focusRequest = request
            manager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            manager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        }
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            session.degrade("AUDIO_FOCUS_LOST")
            session.stopHardware()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val callback = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: List<android.media.AudioRecordingConfiguration>) {
                    if (configs.any { it.clientAudioSessionId == record.audioSessionId && it.isClientSilenced }) {
                        session.degrade("CLIENT_SILENCED")
                        session.stopHardware()
                    }
                }
            }
            session.recordingCallback = callback
            runCatching { manager.registerAudioRecordingCallback(callback, mainHandler) }
                .onFailure {
                    session.degrade("AUDIO_RECORDING_CALLBACK_UNAVAILABLE")
                    session.stopHardware()
                }
        }
    }

    private fun checkEstopPcm(session: CaptureSession, pcm: ShortArray, count: Int): Boolean {
        if (session.onDegraded == null) return true
        val reason = session.healthMonitor.onPcmFrame(pcm, count)
        if (reason != null) {
            session.degrade(reason)
            session.stopHardware()
            return false
        }
        return !session.stopRequested.get()
    }

    private fun runStreamingParaformer(
        session: CaptureSession,
        record: AudioRecord,
        recognizer: OnlineRecognizer,
        elderCare: Boolean,
        coldBuffer: ColdStartAudioBuffer,
        stillActive: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        emitPcmLevel: (ShortArray, Int) -> Unit,
    ) {
        val stream = recognizer.createStream()
        val pcm = ShortArray(CHUNK_SAMPLES)
        val floats = FloatArray(CHUNK_SAMPLES)
        var lastPartial = ""
        val correctionRules = AsrTextPostProcessor.parseCorrectionRules(packManager.currentConfig().customCorrectionsRaw)
        var notifiedSpeech = false
        val startedAtMs = System.currentTimeMillis()
        fun feedChunk(chunk: FloatArray): Boolean {
            stream.acceptWaveform(chunk, SAMPLE_RATE_HZ)
            while (recognizer.isReady(stream)) {
                recognizer.decode(stream)
            }
            val text = recognizer.getResult(stream).text.trim()
            if (text.isNotEmpty() && text != lastPartial) {
                lastPartial = text
                if (!notifiedSpeech) {
                    notifiedSpeech = true
                    mainHandler.post { if (stillActive()) onSpeechStarted() }
                }
                val snapshot = text
                emitPartial(session, stillActive, onPartial, snapshot)
            }
            val endpoint = recognizer.isEndpoint(stream)
            val idleTimedOut = !notifiedSpeech && (System.currentTimeMillis() - startedAtMs >= NO_SPEECH_TIMEOUT_MS)
            if (session.continuousEstop && endpoint) {
                recognizer.reset(stream)
                lastPartial = ""
                notifiedSpeech = false
                return false
            }
            if (endpoint || (idleTimedOut && !session.continuousEstop)) {
                val finalText = AsrTextPostProcessor.finalizeText(lastPartial, "", correctionRules)
                if (finalText.isNotEmpty() && AsrCandidateSelector.hasSpeech(finalText)) {
                    finishSession(session) {
                        onFinal(CascadeRecognition(finalText, confidence = null, requiresConfirmation = false))
                    }
                } else {
                    finishSession(session) { onError("NO_SPEECH_DETECTED") }
                }
                return true
            }
            return false
        }
        try {
            var finishedInColdDrain = false
            coldBuffer.drainTo { chunk ->
                if (!finishedInColdDrain && stillActive()) {
                    finishedInColdDrain = feedChunk(chunk)
                }
            }
            if (finishedInColdDrain) return

            while (stillActive()) {
                val read = record.read(pcm, 0, pcm.size)
                if (read <= 0) {
                    if (read < 0) { session.degrade("AUDIO_READ_ERROR_$read"); break }
                    continue
                }
                if (!checkEstopPcm(session, pcm, read)) return
                emitPcmLevel(pcm, read)
                for (i in 0 until read) {
                    floats[i] = pcm[i] / 32768.0f
                }
                val chunk = if (read == floats.size) floats else floats.copyOf(read)
                if (feedChunk(chunk)) return
            }
        } finally {
            runCatching { stream.release() }
        }
    }

    private fun runOfflineSenseVoice(
        session: CaptureSession,
        record: AudioRecord,
        recognizer: OfflineRecognizer,
        vad: Vad,
        elderCare: Boolean,
        coldBuffer: ColdStartAudioBuffer,
        stillActive: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        onStatusHint: (String) -> Unit,
        emitPcmLevel: (ShortArray, Int) -> Unit,
    ) {
        vad.reset()
        val pcm = ShortArray(VAD_WINDOW_SAMPLES)
        val floats = FloatArray(VAD_WINDOW_SAMPLES)
        var notifiedSpeech = false
        val correctionRules = AsrTextPostProcessor.parseCorrectionRules(packManager.currentConfig().customCorrectionsRaw)
        val preRoll = ArrayDeque<FloatArray>(PRE_ROLL_CHUNKS)
        var capturedPreRoll: List<FloatArray> = emptyList()
        val startedAtMs = System.currentTimeMillis()
        fun feedVadChunk(chunk: FloatArray): Boolean {
            if (!notifiedSpeech) {
                if (preRoll.size >= PRE_ROLL_CHUNKS) preRoll.removeFirst()
                preRoll.addLast(chunk.copyOf())
            }
            vad.acceptWaveform(chunk)
            if (!notifiedSpeech && vad.isSpeechDetected()) {
                notifiedSpeech = true
                if (preRoll.isNotEmpty()) preRoll.removeLast()
                capturedPreRoll = preRoll.toList()
                preRoll.clear()
                mainHandler.post {
                    if (stillActive()) {
                        onSpeechStarted()
                        onStatusHint(LOCAL_RECOGNIZING_STATUS_HINT)
                    }
                }
            }
            if (!vad.empty()) {
                val segment = vad.front()
                vad.pop()
                val samples = if (capturedPreRoll.isNotEmpty() && segment.samples.size < SAMPLE_RATE_HZ * 19) {
                    prependPreRoll(capturedPreRoll, segment.samples)
                } else {
                    segment.samples
                }
                if (session.continuousEstop) {
                    val text = decodeSenseVoiceSegment(recognizer, samples)
                    if (text.isNotEmpty()) emitPartial(session, stillActive, onPartial, text)
                    notifiedSpeech = false
                    capturedPreRoll = emptyList()
                    return false
                }
                session.stopCaptureOnly()
                capturedPreRoll = emptyList()
                val text = AsrTextPostProcessor.finalizeText(
                    decodeSenseVoiceSegment(recognizer, samples),
                    "",
                    correctionRules,
                )
                if (!stillActive()) return true
                if (text.isNotEmpty() && AsrCandidateSelector.hasSpeech(text)) {
                    finishSession(session) {
                        onFinal(CascadeRecognition(text, confidence = null, requiresConfirmation = false))
                    }
                } else {
                    finishSession(session) { onError("NO_SPEECH_DETECTED") }
                }
                return true
            }
            if (!session.continuousEstop && !notifiedSpeech && (System.currentTimeMillis() - startedAtMs >= NO_SPEECH_TIMEOUT_MS)) {
                finishSession(session) { onError("NO_SPEECH_DETECTED") }
                return true
            }
            return false
        }

        var finishedInColdDrain = false
        coldBuffer.drainTo { chunk ->
            if (!finishedInColdDrain && stillActive()) {
                finishedInColdDrain = feedVadChunk(chunk)
            }
        }
        if (finishedInColdDrain) return

        while (stillActive()) {
            val read = record.read(pcm, 0, pcm.size)
            if (read <= 0) {
                if (read < 0) { session.degrade("AUDIO_READ_ERROR_$read"); break }
                continue
            }
            if (!checkEstopPcm(session, pcm, read)) return
            emitPcmLevel(pcm, read)
            for (i in 0 until read) {
                floats[i] = pcm[i] / 32768.0f
            }
            val chunk = if (read == floats.size) floats else floats.copyOf(read)
            if (feedVadChunk(chunk)) return
        }
    }

    private fun runTwoPassHybrid(
        session: CaptureSession,
        record: AudioRecord,
        runtime: LoadedRuntime.TwoPassHybrid,
        elderCare: Boolean,
        coldBuffer: ColdStartAudioBuffer,
        stillActive: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        emitPcmLevel: (ShortArray, Int) -> Unit,
    ) {
        val stream = runtime.onlineRecognizer.createStream()
        val rules = AsrTextPostProcessor.parseCorrectionRules(packManager.currentConfig().customCorrectionsRaw)
        val pcm = ShortArray(VAD_WINDOW_SAMPLES)
        runtime.vad.reset()
        val preRoll = ArrayDeque<FloatArray>(PRE_ROLL_CHUNKS)
        var capturedPreRoll: List<FloatArray> = emptyList()
        var lastPartial = ""
        var notifiedSpeech = false
        var endpointAtMs: Long? = null
        val startedAtMs = System.currentTimeMillis()

        fun consume(chunk: FloatArray): Boolean {
            if (!notifiedSpeech) {
                if (preRoll.size >= PRE_ROLL_CHUNKS) preRoll.removeFirst()
                preRoll.addLast(chunk.copyOf())
            }
            stream.acceptWaveform(chunk, SAMPLE_RATE_HZ)
            while (runtime.onlineRecognizer.isReady(stream)) runtime.onlineRecognizer.decode(stream)
            val partial = runtime.onlineRecognizer.getResult(stream).text.trim()
            if (partial.isNotEmpty() && partial != lastPartial) {
                lastPartial = partial
                if (!notifiedSpeech) {
                    notifiedSpeech = true
                    if (preRoll.isNotEmpty()) preRoll.removeLast()
                    capturedPreRoll = preRoll.toList()
                    preRoll.clear()
                    mainHandler.post { if (stillActive()) onSpeechStarted() }
                }
                val snapshot = partial
                emitPartial(session, stillActive, onPartial, snapshot)
            }
            if (!session.continuousEstop) runtime.vad.acceptWaveform(chunk)
            if (!session.continuousEstop && !notifiedSpeech && runtime.vad.isSpeechDetected()) {
                notifiedSpeech = true
                if (preRoll.isNotEmpty()) preRoll.removeLast()
                capturedPreRoll = preRoll.toList()
                preRoll.clear()
                mainHandler.post { if (stillActive()) onSpeechStarted() }
            }
            val endpoint = runtime.onlineRecognizer.isEndpoint(stream)
            if (session.continuousEstop && endpoint) {
                runtime.onlineRecognizer.reset(stream)
                lastPartial = ""
                notifiedSpeech = false
                endpointAtMs = null
                return false
            }
            if (endpoint && lastPartial.isNotEmpty()) {
                endpointAtMs = endpointAtMs ?: System.currentTimeMillis()
            }
            if (!session.continuousEstop && !runtime.vad.empty()) {
                val segment = runtime.vad.front()
                runtime.vad.pop()
                session.stopCaptureOnly()
                val samples = if (capturedPreRoll.isNotEmpty()) prependPreRoll(capturedPreRoll, segment.samples) else segment.samples
                val pass2 = runCatching { decodeSenseVoiceSegment(runtime.offlineRecognizer, samples) }.getOrDefault("")
                if (!stillActive()) return true
                val pass2Clean = AsrTextPostProcessor.stripControlTags(pass2)
                val pass2Used = pass2Clean.isNotEmpty() && AsrCandidateSelector.hasSpeech(pass2Clean)
                val finalText = AsrTextPostProcessor.finalizeText(pass2, lastPartial, rules)
                if (finalText.isNotEmpty() && AsrCandidateSelector.hasSpeech(finalText)) {
                    finishSession(session) {
                        onFinal(CascadeRecognition(finalText, confidence = null, requiresConfirmation = !pass2Used && elderCare))
                    }
                } else {
                    finishSession(session) { onError("NO_SPEECH_DETECTED") }
                }
                return true
            }
            val now = System.currentTimeMillis()
            val endpointExpired = endpointAtMs?.let { now - it >= (VAD_MIN_SILENCE_DEFAULT_SEC * 1000f).toLong() } == true
            val noSpeechExpired = !notifiedSpeech && now - startedAtMs >= NO_SPEECH_TIMEOUT_MS
            if (!session.continuousEstop && (endpointExpired || noSpeechExpired)) {
                session.stopCaptureOnly()
                val finalText = AsrTextPostProcessor.finalizeText("", lastPartial, rules)
                if (finalText.isNotEmpty() && AsrCandidateSelector.hasSpeech(finalText)) {
                    finishSession(session) {
                        onFinal(CascadeRecognition(finalText, confidence = null, requiresConfirmation = elderCare))
                    }
                } else finishSession(session) { onError("NO_SPEECH_DETECTED") }
                return true
            }
            return false
        }

        try {
            var ended = false
            coldBuffer.drainTo { chunk -> if (!ended && stillActive()) ended = consume(chunk) }
            if (ended) return
            val floats = FloatArray(VAD_WINDOW_SAMPLES)
            while (stillActive()) {
                val read = record.read(pcm, 0, pcm.size)
                if (read < 0) { session.degrade("AUDIO_READ_ERROR_$read"); break }
                if (read == 0) continue
                if (!checkEstopPcm(session, pcm, read)) return
                emitPcmLevel(pcm, read)
                for (i in 0 until read) {
                    floats[i] = pcm[i] / 32768.0f
                }
                val chunk = if (read == floats.size) floats else floats.copyOf(read)
                if (consume(chunk)) return
            }
            if (!stillActive()) return
            val finalText = AsrTextPostProcessor.finalizeText("", lastPartial, rules)
            if (finalText.isNotEmpty() && AsrCandidateSelector.hasSpeech(finalText)) {
                finishSession(session) { onFinal(CascadeRecognition(finalText, null, elderCare)) }
            } else if (!session.stopRequested.get()) {
                finishSession(session) { onError("NO_SPEECH_DETECTED") }
            }
        } finally {
            runCatching { stream.release() }
        }
    }

    private fun runStreamingZipformerPunct(
        session: CaptureSession,
        record: AudioRecord,
        recognizer: OnlineRecognizer,
        punctuation: OfflinePunctuation?,
        coldBuffer: ColdStartAudioBuffer,
        stillActive: () -> Boolean,
        onPartial: (String) -> Unit,
        onFinal: (CascadeRecognition) -> Unit,
        onError: (String) -> Unit,
        onSpeechStarted: () -> Unit,
        emitPcmLevel: (ShortArray, Int) -> Unit,
    ) {
        val stream = recognizer.createStream()
        val pcm = ShortArray(CHUNK_SAMPLES)
        val floats = FloatArray(CHUNK_SAMPLES)
        var lastPartial = ""
        val correctionRules = AsrTextPostProcessor.parseCorrectionRules(packManager.currentConfig().customCorrectionsRaw)
        var notifiedSpeech = false
        val startedAtMs = System.currentTimeMillis()
        fun feedChunk(chunk: FloatArray): Boolean {
            stream.acceptWaveform(chunk, SAMPLE_RATE_HZ)
            while (recognizer.isReady(stream)) {
                recognizer.decode(stream)
            }
            val text = recognizer.getResult(stream).text.trim()
            if (text.isNotEmpty() && text != lastPartial) {
                lastPartial = text
                if (!notifiedSpeech) {
                    notifiedSpeech = true
                    mainHandler.post { if (stillActive()) onSpeechStarted() }
                }
                val snapshot = text
                emitPartial(session, stillActive, onPartial, snapshot)
            }
            val endpoint = recognizer.isEndpoint(stream)
            val idleTimedOut = !notifiedSpeech && (System.currentTimeMillis() - startedAtMs >= NO_SPEECH_TIMEOUT_MS)
            if (session.continuousEstop && endpoint) {
                recognizer.reset(stream)
                lastPartial = ""
                notifiedSpeech = false
                return false
            }
            if (endpoint || (idleTimedOut && !session.continuousEstop)) {
                session.stopCaptureOnly()
                val punctuated = if (lastPartial.isNotEmpty() && punctuation != null) {
                    runCatching { punctuation.addPunctuation(lastPartial) }.getOrNull()?.takeIf(String::isNotBlank)
                        ?: lastPartial
                } else {
                    lastPartial
                }
                if (!stillActive()) return true
                val finalText = AsrTextPostProcessor.finalizeText(punctuated, lastPartial, correctionRules)
                if (finalText.isNotEmpty() && AsrCandidateSelector.hasSpeech(finalText)) {
                    finishSession(session) {
                        onFinal(CascadeRecognition(finalText, confidence = null, requiresConfirmation = false))
                    }
                } else {
                    finishSession(session) { onError("NO_SPEECH_DETECTED") }
                }
                return true
            }
            return false
        }
        try {
            var finishedInColdDrain = false
            coldBuffer.drainTo { chunk ->
                if (!finishedInColdDrain && stillActive()) {
                    finishedInColdDrain = feedChunk(chunk)
                }
            }
            if (finishedInColdDrain) return

            while (stillActive()) {
                val read = record.read(pcm, 0, pcm.size)
                if (read <= 0) {
                    if (read < 0) { session.degrade("AUDIO_READ_ERROR_$read"); break }
                    continue
                }
                if (!checkEstopPcm(session, pcm, read)) return
                emitPcmLevel(pcm, read)
                for (i in 0 until read) {
                    floats[i] = pcm[i] / 32768.0f
                }
                val chunk = if (read == floats.size) floats else floats.copyOf(read)
                if (feedChunk(chunk)) return
            }
        } finally {
            runCatching { stream.release() }
        }
    }

    private fun decodeSenseVoiceSegment(recognizer: OfflineRecognizer, samples: FloatArray): String {
        if (samples.isEmpty()) return ""
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE_HZ)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim()
        } finally {
            runCatching { stream.release() }
        }
    }

    private fun getLoadedRuntimeIfMatching(
        packId: String,
        elderCare: Boolean,
        expectedHotwordsDigest: String = "",
    ): LoadedRuntime? =
        synchronized(runtimeLock) {
            loadedRuntime?.takeIf {
                it.packId == packId && it.elderCare == elderCare && it.hotwordsDigest == expectedHotwordsDigest
            }
        }

    private fun prepareHotwords(pack: InstalledOfflineVoicePack): Pair<File?, String> {
        val validTokens = AsrHotwordsFormatter.loadTokenSet(pack.file("tokens.txt"))
        val terms = runCatching(hotwordTermsProvider).getOrDefault(emptyList())
        val formatted = AsrHotwordsFormatter.formatForTokenSet(terms, validTokens)
        val digest = AsrHotwordsFormatter.digestFor(formatted)
        if (formatted.isBlank()) return null to digest
        val outFile = File(pack.directory, "mars_hotwords.txt")
        runCatching {
            if (!outFile.isFile || outFile.readText(Charsets.UTF_8) != formatted) {
                outFile.writeText(formatted, Charsets.UTF_8)
            }
        }
        return outFile.takeIf { it.isFile } to digest
    }

    private fun ensureTwoPassRuntimeLoaded(
        paraformerPack: InstalledOfflineVoicePack,
        senseVoicePack: InstalledOfflineVoicePack,
        elderCare: Boolean,
    ): LoadedRuntime {
        synchronized(runtimeLock) {
            val runtimeId = OfflineVoicePackManager.TWO_PASS_RUNTIME_ID
            loadedRuntime?.takeIf { it.packId == runtimeId && it.elderCare == elderCare }?.let { return it }
            loadedRuntime?.close()
            loadedRuntime = null
            var online: OnlineRecognizer? = null
            var offline: OfflineRecognizer? = null
            var vad: Vad? = null
            return crashSentinel.guard(runtimeId, "two-pass") {
                try {
                val onlineFuture = CompletableFuture.supplyAsync {
                    OnlineRecognizer(
                        assetManager = null,
                        config = OnlineRecognizerConfig(
                            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE_HZ, featureDim = 80),
                            modelConfig = OnlineModelConfig(
                                paraformer = OnlineParaformerModelConfig(
                                    encoder = paraformerPack.file("encoder.int8.onnx").absolutePath,
                                    decoder = paraformerPack.file("decoder.int8.onnx").absolutePath,
                                ),
                                tokens = paraformerPack.file("tokens.txt").absolutePath,
                                numThreads = 2,
                                debug = false,
                                provider = "cpu",
                            ),
                            endpointConfig = EndpointConfig(
                                rule1 = EndpointRule(
                                    mustContainNonSilence = false,
                                    minTrailingSilence = 3.5f,
                                    minUtteranceLength = 0f,
                                ),
                                rule2 = EndpointRule(
                                    mustContainNonSilence = true,
                                    minTrailingSilence = if (elderCare) STREAMING_ENDPOINT_SILENCE_ELDER_SEC else 1.4f,
                                    minUtteranceLength = 0f,
                                ),
                                rule3 = EndpointRule(
                                    mustContainNonSilence = false,
                                    minTrailingSilence = 0f,
                                    minUtteranceLength = 25f,
                                ),
                            ),
                            enableEndpoint = true,
                            decodingMethod = "greedy_search",
                        ),
                    )
                }
                val offlineFuture = CompletableFuture.supplyAsync {
                    OfflineRecognizer(
                        assetManager = null,
                        config = OfflineRecognizerConfig(
                            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE_HZ, featureDim = 80),
                            modelConfig = OfflineModelConfig(
                                senseVoice = OfflineSenseVoiceModelConfig(
                                    model = senseVoicePack.file("model.int8.onnx").absolutePath,
                                    language = "",
                                    useInverseTextNormalization = true,
                                ),
                                tokens = senseVoicePack.file("tokens.txt").absolutePath,
                                numThreads = 2,
                                debug = false,
                                provider = "cpu",
                            ),
                            decodingMethod = "greedy_search",
                        ),
                    )
                }
                val vadFuture = CompletableFuture.supplyAsync {
                    Vad(
                        assetManager = null,
                        config = VadModelConfig(
                            sileroVadModelConfig = SileroVadModelConfig(
                                model = senseVoicePack.file("silero_vad.onnx").absolutePath,
                                threshold = VAD_THRESHOLD,
                                minSilenceDuration = if (elderCare) VAD_MIN_SILENCE_ELDER_SEC else VAD_MIN_SILENCE_DEFAULT_SEC,
                                minSpeechDuration = VAD_MIN_SPEECH_SEC,
                                windowSize = VAD_WINDOW_SAMPLES,
                                maxSpeechDuration = 20f,
                            ),
                            sampleRate = SAMPLE_RATE_HZ,
                            numThreads = 1,
                            provider = "cpu",
                            debug = false,
                        ),
                    )
                }
                online = onlineFuture.join()
                offline = offlineFuture.join()
                vad = vadFuture.join()
                return@guard LoadedRuntime.TwoPassHybrid(runtimeId, elderCare, online!!, offline!!, vad!!).also { loadedRuntime = it }
            } catch (t: Throwable) {
                runCatching { vad?.release() }
                runCatching { offline?.release() }
                runCatching { online?.release() }
                throw t
            }
            }
        }
    }

    private fun ensureRuntimeLoaded(
        pack: InstalledOfflineVoicePack,
        elderCare: Boolean,
        preparedHotwords: Pair<File?, String>? = null,
    ): LoadedRuntime {
        synchronized(runtimeLock) {
            val resolvedHotwords = when {
                pack.descriptor.modelType != OfflineAsrModelType.STREAMING_ZIPFORMER_PUNCT -> null to ""
                preparedHotwords != null -> preparedHotwords
                else -> prepareHotwords(pack)
            }
            val expectedDigest = resolvedHotwords.second
            val existing = loadedRuntime
            if (existing != null && existing.packId == pack.descriptor.id &&
                existing.elderCare == elderCare && existing.hotwordsDigest == expectedDigest
            ) {
                return existing
            }
            existing?.close()
            loadedRuntime = null
            val created = crashSentinel.guard(pack.descriptor.id, expectedDigest) {
                when (pack.descriptor.modelType) {
                    OfflineAsrModelType.STREAMING_PARAFORMER -> {
                        val config = OnlineRecognizerConfig(
                            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE_HZ, featureDim = 80),
                            modelConfig = OnlineModelConfig(
                                paraformer = OnlineParaformerModelConfig(
                                    encoder = pack.file("encoder.int8.onnx").absolutePath,
                                    decoder = pack.file("decoder.int8.onnx").absolutePath,
                                ),
                                tokens = pack.file("tokens.txt").absolutePath,
                                numThreads = 2,
                                debug = false,
                                provider = "cpu",
                            ),
                            endpointConfig = EndpointConfig(
                                rule1 = EndpointRule(
                                    mustContainNonSilence = false,
                                    minTrailingSilence = 3.5f,
                                    minUtteranceLength = 0f,
                                ),
                                rule2 = EndpointRule(
                                    mustContainNonSilence = true,
                                    minTrailingSilence = if (elderCare) STREAMING_ENDPOINT_SILENCE_ELDER_SEC else STREAMING_ENDPOINT_SILENCE_DEFAULT_SEC,
                                    minUtteranceLength = 0f,
                                ),
                                rule3 = EndpointRule(
                                    mustContainNonSilence = false,
                                    minTrailingSilence = 0f,
                                    minUtteranceLength = 25f,
                                ),
                            ),
                            enableEndpoint = true,
                            decodingMethod = "greedy_search",
                        )
                        LoadedRuntime.StreamingParaformer(
                            packId = pack.descriptor.id,
                            elderCare = elderCare,
                            recognizer = OnlineRecognizer(assetManager = null, config = config),
                        )
                    }
                    OfflineAsrModelType.STREAMING_ZIPFORMER_PUNCT -> {
                        val hotwordsFile = resolvedHotwords.first
                        val onlineConfig = buildZipformerOnlineConfig(pack, elderCare, hotwordsFile)
                        val recFuture = CompletableFuture.supplyAsync {
                            OnlineRecognizer(
                                assetManager = null,
                                config = onlineConfig,
                            )
                        }
                        val punctFuture = CompletableFuture.supplyAsync {
                            val punctFile = pack.file("punct.int8.onnx")
                            if (!punctFile.isFile) null
                            else runCatching {
                                OfflinePunctuation(
                                    assetManager = null,
                                    config = OfflinePunctuationConfig(
                                        model = OfflinePunctuationModelConfig(
                                            ctTransformer = punctFile.absolutePath,
                                            numThreads = 1,
                                            debug = false,
                                            provider = "cpu",
                                        ),
                                    ),
                                )
                            }.getOrNull()
                        }
                        val recognizer = recFuture.join()
                        val punctuation = runCatching { punctFuture.join() }.getOrNull()
                        LoadedRuntime.StreamingZipformerPunct(
                            packId = pack.descriptor.id,
                            elderCare = elderCare,
                            hotwordsDigest = expectedDigest,
                            recognizer = recognizer,
                            punctuation = punctuation,
                        )
                    }
                    OfflineAsrModelType.OFFLINE_SENSE_VOICE -> {
                        val recConfig = OfflineRecognizerConfig(
                            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE_HZ, featureDim = 80),
                            modelConfig = OfflineModelConfig(
                                senseVoice = OfflineSenseVoiceModelConfig(
                                    model = pack.file("model.int8.onnx").absolutePath,
                                    language = "",
                                    useInverseTextNormalization = true,
                                ),
                                tokens = pack.file("tokens.txt").absolutePath,
                                numThreads = OFFLINE_NUM_THREADS,
                                debug = false,
                                provider = "cpu",
                            ),
                            decodingMethod = "greedy_search",
                        )
                        val vadConfig = VadModelConfig(
                            sileroVadModelConfig = SileroVadModelConfig(
                                model = pack.file("silero_vad.onnx").absolutePath,
                                threshold = VAD_THRESHOLD,
                                minSilenceDuration = if (elderCare) VAD_MIN_SILENCE_ELDER_SEC else VAD_MIN_SILENCE_DEFAULT_SEC,
                                minSpeechDuration = VAD_MIN_SPEECH_SEC,
                                windowSize = VAD_WINDOW_SAMPLES,
                                maxSpeechDuration = 20f,
                            ),
                            sampleRate = SAMPLE_RATE_HZ,
                            numThreads = 1,
                            provider = "cpu",
                            debug = false,
                        )
                        val recognizer = OfflineRecognizer(assetManager = null, config = recConfig)
                        val vad = try {
                            Vad(assetManager = null, config = vadConfig)
                        } catch (t: Throwable) {
                            runCatching { recognizer.release() }
                            throw t
                        }
                        LoadedRuntime.OfflineSenseVoice(
                            packId = pack.descriptor.id,
                            elderCare = elderCare,
                            recognizer = recognizer,
                            vad = vad,
                        )
                    }
                }
            }
            loadedRuntime = created
            return created
        }
    }

    private fun finishSession(session: CaptureSession, callback: () -> Unit) {
        if (!sessionRef.compareAndSet(session, null)) return
        session.stopHardware()
        mainHandler.post(callback)
    }

    private fun scheduleIdleUnload() {
        mainHandler.removeCallbacks(idleUnloadTask)
        mainHandler.postDelayed(idleUnloadTask, IDLE_UNLOAD_MS)
    }

    companion object {
        private const val SAMPLE_RATE_HZ = 16_000
        private const val CHUNK_SAMPLES = 1_600 // 100ms @ 16kHz
        private const val VAD_WINDOW_SAMPLES = 512 // 32ms @ 16kHz (Silero VAD required window)
        private const val NO_SPEECH_TIMEOUT_MS = 10_000L
        private const val OFFLINE_NUM_THREADS = 3
        internal const val NATIVE_LOAD_SENTINEL_FILE = ".native_load_inflight"
        internal const val PRE_ROLL_CHUNKS = 8 // 8 * 32ms = 256ms pre-roll before VAD speech onset
        internal const val LOCAL_RECOGNIZING_STATUS_HINT = "正在本地识别…"
        internal const val MAX_COLD_START_BUFFER_SAMPLES = SAMPLE_RATE_HZ * 5 // 5s @ 16kHz
        internal const val IDLE_UNLOAD_MS = 180_000L
        internal const val STREAMING_ENDPOINT_SILENCE_DEFAULT_SEC = 0.8f
        internal const val STREAMING_ENDPOINT_SILENCE_ELDER_SEC = 2.2f
        internal const val VAD_THRESHOLD = 0.38f
        internal const val VAD_MIN_SPEECH_SEC = 0.15f
        internal const val VAD_MIN_SILENCE_DEFAULT_SEC = 0.9f
        internal const val VAD_MIN_SILENCE_ELDER_SEC = 1.8f

        internal fun buildZipformerOnlineConfig(
            pack: InstalledOfflineVoicePack,
            elderCare: Boolean,
            hotwordsFile: File?,
        ): OnlineRecognizerConfig = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE_HZ, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = pack.file("encoder-epoch-99-avg-1.int8.onnx").absolutePath,
                    decoder = pack.file("decoder-epoch-99-avg-1.onnx").absolutePath,
                    joiner = pack.file("joiner-epoch-99-avg-1.int8.onnx").absolutePath,
                ),
                tokens = pack.file("tokens.txt").absolutePath,
                numThreads = 2,
                debug = false,
                provider = "cpu",
                modelingUnit = if (hotwordsFile != null) "cjkchar" else "",
            ),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(
                    mustContainNonSilence = false,
                    minTrailingSilence = 3.5f,
                    minUtteranceLength = 0f,
                ),
                rule2 = EndpointRule(
                    mustContainNonSilence = true,
                    minTrailingSilence = if (elderCare) STREAMING_ENDPOINT_SILENCE_ELDER_SEC else STREAMING_ENDPOINT_SILENCE_DEFAULT_SEC,
                    minUtteranceLength = 0f,
                ),
                rule3 = EndpointRule(
                    mustContainNonSilence = false,
                    minTrailingSilence = 0f,
                    minUtteranceLength = 25f,
                ),
            ),
            enableEndpoint = true,
            decodingMethod = if (hotwordsFile != null) "modified_beam_search" else "greedy_search",
            maxActivePaths = 4,
            hotwordsFile = hotwordsFile?.absolutePath.orEmpty(),
            hotwordsScore = 2.0f,
        )

        internal fun prependPreRoll(preRoll: List<FloatArray>, segmentSamples: FloatArray): FloatArray {
            if (preRoll.isEmpty()) return segmentSamples
            val prefixLen = preRoll.sumOf { it.size }
            if (prefixLen == 0) return segmentSamples
            val combined = FloatArray(prefixLen + segmentSamples.size)
            var offset = 0
            for (chunk in preRoll) {
                chunk.copyInto(combined, destinationOffset = offset)
                offset += chunk.size
            }
            segmentSamples.copyInto(combined, destinationOffset = offset)
            return combined
        }
    }
}
