package org.mobileagent.v2.app


import org.mobileagent.v2.app.MarsLocalizedCopy.Line
import java.util.Locale

import org.mobileagent.v2.app.model.TaskTokenLedger
import org.mobileagent.v2.app.CrossModuleActivityBoard.Module.MODE1_GUI
import org.mobileagent.v2.app.CrossModuleActivityBoard.Status
import org.mobileagent.v2.app.fastbrain.PurchasePreparation
import org.mobileagent.v2.app.order.OrderAction
import org.mobileagent.v2.app.order.OrderSession
import org.mobileagent.v2.app.order.OrderState
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.app.progress.traceActionLabel
import org.mobileagent.v2.app.progress.traceTerminalLabel
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceArchive
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceBuffer
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEngine
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEvent
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceKind
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceStatus
import org.mobileagent.v2.app.ui.timeline.TraceLabel
import org.mobileagent.v2.app.progress.TaskProgressTracker
import org.mobileagent.v2.app.progress.TaskProgressTracker.Phase
import org.mobileagent.v2.app.voice.VoicePromptPolicy
import org.mobileagent.v2.app.voice.VoicePromptPolicy.Kind
import org.mobileagent.v2.kernel.StrictJsonCodec

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.util.Log
import android.view.WindowManager
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.mobileagent.v2.app.agent.ScreenDecisionInteraction
import org.mobileagent.v2.app.agent.SubagentAwait
import org.mobileagent.v2.app.agent.contracts.SubagentOutcome
import org.mobileagent.v2.app.agent.contracts.SubagentSpec
import org.mobileagent.v2.app.agent.contracts.SubagentState
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.screen.AndroidScreenCaptureBridge
import org.mobileagent.v2.app.screen.ScreenshotOutcome
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.timeline.TaskCardPhase
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper
import org.mobileagent.v2.app.fastbrain.SlowBrainHandoffRequest
import org.mobileagent.v2.app.memory.LessonObservation
import org.mobileagent.v2.app.memory.LessonScope
import org.mobileagent.v2.app.memory.LessonSource
import org.mobileagent.v2.app.funnel.AdaptiveDualBrainRouter
import org.mobileagent.v2.app.funnel.DualBrainSessionState
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.PolicyEngine
import org.mobileagent.v2.kernel.SessionState
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.WindowSecurityState
import org.mobileagent.v2.spi.feedback.FeedbackEvent

internal class Mode1RunController(
    activity: MainActivity,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val elapsedClock: Clock,
    taskPanels: TaskPanels,
    showSandboxPage: () -> Unit,
    isForeground: () -> Boolean,
    refreshEmergencyStatus: () -> Unit,
    refreshAuditIfVisible: () -> Unit,
    private val transientDriftDelayMs: Long = 650L,
) {
    private val activityRef = WeakReference(activity)
    // TaskRuntime.appContext is private and TaskRuntime.kt is frozen, so retain only the
    // process-scoped application context here rather than any Activity or View context.
    private val appContext: Context = activity.applicationContext
    private val ownPackageName: String = appContext.packageName
    private val packageVersionCodeCache = ConcurrentHashMap<String, Long>()
    private val taskPanelsRef = WeakReference(taskPanels)
    @Volatile private var showSandboxPageCallback: (() -> Unit)? = showSandboxPage
    @Volatile private var isForegroundCallback: (() -> Boolean)? = isForeground
    @Volatile private var refreshEmergencyStatusCallback: (() -> Unit)? = refreshEmergencyStatus
    @Volatile private var refreshAuditIfVisibleCallback: (() -> Unit)? = refreshAuditIfVisible
    @Volatile private var renderedInterventionRef: Mode1InterventionPrompt? = null
    @Volatile private var renderedInterventionCheckoutAck: Boolean = false
    private val emergencyStopBus = EmergencyStopBus.GLOBAL
    private val mode1 get() = runtime.mode1
    private val voiceOrchestrator get() = runtime.voiceOrchestrator
    var taskScreenOn = false
        private set

    private fun clearHostCallbacksIfDetached() {
        val owned = activityRef.get()
        val active = mode1.activity
        if (owned == null || owned.isDestroyed || (active != null && active !== owned)) {
            showSandboxPageCallback = null
            isForegroundCallback = null
            refreshEmergencyStatusCallback = null
            refreshAuditIfVisibleCallback = null
        }
    }

    private fun currentUiActivityOrNull(): MainActivity? {
        clearHostCallbacksIfDetached()
        return Mode1UiHostPolicy.resolveCurrent(mode1.activity, activityRef.get()) { it.isDestroyed }
    }

    private fun ownedUiActivityOrNull(): MainActivity? {
        clearHostCallbacksIfDetached()
        return Mode1UiHostPolicy.liveOwnedHost(mode1.activity, activityRef.get()) { it.isDestroyed }
    }

    private fun currentRunControllerOrNull(): Mode1RunController? {
        val ui = currentUiActivityOrNull() ?: return null
        return runCatching { ui.mode1RunController }.getOrNull()
    }

    private fun currentTaskPanelsOrNull(): TaskPanels? =
        currentRunControllerOrNull()?.taskPanelsRef?.get()

    private fun currentSandboxPanelOrNull(): SandboxPanelSection? =
        currentUiActivityOrNull()?.let { ui -> runCatching { ui.sandboxSection }.getOrNull() }

    private fun isForegroundSafely(): Boolean {
        val ui = currentUiActivityOrNull() ?: return false
        val controller = runCatching { ui.mode1RunController }.getOrNull()
        if (controller != null && controller !== this) return controller.isForegroundSafely()
        if (ui !== activityRef.get()) return false
        return isForegroundCallback?.invoke() ?: false
    }

    /** Package-scoped app version code cached for micro world model isolation; never throws. */
    private fun appVersionCodeOf(packageName: String): Long {
        if (packageName.isBlank()) return 0L
        return packageVersionCodeCache.getOrPut(packageName) {
            runCatching {
                appContext.packageManager.getPackageInfo(packageName, 0).longVersionCode
            }.getOrDefault(0L)
        }
    }

    private fun showSandboxPageSafely() {
        if (ownedUiActivityOrNull() == null) return
        val controller = currentRunControllerOrNull()
        if (controller != null && controller !== this) {
            controller.showSandboxPageSafely()
            return
        }
        showSandboxPageCallback?.invoke()
    }

    fun refreshEmergencyStatus() {
        val ui = currentUiActivityOrNull() ?: return
        val controller = runCatching { ui.mode1RunController }.getOrNull()
        if (controller != null && controller !== this) {
            controller.refreshEmergencyStatus()
            return
        }
        if (ui !== activityRef.get()) return
        refreshEmergencyStatusCallback?.invoke()
    }

    private fun refreshAuditIfVisibleSafely() {
        val ui = currentUiActivityOrNull() ?: return
        val controller = runCatching { ui.mode1RunController }.getOrNull()
        if (controller != null && controller !== this) {
            controller.refreshAuditIfVisibleSafely()
            return
        }
        if (ui !== activityRef.get()) return
        refreshAuditIfVisibleCallback?.invoke()
    }

    fun startTaskWorker(
        settings: EncryptedConfigStore.CloudSettings,
        brain: SlowBrainBackend?,
        goal: String,
        sandbox: Boolean,
        preStartBanner: String?,
        isFastBrainHandoff: Boolean,
        fromVoice: Boolean,
        canStart: () -> Boolean,
        handoffRequest: SlowBrainHandoffRequest?,
        slowBrainTimeoutNanos: Long,
        lease: GuiExecutionLease.Token,
        taskGeneration: Any,
        service: Mode1AccessibilityService,
        receipt: Mode1LaunchReceipt?,
        showStatus: (String) -> Unit,
    ) {
        runtime.cancelTeachingForTask()
        val observer = service.screenObserver
        val taskId = lease.sessionId
        val activitySessionId = handoffRequest?.chatSessionId ?: runtime.activeChatSessionId
        val activityTitle = handoffRequest?.originalGoal ?: goal
        val teachingRecall = if (!sandbox && brain is HttpsCloudSlowBrain) runtime.guiTeachingRecall(activityTitle) else null
        val trace = if (brain != null && !sandbox) ExecutionTraceBuffer(taskId, ExecutionTraceEngine.MODE1) else null
        val traceStart = elapsedClock.monotonicNanos()
        fun elapsedSince(start: Long) = ((elapsedClock.monotonicNanos() - start) / 1_000_000).coerceAtLeast(0)
        fun emitTrace(
            kind: ExecutionTraceKind,
            status: ExecutionTraceStatus,
            label: TraceLabel,
            detail: String? = null,
            elapsedMs: Long? = null,
            terminal: Boolean = false,
        ) {
            trace?.record(kind, status, label, detail, elapsedMs, terminal = terminal) {
                runtime.publishExecutionTrace(activitySessionId, it)
            }
        }
        fun traceFinish(phase: TaskCardPhase, steps: Int) {
            emitTrace(
                ExecutionTraceKind.DONE,
                if (phase == TaskCardPhase.COMPLETED) ExecutionTraceStatus.OK else ExecutionTraceStatus.BLOCKED,
                phase.traceTerminalLabel(), "$steps 步", elapsedSince(traceStart), terminal = true,
            )
        }
        fun observe(label: TraceLabel, capture: () -> Mode1Capture): Mode1Capture {
            val start = elapsedClock.monotonicNanos()
            return capture().also {
                emitTrace(ExecutionTraceKind.OBSERVE, ExecutionTraceStatus.OK, label,
                    "${it.surface.nodes.size} 个节点", elapsedSince(start))
            }
        }
        fun traceApproval(start: Long, accepted: Boolean) {
            emitTrace(
                ExecutionTraceKind.WAIT,
                if (accepted) ExecutionTraceStatus.OK else ExecutionTraceStatus.BLOCKED,
                if (accepted) TraceLabel.APPROVED else TraceLabel.NOT_APPROVED,
                elapsedMs = elapsedSince(start),
            )
        }
        fun recordActivity(status: Status, summary: String) {
            runtime.activityBoard.record(MODE1_GUI, status, activityTitle, summary, activitySessionId, taskId)
        }
        val purchase = !sandbox && handoffRequest?.readOnlyL1 != true &&
            (PurchasePreparation.matches(handoffRequest?.originalGoal ?: goal) || PurchasePreparation.matches(goal))
        val meituanSearch = if (!sandbox && brain != null && !purchase) {
            MeituanSearchVerification.forGoal(activityTitle)
        } else null
        EmergencyStopCapsule.setOrderStatus(null, null)
        val progressTracker = TaskProgressTracker(
            if (purchase) TaskProgressTracker.Template.FOOD_ORDER else TaskProgressTracker.Template.DEVICE_CONTROL,
            nowMillis = { elapsedClock.monotonicNanos() / 1_000_000L },
        )
        val milestoneTick = AtomicReference<(() -> Unit)?>(null)
        val progressUpdates = object : Runnable {
            override fun run() {
                if (mode1.runLease !== lease || emergencyStopBus.isKilled()) return
                currentUiActivityOrNull()?.timelineSection?.updateMode1Progress(taskId, progressTracker.snapshot())
                service.refreshTaskOverlay()
                milestoneTick.get()?.invoke()
                mainHandler.postDelayed(this, 1_000L)
            }
        }
        val guard = runtime.budgetGuard(settings)
        val tokenLedger = TaskTokenLedger()
        val baseActuator = object : InputActuator {
            override fun execute(proposal: ActionProposal): ActionExecutionResult {
                val panel = currentSandboxPanelOrNull()
                if (panel != null) {
                    return panel.taskActuator(service, taskGeneration).execute(proposal)
                }
                if (sandbox) {
                    return ActionExecutionResult(executed = false, detail = "SANDBOX_HOST_UNAVAILABLE")
                }
                return service.inputActuator.execute(proposal, taskGeneration)
            }
        }
        val signedOrderActionIds = ConcurrentHashMap.newKeySet<String>()
        val orderAuthorizationPolicy = runtime.orderAuthorizationPolicy
        var runAdapter: Mode1RunAdapter? = null
        val billingRefusal = AtomicReference<DeceptiveBillingGuard.Risk?>(null)
        val bridgedTargetDrift = AtomicBoolean(false)
        val uiStateDiffTracker = if (brain != null && !sandbox) UiStateDiffTracker(requireExecutionConfirmation = true) else null
        val guardedActuator = object : InputActuator {
            override fun execute(proposal: ActionProposal): ActionExecutionResult {
                if (purchase) {
                    val protectedOrderAction = when (proposal.actionKind) {
                        ActionKind.PAY -> OrderAction.CONFIRM_PAYMENT
                        ActionKind.SUBMIT -> OrderAction.SUBMIT_ORDER
                        else -> null
                    }
                    if (protectedOrderAction != null && !orderAuthorizationPolicy.permitsAfterHumanApproval(
                            protectedOrderAction,
                            signedOrderActionIds.remove(proposal.actionId),
                        )
                    ) {
                        return ActionExecutionResult(executed = false, detail = "ORDER_APPROVAL_REQUIRED")
                    }
                }
                val start = elapsedClock.monotonicNanos()
                val inputPackage = if (meituanSearch != null && proposal.actionKind == ActionKind.TYPE_TEXT) {
                    observer.latestTargets?.surface?.packageName
                } else null
                bridgedTargetDrift.set(false)
                val executeBase = {
                    baseActuator.execute(proposal).also {
                        if (service.inputActuator.consumeTransientTargetDrift()) bridgedTargetDrift.set(true)
                    }
                }
                return (runAdapter?.execute(proposal, executeBase) ?: executeBase()).also {
                    val actionLabel = proposal.actionKind.traceActionLabel()
                    emitTrace(
                        ExecutionTraceKind.ACTION,
                        if (it.executed) ExecutionTraceStatus.OK else ExecutionTraceStatus.BLOCKED,
                        actionLabel, if (actionLabel == TraceLabel.INPUT) "len=${proposal.text?.length ?: 0}" else null,
                        elapsedSince(start),
                    )
                    billingRefusal.set(DeceptiveBillingGuard.blockedRisk(it.detail))
                    if (it.executed) {
                        uiStateDiffTracker?.noteActionExecuted()
                        if (inputPackage != null) meituanSearch?.noteInput(inputPackage, proposal.text)
                    }
                }
            }
        }
        val actuator = org.mobileagent.v2.app.tool.Mode1ActuatorToolBridge(
            org.mobileagent.v2.app.tool.ToolPipeline(org.mobileagent.v2.app.tool.ToolRegistry()),
            guardedActuator,
            emergencyStopBus,
        )
        val session = createSession(service, actuator)
        val budgetSnapshotListener: (BudgetAndUsageGuard.BudgetSnapshot) -> Unit = { snapshot ->
            mainHandler.post {
                if (mode1.runLease === lease) {
                    currentTaskPanelsOrNull()?.refreshBudget(settings, snapshot)
                }
            }
        }
        val worker = Thread({
            val interventionCoordinator = InterventionCoordinator(emergencyStopBus, taskGeneration)
            var result: TaskRunResult? = null
            var caughtException: Exception? = null
            var timedOutInterventionRequest: Mode1InterventionRequest? = null
            var activeSession = session
            var userPause: Mode1UserPause? = null
            var cancelledBeforeRun = false
            val disconnectObserved = AtomicBoolean(false)
            var recordScreenChoice: ((Mode1Capture?) -> Unit)? = null
            val sharedDualBrainState = if (brain != null && !sandbox) DualBrainSessionState(taskId, activityTitle) else null
            var latestDualBrainRouter: AdaptiveDualBrainRouter? = null
            var latestObservedSurface: ObservedSurface? = null
            runtime.voiceEstopController.onMode1ActiveChanged(true, OrderState.S0_SELECT_APP, taskId)
            val chatSessionId = handoffRequest?.chatSessionId.takeUnless { sandbox || brain == null }
            val taskLocale = runtime.interactionLocale(handoffRequest?.originalGoal ?: goal, chatSessionId)
            fun taskCopy(line: Line) = MarsLocalizedCopy.text(line, taskLocale)
            var steering: ActiveTaskSteering.Registration? = null
            try {
                runtime.awaitRecovered()
                if (!runtime.guiLease.isHeld(lease) || !canStart()) {
                    cancelledBeforeRun = true
                    return@Thread
                }
                requireMode1Accessibility(service)
                val targetGoal = handoffRequest?.originalGoal ?: goal
                observer.shoppingHomepageAdStripEnabled = !sandbox &&
                    (purchase ||
                        handoffRequest?.preLaunchedPackage in AccessibilityTreePruner.SHOPPING_DELIVERY_HOMEPAGE_PACKAGES ||
                        SHOPPING_SEARCH_GOAL_HINTS.containsMatchIn(targetGoal))
                steering = chatSessionId?.let {
                    runtime.activeTaskSteering.register(it, taskId) {
                        runtime.guiLease.isHeld(lease) && mode1.runningTask
                    }
                }
                if (!sandbox && brain != null) {
                    val stopVoiceSession = Runnable {
                        if (canStart() && voiceOrchestrator.currentUiState().isActive) {
                            voiceOrchestrator.stopSession("external_app_handoff")
                        }
                    }
                    if (fromVoice) {
                        // The tool executor submits the receipt before the handoff closes the session.
                        CompletableFuture.runAsync(stopVoiceSession, runtime::runAfterVoiceToolReceipt).get()
                    } else {
                        stopVoiceSession.run()
                    }
                }
                withTaskScreenOn({ enabled -> postTaskScreenOn(activeSession, enabled) }) {
                    val restoreResolver = if (brain == null) null else {
                        InstalledAppResolver.forContext(service, emergencyStopBus, taskGeneration)
                    }
                    val deviceEnvironmentProfile = restoreResolver?.let { resolver ->
                        runtime.fastBrainPrimitiveRouter.buildEnvironmentProfile(resolver.installedAppEntriesForPlanning())
                    }
                    val environmentSummary = deviceEnvironmentProfile?.summaryLine()
                    val handoff = handoffRequest?.copy(deviceEnvironmentSummary = environmentSummary)
                    val homePackages = runtime.launcherPackages()
                    val reportByVoice = brain != null && !sandbox && fromVoice
                    val workerThread = Thread.currentThread()
                    val tone = runCatching { runtime.soulDocument.configuration().tone }.getOrDefault(ControlTone.WARM)
                    val heartbeat = if (reportByVoice) {
                        TaskMilestoneHeartbeat(purchase, taskLocale, tone) {
                            elapsedClock.monotonicNanos() / 1_000_000L
                        }
                    } else null
                    val canReportByVoice = {
                        emergencyStopBus.dispatchGeneration() === taskGeneration && !voiceOrchestrator.isVoiceAudioActive()
                    }
                    val pauseStarted = AtomicLong(-1L)
                    val pause = if (brain != null && !sandbox) {
                        Mode1UserPause(taskId, ownPackageName, homePackages, handoff?.preLaunchedPackage) {
                            val state = userPause?.snapshot?.state
                            if (state == Mode1UserPause.State.PAUSED_BY_USER &&
                                pauseStarted.compareAndSet(-1L, elapsedClock.monotonicNanos())
                            ) emitTrace(ExecutionTraceKind.WAIT, ExecutionTraceStatus.RUNNING, TraceLabel.PAUSED)
                            if (state == Mode1UserPause.State.RUNNING) {
                                pauseStarted.getAndSet(-1L).takeIf { it != -1L }?.let {
                                    emitTrace(ExecutionTraceKind.WAIT, ExecutionTraceStatus.OK, TraceLabel.RESUMED,
                                        elapsedMs = elapsedSince(it))
                                }
                            }
                            if (state == Mode1UserPause.State.PAUSED_BY_USER || state == Mode1UserPause.State.RESTORING) {
                                progressTracker.pause(Phase.PAUSED_BY_USER)
                                if (heartbeat != null) runtime.stopTaskMilestone()
                            }
                            service.refreshTaskOverlay()
                            if (runtime.elderCare) mainHandler.post { currentUiActivityOrNull()?.refreshCareHandoff() }
                        }
                    } else null
                    userPause = pause
                    pause?.let(service::attachTaskPause)
                    val autonomyLevel = if (sandbox || runtime.elderCare || handoff?.readOnlyL1 == true) {
                        MarsAutonomyLevel.SUPERVISED
                    } else {
                        runCatching {
                            MarsControlPrefsStore.load(appContext).effectiveAutonomyLevel(elderCare = runtime.elderCare)
                        }.getOrDefault(MarsAutonomyLevel.SUPERVISED)
                    }
                    val gate1 = Gate1TaintScanner()
                    val humanHandoff = pause?.let { Mode1HumanHandoff(it, gate1, taskLocale, tone) }
                    val maxSteps = settings.taskStepLimit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val plannerProfile by lazy { runCatching { runtime.soulDocument.promptSummary() }.getOrDefault("") }
                    val policyEngine = PolicyEngine.forTaskTokenLimit(settings.perTaskTokenBudget.toLong())
                    var consumedSteps = 0
                    var executedActions = 0
                    val recentActions = ArrayDeque<String>()
                    var auditStep = 0
                    var segmentId = taskId
                    var resumed = false
                    val driftRetry = Mode1TransientDriftRetry(transientDriftDelayMs)
                    var driftRetryCapture: Mode1AccessibilityObserver.TargetSnapshot? = null
                    fun beginContinuation() {
                        resumed = true
                        progressTracker.resume()
                        heartbeat?.restartProgressWindow()
                        segmentId = UUID.randomUUID().toString()
                        activeSession = AntiDowngradeSessionController.mode1(observer, actuator)
                        mode1.activeSession = activeSession
                        emergencyStopBus.bindSession(activeSession)
                        postTaskScreenOn(activeSession, true)
                    }
                    var effectiveGoal = goal
                    if (!sandbox && brain != null && autonomyLevel != MarsAutonomyLevel.SUPERVISED) {
                        effectiveGoal = MarsAutonomyResolver.applyGuiAutonomyToGoal(
                            goal = effectiveGoal,
                            level = autonomyLevel,
                            isPurchase = purchase,
                        )
                        val bannerNote = when (autonomyLevel) {
                            MarsAutonomyLevel.AUTO -> "⚡ 自主自动模式执行中（支付与验证码仍由您把关）"
                            MarsAutonomyLevel.FULL_ACCESS -> "⚠ 全权限实验模式执行中（随时可点急停）"
                            MarsAutonomyLevel.SUPERVISED -> null
                        }
                        bannerNote?.let {
                            recordActivity(Status.RUNNING, it)
                            mainHandler.post {
                                if (mode1.activeSession === session) {
                                    currentTaskPanelsOrNull()?.showEvent(it)
                                }
                            }
                        }
                    }
                    val visualExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                        Thread(r, "mode1-visual-fallback").apply { isDaemon = true }
                    }
                    try {
                    while (result == null) {
                        billingRefusal.set(null)
                        val session = activeSession
                        val gate2 = Gate2ActionVerifier(elapsedClock)
                        val stallPlanner = Mode1StallPlanner()
                        val adapter = Mode1RunAdapter(service, pause, gate2, handoff?.readOnlyL1 == true, stallPlanner, humanHandoff)
                        runAdapter = adapter
                        val taskActive = {
                            val connected = service.isBound
                            if (!connected) disconnectObserved.set(true)
                            connected && emergencyStopBus.dispatchGeneration() === taskGeneration &&
                                !Thread.currentThread().isInterrupted && runtime.guiLease.isHeld(lease) &&
                                mode1.activeSession === session && session.state != SessionState.HALTED_USER_KILL
                        }
                        val milestoneAllowed = AtomicBoolean(true)
                        val canSpeakMilestone = {
                            reportByVoice && canReportByVoice() && milestoneAllowed.get() && taskActive() &&
                                !workerThread.isInterrupted && session.state == SessionState.RUNNING && adapter.canRun() &&
                                pause?.snapshot?.delegated != true && progressTracker.snapshot().phase == Phase.RUNNING &&
                                runtime.canSpeakTaskMilestone()
                        }
                        fun speakMilestone(line: String?) {
                            if (line != null) runtime.speakTaskProgress(Kind.MILESTONE, line, locale = taskLocale, canSpeak = canSpeakMilestone)
                        }
                        fun suspendMilestones() {
                            if (heartbeat == null) return
                            milestoneAllowed.set(false)
                            heartbeat.restartProgressWindow()
                            runtime.stopTaskMilestone()
                        }
                        milestoneTick.set(heartbeat?.let { { speakMilestone(it.onTick(canSpeakMilestone)) } })
                        var thinkStarted: Long? = null
                        val routedEffort = AtomicReference<ReasoningEffort?>(null)
                        val lastReasoningStatus = AtomicReference<String?>(null)
                        val reasoningRelay = SanitizedStreamRelay(maxVisibleChars = 320) { snapshot ->
                            val effortLabel = routedEffort.get()?.displayLabel ?: settings.reasoningEffort.displayLabel
                            val line = "思考中（$effortLabel） · $snapshot"
                            mainHandler.post {
                                if (mode1.activeSession === session) {
                                    currentTaskPanelsOrNull()?.showEvent(line)
                                }
                            }
                        }
                        var firstCapture = !resumed
                        var latestCapture: Mode1Capture? = null
                        var lastSurfaceChange: Mode1SurfaceChange? = null
                        var pendingSurfaceSettle: Mode1SurfaceChange? = null
                        var navigationSettleStep = -1
                        var surfaceSettleTimeoutReceipt: String? = null
                        var deferredRefusal: Mode1TaskEvent.Halted? = null
                        var approvalTargetPackage: String? = null
                        val appResolver = if (brain == null) null else {
                            InstalledAppResolver.forContext(service, emergencyStopBus, taskGeneration, adapter::navigate)
                        }
                        val visualCaptureSession = Mode1VisualCaptureSession(
                            nowMs = { elapsedClock.monotonicNanos() / 1_000_000L },
                        )
                        val captureVisualForTrigger: (Mode1VisualFallbackPolicy.Trigger) -> org.mobileagent.v2.app.screen.ScreenshotOutcome =
                            { trigger ->
                                val isLeanAlwaysOn = trigger == Mode1VisualFallbackPolicy.Trigger.ALWAYS_ON
                                AndroidScreenCaptureBridge.captureSilentScreenshot(
                                    service = service,
                                    executor = visualExecutor,
                                    maxLongEdgePx = if (isLeanAlwaysOn) 640 else 768,
                                    jpegQuality = if (isLeanAlwaysOn) 58 else 65,
                                    timeoutMs = 1_200L,
                                )
                            }
                        val guardedBrain = (brain as? HttpsCloudSlowBrain)?.withTaskSession(
                            sessionId = taskId,
                            emergencyStopBus = emergencyStopBus,
                            onFirstStreamDelta = { EmergencyStopCapsule.setOrderStatus(null, "模型生成中") },
                            onReasoningDelta = reasoningRelay::onDelta,
                            localTeachingContext = teachingRecall?.let { recall ->
                                { surface -> if (adapter.canRun()) recall.fieldFor(surface) else null }
                            },
                            visualFallbackAttachment = if (!sandbox) {
                                { surface, prompt ->
                                    if (!adapter.canRun() || emergencyStopBus.isKilled() || Mode1AccessibilityService.current !== service) {
                                        null
                                    } else {
                                        val trigger = Mode1VisualFallbackPolicy.evaluate(
                                            surface = surface,
                                            prompt = prompt,
                                            ownPackageName = ownPackageName,
                                            mode = Mode1VisualFallbackPolicy.Mode.ALWAYS_ON,
                                        )
                                        if (trigger == Mode1VisualFallbackPolicy.Trigger.NONE) {
                                            visualCaptureSession.clearCache()
                                            null
                                        } else {
                                            val targetEdge = if (trigger == Mode1VisualFallbackPolicy.Trigger.ALWAYS_ON) 640 else 768
                                            val outcome = visualCaptureSession.awaitOrCapture(
                                                surfaceFingerprint = surface.surfaceFingerprint,
                                                maxWaitMs = 1_250L,
                                                maxLongEdgePx = targetEdge,
                                            ) {
                                                captureVisualForTrigger(trigger)
                                            }
                                            if (outcome.status == "captured" || outcome.status == "reused") {
                                                runCatching {
                                                    Log.i(
                                                        "V2Mode1Task",
                                                        "event=MODE1_VISUAL_FALLBACK trigger=$trigger captured=true mode=${outcome.status} edge=${outcome.maxLongEdgePx} jpegBytes=${outcome.jpegBytes}",
                                                    )
                                                }
                                            } else {
                                                runCatching {
                                                    Log.i(
                                                        "V2Mode1Task",
                                                        "event=MODE1_VISUAL_FALLBACK trigger=$trigger status=${outcome.status}",
                                                    )
                                                }
                                            }
                                            outcome.image
                                        }
                                    }
                                }
                            } else null,
                        )?.withCanRetryAfterUsage(usageListener = { usage ->
                            val total = tokenLedger.add(usage)
                            emitTrace(ExecutionTraceKind.THINK, ExecutionTraceStatus.OK, TraceLabel.USAGE, "${total.totalTokens} tokens")
                            val liveStep = maxOf(adapter.currentStep, userPause?.snapshot?.step ?: 0)
                            if (liveStep > mode1.currentStep) mode1.currentStep = liveStep
                            mainHandler.post {
                                if (mode1.activeSession === session) {
                                    currentUiActivityOrNull()?.timelineSection?.updateLiveTaskUsage(total, liveStep)
                                }
                            }
                        }, stopped = { !adapter.canRun() }) { firstUsage ->
                            val snap = guard.snapshot(taskId)
                            val firstTotal = firstUsage.totalTokens ?: 0L
                            !snap.taskOverflowed && !snap.dailyOverflowed &&
                                firstTotal < settings.perTaskTokenBudget.toLong() - snap.taskTokens &&
                                firstTotal < settings.dailyTokenLimit - snap.dailyTokens &&
                                snap.taskSteps < settings.taskStepLimit &&
                                snap.dailySteps < settings.dailyStepLimit
                        } ?: brain
                        val dualBrainRouter = if (guardedBrain != null && sharedDualBrainState != null) {
                            AdaptiveDualBrainRouter(
                                sessionId = taskId,
                                taskGoal = activityTitle,
                                slowBrainL3 = guardedBrain,
                                pathwayStore = runtime.semanticPathwayStore,
                                distiller = runtime.casExperienceDistiller,
                                modeProvider = runtime::pathwayExecutionMode,
                                l2BackendProvider = {
                                    runtime.resolveL2OrchestratorBackend(
                                        settings = settings,
                                        emergencyKilled = { !adapter.canRun() || emergencyStopBus.isKilled() },
                                        onUsageSnapshot = { usage ->
                                            val total = tokenLedger.add(usage)
                                            emitTrace(ExecutionTraceKind.THINK, ExecutionTraceStatus.OK, TraceLabel.USAGE,
                                                "${total.totalTokens} tokens")
                                            val liveStep = maxOf(adapter.currentStep, userPause?.snapshot?.step ?: 0)
                                            mainHandler.post {
                                                if (mode1.activeSession === session) {
                                                    currentUiActivityOrNull()?.timelineSection?.updateLiveTaskUsage(total, liveStep)
                                                }
                                            }
                                        },
                                    )
                                },
                                toolRegistry = runtime.fastBrainToolRegistry,
                                emergencyKilled = { !adapter.canRun() || emergencyStopBus.isKilled() },
                                onProgress = { msg ->
                                    mainHandler.post {
                                        if (mode1.activeSession === session) {
                                            currentTaskPanelsOrNull()?.showEvent(msg)
                                        }
                                    }
                                },
                                sharedState = sharedDualBrainState,
                                purchasePreparation = purchase,
                                onShoppingMilestone = { line ->
                                    runtime.speakTaskProgress(
                                        Kind.MILESTONE,
                                        line,
                                        locale = taskLocale,
                                        preformatted = true,
                                        immediateLocal = true,
                                    ) {
                                        taskActive() && runtime.canSpeakTaskMilestone()
                                    }
                                },
                                worldModel = runtime.microWorldModel,
                                appVersionProvider = ::appVersionCodeOf,
                                onTierDecision = { detail ->
                                    runCatching { Log.i("V2Mode1Task", "event=DUAL_BRAIN_DECISION $detail") }
                                },
                            ).also { latestDualBrainRouter = it }
                        } else null
                        val foregroundWindows = ForegroundWindowCoordinator(
                            bindings = ForegroundWindowBindings(
                                emergencyStopBus = emergencyStopBus,
                                taskGeneration = taskGeneration,
                                postToMain = { mainHandler.post(it) },
                                activityIsCurrentAndForeground = {
                                    ownedUiActivityOrNull() != null && isForegroundSafely()
                                },
                                moveTaskToBack = {
                                    ownedUiActivityOrNull()?.let { ui ->
                                        runCatching { ui.moveTaskToBack(true) }.getOrDefault(false)
                                    } ?: false
                                },
                                canPerformHomeFallback = { Mode1AccessibilityService.current === service },
                                performHome = { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) },
                                requireAccessibility = { requireMode1Accessibility(service) },
                                isAccessibilityConnected = { Mode1AccessibilityService.current === service },
                                observeCapture = service.screenObserver::observeCapture,
                                observeStartCapture = { allowTopApplicationFallback, preferredPackage ->
                                    service.screenObserver.observeStartCapture(allowTopApplicationFallback, preferredPackage)
                                },
                                isSandboxTargetReady = { capture ->
                                    capture.surface.packageName == ownPackageName &&
                                        Mode1SandboxPolicy.sandboxTarget(capture.surface) != null
                                },
                            ),
                            nowNanos = elapsedClock::monotonicNanos,
                            onFirstCaptureException = {
                                Log.w("V2Mode1Task", "Initial accessibility capture attempt failed", it)
                            },
                            onStartFailure = MarsDiagLog::mode1InitialCaptureFailure,
                        )
                        fun windowCapture(capture: Mode1Capture): Mode1WindowCapture {
                            val targets = observer.latestTargets?.takeIf {
                                it.surface.captureId == capture.surface.captureId
                            }
                            return Mode1WindowCapture(capture, targets?.windowId)
                        }
                        fun awaitStableCapture(
                            reference: ObservedSurface,
                            windowId: Int?,
                            initialSample: Mode1WindowCapture? = null,
                        ): Mode1Capture? =
                            Mode1SurfaceStabilizer.await(
                                referenceSurface = reference,
                                windowId = windowId,
                                read = {
                                    try {
                                        windowCapture(observer.observeCapture())
                                    } catch (error: IllegalStateException) {
                                        if (error.message != "No active accessibility window") throw error
                                        null
                                    }
                                },
                                nowMillis = { elapsedClock.monotonicNanos() / 1_000_000 },
                                checkRunning = {
                                    adapter.checkpoint()
                                    requireMode1Accessibility(service)
                                    if (!adapter.canRun() || !taskActive()) throw InterruptedException()
                                },
                                onSearchFocusSettled = {
                                    Log.i("V2Mode1Task", "event=SURFACE_SEARCH_FOCUS_STABLE")
                                },
                                initialSample = initialSample,
                            )
                        val captureProvider = SurfaceCaptureProvider {
                            adapter.checkpoint()
                            val wasFirstCapture = firstCapture
                            val settle = pendingSurfaceSettle
                            pendingSurfaceSettle = null
                            var sampledForStability = false
                            var capture = observe(TraceLabel.OBSERVED) {
                                if (firstCapture) {
                                    firstCapture = false
                                    if (!sandbox && handoffRequest?.preLaunchedPackage == null) {
                                        foregroundWindows.releaseForegroundForStart()
                                    }
                                    foregroundWindows.awaitStartSurface(sandbox, handoffRequest?.preLaunchedPackage)
                                } else if (interventionCoordinator.consumeAwaitWindowAfterResume()) {
                                    foregroundWindows.awaitStartSurface(sandbox, preferredPackage = null)
                                } else if (settle != null && driftRetryCapture == null) {
                                    sampledForStability = true
                                    awaitStableCapture(settle.plannedSurface, settle.plannedWindowId) ?: run {
                                        val receipt = settle.receipt(timedOut = true)
                                        surfaceSettleTimeoutReceipt = receipt
                                        throw Mode1TaskOrchestrator.Halt("SURFACE_CHANGED", receipt)
                                    }
                                } else {
                                    foregroundWindows.observeStepCapture(sandbox)
                                }
                            }
                            if (!sandbox && brain != null && !sampledForStability && driftRetryCapture == null &&
                                !adapter.hasPendingAction && navigationSettleStep != adapter.currentStep
                            ) {
                                val sample = windowCapture(capture)
                                if (Mode1SurfaceStabilizer.shouldSettleMeituanNavigation(
                                        previous = latestObservedSurface,
                                        current = sample,
                                        lastActionKind = adapter.lastDispatchedActionKind,
                                    )
                                ) {
                                    navigationSettleStep = adapter.currentStep
                                    sampledForStability = true
                                    val reference = latestObservedSurface?.takeIf {
                                        it.packageName == capture.surface.packageName
                                    } ?: capture.surface
                                    capture = observe(TraceLabel.RESAMPLED) {
                                        val settled = awaitStableCapture(reference, sample.windowId, initialSample = sample)
                                        Log.i("V2Mode1Task", "event=MEITUAN_NAVIGATION_RESAMPLE timed_out=${settled == null}")
                                        settled ?: foregroundWindows.observeStepCapture(sandbox)
                                    }
                                }
                            }
                            if (!sandbox && brain != null && !wasFirstCapture && driftRetryCapture == null &&
                                !sampledForStability &&
                                isTransientLoadingSkeleton(capture.surface, latestObservedSurface)
                            ) {
                                val initialCount = capture.surface.nodes.size
                                repeat(2) {
                                    if (!isTransientLoadingSkeleton(capture.surface, latestObservedSurface)) return@repeat
                                    for (slice in 0 until 8) {
                                        if (emergencyStopBus.isKilled() || !adapter.canRun() || !taskActive() ||
                                            Thread.currentThread().isInterrupted
                                        ) {
                                            break
                                        }
                                        try {
                                            Thread.sleep(50L)
                                        } catch (_: InterruptedException) {
                                            Thread.currentThread().interrupt()
                                            break
                                        }
                                    }
                                    adapter.checkpoint()
                                    if (!taskActive() || Mode1AccessibilityService.current !== service) return@repeat
                                    val settled = observe(TraceLabel.RESAMPLED, observer::observeCapture)
                                    capture = settled
                                    if (settled.surface.nodes.size > initialCount ||
                                        !isTransientLoadingSkeleton(settled.surface, latestObservedSurface)
                                    ) {
                                        return@repeat
                                    }
                                }
                            }
                            driftRetryCapture?.let { stale ->
                                driftRetryCapture = null
                                val fresh = observer.latestTargets?.takeIf { it.surface.captureId == capture.surface.captureId }
                                if (fresh?.windowId != stale.windowId ||
                                    capture.surface.packageName != stale.surface.packageName ||
                                    !service.inputActuator.isDriftWindowActive(stale)
                                ) throw Mode1TaskOrchestrator.Halt(ACTION_EXECUTION_REFUSED)
                            }
                            if (sandbox && capture.surface.packageName == ownPackageName &&
                                Mode1SandboxPolicy.sandboxTarget(capture.surface) == null
                            ) {
                                throw Mode1TaskOrchestrator.Halt("SANDBOX_TARGET_OUTSIDE_CAPTURE_SCOPE")
                            }
                            adapter.inspect(capture).also { inspected ->
                                latestCapture = inspected
                                val previous = latestObservedSurface
                                if (previous != null && previous.surfaceFingerprint != inspected.surface.surfaceFingerprint) {
                                    emitTrace(ExecutionTraceKind.DIFF, ExecutionTraceStatus.OK, TraceLabel.DIFF,
                                        "${inspected.surface.nodes.size} 个节点")
                                }
                                latestObservedSurface = inspected.surface
                                if (!sandbox && brain != null && !adapter.hasPendingAction &&
                                    adapter.canRun() && !emergencyStopBus.isKilled()
                                ) {
                                    val prefetchTrigger = Mode1VisualFallbackPolicy.evaluate(
                                        surface = inspected.surface,
                                        prompt = "",
                                        ownPackageName = ownPackageName,
                                        mode = Mode1VisualFallbackPolicy.Mode.ALWAYS_ON,
                                    )
                                    if (prefetchTrigger != Mode1VisualFallbackPolicy.Trigger.NONE) {
                                        val prefetchEdge = if (prefetchTrigger == Mode1VisualFallbackPolicy.Trigger.ALWAYS_ON) 640 else 768
                                        visualCaptureSession.prefetchAsync(
                                            surfaceFingerprint = inspected.surface.surfaceFingerprint,
                                            executor = visualExecutor,
                                            maxLongEdgePx = prefetchEdge,
                                        ) {
                                            captureVisualForTrigger(prefetchTrigger)
                                        }
                                    } else {
                                        visualCaptureSession.clearCache()
                                    }
                                }
                                if (inspected.surface.packageName != ownPackageName) {
                                    recordScreenChoice?.invoke(inspected)
                                    recordScreenChoice = null
                                }
                            }
                        }
                        val orchestrator = Mode1TaskOrchestrator(
                            captureProvider = captureProvider,
                            slowBrain = (dualBrainRouter ?: guardedBrain)
                                ?.let { runtime.lessonAwareBackend(it, org.mobileagent.v2.app.memory.LessonScope.GUI, activityTitle) }
                                ?.let { uiStateDiffTracker?.wrapBackend(it) ?: it }
                                ?.let(adapter::track),
                            budgetGuard = guard,
                            session = session,
                            ledger = runtime.ledger,
                            gate1 = gate1,
                            gate2 = gate2,
                            approval = L2ApprovalProvider { _, proposal, hash, _ ->
                                adapter.checkpoint()
                                if (handoff?.readOnlyL1 == true) {
                                    throw Mode1TaskOrchestrator.Halt("L1_APPROVAL_REQUIRED", "当前查询仅允许浏览")
                                }
                                val snapshot = checkNotNull(observer.latestTargets)
                                val surface = snapshot.surface
                                check(surface.captureId == proposal.captureId && surface.surfaceFingerprint == proposal.expectedSurfaceFingerprint)
                                DeceptiveBillingGuard.evaluate(surface, proposal, service.strictBillingPolicy)?.let { risk ->
                                    billingRefusal.set(risk)
                                    throw Mode1TaskOrchestrator.Halt(DeceptiveBillingGuard.BLOCKED, risk.name, securityBlocked = true)
                                }
                                approvalTargetPackage = surface.packageName
                                val targetText = approvalTargetText(snapshot, proposal)
                                val checkout = !sandbox && when (proposal.actionKind) {
                                    ActionKind.PAY -> true
                                    ActionKind.TAP, ActionKind.SUBMIT ->
                                        FinancialActionRisk.requiresApproval(targetText) ||
                                            (purchase && PaymentAuthSurfaceDetector.isPaymentOrCheckoutAction(proposal, surface, false))
                                    else -> false
                                }
                                val checkoutFacts = if (checkout) checkoutSummary(surface) else null
                                val spec = SubagentSpec("gate2-${proposal.actionId}", "gate2-review", targetText)
                                val reviewOutcome = SubagentAwait.awaitReviewOutcome(
                                    coordinator = runtime.subagentCoordinator,
                                    spec = spec,
                                    isCancelled = { emergencyStopBus.isKilled() || !adapter.canRun() },
                                ) {
                                    val reason = if (checkout) {
                                        Mode1InterventionNotificationRouter.sanitize(checkNotNull(checkoutFacts).announcement)
                                    } else {
                                        "设备操作须完成 Gate 2 审批"
                                    }
                                    SubagentOutcome(spec.id, SubagentState.NEEDS_GATE2, "待审批", reason)
                                } ?: return@L2ApprovalProvider null
                                if (reviewOutcome.state != SubagentState.NEEDS_GATE2) return@L2ApprovalProvider null
                                adapter.checkpoint()
                                val summary = reviewOutcome.requiresGate2Reason.takeIf { checkout }
                                if (checkout && purchase) {
                                    progressTracker.completeMilestone(1)
                                    progressTracker.completeMilestone(2)
                                }
                                progressTracker.pause(Phase.WAITING_L2)
                                runtime.voiceEstopController.onOrderStateChanged(OrderState.S8_APPROVAL_STOP, taskId)
                                recordActivity(
                                    Status.PAUSED_FOR_HUMAN, "这一步需要你亲自确认，我先替你把关。",
                                )
                                val approvalStart = elapsedClock.monotonicNanos()
                                emitTrace(ExecutionTraceKind.WAIT, ExecutionTraceStatus.RUNNING, TraceLabel.APPROVAL)
                                var approved = false
                                val approvalResult = try {
                                    adapter.delegateControl {
                                        if (summary != null) {
                                            val review = Mode1InterventionRequest.CheckoutReview(
                                                adapter.currentStep,
                                                surface.packageName, summary,
                                            )
                                            val decision = awaitHumanIntervention(
                                                review, session, sandbox, interventionCoordinator, locale = taskLocale,
                                                checkoutSpeech = checkoutVoiceCopy(checkoutFacts, taskLocale),
                                            )
                                            if (decision == Mode1InterventionDecision.TimedOut) {
                                                timedOutInterventionRequest = review
                                            }
                                            if (decision != Mode1InterventionDecision.ClarificationAnswer(ALLOW_ORDER)) {
                                                return@delegateControl null
                                            }
                                        }
                                        val voiceAttempt = runtime.approvalVoiceActivityBridge.begin(
                                            org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceAttemptKey(
                                                org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceEntry.DURABLE_ACTION_LEDGER,
                                                proposal.actionId,
                                            ),
                                            hash,
                                            proposal.monotonicDeadlineNanos,
                                        ) ?: return@delegateControl null
                                        val voiceGateAttempt = if (voiceAttempt.isVoiceGateEnabled()) {
                                            voiceAttempt
                                        } else {
                                            if (!voiceAttempt.legacyBiometricAllowed()) {
                                                voiceAttempt.cancel()
                                                return@delegateControl null
                                            }
                                            voiceAttempt.cancel()
                                            null
                                        }
                                        try {
                                            val approvalUi = currentUiActivityOrNull()
                                                ?: return@delegateControl null
                                            L2ApprovalActivity.await(
                                                approvalUi, runtime.signer(), proposal, surface.packageName,
                                                targetText, hash, launcher = service, checkoutSummary = summary,
                                                gate2Reason = reviewOutcome.requiresGate2Reason,
                                                voiceAttempt = voiceGateAttempt,
                                            ).also { result ->
                                                runtime.submitLatestTrajectoryFeedback(
                                                    if (result?.token != null) org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType.L2_APPROVED
                                                    else org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType.L2_REJECTED,
                                                )
                                            }
                                        } finally {
                                            voiceGateAttempt?.cancel()
                                        }
                                    }.also { approved = it?.token != null }
                                } finally {
                                    traceApproval(approvalStart, approved)
                                    if (timedOutInterventionRequest == null) {
                                        progressTracker.resume()
                                        postTaskScreenOn(session, true)
                                    }
                                }
                                if (approvalResult?.token != null && purchase) {
                                    if (proposal.actionKind == ActionKind.PAY || proposal.actionKind == ActionKind.SUBMIT) {
                                        signedOrderActionIds += proposal.actionId
                                    }
                                    progressTracker.completeMilestone(3)
                                }
                                if (checkout && purchase) {
                                    val orderApproval = runtime.orderFsm.approvalDecision(
                                        OrderSession(
                                            id = "${proposal.sessionId}:${proposal.actionId}",
                                            state = OrderState.S8_APPROVAL_STOP,
                                            selectedPackage = surface.packageName,
                                        ),
                                        approved = approvalResult?.token != null,
                                        timedOut = timedOutInterventionRequest != null,
                                    ).session
                                    runtime.voiceEstopController.onOrderStateChanged(orderApproval.state, taskId)
                                    val step = adapter.currentStep.coerceIn(0, 10)
                                    EmergencyStopCapsule.setOrderStatus(
                                        "S8 · $step/10",
                                        if (orderApproval.state == OrderState.S8_APPROVAL_STOP) {
                                            "S8_APPROVAL_STOP · 已确认，正在复核结算页"
                                        } else {
                                            "HANDOFF_TO_USER · 请在应用中检查结算状态后继续"
                                        },
                                    )
                                }
                                if (approvalResult?.token != null) recordActivity(Status.RUNNING, "已确认，继续处理设备任务。")
                                approvalResult
                            },
                            emergencyKilled = { !taskActive() },
                            clock = elapsedClock,
                            auditLog = if (resumed) runtime.audit.continueTask(taskId, auditStep) else runtime.audit,
                            recaptureAfterApproval = SurfaceCaptureProvider {
                                adapter.checkpoint()
                                observe(TraceLabel.RECHECKED) {
                                    adapter.inspect(observer.observeAfterApproval(approvalTargetPackage), afterApproval = true)
                                }
                            },
                            attestationTierProvider = { _, _, _ -> runtime.signer().attestationTier },
                            fastAppLauncher = if (brain == null || resumed) null else {
                                FastAppLauncher.forContext(service, emergencyStopBus, taskGeneration, adapter::navigate)
                            },
                            appResolver = appResolver,
                            fallbackToPlannerOnFastPathUnavailable = brain != null,
                            consolePackageName = if (sandbox) null else ownPackageName,
                            ownPackageName = ownPackageName,
                            isLauncherPackage = homePackages::contains,
                            leaveTaskConsole = {
                                emergencyStopBus.withSyncDispatchGuard(taskGeneration) {
                                    Mode1AccessibilityService.current === service && adapter.navigate(null) {
                                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                                    }
                                }.let { it.value == true && !it.interruptedByStop }
                            },
                            overlayPhase = { phase ->
                                when (phase) {
                                    is TaskCapsulePhase.AwaitingApproval -> runtime.voiceEstopController.onOrderStateChanged(
                                        OrderState.S8_APPROVAL_STOP, taskId,
                                    )
                                    is TaskCapsulePhase.AwaitingUser, is TaskCapsulePhase.Paused ->
                                        runtime.voiceEstopController.onOrderStateChanged(OrderState.HANDOFF_TO_USER, taskId)
                                    is TaskCapsulePhase.Launching, is TaskCapsulePhase.Capturing,
                                    is TaskCapsulePhase.SlowBrain, is TaskCapsulePhase.Executing ->
                                        runtime.voiceEstopController.onOrderStateChanged(
                                            if (signedOrderActionIds.isNotEmpty()) OrderState.S9_VERIFY_PAYMENT_RESULT
                                            else OrderState.S2_SEARCH_AND_BROWSE,
                                            taskId,
                                        )
                                    is TaskCapsulePhase.Finished, is TaskCapsulePhase.Idle ->
                                        runtime.voiceEstopController.onOrderStateChanged(OrderState.COMPLETED, taskId)
                                    else -> Unit
                                }
                                val thinking = phase is TaskCapsulePhase.SlowBrain
                                if (!thinking) EmergencyStopCapsule.setOrderStatus(null, null)
                                if (thinking && thinkStarted == null) {
                                    thinkStarted = elapsedClock.monotonicNanos()
                                    emitTrace(ExecutionTraceKind.THINK, ExecutionTraceStatus.RUNNING, TraceLabel.THINK)
                                } else if (!thinking) {
                                    thinkStarted?.let {
                                        emitTrace(ExecutionTraceKind.THINK, ExecutionTraceStatus.OK, TraceLabel.THOUGHT,
                                            elapsedMs = elapsedSince(it))
                                    }
                                    thinkStarted = null
                                }
                                when (phase) {
                                    is TaskCapsulePhase.Launching ->
                                        emitTrace(ExecutionTraceKind.ACTION, ExecutionTraceStatus.RUNNING, TraceLabel.LAUNCH)
                                    is TaskCapsulePhase.Executing ->
                                        emitTrace(ExecutionTraceKind.ACTION, ExecutionTraceStatus.RUNNING, TraceLabel.ACTION)
                                    else -> Unit
                                }
                                when (phase) {
                                    is TaskCapsulePhase.AwaitingApproval, is TaskCapsulePhase.AwaitingUser,
                                    is TaskCapsulePhase.Paused -> suspendMilestones()
                                    else -> if (!milestoneAllowed.getAndSet(true)) heartbeat?.restartProgressWindow()
                                }
                                adapter.onPhase(phase, consumedSteps)
                                postTaskCapsulePhase(session, phase)
                            },
                            hapticSink = HapticFeedbackSink { cue ->
                                if (meituanSearch == null || cue != HapticCue.TASK_COMPLETED) runtime.haptics.emit(cue)
                            },
                            onL2Blocked = { runtime.emitFeedback(FeedbackEvent.L2_BLOCKED) },
                            policyEngine = policyEngine,
                            userLockedReasoningEffort = settings.reasoningEffort,
                            onReasoningEffortRouted = { decision, effective ->
                                routedEffort.set(effective)
                                emitTrace(
                                    ExecutionTraceKind.THINK,
                                    if (decision.cappedByBudgetWarning || decision.cappedByHighUseLimit) {
                                        ExecutionTraceStatus.WARN
                                    } else {
                                        ExecutionTraceStatus.OK
                                    },
                                    TraceLabel.THOUGHT,
                                    Mode1ReasoningEffortFeedback.traceDetail(decision, effective),
                                )
                                val status = Mode1ReasoningEffortFeedback.statusLine(decision, effective)
                                if (lastReasoningStatus.getAndSet(status) != status) {
                                    MarsDiagLog.llmEffortRoute(
                                        task = "mode1",
                                        configured = settings.reasoningEffort,
                                        effective = effective,
                                        reason = when {
                                            decision.cappedByBudgetWarning -> "budget_warning"
                                            decision.cappedByHighUseLimit -> "high_use_limit"
                                            else -> decision.context.name.lowercase()
                                        },
                                    )
                                    mainHandler.post {
                                        if (mode1.activeSession === session) {
                                            currentTaskPanelsOrNull()?.showEvent(status)
                                        }
                                    }
                                }
                            },
                            progress = { message ->
                                if (brain == null) return@Mode1TaskOrchestrator
                                if (!sandbox && message.startsWith("页面刷新，重抓重试")) {
                                    // The orchestrator discarded this proposal. Its next capture is for a new plan.
                                    pendingSurfaceSettle = lastSurfaceChange?.takeIf {
                                        it.step == consumedSteps + adapter.currentStep && it.shouldSettle()
                                    }
                                }
                                when {
                                    message.startsWith("Gate 1 通过") ->
                                        emitTrace(ExecutionTraceKind.GATE, ExecutionTraceStatus.OK, TraceLabel.GATE_OK)
                                    message.startsWith("Gate 2 拦截") || message.startsWith("Gate 2 L2 复验拦截") ->
                                        emitTrace(ExecutionTraceKind.GATE, ExecutionTraceStatus.BLOCKED, TraceLabel.GATE_BLOCKED)
                                    message.startsWith("界面瞬态漂移") || message.startsWith("页面刷新，重抓重试") ->
                                        emitTrace(ExecutionTraceKind.DIFF, ExecutionTraceStatus.WARN, TraceLabel.DRIFT)
                                    message.startsWith("FAST_PATH_LAUNCH · ") || message.startsWith("PLANNED_LAUNCH · ") ->
                                        emitTrace(ExecutionTraceKind.ACTION, ExecutionTraceStatus.OK, TraceLabel.LAUNCH)
                                }
                                if (message.startsWith("已执行 · ") || message.startsWith("FAST_PATH_LAUNCH · ")) {
                                    if (message.startsWith("FAST_PATH_LAUNCH · ")) {
                                        uiStateDiffTracker?.noteActionExecuted()
                                    }
                                    adapter.noteExecuted(message)
                                    speakMilestone(heartbeat?.onStepExecuted(canSpeakMilestone))
                                    progressTracker.completeMilestone(1)
                                    if (!purchase) progressTracker.completeMilestone(2)
                                    val action = Mode1InterventionNotificationRouter.sanitize(message, 100)
                                    if (!Gate1TaintScanner.containsTaint(action)) {
                                        if (recentActions.size == 5) recentActions.removeFirst()
                                        recentActions.addLast(action)
                                    }
                                }
                                mainHandler.post {
                                    if (mode1.activeSession === session) {
                                        currentTaskPanelsOrNull()?.showEvent(message)
                                    }
                                }
                            },
                            onSilentBannerTolerated = {
                                emitTrace(ExecutionTraceKind.DIFF, ExecutionTraceStatus.OK, TraceLabel.BANNER)
                                mainHandler.post {
                                    if (mode1.activeSession === session) {
                                        currentUiActivityOrNull()?.timelineSection?.flashSilentSelfHeal()
                                    }
                                }
                            },
                            warn = { message ->
                                if (message.startsWith("SURFACE_CHANGED")) {
                                    adapter.checkpoint()
                                    lastSurfaceChange = latestCapture?.let {
                                        adapter.surfaceChange(consumedSteps + adapter.currentStep, it)
                                    }
                                }
                                Log.w("V2Mode1Task", message)
                            },
                            fastBrainCapabilitySummary = handoff?.fastBrainCapabilitySummary,
                            initialLaunchedPackage = handoff?.preLaunchedPackage.takeUnless { resumed },
                            onLoopPaused = { loop ->
                                val start = elapsedClock.monotonicNanos()
                                emitTrace(ExecutionTraceKind.WAIT, ExecutionTraceStatus.WARN, TraceLabel.LOOP)
                                progressTracker.pause(Phase.ASK_USER)
                                val choice = adapter.delegateControl {
                                    awaitLoopDecision(loop, session, lease, service, sandbox)
                                }
                                if (choice == TaskLoopDecision.CONTINUE) {
                                    emitTrace(ExecutionTraceKind.WAIT, ExecutionTraceStatus.OK, TraceLabel.RESUMED,
                                        elapsedMs = elapsedSince(start))
                                }
                                if (choice == TaskLoopDecision.END) progressTracker.resume()
                                service.refreshTaskOverlay()
                                stallPlanner.reset()
                                choice
                            },
                            onHumanIntervention = { request ->
                                val stallClarification = request is Mode1InterventionRequest.Clarification &&
                                    stallPlanner.consumeStallClarification()
                                var checkoutSpeech: String? = null
                                val enriched = if (request is Mode1InterventionRequest.PaymentAuthHandoff) {
                                    if (purchase) {
                                        progressTracker.completeMilestone(1)
                                        progressTracker.completeMilestone(2)
                                    }
                                    val surface = observer.latestTargets?.surface?.takeIf { it.packageName == request.targetPackage }
                                    val summary = checkoutSummary(surface)
                                    checkoutSpeech = checkoutVoiceCopy(summary, taskLocale)
                                    if (purchase || summary.amount != null) {
                                        request.copy(checkoutSummary = Mode1InterventionNotificationRouter.sanitize(summary.announcement))
                                    } else request
                                } else {
                                    request
                                }
                                val screenDecision = if (!sandbox && enriched is Mode1InterventionRequest.Clarification) {
                                    latestCapture?.let { capture ->
                                        runtime.screenDecisions.prepare(enriched, capture) {
                                            runCatching { runtime.soulDocument.current().entries }.getOrDefault(emptyList())
                                        }
                                    }
                                } else null
                                progressTracker.pause(if (enriched is Mode1InterventionRequest.Clarification) Phase.ASK_USER else Phase.WAITING_L2)
                                recordActivity(
                                    Status.PAUSED_FOR_HUMAN,
                                    if (enriched is Mode1InterventionRequest.Clarification) "需要你确认下一步。"
                                    else "这一步需要你在屏幕上亲自确认。",
                                )
                                val presentedRequest = screenDecision?.request ?: enriched
                                val humanStart = elapsedClock.monotonicNanos()
                                val waitingForReply = enriched is Mode1InterventionRequest.Clarification
                                emitTrace(ExecutionTraceKind.WAIT, ExecutionTraceStatus.RUNNING,
                                    if (waitingForReply) TraceLabel.REPLY else TraceLabel.APPROVAL)
                                val rawChoice = adapter.delegateControl {
                                    awaitHumanIntervention(
                                        presentedRequest, session, sandbox, interventionCoordinator, screenDecision,
                                        locale = taskLocale, tone = tone, checkoutSpeech = checkoutSpeech,
                                        canSpeakClarification = { reportByVoice && canReportByVoice() },
                                    )
                                }
                                val resolution = interventionCoordinator.resolve(
                                    rawChoice,
                                    sandbox,
                                    sessionHalted = session.state == SessionState.HALTED_USER_KILL,
                                )
                                val choice = resolution.decision
                                if (waitingForReply && choice is Mode1InterventionDecision.ClarificationAnswer) {
                                    emitTrace(ExecutionTraceKind.WAIT, ExecutionTraceStatus.OK, TraceLabel.ANSWERED,
                                        elapsedMs = elapsedSince(humanStart))
                                } else if (!waitingForReply) {
                                    traceApproval(humanStart, resolution.approvalCompleted)
                                }
                                if (resolution.timedOut) {
                                    timedOutInterventionRequest = presentedRequest
                                }
                                val isSwitchTargetReply = choice is Mode1InterventionDecision.ClarificationAnswer &&
                                    ClarificationReplyPolicy.isTargetChangeAnswer(choice.answer)
                                val continueStallRecovery = stallClarification &&
                                    choice is Mode1InterventionDecision.ClarificationAnswer &&
                                    !isSwitchTargetReply &&
                                    ClarificationReplyPolicy.classify(choice.answer).intent == ClarificationReplyPolicy.Intent.FLOW_CONTROL &&
                                    !Regex("返回|先看看").containsMatchIn(choice.answer)
                                if (continueStallRecovery) {
                                    uiStateDiffTracker?.noteStallRecoveryReply()
                                    stallPlanner.noteStallRecoveryReply()
                                } else if (isSwitchTargetReply) {
                                    uiStateDiffTracker?.noteSwitchTargetReply()
                                }
                                screenDecision?.accepted(choice)?.let { record ->
                                    recordScreenChoice?.invoke(null)
                                    recordScreenChoice = record
                                }
                                if (resolution.resumeProgress) {
                                    progressTracker.resume()
                                    recordActivity(Status.RUNNING, "已收到你的选择，正在处理下一步。")
                                }
                                if (purchase && resolution.approvalCompleted) {
                                    progressTracker.completeMilestone(3)
                                }
                                if (!continueStallRecovery) stallPlanner.reset()
                                choice
                            },
                            checkoutWindowSecurity = { surface -> adapter.verify(surface, WindowVerificationPurpose.CHECKOUT) },
                            deviceEnvironmentProfile = deviceEnvironmentProfile,
                            taskPlannerBackendWithEnvironment = if (
                                Mode1PrePlannerPolicy.shouldSkipPrePlanner(
                                    goal = effectiveGoal,
                                    preLaunchedPackage = handoff?.preLaunchedPackage,
                                    hasFastAppTarget = meituanSearch != null || purchase,
                                )
                            ) {
                                Log.i("V2Mode1Task", "event=MODE1_PREPLANNER_SKIPPED reason=EXPLICIT_SINGLE_APP_GOAL")
                                null
                            } else {
                                (guardedBrain as? HttpsCloudSlowBrain)?.let { backend ->
                                    { apps, environment ->
                                        // The pre-planner runs before the orchestrator's first surface capture.
                                        if (humanHandoff != null) captureProvider.capture()
                                        backend.taskPlannerBackend(
                                            apps, environment, userGoal = effectiveGoal, soulProfile = { plannerProfile },
                                            persona = runtime::conversationPersona,
                                            recentModuleActivity = {
                                                runtime.activityBoard.promptData(
                                                    chatSessionId,
                                                    excludeHaltedEmergencyStop = !emergencyStopBus.isKilled(),
                                                    excludeMode1TaskId = taskId,
                                                    excludeFailedOrPausedMode1 = true,
                                                )
                                            },
                                            languageMode = runtime.speechPreferences.languageMode(),
                                            teachingSurface = latestCapture?.surface,
                                        )
                                    }
                                }
                            },
                            slowBrainTimeoutNanos = slowBrainTimeoutNanos,
                            worldTransitionStore = if (brain != null) {
                                runtime.worldTransitions.withOnRecorded { record ->
                                    runCatching {
                                        runtime.microWorldModel.recordTransitionRecord(
                                            record,
                                            appVersionCodeOf(record.beforePackage.orEmpty()),
                                        )
                                    }
                                }
                            } else null,
                            steeringInbox = steering?.inbox,
                            onTaskEvent = { event ->
                                when (event) {
                                    is Mode1TaskEvent.Completed, is Mode1TaskEvent.Halted,
                                    is Mode1TaskEvent.ClarificationRequested, is Mode1TaskEvent.PaymentAuthRequired ->
                                        suspendMilestones()
                                    else -> speakMilestone(heartbeat?.onTaskEvent(event, canSpeakMilestone))
                                }
                                if (reportByVoice && (meituanSearch == null || event !is Mode1TaskEvent.Completed)) {
                                    if (event is Mode1TaskEvent.Halted && event.reason.substringBefore(" ·") in
                                        setOf(ACTION_EXECUTION_REFUSED, DeceptiveBillingGuard.BLOCKED)
                                    ) {
                                        deferredRefusal = event
                                    } else if (event !is Mode1TaskEvent.Halted ||
                                        (adapter.canRun() && event.reason.substringBefore(" ·") != Mode1HumanHandoff.REQUIRED)
                                    ) {
                                        speakTaskEvent(event, taskLocale, canReportByVoice)
                                    }
                                }
                                when (event) {
                                    is Mode1TaskEvent.TargetAppEntered -> progressTracker.completeMilestone(1)
                                    is Mode1TaskEvent.PlanCreated -> {
                                        emitTrace(ExecutionTraceKind.PLAN, ExecutionTraceStatus.OK, TraceLabel.PLAN_READY,
                                            "${event.plan.steps.size} 步")
                                        mainHandler.post {
                                            if (mode1.activeSession === session) {
                                                currentUiActivityOrNull()?.let { ui ->
                                                    currentTaskPanelsOrNull()?.showPlan(event.plan)
                                                    ui.timelineSection.updateLivePlan(event.plan)
                                                }
                                            }
                                        }
                                        if (brain != null && (fromVoice || runtime.voiceOrchestrator.conversationMemory.isNotEmpty())) {
                                            runtime.voiceOrchestrator.recordDeviceTaskReceipt(
                                                goal,
                                                "已规划 ${event.plan.steps.size} 步：${event.plan.steps.joinToString(" → ") { it.title }}",
                                                chatSessionId,
                                            )
                                        }
                                    }
                                    is Mode1TaskEvent.PlanUpdated -> {
                                        emitTrace(ExecutionTraceKind.PLAN, ExecutionTraceStatus.OK, TraceLabel.PLAN_READY,
                                            "${event.plan.steps.size} 步")
                                        mainHandler.post {
                                            if (mode1.activeSession === session) {
                                                currentUiActivityOrNull()?.let { ui ->
                                                    currentTaskPanelsOrNull()?.showPlan(event.plan)
                                                    ui.timelineSection.updateLivePlan(event.plan)
                                                }
                                            }
                                        }
                                    }
                                    is Mode1TaskEvent.ClarificationRequested -> if (brain != null && (fromVoice || runtime.voiceOrchestrator.conversationMemory.isNotEmpty())) {
                                        runtime.voiceOrchestrator.recordDeviceTaskReceipt(
                                            goal,
                                            event.question,
                                            chatSessionId,
                                        )
                                    }
                                    is Mode1TaskEvent.PaymentAuthRequired -> if (brain != null && (fromVoice || runtime.voiceOrchestrator.conversationMemory.isNotEmpty())) {
                                        runtime.voiceOrchestrator.recordDeviceTaskReceipt(
                                            goal,
                                            taskCopy(Line.PAYMENT),
                                            chatSessionId,
                                        )
                                    }
                                    else -> Unit
                                }
                            },
                        )
                        val plannerOutcome = if (brain == null) {
                            orchestrator.runLocal(taskId, { surface ->
                                Mode1SandboxPolicy.localProposal(surface, taskId, ownPackageName, elapsedClock.monotonicNanos())
                                    ?: throw Mode1TaskOrchestrator.Halt("SANDBOX_TARGET_UNAVAILABLE")
                            })
                        } else {
                            orchestrator.run(
                                taskId,
                                if (resumed) buildString {
                                    appendLine("从当前页面继续原任务。已执行 $executedActions 个设备动作，请先核对当前状态，避免重复执行已完成的操作。")
                                    recentActions.forEach { appendLine(it) }
                                    append("原任务：").append(effectiveGoal)
                                }
                                else effectiveGoal,
                                maxSteps = maxSteps - consumedSteps,
                                sessionId = segmentId,
                                deviceEnvironmentSummary = handoff?.deviceEnvironmentSummary ?: environmentSummary,
                                purchasePreparation = purchase,
                            ).copy(usage = tokenLedger.snapshot())
                        }
                        val runOutcome = if (plannerOutcome.completed && meituanSearch != null) {
                            val verified = taskActive() && adapter.canRun() &&
                                runCatching { observer.verifyMeituanSearch(meituanSearch, gate1) }.getOrDefault(false) &&
                                taskActive() && adapter.canRun()
                            val code = if (verified) "COMPLETED" else MeituanSearchVerification.UNVERIFIED
                            val summary = if (verified) MeituanSearchVerification.VERIFIED_MESSAGE
                                else MeituanSearchVerification.UNVERIFIED_MESSAGE
                            runtime.audit.updateTaskStatus(segmentId, code, summary, System.currentTimeMillis())
                            if (verified) {
                                runCatching { runtime.haptics.emit(HapticCue.TASK_COMPLETED) }
                                if (reportByVoice) {
                                    speakTaskEvent(Mode1TaskEvent.Completed(plannerOutcome.steps, summary), taskLocale, canReportByVoice)
                                }
                                plannerOutcome.copy(summary = summary)
                            } else {
                                plannerOutcome.copy(completed = false, haltedReason = code, haltedStatus = code, summary = summary)
                            }
                        } else plannerOutcome
                        reasoningRelay.flush()
                        val rawCode = runOutcome.haltedReason?.substringBefore(" ·")
                        val surfaceChangeReceipt = if (rawCode == "SURFACE_CHANGED") {
                            surfaceSettleTimeoutReceipt ?: lastSurfaceChange
                                ?.takeIf { it.step == consumedSteps + runOutcome.steps }
                                ?.receipt()
                        } else null
                        val billingRisk = billingRefusal.get()?.takeIf {
                            rawCode == ACTION_EXECUTION_REFUSED || rawCode == DeceptiveBillingGuard.BLOCKED
                        }
                        val billingMessage = billingRisk?.let { MarsLocalizedCopy.billingAdvice(it, taskLocale, tone) }
                        val outcome = if (billingRisk == null) {
                            if (surfaceChangeReceipt == null) runOutcome else runOutcome.copy(summary = surfaceChangeReceipt)
                        } else {
                            val code = DeceptiveBillingGuard.BLOCKED + " · " + billingRisk.name
                            runOutcome.copy(haltedReason = code, haltedStatus = code, securityBlocked = true, summary = billingMessage)
                        }
                        val haltedCode = outcome.haltedReason?.substringBefore(" ·")
                        executedActions += outcome.executedActions
                        val endSteps = consumedSteps + outcome.steps
                        val nextConsumedSteps = consumedSteps + adapter.finishedSteps
                        val nextAuditStep = auditStep + outcome.steps
                        val failedCapture = observer.latestTargets
                        val targetDrift = service.inputActuator.consumeTransientTargetDrift() || bridgedTargetDrift.getAndSet(false)
                        if (brain != null && haltedCode != DeceptiveBillingGuard.BLOCKED && driftRetry.awaitRetry(
                                outcome = outcome,
                                targetDrift = targetDrift,
                                remainingSteps = maxSteps - nextConsumedSteps,
                                canContinue = {
                                    failedCapture != null && service.inputActuator.isDriftWindowActive(failedCapture) &&
                                        adapter.canRun() && taskActive()
                                },
                                onRetry = {
                                    consumedSteps = nextConsumedSteps
                                    auditStep = nextAuditStep
                                },
                            )
                        ) {
                            driftRetryCapture = failedCapture
                            beginContinuation()
                            continue
                        }
                        val billingPause = if (billingMessage != null && pause != null && failedCapture != null && taskActive()) {
                            pause.pauseForHumanHandoff(billingMessage, failedCapture.surface.packageName, pause.snapshot.epoch)
                        } else null
                        val blocker = humanHandoff?.takeIf { taskActive() }?.blockerFor(outcome) { pkg ->
                            // A foreground event can pause the worker before it reads the permission window.
                            if (!adapter.canSuspendForHandoff()) return@blockerFor null
                            val capture = runCatching { observer.observeCapture() }.getOrNull()
                                ?.takeIf { it.surface.packageName == pkg } ?: return@blockerFor null
                            val purpose = WindowVerificationPurpose.forSurface(capture.surface)
                            val security = observer.verifyWindowSecurity(capture.surface, purpose)
                            if (purpose.requiresHumanControl(security, observer.supportsWindowVerification)) null
                            else capture.copy(surface = capture.surface.copy(windowSecurityState = security))
                        }
                        val handoffStart = blocker?.let { checkNotNull(humanHandoff).pauseFor(it, taskActive) }
                        if (handoffStart == Mode1HumanHandoff.Start.LimitReached) {
                            runtime.audit.updateTaskStatus(taskId, Mode1HumanHandoff.LIMIT, taskCopy(Line.HANDOFF_LIMIT), System.currentTimeMillis())
                            result = outcome.copy(
                                sessionId = taskId, haltedReason = Mode1HumanHandoff.LIMIT, haltedStatus = Mode1HumanHandoff.LIMIT,
                                steps = nextConsumedSteps, executedActions = executedActions, summary = taskCopy(Line.HANDOFF_LIMIT),
                            )
                            break
                        }
                        val interruptedByUser = billingPause != null ||
                            canRestoreMode1Pause(outcome, pause != null && !adapter.canRun(), taskActive)
                        if (!interruptedByUser) {
                            result = outcome.copy(
                                sessionId = taskId,
                                steps = endSteps,
                                executedActions = executedActions,
                                securityBlocked = outcome.securityBlocked || haltedCode == ACTION_EXECUTION_REFUSED,
                            )
                            if (billingMessage != null) {
                                runtime.audit.updateTaskStatus(taskId, checkNotNull(outcome.haltedStatus), billingMessage, System.currentTimeMillis())
                                runtime.speakTaskProgress(Kind.BLOCKER, billingMessage, locale = taskLocale, preformatted = true) {
                                    taskActive() && runtime.canSpeakCheckout()
                                }
                            } else if (adapter.canRun() && !Thread.currentThread().isInterrupted) {
                                deferredRefusal?.let { runCatching { speakTaskEvent(it, taskLocale, canReportByVoice) } }
                            }
                            break
                        }
                        consumedSteps = nextConsumedSteps
                        auditStep = nextAuditStep
                        runtime.audit.updateTaskStatus(
                            taskId, outcome.haltedStatus.takeIf { billingPause != null } ?: Mode1UserPause.PAUSED,
                            pause?.snapshot?.message, System.currentTimeMillis(),
                        )
                        interventionCoordinator.markWaitingForResume()
                        postTaskScreenOn(session, false)
                        if (billingPause != null && billingMessage != null) {
                            recordActivity(Status.PAUSED_FOR_HUMAN, billingMessage)
                            runtime.emitFeedback(FeedbackEvent.INTERVENTION_REQUIRED)
                            runtime.speakTaskProgress(Kind.BLOCKER, billingMessage, locale = taskLocale, preformatted = true) {
                                taskActive() && pause?.snapshot?.epoch == billingPause &&
                                    pause.snapshot.state == Mode1UserPause.State.PAUSED_BY_USER && runtime.canSpeakCheckout()
                            }
                        } else if (handoffStart is Mode1HumanHandoff.Start.Paused) {
                            recordActivity(Status.PAUSED_FOR_HUMAN, "已走到第 $endSteps 步。${handoffStart.message}。")
                            checkNotNull(humanHandoff).announce(
                                handoffStart, taskActive, runtime::canSpeakCheckout, runtime::emitFeedback,
                            ) { message, canSpeak ->
                                runtime.speakTaskProgress(Kind.BLOCKER, message, locale = taskLocale, preformatted = true, canSpeak = canSpeak)
                            }
                        }
                        if (!sandbox && canReportByVoice()) {
                            val pauseGuidance = pause?.snapshot?.message?.takeIf { it.isNotBlank() }
                                ?: "已暂停，处理完说好了继续"
                            runtime.overlayVoiceRelay.startPauseRecoveryRelay(
                                rawGuidance = pauseGuidance,
                                onResumeRequested = {
                                    pause?.let { it.requestResume(it.snapshot.epoch) }
                                },
                                onEmergencyStop = {
                                    emergencyStopBus.triggerKill(EmergencyStopSource.FLOATING_PILL)
                                },
                            )
                        }
                        val restored = try {
                            foregroundWindows.restoreAfterPause(
                                pause = checkNotNull(pause),
                                taskActive = taskActive,
                                launch = { epoch, target ->
                                    InstalledAppResolver.forContext(service, emergencyStopBus, taskGeneration) { _, launch ->
                                        pause.submitRestoration(epoch, launch)
                                    }.launch(packageName = target)
                                },
                            )
                        } finally {
                            runtime.stopOverlayVoiceRelay()
                        }
                        if (!restored) {
                            if (pause.snapshot.state != Mode1UserPause.State.ENDED) requireMode1Accessibility(service)
                            result = outcome.copy(
                                sessionId = taskId,
                                haltedReason = Mode1UserPause.ENDED, haltedStatus = Mode1UserPause.ENDED,
                                steps = consumedSteps, executedActions = executedActions, securityBlocked = false,
                                summary = taskCopy(Line.TASK_ENDED).takeIf { pause.snapshot.handoffPackage != null },
                            )
                            break
                        }
                        if (consumedSteps >= maxSteps) {
                            result = outcome.copy(
                                sessionId = taskId,
                                haltedReason = "STEP_BUDGET_EXHAUSTED", haltedStatus = "STEP_BUDGET_EXHAUSTED",
                                steps = consumedSteps, executedActions = executedActions, securityBlocked = false,
                            )
                            break
                        }
                        if (brain != null && !sandbox) {
                            runtime.distillLessonAsync(
                                LessonObservation(
                                    scope = LessonScope.GUI,
                                    appPackage = observer.latestTargets?.surface?.packageName.orEmpty(),
                                    triggerText = activityTitle,
                                    pitfallText = "人工介入后目标窗口可能已切换，需要先恢复并重新确认页面",
                                    resolutionText = "恢复目标窗口后重新采集稳定页面，再继续未完成步骤",
                                    source = LessonSource.AUTO_RECOVERY,
                                    confidenceScore = 0.66,
                                ),
                            )
                        }
                        beginContinuation()
                        recordActivity(Status.RUNNING, "已恢复，正在从第 $consumedSteps 步继续。")
                        interventionCoordinator.markResumed()
                    }
                    } finally {
                        runCatching { visualExecutor.shutdownNow() }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (error: Exception) {
                // Surface, credentials, and provider content are excluded from failure reporting.
                caughtException = error
                val classified = classifyUncaughtMode1Failure(
                    error = error,
                    stopped = emergencyStopBus.isKilled(),
                    cancelled = Thread.currentThread().isInterrupted,
                )
                logUncaughtMode1Failure(classified, result?.steps ?: 0)
            } finally {
                runtime.voiceEstopController.onMode1ActiveChanged(false, null, taskId)
                observer.shoppingHomepageAdStripEnabled = false
                runtime.stopOverlayVoiceRelay()
                milestoneTick.set(null)
                if (brain != null && !sandbox && fromVoice) runtime.stopTaskMilestone()
                recordScreenChoice?.invoke(null)
                val stoppedDuringHandoff = userPause?.snapshot?.handoffPackage != null
                userPause?.let(service::detachTaskPause)
                if (runtime.elderCare) mainHandler.post { currentUiActivityOrNull()?.refreshCareHandoff() }
                mainHandler.removeCallbacks(progressUpdates)
                steering?.close()
                val session = activeSession
                val interrupted = Thread.currentThread().isInterrupted
                val disconnectedHalt = result?.completed != true &&
                    (disconnectObserved.get() || !service.isBound) &&
                    !interrupted && emergencyStopBus.dispatchGeneration() === taskGeneration && runtime.guiLease.isHeld(lease)
                val stopped = emergencyStopBus.isKilled() ||
                    (session.state == SessionState.HALTED_USER_KILL && !disconnectedHalt)
                val completed = result?.completed == true
                if (completed) {
                    val state = progressTracker.resume()
                    for (index in (state.completedMilestones + 1)..state.milestones.size) progressTracker.completeMilestone(index)
                }
                val uncaughtFailure = if (result == null) {
                    classifyUncaughtMode1Failure(caughtException, stopped = stopped, cancelled = interrupted || cancelledBeforeRun)
                } else null
                val haltedReason = if (disconnectedHalt && !stopped) MODE1_ACCESSIBILITY_DISCONNECTED
                    else result?.haltedReason ?: uncaughtFailure?.auditStatus
                val handoffStopMessage = taskCopy(Line.EMERGENCY_STOP).takeIf { stopped && stoppedDuringHandoff }
                if (interventionCoordinator.isWaitingForResume() || result == null || disconnectedHalt) {
                    val status = when {
                        stopped -> "HALTED_USER_KILL"
                        else -> haltedReason ?: Mode1UserPause.ENDED
                    }
                    val auditSummary = mode1AccessibilityGuidance(status) ?: uncaughtFailure?.userSummary
                    runCatching { runtime.audit.updateTaskStatus(taskId, status, auditSummary, System.currentTimeMillis()) }
                }
                val cancelled = haltedReason == Mode1UserPause.ENDED ||
                    haltedReason?.startsWith(Mode1HumanIntervention.STATUS_CANCELLED_BY_USER) == true ||
                    interrupted || cancelledBeforeRun
                if (teachingRecall != null && !stopped && !cancelled && !disconnectedHalt) {
                    runtime.runIo { teachingRecall.feedback(completed) }
                }
                val accessibilityGuidance = mode1AccessibilityGuidance(haltedReason)
                    .takeUnless { stopped || cancelled || completed }
                if (accessibilityGuidance != null) {
                    if (haltedReason == MODE1_INITIAL_CAPTURE_UNAVAILABLE) runtime.accessibilityHealth.noteInitialCaptureFailure()
                    runtime.taskHandler.post { currentUiActivityOrNull()?.showAccessibilityRecovery() }
                }
                val recovery = interventionTimeoutRecovery(
                    haltedReason = haltedReason,
                    goal = activityTitle,
                    timedOutRequest = timedOutInterventionRequest,
                    superseded = stopped || completed || cancelled,
                )
                if (!sandbox && brain != null && !stopped && !cancelled) {
                    runtime.distillLessonAsync(
                        LessonObservation(
                            scope = LessonScope.GUI,
                            appPackage = latestObservedSurface?.packageName.orEmpty(),
                            triggerText = activityTitle,
                            pitfallText = if (completed) "控机流程完成后应保留已验证的页面稳定步骤" else
                                "目标页面出现阶段性阻塞或需要人工恢复",
                            resolutionText = if (completed) "沿用已验证的稳定采集与再操作顺序" else
                                "先重新采集稳定页面，再继续下一步",
                            source = if (completed) LessonSource.TASK_SUCCESS else LessonSource.AUTO_RECOVERY,
                            confidenceScore = if (completed) 0.70 else 0.62,
                        ),
                    )
                }
                latestDualBrainRouter?.let { router ->
                    val distillClean = completed && !stopped && !cancelled
                    val hadAlerts = billingRefusal.get() != null ||
                        result?.securityBlocked == true ||
                        isSecurityBlockReason(haltedReason)
                    val endSurface = latestObservedSurface
                    runtime.runIo {
                        runCatching {
                            val distilled = router.finishSession(
                                completed = distillClean,
                                hadSecurityAlerts = hadAlerts,
                                finalSurface = endSurface,
                            )
                            Log.i(
                                "V2Mode1Task",
                                "event=CAS_DISTILL_RESULT distilled=${distilled.distilledEdges} promoted=${distilled.promotedEdges} rejectedBlacklist=${distilled.rejectedBlacklist} skipped=${distilled.skippedReason ?: "none"}",
                            )
                        }
                    }
                }
                val cardPhase = when {
                    stopped -> TaskCardPhase.EMERGENCY_STOPPED
                    completed -> TaskCardPhase.COMPLETED
                    cancelled -> TaskCardPhase.CANCELLED
                    else -> TaskCardPhase.FAILED
                }
                if (!sandbox && cardPhase == TaskCardPhase.FAILED) {
                    runtime.autoDiagnosticsReporter.reportGuiFailure(haltedReason)
                }
                val finalSnapshot = runCatching { guard.snapshot(taskId) }.getOrNull()
                val tierHalt = finalSnapshot?.let { settings.taskTokenBudgetTier.stopMessageFor(haltedReason, it.taskTokens) }
                val activityStatus = when {
                    stopped -> Status.BLOCKED
                    completed -> Status.SUCCEEDED
                    recovery != null -> Status.BLOCKED
                    result?.securityBlocked == true || isSecurityBlockReason(haltedReason) -> Status.BLOCKED
                    else -> Status.FAILED
                }
                val activitySummary = when {
                    stopped -> "急停已触发，设备任务已停止。"
                    completed -> result?.summary ?: "设备任务已完成。"
                    cancelled -> "任务已结束。"
                    accessibilityGuidance != null -> accessibilityGuidance
                    recovery != null -> recovery.summary
                    haltedReason == MeituanSearchVerification.UNVERIFIED -> MeituanSearchVerification.UNVERIFIED_MESSAGE
                    haltedReason == Mode1HumanHandoff.LIMIT -> taskCopy(Line.HANDOFF_LIMIT)
                    haltedReason?.substringBefore(" ·") == DeceptiveBillingGuard.BLOCKED -> result?.summary.orEmpty()
                    haltedReason == MODE1_LLM_TIMEOUT -> MODE1_LLM_TIMEOUT_MESSAGE
                    tierHalt != null -> tierHalt
                    uncaughtFailure != null -> uncaughtFailure.userSummary
                    haltedReason != null ->
                        HumanReadableCopyMapper.formatFailureReason(haltedReason, developerMode = false, locale = taskLocale)
                    else -> "设备任务异常停止。"
                }
                val steps = result?.steps ?: 0
                if (result?.securityBlocked == true || isSecurityBlockReason(haltedReason)) {
                    emitTrace(ExecutionTraceKind.GATE, ExecutionTraceStatus.BLOCKED, TraceLabel.GATE_BLOCKED)
                }
                traceFinish(cardPhase, steps)
                recordActivity(activityStatus, if (steps > 0) "已走到第 $steps 步。$activitySummary" else activitySummary)
                val teachingStatus = when {
                    teachingRecall?.hasRecalled == true -> "已匹配示教步骤，供模型参考。"
                    teachingRecall != null && meituanSearch != null && !stopped && !cancelled -> "本次未匹配到示教步骤。"
                    else -> null
                }
                if (chatSessionId != null) {
                    val receipt = when {
                        stopped -> handoffStopMessage ?: "急停已触发，设备任务已停止。"
                        cancelled -> "任务已结束。"
                        else -> accessibilityGuidance ?: recovery?.summary ?: tierHalt ?: result?.summary ?: result?.haltedStatus
                            ?: uncaughtFailure?.userSummary ?: haltedReason ?: "设备任务${cardPhase.label}。"
                    }
                    runtime.appendChatReply(
                        chatSessionId, listOfNotNull(receipt, teachingStatus).joinToString("\n"), ChatMessageKind.TASK_CARD,
                        usage = result?.usage ?: tokenLedger.snapshot(),
                        cardJson = StrictJsonCodec.encode(buildMap {
                            put("steps", result?.steps ?: 0)
                            put("phase", cardPhase.name)
                            if (teachingStatus != null) put("teachingRecalled", teachingRecall?.hasRecalled == true)
                            trace?.let { put(ExecutionTraceArchive.KEY, ExecutionTraceArchive.fields(it.snapshot())) }
                            recovery?.let {
                                put("haltedReason", Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT)
                                it.prompt?.let { prompt -> put("timeoutRecoveryPrompt", prompt) }
                            }
                        }),
                        messageId = taskId,
                    )
                }
                guard.removeSnapshotListener(budgetSnapshotListener)
                emergencyStopBus.unbindSession(session)
                runtime.guiLease.release(lease)
                runtime.taskHandler.post {
                    if (mode1.activeSession === session) {
                        mode1.runningTask = false
                        mode1.runThread = null
                        mode1.runLease = null
                        mode1.clearPendingLaunchCallbacks()
                        val ui = currentUiActivityOrNull()
                        if (emergencyStopBus.dispatchGeneration() === taskGeneration || emergencyStopBus.isKilled()) {
                            val finalPhase = taskCapsuleFinalPhase(
                                stopped = stopped,
                                completed = completed,
                                haltedReason = haltedReason,
                                securityBlocked = result?.securityBlocked == true || isSecurityBlockReason(haltedReason),
                            )
                            if (ui == null) {
                                EmergencyStopForegroundService.setKeepScreenOn(false)
                                EmergencyStopForegroundService.publishTaskPhase(finalPhase)
                            } else runCatching { ui.mode1RunController }.getOrNull()?.finishTaskCapsule(finalPhase)
                        }
                        if (ui == null) {
                            Mode1InterventionNotifier.cancel(appContext)
                            return@post
                        }
                        Mode1InterventionNotifier.cancel(ui)
                        currentTaskPanelsOrNull()?.clearLoopPause()
                        currentTaskPanelsOrNull()?.clearIntervention()
                        val status = when {
                            handoffStopMessage != null -> handoffStopMessage
                            stopped -> "已熔断 · HALTED_USER_KILL"
                            completed -> result?.summary ?: "任务完成"
                            haltedReason == MODE1_LLM_TIMEOUT ->
                                "$MODE1_LLM_TIMEOUT_MESSAGE · ${result?.haltedStatus ?: haltedReason}"
                            haltedReason == Mode1UserPause.ENDED -> "已结束任务 · 第 ${result?.steps} 步"
                            haltedReason == Mode1HumanHandoff.LIMIT -> taskCopy(Line.HANDOFF_LIMIT)
                            cancelled -> "已结束任务 · 第 ${result?.steps ?: 0} 步"
                            accessibilityGuidance != null -> accessibilityGuidance
                            recovery != null -> recovery.summary
                            haltedReason == MeituanSearchVerification.UNVERIFIED -> MeituanSearchVerification.UNVERIFIED_MESSAGE
                            tierHalt != null -> tierHalt
                            haltedReason?.startsWith(Mode1HumanIntervention.STATUS_PAYMENT_AUTH_PENDING) == true ->
                                "页面仍停留在支付/认证环节，已暂停防误点"
                            else -> "任务已中止 · ${result?.haltedStatus ?: haltedReason ?: "TASK_STAGE_FAILED"}"
                        }
                        if (brain != null && (fromVoice || runtime.voiceOrchestrator.conversationMemory.isNotEmpty())) {
                            runtime.voiceOrchestrator.recordDeviceTaskReceipt(goal, status, chatSessionId)
                        }
                        val finalStatus = result?.actionSummary?.takeIf { brain == null }
                            ?.let { "$status · $it" } ?: status
                        if (brain == null) ui.sandboxSection.showRunStatus(finalStatus)
                        currentTaskPanelsOrNull()?.showEvent(finalStatus, recovery != null, runtime.elderCare)
                        tokenLedger.snapshot()?.let(ui.timelineSection::updateLiveTaskUsage)
                        ui.timelineSection.finishLiveTask(
                            cardPhase, finalStatus, interventionTimedOut = recovery != null,
                            timeoutSessionId = chatSessionId.takeIf { recovery != null },
                        )
                        ui.chatSessionUiController.reloadChatTimelineAsync()
                        ui.refreshTopBarStatus()
                        runCatching { ui.mode1RunController }.getOrNull()?.refreshEmergencyStatus()
                        finalSnapshot?.let { currentTaskPanelsOrNull()?.refreshBudget(settings, it) }
                        runCatching { ui.mode1RunController }.getOrNull()?.refreshAuditIfVisibleSafely()
                    }
                }
            }
        }, "v2-mode1-task")
        fun cancelPendingRun(failure: Mode1LaunchFailure) {
            if (mode1.runThread !== worker || worker.state != Thread.State.NEW) return
            recordActivity(
                if (failure.phase == TaskCardPhase.EMERGENCY_STOPPED) Status.BLOCKED else Status.FAILED,
                failure.summary,
            )
            traceFinish(failure.phase, 0)
            session.kill()
            mainHandler.removeCallbacks(progressUpdates)
            guard.removeSnapshotListener(budgetSnapshotListener)
            completeLocalRun(session)
            mode1.runningTask = false
            runtime.guiLease.release(lease)
            receipt?.finish(failure, trace?.snapshot())
            finishTaskCapsule(if (failure.phase == TaskCardPhase.EMERGENCY_STOPPED) {
                TaskCapsulePhase.Finished(TaskCapsulePhase.Outcome.STOPPED)
            } else TaskCapsulePhase.Idle)
            val ui = currentUiActivityOrNull()
            if (brain != null && !sandbox) {
                ui?.timelineSection?.finishLiveTask(failure.phase, failure.summary)
            }
            if (failure.accessibilityRecovery) ui?.showAccessibilityRecovery()
            ui?.refreshTopBarStatus()
        }
        mode1.runThread = worker
        mode1.runLease = lease
        mode1.progress = progressTracker
        mode1.runningTask = true
        fun pendingCancellation() =
            if (emergencyStopBus.dispatchGeneration() !== taskGeneration) Mode1LaunchFailure.stopped()
            else Mode1LaunchFailure.cancelled()
        fun failWorkerStartup(error: Exception) {
            Log.w("V2Mode1Task", "Task worker startup failed: ${error.javaClass.simpleName}")
            val failure = Mode1LaunchFailure.failed("启动控机任务失败，请稍后重试")
            cancelPendingRun(failure)
            showStatus(failure.summary)
        }

        mode1.cancelPendingRun = { cancelPendingRun(pendingCancellation()) }
        try {
            guard.addSnapshotListener(budgetSnapshotListener)
            mode1.lastTaskId = taskId
            currentTaskPanelsOrNull()?.clearTimeline()
            if (brain != null && !sandbox) {
                val task = Mode1TimelineTask(taskId, goal, handoffRequest?.preLaunchedAppName.orEmpty(), activitySessionId)
                mode1.timelineTask = task
                currentUiActivityOrNull()?.timelineSection?.startLiveTask(task.id, task.goal, task.targetApp, task.sessionId)
                mode1.traceSteeringAccepted = { sessionId ->
                    if (sessionId == activitySessionId && mode1.runLease === lease) {
                        emitTrace(ExecutionTraceKind.ACTION, ExecutionTraceStatus.OK, TraceLabel.STEERED)
                    }
                }
                emitTrace(ExecutionTraceKind.PLAN, ExecutionTraceStatus.RUNNING, TraceLabel.PREPARING)
                progressUpdates.run()
            }
            currentUiActivityOrNull()?.refreshTopBarStatus()
            preStartBanner?.let {
                currentTaskPanelsOrNull()?.showEvent(it)
                currentUiActivityOrNull()?.timelineSection?.appendLiveEvent(it)
            }
            showStatus("任务启动")
            recordActivity(Status.RUNNING, "正在处理设备任务。")
            if (sandbox && ownedUiActivityOrNull() != null) {
                showSandboxPageSafely()
                currentSandboxPanelOrNull()?.requestFocus()
            }
            currentUiActivityOrNull()?.hideSoftKeyboard()
            setTaskScreenOn(true)
            // Foreground promotion and capsule attachment precede task navigation.
            val ensureUi = currentUiActivityOrNull()
            if (ensureUi == null) {
                cancelPendingRun(pendingCancellation())
            } else EmergencyStopForegroundService.ensureVisible(ensureUi) { status ->
                if (mode1.activeSession !== session || mode1.runThread !== worker) return@ensureVisible
                if (currentUiActivityOrNull() == null) {
                    cancelPendingRun(pendingCancellation())
                    return@ensureVisible
                }
                try {
                    if (!runtime.guiLease.isHeld(lease)) {
                        cancelPendingRun(pendingCancellation())
                        return@ensureVisible
                    }
                    val decision = SlowBrainLaunchGuard.evaluate(
                        SlowBrainLaunchCheckInput(
                            emergencyStopped = emergencyStopBus.isKilled() || session.state == SessionState.HALTED_USER_KILL,
                            isActivityForeground = isForegroundSafely(),
                            isFastBrainHandoff = isFastBrainHandoff,
                            preLaunchedPackage = handoffRequest?.preLaunchedPackage,
                            servicePromoted = status.servicePromoted,
                            serviceFailureReason = status.reason ?: status.state.name,
                            accessibilityConnected = Mode1AccessibilityService.current === service,
                        ),
                    )
                    if (decision.allowed && canStart()) {
                        if (brain != null && !sandbox) runtime.emitFeedback(FeedbackEvent.SLOW_BRAIN_HANDOFF)
                        service.clearTaskOverlayForInitialCapture()
                        worker.start()
                        mode1.cancelPendingRun = null
                        receipt?.handoff()
                    } else {
                        val failure = Mode1LaunchFailure.fromPromotion(decision, fromVoice)
                        cancelPendingRun(failure)
                        showStatus(failure.summary)
                        refreshEmergencyStatus()
                    }
                } catch (error: Exception) {
                    failWorkerStartup(error)
                }
            }
        } catch (error: Exception) {
            failWorkerStartup(error)
        }
    }

    private fun awaitHumanIntervention(
        request: Mode1InterventionRequest,
        session: AntiDowngradeSessionController,
        sandbox: Boolean,
        interventionCoordinator: InterventionCoordinator,
        screenDecision: ScreenDecisionInteraction.Pending? = null,
        locale: Locale = runtime.interactionLocale(),
        tone: ControlTone = ControlTone.WARM,
        checkoutSpeech: String? = null,
        canSpeakClarification: () -> Boolean = { false },
    ): Mode1InterventionDecision {
        val pending = Mode1InterventionPrompt(request, sandbox)
        interventionCoordinator.preparePrompt()
        mode1.pendingIntervention = pending
        return try {
            if (!interventionCoordinator.isActive(session.state == SessionState.HALTED_USER_KILL)) {
                pending.decision.complete(Mode1InterventionDecision.Cancel)
                return Mode1InterventionDecision.Cancel
            }
            Mode1InterventionNotifier.publish(appContext, request)
            runtime.emitFeedback(FeedbackEvent.INTERVENTION_REQUIRED)
            val isCurrent = {
                mode1.pendingIntervention === pending && !pending.decision.isDone &&
                    interventionCoordinator.isActive(session.state == SessionState.HALTED_USER_KILL)
            }
            fun completeFromVoice(choice: Mode1InterventionDecision) {
                if (!isCurrent()) return
                val controller = currentRunControllerOrNull()
                if (controller != null && controller.isForegroundSafely()) {
                    mainHandler.post { controller.submitInterventionDecision(pending, choice) }
                } else {
                    pending.decision.complete(choice)
                }
            }
            if (screenDecision != null) {
                runtime.speakScreenDecisionProposal(pending, screenDecision, locale, tone, isCurrent) { choice ->
                    completeFromVoice(choice)
                }
            } else if (request is Mode1InterventionRequest.Clarification) {
                if (!sandbox && canSpeakClarification()) {
                    val spoken = OverlayVoiceRelayController.clampClarification(request.question)
                    runtime.overlayVoiceRelay.startClarificationRelay(
                        rawQuestion = spoken,
                        onVoiceAnswer = { answer ->
                            if (!isCurrent()) return@startClarificationRelay
                            runtime.overlayVoiceRelay.speakShortAck("好，已收到")
                            completeFromVoice(Mode1InterventionDecision.ClarificationAnswer(answer))
                        },
                        onEmergencyStop = {
                            emergencyStopBus.triggerKill(EmergencyStopSource.FLOATING_PILL)
                        },
                    )
                } else {
                    val question = VoicePromptPolicy.clarificationDisplayText(request.question, request.options, locale)
                    val spoken = MarsLocalizedCopy.clarification(question, locale, tone)
                    runtime.speakTaskProgress(Kind.CLARIFY, spoken, locale = locale) {
                        isCurrent() && canSpeakClarification()
                    }
                }
            }
            if (checkoutSpeech != null) {
                runtime.speakTaskProgress(Kind.BLOCKER, checkoutSpeech, locale = locale, preformatted = true, immediateLocal = true) {
                    mode1.pendingIntervention === pending && !pending.decision.isDone && runtime.canSpeakCheckout()
                }
            } else if (!sandbox && (request is Mode1InterventionRequest.PaymentAuthHandoff || request is Mode1InterventionRequest.CheckoutReview) &&
                runtime.canSpeakCheckout()
            ) {
                runtime.overlayVoiceRelay.speakGateOrTerminalCue("已到结算页，请指纹确认")
            }
            Mode1InterventionCountdown.start(pending)
            mode1.activeService?.refreshTaskOverlay()
            mainHandler.post { currentRunControllerOrNull()?.renderIntervention(pending) }
            interventionCoordinator.awaitDecision(pending) {
                session.state == SessionState.HALTED_USER_KILL
            }
        } finally {
            Mode1InterventionCountdown.finish(pending)
            mode1.pendingIntervention = null
            runtime.stopOverlayVoiceRelay()
            if (screenDecision != null) runtime.stopScreenDecisionSpeech(pending)
            mode1.activeService?.refreshTaskOverlay()
            Mode1InterventionNotifier.cancel(appContext)
            val decision = if (interventionCoordinator.isActive(session.state == SessionState.HALTED_USER_KILL)) {
                pending.decision.getNow(interventionCoordinator.lastDecision)
            } else {
                Mode1InterventionDecision.Cancel
            }
            mainHandler.post {
                if (mode1.activeSession !== session || mode1.pendingIntervention != null) return@post
                renderedInterventionRef = null
                renderedInterventionCheckoutAck = false
                val ui = currentUiActivityOrNull() ?: return@post
                currentTaskPanelsOrNull()?.clearIntervention()
                ui.timelineSection.clearLiveIntervention(
                    resume = interventionCoordinator.shouldResumeInterventionUi(decision),
                )
                runCatching { ui.mode1RunController }.getOrNull()?.refreshEmergencyStatus()
            }
        }
    }

    private fun speakTaskEvent(event: Mode1TaskEvent, locale: Locale, canSpeak: () -> Boolean) {
        val line = when (event) {
            is Mode1TaskEvent.PaymentAuthRequired -> Line.PAYMENT
            is Mode1TaskEvent.Completed -> Line.DONE
            is Mode1TaskEvent.Halted -> {
                if (event.emergencyKilled) return
                when {
                    event.reason == MODE1_LLM_TIMEOUT -> Line.NETWORK
                    event.reason.startsWith(Mode1HumanIntervention.STATUS_CANCELLED_BY_USER) ||
                        event.reason == "ENDED_BY_USER" -> Line.CANCELLED
                    else -> Line.PAUSED
                }
            }
            else -> return
        }
        val kind = if (line == Line.DONE) Kind.REPLY else Kind.BLOCKER
        runtime.speakTaskProgress(kind, MarsLocalizedCopy.text(line, locale), locale = locale, canSpeak = canSpeak)
    }

    fun ensurePendingInterventionRendered() {
        val pending = mode1.pendingIntervention ?: return
        if (pending.decision.isDone || emergencyStopBus.isKilled()) return
        val ui = ownedUiActivityOrNull() ?: return
        if (renderedInterventionRef === pending &&
            renderedInterventionCheckoutAck == pending.checkoutAcknowledged &&
            ui.timelineSection.isShowingLiveIntervention()
        ) {
            ui.timelineSection.scrollToLatest()
            val req = pending.request
            if (req is Mode1InterventionRequest.Clarification && req.options.isNotEmpty()) {
                ui.hideSoftKeyboard()
                ui.window.decorView.post { if (!ui.isDestroyed) ui.hideSoftKeyboard() }
            }
            return
        }
        renderIntervention(pending)
    }

    fun renderIntervention(pending: Mode1InterventionPrompt) {
        if (mode1.pendingIntervention !== pending || pending.decision.isDone || emergencyStopBus.isKilled()) return
        val ui = ownedUiActivityOrNull() ?: return
        val panels = currentTaskPanelsOrNull() ?: return
        renderedInterventionRef = pending
        renderedInterventionCheckoutAck = pending.checkoutAcknowledged
        // Keep screen awake during hands-free voice clarification so TTS + mic relay never stalls on screen lock.
        val keepAwakeForVoice = pending.request is Mode1InterventionRequest.Clarification && !pending.sandbox
        setTaskScreenOn(keepAwakeForVoice)
        val controls = panels.showIntervention(
            pending = pending,
            onOpenTargetApp = {
                if (mode1.pendingIntervention !== pending || pending.decision.isDone || emergencyStopBus.isKilled()) {
                    return@showIntervention
                }
                val targetPkg = pending.request.targetPackage.trim()
                val liveUi = ownedUiActivityOrNull()
                val launched = if (liveUi != null && !pending.sandbox && targetPkg.isNotEmpty() && targetPkg != ownPackageName) {
                    runCatching {
                        val intent = liveUi.packageManager.getLaunchIntentForPackage(targetPkg)?.apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        } ?: return@runCatching false
                        liveUi.startActivity(intent)
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                if (!launched && !pending.sandbox) {
                    val backUi = ownedUiActivityOrNull()
                    val movedToBack = backUi != null && runCatching { backUi.moveTaskToBack(true) }.getOrDefault(false)
                    if (!movedToBack) {
                        currentTaskPanelsOrNull()?.showInterventionFeedback("请手动切换至目标应用完成验证。")
                        return@showIntervention
                    }
                }
                pending.acknowledgeCheckout()
                mode1.activeService?.refreshTaskOverlay()
                renderIntervention(pending)
            },
            onDecision = { decision ->
                submitInterventionDecision(pending, decision)
            },
            checkoutAcknowledged = pending.checkoutAcknowledged,
        )
        if (runtime.elderCare) {
            ui.showCareConversation()
            enlargeCareIntervention(controls)
        }
        ui.timelineSection.showLiveIntervention(controls, pending.request.checkoutAnnouncement != null)
        val req = pending.request
        if (req is Mode1InterventionRequest.Clarification && req.options.isNotEmpty()) {
            ui.hideSoftKeyboard()
            ui.window.decorView.post { if (!ui.isDestroyed) ui.hideSoftKeyboard() }
        }
        refreshEmergencyStatus()
        refreshAuditIfVisibleSafely()
    }

    internal fun isActivityForeground(): Boolean = ownedUiActivityOrNull() != null && isForegroundSafely()

    internal fun submitInterventionDecisionFromOverlay(
        pending: Mode1InterventionPrompt,
        decision: Mode1InterventionDecision?,
    ): Boolean {
        val action = Mode1OverlayInterventionPolicy.decisionAction(
            prompt = pending,
            decision = decision,
            controllerForeground = isForegroundSafely(),
        )
        if (mode1.pendingIntervention !== pending || pending.decision.isDone || emergencyStopBus.isKilled()) {
            submitInterventionFeedbackIfUiAlive("本次确认已结束，请查看 Abel 中的任务状态。")
            return false
        }
        return when (action) {
            Mode1OverlayDecisionAction.NoOp -> false
            Mode1OverlayDecisionAction.AcknowledgeCheckout -> {
                pending.acknowledgeCheckout()
                if (ownedUiActivityOrNull() != null) renderIntervention(pending)
                mode1.activeService?.refreshTaskOverlay()
                true
            }
            is Mode1OverlayDecisionAction.Submit -> submitInterventionDecision(
                pending = pending,
                decision = action.decision,
                returnToBackground = action.returnToBackground,
            )
        }
    }

    private fun submitInterventionDecision(
        pending: Mode1InterventionPrompt,
        decision: Mode1InterventionDecision,
        returnToBackground: Boolean = decision is Mode1InterventionDecision.ClarificationAnswer ||
            decision == Mode1InterventionDecision.AuthDoneResume,
    ): Boolean {
        if (mode1.pendingIntervention !== pending || pending.decision.isDone || emergencyStopBus.isKilled()) {
            submitInterventionFeedbackIfUiAlive("本次确认已结束，请查看 Abel 中的任务状态。")
            return false
        }
        val ui = ownedUiActivityOrNull()
        if (returnToBackground && !pending.sandbox && ui != null) {
            // This is best effort only. The decision must still be delivered if the task is already
            // backgrounded or an OEM blocks moveTaskToBack().
            runCatching { ui.moveTaskToBack(true) }
        }
        if (!pending.decision.complete(decision)) {
            submitInterventionFeedbackIfUiAlive("本次确认已结束，请查看 Abel 中的任务状态。")
            return false
        }
        renderedInterventionRef = null
        renderedInterventionCheckoutAck = false
        val endsTask = decision == Mode1InterventionDecision.Cancel || decision == Mode1InterventionDecision.AuthDoneFinish
        if (ui != null) {
            val panels = currentTaskPanelsOrNull()
            if (endsTask) {
                panels?.showInterventionFeedback("正在结束任务…")
            } else {
                setTaskScreenOn(true)
                panels?.showInterventionFeedback("已提交确认。")
            }
            panels?.clearIntervention()
            ui.timelineSection.clearLiveIntervention(resume = !endsTask)
        }
        mode1.activeService?.refreshTaskOverlay()
        return true
    }

    private fun submitInterventionFeedbackIfUiAlive(message: String) {
        if (ownedUiActivityOrNull() == null) return
        currentTaskPanelsOrNull()?.showInterventionFeedback(message)
    }

    private fun awaitLoopDecision(
        pause: TaskLoopPause,
        session: AntiDowngradeSessionController,
        lease: GuiExecutionLease.Token,
        service: Mode1AccessibilityService,
        sandbox: Boolean,
    ): TaskLoopDecision {
        val pending = Mode1LoopPrompt(pause, sandbox)
        val runState = mode1
        synchronized(runState) {
            if (runState.runLease !== lease) return TaskLoopDecision.END
            runState.pendingLoop = pending
        }
        return try {
            pending.awaitLoopDecision(emergencyStopBus) {
                if (session.state == SessionState.HALTED_USER_KILL ||
                    (!sandbox && service.taskPause?.taskId != lease.sessionId)
                ) {
                    pending.decision.complete(TaskLoopDecision.END)
                } else {
                    runtime.taskHandler.post {
                        currentRunControllerOrNull()?.renderLoopPause(pending)
                        service.refreshTaskOverlay()
                    }
                    runtime.emitFeedback(FeedbackEvent.INTERVENTION_REQUIRED)
                    if (!sandbox && !runtime.voiceOrchestrator.isVoiceAudioActive() && !emergencyStopBus.isKilled()) {
                        fun completeLoopFromVoice(choice: TaskLoopDecision) {
                            if (runState.runLease !== lease || runState.pendingLoop !== pending ||
                                pending.decision.isDone || emergencyStopBus.isKilled()
                            ) return
                            val controller = currentRunControllerOrNull()
                            if (choice == TaskLoopDecision.CONTINUE && controller != null && controller.isForegroundSafely()) {
                                mainHandler.post {
                                    if (runState.submitLoopDecision(lease.sessionId, pending, choice, emergencyStopBus)) {
                                        currentUiActivityOrNull()?.let { runCatching { it.moveTaskToBack(true) } }
                                        controller.clearLoopPause()
                                        service.refreshTaskOverlay()
                                    }
                                }
                            } else if (runState.submitLoopDecision(lease.sessionId, pending, choice, emergencyStopBus)) {
                                mainHandler.post {
                                    controller?.clearLoopPause()
                                    service.refreshTaskOverlay()
                                }
                            }
                        }
                        runtime.overlayVoiceRelay.startLoopPauseRelay(
                            rawPrompt = pause.message.ifBlank { "页面好像卡住了，说继续还是结束任务？" },
                            onContinue = { completeLoopFromVoice(TaskLoopDecision.CONTINUE) },
                            onEnd = { completeLoopFromVoice(TaskLoopDecision.END) },
                        )
                    }
                }
            }
        } finally {
            runtime.stopOverlayVoiceRelay()
            runState.clearPendingLoop(pending)
            runtime.taskHandler.post {
                if (runState.runLease === lease && runState.pendingLoop == null) {
                    currentRunControllerOrNull()?.clearLoopPause()
                }
                service.refreshTaskOverlay()
            }
        }
    }

    fun renderLoopPause(pending: Mode1LoopPrompt) {
        val lease = mode1.runLease ?: return
        if (mode1.pendingLoop !== pending || pending.decision.isDone || emergencyStopBus.isKilled()) return
        val ui = ownedUiActivityOrNull() ?: return
        val panels = currentTaskPanelsOrNull() ?: return
        setTaskScreenOn(false)
        if (runtime.elderCare) ui.showCareConversation()
        val handleChoice: (TaskLoopDecision) -> Unit = { choice ->
            val liveUi = ownedUiActivityOrNull()
            if (liveUi != null && mode1.runLease === lease && mode1.pendingLoop === pending &&
                !pending.decision.isDone && !emergencyStopBus.isKilled()
            ) {
                val movedToBack = pending.sandbox ||
                    runCatching { liveUi.moveTaskToBack(true) }.getOrDefault(false)
                if (choice == TaskLoopDecision.CONTINUE && !pending.sandbox && !movedToBack) {
                    renderLoopPause(pending)
                    currentTaskPanelsOrNull()?.showInterventionFeedback("无法返回当前任务页面，请重试。")
                } else if (mode1.submitLoopDecision(lease.sessionId, pending, choice, emergencyStopBus)) {
                    if (choice == TaskLoopDecision.CONTINUE && !emergencyStopBus.isKilled()) {
                        currentTaskPanelsOrNull()?.showEvent("继续当前任务")
                        setTaskScreenOn(true)
                    } else if (choice == TaskLoopDecision.END) {
                        currentTaskPanelsOrNull()?.showInterventionFeedback("正在结束任务…")
                    }
                    clearLoopPause()
                    mode1.activeService?.refreshTaskOverlay()
                }
            }
        }
        panels.showLoopPause(pending.pause, handleChoice, runtime.elderCare)
        ui.timelineSection.showLiveLoopPause(pending.pause, handleChoice)
        refreshEmergencyStatus()
        refreshAuditIfVisibleSafely()
    }

    fun clearLoopPause() {
        val ui = ownedUiActivityOrNull() ?: return
        currentTaskPanelsOrNull()?.clearLoopPause()
        ui.timelineSection.clearLiveLoopPause()
    }

    private fun requireMode1Accessibility(service: Mode1AccessibilityService) {
        if (!service.isBound) {
            throw Mode1TaskOrchestrator.Halt(MODE1_ACCESSIBILITY_DISCONNECTED)
        }
    }

    private fun approvalTargetText(snapshot: Mode1AccessibilityObserver.TargetSnapshot, proposal: ActionProposal): String {
        fun labels(node: PrunedNode): List<String> {
            val original = snapshot.nodes[node.nodeId]
            return if (original != null) {
                listOfNotNull(original.text?.toString(), original.contentDescription?.toString())
            } else {
                listOfNotNull(node.text, node.contentDescription)
            }
        }
        val target = proposal.nodeId?.let(snapshot.surface::nodeById)
        val point = proposal.gestureStart(target?.bounds)
        val allCovering = if (point != null) {
            (snapshot.surface.nodes + snapshot.surface.localRiskNodes)
                .filter { it.bounds.contains(point.first, point.second) }
        } else {
            listOfNotNull(target)
        }
        val collected = buildList {
            if (target != null) addAll(labels(target))
            allCovering.forEach { addAll(labels(it)) }
        }.filter { it.isNotBlank() }.distinct()
        return collected.joinToString("\n")
    }

    private fun enlargeCareIntervention(view: android.view.View) {
        when (view) {
            is android.widget.TextView -> {
                view.textSize = 23f
                if (view.isClickable) view.minHeight = appContext.dp(52)
            }
            is android.view.ViewGroup -> (0 until view.childCount).forEach { enlargeCareIntervention(view.getChildAt(it)) }
        }
    }

    fun createSession(
        service: Mode1AccessibilityService,
        actuator: InputActuator = service.inputActuator,
    ): AntiDowngradeSessionController {
        stopLocalRun()
        val session = AntiDowngradeSessionController.mode1(service.screenObserver, actuator)
        mode1.activeService = service
        mode1.activeSession = session
        emergencyStopBus.bindSession(session)
        return session
    }

    fun resetEmergencyAndSession() {
        val previous = mode1.activeSession
        val priorHalt = previous?.state == SessionState.HALTED_USER_KILL
        val oldSessionStillHalted = priorHalt && previous?.start()?.state == SessionState.HALTED_USER_KILL
        stopLocalRun()
        emergencyStopBus.reset()
        voiceOrchestrator.conversationMemory.clear()
        val service = Mode1AccessibilityService.current
        if (mode1.runThread != null) {
            currentSandboxPanelOrNull()?.showRunStatus("急停已重置 · 正在收尾")
        } else if (service == null) {
            currentSandboxPanelOrNull()?.showRunStatus("急停已重置，请启用无障碍服务后新建会话")
        } else {
            createSession(service)
            currentSandboxPanelOrNull()?.showRunStatus(if (oldSessionStillHalted) {
                "旧会话 HALTED_USER_KILL · 新会话已创建"
            } else {
                "急停已重置 · 新会话已创建"
            })
        }
        refreshEmergencyStatus()
    }

    fun stopLocalRun() {
        mode1.activeService?.taskPause?.end()
        mode1.pendingLoop?.decision?.complete(TaskLoopDecision.END)
        mode1.pendingIntervention?.decision?.complete(Mode1InterventionDecision.Cancel)
        val pendingCancel = mode1.clearPendingCallbacksForStop()
        pendingCancel?.invoke()
        mode1.runThread?.interrupt()
        mode1.activeSession?.let { session ->
            session.kill()
            if (mode1.runThread == null) completeLocalRun(session)
        }
    }

    fun completeLocalRun(session: AntiDowngradeSessionController) {
        emergencyStopBus.unbindSession(session)
        mode1.activeSession = null
        mode1.activeService = null
        mode1.runThread = null
        mode1.runLease = null
        mode1.progress = null
        mode1.timelineTask = null
        mode1.clearPendingLaunchCallbacks()
    }

    fun postTaskCapsulePhase(session: AntiDowngradeSessionController, phase: TaskCapsulePhase) {
        mainHandler.post {
            if (mode1.activeSession === session && mode1.runThread != null &&
                !emergencyStopBus.isKilled() && session.state != SessionState.HALTED_USER_KILL) {
                EmergencyStopForegroundService.publishTaskPhase(phase)
            }
        }
    }

    fun postTaskScreenOn(session: AntiDowngradeSessionController, enabled: Boolean) {
        mainHandler.post {
            if (mode1.activeSession === session) {
                currentRunControllerOrNull()?.setTaskScreenOn(enabled && !emergencyStopBus.isKilled() && session.state != SessionState.HALTED_USER_KILL)
            }
        }
    }

    fun finishTaskCapsule(outcome: TaskCapsulePhase.Outcome) {
        finishTaskCapsule(TaskCapsulePhase.Finished(outcome))
    }

    fun finishTaskCapsule(phase: TaskCapsulePhase) {
        setTaskScreenOn(false)
        EmergencyStopForegroundService.publishTaskPhase(phase)
    }

    fun setTaskScreenOn(enabled: Boolean) {
        taskScreenOn = enabled
        if (!enabled) EmergencyStopForegroundService.setKeepScreenOn(false)
        refreshTaskScreenOnFallback()
    }

    fun refreshTaskScreenOnFallback() {
        val ui = ownedUiActivityOrNull()
        if (ui == null) {
            if (!taskScreenOn) EmergencyStopForegroundService.setKeepScreenOn(false)
            return
        }
        if (taskScreenOn && !emergencyStopBus.isKilled() &&
            !EmergencyStopForegroundService.setKeepScreenOn(true)
        ) {
            ui.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            ui.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}

internal fun Mode1RunState.clearPendingLaunchCallbacks() {
    traceSteeringAccepted = null
    cancelPendingRun = null
}

internal fun Mode1RunState.clearPendingCallbacksForStop(): (() -> Unit)? {
    val pendingCancel = cancelPendingRun
    cancelPendingRun = null
    traceSteeringAccepted = null
    return pendingCancel
}

internal object Mode1UiHostPolicy {
    fun <T : Any> resolveCurrent(current: T?, fallback: T?, isDestroyed: (T) -> Boolean): T? {
        val candidate = current ?: fallback ?: return null
        return candidate.takeUnless(isDestroyed)
    }

    fun <T : Any> liveOwnedHost(current: T?, owned: T?, isDestroyed: (T) -> Boolean): T? {
        if (current == null || owned == null || current !== owned) return null
        return current.takeUnless(isDestroyed)
    }

    fun <T : Any> dispatchCurrent(
        current: T?,
        fallback: T?,
        isDestroyed: (T) -> Boolean,
        action: (T) -> Unit,
    ): Boolean {
        val host = resolveCurrent(current, fallback, isDestroyed) ?: return false
        action(host)
        return true
    }

    fun <T : Any> dispatchOwned(
        current: T?,
        owned: T?,
        isDestroyed: (T) -> Boolean,
        action: (T) -> Unit,
    ): Boolean {
        val host = liveOwnedHost(current, owned, isDestroyed) ?: return false
        action(host)
        return true
    }
}

internal object Mode1SandboxPolicy {
    private const val L2_TARGET_MARKER = "v2-sandbox-l2-target"
    private const val SANDBOX_BUTTON_CLASS = "android.widget.Button"
    private const val GESTURE_DEADLINE_NANOS = 2_000_000_000L

    fun sandboxTarget(surface: ObservedSurface): PrunedNode? = surface.nodes.singleOrNull {
        it.contentDescription == L2_TARGET_MARKER && it.className == SANDBOX_BUTTON_CLASS &&
            it.clickable && !it.sensitive && it.bounds.width > 0 && it.bounds.height > 0
    }

    fun localProposal(
        surface: ObservedSurface,
        sessionId: String,
        expectedPackage: String,
        nowNanos: Long,
    ): ActionProposal? {
        if (surface.packageName != expectedPackage) return null
        val target = sandboxTarget(surface) ?: return null
        return ActionProposal(
            UUID.randomUUID().toString(),
            sessionId,
            surface.captureId,
            nowNanos + GESTURE_DEADLINE_NANOS,
            ActionKind.PAY,
            nodeId = target.nodeId,
            expectedSurfaceFingerprint = surface.surfaceFingerprint,
        )
    }
}

internal fun Mode1RunState.clearPendingLoop(pending: Mode1LoopPrompt) {
    synchronized(this) {
        if (pendingLoop === pending) pendingLoop = null
    }
}

internal fun Mode1RunState.submitLoopDecision(
    taskId: String,
    pending: Mode1LoopPrompt,
    choice: TaskLoopDecision,
    emergencyStopBus: EmergencyStopBus,
): Boolean {
    val lease = runLease?.takeIf { it.sessionId == taskId } ?: return false
    val generation = lease.generation ?: return false
    return emergencyStopBus.withDispatchGuard(generation) {
        synchronized(this) {
            // The prompt object identifies this exact pause within the current task.
            if (runLease !== lease || pendingLoop !== pending || !pending.decision.complete(choice)) {
                return@synchronized false
            }
            pendingLoop = null
            if (choice == TaskLoopDecision.CONTINUE) progress?.resume()
            true
        }
    } == true
}

internal fun Mode1LoopPrompt.awaitLoopDecision(
    emergencyStopBus: EmergencyStopBus,
    onWaiting: () -> Unit,
): TaskLoopDecision {
    val stop: (EmergencyStopSource) -> Unit = { decision.complete(TaskLoopDecision.END) }
    emergencyStopBus.addKillHook(stop)
    try {
        if (emergencyStopBus.isKilled()) decision.complete(TaskLoopDecision.END)
        if (!decision.isDone) onWaiting()
        return decision.get()
    } finally {
        emergencyStopBus.removeKillHook(stop)
        decision.complete(TaskLoopDecision.END)
    }
}

private val PAUSE_BOUNDARY_CODES = setOf(
    Mode1UserPause.PAUSED, Mode1UserPause.ENDED, "SURFACE_CHANGED",
    ACTION_EXECUTION_REFUSED, "LAUNCH_APP_FAILED", "INITIAL_NAVIGATION_REFUSED", Mode1HumanHandoff.REQUIRED,
)

internal fun canRestoreMode1Pause(outcome: TaskRunResult, paused: Boolean, taskActive: () -> Boolean): Boolean =
    paused && !outcome.completed && !outcome.securityBlocked &&
        outcome.haltedReason?.substringBefore(" ·") in PAUSE_BOUNDARY_CODES && taskActive()

internal class Mode1TransientDriftRetry(private val delayMs: Long) {
    private var retries = 0

    fun awaitRetry(
        outcome: TaskRunResult,
        targetDrift: Boolean,
        remainingSteps: Int,
        canContinue: () -> Boolean,
        onRetry: () -> Unit,
    ): Boolean {
        if (outcome.haltedReason?.substringBefore(" ·") != ACTION_EXECUTION_REFUSED ||
            outcome.securityBlocked || !targetDrift || retries >= 2 || remainingSteps <= 0 || !canContinue()
        ) return false

        retries++
        onRetry()
        if (delayMs > 0L &&
            !InterruptibleWait.sleep(delayMs, isCancelled = { !canContinue() })
        ) return false
        return canContinue()
    }
}

internal const val MODE1_ACCESSIBILITY_DISCONNECTED = "MODE1_ACCESSIBILITY_DISCONNECTED"
internal const val MODE1_INITIAL_CAPTURE_UNAVAILABLE = "MODE1_INITIAL_CAPTURE_UNAVAILABLE"
internal const val MODE1_INITIAL_CAPTURE_GUIDANCE =
    "暂时无法读取当前界面。请返回目标应用后重试。如果仍无法读取，请在无障碍设置中关闭后重新开启 Abel 服务。"

internal fun mode1AccessibilityGuidance(haltedReason: String?): String? = when (haltedReason) {
    MODE1_ACCESSIBILITY_DISCONNECTED ->
        "Abel 无障碍服务已断开。请打开无障碍设置并开启 Abel 服务。如果已开启，请关闭后重新开启，再发起任务。"
    MODE1_INITIAL_CAPTURE_UNAVAILABLE -> MODE1_INITIAL_CAPTURE_GUIDANCE
    else -> null
}

internal data class Mode1LaunchFailure(
    val phase: TaskCardPhase,
    val summary: String,
    val accessibilityRecovery: Boolean = false,
) {
    companion object {
        fun failed(summary: String) = Mode1LaunchFailure(TaskCardPhase.FAILED, summary)

        fun cancelled(fromVoice: Boolean = false, summary: String? = null) = Mode1LaunchFailure(
            TaskCardPhase.CANCELLED,
            summary ?: if (fromVoice) "任务启动已取消 · 语音通话已结束" else "任务启动已取消。",
        )

        fun stopped() = Mode1LaunchFailure(TaskCardPhase.EMERGENCY_STOPPED, "急停已触发，任务未启动。")

        fun accessibility() = Mode1LaunchFailure(
            TaskCardPhase.FAILED, checkNotNull(mode1AccessibilityGuidance(MODE1_ACCESSIBILITY_DISCONNECTED)),
            accessibilityRecovery = true,
        )

        fun fromPromotion(decision: SlowBrainLaunchDecision, fromVoice: Boolean): Mode1LaunchFailure =
            when (decision.kind) {
                SlowBrainLaunchDecisionKind.ALLOW -> cancelled(fromVoice)
                SlowBrainLaunchDecisionKind.CANCEL_EMERGENCY_STOP -> stopped()
                SlowBrainLaunchDecisionKind.CANCEL_LEFT_FOREGROUND -> cancelled(summary = decision.failureMessage)
                SlowBrainLaunchDecisionKind.CANCEL_OVERLAY_NOT_PROMOTED ->
                    failed(decision.failureMessage ?: "前台急停服务启动失败")
                SlowBrainLaunchDecisionKind.CANCEL_ACCESSIBILITY_DISCONNECTED -> accessibility()
            }
    }
}

internal class Mode1LaunchReceipt(
    private val taskId: String,
    private val sessionId: String,
    private val persist: (sessionId: String, kind: ChatMessageKind, messageId: String, summary: String, cardJson: String) -> Unit,
) {
    private val closed = AtomicBoolean(false)

    fun finish(failure: Mode1LaunchFailure, trace: List<ExecutionTraceEvent>? = null) {
        if (!closed.compareAndSet(false, true)) return
        val cardJson = StrictJsonCodec.encode(buildMap {
            put("steps", 0)
            put("phase", failure.phase.name)
            trace?.let { put(ExecutionTraceArchive.KEY, ExecutionTraceArchive.fields(it)) }
        })
        persist(sessionId, ChatMessageKind.TASK_CARD, taskId, failure.summary, cardJson)
    }

    /** The first hop finished locally or the worker now owns the terminal receipt. */
    fun handoff() {
        closed.set(true)
    }
}

internal fun TaskRuntime.mode1LaunchReceipt(taskId: String, chatSessionId: String?): Mode1LaunchReceipt? =
    chatSessionId?.let { sessionId ->
        Mode1LaunchReceipt(taskId, sessionId) { targetSession, kind, messageId, summary, cardJson ->
            appendChatReply(targetSession, summary, kind, cardJson = cardJson, messageId = messageId)
        }
    }

internal data class UncaughtMode1Failure(
    val errorType: String,
    val auditStatus: String,
    val userSummary: String,
    val haltDiagnostic: String? = null,
)

private fun logUncaughtMode1Failure(failure: UncaughtMode1Failure, steps: Int) {
    MarsDiagLog.mode1UncaughtFailure(failure.errorType, steps, failure.auditStatus)
    val diagnostic = failure.haltDiagnostic ?: return
    Log.w("V2Mode1Task", "event=UNCAUGHT_HALT errorType=${failure.errorType} $diagnostic")
}

internal fun classifyUncaughtMode1Failure(
    error: Exception?,
    stopped: Boolean,
    cancelled: Boolean,
): UncaughtMode1Failure {
    val rawType = error?.javaClass?.simpleName?.take(32)
        ?.takeIf { it.isNotEmpty() && it.all { ch -> ch.isLetterOrDigit() || ch == '_' } } ?: "Unknown"
    if (stopped) return UncaughtMode1Failure(rawType, "HALTED_USER_KILL", "急停已触发，设备任务已停止。")
    if (cancelled) return UncaughtMode1Failure(rawType, Mode1UserPause.ENDED, "任务已结束。")
    if (error is Mode1TaskOrchestrator.Halt) {
        val guidance = mode1AccessibilityGuidance(error.reason)
        val invalidProtocol = error.reason == "ACTION_PROTOCOL_INVALID"
        val source = error.stackTrace.firstOrNull {
            it.fileName == "Mode1TaskOrchestrator.kt" || it.fileName == "Mode1RunController.kt" ||
                it.fileName == "Mode1RunAdapter.kt"
        }
        val diagnostic = buildString {
            val reason = if (guidance != null || invalidProtocol) error.reason else "UNCLASSIFIED"
            append("haltReason=").append(reason)
            if (source != null && source.lineNumber > 0) {
                append(" origin=").append(source.fileName).append(':').append(source.lineNumber)
            }
        }
        if (guidance != null) return UncaughtMode1Failure(rawType, error.reason, guidance, diagnostic)
        if (invalidProtocol) {
            return UncaughtMode1Failure(rawType, error.reason, "模型返回的设备动作格式无效，请重试。", diagnostic)
        }
        return UncaughtMode1Failure(rawType, "TASK_FAILED_$rawType", "设备任务异常停止。", diagnostic)
    }
    var cursor: Throwable? = error
    var depth = 0
    while (cursor != null && depth++ < 8) {
        if (cursor is SocketTimeoutException || cursor is TimeoutException || cursor is IOException) {
            return UncaughtMode1Failure(rawType, MODE1_LLM_TIMEOUT, MODE1_LLM_TIMEOUT_MESSAGE)
        }
        cursor = cursor.cause
    }
    return UncaughtMode1Failure(rawType, "TASK_FAILED_$rawType", "设备任务异常停止。")
}

internal data class InterventionTimeoutRecovery(val summary: String, val prompt: String?)

internal fun interventionTimeoutRecovery(
    haltedReason: String?,
    goal: String,
    timedOutRequest: Mode1InterventionRequest?,
    superseded: Boolean = false,
): InterventionTimeoutRecovery? {
    val reason = haltedReason?.substringBefore(" ·")
    val checkoutTimedOut = reason == "L2_APPROVAL_REFUSED" && timedOutRequest is Mode1InterventionRequest.CheckoutReview
    if (superseded || (reason != Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT && !checkoutTimedOut)) return null

    val prompt = goal.takeIf(String::isNotBlank)
    val step = timedOutRequest?.step?.takeIf { it > 0 }
    val context = when (timedOutRequest) {
        is Mode1InterventionRequest.Clarification -> timedOutRequest.question
        is Mode1InterventionRequest.CheckoutReview -> timedOutRequest.summary
        is Mode1InterventionRequest.PaymentAuthHandoff -> timedOutRequest.reasonSummary
        null -> null
    }?.replace(Regex("\\s+"), " ")?.trim()?.take(120)?.trimEnd('。', '？', '！')
    val summary = buildString {
        append("等待回复超时，设备已安全暂停。本次执行已结束。")
        if (step != null) append("停在第 ${step} 步。")
        if (!context.isNullOrBlank()) append("待确认内容：$context。")
        if (timedOutRequest is Mode1InterventionRequest.PaymentAuthHandoff ||
            timedOutRequest is Mode1InterventionRequest.CheckoutReview
        ) {
            append("请先到目标应用核对订单和付款状态，确认仍需操作后再重新发起。")
        } else {
            append("请核对目标页面，再按原目标重新发起或调整指令。")
        }
    }
    return InterventionTimeoutRecovery(summary, prompt)
}

private val SHOPPING_SEARCH_GOAL_HINTS = Regex("""(?:美团|外卖|京东|饿了么|淘宝|拼多多|盒马|闪购)""")

private val SKELETON_SKIP_MODAL_TERMS = Regex(
    """允许|拒绝|始终允许|确认订单|立即支付|确认支付|收银台|验证码|密码|我知道了|关闭|取消|确定|登录""",
)

internal fun isTransientLoadingSkeleton(
    surface: ObservedSurface,
    prevSurface: ObservedSurface?,
): Boolean {
    if (PostActionSurfaceWaiter.isBodyPlaceholderSkeleton(surface)) return true
    if (prevSurface == null || surface.packageName != prevSurface.packageName) return false
    val currCount = surface.nodes.size
    if (currCount !in 1..8) return false
    if (prevSurface.nodes.size <= currCount) return false
    if (prevSurface.nodes.size < 10 && prevSurface.nodes.size < currCount + 4) return false
    if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) return false
    if (surface.nodes.any { it.editable || it.scrollable || it.sensitive || it.checkable || it.checked }) {
        return false
    }
    return surface.nodes.none { node ->
        listOfNotNull(node.text, node.contentDescription).any { label ->
            label.isNotBlank() && SKELETON_SKIP_MODAL_TERMS.containsMatchIn(label)
        }
    }
}
