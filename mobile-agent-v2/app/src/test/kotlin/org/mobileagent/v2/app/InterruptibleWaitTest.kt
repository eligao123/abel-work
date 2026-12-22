package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class InterruptibleWaitTest {
    @Test
    fun cancellationDuringLongWaitReturnsEarly() {
        var checks = 0
        val started = System.nanoTime()
        val completed = InterruptibleWait.sleep(
            delayMs = 5_000L,
            sliceMs = 20L,
            isCancelled = { checks++; checks >= 2 },
        )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertFalse(completed)
        assertTrue(checks >= 2)
        assertTrue(elapsedMs < 1_000L, "expected early cancellation, took $elapsedMs ms")
    }

    @Test
    fun interruptStopsWaitAndRestoresInterruptFlag() {
        val entered = CountDownLatch(1)
        val completed = AtomicBoolean(true)
        val flagAfter = AtomicBoolean(false)
        val elapsed = java.util.concurrent.atomic.AtomicLong()
        val worker = Thread {
            val started = System.nanoTime()
            val result = InterruptibleWait.sleep(
                delayMs = 10_000L,
                sliceMs = 20L,
                isCancelled = {
                    entered.countDown()
                    false
                },
            )
            elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            completed.set(result)
            flagAfter.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(1_000L)
        assertFalse(worker.isAlive)
        assertFalse(completed.get())
        assertTrue(flagAfter.get(), "interrupt flag must stay restored")
        assertTrue(elapsed.get() < 1_000L)
    }

    @Test
    fun normalWaitCompletesFullDelay() {
        val started = System.nanoTime()
        assertTrue(InterruptibleWait.sleep(delayMs = 60L, sliceMs = 20L))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(elapsedMs >= 50L, "wait returned too early: $elapsedMs ms")
        assertTrue(elapsedMs < 1_000L)
    }
}