package org.mobileagent.v2.app

import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal data class InterventionResolution(
    val decision: Mode1InterventionDecision,
    val resumeProgress: Boolean,
    val awaitWindowAfterResume: Boolean,
    val endsTask: Boolean,
    val timedOut: Boolean,
    val approvalCompleted: Boolean,
)

internal class InterventionCoordinator(
    private val emergencyStopBus: EmergencyStopBus,
    private val taskGeneration: Any,
) {
    @Volatile private var waitingForResume = false
    @Volatile private var awaitWindowAfterResume = false
    @Volatile var lastDecision: Mode1InterventionDecision? = null
        private set

    fun isActive(sessionHalted: Boolean): Boolean =
        !emergencyStopBus.isKilled() &&
            emergencyStopBus.dispatchGeneration() === taskGeneration &&
            !Thread.currentThread().isInterrupted &&
            !sessionHalted

    fun preparePrompt() {
        lastDecision = null
        awaitWindowAfterResume = false
    }

    fun awaitDecision(pending: Mode1InterventionPrompt, sessionHalted: () -> Boolean): Mode1InterventionDecision {
        preparePrompt()
        if (!isActive(sessionHalted())) {
            pending.decision.complete(Mode1InterventionDecision.Cancel)
            return Mode1InterventionDecision.Cancel.also { lastDecision = it }
        }
        val decision = try {
            pending.decision.get(pending.request.timeoutSeconds, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            val normalized = if (isActive(sessionHalted())) Mode1InterventionDecision.TimedOut else Mode1InterventionDecision.Cancel
            pending.decision.complete(normalized)
            pending.decision.getNow(normalized)
        } catch (_: InterruptedException) {
            pending.decision.complete(Mode1InterventionDecision.Cancel)
            Thread.currentThread().interrupt()
            Mode1InterventionDecision.Cancel
        }
        return (if (isActive(sessionHalted())) decision else Mode1InterventionDecision.Cancel)
            .also { lastDecision = it }
    }

    fun resolve(
        decision: Mode1InterventionDecision,
        sandbox: Boolean,
        sessionHalted: Boolean,
    ): InterventionResolution {
        val effective = if (isActive(sessionHalted)) decision else Mode1InterventionDecision.Cancel
        val timedOut = effective == Mode1InterventionDecision.TimedOut
        val continues = effective != Mode1InterventionDecision.TimedOut && effective != Mode1InterventionDecision.Cancel
        val awaitWindow = !sandbox && (
            effective is Mode1InterventionDecision.ClarificationAnswer || effective == Mode1InterventionDecision.AuthDoneResume
        )
        awaitWindowAfterResume = awaitWindow
        lastDecision = effective
        return InterventionResolution(
            decision = effective,
            resumeProgress = continues,
            awaitWindowAfterResume = awaitWindow,
            endsTask = effective == Mode1InterventionDecision.Cancel || effective == Mode1InterventionDecision.AuthDoneFinish,
            timedOut = timedOut,
            approvalCompleted = effective == Mode1InterventionDecision.AuthDoneResume ||
                effective == Mode1InterventionDecision.AuthDoneFinish,
        )
    }

    fun consumeAwaitWindowAfterResume(): Boolean {
        val consume = awaitWindowAfterResume
        awaitWindowAfterResume = false
        return consume
    }

    fun markWaitingForResume() {
        waitingForResume = true
    }

    fun markResumed() {
        waitingForResume = false
    }

    fun isWaitingForResume(): Boolean = waitingForResume

    fun shouldResumeInterventionUi(decision: Mode1InterventionDecision?): Boolean =
        decision != null &&
            decision != Mode1InterventionDecision.TimedOut &&
            decision != Mode1InterventionDecision.Cancel &&
            decision != Mode1InterventionDecision.AuthDoneFinish
}
