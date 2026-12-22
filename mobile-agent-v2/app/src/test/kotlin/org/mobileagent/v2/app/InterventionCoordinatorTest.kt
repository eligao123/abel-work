package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InterventionCoordinatorTest {
    @Test
    fun clarificationConvergesToResumeAndConsumesOneWindowWait() {
        val coordinator = coordinator()
        val resolution = coordinator.resolve(
            Mode1InterventionDecision.ClarificationAnswer("继续检查"),
            sandbox = false,
            sessionHalted = false,
        )

        assertTrue(resolution.decision is Mode1InterventionDecision.ClarificationAnswer)
        assertTrue(resolution.resumeProgress)
        assertTrue(resolution.awaitWindowAfterResume)
        assertFalse(resolution.endsTask)
        assertTrue(coordinator.consumeAwaitWindowAfterResume())
        assertFalse(coordinator.consumeAwaitWindowAfterResume())

        val sandboxed = coordinator.resolve(
            Mode1InterventionDecision.ClarificationAnswer("沙盒内继续"),
            sandbox = true,
            sessionHalted = false,
        )
        assertFalse(sandboxed.awaitWindowAfterResume)
    }

    @Test
    fun completedAuthorizationResumesOrFinishesWithApprovalIntent() {
        val coordinator = coordinator()
        val resumed = coordinator.resolve(Mode1InterventionDecision.AuthDoneResume, sandbox = false, sessionHalted = false)
        assertTrue(resumed.resumeProgress)
        assertTrue(resumed.awaitWindowAfterResume)
        assertTrue(resumed.approvalCompleted)
        assertFalse(resumed.endsTask)

        val finished = coordinator.resolve(Mode1InterventionDecision.AuthDoneFinish, sandbox = false, sessionHalted = false)
        assertTrue(finished.resumeProgress)
        assertFalse(finished.awaitWindowAfterResume)
        assertTrue(finished.approvalCompleted)
        assertTrue(finished.endsTask)
    }

    @Test
    fun cancelAndTimeoutBothConvergeWithoutResumingWork() {
        val coordinator = coordinator()
        val cancelled = coordinator.resolve(Mode1InterventionDecision.Cancel, sandbox = false, sessionHalted = false)
        assertFalse(cancelled.resumeProgress)
        assertFalse(cancelled.awaitWindowAfterResume)
        assertTrue(cancelled.endsTask)
        assertFalse(cancelled.timedOut)

        val timedOut = coordinator.resolve(Mode1InterventionDecision.TimedOut, sandbox = false, sessionHalted = false)
        assertFalse(timedOut.resumeProgress)
        assertFalse(timedOut.awaitWindowAfterResume)
        assertFalse(timedOut.endsTask)
        assertTrue(timedOut.timedOut)

        val pending = Mode1InterventionPrompt(
            Mode1InterventionRequest.CheckoutReview(1, "shop.app", "核对订单", timeoutSeconds = 0L),
            sandbox = false,
        )
        assertEquals(Mode1InterventionDecision.TimedOut, coordinator.awaitDecision(pending) { false })
        assertEquals(Mode1InterventionDecision.TimedOut, pending.decision.getNow(null))
    }

    @Test
    fun emergencyStopGenerationLossAndSessionHaltOverrideRecoveryIntent() {
        val stoppedBus = EmergencyStopBus()
        val stopped = InterventionCoordinator(stoppedBus, requireNotNull(stoppedBus.dispatchGeneration()))
        stoppedBus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        assertEquals(
            Mode1InterventionDecision.Cancel,
            stopped.resolve(Mode1InterventionDecision.ClarificationAnswer("继续"), false, false).decision,
        )

        val generationBus = EmergencyStopBus()
        val generation = requireNotNull(generationBus.dispatchGeneration())
        val invalidated = InterventionCoordinator(generationBus, generation)
        generationBus.reset()
        assertEquals(
            Mode1InterventionDecision.Cancel,
            invalidated.resolve(Mode1InterventionDecision.AuthDoneResume, false, false).decision,
        )

        assertEquals(
            Mode1InterventionDecision.Cancel,
            coordinator().resolve(Mode1InterventionDecision.ClarificationAnswer("继续"), false, sessionHalted = true).decision,
        )

        val waitingBus = EmergencyStopBus()
        val waitingGeneration = requireNotNull(waitingBus.dispatchGeneration())
        val waiting = InterventionCoordinator(waitingBus, waitingGeneration)
        val pending = Mode1InterventionPrompt(
            Mode1InterventionRequest.CheckoutReview(2, "shop.app", "核对订单"),
            sandbox = false,
        )
        pending.decision.complete(Mode1InterventionDecision.AuthDoneResume)
        waitingBus.triggerKill(EmergencyStopSource.FLOATING_PILL)
        assertEquals(Mode1InterventionDecision.Cancel, waiting.awaitDecision(pending) { false })
    }

    @Test
    fun pauseStateIsOwnedByCoordinator() {
        val coordinator = coordinator()
        assertFalse(coordinator.isWaitingForResume())
        coordinator.markWaitingForResume()
        assertTrue(coordinator.isWaitingForResume())
        coordinator.markResumed()
        assertFalse(coordinator.isWaitingForResume())
    }

    private fun coordinator(): InterventionCoordinator {
        val bus = EmergencyStopBus()
        return InterventionCoordinator(bus, requireNotNull(bus.dispatchGeneration()))
    }
}
