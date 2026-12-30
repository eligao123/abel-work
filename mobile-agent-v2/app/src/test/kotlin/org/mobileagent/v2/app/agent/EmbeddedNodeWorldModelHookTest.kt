package org.mobileagent.v2.app.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
import org.mobileagent.v2.app.agent.contracts.TransitionRisk
import org.mobileagent.v2.app.agent.contracts.WorldModelAdvice
import org.mobileagent.v2.app.node.DefaultEmbeddedNodeClient
import org.mobileagent.v2.app.node.EmbeddedNodeNative
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

@Timeout(10)
class EmbeddedNodeWorldModelHookTest {
    @TempDir
    lateinit var filesDir: File

    @Test
    fun parsesAdviceAndRiskMappingsFromAuthenticatedLoopbackRequests() {
        LoopbackServer(
            Reply(200, """{"is_deterministic_skip":true,"surprise_score":0.1,"predicted_risk":"LOW","short_hint":null}"""),
            Reply(200, """{"is_deterministic_skip":false,"surprise_score":0.2,"predicted_risk":"HIGH_RISK_GATE2","short_hint":"该操作需要安全确认"}"""),
            Reply(200, """{"is_deterministic_skip":false,"surprise_score":0.9,"predicted_risk":"UNEXPECTED_POPUP","short_hint":"页面异常，请跳过"}"""),
        ).use { server ->
            val native = FakeNative(server.port)
            val hook = EmbeddedNodeWorldModelHook(DefaultEmbeddedNodeClient(filesDir, native))

            assertEquals(
                WorldModelAdvice(true, 0.1f, TransitionRisk.LOW),
                hook.advise("state-low", listOf("继续")),
            )
            assertEquals(
                WorldModelAdvice(false, 0.2f, TransitionRisk.HIGH_RISK_GATE2, "该操作需要安全确认"),
                hook.advise("state-high", listOf("确认", "取消")),
            )
            assertEquals(
                WorldModelAdvice(false, 0.9f, TransitionRisk.UNEXPECTED_POPUP, "页面异常，请跳过"),
                hook.advise("state-popup", listOf("返回", "取消")),
            )

            val requests = List(3) { server.requests.remove() }
            assertEquals(List(3) { "/v1/world/advise" }, requests.map { it.path })
            assertTrue(requests.all { it.host == "127.0.0.1:${server.port}" })
            assertTrue(requests.all { it.authorization == "Bearer ${native.token}" })
            assertEquals("state-high", StrictJsonCodec().parseObject(requests[1].body)["state_hash"])
        }
    }

    @Test
    fun submitsDecisionTripleToTheRecordEndpoint() {
        LoopbackServer(Reply(200, """{"ok":true,"total_transitions":1}""")).use { server ->
            val native = FakeNative(server.port)
            val hook = EmbeddedNodeWorldModelHook(DefaultEmbeddedNodeClient(filesDir, native))
            val triple = CasDecisionTriple("before", "打开", "after", 1_700_000_000_000L)

            hook.recordDecision(triple)

            val request = server.requests.remove()
            assertEquals("POST", request.method)
            assertEquals("/v1/world/record", request.path)
            assertEquals("Bearer ${native.token}", request.authorization)
            val body = StrictJsonCodec().parseObject(request.body)
            assertEquals("before", body["state_hash"])
            assertEquals("打开", body["user_action"])
            assertEquals("after", body["delta_next_state_hash"])
            assertEquals(StrictJsonCodec.JsonNumber("1700000000000"), body["timestamp_ms"])
            assertEquals("LOW", body["risk_tag"])
        }
    }

    @Test
    fun forwardsLastStepContextAndRiskTagThroughTheWireProtocol() {
        LoopbackServer(
            Reply(200, """{"is_deterministic_skip":false,"surprise_score":0.4,"predicted_risk":"UNEXPECTED_POPUP","short_hint":"页面异常，说跳过或取消"}"""),
            Reply(200, """{"ok":true,"total_transitions":1}"""),
        ).use { server ->
            val native = FakeNative(server.port)
            val hook = EmbeddedNodeWorldModelHook(DefaultEmbeddedNodeClient(filesDir, native))

            hook.advise(
                "state-b", listOf("继续"),
                lastStateHash = "state-a", lastAction = "打开", appVersionCode = 7L,
            )
            hook.recordDecision(
                CasDecisionTriple(
                    "state-a", "打开", "state-b", 1_700_000_000_001L,
                    riskTag = TransitionRisk.HIGH_RISK_GATE2, appVersionCode = 7L, surfaceChanged = true,
                ),
            )

            val adviseFields = StrictJsonCodec().parseObject(server.requests.remove().body)
            assertEquals("state-b", adviseFields["state_hash"])
            assertEquals("state-a", adviseFields["last_state_hash"])
            assertEquals("打开", adviseFields["last_action"])
            val recordFields = StrictJsonCodec().parseObject(server.requests.remove().body)
            assertEquals("HIGH_RISK_GATE2", recordFields["risk_tag"])
        }
    }

    @Test
    fun unavailableNodeAndServerErrorsSafelyFallBack() {
        val unavailableHook = EmbeddedNodeWorldModelHook(DefaultEmbeddedNodeClient(filesDir, FakeNative(-1)))
        assertFallback(unavailableHook.advise("offline", listOf("继续")))
        unavailableHook.recordDecision(CasDecisionTriple("a", "b", "c", 1L))

        LoopbackServer(
            Reply(500, """{"error":"unavailable"}"""),
            Reply(500, """{"error":"unavailable"}"""),
            Reply(200, "invalid json"),
        ).use { server ->
            val hook = EmbeddedNodeWorldModelHook(DefaultEmbeddedNodeClient(filesDir, FakeNative(server.port)))
            assertFallback(hook.advise("error", listOf("继续")))
            hook.recordDecision(CasDecisionTriple("a", "b", "c", 2L))
            assertFalse(hook.advise("invalid", listOf("继续")).isDeterministicSkip)
            assertEquals(3, server.requests.size)
        }
    }

    @Test
    fun timedOutRequestsSafelyFallBackAndDoNotThrow() {
        LoopbackServer(Stall, Stall).use { server ->
            val hook = EmbeddedNodeWorldModelHook(DefaultEmbeddedNodeClient(filesDir, FakeNative(server.port)))

            assertFallback(hook.advise("slow", listOf("继续")))
            hook.recordDecision(CasDecisionTriple("a", "b", "c", 3L))
        }
    }

    private fun assertFallback(advice: WorldModelAdvice) {
        assertFalse(advice.isDeterministicSkip)
        assertEquals(0f, advice.surpriseScore)
        assertEquals(TransitionRisk.LOW, advice.predictedRisk)
        assertNull(advice.shortHint)
    }

    private class FakeNative(private val assignedPort: Int) : EmbeddedNodeNative {
        lateinit var token: String
            private set
        private var running = false

        override fun start(dataDir: String, worldModelPath: String, port: Int, token: String): Int {
            this.token = token
            running = assignedPort in 1..65535
            return assignedPort
        }

        override fun stop(): Boolean {
            running = false
            return true
        }

        override fun isRunning(): Boolean = running
    }

    private data class Request(
        val method: String,
        val path: String,
        val host: String?,
        val authorization: String?,
        val body: String,
    )

    private sealed interface ResponseAction
    private data class Reply(val status: Int, val body: String) : ResponseAction
    private data object Stall : ResponseAction

    private class LoopbackServer(vararg actions: ResponseAction) : AutoCloseable {
        val requests = LinkedBlockingQueue<Request>()
        private val remaining = ArrayDeque(actions.toList())
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        private val worker = thread(name = "world-model-test-http", isDaemon = true) {
            try {
                while (!server.isClosed) server.accept().use(::respond)
            } catch (_: Exception) {
                // Closing the server ends the accept loop.
            }
        }

        private fun respond(socket: Socket) {
            socket.soTimeout = 1_000
            val input = DataInputStream(socket.getInputStream().buffered())
            val startLine = readLine(input).split(' ')
            val headers = buildMap {
                while (true) {
                    val line = readLine(input)
                    if (line.isEmpty()) break
                    put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
                }
            }
            val body = ByteArray(headers.getValue("content-length").toInt())
            input.readFully(body)
            requests.add(
                Request(startLine[0], startLine[1], headers["host"], headers["authorization"], body.decodeToString()),
            )

            when (val action = remaining.removeFirstOrNull() ?: Reply(500, "{}")) {
                Stall -> Thread.sleep(650)
                is Reply -> writeReply(socket, action)
            }
        }

        private fun writeReply(socket: Socket, reply: Reply) {
            val bytes = reply.body.encodeToByteArray()
            val headers = "HTTP/1.1 ${reply.status} Test\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            runCatching {
                socket.getOutputStream().buffered().use { output ->
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    output.write(bytes)
                    output.flush()
                }
            }
        }

        private fun readLine(input: DataInputStream): String = buildString {
            while (true) {
                val byte = input.readUnsignedByte()
                if (byte == '\n'.code) break
                if (byte != '\r'.code) append(byte.toChar())
            }
        }

        override fun close() {
            server.close()
            worker.join(2_000)
            check(!worker.isAlive)
        }
    }
}
