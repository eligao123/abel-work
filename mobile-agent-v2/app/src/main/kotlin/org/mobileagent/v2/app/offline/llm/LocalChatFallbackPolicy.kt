package org.mobileagent.v2.app.offline.llm

import org.mobileagent.v2.app.ui.input.LocalChatFallbackMode
import org.mobileagent.v2.app.voice.VoiceMemoryTurn

enum class ChatExecutionRoute {
    CLOUD,
    LOCAL_FALLBACK,
    BLOCKED_NO_KEY_NO_LOCAL,
    BLOCKED_PRIVACY_NO_LOCAL,
    BLOCKED_IMAGE_OFFLINE,
}

data class FallbackDecision(
    val route: ChatExecutionRoute,
    val reasonZh: String? = null,
    val disableWebSearch: Boolean = false,
    val disableRemoteTools: Boolean = false,
    val disableSwarm: Boolean = false,
) {
    val isLocalFallback: Boolean get() = route == ChatExecutionRoute.LOCAL_FALLBACK
}

/** Offline-only chat contract shared by text chat, voice chat and tests. */
interface LocalChatLlmFallback {
    fun isAvailable(): Boolean

    fun activeModelId(): String?

    fun generate(
        systemPrompt: String,
        history: List<VoiceMemoryTurn>,
        utterance: String,
        isCancelled: () -> Boolean,
        onTextDelta: ((String) -> Unit)? = null,
    ): Result<String>
}

/**
 * Local fallback implementation backed by [OfflineLlmLifecycleManager].
 * It never creates a cloud client and always reports zero Cloud Tokens upstream.
 */
class OfflineLocalChatFallback(
    private val manager: OfflineLlmLifecycleManager,
    private val configProvider: () -> OfflineLlmConfig? = { null },
    private val generateTimeoutNanos: Long = DEFAULT_GENERATE_TIMEOUT_NANOS,
) : LocalChatLlmFallback {
    override fun isAvailable(): Boolean = configProvider() != null

    override fun activeModelId(): String? = configProvider()?.modelId

    override fun generate(
        systemPrompt: String,
        history: List<VoiceMemoryTurn>,
        utterance: String,
        isCancelled: () -> Boolean,
        onTextDelta: ((String) -> Unit)?,
    ): Result<String> {
        if (isCancelled()) return Result.failure(InterruptedException("离线本地生成已取消"))
        val config = configProvider()
            ?: return Result.failure(IllegalStateException("未安装离线本地模型"))
        val prompt = PromptTemplateFormatter.formatMessages(
            template = config.promptTemplate,
            systemPrompt = systemPrompt,
            history = history.map { it.role to it.content },
            userPrompt = utterance,
        )
        val deadline = System.nanoTime() + generateTimeoutNanos.coerceAtLeast(0L)
        return manager.generateStreaming(
            config = config,
            prompt = prompt,
            maxTokens = config.maxOutputTokens.coerceAtLeast(1),
            deadlineNanos = deadline,
            isCancelled = isCancelled,
            onToken = { token -> onTextDelta?.invoke(token) },
        ).map { it.text }
    }

    companion object {
        const val DEFAULT_GENERATE_TIMEOUT_NANOS: Long = 60_000_000_000L
    }
}

/** Decides cloud/local routing before a cloud request and after a cloud failure. */
object LocalChatFallbackPolicy {
    const val MESSAGE_BLOCKED_NO_KEY_NO_LOCAL: String =
        "尚未配置云端文本模型 API Key，请在「设置与体检」保存。"
    const val MESSAGE_BLOCKED_PRIVACY_NO_LOCAL: String =
        "纯离线本地模式已开启，但尚未安装本地 4B 模型；为保护隐私不会连接云端。请先在「设置 → 本地模型」安装并激活离线模型。"
    const val MESSAGE_BLOCKED_IMAGE_OFFLINE: String =
        "离线本地模型暂不支持图片识别，请联网或改发文字。"
    const val REASON_CLOUD_FALLBACK: String = "云端不可达，已切至本地"
    const val REASON_PRIVACY_LOCAL: String = "纯离线本地模式已启用，已禁用云端、联网与远程工具。"
    const val REASON_NO_KEY_LOCAL: String = "未配置云端 API Key，已切换至离线本地模型。"

    fun decidePreCloud(
        mode: LocalChatFallbackMode,
        hasCloudKey: Boolean,
        hasLocalModelInstalled: Boolean,
        includeLocalOnly: Boolean,
        hasImageAttachment: Boolean,
    ): FallbackDecision {
        val privacyOnly = includeLocalOnly || mode == LocalChatFallbackMode.LOCAL_ONLY_PRIVACY
        if (privacyOnly) {
            return when {
                !hasLocalModelInstalled -> FallbackDecision(
                    route = ChatExecutionRoute.BLOCKED_PRIVACY_NO_LOCAL,
                    reasonZh = MESSAGE_BLOCKED_PRIVACY_NO_LOCAL,
                )
                hasImageAttachment -> FallbackDecision(
                    route = ChatExecutionRoute.BLOCKED_IMAGE_OFFLINE,
                    reasonZh = MESSAGE_BLOCKED_IMAGE_OFFLINE,
                )
                else -> localFallback(REASON_PRIVACY_LOCAL)
            }
        }
        if (mode == LocalChatFallbackMode.CLOUD_ONLY) {
            return if (hasCloudKey) {
                FallbackDecision(route = ChatExecutionRoute.CLOUD)
            } else {
                FallbackDecision(
                    route = ChatExecutionRoute.BLOCKED_NO_KEY_NO_LOCAL,
                    reasonZh = MESSAGE_BLOCKED_NO_KEY_NO_LOCAL,
                )
            }
        }
        if (hasCloudKey) return FallbackDecision(route = ChatExecutionRoute.CLOUD)
        if (!hasLocalModelInstalled) {
            return FallbackDecision(
                route = ChatExecutionRoute.BLOCKED_NO_KEY_NO_LOCAL,
                reasonZh = MESSAGE_BLOCKED_NO_KEY_NO_LOCAL,
            )
        }
        if (hasImageAttachment) {
            return FallbackDecision(
                route = ChatExecutionRoute.BLOCKED_IMAGE_OFFLINE,
                reasonZh = MESSAGE_BLOCKED_IMAGE_OFFLINE,
            )
        }
        return localFallback(REASON_NO_KEY_LOCAL)
    }

    fun decideOnCloudFailure(
        mode: LocalChatFallbackMode,
        hasLocalModelInstalled: Boolean,
        includeLocalOnly: Boolean,
        hasImageAttachment: Boolean,
        isCancelled: Boolean,
    ): FallbackDecision {
        if (isCancelled) {
            return FallbackDecision(route = ChatExecutionRoute.CLOUD)
        }
        if (mode == LocalChatFallbackMode.CLOUD_ONLY) {
            return FallbackDecision(route = ChatExecutionRoute.CLOUD)
        }
        if (hasLocalModelInstalled) {
            if (hasImageAttachment) {
                return FallbackDecision(
                    route = ChatExecutionRoute.BLOCKED_IMAGE_OFFLINE,
                    reasonZh = MESSAGE_BLOCKED_IMAGE_OFFLINE,
                )
            }
            return localFallback(REASON_CLOUD_FALLBACK)
        }
        val privacyOnly = includeLocalOnly || mode == LocalChatFallbackMode.LOCAL_ONLY_PRIVACY
        return if (privacyOnly) {
            FallbackDecision(
                route = ChatExecutionRoute.BLOCKED_PRIVACY_NO_LOCAL,
                reasonZh = MESSAGE_BLOCKED_PRIVACY_NO_LOCAL,
            )
        } else {
            FallbackDecision(route = ChatExecutionRoute.CLOUD)
        }
    }

    fun formatOfflineBadge(modelId: String): String = "离线本地模型 · $modelId · 0 Cloud Token"

    fun formatReplyWithBadge(body: String, modelId: String, fallbackReason: String? = null): String {
        val header = buildString {
            append(formatOfflineBadge(modelId))
            if (!fallbackReason.isNullOrBlank()) {
                append(" · ")
                append(fallbackReason.trim())
            }
        }
        val cleanBody = body.trim()
        return if (cleanBody.isEmpty()) header else "$header\n$cleanBody"
    }

    private fun localFallback(reasonZh: String): FallbackDecision = FallbackDecision(
        route = ChatExecutionRoute.LOCAL_FALLBACK,
        disableWebSearch = true,
        disableRemoteTools = true,
        disableSwarm = true,
        reasonZh = reasonZh,
    )
}