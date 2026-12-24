package org.mobileagent.v2.app.runtime

import android.content.Context
import android.os.SystemClock
import java.util.UUID
import org.mobileagent.v2.app.BuildConfig
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopCapsule
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.InstalledAppResolver
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.MarsExperiencePreferences
import org.mobileagent.v2.app.MarsLocalizedCopy
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.remote.RemoteAuditedChatRuntime
import org.mobileagent.v2.app.remote.RemoteProjectExecutionRuntime
import org.mobileagent.v2.app.remote.androidWorkspaceExportTarget
import org.mobileagent.v2.app.shopping.ShoppingRuntimeModule
import org.mobileagent.v2.app.terminal.WorkstationRuntimeModule
import org.mobileagent.v2.app.terminal.WorkstationExecutors
import org.mobileagent.v2.app.terminal.AgentRunState
import org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType
import org.mobileagent.v2.app.voice.VoiceConversationTurn
import org.mobileagent.v2.app.voice.VoiceInteractionRuntime
import org.mobileagent.v2.app.voice.VoiceSessionRuntime
import org.mobileagent.v2.app.voice.VoiceTtsBridgeFactory
import org.mobileagent.v2.app.voice.VoiceVariantConversationTurn
import org.mobileagent.v2.app.voice.plugins.AndroidTextToSpeechBridge
import org.mobileagent.v2.app.voice.plugins.ExternalTtsProvider
import org.mobileagent.v2.app.voice.plugins.MarsSpeechPreferences
import org.mobileagent.v2.app.quant.QuantRuntimeModule

/**
 * Composition root for high-cost and interactive feature subgraphs: voice session/interaction,
 * quant, shopping, workstation/terminal, and remote audited execution.
 *
 * Every module is lazy; guard methods expose side-effect-free queries for exit, emergency stop,
 * memory trimming and memory-pressure paths.
 */
internal class RuntimeFeatureAssembler(
    private val appContext: Context,
    private val experience: MarsExperiencePreferences,
    private val speechPreferences: MarsSpeechPreferences,
    private val taskHandler: android.os.Handler,
    private val mode1: org.mobileagent.v2.app.mode1.Mode1RunState,
    private val activityBoard: CrossModuleActivityBoard,
    private val guiLease: GuiExecutionLease,
    private val externalTtsProvider: () -> ExternalTtsProvider?,
    private val coreProvider: () -> RuntimeCoreAssembler,
    private val genericChatConversation: (VoiceConversationTurn) -> OrchestrationDecision.DirectReply,
    private val variantChatConversation: (VoiceVariantConversationTurn) -> OrchestrationDecision.DirectReply,
) {
    private val elderCare: Boolean get() = experience.mode == MarsExperienceMode.ELDER_CARE

    val voiceTtsBridgeFactory: VoiceTtsBridgeFactory by lazy {
        VoiceTtsBridgeFactory(
            appContext = appContext,
            speechPreferences = speechPreferences,
            experience = experience,
            externalTtsProvider = { externalTtsProvider() },
            interactionLocale = { text, sid -> speechPreferences.locale(sid, text) },
            activeChatSessionId = { coreProvider().chatInputCoordinator.activeChatSessionId },
            personaConfigurationSnapshot = { coreProvider().personaConfigurationSnapshot() },
        )
    }

    private val voiceSessionRuntimeLazy = lazy {
        VoiceSessionRuntime(
            appContext = appContext, clock = coreProvider().clock,
            taskHandler = taskHandler, ttsFactory = voiceTtsBridgeFactory,
            elderCare = { elderCare }, speechPreferences = speechPreferences,
            soulDocument = coreProvider().soulDocument, config = coreProvider().serviceRegistry.config,
            modelPoolRouter = coreProvider().serviceRegistry.modelPoolRouter,
            fastBrainFirstHopCoordinator = workstationRuntime.fastBrainFirstHopCoordinator,
            fastBrainCatalogStore = workstationRuntime.fastBrainCatalogStore,
            userLocationProvider = coreProvider().userLocationProvider,
            variantSessionController = coreProvider().serviceRegistry.variantSessionController,
            orderAuditLedgerProvider = { coreProvider().orderAuditLedger },
            runIo = { task -> coreProvider().runIo(task) }, runVoiceIo = { task -> coreProvider().runVoiceIo(task) },
            runAfterVoiceToolReceipt = { task -> coreProvider().runAfterVoiceToolReceipt(task) },
            voiceTurnExecutor = coreProvider().executorOwner.voiceTurnExecutor,
            chatHistory = coreProvider().chatHistory, chatIoExecutor = coreProvider().executorOwner.chatIoExecutor,
            activeChatSessionId = { coreProvider().chatInputCoordinator.activeChatSessionId },
            interactionLocale = { text, sid -> speechPreferences.locale(sid, text) },
            canSpeakCheckout = { voiceInteractionRuntime.canSpeakCheckout() },
            setVoiceEstopBadge = { state -> EmergencyStopCapsule.setVoiceEstopState(state) },
            isDictationActive = { voiceInteractionRuntime.isChatDictating },
            isMeetingListening = { coreProvider().officeRuntime.isListening },
            onApprovalCaptureRequested = {
                coreProvider().officeRuntime.interruptListening()
                voiceInteractionRuntime.stopOverlayRelayIo()
                voiceInteractionRuntime.stopScreenDecisionSpeech()
                voiceInteractionRuntime.stopTaskProgressTts()
                voiceInteractionRuntime.stopChatReadAloud()
            },
            notifyHistoryChanged = { sid -> coreProvider().notifyTimelineChanged(sid) },
            accessibilityConnected = { coreProvider().accessibilityConnected() },
            emitFeedback = { event -> coreProvider().feedbackRuntime.emitFeedback(event) },
            beforeVoiceAudioStarts = {
                coreProvider().elderCareRuntime.stopCareQuickActionVoice()
                voiceInteractionRuntime.stopScreenDecisionSpeech()
                voiceInteractionRuntime.stopChatReadAloud()
                voiceInteractionRuntime.stopTaskProgressTts()
                coreProvider().feedbackRuntime.feedbackEngine.silenceForVoice()
            },
            prepareProgressTts = { voiceInteractionRuntime.prepareProgressTts() },
            stopTaskMilestone = { voiceInteractionRuntime.stopTaskMilestone() },
            cancelPendingVoiceToolConfirmation = { voiceInteractionRuntime.cancelPendingVoiceToolConfirmation() },
            onVoiceSessionEmergencyKill = { currentSessionId -> handleVoiceSessionEmergencyKill(currentSessionId) },
            webResearchSnapshot = { sid -> coreProvider().webResearchSnapshot(sid) },
            promptData = { sid, ids -> activityBoard.promptData(sid, ids) },
            conversationPersona = { coreProvider().conversationPersona() },
            semanticContext = { history, web, activity, persona ->
                coreProvider().chatInputCoordinator.semanticContext(history, web, activity, persona)
            },
            recordSemanticRouterErrorAudit = { code, detail ->
                coreProvider().serviceRegistry.recordSemanticRouterErrorAudit(code, detail)
            },
            voiceTaskDispatcherProvider = { voiceInteractionRuntime.voiceTaskDispatcher.get() },
            priceComparisonEnabled = { coreProvider().chatInputCoordinator.priceComparisonEnabled() },
            priceCompareStart = { query, canStart ->
                shoppingRuntime.priceCompareUiController.startComparison(query, canStart = canStart)
            },
            priceCompareStatusLine = { shoppingRuntime.priceCompareUiController.currentState().statusLine },
            recordDeviceFirstHop = { goal, plan, sid ->
                coreProvider().chatInputCoordinator.recordDeviceFirstHop(goal, plan, sid)
            },
            clarificationMemory = { history -> coreProvider().memoryRuntime.clarificationMemory(history) },
            deviceControlRejection = { coreProvider().deviceControlRejection() },
            voiceRouteContext = { coreProvider().chatInputCoordinator.voiceRouteContext() },
            admitVoiceDeviceTool = { goal, crossApp, current ->
                voiceInteractionRuntime.admitVoiceDeviceTool(goal, crossApp, current)
            },
            voiceChannelRejection = { task, canStart ->
                coreProvider().chatInputCoordinator.voiceChannelRejection(task, canStart)
            },
            submitSupplement = { sid, text -> coreProvider().activeTaskSteering.tryOffer(sid, text) },
            rememberPreference = { text -> coreProvider().memoryRuntime.rememberChatPreference(text) },
            screenInspection = { goal, sid, current ->
                coreProvider().screenRiskRuntime.screenRiskDecision(goal, sid, current)
            },
            exposeDeveloperCapabilities = { coreProvider().chatInputCoordinator.exposeDeveloperCapabilities() },
            handlePendingProjectPlan = { sid, utterance -> remoteProjectRuntime.handlePendingProjectPlan(sid, utterance) },
            localSentinel = { text -> quantRuntime.localIntentSentinel.tryHandle(text) },
            autonomyLevelProvider = { coreProvider().effectiveAutonomyLevel() },
            hasRecentModuleActivity = { activityBoard.recent().isNotEmpty() },
            confirmCareRecognition = if (elderCare) {
                { result, current -> coreProvider().elderCareRuntime.confirmCareRecognition(result, current) }
            } else null,
            startVoiceBackgroundTask = { task, canStart, sid ->
                voiceInteractionRuntime.startVoiceBackgroundTask(task, canStart, sid)
            },
            recordVoiceUserInput = { sid, text, engine -> voiceInteractionRuntime.recordVoiceUserInput(sid, text, engine) },
            genericChatConversation = { turn -> genericChatConversation(turn) },
            variantChatConversation = { turn -> variantChatConversation(turn) },
            appendVoiceCapabilityCards = { sid, cards -> coreProvider().appendVoiceCapabilityCards(sid, cards) },
        )
    }
    val voiceSessionRuntime: VoiceSessionRuntime get() = voiceSessionRuntimeLazy.value
    fun voiceSessionRuntimeIfInitialized(): VoiceSessionRuntime? =
        if (voiceSessionRuntimeLazy.isInitialized()) voiceSessionRuntimeLazy.value else null

    private val voiceInteractionRuntimeLazy = lazy {
        VoiceInteractionRuntime(
            appContext = appContext, taskHandler = taskHandler,
            ttsFactory = voiceTtsBridgeFactory, voiceSession = { voiceSessionRuntime },
            activeChatSessionId = { coreProvider().chatInputCoordinator.activeChatSessionId },
            interactionLocale = { text, sid -> speechPreferences.locale(sid, text) },
            isMode1Running = { mode1.runningTask },
            refreshTaskOverlay = { mode1.activeService?.refreshTaskOverlay() },
            refreshChatReadAloud = { mode1.activity?.refreshChatReadAloud() },
            canDictateChatUi = { mode1.activity?.canDictateChat() == true },
            canStartDirectDictationUi = { mode1.activity?.canStartDirectDictation() == true },
            isMeetingListening = { coreProvider().officeRuntime.isListening },
            isMeetingActive = { coreProvider().officeRuntime.meetingMinutes.snapshot().isActive },
            onChatDictated = { sid, text -> mode1.activity?.appendChatDictation(sid, text) },
            onChatDictationError = { error -> mode1.activity?.showChatDictationError(error) },
            fastBrainFirstHopCoordinator = workstationRuntime.fastBrainFirstHopCoordinator,
            feedbackProfile = { coreProvider().feedbackRuntime.feedbackEngine.currentProfile() },
            isSystemMutedOrDndNow = { coreProvider().feedbackRuntime.feedbackEngine.isSystemMutedOrDndNow() },
            tryOfferSteering = { sid, text -> coreProvider().activeTaskSteering.tryOffer(sid, text) },
            onSteeringAccepted = { sid ->
                mode1.traceSteeringAccepted?.invoke(sid)
                mode1.activity?.runOnUiThread { mode1.activity?.timelineSection?.appendLiveEvent("已补充要求") }
            },
            speechObserve = { text, sid -> speechPreferences.observe(text, sid) },
            runModelIo = { task -> coreProvider().runModelIo(task) },
            screenRiskDecision = { goal, sid, current ->
                coreProvider().screenRiskRuntime.screenRiskDecision(goal, sid, current)
            },
            appendChatReply = { sid, text -> coreProvider().chatInputCoordinator.appendChatReply(sid, text) },
            announceScreenRisk = { decision, locale, current ->
                coreProvider().screenRiskRuntime.announce(decision, locale, current)
            },
            appendVoiceCapabilityCards = { sid, cards, explicit ->
                coreProvider().appendVoiceCapabilityCards(sid, cards, explicit)
            },
            exposeDeveloperCapabilities = { coreProvider().chatInputCoordinator.exposeDeveloperCapabilities() },
            rememberChatPreference = { text -> coreProvider().memoryRuntime.rememberChatPreference(text) },
            proposeSoulFromUserInput = { sid, text -> coreProvider().proposeSoulFromUserInput(sid, text) },
            chatHistory = coreProvider().chatHistory, activityBoard = activityBoard,
            fastBrainPrimitiveRouter = workstationRuntime.fastBrainPrimitiveRouter,
            voiceRouteContext = { coreProvider().chatInputCoordinator.voiceRouteContext() },
            deviceControlRejection = { coreProvider().deviceControlRejection() }, elderCare = { elderCare },
            recentCareConfirmationMatches = { goal, generation ->
                coreProvider().elderCareRuntime.recentCareConfirmationMatches(goal, generation)
            },
            confirmCareGoal = { goal, audible, requireAudio, enableVoiceReply ->
                coreProvider().elderCareRuntime.confirmCareGoal(goal, audible, requireAudio, enableVoiceReply)
            },
            voiceChannelRejection = { task, canStart ->
                coreProvider().chatInputCoordinator.voiceChannelRejection(task, canStart)
            },
            priceCompareStart = { query, canStart ->
                shoppingRuntime.priceCompareUiController.startComparison(query, canStart = canStart)
            },
            priceCompareStatusLine = { shoppingRuntime.priceCompareUiController.currentState().statusLine },
            priceComparisonEnabled = { coreProvider().chatInputCoordinator.priceComparisonEnabled() },
            configLoad = { coreProvider().serviceRegistry.config.load() },
            budgetGuard = { settings -> coreProvider().budgetGuard(settings) },
            webFetcherProvider = { coreProvider().serviceRegistry.webFetcher },
            activeTaskSteering = coreProvider().activeTaskSteering,
            webResearchExecutor = coreProvider().executorOwner.webResearchExecutor, clock = coreProvider().clock,
            webResearchJobs = coreProvider().webResearchJobs,
            embeddedNodeProvider = { coreProvider().embeddedNode.value },
            developerToolsEnabled = { coreProvider().chatInputCoordinator.developerToolsEnabled() },
            emitFeedbackCue = { cue -> coreProvider().feedbackRuntime.emitFeedbackCue(cue) },
            structuredSearch = { query, limit, stillRunning ->
                coreProvider().serviceRegistry.workstationWebTools.searchStructuredUris(query, limit, stillRunning)
            },
            workstationPendingFinalReviewRunId = {
                (workstationRuntime.workstationController.state().agentState as? AgentRunState.PendingFinalReview)?.runId
            },
            workstationConfirmFinalReview = { runId -> workstationRuntime.workstationController.confirmFinalReview(runId) },
            workstationAgentStateName = {
                workstationRuntime.workstationController.state().agentState.javaClass.simpleName
            },
            effectiveAutonomyLevel = { coreProvider().effectiveAutonomyLevel() },
            startVoiceWorkstation = { task, sid, admit ->
                workstationRuntime.startChatWorkstation(task, sid) {
                    admit() && workstationRuntime.workstationController.state().agentState !is AgentRunState.PendingFinalReview
                }
            },
            startVoiceQuantTuning = { goal, admit, canContinue, sid ->
                quantRuntime.quantController.startVoiceTuning(goal, admit, canContinue, sid)
            },
            modelPoolProvider = { coreProvider().serviceRegistry.loadModelPool() },
        )
    }
    val voiceInteractionRuntime: VoiceInteractionRuntime get() = voiceInteractionRuntimeLazy.value

    private val quantRuntimeLazy = lazy {
        QuantRuntimeModule(
            appContext = appContext,
            ioExecutorProvider = { coreProvider().executorOwner.executors.quantExecutor },
            clock = coreProvider().clock,
            loadSettings = { coreProvider().serviceRegistry.config.load() },
            budgetGuardFor = { settings -> coreProvider().securityTooling.budgetGuard(settings) },
            loadControl = { org.mobileagent.v2.app.ui.input.MarsControlPrefsStore.load(appContext) },
            activityBoard = activityBoard,
            activeSessionId = { coreProvider().chatInputCoordinator.activeChatSessionId },
            appendReply = { sid, text, cardJson ->
                coreProvider().chatInputCoordinator.appendChatReply(sid, text, cardJson = cardJson)
            },
            accessibilityConnected = { coreProvider().accessibilityConnected() },
            elderCare = { elderCare },
            activeTaskRunning = { mode1.runningTask },
            isEmergencyStopped = { EmergencyStopBus.GLOBAL.isKilled() },
            storeProvider = { coreProvider().serviceRegistry.store },
            auditProvider = { coreProvider().audit },
        )
    }
    val quantRuntime: QuantRuntimeModule get() = quantRuntimeLazy.value

    private val workstationRuntimeLazy = lazy {
        WorkstationRuntimeModule(
            appContext = appContext,
            clock = coreProvider().clock,
            guiLease = guiLease,
            activityBoard = activityBoard,
            storeProvider = { coreProvider().serviceRegistry.store },
            configProvider = { coreProvider().serviceRegistry.config.load() },
            budgetGuardProvider = { settings -> coreProvider().budgetGuard(settings) },
            executorsProvider = {
                val executors = coreProvider().executorOwner.executors
                WorkstationExecutors(
                    io = executors.workstationIoExecutor,
                    agent = executors.workstationAgentExecutor,
                    batch = executors.workstationBatchExecutor,
                    subagent = executors.workstationSubagentExecutor,
                )
            },
            deviceControlRejection = { coreProvider().deviceControlRejection() },
            emitFirstHopFeedback = { plan -> coreProvider().feedbackRuntime.emitFirstHopFeedback(plan) },
            effectiveAutonomyLevel = { coreProvider().effectiveAutonomyLevel() },
            lessonContext = { projectDir, goal ->
                coreProvider().memoryRuntime.lessonRecallContext(
                    org.mobileagent.v2.app.memory.LessonScope.WORKSTATION,
                    queryText = "$projectDir\n$goal", limit = 3, charBudget = 1_000,
                )
            },
            onLessonObservation = { observation -> coreProvider().memoryRuntime.distillLessonAsync(observation) },
            webToolsProvider = { coreProvider().serviceRegistry.workstationWebTools },
            auditProvider = { coreProvider().audit },
            chatHistory = { coreProvider().chatHistory },
            activeChatSessionId = { coreProvider().chatInputCoordinator.activeChatSessionId },
            elderCare = { elderCare },
            emergencyKilled = { EmergencyStopBus.GLOBAL.isKilled() },
            runIo = { task -> coreProvider().runIo(task) },
            runChatIo = { task -> coreProvider().runChatIo(task) },
            runModelIo = { task -> coreProvider().runModelIo(task) },
            appendChatReply = { sid, text -> coreProvider().chatInputCoordinator.appendChatReply(sid, text) },
            notifyTimelineChanged = { sid -> coreProvider().notifyTimelineChanged(sid) },
            isActivityDestroyed = { mode1.activity?.isDestroyed == true },
            updateAssistantStream = { key, sid, content -> coreProvider().updateAssistantStream(key, sid, content) },
            clearTransientAssistantStreams = { prefix -> coreProvider().clearTransientAssistantStreams(prefix = prefix) },
            publishExecutionTrace = { sid, event -> coreProvider().publishExecutionTrace(sid, event) },
            liveExecutionTrace = { sid, engine, runId -> coreProvider().liveExecutionTrace(sid, engine, runId) },
            projectExecutionBackendProvider = { remoteProjectRuntime.projectExecutionBackend },
            timelineRetries = coreProvider().timelineRetries,
            ensurePosixWorkspaceRoot = { remoteProjectRuntime.ensurePosixWorkspaceRoot() },
            modelPoolProvider = { coreProvider().serviceRegistry.loadModelPool() },
            modelPoolRouter = coreProvider().serviceRegistry.modelPoolRouter,
            agentHookRegistry = coreProvider().serviceRegistry.agentHookRegistry,
        )
    }
    val workstationRuntime: WorkstationRuntimeModule get() = workstationRuntimeLazy.value
    val workstationControllerProviderBridge = DeferredProvider { workstationRuntime.workstationController }

    private val shoppingRuntimeLazy = lazy {
        ShoppingRuntimeModule(
            registryProvider = { workstationRuntime.skillRegistryStore },
            skillBridgeProvider = { workstationRuntime.workstationSkillBridge },
            guiDriverProvider = { workstationRuntime.guiCapabilityDriver },
            captureProvider = {
                Mode1AccessibilityService.current?.screenObserver?.let { observer ->
                    runCatching { observer.observeCapture() }.getOrNull()
                }
            },
            ioExecutorProvider = { coreProvider().executorOwner.priceCompareExecutor },
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            guiLease = guiLease,
            resolveInstalledPackage = { packageName ->
                InstalledAppResolver.forContext(appContext, EmergencyStopBus.GLOBAL).resolve(packageName = packageName)
            },
            mainHandler = taskHandler,
            activityBoard = activityBoard,
            emitFeedback = { event -> coreProvider().feedbackRuntime.emitFeedback(event) },
        )
    }
    val shoppingRuntime: ShoppingRuntimeModule get() = shoppingRuntimeLazy.value

    val remoteProjectRuntime: RemoteProjectExecutionRuntime by lazy {
        RemoteProjectExecutionRuntime(
            workstationControllerProvider = { workstationControllerProviderBridge.get() },
            connectionProvider = { remoteConnection() },
            clearRemoteQuestions = { remoteAuditedChatRuntime.clearRemoteQuestions() },
            runIo = { task -> coreProvider().runIo(task) },
            appendChatReply = { sid, text -> coreProvider().chatInputCoordinator.appendChatReply(sid, text) },
            activeSessionId = { coreProvider().chatInputCoordinator.activeChatSessionId },
            exportStorage = { androidWorkspaceExportTarget(appContext) },
            bootstrapManagerProvider = { workstationRuntime.bootstrapManager },
        )
    }

    val remoteAuditedChatRuntime: RemoteAuditedChatRuntime by lazy {
        RemoteAuditedChatRuntime(
            postChatIo = { task -> coreProvider().runChatIo(task) },
            postModelIo = { task -> coreProvider().runModelIo(task) },
            postMain = { task -> taskHandler.post(task) },
            postMainDelayed = { delayMs, task -> taskHandler.postDelayed(task, delayMs) },
            nowMs = { SystemClock.elapsedRealtime() },
            isElderCare = { elderCare },
            activeSessionId = { coreProvider().chatInputCoordinator.activeChatSessionId },
            emergencyGeneration = { EmergencyStopBus.GLOBAL.dispatchGeneration() },
            config = { coreProvider().serviceRegistry.config.load() },
            appendChat = { sessionId, text, kind, usage, cardJson, messageId, role ->
                coreProvider().chatInputCoordinator.appendChatReply(
                    sessionId = sessionId,
                    text = text,
                    kind = kind ?: org.mobileagent.v2.app.chat.ChatMessageKind.TEXT,
                    usage = usage,
                    cardJson = cardJson,
                    messageId = messageId ?: UUID.randomUUID().toString(),
                    role = role ?: org.mobileagent.v2.app.chat.ChatRole.ASSISTANT,
                )
            },
            saveConfirmationCard = { sessionId, messageId, card ->
                runCatching {
                    coreProvider().chatHistory.appendMessage(
                        sessionId, org.mobileagent.v2.app.chat.ChatRole.ASSISTANT,
                        org.mobileagent.v2.app.chat.ChatMessageKind.REMOTE_COMMAND_CONFIRMATION_CARD,
                        card.content, card.encode(), messageId = messageId,
                    )
                }.getOrNull() != null
            },
            updateConfirmationCard = { sessionId, messageId, card ->
                coreProvider().chatHistory.updateRemoteConfirmation(sessionId, messageId, card.content, card.encode())
            },
            notifyTimelineChanged = { sessionId -> coreProvider().notifyTimelineChanged(sessionId) },
            recordVariantOutcome = { variantId, outcome ->
                runCatching { coreProvider().serviceRegistry.variantSessionController.recordTurnOutcome(variantId, outcome) }
            },
            refreshVariantSession = { coreProvider().serviceRegistry.variantSessionController.refresh() },
            backendFor = { connection -> remoteProjectRuntime.executionBackendFor(connection) },
        )
    }

    private val guards = LazyFeatureGuards(
        isVoiceInteractionInitialized = { voiceInteractionRuntimeLazy.isInitialized() },
        stopOverlayVoiceRelay = { voiceInteractionRuntimeLazy.value.stopOverlayVoiceRelay() },
        isVoiceOrchestratorInitialized = {
            voiceSessionRuntimeLazy.isInitialized() && voiceSessionRuntimeLazy.value.isVoiceOrchestratorInitialized()
        },
        stopVoiceOrchestrator = { reason -> voiceSessionRuntimeLazy.value.voiceOrchestrator.stopSession(reason) },
        isWorkstationControllerInitialized = {
            workstationRuntimeLazy.isInitialized() && workstationRuntimeLazy.value.isWorkstationControllerInitialized()
        },
        shutdownWorkstation = { workstationRuntimeLazy.value.shutdownForAppExitIfInitialized() },
        isTerminalGatewayInitialized = {
            workstationRuntimeLazy.isInitialized() && workstationRuntimeLazy.value.terminalGatewayIfInitialized() != null
        },
        cancelPendingVoiceToolConfirmation = {
            voiceInteractionRuntimeLazy.value.cancelPendingVoiceToolConfirmation()
        },
    )

    fun isVoiceInteractionRuntimeInitialized(): Boolean = voiceInteractionRuntimeLazy.isInitialized()
    fun isVoiceOrchestratorInitialized(): Boolean =
        voiceSessionRuntimeLazy.isInitialized() && voiceSessionRuntimeLazy.value.isVoiceOrchestratorInitialized()
    fun stopOverlayVoiceRelayIfInitialized() = guards.stopOverlayVoiceRelayIfInitialized()
    fun stopVoiceOrchestratorIfInitialized(reason: String) = guards.stopVoiceOrchestratorIfInitialized(reason)
    fun shutdownWorkstationIfInitialized() = guards.shutdownWorkstationIfInitialized()
    fun cancelPendingVoiceConfirmationIfInitialized() = guards.cancelPendingVoiceConfirmationIfInitialized()

    fun terminalGatewayIfInitialized(): org.mobileagent.v2.app.terminal.NativeTerminalEngineGateway? =
        if (workstationRuntimeLazy.isInitialized()) workstationRuntimeLazy.value.terminalGatewayIfInitialized() else null

    fun stopChatReadAloudIfInitialized() {
        if (voiceInteractionRuntimeLazy.isInitialized()) voiceInteractionRuntimeLazy.value.stopChatReadAloud()
    }

    fun stopChatReadAloud() = voiceInteractionRuntime.stopChatReadAloud()

    fun cancelPriceComparisonIfInitialized() {
        if (shoppingRuntimeLazy.isInitialized()) shoppingRuntimeLazy.value.cancelPriceComparisonIfCreated()
    }

    fun evictQuantCacheIfInitialized() {
        if (quantRuntimeLazy.isInitialized()) quantRuntimeLazy.value.evictQuantCacheIfCreated()
    }

    fun trimQuantCacheIfCreated(level: Int) {
        quantRuntime.trimQuantCacheIfCreated(level)
    }

    fun onTrimMemory(level: Int) {
        LazyCleanupSequence(
            listOf(
                LazyCleanupStep(
                    name = "quant",
                    isInitialized = { quantRuntimeLazy.isInitialized() },
                    cleanup = { quantRuntimeLazy.value.trimQuantCacheIfCreated(level) },
                ),
                LazyCleanupStep(
                    name = "voice-local-asr",
                    isInitialized = { voiceSessionRuntimeLazy.isInitialized() },
                    cleanup = { voiceSessionRuntimeLazy.value.releaseLocalAsrModelIfNeeded(level) },
                ),
            ),
        ).runInitialized()
    }

    fun remoteConnection(
        cloud: org.mobileagent.v2.app.EncryptedConfigStore.CloudSettings = coreProvider().serviceRegistry.config.load(),
    ): org.mobileagent.v2.app.terminal.RemoteNodeConnectionConfig? =
        remoteAuditedChatRuntime.remoteConnection(cloud)

    fun handleVoiceSessionEmergencyKill(currentSessionId: String?) {
        coreProvider().submitLatestTrajectoryFeedback(TrajectoryFeedbackType.EMERGENCY_STOP)
        coreProvider().elderCareRuntime.onEmergencyStop()
        voiceInteractionRuntime.stopScreenDecisionSpeech()
        voiceInteractionRuntime.stopChatReadAloud()
        voiceInteractionRuntime.stopTaskProgressTts()
        cancelPendingVoiceConfirmationIfInitialized()
        coreProvider().feedbackRuntime.emitFeedbackCue(org.mobileagent.v2.app.feedback.MarsFeedbackCue.HARD_STOP)
        val locale = speechPreferences.locale(currentSessionId ?: coreProvider().chatInputCoordinator.activeChatSessionId)
        voiceInteractionRuntime.speakProgressHandsFree(
            MarsLocalizedCopy.text(MarsLocalizedCopy.Line.EMERGENCY_STOP, locale),
            locale, EmergencyStopBus.GLOBAL::isKilled, true,
        )
    }
}
