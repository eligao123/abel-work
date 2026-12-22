package org.mobileagent.v2.app.screen

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class AndroidPageCollectorWaitTest {
    @Test
    fun settleWaitCompletesConfiguredStepsWhenActive() {
        val started = System.nanoTime()
        assertTrue(awaitPageScrollSettle(active = { true }, stepDelayMs = 20L, steps = 2))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(elapsedMs >= 30L, "settle returned too early: $elapsedMs ms")
        assertTrue(elapsedMs < 1_000L)
    }

    @Test
    fun settleWaitStopsEarlyWhenActiveBecomesFalse() {
        var checks = 0
        val started = System.nanoTime()
        assertFalse(
            awaitPageScrollSettle(
                active = { checks++; checks <= 1 },
                stepDelayMs = 100L,
                steps = 6,
            ),
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(checks >= 2)
        assertTrue(elapsedMs < 500L, "expected early cancellation, took $elapsedMs ms")
    }

    @Test
    fun settleWaitInterruptRestoresFlagAndReturnsFalse() {
        val entered = CountDownLatch(1)
        val result = AtomicReference<Boolean?>(null)
        val flagAfter = AtomicBoolean(false)
        val elapsed = AtomicLong()
        val worker = Thread {
            val started = System.nanoTime()
            result.set(
                awaitPageScrollSettle(
                    active = {
                        entered.countDown()
                        true
                    },
                    stepDelayMs = 10_000L,
                    steps = 1,
                ),
            )
            elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            flagAfter.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(1_000L)
        assertFalse(worker.isAlive)
        assertEquals(false, result.get())
        assertTrue(flagAfter.get(), "interrupt flag must stay restored")
        assertTrue(elapsed.get() < 1_000L)
    }
}