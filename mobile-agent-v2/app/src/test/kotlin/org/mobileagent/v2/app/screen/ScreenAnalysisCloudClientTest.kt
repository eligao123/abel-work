package org.mobileagent.v2.app.screen

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL
import java.security.Principal
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException

class ScreenAnalysisCloudClientTest {

    private val sampleRep = ScreenRepresentation(
        packageName = "com.example.mall",
        pseudoJsx = "<Screen app=\"com.example.mall\"><Text>旗舰降噪耳机 ¥1,899.00</Text></Screen>",
        truncated = false,
        passwordRedactedCount = 0,
        stats = ScreenVisualStats(
            totalVisibleNodes = 6,
            meaningfulTextNodes = 5,
            totalTextChars = 80,
            visualWidgetCount = 1,
            visualAreaRatio = 0.20f,
            hasLargeVisualSurface = false,
        ),
        suggestedTrack = AnalysisTrack.JSX_ONLY,
        routingReason = "structured_text",
    )

    private class FakeConnection(
        url: URL,
        private val code: Int,
        private val body: String,
        private val errBody: String = "",
        private val onOutput: (String) -> Unit = {},
    ) : HttpsURLConnection(url) {
        private val output = ByteArrayOutputStream()
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun connect() {}
        override fun getCipherSuite(): String = "TLS_FAKE"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = throw SSLPeerUnverifiedException("fake")
        override fun getPeerPrincipal(): Principal = Principal { "fake" }
        override fun getLocalPrincipal(): Principal = Principal { "fake" }
        override fun getOutputStream() = object : java.io.OutputStream() {
            override fun write(b: Int) = output.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = output.write(b, off, len)
            override fun close() {
                onOutput(output.toByteArray().toString(Charsets.UTF_8))
            }
        }
        override fun getResponseCode(): Int = code
        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        override fun getErrorStream(): InputStream? =
            if (errBody.isEmpty()) null else ByteArrayInputStream(errBody.toByteArray(Charsets.UTF_8))
    }

    @Test
    fun textOnlyTrackSendsPureJsxWithoutImageBlocks() {
        val capturedBodies = mutableListOf<String>()
        val client = ScreenAnalysisCloudClient(
            endpointConfigProvider = { ScreenAnalysisEndpointConfig("https://api.example.com/v1", "gpt-4o-mini", "sk-secret-key-999") },
            connectionFactory = { url ->
                FakeConnection(
                    url = url,
                    code = 200,
                    body = """{"choices":[{"message":{"content":"• 商品：旗舰降噪耳机\n• 价格：¥1,899.00"}}]}""",
                    onOutput = { capturedBodies += it },
                )
            },
        )

        val result = client.analyze(
            ScreenAnalysisRequest(
                preset = ScreenAnalysisPreset.GENERAL,
                representation = sampleRep,
                jpegBytes = null,
                requestedTrack = AnalysisTrack.JSX_ONLY,
            ),
        )

        assertTrue(result is ScreenAnalysisResult.Success)
        val ok = result as ScreenAnalysisResult.Success
        assertEquals(AnalysisTrack.JSX_ONLY, ok.actualTrack)
        assertTrue(ok.summary.contains("旗舰降噪耳机"))
        assertEquals(1, capturedBodies.size)
        assertFalse(capturedBodies[0].contains("image_url"))
        assertFalse(capturedBodies[0].contains("sk-secret-key-999"))
    }

    @Test
    fun multimodalHttp400AutomaticallyFallsBackToPseudoJsxTextTrack() {
        val capturedBodies = mutableListOf<String>()
        var attempt = 0
        val client = ScreenAnalysisCloudClient(
            endpointConfigProvider = { ScreenAnalysisEndpointConfig("https://api.example.com/v1", "text-only-model", "sk-secret-key-999") },
            connectionFactory = { url ->
                attempt++
                if (attempt == 1) {
                    FakeConnection(
                        url = url,
                        code = 400,
                        body = "",
                        errBody = """{"error":{"message":"image_url is not supported by this model"}}""",
                        onOutput = { capturedBodies += it },
                    )
                } else {
                    FakeConnection(
                        url = url,
                        code = 200,
                        body = """{"choices":[{"message":{"content":"• 文本分析结论：耳机页面"}}]}""",
                        onOutput = { capturedBodies += it },
                    )
                }
            },
        )

        val result = client.analyze(
            ScreenAnalysisRequest(
                preset = ScreenAnalysisPreset.GENERAL,
                representation = sampleRep,
                jpegBytes = byteArrayOf(1, 2, 3, 4),
                requestedTrack = AnalysisTrack.MULTIMODAL,
            ),
        )

        assertEquals(2, capturedBodies.size)
        val firstPayload = StrictJsonCodec().parseObject(capturedBodies[0])
        val firstUserMsg = ((firstPayload["messages"] as List<*>)[1] as Map<*, *>)
        assertTrue(firstUserMsg["content"] is List<*>)
        assertTrue(capturedBodies[0].contains("data:image/jpeg;base64,"))

        assertFalse(capturedBodies[1].contains("image_url"))
        assertTrue(result is ScreenAnalysisResult.Success)
        val ok = result as ScreenAnalysisResult.Success
        assertEquals(AnalysisTrack.JSX_ONLY, ok.actualTrack)
        assertEquals(ScreenAnalysisCloudClient.MULTIMODAL_FALLBACK_NOTICE, ok.degradedNotice)
    }

    @Test
    fun productExtractPresetParsesStructuredJsonAndConvertsToPriceOffer() {
        val client = ScreenAnalysisCloudClient(
            endpointConfigProvider = { ScreenAnalysisEndpointConfig("https://api.example.com/v1", "gpt-4o", "sk-key-123") },
            connectionFactory = { url ->
                FakeConnection(
                    url = url,
                    code = 200,
                    body = """{"choices":[{"message":{"content":"```json\n{\"productName\":\"Sony WH-1000XM5\",\"specVersion\":\"午夜蓝 256\",\"listPrice\":\"¥2,499.00\",\"finalPrice\":\"¥1,899.00\",\"listPriceCents\":249900,\"finalPriceCents\":189900,\"storeName\":\"官方旗舰店\",\"notes\":\"需领满1500减300券\"}\n```"}}]}""",
                )
            },
        )

        val result = client.analyze(
            ScreenAnalysisRequest(
                preset = ScreenAnalysisPreset.PRODUCT_EXTRACT,
                representation = sampleRep,
                requestedTrack = AnalysisTrack.JSX_ONLY,
            ),
        )

        assertTrue(result is ScreenAnalysisResult.Success)
        val ok = result as ScreenAnalysisResult.Success
        val product = ok.extractedProduct
        assertNotNull(product)
        assertEquals("Sony WH-1000XM5", product!!.productName)
        assertEquals(189900L, product.finalPriceCents)
        val offer = product.toPriceOffer("京东自营")
        assertEquals("京东自营", offer.channel)
        assertEquals(189900L, offer.priceCents)
        assertTrue(ok.summary.contains("Sony WH-1000XM5"))
        assertTrue(ok.summary.contains("¥1,899.00"))
    }

    @Test
    fun handoffTextAndEndpointConfigToStringNeverLeakSecretsOrImageBytes() {
        val cfg = ScreenAnalysisEndpointConfig("https://api.example.com/v1", "gpt-4o", "sk-top-secret-value")
        assertFalse(cfg.toString().contains("sk-top-secret-value"))
        val sanitized = ScreenAnalysisCloudClient.sanitizeMessage(
            "failed Authorization Bearer sk-top-secret-value and shared_key=sk-top-secret-value",
            "sk-top-secret-value",
        )
        assertFalse(sanitized.contains("sk-top-secret-value"))

        val handoff = ScreenAnalysisPromptBuilder.formatChatHandoff(
            preset = ScreenAnalysisPreset.GENERAL,
            summary = "• 商品价格 ¥1,899.00",
            representation = sampleRep,
        )
        assertTrue(handoff.contains("商品价格 ¥1,899.00"))
        assertTrue(handoff.contains("<Screen app=\"com.example.mall\">"))
        assertFalse(handoff.contains("data:image/jpeg"))
    }

    @Test
    fun frenchTutorPresetBuildsPromptCyclesNextAndRunsCloudClientSafely() {
        assertEquals(ScreenAnalysisPreset.PRODUCT_EXTRACT, ScreenAnalysisPreset.GENERAL.next())
        assertEquals(ScreenAnalysisPreset.FRENCH_TUTOR, ScreenAnalysisPreset.PRODUCT_EXTRACT.next())
        assertEquals(ScreenAnalysisPreset.GENERAL, ScreenAnalysisPreset.FRENCH_TUTOR.next())

        val sysPrompt = ScreenAnalysisPromptBuilder.buildSystemPrompt(ScreenAnalysisPreset.FRENCH_TUTOR)
        assertTrue(sysPrompt.contains("法语界面精讲"))
        assertTrue(sysPrompt.contains("[REDACTED]"))

        val frenchRep = sampleRep.copy(
            packageName = "fr.lemonde.android",
            pseudoJsx = "<Screen app=\"fr.lemonde.android\"><Text>Bonjour, comment allez-vous ?</Text></Screen>",
        )
        val handoff = ScreenAnalysisPromptBuilder.formatChatHandoff(
            preset = ScreenAnalysisPreset.FRENCH_TUTOR,
            summary = "• Bonjour, comment allez-vous ?：您好，近况如何？",
            representation = frenchRep,
        )
        assertTrue(handoff.contains("法语界面精讲"))
        assertTrue(handoff.contains("Bonjour"))

        val client = ScreenAnalysisCloudClient(
            endpointConfigProvider = { ScreenAnalysisEndpointConfig("https://api.example.com/v1", "gpt-4o-mini", "sk-key-fr") },
            connectionFactory = { url ->
                FakeConnection(
                    url = url,
                    code = 200,
                    body = """{"choices":[{"message":{"content":"• Bonjour：你好（通用日间问候）\n• comment allez-vous：您还好吗（vous 敬称倒装）"}}]}""",
                )
            },
        )
        val result = client.analyze(
            ScreenAnalysisRequest(
                preset = ScreenAnalysisPreset.FRENCH_TUTOR,
                representation = frenchRep,
                requestedTrack = AnalysisTrack.JSX_ONLY,
            ),
        )
        assertTrue(result is ScreenAnalysisResult.Success)
        val ok = result as ScreenAnalysisResult.Success
        assertEquals(ScreenAnalysisPreset.FRENCH_TUTOR, ok.preset)
        assertTrue(ok.summary.contains("Bonjour"))
        assertEquals(null, ok.extractedProduct)
    }
}
