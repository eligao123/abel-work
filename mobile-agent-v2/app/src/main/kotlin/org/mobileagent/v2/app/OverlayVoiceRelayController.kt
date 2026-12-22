package org.mobileagent.v2.app

import java.text.Normalizer

/**
 * Pure-Kotlin cross-app hands-free voice relay state machine owned by [TaskRuntime] and mirrored into
 * [Mode1TaskOverlay]. Enforces:
 * - Every clarification/pause prompt clamped strictly to <= 25 chars;
 * - Exact 300ms post-TTS guard delay after `onDone` before opening ASR mic (prevents echo self-trigger);
 * - 6-second no-speech auto-close preserving overlay quick buttons as fallback;
 * - 1x gentle retry on ASR no-match / ambient noise before falling back to buttons;
 * - <= 8-char confirmation ack once user speech is understood;
 * - AudioFocus ducking during TTS & listening, released immediately on finish/stop;
 * - Non-self-speaking guard: voice emergency-stop & pause-resume commands ONLY fire in [State.LISTENING].
 */
internal class OverlayVoiceRelayController(
    private val speak: (text: String, onDone: (Boolean) -> Unit) -> Unit,
    private val stopSpeech: () -> Unit,
    private val startListening: (
        canListen: () -> Boolean,
        onSpeechStarted: () -> Unit,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) -> Boolean,
    private val stopListening: () -> Unit,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Any,
    private val cancelScheduled: (token: Any) -> Unit,
    private val requestAudioFocus: () -> Unit = {},
    private val abandonAudioFocus: () -> Unit = {},
    private val emergencyKilled: () -> Boolean = { false },
    private val onUiStateChanged: (UiState) -> Unit = {},
    private val onPartial: (String) -> Unit = {},
) {
    enum class State { IDLE, SPEAKING, POST_TTS_GUARD, LISTENING }
    enum class Mode { NONE, CLARIFICATION, PAUSE_RECOVERY, LOOP_PAUSE, MID_TASK_STEERING }

    data class UiState(
        val state: State = State.IDLE,
        val mode: Mode = Mode.NONE,
        val canRetryTapToSpeak: Boolean = false,
    ) {
        val isListening: Boolean get() = state == State.LISTENING
        val isSpeaking: Boolean get() = state == State.SPEAKING
    }

    private val lock = Any()
    @Volatile private var state: State = State.IDLE
    @Volatile private var mode: Mode = Mode.NONE
    @Volatile private var generation: Long = 0L
    private var postTtsToken: Any? = null
    private var noSpeechToken: Any? = null
    private var retriesRemaining: Int = 0
    private var lastRetryAction: (() -> Unit)? = null

    val currentUiState: UiState
        get() = UiState(state = state, mode = mode, canRetryTapToSpeak = state == State.IDLE && lastRetryAction != null)

    fun startClarificationRelay(
        rawQuestion: String,
        onVoiceAnswer: (String) -> Unit,
        onEmergencyStop: () -> Unit,
        onTimedOut: () -> Unit = {},
    ) {
        val prompt = clampClarification(rawQuestion)
        val gen = beginSession(Mode.CLARIFICATION, retries = MAX_NO_MATCH_RETRIES) {
            beginListenWindow(
                expectedGen = generation,
                onFinalText = { text -> handleClarificationSpeech(text, onVoiceAnswer, onEmergencyStop) },
                onNoMatchRetry = {
                    retryOnceOrFinish(
                        expectedGen = generation,
                        onFinalText = { text -> handleClarificationSpeech(text, onVoiceAnswer, onEmergencyStop) },
                        onTimedOut = onTimedOut,
                    )
                },
                onTimedOut = onTimedOut,
            )
        }
        speakThenListen(
            expectedGen = gen,
            spokenText = prompt,
            onFinalText = { text -> handleClarificationSpeech(text, onVoiceAnswer, onEmergencyStop) },
            onTimedOut = onTimedOut,
        )
    }

    fun startPauseRecoveryRelay(
        rawGuidance: String,
        onResumeRequested: () -> Unit,
        onEmergencyStop: () -> Unit,
        onTimedOut: () -> Unit = {},
    ) {
        val prompt = clampClarification(rawGuidance.ifBlank { "已暂停，处理完说好了继续" })
        val gen = beginSession(Mode.PAUSE_RECOVERY, retries = MAX_NO_MATCH_RETRIES) {
            beginListenWindow(
                expectedGen = generation,
                onFinalText = { text -> handlePauseSpeech(text, onResumeRequested, onEmergencyStop) },
                onNoMatchRetry = {
                    retryOnceOrFinish(
                        expectedGen = generation,
                        onFinalText = { text -> handlePauseSpeech(text, onResumeRequested, onEmergencyStop) },
                        onTimedOut = onTimedOut,
                    )
                },
                onTimedOut = onTimedOut,
            )
        }
        speakThenListen(
            expectedGen = gen,
            spokenText = prompt,
            onFinalText = { text -> handlePauseSpeech(text, onResumeRequested, onEmergencyStop) },
            onTimedOut = onTimedOut,
        )
    }

    fun startLoopPauseRelay(
        rawPrompt: String,
        onContinue: () -> Unit,
        onEnd: () -> Unit,
        onTimedOut: () -> Unit = {},
    ) {
        val prompt = clampClarification(rawPrompt.ifBlank { "页面好像卡住了，说继续还是结束任务？" })
        val gen = beginSession(Mode.LOOP_PAUSE, retries = MAX_NO_MATCH_RETRIES) {
            beginListenWindow(
                expectedGen = generation,
                onFinalText = { text -> handleLoopSpeech(text, onContinue, onEnd) },
                onNoMatchRetry = {
                    retryOnceOrFinish(
                        expectedGen = generation,
                        onFinalText = { text -> handleLoopSpeech(text, onContinue, onEnd) },
                        onTimedOut = onTimedOut,
                    )
                },
                onTimedOut = onTimedOut,
            )
        }
        speakThenListen(
            expectedGen = gen,
            spokenText = prompt,
            onFinalText = { text -> handleLoopSpeech(text, onContinue, onEnd) },
            onTimedOut = onTimedOut,
        )
    }

    /** Direct hands-free mic capture during active task for mid-task voice steering or voice emergency stop. */
    fun startMidTaskSteeringRelay(
        onSteerText: (String) -> Unit,
        onEmergencyStop: () -> Unit,
        onTimedOut: () -> Unit = {},
    ) {
        val gen = beginSession(Mode.MID_TASK_STEERING, retries = 0, retryHandler = null)
        if (emergencyKilled()) {
            finishToIdle(gen, keepRetry = false)
            return
        }
        beginListenWindow(
            expectedGen = gen,
            onFinalText = { text ->
                if (isEmergencyStopCommand(text)) {
                    finishToIdle(gen, keepRetry = false)
                    onEmergencyStop()
                } else if (text.isNotBlank()) {
                    finishToIdle(gen, keepRetry = false)
                    onSteerText(text.trim())
                    speakShortAck("好，已按新要求调整")
                } else {
                    finishToIdle(gen, keepRetry = false)
                }
            },
            onNoMatchRetry = {
                finishToIdle(gen, keepRetry = false)
                onTimedOut()
            },
            onTimedOut = onTimedOut,
        )
    }

    fun retryManualListen() {
        val action = synchronized(lock) { lastRetryAction } ?: return
        if (emergencyKilled()) return
        action()
    }

    /** Speaks a <= 8-char confirmation ack so hands-free users know Mars understood without looking. */
    fun speakShortAck(rawAck: String) {
        if (emergencyKilled()) return
        val ack = rawAck.trim().take(MAX_SPOKEN_ACK_CHARS)
        if (ack.isEmpty()) return
        requestAudioFocus()
        speak(ack) { abandonAudioFocus() }
    }

    /** Speaks a concise hands-free cue when reaching Gate 2 checkout, auth blocker, or completion. */
    fun speakGateOrTerminalCue(rawCue: String) {
        if (emergencyKilled()) return
        val cue = clampClarification(rawCue)
        if (cue.isEmpty()) return
        stop()
        requestAudioFocus()
        speak(cue) { abandonAudioFocus() }
    }

    fun stop() {
        val tokens: Pair<Any?, Any?>
        synchronized(lock) {
            generation++
            tokens = postTtsToken to noSpeechToken
            postTtsToken = null
            noSpeechToken = null
            state = State.IDLE
            mode = Mode.NONE
            retriesRemaining = 0
            lastRetryAction = null
        }
        tokens.first?.let(cancelScheduled)
        tokens.second?.let(cancelScheduled)
        runCatching { stopListening() }
        runCatching { stopSpeech() }
        runCatching { abandonAudioFocus() }
        emitUi()
    }

    private fun beginSession(nextMode: Mode, retries: Int, retryHandler: (() -> Unit)?): Long {
        val oldTokens: Pair<Any?, Any?>
        val gen: Long
        synchronized(lock) {
            generation++
            gen = generation
            oldTokens = postTtsToken to noSpeechToken
            postTtsToken = null
            noSpeechToken = null
            mode = nextMode
            retriesRemaining = retries
            lastRetryAction = retryHandler
        }
        oldTokens.first?.let(cancelScheduled)
        oldTokens.second?.let(cancelScheduled)
        runCatching { stopListening() }
        runCatching { stopSpeech() }
        return gen
    }

    private fun speakThenListen(
        expectedGen: Long,
        spokenText: String,
        onFinalText: (String) -> Unit,
        onTimedOut: () -> Unit,
    ) {
        if (!isGenActive(expectedGen) || emergencyKilled()) {
            finishToIdle(expectedGen, keepRetry = false)
            return
        }
        synchronized(lock) { state = State.SPEAKING }
        emitUi()
        requestAudioFocus()
        speak(spokenText) { _ ->
            if (!isGenActive(expectedGen) || emergencyKilled()) {
                finishToIdle(expectedGen, keepRetry = false)
                return@speak
            }
            synchronized(lock) {
                state = State.POST_TTS_GUARD
                postTtsToken?.let(cancelScheduled)
                postTtsToken = schedule(POST_TTS_MIC_DELAY_MS) {
                    if (!isGenActive(expectedGen) || emergencyKilled()) {
                        finishToIdle(expectedGen, keepRetry = false)
                        return@schedule
                    }
                    beginListenWindow(
                        expectedGen = expectedGen,
                        onFinalText = onFinalText,
                        onNoMatchRetry = {
                            retryOnceOrFinish(expectedGen, onFinalText, onTimedOut)
                        },
                        onTimedOut = onTimedOut,
                    )
                }
            }
            emitUi()
        }
    }

    private fun beginListenWindow(
        expectedGen: Long,
        onFinalText: (String) -> Unit,
        onNoMatchRetry: () -> Unit,
        onTimedOut: () -> Unit,
    ) {
        if (!isGenActive(expectedGen) || emergencyKilled()) {
            finishToIdle(expectedGen, keepRetry = false)
            return
        }
        synchronized(lock) {
            postTtsToken = null
            state = State.LISTENING
            noSpeechToken?.let(cancelScheduled)
            noSpeechToken = schedule(NO_SPEECH_TIMEOUT_MS) {
                if (isGenActive(expectedGen) && state == State.LISTENING) {
                    finishToIdle(expectedGen, keepRetry = true)
                    onTimedOut()
                }
            }
        }
        requestAudioFocus()
        emitUi()

        val started = startListening(
            { isGenActive(expectedGen) && state == State.LISTENING && !emergencyKilled() },
            {
                // User started speaking -> cancel initial 6s no-speech timer.
                synchronized(lock) {
                    noSpeechToken?.let(cancelScheduled)
                    noSpeechToken = null
                }
            },
            onPartial,
            { recognized ->
                // Strictly enforce non-self-speaking guard: only accept speech in LISTENING state.
                if (!isGenActive(expectedGen) || state != State.LISTENING || emergencyKilled()) return@startListening
                val cleaned = recognized.trim()
                if (cleaned.isEmpty()) {
                    onNoMatchRetry()
                } else {
                    onFinalText(cleaned)
                }
            },
            { _ ->
                if (!isGenActive(expectedGen) || state != State.LISTENING || emergencyKilled()) return@startListening
                onNoMatchRetry()
            },
        )
        if (!started) {
            finishToIdle(expectedGen, keepRetry = true)
            onTimedOut()
        }
    }

    private fun retryOnceOrFinish(
        expectedGen: Long,
        onFinalText: (String) -> Unit,
        onTimedOut: () -> Unit,
    ) {
        val canRetry = synchronized(lock) {
            if (!isGenActive(expectedGen) || retriesRemaining <= 0) false
            else {
                retriesRemaining--
                true
            }
        }
        if (canRetry && !emergencyKilled()) {
            speakThenListen(expectedGen, "没听清，再说一次？", onFinalText, onTimedOut)
        } else {
            finishToIdle(expectedGen, keepRetry = true)
            onTimedOut()
        }
    }

    private fun handleClarificationSpeech(
        text: String,
        onVoiceAnswer: (String) -> Unit,
        onEmergencyStop: () -> Unit,
    ) {
        val gen = generation
        if (isEmergencyStopCommand(text)) {
            finishToIdle(gen, keepRetry = false)
            onEmergencyStop()
            return
        }
        finishToIdle(gen, keepRetry = false)
        val resolution = ClarificationReplyPolicy.classify(text)
        val answer = if (resolution.intent == ClarificationReplyPolicy.Intent.END_TASK) "结束任务"
        else ClarificationReplyPolicy.cleanAnswer(text)
        onVoiceAnswer(answer)
    }

    private fun handlePauseSpeech(
        text: String,
        onResumeRequested: () -> Unit,
        onEmergencyStop: () -> Unit,
    ) {
        val gen = generation
        if (isEmergencyStopCommand(text)) {
            finishToIdle(gen, keepRetry = false)
            onEmergencyStop()
            return
        }
        if (isPauseResumeCommand(text)) {
            finishToIdle(gen, keepRetry = false)
            speakShortAck("好，继续执行")
            onResumeRequested()
            return
        }
        // Unrelated background chatter during pause -> close mic cleanly and keep manual resume button.
        finishToIdle(gen, keepRetry = true)
    }

    private fun handleLoopSpeech(
        text: String,
        onContinue: () -> Unit,
        onEnd: () -> Unit,
    ) {
        val gen = generation
        when (classifyLoopDecision(text)) {
            true -> {
                finishToIdle(gen, keepRetry = false)
                speakShortAck("好，继续尝试")
                onContinue()
            }
            false -> {
                finishToIdle(gen, keepRetry = false)
                speakShortAck("好，已结束任务")
                onEnd()
            }
            null -> retryOnceOrFinish(
                expectedGen = gen,
                onFinalText = { retryText -> handleLoopSpeech(retryText, onContinue, onEnd) },
                onTimedOut = {},
            )
        }
    }

    private fun finishToIdle(expectedGen: Long, keepRetry: Boolean) {
        val tokens: Pair<Any?, Any?>
        synchronized(lock) {
            if (generation != expectedGen) return
            tokens = postTtsToken to noSpeechToken
            postTtsToken = null
            noSpeechToken = null
            state = State.IDLE
            if (!keepRetry) {
                mode = Mode.NONE
                lastRetryAction = null
            }
        }
        tokens.first?.let(cancelScheduled)
        tokens.second?.let(cancelScheduled)
        runCatching { stopListening() }
        runCatching { abandonAudioFocus() }
        emitUi()
    }

    private fun isGenActive(expectedGen: Long): Boolean = synchronized(lock) { generation == expectedGen }

    private fun emitUi() {
        onUiStateChanged(currentUiState)
    }

    companion object {
        const val MAX_SPOKEN_CLARIFICATION_CHARS = 25
        const val MAX_SPOKEN_ACK_CHARS = 8
        const val POST_TTS_MIC_DELAY_MS = 300L
        const val NO_SPEECH_TIMEOUT_MS = 6_000L
        const val MAX_NO_MATCH_RETRIES = 1

        private val EMERGENCY_STOP_CMD = Regex(
            """(?i)^(?:请|帮我|马上|立刻|赶紧)?\s*(?:停下|别动|别点了|取消|停止|急停|停下来|停止任务)[\s。！!？?]*$""",
        )
        private val PAUSE_RESUME_CMD = Regex(
            """(?i)^(?:我)?(?:已经)?(?:好了|继续|搞定了|完成了|可以了|处理好了|弄好了|继续吧|恢复|继续执行)[\s。！!？?]*$""",
        )
        private val LOOP_LEADING_FILLER = Regex("""^(?:(?:呃+|额+|嗯+|啊+|哦+|喔+|那个|就是)[\s,，、]*)+""")
        private val LOOP_END_CMD = Regex(
            """(?i)^(?:请|帮我|那就|那)?\s*(?:不要|不用|不用了|算了|取消|结束|结束任务|停|停下|停止|别试了|退出|放弃|不用试了)(?:[\s,，、]+(?:不要|不用|不用了|算了|取消|结束|结束任务|停|停下|停止|别试了|退出|放弃|不用试了))*[\s。！!？?]*$""",
        )
        private val LOOP_CONTINUE_CMD = Regex(
            """(?i)^(?:请|帮我|那就|那)?\s*(?:继续|继续尝试|再试一次|再试试|再试|好的|好|行|可以|接着做|继续吧|我已处理|好了)(?:[\s,，、]+(?:继续|继续尝试|再试一次|再试试|再试|好的|好|行|可以|接着做|继续吧|我已处理|好了))*[\s。！!？?]*$""",
        )

        fun clampClarification(raw: String): String {
            val cleaned = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
                .replace(Regex("\\s+"), " ")
            return if (cleaned.length <= MAX_SPOKEN_CLARIFICATION_CHARS) cleaned
            else cleaned.take(MAX_SPOKEN_CLARIFICATION_CHARS - 1) + "？"
        }

        fun isEmergencyStopCommand(raw: String): Boolean {
            val normalized = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
            return EMERGENCY_STOP_CMD.matches(normalized)
        }

        fun isPauseResumeCommand(raw: String): Boolean {
            val normalized = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
            return PAUSE_RESUME_CMD.matches(normalized)
        }

        fun classifyLoopDecision(raw: String): Boolean? {
            val normalized = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
                .lowercase(java.util.Locale.ROOT)
                .trimEnd('.', '。', '！', '!', '？', '?', '～', '~', '，', ',')
                .trim()
            if (normalized.isEmpty()) return null
            if (isEmergencyStopCommand(normalized) || LOOP_END_CMD.matches(normalized)) return false
            if (LOOP_CONTINUE_CMD.matches(normalized)) return true
            val stripped = LOOP_LEADING_FILLER.replace(normalized, "").trim()
            if (stripped.isEmpty()) return null
            if (isEmergencyStopCommand(stripped) || LOOP_END_CMD.matches(stripped)) return false
            if (LOOP_CONTINUE_CMD.matches(stripped)) return true
            return null
        }
    }
}
