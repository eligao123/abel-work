package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class Mode1TransientDriftRetryWaitTest {
    private val refusal = TaskRunResult("run", false, ACTION_EXECUTION_REFUSED)

    @Test
    fun cancellationDuringLongDelayStopsEarlyAndSkipsContinuation() {
        var checks = 0
        val retry = Mode1TransientDriftRetry(delayMs = 5_000L)
        val started = System.nanoTime()
        val allowed = retry.awaitRetry(
            refusal,
            targetDrift = true,
            remainingSteps = 3,
            canContinue = { checks++; checks <= 2 },
        ) { }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertFalse(allowed)
        assertTrue(checks >= 3)
        assertTrue(elapsedMs < 1_000L, "expected early cancellation, took $elapsedMs ms")
    }

    @Test
    fun interruptDuringLongDelayRestoresFlagAndStopsEarly() {
        val entered = CountDownLatch(1)
        val outcome = AtomicReference<Boolean?>(null)
        val flagAfter = AtomicBoolean(false)
        val elapsed = AtomicLong()
        val worker = Thread {
            val started = System.nanoTime()
            outcome.set(
                Mode1TransientDriftRetry(delayMs = 10_000L).awaitRetry(
                    refusal,
                    targetDrift = true,
                    remainingSteps = 3,
                    canContinue = { true },
                ) { entered.countDown() },
            )
            elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            flagAfter.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(1_000L)
        assertFalse(worker.isAlive)
        assertEquals(false, outcome.get())
        assertTrue(flagAfter.get(), "interrupt flag must stay restored")
        assertTrue(elapsed.get() < 1_000L)
    }

    @Test
    fun normalDelayCompletesAndAllowsContinuation() {
        var scheduled = false
        val started = System.nanoTime()
        val allowed = Mode1TransientDriftRetry(delayMs = 60L).awaitRetry(
            refusal,
            targetDrift = true,
            remainingSteps = 3,
            canContinue = { true },
        ) { scheduled = true }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(allowed)
        assertTrue(scheduled)
        assertTrue(elapsedMs >= 50L, "delay did not elapse: $elapsedMs ms")
        assertTrue(elapsedMs < 1_000L)
    }
}