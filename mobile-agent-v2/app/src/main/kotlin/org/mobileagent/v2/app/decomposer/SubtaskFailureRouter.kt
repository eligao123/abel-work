package org.mobileagent.v2.app.decomposer

import org.mobileagent.v2.app.tool.ToolErrorCode

class SubtaskFailureRouter {
    fun route(
        subtask: SubtaskSpec, attempt: Int, outcome: SubtaskExecutionOutcome, criteriaPassed: Boolean,
        emergencyStopped: Boolean, cancelled: Boolean, replanCount: Int, maxReplanRounds: Int,
        hasReplanner: Boolean, totalToolCalls: Int, maxTotalToolCalls: Int,
    ): FailureRouteDecision {
        val codes = outcome.toolResults.mapNotNull { it.errorCode }
        val replanLimit = maxReplanRounds.coerceIn(0, MAX_REPLAN_ROUNDS)
        val canReplan = hasReplanner && replanCount < replanLimit
        if (emergencyStopped || cancelled || outcome.lastErrorCode == ToolErrorCode.CANCELLED || ToolErrorCode.CANCELLED in codes) {
            return FailureRouteDecision(FailureRecoveryAction.GATE_OR_ABORT, "EMERGENCY_STOP_OR_CANCELLED", "Execution stopped or cancelled", ToolErrorCode.CANCELLED)
        }
        if (outcome.lastErrorCode == ToolErrorCode.BLOCKED_POLICY || ToolErrorCode.BLOCKED_POLICY in codes) {
            val approval = outcome.toolResults.any { it.data["requires_approval"] == true }
            return FailureRouteDecision(FailureRecoveryAction.GATE_OR_ABORT, "POLICY_OR_APPROVAL_BLOCKED", outcome.blockedReason ?: "Blocked by policy or approval gate", ToolErrorCode.BLOCKED_POLICY, approval)
        }
        if (totalToolCalls >= maxTotalToolCalls) return FailureRouteDecision(FailureRecoveryAction.GATE_OR_ABORT, "TOOL_BUDGET_EXHAUSTED", "Total tool call budget exhausted")
        if (outcome.lastErrorCode in setOf(ToolErrorCode.FATAL_FAILURE, ToolErrorCode.INTERNAL_ERROR)) {
            val code = requireNotNull(outcome.lastErrorCode)
            return FailureRouteDecision(FailureRecoveryAction.GATE_OR_ABORT, code.name, "Fatal or internal tool failure", code)
        }
        if (attempt < subtask.maxAttempts &&
            (outcome.lastErrorCode == ToolErrorCode.TRANSIENT_FAILURE || outcome.lastErrorCode == ToolErrorCode.TIMEOUT || outcome.retryableFailure)
        ) {
            return FailureRouteDecision(FailureRecoveryAction.RETRY_STEP, outcome.lastErrorCode?.name ?: "TRANSIENT_FAILURE", outcome.lastCorrectionHint ?: "Retrying subtask locally", outcome.lastErrorCode)
        }
        if (outcome.blockedReason != null || outcome.lastErrorCode in setOf(ToolErrorCode.STALE_STATE, ToolErrorCode.NOT_FOUND)) {
            if (canReplan) {
                val code = when (outcome.lastErrorCode) {
                    ToolErrorCode.STALE_STATE -> "PRECONDITION_DRIFT"
                    ToolErrorCode.NOT_FOUND -> "TARGET_NOT_FOUND"
                    else -> "PATH_BLOCKED"
                }
                return FailureRouteDecision(FailureRecoveryAction.REPLAN_REMAINING, code, outcome.blockedReason ?: "Precondition drifted or path blocked", outcome.lastErrorCode)
            }
            return FailureRouteDecision(FailureRecoveryAction.GATE_OR_ABORT, "REPLAN_BUDGET_EXHAUSTED", outcome.blockedReason ?: "Cannot replan remaining steps", outcome.lastErrorCode)
        }
        if (attempt < subtask.maxAttempts && (outcome.lastErrorCode in setOf(ToolErrorCode.TRANSIENT_FAILURE, ToolErrorCode.TIMEOUT, ToolErrorCode.DEBOUNCED, ToolErrorCode.CONFLICT, ToolErrorCode.INVALID_ARGS) || outcome.retryableFailure)) {
            return FailureRouteDecision(FailureRecoveryAction.RETRY_STEP, outcome.lastErrorCode?.name ?: "RETRYABLE_FAILURE", outcome.lastCorrectionHint ?: "Retrying subtask locally", outcome.lastErrorCode)
        }
        if (canReplan) {
            return FailureRouteDecision(FailureRecoveryAction.REPLAN_REMAINING, if (!criteriaPassed) "DONE_CRITERIA_UNMET" else "STEP_RETRIES_EXHAUSTED", "Replanning remaining subtasks after step failure", outcome.lastErrorCode)
        }
        if (hasReplanner && replanCount >= replanLimit) {
            return FailureRouteDecision(FailureRecoveryAction.GATE_OR_ABORT, "REPLAN_BUDGET_EXHAUSTED", "Replan budget exhausted", outcome.lastErrorCode)
        }
        return FailureRouteDecision(FailureRecoveryAction.GATE_OR_ABORT, if (attempt >= subtask.maxAttempts) "STEP_ATTEMPTS_EXHAUSTED" else "UNRECOVERABLE_FAILURE", "Subtask failed without available recovery", outcome.lastErrorCode)
    }
}
