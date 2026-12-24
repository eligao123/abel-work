package org.mobileagent.v2.app.rag

/** Unified embedding contract shared by BYOK, on-device offline, and host-side providers. */
interface EmbeddingProvider {
    val providerId: String
    val modelId: String
    val dim: Int
    val maxChars: Int
    val isOffline: Boolean

    /** Must never throw raw network/parsing exceptions to callers. */
    fun embedBatch(texts: List<String>): EmbeddingResult
}

sealed class EmbeddingResult {
    data class Success(val vectors: List<FloatArray>, val dim: Int) : EmbeddingResult()
    data class Unavailable(val reason: String) : EmbeddingResult()
    data class Failed(val reason: String) : EmbeddingResult()
}

/**
 * BYOK embedding configuration. Runtime consumers must use effectiveTimeoutMs and
 * effectiveMaxBatchSize so out-of-range inputs are clamped instead of failing.
 */
data class EmbeddingConfig(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val model: String = "",
    val apiKey: String = "",
    val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    val maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE,
    val reusePrimaryAuth: Boolean = true,
    val providerMode: EmbeddingProviderMode = if (enabled) EmbeddingProviderMode.REMOTE_BYOK else EmbeddingProviderMode.DISABLED,
) {
    val effectiveTimeoutMs: Int
        get() = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)

    val effectiveMaxBatchSize: Int
        get() = maxBatchSize.coerceIn(MIN_BATCH_SIZE, MAX_BATCH_SIZE)

    /**
     * Transient UI metadata populated by EncryptedConfigStore.loadEmbeddingConfig().
     * Null/default outside the store and excluded from data-class equality.
     */
    var primaryBaseUrl: String = ""
        private set
    var primaryBaseUrlHost: String = ""
        private set

    /** Transient one-shot request flag used by the settings card's explicit key-clear action. */
    var clearStoredApiKey: Boolean = false

    fun withPrimaryEndpoint(rawBaseUrl: String, hostLabel: String): EmbeddingConfig {
        primaryBaseUrl = rawBaseUrl.trim()
        primaryBaseUrlHost = hostLabel.trim()
        return this
    }

    fun normalized(): EmbeddingConfig = copy(
        timeoutMs = effectiveTimeoutMs,
        maxBatchSize = effectiveMaxBatchSize,
    ).also {
        it.primaryBaseUrl = primaryBaseUrl
        it.primaryBaseUrlHost = primaryBaseUrlHost
    }

    override fun toString(): String =
        "EmbeddingConfig(enabled=$enabled, baseUrl=$baseUrl, model=$model, apiKey=***, " +
            "timeoutMs=$timeoutMs, maxBatchSize=$maxBatchSize, reusePrimaryAuth=$reusePrimaryAuth, providerMode=$providerMode)"

    companion object {
        const val DEFAULT_TIMEOUT_MS = 8000
        const val MIN_TIMEOUT_MS = 1000
        const val MAX_TIMEOUT_MS = 30000
        const val DEFAULT_MAX_BATCH_SIZE = 16
        const val MIN_BATCH_SIZE = 1
        const val MAX_BATCH_SIZE = 64
    }
}
