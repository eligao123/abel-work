package org.mobileagent.v2.app

import java.util.concurrent.TimeUnit

/**
 * Small polling wait for background workers.
 *
 * The wait is split into short slices so emergency-stop, cancellation predicates, and
 * thread interruption are observed promptly without ever swallowing InterruptedException.
 */
internal object InterruptibleWait {
    const val DEFAULT_SLICE_MS: Long = 20L

    /**
     * Waits up to [delayMs]. Returns true only when the whole delay elapsed while
     * [isCancelled] stayed false and the thread was not interrupted.
     *
     * On interruption the interrupt flag is restored before returning false.
     */
    fun sleep(
        delayMs: Long,
        sliceMs: Long = DEFAULT_SLICE_MS,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        if (delayMs <= 0L) return true
        val slice = sliceMs.coerceAtLeast(1L)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs)
        while (true) {
            if (Thread.currentThread().isInterrupted) return false
            if (isCancelled()) return false
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) return true
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
            try {
                Thread.sleep(minOf(slice, remainingMs))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }
}