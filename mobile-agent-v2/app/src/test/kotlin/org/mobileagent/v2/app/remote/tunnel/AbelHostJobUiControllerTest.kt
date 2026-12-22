package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private val UI_TEST_HOST = "c".repeat(64)
private val UI_TEST_OLD_HOST = "a".repeat(64)
private val UI_TEST_NEW_HOST = "b".repeat(64)
private const val UI_TEST_FINGERPRINT = "2b3c4d5e"
private const val UI_TEST_NOW = 1_800_000_100_000L

private fun uiCapabilities(): HostCapabilities = HostCapabilities(
    version = "0.1.0-m10",
    os = "linux",
    arch = "x86_64",
    supportedTiers = AbelTunnelProtocol.SUPPORTED_TIERS.toList(),
)

private fun uiPreviewPayload(
    token: String = "preview-secret-token-ui",
    argsSha256: String = "a".repeat(64),
    cwd: String = "/home/user/work",
    maxRuntimeSec: Long = 60L,
    expiresAtMs: Long = UI_TEST_NOW + 120_000L,
): Map<String, Any?> = linkedMapOf(
    "preview_token" to token,
    "args_sha256" to argsSha256,
    "cwd" to cwd,
    "max_runtime_sec" to maxRuntimeSec,
    "expires_at_ms" to expiresAtMs,
)

private fun uiStartPayload(
    jobId: String = "job-ui-1",
    clientJobKey: String = "key-ui-1",
    state: String = "RUNNING",
    startedAtMs: Long = UI_TEST_NOW,
    maxRuntimeSec: Long = 60L,
): Map<String, Any?> = linkedMapOf(
    "job_id" to jobId,
    "client_job_key" to clientJobKey,
    "state" to state,
    "started_at_ms" to startedAtMs,
    "max_runtime_sec" to maxRuntimeSec,
)

private fun uiStatusPayload(
    jobId: String,
    clientJobKey: String,
    state: String,
    startedAtMs: Long = UI_TEST_NOW - 5_000L,
    updatedAtMs: Long = UI_TEST_NOW,
    endedAtMs: Long? = null,
    exitCode: Int? = null,
    terminationReason: String? = null,
    logBytes: Long = 0L,
    logTruncated: Boolean = false,
): Map<String, Any?> = linkedMapOf(
    "job_id" to jobId,
    "client_job_key" to clientJobKey,
    "state" to state,
    "started_at_ms" to startedAtMs,
    "updated_at_ms" to updatedAtMs,
    "ended_at_ms" to endedAtMs,
    "exit_code" to exitCode,
    "termination_reason" to terminationReason,
    "log_bytes" to logBytes,
    "log_truncated" to logTruncated,
)

private fun uiTailPayload(
    jobId: String,
    state: String,
    offset: Long,
    nextOffset: Long,
    chunk: String,
    eof: Boolean,
    logTruncated: Boolean = false,
): Map<String, Any?> = linkedMapOf(
    "job_id" to jobId,
    "state" to state,
    "offset" to offset,
    "next_offset" to nextOffset,
    "chunk" to chunk,
    "eof" to eof,
    "log_truncated" to logTruncated,
)

private fun uiCancelPayload(
    jobId: String,
    state: String = "CANCELED",
    alreadyTerminal: Boolean = false,
    endedAtMs: Long? = UI_TEST_NOW + 1_000L,
): Map<String, Any?> = linkedMapOf(
    "job_id" to jobId,
    "state" to state,
    "already_terminal" to alreadyTerminal,
    "ended_at_ms" to endedAtMs,
)

private fun uiSummaryPayload(
    jobId: String,
    clientJobKey: String,
    state: String,
    label: String?,
    startedAtMs: Long,
    updatedAtMs: Long,
    endedAtMs: Long? = null,
    exitCode: Int? = null,
    terminationReason: String? = null,
    maxRuntimeSec: Long = 60L,
    logBytes: Long = 0L,
    logTruncated: Boolean = false,
): Map<String, Any?> = linkedMapOf(
    "job_id" to jobId,
    "client_job_key" to clientJobKey,
    "state" to state,
    "label" to label,
    "started_at_ms" to startedAtMs,
    "updated_at_ms" to updatedAtMs,
    "ended_at_ms" to endedAtMs,
    "exit_code" to exitCode,
    "termination_reason" to terminationReason,
    "max_runtime_sec" to maxRuntimeSec,
    "log_bytes" to logBytes,
    "log_truncated" to logTruncated,
)

private class UiFakeTransport(
    private val onCall: (AbelRpcRequest, Int) -> AbelRpcResponse,
) : AbelTunnelTransport {
    val connectedEndpoints = CopyOnWriteArrayList<AbelTunnelEndpoint>()
    val callRequests = CopyOnWriteArrayList<AbelRpcRequest>()
    private val callCounter = AtomicInteger(0)

    override fun connect(endpoint: AbelTunnelEndpoint) {
        connectedEndpoints += endpoint
    }

    override fun pair(request: AbelPairRequest): AbelPairingResult =
        AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected pair request")

    override fun call(request: AbelRpcRequest): AbelRpcResponse {
        callRequests += request
        return onCall(request, callCounter.incrementAndGet())
    }

    override fun cancel(requestId: String): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected control cancel", requestId)

    override fun estop(): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected control estop")

    override fun close() = Unit
}

private class ManualPollScheduler : HostJobPollScheduler {
    @Volatile
    var lastDelayMs: Long? = null
        private set

    @Volatile
    var cancelledTasks: Int = 0
        private set

    @Volatile
    var isShutdown: Boolean = false
        private set

    private var pendingTask: (() -> Unit)? = null

    @Synchronized
    override fun schedule(delayMs: Long, task: () -> Unit): HostJobPollTask {
        lastDelayMs = delayMs
        pendingTask = task
        return object : HostJobPollTask {
            override fun cancel() {
                synchronized(this@ManualPollScheduler) {
                    cancelledTasks++
                    if (pendingTask === task) pendingTask = null
                }
            }
        }
    }

    fun trigger() {
        val task = synchronized(this) {
            val current = pendingTask
            pendingTask = null
            current
        }
        task?.invoke()
    }

    @Synchronized
    fun hasPending(): Boolean = pendingTask != null

    @Synchronized
    override fun shutdown() {
        isShutdown = true
        pendingTask = null
    }
}

private class UiTestEnv(
    paired: Boolean = true,
    val dir: File = Files.createTempDirectory("abel-host-job-ui-").toFile(),
) : AutoCloseable {
    val pairedStore: PairedHostStore = PairedHostStore.inDirectory(dir)
    var jobStore: ActiveHostJobStore = ActiveHostJobStore.inDirectory(dir)
    var pendingStore: PendingHostJobStartStore = PendingHostJobStartStore.inDirectory(dir)
    val delays = CopyOnWriteArrayList<Long>()
    val scheduler = ManualPollScheduler()
    val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "abel-host-job-ui-test").apply { isDaemon = true }
    }
    var nowMs: Long = UI_TEST_NOW
    private val closeables = mutableListOf<AutoCloseable>()

    init {
        if (paired) {
            pairedStore.recordPairedHost(
                hostNodeId = UI_TEST_HOST,
                displayLabel = "书房主机",
                fingerprint = UI_TEST_FINGERPRINT,
                pairedAtEpochMs = UI_TEST_NOW,
                capabilities = uiCapabilities(),
            )
        }
    }

    fun newTunnel(
        transport: AbelTunnelTransport,
        pairedHostStore: PairedHostStore = pairedStore,
        connect: Boolean = true,
    ): AbelTunnelClient {
        val client = AbelTunnelClient(
            transport = transport,
            pairedHostStore = pairedHostStore,
            nowMs = { nowMs },
            delayMs = { delays += it },
            developerMode = { false },
        )
        closeables += client
        if (connect) client.connectPairedHost(UI_TEST_HOST)
        return client
    }

    fun newController(
        tunnelClient: AbelTunnelClient,
        pairedHostStore: PairedHostStore = pairedStore,
        activeStore: ActiveHostJobStore = jobStore,
        pending: PendingHostJobStartStore = pendingStore,
        pollScheduler: HostJobPollScheduler = scheduler,
    ): AbelHostJobUiController {
        val controller = AbelHostJobUiController(
            tunnelClient = tunnelClient,
            pairedHostStore = pairedHostStore,
            jobStore = activeStore,
            pendingStartStore = pending,
            nowMs = { nowMs },
            executor = executor,
            dispatch = { block -> block() },
            pollIntervalMs = 1_500L,
            pollScheduler = pollScheduler,
        )
        closeables += controller
        return controller
    }

    fun reloadStores() {
        jobStore = ActiveHostJobStore.inDirectory(dir)
        pendingStore = PendingHostJobStartStore.inDirectory(dir)
    }

    override fun close() {
        closeables.reversed().forEach { closeable -> runCatching { closeable.close() } }
        executor.shutdownNow()
        dir.deleteRecursively()
    }
}

private fun awaitUiState(
    ui: AbelHostJobUiController,
    description: String,
    predicate: (AbelHostJobUiState) -> Boolean,
): AbelHostJobUiState {
    ui.state.takeIf(predicate)?.let { return it }
    val latch = CountDownLatch(1)
    val match = AtomicReference<AbelHostJobUiState?>()
    val listener: (AbelHostJobUiState) -> Unit = { state ->
        if (predicate(state)) {
            match.set(state)
            latch.countDown()
        }
    }
    ui.addListener(listener)
    try {
        ui.state.takeIf(predicate)?.let { return it }
        assertTrue(latch.await(5, TimeUnit.SECONDS), "timed out waiting for $description; state=${ui.state}")
        return match.get() ?: ui.state
    } finally {
        ui.removeListener(listener)
    }
}

private fun pendingRecord(
    jobId: String,
    clientJobKey: String,
    state: AbelJobState = AbelJobState.RUNNING,
    nextOffset: Long = 0L,
    label: String = "电脑任务",
): ActiveHostJobRecord = ActiveHostJobRecord(
    jobId = jobId,
    clientJobKey = clientJobKey,
    hostNodeId = UI_TEST_HOST,
    label = label,
    state = state,
    nextOffset = nextOffset,
    startedAtMs = UI_TEST_NOW - 10_000L,
    updatedAtMs = UI_TEST_NOW - 1_000L,
    endedAtMs = null,
    exitCode = null,
    terminationReason = null,
    logTruncated = false,
)

class AbelHostJobUiControllerTest {
    @Test
    fun `job constants errors and non developer copy avoid internal jargon`() {
        assertEquals("job.preview", AbelTunnelProtocol.TOOL_JOB_PREVIEW)
        assertEquals("job.start", AbelTunnelProtocol.TOOL_JOB_START)
        assertEquals("job.status", AbelTunnelProtocol.TOOL_JOB_STATUS)
        assertEquals("job.tail", AbelTunnelProtocol.TOOL_JOB_TAIL)
        assertEquals("job.cancel", AbelTunnelProtocol.TOOL_JOB_CANCEL)
        assertEquals("job.list", AbelTunnelProtocol.TOOL_JOB_LIST)

        val jobErrors = listOf(
            AbelTunnelErrors.JOB_NOT_FOUND,
            AbelTunnelErrors.JOB_LIMIT_EXCEEDED,
            AbelTunnelErrors.JOB_CWD_DENIED,
            AbelTunnelErrors.PREVIEW_MISMATCH,
            AbelTunnelErrors.JOB_DUPLICATE_CLIENT_KEY,
            AbelTunnelErrors.JOB_SPAWN_FAILED,
            AbelTunnelErrors.JOB_INTERNAL_ERROR,
        )
        assertEquals(7, jobErrors.toSet().size)
        val forbidden = listOf(
            "alpn",
            "quic",
            "iroh",
            "jni",
            "rpc",
            "cas",
            "daemon",
            "node_id",
            "preview_token",
            "client_job_key",
            "cwd",
            "ack",
            "offset",
            "eof",
            "exit_code",
            "stream_reset",
        )
        for (code in jobErrors) {
            assertTrue(code in AbelTunnelErrors.ALL_ERROR_CODES)
            val friendly = AbelTunnelErrorPolicy.friendlyMessage(code)
            assertTrue(friendly.isNotBlank(), "blank friendly message for $code")
            val copy = AbelHostJobCopy.errorMessage(code)
            assertTrue(copy.isNotBlank(), "blank copy for $code")
            for (term in forbidden) {
                assertFalse(friendly.lowercase().contains(term), "$code friendly leaked $term")
                assertFalse(copy.lowercase().contains(term), "$code copy leaked $term")
            }
        }
        val labels = AbelJobState.entries.map { AbelHostJobCopy.stateLabel(it) }
        assertEquals(AbelJobState.entries.size, labels.toSet().size)
        val allCopy = buildList {
            addAll(labels)
            addAll(AbelJobState.entries.map { AbelHostJobCopy.resultSummary(it, 3) })
            add(AbelHostJobCopy.SECTION_TITLE)
            add(AbelHostJobCopy.REFRESH_ACTION)
            add(AbelHostJobCopy.VIEW_LOG_ACTION)
            add(AbelHostJobCopy.STOP_ACTION)
            add(AbelHostJobCopy.STOPPING_ACTION)
            add(AbelHostJobCopy.DEFAULT_JOB_NAME)
            add(AbelHostJobCopy.EMPTY_TEXT)
            add(AbelHostJobCopy.PENDING_MESSAGE)
            add(AbelHostJobCopy.CHECK_PENDING_ACTION)
            add(AbelHostJobCopy.CHECKING_PENDING_ACTION)
            add(AbelHostJobCopy.IGNORE_ACTION)
            add(AbelHostJobCopy.RECOVERED_MESSAGE)
            add(AbelHostJobCopy.NOT_CREATED_MESSAGE)
            add(AbelHostJobCopy.EMPTY_LOG_TEXT)
            add(AbelHostJobCopy.LOG_TRUNCATED_MESSAGE)
            add(AbelHostJobCopy.STOP_ACTION)
            add(AbelHostJobCopy.LOG_CLOSE_ACTION)
            add(AbelHostJobCopy.LOG_REFRESH_ACTION)
            add(AbelHostJobCopy.LOG_STOP_ACTION)
        }
        for (text in allCopy) {
            assertTrue(text.isNotBlank())
            for (term in forbidden) {
                assertFalse(text.lowercase().contains(term), "copy '$text' leaked $term")
            }
        }
    }

    @Test
    fun `active host job store persists atomically enforces monotonic offset and excludes secrets`() {
        UiTestEnv(paired = false).use { env ->
            val store = env.jobStore
            val record = ActiveHostJobRecord(
                jobId = "job-persist",
                clientJobKey = "key-persist",
                hostNodeId = UI_TEST_HOST,
                label = "构建任务",
                state = AbelJobState.RUNNING,
                nextOffset = 64L,
                startedAtMs = UI_TEST_NOW - 5_000L,
                updatedAtMs = UI_TEST_NOW,
                endedAtMs = null,
                exitCode = null,
                terminationReason = null,
                logTruncated = false,
            )
            store.upsert(record)
            val file = store.persistenceFile ?: error("expected persistence file")
            assertTrue(file.exists())
            val raw = file.readText(Charsets.UTF_8)
            assertTrue(raw.contains("job-persist"))
            assertTrue(raw.contains("key-persist"))
            assertFalse(raw.contains("preview_token"))
            assertFalse(raw.contains("args_sha256"))
            assertFalse(raw.contains("\"argv\""))
            assertFalse(raw.contains("\"chunk\""))
            assertFalse(raw.contains("\"output\""))
            assertFalse(raw.contains("\"log\""))

            val reloaded = ActiveHostJobStore.inDirectory(env.dir)
            val loaded = reloaded.findByJobId("job-persist") ?: error("missing persisted job")
            assertEquals(64L, loaded.nextOffset)
            assertEquals("key-persist", reloaded.findByClientJobKey(UI_TEST_HOST, "key-persist")?.clientJobKey)

            reloaded.advanceOffset(
                jobId = "job-persist",
                nextOffset = 128L,
                state = AbelJobState.RUNNING,
                logTruncated = true,
                updatedAtMs = UI_TEST_NOW + 100L,
            )
            assertEquals(128L, ActiveHostJobStore.inDirectory(env.dir).findByJobId("job-persist")?.nextOffset)
            val overwritten = file.readText(Charsets.UTF_8)
            assertTrue(overwritten.contains("\"next_offset\":128"))
            assertTrue(overwritten.contains("\"log_truncated\":true"))

            reloaded.advanceOffset(
                jobId = "job-persist",
                nextOffset = 32L,
                state = AbelJobState.RUNNING,
                logTruncated = false,
                updatedAtMs = UI_TEST_NOW + 200L,
            )
            reloaded.upsert(record.copy(nextOffset = 16L, updatedAtMs = UI_TEST_NOW + 300L, logTruncated = false))
            val guarded = ActiveHostJobStore.inDirectory(env.dir).findByJobId("job-persist")
                ?: error("missing guarded job")
            assertEquals(128L, guarded.nextOffset)
            assertTrue(guarded.logTruncated)
            val leftoverTemps = env.dir.listFiles()?.filter { it.name.contains(".tmp") }.orEmpty()
            assertTrue(leftoverTemps.isEmpty(), "temp files left behind: $leftoverTemps")
        }
    }

    @Test
    fun `pending start store persists minimal fields and restores controller state`() {
        UiTestEnv().use { env ->
            val pending = PendingHostJobStart(
                clientJobKey = "key-pending",
                hostNodeId = UI_TEST_HOST,
                label = "待确认任务",
                submittedAtMs = UI_TEST_NOW,
            )
            env.pendingStore.save(pending)
            val file = env.pendingStore.persistenceFile ?: error("expected pending file")
            val raw = file.readText(Charsets.UTF_8)
            assertTrue(raw.contains("client_job_key"))
            assertTrue(raw.contains("host_node_id"))
            assertTrue(raw.contains("label"))
            assertTrue(raw.contains("submitted_at_ms"))
            assertFalse(raw.contains("preview_token"))
            assertFalse(raw.contains("args_sha256"))
            assertFalse(raw.contains("\"argv\""))
            assertFalse(raw.contains("\"chunk\""))
            assertFalse(raw.contains("\"output\""))
            assertFalse(raw.contains("\"log\""))
            val reloaded = PendingHostJobStartStore.inDirectory(env.dir)
            assertEquals(pending, reloaded.findByHost(UI_TEST_HOST))
            assertTrue(env.dir.listFiles()?.none { it.name.contains(".tmp") } ?: true)

            val transport = UiFakeTransport { request, _ ->
                AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            }
            val tunnel = env.newTunnel(transport)
            val ui = env.newController(tunnel)
            assertEquals(pending, ui.state.pendingStart)
            ui.dismissPendingStart()
            assertNull(ui.state.pendingStart)
            val afterClear = PendingHostJobStartStore.inDirectory(env.dir)
            assertNull(afterClear.findByHost(UI_TEST_HOST))
            assertFalse(afterClear.clear(UI_TEST_HOST))
        }
    }

    @Test
    fun `preview start poll tail loop advances offset until terminal eof and syncs ledger`() {
        UiTestEnv().use { env ->
            val offsets = CopyOnWriteArrayList<Long>()
            var tailStep = 0
            val transport = UiFakeTransport { request, _ ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_PREVIEW -> AbelRpcResponse.ok(
                        request.requestId,
                        uiPreviewPayload(token = "pv-secret-loop"),
                    )
                    AbelTunnelProtocol.TOOL_JOB_START -> AbelRpcResponse.ok(
                        request.requestId,
                        uiStartPayload(jobId = "job-ui-1", clientJobKey = "key-ui-1", state = "RUNNING"),
                    )
                    AbelTunnelProtocol.TOOL_JOB_STATUS -> AbelRpcResponse.ok(
                        request.requestId,
                        uiStatusPayload(
                            jobId = "job-ui-1",
                            clientJobKey = "key-ui-1",
                            state = if (tailStep >= 3) "SUCCEEDED" else "RUNNING",
                            startedAtMs = UI_TEST_NOW,
                            updatedAtMs = UI_TEST_NOW + tailStep,
                        ),
                    )
                    AbelTunnelProtocol.TOOL_JOB_TAIL -> {
                        val offset = (request.args["offset"] as Number).toLong()
                        offsets += offset
                        tailStep++
                        val response = when (tailStep) {
                            1 -> uiTailPayload(
                                jobId = "job-ui-1",
                                state = "RUNNING",
                                offset = offset,
                                nextOffset = 7L,
                                chunk = "line-1\n",
                                eof = false,
                            )
                            2 -> uiTailPayload(
                                jobId = "job-ui-1",
                                state = "RUNNING",
                                offset = offset,
                                nextOffset = 14L,
                                chunk = "line-2\n",
                                eof = false,
                            )
                            else -> uiTailPayload(
                                jobId = "job-ui-1",
                                state = "SUCCEEDED",
                                offset = offset,
                                nextOffset = 19L,
                                chunk = "done\n",
                                eof = true,
                            )
                        }
                        AbelRpcResponse.ok(request.requestId, response)
                    }
                    else -> AbelRpcResponse.error(
                        request.requestId,
                        AbelTunnelErrors.INVALID_REQUEST,
                        "unexpected tool",
                    )
                }
            }
            val tunnel = env.newTunnel(transport)
            val ui = env.newController(tunnel)
            val previewClient = AbelHostJobClient(
                tunnelClient = tunnel,
                jobStore = env.jobStore,
                nowMs = { env.nowMs },
                requestIdPrefix = "ui-loop-preview",
            )
            val request = JobStartRequest(
                clientJobKey = "key-ui-1",
                argv = listOf("bash", "-lc", "echo secret-argv-loop"),
                cwd = "/home/user/work",
                maxRuntimeSec = 60L,
                label = "全流程任务",
            )
            val preview = previewClient.previewJob(UI_TEST_HOST, request.toPreviewRequest())
            assertEquals("pv-secret-loop", preview.previewToken)
            assertTrue(ui.submitPreparedStart(request, preview))
            val startedState = awaitUiState(ui, "started job card") { state ->
                state.jobs.any { it.jobId == "job-ui-1" }
            }
            assertEquals(AbelJobState.RUNNING, startedState.jobs.single().state)
            assertEquals("全流程任务", startedState.jobs.single().label)

            assertTrue(ui.openLogDrawer("job-ui-1"))
            val first = awaitUiState(ui, "first tail chunk") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.jobId == "job-ui-1" && !drawer.isLoading &&
                    drawer.logText.contains("line-1")
            }
            assertEquals("line-1\n", first.activeLogDrawer?.logText)
            assertTrue(env.scheduler.hasPending())
            assertEquals(1_500L, env.scheduler.lastDelayMs)
            env.scheduler.trigger()
            val second = awaitUiState(ui, "second tail chunk") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.jobId == "job-ui-1" && !drawer.isLoading &&
                    drawer.logText.contains("line-2")
            }
            assertEquals("line-1\nline-2\n", second.activeLogDrawer?.logText)
            env.scheduler.trigger()
            val terminal = awaitUiState(ui, "terminal eof") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.jobId == "job-ui-1" && !drawer.isLoading &&
                    drawer.state == AbelJobState.SUCCEEDED && drawer.logText.contains("done")
            }
            assertEquals("line-1\nline-2\ndone\n", terminal.activeLogDrawer?.logText)
            assertFalse(terminal.activeLogDrawer?.logTruncated ?: true)
            assertFalse(env.scheduler.hasPending())
            assertEquals(listOf(0L, 7L, 14L), offsets.toList())
            val tailRequests = transport.callRequests.filter { it.toolId == AbelTunnelProtocol.TOOL_JOB_TAIL }
            assertEquals(3, tailRequests.size)
            assertTrue(tailRequests.all { it.effectTier == EffectTier.READ_ONLY })
            val previewRequest = transport.callRequests.single { it.toolId == AbelTunnelProtocol.TOOL_JOB_PREVIEW }
            assertEquals(EffectTier.DRY_RUN, previewRequest.effectTier)
            val startRequests = transport.callRequests.filter { it.toolId == AbelTunnelProtocol.TOOL_JOB_START }
            assertEquals(1, startRequests.size)
            assertEquals(EffectTier.GATED, startRequests.single().effectTier)
            assertEquals("pv-secret-loop", startRequests.single().previewToken)

            val ledger = env.jobStore.findByJobId("job-ui-1") ?: error("missing ledger job")
            assertEquals(19L, ledger.nextOffset)
            assertEquals(AbelJobState.SUCCEEDED, ledger.state)
            assertEquals("全流程任务", ledger.label)
            ui.closeLogDrawer()
            assertNull(ui.state.activeLogDrawer)
            assertFalse(env.scheduler.hasPending())
            val storeRaw = env.jobStore.persistenceFile?.readText(Charsets.UTF_8).orEmpty()
            assertFalse(storeRaw.contains("pv-secret-loop"))
            assertFalse(storeRaw.contains("secret-argv-loop"))
            assertFalse(storeRaw.contains("line-1"))
        }
    }

    @Test
    fun `lost ack keeps gated start single shot persists pending and reconcile recovers after reconnect`() {
        UiTestEnv().use { env ->
            val startAttempts = AtomicInteger(0)
            val statusAttempts = AtomicInteger(0)
            val transport = UiFakeTransport { request, _ ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_START -> {
                        startAttempts.incrementAndGet()
                        AbelRpcResponse.error(request.requestId, AbelTunnelErrors.STREAM_RESET, "reset")
                    }
                    AbelTunnelProtocol.TOOL_JOB_STATUS -> {
                        if (statusAttempts.incrementAndGet() == 1) {
                            AbelRpcResponse.error(request.requestId, AbelTunnelErrors.STREAM_RESET, "reset")
                        } else {
                            AbelRpcResponse.ok(
                                request.requestId,
                                uiStatusPayload(
                                    jobId = "job-recovered",
                                    clientJobKey = "key-lost",
                                    state = "RUNNING",
                                    startedAtMs = UI_TEST_NOW,
                                    updatedAtMs = UI_TEST_NOW + 500L,
                                ),
                            )
                        }
                    }
                    else -> AbelRpcResponse.error(
                        request.requestId,
                        AbelTunnelErrors.INVALID_REQUEST,
                        "unexpected",
                    )
                }
            }
            val tunnel = env.newTunnel(transport)
            val ui = env.newController(tunnel)
            val request = JobStartRequest(
                clientJobKey = "key-lost",
                argv = listOf("bash", "-lc", "echo secret-argv-lost-ui"),
                cwd = "/tmp/work",
                maxRuntimeSec = 60L,
                label = "丢确认任务",
            )
            val preview = JobPreviewResult(
                previewToken = "pv-secret-lost-ui",
                argsSha256 = "b".repeat(64),
                cwd = "/tmp/work",
                maxRuntimeSec = 60L,
                expiresAtMs = UI_TEST_NOW + 60_000L,
            )
            assertTrue(ui.submitPreparedStart(request, preview))
            val pendingState = awaitUiState(ui, "pending start persisted") { state ->
                state.pendingStart?.clientJobKey == "key-lost"
            }
            assertEquals("key-lost", pendingState.pendingStart?.clientJobKey)
            assertEquals(AbelHostJobCopy.PENDING_MESSAGE, pendingState.bannerMessage)
            assertTrue(pendingState.bannerIsError)
            assertEquals(1, startAttempts.get())
            assertEquals(1, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_START })
            assertEquals(1, transport.connectedEndpoints.size)
            assertTrue(env.delays.isEmpty())
            assertTrue(env.jobStore.listAll().isEmpty())
            val pendingRaw = env.pendingStore.persistenceFile?.readText(Charsets.UTF_8).orEmpty()
            assertTrue(pendingRaw.contains("key-lost"))
            assertFalse(pendingRaw.contains("pv-secret-lost-ui"))
            assertFalse(pendingRaw.contains("secret-argv-lost-ui"))

            assertTrue(ui.reconcilePendingStart())
            val recoveredState = awaitUiState(ui, "reconcile recovered") { state ->
                !state.isReconcilingPending && state.pendingStart == null &&
                    state.jobs.any { it.jobId == "job-recovered" }
            }
            assertNull(recoveredState.pendingStart)
            assertEquals(AbelHostJobCopy.RECOVERED_MESSAGE, recoveredState.bannerMessage)
            assertFalse(recoveredState.bannerIsError)
            assertEquals(1, startAttempts.get())
            assertEquals(1, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_START })
            assertEquals(2, transport.connectedEndpoints.size)
            assertEquals(listOf(400L), env.delays.toList())
            val statusRequests = transport.callRequests.filter { it.toolId == AbelTunnelProtocol.TOOL_JOB_STATUS }
            assertEquals(2, statusRequests.size)
            assertTrue(statusRequests.all { it.effectTier == EffectTier.READ_ONLY })
            assertTrue(statusRequests.all { it.args["client_job_key"] == "key-lost" && !it.args.containsKey("job_id") })
            val stored = env.jobStore.findByClientJobKey(UI_TEST_HOST, "key-lost") ?: error("missing recovered job")
            assertEquals("job-recovered", stored.jobId)
            assertEquals("丢确认任务", stored.label)
            assertEquals(0L, stored.nextOffset)
            assertNull(env.pendingStore.findByHost(UI_TEST_HOST))
            assertEquals("RUNNING", recoveredState.jobs.first { it.jobId == "job-recovered" }.state.wire)
        }
    }

    @Test
    fun `lost ack reconcile reports not created when host never received start`() {
        UiTestEnv().use { env ->
            val startAttempts = AtomicInteger(0)
            val transport = UiFakeTransport { request, _ ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_START -> {
                        startAttempts.incrementAndGet()
                        AbelRpcResponse.error(request.requestId, AbelTunnelErrors.TRANSPORT_UNAVAILABLE, "offline")
                    }
                    AbelTunnelProtocol.TOOL_JOB_STATUS -> AbelRpcResponse.error(
                        request.requestId,
                        AbelTunnelErrors.JOB_NOT_FOUND,
                        "missing",
                    )
                    else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val tunnel = env.newTunnel(transport)
            val ui = env.newController(tunnel)
            val request = JobStartRequest(
                clientJobKey = "key-missing",
                argv = listOf("echo", "safe"),
                cwd = "/tmp/work",
                label = "未创建任务",
            )
            val preview = JobPreviewResult(
                previewToken = "pv-secret-missing",
                argsSha256 = "c".repeat(64),
                cwd = "/tmp/work",
                maxRuntimeSec = 60L,
                expiresAtMs = UI_TEST_NOW + 60_000L,
            )
            assertTrue(ui.submitPreparedStart(request, preview))
            awaitUiState(ui, "pending missing") { it.pendingStart?.clientJobKey == "key-missing" }
            assertEquals(1, startAttempts.get())
            assertEquals(1, transport.connectedEndpoints.size)
            assertTrue(env.delays.isEmpty())

            assertTrue(ui.reconcilePendingStart())
            val notCreated = awaitUiState(ui, "reconcile not created") { state ->
                !state.isReconcilingPending && state.pendingStart == null &&
                    state.bannerMessage == AbelHostJobCopy.NOT_CREATED_MESSAGE
            }
            assertNull(notCreated.pendingStart)
            assertFalse(notCreated.bannerIsError)
            assertTrue(notCreated.jobs.isEmpty())
            assertEquals(1, startAttempts.get())
            assertEquals(1, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_STATUS })
            assertTrue(env.jobStore.listAll().isEmpty())
            assertNull(env.pendingStore.findByHost(UI_TEST_HOST))
            assertEquals(1, transport.connectedEndpoints.size)
            assertTrue(env.delays.isEmpty())
        }
    }

    @Test
    fun `reconcile failure keeps pending and allows retrying check`() {
        UiTestEnv().use { env ->
            val startAttempts = AtomicInteger(0)
            val statusAttempts = AtomicInteger(0)
            val transport = UiFakeTransport { request, _ ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_START -> {
                        startAttempts.incrementAndGet()
                        AbelRpcResponse.error(request.requestId, AbelTunnelErrors.STREAM_RESET, "reset")
                    }
                    AbelTunnelProtocol.TOOL_JOB_STATUS -> {
                        if (statusAttempts.incrementAndGet() == 1) {
                            AbelRpcResponse.error(
                                request.requestId,
                                AbelTunnelErrors.JOB_INTERNAL_ERROR,
                                "internal",
                            )
                        } else {
                            AbelRpcResponse.ok(
                                request.requestId,
                                uiStatusPayload(
                                    jobId = "job-retry",
                                    clientJobKey = "key-retry",
                                    state = "RUNNING",
                                    startedAtMs = UI_TEST_NOW,
                                    updatedAtMs = UI_TEST_NOW + 200L,
                                ),
                            )
                        }
                    }
                    else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val tunnel = env.newTunnel(transport)
            val ui = env.newController(tunnel)
            val request = JobStartRequest(
                clientJobKey = "key-retry",
                argv = listOf("echo", "safe"),
                cwd = "/tmp/work",
                label = "重试任务",
            )
            val preview = JobPreviewResult(
                previewToken = "pv-secret-retry",
                argsSha256 = "d".repeat(64),
                cwd = "/tmp/work",
                maxRuntimeSec = 60L,
                expiresAtMs = UI_TEST_NOW + 60_000L,
            )
            assertTrue(ui.submitPreparedStart(request, preview))
            awaitUiState(ui, "pending retry") { it.pendingStart?.clientJobKey == "key-retry" }
            assertEquals(1, startAttempts.get())

            assertTrue(ui.reconcilePendingStart())
            val failed = awaitUiState(ui, "reconcile failed") { state ->
                !state.isReconcilingPending && state.bannerIsError
            }
            assertEquals("key-retry", failed.pendingStart?.clientJobKey)
            assertEquals(AbelHostJobCopy.errorMessage(AbelTunnelErrors.JOB_INTERNAL_ERROR), failed.bannerMessage)
            assertTrue(failed.bannerMessage.orEmpty().isNotBlank())
            assertNotNull(env.pendingStore.findByHost(UI_TEST_HOST))
            assertTrue(env.jobStore.listAll().isEmpty())
            assertEquals(1, startAttempts.get())

            assertTrue(ui.reconcilePendingStart())
            val recovered = awaitUiState(ui, "retry reconcile recovered") { state ->
                !state.isReconcilingPending && state.pendingStart == null &&
                    state.jobs.any { it.jobId == "job-retry" }
            }
            assertEquals(AbelHostJobCopy.RECOVERED_MESSAGE, recovered.bannerMessage)
            assertFalse(recovered.bannerIsError)
            assertNull(env.pendingStore.findByHost(UI_TEST_HOST))
            assertEquals(1, startAttempts.get())
            assertEquals(1, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_START })
            assertEquals(2, statusAttempts.get())
        }
    }

    @Test
    fun `rebuilt controller resumes tail from ledger offset across stream reset reconnect`() {
        UiTestEnv().use { env ->
            env.jobStore.upsert(pendingRecord("job-resume", "key-resume", nextOffset = 128L, label = "续读任务"))
            env.reloadStores()
            val pairedReload = PairedHostStore.inDirectory(env.dir)
            val tailOffsets = CopyOnWriteArrayList<Long>()
            val tailAttempts = AtomicInteger(0)
            val transport = UiFakeTransport { request, _ ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_STATUS -> AbelRpcResponse.ok(
                        request.requestId,
                        uiStatusPayload(
                            jobId = "job-resume",
                            clientJobKey = "key-resume",
                            state = "RUNNING",
                            startedAtMs = UI_TEST_NOW - 10_000L,
                            updatedAtMs = UI_TEST_NOW,
                        ),
                    )
                    AbelTunnelProtocol.TOOL_JOB_TAIL -> {
                        val offset = (request.args["offset"] as Number).toLong()
                        tailOffsets += offset
                        if (tailAttempts.incrementAndGet() == 1) {
                            AbelRpcResponse.error(request.requestId, AbelTunnelErrors.STREAM_RESET, "reset")
                        } else {
                            AbelRpcResponse.ok(
                                request.requestId,
                                uiTailPayload(
                                    jobId = "job-resume",
                                    state = "RUNNING",
                                    offset = offset,
                                    nextOffset = offset + 8L,
                                    chunk = "resumed\n",
                                    eof = false,
                                ),
                            )
                        }
                    }
                    else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val tunnel = env.newTunnel(transport, pairedHostStore = pairedReload)
            val ui = env.newController(
                tunnelClient = tunnel,
                pairedHostStore = pairedReload,
                activeStore = env.jobStore,
                pending = env.pendingStore,
            )
            assertEquals("续读任务", ui.state.jobs.single().label)
            assertEquals(128L, env.jobStore.findByJobId("job-resume")?.nextOffset)

            assertTrue(ui.openLogDrawer("job-resume"))
            val resumed = awaitUiState(ui, "resumed tail chunk") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.jobId == "job-resume" && !drawer.isLoading &&
                    drawer.logText.contains("resumed")
            }
            assertEquals("resumed\n", resumed.activeLogDrawer?.logText)
            assertEquals(AbelJobState.RUNNING, resumed.activeLogDrawer?.state)
            assertEquals(listOf(128L, 128L), tailOffsets.toList())
            val tailRequests = transport.callRequests.filter { it.toolId == AbelTunnelProtocol.TOOL_JOB_TAIL }
            assertEquals(2, tailRequests.size)
            assertTrue(tailRequests.all { it.effectTier == EffectTier.READ_ONLY })
            assertTrue(tailRequests.all { (it.args["offset"] as Number).toLong() == 128L })
            assertEquals(2, transport.connectedEndpoints.size)
            assertEquals(listOf(400L), env.delays.toList())
            assertEquals(136L, env.jobStore.findByJobId("job-resume")?.nextOffset)
            assertTrue(env.scheduler.hasPending())

            ui.closeLogDrawer()
            assertNull(ui.state.activeLogDrawer)
            assertFalse(env.scheduler.hasPending())

            assertTrue(ui.openLogDrawer("job-resume"))
            awaitUiState(ui, "reopened resumed drawer") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.jobId == "job-resume" && !drawer.isLoading &&
                    drawer.logText.isNotEmpty()
            }
            assertTrue(env.scheduler.hasPending())
            ui.onHostUnpaired()
            assertNull(ui.state.activeLogDrawer)
            assertTrue(ui.state.jobs.isEmpty())
            assertFalse(env.scheduler.hasPending())
        }
    }

    @Test
    fun `cancel job blocks double tap is idempotent with already terminal and updates drawer`() {
        UiTestEnv().use { env ->
            env.jobStore.upsert(pendingRecord("job-cancel", "key-cancel", label = "停止测试"))
            val cancelRequests = AtomicInteger(0)
            val cancelStarted = CountDownLatch(1)
            val releaseCancel = CountDownLatch(1)
            val transport = UiFakeTransport { request, _ ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_STATUS -> AbelRpcResponse.ok(
                        request.requestId,
                        uiStatusPayload(
                            jobId = "job-cancel",
                            clientJobKey = "key-cancel",
                            state = "RUNNING",
                            startedAtMs = UI_TEST_NOW - 10_000L,
                            updatedAtMs = UI_TEST_NOW,
                        ),
                    )
                    AbelTunnelProtocol.TOOL_JOB_TAIL -> AbelRpcResponse.ok(
                        request.requestId,
                        uiTailPayload(
                            jobId = "job-cancel",
                            state = "RUNNING",
                            offset = (request.args["offset"] as Number).toLong(),
                            nextOffset = (request.args["offset"] as Number).toLong(),
                            chunk = "",
                            eof = false,
                        ),
                    )
                    AbelTunnelProtocol.TOOL_JOB_CANCEL -> {
                        cancelRequests.incrementAndGet()
                        cancelStarted.countDown()
                        releaseCancel.await(5, TimeUnit.SECONDS)
                        AbelRpcResponse.ok(
                            request.requestId,
                            uiCancelPayload(
                                jobId = "job-cancel",
                                state = "CANCELED",
                                alreadyTerminal = true,
                                endedAtMs = UI_TEST_NOW + 1_000L,
                            ),
                        )
                    }
                    else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val tunnel = env.newTunnel(transport)
            val ui = env.newController(tunnel)
            assertTrue(ui.openLogDrawer("job-cancel"))
            awaitUiState(ui, "drawer open before cancel") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.jobId == "job-cancel" && !drawer.isLoading &&
                    drawer.state == AbelJobState.RUNNING
            }
            assertTrue(env.scheduler.hasPending())

            assertTrue(ui.cancelJob("job-cancel"))
            assertTrue(cancelStarted.await(5, TimeUnit.SECONDS))
            assertTrue("job-cancel" in ui.state.cancelingJobIds)
            assertEquals(true, ui.state.activeLogDrawer?.isCanceling)
            assertFalse(ui.cancelJob("job-cancel"))
            assertEquals(1, cancelRequests.get())
            releaseCancel.countDown()
            val terminal = awaitUiState(ui, "cancel terminal and drawer update") { state ->
                state.cancelingJobIds.isEmpty() &&
                    state.jobs.firstOrNull { it.jobId == "job-cancel" }?.state == AbelJobState.CANCELED &&
                    state.activeLogDrawer?.state == AbelJobState.CANCELED &&
                    state.activeLogDrawer?.isCanceling == false
            }
            assertEquals(1, cancelRequests.get())
            val cancelRequest = transport.callRequests.single { it.toolId == AbelTunnelProtocol.TOOL_JOB_CANCEL }
            assertEquals(EffectTier.DRY_RUN, cancelRequest.effectTier)
            assertEquals("job-cancel", cancelRequest.args["job_id"])
            assertFalse(cancelRequest.args.containsKey("reason"))
            assertNull(cancelRequest.previewToken)
            assertFalse(env.scheduler.hasPending())
            val ledger = env.jobStore.findByJobId("job-cancel") ?: error("missing canceled job")
            assertEquals(AbelJobState.CANCELED, ledger.state)
            assertEquals(UI_TEST_NOW + 1_000L, ledger.endedAtMs)
            assertFalse(ui.cancelJob("job-cancel"))
            assertEquals(1, cancelRequests.get())
            assertEquals(AbelJobState.CANCELED, terminal.jobs.single().state)
            assertEquals("已停止", AbelHostJobCopy.stateLabel(terminal.activeLogDrawer!!.state))
        }
    }

    @Test
    fun `tail max bytes clamps to supported bounds`() {
        UiTestEnv().use { env ->
            env.jobStore.upsert(pendingRecord("job-clamp", "key-clamp"))
            val observedMaxBytes = CopyOnWriteArrayList<Int>()
            val transport = UiFakeTransport { request, _ ->
                if (request.toolId == AbelTunnelProtocol.TOOL_JOB_TAIL) {
                    val maxBytes = (request.args["max_bytes"] as Number).toInt()
                    observedMaxBytes += maxBytes
                    val offset = (request.args["offset"] as Number).toLong()
                    AbelRpcResponse.ok(
                        request.requestId,
                        uiTailPayload(
                            jobId = "job-clamp",
                            state = "RUNNING",
                            offset = offset,
                            nextOffset = offset,
                            chunk = "",
                            eof = false,
                        ),
                    )
                } else {
                    AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val tunnel = env.newTunnel(transport)
            val jobClient = AbelHostJobClient(
                tunnelClient = tunnel,
                jobStore = env.jobStore,
                nowMs = { env.nowMs },
            )
            jobClient.tailJob(UI_TEST_HOST, "job-clamp", maxBytes = 1)
            jobClient.tailJob(UI_TEST_HOST, "job-clamp", maxBytes = 200_000)
            assertEquals(listOf(1_024, 32_768), observedMaxBytes.toList())
            assertTrue(transport.callRequests.all { it.toolId == AbelTunnelProtocol.TOOL_JOB_TAIL })
            assertTrue(transport.callRequests.all { it.effectTier == EffectTier.READ_ONLY })
        }
    }

    @Test
    fun `log drawer folds output over 64 KiB on line boundaries and stops polling at terminal`() {
        UiTestEnv().use { env ->
            env.jobStore.upsert(pendingRecord("job-big", "key-big", label = "长日志任务"))
            fun makeChunk(tag: String, targetBytes: Int): String {
                val builder = StringBuilder(targetBytes + 96)
                var line = 0
                while (builder.length < targetBytes) {
                    builder.append(tag)
                        .append('-')
                        .append(line.toString().padStart(4, '0'))
                        .append("-0123456789abcdefghijklmnopqrstuvwxyz\n")
                    line++
                }
                return builder.toString()
            }
            val chunks = listOf(
                makeChunk("one", 30_000),
                makeChunk("two", 30_000),
                makeChunk("three", 30_000),
            )
            var tailIndex = 0
            var completed = false
            val transport = UiFakeTransport { request, _ ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_STATUS -> AbelRpcResponse.ok(
                        request.requestId,
                        uiStatusPayload(
                            jobId = "job-big",
                            clientJobKey = "key-big",
                            state = if (completed) "SUCCEEDED" else "RUNNING",
                            startedAtMs = UI_TEST_NOW - 10_000L,
                            updatedAtMs = UI_TEST_NOW,
                        ),
                    )
                    AbelTunnelProtocol.TOOL_JOB_TAIL -> {
                        val offset = (request.args["offset"] as Number).toLong()
                        val chunk = chunks.getOrElse(tailIndex) { "" }
                        tailIndex++
                        if (tailIndex >= chunks.size) completed = true
                        AbelRpcResponse.ok(
                            request.requestId,
                            uiTailPayload(
                                jobId = "job-big",
                                state = if (completed) "SUCCEEDED" else "RUNNING",
                                offset = offset,
                                nextOffset = offset + chunk.toByteArray(Charsets.UTF_8).size,
                                chunk = chunk,
                                eof = completed,
                            ),
                        )
                    }
                    else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val tunnel = env.newTunnel(transport)
            val ui = env.newController(tunnel)
            assertTrue(ui.openLogDrawer("job-big"))
            val first = awaitUiState(ui, "first big chunk") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.jobId == "job-big" && !drawer.isLoading &&
                    drawer.logText.contains("one-0000")
            }
            assertFalse(first.activeLogDrawer?.logTruncated ?: true)
            assertTrue(env.scheduler.hasPending())
            env.scheduler.trigger()
            awaitUiState(ui, "second big chunk") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.jobId == "job-big" && !drawer.isLoading &&
                    drawer.logText.contains("two-0000")
            }
            assertTrue(env.scheduler.hasPending())
            env.scheduler.trigger()
            val terminal = awaitUiState(ui, "folded terminal log") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.jobId == "job-big" && !drawer.isLoading &&
                    drawer.state == AbelJobState.SUCCEEDED && drawer.logTruncated
            }
            val drawer = terminal.activeLogDrawer ?: error("missing terminal drawer")
            assertTrue(drawer.logText.toByteArray(Charsets.UTF_8).size <= ABEL_HOST_JOB_LOG_MAX_BYTES)
            assertTrue(drawer.logText.endsWith(chunks[2]))
            assertFalse(drawer.logText.contains("one-0000"))
            assertFalse(drawer.logText.contains("\uFFFD"))
            assertFalse(env.scheduler.hasPending())
            val expectedOffset = chunks.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }
            assertEquals(expectedOffset, env.jobStore.findByJobId("job-big")?.nextOffset)

            val utf8Tail = "开头\n" + "中".repeat(25_000) + "尾\n"
            val (folded, wasFolded) = appendHostJobLogCapped(utf8Tail, "")
            assertTrue(wasFolded)
            assertTrue(folded.toByteArray(Charsets.UTF_8).size <= ABEL_HOST_JOB_LOG_MAX_BYTES)
            assertFalse(folded.contains("\uFFFD"))
            assertTrue(folded.endsWith("尾\n"))

            ui.onHostUnpaired()
            assertNull(ui.state.activeLogDrawer)
            assertTrue(ui.state.jobs.isEmpty())
            assertFalse(env.scheduler.hasPending())
        }
    }

    @Test
    fun `refresh merges ledger and remote jobs puts active first and unpair clears state`() {
        UiTestEnv().use { env ->
            env.jobStore.upsert(
                pendingRecord("job-local", "key-local", state = AbelJobState.RUNNING, label = "本地任务")
                    .copy(startedAtMs = UI_TEST_NOW - 20_000L, updatedAtMs = UI_TEST_NOW - 10_000L),
            )
            env.jobStore.upsert(
                pendingRecord("job-old", "key-old", state = AbelJobState.SUCCEEDED, label = "旧任务")
                    .copy(startedAtMs = UI_TEST_NOW - 50_000L, updatedAtMs = UI_TEST_NOW - 40_000L, endedAtMs = UI_TEST_NOW - 45_000L, exitCode = 0),
            )
            val pending = PendingHostJobStart(
                clientJobKey = "key-pending-cold",
                hostNodeId = UI_TEST_HOST,
                label = "冷启动待确认",
                submittedAtMs = UI_TEST_NOW,
            )
            env.pendingStore.save(pending)
            val listRequests = AtomicInteger(0)
            val transport = UiFakeTransport { request, _ ->
                if (request.toolId == AbelTunnelProtocol.TOOL_JOB_LIST) {
                    listRequests.incrementAndGet()
                    AbelRpcResponse.ok(
                        request.requestId,
                        linkedMapOf(
                            "jobs" to listOf(
                                uiSummaryPayload(
                                    jobId = "job-remote",
                                    clientJobKey = "key-remote",
                                    state = "RUNNING",
                                    label = "远端任务",
                                    startedAtMs = UI_TEST_NOW - 5_000L,
                                    updatedAtMs = UI_TEST_NOW - 1_000L,
                                ),
                            ),
                        ),
                    )
                } else {
                    AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val tunnel = env.newTunnel(transport)
            val ui = env.newController(tunnel)
            assertEquals(listOf("job-local", "job-old"), ui.state.jobs.map { it.jobId })
            assertEquals(pending, ui.state.pendingStart)
            assertTrue(ui.refreshJobs())
            val refreshed = awaitUiState(ui, "refreshed jobs") { state ->
                !state.isSyncingJobs && state.jobs.any { it.jobId == "job-remote" }
            }
            assertEquals(listOf("job-remote", "job-local", "job-old"), refreshed.jobs.map { it.jobId })
            assertEquals("远端任务", refreshed.jobs.first().label)
            assertEquals(EffectTier.READ_ONLY, transport.callRequests.single().effectTier)
            assertEquals(20, (transport.callRequests.single().args["limit"] as Number).toInt())

            ui.onHostUnpaired()
            assertTrue(ui.state.jobs.isEmpty())
            assertNull(ui.state.pendingStart)
            assertFalse(ui.state.isSyncingJobs)
            assertNull(ui.state.activeLogDrawer)
            env.pairedStore.revoke(UI_TEST_HOST)
            ui.onHostUnpaired()
            assertTrue(ui.refreshJobs())
            assertTrue(ui.state.jobs.isEmpty())
            assertFalse(ui.state.isSyncingJobs)
            assertEquals(1, listRequests.get())
            assertEquals(listOf("job-remote", "job-local", "job-old"), refreshed.jobs.map { it.jobId })
        }
    }
    @Test
    fun `pending start store rejects corrupt json and forbidden fields fail closed`() {
        val dir = Files.createTempDirectory("abel-pending-strict-").toFile()
        try {
            val file = File(dir, PendingHostJobStartStore.FILE_NAME)
            file.writeText("{not-valid-json", Charsets.UTF_8)
            val corrupt = assertThrows(AbelTunnelException::class.java) {
                PendingHostJobStartStore.inDirectory(dir)
            }
            assertEquals(AbelTunnelErrors.INVALID_REQUEST, corrupt.errorCode)

            file.writeText(
                """{"schema":"${PendingHostJobStartStore.SCHEMA}","pending":[{"client_job_key":"key-forbidden","host_node_id":"$UI_TEST_HOST","label":"禁用字段","submitted_at_ms":100,"preview_token":"secret","argv":["id"]}]}""",
                Charsets.UTF_8,
            )
            val forbidden = assertThrows(AbelTunnelException::class.java) {
                PendingHostJobStartStore.inDirectory(dir)
            }
            assertEquals(AbelTunnelErrors.INVALID_REQUEST, forbidden.errorCode)
            assertTrue(forbidden.message.orEmpty().contains("待恢复任务记录损坏"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `pending start store keeps sibling entries and migrates legacy schema`() {
        val dir = Files.createTempDirectory("abel-pending-queue-").toFile()
        try {
            val file = File(dir, PendingHostJobStartStore.FILE_NAME)
            file.writeText(
                """{"schema":"abel-tunnel.pending-host-job-start.v1","pending":[{"client_job_key":"key-legacy","host_node_id":"$UI_TEST_HOST","label":"旧任务","submitted_at_ms":100}]}""",
                Charsets.UTF_8,
            )
            val store = PendingHostJobStartStore.inDirectory(dir)
            assertEquals("key-legacy", store.findByHost(UI_TEST_HOST)?.clientJobKey)
            assertEquals(1, store.findAllByHost(UI_TEST_HOST).size)
            store.save(PendingHostJobStart("key-second", UI_TEST_HOST, "新任务", 200L))
            assertEquals(
                listOf("key-legacy", "key-second"),
                store.findAllByHost(UI_TEST_HOST).map { it.clientJobKey },
            )
            val raw = file.readText(Charsets.UTF_8)
            assertTrue(raw.contains("\"schema\":\"${PendingHostJobStartStore.SCHEMA}\""))
            assertTrue(store.clear(UI_TEST_HOST, "key-legacy"))
            assertFalse(store.clear(UI_TEST_HOST, "key-legacy"))
            assertEquals(
                listOf("key-second"),
                store.findAllByHost(UI_TEST_HOST).map { it.clientJobKey },
            )
            val reloaded = PendingHostJobStartStore.inDirectory(dir)
            assertEquals(
                listOf("key-second"),
                reloaded.findAllByHost(UI_TEST_HOST).map { it.clientJobKey },
            )
            assertEquals(1, reloaded.listAll().size)
            reloaded.save(PendingHostJobStart("key-third", UI_TEST_HOST, null, 300L))
            assertEquals(2, reloaded.findAllByHost(UI_TEST_HOST).size)
            assertFalse(reloaded.clear(UI_TEST_HOST, "key-missing"))
            assertEquals(2, reloaded.findAllByHost(UI_TEST_HOST).size)
            assertTrue(reloaded.clear(UI_TEST_HOST))
            assertFalse(reloaded.clear(UI_TEST_HOST))
            assertTrue(reloaded.listAll().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `pending start queue reconciles each client job key independently`() {
        UiTestEnv().use { env ->
            env.pendingStore.save(
                PendingHostJobStart("key-recover", UI_TEST_HOST, "恢复任务", UI_TEST_NOW),
            )
            env.pendingStore.save(
                PendingHostJobStart("key-missing", UI_TEST_HOST, "未创建任务", UI_TEST_NOW + 1L),
            )
            val statusKeys = CopyOnWriteArrayList<String>()
            val transport = UiFakeTransport { request, _ ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_STATUS -> {
                        val key = request.args["client_job_key"] as? String
                        if (key != null) statusKeys += key
                        if (key == "key-recover") {
                            AbelRpcResponse.ok(
                                request.requestId,
                                uiStatusPayload(
                                    jobId = "job-recovered",
                                    clientJobKey = "key-recover",
                                    state = "RUNNING",
                                    startedAtMs = UI_TEST_NOW - 1_000L,
                                    updatedAtMs = UI_TEST_NOW,
                                ),
                            )
                        } else {
                            AbelRpcResponse.error(
                                request.requestId,
                                AbelTunnelErrors.JOB_NOT_FOUND,
                                "missing",
                            )
                        }
                    }
                    else -> AbelRpcResponse.error(
                        request.requestId,
                        AbelTunnelErrors.INVALID_REQUEST,
                        "unexpected",
                    )
                }
            }
            val tunnel = env.newTunnel(transport)
            val ui = env.newController(tunnel)
            assertEquals(2, ui.state.pendingCount)
            assertEquals(
                listOf("key-recover", "key-missing"),
                ui.state.pendingStarts.map { it.clientJobKey },
            )
            assertTrue(ui.reconcilePendingStart())
            val done = awaitUiState(ui, "pending queue reconciled") { state ->
                !state.isReconcilingPending &&
                    state.pendingCount == 0 &&
                    state.pendingStart == null &&
                    state.jobs.any { it.jobId == "job-recovered" }
            }
            assertEquals(0, done.pendingCount)
            assertEquals(listOf("key-recover", "key-missing"), statusKeys)
            assertNull(done.pendingStart)
            assertTrue(env.pendingStore.listAll().isEmpty())
        }
    }

    @Test
    fun `dismissing one queued pending start keeps siblings and advances head`() {
        UiTestEnv().use { env ->
            env.pendingStore.save(
                PendingHostJobStart("key-one", UI_TEST_HOST, "任务一", UI_TEST_NOW),
            )
            env.pendingStore.save(
                PendingHostJobStart("key-two", UI_TEST_HOST, "任务二", UI_TEST_NOW + 1L),
            )
            val transport = UiFakeTransport { request, _ ->
                AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            }
            val tunnel = env.newTunnel(transport)
            val ui = env.newController(tunnel)
            assertEquals(2, ui.state.pendingCount)
            ui.dismissPendingStart("key-one")
            assertEquals(1, ui.state.pendingCount)
            assertEquals("key-two", ui.state.pendingStart?.clientJobKey)
            assertEquals(
                listOf("key-two"),
                env.pendingStore.findAllByHost(UI_TEST_HOST).map { it.clientJobKey },
            )
            ui.dismissPendingStart("key-two")
            assertEquals(0, ui.state.pendingCount)
            assertNull(ui.state.pendingStart)
            assertTrue(env.pendingStore.listAll().isEmpty())
        }
    }

    @Test
    fun `multi host cold start loads newest paired host legacy pending and upgrades to v2 on reconcile`() {
        UiTestEnv(paired = false).use { env ->
            env.pairedStore.recordPairedHost(
                hostNodeId = UI_TEST_OLD_HOST,
                displayLabel = "旧主机",
                fingerprint = UI_TEST_FINGERPRINT,
                pairedAtEpochMs = 1_000L,
                capabilities = uiCapabilities(),
            )
            env.pairedStore.recordPairedHost(
                hostNodeId = UI_TEST_NEW_HOST,
                displayLabel = "新主机",
                fingerprint = UI_TEST_FINGERPRINT,
                pairedAtEpochMs = 2_000L,
                capabilities = uiCapabilities(),
            )
            val pendingFile = File(env.dir, PendingHostJobStartStore.FILE_NAME)
            pendingFile.writeText(
                """{"schema":"abel-tunnel.pending-host-job-start.v1","pending":[{"client_job_key":"key-v1-migrate","host_node_id":"$UI_TEST_NEW_HOST","label":"旧版待恢复任务","submitted_at_ms":2500}]}""",
                Charsets.UTF_8,
            )
            env.reloadStores()
            val transport = UiFakeTransport { request, _ ->
                if (request.toolId == AbelTunnelProtocol.TOOL_JOB_STATUS) {
                    AbelRpcResponse.ok(
                        request.requestId,
                        uiStatusPayload(
                            jobId = "job-v1-migrated",
                            clientJobKey = "key-v1-migrate",
                            state = "RUNNING",
                            startedAtMs = UI_TEST_NOW,
                            updatedAtMs = UI_TEST_NOW + 500L,
                        ),
                    )
                } else {
                    AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val tunnel = env.newTunnel(transport, connect = false)
            val ui = env.newController(tunnel, pending = env.pendingStore)
            assertEquals(
                listOf("key-v1-migrate"),
                ui.state.pendingStarts.map { it.clientJobKey },
            )
            assertEquals(UI_TEST_NEW_HOST, ui.state.pendingStart?.hostNodeId)
            assertEquals("旧版待恢复任务", ui.state.pendingStart?.label)

            assertTrue(ui.reconcilePendingStart())
            val reconciled = awaitUiState(ui, "legacy pending reconciled") { state ->
                !state.isReconcilingPending &&
                    state.pendingCount == 0 &&
                    state.jobs.any { it.jobId == "job-v1-migrated" }
            }
            assertNull(reconciled.pendingStart)
            assertTrue(reconciled.pendingStarts.isEmpty())
            assertEquals(
                "job-v1-migrated",
                env.jobStore.findByClientJobKey(UI_TEST_NEW_HOST, "key-v1-migrate")?.jobId,
            )
            val upgraded = pendingFile.readText(Charsets.UTF_8)
            assertTrue(upgraded.contains("\"schema\":\"${PendingHostJobStartStore.SCHEMA}\""))
            assertTrue(upgraded.contains("abel-tunnel.pending-host-job-start.v2"))
            assertTrue(env.pendingStore.findAllByHost(UI_TEST_NEW_HOST).isEmpty())
            assertEquals(0, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_START })
        }
    }

    @Test
    fun `multi host switch refresh reloads pending queue for explicitly connected host`() {
        UiTestEnv(paired = false).use { env ->
            env.pairedStore.recordPairedHost(
                hostNodeId = UI_TEST_OLD_HOST,
                displayLabel = "旧主机",
                fingerprint = UI_TEST_FINGERPRINT,
                pairedAtEpochMs = 1_000L,
                capabilities = uiCapabilities(),
            )
            env.pairedStore.recordPairedHost(
                hostNodeId = UI_TEST_NEW_HOST,
                displayLabel = "新主机",
                fingerprint = UI_TEST_FINGERPRINT,
                pairedAtEpochMs = 2_000L,
                capabilities = uiCapabilities(),
            )
            env.pendingStore.save(
                PendingHostJobStart("key-new-host", UI_TEST_NEW_HOST, "新主机待恢复", UI_TEST_NOW + 1L),
            )
            env.pendingStore.save(
                PendingHostJobStart("key-old-host", UI_TEST_OLD_HOST, "旧主机待恢复", UI_TEST_NOW),
            )
            val transport = UiFakeTransport { request, _ ->
                if (request.toolId == AbelTunnelProtocol.TOOL_JOB_LIST) {
                    AbelRpcResponse.ok(request.requestId, linkedMapOf("jobs" to emptyList<Any?>()))
                } else {
                    AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val tunnel = env.newTunnel(transport, connect = false)
            val ui = env.newController(tunnel)
            assertEquals(
                listOf("key-new-host"),
                ui.state.pendingStarts.map { it.clientJobKey },
            )
            assertEquals(UI_TEST_NEW_HOST, ui.state.pendingStart?.hostNodeId)

            tunnel.connectPairedHost(UI_TEST_OLD_HOST)
            assertEquals(UI_TEST_OLD_HOST, tunnel.activeHostNodeId())
            assertTrue(ui.refreshJobs())
            val switched = awaitUiState(ui, "switched host pending reloaded") { state ->
                !state.isSyncingJobs &&
                    state.pendingStarts.map { it.clientJobKey } == listOf("key-old-host")
            }
            assertEquals(UI_TEST_OLD_HOST, switched.pendingStart?.hostNodeId)
            assertEquals(1, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_LIST })
        }
    }

}
