package org.mobileagent.v2.app.voice

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.fastbrain.FastBrainActionExecutor
import org.mobileagent.v2.app.fastbrain.FastBrainActionKind
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.fastbrain.SqliteFastBrainCatalogStore
import org.mobileagent.v2.app.voice.VoiceJson.longVal
import org.mobileagent.v2.app.voice.VoiceJson.obj
import org.mobileagent.v2.app.voice.VoiceJson.str
import org.mobileagent.v2.app.voice.plugins.OpenAiRealtimePresets
import org.mobileagent.v2.app.voice.plugins.OpenAiRealtimeVoicePlugin
import org.mobileagent.v2.app.voice.plugins.isDashScopeEndpoint
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import org.mobileagent.v2.spi.voice.VoicePcmFrame
import org.mobileagent.v2.spi.voice.VoiceSessionEvent
import org.mobileagent.v2.spi.voice.VoiceSessionState
import java.util.Base64

/** Pure-JVM tests for [OpenAiRealtimeVoicePlugin] and RFC 6455 handshake helpers (zero `.so` loaded). */
class OpenAiRealtimeVoicePluginTest {

    private class RecordingWsClient : VoiceWebSocketClient {
        var connectedUrl = ""
        var connectedHeaders = emptyMap<String, String>()
        val sent = mutableListOf<String>()
        var listener: VoiceWebSocketListener? = null
        private var open = false

        override fun isOpen(): Boolean = open

        override fun connect(
            url: String,
            headers: Map<String, String>,
            connectTimeoutMs: Int,
            listener: VoiceWebSocketListener,
        ): Boolean {
            connectedUrl = url
            connectedHeaders = headers
            this.listener = listener
            open = true
            listener.onOpen()
            return true
        }

        override fun sendText(text: String): Boolean {
            if (!open) return false
            sent += text
            return true
        }

        override fun sendBinary(bytes: ByteArray): Boolean = open

        override fun close(code: Int, reason: String) {
            open = false
        }

        fun pushServer(json: String) {
            listener?.onTextMessage(json)
        }
    }

    private object EmptyCatalog : SqliteStore, SqliteTransaction {
        override fun <T> transaction(block: SqliteTransaction.() -> T): T = block(this)
        override fun execute(sql: String, args: List<Any?>): Int = 0
        override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> = emptyList()
    }

    private class SimpleExecutor : FastBrainActionExecutor {
        override fun queryBatterySummary(): String = "当前电量 77%（未充电）"
        override fun queryVolumeSummary(): String = "媒体音量 40%"
        override fun queryStorageMemoryThermalSummary(): String = "可用存储 40.0 GB"
        override fun launchApp(packageName: String, activityName: String?): Boolean = true
        override fun setTorchNative(cameraId: String, enabled: Boolean): Boolean = true
        override fun setVolume(directionOrPercent: String): Boolean = true
        override fun setRingerMode(mode: String): Boolean = true
        override fun dispatchMediaKey(command: String): Boolean = true
        override fun performGlobalAction(actionKind: FastBrainActionKind): Boolean = true
        override fun openCameraPreview(targetPackage: String?): Boolean = true
        override fun openRecorderUi(targetPackage: String?): Boolean = true
        override fun openDialerDraft(phoneNumber: String?): Boolean = true
        override fun openSmsDraft(recipient: String?, body: String?): Boolean = true
        override fun openCalendarDraft(title: String?): Boolean = true
        override fun openMapQuery(query: String): Boolean = true
        override fun openHttpsUrl(url: String): Boolean = true
        override fun writeClipboard(text: String): Boolean = true
        override fun openShareSheet(text: String): Boolean = true
        override fun addLocalNote(content: String): Boolean = true
    }

    @Test
    fun handshakeProbeValidatesUpgradeAndReportsSanitizedFailure() {
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            JdkWssWebSocketClient.computeWebSocketAccept("dGhlIHNhbXBsZSBub25jZQ=="),
        )
        assertTrue(
            JdkWssWebSocketClient.probeHandshake(
                url = VoiceUserSettings.DASHSCOPE_QWEN_OMNI_URL,
                factory = { RecordingWsClient() },
            ).ok,
        )

        val apiKey = "opaque-probe-fixture"
        val failed = JdkWssWebSocketClient.probeHandshake(
            url = VoiceUserSettings.DASHSCOPE_QWEN_OMNI_URL,
            headers = mapOf("Authorization" to "Bearer $apiKey"),
            factory = {
                object : VoiceWebSocketClient by RecordingWsClient() {
                    override fun connect(
                        url: String,
                        headers: Map<String, String>,
                        connectTimeoutMs: Int,
                        listener: VoiceWebSocketListener,
                    ): Boolean {
                        listener.onFailure(
                            apiKey,
                            "Bad request ($apiKey), Authorization: Bearer: reflected-fixture, x-goog-api-key: hidden-fixture",
                            400,
                        )
                        return false
                    }
                }
            },
        )
        assertFalse(failed.ok)
        assertEquals(400, failed.httpStatus)
        assertTrue(failed.detail.contains("Bad request"))
        assertSecretsRemoved(failed.detail, apiKey, "reflected-fixture", "hidden-fixture")
    }

    @Test
    fun dashScopeWaitsForSessionCreatedAndStreamsPcmWithEventIds() {
        val dashWs = RecordingWsClient()
        val dashPlugin = OpenAiRealtimeVoicePlugin(webSocketFactory = { dashWs }, nowEpochMs = { 2_000L })
        val dashEvents = mutableListOf<VoiceSessionEvent>()
        val dashPreset = OpenAiRealtimePresets.dashscopeQwenOmni(
            apiKey = "sk-dashscope-test",
            extraHeaders = mapOf("oPeNaI-BeTa" to "realtime=v1"),
            tools = VoiceToolBridge.DEFAULT_TOOL_SPECS,
        )
        assertEquals(VoiceUserSettings.PRESET_DASHSCOPE_QWEN_OMNI, dashPreset.presetId)
        assertFalse(dashPreset.toString().contains("sk-dashscope-test"))

        assertTrue(dashPlugin.connect(dashPreset) { dashEvents += it })
        assertEquals(
            "wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen-omni-turbo-realtime",
            dashWs.connectedUrl,
        )
        assertEquals("Bearer sk-dashscope-test", dashWs.connectedHeaders["Authorization"])
        val uplink = byteArrayOf(7, 8, 9, 10)
        assertFalse(dashWs.connectedHeaders.keys.any { it.equals("OpenAI-Beta", ignoreCase = true) })
        assertTrue(dashWs.sent.isEmpty())
        assertFalse(dashPlugin.sendAudioFrame(VoicePcmFrame(uplink, 16_000)))
        assertFalse(dashEvents.filterIsInstance<VoiceSessionEvent.StateChanged>().any { it.state == VoiceSessionState.LISTENING })
        repeat(2) { dashWs.pushServer("""{"type":"session.created"}""") }

        val update = checkNotNull(VoiceJson.parseObject(dashWs.sent.single()))
        assertEquals("session.update", update.str("type"))
        assertEquals("event_2000_1", update.str("event_id"))
        val session = checkNotNull(update.obj("session"))
        assertEquals("pcm", session.str("input_audio_format"))
        assertEquals("pcm", session.str("output_audio_format"))
        assertEquals("gummy-realtime-v1", session.obj("input_audio_transcription")?.str("model"))
        assertEquals("Chelsie", session.str("voice"))
        assertEquals(listOf("text", "audio"), session["modalities"])
        assertEquals(dashPreset.systemInstruction, session.str("instructions"))
        val vad = checkNotNull(session.obj("turn_detection"))
        assertEquals("server_vad", vad.str("type"))
        assertEquals("0.5", vad["threshold"].toString())
        assertEquals(800L, vad.longVal("silence_duration_ms"))
        assertFalse(session.containsKey("tools"))
        assertFalse(session.containsKey("tool_choice"))

        assertTrue(dashPlugin.sendAudioFrame(VoicePcmFrame(uplink, 16_000)))
        val append = checkNotNull(VoiceJson.parseObject(dashWs.sent.last()))
        assertEquals("input_audio_buffer.append", append.str("type"))
        assertEquals("event_2000_2", append.str("event_id"))
        assertEquals(Base64.getEncoder().encodeToString(uplink), append.str("audio"))

        assertTrue(dashPlugin.clearInputAudioBuffer())
        assertTrue(dashWs.sent.last().contains("\"type\":\"input_audio_buffer.clear\""))

        assertTrue(dashPlugin.interrupt())
        assertTrue(dashWs.sent.last().contains("\"type\":\"response.cancel\""))

        val downlink = byteArrayOf(11, 22, 33, 44)
        val downlinkB64 = Base64.getEncoder().encodeToString(downlink)
        dashWs.pushServer("""{"type":"response.audio.delta","delta":"$downlinkB64"}""")
        dashWs.pushServer("""{"type":"response.audio_transcript.delta","delta":"当前电量 77%"}""")
        dashWs.pushServer("""{"type":"response.done","response":{"usage":{"input_tokens":80,"output_tokens":35}}}""")

        val outAudio = dashEvents.filterIsInstance<VoiceSessionEvent.AudioOut>().single()
        assertEquals(24_000, outAudio.frame.sampleRateHz)
        assertArrayEquals(downlink, outAudio.frame.pcm16Bytes)
        assertTrue(dashEvents.filterIsInstance<VoiceSessionEvent.TranscriptDelta>().any { it.text == "当前电量 77%" })
        assertTrue(dashEvents.filterIsInstance<VoiceSessionEvent.UsageSnapshot>().any { it.reportedPromptTokens == 80L && it.reportedCompletionTokens == 35L })
        dashPlugin.disconnect()
    }

    @Test
    fun openAiBetaKeepsPcm16AndToolCallLoop() {
        val ws = RecordingWsClient()
        val plugin = OpenAiRealtimeVoicePlugin(webSocketFactory = { ws }, nowEpochMs = { 3_000L })
        val events = mutableListOf<VoiceSessionEvent>()
        val preset = OpenAiRealtimePresets.openAiRealtime(apiKey = "sk-openai-test", tools = VoiceToolBridge.DEFAULT_TOOL_SPECS)
        assertTrue(plugin.connect(preset) { events += it })
        assertEquals("wss://api.openai.com/v1/realtime?model=gpt-4o-realtime-preview", ws.connectedUrl)
        assertEquals("realtime=v1", ws.connectedHeaders["OpenAI-Beta"])
        val update = checkNotNull(VoiceJson.parseObject(ws.sent.single()))
        val session = checkNotNull(update.obj("session"))
        assertEquals("pcm16", session.str("input_audio_format"))
        assertEquals("pcm16", session.str("output_audio_format"))
        assertEquals("auto", session.str("tool_choice"))
        assertTrue(ws.sent.single().contains(VoiceToolBridge.TOOL_DEVICE_STATUS))
        assertFalse(update.containsKey("event_id"))

        val bus = EmergencyStopBus()
        val router = FastBrainPrimitiveRouter(
            SqliteFastBrainCatalogStore(EmptyCatalog), SimpleExecutor(), emergencyStopBus = bus,
        )
        val bridge = VoiceToolBridge(Mode1FastBrainFirstHopCoordinator(router, bus), bus)
        ws.pushServer(
            """{"type":"response.function_call_arguments.done","call_id":"call-bat-1","name":"mars_device_status","arguments":"{\"metric\":\"battery\"}"}""",
        )
        ws.pushServer(
            """{"type":"response.output_item.done","item":{"type":"function_call","call_id":"call-bat-1","name":"mars_device_status","arguments":"{\"metric\":\"battery\"}"}}""",
        )
        val result = bridge.execute(events.filterIsInstance<VoiceSessionEvent.ToolCall>().single().request)
        assertEquals(VoiceToolBridge.STATUS_EXECUTED, result.status)
        assertTrue(result.speechHint.contains("77%"))
        assertTrue(plugin.submitToolResult(result))
        val (item, create) = ws.sent.takeLast(2)
        assertTrue(item.contains("\"type\":\"conversation.item.create\""))
        assertTrue(item.contains("\"type\":\"function_call_output\""))
        assertTrue(item.contains("\"call_id\":\"call-bat-1\""))
        assertEquals("{\"type\":\"response.create\"}", create)
        plugin.disconnect()
    }

    @Test
    fun dashScopeHostAndModelDetermineTheDialectAndDefaultVoice() {
        val config = VoiceUserSettings(
            openAiPresetId = VoiceUserSettings.PRESET_OPENAI_REALTIME,
            openAiWsUrl = "wss://DASHSCOPE-INTL.ALIYUNCS.COM/api-ws/v1/realtime",
            openAiModel = "qwen3-omni-flash-realtime",
            openAiApiKey = "fixture",
        ).endpointConfigFor(VoiceEngineKind.OPENAI_REALTIME_COMPAT)
        assertTrue(isDashScopeEndpoint(config))
        assertTrue(isDashScopeEndpoint(config.copy(wsUrl = "wss://project.maas.aliyuncs.com/realtime")))
        assertFalse(isDashScopeEndpoint(config.copy(wsUrl = "wss://dashscope.aliyuncs.com.example.test/realtime")))
        assertFalse(isDashScopeEndpoint(config.copy(wsUrl = "wss://example.test/?host=dashscope.aliyuncs.com")))

        val ws = RecordingWsClient()
        val plugin = OpenAiRealtimeVoicePlugin(webSocketFactory = { ws })
        assertTrue(plugin.connect(config) {})
        assertFalse(ws.connectedHeaders.containsKey("OpenAI-Beta"))
        assertTrue(ws.sent.isEmpty())
        ws.pushServer("""{"type":"session.created"}""")
        val qwen3 = checkNotNull(VoiceJson.parseObject(ws.sent.single())?.obj("session"))
        assertEquals("Cherry", qwen3.str("voice"))
        assertFalse(qwen3.containsKey("tools"))
        assertFalse(qwen3.containsKey("tool_choice"))
        plugin.disconnect()

        for (voice in listOf("", "ExplicitVoice")) {
            ws.sent.clear()
            val audio = config.copy(model = "qwen-audio-realtime", voiceName = voice)
            assertTrue(plugin.connect(audio) {})
            ws.pushServer("""{"type":"session.created"}""")
            val session = checkNotNull(VoiceJson.parseObject(ws.sent.single())?.obj("session"))
            assertEquals(voice.takeIf(String::isNotBlank), session.str("voice"))
            plugin.disconnect()
        }
    }

    @Test
    fun openAiGaKeepsNestedAudioAndTools() {
        val ws = RecordingWsClient()
        val plugin = OpenAiRealtimeVoicePlugin(webSocketFactory = { ws })
        val config = VoiceUserSettings(
            openAiPresetId = VoiceUserSettings.PRESET_OPENAI_REALTIME_GA,
            openAiWsUrl = VoiceUserSettings.OPENAI_REALTIME_URL,
            openAiModel = "gpt-realtime",
            openAiApiKey = "fixture",
        ).endpointConfigFor(VoiceEngineKind.OPENAI_REALTIME_COMPAT)
        assertTrue(plugin.connect(config) {})
        assertFalse(ws.connectedHeaders.containsKey("OpenAI-Beta"))
        val session = checkNotNull(VoiceJson.parseObject(ws.sent.single())?.obj("session"))
        assertEquals("realtime", session.str("type"))
        assertEquals("audio/pcm", session.obj("audio")?.obj("input")?.obj("format")?.str("type"))
        assertEquals("whisper-1", session.obj("audio")?.obj("input")?.obj("transcription")?.str("model"))
        assertEquals("alloy", session.obj("audio")?.obj("output")?.str("voice"))
        assertEquals("auto", session.str("tool_choice"))
        plugin.disconnect()
    }

    @Test
    fun interruptedResponseDoesNotPersistAnAssistantTurnAndCompletedResponseUsesTheAudioTranscript() {
        val socket = RecordingWsClient()
        val plugin = OpenAiRealtimeVoicePlugin(webSocketFactory = { socket })
        val events = mutableListOf<VoiceSessionEvent>()
        assertTrue(plugin.connect(OpenAiRealtimePresets.openAiRealtime(apiKey = "fixture")) { events += it })
        fun finalTurns() = events.filterIsInstance<VoiceSessionEvent.TranscriptDelta>()
            .filter { it.isFinal }.map { it.isUser to it.text }
        socket.pushServer("""{"type":"conversation.item.input_audio_transcription.completed","transcript":"查咖啡价格"}""")
        socket.pushServer("""{"type":"response.audio_transcript.done","response_id":"one","transcript":"被打断"}""")
        socket.pushServer("""{"type":"response.done","response":{"id":"one","status":"cancelled"}}""")
        socket.pushServer("""{"type":"response.audio_transcript.done","response_id":"two","transcript":"这是语音答复"}""")
        socket.pushServer("""{"type":"response.text.done","response_id":"two","text":"重复字幕"}""")
        assertEquals(listOf(true to "查咖啡价格"), finalTurns())
        socket.pushServer("""{"type":"response.done","response":{"id":"two","status":"completed"}}""")
        assertEquals(listOf(true to "查咖啡价格", false to "这是语音答复"), finalTurns())
        plugin.disconnect()
    }

    @Test
    fun providerErrorAndAbnormalCloseBothCarrySanitizedDetails() {
        val apiKey = "opaque-session-fixture"
        val ws = RecordingWsClient()
        val events = mutableListOf<VoiceSessionEvent>()
        val plugin = OpenAiRealtimeVoicePlugin(webSocketFactory = { ws })
        assertTrue(plugin.connect(OpenAiRealtimePresets.dashscopeQwenOmni(apiKey = apiKey)) { events += it })
        val markers = listOf(
            "invalid_parameter", "invalid_request", "model_not_found", "unsupported",
            "access_denied", "arrearage", "bad_request",
        )
        for (code in markers) {
            val error = mapOf("code" to code, "message" to "Provider refused the request ($apiKey)")
            ws.pushServer(VoiceJson.encodeValue(mapOf("type" to "error", "error" to error)))
        }
        ws.listener?.onClosed(1008, "model unavailable, Authorization: Bearer $apiKey, sk-short, AIzaTiny")
        val errors = events.filterIsInstance<VoiceSessionEvent.SessionError>()
        assertEquals(markers + "WS_CLOSED_1008", errors.map { it.errorCode })
        assertTrue(errors.all { it.failoverEligible })
        assertTrue(errors.first().message.contains("Provider refused the request"))
        assertTrue(errors.last().message.contains("model unavailable"))
        errors.forEach { assertSecretsRemoved(it.message, apiKey, "sk-short", "AIzaTiny") }
        plugin.disconnect()
    }

    private fun assertSecretsRemoved(message: String, vararg values: String) {
        for (secret in listOf("Authorization", "Bearer", "x-goog-api-key") + values) {
            assertFalse(message.contains(secret, ignoreCase = true))
        }
    }
}
