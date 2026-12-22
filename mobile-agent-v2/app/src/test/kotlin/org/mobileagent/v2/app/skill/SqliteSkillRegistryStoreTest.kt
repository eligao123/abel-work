package org.mobileagent.v2.app.skill

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.skill.CuratorOperationResult
import org.mobileagent.v2.kernel.skill.SkillContentHasher
import org.mobileagent.v2.kernel.skill.SkillCurator
import org.mobileagent.v2.spi.skill.CuratorEventKind
import org.mobileagent.v2.spi.skill.CuratorLedgerEntry
import org.mobileagent.v2.spi.skill.SkillAttachment
import org.mobileagent.v2.spi.skill.SkillAttachmentMeta
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGovernance
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillNudgeState
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillPreference
import org.mobileagent.v2.spi.skill.SkillProposal
import org.mobileagent.v2.spi.skill.SkillProposalKind
import org.mobileagent.v2.spi.skill.SkillProposalStatus
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.SkillVersionSnapshot
import org.mobileagent.v2.spi.skill.Tier0Index
import org.mobileagent.v2.spi.skill.Tier1Body
import org.mobileagent.v2.spi.skill.UserMemorySnapshot
import java.nio.charset.StandardCharsets
import java.nio.file.Path

class SqliteSkillRegistryStoreTest {

    @Test
    fun initializesAllSixTablesAndPersistsCrudAcrossReopen(@TempDir tempDir: Path) {
        val dbPath = tempDir.resolve("skills.sqlite").toString()
        val skillV1 = makeSkill("ws.gradle_offline", version = 1, instructions = "Run --offline --no-daemon")
        val v1Sha = SkillContentHasher.hashSkillSpec(skillV1)
        val attBytes = "Gradle offline checklist v1".toByteArray(StandardCharsets.UTF_8)
        val attachment = SkillAttachment(
            meta = SkillAttachmentMeta(
                refId = "checklist_v1",
                title = "Checklist",
                sizeBytes = attBytes.size,
                contentSha256 = SkillContentHasher.sha256Hex(attBytes),
            ),
            content = attBytes,
        )
        val proposal = SkillProposal(
            proposalId = "prop_01",
            kind = SkillProposalKind.CREATE,
            targetSkillId = "ws.new_skill",
            proposedSpec = makeSkill("ws.new_skill", version = 1, instructions = "Candidate body"),
            sourceTraceIds = listOf("tr_1", "tr_2"),
            rationale = "Distilled from clean traces",
            status = SkillProposalStatus.CANDIDATE,
            createdAtEpochMs = 1_000L,
        )
        val ledgerEntry = CuratorLedgerEntry(
            entryId = "led_01",
            skillId = "ws.gradle_offline",
            eventKind = CuratorEventKind.PROPOSAL_APPLIED,
            fromLifecycle = null,
            toLifecycle = SkillLifecycle.ACTIVE,
            fromVersion = null,
            toVersion = 1,
            reason = "Initial activation",
            timestampEpochMs = 1_500L,
        )
        val nudge = SkillNudgeState(
            cleanToolCallsAcc = 9,
            pendingCorrectionsAcc = 2,
            intentSuccessCounts = mapOf("gradle_test" to 3, "rg_search" to 1),
            lastUpdatedEpochMs = 2_000L,
        )

        // Session 1: write into all 6 tables
        JdbcSqliteStore.open(dbPath).use { db ->
            val registry = SqliteSkillRegistryStore(db)
            assertEquals(SqliteSkillRegistryStore.ALL_TABLES, registry.listSkillTableNames())

            registry.putSkill(skillV1)
            registry.saveVersionSnapshot(SkillVersionSnapshot(skillV1.skillId, 1, v1Sha, skillV1, 1_000L))
            registry.putAttachment(skillV1.skillId, attachment)
            registry.putProposal(proposal)
            registry.appendLedgerEntry(ledgerEntry)
            registry.putNudgeState(nudge)
            registry.putUserMemory(UserMemorySnapshot("偏好离线构建", 2_500L))
        }

        // Session 2 (fresh DB handle): verify full durable persistence across restart
        JdbcSqliteStore.open(dbPath).use { db ->
            val registry = SqliteSkillRegistryStore(db)
            val loadedSkill = registry.getSkill("ws.gradle_offline")!!
            assertEquals("Run --offline --no-daemon", loadedSkill.tier1.instructions)
            assertEquals(v1Sha, loadedSkill.governance.contentSha256)

            val loadedSnap = registry.getVersionSnapshot("ws.gradle_offline", 1)!!
            assertEquals(v1Sha, loadedSnap.contentSha256)

            val loadedAtt = registry.getAttachment("ws.gradle_offline", "checklist_v1")!!
            assertArrayEquals(attBytes, loadedAtt.content)

            val loadedProp = registry.getProposal("prop_01")!!
            assertEquals(SkillProposalStatus.CANDIDATE, loadedProp.status)
            assertEquals(listOf("tr_1", "tr_2"), loadedProp.sourceTraceIds)

            val loadedLedger = registry.listLedgerEntries("ws.gradle_offline")
            assertEquals(1, loadedLedger.size)
            assertEquals(CuratorEventKind.PROPOSAL_APPLIED, loadedLedger.single().eventKind)

            val loadedNudge = registry.getNudgeState()
            assertEquals(9, loadedNudge.cleanToolCallsAcc)
            assertEquals(2, loadedNudge.pendingCorrectionsAcc)
            assertEquals(3, loadedNudge.intentSuccessCounts["gradle_test"])

            assertEquals("偏好离线构建", registry.getUserMemory()?.content)
        }
    }

    @Test
    fun enforcesLockedOverwriteProtectionAndSupportsCasVersionRollback(@TempDir tempDir: Path) {
        val dbPath = tempDir.resolve("skills-cas.sqlite").toString()
        JdbcSqliteStore.open(dbPath).use { db ->
            val registry = SqliteSkillRegistryStore(db)
            val curator = SkillCurator(registry)

            val v1 = makeSkill(
                skillId = "ws.patch_flow",
                version = 1,
                instructions = "V1 exact instructions",
                preferences = listOf(SkillPreference("k1", "always apply_patch")),
            )
            val v1Sha = SkillContentHasher.hashSkillSpec(v1)
            registry.putSkill(v1)
            registry.saveVersionSnapshot(SkillVersionSnapshot(v1.skillId, 1, v1Sha, v1, 1_000L))

            val v2 = makeSkill(
                skillId = "ws.patch_flow",
                version = 2,
                instructions = "V2 modified instructions",
                preferences = listOf(SkillPreference("k2", "v2 rule")),
            )
            val v2Sha = SkillContentHasher.hashSkillSpec(v2)
            registry.putSkill(v2)
            registry.saveVersionSnapshot(SkillVersionSnapshot(v2.skillId, 2, v2Sha, v2, 2_000L))

            // Host-UI locks the skill -> direct overwrite with modified content or bumped version MUST be refused
            val lockRes = curator.setLockedByHostUi("ws.patch_flow", locked = true, nowEpochMs = 2_500L)
            assertTrue(lockRes is CuratorOperationResult.Success)

            val v3Overwrite = makeSkill("ws.patch_flow", version = 3, instructions = "Unauthorized overwrite")
            val err = assertThrows(IllegalStateException::class.java) {
                registry.putSkill(v3Overwrite)
            }
            assertTrue(err.message.orEmpty().contains("LOCKED_BY_USER"))
            assertEquals(2, registry.getSkill("ws.patch_flow")?.governance?.version)

            // Unlock via Host-UI -> CAS rollback to v1 restores exact v1 fields and appends curator ledger
            curator.setLockedByHostUi("ws.patch_flow", locked = false, nowEpochMs = 3_000L)
            val rollback = curator.rollbackToVersion("ws.patch_flow", targetVersion = 1, nowEpochMs = 3_500L)
                as CuratorOperationResult.Success
            assertEquals(1, rollback.spec.governance.version)
            assertEquals(v1Sha, rollback.spec.governance.contentSha256)
            assertEquals("V1 exact instructions", registry.getSkill("ws.patch_flow")?.tier1?.instructions)
            assertEquals(
                listOf(SkillPreference("k1", "always apply_patch")),
                registry.getSkill("ws.patch_flow")?.tier1?.preferences,
            )
            assertTrue(
                registry.listLedgerEntries("ws.patch_flow")
                    .any { it.eventKind == CuratorEventKind.ROLLED_BACK_TO_VERSION },
            )
        }
    }

    private fun makeSkill(
        skillId: String,
        version: Int,
        instructions: String,
        preferences: List<SkillPreference> = emptyList(),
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
                origin = SkillOrigin.AGENT_DISTILLED,
                trustState = SkillTrustState.TRUSTED,
                lifecycle = SkillLifecycle.ACTIVE,
                version = version,
                createdAtEpochMs = 1_000L,
                updatedAtEpochMs = 1_000L,
                lastUsedEpochMs = 1_000L,
            ),
        )
        return raw.copy(governance = raw.governance.copy(contentSha256 = SkillContentHasher.hashSkillSpec(raw)))
    }
}
