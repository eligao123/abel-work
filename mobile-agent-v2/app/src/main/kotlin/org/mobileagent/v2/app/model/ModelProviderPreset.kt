package org.mobileagent.v2.app.model

import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.EncryptedConfigStore.CloudSettings
import org.mobileagent.v2.app.voice.VoiceUserSettings
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import java.net.URI

enum class ModelProviderPreset(
    val id: String,
    val label: String,
    val baseUrl: String,
    val defaultModel: String,
    val realtimeWsUrl: String? = null,
    val realtimeEngine: VoiceEngineKind? = null,
    val defaultRealtimeModel: String = "",
) {
    GEMINI(
        "gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "",
        VoiceUserSettings.GEMINI_LIVE_DEFAULT_URL, VoiceEngineKind.GEMINI_LIVE,
    ),
    DASHSCOPE(
        "dashscope", "阿里云百炼 DashScope", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus",
        VoiceUserSettings.DASHSCOPE_QWEN_OMNI_URL, VoiceEngineKind.OPENAI_REALTIME_COMPAT,
        VoiceUserSettings.DASHSCOPE_QWEN_OMNI_MODEL,
    ),
    OPENAI(
        "openai", "OpenAI 官方", "https://api.openai.com/v1", "gpt-4o-mini",
        VoiceUserSettings.OPENAI_REALTIME_URL, VoiceEngineKind.OPENAI_REALTIME_COMPAT, "gpt-realtime",
    ),
    DEEPSEEK("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
    SILICONFLOW("siliconflow", "硅基流动", "https://api.siliconflow.cn/v1", ""),
    CUSTOM("custom", "自定义 OpenAI 兼容中转", "", ""),
    ;

    fun modelsEndpoint(configuredBaseUrl: String): URI {
        val base = CloudSlowBrainProtocol.requireHttpsEndpoint(configuredBaseUrl)
        require(base.rawQuery == null)
        return if (this == GEMINI) URI("https://${base.rawAuthority}/v1beta/models")
        else CloudSlowBrainProtocol.modelsEndpoint(configuredBaseUrl)
    }

    fun discoveryHeaders(apiKey: String): Map<String, String> =
        if (this == GEMINI) mapOf("x-goog-api-key" to apiKey) else bearerHeaders(apiKey)

    companion object {
        const val NO_REALTIME_ENDPOINT_HINT = "当前服务商未提供实时语音 WSS"

        fun fromId(id: String): ModelProviderPreset? = entries.firstOrNull { it.id == id }

        fun forLegacyBaseUrl(url: String): ModelProviderPreset {
            val endpoint = CloudSlowBrainProtocol.chatCompletionsEndpoint(url)
            return entries.firstOrNull { preset ->
                preset != CUSTOM && CloudSlowBrainProtocol.chatCompletionsEndpoint(preset.baseUrl) == endpoint
            } ?: CUSTOM
        }

        fun bearerHeaders(apiKey: String): Map<String, String> = mapOf("Authorization" to "Bearer $apiKey")
    }
}

data class ProviderModelSettings(
    val provider: ModelProviderPreset = ModelProviderPreset.OPENAI,
    val baseUrl: String = provider.baseUrl,
    val slowModel: String = provider.defaultModel,
    val cascadeModel: String = provider.defaultModel,
    val realtimeModel: String = provider.defaultRealtimeModel,
    val apiKey: String? = null,
    val primaryModel: String = slowModel,
) {
    fun withPrimaryModel(id: String): ProviderModelSettings =
        copy(
            primaryModel = id,
            slowModel = slowModel.takeUnless { it.isBlank() || it == primaryModel } ?: id,
            cascadeModel = cascadeModel.takeUnless { it.isBlank() || it == primaryModel } ?: id,
        )

    override fun toString() = "ProviderModelSettings(provider=${provider.id}, keyPresent=${!apiKey.isNullOrBlank()})"
}

internal fun ProviderModelSettings.hasProviderRealtimeModel(): Boolean =
    provider.realtimeWsUrl != null && ModelCapabilityClassifier.isModelId(realtimeModel)

internal fun CloudSettings.usesProviderVoice(): Boolean =
    useProviderVoice && (provider.realtimeWsUrl != null || realtimeModel.isNotBlank())

internal fun resolveEffectiveVoiceSettings(
    voiceSettings: VoiceUserSettings,
    cloudSettings: CloudSettings?,
): VoiceUserSettings =
    if (cloudSettings?.usesProviderVoice() == true) voiceSettings.withProvider(cloudSettings.providerSettings())
    else voiceSettings

internal fun VoiceUserSettings.withProvider(settings: ProviderModelSettings): VoiceUserSettings {
    val ws = settings.provider.realtimeWsUrl
    val key = settings.apiKey.orEmpty().takeIf(ModelDiscoveryService::isValidKey)
    val engine = settings.provider.realtimeEngine
    if (ws == null || key == null || engine == null || !ModelCapabilityClassifier.isModelId(settings.realtimeModel) ||
        settings.realtimeModel.contains(key)
    ) return copy(priorityOrder = listOf(VoiceEngineKind.CASCADE_FALLBACK), openAiApiKey = "", geminiApiKey = "")
    val preferred = listOf(engine, VoiceEngineKind.CASCADE_FALLBACK)
    return if (engine == VoiceEngineKind.GEMINI_LIVE) {
        copy(priorityOrder = preferred, geminiWsUrl = ws, geminiModel = settings.realtimeModel, geminiApiKey = key, openAiApiKey = "")
    } else {
        copy(
            priorityOrder = preferred,
            openAiPresetId = if (settings.provider == ModelProviderPreset.OPENAI) {
                VoiceUserSettings.PRESET_OPENAI_REALTIME_GA
            } else VoiceUserSettings.PRESET_DASHSCOPE_QWEN_OMNI,
            openAiWsUrl = ws,
            openAiModel = settings.realtimeModel,
            openAiApiKey = key,
            geminiApiKey = "",
        )
    }
}
