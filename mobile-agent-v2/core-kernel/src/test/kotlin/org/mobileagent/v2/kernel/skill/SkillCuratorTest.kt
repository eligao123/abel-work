package org.mobileagent.v2.kernel.skill

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.skill.CuratorEventKind
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGovernance
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillPreference
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillTelemetry
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.SkillVersionSnapshot
import org.mobileagent.v2.spi.skill.Tier0Index
import org.mobileagent.v2.spi.skill.Tier1Body

class SkillCuratorTest {

    private val dayMs = SkillCurator.DAY_MS

    @Test
    fun agesIdleDistilledSkillsAt30DaysStaleAnd90DaysArchivedWithoutPhysicalDeletion() {
        val registry = InMemorySkillRegistry()
        val curator = SkillCurator(registry)
        val promptBuilder = SkillPromptFreezeBuilder(registry)
        val baseTime = 1_700_000_000_000L

        val idleSkill = distilledSkill("distilled.idle", lastUsedEpochMs = baseTime)
        val pinnedSkill = distilledSkill("distilled.pinned", lastUsedEpochMs = baseTime, pinned = true)
        val lockedSkill = distilledSkill("distilled.locked", lastUsedEpochMs = baseTime, locked = true)
        val builtinSkill = distilledSkill("builtin.core", lastUsedEpochMs = baseTime, origin = SkillOrigin.BUILTIN)
        listOf(idleSkill, pinnedSkill, lockedSkill, builtinSkill).forEach(registry::putSkill)

        // Day 30: ACTIVE -> STALE (pinned, locked, builtin untouched)
        val day30Report = curator.runDeterministicSweep(nowEpochMs = baseTime + 30L * dayMs)
        assertEquals(SkillLifecycle.STALE, registry.getSkill("distilled.idle")?.governance?.lifecycle)
        assertEquals(SkillLifecycle.ACTIVE, registry.getSkill("distilled.pinned")?.governance?.lifecycle)
        assertEquals(SkillLifecycle.ACTIVE, registry.getSkill("distilled.locked")?.governance?.lifecycle)
        assertEquals(SkillLifecycle.ACTIVE, registry.getSkill("builtin.core")?.governance?.lifecycle)
        assertEquals(2, day30Report.skippedPinnedOrLocked)
        assertTrue(day30Report.transitions.any { it.eventKind == CuratorEventKind.AGING_TO_STALE })

        // Still visible in Tier 0 while STALE
        val day30Prefix = promptBuilder.buildFrozenSessionPrefixFromRegistry(emptySet())
        assertTrue(day30Prefix.entries.any { it.skillId == "distilled.idle" })

        // Day 90: STALE -> ARCHIVED (removed from Tier 0, NEVER physically deleted!)
        val day90Report = curator.runDeterministicSweep(nowEpochMs = baseTime + 90L * dayMs)
        val archivedSpec = registry.getSkill("distilled.idle")
        assertNotNull(archivedSpec)
        assertEquals(SkillLifecycle.ARCHIVED, archivedSpec?.governance?.lifecycle)
        assertEquals(SkillLifecycle.ACTIVE, registry.getSkill("distilled.pinned")?.governance?.lifecycle)
        assertEquals(SkillLifecycle.ACTIVE, registry.getSkill("distilled.locked")?.governance?.lifecycle)
        assertTrue(day90Report.transitions.any { it.eventKind == CuratorEventKind.AGING_TO_ARCHIVED })

        val day90Prefix = promptBuilder.buildFrozenSessionPrefixFromRegistry(emptySet())
        assertTrue(day90Prefix.entries.none { it.skillId == "distilled.idle" })

        // Lossless restore from archive brings it back to ACTIVE and Tier 0 catalog
        val restoreRes = curator.restoreArchived("distilled.idle", nowEpochMs = baseTime + 91L * dayMs)
            as CuratorOperationResult.Success
        assertEquals(SkillLifecycle.ACTIVE, restoreRes.spec.governance.lifecycle)
        assertEquals(CuratorEventKind.RESTORED_FROM_ARCHIVE, restoreRes.ledgerEntry.eventKind)
        val restoredPrefix = promptBuilder.buildFrozenSessionPrefixFromRegistry(emptySet())
        assertTrue(restoredPrefix.entries.any { it.skillId == "distilled.idle" })
    }

    @Test
    fun marksNeedsReviewOnTwoConsecutiveMismatchesOrSub60PercentRecentSuccessRate() {
        val registry = InMemorySkillRegistry()
        val curator = SkillCurator(registry)
        val now = 1_700_000_000_000L

        val mismatchSkill = distilledSkill(
            skillId = "distilled.mismatch",
            lastUsedEpochMs = now,
            telemetry = SkillTelemetry(totalRuns = 2, consecutiveMismatches = 2, recentOutcomes = listOf(false, false)),
        )
        val lowRateSkill = distilledSkill(
            skillId = "distilled.low_rate",
            lastUsedEpochMs = now,
            telemetry = SkillTelemetry(
                totalRuns = 5,
                consecutiveMismatches = 0,
                recentOutcomes = listOf(true, false, false, false, true), // 2/5 = 40% < 60%
            ),
        )
        val healthySkill = distilledSkill(
            skillId = "distilled.healthy",
            lastUsedEpochMs = now,
            telemetry = SkillTelemetry(
                totalRuns = 5,
                consecutiveMismatches = 0,
                recentOutcomes = listOf(true, true, false, true, false), // 3/5 = 60% (healthy)
            ),
        )
        listOf(mismatchSkill, lowRateSkill, healthySkill).forEach(registry::putSkill)

        val report = curator.runDeterministicSweep(nowEpochMs = now + 1_000L)
        assertEquals(SkillLifecycle.NEEDS_REVIEW, registry.getSkill("distilled.mismatch")?.governance?.lifecycle)
        assertEquals(SkillLifecycle.NEEDS_REVIEW, registry.getSkill("distilled.low_rate")?.governance?.lifecycle)
        assertEquals(SkillLifecycle.ACTIVE, registry.getSkill("distilled.healthy")?.governance?.lifecycle)
        assertTrue(report.transitions.any { it.eventKind == CuratorEventKind.MISMATCH_TO_NEEDS_REVIEW })
        assertTrue(report.transitions.any { it.eventKind == CuratorEventKind.SUCCESS_RATE_TO_NEEDS_REVIEW })
    }

    @Test
    fun rollbackToVersionRestoresExactFieldsFromCasSnapshotAndRecordsLedger() {
        val registry = InMemorySkillRegistry()
        val curator = SkillCurator(registry)
        val t1 = 1_700_000_000_000L

        val v1Base = distilledSkill(
            skillId = "distilled.versioned",
            lastUsedEpochMs = t1,
            instructions = "V1 exact instructions",
            preferences = listOf(SkillPreference("k1", "v1 rule")),
            version = 1,
        )
        val v1Sha = SkillContentHasher.hashSkillSpec(v1Base)
        val v1Spec = v1Base.copy(governance = v1Base.governance.copy(contentSha256 = v1Sha))
        registry.saveVersionSnapshot(SkillVersionSnapshot(v1Spec.skillId, 1, v1Sha, v1Spec, t1))

        val v2Base = distilledSkill(
            skillId = "distilled.versioned",
            lastUsedEpochMs = t1 + 5_000L,
            instructions = "V2 broken instructions",
            preferences = listOf(SkillPreference("k2", "v2 broken rule")),
            version = 2,
        )
        val v2Sha = SkillContentHasher.hashSkillSpec(v2Base)
        val v2Spec = v2Base.copy(governance = v2Base.governance.copy(contentSha256 = v2Sha))
        registry.putSkill(v2Spec)
        registry.saveVersionSnapshot(SkillVersionSnapshot(v2Spec.skillId, 2, v2Sha, v2Spec, t1 + 5_000L))

        val rollback = curator.rollbackToVersion(
            skillId = "distilled.versioned",
            targetVersion = 1,
            nowEpochMs = t1 + 10_000L,
        ) as CuratorOperationResult.Success

        assertEquals(1, rollback.spec.governance.version)
        assertEquals(v1Sha, rollback.spec.governance.contentSha256)
        assertEquals(v1Spec.tier0, rollback.spec.tier0)
        assertEquals(v1Spec.tier1, rollback.spec.tier1)
        assertEquals(v1Spec.safetyInvariants, rollback.spec.safetyInvariants)
        assertEquals(CuratorEventKind.ROLLED_BACK_TO_VERSION, rollback.ledgerEntry.eventKind)
        assertEquals(2, rollback.ledgerEntry.fromVersion)
        assertEquals(1, rollback.ledgerEntry.toVersion)

        val stored = registry.getSkill("distilled.versioned")!!
        assertEquals("V1 exact instructions", stored.tier1.instructions)
        assertEquals(listOf(SkillPreference("k1", "v1 rule")), stored.tier1.preferences)
    }

    private fun distilledSkill(
        skillId: String,
        lastUsedEpochMs: Long,
        origin: SkillOrigin = SkillOrigin.AGENT_DISTILLED,
        pinned: Boolean = false,
        locked: Boolean = false,
        version: Int = 1,
        instructions: String = "Instructions for $skillId",
        preferences: List<SkillPreference> = emptyList(),
        telemetry: SkillTelemetry = SkillTelemetry(),
    ): SkillSpec {
        val raw = SkillSpec(
            tier0 = Tier0Index(
                skillId = skillId,
                title = "Skill $skillId",
                domain = SkillDomain.WORKSTATION,
                level = SkillLevel.L2_SKELETON,
                summary = "Summary $skillId",
            ),
            tier1 = Tier1Body(
                instructions = instructions,
                preferences = preferences,
            ),
            governance = SkillGovernance(
                origin = origin,
                trustState = SkillTrustState.TRUSTED,
                lifecycle = SkillLifecycle.ACTIVE,
                pinned = pinned,
                locked = locked,
                version = version,
                createdAtEpochMs = lastUsedEpochMs,
                updatedAtEpochMs = lastUsedEpochMs,
                lastUsedEpochMs = lastUsedEpochMs,
            ),
            telemetry = telemetry,
        )
        return raw.copy(
            governance = raw.governance.copy(contentSha256 = SkillContentHasher.hashSkillSpec(raw)),
        )
    }
}
