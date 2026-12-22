package org.mobileagent.v2.app.mode1

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.Mode1InterventionDecision
import org.mobileagent.v2.app.Mode1InterventionRequest

class Mode1LaunchStateTest {
    @Test
    fun `isMode1ExecutionActive is table driven over all launch flags`() {
        val cases = listOf(
            Triple(false, false, false) to false,
            Triple(true, false, false) to true,
            Triple(false, true, false) to true,
            Triple(false, false, true) to true,
            Triple(true, true, true) to true,
            Triple(true, false, true) to true,
        )
        cases.forEach { (flags, expected) ->
            assertEquals(expected, isMode1ExecutionActive(flags.first, flags.second, flags.third))
        }
    }

    @Test
    fun `Mode1RuntimeState execution active matches top level helper`() {
        assertEquals(true, Mode1RuntimeState.isExecutionActive(runThreadPresent = false, firstHopInFlight = true, runningTask = false))
        assertEquals(false, Mode1RuntimeState.isExecutionActive(runThreadPresent = false, firstHopInFlight = false, runningTask = false))
    }

    @Test
    fun `Mode1RunState defaults are idle and empty`() {
        val state = Mode1RunState()
        assertNull(state.runThread)
        assertFalse(state.firstHopInFlight)
        assertFalse(state.runningTask)
        assertEquals(0, state.currentStep)
        assertEquals("", state.lastTaskId)
        assertNull(state.activity)
        assertNull(state.activeSession)
    }

    @Test
    fun `checkout acknowledgement only applies to pending payment handoff`() {
        val payment = Mode1InterventionPrompt(
            Mode1InterventionRequest.PaymentAuthHandoff(
                step = 2,
                targetPackage = "com.shop",
                reasonSummary = "pay",
                actionSummary = "submit order",
                budgetSummary = "10",
                checkoutSummary = "order summary",
            ),
            sandbox = false,
        )
        payment.acknowledgeCheckout()
        assertTrue(payment.checkoutAcknowledged)
        payment.decision.complete(Mode1InterventionDecision.AuthDoneResume)
        val completed = Mode1InterventionPrompt(
            Mode1InterventionRequest.PaymentAuthHandoff(
                step = 3,
                targetPackage = "com.shop",
                reasonSummary = "pay",
                actionSummary = "submit order",
                budgetSummary = "10",
            ),
            sandbox = false,
        )
        completed.decision.complete(Mode1InterventionDecision.AuthDoneResume)
        completed.acknowledgeCheckout()
        assertFalse(completed.checkoutAcknowledged)
    }
}