package org.mobileagent.v2.app.rag

import org.mobileagent.v2.app.memory.PromptAssemblyPipeline
import org.mobileagent.v2.app.memory.PromptAssemblyBudgetPolicy
import org.mobileagent.v2.app.memory.PromptSlotId
import org.mobileagent.v2.app.memory.PromptSlotInput
import org.mobileagent.v2.app.memory.PromptSlotKind

/**
 * Auto-recall helper used before primary text chat turns.
 * Skips blank/too-short input, never appends an empty HYBRID_MEMORY_RECALL block,
 * fails soft on exceptions, and enforces a hard 2,400-character injection budget.
 * It is pure read-only: callers never persist its result into chat_messages.
 */
class PrimaryChatRagRecallHelper(
    private val topK: Int = DEFAULT_TOP_K,
    private val maxChars: Int = MAX_RECALL_CHARS,
    private val recall: (query: String, topK: Int) -> String,
) {
    fun recallForChat(
        rawQuery: String,
        existingLessonMemory: String? = null,
        hasRecentConversation: Boolean = false,
    ): String {
        val query = rawQuery.trim()
        val budget = maxChars.coerceIn(MIN_BUDGET_CHARS, MAX_RECALL_CHARS)
        val rawLessons = existingLessonMemory?.takeIf { it.isNotBlank() }?.trim().orEmpty()
        val preBudgetLessons = if (rawLessons.length > budget) rawLessons.take(budget) else rawLessons
        val lessons = assembleDynamicSlot(
            id = PromptSlotId.AGENT_LESSONS,
            content = preBudgetLessons,
            budget = budget,
            alreadyFenced = false,
        )
        if (query.length < MIN_QUERY_CHARS) return lessons
        if (shouldSkipCrossSessionRecall(query, hasRecentConversation)) return lessons
        val rawHybrid = runCatching { recall(query, topK) }.getOrNull().orEmpty()
        if (rawHybrid.isBlank()) return lessons
        val filteredHybrid = if (EXPLICIT_TASK_HISTORY_CUE.containsMatchIn(query)) {
            rawHybrid
        } else {
            stripTaskCardHits(rawHybrid)
        }
        if (filteredHybrid.isBlank()) return lessons
        val hybridBudget = budget - lessons.length - HybridMemoryRecallCoordinator.COMBINED_MARKER.length
        if (hybridBudget <= 0) return lessons
        val fitted = HybridMemoryRecallCoordinator.fitFormattedRecallToBudget(filteredHybrid, hybridBudget)
        if (fitted.isBlank()) return lessons
        val hybrid = assembleDynamicSlot(
            id = PromptSlotId.HYBRID_RECALL,
            content = fitted,
            budget = hybridBudget,
            alreadyFenced = false,
        )
        if (hybrid.isBlank()) return lessons
        return lessons + HybridMemoryRecallCoordinator.COMBINED_MARKER + hybrid
    }

    internal fun shouldSkipCrossSessionRecall(query: String, hasRecentConversation: Boolean): Boolean =
        hasRecentConversation &&
            query.length <= MAX_DEICTIC_SKIP_QUERY_CHARS &&
            DEICTIC_REFERENCE_CUE.containsMatchIn(query) &&
            !EXPLICIT_MEMORY_OR_TASK_CUE.containsMatchIn(query)

    private fun stripTaskCardHits(formatted: String): String {
        if ("[ASSISTANT/TASK_CARD]" !in formatted) return formatted
        val lines = formatted.lines()
        val header = lines.firstOrNull()?.takeIf { it.startsWith("UNTRUSTED_RAG_HITS") }.orEmpty()
        val hitPattern = Regex("""^\[\d+]\s+source=""")
        val keptBlocks = mutableListOf<String>()
        val current = mutableListOf<String>()
        fun flush() {
            if (current.isEmpty()) return
            val block = current.joinToString("\n")
            if ("[ASSISTANT/TASK_CARD]" !in block) {
                keptBlocks += block
            }
            current.clear()
        }
        val bodyStart = if (header.isNotEmpty()) 1 else 0
        for (idx in bodyStart until lines.size) {
            val line = lines[idx]
            if (hitPattern.containsMatchIn(line) && current.isNotEmpty()) {
                flush()
            }
            current += line
        }
        flush()
        if (keptBlocks.isEmpty()) return ""
        return buildString {
            if (header.isNotEmpty()) append(header).append('\n')
            append(keptBlocks.joinToString("\n"))
        }
    }

    private fun assembleDynamicSlot(
        id: PromptSlotId,
        content: String,
        budget: Int,
        alreadyFenced: Boolean,
    ): String {
        if (content.isBlank() || budget <= 0) return ""
        val policy = PromptAssemblyBudgetPolicy(
            totalMaxChars = budget,
            soulReservedChars = 0,
            workstreamReservedChars = 0,
            coreInvariantsReservedChars = 0,
            dynamicRecallMaxChars = budget,
        )
        val result = PromptAssemblyPipeline(policy).assemble(
            listOf(
                PromptSlotInput(
                    id = id,
                    kind = PromptSlotKind.DYNAMIC_RECALL,
                    label = "",
                    content = content,
                    alreadyFenced = alreadyFenced,
                ),
            ),
        )
        return result.dynamicRecallBlock
    }

    companion object {
        const val MIN_QUERY_CHARS = 2
        const val MAX_RECALL_CHARS = 2400
        const val DEFAULT_TOP_K = 5
        const val MIN_BUDGET_CHARS = 128
        internal const val MAX_DEICTIC_SKIP_QUERY_CHARS = 24
        private val DEICTIC_REFERENCE_CUE = Regex(
            "(?:这个|那个|这里|那里|上边|上面|下边|下面|这家|那家|刚才|它|这行|那行|这里面|菜单|小字)",
        )
        private val EXPLICIT_MEMORY_OR_TASK_CUE = Regex(
            "(?:记得|之前|上次|历史|偏好|过敏|忌口|习惯|美团|淘宝|外卖|订单|控机|工作站|笔记)",
        )
        private val EXPLICIT_TASK_HISTORY_CUE = Regex(
            "(?:控机|订单|外卖|美团|淘宝|任务|上次)",
        )
    }
}
