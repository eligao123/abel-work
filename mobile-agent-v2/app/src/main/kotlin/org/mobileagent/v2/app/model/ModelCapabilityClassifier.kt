package org.mobileagent.v2.app.model

import org.mobileagent.v2.app.voice.VoiceJson
import java.util.Locale

enum class ModelSlot(val label: String) {
    SLOW_BRAIN("慢脑控机"),
    CASCADE("级联纯对话"),
    REALTIME("实时语音"),
}

data class DiscoveredModel(val id: String, val supportedGenerationMethods: Set<String> = emptySet())

data class ModelCandidate(val model: DiscoveredModel, val isThinking: Boolean) {
    val id: String get() = model.id
    val label: String
        get() = if (isThinking) "$id · ⚠ 思考耗时较长，优先选常规指令模型" else id
}

data class ModelCandidates(
    val slowBrain: List<ModelCandidate> = emptyList(),
    val cascade: List<ModelCandidate> = emptyList(),
    val realtime: List<ModelCandidate> = emptyList(),
    val realtimeHint: String? = null,
) {
    operator fun get(slot: ModelSlot): List<ModelCandidate> = when (slot) {
        ModelSlot.SLOW_BRAIN -> slowBrain
        ModelSlot.CASCADE -> cascade
        ModelSlot.REALTIME -> realtime
    }
}

object ModelCapabilityClassifier {
    fun parse(provider: ModelProviderPreset, json: String): List<DiscoveredModel> {
        val isGemini = provider == ModelProviderPreset.GEMINI
        val root = VoiceJson.parseObject(json) ?: throw IllegalArgumentException("invalid model list")
        val models = root[if (isGemini) "models" else "data"] as? List<*>
            ?: throw IllegalArgumentException("invalid model list")
        return models.mapNotNull { entry ->
            val item = entry as? Map<*, *> ?: return@mapNotNull null
            val rawId = (item[if (isGemini) "name" else "id"] as? String)?.trim() ?: return@mapNotNull null
            val id = if (isGemini) rawId.removePrefix("models/") else rawId
            if (!isModelId(id)) return@mapNotNull null
            val methods = if (isGemini) {
                (item["supportedGenerationMethods"] as? List<*>).orEmpty().filterIsInstance<String>().toSet()
            } else emptySet()
            DiscoveredModel(id, methods)
        }
    }

    fun classify(provider: ModelProviderPreset, models: List<DiscoveredModel>): ModelCandidates {
        val unique = models.asSequence()
            .map { model -> model.copy(id = model.id.trim()) }
            .filter { it.id.isNotEmpty() && isModelId(it.id) }
            .filterNot { isNoiseModel(it.id) }
            .distinctBy { canonicalModelId(it.id) }
            .toList()
        val realtime = unique.filter {
            when (provider) {
                ModelProviderPreset.GEMINI -> "bidiGenerateContent" in it.supportedGenerationMethods
                ModelProviderPreset.OPENAI, ModelProviderPreset.DASHSCOPE -> REALTIME.containsMatchIn(it.id)
                else -> false
            }
        }.map(::candidate).sortedBy { it.id }
        val chat = unique.filter {
            if (provider == ModelProviderPreset.GEMINI) "generateContent" in it.supportedGenerationMethods
            else !REALTIME.containsMatchIn(it.id)
        }.map(::candidate)
        return ModelCandidates(
            slowBrain = chat.sortedWith(compareBy<ModelCandidate> { it.isThinking }.thenBy { it.id }),
            cascade = chat.sortedWith(
                compareBy<ModelCandidate> { it.isThinking }
                    .thenByDescending { FAST.containsMatchIn(it.id) }.thenBy { it.id },
            ),
            realtime = realtime,
            realtimeHint = ModelProviderPreset.NO_REALTIME_ENDPOINT_HINT.takeIf { provider.realtimeWsUrl == null },
        )
    }

    fun isModelId(value: String): Boolean = MODEL_ID.matches(value)

    internal fun isThinkingModel(value: String): Boolean = THINKING.containsMatchIn(value)

    private fun candidate(model: DiscoveredModel) = ModelCandidate(model, isThinkingModel(model.id))

    private fun canonicalModelId(value: String): String = value
        .lowercase(Locale.ROOT)
        .removePrefix("models/")

    private fun isNoiseModel(value: String): Boolean = NOISE.containsMatchIn(value)

    private val MODEL_ID = Regex("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,255}")
    private val NOISE = Regex(
        "embedding|rerank|whisper|(?:^|[-_/.])(?:tts|embed)(?:[-_/.]|$)|dall[-_.]?e|flux|moderation|" +
            "audio-preview|(?:^|[-_/.])(?:asr|transcribe|image|imagen|veo|sora|diffusion|" +
            "text-to-speech|speech-to-text)(?:[-_/.]|$)",
        RegexOption.IGNORE_CASE,
    )
    private val REALTIME = Regex("(?:^|[-_/.])realtime(?:[-_/.]|$)", RegexOption.IGNORE_CASE)
    private val THINKING = Regex(
        "reasoner|thinking|gemini[-_.]2\\.5|qwen[-_.]?3|glm[-_.]4\\.5|deepseek[-_.]r1|" +
            "(?:^|[-_/.])(?:r1|o1|o3|o4|qwq)(?:[-_/.]|$)",
        RegexOption.IGNORE_CASE,
    )
    private val FAST = Regex("(?:^|[-_/.])(?:flash|turbo|mini|lite|chat)", RegexOption.IGNORE_CASE)
}
