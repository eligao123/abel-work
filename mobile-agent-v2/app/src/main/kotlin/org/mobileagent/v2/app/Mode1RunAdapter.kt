package org.mobileagent.v2.app

import android.os.SystemClock
import android.text.InputType
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.WindowSecurityState

/** Binds one orchestration pass to the page and user-control epoch that produced its proposal. */
internal class Mode1RunAdapter(
    private val service: Mode1AccessibilityService,
    private val pause: Mode1UserPause?,
    private val gate2: Gate2ActionVerifier,
    private val readOnly: Boolean,
    private val stallPlanner: Mode1StallPlanner = Mode1StallPlanner(),
    private val humanHandoff: Mode1HumanHandoff? = null,
) {
    private data class PendingAction(
        val proposal: ActionProposal,
        val originalSurface: ObservedSurface,
        val originalWindowId: Int?,
    )

    private val epoch = pause?.snapshot?.epoch ?: 0L
    @Volatile private var pendingAction: PendingAction? = null
    @Volatile var lastDispatchedActionKind: ActionKind? = null
        private set
    private var step = 0
    val currentStep: Int get() = step
    val hasPendingAction: Boolean get() = pendingAction != null
    var finishedSteps = 0
        private set

    fun canRun(): Boolean = pause?.isCurrent(epoch) != false

    fun surfaceChange(step: Int, capture: Mode1Capture): Mode1SurfaceChange? {
        val pending = pendingAction ?: return null
        val current = service.screenObserver.latestTargets?.takeIf { it.surface.captureId == capture.surface.captureId }
        return Mode1SurfaceChange(
            step, pending.proposal.actionKind, pending.originalSurface, pending.originalWindowId,
            Mode1WindowCapture(capture, current?.windowId),
        )
    }

    fun checkpoint() {
        pause?.checkpoint(epoch)
    }

    fun onPhase(phase: TaskCapsulePhase, previousSteps: Int) {
        val nextStep = when (phase) {
            is TaskCapsulePhase.Capturing -> phase.step
            is TaskCapsulePhase.Executing -> phase.step
            is TaskCapsulePhase.Launching -> phase.step
            is TaskCapsulePhase.SlowBrain -> phase.step
            is TaskCapsulePhase.AwaitingApproval -> phase.step
            is TaskCapsulePhase.AwaitingUser -> phase.step
            is TaskCapsulePhase.Paused -> phase.step
            else -> step
        }
        if (nextStep > step) {
            finishedSteps = nextStep - 1
            pendingAction = null
            step = nextStep
        }
        checkpoint()
        pause?.setStep(previousSteps + nextStep)
    }

    fun noteExecuted(action: String) {
        finishedSteps = maxOf(finishedSteps, step)
        stallPlanner.noteExecuted(action)
    }

    fun <T> withInput(action: () -> T): T {
        checkpoint()
        return service.withTaskInput(pause, epoch, action)
    }

    fun execute(proposal: ActionProposal, action: () -> ActionExecutionResult): ActionExecutionResult = withInput {
        val snapshot = service.screenObserver.latestTargets?.takeIf { it.surface.captureId == proposal.captureId }
        if (humanHandoff != null && snapshot != null) {
            val surface = snapshot.surface
            if (HumanHandoffBlockerDetector.isPermissionWindowPackage(surface.packageName) ||
                HumanHandoffBlockerDetector.detect(surface) != null
            ) return@withInput ActionExecutionResult(false, "manual action required")
            val nodeId = proposal.nodeId
            if (proposal.actionKind == ActionKind.TYPE_TEXT && nodeId != null) {
                val target = surface.nodeById(nodeId)
                val node = snapshot.nodes[nodeId]
                if (target?.sensitive == true || node?.isPassword == true ||
                    node?.inputType?.let(::isPasswordInputType) == true ||
                    HumanHandoffBlockerDetector.isCredentialField(
                        target?.text, target?.contentDescription, node?.hintText?.toString(),
                        node?.viewIdResourceName?.substringAfterLast('/'),
                    )
                ) return@withInput ActionExecutionResult(false, "credential input requires the user")
            }
        }
        lastDispatchedActionKind = proposal.actionKind
        action()
    }

    fun navigate(pkg: String?, action: () -> Boolean): Boolean =
        withInput { service.submitInput(navigation = true, pkg = pkg, action = action) }

    fun <T> delegateControl(action: () -> T): T {
        checkpoint()
        pause?.delegateControl(true, SystemClock.uptimeMillis())
        try {
            return action()
        } finally {
            pause?.delegateControl(false, SystemClock.uptimeMillis())
        }
    }

    fun track(backend: SlowBrainBackend): SlowBrainBackend = object : EffortAwareSlowBrainBackend {
        override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
            checkpoint()
            val originalWindowId = service.screenObserver.latestTargets
                ?.takeIf { it.surface.captureId == surface.captureId }?.windowId
            return stallPlanner.invoke(backend, surface, prompt, deadlineNanos)
                .also {
                    if (!it.done && CloudSlowBrainProtocol.extractClarification(it) == null) {
                        val original = service.screenObserver.latestTargets?.takeIf {
                            it.surface.captureId == surface.captureId
                        }
                        pendingAction = PendingAction(it.proposal, original?.surface ?: surface, originalWindowId)
                    }
                }
        }

        override fun withReasoningEffort(effort: ReasoningEffort): SlowBrainBackend =
            (backend as? EffortAwareSlowBrainBackend)?.withReasoningEffort(effort)?.let(::track) ?: this
    }

    fun inspect(capture: Mode1Capture, afterApproval: Boolean = false): Mode1Capture {
        val surface = capture.surface
        if (!afterApproval) service.noteObservedForeground(surface.packageName)
        checkpoint()
        val pending = pendingAction?.proposal
        val isL2 = afterApproval || (pending != null && gate2.verify(surface, pending.copy(
            captureId = surface.captureId,
            expectedSurfaceFingerprint = surface.surfaceFingerprint,
        )).effectiveRiskLevel == RiskLevel.L2_HIGH)
        if (isL2 && readOnly) throw Mode1TaskOrchestrator.Halt("L1_APPROVAL_REQUIRED", "当前查询仅允许浏览")
        val purpose = WindowVerificationPurpose.forSurface(surface, beforeL2 = isL2)
        val inspected = capture.copy(surface = surface.copy(windowSecurityState = verify(surface, purpose)))
        if (!isL2) humanHandoff?.inspect(inspected, epoch, ::canSuspendForHandoff)
        return inspected
    }

    fun canSuspendForHandoff(): Boolean = pendingAction?.let { pending ->
        val verdict = gate2.verify(pending.originalSurface, pending.proposal)
        verdict.accepted && verdict.effectiveRiskLevel == RiskLevel.L1_LOW
    } != false

    fun verify(surface: ObservedSurface, purpose: WindowVerificationPurpose): WindowSecurityState {
        checkpoint()
        val observer = service.screenObserver
        val result = observer.verifyWindowSecurity(surface, purpose)
        checkpoint()
        if (pause != null && purpose.requiresHumanControl(result, observer.supportsWindowVerification)) {
            val message = if (result == WindowSecurityState.SUSPECTED_PROTECTED) Mode1WindowVerification.PROTECTED_MESSAGE
            else Mode1WindowVerification.MANUAL_MESSAGE
            pause.pause(message)
            checkpoint()
        }
        return result
    }

    private fun isPasswordInputType(type: Int): Boolean = when (type and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> when (type and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> true
            else -> false
        }
        InputType.TYPE_CLASS_NUMBER -> type and InputType.TYPE_MASK_VARIATION == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}
