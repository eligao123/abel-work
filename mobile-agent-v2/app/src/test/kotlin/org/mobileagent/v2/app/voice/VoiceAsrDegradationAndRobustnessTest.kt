package org.mobileagent.v2.app.voice

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ElderCareConfirmation
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.PersonaConfiguration
import org.mobileagent.v2.app.PersonaConfigurationSnapshot
import org.mobileagent.v2.app.PersonaPreference
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.orchestration.IntentClarifier
import org.mobileagent.v2.app.orchestration.MarsRootOrchestrator
import org.mobileagent.v2.app.orchestration.MarsRootOrchestratorTest.RecordingExecutor
import org.mobileagent.v2.app.orchestration.routeCatalog
import org.mobileagent.v2.app.voice.plugins.AsrCandidateSelector
import org.mobileagent.v2.app.voice.plugins.AsrDegradationKind
import org.mobileagent.v2.app.voice.plugins.AsrDegradationPolicy
import org.mobileagent.v2.app.voice.plugins.CascadeAsrBridge
import org.mobileagent.v2.app.voice.plugins.CascadeAsrConfig
import org.mobileagent.v2.app.voice.plugins.CascadeRecognition
import org.mobileagent.v2.app.voice.plugins.CascadeTtsBridge
import org.mobileagent.v2.app.voice.plugins.CascadeVoicePlugin
import org.mobileagent.v2.app.voice.plugins.DialectCandidateReranker
import org.mobileagent.v2.app.voice.plugins.OfflinePackAvailability
import org.mobileagent.v2.app.voice.plugins.OfflineVoiceCapabilitySnapshot
import org.mobileagent.v2.app.voice.plugins.ZeroFootprintOfflineVoiceCapabilityProvider
import org.mobileagent.v2.spi.voice.VoiceEngineEndpointConfig
import org.mobileagent.v2.spi.voice.VoiceSessionEvent
import java.util.Locale

class VoiceAsrDegradationAndRobustnessTest {
    @AfterEach
    fun tearDown() {
        MarsDiagLog.sinkForTesting = null
    }

    @Test
    fun `zero-footprint offline voice pack contract defaults to 0 MB opt-in for sherpa-onnx and llama-cpp`() {
        val provider = ZeroFootprintOfflineVoiceCapabilityProvider(systemOnDeviceProbe = { false })
        val snapshot = provider.probe(Locale.SIMPLIFIED_CHINESE)

        assertEquals("zh-CN", snapshot.localeTag)
        assertFalse(snapshot.systemOnDeviceAvailable)
        assertEquals(OfflinePackAvailability.NOT_INSTALLED_ZERO_MB, snapshot.sherpaOnnxAsr)
        assertEquals(OfflinePackAvailability.NOT_INSTALLED_ZERO_MB, snapshot.llamaCppLocalLlm)
        assertEquals(0L, snapshot.installedBytes)
        assertTrue(snapshot.optInDownloadSupported)
        assertFalse(snapshot.hasReadyOfflineAsr)
    }

    @Test
    fun `degradation policy distinguishes error 12 offline vs online and network error with or without sherpa pack`() {
        val noPack = OfflineVoiceCapabilitySnapshot("zh-CN", systemOnDeviceAvailable = false)
        val withSherpa = noPack.copy(sherpaOnnxAsr = OfflinePackAvailability.INSTALLED_READY, installedBytes = 42_000_000L)

        val err12Offline = AsrDegradationPolicy.classify("ASR_ERR_12", isNetworkAvailable = false, capability = noPack)
        assertNotNull(err12Offline)
        assertEquals(AsrDegradationKind.OFFLINE_PACK_MISSING_NO_NETWORK, err12Offline!!.kind)
        assertFalse(err12Offline.canFallbackToOnlineRecognizer)
        assertTrue("无网络" in err12Offline.userMessage && "离线语音包" in err12Offline.userMessage)

        val err12Online = AsrDegradationPolicy.classify("ASR_ERR_12", isNetworkAvailable = true, capability = noPack)
        assertNotNull(err12Online)
        assertEquals(AsrDegradationKind.OFFLINE_PACK_MISSING_ONLINE_AVAILABLE, err12Online!!.kind)
        assertTrue(err12Online.canFallbackToOnlineRecognizer)
        assertTrue("可联网" in err12Online.userMessage && "按需下载" in err12Online.userMessage)

        val err2NoPack = AsrDegradationPolicy.classify("ASR_ERR_2", isNetworkAvailable = false, capability = noPack)
        assertEquals(AsrDegradationKind.OFFLINE_PACK_MISSING_NO_NETWORK, err2NoPack!!.kind)

        val err2WithSherpa = AsrDegradationPolicy.classify("ASR_ERR_2", isNetworkAvailable = false, capability = withSherpa)
        assertEquals(AsrDegradationKind.NETWORK_ERROR_WITH_OFFLINE_PACK, err2WithSherpa!!.kind)
        assertTrue("离线语音" in err2WithSherpa.userMessage)
    }

    @Test
    fun `pause timeouts tolerate 2s daily and 2_5s-3s care pauses while dialect reranker and 0_82x review stay intact`() {
        assertTrue(CascadeAsrConfig.COMPLETE_SILENCE_MS >= 2_000L)
        assertTrue(CascadeAsrConfig.ELDER_POSSIBLY_COMPLETE_SILENCE_MS >= 2_500L)
        assertTrue(CascadeAsrConfig.ELDER_COMPLETE_SILENCE_MS >= 3_000L)

        val reranker = DialectCandidateReranker(listOf("协和医院")) { text ->
            when (text) {
                "协和医院" -> "xie he yi yuan"
                "去协和医院" -> "qu xie he yi yuan"
                "去鞋盒医院" -> "qu xie he yi yuan"
                else -> text
            }
        }
        val selected = reranker.select(listOf("去鞋盒医院", "去协和医院"), floatArrayOf(0.85f, 0.80f))
        assertEquals("去协和医院", selected.text)
        assertTrue(selected.requiresConfirmation)
        assertTrue(ElderCareConfirmation.requiresRecognitionReview(selected))

        val saved = PersonaConfigurationSnapshot(PersonaConfiguration(PersonaPreference.DEFAULT), LanguageMode.AUTO)
        val effectiveCare = MarsExperienceMode.ELDER_CARE.configuration(saved)
        assertEquals(0.82f, effectiveCare.persona.voice.speechRate, 0.001f)
        assertEquals(saved.persona.voice.speechRate, MarsExperienceMode.STANDARD.configuration(saved).persona.voice.speechRate, 0.001f)
    }

    @Test
    fun `low-confidence speech never blindly dispatches Mode 1 device control and emits PII-free telemetry`() {
        val diag = mutableListOf<Pair<String, String>>()
        MarsDiagLog.sinkForTesting = { tag, line -> diag += tag to line }

        val dispatched = mutableListOf<String>()
        val spoken = mutableListOf<String>()
        val asr = FakeNetworkAwareAsr(networkAvailable = false)
        val tts = FakeRecordingTts(spoken)
        val bus = EmergencyStopBus()
        val firstHop = Mode1FastBrainFirstHopCoordinator(
            FastBrainPrimitiveRouter(routeCatalog(), RecordingExecutor(), emergencyStopBus = bus),
            emergencyStopBus = bus,
        )
        val root = MarsRootOrchestrator(
            firstHop,
            semanticRouter = { _, _ -> error("should route via first-hop Mode 1") },
            checkReadiness = { _, _ -> null },
            emergencyStopBus = bus,
            intentClarifier = IntentClarifier(),
        )
        val plugin = CascadeVoicePlugin(
            firstHopCoordinator = firstHop,
            asrBridge = asr,
            ttsBridge = tts,
            prepareDeviceTask = { req, _ -> { dispatched += req.effectiveGoal } },
            scheduleRetry = { _, _ -> },
            postTtsCooldownMs = 0L,
            chatSessionId = { "s1" },
            rootOrchestrator = root,
        )
        val events = mutableListOf<VoiceSessionEvent>()
        assertTrue(plugin.connect(VoiceEngineEndpointConfig(plugin.engineKind), events::add))

        // Low confidence (0.42 < 0.60) device command containing fictional PII must NOT dispatch Mode 1.
        asr.deliverFinal(CascadeRecognition("打开美团给测试甲13800000000买东西", confidence = 0.42f))
        assertTrue(dispatched.isEmpty(), "Low-confidence ASR must not blindly launch Mode 1")
        assertTrue(spoken.any { "再说一遍" in it || "没听清" in it })
        assertTrue(diag.any { it.first == "VoiceSession" && "event=LOW_CONFIDENCE_GUARD" in it.second })

        // High confidence (0.91 >= 0.60) unambiguous Mode 1 device command dispatches normally.
        asr.deliverFinal(CascadeRecognition("打开美团买冰美式", confidence = 0.91f))
        assertEquals(listOf("打开美团买冰美式"), dispatched)

        // Offline error 12 produces clear offline+no-network guidance and PII-free telemetry.
        asr.deliverError("ASR_ERR_12")
        val err = events.filterIsInstance<VoiceSessionEvent.SessionError>().single()
        assertEquals("ASR_ERR_12", err.errorCode)
        assertTrue("未检测到离线语音包且当前无网络" in err.message)
        assertTrue(diag.any {
            it.first == "VoiceSession" &&
                "code=ASR_ERR_12" in it.second &&
                "kind=OFFLINE_PACK_MISSING_NO_NETWORK" in it.second &&
                "network=false" in it.second &&
                "firstNotice=true" in it.second
        })
        for ((_, line) in diag) {
            assertFalse("13800000000" in line, "PII leaked in voice telemetry: $line")
            assertFalse("测试甲" in line, "PII leaked in voice telemetry: $line")
        }
        plugin.disconnect("done")
    }

    @Test
    fun `partial text extraction and empty final fallback rescue spoken words across GoogleTTS quirks`() {
        assertEquals("打开美团买水", AsrCandidateSelector.extractPartialText(listOf("打开美团"), listOf("买水")))
        assertEquals("打开美团买水", AsrCandidateSelector.extractPartialText(listOf("打开美团"), listOf("打开美团买水")))
        assertEquals("open map", AsrCandidateSelector.extractPartialText(listOf("open"), listOf("map")))
        assertEquals("测试语音", AsrCandidateSelector.extractPartialText(emptyList(), listOf("测试语音")))
        assertEquals(null, AsrCandidateSelector.extractPartialText(listOf("   ", "。。。"), emptyList()))

        val primaryOk = CascadeRecognition("正常定稿", 0.92f)
        val (kept, usedPrimaryFallback) = AsrCandidateSelector.resolveFinalWithPartialFallback(
            primary = primaryOk,
            unstableCandidates = listOf("其他"),
            lastPartial = "临时草稿",
            elderCare = false,
        )
        assertEquals(primaryOk, kept)
        assertFalse(usedPrimaryFallback)

        val (rescuedStd, usedStdFallback) = AsrCandidateSelector.resolveFinalWithPartialFallback(
            primary = CascadeRecognition("", null),
            unstableCandidates = emptyList(),
            lastPartial = "帮我打开美团买一瓶水",
            elderCare = false,
        )
        assertTrue(usedStdFallback)
        assertEquals("帮我打开美团买一瓶水", rescuedStd.text)
        assertFalse(rescuedStd.requiresConfirmation)

        val (rescuedCare, usedCareFallback) = AsrCandidateSelector.resolveFinalWithPartialFallback(
            primary = CascadeRecognition("", null),
            unstableCandidates = listOf("去协和医院"),
            lastPartial = "去鞋盒",
            elderCare = true,
        )
        assertTrue(usedCareFallback)
        assertEquals("去协和医院", rescuedCare.text)
        assertTrue(rescuedCare.requiresConfirmation)

        val diag = mutableListOf<Pair<String, String>>()
        MarsDiagLog.sinkForTesting = { tag, line -> diag += tag to line }
        MarsDiagLog.asrCallback("RESULTS", candidateCount = 0, resultLen = 10, partialLen = 10, usedFallback = true)
        assertTrue(diag.any { it.first == "VoiceSession" && "event=ASR_RESULTS candidates=0 resultLen=10 partialLen=10 usedFallback=true" in it.second })
    }

    @Test
    fun `online ASR_ERR_12 transient SODA fallback retries boundedly before degrading`() {
        val scheduled = ArrayDeque<() -> Unit>()
        val spoken = mutableListOf<String>()
        val asr = FakeNetworkAwareAsr(networkAvailable = true)
        val tts = FakeRecordingTts(spoken)
        val bus = EmergencyStopBus()
        val firstHop = Mode1FastBrainFirstHopCoordinator(
            FastBrainPrimitiveRouter(routeCatalog(), RecordingExecutor(), emergencyStopBus = bus),
            emergencyStopBus = bus,
        )
        val plugin = CascadeVoicePlugin(
            firstHopCoordinator = firstHop,
            asrBridge = asr,
            ttsBridge = tts,
            scheduleRetry = { _, block -> scheduled.addLast(block) },
            postTtsCooldownMs = 0L,
            chatSessionId = { "s1" },
        )
        val events = mutableListOf<VoiceSessionEvent>()
        assertTrue(plugin.connect(VoiceEngineEndpointConfig(plugin.engineKind), events::add))

        // First two online ASR_ERR_12 blips retry without killing the session.
        asr.deliverError("ASR_ERR_12")
        assertTrue(events.filterIsInstance<VoiceSessionEvent.SessionError>().isEmpty())
        assertEquals(1, scheduled.size)
        scheduled.removeFirst().invoke()

        asr.deliverError("ASR_ERR_12")
        assertTrue(events.filterIsInstance<VoiceSessionEvent.SessionError>().isEmpty())
        assertEquals(1, scheduled.size)
        scheduled.removeFirst().invoke()

        // Third consecutive ASR_ERR_12 exhausts retries and emits actionable online-available notice.
        asr.deliverError("ASR_ERR_12")
        val err = events.filterIsInstance<VoiceSessionEvent.SessionError>().single()
        assertEquals("ASR_ERR_12", err.errorCode)
        assertTrue("可联网" in err.message)
        plugin.disconnect("done")
    }

    private class FakeNetworkAwareAsr(
        private val networkAvailable: Boolean?,
        private val capability: OfflineVoiceCapabilitySnapshot = OfflineVoiceCapabilitySnapshot("zh-CN", false),
    ) : CascadeAsrBridge {
        private var onFinalCb: ((CascadeRecognition) -> Unit)? = null
        private var onErrorCb: ((String) -> Unit)? = null

        override fun startListening(
            canListen: () -> Boolean,
            onPartial: (String) -> Unit,
            onFinal: (String) -> Unit,
            onError: (String) -> Unit,
        ): Boolean {
            onFinalCb = { onFinal(it.text) }
            onErrorCb = onError
            return true
        }

        override fun startListeningWithResult(
            canListen: () -> Boolean,
            onPartial: (String) -> Unit,
            onFinal: (CascadeRecognition) -> Unit,
            onError: (String) -> Unit,
            onSpeechStarted: () -> Unit,
        ): Boolean {
            onFinalCb = onFinal
            onErrorCb = onError
            return true
        }

        override fun stopListening() = Unit
        override fun isNetworkAvailable(): Boolean? = networkAvailable
        override fun offlineCapability(locale: Locale): OfflineVoiceCapabilitySnapshot = capability

        fun deliverFinal(recognition: CascadeRecognition) = onFinalCb!!.invoke(recognition)
        fun deliverError(code: String) = onErrorCb!!.invoke(code)
    }

    private class FakeRecordingTts(private val spoken: MutableList<String>) : CascadeTtsBridge {
        override fun speak(text: String, canSpeak: () -> Boolean, onDone: () -> Unit) {
            spoken += text
            onDone()
        }

        override fun stopImmediately() = Unit
        override fun shutdown() = Unit
    }
}
