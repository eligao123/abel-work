package org.mobileagent.v2.app.terminal

import android.content.Context
import android.util.Log
import org.mobileagent.v2.app.AppLaunchOutcome
import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.app.BuildConfig
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopForegroundService
import org.mobileagent.v2.app.FastAppLauncher
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.InstalledAppResolver
import org.mobileagent.v2.app.MarsAutonomyLevel
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.fastbrain.AndroidFastBrainExecutor
import org.mobileagent.v2.app.fastbrain.AndroidFastBrainSystemProbe
import org.mobileagent.v2.app.fastbrain.DeterministicRuleIntentClassifier
import org.mobileagent.v2.app.fastbrain.FastBrainBootstrapScanner
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.FirstHopPlan
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.fastbrain.SqliteFastBrainCatalogStore
import org.mobileagent.v2.app.hook.AgentHookRegistry
import org.mobileagent.v2.app.hook.BuiltInAgentHooks
import org.mobileagent.v2.app.memory.LessonObservation
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.ModelPoolRouter
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.app.orchestration.OrchestrationRejection
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.app.skill.GuiCapabilityDriver
import org.mobileagent.v2.app.skill.GuiSkillRiskGate
import org.mobileagent.v2.app.skill.MemoryBlackboardDriver
import org.mobileagent.v2.app.skill.SqliteSkillRegistryStore
import org.mobileagent.v2.app.skill.WorkstationSkillBridge
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEngine
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEvent
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceKind
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.PolicyEngine
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentClassifier
import org.mobileagent.v2.spi.fastbrain.NoOpSemanticIntentClassifier
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.SkillDomain
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal data class WorkstationExecutors(
    val io: Executor,
    val agent: Executor,
    val batch: Executor,
    val subagent: Executor,
)

/**
 * Owns terminal/workstation/FastBrain/GUI assembly. Constructor is side-effect free: every native
 * gateway, controller, database store and driver is created lazily on first actual use.
 */
internal class WorkstationRuntimeModule(
    private val appContext: Context,
    private val clock: Clock,
    private val guiLease: GuiExecutionLease,
    private val activityBoard: CrossModuleActivityBoard,
    private val storeProvider: () -> SqliteStore,
    private val configProvider: () -> EncryptedConfigStore.CloudSettings,
    private val budgetGuardProvider: (EncryptedConfigStore.CloudSettings) -> BudgetAndUsageGuard,
    private val executorsProvider: () -> WorkstationExecutors,
    private val deviceControlRejection: () -> OrchestrationRejection?,
    private val emitFirstHopFeedback: (FirstHopPlan) -> Unit,
    private val effectiveAutonomyLevel: () -> MarsAutonomyLevel,
    private val lessonContext: (projectDir: String?, goal: String) -> String,
    private val onLessonObservation: (LessonObservation) -> Unit,
    private val webToolsProvider: () -> WorkstationWebTools,
    private val auditProvider: () -> AuditLogStore,
    private val chatHistory: () -> ChatHistoryStore,
    private val activeChatSessionId: () -> String?,
    private val elderCare: () -> Boolean,
    private val emergencyKilled: () -> Boolean,
    private val runIo: (() -> Unit) -> Unit,
    private val runChatIo: (() -> Unit) -> Unit,
    private val runModelIo: (() -> Unit) -> Unit,
    private val appendChatReply: (String, String) -> Unit,
    private val notifyTimelineChanged: (String) -> Unit,
    private val isActivityDestroyed: () -> Boolean,
    private val updateAssistantStream: (String, String, String) -> Unit,
    private val clearTransientAssistantStreams: (String?) -> Unit,
    private val publishExecutionTrace: (String?, ExecutionTraceEvent) -> Unit,
    private val liveExecutionTrace: (String?, ExecutionTraceEngine, String?) -> List<ExecutionTraceEvent>,
    private val projectExecutionBackendProvider: () -> ProjectExecutionBackend,
    private val timelineRetries: TimelineRetryAttempts,
    private val ensurePosixWorkspaceRoot: () -> File,
    private val modelPoolProvider: (() -> ModelPoolConfig?)? = null,
    private val modelPoolRouter: ModelPoolRouter = ModelPoolRouter(),
    private val agentHookRegistry: AgentHookRegistry = BuiltInAgentHooks.defaultRegistry(),
) {
    private val terminalGatewayInitialized = AtomicBoolean(false)
    private val compactedSegmentStore: org.mobileagent.v2.app.compaction.CompactedSegmentStore by lazy {
        org.mobileagent.v2.app.compaction.SqliteCompactedSegmentStore(appContext)
    }
    val terminalGateway: NativeTerminalEngineGateway by lazy {
        terminalGatewayInitialized.set(true)
        NativeTerminalEngineGateway()
    }
    val bootstrapManager: WorkstationBootstrapManager by lazy {
        WorkstationBootstrapManager(appContext, terminalGateway)
    }
    val workstationLlmClient: CloudWorkstationLlmClient by lazy {
        CloudWorkstationLlmClient(
            sessionProvider = {
                val settings = configProvider()
                CloudWorkstationSessionContext(
                    settings = settings,
                    budgetGuard = budgetGuardProvider(settings),
                    clock = clock,
                )
            },
            emergencyStopBus = EmergencyStopBus.GLOBAL,
        )
    }
    /** Alternate tool-capable pool profiles used only for bounded in-step transient retries. */
    val fallbackWorkstationLlmClients: List<WorkstationLlmClient> by lazy {
        val pool = runCatching { modelPoolProvider?.invoke() }.getOrNull() ?: return@lazy emptyList()
        val active = runCatching { configProvider() }.getOrNull()
        val candidates = runCatching {
            modelPoolRouter.resolveCandidates(
                pool,
                ModelRoleSlot.TOOL_RELIABLE,
                requiresTools = true,
            )
        }.getOrDefault(emptyList())
        candidates.filter { profile ->
            active == null ||
                profile.baseUrl.trimEnd('/') != active.baseUrl.trimEnd('/') ||
                profile.model != active.model ||
                profile.apiKey != active.apiKey
        }.map { profile ->
            CloudWorkstationLlmClient(
                sessionProvider = {
                    val base = active ?: configProvider()
                    val settings = base.copy(
                        baseUrl = profile.baseUrl,
                        apiKey = profile.apiKey.orEmpty(),
                        model = profile.model,
                    )
                    CloudWorkstationSessionContext(
                        settings = settings,
                        budgetGuard = budgetGuardProvider(settings),
                        clock = clock,
                    )
                },
                emergencyStopBus = EmergencyStopBus.GLOBAL,
            )
        }
    }
    val workstationSnapshotManager: WorkstationSnapshotManager by lazy {
        WorkstationSnapshotManager(appContext.filesDir)
    }
    val skillRegistryStore: SqliteSkillRegistryStore by lazy {
        SqliteSkillRegistryStore(storeProvider())
    }
    val fastBrainCatalogStore: SqliteFastBrainCatalogStore by lazy {
        SqliteFastBrainCatalogStore(storeProvider())
    }
    private val fastBrainSystemProbe by lazy { AndroidFastBrainSystemProbe(appContext) }
    val fastBrainBootstrapScanner: FastBrainBootstrapScanner by lazy {
        FastBrainBootstrapScanner(catalogStore = fastBrainCatalogStore, probe = fastBrainSystemProbe)
    }
    val fastBrainRuleClassifier: DeterministicRuleIntentClassifier by lazy {
        DeterministicRuleIntentClassifier()
    }
    val fastBrainSemanticClassifier: FastBrainIntentClassifier by lazy {
        NoOpSemanticIntentClassifier
    }
    val fastBrainPrimitiveRouter: FastBrainPrimitiveRouter by lazy {
        FastBrainPrimitiveRouter(
            catalogStore = fastBrainCatalogStore,
            executor = AndroidFastBrainExecutor(
                context = appContext,
                emergencyStopBus = EmergencyStopBus.GLOBAL,
                dispatchGeneration = guiLease::dispatchGeneration,
                appResolverProvider = {
                    InstalledAppResolver.forContext(appContext, EmergencyStopBus.GLOBAL, guiLease.dispatchGeneration())
                },
                localNoteSink = { note ->
                    workstationSkillBridge.memoryDriver.execute(
                        CapabilityCall(
                            callId = "fb-note-${System.currentTimeMillis()}",
                            domain = SkillDomain.GENERAL,
                            capability = MemoryBlackboardDriver.CAP_WRITE,
                            arguments = mapOf("key" to "local_note_latest", "value" to note),
                        ),
                    ).success
                },
            ),
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            ruleClassifier = fastBrainRuleClassifier,
            semanticClassifier = fastBrainSemanticClassifier,
            systemProbe = fastBrainSystemProbe,
            guiLease = guiLease,
            appControlRejection = { deviceControlRejection() },
        )
    }
    val fastBrainFirstHopCoordinator: Mode1FastBrainFirstHopCoordinator by lazy {
        Mode1FastBrainFirstHopCoordinator(
            router = fastBrainPrimitiveRouter,
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            onLocalRecord = emitFirstHopFeedback,
        )
    }
    val guiCapabilityDriver: GuiCapabilityDriver by lazy {
        GuiCapabilityDriver(
            captureProvider = {
                Mode1AccessibilityService.current?.screenObserver?.let { observer ->
                    runCatching { observer.observeCapture() }.getOrNull()
                }
            },
            actuatorProvider = {
                val generation = guiLease.dispatchGeneration()
                val actuator = Mode1AccessibilityService.current?.inputActuator
                if (generation == null || actuator == null) null else object : InputActuator {
                    override fun execute(proposal: ActionProposal): ActionExecutionResult = actuator.execute(proposal, generation)
                }
            },
            appLauncher = { packageName, goal ->
                val bus = EmergencyStopBus.GLOBAL
                val generation = guiLease.dispatchGeneration()
                val launcher = FastAppLauncher.forContext(appContext, bus, generation)
                val target = goal?.takeIf { it.isNotBlank() }?.let(launcher::resolve)
                when {
                    target != null -> launcher.launch(target)
                    !packageName.isNullOrBlank() && packageName != appContext.packageName && !bus.isKilled() -> {
                        val resolver = InstalledAppResolver.forContext(appContext, bus, generation)
                        resolver.launch(packageName = packageName, appName = null) is AppLaunchOutcome.Launched
                    }
                    else -> false
                }
            },
            gate1 = Gate1TaintScanner(),
            gate2 = Gate2ActionVerifier(clock),
            policyEngineProvider = { PolicyEngine() },
            clock = clock,
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            availabilityCheck = { Mode1AccessibilityService.current != null },
        )
    }
    val guiSkillRiskGate: GuiSkillRiskGate by lazy {
        guiCapabilityDriver.createRiskGate()
    }
    val workstationSkillBridge: WorkstationSkillBridge by lazy {
        WorkstationSkillBridge(registry = skillRegistryStore).also { bridge ->
            bridge.registerGui(
                driver = guiCapabilityDriver,
                riskGate = guiSkillRiskGate,
                isAvailable = guiCapabilityDriver::isAvailable,
            )
        }
    }

    private data class ChatWorkstationRequest(
        val task: OrchestrationTask.Workstation,
        val sessionId: String?,
        val projectDir: String?,
    )

    private val submittingWorkstation = ThreadLocal<ChatWorkstationRequest>()
    @Volatile private var chatWorkstationRun: Pair<String, ChatWorkstationRequest>? = null
    private val workstationL2ChatSessions = ConcurrentHashMap<String, String>()
    val sessionActiveProjects = ConcurrentHashMap<String, String>()

    fun startChatWorkstation(task: OrchestrationTask.Workstation, sessionId: String?, canStart: () -> Boolean): Boolean {
        val request = ChatWorkstationRequest(
            task.copy(executionMode = task.executionMode ?: workstationController.state().executionMode),
            sessionId,
            sessionId?.let(sessionActiveProjects::get),
        )
        return startChatWorkstation(request, canStart)
    }

    private fun startChatWorkstation(request: ChatWorkstationRequest, canStart: () -> Boolean): Boolean {
        submittingWorkstation.set(request)
        try {
            return projectExecutionBackendProvider().startProject(
                goal = request.task.goal,
                chatSessionId = request.sessionId,
                requirePlanApproval = request.task.planFirst,
                activeProjectDir = request.projectDir,
                canStart = canStart,
                executionMode = request.task.executionMode,
            )
        } finally {
            submittingWorkstation.remove()
        }
    }

    private fun canStartChatProject(sessionId: String, generation: Any, goal: String): Boolean =
        WorkstationRetryPolicy.canStartProject(
            elderCare = elderCare(),
            sessionMatches = activeChatSessionId() == sessionId,
            emergencyKilled = emergencyKilled(),
            generationMatches = EmergencyStopBus.GLOBAL.dispatchGeneration() === generation,
            tainted = Gate1TaintScanner.containsTaint(goal),
            agentState = workstationController.state().agentState,
        )

    internal fun startProjectTaskFromChat(
        userText: String,
        goal: String,
        sessionId: String,
        executionMode: WorkstationExecutionMode,
    ): Boolean {
        val bus = EmergencyStopBus.GLOBAL
        val generation = bus.dispatchGeneration() ?: return false
        if (!canStartChatProject(sessionId, generation, userText) || Gate1TaintScanner.containsTaint(goal)) return false
        val request = ChatWorkstationRequest(
            task = OrchestrationTask.Workstation(
                goal = goal,
                planFirst = executionMode.defaultRequirePlanApproval,
                executionMode = executionMode,
            ),
            sessionId = sessionId,
            projectDir = sessionActiveProjects[sessionId],
        )
        return runCatching {
            runChatIo {
                if (!canStartChatProject(sessionId, generation, goal) || Gate1TaintScanner.containsTaint(userText)) {
                    return@runChatIo
                }
                val messageId = UUID.randomUUID().toString()
                val saved = runCatching {
                    chatHistory().appendMessage(
                        sessionId = sessionId,
                        role = ChatRole.USER,
                        kind = ChatMessageKind.TEXT,
                        content = userText,
                        messageId = messageId,
                    )
                }.onFailure { error ->
                    Log.w("V2Workstation", "Could not save the project request (${error.javaClass.simpleName})")
                }.getOrNull()
                if (saved == null) return@runChatIo
                val started = runCatching {
                    startChatWorkstation(request) { canStartChatProject(sessionId, generation, request.task.goal) }
                }.onFailure { error ->
                    Log.w("V2Workstation", "Could not start the project request (${error.javaClass.simpleName})")
                }.getOrDefault(false)
                if (!started) {
                    runCatching { chatHistory().deleteMessage(sessionId, messageId) }
                    notifyTimelineChanged(sessionId)
                    return@runChatIo
                }
                notifyTimelineChanged(sessionId)
                appendChatReply(
                    sessionId,
                    "已启动${executionMode.labelZh}工程构建，计划卡、实时思考与执行轨迹会显示在当前对话。",
                )
            }
            true
        }.getOrDefault(false)
    }

    internal fun showsWorkstationRetry(message: ChatMessage, payload: WorkstationPlanCardPayload): Boolean {
        val run = chatWorkstationRun
        return WorkstationRetryPolicy.showsRetry(
            phase = payload.phase,
            retryAvailable = payload.retryAvailable,
            messageId = message.messageId,
            runId = payload.runId,
            retryState = timelineRetries.state(message.messageId),
            activeRunId = run?.first,
            activeRunSessionId = run?.second?.sessionId,
            messageSessionId = message.sessionId,
        )
    }

    internal fun retryWorkstation(sessionId: String, runId: String, messageId: String) {
        if (!timelineRetries.begin(messageId)) return
        fun finish(submitted: Boolean, reason: String? = null) {
            timelineRetries.finish(messageId, submitted)
            if (reason != null) appendChatReply(sessionId, reason)
            notifyTimelineChanged(sessionId)
        }

        val generation = EmergencyStopBus.GLOBAL.dispatchGeneration()
        if (generation == null) {
            finish(false, "急停已开启，请解除急停后重试。")
            return
        }
        try {
            runModelIo {
                try {
                    val run = chatWorkstationRun
                    val request = run?.second?.takeIf { run.first == runId && it.sessionId == sessionId }
                    val current = {
                        activeChatSessionId() == sessionId && !elderCare() &&
                            EmergencyStopBus.GLOBAL.dispatchGeneration() === generation &&
                            chatWorkstationRun === run &&
                            (workstationController.state().agentState as? AgentRunState.Failed)?.runId == runId
                    }
                    val requestMatches = request != null
                    val currentValid = requestMatches && current()
                    val snapshotPresent = currentValid && workstationSnapshotManager.hasSnapshot(runId)
                    when (WorkstationRetryPolicy.retryBlock(true, elderCare(), requestMatches, currentValid, snapshotPresent)) {
                        WorkstationRetryBlock.ELDER_CARE -> finish(false, MarsExperienceMode.TOOLS_UNAVAILABLE)
                        WorkstationRetryBlock.STATE_CHANGED ->
                            finish(false, "工作站状态已变化，请处理当前任务后再试。")
                        WorkstationRetryBlock.SNAPSHOT_PRESENT ->
                            finish(false, "该运行保留了工作区变更，请先检查交付。")
                        WorkstationRetryBlock.EMERGENCY_STOPPED -> finish(false, "急停已开启，请解除急停后重试。")
                        null -> {
                            if (startChatWorkstation(request!!, current)) finish(true)
                            else finish(false, "工作站任务暂时无法重新启动，请稍后再试。")
                        }
                    }
                } catch (error: Exception) {
                    Log.w("V2Workstation", "Could not retry the Workstation run", error)
                    finish(false, "工作站任务暂时无法重新启动，请稍后再试。")
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            finish(false, "工作站任务暂时无法调度，请稍后再试。")
        }
    }

    private val workstationControllerLazy = lazy {
        lateinit var controllerRef: WorkstationController
        val executors = executorsProvider()
        controllerRef = WorkstationController(
            gatewayProvider = { terminalGateway },
            bootstrapManager = bootstrapManager,
            ioExecutor = executors.io,
            workstationMode = BuildConfig.WORKSTATION_MODE,
            bundledBootstrapProvider = { appContext.assets.open("bootstrap-aarch64.zip") },
            notificationStateProvider = { WorkstationNotificationGuard.inspect(appContext) },
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            activityBoard = activityBoard,
            activitySessionId = { activeChatSessionId() },
            workspaceRootProvider = { ensurePosixWorkspaceRoot() },
            orchestratorFactory = { callbacks ->
                val workspaceRoot = ensurePosixWorkspaceRoot()
                WorkstationAgentOrchestrator(
                    workspaceRoot = workspaceRoot,
                    policyGate = WorkstationPolicyGate(workspaceRoot, monotonicNanos = clock::monotonicNanos),
                    snapshotManager = workstationSnapshotManager,
                    llmClientProvider = { workstationLlmClient },
                    gatewayProvider = { terminalGateway },
                    shellEnvProvider = { controllerRef.resolveShellProgramAndEnv() },
                    ioExecutor = executors.agent,
                    batchExecutor = executors.batch,
                    subagentExecutor = executors.subagent,
                    emergencyStopBus = EmergencyStopBus.GLOBAL,
                    callbacks = callbacks,
                    monotonicNanos = clock::monotonicNanos,
                    activityBoard = activityBoard,
                    webTools = webToolsProvider(),
                    skillPrefixProvider = {
                        val snap = workstationSkillBridge.currentFrozenSnapshot()
                            ?: workstationSkillBridge.startSessionPrefix()
                        snap.renderedPrefix
                    },
                    autonomyLevelProvider = effectiveAutonomyLevel,
                    streamSessionActiveProvider = { sessionId ->
                        sessionId == null ||
                            (activeChatSessionId() == sessionId && !isActivityDestroyed())
                    },
                    lessonContextProvider = { projectDir, goal -> lessonContext(projectDir, goal) },
                    onLessonObservation = onLessonObservation,
                    compactedSegmentStore = compactedSegmentStore,
                    hookRegistry = agentHookRegistry,
                )
            },
            skillBridge = workstationSkillBridge,
            externalAgentCallbacks = object : WorkstationOrchestratorCallbacks {
                override fun onStateChanged(state: AgentRunState, chatItems: List<WorkstationChatItem>) {
                    val runId = when (state) {
                        is AgentRunState.Planning -> state.runId
                        is AgentRunState.Running -> state.runId.takeIf { state.round == 0 }
                        else -> null
                    } ?: return
                    submittingWorkstation.get()?.let { chatWorkstationRun = runId to it }
                }

                override fun onRunningProgress(
                    runId: String,
                    round: Int,
                    maxRounds: Int,
                    activeTool: String,
                    totalTokens: Long,
                ) {
                    EmergencyStopForegroundService.publishWorkstationProgress(
                        context = appContext,
                        active = true,
                        label = "第 $round/$maxRounds 轮 · $activeTool (${totalTokens} tok)",
                    )
                }

                override fun onLeavingRunningState(reason: String) {
                    clearTransientAssistantStreams("ws-stream-")
                    EmergencyStopForegroundService.publishWorkstationProgress(
                        context = appContext,
                        active = false,
                        label = null,
                    )
                }

                override fun onStreamingProgress(
                    runId: String,
                    chatSessionId: String?,
                    effectiveEffort: ReasoningEffort,
                    reasoningSnapshot: String,
                    textSnapshot: String,
                ) {
                    val sessionId = chatSessionId ?: return
                    if (activeChatSessionId() != sessionId || isActivityDestroyed()) return
                    val visible = listOf(reasoningSnapshot, textSnapshot).filter { it.isNotBlank() }
                    if (visible.isEmpty()) return
                    val content = buildString {
                        append("思考强度 ").append(effectiveEffort.displayLabel)
                        visible.forEach { snapshot ->
                            append("\n").append(snapshot.take(420))
                        }
                    }
                    updateAssistantStream("ws-stream-$runId", sessionId, content)
                }

                override fun onL2ApprovalNeeded(runId: String, pending: PendingL2Request) {
                    WorkstationNotificationPublisher.publishL2ApprovalNeeded(appContext, runId, pending)
                }

                override fun onExecutionTrace(chatSessionId: String?, event: ExecutionTraceEvent) {
                    publishExecutionTrace(chatSessionId, event)
                }

                override fun onPlanStateChanged(
                    runId: String,
                    chatSessionId: String?,
                    payload: WorkstationPlanCardPayload,
                ) {
                    val targetSession = chatSessionId ?: activeChatSessionId() ?: return
                    payload.plan?.projectDir?.takeIf(String::isNotBlank)?.let { dir ->
                        sessionActiveProjects[targetSession] = dir
                    }
                    val title = payload.plan?.title ?: "项目计划"
                    val summaryLine = "$title · ${payload.phase.label} · ${payload.displayStatus()}"
                    val run = chatWorkstationRun
                    val requestMatches = run?.first == runId && run.second.sessionId == targetSession
                    val reviewPending = controllerRef.state().agentState is AgentRunState.PendingFinalReview
                    runChatIo {
                        runCatching {
                            // A queued running projection may outlive its execution.
                            if (!payload.phase.executionFinished &&
                                liveExecutionTrace(targetSession, ExecutionTraceEngine.WORKSTATION, runId)
                                    .lastOrNull()?.kind == ExecutionTraceKind.DONE
                            ) return@runCatching
                            val timelinePayload = payload.withRetryAvailability(
                                requestMatches = requestMatches,
                                reviewPending = reviewPending,
                                hasSnapshot = payload.phase == PlanCardPhase.FAILED && requestMatches && !reviewPending &&
                                    workstationSnapshotManager.hasSnapshot(runId),
                            )
                            chatHistory().upsertMessage(
                                sessionId = targetSession,
                                role = ChatRole.ASSISTANT,
                                kind = ChatMessageKind.WORKSTATION_PLAN_CARD,
                                content = summaryLine,
                                cardJson = timelinePayload.encode(),
                                messageId = "ws_plan_$runId",
                            )
                            notifyTimelineChanged(targetSession)
                        }.onFailure { error ->
                            Log.w("V2Workstation", "Could not update the plan card (${error.javaClass.simpleName})")
                        }
                    }
                }

                override fun onChatL2ApprovalChanged(
                    runId: String,
                    chatSessionId: String?,
                    payload: WorkstationChatL2CardPayload,
                ) {
                    val targetSession = if (payload.resolution == null) {
                        val session = chatSessionId ?: activeChatSessionId() ?: return
                        workstationL2ChatSessions[payload.approvalId] = session
                        session
                    } else {
                        workstationL2ChatSessions.remove(payload.approvalId) ?: chatSessionId ?: return
                    }
                    runChatIo {
                        runCatching {
                            chatHistory().upsertMessage(
                                sessionId = targetSession,
                                role = ChatRole.SYSTEM,
                                kind = ChatMessageKind.L2_APPROVAL_CARD,
                                content = "工程审批：${payload.summary}",
                                cardJson = payload.encode(),
                                messageId = "ws_l2_${payload.approvalId}",
                            )
                            notifyTimelineChanged(targetSession)
                        }.onFailure { error ->
                            Log.w("V2Workstation", "Could not update the approval card (${error.javaClass.simpleName})")
                        }
                    }
                }

                override fun onChatDeliveryReady(
                    runId: String,
                    chatSessionId: String?,
                    payload: WorkstationDeliveryCardPayload,
                ) {
                    val targetSession = chatSessionId ?: activeChatSessionId() ?: return
                    payload.projectDir?.takeIf(String::isNotBlank)?.let { dir ->
                        sessionActiveProjects[targetSession] = dir
                    }
                    runChatIo {
                        runCatching {
                            chatHistory().upsertMessage(
                                sessionId = targetSession,
                                role = ChatRole.ASSISTANT,
                                kind = ChatMessageKind.WORKSTATION_DELIVERY_CARD,
                                content = TimelineFailureCopy.deliverySummary(payload.summary),
                                cardJson = payload.encode(),
                                messageId = "ws_delivery_$runId",
                            )
                            notifyTimelineChanged(targetSession)
                        }
                    }
                }

                override fun onFinalReviewReady(
                    runId: String,
                    summary: String,
                    fileCount: Int,
                    elapsedMs: Long,
                    isFailure: Boolean,
                ) {
                    WorkstationNotificationPublisher.publishFinalReviewReady(
                        context = appContext,
                        runId = runId,
                        summary = summary,
                        fileCount = fileCount,
                        elapsedMs = elapsedMs,
                        isFailure = isFailure,
                    )
                }

                override fun onAuditEvent(eventTag: String, detail: String) {
                    runIo {
                        runCatching {
                            val nowMs = System.currentTimeMillis()
                            auditProvider().append(
                                record = AuditLogStore.Record(
                                    sessionId = "workstation-$nowMs",
                                    step = 1,
                                    timestampMs = nowMs,
                                    packageName = appContext.packageName,
                                    rawBytes = 0,
                                    dehydratedBytes = 0,
                                    gate1Status = eventTag,
                                    gate1Ms = 0L,
                                    slowBrainCalled = true,
                                    detail = detail.take(200),
                                    actionSummary = "$eventTag · ${detail.take(80)}",
                                ),
                                sessionStatus = "COMPLETED",
                                actionExecuted = true,
                                summary = eventTag,
                                updatedAtMs = nowMs,
                            )
                        }
                    }
                }
            },
        )
        controllerRef
    }

    internal fun agentHookRegistryForTesting(): AgentHookRegistry = agentHookRegistry

    val workstationController: WorkstationController by workstationControllerLazy

    fun isWorkstationControllerInitialized(): Boolean = workstationControllerLazy.isInitialized()

    fun terminalGatewayIfInitialized(): NativeTerminalEngineGateway? =
        if (terminalGatewayInitialized.get()) terminalGateway else null

    fun shutdownForAppExitIfInitialized() {
        if (isWorkstationControllerInitialized()) workstationController.shutdownForAppExit()
    }
}
