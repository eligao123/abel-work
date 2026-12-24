package org.mobileagent.v2.app.rag

import java.io.Closeable
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal interface OrtEmbedderNativeApi {
    fun probeRuntime(): String

    fun createSession(modelPath: String, intraThreads: Int): Long

    fun embed(
        handle: Long,
        inputIds: LongArray,
        attentionMask: LongArray,
        tokenTypeIds: LongArray?,
        poolingMode: Int,
    ): FloatArray

    fun closeSession(handle: Long)
}

internal object JniOrtEmbedderNativeApi : OrtEmbedderNativeApi {
    private val loadLock = Any()

    @Volatile
    private var loaded = false

    @Volatile
    private var onnxRuntimePreloadError: UnsatisfiedLinkError? = null

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            onnxRuntimePreloadError = null
            try {
                System.loadLibrary("onnxruntime")
            } catch (error: UnsatisfiedLinkError) {
                onnxRuntimePreloadError = error
            }
            try {
                System.loadLibrary("abel_embed_jni")
            } catch (error: UnsatisfiedLinkError) {
                onnxRuntimePreloadError?.let { error.addSuppressed(it) }
                throw IllegalStateException("Native embedding library is unavailable", error)
            }
            loaded = true
        }
    }

    override fun probeRuntime(): String {
        ensureLoaded()
        val nativeResult = nativeProbeOrtRuntime()
        if (nativeResult.isNullOrEmpty()) {
            return "ERR: [E_RUNTIME] native probe returned an empty result"
        }
        val preloadError = onnxRuntimePreloadError
        if (nativeResult.startsWith("ERR:") && preloadError != null) {
            val detail = preloadError.message ?: preloadError.javaClass.simpleName
            return "$nativeResult (onnxruntime preload failed: $detail)"
        }
        return nativeResult
    }

    override fun createSession(modelPath: String, intraThreads: Int): Long {
        ensureLoaded()
        val handle = nativeCreateSession(modelPath, intraThreads)
        if (handle <= 0L) {
            throw IllegalStateException("Native embedding session creation returned an invalid handle")
        }
        return handle
    }

    override fun embed(
        handle: Long,
        inputIds: LongArray,
        attentionMask: LongArray,
        tokenTypeIds: LongArray?,
        poolingMode: Int,
    ): FloatArray {
        ensureLoaded()
        return nativeEmbed(handle, inputIds, attentionMask, tokenTypeIds, poolingMode)
    }

    override fun closeSession(handle: Long) {
        if (handle <= 0L) return
        ensureLoaded()
        nativeCloseSession(handle)
    }

    private external fun nativeProbeOrtRuntime(): String?

    private external fun nativeCreateSession(modelPath: String, intraThreads: Int): Long

    private external fun nativeEmbed(
        handle: Long,
        inputIds: LongArray,
        attentionMask: LongArray,
        tokenTypeIds: LongArray?,
        poolingMode: Int,
    ): FloatArray

    private external fun nativeCloseSession(handle: Long)
}

/**
 * Thread-safe wrapper around one native ONNX Runtime embedding session.
 *
 * Embedding calls hold the read lock for the duration of the native call while
 * close() acquires the write lock, so a native handle is never destroyed while
 * another thread is still executing inference. Repeated close() calls are
 * idempotent. After close(), every embed() call fails with
 * IllegalStateException without touching native code.
 */
internal class NativeOrtEmbedderSession(
    private val nativeApi: OrtEmbedderNativeApi,
    modelPath: String,
    intraThreads: Int = DEFAULT_INTRA_THREADS,
) : Closeable {
    private val lock = ReentrantReadWriteLock()
    private var handle: Long

    @Volatile
    private var closed: Boolean = false

    init {
        require(modelPath.isNotBlank()) { "modelPath must not be blank" }
        val effectiveThreads = clampIntraThreads(intraThreads)
        val created = nativeApi.createSession(modelPath, effectiveThreads)
        if (created <= 0L) {
            throw IllegalStateException("Native embedding session creation returned an invalid handle")
        }
        handle = created
    }

    constructor(modelPath: String) : this(JniOrtEmbedderNativeApi, modelPath, DEFAULT_INTRA_THREADS)

    constructor(modelPath: String, intraThreads: Int) : this(JniOrtEmbedderNativeApi, modelPath, intraThreads)

    val isClosed: Boolean
        get() = closed

    /**
     * Runs one embedding request. Returns a finite, non-empty float vector in
     * the model's native dimension. Callers remain responsible for validating
     * the expected dimension and for any model-specific tokenization.
     */
    fun embed(
        inputIds: LongArray,
        attentionMask: LongArray,
        tokenTypeIds: LongArray? = null,
        poolingMode: Int = POOLING_CLS,
    ): FloatArray = lock.read {
        if (closed || handle <= 0L) {
            throw IllegalStateException("Native embedding session is closed")
        }
        validateEmbedInputs(inputIds, attentionMask, tokenTypeIds, poolingMode)
        val vector = nativeApi.embed(handle, inputIds, attentionMask, tokenTypeIds, poolingMode)
        validateEmbedOutput(vector)
        vector
    }

    override fun close() {
        val handleToClose = lock.write {
            if (closed) {
                0L
            } else {
                closed = true
                val previous = handle
                handle = 0L
                previous
            }
        }
        if (handleToClose > 0L) {
            nativeApi.closeSession(handleToClose)
        }
    }

    private fun validateEmbedInputs(
        inputIds: LongArray,
        attentionMask: LongArray,
        tokenTypeIds: LongArray?,
        poolingMode: Int,
    ) {
        require(inputIds.isNotEmpty()) { "inputIds must not be empty" }
        require(inputIds.size <= MAX_SEQ_LEN) {
            "sequence length ${inputIds.size} exceeds maximum $MAX_SEQ_LEN"
        }
        require(attentionMask.size == inputIds.size) {
            "attentionMask length ${attentionMask.size} does not match inputIds length ${inputIds.size}"
        }
        if (tokenTypeIds != null) {
            require(tokenTypeIds.size == inputIds.size) {
                "tokenTypeIds length ${tokenTypeIds.size} does not match inputIds length ${inputIds.size}"
            }
        }
        require(poolingMode == POOLING_CLS || poolingMode == POOLING_MEAN) {
            "poolingMode must be $POOLING_CLS (CLS) or $POOLING_MEAN (MEAN), got $poolingMode"
        }
    }

    private fun validateEmbedOutput(vector: FloatArray) {
        if (vector.isEmpty()) {
            throw IllegalStateException("Native embedding vector is empty")
        }
        if (vector.size > MAX_EMBEDDING_DIM) {
            throw IllegalStateException("Native embedding dimension ${vector.size} exceeds maximum $MAX_EMBEDDING_DIM")
        }
        for (value in vector) {
            if (!value.isFinite()) {
                throw IllegalStateException("Native embedding vector contains a non-finite value")
            }
        }
    }

    companion object {
        const val MAX_SEQ_LEN = 512
        const val MAX_EMBEDDING_DIM = 8192
        const val POOLING_CLS = 0
        const val POOLING_MEAN = 1
        const val DEFAULT_INTRA_THREADS = 2
        const val MAX_INTRA_THREADS = 4

        fun clampIntraThreads(intraThreads: Int): Int = when {
            intraThreads <= 0 -> DEFAULT_INTRA_THREADS
            intraThreads > MAX_INTRA_THREADS -> MAX_INTRA_THREADS
            else -> intraThreads
        }
    }
}
