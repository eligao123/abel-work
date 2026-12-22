package org.mobileagent.v2.kernel

import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.SqliteTransaction
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.TerminalHaltReason
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.UtcDateProvider
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Persistent, fail-closed task and daily accounting guard. */
class BudgetAndUsageGuard(
    private val store: SqliteStore,
    private val taskTokenLimit: Long,
    private val taskStepLimit: Long,
    private val dailyTokenLimit: Long,
    private val dailyStepLimit: Long,
    private val clock: Clock,
    private val timeoutNanos: Long = 30_000_000_000L,
    private val dateProvider: UtcDateProvider = UtcDateProvider.system(),
) {
    init {
        require(taskTokenLimit >= 0 && taskStepLimit >= 0 && dailyTokenLimit >= 0 && dailyStepLimit >= 0)
        require(timeoutNanos > 0)
    }

    data class BudgetSnapshot(
        val taskId: String,
        val dayUtc: String,
        val taskTokens: Long,
        val taskSteps: Long,
        val dailyTokens: Long,
        val dailySteps: Long,
        val taskOverflowed: Boolean = false,
        val dailyOverflowed: Boolean = false,
    )

    data class GuardResult(
        val accepted: Boolean,
        val response: BrainResponse? = null,
        val haltReason: TerminalHaltReason? = null,
        val invokeCount: Int = 0,
        val detail: String? = null,
        val usage: TokenUsage? = response?.usage,
    )

    private val snapshotListeners = CopyOnWriteArraySet<(BudgetSnapshot) -> Unit>()

    fun addSnapshotListener(listener: (BudgetSnapshot) -> Unit) {
        snapshotListeners.add(listener)
    }

    fun removeSnapshotListener(listener: (BudgetSnapshot) -> Unit) {
        snapshotListeners.remove(listener)
    }

    private fun publishSnapshot(snapshot: BudgetSnapshot) {
        snapshotListeners.forEach { listener -> runCatching { listener(snapshot) } }
    }

    fun initialize() {
        store.transaction { initializeTable(this) }
    }

    fun snapshot(taskId: String, dayUtc: String = dateProvider.dayUtc()): BudgetSnapshot = store.transaction {
        initializeTable(this)
        budgetSnapshot(this, taskId, dayUtc)
    }

    fun invokeWithBudget(
        taskId: String,
        surface: ObservedSurface,
        prompt: String,
        backend: SlowBrainBackend,
        deadlineNanos: Long = clock.monotonicNanos() + timeoutNanos,
    ): GuardResult {
        val day = dateProvider.dayUtc()
        val reservedSnapshot = runCatching {
            store.transaction {
                initializeTable(this)
                val current = budgetSnapshot(this, taskId, day)
                if (current.taskOverflowed || current.dailyOverflowed ||
                    current.taskSteps >= taskStepLimit || current.dailySteps >= dailyStepLimit ||
                    current.taskTokens >= taskTokenLimit || current.dailyTokens >= dailyTokenLimit
                ) {
                    return@transaction null
                }
                val existing = query(
                    "SELECT task_steps, daily_steps FROM v2_budget WHERE task_id = ? AND day_utc = ?",
                    listOf(taskId, day),
                ).singleOrNull()
                if (existing == null) {
                    execute(
                        "INSERT INTO v2_budget(task_id, day_utc, task_tokens, task_steps, daily_tokens, daily_steps) VALUES(?, ?, 0, 1, 0, 1)",
                        listOf(taskId, day),
                    )
                } else {
                    val (nextTaskSteps, taskStepOverflow) = saturatingAdd(number(existing["task_steps"]), 1L)
                    val (nextDailySteps, dailyStepOverflow) = saturatingAdd(number(existing["daily_steps"]), 1L)
                    execute(
                        "UPDATE v2_budget SET task_steps = ?, daily_steps = ? WHERE task_id = ? AND day_utc = ?",
                        listOf(nextTaskSteps, nextDailySteps, taskId, day),
                    )
                    if (taskStepOverflow) markOverflowFlag(this, taskOverflowKey(taskId))
                    if (dailyStepOverflow) markOverflowFlag(this, dailyOverflowKey(day))
                }
                budgetSnapshot(this, taskId, day)
            }
        }.getOrNull()
        if (reservedSnapshot == null) {
            return GuardResult(false, haltReason = TerminalHaltReason.BUDGET_EXHAUSTED, detail = "budget exhausted before invocation")
        }
        publishSnapshot(reservedSnapshot)

        val remaining = deadlineNanos - clock.monotonicNanos()
        if (remaining <= 0) {
            return GuardResult(false, haltReason = TerminalHaltReason.BUDGET_EXHAUSTED, detail = "deadline expired")
        }
        val future = sharedExecutor.submit(Callable { backend.invoke(surface, prompt, deadlineNanos) })
        return try {
            val response = future.get(remaining, TimeUnit.NANOSECONDS)
            if (!response.usage.isExactAndNonNegative()) {
                GuardResult(false, haltReason = TerminalHaltReason.USAGE_MISSING_REFUSED, invokeCount = 1, detail = "usage missing, negative, or inconsistent")
            } else {
                val usage = response.usage.totalTokens
                    ?: return GuardResult(false, haltReason = TerminalHaltReason.USAGE_MISSING_REFUSED, invokeCount = 1)
                val accounting = settleTokens(taskId, day, usage)
                    ?: return GuardResult(false, haltReason = TerminalHaltReason.BUDGET_EXHAUSTED, invokeCount = 1, detail = "accounting failed", usage = response.usage)
                if (accounting.taskOverflowed || accounting.dailyOverflowed ||
                    accounting.taskTokens > taskTokenLimit || accounting.dailyTokens > dailyTokenLimit
                ) {
                    GuardResult(false, haltReason = TerminalHaltReason.BUDGET_EXHAUSTED, invokeCount = 1, detail = "token budget exhausted", usage = response.usage)
                } else {
                    GuardResult(true, response, invokeCount = 1)
                }
            }
        } catch (e: Exception) {
            val causes = generateSequence<Throwable>(e) { it.cause }.toList()
            val refusedWithUsage = causes.filterIsInstance<RefusedResponseWithUsageException>().firstOrNull()
            val timedOut = causes.any { it is TimeoutException || it is SocketTimeoutException }
            if (refusedWithUsage != null && refusedWithUsage.usage.isExactAndNonNegative()) {
                val totalUsage = refusedWithUsage.usage.totalTokens
                if (totalUsage != null) {
                    val accounting = settleTokens(taskId, day, totalUsage)
                    val budgetFailure = when {
                        accounting == null -> "accounting failed"
                        accounting.taskOverflowed || accounting.dailyOverflowed ||
                            accounting.taskTokens > taskTokenLimit || accounting.dailyTokens > dailyTokenLimit ->
                            "token budget exhausted"
                        else -> null
                    }
                    return GuardResult(
                        accepted = false,
                        haltReason = if (budgetFailure != null || timedOut) TerminalHaltReason.BUDGET_EXHAUSTED
                            else TerminalHaltReason.USAGE_MISSING_REFUSED,
                        invokeCount = 1,
                        detail = budgetFailure ?: if (timedOut) "slow brain timeout"
                            else refusedWithUsage.message ?: "truncated response refused",
                        usage = refusedWithUsage.usage,
                    )
                }
            }
            if (timedOut) {
                GuardResult(false, haltReason = TerminalHaltReason.BUDGET_EXHAUSTED, invokeCount = 1, detail = "slow brain timeout")
            } else {
                GuardResult(false, haltReason = TerminalHaltReason.USAGE_MISSING_REFUSED, invokeCount = 1, detail = e.message)
            }
        } finally {
            future.cancel(true)
        }
    }

    private fun settleTokens(taskId: String, day: String, usage: Long): BudgetSnapshot? {
        val accounting = runCatching {
            store.transaction {
                initializeTable(this)
                val row = query(
                    "SELECT task_tokens, daily_tokens FROM v2_budget WHERE task_id = ? AND day_utc = ?",
                    listOf(taskId, day),
                ).singleOrNull()
                if (row != null) {
                    val (nextTaskTokens, taskRowOverflow) = saturatingAdd(number(row["task_tokens"]), usage)
                    val (nextDailyTokens, dailyRowOverflow) = saturatingAdd(number(row["daily_tokens"]), usage)
                    execute(
                        "UPDATE v2_budget SET task_tokens = ?, daily_tokens = ? WHERE task_id = ? AND day_utc = ?",
                        listOf(nextTaskTokens, nextDailyTokens, taskId, day),
                    )
                    if (taskRowOverflow) markOverflowFlag(this, taskOverflowKey(taskId))
                    if (dailyRowOverflow) markOverflowFlag(this, dailyOverflowKey(day))
                }
                val snap = budgetSnapshot(this, taskId, day)
                if (snap.taskOverflowed) markOverflowFlag(this, taskOverflowKey(taskId))
                if (snap.dailyOverflowed) markOverflowFlag(this, dailyOverflowKey(day))
                snap
            }
        }.getOrNull() ?: return null
        publishSnapshot(accounting)
        return accounting
    }

    fun invokeOnce(taskId: String, surface: ObservedSurface, prompt: String, backend: SlowBrainBackend): GuardResult =
        invokeWithBudget(taskId, surface, prompt, backend)

    private fun budgetSnapshot(tx: SqliteTransaction, taskId: String, dayUtc: String): BudgetSnapshot {
        var taskTokens = 0L
        var taskSteps = 0L
        var taskOverflowed = hasOverflowFlag(tx, taskOverflowKey(taskId))
        for (row in tx.query("SELECT task_tokens, task_steps FROM v2_budget WHERE task_id = ?", listOf(taskId))) {
            val (nextTokens, overflowTok) = saturatingAdd(taskTokens, number(row["task_tokens"]))
            val (nextSteps, overflowSteps) = saturatingAdd(taskSteps, number(row["task_steps"]))
            taskTokens = nextTokens
            taskSteps = nextSteps
            if (overflowTok || overflowSteps) taskOverflowed = true
        }
        var dailyTokens = 0L
        var dailySteps = 0L
        var dailyOverflowed = hasOverflowFlag(tx, dailyOverflowKey(dayUtc))
        for (row in tx.query("SELECT daily_tokens, daily_steps FROM v2_budget WHERE day_utc = ?", listOf(dayUtc))) {
            val (nextTokens, overflowTok) = saturatingAdd(dailyTokens, number(row["daily_tokens"]))
            val (nextSteps, overflowSteps) = saturatingAdd(dailySteps, number(row["daily_steps"]))
            dailyTokens = nextTokens
            dailySteps = nextSteps
            if (overflowTok || overflowSteps) dailyOverflowed = true
        }
        return BudgetSnapshot(
            taskId = taskId,
            dayUtc = dayUtc,
            taskTokens = taskTokens,
            taskSteps = taskSteps,
            dailyTokens = dailyTokens,
            dailySteps = dailySteps,
            taskOverflowed = taskOverflowed,
            dailyOverflowed = dailyOverflowed,
        )
    }

    private fun initializeTable(tx: SqliteTransaction) {
        tx.execute(
            "CREATE TABLE IF NOT EXISTS v2_budget (task_id TEXT NOT NULL, day_utc TEXT NOT NULL, task_tokens INTEGER NOT NULL, task_steps INTEGER NOT NULL, daily_tokens INTEGER NOT NULL, daily_steps INTEGER NOT NULL, PRIMARY KEY(task_id, day_utc))",
        )
        tx.execute(
            "CREATE INDEX IF NOT EXISTS idx_v2_budget_day_utc ON v2_budget(day_utc)",
        )
        tx.execute(
            "CREATE TABLE IF NOT EXISTS v2_budget_flags (scope_key TEXT PRIMARY KEY, exhausted INTEGER NOT NULL)",
        )
    }

    private fun markOverflowFlag(tx: SqliteTransaction, scopeKey: String) {
        tx.execute(
            "INSERT INTO v2_budget_flags(scope_key, exhausted) VALUES(?, 1) ON CONFLICT(scope_key) DO UPDATE SET exhausted = 1",
            listOf(scopeKey),
        )
    }

    private fun hasOverflowFlag(tx: SqliteTransaction, scopeKey: String): Boolean =
        tx.query("SELECT exhausted FROM v2_budget_flags WHERE scope_key = ?", listOf(scopeKey))
            .singleOrNull()?.let { number(it["exhausted"]) != 0L } == true

    private fun taskOverflowKey(taskId: String) = "task:$taskId"

    private fun dailyOverflowKey(dayUtc: String) = "daily:$dayUtc"

    private fun saturatingAdd(current: Long, delta: Long): Pair<Long, Boolean> {
        val safeCurrent = current.coerceAtLeast(0L)
        val safeDelta = delta.coerceAtLeast(0L)
        return if (safeDelta > Long.MAX_VALUE - safeCurrent) {
            Long.MAX_VALUE to true
        } else {
            (safeCurrent + safeDelta) to false
        }
    }

    private fun number(value: Any?): Long = when (value) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: 0L
        else -> 0L
    }

    private companion object {
        private val sharedExecutor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "v2-slow-brain").apply { isDaemon = true }
        }
    }
}
