package org.mobileagent.v2.app.tool.approval

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class HighRiskApprovalWaitGateTest {
    @Test
    fun refusalCompletesWithoutProducingCredential() {
        val gate = HighRiskApprovalWaitGate()
        assertTrue(gate.complete(null))
        assertNull(gate.await(System.nanoTime() + TimeUnit.SECONDS.toNanos(1)))
        assertFalse(gate.complete(credential()))
    }

    @Test
    fun timeoutReturnsWithoutCredential() {
        val gate = HighRiskApprovalWaitGate()
        assertNull(gate.await(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1)))
        assertFalse(gate.complete(credential()))
    }

    @Test
    fun emergencyStopWakesWaiterAndPreventsCredentialCompletion() {
        val bus = EmergencyStopBus()
        val gate = HighRiskApprovalWaitGate()
        val listener: () -> Unit = { gate.cancel() }
        bus.addListener(listener)
        val outcome = AtomicReference<HighRiskApprovalCredential?>(credential())
        val waiter = Thread {
            outcome.set(gate.await(System.nanoTime() + TimeUnit.SECONDS.toNanos(5)) { bus.isKilled() })
        }
        waiter.start()
        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        waiter.join(1_000L)
        bus.removeListener(listener)
        assertFalse(waiter.isAlive)
        assertNull(outcome.get())
        assertFalse(gate.complete(credential()))
    }

    private fun credential(): HighRiskApprovalCredential = HighRiskApprovalCredential(
        binding = HighRiskApprovalBinding("commit_order", "a".repeat(64), "fp", "capture", "plan", "step", "call", System.currentTimeMillis() + 10_000),
        token = org.mobileagent.v2.spi.SignedActionToken(byteArrayOf(1), byteArrayOf(2)),
        hardwareTier = ApprovalHardwareTier.STRONGBOX,
    )
}
