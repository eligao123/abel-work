package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.PolicyEngine
import org.mobileagent.v2.spi.*

class TaskTokenBudgetTierTest {
    @Test
    fun legacyValuesMapToPositiveTierCutoffs() {
        val values = mapOf(
            Long.MIN_VALUE to TaskTokenBudgetTier.STANDARD_100K,
            0L to TaskTokenBudgetTier.STANDARD_100K,
            150_000L to TaskTokenBudgetTier.STANDARD_100K,
            150_001L to TaskTokenBudgetTier.EXTENDED_300K,
            500_000L to TaskTokenBudgetTier.EXTENDED_300K,
            500_001L to TaskTokenBudgetTier.UNLIMITED,
            Long.MAX_VALUE to TaskTokenBudgetTier.UNLIMITED,
        )
        values.forEach { (old, tier) ->
            assertEquals(tier, TaskTokenBudgetTier.fromPersisted(null, old.toString()))
        }
        assertEquals(TaskTokenBudgetTier.EXTENDED_300K, TaskTokenBudgetTier.fromPersisted(null, "invalid"))
        assertEquals(TaskTokenBudgetTier.UNLIMITED, TaskTokenBudgetTier.fromPersisted("UNLIMITED", "100000"))
        assertEquals(listOf("500k", "2M", "不限"), TaskTokenBudgetTier.entries.map { it.label })
        assertEquals(listOf(500_000, 2_000_000, 20_000_000), TaskTokenBudgetTier.entries.map { it.tokenLimit })
    }

    @Test
    fun runtimePassesEachTierToTheKernelAndKeepsTheSoftWarningAt75Percent() {
        for (tier in TaskTokenBudgetTier.entries) {
            val limit = tier.tokenLimit.toLong()
            val guard = taskBudgetGuard(TaskBudgetStore(), EncryptedConfigStore.CloudSettings(
                taskTokenBudgetTier = tier, dailyTokenLimit = Long.MAX_VALUE,
            ), clock)
            val engine = PolicyEngine.forTaskTokenLimit(limit)
            assertFalse(engine.evaluateBudget(limit * 3 / 4 - 1).softWarningActive)
            assertTrue(engine.evaluateBudget(limit * 3 / 4).softWarningActive)
            assertTrue(guard.invokeOnce("task", surface, "fixture", backend(limit - 1)).accepted)
            assertTrue(guard.invokeOnce("task", surface, "fixture", backend(1)).accepted)
            assertEquals(limit, guard.snapshot("task").taskTokens)
            val denied = guard.invokeOnce("task", surface, "fixture", backend(1))
            assertEquals(TerminalHaltReason.BUDGET_EXHAUSTED, denied.haltReason)
            assertEquals(0, denied.invokeCount)
        }
    }

    @Test
    fun defaultDailyAndStepBudgetsStillApplyToTasks() {
        val settings = EncryptedConfigStore.CloudSettings()
        assertEquals(2_000_000, settings.perTaskTokenBudget)
        assertEquals(128L, settings.taskStepLimit)
        assertEquals(1_024L, settings.dailyStepLimit)
        assertTrue(settings.dailyTokenLimit >= TaskTokenBudgetTier.UNLIMITED.tokenLimit)
        val deny = listOf(settings.copy(taskStepLimit = 0), settings.copy(dailyStepLimit = 0), settings.copy(dailyTokenLimit = 0))
        deny.forEach { configured ->
            val result = taskBudgetGuard(TaskBudgetStore(), configured, clock).invokeOnce("task", surface, "test", backend(1))
            assertEquals(TerminalHaltReason.BUDGET_EXHAUSTED, result.haltReason)
            assertEquals(0, result.invokeCount)
        }
    }

    @Test
    fun tokenStopCopyDistinguishesEachTierFromOtherFailures() {
        for (tier in TaskTokenBudgetTier.entries.take(2)) {
            assertEquals(
                "已达当前单任务 Token 档位上限（${tier.label}），可在设置 → 高级中调高档位。",
                tier.stopMessageFor("BUDGET_EXHAUSTED · token budget exhausted", tier.tokenLimit.toLong()),
            )
        }
        val unlimited = TaskTokenBudgetTier.UNLIMITED
        assertEquals(
            "已触发防死循环高水位保护（2000 万 Token），任务已安全停止。",
            unlimited.stopMessageFor("BUDGET_EXHAUSTED", 20_000_000),
        )
        assertNull(unlimited.stopMessageFor("BUDGET_EXHAUSTED", 100_000))
        assertNull(unlimited.stopMessageFor("LLM_TIMEOUT", 20_000_000))
    }

    private val clock = object : Clock { override fun monotonicNanos() = 100L }
    private val surface = ObservedSurface(
        "capture", 100L, ExecutionMode.MODE_1_ACCESSIBILITY, "test.app",
        viewportWidthPx = 200, viewportHeightPx = 200, isSecureFlagSuspected = false, surfaceFingerprint = "tree",
    )

    private fun backend(tokens: Long) = object : SlowBrainBackend {
        override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse =
            BrainResponse(ActionProposal("action", "test", surface.captureId, deadlineNanos, ActionKind.UNKNOWN), TokenUsage(tokens, 0))
    }
}
