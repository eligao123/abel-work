package org.mobileagent.v2.kernel

import java.util.concurrent.atomic.AtomicInteger
import org.mobileagent.v2.spi.RiskLevel

/** Execution authority envelope. Only initialization or one-way downgrade to APPROVAL_MODE is permitted. */
enum class ExecutionPolicyMode {
    APPROVAL_MODE,
    BOUNDED_AUTO_MODE,
}

enum class ModeDowngradeReason {
    SURFACE_CHANGED,
    REPLAY_DENIED,
    STAGNATION_R1,
    STAGNATION_R2,
    STAGNATION_R3,
    OPERATOR_DOWNGRADE,
}

data class ModeTransitionResult(
    val mode: ExecutionPolicyMode,
    val downgraded: Boolean,
    val reason: ModeDowngradeReason? = null,
)

/** Layered single-task token budget pools with a 75% soft-warning threshold. */
enum class TokenBudgetTier(val limit: Long) {
    TIER_LIGHT(12_000L),
    TIER_STANDARD(24_000L),
    TIER_HEAVY(40_000L),
}

enum class ReasoningTier(val wireValue: String) {
    MINIMAL("minimal"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
}

enum class ReasoningRouteContext {
    DIRECT_UNIQUE_MATCH,
    STANDARD_NAVIGATION,
    RECOVERY_OR_RETRY,
    HIGH_RISK_AUDIT,
}

data class BudgetPolicyStatus(
    val tier: TokenBudgetTier,
    val effectiveLimitTokens: Long,
    val usedTokens: Long,
    val softWarningActive: Boolean,
    val highReasoningBlocked: Boolean,
    val maxAllowedEffort: ReasoningTier,
)

data class ReasoningRouteDecision(
    val tier: ReasoningTier,
    val context: ReasoningRouteContext,
    val cappedByBudgetWarning: Boolean = false,
    val cappedByHighUseLimit: Boolean = false,
)

class TieredBudgetPolicy(
    val tier: TokenBudgetTier = TokenBudgetTier.TIER_STANDARD,
    val effectiveTaskLimitTokens: Long = tier.limit,
) {
    init {
        require(effectiveTaskLimitTokens > 0L) { "effectiveTaskLimitTokens must be positive" }
    }

    fun isSoftWarningActive(usedTokens: Long): Boolean {
        if (usedTokens <= 0L) return false
        // Overflow-free 75% ceiling threshold for all positive Long values.
        val threshold = effectiveTaskLimitTokens - effectiveTaskLimitTokens / 4L
        return usedTokens >= threshold
    }

    fun evaluate(usedTokens: Long): BudgetPolicyStatus {
        val safeUsed = usedTokens.coerceAtLeast(0L)
        val softWarning = isSoftWarningActive(safeUsed)
        return BudgetPolicyStatus(
            tier = tier,
            effectiveLimitTokens = effectiveTaskLimitTokens,
            usedTokens = safeUsed,
            softWarningActive = softWarning,
            highReasoningBlocked = softWarning,
            maxAllowedEffort = if (softWarning) ReasoningTier.LOW else ReasoningTier.HIGH,
        )
    }

    companion object {
        const val SOFT_WARNING_PERCENT = 75L
        const val SOFT_WARNING_DENOMINATOR = 100L
    }
}

class ReasoningEffortPolicy(
    private val maxHighUsesPerTask: Int = DEFAULT_MAX_HIGH_USES,
) {
    init {
        require(maxHighUsesPerTask in 0..DEFAULT_MAX_HIGH_USES) {
            "maxHighUsesPerTask must be in 0..$DEFAULT_MAX_HIGH_USES"
        }
    }

    private val highUses = AtomicInteger(0)

    val highUsesConsumed: Int
        get() = highUses.get()

    fun route(
        context: ReasoningRouteContext,
        budgetStatus: BudgetPolicyStatus,
        explicitOverride: ReasoningTier? = null,
    ): ReasoningRouteDecision {
        val desired = explicitOverride ?: when (context) {
            ReasoningRouteContext.DIRECT_UNIQUE_MATCH -> ReasoningTier.MINIMAL
            ReasoningRouteContext.STANDARD_NAVIGATION -> ReasoningTier.LOW
            ReasoningRouteContext.RECOVERY_OR_RETRY -> ReasoningTier.MEDIUM
            ReasoningRouteContext.HIGH_RISK_AUDIT -> ReasoningTier.HIGH
        }
        if (budgetStatus.softWarningActive) {
            val capped = desired == ReasoningTier.HIGH || desired == ReasoningTier.MEDIUM
            val resolved = if (desired == ReasoningTier.MINIMAL) ReasoningTier.MINIMAL else ReasoningTier.LOW
            return ReasoningRouteDecision(
                tier = resolved,
                context = context,
                cappedByBudgetWarning = capped,
            )
        }
        if (desired == ReasoningTier.HIGH) {
            if (!tryConsumeHighQuota()) {
                return ReasoningRouteDecision(
                    tier = ReasoningTier.LOW,
                    context = context,
                    cappedByHighUseLimit = true,
                )
            }
        }
        return ReasoningRouteDecision(tier = desired, context = context)
    }

    private fun tryConsumeHighQuota(): Boolean {
        while (true) {
            val current = highUses.get()
            if (current >= maxHighUsesPerTask) return false
            if (highUses.compareAndSet(current, current + 1)) return true
        }
    }

    companion object {
        const val DEFAULT_MAX_HIGH_USES = 1
    }
}

enum class StagnationRule {
    R1_DUPLICATE_ACTION,
    R2_FINGERPRINT_UNCHANGED,
    R3_PING_PONG_OSCILLATION,
    R4_TRANSITION_BACKOFF,
}

sealed interface StagnationDecision {
    data object Proceed : StagnationDecision

    data class Backoff(
        val rule: StagnationRule = StagnationRule.R4_TRANSITION_BACKOFF,
        val delayMillis: Long,
        val attempt: Int,
        val maxAttempts: Int,
    ) : StagnationDecision

    data class Halt(
        val rule: StagnationRule,
        val downgradeReason: ModeDowngradeReason,
        val detail: String,
    ) : StagnationDecision
}

/**
 * Pure-JVM 4-level local stagnation detector run prior to waking the slow brain:
 * - R1: Same surfaceFingerprint + same action signature repeated 2 times -> halt & downgrade.
 * - R2: 3 consecutive steps with unchanged UI fingerprint -> halt & downgrade.
 * - R3: Last 4 steps exhibit A -> B -> A -> B ping-pong oscillation -> halt & downgrade.
 * - R4: Transition / skeleton frame -> local backoff 250ms x 3 before waking slow brain.
 */
class StagnationDetector(
    private val r4BackoffMillis: Long = R4_BACKOFF_MILLIS,
    private val r4MaxAttempts: Int = R4_MAX_ATTEMPTS,
) {
    private data class ActionKey(val surfaceFingerprint: String, val actionSignature: String)

    private val observedFingerprints = ArrayDeque<String>()
    private var consecutiveActionKey: ActionKey? = null
    private var consecutiveActionCount = 0
    private var r4Attempts = 0

    @Synchronized
    fun recordExecutedAction(surfaceFingerprint: String, actionSignature: String) {
        if (surfaceFingerprint.isBlank() || actionSignature.isBlank()) return
        val key = ActionKey(surfaceFingerprint, actionSignature)
        if (key == consecutiveActionKey) {
            consecutiveActionCount++
        } else {
            consecutiveActionKey = key
            consecutiveActionCount = 1
        }
    }

    @Synchronized
    fun transitionBackoff(isTransitionState: Boolean): StagnationDecision.Backoff? {
        if (isTransitionState) {
            if (r4Attempts < r4MaxAttempts) {
                r4Attempts++
                return StagnationDecision.Backoff(
                    delayMillis = r4BackoffMillis,
                    attempt = r4Attempts,
                    maxAttempts = r4MaxAttempts,
                )
            }
            // Backoff attempts exhausted; proceed once without spinning indefinitely.
            r4Attempts = 0
        } else {
            r4Attempts = 0
        }
        return null
    }

    @Synchronized
    fun evaluateBeforeSlowBrain(
        surfaceFingerprint: String,
        isTransitionState: Boolean = false,
    ): StagnationDecision {
        transitionBackoff(isTransitionState)?.let { return it }
        if (observedFingerprints.size >= MAX_FINGERPRINT_WINDOW) {
            observedFingerprints.removeFirst()
        }
        observedFingerprints.addLast(surfaceFingerprint)

        val latestAction = consecutiveActionKey
        if (latestAction != null && latestAction.surfaceFingerprint != surfaceFingerprint) {
            // Surface changed; reset consecutive same-page duplicate action streak.
            consecutiveActionKey = null
            consecutiveActionCount = 0
        } else if (latestAction != null && consecutiveActionCount >= R1_REPEAT_LIMIT) {
            return StagnationDecision.Halt(
                rule = StagnationRule.R1_DUPLICATE_ACTION,
                downgradeReason = ModeDowngradeReason.STAGNATION_R1,
                detail = "R1_DUPLICATE_ACTION",
            )
        }

        if (observedFingerprints.size >= R2_UNCHANGED_STEPS) {
            val tail = observedFingerprints.takeLast(R2_UNCHANGED_STEPS)
            if (tail.all { it == tail.first() }) {
                return StagnationDecision.Halt(
                    rule = StagnationRule.R2_FINGERPRINT_UNCHANGED,
                    downgradeReason = ModeDowngradeReason.STAGNATION_R2,
                    detail = "R2_FINGERPRINT_UNCHANGED",
                )
            }
        }

        if (observedFingerprints.size >= R3_OSCILLATION_WINDOW) {
            val w = observedFingerprints.takeLast(R3_OSCILLATION_WINDOW)
            if (w[0] == w[2] && w[1] == w[3] && w[0] != w[1]) {
                return StagnationDecision.Halt(
                    rule = StagnationRule.R3_PING_PONG_OSCILLATION,
                    downgradeReason = ModeDowngradeReason.STAGNATION_R3,
                    detail = "R3_PING_PONG_OSCILLATION",
                )
            }
        }

        return StagnationDecision.Proceed
    }

    companion object {
        const val R1_REPEAT_LIMIT = 2
        const val R2_UNCHANGED_STEPS = 3
        const val R3_OSCILLATION_WINDOW = 4
        const val R4_BACKOFF_MILLIS = 250L
        const val R4_MAX_ATTEMPTS = 3
        private const val MAX_FINGERPRINT_WINDOW = 8
    }
}

/** Pure-JVM deterministic policy engine coordinating mode bounds, budgets, reasoning routing, and stagnation detection. */
class PolicyEngine(
    initialMode: ExecutionPolicyMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE,
    val budgetPolicy: TieredBudgetPolicy = TieredBudgetPolicy(TokenBudgetTier.TIER_STANDARD),
    val reasoningPolicy: ReasoningEffortPolicy = ReasoningEffortPolicy(),
    val stagnationDetector: StagnationDetector = StagnationDetector(),
) {
    constructor(
        tier: TokenBudgetTier,
        initialMode: ExecutionPolicyMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE,
        effectiveTaskLimitTokens: Long = tier.limit,
    ) : this(
        initialMode = initialMode,
        budgetPolicy = TieredBudgetPolicy(tier, effectiveTaskLimitTokens),
    )

    @Volatile
    var currentMode: ExecutionPolicyMode = initialMode
        private set

    @Volatile
    var lastDowngradeReason: ModeDowngradeReason? = null
        private set

    /** Models may never self-upgrade execution mode; this always refuses upgrades. */
    @Synchronized
    fun requestModelModeUpgrade(requested: ExecutionPolicyMode): Boolean {
        if (requested == ExecutionPolicyMode.APPROVAL_MODE && currentMode == ExecutionPolicyMode.BOUNDED_AUTO_MODE) {
            downgradeToApproval(ModeDowngradeReason.OPERATOR_DOWNGRADE)
        }
        return false
    }

    @Synchronized
    fun downgradeToApproval(reason: ModeDowngradeReason): ModeTransitionResult {
        val wasAuto = currentMode == ExecutionPolicyMode.BOUNDED_AUTO_MODE
        currentMode = ExecutionPolicyMode.APPROVAL_MODE
        if (wasAuto || lastDowngradeReason == null) {
            lastDowngradeReason = reason
        }
        return ModeTransitionResult(
            mode = currentMode,
            downgraded = wasAuto,
            reason = reason,
        )
    }

    fun onSurfaceChanged(): ModeTransitionResult = downgradeToApproval(ModeDowngradeReason.SURFACE_CHANGED)

    fun onReplayDenied(): ModeTransitionResult = downgradeToApproval(ModeDowngradeReason.REPLAY_DENIED)

    /** L2 iron rule: RiskLevel.L2_HIGH unconditionally requires hardware-signed approval in every mode. */
    fun requiresHardwareApproval(riskLevel: RiskLevel): Boolean = when (riskLevel) {
        RiskLevel.L2_HIGH -> true
        RiskLevel.L1_LOW -> currentMode == ExecutionPolicyMode.APPROVAL_MODE
    }

    fun evaluateBudget(usedTokens: Long): BudgetPolicyStatus = budgetPolicy.evaluate(usedTokens)

    fun routeReasoningEffort(
        context: ReasoningRouteContext,
        usedTokens: Long,
        explicitOverride: ReasoningTier? = null,
    ): ReasoningRouteDecision = reasoningPolicy.route(context, budgetPolicy.evaluate(usedTokens), explicitOverride)

    fun recordExecutedAction(surfaceFingerprint: String, actionSignature: String) {
        stagnationDetector.recordExecutedAction(surfaceFingerprint, actionSignature)
    }

    fun evaluateBeforeSlowBrain(
        surfaceFingerprint: String,
        isTransitionState: Boolean = false,
    ): StagnationDecision {
        val decision = stagnationDetector.evaluateBeforeSlowBrain(surfaceFingerprint, isTransitionState)
        if (decision is StagnationDecision.Halt) {
            downgradeToApproval(decision.downgradeReason)
        }
        return decision
    }

    companion object {
        fun forTaskTokenLimit(
            effectiveTaskLimitTokens: Long,
            initialMode: ExecutionPolicyMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE,
        ): PolicyEngine {
            require(effectiveTaskLimitTokens > 0L) { "effectiveTaskLimitTokens must be positive" }
            val tier = when {
                effectiveTaskLimitTokens <= TokenBudgetTier.TIER_LIGHT.limit -> TokenBudgetTier.TIER_LIGHT
                effectiveTaskLimitTokens <= TokenBudgetTier.TIER_STANDARD.limit -> TokenBudgetTier.TIER_STANDARD
                else -> TokenBudgetTier.TIER_HEAVY
            }
            return PolicyEngine(
                initialMode = initialMode,
                budgetPolicy = TieredBudgetPolicy(tier = tier, effectiveTaskLimitTokens = effectiveTaskLimitTokens),
            )
        }
    }
}
