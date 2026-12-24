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
    fun recallForChat(rawQuery: String, existingLessonMemory: String? = null): String {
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
        val rawHybrid = runCatching { recall(query, topK) }.getOrNull().orEmpty()
        if (rawHybrid.isBlank()) return lessons
        val hybridBudget = budget - lessons.length - HybridMemoryRecallCoordinator.COMBINED_MARKER.length
        if (hybridBudget <= 0) return lessons
        val fitted = HybridMemoryRecallCoordinator.fitFormattedRecallToBudget(rawHybrid, hybridBudget)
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
    }
}
