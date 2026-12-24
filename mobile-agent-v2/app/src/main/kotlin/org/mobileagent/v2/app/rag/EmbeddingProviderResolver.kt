package org.mobileagent.v2.app.rag

import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.model.DefaultLocalModelManifest
import org.mobileagent.v2.app.model.InstalledEmbeddingModelFiles

/** Explicit runtime mode for the memory embedding pipeline. */
enum class EmbeddingProviderMode(val wire: String) {
    DISABLED("disabled"),
    LOCAL_OFFLINE("local_offline"),
    REMOTE_BYOK("remote_byok"),
    ;

    companion object {
        fun fromWire(raw: String?): EmbeddingProviderMode? {
            val clean = raw?.trim() ?: return null
            if (clean.isEmpty()) return null
            return entries.firstOrNull { it.wire.equals(clean, ignoreCase = true) || it.name.equals(clean, ignoreCase = true) }
        }
    }
}

/**
 * Single fail-closed entry point for selecting an embedding provider.
 *
 * - DISABLED always returns null (pure local FTS5 lexical recall).
 * - LOCAL_OFFLINE only builds OnDeviceOrtEmbeddingProvider. Even when valid BYOK
 *   credentials remain stored in EncryptedConfigStore, they are never consulted
 *   and ByokHttpEmbeddingProvider is never constructed as a fallback.
 * - REMOTE_BYOK requires a complete, enabled BYOK configuration; otherwise null.
 */
internal object EmbeddingProviderResolver {
    const val LOCAL_EMBEDDING_MODEL_ID: String = DefaultLocalModelManifest.MODEL_BGE_SMALL_ZH_V1_5_INT8
    const val REASON_LOCAL_MODEL_NOT_INSTALLED = "local_model_not_installed"
    const val REASON_DISABLED = "disabled"

    fun resolve(
        settings: EncryptedConfigStore.CloudSettings,
        cooldown: EmbeddingEndpointCooldown = EmbeddingEndpointCooldown.GLOBAL,
        localModelFilesResolver: (String) -> InstalledEmbeddingModelFiles? = { null },
        nativeApi: OrtEmbedderNativeApi = JniOrtEmbedderNativeApi,
        intraThreads: Int = NativeOrtEmbedderSession.DEFAULT_INTRA_THREADS,
    ): EmbeddingProvider? = when (settings.embeddingProviderMode) {
        EmbeddingProviderMode.DISABLED -> null
        EmbeddingProviderMode.LOCAL_OFFLINE -> resolveLocal(
            localModelFilesResolver = localModelFilesResolver,
            nativeApi = nativeApi,
            intraThreads = intraThreads,
        )
        EmbeddingProviderMode.REMOTE_BYOK -> when (val resolution = EmbeddingConfigResolver.resolve(settings, cooldown)) {
            is EmbeddingResolution.Ready -> ByokHttpEmbeddingProvider(resolution.config)
            is EmbeddingResolution.Unavailable -> null
        }
    }

    fun resolve(
        config: EmbeddingConfig,
        cooldown: EmbeddingEndpointCooldown = EmbeddingEndpointCooldown.GLOBAL,
        localModelFilesResolver: (String) -> InstalledEmbeddingModelFiles? = { null },
        nativeApi: OrtEmbedderNativeApi = JniOrtEmbedderNativeApi,
        intraThreads: Int = NativeOrtEmbedderSession.DEFAULT_INTRA_THREADS,
    ): EmbeddingProvider? = when (config.providerMode) {
        EmbeddingProviderMode.DISABLED -> null
        EmbeddingProviderMode.LOCAL_OFFLINE -> resolveLocal(
            localModelFilesResolver = localModelFilesResolver,
            nativeApi = nativeApi,
            intraThreads = intraThreads,
        )
        EmbeddingProviderMode.REMOTE_BYOK -> when (val resolution = EmbeddingConfigResolver.resolve(config, cooldown)) {
            is EmbeddingResolution.Ready -> ByokHttpEmbeddingProvider(resolution.config)
            is EmbeddingResolution.Unavailable -> null
        }
    }

    private fun resolveLocal(
        localModelFilesResolver: (String) -> InstalledEmbeddingModelFiles?,
        nativeApi: OrtEmbedderNativeApi,
        intraThreads: Int,
    ): EmbeddingProvider? {
        val files = runCatching { localModelFilesResolver(LOCAL_EMBEDDING_MODEL_ID) }.getOrNull() ?: return null
        if (!files.modelFile.isFile || files.modelFile.length() <= 0L) return null
        if (!files.vocabFile.isFile || files.vocabFile.length() <= 0L) return null
        if (files.dimension <= 0) return null
        val modelId = files.modelId.trim().ifEmpty { LOCAL_EMBEDDING_MODEL_ID }
        return OnDeviceOrtEmbeddingProvider(
            modelId = modelId,
            dim = files.dimension,
            nativeApi = nativeApi,
            modelFilesResolver = localModelFilesResolver,
            intraThreads = intraThreads,
        )
    }
}
