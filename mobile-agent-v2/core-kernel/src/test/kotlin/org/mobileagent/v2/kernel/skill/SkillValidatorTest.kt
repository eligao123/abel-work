package org.mobileagent.v2.kernel.skill

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.skill.DistillSourcePolicy
import org.mobileagent.v2.spi.skill.SafetyInvariants
import org.mobileagent.v2.spi.skill.SkillAttachment
import org.mobileagent.v2.spi.skill.SkillAttachmentMeta
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGovernance
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillRiskTier
import org.mobileagent.v2.spi.skill.SkillSlotSpec
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.Tier0Index
import org.mobileagent.v2.spi.skill.Tier1Body
import org.mobileagent.v2.spi.skill.UserMemorySnapshot

class SkillValidatorTest {

    private val validator = SkillValidator()

    @Test
    fun rejectsAutoL2BypassAndUntrustedDistillInvariants() {
        val autoL2Skill = baseTrustedSkill().copy(
            safetyInvariants = SafetyInvariants(
                neverBypassGate = true,
                maxAutoRisk = SkillRiskTier.L2_HIGH,
                distillSourcePolicy = DistillSourcePolicy.CLEAN_TRACES_ONLY,
            ),
        )
        val autoL2Result = validator.validateSkill(autoL2Skill)
        assertFalse(autoL2Result.isValid)
        assertTrue(autoL2Result.errors.any { it.code == SkillValidator.CODE_AUTO_L2_FORBIDDEN })

        val bypassSkill = baseTrustedSkill().copy(
            safetyInvariants = SafetyInvariants(
                neverBypassGate = false,
                maxAutoRisk = SkillRiskTier.L1_LOW,
                distillSourcePolicy = DistillSourcePolicy.CLEAN_TRACES_ONLY,
            ),
        )
        val bypassResult = validator.validateSkill(bypassSkill)
        assertFalse(bypassResult.isValid)
        assertTrue(bypassResult.errors.any { it.code == SkillValidator.CODE_SAFETY_BYPASS_FORBIDDEN })

        val taintedPolicySkill = baseTrustedSkill().copy(
            safetyInvariants = SafetyInvariants(
                neverBypassGate = true,
                maxAutoRisk = SkillRiskTier.L1_LOW,
                distillSourcePolicy = DistillSourcePolicy.ALLOW_UNTRUSTED,
            ),
        )
        val taintedResult = validator.validateSkill(taintedPolicySkill)
        assertFalse(taintedResult.isValid)
        assertTrue(taintedResult.errors.any { it.code == SkillValidator.CODE_TAINTED_DISTILL_POLICY_FORBIDDEN })
    }

    @Test
    fun enforcesUserMemory1800CharHardCap() {
        val exactOk = UserMemorySnapshot(content = "a".repeat(1_800), updatedAtEpochMs = 100L)
        assertTrue(validator.validateUserMemory(exactOk).isValid)

        val overLimit = UserMemorySnapshot(content = "a".repeat(1_801), updatedAtEpochMs = 100L)
        val res = validator.validateUserMemory(overLimit)
        assertFalse(res.isValid)
        assertTrue(res.errors.any { it.code == SkillValidator.CODE_USER_MEMORY_TOO_LONG })
        assertTrue(res.errors.first().message.contains("compress", ignoreCase = true))
    }

    @Test
    fun enforcesTier2Attachment8KbHardLimitAndHashIntegrity() {
        val exactBytes = ByteArray(8_192) { 0x41 }
        val exactSha = SkillContentHasher.sha256Hex(exactBytes)
        val okAttachment = SkillAttachment(
            meta = SkillAttachmentMeta(
                refId = "doc_8k",
                title = "8KB checklist",
                sizeBytes = 8_192,
                contentSha256 = exactSha,
            ),
            content = exactBytes,
        )
        assertTrue(validator.validateAttachment(okAttachment).isValid)

        val oversizedBytes = ByteArray(8_193) { 0x42 }
        val overAttachment = SkillAttachment(
            meta = SkillAttachmentMeta(
                refId = "doc_over",
                title = "Too large",
                sizeBytes = 8_193,
                contentSha256 = SkillContentHasher.sha256Hex(oversizedBytes),
            ),
            content = oversizedBytes,
        )
        val overRes = validator.validateAttachment(overAttachment)
        assertFalse(overRes.isValid)
        assertTrue(overRes.errors.any { it.code == SkillValidator.CODE_ATTACHMENT_TOO_LARGE })

        val badMetaSkill = baseTrustedSkill().copy(
            tier1 = Tier1Body(
                instructions = "check",
                attachments = listOf(overAttachment.meta),
            ),
        )
        assertFalse(validator.validateSkill(badMetaSkill).isValid)
    }

    @Test
    fun blocksUntrustedExternalSkillsAndSensitiveSlotDefaults() {
        val externalSkill = baseTrustedSkill().copy(
            governance = SkillGovernance(
                origin = SkillOrigin.EXTERNAL_UNTRUSTED,
                trustState = SkillTrustState.TRUSTED,
                lifecycle = SkillLifecycle.ACTIVE,
            ),
        )
        assertFalse(validator.isEligibleForActiveCatalog(externalSkill))
        val extRes = validator.validateSkill(externalSkill, requireActiveEligible = true)
        assertFalse(extRes.isValid)
        assertTrue(extRes.errors.any { it.code == SkillValidator.CODE_UNTRUSTED_SKILL_FORBIDDEN })

        val untrustedSkill = baseTrustedSkill().copy(
            governance = SkillGovernance(
                origin = SkillOrigin.AGENT_DISTILLED,
                trustState = SkillTrustState.UNTRUSTED,
                lifecycle = SkillLifecycle.ACTIVE,
            ),
        )
        assertFalse(validator.isEligibleForActiveCatalog(untrustedSkill))
        assertFalse(validator.validateSkill(untrustedSkill, requireActiveEligible = true).isValid)

        val sensitiveDefaultSkill = baseTrustedSkill().copy(
            tier1 = Tier1Body(
                instructions = "login",
                slots = listOf(
                    SkillSlotSpec(
                        name = "api_token",
                        description = "API token",
                        required = true,
                        sensitive = true,
                        defaultValue = "sk-hardcoded-leak",
                    ),
                ),
            ),
        )
        val slotRes = validator.validateSkill(sensitiveDefaultSkill)
        assertFalse(slotRes.isValid)
        assertTrue(slotRes.errors.any { it.code == SkillValidator.CODE_SENSITIVE_SLOT_DEFAULT_FORBIDDEN })
    }

    private fun baseTrustedSkill(): SkillSpec = SkillSpec(
        schemaVersion = SkillSpec.SCHEMA_VERSION_1_1,
        tier0 = Tier0Index(
            skillId = "workstation.safe_check",
            title = "Safe Check",
            domain = SkillDomain.WORKSTATION,
            level = SkillLevel.L2_SKELETON,
            summary = "Runs safe checks",
        ),
        tier1 = Tier1Body(instructions = "Inspect files and run tests"),
        governance = SkillGovernance(
            origin = SkillOrigin.AGENT_DISTILLED,
            trustState = SkillTrustState.TRUSTED,
            lifecycle = SkillLifecycle.ACTIVE,
        ),
        safetyInvariants = SafetyInvariants(),
    )
}
