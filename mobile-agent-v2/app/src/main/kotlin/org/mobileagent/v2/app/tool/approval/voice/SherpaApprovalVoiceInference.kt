package org.mobileagent.v2.app.tool.approval.voice

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Approval-only, direct PCM adapters for sherpa-onnx. No shared voice routing is involved. */
class SherpaApprovalVoiceInference(
    private val models: VerifiedApprovalVoiceModels,
) : ApprovalVoiceAsrPort, ApprovalVoiceSpeakerPort, AutoCloseable {
    private val closed: AtomicBoolean = AtomicBoolean(false)

    override fun isReady(): Boolean = !closed.get() && models.isValid() && models.hasLocalAsr

    override fun transcribe(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): CharSequence? {
        if (!acceptInput(pcm, cancellation) || !models.hasLocalAsr) return null
        val audio = FloatArray(pcm.size)
        for (index in pcm.indices) audio[index] = pcm[index] / PCM_SCALE
        return try {
            when (models.asrBackend) {
                ApprovalAsrBackendKind.SENSE_VOICE -> transcribeOfflineSenseVoice(audio, cancellation)
                ApprovalAsrBackendKind.STREAMING_PARAFORMER -> transcribeOnlineParaformer(audio, cancellation)
                ApprovalAsrBackendKind.STREAMING_ZIPFORMER -> transcribeOnlineZipformer(audio, cancellation)
                ApprovalAsrBackendKind.NONE -> null
            }
        } catch (_: Exception) {
            null
        } finally {
            audio.fill(0f)
        }
    }

    private fun transcribeOfflineSenseVoice(
        audio: FloatArray,
        cancellation: ApprovalVoiceCancellation,
    ): CharSequence? {
        var recognizer: OfflineRecognizer? = null
        var stream: com.k2fsa.sherpa.onnx.OfflineStream? = null
        return try {
            if (!isLive(cancellation)) return null
            recognizer = OfflineRecognizer(
                assetManager = null,
                config = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
                    modelConfig = OfflineModelConfig(
                        senseVoice = OfflineSenseVoiceModelConfig(
                            model = models.senseVoiceModel.absolutePath,
                            language = "zh",
                            useInverseTextNormalization = false,
                        ),
                        tokens = models.senseVoiceTokens.absolutePath,
                        numThreads = 2,
                        debug = false,
                        provider = "cpu",
                    ),
                    decodingMethod = "greedy_search",
                ),
            )
            if (!isLive(cancellation)) return null
            stream = recognizer.createStream()
            stream.acceptWaveform(audio, SAMPLE_RATE)
            recognizer.decode(stream)
            if (!isLive(cancellation)) null else recognizer.getResult(stream).text
        } finally {
            stream?.release()
            recognizer?.release()
        }
    }

    private fun transcribeOnlineParaformer(
        audio: FloatArray,
        cancellation: ApprovalVoiceCancellation,
    ): CharSequence? {
        val dir = models.asrDirectory ?: return null
        return transcribeOnline(
            OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
                modelConfig = OnlineModelConfig(
                    paraformer = OnlineParaformerModelConfig(
                        encoder = File(dir, "encoder.int8.onnx").absolutePath,
                        decoder = File(dir, "decoder.int8.onnx").absolutePath,
                    ),
                    tokens = models.senseVoiceTokens.absolutePath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                ),
                enableEndpoint = false,
                decodingMethod = "greedy_search",
            ),
            audio,
            cancellation,
        )
    }

    private fun transcribeOnlineZipformer(
        audio: FloatArray,
        cancellation: ApprovalVoiceCancellation,
    ): CharSequence? {
        val dir = models.asrDirectory ?: return null
        return transcribeOnline(
            OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = File(dir, "encoder-epoch-99-avg-1.int8.onnx").absolutePath,
                        decoder = File(dir, "decoder-epoch-99-avg-1.onnx").absolutePath,
                        joiner = File(dir, "joiner-epoch-99-avg-1.int8.onnx").absolutePath,
                    ),
                    tokens = models.senseVoiceTokens.absolutePath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                ),
                enableEndpoint = false,
                decodingMethod = "greedy_search",
            ),
            audio,
            cancellation,
        )
    }

    private fun transcribeOnline(
        config: OnlineRecognizerConfig,
        audio: FloatArray,
        cancellation: ApprovalVoiceCancellation,
    ): CharSequence? {
        var recognizer: OnlineRecognizer? = null
        var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null
        return try {
            if (!isLive(cancellation)) return null
            recognizer = OnlineRecognizer(assetManager = null, config = config)
            if (!isLive(cancellation)) return null
            stream = recognizer.createStream()
            stream.acceptWaveform(audio, SAMPLE_RATE)
            finishInputIfSupported(stream)
            while (isLive(cancellation) && recognizer.isReady(stream)) {
                recognizer.decode(stream)
            }
            if (!isLive(cancellation)) null else recognizer.getResult(stream).text
        } finally {
            stream?.release()
            recognizer?.release()
        }
    }

    override fun verifiedModel(): ApprovalVoiceSpeakerModel? {
        if (closed.get() || !models.isValid()) return null
        return ApprovalVoiceSpeakerModel(models.speakerIdentity, models.speakerEmbeddingDim)
    }

    override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray? {
        if (!acceptInput(pcm, cancellation)) return null
        val samples = FloatArray(pcm.size)
        for (index in pcm.indices) samples[index] = pcm[index] / PCM_SCALE
        var extractor: SpeakerEmbeddingExtractor? = null
        var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null
        return try {
            if (!isLive(cancellation)) return null
            extractor = SpeakerEmbeddingExtractor(
                assetManager = null,
                config = SpeakerEmbeddingExtractorConfig(
                    model = models.camPlusModel.absolutePath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                ),
            )
            stream = extractor.createStream()
            stream.acceptWaveform(samples, SAMPLE_RATE)
            finishInputIfSupported(stream)
            if (!isLive(cancellation) || !extractor.isReady(stream)) return null
            val embedding = extractor.compute(stream)
            if (!isLive(cancellation) || embedding.size != extractor.dim()) {
                embedding.fill(0f)
                null
            } else {
                embedding
            }
        } catch (_: Exception) {
            null
        } finally {
            stream?.release()
            extractor?.release()
            samples.fill(0f)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) models.close()
    }

    private fun acceptInput(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): Boolean =
        pcm.size in MIN_SAMPLES..MAX_SAMPLES && isLive(cancellation)

    private fun isLive(cancellation: ApprovalVoiceCancellation): Boolean =
        !closed.get() && models.isValid() && !cancellation.isCancelled()

    private fun finishInputIfSupported(stream: com.k2fsa.sherpa.onnx.OnlineStream) {
        val finish = stream.javaClass.methods.firstOrNull { it.name == "inputFinished" && it.parameterCount == 0 }
        finish?.invoke(stream)
    }

    companion object {
        private const val SAMPLE_RATE: Int = 16_000
        private const val FEATURE_DIM: Int = 80
        private const val EMBEDDING_DIM: Int = 512
        private const val MIN_SAMPLES: Int = SAMPLE_RATE / 4
        private const val MAX_SAMPLES: Int = SAMPLE_RATE * 10
        private const val PCM_SCALE: Float = 32768f
    }
}
