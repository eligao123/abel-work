package org.mobileagent.v2.app.decomposer

import org.mobileagent.v2.app.tool.*

const val DEFAULT_MAX_REPLAN_ROUNDS = 4
const val MAX_REPLAN_ROUNDS = 8

enum class SubtaskStatus { PENDING, RUNNING, COMPLETED, RETRYING, REPLANNED, BLOCKED, FAILED, CANCELLED }
enum class FailureRecoveryAction { RETRY_STEP, REPLAN_REMAINING, GATE_OR_ABORT }
enum class PlanRunStatus { COMPLETED, REPLAN_EXHAUSTED, GATE_OR_ABORTED, FAILED, VALIDATION_FAILED }

data class SubtaskToolWhitelist(
    val allowedTools: Set<String> = emptySet(),
    val allowedCategories: Set<ToolCategory> = emptySet(),
    val allowHighRiskCommit: Boolean = false,
) {
    fun isEmpty(): Boolean = allowedTools.isEmpty() && allowedCategories.isEmpty()
    fun allows(spec: ToolSpec): Boolean {
        if ((spec.requiresApproval || spec.sideEffect == ToolSideEffect.HIGH_RISK_COMMIT) && !allowHighRiskCommit) return false
        return spec.name in allowedTools || spec.category in allowedCategories
    }
}

sealed interface DoneCriterion {
    data object AllToolCallsSucceeded : DoneCriterion
    data class RequiredToolSucceeded(val toolName: String) : DoneCriterion
    data class RequiredOutputKeys(val keys: Set<String>) : DoneCriterion
    data class StateFingerprintChanged(val baselineFingerprint: String? = null) : DoneCriterion
    data class CustomCriterion(val name: String, val predicate: (SubtaskExecutionOutcome) -> Boolean) : DoneCriterion
}

data class SubtaskSpec(
    val subtaskId: String, val goal: String, val dependsOn: List<String> = emptyList(),
    val toolWhitelist: SubtaskToolWhitelist, val doneCriteria: List<DoneCriterion> = listOf(DoneCriterion.AllToolCallsSucceeded),
    val maxAttempts: Int = 2, val timeoutMs: Long = 30_000L, val contextHints: Map<String, String> = emptyMap(),
)
data class EngineeringPlan(
    val planId: String, val taskId: String, val goal: String, val subtasks: List<SubtaskSpec>,
    val maxReplanRounds: Int = DEFAULT_MAX_REPLAN_ROUNDS, val maxTotalToolCalls: Int = 32, val revision: Int = 1,
)
data class SubtaskCheckpointHandoff(
    val planId: String, val taskId: String, val subtaskId: String, val planRevision: Int, val status: SubtaskStatus,
    val completedActions: List<String>, val artifacts: Map<String, String>, val postStateFingerprint: String? = null,
    val verificationConclusion: String = "", val residualRisks: List<String> = emptyList(), val attempts: Int,
    val durationMs: Long, val lastErrorCode: ToolErrorCode? = null, val timestampMs: Long = System.currentTimeMillis(),
) {
    fun toCompactSummary(maxChars: Int = 512): String {
        val safeArtifacts = artifacts.filterKeys { !Regex("(?i)(password|passwd|secret|token|api[_ -]?key|otp|pin|cvv|cookie|auth|phone|mobile|address|收货地址|配送地址|地址|订单号|order_id|order_no|trade_no|验证码)").containsMatchIn(it) }
        val text = "subtask=$subtaskId status=${status.name} actions=${completedActions.joinToString(",")} artifacts=$safeArtifacts verification=$verificationConclusion risks=${residualRisks.joinToString(",")} fingerprint=${postStateFingerprint.orEmpty()}"
        return ToolOutputSanitizer.truncateOutput(ToolOutputSanitizer.redact(text), maxChars.coerceAtLeast(64)).first
    }
}
data class SubtaskContextSlice(
    val planId: String, val taskId: String, val planGoal: String, val subtask: SubtaskSpec, val attempt: Int,
    val upstreamHandoffs: List<SubtaskCheckpointHandoff>, val scopedHints: Map<String, String>,
    val allowedToolNames: List<String>, val allowedToolPromptIndex: String,
    val previousAttemptErrorCode: ToolErrorCode? = null, val previousAttemptCorrectionHint: String? = null,
    val maxContextChars: Int = 2_048,
    val cancelSignal: () -> Boolean = { false },
    val sessionId: String = "",
) {
    fun renderCompactPrompt(): String {
        val text = buildString {
            appendLine("subtask=${subtask.subtaskId}")
            appendLine("goal=${subtask.goal}")
            appendLine("attempt=$attempt")
            appendLine("allowed_tools=${allowedToolNames.joinToString(",")}")
            appendLine("tool_index=$allowedToolPromptIndex")
            appendLine("hints=$scopedHints")
            upstreamHandoffs.forEach { appendLine("upstream=${it.toCompactSummary(384)}") }
            previousAttemptCorrectionHint?.let { appendLine("retry_hint=$it") }
        }
        return ToolOutputSanitizer.truncateOutput(ToolOutputSanitizer.redact(text), maxContextChars.coerceAtLeast(64)).first
    }
}
data class SubtaskToolInvocation(
    val toolName: String, val args: Map<String, Any?> = emptyMap(), val expectedFingerprint: String? = null,
    val currentFingerprintProvider: (() -> String?)? = null, val idempotencyKey: String? = null,
    val timeoutMs: Long? = null, val approvalGranted: Boolean = false,
)
data class SubtaskExecutionOutcome(
    val completedActions: List<String> = emptyList(), val toolResults: List<ToolResult> = emptyList(),
    val artifacts: Map<String, String> = emptyMap(), val postStateFingerprint: String? = null,
    val verificationConclusion: String = "", val residualRisks: List<String> = emptyList(),
    val blockedReason: String? = null, val lastErrorCode: ToolErrorCode? = null,
    val lastCorrectionHint: String? = null, val retryableFailure: Boolean = false,
)
fun interface SubtaskToolDispatcher { fun invoke(invocation: SubtaskToolInvocation): ToolResult }
fun interface SubtaskExecutor { fun execute(context: SubtaskContextSlice, dispatcher: SubtaskToolDispatcher): SubtaskExecutionOutcome }
data class FailureRouteDecision(
    val action: FailureRecoveryAction, val reasonCode: String, val detail: String,
    val errorCode: ToolErrorCode? = null, val requiresApproval: Boolean = false,
)
data class ReplanRequest(
    val plan: EngineeringPlan, val completedSubtaskIds: Set<String>,
    val completedHandoffs: Map<String, SubtaskCheckpointHandoff>, val failedSubtask: SubtaskSpec,
    val failureOutcome: SubtaskExecutionOutcome, val failureDecision: FailureRouteDecision, val replanRound: Int,
)
data class ReplanResult(val replacementRemainingSubtasks: List<SubtaskSpec>, val reason: String)
fun interface RemainingSubtaskReplanner { fun replan(request: ReplanRequest): ReplanResult? }
data class PlanValidationIssue(val code: String, val subtaskId: String?, val message: String)
data class PlanValidationResult(val valid: Boolean, val orderedSubtaskIds: List<String> = emptyList(), val issues: List<PlanValidationIssue> = emptyList())
data class SubtaskRunRecord(
    val subtaskId: String, val status: SubtaskStatus, val attempts: Int, val durationMs: Long,
    val lastErrorCode: ToolErrorCode?, val recoveryAction: FailureRecoveryAction?, val handoff: SubtaskCheckpointHandoff?,
)
data class DecomposerRunResult(
    val planId: String, val taskId: String, val status: PlanRunStatus, val finalPlanRevision: Int,
    val totalDurationMs: Long, val replanCount: Int, val totalToolCalls: Int, val completedSubtaskIds: List<String>,
    val failedSubtaskId: String? = null, val terminationAction: FailureRecoveryAction? = null,
    val terminationReasonCode: String? = null, val handoffSummary: String, val records: List<SubtaskRunRecord>,
    val checkpoints: Map<String, SubtaskCheckpointHandoff>, val validationIssues: List<PlanValidationIssue> = emptyList(),
)
