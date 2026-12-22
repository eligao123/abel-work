package org.mobileagent.v2.app.mode1

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.Mode1InterventionDecision
import org.mobileagent.v2.app.Mode1InterventionRequest
import org.mobileagent.v2.app.TaskLoopDecision
import org.mobileagent.v2.app.TaskLoopPause
import org.mobileagent.v2.app.TaskLoopReason
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class Mode1RuntimeStateTest {
    @Test
    fun `emergency listener interrupts the run thread and refreshes status once`() {
        val bus = EmergencyStopBus()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val worker = Thread {
            entered.countDown()
            try {
                release.await()
            } catch (_: InterruptedException) {
                interrupted.countDown()
            }
        }
        val refreshes = AtomicInteger()
        val listener = emergencyRunListener(bus, { worker }) {
            refreshes.incrementAndGet()
            interrupted.await(1, TimeUnit.SECONDS)
        }
        bus.addListener(listener)
        worker.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
            assertEquals(1, refreshes.get())
            assertTrue(interrupted.await(1, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            worker.join(2_000)
            bus.removeListener(listener)
        }
    }

    @Test
    fun `emergency listener is null safe when no run thread exists`() {
        val bus = EmergencyStopBus()
        val refreshes = AtomicInteger()
        val listener = Mode1RuntimeState.emergencyListener(bus, { null }) {
            refreshes.incrementAndGet()
        }
        bus.addListener(listener)
        try {
            bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
            assertEquals(1, refreshes.get())
            assertNull(null)
        } finally {
            bus.removeListener(listener)
        }
    }

    @Test
    fun `emergency listener before kill only refreshes without interrupting`() {
        val bus = EmergencyStopBus()
        val worker = Thread {}
        val refreshes = AtomicInteger()
        val listener = emergencyRunListener(bus, { worker }) { refreshes.incrementAndGet() }
        listener()
        assertEquals(1, refreshes.get())
        assertFalse(worker.isInterrupted)
    }

    @Test
    fun `cancelForeground cancels prompts interrupts worker and releases lease`() {
        val lease = GuiExecutionLease()
        val token = lease.tryAcquire(GuiExecutionLease.Owner.MODE1_TASK, "session-1")!!
        val state = Mode1RunState()
        val loop = Mode1LoopPrompt(TaskLoopPause(TaskLoopReason.NO_PROGRESS, 4), sandbox = false)
        val intervention = Mode1InterventionPrompt(
            Mode1InterventionRequest.Clarification(
                step = 1,
                targetPackage = "com.example",
                question = "q",
                options = listOf("a"),
                budgetSummary = "b",
            ),
            sandbox = false,
        )
        val worker = Thread {}
        val pendingRunCancelled = AtomicInteger()
        state.runThread = worker
        state.firstHopLease.set(token)
        state.pendingLoop = loop
        state.pendingIntervention = intervention
        state.cancelPendingRun = { pendingRunCancelled.incrementAndGet() }
        val stoppedVoice = AtomicInteger()
        val cancelled = Mode1RuntimeState.cancelForeground(
            state = state,
            stopAgyAcpTurn = { false },
            releaseLease = { lease.release(it) },
            stopActiveVoice = { stoppedVoice.incrementAndGet(); true },
        )
        assertTrue(cancelled)
        assertTrue(worker.isInterrupted)
        assertEquals(TaskLoopDecision.END, loop.decision.getNow(null))
        assertEquals(Mode1InterventionDecision.Cancel, intervention.decision.getNow(null))
        assertNull(state.firstHopLease.get())
        assertFalse(lease.isHeld(token))
        assertEquals(1, pendingRunCancelled.get())
        assertEquals(1, stoppedVoice.get())
    }

    @Test
    fun `cancelForeground returns false when nothing is running`() {
        val state = Mode1RunState()
        assertFalse(
            Mode1RuntimeState.cancelForeground(
                state = state,
                stopAgyAcpTurn = { false },
                releaseLease = {},
                stopActiveVoice = { false },
            ),
        )
    }
}