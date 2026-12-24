package org.mobileagent.v2.app.remote.tunnel

import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Base64

class AbelQrScannerDecodeTest {
    @Test
    fun `qr decode hints enable inversion and QR-only decoding`() {
        val hints = AbelQrScannerActivity.buildQrDecodeHints()
        assertEquals(true, hints[DecodeHintType.ALSO_INVERTED])
        assertEquals(true, hints[DecodeHintType.TRY_HARDER])
        assertEquals(listOf(BarcodeFormat.QR_CODE), hints[DecodeHintType.POSSIBLE_FORMATS])
    }

    @Test
    fun `decodes normal and inverted dense pairing qr luminance`() {
        val link = densePairingLink()
        assertTrue(link.startsWith("abel://p1/"), "pairing link must use the abel://p1/ prefix")
        assertTrue(
            link.length in 590..615,
            "expected a dense ~600-char pairing link, got ${link.length}",
        )
        val matrix = QRCodeWriter().encode(
            link,
            BarcodeFormat.QR_CODE,
            0,
            0,
            mapOf(
                EncodeHintType.MARGIN to 4,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
            ),
        )
        val width = matrix.width * SCALE
        val height = matrix.height * SCALE
        val normalBytes = renderLuminance(matrix, SCALE, DARK_LUMA, LIGHT_LUMA)
        val invertedBytes = renderLuminance(matrix, SCALE, LIGHT_LUMA, DARK_LUMA)

        listOf(normalBytes, invertedBytes).forEach { bytes ->
            val decoded = AbelQrScannerActivity.decodeQrLuminance(bytes, width, height)
            assertEquals(link, decoded)
            val result = AbelQrTicketExtractor.extract(decoded!!)
            assertTrue(result is AbelQrTicketResult.Success)
            assertEquals(link, (result as AbelQrTicketResult.Success).rawTicket)
        }
    }

    @Test
    fun `malformed and degenerate luminance inputs fail closed`() {
        assertNull(AbelQrScannerActivity.decodeQrLuminance(ByteArray(0), 0, 0))
        assertNull(AbelQrScannerActivity.decodeQrLuminance(ByteArray(16), 0, 4))
        assertNull(AbelQrScannerActivity.decodeQrLuminance(ByteArray(16), 4, 0))
        assertNull(AbelQrScannerActivity.decodeQrLuminance(ByteArray(15), 4, 4))
        val uniformGray = ByteArray(64 * 64) { 128.toByte() }
        assertNull(AbelQrScannerActivity.decodeQrLuminance(uniformGray, 64, 64))
        assertNull(AbelQrScannerActivity.decodeQrLuminance(ByteArray(8), Int.MAX_VALUE, 2))
    }

    private fun densePairingLink(): String {
        val fields = linkedMapOf<String, Any?>(
            "schema" to AbelTunnelProtocol.PAIRING_SCHEMA,
            "host_node_id" to "a".repeat(64),
            "addr" to "192.168.1.42:4000",
            "relay_hint" to "https://relay.example.invalid/abel/relay-01",
            "host_label" to "Abel Workstation " + "X".repeat(48),
            "pair_token" to "0123456789abcdef".repeat(4),
            "fingerprint" to "1a2b3c4d",
            "expires_at" to "2027-01-15T08:02:00Z",
            "ttl_secs" to 120L,
        )
        val json = StrictJsonCodec.encode(fields)
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(Charsets.UTF_8))
        return "abel://p1/$encoded"
    }

    private fun renderLuminance(
        matrix: BitMatrix,
        scale: Int,
        darkLuma: Byte,
        lightLuma: Byte,
    ): ByteArray {
        val width = matrix.width * scale
        val height = matrix.height * scale
        val bytes = ByteArray(width * height)
        for (y in 0 until height) {
            val sourceY = y / scale
            val rowOffset = y * width
            for (x in 0 until width) {
                bytes[rowOffset + x] =
                    if (matrix.get(x / scale, sourceY)) darkLuma else lightLuma
            }
        }
        return bytes
    }

    private companion object {
        const val SCALE = 4
        val DARK_LUMA = 16.toByte()
        val LIGHT_LUMA = 240.toByte()
    }
}
