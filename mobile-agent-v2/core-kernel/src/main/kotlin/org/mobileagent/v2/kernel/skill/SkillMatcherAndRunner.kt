package org.mobileagent.v2.kernel.skill

import org.mobileagent.v2.spi.skill.AssertionEvaluation
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.CapabilityDriver
import org.mobileagent.v2.spi.skill.CapabilityExecutionResult
import org.mobileagent.v2.spi.skill.MismatchAction
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGateDecision
import org.mobileagent.v2.spi.skill.SkillGateVerdict
import org.mobileagent.v2.spi.skill.SkillRegistryPort
import org.mobileagent.v2.spi.skill.SkillRiskGatePort
import org.mobileagent.v2.spi.skill.SkillSpec
import java.util.Locale

/** Zero-token skill matching query derived from user intent and active capability set. */
data class SkillMatchRequest(
    val userIntent: String,
    val domainHint: SkillDomain? = null,
    val contextHints: Set<String> = emptySet(),
    val availableCapabilities: Set<String> = emptySet(),
)

/** Ranked candidate returned by zero-token lexical/context pre-filtering. */
data class SkillMatchCandidate(
    val spec: SkillSpec,
    val score: Int,
    val matchedTokens: List<String>,
)

/** Terminal or suspended outcome of running an L2 skill skeleton. */
enum class SkillRunStatus {
    COMPLETED,
    SUSPENDED_FOR_L2_APPROVAL,
    DENIED_BY_GATE,
    DEGRADED_TO_PLANNER,
    HALTED_FOR_USER,
    INVALID_SLOTS,
    SKILL_REJECTED,
}

/** Per-step audit trace emitted during skeleton execution. */
data class StepExecutionOutcome(
    val stepId: String,
    val capability: String,
    val gateDecision: SkillGateDecision,
    val executed: Boolean,
    val executionResult: CapabilityExecutionResult? = null,
    val assertionEvaluation: AssertionEvaluation? = null,
    val skippedAndMarked: Boolean = false,
)

/** Structured execution result returned by [SkillMatcherAndRunner.runSkeleton]. */
data class SkillRunResult(
    val skillId: String,
    val status: SkillRunStatus,
    val stepOutcomes: List<StepExecutionOutcome> = emptyList(),
    val pendingL2Call: CapabilityCall? = null,
    val pendingL2Decision: SkillGateDecision? = null,
    val skippedStepIds: List<String> = emptyList(),
    val detail: String = "",
)

/**
 * Zero-token skill matcher, Tier 1/2 tail disclosure facade, and gate-enforced L2 skeleton runner.
 *
 * Every skeleton step MUST pass through [riskGate] synchronously before any [CapabilityDriver]
 * executes; `DENY` or `REQUIRE_L2_APPROVAL` halts/suspends immediately without bypassing the gate.
 */
class SkillMatcherAndRunner(
    private val registry: SkillRegistryPort,
    private val drivers: List<CapabilityDriver>,
    private val riskGate: SkillRiskGatePort,
    private val promptFreezeBuilder: SkillPromptFreezeBuilder = SkillPromptFreezeBuilder(registry),
    private val validator: SkillValidator = SkillValidator(),
) {

    /**
     * Zero-token deterministic matcher across all active/stale trusted skills whose capabilities
     * and `fallbackFor` visibility conditions are satisfied.
     */
    fun match(
        request: SkillMatchRequest,
        limit: Int = DEFAULT_MATCH_LIMIT,
    ): List<SkillMatchCandidate> {
        if (limit <= 0) return emptyList()
        val lowerIntent = request.userIntent.lowercase(Locale.ROOT)
        val normalizedHints = request.contextHints.map { it.lowercase(Locale.ROOT) }.toSet()
        val intentTokens = lowerIntent.split(TOKEN_SPLIT_REGEX).filter { it.length >= 2 }.toSet()

        val candidates = mutableListOf<SkillMatchCandidate>()
        for (spec in registry.listSkills()) {
            if (!promptFreezeBuilder.isVisibleForCapabilities(spec, request.availableCapabilities)) {
                continue
            }
            var score = 0
            val matched = mutableListOf<String>()

            for (kw in spec.tier0.triggerKeywords) {
                val norm = kw.trim().lowercase(Locale.ROOT)
                if (norm.isNotEmpty() && lowerIntent.contains(norm)) {
                    score += KEYWORD_WEIGHT
                    matched += kw
                }
            }
            for (hint in spec.tier0.contextHints) {
                val norm = hint.trim().lowercase(Locale.ROOT)
                if (norm.isNotEmpty() && norm in normalizedHints) {
                    score += CONTEXT_HINT_WEIGHT
                    matched += "hint:$hint"
                }
            }
            if (request.domainHint != null && request.domainHint == spec.tier0.domain) {
                score += DOMAIN_WEIGHT
                matched += "domain:${spec.tier0.domain.name}"
            }
            val titleSummaryLower = "${spec.tier0.title} ${spec.tier0.summary}".lowercase(Locale.ROOT)
            for (tok in intentTokens) {
                if (titleSummaryLower.contains(tok)) {
                    score += TOKEN_OVERLAP_WEIGHT
                    matched += tok
                }
            }

            if (score > 0) {
                candidates += SkillMatchCandidate(
                    spec = spec,
                    score = score,
                    matchedTokens = matched.distinct(),
                )
            }
        }
        return candidates
            .sortedWith(compareByDescending<SkillMatchCandidate> { it.score }.thenBy { it.spec.skillId })
            .take(limit)
    }

    /** Tail-only Tier 1 disclosure (never mutates any frozen System Prompt prefix). */
    fun discloseTier1(skillId: String): Tier1DisclosureResult =
        promptFreezeBuilder.viewSkillTier1(skillId)

    /** Tail-only Tier 2 attachment disclosure (<= 8 KB, never mutates any frozen prefix). */
    fun discloseTier2(skillId: String, refId: String): Tier2AttachmentResult =
        promptFreezeBuilder.viewAttachmentTier2(skillId, refId)

    /**
     * Executes an L2 skill skeleton step-by-step with mandatory [SkillRiskGatePort] interception,
     * sensitive slot isolation, driver assertion checks, and deterministic `on_mismatch` routing.
     */
    fun runSkeleton(
        skillId: String,
        slotValues: Map<String, String> = emptyMap(),
        nowEpochMs: Long = 0L,
    ): SkillRunResult {
        val spec = registry.getSkill(skillId)
            ?: return SkillRunResult(
                skillId = skillId,
                status = SkillRunStatus.SKILL_REJECTED,
                detail = "Skill '$skillId' not found",
            )
        if (!validator.isEligibleForActiveCatalog(spec)) {
            val validation = validator.validateSkill(spec, requireActiveEligible = true)
            val reason = validation.errors.firstOrNull()?.let { "${it.code}: ${it.message}" }
                ?: "Skill '$skillId' is not eligible for execution (lifecycle=${spec.governance.lifecycle})"
            return SkillRunResult(
                skillId = skillId,
                status = SkillRunStatus.SKILL_REJECTED,
                detail = reason,
            )
        }

        val resolvedSlots = resolveSlots(spec, slotValues)
            ?: return SkillRunResult(
                skillId = skillId,
                status = SkillRunStatus.INVALID_SLOTS,
                detail = "Missing required slot or forbidden default on sensitive slot",
            )

        val outcomes = mutableListOf<StepExecutionOutcome>()
        val skippedIds = mutableListOf<String>()
        var mismatchCountInRun = 0

        for ((index, step) in spec.tier1.skeleton.withIndex()) {
            val substitutedArgs = step.arguments.mapValues { (_, rawValue) ->
                substituteSlots(rawValue, resolvedSlots)
            }
            val call = CapabilityCall(
                callId = "${spec.skillId}:${step.stepId}:$index",
                domain = step.domain,
                capability = step.capability,
                arguments = substitutedArgs,
                declaredRisk = step.declaredRisk,
                skillId = spec.skillId,
                stepId = step.stepId,
            )

            // Mandatory cross-cutting gate check BEFORE touching any driver.
            val gateDecision = riskGate.check(call)
            when (gateDecision.verdict) {
                SkillGateVerdict.DENY -> {
                    outcomes += StepExecutionOutcome(
                        stepId = step.stepId,
                        capability = step.capability,
                        gateDecision = gateDecision,
                        executed = false,
                    )
                    return SkillRunResult(
                        skillId = spec.skillId,
                        status = SkillRunStatus.DENIED_BY_GATE,
                        stepOutcomes = outcomes,
                        skippedStepIds = skippedIds,
                        detail = "Gate denied step '${step.stepId}': ${gateDecision.reasonCode} - ${gateDecision.detail}",
                    )
                }
                SkillGateVerdict.REQUIRE_L2_APPROVAL -> {
                    outcomes += StepExecutionOutcome(
                        stepId = step.stepId,
                        capability = step.capability,
                        gateDecision = gateDecision,
                        executed = false,
                    )
                    return SkillRunResult(
                        skillId = spec.skillId,
                        status = SkillRunStatus.SUSPENDED_FOR_L2_APPROVAL,
                        stepOutcomes = outcomes,
                        pendingL2Call = call,
                        pendingL2Decision = gateDecision,
                        skippedStepIds = skippedIds,
                        detail = "Step '${step.stepId}' requires L2 human approval: ${gateDecision.reasonCode}",
                    )
                }
                SkillGateVerdict.ALLOW -> Unit
            }

            val driver = drivers.firstOrNull {
                it.domain == step.domain && step.capability in it.supportedCapabilities
            }
            if (driver == null) {
                val missingEval = AssertionEvaluation(
                    passed = false,
                    detail = "No driver registered for ${step.domain.name}.${step.capability}",
                )
                mismatchCountInRun += 1
                val skipped = step.onMismatch == MismatchAction.SKIP_AND_MARK
                outcomes += StepExecutionOutcome(
                    stepId = step.stepId,
                    capability = step.capability,
                    gateDecision = gateDecision,
                    executed = false,
                    assertionEvaluation = missingEval,
                    skippedAndMarked = skipped,
                )
                when (step.onMismatch) {
                    MismatchAction.SKIP_AND_MARK -> {
                        skippedIds += step.stepId
                        continue
                    }
                    MismatchAction.DEGRADE_TO_PLANNER -> {
                        recordTelemetry(spec, succeeded = false, addedMismatches = mismatchCountInRun, nowEpochMs = nowEpochMs)
                        return SkillRunResult(
                            skillId = spec.skillId,
                            status = SkillRunStatus.DEGRADED_TO_PLANNER,
                            stepOutcomes = outcomes,
                            skippedStepIds = skippedIds,
                            detail = missingEval.detail,
                        )
                    }
                    MismatchAction.HALT_FOR_USER -> {
                        recordTelemetry(spec, succeeded = false, addedMismatches = mismatchCountInRun, nowEpochMs = nowEpochMs)
                        return SkillRunResult(
                            skillId = spec.skillId,
                            status = SkillRunStatus.HALTED_FOR_USER,
                            stepOutcomes = outcomes,
                            skippedStepIds = skippedIds,
                            detail = missingEval.detail,
                        )
                    }
                }
            }

            val execResult = driver.execute(call)
            val assertionEval = if (step.assertion != null) {
                driver.evaluateAssertion(step.assertion!!, call, execResult)
            } else {
                AssertionEvaluation(
                    passed = execResult.success,
                    detail = if (execResult.success) "OK" else execResult.errorCode ?: "EXECUTION_FAILED",
                )
            }

            if (assertionEval.passed) {
                outcomes += StepExecutionOutcome(
                    stepId = step.stepId,
                    capability = step.capability,
                    gateDecision = gateDecision,
                    executed = true,
                    executionResult = execResult,
                    assertionEvaluation = assertionEval,
                )
                continue
            }

            // Assertion mismatch -> strictly route per step.onMismatch and accumulate consecutiveMismatches
            mismatchCountInRun += 1
            when (step.onMismatch) {
                MismatchAction.SKIP_AND_MARK -> {
                    skippedIds += step.stepId
                    outcomes += StepExecutionOutcome(
                        stepId = step.stepId,
                        capability = step.capability,
                        gateDecision = gateDecision,
                        executed = true,
                        executionResult = execResult,
                        assertionEvaluation = assertionEval,
                        skippedAndMarked = true,
                    )
                }
                MismatchAction.DEGRADE_TO_PLANNER -> {
                    outcomes += StepExecutionOutcome(
                        stepId = step.stepId,
                        capability = step.capability,
                        gateDecision = gateDecision,
                        executed = true,
                        executionResult = execResult,
                        assertionEvaluation = assertionEval,
                    )
                    recordTelemetry(spec, succeeded = false, addedMismatches = mismatchCountInRun, nowEpochMs = nowEpochMs)
                    return SkillRunResult(
                        skillId = spec.skillId,
                        status = SkillRunStatus.DEGRADED_TO_PLANNER,
                        stepOutcomes = outcomes,
                        skippedStepIds = skippedIds,
                        detail = "Step '${step.stepId}' assertion mismatch (${assertionEval.detail}); degraded to planner",
                    )
                }
                MismatchAction.HALT_FOR_USER -> {
                    outcomes += StepExecutionOutcome(
                        stepId = step.stepId,
                        capability = step.capability,
                        gateDecision = gateDecision,
                        executed = true,
                        executionResult = execResult,
                        assertionEvaluation = assertionEval,
                    )
                    recordTelemetry(spec, succeeded = false, addedMismatches = mismatchCountInRun, nowEpochMs = nowEpochMs)
                    return SkillRunResult(
                        skillId = spec.skillId,
                        status = SkillRunStatus.HALTED_FOR_USER,
                        stepOutcomes = outcomes,
                        skippedStepIds = skippedIds,
                        detail = "Step '${step.stepId}' assertion mismatch (${assertionEval.detail}); halted for user",
                    )
                }
            }
        }

        val runSucceeded = mismatchCountInRun == 0
        recordTelemetry(spec, succeeded = runSucceeded, addedMismatches = mismatchCountInRun, nowEpochMs = nowEpochMs)
        return SkillRunResult(
            skillId = spec.skillId,
            status = SkillRunStatus.COMPLETED,
            stepOutcomes = outcomes,
            skippedStepIds = skippedIds,
            detail = if (skippedIds.isEmpty()) "Completed" else "Completed with skipped steps: ${skippedIds.joinToString(",")}",
        )
    }

    private fun resolveSlots(
        spec: SkillSpec,
        provided: Map<String, String>,
    ): Map<String, String>? {
        val resolved = linkedMapOf<String, String>()
        for (slot in spec.tier1.slots) {
            if (slot.sensitive) {
                // Sensitive slots must never read defaults or persist values.
                if (slot.defaultValue != null) return null
                val transientValue = provided[slot.name]
                if (transientValue.isNullOrBlank()) {
                    if (slot.required) return null
                } else {
                    resolved[slot.name] = transientValue
                }
            } else {
                val value = provided[slot.name]?.takeIf { it.isNotBlank() } ?: slot.defaultValue
                if (value.isNullOrBlank()) {
                    if (slot.required) return null
                } else {
                    resolved[slot.name] = value
                }
            }
        }
        return resolved
    }

    private fun substituteSlots(template: String, slots: Map<String, String>): String {
        var result = template
        for ((key, value) in slots) {
            result = result.replace("{{$key}}", value)
        }
        return result
    }

    private fun recordTelemetry(
        spec: SkillSpec,
        succeeded: Boolean,
        addedMismatches: Int,
        nowEpochMs: Long,
    ) {
        val latest = registry.getSkill(spec.skillId) ?: spec
        val prev = latest.telemetry
        val nextConsecutive = if (succeeded && addedMismatches == 0) {
            0
        } else {
            prev.consecutiveMismatches + addedMismatches.coerceAtLeast(1)
        }
        val nextRecent = (prev.recentOutcomes + succeeded).takeLast(RECENT_OUTCOME_WINDOW)
        val updated = latest.copy(
            governance = latest.governance.copy(
                lastUsedEpochMs = if (nowEpochMs > 0L) nowEpochMs else latest.governance.lastUsedEpochMs,
            ),
            telemetry = prev.copy(
                totalRuns = prev.totalRuns + 1,
                consecutiveMismatches = nextConsecutive,
                recentOutcomes = nextRecent,
            ),
        )
        registry.putSkill(updated)
    }

    companion object {
        const val DEFAULT_MATCH_LIMIT: Int = 5
        const val RECENT_OUTCOME_WINDOW: Int = 5
        private const val KEYWORD_WEIGHT: Int = 10
        private const val CONTEXT_HINT_WEIGHT: Int = 8
        private const val DOMAIN_WEIGHT: Int = 5
        private const val TOKEN_OVERLAP_WEIGHT: Int = 2
        private val TOKEN_SPLIT_REGEX = Regex("[\\s,.;:!?/\\\\()\\[\\]{}\"'`]+")
    }
}
