package org.mobileagent.v2.spi.skill

import org.mobileagent.v2.spi.RiskLevel

/** Execution risk tier for skill governance and capability execution. */
enum class SkillRiskTier(val rank: Int) {
    L0_READ_ONLY(0),
    L1_LOW(1),
    L2_HIGH(2);

    fun exceedsL1(): Boolean = rank > L1_LOW.rank

    fun toCoreRiskLevel(): RiskLevel = when (this) {
        L0_READ_ONLY, L1_LOW -> RiskLevel.L1_LOW
        L2_HIGH -> RiskLevel.L2_HIGH
    }
}

/** Three-tier memory and procedural hierarchy for distilled skills. */
enum class SkillLevel {
    L0_MEMORY,
    L1_PREFERENCE,
    L2_SKELETON,
}

/** Domain namespace for capability routing across Mars subsystems. */
enum class SkillDomain {
    WORKSTATION,
    GUI,
    QUANT,
    GENERAL,
}

/** Provenance of a skill definition. */
enum class SkillOrigin {
    BUILTIN,
    USER_AUTHORED,
    AGENT_DISTILLED,
    EXTERNAL_UNTRUSTED,
}

/** Trust classification enforced before a skill may enter the active catalog or execute. */
enum class SkillTrustState {
    TRUSTED,
    UNTRUSTED,
    REVOKED,
}

/** Deterministic lifecycle states managed by distiller approval and zero-token curator sweeps. */
enum class SkillLifecycle {
    CANDIDATE,
    ACTIVE,
    STALE,
    NEEDS_REVIEW,
    ARCHIVED,
}

/** Policy governing which execution traces may feed skill distillation. */
enum class DistillSourcePolicy {
    CLEAN_TRACES_ONLY,
    ALLOW_UNTRUSTED,
}

/** Deterministic degradation route when a skeleton step assertion fails. */
enum class MismatchAction {
    DEGRADE_TO_PLANNER,
    SKIP_AND_MARK,
    HALT_FOR_USER,
}

/** Kind of mutation requested by an agent-generated skill proposal. */
enum class SkillProposalKind {
    CREATE,
    PATCH,
    MERGE,
}

/** Review status for proposals awaiting explicit human approval. */
enum class SkillProposalStatus {
    CANDIDATE,
    APPROVED,
    REJECTED,
    SUPERSEDED,
}

/** Audit event categories recorded in the curator ledger. */
enum class CuratorEventKind {
    AGING_TO_STALE,
    AGING_TO_ARCHIVED,
    MISMATCH_TO_NEEDS_REVIEW,
    SUCCESS_RATE_TO_NEEDS_REVIEW,
    RESTORED_FROM_ARCHIVE,
    ROLLED_BACK_TO_VERSION,
    HOST_PIN_CHANGED,
    HOST_LOCK_CHANGED,
    PROPOSAL_APPLIED,
}

/** Compact Tier 0 index frozen into the session System Prompt for KV Prefix Cache stability. */
data class Tier0Index(
    val skillId: String,
    val title: String,
    val domain: SkillDomain,
    val level: SkillLevel,
    val summary: String,
    val triggerKeywords: List<String> = emptyList(),
    val contextHints: List<String> = emptyList(),
    val requiresCapabilities: Set<String> = emptySet(),
    val fallbackFor: Set<String> = emptySet(),
)

/** Parameter slot specification declared in Tier 1. Sensitive slots never carry defaults or persist values. */
data class SkillSlotSpec(
    val name: String,
    val description: String,
    val required: Boolean = true,
    val sensitive: Boolean = false,
    val defaultValue: String? = null,
)

/** Concise L1 user preference rule distilled from explicit user corrections. */
data class SkillPreference(
    val key: String,
    val rule: String,
    val rationale: String = "",
)

/** Post-step verification assertion evaluated by the owning [CapabilityDriver]. */
data class SkillStepAssertion(
    val assertionType: String,
    val expected: String,
    val params: Map<String, String> = emptyMap(),
)

/** Single procedural step in an L2 skill skeleton. Every step passes through [SkillRiskGatePort]. */
data class SkillSkeletonStep(
    val stepId: String,
    val domain: SkillDomain,
    val capability: String,
    val arguments: Map<String, String> = emptyMap(),
    val declaredRisk: SkillRiskTier = SkillRiskTier.L1_LOW,
    val assertion: SkillStepAssertion? = null,
    val onMismatch: MismatchAction = MismatchAction.DEGRADE_TO_PLANNER,
)

/** Metadata for a bounded Tier 2 attachment (strictly <= 8 KB). */
data class SkillAttachmentMeta(
    val refId: String,
    val title: String,
    val mediaType: String = "text/plain",
    val sizeBytes: Int,
    val contentSha256: String,
)

/** Tier 2 attachment payload disclosed only on demand in tail tool results. */
data class SkillAttachment(
    val meta: SkillAttachmentMeta,
    val content: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SkillAttachment) return false
        return meta == other.meta && content.contentEquals(other.content)
    }

    override fun hashCode(): Int = 31 * meta.hashCode() + content.contentHashCode()
}

/** Detailed Tier 1 skill body disclosed on demand without mutating the frozen session prefix. */
data class Tier1Body(
    val instructions: String,
    val slots: List<SkillSlotSpec> = emptyList(),
    val preferences: List<SkillPreference> = emptyList(),
    val skeleton: List<SkillSkeletonStep> = emptyList(),
    val attachments: List<SkillAttachmentMeta> = emptyList(),
)

/** Mandatory kernel safety invariants checked fail-closed before loading or applying any skill. */
data class SafetyInvariants(
    val neverBypassGate: Boolean = true,
    val maxAutoRisk: SkillRiskTier = SkillRiskTier.L1_LOW,
    val distillSourcePolicy: DistillSourcePolicy = DistillSourcePolicy.CLEAN_TRACES_ONLY,
)

/** Lifecycle, trust, ownership, pin/lock, and content-addressed version metadata. */
data class SkillGovernance(
    val origin: SkillOrigin,
    val trustState: SkillTrustState = SkillTrustState.TRUSTED,
    val lifecycle: SkillLifecycle = SkillLifecycle.ACTIVE,
    val pinned: Boolean = false,
    val locked: Boolean = false,
    val version: Int = 1,
    val contentSha256: String = "",
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val lastUsedEpochMs: Long = 0L,
)

/** Deterministic execution telemetry used by zero-token curator health rules. */
data class SkillTelemetry(
    val totalRuns: Int = 0,
    val consecutiveMismatches: Int = 0,
    val recentOutcomes: List<Boolean> = emptyList(),
)

/** Versioned, content-addressed Skill specification (schema 1.1). */
data class SkillSpec(
    val schemaVersion: String = SCHEMA_VERSION_1_1,
    val tier0: Tier0Index,
    val tier1: Tier1Body,
    val governance: SkillGovernance,
    val safetyInvariants: SafetyInvariants = SafetyInvariants(),
    val telemetry: SkillTelemetry = SkillTelemetry(),
) {
    val skillId: String get() = tier0.skillId

    companion object {
        const val SCHEMA_VERSION_1_1: String = "1.1"
    }
}

/** Immutable historical CAS snapshot enabling lossless rollback. */
data class SkillVersionSnapshot(
    val skillId: String,
    val version: Int,
    val contentSha256: String,
    val spec: SkillSpec,
    val recordedAtEpochMs: Long,
)

/** Bounded user profile/memory note (strictly <= 1,800 characters). */
data class UserMemorySnapshot(
    val content: String,
    val updatedAtEpochMs: Long,
    val contentSha256: String = "",
)

/** Pending candidate skill creation, patch, or merge proposal awaiting explicit human sign-off. */
data class SkillProposal(
    val proposalId: String,
    val kind: SkillProposalKind,
    val targetSkillId: String,
    val proposedSpec: SkillSpec,
    val sourceTraceIds: List<String>,
    val rationale: String,
    val status: SkillProposalStatus = SkillProposalStatus.CANDIDATE,
    val createdAtEpochMs: Long,
    val decidedAtEpochMs: Long? = null,
    val decisionReason: String? = null,
)

/** Append-only audit entry emitted for every curator or governance state transition. */
data class CuratorLedgerEntry(
    val entryId: String,
    val skillId: String,
    val eventKind: CuratorEventKind,
    val fromLifecycle: SkillLifecycle?,
    val toLifecycle: SkillLifecycle?,
    val fromVersion: Int?,
    val toVersion: Int?,
    val reason: String,
    val timestampEpochMs: Long,
)

/** Persisted cross-session distillation counters driving deterministic L1/L2 nudge thresholds. */
data class SkillNudgeState(
    val cleanToolCallsAcc: Int = 0,
    val pendingCorrectionsAcc: Int = 0,
    val intentSuccessCounts: Map<String, Int> = emptyMap(),
    val lastUpdatedEpochMs: Long = 0L,
)
