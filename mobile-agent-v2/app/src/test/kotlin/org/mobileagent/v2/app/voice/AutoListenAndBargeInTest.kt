package org.mobileagent.v2.app.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.Mode1InterventionDecision
import org.mobileagent.v2.app.Mode1InterventionPrompt
import org.mobileagent.v2.app.Mode1InterventionRequest
import org.mobileagent.v2.app.agent.DefaultScreenDecisionAdvisor
import org.mobileagent.v2.app.agent.ScreenDecisionInteraction
import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
import org.mobileagent.v2.app.agent.contracts.NoOpWorldModelHook
import org.mobileagent.v2.app.agent.contracts.ScreenDecisionProposal
import org.mobileagent.v2.app.agent.contracts.ScreenOption
import org.mobileagent.v2.app.agent.contracts.WorldModelHook
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.orchestration.IntentClarifier
import org.mobileagent.v2.app.orchestration.MarsRootOrchestrator
import org.mobileagent.v2.app.orchestration.MarsRootOrchestratorTest.RecordingExecutor
import org.mobileagent.v2.app.orchestration.routeCatalog
import org.mobileagent.v2.app.voice.plugins.CascadeAsrBridge
import org.mobileagent.v2.app.voice.plugins.CascadeTtsBridge
import org.mobileagent.v2.app.voice.plugins.CascadeVoicePlugin
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.voice.VoiceEngineEndpointConfig
import org.mobileagent.v2.spi.voice.VoiceSessionEvent

class AutoListenAndBargeInTest {
    @Test
    fun mode1ScreenDecisionSpeaksAcceptsTheChoiceAndRecordsTheObservedTransition() {
        val fixture = Fixture(connect = false)
        val records = mutableListOf<CasDecisionTriple>()
        val world = object : WorldModelHook by NoOpWorldModelHook {
            override fun recordDecision(triple: CasDecisionTriple) {
                records += triple
            }
        }
        val interaction = ScreenDecisionInteraction(DefaultScreenDecisionAdvisor(), world) { 321L }
        val screen = screenCapture()
        val pending = requireNotNull(interaction.prepare(screenClarification(), screen) { emptyList() })
        val prompt = Mode1InterventionPrompt(pending.request, sandbox = false)
        var finished = 0
        assertTrue(fixture.plugin.speakScreenDecisionProposal(pending.proposal, onStandaloneFinished = { finished++ }) {
            pending.voiceAnswer(it)?.let(prompt.decision::complete)
        })
        assertEquals(listOf("省电还是高性能？"), fixture.tts.spoken)
        assertFalse(fixture.asr.listening)
        assertEquals(0, fixture.asr.starts)
        assertNull(pending.voiceAnswer("可以"))
        assertTrue(records.isEmpty())

        fixture.tts.finish()
        assertTrue(fixture.asr.listening)
        fixture.asr.final("我选第二项。")
        assertEquals(Mode1InterventionDecision.ClarificationAnswer("高性能"), prompt.decision.join())
        val nextScreen = screen.copy(surface = screen.surface.copy(surfaceFingerprint = "changed"))
        requireNotNull(pending.accepted(prompt.decision.join()))(nextScreen)

        fixture.advanceBy(30_000)
        assertEquals(listOf(CasDecisionTriple("original", "高性能", "changed", 321L)), records)
        assertEquals(1, finished)
        assertEquals(1, fixture.asr.starts)
        assertFalse(fixture.asr.listening)
    }

    @Test
    fun standaloneScreenDecisionReleasesTheMicAfterOneSilentFollowUp() {
        val fixture = Fixture(connect = false)
        var finished = 0
        assertTrue(fixture.plugin.speakScreenDecisionProposal(screenProposal("选第几项？"), onStandaloneFinished = { finished++ }) {
            error("No answer expected")
        })
        fixture.tts.finish()
        fixture.advanceBy(6_000)
        fixture.tts.finish()
        fixture.advanceBy(6_000)
        fixture.advanceBy(30_000)

        assertEquals(listOf("选第几项？", "没听清，你想选哪个？"), fixture.tts.spoken)
        assertEquals(2, fixture.asr.starts)
        assertFalse(fixture.asr.listening)
        assertEquals(1, finished)
    }

    @Test
    fun dismissingTheStandaloneScreenDecisionIgnoresALateRecognition() {
        val fixture = Fixture(connect = false)
        val answers = mutableListOf<String>()
        var finished = 0
        assertTrue(fixture.plugin.speakScreenDecisionProposal(screenProposal("选第几项？"), onStandaloneFinished = { finished++ }) {
            answers += it
        })
        fixture.tts.finish()
        val lateAnswer = fixture.asr.final
        fixture.plugin.disconnect("screen_decision_cancelled")
        lateAnswer("第二项")
        fixture.advanceBy(30_000)

        assertTrue(answers.isEmpty())
        assertFalse(fixture.asr.listening)
        assertEquals(1, finished)
    }

    @Test
    fun aCompletedIntentQuestionOpensTheWindowAndAcceptsSpeechStartedBeforeTheDeadline() {
        val fixture = Fixture()
        fixture.askIntentQuestion()
        assertFalse(fixture.asr.listening)
        assertEquals(1, fixture.asr.starts)
        fixture.advanceBy(6_000)
        assertEquals(listOf("打车还是地铁？"), fixture.tts.spoken)

        fixture.tts.finish()
        assertTrue(fixture.asr.listening)
        assertEquals(2, fixture.asr.starts)
        fixture.advanceBy(5_999)
        fixture.asr.partial("打车")
        fixture.advanceBy(1)
        assertTrue(fixture.asr.listening)
        fixture.asr.final("打车")
        assertEquals("好，打车去公司", fixture.tts.spoken.last())
        fixture.tts.finish()
        assertEquals(listOf("打车去公司"), fixture.dispatched)
    }

    @Test
    fun earlyRecognizerSilenceWaitsForTheDeadlineAndOnlyOneFollowUpIsSpoken() {
        val fixture = Fixture()
        fixture.askIntentQuestion()
        fixture.tts.finish()
        fixture.advanceBy(2_000)
        fixture.asr.fail("ASR_ERR_6")
        fixture.advanceBy(3_999)
        assertTrue(fixture.asr.listening)
        assertEquals(1, fixture.tts.spoken.size)

        val expiredFinal = fixture.asr.final
        fixture.advanceBy(1)
        assertFalse(fixture.asr.listening)
        assertEquals(2, fixture.tts.spoken.size)
        assertTrue(fixture.tts.spoken.last().startsWith("没听清"))
        assertTrue(fixture.tts.spoken.last().length <= 15)
        expiredFinal("打车")
        assertTrue(fixture.dispatched.isEmpty())

        fixture.tts.finish()
        fixture.advanceBy(6_000)
        assertEquals("请用一句话重说完整需求。", fixture.tts.spoken.last())
        fixture.tts.finish()
        fixture.asr.fail("ASR_ERR_7")
        fixture.advanceBy(30_000)
        assertEquals(3, fixture.tts.spoken.size)
        assertFalse(fixture.root.isAwaitingClarification("chat"))
        assertTrue(fixture.events.none { it is VoiceSessionEvent.SessionError })
    }

    @Test
    fun aShortScreenProposalOpensTheWindowAndReturnsTheAnswerToItsCaller() {
        val fixture = Fixture()
        val answers = mutableListOf<String>()
        val question = "请问您现在希望选择屏幕上的第一个还是第二个选项呢？"
        assertEquals(25, question.length)
        assertTrue(fixture.plugin.speakScreenDecisionProposal(screenProposal(question)) { answers += it })
        assertFalse(fixture.asr.listening)

        fixture.tts.finish()
        assertTrue(fixture.asr.listening)
        fixture.asr.final("第二个")
        fixture.advanceBy(6_000)
        assertEquals(listOf("第二个"), answers)
        assertEquals(listOf(question), fixture.tts.spoken)
        assertTrue(fixture.dispatched.isEmpty())
    }

    @Test
    fun aScreenProposalGetsOnlyOneFollowUpWhenBothWindowsAreSilent() {
        val fixture = Fixture()
        val question = "选第一项还是第二项？"
        assertTrue(fixture.plugin.speakScreenDecisionProposal(screenProposal(question)) { error("No answer expected") })
        fixture.tts.finish()
        fixture.advanceBy(6_000)
        assertFalse(fixture.asr.listening)
        fixture.tts.finish()
        fixture.advanceBy(30_000)
        assertEquals(listOf(question, "没听清，你想选哪个？"), fixture.tts.spoken)
        assertEquals(0, fixture.scheduledCount)
    }

    @Test
    fun anOverlongScreenProposalDoesNotScheduleAutomaticCapture() {
        val fixture = Fixture()
        assertTrue(fixture.plugin.speakScreenDecisionProposal(screenProposal("选".repeat(25) + "？")) {})
        fixture.tts.finish()
        fixture.advanceBy(6_000)
        assertEquals(listOf("你在屏幕上点一下吧"), fixture.tts.spoken)
        assertEquals(0, fixture.scheduledCount)
    }

    @ParameterizedTest
    @ValueSource(strings = ["interrupt", "playback error", "mute"])
    fun onlyNormalUncancelledPlaybackCanOpenTheWindow(cancellation: String) {
        val fixture = Fixture()
        fixture.askIntentQuestion()
        when (cancellation) {
            "interrupt" -> {
                assertTrue(fixture.plugin.interrupt())
                fixture.tts.finish()
            }
            "playback error" -> fixture.tts.finish(completed = false)
            "mute" -> {
                fixture.plugin.setMicrophoneMuted(true)
                fixture.tts.finish()
                assertFalse(fixture.asr.listening)
            }
        }
        fixture.advanceBy(6_000)
        assertEquals(listOf("打车还是地铁？"), fixture.tts.spoken)
        assertEquals(0, fixture.scheduledCount)
    }

    private fun screenProposal(question: String) = ScreenDecisionProposal(
        screenSummary = "两个选项",
        options = listOf(ScreenOption(1, "开始", "first"), ScreenOption(2, "返回", "second")),
        recommendedIndex = null,
        spokenQuestion = question,
    )

    private fun screenClarification() = Mode1InterventionRequest.Clarification(
        step = 2, targetPackage = "org.example.settings",
        question = "您更喜欢哪种模式？", options = listOf("省电", "高性能"), budgetSummary = "",
    )

    private fun screenCapture() = Mode1Capture(
        surface = ObservedSurface(
            captureId = "capture", monotonicNanos = 1L, mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "org.example.settings", viewportWidthPx = 100, viewportHeightPx = 100,
            isSecureFlagSuspected = false, surfaceFingerprint = "original",
            nodes = listOf(
                PrunedNode("first", "省电", bounds = RectPx(0, 0, 40, 20), clickable = true, semanticRole = "button"),
                PrunedNode("second", "高性能", bounds = RectPx(0, 20, 40, 40), clickable = true, semanticRole = "button"),
                PrunedNode("third", "无关按钮", bounds = RectPx(0, 40, 40, 60), clickable = true, semanticRole = "button"),
            ),
        ),
        rawTextBytes = "省电 高性能 无关按钮".toByteArray(),
    )

    private class Fixture(connect: Boolean = true) {
        val asr = FakeAsr()
        val tts = FakeTts()
        val dispatched = mutableListOf<String>()
        val events = mutableListOf<VoiceSessionEvent>()
        private val bus = EmergencyStopBus()
        private val firstHop = Mode1FastBrainFirstHopCoordinator(
            FastBrainPrimitiveRouter(routeCatalog(), RecordingExecutor(), emergencyStopBus = bus),
            emergencyStopBus = bus,
        )
        val root = MarsRootOrchestrator(
            firstHop, semanticRouter = { _, _ -> error("Expected local clarification") },
            checkReadiness = { _, _ -> null },
            emergencyStopBus = bus,
            intentClarifier = IntentClarifier(),
        )
        private var now = 0L
        private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val scheduledCount: Int get() = scheduled.size
        val plugin = CascadeVoicePlugin(
            firstHop, asr, tts,
            prepareDeviceTask = { request, _ -> { dispatched += request.effectiveGoal } },
            scheduleRetry = { delay, work -> scheduled += now + delay to work },
            nowEpochMs = { now },
            postTtsCooldownMs = 0,
            chatSessionId = { "chat" },
            rootOrchestrator = root,
        )

        init {
            if (connect) assertTrue(plugin.connect(VoiceEngineEndpointConfig(plugin.engineKind), events::add))
        }

        fun askIntentQuestion() = asr.final("帮我去公司")

        fun advanceBy(ms: Long) {
            val end = now + ms
            while (true) {
                val next = scheduled.minByOrNull { it.first }?.takeIf { it.first <= end } ?: break
                scheduled.remove(next)
                now = next.first
                next.second()
            }
            now = end
        }
    }

    private class FakeAsr : CascadeAsrBridge {
        var starts = 0
        var listening = false
        lateinit var partial: (String) -> Unit
        lateinit var final: (String) -> Unit
        private lateinit var error: (String) -> Unit

        override fun startListening(
            canListen: () -> Boolean,
            onPartial: (String) -> Unit,
            onFinal: (String) -> Unit,
            onError: (String) -> Unit,
        ): Boolean {
            assertTrue(canListen())
            starts++
            listening = true
            partial = onPartial
            final = onFinal
            error = onError
            return true
        }

        fun fail(code: String) {
            listening = false
            error(code)
        }

        override fun stopListening() {
            listening = false
        }
    }

    private class FakeTts : CascadeTtsBridge {
        val spoken = mutableListOf<String>()
        private lateinit var finished: (Boolean) -> Unit

        override fun speak(text: String, canSpeak: () -> Boolean, onDone: () -> Unit) =
            speakWithCompletion(text, canSpeak) { onDone() }

        override fun speakWithCompletion(text: String, canSpeak: () -> Boolean, onFinished: (Boolean) -> Unit) {
            assertTrue(canSpeak())
            spoken += text
            finished = onFinished
        }

        fun finish(completed: Boolean = true) = finished(completed)
        override fun stopImmediately() = Unit
        override fun shutdown() = Unit
    }
}
