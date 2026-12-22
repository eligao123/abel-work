package org.mobileagent.v2.app

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.mobileagent.v2.app.analyst.AnalystCommand
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.fastbrain.FastBrainRouteContext
import org.mobileagent.v2.app.fastbrain.FirstHopPlan
import org.mobileagent.v2.app.fastbrain.SlowBrainHandoffRequest
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationRejection
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.app.orchestration.SemanticIntentRouter
import org.mobileagent.v2.app.research.WebResearchAppFallback
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper
import org.mobileagent.v2.app.voice.VoiceDispatchAttempt
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.WindowSecurityState

internal data class VoiceTaskReadinessInput(
    val emergencyStopped: Boolean,
    val dispatcherCurrent: Boolean,
    val callCurrent: Boolean,
    val accessibilityConnected: Boolean,
    val activityResumed: Boolean,
    val preLaunchedPackage: String?,
    val mode1FirstHopInFlight: Boolean,
    val mode1RunThreadActive: Boolean,
    val sandboxScanning: Boolean,
    val guiLeaseOwner: GuiExecutionLease.Owner?,
)

internal enum class WorkbenchTaskRoute {
    MODE1_FAST_FIRST_HOP,
    MODE1_DEVICE_DISPATCH,
    BACKGROUND_TASK,
}

internal enum class PrepareLaunchGate {
    PROCEED,
    CANCELLED,
    DEVICE_CONTROL_BLOCKED,
}

internal object MainTaskDispatchPolicy {
    fun guiOwner(sandbox: Boolean): GuiExecutionLease.Owner =
        if (sandbox) GuiExecutionLease.Owner.SANDBOX_DEMO else GuiExecutionLease.Owner.MODE1_TASK

    fun guiRejectionMessage(emergencyStopped: Boolean): String =
        if (emergencyStopped) "HALTED_USER_KILL · 请先重置急停" else GuiExecutionLease.BUSY_MESSAGE

    fun voiceTaskReadiness(input: VoiceTaskReadinessInput): VoiceDispatchAttempt = when {
        input.emergencyStopped -> VoiceDispatchAttempt.EMERGENCY_STOPPED
        !input.dispatcherCurrent || !input.callCurrent || !input.accessibilityConnected ||
            (!input.activityResumed && input.preLaunchedPackage.isNullOrBlank()) ->
            VoiceDispatchAttempt.CHANNEL_UNAVAILABLE
        input.mode1FirstHopInFlight || input.mode1RunThreadActive || input.sandboxScanning ||
            input.guiLeaseOwner != null -> VoiceDispatchAttempt.TASK_BUSY
        else -> VoiceDispatchAttempt.ACCEPTED
    }

    fun workbenchRoute(task: OrchestrationTask): WorkbenchTaskRoute = when (task) {
        is OrchestrationTask.Mode1 ->
            if (task.runFastBrainFirstHop) WorkbenchTaskRoute.MODE1_FAST_FIRST_HOP
            else WorkbenchTaskRoute.MODE1_DEVICE_DISPATCH
        else -> WorkbenchTaskRoute.BACKGROUND_TASK
    }

    fun prepareLaunchGate(
        canStart: Boolean,
        sandbox: Boolean,
        emergencyStopped: Boolean,
        deviceControlRejection: OrchestrationRejection?,
    ): PrepareLaunchGate = when {
        !canStart -> PrepareLaunchGate.CANCELLED
        !sandbox && !emergencyStopped && deviceControlRejection != null -> PrepareLaunchGate.DEVICE_CONTROL_BLOCKED
        else -> PrepareLaunchGate.PROCEED
    }

    fun initialLaunchDecision(emergencyStopped: Boolean, activityResumed: Boolean): SlowBrainLaunchDecision =
        SlowBrainLaunchGuard.evaluateInitialDispatch(emergencyStopped, activityResumed)
}

internal interface MainTaskDispatchHost {
    fun isUiAlive(): Boolean
    fun isActivityResumed(): Boolean
    fun isSandboxScanning(): Boolean
    fun currentMode1TaskDispatcher(): MainTaskDispatchCoordinator?
    fun showTaskEvent(message: String)
    fun showSandboxRunStatus(message: String)
    fun appendTimelineEvent(message: String)
    fun clearTimeline()
    fun showAccessibilityRecoveryGuidance()
    fun refreshDispatchHeader()
    fun refreshDispatchAuditIfVisible()
    fun reloadChatTimeline()
    fun completeTimelineRetryRouting(message: ChatMessage, routed: Boolean)
    fun timelineRetryRouteAllowed(): Boolean
    fun moveTaskToBackForScreenRisk(generation: Any)
    fun canPromoteEmergencyService(): Boolean
    fun ensureEmergencyStopForegroundService()
    fun lastCloudSettings(): EncryptedConfigStore.CloudSettings
    fun setLastCloudSettings(settings: EncryptedConfigStore.CloudSettings)
    fun mode1Controller(): Mode1RunController
    fun developerToolsEnabled(): Boolean
    fun auditFallbackPackageName(): String
}

internal class MainTaskDispatchCoordinator(
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val elapsedClock: Clock,
    private val host: MainTaskDispatchHost,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
) {
    val voiceTaskDispatcher = VoiceDeviceTaskDispatcher(::voiceTaskReadiness, ::tryDispatchVoiceDeviceTask)

    fun voiceTaskReadiness(request: SlowBrainHandoffRequest, isCurrentCall: () -> Boolean): VoiceDispatchAttempt =
        MainTaskDispatchPolicy.voiceTaskReadiness(
            VoiceTaskReadinessInput(
                emergencyStopped = emergencyStopBus.isKilled(),
                dispatcherCurrent = runtime.voiceTaskDispatcher.get() === voiceTaskDispatcher,
                callCurrent = isCurrentCall(),
                accessibilityConnected = runtime.accessibilityConnected(),
                activityResumed = host.isActivityResumed(),
                preLaunchedPackage = request.preLaunchedPackage,
                mode1FirstHopInFlight = runtime.mode1.firstHopInFlight,
                mode1RunThreadActive = runtime.mode1.runThread != null,
                sandboxScanning = host.isSandboxScanning(),
                guiLeaseOwner = runtime.guiLease.currentOwner(),
            ),
        )

    fun tryDispatchVoiceDeviceTask(
        request: SlowBrainHandoffRequest,
        isCurrentCall: () -> Boolean,
    ): VoiceDispatchAttempt = tryDispatchDeviceTask(request, isCurrentCall, fromVoice = true)

    fun tryDispatchDeviceTask(
        request: SlowBrainHandoffRequest,
        canStart: () -> Boolean,
        fromVoice: Boolean,
        onAccepted: () -> Unit = {},
    ): VoiceDispatchAttempt {
        val admission = CompletableFuture<VoiceDispatchAttempt>()
        val reserve = Runnable {
            if (admission.isDone) return@Runnable
            if (canStart() && !emergencyStopBus.isKilled() && runtime.deviceControlRejection() != null) {
                admission.complete(VoiceDispatchAttempt.CHANNEL_UNAVAILABLE)
                return@Runnable
            }
            val readiness = voiceTaskReadiness(request, canStart)
            if (readiness != VoiceDispatchAttempt.ACCEPTED) {
                if (admission.complete(readiness) && runtime.voiceTaskDispatcher.get() === voiceTaskDispatcher) {
                    host.showTaskEvent(readiness.speechHint)
                }
                return@Runnable
            }
            val lease = runtime.guiLease.tryAcquire(GuiExecutionLease.Owner.MODE1_TASK, UUID.randomUUID().toString())
            if (lease == null) {
                val failure = if (emergencyStopBus.isKilled()) VoiceDispatchAttempt.EMERGENCY_STOPPED
                else VoiceDispatchAttempt.TASK_BUSY
                admission.complete(failure)
                host.showTaskEvent(failure.speechHint)
                return@Runnable
            }
            if (!admission.complete(VoiceDispatchAttempt.ACCEPTED)) {
                runtime.guiLease.release(lease)
                return@Runnable
            }
            onAccepted()
            runFirstHop(lease, request.chatSessionId) { receipt ->
                prepareSlowBrainLaunch(
                    lease = lease,
                    goal = request.effectiveGoal,
                    sandbox = false,
                    handoffRequest = request,
                    preStartBanner = request.handoffMessage.takeIf { request.preLaunchedPackage != null },
                    isFastBrainHandoff = request.preLaunchedPackage != null,
                    fromVoice = fromVoice,
                    canStart = canStart,
                    receipt = receipt,
                )
            }
        }
        if (Looper.myLooper() === mainHandler.looper) {
            reserve.run()
        } else if (!mainHandler.post(reserve)) {
            return VoiceDispatchAttempt.CHANNEL_UNAVAILABLE
        }
        return try {
            admission.get(1, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            admission.complete(VoiceDispatchAttempt.CHANNEL_UNAVAILABLE)
            admission.join()
        } catch (_: InterruptedException) {
            admission.complete(VoiceDispatchAttempt.CHANNEL_UNAVAILABLE)
            Thread.currentThread().interrupt()
            admission.join()
        }
    }

    fun startCloudTask(
        goal: String,
        sandbox: Boolean,
        attachment: ChatAttachment? = null,
        retry: ChatMessage? = null,
    ) {
        if (sandbox) return startMode1CloudTask(goal, sandbox = true, chatSessionId = null)
        val generation = emergencyStopBus.dispatchGeneration()
        if (generation == null) {
            if (retry == null) host.showTaskEvent(guiRejectionMessage())
            else host.completeTimelineRetryRouting(retry, routed = false)
            return
        }
        val isCurrent = { emergencyStopBus.dispatchGeneration() === generation }
        val screenRiskPreviousPage = attachment == null && SemanticIntentRouter.isScreenRiskRequest(goal.trim())
        val departingWindowId = if (screenRiskPreviousPage && runtime.accessibilityConnected()) {
            val windowId = runtime.screenRiskWindowId()
            host.moveTaskToBackForScreenRisk(generation)
            windowId
        } else null
        runtime.runChatIo {
            var routed = false
            try {
                if (!host.isUiAlive() || !isCurrent()) return@runChatIo
                if (retry != null && (runtime.activeChatSessionId != retry.sessionId || !host.timelineRetryRouteAllowed())) {
                    return@runChatIo
                }
                val sessionId = retry?.sessionId ?: runCatching { runtime.chatSessionId() }.getOrElse {
                    mainHandler.post {
                        if (host.isUiAlive() && isCurrent()) host.appendTimelineEvent("会话存储暂不可用，请稍后再试。")
                    }
                    return@runChatIo
                }
                val analystInput = AnalystCommand.matches(goal)
                val isCurrentTurn = { isCurrent() && (!analystInput || runtime.activeChatSessionId == sessionId) }
                runtime.routeWorkbenchInput(
                    goal, sessionId, isCurrentTurn, attachment,
                    screenRiskPreviousPage = screenRiskPreviousPage,
                    screenRiskDepartingWindowId = departingWindowId,
                ) { decision -> dispatchWorkbenchTask(sessionId, decision) }
                routed = true
            } catch (error: RuntimeException) {
                if (retry == null) throw error
                Log.w("V2Timeline", "Could not route the timeline retry", error)
            } finally {
                if (retry != null) host.completeTimelineRetryRouting(retry, routed)
            }
        }
    }

    fun openWebResearchInApp(query: String, sessionId: String) {
        val generation = emergencyStopBus.dispatchGeneration() ?: return host.showTaskEvent(guiRejectionMessage())
        val decision = WebResearchAppFallback.dispatch(query, sessionId) {
            emergencyStopBus.dispatchGeneration() === generation && runtime.activeChatSessionId == sessionId
        } ?: return
        dispatchWorkbenchTask(sessionId, decision)
    }

    fun dispatchWorkbenchTask(sessionId: String, decision: OrchestrationDecision.Dispatch) {
        val task = decision.task
        when (MainTaskDispatchPolicy.workbenchRoute(task)) {
            WorkbenchTaskRoute.MODE1_FAST_FIRST_HOP, WorkbenchTaskRoute.MODE1_DEVICE_DISPATCH -> {
                runtime.taskHandler.post {
                    if (!decision.canDispatch()) return@post
                    val target = host.currentMode1TaskDispatcher()
                    if (target == null || runtime.activeChatSessionId != sessionId) {
                        runtime.appendChatReply(sessionId, "当前会话已切换或离开前台，设备任务已取消。", usage = decision.displayUsage)
                        return@post
                    }
                    if (MainTaskDispatchPolicy.workbenchRoute(task) == WorkbenchTaskRoute.MODE1_FAST_FIRST_HOP) {
                        target.startMode1CloudTask(
                            (task as OrchestrationTask.Mode1).request.originalGoal,
                            sandbox = false,
                            chatSessionId = sessionId,
                        )
                    } else {
                        val mode1 = task as OrchestrationTask.Mode1
                        val admission = target.tryDispatchDeviceTask(
                            mode1.request.copy(chatSessionId = sessionId), decision.canDispatch, fromVoice = false,
                        ) {
                            runtime.appendChatReply(sessionId, decision.reply, usage = decision.displayUsage)
                        }
                        if (admission != VoiceDispatchAttempt.ACCEPTED) {
                            runtime.appendChatReply(sessionId, admission.speechHint, usage = decision.displayUsage)
                        }
                    }
                }
            }
            WorkbenchTaskRoute.BACKGROUND_TASK -> {
                val denied = runtime.startVoiceBackgroundTask(task, decision.canDispatch, sessionId)
                val reply = denied?.message ?: if (task is OrchestrationTask.WebResearch) {
                    "已在后台开始查找公开资料，结果会保存到这次会话。"
                } else decision.reply
                runtime.appendChatReply(sessionId, reply, usage = decision.displayUsage)
            }
        }
    }

    fun startMode1CloudTask(goal: String, sandbox: Boolean, chatSessionId: String?) {
        fun showFailure(message: String) {
            host.showTaskEvent(message)
            if (chatSessionId != null) runtime.appendChatReply(chatSessionId, message)
        }
        if (runtime.mode1.runThread != null || host.isSandboxScanning() || runtime.mode1.firstHopInFlight) {
            showFailure("请等待当前任务或采集结束")
            return
        }
        val initialDecision = MainTaskDispatchPolicy.initialLaunchDecision(emergencyStopBus.isKilled(), host.isActivityResumed())
        if (!initialDecision.allowed) {
            showFailure(initialDecision.failureMessage ?: SlowBrainLaunchGuard.REASON_LEFT_FOREGROUND)
            return
        }
        val lease = runtime.guiLease.tryAcquire(guiOwner(sandbox), UUID.randomUUID().toString())
            ?: return showFailure(guiRejectionMessage())
        try {
            if (!sandbox && host.canPromoteEmergencyService()) host.ensureEmergencyStopForegroundService()
        } catch (error: RuntimeException) {
            runtime.guiLease.release(lease)
            Log.w("V2Mode1Task", "Initial foreground promotion failed: ${error.javaClass.simpleName}")
            val failure = Mode1LaunchFailure.failed("控机服务启动失败，请稍后重试")
            runtime.mode1LaunchReceipt(lease.sessionId, chatSessionId)?.finish(failure)
            host.showTaskEvent(failure.summary)
            return
        }
        runFirstHop(lease, chatSessionId) { receipt ->
            if (sandbox) return@runFirstHop prepareSlowBrainLaunch(lease, goal, sandbox = true, preStartBanner = null)
            if (runtime.voiceOrchestrator.currentUiState().isActive) runtime.voiceOrchestrator.stopSession("external_app_handoff")
            val latestSurface = Mode1AccessibilityService.current?.screenObserver?.latestTargets?.surface
            runCatching { runtime.fastBrainBootstrapScanner.bootstrapIfNeeded() }.onFailure {
                Log.w("V2Mode1Task", "FastBrain bootstrap failed: ${it.javaClass.simpleName}")
            }
            if (!runtime.guiLease.isHeld(lease) || !host.isUiAlive()) return@runFirstHop null
            val routeContext = FastBrainRouteContext(
                tainted = false,
                isFlagSecureWindow = latestSurface?.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED,
                activePackageName = latestSurface?.packageName,
                guiLeaseToken = lease,
            )
            when (val plan = runtime.fastBrainFirstHopCoordinator.evaluateFirstHop(goal, routeContext)) {
                is FirstHopPlan.CompletedZeroToken, is FirstHopPlan.BlockedHardStop -> {
                    runtime.recordDeviceFirstHop(goal, plan, chatSessionId)
                    recordFastBrainLocalAudit(plan)
                    val banner = plan.timelineBanner
                    if (chatSessionId != null) runtime.appendChatReply(chatSessionId, banner)
                    receipt?.handoff()
                    val showResult: () -> Unit = {
                        host.clearTimeline()
                        val displayBanner = HumanReadableCopyMapper.formatPaymentApproval(banner, host.developerToolsEnabled())
                        host.showTaskEvent(displayBanner)
                        host.appendTimelineEvent(banner)
                        host.reloadChatTimeline()
                        host.refreshDispatchAuditIfVisible()
                        host.refreshDispatchHeader()
                    }
                    showResult
                }
                is FirstHopPlan.ProceedToSlowBrain -> prepareSlowBrainLaunch(
                    lease = lease,
                    goal = plan.handoffRequest.effectiveGoal,
                    sandbox = false,
                    preStartBanner = plan.timelineBanner.takeIf { plan.wasFastBrainHandoff },
                    isFastBrainHandoff = plan.wasFastBrainHandoff,
                    handoffRequest = plan.handoffRequest.copy(chatSessionId = chatSessionId),
                    receipt = receipt,
                )
            }
        }
    }

    fun guiOwner(sandbox: Boolean): GuiExecutionLease.Owner = MainTaskDispatchPolicy.guiOwner(sandbox)

    fun guiRejectionMessage(): String = MainTaskDispatchPolicy.guiRejectionMessage(emergencyStopBus.isKilled())

    fun runFirstHop(
        lease: GuiExecutionLease.Token,
        chatSessionId: String?,
        prepare: (Mode1LaunchReceipt?) -> (() -> Unit)?,
    ) {
        val receipt = runtime.mode1LaunchReceipt(lease.sessionId, chatSessionId)
        fun cancellation() = if (emergencyStopBus.dispatchGeneration() !== lease.generation) Mode1LaunchFailure.stopped()
        else Mode1LaunchFailure.cancelled()
        fun showFailure(failure: Mode1LaunchFailure) {
            receipt?.finish(failure)
            if (host.isUiAlive()) {
                host.showTaskEvent(failure.summary)
                if (failure.accessibilityRecovery) host.showAccessibilityRecoveryGuidance()
            }
        }

        runtime.mode1.firstHopLease.set(lease)
        try {
            host.refreshDispatchHeader()
            runtime.runIo {
                var posted = false
                try {
                    val onReady = try {
                        runtime.awaitRecovered()
                        if (!host.isUiAlive() || !runtime.guiLease.isHeld(lease)) return@runIo
                        prepare(receipt) ?: return@runIo
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@runIo
                    } catch (error: Exception) {
                        Log.w("V2Mode1Task", "Task preparation failed: ${error.javaClass.simpleName}")
                        val reportFailure: () -> Unit = {
                            showFailure(Mode1LaunchFailure.failed("任务首跳异常，请稍后重试"))
                        }
                        reportFailure
                    }
                    posted = runtime.taskHandler.post {
                        runtime.mode1.firstHopLease.compareAndSet(lease, null)
                        try {
                            if (!host.isUiAlive() || !runtime.guiLease.isHeld(lease)) receipt?.finish(cancellation())
                            else onReady()
                        } catch (error: Exception) {
                            Log.w("V2Mode1Task", "Task launch callback failed: ${error.javaClass.simpleName}")
                            showFailure(Mode1LaunchFailure.failed("启动控机任务失败，请稍后重试"))
                        } finally {
                            if (runtime.mode1.runLease !== lease) runtime.guiLease.release(lease)
                            if (host.isUiAlive()) host.refreshDispatchHeader()
                        }
                    }
                    if (!posted) receipt?.finish(Mode1LaunchFailure.failed("控机任务暂时无法调度，请稍后重试"))
                } finally {
                    if (!posted) {
                        runtime.mode1.firstHopLease.compareAndSet(lease, null)
                        runtime.guiLease.release(lease)
                        receipt?.finish(cancellation())
                        mainHandler.post { if (host.isUiAlive()) host.refreshDispatchHeader() }
                    }
                }
            }
        } catch (error: Exception) {
            runtime.mode1.firstHopLease.compareAndSet(lease, null)
            runtime.guiLease.release(lease)
            Log.w("V2Mode1Task", "Task dispatch failed: ${error.javaClass.simpleName}")
            showFailure(Mode1LaunchFailure.failed("控机任务暂时无法调度，请稍后重试"))
            host.refreshDispatchHeader()
        }
    }

    fun prepareSlowBrainLaunch(
        lease: GuiExecutionLease.Token,
        goal: String,
        sandbox: Boolean,
        preStartBanner: String?,
        isFastBrainHandoff: Boolean = false,
        fromVoice: Boolean = false,
        canStart: () -> Boolean = { true },
        handoffRequest: SlowBrainHandoffRequest? = null,
        receipt: Mode1LaunchReceipt? = null,
    ): () -> Unit {
        val loaded = runCatching { runtime.config.load() }
        return launch@{
            fun showFailure(failure: Mode1LaunchFailure) {
                receipt?.finish(failure)
                preStartBanner?.let(host::showTaskEvent)
                host.showTaskEvent(failure.summary)
            }
            val emergencyStopped = emergencyStopBus.isKilled()
            val deviceRejection = if (!sandbox && !emergencyStopped) runtime.deviceControlRejection() else null
            when (MainTaskDispatchPolicy.prepareLaunchGate(
                canStart = canStart(),
                sandbox = sandbox,
                emergencyStopped = emergencyStopped,
                deviceControlRejection = deviceRejection,
            )) {
                PrepareLaunchGate.CANCELLED -> {
                    showFailure(Mode1LaunchFailure.cancelled(fromVoice = fromVoice))
                    return@launch
                }
                PrepareLaunchGate.DEVICE_CONTROL_BLOCKED -> {
                    showFailure(Mode1LaunchFailure.failed(deviceRejection?.message ?: "设备控机通道不可用"))
                    return@launch
                }
                PrepareLaunchGate.PROCEED -> Unit
            }
            val settings = loaded.getOrElse { error ->
                Log.w("V2Mode1Task", "Task settings read failed: ${error.javaClass.simpleName}")
                showFailure(Mode1LaunchFailure.failed("无法读取加密设置"))
                return@launch
            }
            host.setLastCloudSettings(settings)
            if (settings.taskStepLimit == 0L) {
                showFailure(Mode1LaunchFailure.failed("STEP_BUDGET_EXHAUSTED · 单任务步数上限为 0"))
                return@launch
            }
            val key = settings.apiKey ?: run {
                showFailure(Mode1LaunchFailure.failed("请在设置与体检中保存 API Key"))
                return@launch
            }
            val slowBrainTimeoutNanos = when {
                CloudSlowBrainProtocol.isThinkingModel(settings.model) ||
                    settings.reasoningEffort == ReasoningEffort.MEDIUM || settings.reasoningEffort == ReasoningEffort.HIGH ->
                    THINKING_SLOW_BRAIN_TIMEOUT_NANOS
                else -> DEFAULT_SLOW_BRAIN_TIMEOUT_NANOS
            }
            val brain = runCatching {
                HttpsCloudSlowBrain(
                    endpointUrl = settings.baseUrl,
                    model = settings.model,
                    apiKey = key,
                    clock = elapsedClock,
                    reasoningEffort = settings.reasoningEffort,
                    emergencyKilled = emergencyStopBus::isKilled,
                    maxCallTimeoutNanos = slowBrainTimeoutNanos,
                    stepDiagnostics = { Log.w("V2Mode1Task", it) },
                )
            }.getOrElse { error ->
                Log.w("V2Mode1Task", "Task model settings invalid: ${error.javaClass.simpleName}")
                showFailure(Mode1LaunchFailure.failed("云端慢脑设置无效"))
                return@launch
            }
            launchTask(
                settings = settings,
                brain = brain,
                goal = goal,
                sandbox = sandbox,
                preStartBanner = preStartBanner,
                isFastBrainHandoff = isFastBrainHandoff,
                fromVoice = fromVoice,
                canStart = canStart,
                handoffRequest = handoffRequest,
                slowBrainTimeoutNanos = slowBrainTimeoutNanos,
                reservedLease = lease,
                receipt = receipt,
            )
        }
    }

    fun startLocalApproval() {
        launchTask(host.lastCloudSettings(), null, "", sandbox = true)
    }

    fun launchTask(
        settings: EncryptedConfigStore.CloudSettings,
        brain: SlowBrainBackend?,
        goal: String,
        sandbox: Boolean,
        preStartBanner: String? = null,
        isFastBrainHandoff: Boolean = false,
        fromVoice: Boolean = false,
        canStart: () -> Boolean = { true },
        handoffRequest: SlowBrainHandoffRequest? = null,
        slowBrainTimeoutNanos: Long = DEFAULT_SLOW_BRAIN_TIMEOUT_NANOS,
        reservedLease: GuiExecutionLease.Token? = null,
        receipt: Mode1LaunchReceipt? = null,
    ) {
        fun showStatus(message: String) {
            if (brain == null) host.showSandboxRunStatus(message)
            else {
                host.showTaskEvent(message)
                host.appendTimelineEvent(message)
            }
        }
        fun showLaunchFailure(failure: Mode1LaunchFailure) {
            receipt?.finish(failure)
            showStatus(failure.summary)
            if (failure.accessibilityRecovery) host.showAccessibilityRecoveryGuidance()
        }
        if (runtime.mode1.runThread != null || host.isSandboxScanning() || runtime.mode1.firstHopInFlight) {
            return showLaunchFailure(Mode1LaunchFailure.failed("请等待当前任务或采集结束"))
        }
        if (runtime.refreshAccessibilityBindingState() != AccessibilityHealthChecker.State.CONNECTED) {
            return showLaunchFailure(Mode1LaunchFailure.accessibility())
        }
        val service = Mode1AccessibilityService.current?.takeIf { it.isBound }
            ?: return showLaunchFailure(Mode1LaunchFailure.accessibility())
        val lease = reservedLease ?: runtime.guiLease.tryAcquire(guiOwner(sandbox), UUID.randomUUID().toString())
            ?: return showLaunchFailure(
                if (emergencyStopBus.isKilled()) Mode1LaunchFailure.stopped()
                else Mode1LaunchFailure.failed(guiRejectionMessage()),
            )
        try {
            val generation = lease.generation
            if (generation == null || !runtime.guiLease.isHeld(lease)) {
                return showLaunchFailure(
                    if (emergencyStopBus.isKilled()) Mode1LaunchFailure.stopped()
                    else Mode1LaunchFailure.cancelled(),
                )
            }
            if (!canStart()) return showLaunchFailure(Mode1LaunchFailure.cancelled(fromVoice = fromVoice))
            host.mode1Controller().startTaskWorker(
                settings, brain, goal, sandbox, preStartBanner, isFastBrainHandoff, fromVoice, canStart,
                handoffRequest, slowBrainTimeoutNanos, lease, generation, service, receipt, ::showStatus,
            )
        } catch (error: Exception) {
            Log.w("V2Mode1Task", "Task worker setup failed: ${error.javaClass.simpleName}")
            showLaunchFailure(Mode1LaunchFailure.failed("启动控机任务失败，请稍后重试"))
        } finally {
            if (runtime.mode1.runLease !== lease) runtime.guiLease.release(lease)
        }
    }

    private fun recordFastBrainLocalAudit(plan: FirstHopPlan) {
        runCatching {
            val nowMs = System.currentTimeMillis()
            val sessionId = "fastbrain-${UUID.randomUUID().toString().take(8)}"
            val audit = when (plan) {
                is FirstHopPlan.CompletedZeroToken -> AuditSnapshotTuple(
                    gateStatus = "FAST_BRAIN_0_TOKEN",
                    sessionStatus = "COMPLETED",
                    executed = true,
                    summary = plan.timelineBanner.take(160),
                    detail = "${plan.routeResult.reasonCode} · ${plan.summary}".take(200),
                )
                is FirstHopPlan.BlockedHardStop -> AuditSnapshotTuple(
                    gateStatus = if (plan.requiresL2Approval) "FAST_BRAIN_L2_BLOCKED" else "FAST_BRAIN_DENIED",
                    sessionStatus = plan.reasonCode,
                    executed = false,
                    summary = plan.timelineBanner.take(160),
                    detail = plan.blockMessage.take(200),
                )
                is FirstHopPlan.ProceedToSlowBrain -> return
            }
            val packageName = plan.routeResult.metadata["package_name"] ?: host.auditFallbackPackageName()
            runtime.audit.append(
                record = AuditLogStore.Record(
                    sessionId = sessionId,
                    step = 1,
                    timestampMs = nowMs,
                    packageName = packageName,
                    rawBytes = 0,
                    dehydratedBytes = 0,
                    gate1Status = audit.gateStatus,
                    gate1Ms = 0L,
                    slowBrainCalled = false,
                    promptTokens = 0L,
                    completionTokens = 0L,
                    detail = audit.detail,
                    actionSummary = audit.summary,
                ),
                sessionStatus = audit.sessionStatus,
                actionExecuted = audit.executed,
                summary = audit.summary,
                updatedAtMs = nowMs,
            )
        }
    }

    private data class AuditSnapshotTuple(
        val gateStatus: String,
        val sessionStatus: String,
        val executed: Boolean,
        val summary: String,
        val detail: String,
    )
}
