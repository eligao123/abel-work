package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HttpRemoteMarsNodeTaskClientTest {
    private val servers = mutableListOf<TestHttpServer>()
    private val clients = mutableListOf<HttpRemoteMarsNodeTaskClient>()

    @AfterEach
    fun tearDown() {
        clients.forEach(HttpRemoteMarsNodeTaskClient::close)
        servers.forEach(TestHttpServer::close)
    }

    @Test
    fun healthAndCommandSubmissionUseCorrectAuthAndPayload() {
        val requests = CopyOnWriteArrayList<Request>()
        val server = server { request ->
            requests += request
            when (request.path) {
                "/healthz" -> Response.json(200, "{\"status\":\"ok\"}")
                "/v1/tasks" -> {
                    assertTrue(request.body.contains("\"command\":[\"cargo\",\"test\"]"))
                    assertTrue(request.body.contains("\"workspace\":\"/repo\""))
                    assertTrue(request.body.contains("\"ask_user\":\"Continue?\""))
                    Response.json(202, "{\"task_id\":\"task-1\",\"status\":\"QUEUED\"}")
                }
                else -> Response.json(404, "{}")
            }
        }
        val client = client(server)
        assertTrue(client.checkHealth())
        assertEquals("task-1", client.submitTask(listOf("cargo", "test"), "/repo", "Continue?"))
        assertEquals("GET", requests[0].method)
        assertEquals("/healthz", requests[0].path)
        assertFalse("authorization" in requests[0].headers)
        assertTrue(requests[1].headers["authorization"] == "Bearer fixture-shared-key")
    }

    @Test
    fun plannedCommandReachesDaemonOnlyAfterConfirmingTheSavedPreview() {
        val server = server { request ->
            when (request.path) {
                "/v1/tasks" -> Response.json(202, """{"task_id":"task-confirmed"}""")
                "/v1/tasks/task-confirmed/events?last_seq=0" -> Response.sse(
                    "id: 1\nevent: PROGRESS\ndata: " +
                        """{"type":"PROGRESS","task_id":"task-confirmed","seq":1,"timestamp_ms":1234,"payload":{"message":"running"},"sha256":"digest"}""" +
                        "\n\n",
                )
                else -> Response.json(404, "{}")
            }
        }
        val config = RemoteNodeConnectionConfig(true, "http://127.0.0.1:${server.port}", "fixture-shared-key")
        val generation = Any()
        val planner = RemoteAuditedCommandPlanner()
        val result = planner.plan("列出文件") { _, _ ->
            """{"command":["ls","-la"],"workspace":"repo","summary":"列出文件"}"""
        }
        val plan = (result as RemoteAuditedCommandPlanner.Result.Ready).plan
        val drafts = RemoteAuditedCommandDrafts(nowMs = { 0L })
        val draft = drafts.begin("chat", config, generation)
        val backend = RemoteProjectExecutionBackend(requireNotNull(config.validatedTarget()), client(server))
        val received = CountDownLatch(1)
        val events = CopyOnWriteArrayList<MappedRemoteNodeEvent>()
        assertNull(drafts.confirm("chat", draft.code, config, generation, draft.messageId))
        assertTrue(drafts.publish("chat", draft, plan) { true })
        assertTrue(server.requests.isEmpty())
        val submission = requireNotNull(drafts.confirm("chat", draft.code, config, generation, draft.messageId))
        var accepted = false
        val started = backend.startTrackedCommand(
            submission.plan.command, submission.plan.workspace, submission.plan.askUser, { true }, config.bearerToken,
            onAccepted = { taskId -> accepted = taskId.isNotBlank() },
        ) { event ->
            events += event
            received.countDown()
        }
        drafts.finish(submission, accepted)
        assertTrue(accepted)
        assertTrue(started)
        assertNull(drafts.confirm("chat", draft.code, config, generation))
        assertTrue(received.await(2, TimeUnit.SECONDS))
        val submit = server.requests.first()
        assertEquals("POST", submit.method)
        assertEquals("/v1/tasks", submit.path)
        assertTrue(submit.headers["authorization"] == "Bearer fixture-shared-key")
        assertEquals("""{"command":["ls","-la"],"workspace":"repo"}""", submit.body)
        assertEquals("running", (events.single() as MappedRemoteNodeEvent.Progress).message)
    }

    @Test
    fun unauthorizedResponsesAreReportedWithoutExposingToken() {
        val server = server { request ->
            if (request.path == "/healthz") Response.json(200, "{}")
            else Response.json(401, "{\"error\":\"unauthorized\"}")
        }
        val client = client(server)
        assertTrue(client.checkHealth())
        assertFalse(client.checkAuthentication())
        val error = assertThrows(RemoteMarsNodeHttpException::class.java) {
            client.submitTask(listOf("echo", "hello"))
        }
        assertFalse(error.message.orEmpty().contains("fixture-shared-key"))
    }

    @Test
    fun statusAndSseFramesParseAndResumeFromLastSequence() {
        val observed = CountDownLatch(1)
        val frame = """{"type":"PROGRESS","task_id":"task-2","seq":8,"timestamp_ms":1234,"payload":{"message":"running"},"sha256":"digest"}"""
        val server = server { request ->
            when (request.path) {
                "/v1/tasks/task-2" -> Response.json(200, "{\"task_id\":\"task-2\",\"status\":\"EXECUTING\"}")
                "/v1/tasks/task-2/events?last_seq=7" -> {
                    assertEquals("7", request.headers["last-event-id"])
                    observed.countDown()
                    Response.sse("id: 8\nevent: PROGRESS\ndata: $frame\n\n")
                }
                else -> Response.json(404, "{}")
            }
        }
        val client = client(server)
        assertEquals(RemoteNodeTaskStatus.EXECUTING, client.getTaskStatus("task-2"))
        val received = CountDownLatch(1)
        val frames = CopyOnWriteArrayList<RemoteNodeEventFrame>()
        client.streamEvents("task-2", 7) { frames += it; received.countDown() }
        assertTrue(observed.await(2, TimeUnit.SECONDS))
        assertTrue(received.await(2, TimeUnit.SECONDS))
        assertEquals(8L, frames.single().seq)
        assertEquals("task-2", frames.single().taskId)
        assertEquals("{\"message\":\"running\"}", frames.single().payloadJson)
    }

    @Test
    fun brokenStreamResumesWithLastDeliveredSequenceAndStopsAtTerminalFrame() {
        val attempts = AtomicInteger()
        val unexpectedRetry = CountDownLatch(1)
        val server = server { request ->
            when {
                "/events?" !in request.path -> Response.json(404, "{}")
                attempts.incrementAndGet() == 1 -> Response.sse(
                    event(1) + event(2) + event(3).dropLast(1),
                    truncated = true,
                )
                attempts.get() == 2 -> Response.sse(event(1) + event(2) + event(3, "ARTIFACT") + event(4))
                else -> {
                    unexpectedRetry.countDown()
                    Response.json(404, "{}")
                }
            }
        }
        val frames = CopyOnWriteArrayList<RemoteNodeEventFrame>()
        val terminal = CountDownLatch(1)
        client(server).streamEvents("test-task", 0) { frame ->
            frames += frame
            if (frame.kind == RemoteNodeFrameKind.ARTIFACT) terminal.countDown()
        }

        assertTrue(terminal.await(3, TimeUnit.SECONDS))
        assertFalse(unexpectedRetry.await(150, TimeUnit.MILLISECONDS))
        assertEquals(listOf(1L, 2L, 3L), frames.map { it.seq })
        assertEquals(2, server.requests.size)
        assertEquals(listOf("0", "2"), server.requests.map { it.headers["last-event-id"] })
        assertEquals(listOf(0, 2).map { "/v1/tasks/test-task/events?last_seq=$it" }, server.requests.map { it.path })
    }

    @Test
    fun temporaryHttpErrorsAndCleanEofRetryUntilUnauthorized() {
        val unauthorized = CountDownLatch(1)
        val unexpectedRetry = CountDownLatch(1)
        val attempts = AtomicInteger()
        val server = server { request ->
            if ("/events?" !in request.path) {
                // The snapshot is terminal, but still includes one undelivered frame.
                Response.json(200, """{"status":"FAILED","frames":[{"seq":1}]}""")
            } else when (attempts.incrementAndGet()) {
                1 -> Response.json(429, "{}")
                2 -> Response.json(503, "{}")
                3 -> Response.sse("")
                4 -> {
                    unauthorized.countDown()
                    Response.json(401, "{}")
                }
                else -> {
                    unexpectedRetry.countDown()
                    Response.json(404, "{}")
                }
            }
        }
        val frames = CopyOnWriteArrayList<RemoteNodeEventFrame>()
        client(server).streamEvents("test-task", 0) { frames += it }

        assertTrue(unauthorized.await(6, TimeUnit.SECONDS))
        assertFalse(unexpectedRetry.await(200, TimeUnit.MILLISECONDS))
        assertEquals(4, attempts.get())
        assertTrue(frames.isEmpty())
    }

    @Test
    fun cancelStopsSseRetriesDuringBackoff() {
        val firstRequest = CountDownLatch(1)
        val backoffRequest = CountDownLatch(1)
        val backoffEntered = CountDownLatch(1)
        val releaseBackoff = CountDownLatch(1)
        val unexpectedRetry = CountDownLatch(1)
        val attempts = AtomicInteger()
        val sleepCalls = AtomicInteger()
        val server = server { request ->
            if (request.path.endsWith("/cancel")) {
                Response.json(202, "{}")
            } else {
                when (attempts.incrementAndGet()) {
                    1 -> firstRequest.countDown()
                    2 -> backoffRequest.countDown()
                    else -> unexpectedRetry.countDown()
                }
                Response.json(503, "{}")
            }
        }
        val client = client(
            server,
            sleeper = { _ ->
                // Let the first backoff complete immediately; park the second one until cancel interrupts it.
                if (sleepCalls.incrementAndGet() > 1) {
                    backoffEntered.countDown()
                    releaseBackoff.await()
                }
            },
        )
        try {
            client.streamEvents("test-task", 0) { }
            assertTrue(firstRequest.await(2, TimeUnit.SECONDS))
            assertTrue(backoffRequest.await(2, TimeUnit.SECONDS))
            assertTrue(backoffEntered.await(2, TimeUnit.SECONDS))
            assertTrue(client.cancel("test-task"))
            assertFalse(unexpectedRetry.await(200, TimeUnit.MILLISECONDS))
            assertEquals(listOf("GET", "GET", "POST"), server.requests.map { it.method })
        } finally {
            releaseBackoff.countDown()
        }
    }

    @Test
    fun readTimeoutResumesWithoutLosingCursorAndDeliversFailedProgress() {
        val release = CountDownLatch(1)
        val unexpectedRetry = CountDownLatch(1)
        val attempts = AtomicInteger()
        val server = server {
            when (attempts.incrementAndGet()) {
                1 -> Response.sse(event(1), holdOpen = release)
                2 -> Response.sse(event(2, payload = """{"phase":"failed"}""") + event(3))
                else -> {
                    unexpectedRetry.countDown()
                    Response.json(404, "{}")
                }
            }
        }
        val frames = CopyOnWriteArrayList<Long>()
        val received = CountDownLatch(2)
        try {
            client(server, sseReadTimeoutMs = 200).streamEvents("test-task", 0) {
                frames += it.seq
                received.countDown()
            }
            assertTrue(received.await(3, TimeUnit.SECONDS))
            assertFalse(unexpectedRetry.await(150, TimeUnit.MILLISECONDS))
            assertEquals(listOf(1L, 2L), frames.toList())
            assertEquals("/v1/tasks/test-task/events?last_seq=1", server.requests[1].path)
            assertEquals("1", server.requests[1].headers["last-event-id"])
        } finally {
            release.countDown()
        }
    }

    @Test
    fun cancelRemainsResponsiveDuringAnIdleSseRead() {
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val unexpectedRetry = CountDownLatch(1)
        val attempts = AtomicInteger()
        val server = server { request ->
            when {
                request.path.endsWith("/cancel") -> Response.json(202, "{}")
                attempts.incrementAndGet() == 1 -> Response.sse(event(1), holdOpen = release)
                else -> {
                    unexpectedRetry.countDown()
                    Response.json(404, "{}")
                }
            }
        }
        val client = client(server)
        client.streamEvents("test-task", 0) { delivered.countDown() }
        try {
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
            assertTrue(CompletableFuture.supplyAsync { client.cancel("test-task") }.get(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        assertFalse(unexpectedRetry.await(150, TimeUnit.MILLISECONDS))
    }

    @Test
    fun terminalSnapshotStopsAnEmptyReplayWhenCursorIsCaughtUp() {
        val snapshotRequested = CountDownLatch(1)
        val unexpectedRetry = CountDownLatch(1)
        val attempts = AtomicInteger()
        val server = server { request ->
            if ("/events?" in request.path) {
                if (attempts.incrementAndGet() > 1) unexpectedRetry.countDown()
                Response.sse("")
            } else {
                snapshotRequested.countDown()
                Response.json(200, """{"status":"FAILED","frames":[{"seq":1},{"seq":2}]}""")
            }
        }
        val frames = CopyOnWriteArrayList<RemoteNodeEventFrame>()
        client(server).streamEvents("test-task", 2) { frames += it }
        assertTrue(snapshotRequested.await(2, TimeUnit.SECONDS))
        assertFalse(unexpectedRetry.await(150, TimeUnit.MILLISECONDS))
        assertTrue(frames.isEmpty())
    }

    private fun event(seq: Int, kind: String = "PROGRESS", payload: String = "{}"): String =
        "id: $seq\nevent: $kind\ndata: " +
            """{"task_id":"test-task","seq":$seq,"timestamp_ms":1234,"payload":$payload}""" + "\n\n"

    @Test
    fun answerApproveAndCancelUseExpectedRoutesAndBodies() {
        val seen = CopyOnWriteArrayList<Pair<String, String>>()
        val server = server { request ->
            seen += request.path to request.body
            Response.json(202, "{\"accepted\":true}")
        }
        val client = client(server)
        assertTrue(client.answer("task-3", "continue"))
        assertTrue(client.approve("task-3", false))
        assertTrue(client.cancel("task-3"))
        assertEquals("/v1/tasks/task-3/answer" to "{\"answer\":\"continue\"}", seen[0])
        assertEquals("/v1/tasks/task-3/approve" to "{\"approved\":false}", seen[1])
        assertEquals("/v1/tasks/task-3/cancel" to "{}", seen[2])
        assertTrue(server.requests.all { it.headers["authorization"] == "Bearer fixture-shared-key" })
    }

    private fun client(
        server: TestHttpServer,
        sseReadTimeoutMs: Int = 10_000,
        initialRetryDelayMs: Long = 15L,
        maxRetryDelayMs: Long = 60L,
        sleeper: (Long) -> Unit = { delayMs -> TimeUnit.MILLISECONDS.sleep(delayMs) },
    ): HttpRemoteMarsNodeTaskClient = HttpRemoteMarsNodeTaskClient(
        RemoteNodeConnectionConfig(
            enabled = true,
            endpointUrl = "http://127.0.0.1:${server.port}",
            bearerToken = "fixture-shared-key",
            nodeId = "test-node",
        ),
        connectTimeoutMs = 1_000,
        readTimeoutMs = 1_000,
        sseReadTimeoutMs = sseReadTimeoutMs,
        initialRetryDelayMs = initialRetryDelayMs,
        maxRetryDelayMs = maxRetryDelayMs,
        sleeper = sleeper,
    ).also(clients::add)

    private fun server(handler: (Request) -> Response): TestHttpServer = TestHttpServer(handler).also(servers::add)

    private data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private data class Response(
        val status: Int,
        val contentType: String,
        val body: ByteArray,
        val truncated: Boolean = false,
        val holdOpen: CountDownLatch? = null,
    ) {
        companion object {
            fun json(status: Int, body: String) = Response(status, "application/json", body.toByteArray(StandardCharsets.UTF_8))
            fun sse(body: String, truncated: Boolean = false, holdOpen: CountDownLatch? = null) =
                Response(200, "text/event-stream", body.toByteArray(StandardCharsets.UTF_8), truncated, holdOpen)
        }
    }

    private class TestHttpServer(private val handler: (Request) -> Response) : AutoCloseable {
        private val socket = ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        private val workers = java.util.concurrent.Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "mars-node-test-http").apply { isDaemon = true }
        }
        val requests = CopyOnWriteArrayList<Request>()
        val port: Int get() = socket.localPort
        private val acceptThread = Thread({
            while (!socket.isClosed) {
                try {
                    val connection = socket.accept()
                    workers.execute { serve(connection) }
                } catch (error: java.net.SocketException) {
                    if (!socket.isClosed) throw error
                }
            }
        }, "mars-node-test-accept").apply { isDaemon = true; start() }

        private fun serve(connection: Socket) {
            connection.use { client ->
                client.soTimeout = 2_000
                val input = BufferedInputStream(client.getInputStream())
                val first = readLine(input) ?: return
                val parts = first.split(' ', limit = 3)
                if (parts.size < 2) return
                val headers = linkedMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: return
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                val bodyBytes = ByteArray(contentLength)
                var offset = 0
                while (offset < bodyBytes.size) {
                    val count = input.read(bodyBytes, offset, bodyBytes.size - offset)
                    if (count < 0) return
                    offset += count
                }
                val request = Request(parts[0], parts[1], headers, bodyBytes.toString(StandardCharsets.UTF_8))
                requests += request
                val response = runCatching { handler(request) }.getOrElse { Response.json(500, "{}") }
                val reason = when (response.status) {
                    200 -> "OK"; 202 -> "Accepted"; 401 -> "Unauthorized"; 404 -> "Not Found"; else -> "Error"
                }
                val output = client.getOutputStream()
                output.write("HTTP/1.1 ${response.status} $reason\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.write("Content-Type: ${response.contentType}\r\n".toByteArray(StandardCharsets.US_ASCII))
                if (response.truncated || response.holdOpen != null) {
                    // Write one complete chunk and close without the terminating zero-length chunk.
                    output.write("Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    output.write("${response.body.size.toString(16)}\r\n".toByteArray(StandardCharsets.US_ASCII))
                    output.write(response.body)
                    output.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                } else {
                    output.write("Content-Length: ${response.body.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    output.write(response.body)
                }
                output.flush()
                response.holdOpen?.await(5, TimeUnit.SECONDS)
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val bytes = ByteArrayOutputStream()
            var previous = -1
            while (true) {
                val current = input.read()
                if (current < 0) return if (bytes.size() == 0) null else bytes.toString(StandardCharsets.UTF_8.name())
                if (previous == '\r'.code && current == '\n'.code) {
                    val line = bytes.toByteArray()
                    return line.copyOf((line.size - 1).coerceAtLeast(0)).toString(StandardCharsets.UTF_8)
                }
                bytes.write(current)
                previous = current
            }
        }

        override fun close() {
            socket.close()
            workers.shutdownNow()
            workers.awaitTermination(1, TimeUnit.SECONDS)
            acceptThread.join(1_000)
        }
    }
}
