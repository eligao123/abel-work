package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

private val JOB_TEST_HOST = "a".repeat(64)
private val JOB_TEST_CLIENT = "b".repeat(64)
private const val JOB_TEST_FINGERPRINT = "1a2b3c4d"
private const val JOB_TEST_NOW_MS = 1_800_000_000_000L

private fun jobCapabilities(): HostCapabilities = HostCapabilities(
    version = "0.1.0-m10",
    os = "linux",
    arch = "x86_64",
    supportedTiers = AbelTunnelProtocol.SUPPORTED_TIERS.toList(),
)

private fun withJobTempDir(block: (File) -> Unit) {
    val dir = Files.createTempDirectory("abel-host-job-client-").toFile()
    try {
        block(dir)
    } finally {
        dir.deleteRecursively()
    }
}

private fun prepareJobClient(
    transport: AbelTunnelTransport,
    pairedHostStore: PairedHostStore = PairedHostStore(),
    delays: MutableList<Long> = mutableListOf(),
    nowMs: () -> Long = { JOB_TEST_NOW_MS },
    connect: Boolean = true,
): AbelTunnelClient {
    pairedHostStore.recordPairedHost(
        hostNodeId = JOB_TEST_HOST,
        displayLabel = "书房主机",
        fingerprint = JOB_TEST_FINGERPRINT,
        pairedAtEpochMs = JOB_TEST_NOW_MS,
        capabilities = jobCapabilities(),
    )
    val client = AbelTunnelClient(
        transport = transport,
        pairedHostStore = pairedHostStore,
        nowMs = nowMs,
        delayMs = { delays += it },
        developerMode = { false },
    )
    if (connect) client.connectPairedHost(JOB_TEST_HOST)
    return client
}

private fun previewPayload(
    token: String = "preview-secret-token-1",
    argsSha256: String = "a".repeat(64),
    cwd: String = "/home/user/work",
    maxRuntimeSec: Long = 60L,
    expiresAtMs: Long = JOB_TEST_NOW_MS + 120_000L,
): Map<String, Any?> = linkedMapOf(
    "preview_token" to token,
    "args_sha256" to argsSha256,
    "cwd" to cwd,
    "max_runtime_sec" to maxRuntimeSec,
    "expires_at_ms" to expiresAtMs,
)

private fun startPayload(
    jobId: String = "job-1",
    clientJobKey: String = "job-key-1",
    state: String = "RUNNING",
    startedAtMs: Long = JOB_TEST_NOW_MS,
    maxRuntimeSec: Long = 60L,
): Map<String, Any?> = linkedMapOf(
    "job_id" to jobId,
    "client_job_key" to clientJobKey,
    "state" to state,
    "started_at_ms" to startedAtMs,
    "max_runtime_sec" to maxRuntimeSec,
)

private fun statusPayload(
    jobId: String = "job-1",
    clientJobKey: String = "job-key-1",
    state: String = "RUNNING",
    startedAtMs: Long = JOB_TEST_NOW_MS,
    updatedAtMs: Long = JOB_TEST_NOW_MS + 1_000L,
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

private fun tailPayload(
    jobId: String = "job-1",
    state: String = "RUNNING",
    offset: Long,
    nextOffset: Long,
    chunk: String,
    eof: Boolean = false,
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

private fun cancelPayload(
    jobId: String = "job-1",
    state: String = "CANCELED",
    alreadyTerminal: Boolean = false,
    endedAtMs: Long? = JOB_TEST_NOW_MS + 1_000L,
): Map<String, Any?> = linkedMapOf(
    "job_id" to jobId,
    "state" to state,
    "already_terminal" to alreadyTerminal,
    "ended_at_ms" to endedAtMs,
)

private class FakeJobTransport(
    private val onCall: (AbelRpcRequest, Int) -> AbelRpcResponse = { request, _ ->
        AbelRpcResponse.ok(request.requestId, linkedMapOf("pong" to true))
    },
) : AbelTunnelTransport {
    val connectedEndpoints = mutableListOf<AbelTunnelEndpoint>()
    val callRequests = mutableListOf<AbelRpcRequest>()
    private var callCounter = 0

    override fun connect(endpoint: AbelTunnelEndpoint) {
        connectedEndpoints += endpoint
    }

    override fun pair(request: AbelPairRequest): AbelPairingResult =
        AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected pair request")

    override fun call(request: AbelRpcRequest): AbelRpcResponse {
        callRequests += request
        callCounter++
        return onCall(request, callCounter)
    }

    override fun cancel(requestId: String): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected control cancel", requestId)

    override fun estop(): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected control estop")

    override fun close() = Unit
}

class AbelHostJobClientTest {
    @Test
    fun `job protocol constants states and friendly errors align with hostd`() {
        assertEquals("job.preview", AbelTunnelProtocol.TOOL_JOB_PREVIEW)
        assertEquals("job.start", AbelTunnelProtocol.TOOL_JOB_START)
        assertEquals("job.status", AbelTunnelProtocol.TOOL_JOB_STATUS)
        assertEquals("job.tail", AbelTunnelProtocol.TOOL_JOB_TAIL)
        assertEquals("job.cancel", AbelTunnelProtocol.TOOL_JOB_CANCEL)
        assertEquals("job.list", AbelTunnelProtocol.TOOL_JOB_LIST)

        val jobErrors = listOf(
            AbelTunnelErrors.JOB_NOT_FOUND to "JOB_NOT_FOUND",
            AbelTunnelErrors.JOB_LIMIT_EXCEEDED to "JOB_LIMIT_EXCEEDED",
            AbelTunnelErrors.JOB_CWD_DENIED to "JOB_CWD_DENIED",
            AbelTunnelErrors.PREVIEW_MISMATCH to "PREVIEW_MISMATCH",
            AbelTunnelErrors.JOB_DUPLICATE_CLIENT_KEY to "JOB_DUPLICATE_CLIENT_KEY",
            AbelTunnelErrors.JOB_SPAWN_FAILED to "JOB_SPAWN_FAILED",
            AbelTunnelErrors.JOB_INTERNAL_ERROR to "JOB_INTERNAL_ERROR",
        )
        val forbiddenTerms = listOf(
            "ALPN", "QUIC", "iroh", "JNI", "RPC", "CAS", "daemon",
            "node_id", "nodeid", "preview_token", "client_job_key", "cwd", "argv",
        )
        for ((actual, expected) in jobErrors) {
            assertEquals(expected, actual)
            assertTrue(actual in AbelTunnelErrors.PROTOCOL_ERROR_CODES, actual)
            assertTrue(actual in AbelTunnelErrors.ALL_ERROR_CODES, actual)
            assertEquals(actual, AbelTunnelErrorPolicy.sanitizeErrorCode("  $actual  "))
            val response = AbelRpcResponse.parse(
                AbelRpcResponse.error("req-err", actual, "host diagnostic").toJson(),
            )
            assertFalse(response.ok)
            assertEquals(actual, response.errorCode)
            val friendly = AbelTunnelErrorPolicy.describe(response.errorCode!!, developerMode = false)
            assertTrue(friendly.any { it in '\u4e00'..'\u9fff' }, actual)
            assertFalse(friendly.contains(actual), actual)
            for (term in forbiddenTerms) {
                assertFalse(friendly.contains(term, ignoreCase = true), "$actual leaked $term: $friendly")
            }
            val copyMessage = AbelWorkTunnelCopy.errorMessage(actual, developerMode = false)
            assertEquals(friendly, copyMessage)
            assertFalse(copyMessage.contains(actual), actual)
        }
        assertEquals(20, AbelTunnelErrors.PROTOCOL_ERROR_CODES.size)
        assertEquals(5, AbelTunnelErrors.LOCAL_TRANSPORT_ERROR_CODES.size)
        assertEquals(25, AbelTunnelErrors.ALL_ERROR_CODES.toSet().size)

        assertEquals(
            listOf(
                "STARTING",
                "RUNNING",
                "CANCELING",
                "SUCCEEDED",
                "FAILED",
                "CANCELED",
                "TIMED_OUT",
                "KILLED_BY_ESTOP",
                "HOSTD_RESTARTED",
            ),
            AbelJobState.entries.map { it.wire },
        )
        for (state in listOf(AbelJobState.STARTING, AbelJobState.RUNNING, AbelJobState.CANCELING)) {
            assertFalse(state.isTerminal, state.wire)
        }
        for (state in listOf(
            AbelJobState.SUCCEEDED,
            AbelJobState.FAILED,
            AbelJobState.CANCELED,
            AbelJobState.TIMED_OUT,
            AbelJobState.KILLED_BY_ESTOP,
            AbelJobState.HOSTD_RESTARTED,
        )) {
            assertTrue(state.isTerminal, state.wire)
        }
    }

    @Test
    fun `job models parse and serialize hostd fields without leaking secrets`() {
        val preview = JobPreviewResult.fromJsonObject(previewPayload(token = "preview-secret-value"))
        assertEquals("preview-secret-value", preview.previewToken)
        assertEquals(60L, preview.maxRuntimeSec)
        assertFalse(preview.toString().contains("preview-secret-value"))
        val previewFields = StrictJsonCodec().parseObject(preview.toJson())
        assertEquals(
            setOf("preview_token", "args_sha256", "cwd", "max_runtime_sec", "expires_at_ms"),
            previewFields.keys,
        )

        val previewRequest = JobPreviewRequest(argv = listOf("echo", "secret-argv"), cwd = "/tmp")
        assertEquals(setOf("argv", "cwd"), previewRequest.toArgs().keys)
        assertFalse(previewRequest.toString().contains("secret-argv"))
        val startRequest = JobStartRequest(
            clientJobKey = "key-1",
            argv = listOf("echo", "secret-argv"),
            cwd = "/tmp",
            maxRuntimeSec = 60L,
            label = "构建任务",
        )
        assertEquals(
            setOf("client_job_key", "argv", "cwd", "max_runtime_sec", "label"),
            startRequest.toArgs().keys,
        )
        assertFalse(startRequest.toString().contains("secret-argv"))

        val started = JobStartResult.fromJsonObject(startPayload())
        assertEquals(AbelJobState.RUNNING, started.state)
        val startFields = StrictJsonCodec().parseObject(started.toJson())
        assertEquals(
            setOf("job_id", "client_job_key", "state", "started_at_ms", "max_runtime_sec"),
            startFields.keys,
        )

        val status = JobStatusResult.fromJsonObject(
            statusPayload(
                state = "SUCCEEDED",
                updatedAtMs = JOB_TEST_NOW_MS + 2_000L,
                endedAtMs = JOB_TEST_NOW_MS + 2_000L,
                exitCode = 0,
                terminationReason = "completed",
                logBytes = 12L,
                logTruncated = true,
            ),
        )
        assertEquals(0, status.exitCode)
        assertEquals(12L, status.logBytes)
        val statusFields = StrictJsonCodec().parseObject(status.toJson())
        assertEquals(
            setOf(
                "job_id", "client_job_key", "state", "started_at_ms", "updated_at_ms",
                "ended_at_ms", "exit_code", "termination_reason", "log_bytes", "log_truncated",
            ),
            statusFields.keys,
        )

        val tail = JobTailResult.fromJsonObject(
            tailPayload(offset = 1L, nextOffset = 5L, chunk = "中文片段", eof = true),
        )
        assertEquals("中文片段", tail.chunk)
        assertTrue(tail.eof)
        assertFalse(tail.toString().contains("中文片段"))
        val tailFields = StrictJsonCodec().parseObject(tail.toJson())
        assertEquals(
            setOf("job_id", "state", "offset", "next_offset", "chunk", "eof", "log_truncated"),
            tailFields.keys,
        )

        val cancelled = JobCancelResult.fromJsonObject(cancelPayload(alreadyTerminal = true))
        assertTrue(cancelled.alreadyTerminal)
        val cancelFields = StrictJsonCodec().parseObject(cancelled.toJson())
        assertEquals(setOf("job_id", "state", "already_terminal", "ended_at_ms"), cancelFields.keys)

        val summary = JobSummary.fromJsonObject(
            linkedMapOf(
                "job_id" to "job-1",
                "client_job_key" to "key-1",
                "state" to "RUNNING",
                "label" to null,
                "started_at_ms" to JOB_TEST_NOW_MS,
                "updated_at_ms" to JOB_TEST_NOW_MS + 10L,
                "ended_at_ms" to null,
                "exit_code" to null,
                "termination_reason" to null,
                "max_runtime_sec" to 1800L,
                "log_bytes" to 0L,
                "log_truncated" to false,
            ),
        )
        assertNull(summary.label)
        assertEquals(1800L, summary.maxRuntimeSec)
        val summaryFields = StrictJsonCodec().parseObject(summary.toJson())
        assertEquals(
            setOf(
                "job_id", "client_job_key", "state", "label", "started_at_ms", "updated_at_ms",
                "ended_at_ms", "exit_code", "termination_reason", "max_runtime_sec", "log_bytes",
                "log_truncated",
            ),
            summaryFields.keys,
        )
    }

    @Test
    fun `active host job store persists atomically enforces monotonic offset and excludes secrets`() {
        withJobTempDir { dir ->
            val file = File(dir, ActiveHostJobStore.FILE_NAME)
            val store = ActiveHostJobStore(file)
            val running = ActiveHostJobRecord(
                jobId = "job-a",
                clientJobKey = "key-a",
                hostNodeId = JOB_TEST_HOST,
                label = "构建",
                state = AbelJobState.RUNNING,
                nextOffset = 0L,
                startedAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )
            store.upsert(running)
            assertEquals(running, store.findByJobId("job-a"))
            assertNotNull(store.findByClientJobKey(JOB_TEST_HOST, "key-a"))
            assertNotNull(store.findByClientJobKey("key-a"))

            val first = store.advanceOffset("job-a", 64L) ?: error("job-a missing")
            assertEquals(64L, first.nextOffset)
            val regressed = store.advanceOffset("job-a", 32L) ?: error("job-a missing")
            assertEquals(64L, regressed.nextOffset)
            val advanced = store.advanceOffset(
                jobId = "job-a",
                nextOffset = 128L,
                state = AbelJobState.RUNNING,
                logTruncated = true,
                updatedAtMs = 2_000L,
            ) ?: error("job-a missing")
            assertEquals(128L, advanced.nextOffset)
            assertTrue(advanced.logTruncated)
            assertEquals(2_000L, advanced.updatedAtMs)
            val staleUpsert = store.upsert(advanced.copy(nextOffset = 16L, updatedAtMs = 1_500L))
            assertEquals(128L, staleUpsert.nextOffset)
            assertEquals(2_000L, staleUpsert.updatedAtMs)
            assertNull(store.advanceOffset("missing-job", 10L))

            val terminal = ActiveHostJobRecord(
                jobId = "job-b",
                clientJobKey = "key-b",
                hostNodeId = JOB_TEST_HOST,
                label = "完成",
                state = AbelJobState.SUCCEEDED,
                nextOffset = 10L,
                startedAtMs = 3_000L,
                updatedAtMs = 4_000L,
                endedAtMs = 4_000L,
                exitCode = 0,
            )
            store.upsert(terminal)
            val nonRegression = store.upsert(
                terminal.copy(state = AbelJobState.RUNNING, endedAtMs = null, exitCode = null, updatedAtMs = 5_000L),
            )
            assertEquals(AbelJobState.SUCCEEDED, nonRegression.state)
            assertEquals(0, nonRegression.exitCode)
            assertEquals(4_000L, nonRegression.endedAtMs)

            store.upsert(
                ActiveHostJobRecord(
                    jobId = "job-c",
                    clientJobKey = "key-a",
                    hostNodeId = "c".repeat(64),
                    state = AbelJobState.RUNNING,
                    startedAtMs = 5_000L,
                    updatedAtMs = 5_000L,
                ),
            )
            assertEquals(listOf("job-a"), store.listActive(JOB_TEST_HOST).map { it.jobId })
            assertEquals(listOf("job-b", "job-a"), store.listRecent(JOB_TEST_HOST).map { it.jobId })
            assertEquals(listOf("job-b", "job-a"), store.listForHost(JOB_TEST_HOST).map { it.jobId })
            assertEquals(listOf("job-c"), store.listActive("c".repeat(64)).map { it.jobId })

            val raw = file.readText(Charsets.UTF_8)
            assertTrue(raw.contains(AbelTunnelProtocol.ACTIVE_HOST_JOBS_SCHEMA))
            assertFalse(raw.contains("preview_token"))
            assertFalse(raw.contains("args_sha256"))
            assertFalse(raw.contains("argv"))
            assertFalse(raw.contains("chunk"))
            assertEquals(0, dir.listFiles()!!.count { it.name.contains(".tmp") })

            val reloaded = ActiveHostJobStore(file)
            assertEquals(128L, reloaded.findByJobId("job-a")!!.nextOffset)
            assertTrue(reloaded.findByJobId("job-a")!!.logTruncated)
            assertEquals(AbelJobState.SUCCEEDED, reloaded.findByJobId("job-b")!!.state)
            assertEquals(0, reloaded.findByJobId("job-b")!!.exitCode)
            val overwritten = reloaded.upsert(
                reloaded.findByJobId("job-a")!!.copy(label = "覆盖", updatedAtMs = 6_000L),
            )
            assertEquals("覆盖", overwritten.label)
            assertEquals(128L, overwritten.nextOffset)
            val reloadedAgain = ActiveHostJobStore(file)
            assertEquals("覆盖", reloadedAgain.findByJobId("job-a")!!.label)
            assertEquals(128L, reloadedAgain.findByJobId("job-a")!!.nextOffset)
            assertEquals(0, dir.listFiles()!!.count { it.name.contains(".tmp") })

            val tainted = File(dir, "tainted-jobs.json")
            tainted.writeText(
                """{"schema":"${AbelTunnelProtocol.ACTIVE_HOST_JOBS_SCHEMA}","jobs":[],"preview_token":"secret"}""",
                Charsets.UTF_8,
            )
            val error = assertThrows(AbelTunnelException::class.java) { ActiveHostJobStore(tainted) }
            assertEquals(AbelTunnelErrors.INVALID_REQUEST, error.errorCode)
            assertFalse(error.message.orEmpty().contains("secret"))
        }
    }

    @Test
    fun `preview start poll and incremental tail complete through eof with ledger sync`() {
        withJobTempDir { dir ->
            val store = ActiveHostJobStore(File(dir, ActiveHostJobStore.FILE_NAME))
            val outputParts = listOf("第一段：开始构建\n", "second line\n", "第三段：完成\n")
            val fullOutput = outputParts.joinToString("")
            val outputBytes = fullOutput.toByteArray(Charsets.UTF_8)
            val boundaries = mutableListOf<Int>()
            var accumulated = 0
            for (part in outputParts) {
                accumulated += part.toByteArray(Charsets.UTF_8).size
                boundaries += accumulated
            }
            var completedTailCalls = 0
            val transport = FakeJobTransport { request, _ ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_JOB_PREVIEW -> AbelRpcResponse.ok(
                        request.requestId,
                        previewPayload(
                            token = "pv-secret-token-flow",
                            cwd = "/tmp/work",
                            maxRuntimeSec = 60L,
                        ),
                    )
                    AbelTunnelProtocol.TOOL_JOB_START -> AbelRpcResponse.ok(
                        request.requestId,
                        startPayload(
                            jobId = "job-flow",
                            clientJobKey = "flow-key",
                            state = "RUNNING",
                            startedAtMs = JOB_TEST_NOW_MS,
                            maxRuntimeSec = 60L,
                        ),
                    )
                    AbelTunnelProtocol.TOOL_JOB_STATUS -> {
                        if (request.args["job_id"] != "job-flow") {
                            AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "bad job")
                        } else if (completedTailCalls >= outputParts.size) {
                            AbelRpcResponse.ok(
                                request.requestId,
                                statusPayload(
                                    jobId = "job-flow",
                                    clientJobKey = "flow-key",
                                    state = "SUCCEEDED",
                                    updatedAtMs = JOB_TEST_NOW_MS + 4_000L,
                                    endedAtMs = JOB_TEST_NOW_MS + 4_000L,
                                    exitCode = 0,
                                    terminationReason = "completed",
                                    logBytes = outputBytes.size.toLong(),
                                ),
                            )
                        } else {
                            AbelRpcResponse.ok(
                                request.requestId,
                                statusPayload(
                                    jobId = "job-flow",
                                    clientJobKey = "flow-key",
                                    state = "RUNNING",
                                    updatedAtMs = JOB_TEST_NOW_MS + 1_000L,
                                    logBytes = boundaries.first().toLong(),
                                ),
                            )
                        }
                    }
                    AbelTunnelProtocol.TOOL_JOB_TAIL -> {
                        val offset = (request.args["offset"] as Number).toLong()
                        val index = boundaries.indexOfFirst { it > offset.toInt() }
                        if (index < 0) {
                            AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "bad offset")
                        } else {
                            val done = index == outputParts.lastIndex
                            completedTailCalls++
                            AbelRpcResponse.ok(
                                request.requestId,
                                tailPayload(
                                    jobId = "job-flow",
                                    state = if (done) "SUCCEEDED" else "RUNNING",
                                    offset = offset,
                                    nextOffset = boundaries[index].toLong(),
                                    chunk = outputParts[index],
                                    eof = done,
                                    logTruncated = false,
                                ),
                            )
                        }
                    }
                    else -> AbelRpcResponse.error(
                        request.requestId,
                        AbelTunnelErrors.INVALID_REQUEST,
                        "unexpected tool",
                    )
                }
            }
            val delays = mutableListOf<Long>()
            val tunnelClient = prepareJobClient(transport, delays = delays)
            val coordinator = AbelHostJobClient(
                tunnelClient = tunnelClient,
                jobStore = store,
                nowMs = { JOB_TEST_NOW_MS },
            )
            val argv = listOf("bash", "-lc", "echo secret-argv-value")
            val cwd = "/tmp/work"

            val preview = coordinator.previewJob(
                hostNodeId = JOB_TEST_HOST,
                argv = argv,
                cwd = cwd,
                maxRuntimeSec = 60L,
                label = "构建任务",
            )
            assertEquals("pv-secret-token-flow", preview.previewToken)
            assertEquals("a".repeat(64), preview.argsSha256)
            assertEquals(cwd, preview.cwd)
            assertEquals(60L, preview.maxRuntimeSec)
            assertEquals(JOB_TEST_NOW_MS + 120_000L, preview.expiresAtMs)
            assertTrue(store.listAll().isEmpty())
            val previewRequest = transport.callRequests[0]
            assertEquals(EffectTier.DRY_RUN, previewRequest.effectTier)
            assertEquals(AbelTunnelProtocol.TOOL_JOB_PREVIEW, previewRequest.toolId)
            assertNull(previewRequest.previewToken)
            assertEquals(argv, previewRequest.args["argv"])
            assertEquals(cwd, previewRequest.args["cwd"])
            assertEquals(60L, previewRequest.args["max_runtime_sec"])
            assertEquals("构建任务", previewRequest.args["label"])

            val started = coordinator.startJob(
                hostNodeId = JOB_TEST_HOST,
                previewToken = preview.previewToken,
                clientJobKey = "flow-key",
                argv = argv,
                cwd = cwd,
                maxRuntimeSec = 60L,
                label = "构建任务",
            )
            assertEquals("job-flow", started.jobId)
            assertEquals("flow-key", started.clientJobKey)
            assertEquals(AbelJobState.RUNNING, started.state)
            assertEquals(60L, started.maxRuntimeSec)
            val startRequest = transport.callRequests[1]
            assertEquals(EffectTier.GATED, startRequest.effectTier)
            assertEquals(AbelTunnelProtocol.TOOL_JOB_START, startRequest.toolId)
            assertEquals(preview.previewToken, startRequest.previewToken)
            assertEquals("flow-key", startRequest.args["client_job_key"])
            assertEquals(argv, startRequest.args["argv"])
            assertEquals(cwd, startRequest.args["cwd"])
            assertEquals(60L, startRequest.args["max_runtime_sec"])
            assertEquals("构建任务", startRequest.args["label"])
            val afterStart = store.findByJobId("job-flow") ?: error("job record missing after start")
            assertEquals("flow-key", afterStart.clientJobKey)
            assertEquals(JOB_TEST_HOST, afterStart.hostNodeId)
            assertEquals("构建任务", afterStart.label)
            assertEquals(AbelJobState.RUNNING, afterStart.state)
            assertEquals(0L, afterStart.nextOffset)
            assertEquals(JOB_TEST_NOW_MS, afterStart.startedAtMs)
            val ledgerRaw = File(dir, ActiveHostJobStore.FILE_NAME).readText(Charsets.UTF_8)
            assertFalse(ledgerRaw.contains(preview.previewToken))
            assertFalse(ledgerRaw.contains("secret-argv-value"))
            assertFalse(ledgerRaw.contains("preview_token"))
            assertFalse(ledgerRaw.contains("argv"))

            val polled = coordinator.pollStatus(JOB_TEST_HOST, "job-flow")
            assertEquals(AbelJobState.RUNNING, polled.state)
            val statusRequest = transport.callRequests[2]
            assertEquals(EffectTier.READ_ONLY, statusRequest.effectTier)
            assertEquals(AbelTunnelProtocol.TOOL_JOB_STATUS, statusRequest.toolId)
            assertEquals("job-flow", statusRequest.args["job_id"])
            assertFalse(statusRequest.args.containsKey("client_job_key"))
            assertNull(statusRequest.previewToken)
            assertEquals(JOB_TEST_NOW_MS + 1_000L, store.findByJobId("job-flow")!!.updatedAtMs)

            val collected = StringBuilder()
            var previousOffset = 0L
            var loops = 0
            while (true) {
                val tail = coordinator.tailJob(JOB_TEST_HOST, "job-flow")
                val tailRequest = transport.callRequests.last()
                assertEquals(EffectTier.READ_ONLY, tailRequest.effectTier)
                assertEquals(AbelTunnelProtocol.TOOL_JOB_TAIL, tailRequest.toolId)
                assertEquals("job-flow", tailRequest.args["job_id"])
                assertEquals(previousOffset, (tailRequest.args["offset"] as Number).toLong())
                assertEquals(16_384, (tailRequest.args["max_bytes"] as Number).toInt())
                assertNull(tailRequest.previewToken)
                assertEquals(previousOffset, tail.offset)
                assertTrue(tail.nextOffset > previousOffset)
                collected.append(tail.chunk)
                assertFalse(tail.toString().contains(tail.chunk))
                val saved = store.findByJobId("job-flow") ?: error("job record missing during tail")
                assertEquals(tail.nextOffset, saved.nextOffset)
                previousOffset = tail.nextOffset
                loops++
                if (tail.eof) {
                    assertTrue(tail.state.isTerminal)
                    break
                }
                assertTrue(loops < 10)
            }
            assertEquals(fullOutput, collected.toString())
            assertFalse(collected.contains('\uFFFD'))
            assertEquals(outputBytes.size.toLong(), previousOffset)
            assertEquals(3, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_TAIL })
            assertEquals(AbelJobState.SUCCEEDED, store.findByJobId("job-flow")!!.state)
            assertEquals(outputBytes.size.toLong(), store.findByJobId("job-flow")!!.nextOffset)

            val finalStatus = coordinator.pollStatus(JOB_TEST_HOST, "job-flow")
            assertEquals(AbelJobState.SUCCEEDED, finalStatus.state)
            assertEquals(0, finalStatus.exitCode)
            assertEquals(outputBytes.size.toLong(), finalStatus.logBytes)
            val finalRecord = store.findByJobId("job-flow") ?: error("final job record missing")
            assertEquals(AbelJobState.SUCCEEDED, finalRecord.state)
            assertEquals(0, finalRecord.exitCode)
            assertEquals(outputBytes.size.toLong(), finalRecord.nextOffset)
            assertEquals(outputBytes.size.toLong(), store.findByClientJobKey(JOB_TEST_HOST, "flow-key")!!.nextOffset)
            assertTrue(delays.isEmpty())

            val duplicate = assertThrows(AbelTunnelException::class.java) {
                coordinator.startJob(
                    hostNodeId = JOB_TEST_HOST,
                    previewToken = preview.previewToken,
                    clientJobKey = "flow-key",
                    argv = argv,
                    cwd = cwd,
                )
            }
            assertEquals(AbelTunnelErrors.JOB_DUPLICATE_CLIENT_KEY, duplicate.errorCode)
            assertEquals(1, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_START })
        }
    }

    @Test
    fun `gated start stream reset never retries and reconcile recovers or reports not created`() {
        val store = ActiveHostJobStore()
        val statusAttempts = AtomicInteger(0)
        val transport = FakeJobTransport { request, _ ->
            when (request.toolId) {
                AbelTunnelProtocol.TOOL_JOB_START -> AbelRpcResponse.error(
                    request.requestId,
                    AbelTunnelErrors.STREAM_RESET,
                    "reset",
                )
                AbelTunnelProtocol.TOOL_JOB_STATUS -> {
                    if (statusAttempts.incrementAndGet() == 1) {
                        AbelRpcResponse.error(request.requestId, AbelTunnelErrors.STREAM_RESET, "reset")
                    } else {
                        AbelRpcResponse.ok(
                            request.requestId,
                            statusPayload(
                                jobId = "job-lost",
                                clientJobKey = "lost-key",
                                state = "RUNNING",
                                updatedAtMs = JOB_TEST_NOW_MS + 500L,
                            ),
                        )
                    }
                }
                else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            }
        }
        val delays = mutableListOf<Long>()
        val tunnelClient = prepareJobClient(transport, delays = delays)
        val coordinator = AbelHostJobClient(tunnelClient, store, nowMs = { JOB_TEST_NOW_MS })
        val startError = assertThrows(AbelTunnelException::class.java) {
            coordinator.startJob(
                hostNodeId = JOB_TEST_HOST,
                previewToken = "pv-secret-token-lost",
                clientJobKey = "lost-key",
                argv = listOf("bash", "-lc", "echo secret-argv-lost"),
                cwd = "/tmp/work",
                maxRuntimeSec = 60L,
                label = "丢失确认",
            )
        }
        assertEquals(AbelTunnelErrors.STREAM_RESET, startError.errorCode)
        assertFalse(startError.message.orEmpty().contains("pv-secret-token-lost"))
        assertFalse(startError.message.orEmpty().contains("secret-argv-lost"))
        assertEquals(1, transport.callRequests.size)
        assertEquals(1, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_START })
        assertTrue(delays.isEmpty())
        assertEquals(1, transport.connectedEndpoints.size)
        assertTrue(store.listAll().isEmpty())

        val reconcile = coordinator.reconcileStartByClientJobKey(
            hostNodeId = JOB_TEST_HOST,
            clientJobKey = "lost-key",
            label = "恢复任务",
        )
        val recovered = reconcile as? ReconcileResult.Recovered ?: error("expected recovered, got $reconcile")
        assertEquals("job-lost", recovered.status.jobId)
        assertEquals("lost-key", recovered.status.clientJobKey)
        assertEquals(AbelJobState.RUNNING, recovered.status.state)
        assertEquals(2, transport.connectedEndpoints.size)
        assertEquals(listOf(400L), delays)
        val statusRequests = transport.callRequests.filter { it.toolId == AbelTunnelProtocol.TOOL_JOB_STATUS }
        assertEquals(2, statusRequests.size)
        for (statusRequest in statusRequests) {
            assertEquals(EffectTier.READ_ONLY, statusRequest.effectTier)
            assertEquals("lost-key", statusRequest.args["client_job_key"])
            assertFalse(statusRequest.args.containsKey("job_id"))
            assertNull(statusRequest.previewToken)
        }
        assertEquals(1, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_START })
        val stored = store.findByClientJobKey(JOB_TEST_HOST, "lost-key") ?: error("reconciled job missing")
        assertEquals("job-lost", stored.jobId)
        assertEquals("恢复任务", stored.label)
        assertEquals(AbelJobState.RUNNING, stored.state)
        assertEquals(0L, stored.nextOffset)

        val missingTransport = FakeJobTransport { request, _ ->
            if (request.toolId == AbelTunnelProtocol.TOOL_JOB_STATUS) {
                AbelRpcResponse.error(request.requestId, AbelTunnelErrors.JOB_NOT_FOUND, "missing")
            } else {
                AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            }
        }
        val missingDelays = mutableListOf<Long>()
        val missingStore = ActiveHostJobStore()
        val missingClient = prepareJobClient(missingTransport, delays = missingDelays)
        val missingCoordinator = AbelHostJobClient(missingClient, missingStore, nowMs = { JOB_TEST_NOW_MS })
        val notCreated = missingCoordinator.reconcileStartByClientJobKey(
            hostNodeId = JOB_TEST_HOST,
            clientJobKey = "missing-key",
            label = "不存在的任务",
        )
        assertTrue(notCreated is ReconcileResult.NotCreated)
        assertEquals(1, missingTransport.callRequests.size)
        assertEquals(AbelTunnelProtocol.TOOL_JOB_STATUS, missingTransport.callRequests.single().toolId)
        assertTrue(missingDelays.isEmpty())
        assertTrue(missingStore.listAll().isEmpty())

        val noTokenTransport = FakeJobTransport()
        val noTokenDelays = mutableListOf<Long>()
        val noTokenClient = prepareJobClient(noTokenTransport, delays = noTokenDelays)
        val noTokenCoordinator = AbelHostJobClient(noTokenClient, ActiveHostJobStore())
        val noTokenError = assertThrows(AbelTunnelException::class.java) {
            noTokenCoordinator.startJob(
                hostNodeId = JOB_TEST_HOST,
                previewToken = "   ",
                clientJobKey = "no-token-key",
                argv = listOf("echo", "safe"),
                cwd = "/tmp/work",
            )
        }
        assertEquals(AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED, noTokenError.errorCode)
        assertTrue(noTokenTransport.callRequests.isEmpty())
        assertTrue(noTokenDelays.isEmpty())
    }

    @Test
    fun `tail resumes from ledger offset after coordinator rebuild and read only reconnect`() {
        withJobTempDir { dir ->
            val file = File(dir, ActiveHostJobStore.FILE_NAME)
            ActiveHostJobStore(file).upsert(
                ActiveHostJobRecord(
                    jobId = "job-resume",
                    clientJobKey = "key-resume",
                    hostNodeId = JOB_TEST_HOST,
                    label = "续读",
                    state = AbelJobState.RUNNING,
                    nextOffset = 128L,
                    startedAtMs = JOB_TEST_NOW_MS,
                    updatedAtMs = JOB_TEST_NOW_MS + 1_000L,
                ),
            )
            val attempts = AtomicInteger(0)
            val chunk = "续读完成"
            val nextOffset = 128L + chunk.toByteArray(Charsets.UTF_8).size.toLong()
            val transport = FakeJobTransport { request, _ ->
                assertEquals(AbelTunnelProtocol.TOOL_JOB_TAIL, request.toolId)
                val offset = (request.args["offset"] as Number).toLong()
                assertEquals(128L, offset)
                if (attempts.incrementAndGet() == 1) {
                    AbelRpcResponse.error(request.requestId, AbelTunnelErrors.STREAM_RESET, "reset")
                } else {
                    AbelRpcResponse.ok(
                        request.requestId,
                        tailPayload(
                            jobId = "job-resume",
                            state = "SUCCEEDED",
                            offset = 128L,
                            nextOffset = nextOffset,
                            chunk = chunk,
                            eof = true,
                        ),
                    )
                }
            }
            val delays = mutableListOf<Long>()
            val tunnelClient = prepareJobClient(transport, delays = delays, connect = false)
            val coordinator = AbelHostJobClient(
                tunnelClient = tunnelClient,
                jobStore = ActiveHostJobStore(file),
                nowMs = { JOB_TEST_NOW_MS + 5_000L },
            )
            val result = coordinator.tailJob(JOB_TEST_HOST, "job-resume")
            assertEquals(128L, result.offset)
            assertEquals(nextOffset, result.nextOffset)
            assertEquals(chunk, result.chunk)
            assertTrue(result.eof)
            assertEquals(AbelJobState.SUCCEEDED, result.state)
            assertEquals(listOf(400L), delays)
            assertEquals(2, transport.callRequests.size)
            assertTrue(transport.callRequests.all { it.effectTier == EffectTier.READ_ONLY })
            assertTrue(transport.callRequests.all { (it.args["offset"] as Number).toLong() == 128L })
            assertEquals(2, transport.connectedEndpoints.size)
            val reloaded = ActiveHostJobStore(file).findByJobId("job-resume") ?: error("resumed job missing")
            assertEquals(nextOffset, reloaded.nextOffset)
            assertEquals(AbelJobState.SUCCEEDED, reloaded.state)
            assertEquals(JOB_TEST_NOW_MS + 5_000L, reloaded.updatedAtMs)
        }
    }

    @Test
    fun `cancel is idempotent updates ledger and tail clamps max bytes`() {
        val store = ActiveHostJobStore()
        store.upsert(
            ActiveHostJobRecord(
                jobId = "job-cancel",
                clientJobKey = "key-cancel",
                hostNodeId = JOB_TEST_HOST,
                label = "可取消",
                state = AbelJobState.RUNNING,
                startedAtMs = JOB_TEST_NOW_MS,
                updatedAtMs = JOB_TEST_NOW_MS,
            ),
        )
        store.upsert(
            ActiveHostJobRecord(
                jobId = "job-clamp",
                clientJobKey = "key-clamp",
                hostNodeId = JOB_TEST_HOST,
                label = "切片",
                state = AbelJobState.RUNNING,
                startedAtMs = JOB_TEST_NOW_MS,
                updatedAtMs = JOB_TEST_NOW_MS,
            ),
        )
        val cancelCalls = AtomicInteger(0)
        val transport = FakeJobTransport { request, _ ->
            when (request.toolId) {
                AbelTunnelProtocol.TOOL_JOB_CANCEL -> {
                    val call = cancelCalls.incrementAndGet()
                    AbelRpcResponse.ok(
                        request.requestId,
                        cancelPayload(
                            jobId = "job-cancel",
                            state = "CANCELED",
                            alreadyTerminal = call > 1,
                            endedAtMs = JOB_TEST_NOW_MS + 1_000L,
                        ),
                    )
                }
                AbelTunnelProtocol.TOOL_JOB_TAIL -> {
                    val offset = (request.args["offset"] as Number).toLong()
                    AbelRpcResponse.ok(
                        request.requestId,
                        tailPayload(
                            jobId = "job-clamp",
                            state = "RUNNING",
                            offset = offset,
                            nextOffset = offset + 5L,
                            chunk = "ok",
                            eof = false,
                            logTruncated = true,
                        ),
                    )
                }
                else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            }
        }
        val delays = mutableListOf<Long>()
        val tunnelClient = prepareJobClient(transport, delays = delays, nowMs = { JOB_TEST_NOW_MS })
        val coordinator = AbelHostJobClient(tunnelClient, store, nowMs = { JOB_TEST_NOW_MS })

        val first = coordinator.cancelJob(JOB_TEST_HOST, "job-cancel", "用户取消")
        assertFalse(first.alreadyTerminal)
        assertEquals(AbelJobState.CANCELED, first.state)
        assertEquals(JOB_TEST_NOW_MS + 1_000L, first.endedAtMs)
        val firstRequest = transport.callRequests.last()
        assertEquals(EffectTier.DRY_RUN, firstRequest.effectTier)
        assertEquals(AbelTunnelProtocol.TOOL_JOB_CANCEL, firstRequest.toolId)
        assertNull(firstRequest.previewToken)
        assertEquals("job-cancel", firstRequest.args["job_id"])
        assertEquals("用户取消", firstRequest.args["reason"])
        val storedAfterFirst = store.findByJobId("job-cancel") ?: error("cancelled job missing")
        assertEquals(AbelJobState.CANCELED, storedAfterFirst.state)
        assertEquals(JOB_TEST_NOW_MS + 1_000L, storedAfterFirst.endedAtMs)

        val second = coordinator.cancelJob(JOB_TEST_HOST, "job-cancel")
        assertTrue(second.alreadyTerminal)
        assertEquals(AbelJobState.CANCELED, second.state)
        assertEquals(2, cancelCalls.get())
        assertEquals(2, transport.callRequests.count { it.toolId == AbelTunnelProtocol.TOOL_JOB_CANCEL })
        assertFalse(transport.callRequests.last().args.containsKey("reason"))
        assertEquals(AbelJobState.CANCELED, store.findByJobId("job-cancel")!!.state)

        val small = coordinator.tailJob(JOB_TEST_HOST, "job-clamp", maxBytes = 64)
        val smallRequest = transport.callRequests.last()
        assertEquals(1_024, (smallRequest.args["max_bytes"] as Number).toInt())
        assertEquals(0L, (smallRequest.args["offset"] as Number).toLong())
        assertEquals(0L, small.offset)
        assertEquals(5L, small.nextOffset)
        val savedAfterSmall = store.findByJobId("job-clamp") ?: error("clamped job missing")
        assertEquals(5L, savedAfterSmall.nextOffset)
        assertTrue(savedAfterSmall.logTruncated)

        val large = coordinator.tailJob(JOB_TEST_HOST, "job-clamp", maxBytes = 65_536)
        val largeRequest = transport.callRequests.last()
        assertEquals(32_768, (largeRequest.args["max_bytes"] as Number).toInt())
        assertEquals(5L, (largeRequest.args["offset"] as Number).toLong())
        assertEquals(5L, large.offset)
        assertEquals(10L, large.nextOffset)
        assertEquals(10L, store.findByJobId("job-clamp")!!.nextOffset)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun `list jobs parses summaries and clamps limit`() {
        val summaries = listOf(
            linkedMapOf<String, Any?>(
                "job_id" to "job-new",
                "client_job_key" to "key-new",
                "state" to "SUCCEEDED",
                "label" to "构建",
                "started_at_ms" to JOB_TEST_NOW_MS + 5_000L,
                "updated_at_ms" to JOB_TEST_NOW_MS + 6_000L,
                "ended_at_ms" to JOB_TEST_NOW_MS + 6_000L,
                "exit_code" to 0,
                "termination_reason" to "completed",
                "max_runtime_sec" to 60L,
                "log_bytes" to 12L,
                "log_truncated" to false,
            ),
            linkedMapOf<String, Any?>(
                "job_id" to "job-old",
                "client_job_key" to "key-old",
                "state" to "RUNNING",
                "label" to null,
                "started_at_ms" to JOB_TEST_NOW_MS,
                "updated_at_ms" to JOB_TEST_NOW_MS + 1_000L,
                "ended_at_ms" to null,
                "exit_code" to null,
                "termination_reason" to null,
                "max_runtime_sec" to 1800L,
                "log_bytes" to 0L,
                "log_truncated" to true,
            ),
        )
        val transport = FakeJobTransport { request, _ ->
            if (request.toolId == AbelTunnelProtocol.TOOL_JOB_LIST) {
                AbelRpcResponse.ok(request.requestId, linkedMapOf("jobs" to summaries))
            } else {
                AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            }
        }
        val delays = mutableListOf<Long>()
        val tunnelClient = prepareJobClient(transport, delays = delays)
        val coordinator = AbelHostJobClient(tunnelClient, ActiveHostJobStore(), nowMs = { JOB_TEST_NOW_MS })

        val jobs = coordinator.listJobs(JOB_TEST_HOST)
        assertEquals(2, jobs.size)
        assertEquals("job-new", jobs[0].jobId)
        assertEquals(AbelJobState.SUCCEEDED, jobs[0].state)
        assertEquals(0, jobs[0].exitCode)
        assertEquals("completed", jobs[0].terminationReason)
        assertEquals(12L, jobs[0].logBytes)
        assertEquals(AbelJobState.RUNNING, jobs[1].state)
        assertNull(jobs[1].label)
        assertTrue(jobs[1].logTruncated)
        assertEquals(1800L, jobs[1].maxRuntimeSec)
        val defaultRequest = transport.callRequests.last()
        assertEquals(EffectTier.READ_ONLY, defaultRequest.effectTier)
        assertEquals(AbelTunnelProtocol.TOOL_JOB_LIST, defaultRequest.toolId)
        assertEquals(20, (defaultRequest.args["limit"] as Number).toInt())

        coordinator.listJobs(JOB_TEST_HOST, 500)
        assertEquals(100, (transport.callRequests.last().args["limit"] as Number).toInt())
        coordinator.listJobs(JOB_TEST_HOST, 0)
        assertEquals(20, (transport.callRequests.last().args["limit"] as Number).toInt())
        assertTrue(delays.isEmpty())
    }

    @Test
    fun host_manifest_parser_handles_b2_contract_and_units() {
        val manifestJson = """
            {
              "schema": "abel-hostd.manifest.v1",
              "schema_version": 1,
              "product": "abel-hostd",
              "version": "0.1.0",
              "hostd_version": "0.1.0",
              "protocol_version": 1,
              "host_node_id": "${JOB_TEST_HOST}",
              "host_label": "虚拟机全量巡检主机",
              "future_top_level": {"ignored": true},
              "os": "linux",
              "arch": "x86_64",
              "tools": {
                "git": true, "python3": true, "node": false, "cargo": true, "rustc": true,
                "docker": false, "grep": true, "rg": false, "sh": true, "bash": true
              },
              "rpcs": [
                {"tool_id": "host.ping", "effect_tier": "read_only"},
                {"tool_id": "host.doctor", "effect_tier": "read_only"},
                {"tool_id": "host.manifest", "effect_tier": "read_only"},
                {"tool_id": "host.sleep", "effect_tier": "read_only"},
                {"tool_id": "job.preview", "effect_tier": "dry_run"},
                {"tool_id": "job.start", "effect_tier": "gated"},
                {"tool_id": "job.status", "effect_tier": "read_only"},
                {"tool_id": "job.tail", "effect_tier": "read_only"},
                {"tool_id": "job.list", "effect_tier": "read_only"},
                {"tool_id": "job.cancel", "effect_tier": "gated"}
              ],
              "soft_params": {
                "default_max_runtime_sec": {"effective": 1800, "default": 1800, "min": 10, "max": 7200, "clamped": false},
                "max_active_jobs": {"effective": 4, "default": 4, "min": 1, "max": 8, "clamped": false},
                "max_log_bytes": {"effective": 10485760, "default": 10485760, "min": 1048576, "max": 67108864, "clamped": false},
                "default_tail_bytes": {"effective": 16384, "default": 16384, "min": 1024, "max": 32768, "clamped": false},
                "job_gc_max_age_ms": {
                  "effective": 604800000, "default": 604800000, "min": 86400000, "max": 2592000000,
                  "clamped": false, "unit": "ms"
                },
                "job_gc_max_total_bytes": {"effective": 209715200, "default": 209715200, "min": 52428800, "max": 1073741824, "clamped": false}
              },
              "security_invariants": {
                "two_tier_argv_policy": true,
                "fail_closed_approval": true,
                "hard_clamps_enforced": true
              },
              "resolved_paths": {
                "state_dir": "/home/user/.config/abel-hostd",
                "data_dir": "/home/user/.local/share/abel-hostd",
                "config_dir": "/home/user/.config/abel-hostd",
                "workspace_dir": "/home/user",
                "doctor_cache_dir": "/home/user/.cache/abel-hostd",
                "allowed_roots": 1,
                "allowed_roots_count": 1,
                "bind_addr": "127.0.0.1:0"
              }
            }
        """.trimIndent()

        val manifest = AbelHostManifestSnapshot.parse(manifestJson)
        assertEquals("abel-hostd.manifest.v1", manifest.schema)
        assertEquals(1, manifest.schemaVersion)
        assertEquals("0.1.0", manifest.hostdVersion)
        assertEquals("虚拟机全量巡检主机", manifest.hostLabel)
        assertEquals("linux", manifest.os)
        assertEquals("x86_64", manifest.arch)
        assertEquals(10, manifest.tools.size)
        assertTrue(manifest.tools.getValue("git"))
        assertFalse(manifest.tools.getValue("rg"))
        assertTrue(manifest.installedTools().containsAll(listOf("git", "python3", "grep", "bash")))
        assertFalse("rg" in manifest.installedTools())
        assertEquals(10, manifest.rpcs.size)
        assertEquals("gated", manifest.rpcs.first { it.toolId == "job.start" }.effectTier)
        assertEquals(6, manifest.softParams.size)
        val gcAge = manifest.softParams.getValue("job_gc_max_age_ms")
        assertEquals("ms", gcAge.unit)
        assertEquals(604_800_000L, gcAge.effective)
        assertEquals(604_800_000L, gcAge.effectiveInMillis())
        assertEquals(604_800.0, gcAge.effectiveInSeconds())
        assertFalse(gcAge.clamped)
        assertEquals(120_000L, gcAge.copy(effective = 120L, unit = "s").effectiveInMillis())
        assertTrue(manifest.securityInvariants.getValue("fail_closed_approval"))
        assertEquals(1, manifest.resolvedPaths.allowedRootsCount)
        assertEquals("/home/user", manifest.resolvedPaths.workspaceDir)
        assertEquals("127.0.0.1:0", manifest.resolvedPaths.bindAddr)
        assertTrue(manifest.toRedactedSummary(2, healthOk = true).contains("待恢复任务：2 项"))

        val arrayLegacyVariant = manifestJson
            .replace(Regex("\"allowed_roots\":\\s*1"), "\"allowed_roots\": [\"/home/user\"]")
            .replace("\"allowed_roots_count\": 1", "\"allowed_roots_count\": 3")
        val variant = AbelHostManifestSnapshot.parse(arrayLegacyVariant)
        assertEquals(3, variant.resolvedPaths.allowedRootsCount)

        val transport = FakeJobTransport { request, _ ->
            when (request.toolId) {
                AbelTunnelProtocol.TOOL_HOST_MANIFEST ->
                    AbelRpcResponse.ok(request.requestId, StrictJsonCodec().parseObject(manifestJson))
                AbelTunnelProtocol.TOOL_DOCTOR -> AbelRpcResponse.ok(
                    request.requestId,
                    linkedMapOf("ok" to true, "version" to "0.1.0", "os" to "linux", "arch" to "x86_64"),
                )
                else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST, "unexpected")
            }
        }
        val client = AbelHostJobClient(prepareJobClient(transport), ActiveHostJobStore(), nowMs = { JOB_TEST_NOW_MS })
        val fetched = client.fetchHostManifest(JOB_TEST_HOST)
        assertEquals(manifest, fetched)
        val doctor = client.fetchHostDoctor(JOB_TEST_HOST)
        assertTrue(doctor.ok)
        assertEquals("0.1.0", doctor.version)
        val manifestRequest = transport.callRequests.first { it.toolId == AbelTunnelProtocol.TOOL_HOST_MANIFEST }
        assertEquals(EffectTier.READ_ONLY, manifestRequest.effectTier)
        assertNull(manifestRequest.previewToken)
        val doctorRequest = transport.callRequests.first { it.toolId == AbelTunnelProtocol.TOOL_DOCTOR }
        assertEquals(EffectTier.READ_ONLY, doctorRequest.effectTier)
        assertNull(doctorRequest.previewToken)
        assertFalse(transport.callRequests.any { it.toolId == AbelTunnelProtocol.TOOL_JOB_START })
    }
}
