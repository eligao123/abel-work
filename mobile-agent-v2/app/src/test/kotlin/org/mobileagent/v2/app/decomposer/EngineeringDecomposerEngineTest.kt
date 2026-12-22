package org.mobileagent.v2.app.decomposer

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.tool.*

class EngineeringDecomposerEngineTest {
    private lateinit var emergencyStopBus: EmergencyStopBus
    private lateinit var registry: ToolRegistry
    private lateinit var pipeline: ToolPipeline
    private lateinit var auditRecords: MutableList<ToolAuditMetrics>
    private lateinit var states: TaskStateStore
    private lateinit var store: SubtaskCheckpointStore

    @BeforeEach fun setUp() {
        emergencyStopBus = EmergencyStopBus()
        MarsDiagLog.clearBufferForTesting()
        auditRecords = mutableListOf()
        registry = ToolRegistry()
        registry.register(ToolSpec("safe_tool", ToolCategory.TASK_STATE, "Perform safe state read", ToolSideEffect.READ_ONLY)) { _, _, _ -> ToolResult(true, "safe_tool", ToolCategory.TASK_STATE, "done", data = mapOf("verified" to true)) }
        registry.register(ToolSpec("other_tool", ToolCategory.EXTERNAL_DIAG, "Perform other safe read", ToolSideEffect.READ_ONLY)) { _, _, _ -> ToolResult(true, "other_tool", ToolCategory.EXTERNAL_DIAG, "done") }
        pipeline = ToolPipeline(registry, auditSink = ToolAuditSink { auditRecords += it })
        states = TaskStateStore()
        store = SubtaskCheckpointStore(states)
    }

    @AfterEach fun tearDown() { MarsDiagLog.clearBufferForTesting() }

    private fun engine(bus: EmergencyStopBus = emergencyStopBus) = EngineeringDecomposerEngine(pipeline, store, emergencyStopBus = bus)
    private fun task(id: String) = SubtaskSpec(id, "perform $id", toolWhitelist = SubtaskToolWhitelist(allowedTools = setOf("safe_tool")))
    private fun plan(taskId: String, steps: List<SubtaskSpec>, calls: Int = 10, replans: Int = 1) = EngineeringPlan("plan_$taskId", taskId, "test goal", steps, replans, calls)
    private fun executeSafe(context: SubtaskContextSlice, dispatcher: SubtaskToolDispatcher): SubtaskExecutionOutcome {
        val result = dispatcher.invoke(SubtaskToolInvocation("safe_tool"))
        return SubtaskExecutionOutcome(completedActions = listOf(context.subtask.subtaskId), toolResults = listOf(result), artifacts = mapOf("verified" to "yes"), lastErrorCode = result.errorCode)
    }

    @Test fun executesSequentialAndDiamondDagWithOnlyDirectHandoffs() {
        val steps = listOf(
            task("root"),
            task("left").copy(dependsOn = listOf("root")),
            task("right").copy(dependsOn = listOf("root")),
            task("join").copy(dependsOn = listOf("left", "right")),
        )
        val seen = mutableMapOf<String, SubtaskContextSlice>()
        val result = engine().execute(plan("dag", steps), SubtaskExecutor { context, dispatcher ->
            seen[context.subtask.subtaskId] = context
            executeSafe(context, dispatcher)
        })
        assertEquals(PlanRunStatus.COMPLETED, result.status)
        assertEquals(listOf("root", "left", "right", "join"), result.records.filter { it.status == SubtaskStatus.COMPLETED }.map { it.subtaskId })
        assertEquals(listOf("left", "right"), seen.getValue("join").upstreamHandoffs.map { it.subtaskId })
        assertEquals(listOf("safe_tool"), seen.getValue("join").allowedToolNames)
        assertEquals("COMPLETED", states.get("dag")?.state)
        assertNotNull(states.readCheckpoint("dag", "decomposer_plan_plan_dag_manifest"))
    }

    @Test fun enforcesWhitelistAndDoneCriteriaAndPersistsSuccessfulHandoff() {
        val outcomeSeen = mutableListOf<DoneCriterion>()
        val step = task("verify").copy(doneCriteria = listOf(
            DoneCriterion.AllToolCallsSucceeded,
            DoneCriterion.RequiredToolSucceeded("safe_tool"),
            DoneCriterion.RequiredOutputKeys(setOf("verified")),
            DoneCriterion.StateFingerprintChanged("before"),
            DoneCriterion.CustomCriterion("yes") { it.verificationConclusion == "verified" },
        ))
        outcomeSeen += step.doneCriteria
        val criteriaResult = engine().execute(plan("criteria_pass", listOf(step)), SubtaskExecutor { context, dispatcher ->
            val accepted = dispatcher.invoke(SubtaskToolInvocation("safe_tool"))
            SubtaskExecutionOutcome(toolResults = listOf(accepted), artifacts = mapOf("verified" to "yes"), postStateFingerprint = "after", verificationConclusion = "verified")
        })
        assertEquals(PlanRunStatus.COMPLETED, criteriaResult.status)

        var policyExecutions = 0
        val result = engine().execute(plan("criteria", listOf(step, task("following").copy(dependsOn = listOf("verify")))), SubtaskExecutor { context, dispatcher ->
            policyExecutions++
            val denied = dispatcher.invoke(SubtaskToolInvocation("other_tool"))
            assertEquals(ToolErrorCode.BLOCKED_POLICY, denied.errorCode)
            assertEquals("SUBTASK_TOOL_NOT_WHITELISTED", denied.data["reason_code"])
            assertTrue(auditRecords.any { it.toolName == "other_tool" && it.errorCode == ToolErrorCode.BLOCKED_POLICY })
            assertTrue(MarsDiagLog.recentEntries().any { it.event == "TOOL_EXEC" && "error_code=BLOCKED_POLICY" in it.message })
            val accepted = dispatcher.invoke(SubtaskToolInvocation("safe_tool"))
            SubtaskExecutionOutcome(toolResults = listOf(accepted), artifacts = mapOf("verified" to "yes"), postStateFingerprint = "after", verificationConclusion = "verified")
        })
        assertEquals(PlanRunStatus.GATE_OR_ABORTED, result.status)
        assertTrue(outcomeSeen.isNotEmpty())
        assertEquals(SubtaskStatus.BLOCKED, result.records.last().status)
        assertEquals(1, policyExecutions)
    }

    @Test fun upgradesInvalidArgumentsFromAnOutOfWhitelistToolToPolicyBlocked() {
        val result = engine().execute(plan("invalid_whitelist_args", listOf(task("only_safe"))), SubtaskExecutor { _, dispatcher ->
            val denied = dispatcher.invoke(SubtaskToolInvocation("other_tool", args = mapOf("unexpected" to "value")))
            assertEquals(ToolErrorCode.BLOCKED_POLICY, denied.errorCode)
            assertEquals("SUBTASK_TOOL_NOT_WHITELISTED", denied.data["reason_code"])
            SubtaskExecutionOutcome(toolResults = listOf(denied))
        })
        assertEquals(ToolErrorCode.INVALID_ARGS, auditRecords.last { it.toolName == "other_tool" }.errorCode)
        assertEquals(PlanRunStatus.GATE_OR_ABORTED, result.status)
    }

    @Test fun retriesInvalidArgumentsWithHintThenCompletesAndReplansStaleState() {
        var attempts = 0
        val retryResult = engine().execute(plan("retry", listOf(task("retry"))), SubtaskExecutor { context, dispatcher ->
            attempts++
            if (attempts == 1) SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.INVALID_ARGS, lastCorrectionHint = "use safe args")
            else {
                assertEquals("use safe args", context.previousAttemptCorrectionHint)
                executeSafe(context, dispatcher)
            }
        })
        assertEquals(PlanRunStatus.COMPLETED, retryResult.status)
        assertEquals(2, attempts)
        assertTrue(retryResult.records.any { it.status == SubtaskStatus.RETRYING })

        val done = task("done")
        val blocked = task("blocked").copy(dependsOn = listOf("done"))
        val plan = plan("replan", listOf(done, blocked))
        var replanSeen = false
        val replanned = engine().execute(plan, SubtaskExecutor { context, dispatcher ->
            if (context.subtask.subtaskId == "blocked") SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.STALE_STATE)
            else executeSafe(context, dispatcher)
        }, RemainingSubtaskReplanner { request ->
            replanSeen = true
            assertEquals(SubtaskStatus.COMPLETED, request.completedHandoffs.getValue("done").status)
            ReplanResult(listOf(task("replacement").copy(dependsOn = listOf("done"))), "retry path")
        })
        assertTrue(replanSeen)
        assertEquals(PlanRunStatus.COMPLETED, replanned.status)
        assertEquals(2, replanned.finalPlanRevision)
        assertEquals(SubtaskStatus.COMPLETED, store.readHandoff("replan", "plan_replan", "done")?.status)
    }

    @Test fun retriesTransientFailuresAndEscalatesUnavailableOrExhaustedReplanning() {
        var attempts = 0
        val transient = engine().execute(plan("transient", listOf(task("retry"))), SubtaskExecutor { context, dispatcher ->
            attempts++
            if (attempts == 1) SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.TRANSIENT_FAILURE, retryableFailure = true)
            else executeSafe(context, dispatcher)
        })
        assertEquals(PlanRunStatus.COMPLETED, transient.status)
        assertEquals(2, attempts)

        val noBudget = engine().execute(plan("no_replan_budget", listOf(task("stale")), replans = 0), SubtaskExecutor { _, _ ->
            SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.STALE_STATE)
        }, RemainingSubtaskReplanner { error("Must not be called") })
        assertEquals(PlanRunStatus.REPLAN_EXHAUSTED, noBudget.status)
        assertEquals("REPLAN_BUDGET_EXHAUSTED", noBudget.terminationReasonCode)

        val invalidPlan = plan("invalid_replan", listOf(task("done"), task("stale").copy(dependsOn = listOf("done"))))
        val unavailable = engine().execute(invalidPlan, SubtaskExecutor { context, dispatcher ->
            if (context.subtask.subtaskId == "stale") SubtaskExecutionOutcome(blockedReason = "No safe path")
            else executeSafe(context, dispatcher)
        }, RemainingSubtaskReplanner { ReplanResult(listOf(task("done")), "overwrite") })
        assertEquals("REPLAN_INVALID_OR_UNAVAILABLE", unavailable.terminationReasonCode)
        assertEquals(SubtaskStatus.FAILED, unavailable.records.last().status)
    }

    @Test fun emergencyStopAndToolBudgetStopFurtherDispatch() {
        val bus = EmergencyStopBus()
        var ran = 0
        var clockCalls = 0
        val stoppedProgress = mutableListOf<DecomposerProgressSnapshot>()
        val stoppingEngine = EngineeringDecomposerEngine(pipeline, store, emergencyStopBus = bus, nowMs = {
            clockCalls++
            if (clockCalls == 3) bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
            clockCalls.toLong()
        })
        val stopped = stoppingEngine.execute(plan("stop", listOf(task("first"), task("second"))), SubtaskExecutor { context, dispatcher ->
            ran++
            assertEquals("first", context.subtask.subtaskId)
            executeSafe(context, dispatcher)
        }, progressListener = DecomposerProgressListener(stoppedProgress::add))
        assertEquals(PlanRunStatus.GATE_OR_ABORTED, stopped.status)
        assertEquals(1, ran)
        assertEquals(listOf("first"), stopped.completedSubtaskIds)
        assertEquals(SubtaskStatus.COMPLETED, store.readHandoff("stop", "plan_stop", "first")?.status)
        assertTrue(stopped.handoffSummary.isNotBlank())
        assertEquals(DecomposerProgressPlanStatus.GATE_OR_ABORTED, stoppedProgress.last().planStatus)
        assertEquals(DecomposerProgressStatus.COMPLETED,
            stoppedProgress.last().subtasks.first { it.subtaskId == "first" }.status)

        var dispatches = 0
        val limited = engine().execute(plan("budget", listOf(task("one"), task("two")), calls = 1), SubtaskExecutor { context, dispatcher ->
            dispatches++
            executeSafe(context, dispatcher)
        })
        assertEquals(PlanRunStatus.GATE_OR_ABORTED, limited.status)
        assertEquals(2, dispatches)
        assertEquals("TOOL_BUDGET_EXHAUSTED", limited.terminationReasonCode)
    }

    @Test fun publishesImmutableProgressThroughRetryReplanAndTerminalState() {
        val events = mutableListOf<DecomposerProgressSnapshot>()
        var retryAttempts = 0
        val done = task("done")
        val retry = task("retry").copy(dependsOn = listOf("done"))
        val stale = task("stale").copy(dependsOn = listOf("retry"))
        val result = engine().execute(
            plan("progress", listOf(done, retry, stale)),
            SubtaskExecutor { context, dispatcher ->
                when (context.subtask.subtaskId) {
                    "retry" -> {
                        retryAttempts++
                        if (retryAttempts == 1) SubtaskExecutionOutcome(
                            lastErrorCode = ToolErrorCode.TRANSIENT_FAILURE,
                            retryableFailure = true,
                        ) else executeSafe(context, dispatcher)
                    }
                    "stale" -> SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.STALE_STATE)
                    else -> executeSafe(context, dispatcher)
                }
            },
            replanner = RemainingSubtaskReplanner {
                ReplanResult(listOf(task("replacement").copy(dependsOn = listOf("retry"))), "retry remaining work")
            },
            sessionId = "progress-session",
            progressListener = DecomposerProgressListener(events::add),
        )

        assertEquals(PlanRunStatus.COMPLETED, result.status)
        assertEquals("progress-session", events.first().sessionId)
        assertEquals(DecomposerProgressEvent.PLAN_STARTED, events.first().event)
        assertTrue(events.any { it.event == DecomposerProgressEvent.SUBTASK_RETRYING && it.changedSubtaskId == "retry" })
        val replan = events.single { it.event == DecomposerProgressEvent.PLAN_REPLANNED }
        val retryingIndex = events.indexOfFirst { it.event == DecomposerProgressEvent.SUBTASK_RETRYING }
        val replanIndex = events.indexOf(replan)
        assertTrue(retryingIndex > 0 && retryingIndex < replanIndex)
        assertTrue(replanIndex < events.lastIndex)
        assertEquals(2, replan.revision)
        assertEquals(DecomposerProgressStatus.COMPLETED, replan.subtasks.first { it.subtaskId == "done" }.status)
        assertNotNull(replan.subtasks.first { it.subtaskId == "done" }.checkpointSummary)
        assertEquals(DecomposerProgressEvent.PLAN_FINISHED, events.last().event)
        assertEquals(DecomposerProgressPlanStatus.COMPLETED, events.last().planStatus)

        val cancelledEvents = mutableListOf<DecomposerProgressSnapshot>()
        val cancelled = engine().execute(
            plan("progress_cancel", listOf(task("never_started"))),
            SubtaskExecutor { _, _ -> error("Cancelled plan must not execute") },
            sessionId = "cancel-session",
            cancelSignal = { true },
            progressListener = DecomposerProgressListener(cancelledEvents::add),
        )
        assertEquals(PlanRunStatus.GATE_OR_ABORTED, cancelled.status)
        assertEquals(listOf(DecomposerProgressEvent.PLAN_STARTED, DecomposerProgressEvent.PLAN_FINISHED),
            cancelledEvents.map { it.event })
    }
}
