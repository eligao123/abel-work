package org.mobileagent.v2.app.orchestration

import org.mobileagent.v2.app.MarsAutonomyLevel
import org.mobileagent.v2.app.MarsLanguageSupport
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.MarsLocalizedCopy
import org.mobileagent.v2.app.MarsLocalizedCopy.Line
import org.mobileagent.v2.app.MarsDiagLog
import java.util.Locale

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.SteeringSubmission
import org.mobileagent.v2.app.analyst.AnalystCommand
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.capability.MarsCapabilityRegistry
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.fastbrain.FastBrainRouteContext
import org.mobileagent.v2.app.fastbrain.FirstHopPlan
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.fastbrain.PurchasePreparation
import org.mobileagent.v2.app.fastbrain.PurchaseIntentClassifier
import org.mobileagent.v2.app.fastbrain.SlowBrainHandoffRequest
import org.mobileagent.v2.app.location.UserLocationProvider
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.remote.tunnel.AbelHostCapabilityBridge
import org.mobileagent.v2.app.remote.tunnel.AbelHostJobChatCommandPolicy
import org.mobileagent.v2.app.remote.tunnel.AbelTunnelErrorPolicy
import org.mobileagent.v2.app.remote.tunnel.AbelTunnelException
import org.mobileagent.v2.app.research.MarsResearchBaseline
import org.mobileagent.v2.app.research.WebResearchPlan
import org.mobileagent.v2.app.swarm.SwarmRunSummary
import org.mobileagent.v2.app.terminal.WorkstationExecutionMode
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind
import org.mobileagent.v2.app.variant.MarsSeedVariants
import org.mobileagent.v2.app.variant.ResolvedVariant
import org.mobileagent.v2.app.variant.VariantRiskCap
import org.mobileagent.v2.app.variant.VariantRoutingContext
import org.mobileagent.v2.app.variant.VariantSessionController
import org.mobileagent.v2.app.variant.VariantTurnOutcome
import org.mobileagent.v2.app.voice.VoicePromptPolicy.Kind
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.TokenUsage

enum class OrchestrationRoute { CHAT, MODE1_GUI, PRICE_COMPARE, WEB_RESEARCH, WORKSTATION, QUANT, CLARIFY }

data class SemanticRouteResult(
    val route: OrchestrationRoute,
    val reply: String,
    val normalizedGoal: String? = null,
    val targetApp: String? = null,
    val query: String? = null,
    val clarificationOptions: List<String> = emptyList(),
    val usage: TokenUsage,
    val displayUsage: TokenUsageSnapshot? = null,
)

data class OrchestrationRequest(
    val utterance: String,
    val routeContext: FastBrainRouteContext = FastBrainRouteContext(),
    val isCurrentCall: () -> Boolean = { true },
    val isCurrentTurn: () -> Boolean = isCurrentCall,
    val sessionId: String? = null,
    val onChatTextDelta: ((String) -> Unit)? = null,
    val attachment: ChatAttachment? = null,
    val speechConfidence: Float? = null,
)

sealed interface OrchestrationTask {
    data class Mode1(
        val request: SlowBrainHandoffRequest,
        val runFastBrainFirstHop: Boolean = false,
    ) : OrchestrationTask
    data class PriceCompare(val query: String) : OrchestrationTask
    data class WebResearch(
        val query: String,
        val sessionId: String?,
        val productPrice: Boolean = WebResearchPlan.isProductPriceQuery(query),
    ) : OrchestrationTask
    data class Workstation(
        val goal: String,
        val planFirst: Boolean = true,
        val executionMode: WorkstationExecutionMode? = null,
    ) : OrchestrationTask
    data class Quant(val goal: String) : OrchestrationTask
}

data class OrchestrationRejection(val code: String, val message: String)

internal fun guiRouteRejection(accessibilityConnected: Boolean, lease: GuiExecutionLease): OrchestrationRejection? =
    when {
        !accessibilityConnected -> OrchestrationRejection(
            "MODE1_CHANNEL_UNAVAILABLE",
            "当前无障碍控机通道未就绪，请先开启无障碍服务后再试。",
        )
        lease.currentOwner() != null -> OrchestrationRejection("MODE1_TASK_BUSY", GuiExecutionLease.BUSY_MESSAGE)
        else -> null
    }

sealed interface OrchestrationDecision {
    val usage: TokenUsage?
    val displayUsage: TokenUsageSnapshot? get() = TokenUsageSnapshot.fromExact(usage)

    data class DirectReply(
        val reply: String,
        val zeroToken: Boolean = false,
        override val usage: TokenUsage? = null,
        val clarificationOptions: List<String> = emptyList(),
        val userInputRecorded: Boolean = false,
        override val displayUsage: TokenUsageSnapshot? = TokenUsageSnapshot.fromExact(usage),
        val capabilityCards: List<MarsCapabilityCard> = emptyList(),
        val speechKind: Kind = Kind.REPLY,
        val afterSpeech: (() -> Unit)? = null,
        val clarificationContext: String? = null,
        val turnFailed: Boolean = false,
        val pausedForAudit: Boolean = false,
        val swarmSummary: SwarmRunSummary? = null,
    ) : OrchestrationDecision

    data class Blocked(
        val reasonCode: String,
        val message: String,
        val requiresL2Approval: Boolean = false,
        override val usage: TokenUsage? = null,
        override val displayUsage: TokenUsageSnapshot? = TokenUsageSnapshot.fromExact(usage),
    ) : OrchestrationDecision

    data class Dispatch(
        val route: OrchestrationRoute,
        val task: OrchestrationTask,
        val reply: String,
        override val usage: TokenUsage?,
        val canDispatch: () -> Boolean,
        override val displayUsage: TokenUsageSnapshot? = TokenUsageSnapshot.fromExact(usage),
    ) : OrchestrationDecision
}

/** Resolves a workbench or voice turn into a reply, refusal, or handoff to a task channel. */
class MarsRootOrchestrator(
    private val firstHopCoordinator: Mode1FastBrainFirstHopCoordinator,
    private val semanticRouter: SemanticIntentRouter,
    private val checkReadiness: (OrchestrationTask, () -> Boolean) -> OrchestrationRejection?,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val submitSupplement: (String, String) -> SteeringSubmission? = { _, _ -> null },
    private val rememberPreference: (String) -> Boolean = { false },
    private val priceComparisonEnabled: () -> Boolean = { false },
    private val routeAsTextOnly: (String) -> Boolean = { false },
    private val chatConversation: ((String, () -> Boolean, (String) -> Unit, ChatAttachment?) -> OrchestrationDecision.DirectReply)? = null,
    private val userLocationProvider: UserLocationProvider = UserLocationProvider { null },
    private val hasWebResearch: (String) -> Boolean = { false },
    private val intentClarifier: IntentClarifier? = null,
    private val clarificationMemory: () -> IntentClarifier.Memory = { IntentClarifier.Memory() },
    private val hasRecentModuleActivity: () -> Boolean = { false },
    private val onDeviceActivity: (String, FirstHopPlan) -> Unit = { _, _ -> },
    private val language: (String) -> Locale = { MarsLanguageSupport.detect(it, Locale.CHINA) },
    private val screenInspection: ((String, String?, () -> Boolean) -> OrchestrationDecision.DirectReply)? = null,
    private val exposeDeveloperCapabilities: () -> Boolean = { true },
    private val handlePendingProjectPlan: ((String?, String) -> OrchestrationDecision?)? = null,
    private val localSentinel: ((String) -> OrchestrationDecision.DirectReply?)? = null,
    private val marketAnalyst: ((List<String>, () -> Boolean) -> OrchestrationDecision.DirectReply)? = null,
    private val autonomyLevelProvider: () -> MarsAutonomyLevel = { MarsAutonomyLevel.SUPERVISED },
    private val variantSessionController: VariantSessionController? = null,
    private val variantChatConversation: ((String, ResolvedVariant, () -> Boolean, (String) -> Unit, ChatAttachment?) -> OrchestrationDecision.DirectReply)? = null,
    private val abelHostSummaryProvider: (() -> String?)? = null,
) {
    fun route(request: OrchestrationRequest): OrchestrationDecision {
        val generation = emergencyStopBus.dispatchGeneration() ?: return halted()
        val canDispatch = { emergencyStopBus.dispatchGeneration() === generation && request.isCurrentCall() }
        val isCurrentTurn = { canDispatch() && request.isCurrentTurn() }
        val goal = request.utterance.trim()
        if (!isCurrentTurn()) return halted()
        if (request.routeContext.tainted || Gate1TaintScanner.containsTaint(goal)) return tainted()
        val resolvedVariant = if (goal.isNotEmpty()) {
            variantSessionController?.routeTurn(goal, VariantRoutingContext(sessionId = request.sessionId))
        } else null
        if (request.attachment != null) {
            intentClarifier?.clear()
            return chat(request, goal, isCurrentTurn, resolvedVariant)
        }
        routeAbelHostInput(goal)?.let {
            intentClarifier?.clear()
            return it
        }
        // Explicit audited-node intent belongs to the audited chat/tool state machine.
        // Route it before project heuristics and semantic handoffs can turn it into a
        // local Workstation or Mode1 task (including during realtime voice sessions).
        if (routeAsTextOnly(goal) && (chatConversation != null || variantChatConversation != null)) {
            intentClarifier?.clear()
            return chat(request, goal, isCurrentTurn, resolvedVariant)
        }
        val scope = request.sessionId to generation
        if (goal.isEmpty()) return clarifyTask(request, scope, isCurrentTurn, canDispatch)
            ?: OrchestrationDecision.DirectReply(MarsLocalizedCopy.text(Line.REPEAT, language(goal)), zeroToken = true)

        if (screenInspection != null && SemanticIntentRouter.isScreenRiskRequest(goal)) {
            intentClarifier?.clear()
            return screenInspection.invoke(goal, request.sessionId, canDispatch)
        }
        handlePendingProjectPlan?.invoke(request.sessionId, goal)?.let {
            intentClarifier?.clear()
            return it
        }
        localSentinel?.invoke(goal)?.let {
            intentClarifier?.clear()
            return it
        }
        routeDirectProjectCommand(request, goal, canDispatch)?.let {
            intentClarifier?.clear()
            return it
        }
        val isConversation = isConversation(goal)
        routePriorityInput(request, goal, canDispatch, isConversation) { chat(request, goal, isCurrentTurn, resolvedVariant) }?.let {
            intentClarifier?.clear()
            return it
        }
        clarifyTask(request, scope, isCurrentTurn, canDispatch)?.let { return it }
        if (shouldHandleViaVariantChat(goal, isConversation, resolvedVariant)) {
            return chat(request, goal, isCurrentTurn, resolvedVariant)
        }
        val first = firstHopCoordinator.evaluateFirstHop(goal, request.routeContext)
        onDeviceActivity(goal, first)
        if (!isCurrentTurn()) return halted()
        when (first) {
            is FirstHopPlan.CompletedZeroToken ->
                return OrchestrationDecision.DirectReply(first.summary, zeroToken = true)
            is FirstHopPlan.BlockedHardStop ->
                return blocked(first)
            is FirstHopPlan.ProceedToSlowBrain -> {
                val handoff = first.handoffRequest
                if (first.wasFastBrainHandoff || handoff.handoffReasonCode in MODE1_DIRECT_HANDOFFS) {
                    checkHandoff(handoff.effectiveGoal, request.routeContext, modelGenerated = false)?.let { return it }
                    return dispatchDecision(
                        OrchestrationRoute.MODE1_GUI, OrchestrationTask.Mode1(handoff.copy(chatSessionId = request.sessionId)),
                        "正在为您处理这个设备任务。", null, canDispatch,
                    )
                }
                return routeSemantically(request, handoff.copy(chatSessionId = request.sessionId), isCurrentTurn, canDispatch, resolvedVariant)
            }
        }
    }

    internal fun routeWorkbenchInput(
        request: OrchestrationRequest,
        recordInput: () -> Unit = {},
    ): OrchestrationDecision {
        val generation = emergencyStopBus.dispatchGeneration() ?: return halted()
        val canDispatch = { emergencyStopBus.dispatchGeneration() === generation && request.isCurrentCall() }
        val isCurrentTurn = { canDispatch() && request.isCurrentTurn() }
        val goal = request.utterance.trim()
        if (!isCurrentTurn()) return halted()
        if (request.routeContext.tainted || Gate1TaintScanner.containsTaint(goal)) return tainted()
        if (AnalystCommand.matches(goal)) {
            if (!isCurrentTurn()) return halted()
            if (request.attachment != null) {
                recordInput()
                return OrchestrationDecision.DirectReply("请移除附件后再运行只读行情分析。", zeroToken = true)
            }
            val symbols = AnalystCommand.symbols(request.utterance)
                ?: run {
                    recordInput()
                    return OrchestrationDecision.DirectReply(AnalystCommand.USAGE, zeroToken = true)
                }
            val reply = marketAnalyst?.invoke(symbols, isCurrentTurn)
                ?: run {
                    recordInput()
                    return OrchestrationDecision.DirectReply("只读行情分析暂不可用。", zeroToken = true)
                }
            if (!isCurrentTurn()) return halted(reply.usage)
            recordInput()
            return reply
        }
        val resolvedVariant = if (goal.isNotEmpty()) {
            variantSessionController?.routeTurn(goal, VariantRoutingContext(sessionId = request.sessionId))
        } else null
        if (request.attachment != null) {
            intentClarifier?.clear()
            recordInput()
            return chat(request, goal, isCurrentTurn, resolvedVariant)
        }
        val scope = request.sessionId to generation
        if (goal.isEmpty()) return clarifyTask(request, scope, isCurrentTurn, canDispatch)
            ?: OrchestrationDecision.DirectReply("请输入您的需求。", zeroToken = true)

        routeAbelHostInput(goal)?.let {
            recordInput()
            intentClarifier?.clear()
            return it
        }
        if (routeAsTextOnly(goal)) {
            recordInput()
            intentClarifier?.clear()
            return chat(request, goal, isCurrentTurn, resolvedVariant)
        }
        if (screenInspection != null && SemanticIntentRouter.isScreenRiskRequest(goal)) {
            recordInput()
            intentClarifier?.clear()
            return screenInspection.invoke(goal, request.sessionId, canDispatch)
        }
        handlePendingProjectPlan?.invoke(request.sessionId, goal)?.let {
            recordInput()
            intentClarifier?.clear()
            return it
        }
        localSentinel?.invoke(goal)?.let {
            recordInput()
            intentClarifier?.clear()
            return it
        }
        routeDirectProjectCommand(request, goal, canDispatch)?.let {
            recordInput()
            intentClarifier?.clear()
            return it
        }
        val isConversation = isConversation(goal)
        var inputRecorded = false
        val priority = routePriorityInput(request, goal, canDispatch, isConversation) {
            if (isCurrentTurn()) {
                recordInput()
                inputRecorded = true
            }
            chat(request, goal, isCurrentTurn, resolvedVariant)
        }
        if (!isCurrentTurn()) return halted()
        if (!inputRecorded && (priority as? OrchestrationDecision.DirectReply)?.userInputRecorded != true) recordInput()
        if (priority != null) {
            intentClarifier?.clear()
            return priority
        }
        if (!isCurrentTurn()) return halted()

        clarifyTask(request, scope, isCurrentTurn, canDispatch)?.let { return it }
        if (shouldHandleViaVariantChat(goal, isConversation, resolvedVariant)) {
            return chat(request, goal, isCurrentTurn, resolvedVariant)
        }

        val handoff = SlowBrainHandoffRequest(goal, goal, fastBrainCapabilitySummary = "", chatSessionId = request.sessionId)
        if (!isConversation && PurchaseIntentClassifier.classify(goal) == PurchaseIntentClassifier.Intent.DIRECT_FINANCIAL_ACTION) {
            firstHopCoordinator.checkHandoffSafety(goal, request.routeContext, modelGenerated = false)?.let {
                onDeviceActivity(goal, it)
                return blocked(it)
            }
        }
        if (!isConversation && (PurchasePreparation.matches(goal) || TextConversationIntent.requestsDeviceControl(goal) ||
                firstHopCoordinator.matchesAppLaunch(goal, request.routeContext))
        ) {
            // The Activity executes the explicit user's instruction under its normal first-hop lease.
            return dispatchDecision(
                OrchestrationRoute.MODE1_GUI, OrchestrationTask.Mode1(handoff, runFastBrainFirstHop = true),
                "正在为您处理这个设备任务。", null, canDispatch,
            )
        }
        if (!isConversation) checkHandoff(goal, request.routeContext, modelGenerated = true)?.let { return it }
        return routeSemantically(request, handoff, isCurrentTurn, canDispatch, resolvedVariant)
    }

    internal fun isAwaitingClarification(sessionId: String?): Boolean {
        val generation = emergencyStopBus.dispatchGeneration() ?: return false
        return intentClarifier?.isAwaitingAnswer(sessionId to generation) == true
    }

    private fun clarifyTask(
        request: OrchestrationRequest,
        scope: Any,
        isCurrentTurn: () -> Boolean,
        canDispatch: () -> Boolean,
    ): OrchestrationDecision? {
        val clarifier = intentClarifier ?: return null
        if (!isCurrentTurn()) return halted()
        if (autonomyLevelProvider() != MarsAutonomyLevel.SUPERVISED &&
            request.utterance.isNotBlank() &&
            !clarifier.isAwaitingAnswer(scope)
        ) {
            return null
        }
        val result = clarifier.advance(
            request.utterance, request.speechConfidence, scope, locale = language(request.utterance), memory = clarificationMemory,
        )
        if (!isCurrentTurn()) return halted()
        return when (result) {
            IntentClarifier.Result.PassThrough -> null
            is IntentClarifier.Result.Prompt -> OrchestrationDecision.DirectReply(
                result.text, zeroToken = true, clarificationOptions = result.options, speechKind = result.kind,
                clarificationContext = result.clarificationContext,
            )
            is IntentClarifier.Result.Ready -> {
                checkHandoff(result.goal, request.routeContext, modelGenerated = true)?.let { return it }
                val handoff = SlowBrainHandoffRequest(
                    result.goal, result.goal, fastBrainCapabilitySummary = "", chatSessionId = request.sessionId,
                )
                dispatchDecision(
                    OrchestrationRoute.MODE1_GUI, OrchestrationTask.Mode1(handoff), result.acknowledgement, null, canDispatch,
                )
            }
        }
    }

    private fun isConversation(goal: String): Boolean =
        conversationCapabilityMetaQuery(goal) ||
            (TextConversationIntent.matches(goal) && !TextConversationIntent.isTimeSensitiveInformation(goal))

    private fun routeDirectProjectCommand(
        request: OrchestrationRequest,
        goal: String,
        canDispatch: () -> Boolean,
    ): OrchestrationDecision? {
        val explicitPlan = TextConversationIntent.extractExplicitPlanGoal(goal)
        val explicitFast = TextConversationIntent.extractExplicitFastGoal(goal)
        val explicitDeep = TextConversationIntent.extractExplicitDeepGoal(goal)
        val (projectGoal, explicitMode) = when {
            explicitDeep != null -> explicitDeep to WorkstationExecutionMode.DEEP
            explicitFast != null -> explicitFast to WorkstationExecutionMode.FAST
            explicitPlan != null -> explicitPlan to null
            TextConversationIntent.requestsProjectExecution(goal) -> goal to null
            else -> return null
        }
        if (projectGoal.isBlank()) {
            return OrchestrationDecision.DirectReply(
                "请告诉我你想规划和实现的项目或脚本需求，例如：/plan 做一个双均线量化回测 Python 项目，或用 /fast、/deep 指定执行模式。",
                zeroToken = true,
            )
        }
        if (!exposeDeveloperCapabilities()) {
            return OrchestrationDecision.Blocked("ELDER_CARE_TOOL_UNAVAILABLE", MarsExperienceMode.TOOLS_UNAVAILABLE)
        }
        checkHandoff(projectGoal, request.routeContext, modelGenerated = false)?.let { return it }
        val planFirst = when {
            explicitFast != null -> false
            explicitPlan != null -> true
            autonomyLevelProvider() != MarsAutonomyLevel.SUPERVISED -> false
            explicitDeep != null -> true
            else -> !TextConversationIntent.requestsDirectExecution(goal)
        }
        val ack = when (explicitMode) {
            WorkstationExecutionMode.DEEP ->
                "已启用深度自主模式（支持并行子代理与长程执行），正在制定项目计划与 Todo 清单…"
            WorkstationExecutionMode.FAST ->
                "已启用轻量模式，跳过规划直接开始执行项目任务…"
            else -> if (planFirst) {
                "正在为您制定项目执行计划与 Todo 清单，确认后再开始创建文件与执行测试。"
            } else {
                "正在启动项目执行，实时 Todo 进度与产物将显示在当前对话。"
            }
        }
        return dispatchDecision(
            OrchestrationRoute.WORKSTATION,
            OrchestrationTask.Workstation(goal = projectGoal, planFirst = planFirst, executionMode = explicitMode),
            ack,
            usage = null,
            canDispatch = canDispatch,
        )
    }

    private fun shouldHandleViaVariantChat(
        goal: String,
        isConversation: Boolean,
        resolvedVariant: ResolvedVariant?,
    ): Boolean {
        if (chatConversation == null && variantChatConversation == null) return false
        if (isConversation) return true
        val variant = resolvedVariant ?: return false
        if (variant.isGeneral) return false
        if (variant.variantId == MarsSeedVariants.ID_OPS_ENGINEER) return true
        if (variant.maxRiskCap == VariantRiskCap.READ_ONLY &&
            variant.preferredCardType != TimelineCardKind.PRICE_TABLE_CARD &&
            !TextConversationIntent.requestsDeviceControl(goal) &&
            !TextConversationIntent.hasExplicitActionIntent(goal) &&
            !PurchasePreparation.matches(goal) &&
            PurchaseIntentClassifier.classify(goal) == PurchaseIntentClassifier.Intent.NON_PURCHASE &&
            !PRICE_QUERY.containsMatchIn(goal) &&
            !TextConversationIntent.isExplicitWebSearch(goal) &&
            !SPEC_RESEARCH_COMMAND.containsMatchIn(goal)
        ) {
            return true
        }
        return false
    }

    private fun chat(
        request: OrchestrationRequest,
        goal: String,
        isCurrentTurn: () -> Boolean,
        resolvedVariant: ResolvedVariant? = null,
    ): OrchestrationDecision {
        if (!isCurrentTurn()) return halted()
        val delta = request.onChatTextDelta ?: {}
        val reply = if (variantChatConversation != null && resolvedVariant != null) {
            variantChatConversation.invoke(goal, resolvedVariant, isCurrentTurn, delta, request.attachment)
        } else {
            chatConversation?.invoke(goal, isCurrentTurn, delta, request.attachment)
        } ?: return OrchestrationDecision.DirectReply("当前纯对话通道不可用。", zeroToken = true)
        if (!isCurrentTurn()) return halted(reply.usage)
        if (resolvedVariant != null && !resolvedVariant.isGeneral && !reply.pausedForAudit) {
            val outcome = when {
                reply.turnFailed -> VariantTurnOutcome.TIMEOUT_OR_ERROR
                VARIANT_CORRECTION_CUES.any { goal.contains(it) } -> VariantTurnOutcome.USER_CORRECTION
                else -> VariantTurnOutcome.CLEAN_COMPLETION
            }
            variantSessionController?.recordTurnOutcome(resolvedVariant.variantId, outcome)
        }
        return reply
    }

    private fun routePriorityInput(
        request: OrchestrationRequest,
        goal: String,
        canDispatch: () -> Boolean,
        isConversation: Boolean,
        onContextFollowUp: () -> OrchestrationDecision,
    ): OrchestrationDecision? {
        if (chatConversation != null && isRecentActivityFollowUp(goal) && hasRecentModuleActivity()) {
            return onContextFollowUp()
        }
        request.sessionId?.let { routeSupplement(it, goal, emergencyStopBus, submitSupplement) }?.let { return it }
        if (request.sessionId != null && rememberPreference(goal)) {
            return OrchestrationDecision.DirectReply("已记住这项偏好。", zeroToken = true)
        }
        if (TextConversationIntent.isGreeting(goal) ||
            PurchaseIntentClassifier.classify(goal) != PurchaseIntentClassifier.Intent.NON_PURCHASE
        ) return null
        val statusQuestion = WebResearchPlan.isStatusQuestion(goal)
        val requestsDeviceControl = TextConversationIntent.requestsDeviceControl(goal)
        if (chatConversation != null && statusQuestion &&
            !requestsDeviceControl && request.sessionId?.let(hasWebResearch) == true
        ) return onContextFollowUp()
        if (WebResearchPlan.isMarsComparison(goal)) {
            checkHandoff(goal, request.routeContext, modelGenerated = true)?.let { return it }
            val plan = WebResearchPlan(goal, productPrice = false)
            if (plan.canReuseMarsEvidence && chatConversation != null &&
                request.sessionId?.let(hasWebResearch) == true
            ) {
                return onContextFollowUp()
            }
            if (plan.localOnly) {
                return OrchestrationDecision.DirectReply(MarsResearchBaseline.summary(), zeroToken = true)
            }
            return dispatchDecision(
                OrchestrationRoute.WEB_RESEARCH, OrchestrationTask.WebResearch(goal, request.sessionId, productPrice = false),
                "我会用 Mars 的内置架构资料作基准，并查找同类方案的公开证据。", null, canDispatch,
            )
        }
        val canResearch = !statusQuestion && !requestsDeviceControl
        val explicitSearch = canResearch && TextConversationIntent.isExplicitWebSearch(goal)
        if (!explicitSearch) {
            val cards = recallCards(goal)
            if (cards.isNotEmpty()) return capabilityReply(cards)
            if (!canResearch || isConversation) return null
            val fallbackPriceQuery = PRICE_QUERY.containsMatchIn(goal) &&
                WebResearchPlan.isProductPriceQuery(goal) && !PurchasePreparation.matches(goal) && !priceComparisonEnabled()
            if (!fallbackPriceQuery && !SPEC_RESEARCH_COMMAND.containsMatchIn(goal)) return null
        }
        checkHandoff(goal, request.routeContext, modelGenerated = true)?.let { return it }
        return dispatchDecision(
            OrchestrationRoute.WEB_RESEARCH, OrchestrationTask.WebResearch(goal, request.sessionId),
            "我会查找公开网页资料。", null, canDispatch,
        )
    }

    private fun routeSemantically(
        request: OrchestrationRequest,
        handoff: SlowBrainHandoffRequest,
        isCurrentTurn: () -> Boolean,
        canDispatch: () -> Boolean,
        resolvedVariant: ResolvedVariant? = null,
    ): OrchestrationDecision {
        if (!isCurrentTurn()) return halted()
        val locationLabel = userLocationProvider.getCachedOrCurrentLocationLabel()
        if (!isCurrentTurn()) return halted()
        return when (val outcome = semanticRouter.route(handoff.originalGoal, isCurrentTurn, locationLabel)) {
            is SemanticRoutingOutcome.Refused -> {
                if (shouldFallbackToReadOnlyChat(outcome.reasonCode, handoff.originalGoal)) {
                    val channel = if (variantChatConversation != null && resolvedVariant != null) "variant_chat" else "chat"
                    MarsDiagLog.semanticFallbackToChat(outcome.reasonCode, channel)
                    val fallback = chat(request, handoff.originalGoal, isCurrentTurn, resolvedVariant)
                    if (!isCurrentTurn()) halted(fallback.usage) else fallback
                } else {
                    if (resolvedVariant != null && !resolvedVariant.isGeneral) {
                        variantSessionController?.recordTurnOutcome(resolvedVariant.variantId, VariantTurnOutcome.TIMEOUT_OR_ERROR)
                    }
                    OrchestrationDecision.Blocked(outcome.reasonCode, outcome.message, usage = outcome.usage, displayUsage = outcome.displayUsage)
                }
            }
            is SemanticRoutingOutcome.Routed ->
                if (!isCurrentTurn()) halted(outcome.result.usage)
                else routeModelResult(
                    outcome.result,
                    handoff,
                    request,
                    isCurrentTurn,
                    canDispatch,
                    resolvedVariant,
                ).also { decision ->
                    if (resolvedVariant != null && !resolvedVariant.isGeneral) {
                        val status = if (decision is OrchestrationDecision.Blocked) {
                            VariantTurnOutcome.TIMEOUT_OR_ERROR
                        } else {
                            VariantTurnOutcome.CLEAN_COMPLETION
                        }
                        variantSessionController?.recordTurnOutcome(resolvedVariant.variantId, status)
                    }
                }
        }
    }

    private fun shouldFallbackToReadOnlyChat(reasonCode: String, goal: String): Boolean {
        if (reasonCode !in SEMANTIC_FALLBACK_REASON_CODES) return false
        if (chatConversation == null && variantChatConversation == null) return false
        return TextConversationIntent.isReadOnlyFallbackSafe(goal)
    }

    private fun routeModelResult(
        result: SemanticRouteResult,
        original: SlowBrainHandoffRequest,
        request: OrchestrationRequest,
        isCurrentTurn: () -> Boolean,
        canDispatch: () -> Boolean,
        resolvedVariant: ResolvedVariant? = null,
    ): OrchestrationDecision {
        val context = request.routeContext
        val usage = result.usage.takeIf(TokenUsage::isExactAndNonNegative)
            ?: return OrchestrationDecision.Blocked("SEMANTIC_USAGE_INVALID", "语义路由未提供有效用量，任务未派发。")
        val purchaseGoal = result.normalizedGoal?.takeIf(PurchasePreparation::matches)
        if (purchaseGoal == null && (result.route == OrchestrationRoute.CHAT || result.route == OrchestrationRoute.CLARIFY)) {
            routeAbelHostInput(
                result.normalizedGoal?.takeIf(String::isNotBlank) ?: original.originalGoal,
                usage,
                result.displayUsage,
            )?.let { return it }
            return OrchestrationDecision.DirectReply(
                result.reply, usage = usage, clarificationOptions = result.clarificationOptions,
                displayUsage = result.displayUsage ?: TokenUsageSnapshot.fromExact(usage),
                speechKind = if (result.route == OrchestrationRoute.CLARIFY) Kind.CLARIFY else Kind.REPLY,
            )
        }

        val routingFields = listOfNotNull(result.normalizedGoal, result.query, result.targetApp)
        if (routingFields.any(Gate1TaintScanner::containsTaint)) return tainted(usage)
        for (field in listOfNotNull(result.normalizedGoal, result.query)) {
            checkHandoff(field, context, modelGenerated = true, usage = usage)?.let { return it }
        }
        val cards = if (purchaseGoal != null) emptyList() else {
            recalledCapabilities(result.normalizedGoal.orEmpty())
                .mapNotNull { MarsCapabilityCard.fromId(it.capability.id) }
        }
        if (cards.isNotEmpty() && result.route != OrchestrationRoute.WORKSTATION) {
            return capabilityReply(cards, usage, result.displayUsage)
        }
        val priceQuery = WebResearchPlan.isProductPriceQuery(original.originalGoal)
        val useWebResearch = result.route == OrchestrationRoute.PRICE_COMPARE && (!priceQuery || !priceComparisonEnabled())
        val preferBackgroundResearch = result.route == OrchestrationRoute.MODE1_GUI &&
            purchaseGoal == null &&
            result.targetApp.isNullOrBlank() &&
            !TextConversationIntent.requestsDeviceControl(original.originalGoal) &&
            (WebResearchPlan.isTechnicalResearch(original.originalGoal) || TextConversationIntent.isExplicitWebSearch(original.originalGoal))
        val videoRenderFollowUp = result.route == OrchestrationRoute.WORKSTATION &&
            shouldKeepVideoRenderInChat(original.originalGoal, result.normalizedGoal)
        val route = when {
            purchaseGoal != null -> OrchestrationRoute.MODE1_GUI
            videoRenderFollowUp -> OrchestrationRoute.CHAT
            useWebResearch || preferBackgroundResearch -> OrchestrationRoute.WEB_RESEARCH
            else -> result.route
        }
        if (videoRenderFollowUp) {
            return chat(request, original.originalGoal, isCurrentTurn, resolvedVariant)
        }
        val task = when (route) {
            OrchestrationRoute.MODE1_GUI -> result.normalizedGoal?.takeIf(String::isNotBlank)?.let { goal ->
                val effectiveGoal = result.targetApp?.let { "在${it}中，$goal" } ?: goal
                // Check the exact combined text that will be sent to the existing GUI planner.
                if (effectiveGoal != goal) {
                    checkHandoff(effectiveGoal, context, modelGenerated = true, usage = usage)?.let { return it }
                }
                OrchestrationTask.Mode1(original.copy(effectiveGoal = effectiveGoal))
            }
            OrchestrationRoute.PRICE_COMPARE -> result.query?.takeIf(String::isNotBlank)?.let(OrchestrationTask::PriceCompare)
            OrchestrationRoute.WEB_RESEARCH -> (result.query?.takeIf(String::isNotBlank)
                ?: original.originalGoal.takeIf { preferBackgroundResearch })?.let {
                val useOriginalQuery = preferBackgroundResearch ||
                    (!priceQuery && (useWebResearch || WebResearchPlan.isProductPriceQuery(it))) ||
                    (WebResearchPlan.isTechnicalResearch(original.originalGoal) && !WebResearchPlan.isTechnicalResearch(it))
                OrchestrationTask.WebResearch(
                    if (useOriginalQuery) original.originalGoal else it, original.chatSessionId, productPrice = priceQuery,
                )
            }
            OrchestrationRoute.WORKSTATION -> result.normalizedGoal?.takeIf(String::isNotBlank)?.let { goal ->
                OrchestrationTask.Workstation(
                    goal = goal,
                    planFirst = !TextConversationIntent.requestsDirectExecution(original.originalGoal),
                )
            }
            OrchestrationRoute.QUANT -> result.normalizedGoal?.takeIf(String::isNotBlank)?.let(OrchestrationTask::Quant)
            OrchestrationRoute.CHAT, OrchestrationRoute.CLARIFY -> null
        } ?: return OrchestrationDecision.Blocked("SEMANTIC_PAYLOAD_INVALID", "语义路由结果缺少任务目标，任务未派发。", usage = usage)
        val reply = when {
            useWebResearch && priceQuery -> "我会查询公开网页上的商品价格。"
            useWebResearch -> "我会查找公开网页资料。"
            else -> result.reply
        }
        return dispatchDecision(route, task, reply, usage, canDispatch, result.displayUsage)
    }

    private fun routeAbelHostInput(
        goal: String,
        usage: TokenUsage? = null,
        displayUsage: TokenUsageSnapshot? = null,
    ): OrchestrationDecision? {
        val trimmed = goal.trim()
        if (trimmed.isEmpty() || AbelHostJobChatCommandPolicy.isPcDirective(trimmed)) return null
        val top = MarsCapabilityRegistry.recall(trimmed, topK = 4).firstOrNull() ?: return null
        val capabilityId = top.capability.id
        if (capabilityId != MarsCapabilityCard.ABEL_HOST_INSPECT_ID &&
            capabilityId != MarsCapabilityCard.ABEL_HOST_TASK_ID
        ) return null
        if (!exposeDeveloperCapabilities()) return OrchestrationDecision.Blocked(
            "ELDER_CARE_TOOL_UNAVAILABLE",
            MarsExperienceMode.TOOLS_UNAVAILABLE,
            usage = usage,
            displayUsage = displayUsage ?: TokenUsageSnapshot.fromExact(usage),
        )
        val resolvedDisplayUsage = displayUsage ?: TokenUsageSnapshot.fromExact(usage)
        if (capabilityId == MarsCapabilityCard.ABEL_HOST_INSPECT_ID) {
            val provider = abelHostSummaryProvider ?: AbelHostCapabilityBridge.current()?.let { active ->
                { active.inspectPairedHost()?.redactedSummary() }
            }
            val summary = try {
                provider?.invoke()
            } catch (e: AbelTunnelException) {
                return OrchestrationDecision.DirectReply(
                    "暂时无法读取电脑状态：${AbelTunnelErrorPolicy.friendlyMessage(e.errorCode)}",
                    zeroToken = usage == null,
                    usage = usage,
                    displayUsage = resolvedDisplayUsage,
                )
            } catch (_: Exception) {
                return OrchestrationDecision.DirectReply(
                    "暂时无法读取电脑状态，请稍后再试。",
                    zeroToken = usage == null,
                    usage = usage,
                    displayUsage = resolvedDisplayUsage,
                )
            }
            if (summary == null) {
                return OrchestrationDecision.DirectReply(
                    "还没有和电脑配对。请先在设置里完成电脑配对，之后可以让我看看电脑状态和已安装的工具。",
                    zeroToken = usage == null,
                    usage = usage,
                    displayUsage = resolvedDisplayUsage,
                )
            }
            return OrchestrationDecision.DirectReply(
                summary,
                zeroToken = usage == null,
                usage = usage,
                displayUsage = resolvedDisplayUsage,
            )
        }
        return OrchestrationDecision.DirectReply(
            "在电脑上执行命令需要你先确认。请发送：\n" +
                "/pc run --dir <执行目录> [--title <任务名>] -- <命令>\n" +
                "我会先生成确认卡片，确认后才会开始执行；高风险操作还会要求完成二次验证。",
            zeroToken = usage == null,
            usage = usage,
            displayUsage = resolvedDisplayUsage,
        )
    }

    private fun capabilityReply(
        cards: List<MarsCapabilityCard>,
        usage: TokenUsage? = null,
        displayUsage: TokenUsageSnapshot? = TokenUsageSnapshot.fromExact(usage),
    ): OrchestrationDecision {
        if (!exposeDeveloperCapabilities()) return OrchestrationDecision.Blocked(
            "ELDER_CARE_TOOL_UNAVAILABLE", MarsExperienceMode.TOOLS_UNAVAILABLE, usage = usage,
        )
        return OrchestrationDecision.DirectReply(
            cards.joinToString("\n") { "${it.title} · ${it.summary}" },
            zeroToken = usage == null,
            usage = usage,
            displayUsage = displayUsage ?: TokenUsageSnapshot.fromExact(usage),
            capabilityCards = cards,
        )
    }

    private fun dispatchDecision(
        route: OrchestrationRoute,
        task: OrchestrationTask,
        reply: String,
        usage: TokenUsage?,
        canDispatch: () -> Boolean,
        displayUsage: TokenUsageSnapshot? = TokenUsageSnapshot.fromExact(usage),
    ): OrchestrationDecision {
        if (!canDispatch()) return halted(usage)
        checkReadiness(task, canDispatch)?.let { return OrchestrationDecision.Blocked(it.code, it.message, usage = usage) }
        if (!canDispatch()) return halted(usage)
        return OrchestrationDecision.Dispatch(route, task, reply, usage, canDispatch, displayUsage)
    }

    private fun checkHandoff(
        goal: String,
        context: FastBrainRouteContext,
        modelGenerated: Boolean,
        usage: TokenUsage? = null,
    ): OrchestrationDecision.Blocked? =
        firstHopCoordinator.checkHandoffSafety(goal, context, modelGenerated)?.let { blocked(it, usage) }

    private fun blocked(plan: FirstHopPlan.BlockedHardStop, usage: TokenUsage? = null) =
        OrchestrationDecision.Blocked(plan.reasonCode, plan.blockMessage, plan.requiresL2Approval, usage)

    companion object {
        internal fun isRecentActivityFollowUp(goal: String): Boolean {
            val text = goal.trim()
            return (MODULE_ACTIVITY_QUESTION.matches(text) || MODULE_ACTIVITY_CONTINUATION.matches(text) ||
                WebResearchPlan.isStatusQuestion(text)) && !TextConversationIntent.requestsDeviceControl(text) &&
                PurchaseIntentClassifier.classify(text) == PurchaseIntentClassifier.Intent.NON_PURCHASE
        }

        internal fun recallCards(goal: String): List<MarsCapabilityCard> =
            recalledCapabilities(goal).mapNotNull { MarsCapabilityCard.fromId(it.capability.id) }

        /** A finalized user input can supplement a task without dispatching a new one. */
        internal fun routeSupplement(
            sessionId: String,
            goal: String,
            emergencyStopBus: EmergencyStopBus,
            submitSupplement: (String, String) -> SteeringSubmission?,
        ): OrchestrationDecision? {
            if (emergencyStopBus.isKilled()) return halted()
            if (Gate1TaintScanner.containsTaint(goal)) return tainted()
            return when (submitSupplement(sessionId, goal)) {
                SteeringSubmission.ACCEPTED -> OrchestrationDecision.DirectReply(
                    "补充条件已入队，任务会在下一次检查时读取。", zeroToken = true, userInputRecorded = true,
                    speechKind = Kind.PROGRESS,
                )
                SteeringSubmission.INACTIVE, null -> null
                SteeringSubmission.WINDOW_CLOSED -> OrchestrationDecision.Blocked(
                    "STEERING_WINDOW_CLOSED", "任务已进入最后一步，这条补充未加入。",
                )
                SteeringSubmission.TAINT_BLOCKED -> tainted()
                SteeringSubmission.L2_REQUIRED -> OrchestrationDecision.Blocked(
                    "L2_ACTION_REQUIRED", "补充条件涉及需审批的操作，未加入任务。", requiresL2Approval = true,
                )
                SteeringSubmission.INVALID -> OrchestrationDecision.Blocked("STEERING_INVALID", "补充条件应为 1 至 160 个字。")
                SteeringSubmission.FULL -> OrchestrationDecision.Blocked("STEERING_FULL", "补充队列已满，请等任务进入下一步。")
                SteeringSubmission.STORAGE_UNAVAILABLE -> OrchestrationDecision.Blocked(
                    "STEERING_STORAGE_UNAVAILABLE", "补充条件未保存，请稍后重试。",
                )
            }
        }

        private fun tainted(usage: TokenUsage? = null) =
            OrchestrationDecision.Blocked("BLOCKED_PROMPT_INJECTION", "检测到指令注入，任务未派发。", usage = usage)

        private fun halted(usage: TokenUsage? = null) =
            OrchestrationDecision.Blocked("HALTED_USER_KILL", "任务已取消，未派发。", usage = usage)

        private val MODE1_DIRECT_HANDOFFS = setOf("MODE1_ACTION_REQUIRED", PurchasePreparation.reasonCode)
        private val MODULE_ACTIVITY_QUESTION = Regex(
            """(?:请问)?[^。！？!?，,]{0,20}(?:好了吗|[查做跑]得怎么样|进度呢|结果呢|完成了(?:吗|没)|怎么样了)[。！？?!\s]*""",
        )
        private val MODULE_ACTIVITY_CONTINUATION = Regex(
            """(?:请(?:你)?|帮我|麻烦(?:你)?)?(?:按(?:照)?|根据)\s*(?:刚才|刚刚|之前|上次)(?:的)?""" +
                """(?:工作区|工作站|终端|网页(?:研究)?|控机|设备任务|后台任务)?(?:的)?""" +
                """(?:结果|结论|进度)(?:接着(?:做)?|继续(?:做|处理)?)[。！？?!\s]*""",
        )
        private const val RESEARCH_PREFIX =
            """(?:(?:请(?:你)?|麻烦(?:你)?|能否|可以|帮我|给我|重新|再|先)[\s，,]*)*"""
        private val SEMANTIC_FALLBACK_REASON_CODES = setOf(
            "SEMANTIC_ROUTER_UNAVAILABLE",
            "SEMANTIC_ROUTER_TIMEOUT",
            "SEMANTIC_RESPONSE_INVALID",
            "SEMANTIC_ROUTER_UPSTREAM",
            "SEMANTIC_ROUTER_RATE_LIMIT",
        )
        private val SPEC_RESEARCH_COMMAND = Regex(
            """^$RESEARCH_PREFIX(?:(?:查|核对)[^，,。！？?!]{0,12}规格|核[^，,。！？?!]{0,12}(?:型号[^，,。！？?!]{0,6}价格|报价))""",
        )
        private val PRICE_QUERY = Regex(
            """^$RESEARCH_PREFIX(?:(?:全网|跨平台|多平台)\s*)?(?:比价|查价|核价|compare (?:the )?prices\b|how much does .+ cost\b)|""" +
                """(?:报价|售价|卖多少钱|(?:现在|目前)多少钱|哪(?:里|家|个平台)(?:买)?(?:更|最)?便宜)[。？！?!\s]*$""",
            RegexOption.IGNORE_CASE,
        )
        private val VARIANT_CORRECTION_CUES = listOf("不对", "错了", "重来", "重新来", "搞错了", "不是这样")
        private val VIDEO_RENDER_CUES = Regex("(?i)(?:视频|分镜|短片|出片|mp4|渲染管线|video_render)")
        private val EXPLICIT_CODE_CUES = Regex("(?i)(?:/pc|写脚本|写代码|python|ffmpeg|node|bash|shell|单元测试)")

        internal fun shouldKeepVideoRenderInChat(originalGoal: String, normalizedGoal: String?): Boolean {
            val combined = "${originalGoal} ${normalizedGoal.orEmpty()}"
            return VIDEO_RENDER_CUES.containsMatchIn(combined) && !EXPLICIT_CODE_CUES.containsMatchIn(originalGoal)
        }
    }

}
