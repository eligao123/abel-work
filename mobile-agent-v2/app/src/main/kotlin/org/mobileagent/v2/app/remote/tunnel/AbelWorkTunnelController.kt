package org.mobileagent.v2.app.remote.tunnel

import android.content.Context
import android.os.Build
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.proactive.HostAlertSnapshot
import org.mobileagent.v2.app.proactive.ProactiveWatcherEngine
import org.mobileagent.v2.app.proactive.WatcherKind

internal enum class AbelWorkTunnelBusyAction { IDLE, PAIRING, PROBING, REVOKING }

internal data class AbelWorkTunnelProbeResult(
    val hostNodeId: String,
    val healthy: Boolean,
    val latencyMs: Long,
    val hostVersion: String,
    val hostOs: String,
    val hostArch: String,
    val doctorOk: Boolean,
    val errorCode: String? = null,
    val message: String = "",
)

internal data class AbelWorkTunnelEstopResult(
    val ok: Boolean,
    val cancelledCount: Int = 0,
    val errorCode: String? = null,
    val message: String = "",
)

internal data class AbelWorkTunnelUiState(
    val pairedHosts: List<PairedHostRecord> = emptyList(),
    val activeHost: PairedHostRecord? = null,
    val busyAction: AbelWorkTunnelBusyAction = AbelWorkTunnelBusyAction.IDLE,
    val lastStatusMessage: String = "",
    val lastErrorMessage: String? = null,
    val nativeBackendReady: Boolean = false,
    val lastProbe: AbelWorkTunnelProbeResult? = null,
    val lastEstop: AbelWorkTunnelEstopResult? = null,
    val hasPendingStoreNotice: Boolean = false,
)

internal fun latestPairedHost(hosts: List<PairedHostRecord>): PairedHostRecord? =
    hosts.maxWithOrNull(
        compareBy<PairedHostRecord> { it.pairedAtEpochMs }
            .thenBy { it.hostNodeId },
    )

/**
 * Background coordinator for the Abel Work direct-link settings UI. All store/transport work runs
 * on a single-threaded executor; re-entrant requests are rejected instead of racing.
 */
internal class AbelWorkTunnelController(
    private val pairedHostStore: PairedHostStore,
    transport: AbelTunnelTransport,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val delayMs: (Long) -> Unit = { millis -> if (millis > 0L) Thread.sleep(millis) },
    private val developerMode: () -> Boolean = { false },
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "abel-work-tunnel").apply { isDaemon = true }
    },
    private val dispatch: (() -> Unit) -> Unit = { block -> block() },
    private val nativeBackendProbe: () -> Boolean = {
        runCatching { AbelTunnelJniBridge.isLinked() }.getOrDefault(false)
    },
    deviceLabelDefault: String = AbelWorkTunnelCopy.DEFAULT_DEVICE_LABEL,
    private val diagnosticSink: (String) -> Unit = {},
    activeJobStore: ActiveHostJobStore? = null,
    pendingJobStore: PendingHostJobStartStore? = null,
    hostJobPollScheduler: HostJobPollScheduler? = null,
    hostJobPollIntervalMs: Long = ABEL_HOST_JOB_DEFAULT_POLL_MS,
    hostJobCapsuleScheduler: HostJobPollScheduler? = null,
    hostJobCapsuleHeartbeatMs: Long = ABEL_HOST_JOB_CAPSULE_HEARTBEAT_MS,
    private val pendingStoreNotice: String? = null,
    injectedExtensionClient: AbelHostExtensionClient? = null,
    injectedDesktopEyeController: AbelDesktopEyeController? = null,
    private val approvalSigner: ApprovalSignatureProvider? = null,
) : AutoCloseable {
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(AbelWorkTunnelUiState) -> Unit>()
    private val planLock = Any()
    private val planListeners = CopyOnWriteArrayList<(HostPlanProgressUiState) -> Unit>()
    private val planGeneration = AtomicLong(0L)
    private val planCancelSignal = AtomicReference<AtomicBoolean?>(null)
    @Volatile private var planStreamThread: Thread? = null
    @Volatile private var planStateValue: HostPlanProgressUiState = HostPlanProgressUiState()
    @Volatile private var planCardVisible: Boolean = false
    @Volatile private var lastPlanGoal: String? = null
    @Volatile private var lastPlanMode: String = "standard"
    @Volatile private var lastPlanIncludeLocalOnly: Boolean = false
    private val resolvedApprovalSigner: ApprovalSignatureProvider by lazy {
        approvalSigner ?: AndroidStrongBoxApprovalSigner()
    }
    private val requestSequence = AtomicLong(0L)
    private val diagnosticDeduper = AbelTunnelDiagnosticDeduper(nowMs = nowMs)
    private val client = AbelTunnelClient(
        transport = transport,
        pairedHostStore = pairedHostStore,
        nowMs = nowMs,
        delayMs = delayMs,
        developerMode = developerMode,
    )
    private val resolvedStateDirectory: File? =
        pairedHostStore.persistenceFile?.absoluteFile?.parentFile
    private val resolvedActiveJobStore: ActiveHostJobStore =
        activeJobStore ?: resolvedStateDirectory?.let { ActiveHostJobStore.inDirectory(it) }
            ?: ActiveHostJobStore()
    private val resolvedPendingJobStore: PendingHostJobStartStore =
        pendingJobStore ?: resolvedStateDirectory?.let { PendingHostJobStartStore.inDirectory(it) }
            ?: PendingHostJobStartStore()
    val hostJobUiController: AbelHostJobUiController = AbelHostJobUiController(
        tunnelClient = client,
        pairedHostStore = pairedHostStore,
        jobStore = resolvedActiveJobStore,
        pendingStartStore = resolvedPendingJobStore,
        nowMs = nowMs,
        executor = executor,
        dispatch = dispatch,
        pollIntervalMs = hostJobPollIntervalMs,
        pollScheduler = hostJobPollScheduler ?: DefaultHostJobPollScheduler(),
        streamTransport = transport,
    )
    val hostExtensionClient: AbelHostExtensionClient = injectedExtensionClient ?: AbelHostExtensionClient(
        tunnelClient = client,
        nowMs = nowMs,
        requestIdPrefix = "abel-ext",
    )
    val hostWatcherClient: AbelHostWatcherClient = AbelHostWatcherClient(
        tunnelClient = client,
        nowMs = nowMs,
    )
    val hostAgentClient: AbelHostAgentClient = AbelHostAgentClient(
        tunnelClient = client,
        nowMs = nowMs,
    )
    val hostOpsClient: AbelHostOpsClient = AbelHostOpsClient(
        tunnelClient = client,
        nowMs = nowMs,
    )
    private val lastWatcherAlertSeq = ConcurrentHashMap<String, Long>()
    val extensionClient: AbelHostExtensionClient get() = hostExtensionClient
    val desktopEyeController: AbelDesktopEyeController = injectedDesktopEyeController ?: AbelDesktopEyeController(
        extensionClient = hostExtensionClient,
        nowMs = nowMs,
        executor = executor,
        dispatch = dispatch,
    )
    val chatHostJobCoordinator: AbelChatHostJobCoordinator = AbelChatHostJobCoordinator(
        tunnelClient = client,
        pairedHostStore = pairedHostStore,
        hostJobUiController = hostJobUiController,
        jobStore = resolvedActiveJobStore,
        executor = executor,
        dispatch = dispatch,
        nowMs = nowMs,
    )
    val hostJobCapsuleController: AbelHostJobCapsuleController = AbelHostJobCapsuleController(
        pairedHostStore = pairedHostStore,
        uiController = hostJobUiController,
        dispatch = dispatch,
        heartbeatIntervalMs = hostJobCapsuleHeartbeatMs,
        heartbeatScheduler = hostJobCapsuleScheduler ?: DefaultHostJobPollScheduler(),
    )

    val defaultDeviceLabel: String = AbelWorkTunnelCopy.sanitizeDeviceLabel(deviceLabelDefault)
        .ifBlank { AbelWorkTunnelCopy.DEFAULT_DEVICE_LABEL }

    private val initialPairedHosts: List<PairedHostRecord> = runCatching {
        pairedHostStore.listAuthorized().sortedBy { it.pairedAtEpochMs }
    }.getOrDefault(emptyList())

    @Volatile
    private var stickyPendingStoreNotice: String? = pendingStoreNotice
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    @Volatile
    private var preferredActiveHostId: String? = null

    private val initialEntrySummary: String =
        AbelWorkTunnelCopy.entrySummary(initialPairedHosts, developerMode())
    private val initialStatusMessage: String = statusWithPendingNotice(initialEntrySummary)

    @Volatile
    private var stateValue: AbelWorkTunnelUiState = AbelWorkTunnelUiState(
        pairedHosts = initialPairedHosts,
        activeHost = resolveActiveHost(initialPairedHosts),
        lastStatusMessage = initialStatusMessage,
        nativeBackendReady = probeNativeBackend(),
        hasPendingStoreNotice = stickyPendingStoreNotice != null,
    )

    @Volatile
    private var closed: Boolean = false
    private var operationInFlight: Boolean = false

    init {
        AbelHostCapabilityBridge.install(chatHostJobCoordinator)
        AbelHostWatcherBridge.install(this)
    }

    val state: AbelWorkTunnelUiState get() = stateValue

    /**
     * Fetches host watcher alerts for the active paired host and ingests them into matching
     * local HOST_WATCHER items. Advances the per-host cursor only after a successful fetch.
     */
    fun syncHostWatcherAlerts(
        engine: ProactiveWatcherEngine,
        emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    ): Int {
        if (closed || emergencyStopBus.isKilled()) return 0
        val host = stateValue.activeHost ?: return 0
        val hostNodeId = host.hostNodeId
        val prevSeq = lastWatcherAlertSeq[hostNodeId] ?: 0L
        val page = hostWatcherClient.fetchAlerts(hostNodeId, sinceSeq = prevSeq, limit = 50)
        val localWatchers = engine.listWatchers().filter {
            it.enabled && it.kind == WatcherKind.HOST_WATCHER
        }
        var ingested = 0
        for (alert in page.alerts) {
            for (watcher in localWatchers) {
                val target = watcher.target.trim()
                if (target.isEmpty() || target == alert.watcherId) {
                    val stored = engine.ingestHostAlert(
                        watcher.watcherId,
                        HostAlertSnapshot(
                            hostAlertId = "${alert.watcherId}:${alert.seq}",
                            title = alert.title,
                            summary = alert.summary,
                            createdAtMs = alert.createdMs,
                        ),
                    )
                    if (stored != null) ingested += 1
                }
            }
        }
        lastWatcherAlertSeq[hostNodeId] = maxOf(prevSeq, page.latestSeq)
        return ingested
    }

    /**
     * Starts a managed CLI agent run on the active paired host inside an isolated sandbox.
     * Fails closed when closed, under ESTOP, or without an active paired host.
     */
    fun startHostAgentRun(
        request: AbelHostAgentRunRequest,
        emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
        expectedHostNodeId: String? = null,
        onResult: (Result<AbelHostAgentRunSnapshot>) -> Unit,
    ): Boolean = runHostAgentAsync(emergencyStopBus, onResult) { hostNodeId ->
        if (expectedHostNodeId != null && expectedHostNodeId != hostNodeId) {
            throw AbelTunnelException(AbelTunnelErrors.PEER_UNAUTHORIZED, "已切换电脑，请重新发起任务。")
        }
        hostAgentClient.startRun(hostNodeId, request)
    }

    /**
     * Fetches status for a managed CLI agent run on the active paired host.
     * Fails closed when closed, under ESTOP, or without an active paired host.
     */
    fun fetchHostAgentStatus(
        runId: String,
        pairedHostNodeId: String? = null,
        onResult: (Result<AbelHostAgentRunSnapshot>) -> Unit,
    ): Boolean = runHostAgentAsync(EmergencyStopBus.GLOBAL, onResult, pairedHostNodeId) { hostNodeId ->
        hostAgentClient.getStatus(hostNodeId, runId)
    }

    /**
     * Lists managed CLI agent runs recorded on the active paired host.
     * Fails closed when closed, under ESTOP, or without an active paired host.
     */
    fun listHostAgentRuns(
        onResult: (Result<List<AbelHostAgentRunSnapshot>>) -> Unit,
    ): Boolean = runHostAgentAsync(EmergencyStopBus.GLOBAL, onResult) { hostNodeId ->
        hostAgentClient.listRuns(hostNodeId)
    }

    /**
     * Cancels an active managed CLI agent run on the active paired host.
     * Fails closed when closed, under ESTOP, or without an active paired host.
     */
    fun cancelHostAgentRun(
        runId: String,
        pairedHostNodeId: String? = null,
        onResult: (Result<AbelHostAgentRunSnapshot>) -> Unit,
    ): Boolean = runHostAgentAsync(EmergencyStopBus.GLOBAL, onResult, pairedHostNodeId) { hostNodeId ->
        hostAgentClient.cancelRun(hostNodeId, runId)
    }

    private fun <T> runHostAgentAsync(
        emergencyStopBus: EmergencyStopBus,
        onResult: (Result<T>) -> Unit,
        pairedHostNodeId: String? = null,
        block: (hostNodeId: String) -> T,
    ): Boolean {
        if (closed) {
            deliverAgentResult(
                onResult,
                Result.failure(AbelTunnelException(AbelTunnelErrors.CANCELLED, "连接控制器已关闭。")),
            )
            return false
        }
        if (emergencyStopBus.isKilled()) {
            deliverAgentResult(
                onResult,
                Result.failure(
                    AbelTunnelException(
                        AbelTunnelErrors.ESTOP_TRIGGERED,
                        agentFriendlyMessage(AbelTunnelErrors.ESTOP_TRIGGERED),
                    ),
                ),
            )
            return false
        }
        val hostNodeId = pairedHostNodeId ?: stateValue.activeHost?.hostNodeId?.takeIf { it.isNotBlank() }
        if (hostNodeId == null) {
            deliverAgentResult(
                onResult,
                Result.failure(
                    AbelTunnelException(AbelTunnelErrors.PEER_UNAUTHORIZED, "请先配对并连接电脑主机。"),
                ),
            )
            return false
        }
        return try {
            executor.execute {
                if (closed) {
                    deliverAgentResult(
                        onResult,
                        Result.failure(AbelTunnelException(AbelTunnelErrors.CANCELLED, "连接控制器已关闭。")),
                    )
                    return@execute
                }
                if (emergencyStopBus.isKilled()) {
                    deliverAgentResult(
                        onResult,
                        Result.failure(
                            AbelTunnelException(
                                AbelTunnelErrors.ESTOP_TRIGGERED,
                                agentFriendlyMessage(AbelTunnelErrors.ESTOP_TRIGGERED),
                            ),
                        ),
                    )
                    return@execute
                }
                val result = runCatching { block(hostNodeId) }
                deliverAgentResult(onResult, result)
            }
            true
        } catch (_: RejectedExecutionException) {
            deliverAgentResult(
                onResult,
                Result.failure(
                    AbelTunnelException(
                        AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                        "托管任务请求暂时无法调度，请稍后重试。",
                    ),
                ),
            )
            false
        }
    }

    private fun <T> deliverAgentResult(
        onResult: (Result<T>) -> Unit,
        result: Result<T>,
    ) {
        try {
            dispatch { runCatching { onResult(result) } }
        } catch (_: Exception) {
            // UI listener dispatch must not break background executor threads.
        }
    }

    /** Monotonic host plan progress state; starts in card EMPTY state and is updated by `plan.event`. */
    val hostPlanState: HostPlanProgressUiState get() = planStateValue

    /** False until a plan is requested or fails; cleared by cancel/dismiss/clean completion. */
    val hostPlanVisible: Boolean get() = planCardVisible

    fun hasPairedHostForPlanning(): Boolean =
        runCatching { pairedHostStore.listAuthorized().isNotEmpty() }.getOrDefault(false)

    fun addHostPlanListener(listener: (HostPlanProgressUiState) -> Unit) {
        planListeners.addIfAbsent(listener)
    }

    fun removeHostPlanListener(listener: (HostPlanProgressUiState) -> Unit) {
        planListeners.remove(listener)
    }

    fun addListener(listener: (AbelWorkTunnelUiState) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (AbelWorkTunnelUiState) -> Unit) {
        listeners.remove(listener)
    }

    fun refresh(): Boolean {
        synchronized(lock) {
            if (closed || operationInFlight) return false
            operationInFlight = true
        }
        return scheduleWork("refresh") {
            val hosts = pairedHostStore.listAuthorized().sortedBy { it.pairedAtEpochMs }
            OperationOutcome(
                operation = "refresh",
                statusMessage = statusWithPendingNotice(
                    AbelWorkTunnelCopy.entrySummary(hosts, developerMode()),
                ),
                refreshBackend = true,
            )
        }
    }

    fun selectActiveHost(hostNodeId: String): Boolean {
        val targetId = hostNodeId.trim()
        if (targetId.isEmpty()) return false
        synchronized(lock) {
            if (closed) return false
        }
        val record = runCatching { pairedHostStore.listAuthorized() }
            .getOrDefault(emptyList())
            .firstOrNull { it.hostNodeId == targetId && !it.revoked }
            ?: return false
        preferredActiveHostId = record.hostNodeId
        val currentActiveId = client.activeHostNodeId()
        if (!currentActiveId.isNullOrBlank() && currentActiveId != record.hostNodeId) {
            // AbelTunnelClient has no standalone disconnect(); re-targeting through
            // connectPairedHost is the only non-destructive switch available. Hop to the
            // background executor so selecting a host never blocks the caller thread.
            runCatching {
                executor.execute {
                    runCatching { client.connectPairedHost(record.hostNodeId) }
                }
            }
        }
        val updated: AbelWorkTunnelUiState
        synchronized(lock) {
            if (closed) return false
            updated = stateValue.copy(
                activeHost = record,
                lastStatusMessage = AbelWorkTunnelCopy.hostSelectedMessage(record),
                lastErrorMessage = null,
            )
            stateValue = updated
        }
        deliver(updated)
        hostJobUiController.refreshJobs()
        return true
    }

    fun dismissPendingStoreNotice(): Boolean {
        val dev = developerMode()
        stickyPendingStoreNotice = null
        val updated: AbelWorkTunnelUiState
        synchronized(lock) {
            if (closed) return false
            if (operationInFlight) return true
            val summary = runCatching {
                AbelWorkTunnelCopy.entrySummary(stateValue.pairedHosts, dev)
            }.getOrDefault("")
            updated = stateValue.copy(
                lastStatusMessage = summary,
                hasPendingStoreNotice = false,
            )
            stateValue = updated
        }
        deliver(updated)
        return true
    }

    fun pairWithTicketJson(rawTicketJson: String, deviceLabel: String): Boolean =
        submitOperation(AbelWorkTunnelBusyAction.PAIRING, "pair") {
            val dev = developerMode()
            val ticket = try {
                val normalizedTicketJson = normalizeTicketInput(rawTicketJson)
                AbelPairingTicket.parse(normalizedTicketJson)
            } catch (e: AbelTunnelException) {
                val code = safeErrorCode(e.errorCode, AbelTunnelErrors.PAIR_CODE_INVALID)
                return@submitOperation OperationOutcome(
                    operation = "pair",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            } catch (_: Exception) {
                val code = AbelTunnelErrors.PAIR_CODE_INVALID
                return@submitOperation OperationOutcome(
                    operation = "pair",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            }
            if (ticket.isExpiredAt(nowMs())) {
                val code = AbelTunnelErrors.PAIR_CODE_EXPIRED
                return@submitOperation OperationOutcome(
                    operation = "pair",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            }
            val label = AbelWorkTunnelCopy.sanitizeDeviceLabel(deviceLabel).ifBlank { defaultDeviceLabel }
            val pairingPubkey = resolveApprovalSignerPublicKey()
            val result = try {
                // `label` identifies this phone to the computer; the computer's own
                // display name comes from host_label with a neutral fallback.
                client.pair(
                    ticket = ticket,
                    deviceLabel = label,
                    strongboxPubkeySpkiB64 = pairingPubkey,
                )
            } catch (e: AbelTunnelException) {
                val code = safeErrorCode(e.errorCode, AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
                return@submitOperation OperationOutcome(
                    operation = "pair",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            } catch (_: Exception) {
                val code = AbelTunnelErrors.TRANSPORT_UNAVAILABLE
                return@submitOperation OperationOutcome(
                    operation = "pair",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            }
            if (!result.ok) {
                val code = safeErrorCode(result.errorCode, AbelTunnelErrors.INVALID_REQUEST)
                return@submitOperation OperationOutcome(
                    operation = "pair",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            }
            stickyPendingStoreNotice = null
            val paired = pairedHostStore.listAuthorized().firstOrNull { it.hostNodeId == result.hostNodeId }
            val status = if (paired != null) {
                AbelWorkTunnelCopy.pairSuccessMessage(paired, dev)
            } else {
                "配对成功"
            }
            OperationOutcome(
                operation = "pair",
                statusMessage = status,
            )
        }

    fun probeActiveHost(hostNodeId: String? = null): Boolean =
        submitOperation(AbelWorkTunnelBusyAction.PROBING, "probe") {
            val dev = developerMode()
            val hosts = pairedHostStore.listAuthorized().sortedBy { it.pairedAtEpochMs }
            val requestedId = hostNodeId?.trim()?.takeIf { it.isNotEmpty() }
            val preferredId = preferredActiveHostId
                ?.takeIf { id -> hosts.any { it.hostNodeId == id } }
            val connectedId = client.activeHostNodeId()
                ?.takeIf { id -> hosts.any { it.hostNodeId == id } }
            val selectedId = stateValue.activeHost
                ?.hostNodeId
                ?.takeIf { id -> hosts.any { it.hostNodeId == id } }
            val targetId = requestedId
                ?: preferredId
                ?: connectedId
                ?: selectedId
                ?: latestPairedHost(hosts)?.hostNodeId
            val record = targetId?.let { id -> hosts.firstOrNull { it.hostNodeId == id } }
            if (record == null) {
                val code = AbelTunnelErrors.PEER_UNAUTHORIZED
                return@submitOperation OperationOutcome(
                    operation = "probe",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            }
            try {
                if (client.activeHostNodeId() != record.hostNodeId) {
                    client.connectPairedHost(record.hostNodeId)
                }
            } catch (e: AbelTunnelException) {
                val code = safeErrorCode(e.errorCode, AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
                return@submitOperation OperationOutcome(
                    operation = "probe",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            } catch (_: Exception) {
                val code = AbelTunnelErrors.TRANSPORT_UNAVAILABLE
                return@submitOperation OperationOutcome(
                    operation = "probe",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            }
            val startedAtMs = nowMs()
            val ping = client.call(
                AbelRpcRequest(
                    requestId = nextRequestId("ping"),
                    effectTier = EffectTier.READ_ONLY,
                    toolId = AbelTunnelProtocol.TOOL_PING,
                ),
            )
            if (!isOk(ping)) {
                return@submitOperation probeFailure(ping, dev)
            }
            val pingPayload = ping.payloadObject()
            if (pingPayload?.get("pong") != true) {
                val code = AbelTunnelErrors.INVALID_REQUEST
                return@submitOperation OperationOutcome(
                    operation = "probe",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            }
            val latencyMs = (nowMs() - startedAtMs).coerceAtLeast(0L)
            val doctor = client.call(
                AbelRpcRequest(
                    requestId = nextRequestId("doctor"),
                    effectTier = EffectTier.READ_ONLY,
                    toolId = AbelTunnelProtocol.TOOL_DOCTOR,
                ),
            )
            if (!isOk(doctor)) {
                return@submitOperation probeFailure(doctor, dev)
            }
            val doctorPayload = doctor.payloadObject()
            val doctorReportOk = doctorPayload?.get("ok") as? Boolean ?: false
            val version = payloadText(doctorPayload, "version")
                ?: payloadText(pingPayload, "version")
                ?: record.capabilities.version
            val os = payloadText(doctorPayload, "os")
                ?: payloadText(pingPayload, "os")
                ?: record.capabilities.os
            val arch = payloadText(doctorPayload, "arch")
                ?: payloadText(pingPayload, "arch")
                ?: record.capabilities.arch
            val unsuffixed = AbelWorkTunnelProbeResult(
                hostNodeId = record.hostNodeId,
                healthy = doctorReportOk,
                latencyMs = latencyMs,
                hostVersion = version,
                hostOs = os,
                hostArch = arch,
                doctorOk = doctorReportOk,
                errorCode = if (doctorReportOk) null else AbelTunnelErrors.DOCTOR_FAILED,
            )
            val message = AbelWorkTunnelCopy.probeSummary(unsuffixed, dev)
            val result = unsuffixed.copy(message = message)
            if (doctorReportOk) {
                if (requestedId != null) preferredActiveHostId = record.hostNodeId
                OperationOutcome(
                    operation = "probe",
                    statusMessage = message,
                    probe = result,
                )
            } else {
                val code = AbelTunnelErrors.DOCTOR_FAILED
                OperationOutcome(
                    operation = "probe",
                    statusMessage = message,
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                    probe = result,
                )
            }
        }

    fun sendEstop(): Boolean =
        submitOperation(AbelWorkTunnelBusyAction.PROBING, "estop") {
            val dev = developerMode()
            val activeId = client.activeHostNodeId()
            if (activeId == null || !pairedHostStore.isAuthorized(activeId)) {
                val fallbackHost = latestPairedHost(pairedHostStore.listAuthorized())
                if (fallbackHost == null) {
                    val message = AbelWorkTunnelCopy.estopUnavailableMessage()
                    return@submitOperation OperationOutcome(
                        operation = "estop",
                        errorMessage = message,
                        estop = AbelWorkTunnelEstopResult(ok = false, message = message),
                    )
                }
                try {
                    client.connectPairedHost(fallbackHost.hostNodeId)
                } catch (e: AbelTunnelException) {
                    val code = safeErrorCode(e.errorCode, AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
                    val message = AbelWorkTunnelCopy.errorMessage(code, dev)
                    return@submitOperation OperationOutcome(
                        operation = "estop",
                        errorCode = code,
                        errorMessage = message,
                        estop = AbelWorkTunnelEstopResult(ok = false, errorCode = code, message = message),
                    )
                } catch (_: Exception) {
                    val code = AbelTunnelErrors.TRANSPORT_UNAVAILABLE
                    val message = AbelWorkTunnelCopy.errorMessage(code, dev)
                    return@submitOperation OperationOutcome(
                        operation = "estop",
                        errorCode = code,
                        errorMessage = message,
                        estop = AbelWorkTunnelEstopResult(ok = false, errorCode = code, message = message),
                    )
                }
            }
            val control = try {
                client.estop()
            } catch (e: AbelTunnelException) {
                val code = safeErrorCode(e.errorCode, AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
                val message = AbelWorkTunnelCopy.errorMessage(code, dev)
                return@submitOperation OperationOutcome(
                    operation = "estop",
                    errorCode = code,
                    errorMessage = message,
                    estop = AbelWorkTunnelEstopResult(ok = false, errorCode = code, message = message),
                )
            } catch (_: Exception) {
                val code = AbelTunnelErrors.TRANSPORT_UNAVAILABLE
                val message = AbelWorkTunnelCopy.errorMessage(code, dev)
                return@submitOperation OperationOutcome(
                    operation = "estop",
                    errorCode = code,
                    errorMessage = message,
                    estop = AbelWorkTunnelEstopResult(ok = false, errorCode = code, message = message),
                )
            }
            if (control.ok && control.status == AbelRpcStatus.ESTOP_TRIGGERED) {
                val message = AbelWorkTunnelCopy.estopSuccessMessage(control.cancelledCount)
                return@submitOperation OperationOutcome(
                    operation = "estop",
                    statusMessage = message,
                    estop = AbelWorkTunnelEstopResult(
                        ok = true,
                        cancelledCount = control.cancelledCount,
                        message = message,
                    ),
                    refreshHostJobs = true,
                )
            }
            val code = safeErrorCode(control.errorCode, AbelTunnelErrors.INVALID_REQUEST)
            val message = AbelWorkTunnelCopy.errorMessage(code, dev)
            OperationOutcome(
                operation = "estop",
                errorCode = code,
                errorMessage = message,
                estop = AbelWorkTunnelEstopResult(
                    ok = false,
                    cancelledCount = control.cancelledCount,
                    errorCode = code,
                    message = message,
                ),
            )
        }

    fun revokeHost(hostNodeId: String): Boolean =
        submitOperation(AbelWorkTunnelBusyAction.REVOKING, "revoke") {
            val dev = developerMode()
            val targetId = hostNodeId.trim()
            if (targetId.isEmpty()) {
                val code = AbelTunnelErrors.INVALID_REQUEST
                return@submitOperation OperationOutcome(
                    operation = "revoke",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            }
            val existing = pairedHostStore.find(targetId)
            try {
                client.revokeHost(targetId)
            } catch (e: AbelTunnelException) {
                val code = safeErrorCode(e.errorCode, AbelTunnelErrors.PAIR_PERSIST_FAILED)
                return@submitOperation OperationOutcome(
                    operation = "revoke",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            } catch (_: Exception) {
                val code = AbelTunnelErrors.PAIR_PERSIST_FAILED
                return@submitOperation OperationOutcome(
                    operation = "revoke",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            }
            hostJobUiController.onHostUnpaired()
            chatHostJobCoordinator.onHostUnpaired()
            hostJobCapsuleController.onHostUnpaired()
            stickyPendingStoreNotice = null
            if (preferredActiveHostId == targetId) preferredActiveHostId = null
            val status = if (existing != null) {
                "已解除配对 · ${AbelWorkTunnelCopy.displayName(existing)}"
            } else {
                AbelWorkTunnelCopy.entrySummary(pairedHostStore.listAuthorized(), dev)
            }
            OperationOutcome(
                operation = "revoke",
                statusMessage = status,
            )
        }

    fun revokeAll(): Boolean =
        submitOperation(AbelWorkTunnelBusyAction.REVOKING, "revoke_all") {
            val dev = developerMode()
            val count = try {
                client.revokeAllHosts()
            } catch (e: AbelTunnelException) {
                val code = safeErrorCode(e.errorCode, AbelTunnelErrors.PAIR_PERSIST_FAILED)
                return@submitOperation OperationOutcome(
                    operation = "revoke_all",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            } catch (_: Exception) {
                val code = AbelTunnelErrors.PAIR_PERSIST_FAILED
                return@submitOperation OperationOutcome(
                    operation = "revoke_all",
                    errorCode = code,
                    errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
                )
            }
            hostJobUiController.onHostUnpaired()
            chatHostJobCoordinator.onHostUnpaired()
            hostJobCapsuleController.onHostUnpaired()
            stickyPendingStoreNotice = null
            preferredActiveHostId = null
            val status = if (count > 0) {
                "已解除全部配对"
            } else {
                AbelWorkTunnelCopy.entrySummary(pairedHostStore.listAuthorized(), dev)
            }
            OperationOutcome(
                operation = "revoke_all",
                statusMessage = status,
            )
        }

    fun startHostPlan(
        goal: String,
        mode: String = "standard",
        includeLocalOnly: Boolean = false,
    ): Boolean {
        val safeGoal = goal.trim()
        if (safeGoal.isEmpty() || closed) return false
        val normalizedMode = mode.trim().lowercase().takeIf { it == "standard" || it == "deep" }
            ?: return false
        val generation = planGeneration.incrementAndGet()
        cancelPlanStreamOnly()
        val loading = synchronized(planLock) {
            lastPlanGoal = safeGoal
            lastPlanMode = normalizedMode
            lastPlanIncludeLocalOnly = includeLocalOnly
            HostPlanProgressUiState(
                stage = PlanStage.SCOUTING,
                detail = "正在连接电脑并启动规划…",
            ).also {
                planStateValue = it
                planCardVisible = true
            }
        }
        deliverHostPlanState(loading)
        return schedulePlanWork(generation) {
            runHostPlanStart(generation, safeGoal, normalizedMode, includeLocalOnly, null)
        }
    }

    fun cancelHostPlan(): Boolean {
        if (closed) return false
        planGeneration.incrementAndGet()
        cancelPlanStreamOnly()
        clearHostPlanState()
        return true
    }

    fun dismissHostPlan(): Boolean = cancelHostPlan()

    fun retryLocalHostPlan(): Boolean {
        val goal = lastPlanGoal?.takeIf { it.isNotBlank() } ?: return false
        return startHostPlan(goal, lastPlanMode, includeLocalOnly = true)
    }

    fun startCleanHostPlan(): Boolean {
        val goal = lastPlanGoal?.takeIf { it.isNotBlank() }
        if (goal == null) {
            clearHostPlanState()
            return true
        }
        val generation = planGeneration.incrementAndGet()
        cancelPlanStreamOnly()
        val loading = synchronized(planLock) {
            HostPlanProgressUiState(
                stage = PlanStage.SCOUTING,
                detail = "正在另开干净会话并启动规划…",
            ).also {
                planStateValue = it
                planCardVisible = true
            }
        }
        deliverHostPlanState(loading)
        return schedulePlanWork(generation) {
            runHostPlanStart(generation, goal, lastPlanMode, lastPlanIncludeLocalOnly, null)
        }
    }

    fun decideHostPlan(decision: String): Boolean {
        val normalized = decision.trim().lowercase()
        if (normalized != "approve" && normalized != "deny") return false
        val generation = planGeneration.get()
        var expiredState: HostPlanProgressUiState? = null
        var submittingState: HostPlanProgressUiState? = null
        val artifact = synchronized(planLock) {
            if (closed) return false
            if (planStateValue.approvalState != HostPlanApprovalState.PENDING) return false
            val currentArtifact = planStateValue.frozenArtifact ?: return false
            if (currentArtifact.privacyMode == PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND) return false
            if (nowMs() >= currentArtifact.expiresAtMs) {
                val expired = planStateValue.copy(
                    errorCode = AbelTunnelErrors.ERR_APPROVAL_EXPIRED,
                    detail = "本次计划审批已过期，请重新检查。",
                )
                planStateValue = expired
                planCardVisible = true
                expiredState = expired
                return@synchronized null
            }
            val submitting = planStateValue.copy(
                approvalState = HostPlanApprovalState.SUBMITTING,
                errorCode = null,
                detail = if (normalized == "approve") {
                    "正在提交批准并校验签名…"
                } else {
                    "正在提交拒绝决定…"
                },
            )
            planStateValue = submitting
            planCardVisible = true
            submittingState = submitting
            currentArtifact
        }
        expiredState?.let { expired ->
            deliverHostPlanState(expired)
            return false
        }
        val frozen = artifact ?: return false
        submittingState?.let(::deliverHostPlanState)
        val scheduled = schedulePlanWork(generation) {
            if (closed || generation != planGeneration.get()) return@schedulePlanWork
            try {
                val request = buildSignedPlanApproveRequest(
                    artifact = frozen,
                    decision = normalized,
                    nowMs = nowMs(),
                    signer = resolvedApprovalSigner,
                )
                val response = client.planApprove(request)
                val updated = synchronized(planLock) {
                    if (closed || generation != planGeneration.get()) return@schedulePlanWork
                    val errCode = response.errorCode?.takeIf { it.isNotBlank() }
                    val wireState = response.state.trim().uppercase(Locale.ROOT)
                    val nextApprovalState: HostPlanApprovalState
                    val nextDetail: String
                    if (errCode == null) {
                        if (normalized == "approve" || wireState in setOf("EXECUTING", "APPROVED", "COMPLETED")) {
                            nextApprovalState = HostPlanApprovalState.APPROVED_EXECUTING
                            nextDetail = "计划已批准，正在交由电脑执行。"
                        } else {
                            nextApprovalState = HostPlanApprovalState.DENIED
                            nextDetail = "计划已拒绝。"
                        }
                    } else if (
                        errCode == AbelTunnelErrors.ERR_APPROVAL_REPLAY ||
                        wireState in setOf("EXECUTING", "APPROVED")
                    ) {
                        nextApprovalState = HostPlanApprovalState.APPROVED_EXECUTING
                        nextDetail = AbelTunnelErrorPolicy.describe(errCode, developerMode())
                    } else if (wireState == "DENIED") {
                        nextApprovalState = HostPlanApprovalState.DENIED
                        nextDetail = AbelTunnelErrorPolicy.describe(errCode, developerMode())
                    } else {
                        nextApprovalState = HostPlanApprovalState.PENDING
                        nextDetail = AbelTunnelErrorPolicy.describe(errCode, developerMode())
                    }
                    val next = planStateValue.copy(
                        approvalState = nextApprovalState,
                        detail = nextDetail,
                        errorCode = errCode,
                    )
                    planStateValue = next
                    planCardVisible = true
                    next
                }
                deliverHostPlanState(updated)
            } catch (e: AbelTunnelException) {
                applyPlanDecisionFailure(generation, e.errorCode, e.message)
            } catch (_: Exception) {
                applyPlanDecisionFailure(
                    generation,
                    AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                    "规划审批暂时无法提交，请稍后重试。",
                )
            }
        }
        if (!scheduled) {
            val reverted = synchronized(planLock) {
                if (closed || generation != planGeneration.get()) return false
                planStateValue.copy(approvalState = HostPlanApprovalState.PENDING).also {
                    planStateValue = it
                }
            }
            deliverHostPlanState(reverted)
        }
        return scheduled
    }

    fun decideHostPlan(approve: Boolean): Boolean = decideHostPlan(if (approve) "approve" else "deny")

    private fun runHostPlanStart(
        generation: Long,
        goal: String,
        mode: String,
        includeLocalOnly: Boolean,
        sessionId: String?,
    ) {
        if (closed || generation != planGeneration.get()) return
        val response = try {
            val host = ensurePlanHostConnected()
            if (host == null) {
                applyPlanFailure(
                    generation,
                    AbelTunnelErrors.PEER_UNAUTHORIZED,
                    "未找到已配对的电脑，请先在设置中完成配对。",
                )
                return
            }
            client.planStart(
                HostPlanStartRequest(
                    goal = goal,
                    mode = mode,
                    includeLocalOnly = includeLocalOnly,
                    sessionId = sessionId,
                ),
            )
        } catch (e: AbelTunnelException) {
            applyPlanFailure(generation, e.errorCode, e.message)
            return
        } catch (_: Exception) {
            applyPlanFailure(
                generation,
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                "规划暂时无法启动，请稍后重试。",
            )
            return
        }
        if (closed || generation != planGeneration.get()) return
        val initialStage = PlanStage.fromWire(response.state.trim()) ?: PlanStage.SCOUTING
        val started = synchronized(planLock) {
            if (closed || generation != planGeneration.get()) return
            val next = HostPlanProgressUiState(
                planId = response.planId,
                stage = initialStage,
                workspaceRev = response.workspaceRev,
                detail = "正在收集上下文并等待隐私闸门判定…",
            )
            planStateValue = next
            planCardVisible = true
            next
        }
        deliverHostPlanState(started)
        if (initialStage == PlanStage.FROZEN ||
            initialStage == PlanStage.BLOCKED ||
            initialStage == PlanStage.FAILED
        ) {
            return
        }
        launchPlanStream(generation, response.planId)
    }

    private fun launchPlanStream(generation: Long, planId: String) {
        val cancel = AtomicBoolean(false)
        val previous = planCancelSignal.getAndSet(cancel)
        previous?.set(true)
        val thread = Thread({
            var terminalObserved = false
            try {
                terminalObserved = client.planSubscribe(
                    planId = planId,
                    onEvent = { event -> applyPlanEvent(generation, event) },
                    isCancelled = { cancel.get() || closed || generation != planGeneration.get() },
                    pollTimeoutMs = PLAN_STREAM_POLL_TIMEOUT_MS,
                )
            } catch (e: AbelTunnelException) {
                if (!cancel.get() && !closed && generation == planGeneration.get()) {
                    applyPlanFailure(generation, e.errorCode, e.message)
                }
            } catch (_: Exception) {
                if (!cancel.get() && !closed && generation == planGeneration.get()) {
                    applyPlanFailure(
                        generation,
                        AbelTunnelErrors.STREAM_RESET,
                        "规划事件流已中断，请重试。",
                    )
                }
            } finally {
                if (!terminalObserved && !cancel.get() && !closed && generation == planGeneration.get()) {
                    applyPlanFailure(
                        generation,
                        AbelTunnelErrors.STREAM_RESET,
                        "规划事件流已中断，请重试。",
                    )
                }
                if (planStreamThread === Thread.currentThread()) planStreamThread = null
                planCancelSignal.compareAndSet(cancel, null)
            }
        }, "abel-host-plan-stream").apply { isDaemon = true }
        synchronized(planLock) {
            if (closed || generation != planGeneration.get()) {
                cancel.set(true)
                return
            }
            planStreamThread = thread
        }
        thread.start()
    }

    private fun applyPlanEvent(generation: Long, event: HostPlanStreamEvent) {
        val snapshot = synchronized(planLock) {
            if (closed || generation != planGeneration.get()) return
            val current = planStateValue
            val reduced = reduceHostPlanProgress(current, event)
            if (reduced == current) return
            planStateValue = reduced
            planCardVisible = true
            reduced
        }
        deliverHostPlanState(snapshot)
    }

    private fun applyPlanFailure(generation: Long, rawCode: String?, rawMessage: String?) {
        val snapshot = synchronized(planLock) {
            if (closed || generation != planGeneration.get()) return
            val current = planStateValue
            if (current.stage == PlanStage.FROZEN ||
                current.stage == PlanStage.BLOCKED ||
                current.stage == PlanStage.FAILED
            ) {
                return
            }
            val code = safeErrorCode(rawCode, AbelTunnelErrors.INVALID_REQUEST)
            val detail = AbelWorkTunnelCopy.sanitizeDisplayText(
                rawMessage?.takeIf { it.isNotBlank() } ?: "规划未完成，请稍后重试。",
                160,
            )
            val next = current.copy(stage = PlanStage.FAILED, errorCode = code, detail = detail)
            planStateValue = next
            planCardVisible = true
            next
        }
        deliverHostPlanState(snapshot)
    }

    private fun applyPlanDecisionFailure(generation: Long, rawCode: String?, rawMessage: String?) {
        val snapshot = synchronized(planLock) {
            if (closed || generation != planGeneration.get()) return
            val code = safeErrorCode(rawCode, AbelTunnelErrors.INVALID_REQUEST)
            val detail = AbelWorkTunnelCopy.sanitizeDisplayText(
                rawMessage?.takeIf { it.isNotBlank() } ?: "规划审批暂时无法提交，请稍后重试。",
                160,
            )
            val nextApprovalState = if (code == AbelTunnelErrors.ERR_APPROVAL_REPLAY) {
                HostPlanApprovalState.APPROVED_EXECUTING
            } else {
                HostPlanApprovalState.PENDING
            }
            val next = planStateValue.copy(
                approvalState = nextApprovalState,
                errorCode = code,
                detail = detail,
            )
            planStateValue = next
            planCardVisible = true
            next
        }
        deliverHostPlanState(snapshot)
    }

    private fun clearHostPlanState() {
        val snapshot = synchronized(planLock) {
            val empty = HostPlanProgressUiState()
            planStateValue = empty
            planCardVisible = false
            empty
        }
        deliverHostPlanState(snapshot)
    }

    private fun cancelPlanStreamOnly() {
        val signal = planCancelSignal.getAndSet(null)
        signal?.set(true)
        planStreamThread = null
    }

    private fun schedulePlanWork(generation: Long, work: () -> Unit): Boolean =
        try {
            executor.execute {
                if (!closed && generation == planGeneration.get()) work()
            }
            true
        } catch (_: RejectedExecutionException) {
            if (generation == planGeneration.get()) {
                applyPlanFailure(
                    generation,
                    AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                    "规划暂时无法调度，请稍后重试。",
                )
            }
            false
        }

    private fun ensurePlanHostConnected(): PairedHostRecord? {
        val hosts = runCatching { pairedHostStore.listAuthorized().sortedBy { it.pairedAtEpochMs } }
            .getOrDefault(emptyList())
        if (hosts.isEmpty()) return null
        val activeId = client.activeHostNodeId()
        val record = hosts.firstOrNull { it.hostNodeId == activeId }
            ?: stateValue.activeHost?.let { active -> hosts.firstOrNull { it.hostNodeId == active.hostNodeId } }
            ?: latestPairedHost(hosts)
            ?: return null
        if (client.activeHostNodeId() != record.hostNodeId) {
            client.connectPairedHost(record.hostNodeId)
        }
        return record
    }

    private fun resolveApprovalSignerPublicKey(): String? {
        return try {
            val ticket = resolvedApprovalSigner.sign(PAIR_APPROVAL_PUBKEY_PROBE)
            val pubkey = ticket.pubkeySpkiBase64?.trim()?.takeIf { it.isNotEmpty() }
            if (pubkey == null) {
                emitDiagnostic("pair_pubkey", AbelTunnelErrors.ERR_SIGNATURE_INVALID)
            }
            pubkey
        } catch (e: AbelTunnelException) {
            emitDiagnostic(
                "pair_pubkey",
                safeErrorCode(e.errorCode, AbelTunnelErrors.ERR_SIGNATURE_INVALID),
            )
            null
        } catch (_: Exception) {
            emitDiagnostic("pair_pubkey", AbelTunnelErrors.ERR_SIGNATURE_INVALID)
            null
        }
    }

    private fun deliverHostPlanState(snapshot: HostPlanProgressUiState) {
        val targets = planListeners.toList()
        if (targets.isEmpty()) return
        try {
            dispatch {
                targets.forEach { listener ->
                    runCatching { listener(snapshot) }
                }
            }
        } catch (_: Exception) {
            // UI listener dispatch must not break planner streaming.
        }
    }

    override fun close() {
        planGeneration.incrementAndGet()
        cancelPlanStreamOnly()
        planListeners.clear()
        synchronized(lock) {
            if (closed) return
            closed = true
            operationInFlight = false
            stateValue = stateValue.copy(busyAction = AbelWorkTunnelBusyAction.IDLE)
        }
        AbelHostCapabilityBridge.uninstall(chatHostJobCoordinator)
        AbelHostWatcherBridge.uninstall(this)
        listeners.clear()
        try {
            hostJobCapsuleController.close()
        } catch (_: Exception) {
            // Capsule controller shutdown is best effort.
        }
        try {
            chatHostJobCoordinator.close()
        } catch (_: Exception) {
            // Chat approval coordinator shutdown is best effort.
        }
        try {
            desktopEyeController.close()
        } catch (_: Exception) {
            // DesktopEye controller shutdown is best effort.
        }
        try {
            hostJobUiController.close()
        } catch (_: Exception) {
            // UI controller shutdown is best effort.
        }
        try {
            executor.shutdownNow()
        } catch (_: Exception) {
            // Best effort executor release.
        }
        try {
            client.close()
        } catch (_: Exception) {
            // Closing the native transport is idempotent and best effort.
        }
    }

    private fun submitOperation(
        action: AbelWorkTunnelBusyAction,
        operationName: String,
        work: () -> OperationOutcome,
    ): Boolean {
        val started: AbelWorkTunnelUiState
        synchronized(lock) {
            if (closed || operationInFlight) return false
            operationInFlight = true
            started = stateValue.copy(
                busyAction = action,
                lastStatusMessage = AbelWorkTunnelCopy.busyMessage(action),
                lastErrorMessage = null,
            )
            stateValue = started
        }
        deliver(started)
        return scheduleWork(operationName, work)
    }

    private fun scheduleWork(operationName: String, work: () -> OperationOutcome): Boolean {
        return try {
            executor.execute {
                if (closed) {
                    synchronized(lock) { operationInFlight = false }
                    return@execute
                }
                val outcome = try {
                    work()
                } catch (e: AbelTunnelException) {
                    val code = safeErrorCode(e.errorCode, AbelTunnelErrors.TRANSPORT_UNAVAILABLE)
                    OperationOutcome(
                        operation = operationName,
                        errorCode = code,
                        errorMessage = AbelWorkTunnelCopy.errorMessage(code, developerMode()),
                    )
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    val code = AbelTunnelErrors.CANCELLED
                    OperationOutcome(
                        operation = operationName,
                        errorCode = code,
                        errorMessage = AbelWorkTunnelCopy.errorMessage(code, developerMode()),
                    )
                } catch (_: Exception) {
                    val code = AbelTunnelErrors.TRANSPORT_UNAVAILABLE
                    OperationOutcome(
                        operation = operationName,
                        errorCode = code,
                        errorMessage = AbelWorkTunnelCopy.errorMessage(code, developerMode()),
                    )
                }
                completeOperation(outcome)
            }
            true
        } catch (_: RejectedExecutionException) {
            val reset: AbelWorkTunnelUiState
            synchronized(lock) {
                operationInFlight = false
                reset = stateValue.copy(busyAction = AbelWorkTunnelBusyAction.IDLE)
                stateValue = reset
            }
            deliver(reset)
            false
        }
    }

    private fun completeOperation(outcome: OperationOutcome) {
        val dev = developerMode()
        val hosts = runCatching { pairedHostStore.listAuthorized().sortedBy { it.pairedAtEpochMs } }
            .getOrElse { stateValue.pairedHosts }
        val activeHost = resolveActiveHost(hosts)
        val updated: AbelWorkTunnelUiState
        synchronized(lock) {
            operationInFlight = false
            if (closed) return
            val fallbackStatus = statusWithPendingNotice(
                AbelWorkTunnelCopy.entrySummary(hosts, dev),
            )
            updated = stateValue.copy(
                pairedHosts = hosts,
                activeHost = activeHost,
                busyAction = AbelWorkTunnelBusyAction.IDLE,
                lastStatusMessage = outcome.statusMessage
                    ?: if (outcome.errorMessage != null) fallbackStatus else stateValue.lastStatusMessage,
                lastErrorMessage = outcome.errorMessage,
                nativeBackendReady = if (outcome.refreshBackend) probeNativeBackend() else stateValue.nativeBackendReady,
                lastProbe = outcome.probe ?: stateValue.lastProbe,
                lastEstop = outcome.estop ?: stateValue.lastEstop,
                hasPendingStoreNotice = stickyPendingStoreNotice != null,
            )
            stateValue = updated
        }
        val errorCode = outcome.errorCode
        if (!errorCode.isNullOrBlank()) {
            emitDiagnostic(outcome.operation, errorCode)
        }
        deliver(updated)
        if (outcome.refreshHostJobs) {
            hostJobUiController.refreshJobs()
        }
    }

    private fun resolveActiveHost(hosts: List<PairedHostRecord>): PairedHostRecord? {
        val preferredId = preferredActiveHostId
        if (preferredId != null) {
            hosts.firstOrNull { it.hostNodeId == preferredId }?.let { return it }
        }
        val activeId = client.activeHostNodeId()
        if (activeId != null) {
            hosts.firstOrNull { it.hostNodeId == activeId }?.let { return it }
        }
        return latestPairedHost(hosts)
    }

    private fun statusWithPendingNotice(summary: String): String {
        val notice = stickyPendingStoreNotice ?: return summary
        return if (summary.isBlank()) notice else "$notice $summary"
    }

    private fun probeFailure(response: AbelRpcResponse, dev: Boolean): OperationOutcome {
        val code = responseErrorCode(response)
        return OperationOutcome(
            operation = "probe",
            errorCode = code,
            errorMessage = AbelWorkTunnelCopy.errorMessage(code, dev),
        )
    }

    private fun responseErrorCode(response: AbelRpcResponse): String {
        val raw = response.errorCode
        if (!raw.isNullOrBlank()) return safeErrorCode(raw, AbelTunnelErrors.INVALID_REQUEST)
        return when (response.status) {
            AbelRpcStatus.CANCELLED -> AbelTunnelErrors.CANCELLED
            AbelRpcStatus.ESTOP_TRIGGERED -> AbelTunnelErrors.ESTOP_TRIGGERED
            else -> AbelTunnelErrors.INVALID_REQUEST
        }
    }

    private fun isOk(response: AbelRpcResponse): Boolean =
        response.ok && response.status == AbelRpcStatus.OK

    private fun payloadText(payload: Map<String, Any?>?, key: String): String? {
        val raw = payload?.get(key) as? String ?: return null
        return AbelWorkTunnelCopy.sanitizeDisplayText(raw, 48).takeIf { it.isNotEmpty() }
    }

    private fun nextRequestId(prefix: String): String =
        "abel-ui-$prefix-${requestSequence.incrementAndGet()}"

    private fun safeErrorCode(raw: String?, fallback: String): String =
        AbelWorkTunnelCopy.sanitizeErrorCode(raw, fallback)

    private fun probeNativeBackend(): Boolean =
        runCatching { nativeBackendProbe() }.getOrDefault(false)

    private fun developerMode(): Boolean =
        runCatching { developerMode.invoke() }.getOrDefault(false)

    private fun emitDiagnostic(operation: String, errorCode: String) {
        val key = AbelTunnelErrorPolicy.dedupKey(errorCode, operation)
        if (!diagnosticDeduper.shouldEmit(key)) return
        runCatching { diagnosticSink(key) }
    }

    private fun deliver(snapshot: AbelWorkTunnelUiState) {
        val targets = listeners.toList()
        if (targets.isEmpty()) return
        try {
            dispatch {
                targets.forEach { listener ->
                    runCatching { listener(snapshot) }
                }
            }
        } catch (_: Exception) {
            // UI listener dispatch must not break the background operation.
        }
    }

    private data class OperationOutcome(
        val operation: String,
        val statusMessage: String? = null,
        val errorMessage: String? = null,
        val errorCode: String? = null,
        val probe: AbelWorkTunnelProbeResult? = null,
        val estop: AbelWorkTunnelEstopResult? = null,
        val refreshBackend: Boolean = false,
        val refreshHostJobs: Boolean = false,
    )

    companion object {
        private val PAIR_APPROVAL_PUBKEY_PROBE = "abel-pair-pubkey-probe-v1".toByteArray(Charsets.UTF_8)
        private const val PLAN_STREAM_POLL_TIMEOUT_MS = 120L

        fun forApp(
            context: Context,
            developerMode: () -> Boolean,
            dispatch: (() -> Unit) -> Unit = { block -> block() },
        ): AbelWorkTunnelController {
            val stateDir = File(context.filesDir, "abel-tunnel")
            runCatching { if (!stateDir.exists()) stateDir.mkdirs() }
            val store = PairedHostStore.inDirectory(stateDir)
            val transport = NativeAbelTunnelTransport(stateDir)
            val activeJobStore = ActiveHostJobStore.inDirectory(stateDir)
            val loadedPendingJobStore = runCatching {
                PendingHostJobStartStore.inDirectory(stateDir)
            }.getOrNull()
            var pendingStoreNotice: String? = null
            val pendingJobStore = if (loadedPendingJobStore != null) {
                loadedPendingJobStore
            } else {
                val pendingFile = File(stateDir, PendingHostJobStartStore.FILE_NAME)
                val quarantinedFile = File(
                    stateDir,
                    "${PendingHostJobStartStore.FILE_NAME}.corrupt-${System.currentTimeMillis()}",
                )
                val renamed = runCatching { pendingFile.renameTo(quarantinedFile) }.getOrDefault(false)
                if (!renamed && pendingFile.exists()) {
                    runCatching { pendingFile.delete() }
                }
                pendingStoreNotice = "待恢复任务记录异常，已自动隔离且未恢复任何任务。"
                runCatching {
                    PendingHostJobStartStore.inDirectory(stateDir)
                }.getOrNull() ?: PendingHostJobStartStore()
            }
            val deviceModel = runCatching { Build.MODEL }.getOrNull()
            return AbelWorkTunnelController(
                pairedHostStore = store,
                transport = transport,
                developerMode = developerMode,
                dispatch = dispatch,
                nativeBackendProbe = {
                    runCatching { AbelTunnelJniBridge.isLinked() }.getOrDefault(false)
                },
                deviceLabelDefault = AbelWorkTunnelCopy.sanitizeDeviceLabel(deviceModel.orEmpty())
                    .ifBlank { AbelWorkTunnelCopy.DEFAULT_DEVICE_LABEL },
                activeJobStore = activeJobStore,
                pendingJobStore = pendingJobStore,
                pendingStoreNotice = pendingStoreNotice,
            )
        }
    }
}
