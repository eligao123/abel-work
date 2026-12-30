package org.mobileagent.v2.app.voice.plugins

import org.mobileagent.v2.app.ElderVoiceRetryPolicy
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.MarsLanguageSupport
import org.mobileagent.v2.app.MarsLocalizedCopy
import org.mobileagent.v2.app.MarsLocalizedCopy.Line
import org.mobileagent.v2.app.agent.contracts.ScreenDecisionProposal
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.fastbrain.FastBrainRouteContext
import org.mobileagent.v2.app.fastbrain.FirstHopPlan
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.fastbrain.PurchasePreparation
import org.mobileagent.v2.app.fastbrain.SlowBrainHandoffRequest
import org.mobileagent.v2.app.orchestration.MarsRootOrchestrator
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationRejection
import org.mobileagent.v2.app.orchestration.OrchestrationRequest
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.swarm.SingleTurnDispatchMeta
import org.mobileagent.v2.app.swarm.SwarmRunSummary
import org.mobileagent.v2.app.voice.VoiceUsageEvents
import org.mobileagent.v2.app.voice.VoiceUsageSource
import org.mobileagent.v2.app.voice.VoicePromptPolicy
import org.mobileagent.v2.app.voice.VoicePromptPolicy.Kind
import org.mobileagent.v2.spi.voice.RealtimeVoiceEngine
import org.mobileagent.v2.spi.voice.VoiceEngineEndpointConfig
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import org.mobileagent.v2.spi.voice.VoicePcmFrame
import org.mobileagent.v2.spi.voice.VoiceSessionEvent
import org.mobileagent.v2.spi.voice.VoiceSessionState
import org.mobileagent.v2.spi.voice.VoiceToolCallResult
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

data class CascadeConversationReply(
    val text: String,
    val usage: TokenUsage? = null,
    val displayUsage: TokenUsageSnapshot? = null,
    val failed: Boolean = false,
    val pausedForAudit: Boolean = false,
    val swarmSummary: SwarmRunSummary? = null,
    val dispatchMeta: SingleTurnDispatchMeta? = null,
)

/** Half-duplex ASR / FastBrain / text or Mode 1 / TTS fallback. */
class CascadeVoicePlugin(
    private val firstHopCoordinator: Mode1FastBrainFirstHopCoordinator,
    private val asrBridge: CascadeAsrBridge,
    private val ttsBridge: CascadeTtsBridge,
    private val conversationHandler: (String, () -> Boolean) -> CascadeConversationReply =
        { _, _ -> CascadeConversationReply("语音回复暂不可用，请稍后再试。") },
    private val prepareDeviceTask: (SlowBrainHandoffRequest, () -> Boolean) -> (() -> Unit)? = { _, _ -> null },
    private val routeContextProvider: () -> FastBrainRouteContext = { FastBrainRouteContext() },
    private val emergencyKilled: () -> Boolean = { false },
    private val turnExecutor: Executor = Executor { it.run() },
    private val scheduleRetry: (Long, () -> Unit) -> Unit = { delay, block ->
        retries.schedule(block, delay, TimeUnit.MILLISECONDS)
    },
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val postTtsCooldownMs: Long = DEFAULT_POST_TTS_COOLDOWN_MS,
    private val chatSessionId: () -> String? = { null },
    private val onCapabilityCards: (String, List<MarsCapabilityCard>) -> Unit = { _, _ -> },
    private val rootOrchestrator: MarsRootOrchestrator? = null,
    private val interactionLocale: (String) -> Locale = { MarsLanguageSupport.detect(it, Locale.CHINA) },
    private val startBackgroundTask: (OrchestrationTask, () -> Boolean) -> OrchestrationRejection? = { _, _ ->
        OrchestrationRejection("CHANNEL_UNAVAILABLE", "当前任务通道未就绪，任务未派发。")
    },
    private val confirmRecognition: ((CascadeRecognition, () -> Boolean) -> CompletableFuture<Boolean>?)? = null,
) : RealtimeVoiceEngine, VoiceUsageSource {
    override val engineKind = VoiceEngineKind.CASCADE_FALLBACK

    private class Turn {
        var worker: FutureTask<Unit>? = null
        var confirmation: CompletableFuture<Boolean>? = null
        var cancelled = false
    }

    private data class Question(
        val canRetry: Boolean,
        val onScreenAnswer: ((String) -> Unit)? = null,
    )

    private class ListenWindow(val question: Question) {
        var heardSpeech = false
        var deadlineReached = false
    }

    private data class SpokenReply(
        val text: String,
        val afterSpeech: (() -> Unit)? = null,
        val kind: Kind = Kind.REPLY,
        val options: List<String> = emptyList(),
        val question: Question? = null,
        val clarificationContext: String? = null,
    )

    private val lock = Any()
    private val usageEvents = VoiceUsageEvents()
    override fun usageFor(event: VoiceSessionEvent.UsageSnapshot) = usageEvents.usageFor(event)
    private var onEvent: ((VoiceSessionEvent) -> Unit)? = null
    private var onStandaloneScreenFinished: (() -> Unit)? = null
    private var closed = false
    private var muted = false
    private var recognitionRound: Any? = null
    private var listenWindow: ListenWindow? = null
    private var pendingRetry: Any? = null
    private var pendingPostTtsResume: Turn? = null
    private var consecutiveTransientAsrErrors = 0
    private var consecutiveUnavailableAsrErrors = 0
    private val notifiedDegradationKinds = mutableSetOf<AsrDegradationKind>()
    private var turn: Turn? = null

    override fun connect(config: VoiceEngineEndpointConfig, onEvent: (VoiceSessionEvent) -> Unit): Boolean {
        synchronized(lock) {
            if (closed || onStandaloneScreenFinished != null || emergencyKilled()) return false
            this.onEvent = onEvent
            consecutiveTransientAsrErrors = 0
            consecutiveUnavailableAsrErrors = 0
            notifiedDegradationKinds.clear()
        }
        emitState(VoiceSessionState.LISTENING, "级联语音已就绪")
        return listen()
    }

    fun setMicrophoneMuted(muted: Boolean) {
        val cancelledPostTtsResume: Boolean
        val confirmation: CompletableFuture<Boolean>?
        val connected = synchronized(lock) {
            if (this.muted == muted || closed) return
            this.muted = muted
            confirmation = turn?.confirmation.takeIf { muted }
            cancelledPostTtsResume = muted && pendingPostTtsResume != null
            if (muted) {
                recognitionRound = null
                listenWindow = null
                pendingRetry = null
                pendingPostTtsResume = null
            } else {
                consecutiveTransientAsrErrors = 0
            }
            onEvent != null
        }
        confirmation?.complete(false)
        if (!connected) return
        if (muted) {
            asrBridge.stopListening()
            if (cancelledPostTtsResume) emitListening()
        } else {
            listen()
        }
    }

    private fun listen(afterTts: Turn? = null, question: Question? = null): Boolean {
        var openedWindow: ListenWindow? = null
        val round = synchronized(lock) {
            if (afterTts != null) {
                if (pendingPostTtsResume !== afterTts) return false
                pendingPostTtsResume = null
            }
            if (!isActiveLocked()) return false
            if (turn != null || recognitionRound != null || pendingRetry != null || pendingPostTtsResume != null) return true
            if (muted) null else {
                if (question != null) {
                    openedWindow = ListenWindow(question)
                    listenWindow = openedWindow
                }
                Any().also { recognitionRound = it }
            }
        }
        if (afterTts != null) emitListening()
        if (round == null) return true
        if (!isCurrentRound(round)) return false
        val started = asrBridge.startListeningWithResult(
            canListen = { isCurrentRound(round) },
            onPartial = { partial ->
                if (partial.isNotBlank() && markSpeech(round, hasTranscript = true)) {
                    emitTranscript(partial, isUser = true, isFinal = false)
                }
            },
            onFinal = { recognition ->
                if (recognition.text.isBlank()) onRecognitionError(round, "NO_SPEECH_DETECTED")
                else startTurn(round, recognition.copy(text = recognition.text.trim()))
            },
            onError = { error -> onRecognitionError(round, error) },
            onSpeechStarted = { markSpeech(round, hasTranscript = false) },
        )
        if (!started) onRecognitionError(round, "ASR_UNAVAILABLE")
        openedWindow?.let { window -> scheduleRetry(SHORT_LISTEN_MS) { expireWindow(window) } }
        return started
    }

    private fun markSpeech(round: Any, hasTranscript: Boolean): Boolean = synchronized(lock) {
        if (recognitionRound !== round || !isActiveLocked()) return false
        if (hasTranscript) {
            consecutiveTransientAsrErrors = 0
            consecutiveUnavailableAsrErrors = 0
        }
        listenWindow?.heardSpeech = true
        true
    }

    private fun onRecognitionError(round: Any, error: String) {
        val isUnavailableService = error in UNAVAILABLE_SERVICE_ASR_ERRORS
        val isIdleRetry = error in IDLE_RETRY_ASR_ERRORS
        val networkAvailableOnError = if (error in OFFLINE_PACK_MISSING_ASR_ERRORS) {
            runCatching { asrBridge.isNetworkAvailable() }.getOrNull()
        } else null
        val isTransientRebuild = error in TRANSIENT_REBUILD_ASR_ERRORS ||
            (error in OFFLINE_PACK_MISSING_ASR_ERRORS && networkAvailableOnError == true)
        val shouldRetry: Boolean
        val expiredWindow: ListenWindow?
        val unavailableExhausted: Boolean
        synchronized(lock) {
            if (recognitionRound !== round || !isActiveLocked()) return
            recognitionRound = null
            listenWindow?.heardSpeech = false
            if (isUnavailableService) consecutiveUnavailableAsrErrors++
            unavailableExhausted = isUnavailableService &&
                !ElderVoiceRetryPolicy.shouldRetry(consecutiveUnavailableAsrErrors, error)
            expiredWindow = listenWindow?.takeIf { it.deadlineReached && (isIdleRetry || isTransientRebuild) }
            when {
                expiredWindow != null -> shouldRetry = false
                unavailableExhausted -> {
                    listenWindow = null
                    pendingRetry = null
                    shouldRetry = false
                }
                isIdleRetry -> {
                    consecutiveTransientAsrErrors = 0
                    pendingRetry = round
                    shouldRetry = true
                }
                isTransientRebuild && consecutiveTransientAsrErrors < MAX_TRANSIENT_ASR_RETRIES -> {
                    consecutiveTransientAsrErrors++
                    pendingRetry = round
                    shouldRetry = true
                }
                else -> {
                    listenWindow = null
                    shouldRetry = false
                }
            }
        }
        expiredWindow?.let {
            expireWindow(it)
            return
        }
        emitTranscript("", isUser = true, isFinal = false)
        if (isTransientRebuild || !shouldRetry) {
            runCatching { asrBridge.stopListening() }
        }
        if (!shouldRetry) {
            val networkAvailable = runCatching { asrBridge.isNetworkAvailable() }.getOrNull()
            val capability = runCatching { asrBridge.offlineCapability(interactionLocale("")) }.getOrNull()
            val degradation = AsrDegradationPolicy.classify(error, networkAvailable, capability)
            val message = if (unavailableExhausted || isUnavailableService) {
                ElderVoiceRetryPolicy.UNAVAILABLE_COPY
            } else if (degradation != null) {
                val firstNotice = synchronized(lock) { notifiedDegradationKinds.add(degradation.kind) }
                MarsDiagLog.asrDegraded(
                    errorCode = error,
                    firstNotice = firstNotice,
                    kind = degradation.kind.name,
                    networkAvailable = networkAvailable,
                )
                if (firstNotice) degradation.userMessage else degradation.compactFollowUpMessage
            } else {
                formatAsrFailureMessage(error, isTransientRebuild)
            }
            emit(VoiceSessionEvent.SessionError(
                engineKind, error, message, true, nowEpochMs(),
            ))
            finishStandaloneScreenDecision()
            return
        }
        scheduleRetry(RETRY_DELAY_MS) {
            synchronized(lock) {
                if (pendingRetry !== round || !isActiveLocked()) return@scheduleRetry
                pendingRetry = null
            }
            listen()
        }
    }

    private fun expireWindow(window: ListenWindow) {
        val current = synchronized(lock) {
            if (listenWindow !== window || !isActiveLocked() || muted) return
            window.deadlineReached = true
            // Speech that started within the window can finish in its current recognition round.
            if (window.heardSpeech && recognitionRound != null) return
            listenWindow = null
            recognitionRound = null
            pendingRetry = null
            Turn().also { turn = it }
        }
        asrBridge.stopListening()
        if (!isCurrentTurn(current)) return
        emitTranscript("", isUser = true, isFinal = false)
        when {
            window.question.onScreenAnswer == null && rootOrchestrator?.isAwaitingClarification(chatSessionId()) == true ->
                executeTurn(current) { replyTo(current, "", confidence = null) }
            window.question.onScreenAnswer != null && window.question.canRetry -> playReply(current, SpokenReply(
                MarsLocalizedCopy.text(Line.RETRY_CHOICE, interactionLocale("")), kind = Kind.RETRY, question = window.question.copy(canRetry = false),
            ))
            else -> resumeListening(current)
        }
    }

    private fun startTurn(round: Any, recognition: CascadeRecognition) {
        val current = Turn()
        val screenAnswer = synchronized(lock) {
            if (recognitionRound !== round || !isActiveLocked() || muted) return
            consecutiveTransientAsrErrors = 0
            val answer = listenWindow?.question?.onScreenAnswer
            listenWindow = null
            recognitionRound = null
            turn = current
            answer
        }
        asrBridge.stopListening()
        if (!isCurrentTurn(current)) return
        val text = recognition.text
        if (screenAnswer == null) {
            val isCurrent = { synchronized(lock) { isCurrentTurn(current) && !muted } }
            val confirmation = confirmRecognition?.invoke(recognition, isCurrent)
            if (confirmation != null) {
                synchronized(lock) { current.confirmation = confirmation }
                if (!isCurrent()) confirmation.complete(false)
                emitState(VoiceSessionState.SPEAKING, "请确认刚才的话")
                confirmation.whenComplete { accepted, _ ->
                    if (accepted == true && isCurrent()) {
                        acceptTurn(current, text, null, null)
                    } else if (isCurrentTurn(current)) {
                        emitTranscript("", isUser = true, isFinal = false)
                        resumeListening(current)
                    }
                }
                return
            }
        }
        acceptTurn(current, text, recognition.confidence, screenAnswer)
    }

    private fun acceptTurn(current: Turn, text: String, confidence: Float?, screenAnswer: ((String) -> Unit)?) {
        if (!isCurrentTurn(current)) return
        emitTranscript(text, isUser = true, isFinal = text.isNotEmpty())
        emitState(VoiceSessionState.THINKING, "正在准备回复")
        executeTurn(current) {
            if (screenAnswer == null) {
                replyTo(current, text, confidence)
            } else {
                try {
                    screenAnswer(text)
                } finally {
                    resumeListening(current)
                }
            }
        }
    }

    private fun executeTurn(current: Turn, block: () -> Unit) {
        val work = FutureTask<Unit> { if (isCurrentTurn(current)) block() }
        synchronized(lock) {
            if (turn !== current || !isActiveLocked()) return
            current.worker = work
        }
        turnExecutor.execute(work)
    }

    private fun replyTo(current: Turn, text: String, confidence: Float?) {
        if (!isCurrentTurn(current)) return
        val reply = try {
            if (rootOrchestrator != null) orchestratedReply(rootOrchestrator, current, text, confidence)
            else legacyReply(current, text, confidence)
        } catch (_: Exception) {
            SpokenReply(MarsLocalizedCopy.text(Line.CHANNEL_UNAVAILABLE, interactionLocale(text)), kind = Kind.BLOCKER)
        } ?: return
        playReply(current, reply, interactionLocale(text))
    }

    /** A completion callback allows a fresh plugin to handle only this question and its follow-up. */
    internal fun speakScreenDecisionProposal(
        proposal: ScreenDecisionProposal,
        onStandaloneFinished: (() -> Unit)? = null,
        locale: Locale = interactionLocale(proposal.spokenQuestion),
        onAnswer: (String) -> Unit,
    ): Boolean {
        val current = synchronized(lock) {
            if (onStandaloneFinished != null) {
                if (closed || onEvent != null || onStandaloneScreenFinished != null || emergencyKilled()) return false
                onStandaloneScreenFinished = onStandaloneFinished
            }
            if (!isActiveLocked() || turn != null || pendingPostTtsResume != null || listenWindow != null) return false
            recognitionRound = null
            pendingRetry = null
            Turn().also { turn = it }
        }
        asrBridge.stopListening()
        playReply(current, SpokenReply(
            proposal.spokenQuestion, kind = Kind.CLARIFY, question = Question(canRetry = true, onScreenAnswer = onAnswer),
        ), locale)
        return true
    }

    private fun playReply(current: Turn, reply: SpokenReply, locale: Locale = interactionLocale(reply.text)) {
        if (!isCurrentTurn(current)) return
        val display = HumanReadableCopyMapper.formatPaymentApproval(reply.text, developerMode = false, locale = locale)
        val transcript = VoicePromptPolicy.clarificationDisplayText(display, reply.options, locale)
        emitTranscript(listOfNotNull(transcript, reply.clarificationContext).joinToString("\n"), isUser = false)
        val speech = VoicePromptPolicy.text(reply.kind, reply.text, reply.options, locale)
        if (speech == null) {
            finishReply(current, reply, cooldownMs = 0L)
            return
        }
        emitState(VoiceSessionState.SPEAKING, "本地语音播报中")
        val question = reply.question?.takeIf {
            reply.text.trim().length in 1..MAX_QUESTION_LENGTH && speech != MarsLocalizedCopy.text(Line.CHOOSE_ON_SCREEN, locale)
        }
        val canSpeak = { isCurrentTurn(current) }
        val onFinished: (Boolean) -> Unit = { completed ->
            finishReply(current, reply, question = question.takeIf { completed })
        }
        val local = ttsBridge as? AndroidTextToSpeechBridge
        if (reply.kind.requiresImmediateLocal && local != null) {
            local.speakHandsFree(speech, locale, canSpeak, immediateLocal = true, onFinished = onFinished)
        } else {
            ttsBridge.speakWithCompletion(speech, locale = null, canSpeak, onFinished)
        }
    }

    private fun finishReply(
        current: Turn,
        reply: SpokenReply,
        cooldownMs: Long = postTtsCooldownMs,
        question: Question? = null,
    ) {
        if (finishTurn(current)) {
            if (question == null && finishStandaloneScreenDecision()) return
            try {
                reply.afterSpeech?.invoke()
            } finally {
                if (cooldownMs > 0L) {
                    scheduleRetry(cooldownMs) { listen(afterTts = current, question = question) }
                } else {
                    listen(afterTts = current, question = question)
                }
            }
        }
    }

    private fun resumeListening(current: Turn) {
        if (finishTurn(current) && !finishStandaloneScreenDecision()) listen(afterTts = current)
    }

    private fun orchestratedReply(root: MarsRootOrchestrator, current: Turn, text: String, confidence: Float?): SpokenReply? {
        val decision = root.route(OrchestrationRequest(
            utterance = text,
            routeContext = routeContextProvider(),
            isCurrentCall = { isDispatchAllowed(current) },
            isCurrentTurn = { isCurrentTurn(current) },
            sessionId = chatSessionId(),
            speechConfidence = confidence,
            onChatTextDelta = { delta ->
                if (isCurrentTurn(current)) emitTranscript(delta, isUser = false, isFinal = false)
            },
        ))
        if (!isCurrentTurn(current)) return null
        reportUsage(decision.usage, decision.displayUsage)
        return when (decision) {
            is OrchestrationDecision.Blocked -> SpokenReply(decision.message, kind = Kind.BLOCKER)
            is OrchestrationDecision.DirectReply -> {
                if (decision.capabilityCards.isNotEmpty()) {
                    chatSessionId()?.let { onCapabilityCards(it, decision.capabilityCards) }
                }
                val options = decision.clarificationOptions
                val question = when (decision.speechKind) {
                    Kind.CLARIFY, Kind.RETRY -> {
                        if (root.isAwaitingClarification(chatSessionId())) Question(decision.speechKind == Kind.CLARIFY)
                        else null
                    }
                    else -> null
                }
                SpokenReply(
                    decision.reply, kind = decision.speechKind, options = options, question = question,
                    afterSpeech = decision.afterSpeech, clarificationContext = decision.clarificationContext,
                )
            }
            is OrchestrationDecision.Dispatch -> when (val task = decision.task) {
                is OrchestrationTask.Mode1 -> {
                    if (isLowConfidenceForDeviceControl(confidence)) {
                        MarsDiagLog.asrLowConfidenceGuard("MODE1")
                        SpokenReply(
                            MarsLocalizedCopy.text(Line.REPEAT, interactionLocale(text)),
                            kind = Kind.RETRY,
                            question = Question(canRetry = false),
                        )
                    } else {
                        prepareGuiReply(task.request, decision.reply, decision.canDispatch)
                    }
                }
                else -> {
                    val canStart = { decision.canDispatch() && isCurrentTurn(current) }
                    if (!canStart()) return null
                    val rejected = startBackgroundTask(task, canStart)
                    val receipt = rejected?.message ?: when (task) {
                        is OrchestrationTask.PriceCompare -> "已在后台启动平行比价，结果会显示在比价黑板。"
                        is OrchestrationTask.WebResearch -> "已在后台开始查找公开资料，结果会保存到这次会话。"
                        is OrchestrationTask.Workstation -> if (task.planFirst) {
                            "正在为您制定项目执行计划和 Todo 清单，结果会发到对话窗口，确认后再开始执行。"
                        } else {
                            "已在后台启动项目执行，实时 Todo 进度会显示在对话窗口。"
                        }
                        is OrchestrationTask.Quant -> "已在后台启动策略调优，结果会显示在量化面板。"
                        is OrchestrationTask.Mode1 -> error("Mode 1 requires a spoken receipt before dispatch")
                    }
                    SpokenReply(receipt, kind = if (rejected == null) Kind.START_ACK else Kind.BLOCKER)
                }
            }
        }
    }

    private fun legacyReply(current: Turn, text: String, confidence: Float? = null): SpokenReply? {
        val plan = firstHopCoordinator.evaluateFirstHop(text, routeContextProvider())
        if (!isCurrentTurn(current)) return null
        return when (plan) {
            is FirstHopPlan.CompletedZeroToken -> SpokenReply(plan.summary)
            is FirstHopPlan.BlockedHardStop -> SpokenReply(if (plan.requiresL2Approval) {
                "该操作需要 L2 授权，已拦截，请在手机屏幕上确认。"
            } else {
                "安全策略已拦截本次操作：${plan.blockMessage}"
            }, kind = Kind.BLOCKER)
            is FirstHopPlan.ProceedToSlowBrain -> {
                if (plan.wasFastBrainHandoff ||
                    plan.handoffRequest.handoffReasonCode in setOf(MODE1_ACTION_REQUIRED_CODE, PurchasePreparation.reasonCode) ||
                    isDeviceTaskCommand(text)
                ) {
                    if (isLowConfidenceForDeviceControl(confidence)) {
                        MarsDiagLog.asrLowConfidenceGuard("MODE1_LEGACY")
                        SpokenReply(
                            MarsLocalizedCopy.text(Line.REPEAT, interactionLocale(text)),
                            kind = Kind.RETRY,
                            question = Question(canRetry = false),
                        )
                    } else {
                        prepareGuiReply(plan.handoffRequest, "正在为您处理这个设备任务。", ::isActive)
                    }
                } else {
                    val answer = conversationHandler(text) { isCurrentTurn(current) }
                    if (isCurrentTurn(current)) reportUsage(answer.usage, answer.displayUsage)
                    SpokenReply(answer.text)
                }
            }
        }
    }

    private fun prepareGuiReply(
        request: SlowBrainHandoffRequest,
        text: String,
        canDispatch: () -> Boolean,
    ): SpokenReply {
        val dispatch = if (canDispatch()) prepareDeviceTask(request, canDispatch) else null
        return if (dispatch == null) SpokenReply("当前控机通道未就绪，暂无法执行该操作。", kind = Kind.BLOCKER)
        else SpokenReply(text, afterSpeech = { if (canDispatch()) dispatch() }, kind = Kind.START_ACK)
    }

    private fun reportUsage(usage: TokenUsage?, display: TokenUsageSnapshot?) {
        val snapshot = display ?: TokenUsageSnapshot.fromExact(usage) ?: return
        usageEvents.emit(snapshot, engineKind, nowEpochMs(), deliver = ::emit)
    }

    override fun sendAudioFrame(frame: VoicePcmFrame): Boolean = false

    override fun interrupt(): Boolean {
        if (finishStandaloneScreenDecision()) return true
        val stopAsr: Boolean
        val confirmation: CompletableFuture<Boolean>?
        val work = synchronized(lock) {
            if (!isActiveLocked() || (turn == null && pendingPostTtsResume == null && listenWindow == null)) return false
            stopAsr = listenWindow != null
            if (stopAsr) {
                recognitionRound = null
                pendingRetry = null
                listenWindow = null
            }
            consecutiveTransientAsrErrors = 0
            turn?.cancelled = true
            confirmation = turn?.confirmation
            pendingPostTtsResume?.cancelled = true
            pendingPostTtsResume = null
            turn?.worker.also { turn = null }
        }
        confirmation?.complete(false)
        work?.cancel(true)
        if (stopAsr) asrBridge.stopListening()
        ttsBridge.stopImmediately()
        emit(VoiceSessionEvent.BargeInDetected("cascade_interrupt", engineKind, nowEpochMs()))
        emitListening()
        listen()
        return true
    }

    override fun submitToolResult(result: VoiceToolCallResult): Boolean = false

    override fun disconnect(reason: String) {
        val finished: (() -> Unit)?
        val confirmation: CompletableFuture<Boolean>?
        val work = synchronized(lock) {
            if (closed) return
            closed = true
            onEvent = null
            finished = onStandaloneScreenFinished
            onStandaloneScreenFinished = null
            recognitionRound = null
            listenWindow = null
            pendingRetry = null
            pendingPostTtsResume = null
            consecutiveTransientAsrErrors = 0
            confirmation = turn?.confirmation
            turn?.worker.also { turn = null }
        }
        confirmation?.complete(false)
        work?.cancel(true)
        runCatching { asrBridge.stopListening() }
        runCatching { ttsBridge.stopImmediately() }
        runCatching { ttsBridge.shutdown() }
        finished?.invoke()
    }

    private fun finishStandaloneScreenDecision(): Boolean {
        if (synchronized(lock) { onStandaloneScreenFinished == null }) return false
        disconnect("screen_decision_finished")
        return true
    }

    private fun finishTurn(current: Turn): Boolean = synchronized(lock) {
        if (turn !== current || !isActiveLocked()) return false
        turn = null
        pendingPostTtsResume = current
        true
    }

    private fun emitListening() =
        emitState(VoiceSessionState.LISTENING, "等待下一轮语音指令")

    private fun isCurrentRound(round: Any): Boolean = synchronized(lock) {
        recognitionRound === round && isActiveLocked()
    }

    private fun isCurrentTurn(current: Turn): Boolean = synchronized(lock) { turn === current && isActiveLocked() }

    private fun isDispatchAllowed(current: Turn): Boolean = synchronized(lock) { !current.cancelled && isActiveLocked() }

    private fun isActive(): Boolean = synchronized(lock) { isActiveLocked() }

    private fun isActiveLocked(): Boolean =
        !closed && (onEvent != null || onStandaloneScreenFinished != null) && !emergencyKilled()

    private fun emit(event: VoiceSessionEvent) {
        val listener = synchronized(lock) { onEvent.takeIf { isActiveLocked() } }
        listener?.invoke(event)
    }

    private fun emitState(state: VoiceSessionState, detail: String) =
        emit(VoiceSessionEvent.StateChanged(state, engineKind, detail, nowEpochMs()))

    private fun emitTranscript(text: String, isUser: Boolean, isFinal: Boolean = true) =
        emit(VoiceSessionEvent.TranscriptDelta(text, isUser, isFinal, engineKind, nowEpochMs()))

    companion object {
        private const val DEFAULT_POST_TTS_COOLDOWN_MS = 220L
        private const val SHORT_LISTEN_MS = 6_000L
        private const val MAX_QUESTION_LENGTH = 25
        private const val RETRY_DELAY_MS = 300L
        private const val MAX_TRANSIENT_ASR_RETRIES = 2
        private const val MODE1_ACTION_REQUIRED_CODE = "MODE1_ACTION_REQUIRED"
        // SpeechRecognizer ERROR_SPEECH_TIMEOUT (6), ERROR_NO_MATCH (7), and blank final text.
        private val IDLE_RETRY_ASR_ERRORS = setOf(
            "ASR_ERR_6",
            "ASR_ERR_7",
            "NO_SPEECH_DETECTED",
        )
        // SpeechRecognizer ERROR_CLIENT (5) and ERROR_RECOGNIZER_BUSY (8): teardown + 300ms rebuild retry up to 2 times.
        private val TRANSIENT_REBUILD_ASR_ERRORS = setOf(
            "ASR_ERR_5",
            "ASR_ERR_8",
        )
        // Missing/unbound recognition service: never spin a tight retry loop; stop after 2 consecutive errors.
        private val UNAVAILABLE_SERVICE_ASR_ERRORS = setOf(
            "ASR_SERVICE_UNAVAILABLE",
            "ASR_UNAVAILABLE",
        )
        // GoogleTTS may fall back to missing SODA pack (12/13) on a single online gRPC blip; retry boundedly when online.
        private val OFFLINE_PACK_MISSING_ASR_ERRORS = setOf(
            "ASR_ERR_12",
            "ASR_ERR_13",
        )

        internal fun isLowConfidenceForDeviceControl(confidence: Float?): Boolean =
            confidence != null && confidence in 0f..1f && confidence < CascadeAsrConfig.STANDARD_DEVICE_CONFIRM_BELOW

        internal fun formatAsrFailureMessage(
            errorCode: String,
            retriesExhausted: Boolean,
            isNetworkAvailable: Boolean? = null,
            capability: OfflineVoiceCapabilitySnapshot? = null,
        ): String {
            if (retriesExhausted) {
                return "系统语音识别暂时不可用（$errorCode，重试 $MAX_TRANSIENT_ASR_RETRIES 次后仍失败），请稍后重试或检查语音识别服务"
            }
            AsrDegradationPolicy.classify(errorCode, isNetworkAvailable, capability)?.let { return it.userMessage }
            return when (errorCode) {
                "ASR_ERR_9" -> "缺少录音权限（$errorCode），请检查麦克风权限"
                "ASR_SERVICE_UNAVAILABLE" -> "系统未检测到语音识别服务（$errorCode）"
                else -> "系统语音识别异常（$errorCode），请检查录音权限与语音识别服务"
            }
        }
        private val LEADING_COMMAND_FILLER = Regex(
            "^(?:(?:现在|马上|立刻|直接|快|赶紧|顺便|再|重新|我想让你|我要你|我想|我要|想去|想|请你|请|帮我先|帮我|给我|麻烦你|麻烦|你能不能|能不能|你能|可以|帮|你|abel|mars|小助手)[\\s,，、：:]*)+",
            RegexOption.IGNORE_CASE,
        )
        private val DEVICE_COMMAND_CORE = Regex(
            "^(?:" +
                "(?:打开|启动|开启|关闭|切换到|切到|点开|点击|长按|滑动|滚动|返回|输入|复制|粘贴|发送|删除|卸载|安装|下载|" +
                "拨打|打电话|发微信|发消息|发短信|发邮件|下单|付款|支付|结账|购买|抢购|点外卖|点一杯|点一份|" +
                "订外卖|订票|订酒店|订机票|订车|打车|导航|设闹钟|定闹钟|设置闹钟|定时|拍照|拍一张|录屏|录音|截图|截屏|" +
                "比价|全网比价|多平台比价|对比价格)" +
                "|(?:给.{1,16})?(?:发微信|发消息|发短信|发邮件|打电话|拨打|转账)" +
                "|(?:在|用|去|到|上|从|把).{1,24}(?:里|中|上|内|平台|软件|应用|App)?(?:打开|查找|搜索|搜一下|搜|查一下|查看|查询|比价|对比|对比一下|找|买|购买|点|订|下单|发送|播放|关注|收藏|加购|加入购物车|评论|点赞|私信|发消息|发微信)" +
                "|(?:搜一下|搜索|查找|找一下|找一[件条双个款副台部张]|挑一[件条双个款副台部张]|买一[件条双个款副台部张]|查一下).{0,32}(?:平台|全网|比价|最便宜|性价比|淘宝|京东|拼多多|美团|抖音|小红书|闲鱼|饿了么|外卖|商品|链接|价格|机票|火车票|酒店|快递|订单|联系人|电话|号码)" +
                "|(?:open|launch|switch to|tap|click|swipe|scroll|type|paste|compare prices|order|buy|call|send|navigate)\\s+" +
                ")",
            RegexOption.IGNORE_CASE,
        )
        private val EXPLICIT_MULTI_STEP_TASK = Regex(
            "打开.{0,12}(?:平台|应用|软件|App)|全网比价|多平台比价|所有平台.{0,8}比价|去.{1,12}比价|" +
                "对比.{0,8}价格|比较.{0,8}价格|比一下价|查一下.{0,12}价格",
            RegexOption.IGNORE_CASE,
        )

        internal fun isDeviceTaskCommand(rawText: String): Boolean {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return false
            val core = LEADING_COMMAND_FILLER.replace(trimmed, "").trim()
            if (core.isEmpty()) return false
            return DEVICE_COMMAND_CORE.containsMatchIn(core) ||
                EXPLICIT_MULTI_STEP_TASK.containsMatchIn(trimmed)
        }
        private val retries = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "v2-cascade-retry").apply { isDaemon = true }
        }
    }
}
