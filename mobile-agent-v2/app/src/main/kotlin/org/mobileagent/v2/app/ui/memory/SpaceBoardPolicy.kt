package org.mobileagent.v2.app.ui.memory

import org.mobileagent.v2.app.memory.SpaceCard
import org.mobileagent.v2.app.memory.SpaceCardKind
import org.mobileagent.v2.app.memory.SpaceChecklistItem
import org.mobileagent.v2.app.memory.SpaceProgress

enum class SpaceTemplate(
    val label: String,
    val defaultTitleHint: String,
    val starterChecklist: List<String>,
) {
    TRAVEL("旅行规划", "例：日本五日行", listOf("确认出行日期与预算", "对比往返机票", "预订住宿", "整理必备清单")),
    SHOPPING("购物比价", "例：选购降噪耳机", listOf("明确核心需求与预算上限", "收集 3 个候选型号", "核对保修与退换政策")),
    PROJECT("长期项目", "例：家庭装修清单", listOf("拆分关键里程碑", "确认本周下一步", "记录关键约束与决策")),
    CUSTOM("自定义", "空间标题（必填）", emptyList()),
}

/** Pure-Kotlin policy for structured workstream boards (no Android imports). */
object SpaceBoardPolicy {
    const val UNCHECKED_CHECKLIST_LIMIT = 5
    const val KEY_CARD_LIMIT = 3
    const val DEFAULT_RESUME_CHAR_BUDGET = 500

    fun formatProgressLabel(progress: SpaceProgress): String {
        if (progress.total <= 0) return "暂无清单"
        val completed = progress.completed.coerceIn(0, progress.total)
        return "已完成 $completed/${progress.total}"
    }

    fun cardKindLabel(kind: SpaceCardKind): String = when (kind) {
        SpaceCardKind.FACT -> "事实"
        SpaceCardKind.PRICE_SNAPSHOT -> "比价"
        SpaceCardKind.LINK -> "链接"
        SpaceCardKind.MILESTONE -> "里程碑"
    }

    /**
     * Formats a bounded resume addendum for a workstream board:
     * at most five unchecked checklist items and three key cards, strictly within [charBudget].
     */
    fun formatResumeAdditions(
        checklist: List<SpaceChecklistItem>,
        cards: List<SpaceCard>,
        charBudget: Int = DEFAULT_RESUME_CHAR_BUDGET,
    ): String {
        if (charBudget <= 0) return ""
        val unchecked = checklist.asSequence()
            .filterNot { it.checked }
            .sortedWith(
                compareBy<SpaceChecklistItem> { it.sortOrder }
                    .thenBy { it.updatedAtMs }
                    .thenBy { it.itemId },
            )
            .take(UNCHECKED_CHECKLIST_LIMIT)
            .toList()
        val keyCards = cards.asSequence()
            .sortedWith(
                compareBy<SpaceCard> { cardPriority(it.kind) }
                    .thenByDescending { it.updatedAtMs }
                    .thenBy { it.cardId },
            )
            .take(KEY_CARD_LIMIT)
            .toList()
        if (unchecked.isEmpty() && keyCards.isEmpty()) return ""

        val lines = mutableListOf<String>()
        lines += "空间看板："
        if (unchecked.isNotEmpty()) {
            lines += "未完成清单："
            unchecked.forEach { item -> lines += "- ${oneLine(item.text)}" }
        }
        if (keyCards.isNotEmpty()) {
            lines += "关键信息："
            keyCards.forEach { card ->
                val title = oneLine(card.title)
                val detail = oneLine(card.detail)
                val suffix = if (detail.isEmpty()) "" else "：$detail"
                lines += "- [${cardKindLabel(card.kind)}] $title$suffix"
            }
        }
        return truncateStrict(lines.joinToString("\n"), charBudget)
    }

    private fun cardPriority(kind: SpaceCardKind): Int = when (kind) {
        SpaceCardKind.MILESTONE -> 0
        SpaceCardKind.PRICE_SNAPSHOT -> 1
        SpaceCardKind.FACT -> 2
        SpaceCardKind.LINK -> 3
    }

    private fun oneLine(raw: String): String = raw
        .replace(Regex("[\\r\\n\\t]+"), " ")
        .filter { !it.isISOControl() }
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun truncateStrict(text: String, charBudget: Int): String {
        if (charBudget <= 0) return ""
        if (text.length <= charBudget) return text
        var end = charBudget
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end -= 1
        return text.substring(0, end).trimEnd()
    }
}