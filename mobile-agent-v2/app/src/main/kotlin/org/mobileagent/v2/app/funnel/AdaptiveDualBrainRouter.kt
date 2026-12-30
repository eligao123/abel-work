package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.EffortAwareSlowBrainBackend
import org.mobileagent.v2.app.PaymentAuthSurfaceDetector
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
import org.mobileagent.v2.app.agent.contracts.TransitionRisk
import org.mobileagent.v2.app.world.SqliteMicroWorldModel
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Shared mutable session state preserved across [AdaptiveDualBrainRouter.withReasoningEffort] views
 * created per step by [org.mobileagent.v2.app.Mode1TaskOrchestrator].
 */
internal class DualBrainSessionState(
    val sessionId: String,
    val taskGoal: String,
) {
    @Volatile var stepCounter: Int = 0
    @Volatile var pendingL1: PendingL1Execution? = null
    @Volatile var consecutiveL2NonConverge: Int = 0
    @Volatile var lastSurfaceFingerprint: String? = null
    @Volatile var lastSkeletonFingerprint: String? = null
    @Volatile var lastSemanticAnchorHash: String? = null
    @Volatile var lastSurfacePackageName: String? = null
    @Volatile var lastActionKey: String? = null
    @Volatile var hadAnySecurityAlert: Boolean = false
    @Volatile var stage2SkuClarificationAsked: Boolean = false
    @Volatile var highestRatingStoreMilestoneSpoken: Boolean = false
    @Volatile var recommendedSkuMilestoneSpoken: Boolean = false
    val observations = CopyOnWriteArrayList<SessionStepObservation>()
    val recentSteps = ArrayDeque<String>()

    fun appendRecentStep(entry: String) {
        synchronized(recentSteps) {
            if (recentSteps.size >= 6) recentSteps.removeFirst()
            recentSteps.addLast(entry.take(100))
        }
    }

    fun recentStepList(): List<String> = synchronized(recentSteps) { recentSteps.toList() }
}

/**
 * Zero-red-line decorator over [SlowBrainBackend] implementing the 4-tier decision funnel:
 *   - L1: CAS Symbolic Pathway fast-path (0 Token, <100ms) in [PathwayExecutionMode.ACTIVE],
 *         or silent prediction + agreement logging in [PathwayExecutionMode.SHADOW].
 *   - Surprise Hard Interrupts (S1_DRIFT / S2_ANCHOR_MISSING / S3_SEMANTIC_FORK / S4_GATE_BOUNDARY).
 *   - L2: Model-agnostic [OrchestratorBackend] (CloudFlashBackend or LocalModelOrchestratorBackend)
 *         with 2-step non-convergence escalation to L3.
 *   - L3: Underlying [SlowBrainBackend] (HttpsCloudSlowBrain), feeding clean trajectories back
 *         to [CasExperienceDistiller].
 */
internal class AdaptiveDualBrainRouter private constructor(
    private val slowBrainL3: SlowBrainBackend,
    private val pathwayStore: SemanticPathwayStore,
    private val distiller: CasExperienceDistiller,
    private val modeProvider: () -> PathwayExecutionMode,
    private val l2BackendProvider: () -> OrchestratorBackend?,
    private val toolRegistry: FastBrainToolRegistry?,
    private val emergencyKilled: () -> Boolean,
    private val onProgress: (String) -> Unit,
    private val sessionState: DualBrainSessionState,
    private val enableL2WithoutCandidates: Boolean,
    private val purchasePreparation: Boolean,
    private val onShoppingMilestone: (String) -> Unit,
    private val worldModel: SqliteMicroWorldModel? = null,
    private val appVersionProvider: (String) -> Long = { 0L },
    private val onTierDecision: ((String) -> Unit)? = null,
) : EffortAwareSlowBrainBackend {

    constructor(
        sessionId: String,
        taskGoal: String,
        slowBrainL3: SlowBrainBackend,
        pathwayStore: SemanticPathwayStore,
        distiller: CasExperienceDistiller = CasExperienceDistiller(pathwayStore),
        modeProvider: () -> PathwayExecutionMode,
        l2BackendProvider: () -> OrchestratorBackend? = { null },
        toolRegistry: FastBrainToolRegistry? = null,
        emergencyKilled: () -> Boolean = { false },
        onProgress: (String) -> Unit = {},
        enableL2WithoutCandidates: Boolean = false,
        sharedState: DualBrainSessionState = DualBrainSessionState(sessionId, taskGoal),
        purchasePreparation: Boolean = false,
        onShoppingMilestone: (String) -> Unit = {},
        worldModel: SqliteMicroWorldModel? = null,
        appVersionProvider: (String) -> Long = { 0L },
        onTierDecision: ((String) -> Unit)? = null,
    ) : this(
        slowBrainL3 = slowBrainL3,
        pathwayStore = pathwayStore,
        distiller = distiller,
        modeProvider = modeProvider,
        l2BackendProvider = l2BackendProvider,
        toolRegistry = toolRegistry,
        emergencyKilled = emergencyKilled,
        onProgress = onProgress,
        sessionState = sharedState,
        enableL2WithoutCandidates = enableL2WithoutCandidates,
        purchasePreparation = purchasePreparation,
        onShoppingMilestone = onShoppingMilestone,
        worldModel = worldModel,
        appVersionProvider = appVersionProvider,
        onTierDecision = onTierDecision,
    )

    override fun withReasoningEffort(effort: ReasoningEffort): SlowBrainBackend {
        val routedL3 = (slowBrainL3 as? EffortAwareSlowBrainBackend)?.withReasoningEffort(effort) ?: slowBrainL3
        if (routedL3 === slowBrainL3) return this
        return AdaptiveDualBrainRouter(
            slowBrainL3 = routedL3,
            pathwayStore = pathwayStore,
            distiller = distiller,
            modeProvider = modeProvider,
            l2BackendProvider = l2BackendProvider,
            toolRegistry = toolRegistry,
            emergencyKilled = emergencyKilled,
            onProgress = onProgress,
            sessionState = sessionState,
            enableL2WithoutCandidates = enableL2WithoutCandidates,
            purchasePreparation = purchasePreparation,
            onShoppingMilestone = onShoppingMilestone,
            worldModel = worldModel,
            appVersionProvider = appVersionProvider,
            onTierDecision = onTierDecision,
        )
    }

    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
        if (emergencyKilled()) {
            throw IllegalStateException("EMERGENCY_STOP_ACTIVE")
        }
        val stepIndex = ++sessionState.stepCounter
        val mode = modeProvider()
        val skeleton = SurfaceSkeletonFingerprint.extract(surface)
        val appVersion = runCatching { appVersionProvider(surface.packageName) }.getOrDefault(0L)
        val previousFingerprint = sessionState.lastSurfaceFingerprint
        val previousSkeleton = sessionState.lastSkeletonFingerprint
        val previousSemanticAnchorHash = sessionState.lastSemanticAnchorHash
        val previousPackageName = sessionState.lastSurfacePackageName
        val previousActionKey = sessionState.lastActionKey

        // 1. Complete previous observation's afterSurface & check pending L1 verification.
        sessionState.observations.lastOrNull()?.let { prev ->
            if (prev.afterSurface == null) {
                prev.afterSurface = surface
            }
        }
        val surfaceChangedFromPrev = previousFingerprint != null &&
            previousFingerprint != surface.surfaceFingerprint
        sessionState.lastSurfaceFingerprint = surface.surfaceFingerprint
        sessionState.lastSkeletonFingerprint = skeleton.skeletonFingerprint
        sessionState.lastSemanticAnchorHash = skeleton.semanticAnchorHash
        sessionState.lastSurfacePackageName = surface.packageName

        val pendingL1 = sessionState.pendingL1
        sessionState.pendingL1 = null

        // If surface advanced cleanly, reset consecutive L2 non-convergence counter.
        if (surfaceChangedFromPrev && sessionState.consecutiveL2NonConverge > 0) {
            sessionState.consecutiveL2NonConverge = 0
        }

        // 2. Run pre-decision SurpriseDetector (S4 > S1/S3).
        val preInterrupt = SurpriseDetector.detectPreDecision(
            surface = surface,
            pendingL1 = pendingL1,
            expectedSemanticAnchorHash = pendingL1?.expectedNextSemanticAnchorHash.orEmpty(),
            actualSemanticAnchorHash = skeleton.semanticAnchorHash,
        )

        // Feed the previous step's (state, action) -> current structural skeleton into the micro
        // world model so no-op clicks, drift and risk tags are accumulated per app version.
        if (previousSkeleton != null) {
            feedMicroWorldModel(
                previousSkeleton = previousSkeleton,
                previousSemanticAnchorHash = previousSemanticAnchorHash.orEmpty(),
                previousActionKey = previousActionKey ?: ActionKind.UNKNOWN.name,
                currentSkeleton = skeleton.skeletonFingerprint,
                currentSemanticAnchorHash = skeleton.semanticAnchorHash,
                surfaceChanged = surfaceChangedFromPrev || previousPackageName != surface.packageName,
                riskTag = riskTagForSurface(surface, preInterrupt),
                appVersionCode = appVersion,
            )
        }

        // Dynamic single-line pitfall hints for L2/L3; never part of the static cache prefix.
        val pitfallHints = worldModel?.let { model ->
            runCatching {
                model.queryPitfallWarnings(
                    stateHash = skeleton.skeletonFingerprint,
                    appVersionCode = appVersion,
                    maxHints = 2,
                    semanticAnchorHash = skeleton.semanticAnchorHash,
                )
            }.getOrDefault(emptyList())
        }.orEmpty().toMutableList()

        // If previous L1 step landed cleanly on expected_next_fp (or refreshed to the same structural
        // skeleton on a dynamic page), verify & boost its hit count. A different interactive semantic
        // anchor on the same skeleton (product A vs product B) is NOT a clean landing.
        val expectedNextSemanticAnchor = pendingL1?.expectedNextSemanticAnchorHash.orEmpty()
        val semanticLandingCompatible = expectedNextSemanticAnchor.isBlank() ||
            skeleton.semanticAnchorHash.isBlank() ||
            expectedNextSemanticAnchor == skeleton.semanticAnchorHash
        val landedOnExpected = pendingL1 != null && semanticLandingCompatible && (
            pendingL1.expectedNextFp.isBlank() ||
                surface.surfaceFingerprint == pendingL1.expectedNextFp ||
                (pendingL1.expectedNextSkeletonFp.isNotBlank() &&
                    pendingL1.expectedNextSkeletonFp == skeleton.skeletonFingerprint &&
                    (pendingL1.expectedPackageName.isBlank() || pendingL1.expectedPackageName == surface.packageName))
            )
        if (landedOnExpected &&
            preInterrupt?.kind != SurpriseKind.S1_DRIFT &&
            preInterrupt?.kind != SurpriseKind.S3_SEMANTIC_FORK
        ) {
            runCatching { pathwayStore.recordActiveHitVerified(pendingL1!!.pathwayId) }
        }

        if (preInterrupt != null) {
            runCatching { pathwayStore.recordSurpriseStat(preInterrupt.kind) }
            when (preInterrupt.kind) {
                SurpriseKind.S4_GATE_BOUNDARY -> {
                    onProgress("S4 安全边界拦截 -> 强制交由 L3 慢脑与 Gate 2 核验")
                    return invokeL3AndRecord(
                        surface, prompt, deadlineNanos, stepIndex,
                        shadowPrediction = null, extraUsage = null, pitfallHints = pitfallHints,
                    )
                }
                SurpriseKind.S1_DRIFT -> {
                    preInterrupt.pathwayId?.let { pid ->
                        val updated = runCatching { pathwayStore.recordSurprise(pid) }.getOrNull()
                        val demoteNote = if (updated?.status == PathwayStatus.DEMOTED) "（已触发熔断降级 DEMOTED）" else ""
                        onProgress("S1 页面漂移中断 -> 退出 L1 直通$demoteNote")
                    }
                    sessionState.observations.lastOrNull()?.let { last ->
                        sessionState.observations[sessionState.observations.lastIndex] = last.copy(hadRetryOrDrift = true)
                    }
                }
                SurpriseKind.S3_SEMANTIC_FORK -> {
                    onProgress("S3 语义分叉节点 -> 交由 L2/L3 权衡或澄清")
                }
                SurpriseKind.S2_ANCHOR_MISSING -> Unit
            }
        }

        // 3. L1 CAS Symbolic Pathway (PROMOTED edges) when mode != OFF and no S1/S3/S4.
        var shadowPrediction: PathwayMatchResult.Matched? = null
        if (mode != PathwayExecutionMode.OFF && preInterrupt == null) {
            val promotedEdges = runCatching {
                pathwayStore.findPromoted(
                    packageName = surface.packageName,
                    fromSurfaceFp = surface.surfaceFingerprint,
                    fromSkeletonFp = skeleton.skeletonFingerprint,
                    anchorTokens = skeleton.anchorTokens,
                    appVersionCode = appVersion,
                    fromSemanticAnchorHash = skeleton.semanticAnchorHash,
                )
            }.getOrDefault(emptyList())

            if (promotedEdges.isNotEmpty()) {
                when (val matchRes = PathwayMatcher.selectBestMatch(surface, promotedEdges, sessionState.taskGoal)) {
                    is PathwayMatchResult.Matched -> {
                        if (mode == PathwayExecutionMode.ACTIVE) {
                            val proposal = PathwayMatcher.buildProposal(
                                surface = surface,
                                matched = matchRes,
                                deadlineNanos = deadlineNanos,
                                brainTierTag = TIER_FAST_PATHWAY,
                            )
                            val l1ActionKey = actionKeyFor(surface, proposal)
                            val worldAdvice = worldModel?.let { model ->
                                runCatching {
                                    model.advise(
                                        stateHash = skeleton.skeletonFingerprint,
                                        candidateOptions = listOf(l1ActionKey),
                                        lastStateHash = previousSkeleton,
                                        lastAction = previousActionKey,
                                        appVersionCode = appVersion,
                                        semanticAnchorHash = skeleton.semanticAnchorHash,
                                        lastSemanticAnchorHash = previousSemanticAnchorHash.orEmpty(),
                                    )
                                }.getOrNull()
                            }
                            if (worldAdvice?.noOpWarning != null ||
                                worldAdvice?.predictedRisk == TransitionRisk.HIGH_RISK_GATE2
                            ) {
                                worldAdvice.noOpWarning?.let { warning ->
                                    if (warning !in pitfallHints && pitfallHints.size < 3) {
                                        pitfallHints += warning
                                    }
                                }
                                onTierDecision?.invoke(
                                    "tier=L1_BLOCKED_BY_WORLD_MODEL subgoal=${matchRes.edge.subgoalTag} risk=${worldAdvice.predictedRisk.name} noOp=${worldAdvice.noOpWarning != null} pitfallHints=${pitfallHints.size}",
                                )
                                onProgress("微型世界模型拦截无效/高风险熟路 -> 交由慢脑决策")
                            } else {
                                sessionState.pendingL1 = PendingL1Execution(
                                    pathwayId = matchRes.edge.pathwayId,
                                    expectedNextFp = matchRes.edge.expectedNextFp,
                                    subgoalTag = matchRes.edge.subgoalTag,
                                    expectedNextSkeletonFp = matchRes.edge.expectedNextSkeletonFp,
                                    expectedPackageName = surface.packageName,
                                    expectedNextSemanticAnchorHash = matchRes.edge.expectedNextSemanticAnchorHash,
                                )
                                runCatching {
                                    pathwayStore.recordTierExecution(TIER_FAST_PATHWAY, ESTIMATED_SAVED_TOKENS_PER_L1_STEP)
                                }
                                onTierDecision?.invoke(
                                    "tier=$TIER_FAST_PATHWAY subgoal=${matchRes.edge.subgoalTag} pitfallHints=${pitfallHints.size}",
                                )
                                onProgress("L1 熟路直通 · 0 Token (${matchRes.edge.subgoalTag})")
                                val response = BrainResponse(
                                    proposal = proposal,
                                    usage = TokenUsage(0L, 0L),
                                    done = false,
                                    summary = null,
                                )
                                recordObservation(stepIndex, surface, proposal, matchRes.edge.subgoalTag, TIER_FAST_PATHWAY)
                                return response
                            }
                        } else {
                            // SHADOW mode: record prediction silently, do NOT take control.
                            shadowPrediction = matchRes
                        }
                    }
                    is PathwayMatchResult.AnchorMissing -> {
                        runCatching {
                            pathwayStore.recordSurpriseStat(SurpriseKind.S2_ANCHOR_MISSING)
                            if (mode == PathwayExecutionMode.ACTIVE) {
                                pathwayStore.recordSurprise(matchRes.edge.pathwayId)
                            }
                        }
                        if (mode == PathwayExecutionMode.ACTIVE) {
                            onProgress("S2 锚点缺失(${matchRes.reason}) -> 禁止盲点，交由 L2/L3")
                        }
                    }
                    null -> Unit
                }
            }
        }

        // 4. L2 Fast Orchestrator (ACTIVE mode only, when L2 backend available & < 2 consecutive non-convergences).
        var l2AccumulatedUsage: TokenUsage? = null
        val l2Backend = if (mode == PathwayExecutionMode.ACTIVE &&
            sessionState.consecutiveL2NonConverge < MAX_CONSECUTIVE_L2_NON_CONVERGE
        ) {
            l2BackendProvider()
        } else null

        if (l2Backend != null && !emergencyKilled()) {
            val candidateEdges = runCatching {
                pathwayStore.findCandidatesAndPromoted(
                    packageName = surface.packageName,
                    fromSurfaceFp = surface.surfaceFingerprint,
                    fromSkeletonFp = skeleton.skeletonFingerprint,
                    anchorTokens = skeleton.anchorTokens,
                    appVersionCode = appVersion,
                    fromSemanticAnchorHash = skeleton.semanticAnchorHash,
                )
            }.getOrDefault(emptyList())

            val shouldCallL2 = candidateEdges.isNotEmpty() ||
                preInterrupt?.kind == SurpriseKind.S1_DRIFT ||
                preInterrupt?.kind == SurpriseKind.S3_SEMANTIC_FORK ||
                enableL2WithoutCandidates

            if (shouldCallL2) {
                val candidateHints = candidateEdges.map { edge ->
                    CandidatePathwayHint(
                        pathwayId = edge.pathwayId,
                        subgoalTag = edge.subgoalTag,
                        actionKind = edge.actionType,
                        anchorLabel = edge.anchor.shortLabel(),
                        cleanStreak = edge.cleanStreak,
                    )
                }
                val compactInput = OrchestratorCompactInput(
                    sessionId = sessionState.sessionId,
                    packageName = surface.packageName,
                    surfaceFingerprint = surface.surfaceFingerprint,
                    goal = sessionState.taskGoal,
                    compactUiSummary = OrchestratorPromptCodec.buildCompactUiSummary(surface),
                    availableTools = toolRegistry?.availableToolNames().orEmpty(),
                    candidatePathways = candidateHints,
                    recentSteps = sessionState.recentStepList(),
                    pitfallHints = pitfallHints,
                )
                val l2Out = runCatching { l2Backend.decide(compactInput, deadlineNanos) }.getOrNull()
                if (l2Out != null) {
                    if (l2Out.usage.isExactAndNonNegative()) {
                        l2AccumulatedUsage = l2Out.usage
                    }
                    val resolvedL2 = tryResolveL2Decision(
                        l2Out = l2Out,
                        surface = surface,
                        candidateEdges = candidateEdges,
                        deadlineNanos = deadlineNanos,
                        stepIndex = stepIndex,
                    )
                    if (resolvedL2 != null) {
                        sessionState.consecutiveL2NonConverge = 0
                        return resolvedL2
                    }
                }
                sessionState.consecutiveL2NonConverge++
                if (sessionState.consecutiveL2NonConverge >= MAX_CONSECUTIVE_L2_NON_CONVERGE) {
                    onProgress("L2 连续 ${sessionState.consecutiveL2NonConverge} 步未收敛 -> 自动升级 L3 强慢脑")
                }
            }
        }

        // 5. L3 Heavy SlowBrain fallback (always available & authoritative).
        return invokeL3AndRecord(
            surface = surface,
            prompt = prompt,
            deadlineNanos = deadlineNanos,
            stepIndex = stepIndex,
            shadowPrediction = shadowPrediction,
            extraUsage = l2AccumulatedUsage,
            pitfallHints = pitfallHints,
        )
    }

    private fun tryResolveL2Decision(
        l2Out: OrchestratorDecisionOutput,
        surface: ObservedSurface,
        candidateEdges: List<SemanticPathwayEdge>,
        deadlineNanos: Long,
        stepIndex: Int,
    ): BrainResponse? {
        return when (l2Out.decision) {
            OrchestratorDecisionKind.EXECUTE_PATHWAY -> {
                val edge = candidateEdges.firstOrNull { it.pathwayId == l2Out.pathwayId } ?: return null
                val matched = PathwayMatcher.match(surface, edge, sessionState.taskGoal) as? PathwayMatchResult.Matched
                    ?: return null
                val refusal = PathwaySafetyBlacklist.refusalReasonForRecording(
                    surface = surface,
                    proposal = PathwayMatcher.buildProposal(surface, matched, deadlineNanos, l2Out.backendTag),
                    targetNode = matched.matchedNode,
                )
                if (refusal != null) return null

                val proposal = PathwayMatcher.buildProposal(
                    surface = surface,
                    matched = matched,
                    deadlineNanos = deadlineNanos,
                    brainTierTag = l2Out.backendTag,
                )
                runCatching {
                    pathwayStore.recordTierExecution(l2Out.backendTag, ESTIMATED_SAVED_TOKENS_PER_L2_STEP)
                }
                onProgress("L2 快编排(${l2Out.backendTag}) 执行通路 ${edge.subgoalTag}")
                onTierDecision?.invoke("tier=${l2Out.backendTag} subgoal=${edge.subgoalTag} pitfallHints=0")
                recordObservation(stepIndex, surface, proposal, edge.subgoalTag, l2Out.backendTag)
                BrainResponse(proposal = proposal, usage = l2Out.usage, done = false, summary = null)
            }
            OrchestratorDecisionKind.CALL_LOCAL_TOOL -> {
                val toolName = l2Out.toolName ?: return null
                val result = toolRegistry?.invoke(toolName, l2Out.toolArgs) ?: return null
                if (!result.ok) return null
                runCatching {
                    pathwayStore.recordTierExecution(l2Out.backendTag, ESTIMATED_SAVED_TOKENS_PER_L2_STEP)
                }
                onProgress("L2 快编排(${l2Out.backendTag}) 调用本地工具 $toolName")
                BrainResponse(
                    proposal = buildTerminalReplyProposal(surface, deadlineNanos, l2Out.backendTag),
                    usage = l2Out.usage,
                    done = true,
                    summary = result.output,
                )
            }
            OrchestratorDecisionKind.DIRECT_REPLY -> {
                val reply = l2Out.reply?.takeIf { it.isNotBlank() } ?: return null
                runCatching {
                    pathwayStore.recordTierExecution(l2Out.backendTag, ESTIMATED_SAVED_TOKENS_PER_L2_STEP)
                }
                onProgress("L2 快编排(${l2Out.backendTag}) 直接答复")
                BrainResponse(
                    proposal = buildTerminalReplyProposal(surface, deadlineNanos, l2Out.backendTag),
                    usage = l2Out.usage,
                    done = true,
                    summary = reply,
                )
            }
            OrchestratorDecisionKind.ESCALATE_SLOW_BRAIN -> null
        }
    }

    private fun invokeL3AndRecord(
        surface: ObservedSurface,
        prompt: String,
        deadlineNanos: Long,
        stepIndex: Int,
        shadowPrediction: PathwayMatchResult.Matched?,
        extraUsage: TokenUsage?,
        pitfallHints: List<String> = emptyList(),
    ): BrainResponse {
        if (emergencyKilled()) {
            throw IllegalStateException("EMERGENCY_STOP_ACTIVE")
        }
        val effectivePrompt = if (pitfallHints.isEmpty()) {
            prompt
        } else {
            prompt.trimEnd() + "\n" + pitfallHints.take(2).joinToString(" | ")
        }
        val rawResponse = slowBrainL3.invoke(surface, effectivePrompt, deadlineNanos)
        val combinedUsage = combineExactUsage(extraUsage, rawResponse.usage)
        val taggedMetadata = LinkedHashMap(rawResponse.proposal.metadata).apply {
            put(PathwayMatcher.META_BRAIN_TIER, TIER_CLOUD_SLOW_BRAIN)
        }
        val taggedProposal = rawResponse.proposal.copy(metadata = taggedMetadata)
        val taggedResponse = rawResponse.copy(proposal = taggedProposal, usage = combinedUsage)

        runCatching { pathwayStore.recordTierExecution(TIER_CLOUD_SLOW_BRAIN, 0L) }

        // Evaluate Shadow Mode prediction agreement against authoritative L3 decision.
        if (shadowPrediction != null && !rawResponse.done &&
            CloudSlowBrainProtocol.extractClarification(rawResponse) == null
        ) {
            val agreed = isShadowAgreement(shadowPrediction, rawResponse.proposal)
            val savedEst = rawResponse.usage.totalTokens ?: ESTIMATED_SAVED_TOKENS_PER_L1_STEP
            runCatching { pathwayStore.recordShadowComparison(agreed = agreed, estimatedSavedTokens = savedEst) }
            onProgress(
                if (agreed) "影子验证命中(${shadowPrediction.edge.subgoalTag}) · 可省约 $savedEst tok"
                else "影子验证偏离(${shadowPrediction.edge.subgoalTag} vs ${rawResponse.proposal.actionKind.name})",
            )
        }

        if (!rawResponse.done && CloudSlowBrainProtocol.extractClarification(rawResponse) == null) {
            val subgoal = SubgoalTagNormalizer.infer(sessionState.taskGoal, surface, taggedProposal)
            onTierDecision?.invoke("tier=$TIER_CLOUD_SLOW_BRAIN subgoal=$subgoal pitfallHints=${pitfallHints.size}")
            recordObservation(stepIndex, surface, taggedProposal, subgoal, TIER_CLOUD_SLOW_BRAIN)
        } else {
            onTierDecision?.invoke("tier=$TIER_CLOUD_SLOW_BRAIN subgoal=TERMINAL_OR_CLARIFY pitfallHints=${pitfallHints.size}")
        }
        return taggedResponse
    }

    private fun buildZeroTokenClarificationResponse(
        surface: ObservedSurface,
        deadlineNanos: Long,
        question: String,
        options: List<String>,
    ): BrainResponse {
        val metadata = linkedMapOf<String, String>(
            PathwayMatcher.META_BRAIN_TIER to "SHOPPING_FEATURE_EXTRACTOR",
            CloudSlowBrainProtocol.META_CLARIFICATION_QUESTION to question,
            CloudSlowBrainProtocol.META_CLARIFICATION_OPTION_COUNT to options.size.toString(),
        )
        options.take(CloudSlowBrainProtocol.MAX_CLARIFICATION_OPTIONS).forEachIndexed { idx, opt ->
            metadata["${CloudSlowBrainProtocol.META_CLARIFICATION_OPTION_PREFIX}$idx"] = opt
        }
        return BrainResponse(
            proposal = ActionProposal(
                actionId = UUID.randomUUID().toString(),
                sessionId = "shopping-stage2-clarify",
                captureId = surface.captureId,
                monotonicDeadlineNanos = deadlineNanos,
                actionKind = ActionKind.UNKNOWN,
                expectedSurfaceFingerprint = surface.surfaceFingerprint,
                metadata = metadata,
            ),
            usage = TokenUsage(0L, 0L),
            done = false,
            summary = null,
        )
    }

    private fun recordObservation(
        stepIndex: Int,
        surface: ObservedSurface,
        proposal: ActionProposal,
        subgoalTag: String,
        brainTier: String,
    ) {
        sessionState.observations.add(
            SessionStepObservation(
                stepIndex = stepIndex,
                beforeSurface = surface,
                proposal = proposal,
                subgoalTag = subgoalTag,
                brainTier = brainTier,
                executed = true,
            ),
        )
        sessionState.appendRecentStep("step=$stepIndex tier=$brainTier action=${proposal.actionKind.name} subgoal=$subgoalTag")
        sessionState.lastActionKey = actionKeyFor(surface, proposal)
    }

    private fun actionKeyFor(surface: ObservedSurface, proposal: ActionProposal): String {
        val node = proposal.nodeId?.let(surface::nodeById)
        val label = node?.let { PathwayAnchorSignature.sanitizeStaticLabel(it.text ?: it.contentDescription) }
        return label?.takeIf { it.isNotBlank() } ?: proposal.actionKind.name
    }

    private fun feedMicroWorldModel(
        previousSkeleton: String,
        previousSemanticAnchorHash: String,
        previousActionKey: String,
        currentSkeleton: String,
        currentSemanticAnchorHash: String,
        surfaceChanged: Boolean,
        riskTag: TransitionRisk,
        appVersionCode: Long,
    ) {
        val model = worldModel ?: return
        runCatching {
            model.recordDecision(
                CasDecisionTriple(
                    stateHash = previousSkeleton,
                    userAction = previousActionKey,
                    deltaNextStateHash = currentSkeleton,
                    timestampMs = System.currentTimeMillis(),
                    riskTag = riskTag,
                    appVersionCode = appVersionCode,
                    surfaceChanged = surfaceChanged,
                ),
                fromSemanticAnchorHash = previousSemanticAnchorHash,
                toSemanticAnchorHash = currentSemanticAnchorHash,
            )
        }
    }

    private fun riskTagForSurface(surface: ObservedSurface, preInterrupt: SurpriseInterrupt?): TransitionRisk {
        val protectedSurface = surface.isSecureFlagSuspected ||
            surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED ||
            PaymentAuthSurfaceDetector.detectAuthSurface(surface, inPaymentFlow = false) != null
        return when {
            protectedSurface || preInterrupt?.kind == SurpriseKind.S4_GATE_BOUNDARY -> TransitionRisk.HIGH_RISK_GATE2
            preInterrupt?.kind == SurpriseKind.S1_DRIFT -> TransitionRisk.UNEXPECTED_POPUP
            else -> TransitionRisk.LOW
        }
    }

    /** Marks the most recent recorded step as having encountered a drift/retry or execution refusal. */
    fun markLastStepInterrupted(securityAlert: Boolean = false) {
        if (securityAlert) sessionState.hadAnySecurityAlert = true
        val idx = sessionState.observations.lastIndex
        if (idx >= 0) {
            val last = sessionState.observations[idx]
            sessionState.observations[idx] = last.copy(
                executed = false,
                hadRetryOrDrift = true,
                hadSecurityAlert = last.hadSecurityAlert || securityAlert,
            )
        }
    }

    /**
     * Triggers offline CAS experience distillation once the task session finishes.
     * Strictly skips distillation unless [completed] is true and [hadSecurityAlerts] is false.
     */
    fun finishSession(
        completed: Boolean,
        hadSecurityAlerts: Boolean,
        finalSurface: ObservedSurface? = null,
    ): DistillationResult {
        if (modeProvider() == PathwayExecutionMode.OFF) {
            return DistillationResult(0, 0, 0, 0, skippedReason = "PATHWAY_MODE_OFF")
        }
        if (finalSurface != null) {
            sessionState.observations.lastOrNull()?.let { last ->
                if (last.afterSurface == null) last.afterSurface = finalSurface
            }
            // Verify final pending L1 step if the task completed right after it.
            val pending = sessionState.pendingL1
            val finalSkeleton = SurfaceSkeletonFingerprint.extract(finalSurface)
            val semanticLandingCompatible = pending != null && (
                pending.expectedNextSemanticAnchorHash.isBlank() ||
                    finalSkeleton.semanticAnchorHash.isBlank() ||
                    pending.expectedNextSemanticAnchorHash == finalSkeleton.semanticAnchorHash
                )
            val landedOnExpected = pending != null && semanticLandingCompatible && (
                pending.expectedNextFp.isBlank() ||
                    finalSurface.surfaceFingerprint == pending.expectedNextFp ||
                    (pending.expectedNextSkeletonFp.isNotBlank() &&
                        pending.expectedNextSkeletonFp == finalSkeleton.skeletonFingerprint &&
                        (pending.expectedPackageName.isBlank() || pending.expectedPackageName == finalSurface.packageName))
                )
            if (completed && landedOnExpected) {
                runCatching { pathwayStore.recordActiveHitVerified(pending!!.pathwayId) }
            }
            sessionState.pendingL1 = null
        }
        return distiller.distillSession(
            sessionId = sessionState.sessionId,
            goal = sessionState.taskGoal,
            completed = completed,
            hadSecurityAlerts = hadSecurityAlerts || sessionState.hadAnySecurityAlert,
            observations = sessionState.observations.toList(),
        )
    }

    private fun isShadowAgreement(predicted: PathwayMatchResult.Matched, actual: ActionProposal): Boolean {
        if (predicted.edge.actionType != actual.actionKind) return false
        return when (actual.actionKind) {
            ActionKind.BACK, ActionKind.SWIPE -> true
            else -> {
                val predNodeId = predicted.matchedNode?.nodeId
                if (predNodeId != null && actual.nodeId != null) {
                    predNodeId == actual.nodeId
                } else {
                    val predBounds = predicted.matchedNode?.bounds
                    val ax = actual.xPx
                    val ay = actual.yPx
                    predBounds != null && ax != null && ay != null && predBounds.contains(ax, ay)
                }
            }
        }
    }

    private fun buildTerminalReplyProposal(
        surface: ObservedSurface,
        deadlineNanos: Long,
        brainTierTag: String,
    ): ActionProposal = ActionProposal(
        actionId = UUID.randomUUID().toString(),
        sessionId = "l2-orchestrator",
        captureId = surface.captureId,
        monotonicDeadlineNanos = deadlineNanos,
        actionKind = ActionKind.UNKNOWN,
        expectedSurfaceFingerprint = surface.surfaceFingerprint,
        metadata = mapOf(PathwayMatcher.META_BRAIN_TIER to brainTierTag),
    )

    private fun combineExactUsage(extra: TokenUsage?, primary: TokenUsage): TokenUsage {
        if (extra == null || !extra.isExactAndNonNegative() || !primary.isExactAndNonNegative()) {
            return primary
        }
        val prompt = runCatching {
            Math.addExact(extra.promptTokens ?: 0L, primary.promptTokens ?: 0L)
        }.getOrNull() ?: return primary
        val completion = runCatching {
            Math.addExact(extra.completionTokens ?: 0L, primary.completionTokens ?: 0L)
        }.getOrNull() ?: return primary
        return TokenUsage(promptTokens = prompt, completionTokens = completion)
    }

    companion object {
        const val TIER_FAST_PATHWAY = "FAST_PATHWAY"
        const val TIER_CLOUD_SLOW_BRAIN = "CLOUD_SLOW_BRAIN"
        const val MAX_CONSECUTIVE_L2_NON_CONVERGE = 2
        const val ESTIMATED_SAVED_TOKENS_PER_L1_STEP = 3_500L
        const val ESTIMATED_SAVED_TOKENS_PER_L2_STEP = 2_000L
    }
}
