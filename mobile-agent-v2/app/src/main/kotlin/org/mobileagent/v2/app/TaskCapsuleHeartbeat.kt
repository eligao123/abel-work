package org.mobileagent.v2.app

import android.view.WindowManager.LayoutParams

sealed interface TaskCapsulePhase {
    data object Idle : TaskCapsulePhase
    data object Halted : TaskCapsulePhase
    data class Capturing(val step: Int) : TaskCapsulePhase
    data class Launching(val step: Int) : TaskCapsulePhase
    data class SlowBrain(val step: Int) : TaskCapsulePhase
    data class Executing(val step: Int, val actionSummary: String) : TaskCapsulePhase
    data class AwaitingApproval(val step: Int) : TaskCapsulePhase
    data class AwaitingUser(val step: Int, val tag: String) : TaskCapsulePhase
    data class Paused(val step: Int) : TaskCapsulePhase
    data class Finished(val outcome: Outcome) : TaskCapsulePhase

    enum class Outcome { COMPLETED, BLOCKED, STOPPED, PAUSED }

    fun label(seconds: Long? = null): String = when (this) {
        Idle -> "待命 · 急停"
        Halted -> "已急停 · 需重置"
        is Capturing -> "S$step 采集中 · 急停"
        is Launching -> "S$step 直达启动 · 急停"
        is SlowBrain -> if (seconds == null) "S$step 慢脑中 · 急停" else "S$step 慢脑中 ${seconds}s · 急停"
        is Executing -> "S$step $actionSummary · 急停"
        is AwaitingApproval -> "S$step 待指纹审批 · 急停"
        is AwaitingUser -> "S$step $tag · 急停"
        is Paused -> "S$step 循环已暂停 · 急停"
        is Finished -> when (outcome) {
            Outcome.COMPLETED -> "已完成 · 急停"
            Outcome.BLOCKED -> "已拦截 · 急停"
            Outcome.STOPPED -> "已停止 · 急停"
            Outcome.PAUSED -> "已暂停 · 急停"
        }
    }
}

internal data class TaskCapsuleSnapshot(
    val phase: TaskCapsulePhase = TaskCapsulePhase.Idle,
    val startedAtMillis: Long = 0,
    val keepScreenOn: Boolean = false,
    val visible: Boolean = false,
)

/** Latest task state survives a late overlay attachment or service restart in this process. */
internal class TaskCapsuleState(private val nowMillis: () -> Long) {
    private var current = TaskCapsuleSnapshot()

    @Synchronized
    fun publish(phase: TaskCapsulePhase) {
        if (phase != current.phase) current = current.copy(phase = phase, startedAtMillis = nowMillis())
    }

    @Synchronized
    fun setVisible(visible: Boolean) {
        current = current.copy(visible = visible)
    }

    @Synchronized
    fun setKeepScreenOn(enabled: Boolean, killed: Boolean) {
        current = current.copy(keepScreenOn = enabled && !killed)
    }

    @Synchronized
    fun clearTask() {
        current = TaskCapsuleSnapshot(visible = current.visible)
    }

    @Synchronized
    fun snapshot(killed: Boolean): TaskCapsuleSnapshot = if (killed) {
        current.copy(
            phase = TaskCapsulePhase.Halted,
            startedAtMillis = 0,
            keepScreenOn = false,
        )
    } else current
}

internal data class TaskCapsuleHost<T : Any>(val owner: T, val windowType: Int)

/** The main thread removes the old window before attaching to a different service. */
internal class TaskCapsuleHosts<T : Any>(
    private val attach: (TaskCapsuleHost<T>, TaskCapsuleSnapshot) -> Unit,
    private val detach: () -> Unit,
    private val replay: (TaskCapsuleSnapshot) -> Boolean,
) {
    private var attached: TaskCapsuleHost<T>? = null
    private var detachPending = false

    fun reconcile(snapshot: TaskCapsuleSnapshot, accessibility: T?, foreground: T?): Boolean {
        val desired = when {
            !snapshot.visible -> null
            accessibility != null -> TaskCapsuleHost(accessibility, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            foreground != null -> TaskCapsuleHost(foreground, LayoutParams.TYPE_APPLICATION_OVERLAY)
            else -> null
        }
        val current = attached
        if (desired != null && !detachPending && current?.owner === desired.owner &&
            current.windowType == desired.windowType && replay(snapshot)
        ) return true
        if (current != null) {
            attached = null
            detachPending = true
            detach()
            detachPending = false
        } else if (detachPending) {
            detach()
            detachPending = false
        }
        if (desired == null) return false
        attach(desired, snapshot)
        attached = desired
        return true
    }
}

/** Owns the single timer callback on the main thread. */
internal class TaskCapsuleHeartbeat(
    private val nowMillis: () -> Long,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val render: (TaskCapsulePhase, String) -> Unit,
) {
    private var phase: TaskCapsulePhase = TaskCapsulePhase.Idle
    private var brainStartedAtMillis = 0L
    private val tick = Runnable(::update)

    fun show(next: TaskCapsulePhase, startedAtMillis: Long = nowMillis()) {
        if (next == phase) return
        cancel(tick)
        phase = next
        if (next is TaskCapsulePhase.SlowBrain) brainStartedAtMillis = startedAtMillis
        update()
    }

    fun stop() {
        cancel(tick)
        phase = TaskCapsulePhase.Idle
    }

    private fun update() {
        val current = phase
        if (current is TaskCapsulePhase.SlowBrain) {
            val elapsed = (nowMillis() - brainStartedAtMillis).coerceAtLeast(0)
            render(current, current.label(elapsed / 1_000L))
            schedule(tick, 1_000L - elapsed % 1_000L)
        } else {
            render(current, current.label())
        }
    }
}

internal inline fun withTaskScreenOn(setKeepScreenOn: (Boolean) -> Unit, task: () -> Unit) {
    try {
        setKeepScreenOn(true)
        task()
    } finally {
        setKeepScreenOn(false)
    }
}

internal fun taskCapsuleOutcome(stopped: Boolean, completed: Boolean): TaskCapsulePhase.Outcome = when {
    stopped -> TaskCapsulePhase.Outcome.STOPPED
    completed -> TaskCapsulePhase.Outcome.COMPLETED
    else -> TaskCapsulePhase.Outcome.BLOCKED
}

internal const val ACTION_EXECUTION_REFUSED = "ACTION_EXECUTION_REFUSED"

private val SECURITY_BLOCK_CODES = setOf(
    DeceptiveBillingGuard.BLOCKED,
    "BLOCKED_PROMPT_INJECTION",
    "SURFACE_BLOCKED_FLAG_SECURE",
    "WINDOW_SECURITY_UNKNOWN_REFUSED",
    "CAPTURE_SCOPE_REFUSED",
    "INITIAL_NAVIGATION_REFUSED",
    "PREFLIGHT_REJECTED",
    "GATE2_REJECTED",
    "L1_APPROVAL_REQUIRED",
    "L2_APPROVAL_REFUSED",
    "L2_TOKEN_REJECTED",
    "APPROVED_SURFACE_CHANGED",
    "REPLAY_DENIED",
    "DUPLICATE_ACTION",
    "BLOCKED_PACKAGE",
    "INVALID_PACKAGE_NAME",
    "INVALID_LAUNCH_TARGET",
)

// An input refusal can also be caused by an accessibility redraw after the gates have passed.
internal fun isSecurityBlockReason(reason: String?): Boolean = haltReasonCode(reason) in SECURITY_BLOCK_CODES

private fun haltReasonCode(reason: String?): String? = reason?.trim()?.substringBefore(" ·")?.substringBefore(" (")?.trim()

internal fun taskCapsuleFinalPhase(
    stopped: Boolean,
    completed: Boolean,
    haltedReason: String? = null,
    securityBlocked: Boolean = isSecurityBlockReason(haltedReason) || haltReasonCode(haltedReason) == ACTION_EXECUTION_REFUSED,
): TaskCapsulePhase {
    val trimmed = haltedReason?.trim().orEmpty()
    val userStopped = stopped ||
        trimmed.startsWith(Mode1HumanIntervention.STATUS_CANCELLED_BY_USER) ||
        trimmed == "ENDED_BY_USER"
    val pausedOutcome = trimmed.startsWith(TaskLoopPause.STATUS) ||
        trimmed.startsWith(Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT) ||
        trimmed.startsWith(Mode1HumanIntervention.STATUS_PAYMENT_AUTH_PENDING) ||
        trimmed.startsWith(Mode1HumanIntervention.STATUS_CLARIFICATION_LIMIT)
    return when {
        userStopped && !securityBlocked -> TaskCapsulePhase.Finished(TaskCapsulePhase.Outcome.STOPPED)
        completed -> TaskCapsulePhase.Finished(TaskCapsulePhase.Outcome.COMPLETED)
        securityBlocked -> TaskCapsulePhase.Finished(TaskCapsulePhase.Outcome.BLOCKED)
        pausedOutcome -> TaskCapsulePhase.Finished(TaskCapsulePhase.Outcome.PAUSED)
        else -> TaskCapsulePhase.Idle
    }
}
