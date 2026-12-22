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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private val CAP_HOST = "d".repeat(64)
private const val CAP_FINGERPRINT = "5e6f7a8b"
private const val CAP_NOW = 1_800_000_200_000L
private val CAP_FORBIDDEN_TERMS = listOf(
    "ALPN", "QUIC", "iroh", "JNI", "RPC", "CAS", "daemon", "node_id",
    "preview_token", "client_job_key", "cwd", "argv", "ACK", "offset", "EOF",
    "exit_code", "STREAM_RESET", "BACKEND_NOT_LINKED",
)

private fun capCapabilities(): HostCapabilities = HostCapabilities(
    version = "0.1.0-m10",
    os = "linux",
    arch = "x86_64",
    supportedTiers = AbelTunnelProtocol.SUPPORTED_TIERS.toList(),
)

private fun capSummaryPayload(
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

private fun capStatusPayload(
    jobId: String,
    clientJobKey: String,
    state: String,
    startedAtMs: Long = CAP_NOW - 2_000L,
    updatedAtMs: Long = CAP_NOW,
    logBytes: Long = 0L,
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
    "log_bytes" to logBytes,
    "log_truncated" to logTruncated,
)

private fun capTailPayload(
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

private class CapFakeTransport : AbelTunnelTransport {
    val connectedEndpoints = CopyOnWriteArrayList<AbelTunnelEndpoint>()
    val callRequests = CopyOnWriteArrayList<AbelRpcRequest>()
    private val listCallCounter = AtomicInteger(0)
    private val listWaiters = CopyOnWriteArrayList<CountDownLatch>()

    @Volatile
    var handler: (AbelRpcRequest) -> AbelRpcResponse = { request ->
        AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected call")
    }

    val listCallCount: Int get() = listCallCounter.get()

    override fun connect(endpoint: AbelTunnelEndpoint) {
        connectedEndpoints += endpoint
    }

    override fun pair(request: AbelPairRequest): AbelPairingResult =
        AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected pair request")

    override fun call(request: AbelRpcRequest): AbelRpcResponse {
        callRequests += request
        if (request.toolId == AbelTunnelProtocol.TOOL_JOB_LIST) {
            listCallCounter.incrementAndGet()
            listWaiters.forEach { it.countDown() }
        }
        return handler(request)
    }

    fun awaitListCallsAtLeast(target: Int, timeoutMs: Long = 5_000L): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (true) {
            if (listCallCounter.get() >= target) return true
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return false
            val latch = CountDownLatch(1)
            listWaiters += latch
            try {
                if (listCallCounter.get() >= target) return true
                latch.await(remaining, TimeUnit.NANOSECONDS)
            } finally {
                listWaiters.remove(latch)
            }
        }
    }

    override fun cancel(requestId: String): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected control cancel", requestId)

    override fun estop(): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected control estop")

    override fun close() = Unit
}

private class CapManualScheduler : HostJobPollScheduler {
    private val active = LinkedHashMap<Long, () -> Unit>()
    private val delays = CopyOnWriteArrayList<Long>()
    private var sequence = 0L

    @Volatile
    var shutdown: Boolean = false
        private set

    val scheduledDelays: List<Long> get() = delays.toList()

    @Synchronized
    override fun schedule(delayMs: Long, task: () -> Unit): HostJobPollTask {
        val id = ++sequence
        delays += delayMs
        active[id] = task
        return object : HostJobPollTask {
            override fun cancel() {
                synchronized(this@CapManualScheduler) {
                    active.remove(id)
                }
            }
        }
    }

    @Synchronized
    fun activeCount(): Int = active.size

    fun triggerNext(): Boolean {
        val task = synchronized(this) {
            val first = active.entries.firstOrNull() ?: return false
            active.remove(first.key)
            first.value
        }
        task()
        return true
    }

    @Synchronized
    override fun shutdown() {
        active.clear()
        shutdown = true
    }
}

private class CapTestEnv(paired: Boolean = true) : AutoCloseable {
    val dir: File = Files.createTempDirectory("abel-capsule-").toFile()
    val pairedStore: PairedHostStore = PairedHostStore.inDirectory(dir)
    val jobStore: ActiveHostJobStore = ActiveHostJobStore.inDirectory(dir)
    val pendingStore: PendingHostJobStartStore = PendingHostJobStartStore.inDirectory(dir)
    val transport = CapFakeTransport()
    val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "abel-capsule-test").apply { isDaemon = true }
    }
    val now = AtomicLong(CAP_NOW)
    val tunnel: AbelTunnelClient
    private val closeables = mutableListOf<AutoCloseable>()

    init {
        if (paired) {
            pairedStore.recordPairedHost(
                hostNodeId = CAP_HOST,
                displayLabel = "书房主机",
                fingerprint = CAP_FINGERPRINT,
                pairedAtEpochMs = CAP_NOW,
                capabilities = capCapabilities(),
            )
        }
        tunnel = AbelTunnelClient(
            transport = transport,
            pairedHostStore = pairedStore,
            nowMs = { now.get() },
            delayMs = {},
            developerMode = { false },
        )
        if (paired) tunnel.connectPairedHost(CAP_HOST)
    }

    fun createUi(
        pollScheduler: HostJobPollScheduler = CapManualScheduler(),
    ): AbelHostJobUiController {
        val ui = AbelHostJobUiController(
            tunnelClient = tunnel,
            pairedHostStore = pairedStore,
            jobStore = jobStore,
            pendingStartStore = pendingStore,
            nowMs = { now.get() },
            executor = executor,
            dispatch = { block -> block() },
            pollIntervalMs = 1_500L,
            pollScheduler = pollScheduler,
        )
        closeables += ui
        return ui
    }

    fun createCapsule(
        ui: AbelHostJobUiController,
        scheduler: HostJobPollScheduler,
        heartbeatIntervalMs: Long = ABEL_HOST_JOB_CAPSULE_HEARTBEAT_MS,
    ): AbelHostJobCapsuleController {
        val capsule = AbelHostJobCapsuleController(
            pairedHostStore = pairedStore,
            uiController = ui,
            dispatch = { block -> block() },
            heartbeatIntervalMs = heartbeatIntervalMs,
            heartbeatScheduler = scheduler,
        )
        closeables += capsule
        return capsule
    }

    fun activeRecord(
        jobId: String,
        clientJobKey: String,
        label: String,
        startedAtMs: Long = CAP_NOW - 2_000L,
        updatedAtMs: Long = CAP_NOW - 1_000L,
    ): ActiveHostJobRecord = ActiveHostJobRecord(
        jobId = jobId,
        clientJobKey = clientJobKey,
        hostNodeId = CAP_HOST,
        label = label,
        state = AbelJobState.RUNNING,
        nextOffset = 0L,
        startedAtMs = startedAtMs,
        updatedAtMs = updatedAtMs,
    )

    override fun close() {
        closeables.reversed().forEach { closeable -> runCatching { closeable.close() } }
        runCatching { tunnel.close() }
        executor.shutdownNow()
        dir.deleteRecursively()
    }
}

private fun capAwaitCapsule(
    capsule: AbelHostJobCapsuleController,
    description: String,
    predicate: (AbelHostJobCapsuleState) -> Boolean,
): AbelHostJobCapsuleState {
    capsule.state.takeIf(predicate)?.let { return it }
    val latch = CountDownLatch(1)
    val match = AtomicReference<AbelHostJobCapsuleState?>()
    val listener: (AbelHostJobCapsuleState) -> Unit = { snapshot ->
        if (predicate(snapshot)) {
            match.set(snapshot)
            latch.countDown()
        }
    }
    capsule.addListener(listener)
    try {
        capsule.state.takeIf(predicate)?.let { return it }
        assertTrue(latch.await(5, TimeUnit.SECONDS), "timed out waiting for $description; state=${capsule.state}")
        return match.get() ?: capsule.state
    } finally {
        capsule.removeListener(listener)
    }
}

private fun capAwaitUiState(
    ui: AbelHostJobUiController,
    description: String,
    predicate: (AbelHostJobUiState) -> Boolean,
): AbelHostJobUiState {
    ui.state.takeIf(predicate)?.let { return it }
    val latch = CountDownLatch(1)
    val match = AtomicReference<AbelHostJobUiState?>()
    val listener: (AbelHostJobUiState) -> Unit = { snapshot ->
        if (predicate(snapshot)) {
            match.set(snapshot)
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

private fun assertCapNoForbiddenTerms(text: String, label: String) {
    for (term in CAP_FORBIDDEN_TERMS) {
        assertFalse(text.contains(term, ignoreCase = true), "$label leaked $term: $text")
    }
}

class AbelHostJobCapsuleControllerTest {
    @Test
    fun `capsule follows strict four state priority and tracks unread terminal reminders`() {
        CapTestEnv().use { env ->
            val now = CAP_NOW
            env.pendingStore.save(
                PendingHostJobStart(
                    clientJobKey = "key-pending-cap",
                    hostNodeId = CAP_HOST,
                    label = "待确认任务",
                    submittedAtMs = now,
                ),
            )
            env.jobStore.upsert(env.activeRecord("job-run-1", "key-run-1", "编译依赖", now - 5_000L, now - 4_000L))
            env.jobStore.upsert(
                ActiveHostJobRecord(
                    jobId = "job-old",
                    clientJobKey = "key-old",
                    hostNodeId = CAP_HOST,
                    label = "旧任务",
                    state = AbelJobState.SUCCEEDED,
                    nextOffset = 0L,
                    startedAtMs = now - 20_000L,
                    updatedAtMs = now - 19_000L,
                    endedAtMs = now - 19_500L,
                    exitCode = 0,
                ),
            )
            val remoteJobs = AtomicReference<List<Map<String, Any?>>>(
                listOf(
                    capSummaryPayload(
                        jobId = "job-run-1",
                        clientJobKey = "key-run-1",
                        state = "RUNNING",
                        label = "编译依赖",
                        startedAtMs = now - 5_000L,
                        updatedAtMs = now - 3_000L,
                    ),
                    capSummaryPayload(
                        jobId = "job-old",
                        clientJobKey = "key-old",
                        state = "SUCCEEDED",
                        label = "旧任务",
                        startedAtMs = now - 20_000L,
                        updatedAtMs = now - 19_000L,
                        endedAtMs = now - 19_500L,
                        exitCode = 0,
                    ),
                ),
            )
            env.transport.handler = { request ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_LIST -> AbelRpcResponse.ok(
                        request.requestId,
                        linkedMapOf("jobs" to remoteJobs.get()),
                    )
                    else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val ui = env.createUi()
            val heartbeatScheduler = CapManualScheduler()
            val capsule = env.createCapsule(ui, heartbeatScheduler)

            assertEquals(HostJobCapsuleMode.PENDING_START, capsule.state.mode)
            assertEquals("有待确认的电脑任务 · 点此检查", capsule.state.text)
            assertEquals(1, capsule.state.activeCount)
            assertNull(capsule.state.primaryJobId)
            assertNull(capsule.state.unreadTerminalJobId)
            assertFalse(capsule.state.canDismiss)
            assertCapNoForbiddenTerms(capsule.state.text, "pending capsule")

            ui.dismissPendingStart()
            assertEquals(HostJobCapsuleMode.RUNNING, capsule.state.mode)
            assertEquals("电脑运行中 · 编译依赖", capsule.state.text)
            assertEquals(1, capsule.state.activeCount)
            assertEquals("job-run-1", capsule.state.primaryJobId)
            assertNull(capsule.state.unreadTerminalJobId)
            assertFalse(capsule.state.canDismiss)
            assertCapNoForbiddenTerms(capsule.state.text, "single running capsule")

            remoteJobs.set(
                listOf(
                    capSummaryPayload(
                        jobId = "job-run-1",
                        clientJobKey = "key-run-1",
                        state = "RUNNING",
                        label = "编译依赖",
                        startedAtMs = now - 5_000L,
                        updatedAtMs = now - 2_000L,
                    ),
                    capSummaryPayload(
                        jobId = "job-run-2",
                        clientJobKey = "key-run-2",
                        state = "RUNNING",
                        label = "全量单测",
                        startedAtMs = now - 1_000L,
                        updatedAtMs = now - 1_500L,
                    ),
                    capSummaryPayload(
                        jobId = "job-old",
                        clientJobKey = "key-old",
                        state = "SUCCEEDED",
                        label = "旧任务",
                        startedAtMs = now - 20_000L,
                        updatedAtMs = now - 19_000L,
                        endedAtMs = now - 19_500L,
                        exitCode = 0,
                    ),
                ),
            )
            assertTrue(ui.refreshJobs())
            val runningMulti = capAwaitCapsule(capsule, "two running jobs") { state ->
                state.mode == HostJobCapsuleMode.RUNNING && state.activeCount == 2
            }
            assertEquals("电脑运行中 · 2 项任务", runningMulti.text)
            assertEquals(2, runningMulti.activeCount)
            assertTrue(runningMulti.primaryJobId == "job-run-1" || runningMulti.primaryJobId == "job-run-2")
            assertNull(runningMulti.unreadTerminalJobId)
            assertFalse(runningMulti.canDismiss)
            assertCapNoForbiddenTerms(runningMulti.text, "multi running capsule")

            remoteJobs.set(
                listOf(
                    capSummaryPayload(
                        jobId = "job-run-1",
                        clientJobKey = "key-run-1",
                        state = "SUCCEEDED",
                        label = "编译依赖",
                        startedAtMs = now - 5_000L,
                        updatedAtMs = now + 1_000L,
                        endedAtMs = now + 1_000L,
                        exitCode = 0,
                    ),
                    capSummaryPayload(
                        jobId = "job-run-2",
                        clientJobKey = "key-run-2",
                        state = "RUNNING",
                        label = "全量单测",
                        startedAtMs = now - 1_000L,
                        updatedAtMs = now + 500L,
                    ),
                ),
            )
            assertTrue(ui.refreshJobs())
            val oneRemaining = capAwaitCapsule(capsule, "one running job remains") { state ->
                state.mode == HostJobCapsuleMode.RUNNING && state.activeCount == 1
            }
            assertEquals("电脑运行中 · 全量单测", oneRemaining.text)
            assertEquals("job-run-2", oneRemaining.primaryJobId)
            assertNull(oneRemaining.unreadTerminalJobId)

            remoteJobs.set(
                listOf(
                    capSummaryPayload(
                        jobId = "job-run-1",
                        clientJobKey = "key-run-1",
                        state = "SUCCEEDED",
                        label = "编译依赖",
                        startedAtMs = now - 5_000L,
                        updatedAtMs = now + 1_000L,
                        endedAtMs = now + 1_000L,
                        exitCode = 0,
                    ),
                    capSummaryPayload(
                        jobId = "job-run-2",
                        clientJobKey = "key-run-2",
                        state = "FAILED",
                        label = "全量单测",
                        startedAtMs = now - 1_000L,
                        updatedAtMs = now + 2_000L,
                        endedAtMs = now + 2_000L,
                        exitCode = 2,
                        terminationReason = "exit",
                    ),
                ),
            )
            assertTrue(ui.refreshJobs())
            val failedReminder = capAwaitCapsule(capsule, "failed terminal reminder") { state ->
                state.mode == HostJobCapsuleMode.RECENT_TERMINAL
            }
            assertEquals("电脑任务未完成 · 查看", failedReminder.text)
            assertEquals(0, failedReminder.activeCount)
            assertEquals("job-run-2", failedReminder.primaryJobId)
            assertEquals("job-run-2", failedReminder.unreadTerminalJobId)
            assertTrue(failedReminder.canDismiss)
            assertCapNoForbiddenTerms(failedReminder.text, "failed terminal capsule")

            capsule.markTerminalRead("job-run-2")
            assertEquals(HostJobCapsuleMode.RECENT_TERMINAL, capsule.state.mode)
            assertEquals("电脑任务已完成 · 查看", capsule.state.text)
            assertEquals("job-run-1", capsule.state.primaryJobId)
            assertEquals("job-run-1", capsule.state.unreadTerminalJobId)
            assertTrue(capsule.state.canDismiss)

            capsule.dismissTerminalReminder()
            assertEquals(HostJobCapsuleMode.HIDDEN, capsule.state.mode)
            assertEquals("", capsule.state.text)
            assertEquals(0, capsule.state.activeCount)
            assertNull(capsule.state.primaryJobId)
            assertNull(capsule.state.unreadTerminalJobId)
            assertFalse(capsule.state.canDismiss)

            remoteJobs.set(
                remoteJobs.get() + capSummaryPayload(
                    jobId = "job-run-3",
                    clientJobKey = "key-run-3",
                    state = "RUNNING",
                    label = "导出离线构建包",
                    startedAtMs = now + 3_000L,
                    updatedAtMs = now + 3_000L,
                ),
            )
            assertTrue(ui.refreshJobs())
            capAwaitCapsule(capsule, "third job running") { state ->
                state.mode == HostJobCapsuleMode.RUNNING && state.primaryJobId == "job-run-3"
            }
            remoteJobs.set(
                remoteJobs.get().map { job ->
                    if (job["job_id"] == "job-run-3") {
                        capSummaryPayload(
                            jobId = "job-run-3",
                            clientJobKey = "key-run-3",
                            state = "SUCCEEDED",
                            label = "导出离线构建包",
                            startedAtMs = now + 3_000L,
                            updatedAtMs = now + 4_000L,
                            endedAtMs = now + 4_000L,
                            exitCode = 0,
                        )
                    } else {
                        job
                    }
                },
            )
            assertTrue(ui.refreshJobs())
            val thirdReminder = capAwaitCapsule(capsule, "third job reminder") { state ->
                state.mode == HostJobCapsuleMode.RECENT_TERMINAL && state.unreadTerminalJobId == "job-run-3"
            }
            assertEquals("电脑任务已完成 · 查看", thirdReminder.text)
            env.pairedStore.revoke(CAP_HOST)
            capsule.onHostUnpaired()
            assertEquals(HostJobCapsuleMode.HIDDEN, capsule.state.mode)
            assertEquals("", capsule.state.text)
            assertEquals(0, capsule.state.activeCount)
            assertNull(capsule.state.primaryJobId)
            assertNull(capsule.state.unreadTerminalJobId)
            assertFalse(capsule.state.canDismiss)
        }
    }

    @Test
    fun `capsule heartbeat runs on foreground yields to log drawer and stops when idle or background`() {
        CapTestEnv().use { env ->
            val now = CAP_NOW
            env.jobStore.upsert(env.activeRecord("job-hb-1", "key-hb-1", "后台构建", now - 2_000L, now - 1_000L))
            val remoteState = AtomicReference("RUNNING")
            val remoteUpdatedAt = AtomicLong(now + 1_000L)
            val secondJobState = AtomicReference<String?>(null)
            env.transport.handler = { request ->
                val currentState = remoteState.get()
                val currentUpdatedAt = remoteUpdatedAt.get()
                val second = secondJobState.get()
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_LIST -> {
                        val jobs = buildList {
                            add(
                                capSummaryPayload(
                                    jobId = "job-hb-1",
                                    clientJobKey = "key-hb-1",
                                    state = currentState,
                                    label = "后台构建",
                                    startedAtMs = now - 2_000L,
                                    updatedAtMs = currentUpdatedAt,
                                    endedAtMs = if (currentState == "RUNNING") null else currentUpdatedAt,
                                    exitCode = if (currentState == "SUCCEEDED") 0 else null,
                                ),
                            )
                            if (second != null) {
                                add(
                                    capSummaryPayload(
                                        jobId = "job-hb-2",
                                        clientJobKey = "key-hb-2",
                                        state = second,
                                        label = "第二项任务",
                                        startedAtMs = now + 5_000L,
                                        updatedAtMs = now + 6_000L,
                                    ),
                                )
                            }
                        }
                        AbelRpcResponse.ok(request.requestId, linkedMapOf("jobs" to jobs))
                    }
                    AbelTunnelProtocol.TOOL_JOB_STATUS -> AbelRpcResponse.ok(
                        request.requestId,
                        capStatusPayload(
                            jobId = request.args["job_id"] as String,
                            clientJobKey = if (request.args["job_id"] == "job-hb-1") "key-hb-1" else "key-hb-2",
                            state = currentState,
                        ),
                    )
                    AbelTunnelProtocol.TOOL_JOB_TAIL -> {
                        val offset = (request.args["offset"] as Number).toLong()
                        AbelRpcResponse.ok(
                            request.requestId,
                            capTailPayload(
                                jobId = request.args["job_id"] as String,
                                state = currentState,
                                offset = offset,
                                nextOffset = offset,
                                chunk = "",
                                eof = true,
                            ),
                        )
                    }
                    else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val uiScheduler = CapManualScheduler()
            val ui = env.createUi(uiScheduler)
            val heartbeatScheduler = CapManualScheduler()
            val capsule = env.createCapsule(ui, heartbeatScheduler)

            assertEquals(HostJobCapsuleMode.RUNNING, capsule.state.mode)
            assertTrue(heartbeatScheduler.scheduledDelays.isEmpty())
            assertEquals(0, heartbeatScheduler.activeCount())

            capsule.onAppForegrounded()
            assertTrue(env.transport.awaitListCallsAtLeast(1))
            capAwaitUiState(ui, "active job refreshed") { state ->
                !state.isSyncingJobs && state.jobs.any { it.jobId == "job-hb-1" && !it.isTerminal }
            }
            assertEquals(1, env.transport.listCallCount)
            assertEquals(listOf(15_000L), heartbeatScheduler.scheduledDelays)
            assertEquals(1, heartbeatScheduler.activeCount())

            assertTrue(ui.openLogDrawer("job-hb-1"))
            capAwaitUiState(ui, "active log drawer settled") { state ->
                state.activeLogDrawer?.jobId == "job-hb-1" && state.activeLogDrawer?.isLoading == false
            }
            val listCallsBeforeDrawerTick = env.transport.listCallCount
            assertTrue(heartbeatScheduler.triggerNext())
            assertEquals(listCallsBeforeDrawerTick, env.transport.listCallCount)
            assertEquals(1, heartbeatScheduler.activeCount())
            assertEquals(listOf(15_000L, 15_000L), heartbeatScheduler.scheduledDelays)
            assertTrue(capsule.state.mode == HostJobCapsuleMode.RUNNING)

            ui.closeLogDrawer()
            assertTrue(heartbeatScheduler.triggerNext())
            assertTrue(env.transport.awaitListCallsAtLeast(listCallsBeforeDrawerTick + 1))
            capAwaitUiState(ui, "heartbeat refresh settled") { !it.isSyncingJobs }
            assertEquals(1, heartbeatScheduler.activeCount())

            remoteState.set("SUCCEEDED")
            remoteUpdatedAt.set(now + 5_000L)
            val listCallsBeforeTerminal = env.transport.listCallCount
            assertTrue(heartbeatScheduler.triggerNext())
            assertTrue(env.transport.awaitListCallsAtLeast(listCallsBeforeTerminal + 1))
            capAwaitUiState(ui, "job terminal settled") { state ->
                !state.isSyncingJobs && state.jobs.firstOrNull { it.jobId == "job-hb-1" }?.isTerminal == true
            }
            val terminalCapsule = capAwaitCapsule(capsule, "terminal reminder") { state ->
                state.mode == HostJobCapsuleMode.RECENT_TERMINAL
            }
            assertEquals("电脑任务已完成 · 查看", terminalCapsule.text)
            assertEquals(0, heartbeatScheduler.activeCount())

            secondJobState.set("RUNNING")
            assertTrue(ui.refreshJobs())
            capAwaitUiState(ui, "second active job visible") { state ->
                state.jobs.any { it.jobId == "job-hb-2" && !it.isTerminal }
            }
            capAwaitCapsule(capsule, "second running capsule") { state ->
                state.mode == HostJobCapsuleMode.RUNNING && state.activeCount == 1
            }
            assertEquals(1, heartbeatScheduler.activeCount())
            capsule.onAppBackgrounded()
            assertEquals(0, heartbeatScheduler.activeCount())

            val listCallsBeforeForeground = env.transport.listCallCount
            capsule.onAppForegrounded()
            assertTrue(env.transport.awaitListCallsAtLeast(listCallsBeforeForeground + 1))
            assertEquals(1, heartbeatScheduler.activeCount())
            capsule.close()
            assertEquals(0, heartbeatScheduler.activeCount())
            assertTrue(heartbeatScheduler.shutdown)
            assertEquals(HostJobCapsuleMode.HIDDEN, capsule.state.mode)
        }
    }

    @Test
    fun `work tunnel controller exposes shared coordinators and cleans them on revoke and close`() {
        val dir = Files.createTempDirectory("abel-work-ctl-").toFile()
        val pairedStore = PairedHostStore.inDirectory(dir)
        pairedStore.recordPairedHost(
            hostNodeId = CAP_HOST,
            displayLabel = "书房主机",
            fingerprint = CAP_FINGERPRINT,
            pairedAtEpochMs = CAP_NOW,
            capabilities = capCapabilities(),
        )
        val transport = CapFakeTransport()
        transport.handler = { request ->
            when (request.toolId) {
                AbelTunnelProtocol.TOOL_JOB_PREVIEW -> AbelRpcResponse.ok(
                    request.requestId,
                    linkedMapOf(
                        "preview_token" to "pv-secret-ctl",
                        "args_sha256" to "a".repeat(64),
                        "cwd" to "/home/user/work",
                        "max_runtime_sec" to 60L,
                        "expires_at_ms" to CAP_NOW + 120_000L,
                    ),
                )
                else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            }
        }
        val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "abel-work-ctl-test").apply { isDaemon = true }
        }
        val scheduler = CapManualScheduler()
        val controller = AbelWorkTunnelController(
            pairedHostStore = pairedStore,
            transport = transport,
            nowMs = { CAP_NOW },
            executor = executor,
            dispatch = { block -> block() },
            nativeBackendProbe = { false },
            activeJobStore = ActiveHostJobStore.inDirectory(dir),
            pendingJobStore = PendingHostJobStartStore.inDirectory(dir),
            hostJobCapsuleScheduler = scheduler,
        )
        try {
            assertEquals(HostJobCapsuleMode.HIDDEN, controller.hostJobCapsuleController.state.mode)
            val card = controller.chatHostJobCoordinator.prepareProposal(
                label = "控制器联动检查",
                argv = listOf("cargo", "test"),
                cwd = "/home/user/work",
            )
            assertEquals(HostJobApprovalStatus.PENDING, card.status)
            assertEquals(
                1,
                transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_PREVIEW },
            )

            val revokedLatch = CountDownLatch(1)
            controller.addListener { state ->
                if (state.lastStatusMessage.startsWith("已解除配对")) revokedLatch.countDown()
            }
            assertTrue(controller.revokeHost(CAP_HOST))
            assertTrue(revokedLatch.await(5, TimeUnit.SECONDS))
            assertNull(controller.chatHostJobCoordinator.cardState(card.proposalId))
            assertEquals(
                HostJobApprovalStatus.FAILED,
                controller.chatHostJobCoordinator.confirmProposal(card.proposalId, highRiskVerified = true).status,
            )
            assertEquals(0, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_START })
            assertEquals(HostJobCapsuleMode.HIDDEN, controller.hostJobCapsuleController.state.mode)

            controller.close()
            assertTrue(scheduler.shutdown)
            assertEquals(0, scheduler.activeCount())
        } finally {
            runCatching { controller.close() }
            executor.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `capsule copy contains no internal jargon`() {
        val texts = listOf(
            "有待确认的电脑任务 · 点此检查",
            "电脑运行中 · 后台构建",
            "电脑运行中 · 2 项任务",
            "电脑任务已完成 · 查看",
            "电脑任务未完成 · 查看",
            "",
        )
        for (text in texts) {
            assertCapNoForbiddenTerms(text, "capsule copy")
        }
        assertTrue(ABEL_HOST_JOB_CAPSULE_HEARTBEAT_MS == 15_000L)
    }
    @Test
    fun `capsule exposes queued pending count with stable mode`() {
        CapTestEnv().use { env ->
            env.pendingStore.save(
                PendingHostJobStart(
                    clientJobKey = "key-queue-1",
                    hostNodeId = CAP_HOST,
                    label = "待确认一",
                    submittedAtMs = CAP_NOW,
                ),
            )
            env.pendingStore.save(
                PendingHostJobStart(
                    clientJobKey = "key-queue-2",
                    hostNodeId = CAP_HOST,
                    label = "待确认二",
                    submittedAtMs = CAP_NOW + 1L,
                ),
            )
            env.transport.handler = { request ->
                if (request.toolId == AbelTunnelProtocol.TOOL_JOB_LIST) {
                    AbelRpcResponse.ok(request.requestId, linkedMapOf("jobs" to emptyList<Any>()))
                } else {
                    AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
                }
            }
            val ui = env.createUi()
            val capsule = env.createCapsule(ui, CapManualScheduler())
            assertEquals(HostJobCapsuleMode.PENDING_START, capsule.state.mode)
            assertEquals(2, capsule.state.pendingCount)
            ui.dismissPendingStart("key-queue-1")
            assertEquals(HostJobCapsuleMode.PENDING_START, capsule.state.mode)
            assertEquals(1, capsule.state.pendingCount)
            ui.dismissPendingStart("key-queue-2")
            assertEquals(0, capsule.state.pendingCount)
            assertEquals(HostJobCapsuleMode.HIDDEN, capsule.state.mode)
        }
    }

}
