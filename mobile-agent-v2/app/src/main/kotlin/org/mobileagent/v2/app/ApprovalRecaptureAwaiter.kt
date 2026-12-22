package org.mobileagent.v2.app

import kotlin.math.min

/** Polls for the task window to return and remain stable after approval closes. */
internal object ApprovalRecaptureAwaiter {
    fun <T> await(
        expectedPackageName: String?,
        nowMillis: () -> Long,
        read: () -> T?,
        isRestored: (T, String?) -> Boolean,
        isStopped: () -> Boolean,
        sleep: (Long) -> Unit,
        maxWaitMillis: Long = 1_500L,
        stableMillis: Long = 150L,
    ): T {
        require(maxWaitMillis > 0L && stableMillis >= 0L)
        val deadline = nowMillis() + maxWaitMillis
        while (nowMillis() < deadline) {
            check(!isStopped() && !Thread.currentThread().isInterrupted) { "Approval interrupted" }
            val candidate = read()
            if (candidate != null && isRestored(candidate, expectedPackageName)) {
                val stableUntil = min(deadline, nowMillis() + stableMillis)
                while (nowMillis() < stableUntil) {
                    check(!isStopped() && !Thread.currentThread().isInterrupted) { "Approval interrupted" }
                    sleep(min(50L, stableUntil - nowMillis()))
                }
                check(!isStopped() && !Thread.currentThread().isInterrupted) { "Approval interrupted" }
                val stable = read()
                if (stable != null && isRestored(stable, expectedPackageName)) return stable
            }
            val remaining = deadline - nowMillis()
            if (remaining > 0L) sleep(min(50L, remaining))
        }
        error("Target window did not return after approval")
    }
}
