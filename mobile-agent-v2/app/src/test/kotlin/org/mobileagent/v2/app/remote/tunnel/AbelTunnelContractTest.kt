package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class AbelTunnelContractTest {
    private val pairToken = "0123456789abcdef".repeat(4)
    private val alternateToken = "fedcba9876543210".repeat(4)
    private val hostNodeId = "a".repeat(64)
    private val clientNodeId = "b".repeat(64)
    private val fingerprint = "1a2b3c4d"
    private val nowMs = 1_800_000_000_000L
    private val expiresAtText = Instant.ofEpochMilli(nowMs + 120_000L).toString()

    @Test
    fun `pairing ticket parses valid json and redacts token in diagnostic text`() {
        val ticket = AbelPairingTicket.parse(ticketJson())
        assertEquals(AbelTunnelProtocol.PAIRING_SCHEMA, ticket.schema)
        assertEquals(hostNodeId, ticket.hostNodeId)
        assertEquals("127.0.0.1:4000", ticket.addr)
        assertNull(ticket.relayHint)
        assertEquals(pairToken, ticket.pairToken)
        assertEquals(fingerprint, ticket.fingerprint)
        assertEquals(120L, ticket.ttlSecs)
        assertEquals(nowMs + 120_000L, ticket.expiresAtEpochMs)
        assertFalse(ticket.isExpiredAt(nowMs))
        assertTrue(ticket.isExpiredAt(nowMs + 120_000L))

        val pretty = ticket.toString()
        val summary = ticket.redactedSummary()
        assertFalse(pretty.contains(pairToken))
        assertFalse(summary.contains(pairToken))
        assertFalse(summary.contains(pairToken.take(16)))
        assertTrue(pretty.contains(hostNodeId.take(8)))
        assertTrue(summary.contains(fingerprint))
        assertTrue(summary.contains("主机"))

        val pairRequest = AbelPairRequest(pairToken = ticket.pairToken, deviceLabel = "我的手账手机")
        assertFalse(pairRequest.toString().contains(pairToken))
        assertTrue(pairRequest.toString().contains("pairTokenPresent=true"))
    }

    @Test
    fun `pairing ticket rejects malformed schema token fingerprint ttl and expired fields`() {
        val badPayloads = listOf(
            "not-json",
            ticketJson(schema = "abel-hostd.pairing.v0"),
            ticketJson(hostNodeId = "   "),
            ticketJson(tokenValue = pairToken.uppercase()),
            ticketJson(tokenValue = pairToken.dropLast(1)),
            ticketJson(tokenValue = pairToken + "0"),
            ticketJson(tokenValue = "g".repeat(64)),
            ticketJson(fingerprintValue = "1A2B3C4D"),
            ticketJson(fingerprintValue = "1a2b3c4"),
            ticketJson(fingerprintValue = "1a2b3c4d0"),
            ticketJson(ttlSecs = 0L),
            ticketJson(ttlSecs = -1L),
            ticketJson(expiresAt = "not-a-timestamp"),
            ticketJson(omitHostNodeId = true),
            ticketJson(omitFingerprint = true),
            ticketJson(omitToken = true),
            ticketJson(omitExpiresAt = true),
            ticketJson(omitTtl = true),
        )
        badPayloads.forEach { raw ->
            val error = assertThrows(AbelTunnelException::class.java) { AbelPairingTicket.parse(raw) }
            assertEquals(AbelTunnelErrors.PAIR_CODE_INVALID, error.errorCode, raw)
            assertFalse(error.message.orEmpty().contains(pairToken), raw)
        }
    }

    @Test
    fun `frame codec round trips small max boundary and utf8 payloads`() {
        val payload = "{\"ok\":true}".toByteArray(Charsets.UTF_8)
        val frame = AbelFrameCodec.encode(payload)
        assertEquals(4 + payload.size, frame.size)
        assertEquals(((payload.size ushr 24) and 0xFF).toByte(), frame[0])
        assertEquals(((payload.size ushr 16) and 0xFF).toByte(), frame[1])
        assertEquals(((payload.size ushr 8) and 0xFF).toByte(), frame[2])
        assertEquals((payload.size and 0xFF).toByte(), frame[3])
        assertArrayEquals(payload, AbelFrameCodec.decode(ByteArrayInputStream(frame)))

        val maxPayload = ByteArray(AbelTunnelProtocol.MAX_FRAME_BYTES) { index -> (index % 251).toByte() }
        val maxFrame = AbelFrameCodec.encode(maxPayload)
        assertEquals(4 + 262_144, maxFrame.size)
        assertArrayEquals(maxPayload, AbelFrameCodec.decode(ByteArrayInputStream(maxFrame)))

        val utf8Frame = AbelFrameCodec.encodeUtf8("{\"text\":\"你好，主机\"}")
        assertEquals("{\"text\":\"你好，主机\"}", AbelFrameCodec.decodeUtf8(ByteArrayInputStream(utf8Frame)))
    }

    @Test
    fun `frame codec rejects empty oversized and truncated frames before payload allocation`() {
        val emptyError = assertThrows(AbelTunnelException::class.java) {
            AbelFrameCodec.encode(ByteArray(0))
        }
        assertEquals(AbelTunnelErrors.INVALID_REQUEST, emptyError.errorCode)

        val oversizedError = assertThrows(AbelTunnelException::class.java) {
            AbelFrameCodec.encode(ByteArray(AbelTunnelProtocol.MAX_FRAME_BYTES + 1))
        }
        assertEquals(AbelTunnelErrors.FRAME_TOO_LARGE, oversizedError.errorCode)

        val oversizedHeader = byteArrayOf(0, 4, 0, 1) // 262145 bytes, one above the limit.
        val guardedStream = object : InputStream() {
            var reads = 0
            override fun read(): Int {
                if (reads >= oversizedHeader.size) throw AssertionError("payload buffer must not be read")
                return oversizedHeader[reads++].toInt() and 0xFF
            }
        }
        val decodeOversized = assertThrows(AbelTunnelException::class.java) {
            AbelFrameCodec.decode(guardedStream)
        }
        assertEquals(AbelTunnelErrors.FRAME_TOO_LARGE, decodeOversized.errorCode)
        assertEquals(4, guardedStream.reads)

        val hugeHeader = ByteArrayInputStream(byteArrayOf(-1, -1, -1, -1))
        val hugeError = assertThrows(AbelTunnelException::class.java) {
            AbelFrameCodec.decode(hugeHeader)
        }
        assertEquals(AbelTunnelErrors.FRAME_TOO_LARGE, hugeError.errorCode)

        val zeroHeader = ByteArrayInputStream(byteArrayOf(0, 0, 0, 0))
        val zeroError = assertThrows(AbelTunnelException::class.java) {
            AbelFrameCodec.decode(zeroHeader)
        }
        assertEquals(AbelTunnelErrors.INVALID_REQUEST, zeroError.errorCode)

        val truncatedHeader = assertThrows(AbelTunnelException::class.java) {
            AbelFrameCodec.decode(ByteArrayInputStream(byteArrayOf(0, 0)))
        }
        assertEquals(AbelTunnelErrors.STREAM_RESET, truncatedHeader.errorCode)

        val truncatedPayload = assertThrows(AbelTunnelException::class.java) {
            AbelFrameCodec.decode(ByteArrayInputStream(byteArrayOf(0, 0, 0, 5, 1, 2)))
        }
        assertEquals(AbelTunnelErrors.STREAM_RESET, truncatedPayload.errorCode)

        val invalidUtf8Frame = AbelFrameCodec.encode(byteArrayOf(0xC3.toByte(), 0x28))
        val invalidUtf8 = assertThrows(AbelTunnelException::class.java) {
            AbelFrameCodec.decodeUtf8(ByteArrayInputStream(invalidUtf8Frame))
        }
        assertEquals(AbelTunnelErrors.INVALID_REQUEST, invalidUtf8.errorCode)
    }

    @Test
    fun `protocol constants and rpc request fields match abel hostd batch 2a`() {
        assertEquals("/abel/hostd/v1", AbelTunnelProtocol.ALPN)
        assertEquals(1, AbelTunnelProtocol.PROTOCOL_VERSION)
        assertEquals(262_144, AbelTunnelProtocol.MAX_FRAME_BYTES)
        assertEquals("abel-hostd.pairing.v1", AbelTunnelProtocol.PAIRING_SCHEMA)
        assertEquals(listOf("read_only", "dry_run", "gated"), AbelTunnelProtocol.SUPPORTED_TIERS)
        assertEquals("host.ping", AbelTunnelProtocol.TOOL_PING)
        assertEquals("host.doctor", AbelTunnelProtocol.TOOL_DOCTOR)
        assertEquals("host.sleep", AbelTunnelProtocol.TOOL_SLEEP)

        val request = AbelRpcRequest(
            requestId = "req-1",
            effectTier = EffectTier.GATED,
            toolId = AbelTunnelProtocol.TOOL_SLEEP,
            args = mapOf("sleep_ms" to 250L),
            deadlineMs = 5_000L,
            previewToken = "preview-token-1",
        )
        val fields = jsonObject(request.toJson())
        assertEquals(
            setOf(
                "protocol_version",
                "request_id",
                "effect_tier",
                "tool_id",
                "args",
                "deadline_ms",
                "preview_token",
            ),
            fields.keys,
        )
        assertEquals(1L, number(fields, "protocol_version"))
        assertEquals("req-1", fields["request_id"])
        assertEquals("gated", fields["effect_tier"])
        assertEquals("host.sleep", fields["tool_id"])
        assertEquals(5_000L, number(fields, "deadline_ms"))
        assertEquals("preview-token-1", fields["preview_token"])
        val args = fields["args"] as Map<*, *>
        assertEquals(250L, (args["sleep_ms"] as JsonNumber).asLongOrNull())

        val parsed = AbelRpcRequest.parse(request.toJson())
        assertEquals("req-1", parsed.requestId)
        assertEquals(EffectTier.GATED, parsed.effectTier)
        assertEquals("host.sleep", parsed.toolId)
        assertEquals(250L, (parsed.args["sleep_ms"] as JsonNumber).asLongOrNull())
        assertEquals(5_000L, parsed.deadlineMs)
        assertEquals("preview-token-1", parsed.previewToken)

        val readOnly = AbelRpcRequest(
            requestId = "req-2",
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_PING,
        )
        val readOnlyFields = jsonObject(readOnly.toJson())
        assertFalse(readOnlyFields.containsKey("preview_token"))
        assertEquals(readOnly, AbelRpcRequest.parse(readOnly.toJson()))
    }

    @Test
    fun `pair request pairing result and host capabilities fields match host protocol`() {
        val pairRequest = AbelPairRequest(pairToken = pairToken, deviceLabel = "我的手账手机")
        val requestFields = jsonObject(pairRequest.toJson())
        assertEquals(setOf("type", "protocol_version", "pair_token", "device_label"), requestFields.keys)
        assertEquals("pair", requestFields["type"])
        assertEquals(1L, number(requestFields, "protocol_version"))
        assertEquals(pairToken, requestFields["pair_token"])
        assertEquals("我的手账手机", requestFields["device_label"])
        assertEquals(pairRequest, AbelPairRequest.parse(pairRequest.toJson()))

        val success = AbelPairingResult.success(hostNodeId, clientNodeId, capabilities())
        val successFields = jsonObject(success.toJson())
        assertEquals(
            setOf("type", "protocol_version", "ok", "host_node_id", "client_node_id", "host_capabilities"),
            successFields.keys,
        )
        assertEquals("pair_result", successFields["type"])
        assertEquals(1L, number(successFields, "protocol_version"))
        assertEquals(true, successFields["ok"])
        assertEquals(hostNodeId, successFields["host_node_id"])
        assertEquals(clientNodeId, successFields["client_node_id"])
        val caps = successFields["host_capabilities"] as Map<*, *>
        assertEquals(setOf("version", "os", "arch", "supported_tiers"), caps.keys)
        assertEquals(AbelTunnelProtocol.SUPPORTED_TIERS, caps["supported_tiers"])
        assertEquals(success, AbelPairingResult.parse(success.toJson()))

        val failure = AbelPairingResult.error(AbelTunnelErrors.PAIR_CODE_INVALID, "pairing code rejected")
        val errorFields = jsonObject(failure.toJson())
        assertEquals(setOf("type", "protocol_version", "ok", "error_code", "message"), errorFields.keys)
        assertEquals(false, errorFields["ok"])
        assertEquals(AbelTunnelErrors.PAIR_CODE_INVALID, errorFields["error_code"])
        assertEquals(failure, AbelPairingResult.parse(failure.toJson()))
    }

    @Test
    fun `rpc responses control frames and control results match host wire schema`() {
        val okResponse = AbelRpcResponse.ok("req-1", linkedMapOf("pong" to true, "version" to "0.1.0"))
        val okFields = jsonObject(okResponse.toJson())
        assertEquals(setOf("type", "protocol_version", "request_id", "ok", "status", "payload"), okFields.keys)
        assertEquals("rpc_response", okFields["type"])
        assertEquals("OK", okFields["status"])
        val parsedOk = AbelRpcResponse.parse(okResponse.toJson())
        assertTrue(parsedOk.ok)
        assertEquals("req-1", parsedOk.requestId)
        assertEquals(true, parsedOk.payloadObject()?.get("pong"))

        val errorResponse = AbelRpcResponse.error(
            requestId = "req-2",
            errorCode = AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED,
            message = "preview required",
        )
        val errorFields = jsonObject(errorResponse.toJson())
        assertEquals(
            setOf("type", "protocol_version", "request_id", "ok", "status", "error_code", "message", "payload"),
            errorFields.keys,
        )
        assertEquals("ERROR", errorFields["status"])
        assertEquals(AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED, errorFields["error_code"])
        assertEquals(errorResponse, AbelRpcResponse.parse(errorResponse.toJson()))

        val cancelled = AbelRpcResponse.error("req-3", AbelTunnelErrors.CANCELLED, "request cancelled by CANCEL")
        assertEquals(AbelRpcStatus.CANCELLED, cancelled.status)
        assertEquals(cancelled, AbelRpcResponse.parse(cancelled.toJson()))
        val stopped = AbelRpcResponse.error("req-4", AbelTunnelErrors.ESTOP_TRIGGERED, "stopped")
        assertEquals(AbelRpcStatus.ESTOP_TRIGGERED, stopped.status)
        assertEquals(stopped, AbelRpcResponse.parse(stopped.toJson()))

        val wrongVersion = AbelRpcResponse.ok("req-5", protocolVersion = 2)
        assertEquals(2, AbelRpcResponse.parse(wrongVersion.toJson()).protocolVersion)

        val inconsistent = """
            {"type":"rpc_response","protocol_version":1,"request_id":"req-6","ok":true,"status":"ERROR","payload":null}
        """.trimIndent()
        val parseError = assertThrows(AbelTunnelException::class.java) { AbelRpcResponse.parse(inconsistent) }
        assertEquals(AbelTunnelErrors.INVALID_REQUEST, parseError.errorCode)

        val cancelFrame = AbelControlFrame.Cancel("req-7")
        val cancelFields = jsonObject(cancelFrame.toJson())
        assertEquals(setOf("type", "protocol_version", "request_id"), cancelFields.keys)
        assertEquals("CANCEL", cancelFields["type"])
        assertEquals("req-7", cancelFields["request_id"])
        assertEquals(cancelFrame, AbelControlFrame.parse(cancelFrame.toJson()))

        val estopFrame = AbelControlFrame.Estop()
        val estopFields = jsonObject(estopFrame.toJson())
        assertEquals(setOf("type", "protocol_version", "request_id"), estopFields.keys)
        assertEquals("ESTOP", estopFields["type"])
        assertTrue(estopFields.containsKey("request_id"))
        assertNull(estopFields["request_id"])
        assertEquals(estopFrame, AbelControlFrame.parse(estopFrame.toJson()))

        val cancelResult = AbelControlResult.cancelled("req-7", 1)
        val cancelResultFields = jsonObject(cancelResult.toJson())
        assertEquals("control_result", cancelResultFields["type"])
        assertEquals("CANCELLED", cancelResultFields["status"])
        assertEquals(1L, number(cancelResultFields, "cancelled_count"))
        assertEquals(
            setOf("type", "protocol_version", "ok", "status", "message", "request_id", "cancelled_count"),
            cancelResultFields.keys,
        )
        assertEquals(cancelResult, AbelControlResult.parse(cancelResult.toJson()))

        val estopResult = AbelControlResult.estopTriggered(2)
        val estopResultFields = jsonObject(estopResult.toJson())
        assertEquals("ESTOP_TRIGGERED", estopResultFields["status"])
        assertEquals(2L, number(estopResultFields, "cancelled_count"))
        assertFalse(estopResultFields.containsKey("request_id"))
        assertEquals(estopResult, AbelControlResult.parse(estopResult.toJson()))
    }

    @Test
    fun `gated request without preview token is blocked locally before any transport frame`() {
        val transport = RecordingTransport()
        val delays = mutableListOf<Long>()
        val client = preparePairedClient(transport, delays = delays)
        val base = AbelRpcRequest(
            requestId = "gated-1",
            effectTier = EffectTier.GATED,
            toolId = AbelTunnelProtocol.TOOL_DOCTOR,
            previewToken = null,
        )

        val missing = client.call(base)
        assertFalse(missing.ok)
        assertEquals(AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED, missing.errorCode)
        assertEquals(AbelRpcStatus.ERROR, missing.status)
        assertTrue(transport.callRequests.isEmpty())
        assertTrue(delays.isEmpty())

        val blank = client.call(base.copy(requestId = "gated-2", previewToken = "   \t"))
        assertEquals(AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED, blank.errorCode)
        assertTrue(transport.callRequests.isEmpty())

        val allowed = client.call(base.copy(requestId = "gated-3", previewToken = "preview-ok"))
        assertTrue(allowed.ok)
        assertEquals(1, transport.callRequests.size)
        assertEquals("preview-ok", transport.callRequests.single().previewToken)
        assertEquals(0, client.inFlightCount)
    }

    @Test
    fun `client rejects local and remote protocol version mismatches without retrying`() {
        val transport = RecordingTransport()
        val client = preparePairedClient(transport)

        val wrongRequest = AbelRpcRequest(
            protocolVersion = 2,
            requestId = "proto-local",
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_PING,
        )
        val local = client.call(wrongRequest)
        assertEquals(AbelTunnelErrors.PROTOCOL_MISMATCH, local.errorCode)
        assertTrue(transport.callRequests.isEmpty())

        val mismatchTransport = RecordingTransport(
            onCall = { request -> AbelRpcResponse.ok(request.requestId, protocolVersion = 2) },
        )
        val mismatchClient = preparePairedClient(mismatchTransport)
        val remote = mismatchClient.call(
            AbelRpcRequest(
                requestId = "proto-remote",
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_PING,
            ),
        )
        assertEquals(AbelTunnelErrors.PROTOCOL_MISMATCH, remote.errorCode)
        assertEquals(1, mismatchTransport.callRequests.size)

        val pairTransport = RecordingTransport(
            onPair = { AbelPairingResult.success(hostNodeId, clientNodeId, capabilities(), protocolVersion = 2) },
        )
        val store = PairedHostStore()
        val pairClient = AbelTunnelClient(
            transport = pairTransport,
            pairedHostStore = store,
            nowMs = { nowMs },
            delayMs = { error("pairing must not delay") },
        )
        val badPair = pairClient.pair(validTicket(), deviceLabel = "手机")
        assertEquals(AbelTunnelErrors.PROTOCOL_MISMATCH, badPair.errorCode)
        assertTrue(store.listAll().isEmpty())
    }

    @Test
    fun `transient transport errors retry for read only and dry run then succeed`() {
        for (tier in listOf(EffectTier.READ_ONLY, EffectTier.DRY_RUN)) {
            val responses = listOf(
                AbelRpcResponse.error("req-retry", AbelTunnelErrors.CONNECT_TIMEOUT, "timeout"),
                AbelRpcResponse.error("req-retry", AbelTunnelErrors.STREAM_RESET, "reset"),
                AbelRpcResponse.ok("req-retry", linkedMapOf("pong" to true)),
            )
            val index = AtomicInteger(0)
            val transport = RecordingTransport(onCall = { responses[index.getAndIncrement()] })
            val delays = mutableListOf<Long>()
            val client = preparePairedClient(transport, delays = delays)

            val response = client.call(
                AbelRpcRequest(
                    requestId = "req-retry",
                    effectTier = tier,
                    toolId = AbelTunnelProtocol.TOOL_PING,
                ),
            )
            assertTrue(response.ok, "$tier should recover after transient failures")
            assertEquals(3, transport.callRequests.size)
            assertEquals(listOf(400L, 900L), delays)
            assertEquals(0, client.inFlightCount)
        }
    }

    @Test
    fun `thrown transient transport exceptions retry while backend not linked does not`() {
        val attempts = AtomicInteger(0)
        val transientTransport = RecordingTransport(
            onCall = { request ->
                if (attempts.getAndIncrement() == 0) {
                    throw AbelTunnelException(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, "offline")
                }
                AbelRpcResponse.ok(request.requestId, linkedMapOf("pong" to true))
            },
        )
        val delays = mutableListOf<Long>()
        val client = preparePairedClient(transientTransport, delays = delays)
        val recovered = client.call(
            AbelRpcRequest(
                requestId = "req-thrown",
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_PING,
            ),
        )
        assertTrue(recovered.ok)
        assertEquals(2, transientTransport.callRequests.size)
        assertEquals(listOf(400L), delays)

        val unlinkedTransport = RecordingTransport(
            onCall = { throw AbelTunnelException(AbelTunnelErrors.BACKEND_NOT_LINKED, "unlinked") },
        )
        val unlinkedDelays = mutableListOf<Long>()
        val unlinkedClient = preparePairedClient(unlinkedTransport, delays = unlinkedDelays)
        val unlinked = unlinkedClient.call(
            AbelRpcRequest(
                requestId = "req-unlinked",
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_PING,
            ),
        )
        assertEquals(AbelTunnelErrors.BACKEND_NOT_LINKED, unlinked.errorCode)
        assertEquals(1, unlinkedTransport.callRequests.size)
        assertTrue(unlinkedDelays.isEmpty())
    }

    @Test
    fun `gated operations are never retried on transient transport errors`() {
        val transport = RecordingTransport(
            onCall = { request -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.STREAM_RESET, "reset") },
        )
        val delays = mutableListOf<Long>()
        val client = preparePairedClient(transport, delays = delays)
        val response = client.call(
            AbelRpcRequest(
                requestId = "gated-retry",
                effectTier = EffectTier.GATED,
                toolId = AbelTunnelProtocol.TOOL_SLEEP,
                args = mapOf("sleep_ms" to 100L),
                previewToken = "preview-ok",
            ),
        )
        assertEquals(AbelTunnelErrors.STREAM_RESET, response.errorCode)
        assertEquals(1, transport.callRequests.size)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun `paired client reconnects before retrying stale read only call`() {
        val attempts = AtomicInteger(0)
        val transport = RecordingTransport(
            onPair = { AbelPairingResult.success(hostNodeId, clientNodeId, capabilities()) },
            onCall = { request ->
                if (attempts.getAndIncrement() == 0) {
                    throw AbelTunnelException(AbelTunnelErrors.STREAM_RESET, "reset")
                }
                AbelRpcResponse.ok(request.requestId, linkedMapOf("pong" to true))
            },
        )
        val store = PairedHostStore()
        val delays = mutableListOf<Long>()
        val client = AbelTunnelClient(
            transport = transport,
            pairedHostStore = store,
            nowMs = { nowMs },
            delayMs = { delays += it },
        )
        val paired = client.pair(validTicket(), deviceLabel = "测试手机")
        assertTrue(paired.ok)
        val response = client.call(
            AbelRpcRequest(
                requestId = "req-after-pair",
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_PING,
            ),
        )
        assertTrue(response.ok)
        assertEquals(2, transport.callRequests.size)
        assertEquals(listOf(400L), delays)
        assertEquals(3, transport.connectedEndpoints.size)
        transport.connectedEndpoints.forEach { endpoint ->
            assertEquals(hostNodeId, endpoint.hostNodeId)
            assertEquals("127.0.0.1:4000", endpoint.addr)
        }
        assertEquals(0, transport.closeCalls)
    }

    @Test
    fun `pair success reconnects before returning and immediate call succeeds without closing transport`() {
        var connected = false
        var closed = false
        val connects = AtomicInteger(0)
        val closes = AtomicInteger(0)
        var calls = 0
        val transport = object : AbelTunnelTransport {
            override fun connect(endpoint: AbelTunnelEndpoint) {
                if (closed) {
                    throw AbelTunnelException(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, "closed")
                }
                connects.incrementAndGet()
                connected = true
            }

            override fun pair(request: AbelPairRequest): AbelPairingResult {
                if (closed || !connected) {
                    throw AbelTunnelException(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, "unavailable")
                }
                connected = false
                return AbelPairingResult.success(hostNodeId, clientNodeId, capabilities())
            }

            override fun call(request: AbelRpcRequest): AbelRpcResponse {
                if (closed || !connected) {
                    throw AbelTunnelException(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, "unavailable")
                }
                calls++
                return AbelRpcResponse.ok(request.requestId, linkedMapOf("pong" to true))
            }

            override fun cancel(requestId: String): AbelControlResult =
                AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected cancel", requestId)

            override fun estop(): AbelControlResult =
                AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected estop")

            override fun close() {
                closes.incrementAndGet()
                closed = true
                connected = false
            }
        }
        val delays = mutableListOf<Long>()
        val client = AbelTunnelClient(
            transport = transport,
            pairedHostStore = PairedHostStore(),
            nowMs = { nowMs },
            delayMs = { delays += it },
        )
        val paired = client.pair(validTicket(), deviceLabel = "测试手机")
        assertTrue(paired.ok)
        assertEquals(2, connects.get())
        assertEquals(0, closes.get())
        assertEquals(hostNodeId, client.activeHostNodeId())
        val response = client.call(
            AbelRpcRequest(
                requestId = "immediate-after-pair",
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_PING,
            ),
        )
        assertTrue(response.ok)
        assertEquals(1, calls)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun `paired host store persists ticket connect hints for reconnect without credentials`() {
        withTempDirectory { directory ->
            val storeFile = File(directory.toFile(), PairedHostStore.FILE_NAME)
            val store = PairedHostStore(storeFile)
            val endpointJson = """{"id":"$hostNodeId","addrs":[{"Ip":"127.0.0.1:4000"}]}"""
            val relay = "https://relay.example.invalid"
            val ticket = AbelPairingTicket.parse(
                ticketJson(addr = endpointJson, relayHint = relay, hostLabel = "书房主机"),
            )
            val pairTransport = RecordingTransport(
                onPair = { AbelPairingResult.success(hostNodeId, clientNodeId, capabilities()) },
            )
            val client = AbelTunnelClient(
                transport = pairTransport,
                pairedHostStore = store,
                nowMs = { nowMs },
                delayMs = { error("pairing must not delay") },
            )
            assertTrue(client.pair(ticket, deviceLabel = "测试手机").ok)
            val saved = store.find(hostNodeId) ?: error("missing paired host")
            assertEquals(endpointJson, saved.addr)
            assertEquals(relay, saved.relayHint)
            val persisted = storeFile.readText(Charsets.UTF_8)
            assertFalse(persisted.contains("pair_token"))
            assertFalse(persisted.contains(pairToken))

            val reloaded = PairedHostStore(storeFile)
            val reloadedRecord = reloaded.find(hostNodeId) ?: error("missing reloaded host")
            assertEquals(endpointJson, reloadedRecord.addr)
            assertEquals(relay, reloadedRecord.relayHint)
            assertEquals("书房主机", reloadedRecord.displayLabel)

            val reconnectTransport = RecordingTransport()
            val reconnected = AbelTunnelClient(
                transport = reconnectTransport,
                pairedHostStore = reloaded,
                nowMs = { nowMs },
                delayMs = { error("connect must not delay") },
            )
            reconnected.connectPairedHost(hostNodeId)
            assertEquals(
                AbelTunnelEndpoint(hostNodeId, endpointJson, relay),
                reconnectTransport.connectedEndpoints.single(),
            )
        }
    }

    @Test
    fun `gated stream reset never reconnects or retries`() {
        val transport = RecordingTransport(
            onCall = { request -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.STREAM_RESET, "reset") },
        )
        val delays = mutableListOf<Long>()
        val client = preparePairedClient(transport, delays = delays)
        val response = client.call(
            AbelRpcRequest(
                requestId = "gated-no-reconnect",
                effectTier = EffectTier.GATED,
                toolId = AbelTunnelProtocol.TOOL_SLEEP,
                args = mapOf("sleep_ms" to 100L),
                previewToken = "preview-ok",
            ),
        )
        assertEquals(AbelTunnelErrors.STREAM_RESET, response.errorCode)
        assertEquals(1, transport.callRequests.size)
        assertTrue(delays.isEmpty())
        assertEquals(1, transport.connectedEndpoints.size)
    }

    @Test
    fun `auth pairing protocol cancel and estop errors are never retried`() {
        val nonRetryable = listOf(
            AbelTunnelErrors.PEER_UNAUTHORIZED,
            AbelTunnelErrors.PAIR_CODE_INVALID,
            AbelTunnelErrors.PAIR_CODE_EXPIRED,
            AbelTunnelErrors.PAIR_PERSIST_FAILED,
            AbelTunnelErrors.ESTOP_TRIGGERED,
            AbelTunnelErrors.CANCELLED,
            AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED,
            AbelTunnelErrors.PROTOCOL_MISMATCH,
            AbelTunnelErrors.FRAME_TOO_LARGE,
            AbelTunnelErrors.DEADLINE_EXCEEDED,
            AbelTunnelErrors.TOOL_NOT_FOUND,
            AbelTunnelErrors.INVALID_REQUEST,
            AbelTunnelErrors.BACKEND_NOT_LINKED,
        )
        for (code in nonRetryable) {
            val transport = RecordingTransport(
                onCall = { request -> AbelRpcResponse.error(request.requestId, code, "stop") },
            )
            val delays = mutableListOf<Long>()
            val client = preparePairedClient(transport, delays = delays)
            val response = client.call(
                AbelRpcRequest(
                    requestId = "no-retry-$code",
                    effectTier = EffectTier.READ_ONLY,
                    toolId = AbelTunnelProtocol.TOOL_PING,
                ),
            )
            assertEquals(code, response.errorCode, code)
            assertEquals(1, transport.callRequests.size, "$code must not be retried")
            assertTrue(delays.isEmpty(), "$code must not schedule backoff")
        }
    }

    @Test
    fun `retry matrix allows only three transient transport codes for non gated tiers`() {
        assertEquals(20, AbelTunnelErrors.PROTOCOL_ERROR_CODES.size)
        assertEquals(5, AbelTunnelErrors.LOCAL_TRANSPORT_ERROR_CODES.size)
        assertEquals(25, AbelTunnelErrors.ALL_ERROR_CODES.toSet().size)
        val allowed = setOf(
            AbelTunnelErrors.CONNECT_TIMEOUT,
            AbelTunnelErrors.STREAM_RESET,
            AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
        )
        for (code in AbelTunnelErrors.ALL_ERROR_CODES) {
            for (tier in EffectTier.entries) {
                val expected = tier != EffectTier.GATED && code in allowed
                assertEquals(expected, AbelTunnelErrorPolicy.isRetryable(code, tier), "$code/$tier")
            }
        }
    }

    @Test
    fun `pairing persists authorized host without token and reconnect works without pairing code`() {
        withTempDirectory { directory ->
            val storeFile = File(directory.toFile(), PairedHostStore.FILE_NAME)
            val store = PairedHostStore(storeFile)
            val transport = RecordingTransport(
                onPair = { request ->
                    assertEquals(pairToken, request.pairToken)
                    assertEquals("我的手账手机", request.deviceLabel)
                    AbelPairingResult.success(hostNodeId, clientNodeId, capabilities())
                },
            )
            val client = AbelTunnelClient(
                transport = transport,
                pairedHostStore = store,
                nowMs = { nowMs },
                delayMs = { error("pairing must not delay") },
            )
            val paired = client.pair(
                ticket = validTicket(),
                deviceLabel = "我的手账手机",
                displayLabel = "书房主机",
            )
            assertTrue(paired.ok)
            assertEquals(
                listOf(
                    AbelTunnelEndpoint(hostNodeId, "127.0.0.1:4000", null),
                    AbelTunnelEndpoint(hostNodeId, "127.0.0.1:4000", null),
                ),
                transport.connectedEndpoints,
            )

            val record = store.find(hostNodeId) ?: error("paired host missing")
            assertEquals("书房主机", record.displayLabel)
            assertEquals(fingerprint, record.fingerprint)
            assertEquals(nowMs, record.pairedAtEpochMs)
            assertFalse(record.revoked)
            assertEquals(capabilities(), record.capabilities)
            assertEquals(hostNodeId, client.activeHostNodeId())

            val rawFile = storeFile.readText(Charsets.UTF_8)
            assertTrue(rawFile.contains("\"schema\":\"abel-tunnel.paired-hosts.v1\""))
            assertTrue(rawFile.contains(hostNodeId))
            assertFalse(rawFile.contains(pairToken))
            assertFalse(rawFile.contains(alternateToken))
            assertFalse(rawFile.contains("pair_token"))

            val reloadedStore = PairedHostStore(storeFile)
            assertTrue(reloadedStore.isAuthorized(hostNodeId))
            assertEquals(record, reloadedStore.find(hostNodeId))
            val pingTransport = RecordingTransport(
                onCall = { request -> AbelRpcResponse.ok(request.requestId, linkedMapOf("pong" to true)) },
            )
            val reconnectClient = AbelTunnelClient(
                transport = pingTransport,
                pairedHostStore = reloadedStore,
                nowMs = { nowMs + 1_000L },
                delayMs = { error("reconnect ping must not delay") },
            )
            reconnectClient.connectPairedHost(hostNodeId)
            val ping = reconnectClient.call(
                AbelRpcRequest(
                    requestId = "ping-after-reconnect",
                    effectTier = EffectTier.READ_ONLY,
                    toolId = AbelTunnelProtocol.TOOL_PING,
                ),
            )
            assertTrue(ping.ok)
            assertTrue(pingTransport.pairRequests.isEmpty())
            assertEquals(1, pingTransport.connectedEndpoints.size)
            assertEquals(1, pingTransport.callRequests.size)
        }
    }

    @Test
    fun `pairing display name prefers response host label then ticket host label then neutral fallback`() {
        val ticketWithLabel = AbelPairingTicket.parse(ticketJson(hostLabel = " 票据电脑 "))
        assertEquals("票据电脑", ticketWithLabel.hostLabel)

        val storeFromResponse = PairedHostStore()
        val responseTransport = RecordingTransport(
            onPair = {
                AbelPairingResult.success(
                    hostNodeId,
                    clientNodeId,
                    capabilities(),
                    hostLabel = " 回包电脑\u0007 ",
                )
            },
        )
        val responseClient = AbelTunnelClient(
            transport = responseTransport,
            pairedHostStore = storeFromResponse,
            nowMs = { nowMs },
            delayMs = { error("pairing must not delay") },
        )
        assertTrue(responseClient.pair(ticketWithLabel, deviceLabel = "sdk_gphone64_x86_64").ok)
        assertEquals("sdk_gphone64_x86_64", responseTransport.pairRequests.single().deviceLabel)
        assertEquals("回包电脑", storeFromResponse.find(hostNodeId)?.displayLabel)

        val storeFromTicket = PairedHostStore()
        val ticketTransport = RecordingTransport(
            onPair = { AbelPairingResult.success(hostNodeId, clientNodeId, capabilities()) },
        )
        val ticketClient = AbelTunnelClient(
            transport = ticketTransport,
            pairedHostStore = storeFromTicket,
            nowMs = { nowMs },
            delayMs = { error("pairing must not delay") },
        )
        assertTrue(ticketClient.pair(ticketWithLabel, deviceLabel = "sdk_gphone64_x86_64").ok)
        assertEquals("票据电脑", storeFromTicket.find(hostNodeId)?.displayLabel)

        val storeLegacy = PairedHostStore()
        val legacyTransport = RecordingTransport(
            onPair = { AbelPairingResult.success(hostNodeId, clientNodeId, capabilities()) },
        )
        val legacyClient = AbelTunnelClient(
            transport = legacyTransport,
            pairedHostStore = storeLegacy,
            nowMs = { nowMs },
            delayMs = { error("pairing must not delay") },
        )
        assertTrue(legacyClient.pair(validTicket(), deviceLabel = "sdk_gphone64_x86_64").ok)
        assertEquals("我的电脑 · 1a2b", storeLegacy.find(hostNodeId)?.displayLabel)
    }

    @Test
    fun `pair result parses optional host label and legacy responses without it`() {
        val caps = capabilities().toJsonObject()
        val withLabel = StrictJsonCodec.encode(
            mapOf(
                "type" to AbelTunnelProtocol.TYPE_PAIR_RESULT,
                "protocol_version" to AbelTunnelProtocol.PROTOCOL_VERSION,
                "ok" to true,
                "host_node_id" to hostNodeId,
                "client_node_id" to clientNodeId,
                "host_capabilities" to caps,
                "host_label" to " 批次4A直连主机\u0007 ",
            ),
        )
        val parsed = AbelPairingResult.parse(withLabel)
        assertEquals("批次4A直连主机", parsed.hostLabel)
        assertTrue(parsed.toJson().contains("\"host_label\":\"批次4A直连主机\""))

        val legacy = StrictJsonCodec.encode(
            mapOf(
                "type" to AbelTunnelProtocol.TYPE_PAIR_RESULT,
                "protocol_version" to AbelTunnelProtocol.PROTOCOL_VERSION,
                "ok" to true,
                "host_node_id" to hostNodeId,
                "client_node_id" to clientNodeId,
                "host_capabilities" to caps,
            ),
        )
        assertNull(AbelPairingResult.parse(legacy).hostLabel)
        assertFalse(AbelPairingResult.parse(legacy).toJson().contains("host_label"))
    }

    @Test
    fun `expired and rejected pairing tries do not touch transport or persist records`() {
        val expiredTransport = RecordingTransport(
            onPair = { error("expired ticket must not reach transport") },
        )
        val expiredStore = PairedHostStore()
        val expiredClient = AbelTunnelClient(
            transport = expiredTransport,
            pairedHostStore = expiredStore,
            nowMs = { nowMs + 120_000L },
            delayMs = { error("expired pairing must not delay") },
        )
        val expired = expiredClient.pair(validTicket(), deviceLabel = "手机")
        assertEquals(AbelTunnelErrors.PAIR_CODE_EXPIRED, expired.errorCode)
        assertTrue(expiredTransport.connectedEndpoints.isEmpty())
        assertTrue(expiredTransport.pairRequests.isEmpty())
        assertTrue(expiredStore.listAll().isEmpty())

        val rejectedTransport = RecordingTransport(
            onPair = { AbelPairingResult.error(AbelTunnelErrors.PAIR_CODE_INVALID, "invalid or consumed") },
        )
        val rejectedStore = PairedHostStore()
        val rejectedClient = AbelTunnelClient(
            transport = rejectedTransport,
            pairedHostStore = rejectedStore,
            nowMs = { nowMs },
            delayMs = { error("rejected pairing must not delay") },
        )
        val rejected = rejectedClient.pair(validTicket(), deviceLabel = "手机")
        assertEquals(AbelTunnelErrors.PAIR_CODE_INVALID, rejected.errorCode)
        assertEquals(1, rejectedTransport.pairRequests.size)
        assertTrue(rejectedStore.listAll().isEmpty())
    }

    @Test
    fun `revoking host clears local authorization and blocks reconnects and calls`() {
        withTempDirectory { directory ->
            val storeFile = File(directory.toFile(), PairedHostStore.FILE_NAME)
            val store = PairedHostStore(storeFile)
            val transport = RecordingTransport(
                onPair = { AbelPairingResult.success(hostNodeId, clientNodeId, capabilities()) },
            )
            val client = AbelTunnelClient(
                transport = transport,
                pairedHostStore = store,
                nowMs = { nowMs },
                delayMs = { error("revoke flow must not delay") },
            )
            assertTrue(client.pair(validTicket(), deviceLabel = "手机", displayLabel = "书房主机").ok)

            assertTrue(client.revokeHost(hostNodeId))
            assertTrue(client.revokeHost(hostNodeId))
            assertTrue(store.find(hostNodeId)?.revoked == true)
            assertFalse(store.isAuthorized(hostNodeId))
            assertNull(client.activeHostNodeId())

            val afterRevoke = client.call(
                AbelRpcRequest(
                    requestId = "after-revoke",
                    effectTier = EffectTier.READ_ONLY,
                    toolId = AbelTunnelProtocol.TOOL_PING,
                ),
            )
            assertEquals(AbelTunnelErrors.PEER_UNAUTHORIZED, afterRevoke.errorCode)
            assertTrue(transport.callRequests.isEmpty())

            val reconnectError = assertThrows(AbelTunnelException::class.java) {
                client.connectPairedHost(hostNodeId)
            }
            assertEquals(AbelTunnelErrors.PEER_UNAUTHORIZED, reconnectError.errorCode)

            val reloaded = PairedHostStore(storeFile)
            assertFalse(reloaded.isAuthorized(hostNodeId))
            assertEquals(true, reloaded.find(hostNodeId)?.revoked)
        }
    }

    @Test
    fun `paired host store revokes all idempotently and rejects credential fields on load`() {
        withTempDirectory { directory ->
            val storeFile = File(directory.toFile(), PairedHostStore.FILE_NAME)
            val store = PairedHostStore(storeFile)
            val caps = capabilities()
            val hostA = "a".repeat(64)
            val hostC = "c".repeat(64)
            store.recordPairedHost(hostA, "主机一", fingerprint, nowMs, caps)
            store.recordPairedHost(hostC, "主机二", "abcdef12", nowMs + 1, caps)
            assertEquals(2, store.revokeAll())
            assertEquals(0, store.revokeAll())
            assertEquals(0, store.authorizedCount())
            assertTrue(store.listAuthorized().isEmpty())
            assertEquals(2, store.listAll().size)
            val reloaded = PairedHostStore(storeFile)
            assertTrue(reloaded.listAuthorized().isEmpty())
            assertFalse(reloaded.isAuthorized(hostA))
            assertFalse(storeFile.readText(Charsets.UTF_8).contains("pair_token"))

            val tainted = File(directory.toFile(), "tainted.json")
            tainted.writeText(
                """
                {"schema":"abel-tunnel.paired-hosts.v1","hosts":[{
                  "host_node_id":"$hostA","display_label":"主机一","fingerprint":"$fingerprint",
                  "paired_at_epoch_ms":1,"capabilities":{"version":"0.1.0","os":"linux","arch":"x86_64","supported_tiers":["read_only"]},
                  "revoked":false,"pair_token":"$alternateToken"
                }]}
                """.trimIndent(),
                Charsets.UTF_8,
            )
            val corrupt = assertThrows(AbelTunnelException::class.java) { PairedHostStore(tainted) }
            assertEquals(AbelTunnelErrors.INVALID_REQUEST, corrupt.errorCode)
        }
    }

    @Test
    fun `cancel forwards request id clears in flight tracking and returns cancelled`() {
        val transport = BlockingTransport(expectedCalls = 1)
        val delays = mutableListOf<Long>()
        val client = preparePairedClient(transport, delays = delays)
        val result = AtomicReference<AbelRpcResponse>()
        val worker = thread(start = true, name = "abel-cancel-contract-test") {
            result.set(
                client.call(
                    AbelRpcRequest(
                        requestId = "slow-cancel",
                        effectTier = EffectTier.GATED,
                        toolId = AbelTunnelProtocol.TOOL_SLEEP,
                        args = mapOf("sleep_ms" to 60_000L),
                        deadlineMs = 60_000L,
                        previewToken = "preview-ok",
                    ),
                ),
            )
        }
        assertTrue(transport.callStarted.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("slow-cancel"), client.inFlightRequestIds)
        assertEquals(1, client.inFlightCount)

        val control = client.cancel("slow-cancel")
        assertTrue(control.ok)
        assertEquals(AbelRpcStatus.CANCELLED, control.status)
        assertEquals(1, control.cancelledCount)
        assertEquals("slow-cancel", control.requestId)
        assertTrue(transport.cancelCalls.contains("slow-cancel"))

        worker.join(5_000L)
        assertFalse(worker.isAlive)
        val response = result.get() ?: error("worker produced no response")
        assertFalse(response.ok)
        assertEquals(AbelTunnelErrors.CANCELLED, response.errorCode)
        assertEquals(AbelRpcStatus.CANCELLED, response.status)
        assertEquals(0, client.inFlightCount)
        assertTrue(delays.isEmpty())

        val blank = client.cancel("   ")
        assertEquals(AbelTunnelErrors.INVALID_REQUEST, blank.errorCode)
        assertEquals(1, transport.cancelCalls.size)
    }

    @Test
    fun `estop broadcasts to all in flight operations and clears tracking`() {
        val transport = BlockingTransport(expectedCalls = 2)
        val delays = mutableListOf<Long>()
        val client = preparePairedClient(transport, delays = delays)
        val results = arrayOfNulls<AbelRpcResponse>(2)
        val workers = listOf("slow-a", "slow-b").mapIndexed { index, requestId ->
            thread(start = true, name = "abel-estop-contract-test-$index") {
                results[index] = client.call(
                    AbelRpcRequest(
                        requestId = requestId,
                        effectTier = EffectTier.GATED,
                        toolId = AbelTunnelProtocol.TOOL_SLEEP,
                        args = mapOf("sleep_ms" to 60_000L),
                        deadlineMs = 60_000L,
                        previewToken = "preview-ok",
                    ),
                )
            }
        }
        assertTrue(transport.callStarted.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("slow-a", "slow-b"), client.inFlightRequestIds)

        val control = client.estop()
        assertTrue(control.ok)
        assertEquals(AbelRpcStatus.ESTOP_TRIGGERED, control.status)
        assertEquals(2, control.cancelledCount)
        assertEquals(1, transport.estopCalls.get())
        assertEquals(0, client.inFlightCount)

        workers.forEach { it.join(5_000L) }
        assertTrue(workers.none { it.isAlive })
        results.forEach { response ->
            val actual = response ?: error("worker produced no response")
            assertFalse(actual.ok)
            assertEquals(AbelTunnelErrors.ESTOP_TRIGGERED, actual.errorCode)
            assertEquals(AbelRpcStatus.ESTOP_TRIGGERED, actual.status)
        }
        assertEquals(0, client.inFlightCount)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun `unlinked and stub transports return backend not linked without crashing`() {
        val transports = listOf<AbelTunnelTransport>(UnlinkedAbelTunnelTransport(), StubAbelTunnelTransport())
        val request = AbelRpcRequest(
            requestId = "unlinked-1",
            effectTier = EffectTier.READ_ONLY,
            toolId = AbelTunnelProtocol.TOOL_PING,
        )
        for (transport in transports) {
            transport.connect(AbelTunnelEndpoint(hostNodeId))
            val pair = transport.pair(AbelPairRequest(pairToken = pairToken, deviceLabel = "手机"))
            assertEquals(AbelTunnelErrors.BACKEND_NOT_LINKED, pair.errorCode)
            val call = transport.call(request)
            assertEquals(AbelTunnelErrors.BACKEND_NOT_LINKED, call.errorCode)
            assertEquals("unlinked-1", call.requestId)
            val cancel = transport.cancel("unlinked-1")
            assertEquals(AbelTunnelErrors.BACKEND_NOT_LINKED, cancel.errorCode)
            val estop = transport.estop()
            assertEquals(AbelTunnelErrors.BACKEND_NOT_LINKED, estop.errorCode)
            transport.close()
        }

        val defaultClient = AbelTunnelClient(nowMs = { nowMs }, delayMs = { error("unlinked must not delay") })
        val defaultPair = defaultClient.pair(validTicket(), deviceLabel = "手机")
        assertEquals(AbelTunnelErrors.BACKEND_NOT_LINKED, defaultPair.errorCode)
    }

    @Test
    fun `all error codes have natural chinese copy and developer copy carries error code`() {
        val forbiddenTerms = listOf("ALPN", "QUIC", "iroh", "CAS", "L1", "L2", "L3", "RPC")
        for (code in AbelTunnelErrors.ALL_ERROR_CODES) {
            val friendly = AbelTunnelErrorPolicy.describe(code, developerMode = false)
            assertTrue(friendly.isNotBlank(), code)
            assertTrue(friendly.any { it in '\u4e00'..'\u9fff' }, "$code must use natural Chinese copy")
            assertFalse(friendly.contains(code), "$code must not leak its code into non-developer copy")
            for (term in forbiddenTerms) {
                assertFalse(friendly.contains(term, ignoreCase = true), "$code leaked term $term: $friendly")
            }
            val developer = AbelTunnelErrorPolicy.describe(code, developerMode = true)
            assertTrue(developer.startsWith(friendly), code)
            assertTrue(developer.contains(code), "$code developer copy must include standard code")
        }
        val fallback = AbelTunnelErrorPolicy.describe("UNMAPPED_FAILURE", developerMode = false)
        assertTrue(fallback.isNotBlank())
        assertFalse(fallback.contains("UNMAPPED_FAILURE"))
        val fallbackDev = AbelTunnelErrorPolicy.describe("UNMAPPED_FAILURE", developerMode = true)
        assertTrue(fallbackDev.contains("UNMAPPED_FAILURE"))
    }

    @Test
    fun `dedup keys are stable secret free and suppress repeats for 60 seconds`() {
        val key = AbelTunnelErrorPolicy.dedupKey(AbelTunnelErrors.STREAM_RESET, "host_ping")
        val sameKey = AbelTunnelErrorPolicy.dedupKey("  STREAM_RESET  ", "HOST_PING")
        assertEquals(key, sameKey)
        assertFalse(key.contains(pairToken))
        assertFalse(key.contains(hostNodeId))
        assertFalse(key.contains(clientNodeId))
        assertEquals(60_000L, AbelTunnelErrorPolicy.DEDUP_WINDOW_MS)

        var currentTime = nowMs
        val deduper = AbelTunnelDiagnosticDeduper(nowMs = { currentTime })
        assertTrue(deduper.shouldEmit(key))
        assertFalse(deduper.shouldEmit(key))
        currentTime += 59_999L
        assertFalse(deduper.shouldEmit(key))
        currentTime += 1L
        assertTrue(deduper.shouldEmit(key))
        val otherKey = AbelTunnelErrorPolicy.dedupKey(AbelTunnelErrors.CONNECT_TIMEOUT, "host_ping")
        assertTrue(deduper.shouldEmit(otherKey))
    }

    @Test
    fun `stale connection and argv denied errors are registered and mapped`() {
        val forbiddenTerms = listOf(
            "ALPN", "QUIC", "iroh", "JNI", "RPC", "CAS", "daemon",
            "node_id", "nodeid", "preview_token", "client_job_key", "cwd", "argv",
        )
        val expectedPhrases = mapOf(
            AbelTunnelErrors.STALE_CONNECTION to "连接已刷新，请重试刚才的操作",
            AbelTunnelErrors.ARGV_DENIED to "该命令触发主机安全拦截，已拒绝执行",
        )
        for ((code, phrase) in expectedPhrases) {
            assertTrue(code in AbelTunnelErrors.ALL_ERROR_CODES, code)
            assertEquals(code, AbelTunnelErrorPolicy.sanitizeErrorCode("  ${code.lowercase()}  "))
            assertEquals(code, AbelTunnelErrorPolicy.sanitizeErrorCode(" $code "))
            val friendly = AbelTunnelErrorPolicy.describe(code, developerMode = false)
            assertTrue(friendly.contains(phrase), "$code friendly=$friendly")
            assertFalse(friendly.contains(code), "$code leaked code: $friendly")
            for (term in forbiddenTerms) {
                assertFalse(friendly.contains(term, ignoreCase = true), "$code leaked $term: $friendly")
            }
            for (tier in EffectTier.entries) {
                assertFalse(AbelTunnelErrorPolicy.isRetryable(code, tier), "$code/$tier")
            }
        }
        assertTrue(AbelTunnelErrorPolicy.isProtocolErrorCode(AbelTunnelErrors.ARGV_DENIED))
        assertTrue(AbelTunnelErrorPolicy.isLocalTransportErrorCode(AbelTunnelErrors.STALE_CONNECTION))
        assertTrue(AbelTunnelErrors.STALE_CONNECTION in AbelTunnelErrors.LOCAL_TRANSPORT_ERROR_CODES)
        assertTrue(AbelTunnelErrors.ARGV_DENIED in AbelTunnelErrors.PROTOCOL_ERROR_CODES)
    }

    @Test
    fun `concurrent retryable failures use single flight reconnect generation`() {
        val connects = AtomicInteger(0)
        val closes = AtomicInteger(0)
        val barrier = CyclicBarrier(2)
        val connectStarted = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val attemptCounts = Collections.synchronizedMap(HashMap<String, Int>())
        val transport = object : AbelTunnelTransport {
            override fun connect(endpoint: AbelTunnelEndpoint) {
                if (connects.incrementAndGet() > 1) {
                    connectStarted.countDown()
                    assertTrue(
                        releaseConnect.await(5, TimeUnit.SECONDS),
                        "reconnect was not released in time",
                    )
                }
            }

            override fun pair(request: AbelPairRequest): AbelPairingResult =
                AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected pair")

            override fun call(request: AbelRpcRequest): AbelRpcResponse {
                val attempt = synchronized(attemptCounts) {
                    val next = (attemptCounts[request.requestId] ?: 0) + 1
                    attemptCounts[request.requestId] = next
                    next
                }
                if ((request.requestId == "race-a" || request.requestId == "race-b") && attempt == 1) {
                    barrier.await(5, TimeUnit.SECONDS)
                    return AbelRpcResponse.error(
                        requestId = request.requestId,
                        errorCode = AbelTunnelErrors.STREAM_RESET,
                        message = "reset",
                    )
                }
                return AbelRpcResponse.ok(request.requestId, linkedMapOf("pong" to true))
            }

            override fun cancel(requestId: String): AbelControlResult =
                AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected cancel", requestId)

            override fun estop(): AbelControlResult =
                AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected estop")

            override fun close() {
                closes.incrementAndGet()
            }
        }
        val client = preparePairedClient(transport, delays = mutableListOf())
        val pool = Executors.newFixedThreadPool(3)
        try {
            val first = pool.submit<AbelRpcResponse> {
                client.call(
                    AbelRpcRequest(
                        requestId = "race-a",
                        effectTier = EffectTier.READ_ONLY,
                        toolId = AbelTunnelProtocol.TOOL_PING,
                    ),
                )
            }
            val second = pool.submit<AbelRpcResponse> {
                client.call(
                    AbelRpcRequest(
                        requestId = "race-b",
                        effectTier = EffectTier.READ_ONLY,
                        toolId = AbelTunnelProtocol.TOOL_PING,
                    ),
                )
            }
            assertTrue(connectStarted.await(5, TimeUnit.SECONDS), "reconnect did not start")
            val normal = pool.submit<AbelRpcResponse> {
                client.call(
                    AbelRpcRequest(
                        requestId = "normal-during-reconnect",
                        effectTier = EffectTier.READ_ONLY,
                        toolId = AbelTunnelProtocol.TOOL_PING,
                    ),
                )
            }.get(5, TimeUnit.SECONDS)
            assertTrue(normal.ok, "normal call should not be serialized behind reconnect")
            releaseConnect.countDown()
            assertTrue(first.get(5, TimeUnit.SECONDS).ok)
            assertTrue(second.get(5, TimeUnit.SECONDS).ok)
            assertEquals(0, closes.get(), "reconnect must not permanently close the shared transport")
            assertEquals(2, connects.get(), "single-flight reconnect must connect only once beyond setup")
        } finally {
            releaseConnect.countDown()
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private fun ticketJson(
        schema: String = AbelTunnelProtocol.PAIRING_SCHEMA,
        hostNodeId: String = this.hostNodeId,
        addr: String? = "127.0.0.1:4000",
        relayHint: String? = null,
        tokenValue: String = pairToken,
        fingerprintValue: String = fingerprint,
        expiresAt: String = expiresAtText,
        ttlSecs: Long = 120L,
        omitHostNodeId: Boolean = false,
        omitFingerprint: Boolean = false,
        omitToken: Boolean = false,
        omitExpiresAt: Boolean = false,
        omitTtl: Boolean = false,
        hostLabel: String? = null,
    ): String {
        val fields = linkedMapOf<String, Any?>()
        fields["schema"] = schema
        if (!omitHostNodeId) fields["host_node_id"] = hostNodeId
        if (addr != null) fields["addr"] = addr
        if (relayHint != null) fields["relay_hint"] = relayHint
        if (hostLabel != null) fields["host_label"] = hostLabel
        if (!omitToken) fields["pair_token"] = tokenValue
        if (!omitFingerprint) fields["fingerprint"] = fingerprintValue
        if (!omitExpiresAt) fields["expires_at"] = expiresAt
        if (!omitTtl) fields["ttl_secs"] = ttlSecs
        return StrictJsonCodec.encode(fields)
    }

    private fun validTicket(): AbelPairingTicket = AbelPairingTicket.parse(ticketJson())

    private fun capabilities(): HostCapabilities = HostCapabilities(
        version = "0.1.0-m10",
        os = "linux",
        arch = "x86_64",
        supportedTiers = AbelTunnelProtocol.SUPPORTED_TIERS.toList(),
    )

    private fun preparePairedClient(
        transport: AbelTunnelTransport,
        store: PairedHostStore = PairedHostStore(),
        delays: MutableList<Long> = mutableListOf(),
        now: () -> Long = { nowMs },
        developerMode: () -> Boolean = { false },
    ): AbelTunnelClient {
        store.recordPairedHost(
            hostNodeId = hostNodeId,
            displayLabel = "书房主机",
            fingerprint = fingerprint,
            pairedAtEpochMs = nowMs,
            capabilities = capabilities(),
        )
        val client = AbelTunnelClient(
            transport = transport,
            pairedHostStore = store,
            nowMs = now,
            delayMs = { delays += it },
            developerMode = developerMode,
        )
        client.connectPairedHost(hostNodeId)
        return client
    }

    private fun jsonObject(raw: String): Map<String, Any?> = StrictJsonCodec().parseObject(raw)

    private fun number(obj: Map<String, Any?>, key: String): Long =
        (obj[key] as JsonNumber)?.asLongOrNull() ?: error("missing number field $key")

    private fun withTempDirectory(block: (Path) -> Unit) {
        val directory = Files.createTempDirectory("abel-tunnel-contract-")
        try {
            block(directory)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private class RecordingTransport(
        private val onConnect: (AbelTunnelEndpoint) -> Unit = {},
        private val onPair: (AbelPairRequest) -> AbelPairingResult = {
            AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected pair request")
        },
        private val onCall: (AbelRpcRequest) -> AbelRpcResponse = { request ->
            AbelRpcResponse.ok(request.requestId, linkedMapOf("pong" to true))
        },
        private val onCancel: (String) -> AbelControlResult = { requestId ->
            AbelControlResult.cancelled(requestId, 1)
        },
        private val onEstop: () -> AbelControlResult = { AbelControlResult.estopTriggered(1) },
    ) : AbelTunnelTransport {
        val connectedEndpoints = mutableListOf<AbelTunnelEndpoint>()
        val pairRequests = mutableListOf<AbelPairRequest>()
        val callRequests = mutableListOf<AbelRpcRequest>()
        val cancelledIds = mutableListOf<String>()
        var estopCalls = 0
        var closeCalls = 0

        override fun connect(endpoint: AbelTunnelEndpoint) {
            connectedEndpoints += endpoint
            onConnect(endpoint)
        }

        override fun pair(request: AbelPairRequest): AbelPairingResult {
            pairRequests += request
            return onPair(request)
        }

        override fun call(request: AbelRpcRequest): AbelRpcResponse {
            callRequests += request
            return onCall(request)
        }

        override fun cancel(requestId: String): AbelControlResult {
            cancelledIds += requestId
            return onCancel(requestId)
        }

        override fun estop(): AbelControlResult {
            estopCalls++
            return onEstop()
        }

        override fun close() {
            closeCalls++
        }
    }

    private class BlockingTransport(expectedCalls: Int) : AbelTunnelTransport {
        val callStarted = CountDownLatch(expectedCalls)
        private val release = CountDownLatch(1)
        val cancelCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val estopCalls = AtomicInteger(0)
        private val outcome = AtomicReference<String?>(null)

        override fun connect(endpoint: AbelTunnelEndpoint) = Unit

        override fun pair(request: AbelPairRequest): AbelPairingResult =
            AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected pair request")

        override fun call(request: AbelRpcRequest): AbelRpcResponse {
            callStarted.countDown()
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw AssertionError("test transport was not released")
            }
            return when (outcome.get()) {
                AbelTunnelErrors.CANCELLED -> AbelRpcResponse.error(
                    requestId = request.requestId,
                    errorCode = AbelTunnelErrors.CANCELLED,
                    message = "request cancelled",
                )
                AbelTunnelErrors.ESTOP_TRIGGERED -> AbelRpcResponse.error(
                    requestId = request.requestId,
                    errorCode = AbelTunnelErrors.ESTOP_TRIGGERED,
                    message = "emergency stop",
                )
                else -> AbelRpcResponse.ok(request.requestId, linkedMapOf("pong" to true))
            }
        }

        override fun cancel(requestId: String): AbelControlResult {
            cancelCalls += requestId
            outcome.set(AbelTunnelErrors.CANCELLED)
            release.countDown()
            return AbelControlResult.cancelled(requestId, 1)
        }

        override fun estop(): AbelControlResult {
            estopCalls.incrementAndGet()
            outcome.set(AbelTunnelErrors.ESTOP_TRIGGERED)
            release.countDown()
            return AbelControlResult.estopTriggered(2)
        }

        override fun close() = Unit
    }
}
