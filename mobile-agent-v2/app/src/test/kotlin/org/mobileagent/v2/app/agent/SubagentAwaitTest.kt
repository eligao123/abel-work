package org.mobileagent.v2.app.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import org.mobileagent.v2.app.agent.contracts.SubagentOutcome
import org.mobileagent.v2.app.agent.contracts.SubagentSpec
import org.mobileagent.v2.app.agent.contracts.SubagentState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SubagentAwaitTest {
    private fun waitUntil(timeoutMs: Long = 1_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(5L)
        }
        return condition()
    }

    @Test
    fun normalReviewReturnsOutcomeAndReleasesCoordinatorSlot() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = DefaultSubagentCoordinator(scope)
        try {
            val spec = SubagentSpec("review-ok", "gate2-review", "page")
            val outcome = SubagentAwait.awaitReviewOutcome(coordinator, spec) {
                SubagentOutcome(spec.id, SubagentState.NEEDS_GATE2, "待审批", "reason")
            }
            assertEquals(SubagentState.NEEDS_GATE2, outcome?.state)
            assertEquals("reason", outcome?.requiresGate2Reason)
            assertTrue(waitUntil { coordinator.activeCount() == 0 })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun timeoutBoundsAStalledReviewAndCancelsIt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = DefaultSubagentCoordinator(scope)
        try {
            val spec = SubagentSpec("review-timeout", "gate2-review", "page")
            val started = System.nanoTime()
            val outcome = SubagentAwait.awaitReviewOutcome(
                coordinator,
                spec,
                timeoutMs = 80L,
            ) {
                awaitCancellation()
                error("unreachable")
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertNull(outcome)
            assertTrue(elapsedMs < 1_000L, "timeout did not bound wait: $elapsedMs ms")
            assertTrue(waitUntil { coordinator.activeCount() == 0 })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun interruptWakesReviewWaitAndRestoresFlag() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = DefaultSubagentCoordinator(scope)
        try {
            val spec = SubagentSpec("review-interrupt", "gate2-review", "page")
            val entered = CountDownLatch(1)
            val outcome = AtomicReference<SubagentOutcome?>(null)
            val flagAfter = AtomicBoolean(false)
            val elapsed = AtomicLong()
            val worker = Thread {
                val started = System.nanoTime()
                outcome.set(
                    SubagentAwait.awaitReviewOutcome(
                        coordinator,
                        spec,
                        timeoutMs = 5_000L,
                    ) {
                        entered.countDown()
                        awaitCancellation()
                        error("unreachable")
                    },
                )
                elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                flagAfter.set(Thread.currentThread().isInterrupted)
            }
            worker.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            worker.interrupt()
            worker.join(1_500L)
            assertFalse(worker.isAlive, "interrupt must wake runBlocking promptly")
            assertNull(outcome.get())
            assertTrue(flagAfter.get(), "interrupt flag must stay restored")
            assertTrue(elapsed.get() < 1_500L)
            assertTrue(waitUntil { coordinator.activeCount() == 0 })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun alreadyCancelledCallDoesNotStartSubagent() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = DefaultSubagentCoordinator(scope)
        try {
            val spec = SubagentSpec("review-cancelled", "gate2-review", "page")
            val outcome = SubagentAwait.awaitReviewOutcome(
                coordinator,
                spec,
                isCancelled = { true },
            ) {
                fail("cancelled review must not launch")
            }
            assertNull(outcome)
            assertEquals(0, coordinator.activeCount())
        } finally {
            scope.cancel()
        }
    }
}