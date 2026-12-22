package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.app.ui.timeline.ExecutionTraceBuffer
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEngine
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEvent
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceKind
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceStatus
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceCopy
import org.mobileagent.v2.app.ui.timeline.TraceLabel
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.CrossModuleActivityBoard.Module.WORKSTATION
import org.mobileagent.v2.app.CrossModuleActivityBoard.Status

import org.mobileagent.v2.app.BackgroundReasoningMode
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.MarsAutonomyLevel
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.SanitizedStreamRelay
import org.mobileagent.v2.app.TaskRuntimeExecutors
import org.mobileagent.v2.app.WorkstationAutonomyEvaluator
import org.mobileagent.v2.app.memory.LessonObservation
import org.mobileagent.v2.app.memory.LessonScope
import org.mobileagent.v2.app.memory.LessonSource
import org.mobileagent.v2.app.office.CalendarActionBridge
import org.mobileagent.v2.app.office.OfficeDocumentExporter
import org.mobileagent.v2.app.office.OfficeDocumentReader
import org.mobileagent.v2.app.office.OfficeReadResult
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.TokenUsage
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class PendingL2Request(
    val ticket: L2ApprovalTicket,
    val call: WorkstationToolCall,
    val targetDisplay: String,
)

enum class ReviewDecisionStatus {
    PENDING,
    CONFIRMED,
    ROLLED_BACK,
}

data class ReadOnlyToolEntry(
    val toolName: String,
    val target: String,
    val resultSummary: String,
)

sealed class WorkstationChatItem {
    abstract val id: String

    data class UserPrompt(
        override val id: String,
        val text: String,
        val timestampMs: Long,
    ) : WorkstationChatItem()

    data class AssistantNote(
        override val id: String,
        val text: String,
        val timestampMs: Long,
    ) : WorkstationChatItem()

    data class ReadOnlyGroupCard(
        override val id: String,
        val entries: List<ReadOnlyToolEntry>,
        val expanded: Boolean = false,
    ) : WorkstationChatItem()

    data class ActionEventCard(
        override val id: String,
        val toolName: String,
        val tier: WorkstationRiskTier,
        val summary: String,
        val success: Boolean,
        val timestampMs: Long,
    ) : WorkstationChatItem()

    data class TaintAlertCard(
        override val id: String,
        val detail: String,
        val timestampMs: Long,
    ) : WorkstationChatItem()

    data class L2ApprovalCard(
        override val id: String,
        val pending: PendingL2Request,
        val resolution: String? = null,
    ) : WorkstationChatItem()

    data class FinalDiffReviewCard(
        override val id: String,
        val runId: String,
        val summary: String,
        val verificationNote: String?,
        val diffs: List<FileDiffSummary>,
        val status: ReviewDecisionStatus = ReviewDecisionStatus.PENDING,
    ) : WorkstationChatItem()

    data class PlanCard(
        override val id: String,
        val runId: String,
        val plan: WorkstationProjectPlan,
        val phase: PlanCardPhase,
    ) : WorkstationChatItem()
}

sealed class AgentRunState {
    data object Idle : AgentRunState()

    data class Planning(
        val runId: String,
        val goal: String,
        val statusLine: String,
        val totalTokensUsed: Long,
        val startedAtMs: Long,
    ) : AgentRunState()

    data class AwaitingPlanApproval(
        val runId: String,
        val goal: String,
        val plan: WorkstationProjectPlan,
        val totalTokensUsed: Long,
        val startedAtMs: Long,
    ) : AgentRunState()

    data class Running(
        val runId: String,
        val round: Int,
        val maxRounds: Int,
        val activeToolName: String,
        val statusLine: String,
        val totalTokensUsed: Long,
        val taintLockedToL2: Boolean,
        val startedAtMs: Long,
        val plan: WorkstationProjectPlan? = null,
    ) : AgentRunState()

    data class WaitingL2Approval(
        val runId: String,
        val round: Int,
        val maxRounds: Int,
        val pending: PendingL2Request,
        val totalTokensUsed: Long,
        val taintLockedToL2: Boolean,
        val startedAtMs: Long,
        val plan: WorkstationProjectPlan? = null,
    ) : AgentRunState()

    data class PendingFinalReview(
        val runId: String,
        val summary: String,
        val verificationNote: String?,
        val diffs: List<FileDiffSummary>,
        val roundsUsed: Int,
        val totalTokensUsed: Long,
        val elapsedMs: Long,
        val taintLockedToL2: Boolean,
        val projectDir: String? = null,
        val plan: WorkstationProjectPlan? = null,
        val chatSessionId: String? = null,
        val traceV1: List<ExecutionTraceEvent>? = null,
    ) : AgentRunState()

    data class Completed(
        val runId: String,
        val summary: String,
        val roundsUsed: Int,
        val totalTokensUsed: Long,
        val elapsedMs: Long,
        val projectDir: String? = null,
        val plan: WorkstationProjectPlan? = null,
    ) : AgentRunState()

    data class HaltedByEmergencyStop(
        val runId: String?,
        val reason: String,
    ) : AgentRunState()

    data class Failed(
        val runId: String,
        val reason: String,
        val roundsUsed: Int,
        val totalTokensUsed: Long,
        val plan: WorkstationProjectPlan? = null,
    ) : AgentRunState()
}

interface WorkstationOrchestratorCallbacks {
    fun onStateChanged(state: AgentRunState, chatItems: List<WorkstationChatItem>) = Unit
    fun onRunningProgress(runId: String, round: Int, maxRounds: Int, activeTool: String, totalTokens: Long) = Unit
    fun onLeavingRunningState(reason: String) = Unit
    fun onL2ApprovalNeeded(runId: String, pending: PendingL2Request) = Unit
    fun onFinalReviewReady(runId: String, summary: String, fileCount: Int, elapsedMs: Long, isFailure: Boolean) = Unit
    fun onAuditEvent(eventTag: String, detail: String) = Unit
    fun onExecutionTrace(chatSessionId: String?, event: ExecutionTraceEvent) = Unit
    fun onPlanStateChanged(runId: String, chatSessionId: String?, payload: WorkstationPlanCardPayload) = Unit
    fun onChatL2ApprovalChanged(runId: String, chatSessionId: String?, payload: WorkstationChatL2CardPayload) = Unit
    fun onChatDeliveryReady(runId: String, chatSessionId: String?, payload: WorkstationDeliveryCardPayload) = Unit
    fun onStreamingProgress(
        runId: String,
        chatSessionId: String?,
        effectiveEffort: ReasoningEffort,
        reasoningSnapshot: String,
        textSnapshot: String,
    ) = Unit

    companion object {
        val NO_OP = object : WorkstationOrchestratorCallbacks {}
    }
}

/**
 * Pure-Kotlin background multi-turn coding agent orchestrator with:
 * - L0/L1/L2 [WorkstationPolicyGate] enforcement and Gate1 indirect-injection L2 escalation;
 * - Pre-edit local snapshots, atomic patching, red/green diffs, and 1-click rollback via [WorkstationSnapshotManager];
 * - Four hard circuit breakers: 12-round cap, [BudgetAndUsageGuard] billing/exhaustion, 3x identical-error stall stop,
 *   and instant [EmergencyStopBus] cancellation of both HTTP and PTY process groups;
 * - Head 2 KB + Tail 6 KB UTF-8 safe output truncation for PTY command feedback.
 */
class WorkstationAgentOrchestrator(
    private val workspaceRoot: File,
    private val policyGate: WorkstationPolicyGate,
    private val snapshotManager: WorkstationSnapshotManager,
    private val llmClientProvider: () -> WorkstationLlmClient,
    private val gatewayProvider: () -> TerminalEngineGateway,
    private val shellEnvProvider: () -> Pair<String, Map<String, String>>,
    private val ioExecutor: Executor,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val callbacks: WorkstationOrchestratorCallbacks = WorkstationOrchestratorCallbacks.NO_OP,
    private val maxRounds: Int = DEFAULT_MAX_ROUNDS,
    private val commandTimeoutMillis: Long = DEFAULT_COMMAND_TIMEOUT_MS,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val activityBoard: CrossModuleActivityBoard? = null,
    private val webTools: WorkstationWebTools = WorkstationWebTools(),
    private val askUserHandler: ((question: String, options: List<String>) -> String?)? = null,
    private val batchExecutor: Executor = defaultWorkers.workstationBatchExecutor,
    private val subagentExecutor: Executor = defaultWorkers.workstationSubagentExecutor,
    private val subagentTimeoutMillis: Long = WorkstationSubagentRunner.DEFAULT_TOTAL_TIMEOUT_MS,
    private val skillPrefixProvider: (() -> String?)? = null,
    private val autonomyLevelProvider: () -> MarsAutonomyLevel = { MarsAutonomyLevel.SUPERVISED },
    private val streamSessionActiveProvider: (String?) -> Boolean = { true },
    private val lessonContextProvider: (String?, String) -> String? = { _, _ -> null },
    private val onLessonObservation: (LessonObservation) -> Unit = {},
) {
    private data class ActiveToolDispatch(
        val run: ActiveRun,
        val call: WorkstationToolCall,
        val tier: WorkstationRiskTier,
    )
    private val activeToolDispatches = java.util.concurrent.ConcurrentHashMap<String, ActiveToolDispatch>()
    private val toolCallSequence = java.util.concurrent.atomic.AtomicLong()
    private val toolRegistry = org.mobileagent.v2.app.tool.ToolRegistry().apply {
        val writeTools = setOf(
            WorkstationPolicyGate.TOOL_APPLY_PATCH, WorkstationPolicyGate.TOOL_EXPORT_DOCUMENT,
            WorkstationPolicyGate.TOOL_DELETE_FILE, WorkstationPolicyGate.TOOL_MOVE_FILE,
            WorkstationPolicyGate.TOOL_RUN_COMMAND, WorkstationPolicyGate.TOOL_UPDATE_TODO,
        )
        for (spec in org.mobileagent.v2.app.tool.WorkstationToolCatalog.listSpecs()) {
            val effect = if (spec.name in writeTools) org.mobileagent.v2.app.tool.ToolSideEffect.LOCAL_STATE_WRITE
                else org.mobileagent.v2.app.tool.ToolSideEffect.READ_ONLY
            // The Workstation policy gate and handlers validate the original string arguments.
            register(spec.copy(sideEffect = effect, schema = org.mobileagent.v2.app.tool.ToolSchema(allowAdditionalParams = true))) { _, context, cancel ->
                cancel.throwIfCancelled()
                val active = checkNotNull(activeToolDispatches[context.callId])
                val outcome = executeToolCallDirect(active.run, active.call, active.tier)
                org.mobileagent.v2.app.tool.ToolResult(
                    outcome.success, spec.name, spec.category, outcome.modelFeedback, errorDetail = outcome.errorKey,
                    errorCode = if (outcome.success) null else org.mobileagent.v2.app.tool.ToolErrorCode.FATAL_FAILURE,
                )
            }
        }
    }
    private val toolPipeline = org.mobileagent.v2.app.tool.ToolPipeline(toolRegistry)
    private data class ActiveRun(
        val runId: String,
        val startedAtMs: Long,
        val messages: MutableList<WorkstationLlmMessage>,
        val dispatchGeneration: Any,
        val goal: String,
        val chatSessionId: String?,
        val activeProjectDir: String? = null,
        val runtimeNotice: String? = null,
        val executionMode: WorkstationExecutionMode? = null,
        val effectiveHardCapRounds: Int = DEFAULT_MAX_ROUNDS,
        val checkpointIntervalRounds: Int? = null,
        val subagentsEnabled: Boolean = true,
        val autoCompactAfterMessages: Int = DEFAULT_COMPACT_AFTER_MESSAGES,
        var plan: WorkstationProjectPlan? = null,
        var awaitingPlanApproval: Boolean = false,
        var planPhase: Boolean = false,
        var round: Int = 0,
        var totalTokensUsed: Long = 0L,
        var lastErrorHash: String? = null,
        var consecutiveSameError: Int = 0,
        val recentErrorHashes: ArrayDeque<String> = ArrayDeque(),
        var pendingL2: PendingL2Request? = null,
        var l2Expiry: ScheduledFuture<*>? = null,
        val modelCancelHandle: AtomicReference<(() -> Unit)?> = AtomicReference(null),
        var lastVerificationNote: String? = null,
        var verificationNudgeSent: Boolean = false,
        val touchedFiles: LinkedHashSet<String> = linkedSetOf(),
        val trace: ExecutionTraceBuffer = ExecutionTraceBuffer(runId, ExecutionTraceEngine.WORKSTATION),
        var approvalStarted: Long? = null,
    )

    private val projectMemoryStore by lazy {
        WorkstationProjectMemoryStore(policyGate.canonicalWorkspaceRoot)
    }

    private val subagentRunner: WorkstationSubagentRunner by lazy {
        WorkstationSubagentRunner(
            policyGate = policyGate,
            llmClientProvider = llmClientProvider,
            ioExecutor = subagentExecutor,
            monotonicNanos = monotonicNanos,
            totalTimeoutMillis = subagentTimeoutMillis,
        )
    }

    private val stateLock = Any()
    private val itemSeq = AtomicLong(0L)
    private val activeCommandSession = AtomicReference<TerminalSessionHandle?>(null)

    @Volatile
    private var currentState: AgentRunState = AgentRunState.Idle

    @Volatile
    private var activeRun: ActiveRun? = null

    private val chatHistory = mutableListOf<WorkstationChatItem>()

    private val emergencyKillHook: (EmergencyStopSource) -> Unit = { source ->
        activeCommandSession.getAndSet(null)?.let { session ->
            runCatching { session.killProcessGroup() }
            runCatching { session.close() }
        }
        val run = synchronized(stateLock) {
            val halted = activeRun
            activeRun = null
            halted?.pendingL2?.let { resolveL2(halted, it, "已取消") }
            halted
        }
        run?.let { cancelWorkstationModelCall(it.modelCancelHandle) }
        val runId = run?.runId
        run?.let { recordActivity(it, Status.BLOCKED, "急停已触发，工作区任务已中止。") }
        callbacks.onLeavingRunningState("EMERGENCY_STOP_${source.name}")
        if (runId != null || currentState is AgentRunState.Planning ||
            currentState is AgentRunState.AwaitingPlanApproval ||
            currentState is AgentRunState.Running || currentState is AgentRunState.WaitingL2Approval
        ) {
            run?.let {
                emitPlanCard(
                    it,
                    PlanCardPhase.CANCELLED,
                    "已触发全局急停 (${source.name})，任务已中止",
                    activeTool = "",
                )
            }
            setState(
                AgentRunState.HaltedByEmergencyStop(
                    runId = runId,
                    reason = "已触发全局急停 (${source.name})，模型请求与终端进程组已中止",
                ),
            )
            callbacks.onAuditEvent("WORKSTATION_AGENT_ESTOP", "runId=${runId ?: "none"},source=${source.name}")
        }
    }

    /** Cleanly aborts active command/LLM work when the user triggers full app exit. */
    fun cancelForAppExit() {
        activeCommandSession.getAndSet(null)?.let { session ->
            runCatching { session.killProcessGroup() }
            runCatching { session.close() }
        }
        val run = synchronized(stateLock) {
            val active = activeRun
            activeRun = null
            active?.pendingL2?.let { resolveL2(active, it, "应用退出取消") }
            active
        }
        run?.let { cancelWorkstationModelCall(it.modelCancelHandle) }
        callbacks.onLeavingRunningState("APP_EXIT")
        if (run != null) {
            emitPlanCard(run, PlanCardPhase.CANCELLED, "应用已退出，工作区任务已中止", activeTool = "")
            setState(AgentRunState.Idle)
        }
    }

    init {
        require(maxRounds in 1..200) { "maxRounds must be in 1..200" }
        emergencyStopBus.addKillHook(emergencyKillHook)
    }

    fun state(): AgentRunState = currentState

    fun pendingPlanRunId(chatSessionId: String? = null): String? = synchronized(stateLock) {
        val run = activeRun ?: return@synchronized null
        if (!run.awaitingPlanApproval) return@synchronized null
        if (chatSessionId != null && run.chatSessionId != null && run.chatSessionId != chatSessionId) {
            return@synchronized null
        }
        run.runId
    }

    fun chatItems(): List<WorkstationChatItem> = synchronized(stateLock) { chatHistory.toList() }

    fun toggleReadOnlyGroup(cardId: String) {
        val snapshotItems = synchronized(stateLock) {
            val idx = chatHistory.indexOfFirst { it.id == cardId }
            if (idx >= 0) {
                val item = chatHistory[idx]
                if (item is WorkstationChatItem.ReadOnlyGroupCard) {
                    chatHistory[idx] = item.copy(expanded = !item.expanded)
                }
            }
            chatHistory.toList()
        }
        callbacks.onStateChanged(currentState, snapshotItems)
    }

    /** Starts a new background coding agent task on [ioExecutor]. */
    fun startTask(userPrompt: String, chatSessionId: String? = null) {
        if (userPrompt.isBlank()) return
        if (emergencyStopBus.isKilled()) {
            activityBoard?.record(WORKSTATION, Status.BLOCKED, userPrompt, "急停已触发，任务未派发。", chatSessionId)
            setState(
                AgentRunState.HaltedByEmergencyStop(
                    runId = null,
                    reason = "全局急停处于激活状态，请先重置急停后再派发工作站任务",
                ),
            )
            return
        }
        tryStartTask(userPrompt, chatSessionId = chatSessionId)
    }

    internal fun tryStartTask(
        userPrompt: String,
        canStart: () -> Boolean = { true },
        preservePendingReview: Boolean = false,
        chatSessionId: String? = null,
    ): Boolean = startProjectTask(
        userPrompt = userPrompt,
        canStart = canStart,
        preservePendingReview = preservePendingReview,
        chatSessionId = chatSessionId,
        requirePlanApproval = false,
        activeProjectDir = null,
        runtimeNotice = null,
    )

    /**
     * Starts a Plan-to-Do engineering task. When [requirePlanApproval] is true, runs a read-only
     * planning phase first and pauses in [AgentRunState.AwaitingPlanApproval] until [approvePlan]
     * or [cancelPlan] is called.
     */
    fun startProjectTask(
        userPrompt: String,
        canStart: () -> Boolean = { true },
        preservePendingReview: Boolean = false,
        chatSessionId: String? = null,
        requirePlanApproval: Boolean = true,
        activeProjectDir: String? = null,
        runtimeNotice: String? = null,
        executionMode: WorkstationExecutionMode? = null,
    ): Boolean {
        val trimmed = userPrompt.trim()
        if (trimmed.isEmpty()) return false
        val generation = emergencyStopBus.dispatchGeneration() ?: return false
        val runId = "run_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val startedMs = nowEpochMs()
        val effectiveHardCap = executionMode?.hardCapRounds ?: maxRounds
        val autonomy = runCatching { autonomyLevelProvider() }.getOrDefault(MarsAutonomyLevel.SUPERVISED)
        val effectiveCheckpoint = if (autonomy != MarsAutonomyLevel.SUPERVISED) {
            null
        } else {
            executionMode?.checkpointIntervalRounds
        }
        val subagentsEnabled = executionMode?.subagentsEnabled ?: true
        val autoCompactAfter = executionMode?.autoCompactAfterMessages ?: DEFAULT_COMPACT_AFTER_MESSAGES
        val modeNotice = executionMode?.let { mode ->
            val subagentNote = if (mode.subagentsEnabled) {
                "SUBAGENTS_ENABLED: You may autonomously call spawn_subagent (research/verifier/worker) when parallel investigation, clean-context verification, or scoped implementation helps."
            } else {
                "SUBAGENTS_DISABLED: Fast mode — execute directly without spawning subagents."
            }
            "EXECUTION_MODE=${mode.wireId.uppercase()} (${mode.labelZh}). $subagentNote"
        }
        val autonomyNotice = if (autonomy != MarsAutonomyLevel.SUPERVISED) {
            "AUTONOMY=${autonomy.wireName.uppercase()}: Execute workspace tasks continuously without unnecessary confirmations."
        } else {
            null
        }
        val combinedNotice = listOfNotNull(runtimeNotice?.takeIf { it.isNotBlank() }, modeNotice, autonomyNotice)
            .joinToString("\n")
            .ifBlank { null }

        val initialMessages = if (requirePlanApproval) {
            mutableListOf(
                WorkstationLlmMessage("system", CloudWorkstationLlmClient.PLAN_SYSTEM_PROMPT),
                WorkstationLlmMessage("user", buildPlanUserPrompt(trimmed, activeProjectDir, combinedNotice)),
            )
        } else {
            mutableListOf(
                WorkstationLlmMessage("system", CloudWorkstationLlmClient.SYSTEM_PROMPT),
                WorkstationLlmMessage("user", buildExecutionUserPrompt(trimmed, null, activeProjectDir, combinedNotice)),
            )
        }
        val run = ActiveRun(
            runId = runId,
            startedAtMs = startedMs,
            messages = initialMessages,
            dispatchGeneration = generation,
            goal = trimmed,
            chatSessionId = chatSessionId,
            activeProjectDir = activeProjectDir,
            runtimeNotice = combinedNotice,
            executionMode = executionMode,
            effectiveHardCapRounds = effectiveHardCap,
            checkpointIntervalRounds = effectiveCheckpoint,
            subagentsEnabled = subagentsEnabled,
            autoCompactAfterMessages = autoCompactAfter,
            planPhase = requirePlanApproval,
        )
        val initialState: AgentRunState = if (requirePlanApproval) {
            AgentRunState.Planning(
                runId = runId,
                goal = trimmed,
                statusLine = "正在分析需求并生成项目执行计划…",
                totalTokensUsed = 0L,
                startedAtMs = startedMs,
            )
        } else {
            AgentRunState.Running(
                runId = runId,
                round = 0,
                maxRounds = effectiveHardCap,
                activeToolName = "规划中",
                statusLine = "启动后台 Coding 任务…",
                totalTokensUsed = 0L,
                taintLockedToL2 = false,
                startedAtMs = startedMs,
            )
        }
        val items = synchronized(stateLock) {
            if (activeRun != null ||
                currentState is AgentRunState.Planning ||
                currentState is AgentRunState.AwaitingPlanApproval ||
                currentState is AgentRunState.Running ||
                currentState is AgentRunState.WaitingL2Approval ||
                (preservePendingReview && currentState is AgentRunState.PendingFinalReview) ||
                !canStart() || emergencyStopBus.dispatchGeneration() !== generation
            ) return false
            policyGate.resetSessionState()
            activeRun = run
            currentState = initialState
            chatHistory.add(WorkstationChatItem.UserPrompt(nextItemId("usr"), trimmed, startedMs))
            recordActivity(run, Status.RUNNING, if (requirePlanApproval) "正在制定项目执行计划。" else "正在处理工作区任务。")
            chatHistory.toList()
        }
        callbacks.onStateChanged(initialState, items)
        trace(run, ExecutionTraceKind.PLAN, ExecutionTraceStatus.RUNNING, TraceLabel.PREPARING)
        if (requirePlanApproval) {
            emitPlanCard(run, PlanCardPhase.PLANNING, "正在分析需求并生成项目执行计划…", activeTool = "规划中")
        } else if (run.chatSessionId != null) {
            emitPlanCard(run, PlanCardPhase.RUNNING, "启动后台任务", activeTool = "准备中")
        }
        return try {
            ioExecutor.execute {
                if (activeRun === run && emergencyStopBus.dispatchGeneration() === generation) {
                    if (requirePlanApproval) {
                        runPlanningPhase(run)
                    } else {
                        runLoop(run, preApprovedCall = null)
                    }
                }
            }
            true
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            val failed = AgentRunState.Failed(runId, "工作站后台任务无法启动", 0, 0L)
            synchronized(stateLock) {
                if (activeRun !== run) return false
                activeRun = null
                currentState = failed
                recordActivity(run, Status.FAILED, failed.reason)
            }
            callbacks.onStateChanged(failed, chatItems())
            if (requirePlanApproval || run.chatSessionId != null) {
                emitPlanCard(run, PlanCardPhase.FAILED, failed.reason, activeTool = "")
            }
            false
        }
    }

    /** Approves a pending project plan and launches autonomous execution following the Todo checklist. */
    fun approvePlan(runId: String): Boolean {
        val run = synchronized(stateLock) {
            val r = activeRun ?: return false
            if (r.runId != runId || !r.awaitingPlanApproval) return false
            val plan = r.plan ?: return false
            if (emergencyStopBus.isKilled() || emergencyStopBus.dispatchGeneration() !== r.dispatchGeneration) return false
            r.awaitingPlanApproval = false
            r.planPhase = false
            r.messages.clear()
            r.messages.add(WorkstationLlmMessage("system", CloudWorkstationLlmClient.SYSTEM_PROMPT))
            r.messages.add(
                WorkstationLlmMessage(
                    "user",
                    buildExecutionUserPrompt(r.goal, plan, plan.projectDir, r.runtimeNotice),
                ),
            )
            r
        }
        trace(run, ExecutionTraceKind.WAIT, ExecutionTraceStatus.OK, TraceLabel.APPROVED)
        updatePlanChatItem(run.runId, run.plan, PlanCardPhase.RUNNING)
        recordActivity(run, Status.RUNNING, "计划已批准，正在按 Todo 清单执行项目。")
        publishRunning(run, "启动执行", "已批准计划，开始按 Todo 清单执行…")
        callbacks.onAuditEvent("WORKSTATION_PLAN_APPROVED", "runId=${run.runId},dir=${run.plan?.projectDir.orEmpty()}")
        ioExecutor.execute {
            if (activeRun === run && !isHalted(run)) {
                runLoop(run, preApprovedCall = null)
            }
        }
        return true
    }

    /** Revises a pending project plan based on user feedback without modifying any workspace files. */
    fun revisePlan(runId: String, feedback: String): Boolean {
        val cleanFeedback = feedback.trim()
        if (cleanFeedback.isEmpty()) return false
        val run = synchronized(stateLock) {
            val r = activeRun ?: return false
            if (r.runId != runId || !r.awaitingPlanApproval) return false
            if (emergencyStopBus.isKilled() || emergencyStopBus.dispatchGeneration() !== r.dispatchGeneration) return false
            r.awaitingPlanApproval = false
            r.planPhase = true
            r.messages.add(
                WorkstationLlmMessage(
                    "user",
                    "USER_PLAN_REVISION: $cleanFeedback\nPlease update the project plan and return a fresh JSON object with {\"type\":\"plan\",...}.",
                ),
            )
            r
        }
        val planning = AgentRunState.Planning(
            runId = run.runId,
            goal = run.goal,
            statusLine = "正在按你的意见修订项目计划…",
            totalTokensUsed = run.totalTokensUsed,
            startedAtMs = run.startedAtMs,
        )
        setState(planning)
        trace(run, ExecutionTraceKind.PLAN, ExecutionTraceStatus.OK, TraceLabel.STEERED)
        emitPlanCard(run, PlanCardPhase.PLANNING, planning.statusLine, activeTool = "修订计划")
        callbacks.onAuditEvent("WORKSTATION_PLAN_REVISE", "runId=${run.runId}")
        ioExecutor.execute {
            if (activeRun === run && !isHalted(run)) {
                runPlanningPhase(run)
            }
        }
        return true
    }

    /** Cancels an unapproved plan cleanly without touching any files. */
    fun cancelPlan(runId: String): Boolean {
        val run = synchronized(stateLock) {
            val r = activeRun ?: return false
            if (r.runId != runId || !r.awaitingPlanApproval) return false
            activeRun = null
            r.awaitingPlanApproval = false
            r.planPhase = false
            r
        }
        updatePlanChatItem(run.runId, run.plan, PlanCardPhase.CANCELLED)
        recordActivity(run, Status.BLOCKED, "已取消待执行的项目计划。")
        emitPlanCard(run, PlanCardPhase.CANCELLED, "已取消本次项目计划", activeTool = "")
        callbacks.onAuditEvent("WORKSTATION_PLAN_CANCELLED", "runId=${run.runId}")
        setState(AgentRunState.Idle)
        return true
    }

    /** Approves a suspended L2 request (At-Most-Once) and resumes background execution. */
    fun approvePendingL2(approvalId: String) {
        val (run, call) = synchronized(stateLock) {
            val run = activeRun ?: return
            val pending = run.pendingL2 ?: return
            if (pending.ticket.approvalId != approvalId || isHalted(run)) return
            if (monotonicNanos() - pending.ticket.expiresAtNanos >= 0L || !policyGate.consumeL2Ticket(approvalId, pending.call)) {
                expireL2(run, pending)
                return
            }
            resolveL2(run, pending, "已批准执行")
            callbacks.onAuditEvent("WORKSTATION_L2_APPROVED", "runId=${run.runId},tool=${pending.call.toolName},id=$approvalId")
            run to pending.call
        }
        ioExecutor.execute { runLoop(run, preApprovedCall = call) }
    }

    /** Rejects a suspended L2 request and feeds sanitized refusal back to the model to replan. */
    fun rejectPendingL2(approvalId: String, reason: String = "用户拒绝执行此高危操作") {
        val run = synchronized(stateLock) {
            val run = activeRun ?: return
            val pending = run.pendingL2 ?: return
            if (pending.ticket.approvalId != approvalId || isHalted(run)) return
            if (monotonicNanos() - pending.ticket.expiresAtNanos >= 0L) {
                expireL2(run, pending)
                return
            }
            val cleanReason = sanitize(reason.ifBlank { "用户拒绝执行" })
            resolveL2(run, pending, "已拒绝 · $cleanReason")
            callbacks.onAuditEvent("WORKSTATION_L2_REJECTED", "runId=${run.runId},tool=${pending.call.toolName},id=$approvalId")
            run.messages.add(
                WorkstationLlmMessage(
                    "user",
                    "L2_APPROVAL_REJECTED for tool '${pending.call.toolName}': $cleanReason. " +
                        "Do NOT retry this rejected operation; replan safely or finish with a summary.",
                ),
            )
            run
        }
        ioExecutor.execute { runLoop(run, preApprovedCall = null) }
    }

    private fun expireL2(run: ActiveRun, pending: PendingL2Request) {
        synchronized(stateLock) {
            if (isHalted(run) || run.pendingL2 !== pending) return
            resolveL2(run, pending, "已过期")
            callbacks.onAuditEvent("WORKSTATION_L2_EXPIRED", "runId=${run.runId},id=${pending.ticket.approvalId}")
        }
        ioExecutor.execute { finishOnCircuitBreaker(run, "L2 审批票据已过期") }
    }

    // Call while holding stateLock so pending and terminal card updates are submitted in order.
    private fun resolveL2(run: ActiveRun, pending: PendingL2Request, resolution: String) {
        run.pendingL2 = null
        run.l2Expiry?.cancel(false)
        run.l2Expiry = null
        policyGate.revokeL2Ticket(pending.ticket.approvalId)
        val approved = resolution == "已批准执行"
        trace(run, ExecutionTraceKind.WAIT, if (approved) ExecutionTraceStatus.OK else ExecutionTraceStatus.BLOCKED,
            if (approved) TraceLabel.APPROVED else TraceLabel.NOT_APPROVED,
            elapsedMs = run.approvalStarted?.let(::elapsedSince))
        run.approvalStarted = null
        publishChatL2(run, pending, resolution)
        updateL2CardResolution(pending.ticket.approvalId, resolution)
    }

    private fun publishChatL2(run: ActiveRun, pending: PendingL2Request, resolution: String? = null) {
        callbacks.onChatL2ApprovalChanged(
            run.runId,
            run.chatSessionId,
            WorkstationChatL2CardPayload(
                runId = run.runId,
                approvalId = pending.ticket.approvalId,
                toolName = pending.call.toolName,
                summary = pending.ticket.summary,
                detail = pending.ticket.detail,
                targetDisplay = pending.targetDisplay,
                resolution = resolution,
            ),
        )
    }

    /** Confirms final diff review and cleans local snapshots cleanly. */
    fun confirmFinalReview(runId: String) {
        val review = currentState as? AgentRunState.PendingFinalReview ?: return
        if (review.runId != runId) return
        ioExecutor.execute {
            runCatching { snapshotManager.confirmAndCleanSnapshot(runId) }
            updateReviewCardStatus(runId, ReviewDecisionStatus.CONFIRMED)
            callbacks.onAuditEvent("WORKSTATION_REVIEW_CONFIRMED", "runId=$runId,files=${review.diffs.size}")
            activityBoard?.update(WORKSTATION, runId, Status.SUCCEEDED, "已确认工作区变更。\n${review.summary}")
            callbacks.onChatDeliveryReady(
                runId,
                review.chatSessionId,
                WorkstationDeliveryCardPayload(
                    runId = runId,
                    projectDir = review.projectDir,
                    summary = review.summary,
                    verificationNote = review.verificationNote,
                    files = review.diffs.map { DeliveryFileEntry(it.relativePath, it.isNewFile, it.addedLines, it.removedLines) },
                    status = ReviewDecisionStatus.CONFIRMED,
                ),
            )
            publishReviewedPlan(review, "项目变更已确认保留", review.plan?.markRemainingOnCompletion())
            setState(
                AgentRunState.Completed(
                    runId = runId,
                    summary = review.summary,
                    roundsUsed = review.roundsUsed,
                    totalTokensUsed = review.totalTokensUsed,
                    elapsedMs = review.elapsedMs,
                    projectDir = review.projectDir,
                    plan = review.plan?.markRemainingOnCompletion(),
                ),
            )
        }
    }

    private fun publishReviewedPlan(
        review: AgentRunState.PendingFinalReview,
        status: String,
        plan: WorkstationProjectPlan?,
    ) {
        callbacks.onPlanStateChanged(
            review.runId,
            review.chatSessionId,
            WorkstationPlanCardPayload(
                runId = review.runId,
                phase = PlanCardPhase.COMPLETED,
                statusLine = status,
                plan = plan,
                round = review.roundsUsed,
                maxRounds = maxRounds,
                totalTokensUsed = review.totalTokensUsed,
                traceV1 = review.traceV1,
            ),
        )
    }

    /** One-click full rollback restoring every modified file and deleting created files. */
    fun rollbackFinalReview(runId: String) {
        val review = currentState as? AgentRunState.PendingFinalReview ?: return
        if (review.runId != runId) return
        ioExecutor.execute {
            try {
                val reverted = snapshotManager.rollbackRun(runId, policyGate.canonicalWorkspaceRoot)
                updateReviewCardStatus(runId, ReviewDecisionStatus.ROLLED_BACK)
                appendChatItem(
                    WorkstationChatItem.AssistantNote(
                        id = nextItemId("rb"),
                        text = "已一键回滚本轮变更（恢复/撤销 $reverted 个文件，工作区已回到任务前状态）",
                        timestampMs = nowEpochMs(),
                    ),
                )
                callbacks.onAuditEvent("WORKSTATION_REVIEW_ROLLED_BACK", "runId=$runId,reverted=$reverted")
                activityBoard?.update(WORKSTATION, runId, Status.SUCCEEDED, "已回滚 $reverted 个文件。")
                callbacks.onChatDeliveryReady(
                    runId,
                    review.chatSessionId,
                    WorkstationDeliveryCardPayload(
                        runId = runId,
                        projectDir = review.projectDir,
                        summary = "已一键回滚 $reverted 个文件",
                        verificationNote = review.verificationNote,
                        files = review.diffs.map { DeliveryFileEntry(it.relativePath, it.isNewFile, it.addedLines, it.removedLines) },
                        status = ReviewDecisionStatus.ROLLED_BACK,
                    ),
                )
                publishReviewedPlan(review, "已回滚本轮变更", review.plan)
                setState(
                    AgentRunState.Completed(
                        runId = runId,
                        summary = "已一键回滚 $reverted 个文件",
                        roundsUsed = review.roundsUsed,
                        totalTokensUsed = review.totalTokensUsed,
                        elapsedMs = review.elapsedMs,
                        projectDir = review.projectDir,
                        plan = review.plan,
                    ),
                )
            } catch (t: Throwable) {
                val detail = sanitize(t.message ?: t::class.simpleName ?: "回滚失败")
                activityBoard?.update(WORKSTATION, runId, Status.FAILED, "工作区变更未能回滚。")
                setState(
                    AgentRunState.Failed(
                        runId = runId,
                        reason = "回滚失败: $detail",
                        roundsUsed = review.roundsUsed,
                        totalTokensUsed = review.totalTokensUsed,
                        plan = review.plan,
                    ),
                )
            }
        }
    }

    private fun runPlanningPhase(run: ActiveRun) {
        try {
            var formatRetries = 0
            val totalPlanTurns = MAX_PLAN_ROUNDS + 1 // +1 dedicated convergence turn if probes hit cap
            var planRound = 0
            while (planRound < totalPlanTurns) {
                if (isHalted(run)) return
                planRound++
                val statusLine = if (planRound > MAX_PLAN_ROUNDS) {
                    "正在汇总探查结果并生成最终项目计划…"
                } else {
                    "规划中（第 $planRound/$MAX_PLAN_ROUNDS 步）：分析目录与制定 Todo 清单…"
                }
                setState(
                    AgentRunState.Planning(
                        runId = run.runId,
                        goal = run.goal,
                        statusLine = statusLine,
                        totalTokensUsed = run.totalTokensUsed,
                        startedAtMs = run.startedAtMs,
                    ),
                )
                val reply = try {
                    completeTurn(run, planPhase = true) {
                        if (planRound >= totalPlanTurns) false else {
                            planRound++
                            true
                        }
                    }
                } catch (e: WorkstationTimeoutException) {
                    finishPlanFailure(run, "计划生成超时（已等待 ${e.elapsedSeconds}s / 上限 ${e.limitSeconds}s）")
                    return
                } catch (e: WorkstationBudgetExhaustedException) {
                    finishPlanFailure(run, "预算熔断 · ${sanitize(e.detail)}")
                    return
                } catch (t: Throwable) {
                    if (isHalted(run)) return
                    if (isRecoverableFormatError(t) && formatRetries < 2) {
                        formatRetries++
                        run.messages.add(
                            WorkstationLlmMessage(
                                "user",
                                "FORMAT_ERROR: Your previous output was not a single valid raw JSON object. Reply ONLY with {\"type\":\"plan\",...} and NO prose.",
                            ),
                        )
                        continue
                    }
                    finishPlanFailure(run, "计划生成异常 · ${modelFailureDetail(t)}")
                    return
                }

                reply.usage.totalTokens?.let { run.totalTokensUsed += it }
                if (isHalted(run)) return
                val isFinalConvergenceTurn = planRound > MAX_PLAN_ROUNDS

                when (val action = reply.action) {
                    is WorkstationLlmAction.PlanProposal -> {
                        val finalPlan = action.plan.copy(
                            projectDir = run.activeProjectDir?.takeIf(String::isNotBlank) ?: action.plan.projectDir,
                            runtimeNotice = run.runtimeNotice ?: action.plan.runtimeNotice,
                        )
                        presentPlanForApproval(run, finalPlan)
                        return
                    }
                    is WorkstationLlmAction.FinalAnswer -> {
                        val fallbackPlan = WorkstationProjectPlan(
                            planId = "plan_${run.runId}",
                            title = run.goal.take(32),
                            projectDir = run.activeProjectDir?.takeIf(String::isNotBlank)
                                ?: WorkstationProjectPlan.sanitizeProjectDir(null, run.goal),
                            summary = sanitize(action.summary),
                            verificationCommand = action.verificationNote,
                            todos = listOf(
                                PlanTodoItem("1", "创建项目结构与核心代码"),
                                PlanTodoItem("2", "运行测试与结果验证"),
                            ),
                            runtimeNotice = run.runtimeNotice,
                        )
                        presentPlanForApproval(run, fallbackPlan)
                        return
                    }
                    is WorkstationLlmAction.ToolInvocation -> {
                        if (isFinalConvergenceTurn) {
                            run.messages.add(
                                WorkstationLlmMessage(
                                    "user",
                                    "NO_MORE_TOOLS: Output {\"type\":\"plan\",...} right now.",
                                ),
                            )
                            continue
                        }
                        run.messages.add(
                            WorkstationLlmMessage("assistant", "TOOL_CALL ${action.call.toolName} ${action.call.arguments}"),
                        )
                        val decision = policyGate.evaluate(action.call)
                        if (decision.tier != WorkstationRiskTier.L0_READ_ONLY ||
                            action.call.toolName in setOf(WorkstationPolicyGate.TOOL_UPDATE_TODO, WorkstationPolicyGate.TOOL_ASK_USER)
                        ) {
                            run.messages.add(
                                WorkstationLlmMessage(
                                    "user",
                                    "PLAN_MODE_READ_ONLY: Only read-only tools (list_tree, read_file, rg_search, glob_files, git_inspect, web_search, read_url) are allowed during planning. Output {\"type\":\"plan\",...} now.",
                                ),
                            )
                            continue
                        }
                        val outcome = executeToolCall(run, action.call, WorkstationRiskTier.L0_READ_ONLY)
                        val convergeSuffix = if (planRound >= MAX_PLAN_ROUNDS - 1) {
                            "\n\nFINAL_PLAN_TURN: You have inspected enough workspace context. Do NOT call any more tools; output ONLY {\"type\":\"plan\",...} on your next response."
                        } else ""
                        run.messages.add(WorkstationLlmMessage("user", outcome.modelFeedback + convergeSuffix))
                    }
                    is WorkstationLlmAction.ToolBatchInvocation -> {
                        if (isFinalConvergenceTurn) continue
                        val summaryCalls = action.calls.joinToString(", ") { "${it.toolName}(${it.arguments})" }
                        run.messages.add(WorkstationLlmMessage("assistant", "TOOL_BATCH [$summaryCalls]"))
                        val feedback = executeReadOnlyBatch(run, action.calls, planMode = true)
                        val convergeSuffix = if (planRound >= MAX_PLAN_ROUNDS - 1) {
                            "\n\nFINAL_PLAN_TURN: You have inspected enough workspace context. Do NOT call any more tools; output ONLY {\"type\":\"plan\",...} on your next response."
                        } else ""
                        run.messages.add(WorkstationLlmMessage("user", feedback + convergeSuffix))
                    }
                }
            }
            finishPlanFailure(run, "规划超过最大只读探查轮次，未能生成有效计划")
        } finally {
            callbacks.onLeavingRunningState("PLAN_PHASE_EXIT")
        }
    }

    private fun completeTurn(
        run: ActiveRun,
        planPhase: Boolean,
        reserveRetryRound: () -> Boolean,
    ): WorkstationLlmReply {
        val deadline = monotonicNanos() + TimeUnit.SECONDS.toNanos(LLM_CALL_TIMEOUT_SECONDS)
        val taskId = if (planPhase) "workstation-plan-${run.runId}" else "workstation-${run.runId}"
        val client = llmClientProvider()
        val messages = run.messages.toList()
        fun attempt(input: List<WorkstationLlmMessage>, number: Int): WorkstationLlmReply {
            if (isHalted(run)) throw CancellationException("工作站任务已停止")
            val started = monotonicNanos()
            trace(run, ExecutionTraceKind.THINK, ExecutionTraceStatus.RUNNING, TraceLabel.THINK)
            val effectiveEffort = AtomicReference<ReasoningEffort?>(null)
            val reasoningSnapshot = AtomicReference("")
            val textSnapshot = AtomicReference("")
            fun publishStream() {
                if (isHalted(run) || !streamSessionActiveProvider(run.chatSessionId)) return
                val effort = effectiveEffort.get() ?: return
                callbacks.onStreamingProgress(
                    run.runId,
                    run.chatSessionId,
                    effort,
                    reasoningSnapshot.get(),
                    textSnapshot.get(),
                )
            }
            val reasoningRelay = SanitizedStreamRelay(maxVisibleChars = 420) {
                reasoningSnapshot.set(it)
                publishStream()
            }
            val textRelay = SanitizedStreamRelay(maxVisibleChars = 420) {
                textSnapshot.set(it)
                publishStream()
            }
            var resultUsage: TokenUsage? = null
            var status = ExecutionTraceStatus.WARN
            try {
                return client.completeAttemptStreaming(
                    taskId,
                    input,
                    deadline,
                    run.modelCancelHandle,
                    number,
                    reasoningMode = run.executionMode?.reasoningMode() ?: BackgroundReasoningMode.STANDARD,
                    onEffortResolved = { effort ->
                        effectiveEffort.set(effort)
                        trace(
                            run,
                            ExecutionTraceKind.THINK,
                            ExecutionTraceStatus.OK,
                            TraceLabel.THOUGHT,
                            "effort=${effort.diagnosticLabel}",
                        )
                    },
                    onReasoningDelta = reasoningRelay::onDelta,
                    onTextDelta = textRelay::onDelta,
                    isCancelled = { isHalted(run) || !streamSessionActiveProvider(run.chatSessionId) },
                ).also {
                    resultUsage = it.usage
                    status = ExecutionTraceStatus.OK
                }
            } catch (error: WorkstationActionResponseException) {
                resultUsage = error.usage
                error.usage.totalTokens?.let { run.totalTokensUsed += it }
                throw error
            } finally {
                reasoningRelay.flush()
                textRelay.flush()
                trace(run, ExecutionTraceKind.THINK, status, TraceLabel.THOUGHT,
                    resultUsage?.totalTokens?.let { "$it tokens" }, elapsedSince(started))
            }
        }
        try {
            return attempt(messages, 1)
        } catch (error: WorkstationActionResponseException) {
            if (error.layer != WorkstationResponseError.LENGTH || isHalted(run) ||
                deadline - monotonicNanos() <= 0L || !reserveRetryRound()
            ) throw error
            val shorter = messages.mapIndexed { index, message ->
                if (index < 2 || message.content.length <= 512) message
                else message.copy(content = message.content.take(256) + "\n[内容已缩短]\n" + message.content.takeLast(256))
            } + WorkstationLlmMessage(
                "user",
                "The previous response was truncated. Return one complete, compact JSON action. Omit optional fields and prose.",
            )
            return attempt(shorter, 2)
        }
    }

    private fun isRecoverableFormatError(t: Throwable): Boolean = isRecoverableJsonOrSchemaError(t)

    private fun modelFailureDetail(error: Throwable): String {
        val detail = sanitize(error.message ?: error.javaClass.simpleName)
        return when (error) {
            is WorkstationActionResponseException -> "${error.layer.name}: $detail"
            is WorkstationProtocolException -> "${error.layer.name}: $detail"
            else -> detail
        }
    }

    private fun presentPlanForApproval(run: ActiveRun, plan: WorkstationProjectPlan) {
        synchronized(stateLock) {
            if (activeRun !== run) return
            run.plan = plan
            run.awaitingPlanApproval = true
            run.planPhase = false
            recordActivity(run, Status.PAUSED_FOR_HUMAN, "项目计划已就绪（${plan.todos.size} 步），等待你批准执行。")
        }
        upsertPlanChatItem(run.runId, plan, PlanCardPhase.AWAITING_APPROVAL)
        setState(
            AgentRunState.AwaitingPlanApproval(
                runId = run.runId,
                goal = run.goal,
                plan = plan,
                totalTokensUsed = run.totalTokensUsed,
                startedAtMs = run.startedAtMs,
            ),
        )
        trace(run, ExecutionTraceKind.PLAN, ExecutionTraceStatus.OK, TraceLabel.PLAN_READY, "${plan.todos.size} 步")
        trace(run, ExecutionTraceKind.WAIT, ExecutionTraceStatus.RUNNING, TraceLabel.APPROVAL)
        emitPlanCard(run, PlanCardPhase.AWAITING_APPROVAL, "项目计划已生成，请确认后开始执行", activeTool = "待批准")
        callbacks.onAuditEvent("WORKSTATION_PLAN_READY", "runId=${run.runId},todos=${plan.todos.size},dir=${plan.projectDir}")
    }

    private fun finishPlanFailure(run: ActiveRun, reason: String) {
        synchronized(stateLock) {
            if (activeRun !== run) return
            activeRun = null
            run.awaitingPlanApproval = false
            run.planPhase = false
            recordActivity(run, Status.FAILED, reason)
        }
        emitPlanCard(run, PlanCardPhase.FAILED, reason, activeTool = "")
        setState(AgentRunState.Failed(run.runId, reason, 0, run.totalTokensUsed, run.plan))
    }

    private fun runLoop(run: ActiveRun, preApprovedCall: WorkstationToolCall?) {
        var leaveReason = "LOOP_EXIT"
        try {
            if (preApprovedCall != null) {
                if (isHalted(run)) {
                    leaveReason = "EMERGENCY_STOP"
                    return
                }
                publishRunning(run, preApprovedCall.toolName, "执行已批准的 L2 操作: ${preApprovedCall.toolName}")
                val execOutcome = executeToolCall(run, preApprovedCall, WorkstationRiskTier.L2_HUMAN_APPROVAL)
                recordToolResultInRun(run, preApprovedCall, execOutcome)
                if (checkStallBreaker(run)) {
                    leaveReason = "STALL_CIRCUIT_BREAKER"
                    return
                }
            }

            var runFormatRetries = 0
            while (true) {
                if (isHalted(run)) {
                    leaveReason = "EMERGENCY_STOP"
                    return
                }
                if (run.round >= run.effectiveHardCapRounds) {
                    finishOnCircuitBreaker(
                        run = run,
                        reason = "已达单任务安全保护轮次上限 (${run.effectiveHardCapRounds} 轮)",
                    )
                    leaveReason = "MAX_ROUNDS_REACHED"
                    return
                }

                val checkpoint = run.checkpointIntervalRounds
                if (checkpoint != null && run.round > 0 && run.round % checkpoint == 0 && askUserHandler != null) {
                    val todoNote = run.plan?.let { p ->
                        val done = p.todos.count { it.status == PlanTodoStatus.DONE }
                        "，Todo 进度 $done/${p.todos.size}"
                    }.orEmpty()
                    val question = "已完成 ${run.round} 轮（已用 ${run.totalTokensUsed} tokens$todoNote），是否继续下一批 $checkpoint 轮？"
                    publishRunning(run, "检查点确认", "第 ${run.round} 轮检查点：等待你确认是否继续…")
                    val choice = runCatching {
                        askUserHandler?.invoke(question, listOf("继续执行", "总结并结束"))
                    }.getOrNull()?.trim().orEmpty()
                    if (isHalted(run)) {
                        leaveReason = "EMERGENCY_STOP"
                        return
                    }
                    if (choice.contains("结束") || choice.contains("停止") || choice.equals("stop", ignoreCase = true)) {
                        run.messages.add(
                            WorkstationLlmMessage(
                                "user",
                                "USER_CHECKPOINT_STOP: The user asked to wrap up now. Do NOT invoke more tools; immediately return {\"type\":\"final\",\"summary\":\"<concise Chinese summary of completed work and remaining items>\"}.",
                            ),
                        )
                    } else {
                        callbacks.onAuditEvent("WORKSTATION_CHECKPOINT_CONTINUE", "runId=${run.runId},round=${run.round}")
                    }
                }

                run.round += 1
                compactRunMessagesIfNeeded(run)
                publishRunning(run, "模型推理", "${formatRoundPrefix(run)}：规划下一步工具调用…")

                val reply = try {
                    completeTurn(run, planPhase = false) {
                        if (run.round >= run.effectiveHardCapRounds) false else {
                            run.round++
                            true
                        }
                    }
                } catch (e: WorkstationTimeoutException) {
                    finishOnCircuitBreaker(run, "请求超时（已等待 ${e.elapsedSeconds}s / 上限 ${e.limitSeconds}s）")
                    leaveReason = "LLM_TIMEOUT"
                    return
                } catch (e: WorkstationBudgetExhaustedException) {
                    finishOnCircuitBreaker(run, "预算熔断 · ${sanitize(e.detail)}")
                    leaveReason = "BUDGET_EXHAUSTED"
                    return
                } catch (t: Throwable) {
                    if (isHalted(run)) {
                        leaveReason = "EMERGENCY_STOP"
                        return
                    }
                    if (isRecoverableFormatError(t) && runFormatRetries < 2) {
                        runFormatRetries++
                        run.messages.add(
                            WorkstationLlmMessage(
                                "user",
                                "FORMAT_ERROR: Your previous response could not be parsed as a single JSON object. Reply ONLY with ONE raw JSON object ({\"type\":\"tool\"|\"tool_batch\"|\"final\",...}) and NO extra prose.",
                            ),
                        )
                        continue
                    }
                    val detail = modelFailureDetail(t)
                    finishOnCircuitBreaker(run, "模型调用异常 · $detail")
                    leaveReason = "LLM_ERROR"
                    return
                }

                reply.usage.totalTokens?.let { run.totalTokensUsed += it }

                if (isHalted(run)) {
                    leaveReason = "EMERGENCY_STOP"
                    return
                }

                when (val action = reply.action) {
                    is WorkstationLlmAction.PlanProposal -> {
                        val updated = action.plan.copy(
                            projectDir = run.plan?.projectDir ?: run.activeProjectDir ?: action.plan.projectDir,
                            runtimeNotice = run.runtimeNotice ?: action.plan.runtimeNotice,
                        )
                        synchronized(stateLock) { run.plan = updated }
                        upsertPlanChatItem(run.runId, updated, PlanCardPhase.RUNNING)
                        emitPlanCard(run, PlanCardPhase.RUNNING, "已更新执行计划，继续推进中…", activeTool = "计划更新")
                        run.messages.add(
                            WorkstationLlmMessage(
                                "user",
                                "PLAN_UPDATED. Now execute the steps using tools (update_todo, apply_patch, run_command) and return {\"type\":\"final\",...} when done.",
                            ),
                        )
                    }
                    is WorkstationLlmAction.FinalAnswer -> {
                        val verificationCmd = run.plan?.verificationCommand?.takeIf { it.isNotBlank() }
                        val hasModifiedFiles = run.touchedFiles.isNotEmpty() || snapshotManager.hasSnapshot(run.runId)
                        if (hasModifiedFiles && verificationCmd != null &&
                            run.lastVerificationNote == null && !run.verificationNudgeSent &&
                            run.round < run.effectiveHardCapRounds
                        ) {
                            run.verificationNudgeSent = true
                            run.messages.add(
                                WorkstationLlmMessage(
                                    "user",
                                    "VERIFICATION_REQUIRED: Workspace files were modified without a passing verification run. " +
                                        "Execute `$verificationCmd` via run_command, fix any failing test/check, and only then return {\"type\":\"final\",...}.",
                                ),
                            )
                            continue
                        }
                        val summary = sanitize(action.summary.ifBlank { "工作站任务已完成" })
                        val verification = action.verificationNote?.let(::sanitize)
                        finishNormally(run, summary, verification ?: run.lastVerificationNote, action.summary)
                        leaveReason = "FINAL_REVIEW_OR_COMPLETED"
                        return
                    }
                    is WorkstationLlmAction.ToolBatchInvocation -> {
                        val summaryCalls = action.calls.joinToString(", ") { "${it.toolName}(${it.arguments})" }
                        run.messages.add(WorkstationLlmMessage("assistant", "TOOL_BATCH [$summaryCalls]"))
                        val allPureReadOnly = action.calls.all { call ->
                            val t = call.toolName.trim()
                            t !in setOf(WorkstationPolicyGate.TOOL_UPDATE_TODO, WorkstationPolicyGate.TOOL_ASK_USER) &&
                                policyGate.evaluate(call).tier == WorkstationRiskTier.L0_READ_ONLY
                        }
                        if (allPureReadOnly) {
                            publishRunning(
                                run,
                                "并行只读(${action.calls.size})",
                                "${formatRoundPrefix(run)}：并行执行 ${action.calls.size} 个只读工具…",
                            )
                            val feedback = executeReadOnlyBatch(run, action.calls, planMode = false)
                            run.messages.add(WorkstationLlmMessage("user", feedback))
                        } else {
                            publishRunning(
                                run,
                                "批处理(${action.calls.size})",
                                "${formatRoundPrefix(run)}：顺序执行 ${action.calls.size} 个工程操作…",
                            )
                            val suspendedL2 = executeMixedBatch(run, action.calls)
                            if (suspendedL2) {
                                leaveReason = "WAITING_L2_APPROVAL"
                                return
                            }
                            if (checkStallBreaker(run)) {
                                leaveReason = "STALL_CIRCUIT_BREAKER"
                                return
                            }
                        }
                    }
                    is WorkstationLlmAction.ToolInvocation -> {
                        run.messages.add(
                            WorkstationLlmMessage(
                                "assistant",
                                "TOOL_CALL ${action.call.toolName} ${action.call.arguments}",
                            ),
                        )

                        val decision = policyGate.evaluate(action.call)
                        if (action.thought.isNotBlank() && decision.tier != WorkstationRiskTier.L0_READ_ONLY) {
                            appendChatItem(
                                WorkstationChatItem.AssistantNote(
                                    id = nextItemId("th"),
                                    text = sanitize(action.thought),
                                    timestampMs = nowEpochMs(),
                                ),
                            )
                        }
                        when (decision.tier) {
                            WorkstationRiskTier.HARD_DENY -> {
                                val deniedMsg = "HARD_DENY(${decision.reasonCode}): ${decision.detail}"
                                appendChatItem(
                                    WorkstationChatItem.ActionEventCard(
                                        id = nextItemId("deny"),
                                        toolName = action.call.toolName,
                                        tier = WorkstationRiskTier.HARD_DENY,
                                        summary = deniedMsg,
                                        success = false,
                                        timestampMs = nowEpochMs(),
                                    ),
                                )
                                callbacks.onAuditEvent("WORKSTATION_HARD_DENY", "runId=${run.runId},code=${decision.reasonCode}")
                                recordToolResultInRun(
                                    run,
                                    action.call,
                                    ToolExecOutcome(success = false, modelFeedback = deniedMsg, errorKey = deniedMsg),
                                )
                                if (checkStallBreaker(run)) {
                                    leaveReason = "STALL_CIRCUIT_BREAKER"
                                    return
                                }
                            }
                            WorkstationRiskTier.L2_HUMAN_APPROVAL -> {
                                if (tryAutoApproveL2(run, action.call, decision)) {
                                    publishRunning(
                                        run,
                                        action.call.toolName,
                                        "${formatRoundPrefix(run)}：自动放行执行 ${action.call.toolName}…",
                                    )
                                    val execOutcome = executeToolCall(run, action.call, WorkstationRiskTier.L2_HUMAN_APPROVAL)
                                    recordToolResultInRun(run, action.call, execOutcome)
                                    if (checkStallBreaker(run)) {
                                        leaveReason = "STALL_CIRCUIT_BREAKER"
                                        return
                                    }
                                } else {
                                    suspendForL2Approval(run, action.call, decision)
                                    leaveReason = "WAITING_L2_APPROVAL"
                                    return
                                }
                            }
                            WorkstationRiskTier.L0_READ_ONLY, WorkstationRiskTier.L1_SANDBOX_AUTO -> {
                                publishRunning(
                                    run,
                                    action.call.toolName,
                                    "${formatRoundPrefix(run)}：执行 ${action.call.toolName}…",
                                )
                                val execOutcome = executeToolCall(run, action.call, decision.tier)
                                recordToolResultInRun(run, action.call, execOutcome)
                                if (checkStallBreaker(run)) {
                                    leaveReason = "STALL_CIRCUIT_BREAKER"
                                    return
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            callbacks.onLeavingRunningState(leaveReason)
        }
    }

    private data class ToolExecOutcome(
        val success: Boolean,
        val modelFeedback: String,
        val errorKey: String? = null,
    )

    private fun executeToolCall(
        run: ActiveRun,
        call: WorkstationToolCall,
        tier: WorkstationRiskTier,
    ): ToolExecOutcome {
        val name = call.toolName.trim()
        if (!toolRegistry.contains(name)) return executeToolCallDirect(run, call, tier)
        val callId = "${run.runId}:$name:${toolCallSequence.incrementAndGet()}"
        activeToolDispatches[callId] = ActiveToolDispatch(run, call, tier)
        val timeoutMs = when (name) {
            WorkstationPolicyGate.TOOL_RUN_COMMAND ->
                ((call.arguments["timeout_sec"] as? String)?.toLongOrNull()?.coerceIn(1L, 180L)?.times(1_000L)
                    ?: commandTimeoutMillis) + 5_000L
            WorkstationPolicyGate.TOOL_SPAWN_SUBAGENT -> subagentTimeoutMillis + 10_000L
            WorkstationPolicyGate.TOOL_ASK_USER -> 600_000L
            WorkstationPolicyGate.TOOL_WEB_SEARCH, WorkstationPolicyGate.TOOL_READ_URL -> 60_000L
            else -> 30_000L
        }
        val result = try {
            toolPipeline.execute(name, call.arguments, org.mobileagent.v2.app.tool.ToolCallContext(
                callId = callId, sessionId = run.runId, caller = "workstation",
                emergencyStopBus = emergencyStopBus,
                timeoutMs = timeoutMs,
            ))
        } finally {
            activeToolDispatches.remove(callId)
        }
        return ToolExecOutcome(result.ok, result.output, result.errorDetail)
    }

    private fun executeToolCallDirect(
        run: ActiveRun,
        call: WorkstationToolCall,
        tier: WorkstationRiskTier,
    ): ToolExecOutcome {
        if (isHalted(run)) return ToolExecOutcome(false, "HALTED_BY_EMERGENCY_STOP")
        val started = monotonicNanos()
        val toolName = ExecutionTraceCopy.tool(call.toolName.trim())
        trace(run, ExecutionTraceKind.TOOL, ExecutionTraceStatus.RUNNING, TraceLabel.TOOL, toolName)
        return try {
            when (call.toolName.trim()) {
                WorkstationPolicyGate.TOOL_LIST_TREE -> executeListTree(run, call)
                WorkstationPolicyGate.TOOL_GLOB_FILES -> executeGlobFiles(run, call)
                WorkstationPolicyGate.TOOL_READ_FILE -> executeReadFile(run, call)
                WorkstationPolicyGate.TOOL_READ_DOCUMENT -> executeReadDocument(run, call)
                WorkstationPolicyGate.TOOL_RG_SEARCH -> executeRgSearch(run, call)
                WorkstationPolicyGate.TOOL_GIT_INSPECT -> executeGitInspect(run, call)
                WorkstationPolicyGate.TOOL_WEB_SEARCH -> executeWebSearch(run, call)
                WorkstationPolicyGate.TOOL_READ_URL -> executeReadUrl(run, call)
                WorkstationPolicyGate.TOOL_ASK_USER -> executeAskUser(run, call)
                WorkstationPolicyGate.TOOL_UPDATE_TODO -> executeUpdateTodo(run, call)
                WorkstationPolicyGate.TOOL_APPLY_PATCH -> executeApplyPatch(run, call, tier)
                WorkstationPolicyGate.TOOL_EXPORT_DOCUMENT -> executeExportDocument(run, call, tier)
                WorkstationPolicyGate.TOOL_DELETE_FILE -> executeDeleteFile(run, call, tier)
                WorkstationPolicyGate.TOOL_MOVE_FILE -> executeMoveFile(run, call, tier)
                WorkstationPolicyGate.TOOL_RUN_COMMAND -> executeRunCommand(run, call, tier)
                WorkstationPolicyGate.TOOL_SPAWN_SUBAGENT -> executeSpawnSubagent(run, call, tier)
                else -> ToolExecOutcome(
                    success = false,
                    modelFeedback = "Unknown tool: ${call.toolName}",
                    errorKey = "UNKNOWN_TOOL:${call.toolName}",
                )
            }
        } catch (t: Throwable) {
            val detail = sanitize(t.message ?: t::class.simpleName ?: "工具执行失败")
            appendChatItem(
                WorkstationChatItem.ActionEventCard(
                    id = nextItemId("err"),
                    toolName = call.toolName,
                    tier = tier,
                    summary = "执行失败: $detail",
                    success = false,
                    timestampMs = nowEpochMs(),
                ),
            )
            ToolExecOutcome(
                success = false,
                modelFeedback = "TOOL_ERROR(${call.toolName}): $detail",
                errorKey = detail,
            )
        }.also { outcome ->
            val status = if (outcome.success) ExecutionTraceStatus.OK else ExecutionTraceStatus.BLOCKED
            trace(run, ExecutionTraceKind.TOOL, status, TraceLabel.TOOL_DONE, toolName, elapsedSince(started))
        }
    }

    private fun tryAutoApproveL2(
        run: ActiveRun,
        call: WorkstationToolCall,
        decision: PolicyDecision,
    ): Boolean {
        val level = runCatching { autonomyLevelProvider() }.getOrDefault(MarsAutonomyLevel.SUPERVISED)
        val evaluation = WorkstationAutonomyEvaluator.evaluate(
            level = level,
            call = call,
            decision = decision,
            sessionTaintLocked = policyGate.isTaintLockedToL2(),
        )
        if (!evaluation.autoApprove) return false
        callbacks.onAuditEvent(
            "WORKSTATION_AUTO_APPROVED",
            "runId=${run.runId},tag=${evaluation.auditTag},tool=${call.toolName},code=${decision.reasonCode}",
        )
        appendChatItem(
            WorkstationChatItem.ActionEventCard(
                id = nextItemId("auto"),
                toolName = call.toolName,
                tier = WorkstationRiskTier.L2_HUMAN_APPROVAL,
                summary = "[${level.shortBadgeZh} 自动放行] ${summarizeCallTarget(call)} · ${evaluation.reason}",
                success = true,
                timestampMs = nowEpochMs(),
            ),
        )
        return true
    }

    private fun suspendForL2Approval(
        run: ActiveRun,
        call: WorkstationToolCall,
        decision: PolicyDecision,
    ) {
        val fullApprovalTarget = formatFullApprovalTarget(call)
        val shortSummary = summarizeCallTarget(call)
        val ticket = policyGate.issueL2Ticket(
            call = call,
            decision = decision,
            summary = "${call.toolName}: $shortSummary",
        )
        val pending = PendingL2Request(
            ticket = ticket,
            call = call,
            targetDisplay = fullApprovalTarget,
        )
        synchronized(stateLock) {
            if (isHalted(run)) {
                policyGate.revokeL2Ticket(ticket.approvalId)
                return
            }
            run.pendingL2 = pending
            recordActivity(run, Status.PAUSED_FOR_HUMAN, "这一步需要你亲自确认，我先替你把关。")
            chatHistory.add(WorkstationChatItem.L2ApprovalCard(nextItemId("l2"), pending))
            run.l2Expiry = l2Deadlines.schedule(
                { expireL2(run, pending) },
                (ticket.expiresAtNanos - monotonicNanos()).coerceAtLeast(0),
                TimeUnit.NANOSECONDS,
            )
            run.approvalStarted = monotonicNanos()
            trace(run, ExecutionTraceKind.WAIT, ExecutionTraceStatus.RUNNING, TraceLabel.APPROVAL)
            publishChatL2(run, pending)
            if (isHalted(run)) return
            setState(
                AgentRunState.WaitingL2Approval(
                    run.runId, run.round, run.effectiveHardCapRounds, pending,
                    run.totalTokensUsed, policyGate.isTaintLockedToL2(),
                    run.startedAtMs, run.plan,
                ),
            )
            if (isHalted(run)) return
            emitPlanCard(run, PlanCardPhase.WAITING_L2, "等待人工审批：${ticket.summary}", activeTool = call.toolName)
            callbacks.onL2ApprovalNeeded(run.runId, pending)
            callbacks.onAuditEvent(
                "WORKSTATION_L2_SUSPENDED",
                "runId=${run.runId},tool=${call.toolName},reason=${decision.reasonCode}",
            )
        }
    }

    /** Executes mixed L0/L1 tool batches sequentially through [WorkstationPolicyGate], suspending cleanly if an item requires L2. */
    private fun executeMixedBatch(run: ActiveRun, calls: List<WorkstationToolCall>): Boolean {
        val entries = mutableListOf<String>()
        var lastCall: WorkstationToolCall = calls.first()
        var lastOutcome = ToolExecOutcome(true, "")
        for ((idx, call) in calls.withIndex()) {
            if (isHalted(run)) return false
            val decision = policyGate.evaluate(call)
            when (decision.tier) {
                WorkstationRiskTier.HARD_DENY -> {
                    val deniedMsg = "HARD_DENY(${decision.reasonCode}): ${decision.detail}"
                    callbacks.onAuditEvent("WORKSTATION_HARD_DENY", "runId=${run.runId},code=${decision.reasonCode}")
                    entries += "[$idx:${call.toolName}]\n$deniedMsg"
                    lastCall = call
                    lastOutcome = ToolExecOutcome(false, deniedMsg, errorKey = deniedMsg)
                }
                WorkstationRiskTier.L2_HUMAN_APPROVAL -> {
                    if (tryAutoApproveL2(run, call, decision)) {
                        val outcome = executeToolCall(run, call, WorkstationRiskTier.L2_HUMAN_APPROVAL)
                        entries += "[$idx:${call.toolName}]\n${outcome.modelFeedback}"
                        lastCall = call
                        lastOutcome = outcome
                    } else {
                        if (entries.isNotEmpty()) {
                            run.messages.add(WorkstationLlmMessage("user", entries.joinToString("\n\n")))
                        }
                        suspendForL2Approval(run, call, decision)
                        return true
                    }
                }
                WorkstationRiskTier.L0_READ_ONLY, WorkstationRiskTier.L1_SANDBOX_AUTO -> {
                    val outcome = executeToolCall(run, call, decision.tier)
                    entries += "[$idx:${call.toolName}]\n${outcome.modelFeedback}"
                    lastCall = call
                    lastOutcome = outcome
                }
            }
        }
        recordToolResultInRun(run, lastCall, lastOutcome.copy(modelFeedback = entries.joinToString("\n\n")))
        return false
    }

    private data class BatchJob(val task: FutureTask<String>, val deadline: Long)

    private fun executeReadOnlyBatch(
        run: ActiveRun,
        calls: List<WorkstationToolCall>,
        planMode: Boolean,
    ): String {
        val started = monotonicNanos()
        val count = "${calls.size} 项"
        trace(run, ExecutionTraceKind.TOOL, ExecutionTraceStatus.RUNNING, TraceLabel.BATCH, count)
        var failed = true
        return try {
            dispatchReadOnlyBatch(run, calls, planMode) { failed = it }
        } finally {
            trace(run, ExecutionTraceKind.TOOL,
                if (failed) ExecutionTraceStatus.WARN else ExecutionTraceStatus.OK,
                TraceLabel.BATCH_DONE, count, elapsedSince(started))
        }
    }

    private fun dispatchReadOnlyBatch(
        run: ActiveRun,
        calls: List<WorkstationToolCall>,
        planMode: Boolean,
        onResults: (Boolean) -> Unit,
    ): String {
        var subagentCount = 0
        for (call in calls) {
            if (isHalted(run)) return "BATCH_CANCELLED"
            val tool = call.toolName.trim()
            if (tool == WorkstationPolicyGate.TOOL_SPAWN_SUBAGENT) {
                if (!run.subagentsEnabled) return "BATCH_DENIED($tool): Current execution mode disables subagents."
                if (++subagentCount > MAX_PARALLEL_SUBAGENTS) {
                    return "BATCH_DENIED($tool): At most $MAX_PARALLEL_SUBAGENTS concurrent research subagents allowed per turn."
                }
            }
            if (tool in setOf(WorkstationPolicyGate.TOOL_UPDATE_TODO, WorkstationPolicyGate.TOOL_ASK_USER) ||
                policyGate.evaluate(call).tier != WorkstationRiskTier.L0_READ_ONLY
            ) {
                return if (planMode) "BATCH_DENIED($tool): Plan mode only allows read-only L0 tools."
                else "BATCH_DENIED($tool): tool_batch only supports read-only L0 tools."
            }
        }

        val jobs = mutableListOf<BatchJob>()
        val failed = AtomicBoolean(false)
        try {
            val submittedAt = System.nanoTime()
            calls.forEachIndexed { index, call ->
                if (isHalted(run)) return "BATCH_CANCELLED"
                val tool = call.toolName.trim()
                val timeoutMs = if (tool == WorkstationPolicyGate.TOOL_SPAWN_SUBAGENT) {
                    maxOf(commandTimeoutMillis, subagentTimeoutMillis)
                } else commandTimeoutMillis
                val deadline = submittedAt + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                val task = FutureTask {
                    when {
                        isHalted(run) -> "BATCH_ITEM_CANCELLED"
                        deadline - System.nanoTime() <= 0L -> "BATCH_ITEM_TIMEOUT"
                        else -> {
                            val outcome = executeToolCall(run, call, WorkstationRiskTier.L0_READ_ONLY)
                            if (!outcome.success) failed.set(true)
                            "[$index:$tool]\n${outcome.modelFeedback}"
                        }
                    }
                }
                jobs.add(BatchJob(task, deadline))
                batchExecutor.execute(task)
            }

            val results = arrayOfNulls<String>(jobs.size)
            while (results.any { it == null }) {
                if (isHalted(run)) return "BATCH_CANCELLED"
                var nextCheck = BATCH_POLL_NANOS
                jobs.forEachIndexed { index, (task, deadline) ->
                    if (results[index] != null) return@forEachIndexed
                    val remaining = deadline - System.nanoTime()
                    results[index] = when {
                        task.isDone -> batchResult(task)
                        remaining <= 0L -> {
                            task.cancel(true)
                            "BATCH_ITEM_TIMEOUT"
                        }
                        else -> {
                            nextCheck = minOf(nextCheck, remaining)
                            null
                        }
                    }
                }
                if (results.any { it == null }) TimeUnit.NANOSECONDS.sleep(nextCheck)
            }
            onResults(failed.get() || results.any { it?.startsWith("BATCH_ITEM_") == true })
            return results.joinToString("\n\n")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return "BATCH_CANCELLED"
        } catch (_: RejectedExecutionException) {
            return "BATCH_EXECUTOR_UNAVAILABLE"
        } finally {
            jobs.forEach { (task, _) ->
                if (!task.isDone) task.cancel(true)
                (batchExecutor as? ThreadPoolExecutor)?.remove(task)
            }
        }
    }

    private fun batchResult(task: FutureTask<String>): String = try {
        task.get()
    } catch (_: ExecutionException) {
        "BATCH_ITEM_ERROR"
    } catch (_: CancellationException) {
        "BATCH_ITEM_CANCELLED"
    }

    private fun executeSpawnSubagent(
        run: ActiveRun,
        call: WorkstationToolCall,
        tier: WorkstationRiskTier,
    ): ToolExecOutcome {
        if (!run.subagentsEnabled) {
            return ToolExecOutcome(
                success = false,
                modelFeedback = "SUBAGENT_DISABLED: Current execution mode (${run.executionMode?.wireId ?: "fast"}) disables spawn_subagent. Execute directly.",
                errorKey = "SUBAGENT_DISABLED",
            )
        }
        val role = WorkstationSubagentRole.fromWire(call.arguments["role"])
            ?: return ToolExecOutcome(
                success = false,
                modelFeedback = "INVALID_SUBAGENT_ROLE: role must be research, verifier, or worker.",
                errorKey = "INVALID_SUBAGENT_ROLE",
            )
        val taskPrompt = call.arguments["task"]?.trim().orEmpty()
        val specialistName = sanitize(call.arguments["name"]?.trim().orEmpty().ifBlank { role.wireId }).take(36)
        val scopeRelDir = call.arguments["scope"]?.trim()?.takeIf { it.isNotEmpty() }

        publishRunning(
            run,
            "子代理:$specialistName",
            "${formatRoundPrefix(run)}：委派 ${role.labelZh}（$specialistName）执行子任务…",
        )
        if (isHalted(run)) return ToolExecOutcome(false, "SUBAGENT_CANCELLED")
        val result = subagentRunner.runSubagent(
            request = SubagentExecutionRequest(
                parentRunId = run.runId,
                role = role,
                specialistName = specialistName,
                taskPrompt = taskPrompt,
                scopeRelDir = scopeRelDir,
            ),
            isHalted = { isHalted(run) },
            executeTool = { subCall, subTier ->
                val out = executeToolCall(run, subCall, subTier)
                out.success to out.modelFeedback
            },
            onProgress = { progress ->
                trace(
                    run, ExecutionTraceKind.SUBAGENT, progress.status, progress.label,
                    ExecutionTraceCopy.subagent(progress.role.wireId, progress.round, progress.maxRounds,
                        progress.tool, progress.tokens), progress.elapsedMs, progress.subagentId,
                )
            },
        )
        synchronized(stateLock) {
            run.totalTokensUsed += result.tokensUsed
        }
        if (isHalted(run)) return ToolExecOutcome(false, "SUBAGENT_CANCELLED")
        val succeeded = result.state == org.mobileagent.v2.app.agent.contracts.SubagentState.COMPLETED
        val summaryLine = "${role.labelZh}($specialistName) · ${result.roundsUsed} 轮 · ${result.tokensUsed} tokens"
        appendChatItem(
            WorkstationChatItem.ActionEventCard(
                id = nextItemId("sub"),
                toolName = "spawn_subagent:$specialistName",
                tier = tier,
                summary = summaryLine,
                success = succeeded,
                timestampMs = nowEpochMs(),
            ),
        )
        callbacks.onAuditEvent(
            "WORKSTATION_SUBAGENT_DONE",
            "runId=${run.runId},subId=${result.subagentId},role=${role.wireId},state=${result.state.name},rounds=${result.roundsUsed},tokens=${result.tokensUsed}",
        )
        val scanned = scanAndAuditTaint(run, "subagent:$specialistName", result.summary)
        val feedback = buildString {
            append("[SUBAGENT id=${result.subagentId} role=${role.wireId} name=$specialistName state=${result.state.name} rounds=${result.roundsUsed} tokens=${result.tokensUsed}]\n")
            append(scanned.wrappedContent)
        }
        return ToolExecOutcome(
            success = succeeded,
            modelFeedback = feedback,
            errorKey = if (succeeded) null else "SUBAGENT_${result.state.name}:$specialistName",
        )
    }

    private fun executeGlobFiles(run: ActiveRun, call: WorkstationToolCall): ToolExecOutcome {
        val pattern = call.arguments["pattern"]?.trim().orEmpty().ifBlank { "*" }
        val rawPath = call.arguments["path"].orEmpty().ifBlank { "." }
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = true)
        if (checked is PathCheckResult.Denied) {
            return ToolExecOutcome(false, "DENIED: ${checked.detail}", checked.reasonCode)
        }
        val baseDir = (checked as PathCheckResult.Allowed).resolved.canonicalFile
        val maxResults = (call.arguments["max_results"]?.toIntOrNull() ?: 120).coerceIn(1, 300)
        val regex = globToRegex(pattern)
        val rootPath = policyGate.canonicalWorkspaceRoot.path
        val hits = mutableListOf<String>()

        fun walk(dir: File, depth: Int) {
            if (hits.size >= maxResults || depth > 10) return
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (hits.size >= maxResults) return
                if (child.isDirectory) {
                    if (child.name !in SKIP_TREE_DIRS) walk(child, depth + 1)
                } else if (child.isFile) {
                    val rel = child.canonicalPath.removePrefix(rootPath).trimStart(File.separatorChar)
                        .replace(File.separatorChar, '/')
                    if (WorkstationPolicyGate.isSensitivePath(rel)) continue
                    if (regex.matches(rel) || regex.matches(child.name)) {
                        hits.add(rel)
                    }
                }
            }
        }
        if (baseDir.isDirectory) walk(baseDir, 0)
        appendReadOnlyEntry(
            run,
            ReadOnlyToolEntry(
                toolName = WorkstationPolicyGate.TOOL_GLOB_FILES,
                target = pattern.take(40),
                resultSummary = "${hits.size} 个文件",
            ),
        )
        val content = if (hits.isEmpty()) "(无匹配文件)" else hits.joinToString("\n")
        return ToolExecOutcome(true, "glob_files($pattern):\n$content")
    }

    private fun executeWebSearch(run: ActiveRun, call: WorkstationToolCall): ToolExecOutcome {
        val query = call.arguments["query"]?.trim().orEmpty()
        val maxResults = call.arguments["max_results"]?.toIntOrNull() ?: WorkstationWebTools.DEFAULT_MAX_RESULTS
        val result = webTools.search(query, maxResults) { !isHalted(run) }
        if (result.tainted) {
            callbacks.onAuditEvent("WORKSTATION_WEB_SEARCH_TAINT_FILTERED", "runId=${run.runId}")
            appendReadOnlyEntry(
                run,
                ReadOnlyToolEntry(
                    toolName = WorkstationPolicyGate.TOOL_WEB_SEARCH,
                    target = query.take(40),
                    resultSummary = "已拦截",
                ),
            )
            return ToolExecOutcome(false, result.content, errorKey = result.errorCode)
        }
        val wrapped = if (result.success) {
            val spilled = spillLargeOutputIfNeeded(run, "web_search", result.content)
            scanAndAuditTaint(run, "web_search:${query.take(40)}", spilled).wrappedContent
        } else {
            result.content
        }
        appendReadOnlyEntry(
            run,
            ReadOnlyToolEntry(
                toolName = WorkstationPolicyGate.TOOL_WEB_SEARCH,
                target = query.take(40),
                resultSummary = if (result.success) "已检索公开网页" else (result.errorCode ?: "失败"),
            ),
        )
        return ToolExecOutcome(result.success, wrapped, errorKey = result.errorCode)
    }

    private fun executeReadUrl(run: ActiveRun, call: WorkstationToolCall): ToolExecOutcome {
        val url = call.arguments["url"]?.trim().orEmpty()
        val result = webTools.readUrl(url) { !isHalted(run) }
        if (result.tainted) {
            callbacks.onAuditEvent("WORKSTATION_READ_URL_TAINT_BLOCKED", "runId=${run.runId}")
            appendReadOnlyEntry(
                run,
                ReadOnlyToolEntry(
                    toolName = WorkstationPolicyGate.TOOL_READ_URL,
                    target = url.take(48),
                    resultSummary = "已拦截",
                ),
            )
            return ToolExecOutcome(false, result.content, errorKey = result.errorCode)
        }
        val wrapped = if (result.success) {
            val spilled = spillLargeOutputIfNeeded(run, "read_url", result.content)
            scanAndAuditTaint(run, "read_url:${url.take(40)}", spilled).wrappedContent
        } else {
            result.content
        }
        appendReadOnlyEntry(
            run,
            ReadOnlyToolEntry(
                toolName = WorkstationPolicyGate.TOOL_READ_URL,
                target = url.take(48),
                resultSummary = if (result.success) "已读取网页" else (result.errorCode ?: "拦截"),
            ),
        )
        return ToolExecOutcome(result.success, wrapped, errorKey = result.errorCode)
    }

    private fun executeAskUser(run: ActiveRun, call: WorkstationToolCall): ToolExecOutcome {
        val question = call.arguments["question"]?.trim().orEmpty()
        if (question.isEmpty()) {
            return ToolExecOutcome(false, "INVALID_ASK_USER: question 不能为空", "INVALID_ASK_USER")
        }
        val options = call.arguments["options"]
            ?.split('|', '\n', '，', ',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.take(4)
            .orEmpty()
        appendChatItem(
            WorkstationChatItem.AssistantNote(
                id = nextItemId("ask"),
                text = if (options.isEmpty()) "需要确认：$question" else "需要确认：$question（可选：${options.joinToString(" / ")}）",
                timestampMs = nowEpochMs(),
            ),
        )
        val answer = askUserHandler?.invoke(question, options)?.trim()?.takeIf { it.isNotEmpty() }
        return if (answer != null) {
            ToolExecOutcome(true, "USER_ANSWER: $answer")
        } else {
            val fallback = options.firstOrNull() ?: "默认推荐方案"
            ToolExecOutcome(true, "USER_ANSWER_UNAVAILABLE: 请按推荐默认方案（$fallback）继续推进并在最终总结中说明选择。")
        }
    }

    private fun executeDeleteFile(
        run: ActiveRun,
        call: WorkstationToolCall,
        tier: WorkstationRiskTier,
    ): ToolExecOutcome {
        val rawPath = call.arguments["path"].orEmpty()
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = false)
        if (checked is PathCheckResult.Denied) {
            return ToolExecOutcome(false, "DENIED: ${checked.detail}", checked.reasonCode)
        }
        val resolved = (checked as PathCheckResult.Allowed).resolved
        val result = snapshotManager.deleteFileWithSnapshot(run.runId, resolved)
        appendChatItem(
            WorkstationChatItem.ActionEventCard(
                id = nextItemId("del"),
                toolName = WorkstationPolicyGate.TOOL_DELETE_FILE,
                tier = tier,
                summary = "删除 ${result.relativePath} (-${result.diff.removedLines} 行，可一键回滚)",
                success = true,
                timestampMs = nowEpochMs(),
            ),
        )
        callbacks.onAuditEvent("WORKSTATION_FILE_DELETED", "runId=${run.runId},path=${result.relativePath}")
        return ToolExecOutcome(true, "FILE_DELETED ${result.relativePath} (snapshot preserved for rollback)")
    }

    private fun executeMoveFile(
        run: ActiveRun,
        call: WorkstationToolCall,
        tier: WorkstationRiskTier,
    ): ToolExecOutcome {
        val rawSrc = call.arguments["source"]?.takeIf { it.isNotBlank() } ?: call.arguments["from"].orEmpty()
        val rawDst = call.arguments["destination"]?.takeIf { it.isNotBlank() } ?: call.arguments["to"].orEmpty()
        val srcCheck = policyGate.resolveWorkspacePath(rawSrc, allowRoot = false)
        if (srcCheck is PathCheckResult.Denied) {
            return ToolExecOutcome(false, "DENIED: ${srcCheck.detail}", srcCheck.reasonCode)
        }
        val dstCheck = policyGate.resolveWorkspacePath(rawDst, allowRoot = false)
        if (dstCheck is PathCheckResult.Denied) {
            return ToolExecOutcome(false, "DENIED: ${dstCheck.detail}", dstCheck.reasonCode)
        }
        val (srcRes, dstRes) = snapshotManager.moveFileWithSnapshot(
            runId = run.runId,
            source = (srcCheck as PathCheckResult.Allowed).resolved,
            destination = (dstCheck as PathCheckResult.Allowed).resolved,
        )
        appendChatItem(
            WorkstationChatItem.ActionEventCard(
                id = nextItemId("mv"),
                toolName = WorkstationPolicyGate.TOOL_MOVE_FILE,
                tier = tier,
                summary = "移动 ${srcRes.relativePath} → ${dstRes.relativePath}（可一键回滚）",
                success = true,
                timestampMs = nowEpochMs(),
            ),
        )
        callbacks.onAuditEvent(
            "WORKSTATION_FILE_MOVED",
            "runId=${run.runId},src=${srcRes.relativePath},dst=${dstRes.relativePath}",
        )
        return ToolExecOutcome(true, "FILE_MOVED ${srcRes.relativePath} -> ${dstRes.relativePath} (snapshot preserved)")
    }

    private fun spillLargeOutputIfNeeded(run: ActiveRun, toolName: String, raw: String): String {
        if (raw.length <= MAX_INLINE_TOOL_OUTPUT_CHARS) return raw
        val logsDir = File(policyGate.canonicalWorkspaceRoot, ".mars_logs")
        runCatching {
            if (!logsDir.exists()) logsDir.mkdirs()
        }
        val fileName = "${run.runId}-r${run.round}-${itemSeq.incrementAndGet()}-${toolName.take(12)}.log"
        val logFile = File(logsDir, fileName)
        val saved = runCatching {
            logFile.writeText(raw, StandardCharsets.UTF_8)
            true
        }.getOrDefault(false)
        val head = raw.take(1_400)
        val tail = raw.takeLast(1_400)
        val pointer = if (saved) ".mars_logs/$fileName（可用 read_file 分段查看）" else "落盘失败"
        return "$head\n... [输出过长已自动压缩并落盘，共 ${raw.length} 字符，完整日志：$pointer] ...\n$tail"
    }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when (val ch = glob[i]) {
                '*' -> {
                    if (i + 1 < glob.length && glob[i + 1] == '*') {
                        if (i + 2 < glob.length && glob[i + 2] == '/') {
                            sb.append("(?:.*/)?")
                            i += 2
                        } else {
                            sb.append(".*")
                            i += 1
                        }
                    } else {
                        sb.append("[^/]*")
                    }
                }
                '?' -> sb.append("[^/]")
                '.', '(', ')', '+', '|', '^', '$', '@', '%', '[', ']', '{', '}', '\\' -> sb.append('\\').append(ch)
                else -> sb.append(ch)
            }
            i++
        }
        sb.append('$')
        return Regex(sb.toString())
    }

    private fun executeReadDocument(run: ActiveRun, call: WorkstationToolCall): ToolExecOutcome {
        val rawPath = call.arguments["path"].orEmpty()
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = false)
        if (checked is PathCheckResult.Denied) {
            return ToolExecOutcome(false, "DENIED: ${checked.detail}", checked.reasonCode)
        }
        val resolved = (checked as PathCheckResult.Allowed).resolved
        if (!resolved.canonicalFile.isFile) {
            return ToolExecOutcome(false, "FILE_NOT_FOUND: ${resolved.relativePosixPath}", "FILE_NOT_FOUND")
        }
        val result = resolved.canonicalFile.inputStream().use { input ->
            OfficeDocumentReader.read(resolved.canonicalFile.name, input)
        }
        return when (result) {
            is OfficeReadResult.Error -> ToolExecOutcome(false, "READ_DOCUMENT_ERROR(${result.code}): ${result.message}", result.code)
            is OfficeReadResult.Success -> {
                val spilled = spillLargeOutputIfNeeded(run, "read_document", result.text)
                val scan = scanAndAuditTaint(run, "read_document:${resolved.relativePosixPath}", spilled)
                appendReadOnlyEntry(
                    run,
                    ReadOnlyToolEntry(
                        toolName = WorkstationPolicyGate.TOOL_READ_DOCUMENT,
                        target = resolved.relativePosixPath,
                        resultSummary = result.summaryLine,
                    ),
                )
                ToolExecOutcome(
                    success = true,
                    modelFeedback = "DOCUMENT(${resolved.relativePosixPath}) [${result.summaryLine}]:\n${scan.wrappedContent}",
                )
            }
        }
    }

    private fun executeExportDocument(
        run: ActiveRun,
        call: WorkstationToolCall,
        tier: WorkstationRiskTier,
    ): ToolExecOutcome {
        val rawPath = call.arguments["path"].orEmpty()
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = false)
        if (checked is PathCheckResult.Denied) {
            return ToolExecOutcome(false, "DENIED: ${checked.detail}", checked.reasonCode)
        }
        val resolved = (checked as PathCheckResult.Allowed).resolved
        val title = call.arguments["title"]?.trim().orEmpty().ifBlank { resolved.canonicalFile.nameWithoutExtension }
        val content = call.arguments["content"].orEmpty()
        if (content.isBlank()) {
            return ToolExecOutcome(false, "INVALID_EXPORT: content 不能为空", "INVALID_EXPORT")
        }
        val ext = resolved.relativePosixPath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val bytes = when (ext) {
            "docx" -> OfficeDocumentExporter.exportDocx(title, content)
            "xlsx" -> OfficeDocumentExporter.exportMarkdownToXlsx(title, content)
            "ics" -> {
                val items = CalendarActionBridge.extractActionItems(content, nowEpochMs())
                    .ifEmpty {
                        val start = nowEpochMs() + 3_600_000L
                        listOf(org.mobileagent.v2.app.office.CalendarActionItem(title, start, start + 2_700_000L, content))
                    }
                OfficeDocumentExporter.exportIcs(items)
            }
            else -> return ToolExecOutcome(false, "UNSUPPORTED_EXPORT_FORMAT: 仅支持 .docx / .xlsx / .ics", "UNSUPPORTED_EXPORT_FORMAT")
        }
        val res = snapshotManager.writeBinaryWithSnapshot(run.runId, resolved, bytes)
        appendChatItem(
            WorkstationChatItem.ActionEventCard(
                id = nextItemId("exp"),
                toolName = WorkstationPolicyGate.TOOL_EXPORT_DOCUMENT,
                tier = tier,
                summary = "已导出办公文档 ${res.relativePath} (${bytes.size} bytes)",
                success = true,
                timestampMs = nowEpochMs(),
            ),
        )
        callbacks.onAuditEvent("WORKSTATION_DOC_EXPORTED", "runId=${run.runId},path=${res.relativePath},bytes=${bytes.size}")
        return ToolExecOutcome(true, "DOCUMENT_EXPORTED ${res.relativePath} (${bytes.size} bytes, snapshot preserved)")
    }

    private fun executeListTree(run: ActiveRun, call: WorkstationToolCall): ToolExecOutcome {
        val rawPath = call.arguments["path"].orEmpty().ifBlank { "." }
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = true)
        if (checked is PathCheckResult.Denied) {
            return ToolExecOutcome(false, "DENIED: ${checked.detail}", checked.reasonCode)
        }
        val baseDir = (checked as PathCheckResult.Allowed).resolved.canonicalFile
        val maxDepth = (call.arguments["max_depth"]?.toIntOrNull() ?: 3).coerceIn(1, 6)
        val maxEntries = (call.arguments["max_entries"]?.toIntOrNull() ?: 120).coerceIn(10, 300)

        val lines = mutableListOf<String>()
        val rootPath = policyGate.canonicalWorkspaceRoot.path
        fun walk(dir: File, depth: Int) {
            if (lines.size >= maxEntries || depth > maxDepth) return
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (lines.size >= maxEntries) return
                if (child.name in SKIP_TREE_DIRS) continue
                val rel = child.canonicalPath.removePrefix(rootPath).trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                if (WorkstationPolicyGate.isSensitivePath(rel)) continue
                lines.add(if (child.isDirectory) "$rel/" else rel)
                if (child.isDirectory && depth < maxDepth) {
                    walk(child, depth + 1)
                }
            }
        }
        if (baseDir.isDirectory) {
            walk(baseDir, 1)
        } else if (baseDir.isFile) {
            lines.add(checked.resolved.relativePosixPath)
        }

        appendReadOnlyEntry(

            run,
            ReadOnlyToolEntry(
                toolName = WorkstationPolicyGate.TOOL_LIST_TREE,
                target = rawPath,
                resultSummary = "${lines.size} 项",
            ),
        )
        val content = if (lines.isEmpty()) "(空目录)" else lines.joinToString("\n")
        return ToolExecOutcome(true, "list_tree($rawPath):\n$content")
    }

    private fun executeReadFile(run: ActiveRun, call: WorkstationToolCall): ToolExecOutcome {
        val rawPath = call.arguments["path"].orEmpty()
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = false)
        if (checked is PathCheckResult.Denied) {
            return ToolExecOutcome(false, "DENIED: ${checked.detail}", checked.reasonCode)
        }
        val resolved = (checked as PathCheckResult.Allowed).resolved
        if (!resolved.canonicalFile.isFile) {
            return ToolExecOutcome(false, "FILE_NOT_FOUND: ${resolved.relativePosixPath}", "FILE_NOT_FOUND")
        }
        val allLines = resolved.canonicalFile.readLines(StandardCharsets.UTF_8)
        val startLine = (call.arguments["start_line"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val requestedEnd = call.arguments["end_line"]?.toIntOrNull() ?: (startLine + 119)
        val endLine = requestedEnd.coerceIn(startLine, (startLine + MAX_READ_LINES - 1)).coerceAtMost(allLines.size.coerceAtLeast(1))

        val body = buildString {
            append("FILE: ").append(resolved.relativePosixPath)
                .append(" (lines ").append(startLine).append("-").append(endLine)
                .append(" of ").append(allLines.size).append(")\n")
            if (allLines.isNotEmpty() && startLine <= allLines.size) {
                for (ln in startLine..endLine) {
                    append(ln).append(": ").append(allLines[ln - 1]).append('\n')
                }
            }
        }

        val scan = scanAndAuditTaint(run, "read_file:${resolved.relativePosixPath}", body)
        appendReadOnlyEntry(
            run,
            ReadOnlyToolEntry(
                toolName = WorkstationPolicyGate.TOOL_READ_FILE,
                target = "${resolved.relativePosixPath}:$startLine-$endLine",
                resultSummary = "${(endLine - startLine + 1).coerceAtLeast(0)} 行",
            ),
        )
        return ToolExecOutcome(true, scan.wrappedContent)
    }

    private fun executeRgSearch(run: ActiveRun, call: WorkstationToolCall): ToolExecOutcome {
        val query = call.arguments["query"]?.trim().orEmpty()
        if (query.isEmpty()) {
            return ToolExecOutcome(false, "INVALID_QUERY: query 不能为空", "INVALID_QUERY")
        }
        val rawPath = call.arguments["path"].orEmpty().ifBlank { "." }
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = true)
        if (checked is PathCheckResult.Denied) {
            return ToolExecOutcome(false, "DENIED: ${checked.detail}", checked.reasonCode)
        }
        val base = (checked as PathCheckResult.Allowed).resolved.canonicalFile
        val maxMatches = (call.arguments["max_matches"]?.toIntOrNull() ?: 50).coerceIn(1, 100)
        val regex = runCatching { Regex(query) }.getOrNull()
        val matches = mutableListOf<String>()
        val rootPath = policyGate.canonicalWorkspaceRoot.path
        var filesScanned = 0
        var truncatedByBudget = false
        val scanDeadlineNanos = monotonicNanos() + TimeUnit.SECONDS.toNanos(RG_SEARCH_BUDGET_SECONDS)

        fun isLikelyBinaryFile(file: File): Boolean {
            val ext = file.extension.lowercase(Locale.ROOT)
            return ext in SKIP_BINARY_EXTENSIONS
        }

        fun searchFile(file: File) {
            if (matches.size >= maxMatches || truncatedByBudget || file.length() > MAX_SEARCH_FILE_BYTES) return
            if (isLikelyBinaryFile(file)) return
            if (filesScanned >= RG_SEARCH_MAX_FILES || monotonicNanos() > scanDeadlineNanos) {
                truncatedByBudget = true
                return
            }
            filesScanned++
            val rel = file.canonicalPath.removePrefix(rootPath).trimStart(File.separatorChar)
                .replace(File.separatorChar, '/')
            if (WorkstationPolicyGate.isSensitivePath(rel)) return
            val lines = runCatching { file.readLines(StandardCharsets.UTF_8) }.getOrNull() ?: return
            for (idx in lines.indices) {
                if (matches.size >= maxMatches) return
                val line = lines[idx]
                val hit = if (regex != null) regex.containsMatchIn(line) else line.contains(query)
                if (hit) {
                    matches.add("$rel:${idx + 1}: ${line.take(200)}")
                }
            }
        }

        fun walk(dir: File, depth: Int) {
            if (matches.size >= maxMatches || truncatedByBudget || depth > 8) return
            if (monotonicNanos() > scanDeadlineNanos) {
                truncatedByBudget = true
                return
            }
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (matches.size >= maxMatches || truncatedByBudget) return
                if (child.isDirectory) {
                    if (child.name !in SKIP_TREE_DIRS) walk(child, depth + 1)
                } else if (child.isFile) {
                    searchFile(child)
                }
            }
        }

        if (base.isDirectory) walk(base, 0) else if (base.isFile) searchFile(base)

        val rawOutput = buildString {
            if (matches.isEmpty()) {
                append("(无匹配结果，已扫描 $filesScanned 个文本文件)")
            } else {
                append(matches.joinToString("\n"))
            }
            if (truncatedByBudget) {
                append("\n[rg_search 已达单次扫描上限 ($filesScanned 文件 / ${RG_SEARCH_BUDGET_SECONDS}s)，请缩小 path 目录后重试]")
            }
        }
        val scan = scanAndAuditTaint(run, "rg_search:$query", rawOutput)
        appendReadOnlyEntry(
            run,
            ReadOnlyToolEntry(
                toolName = WorkstationPolicyGate.TOOL_RG_SEARCH,
                target = query.take(40),
                resultSummary = "${matches.size} 处命中",
            ),
        )
        return ToolExecOutcome(true, scan.wrappedContent)
    }

    private fun executeGitInspect(run: ActiveRun, call: WorkstationToolCall): ToolExecOutcome {
        val sub = call.arguments["subcommand"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val extra = call.arguments["args"]?.trim().orEmpty()
        val cmd = if (extra.isEmpty()) "git $sub" else "git $sub $extra"
        val (exitCode, output) = runShellViaPty(run, cmd)
        val truncated = truncateCommandOutput(output)
        val scan = scanAndAuditTaint(run, "git_inspect:$sub", truncated)
        appendReadOnlyEntry(
            run,
            ReadOnlyToolEntry(
                toolName = WorkstationPolicyGate.TOOL_GIT_INSPECT,
                target = "git $sub",
                resultSummary = "exit=$exitCode",
            ),
        )
        return ToolExecOutcome(
            success = exitCode == 0,
            modelFeedback = "git_inspect($sub) exit=$exitCode:\n${scan.wrappedContent}",
            errorKey = if (exitCode == 0) null else "GIT_EXIT_$exitCode:${output.take(120)}",
        )
    }

    private fun executeApplyPatch(
        run: ActiveRun,
        call: WorkstationToolCall,
        tier: WorkstationRiskTier,
    ): ToolExecOutcome {
        val rawPath = call.arguments["path"].orEmpty()
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = false)
        if (checked is PathCheckResult.Denied) {
            return ToolExecOutcome(false, "DENIED: ${checked.detail}", checked.reasonCode)
        }
        val resolved = (checked as PathCheckResult.Allowed).resolved
        val editsRaw = call.arguments["edits_json"]?.takeIf { it.isNotBlank() }
            ?: call.arguments["edits"]?.takeIf { it.isNotBlank() }
        val result = if (editsRaw != null) {
            val parsedEdits = parsePatchEdits(editsRaw)
                ?: return ToolExecOutcome(false, "INVALID_EDITS: edits_json 必须是包含 old_text/new_text 的 JSON 数组", "INVALID_EDITS")
            snapshotManager.applyEditsWithSnapshot(run.runId, resolved, parsedEdits)
        } else {
            snapshotManager.applyPatchWithSnapshot(
                runId = run.runId,
                resolved = resolved,
                oldText = call.arguments["old_text"],
                newText = call.arguments["new_text"],
                fullContent = call.arguments["full_content"],
            )
        }
        run.touchedFiles += result.relativePath
        appendChatItem(
            WorkstationChatItem.ActionEventCard(
                id = nextItemId("patch"),
                toolName = WorkstationPolicyGate.TOOL_APPLY_PATCH,
                tier = tier,
                summary = "修改 ${result.relativePath} (+${result.diff.addedLines}/-${result.diff.removedLines})",
                success = true,
                timestampMs = nowEpochMs(),
            ),
        )
        trace(run, ExecutionTraceKind.DIFF, ExecutionTraceStatus.OK, TraceLabel.PATCH,
            "+${result.diff.addedLines}/-${result.diff.removedLines}")
        callbacks.onAuditEvent(
            "WORKSTATION_PATCH_APPLIED",
            "runId=${run.runId},path=${result.relativePath},added=${result.diff.addedLines},removed=${result.diff.removedLines}",
        )
        return ToolExecOutcome(
            success = true,
            modelFeedback = "PATCH_APPLIED ${result.relativePath} (+${result.diff.addedLines}/-${result.diff.removedLines})\n${result.diff.unifiedText.take(2048)}",
        )
    }

    private fun parsePatchEdits(rawJson: String): List<PatchEdit>? {
        val list = runCatching { StrictJsonCodec().parse(rawJson.trim()) as? List<*> }.getOrNull() ?: return null
        if (list.isEmpty()) return null
        return list.mapNotNull { entry ->
            val obj = entry as? Map<*, *> ?: return null
            val oldText = obj["old_text"] as? String ?: return null
            val newText = obj["new_text"] as? String ?: return null
            PatchEdit(oldText, newText)
        }.takeIf { it.size == list.size }
    }

    private fun executeRunCommand(
        run: ActiveRun,
        call: WorkstationToolCall,
        tier: WorkstationRiskTier,
    ): ToolExecOutcome {
        val command = call.arguments["command"].orEmpty().trim()
        val relCwd = call.arguments["cwd"]?.trim()?.takeIf { it.isNotEmpty() }
        val workingDir = if (relCwd != null) {
            when (val checked = policyGate.resolveWorkspacePath(relCwd, allowRoot = true)) {
                is PathCheckResult.Denied -> return ToolExecOutcome(false, "DENIED: ${checked.detail}", checked.reasonCode)
                is PathCheckResult.Allowed -> checked.resolved.canonicalFile.absolutePath
            }
        } else {
            policyGate.canonicalWorkspaceRoot.absolutePath
        }
        val requestedTimeoutMs = call.arguments["timeout_sec"]?.toLongOrNull()?.let { sec ->
            TimeUnit.SECONDS.toMillis(sec.coerceIn(5L, MAX_COMMAND_TIMEOUT_SECONDS))
        } ?: commandTimeoutMillis
        val commandStarted = monotonicNanos()
        val (exitCode, output) = runShellViaPty(run, command, workingDir, requestedTimeoutMs)
        val spilled = spillLargeOutputIfNeeded(run, "run_command", output)
        val truncated = truncateCommandOutput(spilled)
        val scan = scanAndAuditTaint(run, "run_command:${command.take(40)}", truncated)

        if (tier == WorkstationRiskTier.L0_READ_ONLY) {
            appendReadOnlyEntry(
                run,
                ReadOnlyToolEntry(
                    toolName = WorkstationPolicyGate.TOOL_RUN_COMMAND,
                    target = command.take(50),
                    resultSummary = "exit=$exitCode",
                ),
            )
        } else {
            appendChatItem(
                WorkstationChatItem.ActionEventCard(
                    id = nextItemId("cmd"),
                    toolName = WorkstationPolicyGate.TOOL_RUN_COMMAND,
                    tier = tier,
                    summary = "${command.take(72)} (exit=$exitCode)",
                    success = exitCode == 0,
                    timestampMs = nowEpochMs(),
                ),
            )
            if (exitCode == 0) {
                run.lastVerificationNote = "${command.take(64)} → PASS"
            }
        }
        trace(run, ExecutionTraceKind.ACTION,
            if (exitCode == 0) ExecutionTraceStatus.OK else ExecutionTraceStatus.BLOCKED,
            TraceLabel.COMMAND, "退出码 $exitCode", elapsedSince(commandStarted))
        callbacks.onAuditEvent("WORKSTATION_COMMAND_RUN", "runId=${run.runId},tier=${tier.name},exit=$exitCode")

        return ToolExecOutcome(
            success = exitCode == 0,
            modelFeedback = "COMMAND_EXIT=$exitCode\n${scan.wrappedContent}",
            errorKey = if (exitCode == 0) null else "EXIT_$exitCode:${sanitize(truncated).take(160)}",
        )
    }

    private fun runShellViaPty(
        run: ActiveRun,
        command: String,
        workingDir: String = policyGate.canonicalWorkspaceRoot.absolutePath,
        timeoutMillis: Long = commandTimeoutMillis,
    ): Pair<Int, String> {
        val (shellProgram, env) = shellEnvProvider()
        val config = TerminalSessionConfig(
            program = shellProgram,
            args = listOf("-c", command),
            env = env,
            inheritEnv = true,
            workingDir = workingDir,
            cols = 120,
            rows = 40,
            scrollbackLimit = 2_000,
        )
        val spawn = emergencyStopBus.withSyncDispatchGuard(run.dispatchGeneration) {
            gatewayProvider().spawnSession(config)
        }
        val session = spawn.value ?: return -1 to "HALTED_BY_EMERGENCY_STOP"
        activeCommandSession.set(session)
        try {
            if (spawn.interruptedByStop || isHalted(run)) {
                runCatching { session.killProcessGroup() }
                return -1 to "HALTED_BY_EMERGENCY_STOP"
            }
            val deadlineNanos = monotonicNanos() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            var status: TerminalExitStatus? = null
            while (monotonicNanos() < deadlineNanos) {
                if (isHalted(run)) {
                    runCatching { session.killProcessGroup() }
                    return -1 to "HALTED_BY_EMERGENCY_STOP"
                }
                status = session.tryWait()
                if (status != null) break
                try {
                    Thread.sleep(20L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    runCatching { session.killProcessGroup() }
                    return -1 to "INTERRUPTED"
                }
            }
            if (status == null) {
                runCatching { session.killProcessGroup() }
                val snap = runCatching { session.plainTextSnapshot(2_000) }.getOrDefault("")
                return 124 to "$snap\n[COMMAND_TIMEOUT after ${timeoutMillis}ms]"
            }
            val output = runCatching { session.plainTextSnapshot(2_000) }.getOrDefault("")
            val code = status.code ?: status.signal?.let { 128 + it } ?: -1
            return code to output
        } finally {
            activeCommandSession.compareAndSet(session, null)
            runCatching { session.close() }
        }
    }

    private fun scanAndAuditTaint(run: ActiveRun, sourceLabel: String, content: String): TaintScanOutcome {
        val wasLocked = policyGate.isTaintLockedToL2()
        val scan = policyGate.scanAndWrapUntrustedOutput(sourceLabel, content)
        if (scan.tainted) {
            if (!wasLocked) {
                appendChatItem(
                    WorkstationChatItem.TaintAlertCard(
                        id = nextItemId("taint"),
                        detail = "Gate1 拦截间接注入 (${scan.blockDetail ?: "TAINT"})，本会话后续写入与命令已锁定升至 L2 强审批",
                        timestampMs = nowEpochMs(),
                    ),
                )
            }
            trace(run, ExecutionTraceKind.GATE, ExecutionTraceStatus.BLOCKED, TraceLabel.TAINT)
            callbacks.onAuditEvent(
                "WORKSTATION_TAINT_LOCKED_L2",
                "runId=${run.runId},source=$sourceLabel,detail=${scan.blockDetail ?: "TAINT"}",
            )
        }
        return scan
    }

    private fun recordToolResultInRun(
        run: ActiveRun,
        call: WorkstationToolCall,
        outcome: ToolExecOutcome,
    ) {
        run.messages.add(WorkstationLlmMessage("user", outcome.modelFeedback))
        if (outcome.success) {
            run.lastErrorHash = null
            run.consecutiveSameError = 0
            run.recentErrorHashes.clear()
        } else {
            val hash = computeErrorSignatureHash(call, outcome.errorKey ?: outcome.modelFeedback)
            if (hash == run.lastErrorHash) {
                run.consecutiveSameError += 1
            } else {
                run.lastErrorHash = hash
                run.consecutiveSameError = 1
            }
            run.recentErrorHashes.addLast(hash)
            while (run.recentErrorHashes.size > OSCILLATION_WINDOW_SIZE) {
                run.recentErrorHashes.removeFirst()
            }
        }
    }

    private fun checkStallBreaker(run: ActiveRun): Boolean {
        if (run.consecutiveSameError >= MAX_CONSECUTIVE_SAME_ERRORS) {
            finishOnCircuitBreaker(
                run = run,
                reason = "连续 ${run.consecutiveSameError} 轮触发相同错误，已停滞熔断 (STALL_CIRCUIT_BREAKER)",
            )
            return true
        }
        if (run.recentErrorHashes.size == OSCILLATION_WINDOW_SIZE) {
            val h = run.recentErrorHashes.toList()
            val isAlternatingLoop = h[0] != h[1] &&
                h[0] == h[2] && h[2] == h[4] &&
                h[1] == h[3] && h[3] == h[5]
            if (isAlternatingLoop) {
                finishOnCircuitBreaker(
                    run = run,
                    reason = "检测到连续 6 轮交替重复报错（A↔B 振荡循环），已停滞熔断 (STALL_CIRCUIT_BREAKER)",
                )
                return true
            }
        }
        return false
    }

    private fun compactRunMessagesIfNeeded(run: ActiveRun) {
        val threshold = run.autoCompactAfterMessages
        if (run.messages.size <= threshold) return
        val preserveTail = COMPACT_PRESERVE_RECENT_MESSAGES
        val compactEndExclusive = (run.messages.size - preserveTail).coerceAtLeast(2)
        if (compactEndExclusive <= 3) return
        val tail = run.messages.subList(compactEndExclusive, run.messages.size).toList()
        val middleCount = compactEndExclusive - 2
        val workingSummary = buildString {
            appendLine("$COMPACTED_MARKER (folded=$middleCount msgs, round=${run.round}):")
            run.plan?.let { p ->
                val done = p.todos.count { it.status == PlanTodoStatus.DONE }
                appendLine("- Todos: $done/${p.todos.size} done | projectDir=${p.projectDir}")
            }
            if (run.touchedFiles.isNotEmpty()) {
                appendLine("- Modified files: ${run.touchedFiles.joinToString(", ")}")
            }
            if (!run.lastVerificationNote.isNullOrBlank()) {
                appendLine("- Latest verification: ${run.lastVerificationNote}")
            }
            if (run.consecutiveSameError > 0 && run.lastErrorHash != null) {
                appendLine("- Consecutive identical failures: ${run.consecutiveSameError}")
            }
        }.trim()
        val headSys = run.messages[0]
        val headTask = run.messages[1]
        run.messages.clear()
        run.messages.add(headSys)
        run.messages.add(headTask)
        run.messages.add(WorkstationLlmMessage("user", workingSummary))
        run.messages.addAll(tail)
    }

    private fun formatRoundPrefix(run: ActiveRun): String =
        if (run.executionMode == WorkstationExecutionMode.DEEP) {
            "第 ${run.round} 轮(深度)"
        } else {
            "第 ${run.round}/${run.effectiveHardCapRounds} 轮"
        }

    private fun finishNormally(run: ActiveRun, summary: String, verificationNote: String?, rawSummary: String) {
        val diffs = runCatching {
            snapshotManager.buildRunDiffs(run.runId, policyGate.canonicalWorkspaceRoot)
        }.getOrDefault(emptyList())
        val elapsedMs = (nowEpochMs() - run.startedAtMs).coerceAtLeast(0L)
        val needsReview = diffs.isNotEmpty() || snapshotManager.hasSnapshot(run.runId)
        val finalPlan = run.plan?.markRemainingOnCompletion()
        val resolvedProjectDir = finalPlan?.projectDir
            ?: run.activeProjectDir
            ?: diffs.firstOrNull()?.relativePath?.substringBeforeLast('/', "")?.takeIf { it.isNotBlank() }
        projectMemoryStore.recordRun(
            projectDir = resolvedProjectDir,
            goal = run.goal,
            summary = summary,
            verificationNote = verificationNote,
            modifiedFiles = (diffs.map { it.relativePath } + run.touchedFiles).distinct(),
            timestampMs = nowEpochMs(),
        )
        onLessonObservation(
            LessonObservation(
                scope = LessonScope.WORKSTATION,
                triggerText = run.goal,
                pitfallText = "工作站任务完成后应保留可复用的验证要点",
                resolutionText = verificationNote?.takeIf { it.isNotBlank() } ?: summary,
                source = LessonSource.TASK_SUCCESS,
                confidenceScore = 0.68,
            ),
        )
        synchronized(stateLock) {
            if (activeRun !== run) return
            run.plan = finalPlan
            val receipt = if (needsReview) "已有变更等你确认。$rawSummary" else rawSummary
            recordActivity(run, if (needsReview) Status.PAUSED_FOR_HUMAN else Status.SUCCEEDED, receipt)
            activeRun = null
        }

        if (needsReview) {
            finishTrace(run, PlanCardPhase.PENDING_REVIEW)
            appendChatItem(
                WorkstationChatItem.FinalDiffReviewCard(
                    id = nextItemId("rev"),
                    runId = run.runId,
                    summary = summary,
                    verificationNote = verificationNote,
                    diffs = diffs,
                ),
            )
            updatePlanChatItem(run.runId, finalPlan, PlanCardPhase.PENDING_REVIEW)
            setState(
                AgentRunState.PendingFinalReview(
                    runId = run.runId,
                    summary = summary,
                    verificationNote = verificationNote,
                    diffs = diffs,
                    roundsUsed = run.round,
                    totalTokensUsed = run.totalTokensUsed,
                    elapsedMs = elapsedMs,
                    taintLockedToL2 = policyGate.isTaintLockedToL2(),
                    projectDir = resolvedProjectDir,
                    plan = finalPlan,
                    chatSessionId = run.chatSessionId,
                    traceV1 = run.trace.snapshot(),
                ),
            )
            emitPlanCard(run, PlanCardPhase.PENDING_REVIEW, "执行完成，共变更 ${diffs.size} 个文件，待你验收", activeTool = "待验收")
            callbacks.onChatDeliveryReady(
                run.runId,
                run.chatSessionId,
                WorkstationDeliveryCardPayload(
                    runId = run.runId,
                    projectDir = resolvedProjectDir,
                    summary = summary,
                    verificationNote = verificationNote,
                    files = diffs.map { DeliveryFileEntry(it.relativePath, it.isNewFile, it.addedLines, it.removedLines) },
                    status = ReviewDecisionStatus.PENDING,
                ),
            )
            callbacks.onFinalReviewReady(run.runId, summary, diffs.size, elapsedMs, isFailure = false)
        } else {
            appendChatItem(
                WorkstationChatItem.AssistantNote(
                    id = nextItemId("fin"),
                    text = summary,
                    timestampMs = nowEpochMs(),
                ),
            )
            updatePlanChatItem(run.runId, finalPlan, PlanCardPhase.COMPLETED)
            setState(
                AgentRunState.Completed(
                    runId = run.runId,
                    summary = summary,
                    roundsUsed = run.round,
                    totalTokensUsed = run.totalTokensUsed,
                    elapsedMs = elapsedMs,
                    projectDir = resolvedProjectDir,
                    plan = finalPlan,
                ),
            )
            emitPlanCard(run, PlanCardPhase.COMPLETED, summary, activeTool = "已完成")
            callbacks.onChatDeliveryReady(
                run.runId,
                run.chatSessionId,
                WorkstationDeliveryCardPayload(
                    runId = run.runId,
                    projectDir = resolvedProjectDir,
                    summary = summary,
                    verificationNote = verificationNote,
                    files = emptyList(),
                    status = ReviewDecisionStatus.CONFIRMED,
                ),
            )
            callbacks.onFinalReviewReady(run.runId, summary, 0, elapsedMs, isFailure = false)
        }
    }

    private fun finishOnCircuitBreaker(run: ActiveRun, reason: String) {
        val diffs = runCatching {
            snapshotManager.buildRunDiffs(run.runId, policyGate.canonicalWorkspaceRoot)
        }.getOrDefault(emptyList())
        val elapsedMs = (nowEpochMs() - run.startedAtMs).coerceAtLeast(0L)
        val resolvedProjectDir = run.plan?.projectDir ?: run.activeProjectDir
        synchronized(stateLock) {
            if (activeRun !== run) return
            val summary = reason.substringBefore(" ·").substringBefore(':')
            val review = if (diffs.isEmpty()) "" else "已有变更，可在工作区核对或撤回。"
            recordActivity(run, Status.FAILED, "任务提前停止。$summary。$review")
            activeRun = null
        }
        callbacks.onAuditEvent("WORKSTATION_CIRCUIT_BREAKER", "runId=${run.runId},reason=${sanitize(reason)}")

        if (diffs.isNotEmpty()) {
            finishTrace(run, PlanCardPhase.FAILED)
            // Preserve PendingFinalReview so user can still 1-click rollback partial L1 edits.
            appendChatItem(
                WorkstationChatItem.FinalDiffReviewCard(
                    id = nextItemId("rev"),
                    runId = run.runId,
                    summary = "任务因熔断提前停止：$reason（以下变更可一键回滚）",
                    verificationNote = run.lastVerificationNote,
                    diffs = diffs,
                ),
            )
            updatePlanChatItem(run.runId, run.plan, PlanCardPhase.FAILED)
            setState(
                AgentRunState.PendingFinalReview(
                    runId = run.runId,
                    summary = reason,
                    verificationNote = run.lastVerificationNote,
                    diffs = diffs,
                    roundsUsed = run.round,
                    totalTokensUsed = run.totalTokensUsed,
                    elapsedMs = elapsedMs,
                    taintLockedToL2 = policyGate.isTaintLockedToL2(),
                    projectDir = resolvedProjectDir,
                    plan = run.plan,
                    chatSessionId = run.chatSessionId,
                    traceV1 = run.trace.snapshot(),
                ),
            )
            emitPlanCard(run, PlanCardPhase.FAILED, reason, activeTool = "")
            callbacks.onChatDeliveryReady(
                run.runId,
                run.chatSessionId,
                WorkstationDeliveryCardPayload(
                    runId = run.runId,
                    projectDir = resolvedProjectDir,
                    summary = "任务因熔断提前停止：$reason",
                    verificationNote = run.lastVerificationNote,
                    files = diffs.map { DeliveryFileEntry(it.relativePath, it.isNewFile, it.addedLines, it.removedLines) },
                    status = ReviewDecisionStatus.PENDING,
                ),
            )
            callbacks.onFinalReviewReady(run.runId, reason, diffs.size, elapsedMs, isFailure = true)
        } else {
            appendChatItem(
                WorkstationChatItem.AssistantNote(
                    id = nextItemId("fail"),
                    text = reason,
                    timestampMs = nowEpochMs(),
                ),
            )
            updatePlanChatItem(run.runId, run.plan, PlanCardPhase.FAILED)
            setState(
                AgentRunState.Failed(
                    runId = run.runId,
                    reason = reason,
                    roundsUsed = run.round,
                    totalTokensUsed = run.totalTokensUsed,
                    plan = run.plan,
                ),
            )
            emitPlanCard(run, PlanCardPhase.FAILED, reason, activeTool = "")
            callbacks.onFinalReviewReady(run.runId, reason, 0, elapsedMs, isFailure = true)
        }
    }

    private fun trace(
        run: ActiveRun,
        kind: ExecutionTraceKind,
        status: ExecutionTraceStatus,
        label: TraceLabel,
        detail: String? = null,
        elapsedMs: Long? = null,
        subagentId: String? = null,
        terminal: Boolean = false,
    ) {
        run.trace.record(kind, status, label, detail, elapsedMs, subagentId, terminal) {
            callbacks.onExecutionTrace(run.chatSessionId, it)
        }
    }

    private fun elapsedSince(started: Long): Long =
        TimeUnit.NANOSECONDS.toMillis((monotonicNanos() - started).coerceAtLeast(0))

    private fun publishRunning(run: ActiveRun, activeTool: String, statusLine: String) {
        synchronized(stateLock) {
            if (isHalted(run)) return
            if (currentState is AgentRunState.WaitingL2Approval) {
                recordActivity(run, Status.RUNNING, "已收到你的审批决定，正在处理下一步。")
            }
            setState(
                AgentRunState.Running(
                    runId = run.runId,
                    round = run.round,
                    maxRounds = run.effectiveHardCapRounds,
                    activeToolName = activeTool,
                    statusLine = statusLine,
                    totalTokensUsed = run.totalTokensUsed,
                    taintLockedToL2 = policyGate.isTaintLockedToL2(),
                    startedAtMs = run.startedAtMs,
                    plan = run.plan,
                ),
            )
            if (isHalted(run)) return
            if (run.plan != null) {
                emitPlanCard(run, PlanCardPhase.RUNNING, statusLine, activeTool = activeTool)
            }
            callbacks.onRunningProgress(run.runId, run.round, run.effectiveHardCapRounds, activeTool, run.totalTokensUsed)
        }
    }

    private fun executeUpdateTodo(run: ActiveRun, call: WorkstationToolCall): ToolExecOutcome {
        val todoId = call.arguments["todo_id"]?.trim()
            ?: call.arguments["id"]?.trim()
            ?: ""
        if (todoId.isEmpty()) {
            return ToolExecOutcome(false, "INVALID_TODO: todo_id 不能为空", "INVALID_TODO")
        }
        val status = PlanTodoStatus.parse(call.arguments["status"])
        val note = call.arguments["note"]?.trim()?.takeIf { it.isNotEmpty() }
        val updatedPlan = synchronized(stateLock) {
            val existing = run.plan ?: return ToolExecOutcome(
                true,
                "NO_ACTIVE_PLAN: recorded todo($todoId)=${status.wire}",
            )
            existing.withTodoUpdated(todoId, status, note).also { run.plan = it }
        }
        upsertPlanChatItem(run.runId, updatedPlan, PlanCardPhase.RUNNING)
        val completed = updatedPlan.completedCount()
        val total = updatedPlan.todos.size
        val statusLine = "进度 $completed/$total · 更新步骤 #$todoId (${status.label})"
        publishRunning(run, WorkstationPolicyGate.TOOL_UPDATE_TODO, statusLine)
        return ToolExecOutcome(true, "TODO_UPDATED id=$todoId status=${status.wire} progress=$completed/$total")
    }

    private fun appendEngineeringContext(sb: StringBuilder, projectDir: String?, queryText: String = "") {
        val skillPrefix = runCatching { skillPrefixProvider?.invoke() }.getOrNull()?.trim().orEmpty()
        if (skillPrefix.isNotEmpty()) {
            sb.appendLine("ACTIVE_SKILLS_AND_MEMORY:")
            sb.appendLine(skillPrefix.take(MAX_SKILL_PREFIX_INJECT_CHARS))
        }
        val instructions = runCatching { projectMemoryStore.loadProjectInstructionSnippet(projectDir) }.getOrNull()
        if (!instructions.isNullOrBlank()) {
            val scan = policyGate.scanAndWrapUntrustedOutput("project_instructions", instructions)
            sb.appendLine("PROJECT_INSTRUCTIONS:")
            sb.appendLine(scan.wrappedContent)
        }
        val priorMemory = runCatching { projectMemoryStore.loadPromptContext(projectDir) }.getOrNull()
        if (!priorMemory.isNullOrBlank()) {
            sb.appendLine(priorMemory)
        }
        val lessons = runCatching { lessonContextProvider(projectDir, queryText) }.getOrNull()?.trim().orEmpty()
        if (lessons.isNotEmpty()) {
            sb.appendLine("AGENT_LESSON_MEMORY:")
            sb.appendLine(lessons.take(1_000))
        }
    }

    private fun buildPlanUserPrompt(goal: String, activeProjectDir: String?, runtimeNotice: String?): String =
        buildString {
            appendLine("WORKSPACE_ROOT: ${policyGate.canonicalWorkspaceRoot.absolutePath}")
            if (!activeProjectDir.isNullOrBlank()) {
                appendLine("ACTIVE_PROJECT_DIR: $activeProjectDir")
            }
            if (!runtimeNotice.isNullOrBlank()) {
                appendLine("RUNTIME_NOTE: $runtimeNotice")
            }
            appendEngineeringContext(this, activeProjectDir, goal)
            append("USER_TASK: ").append(goal)
        }

    private fun buildExecutionUserPrompt(
        goal: String,
        plan: WorkstationProjectPlan?,
        activeProjectDir: String?,
        runtimeNotice: String?,
    ): String = buildString {
        appendLine("WORKSPACE_ROOT: ${policyGate.canonicalWorkspaceRoot.absolutePath}")
        if (!activeProjectDir.isNullOrBlank()) {
            appendLine("ACTIVE_PROJECT_DIR: $activeProjectDir")
        }
        if (!runtimeNotice.isNullOrBlank()) {
            appendLine("RUNTIME_NOTE: $runtimeNotice")
        }
        appendEngineeringContext(this, activeProjectDir, goal)
        if (plan != null) {
            appendLine(plan.toPromptSummary())
        }
        append("USER_TASK: ").append(goal)
    }

    private fun emitPlanCard(
        run: ActiveRun,
        phase: PlanCardPhase,
        statusLine: String,
        activeTool: String,
    ) {
        if (phase.executionFinished) finishTrace(run, phase)
        else if (run.trace.isFinished()) return
        callbacks.onPlanStateChanged(
            run.runId,
            run.chatSessionId,
            WorkstationPlanCardPayload(
                runId = run.runId,
                phase = phase,
                statusLine = statusLine,
                plan = run.plan,
                round = run.round,
                maxRounds = maxRounds,
                activeTool = activeTool,
                totalTokensUsed = run.totalTokensUsed,
                traceV1 = if (phase.executionFinished) run.trace.snapshot() else null,
            ),
        )
    }

    private fun finishTrace(run: ActiveRun, phase: PlanCardPhase) {
        val label = when (phase) {
            PlanCardPhase.PENDING_REVIEW -> TraceLabel.REVIEW
            PlanCardPhase.COMPLETED -> TraceLabel.COMPLETED
            PlanCardPhase.CANCELLED -> if (emergencyStopBus.isKilled()) TraceLabel.STOPPED else TraceLabel.CANCELLED
            else -> TraceLabel.FAILED
        }
        val status = if (phase == PlanCardPhase.COMPLETED || phase == PlanCardPhase.PENDING_REVIEW) {
            ExecutionTraceStatus.OK
        } else ExecutionTraceStatus.BLOCKED
        trace(run, ExecutionTraceKind.DONE, status, label, elapsedMs = (nowEpochMs() - run.startedAtMs).coerceAtLeast(0),
            terminal = true)
    }

    private fun upsertPlanChatItem(runId: String, plan: WorkstationProjectPlan, phase: PlanCardPhase) {
        val snapshotItems = synchronized(stateLock) {
            val idx = chatHistory.indexOfLast { it is WorkstationChatItem.PlanCard && it.runId == runId }
            if (idx >= 0) {
                val existing = chatHistory[idx] as WorkstationChatItem.PlanCard
                chatHistory[idx] = existing.copy(plan = plan, phase = phase)
            } else {
                chatHistory.add(WorkstationChatItem.PlanCard(nextItemId("plan"), runId, plan, phase))
            }
            chatHistory.toList()
        }
        callbacks.onStateChanged(currentState, snapshotItems)
    }

    private fun updatePlanChatItem(runId: String, plan: WorkstationProjectPlan?, phase: PlanCardPhase) {
        if (plan == null) return
        upsertPlanChatItem(runId, plan, phase)
    }

    private fun recordActivity(run: ActiveRun, status: Status, summary: String) {
        activityBoard?.record(WORKSTATION, status, run.goal, summary, run.chatSessionId, run.runId)
    }

    private fun appendReadOnlyEntry(run: ActiveRun, entry: ReadOnlyToolEntry) {
        val (count, snapshotItems) = synchronized(stateLock) {
            val last = chatHistory.lastOrNull()
            val group = if (last is WorkstationChatItem.ReadOnlyGroupCard) {
                last.copy(entries = last.entries + entry).also { chatHistory[chatHistory.lastIndex] = it }
            } else {
                WorkstationChatItem.ReadOnlyGroupCard(
                    id = nextItemId("ro"),
                    entries = listOf(entry),
                    expanded = false,
                ).also(chatHistory::add)
            }
            group.entries.size to chatHistory.toList()
        }
        val detail = listOfNotNull("$count 项", ExecutionTraceCopy.tool(entry.toolName)).joinToString(" · ")
        trace(run, ExecutionTraceKind.TOOL, ExecutionTraceStatus.OK, TraceLabel.READ, detail)
        callbacks.onStateChanged(currentState, snapshotItems)
    }

    private fun appendChatItem(item: WorkstationChatItem) {
        val snapshotItems = synchronized(stateLock) {
            chatHistory.add(item)
            chatHistory.toList()
        }
        callbacks.onStateChanged(currentState, snapshotItems)
    }

    private fun updateL2CardResolution(approvalId: String, resolution: String) {
        val snapshotItems = synchronized(stateLock) {
            val idx = chatHistory.indexOfLast {
                it is WorkstationChatItem.L2ApprovalCard && it.pending.ticket.approvalId == approvalId
            }
            if (idx >= 0) {
                val card = chatHistory[idx] as WorkstationChatItem.L2ApprovalCard
                chatHistory[idx] = card.copy(resolution = resolution)
            }
            chatHistory.toList()
        }
        callbacks.onStateChanged(currentState, snapshotItems)
    }

    private fun updateReviewCardStatus(runId: String, status: ReviewDecisionStatus) {
        val snapshotItems = synchronized(stateLock) {
            val idx = chatHistory.indexOfLast {
                it is WorkstationChatItem.FinalDiffReviewCard && it.runId == runId
            }
            if (idx >= 0) {
                val card = chatHistory[idx] as WorkstationChatItem.FinalDiffReviewCard
                chatHistory[idx] = card.copy(status = status)
            }
            chatHistory.toList()
        }
        callbacks.onStateChanged(currentState, snapshotItems)
    }

    private fun setState(next: AgentRunState) {
        val snapshotItems = synchronized(stateLock) {
            currentState = next
            chatHistory.toList()
        }
        callbacks.onStateChanged(next, snapshotItems)
    }

    private fun isHalted(run: ActiveRun): Boolean =
        activeRun !== run || emergencyStopBus.dispatchGeneration() !== run.dispatchGeneration || Thread.currentThread().isInterrupted

    private fun nextItemId(prefix: String): String = "${prefix}_${itemSeq.incrementAndGet()}"

    private fun formatFullApprovalTarget(call: WorkstationToolCall): String {
        call.arguments["command"]?.takeIf { it.isNotEmpty() }?.let { return it }
        val path = call.arguments["path"]?.takeIf { it.isNotEmpty() }
        if (path != null) {
            val fullContent = call.arguments["full_content"]
            val oldText = call.arguments["old_text"]
            val newText = call.arguments["new_text"]
            return when {
                fullContent != null -> "$path\n[full_content]\n$fullContent"
                oldText != null || newText != null ->
                    "$path\n[old]\n${oldText.orEmpty()}\n[new]\n${newText.orEmpty()}"
                else -> path
            }
        }
        call.arguments["subcommand"]?.takeIf { it.isNotEmpty() }?.let { sub ->
            val extra = call.arguments["args"].orEmpty()
            return if (extra.isEmpty()) sub else "$sub $extra"
        }
        if (call.arguments.isNotEmpty()) {
            return call.arguments.entries.joinToString("\n") { "${it.key}=${it.value}" }
        }
        return call.toolName
    }

    private fun summarizeCallTarget(call: WorkstationToolCall): String {
        val target = call.arguments["command"]
            ?: call.arguments["path"]
            ?: call.arguments["subcommand"]
            ?: call.arguments.entries.joinToString(", ") { "${it.key}=${it.value.take(32)}" }
        return sanitize(target).ifBlank { call.toolName }.take(120)
    }

    private fun computeErrorSignatureHash(call: WorkstationToolCall, errorDetail: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(WorkstationPolicyGate.computeCallDigest(call).toByteArray(StandardCharsets.UTF_8))
        md.update(0)
        md.update(sanitize(errorDetail).take(160).toByteArray(StandardCharsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun sanitize(raw: String): String =
        raw.replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(220)

    companion object {
        const val DEFAULT_MAX_ROUNDS: Int = 20
        const val MAX_PLAN_ROUNDS: Int = 5
        const val MAX_CONSECUTIVE_SAME_ERRORS: Int = 3
        const val OSCILLATION_WINDOW_SIZE: Int = 6
        const val MAX_PARALLEL_SUBAGENTS: Int = 3
        private val BATCH_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(25)
        private val defaultWorkers by lazy { TaskRuntimeExecutors() }
        private val l2Deadlines = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "v2-workstation-l2-expiry").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private const val DEFAULT_COMPACT_AFTER_MESSAGES: Int = 24
        private const val COMPACT_PRESERVE_RECENT_MESSAGES: Int = 10
        private const val COMPACT_MAX_OLD_USER_CHARS: Int = 450
        private const val COMPACT_HEAD_CHARS: Int = 220
        private const val MAX_SKILL_PREFIX_INJECT_CHARS: Int = 2_400
        private const val MAX_COMMAND_TIMEOUT_SECONDS: Long = 180L
        private const val COMPACTED_MARKER: String = "[WORKING_MEMORY_COMPACTION]"

        internal fun isRecoverableJsonOrSchemaError(t: Throwable): Boolean {
            if (t is WorkstationActionResponseException) {
                return t.layer == WorkstationResponseError.INNER_JSON || t.layer == WorkstationResponseError.ACTION_SCHEMA
            }
            if (t !is IllegalArgumentException && t !is IllegalStateException) return false
            val msg = t.message.orEmpty()
            return msg.contains("invalid JSON", ignoreCase = true) ||
                msg.contains("invalid tool", ignoreCase = true) ||
                msg.contains("must be a JSON object", ignoreCase = true) ||
                msg.contains("unsupported response type", ignoreCase = true) ||
                msg.contains("expected ", ignoreCase = true) ||
                msg.contains("unexpected end", ignoreCase = true) ||
                msg.contains("trailing JSON", ignoreCase = true) ||
                msg.contains("unterminated", ignoreCase = true) ||
                msg.contains("nesting limit", ignoreCase = true) ||
                msg.contains("missing", ignoreCase = true) ||
                msg.contains("must not be empty", ignoreCase = true) ||
                msg.contains("must contain at least one", ignoreCase = true)
        }
        const val DEFAULT_COMMAND_TIMEOUT_MS: Long = 30_000L
        const val LLM_CALL_TIMEOUT_SECONDS: Long = CloudWorkstationLlmClient.DEFAULT_CALL_TIMEOUT_SECONDS
        const val OUTPUT_HEAD_BYTES: Int = 2 * 1024
        const val OUTPUT_TAIL_BYTES: Int = 6 * 1024
        private const val MAX_READ_LINES: Int = 300
        private const val MAX_SEARCH_FILE_BYTES: Long = 512L * 1024L
        private const val RG_SEARCH_MAX_FILES: Int = 600
        private const val RG_SEARCH_BUDGET_SECONDS: Long = 6L
        const val MAX_INLINE_TOOL_OUTPUT_CHARS: Int = 4_096
        private val SKIP_TREE_DIRS = setOf(
            ".git", "build", "target", ".gradle", "node_modules", "__pycache__", ".mars_logs",
            "usr", "workstation_snapshots", ".snapshots", "quant_vault", ".cache", ".venv", "venv",
        )
        private val SKIP_BINARY_EXTENSIONS = setOf(
            "so", "jar", "apk", "dex", "zip", "gz", "tar", "xz", "bz2", "7z",
            "png", "jpg", "jpeg", "webp", "gif", "bmp", "ico",
            "mp3", "wav", "ogg", "pcm", "m4a", "mp4",
            "onnx", "mkb", "db", "db-wal", "db-shm", "sqlite",
            "pdf", "docx", "xlsx", "pptx", "class", "o", "a", "bin", "exe",
        )

        /**
         * UTF-8 safe command output truncation preserving at most [headBytes] (2 KB) at the start
         * and [tailBytes] (6 KB) at the end, plus an explicit count of omitted lines and bytes.
         */
        fun truncateCommandOutput(
            raw: String,
            headBytes: Int = OUTPUT_HEAD_BYTES,
            tailBytes: Int = OUTPUT_TAIL_BYTES,
        ): String {
            require(headBytes >= 0 && tailBytes >= 0)
            val totalBytes = raw.toByteArray(StandardCharsets.UTF_8).size
            if (totalBytes <= headBytes + tailBytes) return raw

            var headEndIdx = 0
            var headAcc = 0
            while (headEndIdx < raw.length) {
                val cp = raw.codePointAt(headEndIdx)
                val cpLen = Character.charCount(cp)
                val utf8Len = utf8ByteLength(cp)
                if (headAcc + utf8Len > headBytes) break
                headAcc += utf8Len
                headEndIdx += cpLen
            }

            var tailStartIdx = raw.length
            var tailAcc = 0
            while (tailStartIdx > headEndIdx) {
                val cp = raw.codePointBefore(tailStartIdx)
                val cpLen = Character.charCount(cp)
                val utf8Len = utf8ByteLength(cp)
                if (tailAcc + utf8Len > tailBytes) break
                tailAcc += utf8Len
                tailStartIdx -= cpLen
            }

            val middle = raw.substring(headEndIdx, tailStartIdx)
            val omittedBytes = (totalBytes - headAcc - tailAcc).coerceAtLeast(0)
            val omittedLines = middle.count { it == '\n' } + if (middle.isNotEmpty()) 1 else 0
            val headStr = raw.substring(0, headEndIdx)
            val tailStr = raw.substring(tailStartIdx)
            return "$headStr\n... [输出已截断：省略约 $omittedLines 行 / $omittedBytes 字节] ...\n$tailStr"
        }

        private fun utf8ByteLength(codePoint: Int): Int = when {
            codePoint <= 0x7F -> 1
            codePoint <= 0x7FF -> 2
            codePoint <= 0xFFFF -> 3
            else -> 4
        }
    }
}
