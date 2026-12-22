package org.mobileagent.v2.app.fastbrain

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.TaskRunResult

/** Structured slow-brain handoff payload prepared by [Mode1FastBrainFirstHopCoordinator]. */
data class SlowBrainHandoffRequest(
    val originalGoal: String,
    val effectiveGoal: String,
    val fastBrainCapabilitySummary: String,
    val preLaunchedPackage: String? = null,
    val preLaunchedAppName: String? = null,
    val preExecutedAction: FastBrainAction? = null,
    val handoffReasonCode: String? = null,
    val handoffMessage: String? = null,
    val appReadyConfirmed: Boolean = true,
    val deviceEnvironmentSummary: String? = null,
    val chatSessionId: String? = null,
    val readOnlyL1: Boolean = false,
)

/**
 * First-hop evaluation plan separating 0-Token completion / hard block from slow-brain handoff
 * so UI layers can run first-hop asynchronously without requiring cloud API keys for 0-Token actions.
 */
sealed class FirstHopPlan {
    abstract val routeResult: FastBrainRouteResult
    abstract val tier0SummaryLine: String
    abstract val timelineBanner: String

    /** 0-Token local execution succeeded; zero cloud calls and zero token charge. */
    data class CompletedZeroToken(
        override val routeResult: FastBrainRouteResult,
        override val tier0SummaryLine: String,
        val summary: String,
    ) : FirstHopPlan() {
        override val timelineBanner: String = "[快脑 0-Token] $summary"
    }

    /** Hard stop on L2 approval required or fail-closed denial; NEVER falls back to slow brain. */
    data class BlockedHardStop(
        override val routeResult: FastBrainRouteResult,
        override val tier0SummaryLine: String,
        val requiresL2Approval: Boolean,
        val reasonCode: String,
        val blockMessage: String,
    ) : FirstHopPlan() {
        override val timelineBanner: String = if (requiresL2Approval) {
            "[快脑拦截 · 需 L2 审批] $blockMessage ($reasonCode)"
        } else {
            "[快脑拦截 · 已拒止] $blockMessage ($reasonCode)"
        }
    }

    /** Safe handoff or direct routing to slow brain carrying frozen single-line Tier 0 summary. */
    data class ProceedToSlowBrain(
        override val routeResult: FastBrainRouteResult,
        override val tier0SummaryLine: String,
        val handoffRequest: SlowBrainHandoffRequest,
        val wasFastBrainHandoff: Boolean,
    ) : FirstHopPlan() {
        override val timelineBanner: String = if (wasFastBrainHandoff) {
            "[快脑起手 → 慢脑接管] ${routeResult.message}"
        } else {
            "未命中快脑原语，交由云端慢脑规划"
        }
    }
}

/** Terminal outcome returned by [Mode1FastBrainFirstHopCoordinator.dispatch]. */
sealed class FirstHopDispatchOutcome {
    abstract val routeResult: FastBrainRouteResult
    abstract val tier0SummaryLine: String
    abstract val slowBrainInvoked: Boolean
    abstract val timelineBanner: String

    data class CompletedZeroToken(
        override val routeResult: FastBrainRouteResult,
        override val tier0SummaryLine: String,
        val summary: String,
    ) : FirstHopDispatchOutcome() {
        override val slowBrainInvoked: Boolean = false
        override val timelineBanner: String = "[快脑 0-Token] $summary"
    }

    data class BlockedHardStop(
        override val routeResult: FastBrainRouteResult,
        override val tier0SummaryLine: String,
        val requiresL2Approval: Boolean,
        val reasonCode: String,
        val blockMessage: String,
    ) : FirstHopDispatchOutcome() {
        override val slowBrainInvoked: Boolean = false
        override val timelineBanner: String = if (requiresL2Approval) {
            "[快脑拦截 · 需 L2 审批] $blockMessage ($reasonCode)"
        } else {
            "[快脑拦截 · 已拒止] $blockMessage ($reasonCode)"
        }
    }

    data class HandedOffToSlowBrain(
        override val routeResult: FastBrainRouteResult,
        override val tier0SummaryLine: String,
        val handoffRequest: SlowBrainHandoffRequest,
        val slowBrainResult: TaskRunResult,
    ) : FirstHopDispatchOutcome() {
        override val slowBrainInvoked: Boolean = true
        override val timelineBanner: String = "[快脑起手 → 慢脑接管] ${routeResult.message}"
    }

    data class RoutedDirectToSlowBrain(
        override val routeResult: FastBrainRouteResult,
        override val tier0SummaryLine: String,
        val handoffRequest: SlowBrainHandoffRequest,
        val slowBrainResult: TaskRunResult,
    ) : FirstHopDispatchOutcome() {
        override val slowBrainInvoked: Boolean = true
        override val timelineBanner: String = "未命中快脑原语，交由云端慢脑规划"
    }
}

/**
 * Unified first-hop coordinator for Mode 1 chat device control.
 *
 * Strictly dispatches all 5 [FastBrainRouteOutcome] states:
 * 1. `EXECUTED`: completes immediately at 0-Token cost with zero cloud slow-brain calls.
 * 2. `REQUIRE_L2_APPROVAL`: hard-stops immediately with zero fallback to slow brain.
 * 3. `DENIED`: hard-stops immediately with zero fallback to slow brain.
 * 4. `HANDOFF_TO_SLOW_BRAIN`: awaits optional app readiness for fast-launched apps, then forwards
 *    the clean `residualSlowBrainGoal` + frozen single-line Tier 0 capability summary to slow brain.
 * 5. `NOT_MATCHED`: forwards original goal + frozen single-line Tier 0 capability summary to slow brain.
 */
class Mode1FastBrainFirstHopCoordinator(
    private val router: FastBrainPrimitiveRouter,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val awaitAppReady: ((packageName: String) -> Boolean)? = null,
    private val onPreSlowBrainEvent: (String) -> Unit = {},
    private val onLocalRecord: (FirstHopPlan) -> Unit = {},
) {
    /**
     * Runs the first-hop FastBrain router and builds a deterministic [FirstHopPlan].
     * Never invokes the cloud slow brain directly.
     */
    fun evaluateFirstHop(
        goal: String,
        context: FastBrainRouteContext = FastBrainRouteContext(),
    ): FirstHopPlan {
        val cleanGoal = goal.trim()
        val frozenTier0Summary = sanitizeSingleLineSummary(router.buildTier0SummaryLine())

        if (emergencyStopBus.isKilled()) {
            val halted = FastBrainRouteResult(
                outcome = FastBrainRouteOutcome.DENIED,
                action = null,
                riskLevel = FastBrainRiskLevel.L2,
                usedTier = CapabilityTier.UNAVAILABLE,
                reasonCode = "HALTED_USER_KILL",
                message = "急停已激活，快脑第一跳硬停并禁止交棒慢脑",
            )
            val blocked = FirstHopPlan.BlockedHardStop(
                routeResult = halted,
                tier0SummaryLine = frozenTier0Summary,
                requiresL2Approval = false,
                reasonCode = halted.reasonCode,
                blockMessage = halted.message,
            )
            onLocalRecord(blocked)
            return blocked
        }

        val localRoute = router.routeAndExecute(cleanGoal, context)
        val route = if (localRoute.outcome == FastBrainRouteOutcome.NOT_MATCHED &&
            PurchasePreparation.matches(cleanGoal) &&
            router.checkHandoffSafety(cleanGoal, context, modelGenerated = true) == null
        ) {
            localRoute.copy(
                riskLevel = FastBrainRiskLevel.L1,
                reasonCode = PurchasePreparation.reasonCode,
                message = "可先准备订单，最终提交或扣款由 Gate 2 审查。",
            )
        } else localRoute
        return when (route.outcome) {
            FastBrainRouteOutcome.EXECUTED -> {
                val done = FirstHopPlan.CompletedZeroToken(
                    routeResult = route,
                    tier0SummaryLine = frozenTier0Summary,
                    summary = route.message,
                )
                onLocalRecord(done)
                done
            }
            FastBrainRouteOutcome.REQUIRE_L2_APPROVAL -> {
                val blocked = FirstHopPlan.BlockedHardStop(
                    routeResult = route,
                    tier0SummaryLine = frozenTier0Summary,
                    requiresL2Approval = true,
                    reasonCode = route.reasonCode,
                    blockMessage = route.message,
                )
                onLocalRecord(blocked)
                blocked
            }
            FastBrainRouteOutcome.DENIED -> {
                val blocked = FirstHopPlan.BlockedHardStop(
                    routeResult = route,
                    tier0SummaryLine = frozenTier0Summary,
                    requiresL2Approval = false,
                    reasonCode = route.reasonCode,
                    blockMessage = route.message,
                )
                onLocalRecord(blocked)
                blocked
            }
            FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN -> {
                val preLaunchedPkg = extractLaunchedPackage(route)
                val preLaunchedAppName = extractLaunchedAppName(route)
                val residualGoal = extractCleanResidualGoal(
                    route = route,
                    launchedAppName = preLaunchedAppName,
                    fallbackGoal = cleanGoal,
                )
                val readyWaiter = awaitAppReady
                val appReady = if (preLaunchedPkg != null && readyWaiter != null) {
                    runCatching { readyWaiter(preLaunchedPkg) }.getOrDefault(false)
                } else {
                    true
                }
                FirstHopPlan.ProceedToSlowBrain(
                    routeResult = route,
                    tier0SummaryLine = frozenTier0Summary,
                    handoffRequest = SlowBrainHandoffRequest(
                        originalGoal = cleanGoal,
                        effectiveGoal = residualGoal,
                        fastBrainCapabilitySummary = frozenTier0Summary,
                        preLaunchedPackage = preLaunchedPkg,
                        preLaunchedAppName = preLaunchedAppName,
                        preExecutedAction = route.action,
                        handoffReasonCode = route.reasonCode,
                        handoffMessage = route.message,
                        appReadyConfirmed = appReady,
                    ),
                    wasFastBrainHandoff = true,
                )
            }
            FastBrainRouteOutcome.NOT_MATCHED -> FirstHopPlan.ProceedToSlowBrain(
                routeResult = route,
                tier0SummaryLine = frozenTier0Summary,
                handoffRequest = SlowBrainHandoffRequest(
                    originalGoal = cleanGoal,
                    effectiveGoal = cleanGoal,
                    fastBrainCapabilitySummary = frozenTier0Summary,
                    handoffReasonCode = route.reasonCode,
                    handoffMessage = route.message,
                ),
                wasFastBrainHandoff = false,
            )
        }
    }

    internal fun matchesAppLaunch(goal: String, context: FastBrainRouteContext): Boolean =
        router.matchesAppLaunch(goal, context)

    internal fun checkHandoffSafety(
        goal: String,
        context: FastBrainRouteContext,
        modelGenerated: Boolean,
    ): FirstHopPlan.BlockedHardStop? {
        val blocked = router.checkHandoffSafety(goal, context, modelGenerated) ?: return null
        return FirstHopPlan.BlockedHardStop(
            routeResult = blocked,
            tier0SummaryLine = "",
            requiresL2Approval = blocked.outcome == FastBrainRouteOutcome.REQUIRE_L2_APPROVAL,
            reasonCode = blocked.reasonCode,
            blockMessage = blocked.message,
        ).also(onLocalRecord)
    }

    /**
     * End-to-end synchronous dispatch executing FastBrain first-hop and invoking [slowBrainRunner]
     * ONLY on `HANDOFF_TO_SLOW_BRAIN` or `NOT_MATCHED` (never on `EXECUTED`, `REQUIRE_L2_APPROVAL`, or `DENIED`).
     */
    fun dispatch(
        goal: String,
        context: FastBrainRouteContext = FastBrainRouteContext(),
        slowBrainRunner: (SlowBrainHandoffRequest) -> TaskRunResult,
    ): FirstHopDispatchOutcome = when (val plan = evaluateFirstHop(goal, context)) {
        is FirstHopPlan.CompletedZeroToken -> FirstHopDispatchOutcome.CompletedZeroToken(
            routeResult = plan.routeResult,
            tier0SummaryLine = plan.tier0SummaryLine,
            summary = plan.summary,
        )
        is FirstHopPlan.BlockedHardStop -> FirstHopDispatchOutcome.BlockedHardStop(
            routeResult = plan.routeResult,
            tier0SummaryLine = plan.tier0SummaryLine,
            requiresL2Approval = plan.requiresL2Approval,
            reasonCode = plan.reasonCode,
            blockMessage = plan.blockMessage,
        )
        is FirstHopPlan.ProceedToSlowBrain -> {
            if (plan.wasFastBrainHandoff) {
                onPreSlowBrainEvent(plan.timelineBanner)
                val slowResult = slowBrainRunner(plan.handoffRequest)
                FirstHopDispatchOutcome.HandedOffToSlowBrain(
                    routeResult = plan.routeResult,
                    tier0SummaryLine = plan.tier0SummaryLine,
                    handoffRequest = plan.handoffRequest,
                    slowBrainResult = slowResult,
                )
            } else {
                val slowResult = slowBrainRunner(plan.handoffRequest)
                FirstHopDispatchOutcome.RoutedDirectToSlowBrain(
                    routeResult = plan.routeResult,
                    tier0SummaryLine = plan.tier0SummaryLine,
                    handoffRequest = plan.handoffRequest,
                    slowBrainResult = slowResult,
                )
            }
        }
    }

    companion object {
        private val NEWLINE_COLLAPSE = Regex("[\\r\\n]+")
        private const val MAX_TIER0_SUMMARY_CHARS = 200

        fun sanitizeSingleLineSummary(raw: String): String =
            raw.replace(NEWLINE_COLLAPSE, " ")
                .trim()
                .take(MAX_TIER0_SUMMARY_CHARS)
                .ifEmpty { "本机快脑已就绪" }

        private fun extractLaunchedPackage(route: FastBrainRouteResult): String? {
            if (route.action?.kind != FastBrainActionKind.OPEN_APP) return null
            return route.metadata["package_name"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: route.action.arguments["packageName"]?.trim()?.takeIf { it.isNotEmpty() }
        }

        private fun extractLaunchedAppName(route: FastBrainRouteResult): String? {
            if (route.action?.kind != FastBrainActionKind.OPEN_APP) return null
            return route.action.arguments["appName"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: route.metadata["app_name"]?.trim()?.takeIf { it.isNotEmpty() }
        }

        internal fun extractCleanResidualGoal(
            route: FastBrainRouteResult,
            launchedAppName: String?,
            fallbackGoal: String,
        ): String {
            val explicit = route.metadata["residual_goal"]?.trim()?.takeIf { it.isNotEmpty() }
            if (explicit != null) return explicit
            val rawRemaining = route.remainingGoal?.trim()?.takeIf { it.isNotEmpty() } ?: return fallbackGoal
            if (route.action?.kind == FastBrainActionKind.OPEN_APP && !launchedAppName.isNullOrBlank()) {
                val wrappedPrefix = "在${launchedAppName}中"
                if (rawRemaining.startsWith(wrappedPrefix) && rawRemaining.length > wrappedPrefix.length) {
                    return rawRemaining.removePrefix(wrappedPrefix).trim()
                }
            }
            return rawRemaining
        }
    }
}
