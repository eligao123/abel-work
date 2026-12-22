package org.mobileagent.v2.app

/**
 * Bounded, interruptible polling wait for trajectory feedback persistence.
 *
 * The collector may still be inserting the just-finished turn on another worker, so the
 * feedback worker waits briefly for the foreign-key parent row to exist. Polling is split
 * into short slices that observe both thread interruption and emergency-stop/cancellation
 * so neither shutdown nor a user-visible halt waits for the full timeout.
 */
internal object TrajectoryFeedbackWait {
    const val MAX_ATTEMPTS: Int = 40
    const val POLL_INTERVAL_MS: Long = 25L

    fun awaitRecord(
        exists: () -> Boolean,
        isCancelled: () -> Boolean = { false },
        maxAttempts: Int = MAX_ATTEMPTS,
        pollIntervalMs: Long = POLL_INTERVAL_MS,
    ): Boolean {
        if (maxAttempts <= 0) return false
        repeat(maxAttempts) { attempt ->
            if (Thread.currentThread().isInterrupted || isCancelled()) return false
            if (exists()) return true
            if (attempt == maxAttempts - 1) return false
            val waited = InterruptibleWait.sleep(
                delayMs = pollIntervalMs,
                sliceMs = pollIntervalMs.coerceAtLeast(1L),
                isCancelled = { Thread.currentThread().isInterrupted || isCancelled() },
            )
            if (!waited) return false
        }
        return false
    }
}
