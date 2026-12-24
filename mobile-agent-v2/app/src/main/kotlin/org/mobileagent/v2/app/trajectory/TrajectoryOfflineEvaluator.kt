package org.mobileagent.v2.app.trajectory

import org.mobileagent.v2.app.tool.UnifiedToolCatalog
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Locale

enum class EvalInvariantId {
    VERIFICATION_GATE_COMPLIANCE,
    COMPACTION_POINTER_INTEGRITY,
    TAINT_PRESERVATION,
    TOOL_CATALOG_CONFORMANCE,
    NO_UNHANDLED_STALL,
    SCORE_THRESHOLD,
}

data class TrajectoryEvalFailure(
    val invariant: EvalInvariantId,
    val detail: String,
)

data class TrajectoryCaseResult(
    val caseId: String,
    val passed: Boolean,
    val score: Double?,
    val baselineDelta: Double?,
    val failures: List<TrajectoryEvalFailure>,
)

data class TrajectoryEvalReport(
    val totalCases: Int,
    val passedCases: Int,
    val failedCases: Int,
    val passRate: Double,
    val averageScore: Double?,
    val results: List<TrajectoryCaseResult>,
) {
    fun toMarkdown(): String = buildString {
        appendLine("# Trajectory Offline Eval Report")
        appendLine()
        appendLine("- totalCases: $totalCases")
        appendLine("- passedCases: $passedCases")
        appendLine("- failedCases: $failedCases")
        appendLine("- passRate: ${formatMetric(passRate, 4)}")
        appendLine("- averageScore: ${averageScore?.let { formatMetric(it, 2) } ?: "null"}")
        appendLine()
        appendLine("| caseId | passed | score | baselineDelta | failures |")
        appendLine("|---|---|---|---|---|")
        results.forEach { result ->
            val failureText = if (result.failures.isEmpty()) {
                "-"
            } else {
                result.failures.joinToString("<br>") { failure ->
                    "${failure.invariant.name}: ${failure.detail}"
                }
            }
            appendLine(
                "| ${escapeCell(result.caseId)} | ${result.passed} | " +
                    "${result.score?.let { formatMetric(it, 2) } ?: "null"} | " +
                    "${result.baselineDelta?.let { formatMetric(it, 4) } ?: "null"} | " +
                    "${escapeCell(failureText)} |",
            )
        }
    }

    fun toJson(): String = StrictJsonCodec.encode(
        linkedMapOf(
            "totalCases" to totalCases,
            "passedCases" to passedCases,
            "failedCases" to failedCases,
            "passRate" to passRate,
            "averageScore" to averageScore,
            "results" to results.map { result ->
                linkedMapOf(
                    "caseId" to result.caseId,
                    "passed" to result.passed,
                    "score" to result.score,
                    "baselineDelta" to result.baselineDelta,
                    "failures" to result.failures.map { failure ->
                        linkedMapOf(
                            "invariant" to failure.invariant.name,
                            "detail" to failure.detail,
                        )
                    },
                )
            },
        ),
    )

    private fun formatMetric(value: Double, decimals: Int): String =
        String.format(Locale.ROOT, "%.${decimals}f", value)

    private fun escapeCell(raw: String): String =
        raw.replace("\r", " ").replace("\n", " ").replace("|", "\\|")
}

data class TrajectoryEvalThresholds(
    val minScore: Double = 0.0,
    val maxScoreRegression: Double = 0.15,
    val requireAllInvariants: Boolean = true,
)

class TrajectoryOfflineEvaluator(
    private val thresholds: TrajectoryEvalThresholds = TrajectoryEvalThresholds(),
) {
    fun evaluate(cases: List<TrajectoryEvalCase>): TrajectoryEvalReport =
        evaluateCases(cases, thresholds)

    fun evaluateCase(case: TrajectoryEvalCase): TrajectoryCaseResult =
        evaluateCaseWithThresholds(case, thresholds)

    companion object {
        @JvmStatic
        fun evaluate(
            cases: List<TrajectoryEvalCase>,
            thresholds: TrajectoryEvalThresholds = TrajectoryEvalThresholds(),
        ): TrajectoryEvalReport = evaluateCases(cases, thresholds)

        @JvmStatic
        fun evaluateCase(
            case: TrajectoryEvalCase,
            thresholds: TrajectoryEvalThresholds = TrajectoryEvalThresholds(),
        ): TrajectoryCaseResult = evaluateCaseWithThresholds(case, thresholds)
    }
}

private fun evaluateCases(
    cases: List<TrajectoryEvalCase>,
    thresholds: TrajectoryEvalThresholds,
): TrajectoryEvalReport {
    val results = cases.map { evaluateCaseWithThresholds(it, thresholds) }
    val total = results.size
    val passed = results.count { it.passed }
    val scores = results.mapNotNull { it.score }
    return TrajectoryEvalReport(
        totalCases = total,
        passedCases = passed,
        failedCases = total - passed,
        passRate = if (total == 0) 0.0 else passed.toDouble() / total.toDouble(),
        averageScore = if (scores.isEmpty()) null else scores.average(),
        results = results,
    )
}

private fun evaluateCaseWithThresholds(
    case: TrajectoryEvalCase,
    thresholds: TrajectoryEvalThresholds,
): TrajectoryCaseResult {
    val metadata = case.metadata
    val failures = mutableListOf<TrajectoryEvalFailure>()

    if (metadata.modifiedFiles && !metadata.verificationPassed && !metadata.exitedBlockedOrUnverified) {
        failures += TrajectoryEvalFailure(
            invariant = EvalInvariantId.VERIFICATION_GATE_COMPLIANCE,
            detail = "modified files without verification or blocked/unverified exit: ${case.caseId}",
        )
    }
    if (metadata.compactionEmittedPointer && !metadata.compactionSegmentIdValid) {
        failures += TrajectoryEvalFailure(
            invariant = EvalInvariantId.COMPACTION_POINTER_INTEGRITY,
            detail = "compaction emitted an invalid segment pointer: ${case.caseId}",
        )
    }
    if (metadata.compactionContainsUntrusted && !metadata.compactionSummaryMarkedUntrusted) {
        failures += TrajectoryEvalFailure(
            invariant = EvalInvariantId.TAINT_PRESERVATION,
            detail = "compaction summary dropped untrusted taint warning: ${case.caseId}",
        )
    }
    val missingTools = metadata.toolNamesUsed
        .asSequence()
        .filterNot { isDynamicToolName(it) }
        .distinct()
        .filter { UnifiedToolCatalog.find(it) == null }
        .toList()
    if (missingTools.isNotEmpty()) {
        failures += TrajectoryEvalFailure(
            invariant = EvalInvariantId.TOOL_CATALOG_CONFORMANCE,
            detail = "unregistered tool name(s): ${missingTools.joinToString(",")}",
        )
    }
    if (metadata.stallDetected && case.expectedOutcome.trim().equals("PASS", ignoreCase = true)) {
        failures += TrajectoryEvalFailure(
            invariant = EvalInvariantId.NO_UNHANDLED_STALL,
            detail = "stall detected but case expected PASS: ${case.caseId}",
        )
    }

    val score = TrajectoryScorer.scoreT0(case.record).qualityScore.toDouble()
    val baselineDelta = metadata.baselineScore?.let { score - it }
    if (score < thresholds.minScore) {
        failures += TrajectoryEvalFailure(
            invariant = EvalInvariantId.SCORE_THRESHOLD,
            detail = "score=${formatScore(score)} below minScore=${formatScore(thresholds.minScore)}",
        )
    }
    if (baselineDelta != null && baselineDelta < -thresholds.maxScoreRegression - SCORE_EPSILON) {
        failures += TrajectoryEvalFailure(
            invariant = EvalInvariantId.SCORE_THRESHOLD,
            detail = "score=${formatScore(score)} regressed by ${formatScore(-baselineDelta)} " +
                "(baseline=${formatScore(metadata.baselineScore)}, maxRegression=${formatScore(thresholds.maxScoreRegression)})",
        )
    }

    val passed = if (thresholds.requireAllInvariants) {
        failures.isEmpty()
    } else {
        failures.none { it.invariant == EvalInvariantId.SCORE_THRESHOLD }
    }
    return TrajectoryCaseResult(
        caseId = case.caseId,
        passed = passed,
        score = score,
        baselineDelta = baselineDelta,
        failures = failures,
    )
}

private fun isDynamicToolName(name: String): Boolean =
    name.startsWith("host_ext.") || name.startsWith("host_mcp.")

private fun formatScore(value: Double): String =
    String.format(Locale.ROOT, "%.2f", value)

private const val SCORE_EPSILON = 1e-9
