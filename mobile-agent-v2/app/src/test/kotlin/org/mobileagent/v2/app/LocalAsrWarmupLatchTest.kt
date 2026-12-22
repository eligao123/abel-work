package org.mobileagent.v2.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalAsrWarmupLatchTest {
    @Test
    fun acquireIsIdempotentUntilReset() {
        val latch = LocalAsrWarmupLatch()
        assertFalse(latch.isRequested())
        assertTrue(latch.tryAcquire())
        assertTrue(latch.isRequested())
        assertFalse(latch.tryAcquire())
        latch.reset()
        assertFalse(latch.isRequested())
        assertTrue(latch.tryAcquire())
    }

    @Test
    fun concurrentAcquireAllowsOnlyOneWinner() {
        val latch = LocalAsrWarmupLatch()
        val workers = 8
        val pool = Executors.newFixedThreadPool(workers)
        val start = CountDownLatch(1)
        val winners = AtomicInteger(0)
        try {
            repeat(workers) {
                pool.execute {
                    start.await()
                    if (latch.tryAcquire()) winners.incrementAndGet()
                }
            }
            start.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, winners.get())
        assertTrue(latch.isRequested())
    }
}