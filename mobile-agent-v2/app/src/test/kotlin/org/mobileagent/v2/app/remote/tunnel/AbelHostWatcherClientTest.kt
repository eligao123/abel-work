package org.mobileagent.v2.app.remote.tunnel

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.proactive.HostAlertSnapshot
import org.mobileagent.v2.app.proactive.ProactiveWatcherDraft
import org.mobileagent.v2.app.proactive.ProactiveWatcherEngine
import org.mobileagent.v2.app.proactive.ProactiveWatcherStore
import org.mobileagent.v2.app.proactive.ProactiveWatcherWriteResult
import org.mobileagent.v2.app.proactive.WatcherKind
import org.mobileagent.v2.kernel.JdbcSqliteStore

private val H5C_TEST_HOST: String = "c".repeat(64)
private const val H5C_TEST_FINGERPRINT = "55667788"
private const val H5C_TEST_NOW = 1_800_000_500_000L

private fun h5cCapabilities(): HostCapabilities = HostCapabilities(
    version = "0.1.0-h5c",
    os = "linux",
    arch = "x86_64",
    supportedTiers = listOf("read_only", "dry_run", "gated"),
)

private class H5CWatcherTransport(
    @Volatile var responder: (AbelRpcRequest) -> AbelRpcResponse,
) : AbelTunnelTransport {
    val connectedEndpoints = CopyOnWriteArrayList<AbelTunnelEndpoint>()
    val callRequests = CopyOnWriteArrayList<AbelRpcRequest>()
    val estopCalls = AtomicInteger(0)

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

    override fun estop(): AbelControlResult {
        estopCalls.incrementAndGet()
        return AbelControlResult.estopTriggered(1)
    }

    override fun close() = Unit

    fun watcherRequests(toolId: String): List<AbelRpcRequest> =
        callRequests.filter { it.toolId == toolId }
}

private class H5CWatcherRpcEnv : AutoCloseable {
    val dir: File = Files.createTempDirectory("abel-host-watcher-rpc-").toFile()
    val pairedStore: PairedHostStore = PairedHostStore.inDirectory(dir)
    val transport: H5CWatcherTransport = H5CWatcherTransport {
        AbelRpcResponse.error(it.requestId, AbelTunnelErrors.INVALID_REQUEST, "unset responder")
    }
    val tunnelClient: AbelTunnelClient
    val watcherClient: AbelHostWatcherClient

    init {
        pairedStore.recordPairedHost(
            hostNodeId = H5C_TEST_HOST,
            displayLabel = "守望测试主机",
            fingerprint = H5C_TEST_FINGERPRINT,
            pairedAtEpochMs = H5C_TEST_NOW,
            capabilities = h5cCapabilities(),
        )
        tunnelClient = AbelTunnelClient(
            transport = transport,
            pairedHostStore = pairedStore,
            nowMs = { H5C_TEST_NOW },
            delayMs = { },
            developerMode = { false },
            maxRetries = 0,
        )
        tunnelClient.connectPairedHost(H5C_TEST_HOST)
        watcherClient = AbelHostWatcherClient(
            tunnelClient = tunnelClient,
            nowMs = { H5C_TEST_NOW },
            requestIdPrefix = "h5c-watcher",
        )
    }

    override fun close() {
        runCatching { tunnelClient.close() }
        dir.deleteRecursively()
    }
}

private class H5CControllerFixture : AutoCloseable {
    val root: File = Files.createTempDirectory("abel-host-watcher-controller-").toFile()
    val stateDir: File = File(root, "abel-tunnel").apply { mkdirs() }
    val pairedStore: PairedHostStore = PairedHostStore.inDirectory(stateDir)
    val transport: H5CWatcherTransport = H5CWatcherTransport { request ->
        AbelRpcResponse.ok(
            request.requestId,
            mapOf(
                "alerts" to emptyList<Any>(),
                "latest_seq" to 0L,
                "estop_triggered" to false,
            ),
        )
    }
    val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "h5c-watcher-controller-test").apply { isDaemon = true }
    }
    val controller: AbelWorkTunnelController

    init {
        pairedStore.recordPairedHost(
            hostNodeId = H5C_TEST_HOST,
            displayLabel = "守望测试主机",
            fingerprint = H5C_TEST_FINGERPRINT,
            pairedAtEpochMs = H5C_TEST_NOW,
            capabilities = h5cCapabilities(),
        )
        controller = AbelWorkTunnelController(
            pairedHostStore = pairedStore,
            transport = transport,
            nowMs = { H5C_TEST_NOW },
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

private fun watcherPayload(
    watcherId: String = "disk-check",
    title: String = "磁盘守望",
    lastRunMs: Long? = null,
): Map<String, Any?> = mapOf(
    "watcher_id" to watcherId,
    "title" to title,
    "interval_secs" to 300L,
    "enabled" to true,
    "argv" to listOf("/usr/bin/df", "-h", "/"),
    "cwd" to "/home/user",
    "notify_on_change_only" to false,
    "timeout_secs" to 20L,
    "last_run_ms" to lastRunMs,
    "next_run_ms" to H5C_TEST_NOW + 60_000L,
    "last_output_sha256" to null,
    "last_summary" to "上次检查正常",
    "last_exit_code" to 0,
    "run_count" to 4L,
    "consecutive_failures" to 0,
)

private fun alertPayload(
    seq: Long = 1L,
    watcherId: String = "disk-check",
    summary: String = "根分区使用率 95%",
    createdAtMs: Long = 9_000L,
): Map<String, Any?> = mapOf(
    "seq" to seq,
    "watcher_id" to watcherId,
    "title" to "磁盘告警",
    "summary" to summary,
    "output_sha256" to "a".repeat(64),
    "exit_code" to 2,
    "changed" to true,
    "created_ms" to createdAtMs,
)

private fun outcomePayload(
    watcherId: String = "disk-check",
    summary: String = "发现变化",
): Map<String, Any?> = mapOf(
    "watcher_id" to watcherId,
    "skipped" to false,
    "changed" to true,
    "alerted" to true,
    "alert_seq" to 7L,
    "exit_code" to 0,
    "output_sha256" to "b".repeat(64),
    "summary" to summary,
    "timed_out" to false,
    "estop_interrupted" to false,
    "consecutive_failures" to 0,
    "run_count" to 5L,
    "next_run_ms" to H5C_TEST_NOW + 120_000L,
)

private fun newHostWatcherStore(sqlite: JdbcSqliteStore): ProactiveWatcherStore =
    ProactiveWatcherStore(sqlite) { 10_000L }

private fun addHostWatcher(
    store: ProactiveWatcherStore,
    id: String,
    target: String = "",
    enabled: Boolean = true,
) {
    val result = store.upsert(
        ProactiveWatcherDraft(
            watcherId = id,
            title = "宿主机守望 $id",
            kind = WatcherKind.HOST_WATCHER,
            target = target,
            intervalMinutes = 15,
            enabled = enabled,
        ),
    )
    assertTrue(result is ProactiveWatcherWriteResult.Accepted, "expected Accepted, got $result")
}

class AbelHostWatcherClientTest {
    @Test
    fun wireProtocolReadsListsAlertsUpsertsDeletesAndRunsNow() {
        H5CWatcherRpcEnv().use { env ->
            var seenTool = ""
            env.transport.responder = { request ->
                seenTool = request.toolId
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_WATCHER_LIST -> {
                        assertEquals(EffectTier.READ_ONLY, request.effectTier)
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf(
                                "watchers" to listOf(
                                    watcherPayload("disk-check", "磁盘守望", 8_000L),
                                    watcherPayload("disk-check", "重复项应去重"),
                                ),
                                "estop_triggered" to true,
                            ),
                        )
                    }
                    AbelTunnelProtocol.TOOL_WATCHER_ALERTS -> {
                        assertEquals(EffectTier.READ_ONLY, request.effectTier)
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf(
                                "alerts" to listOf(alertPayload()),
                                "latest_seq" to 3L,
                                "estop_triggered" to false,
                            ),
                        )
                    }
                    AbelTunnelProtocol.TOOL_WATCHER_UPSERT -> {
                        assertEquals(EffectTier.GATED, request.effectTier)
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf("watcher" to watcherPayload(request.args["watcher_id"] as String)),
                        )
                    }
                    AbelTunnelProtocol.TOOL_WATCHER_DELETE -> {
                        assertEquals(EffectTier.GATED, request.effectTier)
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf("watcher_id" to request.args["watcher_id"], "deleted" to true),
                        )
                    }
                    AbelTunnelProtocol.TOOL_WATCHER_RUN_NOW -> {
                        assertEquals(EffectTier.GATED, request.effectTier)
                        AbelRpcResponse.ok(
                            request.requestId,
                            outcomePayload(request.args["watcher_id"] as String),
                        )
                    }
                    else -> error("unexpected tool ${request.toolId}")
                }
            }

            val (watchers, estop) = env.watcherClient.listWatchers(H5C_TEST_HOST)
            assertEquals(AbelTunnelProtocol.TOOL_WATCHER_LIST, seenTool)
            assertEquals(1, watchers.size)
            val watcher = watchers.single()
            assertEquals("disk-check", watcher.watcherId)
            assertEquals(300L, watcher.intervalSecs)
            assertEquals(listOf("/usr/bin/df", "-h", "/"), watcher.argv)
            assertEquals(8_000L, watcher.lastRunMs)
            assertNull(watcher.lastOutputSha256)
            assertEquals(0, watcher.lastExitCode)
            assertTrue(estop)

            val page = env.watcherClient.fetchAlerts(H5C_TEST_HOST, sinceSeq = 2L, limit = 999)
            assertEquals(3L, page.latestSeq)
            assertFalse(page.estopTriggered)
            assertEquals(1, page.alerts.size)
            assertEquals("根分区使用率 95%", page.alerts.single().summary)
            assertEquals(2, page.alerts.single().exitCode)
            val alertsRequest = env.transport.watcherRequests(AbelTunnelProtocol.TOOL_WATCHER_ALERTS).single()
            assertEquals(2L, (alertsRequest.args["since_seq"] as Number).toLong())
            assertEquals(50, alertsRequest.args["limit"])

            val upserted = env.watcherClient.upsertWatcher(
                H5C_TEST_HOST,
                AbelHostWatcherUpsertInput(
                    watcherId = "disk-check",
                    title = "  磁盘守护  ",
                    argv = listOf("/usr/bin/df", "-h", "/"),
                    cwd = "  /home/user  ",
                    intervalSecs = 300L,
                    timeoutSecs = 20L,
                    enabled = true,
                    notifyOnChangeOnly = false,
                ),
            )
            assertEquals("disk-check", upserted.watcherId)
            val upsertRequest = env.transport.watcherRequests(AbelTunnelProtocol.TOOL_WATCHER_UPSERT).single()
            assertEquals("磁盘守护", upsertRequest.args["title"])
            assertEquals("/home/user", upsertRequest.args["cwd"])
            assertEquals(300L, (upsertRequest.args["interval_secs"] as Number).toLong())
            assertEquals(20L, (upsertRequest.args["timeout_secs"] as Number).toLong())
            assertEquals(true, upsertRequest.args["enabled"])
            assertEquals(false, upsertRequest.args["notify_on_change_only"])

            // Optional fields are omitted rather than sent as null.
            env.watcherClient.upsertWatcher(
                H5C_TEST_HOST,
                AbelHostWatcherUpsertInput(
                    watcherId = "minimal",
                    title = "最小化",
                    argv = listOf("/bin/true"),
                    cwd = "/tmp",
                ),
            )
            val minimalRequest = env.transport.watcherRequests(AbelTunnelProtocol.TOOL_WATCHER_UPSERT).last()
            assertEquals("minimal", minimalRequest.args["watcher_id"])
            assertFalse(minimalRequest.args.containsKey("interval_secs"))
            assertFalse(minimalRequest.args.containsKey("enabled"))

            assertTrue(env.watcherClient.deleteWatcher(H5C_TEST_HOST, "disk-check"))
            val deleteRequest = env.transport.watcherRequests(AbelTunnelProtocol.TOOL_WATCHER_DELETE).single()
            assertEquals("disk-check", deleteRequest.args["watcher_id"])

            val outcome = env.watcherClient.runNow(H5C_TEST_HOST, "disk-check")
            assertEquals("disk-check", outcome.watcherId)
            assertTrue(outcome.changed)
            assertTrue(outcome.alerted)
            assertEquals(7L, outcome.alertSeq)
            assertEquals("发现变化", outcome.summary)
            assertEquals(5L, outcome.runCount)
            val runRequest = env.transport.watcherRequests(AbelTunnelProtocol.TOOL_WATCHER_RUN_NOW).single()
            assertEquals("disk-check", runRequest.args["watcher_id"])
        }
    }

    @Test
    fun failClosedValidationRejectsBadInputsAndMalformedResponses() {
        H5CWatcherRpcEnv().use { env ->
            val before = env.transport.callRequests.size
            listOf("", "a", "UPPER", "bad id", "a".repeat(49), "中文").forEach { badId ->
                assertThrows(AbelTunnelException::class.java) {
                    env.watcherClient.deleteWatcher(H5C_TEST_HOST, badId)
                }
            }
            assertThrows(AbelTunnelException::class.java) {
                env.watcherClient.upsertWatcher(
                    H5C_TEST_HOST,
                    AbelHostWatcherUpsertInput("ok-id", "标题", emptyList(), "/tmp"),
                )
            }
            assertThrows(AbelTunnelException::class.java) {
                env.watcherClient.upsertWatcher(
                    H5C_TEST_HOST,
                    AbelHostWatcherUpsertInput("ok-id", "标题", listOf("   "), "/tmp"),
                )
            }
            assertThrows(AbelTunnelException::class.java) {
                env.watcherClient.upsertWatcher(
                    H5C_TEST_HOST,
                    AbelHostWatcherUpsertInput("ok-id", "标题", listOf("/bin/true"), "  "),
                )
            }
            assertThrows(AbelTunnelException::class.java) {
                env.watcherClient.upsertWatcher(
                    H5C_TEST_HOST,
                    AbelHostWatcherUpsertInput("ok-id", "  ", listOf("/bin/true"), "/tmp"),
                )
            }
            assertEquals(before, env.transport.callRequests.size, "invalid input must not reach the host")

            // Malformed payloads fail closed with INVALID_REQUEST.
            listOf<Pair<(AbelHostWatcherClient) -> Unit, (AbelRpcRequest) -> AbelRpcResponse>>(
                Pair(
                    { it.listWatchers(H5C_TEST_HOST) },
                    { request ->
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf("watchers" to "not-a-list", "estop_triggered" to false),
                        )
                    },
                ),
                Pair(
                    { it.listWatchers(H5C_TEST_HOST) },
                    { request ->
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf("watchers" to listOf(mapOf("watcher_id" to "disk-check"))),
                        )
                    },
                ),
                Pair(
                    { it.fetchAlerts(H5C_TEST_HOST) },
                    { request ->
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf("alerts" to emptyList<Any>(), "latest_seq" to 0L),
                        )
                    },
                ),
                Pair(
                    { it.fetchAlerts(H5C_TEST_HOST) },
                    { request ->
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf(
                                "alerts" to listOf(alertPayload(seq = -1L)),
                                "latest_seq" to 0L,
                                "estop_triggered" to false,
                            ),
                        )
                    },
                ),
                Pair(
                    {
                        it.upsertWatcher(
                            H5C_TEST_HOST,
                            AbelHostWatcherUpsertInput("disk-check", "标题", listOf("/bin/true"), "/tmp"),
                        )
                    },
                    { request -> AbelRpcResponse.ok(request.requestId, emptyMap<String, Any?>()) },
                ),
                Pair(
                    { it.deleteWatcher(H5C_TEST_HOST, "disk-check") },
                    { request -> AbelRpcResponse.ok(request.requestId, mapOf("watcher_id" to "disk-check")) },
                ),
                Pair(
                    { it.deleteWatcher(H5C_TEST_HOST, "disk-check") },
                    { request ->
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf("watcher_id" to "other-id", "deleted" to true),
                        )
                    },
                ),
                Pair(
                    { it.runNow(H5C_TEST_HOST, "disk-check") },
                    { request ->
                        AbelRpcResponse.ok(
                            request.requestId,
                            outcomePayload(watcherId = "other-id"),
                        )
                    },
                ),
                Pair(
                    { it.runNow(H5C_TEST_HOST, "disk-check") },
                    { request ->
                        AbelRpcResponse.ok(
                            request.requestId,
                            outcomePayload().filterKeys { it != "summary" },
                        )
                    },
                ),
            ).forEach { (call, response) ->
                env.transport.responder = response
                val error = assertThrows(AbelTunnelException::class.java) { call(env.watcherClient) }
                assertEquals(AbelTunnelErrors.INVALID_REQUEST, error.errorCode)
            }
        }
    }

    @Test
    fun watcherErrorsMapToReadableChineseMessages() {
        H5CWatcherRpcEnv().use { env ->
            val expected = mapOf(
                AbelWatcherErrors.WATCHER_UNAVAILABLE to "尚未启用",
                AbelWatcherErrors.WATCHER_INVALID_REQUEST to "请求内容无效",
                AbelWatcherErrors.WATCHER_DENIED to "拒绝了该守望操作",
                AbelWatcherErrors.WATCHER_NOT_FOUND to "没有找到",
                AbelWatcherErrors.WATCHER_LIMIT_EXCEEDED to "数量已达上限",
                AbelWatcherErrors.WATCHER_BUSY to "正在运行",
            )
            expected.forEach { (code, fragment) ->
                env.transport.responder = { request ->
                    AbelRpcResponse.error(request.requestId, code, "raw host message")
                }
                val error = assertThrows(AbelTunnelException::class.java) {
                    env.watcherClient.listWatchers(H5C_TEST_HOST)
                }
                assertEquals(code, error.errorCode)
                assertTrue(error.message?.contains(fragment) == true, "code=$code message=${error.message}")
            }
        }
    }

    @Test
    fun syncHostWatcherAlertsMatchesTargetsDedupesAndAdvancesCursorMonotonically() {
        H5CControllerFixture().use { fixture ->
            JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
                val store = newHostWatcherStore(sqlite)
                val busy = EmergencyStopBus()
                val engine = ProactiveWatcherEngine(store = store, emergencyStopBus = busy, nowMs = { 10_000L })
                addHostWatcher(store, "host-target", target = "disk-check")
                addHostWatcher(store, "host-wild", target = "")
                addHostWatcher(store, "host-off", target = "disk-check", enabled = false)
                val remind = store.upsert(
                    ProactiveWatcherDraft(
                        watcherId = "remind",
                        title = "提醒",
                        kind = WatcherKind.REMINDER,
                        target = "disk-check",
                        intervalMinutes = 15,
                    ),
                )
                assertTrue(remind is ProactiveWatcherWriteResult.Accepted)

                val sinceSeqs = mutableListOf<Long>()
                var call = 0
                fixture.transport.responder = { request ->
                    assertEquals(AbelTunnelProtocol.TOOL_WATCHER_ALERTS, request.toolId)
                    sinceSeqs += (request.args["since_seq"] as Number).toLong()
                    call += 1
                    when (call) {
                        1 -> AbelRpcResponse.ok(
                            request.requestId,
                            mapOf(
                                "alerts" to listOf(
                                    alertPayload(seq = 1L, watcherId = "disk-check"),
                                    alertPayload(
                                        seq = 2L,
                                        watcherId = "other-watch",
                                        summary = "服务已停止",
                                        createdAtMs = 9_500L,
                                    ),
                                ),
                                "latest_seq" to 2L,
                                "estop_triggered" to false,
                            ),
                        )
                        2 -> AbelRpcResponse.ok(
                            request.requestId,
                            mapOf(
                                "alerts" to listOf(alertPayload(seq = 1L, watcherId = "disk-check")),
                                "latest_seq" to 1L,
                                "estop_triggered" to false,
                            ),
                        )
                        else -> AbelRpcResponse.ok(
                            request.requestId,
                            mapOf(
                                "alerts" to emptyList<Any>(),
                                "latest_seq" to 2L,
                                "estop_triggered" to false,
                            ),
                        )
                    }
                }

                assertEquals(3, fixture.controller.syncHostWatcherAlerts(engine, busy))
                val firstAlerts = store.listAlerts(20)
                assertEquals(3, firstAlerts.size)
                assertEquals(1, firstAlerts.count { it.watcherId == "host-target" })
                assertEquals(2, firstAlerts.count { it.watcherId == "host-wild" })
                assertEquals(0, firstAlerts.count { it.watcherId == "host-off" })
                assertEquals(0, firstAlerts.count { it.watcherId == "remind" })

                // Duplicate seq is deduped and a stale latest_seq never moves the cursor backwards.
                assertEquals(0, fixture.controller.syncHostWatcherAlerts(engine, busy))
                assertEquals(3, store.listAlerts(20).size)
                assertEquals(0, fixture.controller.syncHostWatcherAlerts(engine, busy))
                assertEquals(listOf(0L, 2L, 2L), sinceSeqs)
                assertTrue(fixture.transport.watcherRequests(AbelTunnelProtocol.TOOL_WATCHER_ALERTS).size == 3)
            }
        }
    }

    @Test
    fun syncHostWatcherAlertsSkipsOnEmergencyStopAndDoesNotAdvanceOnFailure() {
        H5CControllerFixture().use { fixture ->
            JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
                val store = newHostWatcherStore(sqlite)
                addHostWatcher(store, "host-any", target = "")
                val engine = ProactiveWatcherEngine(store = store, nowMs = { 10_000L })
                val beforeCalls = fixture.transport.watcherRequests(AbelTunnelProtocol.TOOL_WATCHER_ALERTS).size
                val busy = EmergencyStopBus()
                busy.triggerKill(EmergencyStopSource.VOICE_ESTOP)
                assertEquals(0, fixture.controller.syncHostWatcherAlerts(engine, busy))
                assertEquals(
                    beforeCalls,
                    fixture.transport.watcherRequests(AbelTunnelProtocol.TOOL_WATCHER_ALERTS).size,
                )
                assertEquals(0, store.listAlerts(20).size)

                // Failure on fetch propagates but leaves the per-host cursor at zero.
                val sinceSeqs = mutableListOf<Long>()
                var failFirst = true
                fixture.transport.responder = { request ->
                    sinceSeqs += (request.args["since_seq"] as Number).toLong()
                    if (failFirst) {
                        failFirst = false
                        AbelRpcResponse.error(
                            request.requestId,
                            AbelWatcherErrors.WATCHER_UNAVAILABLE,
                            "scheduler disabled",
                        )
                    } else {
                        AbelRpcResponse.ok(
                            request.requestId,
                            mapOf(
                                "alerts" to listOf(alertPayload(seq = 5L)),
                                "latest_seq" to 5L,
                                "estop_triggered" to false,
                            ),
                        )
                    }
                }
                val error = assertThrows(AbelTunnelException::class.java) {
                    fixture.controller.syncHostWatcherAlerts(engine, EmergencyStopBus())
                }
                assertEquals(AbelWatcherErrors.WATCHER_UNAVAILABLE, error.errorCode)
                assertEquals(0, store.listAlerts(20).size)

                assertEquals(1, fixture.controller.syncHostWatcherAlerts(engine, EmergencyStopBus()))
                assertEquals(listOf(0L, 0L), sinceSeqs)
                assertEquals(1, store.listAlerts(20).size)

                fixture.transport.responder = { request ->
                    sinceSeqs += (request.args["since_seq"] as Number).toLong()
                    AbelRpcResponse.ok(
                        request.requestId,
                        mapOf("alerts" to emptyList<Any>(), "latest_seq" to 5L, "estop_triggered" to false),
                    )
                }
                assertEquals(0, fixture.controller.syncHostWatcherAlerts(engine, EmergencyStopBus()))
                assertEquals(listOf(0L, 0L, 5L), sinceSeqs)
            }
        }
    }

    @Test
    fun bridgeInstallsAndUninstallsControllerSafely() {
        H5CControllerFixture().use { fixture ->
            JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
                val store = newHostWatcherStore(sqlite)
                addHostWatcher(store, "host-any", target = "")
                val engine = ProactiveWatcherEngine(store = store, nowMs = { 10_000L })
                fixture.transport.responder = { request ->
                    AbelRpcResponse.ok(
                        request.requestId,
                        mapOf(
                            "alerts" to listOf(alertPayload(seq = 1L)),
                            "latest_seq" to 1L,
                            "estop_triggered" to false,
                        ),
                    )
                }
                assertEquals(1, AbelHostWatcherBridge.syncHostAlertsIfConnected(engine))
                AbelHostWatcherBridge.uninstall(fixture.controller)
                assertEquals(0, AbelHostWatcherBridge.syncHostAlertsIfConnected(engine))
                AbelHostWatcherBridge.install(fixture.controller)
                assertEquals(0, AbelHostWatcherBridge.syncHostAlertsIfConnected(engine))
                // Avoid leaking stale global bridge state if the fixture close path is skipped.
                fixture.controller.close()
                assertEquals(0, AbelHostWatcherBridge.syncHostAlertsIfConnected(engine))
            }
        }
    }
}