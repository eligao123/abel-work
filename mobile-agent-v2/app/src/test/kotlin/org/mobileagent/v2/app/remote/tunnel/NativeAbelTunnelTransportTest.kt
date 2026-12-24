package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.nio.file.Files

private const val TEST_HOST_ID = "host-node-test-1"
private const val TEST_CLIENT_ID = "client-node-test-1"

private inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T {
    try {
        block()
    } catch (error: Throwable) {
        if (error is T) return error
        throw AssertionError("unexpected exception type: ${error.javaClass.name}", error)
    }
    throw AssertionError("expected ${T::class.java.simpleName} but nothing was thrown")
}

private fun withTempDir(block: (File) -> Unit) {
    val dir = Files.createTempDirectory("abel-native-transport-test").toFile()
    try {
        block(dir)
    } finally {
        dir.deleteRecursively()
    }
}

private fun okEnvelope(data: Any?): String =
    StrictJsonCodec.encode(linkedMapOf("ok" to true, "data" to data))

private fun errorEnvelope(code: String, message: String = "test failure"): String =
    StrictJsonCodec.encode(linkedMapOf("ok" to false, "error_code" to code, "message" to message))

private fun hostCapabilities(): Map<String, Any?> = linkedMapOf(
    "version" to "0.1.0",
    "os" to "linux",
    "arch" to "x86_64",
    "supported_tiers" to listOf("read_only", "dry_run", "gated"),
)

private fun pairSuccess(hostNodeId: String = TEST_HOST_ID): Map<String, Any?> = linkedMapOf(
    "type" to AbelTunnelProtocol.TYPE_PAIR_RESULT,
    "protocol_version" to AbelTunnelProtocol.PROTOCOL_VERSION,
    "ok" to true,
    "host_node_id" to hostNodeId,
    "client_node_id" to TEST_CLIENT_ID,
    "host_capabilities" to hostCapabilities(),
)

private fun rpcSuccess(
    requestId: String,
    payload: Any? = linkedMapOf("pong" to true),
): Map<String, Any?> = linkedMapOf(
    "type" to AbelTunnelProtocol.TYPE_RPC_RESPONSE,
    "protocol_version" to AbelTunnelProtocol.PROTOCOL_VERSION,
    "request_id" to requestId,
    "ok" to true,
    "status" to AbelRpcStatus.OK.wire,
    "payload" to payload,
)

private fun controlSuccess(
    status: String,
    requestId: String?,
    cancelledCount: Int = 1,
): Map<String, Any?> {
    val fields = linkedMapOf<String, Any?>(
        "type" to AbelTunnelProtocol.TYPE_CONTROL_RESULT,
        "protocol_version" to AbelTunnelProtocol.PROTOCOL_VERSION,
        "ok" to true,
        "status" to status,
        "cancelled_count" to cancelledCount,
    )
    if (requestId != null) fields["request_id"] = requestId
    return fields
}

private fun testPairToken(): String = "ab".repeat(32)

private fun validTicket(
    hostNodeId: String = TEST_HOST_ID,
    pairToken: String = testPairToken(),
): AbelPairingTicket = AbelPairingTicket(
    schema = AbelTunnelProtocol.PAIRING_SCHEMA,
    hostNodeId = hostNodeId,
    addr = null,
    relayHint = null,
    pairToken = pairToken,
    fingerprint = "deadbeef",
    expiresAt = "2999-01-01T00:00:00Z",
    ttlSecs = 120L,
)

private class FakeBindings : AbelTunnelNativeBindings {
    var linked: Boolean = true
    var createCalls: Int = 0
    var closeCalls: Int = 0
    var handle: Long = 42L
    var nodeId: String = TEST_CLIENT_ID
    var createThrowsUnsatisfiedLinkError: Boolean = false
    val calls: MutableList<String> = mutableListOf()

    var connectReply: String = okEnvelope(linkedMapOf("connected" to true, "host_node_id" to TEST_HOST_ID))
    var pairReply: String = okEnvelope(pairSuccess())
    var callReply: String = okEnvelope(rpcSuccess("req-1"))
    var cancelReply: String = okEnvelope(controlSuccess(AbelTunnelErrors.CANCELLED, "req-1", 1))
    var estopReply: String = okEnvelope(controlSuccess(AbelTunnelErrors.ESTOP_TRIGGERED, null, 2))
    var clientNodeIdReplyOverride: String? = null

    var lastEndpointJson: String? = null
    var lastTicketJson: String? = null
    var lastRequestJson: String? = null

    override fun isLinked(): Boolean = linked

    override fun create(stateDir: String): String {
        calls += "create"
        if (createThrowsUnsatisfiedLinkError) {
            throw UnsatisfiedLinkError("simulated missing symbol")
        }
        createCalls++
        return okEnvelope(linkedMapOf("handle" to handle, "client_node_id" to nodeId))
    }

    override fun clientNodeId(handle: Long): String {
        calls += "clientNodeId:$handle"
        return clientNodeIdReplyOverride ?: okEnvelope(linkedMapOf("client_node_id" to nodeId))
    }

    override fun connect(handle: Long, endpointJson: String): String {
        calls += "connect:$handle"
        lastEndpointJson = endpointJson
        return connectReply
    }

    override fun pair(handle: Long, ticketJson: String, deviceLabel: String): String {
        calls += "pair:$handle:$deviceLabel"
        lastTicketJson = ticketJson
        return pairReply
    }

    override fun call(handle: Long, requestJson: String): String {
        calls += "call:$handle"
        lastRequestJson = requestJson
        return callReply
    }

    override fun cancel(handle: Long, requestId: String): String {
        calls += "cancel:$handle:$requestId"
        return cancelReply
    }

    override fun estop(handle: Long): String {
        calls += "estop:$handle"
        return estopReply
    }

    override fun close(handle: Long): String {
        calls += "close:$handle"
        closeCalls++
        return okEnvelope(linkedMapOf("closed" to true))
    }
}

internal class NativeAbelTunnelTransportTest {
    @Test
    fun unlinkedNativeBridgeFailsClosedWithBackendNotLinked() {
        withTempDir { dir ->
            val transport = NativeAbelTunnelTransport(dir)
            val pairRequest = AbelPairRequest(pairToken = testPairToken(), deviceLabel = "pixel")
            val rpcRequest = AbelRpcRequest(
                requestId = "req-1",
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_PING,
            )

            assertEquals(
                AbelTunnelErrors.BACKEND_NOT_LINKED,
                expectThrows<AbelTunnelException> { transport.connect(AbelTunnelEndpoint(TEST_HOST_ID)) }.errorCode,
            )
            assertEquals(
                AbelTunnelErrors.BACKEND_NOT_LINKED,
                expectThrows<AbelTunnelException> { transport.pair(pairRequest) }.errorCode,
            )
            assertEquals(
                AbelTunnelErrors.BACKEND_NOT_LINKED,
                expectThrows<AbelTunnelException> { transport.call(rpcRequest) }.errorCode,
            )
            assertEquals(
                AbelTunnelErrors.BACKEND_NOT_LINKED,
                expectThrows<AbelTunnelException> { transport.cancel("req-1") }.errorCode,
            )
            assertEquals(
                AbelTunnelErrors.BACKEND_NOT_LINKED,
                expectThrows<AbelTunnelException> { transport.estop() }.errorCode,
            )
            assertFalse(AbelTunnelJniBridge.isLinked())
            assertTrue(transport.toString().contains("linked=false"))

            transport.close()
            transport.close()
            assertEquals(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                expectThrows<AbelTunnelException> { transport.estop() }.errorCode,
            )
            assertEquals(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                expectThrows<AbelTunnelException> { transport.connect(AbelTunnelEndpoint(TEST_HOST_ID)) }.errorCode,
            )

            val client = AbelTunnelClient(NativeAbelTunnelTransport(dir))
            val pairing = client.pair(validTicket(), "pixel")
            assertFalse(pairing.ok)
            assertEquals(AbelTunnelErrors.BACKEND_NOT_LINKED, pairing.errorCode)
            assertEquals(AbelTunnelErrors.BACKEND_NOT_LINKED, client.estop().errorCode)
            assertEquals(AbelTunnelErrors.BACKEND_NOT_LINKED, client.cancel("req-1").errorCode)
            client.close()
        }
    }

    @Test
    fun unlinkedBindingsReportBackendNotLinkedWithoutCreatingHandle() {
        withTempDir { dir ->
            val fake = FakeBindings().apply { linked = false }
            val transport = NativeAbelTunnelTransport(dir, fake)
            assertEquals(
                AbelTunnelErrors.BACKEND_NOT_LINKED,
                expectThrows<AbelTunnelException> { transport.connect(AbelTunnelEndpoint(TEST_HOST_ID)) }.errorCode,
            )
            assertEquals(0, fake.createCalls)
            assertTrue(fake.calls.isEmpty())
            transport.close()
            assertEquals(0, fake.closeCalls)
        }
    }

    @Test
    fun handleIsCreatedOnceAndCloseIsIdempotent() {
        withTempDir { dir ->
            val fake = FakeBindings()
            val transport = NativeAbelTunnelTransport(dir, fake)
            transport.connect(
                AbelTunnelEndpoint(
                    hostNodeId = TEST_HOST_ID,
                    addr = "{\"id\":\"host-node-test-1\",\"addrs\":[]}",
                    relayHint = "https://relay.example",
                ),
            )
            transport.connect(AbelTunnelEndpoint(TEST_HOST_ID))
            assertEquals(1, fake.createCalls)
            assertEquals(1, fake.calls.count { it == "clientNodeId:42" })
            assertEquals(2, fake.calls.count { it.startsWith("connect:42") })
            assertEquals(TEST_CLIENT_ID, transport.clientNodeId)
            val endpointJson = fake.lastEndpointJson
            assertNotNull(endpointJson)
            val endpointFields = StrictJsonCodec().parseObject(endpointJson!!)
            assertEquals(TEST_HOST_ID, endpointFields["host_node_id"])

            transport.close()
            transport.close()
            assertEquals(1, fake.closeCalls)
            val callsAtClose = fake.calls.size

            val pairRequest = AbelPairRequest(pairToken = testPairToken(), deviceLabel = "pixel")
            val rpcRequest = AbelRpcRequest(
                requestId = "req-1",
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_PING,
            )
            assertEquals(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                expectThrows<AbelTunnelException> { transport.connect(AbelTunnelEndpoint(TEST_HOST_ID)) }.errorCode,
            )
            assertEquals(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                expectThrows<AbelTunnelException> { transport.pair(pairRequest) }.errorCode,
            )
            assertEquals(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                expectThrows<AbelTunnelException> { transport.call(rpcRequest) }.errorCode,
            )
            assertEquals(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                expectThrows<AbelTunnelException> { transport.cancel("req-1") }.errorCode,
            )
            assertEquals(
                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                expectThrows<AbelTunnelException> { transport.estop() }.errorCode,
            )
            assertEquals(callsAtClose, fake.calls.size)
        }
    }

    @Test
    fun parsesPairCallCancelAndEstopEnvelopes() {
        withTempDir { dir ->
            val fake = FakeBindings()
            val token = testPairToken()
            fake.pairReply = okEnvelope(pairSuccess())
            fake.callReply = okEnvelope(
                rpcSuccess("req-1", linkedMapOf("pong" to true, "version" to "0.1.0")),
            )
            fake.cancelReply = okEnvelope(controlSuccess(AbelTunnelErrors.CANCELLED, "req-1", 1))
            fake.estopReply = okEnvelope(controlSuccess(AbelTunnelErrors.ESTOP_TRIGGERED, null, 2))
            val transport = NativeAbelTunnelTransport(dir, fake)
            transport.connect(
                AbelTunnelEndpoint(
                    hostNodeId = TEST_HOST_ID,
                    addr = "{\"id\":\"host-node-test-1\",\"addrs\":[]}",
                    relayHint = "https://relay.example",
                ),
            )
            val endpointFields = StrictJsonCodec().parseObject(fake.lastEndpointJson!!)
            assertEquals("{\"id\":\"host-node-test-1\",\"addrs\":[]}", endpointFields["addr"])
            assertEquals("https://relay.example", endpointFields["relay_hint"])

            val pairRequest = AbelPairRequest(pairToken = token, deviceLabel = "Pixel 8")
            assertFalse(pairRequest.toString().contains(token))
            val pairResult = transport.pair(pairRequest)
            assertTrue(pairResult.ok)
            assertEquals(TEST_HOST_ID, pairResult.hostNodeId)
            assertEquals(TEST_CLIENT_ID, pairResult.clientNodeId)
            assertEquals(listOf("read_only", "dry_run", "gated"), pairResult.hostCapabilities!!.supportedTiers)
            val ticketFields = StrictJsonCodec().parseObject(fake.lastTicketJson!!)
            assertEquals(AbelTunnelProtocol.PAIRING_SCHEMA, ticketFields["schema"])
            assertEquals(TEST_HOST_ID, ticketFields["host_node_id"])
            assertEquals(token, ticketFields["pair_token"])
            assertEquals("Pixel 8", ticketFields["device_label"])
            assertEquals("https://relay.example", ticketFields["relay_hint"])

            val rpcRequest = AbelRpcRequest(
                requestId = "req-1",
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_PING,
            )
            val response = transport.call(rpcRequest)
            assertTrue(response.ok)
            assertEquals(AbelRpcStatus.OK, response.status)
            assertEquals("req-1", response.requestId)
            assertEquals(true, response.payloadObject()?.get("pong"))
            assertEquals("0.1.0", response.payloadObject()?.get("version"))

            val cancelled = transport.cancel("req-1")
            assertTrue(cancelled.ok)
            assertEquals(AbelRpcStatus.CANCELLED, cancelled.status)
            assertEquals("req-1", cancelled.requestId)
            assertEquals(1, cancelled.cancelledCount)

            val stopped = transport.estop()
            assertTrue(stopped.ok)
            assertEquals(AbelRpcStatus.ESTOP_TRIGGERED, stopped.status)
            assertEquals(2, stopped.cancelledCount)

            val rendered = transport.toString()
            assertFalse(rendered.contains(token))
            assertFalse(rendered.contains(dir.absolutePath))
            transport.close()
        }
    }

    @Test
    fun protocolAndLocalErrorCodesPassThroughWithoutLoss() {
        withTempDir { dir ->
            val fake = FakeBindings()
            val transport = NativeAbelTunnelTransport(dir, fake)
            transport.connect(AbelTunnelEndpoint(TEST_HOST_ID))
            val rpcRequest = AbelRpcRequest(
                requestId = "req-err",
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_DOCTOR,
            )
            val allCodes = AbelTunnelErrors.ALL_ERROR_CODES + AbelTunnelErrors.DOCTOR_FAILED
            assertEquals(26, allCodes.size)
            for (code in allCodes) {
                fake.callReply = errorEnvelope(code, "safe failure message")
                val error = expectThrows<AbelTunnelException> { transport.call(rpcRequest) }
                assertEquals(code, error.errorCode)
                assertEquals(code, error.code)
                assertEquals("safe failure message", error.message)
            }

            val pairRequest = AbelPairRequest(pairToken = testPairToken(), deviceLabel = "pixel")
            for (code in listOf(
                AbelTunnelErrors.PAIR_CODE_INVALID,
                AbelTunnelErrors.PAIR_CODE_EXPIRED,
                AbelTunnelErrors.PEER_UNAUTHORIZED,
                AbelTunnelErrors.PROTOCOL_MISMATCH,
                AbelTunnelErrors.PAIR_PERSIST_FAILED,
            )) {
                fake.pairReply = errorEnvelope(code, "pair rejected")
                assertEquals(code, expectThrows<AbelTunnelException> { transport.pair(pairRequest) }.errorCode)
            }

            for (code in listOf(
                AbelTunnelErrors.CANCELLED,
                AbelTunnelErrors.PEER_UNAUTHORIZED,
                AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED,
                AbelTunnelErrors.PROTOCOL_MISMATCH,
            )) {
                fake.cancelReply = errorEnvelope(code, "control rejected")
                assertEquals(code, expectThrows<AbelTunnelException> { transport.cancel("req-err") }.errorCode)
            }

            for (code in listOf(
                AbelTunnelErrors.ESTOP_TRIGGERED,
                AbelTunnelErrors.PEER_UNAUTHORIZED,
                AbelTunnelErrors.CANCELLED,
            )) {
                fake.estopReply = errorEnvelope(code, "estop rejected")
                assertEquals(code, expectThrows<AbelTunnelException> { transport.estop() }.errorCode)
            }

            fake.callReply = errorEnvelope(AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED, "preview token required")
            val gatedRequest = AbelRpcRequest(
                requestId = "req-gated",
                effectTier = EffectTier.GATED,
                toolId = AbelTunnelProtocol.TOOL_PING,
            )
            assertEquals(
                AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED,
                expectThrows<AbelTunnelException> { transport.call(gatedRequest) }.errorCode,
            )
            transport.close()
        }
    }

    @Test
    fun invalidNativeEnvelopesFailClosedWithoutReflectingRawContent() {
        withTempDir { dir ->
            val fake = FakeBindings()
            val transport = NativeAbelTunnelTransport(dir, fake)
            transport.connect(AbelTunnelEndpoint(TEST_HOST_ID))
            val token = testPairToken()
            val pairRequest = AbelPairRequest(pairToken = token, deviceLabel = "pixel")
            val malformedReplies = listOf(
                "not-json",
                "[]",
                "{}",
                "{\"ok\":true}",
                "{\"ok\":true,\"data\":\"not-an-object\"}",
                "{\"ok\":false}",
                errorEnvelope("UNKNOWN_CODE", "unexpected"),
                "{\"ok\":true,\"ok\":true,\"data\":{}}",
                "{\"broken\":\"$token\"}",
            )
            for (reply in malformedReplies) {
                fake.pairReply = reply
                val error = expectThrows<AbelTunnelException> { transport.pair(pairRequest) }
                assertEquals(AbelTunnelErrors.INVALID_REQUEST, error.errorCode)
                assertFalse(error.message.orEmpty().contains(token))
                assertFalse(error.message.orEmpty().contains("not-json"))
            }

            val rpcRequest = AbelRpcRequest(
                requestId = "req-1",
                effectTier = EffectTier.READ_ONLY,
                toolId = AbelTunnelProtocol.TOOL_PING,
            )
            fake.callReply = okEnvelope(
                linkedMapOf(
                    "type" to AbelTunnelProtocol.TYPE_RPC_RESPONSE,
                    "protocol_version" to 1,
                    "request_id" to "other-request",
                    "ok" to true,
                    "status" to "OK",
                    "payload" to null,
                ),
            )
            assertEquals(
                AbelTunnelErrors.INVALID_REQUEST,
                expectThrows<AbelTunnelException> { transport.call(rpcRequest) }.errorCode,
            )
            fake.callReply = "garbage"
            assertEquals(
                AbelTunnelErrors.INVALID_REQUEST,
                expectThrows<AbelTunnelException> { transport.call(rpcRequest) }.errorCode,
            )
            fake.callReply = okEnvelope(
                linkedMapOf(
                    "type" to AbelTunnelProtocol.TYPE_RPC_RESPONSE,
                    "protocol_version" to 2,
                    "request_id" to "req-1",
                    "ok" to true,
                    "status" to "OK",
                    "payload" to null,
                ),
            )
            assertEquals(
                AbelTunnelErrors.PROTOCOL_MISMATCH,
                expectThrows<AbelTunnelException> { transport.call(rpcRequest) }.errorCode,
            )

            fake.cancelReply = okEnvelope(
                linkedMapOf(
                    "type" to AbelTunnelProtocol.TYPE_CONTROL_RESULT,
                    "protocol_version" to 1,
                    "ok" to true,
                    "status" to "CANCELLED",
                    "request_id" to "other-request",
                    "cancelled_count" to 0,
                ),
            )
            assertEquals(
                AbelTunnelErrors.INVALID_REQUEST,
                expectThrows<AbelTunnelException> { transport.cancel("req-1") }.errorCode,
            )
            fake.estopReply = "[]"
            assertEquals(
                AbelTunnelErrors.INVALID_REQUEST,
                expectThrows<AbelTunnelException> { transport.estop() }.errorCode,
            )
            assertEquals(
                AbelTunnelErrors.INVALID_REQUEST,
                expectThrows<AbelTunnelException> { transport.cancel("   ") }.errorCode,
            )
            transport.close()
        }
    }

    @Test
    fun pairForwardsOptionalStrongboxPubkeyInTicketContext() {
        withTempDir { dir ->
            val fake = FakeBindings()
            val transport = NativeAbelTunnelTransport(dir, fake)
            transport.connect(AbelTunnelEndpoint(TEST_HOST_ID))
            val token = testPairToken()
            val pubkey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtestNativeForward123456"

            fake.pairReply = okEnvelope(pairSuccess())
            transport.pair(
                AbelPairRequest(
                    pairToken = token,
                    deviceLabel = "s24",
                    strongboxPubkeySpkiB64 = "  $pubkey  ",
                ),
            )
            val withKeyJson = StrictJsonCodec().parseObject(requireNotNull(fake.lastTicketJson))
            assertEquals(pubkey, withKeyJson["strongbox_pubkey_spki_b64"])

            fake.pairReply = okEnvelope(pairSuccess())
            transport.pair(
                AbelPairRequest(
                    pairToken = token,
                    deviceLabel = "s24",
                    strongboxPubkeySpkiB64 = null,
                ),
            )
            val withoutKeyJson = StrictJsonCodec().parseObject(requireNotNull(fake.lastTicketJson))
            assertFalse(withoutKeyJson.containsKey("strongbox_pubkey_spki_b64"))
            transport.close()
        }
    }

    @Test
    fun pairErrorsRedactPairTokenFromMessagesAndToString() {
        withTempDir { dir ->
            val fake = FakeBindings()
            val transport = NativeAbelTunnelTransport(dir, fake)
            transport.connect(AbelTunnelEndpoint(TEST_HOST_ID))
            val token = testPairToken()
            fake.pairReply = errorEnvelope(AbelTunnelErrors.PAIR_CODE_INVALID, "rejected token $token")
            val error = expectThrows<AbelTunnelException> {
                transport.pair(AbelPairRequest(pairToken = token, deviceLabel = "pixel"))
            }
            assertEquals(AbelTunnelErrors.PAIR_CODE_INVALID, error.errorCode)
            assertFalse(error.message.orEmpty().contains(token))
            assertTrue(error.message.orEmpty().contains("<redacted>"))
            assertFalse(transport.toString().contains(token))
            assertFalse(AbelTunnelJniBridge.toString().contains(token))
            transport.close()
        }
    }

    @Test
    fun mismatchedPairHostAndCapabilitiesAreRejected() {
        withTempDir { dir ->
            val fake = FakeBindings()
            val transport = NativeAbelTunnelTransport(dir, fake)
            transport.connect(AbelTunnelEndpoint(TEST_HOST_ID))
            val pairRequest = AbelPairRequest(pairToken = testPairToken(), deviceLabel = "pixel")
            fake.pairReply = okEnvelope(pairSuccess(hostNodeId = "different-host"))
            assertEquals(
                AbelTunnelErrors.INVALID_REQUEST,
                expectThrows<AbelTunnelException> { transport.pair(pairRequest) }.errorCode,
            )
            fake.pairReply = okEnvelope(
                linkedMapOf(
                    "type" to AbelTunnelProtocol.TYPE_PAIR_RESULT,
                    "protocol_version" to 1,
                    "ok" to true,
                    "host_node_id" to TEST_HOST_ID,
                    "client_node_id" to TEST_CLIENT_ID,
                    "host_capabilities" to linkedMapOf(
                        "version" to "0.1.0",
                        "os" to "linux",
                        "arch" to "x86_64",
                        "supported_tiers" to emptyList<String>(),
                    ),
                ),
            )
            assertEquals(
                AbelTunnelErrors.INVALID_REQUEST,
                expectThrows<AbelTunnelException> { transport.pair(pairRequest) }.errorCode,
            )
            transport.close()
        }
    }

    @Test
    fun nativeLinkageFailureMapsToBackendNotLinked() {
        withTempDir { dir ->
            val fake = FakeBindings().apply { createThrowsUnsatisfiedLinkError = true }
            val transport = NativeAbelTunnelTransport(dir, fake)
            assertEquals(
                AbelTunnelErrors.BACKEND_NOT_LINKED,
                expectThrows<AbelTunnelException> { transport.connect(AbelTunnelEndpoint(TEST_HOST_ID)) }.errorCode,
            )
            assertEquals(0, fake.closeCalls)
            transport.close()
            assertEquals(0, fake.closeCalls)
        }
    }

    @Test
    fun worksWithAbelTunnelClientAndPreservesLocalPreviewGate() {
        withTempDir { dir ->
            val fake = FakeBindings()
            fake.pairReply = okEnvelope(pairSuccess())
            fake.callReply = okEnvelope(rpcSuccess("req-client-1"))
            fake.cancelReply = okEnvelope(controlSuccess(AbelTunnelErrors.CANCELLED, "req-client-1", 1))
            fake.estopReply = okEnvelope(controlSuccess(AbelTunnelErrors.ESTOP_TRIGGERED, null, 1))
            val store = PairedHostStore.inDirectory(dir)
            val transport = NativeAbelTunnelTransport(dir, fake)
            val client = AbelTunnelClient(
                transport = transport,
                pairedHostStore = store,
                nowMs = { 1_700_000_000_000L },
                delayMs = { _ -> },
                developerMode = { false },
                maxRetries = 0,
            )
            val pairing = client.pair(validTicket(), deviceLabel = "Pixel 8", displayLabel = "测试主机")
            assertTrue(pairing.ok)
            assertEquals(TEST_HOST_ID, pairing.hostNodeId)
            assertTrue(store.isAuthorized(TEST_HOST_ID))
            assertEquals(TEST_HOST_ID, client.activeHostNodeId())

            val call = client.call(
                AbelRpcRequest(
                    requestId = "req-client-1",
                    effectTier = EffectTier.READ_ONLY,
                    toolId = AbelTunnelProtocol.TOOL_PING,
                ),
            )
            assertTrue(call.ok)
            assertEquals(true, call.payloadObject()?.get("pong"))

            val callsBeforeGated = fake.calls.size
            val gatedMissing = client.call(
                AbelRpcRequest(
                    requestId = "req-gated-missing",
                    effectTier = EffectTier.GATED,
                    toolId = AbelTunnelProtocol.TOOL_PING,
                ),
            )
            assertFalse(gatedMissing.ok)
            assertEquals(AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED, gatedMissing.errorCode)
            assertEquals(callsBeforeGated, fake.calls.size)

            val cancelled = client.cancel("req-client-1")
            assertTrue(cancelled.ok)
            assertEquals(AbelRpcStatus.CANCELLED, cancelled.status)
            val stopped = client.estop()
            assertTrue(stopped.ok)
            assertEquals(AbelRpcStatus.ESTOP_TRIGGERED, stopped.status)

            client.close()
            client.close()
            assertEquals(1, fake.closeCalls)
        }
    }
}
