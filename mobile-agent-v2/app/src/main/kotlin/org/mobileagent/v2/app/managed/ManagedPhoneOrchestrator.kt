package org.mobileagent.v2.app.managed

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

enum class ManagedStepOutcome {
    SUCCEEDED,
    IN_PROGRESS,
    FAILED,
    NEEDS_HUMAN_APPROVAL,
}

data class ManagedStepResult(
    val outcome: ManagedStepOutcome,
    val tokensUsed: Int = 0,
    val reasonCode: String? = null,
)

/** Injectable step executor so the orchestrator control plane stays pure & deterministic. */
fun interface ManagedTaskExecutor {
    fun executeStep(task: ManagedTaskRecord, stepIndex: Int): ManagedStepResult
}

data class ManagedSubmitResult(
    val accepted: Boolean,
    val taskId: String?,
    val decision: ManagedGateDecision,
    val reason: ManagedGateReason,
) {
    val requiresHumanApproval: Boolean get() = decision == ManagedGateDecision.REQUIRE_HUMAN_APPROVAL
}

data class ManagedDrainReport(
    val processedTasks: Int = 0,
    val completedTasks: Int = 0,
    val failedTasks: Int = 0,
    val yielded: Boolean = false,
    val blockedReason: ManagedGateReason? = null,
)

data class ManagedOrchestratorSnapshot(
    val tier: ManagedPhoneTier = ManagedPhoneTier.OFF,
    val expiresAtMs: Long = 0L,
    val nowMs: Long = 0L,
    val remainingMs: Long = 0L,
    val allowedPackages: Set<String> = emptySet(),
    val allowedActions: Set<ManagedActionKind> = emptySet(),
    val enabledReadOnlyActions: Set<ManagedActionKind> = ManagedActionKind.readOnlyKinds,
    val queuedCount: Int = 0,
    val queuedTaskIds: List<String> = emptyList(),
    val queuedTaskLabels: List<String> = emptyList(),
    val runningTaskId: String? = null,
    val runningTaskLabel: String? = null,
    val consecutiveFailures: Int = 0,
    val circuitBreakerOpen: Boolean = false,
    val emergencyStopped: Boolean = false,
    val elderCareLocked: Boolean = false,
    val sessionExpired: Boolean = false,
    val taintLocked: Boolean = false,
    val lastReason: ManagedGateReason? = null,
    val completedCount: Int = 0,
    val failedCount: Int = 0,
    val humanTakeoverState: HumanTakeoverState = HumanTakeoverState.READY_FOR_AI,
)

/**
 * Single-flight serial task orchestrator for managed phone mode.
 *
 * - Every action passes the fail-closed [ManagedPhoneGate] before queueing and again before
 *   each step (config / TTL / Elder Care / emergency stop may change mid-flight).
 * - [EmergencyStopBus] kill hooks latch disarm without waiting for the orchestrator lock, so
 *   no further step executes after a kill; the queue is drained to STOPPED on the next check.
 * - Human takeover yields the active task (status YIELDED) and resumes after the guard's idle
 *   grace or an explicit "交给你办" handover.
 * - Per-task step and token caps plus a [maxConsecutiveFailures]-failure circuit breaker bound
 *   runaway work; TTL expiry is rechecked on every loop iteration.
 */
class ManagedPhoneOrchestrator(
    private val bus: EmergencyStopBus,
    private val store: ManagedPhoneStore? = null,
    private val executor: ManagedTaskExecutor,
    private val guard: HumanTakeoverGuard = HumanTakeoverGuard(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val elderCareProvider: () -> Boolean = { false },
    private val taintLockedProvider: () -> Boolean = { false },
    private val maxStepsPerTask: Int = DEFAULT_MAX_STEPS_PER_TASK,
    private val maxTokensPerTask: Int = DEFAULT_MAX_TOKENS_PER_TASK,
    private val maxConsecutiveFailures: Int = ManagedPhoneGate.DEFAULT_MAX_CONSECUTIVE_FAILURES,
    private val taskIdFactory: () -> String = {
        "mt-" + UUID.randomUUID().toString().replace("-", "").take(10)
    },
) : AutoCloseable {
    init {
        require(maxStepsPerTask >= 1) { "maxStepsPerTask must be positive" }
        require(maxTokensPerTask >= 1) { "maxTokensPerTask must be positive" }
        require(maxConsecutiveFailures >= 1) { "maxConsecutiveFailures must be positive" }
    }

    private class ActiveRun(
        var task: ManagedTaskRecord,
        var nextStep: Int = 0,
        var tokensUsed: Int = 0,
        var yielded: Boolean = false,
    )

    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val estopLatched = java.util.concurrent.atomic.AtomicBoolean(bus.isKilled())
    private val queue = ArrayDeque<ManagedTaskRecord>()
    private var active: ActiveRun? = null
    private var config: ManagedPhoneConfig = ManagedPhoneConfig.SAFE_DEFAULT
    private var consecutiveFailures: Int = 0
    private var lastReason: ManagedGateReason? = null
    private var completedCount: Int = 0
    private var failedCount: Int = 0
    private var closed: Boolean = false

    private val killHook: (EmergencyStopSource) -> Unit = {
        estopLatched.set(true)
        lastReason = ManagedGateReason.ESTOP_KILLED
        runCatching { guard.onEmergencyStop() }
        notifyListeners()
    }
    private val busListener: () -> Unit = {
        if (!bus.isKilled()) {
            estopLatched.set(false)
            runCatching { guard.onEmergencyReset(nowMs()) }
        }
        notifyListeners()
    }

    init {
        bus.addKillHook(killHook)
        bus.addListener(busListener)
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    override fun close() {
        synchronized(lock) { closed = true }
        bus.removeKillHook(killHook)
        bus.removeListener(busListener)
        listeners.clear()
    }

    fun applyConfig(next: ManagedPhoneConfig): ManagedPhoneConfig =
        synchronized(lock) { applyConfigLocked(next) }

    private fun applyConfigLocked(next: ManagedPhoneConfig): ManagedPhoneConfig {
        if (closed) return config
        val now = nowMs()
        var normalized = next.normalized()
        val previous = config
        if (normalized.tier.isActive && elderCareProvider()) {
            normalized = normalized.copy(tier = ManagedPhoneTier.OFF, expiresAtMs = 0L)
            lastReason = ManagedGateReason.ELDER_CARE_LOCKED
            appendAuditLocked(
                ManagedAuditEventType.ELDER_CARE_LOCKED,
                reasonCode = ManagedGateReason.ELDER_CARE_LOCKED.name,
            )
        } else if (normalized.tier == ManagedPhoneTier.OFF) {
            lastReason = null
        }
        config = normalized
        if (normalized != previous) {
            appendAuditLocked(ManagedAuditEventType.CONFIG_CHANGED, reasonCode = normalized.tier.name)
        }
        if (normalized.tier == ManagedPhoneTier.OFF) {
            haltAllLocked(ManagedTaskStatus.STOPPED, ManagedGateReason.TIER_OFF.name)
        } else if (ManagedPhoneGate.isExpired(normalized.expiresAtMs, now)) {
            lastReason = ManagedGateReason.SESSION_EXPIRED
            haltAllLocked(ManagedTaskStatus.STOPPED, ManagedGateReason.SESSION_EXPIRED.name)
        }
        notifyListenersLocked()
        return normalized
    }

    fun submit(request: ManagedActionRequest): ManagedSubmitResult =
        synchronized(lock) { submitLocked(request) }

    /** Quick-queue entry from the plain-text "交办一件事" field; never persists raw input text. */
    fun enqueueTask(
        text: String,
        actionKind: ManagedActionKind = ManagedActionKind.CROSS_APP_LOOKUP,
        targetPackage: String? = null,
    ): ManagedSubmitResult {
        if (text.trim().isEmpty()) {
            return ManagedSubmitResult(false, null, ManagedGateDecision.DENY, ManagedGateReason.INVALID_TARGET_PACKAGE)
        }
        val resolvedPackage = targetPackage ?: synchronized(lock) { config.allowedPackages.firstOrNull() }
            ?: DEFAULT_QUEUE_TARGET_PACKAGE
        return submit(ManagedActionRequest(actionKind = actionKind, targetPackage = resolvedPackage))
    }

    fun requestExplicitHandover(
        phrase: String? = HumanTakeoverGuard.EXPLICIT_HANDOVER_PHRASE,
    ): HumanTakeoverState = onExplicitHandover(phrase)

    fun clearQueue(): Int = synchronized(lock) {
        if (closed) return@synchronized 0
        val now = nowMs()
        var cleared = 0
        while (queue.isNotEmpty()) {
            val queued = queue.removeFirst()
            val stopped = queued.copy(status = ManagedTaskStatus.STOPPED, updatedAtMs = now, errorCode = "USER_CLEARED")
            persistTaskLocked(stopped)
            appendAuditLocked(
                ManagedAuditEventType.TASK_BLOCKED,
                taskId = stopped.taskId,
                actionKind = stopped.actionKind,
                targetPackage = stopped.targetPackage,
                reasonCode = "USER_CLEARED",
            )
            cleared += 1
        }
        if (cleared > 0) notifyListenersLocked()
        cleared
    }

    fun cancelTask(taskId: String): Boolean = synchronized(lock) {
        if (closed) return@synchronized false
        val index = queue.indexOfFirst { it.taskId == taskId }
        if (index < 0) return@synchronized false
        val queued = queue.removeAt(index)
        val stopped = queued.copy(
            status = ManagedTaskStatus.STOPPED,
            updatedAtMs = nowMs(),
            errorCode = "USER_CANCELLED",
        )
        persistTaskLocked(stopped)
        appendAuditLocked(
            ManagedAuditEventType.TASK_BLOCKED,
            taskId = stopped.taskId,
            actionKind = stopped.actionKind,
            targetPackage = stopped.targetPackage,
            reasonCode = "USER_CANCELLED",
        )
        notifyListenersLocked()
        true
    }

    private fun submitLocked(request: ManagedActionRequest): ManagedSubmitResult {
        if (closed) {
            return ManagedSubmitResult(false, null, ManagedGateDecision.DENY, ManagedGateReason.TIER_OFF)
        }
        val now = nowMs()
        val result = ManagedPhoneGate.evaluate(gateStateLocked(now), request)
        return when (result.decision) {
            ManagedGateDecision.ALLOW -> {
                val scheduledAt = if (request.scheduledAtMs > 0L) request.scheduledAtMs else now
                val task = ManagedTaskRecord(
                    taskId = taskIdFactory(),
                    createdAtMs = now,
                    updatedAtMs = now,
                    scheduledAtMs = scheduledAt,
                    tier = config.tier,
                    actionKind = request.actionKind,
                    targetPackage = request.targetPackage.trim(),
                    status = ManagedTaskStatus.QUEUED,
                )
                store?.let { runCatching { it.insertTask(task) } }
                appendAuditLocked(
                    ManagedAuditEventType.TASK_QUEUED,
                    taskId = task.taskId,
                    actionKind = task.actionKind,
                    targetPackage = task.targetPackage,
                    reasonCode = result.reason.name,
                )
                insertSortedLocked(task)
                lastReason = null
                notifyListenersLocked()
                ManagedSubmitResult(true, task.taskId, ManagedGateDecision.ALLOW, result.reason)
            }
            ManagedGateDecision.REQUIRE_HUMAN_APPROVAL -> {
                lastReason = result.reason
                appendAuditLocked(
                    ManagedAuditEventType.HUMAN_APPROVAL_REQUIRED,
                    actionKind = request.actionKind,
                    targetPackage = request.targetPackage,
                    reasonCode = result.reason.name,
                )
                notifyListenersLocked()
                ManagedSubmitResult(false, null, result.decision, result.reason)
            }
            ManagedGateDecision.DENY -> {
                lastReason = result.reason
                appendAuditLocked(
                    ManagedAuditEventType.TASK_BLOCKED,
                    actionKind = request.actionKind,
                    targetPackage = request.targetPackage,
                    reasonCode = result.reason.name,
                )
                notifyListenersLocked()
                ManagedSubmitResult(false, null, result.decision, result.reason)
            }
        }
    }

    fun drain(): ManagedDrainReport = synchronized(lock) { drainLocked() }

    private fun drainLocked(): ManagedDrainReport {
        if (closed) return ManagedDrainReport(blockedReason = lastReason)
        var processed = 0
        var completed = 0
        var failed = 0
        if (isDisarmed()) {
            lastReason = ManagedGateReason.ESTOP_KILLED
            haltAllLocked(ManagedTaskStatus.STOPPED, ManagedGateReason.ESTOP_KILLED.name)
            notifyListenersLocked()
            return ManagedDrainReport(blockedReason = ManagedGateReason.ESTOP_KILLED)
        }
        while (true) {
            val now = nowMs()
            val environment = ManagedPhoneGate.environmentDecision(gateStateLocked(now))
            if (!environment.allowed) {
                val reason = environment.reason
                lastReason = reason
                when (reason) {
                    ManagedGateReason.ELDER_CARE_LOCKED ->
                        appendAuditLocked(ManagedAuditEventType.ELDER_CARE_LOCKED, reasonCode = reason.name)
                    ManagedGateReason.SESSION_EXPIRED ->
                        appendAuditLocked(ManagedAuditEventType.SESSION_EXPIRED, reasonCode = reason.name)
                    ManagedGateReason.CIRCUIT_BREAKER_OPEN ->
                        appendAuditLocked(ManagedAuditEventType.CIRCUIT_BREAKER_OPEN, reasonCode = reason.name)
                    else -> Unit
                }
                haltAllLocked(ManagedTaskStatus.STOPPED, reason.name)
                notifyListenersLocked()
                return ManagedDrainReport(processed, completed, failed, yielded = false, blockedReason = reason)
            }
            var run = active
            if (run == null) {
                val head = queue.firstOrNull() ?: break
                if (head.scheduledAtMs > now) break
                queue.removeFirst()
                val running = head.copy(status = ManagedTaskStatus.RUNNING, updatedAtMs = now)
                run = ActiveRun(running)
                active = run
                persistTaskLocked(running)
                appendAuditLocked(
                    ManagedAuditEventType.TASK_STARTED,
                    taskId = running.taskId,
                    actionKind = running.actionKind,
                    targetPackage = running.targetPackage,
                    reasonCode = "STARTED",
                )
            }
            val taskGate = ManagedPhoneGate.evaluate(
                gateStateLocked(now),
                ManagedActionRequest(
                    actionKind = run.task.actionKind,
                    targetPackage = run.task.targetPackage,
                ),
            )
            if (!taskGate.allowed) {
                val needsHuman = taskGate.requiresHumanApproval
                val status = if (needsHuman) ManagedTaskStatus.NEEDS_HUMAN_APPROVAL else ManagedTaskStatus.BLOCKED
                val finished = run.task.copy(
                    status = status,
                    updatedAtMs = now,
                    attempts = run.nextStep,
                    tokensUsed = run.tokensUsed,
                    errorCode = taskGate.reason.name,
                )
                persistTaskLocked(finished)
                appendAuditLocked(
                    if (needsHuman) ManagedAuditEventType.HUMAN_APPROVAL_REQUIRED else ManagedAuditEventType.TASK_BLOCKED,
                    taskId = finished.taskId,
                    actionKind = finished.actionKind,
                    targetPackage = finished.targetPackage,
                    reasonCode = taskGate.reason.name,
                )
                active = null
                lastReason = taskGate.reason
                processed += 1
                if (taskGate.denied) {
                    haltAllLocked(ManagedTaskStatus.STOPPED, taskGate.reason.name)
                    notifyListenersLocked()
                    return ManagedDrainReport(processed, completed, failed, yielded = false, blockedReason = taskGate.reason)
                }
                notifyListenersLocked()
                continue
            }
            val guardState = guard.tick(now)
            if (guardState != HumanTakeoverState.READY_FOR_AI) {
                if (!run.yielded) {
                    run.yielded = true
                    val yieldedTask = run.task.copy(status = ManagedTaskStatus.YIELDED, updatedAtMs = now)
                    run.task = yieldedTask
                    persistTaskLocked(yieldedTask)
                    appendAuditLocked(
                        ManagedAuditEventType.YIELDED_TO_HUMAN,
                        taskId = yieldedTask.taskId,
                        actionKind = yieldedTask.actionKind,
                        targetPackage = yieldedTask.targetPackage,
                        reasonCode = guardState.name,
                    )
                }
                notifyListenersLocked()
                return ManagedDrainReport(processed, completed, failed, yielded = true, blockedReason = null)
            }
            if (run.yielded) {
                run.yielded = false
                val resumed = run.task.copy(status = ManagedTaskStatus.RUNNING, updatedAtMs = now)
                run.task = resumed
                persistTaskLocked(resumed)
                appendAuditLocked(
                    ManagedAuditEventType.RESUMED_FROM_YIELD,
                    taskId = resumed.taskId,
                    actionKind = resumed.actionKind,
                    targetPackage = resumed.targetPackage,
                    reasonCode = "IDLE_OR_HANDOVER",
                )
            }
            if (run.nextStep >= maxStepsPerTask) {
                failActiveLocked(run, "STEP_CAP_EXCEEDED", now)
                failed += 1
                processed += 1
                active = null
                val breaker = breakerOutcomeLocked(processed, completed, failed)
                if (breaker != null) return breaker
                continue
            }
            if (run.tokensUsed >= maxTokensPerTask) {
                failActiveLocked(run, "TOKEN_CAP_EXCEEDED", now)
                failed += 1
                processed += 1
                active = null
                val breaker = breakerOutcomeLocked(processed, completed, failed)
                if (breaker != null) return breaker
                continue
            }

            val stepIndex = run.nextStep
            val step = try {
                executor.executeStep(run.task, stepIndex)
            } catch (_: Throwable) {
                ManagedStepResult(ManagedStepOutcome.FAILED, tokensUsed = 0, reasonCode = "EXECUTOR_THREW")
            }
            run.nextStep = stepIndex + 1
            val addedTokens = step.tokensUsed.coerceAtLeast(0).toLong()
            run.tokensUsed = (run.tokensUsed.toLong() + addedTokens).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

            if (isDisarmed()) {
                lastReason = ManagedGateReason.ESTOP_KILLED
                val stopped = run.task.copy(
                    status = ManagedTaskStatus.STOPPED,
                    updatedAtMs = nowMs(),
                    attempts = run.nextStep,
                    tokensUsed = run.tokensUsed,
                    errorCode = ManagedGateReason.ESTOP_KILLED.name,
                )
                persistTaskLocked(stopped)
                appendAuditLocked(
                    ManagedAuditEventType.TASK_BLOCKED,
                    taskId = stopped.taskId,
                    actionKind = stopped.actionKind,
                    targetPackage = stopped.targetPackage,
                    reasonCode = ManagedGateReason.ESTOP_KILLED.name,
                )
                active = null
                haltAllLocked(ManagedTaskStatus.STOPPED, ManagedGateReason.ESTOP_KILLED.name)
                notifyListenersLocked()
                return ManagedDrainReport(processed, completed, failed, yielded = false, blockedReason = ManagedGateReason.ESTOP_KILLED)
            }
            if (run.tokensUsed > maxTokensPerTask) {
                failActiveLocked(run, "TOKEN_CAP_EXCEEDED", nowMs())
                failed += 1
                processed += 1
                active = null
                val breaker = breakerOutcomeLocked(processed, completed, failed)
                if (breaker != null) return breaker
                continue
            }
            when (step.outcome) {
                ManagedStepOutcome.SUCCEEDED -> {
                    val done = run.task.copy(
                        status = ManagedTaskStatus.COMPLETED,
                        updatedAtMs = nowMs(),
                        attempts = run.nextStep,
                        tokensUsed = run.tokensUsed,
                        errorCode = null,
                    )
                    persistTaskLocked(done)
                    appendAuditLocked(
                        ManagedAuditEventType.TASK_COMPLETED,
                        taskId = done.taskId,
                        actionKind = done.actionKind,
                        targetPackage = done.targetPackage,
                        reasonCode = "COMPLETED",
                    )
                    consecutiveFailures = 0
                    completedCount += 1
                    completed += 1
                    processed += 1
                    active = null
                    notifyListenersLocked()
                }
                ManagedStepOutcome.IN_PROGRESS -> {
                    if (run.nextStep >= maxStepsPerTask) {
                        failActiveLocked(run, "STEP_CAP_EXCEEDED", nowMs())
                        failed += 1
                        processed += 1
                        active = null
                        val breaker = breakerOutcomeLocked(processed, completed, failed)
                        if (breaker != null) return breaker
                    } else {
                        val progress = run.task.copy(
                            status = ManagedTaskStatus.RUNNING,
                            updatedAtMs = nowMs(),
                            attempts = run.nextStep,
                            tokensUsed = run.tokensUsed,
                        )
                        run.task = progress
                        persistTaskLocked(progress)
                    }
                }
                ManagedStepOutcome.FAILED -> {
                    val code = ManagedPhoneStore.sanitizeCode(step.reasonCode, 48) ?: "EXECUTOR_FAILED"
                    failActiveLocked(run, code, nowMs())
                    failed += 1
                    processed += 1
                    active = null
                    val breaker = breakerOutcomeLocked(processed, completed, failed)
                    if (breaker != null) return breaker
                    notifyListenersLocked()
                }
                ManagedStepOutcome.NEEDS_HUMAN_APPROVAL -> {
                    val code = ManagedPhoneStore.sanitizeCode(step.reasonCode, 48)
                    val done = run.task.copy(
                        status = ManagedTaskStatus.NEEDS_HUMAN_APPROVAL,
                        updatedAtMs = nowMs(),
                        attempts = run.nextStep,
                        tokensUsed = run.tokensUsed,
                        errorCode = code,
                    )
                    persistTaskLocked(done)
                    appendAuditLocked(
                        ManagedAuditEventType.HUMAN_APPROVAL_REQUIRED,
                        taskId = done.taskId,
                        actionKind = done.actionKind,
                        targetPackage = done.targetPackage,
                        reasonCode = code ?: "NEEDS_HUMAN_APPROVAL",
                    )
                    processed += 1
                    active = null
                    notifyListenersLocked()
                }
            }
        }
        if (processed > 0) notifyListenersLocked()
        return ManagedDrainReport(processed, completed, failed, yielded = false, blockedReason = null)
    }

    private fun breakerOutcomeLocked(processed: Int, completed: Int, failed: Int): ManagedDrainReport? {
        if (consecutiveFailures < maxConsecutiveFailures) return null
        lastReason = ManagedGateReason.CIRCUIT_BREAKER_OPEN
        appendAuditLocked(
            ManagedAuditEventType.CIRCUIT_BREAKER_OPEN,
            reasonCode = ManagedGateReason.CIRCUIT_BREAKER_OPEN.name,
        )
        notifyListenersLocked()
        return ManagedDrainReport(processed, completed, failed, yielded = false, blockedReason = ManagedGateReason.CIRCUIT_BREAKER_OPEN)
    }

    private fun failActiveLocked(run: ActiveRun, reasonCode: String, atMs: Long) {
        val code = ManagedPhoneStore.sanitizeCode(reasonCode, 48) ?: "FAILED"
        val failedTask = run.task.copy(
            status = ManagedTaskStatus.FAILED,
            updatedAtMs = atMs,
            attempts = run.nextStep,
            tokensUsed = run.tokensUsed,
            errorCode = code,
        )
        persistTaskLocked(failedTask)
        appendAuditLocked(
            ManagedAuditEventType.TASK_FAILED,
            taskId = failedTask.taskId,
            actionKind = failedTask.actionKind,
            targetPackage = failedTask.targetPackage,
            reasonCode = code,
        )
        consecutiveFailures += 1
        failedCount += 1
    }

    private fun haltAllLocked(status: ManagedTaskStatus, reasonCode: String) {
        val now = nowMs()
        val code = ManagedPhoneStore.sanitizeCode(reasonCode, 48) ?: "STOPPED"
        val current = active
        if (current != null) {
            val stopped = current.task.copy(
                status = status,
                updatedAtMs = now,
                attempts = current.nextStep,
                tokensUsed = current.tokensUsed,
                errorCode = code,
            )
            persistTaskLocked(stopped)
            appendAuditLocked(
                ManagedAuditEventType.TASK_BLOCKED,
                taskId = stopped.taskId,
                actionKind = stopped.actionKind,
                targetPackage = stopped.targetPackage,
                reasonCode = code,
            )
            active = null
        }
        while (queue.isNotEmpty()) {
            val queued = queue.removeFirst()
            val stopped = queued.copy(status = status, updatedAtMs = now, errorCode = code)
            persistTaskLocked(stopped)
            appendAuditLocked(
                ManagedAuditEventType.TASK_BLOCKED,
                taskId = stopped.taskId,
                actionKind = stopped.actionKind,
                targetPackage = stopped.targetPackage,
                reasonCode = code,
            )
        }
    }

    fun emergencyStopAndExit() {
        synchronized(lock) {
            if (closed) return
            val now = nowMs()
            lastReason = ManagedGateReason.ESTOP_KILLED
            runCatching { guard.onEmergencyStop() }
            haltAllLocked(ManagedTaskStatus.STOPPED, ManagedGateReason.ESTOP_KILLED.name)
            config = config.copy(tier = ManagedPhoneTier.OFF, expiresAtMs = 0L)
            appendAuditLocked(
                ManagedAuditEventType.EMERGENCY_STOP,
                reasonCode = ManagedGateReason.ESTOP_KILLED.name,
            )
            notifyListenersLocked()
        }
        runCatching { bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON) }
    }

    fun resetCircuitBreaker() {
        synchronized(lock) {
            if (closed) return
            if (consecutiveFailures == 0 && lastReason != ManagedGateReason.CIRCUIT_BREAKER_OPEN) return
            consecutiveFailures = 0
            if (lastReason == ManagedGateReason.CIRCUIT_BREAKER_OPEN) lastReason = null
            appendAuditLocked(ManagedAuditEventType.CIRCUIT_BREAKER_RESET, reasonCode = "CIRCUIT_BREAKER_RESET")
            notifyListenersLocked()
        }
    }

    fun onUserTouch(): HumanTakeoverState = synchronized(lock) {
        guard.onUserTouch(nowMs()).also { notifyListenersLocked() }
    }

    fun onPhoneCallChanged(active: Boolean): HumanTakeoverState = synchronized(lock) {
        guard.onPhoneCallChanged(active, nowMs()).also { notifyListenersLocked() }
    }

    fun onSecureWindowChanged(secure: Boolean): HumanTakeoverState = synchronized(lock) {
        guard.onSecureWindowChanged(secure, nowMs()).also { notifyListenersLocked() }
    }

    fun onExplicitHandover(phrase: String? = HumanTakeoverGuard.EXPLICIT_HANDOVER_PHRASE): HumanTakeoverState =
        synchronized(lock) {
            val state = guard.onExplicitHandover(phrase, nowMs())
            if (HumanTakeoverGuard.isExplicitHandoverPhrase(phrase)) {
                appendAuditLocked(
                    ManagedAuditEventType.HANDOVER_RECEIVED,
                    reasonCode = state.name,
                )
            }
            notifyListenersLocked()
            state
        }

    fun snapshot(): ManagedOrchestratorSnapshot = synchronized(lock) { snapshotLocked() }

    private fun snapshotLocked(): ManagedOrchestratorSnapshot {
        val now = nowMs()
        val elder = elderCareProvider()
        val taint = taintLockedProvider()
        val estop = isDisarmed()
        val breaker = consecutiveFailures >= maxConsecutiveFailures
        val expired = config.tier.isActive && ManagedPhoneGate.isExpired(config.expiresAtMs, now)
        val effectiveReason = when {
            estop -> ManagedGateReason.ESTOP_KILLED
            elder && (config.tier.isActive || lastReason == ManagedGateReason.ELDER_CARE_LOCKED) ->
                ManagedGateReason.ELDER_CARE_LOCKED
            taint && config.tier.isActive -> ManagedGateReason.GATE1_TAINT_LOCKED
            breaker -> ManagedGateReason.CIRCUIT_BREAKER_OPEN
            expired -> ManagedGateReason.SESSION_EXPIRED
            else -> lastReason
        }
        val visibleQueue = queue.take(MAX_QUEUE_LABELS)
        return ManagedOrchestratorSnapshot(
            tier = config.tier,
            expiresAtMs = config.expiresAtMs,
            nowMs = now,
            remainingMs = if (config.tier.isActive) (config.expiresAtMs - now).coerceAtLeast(0L) else 0L,
            allowedPackages = config.allowedPackages,
            allowedActions = config.allowedActions,
            enabledReadOnlyActions = config.enabledReadOnlyActions,
            queuedCount = queue.size,
            queuedTaskIds = visibleQueue.map { it.taskId },
            queuedTaskLabels = visibleQueue.map(ManagedPhoneCopy::taskLabel),
            runningTaskId = active?.task?.taskId,
            runningTaskLabel = active?.let { ManagedPhoneCopy.taskLabel(it.task) },
            consecutiveFailures = consecutiveFailures,
            circuitBreakerOpen = breaker,
            emergencyStopped = estop,
            elderCareLocked = elder,
            sessionExpired = expired,
            taintLocked = taint,
            lastReason = effectiveReason,
            completedCount = completedCount,
            failedCount = failedCount,
            humanTakeoverState = guard.state,
        )
    }

    private fun gateStateLocked(now: Long): ManagedPhoneGateState = ManagedPhoneGateState(
        tier = config.tier,
        allowedPackages = config.allowedPackages,
        allowedActions = config.allowedActions,
        enabledReadOnlyActions = config.enabledReadOnlyActions,
        elderCare = elderCareProvider(),
        emergencyStopKilled = isDisarmed(),
        nowMs = now,
        expiresAtMs = config.expiresAtMs,
        consecutiveFailures = consecutiveFailures,
        maxConsecutiveFailures = maxConsecutiveFailures,
        sessionTaintLocked = taintLockedProvider(),
    )

    private fun insertSortedLocked(task: ManagedTaskRecord) {
        val index = queue.indexOfFirst { it.scheduledAtMs > task.scheduledAtMs }
        if (index < 0) queue.addLast(task) else queue.add(index, task)
    }

    private fun persistTaskLocked(task: ManagedTaskRecord) {
        store?.let { managedStore ->
            runCatching {
                managedStore.updateTask(
                    taskId = task.taskId,
                    status = task.status,
                    updatedAtMs = task.updatedAtMs,
                    attempts = task.attempts,
                    tokensUsed = task.tokensUsed,
                    errorCode = task.errorCode,
                )
            }
        }
    }

    private fun appendAuditLocked(
        eventType: ManagedAuditEventType,
        taskId: String? = null,
        actionKind: ManagedActionKind? = null,
        targetPackage: String? = null,
        reasonCode: String? = null,
    ) {
        val managedStore = store ?: return
        runCatching {
            managedStore.appendAudit(
                ManagedAuditRecord(
                    timestampMs = nowMs(),
                    eventType = eventType,
                    tier = config.tier,
                    taskId = taskId,
                    actionKind = actionKind,
                    targetPackage = targetPackage,
                    reasonCode = reasonCode,
                ),
            )
        }
    }

    private fun isDisarmed(): Boolean = closed || estopLatched.get() || bus.isKilled()

    private fun notifyListenersLocked() {
        notifyListeners()
    }

    private fun notifyListeners() {
        for (listener in listeners) {
            runCatching { listener() }
        }
    }

    companion object {
        const val DEFAULT_MAX_STEPS_PER_TASK = 8
        const val DEFAULT_MAX_TOKENS_PER_TASK = 4_000
        const val MAX_QUEUE_LABELS = 5
        const val DEFAULT_QUEUE_TARGET_PACKAGE = "com.android.calendar"
    }
}