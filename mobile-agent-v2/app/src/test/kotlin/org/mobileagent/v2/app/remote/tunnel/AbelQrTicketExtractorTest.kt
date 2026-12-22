package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.time.Instant
import java.util.Base64

class AbelQrTicketExtractorTest {
    @Test
    fun `extracts host label and fingerprint from pairing link and raw json`() {
        val json = ticketJson(hostLabel = "书房主机")
        val link = "abel://p1/" + base64UrlNoPadding(json)
        val fromLink = AbelQrTicketExtractor.extract("  $link  ")
        assertTrue(fromLink is AbelQrTicketResult.Success)
        val success = fromLink as AbelQrTicketResult.Success
        assertEquals(link, success.rawTicket)
        assertEquals("书房主机", success.hostLabel)
        assertEquals(TEST_FINGERPRINT, success.fingerprint)

        val fromJson = AbelQrTicketExtractor.extract(json)
        assertTrue(fromJson is AbelQrTicketResult.Success)
        assertEquals(TEST_FINGERPRINT, (fromJson as AbelQrTicketResult.Success).fingerprint)
    }

    @Test
    fun `missing host label falls back to unnamed computer`() {
        val json = ticketJson(hostLabel = null)
        val result = AbelQrTicketExtractor.extract(json)
        assertTrue(result is AbelQrTicketResult.Success)
        assertEquals(AbelWorkTunnelCopy.SCAN_UNKNOWN_HOST, (result as AbelQrTicketResult.Success).hostLabel)
    }

    @Test
    fun `rejects malformed unsupported or oversized qr content`() {
        val validJson = ticketJson(hostLabel = "书房主机")
        val validLink = "abel://p1/" + base64UrlNoPadding(validJson)
        val invalidInputs = listOf(
            "",
            "   ",
            "hello world",
            "https://example.com/pair",
            "abel://p1/",
            "abel://p1/***not-base64***",
            "abel://p1/" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(byteArrayOf(0xC3.toByte(), 0x28)),
            """{"schema":"wrong.schema"}""",
            validJson.replace(AbelTunnelProtocol.PAIRING_SCHEMA, "abel-hostd.pairing.v0"),
            ticketJson(hostLabel = "书房主机", ttlSecs = 0L),
            ticketJson(hostLabel = "书房主机", fingerprint = "xyz"),
            validLink + "a".repeat(AbelQrTicketExtractor.MAX_QR_TICKET_CHARS),
        )
        invalidInputs.forEach { input ->
            assertTrue(
                AbelQrTicketExtractor.extract(input) is AbelQrTicketResult.Invalid,
                "expected invalid for: $input",
            )
        }
        val oversized = "a".repeat(AbelQrTicketExtractor.MAX_QR_TICKET_CHARS + 1)
        assertTrue(AbelQrTicketExtractor.extract(oversized) is AbelQrTicketResult.Invalid)
    }

    private fun ticketJson(
        hostLabel: String?,
        fingerprint: String = TEST_FINGERPRINT,
        ttlSecs: Long = 120L,
    ): String {
        val fields = linkedMapOf<String, Any?>(
            "schema" to AbelTunnelProtocol.PAIRING_SCHEMA,
            "host_node_id" to TEST_HOST_ID,
            "addr" to "127.0.0.1:4000",
            "pair_token" to TEST_PAIR_TOKEN,
            "fingerprint" to fingerprint,
            "expires_at" to Instant.ofEpochMilli(1_800_000_120_000L).toString(),
            "ttl_secs" to ttlSecs,
        )
        if (hostLabel != null) fields["host_label"] = hostLabel
        return StrictJsonCodec.encode(fields)
    }

    private fun base64UrlNoPadding(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    private companion object {
        val TEST_HOST_ID = "a".repeat(64)
        const val TEST_PAIR_TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val TEST_FINGERPRINT = "1a2b3c4d"
    }
}
