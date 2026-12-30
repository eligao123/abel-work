package org.mobileagent.v2.app.runtime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.mobileagent.v2.app.AccessibilityHealthChecker
import org.mobileagent.v2.app.ActiveTaskSteering
import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.CrossModuleActivityBoard.Module
import org.mobileagent.v2.app.CrossModuleActivityBoard.Status
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopForegroundService
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.InstalledAppResolver
import org.mobileagent.v2.app.MarsAutonomyLevel
import org.mobileagent.v2.app.MarsDiagLocalStore
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.MarsExperiencePreferences
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.app.PersonaConfigurationSnapshot
import org.mobileagent.v2.app.PersonaPreference
import org.mobileagent.v2.app.RuntimeExecutors
import org.mobileagent.v2.app.TerminalEmergencyStopBinder
import org.mobileagent.v2.app.emergencyRunListener
import org.mobileagent.v2.app.mode1.Mode1RuntimeState
import org.mobileagent.v2.app.variant.MarsVariantRuntime
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.app.variant.RuntimeCapabilitySnapshot
import org.mobileagent.v2.app.variant.VariantCapabilityProvider
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.care.ElderCareRuntimeCoordinator
import org.mobileagent.v2.app.chat.CapabilityCardCodec
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatInputCoordinator
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.cognitive.AutonomousMemoryTools
import org.mobileagent.v2.app.cognitive.CognitivePruningFlags
import org.mobileagent.v2.app.cognitive.ProgressiveSkillTools
import org.mobileagent.v2.app.cognitive.V36ModuleChatTools
import org.mobileagent.v2.app.core.RuntimeSecurityTooling
import org.mobileagent.v2.app.core.RuntimeServiceRegistry
import org.mobileagent.v2.app.feedback.FeedbackRuntime
import org.mobileagent.v2.app.location.AndroidUserLocationProvider
import org.mobileagent.v2.app.location.UserLocationProvider
import org.mobileagent.v2.app.managed.ManagedPhonePrefsStore
import org.mobileagent.v2.app.managed.ManagedPhoneStore
import org.mobileagent.v2.app.memory.AgentLessonStore
import org.mobileagent.v2.app.model.LocalModelPackageManager
import org.mobileagent.v2.app.memory.MemoryRuntimeModule
import org.mobileagent.v2.app.rag.MemorySearchToolHandler
import org.mobileagent.v2.app.rag.HostRagE1Invoker
import org.mobileagent.v2.app.rag.HostRagE1Result
import org.mobileagent.v2.app.rag.HostRagToolHandler
import org.mobileagent.v2.app.mode1.Mode1RunState
import org.mobileagent.v2.app.node.DefaultEmbeddedNodeClient
import org.mobileagent.v2.app.office.OfficeMeetingRuntime
import org.mobileagent.v2.app.orchestration.guiRouteRejection
import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.quant.GoldenParityExpected
import org.mobileagent.v2.app.proactive.AndroidJobSchedulerProactiveDriver
import org.mobileagent.v2.app.proactive.ProactiveAlertNotifier
import org.mobileagent.v2.app.proactive.ProactiveWatcherScheduler
import org.mobileagent.v2.app.fastbrain.AndroidPhoneCapabilityLauncher
import org.mobileagent.v2.app.fastbrain.AndroidPhoneCapabilityProbe
import org.mobileagent.v2.app.fastbrain.PhoneCapabilityChatTools
import org.mobileagent.v2.app.video.AndroidNativeVideoRenderer
import org.mobileagent.v2.app.video.VideoGalleryExporter
import org.mobileagent.v2.app.video.VideoStudioChatTools
import org.mobileagent.v2.app.remote.tunnel.AbelHostCapabilityBridge
import org.mobileagent.v2.app.remote.tunnel.AbelHostWatcherBridge
import org.mobileagent.v2.app.research.WebResearchContext
import org.mobileagent.v2.app.research.WebResearchJobs
import org.mobileagent.v2.app.screen.ScreenRiskRuntime
import org.mobileagent.v2.app.terminal.TimelineRetryAttempts
import org.mobileagent.v2.app.trajectory.SqliteTrajectoryStore
import org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType
import org.mobileagent.v2.app.trajectory.TrajectorySleepReflector
import org.mobileagent.v2.app.trajectory.TrajectoryRetentionPolicy
import org.mobileagent.v2.app.trajectory.TrajectoryRuntimeModule
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceBuffer
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEngine
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEvent
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceRefresh
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import org.mobileagent.v2.app.voice.plugins.AndroidSpeechRecognizerAsrBridge
import org.mobileagent.v2.app.voice.plugins.AndroidTextToSpeechBridge
import org.mobileagent.v2.app.voice.plugins.MarsSpeechPreferences
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.feedback.FeedbackEvent
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor

/**
 * Composition root for the core runtime services, stores, memory, chat input, feedback,
 * trajectory, screen-risk, elder-care and lifecycle subgraphs.
 *
 * Construction is side-effect free: every submodule is created lazily on first use and all
 * cross-graph dependencies flow through narrow providers into [RuntimeFeatureAssembler].
 */
internal class RuntimeCoreAssembler(
    private val appContext: Context,
    private val experience: MarsExperiencePreferences,
    private val accessibilityHealth: AccessibilityHealthChecker,
    private val speechPreferences: MarsSpeechPreferences,
    private val mode1: Mode1RunState,
    private val guiLease: GuiExecutionLease,
    private val taskHandler: Handler,
    private val activityBoard: CrossModuleActivityBoard,
    private val externalTtsProvider: () -> org.mobileagent.v2.app.voice.plugins.ExternalTtsProvider?,
    private val featureProvider: () -> RuntimeFeatureAssembler,
) {
    val executorOwner = RuntimeExecutorOwner()
    val clock: Clock = object : Clock {
        override fun monotonicNanos(): Long = SystemClock.elapsedRealtimeNanos()
    }
    val elderCare: Boolean get() = experience.mode == MarsExperienceMode.ELDER_CARE
    val userLocationProvider: UserLocationProvider by lazy { AndroidUserLocationProvider(appContext) }
    val orderAuditLedger: OrderAuditLedger by lazy { OrderAuditLedger() }

    val assistantJobs = ConcurrentHashMap<String, ChatMessage>()
    val timelineRetries = TimelineRetryAttempts()
    val sessionVisualCache = org.mobileagent.v2.app.chat.SessionVisualContextCache()
    val embeddedNode = lazy { DefaultEmbeddedNodeClient(appContext.filesDir) }
    private val managedPhoneToolStore: Lazy<ManagedPhoneStore> = lazy { ManagedPhoneStore.open(appContext) }
    private val hostAgentChatGateway: Lazy<V36ModuleChatTools.HostAgentChatGateway> =
        lazy { V36ModuleChatTools.AppHostAgentChatGateway(appContext) }
    private val liveVideoProgressBySession = java.util.concurrent.ConcurrentHashMap<String, org.mobileagent.v2.app.video.VideoRenderProgress>()
    private val videoProgressListeners = java.util.concurrent.CopyOnWriteArraySet<(String, org.mobileagent.v2.app.video.VideoRenderProgress?) -> Unit>()

    fun currentVideoProgress(sessionId: String?): org.mobileagent.v2.app.video.VideoRenderProgress? =
        sessionId?.let { liveVideoProgressBySession[it] }

    fun addVideoProgressListener(listener: (String, org.mobileagent.v2.app.video.VideoRenderProgress?) -> Unit) {
        videoProgressListeners.add(listener)
    }

    fun removeVideoProgressListener(listener: (String, org.mobileagent.v2.app.video.VideoRenderProgress?) -> Unit) {
        videoProgressListeners.remove(listener)
    }

    private fun publishVideoProgress(sessionId: String?, progress: org.mobileagent.v2.app.video.VideoRenderProgress?) {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: return
        if (progress == null) liveVideoProgressBySession.remove(sid) else liveVideoProgressBySession[sid] = progress
        taskHandler.post {
            videoProgressListeners.forEach { it(sid, progress) }
        }
    }

    val webResearchJobs = WebResearchJobs(::notifyTimelineChanged, ::releaseEmbeddedNodeIfIdle)

    val activeTaskSteering: ActiveTaskSteering by lazy {
        ActiveTaskSteering(serviceRegistry.chatHistory) { goal ->
            featureProvider().workstationRuntime.fastBrainFirstHopCoordinator.checkHandoffSafety(
                goal, chatInputCoordinator.voiceRouteContext(), modelGenerated = true,
            ) != null
        }
    }

    private data class TraceRun(val sessionId: String, val engine: ExecutionTraceEngine, val runId: String)
    private val liveTraceRuns = LinkedHashMap<TraceRun, ArrayDeque<ExecutionTraceEvent>>()
    private val executionTraceRefresh = ExecutionTraceRefresh(
        schedule = { delay, refresh -> taskHandler.postDelayed({ refresh() }, delay) },
        refresh = { mode1.activity?.refreshExecutionTraces() },
    )

    internal val serviceRegistry: RuntimeServiceRegistry by lazy {
        RuntimeServiceRegistry(
            appContext = appContext, executorOwner = executorOwner, clock = clock,
            remoteNodeOnline = { !elderCare && featureProvider().remoteConnection() != null },
            accessibilityAlive = { accessibilityConnected() },
            knowledgeBaseProvider = { memoryRuntime.knowledgeBase },
            userLocationProvider = { userLocationProvider },
            activeSessionId = { chatInputCoordinator.activeChatSessionId },
            assistantJobsProvider = { assistantJobs },
            postToMain = { taskHandler.post(it) },
            renderLiveConversation = { sid -> mode1.activity?.takeUnless { it.isDestroyed }?.renderLiveConversation(sid) },
            appendChatReply = { sid, text, id -> chatInputCoordinator.appendChatReply(sid, text, messageId = id) },
            notifyTimelineChanged = { sid -> notifyTimelineChanged(sid) },
            auditProvider = { securityTooling.audit },
            emergencyKilled = { EmergencyStopBus.GLOBAL.isKilled() },
            agyAcpWorkerProvider = { executorOwner.agyAcpWorker },
            agyAcpCleanupProvider = { executorOwner.agyAcpCleanup },
            guiLease = guiLease,
            launcherPackages = { launcherPackages() },
        )
    }
    val store get() = serviceRegistry.store
    val chatHistory get() = serviceRegistry.chatHistory

    internal val securityTooling: RuntimeSecurityTooling by lazy {
        RuntimeSecurityTooling(
            appContext = appContext, storeProvider = { serviceRegistry.store }, clock = clock,
            orderAuditLedgerProvider = { orderAuditLedger },
            currentAccessibilityService = { mode1.activeService ?: Mode1AccessibilityService.current },
            accessibilityConnected = { accessibilityHealth.state() == AccessibilityHealthChecker.State.CONNECTED },
            guiLease = guiLease,
            approvalVoiceActivityBridgeProvider = { featureProvider().voiceSessionRuntime.approvalVoiceActivityBridge },
            trustedHostConfigStoreProvider = { serviceRegistry.trustedHostConfigStore },
            remoteJobStoreProvider = { serviceRegistry.remoteJobStore },
            executionDeadlineExecutorProvider = { executorOwner.executionDeadlineExecutor },
            bootstrapHomeDirProvider = { featureProvider().workstationRuntime.bootstrapManager.homeDir },
            workstationLlmClientProvider = { featureProvider().workstationRuntime.workstationLlmClient },
            workstationFallbackLlmClientsProvider = { featureProvider().workstationRuntime.fallbackWorkstationLlmClients },
            activeChatSessionId = { chatInputCoordinator.activeChatSessionId },
            isActivityUsable = { mode1.activity?.isDestroyed != true },
            updateAssistantStream = { key, sid, content -> updateAssistantStream(key, sid, content) },
            clearAssistantStream = { key, sid -> clearAssistantStream(key, sid) },
            executionToolsSink = { tools -> serviceRegistry.setExecutionToolsInstance(tools) },
            executionToolsProvider = { serviceRegistry.executionToolsInstance },
            highRiskApprovalForegroundActivity = { mode1.activity },
        )
    }
    val audit get() = securityTooling.audit

    internal val lifecycleCoordinator: RuntimeLifecycleCoordinator by lazy {
        RuntimeLifecycleCoordinator(
            executorOwner = executorOwner, elderCare = { elderCare },
            recoveryWork = { securityTooling.ledger.recoverPendingOrReady(); securityTooling.audit.recoverInterrupted(System.currentTimeMillis()) },
            afterRecoveryWork = { featureProvider().workstationRuntime.fastBrainBootstrapScanner.bootstrapIfNeeded() },
            appContext = appContext,
            onPackageChanged = { pkg -> featureProvider().workstationRuntime.fastBrainBootstrapScanner.refreshSinglePackage(pkg) },
            exitHooks = RuntimeLifecycleCoordinator.ExitHooks(
                cancelForegroundTasks = { serviceRegistry.releaseAgyAcpChat(); cancelActiveForegroundTask() },
                shutdownWorkstation = { featureProvider().shutdownWorkstationIfInitialized() },
                stopVoiceAndMeeting = {
                    featureProvider().stopChatReadAloudIfInitialized()
                    if (officeRuntime.meetingMinutes.snapshot().isActive) officeRuntime.meetingMinutes.finishMeeting()
                    featureProvider().stopVoiceOrchestratorIfInitialized("app_exit")
                },
                stopBackgroundSubsystems = {
                    featureProvider().cancelPriceComparisonIfInitialized()
                    if (embeddedNode.isInitialized()) runIo { runCatching { embeddedNode.value.stopIf { true } } }
                },
                clearEphemeralSessionState = { MarsControlPrefsStore.markSessionFullAccess(false) },
                disableAccessibilitySelf = { Mode1AccessibilityService.current?.disableSelf() },
                scheduleOnMain = { delayMs, action -> taskHandler.postDelayed(action, delayMs) },
            ),
        )
    }

    internal val memoryRuntime: MemoryRuntimeModule by lazy {
        MemoryRuntimeModule(
            store = serviceRegistry.store,
            skillRegistryProvider = { featureProvider().workstationRuntime.skillRegistryStore },
            legacyVoiceBinding = speechPreferences::legacyVoiceBinding,
            recallVariantMemory = { namespace, limit, charBudget ->
                serviceRegistry.languageNoteStore.recallPromptMemory(namespace, limit = limit, charBudget = charBudget)
            },
            distillExecutor = { executorOwner.chatIoExecutor },
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            defaultMemoryNamespace = org.mobileagent.v2.app.variant.MarsVariantManifest.DEFAULT_MEMORY_NAMESPACE,
            activeHostIdProvider = {
                runCatching {
                    AbelHostCapabilityBridge.current()?.activeHostId()?.trim()?.takeIf { it.isNotEmpty() }
                }.getOrNull() ?: AgentLessonStore.DEFAULT_HOST_ID
            },
            activeModelIdProvider = {
                runCatching {
                    val poolModel = serviceRegistry.config.loadModelPool()
                        .effectiveSlotProfiles(ModelRoleSlot.DEFAULT_CHAT)
                        .firstOrNull()?.model?.trim()?.takeIf { it.isNotEmpty() }
                    poolModel ?: serviceRegistry.config.load().primaryModel.trim().takeIf { it.isNotEmpty() }
                }.getOrNull()
            },
            embeddingConfigProvider = { serviceRegistry.config.loadEmbeddingConfig() },
            embeddingSettingsProvider = { serviceRegistry.config.load() },
            localEmbeddingModelFilesProvider = { modelId ->
                LocalModelPackageManager.resolveInstalledEmbeddingModelFiles(
                    rootDir = File(appContext.filesDir, LocalModelPackageManager.ROOT_DIR_NAME),
                    modelId = modelId,
                )
            },
        ).also(org.mobileagent.v2.app.memory.MemoryRuntimeLocator::register)
    }
    val knowledgeBase get() = memoryRuntime.knowledgeBase
    val soulDocument get() = memoryRuntime.soulDocument

    private val proactiveWatcherSchedulerLazy = lazy {
        ProactiveWatcherScheduler(
            engine = memoryRuntime.proactiveWatcherEngine,
            hostAlertSyncer = {
                AbelHostWatcherBridge.syncHostAlertsIfConnected(memoryRuntime.proactiveWatcherEngine)
            },
            systemJobDriver = AndroidJobSchedulerProactiveDriver(appContext),
        )
    }
    internal val proactiveWatcherScheduler: ProactiveWatcherScheduler
        get() = proactiveWatcherSchedulerLazy.value

    internal val officeRuntime: OfficeMeetingRuntime by lazy {
        OfficeMeetingRuntime(
            appContext = appContext,
            mainHandler = taskHandler,
            stopChatReadAloud = { featureProvider().stopChatReadAloud() },
            appendChatReply = { sid, text -> chatInputCoordinator.appendChatReply(sid, text) },
            approvalAudioHeld = { featureProvider().voiceSessionRuntime.approvalAudioLeases.isHeld() },
            isEmergencyKilled = EmergencyStopBus.GLOBAL::isKilled,
        )
    }

    internal val chatInputCoordinator: ChatInputCoordinator by lazy {
        ChatInputCoordinator(
            appContext = appContext,
            chatHistory = { chatHistory },
            config = { serviceRegistry.config.load() },
            clock = clock,
            taskHandler = taskHandler,
            runChatIo = { task -> runChatIo(task) },
            notifyTimelineChanged = { sid -> notifyTimelineChanged(sid) },
            clearTransientAssistantStreams = { sid -> clearTransientAssistantStreams(sessionId = sid) },
            supersedeAuditedChat = { sid -> featureProvider().remoteAuditedChatRuntime.supersedeAuditedChat(sid) },
            expireRemoteCommandDrafts = { sid -> featureProvider().remoteAuditedChatRuntime.remoteCommandDrafts.expire(sid) },
            releaseAgyAcpChat = { serviceRegistry.releaseAgyAcpChat() },
            readAloudSessionId = { featureProvider().voiceInteractionRuntime.chatReadAloudSessionId() },
            stopChatReadAloud = { featureProvider().stopChatReadAloud() },
            workstationControllerProvider = { featureProvider().workstationControllerProviderBridge.get() },
            quantStateProvider = { featureProvider().quantRuntime.quantController.state() },
            quantDatasetReady = { dataset ->
                dataset == GoldenParityExpected.DATASET_ID ||
                    !featureProvider().quantRuntime.quantGateway.vaultDir.listFiles { file -> file.isFile && file.name == "$dataset.mkb" }.isNullOrEmpty()
            },
            activityBoard = activityBoard,
            elderCare = { elderCare },
            emergencyKilled = { EmergencyStopBus.GLOBAL.isKilled() },
            accessibilityConnected = { accessibilityConnected() },
            guiRejection = { connected -> guiRouteRejection(connected, guiLease) },
            deviceControlRejection = { task -> deviceControlRejection(task) },
            voiceTaskAdmission = { task, canStart ->
                featureProvider().voiceInteractionRuntime.voiceTaskDispatcher.get()?.readiness?.invoke(task.request, canStart)
                    ?: org.mobileagent.v2.app.voice.VoiceDispatchAttempt.CHANNEL_UNAVAILABLE
            },
            mode1Available = { featureProvider().voiceInteractionRuntime.voiceTaskDispatcher.get() != null },
            environmentProfile = {
                val resolver = InstalledAppResolver.forContext(appContext, EmergencyStopBus.GLOBAL)
                featureProvider().workstationRuntime.fastBrainPrimitiveRouter.buildEnvironmentProfile(resolver.installedAppEntriesForPlanning())
            },
            languageMode = { speechPreferences.languageMode() },
            soulProfile = { soulDocument.promptSummary() },
            lessonMemory = { query ->
                val lessons = memoryRuntime.lessonRecallContext(
                    org.mobileagent.v2.app.memory.LessonScope.CHAT, queryText = query, limit = 3, charBudget = 900,
                )
                memoryRuntime.combinedLessonAndHybridMemory(lessons, query) ?: ""
            },
            capabilitySummaryProvider = { card, sid -> capabilitySummary(card, sid) },
        )
    }

    internal val elderCareRuntime: ElderCareRuntimeCoordinator by lazy {
        ElderCareRuntimeCoordinator(
            handler = taskHandler,
            nowMs = { clock.monotonicNanos() / 1_000_000L },
            isElderCare = { elderCare },
            activity = { mode1.activity },
            hasRecordAudioPermission = {
                appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            },
            newTtsBridge = { featureProvider().voiceTtsBridgeFactory.newTtsBridge(localOnly = true) },
            newAsrBridge = { preferOnDevice, forVoiceCall ->
                featureProvider().voiceSessionRuntime.newAsrBridge(preferOnDevice = preferOnDevice, forVoiceCall = forVoiceCall)
            },
            approvalAudioHeld = { featureProvider().voiceSessionRuntime.approvalAudioLeases.isHeld() },
            stopChatReadAloud = { featureProvider().stopChatReadAloud() },
            stopTaskProgressTts = { featureProvider().voiceInteractionRuntime.stopTaskProgressTts() },
            requiresAppControl = { text ->
                featureProvider().workstationRuntime.fastBrainPrimitiveRouter.requiresAppControl(text, chatInputCoordinator.voiceRouteContext())
            },
            voiceActiveOrConnecting = {
                val state = featureProvider().voiceSessionRuntime.voiceOrchestrator.currentUiState()
                state.isActive || state.state == org.mobileagent.v2.spi.voice.VoiceSessionState.CONNECTING
            },
            runVoiceIo = { task -> runVoiceIo(task) },
            stopVoiceSession = { reason -> featureProvider().voiceSessionRuntime.voiceOrchestrator.stopSession(reason) },
        )
    }

    internal val screenRiskRuntime: ScreenRiskRuntime by lazy {
        ScreenRiskRuntime(
            appContext = appContext,
            isAccessibilityConnected = { accessibilityConnected() },
            accessibilityService = { Mode1AccessibilityService.current },
            completeReadOnly = { system, data, current -> chatInputCoordinator.completeReadOnly(system, data, current) },
            languageMode = { speechPreferences.languageMode() },
            localeOf = { goal, sessionId -> interactionLocale(goal, sessionId) },
            launcherPackages = { launcherPackages() },
            runModelIo = { task -> runModelIo(task) },
            chatSessionId = { chatInputCoordinator.chatSessionId() },
            startVoiceBackgroundTask = { task, current, session ->
                featureProvider().voiceInteractionRuntime.startVoiceBackgroundTask(task, current, session)?.message
            },
            appendChatReply = { sessionId, text -> chatInputCoordinator.appendChatReply(sessionId, text) },
            announceSpeech = { text, locale, canSpeak, localOnly, after ->
                featureProvider().voiceInteractionRuntime.announceScreenRiskSpeech(text, locale, canSpeak, localOnly, after)
            },
            approvalAudioHeld = { featureProvider().voiceSessionRuntime.approvalAudioLeases.isHeld() },
            emergencyKilled = { EmergencyStopBus.GLOBAL.isKilled() },
            postMain = { action -> taskHandler.post(action) },
        )
    }

    internal val trajectoryStore: SqliteTrajectoryStore by lazy {
        SqliteTrajectoryStore(appContext, ::trajectoryRuntimeSecrets)
    }
    internal val trajectorySleepReflector: TrajectorySleepReflector by lazy {
        TrajectorySleepReflector(
            trajectoryStore = trajectoryStore,
            lessonStore = memoryRuntime.agentLessonStore,
            lessonDistiller = memoryRuntime.agentLessonDistiller,
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            deviceTierProvider = { DeviceTierPolicy.fromContext(appContext).tier },
        )
    }
    private val trajectoryFeedbackExecutorLazy = lazy { RuntimeExecutors.newSingle("v2-trajectory-feedback") }
    private val trajectoryFeedbackExecutor: ThreadPoolExecutor get() = trajectoryFeedbackExecutorLazy.value
    private val trajectoryMaintenanceLazy = lazy {
        Executors.newSingleThreadScheduledExecutor(
            RuntimeExecutors.daemonThreadFactory("v2-trajectory-maintenance"),
        ).also { executor ->
            executor.scheduleWithFixedDelay({
                runCatching { trajectoryStore.finalizePendingTurns(System.currentTimeMillis()) }
                runCatching { trajectoryStore.cleanup(TrajectoryRetentionPolicy(), System.currentTimeMillis()) }
                runCatching { trajectorySleepReflector.reflectOnce(System.currentTimeMillis()) }
            }, 60, 60, TimeUnit.SECONDS)
        }
    }
    private val trajectoryMaintenance: ScheduledExecutorService get() = trajectoryMaintenanceLazy.value

    internal val trajectoryModule: TrajectoryRuntimeModule by lazy {
        TrajectoryRuntimeModule(
            trajectoryStore = trajectoryStore,
            trajectoryCollectionEnabled = { runCatching { serviceRegistry.config.load().trajectoryCollectionEnabled }.getOrDefault(false) },
            runtimeSensitiveValues = ::trajectoryRuntimeSecrets,
            feedbackExecutor = { trajectoryFeedbackExecutor },
            maintenanceScheduler = { trajectoryMaintenance },
            isEmergencyStopped = EmergencyStopBus.GLOBAL::isKilled,
        )
    }

    internal val feedbackRuntime: FeedbackRuntime by lazy {
        FeedbackRuntime(
            appContext = appContext,
            voiceAudioActive = { featureProvider().voiceSessionRuntime.voiceOrchestrator.isVoiceAudioActive() },
            emergencyKilled = { EmergencyStopBus.GLOBAL.isKilled() },
            loadConfig = {
                val loaded = serviceRegistry.config.load()
                org.mobileagent.v2.app.ops.MarsOpsAutoDiagnosticsReporter.ConfigSnapshot(
                    baseUrl = loaded.marsOpsBaseUrl,
                    token = loaded.marsOpsToken,
                    autoUploadEnabled = loaded.marsOpsAutoUpload,
                )
            },
            upload = { baseUrl, token, userNote ->
                org.mobileagent.v2.app.ops.MarsOpsDiagnosticsUploader(audit, serviceRegistry.worldTransitions).upload(baseUrl, token, userNote)
            },
            dispatch = { task -> runModelIo(task) },
        )
    }

    fun trajectoryRuntimeSecrets(): List<String> {
        val config = serviceRegistry.config
        val cloud = runCatching { config.load() }.getOrNull() ?: return emptyList()
        val poolKeys = runCatching { config.loadModelPool().profiles.mapNotNull { it.apiKey?.takeIf(String::isNotBlank) } }.getOrDefault(emptyList())
        return (listOf(cloud.apiKey, cloud.flashApiKey, cloud.webSearchApiKey, cloud.remoteNodeToken, cloud.auditedNodeBearerToken, cloud.baseUrl, cloud.resolvedFlashBaseUrl(), cloud.webSearchBaseUrl, cloud.remoteNodeBaseUrl, cloud.auditedNodeEndpointUrl, cloud.marsOpsBaseUrl) + poolKeys + runCatching { config.loadModelPool().profiles.map { it.baseUrl } }.getOrDefault(emptyList()))
            .filterNotNull().filter(String::isNotBlank).distinct()
    }

    fun submitLatestTrajectoryFeedback(type: TrajectoryFeedbackType, correctedVariantId: String? = null) {
        trajectoryModule.submitLatestFeedback(type, correctedVariantId, existsFor = { turnId -> trajectoryStore.exists(turnId) })
    }

    fun recordEdgeScreenTrajectory(
        sessionId: String?, input: String, reply: String, screenJsx: String?,
        secureWindowTouched: Boolean, containsPasswordField: Boolean,
        outcome: org.mobileagent.v2.app.trajectory.TrajectoryOutcome = org.mobileagent.v2.app.trajectory.TrajectoryOutcome.CLEAN_COMPLETION,
    ) {
        trajectoryModule.recordEdgeScreenTrajectory(
            sessionId = sessionId, input = input, reply = reply, screenJsx = screenJsx,
            secureWindowTouched = secureWindowTouched, containsPasswordField = containsPasswordField,
            outcome = outcome,
        )
    }

    fun publishExecutionTrace(sessionId: String?, event: ExecutionTraceEvent) {
        if (sessionId == null) return
        synchronized(liveTraceRuns) {
            val key = TraceRun(sessionId, event.engine, event.runId)
            val events = liveTraceRuns.getOrPut(key) {
                if (liveTraceRuns.size >= 16) liveTraceRuns.remove(liveTraceRuns.keys.first())
                ArrayDeque()
            }
            if (events.size >= ExecutionTraceBuffer.LIVE_LIMIT) events.removeFirst()
            events.addLast(event)
        }
        executionTraceRefresh.request()
    }

    fun liveExecutionTrace(sessionId: String?, engine: ExecutionTraceEngine, runId: String?): List<ExecutionTraceEvent> {
        if (sessionId == null || runId == null) return emptyList()
        return synchronized(liveTraceRuns) { liveTraceRuns[TraceRun(sessionId, engine, runId)]?.toList().orEmpty() }
    }

    fun notifyTimelineChanged(sessionId: String) {
        taskHandler.post { mode1.activity?.takeUnless { it.isDestroyed }?.onTimelineChanged(sessionId) }
    }

    fun releaseEmbeddedNodeIfIdle() {
        if (!embeddedNode.isInitialized() || mode1.activity != null || webResearchJobs.count > 0) return
        runIo {
            // Evaluate again under the client lock so a new request acquires a live session.
            embeddedNode.value.stopIf { mode1.activity == null && webResearchJobs.count == 0 }
        }
    }

    fun updateAssistantStream(key: String, sessionId: String, content: String) {
        val activity = mode1.activity
        if (activity?.isDestroyed == true || chatInputCoordinator.activeChatSessionId != sessionId) {
            assistantJobs.remove(key)
            return
        }
        val clean = content.trim().take(1_400)
        if (clean.isEmpty()) return
        val createdAtMs = assistantJobs[key]?.createdAtMs ?: System.currentTimeMillis()
        assistantJobs[key] = ChatMessage(
            messageId = key,
            sessionId = sessionId,
            role = ChatRole.ASSISTANT,
            kind = ChatMessageKind.TEXT,
            content = clean,
            cardJson = null,
            createdAtMs = createdAtMs,
            isStreaming = true,
        )
        notifyTimelineChanged(sessionId)
    }

    private fun clearAssistantStream(key: String, sessionId: String?) {
        if (assistantJobs.remove(key) != null && sessionId != null) notifyTimelineChanged(sessionId)
    }

    fun clearTransientAssistantStreams(prefix: String? = null, sessionId: String? = null) {
        val removed = assistantJobs.keys.filter { key ->
            (prefix == null || key.startsWith(prefix)) && (sessionId == null || assistantJobs[key]?.sessionId == sessionId)
        }
        removed.forEach(assistantJobs::remove)
        val target = sessionId ?: chatInputCoordinator.activeChatSessionId
        if (removed.isNotEmpty() && target != null) notifyTimelineChanged(target)
    }

    fun capabilityCardSummary(sessionId: String, decision: org.mobileagent.v2.app.orchestration.OrchestrationDecision, fallback: String): String =
        chatInputCoordinator.capabilityCardSummary(sessionId, decision, fallback)

    fun capabilitySummary(card: MarsCapabilityCard, sessionId: String): String = when (card) {
        MarsCapabilityCard.HASH_AUDIT -> runCatching {
            audit.sessions(limit = 1).firstOrNull()?.let {
                activityBoard.record(
                    Module.BACKGROUND_CAPABILITY, Status.SUCCEEDED, card.title,
                    "已读取最近的审计记录，共 ${it.steps} 步，执行了 ${it.executedActions} 次操作。", sessionId,
                )
                "最近审计记录 · ${it.status} · ${it.steps} 步 · ${it.executedActions} 次执行"
            } ?: "暂无本地审计记录。"
        }.getOrElse {
            "暂时无法读取本地审计记录。".also { message ->
                activityBoard.record(Module.BACKGROUND_CAPABILITY, Status.FAILED, card.title, message, sessionId)
            }
        }
        MarsCapabilityCard.QUANT_RECONCILE -> runCatching {
            val state = featureProvider().quantRuntime.quantController.state()
            val result = state.parityReport?.let { if (it.passed) "最近对账通过。" else "最近对账发现差异。" }
            "当前数据集 ${state.activeDatasetId} · ${state.activeSymbol}。" +
                (result ?: "暂无对账结果。")
        }.getOrDefault("暂时无法读取本地量化面板状态。")
        MarsCapabilityCard.WORKSTATION_TERMINAL, MarsCapabilityCard.SECURITY_RANGE -> card.summary
    }

    fun appendVoiceCapabilityCards(
        sessionId: String,
        cards: List<MarsCapabilityCard>,
        explicitlyRequested: Boolean? = null,
    ) {
        chatInputCoordinator.appendChatReply(
            sessionId, cards.joinToString("\n") { capabilitySummary(it, sessionId) },
            cardJson = explicitlyRequested?.let { CapabilityCardCodec.encodeTimelineCapabilityCards(cards, it) } ?: MarsCapabilityCard.encode(cards),
        )
    }

    fun proposeSoulFromUserInput(sessionId: String, text: String) {
        memoryRuntime.proposeSoulFromUserInput(sessionId, text) { sid, kind, content, cardJson ->
            serviceRegistry.chatHistory.appendMessage(sid, ChatRole.SYSTEM, kind, content, cardJson)
        }
    }

    fun webResearchSnapshot(sessionId: String): WebResearchContext.Snapshot? =
        serviceRegistry.chatHistory.webResearchSnapshot(
            sessionId,
            developerMode = chatInputCoordinator.developerToolsEnabled(),
            locale = interactionLocale(sessionId = sessionId),
        )

    fun accessibilityConnected(): Boolean =
        accessibilityHealth.state() == AccessibilityHealthChecker.State.CONNECTED

    fun launcherPackages(): Set<String> = Mode1RuntimeState.launcherPackages(appContext)

    fun deviceControlRejection(task: org.mobileagent.v2.app.orchestration.OrchestrationTask? = null): org.mobileagent.v2.app.orchestration.OrchestrationRejection? {
        val state = accessibilityHealth.state()
        val rejection = state.rejectionFor(task) ?: return null
        taskHandler.post { mode1.activity?.showAccessibilityRecovery() }
        return rejection
    }

    fun effectiveAutonomyLevel(): MarsAutonomyLevel =
        if (elderCare) MarsAutonomyLevel.SUPERVISED
        else MarsControlPrefsStore.load(appContext).effectiveAutonomyLevel(elderCare = elderCare)

    fun interactionLocale(text: String = "", sessionId: String? = chatInputCoordinator.activeChatSessionId): Locale =
        speechPreferences.locale(sessionId, text)

    fun conversationPersona(): PersonaPreference =
        runCatching { soulDocument.persona() }.getOrDefault(PersonaPreference.DEFAULT)

    fun personaConfigurationSnapshot(): PersonaConfigurationSnapshot =
        soulDocument.configurationSnapshot(speechPreferences.languageMode())

    fun restorePersonaConfiguration(snapshot: PersonaConfigurationSnapshot) {
        soulDocument.restoreConfiguration(snapshot.persona)
        speechPreferences.setLanguageMode(snapshot.language)
    }

    fun mode1ExecutionActive(): Boolean = Mode1RuntimeState.isExecutionActive(
        runThreadPresent = mode1.runThread != null,
        firstHopInFlight = mode1.firstHopInFlight,
        runningTask = mode1.runningTask,
    )

    fun assistantProgress(sessionId: String): List<ChatMessage> =
        assistantJobs.values.filter { it.sessionId == sessionId && (it.content.isNotBlank() || it.swarmProgress != null) }

    fun webResearchProgress(sessionId: String): List<ChatMessage> = webResearchJobs.progressFor(sessionId)

    fun effectiveVoiceSettings(
        settings: org.mobileagent.v2.app.voice.VoiceUserSettings,
        cloud: org.mobileagent.v2.app.EncryptedConfigStore.CloudSettings?,
    ): org.mobileagent.v2.app.voice.VoiceUserSettings {
        val mode = experience.mode
        val selected = org.mobileagent.v2.app.model.resolveEffectiveVoiceSettings(settings, cloud)
        val dialectAudio = experience.dialectAudio
        val routed = mode.voiceSettings(selected, dialectAudio)
        return if (mode == MarsExperienceMode.ELDER_CARE && dialectAudio &&
            routed.priorityOrder == listOf(org.mobileagent.v2.spi.voice.VoiceEngineKind.CASCADE_FALLBACK)
        ) mode.voiceSettings(settings, true) else routed
    }

    fun changeExperienceMode(next: MarsExperienceMode) {
        val previous = experience.mode
        if (next == previous) return
        experience.setMode(next)
        MarsDiagLog.elderCareSwitch(previous, next)
        elderCareRuntime.onModeChanged()
        featureProvider().voiceSessionRuntime.stopPersonaVoicePreview()
        featureProvider().voiceInteractionRuntime.stopScreenDecisionSpeech()
        featureProvider().stopChatReadAloud()
        featureProvider().voiceInteractionRuntime.stopTaskProgressTts()
        if (next == MarsExperienceMode.ELDER_CARE) {
            featureProvider().cancelPriceComparisonIfInitialized()
            featureProvider().evictQuantCacheIfInitialized()
        }
        runVoiceIo { featureProvider().voiceSessionRuntime.voiceOrchestrator.stopSession("experience_mode_changed") }
    }

    fun cancelActiveForegroundTask(): Boolean = Mode1RuntimeState.cancelForeground(
        state = mode1, stopAgyAcpTurn = serviceRegistry::stopCurrentAgyAcpTurn,
        releaseLease = { lease -> guiLease.release(lease) },
        stopActiveVoice = {
            val runtime = featureProvider().voiceSessionRuntimeIfInitialized()
            if (runtime != null && runtime.isVoiceOrchestratorInitialized() && runtime.voiceOrchestrator.currentUiState().isActive) {
                runVoiceIo { runtime.voiceOrchestrator.stopSession("user_cancel") }
                true
            } else false
        },
    )

    fun installRuntimeHooks() {
        executorOwner.registerShutdownHook {
            if (trajectoryFeedbackExecutorLazy.isInitialized()) runCatching { trajectoryFeedbackExecutorLazy.value.shutdownNow() }
            if (trajectoryMaintenanceLazy.isInitialized()) runCatching { trajectoryMaintenanceLazy.value.shutdownNow() }
            if (proactiveWatcherSchedulerLazy.isInitialized()) runCatching { proactiveWatcherSchedulerLazy.value.stop() }
        }
        memoryRuntime.proactiveWatcherEngine.setOnAlertEmitted { alert ->
            taskHandler.post {
                runCatching { ProactiveAlertNotifier(appContext).notifyAlert(alert) }
            }
        }
        memoryRuntime.proactiveWatcherEngine.setHostWatcherSyncer {
            AbelHostWatcherBridge.syncHostAlertsIfConnected(memoryRuntime.proactiveWatcherEngine)
        }
        memoryRuntime.proactiveWatcherStore.setOnWatchersChangedListener {
            proactiveWatcherScheduler.syncSystemJob()
        }
        proactiveWatcherScheduler.start()
        val progressiveCapabilities = VariantCapabilityProvider {
            RuntimeCapabilitySnapshot(
                remoteNodeOnline = !elderCare && featureProvider().remoteConnection() != null,
                accessibilityAlive = accessibilityConnected(),
                registeredTools = serviceRegistry.chatToolRegistry.registeredToolNames(),
            )
        }
        val progressiveFlags: () -> CognitivePruningFlags = {
            CognitivePruningFlags(
                elderCare = elderCare,
                developerToolsEnabled = chatInputCoordinator.developerToolsEnabled(),
                priceComparisonEnabled = chatInputCoordinator.priceComparisonEnabled(),
            )
        }
        MarsVariantRuntime.configure(
            fastRouterClient = serviceRegistry.variantFastRouterClient,
            capabilityProvider = progressiveCapabilities,
            cognitiveFlagsProvider = progressiveFlags,
        )
        val progressiveController = serviceRegistry.variantSessionController
        ProgressiveSkillTools.registerAll(
            registry = serviceRegistry.chatToolRegistry,
            variantSessionController = progressiveController,
            capabilityProvider = progressiveCapabilities,
            flagsProvider = progressiveFlags,
            memoryProvider = { goal, namespace -> memoryRuntime.mergedVariantLessonMemory(goal, namespace) },
            emergencyStopBus = EmergencyStopBus.GLOBAL,
        )
        AutonomousMemoryTools.registerAll(
            registry = serviceRegistry.chatToolRegistry,
            workstreamStore = memoryRuntime.workstreamStore,
            lessonStore = memoryRuntime.agentLessonStore,
            lessonDistiller = memoryRuntime.agentLessonDistiller,
            namespaceMemoryProvider = { namespace, limit, budget ->
                runCatching { serviceRegistry.languageNoteStore.recallPromptMemory(namespace, limit, budget) }
                    .getOrDefault("")
            },
            emergencyStopBus = EmergencyStopBus.GLOBAL,
        )
        V36ModuleChatTools.registerAll(
            registry = serviceRegistry.chatToolRegistry,
            proactiveWatcherStore = memoryRuntime.proactiveWatcherStore,
            spaceChecklistStore = memoryRuntime.spaceChecklistStore,
            hostAgentGateway = hostAgentChatGateway.value,
            managedPhoneConfigProvider = { ManagedPhonePrefsStore.load(appContext) },
            managedPhoneStoreProvider = { managedPhoneToolStore.value },
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            elderCareProvider = { elderCare },
            onHostAgentProposed = { sid, proposal ->
                taskHandler.post {
                    mode1.activity?.takeUnless { it.isDestroyed }?.presentHostAgentProposalInChat(sid, proposal)
                }
            },
        )
        val videoOutputDir = VideoGalleryExporter.managedOutputDir(appContext)
        val videoAssetsDir = org.mobileagent.v2.app.video.VideoAssetRepository.managedAssetsDir(videoOutputDir)
        memoryRuntime.videoStudioStore.configureManagedDir(videoOutputDir)
        memoryRuntime.videoAssetRepository.configureAssetsDir(videoAssetsDir)
        val videoCloudConfigProvider: () -> org.mobileagent.v2.app.video.VideoCloudEndpointConfig? = {
            val loaded = runCatching { serviceRegistry.config.load() }.getOrNull()
            val key = loaded?.apiKey?.trim().orEmpty()
            val url = loaded?.baseUrl?.trim().orEmpty()
            if (loaded != null && key.isNotEmpty() && url.isNotEmpty()) {
                org.mobileagent.v2.app.video.VideoCloudEndpointConfig(baseUrl = url, apiKey = key)
            } else null
        }
        val videoNarrationSynth = org.mobileagent.v2.app.video.CompositeNarrationSynthesizer(
            cloudTts = org.mobileagent.v2.app.video.ByokCloudTtsSynthesizer(videoCloudConfigProvider),
            localTts = org.mobileagent.v2.app.video.AndroidTtsNarrationSynthesizer(appContext, EmergencyStopBus.GLOBAL),
            neuralLocalTts = org.mobileagent.v2.app.video.SherpaNeuralTtsSynthesizer(appContext, EmergencyStopBus.GLOBAL),
        )
        val videoImageGen = org.mobileagent.v2.app.video.ByokHttpSlideImageGenerator(videoCloudConfigProvider)
        val videoPreviewFrameSampler = org.mobileagent.v2.app.video.AndroidOffscreenSlideFrameSampler(
            appContext,
            EmergencyStopBus.GLOBAL,
        )
        val videoVisionPhysicsCritic = org.mobileagent.v2.app.video.ByokHttpVisionPhysicsCritic(
            configProvider = {
                val loaded = runCatching { serviceRegistry.config.load() }.getOrNull()
                    ?: return@ByokHttpVisionPhysicsCritic null
                val key = loaded.apiKey?.trim().orEmpty()
                val url = loaded.baseUrl?.trim().orEmpty()
                val primaryModel = loaded.primaryModel.trim().ifEmpty { loaded.model.trim() }
                if (key.isNotEmpty() && url.isNotEmpty() && primaryModel.isNotEmpty()) {
                    // imageModel slot carries the configured primary multimodal chat model for the critic.
                    org.mobileagent.v2.app.video.VideoCloudEndpointConfig(
                        baseUrl = url,
                        apiKey = key,
                        imageModel = primaryModel,
                    )
                } else null
            },
        )
        val cloudVideoClient = org.mobileagent.v2.app.video.MultiDialectCloudVideoClient(
            configProvider = {
                val loaded = runCatching { serviceRegistry.config.load() }.getOrNull() ?: return@MultiDialectCloudVideoClient null
                org.mobileagent.v2.app.video.VideoCloudProviderConfig.fromSettings(
                    presetRaw = loaded.videoCloudPreset,
                    baseUrl = loaded.videoCloudBaseUrl,
                    model = loaded.videoCloudModel,
                    mainApiKey = loaded.apiKey,
                    videoApiKey = loaded.videoCloudApiKey,
                    reuseMainApiKey = loaded.videoCloudReuseMainKey,
                )
            },
            emergencyStopCheck = EmergencyStopBus.GLOBAL::isKilled,
        )
        val cloudVideoRegistry = object : org.mobileagent.v2.app.video.CloudVideoProviderRegistry {
            override fun resolveDefault(): org.mobileagent.v2.app.video.CloudVideoProvider? {
                val loaded = runCatching { serviceRegistry.config.load() }.getOrNull() ?: return null
                val preset = org.mobileagent.v2.app.video.CloudVideoPreset.parse(loaded.videoCloudPreset)
                return if (preset == org.mobileagent.v2.app.video.CloudVideoPreset.LOCAL_ONLY) null else cloudVideoClient
            }
        }
        VideoStudioChatTools.registerAll(
            registry = serviceRegistry.chatToolRegistry,
            store = memoryRuntime.videoStudioStore,
            outputDir = videoOutputDir,
            renderer = AndroidNativeVideoRenderer(
                context = appContext,
                emergencyStopBus = EmergencyStopBus.GLOBAL,
                narrationSynthesizer = videoNarrationSynth,
                assetResolver = memoryRuntime.videoAssetRepository::resolveAssetPath,
                slideImageGenerator = videoImageGen,
                assetMetadataResolver = memoryRuntime.videoAssetRepository::get,
                cloudVideoClient = cloudVideoClient,
            ),
            assetRepository = memoryRuntime.videoAssetRepository,
            allowedImageRoots = listOf(appContext.filesDir, appContext.cacheDir),
            cloudRegistry = cloudVideoRegistry,
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            elderCareProvider = { elderCare },
            onVideoDelivered = { sid, payload ->
                if (!sid.isNullOrBlank()) {
                    runCatching {
                        serviceRegistry.chatHistory.appendMessage(
                            sessionId = sid,
                            role = ChatRole.ASSISTANT,
                            kind = org.mobileagent.v2.app.chat.ChatMessageKind.VIDEO_DELIVERY_CARD,
                            content = payload.title,
                            cardJson = payload.encode(),
                        )
                        taskHandler.post { notifyTimelineChanged(sid) }
                    }
                }
            },
            frameSampler = videoPreviewFrameSampler,
            visionCritic = videoVisionPhysicsCritic,
            onVideoProgress = ::publishVideoProgress,
        )
        org.mobileagent.v2.app.chat.tool.ChatImageGenerationTool.register(
            registry = serviceRegistry.chatToolRegistry,
            generator = videoImageGen,
            outputDir = File(appContext.filesDir, "generated_images"),
            referencePhotoProvider = { sid ->
                sid?.let { sessionVisualCache.peekLatest(it, System.currentTimeMillis()) }
            },
            thumbnailEncoder = org.mobileagent.v2.app.chat.ChatImageAttachment::encodeThumbnailJpeg,
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            elderCareProvider = { elderCare },
            onImageGenerated = { sid, img, _ ->
                if (!sid.isNullOrBlank()) {
                    sessionVisualCache.record(sid, img, System.currentTimeMillis())
                    runCatching {
                        serviceRegistry.chatHistory.appendMessage(
                            sessionId = sid,
                            role = ChatRole.ASSISTANT,
                            kind = ChatMessageKind.TEXT,
                            content = "已生成图片：${img.name}",
                            cardJson = org.mobileagent.v2.app.chat.ChatAttachmentPreview.from(img).encode(),
                        )
                        taskHandler.post { notifyTimelineChanged(sid) }
                    }
                }
            },
        )
        PhoneCapabilityChatTools.registerAll(
            registry = serviceRegistry.chatToolRegistry,
            probe = AndroidPhoneCapabilityProbe(appContext),
            launcher = AndroidPhoneCapabilityLauncher(appContext),
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            elderCareProvider = { elderCare },
        )
        val memorySearchHandler = MemorySearchToolHandler(
            indexService = memoryRuntime.memoryRagIndexService,
            coordinator = memoryRuntime.hybridMemoryRecallCoordinator,
            providerProvider = memoryRuntime::currentEmbeddingProvider,
        )
        serviceRegistry.chatToolRegistry.register(
            spec = MemorySearchToolHandler.SPEC,
            availabilityCheck = { true },
            executor = memorySearchHandler.executor(),
        )
        val hostRagSearchHandler = HostRagToolHandler(
            invoker = HostRagE1Invoker { input ->
                val provider = AbelHostCapabilityBridge.current()
                    ?: return@HostRagE1Invoker HostRagE1Result.Unavailable(
                        errorCode = "HOST_UNPAIRED",
                        message = "尚未配对电脑主机",
                    )
                provider.invokeLocalRagSearch(input)
            },
        )
        serviceRegistry.chatToolRegistry.register(
            spec = HostRagToolHandler.SPEC,
            availabilityCheck = { true },
            executor = hostRagSearchHandler.executor(),
        )
        progressiveController.refresh()
        MarsDiagLog.autoReportHook = { entry -> feedbackRuntime.autoDiagnosticsReporter.observeDiagEntry(entry) }
        val diagStore = MarsDiagLocalStore(File(appContext.filesDir, "home/mars_diag/recent_diag.jsonl"))
        MarsDiagLog.localFileHook = diagStore::append
        EmergencyStopBus.GLOBAL.addListener(emergencyRunListener(EmergencyStopBus.GLOBAL, { mode1.runThread }) {
            featureProvider().stopOverlayVoiceRelayIfInitialized()
            featureProvider().cancelPendingVoiceConfirmationIfInitialized()
        })
        TerminalEmergencyStopBinder.bind(
            bus = EmergencyStopBus.GLOBAL,
            gatewayProvider = { featureProvider().terminalGatewayIfInitialized() },
            executor = executorOwner.terminalStopExecutor,
            onSessionsTerminated = { source, killedCount ->
                runIo {
                    runCatching {
                        val nowMs = System.currentTimeMillis()
                        audit.append(
                            record = AuditLogStore.Record(
                                sessionId = "terminal-estop-$nowMs",
                                step = 1,
                                timestampMs = nowMs,
                                packageName = appContext.packageName,
                                rawBytes = 0,
                                dehydratedBytes = 0,
                                gate1Status = "TERMINAL_EMERGENCY_STOP",
                                gate1Ms = 0L,
                                slowBrainCalled = false,
                                detail = "source=${source.name},killed_sessions=$killedCount",
                                actionSummary = "终端急停终止 $killedCount 个活动进程组",
                            ),
                            sessionStatus = "HALTED_USER_KILL",
                            actionExecuted = true,
                            summary = "终端进程组急停（终止 $killedCount 个会话）",
                            updatedAtMs = nowMs,
                        )
                    }
                }
            },
            onError = { source, sanitizedError ->
                Log.w("V2TerminalStop", "Terminal emergency stop failed (source=${source.name}): $sanitizedError")
            },
        )
    }

    fun ensureInitializedAsync() = lifecycleCoordinator.ensureInitializedAsync()
    fun awaitRecovered(timeoutMillis: Long = 10_000L) = lifecycleCoordinator.awaitRecovered(timeoutMillis)
    fun runIo(task: () -> Unit) { lifecycleCoordinator.runIo(task) }
    fun runQuantIo(task: () -> Unit) { lifecycleCoordinator.runQuantIo(task) }
    fun runChatIo(task: () -> Unit) { lifecycleCoordinator.runChatIo(task) }
    fun runVoiceIo(task: () -> Unit) { lifecycleCoordinator.runVoiceIo(task) }
    fun runAfterVoiceToolReceipt(task: Runnable) { lifecycleCoordinator.runAfterVoiceToolReceipt(task) }
    fun runModelIo(task: () -> Unit) { lifecycleCoordinator.runModelIo(task) }
    fun resolveModelKey(settings: org.mobileagent.v2.app.model.ProviderModelSettings) = serviceRegistry.resolveModelKey(settings)
    fun budgetGuard(settings: org.mobileagent.v2.app.EncryptedConfigStore.CloudSettings) = securityTooling.budgetGuard(settings)
}
