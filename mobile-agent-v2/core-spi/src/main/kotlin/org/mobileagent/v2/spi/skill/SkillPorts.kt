package org.mobileagent.v2.spi.skill

/** Single capability invocation request emitted by a skill skeleton step. */
data class CapabilityCall(
    val callId: String,
    val domain: SkillDomain,
    val capability: String,
    val arguments: Map<String, String> = emptyMap(),
    val declaredRisk: SkillRiskTier = SkillRiskTier.L1_LOW,
    val skillId: String? = null,
    val stepId: String? = null,
)

/** Outcome returned by a domain [CapabilityDriver] after executing an approved capability call. */
data class CapabilityExecutionResult(
    val success: Boolean,
    val output: String = "",
    val metadata: Map<String, String> = emptyMap(),
    val errorCode: String? = null,
)

/** Deterministic post-step assertion outcome evaluated by the owning [CapabilityDriver]. */
data class AssertionEvaluation(
    val passed: Boolean,
    val detail: String = "",
)

/**
 * Domain execution adapter (e.g. Workstation PTY/patch driver or GUI accessibility driver).
 * Drivers execute capabilities only AFTER [SkillRiskGatePort] returns [SkillGateVerdict.ALLOW].
 */
interface CapabilityDriver {
    val domain: SkillDomain
    val supportedCapabilities: Set<String>

    fun execute(call: CapabilityCall): CapabilityExecutionResult

    fun evaluateAssertion(
        assertion: SkillStepAssertion,
        call: CapabilityCall,
        result: CapabilityExecutionResult,
    ): AssertionEvaluation
}

/** Fail-closed risk gate verdict required prior to any capability execution. */
enum class SkillGateVerdict {
    ALLOW,
    REQUIRE_L2_APPROVAL,
    DENY,
}

/** Structured gate verdict returned by [SkillRiskGatePort]. */
data class SkillGateDecision(
    val verdict: SkillGateVerdict,
    val effectiveRisk: SkillRiskTier,
    val reasonCode: String,
    val detail: String,
)

/** Cross-cutting security gate port consulted synchronously before every skeleton step. */
interface SkillRiskGatePort {
    fun check(call: CapabilityCall): SkillGateDecision
}

/** Explicit human correction captured during a clean session to seed L1 preference proposals. */
data class UserIntervention(
    val correctionText: String,
    val preferenceKey: String? = null,
    val correctedCapability: String? = null,
    val correctedArguments: Map<String, String> = emptyMap(),
)

/** Single executed tool/action step recorded in a [UnifiedTraceEvent]. */
data class TraceStepRecord(
    val domain: SkillDomain,
    val capability: String,
    val arguments: Map<String, String> = emptyMap(),
    val sensitiveKeys: Set<String> = emptySet(),
    val declaredRisk: SkillRiskTier = SkillRiskTier.L1_LOW,
    val success: Boolean = true,
    val assertion: SkillStepAssertion? = null,
)

/**
 * Unified cross-domain trace event consumed by the skill distiller.
 * Any event with [tainted] == true is strictly discarded without counting or distilling.
 */
data class UnifiedTraceEvent(
    val traceId: String,
    val sessionId: String,
    val domain: SkillDomain,
    val intentCluster: String,
    val intentSummary: String,
    val keywords: List<String> = emptyList(),
    val steps: List<TraceStepRecord> = emptyList(),
    val succeeded: Boolean = true,
    val tainted: Boolean = false,
    val taintDetail: String? = null,
    val userIntervention: UserIntervention? = null,
    val timestampEpochMs: Long = 0L,
)

/** Abstract persistence contract for skills, CAS snapshots, Tier 2 attachments, proposals, ledger, and nudge state. */
interface SkillRegistryPort {
    fun getSkill(skillId: String): SkillSpec?
    fun listSkills(): List<SkillSpec>
    fun putSkill(spec: SkillSpec)

    fun saveVersionSnapshot(snapshot: SkillVersionSnapshot)
    fun getVersionSnapshot(skillId: String, version: Int): SkillVersionSnapshot?
    fun listVersionSnapshots(skillId: String): List<SkillVersionSnapshot>

    fun getAttachment(skillId: String, refId: String): SkillAttachment?
    fun putAttachment(skillId: String, attachment: SkillAttachment)
    fun listAttachments(skillId: String): List<SkillAttachment>

    fun getUserMemory(): UserMemorySnapshot?
    fun putUserMemory(snapshot: UserMemorySnapshot)

    fun getProposal(proposalId: String): SkillProposal?
    fun listProposals(status: SkillProposalStatus? = null): List<SkillProposal>
    fun putProposal(proposal: SkillProposal)

    fun appendLedgerEntry(entry: CuratorLedgerEntry)
    fun listLedgerEntries(skillId: String? = null): List<CuratorLedgerEntry>

    fun getNudgeState(): SkillNudgeState
    fun putNudgeState(state: SkillNudgeState)

    fun recordCleanTrace(trace: UnifiedTraceEvent)
    fun listCleanTraces(intentCluster: String): List<UnifiedTraceEvent>
}
