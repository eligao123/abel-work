package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse

import org.junit.jupiter.api.Assertions.assertNull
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

private val STREAM_TEST_HOST = "c".repeat(64)
private const val STREAM_TEST_FINGERPRINT = "2b3c4d5e"
private const val STREAM_TEST_NOW = 1_800_000_100_000L

private fun streamCapabilities(): HostCapabilities = HostCapabilities(
    version = "0.1.0-m10",
    os = "linux",
    arch = "x86_64",
    supportedTiers = AbelTunnelProtocol.SUPPORTED_TIERS.toList(),
)

private fun streamTailPayload(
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

private fun streamStatusPayload(
    jobId: String,
    clientJobKey: String,
    state: String,
    startedAtMs: Long = STREAM_TEST_NOW - 5_000L,
    updatedAtMs: Long = STREAM_TEST_NOW,
    logTruncated: Boolean = false,
): Map<String, Any?> = linkedMapOf(
    "job_id" to jobId,
    "client_job_key" to clientJobKey,
    "state" to state,
    "started_at_ms" to startedAtMs,
    "updated_at_ms" to updatedAtMs,
    "ended_at_ms" to null,
    "exit_code" to null,
    "termination_reason" to null,
    "log_bytes" to 0L,
    "log_truncated" to logTruncated,
)

private fun streamRecord(
    jobId: String,
    clientJobKey: String,
    state: AbelJobState = AbelJobState.RUNNING,
    nextOffset: Long = 0L,
): ActiveHostJobRecord = ActiveHostJobRecord(
    jobId = jobId,
    clientJobKey = clientJobKey,
    hostNodeId = STREAM_TEST_HOST,
    label = "流式任务",
    state = state,
    nextOffset = nextOffset,
    startedAtMs = STREAM_TEST_NOW - 10_000L,
    updatedAtMs = STREAM_TEST_NOW - 1_000L,
    endedAtMs = null,
    exitCode = null,
    terminationReason = null,
    logTruncated = false,
)

private class StreamFakeTransport(
    private val onCall: (AbelRpcRequest) -> AbelRpcResponse = { request ->
        AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected call")
    },
    private val onOpenStream: (AbelRpcRequest) -> AbelStreamOpenResult = { AbelStreamOpenResult.Opened(77L) },
    private val onPollStream: (Long, Long, Int) -> AbelStreamPollEvent = { _, _, _ -> AbelStreamPollEvent.Timeout },
) : AbelTunnelTransport {
    val callRequests = CopyOnWriteArrayList<AbelRpcRequest>()
    val openRequests = CopyOnWriteArrayList<AbelRpcRequest>()
    val closedHandles = CopyOnWriteArrayList<Long>()
    val pollCount = AtomicInteger(0)

    override fun connect(endpoint: AbelTunnelEndpoint) = Unit

    override fun pair(request: AbelPairRequest): AbelPairingResult =
        AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected pair request")

    override fun call(request: AbelRpcRequest): AbelRpcResponse {
        callRequests += request
        return onCall(request)
    }

    override fun cancel(requestId: String): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected control cancel", requestId)

    override fun estop(): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected control estop")

    override fun close() = Unit

    override fun openStream(request: AbelRpcRequest): AbelStreamOpenResult {
        openRequests += request
        return onOpenStream(request)
    }

    override fun pollStream(streamHandle: Long, timeoutMs: Long): AbelStreamPollEvent {
        val call = pollCount.incrementAndGet()
        return onPollStream(streamHandle, timeoutMs, call)
    }

    override fun closeStream(streamHandle: Long) {
        closedHandles += streamHandle
    }
}

private class StreamManualScheduler : HostJobPollScheduler {
    @Volatile
    var lastDelayMs: Long? = null
        private set

    private var pendingTask: (() -> Unit)? = null

    @Synchronized
    override fun schedule(delayMs: Long, task: () -> Unit): HostJobPollTask {
        lastDelayMs = delayMs
        pendingTask = task
        return object : HostJobPollTask {
            override fun cancel() {
                synchronized(this@StreamManualScheduler) {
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
        pendingTask = null
    }
}

private class StreamTestEnv(
    private val record: ActiveHostJobRecord?,
) : AutoCloseable {
    val dir: File = Files.createTempDirectory("abel-host-job-stream-").toFile()
    val pairedStore: PairedHostStore = PairedHostStore.inDirectory(dir)
    val jobStore: ActiveHostJobStore = ActiveHostJobStore.inDirectory(dir)
    val pendingStore: PendingHostJobStartStore = PendingHostJobStartStore.inDirectory(dir)
    val scheduler = StreamManualScheduler()
    val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "abel-host-job-stream-test").apply { isDaemon = true }
    }
    private val closeables = mutableListOf<AutoCloseable>()

    init {
        pairedStore.recordPairedHost(
            hostNodeId = STREAM_TEST_HOST,
            displayLabel = "书房主机",
            fingerprint = STREAM_TEST_FINGERPRINT,
            pairedAtEpochMs = STREAM_TEST_NOW,
            capabilities = streamCapabilities(),
        )
    }

    fun newController(transport: AbelTunnelTransport): AbelHostJobUiController {
        val tunnel = AbelTunnelClient(
            transport = transport,
            pairedHostStore = pairedStore,
            nowMs = { STREAM_TEST_NOW },
            delayMs = { },
            developerMode = { false },
        )
        closeables += tunnel
        tunnel.connectPairedHost(STREAM_TEST_HOST)
        if (record != null) {
            jobStore.upsert(record)
        }
        val controller = AbelHostJobUiController(
            tunnelClient = tunnel,
            pairedHostStore = pairedStore,
            jobStore = jobStore,
            pendingStartStore = pendingStore,
            nowMs = { STREAM_TEST_NOW },
            executor = executor,
            dispatch = { block -> block() },
            pollIntervalMs = 1_500L,
            pollScheduler = scheduler,
            streamTransport = transport,
        )
        closeables += controller
        return controller
    }

    override fun close() {
        closeables.reversed().forEach { closeable -> runCatching { closeable.close() } }
        executor.shutdownNow()
        dir.deleteRecursively()
    }
}

private fun awaitStreamUiState(
    ui: AbelHostJobUiController,
    description: String,
    predicate: (AbelHostJobUiState) -> Boolean,
): AbelHostJobUiState {
    ui.state.takeIf(predicate)?.let { return it }
    val latch = CountDownLatch(1)
    val match = java.util.concurrent.atomic.AtomicReference<AbelHostJobUiState?>()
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

class AbelHostJobStreamTest {
    @Test
    fun `S3-T1 streaming frames append live logs advance offset and close on terminal eof`() {
        StreamTestEnv(streamRecord("job-stream-1", "key-stream-1")).use { env ->
            val transport = StreamFakeTransport(
                onOpenStream = { AbelStreamOpenResult.Opened(77L) },
                onPollStream = { _, _, call ->
                    when (call) {
                        1 -> AbelStreamPollEvent.Frame(
                            JobTailResult.fromJsonObject(
                                streamTailPayload(
                                    jobId = "job-stream-1",
                                    state = "RUNNING",
                                    offset = 0L,
                                    nextOffset = 6L,
                                    chunk = "line1\n",
                                    eof = false,
                                ),
                            ),
                        )
                        2 -> AbelStreamPollEvent.Frame(
                            JobTailResult.fromJsonObject(
                                streamTailPayload(
                                    jobId = "job-stream-1",
                                    state = "SUCCEEDED",
                                    offset = 6L,
                                    nextOffset = 12L,
                                    chunk = "line2\n",
                                    eof = true,
                                ),
                            ),
                        )
                        else -> AbelStreamPollEvent.Timeout
                    }
                },
            )
            val ui = env.newController(transport)
            val snapshots = CopyOnWriteArrayList<String>()
            ui.addListener { state ->
                state.activeLogDrawer?.let { drawer -> snapshots += drawer.logText }
            }

            assertTrue(ui.openLogDrawer("job-stream-1"))
            val terminal = awaitStreamUiState(ui, "terminal stream drawer") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.state == AbelJobState.SUCCEEDED &&
                    drawer.logText == "line1\nline2\n" && !drawer.isLoading
            }
            assertEquals("line1\nline2\n", terminal.activeLogDrawer?.logText)
            val closeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!transport.closedHandles.contains(77L) && System.nanoTime() < closeDeadline) {
                Thread.sleep(5)
            }
            assertTrue(transport.closedHandles.contains(77L), "terminal stream must close the handle")
            assertEquals(2, transport.pollCount.get())
            assertFalse(env.scheduler.hasPending(), "streaming terminal must not schedule polling")
            assertNull(transport.callRequests.firstOrNull { it.toolId == AbelTunnelProtocol.TOOL_JOB_TAIL })
            assertTrue(snapshots.any { it == "line1\n" }, "first frame must render live: $snapshots")
            assertTrue(snapshots.any { it == "line1\nline2\n" }, "second frame must render live: $snapshots")

            val openRequest = transport.openRequests.single()
            assertEquals(AbelTunnelProtocol.TOOL_JOB_SUBSCRIBE, openRequest.toolId)
            assertEquals(EffectTier.READ_ONLY, openRequest.effectTier)
            assertEquals(1, openRequest.protocolVersion)
            assertEquals("job-stream-1", openRequest.args["job_id"])
            assertEquals(0L, (openRequest.args["offset"] as Number).toLong())
            assertEquals(16_384, (openRequest.args["max_bytes"] as Number).toInt())
            assertEquals(100L, (openRequest.args["batch_ms"] as Number).toLong())

            val ledger = env.jobStore.findByJobId("job-stream-1") ?: error("missing ledger record")
            assertEquals(12L, ledger.nextOffset)
            assertEquals(AbelJobState.SUCCEEDED, ledger.state)
        }
    }

    @Test
    fun `S3-T2 lagged event drains the gap through legacy job tail and keeps streaming`() {
        StreamTestEnv(streamRecord("job-stream-2", "key-stream-2", nextOffset = 10L)).use { env ->
            val secondPoll = CountDownLatch(1)
            val tailRequested = CountDownLatch(1)
            val transport = StreamFakeTransport(
                onCall = { request ->
                    when (request.toolId) {
                        AbelTunnelProtocol.TOOL_JOB_TAIL -> {
                            tailRequested.countDown()
                            AbelRpcResponse.ok(
                                request.requestId,
                                streamTailPayload(
                                    jobId = "job-stream-2",
                                    state = "RUNNING",
                                    offset = 10L,
                                    nextOffset = 128L,
                                    chunk = "missing-log\n",
                                    eof = false,
                                ),
                            )
                        }
                        else -> AbelRpcResponse.error(
                            request.requestId,
                            AbelTunnelErrors.INVALID_REQUEST,
                            "unexpected tool",
                        )
                    }
                },
                onOpenStream = { AbelStreamOpenResult.Opened(55L) },
                onPollStream = { _, _, call ->
                    if (call == 1) {
                        AbelStreamPollEvent.Lagged(128L)
                    } else {
                        secondPoll.countDown()
                        AbelStreamPollEvent.Timeout
                    }
                },
            )
            val ui = env.newController(transport)
            assertTrue(ui.openLogDrawer("job-stream-2"))
            assertTrue(tailRequested.await(3, TimeUnit.SECONDS), "lagged must trigger legacy job.tail")
            val repaired = awaitStreamUiState(ui, "lag repair rendered") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && drawer.logText == "missing-log\n" && !drawer.isLoading &&
                    drawer.errorMessage == null
            }
            assertEquals("missing-log\n", repaired.activeLogDrawer?.logText)
            assertTrue(secondPoll.await(3, TimeUnit.SECONDS), "stream must continue polling after lag repair")
            assertTrue(transport.closedHandles.isEmpty(), "lag repair must not close the stream")
            assertFalse(env.scheduler.hasPending(), "streaming must not fall back to polling timer")

            val tailRequests = transport.callRequests.filter { it.toolId == AbelTunnelProtocol.TOOL_JOB_TAIL }
            assertEquals(1, tailRequests.size)
            assertEquals(10L, (tailRequests.single().args["offset"] as Number).toLong())
            assertEquals(EffectTier.READ_ONLY, tailRequests.single().effectTier)
            assertEquals(128L, env.jobStore.findByJobId("job-stream-2")?.nextOffset)
            val openRequest = transport.openRequests.single()
            assertEquals(10L, (openRequest.args["offset"] as Number).toLong())

            ui.closeLogDrawer()
            assertTrue(transport.closedHandles.contains(55L))
        }
    }

    @Test
    fun `S3-T3 old host without subscribe degrades seamlessly to 1_5s tail polling`() {
        StreamTestEnv(streamRecord("job-stream-3", "key-stream-3")).use { env ->
            var tailStep = 0
            val transport = StreamFakeTransport(
                onCall = { request ->
                    when (request.toolId) {
                        AbelTunnelProtocol.TOOL_JOB_STATUS -> AbelRpcResponse.ok(
                            request.requestId,
                            streamStatusPayload(
                                jobId = "job-stream-3",
                                clientJobKey = "key-stream-3",
                                state = if (tailStep >= 2) "SUCCEEDED" else "RUNNING",
                            ),
                        )
                        AbelTunnelProtocol.TOOL_JOB_TAIL -> {
                            val offset = (request.args["offset"] as Number).toLong()
                            tailStep++
                            val payload = if (tailStep == 1) {
                                streamTailPayload(
                                    jobId = "job-stream-3",
                                    state = "RUNNING",
                                    offset = offset,
                                    nextOffset = 11L,
                                    chunk = "legacy-1\n",
                                    eof = false,
                                )
                            } else {
                                streamTailPayload(
                                    jobId = "job-stream-3",
                                    state = "SUCCEEDED",
                                    offset = offset,
                                    nextOffset = 22L,
                                    chunk = "legacy-2\n",
                                    eof = true,
                                )
                            }
                            AbelRpcResponse.ok(request.requestId, payload)
                        }
                        else -> AbelRpcResponse.error(
                            request.requestId,
                            AbelTunnelErrors.INVALID_REQUEST,
                            "unexpected tool",
                        )
                    }
                },
                onOpenStream = {
                    AbelStreamOpenResult.Failure(AbelTunnelErrors.TOOL_NOT_FOUND, "job.subscribe not found")
                },
            )
            val ui = env.newController(transport)
            assertTrue(ui.openLogDrawer("job-stream-3"))
            val first = awaitStreamUiState(ui, "legacy first tail chunk") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && !drawer.isLoading && drawer.logText.contains("legacy-1")
            }
            assertEquals("legacy-1\n", first.activeLogDrawer?.logText)
            assertTrue(env.scheduler.hasPending(), "fallback must schedule polling")
            assertEquals(1_500L, env.scheduler.lastDelayMs)
            assertEquals(1, transport.openRequests.size)
            assertEquals(1, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_TAIL })

            env.scheduler.trigger()
            val terminal = awaitStreamUiState(ui, "legacy terminal tail chunk") { state ->
                val drawer = state.activeLogDrawer
                drawer != null && !drawer.isLoading && drawer.state == AbelJobState.SUCCEEDED &&
                    drawer.logText == "legacy-1\nlegacy-2\n"
            }
            assertEquals("legacy-1\nlegacy-2\n", terminal.activeLogDrawer?.logText)
            assertFalse(env.scheduler.hasPending())
            assertEquals(2, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_TAIL })
            assertTrue(transport.closedHandles.isEmpty())
        }
    }

    @Test
    fun `S3-T4 closing the drawer releases the stream handle immediately and stops stale deliveries`() {
        StreamTestEnv(streamRecord("job-stream-4", "key-stream-4")).use { env ->
            val pollStarted = CountDownLatch(1)
            val transport = StreamFakeTransport(
                onOpenStream = { AbelStreamOpenResult.Opened(88L) },
                onPollStream = { _, _, _ ->
                    pollStarted.countDown()
                    AbelStreamPollEvent.Timeout
                },
            )
            val ui = env.newController(transport)
            val snapshots = CopyOnWriteArrayList<AbelHostJobUiState>()
            ui.addListener { state -> snapshots += state }
            assertTrue(ui.openLogDrawer("job-stream-4"))
            assertTrue(pollStarted.await(3, TimeUnit.SECONDS), "stream loop must enter polling")

            ui.closeLogDrawer()
            assertTrue(transport.closedHandles.contains(88L), "closeLogDrawer must close the stream handle immediately")
            assertNull(ui.state.activeLogDrawer)
            val eventsAfterClose = snapshots.size

            Thread.sleep(150)
            assertEquals(eventsAfterClose, snapshots.size, "no stale snapshot may be delivered after close")
            assertTrue(snapshots.drop(eventsAfterClose - 1).all { it.activeLogDrawer == null })
            assertEquals(1, transport.closedHandles.count { it == 88L })
            val pollsAfterSettle = transport.pollCount.get()
            Thread.sleep(80)
            assertEquals(pollsAfterSettle, transport.pollCount.get(), "stream loop must stop after drawer close")
        }
    }

    @Test
    fun `default bindings and transports fail closed for streaming`() {
        val bindings = object : AbelTunnelNativeBindings {
            override fun isLinked(): Boolean = false
            override fun create(stateDir: String): String = ""
            override fun clientNodeId(handle: Long): String = ""
            override fun connect(handle: Long, endpointJson: String): String = ""
            override fun pair(handle: Long, ticketJson: String, deviceLabel: String): String = ""
            override fun call(handle: Long, requestJson: String): String = ""
            override fun cancel(handle: Long, requestId: String): String = ""
            override fun estop(handle: Long): String = ""
            override fun close(handle: Long): String = ""
        }
        val openEnvelope = bindings.openStream(1L, "{}")
        val pollEnvelope = bindings.pollStream(1L, 10L)
        val closeEnvelope = bindings.closeStream(1L)
        for (raw in listOf(openEnvelope, pollEnvelope, closeEnvelope)) {
            assertTrue(raw.contains("\"ok\":false"))
            assertTrue(raw.contains("\"error_code\":\"UNSUPPORTED\""))
        }

        val transport = object : AbelTunnelTransport {
            override fun connect(endpoint: AbelTunnelEndpoint) = Unit
            override fun pair(request: AbelPairRequest): AbelPairingResult =
                AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            override fun call(request: AbelRpcRequest): AbelRpcResponse =
                AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            override fun cancel(requestId: String): AbelControlResult =
                AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected", requestId)
            override fun estop(): AbelControlResult =
                AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            override fun close() = Unit
        }
        val request = AbelRpcRequest(
            requestId = "req-default-stream",
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_JOB_SUBSCRIBE,
            args = linkedMapOf("job_id" to "job-1"),
        )
        val openResult = transport.openStream(request)
        assertTrue(openResult is AbelStreamOpenResult.Failure)
        assertEquals(ABEL_STREAM_ERR_UNSUPPORTED, (openResult as AbelStreamOpenResult.Failure).errorCode)
        val pollResult = transport.pollStream(1L, 10L)
        assertTrue(pollResult is AbelStreamPollEvent.Error)
        assertEquals(ABEL_STREAM_ERR_UNSUPPORTED, (pollResult as AbelStreamPollEvent.Error).code)
        transport.closeStream(1L)
    }

    @Test
    fun `supportsJobSubscribe checks manifest rpc descriptors`() {
        val client = AbelHostJobClient(
            tunnelClient = AbelTunnelClient(),
        )
        val manifest = AbelHostManifestSnapshot(
            schema = "abel-hostd.manifest.v1",
            schemaVersion = 1,
            hostdVersion = "0.1.0",
            hostLabel = "主机",
            os = "linux",
            arch = "x86_64",
            tools = emptyMap(),
            rpcs = listOf(
                AbelHostRpcDescriptor("job.tail", "read_only"),
                AbelHostRpcDescriptor("job.subscribe", "read_only"),
            ),
            softParams = emptyMap(),
            securityInvariants = emptyMap(),
            resolvedPaths = AbelResolvedHostPaths(),
        )
        assertTrue(client.supportsJobSubscribe(manifest))
        assertFalse(client.supportsJobSubscribe(manifest.copy(rpcs = listOf(AbelHostRpcDescriptor("job.tail", "read_only")))))
        assertFalse(client.supportsJobSubscribe(null))
    }
}
