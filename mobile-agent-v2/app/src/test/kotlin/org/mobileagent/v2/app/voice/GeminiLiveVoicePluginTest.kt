package org.mobileagent.v2.app.voice

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.fastbrain.DeviceFingerprint
import org.mobileagent.v2.app.fastbrain.FastBrainActionExecutor
import org.mobileagent.v2.app.fastbrain.FastBrainActionKind
import org.mobileagent.v2.app.fastbrain.FastBrainBootstrapScanner
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.FastBrainSystemProbe
import org.mobileagent.v2.app.fastbrain.GlobalActionCapabilities
import org.mobileagent.v2.app.fastbrain.LocalAppEntry
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.fastbrain.SqliteFastBrainCatalogStore
import org.mobileagent.v2.app.fastbrain.StandardIntentSpec
import org.mobileagent.v2.app.voice.plugins.GeminiLiveVoicePlugin
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.voice.VoiceEngineEndpointConfig
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import org.mobileagent.v2.spi.voice.VoicePcmFrame
import org.mobileagent.v2.spi.voice.VoiceSessionEvent
import org.mobileagent.v2.spi.voice.VoiceSessionState
import org.mobileagent.v2.spi.voice.VoiceVideoFrame
import java.nio.file.Path
import java.util.Base64

/** Pure-JVM tests for [GeminiLiveVoicePlugin] (zero `.so` loaded, zero real network). */
class GeminiLiveVoicePluginTest {

    private class FakeWebSocketClient : VoiceWebSocketClient {
        var connectedUrl: String = ""
        var connectedHeaders: Map<String, String> = emptyMap()
        val sentTexts = mutableListOf<String>()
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
            sentTexts += text
            return true
        }

        override fun sendBinary(bytes: ByteArray): Boolean = open

        override fun close(code: Int, reason: String) {
            open = false
        }

        fun emitServerJson(json: String) {
            listener?.onTextMessage(json)
        }
    }

    private class StubProbe : FastBrainSystemProbe {
        override fun deviceFingerprint(): DeviceFingerprint = DeviceFingerprint("samsung", "SM-S9210", 34, "samsung")
        override fun ownPackageName(): String = "org.mobileagent.v2.app"
        override fun queryLauncherApps(): List<LocalAppEntry> = listOf(
            LocalAppEntry("com.sankuai.meituan", "美团", listOf("美团", "meituan")),
            LocalAppEntry("com.eg.android.AlipayGphone", "支付宝", listOf("支付宝", "alipay")),
        )
        override fun hasLaunchablePackage(packageName: String): Boolean = packageName == "com.sankuai.meituan"
        override fun resolveIntentHandler(intentSpec: StandardIntentSpec): String = "com.android.system"
        override fun probeTorchCameraId(): String = "0"
        override fun probeAudioControlAvailable(): Boolean = true
        override fun probeBatteryAvailable(): Boolean = true
        override fun probeStorageMemoryAvailable(): Boolean = true
        override fun probeThermalApiAvailable(): Boolean = true
        override fun probeAccessibilityGlobalActions(): GlobalActionCapabilities = GlobalActionCapabilities.forSdk(34)
        override fun isTargetSdkVisibilityRestricted(): Boolean = false
    }

    private class StubExecutor : FastBrainActionExecutor {
        val log = mutableListOf<String>()
        override fun queryBatterySummary(): String = "当前电量 88%"
        override fun queryVolumeSummary(): String = "媒体音量 50%"
        override fun queryStorageMemoryThermalSummary(): String = "可用存储 64.0 GB"
        override fun launchApp(packageName: String, activityName: String?): Boolean = true.also { log += "LAUNCH:$packageName" }
        override fun setTorchNative(cameraId: String, enabled: Boolean): Boolean = true.also { log += "TORCH:$cameraId:$enabled" }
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
    fun providerErrorAndCloseReasonAreSanitizedBeforeEmission() {
        val key = "opaque-gemini-fixture"
        val ws = FakeWebSocketClient()
        val plugin = GeminiLiveVoicePlugin(webSocketFactory = { ws })
        val events = mutableListOf<VoiceSessionEvent>()
        val config = VoiceUserSettings(geminiApiKey = key).endpointConfigFor(VoiceEngineKind.GEMINI_LIVE)
        assertTrue(plugin.connect(config) { events += it })
        ws.emitServerJson(
            """{"error":{"status":"INVALID_ARGUMENT","code":400,"message":"Unsupported model (x-goog-api-key=$key)"}}""",
        )
        ws.listener?.onClosed(1011, "Service unavailable: Authorization: Bearer $key")

        val (provider, close) = events.filterIsInstance<VoiceSessionEvent.SessionError>()
        assertEquals("INVALID_ARGUMENT", provider.errorCode)
        assertTrue(provider.failoverEligible)
        assertTrue(provider.message.contains("Unsupported model"))
        assertEquals("WS_CLOSED_1011", close.errorCode)
        assertTrue(close.message.contains("Service unavailable"))
        for (error in listOf(provider, close)) {
            for (secret in listOf(key, "x-goog-api-key", "Authorization", "Bearer")) {
                assertFalse(error.message.contains(secret, ignoreCase = true))
            }
        }
        plugin.disconnect()
    }

    @Test
    fun handshakeAudioVideoFramingServerAudioInterruptAndToolCallLoopWorkEndToEnd(@TempDir tempDir: Path) {
        val fakeWs = FakeWebSocketClient()
        val plugin = GeminiLiveVoicePlugin(webSocketFactory = { fakeWs }, nowEpochMs = { 5_000L })
        val events = mutableListOf<VoiceSessionEvent>()

        val config = VoiceEngineEndpointConfig(
            engineKind = VoiceEngineKind.GEMINI_LIVE,
            wsUrl = GeminiLiveVoicePlugin.DEFAULT_WS_URL,
            model = "gemini-2.0-flash-live-001",
            apiKey = "AIza-secret-test-key",
            voiceName = "Aoede",
            systemInstruction = "你是 Mars 语音助手",
            tools = VoiceToolBridge.DEFAULT_TOOL_SPECS,
        )
        // API key must never leak in toString()
        assertFalse(config.toString().contains("AIza-secret-test-key"))

        assertTrue(plugin.connect(config) { events += it })
        assertEquals("AIza-secret-test-key", fakeWs.connectedHeaders["x-goog-api-key"])
        assertEquals(1, fakeWs.sentTexts.size)
        val setupMsg = fakeWs.sentTexts.first()
        assertTrue(setupMsg.contains("\"setup\""))
        assertTrue(setupMsg.contains("\"models/gemini-2.0-flash-live-001\""))
        assertTrue(setupMsg.contains("\"responseModalities\":[\"AUDIO\"]"))
        assertTrue(setupMsg.contains("\"inputAudioTranscription\":{}"))
        assertTrue(setupMsg.contains("\"outputAudioTranscription\":{}"))
        assertTrue(setupMsg.contains("\"functionDeclarations\""))
        assertTrue(setupMsg.contains(VoiceToolBridge.TOOL_FAST_ACTION))

        // 1. Send 16kHz PCM audio frame + 1fps JPEG video frame
        val pcmOut = byteArrayOf(1, 2, 3, 4, 5, 6)
        assertTrue(plugin.sendAudioFrame(VoicePcmFrame(pcmOut, sampleRateHz = 16_000)))
        val audioJson = fakeWs.sentTexts.last()
        assertTrue(audioJson.contains("\"realtimeInput\""))
        assertTrue(audioJson.contains("\"audio/pcm;rate=16000\""))
        assertTrue(audioJson.contains(Base64.getEncoder().encodeToString(pcmOut)))

        val jpegOut = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22)
        assertTrue(plugin.sendVideoFrame(VoiceVideoFrame(jpegOut, widthPx = 640, heightPx = 480)))
        val videoJson = fakeWs.sentTexts.last()
        assertTrue(videoJson.contains("\"image/jpeg\""))
        assertTrue(videoJson.contains(Base64.getEncoder().encodeToString(jpegOut)))

        // 2. Receive setupComplete, 24kHz PCM audio + outputTranscription, then interrupted
        val downlinkPcm = byteArrayOf(10, 20, 30, 40)
        val downlinkB64 = Base64.getEncoder().encodeToString(downlinkPcm)
        fakeWs.emitServerJson("""{"setupComplete":{}}""")
        fakeWs.emitServerJson(
            """{"serverContent":{"outputTranscription":{"text":"好的，马上打开"},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$downlinkB64"}}]}},"usageMetadata":{"promptTokenCount":120,"candidatesTokenCount":45}}""",
        )
        val audioEvents = events.filterIsInstance<VoiceSessionEvent.AudioOut>()
        assertEquals(1, audioEvents.size)
        assertEquals(24_000, audioEvents.single().frame.sampleRateHz)
        assertArrayEquals(downlinkPcm, audioEvents.single().frame.pcm16Bytes)
        assertTrue(events.filterIsInstance<VoiceSessionEvent.TranscriptDelta>().any { it.text == "好的，马上打开" && !it.isUser })
        assertTrue(events.filterIsInstance<VoiceSessionEvent.UsageSnapshot>().any { it.reportedPromptTokens == 120L && it.reportedCompletionTokens == 45L })

        fakeWs.emitServerJson("""{"serverContent":{"interrupted":true}}""")
        assertTrue(events.filterIsInstance<VoiceSessionEvent.BargeInDetected>().any { it.source == "server_interrupted" })
        assertTrue(events.filterIsInstance<VoiceSessionEvent.StateChanged>().any { it.state == VoiceSessionState.INTERRUPTED })

        // 3. Full toolCall -> VoiceToolBridge -> toolResponse closed loop
        JdbcSqliteStore.open(tempDir.resolve("gemini_tool.sqlite").toString()).use { db ->
            val store = SqliteFastBrainCatalogStore(db)
            FastBrainBootstrapScanner(store, StubProbe(), nowEpochMs = { 1_000L }).bootstrapIfNeeded()
            val exec = StubExecutor()
            val bus = EmergencyStopBus()
            val coordinator = Mode1FastBrainFirstHopCoordinator(
                router = FastBrainPrimitiveRouter(store, exec, emergencyStopBus = bus),
                emergencyStopBus = bus,
            )
            val bridge = VoiceToolBridge(firstHopCoordinator = coordinator, emergencyStopBus = bus)

            // Safe L1 command: 打开手电筒 -> EXECUTED
            fakeWs.emitServerJson(
                """{"toolCall":{"functionCalls":[{"id":"call-torch-1","name":"mars_fast_action","args":{"command":"打开手电筒"}}]}}""",
            )
            val toolEvent = events.filterIsInstance<VoiceSessionEvent.ToolCall>().last()
            assertEquals("call-torch-1", toolEvent.request.callId)
            val toolResult = bridge.execute(toolEvent.request)
            assertEquals(VoiceToolBridge.STATUS_EXECUTED, toolResult.status)
            assertTrue(toolResult.ok)
            assertEquals(listOf("TORCH:0:true"), exec.log)
            assertTrue(plugin.submitToolResult(toolResult))
            val toolRespJson = fakeWs.sentTexts.last()
            assertTrue(toolRespJson.contains("\"toolResponse\""))
            assertTrue(toolRespJson.contains("\"call-torch-1\""))
            assertTrue(toolRespJson.contains("\"EXECUTED\""))

            // A final payment confirmation requires L2 approval.
            fakeWs.emitServerJson(
                """{"toolCall":{"functionCalls":[{"id":"call-l2-1","name":"mars_fast_action","args":{"command":"打开支付宝确认付款"}}]}}""",
            )
            val l2Req = events.filterIsInstance<VoiceSessionEvent.ToolCall>().last().request
            val l2Result = bridge.execute(l2Req)
            assertEquals(VoiceToolBridge.STATUS_REQUIRE_L2_APPROVAL, l2Result.status)
            assertFalse(l2Result.ok)
            assertTrue(plugin.submitToolResult(l2Result))
            assertTrue(fakeWs.sentTexts.last().contains("\"REQUIRE_L2_APPROVAL\""))
            assertEquals(1, exec.log.size)
        }

        plugin.disconnect("test_done")
    }

    @Test
    fun finalizedTurnUsesUserAndAssistantTranscriptsAndDropsInterruptedOutput() {
        val socket = FakeWebSocketClient()
        val plugin = GeminiLiveVoicePlugin(webSocketFactory = { socket })
        val events = mutableListOf<VoiceSessionEvent>()
        val config = VoiceUserSettings(geminiApiKey = "fixture").endpointConfigFor(VoiceEngineKind.GEMINI_LIVE)
        assertTrue(plugin.connect(config) { events += it })
        fun send(content: String) = socket.emitServerJson("""{"serverContent":$content}""")
        fun finalTurns() = events.filterIsInstance<VoiceSessionEvent.TranscriptDelta>()
            .filter { it.isFinal }.map { it.isUser to it.text }

        send("""{"inputTranscription":{"text":"请记住","finished":false}}""")
        send("""{"outputTranscription":{"text":"播报中途"}}""")
        send("""{"interrupted":true,"turnComplete":true}""")
        assertTrue(finalTurns().isEmpty())
        send("""{"inputTranscription":{"text":"请记住我喝美式","finished":true}}""")
        send("""{"outputTranscription":{"text":"记住了"}}""")
        send("""{"outputTranscription":{"text":"，您偏好美式。"}}""")
        assertEquals(listOf(true to "请记住我喝美式"), finalTurns())
        send("""{"turnComplete":true}""")
        assertEquals(listOf(true to "请记住我喝美式", false to "记住了，您偏好美式。"), finalTurns())
        send("""{"outputTranscription":{"text":"异步","finished":false}}""")
        send("""{"turnComplete":true}""")
        assertEquals(2, finalTurns().size)
        send("""{"outputTranscription":{"text":"定稿","finished":true}}""")
        assertEquals(false to "异步定稿", finalTurns().last())
        plugin.disconnect()
    }
}
