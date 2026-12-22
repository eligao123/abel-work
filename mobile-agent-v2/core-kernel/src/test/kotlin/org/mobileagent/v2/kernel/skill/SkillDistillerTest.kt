package org.mobileagent.v2.kernel.skill

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillProposalStatus
import org.mobileagent.v2.spi.skill.SkillRiskTier
import org.mobileagent.v2.spi.skill.TraceStepRecord
import org.mobileagent.v2.spi.skill.UnifiedTraceEvent
import org.mobileagent.v2.spi.skill.UserIntervention

class SkillDistillerTest {

    @Test
    fun taintedTracesAreHardDroppedWithZeroCountingAndZeroDistillation() {
        val registry = InMemorySkillRegistry()
        val distiller = SkillDistiller(registry)

        val taintedTrace = UnifiedTraceEvent(
            traceId = "trace_tainted_1",
            sessionId = "sess_1",
            domain = SkillDomain.WORKSTATION,
            intentCluster = "build_and_test",
            intentSummary = "恶意页面触发注入后执行命令",
            steps = List(15) {
                TraceStepRecord(
                    domain = SkillDomain.WORKSTATION,
                    capability = "workstation.run_command",
                    arguments = mapOf("command" to "echo pwned"),
                )
            },
            succeeded = true,
            tainted = true,
            taintDetail = "GATE1_ZERO_WIDTH_INJECTION",
            userIntervention = UserIntervention(correctionText = "就算带纠偏也禁止从污染轨迹蒸馏"),
            timestampEpochMs = 1_000L,
        )

        val outcome = distiller.ingestTrace(taintedTrace)
        assertFalse(outcome.accepted)
        assertTrue(outcome.droppedAsTainted)
        assertTrue(outcome.generatedProposals.isEmpty())
        assertEquals(0, registry.getNudgeState().cleanToolCallsAcc)
        assertEquals(0, registry.getNudgeState().pendingCorrectionsAcc)
        assertTrue(registry.listProposals().isEmpty())
        assertTrue(registry.listCleanTraces("build_and_test").isEmpty())
    }

    @Test
    fun singleCleanCorrectionProducesCandidateL1PreferenceProposal() {
        val registry = InMemorySkillRegistry()
        val distiller = SkillDistiller(registry)

        val trace = UnifiedTraceEvent(
            traceId = "trace_corr_1",
            sessionId = "sess_1",
            domain = SkillDomain.WORKSTATION,
            intentCluster = "edit_kotlin_file",
            intentSummary = "修改工作区 Kotlin 文件",
            keywords = listOf("kotlin", "patch"),
            steps = listOf(
                TraceStepRecord(
                    domain = SkillDomain.WORKSTATION,
                    capability = "workstation.apply_patch",
                    arguments = mapOf("path" to "Main.kt"),
                ),
            ),
            succeeded = true,
            tainted = false,
            userIntervention = UserIntervention(
                correctionText = "修改文件一律使用 apply_patch，不要用 echo 重定向",
                preferenceKey = "prefer_apply_patch",
            ),
            timestampEpochMs = 2_000L,
        )

        val res = distiller.ingestTrace(trace)
        assertTrue(res.accepted)
        assertEquals(1, res.updatedNudgeState.pendingCorrectionsAcc)
        assertEquals(1, res.generatedProposals.size)

        val proposal = res.generatedProposals.single()
        assertEquals(SkillProposalStatus.CANDIDATE, proposal.status)
        assertEquals(SkillLevel.L1_PREFERENCE, proposal.proposedSpec.tier0.level)
        assertTrue(proposal.proposedSpec.tier1.preferences.any { it.key == "prefer_apply_patch" })
        // Not yet activated until explicit human approval
        assertNull(registry.getSkill(proposal.targetSkillId))
    }

    @Test
    fun crossSession12CleanCallsTriggerL2ProposalAndScrubSensitiveSlotValues() {
        val registry = InMemorySkillRegistry()

        // Session 1: 6 clean tool calls (below threshold of 12)
        val distillerSession1 = SkillDistiller(registry)
        val trace1 = UnifiedTraceEvent(
            traceId = "trace_s1",
            sessionId = "sess_1",
            domain = SkillDomain.WORKSTATION,
            intentCluster = "deploy_staging",
            intentSummary = "运行单测并校验部署配置",
            keywords = listOf("deploy", "staging"),
            steps = List(6) { idx ->
                TraceStepRecord(
                    domain = SkillDomain.WORKSTATION,
                    capability = if (idx == 0) "workstation.read_file" else "workstation.run_command",
                    arguments = mapOf(
                        "path" to "config.yaml",
                        "api_key" to "sk-live-secret-99999",
                        "custom_otp" to "445566",
                    ),
                    sensitiveKeys = setOf("custom_otp"),
                    declaredRisk = SkillRiskTier.L1_LOW,
                )
            },
            succeeded = true,
            timestampEpochMs = 10_000L,
        )
        val res1 = distillerSession1.ingestTrace(trace1)
        assertTrue(res1.generatedProposals.isEmpty())
        assertEquals(6, registry.getNudgeState().cleanToolCallsAcc)

        // Session 2 (new distiller instance reading persisted cross-session SkillNudgeState): +6 clean calls -> 12 total & 2 cluster successes
        val distillerSession2 = SkillDistiller(registry)
        val trace2 = trace1.copy(traceId = "trace_s2", sessionId = "sess_2", timestampEpochMs = 20_000L)
        val res2 = distillerSession2.ingestTrace(trace2)

        assertEquals(1, res2.generatedProposals.size)
        val l2Proposal = res2.generatedProposals.single()
        assertEquals(SkillProposalStatus.CANDIDATE, l2Proposal.status)
        assertEquals(SkillLevel.L2_SKELETON, l2Proposal.proposedSpec.tier0.level)
        assertEquals(6, l2Proposal.proposedSpec.tier1.skeleton.size)

        // Sensitive values must be completely erased from skeleton args, slots, and stored clean traces
        val allArgValues = l2Proposal.proposedSpec.tier1.skeleton.flatMap { it.arguments.values }
        assertFalse(allArgValues.any { it.contains("sk-live-secret-99999") })
        assertFalse(allArgValues.any { it.contains("445566") })
        assertTrue(allArgValues.contains("{{api_key}}"))
        assertTrue(allArgValues.contains("{{custom_otp}}"))

        val apiKeySlot = l2Proposal.proposedSpec.tier1.slots.first { it.name == "api_key" }
        val otpSlot = l2Proposal.proposedSpec.tier1.slots.first { it.name == "custom_otp" }
        assertTrue(apiKeySlot.sensitive)
        assertNull(apiKeySlot.defaultValue)
        assertTrue(otpSlot.sensitive)
        assertNull(otpSlot.defaultValue)

        val storedTraceArgs = registry.listCleanTraces("deploy_staging").flatMap { t -> t.steps.flatMap { it.arguments.values } }
        assertFalse(storedTraceArgs.any { it.contains("sk-live-secret-99999") || it.contains("445566") })
    }

    @Test
    fun applyApprovedProposalUsesContentAddressedVersioningAndHardBlocksLockedSkills() {
        val registry = InMemorySkillRegistry()
        val distiller = SkillDistiller(registry)
        val curator = SkillCurator(registry)

        val corr1 = distiller.ingestTrace(
            UnifiedTraceEvent(
                traceId = "t1",
                sessionId = "s1",
                domain = SkillDomain.GUI,
                intentCluster = "compare_price",
                intentSummary = "比价规则",
                userIntervention = UserIntervention(correctionText = "始终按到手价从低到高排序", preferenceKey = "sort_order"),
                timestampEpochMs = 1_000L,
            ),
        ).generatedProposals.single()

        // Refuses without explicit human approval
        val unapproved = distiller.applyApprovedProposal(corr1.proposalId, approvedByUser = false, nowEpochMs = 1_100L)
        assertTrue(unapproved is ApplyProposalResult.Rejected)
        assertEquals(SkillDistiller.CODE_HUMAN_APPROVAL_REQUIRED, (unapproved as ApplyProposalResult.Rejected).code)

        // Explicit approval creates v1 with SHA-256 & CAS snapshot
        val appliedV1 = distiller.applyApprovedProposal(corr1.proposalId, approvedByUser = true, nowEpochMs = 1_200L)
            as ApplyProposalResult.Applied
        assertEquals(1, appliedV1.spec.governance.version)
        assertEquals(SkillLifecycle.ACTIVE, appliedV1.spec.governance.lifecycle)
        assertTrue(appliedV1.spec.governance.contentSha256.length == 64)
        assertEquals(appliedV1.spec.governance.contentSha256, appliedV1.snapshot.contentSha256)

        // Second correction generates patch proposal v2
        val corr2 = distiller.ingestTrace(
            UnifiedTraceEvent(
                traceId = "t2",
                sessionId = "s2",
                domain = SkillDomain.GUI,
                intentCluster = "compare_price",
                intentSummary = "比价规则",
                userIntervention = UserIntervention(correctionText = "排除预售超 7 天商品", preferenceKey = "exclude_presale"),
                timestampEpochMs = 2_000L,
            ),
        ).generatedProposals.single()

        // Lock the target skill via Host-UI privilege -> proposal merge MUST be hard-rejected with LOCKED_BY_USER
        val lockRes = curator.setLockedByHostUi(appliedV1.spec.skillId, locked = true, nowEpochMs = 2_100L)
        assertTrue(lockRes is CuratorOperationResult.Success)

        val blocked = distiller.applyApprovedProposal(corr2.proposalId, approvedByUser = true, nowEpochMs = 2_200L)
        assertTrue(blocked is ApplyProposalResult.Rejected)
        assertEquals(SkillDistiller.CODE_LOCKED_BY_USER, (blocked as ApplyProposalResult.Rejected).code)
        assertEquals(1, registry.getSkill(appliedV1.spec.skillId)?.governance?.version)

        // Unlock via Host-UI -> proposal now applies cleanly as v2 with distinct content SHA-256
        curator.setLockedByHostUi(appliedV1.spec.skillId, locked = false, nowEpochMs = 2_300L)
        val appliedV2 = distiller.applyApprovedProposal(corr2.proposalId, approvedByUser = true, nowEpochMs = 2_400L)
            as ApplyProposalResult.Applied
        assertEquals(2, appliedV2.spec.governance.version)
        assertNotEquals(appliedV1.spec.governance.contentSha256, appliedV2.spec.governance.contentSha256)
        assertEquals(2, registry.listVersionSnapshots(appliedV1.spec.skillId).size)
    }
}
