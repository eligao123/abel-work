package org.mobileagent.v2.app

import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.SqliteStore

enum class TaskTokenBudgetTier(val label: String, val tokenLimit: Int) {
    STANDARD_100K("500k", 500_000),
    EXTENDED_300K("2M", 2_000_000),
    UNLIMITED("不限", 20_000_000);

    internal val stopMessage: String
        get() = when (this) {
            UNLIMITED -> "已触发防死循环高水位保护（2000 万 Token），任务已安全停止。"
            else -> "已达当前单任务 Token 档位上限（$label），可在设置 → 高级中调高档位。"
        }

    internal fun stopMessageFor(reason: String?, taskTokens: Long): String? =
        stopMessage.takeIf { reason?.substringBefore(" ·") == "BUDGET_EXHAUSTED" && taskTokens >= tokenLimit }

    companion object {
        internal fun fromPersisted(tier: String?, legacyLimit: String?): TaskTokenBudgetTier =
            entries.firstOrNull { it.name == tier } ?: legacyLimit?.toLongOrNull()?.let {
                when {
                    it <= 150_000 -> STANDARD_100K
                    it <= 500_000 -> EXTENDED_300K
                    else -> UNLIMITED
                }
            } ?: EXTENDED_300K
    }
}

internal fun taskBudgetGuard(store: SqliteStore, settings: EncryptedConfigStore.CloudSettings, clock: Clock) =
    BudgetAndUsageGuard(
        store, settings.taskTokenBudgetTier.tokenLimit.toLong(), settings.taskStepLimit,
        settings.dailyTokenLimit, settings.dailyStepLimit, clock,
    )
