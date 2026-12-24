package org.mobileagent.v2.app.offline.llm

/** Configuration for the single-resident on-device GGUF chat model. */
data class OfflineLlmConfig(
    val modelId: String,
    val modelFilePath: String,
    val promptTemplate: String = "chatml",
    val contextTokens: Int = 4096,
    val maxOutputTokens: Int = 512,
    val temperature: Float = 0.2f,
    val minRamMb: Int = 3072,
    val minDeviceTotalRamMb: Int = 0,
)

/** User-visible runtime state for the offline 4B model. */
sealed interface OfflineLlmRuntimeState {
    val label: String

    data object NotInstalled : OfflineLlmRuntimeState {
        override val label: String = "未安装"
    }

    data class Unloaded(val modelId: String, val fileSizeBytes: Long) : OfflineLlmRuntimeState {
        override val label: String
            get() = "未加载 · ${(fileSizeBytes.coerceAtLeast(0L) / (1024L * 1024L))} MB"
    }

    data class Loading(val modelId: String) : OfflineLlmRuntimeState {
        override val label: String = "加载中…"
    }

    data class Loaded(val modelId: String, val estimatedRamMb: Int) : OfflineLlmRuntimeState {
        override val label: String = "已加载"
    }

    data class NativeUnavailable(val reason: String) : OfflineLlmRuntimeState {
        override val label: String = "原生推理库未打包"
    }

    data class LoadFailed(val reason: String) : OfflineLlmRuntimeState {
        override val label: String = "模型加载失败"
    }

    data class InsufficientRam(val availableMb: Int, val requiredMb: Int) : OfflineLlmRuntimeState {
        override val label: String = "可用内存不足"
    }
}

data class OfflineLlmResult(
    val text: String,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val elapsedMs: Long = 0L,
    val cancelled: Boolean = false,
)

/** Pure-Kotlin contract for the on-device LLM runtime. */
interface OfflineLlmEngine {
    val isNativeAvailable: Boolean

    fun load(config: OfflineLlmConfig): Boolean

    fun unload()

    fun generateStreaming(
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        deadlineNanos: Long,
        isCancelled: () -> Boolean,
        onToken: (String) -> Unit,
    ): OfflineLlmResult
}

/**
 * Deterministic prompt formatter for Qwen3 chatml and Gemma3 turn templates.
 * The final prompt is capped below the 4096-token context budget so a huge
 * prompt can never overflow the native llama.cpp context window.
 */
object PromptTemplateFormatter {
    const val MAX_CONTEXT_TOKENS: Int = 4096
    const val MAX_PROMPT_CHARS: Int = 3600

    private const val MAX_SYSTEM_CHARS = 800
    private const val MAX_USER_CHARS = 1200
    private const val MAX_HISTORY_TURNS = 8
    private const val MAX_HISTORY_MESSAGE_CHARS = 480

    fun formatMessages(
        template: String,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        userPrompt: String,
    ): String {
        val cleanSystem = systemPrompt.trim().take(MAX_SYSTEM_CHARS)
        val cleanUser = userPrompt.trim().take(MAX_USER_CHARS)
        val cleanHistory = history.takeLast(MAX_HISTORY_TURNS).mapNotNull { (role, content) ->
            val cleanContent = content.trim().take(MAX_HISTORY_MESSAGE_CHARS)
            if (cleanContent.isEmpty()) null else normalizeRole(role) to cleanContent
        }
        val formatted = if (isGemma3(template)) {
            formatGemma3(cleanSystem, cleanHistory, cleanUser)
        } else {
            formatChatMl(cleanSystem, cleanHistory, cleanUser)
        }
        return capPrompt(formatted)
    }

    fun formatSingleTurn(template: String, systemPrompt: String, userPrompt: String): String =
        formatMessages(template, systemPrompt, emptyList(), userPrompt)

    fun capPrompt(prompt: String, maxChars: Int = MAX_PROMPT_CHARS): String {
        if (prompt.length <= maxChars) return prompt
        val marker = "\n…[已按上下文上限截断]…\n"
        val keep = maxChars - marker.length
        if (keep <= 0) return prompt.take(maxChars.coerceAtLeast(0))
        val headLength = keep / 3
        val tailLength = keep - headLength
        return prompt.take(headLength) + marker + prompt.takeLast(tailLength)
    }

    private fun isGemma3(template: String): Boolean =
        template.trim().lowercase().contains("gemma")

    private fun normalizeRole(role: String): String =
        if (role.trim().lowercase() == "assistant" || role.trim().lowercase() == "model") "assistant" else "user"

    private fun formatChatMl(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        userPrompt: String,
    ): String = buildString {
        if (systemPrompt.isNotEmpty()) {
            append("<|im_start|>system\n")
            append(systemPrompt)
            append("\n<|im_end|>\n")
        }
        history.forEach { (role, content) ->
            append("<|im_start|>")
            append(role)
            append("\n")
            append(content)
            append("\n<|im_end|>\n")
        }
        append("<|im_start|>user\n")
        append(userPrompt)
        append("\n<|im_end|>\n<|im_start|>assistant\n")
    }

    private fun formatGemma3(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        userPrompt: String,
    ): String = buildString {
        var pendingSystem = systemPrompt
        fun appendUserTurn(content: String) {
            append("<start_of_turn>user\n")
            if (pendingSystem.isNotEmpty()) {
                append(pendingSystem)
                append("\n\n")
                pendingSystem = ""
            }
            append(content)
            append("<end_of_turn>\n")
        }
        history.forEach { (role, content) ->
            if (role == "assistant") {
                append("<start_of_turn>model\n")
                append(content)
                append("<end_of_turn>\n")
            } else {
                appendUserTurn(content)
            }
        }
        appendUserTurn(userPrompt)
        append("<start_of_turn>model\n")
    }
}