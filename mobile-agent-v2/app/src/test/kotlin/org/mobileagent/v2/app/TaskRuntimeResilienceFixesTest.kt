package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class TaskRuntimeResilienceFixesTest {
    @Test
    fun trajectoryFeedbackWaitCompletesWhenRecordAppearsOnThirdPoll() {
        val polls = AtomicInteger()
        val started = System.nanoTime()
        val found = TrajectoryFeedbackWait.awaitRecord(
            exists = { polls.incrementAndGet() >= 3 },
            isCancelled = { false },
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertTrue(found)
        assertEquals(3, polls.get())
        assertTrue(elapsedMs < 500L, "third poll should finish quickly, took $elapsedMs ms")
    }

    @Test
    fun trajectoryFeedbackWaitStopsOnInterruptAndRestoresInterruptFlag() {
        val entered = CountDownLatch(1)
        val result = AtomicBoolean(true)
        val flagAfter = AtomicBoolean(false)
        val elapsed = AtomicLong()
        val worker = Thread {
            val started = System.nanoTime()
            result.set(
                TrajectoryFeedbackWait.awaitRecord(
                    exists = { entered.countDown(); false },
                    isCancelled = { false },
                )
            )
            elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            flagAfter.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(1_000L)

        assertFalse(worker.isAlive)
        assertFalse(result.get())
        assertTrue(flagAfter.get(), "interrupt flag must stay restored")
        assertTrue(elapsed.get() < 500L, "interrupt must abort wait promptly, took ${elapsed.get()} ms")
    }

    @Test
    fun trajectoryFeedbackWaitStopsWhenEmergencyStopOrCancelSignalIsSet() {
        val entered = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val result = AtomicBoolean(true)
        val elapsed = AtomicLong()
        val worker = Thread {
            val started = System.nanoTime()
            result.set(
                TrajectoryFeedbackWait.awaitRecord(
                    exists = { entered.countDown(); false },
                    isCancelled = { cancelled.get() },
                )
            )
            elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        }
        worker.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        cancelled.set(true)
        worker.join(1_000L)

        assertFalse(worker.isAlive)
        assertFalse(result.get())
        assertTrue(elapsed.get() < 500L, "cancel should not run the full 1s wait, took ${elapsed.get()} ms")
    }

    private class FakeRelay(private val onStop: () -> Unit) {
        fun stop() = onStop()
    }

    @Test
    fun lazyStopGuardSkipsUninitializedFactoryAndStopsInitializedDelegate() {
        var constructions = 0
        var stops = 0
        val delegate: Lazy<FakeRelay> = lazy {
            constructions += 1
            FakeRelay { stops += 1 }
        }

        assertFalse(LazyStopGuard.stopIfInitialized(delegate) { it.stop() })
        assertEquals(0, constructions, "stop must not trigger lazy construction")
        assertEquals(0, stops)

        delegate.value // Explicit initialization, as when the overlay relay was actually opened.
        assertTrue(LazyStopGuard.stopIfInitialized(delegate) { it.stop() })
        assertEquals(1, constructions)
        assertEquals(1, stops)
    }

    @Test
    fun recoveryLatchReturnsImmediatelyWhenSubmitRejects() {
        val coordinator = RecoveryLatchCoordinator()
        val ran = AtomicBoolean(false)
        val started = System.nanoTime()
        val scheduled = coordinator.start(
            submit = { throw RejectedExecutionException("executor closed") },
            task = { ran.set(true) },
        )
        val awaitReturned = coordinator.await(10_000L)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertFalse(scheduled)
        assertFalse(ran.get())
        assertTrue(awaitReturned)
        assertTrue(elapsedMs < 500L, "rejected submit must not hang await, took $elapsedMs ms")
    }

    @Test
    fun recoveryLatchTimesOutAndRestoresInterruptFlagOnInterrupt() {
        val coordinator = RecoveryLatchCoordinator()
        val scheduled = coordinator.start(submit = { /* never run the task */ }, task = {})
        assertTrue(scheduled)

        val timeoutStart = System.nanoTime()
        val completed = coordinator.await(timeoutMillis = 80L)
        val timeoutElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timeoutStart)
        assertFalse(completed)
        assertTrue(timeoutElapsedMs >= 50L, "timeout returned too early: $timeoutElapsedMs ms")
        assertTrue(timeoutElapsedMs < 1_000L, "timeout must be bounded: $timeoutElapsedMs ms")

        Thread.currentThread().interrupt()
        try {
            val interruptStart = System.nanoTime()
            val interruptedResult = coordinator.await(timeoutMillis = 10_000L)
            val interruptElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - interruptStart)
            assertFalse(interruptedResult)
            assertTrue(Thread.currentThread().isInterrupted, "interrupt flag must stay restored")
            assertTrue(interruptElapsedMs < 500L, "interrupt must return promptly, took $interruptElapsedMs ms")
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun recoveryLatchCompletesNormallyOnTaskFinish() {
        val coordinator = RecoveryLatchCoordinator()
        val ran = AtomicBoolean(false)
        assertTrue(coordinator.start(submit = { it() }, task = { ran.set(true) }))
        assertTrue(coordinator.await(1_000L))
        assertTrue(ran.get())
    }
}
