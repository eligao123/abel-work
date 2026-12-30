package org.mobileagent.v2.app.remote.tunnel

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource

private val AGENT_TEST_HOST: String = "a".repeat(64)
private const val AGENT_TEST_FINGERPRINT = "11223344"
private const val AGENT_TEST_NOW = 1_800_000_700_000L

private fun agentCapabilities(): HostCapabilities = HostCapabilities(
    version = "0.1.0-agent",
    os = "linux",
    arch = "x86_64",
    supportedTiers = listOf("read_only", "dry_run", "gated"),
)

private class AgentTestTransport(
    @Volatile var responder: (AbelRpcRequest) -> AbelRpcResponse,
) : AbelTunnelTransport {
    val connectedEndpoints = CopyOnWriteArrayList<AbelTunnelEndpoint>()
    val callRequests = CopyOnWriteArrayList<AbelRpcRequest>()

    override fun connect(endpoint: AbelTunnelEndpoint) {
        connectedEndpoints += endpoint
    }

    override fun pair(request: AbelPairRequest): AbelPairingResult =
        AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected pair")

    override fun call(request: AbelRpcRequest): AbelRpcResponse {
        callRequests += request
        return responder(request)
    }

    override fun cancel(requestId: String): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected cancel", requestId)

    override fun estop(): AbelControlResult = AbelControlResult.estopTriggered(0)

    override fun close() = Unit

    fun requestsFor(toolId: String): List<AbelRpcRequest> =
        callRequests.filter { it.toolId == toolId }
}

private class AgentRpcEnv : AutoCloseable {
    val dir: File = Files.createTempDirectory("abel-host-agent-rpc-").toFile()
    val pairedStore: PairedHostStore = PairedHostStore.inDirectory(dir)
    val transport = AgentTestTransport {
        AbelRpcResponse.error(it.requestId, AbelTunnelErrors.INVALID_REQUEST, "unset responder")
    }
    val tunnelClient: AbelTunnelClient
    val agentClient: AbelHostAgentClient

    init {
        pairedStore.recordPairedHost(
            hostNodeId = AGENT_TEST_HOST,
            displayLabel = "Agent 测试主机",
            fingerprint = AGENT_TEST_FINGERPRINT,
            pairedAtEpochMs = AGENT_TEST_NOW,
            capabilities = agentCapabilities(),
        )
        tunnelClient = AbelTunnelClient(
            transport = transport,
            pairedHostStore = pairedStore,
            nowMs = { AGENT_TEST_NOW },
            delayMs = { },
            developerMode = { false },
            maxRetries = 0,
        )
        tunnelClient.connectPairedHost(AGENT_TEST_HOST)
        agentClient = AbelHostAgentClient(
            tunnelClient = tunnelClient,
            nowMs = { AGENT_TEST_NOW },
            requestIdPrefix = "v36e-agent",
        )
    }

    override fun close() {
        runCatching { tunnelClient.close() }
        dir.deleteRecursively()
    }
}

private class AgentControllerFixture(paired: Boolean = true) : AutoCloseable {
    val root: File = Files.createTempDirectory("abel-host-agent-ctrl-").toFile()
    val stateDir: File = File(root, "abel-tunnel").apply { mkdirs() }
    val pairedStore: PairedHostStore = PairedHostStore.inDirectory(stateDir)
    val transport = AgentTestTransport { request ->
        AbelRpcResponse.ok(request.requestId, sampleRunSnapshotPayload())
    }
    val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "v36e-agent-controller-test").apply { isDaemon = true }
    }
    val controller: AbelWorkTunnelController

    init {
        if (paired) {
            pairedStore.recordPairedHost(
                hostNodeId = AGENT_TEST_HOST,
                displayLabel = "Agent 测试主机",
                fingerprint = AGENT_TEST_FINGERPRINT,
                pairedAtEpochMs = AGENT_TEST_NOW,
                capabilities = agentCapabilities(),
            )
        }
        controller = AbelWorkTunnelController(
            pairedHostStore = pairedStore,
            transport = transport,
            nowMs = { AGENT_TEST_NOW },
            delayMs = { },
            developerMode = { false },
            executor = executor,
            dispatch = { block -> block() },
            nativeBackendProbe = { true },
            deviceLabelDefault = "Abel Android",
            diagnosticSink = { },
        )
    }

    override fun close() {
        controller.close()
        executor.shutdownNow()
        root.deleteRecursively()
    }
}

private fun sampleUsagePayload(
    input: Long = 1200L,
    output: Long = 350L,
    cacheRead: Long = 400L,
    cacheWrite: Long = 50L,
    reasoning: Long = 80L,
): Map<String, Any?> = mapOf(
    "input_tokens" to input,
    "output_tokens" to output,
    "cache_read_tokens" to cacheRead,
    "cache_write_tokens" to cacheWrite,
    "reasoning_tokens" to reasoning,
)

private fun sampleReadBackPayload(): Map<String, Any?> = mapOf(
    "status_porcelain" to "M  src/main.rs\u0000D  old.txt\u0000",
    "changed_files" to listOf(
        mapOf("path" to "src/main.rs", "status" to " M", "sha256" to "b".repeat(64)),
        mapOf("path" to "old.txt", "status" to " D", "sha256" to null),
    ),
    "evidence_sha256" to "c".repeat(64),
)

private fun sampleAllEventsPayload(): List<Map<String, Any?>> = listOf(
    mapOf("kind" to "session_started", "session_id" to "sess-01"),
    mapOf("kind" to "assistant_delta", "text" to "正在检查\n单元测试"),
    mapOf(
        "kind" to "tool_call_proposed",
        "tool_name" to "shell_exec",
        "call_id" to "call-1",
        "args" to mapOf("cmd" to "cargo test"),
    ),
    mapOf(
        "kind" to "tool_call_result",
        "call_id" to "call-1",
        "tool_name" to "shell_exec",
        "result" to mapOf("ok" to true),
        "is_error" to false,
    ),
    mapOf(
        "kind" to "usage",
        "input_tokens" to 100L,
        "output_tokens" to 50L,
        "cache_read_tokens" to 20L,
        "cache_write_tokens" to 10L,
        "reasoning_tokens" to 5L,
    ),
    mapOf(
        "kind" to "completed",
        "session_id" to "sess-01",
        "result" to "all green",
        "usage" to sampleUsagePayload(100L, 50L, 20L, 10L, 5L),
    ),
    mapOf("kind" to "error", "message" to "warning\tline"),
    mapOf("kind" to "raw_ignored"),
)

private fun sampleRunSnapshotPayload(
    runId: String = "run-01",
    backend: String = "claude_code",
    state: String = "completed",
    events: List<Map<String, Any?>> = sampleAllEventsPayload(),
    readback: Map<String, Any?>? = sampleReadBackPayload(),
    errorCode: String? = null,
    errorMessage: String? = null,
    finishedMs: Long? = AGENT_TEST_NOW + 5_000L,
): Map<String, Any?> = mapOf(
    "run_id" to runId,
    "backend" to backend,
    "session_id" to "agent-$runId",
    "workspace_base_rev" to "0123456789abcdef0123456789abcdef01234567",
    "worktree_path" to "/tmp/wt/$runId",
    "branch_name" to "detached@0123456789ab",
    "state" to state,
    "events" to events,
    "readback" to readback,
    "usage" to sampleUsagePayload(),
    "error_code" to errorCode,
    "error_message" to errorMessage,
    "started_ms" to AGENT_TEST_NOW,
    "finished_ms" to finishedMs,
)

class AbelHostAgentClientTest {

    @Test
    fun protocolConstantsAndErrorCodesMatchRustSchema() {
        assertEquals("agent.run", AbelTunnelProtocol.TOOL_AGENT_RUN)
        assertEquals("agent.status", AbelTunnelProtocol.TOOL_AGENT_STATUS)
        assertEquals("agent.list", AbelTunnelProtocol.TOOL_AGENT_LIST)
        assertEquals("agent.cancel", AbelTunnelProtocol.TOOL_AGENT_CANCEL)
        assertEquals(
            listOf(
                "AGENT_UNAVAILABLE",
                "AGENT_INVALID_REQUEST",
                "AGENT_DENIED",
                "AGENT_NOT_FOUND",
                "AGENT_LIMIT_EXCEEDED",
                "AGENT_INTERNAL_ERROR",
            ),
            AbelAgentErrors.ALL_ERROR_CODES,
        )
        assertEquals(
            listOf(
                "queued" to false,
                "running" to false,
                "completed" to true,
                "failed" to true,
                "cancelled" to true,
                "estop_killed" to true,
                "timed_out" to true,
            ),
            AbelHostAgentRunState.entries.map { it.wire to it.isTerminal },
        )
    }

    @Test
    fun wireCallsCoverRunStatusListCancelAndExactPayloadParsing() {
        AgentRpcEnv().use { env ->
            env.transport.responder = { request ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_AGENT_RUN -> {
                        assertEquals(EffectTier.GATED, request.effectTier)
                        assertNull(request.previewToken)
                        AbelRpcResponse.ok(
                            request.requestId,
                            sampleRunSnapshotPayload(
                                runId = request.args["run_id"] as String,
                                backend = request.args["backend"] as String,
                                state = "running",
                                readback = null,
                                finishedMs = null,
                            ),
                        )
                    }
                    AbelTunnelProtocol.TOOL_AGENT_STATUS -> {
                        assertEquals(EffectTier.READ_ONLY, request.effectTier)
                        AbelRpcResponse.ok(
                            request.requestId,
                            sampleRunSnapshotPayload(runId = request.args["run_id"] as String),
                        )
                    }
                    AbelTunnelProtocol.TOOL_AGENT_LIST -> {
                        assertEquals(EffectTier.READ_ONLY, request.effectTier)
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf(
                                "runs" to listOf(
                                    sampleRunSnapshotPayload(runId = "run-01", backend = "claude_code"),
                                    sampleRunSnapshotPayload(runId = "run-02", backend = "codex", state = "timed_out"),
                                ),
                            ),
                        )
                    }
                    AbelTunnelProtocol.TOOL_AGENT_CANCEL -> {
                        assertEquals(EffectTier.GATED, request.effectTier)
                        assertNull(request.previewToken)
                        AbelRpcResponse.ok(
                            request.requestId,
                            sampleRunSnapshotPayload(
                                runId = request.args["run_id"] as String,
                                state = "cancelled",
                                errorCode = "AGENT_CANCELLED",
                                errorMessage = "run cancelled by host request",
                            ),
                        )
                    }
                    else -> error("unexpected tool ${request.toolId}")
                }
            }

            val started = env.agentClient.startRun(
                AGENT_TEST_HOST,
                AbelHostAgentRunRequest(
                    backend = AbelHostAgentBackend.CLAUDE_CODE,
                    prompt = "修复测试",
                    workspaceDir = "  /home/user/repo  ",
                    timeoutSecs = 120L,
                    tokenBudgetLimit = 50_000L,
                    runId = "run-01",
                ),
            )
            assertEquals("run-01", started.runId)
            assertEquals(AbelHostAgentRunState.RUNNING, started.state)
            assertFalse(started.state.isTerminal)
            assertNull(started.readback)
            assertNull(started.finishedMs)

            val runArgs = env.transport.requestsFor(AbelTunnelProtocol.TOOL_AGENT_RUN).single().args
            assertEquals("claude_code", runArgs["backend"])
            assertEquals("修复测试", runArgs["prompt"])
            assertEquals("/home/user/repo", runArgs["workspace_dir"])
            assertEquals(120L, (runArgs["timeout_secs"] as Number).toLong())
            assertEquals(50_000L, (runArgs["token_budget_limit"] as Number).toLong())
            assertEquals("run-01", runArgs["run_id"])

            val status = env.agentClient.getStatus(AGENT_TEST_HOST, "run-01")
            assertEquals(AbelHostAgentRunState.COMPLETED, status.state)
            assertTrue(status.state.isTerminal)
            assertEquals("已完成", status.state.labelZh)
            assertEquals("detached@0123456789ab", status.branchName)
            assertEquals(1200L, status.usage.inputTokens)
            assertEquals(350L, status.usage.outputTokens)
            assertEquals(400L, status.usage.cacheReadTokens)
            assertEquals(50L, status.usage.cacheWriteTokens)
            assertEquals(80L, status.usage.reasoningTokens)
            assertEquals(2080L, status.usage.totalTokens)

            val readback = status.readback
            assertNotNull(readback)
            assertEquals(2, readback!!.changedFiles.size)
            assertEquals("src/main.rs", readback.changedFiles[0].path)
            assertEquals(" M", readback.changedFiles[0].status)
            assertEquals("b".repeat(64), readback.changedFiles[0].sha256)
            assertNull(readback.changedFiles[1].sha256)
            assertEquals("c".repeat(64), readback.evidenceSha256)

            assertEquals(8, status.events.size)
            assertEquals("session_started", status.events[0].kind)
            assertEquals("sess-01", status.events[0].sessionId)
            assertFalse(status.events[1].summary.contains('\n'))
            assertEquals("shell_exec", status.events[2].toolName)
            assertEquals("call-1", status.events[2].callId)
            assertFalse(status.events[3].isError)
            assertEquals(100L, status.events[4].usage?.inputTokens)
            assertEquals("all green", status.events[5].summary.removePrefix("已完成："))
            assertTrue(status.events[6].isError)
            assertFalse(status.events[6].summary.contains('\t'))
            assertEquals("raw_ignored", status.events[7].kind)

            val list = env.agentClient.listRuns(AGENT_TEST_HOST)
            assertEquals(2, list.size)
            assertEquals("codex", list[1].backend)
            assertEquals(AbelHostAgentRunState.TIMED_OUT, list[1].state)

            val cancelled = env.agentClient.cancelRun(AGENT_TEST_HOST, "run-01")
            assertEquals(AbelHostAgentRunState.CANCELLED, cancelled.state)
            assertEquals("AGENT_CANCELLED", cancelled.errorCode)
        }
    }

    @Test
    fun failClosedValidationRejectsBadRequestsMalformedJsonAndMapsErrors() {
        AgentRpcEnv().use { env ->
            val before = env.transport.callRequests.size
            // Empty, whitespace, NUL, and > 16384 UTF-8 byte prompts.
            listOf("", "   \n\t ", "bad\u0000prompt", "a".repeat(AGENT_MAX_PROMPT_BYTES + 1), "中".repeat(6000)).forEach { bad ->
                assertThrows(AbelTunnelException::class.java) {
                    env.agentClient.startRun(
                        AGENT_TEST_HOST,
                        AbelHostAgentRunRequest(AbelHostAgentBackend.CODEX, bad),
                    )
                }
            }
            // Invalid run_id values.
            listOf("", "a", "UPPER", "bad id", "../x", "a".repeat(49)).forEach { badId ->
                assertThrows(AbelTunnelException::class.java) {
                    env.agentClient.getStatus(AGENT_TEST_HOST, badId)
                }
                assertThrows(AbelTunnelException::class.java) {
                    env.agentClient.cancelRun(AGENT_TEST_HOST, badId)
                }
                assertThrows(AbelTunnelException::class.java) {
                    env.agentClient.startRun(
                        AGENT_TEST_HOST,
                        AbelHostAgentRunRequest(AbelHostAgentBackend.CLAUDE_CODE, "ok", runId = badId),
                    )
                }
            }
            // Out-of-range timeoutSecs & non-positive tokenBudgetLimit.
            listOf(0L, 14L, 1801L, -5L).forEach { badTimeout ->
                assertThrows(AbelTunnelException::class.java) {
                    env.agentClient.startRun(
                        AGENT_TEST_HOST,
                        AbelHostAgentRunRequest(AbelHostAgentBackend.CLAUDE_CODE, "ok", timeoutSecs = badTimeout),
                    )
                }
            }
            listOf(0L, -100L).forEach { badBudget ->
                assertThrows(AbelTunnelException::class.java) {
                    env.agentClient.startRun(
                        AGENT_TEST_HOST,
                        AbelHostAgentRunRequest(AbelHostAgentBackend.CLAUDE_CODE, "ok", tokenBudgetLimit = badBudget),
                    )
                }
            }
            assertEquals(before, env.transport.callRequests.size, "invalid requests must fail closed locally")

            // Malformed responses fail closed with INVALID_REQUEST.
            val badPayloads: List<Map<String, Any?>> = listOf(
                emptyMap(),
                sampleRunSnapshotPayload(state = "unknown_state"),
                sampleRunSnapshotPayload(events = listOf(mapOf("kind" to "session_started"))),
                sampleRunSnapshotPayload(events = listOf(mapOf("kind" to "unknown_kind"))),
                sampleRunSnapshotPayload().filterKeys { it != "usage" },
                sampleRunSnapshotPayload(readback = mapOf("status_porcelain" to "")),
                sampleRunSnapshotPayload(runId = "other-id"),
            )
            badPayloads.forEach { bad ->
                env.transport.responder = { request -> AbelRpcResponse.ok(request.requestId, bad) }
                val ex = assertThrows(AbelTunnelException::class.java) {
                    env.agentClient.getStatus(AGENT_TEST_HOST, "run-01")
                }
                assertEquals(AbelTunnelErrors.INVALID_REQUEST, ex.errorCode)
            }
            env.transport.responder = { request ->
                AbelRpcResponse.ok(request.requestId, mapOf("runs" to "not-a-list"))
            }
            assertThrows(AbelTunnelException::class.java) {
                env.agentClient.listRuns(AGENT_TEST_HOST)
            }

            // Friendly Chinese messages for every agent error code.
            val expectedFragments = mapOf(
                AbelAgentErrors.AGENT_UNAVAILABLE to "尚未启用",
                AbelAgentErrors.AGENT_INVALID_REQUEST to "请求内容无效",
                AbelAgentErrors.AGENT_DENIED to "拒绝了本次托管任务",
                AbelAgentErrors.AGENT_NOT_FOUND to "没有找到",
                AbelAgentErrors.AGENT_LIMIT_EXCEEDED to "已达上限",
                AbelAgentErrors.AGENT_INTERNAL_ERROR to "出现异常",
                AbelTunnelErrors.ESTOP_TRIGGERED to "紧急停止",
            )
            expectedFragments.forEach { (code, fragment) ->
                env.transport.responder = { request ->
                    AbelRpcResponse.error(request.requestId, code, "raw rust error")
                }
                val ex = assertThrows(AbelTunnelException::class.java) {
                    env.agentClient.listRuns(AGENT_TEST_HOST)
                }
                assertEquals(code, ex.errorCode)
                assertTrue(ex.message?.contains(fragment) == true, "code=$code message=${ex.message}")
            }
        }
    }

    @Test
    fun controllerAsyncHelpersRunAndFailClosedOnUnpairedAndEstop() {
        // Paired happy path.
        AgentControllerFixture(paired = true).use { fixture ->
            val startLatch = CountDownLatch(1)
            val startRef = AtomicReference<Result<AbelHostAgentRunSnapshot>>()
            assertTrue(
                fixture.controller.startHostAgentRun(
                    AbelHostAgentRunRequest(AbelHostAgentBackend.CLAUDE_CODE, "检查构建", runId = "run-01"),
                    emergencyStopBus = EmergencyStopBus(),
                ) { result ->
                    startRef.set(result)
                    startLatch.countDown()
                },
            )
            assertTrue(startLatch.await(5, TimeUnit.SECONDS))
            assertTrue(startRef.get().isSuccess)
            assertEquals("run-01", startRef.get().getOrThrow().runId)

            val listLatch = CountDownLatch(1)
            val listRef = AtomicReference<Result<List<AbelHostAgentRunSnapshot>>>()
            fixture.transport.responder = { request ->
                AbelRpcResponse.ok(request.requestId, mapOf("runs" to listOf(sampleRunSnapshotPayload())))
            }
            assertTrue(
                fixture.controller.listHostAgentRuns { result ->
                    listRef.set(result)
                    listLatch.countDown()
                },
            )
            assertTrue(listLatch.await(5, TimeUnit.SECONDS))
            assertEquals(1, listRef.get().getOrThrow().size)

            // ESTOP Fail-Closed.
            val killedBus = EmergencyStopBus().apply { triggerKill(EmergencyStopSource.VOICE_ESTOP) }
            val estopRef = AtomicReference<Result<AbelHostAgentRunSnapshot>>()
            val beforeCalls = fixture.transport.callRequests.size
            assertFalse(
                fixture.controller.startHostAgentRun(
                    AbelHostAgentRunRequest(AbelHostAgentBackend.CODEX, "blocked"),
                    emergencyStopBus = killedBus,
                ) { estopRef.set(it) },
            )
            assertEquals(beforeCalls, fixture.transport.callRequests.size)
            val estopErr = estopRef.get().exceptionOrNull() as AbelTunnelException
            assertEquals(AbelTunnelErrors.ESTOP_TRIGGERED, estopErr.errorCode)
        }

        // Unpaired Fail-Closed.
        AgentControllerFixture(paired = false).use { fixture ->
            val beforeCalls = fixture.transport.callRequests.size
            val ref = AtomicReference<Result<AbelHostAgentRunSnapshot>>()
            assertFalse(
                fixture.controller.fetchHostAgentStatus("run-01") { ref.set(it) },
            )
            assertEquals(beforeCalls, fixture.transport.callRequests.size)
            val err = ref.get().exceptionOrNull() as AbelTunnelException
            assertEquals(AbelTunnelErrors.PEER_UNAUTHORIZED, err.errorCode)
        }
    }

    @Test
    fun workTunnelDialogSourceObeysEyeCareAndConfirmationRules() {
        val candidates = listOf(
            File("src/main/kotlin/org/mobileagent/v2/app/remote/tunnel/AbelWorkTunnelDialog.kt"),
            File("app/src/main/kotlin/org/mobileagent/v2/app/remote/tunnel/AbelWorkTunnelDialog.kt"),
        )
        val sourceFile = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate AbelWorkTunnelDialog.kt from ${File(".").absolutePath}")
        val src = sourceFile.readText(Charsets.UTF_8)

        val forbiddenTokens = listOf(
            "Color." + "BLACK",
            "Color." + "WHITE",
            "Color." + "parseColor",
            "Web" + "View",
        )
        forbiddenTokens.forEach { token ->
            assertFalse(src.contains(token), "$token forbidden")
        }
        val pureZeroHex = "#" + "0".repeat(6)
        val pureMaxHex = "#" + "f".repeat(6)
        val argbZeroHex = "0x[0-9a-f]{2}" + "0".repeat(6)
        val argbMaxHex = "0x[0-9a-f]{2}" + "f".repeat(6)
        val pureEndpointRegex = Regex("(?i)$pureZeroHex|$pureMaxHex|$argbZeroHex|$argbMaxHex")
        assertFalse(pureEndpointRegex.containsMatchIn(src), "Pure endpoint hex literals forbidden")

        assertTrue(src.contains("MarsType.TABULAR_NUMS"), "TABULAR_NUMS required for numeric metrics")
        assertTrue(src.contains("MarsMatteSurfacePolicy"), "MarsMatteSurfacePolicy required")
        assertTrue(src.contains("showHostAgentRunConfirm"), "Human confirmation dialog required")

        val confirmIdx = src.indexOf("private fun showHostAgentRunConfirm")
        val launchIdx = src.indexOf("controller.startHostAgentRun(")
        assertTrue(confirmIdx in 1 until launchIdx, "Confirmation dialog must precede startHostAgentRun call")
    }
}
