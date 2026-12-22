package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.voice.VoicePromptPolicy
import org.mobileagent.v2.app.voice.plugins.CascadeAsrBridge
import org.mobileagent.v2.app.voice.plugins.CascadeRecognition
import org.mobileagent.v2.app.voice.plugins.SherpaOnnxAsrEngine

class ChatReadAloudTest {
    @Test
    fun spokenTextFiltersTechnicalDetailsAndLeavesTheDisplayItemAvailable() {
        val fixture = Fixture()
        val original = "请求失败，HTTP 503，详情 https://example.net/error"
        val message = ChatMessage("a", "chat", ChatRole.ASSISTANT, ChatMessageKind.TEXT, original, null, 0)
        val item = checkNotNull(ChatReadAloud.itemFor(message))
        assertEquals(original, item.text)
        fixture.controller.toggle(item)
        assertEquals("这步卡住了，你看下屏幕", fixture.requests.single().text)
        assertEquals(item, fixture.controller.playing)
        fixture.requests.single().done()

        val list = message.copy(content = "1. 第一条\n2. 第二条\n3. 第三条")
        val listItem = checkNotNull(ChatReadAloud.itemFor(list))
        assertEquals(list.content, listItem.text)
        fixture.controller.toggle(listItem)
        val spokenList = fixture.requests.last().text
        assertEquals("第一条。第二条。第三条。", spokenList)
        fixture.requests.last().done()
    }

    @Test
    fun assistantRepliesAndCallSummariesUseTheCopySanitizer() {
        val reply = ChatMessage(
            "a", "chat", ChatRole.ASSISTANT, ChatMessageKind.TEXT,
            "[09:14] 正文，约 14:25 见。\nMika Tokens：~↑2.8k ↓145 · 09:14", null, 0,
        )
        assertEquals("正文，约 14:25 见。", ChatReadAloud.itemFor(reply)?.text)
        val summary = reply.copy(kind = ChatMessageKind.VOICE_CALL_SUMMARY, content = "语音 00:07\r\n通话正文\r\n↑820 ↓145 · 21:00")
        assertEquals("通话正文", ChatReadAloud.itemFor(summary)?.text)
        assertEquals(ChatReadAloud.itemFor(reply), ChatReadAloud.itemFor(reply.copy(kind = ChatMessageKind.VOICE_TRANSCRIPT)))
        assertNull(ChatReadAloud.itemFor(reply.copy(isStreaming = true)))
        assertNull(ChatReadAloud.itemFor(reply.copy(role = ChatRole.USER)))
        assertNull(ChatReadAloud.itemFor(summary.copy(content = "语音 00:07\n↑820 ↓145 · 21:00")))
    }

    @Test
    fun replacingStoppingAndRestartingABubbleInvalidateOldCallbacks() {
        val fixture = Fixture()
        val first = ChatReadAloud.Item("chat", "a", "第一条")
        val second = ChatReadAloud.Item("chat", "b", "第二条")
        fixture.controller.toggle(first)
        fixture.controller.toggle(second)
        assertEquals(1, fixture.stops)
        assertFalse(fixture.requests[0].allowed())
        fixture.requests[0].done()
        assertEquals(second, fixture.controller.playing)
        fixture.controller.toggle(second)
        assertNull(fixture.controller.playing)
        assertEquals(2, fixture.stops)
        fixture.controller.toggle(second)
        fixture.requests[1].done()
        assertEquals(second, fixture.controller.playing)
        fixture.requests[2].done()
        assertNull(fixture.controller.playing)
        assertEquals(listOf(first, null, second, null, second, null), fixture.states)
    }

    @Test
    fun activeVoicePreventsStartingAndCanInvalidateAlreadyQueuedPlayback() {
        val fixture = Fixture()
        val item = ChatReadAloud.Item("chat", "a", "正文")
        fixture.voiceActive = true
        fixture.controller.toggle(item)
        assertTrue(fixture.requests.isEmpty())
        assertNull(fixture.controller.playing)

        fixture.voiceActive = false
        fixture.controller.toggle(item)
        assertTrue(fixture.requests.single().allowed())
        fixture.voiceActive = true
        assertFalse(fixture.requests.single().allowed())
        fixture.controller.stop()
        assertEquals(1, fixture.stops)
        assertNull(fixture.controller.playing)
    }

    @Test
    fun dropsTheSpokenWakeWordAndSimilarEchoThroughTheFourHundredMillisecondTail() {
        val fixture = Fixture()
        val item = ChatReadAloud.Item("chat", "a", "你好，Mars今天帮你整理了资料。")
        fixture.controller.toggle(item)
        val speech = fixture.requests.single()
        val recognition = fixture.recognitions.single()
        speech.rangeStarted(4)
        recognition.partial("Ｍａｒｓ。")
        recognition.partial("你好，Mars今天帮你整理了材料。")
        assertEquals(item, fixture.controller.playing)
        assertEquals(0, fixture.stops)

        speech.done()
        fixture.advanceBy(399)
        assertTrue(recognition.allowed())
        recognition.partial("Mars")
        assertFalse(fixture.controller.dictating)
        fixture.advanceBy(1)
        assertFalse(recognition.allowed())
        assertEquals(1, fixture.asrStops)
        assertTrue(fixture.drafts.isEmpty())
    }

    @Test
    fun aUserWakeWordStopsPlaybackImmediatelyAndStartsDictationForThatChat() {
        val fixture = Fixture()
        val item = ChatReadAloud.Item("chat", "a", "这些是今天的消息。")
        fixture.controller.toggle(item)
        val keywordRound = fixture.recognitions.single()
        keywordRound.partial("Marseille")
        assertEquals(item, fixture.controller.playing)

        keywordRound.partial("Mars")
        assertEquals(1, fixture.stops)
        assertNull(fixture.controller.playing)
        assertTrue(fixture.controller.dictating)
        assertFalse(keywordRound.allowed())
        assertEquals(2, fixture.recognitions.size)
        fixture.requests.single().done()
        keywordRound.final("旧的识别结果")
        assertTrue(fixture.controller.dictating)

        fixture.recognitions.last().final("把这个记下来")
        assertEquals(listOf("chat" to "把这个记下来"), fixture.drafts)
        assertFalse(fixture.controller.dictating)
    }

    @ParameterizedTest
    @ValueSource(strings = ["停一下", "别念了", "停止"])
    fun stopCommandsSwitchToDictation(command: String) {
        val fixture = Fixture()
        fixture.controller.toggle(ChatReadAloud.Item("chat", "a", "这是一条新消息。"))
        fixture.recognitions.single().final(command)
        assertEquals(1, fixture.stops)
        assertTrue(fixture.controller.dictating)
    }

    @Test
    fun usesTheCurrentSentenceAsTheEchoReference() {
        val fixture = Fixture()
        val text = "我是 Mars。接下来介绍你的日程。"
        fixture.controller.toggle(ChatReadAloud.Item("chat", "a", text))
        val speech = fixture.requests.single()
        val keywordRound = fixture.recognitions.single()
        speech.rangeStarted(0)
        speech.rangeStarted(text.indexOf('接'))
        fixture.advanceBy(399)
        keywordRound.partial("Mars")
        assertFalse(fixture.controller.dictating)
        fixture.advanceBy(1)
        keywordRound.partial("Mars")
        assertTrue(fixture.controller.dictating)
    }

    @Test
    fun manualStopImmediatelyAfterStatusHintWritesNothingToDraft() {
        val fixture = Fixture()
        assertTrue(fixture.controller.toggleDictation("chat"))
        assertTrue(fixture.controller.dictating)
        val recognition = fixture.recognitions.single()
        recognition.statusHint(SherpaOnnxAsrEngine.LOCAL_RECOGNIZING_STATUS_HINT)
        assertEquals(SherpaOnnxAsrEngine.LOCAL_RECOGNIZING_STATUS_HINT, fixture.controller.dictationStatusHint)

        // Manual stop before any real speech transcript arrives must NOT commit the status hint.
        assertFalse(fixture.controller.toggleDictation("chat"))
        assertFalse(fixture.controller.dictating)
        assertNull(fixture.controller.dictationStatusHint)
        assertTrue(fixture.drafts.isEmpty())
    }

    @Test
    fun manualStopAndTimeoutCommitOnlyRealPartialTranscriptWhileNaturalFinalNeverDuplicates() {
        val fixture = Fixture()
        assertTrue(fixture.controller.toggleDictation("chat"))
        val r1 = fixture.recognitions.single()
        r1.statusHint(SherpaOnnxAsrEngine.LOCAL_RECOGNIZING_STATUS_HINT)
        r1.partial("帮我查天气")
        assertNull(fixture.controller.dictationStatusHint)
        assertFalse(fixture.controller.toggleDictation("chat"))
        assertEquals(listOf("chat" to "帮我查天气"), fixture.drafts)

        // Natural end-of-utterance commits final text once.
        assertTrue(fixture.controller.toggleDictation("chat"))
        val r2 = fixture.recognitions.last()
        r2.partial("明天带伞")
        r2.final("明天带伞吗")
        assertFalse(fixture.controller.dictating)
        assertEquals(listOf("chat" to "帮我查天气", "chat" to "明天带伞吗"), fixture.drafts)

        // Timeout with only status hint writes nothing; with real partial commits partial.
        assertTrue(fixture.controller.toggleDictation("chat"))
        fixture.recognitions.last().statusHint(SherpaOnnxAsrEngine.LOCAL_RECOGNIZING_STATUS_HINT)
        fixture.advanceBy(10_000L)
        assertFalse(fixture.controller.dictating)
        assertEquals(2, fixture.drafts.size)

        assertTrue(fixture.controller.toggleDictation("chat"))
        fixture.recognitions.last().partial("打开设置")
        fixture.advanceBy(10_000L)
        assertFalse(fixture.controller.dictating)
        assertEquals("打开设置", fixture.drafts.last().second)
    }

    @Test
    fun directDictationRespectsVoiceActiveGuard() {
        val fixture = Fixture()
        fixture.voiceActive = true
        assertFalse(fixture.controller.toggleDictation("chat"))
        assertFalse(fixture.controller.dictating)
        assertTrue(fixture.recognitions.isEmpty())
    }

    @Test
    fun directDictationWaitsForPlaybackTailThenUsesTheDedicatedRecognizer() {
        val fixture = Fixture()
        fixture.controller.toggle(ChatReadAloud.Item("chat", "a", "正在朗读的内容。"))
        val playbackRecognition = fixture.recognitions.single()
        assertFalse(playbackRecognition.direct)

        assertTrue(fixture.controller.toggleDictation("chat"))
        assertEquals(1, fixture.stops)
        assertFalse(playbackRecognition.allowed())
        fixture.advanceBy(399L)
        assertEquals(1, fixture.recognitions.size)
        fixture.advanceBy(1L)
        assertTrue(fixture.recognitions.last().direct)
        fixture.recognitions.last().final("口述内容")
        assertEquals(listOf("chat" to "口述内容"), fixture.drafts)
    }

    @Test
    fun losingTheSessionDuringEchoGuardDiscardsThePendingStart() {
        val fixture = Fixture()
        fixture.controller.toggle(ChatReadAloud.Item("chat", "a", "正在朗读的内容。"))
        assertTrue(fixture.controller.toggleDictation("chat"))
        fixture.activeSession = "another-chat"
        fixture.advanceBy(400L)
        assertFalse(fixture.controller.dictating)
        assertEquals(1, fixture.recognitions.size)
        assertTrue(fixture.drafts.isEmpty())
    }

    @Test
    fun cancellationDiscardsPartialsAndLateFinals() {
        val fixture = Fixture()
        assertTrue(fixture.controller.toggleDictation("chat"))
        val recognition = fixture.recognitions.single()
        recognition.partial("尚未确认的内容")
        fixture.controller.stop()
        recognition.final("迟到的结果")
        fixture.advanceBy(10_000L)
        assertTrue(fixture.drafts.isEmpty())
    }

    @Test
    fun unavailableLocalRecognizerReportsTheErrorWithoutStartingThePlaybackRecognizer() {
        val fixture = Fixture()
        assertTrue(fixture.controller.toggleDictation("chat"))
        val recognition = fixture.recognitions.single()
        recognition.error("ASR_LOCAL_UNAVAILABLE")
        assertTrue(recognition.direct)
        assertFalse(fixture.controller.dictating)
        assertEquals(listOf("ASR_LOCAL_UNAVAILABLE"), fixture.errors)
        assertEquals(1, fixture.recognitions.size)
        assertTrue(fixture.drafts.isEmpty())
    }

    @Test
    fun longTableReplyRunsSummaryOffTheClickPathAndSpeaksSanitizedSummary() {
        val fixture = Fixture()
        fixture.deferSummary = true
        val requests = mutableListOf<SpeechSummaryRequest>()
        fixture.summaryGenerator = SpeechSummaryGenerator(SpeechSummaryClient { request, _ ->
            requests += request
            "**结论**：\n- 第一点\n- 第二点"
        })
        val body = "## 方案对比\n| 方案 | 说明 |\n| --- | --- |\n| A | 稳妥 |\n| B | 快速 |"
        val item = ChatReadAloud.Item("chat", "long-table", body)

        fixture.controller.toggle(item)
        assertEquals(item, fixture.controller.playing)
        assertTrue(fixture.requests.isEmpty(), "Click must return before the background summary completes")
        fixture.runSummaryTasks()
        assertTrue(fixture.requests.isEmpty(), "Summary delivery still waits for the main dispatcher")
        fixture.runMainTasks()

        val request = requests.single()
        assertEquals(ReasoningEffort.NONE, request.reasoningEffort)
        assertEquals(200, request.maxTokens)
        assertEquals(5_000L, request.timeoutMs)
        assertTrue("2–3 句自然口语" in request.systemPrompt)
        assertTrue("60–120 字" in request.systemPrompt)
        assertTrue("禁止 Markdown 符号、列表符、代码块与生硬字段名" in request.systemPrompt)
        assertTrue("不编造原文没有的事实" in request.systemPrompt)
        val spoken = fixture.requests.single().text
        assertEquals("结论： 第一点 第二点", spoken)
        assertFalse(spoken.contains("**"))
        assertFalse(spoken.contains("- "))
        assertTrue(fixture.requests.single().allowed())
    }

    @Test
    fun shortPlainTextSkipsTheSummaryModelAndSpeaksLocally() {
        val fixture = Fixture()
        var calls = 0
        fixture.summaryGenerator = SpeechSummaryGenerator(SpeechSummaryClient { _, _ ->
            calls += 1
            "不应调用模型"
        })
        val item = ChatReadAloud.Item("chat", "short", "今天天气不错，适合散步。")
        fixture.controller.toggle(item)
        assertEquals(0, calls)
        assertEquals("今天天气不错，适合散步。", fixture.requests.single().text)
        assertEquals(item, fixture.controller.playing)
    }

    @Test
    fun secondClickOnTheSameLongMessageHitsTheSummaryCacheAndCallsTheModelOnce() {
        val fixture = Fixture()
        var calls = 0
        fixture.summaryGenerator = SpeechSummaryGenerator(SpeechSummaryClient { _, _ ->
            calls += 1
            "第一条结论。第二条补充。"
        })
        val item = ChatReadAloud.Item("chat", "cached", "长消息内容说明。".repeat(20))
        fixture.controller.toggle(item)
        assertEquals(1, calls)
        assertEquals("第一条结论。第二条补充。", fixture.requests.single().text)
        fixture.requests.single().done()
        fixture.advanceBy(400)

        fixture.controller.toggle(item)
        assertEquals(1, calls)
        assertEquals(2, fixture.requests.size)
        assertEquals("第一条结论。第二条补充。", fixture.requests.last().text)
        assertEquals(item, fixture.controller.playing)
    }

    @Test
    fun summaryFailureFallsBackSilentlyToLocalCleanedReadAloud() {
        val fixture = Fixture()
        fixture.summaryGenerator = SpeechSummaryGenerator(SpeechSummaryClient { _, _ ->
            throw IllegalStateException("HTTP 502")
        })
        val body = "**整理结果**：\n- 第一项要点\n- 第二项要点\n- 第三项要点"
        val item = ChatReadAloud.Item("chat", "fallback", body)
        fixture.controller.toggle(item)
        val expected = checkNotNull(VoicePromptPolicy.readAloud(body))
        assertEquals(expected, fixture.requests.single().text)
        assertFalse(fixture.requests.single().text.contains("请看屏幕"))
    }

    @Test
    fun cancellingDuringSummaryDropsTheLateBackgroundResultAndNeverSpeaks() {
        val fixture = Fixture()
        fixture.deferSummary = true
        fixture.summaryGenerator = SpeechSummaryGenerator(SpeechSummaryClient { _, _ -> "迟到的总结。" })
        val item = ChatReadAloud.Item("chat", "cancel", "这是一条很长的消息。".repeat(20))
        fixture.controller.toggle(item)
        fixture.runSummaryTasks()
        fixture.controller.toggle(item)

        assertNull(fixture.controller.playing)
        fixture.runMainTasks()
        assertTrue(fixture.requests.isEmpty())
        assertEquals(0, fixture.stops)
    }

    @Test
    fun switchingToAnotherMessageDuringSummaryDropsTheOldResult() {
        val fixture = Fixture()
        fixture.deferSummary = true
        fixture.summaryGenerator = SpeechSummaryGenerator(SpeechSummaryClient { _, _ -> "旧消息总结。" })
        val first = ChatReadAloud.Item("chat", "first", "这是一条很长的消息。".repeat(20))
        val second = ChatReadAloud.Item("chat", "second", "第二条消息。")
        fixture.controller.toggle(first)
        fixture.runSummaryTasks()
        fixture.controller.toggle(second)
        fixture.runMainTasks()

        assertEquals(1, fixture.requests.size)
        assertEquals("第二条消息。", fixture.requests.single().text)
        assertEquals(second, fixture.controller.playing)
    }

    private data class Speech(
        val text: String,
        val allowed: () -> Boolean,
        val rangeStarted: (Int) -> Unit,
        val done: () -> Unit,
    )

    private data class Recognition(
        val allowed: () -> Boolean,
        val partial: (String) -> Unit,
        val final: (String) -> Unit,
        val statusHint: (String) -> Unit = {},
        val direct: Boolean = false,
        val error: (String) -> Unit = {},
    )

    private class Fixture {
        var voiceActive = false
        var activeSession = "chat"
        var stops = 0
        var asrStops = 0
        var summaryGenerator: SpeechSummaryGenerator? = null
        var deferSummary = false
        var emergencyKilled = false
        private var now = 0L
        private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val requests = mutableListOf<Speech>()
        val states = mutableListOf<ChatReadAloud.Item?>()
        val recognitions = mutableListOf<Recognition>()
        val drafts = mutableListOf<Pair<String, String>>()
        val errors = mutableListOf<String>()
        val summaryTasks = mutableListOf<() -> Unit>()
        val mainTasks = mutableListOf<() -> Unit>()
        val controller: ChatReadAloud by lazy {
            ChatReadAloud(
                canSpeak = { !voiceActive },
                speak = { text, allowed, onRange, done -> requests += Speech(text, allowed, onRange, done) },
                stopSpeech = { stops++ },
                onChanged = ::recordState,
                asr = recognizer(direct = false),
                dictationAsr = recognizer(direct = true),
                canListen = { !voiceActive },
                canDictate = { !voiceActive && it == activeSession },
                schedule = { delay, block -> scheduled += now + delay to block },
                nowMs = { now },
                onDictated = { session, text -> drafts += session to text },
                onDictationError = { errors += it },
                summaryGenerator = summaryGenerator,
                summaryExecutor = { task -> if (deferSummary) summaryTasks += task else task() },
                deliverToMain = { task -> if (deferSummary) mainTasks += task else task() },
                isEmergencyKilled = { emergencyKilled },
            )
        }

        fun runSummaryTasks() {
            while (summaryTasks.isNotEmpty()) summaryTasks.removeAt(0)()
        }

        fun runMainTasks() {
            while (mainTasks.isNotEmpty()) mainTasks.removeAt(0)()
        }

        private fun recognizer(direct: Boolean): CascadeAsrBridge = object : CascadeAsrBridge {
                override fun startListening(
                    canListen: () -> Boolean,
                    onPartial: (String) -> Unit,
                    onFinal: (String) -> Unit,
                    onError: (String) -> Unit,
                ): Boolean {
                    recognitions += Recognition(canListen, onPartial, onFinal, direct = direct, error = onError)
                    return true
                }

                override fun startListeningWithResult(
                    canListen: () -> Boolean,
                    onPartial: (String) -> Unit,
                    onFinal: (CascadeRecognition) -> Unit,
                    onError: (String) -> Unit,
                    onSpeechStarted: () -> Unit,
                    onStatusHint: (String) -> Unit,
                ): Boolean {
                    recognitions += Recognition(
                        canListen,
                        onPartial,
                        { text -> onFinal(CascadeRecognition(text, null)) },
                        onStatusHint,
                        direct,
                        onError,
                    )
                    return true
                }

                override fun stopListening() {
                    asrStops++
                }
        }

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

        private fun recordState() {
            states += controller.playing
        }
    }
}
