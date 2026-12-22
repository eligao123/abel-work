package org.mobileagent.v2.app.decomposer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.tool.ToolErrorCode

class SubtaskFailureRouterTest {
    private val router = SubtaskFailureRouter()
    private val subtask = SubtaskSpec(
        subtaskId = "step",
        goal = "perform step",
        toolWhitelist = SubtaskToolWhitelist(allowedTools = setOf("safe_tool")),
        maxAttempts = 2,
    )

    @Test
    fun pathDriftReplansWithinBudgetAndCapsUnboundedPlanValues() {
        val drift = SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.STALE_STATE)

        assertEquals(
            FailureRecoveryAction.REPLAN_REMAINING,
            route(drift, replanCount = 3, maxReplanRounds = DEFAULT_MAX_REPLAN_ROUNDS).action,
        )
        assertEquals(
            "REPLAN_BUDGET_EXHAUSTED",
            route(drift, replanCount = DEFAULT_MAX_REPLAN_ROUNDS, maxReplanRounds = DEFAULT_MAX_REPLAN_ROUNDS).reasonCode,
        )
        assertEquals(
            FailureRecoveryAction.REPLAN_REMAINING,
            route(drift, replanCount = MAX_REPLAN_ROUNDS - 1, maxReplanRounds = Int.MAX_VALUE).action,
        )
        assertEquals(
            "REPLAN_BUDGET_EXHAUSTED",
            route(drift, replanCount = MAX_REPLAN_ROUNDS, maxReplanRounds = Int.MAX_VALUE).reasonCode,
        )
    }

    @Test
    fun retryExhaustionUsesSameBudgetRouteWithoutBypassingFatalOrSafetyStops() {
        val exhausted = SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.TRANSIENT_FAILURE)
        assertEquals(
            FailureRecoveryAction.REPLAN_REMAINING,
            route(exhausted, attempt = 2, replanCount = 3, maxReplanRounds = DEFAULT_MAX_REPLAN_ROUNDS).action,
        )
        assertEquals(
            "REPLAN_BUDGET_EXHAUSTED",
            route(exhausted, attempt = 2, replanCount = DEFAULT_MAX_REPLAN_ROUNDS, maxReplanRounds = DEFAULT_MAX_REPLAN_ROUNDS).reasonCode,
        )
        assertEquals(
            "FATAL_FAILURE",
            route(
                SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.FATAL_FAILURE, blockedReason = "fatal path"),
                attempt = 2,
                replanCount = 0,
            ).reasonCode,
        )
        assertEquals(
            "POLICY_OR_APPROVAL_BLOCKED",
            route(SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.BLOCKED_POLICY), attempt = 1, replanCount = 0).reasonCode,
        )
        assertEquals(
            "EMERGENCY_STOP_OR_CANCELLED",
            router.route(
                subtask, 1, SubtaskExecutionOutcome(lastErrorCode = ToolErrorCode.STALE_STATE), false,
                emergencyStopped = true, cancelled = false, replanCount = 0, maxReplanRounds = DEFAULT_MAX_REPLAN_ROUNDS,
                hasReplanner = true, totalToolCalls = 0, maxTotalToolCalls = 32,
            ).reasonCode,
        )
    }

    private fun route(
        outcome: SubtaskExecutionOutcome,
        attempt: Int = 1,
        replanCount: Int,
        maxReplanRounds: Int = DEFAULT_MAX_REPLAN_ROUNDS,
    ): FailureRouteDecision = router.route(
        subtask,
        attempt,
        outcome,
        criteriaPassed = false,
        emergencyStopped = false,
        cancelled = false,
        replanCount = replanCount,
        maxReplanRounds = maxReplanRounds,
        hasReplanner = true,
        totalToolCalls = 0,
        maxTotalToolCalls = 32,
    )
}
