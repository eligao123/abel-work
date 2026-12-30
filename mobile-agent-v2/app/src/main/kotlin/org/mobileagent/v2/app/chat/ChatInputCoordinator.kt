package org.mobileagent.v2.app.chat

import android.content.Context
import android.util.Log
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.CrossModuleActivityBoard.Module
import org.mobileagent.v2.app.CrossModuleActivityBoard.Status
import org.mobileagent.v2.app.fastbrain.DeviceEnvironmentProfile
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.HttpsCloudSlowBrain
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.app.PersonaPreference
import org.mobileagent.v2.app.PersonaTextImportParser
import org.mobileagent.v2.app.analyst.AnalystCommand
import org.mobileagent.v2.app.analyst.MarketAnalyst
import org.mobileagent.v2.app.analyst.TencentDailyMarketData
import org.mobileagent.v2.app.fastbrain.FastBrainRouteContext
import org.mobileagent.v2.app.fastbrain.FirstHopPlan
import org.mobileagent.v2.app.orchestration.IntentClarifier
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationRejection
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.app.orchestration.SemanticRouteContext
import org.mobileagent.v2.app.orchestration.ShellSlashCommand
import org.mobileagent.v2.app.quant.QuantPanelState
import org.mobileagent.v2.app.quant.TuningState
import org.mobileagent.v2.app.terminal.AgentRunState
import org.mobileagent.v2.app.terminal.WorkstationController
import org.mobileagent.v2.app.terminal.containsRemoteSecret
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.voice.VoiceDispatchAttempt
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.WindowSecurityState
import java.util.UUID
import java.util.concurrent.TimeUnit

internal enum class ChatInputLane { WEB_RESEARCH, MODEL_IO }

internal data class SemanticContextInputs(
    val history: List<VoiceMemoryTurn>,
    val webResearch: String?,
    val activity: CrossModuleActivityBoard.PromptData?,
    val persona: PersonaPreference,
    val languageMode: LanguageMode,
    val deviceEnvironmentSummary: String?,
    val installedApps: List<String>,
    val guiAvailable: Boolean,
    val mode1Available: Boolean,
    val workstationAvailable: Boolean,
    val quantAvailable: Boolean,
    val quantPendingReview: Boolean,
    val priceCompareAvailable: Boolean,
    val soulProfile: String,
    val lessonMemory: String,
    val accessibilityConnected: Boolean,
)

internal data class FirstHopActivityEntry(
    val module: Module,
    val status: Status,
    val summary: String,
)

/** Pure routing, channel-admission and semantic-context assembly helpers. */
internal object ChatInputPolicy {
    fun routeLane(text: String): ChatInputLane =
        if (AnalystCommand.matches(text)) ChatInputLane.WEB_RESEARCH else ChatInputLane.MODEL_IO

    fun containsProtectedCredential(text: String, secrets: List<String?>): Boolean =
        containsRemoteSecret(text, null) || secrets.any { containsRemoteSecret(text, it) }

    fun voiceRouteContext(isFlagSecureWindow: Boolean, activePackageName: String?): FastBrainRouteContext =
        FastBrainRouteContext(isFlagSecureWindow = isFlagSecureWindow, activePackageName = activePackageName)

    fun semanticContext(inputs: SemanticContextInputs): SemanticRouteContext = with(inputs) {
        SemanticRouteContext(
            history = history,
            webResearch = webResearch,
            recentModuleActivity = activity,
            persona = persona,
            languageMode = languageMode,
            deviceEnvironmentSummary = deviceEnvironmentSummary,
            installedApps = installedApps,
            capabilitiesSummary = "gui_available=$guiAvailable mode1_available=$mode1Available " +
                "workstation_available=$workstationAvailable quant_available=$quantAvailable " +
                "quant_pending_review=$quantPendingReview " +
                "web_research_available=true price_compare_available=$priceCompareAvailable",
            soulProfile = soulProfile,
            lessonMemory = lessonMemory,
            accessibilityConnected = accessibilityConnected,
        )
    }

    fun capabilityCardSummary(
        decision: OrchestrationDecision,
        fallback: String,
        summaryOf: (MarsCapabilityCard) -> String,
    ): String = (decision as? OrchestrationDecision.DirectReply)?.capabilityCards?.takeIf { it.isNotEmpty() }
        ?.joinToString("\n") { summaryOf(it) } ?: fallback

    fun firstHopActivity(goal: String, plan: FirstHopPlan): FirstHopActivityEntry? = when (plan) {
        is FirstHopPlan.CompletedZeroToken ->
            FirstHopActivityEntry(Module.MODE1_GUI, Status.SUCCEEDED, plan.summary)
        is FirstHopPlan.BlockedHardStop -> {
            val summary = when {
                plan.requiresL2Approval -> "这一步需要你亲自确认，我先替你把关。"
                plan.reasonCode == "HALTED_USER_KILL" -> "急停已触发，操作已停止。"
                else -> "这一步没通过安全检查，操作未执行。"
            }
            FirstHopActivityEntry(Module.MODE1_GUI, Status.BLOCKED, summary)
        }
        is FirstHopPlan.ProceedToSlowBrain -> null
    }
}

internal object ChannelAdmissionPolicy {
    fun exposeDeveloperCapabilities(elderCare: Boolean): Boolean = !elderCare

    fun developerToolsEnabled(elderCare: Boolean, preferenceEnabled: Boolean): Boolean =
        exposeDeveloperCapabilities(elderCare) && preferenceEnabled

    fun priceComparisonEnabled(elderCare: Boolean, canUsePriceComparison: Boolean): Boolean =
        !elderCare && canUsePriceComparison

    fun workstationRejection(elderCare: Boolean, state: AgentRunState): OrchestrationRejection? {
        if (elderCare) return OrchestrationRejection("ELDER_CARE_TOOL_UNAVAILABLE", MarsExperienceMode.TOOLS_UNAVAILABLE)
        return when (state) {
            is AgentRunState.Planning, is AgentRunState.AwaitingPlanApproval ->
                OrchestrationRejection("WORKSTATION_PLAN_PENDING", "当前已有项目计划正在制定或等待批准，请先确认或取消。")
            is AgentRunState.Running, is AgentRunState.WaitingL2Approval ->
                OrchestrationRejection("WORKSTATION_BUSY", "工作站正在执行项目任务或等待 L2 审批，请先处理后再试。")
            is AgentRunState.PendingFinalReview ->
                OrchestrationRejection("WORKSTATION_REVIEW_PENDING", "工作站还有待验收的变更，请先确认保留或回滚。")
            else -> null
        }
    }

    fun quantRejection(elderCare: Boolean, busy: Boolean, datasetReady: Boolean): OrchestrationRejection? {
        if (elderCare) return OrchestrationRejection("ELDER_CARE_TOOL_UNAVAILABLE", MarsExperienceMode.TOOLS_UNAVAILABLE)
        if (busy) return OrchestrationRejection("QUANT_BUSY", "量化面板正在运行任务，请稍候完成后再试。")
        if (!datasetReady) return OrchestrationRejection("QUANT_DATASET_UNAVAILABLE", "量化数据集未就绪，请先在量化面板选择可用数据集。")
        return null
    }

    fun voiceChannelRejection(
        task: OrchestrationTask,
        canStart: Boolean,
        elderCare: Boolean,
        priceComparisonEnabled: Boolean,
        settings: EncryptedConfigStore.CloudSettings,
        deviceRejection: () -> OrchestrationRejection?,
        guiRejection: () -> OrchestrationRejection?,
        workstationRejection: () -> OrchestrationRejection?,
        quantRejection: () -> OrchestrationRejection?,
        voiceAdmission: () -> VoiceDispatchAttempt?,
    ): OrchestrationRejection? {
        if (!canStart) return OrchestrationRejection("HALTED_USER_KILL", "任务已取消，未派发。")
        if (elderCare) {
            when (task) {
                is OrchestrationTask.Workstation -> return workstationRejection()
                is OrchestrationTask.Quant -> return quantRejection()
                else -> Unit
            }
        }
        if (task is OrchestrationTask.PriceCompare && !priceComparisonEnabled) {
            return OrchestrationRejection("PRICE_COMPARE_DISABLED", "比价实验当前关闭。")
        }
        if (task is OrchestrationTask.Mode1 || task is OrchestrationTask.PriceCompare) {
            deviceRejection()?.let { return it }
            guiRejection()?.let { return it }
        }
        if (task is OrchestrationTask.Mode1) {
            val admission = voiceAdmission() ?: VoiceDispatchAttempt.CHANNEL_UNAVAILABLE
            if (admission != VoiceDispatchAttempt.ACCEPTED) return OrchestrationRejection(admission.code, admission.speechHint)
        }
        if (task is OrchestrationTask.PriceCompare) return null
        val requiredModel = if (task is OrchestrationTask.WebResearch) settings.cascadeModel else settings.model
        if (settings.apiKey.isNullOrBlank() || requiredModel.isBlank()) {
            return OrchestrationRejection("TASK_MODEL_UNCONFIGURED", "当前任务模型未就绪，请先在「设置与体检」保存模型和 API Key。")
        }
        if (settings.taskStepLimit <= 0) {
            return OrchestrationRejection("STEP_BUDGET_EXHAUSTED", "当前任务步数预算不足，任务未派发。")
        }
        return when (task) {
            is OrchestrationTask.Workstation -> workstationRejection()
            is OrchestrationTask.Quant -> quantRejection()
            else -> null
        }
    }
}

internal data class ChatSessionSwitchResult(val previous: String?, val changed: Boolean)

/** Session selection/clarifier state guarded by its own lock, separate from the runtime monitor. */
internal class ChatSessionState {
    private val chatSessionLock = Any()
    @Volatile private var activeSession: String? = null
    private var clarifier = IntentClarifier()

    val activeSessionId: String? get() = activeSession

    fun select(sessionId: String?, onChanged: (String?) -> Unit): ChatSessionSwitchResult =
        synchronized(chatSessionLock) {
            val old = activeSession
            val changed = old != sessionId
            if (changed) {
                clarifier = IntentClarifier()
                onChanged(old)
            }
            activeSession = sessionId
            ChatSessionSwitchResult(old, changed)
        }

    fun ensure(create: () -> String, onChanged: (String?) -> Unit): String =
        activeSession ?: synchronized(chatSessionLock) {
            activeSession ?: create().also { id -> select(id, onChanged) }
        }

    fun clarifierFor(sessionId: String): IntentClarifier? = synchronized(chatSessionLock) {
        if (activeSession == sessionId) clarifier else null
    }
}

/** Pure cancellation/emergency-generation guard for an in-flight workbench route turn. */
internal class WorkbenchRouteGuard(
    private val sessionId: String,
    private val turnId: Any,
    private val activeSessionId: () -> String?,
    private val activeTurn: () -> Pair<String, Any>?,
    private val generation: () -> Any?,
) {
    private val openingGeneration: Any? = generation()

    fun isCurrent(isCurrent: Boolean): Boolean {
        val active = activeTurn()
        return isCurrent &&
            openingGeneration != null &&
            generation() === openingGeneration &&
            activeSessionId() == sessionId &&
            active != null &&
            active.first == sessionId &&
            active.second === turnId
    }
}

internal class ChatInputCoordinator(
    private val appContext: Context,
    private val chatHistory: () -> ChatHistoryStore,
    private val config: () -> EncryptedConfigStore.CloudSettings,
    private val clock: Clock,
    private val taskHandler: android.os.Handler,
    private val runChatIo: (() -> Unit) -> Unit,
    private val notifyTimelineChanged: (String) -> Unit,
    private val clearTransientAssistantStreams: (String?) -> Unit,
    private val supersedeAuditedChat: (String) -> Unit,
    private val expireRemoteCommandDrafts: (String) -> Unit,
    private val releaseAgyAcpChat: () -> Unit,
    private val readAloudSessionId: () -> String?,
    private val stopChatReadAloud: () -> Unit,
    private val workstationControllerProvider: () -> WorkstationController,
    private val quantStateProvider: () -> QuantPanelState,
    private val quantDatasetReady: (String) -> Boolean,
    private val activityBoard: CrossModuleActivityBoard,
    private val elderCare: () -> Boolean,
    private val emergencyKilled: () -> Boolean,
    private val accessibilityConnected: () -> Boolean,
    private val guiRejection: (Boolean) -> OrchestrationRejection?,
    private val deviceControlRejection: (OrchestrationTask) -> OrchestrationRejection?,
    private val voiceTaskAdmission: (OrchestrationTask.Mode1, () -> Boolean) -> VoiceDispatchAttempt?,
    private val mode1Available: () -> Boolean,
    private val environmentProfile: () -> DeviceEnvironmentProfile,
    private val languageMode: () -> LanguageMode,
    private val soulProfile: () -> String,
    private val lessonMemory: (String) -> String,
    private val capabilitySummaryProvider: (MarsCapabilityCard, String) -> String,
) {
    private val sessionState = ChatSessionState()
    private fun sessionSwitchHook(old: String?) {
        old?.let {
            supersedeAuditedChat(it)
            expireRemoteCommandDrafts(it)
        }
        releaseAgyAcpChat()
    }

    val activeChatSessionId: String? get() = sessionState.activeSessionId

    fun chatSessionId(origin: ChatChannel = ChatChannel.TEXT): String =
        sessionState.ensure({ chatHistory().currentOrCreateSession(origin).sessionId }, ::sessionSwitchHook)

    fun selectChatSession(sessionId: String?) {
        val switched = sessionState.select(sessionId, ::sessionSwitchHook)
        if (switched.changed && switched.previous != null) clearTransientAssistantStreams(switched.previous)
        taskHandler.post {
            val speechSession = readAloudSessionId()
            if (speechSession != null && speechSession != sessionState.activeSessionId) stopChatReadAloud()
        }
    }

    fun clarifierFor(sessionId: String): IntentClarifier? = sessionState.clarifierFor(sessionId)

    private val marketAnalystInstance = MarketAnalyst(TencentDailyMarketData()) { system, data, isCurrent ->
        val reply = completeReadOnly(system, data, isCurrent)
        MarketAnalyst.Explanation(reply.text, reply.usage)
    }

    fun marketAnalyst(): MarketAnalyst = marketAnalystInstance

    fun personaImportParser(isCurrent: () -> Boolean) = PersonaTextImportParser { system, data ->
        completeReadOnly(system, data, isCurrent).text
    }

    fun completeReadOnly(
        system: String,
        data: String,
        isCurrent: () -> Boolean,
        maxTokensOverride: Int = 768,
        reasoningEffort: org.mobileagent.v2.app.ReasoningEffort = org.mobileagent.v2.app.ReasoningEffort.DEFAULT,
        timeoutSeconds: Long = 16L,
    ): CloudSlowBrainProtocol.TextCompletion {
        val settings = config()
        val key = settings.apiKey?.takeIf(String::isNotBlank)
        require(key != null && settings.cascadeModel.isNotBlank()) { "请先配置云端文本模型。" }
        val timeoutNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds.coerceIn(2L, 30L))
        return HttpsCloudSlowBrain(
            endpointUrl = settings.baseUrl, model = settings.cascadeModel, apiKey = key, clock = clock,
            emergencyKilled = { !isCurrent() || emergencyKilled() },
            maxStreamDisconnectRetries = 0, maxCallTimeoutNanos = timeoutNanos,
        ).completeStructuredReadOnly(
            system = system,
            data = data,
            timeoutNanos = timeoutNanos,
            effort = reasoningEffort,
            maxTokensOverride = maxTokensOverride,
        )
    }

    fun appendChatReply(
        sessionId: String,
        text: String,
        kind: ChatMessageKind = ChatMessageKind.TEXT,
        usage: org.mobileagent.v2.app.model.TokenUsageSnapshot? = null,
        cardJson: String? = null,
        messageId: String = UUID.randomUUID().toString(),
        role: ChatRole = ChatRole.ASSISTANT,
    ) {
        runChatIo {
            val saved = runCatching {
                chatHistory().appendMessage(sessionId, role, kind, text, cardJson, usage = usage, messageId = messageId)
            }.onFailure { error ->
                Log.w("V2Chat", "Could not save a conversation reply (${error.javaClass.simpleName})")
            }
            if (saved.getOrNull() != null) notifyTimelineChanged(sessionId)
        }
    }

    fun appendShellSlashReply(sessionId: String, input: String, reply: String) {
        runChatIo {
            runCatching { chatHistory().appendMessage(sessionId, ChatRole.USER, ChatMessageKind.TEXT, input) }
            runCatching { chatHistory().appendMessage(sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT, reply) }
            notifyTimelineChanged(sessionId)
        }
    }

    fun executeShellSlashCommand(input: String, command: String, sessionId: String) {
        runChatIo {
            if (activeChatSessionId != sessionId || emergencyKilled()) return@runChatIo
            runCatching {
                chatHistory().appendMessage(sessionId, ChatRole.USER, ChatMessageKind.TEXT, input)
            }.onFailure { error ->
                Log.w("V2Chat", "Could not save a local shell command (${error.javaClass.simpleName})")
            }
            notifyTimelineChanged(sessionId)
            if (emergencyKilled()) {
                val reply = ShellSlashCommand.formatReply(null, "全局急停已触发，命令未执行。", 0L)
                appendChatReply(sessionId, reply)
                return@runChatIo
            }
            workstationControllerProvider().executeOneShotShellCommand(command) { result ->
                val reply = ShellSlashCommand.formatReply(
                    exitCode = result.exitCode,
                    output = result.output,
                    elapsedMs = result.elapsedMs,
                    timedOut = result.timedOut,
                )
                val status = when {
                    result.environmentError != null -> Status.BLOCKED
                    result.timedOut -> Status.FAILED
                    result.exitCode == 0 -> Status.SUCCEEDED
                    else -> Status.FAILED
                }
                activityBoard.record(
                    Module.WORKSTATION,
                    status,
                    "本地 Shell 命令",
                    "${status.label} · exit=${result.exitCode ?: "unknown"} · ${result.elapsedMs} ms",
                    sessionId,
                )
                MarsDiagLog.shellSlashCommand(
                    outcome = when {
                        result.environmentError != null -> "BLOCKED"
                        result.timedOut -> "TIMED_OUT"
                        result.exitCode == 0 -> "SUCCEEDED"
                        else -> "FAILED"
                    },
                    exitCode = result.exitCode,
                    durationMs = result.elapsedMs,
                    outputChars = result.output.length,
                    environmentError = result.environmentError,
                )
                runChatIo {
                    runCatching { chatHistory().appendMessage(sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT, reply) }
                    notifyTimelineChanged(sessionId)
                }
            }
        }
    }

    fun capabilityCardSummary(sessionId: String, decision: OrchestrationDecision, fallback: String): String =
        ChatInputPolicy.capabilityCardSummary(decision, fallback) { capabilitySummaryProvider(it, sessionId) }

    fun voiceRouteContext(): FastBrainRouteContext {
        val surface = Mode1AccessibilityService.current?.screenObserver?.latestTargets?.surface
        return ChatInputPolicy.voiceRouteContext(
            isFlagSecureWindow = surface?.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED,
            activePackageName = surface?.packageName,
        )
    }

    fun semanticContext(
        history: List<VoiceMemoryTurn>,
        webResearch: String?,
        activity: CrossModuleActivityBoard.PromptData?,
        persona: PersonaPreference,
        queryText: String = "",
    ): SemanticRouteContext {
        val environment = environmentProfile()
        val connected = accessibilityConnected()
        val guiAvailable = guiRejection(connected) == null
        val workstationAvailable = workstationChannelRejection() == null
        val quantAvailable = quantChannelRejection() == null
        val quantPendingReview = quantStateProvider().tuningState is TuningState.ReadyForReview
        return ChatInputPolicy.semanticContext(
            SemanticContextInputs(
                history = history,
                webResearch = webResearch,
                activity = activity,
                persona = persona,
                languageMode = languageMode(),
                deviceEnvironmentSummary = environment.summaryLine(),
                installedApps = environment.installedAppLabels(),
                guiAvailable = guiAvailable,
                mode1Available = guiAvailable && mode1Available(),
                workstationAvailable = workstationAvailable,
                quantAvailable = quantAvailable,
                quantPendingReview = quantPendingReview,
                priceCompareAvailable = priceComparisonEnabled(),
                soulProfile = runCatching { soulProfile() }.getOrDefault(""),
                lessonMemory = lessonMemory(queryText),
                accessibilityConnected = connected,
            ),
        )
    }

    fun voiceChannelRejection(task: OrchestrationTask, canStart: () -> Boolean): OrchestrationRejection? =
        ChannelAdmissionPolicy.voiceChannelRejection(
            task = task,
            canStart = canStart(),
            elderCare = elderCare(),
            priceComparisonEnabled = priceComparisonEnabled(),
            settings = config(),
            deviceRejection = { deviceControlRejection(task) },
            guiRejection = { guiRejection(true) },
            workstationRejection = { workstationChannelRejection() },
            quantRejection = { quantChannelRejection() },
            voiceAdmission = if (task is OrchestrationTask.Mode1) {
                { voiceTaskAdmission(task, canStart) }
            } else {
                { null }
            },
        )

    fun workstationChannelRejection(): OrchestrationRejection? =
        ChannelAdmissionPolicy.workstationRejection(elderCare(), workstationControllerProvider().state().agentState)

    fun quantChannelRejection(): OrchestrationRejection? {
        val state = quantStateProvider()
        val busy = state.parityRunning || state.importRunning || state.sandboxRunning ||
            state.tuningState is TuningState.Running
        return ChannelAdmissionPolicy.quantRejection(
            elderCare = elderCare(),
            busy = busy,
            datasetReady = quantDatasetReady(state.selectedTuningDatasetId),
        )
    }

    fun priceComparisonEnabled(): Boolean = ChannelAdmissionPolicy.priceComparisonEnabled(
        elderCare = elderCare(),
        canUsePriceComparison = MarsControlPrefsStore.load(appContext).canUsePriceComparison,
    )

    fun exposeDeveloperCapabilities(): Boolean = ChannelAdmissionPolicy.exposeDeveloperCapabilities(elderCare())

    fun developerToolsEnabled(): Boolean = ChannelAdmissionPolicy.developerToolsEnabled(
        elderCare = elderCare(),
        preferenceEnabled = MarsControlPrefsStore.load(appContext).developerToolsEnabled,
    )

    fun recordDeviceFirstHop(goal: String, plan: FirstHopPlan, sessionId: String?) {
        val entry = ChatInputPolicy.firstHopActivity(goal, plan) ?: return
        activityBoard.record(entry.module, entry.status, goal, entry.summary, sessionId)
    }
}
