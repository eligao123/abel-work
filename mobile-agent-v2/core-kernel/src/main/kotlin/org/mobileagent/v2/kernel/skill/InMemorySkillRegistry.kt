package org.mobileagent.v2.kernel.skill

import org.mobileagent.v2.spi.skill.CuratorLedgerEntry
import org.mobileagent.v2.spi.skill.SkillAttachment
import org.mobileagent.v2.spi.skill.SkillNudgeState
import org.mobileagent.v2.spi.skill.SkillProposal
import org.mobileagent.v2.spi.skill.SkillProposalStatus
import org.mobileagent.v2.spi.skill.SkillRegistryPort
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillVersionSnapshot
import org.mobileagent.v2.spi.skill.UnifiedTraceEvent
import org.mobileagent.v2.spi.skill.UserMemorySnapshot

/**
 * Pure-Kotlin thread-safe in-memory reference implementation of [SkillRegistryPort]
 * used for deterministic JVM verification and as the Phase B persistence contract oracle.
 */
class InMemorySkillRegistry : SkillRegistryPort {
    private val lock = Any()
    private val skills = linkedMapOf<String, SkillSpec>()
    private val snapshots = linkedMapOf<String, MutableMap<Int, SkillVersionSnapshot>>()
    private val attachments = linkedMapOf<String, MutableMap<String, SkillAttachment>>()
    private var userMemory: UserMemorySnapshot? = null
    private val proposals = linkedMapOf<String, SkillProposal>()
    private val ledger = mutableListOf<CuratorLedgerEntry>()
    private var nudgeState = SkillNudgeState()
    private val cleanTracesByCluster = linkedMapOf<String, MutableList<UnifiedTraceEvent>>()

    override fun getSkill(skillId: String): SkillSpec? = synchronized(lock) { skills[skillId] }

    override fun listSkills(): List<SkillSpec> = synchronized(lock) {
        skills.values.sortedBy { it.skillId }
    }

    override fun putSkill(spec: SkillSpec) = synchronized(lock) {
        skills[spec.skillId] = spec
    }

    override fun saveVersionSnapshot(snapshot: SkillVersionSnapshot) = synchronized(lock) {
        snapshots.getOrPut(snapshot.skillId) { linkedMapOf() }[snapshot.version] = snapshot
    }

    override fun getVersionSnapshot(skillId: String, version: Int): SkillVersionSnapshot? =
        synchronized(lock) { snapshots[skillId]?.get(version) }

    override fun listVersionSnapshots(skillId: String): List<SkillVersionSnapshot> =
        synchronized(lock) {
            snapshots[skillId]?.values?.sortedBy { it.version }.orEmpty()
        }

    override fun getAttachment(skillId: String, refId: String): SkillAttachment? =
        synchronized(lock) { attachments[skillId]?.get(refId) }

    override fun putAttachment(skillId: String, attachment: SkillAttachment) = synchronized(lock) {
        attachments.getOrPut(skillId) { linkedMapOf() }[attachment.meta.refId] = attachment
    }

    override fun listAttachments(skillId: String): List<SkillAttachment> = synchronized(lock) {
        attachments[skillId]?.values?.sortedBy { it.meta.refId }.orEmpty()
    }

    override fun getUserMemory(): UserMemorySnapshot? = synchronized(lock) { userMemory }

    override fun putUserMemory(snapshot: UserMemorySnapshot) = synchronized(lock) {
        userMemory = snapshot
    }

    override fun getProposal(proposalId: String): SkillProposal? = synchronized(lock) {
        proposals[proposalId]
    }

    override fun listProposals(status: SkillProposalStatus?): List<SkillProposal> =
        synchronized(lock) {
            val all = proposals.values.toList()
            if (status == null) all else all.filter { it.status == status }
        }

    override fun putProposal(proposal: SkillProposal) = synchronized(lock) {
        proposals[proposal.proposalId] = proposal
    }

    override fun appendLedgerEntry(entry: CuratorLedgerEntry) = synchronized(lock) {
        ledger += entry
    }

    override fun listLedgerEntries(skillId: String?): List<CuratorLedgerEntry> = synchronized(lock) {
        if (skillId == null) ledger.toList() else ledger.filter { it.skillId == skillId }
    }

    override fun getNudgeState(): SkillNudgeState = synchronized(lock) { nudgeState }

    override fun putNudgeState(state: SkillNudgeState) = synchronized(lock) {
        nudgeState = state
    }

    override fun recordCleanTrace(trace: UnifiedTraceEvent) {
        synchronized(lock) {
            cleanTracesByCluster.getOrPut(trace.intentCluster) { mutableListOf() }.add(trace)
        }
    }

    override fun listCleanTraces(intentCluster: String): List<UnifiedTraceEvent> =
        synchronized(lock) {
            cleanTracesByCluster[intentCluster]?.toList().orEmpty()
        }
}
