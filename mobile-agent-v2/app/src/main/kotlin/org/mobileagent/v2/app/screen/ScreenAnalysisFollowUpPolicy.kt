package org.mobileagent.v2.app.screen

import org.mobileagent.v2.app.variant.VariantSecretGuard

/** Supported second-hop follow-up actions surfaced on an edge screen-analysis result card. */
enum class ScreenFollowUpKind(val labelZh: String) {
    COMPARE_PRICES("多平台核价"),
    SAVE_LANGUAGE_NOTE("收入生词本"),
    READ_ALOUD("大白话朗读"),
    ADD_CALENDAR_REMINDER("提取待办日程"),
    SAVE_TO_KNOWLEDGE_BASE("存入知识库"),
    HANDOFF_TO_CHAT("带入对话追问"),
    COPY_SUMMARY("复制摘要"),
}

data class ScreenFollowUpAction(
    val kind: ScreenFollowUpKind,
    val labelZh: String,
    val promptOrPayload: String,
    val primary: Boolean = false,
)

/**
 * Pure policy computing bounded (max 3), redacted second-hop actions from one completed
 * [EdgeScreenAnalysisCompleted] result so users can act directly from the floating pocket.
 */
object ScreenAnalysisFollowUpPolicy {
    private const val MAX_ACTIONS = 3
    private const val MAX_ELDER_ACTIONS = 2
    private const val MAX_PAYLOAD_CHARS = 400
    private val SCHEDULE_OR_BILL_REGEX = Regex("会议|日程|提醒|截止|航班|高铁|账单|还款|缴费|预约")

    fun recommend(
        completed: EdgeScreenAnalysisCompleted,
        elderCare: Boolean = false,
    ): List<ScreenFollowUpAction> {
        val success = completed.result as? ScreenAnalysisResult.Success ?: return emptyList()
        val safeSummary = sanitizePayload(success.summary.ifBlank { success.rawText })
        if (safeSummary.isEmpty()) return emptyList()

        if (elderCare) {
            return listOf(
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.READ_ALOUD,
                    labelZh = ScreenFollowUpKind.READ_ALOUD.labelZh,
                    promptOrPayload = safeSummary,
                    primary = true,
                ),
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.HANDOFF_TO_CHAT,
                    labelZh = "继续问 Abel",
                    promptOrPayload = sanitizePayload("请用大白话继续解释这页内容：$safeSummary"),
                    primary = false,
                ),
            ).take(MAX_ELDER_ACTIONS)
        }

        val product = success.extractedProduct
        val actions = when {
            success.preset == ScreenAnalysisPreset.PRODUCT_EXTRACT || product != null -> {
                val productPrompt = buildString {
                    append("请帮我核价并对比这件商品的各平台到手价：")
                    product?.productName?.let { append(it) }
                    product?.specVersion?.let { append("（$it）") }
                    product?.finalPrice?.let { append("，当前显示 $it") }
                    if (product == null || product.productName.isNullOrBlank()) append(safeSummary)
                }
                listOf(
                    ScreenFollowUpAction(
                        kind = ScreenFollowUpKind.COMPARE_PRICES,
                        labelZh = ScreenFollowUpKind.COMPARE_PRICES.labelZh,
                        promptOrPayload = sanitizePayload(productPrompt),
                        primary = true,
                    ),
                    ScreenFollowUpAction(
                        kind = ScreenFollowUpKind.HANDOFF_TO_CHAT,
                        labelZh = ScreenFollowUpKind.HANDOFF_TO_CHAT.labelZh,
                        promptOrPayload = sanitizePayload("基于当前商品分析继续解答：$safeSummary"),
                    ),
                    ScreenFollowUpAction(
                        kind = ScreenFollowUpKind.COPY_SUMMARY,
                        labelZh = ScreenFollowUpKind.COPY_SUMMARY.labelZh,
                        promptOrPayload = safeSummary,
                    ),
                )
            }
            success.preset == ScreenAnalysisPreset.FRENCH_TUTOR -> listOf(
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.SAVE_LANGUAGE_NOTE,
                    labelZh = ScreenFollowUpKind.SAVE_LANGUAGE_NOTE.labelZh,
                    promptOrPayload = sanitizePayload("请将这段法语界面精讲中的重点词条与错题收入法语笔记：$safeSummary"),
                    primary = true,
                ),
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.READ_ALOUD,
                    labelZh = "慢速朗读",
                    promptOrPayload = safeSummary,
                ),
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.HANDOFF_TO_CHAT,
                    labelZh = ScreenFollowUpKind.HANDOFF_TO_CHAT.labelZh,
                    promptOrPayload = safeSummary,
                ),
            )
            SCHEDULE_OR_BILL_REGEX.containsMatchIn(safeSummary) -> listOf(
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.ADD_CALENDAR_REMINDER,
                    labelZh = ScreenFollowUpKind.ADD_CALENDAR_REMINDER.labelZh,
                    promptOrPayload = sanitizePayload("请提取以下屏幕内容中的时间、地点与截止日期生成待办提醒：$safeSummary"),
                    primary = true,
                ),
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.SAVE_TO_KNOWLEDGE_BASE,
                    labelZh = ScreenFollowUpKind.SAVE_TO_KNOWLEDGE_BASE.labelZh,
                    promptOrPayload = safeSummary,
                ),
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.HANDOFF_TO_CHAT,
                    labelZh = ScreenFollowUpKind.HANDOFF_TO_CHAT.labelZh,
                    promptOrPayload = safeSummary,
                ),
            )
            else -> listOf(
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.HANDOFF_TO_CHAT,
                    labelZh = ScreenFollowUpKind.HANDOFF_TO_CHAT.labelZh,
                    promptOrPayload = safeSummary,
                    primary = true,
                ),
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.SAVE_TO_KNOWLEDGE_BASE,
                    labelZh = ScreenFollowUpKind.SAVE_TO_KNOWLEDGE_BASE.labelZh,
                    promptOrPayload = safeSummary,
                ),
                ScreenFollowUpAction(
                    kind = ScreenFollowUpKind.COPY_SUMMARY,
                    labelZh = ScreenFollowUpKind.COPY_SUMMARY.labelZh,
                    promptOrPayload = safeSummary,
                ),
            )
        }
        return actions.take(MAX_ACTIONS)
    }

    private fun sanitizePayload(raw: String): String =
        VariantSecretGuard.redact(raw.trim()).take(MAX_PAYLOAD_CHARS)
}
