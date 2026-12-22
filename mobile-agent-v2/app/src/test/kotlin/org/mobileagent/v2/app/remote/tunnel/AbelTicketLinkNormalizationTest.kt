package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.time.Instant
import java.util.Base64

class AbelTicketLinkNormalizationTest {
    private val pairToken = "0123456789abcdef".repeat(4)
    private val hostNodeId = "a".repeat(64)
    private val fingerprint = "1a2b3c4d"
    private val expiresAtMs = 1_800_000_120_000L
    private val forbiddenTerms = listOf(
        "ALPN", "QUIC", "iroh", "JNI", "RPC", "CAS", "L1", "L2", "L3",
        "daemon", "node_id", "nodeid", "preview_token",
    )

    private fun ticketJson(
        addr: String = "{\"id\":\"$hostNodeId\",\"addrs\":[{\"Ip\":\"192.168.1.20:4433\"},{\"Ip\":\"127.0.0.1:4433\"}]}",
        relayHint: String? = "https://relay.example.test",
        hostLabel: String? = null,
    ): String {
        val fields = linkedMapOf<String, Any?>(
            "schema" to AbelTunnelProtocol.PAIRING_SCHEMA,
            "host_node_id" to hostNodeId,
            "addr" to addr,
            "pair_token" to pairToken,
            "fingerprint" to fingerprint,
            "expires_at" to Instant.ofEpochMilli(expiresAtMs).toString(),
            "ttl_secs" to 120L,
        )
        if (relayHint != null) fields["relay_hint"] = relayHint
        if (hostLabel != null) fields["host_label"] = hostLabel
        return StrictJsonCodec.encode(fields)
    }

    private fun ticketLink(json: String): String =
        AbelTunnelProtocol.TICKET_LINK_PREFIX +
            Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))

    @Test
    fun `raw json stays compatible after trimming`() {
        val raw = ticketJson()
        assertEquals(raw, normalizeTicketInput(raw))
        assertEquals(raw, normalizeTicketInput("\n  $raw  \t"))
        assertEquals(raw, AbelTunnelProtocol.normalizeTicketInput(raw))
    }

    @Test
    fun `short link decodes to compact json and preserves ticket fields`() {
        val json = ticketJson()
        val link = ticketLink(json)
        val normalized = normalizeTicketInput(" \n$link\t ")
        assertEquals(json, normalized)
        assertEquals(json, AbelTunnelProtocol.normalizeTicketInput("$link\n"))
        assertEquals(json, normalizeTicketInput(link.replaceFirst("abel://p1/", "ABEL://P1/")))

        val ticket = AbelPairingTicket.parse(normalized)
        assertEquals(AbelTunnelProtocol.PAIRING_SCHEMA, ticket.schema)
        assertEquals(hostNodeId, ticket.hostNodeId)
        assertEquals(pairToken, ticket.pairToken)
        assertEquals(fingerprint, ticket.fingerprint)
        assertEquals("https://relay.example.test", ticket.relayHint)
        assertTrue(ticket.addr.orEmpty().contains("192.168.1.20:4433"))

        val pairRequest = AbelPairRequest(pairToken = ticket.pairToken, deviceLabel = "链接测试手机")
        assertEquals(pairToken, pairRequest.pairToken)
        assertFalse(ticket.toString().contains(pairToken))
        assertFalse(pairRequest.toString().contains(pairToken))
    }

    @Test
    fun `optional host label is sanitized bounded and absent for legacy tickets`() {
        val legacy = AbelPairingTicket.parse(ticketJson())
        assertNull(legacy.hostLabel)

        val cleaned = AbelPairingTicket.parse(ticketJson(hostLabel = "  批次4A直连主机\u0007\n\t "))
        assertEquals("批次4A直连主机", cleaned.hostLabel)

        val blank = AbelPairingTicket.parse(ticketJson(hostLabel = " \u0000\u0007\n\t "))
        assertNull(blank.hostLabel)

        val long = AbelPairingTicket.parse(ticketJson(hostLabel = "主".repeat(80)))
        assertEquals("主".repeat(MAX_HOST_LABEL_CHARS), long.hostLabel)
        assertEquals(48, long.hostLabel?.length)

        val linkWithLabel = ticketLink(ticketJson(hostLabel = "批次4A直连主机"))
        val fromLink = AbelPairingTicket.parse(normalizeTicketInput(linkWithLabel))
        assertEquals("批次4A直连主机", fromLink.hostLabel)
    }

    @Test
    fun `invalid short links fail with natural chinese errors and no internal terms`() {
        val badInputs = listOf(
            "",
            "   ",
            "abel://p1/",
            "abel://p1/not base64!",
            "abel://p1/!!!",
            "abel://p1/Zm9v=",
            "abel://p2/${Base64.getUrlEncoder().withoutPadding().encodeToString(ticketJson().toByteArray())}",
            ticketLink("not json"),
            ticketLink("[1,2,3]"),
            ticketLink("\"just a string\""),
            ticketLink("{\"schema\":\"abel-hostd.pairing.v1\""),
            "abel://p1/" + Base64.getUrlEncoder().withoutPadding().encodeToString(byteArrayOf(0xff.toByte(), 0xfe.toByte())),
            "{" + " ".repeat(AbelTunnelProtocol.MAX_TICKET_INPUT_CHARS),
        )
        badInputs.forEach { raw ->
            val error = assertThrows(AbelTunnelException::class.java) { normalizeTicketInput(raw) }
            assertEquals(AbelTunnelErrors.PAIR_CODE_INVALID, error.errorCode)
            val message = error.message.orEmpty()
            assertTrue(message.isNotBlank())
            assertTrue(message.contains("配对码"), "unexpected message: $message")
            assertFalse(message.contains(pairToken))
            forbiddenTerms.forEach { term ->
                assertFalse(message.contains(term, ignoreCase = true), "leaked $term in: $message")
            }
        }
    }

    @Test
    fun `validated link still rejects malformed ticket schema during parse`() {
        val badJson = StrictJsonCodec.encode(
            linkedMapOf(
                "schema" to "abel-hostd.pairing.v0",
                "host_node_id" to hostNodeId,
                "pair_token" to pairToken,
                "fingerprint" to fingerprint,
                "expires_at" to Instant.ofEpochMilli(expiresAtMs).toString(),
                "ttl_secs" to 120L,
            ),
        )
        val normalized = normalizeTicketInput(ticketLink(badJson))
        val error = assertThrows(AbelTunnelException::class.java) { AbelPairingTicket.parse(normalized) }
        assertEquals(AbelTunnelErrors.PAIR_CODE_INVALID, error.errorCode)
    }
}
