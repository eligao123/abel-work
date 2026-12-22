package org.mobileagent.v2.app.voice

import android.content.Context
import android.os.Handler
import org.mobileagent.v2.app.ControlTone
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.LocalAsrReleasePolicy
import org.mobileagent.v2.app.LocalAsrWarmupLatch
import org.mobileagent.v2.app.LocalAsrWarmupPolicy
import org.mobileagent.v2.app.LocalAsrWarmupTrigger
import org.mobileagent.v2.app.MarsAutonomyLevel
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.MarsLocalizedCopy
import org.mobileagent.v2.app.MarsLocalizedCopy.Line
import org.mobileagent.v2.app.PersonaConfiguration
import org.mobileagent.v2.app.PersonaConfigurationSnapshot
import org.mobileagent.v2.app.PersonaPreference
import org.mobileagent.v2.app.ScreenRiskInspector
import org.mobileagent.v2.app.SteeringSubmission
import org.mobileagent.v2.app.TaskRunResult
import org.mobileagent.v2.app.VoiceDeviceTaskDispatcher
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.SoulDocumentStore
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.fastbrain.FastBrainRouteContext
import org.mobileagent.v2.app.fastbrain.FirstHopPlan
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.fastbrain.SqliteFastBrainCatalogStore
import org.mobileagent.v2.app.location.UserLocationProvider
import org.mobileagent.v2.app.model.ModelPoolRouter
import org.mobileagent.v2.app.orchestration.CloudSemanticIntentRouter
import org.mobileagent.v2.app.orchestration.IntentClarifier
import org.mobileagent.v2.app.orchestration.MarsRootOrchestrator
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationRejection
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.app.orchestration.SemanticRouteContext
import org.mobileagent.v2.app.orchestration.withLocationContext
import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.research.WebResearchContext
import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.tool.approval.voice.ApprovalAudioCaptureLeaseCoordinator
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceActivityBridge
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceCancellation
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceModels
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceRejection
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceSessionRegistry
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceSpeakerModel
import org.mobileagent.v2.app.tool.approval.voice.AndroidApprovalAudioCapture
import org.mobileagent.v2.app.tool.approval.voice.SherpaApprovalVoiceInference
import org.mobileagent.v2.app.tool.approval.voice.VoiceEnrollmentController
import org.mobileagent.v2.app.tool.approval.voice.VoiceEnrollmentSpeakerPort
import org.mobileagent.v2.app.tool.approval.voice.VoiceEnrollmentTextPort
import org.mobileagent.v2.app.tool.approval.voice.VoiceTemplateStore
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.input.OfflineAsrRoutingMode
import org.mobileagent.v2.app.variant.ResolvedVariant
import org.mobileagent.v2.app.variant.VariantSessionController
import org.mobileagent.v2.app.voice.plugins.AndroidSpeechRecognizerAsrBridge
import org.mobileagent.v2.app.voice.plugins.AndroidTextToSpeechBridge
import org.mobileagent.v2.app.voice.plugins.AsrTextPostProcessor
import org.mobileagent.v2.app.voice.plugins.CascadeRecognition
import org.mobileagent.v2.app.voice.plugins.CascadeVoicePlugin
import org.mobileagent.v2.app.voice.plugins.ExternalTtsProvider
import org.mobileagent.v2.app.voice.plugins.GeminiLiveVoicePlugin
import org.mobileagent.v2.app.voice.plugins.MarsSpeechPreferences
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackManager
import org.mobileagent.v2.app.voice.plugins.OpenAiRealtimeVoicePlugin
import org.mobileagent.v2.app.voice.plugins.SherpaOnnxAsrEngine
import org.mobileagent.v2.app.voice.plugins.SystemTtsVoice
import org.mobileagent.v2.app.voice.plugins.TtsVoiceBinding
import org.mobileagent.v2.app.voice.plugins.runSynchronously
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.feedback.FeedbackEvent
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import org.mobileagent.v2.spi.voice.VoiceSessionEvent
import org.mobileagent.v2.spi.voice.VoiceSessionState
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class VoiceConversationTurn(
    val sessionId: String?,
    val conversationTaskId: String,
    val text: String,
    val isCurrent: () -> Boolean,
    val onDelta: (String) -> Unit,
    val attachment: ChatAttachment?,
)

internal data class VoiceVariantConversationTurn(
    val sessionId: String?,
    val conversationTaskId: String,
    val text: String,
    val resolvedVariant: ResolvedVariant,
    val isCurrent: () -> Boolean,
    val onDelta: (String) -> Unit,
    val attachment: ChatAttachment?,
)

internal class VoiceSessionLifecyclePolicy(
    private val emergencyKilled: () -> Boolean,
    private val cloudPreferred: () -> Boolean,
    private val engineReady: () -> Boolean,
    private val engineInitialized: () -> Boolean,
    private val voiceActive: () -> Boolean,
    private val dictationActive: () -> Boolean,
    private val meetingActive: () -> Boolean,
    private val approvalActive: () -> Boolean,
    private val elderCare: () -> Boolean,
    private val warmUpEngine: (Boolean) -> Unit,
    private val releaseModel: () -> Unit,
    private val runIo: (() -> Unit) -> Unit,
) {
    private val warmupRequested = LocalAsrWarmupLatch()
    private val releaseScheduled = AtomicBoolean(false)

    fun warmUpIfPreferred(trigger: LocalAsrWarmupTrigger) {
        if (trigger == LocalAsrWarmupTrigger.APP_RESUME) return
        if (warmupRequested.isRequested()) return
        val sessionActive = voiceActive() || dictationActive() || meetingActive() || approvalActive()
        val baseEligible = LocalAsrWarmupPolicy.shouldWarmUp(
            trigger = trigger,
            emergencyStopped = emergencyKilled(),
            cloudPreferred = cloudPreferred(),
            localModelReady = true,
            alreadyRequested = warmupRequested.isRequested(),
            sessionActive = sessionActive,
        )
        if (!baseEligible) return
        val localModelReady = runCatching { engineReady() }.getOrDefault(false)
        val shouldWarmUp = LocalAsrWarmupPolicy.shouldWarmUp(
            trigger = trigger,
            emergencyStopped = emergencyKilled(),
            cloudPreferred = false,
            localModelReady = localModelReady,
            alreadyRequested = warmupRequested.isRequested(),
            sessionActive = sessionActive,
        )
        if (!shouldWarmUp || !warmupRequested.tryAcquire()) return
        runCatching { warmUpEngine(elderCare()) }.onFailure { warmupRequested.reset() }
    }

    fun releaseAfterPackMutation() {
        if (!engineInitialized()) {
            warmupRequested.reset()
            return
        }
        runCatching {
            runIo {
                runCatching { releaseModel() }
                warmupRequested.reset()
            }
        }.onFailure { warmupRequested.reset() }
    }

    fun releaseIfNeeded(level: Int) {
        if (!LocalAsrReleasePolicy.shouldRelease(
                level = level,
                voiceActive = voiceActive(),
                dictationActive = dictationActive(),
                meetingActive = meetingActive(),
                approvalActive = approvalActive(),
            )
        ) return
        if (!engineInitialized()) {
            warmupRequested.reset()
            return
        }
        if (!releaseScheduled.compareAndSet(false, true)) return
        runCatching {
            runIo {
                try {
                    runCatching { releaseModel() }
                    warmupRequested.reset()
                } finally {
                    releaseScheduled.set(false)
                }
            }
        }.onFailure {
            releaseScheduled.set(false)
            warmupRequested.reset()
        }
    }
}

internal class VoiceTtsBridgeFactory(
    private val appContext: Context,
    private val speechPreferences: MarsSpeechPreferences,
    private val experience: org.mobileagent.v2.app.MarsExperiencePreferences,
    private val externalTtsProvider: () -> ExternalTtsProvider?,
    private val interactionLocale: (String, String?) -> Locale,
    private val activeChatSessionId: () -> String?,
    private val personaConfigurationSnapshot: () -> PersonaConfigurationSnapshot,
) {
    fun newTtsBridge(
        sessionId: () -> String? = { activeChatSessionId() },
        handsFree: Boolean = false,
        localOnly: Boolean = false,
        onPlaybackActiveChanged: (Boolean) -> Unit = {},
    ): AndroidTextToSpeechBridge = AndroidTextToSpeechBridge(
        appContext,
        fallbackLocale = { interactionLocale("", sessionId()) },
        languageMode = speechPreferences::languageMode,
        voiceBinding = {
            val saved = runCatching(personaConfigurationSnapshot).getOrElse {
                PersonaConfigurationSnapshot(
                    PersonaConfiguration(PersonaPreference.DEFAULT),
                    speechPreferences.languageMode(),
                )
            }
            val voice = experience.mode.configuration(saved).persona.voice
            if (localOnly) voice.localFallback() else voice
        },
        externalProvider = { externalTtsProvider() },
        handsFreeByDefault = handsFree,
        onPlaybackActiveChanged = onPlaybackActiveChanged,
    )
}

internal class VoiceSessionRuntime(
    private val appContext: Context,
    private val clock: Clock,
    private val taskHandler: Handler,
    private val ttsFactory: VoiceTtsBridgeFactory,
    private val elderCare: () -> Boolean,
    private val speechPreferences: MarsSpeechPreferences,
    private val soulDocument: SoulDocumentStore,
    private val config: EncryptedConfigStore,
    private val modelPoolRouter: ModelPoolRouter,
    private val fastBrainFirstHopCoordinator: Mode1FastBrainFirstHopCoordinator,
    private val fastBrainCatalogStore: SqliteFastBrainCatalogStore,
    private val userLocationProvider: UserLocationProvider,
    private val variantSessionController: VariantSessionController,
    private val orderAuditLedgerProvider: () -> OrderAuditLedger,
    private val runIo: (() -> Unit) -> Unit,
    private val runVoiceIo: (() -> Unit) -> Unit,
    private val runAfterVoiceToolReceipt: (Runnable) -> Unit,
    private val voiceTurnExecutor: Executor,
    private val chatHistory: ChatHistoryStore,
    private val chatIoExecutor: Executor,
    private val activeChatSessionId: () -> String?,
    private val interactionLocale: (String, String?) -> Locale,
    private val canSpeakCheckout: () -> Boolean,
    private val setVoiceEstopBadge: (VoiceEstopBadgeState) -> Unit,
    private val isDictationActive: () -> Boolean,
    private val isMeetingListening: () -> Boolean,
    private val onApprovalCaptureRequested: () -> Unit,
    private val notifyHistoryChanged: (String) -> Unit,
    private val accessibilityConnected: () -> Boolean,
    private val emitFeedback: (FeedbackEvent) -> Unit,
    private val beforeVoiceAudioStarts: () -> Unit,
    private val prepareProgressTts: () -> Unit,
    private val stopTaskMilestone: () -> Unit,
    private val cancelPendingVoiceToolConfirmation: () -> Unit,
    private val onVoiceSessionEmergencyKill: (String?) -> Unit,
    private val webResearchSnapshot: (String) -> WebResearchContext.Snapshot?,
    private val promptData: (String?, Set<String>) -> CrossModuleActivityBoard.PromptData?,
    private val conversationPersona: () -> PersonaPreference,
    private val semanticContext: (
        List<VoiceMemoryTurn>, String?, CrossModuleActivityBoard.PromptData?, PersonaPreference,
    ) -> SemanticRouteContext,
    private val recordSemanticRouterErrorAudit: (String, String) -> Unit,
    private val voiceTaskDispatcherProvider: () -> VoiceDeviceTaskDispatcher?,
    private val priceComparisonEnabled: () -> Boolean,
    private val priceCompareStart: (String, () -> Boolean) -> Boolean,
    private val priceCompareStatusLine: () -> String,
    private val recordDeviceFirstHop: (String, FirstHopPlan, String?) -> Unit,
    private val clarificationMemory: (() -> List<VoiceMemoryTurn>) -> IntentClarifier.Memory,
    private val deviceControlRejection: () -> OrchestrationRejection?,
    private val voiceRouteContext: () -> FastBrainRouteContext,
    private val admitVoiceDeviceTool: (String, Boolean, () -> Boolean) -> OrchestrationRejection?,
    private val voiceChannelRejection: (OrchestrationTask, () -> Boolean) -> OrchestrationRejection?,
    private val submitSupplement: (String, String) -> SteeringSubmission?,
    private val rememberPreference: (String) -> Boolean,
    private val screenInspection: (String, String?, () -> Boolean) -> OrchestrationDecision.DirectReply,
    private val exposeDeveloperCapabilities: () -> Boolean,
    private val handlePendingProjectPlan: (String?, String) -> OrchestrationDecision?,
    private val localSentinel: (String) -> OrchestrationDecision.DirectReply?,
    private val autonomyLevelProvider: () -> MarsAutonomyLevel,
    private val hasRecentModuleActivity: () -> Boolean,
    private val confirmCareRecognition: ((CascadeRecognition, () -> Boolean) -> CompletableFuture<Boolean>?)?,
    private val startVoiceBackgroundTask: (OrchestrationTask, () -> Boolean, String?) -> OrchestrationRejection?,
    private val recordVoiceUserInput: (String, String, VoiceEngineKind) -> String?,
    private val genericChatConversation: (VoiceConversationTurn) -> OrchestrationDecision.DirectReply,
    private val variantChatConversation: (VoiceVariantConversationTurn) -> OrchestrationDecision.DirectReply,
    private val appendVoiceCapabilityCards: (String, List<MarsCapabilityCard>) -> Unit,
) {
    val offlineVoicePackManager: OfflineVoicePackManager by lazy {
        OfflineVoicePackManager(appContext) {
            approvalVoiceSessionRegistry.cancelAll(ApprovalVoiceRejection.MODEL_UNAVAILABLE)
            localAsrLifecycle.releaseAfterPackMutation()
        }
    }
    val approvalVoiceSessionRegistry: ApprovalVoiceSessionRegistry = ApprovalVoiceSessionRegistry()
    val voiceTemplateStore: VoiceTemplateStore by lazy {
        VoiceTemplateStore(appContext) { approvalVoiceSessionRegistry.cancelAll() }.also { store ->
            store.verifiedModelProbe = {
                val verified = approvalVoiceModels.acquire { approvalVoiceSessionRegistry.cancelAll() }
                if (verified == null) null else try {
                    approvalVoiceInferenceModel(verified)
                } finally {
                    verified.close()
                }
            }
        }
    }
    val approvalVoiceModels: ApprovalVoiceModels by lazy { ApprovalVoiceModels(offlineVoicePackManager) }
    val approvalAudioLeases: ApprovalAudioCaptureLeaseCoordinator = ApprovalAudioCaptureLeaseCoordinator.PROCESS
    val approvalAudioCapture: AndroidApprovalAudioCapture by lazy {
        AndroidApprovalAudioCapture(appContext, approvalAudioLeases)
    }
    val approvalVoiceActivityBridge: ApprovalVoiceActivityBridge by lazy {
        ApprovalVoiceActivityBridge(
            models = approvalVoiceModels,
            capture = approvalAudioCapture,
            templates = voiceTemplateStore,
            registry = approvalVoiceSessionRegistry,
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            onApprovalCaptureRequested = {
                taskHandler.runSynchronously {
                    onApprovalCaptureRequested()
                    if (isVoiceOrchestratorInitialized()) voiceOrchestrator.stopSession("approval_voice_gate")
                }
            },
        )
    }
    val voiceEnrollmentController: VoiceEnrollmentController by lazy {
        VoiceEnrollmentController(
            capture = approvalAudioCapture,
            text = VoiceEnrollmentTextPort { pcm, cancellation ->
                val verified = approvalVoiceModels.acquire { approvalVoiceSessionRegistry.cancelAll() }
                    ?: return@VoiceEnrollmentTextPort null
                SherpaApprovalVoiceInference(verified).use { inference ->
                    val transcript = inference.transcribe(pcm, cancellation) ?: return@use null
                    CharArray(transcript.length) { transcript[it] }
                }
            },
            speaker = object : VoiceEnrollmentSpeakerPort {
                override fun verifiedModel(): ApprovalVoiceSpeakerModel? {
                    val verified = approvalVoiceModels.acquire { approvalVoiceSessionRegistry.cancelAll() }
                        ?: return null
                    return try {
                        approvalVoiceInferenceModel(verified)
                    } finally {
                        verified.close()
                    }
                }

                override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray? {
                    val verified = approvalVoiceModels.acquire { approvalVoiceSessionRegistry.cancelAll() }
                        ?: return null
                    return SherpaApprovalVoiceInference(verified).use { inference ->
                        inference.extract(pcm, cancellation)
                    }
                }
            },
            templates = voiceTemplateStore,
        )
    }
    private fun approvalVoiceInferenceModel(
        models: org.mobileagent.v2.app.tool.approval.voice.VerifiedApprovalVoiceModels,
    ): ApprovalVoiceSpeakerModel = ApprovalVoiceSpeakerModel(
        org.mobileagent.v2.app.tool.approval.voice.SpeakerThresholdPolicy.CAMPPLUS_V1,
        512,
    )
    private val sherpaOnnxAsrEngineDelegate = lazy {
        SherpaOnnxAsrEngine(
            appContext,
            offlineVoicePackManager,
            EmergencyStopBus.GLOBAL,
            hotwordTermsProvider = ::collectLocalAsrHotwordTerms,
        )
    }
    val sherpaOnnxAsrEngine: SherpaOnnxAsrEngine get() = sherpaOnnxAsrEngineDelegate.value
    val voiceEstopController: TaskVoiceEstopController by lazy {
        TaskVoiceEstopController(
            ledger = orderAuditLedgerProvider(),
            setBadge = setVoiceEstopBadge,
            startGuard = { _, partial, degraded -> sherpaOnnxAsrEngine.startContinuousEstopGuard(partial, degraded) },
            stopGuard = sherpaOnnxAsrEngine::stopContinuousEstopGuard,
            setSuppressProgressTts = { suppressed -> progressTtsSuppressedValue = suppressed },
            onAudit = { fields ->
                MarsDiagLog.asrDegraded(
                    errorCode = fields["trigger_source"] ?: "VOICE_ESTOP",
                    firstNotice = true,
                    kind = "VOICE_ESTOP",
                )
            },
        )
    }
    @Volatile private var progressTtsSuppressedValue = false
    val progressTtsSuppressed: Boolean get() = progressTtsSuppressedValue

    fun installedAppAliases(): Set<String> = buildSet {
        runCatching {
            for (app in fastBrainCatalogStore.listApps()) {
                add(app.displayName)
                addAll(app.normalizedAliases)
            }
        }
    }

    private fun collectLocalAsrHotwordTerms(): List<String> = buildList {
        if (elderCare()) {
            runCatching { soulDocument.familyDictionary().mapTo(this) { it.text } }
        }
        val customRaw = runCatching { offlineVoicePackManager.currentConfig().customCorrectionsRaw }.getOrDefault("")
        if (customRaw.isNotBlank()) {
            addAll(AsrTextPostProcessor.extractTargetTerms(AsrTextPostProcessor.parseCorrectionRules(customRaw)))
        }
        addAll(installedAppAliases())
        addAll(AsrTextPostProcessor.COMMON_COMMAND_TERMS)
    }

    private val localAsrLifecycle = VoiceSessionLifecyclePolicy(
        emergencyKilled = { EmergencyStopBus.GLOBAL.isKilled() },
        cloudPreferred = {
            runCatching { offlineVoicePackManager.currentConfig().routingMode }.getOrNull() != OfflineAsrRoutingMode.LOCAL_FIRST
        },
        engineReady = { sherpaOnnxAsrEngine.isReady() },
        engineInitialized = { sherpaOnnxAsrEngineDelegate.isInitialized() },
        voiceActive = { localAsrVoiceActive() },
        dictationActive = isDictationActive,
        meetingActive = isMeetingListening,
        approvalActive = { approvalAudioLeases.isHeld() },
        elderCare = elderCare,
        warmUpEngine = { sherpaOnnxAsrEngine.warmUpAsync(it) },
        releaseModel = { sherpaOnnxAsrEngine.releaseModel() },
        runIo = runIo,
    )

    fun warmUpLocalAsrIfPreferred(trigger: LocalAsrWarmupTrigger) =
        localAsrLifecycle.warmUpIfPreferred(trigger)

    private fun localAsrVoiceActive(): Boolean = voiceOrchestratorLazy.isInitialized() &&
        (runCatching { voiceOrchestrator.currentUiState().isActive }.getOrDefault(false) ||
            runCatching { voiceOrchestrator.isVoiceAudioActive() }.getOrDefault(false))

    fun releaseLocalAsrModelIfNeeded(level: Int) = localAsrLifecycle.releaseIfNeeded(level)

    fun isVoiceOrchestratorInitialized(): Boolean = voiceOrchestratorLazy.isInitialized()

    fun listSystemVoices(onResult: (List<SystemTtsVoice>) -> Unit) {
        val bridge = newTtsBridge()
        bridge.listSystemVoices(interactionLocale("", activeChatSessionId())) { voices ->
            bridge.shutdown()
            onResult(voices)
        }
    }

    fun newTtsBridge(
        sessionId: () -> String? = { activeChatSessionId() },
        handsFree: Boolean = false,
        localOnly: Boolean = false,
        onPlaybackActiveChanged: (Boolean) -> Unit = {},
    ): AndroidTextToSpeechBridge = ttsFactory.newTtsBridge(sessionId, handsFree, localOnly, onPlaybackActiveChanged)

    private var previewTts: AndroidTextToSpeechBridge? = null

    fun previewPersonaVoice(binding: TtsVoiceBinding, isCurrent: () -> Boolean) {
        previewTts?.shutdown()
        val bridge = newTtsBridge().also { previewTts = it }
        val locale = interactionLocale("", activeChatSessionId())
        bridge.preview(MarsLocalizedCopy.milestone(Line.WORKING, locale, ControlTone.WARM), locale, binding, {
            isCurrent() && !EmergencyStopBus.GLOBAL.isKilled() && canSpeakCheckout()
        }) {
            bridge.shutdown()
            if (previewTts === bridge) previewTts = null
        }
    }

    fun stopPersonaVoicePreview() {
        previewTts?.shutdown()
        previewTts = null
    }

    fun newAsrBridge(
        preferOnDevice: Boolean = false,
        sessionId: () -> String? = { activeChatSessionId() },
        forVoiceCall: Boolean = false,
        sherpaOnly: Boolean = false,
        onAudioLevel: (Float) -> Unit = {},
        knownAppAliases: () -> Set<String> = { emptySet() },
    ): AndroidSpeechRecognizerAsrBridge {
        val care = elderCare()
        return AndroidSpeechRecognizerAsrBridge(
            appContext, preferOnDevice,
            locale = { interactionLocale("", sessionId()) },
            onRecognized = { speechPreferences.observe(it, sessionId()) },
            knownAppAliases = knownAppAliases,
            elderCare = { elderCare() },
            dialectRanking = forVoiceCall,
            familyTerms = if (care && forVoiceCall) {
                runCatching { soulDocument.familyDictionary().map { it.text } }.getOrDefault(emptyList())
            } else emptyList(),
            offlineCapabilityProvider = offlineVoicePackManager,
            localOfflineEngine = sherpaOnnxAsrEngine,
            routingMode = { MarsControlPrefsStore.load(appContext).offlineAsr.routingMode },
            customCorrectionsProvider = { offlineVoicePackManager.currentConfig().customCorrectionsRaw },
            sherpaOnly = sherpaOnly,
            onAudioLevel = onAudioLevel,
        )
    }

    val voiceConfigStore: AndroidEncryptedVoiceConfigStore by lazy {
        AndroidEncryptedVoiceConfigStore(appContext)
    }
    val voiceLedger: VoiceSessionLedger by lazy {
        VoiceSessionLedger()
    }
    val voiceAudioEngine: AndroidFullDuplexAudioEngine by lazy {
        AndroidFullDuplexAudioEngine(appContext, EmergencyStopBus.GLOBAL)
    }
    private val realtimeClarifier = AtomicReference<Pair<VoiceEngineKind, IntentClarifier>?>(null)
    val voiceToolBridge: VoiceToolBridge by lazy {
        VoiceToolBridge(
            firstHopCoordinator = fastBrainFirstHopCoordinator,
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            slowBrainHandler = { request, isCurrentCall ->
                val bound = request.copy(chatSessionId = voiceOrchestrator.currentChatSessionId())
                val attempt = voiceTaskDispatcherProvider()?.dispatch?.invoke(bound, isCurrentCall)
                    ?: VoiceDispatchAttempt.CHANNEL_UNAVAILABLE
                TaskRunResult(
                    "", completed = false, haltedReason = attempt.code, summary = attempt.speechHint,
                )
            },
            priceCompareHandler = { query ->
                check(priceCompareStart(query, priceComparisonEnabled)) {
                    priceCompareStatusLine()
                }
                "已在后台启动「$query」平行比价，请在手机比价黑板查看"
            },
            routeContextProvider = voiceRouteContext,
            priceComparisonEnabled = priceComparisonEnabled,
            conversationContextProvider = { includeWebResearch ->
                val sessionId = voiceOrchestrator.currentChatSessionId()
                val web = if (includeWebResearch) sessionId?.let(webResearchSnapshot) else null
                buildMap {
                    put(PersonaPreference.DATA_LABEL, conversationPersona().expression())
                    promptData(sessionId, web?.messageIds?.toSet().orEmpty())?.let {
                        put(CrossModuleActivityBoard.DATA_NAME, it.text)
                    }
                    web?.let { put("untrusted_evidence", it.text) }
                }
            },
            onDeviceActivity = { goal, plan ->
                recordDeviceFirstHop(goal, plan, voiceOrchestrator.currentChatSessionId())
            },
            clarificationProvider = { source -> realtimeClarifier.get()?.takeIf { it.first == source }?.second },
            clarificationMemory = { clarificationMemory(voiceOrchestrator.conversationMemory::snapshot) },
            interactionLocale = { interactionLocale(it, voiceOrchestrator.currentChatSessionId()) },
            onScreenInspection = { goal, isCurrent ->
                val session = voiceOrchestrator.currentChatSessionId()
                if (session != null && isCurrent()) {
                    MarsLocalizedCopy.screenAdvice(
                        ScreenRiskInspector.Finding.UNAVAILABLE,
                        interactionLocale(goal, session),
                    )
                } else {
                    MarsLocalizedCopy.text(Line.CHANNEL_UNAVAILABLE, interactionLocale(goal, session))
                }
            },
            admitDeviceTool = admitVoiceDeviceTool,
        )
    }

    private val voiceOrchestratorLazy = lazy {
        lateinit var orchRef: VoiceSessionOrchestrator
        orchRef = VoiceSessionOrchestrator(
            audioIo = voiceAudioEngine,
            toolBridge = voiceToolBridge,
            ledger = voiceLedger,
            configStorage = voiceConfigStore,
            engineFactory = { kind ->
                val sessionId = orchRef.currentChatSessionId()
                val webResearch = { sessionId?.let(webResearchSnapshot) }
                val realtimeGuidance = listOf(
                    PersonaPreference.INTERACTION_CORE,
                    VoiceToolBridge.LIVE_CONVERSATION_GUIDANCE,
                ).joinToString("\n")
                realtimeClarifier.set(if (kind == VoiceEngineKind.CASCADE_FALLBACK) null else kind to IntentClarifier())
                val languageMode = speechPreferences.languageMode()
                when (kind) {
                    VoiceEngineKind.GEMINI_LIVE ->
                        GeminiLiveVoicePlugin().withLocationContext(userLocationProvider, realtimeGuidance, languageMode)
                    VoiceEngineKind.OPENAI_REALTIME_COMPAT ->
                        OpenAiRealtimeVoicePlugin().withLocationContext(userLocationProvider, realtimeGuidance, languageMode)
                    VoiceEngineKind.CASCADE_FALLBACK -> {
                        val conversationTaskId = "voice-chat-${UUID.randomUUID()}"
                        val router = CloudSemanticIntentRouter(
                            taskId = conversationTaskId,
                            clock = clock,
                            settingsProvider = config::load,
                            contextProvider = {
                                val web = webResearch()
                                semanticContext(
                                    orchRef.conversationMemory.snapshot(), web?.text,
                                    promptData(sessionId, web?.messageIds?.toSet().orEmpty()), conversationPersona(),
                                )
                            },
                            modelPoolProvider = config::loadModelPool,
                            modelPoolRouter = modelPoolRouter,
                            onHandoff = { emitFeedback(FeedbackEvent.SLOW_BRAIN_HANDOFF) },
                            onRouterError = { code, detail -> recordSemanticRouterErrorAudit(code, detail) },
                        )
                        CascadeVoicePlugin(
                            firstHopCoordinator = fastBrainFirstHopCoordinator,
                            asrBridge = newAsrBridge(
                                sessionId = orchRef::currentChatSessionId,
                                forVoiceCall = true,
                                onAudioLevel = orchRef::onExternalInputLevel,
                            ) {
                                installedAppAliases()
                            },
                            ttsBridge = newTtsBridge(
                                orchRef::currentChatSessionId,
                                onPlaybackActiveChanged = orchRef::onNoPcmTtsPlaybackChanged,
                            ),
                            interactionLocale = { interactionLocale(it, orchRef.currentChatSessionId()) },
                            prepareDeviceTask = { request, isCurrentCall ->
                                val dispatcher = voiceTaskDispatcherProvider()
                                if (deviceControlRejection() != null ||
                                    dispatcher?.readiness?.invoke(request, isCurrentCall) != VoiceDispatchAttempt.ACCEPTED
                                ) {
                                    null
                                } else {
                                    { dispatcher.dispatch(request, isCurrentCall) }
                                }
                            },
                            routeContextProvider = voiceRouteContext,
                            emergencyKilled = EmergencyStopBus.GLOBAL::isKilled,
                            turnExecutor = voiceTurnExecutor,
                            scheduleRetry = { delay, block -> taskHandler.postDelayed({ block() }, delay) },
                            rootOrchestrator = MarsRootOrchestrator(
                                fastBrainFirstHopCoordinator, router, voiceChannelRejection,
                                submitSupplement = submitSupplement,
                                rememberPreference = rememberPreference,
                                priceComparisonEnabled = priceComparisonEnabled,
                                routeAsTextOnly = AuditedNodeChatTool::requestsRemote,
                                userLocationProvider = userLocationProvider,
                                chatConversation = { text, isCurrent, onDelta, attachment ->
                                    genericChatConversation(
                                        VoiceConversationTurn(
                                            sessionId, conversationTaskId, text, isCurrent, onDelta, attachment,
                                        ),
                                    )
                                },
                                hasWebResearch = { webResearch() != null },
                                hasRecentModuleActivity = hasRecentModuleActivity,
                                onDeviceActivity = { goal, plan -> recordDeviceFirstHop(goal, plan, sessionId) },
                                intentClarifier = IntentClarifier(),
                                clarificationMemory = { clarificationMemory(orchRef.conversationMemory::snapshot) },
                                language = { interactionLocale(it, orchRef.currentChatSessionId()) },
                                screenInspection = screenInspection,
                                exposeDeveloperCapabilities = exposeDeveloperCapabilities,
                                handlePendingProjectPlan = handlePendingProjectPlan,
                                localSentinel = localSentinel,
                                autonomyLevelProvider = autonomyLevelProvider,
                                variantSessionController = variantSessionController,
                                variantChatConversation = { text, resolvedVariant, isCurrent, onDelta, attachment ->
                                    variantChatConversation(
                                        VoiceVariantConversationTurn(
                                            sessionId, conversationTaskId, text, resolvedVariant,
                                            isCurrent, onDelta, attachment,
                                        ),
                                    )
                                },
                            ),
                            chatSessionId = orchRef::currentChatSessionId,
                            onCapabilityCards = { sid, cards -> appendVoiceCapabilityCards(sid, cards) },
                            startBackgroundTask = { task, canStart ->
                                startVoiceBackgroundTask(task, canStart, sessionId)
                            },
                            confirmRecognition = confirmCareRecognition,
                        )
                    }
                }
            },
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            foregroundHook = object : VoiceForegroundHook {
                override fun onSessionActive(engineLabel: String, statusText: String) {
                    VoiceSessionForegroundService.onStopRequested = {
                        runVoiceIo { orchRef.stopSession("notification_stop") }
                    }
                    VoiceSessionForegroundService.startOrUpdate(appContext, engineLabel, statusText)
                }

                override fun onSessionStatusChanged(engineLabel: String, statusText: String) {
                    VoiceSessionForegroundService.updateStatus(engineLabel, statusText)
                }

                override fun onSessionStopped() {
                    VoiceSessionForegroundService.stop(appContext)
                }
            },
            toolExecutor = Executor { runAfterVoiceToolReceipt(it) },
            chatHistory = chatHistory,
            historyExecutor = chatIoExecutor,
            onDirectVoiceInput = recordVoiceUserInput,
            accessibilityConnected = accessibilityConnected,
            clock = clock,
            onHistoryChanged = notifyHistoryChanged,
            beforeVoiceAudioStarts = beforeVoiceAudioStarts,
        )
        val micOpen = AtomicBoolean(false)
        orchRef.attachUi(dispatchUi = { it() }) { state ->
            if (state.isMuted) stopTaskMilestone()
            if (!state.isActive || state.isMuted) {
                taskHandler.post {
                    if (!orchRef.currentUiState().isActive || orchRef.currentUiState().isMuted) {
                        cancelPendingVoiceToolConfirmation()
                    }
                }
            }
            val open = state.isActive && !state.isMuted && state.state in setOf(
                VoiceSessionState.LISTENING, VoiceSessionState.THINKING, VoiceSessionState.SPEAKING,
                VoiceSessionState.INTERRUPTED,
            )
            voiceEstopController.onInteractiveVoiceChanged("session", open)
            if (micOpen.getAndSet(open) != open && !EmergencyStopBus.GLOBAL.isKilled()) {
                emitFeedback(if (open) FeedbackEvent.VOICE_MIC_OPEN else FeedbackEvent.VOICE_MIC_CLOSED)
            }
        }
        orchRef.addEventListener { event ->
            when (event) {
                is VoiceSessionEvent.BargeInDetected -> emitFeedback(FeedbackEvent.VOICE_BARGE_IN)
                is VoiceSessionEvent.TranscriptDelta -> if (event.isUser && event.isFinal) {
                    speechPreferences.observe(event.text, orchRef.currentChatSessionId())
                }
                else -> Unit
            }
        }
        prepareProgressTts()
        EmergencyStopBus.GLOBAL.addKillHook {
            onVoiceSessionEmergencyKill(orchRef.currentChatSessionId())
        }
        orchRef
    }

    val voiceOrchestrator: VoiceSessionOrchestrator get() = voiceOrchestratorLazy.value
    internal fun voiceOrchestratorIfInitialized(): VoiceSessionOrchestrator? =
        if (voiceOrchestratorLazy.isInitialized()) voiceOrchestratorLazy.value else null
}

