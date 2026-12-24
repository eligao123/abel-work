package org.mobileagent.v2.app.offline

import org.mobileagent.v2.app.offline.llm.OfflineLlmConfig
import org.mobileagent.v2.app.offline.llm.OfflineLlmLifecycleManager
import org.mobileagent.v2.app.offline.llm.PromptTemplateFormatter
import org.mobileagent.v2.marsnative.KbHitDto

enum class EncyclopediaMode(val badgeZh: String) {
    KB_GROUNDED("权威百科 · 离线模型归纳"),
    KB_ONLY("仅权威百科（离线原文）"),
    LLM_UNVERIFIED_MEMORY("离线模型记忆 · 未经本地百科核验"),
    OFFLINE_UNAVAILABLE("离线百科不可用"),
}

data class EncyclopediaResponse(
    val mode: EncyclopediaMode,
    val answer: String,
    val citations: List<KbHitDto>,
    val warningNote: String? = null,
    val modelId: String? = null,
    val elapsedMs: Long = 0L,
)

/**
 * Offline emergency encyclopedia orchestration. It searches the local KB first,
 * grounds the offline 4B LLM in those passages when allowed, and never calls any cloud API.
 */
object EmergencyEncyclopediaOrchestrator {
    const val WARNING_UNVERIFIED_MEMORY: String =
        "未在本地权威百科命中，以下内容来自离线模型记忆，急救或用药请以专业人员与官方指南为准。"

    private const val KB_SEARCH_LIMIT = 5
    private const val MAX_GROUNDING_PASSAGES = 5
    private const val MAX_GROUNDING_SNIPPET_CHARS = 520
    private const val DEFAULT_TIMEOUT_NANOS = 60_000_000_000L

    fun answer(
        query: String,
        kb: OfflineKbFacade?,
        activeLlmConfig: OfflineLlmConfig?,
        llmManager: OfflineLlmLifecycleManager?,
        useLlm: Boolean = true,
        deadlineNanos: Long = System.nanoTime() + DEFAULT_TIMEOUT_NANOS,
        isCancelled: () -> Boolean = { false },
        onDelta: ((String) -> Unit)? = null,
    ): EncyclopediaResponse {
        val startNanos = System.nanoTime()
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return EncyclopediaResponse(
                answer = "请输入要查询的急救或百科关键词。",
                citations = emptyList(),
                mode = EncyclopediaMode.OFFLINE_UNAVAILABLE,
                elapsedMs = elapsedMs(startNanos),
            )
        }
        val hits = runCatching { kb?.search(cleanQuery, KB_SEARCH_LIMIT).orEmpty() }
            .getOrDefault(emptyList())
        val llmEligible = useLlm &&
            activeLlmConfig != null &&
            llmManager != null &&
            !isCancelled()
        val effectiveDeadline = if (deadlineNanos > 0L) deadlineNanos else System.nanoTime() + DEFAULT_TIMEOUT_NANOS

        if (hits.isNotEmpty()) {
            if (llmEligible) {
                val config = activeLlmConfig!!
                val manager = llmManager!!
                val prompt = buildGroundedPrompt(config, cleanQuery, hits)
                val result = runCatching {
                    manager.generateStreaming(
                        config = config,
                        prompt = prompt,
                        maxTokens = config.maxOutputTokens.coerceIn(1, 512),
                        deadlineNanos = effectiveDeadline,
                        isCancelled = isCancelled,
                        onToken = { delta -> runCatching { onDelta?.invoke(delta) } },
                    )
                }.getOrNull()
                val generated = result?.getOrNull()
                if (generated != null && !generated.cancelled) {
                    val text = generated.text.trim()
                    if (text.isNotEmpty()) {
                        return EncyclopediaResponse(
                            answer = text,
                            citations = hits,
                            mode = EncyclopediaMode.KB_GROUNDED,
                            modelId = config.modelId,
                            warningNote = null,
                            elapsedMs = elapsedMs(startNanos),
                        )
                    }
                }
            }
            return EncyclopediaResponse(
                answer = buildKbOnlyAnswer(hits),
                citations = hits,
                mode = EncyclopediaMode.KB_ONLY,
                modelId = null,
                warningNote = null,
                elapsedMs = elapsedMs(startNanos),
            )
        }

        if (llmEligible) {
            val config = activeLlmConfig!!
            val manager = llmManager!!
            val prompt = buildUnverifiedPrompt(config, cleanQuery)
            val result = runCatching {
                manager.generateStreaming(
                    config = config,
                    prompt = prompt,
                    maxTokens = config.maxOutputTokens.coerceIn(1, 512),
                    deadlineNanos = effectiveDeadline,
                    isCancelled = isCancelled,
                    onToken = { delta -> runCatching { onDelta?.invoke(delta) } },
                )
            }.getOrNull()
            val generated = result?.getOrNull()
            if (generated != null && !generated.cancelled) {
                val text = generated.text.trim()
                if (text.isNotEmpty()) {
                    return EncyclopediaResponse(
                        answer = text,
                        citations = emptyList(),
                        mode = EncyclopediaMode.LLM_UNVERIFIED_MEMORY,
                        modelId = config.modelId,
                        warningNote = WARNING_UNVERIFIED_MEMORY,
                        elapsedMs = elapsedMs(startNanos),
                    )
                }
            }
        }

        return EncyclopediaResponse(
            answer = "离线百科不可用：本地知识库未命中，离线大模型也未加载或不可用。" +
                "请尝试缩短关键词，在「设置 → 本地模型」导入 .db 离线百科，或安装并激活 4B GGUF 模型后重试。",
            citations = emptyList(),
            mode = EncyclopediaMode.OFFLINE_UNAVAILABLE,
            modelId = null,
            warningNote = null,
            elapsedMs = elapsedMs(startNanos),
        )
    }

    private fun buildGroundedPrompt(
        config: OfflineLlmConfig,
        query: String,
        hits: List<KbHitDto>,
    ): String {
        val passages = hits.take(MAX_GROUNDING_PASSAGES).mapIndexed { index, hit ->
            val snippet = hit.snippet.trim().take(MAX_GROUNDING_SNIPPET_CHARS)
            "[${index + 1}] 《${hit.title.trim()}》 ${hit.source.trim()} / ${hit.section.trim()}\n$snippet"
        }.joinToString("\n\n")
        val systemPrompt = "你是 Abel 的离线急救与百科辅助助手。只能依据下方本地权威百科片段回答；" +
            "片段不足时明确说明，不得编造剂量、数字、来源或医疗建议。危急情况请提示立即联系当地急救服务。"
        val userPrompt = "问题：$query\n\n本地百科片段：\n$passages\n\n" +
            "请用简洁中文归纳回答，并在相关句末标注 [编号] 来源。"
        return PromptTemplateFormatter.formatMessages(
            template = config.promptTemplate,
            systemPrompt = systemPrompt,
            history = emptyList(),
            userPrompt = userPrompt,
        )
    }

    private fun buildUnverifiedPrompt(config: OfflineLlmConfig, query: String): String {
        val systemPrompt = "你是 Abel 的离线本地助手。当前没有本地权威百科命中；请诚实、简洁地回答，" +
            "明确不要编造剂量、来源或急救指南，并提醒用户急救或用药以专业人员与官方指南为准。"
        val userPrompt = "问题：$query"
        return PromptTemplateFormatter.formatMessages(
            template = config.promptTemplate,
            systemPrompt = systemPrompt,
            history = emptyList(),
            userPrompt = userPrompt,
        )
    }

    private fun buildKbOnlyAnswer(hits: List<KbHitDto>): String = buildString {
        append("本地百科命中 ${hits.size} 条（未启用或未加载离线大模型，以下为原文摘录）：\n")
        hits.take(3).forEachIndexed { index, hit ->
            append("${index + 1}. 《${hit.title.ifBlank { "未命名条目" }}》")
            if (hit.section.isNotBlank()) append(" · ${hit.section.trim()}")
            if (hit.source.isNotBlank()) append("（${hit.source.trim()}）")
            append("\n   ${hit.snippet.trim()}\n")
        }
        append("提示：离线百科原文仅供急救与用药核对参考；危急情况请立即联系当地急救服务。")
    }

    private fun elapsedMs(startNanos: Long): Long =
        ((System.nanoTime() - startNanos).coerceAtLeast(0L)) / 1_000_000L
}