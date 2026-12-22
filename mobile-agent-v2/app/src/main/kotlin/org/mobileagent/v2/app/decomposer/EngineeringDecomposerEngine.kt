package org.mobileagent.v2.app.decomposer

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.tool.*
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalBroker
import org.mobileagent.v2.app.tool.approval.OneTimeHighRiskApprovalVerifier
import java.util.ArrayDeque

class EngineeringDecomposerEngine(
    private val pipeline: ToolPipeline,
    private val checkpointStore: SubtaskCheckpointStore,
    private val validator: EngineeringPlanValidator = EngineeringPlanValidator(pipeline.registry),
    private val failureRouter: SubtaskFailureRouter = SubtaskFailureRouter(),
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val allowHighRiskTools: Boolean = false,
    private val highRiskApprovalBroker: HighRiskApprovalBroker? = null,
) {
    fun execute(
        plan: EngineeringPlan, executor: SubtaskExecutor, replanner: RemainingSubtaskReplanner? = null,
        sessionId: String = plan.taskId, cancelSignal: () -> Boolean = { false }, baseMetadata: Map<String, String> = emptyMap(),
        progressListener: DecomposerProgressListener? = null,
    ): DecomposerRunResult {
        val started = nowMs()
        val completedIds = linkedSetOf<String>()
        val records = mutableListOf<SubtaskRunRecord>()
        var totalCalls = 0
        var replans = 0
        var activePlan = plan
        var progressSequence = 0L
        var terminalProgressSent = false
        val progressStates = linkedMapOf<String, DecomposerProgressStatus>()
        val progressAttempts = linkedMapOf<String, Int>()
        val progressRecovery = linkedMapOf<String, FailureRecoveryAction?>()
        val progressHandoffs = linkedMapOf<String, SubtaskCheckpointHandoff>()
        plan.subtasks.forEach { progressStates[it.subtaskId] = DecomposerProgressStatus.WAITING }
        fun halted() = emergencyStopBus.isKilled() || runCatching(cancelSignal).getOrDefault(true)
        fun emitProgress(
            event: DecomposerProgressEvent,
            changedSubtaskId: String? = null,
            detail: String? = null,
            terminalStatus: PlanRunStatus? = null,
        ) {
            val listener = progressListener ?: return
            val readyIds = activePlan.subtasks.filter { subtask ->
                progressStates[subtask.subtaskId] == DecomposerProgressStatus.WAITING &&
                    subtask.dependsOn.all { progressStates[it] == DecomposerProgressStatus.COMPLETED }
            }.mapTo(hashSetOf()) { it.subtaskId }
            val subtaskSnapshots = activePlan.subtasks.map { subtask ->
                val status = progressStates[subtask.subtaskId]
                    ?: if (subtask.subtaskId in readyIds) DecomposerProgressStatus.READY else DecomposerProgressStatus.WAITING
                DecomposerSubtaskProgress(
                    subtaskId = subtask.subtaskId,
                    goal = ToolOutputSanitizer.redact(subtask.goal).take(240),
                    dependsOn = subtask.dependsOn.toList(),
                    status = if (status == DecomposerProgressStatus.WAITING && subtask.subtaskId in readyIds) {
                        DecomposerProgressStatus.READY
                    } else status,
                    attempt = progressAttempts[subtask.subtaskId] ?: 0,
                    failureRecoveryAction = progressRecovery[subtask.subtaskId],
                    checkpointSummary = progressHandoffs[subtask.subtaskId]?.toCompactSummary(240),
                )
            }
            progressSequence++
            val snapshot = DecomposerProgressSnapshot(
                planId = activePlan.planId,
                taskId = activePlan.taskId,
                sessionId = sessionId,
                revision = activePlan.revision,
                sequence = progressSequence,
                planStatus = when (terminalStatus) {
                    null -> DecomposerProgressPlanStatus.RUNNING
                    PlanRunStatus.COMPLETED -> DecomposerProgressPlanStatus.COMPLETED
                    PlanRunStatus.REPLAN_EXHAUSTED -> DecomposerProgressPlanStatus.REPLAN_EXHAUSTED
                    PlanRunStatus.GATE_OR_ABORTED -> DecomposerProgressPlanStatus.GATE_OR_ABORTED
                    PlanRunStatus.FAILED -> DecomposerProgressPlanStatus.FAILED
                    PlanRunStatus.VALIDATION_FAILED -> DecomposerProgressPlanStatus.VALIDATION_FAILED
                },
                event = event,
                subtasks = subtaskSnapshots.toList(),
                changedSubtaskId = changedSubtaskId,
                detail = detail?.let(ToolOutputSanitizer::redact)?.take(240),
            )
            runCatching { listener.onProgress(snapshot) }
        }
        fun result(status: PlanRunStatus, failedId: String? = null, action: FailureRecoveryAction? = null, reason: String? = null, issues: List<PlanValidationIssue> = emptyList()): DecomposerRunResult {
            if (!terminalProgressSent) {
                terminalProgressSent = true
                emitProgress(DecomposerProgressEvent.PLAN_FINISHED, failedId, reason, status)
            }
            val checkpoints = checkpointStore.readCompletedHandoffs(plan.taskId, plan.planId).filterKeys { it in completedIds }
            val summary = buildString {
                append("status=${status.name} reason=${reason ?: "NONE"} completed=${completedIds.size}")
                checkpoints.values.forEach { checkpoint ->
                    append('\n')
                    append(checkpoint.toCompactSummary(384))
                }
            }
            return DecomposerRunResult(plan.planId, plan.taskId, status, activePlan.revision, (nowMs() - started).coerceAtLeast(0), replans, totalCalls,
                completedIds.toList(), failedId, action, reason, ToolOutputSanitizer.redact(summary).take(2048), records.toList(), checkpoints, issues)
        }
        fun logPlan(status: PlanRunStatus, reason: String? = null) = MarsDiagLog.decomposerPlan(plan.planId, plan.taskId, status.name, activePlan.revision, replans, totalCalls, completedIds.size, reason)
        emitProgress(DecomposerProgressEvent.PLAN_STARTED)
        if (halted()) {
            checkpointStore.transitionTaskStateSafely(plan.taskId, "CANCELLED")
            logPlan(PlanRunStatus.GATE_OR_ABORTED, "EMERGENCY_STOP_OR_CANCELLED")
            return result(PlanRunStatus.GATE_OR_ABORTED, action = FailureRecoveryAction.GATE_OR_ABORT, reason = "EMERGENCY_STOP_OR_CANCELLED")
        }
        val validation = validator.validate(plan, allowHighRiskTools)
        if (!validation.valid) {
            logPlan(PlanRunStatus.VALIDATION_FAILED, "PLAN_VALIDATION_FAILED")
            return result(PlanRunStatus.VALIDATION_FAILED, reason = "PLAN_VALIDATION_FAILED", issues = validation.issues)
        }
        checkpointStore.transitionTaskStateSafely(plan.taskId, "RUNNING")
        checkpointStore.savePlanManifest(plan.taskId, plan.planId, plan.revision, "RUNNING", emptyList())
        val specsById = plan.subtasks.associateBy { it.subtaskId }
        val queue = ArrayDeque(validation.orderedSubtaskIds.mapNotNull(specsById::get))
        val completedHandoffs = linkedMapOf<String, SubtaskCheckpointHandoff>()
        while (queue.isNotEmpty()) {
            if (halted()) {
                checkpointStore.transitionTaskStateSafely(plan.taskId, "CANCELLED")
                checkpointStore.savePlanManifest(plan.taskId, plan.planId, activePlan.revision, "CANCELLED", completedIds.toList())
                logPlan(PlanRunStatus.GATE_OR_ABORTED, "EMERGENCY_STOP_OR_CANCELLED")
                return result(PlanRunStatus.GATE_OR_ABORTED, action = FailureRecoveryAction.GATE_OR_ABORT, reason = "EMERGENCY_STOP_OR_CANCELLED")
            }
            val subtask = queue.removeFirst()
            var previousCode: ToolErrorCode? = null
            var previousHint: String? = null
            var finished = false
            for (attempt in 1..subtask.maxAttempts) {
                if (halted()) break
                progressStates[subtask.subtaskId] = DecomposerProgressStatus.RUNNING
                progressAttempts[subtask.subtaskId] = attempt
                emitProgress(DecomposerProgressEvent.SUBTASK_STARTED, subtask.subtaskId)
                val attemptStart = nowMs()
                val specs = pipeline.registry.listSpecs().filter(subtask.toolWhitelist::allows)
                val cleanHints = subtask.contextHints.filterKeys { !Regex("(?i)(password|passwd|secret|token|api[_ -]?key|otp|pin|cvv|cookie|auth|phone|mobile|address|收货地址|配送地址|地址|订单号|order_id|order_no|trade_no|验证码)").containsMatchIn(it) }
                    .mapValues { ToolOutputSanitizer.redact(it.value).take(240) }
                val context = SubtaskContextSlice(activePlan.planId, activePlan.taskId, activePlan.goal, subtask, attempt,
                    subtask.dependsOn.mapNotNull(completedHandoffs::get), cleanHints, specs.map { it.name },
                    specs.joinToString("\n") { "${it.name}: ${it.description}" }, previousCode, previousHint,
                    cancelSignal = cancelSignal, sessionId = sessionId)
                val dispatched = mutableListOf<ToolResult>()
                val dispatcher = SubtaskToolDispatcher { invocation ->
                    val registered = pipeline.registry.getSpec(invocation.toolName)
                    val denied = when {
                        halted() -> ToolResult(false, invocation.toolName, registered?.category ?: ToolCategory.TASK_STATE, "Execution cancelled", errorCode = ToolErrorCode.CANCELLED)
                        totalCalls >= activePlan.maxTotalToolCalls -> ToolResult(false, invocation.toolName, registered?.category ?: ToolCategory.TASK_STATE,
                            "Total tool call budget exhausted", errorCode = ToolErrorCode.BLOCKED_POLICY, errorDetail = "Total tool call budget exhausted")
                        else -> null
                    }
                    if (denied != null) { dispatched += denied; return@SubtaskToolDispatcher denied }
                    totalCalls++
                    val callId = "${activePlan.planId}:${subtask.subtaskId}:$attempt:$totalCalls"
                    val callMetadata = baseMetadata + mapOf(
                        "plan_id" to activePlan.planId,
                        "subtask_id" to subtask.subtaskId,
                        "attempt" to attempt.toString(),
                    )
                    val approvalBroker = highRiskApprovalBroker
                    val approvalCredential = if (allowHighRiskTools &&
                        subtask.toolWhitelist.allowHighRiskCommit && approvalBroker != null
                    ) {
                        val binding = OneTimeHighRiskApprovalVerifier.bindingFor(
                            invocation.toolName, invocation.args, invocation.expectedFingerprint,
                            callMetadata["capture_id"], activePlan.planId, subtask.subtaskId, callId,
                            nowMs() + (invocation.timeoutMs ?: subtask.timeoutMs).coerceAtLeast(1L),
                        )
                        binding?.let { runCatching { approvalBroker.request(it) }.getOrNull() }
                    } else null
                    val callContext = ToolCallContext(
                        callId = callId, sessionId = sessionId,
                        taskId = activePlan.taskId, caller = "decomposer:${subtask.subtaskId}", timeoutMs = invocation.timeoutMs ?: subtask.timeoutMs,
                        expectedFingerprint = invocation.expectedFingerprint, currentFingerprintProvider = invocation.currentFingerprintProvider,
                        idempotencyKey = invocation.idempotencyKey,
                        approvalGranted = false,
                        cancelSignal = cancelSignal, emergencyStopBus = emergencyStopBus,
                        policyOverride = ToolPolicyEvaluator { spec, _, _ ->
                            if (subtask.toolWhitelist.allows(spec)) ToolPolicyVerdict.Allow
                            else ToolPolicyVerdict.Deny("SUBTASK_TOOL_NOT_WHITELISTED", "Tool is outside subtask whitelist")
                        },
                        metadata = callMetadata,
                        approvalCredential = approvalCredential,
                    )
                    val result = pipeline.execute(invocation.toolName, invocation.args, callContext)
                    val policyResult = if (registered != null && !subtask.toolWhitelist.allows(registered) && result.errorCode == ToolErrorCode.INVALID_ARGS) {
                        result.copy(
                            errorCode = ToolErrorCode.BLOCKED_POLICY,
                            data = result.data + ("reason_code" to "SUBTASK_TOOL_NOT_WHITELISTED"),
                        )
                    } else result
                    dispatched += policyResult
                    policyResult
                }
                val rawOutcome = runCatching { executor.execute(context, dispatcher) }.getOrElse { error ->
                    SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.INTERNAL_ERROR, residualRisks = listOf(error.javaClass.simpleName))
                }
                val allResults = if (rawOutcome.toolResults.isEmpty()) dispatched.toList() else {
                    (rawOutcome.toolResults + dispatched.filter { it.errorCode in setOf(ToolErrorCode.CANCELLED, ToolErrorCode.BLOCKED_POLICY) }).distinct()
                }
                val decisive = allResults.firstOrNull { it.errorCode == ToolErrorCode.CANCELLED }
                    ?: allResults.firstOrNull { it.errorCode == ToolErrorCode.BLOCKED_POLICY }
                    ?: allResults.lastOrNull { !it.ok }
                val effectiveCode = decisive?.errorCode ?: rawOutcome.lastErrorCode
                val effectiveHint = rawOutcome.lastCorrectionHint ?: decisive?.correctionHint
                val outcome = rawOutcome.copy(toolResults = allResults, lastErrorCode = effectiveCode, lastCorrectionHint = effectiveHint,
                    retryableFailure = rawOutcome.retryableFailure || decisive?.retryable == true)
                val effectiveFingerprint = outcome.postStateFingerprint ?: allResults.lastOrNull {
                    it.ok && !it.postStateFingerprint.isNullOrBlank()
                }?.postStateFingerprint
                val latestUpstreamFingerprint = subtask.dependsOn.mapNotNull { completedHandoffs[it]?.postStateFingerprint }.lastOrNull()
                val haltedNow = halted()
                val criteriaPassed = !haltedNow && outcome.blockedReason == null && effectiveCode == null && subtask.doneCriteria.all { criterion ->
                    when (criterion) {
                        DoneCriterion.AllToolCallsSucceeded -> allResults.all { it.ok }
                        is DoneCriterion.RequiredToolSucceeded -> allResults.any { it.toolName == criterion.toolName && it.ok }
                        is DoneCriterion.RequiredOutputKeys -> {
                            val outputKeys = outcome.artifacts.filterValues { it?.toString()?.isNotBlank() == true }.keys +
                                allResults.filter { it.ok }.flatMap { result ->
                                    result.data.filterValues { it?.toString()?.isNotBlank() == true }.keys
                                }
                            outputKeys.containsAll(criterion.keys)
                        }
                        is DoneCriterion.StateFingerprintChanged -> effectiveFingerprint != null &&
                            effectiveFingerprint != (criterion.baselineFingerprint ?: latestUpstreamFingerprint)
                        is DoneCriterion.CustomCriterion -> runCatching { criterion.predicate(outcome) }.getOrDefault(false)
                    }
                }
                val duration = (nowMs() - attemptStart).coerceAtLeast(0L)
                if (criteriaPassed) {
                    val handoff = checkpointStore.saveHandoff(SubtaskCheckpointHandoff(activePlan.planId, activePlan.taskId, subtask.subtaskId,
                        activePlan.revision, SubtaskStatus.COMPLETED, outcome.completedActions, outcome.artifacts, effectiveFingerprint,
                        outcome.verificationConclusion, outcome.residualRisks, attempt, duration))
                    completedIds += subtask.subtaskId
                    completedHandoffs[subtask.subtaskId] = handoff
                    progressHandoffs[subtask.subtaskId] = handoff
                    progressStates[subtask.subtaskId] = DecomposerProgressStatus.COMPLETED
                    progressRecovery[subtask.subtaskId] = null
                    records += SubtaskRunRecord(subtask.subtaskId, SubtaskStatus.COMPLETED, attempt, duration, null, null, handoff)
                    MarsDiagLog.decomposerSubtask(activePlan.planId, activePlan.taskId, subtask.subtaskId, "COMPLETED", attempt, duration, null, null, totalCalls)
                    emitProgress(DecomposerProgressEvent.SUBTASK_COMPLETED, subtask.subtaskId)
                    finished = true
                    break
                }
                val decision = if (totalCalls >= activePlan.maxTotalToolCalls && effectiveCode == ToolErrorCode.BLOCKED_POLICY &&
                    allResults.any { it.errorDetail == "Total tool call budget exhausted" }
                ) FailureRouteDecision(FailureRecoveryAction.GATE_OR_ABORT, "TOOL_BUDGET_EXHAUSTED", "Total tool call budget exhausted")
                else failureRouter.route(subtask, attempt, outcome, criteriaPassed, emergencyStopBus.isKilled(), runCatching(cancelSignal).getOrDefault(false),
                    replans, activePlan.maxReplanRounds, replanner != null, totalCalls, activePlan.maxTotalToolCalls)
                when (decision.action) {
                    FailureRecoveryAction.RETRY_STEP -> {
                        progressStates[subtask.subtaskId] = DecomposerProgressStatus.READY
                        progressRecovery[subtask.subtaskId] = decision.action
                        previousCode = effectiveCode
                        previousHint = effectiveHint?.let(ToolOutputSanitizer::redact)?.take(240)
                        records += SubtaskRunRecord(subtask.subtaskId, SubtaskStatus.RETRYING, attempt, duration, effectiveCode, decision.action, null)
                        MarsDiagLog.decomposerSubtask(activePlan.planId, activePlan.taskId, subtask.subtaskId, "RETRYING", attempt, duration, effectiveCode?.name, decision.action.name, totalCalls)
                        emitProgress(DecomposerProgressEvent.SUBTASK_RETRYING, subtask.subtaskId, decision.reasonCode)
                    }
                    FailureRecoveryAction.REPLAN_REMAINING -> {
                        replans++
                        val proposal = runCatching { replanner?.replan(ReplanRequest(activePlan, completedIds.toSet(), completedHandoffs.toMap(), subtask, outcome, decision, replans)) }.getOrNull()
                        val replacement = proposal?.replacementRemainingSubtasks.orEmpty()
                        val replannedValidation = if (proposal == null) null else validator.validateRemainingSubgraph(completedIds, replacement, allowHighRiskTools)
                        if (proposal == null || replannedValidation == null || !replannedValidation.valid) {
                            val terminal = decision.copy(action = FailureRecoveryAction.GATE_OR_ABORT, reasonCode = "REPLAN_INVALID_OR_UNAVAILABLE")
                            val failed = saveTerminal(subtask, activePlan, attempt, duration, outcome, SubtaskStatus.FAILED)
                            progressStates[subtask.subtaskId] = DecomposerProgressStatus.FAILED
                            progressRecovery[subtask.subtaskId] = terminal.action
                            progressHandoffs[subtask.subtaskId] = failed
                            records += SubtaskRunRecord(subtask.subtaskId, SubtaskStatus.FAILED, attempt, duration, effectiveCode, terminal.action, failed)
                            checkpointStore.savePlanManifest(plan.taskId, plan.planId, activePlan.revision, "FAILED", completedIds.toList())
                            checkpointStore.transitionTaskStateSafely(plan.taskId, "FAILED")
                            MarsDiagLog.decomposerSubtask(activePlan.planId, activePlan.taskId, subtask.subtaskId, "FAILED", attempt, duration, effectiveCode?.name, terminal.action.name, totalCalls)
                            emitProgress(DecomposerProgressEvent.SUBTASK_FAILED, subtask.subtaskId, terminal.reasonCode)
                            logPlan(PlanRunStatus.GATE_OR_ABORTED, terminal.reasonCode)
                            return result(PlanRunStatus.GATE_OR_ABORTED, subtask.subtaskId, terminal.action, terminal.reasonCode)
                        }
                        val completedSpecs = activePlan.subtasks.filter { it.subtaskId in completedIds }
                        activePlan = activePlan.copy(revision = activePlan.revision + 1, subtasks = completedSpecs + replacement)
                        replacement.forEach { replacementSubtask ->
                            progressStates[replacementSubtask.subtaskId] = DecomposerProgressStatus.WAITING
                            progressAttempts.remove(replacementSubtask.subtaskId)
                            progressRecovery.remove(replacementSubtask.subtaskId)
                            progressHandoffs.remove(replacementSubtask.subtaskId)
                        }
                        queue.clear()
                        val replaceById = replacement.associateBy { it.subtaskId }
                        replannedValidation.orderedSubtaskIds.mapNotNull(replaceById::get).forEach(queue::addLast)
                        checkpointStore.savePlanManifest(plan.taskId, plan.planId, activePlan.revision, "RUNNING", completedIds.toList())
                        records += SubtaskRunRecord(subtask.subtaskId, SubtaskStatus.REPLANNED, attempt, duration, effectiveCode, decision.action, null)
                        MarsDiagLog.decomposerSubtask(activePlan.planId, activePlan.taskId, subtask.subtaskId, "REPLANNED", attempt, duration, effectiveCode?.name, decision.action.name, totalCalls)
                        emitProgress(DecomposerProgressEvent.PLAN_REPLANNED, subtask.subtaskId, proposal.reason)
                        finished = true
                    }
                    FailureRecoveryAction.GATE_OR_ABORT -> {
                        val terminalStatus = if (decision.reasonCode == "REPLAN_BUDGET_EXHAUSTED") {
                            PlanRunStatus.REPLAN_EXHAUSTED
                        } else {
                            PlanRunStatus.GATE_OR_ABORTED
                        }
                        val status = when (decision.reasonCode) {
                            "EMERGENCY_STOP_OR_CANCELLED" -> SubtaskStatus.CANCELLED
                            "POLICY_OR_APPROVAL_BLOCKED" -> SubtaskStatus.BLOCKED
                            else -> SubtaskStatus.FAILED
                        }
                        val handoff = saveTerminal(subtask, activePlan, attempt, duration, outcome, status)
                        progressStates[subtask.subtaskId] = when (status) {
                            SubtaskStatus.CANCELLED -> DecomposerProgressStatus.CANCELLED
                            SubtaskStatus.BLOCKED -> DecomposerProgressStatus.BLOCKED
                            else -> DecomposerProgressStatus.FAILED
                        }
                        progressRecovery[subtask.subtaskId] = decision.action
                        progressHandoffs[subtask.subtaskId] = handoff
                        records += SubtaskRunRecord(subtask.subtaskId, status, attempt, duration, effectiveCode, decision.action, handoff)
                        val taskState = if (status == SubtaskStatus.CANCELLED) "CANCELLED" else "FAILED"
                        checkpointStore.savePlanManifest(plan.taskId, plan.planId, activePlan.revision, taskState, completedIds.toList())
                        checkpointStore.transitionTaskStateSafely(plan.taskId, taskState)
                        MarsDiagLog.decomposerSubtask(activePlan.planId, activePlan.taskId, subtask.subtaskId, status.name, attempt, duration, effectiveCode?.name, decision.action.name, totalCalls)
                        when (status) {
                            SubtaskStatus.BLOCKED -> emitProgress(DecomposerProgressEvent.SUBTASK_BLOCKED, subtask.subtaskId, decision.reasonCode)
                            SubtaskStatus.CANCELLED -> emitProgress(DecomposerProgressEvent.SUBTASK_CANCELLED, subtask.subtaskId, decision.reasonCode)
                            else -> emitProgress(DecomposerProgressEvent.SUBTASK_FAILED, subtask.subtaskId, decision.reasonCode)
                        }
                        logPlan(terminalStatus, decision.reasonCode)
                        return result(terminalStatus, subtask.subtaskId, decision.action, decision.reasonCode)
                    }
                }
                if (finished) break
            }
            if (!finished && halted()) {
                progressStates[subtask.subtaskId] = DecomposerProgressStatus.CANCELLED
                progressRecovery[subtask.subtaskId] = FailureRecoveryAction.GATE_OR_ABORT
                emitProgress(DecomposerProgressEvent.SUBTASK_CANCELLED, subtask.subtaskId, "EMERGENCY_STOP_OR_CANCELLED")
                checkpointStore.transitionTaskStateSafely(plan.taskId, "CANCELLED")
                checkpointStore.savePlanManifest(plan.taskId, plan.planId, activePlan.revision, "CANCELLED", completedIds.toList())
                logPlan(PlanRunStatus.GATE_OR_ABORTED, "EMERGENCY_STOP_OR_CANCELLED")
                return result(PlanRunStatus.GATE_OR_ABORTED, subtask.subtaskId, FailureRecoveryAction.GATE_OR_ABORT, "EMERGENCY_STOP_OR_CANCELLED")
            }
        }
        checkpointStore.transitionTaskStateSafely(plan.taskId, "COMPLETED")
        checkpointStore.savePlanManifest(plan.taskId, plan.planId, activePlan.revision, "COMPLETED", completedIds.toList())
        logPlan(PlanRunStatus.COMPLETED)
        return result(PlanRunStatus.COMPLETED)
    }

    private fun saveTerminal(
        subtask: SubtaskSpec, plan: EngineeringPlan, attempt: Int, duration: Long,
        outcome: SubtaskExecutionOutcome, status: SubtaskStatus,
    ): SubtaskCheckpointHandoff = checkpointStore.saveHandoff(SubtaskCheckpointHandoff(
        plan.planId, plan.taskId, subtask.subtaskId, plan.revision, status, outcome.completedActions, outcome.artifacts,
        outcome.postStateFingerprint, outcome.verificationConclusion, outcome.residualRisks + listOfNotNull(outcome.blockedReason),
        attempt, duration, outcome.lastErrorCode,
    ))
}
