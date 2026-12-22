package org.mobileagent.v2.app.model

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EncryptedConfigStore.CloudSettings
import org.mobileagent.v2.app.voice.VoiceHandshakeProbeResult
import org.mobileagent.v2.app.voice.VoiceUserSettings
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.ConcurrentLinkedQueue
import javax.net.ssl.HttpsURLConnection

class ModelCapabilityClassifierTest {
    @Test
    fun `Gemini only allows bidi models in the realtime slot`() {
        val models = ModelCapabilityClassifier.parse(ModelProviderPreset.GEMINI, """
            {"models":[
              {"name":"models/gemini-z-flash","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-a-pro","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-a-thinking","supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-live-a","supportedGenerationMethods":["bidiGenerateContent"]},
              {"name":"models/gemini-live-b","supportedGenerationMethods":["generateContent","bidiGenerateContent"]},
              {"name":"models/gemini-realtime-name-only","supportedGenerationMethods":["generateContent"]},
              {"name":"models/text-embedding","supportedGenerationMethods":["embedContent"]}
            ]}
        """.trimIndent())
        val classified = ModelCapabilityClassifier.classify(ModelProviderPreset.GEMINI, models)

        assertEquals(listOf("gemini-live-a", "gemini-live-b"), classified.realtime.map { it.id })
        assertEquals(setOf("generateContent", "bidiGenerateContent"), classified.realtime.last().model.supportedGenerationMethods)
        assertEquals("gemini-a-pro", classified.slowBrain.first().id)
        assertEquals("gemini-z-flash", classified.cascade.first().id)
        assertTrue(classified.slowBrain.last().label.contains("思考耗时较长"))
        assertFalse(classified.slowBrain.any { it.id.contains("embedding") || it.id == "gemini-live-a" })
    }

    @Test
    fun `compatible model lists sort regular and lightweight text models and discard noise`() {
        val models = """
            {"data":[{"id":"b-turbo"},{"id":"a-instruct"},{"id":"gpt-realtime"},{"id":"qwen-omni-realtime"},
              {"id":"o3-mini"},{"id":"DeepSeek-R1-Distill"},{"id":"deepseek-reasoner"},
              {"id":"embedding-large"},{"id":"rerank-v2"},{"id":"whisper-1"},{"id":"tts-1"},
              {"id":"dall-e-3"},{"id":"FLUX.1"},{"id":"omni-moderation"},{"id":"gpt-4o-audio-preview"}]}
        """.trimIndent()
        for (provider in listOf(ModelProviderPreset.OPENAI, ModelProviderPreset.DASHSCOPE, ModelProviderPreset.SILICONFLOW)) {
            val categorized = ModelCapabilityClassifier.classify(provider, ModelCapabilityClassifier.parse(provider, models))
            assertEquals(listOf("a-instruct", "b-turbo"), categorized.slowBrain.take(2).map { it.id })
            assertEquals(listOf("b-turbo", "a-instruct"), categorized.cascade.take(2).map { it.id })
            assertEquals(5, categorized.slowBrain.size)
            assertTrue(categorized.slowBrain.drop(2).all { it.isThinking })
            val realtime = if (provider == ModelProviderPreset.SILICONFLOW) emptyList() else listOf("gpt-realtime", "qwen-omni-realtime")
            assertEquals(realtime, categorized.realtime.map { it.id })
            assertEquals(provider.realtimeWsUrl == null, categorized.realtimeHint != null)
        }
    }

    @Test
    fun `model lists drop non-chat noise blank ids and case aliases while retaining DeepSeek chat models`() {
        val models = ModelCapabilityClassifier.parse(ModelProviderPreset.OPENAI, """
            {"data":[
              {"id":"deepseek-chat"},{"id":"DeepSeek-Chat"},{"id":"deepseek-reasoner"},
              {"id":"gpt-4.1"},{"id":"gpt-4.1-embedding"},{"id":"embed-large"},
              {"id":"tts-1"},{"id":"whisper-1"},{"id":"rerank-v3"},
              {"id":"moderation-latest"},{"id":"dall-e-3"},{"id":"image-only-model"},
              {"id":"   "},{"id":""},{"id":"gpt-4o-audio-preview"}
            ]}
        """.trimIndent())

        val categorized = ModelCapabilityClassifier.classify(ModelProviderPreset.OPENAI, models)
        val ids = categorized.slowBrain.map { it.id }

        assertEquals(listOf("deepseek-chat", "gpt-4.1", "deepseek-reasoner"), ids)
        assertEquals(ids, categorized.cascade.map { it.id })
        assertTrue(categorized.realtime.isEmpty())
    }

    @Test
    fun `classifier also removes invalid and blank entries supplied directly`() {
        val categorized = ModelCapabilityClassifier.classify(
            ModelProviderPreset.CUSTOM,
            listOf(DiscoveredModel("  "), DiscoveredModel("not a model"), DiscoveredModel("qwen3")),
        )

        assertEquals(listOf("qwen3"), categorized.slowBrain.map { it.id })
    }

    @Test
    fun `403 and 404 on a relay keep manual model entry available without echoing a key`() {
        for (code in listOf(403, 404)) {
            lateinit var https: Reply
            val service = ModelDiscoveryService(connectionFactory = { url -> Reply(url, code, API_KEY).also { https = it } })
            val result = service.discover(ProviderModelSettings(ModelProviderPreset.CUSTOM, "https://relay.test/v1", apiKey = API_KEY))

            assertNull(result.candidates)
            assertEquals("该中转未开放模型列表，可直接手动填写模型 ID", result.hint)
            assertEquals("Bearer $API_KEY", https.getRequestProperty("Authorization"))
            assertEquals("https://relay.test/v1/models", https.url.toString())
            assertFalse(https.instanceFollowRedirects)
            assertFalse(result.toString().contains(API_KEY))
        }
    }

    @Test
    fun `Gemini discovery sends only a header and filters reflected key material`() {
        lateinit var https: Reply
        val service = ModelDiscoveryService(connectionFactory = { url ->
            Reply(url, 200, """
                {"models":[
                  {"name":"models/gemini-flash","supportedGenerationMethods":["generateContent","$API_KEY"]},
                  {"name":"models/gemini-$API_KEY","supportedGenerationMethods":["bidiGenerateContent"]}
                ]}
            """.trimIndent()).also { https = it }
        })
        val result = service.discover(ProviderModelSettings(ModelProviderPreset.GEMINI, apiKey = API_KEY))

        assertEquals("https://generativelanguage.googleapis.com/v1beta/models", https.url.toString())
        assertEquals(API_KEY, https.getRequestProperty("x-goog-api-key"))
        assertNull(https.getRequestProperty("Authorization"))
        val model = result.candidates?.slowBrain?.single()?.model
        assertEquals("gemini-flash", model?.id)
        assertEquals(setOf("generateContent"), model?.supportedGenerationMethods)
        assertTrue(result.candidates?.realtime?.isEmpty() == true)
        assertFalse(result.toString().contains(API_KEY))
    }

    @Test
    fun `health reports separate usage and content checks and redacts websocket failures`() {
        val connections = ConcurrentLinkedQueue<Reply>()
        lateinit var wsUrl: String
        lateinit var wsHeaders: Map<String, String>
        var wsTimeout = 0
        val service = ModelDiscoveryService(
            connectionFactory = { url ->
                Reply(url, 200) { request ->
                    if ("gpt-slow" in request) {
                        """{"choices":[{"message":{"content":"OK"}}]}"""
                    } else {
                        """{"usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3},"choices":[{"message":{"content":5}}]}"""
                    }
                }.also(connections::add)
            },
            probeHandshake = { url, headers, timeout ->
                wsUrl = url
                wsHeaders = headers
                wsTimeout = timeout
                VoiceHandshakeProbeResult(false, 401, 42, "provider echoed $API_KEY")
            },
        )
        val health = service.check(
            ProviderModelSettings(ModelProviderPreset.OPENAI, slowModel = "gpt-slow", cascadeModel = "gpt-cascade", apiKey = API_KEY),
        ).associateBy { it.slot }

        assertEquals(false, health.getValue(ModelSlot.SLOW_BRAIN).validUsage)
        assertEquals(true, health.getValue(ModelSlot.SLOW_BRAIN).validContent)
        assertEquals(true, health.getValue(ModelSlot.CASCADE).validUsage)
        assertEquals(false, health.getValue(ModelSlot.CASCADE).validContent)
        assertEquals("WSS 握手失败 HTTP 401", health.getValue(ModelSlot.REALTIME).status)
        assertEquals(42L, health.getValue(ModelSlot.REALTIME).firstPacketMillis)
        assertEquals(1_000, wsTimeout)
        assertEquals("wss://api.openai.com/v1/realtime?model=gpt-realtime", wsUrl)
        assertEquals(mapOf("Authorization" to "Bearer $API_KEY"), wsHeaders)
        assertEquals(2, connections.size)
        for (connection in connections) {
            assertEquals("POST", connection.requestMethod)
            assertFalse(connection.requestBody.toString().contains(API_KEY))
            assertEquals("Bearer $API_KEY", connection.getRequestProperty("Authorization"))
            assertEquals("https://api.openai.com/v1/chat/completions", connection.url.toString())
        }
        assertFalse(health.values.joinToString(transform = ModelHealthResult::label).contains(API_KEY))
    }

    @Test
    fun `exceptions and key-bearing endpoint input cannot reach the probe output`() {
        var opened = 0
        val service = ModelDiscoveryService(connectionFactory = {
            opened++
            throw IOException("provider error $API_KEY")
        })
        val provider = ProviderModelSettings(ModelProviderPreset.CUSTOM, "https://relay.test/$API_KEY", apiKey = API_KEY)
        assertFalse(service.discover(provider).toString().contains(API_KEY))
        assertEquals(0, opened)
        assertFalse(service.discover(provider.copy(baseUrl = "https://relay.test/v1")).toString().contains(API_KEY))
        assertEquals(1, opened)
    }

    @Test
    fun `selected voice settings use the chosen provider key and cascade on a text only provider`() {
        val legacy = VoiceUserSettings(geminiApiKey = "legacy-gemini", openAiApiKey = "legacy-openai")
        val dashscope = legacy.withProvider(ProviderModelSettings(ModelProviderPreset.DASHSCOPE, apiKey = API_KEY))
        assertEquals(listOf(VoiceEngineKind.OPENAI_REALTIME_COMPAT, VoiceEngineKind.CASCADE_FALLBACK), dashscope.priorityOrder)
        assertEquals(API_KEY, dashscope.openAiApiKey)
        assertEquals("", dashscope.geminiApiKey)
        val deepseek = dashscope.withProvider(ProviderModelSettings(ModelProviderPreset.DEEPSEEK, apiKey = API_KEY))
        assertEquals(listOf(VoiceEngineKind.CASCADE_FALLBACK), deepseek.priorityOrder)
        assertEquals("", deepseek.openAiApiKey)
    }

    @Test
    fun textOnlyProviderLeavesIndependentDashScopeSettingsInEffect() {
        val voice = VoiceUserSettings(
            priorityOrder = listOf(VoiceEngineKind.GEMINI_LIVE, VoiceEngineKind.OPENAI_REALTIME_COMPAT),
            openAiWsUrl = "wss://dashscope-intl.aliyuncs.com/api-ws/v1/realtime",
            openAiModel = "qwen3-omni-flash-realtime",
            openAiApiKey = API_KEY,
        )
        val cloud = CloudSettings(
            baseUrl = ModelProviderPreset.DEEPSEEK.baseUrl,
            model = "deepseek-chat",
            useProviderVoice = true,
        )
        assertSame(voice, resolveEffectiveVoiceSettings(voice, cloud))
        assertFalse(cloud.providerSettings().hasProviderRealtimeModel())
        assertFalse(cloud.providerSettings().copy(realtimeModel = "custom-live").hasProviderRealtimeModel())
    }

    @Test
    fun enabledProviderVoiceMergesProviderSettings() {
        val voice = VoiceUserSettings(openAiApiKey = "voice-fixture", silenceTimeoutSeconds = 90)
        val cloud = CloudSettings(
            realtimeModel = "gpt-realtime",
            apiKey = API_KEY,
            useProviderVoice = true,
        )
        assertTrue(cloud.providerSettings().hasProviderRealtimeModel())
        assertFalse(cloud.copy(realtimeModel = "").providerSettings().hasProviderRealtimeModel())
        assertFalse(cloud.copy(realtimeModel = "invalid model").providerSettings().hasProviderRealtimeModel())
        assertSame(voice, resolveEffectiveVoiceSettings(voice, cloud.copy(useProviderVoice = false)))
        val effective = resolveEffectiveVoiceSettings(voice, cloud)
        assertEquals(VoiceUserSettings.OPENAI_REALTIME_URL, effective.openAiWsUrl)
        assertEquals("gpt-realtime", effective.openAiModel)
        assertEquals(API_KEY, effective.openAiApiKey)
        assertEquals(VoiceUserSettings.PRESET_OPENAI_REALTIME_GA, effective.openAiPresetId)
        assertEquals(listOf(VoiceEngineKind.OPENAI_REALTIME_COMPAT, VoiceEngineKind.CASCADE_FALLBACK), effective.priorityOrder)
        assertEquals(90, effective.silenceTimeoutSeconds)
    }

    private class Reply(url: URL, private val status: Int, private val json: (String) -> String) : HttpsURLConnection(url) {
        constructor(url: URL, status: Int, response: String) : this(url, status, { response })

        val requestBody = ByteArrayOutputStream()
        override fun getResponseCode() = status
        override fun getOutputStream() = requestBody
        override fun getInputStream() = json(requestBody.toString()).byteInputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }

    private companion object {
        const val API_KEY = "fixture-secret-key-123"
    }
}
