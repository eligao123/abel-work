package org.mobileagent.v2.app.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.mobileagent.v2.app.agent.contracts.SubagentCoordinator
import org.mobileagent.v2.app.agent.contracts.SubagentOutcome
import org.mobileagent.v2.app.agent.contracts.SubagentSpec
import org.mobileagent.v2.app.agent.contracts.SubagentState

/** The count callback runs synchronously on the thread that changes the count. */
class DefaultSubagentCoordinator(
    private val scope: CoroutineScope,
    private val onActiveCountChanged: (Int) -> Unit = {},
) : SubagentCoordinator {
    private val lock = Any()
    private val activeJobs = mutableMapOf<String, Job>()
    private val outcomes = mutableMapOf<String, SubagentOutcome>()

    override fun submit(spec: SubagentSpec, block: suspend () -> SubagentOutcome): String {
        launch(spec, block)
        return spec.id
    }

    internal suspend fun submitAndAwait(spec: SubagentSpec, block: suspend () -> SubagentOutcome): SubagentOutcome {
        val result = CompletableDeferred<SubagentOutcome>()
        val job = launch(spec, block) { result.complete(it) }
        return try {
            result.await()
        } finally {
            // The coordinator scope outlives the waiter, so propagate an abandoned wait explicitly.
            if (!result.isCompleted) job.cancel()
        }
    }

    private fun launch(
        spec: SubagentSpec,
        block: suspend () -> SubagentOutcome,
        onFinished: (SubagentOutcome) -> Unit = {},
    ): Job {
        val id = spec.id
        val job = synchronized(lock) {
            check(id !in activeJobs) { "Subagent $id is already active" }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val runningJob = coroutineContext.job
                var outcome: SubagentOutcome? = null
                try {
                    synchronized(lock) {
                        outcomes[id] = SubagentOutcome(id, SubagentState.RUNNING, "")
                    }
                    outcome = coroutineScope {
                        ensureActive()
                        block()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    outcome = SubagentOutcome(id, SubagentState.FAILED, "子任务失败")
                } finally {
                    finish(id, runningJob, outcome)?.let(onFinished)
                }
            }
            activeJobs[id] = job
            outcomes[id] = SubagentOutcome(id, SubagentState.PENDING, "")
            notifyActiveCountChanged()
            job
        }
        // Completion also covers cancellation before the coroutine body enters its try block.
        job.invokeOnCompletion { finish(id, job, null)?.let(onFinished) }
        job.start()
        return job
    }

    override fun cancel(id: String) {
        val job = synchronized(lock) { activeJobs[id] }
        job?.cancel()
    }

    override fun activeCount(): Int = synchronized(lock) { activeJobs.size }

    override fun latestOutcome(id: String): SubagentOutcome? = synchronized(lock) { outcomes[id] }

    private fun finish(id: String, job: Job, outcome: SubagentOutcome?): SubagentOutcome? = synchronized(lock) {
        if (activeJobs[id] !== job) return null
        val finalOutcome = if (job.isCancelled || outcome == null) {
            SubagentOutcome(id, SubagentState.CANCELLED, "子任务已取消")
        } else {
            outcome
        }
        outcomes[id] = finalOutcome
        activeJobs.remove(id)
        notifyActiveCountChanged()
        finalOutcome
    }

    private fun notifyActiveCountChanged() {
        // The lock preserves notification order. Observer failures stay outside the task lifecycle.
        runCatching { onActiveCountChanged(activeJobs.size) }
    }
}
