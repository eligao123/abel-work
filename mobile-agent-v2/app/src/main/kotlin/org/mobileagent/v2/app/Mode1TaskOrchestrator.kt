package org.mobileagent.v2.app

import org.mobileagent.v2.app.fastbrain.PurchasePreparation
import org.mobileagent.v2.app.model.TokenUsageSnapshot

import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.mobileagent.v2.app.fastbrain.DeviceEnvironmentProfile
import org.mobileagent.v2.app.world.WorldTransitionCasStore
import org.mobileagent.v2.app.world.WorldTransitionRecorder
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.LedgerState
import org.mobileagent.v2.kernel.PolicyEngine
import org.mobileagent.v2.kernel.ReasoningRouteContext
import org.mobileagent.v2.kernel.ReasoningRouteDecision
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.SessionState
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.SignedActionToken
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TerminalHaltReason
import org.mobileagent.v2.spi.WindowSecurityState

internal const val DEFAULT_SLOW_BRAIN_TIMEOUT_NANOS = 60_000_000_000L
internal const val THINKING_SLOW_BRAIN_TIMEOUT_NANOS = 90_000_000_000L
internal const val MODE1_LLM_TIMEOUT = "LLM_TIMEOUT"

fun interface SurfaceCaptureProvider {
    fun capture(): Mode1Capture
}

fun interface L2ApprovalProvider {
    fun approve(sessionId: String, proposal: ActionProposal, actionSpecHash: String, ledger: DurableActionLedger): L2ApprovalResult?
}

data class TaskRunResult(
    val sessionId: String,
    val completed: Boolean,
    val haltedReason: String? = null,
    val summary: String? = null,
    val steps: Int = 0,
    val executedActions: Int = 0,
    val actionSummary: String? = null,
    val haltedStatus: String? = null,
    val securityBlocked: Boolean = false,
    val usage: TokenUsageSnapshot? = null,
)

/** A task owns one controller. Its local and cloud paths share both gates and the execution ledger. */
class Mode1TaskOrchestrator(
    private val captureProvider: SurfaceCaptureProvider,
    private val slowBrain: SlowBrainBackend?,
    private val budgetGuard: BudgetAndUsageGuard,
    private val session: AntiDowngradeSessionController,
    private val ledger: DurableActionLedger,
    private val gate1: Gate1TaintScanner = Gate1TaintScanner(),
    private val firewall: DehydrationFirewall = DehydrationFirewall(),
    private val gate2: Gate2ActionVerifier,
    private val approval: L2ApprovalProvider,
    private val emergencyKilled: () -> Boolean = { false },
    private val clock: Clock,
    private val auditLog: AuditLogStore? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val recaptureAfterApproval: SurfaceCaptureProvider = captureProvider,
    private val attestationTierProvider: (String, ActionProposal, String) -> String? = { _, _, _ -> null },
    private val fastAppLauncher: FastAppLauncher? = null,
    private val appResolver: InstalledAppResolver? = null,
    private val fallbackToPlannerOnFastPathUnavailable: Boolean = false,
    private val consolePackageName: String? = null,
    private val ownPackageName: String? = consolePackageName,
    private val isLauncherPackage: (String) -> Boolean = { false },
    private val leaveTaskConsole: () -> Boolean = { false },
    private val overlayPhase: (TaskCapsulePhase) -> Unit = {},
    private val hapticSink: HapticFeedbackSink = HapticFeedbackSink {},
    private val onL2Blocked: () -> Unit = {},
    private val policyEngine: PolicyEngine = PolicyEngine(),
    private val userLockedReasoningEffort: ReasoningEffort = ReasoningEffort.DEFAULT,
    private val onReasoningEffortRouted: (ReasoningRouteDecision, ReasoningEffort) -> Unit = { _, _ -> },
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val progress: (String) -> Unit = {},
    private val warn: (String) -> Unit = {},
    private val fastBrainCapabilitySummary: String? = null,
    private val initialLaunchedPackage: String? = null,
    private val onLoopPaused: (TaskLoopPause) -> TaskLoopDecision? = { null },
    private val onHumanIntervention: ((Mode1InterventionRequest) -> Mode1InterventionDecision)? = null,
    private val onTaskEvent: (Mode1TaskEvent) -> Unit = {},
    taskPlannerBackend: ((installedApps: List<String>) -> SlowBrainBackend)? = null,
    private val deviceEnvironmentProfile: DeviceEnvironmentProfile? = null,
    private val taskPlannerBackendWithEnvironment: ((List<String>, DeviceEnvironmentProfile?) -> SlowBrainBackend)? =
        taskPlannerBackend?.let { legacyBackend -> { apps, _ -> legacyBackend(apps) } },
    private val slowBrainTimeoutNanos: Long = DEFAULT_SLOW_BRAIN_TIMEOUT_NANOS,
    private val worldTransitionStore: WorldTransitionCasStore? = null,
    private val worldTransitionExecutor: Executor = WorldTransitionRecorder.backgroundExecutor,
    private val steeringInbox: TaskSteeringInbox? = null,
    private val onSilentBannerTolerated: () -> Unit = {},
    private val checkoutWindowSecurity: ((ObservedSurface) -> WindowSecurityState)? = null,
) {
    init {
        require(slowBrainTimeoutNanos > 0L) { "slowBrainTimeoutNanos must be positive" }
    }

    internal class Halt(val reason: String, val detail: String? = null, val securityBlocked: Boolean = false) : Exception(reason)
    private data class PreviousAction(val fingerprint: String, val summary: String)
    private sealed class DirectLaunchOutcome {
        data class TargetReady(val capture: Mode1Capture) : DirectLaunchOutcome()
        data class FallbackToPlanner(val capture: Mode1Capture, val detail: String) : DirectLaunchOutcome()
    }

    private fun clockMillis(): Long = clock.monotonicNanos() / 1_000_000L

    private fun BudgetAndUsageGuard.GuardResult.timedOut(): Boolean =
        haltReason == TerminalHaltReason.BUDGET_EXHAUSTED &&
            (detail == "slow brain timeout" || detail?.contains("deadline expired", ignoreCase = true) == true)

    private fun timeoutDetail(startedAtNanos: Long): String {
        val elapsedSec = TimeUnit.NANOSECONDS.toSeconds((clock.monotonicNanos() - startedAtNanos).coerceAtLeast(0L))
        val limitSec = TimeUnit.NANOSECONDS.toSeconds(slowBrainTimeoutNanos)
        return "请求超时（已等待 ${elapsedSec}s / 上限 ${limitSec}s）"
    }

    fun run(
        taskId: String,
        goal: String,
        maxSteps: Int = EncryptedConfigStore.DEFAULT_TASK_STEP_LIMIT.toInt(),
        sessionId: String = UUID.randomUUID().toString(),
        fastBrainCapabilitySummary: String? = this.fastBrainCapabilitySummary,
        initialLaunchedPackage: String? = this.initialLaunchedPackage,
        deviceEnvironmentSummary: String? = deviceEnvironmentProfile?.summaryLine(),
        purchasePreparation: Boolean = PurchasePreparation.matches(goal),
    ): TaskRunResult {
        require(goal.isNotBlank())
        return runSteps(
            taskId = taskId,
            sessionId = sessionId,
            maxSteps = maxSteps,
            goal = goal,
            local = null,
            fastBrainCapabilitySummary = fastBrainCapabilitySummary,
            initialLaunchedPackage = initialLaunchedPackage,
            deviceEnvironmentSummary = deviceEnvironmentSummary,
            purchasePreparation = purchasePreparation,
        )
    }

    fun runLocal(taskId: String, proposalProvider: (ObservedSurface) -> ActionProposal, sessionId: String = taskId): TaskRunResult =
        runSteps(taskId, sessionId, 1, "", proposalProvider)

    private fun checkRunning() {
        if (emergencyKilled() || session.state == SessionState.HALTED_USER_KILL || Thread.currentThread().isInterrupted) {
            session.kill()
            throw Halt("HALTED_USER_KILL")
        }
        if (session.state != SessionState.RUNNING) throw Halt(session.state.name)
    }

    private fun checkSurface(surface: ObservedSurface) {
        if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
            throw Halt("SURFACE_BLOCKED_FLAG_SECURE")
        }
        if (surface.mode != ExecutionMode.MODE_1_ACCESSIBILITY) throw Halt("PREFLIGHT_REJECTED")
    }

    private fun requireConfirmedWindowSecurityForHighRisk(surface: ObservedSurface) {
        when (surface.effectiveWindowSecurityState) {
            WindowSecurityState.CONFIRMED_SAFE -> Unit
            WindowSecurityState.SUSPECTED_PROTECTED -> throw Halt("SURFACE_BLOCKED_FLAG_SECURE")
            WindowSecurityState.UNKNOWN -> {
                progress("外部应用窗口无法核验 FLAG_SECURE，按安全红线已拦截本次 L2 高危动作")
                throw Halt(
                    "WINDOW_SECURITY_UNKNOWN_REFUSED",
                    "flag_secure_unverified",
                )
            }
        }
    }

    private fun emitHaptic(cue: HapticCue) {
        runCatching { hapticSink.emit(cue) }
    }

    private fun emitTaskEvent(event: Mode1TaskEvent) {
        runCatching { onTaskEvent(event) }
    }

    private fun requireL1AutoExecutionAllowed() {
        if (policyEngine.requiresHardwareApproval(RiskLevel.L1_LOW)) {
            throw Halt("L1_APPROVAL_REQUIRED", "mode=${policyEngine.currentMode.name}")
        }
    }

    private fun completeSession() {
        checkRunning()
        val state = session.finishMode1(SessionState.COMPLETED)
        if (state != SessionState.COMPLETED) throw Halt(state.name)
        emitHaptic(HapticCue.TASK_COMPLETED)
    }

    private fun runSteps(
        taskId: String,
        sessionId: String,
        maxSteps: Int,
        goal: String,
        local: ((ObservedSurface) -> ActionProposal)?,
        fastBrainCapabilitySummary: String? = null,
        initialLaunchedPackage: String? = null,
        deviceEnvironmentSummary: String? = null,
        purchasePreparation: Boolean = false,
    ): TaskRunResult {
        require(taskId.isNotBlank() && sessionId.isNotBlank() && maxSteps > 0)
        val purchaseBoundary = PurchasePreparation.plannerConstraint.takeIf { local == null && purchasePreparation }
        val frozenFastBrainSummary = fastBrainCapabilitySummary
            ?.replace(Regex("[\\r\\n]+"), " ")
            ?.trim()
            ?.take(200)
            ?.takeIf { it.isNotEmpty() }
        val environment = deviceEnvironmentProfile.takeIf { local == null }
        val frozenInstalledApps = environment?.installedAppLabels()
        auditLog?.startSession(sessionId, nowMillis())
        session.start()
        var executed = 0
        var consecutiveSurfaceChanges = 0
        var dynamicBannerTolerances = 0
        var recoveredFromSurfaceChange = false
        var nonEditableTextRecoveries = 0
        var appNotInstalledRecoveries = 0
        var consecutiveActionProtocolErrors = 0
        var retryingActionProtocol = false
        var uiDriftRetriesInStep = 0
        var lastUiDriftPackage: String? = null
        var softWarningNoted = false
        val history = ArrayDeque<String>()
        var previousAction: PreviousAction? = null
        var launchedPackage: String? = initialLaunchedPackage?.trim()?.takeIf { it.isNotEmpty() }
        val loopDetector = TaskLoopDetector()
        var previousStep: StepFingerprint? = null
        val paymentContext = PaymentContextTracker()
        var clarificationsAsked = 0
        var lastStepWasClarification = false
        var lastReportedExternalPackage: String? = null
        var foldedEarlierSteps = 0
        val foldedEarlierApps = LinkedHashSet<String>()
        var activePlan: Mode1TaskPlan? = null
        var prePlanAttempted = false
        val world = worldTransitionStore?.takeIf { local == null }?.let {
            WorldTransitionRecorder(it, worldTransitionExecutor, sessionId, taskId, gate1, firewall, warn)
        }
        if (local == null) emitTaskEvent(Mode1TaskEvent.Started(goal))
        environment?.let { progress("环境适配：${it.regionCode} · ${it.localeTag} · ${it.currencyCode}") }
        val supplementalConstraints = ArrayDeque<String>()
        for (step in 1..maxSteps) {
            var frame = AuditLogStore.Record(sessionId, step, nowMillis(), "", 0, 0, "UNSCANNED", 0, false)
            var ledgerId: String? = null
            var sessionStatus = "RUNNING"
            var summary: String? = null
            var actionExecuted = false
            var fastPathLaunched = false
            var loopPause: TaskLoopPause? = null
            var appendStep = true
            val stepPolicyNotes = mutableListOf<String>()
            val worldStep = world?.let { WorldTransitionRecorder.Step(step, clock.monotonicNanos()) }
            try {
                fun budgetSummary(): String =
                    "第 $step/$maxSteps 步 · 已耗 ${budgetGuard.snapshot(taskId).taskTokens} Token"

                fun recordHistory(entry: String) {
                    if (history.size == MAX_ACTION_HISTORY) {
                        history.removeFirst()
                        foldedEarlierSteps++
                        lastReportedExternalPackage?.let { pkg ->
                            if (foldedEarlierApps.size < 4) foldedEarlierApps.add(safePackageName(pkg))
                        }
                    }
                    history.addLast(entry)
                }

                fun captureAndScan(
                    captured: Mode1Capture? = null,
                    allowPaymentProtected: Boolean = false,
                ): Mode1Capture {
                    checkRunning()
                    val capture = captured ?: captureProvider.capture()
                    val surface = capture.surface
                    world?.flush(capture)
                    if (worldStep != null && worldStep.outcome == null && worldStep.proposal == null) {
                        worldStep.before = capture
                    }
                    frame = frame.copy(packageName = surface.packageName, rawBytes = capture.rawTextBytes.size)
                    checkRunning()
                    if (allowPaymentProtected &&
                        local == null &&
                        onHumanIntervention != null &&
                        paymentContext.inPaymentContext &&
                        surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED
                    ) {
                        if (surface.mode != ExecutionMode.MODE_1_ACCESSIBILITY) throw Halt("PREFLIGHT_REJECTED")
                        checkRunning()
                        return capture
                    }
                    checkSurface(surface)
                    val start = clock.monotonicNanos()
                    val decision = gate1.scan(surface, capture.rawTextBytes)
                    val refusal = decision.terminalReason
                    frame = frame.copy(gate1Status = if (refusal == null) "PASS" else "BLOCKED",
                        gate1Ms = (clock.monotonicNanos() - start) / 1_000_000)
                    refusal?.let { throw Halt(it.name, safeDetail(decision.blockDetail)) }
                    progress("Gate 1 通过 · 0 Token")
                    checkRunning()
                    return capture
                }

                fun recaptureAfterConsoleReturn(allowProtectedInPayment: Boolean): Mode1Capture {
                    val candidate = if (consolePackageName != null) {
                        val current = captureProvider.capture()
                        if (current.surface.packageName == consolePackageName) {
                            waitForSurfaceChange(current.surface, matchPackage = { it != consolePackageName })
                            captureProvider.capture()
                        } else {
                            current
                        }
                    } else {
                        captureProvider.capture()
                    }
                    return captureAndScan(candidate, allowPaymentProtected = allowProtectedInPayment)
                }

                fun tryRecoverUiDrift(
                    classification: Gate2RejectionClassification,
                    targetSurface: ObservedSurface,
                    targetProposal: ActionProposal,
                ): Boolean {
                    if (local != null ||
                        classification !is Gate2RejectionClassification.RecoverableUiDrift ||
                        uiDriftRetriesInStep >= MAX_UI_DRIFT_RETRIES ||
                        step >= maxSteps
                    ) {
                        return false
                    }
                    uiDriftRetriesInStep++
                    lastUiDriftPackage = targetSurface.packageName
                    recoveredFromSurfaceChange = true
                    previousStep = null
                    world?.recovered(worldStep, "UI_DRIFT_REPLAN")
                    val cleanNode = targetProposal.nodeId?.let(::safeDetail)?.take(48)?.ifBlank { null } ?: "-"
                    val cleanReason = safeDetail(classification.reason) ?: classification.subCode
                    val driftTag = "UI_DRIFT_REPLAN(${classification.subCode})"
                    recordHistory(
                        "$driftTag: step=第${step}步 action=${targetProposal.actionKind.name} " +
                            "node=$cleanNode reason=$cleanReason；目标控件已消失或界面发生瞬态漂移，请基于最新界面重新规划",
                    )
                    previousAction = PreviousAction(targetSurface.surfaceFingerprint, "$driftTag:$cleanNode")
                    frame = frame.copy(
                        actionId = targetProposal.actionId,
                        gate2Status = "REJECTED",
                        riskLevel = null,
                        detail = "$driftTag · step=第${step}步 | action=${targetProposal.actionKind.name} | " +
                            "node=$cleanNode | retry=$uiDriftRetriesInStep/$MAX_UI_DRIFT_RETRIES",
                    )
                    progress("界面瞬态漂移（${classification.subCode}），正在重抓并重规划（$uiDriftRetriesInStep/$MAX_UI_DRIFT_RETRIES）")
                    return true
                }

                fun handlePaymentAuthHandoff(
                    targetSurface: ObservedSurface,
                    reasonSummary: String,
                    actionSummary: String,
                ): TaskRunResult? {
                    worldStep?.outcome = "AUTH_REQUIRED"
                    paymentContext.enter(targetSurface)
                    auditLog?.updateTaskStatus(
                        sessionId,
                        Mode1HumanIntervention.STATUS_WAITING_HUMAN_AUTH,
                        reasonSummary,
                        nowMillis(),
                    )
                    overlayPhase(TaskCapsulePhase.AwaitingUser(step, "待你验证支付"))
                    progress("已暂停自动点击，等待您本人完成验证：$reasonSummary")
                    emitTaskEvent(Mode1TaskEvent.PaymentAuthRequired(step, targetSurface.packageName, reasonSummary))
                    val decision = checkNotNull(onHumanIntervention).invoke(
                        Mode1InterventionRequest.PaymentAuthHandoff(
                            step = step,
                            targetPackage = targetSurface.packageName,
                            reasonSummary = reasonSummary,
                            actionSummary = actionSummary,
                            budgetSummary = budgetSummary(),
                        ),
                    )
                    checkRunning()
                    when (decision) {
                        Mode1InterventionDecision.AuthDoneFinish -> {
                            completeSession()
                            sessionStatus = "COMPLETED"
                            summary = "已交由您完成支付/认证并结束任务（Agent 未代点付款，未伪造支付结果）"
                            frame = frame.copy(
                                actionSummary = actionSummary,
                                detail = "USER_CONFIRMED_HANDOFF_DONE · ${safeDetail(reasonSummary)}",
                            )
                            emitTaskEvent(Mode1TaskEvent.Completed(step, summary))
                            return TaskRunResult(
                                sessionId = sessionId,
                                completed = true,
                                summary = summary,
                                steps = step,
                                executedActions = executed,
                            )
                        }
                        Mode1InterventionDecision.AuthDoneResume -> {
                            overlayPhase(TaskCapsulePhase.Capturing(step))
                            val postAuth = recaptureAfterConsoleReturn(allowProtectedInPayment = true)
                            if (worldStep != null) worldStep.after = postAuth
                            val refreshed = postAuth.surface
                            if (PaymentAuthSurfaceDetector.isStillOnPaymentOrAuthSurface(refreshed, inPaymentFlow = true)) {
                                progress("返回检查发现页面仍处于支付/认证环节，已安全暂停以防误点")
                                throw Halt(
                                    Mode1HumanIntervention.STATUS_PAYMENT_AUTH_PENDING,
                                    "USER_AUTH_RETURNED_STILL_ON_PAYMENT_PAGE",
                                    securityBlocked = false,
                                )
                            }
                            paymentContext.clear()
                            if (PaymentAuthSurfaceDetector.isPaymentFlowSurface(refreshed)) {
                                paymentContext.enter(refreshed)
                            }
                            lastStepWasClarification = false
                            uiDriftRetriesInStep = 0
                            lastUiDriftPackage = null
                            loopDetector.reset()
                            recordHistory(
                                "step=$step action=HUMAN_AUTH_HANDOFF target=${safePackageName(targetSurface.packageName)} outcome=USER_VERIFIED_RESUMED",
                            )
                            frame = frame.copy(
                                actionSummary = actionSummary,
                                detail = "HUMAN_AUTH_HANDOFF_RESUMED · ${safeDetail(reasonSummary)}",
                            )
                            progress("已确认离开支付/认证页面，继续观察任务结果")
                            return null
                        }
                        Mode1InterventionDecision.TimedOut ->
                            throw Halt(
                                Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT,
                                "等待您完成支付/认证超时，已安全暂停",
                                securityBlocked = false,
                            )
                        Mode1InterventionDecision.Cancel,
                        is Mode1InterventionDecision.ClarificationAnswer ->
                            throw Halt(
                                Mode1HumanIntervention.STATUS_CANCELLED_BY_USER,
                                "用户取消支付/认证交接",
                                securityBlocked = false,
                            )
                    }
                }

                checkRunning()
                if (local == null && steeringInbox != null) {
                    val notes = if (step == maxSteps) steeringInbox.sealAndDrainSupplements()
                        else steeringInbox.drainSupplements()
                    for (constraint in notes) {
                        if (supplementalConstraints.size == TaskSteeringInbox.CAPACITY) supplementalConstraints.removeFirst()
                        supplementalConstraints.addLast(constraint)
                    }
                }
                if (local == null &&
                    step == 1 &&
                    !prePlanAttempted &&
                    taskPlannerBackendWithEnvironment != null &&
                    (purchaseBoundary != null || Mode1TaskPlanningPolicy.shouldDecompose(goal))
                ) {
                    prePlanAttempted = true
                    overlayPhase(TaskCapsulePhase.SlowBrain(0))
                    progress("正在理解任务并拆解执行计划…")
                    val installedApps = frozenInstalledApps
                        ?: runCatching { appResolver?.installedAppLabelsForPlanning() }.getOrNull().orEmpty()
                    val planner = taskPlannerBackendWithEnvironment.invoke(installedApps, environment)
                    val planningSurface = ObservedSurface(
                        captureId = "plan-$sessionId",
                        monotonicNanos = clock.monotonicNanos(),
                        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                        packageName = ownPackageName ?: BuildConfig.APPLICATION_ID,
                        viewportWidthPx = 1,
                        viewportHeightPx = 1,
                        isSecureFlagSuspected = false,
                        nodes = emptyList(),
                        surfaceFingerprint = "plan-$sessionId",
                    )
                    val plannerGoal = listOfNotNull(goal, purchaseBoundary).joinToString("\n")
                    val planStartedAt = clock.monotonicNanos()
                    val planGuard = budgetGuard.invokeWithBudget(
                        taskId = taskId,
                        surface = planningSurface,
                        prompt = if (supplementalConstraints.isEmpty()) plannerGoal else
                            plannerGoal + "\nUSER_SUPPLEMENTAL_CONSTRAINTS\n" + StrictJsonCodec.encode(supplementalConstraints.toList()),
                        backend = planner,
                        deadlineNanos = planStartedAt + slowBrainTimeoutNanos,
                    )
                    checkRunning()
                    if (!planGuard.accepted) {
                        when {
                            planGuard.timedOut() -> progress("任务预拆解${timeoutDetail(planStartedAt)}，直接进入逐步规划")
                            planGuard.haltReason == TerminalHaltReason.BUDGET_EXHAUSTED ->
                                throw Halt(TerminalHaltReason.BUDGET_EXHAUSTED.name, safeDetail(planGuard.detail))
                            else -> progress("任务预拆解跳过，直接进入逐步规划")
                        }
                    } else {
                        val parsedPlan = planGuard.response?.let(CloudSlowBrainProtocol::extractTaskPlan)
                        if (parsedPlan != null) {
                            if (frozenInstalledApps != null &&
                                parsedPlan.steps.any { it.targetApp != null && it.targetApp !in frozenInstalledApps }
                            ) {
                                progress("预拆解包含未报告的应用，直接进入逐步规划")
                            } else if (parsedPlan.steps.isNotEmpty()) {
                                val initialized = parsedPlan.activateFirstPending()
                                activePlan = initialized
                                emitTaskEvent(Mode1TaskEvent.PlanCreated(initialized))
                                progress(
                                    "任务理解：${initialized.understoodGoal}（共 ${initialized.steps.size} 步：" +
                                        "${initialized.steps.joinToString(" → ") { it.title }}）",
                                )
                            }
                            val preQuestion = parsedPlan.clarificationQuestion
                            if (preQuestion != null && onHumanIntervention != null && clarificationsAsked < MAX_CLARIFICATIONS_PER_TASK) {
                                worldStep?.outcome = "ASK_USER"
                                clarificationsAsked++
                                auditLog?.updateTaskStatus(
                                    sessionId,
                                    Mode1HumanIntervention.STATUS_WAITING_CLARIFICATION,
                                    preQuestion,
                                    nowMillis(),
                                )
                                overlayPhase(TaskCapsulePhase.AwaitingUser(0, "待你确认"))
                                progress("规划前需要您的确认：$preQuestion")
                                emitTaskEvent(
                                    Mode1TaskEvent.ClarificationRequested(
                                        step = 0,
                                        question = preQuestion,
                                        options = parsedPlan.clarificationOptions,
                                    ),
                                )
                                val decision = onHumanIntervention.invoke(
                                    Mode1InterventionRequest.Clarification(
                                        step = 0,
                                        targetPackage = ownPackageName ?: BuildConfig.APPLICATION_ID,
                                        question = preQuestion,
                                        options = parsedPlan.clarificationOptions,
                                        budgetSummary = budgetSummary(),
                                    ),
                                )
                                checkRunning()
                                when (decision) {
                                    is Mode1InterventionDecision.ClarificationAnswer -> {
                                        val cleanAnswer = safeDetail(decision.answer)?.take(120)
                                            ?: throw Halt(
                                                Mode1HumanIntervention.STATUS_CANCELLED_BY_USER,
                                                "空回复已取消任务",
                                                securityBlocked = false,
                                            )
                                        recordHistory("USER_CLARIFICATION: Q=${preQuestion.take(60)} -> A=$cleanAnswer")
                                        frame = frame.copy(detail = "PRE_PLAN_CLARIFICATION · $cleanAnswer")
                                        worldStep?.outcome = null
                                        progress("已收到确认：$cleanAnswer，开始执行计划")
                                    }
                                    Mode1InterventionDecision.TimedOut ->
                                        throw Halt(
                                            Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT,
                                            "等待您回复超时，已安全暂停",
                                            securityBlocked = false,
                                        )
                                    else ->
                                        throw Halt(
                                            Mode1HumanIntervention.STATUS_CANCELLED_BY_USER,
                                            "用户取消任务",
                                            securityBlocked = false,
                                        )
                                }
                            }
                        }
                    }
                }
                overlayPhase(TaskCapsulePhase.Capturing(step))
                val pendingLaunch = launchedPackage
                var capture = if (pendingLaunch == null) {
                    captureAndScan(allowPaymentProtected = true)
                } else {
                    when (val launchOutcome = awaitDirectLaunchSurface(pendingLaunch)) {
                        is DirectLaunchOutcome.TargetReady -> captureAndScan(launchOutcome.capture, allowPaymentProtected = true)
                        is DirectLaunchOutcome.FallbackToPlanner -> {
                            val scannedFallback = captureAndScan(launchOutcome.capture, allowPaymentProtected = true)
                            val fallbackMsg =
                                "FAST_PATH_FALLBACK: 快捷启动 ${safePackageName(pendingLaunch)} 未就绪(${launchOutcome.detail})，已回退常规规划器从当前界面继续"
                            recordHistory(fallbackMsg)
                            stepPolicyNotes += "fast_path_fallback=${safePackageName(pendingLaunch)}"
                            progress("快捷直达 ${safePackageName(pendingLaunch)} 未命中目标窗口，已平滑回退至常规规划器")
                            scannedFallback
                        }
                    }
                }
                launchedPackage = null

                if (local == null && step == 1) {
                    val launcher = fastAppLauncher
                    val target = launcher?.resolve(goal)
                    if (target != null && target.packageName != capture.surface.packageName) {
                        checkRunning()
                        requireL1AutoExecutionAllowed()
                        overlayPhase(TaskCapsulePhase.Launching(step))
                        checkRunning()
                        if (launcher.launch(target)) {
                            fastPathLaunched = true
                            worldStep?.fastLaunchPackage = target.packageName
                            val launchDetail = "FAST_PATH_LAUNCH · ${target.packageName}"
                            frame = frame.copy(promptTokens = 0L, completionTokens = 0L, detail = launchDetail)
                            launchedPackage = target.packageName
                            progress(launchDetail)
                            checkRunning()
                            if (step == maxSteps) throw Halt("STEP_BUDGET_EXHAUSTED")
                            continue
                        }
                        overlayPhase(TaskCapsulePhase.Capturing(step))
                    } else if (target == null) {
                        val dynamicTarget = appResolver?.resolveFromGoal(goal)
                        if (dynamicTarget != null &&
                            dynamicTarget.packageName != capture.surface.packageName &&
                            (dynamicTarget.packageName.isNotBlank() || dynamicTarget.standardIntentUri != null)
                        ) {
                            checkRunning()
                            requireL1AutoExecutionAllowed()
                            overlayPhase(TaskCapsulePhase.Launching(step))
                            checkRunning()
                            when (val outcome = appResolver.launch(
                                packageName = dynamicTarget.packageName.takeIf { it.isNotBlank() },
                                appName = dynamicTarget.displayLabel,
                            )) {
                                is AppLaunchOutcome.Launched -> {
                                    fastPathLaunched = true
                                    worldStep?.fastLaunchPackage = outcome.packageName
                                    val launchedTargetLabel = outcome.packageName.ifBlank {
                                        dynamicTarget.standardIntentUri ?: outcome.displayLabel
                                    }
                                    val launchDetail = "FAST_PATH_LAUNCH · $launchedTargetLabel"
                                    frame = frame.copy(promptTokens = 0L, completionTokens = 0L, detail = launchDetail)
                                    launchedPackage = outcome.packageName.takeIf { it.isNotBlank() }
                                    if (launchedPackage == null) {
                                        waitForSurfaceChange(capture.surface) { sample -> worldStep?.after = sample }
                                    }
                                    progress(launchDetail)
                                    checkRunning()
                                    if (step == maxSteps) throw Halt("STEP_BUDGET_EXHAUSTED")
                                    continue
                                }
                                else -> overlayPhase(TaskCapsulePhase.Capturing(step))
                            }
                        } else if (pendingLaunch == null) {
                            val plannedApp = activePlan?.activeStep()?.targetApp?.trim()?.takeIf { it.isNotEmpty() }
                            val resolvedPlanApp = plannedApp?.let {
                                appResolver?.resolve(packageName = environment?.packageForAppLabel(it), appName = it)
                            } as? AppResolveResult.Resolved
                            if (resolvedPlanApp != null &&
                                resolvedPlanApp.packageName != capture.surface.packageName &&
                                (resolvedPlanApp.packageName.isNotBlank() || resolvedPlanApp.standardIntentUri != null)
                            ) {
                                checkRunning()
                                requireL1AutoExecutionAllowed()
                                overlayPhase(TaskCapsulePhase.Launching(step))
                                checkRunning()
                                when (val outcome = appResolver!!.launch(
                                    packageName = resolvedPlanApp.packageName.takeIf { it.isNotBlank() },
                                    appName = resolvedPlanApp.displayLabel,
                                )) {
                                    is AppLaunchOutcome.Launched -> {
                                        fastPathLaunched = true
                                        worldStep?.fastLaunchPackage = outcome.packageName
                                        val launchedTargetLabel = outcome.packageName.ifBlank {
                                            resolvedPlanApp.standardIntentUri ?: outcome.displayLabel
                                        }
                                        val launchDetail = "PLANNED_LAUNCH · $launchedTargetLabel"
                                        frame = frame.copy(promptTokens = 0L, completionTokens = 0L, detail = launchDetail)
                                        launchedPackage = outcome.packageName.takeIf { it.isNotBlank() }
                                        if (launchedPackage == null) {
                                            waitForSurfaceChange(capture.surface) { sample -> worldStep?.after = sample }
                                        }
                                        progress(launchDetail)
                                        checkRunning()
                                        if (step == maxSteps) throw Halt("STEP_BUDGET_EXHAUSTED")
                                        continue
                                    }
                                    else -> overlayPhase(TaskCapsulePhase.Capturing(step))
                                }
                            }
                        }
                    }

                    // Generic cloud tasks start from the launcher when the task console is foreground.
                    if (capture.surface.packageName == consolePackageName) {
                        checkRunning()
                        requireL1AutoExecutionAllowed()
                        if (!leaveTaskConsole()) throw Halt("INITIAL_NAVIGATION_REFUSED")
                        waitForSurfaceChange(capture.surface, matchPackage = { it != consolePackageName })
                        capture = captureAndScan(allowPaymentProtected = true)
                    }
                }
                if (local == null) {
                    if (retryingActionProtocol) {
                        retryingActionProtocol = false
                    } else {
                        while (true) {
                            val candidateSurface = capture.surface
                            if (candidateSurface.packageName == consolePackageName) throw Halt("CAPTURE_SCOPE_REFUSED")
                            if (onHumanIntervention != null &&
                                paymentContext.inPaymentContext &&
                                candidateSurface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED
                            ) {
                                break
                            }
                            val backoff = policyEngine.stagnationDetector
                                .transitionBackoff(candidateSurface.nodes.size <= 1) ?: break
                            checkRunning()
                            sleep(backoff.delayMillis)
                            capture = captureAndScan(allowPaymentProtected = true)
                        }
                    }
                    val observed = StepFingerprint.from(capture.surface)
                    val reason = previousStep?.let { loopDetector.record(it, observed) }
                    if (reason != null) {
                        val pause = TaskLoopPause(reason, step - 1)
                        loopPause = pause
                        checkRunning()
                        auditLog?.updateTaskStatus(sessionId, TaskLoopPause.STATUS, pause.message, nowMillis())
                        overlayPhase(TaskCapsulePhase.Paused(pause.steps))
                        val choice = onLoopPaused(pause)
                        checkRunning()
                        if (choice != TaskLoopDecision.CONTINUE) {
                            appendStep = false
                            val status = if (choice == TaskLoopDecision.END) {
                                val finished = session.finishMode1(SessionState.TASK_REFUSED)
                                if (finished == SessionState.HALTED_USER_KILL) throw Halt(finished.name)
                                "ENDED_BY_USER".also {
                                    auditLog?.updateTaskStatus(sessionId, it, pause.message, nowMillis())
                                }
                            } else TaskLoopPause.STATUS
                            if (worldStep != null) {
                                worldStep.outcome = status
                                worldStep.after = capture
                            }
                            emitTaskEvent(Mode1TaskEvent.Halted(pause.steps, status, emergencyKilled = false))
                            return TaskRunResult(sessionId, false, status, pause.message, pause.steps, executed)
                        }
                        loopPause = null
                        loopDetector.reset()
                        overlayPhase(TaskCapsulePhase.Capturing(step))
                        // The UI can briefly be in the foreground when the operator resumes.
                        if (consolePackageName != null) {
                            val current = captureProvider.capture()
                            if (current.surface.packageName == consolePackageName) {
                                waitForSurfaceChange(current.surface, matchPackage = { it != consolePackageName })
                                capture = captureAndScan(allowPaymentProtected = true)
                            } else capture = captureAndScan(current, allowPaymentProtected = true)
                        } else capture = captureAndScan(allowPaymentProtected = true)
                    }
                    previousStep = StepFingerprint.from(capture.surface)
                }
                val surface = capture.surface
                if (local == null && surface.packageName == consolePackageName) throw Halt("CAPTURE_SCOPE_REFUSED")
                if (local == null && lastUiDriftPackage != null && surface.packageName != lastUiDriftPackage) {
                    uiDriftRetriesInStep = 0
                    lastUiDriftPackage = null
                }
                if (local == null) {
                    paymentContext.observe(surface, step)
                    if (surface.packageName != consolePackageName &&
                        !isLauncherPackage(surface.packageName) &&
                        surface.packageName != lastReportedExternalPackage
                    ) {
                        lastReportedExternalPackage = surface.packageName
                        emitTaskEvent(Mode1TaskEvent.TargetAppEntered(step, surface.packageName))
                    }
                    if (onHumanIntervention != null) {
                        val authReason = PaymentAuthSurfaceDetector.detectAuthSurface(surface, paymentContext.inPaymentContext)
                        if (authReason != null) {
                            handlePaymentAuthHandoff(surface, authReason, "请本人完成生物识别/密码或支付确认")?.let { return it }
                            if (step == maxSteps) throw Halt("STEP_BUDGET_EXHAUSTED")
                            continue
                        }
                    }
                }

                val proposal = if (local != null) {
                    local(surface)
                } else {
                    val backend = slowBrain ?: throw Halt("SLOW_BRAIN_UNAVAILABLE")
                    val dehydrated = firewall.dehydrate(surface)
                    val correction = previousAction?.takeIf { it.fingerprint == surface.surfaceFingerprint }?.let {
                        "上一步动作 ${it.summary} 未引起界面变化，请勿重复相同动作，尝试其他元素、滑动或返回"
                    }
                    val usedTokens = budgetGuard.snapshot(taskId).taskTokens
                    val budgetStatus = policyEngine.evaluateBudget(usedTokens)
                    val routeContext = if (recoveredFromSurfaceChange || correction != null) {
                        ReasoningRouteContext.RECOVERY_OR_RETRY
                    } else {
                        ReasoningRouteContext.STANDARD_NAVIGATION
                    }
                    val routeDecision = policyEngine.routeReasoningEffort(
                        context = routeContext,
                        usedTokens = usedTokens,
                        explicitOverride = userLockedReasoningEffort.toPolicyTierOrNull(),
                    )
                    val effectiveEffort = ReasoningEffort.resolveOutbound(
                        userLocked = userLockedReasoningEffort,
                        decision = routeDecision,
                    )
                    onReasoningEffortRouted(routeDecision, effectiveEffort)
                    if (budgetStatus.softWarningActive) {
                        val effortLabel = effectiveEffort.wireValue ?: effectiveEffort.name.lowercase()
                        stepPolicyNotes += "budget_warn=75%->$effortLabel"
                        if (!softWarningNoted) {
                            softWarningNoted = true
                            progress("预算达到 75% 软预警线，思考强度已限流为 $effortLabel")
                        }
                    } else if (routeDecision.cappedByHighUseLimit) {
                        val effortLabel = effectiveEffort.wireValue ?: effectiveEffort.name.lowercase()
                        stepPolicyNotes += "high_cap=1->$effortLabel"
                    }
                    val routedBackend = (backend as? EffortAwareSlowBrainBackend)
                        ?.withReasoningEffort(effectiveEffort) ?: backend
                    val earlierSummary = if (foldedEarlierSteps > 0) {
                        buildString {
                            append("folded_steps=").append(foldedEarlierSteps)
                            if (foldedEarlierApps.isNotEmpty()) {
                                append(" apps=").append(foldedEarlierApps.joinToString(","))
                            }
                        }
                    } else {
                        null
                    }
                    val remainingTokens = (budgetStatus.effectiveLimitTokens - budgetStatus.usedTokens).coerceAtLeast(0L)
                    val guardrailHint = "steps_left=${maxSteps - step + 1} tokens_used=$usedTokens/${budgetStatus.effectiveLimitTokens}"
                    val prompt = CloudSlowBrainProtocol.prompt(
                        taskGoal = goal,
                        actionHistory = history.toList() + listOfNotNull(correction),
                        dehydrated = dehydrated,
                        packageName = surface.packageName,
                        viewportWidthPx = surface.viewportWidthPx,
                        viewportHeightPx = surface.viewportHeightPx,
                        fastBrainCapabilitySummary = frozenFastBrainSummary,
                        deviceEnvironmentSummary = deviceEnvironmentSummary,
                        deviceInstalledApps = frozenInstalledApps,
                        earlierSummary = earlierSummary,
                        guardrailHint = listOfNotNull(guardrailHint, purchaseBoundary).joinToString("\n"),
                        remainingTokenBudget = remainingTokens,
                        taskPlanSummary = activePlan?.formatForPrompt(),
                        supplementalConstraints = supplementalConstraints.toList(),
                    )
                    frame = frame.copy(dehydratedBytes = dehydrated.payload.toByteArray(Charsets.UTF_8).size)
                    checkRunning()
                    // Only redacted nodes and opaque capture provenance cross the backend boundary.
                    val modelSurface = surface.copy(
                        nodes = dehydrated.nodes,
                        activityHint = null,
                        localRiskNodes = emptyList(),
                    )
                    overlayPhase(TaskCapsulePhase.SlowBrain(step))
                    val stepStartedAt = clock.monotonicNanos()
                    val guarded = try {
                        checkRunning()
                        budgetGuard.invokeWithBudget(taskId, modelSurface, prompt, routedBackend,
                            stepStartedAt + slowBrainTimeoutNanos)
                    } finally {
                        overlayPhase(TaskCapsulePhase.Capturing(step))
                    }
                    val reply = guarded.response
                    frame = frame.copy(slowBrainCalled = guarded.invokeCount > 0,
                        promptTokens = guarded.usage?.promptTokens, completionTokens = guarded.usage?.completionTokens)
                    checkRunning()
                    if (!guarded.accepted || reply == null) {
                        if (guarded.timedOut()) {
                            throw Halt(MODE1_LLM_TIMEOUT, timeoutDetail(stepStartedAt), securityBlocked = false)
                        }
                        val rawDetail = guarded.detail
                        val hasAccountedUsage = guarded.haltReason != TerminalHaltReason.BUDGET_EXHAUSTED &&
                            guarded.usage?.isExactAndNonNegative() == true
                        if (hasAccountedUsage && rawDetail != null &&
                            rawDetail.startsWith(CloudSlowBrainProtocol.ACTION_PROTOCOL_INVALID_PREFIX)
                        ) {
                            val protocolReason = rawDetail
                                .removePrefix(CloudSlowBrainProtocol.ACTION_PROTOCOL_INVALID_PREFIX)
                                .trim()
                                .ifEmpty { "invalid action protocol" }
                            if (consecutiveActionProtocolErrors < MAX_ACTION_PROTOCOL_RECOVERIES && step < maxSteps) {
                                consecutiveActionProtocolErrors++
                                world?.recovered(worldStep, "ACTION_PROTOCOL_INVALID")
                                retryingActionProtocol = true
                                val feedback =
                                    "ACTION_PROTOCOL_INVALID: 上一步动作协议校验失败($protocolReason)，请严格修正字段后重新输出单个合法动作 JSON"
                                recordHistory(feedback)
                                stepPolicyNotes += "action_protocol_retry=$consecutiveActionProtocolErrors"
                                frame = frame.copy(detail = "ACTION_PROTOCOL_INVALID_RETRY · ${safeDetail(protocolReason)}")
                                progress("动作协议校验失败（已正常记账），触发纠偏重规划（$consecutiveActionProtocolErrors/$MAX_ACTION_PROTOCOL_RECOVERIES）")
                                continue
                            }
                            throw Halt("ACTION_PROTOCOL_INVALID", safeDetail(protocolReason))
                        }
                        if (hasAccountedUsage && rawDetail != null) {
                            CloudOutputFailure.fromDetail(rawDetail)?.let { reason ->
                                throw Halt(reason.name, safeDetail(rawDetail.removePrefix("${reason.name}: ")))
                            }
                        }
                        throw Halt(
                            guarded.haltReason?.name ?: "SLOW_BRAIN_REFUSED",
                            safeDetail(guarded.detail),
                        )
                    }
                    consecutiveActionProtocolErrors = 0
                    progress("慢脑实耗 " + reply.usage.totalTokens + " Token")
                    val (planStepDone, planStepNote) = CloudSlowBrainProtocol.extractPlanProgress(reply)
                    if (activePlan != null && (planStepDone != null || planStepNote != null)) {
                        val nextPlan = activePlan!!.applyProgress(planStepDone, planStepNote)
                        activePlan = nextPlan
                        emitTaskEvent(Mode1TaskEvent.PlanUpdated(nextPlan))
                    }
                    if (reply.done) {
                        if (worldStep != null) {
                            worldStep.outcome = "SUCCESS"
                            worldStep.after = capture
                        }
                        activePlan?.let { currentPlan ->
                            val finishedPlan = currentPlan.completeRemainingActive()
                            if (finishedPlan != currentPlan) {
                                activePlan = finishedPlan
                                emitTaskEvent(Mode1TaskEvent.PlanUpdated(finishedPlan))
                            }
                        }
                        completeSession()
                        sessionStatus = "COMPLETED"
                        summary = reply.summary
                        val completionDetail = buildList {
                            reply.summary?.takeIf { it.isNotBlank() }?.let(::add)
                            addAll(stepPolicyNotes)
                        }.joinToString(" · ").ifBlank { null }
                        frame = frame.copy(detail = completionDetail)
                        emitTaskEvent(Mode1TaskEvent.Completed(step, summary))
                        return TaskRunResult(sessionId, true, summary = reply.summary, steps = step, executedActions = executed)
                    }
                    val clarification = CloudSlowBrainProtocol.extractClarification(reply)
                    if (clarification != null) {
                        worldStep?.outcome = "ASK_USER"
                        if (onHumanIntervention == null) {
                            throw Halt("CLARIFICATION_UNSUPPORTED", "未配置人工澄清通道", securityBlocked = false)
                        }
                        if (lastStepWasClarification || clarificationsAsked >= MAX_CLARIFICATIONS_PER_TASK) {
                            if (step < maxSteps) {
                                recordHistory("CLARIFICATION_LIMIT_REACHED: 暂不可连续或超额反问，请依据当前屏幕与既有目标直接执行最合理的下一步或结束任务")
                                lastStepWasClarification = false
                                frame = frame.copy(detail = "CLARIFICATION_QUOTA_GUARD")
                                progress("已触发防打扰限制，要求慢脑直接推进")
                                continue
                            }
                            throw Halt(
                                Mode1HumanIntervention.STATUS_CLARIFICATION_LIMIT,
                                "反问次数达到上限，已安全暂停",
                                securityBlocked = false,
                            )
                        }
                        clarificationsAsked++
                        lastStepWasClarification = true
                        auditLog?.updateTaskStatus(
                            sessionId,
                            Mode1HumanIntervention.STATUS_WAITING_CLARIFICATION,
                            clarification.question,
                            nowMillis(),
                        )
                        overlayPhase(TaskCapsulePhase.AwaitingUser(step, "待你确认"))
                        progress("需要您的确认：${clarification.question}")
                        emitTaskEvent(
                            Mode1TaskEvent.ClarificationRequested(step, clarification.question, clarification.options),
                        )
                        val decision = onHumanIntervention.invoke(
                            Mode1InterventionRequest.Clarification(
                                step = step,
                                targetPackage = surface.packageName,
                                question = clarification.question,
                                options = clarification.options,
                                budgetSummary = budgetSummary(),
                            ),
                        )
                        checkRunning()
                        when (decision) {
                            is Mode1InterventionDecision.ClarificationAnswer -> {
                                val cleanAnswer = safeDetail(decision.answer)?.take(120)
                                    ?: throw Halt(
                                        Mode1HumanIntervention.STATUS_CANCELLED_BY_USER,
                                        "空回复已取消任务",
                                        securityBlocked = false,
                                    )
                                recordHistory("USER_CLARIFICATION: Q=${clarification.question.take(60)} -> A=$cleanAnswer")
                                uiDriftRetriesInStep = 0
                                lastUiDriftPackage = null
                                loopDetector.reset()
                                frame = frame.copy(detail = "USER_CLARIFICATION · $cleanAnswer")
                                progress("已收到回复：$cleanAnswer，继续执行")
                                overlayPhase(TaskCapsulePhase.Capturing(step))
                                if (consolePackageName != null) {
                                    val afterClarification = recaptureAfterConsoleReturn(allowProtectedInPayment = false)
                                    if (worldStep != null) worldStep.after = afterClarification
                                }
                                if (step == maxSteps) throw Halt("STEP_BUDGET_EXHAUSTED")
                                continue
                            }
                            Mode1InterventionDecision.TimedOut ->
                                throw Halt(
                                    Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT,
                                    "等待您回复超时，已安全暂停",
                                    securityBlocked = false,
                                )
                            else ->
                                throw Halt(
                                    Mode1HumanIntervention.STATUS_CANCELLED_BY_USER,
                                    "用户取消任务",
                                    securityBlocked = false,
                                )
                        }
                    }
                    val proposal = reply.proposal
                    val launchPackage = if (proposal.actionKind == ActionKind.LAUNCH_APP &&
                        proposal.metadata["packageName"] == null
                    ) {
                        proposal.metadata["appName"]?.let { environment?.packageForAppLabel(it) }
                    } else null
                    if (launchPackage != null) {
                        proposal.copy(metadata = proposal.metadata + ("packageName" to launchPackage))
                    } else proposal
                }.copy(sessionId = sessionId)

                worldStep?.proposal = proposal
                checkRunning()
                // Model latency can make the original capture stale. Refresh before
                // Gate 2 and require the app and structure fingerprint to remain stable.
                if (proposal.captureId != surface.captureId || proposal.expectedSurfaceFingerprint != surface.surfaceFingerprint) {
                    val captureIdMismatch = proposal.captureId != surface.captureId
                    val fingerprintMismatch = proposal.expectedSurfaceFingerprint != surface.surfaceFingerprint
                    val diagDetail = formatGate2RejectedDetail(
                        step = step,
                        actionKind = proposal.actionKind,
                        nodeId = proposal.nodeId,
                        subReason = "CAPTURE_OR_FINGERPRINT_MISMATCH(" +
                            "captureIdMismatch=$captureIdMismatch, fingerprintMismatch=$fingerprintMismatch)",
                    )
                    frame = frame.copy(actionId = proposal.actionId, gate2Status = "REJECTED", riskLevel = null)
                    warn(formatStatus("GATE2_REJECTED", diagDetail))
                    progress("Gate 2 拦截 · $diagDetail")
                    throw Halt("GATE2_REJECTED", diagDetail)
                }
                val actionCapture = if (local == null) captureProvider.capture() else capture
                val actionSurface = actionCapture.surface
                if (worldStep != null) worldStep.after = actionCapture
                checkRunning()
                if (local == null &&
                    onHumanIntervention != null &&
                    paymentContext.inPaymentContext &&
                    actionSurface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED
                ) {
                    if (actionSurface.mode != ExecutionMode.MODE_1_ACCESSIBILITY) throw Halt("PREFLIGHT_REJECTED")
                    handlePaymentAuthHandoff(
                        actionSurface,
                        "支付/认证页面受系统 FLAG_SECURE 安全保护，请您亲自完成验证",
                        "请本人完成生物识别/密码或支付确认",
                    )?.let { return it }
                    if (step == maxSteps) throw Halt("STEP_BUDGET_EXHAUSTED")
                    continue
                }
                checkSurface(actionSurface)
                gate1.scan(actionSurface, actionCapture.rawTextBytes).let { decision ->
                    decision.terminalReason?.let {
                        frame = frame.copy(gate1Status = "BLOCKED")
                        throw Halt(it.name, safeDetail(decision.blockDetail))
                    }
                }
                if (local == null && actionSurface.packageName != consolePackageName) {
                    paymentContext.observe(actionSurface, step)
                }
                var l1MicroJitterTolerated = false
                if (actionSurface.packageName != surface.packageName ||
                    actionSurface.surfaceFingerprint != surface.surfaceFingerprint) {
                    val baselineDecision = gate2.verify(
                        surface.copy(monotonicNanos = actionSurface.monotonicNanos),
                        proposal,
                    )
                    val isBaselineL1 = baselineDecision.accepted && baselineDecision.effectiveRiskLevel == RiskLevel.L1_LOW
                    val samePackage = actionSurface.packageName == surface.packageName
                    val canTolerateMicroJitter = isBaselineL1 &&
                        samePackage &&
                        isL1TargetUnchanged(proposal, surface, actionSurface)
                    if (canTolerateMicroJitter) {
                        val refreshedDecision = gate2.verify(
                            actionSurface,
                            proposal.copy(
                                captureId = actionSurface.captureId,
                                expectedSurfaceFingerprint = actionSurface.surfaceFingerprint,
                            ),
                        )
                        if (refreshedDecision.accepted && refreshedDecision.effectiveRiskLevel == RiskLevel.L1_LOW) {
                            l1MicroJitterTolerated = true
                        }
                    }
                    if (!l1MicroJitterTolerated) {
                        val changeDetail = describeSurfaceChange(surface, actionSurface)
                        if (samePackage) {
                            val sameIds = surface.nodes.map { it.nodeId } == actionSurface.nodes.map { it.nodeId }
                            warn(
                                "SURFACE_CHANGED diag: pkg=${safePackageName(surface.packageName)}, " +
                                    "nodesBefore=${surface.nodes.size}, nodesAfter=${actionSurface.nodes.size}, sameIds=$sameIds",
                            )
                        }
                        if (isBaselineL1 && local == null && samePackage) {
                            if (isLocalDynamicBannerRefresh(surface, actionSurface) &&
                                dynamicBannerTolerances < MAX_BANNER_TOLERANCES &&
                                step < maxSteps
                            ) {
                                dynamicBannerTolerances++
                                world?.recovered(worldStep, L1_DYNAMIC_BANNER_TOLERATED)
                                recoveredFromSurfaceChange = true
                                frame = frame.copy(detail = "$L1_DYNAMIC_BANNER_TOLERATED · $changeDetail")
                                // Silent self-heal: zero haptic / zero audio; corner visual hint only.
                                runCatching { onSilentBannerTolerated() }
                                continue
                            }
                            consecutiveSurfaceChanges++
                            if (consecutiveSurfaceChanges <= MAX_CONSECUTIVE_SURFACE_CHANGES && step < maxSteps) {
                                world?.recovered(worldStep, "SURFACE_CHANGED")
                                recoveredFromSurfaceChange = true
                                frame = frame.copy(
                                    detail = "SURFACE_CHANGED_RETRY ($consecutiveSurfaceChanges/$MAX_CONSECUTIVE_SURFACE_CHANGES · $changeDetail)",
                                )
                                progress("页面刷新，重抓重试 ($consecutiveSurfaceChanges/$MAX_CONSECUTIVE_SURFACE_CHANGES) · $changeDetail")
                                continue
                            }
                        } else if (!baselineDecision.accepted && local == null && samePackage) {
                            val driftClass = Gate2RejectionClassifier.classify(baselineDecision, proposal, actionSurface)
                            if (tryRecoverUiDrift(driftClass, actionSurface, proposal)) {
                                continue
                            }
                            if (driftClass is Gate2RejectionClassification.RecoverableUiDrift &&
                                uiDriftRetriesInStep >= MAX_UI_DRIFT_RETRIES
                            ) {
                                val subReason = "GATE2_VERIFY_REJECTED(${driftClass.subCode}: " +
                                    "${safeDetail(baselineDecision.reason) ?: driftClass.subCode}, retryExhausted=$uiDriftRetriesInStep)"
                                val diagDetail = formatGate2RejectedDetail(
                                    step = step,
                                    actionKind = proposal.actionKind,
                                    nodeId = proposal.nodeId,
                                    subReason = subReason,
                                )
                                frame = frame.copy(actionId = proposal.actionId, gate2Status = "REJECTED", riskLevel = null)
                                warn(formatStatus("GATE2_REJECTED", diagDetail))
                                progress("Gate 2 拦截 · $diagDetail")
                                throw Halt("GATE2_REJECTED", diagDetail)
                            }
                        }
                        policyEngine.onSurfaceChanged()
                        throw Halt("SURFACE_CHANGED", changeDetail, securityBlocked = !isBaselineL1 || !samePackage)
                    }
                }
                consecutiveSurfaceChanges = 0
                dynamicBannerTolerances = 0
                recoveredFromSurfaceChange = false
                if (worldStep != null) {
                    worldStep.before = actionCapture
                    worldStep.after = null
                }
                checkRunning()
                var effectiveActionSurface = actionSurface
                var actionProposal = proposal.copy(
                    captureId = actionSurface.captureId,
                    expectedSurfaceFingerprint = if (l1MicroJitterTolerated) {
                        actionSurface.surfaceFingerprint
                    } else {
                        proposal.expectedSurfaceFingerprint
                    },
                )

                // Pre-dispatch editable check for cloud TYPE_TEXT: attempt legal L1 click-to-focus or
                // unambiguous editable sibling rebind; never bypass Gate2ActionVerifier.
                if (local == null &&
                    actionProposal.actionKind == ActionKind.TYPE_TEXT &&
                    !actionProposal.text.isNullOrEmpty()
                ) {
                    val requestedNode = actionProposal.nodeId?.let { effectiveActionSurface.nodeById(it) }
                    if (requestedNode != null && !requestedNode.editable && !requestedNode.sensitive) {
                        val immediateEditable = findUnambiguousEditableCandidate(effectiveActionSurface, requestedNode)
                        if (immediateEditable != null) {
                            actionProposal = actionProposal.copy(nodeId = immediateEditable.nodeId)
                            stepPolicyNotes += "text_rebind=${requestedNode.nodeId}->${immediateEditable.nodeId}"
                            progress("目标节点 ${requestedNode.nodeId} 不可编辑，已切换至可编辑输入框 ${immediateEditable.nodeId}")
                        } else if (nonEditableTextRecoveries < MAX_NON_EDITABLE_TEXT_RECOVERIES) {
                            var highRiskFocusTarget = false
                            var focusedAfterTap = false
                            if (requestedNode.clickable) {
                                val focusTap = ActionProposal(
                                    actionId = "${actionProposal.actionId}-focus-tap",
                                    sessionId = sessionId,
                                    captureId = effectiveActionSurface.captureId,
                                    monotonicDeadlineNanos = clock.monotonicNanos() + LOCAL_ACTION_DEADLINE_NANOS,
                                    actionKind = ActionKind.TAP,
                                    nodeId = requestedNode.nodeId,
                                    expectedSurfaceFingerprint = effectiveActionSurface.surfaceFingerprint,
                                )
                                val focusDecision = gate2.verify(effectiveActionSurface, focusTap)
                                if (focusDecision.effectiveRiskLevel == RiskLevel.L2_HIGH) {
                                    highRiskFocusTarget = true
                                } else if (focusDecision.accepted &&
                                    focusDecision.effectiveRiskLevel == RiskLevel.L1_LOW &&
                                    !policyEngine.requiresHardwareApproval(RiskLevel.L1_LOW)
                                ) {
                                    overlayPhase(TaskCapsulePhase.Executing(step, "FOCUS_TAP(${requestedNode.nodeId})"))
                                    checkRunning()
                                    val tapResult = session.step(effectiveActionSurface, focusTap)
                                    if (tapResult.executed) {
                                        previousStep = StepFingerprint.from(effectiveActionSurface, focusTap)
                                        executed++
                                        nonEditableTextRecoveries++
                                        uiDriftRetriesInStep = 0
                                        lastUiDriftPackage = null
                                        focusedAfterTap = true
                                        worldStep?.proposal = focusTap
                                        waitForSurfaceChange(effectiveActionSurface) { sample -> worldStep?.after = sample }
                                        val refreshedFocusCapture = captureAndScan()
                                        if (worldStep != null) worldStep.after = refreshedFocusCapture
                                        val refreshedFocusSurface = refreshedFocusCapture.surface
                                        val nowEditable = refreshedFocusSurface.nodeById(requestedNode.nodeId)
                                            ?.takeIf { it.editable && it.enabled && !it.sensitive }
                                            ?: findPostFocusEditableCandidate(refreshedFocusSurface)
                                        if (nowEditable != null) {
                                            effectiveActionSurface = refreshedFocusSurface
                                            if (worldStep != null) {
                                                worldStep.before = refreshedFocusCapture
                                                worldStep.after = null
                                            }
                                            actionProposal = actionProposal.copy(
                                                captureId = refreshedFocusSurface.captureId,
                                                nodeId = nowEditable.nodeId,
                                                expectedSurfaceFingerprint = refreshedFocusSurface.surfaceFingerprint,
                                                monotonicDeadlineNanos = clock.monotonicNanos() + LOCAL_ACTION_DEADLINE_NANOS,
                                            )
                                            stepPolicyNotes += "focus_tap=${requestedNode.nodeId}->${nowEditable.nodeId}"
                                            progress("已先点击激活 ${requestedNode.nodeId}，切换至可编辑节点 ${nowEditable.nodeId}")
                                        } else if (step < maxSteps) {
                                            world?.recovered(worldStep, "NON_EDITABLE_FOCUS_TAP_REPLAN")
                                            val feedback =
                                                "节点 ${requestedNode.nodeId} 不可编辑，已先执行合法点击激活但仍未出现 editable=true 输入框，请重新选择可编辑输入框"
                                            recordHistory(feedback)
                                            previousAction = PreviousAction(refreshedFocusSurface.surfaceFingerprint, "FOCUS_TAP(${requestedNode.nodeId})")
                                            frame = frame.copy(
                                                actionSummary = "FOCUS_TAP(${requestedNode.nodeId})",
                                                detail = "NON_EDITABLE_FOCUS_TAP_REPLAN · ${requestedNode.nodeId}",
                                            )
                                            progress("已点击激活 ${requestedNode.nodeId}，等待规划器重选可编辑节点")
                                            continue
                                        }
                                    }
                                }
                            }
                            if (!focusedAfterTap && !highRiskFocusTarget && step < maxSteps) {
                                nonEditableTextRecoveries++
                                world?.recovered(worldStep, "NON_EDITABLE_TARGET_REPLAN")
                                val feedback =
                                    "节点 ${requestedNode.nodeId} 不可编辑(editable=false)，Gate 2 禁止直接 TYPE_TEXT；请先 TAP 搜索/输入入口激活焦点或改选 editable=true 节点"
                                recordHistory(feedback)
                                previousAction = PreviousAction(effectiveActionSurface.surfaceFingerprint, "REJECTED_NON_EDITABLE(${requestedNode.nodeId})")
                                frame = frame.copy(detail = "NON_EDITABLE_TARGET_REPLAN · ${requestedNode.nodeId}")
                                progress("目标节点 ${requestedNode.nodeId} 不可编辑，已反馈规划器重选")
                                continue
                            }
                        }
                    }
                }

                frame = frame.copy(actionId = actionProposal.actionId)
                worldStep?.proposal = actionProposal
                val decision = gate2.verify(effectiveActionSurface, actionProposal)
                frame = frame.copy(gate2Status = if (decision.accepted) "ACCEPTED" else "REJECTED", riskLevel = decision.effectiveRiskLevel)
                val risk = decision.effectiveRiskLevel
                if (!decision.accepted || risk == null) {
                    val classification = Gate2RejectionClassifier.classify(decision, actionProposal, effectiveActionSurface)
                    if (tryRecoverUiDrift(classification, effectiveActionSurface, actionProposal)) {
                        continue
                    }
                    val subReason = when {
                        classification is Gate2RejectionClassification.RecoverableUiDrift &&
                            uiDriftRetriesInStep >= MAX_UI_DRIFT_RETRIES ->
                            "GATE2_VERIFY_REJECTED(${classification.subCode}: " +
                                "${safeDetail(decision.reason) ?: classification.subCode}, retryExhausted=$uiDriftRetriesInStep)"
                        !decision.accepted ->
                            "GATE2_VERIFY_REJECTED(${classification.subCode}: " +
                                "${safeDetail(decision.reason) ?: "unknown"}, uiDriftRetries=$uiDriftRetriesInStep)"
                        else ->
                            "GATE2_VERIFY_REJECTED(RISK_LEVEL_MISSING, uiDriftRetries=$uiDriftRetriesInStep)"
                    }
                    val diagDetail = formatGate2RejectedDetail(
                        step = step,
                        actionKind = actionProposal.actionKind,
                        nodeId = actionProposal.nodeId,
                        subReason = subReason,
                    )
                    warn(formatStatus("GATE2_REJECTED", diagDetail))
                    progress("Gate 2 拦截 · $diagDetail")
                    throw Halt("GATE2_REJECTED", diagDetail)
                }
                if (l1MicroJitterTolerated && effectiveActionSurface === actionSurface && risk != RiskLevel.L1_LOW) {
                    throw Halt("SURFACE_CHANGED", describeSurfaceChange(surface, effectiveActionSurface), securityBlocked = true)
                }
                progress("Gate 2 通过 · " + risk.name)
                checkRunning()

                val actionSummary = actionProposal.summaryFor(effectiveActionSurface)
                if (local == null) {
                    loopDetector.checkBeforeOneShotExecution(goal, effectiveActionSurface, actionProposal)?.let { guard ->
                        if (worldStep != null) {
                            worldStep.outcome = "SUCCESS"
                            worldStep.proposal = null
                            worldStep.after = worldStep.before
                        }
                        completeSession()
                        sessionStatus = "COMPLETED"
                        summary = guard.completionMessage
                        val completionDetail = buildList {
                            add("ONE_SHOT_GUARD_COMPLETED")
                            add(guard.completionMessage)
                            addAll(stepPolicyNotes)
                        }.joinToString(" · ")
                        frame = frame.copy(actionSummary = actionSummary, detail = completionDetail)
                        progress(guard.completionMessage)
                        emitTaskEvent(Mode1TaskEvent.Completed(step, guard.completionMessage))
                        return TaskRunResult(
                            sessionId = sessionId,
                            completed = true,
                            summary = guard.completionMessage,
                            steps = step,
                            executedActions = executed,
                        )
                    }
                }
                var l2AuthMethod: L2AuthMethod? = null
                val result = if (risk == RiskLevel.L2_HIGH) {
                    val checkout = local == null && PaymentAuthSurfaceDetector.isPaymentOrCheckoutAction(
                        actionProposal, effectiveActionSurface, paymentContext.inPaymentContext,
                    )
                    val securityCheck = checkoutWindowSecurity?.takeIf {
                        checkout && effectiveActionSurface.effectiveWindowSecurityState == WindowSecurityState.UNKNOWN
                    }
                    val approvalSurface = securityCheck?.invoke(effectiveActionSurface)?.let {
                        effectiveActionSurface.copy(windowSecurityState = it)
                    } ?: effectiveActionSurface
                    checkRunning()
                    if (checkout && onHumanIntervention != null &&
                        approvalSurface.effectiveWindowSecurityState != WindowSecurityState.CONFIRMED_SAFE
                    ) {
                        val reason = PaymentAuthSurfaceDetector.detectAuthSurface(approvalSurface, inPaymentFlow = true)
                            ?: "即将触发外部应用支付/结算动作，已暂停自动点击并交由您本人验证"
                        handlePaymentAuthHandoff(
                            approvalSurface, reason, actionSummary,
                        )?.let { return it }
                        if (step == maxSteps) throw Halt("STEP_BUDGET_EXHAUSTED")
                        continue
                    }
                    requireConfirmedWindowSecurityForHighRisk(approvalSurface)
                    check(policyEngine.requiresHardwareApproval(risk)) {
                        "L2 actions always require hardware approval regardless of execution policy mode"
                    }
                    val hash = DurableActionLedger.actionSpecHash(effectiveActionSurface.packageName, actionProposal)
                    // The human approval window is distinct from the provider's network deadline.
                    val signingProposal = actionProposal.copy(monotonicDeadlineNanos = clock.monotonicNanos() + APPROVAL_DEADLINE_NANOS)
                    frame = frame.copy(actionSpecHash = hash)
                    if (!ledger.putPending(sessionId, actionProposal.actionId, effectiveActionSurface.surfaceFingerprint, signingProposal.monotonicDeadlineNanos, hash)) {
                        throw Halt("DUPLICATE_ACTION")
                    }
                    ledgerId = actionProposal.actionId
                    frame = frame.copy(ledgerState = LedgerState.PENDING_APPROVAL)
                    auditLog?.append(frame, "WAITING_L2", updatedAtMs = nowMillis())
                    progress("等待 L2 审批（指纹/锁屏凭据）")
                    overlayPhase(TaskCapsulePhase.AwaitingApproval(step))
                    checkRunning()
                    emitHaptic(HapticCue.L2_AWAITING_APPROVAL)
                    val approvalResult = try {
                        approval.approve(sessionId, signingProposal, hash, ledger)
                    } catch (error: InvalidatedL2SigningKey) {
                        throw Halt("L2_APPROVAL_REFUSED", L2SigningFailureClassifier.sanitize(error))
                    } catch (error: MissingDeviceCredentialException) {
                        throw Halt("L2_APPROVAL_REFUSED", L2SigningFailureClassifier.sanitize(error))
                    } catch (error: StrongBoxRequiredException) {
                        throw Halt("L2_APPROVAL_REFUSED", L2SigningFailureClassifier.sanitize(error))
                    }
                    checkRunning()
                    val token = approvalResult?.token
                        ?: throw Halt("L2_APPROVAL_REFUSED", safeDetail(approvalResult?.failureReason))
                    l2AuthMethod = approvalResult.authMethod
                    frame = frame.copy(attestationTier = attestationTierProvider(sessionId, signingProposal, hash))
                    auditLog?.append(frame, "WAITING_L2", updatedAtMs = nowMillis())
                    executeApproved(approvalSurface, signingProposal, hash, token, step, actionSummary, securityCheck) { pkg ->
                        launchedPackage = pkg
                    }
                } else if (actionProposal.actionKind == ActionKind.LAUNCH_APP && appResolver != null) {
                    requireL1AutoExecutionAllowed()
                    overlayPhase(TaskCapsulePhase.Launching(step))
                    checkRunning()
                    val launchedPkg = try {
                        executeDynamicLaunch(actionProposal)
                    } catch (failure: Halt) {
                        if (failure.reason != "APP_NOT_INSTALLED" || activePlan == null ||
                            appNotInstalledRecoveries >= MAX_APP_NOT_INSTALLED_RECOVERIES || step == maxSteps
                        ) throw failure
                        val query = safeDetail(actionProposal.metadata["appName"] ?: actionProposal.metadata["packageName"])
                            ?.let(firewall::redact)
                            ?.let(DeviceEnvironmentProfile::cleanAppLabel)
                            ?.ifBlank { null } ?: "目标应用"
                        appNotInstalledRecoveries++
                        world?.recovered(worldStep, "APP_NOT_INSTALLED")
                        recordHistory(
                            "APP_NOT_INSTALLED: 应用「$query」未安装，请改从 INSTALLED_APPS 中选择已安装的同类应用或浏览器，或使用 clarificationQuestion 询问用户",
                        )
                        frame = frame.copy(detail = "APP_NOT_INSTALLED_REPLAN · $query · $appNotInstalledRecoveries/$MAX_APP_NOT_INSTALLED_RECOVERIES")
                        progress("应用「$query」未安装，正在重新规划")
                        previousStep = null
                        continue
                    }
                    launchedPackage = launchedPkg.takeIf { it.isNotBlank() }
                    org.mobileagent.v2.kernel.SessionStepResult(
                        state = session.state,
                        executed = true,
                    )
                } else {
                    requireL1AutoExecutionAllowed()
                    overlayPhase(TaskCapsulePhase.Executing(step, actionSummary))
                    checkRunning()
                    session.step(effectiveActionSurface, actionProposal)
                }
                actionExecuted = result.executed
                if (actionExecuted) {
                    executed++
                    uiDriftRetriesInStep = 0
                    lastUiDriftPackage = null
                    lastStepWasClarification = false
                    previousStep = StepFingerprint.from(effectiveActionSurface, actionProposal)
                    loopDetector.recordExecutedAction(effectiveActionSurface, actionProposal)
                    val executedDetail = buildList {
                        add("EXECUTED · $actionSummary")
                        l2AuthMethod?.let { add(it.auditTag()) }
                        addAll(stepPolicyNotes)
                    }.joinToString(" · ")
                    frame = frame.copy(actionSummary = actionSummary, detail = executedDetail)
                    emitHaptic(HapticCue.L1_EXECUTED)
                    progress("已执行 · $actionSummary")
                }
                checkRunning()
                if (!result.executed) throw Halt("ACTION_EXECUTION_REFUSED")
                if (local != null) {
                    completeSession()
                    sessionStatus = "COMPLETED"
                    return TaskRunResult(sessionId, true, steps = step, executedActions = executed, actionSummary = actionSummary)
                }
                val targetLabel = formatHistoryTargetLabel(effectiveActionSurface, actionProposal, actionSummary)
                recordHistory("step=$step action=${actionProposal.actionKind.name} target=$targetLabel outcome=SUCCESS")
                previousAction = PreviousAction(effectiveActionSurface.surfaceFingerprint, actionSummary)
                if (step == maxSteps) throw Halt("STEP_BUDGET_EXHAUSTED")
                overlayPhase(TaskCapsulePhase.Capturing(step + 1))
                if (launchedPackage == null) {
                    waitForSurfaceChange(effectiveActionSurface) { sample -> worldStep?.after = sample }
                }
            } catch (error: Exception) {
                val reason = when {
                    emergencyKilled() || session.state == SessionState.HALTED_USER_KILL ||
                        Thread.currentThread().isInterrupted || error is InterruptedException -> "HALTED_USER_KILL"
                    error is Halt -> error.reason
                    else -> "TASK_STAGE_FAILED"
                }
                val detail = when {
                    error is Halt && error.reason == "EXECUTION_OUTCOME_UNKNOWN" -> error.detail
                    reason == "HALTED_USER_KILL" -> null
                    error is Halt -> error.detail
                    else -> safeDetail(error.message ?: error::class.simpleName)
                }
                val terminal = SessionState.entries.firstOrNull { it.name == reason } ?: SessionState.TASK_REFUSED
                val state = session.finishMode1(terminal)
                val statusCode = if (state == SessionState.HALTED_USER_KILL) state.name else reason
                if (worldStep != null &&
                    (worldStep.outcome !in setOf("AUTH_REQUIRED", "ASK_USER") ||
                        statusCode == "HALTED_USER_KILL" || statusCode == "BLOCKED_PROMPT_INJECTION")
                ) {
                    worldStep.outcome = statusCode
                }
                when (statusCode) {
                    SessionState.HALTED_USER_KILL.name -> emitHaptic(HapticCue.EMERGENCY_STOP)
                    SessionState.BLOCKED_PROMPT_INJECTION.name -> emitHaptic(HapticCue.GATE1_BLOCKED)
                    "L2_APPROVAL_REFUSED", "L2_TOKEN_REJECTED", "APPROVED_SURFACE_CHANGED",
                    "WINDOW_SECURITY_UNKNOWN_REFUSED", "REPLAY_DENIED" ->
                        runCatching(onL2Blocked)
                    "GATE2_REJECTED", "SURFACE_BLOCKED_FLAG_SECURE" ->
                        if (frame.riskLevel == RiskLevel.L2_HIGH) runCatching(onL2Blocked) else Unit
                }
                sessionStatus = formatStatus(statusCode, detail)
                if (loopPause != null) {
                    appendStep = false
                    auditLog?.updateTaskStatus(sessionId, sessionStatus, loopPause.message, nowMillis())
                }
                if (!fastPathLaunched) frame = frame.copy(detail = sessionStatus)
                val returnedReason = when (statusCode) {
                    "SURFACE_CHANGED", "FAST_PATH_TARGET_UNAVAILABLE", MODE1_LLM_TIMEOUT -> statusCode
                    else -> sessionStatus
                }
                val isSecurityBlocked = (error is Halt && error.securityBlocked) || isSecurityBlockReason(statusCode)
                emitTaskEvent(
                    Mode1TaskEvent.Halted(
                        steps = loopPause?.steps ?: step,
                        reason = returnedReason,
                        emergencyKilled = statusCode == SessionState.HALTED_USER_KILL.name,
                    ),
                )
                return TaskRunResult(sessionId, false, returnedReason, steps = loopPause?.steps ?: step, executedActions = executed,
                    haltedStatus = sessionStatus, securityBlocked = isSecurityBlocked)
            } finally {
                ledgerId?.let { id ->
                    if (ledger.stateOf(id) in setOf(LedgerState.PENDING_APPROVAL, LedgerState.SIGNED_READY)) {
                        ledger.abortPendingOrReady(id)
                    }
                    frame = frame.copy(ledgerState = ledger.stateOf(id))
                }
                if (appendStep) auditLog?.append(frame, sessionStatus, actionExecuted, summary, updatedAtMs = nowMillis())
                if (world != null && worldStep != null) {
                    runCatching {
                        val continues = sessionStatus == "RUNNING" && step < maxSteps
                        if (!continues) world.flush()
                        if (worldStep.outcome == null && sessionStatus !in setOf("RUNNING", "COMPLETED")) {
                            worldStep.outcome = sessionStatus
                        }
                        world.finish(worldStep, frame, activePlan, paymentContext.inPaymentContext, continues)
                    }.onFailure { runCatching { warn("世界模型账本写入失败") } }
                }
            }
        }
        error("step limit reached without a terminal result")
    }

    private fun executeDynamicLaunch(proposal: ActionProposal): String {
        val resolver = checkNotNull(appResolver) { "appResolver is required for dynamic LAUNCH_APP" }
        return when (val outcome = resolver.launch(
            packageName = proposal.metadata["packageName"],
            appName = proposal.metadata["appName"],
        )) {
            is AppLaunchOutcome.Launched -> outcome.packageName
            is AppLaunchOutcome.NotInstalled -> throw Halt("APP_NOT_INSTALLED", outcome.detail)
            is AppLaunchOutcome.Blocked -> throw Halt(outcome.reasonCode, outcome.detail)
            is AppLaunchOutcome.Failed -> throw Halt("LAUNCH_APP_FAILED", "${outcome.packageName} · ${outcome.detail}")
        }
    }

    internal fun executeApproved(
        original: ObservedSurface, proposal: ActionProposal, hash: String, token: SignedActionToken,
        step: Int, actionSummary: String,
        recheckWindowSecurity: ((ObservedSurface) -> WindowSecurityState)? = null,
        onLaunchedPackage: (String) -> Unit = {},
    ): org.mobileagent.v2.kernel.SessionStepResult {
        checkRunning()
        if (!ledger.markSignedReady(proposal.actionId, token)) throw Halt("L2_TOKEN_REJECTED")
        checkRunning()
        val refreshed = recaptureAfterApproval.capture()
        val surface = refreshed.surface.let { fresh ->
            recheckWindowSecurity?.invoke(fresh)?.let { fresh.copy(windowSecurityState = it) } ?: fresh
        }
        checkRunning()
        checkSurface(surface)
        requireConfirmedWindowSecurityForHighRisk(surface)
        gate1.scan(surface, refreshed.rawTextBytes).let { decision ->
            decision.terminalReason?.let { throw Halt(it.name, safeDetail(decision.blockDetail)) }
        }
        if (surface.packageName != original.packageName || surface.surfaceFingerprint != original.surfaceFingerprint) {
            throw Halt("APPROVED_SURFACE_CHANGED")
        }
        checkRunning()
        val current = proposal.copy(captureId = surface.captureId)
        verifyApprovedL2Action(step, surface, current, hash)?.let { diagDetail ->
            warn(formatStatus("GATE2_REJECTED", diagDetail))
            progress("Gate 2 L2 复验拦截 · $diagDetail")
            throw Halt("GATE2_REJECTED", diagDetail)
        }
        overlayPhase(TaskCapsulePhase.Executing(step, actionSummary))
        checkRunning()
        if (!ledger.beginExecution(proposal.actionId, token)) {
            policyEngine.onReplayDenied()
            throw Halt("REPLAY_DENIED", "mode=${policyEngine.currentMode.name}")
        }
        if (emergencyKilled() || session.state != SessionState.RUNNING || Thread.currentThread().isInterrupted) {
            check(ledger.markAborted(proposal.actionId))
            throw Halt("HALTED_USER_KILL")
        }
        if (current.actionKind == ActionKind.LAUNCH_APP && appResolver != null) {
            return try {
                val pkg = executeDynamicLaunch(current)
                pkg.takeIf { it.isNotBlank() }?.let(onLaunchedPackage)
                check(ledger.markExecuted(proposal.actionId)) { "execution result could not be persisted" }
                org.mobileagent.v2.kernel.SessionStepResult(state = session.state, executed = true)
            } catch (halt: Halt) {
                ledger.markAborted(proposal.actionId)
                throw halt
            }
        }
        val result = session.step(surface, current)
        val outcomeUnknown = !result.executed && result.actionResult?.outcomeUnknown == true
        val recorded = when {
            result.executed -> ledger.markExecuted(proposal.actionId)
            outcomeUnknown -> ledger.markExecutionOutcomeUnknown(proposal.actionId)
            else -> ledger.markAborted(proposal.actionId)
        }
        check(recorded) { "execution result could not be persisted" }
        if (outcomeUnknown) {
            throw Halt(
                "EXECUTION_OUTCOME_UNKNOWN",
                "L2 动作已提交系统但确认中断，请人工核实设备侧执行状态",
            )
        }
        return result
    }

    internal fun verifyApprovedL2Action(
        step: Int,
        surface: ObservedSurface,
        current: ActionProposal,
        expectedHash: String,
    ): String? {
        val verified = gate2.verify(surface, current)
        if (!verified.accepted) {
            val detail = safeDetail(verified.reason) ?: "unknown"
            return formatGate2RejectedDetail(
                step = step,
                actionKind = current.actionKind,
                nodeId = current.nodeId,
                subReason = "L2_REVERIFY_REJECTED: $detail",
            )
        }
        if (verified.effectiveRiskLevel != RiskLevel.L2_HIGH) {
            return formatGate2RejectedDetail(
                step = step,
                actionKind = current.actionKind,
                nodeId = current.nodeId,
                subReason = "L2_RISK_LEVEL_CHANGED: actual=${verified.effectiveRiskLevel?.name ?: "NULL"}",
            )
        }
        if (DurableActionLedger.actionSpecHash(surface.packageName, current) != expectedHash) {
            return formatGate2RejectedDetail(
                step = step,
                actionKind = current.actionKind,
                nodeId = current.nodeId,
                subReason = "L2_ACTION_SPEC_HASH_MISMATCH",
            )
        }
        return null
    }

    private fun waitForSurfaceChange(
        before: ObservedSurface,
        matchPackage: (String) -> Boolean = { true },
        onCapture: (Mode1Capture) -> Unit = {},
    ) {
        PostActionSurfaceWaiter.await(
            before = before,
            read = {
                // Window transitions can temporarily leave no readable accessibility root.
                try {
                    val capture = captureProvider.capture()
                    capture.surface.takeIf { matchPackage(it.packageName) }?.also { onCapture(capture) }
                } catch (_: IllegalStateException) {
                    null
                }
            },
            nowMillis = ::clockMillis,
            checkRunning = ::checkRunning,
            sleep = sleep,
        )
    }

    private fun awaitDirectLaunchSurface(targetPackage: String): DirectLaunchOutcome {
        // Give the observation loop its full interval after the launch audit has been persisted.
        val deadlineMillis = clockMillis() + FAST_LAUNCH_WAIT_MILLIS
        var previousFingerprint: String? = null
        var previousSampleMillis = 0L
        var lastObservedPackage: String? = null
        var lastTargetSample: Mode1Capture? = null
        var lastReadableNonEmpty: Mode1Capture? = null
        var emptyTargetFrames = 0
        val canAcceptTarget = targetPackage != ownPackageName && !isLauncherPackage(targetPackage)
        while (clockMillis() < deadlineMillis) {
            checkRunning()
            val sample = try {
                captureProvider.capture()
            } catch (_: RuntimeException) {
                // Android can invalidate the active accessibility tree during a window transition.
                null
            }
            checkRunning()
            val sampledAtMillis = clockMillis()
            val observedPackage = sample?.surface?.packageName?.takeIf(String::isNotBlank)
            if (observedPackage != null) lastObservedPackage = observedPackage
            if (sample != null && sample.surface.nodes.isNotEmpty()) {
                lastReadableNonEmpty = sample
            }
            val observedTarget = sample?.takeIf { observedPackage == targetPackage }
            if (observedTarget?.surface?.nodes?.isEmpty() == true) emptyTargetFrames++
            val targetSample = observedTarget?.takeIf { canAcceptTarget && it.surface.nodes.isNotEmpty() }
            if (targetSample != null) lastTargetSample = targetSample
            val stableCandidate = targetSample?.takeIf { it.surface.nodes.size > 1 }
            val remaining = deadlineMillis - sampledAtMillis
            if (remaining <= 0L) break
            val nextPollInMillis = if (stableCandidate != null) {
                val fingerprint = stableCandidate.surface.surfaceFingerprint
                if (previousFingerprint == fingerprint) {
                    val untilStable = FAST_LAUNCH_STABLE_MILLIS - (sampledAtMillis - previousSampleMillis)
                    if (untilStable <= 0L) return DirectLaunchOutcome.TargetReady(stableCandidate)
                    untilStable.coerceAtLeast(20L)
                } else {
                    previousFingerprint = fingerprint
                    previousSampleMillis = sampledAtMillis
                    FAST_LAUNCH_STABLE_MILLIS
                }
            } else {
                previousFingerprint = null
                100L
            }
            sleep(minOf(nextPollInMillis, remaining))
        }
        checkRunning()
        if (lastTargetSample != null) return DirectLaunchOutcome.TargetReady(lastTargetSample)

        // When fallback routing is enabled, perform up to 3 short post-launch readiness probes before
        // deciding whether to continue on the target or smoothly fall back to the regular planner.
        if (fallbackToPlannerOnFastPathUnavailable) {
            for (probe in 1..FAST_LAUNCH_READINESS_PROBES) {
                checkRunning()
                sleep(FAST_LAUNCH_READINESS_INTERVAL_MS)
                checkRunning()
                val probeSample = try {
                    captureProvider.capture()
                } catch (_: RuntimeException) {
                    null
                }
                val probePkg = probeSample?.surface?.packageName?.takeIf(String::isNotBlank)
                if (probePkg != null) lastObservedPackage = probePkg
                if (probeSample != null && probeSample.surface.nodes.isNotEmpty()) {
                    lastReadableNonEmpty = probeSample
                }
                val probeTarget = probeSample?.takeIf { probePkg == targetPackage }
                if (probeTarget?.surface?.nodes?.isEmpty() == true) emptyTargetFrames++
                if (probeTarget != null && canAcceptTarget && probeTarget.surface.nodes.isNotEmpty()) {
                    return DirectLaunchOutcome.TargetReady(probeTarget)
                }
            }
        }

        val reason = "FAST_PATH_TARGET_UNAVAILABLE"
        val lastPackage = lastObservedPackage?.let(::safePackageName) ?: "EMPTY"
        val detail = "target=${safePackageName(targetPackage)}, last=$lastPackage, " +
            "canAccept=$canAcceptTarget, emptyTargetFrames=$emptyTargetFrames"
        warn(formatStatus(reason, detail))

        if (fallbackToPlannerOnFastPathUnavailable) {
            var fallback = lastReadableNonEmpty
            if (fallback != null && fallback.surface.packageName == consolePackageName) {
                checkRunning()
                requireL1AutoExecutionAllowed()
                if (leaveTaskConsole()) {
                    waitForSurfaceChange(fallback.surface, matchPackage = { it != consolePackageName })
                    fallback = try {
                        captureProvider.capture()
                    } catch (_: RuntimeException) {
                        null
                    }
                }
            }
            if (fallback != null &&
                fallback.surface.packageName != consolePackageName &&
                fallback.surface.nodes.isNotEmpty()
            ) {
                return DirectLaunchOutcome.FallbackToPlanner(fallback, detail)
            }
        }
        throw Halt(reason, detail)
    }

    internal companion object {
        const val L1_DYNAMIC_BANNER_TOLERATED = "L1_DYNAMIC_BANNER_TOLERATED"
        const val LOCAL_ACTION_DEADLINE_NANOS = 30_000_000_000L
        const val APPROVAL_DEADLINE_NANOS = 120_000_000_000L
        const val FAST_LAUNCH_WAIT_MILLIS = 3_500L
        const val FAST_LAUNCH_STABLE_MILLIS = 250L
        const val FAST_LAUNCH_READINESS_PROBES = 3
        const val FAST_LAUNCH_READINESS_INTERVAL_MS = 120L
        const val MAX_CONSECUTIVE_SURFACE_CHANGES = 3
        const val MAX_BANNER_TOLERANCES = 8
        const val MAX_NON_EDITABLE_TEXT_RECOVERIES = 1
        const val MAX_APP_NOT_INSTALLED_RECOVERIES = 2
        const val MAX_ACTION_PROTOCOL_RECOVERIES = 1
        const val MAX_UI_DRIFT_RETRIES = 2
        const val MAX_CLARIFICATIONS_PER_TASK = 3
        const val MAX_ACTION_HISTORY = 5

        private fun formatHistoryTargetLabel(
            surface: ObservedSurface,
            proposal: ActionProposal,
            fallbackSummary: String,
        ): String {
            val node = proposal.nodeId?.let { id -> surface.nodes.firstOrNull { it.nodeId == id } }
            val rawLabel = if (node != null && !node.sensitive) {
                listOfNotNull(node.text, node.contentDescription)
                    .firstOrNull { it.isNotBlank() }
            } else {
                null
            }
            return safeDetail(rawLabel ?: fallbackSummary)?.take(64) ?: fallbackSummary.take(64)
        }

        private val INPUT_TRIGGER_HINT_PATTERN = Regex(
            "(?i)(search|query|find|filter|input|enter|type|搜索|查找|输入|查询|关键词)",
        )

        private fun findUnambiguousEditableCandidate(
            surface: ObservedSurface,
            requested: org.mobileagent.v2.spi.PrunedNode,
        ): org.mobileagent.v2.spi.PrunedNode? {
            val editableNodes = surface.nodes.filter { it.editable && it.enabled && !it.sensitive }
            if (editableNodes.isEmpty()) return null
            val overlapping = editableNodes.filter { boundsOverlap(it.bounds, requested.bounds) }
            if (overlapping.size == 1) return overlapping.single()
            if (editableNodes.size == 1 && isLikelyInputTrigger(requested)) {
                return editableNodes.single()
            }
            return null
        }

        private fun findPostFocusEditableCandidate(surface: ObservedSurface): org.mobileagent.v2.spi.PrunedNode? {
            val editableNodes = surface.nodes.filter { it.editable && it.enabled && !it.sensitive }
            return editableNodes.singleOrNull()
        }

        private fun isLikelyInputTrigger(node: org.mobileagent.v2.spi.PrunedNode): Boolean {
            if (node.semanticRole == "edit_text") return true
            val combined = listOfNotNull(node.text, node.contentDescription, node.className).joinToString(" ")
            return INPUT_TRIGGER_HINT_PATTERN.containsMatchIn(combined)
        }

        private fun boundsOverlap(a: org.mobileagent.v2.spi.RectPx, b: org.mobileagent.v2.spi.RectPx): Boolean =
            a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

        /**
         * Distinguishes localized dynamic banner / carousel / autoplay-feed refreshes inside the SAME
         * package from full-screen transitions or package jumps:
         * requires identical package, complete coverage, no newly introduced sensitive/risk nodes,
         * and preservation of at least 2 anchor nodes covering >= 50% of the UI skeleton.
         */
        internal fun isLocalDynamicBannerRefresh(
            before: ObservedSurface,
            after: ObservedSurface,
        ): Boolean {
            if (before.packageName != after.packageName) return false
            if (before.coverageIncomplete || after.coverageIncomplete) return false
            if (before.nodes.size < 2 || after.nodes.size < 2) return false
            if (after.localRiskNodes.size > before.localRiskNodes.size) return false
            if (after.nodes.count { it.sensitive } > before.nodes.count { it.sensitive }) return false

            val beforeIds = before.nodes.mapTo(HashSet()) { it.nodeId }
            val afterIds = after.nodes.mapTo(HashSet()) { it.nodeId }
            val sharedById = beforeIds.count { it in afterIds }

            val beforeAnchors = before.nodes.mapTo(HashSet()) {
                listOf(it.text, it.contentDescription, it.bounds)
            }
            val afterAnchors = after.nodes.mapTo(HashSet()) {
                listOf(it.text, it.contentDescription, it.bounds)
            }
            val sharedByAnchor = beforeAnchors.count { it in afterAnchors }

            val stableCount = maxOf(sharedById, sharedByAnchor)
            val baseCount = minOf(before.nodes.size, after.nodes.size)
            return stableCount >= 2 && stableCount * 2 >= baseCount
        }

        private fun isL1TargetUnchanged(
            proposal: ActionProposal,
            before: ObservedSurface,
            after: ObservedSurface,
        ): Boolean {
            if (before.coverageIncomplete || after.coverageIncomplete) return false
            return when (proposal.actionKind) {
                ActionKind.TAP, ActionKind.LONG_PRESS, ActionKind.TYPE_TEXT -> {
                    val targetNodeId = proposal.nodeId ?: return false
                    val beforeNode = before.nodes.singleOrNull { it.nodeId == targetNodeId } ?: return false
                    val afterNode = after.nodes.singleOrNull { it.nodeId == targetNodeId } ?: return false
                    val sameNode = beforeNode.text == afterNode.text &&
                        beforeNode.contentDescription == afterNode.contentDescription &&
                        beforeNode.bounds == afterNode.bounds &&
                        beforeNode.clickable == afterNode.clickable &&
                        beforeNode.editable == afterNode.editable &&
                        beforeNode.sensitive == afterNode.sensitive
                    if (!sameNode) return false
                    val point = proposal.gestureStart(beforeNode.bounds) ?: return true
                    val beforeCover = (before.nodes + before.localRiskNodes)
                        .filter { it.bounds.contains(point.first, point.second) }
                        .map { listOf(it.text, it.contentDescription, it.bounds, it.sensitive, it.clickable, it.editable) }
                    val afterCover = (after.nodes + after.localRiskNodes)
                        .filter { it.bounds.contains(point.first, point.second) }
                        .map { listOf(it.text, it.contentDescription, it.bounds, it.sensitive, it.clickable, it.editable) }
                    beforeCover == afterCover
                }
                ActionKind.SWIPE, ActionKind.BACK, ActionKind.HOME,
                ActionKind.OPEN_QUICK_SETTINGS, ActionKind.LAUNCH_APP ->
                    before.nodes.size == after.nodes.size &&
                        before.nodes.map { it.nodeId } == after.nodes.map { it.nodeId } &&
                        before.localRiskNodes.size == after.localRiskNodes.size
                else -> false
            }
        }

        private val DETAIL_REDACTION = SensitiveTextRedactor.Policy(
            credentialLabel = SensitiveTextRedactor.CredentialLabel.NORMALIZE_EXCEPT_API_KEY,
            surfaceReplacement = "[REDACTED_SURFACE]",
        )
        private val EXCEPTION_PREFIX = Regex("^[A-Za-z_][A-Za-z0-9_.$]*Exception:\\s*")
        private val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*")

        fun describeSurfaceChange(before: ObservedSurface, after: ObservedSurface): String {
            val beforePackage = safePackageName(before.packageName)
            return if (before.packageName == after.packageName) "$beforePackage 画面已刷新"
            else "$beforePackage -> ${safePackageName(after.packageName)}"
        }

        fun safePackageName(value: String): String =
            value.takeIf { it.length <= 120 && PACKAGE_NAME.matches(it) } ?: "unknown"

        fun safeDetail(value: String?): String? {
            if (value.isNullOrBlank()) return null
            val result = SensitiveTextRedactor.redact(
                value.trim().replace(EXCEPTION_PREFIX, ""),
                DETAIL_REDACTION,
            )
            return result.trim().take(256).ifBlank { null }
        }

        fun formatStatus(reason: String, detail: String?): String {
            if (detail != null && (reason == "SURFACE_CHANGED" || reason == "FAST_PATH_TARGET_UNAVAILABLE")) {
                return "$reason ($detail)"
            }
            return safeDetail(detail)?.let { "$reason · $it" } ?: reason
        }

        internal fun formatGate2RejectedDetail(
            step: Int,
            actionKind: ActionKind,
            nodeId: String?,
            subReason: String,
        ): String {
            val cleanNode = nodeId?.let(::safeDetail)?.take(48)?.ifBlank { null } ?: "-"
            val cleanSubReason = safeDetail(subReason)?.take(160) ?: "UNKNOWN"
            return "step=第${step}步 | action=${actionKind.name} | node=$cleanNode | subReason=$cleanSubReason"
        }
    }
}
