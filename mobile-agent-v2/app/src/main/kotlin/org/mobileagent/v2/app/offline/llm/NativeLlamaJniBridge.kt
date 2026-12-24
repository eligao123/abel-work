package org.mobileagent.v2.app.offline.llm

/** Callback used by the optional llama.cpp JNI bridge to stream decoded tokens. */
fun interface NativeTokenCallback {
    fun onToken(token: String)
}

/**
 * Fail-closed JNI bridge for the optional `libabel_llm_jni.so`.
 *
 * The library is loaded once through [runCatching]. If the packaged APK does
 * not include the native library (or the ABI cannot load it), [isNativeAvailable]
 * stays false and every method returns an empty/false result without logging
 * stack traces or crashing the process.
 */
class NativeLlamaJniBridge : OfflineLlmEngine {
    @Volatile
    private var loadedConfig: OfflineLlmConfig? = null

    override val isNativeAvailable: Boolean
        get() = nativeAvailable

    override fun load(config: OfflineLlmConfig): Boolean {
        if (!isNativeAvailable) return false
        val current = loadedConfig
        if (current != null &&
            current.modelId == config.modelId &&
            current.modelFilePath == config.modelFilePath &&
            current.contextTokens == config.contextTokens
        ) {
            return true
        }
        val loaded = runCatching {
            if (current != null) nativeUnload()
            nativeLoad(
                config.modelFilePath,
                config.contextTokens.coerceIn(MIN_CONTEXT_TOKENS, PromptTemplateFormatter.MAX_CONTEXT_TOKENS),
            )
        }.getOrDefault(false)
        loadedConfig = if (loaded) config else null
        return loaded
    }

    override fun unload() {
        loadedConfig = null
        if (!isNativeAvailable) return
        runCatching { nativeUnload() }
    }

    override fun generateStreaming(
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        deadlineNanos: Long,
        isCancelled: () -> Boolean,
        onToken: (String) -> Unit,
    ): OfflineLlmResult {
        val startNanos = System.nanoTime()
        if (!isNativeAvailable || loadedConfig == null) {
            return OfflineLlmResult(text = "", elapsedMs = 0L, cancelled = isCancelled())
        }
        if (isCancelled() || (deadlineNanos > 0L && System.nanoTime() > deadlineNanos)) {
            return OfflineLlmResult(
                text = "",
                elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L,
                cancelled = true,
            )
        }
        val streamed = StringBuilder()
        val callback = NativeTokenCallback { token ->
            if (!isCancelled() && token.isNotEmpty()) {
                streamed.append(token)
                runCatching { onToken(token) }
            }
        }
        val generated = runCatching {
            nativeGenerateStreaming(
                prompt,
                maxTokens.coerceAtLeast(1),
                temperature,
                deadlineNanos,
                callback,
            )
        }.getOrNull()
        val text = generated?.takeIf { it.isNotEmpty() } ?: streamed.toString()
        return OfflineLlmResult(
            text = text,
            promptTokens = estimateTokens(prompt),
            completionTokens = estimateTokens(text),
            elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L,
            cancelled = isCancelled(),
        )
    }

    private fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        return (text.length + 3) / 4
    }

    companion object {
        private const val MIN_CONTEXT_TOKENS = 512

        private val nativeAvailable: Boolean by lazy {
            val loaded = runCatching { System.loadLibrary("abel_llm_jni") }.isSuccess
            if (!loaded) {
                false
            } else {
                runCatching { nativeAvailableBackend() }.getOrDefault(false)
            }
        }

        @JvmStatic
        private external fun nativeLoad(modelPath: String, contextTokens: Int): Boolean

        @JvmStatic
        private external fun nativeUnload()

        @JvmStatic
        private external fun nativeGenerateStreaming(
            prompt: String,
            maxTokens: Int,
            temperature: Float,
            deadlineNanos: Long,
            callback: NativeTokenCallback,
        ): String

        @JvmStatic
        private external fun nativeAvailableBackend(): Boolean
    }
}