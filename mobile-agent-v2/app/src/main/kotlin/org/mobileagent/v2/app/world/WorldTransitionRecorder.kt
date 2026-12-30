package org.mobileagent.v2.app.world

import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.Mode1PlanStepStatus
import org.mobileagent.v2.app.Mode1TaskPlan
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Pairs a completed step with the first observation already needed by the next step. */
internal class WorldTransitionRecorder(
    private val store: WorldTransitionCasStore,
    private val executor: Executor,
    private val sessionId: String,
    private val taskId: String,
    private val gate1: Gate1TaintScanner,
    private val firewall: DehydrationFirewall,
    private val warn: (String) -> Unit,
    private val onTransitionRecorded: ((WorldTransitionRecord) -> Unit)? = null,
) {
    class Step(val index: Int, val monotonicNanos: Long) {
        var before: Mode1Capture? = null
        var after: Mode1Capture? = null
        var proposal: ActionProposal? = null
        var fastLaunchPackage: String? = null
        var outcome: String? = null
    }

    private data class Pending(
        val step: Step,
        val frame: AuditLogStore.Record,
        val plan: TaskPlanSlice,
        val inPaymentFlow: Boolean,
    )

    private var pending: Pending? = null
    private var recoveryCount = 0
    private var lastRecoveryReason: String? = null
    private val failedWrites = AtomicLong()

    val failedWriteCount: Long get() = failedWrites.get()

    fun recovered(step: Step?, reason: String) {
        step?.outcome = reason
        recoveryCount++
        lastRecoveryReason = reason
    }

    fun finish(
        step: Step,
        frame: AuditLogStore.Record,
        plan: Mode1TaskPlan?,
        inPaymentFlow: Boolean,
        awaitNextObservation: Boolean,
    ) {
        val active = plan?.activeStep()
        val transition = Pending(
            step, frame,
            TaskPlanSlice(
                planGoalSummary = plan?.understoodGoal,
                activeStepIndex = active?.index,
                activeStepTitle = active?.title,
                activeStepStatus = active?.status?.name,
                activeTargetApp = active?.targetApp,
                completedSteps = plan?.steps?.count { it.status == Mode1PlanStepStatus.DONE } ?: 0,
                totalSteps = plan?.steps?.size ?: 0,
                recoveryCount = recoveryCount,
                lastRecoveryReason = lastRecoveryReason,
            ),
            inPaymentFlow,
        )
        if (awaitNextObservation && (step.outcome == null || step.after == null)) {
            pending = transition
        } else {
            submit(transition, step.after)
        }
    }

    fun flush(next: Mode1Capture? = null) {
        val transition = pending ?: return
        pending = null
        submit(transition, next ?: transition.step.after)
    }

    private fun submit(transition: Pending, afterCapture: Mode1Capture?) {
        pendingWrites.incrementAndGet()
        try {
            executor.execute {
                try {
                    val saved = store.append(record(transition, afterCapture))
                    // Feed listeners asynchronously on this background executor; failures must never
                    // affect the world transition ledger write or its pending-write accounting.
                    runCatching {
                        (onTransitionRecorded ?: store.onRecorded)?.invoke(saved)
                    }
                } catch (failure: Exception) {
                    warnWriteFailed(failure)
                } finally {
                    pendingWrites.decrementAndGet()
                    synchronized(pendingMonitor) { pendingMonitor.notifyAll() }
                }
            }
        } catch (failure: Exception) {
            pendingWrites.decrementAndGet()
            synchronized(pendingMonitor) { pendingMonitor.notifyAll() }
            warnWriteFailed(failure)
        }
    }

    private fun record(pending: Pending, afterCapture: Mode1Capture?): WorldTransitionRecord {
        val step = pending.step
        val frame = pending.frame
        val before = step.before?.let { WorldLedgerSanitizer.observe(it, gate1, firewall, pending.inPaymentFlow) }
        val after = afterCapture?.let { WorldLedgerSanitizer.observe(it, gate1, firewall, pending.inPaymentFlow) }
        val originalSurface = step.before?.surface
        val observedSurface = afterCapture?.surface
        val outcome = step.outcome ?: if (
            originalSurface != null && observedSurface != null &&
            originalSurface.packageName == observedSurface.packageName &&
            originalSurface.surfaceFingerprint == observedSurface.surfaceFingerprint
        ) "NO_CHANGE" else "SUCCESS"
        val gate1Status = if (outcome == "AUTH_REQUIRED" && frame.gate1Status == "UNSCANNED" &&
            before != null && !before.tainted
        ) "PASS" else frame.gate1Status
        return WorldTransitionRecord(
            sessionId = sessionId,
            taskId = taskId,
            stepIndex = step.index,
            recordedAtMs = frame.timestampMs,
            monotonicNanos = step.monotonicNanos,
            taskPlan = pending.plan,
            beforePackage = before?.packageName,
            beforeSurfaceFingerprint = before?.fingerprint,
            beforeNodeCount = before?.nodeCount,
            beforeRawBytes = before?.rawBytes,
            beforeDehydratedBytes = before?.dehydratedBytes,
            beforeUiSummary = before?.summary,
            actionId = step.proposal?.actionId,
            actionKind = step.proposal?.actionKind?.name
                ?: ActionKind.LAUNCH_APP.name.takeIf { step.fastLaunchPackage != null },
            actionTargetSummary = step.proposal?.let { WorldLedgerSanitizer.actionTarget(it, originalSurface) }
                ?: WorldLedgerSanitizer.launchTarget(step.fastLaunchPackage),
            afterPackage = after?.packageName,
            afterSurfaceFingerprint = after?.fingerprint,
            afterNodeCount = after?.nodeCount,
            afterUiSummary = after?.summary,
            gate1Status = gate1Status,
            gate2Status = frame.gate2Status,
            riskLevel = frame.riskLevel?.name,
            promptTokens = frame.promptTokens,
            completionTokens = frame.completionTokens,
            outcomeCode = outcome,
            tainted = before?.tainted == true || after?.tainted == true,
        )
    }

    private fun warnWriteFailed(failure: Exception) {
        val count = failedWrites.incrementAndGet()
        runCatching { warn("event=world_transition_write_failed error=${failure.javaClass.simpleName} failed_count=$count") }
    }

    companion object {
        private val pendingWrites = AtomicLong()
        private val pendingMonitor = Object()

        /** Wait for queued transition writes, only from a background thread. */
        fun flushPending(timeoutMs: Long = 500): Boolean {
            require(timeoutMs >= 0)
            check(Thread.currentThread().name != "main") { "flushPending must not run on the main thread" }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            synchronized(pendingMonitor) {
                while (pendingWrites.get() > 0) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) return false
                    TimeUnit.NANOSECONDS.timedWait(pendingMonitor, remaining)
                }
            }
            return true
        }

        val backgroundExecutor: Executor = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(256),
            { task -> Thread(task, "v2-world-transitions").apply { isDaemon = true } },
        )
    }
}
