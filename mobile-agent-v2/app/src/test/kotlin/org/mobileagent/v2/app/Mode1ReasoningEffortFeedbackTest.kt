package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.ReasoningRouteContext
import org.mobileagent.v2.kernel.ReasoningRouteDecision
import org.mobileagent.v2.kernel.ReasoningTier

class Mode1ReasoningEffortFeedbackTest {
    @Test
    fun autoResolvesDeterministicallyForEveryBackgroundProfile() {
        assertEquals(ReasoningEffort.HIGH, resolve(BackgroundReasoningMode.DEEP))
        assertEquals(ReasoningEffort.MEDIUM, resolve(BackgroundReasoningMode.STANDARD))
        assertEquals(ReasoningEffort.LOW, resolve(BackgroundReasoningMode.FAST))
        assertEquals(ReasoningEffort.MEDIUM, resolve(BackgroundReasoningMode.WEB_RESEARCH))
        assertEquals(ReasoningEffort.MEDIUM, resolve(BackgroundReasoningMode.SYNTHESIS))
    }

    @Test
    fun explicitAndLegacyDefaultValuesAreNeverRewrittenForBackgroundTasks() {
        for (effort in listOf(
            ReasoningEffort.DEFAULT,
            ReasoningEffort.NONE,
            ReasoningEffort.MINIMAL,
            ReasoningEffort.LOW,
            ReasoningEffort.MEDIUM,
            ReasoningEffort.HIGH,
        )) {
            assertEquals(effort, ReasoningEffort.resolveForBackgroundTask(effort, BackgroundReasoningMode.DEEP))
            assertEquals(effort, ReasoningEffort.resolveForBackgroundTask(effort, BackgroundReasoningMode.WEB_RESEARCH))
        }
    }

    @Test
    fun mode1RouteFeedbackContainsEffectiveEffortAndLimiterReason() {
        val decision = ReasoningRouteDecision(
            tier = ReasoningTier.LOW,
            context = ReasoningRouteContext.RECOVERY_OR_RETRY,
            cappedByBudgetWarning = true,
        )
        assertEquals(
            "effort=low context=recovery_or_retry cap=budget_warning",
            Mode1ReasoningEffortFeedback.traceDetail(decision, ReasoningEffort.LOW),
        )
        assertEquals(
            "思考强度 · 低（预算 75% 限流）",
            Mode1ReasoningEffortFeedback.statusLine(decision, ReasoningEffort.LOW),
        )
    }

    private fun resolve(mode: BackgroundReasoningMode) =
        ReasoningEffort.resolveForBackgroundTask(ReasoningEffort.AUTO, mode)
}
