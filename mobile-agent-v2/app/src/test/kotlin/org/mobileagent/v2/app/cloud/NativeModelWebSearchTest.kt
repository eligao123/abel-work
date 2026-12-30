package org.mobileagent.v2.app.cloud

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.security.Principal
import java.security.cert.Certificate
import javax.crypto.KeyGenerator
import javax.net.ssl.HttpsURLConnection
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.HttpsCloudSlowBrain
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface

class NativeModelWebSearchTest {
    private val json = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)

    @TempDir
    lateinit var tempDir: Path

    @AfterEach
    fun tearDown() {
        EndpointCapabilityCache.clearForTesting()
    }

    @Test
    fun `policy matches only verified official endpoints and chat models`() {
        assertEquals(
            NativeWebSearchDialect.DASHSCOPE_ENABLE_SEARCH,
            NativeModelWebSearchPolicy.resolveDialect("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions", "qwen-plus"),
        )
        assertEquals(
            NativeWebSearchDialect.DASHSCOPE_ENABLE_SEARCH,
            NativeModelWebSearchPolicy.resolveDialect("https://dashscope-intl.aliyuncs.com/compatible-mode/v1/chat/completions", "qwen-max"),
        )
        assertEquals(
            NativeWebSearchDialect.DASHSCOPE_ENABLE_SEARCH,
            NativeModelWebSearchPolicy.resolveDialect("https://ws123.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1/chat/completions", "qwen3-plus"),
        )
        assertEquals(
            NativeWebSearchDialect.OPENAI_WEB_SEARCH_OPTIONS,
            NativeModelWebSearchPolicy.resolveDialect("https://api.openai.com/v1/chat/completions", "gpt-4o-search-preview"),
        )
        assertEquals(
            NativeWebSearchDialect.GEMINI_GOOGLE_SEARCH,
            NativeModelWebSearchPolicy.resolveDialect("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", "gemini-2.5-flash"),
        )

        // Custom relays, DeepSeek, SiliconFlow, and non-chat models must never receive guessed fields.
        assertNull(NativeModelWebSearchPolicy.resolveDialect("https://api.deepseek.com/v1/chat/completions", "deepseek-chat"))
        assertNull(NativeModelWebSearchPolicy.resolveDialect("https://api.siliconflow.cn/v1/chat/completions", "Qwen/Qwen2.5-7B-Instruct"))
        assertNull(NativeModelWebSearchPolicy.resolveDialect("https://relay.example.com/v1/chat/completions", "gpt-4o"))
        assertNull(NativeModelWebSearchPolicy.resolveDialect("https://api.openai.com/v1/chat/completions", "text-embedding-3-small"))
        assertNull(NativeModelWebSearchPolicy.resolveDialect("https://api.openai.com/v1/chat/completions", "whisper-1"))
        assertNull(NativeModelWebSearchPolicy.resolveDialect("https://api.openai.com/v1/chat/completions", ""))

        // Respect disabled flag, capability flag, and existing tools array.
        val disabledFields = mutableMapOf<String, Any?>("model" to "qwen-plus")
        assertNull(
            NativeModelWebSearchPolicy.applyToRequestFields(
                disabledFields,
                "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
                "qwen-plus",
                enabled = false,
                supportsNativeWebSearch = true,
            ),
        )
        assertFalse(disabledFields.containsKey("enable_search"))

        val unsupportedFields = mutableMapOf<String, Any?>("model" to "gpt-4o-mini")
        assertNull(
            NativeModelWebSearchPolicy.applyToRequestFields(
                unsupportedFields,
                "https://api.openai.com/v1/chat/completions",
                "gpt-4o-mini",
                enabled = true,
                supportsNativeWebSearch = false,
            ),
        )
        assertFalse(unsupportedFields.containsKey("web_search_options"))

        val withTools = mutableMapOf<String, Any?>("model" to "gpt-4o", "tools" to listOf(mapOf("type" to "function")))
        assertNull(
            NativeModelWebSearchPolicy.applyToRequestFields(
                withTools,
                "https://api.openai.com/v1/chat/completions",
                "gpt-4o",
                enabled = true,
                supportsNativeWebSearch = true,
            ),
        )
        assertFalse(withTools.containsKey("web_search_options"))
    }

    @Test
    fun `governor detects HTTP 400 and 422 native web search rejections`() {
        val governor = PromptPrefixCacheGovernor("s1", "gpt-4o")
        assertEquals(
            CacheExtensionField.NATIVE_WEB_SEARCH,
            governor.detectUnsupportedExtension(400, """{"error":{"message":"Unknown parameter: 'web_search_options'"}}"""),
        )
        assertEquals(
            CacheExtensionField.NATIVE_WEB_SEARCH,
            governor.detectUnsupportedExtension(400, """{"error":{"message":"enable_search is not supported for this model"}}"""),
        )
        assertEquals(
            CacheExtensionField.NATIVE_WEB_SEARCH,
            governor.detectUnsupportedExtension(422, """{"error":{"message":"Unknown name \"google_search\""}}"""),
        )
        assertEquals(
            CacheExtensionField.NATIVE_WEB_SEARCH,
            governor.detectUnsupportedExtension(400, """{"error":{"message":"Extra inputs are not permitted: field 'google'"}}"""),
        )
        assertNull(governor.detectUnsupportedExtension(500, """{"error":{"message":"web_search_options failed"}}"""))
    }

    @Test
    fun `voiceConversationBackend injects official dialect fields and transparently strips on 400 rejection`() {
        // 1. DashScope injects enable_search=true
        val dashCaptured = mutableListOf<String>()
        val dashBrain = HttpsCloudSlowBrain(
            endpointUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            model = "qwen-plus",
            apiKey = "sk-test-dashscope",
            clock = fakeClock(),
            connectionFactory = { url -> recordingConnection(url, dashCaptured, listOf(200 to okSseBody("百炼已回答"))) },
        )
        val dashResp = dashBrain.voiceConversationBackend(allowNativeWebSearch = true).invoke(surface(), "今天新闻", Long.MAX_VALUE / 2)
        assertEquals("百炼已回答", dashResp.summary)
        val dashPayload = json.parseObject(dashCaptured.single())
        assertEquals(true, dashPayload["enable_search"])

        // 2. Gemini injects google.tools[0].google_search
        val geminiCaptured = mutableListOf<String>()
        val geminiBrain = HttpsCloudSlowBrain(
            endpointUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            model = "gemini-2.5-flash",
            apiKey = "sk-test-gemini",
            clock = fakeClock(),
            connectionFactory = { url -> recordingConnection(url, geminiCaptured, listOf(200 to okSseBody("Gemini已回答"))) },
        )
        val geminiResp = geminiBrain.voiceConversationBackend(allowNativeWebSearch = true).invoke(surface(), "最新动态", Long.MAX_VALUE / 2)
        assertEquals("Gemini已回答", geminiResp.summary)
        val geminiPayload = json.parseObject(geminiCaptured.single())
        val googleObj = geminiPayload["google"] as? Map<*, *>
        assertNotNull(googleObj)
        val googleTools = googleObj?.get("tools") as? List<*>
        assertEquals(1, googleTools?.size)
        assertTrue((googleTools?.first() as? Map<*, *>)?.containsKey("google_search") == true)

        // 3. OpenAI injects web_search_options, auto-strips on HTTP 400 and retries transparently
        val openAiCaptured = mutableListOf<String>()
        val openAiResponses = ArrayDeque(
            listOf(
                400 to """{"error":{"message":"Unknown parameter: 'web_search_options'"}}""",
                200 to okSseBody("回退成功"),
            ),
        )
        val openAiBrain = HttpsCloudSlowBrain(
            endpointUrl = "https://api.openai.com/v1",
            model = "gpt-4o-mini",
            apiKey = "sk-test-openai",
            clock = fakeClock(),
            connectionFactory = { url -> recordingConnection(url, openAiCaptured, listOf(openAiResponses.removeFirst())) },
        )
        val openAiResp = openAiBrain.voiceConversationBackend(allowNativeWebSearch = true).invoke(surface(), "查天气", Long.MAX_VALUE / 2)
        assertEquals("回退成功", openAiResp.summary)
        assertEquals(2, openAiCaptured.size)
        assertTrue(json.parseObject(openAiCaptured[0]).containsKey("web_search_options"))
        assertFalse(json.parseObject(openAiCaptured[1]).containsKey("web_search_options"))
        assertFalse(
            EndpointCapabilityCache.get(
                endpointCapabilityKey(URL("https://api.openai.com/v1/chat/completions"), "gpt-4o-mini"),
            ).supportsNativeWebSearch,
        )

        // 4. Controlled webResearch or disabled flag must never inject native search fields
        val skippedCaptured = mutableListOf<String>()
        val skippedBrain = HttpsCloudSlowBrain(
            endpointUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            model = "qwen-max",
            apiKey = "sk-test-dashscope",
            clock = fakeClock(),
            connectionFactory = { url -> recordingConnection(url, skippedCaptured, listOf(200 to okSseBody("ok"))) },
        )
        skippedBrain.voiceConversationBackend(allowNativeWebSearch = false).invoke(surface(), "普通提问", Long.MAX_VALUE / 2)
        skippedBrain.voiceConversationBackend(webResearch = "已检索资料", allowNativeWebSearch = true).invoke(surface(), "基于资料回答", Long.MAX_VALUE / 2)
        assertEquals(2, skippedCaptured.size)
        assertFalse(json.parseObject(skippedCaptured[0]).containsKey("enable_search"))
        assertFalse(json.parseObject(skippedCaptured[1]).containsKey("enable_search"))
    }

    @Test
    fun `encrypted config store persists preferNativeModelWebSearch defaulting to false`() {
        val file = tempDir.resolve("web-search-settings")
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        fun openStore() = EncryptedConfigStore(object : EncryptedConfigStore.Storage {
            override fun read(): ByteArray? = if (Files.exists(file)) Files.readAllBytes(file) else null
            override fun write(bytes: ByteArray) { Files.write(file, bytes) }
            override fun delete() { Files.deleteIfExists(file) }
        }) { key }

        val store = openStore()
        store.save(EncryptedConfigStore.CloudSettings(baseUrl = "https://api.openai.com/v1", model = "gpt-4o-mini"), "sk-fixture-key")
        assertFalse(openStore().load().preferNativeModelWebSearch)

        val current = openStore().load()
        store.save(current.copy(preferNativeModelWebSearch = true))
        assertTrue(openStore().load().preferNativeModelWebSearch)
    }

    @Test
    fun `settings places web search under advanced model fold with optional native toggle and eye-care hygiene`() {
        val root = sequenceOf(File("src/main/kotlin/org/mobileagent/v2/app"), File("app/src/main/kotlin/org/mobileagent/v2/app"))
            .first(File::isDirectory)
        val settings = File(root, "SettingsPanelSection.kt").readText()
        val ota = File(root, "SettingsOtaController.kt").readText()
        val policy = File(root, "cloud/NativeModelWebSearchPolicy.kt").readText()
        val cascade = File(root, "voice/CascadeTextConversation.kt").readText()

        val dailySection = settings.substringAfter("val dailyCard = card(\"日常高频\")")
            .substringBefore("val lookCard = card(\"外观与语音\")")
        assertFalse(dailySection.contains("webSearchConfigRow"))

        val advancedSection = settings.substringAfter("private fun buildModelOrchestrationSection()")
            .substringBefore("addSettingsAdvancedFold(\"高级模型与预算参数\"")
        assertTrue(advancedSection.contains("card(\"联网搜索（可选）\")"))
        assertTrue(advancedSection.contains("addView(webSearchConfigRow)"))

        assertTrue(ota.contains("优先尝试模型原生联网（普通问答直出）"))
        assertTrue(ota.contains("NativeModelWebSearchPolicy.providerSupportSummary"))
        assertTrue(ota.contains("preferNativeModelWebSearch = nativeSearchSwitch.isChecked"))
        assertTrue(cascade.contains("val allowNativeWebSearch = settings.preferNativeModelWebSearch &&"))
        assertTrue(cascade.contains("!includeLocalOnly"))

        val webDialog = ota.substringAfter("internal fun SettingsPanelSection.showWebSearchConfigDialog()")
            .substringBefore("internal fun SettingsPanelSection.showMarsOpsConfig()")
        assertTrue(webDialog.contains("val urlGroup = column()"))
        assertTrue(webDialog.contains("val keyGroup = column()"))
        assertTrue(webDialog.contains("自定义搜索地址（可选）"))
        assertTrue(webDialog.contains("搜索密钥（可选）"))
        assertTrue(webDialog.contains("选填密钥（留空自动用内置）"))
        assertTrue(webDialog.contains("urlGroup.visibility = if (chosen == \"searxng\") View.VISIBLE else View.GONE"))
        assertTrue(webDialog.contains("keyGroup.visibility = if (chosen.isNotEmpty()) View.VISIBLE else View.GONE"))
        assertTrue(webDialog.contains("applyProviderVisibility()"))

        val forbidden = Regex("""Color\.(?:BLACK|WHITE)|Color\.parseColor|WebView|#(?:000000|FFFFFF)|0x(?:FF000000|FFFFFFFF)""", RegexOption.IGNORE_CASE)
        assertFalse(forbidden.containsMatchIn(policy))
        assertFalse(forbidden.containsMatchIn(webDialog))
    }

    private fun fakeClock() = object : Clock {
        override fun monotonicNanos(): Long = 1_000_000_000L
    }

    private fun surface() = ObservedSurface(
        captureId = "cap",
        monotonicNanos = 1L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = "pkg",
        viewportWidthPx = 100,
        viewportHeightPx = 100,
        isSecureFlagSuspected = false,
        surfaceFingerprint = "fp",
    )

    private fun okSseBody(text: String): String = buildString {
        append("data: ")
        append(StrictJsonCodec.encode(mapOf("choices" to listOf(mapOf("delta" to mapOf("content" to text), "finish_reason" to "stop")))))
        append("\n\n")
        append("data: [DONE]\n\n")
    }

    private fun recordingConnection(
        url: URL,
        captured: MutableList<String>,
        responses: List<Pair<Int, String>>,
    ): HttpsURLConnection {
        var idx = 0
        val out = ByteArrayOutputStream()
        return object : HttpsURLConnection(url) {
            private var currentCode = 200
            private var currentBody = ""
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy(): Boolean = false
            override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
            override fun getLocalCertificates(): Array<Certificate>? = null
            override fun getServerCertificates(): Array<Certificate> = emptyArray()
            override fun getPeerPrincipal(): Principal? = null
            override fun getOutputStream() = out
            override fun getResponseCode(): Int {
                captured += out.toString(Charsets.UTF_8.name())
                val pair = responses[idx.coerceAtMost(responses.lastIndex)]
                idx++
                currentCode = pair.first
                currentBody = pair.second
                return currentCode
            }
            override fun getContentType(): String = if (currentCode in 200..299) "text/event-stream" else "application/json"
            override fun getInputStream(): InputStream = ByteArrayInputStream(currentBody.toByteArray(Charsets.UTF_8))
            override fun getErrorStream(): InputStream? =
                if (currentCode in 200..299) null else ByteArrayInputStream(currentBody.toByteArray(Charsets.UTF_8))
        }
    }
}
