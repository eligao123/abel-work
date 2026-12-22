package org.mobileagent.v2.app.quant

/**
 * Pure Kotlin static precheck, numeric metrics gate, and unified line diff formatter
 * for AI-generated Rhai strategy candidates. Runs before JNI entry to fail closed early.
 */
object RhaiCandidateGuard {
    const val DEFAULT_MAX_BYTES: Int = 32 * 1024
    const val MAX_SANDBOX_OPS: Long = 500_000L
    private const val MAX_SIGNAL_ABS: Double = 1.0e9
    private val HEX_SHA256 = Regex("^[0-9a-f]{64}$")

    private val FORBIDDEN_PATTERNS: List<Pair<String, Regex>> = listOf(
        "FORBIDDEN_EVAL" to Regex("(?i)(?<![A-Za-z0-9_])eval\\s*\\("),
        "FORBIDDEN_IMPORT" to Regex("(?i)(?<![A-Za-z0-9_])import\\s+"),
        "FORBIDDEN_EXPORT" to Regex("(?i)(?<![A-Za-z0-9_])export\\s+"),
        "FORBIDDEN_OPEN_FILE" to Regex("(?i)(?<![A-Za-z0-9_])open_file(?![A-Za-z0-9_])"),
        "FORBIDDEN_STD_NAMESPACE" to Regex("std::"),
        "FORBIDDEN_HTTP_SCHEME" to Regex("(?i)https?://"),
        "FORBIDDEN_FILE_SCHEME" to Regex("(?i)file://"),
        "FORBIDDEN_PRINT" to Regex("(?i)(?<![A-Za-z0-9_])(?:print|debug)\\s*\\("),
        "FORBIDDEN_PROCESS_EXEC" to Regex("(?i)(?:Runtime\\.getRuntime|ProcessBuilder|std::process|std::fs)"),
    )

    data class GuardCheckResult(
        val accepted: Boolean,
        val reasonCode: String? = null,
        val detail: String? = null,
    )

    fun precheck(script: String, maxBytes: Int = DEFAULT_MAX_BYTES): GuardCheckResult {
        require(maxBytes > 0) { "maxBytes must be positive" }
        if (script.isBlank()) {
            return GuardCheckResult(false, "EMPTY_SCRIPT", "候选 Rhai 脚本为空")
        }
        if ('\u0000' in script) {
            return GuardCheckResult(false, "NULL_BYTE_DETECTED", "候选脚本包含非法空字符 (\\u0000)")
        }
        val byteLen = script.toByteArray(Charsets.UTF_8).size
        if (byteLen > maxBytes) {
            return GuardCheckResult(
                accepted = false,
                reasonCode = "SCRIPT_TOO_LARGE",
                detail = "候选脚本大小 $byteLen B 超过上限 $maxBytes B",
            )
        }
        for ((code, pattern) in FORBIDDEN_PATTERNS) {
            if (pattern.containsMatchIn(script)) {
                return GuardCheckResult(
                    accepted = false,
                    reasonCode = code,
                    detail = "命中静态门禁禁用模式 ($code)",
                )
            }
        }
        return GuardCheckResult(accepted = true)
    }

    fun validateSandboxMetrics(
        sandbox: QuantSandboxResult,
        backtest: QuantBacktestResult? = null,
    ): GuardCheckResult {
        if (!sandbox.signal.isFinite()) {
            return GuardCheckResult(false, "NON_FINITE_SIGNAL", "沙盒返回信号非有限数值 (NaN/Infinite)")
        }
        if (kotlin.math.abs(sandbox.signal) > MAX_SIGNAL_ABS) {
            return GuardCheckResult(false, "SIGNAL_OUT_OF_RANGE", "沙盒返回信号超出合理数值范围")
        }
        if (sandbox.opsUsed <= 0L || sandbox.opsUsed > MAX_SANDBOX_OPS) {
            return GuardCheckResult(
                accepted = false,
                reasonCode = "OPS_OUT_OF_RANGE",
                detail = "沙盒操作数 opsUsed=${sandbox.opsUsed} 超出合法区间 [1, $MAX_SANDBOX_OPS]",
            )
        }
        if (sandbox.elapsedMicros < 0L) {
            return GuardCheckResult(false, "NEGATIVE_ELAPSED", "沙盒耗时异常为负值")
        }
        if (!HEX_SHA256.matches(sandbox.paritySha256)) {
            return GuardCheckResult(false, "INVALID_SANDBOX_DIGEST", "沙盒 parity_sha256 格式非法")
        }

        if (backtest != null) {
            val finiteValues = listOf(
                "totalReturnPct" to backtest.totalReturnPct,
                "maxDrawdownPct" to backtest.maxDrawdownPct,
                "sharpeRatio" to backtest.sharpeRatio,
                "winRatePct" to backtest.winRatePct,
                "finalEquityYuan" to backtest.finalEquityYuan,
                "totalCommissionYuan" to backtest.totalCommissionYuan,
            )
            for ((name, value) in finiteValues) {
                if (!value.isFinite()) {
                    return GuardCheckResult(
                        accepted = false,
                        reasonCode = "NON_FINITE_BACKTEST_METRIC",
                        detail = "回测指标 $name 非有限数值 (NaN/Infinite)",
                    )
                }
            }
            if (backtest.maxDrawdownPct < 0.0 || backtest.maxDrawdownPct > 100.0) {
                return GuardCheckResult(false, "INVALID_DRAWDOWN", "最大回撤超出 [0, 100] 区间")
            }
            if (backtest.winRatePct < 0.0 || backtest.winRatePct > 100.0) {
                return GuardCheckResult(false, "INVALID_WIN_RATE", "胜率超出 [0, 100] 区间")
            }
            if (backtest.finalEquityYuan < 0.0 || backtest.barsEvaluated <= 0) {
                return GuardCheckResult(false, "INVALID_BACKTEST_BOUNDS", "回测终值净值或评估 K 线数非法")
            }
            if (!HEX_SHA256.matches(backtest.paritySha256)) {
                return GuardCheckResult(false, "INVALID_BACKTEST_DIGEST", "回测 parity_sha256 格式非法")
            }
        }
        return GuardCheckResult(accepted = true)
    }
}

data class StrategyDiff(
    val addedLines: Int,
    val removedLines: Int,
    val unchangedLines: Int,
    val hasChanges: Boolean,
    val unifiedText: String,
)

/** Deterministic LCS-based unified line diff formatter for UI preview and audit clarity. */
object LineDiffFormatter {
    private const val MAX_DP_LINES = 400

    fun diff(
        beforeScript: String,
        afterScript: String,
        beforeLabel: String = "active.rhai",
        afterLabel: String = "candidate.rhai",
    ): StrategyDiff {
        val beforeLines = splitNormalizedLines(beforeScript)
        val afterLines = splitNormalizedLines(afterScript)

        if (beforeLines == afterLines) {
            return StrategyDiff(
                addedLines = 0,
                removedLines = 0,
                unchangedLines = beforeLines.size,
                hasChanges = false,
                unifiedText = "--- $beforeLabel\n+++ $afterLabel\n(无行级变更)",
            )
        }

        val ops = if (beforeLines.size <= MAX_DP_LINES && afterLines.size <= MAX_DP_LINES) {
            lcsDiff(beforeLines, afterLines)
        } else {
            fallbackPrefixSuffixDiff(beforeLines, afterLines)
        }

        var added = 0
        var removed = 0
        var unchanged = 0
        val body = StringBuilder()
        body.append("--- ").append(beforeLabel).append('\n')
        body.append("+++ ").append(afterLabel).append('\n')
        body.append("@@ -1,").append(beforeLines.size).append(" +1,").append(afterLines.size).append(" @@\n")
        for (op in ops) {
            when (op.kind) {
                DiffOpKind.KEEP -> {
                    unchanged++
                    body.append(' ').append(op.line).append('\n')
                }
                DiffOpKind.DELETE -> {
                    removed++
                    body.append('-').append(op.line).append('\n')
                }
                DiffOpKind.INSERT -> {
                    added++
                    body.append('+').append(op.line).append('\n')
                }
            }
        }
        return StrategyDiff(
            addedLines = added,
            removedLines = removed,
            unchangedLines = unchanged,
            hasChanges = added > 0 || removed > 0,
            unifiedText = body.toString().trimEnd('\n'),
        )
    }

    private enum class DiffOpKind { KEEP, DELETE, INSERT }
    private data class DiffOp(val kind: DiffOpKind, val line: String)

    private fun splitNormalizedLines(text: String): List<String> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')
        return if (normalized.isEmpty()) emptyList() else normalized.split('\n')
    }

    private fun lcsDiff(a: List<String>, b: List<String>): List<DiffOp> {
        val n = a.size
        val m = b.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i][j] = if (a[i] == b[j]) {
                    dp[i + 1][j + 1] + 1
                } else {
                    maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
        }
        val ops = mutableListOf<DiffOp>()
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                a[i] == b[j] -> {
                    ops.add(DiffOp(DiffOpKind.KEEP, a[i]))
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> {
                    ops.add(DiffOp(DiffOpKind.DELETE, a[i]))
                    i++
                }
                else -> {
                    ops.add(DiffOp(DiffOpKind.INSERT, b[j]))
                    j++
                }
            }
        }
        while (i < n) ops.add(DiffOp(DiffOpKind.DELETE, a[i++]))
        while (j < m) ops.add(DiffOp(DiffOpKind.INSERT, b[j++]))
        return ops
    }

    private fun fallbackPrefixSuffixDiff(a: List<String>, b: List<String>): List<DiffOp> {
        var prefix = 0
        val minLen = minOf(a.size, b.size)
        while (prefix < minLen && a[prefix] == b[prefix]) prefix++
        var suffix = 0
        while (suffix < minLen - prefix && a[a.size - 1 - suffix] == b[b.size - 1 - suffix]) suffix++

        val ops = mutableListOf<DiffOp>()
        for (i in 0 until prefix) ops.add(DiffOp(DiffOpKind.KEEP, a[i]))
        for (i in prefix until (a.size - suffix)) ops.add(DiffOp(DiffOpKind.DELETE, a[i]))
        for (j in prefix until (b.size - suffix)) ops.add(DiffOp(DiffOpKind.INSERT, b[j]))
        for (i in (a.size - suffix) until a.size) ops.add(DiffOp(DiffOpKind.KEEP, a[i]))
        return ops
    }
}
