package org.mobileagent.v2.kernel.skill

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.skill.SkillAttachment
import org.mobileagent.v2.spi.skill.SkillAttachmentMeta
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGovernance
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.Tier0Index
import org.mobileagent.v2.spi.skill.Tier1Body
import org.mobileagent.v2.spi.skill.UserMemorySnapshot
import java.nio.charset.StandardCharsets

class SkillPromptFreezeBuilderTest {

    @Test
    fun producesDeterministicLexicographicalOrderAndImmutableKvPrefixSnapshot() {
        val registry = InMemorySkillRegistry()
        val builder = SkillPromptFreezeBuilder(registry)

        val skillZ = makeSkill("zeta.skill", requires = setOf("workstation.read_file"))
        val skillA = makeSkill("alpha.skill", requires = setOf("workstation.read_file"))
        val skillM = makeSkill("mid.skill", requires = setOf("workstation.read_file"), lifecycle = SkillLifecycle.STALE)
        val archived = makeSkill("archived.skill", lifecycle = SkillLifecycle.ARCHIVED)
        val untrusted = makeSkill("external.bad", origin = SkillOrigin.EXTERNAL_UNTRUSTED)

        val memory = UserMemorySnapshot(content = "偏好中文简洁回复；优先跑离线单测。", updatedAtEpochMs = 1_000L)
        registry.putUserMemory(memory)
        listOf(skillZ, skillA, skillM, archived, untrusted).forEach(registry::putSkill)

        val caps = setOf("workstation.read_file")
        val snapOrder1 = builder.buildFrozenSessionPrefix(
            memory = memory,
            skills = listOf(skillZ, skillM, skillA, archived, untrusted),
            availableCapabilities = caps,
            nowEpochMs = 2_000L,
        )
        val snapOrder2 = builder.buildFrozenSessionPrefix(
            memory = memory,
            skills = listOf(skillA, untrusted, skillZ, archived, skillM),
            availableCapabilities = caps,
            nowEpochMs = 2_000L,
        )

        // Deterministic lexicographical ordering & identical SHA-256 regardless of input order
        assertEquals(listOf("alpha.skill", "mid.skill", "zeta.skill"), snapOrder1.entries.map { it.skillId })
        assertEquals(snapOrder1.renderedPrefix, snapOrder2.renderedPrefix)
        assertEquals(snapOrder1.contentSha256, snapOrder2.contentSha256)
        assertFalse(snapOrder1.renderedPrefix.contains("archived.skill"))
        assertFalse(snapOrder1.renderedPrefix.contains("external.bad"))

        // Mutate underlying registry + call Tier 1 / Tier 2 tail disclosures -> frozen snapshot must stay byte-identical
        val prefixBefore = snapOrder1.renderedPrefix
        val shaBefore = snapOrder1.contentSha256
        val attBytes = "Detailed gradle troubleshooting steps".toByteArray(StandardCharsets.UTF_8)
        registry.putAttachment(
            "alpha.skill",
            SkillAttachment(
                meta = SkillAttachmentMeta(
                    refId = "guide_01",
                    title = "Gradle Guide",
                    sizeBytes = attBytes.size,
                    contentSha256 = SkillContentHasher.sha256Hex(attBytes),
                ),
                content = attBytes,
            ),
        )
        registry.putSkill(makeSkill("beta.newly_added", requires = setOf("workstation.read_file")))
        registry.putUserMemory(UserMemorySnapshot(content = "已更改的新便签", updatedAtEpochMs = 3_000L))

        val tier1 = builder.viewSkillTier1("alpha.skill") as Tier1DisclosureResult.Found
        assertTrue(tier1.renderedTier1.contains("alpha.skill"))
        val tier2 = builder.viewAttachmentTier2("alpha.skill", "guide_01") as Tier2AttachmentResult.Found
        assertEquals("Detailed gradle troubleshooting steps", tier2.contentText)

        // Frozen prefix remains byte-for-byte unchanged for KV Prefix Cache hit stability
        assertEquals(prefixBefore, snapOrder1.renderedPrefix)
        assertEquals(shaBefore, snapOrder1.contentSha256)
        assertEquals(listOf("alpha.skill", "mid.skill", "zeta.skill"), snapOrder1.entries.map { it.skillId })
    }

    @Test
    fun filtersByRequiresCapabilitiesAndSurfacesOrHidesFallbackSkillsAutomatically() {
        val registry = InMemorySkillRegistry()
        val builder = SkillPromptFreezeBuilder(registry)

        val primaryDeepLink = makeSkill(
            skillId = "gui.open_shop_deeplink",
            requires = setOf("gui.deeplink"),
        )
        val fallbackA11y = makeSkill(
            skillId = "gui.open_shop_a11y_fallback",
            requires = setOf("gui.accessibility"),
            fallbackFor = setOf("gui.deeplink"),
        )
        val needBoth = makeSkill(
            skillId = "workstation.patch_and_test",
            requires = setOf("workstation.apply_patch", "workstation.run_command"),
        )
        val allSkills = listOf(primaryDeepLink, fallbackA11y, needBoth)

        // Case 1: primary gui.deeplink IS available -> primary visible, fallback hidden
        val withPrimary = builder.buildFrozenSessionPrefix(
            memory = null,
            skills = allSkills,
            availableCapabilities = setOf("gui.deeplink", "gui.accessibility", "workstation.apply_patch"),
        )
        assertEquals(listOf("gui.open_shop_deeplink"), withPrimary.entries.map { it.skillId })

        // Case 2: primary gui.deeplink is UNAVAILABLE, gui.accessibility available -> fallback surfaces automatically
        val withoutPrimary = builder.buildFrozenSessionPrefix(
            memory = null,
            skills = allSkills,
            availableCapabilities = setOf("gui.accessibility", "workstation.apply_patch", "workstation.run_command"),
        )
        assertEquals(
            listOf("gui.open_shop_a11y_fallback", "workstation.patch_and_test"),
            withoutPrimary.entries.map { it.skillId },
        )

        // Case 3: neither primary nor fallback's required capability is available -> both hidden
        val noGuiCaps = builder.buildFrozenSessionPrefix(
            memory = null,
            skills = allSkills,
            availableCapabilities = setOf("workstation.apply_patch"),
        )
        assertTrue(noGuiCaps.entries.isEmpty())
    }

    private fun makeSkill(
        skillId: String,
        requires: Set<String> = emptySet(),
        fallbackFor: Set<String> = emptySet(),
        origin: SkillOrigin = SkillOrigin.AGENT_DISTILLED,
        trustState: SkillTrustState = SkillTrustState.TRUSTED,
        lifecycle: SkillLifecycle = SkillLifecycle.ACTIVE,
    ): SkillSpec = SkillSpec(
        schemaVersion = SkillSpec.SCHEMA_VERSION_1_1,
        tier0 = Tier0Index(
            skillId = skillId,
            title = "Title $skillId",
            domain = SkillDomain.WORKSTATION,
            level = SkillLevel.L2_SKELETON,
            summary = "Summary for $skillId",
            requiresCapabilities = requires,
            fallbackFor = fallbackFor,
        ),
        tier1 = Tier1Body(instructions = "Body for $skillId"),
        governance = SkillGovernance(
            origin = origin,
            trustState = trustState,
            lifecycle = lifecycle,
        ),
    )
}
