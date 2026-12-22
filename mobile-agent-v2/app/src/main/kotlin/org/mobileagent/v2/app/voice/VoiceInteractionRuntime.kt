package org.mobileagent.v2.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import org.mobileagent.v2.app.ControlTone
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.ElderCareConfirmation
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.LazyStopGuard
import org.mobileagent.v2.app.MarsAutonomyLevel
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.MarsLocalizedCopy
import org.mobileagent.v2.app.Mode1InterventionDecision
import org.mobileagent.v2.app.Mode1InterventionPrompt
import org.mobileagent.v2.app.OverlayVoiceRelayController
import org.mobileagent.v2.app.SteeringSubmission
import org.mobileagent.v2.app.VoiceDeviceTaskDispatcher
import org.mobileagent.v2.app.agent.ScreenDecisionInteraction
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatReadAloud
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.chat.SpeechSummaryGenerator
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.FastBrainRouteContext
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.feedback.FeedbackOutputMode
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.TaskTokenLedger
import org.mobileagent.v2.app.node.DefaultEmbeddedNodeClient
import org.mobileagent.v2.app.orchestration.MarsRootOrchestrator
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationRejection
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.app.orchestration.OrchestrationTask.WebResearch
import org.mobileagent.v2.app.research.HeadlessWebFetcher
import org.mobileagent.v2.app.research.MarsResearchBaseline
import org.mobileagent.v2.app.research.WebPriceResearchRunner
import org.mobileagent.v2.app.research.WebResearchJobs
import org.mobileagent.v2.app.research.WebResearchPlan
import org.mobileagent.v2.app.voice.plugins.AndroidSpeechRecognizerAsrBridge
import org.mobileagent.v2.app.voice.plugins.AndroidTextToSpeechBridge
import org.mobileagent.v2.app.voice.plugins.CascadeVoicePlugin
import org.mobileagent.v2.app.voice.plugins.runSynchronously
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.feedback.FeedbackProfile
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class VoiceToolConfirmationGate(
    val timeoutMillis: Long = 31_000L,
) {
    private val pending = AtomicReference<CompletableFuture<Boolean>?>(null)

    fun install(confirmation: CompletableFuture<Boolean>): CompletableFuture<Boolean> {
        pending.set(confirmation)
        return confirmation
    }

    fun completePendingAsFalse(): Boolean {
        val future = pending.getAndSet(null) ?: return false
        future.complete(false)
        return true
    }

    fun awaitConfirmation(confirmation: CompletableFuture<Boolean>): Boolean {
        install(confirmation)
        return try {
            if (confirmation.isDone) confirmation.getNow(false) else confirmation.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        } finally {
            pending.compareAndSet(confirmation, null)
            confirmation.complete(false)
        }
    }
}

internal object ChatReadAloudPolicy {
    fun canSpeak(
        emergencyKilled: Boolean,
        screenDecisionActive: Boolean,
        voiceAudioActive: Boolean,
        approvalAudioHeld: Boolean,
    ): Boolean = !emergencyKilled && !screenDecisionActive && !voiceAudioActive && !approvalAudioHeld

    fun canSpeakOverlay(
        canRead: Boolean,
        meetingActive: Boolean,
        dictating: Boolean,
        playing: Boolean,
        progressSuppressed: Boolean,
    ): Boolean = canRead && !meetingActive && !dictating && !playing && !progressSuppressed

    fun canListen(
        sessionMatches: Boolean,
        canRead: Boolean,
        canDictateChatUi: Boolean,
        hasMicPermission: Boolean,
    ): Boolean = sessionMatches && canRead && canDictateChatUi && hasMicPermission

    fun canDictate(
        sessionMatches: Boolean,
        canRead: Boolean,
        meetingListening: Boolean,
        canStartDirectDictation: Boolean,
        hasMicPermission: Boolean,
    ): Boolean = sessionMatches && canRead && !meetingListening && canStartDirectDictation && hasMicPermission
}

internal object OverlayVoiceStatePolicy {
    fun effectiveUiState(
        state: OverlayVoiceRelayController.UiState,
        emergencyKilled: Boolean,
    ): OverlayVoiceRelayController.UiState =
        if (emergencyKilled) OverlayVoiceRelayController.UiState() else state
}

internal class VoiceBackgroundTaskDispatchPolicy(
    private val currentGeneration: () -> Any?,
) {
    inner class Session internal constructor(
        private val token: Any,
        private val canStart: () -> Boolean,
    ) {
        fun canContinue(): Boolean = currentGeneration() === token
        fun admit(): Boolean = canStart() && canContinue()

        fun readinessRejection(attempt: () -> VoiceDispatchAttempt): OrchestrationRejection? {
            if (!admit()) return OrchestrationRejection("HALTED_USER_KILL", "任务已取消，未派发。")
            val result = attempt()
            return if (result == VoiceDispatchAttempt.ACCEPTED) null
            else OrchestrationRejection(result.code, result.speechHint)
        }
    }

    fun begin(canStart: () -> Boolean): Session? {
        val generation = currentGeneration() ?: return null
        return Session(generation, canStart)
    }
}

internal class VoiceInteractionRuntime(
    private val appContext: Context,
    private val taskHandler: Handler,
    private val ttsFactory: VoiceTtsBridgeFactory,
    private val voiceSession: () -> VoiceSessionRuntime,
    private val activeChatSessionId: () -> String?,
    private val interactionLocale: (String, String?) -> Locale,
    private val isMode1Running: () -> Boolean,
    private val refreshTaskOverlay: () -> Unit,
    private val refreshChatReadAloud: () -> Unit,
    private val canDictateChatUi: () -> Boolean,
    private val canStartDirectDictationUi: () -> Boolean,
    private val isMeetingListening: () -> Boolean,
    private val isMeetingActive: () -> Boolean,
    private val onChatDictated: (String, String) -> Unit,
    private val onChatDictationError: (String) -> Unit,
    private val fastBrainFirstHopCoordinator: Mode1FastBrainFirstHopCoordinator,
    private val feedbackProfile: () -> FeedbackProfile,
    private val isSystemMutedOrDndNow: () -> Boolean,
    private val tryOfferSteering: (String, String) -> SteeringSubmission?,
    private val onSteeringAccepted: (String) -> Unit,
    private val speechObserve: (String, String?) -> Unit,
    private val runModelIo: (() -> Unit) -> Unit,
    private val screenRiskDecision: (String, String?, () -> Boolean) -> OrchestrationDecision.DirectReply,
    private val appendChatReply: (String, String) -> Unit,
    private val announceScreenRisk: (OrchestrationDecision.DirectReply, Locale, () -> Boolean) -> Unit,
    private val appendVoiceCapabilityCards: (String, List<MarsCapabilityCard>, Boolean?) -> Unit,
    private val exposeDeveloperCapabilities: () -> Boolean,
    private val rememberChatPreference: (String) -> Boolean,
    private val proposeSoulFromUserInput: (String, String) -> Unit,
    private val chatHistory: ChatHistoryStore,
    private val activityBoard: CrossModuleActivityBoard,
    private val fastBrainPrimitiveRouter: FastBrainPrimitiveRouter,
    private val voiceRouteContext: () -> FastBrainRouteContext,
    private val deviceControlRejection: () -> OrchestrationRejection?,
    private val elderCare: () -> Boolean,
    private val recentCareConfirmationMatches: (String, Any) -> Boolean,
    private val confirmCareGoal: (String, () -> Boolean, Boolean, Boolean) -> CompletableFuture<Boolean>,
    private val voiceChannelRejection: (OrchestrationTask, () -> Boolean) -> OrchestrationRejection?,
    private val priceCompareStart: (String, () -> Boolean) -> Boolean,
    private val priceCompareStatusLine: () -> String,
    private val priceComparisonEnabled: () -> Boolean,
    private val configLoad: () -> EncryptedConfigStore.CloudSettings,
    private val budgetGuard: (EncryptedConfigStore.CloudSettings) -> BudgetAndUsageGuard,
    private val webFetcherProvider: () -> HeadlessWebFetcher,
    private val activeTaskSteering: org.mobileagent.v2.app.ActiveTaskSteering,
    private val webResearchExecutor: Executor,
    private val clock: Clock,
    private val webResearchJobs: WebResearchJobs,
    private val embeddedNodeProvider: () -> DefaultEmbeddedNodeClient,
    private val developerToolsEnabled: () -> Boolean,
    private val emitFeedbackCue: (MarsFeedbackCue) -> Unit,
    private val structuredSearch: (String, Int, () -> Boolean) -> List<URI>,
    private val workstationPendingFinalReviewRunId: () -> String?,
    private val workstationConfirmFinalReview: (String) -> Unit,
    private val workstationAgentStateName: () -> String,
    private val effectiveAutonomyLevel: () -> MarsAutonomyLevel,
    private val startVoiceWorkstation: (OrchestrationTask.Workstation, String?, () -> Boolean) -> Boolean,
    private val startVoiceQuantTuning: (String, () -> Boolean, () -> Boolean, String?) -> Boolean,
    private val modelPoolProvider: (() -> ModelPoolConfig)? = null,
) {
    val voiceTaskDispatcher = AtomicReference<VoiceDeviceTaskDispatcher?>(null)
    @Volatile private var taskProgressTts: AndroidTextToSpeechBridge? = null
    private var chatReadAloudTts: AndroidTextToSpeechBridge? = null
    private var overlayRelayTts: AndroidTextToSpeechBridge? = null
    private var overlayRelayAsr: AndroidSpeechRecognizerAsrBridge? = null
    private var overlayAudioFocusRequest: android.media.AudioFocusRequest? = null
    @Volatile private var screenDecisionVoice: Pair<Mode1InterventionPrompt, CascadeVoicePlugin>? = null
    private val toolConfirmationGate = VoiceToolConfirmationGate()
    private val backgroundDispatchPolicy = VoiceBackgroundTaskDispatchPolicy {
        EmergencyStopBus.GLOBAL.dispatchGeneration()
    }

    private val overlayVoiceRelayDelegate = lazy {
        val audioManager = runCatching { appContext.getSystemService(android.media.AudioManager::class.java) }.getOrNull()
        OverlayVoiceRelayController(
            speak = { text, onDone ->
                stopTaskProgressTts()
                stopChatReadAloud()
                val bridge = overlayRelayTts ?: ttsFactory.newTtsBridge(handsFree = true, localOnly = true)
                    .also { overlayRelayTts = it }
                val locale = interactionLocale(text, activeChatSessionId())
                bridge.speakHandsFree(
                    text = text,
                    locale = locale,
                    canSpeak = {
                        !EmergencyStopBus.GLOBAL.isKilled() &&
                            !voiceSession().voiceOrchestrator.isVoiceAudioActive() &&
                            !voiceSession().approvalAudioLeases.isHeld()
                    },
                    onlyIfIdle = false,
                    immediateLocal = true,
                    onFinished = onDone,
                )
            },
            stopSpeech = { overlayRelayTts?.stopImmediately() },
            startListening = { canListen, onSpeechStarted, onPartial, onFinal, onError ->
                val hasMic = appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (!hasMic || EmergencyStopBus.GLOBAL.isKilled() ||
                    voiceSession().voiceOrchestrator.isVoiceAudioActive() ||
                    voiceSession().approvalAudioLeases.isHeld()
                ) {
                    false
                } else {
                    val asr = overlayRelayAsr ?: voiceSession().newAsrBridge(
                        preferOnDevice = false,
                        knownAppAliases = { voiceSession().installedAppAliases() },
                    ).also { overlayRelayAsr = it }
                    asr.startListeningWithResult(
                        canListen = canListen,
                        onPartial = onPartial,
                        onFinal = { rec -> onFinal(rec.text) },
                        onError = onError,
                        onSpeechStarted = onSpeechStarted,
                    )
                }
            },
            stopListening = { overlayRelayAsr?.stopListening() },
            schedule = { delayMs, task ->
                val runnable = Runnable { task() }
                taskHandler.postDelayed(runnable, delayMs)
                runnable
            },
            cancelScheduled = { token ->
                (token as? Runnable)?.let(taskHandler::removeCallbacks)
            },
            requestAudioFocus = {
                if (audioManager != null) {
                    runCatching {
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            val attrs = android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                            val req = android.media.AudioFocusRequest.Builder(
                                android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                            ).setAudioAttributes(attrs).build()
                            overlayAudioFocusRequest = req
                            audioManager.requestAudioFocus(req)
                        } else {
                            @Suppress("DEPRECATION")
                            audioManager.requestAudioFocus(
                                null,
                                android.media.AudioManager.STREAM_MUSIC,
                                android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                            )
                        }
                    }
                }
            },
            abandonAudioFocus = {
                if (audioManager != null) {
                    runCatching {
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            overlayAudioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                            overlayAudioFocusRequest = null
                        } else {
                            @Suppress("DEPRECATION")
                            audioManager.abandonAudioFocus(null)
                        }
                    }
                }
            },
            emergencyKilled = EmergencyStopBus.GLOBAL::isKilled,
            onUiStateChanged = {
                voiceSession().voiceEstopController.onInteractiveVoiceChanged(
                    "overlay",
                    it.state != OverlayVoiceRelayController.State.IDLE,
                )
                refreshTaskOverlay()
            },
            onPartial = { voiceSession().voiceEstopController.onInteractivePartial(it) },
        )
    }

    val overlayVoiceRelay: OverlayVoiceRelayController get() = overlayVoiceRelayDelegate.value

    fun overlayVoiceUiState(): OverlayVoiceRelayController.UiState =
        OverlayVoiceStatePolicy.effectiveUiState(overlayVoiceRelay.currentUiState, EmergencyStopBus.GLOBAL.isKilled())

    fun stopOverlayVoiceRelay() {
        LazyStopGuard.stopIfInitialized(overlayVoiceRelayDelegate) { it.stop() }
    }

    internal fun stopOverlayRelayIo() {
        overlayRelayAsr?.stopListening()
        overlayRelayTts?.stopImmediately()
    }

    fun triggerOverlayMidTaskSteering() {
        if (!isMode1Running() || EmergencyStopBus.GLOBAL.isKilled()) return
        val sessionId = activeChatSessionId()
        overlayVoiceRelay.startMidTaskSteeringRelay(
            onSteerText = { text ->
                if (sessionId != null && tryOfferSteering(sessionId, text) == SteeringSubmission.ACCEPTED) {
                    onSteeringAccepted(sessionId)
                }
            },
            onEmergencyStop = {
                EmergencyStopBus.GLOBAL.triggerKill(EmergencyStopSource.FLOATING_PILL)
            },
        )
    }

    private val chatReadAloud: ChatReadAloud by lazy {
        ChatReadAloud(
            canSpeak = ::canReadChatAloud,
            speak = { text, canSpeak, onRangeStarted, onDone ->
                stopTaskProgressTts()
                val bridge = chatReadAloudTts ?: ttsFactory.newTtsBridge().also { chatReadAloudTts = it }
                bridge.speakBubble(text, canSpeak, onRangeStarted, onDone)
            },
            stopSpeech = { chatReadAloudTts?.stopImmediately() },
            onChanged = refreshChatReadAloud,
            asr = voiceSession().newAsrBridge(preferOnDevice = true),
            dictationAsr = voiceSession().newAsrBridge(sherpaOnly = true),
            canListen = { sessionId ->
                ChatReadAloudPolicy.canListen(
                    sessionMatches = sessionId == activeChatSessionId(),
                    canRead = canReadChatAloud(),
                    canDictateChatUi = canDictateChatUi(),
                    hasMicPermission = appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED,
                )
            },
            canDictate = { sessionId ->
                ChatReadAloudPolicy.canDictate(
                    sessionMatches = sessionId == activeChatSessionId(),
                    canRead = canReadChatAloud(),
                    meetingListening = isMeetingListening(),
                    canStartDirectDictation = canStartDirectDictationUi(),
                    hasMicPermission = appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED,
                )
            },
            schedule = { delay, block -> taskHandler.postDelayed({ block() }, delay) },
            nowMs = SystemClock::elapsedRealtime,
            onDictated = { sessionId, text -> onChatDictated(sessionId, text) },
            onDictationError = { error -> onChatDictationError(error) },
            summaryGenerator = SpeechSummaryGenerator.cloud(
                config = configLoad,
                modelPool = modelPoolProvider,
                clock = clock,
                emergencyStopBus = EmergencyStopBus.GLOBAL,
            ),
            summaryExecutor = { task -> runModelIo(task) },
            deliverToMain = { task -> taskHandler.post { task() } },
            isEmergencyKilled = EmergencyStopBus.GLOBAL::isKilled,
        )
    }

    internal fun speakOverlayText(text: String): Boolean {
        fun available() = ChatReadAloudPolicy.canSpeakOverlay(
            canRead = canReadChatAloud(),
            meetingActive = isMeetingActive(),
            dictating = isChatDictating,
            playing = playingChatItem != null,
            progressSuppressed = voiceSession().progressTtsSuppressed,
        )
        if (!available() || text.isBlank()) return false
        progressBridge().speakHandsFree(text, Locale.SIMPLIFIED_CHINESE, ::available, immediateLocal = true) {}
        return true
    }

    fun canReadChatAloud(): Boolean = ChatReadAloudPolicy.canSpeak(
        emergencyKilled = EmergencyStopBus.GLOBAL.isKilled(),
        screenDecisionActive = screenDecisionVoice != null,
        voiceAudioActive = voiceSession().voiceOrchestrator.isVoiceAudioActive(),
        approvalAudioHeld = voiceSession().approvalAudioLeases.isHeld(),
    )

    val playingChatItem: ChatReadAloud.Item? get() = chatReadAloud.playing
    val isChatDictating: Boolean get() = chatReadAloud.dictating
    val chatDictationStatusHint: String? get() = chatReadAloud.dictationStatusHint

    fun isChatDictationModelReady(): Boolean = voiceSession().sherpaOnnxAsrEngine.isReady()

    fun toggleChatDictation(sessionId: String): Boolean {
        var started = false
        taskHandler.runSynchronously {
            if (sessionId == activeChatSessionId()) started = chatReadAloud.toggleDictation(sessionId)
        }
        return started
    }

    fun toggleChatReadAloud(item: ChatReadAloud.Item) {
        if (item.sessionId == activeChatSessionId()) chatReadAloud.toggle(item)
    }

    fun stopChatReadAloud() = taskHandler.runSynchronously(chatReadAloud::stop)

    fun speakScreenDecisionProposal(
        prompt: Mode1InterventionPrompt,
        decision: ScreenDecisionInteraction.Pending,
        locale: Locale,
        tone: ControlTone,
        isCurrent: () -> Boolean,
        onAnswer: (Mode1InterventionDecision.ClarificationAnswer) -> Unit,
    ) {
        taskHandler.post {
            if (!isCurrent() || voiceSession().voiceOrchestrator.isVoiceAudioActive() ||
                voiceSession().approvalAudioLeases.isHeld()
            ) return@post
            stopScreenDecisionSpeech()
            stopTaskProgressTts()
            stopChatReadAloud()
            val plugin = CascadeVoicePlugin(
                firstHopCoordinator = fastBrainFirstHopCoordinator,
                asrBridge = voiceSession().newAsrBridge(preferOnDevice = true),
                ttsBridge = voiceSession().newTtsBridge(handsFree = true),
                interactionLocale = { interactionLocale(it, activeChatSessionId()) },
                emergencyKilled = EmergencyStopBus.GLOBAL::isKilled,
                scheduleRetry = { delay, block -> taskHandler.postDelayed({ block() }, delay) },
            )
            screenDecisionVoice = prompt to plugin
            val baseQuestion = if (locale.language in setOf("zh", "cmn", "yue")) {
                decision.proposal.spokenQuestion
            } else {
                decision.request.question
            }
            val question = MarsLocalizedCopy.clarification(baseQuestion, locale, tone)
            val started = plugin.speakScreenDecisionProposal(
                decision.proposal.copy(spokenQuestion = question),
                onStandaloneFinished = {
                    if (screenDecisionVoice?.second === plugin) screenDecisionVoice = null
                },
                locale = locale,
            ) { text ->
                if (isCurrent()) decision.voiceAnswer(text)?.let(onAnswer)
            }
            if (!started) stopScreenDecisionSpeech()
        }
    }

    fun stopScreenDecisionSpeech(prompt: Mode1InterventionPrompt) {
        taskHandler.post {
            if (screenDecisionVoice?.first === prompt) stopScreenDecisionSpeech()
        }
    }

    internal fun stopScreenDecisionSpeech() = taskHandler.runSynchronously {
        val plugin = screenDecisionVoice?.second
        screenDecisionVoice = null
        plugin?.disconnect("screen_decision_cancelled")
    }

    fun speakTaskProgress(
        kind: VoicePromptPolicy.Kind,
        text: String,
        options: List<String>,
        locale: Locale,
        preformatted: Boolean,
        immediateLocal: Boolean,
        canSpeak: () -> Boolean,
    ) {
        if (EmergencyStopBus.GLOBAL.isKilled() || voiceSession().approvalAudioLeases.isHeld() ||
            voiceSession().progressTtsSuppressed || !canSpeak()
        ) return
        val speech = if (preformatted) text else VoicePromptPolicy.text(kind, text, options, locale) ?: return
        val bridge = progressBridge()
        val audioAvailable = {
            !EmergencyStopBus.GLOBAL.isKilled() && screenDecisionVoice == null &&
                chatReadAloud.sessionId == null && canSpeak()
        }
        bridge.speakHandsFree(speech, locale, audioAvailable, onlyIfIdle = kind == VoicePromptPolicy.Kind.MILESTONE,
            immediateLocal = immediateLocal)
    }

    private fun progressBridge(): AndroidTextToSpeechBridge = taskProgressTts ?: synchronized(this) {
        taskProgressTts ?: ttsFactory.newTtsBridge().also { taskProgressTts = it }
    }

    internal fun prepareProgressTts() {
        progressBridge().prepareLocal()
    }

    internal fun stopTaskMilestone() = taskProgressTts?.stopIdleSpeech()

    internal fun canSpeakTaskMilestone(): Boolean = canSpeakCheckout() && !isSystemMutedOrDndNow()

    fun stopTaskProgressTts() {
        taskProgressTts?.stopImmediately()
    }

    internal fun speakProgressHandsFree(
        message: String,
        locale: Locale,
        canSpeak: () -> Boolean,
        immediateLocal: Boolean,
    ) {
        progressBridge().speakHandsFree(message, locale, canSpeak, immediateLocal = immediateLocal)
    }
    internal fun announceScreenRiskSpeech(
        message: String,
        locale: Locale,
        canSpeak: () -> Boolean,
        immediateLocal: Boolean,
        onDone: () -> Unit,
    ) {
        progressBridge().speakHandsFree(message, locale, canSpeak, immediateLocal = immediateLocal) { onDone() }
    }

    internal fun chatReadAloudSessionId(): String? = chatReadAloud.sessionId

    fun canSpeakCheckout(): Boolean {
        val voice = voiceSession().voiceOrchestrator.currentUiState()
        return FeedbackOutputMode.fromProfile(feedbackProfile()) == FeedbackOutputMode.FULL && !voice.isMuted &&
            !voiceSession().voiceOrchestrator.isVoiceAudioActive() && !voiceSession().approvalAudioLeases.isHeld()
    }

    fun recordVoiceUserInput(sessionId: String, text: String, engine: VoiceEngineKind): String? {
        if (EmergencyStopBus.GLOBAL.isKilled()) return null
        speechObserve(text, sessionId)
        if (engine != VoiceEngineKind.CASCADE_FALLBACK) {
            if (org.mobileagent.v2.app.orchestration.SemanticIntentRouter.isScreenRiskRequest(text)) {
                val current = {
                    voiceSession().voiceOrchestrator.currentChatSessionId() == sessionId &&
                        !EmergencyStopBus.GLOBAL.isKilled()
                }
                runModelIo {
                    if (current()) {
                        val decision = screenRiskDecision(text, sessionId, current)
                        if (current()) {
                            appendChatReply(sessionId, decision.reply)
                            announceScreenRisk(decision, interactionLocale(text, sessionId), current)
                        }
                    }
                }
                return null
            }
            if (MarsRootOrchestrator.isRecentActivityFollowUp(text) && activityBoard.recent().isNotEmpty()) return null
            val marsComparison = WebResearchPlan.isMarsComparison(text)
            val cards = if (marsComparison) emptyList() else MarsRootOrchestrator.recallCards(text)
            if (cards.isNotEmpty()) {
                if (!exposeDeveloperCapabilities()) return MarsExperienceMode.TOOLS_UNAVAILABLE
                appendVoiceCapabilityCards(sessionId, cards, true)
                return "已在对话中显示相关入口。"
            }
            when (val decision = MarsRootOrchestrator.routeSupplement(
                sessionId, text, EmergencyStopBus.GLOBAL, tryOfferSteering,
            )) {
                is OrchestrationDecision.DirectReply -> {
                    appendChatReply(sessionId, decision.reply)
                    return decision.reply
                }
                is OrchestrationDecision.Blocked -> return decision.message
                else -> if (rememberChatPreference(text)) return "已记住这项偏好。"
            }
            if (marsComparison) {
                val currentCall = {
                    voiceSession().voiceOrchestrator.currentChatSessionId() == sessionId &&
                        !EmergencyStopBus.GLOBAL.isKilled()
                }
                if (!currentCall()) return null
                val plan = WebResearchPlan(text, productPrice = false)
                if (plan.canReuseMarsEvidence && chatHistory.webResearchContext(sessionId) != null) return null
                if (plan.localOnly) {
                    appendChatReply(sessionId, MarsResearchBaseline.summary())
                    return "已把 Mars 架构资料写入会话。"
                }
                val task = WebResearch(text, sessionId, productPrice = false)
                return startVoiceBackgroundTask(task, currentCall)?.message ?: "正在后台查找同类方案的公开资料。"
            }
        }
        proposeSoulFromUserInput(sessionId, text)
        return null
    }

    fun admitVoiceDeviceTool(goal: String, crossApp: Boolean, current: () -> Boolean): OrchestrationRejection? {
        val controlsAnApp = crossApp || fastBrainPrimitiveRouter.requiresAppControl(goal, voiceRouteContext())
        if (controlsAnApp) deviceControlRejection()?.let { return it }
        if (!elderCare() || (!controlsAnApp && !ElderCareConfirmation.containsKeyField(goal))) return null
        val generation = EmergencyStopBus.GLOBAL.dispatchGeneration()
        if (generation != null && recentCareConfirmationMatches(goal, generation)) return null
        val voiceState = voiceSession().voiceOrchestrator.currentUiState()
        val voiceReplySafe = !voiceState.isActive || voiceState.activeEngine == VoiceEngineKind.CASCADE_FALLBACK
        val audible = { current() && !voiceSession().voiceOrchestrator.currentUiState().isMuted }
        val confirmation = confirmCareGoal(goal, audible, true, voiceReplySafe)
        val accepted = toolConfirmationGate.awaitConfirmation(confirmation)
        return if (accepted && current()) null else
            OrchestrationRejection("CAREFUL_CONFIRMATION_REQUIRED", "这一步还没确认。请看屏幕，或把要做的事再说一遍。")
    }

    fun cancelPendingVoiceToolConfirmation(): Boolean = toolConfirmationGate.completePendingAsFalse()

    fun startVoiceBackgroundTask(
        task: OrchestrationTask,
        canStart: () -> Boolean,
        sessionId: String? = activeChatSessionId(),
        onFinished: (String) -> Unit = {},
    ): OrchestrationRejection? {
        val session = backgroundDispatchPolicy.begin(canStart)
            ?: return OrchestrationRejection("HALTED_USER_KILL", "任务已取消，未派发。")
        val canContinue = session::canContinue
        val admit = session::admit
        voiceChannelRejection(task, admit)?.let { return it }
        val started = when (task) {
            is OrchestrationTask.PriceCompare -> priceCompareStart(task.query) {
                admit() && priceComparisonEnabled()
            }
            is OrchestrationTask.WebResearch -> {
                val researchSessionId = task.sessionId ?: return OrchestrationRejection("CHAT_SESSION_UNAVAILABLE", "当前会话未就绪。")
                val settings = configLoad()
                val key = settings.apiKey ?: return OrchestrationRejection("TASK_MODEL_UNCONFIGURED", "网页研究模型未就绪。")
                if (settings.cascadeModel.isBlank()) return OrchestrationRejection("TASK_MODEL_UNCONFIGURED", "网页研究模型未就绪。")
                val guard = budgetGuard(settings)
                val taskId = UUID.randomUUID().toString()
                val tokenLedger = TaskTokenLedger()
                val researchEffort = org.mobileagent.v2.app.ReasoningEffort.resolveForBackgroundTask(
                    settings.reasoningEffort,
                    org.mobileagent.v2.app.BackgroundReasoningMode.WEB_RESEARCH,
                )
                MarsDiagLog.llmEffortRoute(
                    task = "web_research",
                    configured = settings.reasoningEffort,
                    effective = researchEffort,
                )
                val progress = ChatMessage(
                    taskId, researchSessionId, ChatRole.ASSISTANT, ChatMessageKind.WEB_RESEARCH_PROGRESS,
                    "后台公开资料检索中 · 思考 ${researchEffort.displayLabel}", null, System.currentTimeMillis(),
                    isStreaming = true,
                )
                fun researchBackend(
                    plan: WebResearchPlan,
                    evidence: List<org.mobileagent.v2.app.research.WebResearchEvidence>,
                    blocked: Int,
                    stillRunning: () -> Boolean,
                    onTextDelta: ((String) -> Unit)?,
                    onReasoningDelta: ((String) -> Unit)?,
                ): SlowBrainBackend = org.mobileagent.v2.app.HttpsCloudSlowBrain(
                    endpointUrl = settings.baseUrl,
                    model = settings.cascadeModel,
                    apiKey = key,
                    clock = clock,
                    reasoningEffort = researchEffort,
                    emergencyKilled = { !stillRunning() },
                    canRetryAfterUsage = { false },
                    emergencyStopBus = EmergencyStopBus.GLOBAL,
                    onUsageSnapshot = { usage ->
                        val total = tokenLedger.add(usage)
                        webResearchJobs.updateUsage(taskId, total)
                    },
                ).webResearchBackend(plan, evidence, blocked, onTextDelta, onReasoningDelta)
                val runner = WebPriceResearchRunner(
                    webFetcherProvider(), chatHistory, activeTaskSteering, webResearchExecutor, clock, guard,
                    reasoningEffortLabel = researchEffort.displayLabel,
                    onStreamProgress = { text -> webResearchJobs.updateProgress(taskId, text) },
                    budgetStopMessage = settings.taskTokenBudgetTier::stopMessageFor,
                    embeddedNode = embeddedNodeProvider(),
                    developerMode = developerToolsEnabled,
                    activityBoard = activityBoard,
                    interactionLocale = { text, sid -> interactionLocale(text, sid) },
                    structuredSearch = structuredSearch,
                    backendFactory = { plan, evidence, blocked, stillRunning ->
                        researchBackend(plan, evidence, blocked, stillRunning, null, null)
                    },
                    streamingBackendFactory = { plan, evidence, blocked, stillRunning, onText, onReasoning ->
                        researchBackend(plan, evidence, blocked, stillRunning, onText, onReasoning)
                    },
                )
                webResearchJobs.track(progress) { finish ->
                    runner.start(
                        researchSessionId, task.query, admit, canContinue, taskId, tokenLedger,
                        productPrice = task.productPrice,
                        onFinished = { summary ->
                            finish()
                            if (canContinue()) emitFeedbackCue(MarsFeedbackCue.TASK_COMPLETE)
                            onFinished(summary)
                        },
                    )
                }
            }
            is OrchestrationTask.Workstation -> {
                val prevPending = workstationPendingFinalReviewRunId()
                if (prevPending != null && effectiveAutonomyLevel() != MarsAutonomyLevel.SUPERVISED) {
                    workstationConfirmFinalReview(prevPending)
                }
                startVoiceWorkstation(task, sessionId, admit)
            }
            is OrchestrationTask.Quant -> startVoiceQuantTuning(task.goal, admit, canContinue, sessionId)
            is OrchestrationTask.Mode1 -> false
        }
        if (started) return null
        return voiceChannelRejection(task, admit) ?: when (task) {
            is OrchestrationTask.PriceCompare -> OrchestrationRejection(
                "PRICE_COMPARE_NOT_STARTED", priceCompareStatusLine(),
            )
            is OrchestrationTask.Workstation -> {
                val state = workstationAgentStateName()
                Log.w("V2Orchestrator", "TASK_NOT_STARTED route=WORKSTATION state=$state")
                OrchestrationRejection(
                    "TASK_NOT_STARTED", "工作站启动被拒绝（状态：$state），请处理当前任务状态后重试。",
                )
            }
            else -> OrchestrationRejection("TASK_NOT_STARTED", "后台任务未能启动，请稍后再试。")
        }
    }
}
