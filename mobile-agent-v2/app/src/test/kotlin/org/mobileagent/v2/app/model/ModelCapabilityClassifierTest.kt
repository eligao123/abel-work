package org.mobileagent.v2.app.model

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EncryptedConfigStore.CloudSettings
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.voice.VoiceHandshakeProbeResult
import org.mobileagent.v2.app.voice.VoiceUserSettings
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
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
        assertEquals(8_000, wsTimeout)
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

    @Test
    fun `model discovery logs sanitized MODEL_PROBE outcomes without leaking credentials or exception messages`() {
        MarsDiagLog.clearBufferForTesting()
        val baseSettings = ProviderModelSettings(ModelProviderPreset.CUSTOM, "https://relay.test/v1", apiKey = API_KEY)

        var marker = MarsDiagLog.recentEntries().lastOrNull()
        val success = ModelDiscoveryService(connectionFactory = { url ->
            Reply(url, 200, """{"data":[{"id":"gpt-4.1"}]}""")
        }).discover(baseSettings)
        assertEquals("已找到 1 个候选模型", success.hint)
        val successProbes = probeEntriesAfter(marker)
        assertEquals(1, successProbes.size)
        assertTrue(successProbes.single().message.contains("op=discover slot=models ok=true"))
        assertTrue(successProbes.single().message.contains("http_code=200"))
        assertFalse(successProbes.single().message.contains(API_KEY))

        marker = MarsDiagLog.recentEntries().lastOrNull()
        val httpFailure = ModelDiscoveryService(connectionFactory = { url ->
            Reply(url, 500, "upstream $API_KEY")
        }).discover(baseSettings)
        assertEquals("模型探查失败 · HTTP 500", httpFailure.hint)
        val httpProbes = probeEntriesAfter(marker)
        assertEquals(1, httpProbes.size)
        assertTrue(httpProbes.single().message.contains("ok=false"))
        assertTrue(httpProbes.single().message.contains("http_code=500"))
        assertFalse(httpProbes.single().message.contains(API_KEY))
        assertFalse(httpFailure.toString().contains(API_KEY))

        marker = MarsDiagLog.recentEntries().lastOrNull()
        val ioFailure = ModelDiscoveryService(connectionFactory = {
            throw IOException("provider error $API_KEY secret-response-body")
        }).discover(baseSettings)
        assertEquals("模型探查失败（IOException），请检查地址或连接", ioFailure.hint)
        val ioProbes = probeEntriesAfter(marker)
        assertEquals(1, ioProbes.size)
        assertTrue(ioProbes.single().message.contains("ok=false"))
        assertTrue(ioProbes.single().message.contains("error_class=IOException"))
        assertFalse(ioProbes.single().message.contains(API_KEY))
        assertFalse(ioProbes.single().message.contains("secret-response-body"))
        assertFalse(ioFailure.toString().contains(API_KEY))
        assertFalse(ioFailure.toString().contains("secret-response-body"))

        marker = MarsDiagLog.recentEntries().lastOrNull()
        val timeoutFailure = ModelDiscoveryService(connectionFactory = {
            throw SocketTimeoutException("read timed out $API_KEY secret-timeout-detail")
        }).discover(baseSettings)
        assertEquals("模型探查超时（8 秒）", timeoutFailure.hint)
        val timeoutProbes = probeEntriesAfter(marker)
        assertEquals(1, timeoutProbes.size)
        assertTrue(timeoutProbes.single().message.contains("ok=false"))
        assertTrue(timeoutProbes.single().message.contains("error_class=SocketTimeoutException"))
        assertFalse(timeoutProbes.single().message.contains(API_KEY))
        assertFalse(timeoutProbes.single().message.contains("secret-timeout-detail"))
        assertFalse(timeoutFailure.toString().contains(API_KEY))
    }

    @Test
    fun `custom relay without realtime websocket logs NO_REALTIME_ENDPOINT error class`() {
        MarsDiagLog.clearBufferForTesting()
        val settings = ProviderModelSettings(
            ModelProviderPreset.CUSTOM,
            baseUrl = "https://relay.test/v1",
            slowModel = "relay-slow",
            cascadeModel = "relay-cascade",
            apiKey = API_KEY,
        )
        val service = ModelDiscoveryService(
            connectionFactory = { url ->
                Reply(
                    url,
                    200,
                    """{"choices":[{"message":{"content":"OK"}}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""",
                )
            },
        )
        val marker = MarsDiagLog.recentEntries().lastOrNull()

        val health = service.check(settings).associateBy { it.slot }

        assertEquals(
            ModelProviderPreset.NO_REALTIME_ENDPOINT_HINT,
            health.getValue(ModelSlot.REALTIME).status,
        )
        val realtimeProbe = probeEntriesAfter(marker).single { it.message.contains("slot=REALTIME") }
        assertTrue(realtimeProbe.message.contains("op=health slot=REALTIME ok=false"), realtimeProbe.message)
        assertTrue(realtimeProbe.message.contains("error_class=NO_REALTIME_ENDPOINT"), realtimeProbe.message)
        assertFalse(realtimeProbe.message.contains(API_KEY))
    }

    @Test
    fun `health probe logs sanitized MODEL_PROBE outcomes and eight second timeout wording`() {
        MarsDiagLog.clearBufferForTesting()
        val settings = ProviderModelSettings(
            ModelProviderPreset.OPENAI,
            slowModel = "gpt-slow",
            cascadeModel = "gpt-cascade",
            apiKey = API_KEY,
        )
        val realtimeOk = VoiceHandshakeProbeResult(true, 101, 12, "")

        var marker = MarsDiagLog.recentEntries().lastOrNull()
        val httpHealth = ModelDiscoveryService(
            connectionFactory = { url -> Reply(url, 503, "busy $API_KEY") },
            probeHandshake = { _, _, _ -> realtimeOk },
        ).check(settings).associateBy { it.slot }
        assertEquals("HTTP 503", httpHealth.getValue(ModelSlot.SLOW_BRAIN).status)
        assertEquals("HTTP 503", httpHealth.getValue(ModelSlot.CASCADE).status)
        assertEquals("WSS 握手成功", httpHealth.getValue(ModelSlot.REALTIME).status)
        val httpProbes = probeEntriesAfter(marker)
        assertEquals(3, httpProbes.size)
        val slowHttp = httpProbes.single { it.message.contains("slot=SLOW_BRAIN") }
        assertTrue(slowHttp.message.contains("op=health"))
        assertTrue(slowHttp.message.contains("ok=false"))
        assertTrue(slowHttp.message.contains("http_code=503"))
        val realtimeProbe = httpProbes.single { it.message.contains("slot=REALTIME") }
        assertTrue(realtimeProbe.message.contains("ok=true"))
        assertTrue(realtimeProbe.message.contains("http_code=101"))
        assertTrue(httpProbes.none { it.message.contains(API_KEY) })
        assertFalse(httpHealth.values.joinToString(transform = ModelHealthResult::label).contains(API_KEY))

        marker = MarsDiagLog.recentEntries().lastOrNull()
        val ioHealth = ModelDiscoveryService(
            connectionFactory = { throw IOException("provider error $API_KEY secret-health-body") },
            probeHandshake = { _, _, _ -> realtimeOk },
        ).check(settings).associateBy { it.slot }
        assertEquals("连接失败（IOException）", ioHealth.getValue(ModelSlot.SLOW_BRAIN).status)
        assertEquals("连接失败（IOException）", ioHealth.getValue(ModelSlot.CASCADE).status)
        val ioProbes = probeEntriesAfter(marker)
        val slowIo = ioProbes.single { it.message.contains("slot=SLOW_BRAIN") }
        assertTrue(slowIo.message.contains("ok=false"))
        assertTrue(slowIo.message.contains("error_class=IOException"))
        assertTrue(ioProbes.none { it.message.contains(API_KEY) })
        assertTrue(ioProbes.none { it.message.contains("secret-health-body") })
        val ioLabels = ioHealth.values.joinToString(transform = ModelHealthResult::label)
        assertFalse(ioLabels.contains(API_KEY))
        assertFalse(ioLabels.contains("secret-health-body"))

        marker = MarsDiagLog.recentEntries().lastOrNull()
        val timeoutHealth = ModelDiscoveryService(
            connectionFactory = { throw SocketTimeoutException("read timed out $API_KEY secret-health-timeout") },
            probeHandshake = { _, _, _ -> realtimeOk },
        ).check(settings).associateBy { it.slot }
        assertEquals("超时（8 秒）", timeoutHealth.getValue(ModelSlot.SLOW_BRAIN).status)
        assertEquals("超时（8 秒）", timeoutHealth.getValue(ModelSlot.CASCADE).status)
        val timeoutProbes = probeEntriesAfter(marker)
        val slowTimeout = timeoutProbes.single { it.message.contains("slot=SLOW_BRAIN") }
        assertTrue(slowTimeout.message.contains("ok=false"))
        assertTrue(slowTimeout.message.contains("error_class=SocketTimeoutException"))
        assertTrue(timeoutProbes.none { it.message.contains(API_KEY) })
        assertTrue(timeoutProbes.none { it.message.contains("secret-health-timeout") })
        assertFalse(timeoutHealth.values.joinToString(transform = ModelHealthResult::label).contains(API_KEY))
    }

    private fun probeEntriesAfter(previous: MarsDiagLog.DiagEntry?): List<MarsDiagLog.DiagEntry> {
        val entries = MarsDiagLog.recentEntries()
        val start = when {
            previous == null -> 0
            else -> entries.indexOfFirst { it === previous }.let { if (it >= 0) it + 1 else 0 }
        }
        return entries.drop(start).filter { it.tag == "ModelProbe" && it.event == "MODEL_PROBE" }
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
