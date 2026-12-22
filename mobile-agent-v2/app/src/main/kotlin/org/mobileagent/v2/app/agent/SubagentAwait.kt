package org.mobileagent.v2.app.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.mobileagent.v2.app.agent.contracts.SubagentOutcome
import org.mobileagent.v2.app.agent.contracts.SubagentSpec

/**
 * Bounded bridge for synchronous review callbacks that must wait for an immediate subagent.
 * A stalled coordinator can never hang the caller: timeout and interruption return null (fail-closed).
 */
internal object SubagentAwait {
    const val DEFAULT_REVIEW_TIMEOUT_MS: Long = 2_000L

    fun awaitReviewOutcome(
        coordinator: DefaultSubagentCoordinator,
        spec: SubagentSpec,
        timeoutMs: Long = DEFAULT_REVIEW_TIMEOUT_MS,
        isCancelled: () -> Boolean = { false },
        block: suspend () -> SubagentOutcome,
    ): SubagentOutcome? {
        if (timeoutMs <= 0L || isCancelled() || Thread.currentThread().isInterrupted) return null
        return try {
            runBlocking {
                withTimeoutOrNull(timeoutMs) {
                    val outcome = coordinator.submitAndAwait(spec, block)
                    outcome.takeUnless { isCancelled() }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: CancellationException) {
            null
        }
    }
}