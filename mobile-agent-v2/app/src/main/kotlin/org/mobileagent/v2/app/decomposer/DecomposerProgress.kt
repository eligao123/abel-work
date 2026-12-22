package org.mobileagent.v2.app.decomposer

import org.mobileagent.v2.app.tool.ToolOutputSanitizer
import org.mobileagent.v2.app.ui.input.SlashPrefixParser

enum class DecomposerProgressEvent {
    PLAN_STARTED,
    SUBTASK_STARTED,
    SUBTASK_RETRYING,
    SUBTASK_COMPLETED,
    SUBTASK_BLOCKED,
    SUBTASK_FAILED,
    SUBTASK_CANCELLED,
    PLAN_REPLANNED,
    PLAN_FINISHED,
}

enum class DecomposerProgressPlanStatus { RUNNING, COMPLETED, REPLAN_EXHAUSTED, GATE_OR_ABORTED, FAILED, VALIDATION_FAILED }

enum class DecomposerProgressStatus { WAITING, READY, RUNNING, COMPLETED, BLOCKED, FAILED, CANCELLED }

data class DecomposerSubtaskProgress(
    val subtaskId: String,
    val goal: String,
    val dependsOn: List<String>,
    val status: DecomposerProgressStatus,
    val attempt: Int = 0,
    val failureRecoveryAction: FailureRecoveryAction? = null,
    val checkpointSummary: String? = null,
)

data class DecomposerProgressSnapshot(
    val planId: String,
    val taskId: String,
    val sessionId: String,
    val revision: Int,
    val sequence: Long,
    val planStatus: DecomposerProgressPlanStatus,
    val event: DecomposerProgressEvent,
    val subtasks: List<DecomposerSubtaskProgress>,
    val changedSubtaskId: String? = null,
    val detail: String? = null,
)

fun interface DecomposerProgressListener {
    fun onProgress(snapshot: DecomposerProgressSnapshot)
}

object EngineeringPlanRoutePolicy {
    sealed interface ExplicitPlanResult {
        data object NotPlanCommand : ExplicitPlanResult
        data class Goal(val text: String) : ExplicitPlanResult
        data class Error(val message: String) : ExplicitPlanResult
    }

    fun parseExplicitPlan(text: String): ExplicitPlanResult {
        val trimmed = text.trim()
        if (!trimmed.startsWith("/plan", ignoreCase = true)) return ExplicitPlanResult.NotPlanCommand
        if (trimmed.length > 5 && !trimmed[5].isWhitespace()) return ExplicitPlanResult.NotPlanCommand
        val body = trimmed.substring(5).trim()
        if (body.isEmpty()) return ExplicitPlanResult.Error("/plan 后请填写要处理的目标。")
        val slashQuery = SlashPrefixParser.extractQuery("/plan")
        if (slashQuery != "plan" || body.length > 4_000 || body.any { it.isISOControl() }) {
            return ExplicitPlanResult.Error("/plan 目标格式无效，请检查后重试。")
        }
        return ExplicitPlanResult.Goal(body)
    }

    fun shouldDecompose(goal: String): Boolean {
        val normalized = goal.trim()
        if (normalized.length < 48) return false
        val stepMarkers = listOf("然后", "接着", "之后", "最后", "并且", "同时", "以及", "first", "next", "after that", "finally", "and then")
        val markerCount = stepMarkers.count { normalized.contains(it, ignoreCase = true) }
        val numberedSteps = Regex("(?m)(^|\\s)(?:[1-9][.)、]|第[一二三四五六七八九十]+步)").findAll(normalized).count()
        val stagedSequence = Regex("先.{2,80}再").containsMatchIn(normalized)
        return markerCount >= 2 || numberedSteps >= 2 || stagedSequence || (markerCount >= 1 && normalized.length >= 140)
    }
}

data class EngineeringProgressUiState(
    val taskId: String,
    val sessionId: String,
    val snapshot: DecomposerProgressSnapshot? = null,
) {
    fun reduce(incoming: DecomposerProgressSnapshot): EngineeringProgressUiState {
        if (incoming.taskId != taskId || incoming.sessionId != sessionId) return this
        val previous = snapshot
        if (previous != null && (incoming.revision < previous.revision ||
                (incoming.revision == previous.revision && incoming.sequence <= previous.sequence))) return this

        val merged = if (previous != null && incoming.revision > previous.revision) {
            val completed = previous.subtasks.filter { it.status == DecomposerProgressStatus.COMPLETED }
            val completedIds = completed.mapTo(hashSetOf()) { it.subtaskId }
            completed + incoming.subtasks.filterNot { it.subtaskId in completedIds }
        } else incoming.subtasks
        val safeSubtasks = merged.map { subtask ->
            subtask.copy(
                dependsOn = subtask.dependsOn.toList(),
                checkpointSummary = subtask.checkpointSummary?.let(::sanitizeCheckpointSummary),
            )
        }
        return copy(snapshot = incoming.copy(subtasks = safeSubtasks))
    }

    companion object {
        fun sanitizeCheckpointSummary(summary: String, maxChars: Int = 240): String =
            ToolOutputSanitizer.truncateOutput(ToolOutputSanitizer.redact(summary), maxChars.coerceAtLeast(32)).first
    }
}
