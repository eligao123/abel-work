package org.mobileagent.v2.app.shopping

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.skill.GuiCapabilityDriver
import org.mobileagent.v2.app.skill.MemoryBlackboardDriver
import org.mobileagent.v2.app.skill.WorkstationSkillBridge
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.skill.FrozenSkillPromptSnapshot
import org.mobileagent.v2.kernel.skill.SkillMatchRequest
import org.mobileagent.v2.kernel.skill.SkillRunResult
import org.mobileagent.v2.kernel.skill.TraceIngestResult
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGateVerdict
import org.mobileagent.v2.spi.skill.SkillRiskTier
import org.mobileagent.v2.spi.skill.TraceStepRecord
import org.mobileagent.v2.spi.skill.UnifiedTraceEvent
import org.mobileagent.v2.spi.skill.UserIntervention

/** Hard per-platform step and detail-page bounds to prevent runaway loops or context bloat. */
data class PriceCompareBudgetConfig(
    val maxStepsPerPlatform: Int = DEFAULT_MAX_STEPS_PER_PLATFORM,
    val maxDetailPagesPerPlatform: Int = DEFAULT_MAX_DETAIL_PAGES_PER_PLATFORM,
    val haltSessionOnHumanBarrier: Boolean = false,
) {
    init {
        require(maxStepsPerPlatform >= 1) { "maxStepsPerPlatform must be >= 1" }
        require(maxDetailPagesPerPlatform >= 0) { "maxDetailPagesPerPlatform must be >= 0" }
    }

    companion object {
        const val DEFAULT_MAX_STEPS_PER_PLATFORM: Int = 6
        const val DEFAULT_MAX_DETAIL_PAGES_PER_PLATFORM: Int = 2
    }
}

/** Input request for a parallel non-preemptive multi-platform price-comparison run. */
data class PriceCompareRequest(
    val sessionId: String,
    val query: String,
    val platforms: List<PriceComparePlatformTarget>,
    val budget: PriceCompareBudgetConfig = PriceCompareBudgetConfig(),
    val userCorrection: UserIntervention? = null,
    val nowEpochMs: Long = 0L,
    val uninstalledPlatformIds: Set<String> = emptySet(),
)

/** Terminal outcome of [ParallelPriceCompareRunner.run]. */
enum class PriceCompareRunStatus {
    COMPLETED,
    YIELDED_FOR_HUMAN,
    HALTED_EMERGENCY_STOP,
    DEGRADED_GUI_UNAVAILABLE,
}

/** Recorded barrier/handoff event encountered on a specific platform. */
data class PlatformBarrierEvent(
    val platformId: String,
    val barrier: ShoppingBarrierKind,
    val verdict: ShoppingPolicyVerdict,
    val reasonCode: String,
    val detail: String,
)

/** End-to-end result emitted by [ParallelPriceCompareRunner.run]. */
data class PriceCompareRunResult(
    val status: PriceCompareRunStatus,
    val frozenPrefixSnapshot: FrozenSkillPromptSnapshot,
    val matchedSkillId: String?,
    val summary: PriceCompareSummary,
    val barrierEvents: List<PlatformBarrierEvent>,
    val sessionTainted: Boolean,
    val traceIngestResult: TraceIngestResult?,
    val seedResults: List<SkillSeedResult>,
)

/**
 * Parallel background price-comparison orchestrator integrating the `SkillSpec v1.1` kernel
 * (`WorkstationSkillBridge`, Tier 0 prefix freezing, zero-token skill matching, `SkillRiskGatePort`,
 * `GuiCapabilityDriver`, `SkillDistiller`), [PriceCompareBlackboard] burn-after-reading context
 * trimming, and [ShoppingPopupAndAntiBotPolicy] fail-closed barrier handoff.
 *
 * Non-preemptive & fail-closed: never disturbs Workstation state machines, never solves CAPTCHAs,
 * never submits orders/payments, and isolates Gate 1 tainted pages away from distillation.
 */
class ParallelPriceCompareRunner(
    private val skillBridge: WorkstationSkillBridge,
    private val guiDriver: GuiCapabilityDriver,
    val blackboard: PriceCompareBlackboard = PriceCompareBlackboard(),
    private val captureProvider: () -> Mode1Capture?,
    private val popupPolicy: ShoppingPopupAndAntiBotPolicy = ShoppingPopupAndAntiBotPolicy(),
    private val gate1: Gate1TaintScanner = Gate1TaintScanner(),
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val seedInitializer: (Long) -> List<SkillSeedResult> = { emptyList() },
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) {
    fun isGuiAvailable(): Boolean = guiDriver.isAvailable()

    /**
     * Executes the built-in L2 guided skeleton (`gui.cross_app_price_compare`) for a single platform
     * strictly through `SkillMatcherAndRunner` and the composite `SkillRiskGatePort`.
     */
    fun runBuiltInSkeletonForPlatform(
        platform: PriceComparePlatformTarget,
        query: String,
        timestampMs: Long = nowEpochMs(),
    ): SkillRunResult {
        seedInitializer(timestampMs)
        val runner = skillBridge.createSkillRunner()
        return runner.runSkeleton(
            skillId = DefaultPriceCompareSkillSeed.SKILL_ID,
            slotValues = mapOf(
                "platform_package" to platform.packageName,
                "query" to query,
                "platform_id" to platform.platformId,
            ),
            nowEpochMs = timestampMs,
        )
    }

    /**
     * Runs a bounded multi-platform price comparison session with burn-after-reading UI trimming,
     * 0-Token popup cleanup, fail-closed CAPTCHA/login/checkout handoff, Gate 1 taint isolation,
     * and post-run `SkillDistiller` trace ingestion.
     */
    fun run(request: PriceCompareRequest, canContinue: () -> Boolean = { true }): PriceCompareRunResult {
        fun checkAdmission() {
            if (!canContinue() || Thread.currentThread().isInterrupted) throw InterruptedException()
        }
        checkAdmission()
        val ts = request.nowEpochMs.takeIf { it > 0L } ?: nowEpochMs()
        val seedResults = seedInitializer(ts)
        val availableCaps = skillBridge.availableCapabilities()
        val frozenSnapshot = skillBridge.startSessionPrefix(
            availableCapabilities = availableCaps,
            timestampMs = ts,
        )
        blackboard.startSession(request.sessionId, request.query, request.platforms)
        for (platformId in request.uninstalledPlatformIds) {
            blackboard.markPlatformStatus(platformId, PlatformStatus.SKIPPED_NOT_INSTALLED, "未安装跳过")
        }
        val runner = skillBridge.createSkillRunner()
        val matched = runner.match(
            SkillMatchRequest(
                userIntent = "比价 ${request.query}",
                domainHint = SkillDomain.GUI,
                contextHints = setOf(DefaultPriceCompareSkillSeed.GRAPH_STYLE_HINT, "shopping"),
                availableCapabilities = availableCaps,
            ),
        )
        val matchedSkillId = matched.firstOrNull()?.spec?.skillId

        if (emergencyStopBus.isKilled()) {
            blackboard.burnEphemeralUiContext()
            return PriceCompareRunResult(
                status = PriceCompareRunStatus.HALTED_EMERGENCY_STOP,
                frozenPrefixSnapshot = frozenSnapshot,
                matchedSkillId = matchedSkillId,
                summary = blackboard.buildSummary(),
                barrierEvents = emptyList(),
                sessionTainted = false,
                traceIngestResult = null,
                seedResults = seedResults,
            )
        }

        if (GuiCapabilityDriver.CAP_COLLECT_QUOTE !in availableCaps) {
            blackboard.burnEphemeralUiContext()
            return PriceCompareRunResult(
                status = PriceCompareRunStatus.DEGRADED_GUI_UNAVAILABLE,
                frozenPrefixSnapshot = frozenSnapshot,
                matchedSkillId = matchedSkillId,
                summary = blackboard.buildSummary(),
                barrierEvents = emptyList(),
                sessionTainted = false,
                traceIngestResult = null,
                seedResults = seedResults,
            )
        }

        val compositeGate = skillBridge.runtimeRegistry.compositeRiskGate()
        val barrierEvents = mutableListOf<PlatformBarrierEvent>()
        val traceSteps = mutableListOf<TraceStepRecord>()
        var haltedByEmergencyStop = false
        var yieldedForHuman = false
        var sessionTainted = false
        var taintDetail: String? = null

        try {
            platformLoop@ for (platform in request.platforms) {
                if (platform.platformId in request.uninstalledPlatformIds) continue
                checkAdmission()
                if (emergencyStopBus.isKilled()) {
                    haltedByEmergencyStop = true
                    break@platformLoop
                }

                // Burn-after-reading: immediately discard previous platform's raw UI tree & long text.
                blackboard.switchToPlatform(platform.platformId)
                popupPolicy.resetStagnation()
                guiDriver.clearCachedCapture()

                val launchCall = CapabilityCall(
                    callId = "${request.sessionId}:${platform.platformId}:launch",
                    domain = SkillDomain.GUI,
                    capability = GuiCapabilityDriver.CAP_LAUNCH_APP,
                    arguments = mapOf("package_name" to platform.packageName),
                    declaredRisk = SkillRiskTier.L1_LOW,
                    skillId = matchedSkillId,
                    stepId = "launch_platform",
                )
                val launchGate = compositeGate.check(launchCall)
                when (launchGate.verdict) {
                    SkillGateVerdict.DENY -> {
                        if (launchGate.reasonCode == "HALTED_USER_KILL") {
                            haltedByEmergencyStop = true
                            break@platformLoop
                        }
                        blackboard.markPlatformStatus(platform.platformId, PlatformStatus.SKIPPED_NO_RESULT, launchGate.reasonCode)
                        continue@platformLoop
                    }
                    SkillGateVerdict.REQUIRE_L2_APPROVAL -> {
                        barrierEvents += PlatformBarrierEvent(
                            platformId = platform.platformId,
                            barrier = ShoppingBarrierKind.PAYMENT_OR_CHECKOUT,
                            verdict = ShoppingPolicyVerdict.YIELD_TO_USER,
                            reasonCode = launchGate.reasonCode,
                            detail = launchGate.detail,
                        )
                        blackboard.markPlatformStatus(platform.platformId, PlatformStatus.SKIPPED_NO_RESULT, launchGate.reasonCode)
                        if (request.budget.haltSessionOnHumanBarrier) {
                            yieldedForHuman = true
                            break@platformLoop
                        }
                        continue@platformLoop
                    }
                    SkillGateVerdict.ALLOW -> Unit
                }

                checkAdmission()
                val launchExec = guiDriver.execute(launchCall)
                traceSteps += TraceStepRecord(
                    domain = SkillDomain.GUI,
                    capability = GuiCapabilityDriver.CAP_LAUNCH_APP,
                    arguments = mapOf("package_name" to platform.packageName),
                    declaredRisk = SkillRiskTier.L1_LOW,
                    success = launchExec.success,
                )
                if (!launchExec.success) {
                    blackboard.markPlatformStatus(
                        platform.platformId,
                        PlatformStatus.SKIPPED_NO_RESULT,
                        launchExec.errorCode ?: "APP_LAUNCH_FAILED",
                    )
                    continue@platformLoop
                }

                var stepsUsed = 0
                var detailPagesVisited = 0
                var platformFinished = false

                while (stepsUsed < request.budget.maxStepsPerPlatform && !platformFinished) {
                    checkAdmission()
                    if (emergencyStopBus.isKilled()) {
                        haltedByEmergencyStop = true
                        break@platformLoop
                    }

                    val capture = runCatching { captureProvider() }.getOrNull()
                    if (capture == null) {
                        blackboard.markPlatformStatus(platform.platformId, PlatformStatus.SKIPPED_NO_RESULT, "NO_OBSERVED_SURFACE")
                        platformFinished = true
                        continue
                    }

                    val surface = capture.surface
                    val rawText = capture.rawTextBytes.toString(Charsets.UTF_8)
                    blackboard.attachEphemeralUiContext(
                        EphemeralPageContext(
                            platformId = platform.platformId,
                            captureId = surface.captureId,
                            surfaceFingerprint = surface.surfaceFingerprint,
                            rawUiNodes = surface.nodes,
                            rawPageText = rawText,
                            stepIndex = stepsUsed + 1,
                        ),
                    )

                    // 1. Mandatory Gate 1 taint scan BEFORE any decision or extraction.
                    val taintDecision = gate1.scan(surface, capture.rawTextBytes)
                    if (taintDecision.terminalReason != null) {
                        val detail = taintDecision.blockDetail ?: taintDecision.terminalReason!!.name
                        sessionTainted = true
                        taintDetail = detail
                        blackboard.recordQuote(
                            QuoteCandidate(
                                platformId = platform.platformId,
                                platformName = platform.platformName,
                                shopOrChannel = platform.defaultChannel,
                                titleSummary = "TAINTED_ISOLATED",
                                priceYuan = 0.0,
                                displayPrice = "",
                                specNormalization = SpecPriceNormalizer.normalize("", 0.0),
                                pageStage = detectPageStage(surface),
                                tainted = true,
                                taintDetail = detail,
                                capturedAtEpochMs = ts,
                            ),
                        )
                        blackboard.markPlatformStatus(platform.platformId, PlatformStatus.TAINTED_ISOLATED, detail)
                        platformFinished = true
                        continue
                    }

                    // 2. Deterministic 0-Token popup & anti-bot / payment policy.
                    val screenDecision = popupPolicy.evaluate(surface)
                    when (screenDecision.verdict) {
                        ShoppingPolicyVerdict.BLOCK_PAYMENT -> {
                            barrierEvents += PlatformBarrierEvent(
                                platformId = platform.platformId,
                                barrier = screenDecision.barrier,
                                verdict = screenDecision.verdict,
                                reasonCode = screenDecision.reasonCode,
                                detail = screenDecision.detail,
                            )
                            blackboard.markPlatformStatus(
                                platform.platformId,
                                screenDecision.recommendedPlatformStatus ?: PlatformStatus.SKIPPED_NO_RESULT,
                                screenDecision.reasonCode,
                            )
                            if (request.budget.haltSessionOnHumanBarrier) {
                                yieldedForHuman = true
                                break@platformLoop
                            }
                            platformFinished = true
                            continue
                        }
                        ShoppingPolicyVerdict.YIELD_TO_USER -> {
                            barrierEvents += PlatformBarrierEvent(
                                platformId = platform.platformId,
                                barrier = screenDecision.barrier,
                                verdict = screenDecision.verdict,
                                reasonCode = screenDecision.reasonCode,
                                detail = screenDecision.detail,
                            )
                            blackboard.markPlatformStatus(
                                platform.platformId,
                                screenDecision.recommendedPlatformStatus ?: PlatformStatus.SKIPPED_CAPTCHA,
                                screenDecision.reasonCode,
                            )
                            if (request.budget.haltSessionOnHumanBarrier) {
                                yieldedForHuman = true
                                break@platformLoop
                            }
                            platformFinished = true
                            continue
                        }
                        ShoppingPolicyVerdict.SKIP_PLATFORM -> {
                            barrierEvents += PlatformBarrierEvent(
                                platformId = platform.platformId,
                                barrier = screenDecision.barrier,
                                verdict = screenDecision.verdict,
                                reasonCode = screenDecision.reasonCode,
                                detail = screenDecision.detail,
                            )
                            blackboard.markPlatformStatus(
                                platform.platformId,
                                screenDecision.recommendedPlatformStatus ?: PlatformStatus.SKIPPED_LOGIN_WALL,
                                screenDecision.reasonCode,
                            )
                            platformFinished = true
                            continue
                        }
                        ShoppingPolicyVerdict.DISMISS_POPUP_ZERO_TOKEN -> {
                            stepsUsed = blackboard.incrementPlatformStep(platform.platformId)
                            val dismissArgs = buildMap {
                                screenDecision.dismissNodeId?.let { put("node_id", it) }
                            }
                            val dismissCall = CapabilityCall(
                                callId = "${request.sessionId}:${platform.platformId}:popup:$stepsUsed",
                                domain = SkillDomain.GUI,
                                capability = GuiCapabilityDriver.CAP_DISMISS_POPUP,
                                arguments = dismissArgs,
                                declaredRisk = SkillRiskTier.L1_LOW,
                                skillId = matchedSkillId,
                                stepId = "dismiss_benign_popup",
                            )
                            // Seed driver's gate surface directly from current capture so no double capture occurs.
                            val dismissGate = compositeGate.check(dismissCall)
                            if (dismissGate.verdict == SkillGateVerdict.ALLOW) {
                                checkAdmission()
                                val exec = guiDriver.execute(dismissCall)
                                traceSteps += TraceStepRecord(
                                    domain = SkillDomain.GUI,
                                    capability = GuiCapabilityDriver.CAP_DISMISS_POPUP,
                                    arguments = dismissArgs,
                                    declaredRisk = SkillRiskTier.L1_LOW,
                                    success = exec.success,
                                )
                                if (!exec.success) {
                                    blackboard.markPlatformStatus(
                                        platform.platformId,
                                        PlatformStatus.SKIPPED_NO_RESULT,
                                        exec.errorCode ?: "POPUP_DISMISS_FAILED",
                                    )
                                    platformFinished = true
                                }
                            } else {
                                barrierEvents += PlatformBarrierEvent(
                                    platformId = platform.platformId,
                                    barrier = ShoppingBarrierKind.BENIGN_POPUP,
                                    verdict = ShoppingPolicyVerdict.YIELD_TO_USER,
                                    reasonCode = dismissGate.reasonCode,
                                    detail = dismissGate.detail,
                                )
                                blackboard.markPlatformStatus(
                                    platform.platformId,
                                    PlatformStatus.SKIPPED_NO_RESULT,
                                    dismissGate.reasonCode,
                                )
                                platformFinished = true
                            }
                            continue
                        }
                        ShoppingPolicyVerdict.PROCEED -> {
                            val stage = detectPageStage(surface)
                            val isDetail = stage == QuotePageStage.DETAIL_PAGE
                            if (isDetail && detailPagesVisited >= request.budget.maxDetailPagesPerPlatform) {
                                blackboard.markPlatformStatus(
                                    platform.platformId,
                                    PlatformStatus.STEP_BUDGET_EXHAUSTED,
                                    "DETAIL_PAGE_BUDGET_EXHAUSTED",
                                )
                                platformFinished = true
                                continue
                            }
                            stepsUsed = blackboard.incrementPlatformStep(platform.platformId, isDetailPage = isDetail)
                            if (isDetail) detailPagesVisited += 1

                            val quoteCall = CapabilityCall(
                                callId = "${request.sessionId}:${platform.platformId}:quote:$stepsUsed",
                                domain = SkillDomain.GUI,
                                capability = GuiCapabilityDriver.CAP_COLLECT_QUOTE,
                                arguments = mapOf("item_hint" to request.query),
                                declaredRisk = SkillRiskTier.L0_READ_ONLY,
                                skillId = matchedSkillId,
                                stepId = "collect_platform_quote",
                            )
                            val quoteGate = compositeGate.check(quoteCall)
                            if (quoteGate.verdict != SkillGateVerdict.ALLOW) {
                                blackboard.markPlatformStatus(
                                    platform.platformId,
                                    PlatformStatus.SKIPPED_NO_RESULT,
                                    quoteGate.reasonCode,
                                )
                                platformFinished = true
                                continue
                            }

                            checkAdmission()
                            val quoteExec = guiDriver.execute(quoteCall)
                            if (quoteExec.metadata["tainted"] == "true" || guiDriver.wasTainted()) {
                                val detail = quoteExec.metadata["taint_detail"]
                                    ?: guiDriver.lastTaintDetail()
                                    ?: "BLOCKED_PROMPT_INJECTION"
                                sessionTainted = true
                                taintDetail = detail
                                blackboard.recordQuote(
                                    QuoteCandidate(
                                        platformId = platform.platformId,
                                        platformName = platform.platformName,
                                        shopOrChannel = platform.defaultChannel,
                                        titleSummary = "TAINTED_ISOLATED",
                                        priceYuan = 0.0,
                                        displayPrice = "",
                                        specNormalization = SpecPriceNormalizer.normalize("", 0.0),
                                        pageStage = stage,
                                        tainted = true,
                                        taintDetail = detail,
                                        capturedAtEpochMs = ts,
                                    ),
                                )
                                blackboard.markPlatformStatus(platform.platformId, PlatformStatus.TAINTED_ISOLATED, detail)
                                platformFinished = true
                                continue
                            }

                            val extracted = if (quoteExec.success) {
                                extractQuoteCandidates(
                                    platform = platform,
                                    query = request.query,
                                    surface = surface,
                                    stage = stage,
                                    timestampMs = ts,
                                )
                            } else {
                                emptyList()
                            }
                            traceSteps += TraceStepRecord(
                                domain = SkillDomain.GUI,
                                capability = GuiCapabilityDriver.CAP_COLLECT_QUOTE,
                                arguments = mapOf("item_hint" to request.query),
                                declaredRisk = SkillRiskTier.L0_READ_ONLY,
                                success = extracted.isNotEmpty(),
                            )
                            if (extracted.isNotEmpty()) {
                                extracted.forEach { candidate ->
                                    blackboard.recordQuote(candidate, memoryDriver = skillBridge.memoryDriver)
                                }
                                traceSteps += TraceStepRecord(
                                    domain = SkillDomain.GENERAL,
                                    capability = MemoryBlackboardDriver.CAP_WRITE,
                                    arguments = mapOf("key" to "price_compare.${platform.platformId}.1"),
                                    declaredRisk = SkillRiskTier.L1_LOW,
                                    success = true,
                                )
                                blackboard.markPlatformStatus(
                                    platform.platformId,
                                    PlatformStatus.COLLECTED,
                                    "已采集 ${extracted.size} 条报价",
                                )
                                platformFinished = true
                            } else if (stepsUsed >= request.budget.maxStepsPerPlatform) {
                                blackboard.markPlatformStatus(
                                    platform.platformId,
                                    PlatformStatus.STEP_BUDGET_EXHAUSTED,
                                    "STEP_BUDGET_EXHAUSTED",
                                )
                                platformFinished = true
                            }
                        }
                    }
                }

                if (!platformFinished && !haltedByEmergencyStop) {
                    val snap = blackboard.platformSnapshot(platform.platformId)
                    if (snap?.status == PlatformStatus.PENDING) {
                        blackboard.markPlatformStatus(
                            platform.platformId,
                            PlatformStatus.STEP_BUDGET_EXHAUSTED,
                            "STEP_BUDGET_EXHAUSTED",
                        )
                    }
                }
                // Always burn platform ephemeral context before advancing.
                blackboard.burnEphemeralUiContext()
            }
        } finally {
            blackboard.burnEphemeralUiContext()
            guiDriver.clearCachedCapture()
        }

        val effectiveTainted = sessionTainted || blackboard.isSessionTainted() || guiDriver.wasTainted()
        val summary = blackboard.buildSummary()

        val finalStatus = when {
            haltedByEmergencyStop -> PriceCompareRunStatus.HALTED_EMERGENCY_STOP
            yieldedForHuman -> PriceCompareRunStatus.YIELDED_FOR_HUMAN
            summary.rankedCleanQuotes.isEmpty() && barrierEvents.any {
                it.verdict == ShoppingPolicyVerdict.YIELD_TO_USER || it.verdict == ShoppingPolicyVerdict.BLOCK_PAYMENT
            } -> PriceCompareRunStatus.YIELDED_FOR_HUMAN
            else -> PriceCompareRunStatus.COMPLETED
        }

        val traceIngest = if (haltedByEmergencyStop) {
            null
        } else {
            val trace = UnifiedTraceEvent(
                traceId = "price_compare_${request.sessionId}",
                sessionId = request.sessionId,
                domain = SkillDomain.GUI,
                intentCluster = "cross_app_price_compare",
                intentSummary = "跨平台比价：${request.query}",
                keywords = listOf("比价", "报价", "shopping"),
                steps = traceSteps,
                succeeded = summary.rankedCleanQuotes.isNotEmpty() && !effectiveTainted,
                tainted = effectiveTainted,
                taintDetail = taintDetail ?: guiDriver.lastTaintDetail(),
                userIntervention = request.userCorrection,
                timestampEpochMs = ts,
            )
            skillBridge.recordCompletedRun(trace).first
        }

        return PriceCompareRunResult(
            status = finalStatus,
            frozenPrefixSnapshot = frozenSnapshot,
            matchedSkillId = matchedSkillId,
            summary = summary,
            barrierEvents = barrierEvents,
            sessionTainted = effectiveTainted,
            traceIngestResult = traceIngest,
            seedResults = seedResults,
        )
    }

    private fun detectPageStage(surface: ObservedSurface): QuotePageStage {
        val allText = surface.nodes.joinToString(" ") {
            listOfNotNull(it.text, it.contentDescription).joinToString(" ")
        }
        return when {
            COUPON_STAGE_MARKERS.any { allText.contains(it, ignoreCase = true) } -> QuotePageStage.COUPON_PREVIEW
            DETAIL_STAGE_MARKERS.any { allText.contains(it, ignoreCase = true) } -> QuotePageStage.DETAIL_PAGE
            allText.isNotBlank() -> QuotePageStage.SEARCH_LIST
            else -> QuotePageStage.UNKNOWN
        }
    }

    private fun extractQuoteCandidates(
        platform: PriceComparePlatformTarget,
        query: String,
        surface: ObservedSurface,
        stage: QuotePageStage,
        timestampMs: Long,
    ): List<QuoteCandidate> {
        val visibleTexts = surface.nodes
            .filterNot { it.sensitive }
            .mapNotNull { node ->
                listOfNotNull(
                    node.text?.trim()?.takeIf { it.isNotEmpty() },
                    node.contentDescription?.trim()?.takeIf { it.isNotEmpty() && it != node.text?.trim() },
                ).joinToString(" ").takeIf { it.isNotEmpty() }
            }
        if (visibleTexts.isEmpty()) return emptyList()

        val priceEntries = visibleTexts.mapNotNull { text ->
            val match = PRICE_EXTRACT_REGEX.find(text) ?: return@mapNotNull null
            val numeric = (match.groupValues[1].ifEmpty { match.groupValues[2] })
                .replace(",", "")
                .toDoubleOrNull() ?: return@mapNotNull null
            if (numeric <= 0.0) return@mapNotNull null
            Triple(text, numeric, match.value.trim())
        }
        if (priceEntries.isEmpty()) return emptyList()

        val shopLine = visibleTexts.firstOrNull { line ->
            SHOP_CHANNEL_MARKERS.any { line.contains(it) }
        } ?: platform.defaultChannel

        val titleLine = visibleTexts.firstOrNull { line ->
            !PRICE_ONLY_REGEX.matches(line) &&
                !SHOP_CHANNEL_MARKERS.any { line == it } &&
                (line.contains(query, ignoreCase = true) || line.length >= 4)
        } ?: query

        val combinedSpecSource = visibleTexts.joinToString(" ")
        val (_, priceYuan, displayPriceRaw) = priceEntries.first()
        val displayPrice = if (displayPriceRaw.startsWith("¥") || displayPriceRaw.startsWith("￥")) {
            displayPriceRaw.replace('￥', '¥')
        } else {
            String.format(java.util.Locale.ROOT, "¥%.2f", priceYuan)
        }
        val spec = SpecPriceNormalizer.normalize(combinedSpecSource, priceYuan)

        return listOf(
            QuoteCandidate(
                platformId = platform.platformId,
                platformName = platform.platformName,
                shopOrChannel = shopLine,
                titleSummary = titleLine,
                priceYuan = priceYuan,
                displayPrice = displayPrice,
                specNormalization = spec,
                pageStage = stage,
                tainted = false,
                capturedAtEpochMs = timestampMs,
            ),
        )
    }

    companion object {
        private val PRICE_EXTRACT_REGEX = Regex("(?:[¥￥]\\s*(\\d+(?:,\\d{3})*(?:\\.\\d{1,2})?)|(\\d+(?:\\.\\d{1,2})?)\\s*元)")
        private val PRICE_ONLY_REGEX = Regex("^(?:到手价|券后价|现价|售价)?\\s*[¥￥]?\\s*\\d+(?:\\.\\d{1,2})?\\s*元?$")
        private val COUPON_STAGE_MARKERS = listOf("券后价", "到手价", "满减", "领券")
        private val DETAIL_STAGE_MARKERS = listOf("加入购物车", "商品详情", "已选规格", "规格参数")
        private val SHOP_CHANNEL_MARKERS = listOf("自营", "旗舰店", "专营店", "官方店", "超市", "百亿补贴")
    }
}
