package org.mobileagent.v2.app.rag

import org.mobileagent.v2.app.model.InstalledEmbeddingModelFiles
import java.io.Closeable
import kotlin.math.sqrt

/**
 * On-device embedding provider backed by the thin Rust/C ORT JNI bridge.
 *
 * The tokenizer and native session are initialized lazily on first inference. All
 * failures (missing model, deleted files, corrupt vocab, unavailable .so, native
 * exceptions, malformed vectors) are converted into fail-closed EmbeddingResult
 * values: no network client exists in this class and no exception escapes to the
 * memory recall pipeline. A [close] releases the native session and resets state so
 * a later model switch or reinstall can initialize a fresh session safely.
 */
internal class OnDeviceOrtEmbeddingProvider(
    override val modelId: String = DEFAULT_MODEL_ID,
    override val dim: Int = DEFAULT_DIM,
    private val nativeApi: OrtEmbedderNativeApi = JniOrtEmbedderNativeApi,
    private val modelFilesResolver: (String) -> InstalledEmbeddingModelFiles? = { null },
    intraThreads: Int = NativeOrtEmbedderSession.DEFAULT_INTRA_THREADS,
    override val maxChars: Int = DEFAULT_MAX_CHARS,
    private val queryInstruction: String = "",
    override val providerId: String = DEFAULT_PROVIDER_ID,
) : EmbeddingProvider, Closeable {
    private val effectiveIntraThreads = NativeOrtEmbedderSession.clampIntraThreads(intraThreads)
    private val lock = Any()
    private var tokenizer: WordPieceTokenizer? = null
    private var session: NativeOrtEmbedderSession? = null
    private var activeKey: ModelFilesKey? = null

    override val isOffline: Boolean = true

    val isSessionInitialized: Boolean
        get() = synchronized(lock) { session != null }

    fun embedQuery(text: String): EmbeddingResult = embedBatch(listOf(queryInstruction + text))

    override fun embedBatch(texts: List<String>): EmbeddingResult {
        if (texts.isEmpty()) return EmbeddingResult.Success(emptyList(), dim)
        val maxInput = maxChars.coerceAtLeast(1)
        synchronized(lock) {
            val ready = ensureSessionLocked()
            ready.failure?.let { return it }
            val activeTokenizer = tokenizer ?: return EmbeddingResult.Failed("tokenizer_unavailable")
            val activeSession = session ?: return EmbeddingResult.Unavailable(EmbeddingProviderResolver.REASON_LOCAL_MODEL_NOT_INSTALLED)
            val pooling = ready.poolingMode
            val vectors = ArrayList<FloatArray>(texts.size)
            for (text in texts) {
                val encoded = runCatching { activeTokenizer.encode(text.take(maxInput)) }.getOrElse {
                    return EmbeddingResult.Failed("tokenization_failed")
                }
                val raw = try {
                    activeSession.embed(
                        inputIds = encoded.inputIds,
                        attentionMask = encoded.attentionMask,
                        tokenTypeIds = encoded.tokenTypeIds,
                        poolingMode = pooling,
                    )
                } catch (_: Throwable) {
                    return EmbeddingResult.Failed("local_inference_failed")
                }
                when (val checked = validateAndNormalize(raw)) {
                    is VectorCheck.Invalid -> return EmbeddingResult.Failed(checked.reason)
                    is VectorCheck.Valid -> vectors.add(checked.vector)
                }
            }
            return EmbeddingResult.Success(vectors, dim)
        }
    }

    override fun close() {
        val old = synchronized(lock) {
            val previous = session
            session = null
            tokenizer = null
            activeKey = null
            previous
        }
        if (old != null) runCatching { old.close() }
    }

    private fun ensureSessionLocked(): SessionReady {
        val files = runCatching { modelFilesResolver(modelId) }.getOrNull()
        if (files == null || !isUsable(files)) {
            closeSessionLocked()
            return SessionReady(failure = EmbeddingResult.Unavailable(EmbeddingProviderResolver.REASON_LOCAL_MODEL_NOT_INSTALLED))
        }
        if (files.dimension != dim) {
            closeSessionLocked()
            return SessionReady(failure = EmbeddingResult.Failed("dimension_mismatch"))
        }
        val maxSeqLen = files.maxSequenceLength
        val pooling = files.poolingMode
        if (maxSeqLen !in 2..NativeOrtEmbedderSession.MAX_SEQ_LEN ||
            (pooling != NativeOrtEmbedderSession.POOLING_CLS && pooling != NativeOrtEmbedderSession.POOLING_MEAN)
        ) {
            closeSessionLocked()
            return SessionReady(failure = EmbeddingResult.Failed("invalid_model_config"))
        }
        val key = ModelFilesKey.of(files)
        val existing = session
        if (existing != null && tokenizer != null && activeKey == key) {
            return SessionReady(session = existing, poolingMode = pooling)
        }
        closeSessionLocked()
        val newTokenizer = try {
            WordPieceTokenizer.fromFile(files.vocabFile, maxSeqLen = maxSeqLen)
        } catch (_: IllegalArgumentException) {
            return SessionReady(failure = EmbeddingResult.Failed("invalid_vocab"))
        } catch (_: Throwable) {
            return SessionReady(failure = EmbeddingResult.Failed("invalid_vocab"))
        }
        val newSession = try {
            NativeOrtEmbedderSession(
                nativeApi = nativeApi,
                modelPath = files.modelFile.absolutePath,
                intraThreads = effectiveIntraThreads,
            )
        } catch (error: Throwable) {
            return SessionReady(failure = sessionFailure(error))
        }
        tokenizer = newTokenizer
        session = newSession
        activeKey = key
        return SessionReady(session = newSession, poolingMode = pooling)
    }

    private fun isUsable(files: InstalledEmbeddingModelFiles): Boolean =
        files.modelFile.isFile && files.modelFile.length() > 0L &&
            files.vocabFile.isFile && files.vocabFile.length() > 0L

    private fun closeSessionLocked() {
        val old = session
        session = null
        tokenizer = null
        activeKey = null
        if (old != null) runCatching { old.close() }
    }

    private fun sessionFailure(error: Throwable): EmbeddingResult {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 8) {
            if (current is UnsatisfiedLinkError || current is ExceptionInInitializerError) {
                return EmbeddingResult.Unavailable("native_runtime_unavailable")
            }
            current = current.cause
            depth += 1
        }
        return EmbeddingResult.Failed("session_create_failed")
    }

    private fun validateAndNormalize(raw: FloatArray): VectorCheck {
        if (raw.size != dim) return VectorCheck.Invalid("dimension_mismatch")
        var normSquared = 0.0
        for (value in raw) {
            if (!value.isFinite()) return VectorCheck.Invalid("invalid_vector")
            normSquared += value.toDouble() * value.toDouble()
        }
        if (!normSquared.isFinite() || normSquared <= 0.0) return VectorCheck.Invalid("invalid_vector")
        val inv = (1.0 / sqrt(normSquared)).toFloat()
        val normalized = FloatArray(raw.size)
        for (index in raw.indices) {
            val value = (raw[index] * inv).toFloat()
            if (!value.isFinite()) return VectorCheck.Invalid("invalid_vector")
            normalized[index] = value
        }
        return VectorCheck.Valid(normalized)
    }

    private data class ModelFilesKey(
        val modelPath: String,
        val vocabPath: String,
        val modelLength: Long,
        val vocabLength: Long,
        val modelLastModified: Long,
        val vocabLastModified: Long,
        val dimension: Int,
        val maxSequenceLength: Int,
        val poolingMode: Int,
    ) {
        companion object {
            fun of(files: InstalledEmbeddingModelFiles): ModelFilesKey = ModelFilesKey(
                modelPath = runCatching { files.modelFile.canonicalPath }.getOrDefault(files.modelFile.absolutePath),
                vocabPath = runCatching { files.vocabFile.canonicalPath }.getOrDefault(files.vocabFile.absolutePath),
                modelLength = files.modelFile.length(),
                vocabLength = files.vocabFile.length(),
                modelLastModified = files.modelFile.lastModified(),
                vocabLastModified = files.vocabFile.lastModified(),
                dimension = files.dimension,
                maxSequenceLength = files.maxSequenceLength,
                poolingMode = files.poolingMode,
            )
        }
    }

    private data class SessionReady(
        val session: NativeOrtEmbedderSession? = null,
        val poolingMode: Int = NativeOrtEmbedderSession.POOLING_CLS,
        val failure: EmbeddingResult? = null,
    )

    private sealed class VectorCheck {
        data class Valid(val vector: FloatArray) : VectorCheck()
        data class Invalid(val reason: String) : VectorCheck()
    }

    companion object {
        const val DEFAULT_MODEL_ID: String = EmbeddingProviderResolver.LOCAL_EMBEDDING_MODEL_ID
        const val DEFAULT_DIM = 512
        const val DEFAULT_MAX_CHARS = 8000
        const val DEFAULT_PROVIDER_ID = "on_device_ort"
    }
}
