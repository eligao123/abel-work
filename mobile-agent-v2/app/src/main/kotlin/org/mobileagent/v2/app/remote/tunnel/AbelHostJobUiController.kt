package org.mobileagent.v2.app.remote.tunnel

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

internal const val ABEL_HOST_JOB_LOG_MAX_BYTES = 64 * 1024
internal const val ABEL_HOST_JOB_DEFAULT_POLL_MS = 1_500L
private const val ABEL_HOST_JOB_STREAM_POLL_TIMEOUT_MS = 1_000L
private const val ABEL_HOST_JOB_STREAM_TIMEOUT_BACKOFF_MS = 2L
private const val MAX_LAG_DRAIN_ATTEMPTS = 8

private data class LagDrainResult(val keepPolling: Boolean, val terminal: Boolean)

internal data class HostJobCardItem(
    val jobId: String,
    val clientJobKey: String,
    val hostNodeId: String,
    val label: String? = null,
    val state: AbelJobState,
    val startedAtMs: Long,
    val updatedAtMs: Long,
    val endedAtMs: Long? = null,
    val exitCode: Int? = null,
    val terminationReason: String? = null,
    val maxRuntimeSec: Long = 0L,
    val logBytes: Long = 0L,
    val logTruncated: Boolean = false,
) {
    val isTerminal: Boolean get() = state.isTerminal
}

internal data class HostJobLogDrawerState(
    val jobId: String,
    val label: String? = null,
    val state: AbelJobState,
    val logText: String = "",
    val logTruncated: Boolean = false,
    val isLoading: Boolean = false,
    val isCanceling: Boolean = false,
    val errorMessage: String? = null,
)

internal data class AbelHostJobUiState(
    val jobs: List<HostJobCardItem> = emptyList(),
    val pendingStart: PendingHostJobStart? = null,
    val pendingStarts: List<PendingHostJobStart> = emptyList(),
    val isSyncingJobs: Boolean = false,
    val cancelingJobIds: Set<String> = emptySet(),
    val isReconcilingPending: Boolean = false,
    val activeLogDrawer: HostJobLogDrawerState? = null,
    val bannerMessage: String? = null,
    val bannerIsError: Boolean = false,
) {
    val pendingCount: Int
        get() = maxOf(pendingStarts.size, if (pendingStart != null) 1 else 0)
}

/** Result of the shared gated-start path used by the chat approval coordinator. */
internal sealed class HostJobStartOutcome {
    data class Started(val result: JobStartResult) : HostJobStartOutcome()
    data class TransportInterrupted(val errorCode: String, val clientJobKey: String) : HostJobStartOutcome()
    data class Rejected(val errorCode: String) : HostJobStartOutcome()
    object Unavailable : HostJobStartOutcome()
}

internal interface HostJobPollTask {
    fun cancel()
}

internal interface HostJobPollScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): HostJobPollTask
    fun shutdown() {}
}

internal class DefaultHostJobPollScheduler : HostJobPollScheduler {
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "abel-host-job-poll").apply { isDaemon = true }
    }

    override fun schedule(delayMs: Long, task: () -> Unit): HostJobPollTask {
        val future = scheduler.schedule(task, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        return object : HostJobPollTask {
            override fun cancel() {
                future.cancel(false)
            }
        }
    }

    override fun shutdown() {
        try {
            scheduler.shutdownNow()
        } catch (_: Exception) {
            // Poll scheduler shutdown is best effort.
        }
    }
}

/**
 * Pure-Kotlin coordinator for host job cards, pending-start reconciliation, and the incremental log
 * drawer. All RPC work runs on the shared serial executor passed by [AbelWorkTunnelController];
 * polling timers only enqueue work onto that executor and are cancelled on terminal/close/unpair.
 */
internal class AbelHostJobUiController(
    private val tunnelClient: AbelTunnelClient,
    private val pairedHostStore: PairedHostStore,
    private val jobStore: ActiveHostJobStore = ActiveHostJobStore(),
    private val pendingStartStore: PendingHostJobStartStore = PendingHostJobStartStore(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    executor: ExecutorService? = null,
    private val dispatch: (() -> Unit) -> Unit = { block -> block() },
    private val pollIntervalMs: Long = ABEL_HOST_JOB_DEFAULT_POLL_MS,
    private val pollScheduler: HostJobPollScheduler = DefaultHostJobPollScheduler(),
    private val streamTransport: AbelTunnelTransport? = null,
) : AutoCloseable {
    private val ownsExecutor: Boolean = executor == null
    private val executor: ExecutorService = executor ?: Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "abel-host-job-ui").apply { isDaemon = true }
    }
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(AbelHostJobUiState) -> Unit>()
    private val jobClient = AbelHostJobClient(
        tunnelClient = tunnelClient,
        jobStore = jobStore,
        nowMs = nowMs,
        requestIdPrefix = "abel-job-ui",
        streamTransport = streamTransport,
    )

    @Volatile
    private var stateValue: AbelHostJobUiState = AbelHostJobUiState()

    private var closed: Boolean = false
    private var lifecycleGeneration: Long = 0L
    private var drawerGeneration: Long = 0L
    private var pollTask: HostJobPollTask? = null
    private var streamHandle: Long? = null
    private val degradedStreamHosts = mutableSetOf<String>()
    private var remoteSummariesHost: String? = null
    private var remoteSummaries: Map<String, JobSummary> = emptyMap()

    init {
        val host = resolveHostId()
        if (host != null) {
            val pending = pendingStartStore.findAllByHost(host)
            stateValue = AbelHostJobUiState(
                jobs = buildCardsLocked(host),
                pendingStart = pending.firstOrNull(),
                pendingStarts = pending,
            )
        }
    }

    val state: AbelHostJobUiState get() = stateValue

    fun addListener(listener: (AbelHostJobUiState) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (AbelHostJobUiState) -> Unit) {
        listeners.remove(listener)
    }

    fun refreshJobs(): Boolean {
        val host = resolveHostId()
        if (host == null) {
            val snapshot: AbelHostJobUiState
            synchronized(lock) {
                if (closed) return false
                cancelPollLocked()
                drawerGeneration++
                remoteSummariesHost = null
                remoteSummaries = emptyMap()
                stateValue = stateValue.copy(
                    jobs = emptyList(),
                    pendingStart = null,
                    pendingStarts = emptyList(),
                    isSyncingJobs = false,
                    cancelingJobIds = emptySet(),
                    isReconcilingPending = false,
                    activeLogDrawer = null,
                )
                snapshot = stateValue
            }
            deliver(snapshot)
            return true
        }
        val generation: Long
        val started: AbelHostJobUiState
        synchronized(lock) {
            if (closed || stateValue.isSyncingJobs) return false
            generation = lifecycleGeneration
            val pending = pendingForHostLocked(host)
            stateValue = stateValue.copy(
                pendingStart = pending.firstOrNull(),
                pendingStarts = pending,
                isSyncingJobs = true,
            )
            started = stateValue
        }
        deliver(started)
        val accepted = submitExecutor { refreshJobsInternal(host, generation) }
        if (!accepted) {
            val reset = synchronized(lock) {
                if (closed) return false
                stateValue = stateValue.copy(isSyncingJobs = false)
                stateValue
            }
            deliver(reset)
        }
        return accepted
    }

    fun submitPreparedStart(request: JobStartRequest, previewResult: JobPreviewResult): Boolean {
        val host = resolveHostId()
        if (host == null) {
            setBanner(AbelHostJobCopy.errorMessage(AbelTunnelErrors.PEER_UNAUTHORIZED), isError = true)
            return false
        }
        val generation: Long
        synchronized(lock) {
            if (closed) return false
            generation = lifecycleGeneration
        }
        return submitExecutor { submitPreparedStartInternal(host, request, previewResult, generation) }
    }

    /**
     * Runs the same gated-start state machine as [submitPreparedStart] on the caller's shared
     * serial executor task and returns the precise outcome to the chat coordinator.
     */
    internal fun startPreparedForCoordinator(
        hostNodeId: String,
        request: JobStartRequest,
        previewResult: JobPreviewResult,
    ): HostJobStartOutcome {
        val host = hostNodeId.trim()
        if (host.isEmpty()) return HostJobStartOutcome.Rejected(AbelTunnelErrors.PEER_UNAUTHORIZED)
        val generation: Long
        synchronized(lock) {
            if (closed) return HostJobStartOutcome.Unavailable
            generation = lifecycleGeneration
        }
        return executePreparedStart(host, request, previewResult, generation)
    }

    fun reconcilePendingStart(): Boolean {
        val pending: List<PendingHostJobStart>
        val generation: Long
        val started: AbelHostJobUiState
        synchronized(lock) {
            if (closed || stateValue.isReconcilingPending) return false
            val queue = pendingQueueLocked()
            if (queue.isEmpty()) return false
            pending = queue
            generation = lifecycleGeneration
            stateValue = stateValue.copy(isReconcilingPending = true)
            started = stateValue
        }
        deliver(started)
        val accepted = submitExecutor { reconcilePendingInternal(pending, generation) }
        if (!accepted) {
            val reset = synchronized(lock) {
                if (closed) return false
                stateValue = stateValue.copy(isReconcilingPending = false)
                stateValue
            }
            deliver(reset)
        }
        return accepted
    }

    fun dismissPendingStart() {
        val currentKey = stateValue.pendingStart?.clientJobKey
            ?: stateValue.pendingStarts.firstOrNull()?.clientJobKey
        if (currentKey != null) {
            dismissPendingStart(currentKey)
            return
        }
        val snapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed) return
            stateValue = stateValue.copy(
                bannerMessage = null,
                bannerIsError = false,
            )
            snapshot = stateValue
        }
        deliver(snapshot)
    }

    /** Alias for dismissing one queued pending start by its client job key. */
    fun dismiss(clientJobKey: String) {
        dismissPendingStart(clientJobKey)
    }

    /** Dismisses one queued pending start; sibling entries remain until reconciled or dismissed. */
    fun dismissPendingStart(clientJobKey: String) {
        val key = clientJobKey.trim()
        if (key.isEmpty()) return
        val snapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed) return
            val queue = pendingQueueLocked()
            val target = queue.firstOrNull { it.clientJobKey == key }
            if (target == null) return
            runCatching { pendingStartStore.clear(target.hostNodeId, target.clientJobKey) }
            val remaining = queue.filterNot {
                it.hostNodeId == target.hostNodeId && it.clientJobKey == target.clientJobKey
            }
            stateValue = stateValue.copy(
                pendingStart = remaining.firstOrNull(),
                pendingStarts = remaining,
                bannerMessage = null,
                bannerIsError = false,
            )
            snapshot = stateValue
        }
        deliver(snapshot)
    }

    fun openLogDrawer(jobId: String): Boolean {
        val id = jobId.trim()
        if (id.isEmpty()) return false
        val host: String
        val generation: Long
        val snapshot: AbelHostJobUiState
        var previousHandle: Long? = null
        synchronized(lock) {
            if (closed) return false
            host = resolveHostId() ?: return false
            val card = stateValue.jobs.firstOrNull { it.jobId == id }
                ?: jobStore.findByJobId(id)?.takeIf { it.hostNodeId == host }?.let { cardFromRecord(it, null) }
                ?: return false
            cancelPollLocked()
            previousHandle = streamHandle
            streamHandle = null
            drawerGeneration++
            generation = drawerGeneration
            val drawer = HostJobLogDrawerState(
                jobId = id,
                label = card.label,
                state = card.state,
                logText = "",
                logTruncated = card.logTruncated,
                isLoading = true,
                isCanceling = id in stateValue.cancelingJobIds || card.state == AbelJobState.CANCELING,
                errorMessage = null,
            )
            stateValue = stateValue.copy(activeLogDrawer = drawer)
            snapshot = stateValue
        }
        closeStreamHandle(previousHandle)
        deliver(snapshot)
        val accepted = submitExecutor { refreshActiveLogInternal(host, id, generation) }
        if (!accepted) {
            val reset = synchronized(lock) {
                if (closed || drawerGeneration != generation) return false
                val drawer = stateValue.activeLogDrawer
                if (drawer != null && drawer.jobId == id) {
                    stateValue = stateValue.copy(
                        activeLogDrawer = drawer.copy(
                            isLoading = false,
                            errorMessage = AbelHostJobCopy.errorMessage(AbelTunnelErrors.TRANSPORT_UNAVAILABLE),
                        ),
                    )
                }
                stateValue
            }
            deliver(reset)
        }
        return accepted
    }

    fun refreshActiveLog(): Boolean {
        val host: String
        val id: String
        val generation: Long
        val snapshot: AbelHostJobUiState
        var previousHandle: Long? = null
        synchronized(lock) {
            if (closed) return false
            val drawer = stateValue.activeLogDrawer ?: return false
            if (drawer.isLoading) return false
            host = resolveHostId() ?: return false
            cancelPollLocked()
            previousHandle = streamHandle
            streamHandle = null
            drawerGeneration++
            generation = drawerGeneration
            id = drawer.jobId
            stateValue = stateValue.copy(
                activeLogDrawer = drawer.copy(isLoading = true, errorMessage = null),
            )
            snapshot = stateValue
        }
        closeStreamHandle(previousHandle)
        deliver(snapshot)
        val accepted = submitExecutor { refreshActiveLogInternal(host, id, generation) }
        if (!accepted) {
            val reset = synchronized(lock) {
                if (closed || drawerGeneration != generation) return false
                val drawer = stateValue.activeLogDrawer
                if (drawer != null && drawer.jobId == id) {
                    stateValue = stateValue.copy(
                        activeLogDrawer = drawer.copy(
                            isLoading = false,
                            errorMessage = AbelHostJobCopy.errorMessage(AbelTunnelErrors.TRANSPORT_UNAVAILABLE),
                        ),
                    )
                }
                stateValue
            }
            deliver(reset)
        }
        return accepted
    }

    fun closeLogDrawer() {
        var snapshot: AbelHostJobUiState? = null
        var handleToClose: Long? = null
        synchronized(lock) {
            if (closed) return
            cancelPollLocked()
            drawerGeneration++
            handleToClose = streamHandle
            streamHandle = null
            if (stateValue.activeLogDrawer != null) {
                stateValue = stateValue.copy(activeLogDrawer = null)
                snapshot = stateValue
            }
        }
        closeStreamHandle(handleToClose)
        snapshot?.let { deliver(it) }
    }

    fun cancelJob(jobId: String): Boolean {
        val id = jobId.trim()
        if (id.isEmpty()) return false
        val host: String
        val generation: Long
        val snapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed) return false
            if (id in stateValue.cancelingJobIds) return false
            val drawer = stateValue.activeLogDrawer?.takeIf { it.jobId == id }
            val card = stateValue.jobs.firstOrNull { it.jobId == id }
                ?: jobStore.findByJobId(id)?.let { cardFromRecord(it, null) }
            val knownState = card?.state ?: drawer?.state ?: return false
            if (knownState.isTerminal || knownState == AbelJobState.CANCELING) return false
            host = resolveHostId() ?: return false
            generation = lifecycleGeneration
            stateValue = stateValue.copy(
                cancelingJobIds = stateValue.cancelingJobIds + id,
                activeLogDrawer = stateValue.activeLogDrawer?.let { current ->
                    if (current.jobId == id) current.copy(isCanceling = true, errorMessage = null) else current
                },
            )
            snapshot = stateValue
        }
        deliver(snapshot)
        val accepted = submitExecutor { cancelJobInternal(host, id, generation) }
        if (!accepted) {
            removeCanceling(id, generation)
            return false
        }
        return true
    }

    fun onHostUnpaired() {
        val snapshot: AbelHostJobUiState
        var previousHandle: Long? = null
        synchronized(lock) {
            lifecycleGeneration++
            drawerGeneration++
            cancelPollLocked()
            previousHandle = streamHandle
            streamHandle = null
            degradedStreamHosts.clear()
            remoteSummariesHost = null
            remoteSummaries = emptyMap()
            if (closed) return
            stateValue = AbelHostJobUiState()
            snapshot = stateValue
        }
        closeStreamHandle(previousHandle)
        deliver(snapshot)
    }

    override fun close() {
        val snapshot: AbelHostJobUiState
        var previousHandle: Long? = null
        synchronized(lock) {
            if (closed) return
            closed = true
            lifecycleGeneration++
            drawerGeneration++
            cancelPollLocked()
            previousHandle = streamHandle
            streamHandle = null
            stateValue = AbelHostJobUiState()
            snapshot = stateValue
        }
        closeStreamHandle(previousHandle)
        try {
            pollScheduler.shutdown()
        } catch (_: Exception) {
            // Poll scheduler shutdown is best effort.
        }
        if (ownsExecutor) {
            try {
                executor.shutdownNow()
            } catch (_: Exception) {
                // Owned executor shutdown is best effort.
            }
        }
        deliver(snapshot)
        listeners.clear()
    }

    private fun refreshJobsInternal(host: String, generation: Long) {
        try {
            val summaries = jobClient.listJobs(host, JOB_LIST_LIMIT)
            val snapshot: AbelHostJobUiState
            synchronized(lock) {
                if (closed || generation != lifecycleGeneration) return
                val pending = pendingForHostLocked(host)
                remoteSummariesHost = host
                remoteSummaries = summaries.associateBy { it.jobId }
                stateValue = stateValue.copy(
                    jobs = buildCardsLocked(host),
                    pendingStart = pending.firstOrNull(),
                    pendingStarts = pending,
                    isSyncingJobs = false,
                    bannerMessage = null,
                    bannerIsError = false,
                )
                snapshot = stateValue
            }
            deliver(snapshot)
        } catch (e: AbelTunnelException) {
            failRefresh(host, generation, e.errorCode)
        } catch (_: Exception) {
            failRefresh(host, generation, AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
        }
    }

    private fun failRefresh(host: String, generation: Long, errorCode: String) {
        val snapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed || generation != lifecycleGeneration) return
            val pending = pendingForHostLocked(host)
            stateValue = stateValue.copy(
                jobs = buildCardsLocked(host),
                pendingStart = pending.firstOrNull(),
                pendingStarts = pending,
                isSyncingJobs = false,
                bannerMessage = AbelHostJobCopy.errorMessage(errorCode),
                bannerIsError = true,
            )
            snapshot = stateValue
        }
        deliver(snapshot)
    }

    private fun submitPreparedStartInternal(
        host: String,
        request: JobStartRequest,
        previewResult: JobPreviewResult,
        generation: Long,
    ) {
        executePreparedStart(host, request, previewResult, generation)
    }

    private fun pendingQueueLocked(): List<PendingHostJobStart> =
        if (stateValue.pendingStarts.isNotEmpty()) {
            stateValue.pendingStarts
        } else {
            listOfNotNull(stateValue.pendingStart)
        }

    private fun pendingForHostLocked(host: String): List<PendingHostJobStart> =
        runCatching { pendingStartStore.findAllByHost(host) }.getOrDefault(emptyList())

    private fun withoutPendingLocked(host: String, clientJobKey: String): List<PendingHostJobStart> =
        pendingQueueLocked().filterNot {
            it.hostNodeId == host && it.clientJobKey == clientJobKey
        }

    private fun executePreparedStart(
        host: String,
        request: JobStartRequest,
        previewResult: JobPreviewResult,
        generation: Long,
    ): HostJobStartOutcome {
        try {
            val started = jobClient.startJob(host, previewResult.previewToken, request)
            val snapshot: AbelHostJobUiState
            synchronized(lock) {
                if (closed || generation != lifecycleGeneration) {
                    return HostJobStartOutcome.Started(started)
                }
                runCatching { pendingStartStore.clear(host, request.clientJobKey) }
                val remaining = withoutPendingLocked(host, request.clientJobKey)
                stateValue = stateValue.copy(
                    pendingStart = remaining.firstOrNull(),
                    pendingStarts = remaining,
                    jobs = buildCardsLocked(host),
                    bannerMessage = null,
                    bannerIsError = false,
                )
                snapshot = stateValue
            }
            deliver(snapshot)
            return HostJobStartOutcome.Started(started)
        } catch (e: AbelTunnelException) {
            if (e.errorCode in TRANSPORT_INTERRUPT_CODES) {
                persistPendingAfterTransportFailure(host, request, generation)
                return HostJobStartOutcome.TransportInterrupted(e.errorCode, request.clientJobKey)
            }
            val snapshot: AbelHostJobUiState
            synchronized(lock) {
                if (closed || generation != lifecycleGeneration) {
                    return HostJobStartOutcome.Rejected(e.errorCode)
                }
                stateValue = stateValue.copy(
                    bannerMessage = AbelHostJobCopy.errorMessage(e.errorCode),
                    bannerIsError = true,
                )
                snapshot = stateValue
            }
            deliver(snapshot)
            return HostJobStartOutcome.Rejected(e.errorCode)
        } catch (_: Exception) {
            persistPendingAfterTransportFailure(host, request, generation)
            return HostJobStartOutcome.TransportInterrupted(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                request.clientJobKey,
            )
        }
    }

    private fun persistPendingAfterTransportFailure(
        host: String,
        request: JobStartRequest,
        generation: Long,
    ) {
        val pending = PendingHostJobStart(
            clientJobKey = request.clientJobKey.trim(),
            hostNodeId = host,
            label = request.label,
            submittedAtMs = nowMs(),
        )
        val persisted = runCatching { pendingStartStore.save(pending) }.getOrDefault(pending)
        val snapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed || generation != lifecycleGeneration) return
            val queue = (withoutPendingLocked(host, persisted.clientJobKey) + persisted)
                .sortedWith(compareBy({ it.submittedAtMs }, { it.hostNodeId }, { it.clientJobKey }))
            stateValue = stateValue.copy(
                pendingStart = queue.firstOrNull(),
                pendingStarts = queue,
                bannerMessage = AbelHostJobCopy.PENDING_MESSAGE,
                bannerIsError = true,
            )
            snapshot = stateValue
        }
        deliver(snapshot)
    }

    private fun reconcilePendingInternal(pendingList: List<PendingHostJobStart>, generation: Long) {
        var failureCode: String? = null
        var successMessage: String? = null
        var successIsError = false
        for (pending in pendingList) {
            val result = try {
                jobClient.reconcileStartByClientJobKey(
                    hostNodeId = pending.hostNodeId,
                    clientJobKey = pending.clientJobKey,
                    label = pending.label,
                )
            } catch (e: AbelTunnelException) {
                ReconcileResult.Failed(e.errorCode, AbelHostJobCopy.errorMessage(e.errorCode))
            } catch (_: Exception) {
                ReconcileResult.Failed(
                    AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                    AbelHostJobCopy.errorMessage(AbelTunnelErrors.TRANSPORT_UNAVAILABLE),
                )
            }
            val snapshot: AbelHostJobUiState
            synchronized(lock) {
                if (closed || generation != lifecycleGeneration) return
                when (result) {
                    is ReconcileResult.Recovered -> {
                        runCatching {
                            pendingStartStore.clear(pending.hostNodeId, pending.clientJobKey)
                        }
                        val remaining = withoutPendingLocked(pending.hostNodeId, pending.clientJobKey)
                        successMessage = AbelHostJobCopy.RECOVERED_MESSAGE
                        successIsError = false
                        stateValue = stateValue.copy(
                            pendingStart = remaining.firstOrNull(),
                            pendingStarts = remaining,
                            jobs = buildCardsLocked(pending.hostNodeId),
                            bannerMessage = if (failureCode == null) {
                                AbelHostJobCopy.RECOVERED_MESSAGE
                            } else {
                                stateValue.bannerMessage
                            },
                            bannerIsError = failureCode != null,
                        )
                    }
                    ReconcileResult.NotCreated -> {
                        runCatching {
                            pendingStartStore.clear(pending.hostNodeId, pending.clientJobKey)
                        }
                        val remaining = withoutPendingLocked(pending.hostNodeId, pending.clientJobKey)
                        successMessage = AbelHostJobCopy.NOT_CREATED_MESSAGE
                        successIsError = false
                        stateValue = stateValue.copy(
                            pendingStart = remaining.firstOrNull(),
                            pendingStarts = remaining,
                            bannerMessage = if (failureCode == null) {
                                AbelHostJobCopy.NOT_CREATED_MESSAGE
                            } else {
                                stateValue.bannerMessage
                            },
                            bannerIsError = failureCode != null,
                        )
                    }
                    is ReconcileResult.Failed -> {
                        failureCode = result.errorCode
                        stateValue = stateValue.copy(
                            bannerMessage = AbelHostJobCopy.errorMessage(result.errorCode),
                            bannerIsError = true,
                        )
                    }
                }
                snapshot = stateValue
            }
            deliver(snapshot)
        }
        val finalSnapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed || generation != lifecycleGeneration) return
            val failed = failureCode
            stateValue = stateValue.copy(
                isReconcilingPending = false,
                bannerMessage = if (failed != null) {
                    AbelHostJobCopy.errorMessage(failed)
                } else {
                    successMessage ?: stateValue.bannerMessage
                },
                bannerIsError = if (failed != null) true else successIsError,
            )
            finalSnapshot = stateValue
        }
        deliver(finalSnapshot)
    }

    private fun refreshActiveLogInternal(host: String, jobId: String, generation: Long) {
        if (tryOpenSubscribeStream(host, jobId, generation)) return
        refreshActiveLogPollingInternal(host, jobId, generation)
    }

    private fun refreshActiveLogPollingInternal(host: String, jobId: String, generation: Long) {
        synchronized(lock) {
            if (closed || generation != drawerGeneration) return
            val drawer = stateValue.activeLogDrawer
            if (drawer == null || drawer.jobId != jobId) return
        }
        try {
            val status = jobClient.pollStatus(host, jobId)
            val tail = jobClient.tailJob(host, jobId)
            val snapshot: AbelHostJobUiState
            synchronized(lock) {
                if (closed || generation != drawerGeneration) return
                val current = stateValue.activeLogDrawer
                if (current == null || current.jobId != jobId) return
                val (mergedLog, folded) = appendHostJobLogCapped(current.logText, tail.chunk)
                val mergedState = if (tail.state.isTerminal) tail.state else status.state
                val updatedDrawer = current.copy(
                    state = mergedState,
                    logText = mergedLog,
                    logTruncated = current.logTruncated || status.logTruncated || tail.logTruncated || folded,
                    isLoading = false,
                    isCanceling = jobId in stateValue.cancelingJobIds || mergedState == AbelJobState.CANCELING,
                    errorMessage = null,
                )
                stateValue = stateValue.copy(
                    activeLogDrawer = updatedDrawer,
                    jobs = buildCardsLocked(host),
                )
                if (updatedDrawer.state.isTerminal) {
                    cancelPollLocked()
                } else {
                    schedulePollLocked(generation)
                }
                snapshot = stateValue
            }
            deliver(snapshot)
        } catch (e: AbelTunnelException) {
            handleLogError(host, jobId, generation, e.errorCode)
        } catch (_: Exception) {
            handleLogError(host, jobId, generation, AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
        }
    }

    private fun tryOpenSubscribeStream(host: String, jobId: String, generation: Long): Boolean {
        if (streamTransport == null) return false
        val shouldOpen = synchronized(lock) {
            if (closed || generation != drawerGeneration) return true
            val drawer = stateValue.activeLogDrawer
            if (drawer == null || drawer.jobId != jobId) return true
            if (host in degradedStreamHosts) return false
            val jobState = jobStore.findByJobId(jobId)?.state ?: drawer.state
            !jobState.isTerminal
        }
        if (!shouldOpen) return false
        val handle = try {
            jobClient.openJobSubscribeStream(host, jobId)
        } catch (e: AbelTunnelException) {
            if (e.errorCode == AbelTunnelErrors.TOOL_NOT_FOUND ||
                e.errorCode == ABEL_STREAM_ERR_UNSUPPORTED
            ) {
                synchronized(lock) { degradedStreamHosts += host }
            }
            return false
        } catch (_: Exception) {
            return false
        }
        var staleHandle: Long? = null
        val installed = synchronized(lock) {
            if (closed || generation != drawerGeneration) {
                false
            } else {
                val drawer = stateValue.activeLogDrawer
                if (drawer == null || drawer.jobId != jobId) {
                    false
                } else {
                    staleHandle = streamHandle
                    streamHandle = handle
                    true
                }
            }
        }
        if (!installed) {
            closeStreamHandle(handle)
            return true
        }
        closeStreamHandle(staleHandle)
        val loop = Thread(
            { runSubscribeLoop(host, jobId, handle, generation) },
            "abel-host-job-stream",
        )
        loop.isDaemon = true
        loop.start()
        return true
    }

    private fun runSubscribeLoop(host: String, jobId: String, handle: Long, generation: Long) {
        try {
            while (true) {
                val active = synchronized(lock) {
                    if (closed || generation != drawerGeneration) return
                    val drawer = stateValue.activeLogDrawer ?: return
                    drawer.jobId == jobId && streamHandle == handle
                }
                if (!active) return
                when (val event = jobClient.pollJobSubscribeStream(handle, ABEL_HOST_JOB_STREAM_POLL_TIMEOUT_MS)) {
                    is AbelStreamPollEvent.Frame -> {
                        val tail = event.tail
                        if (!applyStreamTail(host, jobId, generation, tail)) return
                        if (tail.eof || tail.state.isTerminal) {
                            finishStream(handle)
                            return
                        }
                    }
                    is AbelStreamPollEvent.Lagged -> {
                        val drain = drainLagGap(host, jobId, generation, event.nextOffset)
                        if (!drain.keepPolling) return
                        if (drain.terminal) {
                            finishStream(handle)
                            return
                        }
                    }
                    AbelStreamPollEvent.Timeout -> {
                        try {
                            Thread.sleep(ABEL_HOST_JOB_STREAM_TIMEOUT_BACKOFF_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                    }
                    AbelStreamPollEvent.Closed -> {
                        finishStream(handle)
                        fallbackToPollingIfDrawerActive(host, jobId, generation)
                        return
                    }
                    is AbelStreamPollEvent.Error -> {
                        if (event.code == AbelTunnelErrors.TOOL_NOT_FOUND ||
                            event.code == ABEL_STREAM_ERR_UNSUPPORTED
                        ) {
                            synchronized(lock) { degradedStreamHosts += host }
                        }
                        finishStream(handle)
                        fallbackToPollingIfDrawerActive(host, jobId, generation)
                        return
                    }
                }
            }
        } catch (_: Exception) {
            finishStream(handle)
            fallbackToPollingIfDrawerActive(host, jobId, generation)
        }
    }

    private fun applyStreamTail(
        host: String,
        jobId: String,
        generation: Long,
        tail: JobTailResult,
    ): Boolean {
        synchronized(lock) {
            if (closed || generation != drawerGeneration) return false
            val current = stateValue.activeLogDrawer
            if (current == null || current.jobId != jobId) return false
            val (mergedLog, folded) = appendHostJobLogCapped(current.logText, tail.chunk)
            val mergedState = when {
                tail.state.isTerminal -> tail.state
                current.state.isTerminal -> current.state
                else -> tail.state
            }
            val updatedDrawer = current.copy(
                state = mergedState,
                logText = mergedLog,
                logTruncated = current.logTruncated || tail.logTruncated || folded,
                isLoading = false,
                isCanceling = jobId in stateValue.cancelingJobIds || mergedState == AbelJobState.CANCELING,
                errorMessage = null,
            )
            stateValue = stateValue.copy(
                activeLogDrawer = updatedDrawer,
                jobs = buildCardsLocked(host),
            )
            if (updatedDrawer.state.isTerminal) {
                cancelPollLocked()
            }
            deliver(stateValue)
        }
        return true
    }

    private fun drainLagGap(
        host: String,
        jobId: String,
        generation: Long,
        targetOffset: Long?,
    ): LagDrainResult {
        var attempts = 0
        while (attempts < MAX_LAG_DRAIN_ATTEMPTS) {
            attempts++
            val tail = try {
                jobClient.tailJob(host, jobId)
            } catch (_: Exception) {
                return LagDrainResult(keepPolling = true, terminal = false)
            }
            if (!applyStreamTail(host, jobId, generation, tail)) {
                return LagDrainResult(keepPolling = false, terminal = false)
            }
            if (tail.eof || tail.state.isTerminal) {
                return LagDrainResult(keepPolling = true, terminal = true)
            }
            val currentOffset = jobStore.findByJobId(jobId)?.nextOffset ?: tail.nextOffset
            if (tail.chunk.isEmpty() || tail.nextOffset <= tail.offset) {
                return LagDrainResult(keepPolling = true, terminal = false)
            }
            if (targetOffset == null || currentOffset >= targetOffset) {
                return LagDrainResult(keepPolling = true, terminal = false)
            }
        }
        return LagDrainResult(keepPolling = true, terminal = false)
    }

    private fun finishStream(handle: Long) {
        var toClose: Long? = null
        synchronized(lock) {
            if (streamHandle == handle) {
                toClose = streamHandle
                streamHandle = null
            }
        }
        closeStreamHandle(toClose)
    }

    private fun closeStreamHandle(handle: Long?) {
        if (handle == null) return
        jobClient.closeJobSubscribeStream(handle)
    }

    private fun fallbackToPollingIfDrawerActive(host: String, jobId: String, generation: Long) {
        val active = synchronized(lock) {
            !closed && generation == drawerGeneration && stateValue.activeLogDrawer?.jobId == jobId
        }
        if (!active) return
        submitExecutor { refreshActiveLogPollingInternal(host, jobId, generation) }
    }

    private fun handleLogError(host: String, jobId: String, generation: Long, errorCode: String) {
        val snapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed || generation != drawerGeneration) return
            val current = stateValue.activeLogDrawer
            if (current == null || current.jobId != jobId) return
            val record = jobStore.findByJobId(jobId)
            val updatedState = record?.state ?: current.state
            val updatedDrawer = current.copy(
                state = updatedState,
                logTruncated = current.logTruncated || record?.logTruncated == true,
                isLoading = false,
                isCanceling = jobId in stateValue.cancelingJobIds || updatedState == AbelJobState.CANCELING,
                errorMessage = AbelHostJobCopy.errorMessage(errorCode),
            )
            stateValue = stateValue.copy(
                activeLogDrawer = updatedDrawer,
                jobs = buildCardsLocked(host),
            )
            if (updatedState.isTerminal) {
                cancelPollLocked()
            } else {
                schedulePollLocked(generation)
            }
            snapshot = stateValue
        }
        deliver(snapshot)
    }

    private fun cancelJobInternal(host: String, jobId: String, generation: Long) {
        try {
            val result = jobClient.cancelJob(host, jobId)
            val snapshot: AbelHostJobUiState
            synchronized(lock) {
                if (closed || generation != lifecycleGeneration) return
                val drawer = stateValue.activeLogDrawer
                val updatedDrawer = if (drawer != null && drawer.jobId == jobId) {
                    drawer.copy(
                        state = result.state,
                        isLoading = false,
                        isCanceling = false,
                        errorMessage = null,
                    )
                } else {
                    drawer
                }
                stateValue = stateValue.copy(
                    cancelingJobIds = stateValue.cancelingJobIds - jobId,
                    jobs = buildCardsLocked(host),
                    activeLogDrawer = updatedDrawer,
                )
                if (updatedDrawer != null && updatedDrawer.jobId == jobId) {
                    if (result.state.isTerminal) {
                        cancelPollLocked()
                    } else if (pollTask == null && streamHandle == null) {
                        schedulePollLocked(drawerGeneration)
                    }
                }
                snapshot = stateValue
            }
            deliver(snapshot)
        } catch (e: AbelTunnelException) {
            failCancel(host, jobId, generation, e.errorCode)
        } catch (_: Exception) {
            failCancel(host, jobId, generation, AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
        }
    }

    private fun failCancel(host: String, jobId: String, generation: Long, errorCode: String) {
        val snapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed || generation != lifecycleGeneration) return
            val drawer = stateValue.activeLogDrawer
            val updatedDrawer = if (drawer != null && drawer.jobId == jobId) {
                drawer.copy(
                    isLoading = false,
                    isCanceling = false,
                    errorMessage = AbelHostJobCopy.errorMessage(errorCode),
                )
            } else {
                drawer
            }
            stateValue = stateValue.copy(
                cancelingJobIds = stateValue.cancelingJobIds - jobId,
                activeLogDrawer = updatedDrawer,
                jobs = buildCardsLocked(host),
                bannerMessage = AbelHostJobCopy.errorMessage(errorCode),
                bannerIsError = true,
            )
            snapshot = stateValue
        }
        deliver(snapshot)
    }

    private fun removeCanceling(jobId: String, generation: Long) {
        val snapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed || generation != lifecycleGeneration) return
            val drawer = stateValue.activeLogDrawer
            stateValue = stateValue.copy(
                cancelingJobIds = stateValue.cancelingJobIds - jobId,
                activeLogDrawer = if (drawer != null && drawer.jobId == jobId) {
                    drawer.copy(isCanceling = false)
                } else {
                    drawer
                },
            )
            snapshot = stateValue
        }
        deliver(snapshot)
    }

    private fun setBanner(message: String, isError: Boolean) {
        val snapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed) return
            stateValue = stateValue.copy(bannerMessage = message, bannerIsError = isError)
            snapshot = stateValue
        }
        deliver(snapshot)
    }

    private fun onPollTimer(generation: Long) {
        val host: String
        val jobId: String
        val snapshot: AbelHostJobUiState
        synchronized(lock) {
            if (closed || generation != drawerGeneration) return
            val drawer = stateValue.activeLogDrawer ?: return
            if (drawer.state.isTerminal) return
            pollTask = null
            host = resolveHostId() ?: return
            jobId = drawer.jobId
            if (drawer.isLoading) {
                schedulePollLocked(generation)
                return
            }
            stateValue = stateValue.copy(
                activeLogDrawer = drawer.copy(isLoading = true, errorMessage = null),
            )
            snapshot = stateValue
        }
        deliver(snapshot)
        submitExecutor { refreshActiveLogInternal(host, jobId, generation) }
    }

    private fun schedulePollLocked(generation: Long) {
        cancelPollLocked()
        if (closed || stateValue.activeLogDrawer == null) return
        try {
            pollTask = pollScheduler.schedule(pollIntervalMs) {
                onPollTimer(generation)
            }
        } catch (_: RejectedExecutionException) {
            pollTask = null
        } catch (_: Exception) {
            pollTask = null
        }
    }

    private fun cancelPollLocked() {
        val task = pollTask
        pollTask = null
        if (task != null) {
            runCatching { task.cancel() }
        }
    }

    private fun buildCardsLocked(hostNodeId: String): List<HostJobCardItem> {
        val local = jobStore.listAll().filter { it.hostNodeId == hostNodeId }
        val remote = if (remoteSummariesHost == hostNodeId) remoteSummaries else emptyMap()
        val ids = LinkedHashSet<String>()
        local.forEach { ids += it.jobId }
        remote.keys.forEach { ids += it }
        val cards = ids.mapNotNull { id ->
            val record = local.firstOrNull { it.jobId == id }
            val summary = remote[id]
            when {
                record != null && summary != null -> {
                    if (record.updatedAtMs >= summary.updatedAtMs) {
                        cardFromRecord(record, summary)
                    } else {
                        cardFromSummary(summary, record, hostNodeId)
                    }
                }
                record != null -> cardFromRecord(record, null)
                summary != null -> cardFromSummary(summary, null, hostNodeId)
                else -> null
            }
        }
        return cards.sortedWith(
            compareBy<HostJobCardItem> { if (it.state.isTerminal) 1 else 0 }
                .thenByDescending { it.startedAtMs }
                .thenByDescending { it.updatedAtMs },
        )
    }

    private fun cardFromRecord(
        record: ActiveHostJobRecord,
        summary: JobSummary?,
    ): HostJobCardItem = HostJobCardItem(
        jobId = record.jobId,
        clientJobKey = record.clientJobKey,
        hostNodeId = record.hostNodeId,
        label = record.label ?: summary?.label,
        state = record.state,
        startedAtMs = record.startedAtMs,
        updatedAtMs = record.updatedAtMs,
        endedAtMs = record.endedAtMs ?: summary?.endedAtMs,
        exitCode = record.exitCode ?: summary?.exitCode,
        terminationReason = record.terminationReason ?: summary?.terminationReason,
        maxRuntimeSec = summary?.maxRuntimeSec ?: 0L,
        logBytes = summary?.logBytes ?: 0L,
        logTruncated = record.logTruncated || summary?.logTruncated == true,
    )

    private fun cardFromSummary(
        summary: JobSummary,
        record: ActiveHostJobRecord?,
        hostNodeId: String,
    ): HostJobCardItem = HostJobCardItem(
        jobId = summary.jobId,
        clientJobKey = summary.clientJobKey,
        hostNodeId = hostNodeId,
        label = summary.label ?: record?.label,
        state = summary.state,
        startedAtMs = summary.startedAtMs,
        updatedAtMs = summary.updatedAtMs,
        endedAtMs = summary.endedAtMs ?: record?.endedAtMs,
        exitCode = summary.exitCode ?: record?.exitCode,
        terminationReason = summary.terminationReason ?: record?.terminationReason,
        maxRuntimeSec = summary.maxRuntimeSec,
        logBytes = summary.logBytes,
        logTruncated = summary.logTruncated || record?.logTruncated == true,
    )

    private fun resolveHostId(): String? {
        val active = tunnelClient.activeHostNodeId()
        if (active != null && pairedHostStore.isAuthorized(active)) return active
        return latestPairedHost(pairedHostStore.listAuthorized())?.hostNodeId
    }

    private fun submitExecutor(task: () -> Unit): Boolean = try {
        executor.execute {
            if (!closed) task()
        }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun deliver(snapshot: AbelHostJobUiState) {
        val targets = listeners.toList()
        if (targets.isEmpty()) return
        try {
            dispatch {
                targets.forEach { listener ->
                    runCatching { listener(snapshot) }
                }
            }
        } catch (_: Exception) {
            // Listener dispatch must never break background work.
        }
    }

    private companion object {
        const val JOB_LIST_LIMIT = 20
        val TRANSPORT_INTERRUPT_CODES = setOf(
            AbelTunnelErrors.STREAM_RESET,
            AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
            AbelTunnelErrors.CONNECT_TIMEOUT,
        )
    }
}

/**
 * Appends a tail chunk while keeping the in-memory log under [maxBytes] UTF-8 bytes. When the cap
 * is exceeded, leading whole lines are dropped and the slice starts on a valid UTF-8 boundary.
 */
internal fun appendHostJobLogCapped(
    existing: String,
    chunk: String,
    maxBytes: Int = ABEL_HOST_JOB_LOG_MAX_BYTES,
): Pair<String, Boolean> {
    val combined = existing + chunk
    val bytes = combined.toByteArray(Charsets.UTF_8)
    if (bytes.size <= maxBytes) return combined to false
    var start = (bytes.size - maxBytes).coerceAtLeast(0)
    while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) {
        start++
    }
    if (start >= bytes.size) return "" to true
    var candidate = String(bytes, start, bytes.size - start, Charsets.UTF_8)
    val firstNewline = candidate.indexOf('\n')
    if (firstNewline >= 0 && firstNewline < candidate.length - 1) {
        candidate = candidate.substring(firstNewline + 1)
    }
    return candidate to true
}
