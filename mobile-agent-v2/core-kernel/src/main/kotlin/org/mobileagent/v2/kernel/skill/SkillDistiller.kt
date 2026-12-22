package org.mobileagent.v2.kernel.skill

import org.mobileagent.v2.spi.skill.CuratorEventKind
import org.mobileagent.v2.spi.skill.CuratorLedgerEntry
import org.mobileagent.v2.spi.skill.DistillSourcePolicy
import org.mobileagent.v2.spi.skill.MismatchAction
import org.mobileagent.v2.spi.skill.SafetyInvariants
import org.mobileagent.v2.spi.skill.SkillGovernance
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillNudgeState
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillPreference
import org.mobileagent.v2.spi.skill.SkillProposal
import org.mobileagent.v2.spi.skill.SkillProposalKind
import org.mobileagent.v2.spi.skill.SkillProposalStatus
import org.mobileagent.v2.spi.skill.SkillRegistryPort
import org.mobileagent.v2.spi.skill.SkillRiskTier
import org.mobileagent.v2.spi.skill.SkillSkeletonStep
import org.mobileagent.v2.spi.skill.SkillSlotSpec
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.SkillVersionSnapshot
import org.mobileagent.v2.spi.skill.Tier0Index
import org.mobileagent.v2.spi.skill.Tier1Body
import org.mobileagent.v2.spi.skill.TraceStepRecord
import org.mobileagent.v2.spi.skill.UnifiedTraceEvent
import java.util.Locale

/** Result of feeding a single [UnifiedTraceEvent] into [SkillDistiller]. */
data class TraceIngestResult(
    val accepted: Boolean,
    val droppedAsTainted: Boolean,
    val updatedNudgeState: SkillNudgeState,
    val generatedProposals: List<SkillProposal> = emptyList(),
)

/** Result of attempting to apply a candidate [SkillProposal] into the active skill catalog. */
sealed class ApplyProposalResult {
    data class Applied(
        val spec: SkillSpec,
        val snapshot: SkillVersionSnapshot,
        val ledgerEntry: CuratorLedgerEntry,
    ) : ApplyProposalResult()

    data class Rejected(
        val code: String,
        val reason: String,
    ) : ApplyProposalResult()
}

/**
 * Cross-session deterministic skill distiller with strict anti-taint isolation,
 * sensitive slot scrubbing, persistent nudge counters, and explicit human approval gates.
 */
class SkillDistiller(
    private val registry: SkillRegistryPort,
    private val validator: SkillValidator = SkillValidator(),
) {

    /**
     * Ingests a [UnifiedTraceEvent] across sessions:
     * - If `trace.tainted == true`: hard-dropped immediately; neither `cleanToolCallsAcc` nor
     *   `pendingCorrectionsAcc` is incremented, and zero proposals are emitted.
     * - Clean user intervention (`userIntervention != null`): increments `pendingCorrectionsAcc`
     *   and emits an L1 preference [SkillProposal] in [SkillProposalStatus.CANDIDATE] status.
     * - Clean successful trace: scrubs sensitive slot values, persists clean trace + cross-session
     *   counters, and when `cleanToolCallsAcc >= 12` AND same `intentCluster` has `>= 2` clean
     *   successful traces, emits an L2 skeleton [SkillProposal] (`CANDIDATE`) with sensitive values erased.
     */
    fun ingestTrace(trace: UnifiedTraceEvent): TraceIngestResult {
        val currentNudge = registry.getNudgeState()
        if (trace.tainted) {
            return TraceIngestResult(
                accepted = false,
                droppedAsTainted = true,
                updatedNudgeState = currentNudge,
                generatedProposals = emptyList(),
            )
        }

        val cleanCallsInTrace = trace.steps.size.coerceAtLeast(1)
        var nextCleanCalls = currentNudge.cleanToolCallsAcc + cleanCallsInTrace
        var nextCorrections = currentNudge.pendingCorrectionsAcc
        val nextClusterCounts = currentNudge.intentSuccessCounts.toMutableMap()
        val proposals = mutableListOf<SkillProposal>()

        // 1. Clean user correction -> immediate L1 preference candidate proposal
        val intervention = trace.userIntervention
        if (intervention != null) {
            nextCorrections += 1
            val l1Proposal = buildL1PreferenceProposal(trace, intervention)
            registry.putProposal(l1Proposal)
            proposals += l1Proposal
        }

        // 2. Clean successful trace -> scrub sensitive values & evaluate L2 cross-session threshold
        if (trace.succeeded) {
            val sanitizedTrace = sanitizeTrace(trace)
            registry.recordCleanTrace(sanitizedTrace)
            val clusterCount = (nextClusterCounts[trace.intentCluster] ?: 0) + 1
            nextClusterCounts[trace.intentCluster] = clusterCount

            if (nextCleanCalls >= L2_CLEAN_TOOL_CALLS_THRESHOLD &&
                clusterCount >= L2_MIN_CLUSTER_SUCCESS_TRACES
            ) {
                val clusterTraces = registry.listCleanTraces(trace.intentCluster)
                val l2Proposal = buildL2SkeletonProposal(trace, clusterTraces)
                registry.putProposal(l2Proposal)
                proposals += l2Proposal
                nextCleanCalls = 0
            }
        }

        val updatedNudge = SkillNudgeState(
            cleanToolCallsAcc = nextCleanCalls,
            pendingCorrectionsAcc = nextCorrections,
            intentSuccessCounts = nextClusterCounts.toMap(),
            lastUpdatedEpochMs = trace.timestampEpochMs,
        )
        registry.putNudgeState(updatedNudge)

        return TraceIngestResult(
            accepted = true,
            droppedAsTainted = false,
            updatedNudgeState = updatedNudge,
            generatedProposals = proposals,
        )
    }

    /**
     * Applies a pending [SkillProposal] ONLY after explicit human approval:
     * - Refuses if `approvedByUser == false`.
     * - Refuses with `LOCKED_BY_USER` if the target skill already exists and `locked == true`.
     * - Validates all kernel safety invariants before writing content-addressed `v(n+1)` + CAS snapshot.
     */
    fun applyApprovedProposal(
        proposalId: String,
        approvedByUser: Boolean,
        nowEpochMs: Long,
        reason: String = "用户批准合入技能提案",
    ): ApplyProposalResult {
        if (!approvedByUser) {
            return ApplyProposalResult.Rejected(
                code = CODE_HUMAN_APPROVAL_REQUIRED,
                reason = "Proposal '$proposalId' requires explicit human approval before activation",
            )
        }
        val proposal = registry.getProposal(proposalId)
            ?: return ApplyProposalResult.Rejected(
                code = CODE_PROPOSAL_NOT_FOUND,
                reason = "Proposal '$proposalId' not found",
            )
        if (proposal.status != SkillProposalStatus.CANDIDATE) {
            return ApplyProposalResult.Rejected(
                code = CODE_PROPOSAL_NOT_CANDIDATE,
                reason = "Proposal '$proposalId' is in status ${proposal.status.name}, expected CANDIDATE",
            )
        }

        val existing = registry.getSkill(proposal.targetSkillId)
        if (existing != null && existing.governance.locked) {
            return ApplyProposalResult.Rejected(
                code = CODE_LOCKED_BY_USER,
                reason = "Skill '${proposal.targetSkillId}' is locked by user; proposal cannot modify it",
            )
        }

        val nextVersion = (existing?.governance?.version ?: 0) + 1
        // Proposals can NEVER set or escalate pinned/locked flags (Host-UI privileged only).
        val preservedPinned = existing?.governance?.pinned ?: false
        val preservedLocked = false
        val createdAt = existing?.governance?.createdAtEpochMs?.takeIf { it > 0L } ?: nowEpochMs

        val mergedSpec = proposal.proposedSpec.copy(
            governance = proposal.proposedSpec.governance.copy(
                origin = existing?.governance?.origin ?: SkillOrigin.AGENT_DISTILLED,
                trustState = SkillTrustState.TRUSTED,
                lifecycle = SkillLifecycle.ACTIVE,
                pinned = preservedPinned,
                locked = preservedLocked,
                version = nextVersion,
                createdAtEpochMs = createdAt,
                updatedAtEpochMs = nowEpochMs,
                lastUsedEpochMs = nowEpochMs,
            ),
            telemetry = existing?.telemetry ?: proposal.proposedSpec.telemetry,
        )
        val contentHash = SkillContentHasher.hashSkillSpec(mergedSpec)
        val finalSpec = mergedSpec.copy(
            governance = mergedSpec.governance.copy(contentSha256 = contentHash),
        )

        val validation = validator.validateSkill(finalSpec, requireActiveEligible = true)
        if (!validation.isValid) {
            val first = validation.errors.first()
            return ApplyProposalResult.Rejected(
                code = first.code,
                reason = first.message,
            )
        }

        val snapshot = SkillVersionSnapshot(
            skillId = finalSpec.skillId,
            version = nextVersion,
            contentSha256 = contentHash,
            spec = finalSpec,
            recordedAtEpochMs = nowEpochMs,
        )
        registry.putSkill(finalSpec)
        registry.saveVersionSnapshot(snapshot)
        registry.putProposal(
            proposal.copy(
                status = SkillProposalStatus.APPROVED,
                decidedAtEpochMs = nowEpochMs,
                decisionReason = reason,
            ),
        )

        val ledgerEntry = CuratorLedgerEntry(
            entryId = "led_${finalSpec.skillId}_v${nextVersion}_$nowEpochMs",
            skillId = finalSpec.skillId,
            eventKind = CuratorEventKind.PROPOSAL_APPLIED,
            fromLifecycle = existing?.governance?.lifecycle,
            toLifecycle = SkillLifecycle.ACTIVE,
            fromVersion = existing?.governance?.version,
            toVersion = nextVersion,
            reason = reason,
            timestampEpochMs = nowEpochMs,
        )
        registry.appendLedgerEntry(ledgerEntry)

        return ApplyProposalResult.Applied(
            spec = finalSpec,
            snapshot = snapshot,
            ledgerEntry = ledgerEntry,
        )
    }

    fun rejectProposal(
        proposalId: String,
        nowEpochMs: Long,
        reason: String = "用户拒绝提案",
    ): Boolean {
        val proposal = registry.getProposal(proposalId) ?: return false
        if (proposal.status != SkillProposalStatus.CANDIDATE) return false
        registry.putProposal(
            proposal.copy(
                status = SkillProposalStatus.REJECTED,
                decidedAtEpochMs = nowEpochMs,
                decisionReason = reason,
            ),
        )
        return true
    }

    private fun buildL1PreferenceProposal(
        trace: UnifiedTraceEvent,
        intervention: org.mobileagent.v2.spi.skill.UserIntervention,
    ): SkillProposal {
        val slug = sanitizeSlug(trace.intentCluster)
        val skillId = "pref.${trace.domain.name.lowercase(Locale.ROOT)}.$slug"
        val existing = registry.getSkill(skillId)
        val prefKey = intervention.preferenceKey?.takeIf { it.isNotBlank() } ?: "correction_$slug"
        val newPref = SkillPreference(
            key = prefKey,
            rule = intervention.correctionText.trim(),
            rationale = "Distilled from clean user correction in trace ${trace.traceId}",
        )
        val combinedPrefs = buildList {
            existing?.tier1?.preferences?.filterNot { it.key == prefKey }?.forEach(::add)
            add(newPref)
        }
        val requiredCaps = trace.steps.map { it.capability }.toSet()
        val proposedSpec = SkillSpec(
            schemaVersion = SkillSpec.SCHEMA_VERSION_1_1,
            tier0 = Tier0Index(
                skillId = skillId,
                title = existing?.tier0?.title ?: "用户偏好 · ${trace.intentSummary.take(48)}",
                domain = trace.domain,
                level = SkillLevel.L1_PREFERENCE,
                summary = intervention.correctionText.trim().take(120),
                triggerKeywords = (existing?.tier0?.triggerKeywords.orEmpty() + trace.keywords + trace.intentCluster).distinct(),
                contextHints = existing?.tier0?.contextHints.orEmpty(),
                requiresCapabilities = existing?.tier0?.requiresCapabilities.orEmpty() + requiredCaps,
            ),
            tier1 = Tier1Body(
                instructions = "遵循以下用户纠偏偏好：\n- ${newPref.rule}",
                slots = existing?.tier1?.slots.orEmpty(),
                preferences = combinedPrefs,
                skeleton = existing?.tier1?.skeleton.orEmpty(),
                attachments = existing?.tier1?.attachments.orEmpty(),
            ),
            governance = SkillGovernance(
                origin = SkillOrigin.AGENT_DISTILLED,
                trustState = SkillTrustState.TRUSTED,
                lifecycle = SkillLifecycle.CANDIDATE,
                pinned = false,
                locked = false,
                version = (existing?.governance?.version ?: 0) + 1,
                createdAtEpochMs = trace.timestampEpochMs,
                updatedAtEpochMs = trace.timestampEpochMs,
                lastUsedEpochMs = trace.timestampEpochMs,
            ),
            safetyInvariants = SafetyInvariants(
                neverBypassGate = true,
                maxAutoRisk = SkillRiskTier.L1_LOW,
                distillSourcePolicy = DistillSourcePolicy.CLEAN_TRACES_ONLY,
            ),
        )
        val withHash = proposedSpec.copy(
            governance = proposedSpec.governance.copy(contentSha256 = SkillContentHasher.hashSkillSpec(proposedSpec)),
        )
        val proposalId = "prop_l1_${slug}_${trace.traceId}"
        return SkillProposal(
            proposalId = proposalId,
            kind = if (existing == null) SkillProposalKind.CREATE else SkillProposalKind.PATCH,
            targetSkillId = skillId,
            proposedSpec = withHash,
            sourceTraceIds = listOf(trace.traceId),
            rationale = "单次干净人工纠偏自动蒸馏 L1 偏好提案",
            status = SkillProposalStatus.CANDIDATE,
            createdAtEpochMs = trace.timestampEpochMs,
        )
    }

    private fun buildL2SkeletonProposal(
        latestTrace: UnifiedTraceEvent,
        clusterTraces: List<UnifiedTraceEvent>,
    ): SkillProposal {
        val slug = sanitizeSlug(latestTrace.intentCluster)
        val skillId = "skel.${latestTrace.domain.name.lowercase(Locale.ROOT)}.$slug"
        val existing = registry.getSkill(skillId)

        val slotMap = linkedMapOf<String, SkillSlotSpec>()
        val skeletonSteps = latestTrace.steps.mapIndexed { idx, step ->
            val scrubbedArgs = linkedMapOf<String, String>()
            for ((k, v) in step.arguments) {
                if (isSensitiveArgument(k, step.sensitiveKeys)) {
                    // Hard-erase concrete sensitive value and turn it into a transient runtime-only slot.
                    scrubbedArgs[k] = "{{$k}}"
                    slotMap.putIfAbsent(
                        k,
                        SkillSlotSpec(
                            name = k,
                            description = "运行时敏感槽位（禁止持久化与默认值）",
                            required = true,
                            sensitive = true,
                            defaultValue = null,
                        ),
                    )
                } else {
                    scrubbedArgs[k] = v
                }
            }
            SkillSkeletonStep(
                stepId = "step_${idx + 1}",
                domain = step.domain,
                capability = step.capability,
                arguments = scrubbedArgs,
                declaredRisk = step.declaredRisk,
                assertion = step.assertion,
                onMismatch = MismatchAction.DEGRADE_TO_PLANNER,
            )
        }

        val requiredCaps = skeletonSteps.map { it.capability }.toSet()
        val allKeywords = buildList {
            addAll(existing?.tier0?.triggerKeywords.orEmpty())
            clusterTraces.forEach { addAll(it.keywords) }
            add(latestTrace.intentCluster)
        }.distinct()

        val proposedSpec = SkillSpec(
            schemaVersion = SkillSpec.SCHEMA_VERSION_1_1,
            tier0 = Tier0Index(
                skillId = skillId,
                title = existing?.tier0?.title ?: "流程骨架 · ${latestTrace.intentSummary.take(48)}",
                domain = latestTrace.domain,
                level = SkillLevel.L2_SKELETON,
                summary = "跨会话蒸馏的 ${skeletonSteps.size} 步流程骨架：${latestTrace.intentSummary.take(80)}",
                triggerKeywords = allKeywords,
                contextHints = existing?.tier0?.contextHints.orEmpty(),
                requiresCapabilities = requiredCaps,
            ),
            tier1 = Tier1Body(
                instructions = "按顺序执行以下经过干净轨迹验证的流程骨架；每一步均须通过风险门禁与断言校验。",
                slots = slotMap.values.toList(),
                preferences = existing?.tier1?.preferences.orEmpty(),
                skeleton = skeletonSteps,
                attachments = existing?.tier1?.attachments.orEmpty(),
            ),
            governance = SkillGovernance(
                origin = SkillOrigin.AGENT_DISTILLED,
                trustState = SkillTrustState.TRUSTED,
                lifecycle = SkillLifecycle.CANDIDATE,
                pinned = false,
                locked = false,
                version = (existing?.governance?.version ?: 0) + 1,
                createdAtEpochMs = latestTrace.timestampEpochMs,
                updatedAtEpochMs = latestTrace.timestampEpochMs,
                lastUsedEpochMs = latestTrace.timestampEpochMs,
            ),
            safetyInvariants = SafetyInvariants(
                neverBypassGate = true,
                maxAutoRisk = SkillRiskTier.L1_LOW,
                distillSourcePolicy = DistillSourcePolicy.CLEAN_TRACES_ONLY,
            ),
        )
        val withHash = proposedSpec.copy(
            governance = proposedSpec.governance.copy(contentSha256 = SkillContentHasher.hashSkillSpec(proposedSpec)),
        )
        val proposalId = "prop_l2_${slug}_${latestTrace.traceId}"
        return SkillProposal(
            proposalId = proposalId,
            kind = if (existing == null) SkillProposalKind.CREATE else SkillProposalKind.PATCH,
            targetSkillId = skillId,
            proposedSpec = withHash,
            sourceTraceIds = clusterTraces.map { it.traceId }.distinct(),
            rationale = "跨会话累计达到 $L2_CLEAN_TOOL_CALLS_THRESHOLD 次干净调用且同意图簇成功 >= $L2_MIN_CLUSTER_SUCCESS_TRACES 次，自动蒸馏 L2 骨架提案",
            status = SkillProposalStatus.CANDIDATE,
            createdAtEpochMs = latestTrace.timestampEpochMs,
        )
    }

    private fun sanitizeTrace(trace: UnifiedTraceEvent): UnifiedTraceEvent = trace.copy(
        steps = trace.steps.map { step -> sanitizeStep(step) },
    )

    private fun sanitizeStep(step: TraceStepRecord): TraceStepRecord {
        val scrubbed = step.arguments.mapValues { (k, v) ->
            if (isSensitiveArgument(k, step.sensitiveKeys)) "{{$k}}" else v
        }
        return step.copy(arguments = scrubbed)
    }

    private fun isSensitiveArgument(key: String, declaredSensitive: Set<String>): Boolean {
        if (key in declaredSensitive) return true
        val lower = key.lowercase(Locale.ROOT)
        return SENSITIVE_KEY_TOKENS.any { token -> lower.contains(token) }
    }

    private fun sanitizeSlug(raw: String): String =
        raw.trim()
            .lowercase(Locale.ROOT)
            .replace(NON_SLUG_REGEX, "_")
            .trim('_')
            .ifBlank { "default" }

    companion object {
        const val L2_CLEAN_TOOL_CALLS_THRESHOLD: Int = 12
        const val L2_MIN_CLUSTER_SUCCESS_TRACES: Int = 2

        const val CODE_HUMAN_APPROVAL_REQUIRED: String = "HUMAN_APPROVAL_REQUIRED"
        const val CODE_PROPOSAL_NOT_FOUND: String = "PROPOSAL_NOT_FOUND"
        const val CODE_PROPOSAL_NOT_CANDIDATE: String = "PROPOSAL_NOT_CANDIDATE"
        const val CODE_LOCKED_BY_USER: String = "LOCKED_BY_USER"

        private val NON_SLUG_REGEX = Regex("[^a-z0-9._-]+")
        private val SENSITIVE_KEY_TOKENS = listOf(
            "password",
            "passwd",
            "secret",
            "token",
            "api_key",
            "apikey",
            "auth",
            "cookie",
            "otp",
            "pin",
            "cvv",
            "private_key",
            "card_number",
        )
    }
}
