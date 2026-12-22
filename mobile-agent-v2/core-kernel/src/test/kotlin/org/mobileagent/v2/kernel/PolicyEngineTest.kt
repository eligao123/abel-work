package org.mobileagent.v2.kernel

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.RiskLevel

class PolicyEngineTest {
    @Test
    fun executionModeAllowsOneWayDowngradeOnlyAndForbidsModelSelfUpgrade() {
        val approvalOnly = PolicyEngine(initialMode = ExecutionPolicyMode.APPROVAL_MODE)
        assertEquals(ExecutionPolicyMode.APPROVAL_MODE, approvalOnly.currentMode)
        assertFalse(approvalOnly.requestModelModeUpgrade(ExecutionPolicyMode.BOUNDED_AUTO_MODE))
        assertEquals(ExecutionPolicyMode.APPROVAL_MODE, approvalOnly.currentMode)

        val bounded = PolicyEngine(initialMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE)
        assertEquals(ExecutionPolicyMode.BOUNDED_AUTO_MODE, bounded.currentMode)
        assertFalse(bounded.requestModelModeUpgrade(ExecutionPolicyMode.BOUNDED_AUTO_MODE))

        val surfaceDowngrade = bounded.onSurfaceChanged()
        assertTrue(surfaceDowngrade.downgraded)
        assertEquals(ExecutionPolicyMode.APPROVAL_MODE, surfaceDowngrade.mode)
        assertEquals(ModeDowngradeReason.SURFACE_CHANGED, bounded.lastDowngradeReason)
        assertFalse(bounded.requestModelModeUpgrade(ExecutionPolicyMode.BOUNDED_AUTO_MODE))
        assertEquals(ExecutionPolicyMode.APPROVAL_MODE, bounded.currentMode)

        val replayEngine = PolicyEngine(initialMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE)
        val replayDowngrade = replayEngine.onReplayDenied()
        assertTrue(replayDowngrade.downgraded)
        assertEquals(ExecutionPolicyMode.APPROVAL_MODE, replayEngine.currentMode)
        assertEquals(ModeDowngradeReason.REPLAY_DENIED, replayEngine.lastDowngradeReason)
    }

    @Test
    fun l2HighRiskActionsAlwaysRequireHardwareApprovalInEveryMode() {
        val bounded = PolicyEngine(initialMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE)
        assertTrue(bounded.requiresHardwareApproval(RiskLevel.L2_HIGH))
        assertFalse(bounded.requiresHardwareApproval(RiskLevel.L1_LOW))

        bounded.onSurfaceChanged()
        assertEquals(ExecutionPolicyMode.APPROVAL_MODE, bounded.currentMode)
        assertTrue(bounded.requiresHardwareApproval(RiskLevel.L2_HIGH))
        assertTrue(bounded.requiresHardwareApproval(RiskLevel.L1_LOW))
    }

    @Test
    fun tieredBudgetsEnforceLimitsAndSeventyFivePercentSoftWarning() {
        assertEquals(12_000L, TokenBudgetTier.TIER_LIGHT.limit)
        assertEquals(24_000L, TokenBudgetTier.TIER_STANDARD.limit)
        assertEquals(40_000L, TokenBudgetTier.TIER_HEAVY.limit)
        assertEquals(TokenBudgetTier.TIER_STANDARD, PolicyEngine().budgetPolicy.tier)

        val thresholds = listOf(
            TokenBudgetTier.TIER_LIGHT to 9_000L,
            TokenBudgetTier.TIER_STANDARD to 18_000L,
            TokenBudgetTier.TIER_HEAVY to 30_000L,
        )
        for ((tier, boundary) in thresholds) {
            val policy = TieredBudgetPolicy(tier)
            val below = policy.evaluate(boundary - 1L)
            assertFalse(below.softWarningActive)
            assertFalse(below.highReasoningBlocked)
            assertEquals(ReasoningTier.HIGH, below.maxAllowedEffort)

            val atBoundary = policy.evaluate(boundary)
            assertTrue(atBoundary.softWarningActive)
            assertTrue(atBoundary.highReasoningBlocked)
            assertEquals(ReasoningTier.LOW, atBoundary.maxAllowedEffort)
        }
    }

    @Test
    fun reasoningEffortRoutesFourTiersCapsSingleHighUseAndDowngradesAtSoftWarning() {
        val engine = PolicyEngine(tier = TokenBudgetTier.TIER_STANDARD)

        assertEquals(
            ReasoningTier.MINIMAL,
            engine.routeReasoningEffort(ReasoningRouteContext.DIRECT_UNIQUE_MATCH, usedTokens = 0L).tier,
        )
        assertEquals(
            ReasoningTier.LOW,
            engine.routeReasoningEffort(ReasoningRouteContext.STANDARD_NAVIGATION, usedTokens = 1_000L).tier,
        )
        assertEquals(
            ReasoningTier.MEDIUM,
            engine.routeReasoningEffort(ReasoningRouteContext.RECOVERY_OR_RETRY, usedTokens = 2_000L).tier,
        )

        val firstHigh = engine.routeReasoningEffort(ReasoningRouteContext.HIGH_RISK_AUDIT, usedTokens = 3_000L)
        assertEquals(ReasoningTier.HIGH, firstHigh.tier)
        assertFalse(firstHigh.cappedByBudgetWarning)
        assertFalse(firstHigh.cappedByHighUseLimit)
        assertEquals(1, engine.reasoningPolicy.highUsesConsumed)

        // Second high-risk audit in the same task must not exceed the 1x high cap and downgrades to LOW.
        val secondHigh = engine.routeReasoningEffort(ReasoningRouteContext.HIGH_RISK_AUDIT, usedTokens = 4_000L)
        assertEquals(ReasoningTier.LOW, secondHigh.tier)
        assertTrue(secondHigh.cappedByHighUseLimit)
        assertEquals(1, engine.reasoningPolicy.highUsesConsumed)

        // Fresh engine at 75% soft warning disables HIGH and locks ceiling at LOW/MINIMAL.
        val warned = PolicyEngine(tier = TokenBudgetTier.TIER_STANDARD)
        val warnedHigh = warned.routeReasoningEffort(ReasoningRouteContext.HIGH_RISK_AUDIT, usedTokens = 18_000L)
        assertEquals(ReasoningTier.LOW, warnedHigh.tier)
        assertTrue(warnedHigh.cappedByBudgetWarning)
        assertEquals(0, warned.reasoningPolicy.highUsesConsumed)

        val warnedMedium = warned.routeReasoningEffort(ReasoningRouteContext.RECOVERY_OR_RETRY, usedTokens = 18_000L)
        assertEquals(ReasoningTier.LOW, warnedMedium.tier)
        assertTrue(warnedMedium.cappedByBudgetWarning)

        val warnedMinimal = warned.routeReasoningEffort(ReasoningRouteContext.DIRECT_UNIQUE_MATCH, usedTokens = 18_000L)
        assertEquals(ReasoningTier.MINIMAL, warnedMinimal.tier)
        assertFalse(warnedMinimal.cappedByBudgetWarning)
    }

    @Test
    fun stagnationR1HaltsAndDowngradesWhenSameActionRepeatsTwiceOnSameFingerprint() {
        val engine = PolicyEngine(initialMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE)

        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("fp-A"))
        engine.recordExecutedAction("fp-A", "TAP:CLICK(10,10)")

        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("fp-A"))
        engine.recordExecutedAction("fp-A", "TAP:CLICK(10,10)")

        val decision = engine.evaluateBeforeSlowBrain("fp-A")
        assertTrue(decision is StagnationDecision.Halt)
        val halt = decision as StagnationDecision.Halt
        assertEquals(StagnationRule.R1_DUPLICATE_ACTION, halt.rule)
        assertEquals(ModeDowngradeReason.STAGNATION_R1, halt.downgradeReason)
        assertEquals(ExecutionPolicyMode.APPROVAL_MODE, engine.currentMode)
    }

    @Test
    fun stagnationR2HaltsAndDowngradesAfterThreeConsecutiveUnchangedFingerprints() {
        val engine = PolicyEngine(initialMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE)

        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("fp-A"))
        engine.recordExecutedAction("fp-A", "TAP:CLICK(10,10)")

        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("fp-A"))
        engine.recordExecutedAction("fp-A", "SWIPE:UP")

        val decision = engine.evaluateBeforeSlowBrain("fp-A")
        assertTrue(decision is StagnationDecision.Halt)
        val halt = decision as StagnationDecision.Halt
        assertEquals(StagnationRule.R2_FINGERPRINT_UNCHANGED, halt.rule)
        assertEquals(ModeDowngradeReason.STAGNATION_R2, halt.downgradeReason)
        assertEquals(ExecutionPolicyMode.APPROVAL_MODE, engine.currentMode)
    }

    @Test
    fun stagnationR3HaltsAndDowngradesOnFourStepPingPongOscillation() {
        val nonOscillating = PolicyEngine()
        assertEquals(StagnationDecision.Proceed, nonOscillating.evaluateBeforeSlowBrain("A"))
        assertEquals(StagnationDecision.Proceed, nonOscillating.evaluateBeforeSlowBrain("B"))
        assertEquals(StagnationDecision.Proceed, nonOscillating.evaluateBeforeSlowBrain("C"))
        assertEquals(StagnationDecision.Proceed, nonOscillating.evaluateBeforeSlowBrain("B"))

        val engine = PolicyEngine(initialMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE)
        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("A"))
        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("B"))
        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("A"))

        val decision = engine.evaluateBeforeSlowBrain("B")
        assertTrue(decision is StagnationDecision.Halt)
        val halt = decision as StagnationDecision.Halt
        assertEquals(StagnationRule.R3_PING_PONG_OSCILLATION, halt.rule)
        assertEquals(ModeDowngradeReason.STAGNATION_R3, halt.downgradeReason)
        assertEquals(ExecutionPolicyMode.APPROVAL_MODE, engine.currentMode)
    }

    @Test
    fun stagnationR4ReturnsLocalBackoff250MsThreeTimesBeforeProceeding() {
        val engine = PolicyEngine(initialMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE)

        for (attempt in 1..3) {
            val decision = engine.evaluateBeforeSlowBrain("skeleton", isTransitionState = true)
            assertEquals(
                StagnationDecision.Backoff(
                    rule = StagnationRule.R4_TRANSITION_BACKOFF,
                    delayMillis = 250L,
                    attempt = attempt,
                    maxAttempts = 3,
                ),
                decision,
            )
            assertEquals(ExecutionPolicyMode.BOUNDED_AUTO_MODE, engine.currentMode)
        }

        // Backoff exhausted -> proceeds without looping forever.
        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("skeleton", isTransitionState = true))

        // Transition recovery resets counter for future transitions.
        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("real-screen", isTransitionState = false))
        assertEquals(
            StagnationDecision.Backoff(delayMillis = 250L, attempt = 1, maxAttempts = 3),
            engine.evaluateBeforeSlowBrain("next-skeleton", isTransitionState = true),
        )
    }

    @Test
    fun effectiveTaskLimitAlignsSoftWarningAtExact12287And12288BoundaryForDefault16384Budget() {
        val engine = PolicyEngine.forTaskTokenLimit(16_384L)
        assertEquals(16_384L, engine.budgetPolicy.effectiveTaskLimitTokens)

        val beforeBoundary = engine.evaluateBudget(12_287L)
        assertFalse(beforeBoundary.softWarningActive)
        assertFalse(beforeBoundary.highReasoningBlocked)
        assertEquals(ReasoningTier.HIGH, beforeBoundary.maxAllowedEffort)
        val mediumBefore = engine.routeReasoningEffort(ReasoningRouteContext.RECOVERY_OR_RETRY, usedTokens = 12_287L)
        assertEquals(ReasoningTier.MEDIUM, mediumBefore.tier)
        assertFalse(mediumBefore.cappedByBudgetWarning)

        val atBoundary = engine.evaluateBudget(12_288L)
        assertTrue(atBoundary.softWarningActive)
        assertTrue(atBoundary.highReasoningBlocked)
        assertEquals(ReasoningTier.LOW, atBoundary.maxAllowedEffort)
        val mediumAtBoundary = engine.routeReasoningEffort(ReasoningRouteContext.RECOVERY_OR_RETRY, usedTokens = 12_288L)
        assertEquals(ReasoningTier.LOW, mediumAtBoundary.tier)
        assertTrue(mediumAtBoundary.cappedByBudgetWarning)
    }

    @Test
    fun explicitHighOverrideStillConsumesSingleTaskQuotaAndDowngradesSecondCallToLow() {
        val engine = PolicyEngine.forTaskTokenLimit(16_384L)

        val first = engine.routeReasoningEffort(
            context = ReasoningRouteContext.STANDARD_NAVIGATION,
            usedTokens = 100L,
            explicitOverride = ReasoningTier.HIGH,
        )
        assertEquals(ReasoningTier.HIGH, first.tier)
        assertFalse(first.cappedByHighUseLimit)
        assertFalse(first.cappedByBudgetWarning)
        assertEquals(1, engine.reasoningPolicy.highUsesConsumed)

        val second = engine.routeReasoningEffort(
            context = ReasoningRouteContext.STANDARD_NAVIGATION,
            usedTokens = 200L,
            explicitOverride = ReasoningTier.HIGH,
        )
        assertEquals(ReasoningTier.LOW, second.tier)
        assertTrue(second.cappedByHighUseLimit)
        assertFalse(second.cappedByBudgetWarning)
        assertEquals(1, engine.reasoningPolicy.highUsesConsumed)
    }

    @Test
    fun softWarningThresholdHandlesLongMaxValueWithoutOverflow() {
        val engine = PolicyEngine.forTaskTokenLimit(Long.MAX_VALUE)
        val status = engine.evaluateBudget(Long.MAX_VALUE - 1L)
        assertTrue(status.softWarningActive)
        assertTrue(status.highReasoningBlocked)
        assertEquals(ReasoningTier.LOW, status.maxAllowedEffort)

        val exactThreshold = Long.MAX_VALUE - Long.MAX_VALUE / 4L
        assertFalse(engine.evaluateBudget(exactThreshold - 1L).softWarningActive)
        assertTrue(engine.evaluateBudget(exactThreshold).softWarningActive)
    }

    @Test
    fun reasoningEffortPolicyRejectsMaxHighUsesAboveOne() {
        assertThrows(IllegalArgumentException::class.java) {
            ReasoningEffortPolicy(maxHighUsesPerTask = 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReasoningEffortPolicy(maxHighUsesPerTask = -1)
        }
        assertEquals(0, ReasoningEffortPolicy(maxHighUsesPerTask = 0).highUsesConsumed)
        assertEquals(0, ReasoningEffortPolicy(maxHighUsesPerTask = 1).highUsesConsumed)
    }

    @Test
    fun concurrentHighRequestsGrantExactlyOneHighQuotaAtomically() {
        val engine = PolicyEngine.forTaskTokenLimit(16_384L)
        val threads = 16
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = List(threads) {
                pool.submit(Callable {
                    ready.countDown()
                    assertTrue(go.await(5, TimeUnit.SECONDS))
                    engine.routeReasoningEffort(
                        context = ReasoningRouteContext.HIGH_RISK_AUDIT,
                        usedTokens = 100L,
                        explicitOverride = ReasoningTier.HIGH,
                    )
                })
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            val decisions = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, decisions.count { it.tier == ReasoningTier.HIGH })
            assertEquals(threads - 1, decisions.count { it.tier == ReasoningTier.LOW && it.cappedByHighUseLimit })
            assertEquals(1, engine.reasoningPolicy.highUsesConsumed)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun stagnationR1ResetsStreakWhenLeavingPageOrChangingAction() {
        val engine = PolicyEngine(initialMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE)

        // Execute hash-A on page 1, leave to page 2, return to page 1 and execute hash-A once more -> NOT duplicate.
        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("fp-1"))
        engine.recordExecutedAction("fp-1", "hash-A")

        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("fp-2"))
        engine.recordExecutedAction("fp-2", "hash-B")

        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("fp-1"))
        engine.recordExecutedAction("fp-1", "hash-A")
        assertEquals(StagnationDecision.Proceed, engine.evaluateBeforeSlowBrain("fp-3"))

        // Different action signatures on the same page reset R1 streak.
        val engine2 = PolicyEngine(initialMode = ExecutionPolicyMode.BOUNDED_AUTO_MODE)
        assertEquals(StagnationDecision.Proceed, engine2.evaluateBeforeSlowBrain("fp-form"))
        engine2.recordExecutedAction("fp-form", "hash-field-1")
        assertEquals(StagnationDecision.Proceed, engine2.evaluateBeforeSlowBrain("fp-form"))
        engine2.recordExecutedAction("fp-form", "hash-field-2")
        assertEquals(ExecutionPolicyMode.BOUNDED_AUTO_MODE, engine2.currentMode)
    }
}
