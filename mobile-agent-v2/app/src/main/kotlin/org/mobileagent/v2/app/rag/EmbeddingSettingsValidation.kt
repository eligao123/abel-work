package org.mobileagent.v2.app.rag

import java.net.URI
import java.util.Locale

/** Pure validation for the independent embedding BYOK settings card. */
data class EmbeddingSettingsValidation(
    val baseUrlError: String? = null,
    val modelError: String? = null,
    val apiKeyError: String? = null,
) {
    val isValid: Boolean
        get() = baseUrlError == null && modelError == null && apiKeyError == null

    val firstError: String?
        get() = baseUrlError ?: modelError ?: apiKeyError
}

object EmbeddingSettingsValidator {
    const val REMOTE_HTTP_ERROR = "远程地址必须使用 HTTPS（仅本机 loopback 可使用 HTTP）"
    const val INVALID_BASE_URL_ERROR = "请输入有效的 Base URL（如 https://api.openai.com/v1）"
    const val REQUIRED_BASE_URL_ERROR = "开启语义向量检索时必须填写 Base URL"
    const val REQUIRED_MODEL_ERROR = "开启语义向量检索时必须填写 Model"
    const val REQUIRED_PRIMARY_BASE_URL_ERROR = "复用主文本模型时，主文本模型 Base URL 未配置"

    fun validate(
        providerMode: EmbeddingProviderMode,
        baseUrl: String,
        model: String,
        apiKey: String,
        reusePrimaryAuth: Boolean = false,
        primaryBaseUrl: String = "",
    ): EmbeddingSettingsValidation {
        if (providerMode == EmbeddingProviderMode.REMOTE_BYOK) {
            return validate(
                enabled = true,
                baseUrl = baseUrl,
                model = model,
                apiKey = apiKey,
                reusePrimaryAuth = reusePrimaryAuth,
                primaryBaseUrl = primaryBaseUrl,
            )
        }
        // DISABLED / LOCAL_OFFLINE never block on blank or stale BYOK fields; only reject
        // control characters so persisted values stay safe while BYOK forms are collapsed.
        val baseUrlError = if (baseUrl.any(Char::isISOControl)) "Base URL 不能包含控制字符" else null
        val modelError = if (model.any(Char::isISOControl)) "Model 不能包含控制字符" else null
        val apiKeyError = if (apiKey.any(Char::isISOControl)) "API Key 不能包含控制字符" else null
        return EmbeddingSettingsValidation(baseUrlError, modelError, apiKeyError)
    }

    fun validate(
        enabled: Boolean,
        baseUrl: String,
        model: String,
        apiKey: String,
        reusePrimaryAuth: Boolean = false,
        primaryBaseUrl: String = "",
    ): EmbeddingSettingsValidation {
        val cleanBase = baseUrl.trim()
        val cleanModel = model.trim()
        val baseUrlError = if (reusePrimaryAuth) {
            if (enabled) validatePrimaryBaseUrl(primaryBaseUrl, required = true) else null
        } else {
            when {
                baseUrl.any(Char::isISOControl) -> "Base URL 不能包含控制字符"
                cleanBase.isEmpty() -> if (enabled) REQUIRED_BASE_URL_ERROR else null
                else -> validateBaseUrl(cleanBase)
            }
        }
        val modelError = when {
            model.any(Char::isISOControl) -> "Model 不能包含控制字符"
            cleanModel.isEmpty() -> if (enabled) REQUIRED_MODEL_ERROR else null
            else -> null
        }
        val apiKeyError = if (apiKey.any(Char::isISOControl)) "API Key 不能包含控制字符" else null
        return EmbeddingSettingsValidation(baseUrlError, modelError, apiKeyError)
    }

    /** Returns null for a blank value; use [validate] for required checks while enabled. */
    fun baseUrlError(raw: String): String? {
        if (raw.any(Char::isISOControl)) return "Base URL 不能包含控制字符"
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        return validateBaseUrl(clean)
    }

    fun primaryBaseUrlError(raw: String, required: Boolean = true): String? =
        validatePrimaryBaseUrl(raw, required)

    private fun validatePrimaryBaseUrl(raw: String, required: Boolean): String? {
        if (raw.any(Char::isISOControl)) return "主文本模型 Base URL 不能包含控制字符"
        val clean = raw.trim()
        if (clean.isEmpty()) return if (required) REQUIRED_PRIMARY_BASE_URL_ERROR else null
        return validateBaseUrl(clean)
    }

    private fun validateBaseUrl(clean: String): String? {
        val uri = runCatching { URI(clean) }.getOrNull() ?: return INVALID_BASE_URL_ERROR
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return INVALID_BASE_URL_ERROR
        if (scheme != "https" && scheme != "http") return INVALID_BASE_URL_ERROR
        val host = uri.host?.trim()?.takeIf { it.isNotEmpty() } ?: return INVALID_BASE_URL_ERROR
        if (!uri.userInfo.isNullOrEmpty()) return INVALID_BASE_URL_ERROR
        if (!host.none(Char::isISOControl)) return INVALID_BASE_URL_ERROR
        if (scheme == "http" && !isLoopbackHost(host)) return REMOTE_HTTP_ERROR
        return null
    }

    private fun isLoopbackHost(rawHost: String): Boolean {
        val normalized = rawHost.trim().trimStart('[').trimEnd(']').lowercase(Locale.ROOT)
        return normalized == "127.0.0.1" || normalized == "localhost" || normalized == "::1"
    }
}
