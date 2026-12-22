package org.mobileagent.v2.app.tool.approval

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** One-shot result gate shared by the Activity callback and its waiting tool thread. */
class HighRiskApprovalWaitGate {
    private sealed interface State {
        data object Pending : State
        data class Completed(val credential: HighRiskApprovalCredential?) : State
        data object Cancelled : State
    }

    private val state = AtomicReference<State>(State.Pending)
    private val finished = CountDownLatch(1)

    fun complete(credential: HighRiskApprovalCredential?): Boolean {
        val accepted = state.compareAndSet(State.Pending, State.Completed(credential))
        if (accepted) finished.countDown()
        return accepted
    }

    fun cancel(): Boolean {
        val accepted = state.compareAndSet(State.Pending, State.Cancelled)
        if (accepted) finished.countDown()
        return accepted
    }

    fun await(deadlineNanos: Long, shouldCancel: () -> Boolean = { false }): HighRiskApprovalCredential? {
        while (state.get() === State.Pending) {
            if (runCatching(shouldCancel).getOrDefault(true)) {
                cancel()
                return null
            }
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0L) {
                cancel()
                return null
            }
            finished.await(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(50L)), TimeUnit.NANOSECONDS)
        }
        return (state.get() as? State.Completed)?.credential
    }
}
