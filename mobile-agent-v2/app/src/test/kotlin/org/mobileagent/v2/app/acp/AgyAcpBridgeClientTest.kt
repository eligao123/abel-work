package org.mobileagent.v2.app.acp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.HttpsURLConnection

class AgyAcpBridgeClientTest {
    private val secret = "acp-fixture-token-123"
    private val settings = AgyAcpBridgeSettings.create("https://bridge.example.test/base/", secret, true)
    private val immediate = Executor(Runnable::run)

    @Test
    fun `only explicit manual text in the chat composer is eligible for ACP`() {
        fun eligible(manual: Boolean = true, live: Boolean = false, chat: Boolean = true, text: String = "你好") =
            AgyAcpComposerPolicy.shouldOverride(manual, live, chat, text)
        assertTrue(eligible())
        assertFalse(eligible(manual = false))
        assertFalse(eligible(live = true))
        assertFalse(eligible(chat = false))
        assertFalse(eligible(text = " /plan inspect"))
        assertFalse(eligible(text = "  "))
    }

    @Test
    fun `only unambiguous HTTPS endpoints are allowed`() {
        assertEquals("https://bridge.example.test/base", settings.baseUrl)
        assertEquals("https://[::1]:9443", AgyAcpBridgeSettings.requireEndpoint("https://[::1]:9443/"))
        listOf("http://bridge.example.test", "https:///path", "https:example.test", "//host", "https://",
            "https://someone@host", "https://@host", "https://fake%40host", "https://host:99999",
            "https://host:", "https://host/?auth=$secret", "https://host/#part", "https://host/\npath",
        ).forEach { url ->
            val error = assertThrows(IllegalArgumentException::class.java) {
                AgyAcpBridgeSettings.create(url, secret, true)
            }
            assertFalse(error.toString().contains(secret))
            assertNull(error.cause)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgyAcpBridgeSettings.create("https://host/$secret", secret, true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgyAcpBridgeSettings.create("https://host", "$secret\r\nAuthorization: other", true)
        }
        assertFalse(settings.toString().contains(secret))
    }

    @Test
    fun `UTF8 fragments and multiline SSE are decoded and done usage supersedes incremental usage`() {
        val wire = "\uFEFF: comment\r\nevent: ping\r\n\r\n" +
            "event: chunk\r\ndata: {\"content\":\r\ndata: {\"type\":\"text\",\"text\":\"你好🌕\"}}\r\n\r\n" +
            "event: update\ndata: ignored\n\n" +
            "event: chunk\ndata: {\"content\":{\"text\":\"火星\"}}\n\n" +
            "event: usage\ndata: {\"_meta\":{\"antigravity\":{\"turnUsage\":{\"inputTokens\":5,\"outputTokens\":2}}}}\n\n"
        val text = mutableListOf<String>()
        assertEquals(TokenUsageSnapshot(5, 2), AgyAcpBridgeProtocol.readStream(
            fragmented(wire + "event: done\ndata: {}\n\n"), {}, text::add,
        ))
        assertEquals(listOf("你好🌕", "火星"), text)
        assertEquals(TokenUsageSnapshot(8, 3), AgyAcpBridgeProtocol.readStream(
            fragmented(wire + "event: done\ndata: {\"usage\":{\"input_tokens\":8,\"output_tokens\":3}}\n\n"), {}, {},
        ))
        assertEquals(AgyAcpFailure.PROTOCOL, assertThrows(AgyAcpException::class.java) {
            AgyAcpBridgeProtocol.readStream(fragmented(wire), {}, {})
        }.failure)
    }

    @Test
    fun `expired prompt is replayed once and only the replacement SID is reused and deleted`() {
        val calls = mutableListOf<String>()
        var creates = 0
        val bodies = mutableListOf<String>()
        val client = client(FakeTransport { method, path, body, _ ->
            calls += "$method $path"
            when (path) {
                "/acp/sessions" -> {
                    assertEquals("{\"profile\":\"chat\"}", body)
                    response("{\"sessionId\":\"sid-${++creates}\"}")
                }
                "/acp/sessions/sid-1/prompt" -> {
                    bodies += checkNotNull(body)
                    Response(404)
                }
                "/acp/sessions/sid-2/prompt" -> {
                    bodies += checkNotNull(body)
                    sse("event: done\ndata: {}\n\n")
                }
                else -> Response(204)
            }
        })
        repeat(2) { assertTrue(client.submit("你好", onText = {}, onFinished = { assertInstanceOf(AgyAcpTurnResult.Done::class.java, it) })) }
        client.release()
        assertEquals(List(3) { "{\"text\":\"你好\"}" }, bodies)
        assertEquals(listOf("POST /acp/sessions", "POST /acp/sessions/sid-1/prompt",
            "POST /acp/sessions", "POST /acp/sessions/sid-2/prompt", "POST /acp/sessions/sid-2/prompt",
            "DELETE /acp/sessions/sid-2"), calls)
    }

    @Test
    fun `second 404 is terminal`() {
        var creates = 0
        var prompts = 0
        val client = client(FakeTransport { _, path, _, _ ->
            when {
                path == "/acp/sessions" -> response("{\"sid\":\"sid-${++creates}\"}")
                path.endsWith("/prompt") -> Response(404).also { prompts++ }
                else -> Response(204)
            }
        })
        assertTrue(client.submit("hello", onText = {}, onFinished = {
            assertEquals(AgyAcpTurnResult.Failed(AgyAcpFailure.HTTP), it)
        }))
        assertEquals(2, creates)
        assertEquals(2, prompts)
    }

    @Test
    fun `permission terminates chat and schedules cancellation without exposing event content`() {
        val calls = mutableListOf<String>()
        val client = client(FakeTransport { method, path, _, _ ->
            calls += "$method $path"
            when {
                path == "/acp/sessions" -> response("{\"sid\":\"session\"}")
                path.endsWith("/prompt") -> sse("event: permission\ndata: {\"details\":\"$secret\"}\n\nevent: chunk\ndata: {\"content\":{\"text\":\"bad\"}}\n\n")
                else -> Response(204)
            }
        })
        assertTrue(client.submit("hello", onText = { fail<Unit>("permission stream continued") }, onFinished = {
            assertEquals(AgyAcpTurnResult.Failed(AgyAcpFailure.PERMISSION), it)
            assertFalse(it.toString().contains(secret))
        }))
        assertEquals(listOf("POST /acp/sessions", "POST /acp/sessions/session/prompt",
            "POST /acp/sessions/session/cancel", "DELETE /acp/sessions/session"), calls)
    }

    @Test
    fun `health and reply stream sanitize a reflected token even across text frames`() {
        val health = AgyAcpBridgeClient.health(settings, FakeTransport { method, path, _, _ ->
            assertEquals("GET", method)
            assertEquals("/health", path)
            response("{\"allowedCwds\":[\"/workspace/$secret\"]}")
        }) as AgyAcpHealth.Connected
        assertEquals(listOf("/workspace/[已隐藏]"), health.allowedDirectories)
        assertFalse(health.toString().contains(secret))
        val client = client(FakeTransport { _, path, _, _ ->
            if (path == "/acp/sessions") response("{\"sid\":\"session\"}")
            else sse("event: chunk\ndata: {\"content\":{\"text\":\"before ${secret.take(10)}\"}}\n\n" +
                "event: chunk\ndata: {\"content\":{\"text\":\"${secret.drop(10)} after\"}}\n\nevent: done\n\n")
        })
        val output = StringBuilder()
        assertTrue(client.submit("hello", onText = { output.append(it) }, onFinished = {
            assertInstanceOf(AgyAcpTurnResult.Done::class.java, it)
        }))
        assertEquals("before [已隐藏] after", output.toString())
    }


    @Test
    fun `done without text chunks preserves usage and reports an empty turn without secrets`() {
        val calls = mutableListOf<Pair<String, String?>>()
        val result = LinkedBlockingQueue<AgyAcpTurnResult>()
        val output = StringBuilder()
        val configured = AgyAcpBridgeSettings.create(settings.baseUrl, settings.token, true, "gemini-4-neon")
        val client = AgyAcpBridgeClient(configured, EmergencyStopBus(), immediate, immediate, FakeTransport { method, path, body, _ ->
            calls += path to body
            when (path) {
                "/acp/sessions" -> response("{\"sid\":\"session\"}")
                "/acp/sessions/session/config" -> {
                    assertEquals("{\"configId\":\"model\",\"value\":\"gemini-4-neon\"}", body)
                    Response(200, "application/json")
                }
                "/acp/sessions/session/prompt" -> sse(
                    "event: usage\ndata: {\"_meta\":{\"antigravity\":{\"turnUsage\":{\"inputTokens\":7,\"outputTokens\":0}}}}\n\n" +
                        "event: done\ndata: {\"usage\":{\"input_tokens\":11,\"output_tokens\":2}}\n\n",
                )
                else -> Response(204)
            }
        })
        assertTrue(client.submit("hello", onText = output::append, onFinished = result::add))
        val done = assertInstanceOf(AgyAcpTurnResult.Done::class.java, result.poll(3, SECONDS))
        assertEquals(TokenUsageSnapshot(11, 2), done.usage)
        assertEquals("", output.toString())
        val notice = AgyAcpTurnPresentation.replyOrNotice(output.toString())
        assertTrue(notice.contains("未返回文本分片"))
        assertFalse(notice.contains(secret))
        assertTrue(calls.any { it.first.endsWith("/config") })
        assertTrue(calls.none { it.second?.contains(secret) == true })
        assertFalse(configured.toString().contains(secret))
        client.release()
    }

    @Test
    fun `update event forwards agent text content`() {
        val deltas = mutableListOf<String>()
        val usage = AgyAcpBridgeProtocol.readStream(
            fragmented("event: update\ndata: {\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"from update\"}}\n\nevent: done\n\n"),
            {}, deltas::add,
        )
        assertEquals(listOf("from update"), deltas)
        assertNull(usage)
    }

    @Test
    fun `HTTPS transport suppresses unsafe exception and never follows a redirect`() {
        val requests = mutableListOf<URI>()
        val transport = AgyAcpHttpsTransport(settings) { uri ->
            requests += uri
            object : HttpsURLConnection(uri.toURL()) {
                override fun getResponseCode(): Int {
                    assertEquals("Bearer $secret", getRequestProperty("Authorization"))
                    assertFalse(instanceFollowRedirects)
                    return 302
                }
                override fun getHeaderField(name: String?) = if (name == "Location") "https://other.example.test/" else null
                override fun disconnect() = Unit
                override fun connect() = Unit
                override fun usingProxy() = false
                override fun getCipherSuite() = "test"
                override fun getLocalCertificates() = null
                override fun getServerCertificates() = null
            }
        }
        assertEquals(AgyAcpHealth.Failed(AgyAcpFailure.HTTP), AgyAcpBridgeClient.health(settings, transport))
        assertEquals(listOf(URI("https://bridge.example.test/base/health")), requests)
        val failure = assertThrows(AgyAcpException::class.java) {
            AgyAcpHttpsTransport(settings) { throw IOException("Authorization: Bearer $secret") }
                .request("GET", "/health") { _, _, _ -> }
        }
        assertFalse(failure.stackTraceToString().contains(secret))
        assertNull(failure.cause)
    }

    @Test
    fun `emergency manual stop and generation reset close a blocked SSE and queue cleanup`() {
        listOf("emergency", "manual", "reset").forEach { source ->
            val worker = Executors.newSingleThreadExecutor()
            val cleanup = LinkedBlockingQueue<Runnable>()
            val reading = CountDownLatch(1)
            val disconnected = CountDownLatch(1)
            val calls = mutableListOf<String>()
            val results = LinkedBlockingQueue<AgyAcpTurnResult>()
            val bus = EmergencyStopBus()
            val client = AgyAcpBridgeClient(settings, bus, worker, Executor { cleanup.add(it) }, FakeTransport { method, path, _, abort ->
                when {
                    path == "/acp/sessions" -> response("{\"sid\":\"active\"}")
                    path.endsWith("/prompt") -> {
                        checkNotNull(abort).attach { disconnected.countDown() }
                        Response(200, "text/event-stream", object : InputStream() {
                            override fun read(): Int {
                                reading.countDown()
                                check(disconnected.await(5, SECONDS))
                                throw IOException("socket closed")
                            }
                        })
                    }
                    else -> Response(204).also { calls += "$method $path" }
                }
            })
            try {
                assertTrue(client.submit("hello", onText = {}, onFinished = { results.add(it) }))
                assertTrue(reading.await(3, SECONDS))
                assertFalse(client.submit("second", onText = {}, onFinished = {}))
                when (source) {
                    "emergency" -> bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
                    "manual" -> assertTrue(client.stopCurrentTurn())
                    "reset" -> bus.reset()
                }
                assertTrue(disconnected.await(1, SECONDS))
                assertEquals(AgyAcpTurnResult.Stopped, results.poll(3, SECONDS))
                assertFalse(client.stopCurrentTurn())
                assertTrue(calls.isEmpty())
                checkNotNull(cleanup.poll(3, SECONDS)).run()
                assertEquals(listOf("POST /acp/sessions/active/cancel", "DELETE /acp/sessions/active"), calls)
            } finally {
                worker.shutdownNow()
            }
        }
    }

    @Test
    fun `release during session creation discards late SID without sending prompt`() {
        val worker = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val calls = LinkedBlockingQueue<String>()
        val results = LinkedBlockingQueue<AgyAcpTurnResult>()
        val client = AgyAcpBridgeClient(settings, EmergencyStopBus(), worker, immediate, FakeTransport { method, path, _, _ ->
            calls.add("$method $path")
            if (path == "/acp/sessions") {
                entered.countDown()
                check(unblock.await(3, SECONDS))
                response("{\"sid\":\"late\"}")
            } else Response(204)
        })
        try {
            assertTrue(client.submit("hello", onText = {}, onFinished = { results.add(it) }))
            assertTrue(entered.await(3, SECONDS))
            client.release()
            unblock.countDown()
            assertEquals(AgyAcpTurnResult.Stopped, results.poll(3, SECONDS))
            assertEquals(listOf("POST /acp/sessions", "DELETE /acp/sessions/late"), calls.toList())
        } finally {
            unblock.countDown()
            worker.shutdownNow()
        }
    }

    private fun client(transport: AgyAcpTransport) = AgyAcpBridgeClient(settings, EmergencyStopBus(), immediate, immediate, transport)

    private class Response(val status: Int, val type: String? = null, val input: InputStream = InputStream.nullInputStream())

    private class FakeTransport(
        val respond: (method: String, path: String, body: String?, abort: AgyAcpAbort?) -> Response,
    ) : AgyAcpTransport {
        override fun <T> request(method: String, path: String, body: String?, abort: AgyAcpAbort?, read: (Int, String?, () -> InputStream) -> T): T {
            abort?.check()
            val response = respond(method, path, body, abort)
            return read(response.status, response.type) { response.input }
        }
    }

    private fun response(json: String) = Response(200, "application/json", json.byteInputStream())
    private fun sse(wire: String) = Response(200, "text/event-stream", fragmented(wire))

    private fun fragmented(text: String): InputStream = object : ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)) {
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(1, len))
    }
}
