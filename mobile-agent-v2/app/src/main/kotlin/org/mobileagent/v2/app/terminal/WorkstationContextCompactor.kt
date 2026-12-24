package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.app.compaction.CompactionMessage
import org.mobileagent.v2.app.compaction.CompactedSegmentStore
import org.mobileagent.v2.app.compaction.UnifiedContextCompactor

/**
 * Immutable snapshot of the run state required to build a deterministic working-memory summary.
 * Kept free of ActiveRun/UI references so the compaction seam can be reused by H4 (persistence/taint).
 */
data class WorkstationCompactionContext(
    val round: Int,
    val planTodoDone: Int?,
    val planTodoTotal: Int?,
    val projectDir: String?,
    val touchedFiles: List<String>,
    val lastVerificationNote: String?,
    val consecutiveSameError: Int,
    val hasLastErrorHash: Boolean,
)

/**
 * Result of one compaction attempt. [foldedMessages] exposes the exact middle slice that was replaced
 * by [summaryMessage] so later phases can persist or inspect it without re-parsing [messages].
 */
data class WorkstationCompactionResult(
    val compacted: Boolean,
    val foldedMessageCount: Int,
    val foldedMessages: List<WorkstationLlmMessage>,
    val summaryMessage: WorkstationLlmMessage?,
    val messages: List<WorkstationLlmMessage>,
)

/**
 * Backwards-compatible workstation facade over [UnifiedContextCompactor].
 *
 * When [store] is omitted, the legacy summary format and behavior are preserved exactly. When a
 * store and [scopeKey] are supplied, folded segments are persisted under the run scope with taint
 * preservation and a read-back pointer.
 */
object WorkstationContextCompactor {
    const val DEFAULT_COMPACT_AFTER_MESSAGES: Int = 24
    const val COMPACT_PRESERVE_RECENT_MESSAGES: Int = 10
    const val COMPACT_MAX_OLD_USER_CHARS: Int = 450
    const val COMPACT_HEAD_CHARS: Int = 220
    const val COMPACTED_MARKER: String = UnifiedContextCompactor.COMPACTED_MARKER

    fun compactIfNeeded(
        messages: List<WorkstationLlmMessage>,
        threshold: Int,
        context: WorkstationCompactionContext,
        preserveRecent: Int = COMPACT_PRESERVE_RECENT_MESSAGES,
        scopeKey: String? = null,
        store: CompactedSegmentStore? = null,
    ): WorkstationCompactionResult {
        val extraSummaryLines = buildList {
            if (context.planTodoDone != null && context.planTodoTotal != null) {
                add("- Todos: ${context.planTodoDone}/${context.planTodoTotal} done | projectDir=${context.projectDir}")
            }
            if (context.touchedFiles.isNotEmpty()) {
                add("- Modified files: ${context.touchedFiles.joinToString(", ")}")
            }
            if (!context.lastVerificationNote.isNullOrBlank()) {
                add("- Latest verification: ${context.lastVerificationNote}")
            }
            if (context.consecutiveSameError > 0 && context.hasLastErrorHash) {
                add("- Consecutive identical failures: ${context.consecutiveSameError}")
            }
        }
        val unified = UnifiedContextCompactor.compact(
            messages = messages.map { CompactionMessage(it.role, it.content) },
            threshold = threshold,
            preserveRecent = preserveRecent,
            scopeKey = scopeKey.orEmpty(),
            domain = "workstation",
            store = store,
            headerCount = 2,
            extraSummaryLines = extraSummaryLines,
            round = context.round,
        )
        return WorkstationCompactionResult(
            compacted = unified.compacted,
            foldedMessageCount = unified.foldedMessageCount,
            foldedMessages = unified.foldedMessages.map { WorkstationLlmMessage(it.role, it.content) },
            summaryMessage = unified.summaryMessage?.let { WorkstationLlmMessage(it.role, it.content) },
            messages = unified.messages.map { WorkstationLlmMessage(it.role, it.content) },
        )
    }
}
