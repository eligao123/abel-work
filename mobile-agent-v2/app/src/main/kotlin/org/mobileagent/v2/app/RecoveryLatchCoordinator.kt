package org.mobileagent.v2.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot recovery gate with safe handoff from asynchronous startup.
 *
 * Completion is always released: both the submitted task's finally block and a failed
 * submission (for example RejectedExecutionException after executor shutdown) count the
 * latch down, so waiters cannot hang forever. Waiting is bounded and interruption-safe.
 */
internal class RecoveryLatchCoordinator(
    private val defaultTimeoutMillis: Long = DEFAULT_TIMEOUT_MS,
) {
    private val started = AtomicBoolean(false)
    private val completed = CountDownLatch(1)

    fun start(
        beforeSubmit: () -> Unit = {},
        submit: (() -> Unit) -> Unit,
        task: () -> Unit,
    ): Boolean {
        if (!started.compareAndSet(false, true)) return false
        val wrapped = {
            try {
                task()
            } finally {
                markCompleted()
            }
        }
        return try {
            beforeSubmit()
            submit(wrapped)
            true
        } catch (error: Throwable) {
            markCompleted()
            if (error is Error) throw error
            false
        }
    }

    /** Releases recovery waiters immediately; safe to call more than once. */
    fun markCompleted() {
        completed.countDown()
    }

    fun await(timeoutMillis: Long = defaultTimeoutMillis): Boolean {
        return try {
            completed.await(timeoutMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10_000L
    }
}
