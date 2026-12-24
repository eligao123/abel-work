package org.mobileagent.v2.app.rag

import org.mobileagent.v2.app.EncryptedConfigStore
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Effective embedding endpoint resolution result. Reasons never include credentials. */
sealed class EmbeddingResolution {
    abstract val config: EmbeddingConfig

    data class Ready(
        override val config: EmbeddingConfig,
        val reusedPrimaryAuth: Boolean,
    ) : EmbeddingResolution()

    data class Unavailable(
        override val config: EmbeddingConfig,
        val reason: String,
    ) : EmbeddingResolution()
}

/**
 * Resolves independent BYOK embedding settings into an effective endpoint.
 * When reuse-primary-auth is enabled the primary chat endpoint/key is inherited and
 * dialogue suffixes such as /chat/completions or /responses are stripped.
 */
object EmbeddingConfigResolver {
    const val REASON_DISABLED = "disabled"
    const val REASON_BASE_URL_MISSING = "base_url_missing"
    const val REASON_MODEL_MISSING = "model_missing"
    const val REASON_INVALID_BASE_URL = "invalid_base_url"
    const val REASON_INSECURE_HTTP = "insecure_http_endpoint"
    const val REASON_API_KEY_MISSING = "api_key_missing"
    const val COOLDOWN_REASON = "embedding_endpoint_unsupported_cooldown"

    private val DIALOGUE_SUFFIXES = listOf(
        "/chat/completions",
        "/completions",
        "/responses",
        "/messages",
    )

    fun resolve(
        settings: EncryptedConfigStore.CloudSettings,
        cooldown: EmbeddingEndpointCooldown = EmbeddingEndpointCooldown.GLOBAL,
    ): EmbeddingResolution {
        val reuse = settings.embeddingReusePrimaryAuth
        val rawBase = if (reuse) settings.baseUrl.trim() else settings.embeddingBaseUrl.trim()
        val key = if (reuse) settings.apiKey.orEmpty().trim() else settings.embeddingApiKey.trim()
        val model = settings.embeddingModel.trim()
        val enabled = when (settings.embeddingProviderMode) {
            EmbeddingProviderMode.REMOTE_BYOK -> true
            EmbeddingProviderMode.DISABLED -> false
            EmbeddingProviderMode.LOCAL_OFFLINE -> settings.embeddingEnabled
        }
        val config = EmbeddingConfig(
            enabled = enabled,
            baseUrl = normalizeBaseUrl(rawBase),
            model = model,
            apiKey = key,
            timeoutMs = settings.embeddingTimeoutMs,
            maxBatchSize = settings.embeddingMaxBatchSize,
            reusePrimaryAuth = reuse,
            providerMode = settings.embeddingProviderMode,
        ).normalized().withPrimaryEndpoint(settings.baseUrl, primaryHostLabel(settings.baseUrl))
        return validate(config, cooldown, reusedPrimaryAuth = reuse)
    }

    /** Resolves a standalone effective config (mostly for tests and injected local providers). */
    fun resolve(
        config: EmbeddingConfig,
        cooldown: EmbeddingEndpointCooldown = EmbeddingEndpointCooldown.GLOBAL,
    ): EmbeddingResolution {
        val normalized = config.normalized().copy(
            baseUrl = normalizeBaseUrl(config.baseUrl),
            model = config.model.trim(),
            apiKey = config.apiKey.trim(),
            reusePrimaryAuth = false,
        )
        return validate(normalized, cooldown, reusedPrimaryAuth = false)
    }

    private fun validate(
        config: EmbeddingConfig,
        cooldown: EmbeddingEndpointCooldown,
        reusedPrimaryAuth: Boolean,
    ): EmbeddingResolution {
        if (!config.enabled) return EmbeddingResolution.Unavailable(config, REASON_DISABLED)
        if (config.baseUrl.isBlank()) return EmbeddingResolution.Unavailable(config, REASON_BASE_URL_MISSING)
        if (config.baseUrl.any(Char::isISOControl)) return EmbeddingResolution.Unavailable(config, REASON_INVALID_BASE_URL)
        val uri = runCatching { URI(config.baseUrl) }.getOrNull()
            ?: return EmbeddingResolution.Unavailable(config, REASON_INVALID_BASE_URL)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
            ?: return EmbeddingResolution.Unavailable(config, REASON_INVALID_BASE_URL)
        val host = uri.host?.trim()?.trimStart('[')?.trimEnd(']')?.takeIf { it.isNotEmpty() }
            ?: return EmbeddingResolution.Unavailable(config, REASON_INVALID_BASE_URL)
        if (!uri.userInfo.isNullOrEmpty()) return EmbeddingResolution.Unavailable(config, REASON_INVALID_BASE_URL)
        if (scheme != "https" && scheme != "http") return EmbeddingResolution.Unavailable(config, REASON_INVALID_BASE_URL)
        if (config.model.isBlank()) return EmbeddingResolution.Unavailable(config, REASON_MODEL_MISSING)
        val loopback = isLoopbackHost(host)
        if (scheme == "http" && !loopback) {
            return EmbeddingResolution.Unavailable(config, REASON_INSECURE_HTTP)
        }
        if (!loopback && config.apiKey.isBlank()) {
            return EmbeddingResolution.Unavailable(config, REASON_API_KEY_MISSING)
        }
        if (cooldown.isCooling(config.baseUrl, config.model)) {
            return EmbeddingResolution.Unavailable(config, COOLDOWN_REASON)
        }
        return EmbeddingResolution.Ready(config, reusedPrimaryAuth)
    }

    /** Removes dialogue-only path suffixes while keeping /v1, custom path and query intact. */
    fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.any(Char::isISOControl)) return trimmed
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return trimmed
        val host = uri.host?.trim()?.trimStart('[')?.trimEnd(']')?.takeIf { it.isNotEmpty() } ?: return trimmed
        if (!uri.userInfo.isNullOrEmpty()) return trimmed
        val hostPart = if (host.contains(':')) "[$host]" else host
        val portPart = if (uri.port >= 0) ":${uri.port}" else ""
        val rawPath = (uri.rawPath ?: "").replace(Regex("/{2,}"), "/").trimEnd('/')
        var path = rawPath
        for (suffix in DIALOGUE_SUFFIXES) {
            if (path.endsWith(suffix)) {
                path = path.removeSuffix(suffix).trimEnd('/')
                break
            }
        }
        val queryPart = if (!uri.rawQuery.isNullOrEmpty()) "?${uri.rawQuery}" else ""
        return "$scheme://$hostPart$portPart$path$queryPart"
    }

    /** Host-only label safe to show in the settings card; never returns keys or full paths. */
    fun primaryHostLabel(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "未配置"
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return "未配置"
        val host = uri.host?.trim()?.trimStart('[')?.trimEnd(']')?.takeIf { it.isNotEmpty() } ?: return "未配置"
        return host
    }

    fun isLoopbackHost(rawHost: String): Boolean {
        val normalized = rawHost.trim().trimStart('[').trimEnd(']').lowercase(Locale.ROOT)
        return normalized == "127.0.0.1" || normalized == "localhost" || normalized == "::1"
    }
}

/**
 * In-memory cooldown dedicated to 404/405/501 unsupported embedding endpoints.
 * Keyed by normalized base URL + model so changing either starts a fresh probe.
 */
class EmbeddingEndpointCooldown(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val deadlines = ConcurrentHashMap<String, Long>()

    fun isCooling(baseUrl: String, model: String): Boolean {
        val key = key(baseUrl, model)
        val until = deadlines[key] ?: return false
        if (clock() >= until) {
            deadlines.remove(key, until)
            return false
        }
        return true
    }

    fun record(baseUrl: String, model: String) {
        deadlines[key(baseUrl, model)] = clock() + ttlMs.coerceAtLeast(1L)
    }

    fun invalidate(baseUrl: String, model: String) {
        deadlines.remove(key(baseUrl, model))
    }

    fun clear() {
        deadlines.clear()
    }

    private fun key(baseUrl: String, model: String): String =
        EmbeddingConfigResolver.normalizeBaseUrl(baseUrl).lowercase(Locale.ROOT) + "\n" + model.trim()

    companion object {
        const val DEFAULT_TTL_MS = 10 * 60 * 1000L
        val GLOBAL = EmbeddingEndpointCooldown()
    }
}

internal class UnavailableEmbeddingProvider(
    private val config: EmbeddingConfig,
    private val reason: String,
) : EmbeddingProvider {
    override val providerId: String = "byok_http_unavailable"
    override val modelId: String = config.model.trim()
    override val dim: Int = 0
    override val maxChars: Int = ByokHttpEmbeddingProvider.DEFAULT_MAX_CHARS
    override val isOffline: Boolean = false

    override fun embedBatch(texts: List<String>): EmbeddingResult =
        EmbeddingResult.Unavailable(reason)
}
