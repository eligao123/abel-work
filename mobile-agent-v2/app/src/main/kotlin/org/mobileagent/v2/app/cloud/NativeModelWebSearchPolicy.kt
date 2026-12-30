package org.mobileagent.v2.app.cloud

import java.net.URI
import java.util.Locale

/**
 * Verified official-endpoint dialects for optional native model web search pass-through.
 * Custom relays and providers without a documented compatible-mode parameter are never guessed.
 */
enum class NativeWebSearchDialect(
    val wireField: String,
    val labelZh: String,
) {
    DASHSCOPE_ENABLE_SEARCH("enable_search", "阿里云百炼 DashScope"),
    OPENAI_WEB_SEARCH_OPTIONS("web_search_options", "OpenAI 官方"),
    GEMINI_GOOGLE_SEARCH("google", "Google Gemini"),
}

/**
 * Controls optional pass-through of native model web search for plain direct-answer chats.
 * Deep research (`WEB_RESEARCH`), workstation web tools, proactive watchers, and `includeLocalOnly`
 * sessions never enable this path and always stay on Abel's controlled SSRF + Gate 1 pipeline.
 */
object NativeModelWebSearchPolicy {
    val ALL_WIRE_FIELD_NAMES: Set<String> = setOf("enable_search", "web_search_options", "google")

    private val NON_CHAT_MODEL_MARKERS = listOf("embedding", "whisper", "tts", "rerank")

    fun resolveDialect(endpointUrl: String, model: String): NativeWebSearchDialect? {
        val cleanModel = model.trim().lowercase(Locale.ROOT)
        if (cleanModel.isEmpty() || NON_CHAT_MODEL_MARKERS.any(cleanModel::contains)) {
            return null
        }
        val uri = runCatching { URI(endpointUrl.trim()) }.getOrNull() ?: return null
        val host = uri.host?.trim()?.lowercase(Locale.ROOT)?.removeSuffix(".") ?: return null
        val path = uri.path?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when {
            host == "generativelanguage.googleapis.com" -> NativeWebSearchDialect.GEMINI_GOOGLE_SEARCH
            host == "dashscope.aliyuncs.com" ||
                host == "dashscope-intl.aliyuncs.com" ||
                (host.endsWith(".maas.aliyuncs.com") && path.contains("/compatible-mode")) ->
                NativeWebSearchDialect.DASHSCOPE_ENABLE_SEARCH
            host == "api.openai.com" -> NativeWebSearchDialect.OPENAI_WEB_SEARCH_OPTIONS
            else -> null
        }
    }

    fun applyToRequestFields(
        fields: MutableMap<String, Any?>,
        endpointUrl: String,
        model: String,
        enabled: Boolean,
        supportsNativeWebSearch: Boolean,
    ): NativeWebSearchDialect? {
        if (!enabled || !supportsNativeWebSearch) return null
        if (fields.containsKey("tools")) return null
        val dialect = resolveDialect(endpointUrl, model) ?: return null
        if (fields.containsKey(dialect.wireField)) return null
        when (dialect) {
            NativeWebSearchDialect.DASHSCOPE_ENABLE_SEARCH -> {
                fields["enable_search"] = true
            }
            NativeWebSearchDialect.OPENAI_WEB_SEARCH_OPTIONS -> {
                fields["web_search_options"] = linkedMapOf("search_context_size" to "medium")
            }
            NativeWebSearchDialect.GEMINI_GOOGLE_SEARCH -> {
                fields["google"] = linkedMapOf(
                    "tools" to listOf(
                        linkedMapOf("google_search" to emptyMap<String, Any>()),
                    ),
                )
            }
        }
        return dialect
    }

    fun stripFromFields(fields: MutableMap<String, Any?>) {
        ALL_WIRE_FIELD_NAMES.forEach { fields.remove(it) }
    }

    fun providerSupportSummary(baseUrl: String, model: String): String {
        val dialect = resolveDialect(baseUrl, model)
        return if (dialect != null) {
            "当前端点匹配 ${dialect.labelZh}（字段 ${dialect.wireField}）；若具体模型不支持，会自动无感回退。"
        } else {
            "当前端点/中转暂不盲注非标联网字段；切换至 OpenAI / Gemini / 百炼官方端点时自动生效。"
        }
    }
}
