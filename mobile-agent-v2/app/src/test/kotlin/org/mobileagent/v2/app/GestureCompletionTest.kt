package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class GestureCompletionTest {
    @Test
    fun acceptedGestureWaitsForTheFirstCallback() {
        val bus = EmergencyStopBus()
        val generation = requireNotNull(bus.dispatchGeneration())
        val callback = CompletableFuture<(Boolean) -> Unit>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val action = executor.submit<Boolean> {
                awaitGestureResult(bus, generation, Long.MAX_VALUE, { 0L }) { finish ->
                    callback.complete(finish)
                    true
                }.executed
            }
            val finish = callback.get(2, TimeUnit.SECONDS)
            assertFalse(action.isDone)
            finish(true)
            finish(false)
            assertTrue(action.get(2, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun cancelledRejectedAndExpiredGesturesFailClosed() {
        val bus = EmergencyStopBus()
        val generation = requireNotNull(bus.dispatchGeneration())
        val cancelled = awaitGestureResult(bus, generation, 10L, { 0L }) { finish -> finish(false); true }
        assertFalse(cancelled.executed)
        assertTrue(cancelled.outcomeUnknown)

        val rejected = awaitGestureResult(bus, generation, 10L, { 0L }) { finish -> finish(true); false }
        assertFalse(rejected.executed)
        assertFalse(rejected.outcomeUnknown)

        val expiredBefore = awaitGestureResult(bus, generation, 9L, { 10L }) { error("expired gesture submitted") }
        assertFalse(expiredBefore.executed)
        assertFalse(expiredBefore.outcomeUnknown)

        val tooLongBefore = awaitGestureResult(bus, generation, 9L, { 2L }, 8L) { error("long gesture submitted") }
        assertFalse(tooLongBefore.executed)
        assertFalse(tooLongBefore.outcomeUnknown)

        val timedOutAfterSubmit = awaitGestureResult(bus, generation, 1L, { 0L }) { true }
        assertFalse(timedOutAfterSubmit.executed)
        assertTrue(timedOutAfterSubmit.outcomeUnknown)

        var now = 0L
        val lateAfterSubmit = awaitGestureResult(bus, generation, 10L, { now }) { finish ->
            now = 10
            finish(true)
            true
        }
        assertFalse(lateAfterSubmit.executed)
        assertTrue(lateAfterSubmit.outcomeUnknown)
    }

    @Test
    fun killWakesWaitingWorkerAndLateCompletionCannotReviveGesture() {
        val bus = EmergencyStopBus()
        val generation = requireNotNull(bus.dispatchGeneration())
        val submitted = CompletableFuture<(Boolean) -> Unit>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<org.mobileagent.v2.spi.ActionExecutionResult> {
                awaitGestureResult(bus, generation, Long.MAX_VALUE, { 0L }) { finish ->
                    submitted.complete(finish)
                    true
                }
            }
            val finish = submitted.get(2, TimeUnit.SECONDS)
            bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
            bus.reset()
            finish(true)
            val action = result.get(2, TimeUnit.SECONDS)
            assertFalse(action.executed)
            assertTrue(action.outcomeUnknown)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun interruptReturnsFailureWithInterruptFlagPreserved() {
        val bus = EmergencyStopBus()
        val submitted = CountDownLatch(1)
        val interrupted = AtomicBoolean()
        val executed = AtomicBoolean(true)
        val outcomeUnknown = AtomicBoolean(false)
        val worker = Thread {
            val action = awaitGestureResult(bus, requireNotNull(bus.dispatchGeneration()), Long.MAX_VALUE, { 0L }) {
                submitted.countDown()
                true
            }
            executed.set(action.executed)
            outcomeUnknown.set(action.outcomeUnknown)
            interrupted.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        try {
            assertTrue(submitted.await(2, TimeUnit.SECONDS))
            worker.interrupt()
            worker.join(2000)
            assertFalse(worker.isAlive)
            assertFalse(executed.get())
            assertTrue(outcomeUnknown.get())
            assertTrue(interrupted.get())
        } finally {
            worker.interrupt()
        }
    }
}
