package org.mobileagent.v2.app

import org.mobileagent.v2.app.capability.HorizonTool
import org.mobileagent.v2.app.chat.WorkbenchRouteGuard
import org.mobileagent.v2.app.remote.AuditedChat
import org.mobileagent.v2.app.screen.ScreenRiskPolicy
import org.mobileagent.v2.app.core.RuntimeServiceRegistry
import org.mobileagent.v2.app.runtime.RuntimeCoreAssembler
import org.mobileagent.v2.app.runtime.RuntimeFeatureAssembler
import org.mobileagent.v2.app.swarm.SwarmTriggerGate
import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.terminal.AuditedNodeChatTurn
import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEngine
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEvent
import org.mobileagent.v2.app.analyst.AnalystCommand
import org.mobileagent.v2.app.agent.DefaultScreenDecisionAdvisor
import org.mobileagent.v2.app.agent.DefaultSubagentCoordinator
import org.mobileagent.v2.app.agent.ScreenDecisionInteraction
import org.mobileagent.v2.app.agent.contracts.NoOpWorldModelHook
import org.mobileagent.v2.app.agent.contracts.WorldModelHook
import org.mobileagent.v2.app.world.SqliteMicroWorldModel
import org.mobileagent.v2.app.acp.AgyAcpBridgeSettings
import org.mobileagent.v2.app.chat.ChatChannel
import org.mobileagent.v2.app.chat.CapabilityCardCodec
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.ChatAttachmentPreview
import org.mobileagent.v2.app.chat.ChatReadAloud
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.chat.tool.LanguageNoteStore
import org.mobileagent.v2.app.model.AgentKeyPoolAllocator
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.swarm.MarsSwarmOrchestrator
import org.mobileagent.v2.app.swarm.SingleTurnDispatchMeta
import org.mobileagent.v2.app.swarm.SwarmRunSummaryCodec
import org.mobileagent.v2.app.variant.ModelPoolVariantFastRouterClient
import org.mobileagent.v2.app.variant.ResolvedVariant
import org.mobileagent.v2.app.variant.VariantSessionController
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.app.trajectory.TrajectoryChannel
import org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType
import org.mobileagent.v2.app.trajectory.TrajectoryOutcome
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.teaching.GuiTeachingBlock
import org.mobileagent.v2.app.memory.LessonObservation
import org.mobileagent.v2.app.memory.LessonScope
import org.mobileagent.v2.app.research.WebResearchContext
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentHashMap
import org.mobileagent.v2.app.chat.TextGenerationTurn
import org.mobileagent.v2.app.fastbrain.DeterministicRuleIntentClassifier
import org.mobileagent.v2.app.fastbrain.FastBrainBootstrapScanner
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.FastBrainRouteContext
import org.mobileagent.v2.app.fastbrain.FirstHopPlan
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.fastbrain.SlowBrainHandoffRequest
import org.mobileagent.v2.app.fastbrain.SqliteFastBrainCatalogStore
import org.mobileagent.v2.app.feedback.AndroidMarsFeedbackEngine
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.funnel.CasExperienceDistiller
import org.mobileagent.v2.app.funnel.FastBrainToolRegistry
import org.mobileagent.v2.app.funnel.LocalEmbeddedModelEngine
import org.mobileagent.v2.app.funnel.LocalIntentSentinel
import org.mobileagent.v2.app.funnel.MarsSelfStatusSnapshot
import org.mobileagent.v2.app.funnel.MarsSelfStorageInspector
import org.mobileagent.v2.app.funnel.OrchestratorBackend
import org.mobileagent.v2.app.funnel.PathwayExecutionMode
import org.mobileagent.v2.app.funnel.SemanticPathwayStore
import org.mobileagent.v2.app.model.ModelDiscoveryService
import org.mobileagent.v2.app.model.ProviderModelSettings
import org.mobileagent.v2.app.orchestration.CloudSemanticIntentRouter
import org.mobileagent.v2.app.orchestration.MarsRootOrchestrator
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationRejection
import org.mobileagent.v2.app.orchestration.OrchestrationRequest
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.app.voice.plugins.TtsVoiceBinding
import org.mobileagent.v2.app.orchestration.SemanticRouteContext
import org.mobileagent.v2.app.rag.HybridMemoryRecallCoordinator
import org.mobileagent.v2.app.rag.PrimaryChatRagRecallHelper
import org.mobileagent.v2.app.quant.CloudStrategyDiffGenerator
import org.mobileagent.v2.app.quant.MkbStreamImporter
import org.mobileagent.v2.app.quant.NativeQuantEngineGateway
import org.mobileagent.v2.app.quant.QuantPanelController
import org.mobileagent.v2.app.quant.StrategyTuningOrchestrator
import org.mobileagent.v2.app.quant.StrategyVersionStore
import org.mobileagent.v2.app.shopping.ParallelPriceCompareRunner
import org.mobileagent.v2.app.shopping.PriceCompareBlackboard
import org.mobileagent.v2.app.shopping.PriceCompareUiController
import org.mobileagent.v2.app.skill.GuiCapabilityDriver
import org.mobileagent.v2.app.skill.GuiSkillRiskGate
import org.mobileagent.v2.app.skill.SqliteSkillRegistryStore
import org.mobileagent.v2.app.skill.WorkstationSkillBridge
import org.mobileagent.v2.app.terminal.CloudWorkstationLlmClient
import org.mobileagent.v2.app.terminal.NativeTerminalEngineGateway
import org.mobileagent.v2.app.terminal.ProjectExecutionBackend
import org.mobileagent.v2.app.terminal.WorkstationBootstrapManager
import org.mobileagent.v2.app.terminal.WorkstationController
import org.mobileagent.v2.app.terminal.WorkstationExecutionMode
import org.mobileagent.v2.app.terminal.WorkstationPlanCardPayload
import org.mobileagent.v2.app.terminal.SemanticRouteRetry
import org.mobileagent.v2.app.terminal.TimelineFailureCopy
import org.mobileagent.v2.app.terminal.RemoteNodeConnectionConfig
import org.mobileagent.v2.app.terminal.RemoteWorkstationQuickOps
import org.mobileagent.v2.app.terminal.RemoteCommandConfirmationState
import org.mobileagent.v2.app.terminal.RemoteCommandConfirmationCard
import org.mobileagent.v2.app.terminal.RemoteAuditedCommandPlanner
import org.mobileagent.v2.app.terminal.RemoteAuditedCommandDrafts
import org.mobileagent.v2.app.terminal.containsRemoteSecret
import org.mobileagent.v2.app.office.MeetingMinutesController
import org.mobileagent.v2.app.terminal.WorkstationSnapshotManager
import org.mobileagent.v2.app.voice.AndroidEncryptedVoiceConfigStore
import org.mobileagent.v2.app.voice.AndroidFullDuplexAudioEngine
import org.mobileagent.v2.app.voice.VoiceDispatchAttempt
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import org.mobileagent.v2.app.voice.VoicePromptPolicy.Kind
import org.mobileagent.v2.app.voice.VoiceSessionLedger
import org.mobileagent.v2.app.voice.VoiceConversationTurn
import org.mobileagent.v2.app.voice.VoiceSessionOrchestrator
import org.mobileagent.v2.app.voice.VoiceVariantConversationTurn
import org.mobileagent.v2.app.voice.VoiceToolBridge
import org.mobileagent.v2.app.voice.VoiceUserSettings
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackManager
import org.mobileagent.v2.app.tool.approval.voice.ApprovalAudioCaptureLeaseCoordinator
import org.mobileagent.v2.app.tool.approval.voice.AndroidApprovalAudioCapture
import org.mobileagent.v2.app.tool.approval.voice.VoiceTemplateStore
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceModels
import org.mobileagent.v2.app.tool.approval.voice.VoiceEnrollmentController
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceSessionRegistry
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceActivityBridge
import org.mobileagent.v2.app.voice.plugins.SherpaOnnxAsrEngine
import org.mobileagent.v2.app.voice.plugins.ExternalTtsProvider
import org.mobileagent.v2.app.voice.plugins.MarsSpeechPreferences
import org.mobileagent.v2.app.voice.plugins.SystemTtsVoice
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.app.order.ControlledOrderFsm
import org.mobileagent.v2.app.order.OrderAuthorizationPolicy
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentClassifier
import org.mobileagent.v2.spi.feedback.FeedbackEvent

internal typealias Mode1LoopPrompt = org.mobileagent.v2.app.mode1.Mode1LoopPrompt
internal typealias Mode1InterventionPrompt = org.mobileagent.v2.app.mode1.Mode1InterventionPrompt
internal typealias Mode1RunState = org.mobileagent.v2.app.mode1.Mode1RunState
internal typealias Mode1TimelineTask = org.mobileagent.v2.app.mode1.Mode1TimelineTask

internal class VoiceDeviceTaskDispatcher(
    val readiness: (SlowBrainHandoffRequest, () -> Boolean) -> VoiceDispatchAttempt,
    val dispatch: (SlowBrainHandoffRequest, () -> Boolean) -> VoiceDispatchAttempt,
)

internal typealias WebResearchJobs = org.mobileagent.v2.app.research.WebResearchJobs

internal const val CAPABILITY_REQUESTED_FIELD = CapabilityCardCodec.CAPABILITY_REQUESTED_FIELD

internal fun encodeTimelineCapabilityCards(cards: List<MarsCapabilityCard>, explicitlyRequested: Boolean): String =
    CapabilityCardCodec.encodeTimelineCapabilityCards(cards, explicitlyRequested)

internal class TaskRuntime private constructor(context: Context) {
    private val appContext = context.applicationContext
    val experience = MarsExperiencePreferences(appContext)
    val elderCare get() = experience.mode == MarsExperienceMode.ELDER_CARE
    val accessibilityHealth = AccessibilityHealthChecker(appContext)
    val speechPreferences = MarsSpeechPreferences(appContext)
    @Volatile
    var externalTtsProvider: ExternalTtsProvider? = null
    val strictBillingPolicy: Boolean get() = experience.mode.strictPolicy

    val mode1 = Mode1RunState()
    val guiLease = GuiExecutionLease(EmergencyStopBus.GLOBAL)
    val taskHandler = Handler(Looper.getMainLooper())
    val subagentCoordinator = DefaultSubagentCoordinator(CoroutineScope(SupervisorJob() + Dispatchers.Default)) {
        taskHandler.post { mode1.activity?.refreshTopBarStatus() }
    }
    /**
     * Process-local micro world model on the shared kernel SQLite store. Preferred over the
     * embedded node hook because the daemon library may not be packaged on every variant.
     */
    internal val microWorldModel: SqliteMicroWorldModel by lazy {
        SqliteMicroWorldModel(serviceRegistry.store)
    }
    private val screenDecisionWorldModel: WorldModelHook by lazy {
        runCatching<WorldModelHook> { microWorldModel }.getOrElse { NoOpWorldModelHook }
    }
    val screenDecisions by lazy {
        ScreenDecisionInteraction(
            DefaultScreenDecisionAdvisor(),
            screenDecisionWorldModel,
        )
    }
    @Volatile
    var activeTab: MainTab = MainTab.CHAT
    @Volatile
    var chatGoalDraft: String = ""
    @Volatile
    var chatAttachmentDraft: ChatAttachment? = null
    var pendingChatAttachment: Any? = null
    private val runtimeCore: RuntimeCoreAssembler by lazy {
        RuntimeCoreAssembler(
            appContext = appContext, experience = experience, accessibilityHealth = accessibilityHealth,
            speechPreferences = speechPreferences, mode1 = mode1, guiLease = guiLease,
            taskHandler = taskHandler, activityBoard = activityBoard,
            externalTtsProvider = { externalTtsProvider }, featureProvider = { runtimeFeatures },
        )
    }
    private val runtimeFeatures: RuntimeFeatureAssembler by lazy {
        RuntimeFeatureAssembler(
            appContext = appContext, experience = experience, speechPreferences = speechPreferences,
            taskHandler = taskHandler, mode1 = mode1, activityBoard = activityBoard, guiLease = guiLease,
            externalTtsProvider = { externalTtsProvider }, coreProvider = { runtimeCore },
            genericChatConversation = ::handleVoiceConversation,
            variantChatConversation = ::handleVoiceVariantConversation,
        )
    }
    private val executorOwner get() = runtimeCore.executorOwner
    private val webResearchExecutor get() = executorOwner.webResearchExecutor
    private val modelIoExecutor get() = executorOwner.modelIoExecutor
    private val clock get() = runtimeCore.clock
    private val userLocationProvider get() = runtimeCore.userLocationProvider
    val modelDiscovery = ModelDiscoveryService()
    private val serviceRegistry get() = runtimeCore.serviceRegistry
    private val securityTooling get() = runtimeCore.securityTooling
    private val lifecycleCoordinator get() = runtimeCore.lifecycleCoordinator
    val chatHistory get() = serviceRegistry.chatHistory
    internal val memoryRuntime get() = runtimeCore.memoryRuntime
    val agentLessonStore get() = memoryRuntime.agentLessonStore
    val agentLessonDistiller get() = memoryRuntime.agentLessonDistiller
    val knowledgeBase get() = memoryRuntime.knowledgeBase
    val soulDocument get() = memoryRuntime.soulDocument
    internal val guiTeachingStore get() = serviceRegistry.guiTeachingStore
    internal val guiTeachingRecorder get() = serviceRegistry.guiTeachingRecorder
    internal fun guiTeachingRecall(goal: String) = serviceRegistry.guiTeachingRecall(goal)
    internal fun cancelTeachingForTask() = serviceRegistry.cancelTeachingForTask()
    internal fun startGuiTeaching(goal: String): GuiTeachingBlock? = serviceRegistry.startGuiTeaching(goal)
    private val officeRuntime get() = runtimeCore.officeRuntime
    val meetingMinutes get() = officeRuntime.meetingMinutes
    val officeWebhook get() = officeRuntime.officeWebhook

    fun savedOfficeWebhookUrl(): String = officeRuntime.savedOfficeWebhookUrl()

    fun saveOfficeWebhookUrl(url: String) = officeRuntime.saveOfficeWebhookUrl(url)

    fun startSilentMeetingCapture(title: String = "会议纪要"): Boolean =
        officeRuntime.startSilentMeetingCapture(title)

    fun finishSilentMeetingCapture(sessionId: String): MeetingMinutesController.MeetingMinutesReport? =
        officeRuntime.finishSilentMeetingCapture(sessionId)
    val offlineVoicePackManager: OfflineVoicePackManager get() = voiceSessionRuntime.offlineVoicePackManager
    val trustedHostConfigStore: org.mobileagent.v2.app.execution.TrustedHostConfigStore get() = serviceRegistry.trustedHostConfigStore
    val remoteJobStore: org.mobileagent.v2.app.execution.FileRemoteJobStore get() = serviceRegistry.remoteJobStore
    var executionToolsInstance: org.mobileagent.v2.app.execution.ExecutionTools
        get() = serviceRegistry.executionToolsInstance
        private set(value) { serviceRegistry.setExecutionToolsInstance(value) }
    val approvalVoiceSessionRegistry: ApprovalVoiceSessionRegistry get() = voiceSessionRuntime.approvalVoiceSessionRegistry
    val voiceTemplateStore: VoiceTemplateStore get() = voiceSessionRuntime.voiceTemplateStore
    val approvalVoiceModels: ApprovalVoiceModels get() = voiceSessionRuntime.approvalVoiceModels
    val approvalAudioLeases: ApprovalAudioCaptureLeaseCoordinator get() = voiceSessionRuntime.approvalAudioLeases
    val approvalAudioCapture: AndroidApprovalAudioCapture get() = voiceSessionRuntime.approvalAudioCapture
    val approvalVoiceActivityBridge: ApprovalVoiceActivityBridge get() = voiceSessionRuntime.approvalVoiceActivityBridge
    val voiceEnrollmentController: VoiceEnrollmentController get() = voiceSessionRuntime.voiceEnrollmentController
    val orderAuditLedger: org.mobileagent.v2.app.order.OrderAuditLedger get() = runtimeCore.orderAuditLedger
    val voiceEstopController: org.mobileagent.v2.app.voice.TaskVoiceEstopController get() = voiceSessionRuntime.voiceEstopController
    val sherpaOnnxAsrEngine: SherpaOnnxAsrEngine get() = voiceSessionRuntime.sherpaOnnxAsrEngine

    fun warmUpLocalAsrIfPreferred(trigger: LocalAsrWarmupTrigger) =
        voiceSessionRuntime.warmUpLocalAsrIfPreferred(trigger)

    val activityBoard = CrossModuleActivityBoard()
    val activeTaskSteering get() = runtimeCore.activeTaskSteering
    private val webResearchJobs get() = runtimeCore.webResearchJobs
    private val assistantJobs get() = runtimeCore.assistantJobs
    internal val timelineRetries get() = runtimeCore.timelineRetries
    private val chatInputCoordinator get() = runtimeCore.chatInputCoordinator
    val activeChatSessionId: String? get() = chatInputCoordinator.activeChatSessionId

    fun activeWebResearchCount(): Int = webResearchJobs.count
    fun isAssistantGenerating(): Boolean = assistantJobs.isNotEmpty()

    private val activeTextTurnLock = Any()
    private val activeTextTurns = ConcurrentHashMap<String, TextGenerationTurn>()

    /**
     * Stops only the in-flight cloud text stream owned by [sessionId], keeping the already-streamed
     * assistant prefix and never touching the global emergency-stop bus.
     */
    fun stopStreamingTextGeneration(sessionId: String): Boolean {
        val turn = synchronized(activeTextTurnLock) { activeTextTurns.remove(sessionId) } ?: return false
        return turn.cancel()
    }

    private fun commitTextTurn(turn: TextGenerationTurn): Boolean {
        synchronized(activeTextTurnLock) {
            if (activeTextTurns[turn.sessionId] === turn) activeTextTurns.remove(turn.sessionId)
        }
        return turn.tryCommit()
    }

    private fun discardTextTurn(turn: TextGenerationTurn): Boolean {
        synchronized(activeTextTurnLock) {
            if (activeTextTurns[turn.sessionId] === turn) activeTextTurns.remove(turn.sessionId)
        }
        return turn.discard()
    }

    fun assistantProgress(sessionId: String): List<ChatMessage> = runtimeCore.assistantProgress(sessionId)

    fun webResearchProgress(sessionId: String): List<ChatMessage> = runtimeCore.webResearchProgress(sessionId)

    fun lessonRecallContext(
        scope: LessonScope,
        appPackage: String? = null,
        queryText: String = "",
        limit: Int = 4,
        charBudget: Int = 1_200,
    ): String = memoryRuntime.lessonRecallContext(scope, appPackage, queryText, limit, charBudget)

    fun hybridMemoryRecall(query: String, topK: Int = HybridMemoryRecallCoordinator.MAX_TOP_K): String =
        memoryRuntime.hybridMemoryRecall(query, topK = topK)

    private val primaryChatRagRecall by lazy {
        PrimaryChatRagRecallHelper(recall = { query, topK -> hybridMemoryRecall(query, topK) })
    }

    val wellnessProfile: org.mobileagent.v2.app.chat.UserWellnessProfileStore by lazy {
        org.mobileagent.v2.app.chat.UserWellnessProfileStore(serviceRegistry.store)
    }
    private val followUpGenerations = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    private fun invalidateFollowUpSuggestions(sessionId: String) {
        followUpGenerations.computeIfAbsent(sessionId) { java.util.concurrent.atomic.AtomicLong(0L) }.incrementAndGet()
    }

    fun acceptWellnessProposal(
        sessionId: String,
        messageId: String,
        proposal: org.mobileagent.v2.app.chat.UserWellnessProfileStore.WellnessProposal,
    ) {
        runChatIo {
            runCatching { wellnessProfile.save(proposal) }
            val updated = runCatching {
                chatHistory.updateMessageCardJson(sessionId, messageId) { old ->
                    org.mobileagent.v2.app.chat.FollowUpSuggestionsCodec.markWellnessProposalAccepted(old)
                }
            }.getOrDefault(false)
            if (updated) notifyTimelineChanged(sessionId)
        }
    }

    private val sessionVisualCache get() = runtimeCore.sessionVisualCache

    private fun combinedRecallMemory(
        lessons: String?,
        query: String,
        hasRecentConversation: Boolean = false,
        wellnessContext: String? = null,
    ): String? {
        val base = listOfNotNull(
            lessons?.takeIf { it.isNotBlank() },
            wellnessContext?.takeIf { it.isNotBlank() },
        ).joinToString("\n").ifBlank { null }
        return primaryChatRagRecall.recallForChat(
            rawQuery = query,
            existingLessonMemory = base,
            hasRecentConversation = hasRecentConversation,
        ).takeIf { it.isNotBlank() }
    }

    fun distillLessonAsync(observation: LessonObservation) = memoryRuntime.distillLessonAsync(observation)

    private fun distillConversationCorrectionAsync(userText: String, reply: String?) {
        if (reply.isNullOrBlank() || !CONVERSATION_CORRECTION_MARKER.containsMatchIn(userText)) return
        distillLessonAsync(
            LessonObservation(
                scope = LessonScope.CHAT,
                triggerText = userText,
                pitfallText = "前次对话处理方式不符合用户纠偏要求",
                resolutionText = "后续优先遵循本轮明确纠偏，并在不确定时先澄清。",
                source = org.mobileagent.v2.app.memory.LessonSource.USER_CORRECTION,
                confidenceScore = 0.72,
            ),
        )
    }

    /** Adds lessons only when recall has a hit; no-hit calls are byte-for-byte pass-through. */
    fun lessonAwareBackend(
        backend: SlowBrainBackend,
        scope: LessonScope,
        queryHint: String = "",
        limit: Int = 4,
        charBudget: Int = 1_000,
    ): SlowBrainBackend = memoryRuntime.lessonAwareBackend(backend, scope, queryHint, limit, charBudget)

    fun publishExecutionTrace(sessionId: String?, event: ExecutionTraceEvent) =
        runtimeCore.publishExecutionTrace(sessionId, event)

    fun liveExecutionTrace(sessionId: String?, engine: ExecutionTraceEngine, runId: String?): List<ExecutionTraceEvent> =
        runtimeCore.liveExecutionTrace(sessionId, engine, runId)

    private fun notifyTimelineChanged(sessionId: String) = runtimeCore.notifyTimelineChanged(sessionId)

    fun releaseEmbeddedNodeIfIdle() = runtimeCore.releaseEmbeddedNodeIfIdle()

    fun cancelActiveForegroundTask(): Boolean = runtimeCore.cancelActiveForegroundTask()

    fun shutdownAllForAppExit(context: Context, disableAccessibility: Boolean, finishTask: () -> Unit, terminateProcess: () -> Unit) =
        lifecycleCoordinator.shutdownAllForAppExit(context, disableAccessibility, finishTask, terminateProcess)

    internal fun effectiveAutonomyLevel(): MarsAutonomyLevel = runtimeCore.effectiveAutonomyLevel()

    private val webFetcher get() = serviceRegistry.webFetcher
    private val workstationWebTools get() = serviceRegistry.workstationWebTools
    val modelPoolRouter get() = serviceRegistry.modelPoolRouter
    val languageNoteStore: LanguageNoteStore get() = serviceRegistry.languageNoteStore
    val chatToolRegistry: ChatToolRegistry get() = serviceRegistry.chatToolRegistry
    val variantFastRouterClient: ModelPoolVariantFastRouterClient get() = serviceRegistry.variantFastRouterClient
    val variantSessionController: VariantSessionController get() = serviceRegistry.variantSessionController
    internal fun loadModelPool(): ModelPoolConfig = serviceRegistry.loadModelPool()
    internal fun saveModelPool(pool: ModelPoolConfig): ModelPoolConfig = serviceRegistry.saveModelPool(pool)

    private fun mergedVariantLessonMemory(goal: String, resolvedVariant: ResolvedVariant?): String? =
        memoryRuntime.mergedVariantLessonMemory(goal, resolvedVariant?.memoryNamespace)

    internal val keyPoolAllocator: AgentKeyPoolAllocator get() = serviceRegistry.keyPoolAllocator
    internal val swarmOrchestrator: MarsSwarmOrchestrator get() = serviceRegistry.swarmOrchestrator
    private val textConversation get() = serviceRegistry.textConversation

    fun refreshAccessibilityBindingState(): AccessibilityHealthChecker.State = accessibilityHealth.state()

    fun accessibilityConnected(): Boolean = runtimeCore.accessibilityConnected()

    fun mode1ExecutionActive(): Boolean = runtimeCore.mode1ExecutionActive()

    fun launcherPackages(): Set<String> = runtimeCore.launcherPackages()

    fun deviceControlRejection(task: OrchestrationTask? = null): OrchestrationRejection? = runtimeCore.deviceControlRejection(task)

    fun changeExperienceMode(next: MarsExperienceMode) = runtimeCore.changeExperienceMode(next)

    fun effectiveVoiceSettings(
        settings: VoiceUserSettings,
        cloud: EncryptedConfigStore.CloudSettings?,
    ): VoiceUserSettings = runtimeCore.effectiveVoiceSettings(settings, cloud)

    private val elderCareRuntime get() = runtimeCore.elderCareRuntime

    val pendingCareConfirmation: ElderCareConfirmation? get() = elderCareRuntime.pendingCareConfirmation
    fun isCareQuickActionVoiceActive(): Boolean = elderCareRuntime.isCareQuickActionVoiceActive()
    fun stopCareQuickActionVoice() = elderCareRuntime.stopCareQuickActionVoice()
    fun confirmCareGoal(
        goal: String, isCurrent: () -> Boolean, requireAudio: Boolean = true, enableVoiceReply: Boolean = true,
    ): CompletableFuture<Boolean> = elderCareRuntime.confirmCareGoal(goal, isCurrent, requireAudio, enableVoiceReply)
    fun startCareQuickActionVoice(
        title: String, question: String, isCurrent: () -> Boolean, onSwitchToText: () -> Unit, onAnswer: (String) -> Unit,
    ) = elderCareRuntime.startCareQuickActionVoice(title, question, isCurrent, onSwitchToText, onAnswer)

    fun interactionLocale(text: String = "", sessionId: String? = activeChatSessionId): Locale =
        speechPreferences.locale(sessionId, text)

    fun listSystemVoices(onResult: (List<SystemTtsVoice>) -> Unit) =
        voiceSessionRuntime.listSystemVoices(onResult)

    fun personaConfigurationSnapshot() = runtimeCore.personaConfigurationSnapshot()

    fun restorePersonaConfiguration(snapshot: PersonaConfigurationSnapshot) =
        runtimeCore.restorePersonaConfiguration(snapshot)

    fun previewPersonaVoice(binding: TtsVoiceBinding, isCurrent: () -> Boolean) =
        voiceSessionRuntime.previewPersonaVoice(binding, isCurrent)

    fun stopPersonaVoicePreview() = voiceSessionRuntime.stopPersonaVoicePreview()

    private val marketAnalyst get() = chatInputCoordinator.marketAnalyst()

    fun personaImportParser(isCurrent: () -> Boolean) = chatInputCoordinator.personaImportParser(isCurrent)

    private fun completeReadOnly(system: String, data: String, isCurrent: () -> Boolean) =
        chatInputCoordinator.completeReadOnly(system, data, isCurrent)

    private val screenRiskRuntime get() = runtimeCore.screenRiskRuntime

    fun screenRiskWindowId(): Int? = screenRiskRuntime.screenRiskWindowId()

    /** Read-only entry for an explicit screen check. */
    fun inspectScreenRisk(
        sessionId: String = chatSessionId(),
        isCurrent: () -> Boolean = { true },
        previousPage: Boolean = false,
        departingWindowId: Int? = null,
        onResult: (String) -> Unit = {},
    ) = screenRiskRuntime.inspectScreenRisk(sessionId, isCurrent, previousPage, departingWindowId, onResult)

    fun chatSessionId(origin: ChatChannel = ChatChannel.TEXT): String = chatInputCoordinator.chatSessionId(origin)

    fun selectChatSession(sessionId: String?) {
        sessionId?.let(::invalidateFollowUpSuggestions)
        chatInputCoordinator.selectChatSession(sessionId)
    }

    // State is owned by RuntimeServiceRegistry under its dedicated lock; the facade preserves the original API.
    internal fun loadAgyAcp(): AgyAcpBridgeSettings = serviceRegistry.loadAgyAcp()
    internal fun saveAgyAcp(settings: AgyAcpBridgeSettings) = serviceRegistry.saveAgyAcp(settings)
    internal fun releaseAgyAcpChat() = serviceRegistry.releaseAgyAcpChat()
    internal fun submitManualAgyAcp(text: String, sessionId: String): Boolean = serviceRegistry.submitManualAgyAcp(text, sessionId)

    private fun rememberChatPreference(text: String): Boolean = memoryRuntime.rememberChatPreference(text)

    private fun clarificationMemory(history: () -> List<VoiceMemoryTurn>) = memoryRuntime.clarificationMemory(history)

    fun proposeSoulFromUserInput(sessionId: String, text: String) =
        runtimeCore.proposeSoulFromUserInput(sessionId, text)

    fun appendChatReply(
        sessionId: String,
        text: String,
        kind: ChatMessageKind = ChatMessageKind.TEXT,
        usage: TokenUsageSnapshot? = null,
        cardJson: String? = null,
        messageId: String = UUID.randomUUID().toString(),
        role: ChatRole = ChatRole.ASSISTANT,
    ) = chatInputCoordinator.appendChatReply(sessionId, text, kind, usage, cardJson, messageId, role)

    fun appendShellSlashReply(sessionId: String, input: String, reply: String) =
        chatInputCoordinator.appendShellSlashReply(sessionId, input, reply)

    fun executeShellSlashCommand(input: String, command: String, sessionId: String) =
        chatInputCoordinator.executeShellSlashCommand(input, command, sessionId)

    private fun capabilityCardSummary(sessionId: String, decision: OrchestrationDecision, fallback: String): String =
        chatInputCoordinator.capabilityCardSummary(sessionId, decision, fallback)

    fun routeWorkbenchInput(
        text: String,
        sessionId: String,
        isCurrent: () -> Boolean,
        attachment: ChatAttachment? = null,
        screenRiskPreviousPage: Boolean = false,
        screenRiskDepartingWindowId: Int? = null,
        onDispatch: (OrchestrationDecision.Dispatch) -> Unit,
    ) {
        if (!isCurrent()) return
        val turnId = synchronized(this) {
            supersedeAuditedChat(sessionId)
            synchronized(activeTextTurnLock) { activeTextTurns.remove(sessionId)?.discard() }
            Any().also { auditedInput = sessionId to it }
        }
        val routeGuard = WorkbenchRouteGuard(
            sessionId = sessionId,
            turnId = turnId,
            activeSessionId = { activeChatSessionId },
            activeTurn = { auditedInput },
            generation = { EmergencyStopBus.GLOBAL.dispatchGeneration() },
        )
        val currentTextTurn = { routeGuard.isCurrent(isCurrent()) }
        val settings = config.load()
        if (listOf(settings.auditedNodeBearerToken, settings.apiKey).any { containsRemoteSecret(text, it) }) {
            appendChatReply(sessionId, "请求包含受保护的凭据，已拦截。")
            return
        }
        val analystInput = AnalystCommand.matches(text)
        val routeExecutor = if (analystInput) webResearchExecutor else modelIoExecutor
        val clarifier = chatInputCoordinator.clarifierFor(sessionId)
        val id = UUID.randomUUID().toString()
        val userMessageId = UUID.randomUUID().toString()
        val draft = ChatMessage(
            id, sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT,
            "", null, System.currentTimeMillis(), isStreaming = true,
        )
        assistantJobs[id] = draft
        val turn = TextGenerationTurn(
            sessionId = sessionId,
            messageId = id,
            userMessageId = userMessageId,
            userText = text,
            userCardJson = attachment?.let { ChatAttachmentPreview.from(it).encode() },
            createdAtMs = draft.createdAtMs,
            partial = { assistantJobs[id]?.content.orEmpty() },
            onCancel = { partial ->
                if (auditedInput?.second === turnId) auditedInput = null
                val stoppedJob = assistantJobs.remove(id)
                val preserved = partial.ifBlank { stoppedJob?.content.orEmpty() }
                runChatIo {
                    val userPersisted = chatHistory.loadMessages(sessionId, limit = 8).any { it.messageId == userMessageId }
                    if (!userPersisted) {
                        chatHistory.appendMessage(
                            sessionId, ChatRole.USER, ChatMessageKind.TEXT, text,
                            cardJson = attachment?.let { ChatAttachmentPreview.from(it).encode() },
                            createdAtMs = draft.createdAtMs, messageId = userMessageId,
                        )
                    }
                    if (preserved.isNotBlank()) {
                        chatHistory.appendMessage(
                            sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT, preserved,
                            createdAtMs = draft.createdAtMs, messageId = id,
                        )
                    }
                    notifyTimelineChanged(sessionId)
                }
            },
        )
        synchronized(activeTextTurnLock) { activeTextTurns[sessionId] = turn }
        fun updateDraft(transform: (ChatMessage) -> ChatMessage) {
            if (!currentTextTurn() || assistantJobs.computeIfPresent(id) { _, job -> transform(job) } == null) return
            taskHandler.post {
                val host = mode1.activity ?: return@post
                if (!host.isDestroyed() && currentTextTurn()) host.renderLiveConversation(sessionId)
            }
        }
        val progress: (org.mobileagent.v2.app.swarm.SwarmLiveProgress) -> Unit = { snapshot ->
            updateDraft { it.copy(swarmProgress = snapshot) }
        }
        invalidateFollowUpSuggestions(sessionId)
        notifyTimelineChanged(sessionId)
        try {
            routeExecutor.execute routeInput@ {
                try {
                    if (!isCurrent()) return@routeInput
                    if (!analystInput) speechPreferences.observe(text, sessionId)
                    val chunks = StringBuilder()
                    val chatAttentionHistory by lazy {
                        chatHistory.conversationHistoryForChat(sessionId, 12, excludeMessageId = userMessageId, currentUserText = text)
                    }
                    val history by lazy { chatAttentionHistory.turns }
                    val webResearch by lazy { webResearchSnapshot(sessionId) }
                    val activity by lazy {
                        activityBoard.promptData(
                            sessionId = sessionId,
                            coveredWebIds = webResearch?.messageIds.orEmpty(),
                            maxFinishedMode1AgeMs = CrossModuleActivityBoard.DEFAULT_CHAT_MODE1_STALE_MS,
                            suppressFinishedMode1 = CrossModuleActivityBoard.shouldSuppressStaleMode1ForChat(
                                chatAttentionHistory.trailingNonTaskTextTurnsAfterTask,
                                text,
                            ),
                        )
                    }
                    val persona by lazy(::conversationPersona)
                    val navigationGuide by lazy {
                        val preferences = MarsControlPrefsStore.load(appContext)
                        HorizonTool.modelGuide(elderCare, preferences.canUsePriceComparison, preferences.developerToolsEnabled)
                    }
                    val router = MarsRootOrchestrator(
                        fastBrainFirstHopCoordinator,
                        CloudSemanticIntentRouter(
                            taskId = id,
                            clock = clock,
                            settingsProvider = config::load,
                            contextProvider = { semanticContext(history, webResearch?.text, activity, persona, text) },
                            modelPoolProvider = config::loadModelPool,
                            modelPoolRouter = modelPoolRouter,
                            onRouterError = { code, detail -> recordSemanticRouterErrorAudit(code, detail) },
                        ),
                        checkReadiness = { task, canDispatch ->
                            if (task is OrchestrationTask.Mode1 && task.runFastBrainFirstHop) null
                            else voiceChannelRejection(task, canDispatch)
                        },
                        submitSupplement = activeTaskSteering::tryOffer,
                        rememberPreference = ::rememberChatPreference,
                        priceComparisonEnabled = ::priceComparisonEnabled,
                        userLocationProvider = userLocationProvider,
                        routeAsTextOnly = { SwarmTriggerGate.isExplicitCommand(it) || AuditedNodeChatTool.requestsRemote(it) },
                        chatConversation = chat@{ goal, current, onDelta, attached ->
                            if (!currentTextTurn()) throw InterruptedException()
                            val connection = if (attached == null && !elderCare && AuditedNodeChatTool.offerForChat(goal)) remoteConnection() else null
                            if (connection == null && AuditedNodeChatTool.offerForChat(goal)) {
                                return@chat OrchestrationDecision.DirectReply(
                                    "远端受审工作站不可用，请检查节点已启用并完成配置。", zeroToken = true,
                                )
                            }
                            val scope = connection?.let { newAuditedChat(sessionId, it) { current() && currentTextTurn() } }
                            if (scope == null && AuditedNodeChatTool.offerForChat(goal)) {
                                return@chat OrchestrationDecision.DirectReply("远端受审工作站当前不可用，命令未提交。", zeroToken = true)
                            }
                            val kbCtx = runCatching { knowledgeBase.buildPromptContext(goal) }.getOrNull()
                            val mergedResearch = listOfNotNull(webResearch?.text, kbCtx).joinToString("\n\n").ifBlank { null }
                            val lessons = lessonRecallContext(LessonScope.CHAT, queryText = goal, limit = 3, charBudget = 900)
                            val wellnessCtx = runCatching { wellnessProfile.formatPromptContext() }.getOrNull()
                            val combinedLessons = combinedRecallMemory(
                                lessons,
                                goal,
                                hasRecentConversation = history.isNotEmpty(),
                                wellnessContext = wellnessCtx,
                            )
                            val effectiveAttachment = sessionVisualCache.resolveForTurn(
                                sessionId = sessionId,
                                currentAttachment = attached,
                                userText = goal,
                                nowMs = System.currentTimeMillis(),
                            )
                            val reply = try {
                                textConversation.reply(
                                    id, goal, { current() && currentTextTurn() }, history, spokenReply = false, onTextDelta = onDelta, attachment = effectiveAttachment,
                                    onSwarmProgress = progress,
                                    navigationGuide = navigationGuide,
                                    webResearch = mergedResearch, recentModuleActivity = activity, persona = persona,
                                    languageMode = speechPreferences.languageMode(),
                                    lessonMemory = combinedLessons, auditedTurn = scope?.turn,
                                )
                            } finally {
                                if (scope != null && !scope.publishing) dropAuditedChat(sessionId, scope)
                            }
                            recordTrajectory(sessionId, goal, reply.text, reply.failed, reply.swarmSummary, reply.dispatchMeta, pausedForAudit = reply.pausedForAudit)
                            OrchestrationDecision.DirectReply(
                                reply.text,
                                usage = reply.usage,
                                displayUsage = reply.displayUsage,
                                turnFailed = reply.failed,
                                pausedForAudit = reply.pausedForAudit,
                                swarmSummary = reply.swarmSummary,
                            )
                        },
                        hasWebResearch = { webResearch != null },
                        hasRecentModuleActivity = { activity != null },
                        onDeviceActivity = { goal, plan -> recordDeviceFirstHop(goal, plan, sessionId) },
                        intentClarifier = clarifier,
                        clarificationMemory = { clarificationMemory { history } },
                        language = { interactionLocale(it, sessionId) },
                        screenInspection = { goal, session, current ->
                            val excluded = screenRiskExclusionPackages(
                                previousPage = screenRiskPreviousPage,
                                ownPackage = appContext.packageName,
                                launchers = launcherPackages(),
                            )
                            screenRiskRuntime.screenRiskDecision(goal, session, current, excluded, screenRiskDepartingWindowId).also {
                                screenRiskRuntime.announce(it, interactionLocale(goal, session), current)
                            }
                        },
                        exposeDeveloperCapabilities = ::exposeDeveloperCapabilities,
                        handlePendingProjectPlan = ::handlePendingProjectPlan,
                        localSentinel = localIntentSentinel::tryHandle,
                        marketAnalyst = { symbols, current ->
                            val report = marketAnalyst.run(symbols, current)
                            OrchestrationDecision.DirectReply(report.text, zeroToken = report.usage == null, usage = report.usage)
                        },
                        autonomyLevelProvider = ::effectiveAutonomyLevel,
                        variantSessionController = variantSessionController,
                        variantChatConversation = vchat@{ goal, resolvedVariant, current, onDelta, attached ->
                            if (!currentTextTurn()) throw InterruptedException()
                            val needsRemote = !SwarmTriggerGate.isExplicitCommand(goal) && (AuditedNodeChatTool.requestsRemote(goal) ||
                                VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND in resolvedVariant.effectiveTools)
                            val connection = if (attached == null && !elderCare && needsRemote) remoteConnection() else null
                            if (connection == null && AuditedNodeChatTool.offerForChat(goal)) {
                                return@vchat OrchestrationDecision.DirectReply(
                                    "远端受审工作站不可用，请检查节点已启用并完成配置。", zeroToken = true,
                                )
                            }
                            val scope = connection?.let {
                                newAuditedChat(sessionId, it, resolvedVariant.variantId) { current() && currentTextTurn() }
                            }
                            if (scope == null && AuditedNodeChatTool.offerForChat(goal)) {
                                return@vchat OrchestrationDecision.DirectReply("远端受审工作站当前不可用，命令未提交。", zeroToken = true)
                            }
                            val kbCtx = runCatching { knowledgeBase.buildPromptContext(goal) }.getOrNull()
                            val mergedResearch = listOfNotNull(webResearch?.text, kbCtx).joinToString("\n\n").ifBlank { null }
                            val mergedLessons = combinedRecallMemory(mergedVariantLessonMemory(goal, resolvedVariant), goal)
                            val effectiveVariantAttachment = sessionVisualCache.resolveForTurn(
                                sessionId = sessionId,
                                currentAttachment = attached,
                                userText = goal,
                                nowMs = System.currentTimeMillis(),
                            )
                            val reply = try {
                                textConversation.reply(
                                    taskId = id,
                                    utterance = goal,
                                    isCurrentTurn = { current() && currentTextTurn() },
                                    history = history,
                                    spokenReply = false,
                                    onTextDelta = onDelta,
                                    onSwarmProgress = progress,
                                    navigationGuide = navigationGuide,
                                    attachment = effectiveVariantAttachment,
                                    webResearch = mergedResearch,
                                    recentModuleActivity = activity,
                                    persona = persona,
                                    languageMode = speechPreferences.languageMode(),
                                    lessonMemory = mergedLessons,
                                    auditedTurn = scope?.turn,
                                    resolvedVariant = resolvedVariant,
                                    sessionId = sessionId,
                                    publishAuditedPending = scope?.let { s -> { pending -> publishAuditedChat(s, pending) } },
                                )
                            } finally {
                                if (scope != null && !scope.publishing) dropAuditedChat(sessionId, scope)
                            }
                            recordTrajectory(
                                sessionId, goal, reply.text, reply.failed, reply.swarmSummary, reply.dispatchMeta,
                                modelSlot = resolvedVariant.modelSlot, pausedForAudit = reply.pausedForAudit,
                            )
                            OrchestrationDecision.DirectReply(
                                reply.text,
                                usage = reply.usage,
                                displayUsage = reply.displayUsage,
                                turnFailed = reply.failed,
                                pausedForAudit = reply.pausedForAudit,
                                swarmSummary = reply.swarmSummary,
                            )
                        },
                    )
                    val request = OrchestrationRequest(
                        text, voiceRouteContext(), isCurrent, sessionId = sessionId,
                        attachment = attachment,
                        onChatTextDelta = { delta ->
                            if (isCurrent() && chunks.length < 4_000) {
                                chunks.append(delta.take(4_000 - chunks.length))
                                updateDraft { it.copy(content = ChatHistoryStore.clean(chunks.toString())) }
                            }
                        },
                    )
                    val decision = router.routeWorkbenchInput(request) {
                        checkNotNull(chatHistory.appendMessage(
                            sessionId, ChatRole.USER, ChatMessageKind.TEXT, text,
                            cardJson = attachment?.let { ChatAttachmentPreview.from(it).encode() },
                            createdAtMs = draft.createdAtMs, messageId = userMessageId,
                        ))
                        runCatching { chatHistory.autoUpdateTopic(sessionId, userText = text) }
                        notifyTimelineChanged(sessionId)
                    }
                    if (!isCurrent()) return@routeInput
                    if (!commitTextTurn(turn)) return@routeInput
                    val semanticFailure = (decision as? OrchestrationDecision.Blocked)
                        ?.let { TimelineFailureCopy.semantic(it.reasonCode) }
                    val reply = when (decision) {
                        is OrchestrationDecision.DirectReply ->
                            (listOf(decision.reply) + decision.clarificationOptions.map { "• $it" }).joinToString("\n")
                        is OrchestrationDecision.Blocked -> semanticFailure ?: decision.message
                        is OrchestrationDecision.Dispatch -> null
                    }
                    val routeHint = (decision as? OrchestrationDecision.Dispatch)?.route?.name
                    runCatching {
                        chatHistory.autoUpdateTopic(
                            sessionId = sessionId,
                            userText = text,
                            assistantReply = reply,
                            routeHint = routeHint,
                        )
                    }
                    if (!reply.isNullOrBlank()) {
                        val retry = text.trim().takeIf { semanticFailure != null && attachment == null &&
                            it.isNotBlank() && ChatHistoryStore.clean(it) == it }
                        val baseCardJson = (decision as? OrchestrationDecision.DirectReply)?.let { direct ->
                            direct.capabilityCards.takeIf { it.isNotEmpty() }?.let { cards ->
                                encodeTimelineCapabilityCards(cards, explicitlyRequested = direct.zeroToken)
                            }
                        } ?: retry?.let { SemanticRouteRetry(it).encode() }
                        val mergedCardJson = SwarmRunSummaryCodec.encodeIntoCardJson(
                            baseCardJson,
                            (decision as? OrchestrationDecision.DirectReply)?.swarmSummary,
                        )
                        val wellnessProposal = if (!analystInput && decision is OrchestrationDecision.DirectReply && !decision.turnFailed) {
                            runCatching {
                                org.mobileagent.v2.app.chat.WellnessHintExtractor.extractProposal(
                                    text,
                                    wellnessProfile.listActive(),
                                )
                            }.getOrNull()
                        } else {
                            null
                        }
                        val finalCardJson = org.mobileagent.v2.app.chat.FollowUpSuggestionsCodec
                            .encodeWellnessProposal(mergedCardJson, wellnessProposal)
                        val savedText = capabilityCardSummary(sessionId, decision, reply)
                        chatHistory.appendMessage(
                            sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT, savedText,
                            cardJson = finalCardJson,
                            createdAtMs = draft.createdAtMs, usage = decision.displayUsage, messageId = id,
                        )
                        if (org.mobileagent.v2.app.chat.FollowUpSuggestionGenerator.shouldGenerate(
                                userText = text,
                                assistantReply = savedText,
                                turnFailed = (decision as? OrchestrationDecision.DirectReply)?.turnFailed == true,
                                blocked = decision is OrchestrationDecision.Blocked,
                                zeroToken = (decision as? OrchestrationDecision.DirectReply)?.zeroToken == true,
                                emergencyKilled = EmergencyStopBus.GLOBAL.isKilled(),
                            ) && decision is OrchestrationDecision.DirectReply
                        ) {
                            val followUpGen = followUpGenerations
                                .computeIfAbsent(sessionId) { java.util.concurrent.atomic.AtomicLong(0L) }
                                .incrementAndGet()
                            val hasImage = attachment is ChatAttachment.Image
                            val assistantMessageId = id
                            runModelIo {
                                fun stillLatest(): Boolean =
                                    !EmergencyStopBus.GLOBAL.isKilled() &&
                                        activeChatSessionId == sessionId &&
                                        followUpGenerations[sessionId]?.get() == followUpGen
                                if (!stillLatest()) return@runModelIo
                                val suggestions = runCatching {
                                    val pref = runCatching { wellnessProfile.formatPromptContext(120) }.getOrNull()
                                    val (sys, data) = org.mobileagent.v2.app.chat.FollowUpSuggestionGenerator.buildRequest(
                                        userText = text,
                                        assistantReply = savedText,
                                        hasImage = hasImage,
                                        wellnessSummary = pref,
                                    )
                                    val completion = chatInputCoordinator.completeReadOnly(
                                        system = sys,
                                        data = data,
                                        isCurrent = ::stillLatest,
                                        maxTokensOverride = 128,
                                        reasoningEffort = ReasoningEffort.LOW,
                                        timeoutSeconds = 8L,
                                    )
                                    org.mobileagent.v2.app.chat.FollowUpSuggestionGenerator.parseAndSanitize(completion.text)
                                }.getOrElse { emptyList() }
                                if (suggestions.isNotEmpty() && stillLatest()) {
                                    val updated = runCatching {
                                        chatHistory.updateMessageCardJson(sessionId, assistantMessageId) { old ->
                                            org.mobileagent.v2.app.chat.FollowUpSuggestionsCodec.encodeSuggestions(old, suggestions)
                                        }
                                    }.getOrDefault(false)
                                    if (updated) {
                                        runCatching {
                                            android.util.Log.i("V2Chat", "event=CHAT_FOLLOWUP_SUGGESTIONS count=${suggestions.size}")
                                        }
                                        notifyTimelineChanged(sessionId)
                                    }
                                }
                            }
                        }
                    }
                    if (reply != "") distillConversationCorrectionAsync(text, reply)
                    if (decision is OrchestrationDecision.Dispatch) {
                        if (decision.task is OrchestrationTask.WebResearch) assistantJobs.remove(id)
                        onDispatch(decision)
                    }
                    if (reply != "" && !analystInput && attachment == null && decision !is OrchestrationDecision.Blocked &&
                        (decision as? OrchestrationDecision.DirectReply)?.zeroToken != true &&
                        (decision as? OrchestrationDecision.Dispatch)?.task !is OrchestrationTask.WebResearch
                    ) {
                        runCatching { proposeSoulFromUserInput(sessionId, text) }
                    }
                } catch (_: InterruptedException) {
                    discardTextTurn(turn)
                    Thread.currentThread().interrupt()
                } catch (_: Exception) {
                    val stillActive = discardTextTurn(turn)
                    if (stillActive && isCurrent()) appendChatReply(sessionId, "文字回复或任务分流暂不可用，请稍后再试。")
                } finally {
                    discardTextTurn(turn)
                    assistantJobs.remove(id)
                    notifyTimelineChanged(sessionId)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            discardTextTurn(turn)
            assistantJobs.remove(id)
            appendChatReply(sessionId, "文本回复暂时无法调度，请稍后再试。")
            notifyTimelineChanged(sessionId)
        }
    }

    val worldTransitions get() = serviceRegistry.worldTransitions
    val config get() = serviceRegistry.config
    val trajectoryStore get() = runtimeCore.trajectoryStore
    private val trajectoryModule get() = runtimeCore.trajectoryModule
    val trajectoryExporter get() = trajectoryModule.exporter
    val trajectoryCollector get() = trajectoryModule.collector
    val trajectoryFeedbackSink get() = trajectoryModule.feedbackSink

    internal fun trajectoryRuntimeSecrets(): List<String> = runtimeCore.trajectoryRuntimeSecrets()

    internal fun recordTrajectory(
        sessionId: String?, input: String, reply: String, failed: Boolean = false,
        summary: org.mobileagent.v2.app.swarm.SwarmRunSummary? = null,
        dispatchMeta: SingleTurnDispatchMeta? = null,
        modelSlot: org.mobileagent.v2.app.variant.ModelRoleSlot = org.mobileagent.v2.app.variant.ModelRoleSlot.DEFAULT_CHAT,
        channel: TrajectoryChannel = TrajectoryChannel.TEXT,
        pausedForAudit: Boolean = false,
    ) {
        trajectoryModule.recordTrajectory(
            sessionId = sessionId, input = input, reply = reply, failed = failed,
            summary = summary, dispatchMeta = dispatchMeta, modelSlot = modelSlot,
            channel = channel, pausedForAudit = pausedForAudit,
        )
    }

    internal fun submitTrajectoryFeedback(turnId: String, type: TrajectoryFeedbackType, correctedVariantId: String? = null) {
        trajectoryModule.submitFeedback(
            turnId = turnId,
            type = type,
            correctedVariantId = correctedVariantId,
            exists = { trajectoryStore.exists(turnId) },
            isCancelled = { EmergencyStopBus.GLOBAL.isKilled() },
        )
    }

    internal fun submitLatestTrajectoryFeedback(type: TrajectoryFeedbackType, correctedVariantId: String? = null) {
        trajectoryModule.submitLatestFeedback(type, correctedVariantId, existsFor = { turnId -> trajectoryStore.exists(turnId) })
    }

    internal fun recordEdgeScreenTrajectory(
        sessionId: String?, input: String, reply: String, screenJsx: String?,
        secureWindowTouched: Boolean, containsPasswordField: Boolean,
        outcome: TrajectoryOutcome = TrajectoryOutcome.CLEAN_COMPLETION,
    ) {
        trajectoryModule.recordEdgeScreenTrajectory(
            sessionId = sessionId, input = input, reply = reply, screenJsx = screenJsx,
            secureWindowTouched = secureWindowTouched, containsPasswordField = containsPasswordField,
            outcome = outcome,
        )
    }
    internal val autoDiagnosticsReporter get() = feedbackRuntime.autoDiagnosticsReporter
    private val feedbackRuntime get() = runtimeCore.feedbackRuntime
    val feedbackEngine: AndroidMarsFeedbackEngine get() = feedbackRuntime.feedbackEngine
    val haptics: HapticFeedbackSink get() = feedbackRuntime.haptics
    private val voiceSessionRuntime get() = runtimeFeatures.voiceSessionRuntime
    private val voiceInteractionRuntime get() = runtimeFeatures.voiceInteractionRuntime

    val voiceTaskDispatcher: AtomicReference<VoiceDeviceTaskDispatcher?> get() = voiceInteractionRuntime.voiceTaskDispatcher
    val overlayVoiceRelay: OverlayVoiceRelayController get() = voiceInteractionRuntime.overlayVoiceRelay
    fun overlayVoiceUiState(): OverlayVoiceRelayController.UiState = voiceInteractionRuntime.overlayVoiceUiState()
    fun stopOverlayVoiceRelay() = runtimeFeatures.stopOverlayVoiceRelayIfInitialized()
    fun triggerOverlayMidTaskSteering() = voiceInteractionRuntime.triggerOverlayMidTaskSteering()
    internal fun speakOverlayText(text: String): Boolean = voiceInteractionRuntime.speakOverlayText(text)
    fun canReadChatAloud(): Boolean = voiceInteractionRuntime.canReadChatAloud()
    val playingChatItem: ChatReadAloud.Item? get() = voiceInteractionRuntime.playingChatItem
    val isChatDictating: Boolean get() = voiceInteractionRuntime.isChatDictating
    val chatDictationStatusHint: String? get() = voiceInteractionRuntime.chatDictationStatusHint
    fun isChatDictationModelReady(): Boolean = voiceInteractionRuntime.isChatDictationModelReady()
    fun toggleChatDictation(sessionId: String): Boolean = voiceInteractionRuntime.toggleChatDictation(sessionId)
    fun toggleChatReadAloud(item: ChatReadAloud.Item) = voiceInteractionRuntime.toggleChatReadAloud(item)
    fun stopChatReadAloud() = voiceInteractionRuntime.stopChatReadAloud()
    fun speakScreenDecisionProposal(
        prompt: Mode1InterventionPrompt, decision: ScreenDecisionInteraction.Pending, locale: Locale, tone: ControlTone,
        isCurrent: () -> Boolean, onAnswer: (Mode1InterventionDecision.ClarificationAnswer) -> Unit) = voiceInteractionRuntime.speakScreenDecisionProposal(prompt, decision, locale, tone, isCurrent, onAnswer)
    fun stopScreenDecisionSpeech(prompt: Mode1InterventionPrompt) = voiceInteractionRuntime.stopScreenDecisionSpeech(prompt)
    private fun stopScreenDecisionSpeech() = voiceInteractionRuntime.stopScreenDecisionSpeech()
    fun speakTaskProgress(
        kind: Kind, text: String, options: List<String> = emptyList(), locale: Locale = interactionLocale(text),
        preformatted: Boolean = false, immediateLocal: Boolean = false, canSpeak: () -> Boolean,
    ) = voiceInteractionRuntime.speakTaskProgress(kind, text, options, locale, preformatted, immediateLocal, canSpeak)
    internal fun stopTaskMilestone() = voiceInteractionRuntime.stopTaskMilestone()
    internal fun canSpeakTaskMilestone(): Boolean = voiceInteractionRuntime.canSpeakTaskMilestone()
    fun stopTaskProgressTts() = voiceInteractionRuntime.stopTaskProgressTts()
    fun canSpeakCheckout(): Boolean = voiceInteractionRuntime.canSpeakCheckout()

    private val quantRuntime get() = runtimeFeatures.quantRuntime
    val quantGateway: NativeQuantEngineGateway get() = quantRuntime.quantGateway
    private val workstationRuntime get() = runtimeFeatures.workstationRuntime
    val terminalGateway: NativeTerminalEngineGateway get() = workstationRuntime.terminalGateway
    val bootstrapManager: WorkstationBootstrapManager get() = workstationRuntime.bootstrapManager
    val workstationLlmClient: CloudWorkstationLlmClient get() = workstationRuntime.workstationLlmClient
    val workstationSnapshotManager: WorkstationSnapshotManager get() = workstationRuntime.workstationSnapshotManager
    val skillRegistryStore: SqliteSkillRegistryStore get() = workstationRuntime.skillRegistryStore
    val fastBrainCatalogStore: SqliteFastBrainCatalogStore get() = workstationRuntime.fastBrainCatalogStore
    val fastBrainBootstrapScanner: FastBrainBootstrapScanner get() = workstationRuntime.fastBrainBootstrapScanner
    val fastBrainRuleClassifier: DeterministicRuleIntentClassifier get() = workstationRuntime.fastBrainRuleClassifier
    val fastBrainSemanticClassifier: FastBrainIntentClassifier get() = workstationRuntime.fastBrainSemanticClassifier
    val fastBrainPrimitiveRouter: FastBrainPrimitiveRouter get() = workstationRuntime.fastBrainPrimitiveRouter
    val fastBrainFirstHopCoordinator: Mode1FastBrainFirstHopCoordinator get() = workstationRuntime.fastBrainFirstHopCoordinator
    val guiCapabilityDriver: GuiCapabilityDriver get() = workstationRuntime.guiCapabilityDriver
    val guiSkillRiskGate: GuiSkillRiskGate get() = workstationRuntime.guiSkillRiskGate
    val workstationSkillBridge: WorkstationSkillBridge get() = workstationRuntime.workstationSkillBridge
    private val shoppingRuntime get() = runtimeFeatures.shoppingRuntime
    val priceCompareBlackboard: PriceCompareBlackboard get() = shoppingRuntime.priceCompareBlackboard
    val parallelPriceCompareRunner: ParallelPriceCompareRunner get() = shoppingRuntime.parallelPriceCompareRunner
    val priceCompareUiController: PriceCompareUiController get() = shoppingRuntime.priceCompareUiController

    fun isPriceComparisonRunning(): Boolean = shoppingRuntime.isPriceComparisonRunning()

    fun cancelPriceComparisonIfCreated() = runtimeFeatures.cancelPriceComparisonIfInitialized()
    val voiceConfigStore: AndroidEncryptedVoiceConfigStore get() = voiceSessionRuntime.voiceConfigStore
    val voiceLedger: VoiceSessionLedger get() = voiceSessionRuntime.voiceLedger
    val voiceAudioEngine: AndroidFullDuplexAudioEngine get() = voiceSessionRuntime.voiceAudioEngine
    val voiceToolBridge: VoiceToolBridge get() = voiceSessionRuntime.voiceToolBridge
    val voiceOrchestrator: VoiceSessionOrchestrator get() = voiceSessionRuntime.voiceOrchestrator

    private fun handleVoiceConversation(turn: VoiceConversationTurn): OrchestrationDecision.DirectReply {
        val sessionId = turn.sessionId
        val conversationTaskId = turn.conversationTaskId
        val text = turn.text
        val isCurrent = turn.isCurrent
        val onDelta = turn.onDelta
        val attachment = turn.attachment
        val connection = if (attachment == null && !elderCare) remoteConnection() else null
        if (connection == null && AuditedNodeChatTool.requestsRemote(text)) {
            return OrchestrationDecision.DirectReply("远端受审工作站不可用，请检查节点已启用并完成配置。", zeroToken = true)
        }
        val scope = connection?.let { node -> sessionId?.let { sid ->
            newAuditedChat(sid, node) { isCurrent() && activeChatSessionId == sid }
        } }
        if (scope == null && AuditedNodeChatTool.requestsRemote(text)) {
            return OrchestrationDecision.DirectReply("远端受审工作站当前不可用，命令未提交。", zeroToken = true)
        }
        val web = sessionId?.let(::webResearchSnapshot)
        val voiceLessons = lessonRecallContext(LessonScope.CHAT, queryText = text, limit = 3, charBudget = 900)
        val combinedVoiceMemory = combinedRecallMemory(voiceLessons, text)
        val reply = try {
            textConversation.reply(
                conversationTaskId, text, isCurrent, voiceOrchestrator.conversationMemory.snapshot(), onTextDelta = onDelta,
                attachment = attachment, webResearch = web?.text,
                recentModuleActivity = activityBoard.promptData(sessionId, web?.messageIds.orEmpty()),
                persona = conversationPersona(), languageMode = speechPreferences.languageMode(),
                lessonMemory = combinedVoiceMemory, auditedTurn = scope?.turn,
            )
        } finally {
            if (scope != null && !scope.publishing) dropAuditedChat(sessionId, scope)
        }
        recordTrajectory(
            sessionId, text, reply.text, reply.failed, reply.swarmSummary, reply.dispatchMeta,
            channel = TrajectoryChannel.VOICE, pausedForAudit = reply.pausedForAudit,
        )
        return OrchestrationDecision.DirectReply(
            reply.text, usage = reply.usage, displayUsage = reply.displayUsage, turnFailed = reply.failed,
            pausedForAudit = reply.pausedForAudit, swarmSummary = reply.swarmSummary,
        )
    }

    private fun handleVoiceVariantConversation(turn: VoiceVariantConversationTurn): OrchestrationDecision.DirectReply {
        val sessionId = turn.sessionId
        val conversationTaskId = turn.conversationTaskId
        val text = turn.text
        val resolvedVariant = turn.resolvedVariant
        val isCurrent = turn.isCurrent
        val onDelta = turn.onDelta
        val attachment = turn.attachment
        val needsRemote = AuditedNodeChatTool.requestsRemote(text) ||
            VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND in resolvedVariant.effectiveTools
        val connection = if (attachment == null && !elderCare && needsRemote) remoteConnection() else null
        if (connection == null && AuditedNodeChatTool.requestsRemote(text)) {
            return OrchestrationDecision.DirectReply("远端受审工作站不可用，请检查节点已启用并完成配置。", zeroToken = true)
        }
        val scope = connection?.let { node -> sessionId?.let { sid ->
            newAuditedChat(sid, node, resolvedVariant.variantId) { isCurrent() && activeChatSessionId == sid }
        } }
        if (scope == null && AuditedNodeChatTool.requestsRemote(text)) {
            return OrchestrationDecision.DirectReply("远端受审工作站当前不可用，命令未提交。", zeroToken = true)
        }
        val web = sessionId?.let(::webResearchSnapshot)
        val mergedLessons = combinedRecallMemory(mergedVariantLessonMemory(text, resolvedVariant), text)
        val reply = try {
            textConversation.reply(
                taskId = conversationTaskId, utterance = text, isCurrentTurn = isCurrent,
                history = voiceOrchestrator.conversationMemory.snapshot(), onTextDelta = onDelta,
                attachment = attachment, webResearch = web?.text,
                recentModuleActivity = activityBoard.promptData(sessionId, web?.messageIds.orEmpty()),
                persona = conversationPersona(), languageMode = speechPreferences.languageMode(),
                lessonMemory = mergedLessons, auditedTurn = scope?.turn, resolvedVariant = resolvedVariant,
                sessionId = sessionId,
                publishAuditedPending = scope?.let { s -> { pending -> publishAuditedChat(s, pending) } },
            )
        } finally {
            if (scope != null && !scope.publishing) dropAuditedChat(sessionId, scope)
        }
        recordTrajectory(
            sessionId, text, reply.text, reply.failed, reply.swarmSummary, reply.dispatchMeta,
            modelSlot = resolvedVariant.modelSlot, channel = TrajectoryChannel.VOICE,
            pausedForAudit = reply.pausedForAudit,
        )
        return OrchestrationDecision.DirectReply(
            reply.text, usage = reply.usage, displayUsage = reply.displayUsage, turnFailed = reply.failed,
            pausedForAudit = reply.pausedForAudit, swarmSummary = reply.swarmSummary,
        )
    }

    fun emitFeedback(event: FeedbackEvent) = feedbackRuntime.emitFeedback(event)

    fun emitFeedbackCue(cue: MarsFeedbackCue) = feedbackRuntime.emitFeedbackCue(cue)

    private fun voiceRouteContext(): FastBrainRouteContext = chatInputCoordinator.voiceRouteContext()

    private fun semanticContext(
        history: List<VoiceMemoryTurn>,
        webResearch: String?,
        activity: CrossModuleActivityBoard.PromptData?,
        persona: PersonaPreference,
        queryText: String = "",
    ): SemanticRouteContext = chatInputCoordinator.semanticContext(history, webResearch, activity, persona, queryText)

    private fun voiceChannelRejection(task: OrchestrationTask, canStart: () -> Boolean): OrchestrationRejection? =
        chatInputCoordinator.voiceChannelRejection(task, canStart)

    fun priceComparisonEnabled(): Boolean = chatInputCoordinator.priceComparisonEnabled()

    internal fun exposeDeveloperCapabilities(): Boolean = chatInputCoordinator.exposeDeveloperCapabilities()

    private fun developerToolsEnabled(): Boolean = chatInputCoordinator.developerToolsEnabled()

    private fun webResearchSnapshot(sessionId: String): WebResearchContext.Snapshot? =
        chatHistory.webResearchSnapshot(sessionId, developerMode = developerToolsEnabled(), locale = interactionLocale(sessionId = sessionId))

    fun conversationPersona(): PersonaPreference = runtimeCore.conversationPersona()

    fun recordDeviceFirstHop(goal: String, plan: FirstHopPlan, sessionId: String?) =
        chatInputCoordinator.recordDeviceFirstHop(goal, plan, sessionId)

    fun startVoiceBackgroundTask(
        task: OrchestrationTask,
        canStart: () -> Boolean,
        sessionId: String? = activeChatSessionId,
        onFinished: (String) -> Unit = {},
    ): OrchestrationRejection? = voiceInteractionRuntime.startVoiceBackgroundTask(task, canStart, sessionId, onFinished)

    internal fun startProjectTaskFromChat(
        userText: String,
        goal: String,
        sessionId: String,
        executionMode: WorkstationExecutionMode,
    ): Boolean = workstationRuntime.startProjectTaskFromChat(userText, goal, sessionId, executionMode)

    internal fun showsWorkstationRetry(message: ChatMessage, payload: WorkstationPlanCardPayload): Boolean =
        workstationRuntime.showsWorkstationRetry(message, payload)

    internal fun retryWorkstation(sessionId: String, runId: String, messageId: String) =
        workstationRuntime.retryWorkstation(sessionId, runId, messageId)

    @Volatile private var auditedInput: Pair<String, Any>? = null
    private val remoteCommandDrafts get() = remoteAuditedChatRuntime.remoteCommandDrafts

    private fun newAuditedChat(
        sessionId: String, connection: RemoteNodeConnectionConfig, variantId: String? = null, current: () -> Boolean,
    ): AuditedChat? = remoteAuditedChatRuntime.newAuditedChat(sessionId, connection, variantId, current)

    internal fun supersedeAuditedChat(sessionId: String) {
        if (auditedInput?.first == sessionId) auditedInput = null
        remoteAuditedChatRuntime.supersedeAuditedChat(sessionId)
    }
    internal fun stopAuditedChat(message: ChatMessage): Boolean = remoteAuditedChatRuntime.stopAuditedChat(message)
    internal fun canStopAuditedChat(message: ChatMessage): Boolean = remoteAuditedChatRuntime.canStopAuditedChat(message)
    internal fun nodeSettingsChanged() = remoteAuditedChatRuntime.nodeSettingsChanged()
    internal fun fullAccessActive(settings: EncryptedConfigStore.CloudSettings): Boolean = remoteAuditedChatRuntime.fullAccessActive(settings)
    private fun publishAuditedChat(scope: AuditedChat, pending: AuditedNodeChatTurn.Pending): Boolean = remoteAuditedChatRuntime.publishAuditedChat(scope, pending)
    private fun dropAuditedChat(sessionId: String?, scope: AuditedChat): Boolean = sessionId?.let { remoteAuditedChatRuntime.removeAuditedChat(it, scope) } ?: false
    private fun saveRemotePreview(sessionId: String, messageId: String, card: RemoteCommandConfirmationCard): Boolean = remoteAuditedChatRuntime.saveRemotePreview(sessionId, messageId, card)
    private fun scheduleRemotePreviewExpiry(sessionId: String, draft: RemoteAuditedCommandDrafts.Draft) = remoteAuditedChatRuntime.scheduleRemotePreviewExpiry(sessionId, draft)
    private fun remoteConnection(cloud: EncryptedConfigStore.CloudSettings = config.load()): RemoteNodeConnectionConfig? = remoteAuditedChatRuntime.remoteConnection(cloud)
    fun remoteAuditedNodeRouteEnabled(settings: EncryptedConfigStore.CloudSettings = config.load()): Boolean = remoteAuditedChatRuntime.remoteAuditedNodeRouteEnabled(settings)
    private fun canDispatchRemote(sessionId: String, connection: RemoteNodeConnectionConfig, generation: Any): Boolean = remoteAuditedChatRuntime.canDispatchRemote(sessionId, connection, generation)

    fun planRemoteCommandFromChat(request: String): String? = planRemotePreview(request, null)

    internal fun previewRemoteTemplate(template: RemoteWorkstationQuickOps.QuickOpTemplate): String? =
        planRemotePreview(template.id.labelZh, template)

    private fun planRemotePreview(request: String, template: RemoteWorkstationQuickOps.QuickOpTemplate?): String? {
        if (elderCare) return "关怀模式下不可用。"
        val connection = remoteConnection() ?: return "请检查远端受审工作站配置。"
        val generation = EmergencyStopBus.GLOBAL.dispatchGeneration() ?: return "急停状态下无法规划远端命令。"
        val input = "/remote $request"
        if (containsRemoteSecret(input, connection.bearerToken)) return "请求包含受保护的凭据，已拦截。"
        if (request.length > 2_000) return "请输入简短明确的受审工作站任务。"
        val (sessionId, draft) = synchronized(this) {
            val sessionId = chatSessionId()
            supersedeAuditedChat(sessionId)
            sessionId to remoteCommandDrafts.begin(sessionId, connection, generation)
        }
        fun isCurrent() = remoteCommandDrafts.isCurrent(sessionId, draft) && canDispatchRemote(sessionId, connection, generation)
        runChatIo {
            if (!isCurrent()) return@runChatIo
            chatHistory.appendMessage(sessionId, ChatRole.USER, ChatMessageKind.TEXT, input)
            notifyTimelineChanged(sessionId)
            runModelIo {
                if (!isCurrent()) return@runModelIo
                val result = if (template != null) {
                    RemoteWorkstationQuickOps.buildValidatedPlan(template.id, workspace = null, bearerToken = connection.bearerToken)
                } else remoteAuditedChatRuntime.planRemoteRequest(request, connection.bearerToken) { system, data ->
                    completeReadOnly(system, data, ::isCurrent).text
                }
                runChatIo savePreview@{
                    if (!isCurrent()) return@savePreview
                    when (result) {
                        is RemoteAuditedCommandPlanner.Result.Ready -> {
                            val saved = remoteCommandDrafts.publish(sessionId, draft, result.plan) { card ->
                                saveRemotePreview(sessionId, draft.messageId, card)
                            }
                            if (saved) {
                                scheduleRemotePreviewExpiry(sessionId, draft)
                            } else if (canDispatchRemote(sessionId, connection, generation)) {
                                appendChatReply(sessionId, "无法保存远端命令预览，请重新发送 /remote。")
                            }
                        }
                        is RemoteAuditedCommandPlanner.Result.Rejected -> {
                            if (remoteCommandDrafts.discardPlanning(sessionId, draft)) appendChatReply(sessionId, result.reason)
                        }
                    }
                }
            }
        }
        return null
    }

    fun confirmRemoteCommandFromChat(code: String): Boolean {
        val sessionId = activeChatSessionId ?: return false
        return confirmRemoteCommand(sessionId, code)
    }

    internal fun confirmRemoteCommandFromCard(message: ChatMessage, code: String): Boolean =
        confirmRemoteCommand(message.sessionId, code, message.messageId)

    private fun confirmRemoteCommand(sessionId: String, code: String, messageId: String? = null): Boolean =
        remoteAuditedChatRuntime.confirmRemoteCommand(sessionId, code, messageId)

    fun cancelRemoteCommandFromChat(): Boolean {
        val sessionId = activeChatSessionId ?: return false
        return cancelRemoteCommand(sessionId)
    }

    internal fun cancelRemoteCommandFromCard(message: ChatMessage): Boolean =
        cancelRemoteCommand(message.sessionId, message.messageId)

    private fun cancelRemoteCommand(sessionId: String, messageId: String? = null): Boolean =
        remoteAuditedChatRuntime.cancelRemoteCommand(sessionId, messageId)

    internal fun remoteConfirmationState(
        message: ChatMessage,
        state: RemoteCommandConfirmationState,
    ): RemoteCommandConfirmationState = remoteAuditedChatRuntime.remoteConfirmationState(message, state)

    fun answerRemoteCommandFromChat(taskId: String, answer: String): String? =
        remoteAuditedChatRuntime.answerRemoteCommandFromChat(taskId, answer)

    val projectExecutionBackend: ProjectExecutionBackend get() = remoteProjectRuntime.projectExecutionBackend

    /** Starts a remote audited command with an explicit argv array. */
    fun startRemoteCommand(command: List<String>, workspace: String? = null, askUser: String? = null): Boolean =
        remoteAuditedChatRuntime.startRemoteCommand(command, workspace, askUser)

    private fun handlePendingProjectPlan(sessionId: String?, utterance: String): OrchestrationDecision? = remoteProjectRuntime.handlePendingProjectPlan(sessionId, utterance)
    fun exportProjectToMarsWorkspace(runId: String, projectDir: String, sessionId: String? = activeChatSessionId) = remoteProjectRuntime.exportProjectToMarsWorkspace(runId, projectDir, sessionId)

    private val remoteProjectRuntime get() = runtimeFeatures.remoteProjectRuntime

    private val remoteAuditedChatRuntime get() = runtimeFeatures.remoteAuditedChatRuntime

    val workstationController: WorkstationController get() = workstationRuntime.workstationController

    private fun recordSemanticRouterErrorAudit(code: String, detail: String) =
        serviceRegistry.recordSemanticRouterErrorAudit(code, detail)

    val mkbImporter: MkbStreamImporter get() = quantRuntime.mkbImporter
    val strategyVersionStore: StrategyVersionStore get() = quantRuntime.strategyVersionStore
    val strategyDiffGenerator: CloudStrategyDiffGenerator get() = quantRuntime.strategyDiffGenerator
    val strategyTuningOrchestrator: StrategyTuningOrchestrator get() = quantRuntime.strategyTuningOrchestrator
    val quantController: QuantPanelController get() = quantRuntime.quantController

    val localEmbeddedModelEngine: LocalEmbeddedModelEngine get() = quantRuntime.localEmbeddedModelEngine
    val selfStorageInspector: MarsSelfStorageInspector get() = quantRuntime.selfStorageInspector
    val semanticPathwayStore: SemanticPathwayStore get() = quantRuntime.semanticPathwayStore
    val casExperienceDistiller: CasExperienceDistiller get() = quantRuntime.casExperienceDistiller

    fun pathwayExecutionMode(): PathwayExecutionMode = quantRuntime.pathwayExecutionMode()

    fun selfStatusSnapshot(): MarsSelfStatusSnapshot = quantRuntime.selfStatusSnapshot()

    val localIntentSentinel: LocalIntentSentinel get() = quantRuntime.localIntentSentinel
    val fastBrainToolRegistry: FastBrainToolRegistry get() = quantRuntime.fastBrainToolRegistry

    fun resolveL2OrchestratorBackend(
        settings: EncryptedConfigStore.CloudSettings = config.load(),
        emergencyKilled: () -> Boolean = EmergencyStopBus.GLOBAL::isKilled,
        onUsageSnapshot: (TokenUsageSnapshot) -> Unit = {},
    ): OrchestratorBackend? = quantRuntime.resolveL2OrchestratorBackend(settings, emergencyKilled, onUsageSnapshot)

    fun trimQuantCacheIfCreated(level: Int) {
        quantRuntime.trimQuantCacheIfCreated(level)
    }

    fun onTrimMemory(level: Int) {
        runtimeFeatures.onTrimMemory(level)
    }

    val ledger: DurableActionLedger get() = securityTooling.ledger
    val orderAuthorizationPolicy: OrderAuthorizationPolicy get() = securityTooling.orderAuthorizationPolicy
    val taskStateStore get() = securityTooling.taskStateStore
    val highRiskApprovalVerifier: org.mobileagent.v2.app.tool.approval.OneTimeHighRiskApprovalVerifier get() = securityTooling.highRiskApprovalVerifier
    val highRiskApprovalBroker: org.mobileagent.v2.app.tool.approval.HighRiskApprovalBroker get() = securityTooling.highRiskApprovalBroker
    val toolRuntime: org.mobileagent.v2.app.tool.MarsToolRuntime get() = securityTooling.toolRuntime
    fun createWorkstationRemoteController(authorizer: org.mobileagent.v2.app.execution.ui.HostMutationAuthorizer): org.mobileagent.v2.app.execution.ui.WorkstationRemoteController =
        securityTooling.createWorkstationRemoteController(authorizer)
    val subtaskCheckpointStore get() = securityTooling.subtaskCheckpointStore
    val engineeringSubtaskExecutor: org.mobileagent.v2.app.decomposer.SubtaskExecutor get() = securityTooling.engineeringSubtaskExecutor
    val engineeringDecomposer: org.mobileagent.v2.app.decomposer.EngineeringDecomposerEngine get() = securityTooling.engineeringDecomposer
    val orderFsm: ControlledOrderFsm get() = securityTooling.orderFsm
    val audit: AuditLogStore get() = securityTooling.audit

    init {
        runtimeCore.installRuntimeHooks()
    }

    fun ensureInitializedAsync() = lifecycleCoordinator.ensureInitializedAsync()
    fun awaitRecovered(timeoutMillis: Long = 10_000L) = lifecycleCoordinator.awaitRecovered(timeoutMillis)
    fun runIo(task: () -> Unit) { lifecycleCoordinator.runIo(task) }
    fun runQuantIo(task: () -> Unit) { lifecycleCoordinator.runQuantIo(task) }
    fun runChatIo(task: () -> Unit) { lifecycleCoordinator.runChatIo(task) }
    fun runVoiceIo(task: () -> Unit) { lifecycleCoordinator.runVoiceIo(task) }
    fun runAfterVoiceToolReceipt(task: Runnable) { lifecycleCoordinator.runAfterVoiceToolReceipt(task) }
    fun runModelIo(task: () -> Unit) { lifecycleCoordinator.runModelIo(task) }
    fun resolveModelKey(settings: ProviderModelSettings): ProviderModelSettings = serviceRegistry.resolveModelKey(settings)
    fun signer(): AndroidBiometricTokenSigner = securityTooling.signer()
    fun rotateSigner(): AndroidBiometricTokenSigner = securityTooling.rotateSigner()
    fun budgetGuard(settings: EncryptedConfigStore.CloudSettings) = securityTooling.budgetGuard(settings)
    fun currentVideoProgress(sessionId: String?) = runtimeCore.currentVideoProgress(sessionId)
    fun addVideoProgressListener(listener: (String, org.mobileagent.v2.app.video.VideoRenderProgress?) -> Unit) =
        runtimeCore.addVideoProgressListener(listener)
    fun removeVideoProgressListener(listener: (String, org.mobileagent.v2.app.video.VideoRenderProgress?) -> Unit) =
        runtimeCore.removeVideoProgressListener(listener)

    companion object {
        private var instance: TaskRuntime? = null
        private val CONVERSATION_CORRECTION_MARKER = Regex(
            "(?i)(不对|不是这样|应当|应该|请改为|请记住|纠正|别再|不要再|我说的是|改成)",
        )

        internal fun screenRiskExclusionPackages(
            previousPage: Boolean,
            ownPackage: String,
            launchers: Set<String>,
        ): Set<String> = ScreenRiskPolicy.exclusionPackages(previousPage, ownPackage, launchers)

        @Synchronized
        fun get(context: Context): TaskRuntime = instance ?: TaskRuntime(context).also { instance = it }
    }
}

internal fun emergencyRunListener(
    bus: EmergencyStopBus,
    runThread: () -> Thread?,
    refreshStatus: () -> Unit,
): () -> Unit = org.mobileagent.v2.app.mode1.emergencyRunListener(bus, runThread, refreshStatus)
