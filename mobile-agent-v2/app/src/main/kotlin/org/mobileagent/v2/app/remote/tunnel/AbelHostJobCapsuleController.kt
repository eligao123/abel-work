package org.mobileagent.v2.app.remote.tunnel

import java.util.concurrent.CopyOnWriteArrayList

internal const val ABEL_HOST_JOB_CAPSULE_HEARTBEAT_MS = 15_000L

internal enum class HostJobCapsuleMode {
    PENDING_START,
    RUNNING,
    RECENT_TERMINAL,
    HIDDEN,
}

internal data class AbelHostJobCapsuleState(
    val mode: HostJobCapsuleMode = HostJobCapsuleMode.HIDDEN,
    val text: String = "",
    val activeCount: Int = 0,
    val primaryJobId: String? = null,
    val unreadTerminalJobId: String? = null,
    val canDismiss: Boolean = false,
    val pendingCount: Int = 0,
) {
    override fun toString(): String =
        "AbelHostJobCapsuleState(mode=$mode, activeCount=$activeCount, pendingCount=$pendingCount, " +
            "hasPrimary=${primaryJobId != null}, hasUnread=${unreadTerminalJobId != null}, " +
            "canDismiss=$canDismiss)"
}

/**
 * Home capsule controller with four strict-priority modes and low-power lifecycle hooks. It derives
 * all state from [AbelHostJobUiController] changes and never performs its own network work.
 */
internal class AbelHostJobCapsuleController(
    private val pairedHostStore: PairedHostStore,
    private val uiController: AbelHostJobUiController,
    private val dispatch: (() -> Unit) -> Unit = { block -> block() },
    private val heartbeatIntervalMs: Long = ABEL_HOST_JOB_CAPSULE_HEARTBEAT_MS,
    private val heartbeatScheduler: HostJobPollScheduler = DefaultHostJobPollScheduler(),
) : AutoCloseable {
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(AbelHostJobCapsuleState) -> Unit>()
    private val knownActiveJobIds = LinkedHashSet<String>()
    private val unreadTerminalStates = LinkedHashMap<String, AbelJobState>()

    @Volatile
    private var stateValue: AbelHostJobCapsuleState = AbelHostJobCapsuleState()

    private var lastUiState: AbelHostJobUiState = uiController.state
    private var closed: Boolean = false
    private var foregrounded: Boolean = false
    private var heartbeatTask: HostJobPollTask? = null
    private val uiListener: (AbelHostJobUiState) -> Unit = { state -> onUiStateChanged(state) }

    init {
        uiController.addListener(uiListener)
        synchronized(lock) {
            lastUiState = uiController.state
            if (isPairedLocked()) {
                for (job in lastUiState.jobs) {
                    if (!job.isTerminal) knownActiveJobIds += job.jobId
                }
            } else {
                clearTrackingLocked()
            }
            stateValue = buildStateLocked()
        }
    }

    val state: AbelHostJobCapsuleState get() = stateValue

    fun addListener(listener: (AbelHostJobCapsuleState) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (AbelHostJobCapsuleState) -> Unit) {
        listeners.remove(listener)
    }

    fun onAppForegrounded() {
        var shouldRefresh = false
        var snapshot: AbelHostJobCapsuleState? = null
        synchronized(lock) {
            if (closed) return
            foregrounded = true
            if (!isPairedLocked()) {
                clearTrackingLocked()
                cancelHeartbeatLocked()
                val next = buildStateLocked()
                if (next != stateValue) {
                    stateValue = next
                    snapshot = next
                }
            } else {
                val hasPending = lastUiState.pendingStart != null || lastUiState.pendingCount > 0
                val hasActive = lastUiState.jobs.any { !it.isTerminal }
                shouldRefresh = hasPending || hasActive
                if (hasActive) {
                    ensureHeartbeatLocked()
                } else {
                    cancelHeartbeatLocked()
                }
            }
        }
        snapshot?.let { deliver(it) }
        if (shouldRefresh) uiController.refreshJobs()
    }

    fun onAppBackgrounded() {
        synchronized(lock) {
            if (closed) return
            foregrounded = false
            cancelHeartbeatLocked()
        }
    }

    fun markTerminalRead(jobId: String) {
        val id = jobId.trim()
        if (id.isEmpty()) return
        var snapshot: AbelHostJobCapsuleState? = null
        synchronized(lock) {
            if (closed) return
            if (unreadTerminalStates.remove(id) == null) return
            val next = buildStateLocked()
            if (next != stateValue) {
                stateValue = next
                snapshot = next
            }
            syncHeartbeatLocked()
        }
        snapshot?.let { deliver(it) }
    }

    fun dismissTerminalReminder() {
        var snapshot: AbelHostJobCapsuleState? = null
        synchronized(lock) {
            if (closed) return
            if (unreadTerminalStates.isEmpty()) return
            unreadTerminalStates.clear()
            val next = buildStateLocked()
            if (next != stateValue) {
                stateValue = next
                snapshot = next
            }
            syncHeartbeatLocked()
        }
        snapshot?.let { deliver(it) }
    }

    fun onHostUnpaired() {
        var snapshot: AbelHostJobCapsuleState? = null
        synchronized(lock) {
            if (closed) return
            cancelHeartbeatLocked()
            clearTrackingLocked()
            lastUiState = AbelHostJobUiState()
            val next = buildStateLocked()
            if (next != stateValue) {
                stateValue = next
                snapshot = next
            } else if (stateValue != AbelHostJobCapsuleState()) {
                stateValue = AbelHostJobCapsuleState()
                snapshot = stateValue
            }
        }
        snapshot?.let { deliver(it) }
    }

    override fun close() {
        val wasClosed: Boolean
        synchronized(lock) {
            wasClosed = closed
            if (wasClosed) return
            closed = true
            cancelHeartbeatLocked()
            clearTrackingLocked()
            lastUiState = AbelHostJobUiState()
            stateValue = AbelHostJobCapsuleState()
        }
        uiController.removeListener(uiListener)
        try {
            heartbeatScheduler.shutdown()
        } catch (_: Exception) {
            // Heartbeat scheduler shutdown is best effort.
        }
        listeners.clear()
    }

    private fun onUiStateChanged(newState: AbelHostJobUiState) {
        var snapshot: AbelHostJobCapsuleState? = null
        synchronized(lock) {
            if (closed) return
            lastUiState = newState
            if (!isPairedLocked()) {
                clearTrackingLocked()
                cancelHeartbeatLocked()
            } else {
                trackTransitionsLocked(newState)
                syncHeartbeatLocked()
            }
            val next = buildStateLocked()
            if (next != stateValue) {
                stateValue = next
                snapshot = next
            }
        }
        snapshot?.let { deliver(it) }
    }

    private fun trackTransitionsLocked(uiState: AbelHostJobUiState) {
        for (job in uiState.jobs) {
            if (job.isTerminal) {
                if (knownActiveJobIds.remove(job.jobId)) {
                    unreadTerminalStates.remove(job.jobId)
                    unreadTerminalStates[job.jobId] = job.state
                }
            } else {
                knownActiveJobIds += job.jobId
            }
        }
    }

    private fun buildStateLocked(): AbelHostJobCapsuleState {
        if (closed || !isPairedLocked()) return AbelHostJobCapsuleState()
        val activeJobs = lastUiState.jobs.filter { !it.isTerminal }
        val activeCount = activeJobs.size
        val pendingCount = lastUiState.pendingCount
        if (pendingCount > 0) {
            return AbelHostJobCapsuleState(
                mode = HostJobCapsuleMode.PENDING_START,
                text = "有待确认的电脑任务 · 点此检查",
                activeCount = activeCount,
                primaryJobId = null,
                unreadTerminalJobId = null,
                canDismiss = false,
                pendingCount = pendingCount,
            )
        }
        if (activeCount > 0) {
            val primary = activeJobs.first()
            val text = if (activeCount == 1) {
                "电脑运行中 · ${AbelHostJobCopy.jobTitle(primary.label)}"
            } else {
                "电脑运行中 · $activeCount 项任务"
            }
            return AbelHostJobCapsuleState(
                mode = HostJobCapsuleMode.RUNNING,
                text = text,
                activeCount = activeCount,
                primaryJobId = primary.jobId,
                unreadTerminalJobId = null,
                canDismiss = false,
            )
        }
        val unreadId = unreadTerminalStates.keys.lastOrNull()
        if (unreadId != null) {
            val terminalState = unreadTerminalStates[unreadId]
            val text = if (terminalState == AbelJobState.SUCCEEDED) {
                "电脑任务已完成 · 查看"
            } else {
                "电脑任务未完成 · 查看"
            }
            return AbelHostJobCapsuleState(
                mode = HostJobCapsuleMode.RECENT_TERMINAL,
                text = text,
                activeCount = 0,
                primaryJobId = unreadId,
                unreadTerminalJobId = unreadId,
                canDismiss = true,
            )
        }
        return AbelHostJobCapsuleState()
    }

    private fun syncHeartbeatLocked() {
        if (closed || !foregrounded || !isPairedLocked() || !hasUiActiveJobsLocked()) {
            cancelHeartbeatLocked()
        } else {
            ensureHeartbeatLocked()
        }
    }

    private fun hasUiActiveJobsLocked(): Boolean = lastUiState.jobs.any { !it.isTerminal }

    private fun ensureHeartbeatLocked() {
        if (closed || !foregrounded || !isPairedLocked() || !hasUiActiveJobsLocked()) return
        if (heartbeatTask != null) return
        heartbeatTask = try {
            heartbeatScheduler.schedule(heartbeatIntervalMs.coerceAtLeast(0L)) {
                onHeartbeatTick()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun onHeartbeatTick() {
        val shouldRefresh: Boolean
        synchronized(lock) {
            heartbeatTask = null
            if (closed || !foregrounded || !isPairedLocked() || !hasUiActiveJobsLocked()) return
            shouldRefresh = uiController.state.activeLogDrawer == null
            ensureHeartbeatLocked()
        }
        if (shouldRefresh) uiController.refreshJobs()
    }

    private fun cancelHeartbeatLocked() {
        val task = heartbeatTask
        heartbeatTask = null
        if (task != null) {
            runCatching { task.cancel() }
        }
    }

    private fun clearTrackingLocked() {
        knownActiveJobIds.clear()
        unreadTerminalStates.clear()
    }

    private fun isPairedLocked(): Boolean = pairedHostStore.listAuthorized().isNotEmpty()

    private fun deliver(snapshot: AbelHostJobCapsuleState) {
        val targets = listeners.toList()
        if (targets.isEmpty()) return
        try {
            dispatch {
                targets.forEach { listener ->
                    runCatching { listener(snapshot) }
                }
            }
        } catch (_: Exception) {
            // Listener dispatch must never break capsule state updates.
        }
    }
}
