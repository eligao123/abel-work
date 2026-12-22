package org.mobileagent.v2.app.ops

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.app.DeceptiveBillingGuard
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.ops.MarsOpsDiagnosticsUploader.ErrorKind
import org.mobileagent.v2.app.ops.MarsOpsDiagnosticsUploader.Result
import org.mobileagent.v2.app.world.TaskPlanSlice
import org.mobileagent.v2.app.world.WorldTransitionCasStore
import org.mobileagent.v2.app.world.WorldTransitionRecord
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.LedgerState
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.RiskLevel
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MarsOpsDiagnosticsUploaderTest {
    @BeforeEach
    @AfterEach
    fun clearLogs() = MarsDiagLog.clearBufferForTesting()

    @Test
    fun uploadsRealSqliteRowsAndBufferedLogsWithBackendFieldNames() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val audit = AuditLogStore(sqlite)
            val world = WorldTransitionCasStore(sqlite)
            audit.append(step("running", 2, 20, LedgerState.EXECUTED), sessionStatus = "running", actionExecuted = false)
            audit.append(
                step("failed", 1, 10, null), sessionStatus = "FAILED", actionExecuted = true,
                summary = "Session note $TOKEN",
            )
            world.append(transition("running"))
            world.append(transition("failed").copy(stepIndex = 2))
            MarsDiagLog.stallAskUser("NO_PROGRESS", 4, false)
            MarsDiagLog.mode1UncaughtFailure("IllegalStateException", 1, "FAILED")

            val requests = LinkedBlockingQueue<Request>()
            withServer({ exchange ->
                requests.add(Request(
                    exchange.requestMethod,
                    exchange.requestURI.path,
                    exchange.requestHeader("X-Mars-Ops-Token"),
                    exchange.requestHeader("Content-Length"),
                    exchange.requestHeader("Transfer-Encoding"),
                    exchange.requestHeader("Content-Type"),
                    exchange.requestBody.use { it.readBytes() },
                ))
                exchange.respond(
                    201,
                    """{"ok":true,"report":{"id":42,"session_count":2,"step_count":2,"transition_count":2,"diag_line_count":2}}""",
                )
            }) { baseUrl ->
                assertEquals(
                    Result.Success(42, 2, 2, 2, 2),
                    uploader(audit, world).upload("$baseUrl///", "  $TOKEN  ", "回归测试 $TOKEN"),
                )
            }

            val request = checkNotNull(requests.poll(1, TimeUnit.SECONDS))
            assertEquals("POST", request.method)
            assertEquals("/api/v1/diagnostics/upload", request.path)
            assertEquals(TOKEN, request.token)
            assertEquals(request.body.size.toString(), request.contentLength)
            assertEquals(null, request.transferEncoding)
            assertEquals("application/json; charset=utf-8", request.contentType)
            val body = request.body.toString(Charsets.UTF_8)
            assertFalse(body.contains(TOKEN))
            val payload = StrictJsonCodec().parseObject(body)
            val expectedMetadata = mapOf(
                "created_at_ms" to 1234, "source" to "app_upload", "device_serial" to "", "device_model" to "Test Device",
                "package_name" to "org.example.mars", "app_flavor" to "standard", "version_code" to 7,
                "version_name" to "1.2.3", "git_sha" to "",
                "summary" to "2 sessions, 2 steps, 2 transitions, 2 diag lines\n回归测试 [已脱敏]",
                "error_summary" to "1 failed sessions",
            )
            assertEquals(expectedMetadata.keys + setOf("sessions", "steps", "transitions", "diag_lines"), payload.keys)
            assertRow(expectedMetadata, payload.filterKeys { it in expectedMetadata })

            val sessions = payload.rows("sessions")
            assertEquals(listOf("running", "failed"), sessions.map { it["session_id"] })
            assertRow(mapOf(
                "session_id" to "failed", "timestamp_ms" to 10, "package_name" to "org.example.target",
                "steps" to 1, "executed_actions" to 1, "status" to "FAILED", "summary" to "Session note [已脱敏]",
                "started_at_ms" to 10, "ended_at_ms" to 10,
            ), sessions[1])

            val steps = payload.rows("steps")
            assertRow(mapOf(
                "session_id" to "failed", "step" to 1, "timestamp_ms" to 10, "package_name" to "org.example.target",
                "raw_bytes" to 900, "dehydrated_bytes" to 240, "gate1_status" to "PASS", "gate1_ms" to 3,
                "slow_brain_called" to 1, "prompt_tokens" to 17, "completion_tokens" to 8, "gate2_status" to "PASS",
                "risk_level" to "L2_HIGH", "action_id" to "action-1", "ledger_state" to null, "detail" to "fixture detail",
                "executed" to 1, "action_summary" to "BACK",
            ), steps[0])
            assertEquals("running", steps[1]["session_id"])
            assertEquals("EXECUTED", steps[1]["ledger_state"])
            assertEquals(0, (steps[1]["executed"] as StrictJsonCodec.JsonNumber).asIntOrNull())

            val transitions = payload.rows("transitions")
            assertEquals(listOf("running", "failed"), transitions.map { it["session_id"] })
            assertRow(mapOf(
                "seq" to 1, "session_id" to "running", "task_id" to "test-task", "step_index" to 1, "recorded_at_ms" to 50,
                "plan_goal_summary" to "查看清单", "active_step_title" to "打开页面", "before_package" to "org.example.target",
                "before_node_count" to null, "before_ui_summary" to null, "action_kind" to "TAP", "action_target_summary" to null,
                "gate1_status" to "PASS", "gate2_status" to null, "risk_level" to null, "prompt_tokens" to null,
                "completion_tokens" to null, "after_package" to "org.example.next", "after_node_count" to null,
                "after_ui_summary" to null, "outcome_code" to "SUCCESS", "surface_changed" to 1, "package_changed" to 1,
                "transition_delta_summary" to "pkg:org.example.target->org.example.next", "tainted" to 0,
            ), transitions[0])

            val logs = payload.rows("diag_lines")
            assertEquals(listOf("ASK_USER", "UNCAUGHT_FAILURE"), logs.map { it["event"] })
            assertEquals(listOf("I", "W"), logs.map { it["level"] })
            assertEquals(setOf("ts", "level", "tag", "event", "message"), logs[0].keys)
            assertEquals("StallGuard", logs[0]["tag"])
            assertEquals("event=ASK_USER reason=NO_PROGRESS window=4 hasShortfall=false", logs[0]["message"])
            assertTrue(TIMESTAMP.matches(logs[0]["ts"] as String))
        }
    }

    @Test
    fun exportQueriesFilterDeduplicateAndCapRowsInOrder() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val audit = AuditLogStore(sqlite)
            val world = WorldTransitionCasStore(sqlite)
            audit.append(step("selected", 1, 20, null), actionExecuted = false)
            audit.append(step("other", 1, 1, null), actionExecuted = true)
            audit.append(step("selected", 2, 10, null), actionExecuted = true)
            world.append(transition("other"))
            world.append(transition("selected"))
            world.append(transition("selected").copy(stepIndex = 2))
            val ids = listOf("selected", "selected", "", "  ")

            assertEquals(listOf(2, 1), audit.exportStepsForSessions(ids).map { it.record.step })
            assertTrue(audit.exportStepsForSessions(ids, 1).single().executed)
            assertEquals(listOf(3L), world.listForSessions(ids, 1).map { it.seq })
            assertTrue(audit.exportStepsForSessions(listOf(" ")).isEmpty())
            assertTrue(world.listForSessions(emptyList()).isEmpty())
            assertTrue(audit.exportStepsForSessions(ids, 0).isEmpty())
            assertTrue(world.listForSessions(ids, 0).isEmpty())
            assertThrows(IllegalArgumentException::class.java) { audit.exportStepsForSessions(ids, -1) }
            assertThrows(IllegalArgumentException::class.java) { world.listForSessions(ids, -1) }
        }
    }

    @Test
    fun blocksInvalidConfigurationAndOversizedUtf8PayloadBeforeSending() {
        withEmptyStores { audit, world ->
            val connections = AtomicInteger()
            withServer({ exchange ->
                connections.incrementAndGet()
                exchange.respond(500, "unexpected")
            }) { baseUrl ->
                val uploader = uploader(audit, world)
                assertFailure(ErrorKind.INVALID_TOKEN, null, uploader.upload(baseUrl, null))
                assertFailure(ErrorKind.INVALID_TOKEN, null, uploader.upload(baseUrl, " \t "))
                assertFailure(ErrorKind.INVALID_TOKEN, null, uploader.upload(baseUrl, "header\r\nbad"))
                assertFailure(ErrorKind.INVALID_URL, null, uploader.upload(baseUrl.replace("127.0.0.1", "127.0.0.2"), TOKEN))
                assertFailure(ErrorKind.PAYLOAD_TOO_LARGE, null, uploader(audit, world, 1024).upload(baseUrl, TOKEN, "注".repeat(500)))
            }
            assertEquals(0, connections.get())
        }
    }

    @Test
    fun rejectsRedirectWithoutContactingTheTarget() {
        withEmptyStores { audit, world ->
            val forwarded = AtomicInteger()
            withServer({ exchange ->
                forwarded.incrementAndGet()
                exchange.respond(500, "unexpected")
            }) { target ->
                withServer({ exchange ->
                    exchange.addResponseHeader("Location", "$target/leak")
                    exchange.respond(302, TOKEN)
                }) { origin ->
                    assertFailure(ErrorKind.REDIRECT_REJECTED, 302, uploader(audit, world).upload(origin, TOKEN))
                }
            }
            assertEquals(0, forwarded.get())
        }
    }

    @Test
    fun returnsSafeHttpErrorsAndRejectsInvalidOrOversizedSuccessResponses() {
        withEmptyStores { audit, world ->
            val uploader = uploader(audit, world)
            val responses = listOf(
                Triple(401, TOKEN, ErrorKind.UNAUTHORIZED),
                Triple(413, TOKEN, ErrorKind.SERVER_PAYLOAD_TOO_LARGE),
                Triple(500, TOKEN, ErrorKind.HTTP_ERROR),
                Triple(400, TOKEN, ErrorKind.HTTP_ERROR),
                Triple(200, """{"ok":true}""", ErrorKind.HTTP_ERROR),
                Triple(201, "invalid response $TOKEN", ErrorKind.INVALID_RESPONSE),
                Triple(201, """{"ok":true,"report":{"id":0}}""", ErrorKind.INVALID_RESPONSE),
                Triple(201, """{"ok":false,"report":{"id":42}}""", ErrorKind.INVALID_RESPONSE),
                Triple(201, " ".repeat(1024 * 1024 + 1), ErrorKind.INVALID_RESPONSE),
            )
            for ((status, body, kind) in responses) {
                withServer({ it.respond(status, body) }) { baseUrl ->
                    assertFailure(kind, status, uploader.upload(baseUrl, TOKEN))
                }
            }
        }
    }

    @Test
    fun bufferKeepsOnlyTheNewestEntriesAndPreservesLevelEventAndMessage() {
        repeat(505) { MarsDiagLog.stallAskUser("FIXTURE", it, false) }
        MarsDiagLog.mode1UncaughtFailure("IllegalStateException", 1, "FAILED")
        MarsDiagLog.deceptiveBillingBlocked(DeceptiveBillingGuard.Risk.RENEWAL, true)
        val entries = MarsDiagLog.recentEntries()
        assertEquals(500, entries.size)
        assertEquals("event=ASK_USER reason=FIXTURE window=7 hasShortfall=false", entries.first().message)
        assertEquals(listOf("I", "W", "I"), entries.takeLast(3).map { it.level })
        assertEquals(listOf("ASK_USER", "UNCAUGHT_FAILURE", ""), entries.takeLast(3).map { it.event })
        assertEquals(entries.takeLast(3), MarsDiagLog.recentEntries(3))
        assertTrue(MarsDiagLog.recentEntries(0).isEmpty())
        MarsDiagLog.clearBufferForTesting()
        assertTrue(MarsDiagLog.recentEntries().isEmpty())
        assertEquals(500, entries.size)
    }

    private fun uploader(audit: AuditLogStore, world: WorldTransitionCasStore, maxBytes: Int = 8 * 1024 * 1024) =
        MarsOpsDiagnosticsUploader(
            audit, world, MarsOpsDiagnosticsUploader.AppMetadata("Test Device", "org.example.mars", "standard", 7, "1.2.3"),
            maxPayloadBytes = maxBytes,
            nowMillis = { 1234L },
        )

    private fun withEmptyStores(test: (AuditLogStore, WorldTransitionCasStore) -> Unit) {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { test(AuditLogStore(it), WorldTransitionCasStore(it)) }
    }

    // AGP compiles Kotlin tests against the Android boot classpath. Load jdk.httpserver
    // through its public API at runtime, where the test JVM has the module.
    private fun withServer(handler: (LoopbackExchange) -> Unit, test: (String) -> Unit) {
        val serverClass = Class.forName("com.sun.net.httpserver.HttpServer")
        val handlerClass = Class.forName("com.sun.net.httpserver.HttpHandler")
        val server = serverClass.getMethod("create", InetSocketAddress::class.java, Int::class.java)
            .invoke(null, InetSocketAddress("127.0.0.1", 0), 0)
        val contextHandler = Proxy.newProxyInstance(handlerClass.classLoader, arrayOf(handlerClass)) { _, method, args ->
            check(method.name == "handle")
            LoopbackExchange(args.single()).use(handler)
            null
        }
        try {
            serverClass.getMethod("createContext", String::class.java, handlerClass).invoke(server, "/", contextHandler)
            serverClass.getMethod("start").invoke(server)
            val address = serverClass.getMethod("getAddress").invoke(server) as InetSocketAddress
            test("http://127.0.0.1:${address.port}")
        } finally {
            serverClass.getMethod("stop", Int::class.java).invoke(server, 0)
        }
    }

    private class LoopbackExchange(private val exchange: Any) : AutoCloseable {
        private val api = Class.forName("com.sun.net.httpserver.HttpExchange")
        private val headersApi = Class.forName("com.sun.net.httpserver.Headers")
        val requestMethod: String get() = api.getMethod("getRequestMethod").invoke(exchange) as String
        val requestURI: URI get() = api.getMethod("getRequestURI").invoke(exchange) as URI
        val requestBody: InputStream get() = api.getMethod("getRequestBody").invoke(exchange) as InputStream

        fun requestHeader(name: String): String? {
            val headers = api.getMethod("getRequestHeaders").invoke(exchange)
            return headersApi.getMethod("getFirst", String::class.java).invoke(headers, name) as String?
        }

        fun addResponseHeader(name: String, value: String) {
            val headers = api.getMethod("getResponseHeaders").invoke(exchange)
            headersApi.getMethod("add", String::class.java, String::class.java).invoke(headers, name, value)
        }

        fun respond(status: Int, message: String) {
            val bytes = message.toByteArray(Charsets.UTF_8)
            api.getMethod("sendResponseHeaders", Int::class.java, Long::class.java)
                .invoke(exchange, status, bytes.size.toLong())
            val body = api.getMethod("getResponseBody").invoke(exchange) as OutputStream
            body.use { it.write(bytes) }
        }

        override fun close() {
            api.getMethod("close").invoke(exchange)
        }
    }

    private fun assertFailure(kind: ErrorKind, status: Int?, result: Result) {
        val failure = result as Result.Failure
        assertEquals(kind, failure.kind)
        assertEquals(status, failure.httpStatus)
        assertTrue(failure.message.any { it in '\u4e00'..'\u9fff' })
        assertFalse(failure.message.contains(TOKEN))
        assertFalse(failure.toString().contains(TOKEN))
    }

    private fun assertRow(expected: Map<String, Any?>, actual: Map<*, *>) {
        val normalized = actual.mapValues { (_, value) ->
            if (value is StrictJsonCodec.JsonNumber) value.asIntOrNull() else value
        }
        assertEquals(expected, normalized)
    }

    private fun Map<String, Any?>.rows(key: String) = (get(key) as List<*>).map { it as Map<*, *> }

    private fun step(session: String, step: Int, timestamp: Long, state: LedgerState?) = AuditLogStore.Record(
        session, step, timestamp, "org.example.target", 900, 240, "PASS", 3, true,
        promptTokens = 17, completionTokens = 8, gate2Status = "PASS", riskLevel = RiskLevel.L2_HIGH,
        actionId = "action-1", actionSpecHash = "not-in-wire-schema", attestationTier = "TEE",
        ledgerState = state, detail = "fixture detail", actionSummary = "BACK",
    )

    private fun transition(session: String) = WorldTransitionRecord(
        session, "test-task", 1, 50, 60, "SUCCESS",
        taskPlan = TaskPlanSlice(planGoalSummary = "查看清单", activeStepTitle = "打开页面"),
        beforePackage = "org.example.target", actionKind = "TAP", gate1Status = "PASS", afterPackage = "org.example.next",
    )

    private data class Request(
        val method: String,
        val path: String,
        val token: String?,
        val contentLength: String?,
        val transferEncoding: String?,
        val contentType: String?,
        val body: ByteArray,
    )

    companion object {
        private const val TOKEN = "synthetic-diagnostics-token-012345"
        private val TIMESTAMP = Regex("""\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}""")
    }
}
