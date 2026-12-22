package org.mobileagent.v2.app.orchestration

import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.PromptBudgetPolicy
import org.mobileagent.v2.app.capability.MarsCapabilityRegistry
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.ChatAttachmentCodec
import org.mobileagent.v2.app.voice.VoiceUsageSource
import org.mobileagent.v2.app.location.UserLocationProvider
import org.mobileagent.v2.app.remote.tunnel.AbelHostFeedbackChannel
import org.mobileagent.v2.app.remote.tunnel.AbelHostFeedbackContext
import org.mobileagent.v2.app.research.MarsResearchBaseline
import org.mobileagent.v2.app.research.WebResearchContext
import org.mobileagent.v2.app.research.WebResearchPlan
import org.mobileagent.v2.app.voice.VoiceToolBridge
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.voice.RealtimeVoiceEngine
import org.mobileagent.v2.spi.voice.VoiceEngineEndpointConfig
import org.mobileagent.v2.spi.voice.VoiceSessionEvent
import java.util.concurrent.TimeUnit

internal fun conversationCapabilityMetaQuery(utterance: String): Boolean =
    !TextConversationIntent.isGreeting(utterance) && MarsCapabilityRegistry.isSelfKnowledgeQuery(utterance)

internal fun recalledCapabilities(utterance: String): List<MarsCapabilityRegistry.Match> =
    if (utterance.isBlank() || TextConversationIntent.isGreeting(utterance)) emptyList()
    else MarsCapabilityRegistry.recall(utterance)

internal fun conversationIdentity(
    accessibilityConnected: Boolean,
    utterance: String = "",
    locationLabel: String? = null,
    abelFeedback: AbelHostFeedbackContext? = AbelHostFeedbackChannel.current(),
): String =
    buildString {
        append(MarsCapabilityRegistry.buildIdentityAnchor(accessibilityConnected))
        if (utterance.isBlank() || WebResearchPlan.isMarsComparison(utterance)) {
            append("\n回答 Mars 架构与评测问题时使用以下内置资料。实测结论须有可核验的来源。\n")
            append(MarsResearchBaseline.summary())
        }
        if (utterance.isBlank()) {
            append("\n若连接提供 ${VoiceToolBridge.TOOL_READ_WEB_RESEARCH}，每次回答研究进度、结果、失败原因或 Mars 对比追问前先调用一次。")
            append("\n").append(WebResearchContext.GUIDANCE)
        }
        if (conversationCapabilityMetaQuery(utterance)) {
            append("\n已注册能力：")
            append(MarsCapabilityRegistry.capabilities.joinToString(" / ") { it.description.trimEnd('。') })
        } else {
            val matches = recalledCapabilities(utterance)
            if (matches.isNotEmpty()) append("\n相关能力：").append(matches.joinToString(" / ") { it.promptFragment })
        }
        if (abelFeedback != null) append("\n").append(abelFeedback.renderedForModel())
    }.withReferenceLocation(locationLabel)

private fun String.withReferenceLocation(locationLabel: String?): String {
    val label = locationLabel?.trim()?.takeIf(String::isNotEmpty) ?: return this
    return "$this\n当前参考位置：$label（仅用于本地推荐、美食/商家查询与搜索；已有参考位置时直接使用，禁止再反问用户所在城市或商圈）。"
}

internal fun RealtimeVoiceEngine.withLocationContext(
    locationProvider: UserLocationProvider,
    extraInstruction: String = "",
    languageMode: LanguageMode = LanguageMode.AUTO,
): RealtimeVoiceEngine {
    val locationLabel = locationProvider.getCachedOrCurrentLocationLabel()?.takeIf(String::isNotBlank)
    val engine = this
    return object : RealtimeVoiceEngine by engine, VoiceUsageSource {
        override fun connect(config: VoiceEngineEndpointConfig, onEvent: (VoiceSessionEvent) -> Unit): Boolean {
            val languageInstruction = PromptBudgetPolicy.language(languageMode)
            val base = config.systemInstruction.replace(PromptBudgetPolicy.AUTO_MIRROR, languageInstruction)
                .let { instruction ->
                    if (PromptBudgetPolicy.AUTO_MIRROR in config.systemInstruction) instruction
                    else listOf(instruction, languageInstruction).filter(String::isNotBlank).joinToString("\n")
                }
                .withReferenceLocation(locationLabel)
            val instruction = if (extraInstruction.isBlank()) base else "$base\n$extraInstruction"
            return engine.connect(config.copy(systemInstruction = instruction), onEvent)
        }

        override fun usageFor(event: VoiceSessionEvent.UsageSnapshot) = (engine as? VoiceUsageSource)?.usageFor(event)
    }
}

internal fun conversationUserContent(
    utterance: String,
    attachment: ChatAttachment?,
    abelFeedback: AbelHostFeedbackContext? = null,
): Any {
    val content = if (abelFeedback == null) utterance else buildString {
        if (utterance.isNotBlank()) append(utterance).append('\n')
        append(abelFeedback.renderedForModel())
    }
    if (attachment == null) return content
    val prompt = content.ifBlank { "请描述或概括这个附件。" }
    return when (attachment) {
        is ChatAttachment.Image -> listOf(
            ChatAttachmentCodec.textBlock(prompt),
            ChatAttachmentCodec.imageBlock(attachment.jpeg),
        )
        is ChatAttachment.Text -> "$prompt\n\n附件（参考资料）\n${attachment.name}\n${attachment.text}"
    }
}

internal const val DEFAULT_CONVERSATION_TIMEOUT_SECONDS = 30
internal const val MAX_CONVERSATION_TIMEOUT_SECONDS = 60

/** Text replies and intent classification happen before there is an autonomous task. */
internal fun invokeConversationModel(
    turnId: String,
    clock: Clock,
    text: String,
    backend: SlowBrainBackend,
    timeoutSeconds: Int = DEFAULT_CONVERSATION_TIMEOUT_SECONDS,
): BrainResponse {
    val now = clock.monotonicNanos()
    val identity = ObservedSurface(
        captureId = turnId,
        monotonicNanos = now,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = "org.mobileagent.v2.voice",
        viewportWidthPx = 0,
        viewportHeightPx = 0,
        isSecureFlagSuspected = false,
        surfaceFingerprint = turnId,
    )
    val budgetSeconds = timeoutSeconds.coerceIn(1, MAX_CONVERSATION_TIMEOUT_SECONDS)
    return backend.invoke(identity, text, now + TimeUnit.SECONDS.toNanos(budgetSeconds.toLong()))
}
