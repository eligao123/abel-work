package org.mobileagent.v2.kernel.skill

import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillRegistryPort
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.UserMemorySnapshot
import java.nio.charset.StandardCharsets

/** Immutable Tier 0 index entry projected into the frozen session prefix. */
data class FrozenSkillCatalogEntry(
    val skillId: String,
    val title: String,
    val domain: SkillDomain,
    val level: SkillLevel,
    val lifecycle: SkillLifecycle,
    val summary: String,
)

/**
 * Immutable KV-Prefix-Cache-friendly session prompt snapshot.
 * Once constructed, underlying registry changes never mutate [renderedPrefix] or [contentSha256].
 */
data class FrozenSkillPromptSnapshot(
    val memoryContent: String,
    val entries: List<FrozenSkillCatalogEntry>,
    val renderedPrefix: String,
    val contentSha256: String,
    val omittedByBudgetCount: Int,
    val frozenAtEpochMs: Long,
)

/** On-demand Tier 1 tail disclosure result (never mutates the frozen session prefix). */
sealed class Tier1DisclosureResult {
    data class Found(
        val skillId: String,
        val version: Int,
        val contentSha256: String,
        val renderedTier1: String,
        val spec: SkillSpec,
    ) : Tier1DisclosureResult()

    data class NotFound(
        val skillId: String,
        val reason: String,
    ) : Tier1DisclosureResult()

    data class Rejected(
        val skillId: String,
        val code: String,
        val reason: String,
    ) : Tier1DisclosureResult()
}

/** On-demand Tier 2 attachment tail disclosure result (strictly <= 8 KB, never mutates prefix). */
sealed class Tier2AttachmentResult {
    data class Found(
        val skillId: String,
        val refId: String,
        val mediaType: String,
        val sizeBytes: Int,
        val contentSha256: String,
        val contentText: String,
    ) : Tier2AttachmentResult()

    data class NotFound(
        val skillId: String,
        val refId: String,
        val reason: String,
    ) : Tier2AttachmentResult()

    data class Rejected(
        val skillId: String,
        val refId: String,
        val code: String,
        val reason: String,
    ) : Tier2AttachmentResult()
}

/**
 * Builds deterministic, KV-Prefix-Cache-frozen Tier 0 session prompts and serves
 * on-demand Tier 1 / Tier 2 tail disclosures without mutating the frozen prefix.
 */
class SkillPromptFreezeBuilder(
    private val registry: SkillRegistryPort,
    private val validator: SkillValidator = SkillValidator(),
) {

    /**
     * Builds an immutable [FrozenSkillPromptSnapshot] from bounded user memory and eligible skills:
     * - Strictly includes only `lifecycle in [ACTIVE, STALE]`, `trustState == TRUSTED`,
     *   `origin != EXTERNAL_UNTRUSTED`, and specs passing [SkillValidator].
     * - Enforces `requiresCapabilities` subset check against [availableCapabilities].
     * - Evaluates `fallbackFor`: fallback skills surface automatically when primary capabilities
     *   are unavailable and remain hidden while all primary capabilities are available.
     * - Sorts entries deterministically by `skillId` lexicographical order.
     */
    fun buildFrozenSessionPrefix(
        memory: UserMemorySnapshot?,
        skills: List<SkillSpec>,
        availableCapabilities: Set<String>,
        maxChars: Int = DEFAULT_MAX_PREFIX_CHARS,
        nowEpochMs: Long = 0L,
    ): FrozenSkillPromptSnapshot {
        require(maxChars > 0) { "maxChars must be positive" }
        val validatedMemory = if (memory != null) {
            val check = validator.validateUserMemory(memory)
            require(check.isValid) {
                check.errors.joinToString("; ") { "${it.code}: ${it.message}" }
            }
            memory.content
        } else {
            ""
        }

        val eligible = skills
            .filter { spec -> isVisibleForCapabilities(spec, availableCapabilities) }
            .sortedBy { it.tier0.skillId }

        val sb = StringBuilder()
        sb.append("[SKILL_PREFIX_V1.1]\n")
        if (validatedMemory.isNotBlank()) {
            sb.append("[USER_MEMORY]\n")
            sb.append(validatedMemory.trim()).append('\n')
        }
        sb.append("[TIER0_SKILL_CATALOG]\n")

        val includedEntries = mutableListOf<FrozenSkillCatalogEntry>()
        var omitted = 0
        for (spec in eligible) {
            val staleMark = if (spec.governance.lifecycle == SkillLifecycle.STALE) " [STALE]" else ""
            val line = "- ${spec.tier0.skillId} (${spec.tier0.domain.name}/${spec.tier0.level.name})$staleMark: ${spec.tier0.title} — ${spec.tier0.summary}\n"
            if (sb.length + line.length > maxChars) {
                omitted += 1
                continue
            }
            sb.append(line)
            includedEntries += FrozenSkillCatalogEntry(
                skillId = spec.tier0.skillId,
                title = spec.tier0.title,
                domain = spec.tier0.domain,
                level = spec.tier0.level,
                lifecycle = spec.governance.lifecycle,
                summary = spec.tier0.summary,
            )
        }
        if (includedEntries.isEmpty()) {
            val emptyLine = "(none)\n"
            if (sb.length + emptyLine.length <= maxChars) {
                sb.append(emptyLine)
            }
        }

        val rendered = sb.toString()
        val hash = SkillContentHasher.sha256Hex(rendered)
        return FrozenSkillPromptSnapshot(
            memoryContent = validatedMemory,
            entries = includedEntries.toList(),
            renderedPrefix = rendered,
            contentSha256 = hash,
            omittedByBudgetCount = omitted,
            frozenAtEpochMs = nowEpochMs,
        )
    }

    /** Convenience overload reading memory and skills from [registry]. */
    fun buildFrozenSessionPrefixFromRegistry(
        availableCapabilities: Set<String>,
        maxChars: Int = DEFAULT_MAX_PREFIX_CHARS,
        nowEpochMs: Long = 0L,
    ): FrozenSkillPromptSnapshot = buildFrozenSessionPrefix(
        memory = registry.getUserMemory(),
        skills = registry.listSkills(),
        availableCapabilities = availableCapabilities,
        maxChars = maxChars,
        nowEpochMs = nowEpochMs,
    )

    /**
     * Discloses Tier 1 details for tail tool-result injection.
     * Read-only: never modifies any previously constructed [FrozenSkillPromptSnapshot].
     */
    fun viewSkillTier1(skillId: String): Tier1DisclosureResult {
        val spec = registry.getSkill(skillId)
            ?: return Tier1DisclosureResult.NotFound(skillId, "Skill '$skillId' not found")
        if (spec.governance.origin == SkillOrigin.EXTERNAL_UNTRUSTED ||
            spec.governance.trustState != SkillTrustState.TRUSTED
        ) {
            return Tier1DisclosureResult.Rejected(
                skillId = skillId,
                code = SkillValidator.CODE_UNTRUSTED_SKILL_FORBIDDEN,
                reason = "Untrusted skill '$skillId' cannot be disclosed",
            )
        }
        val validation = validator.validateSkill(spec, requireActiveEligible = false)
        if (!validation.isValid) {
            val first = validation.errors.first()
            return Tier1DisclosureResult.Rejected(skillId, first.code, first.message)
        }

        val rendered = buildString {
            append("[SKILL_TIER1] ").append(spec.tier0.skillId)
                .append(" v").append(spec.governance.version)
                .append(" (").append(spec.tier0.domain.name).append('/').append(spec.tier0.level.name).append(")\n")
            append("Title: ").append(spec.tier0.title).append('\n')
            append("Instructions:\n").append(spec.tier1.instructions).append('\n')
            if (spec.tier1.slots.isNotEmpty()) {
                append("Slots:\n")
                for (slot in spec.tier1.slots) {
                    val sensTag = if (slot.sensitive) " [SENSITIVE]" else ""
                    val reqTag = if (slot.required) " [REQUIRED]" else ""
                    append("- ").append(slot.name).append(reqTag).append(sensTag)
                        .append(": ").append(slot.description).append('\n')
                }
            }
            if (spec.tier1.preferences.isNotEmpty()) {
                append("Preferences:\n")
                for (pref in spec.tier1.preferences) {
                    append("- ").append(pref.key).append(": ").append(pref.rule).append('\n')
                }
            }
            if (spec.tier1.skeleton.isNotEmpty()) {
                append("Skeleton:\n")
                for (step in spec.tier1.skeleton) {
                    append("- ").append(step.stepId).append(": ")
                        .append(step.domain.name).append('.').append(step.capability)
                        .append(" [risk=").append(step.declaredRisk.name)
                        .append(", on_mismatch=").append(step.onMismatch.name).append("]\n")
                }
            }
            if (spec.tier1.attachments.isNotEmpty()) {
                append("Attachments (view via Tier2):\n")
                for (att in spec.tier1.attachments.sortedBy { it.refId }) {
                    append("- ").append(att.refId).append(" (").append(att.sizeBytes)
                        .append(" B, ").append(att.mediaType).append("): ").append(att.title).append('\n')
                }
            }
        }
        val specHash = spec.governance.contentSha256.ifBlank { SkillContentHasher.hashSkillSpec(spec) }
        return Tier1DisclosureResult.Found(
            skillId = spec.skillId,
            version = spec.governance.version,
            contentSha256 = specHash,
            renderedTier1 = rendered,
            spec = spec,
        )
    }

    /**
     * Discloses a bounded Tier 2 attachment (<= 8 KB) for tail tool-result injection.
     * Read-only: never modifies any previously constructed [FrozenSkillPromptSnapshot].
     */
    fun viewAttachmentTier2(skillId: String, refId: String): Tier2AttachmentResult {
        val spec = registry.getSkill(skillId)
            ?: return Tier2AttachmentResult.NotFound(skillId, refId, "Skill '$skillId' not found")
        if (spec.governance.origin == SkillOrigin.EXTERNAL_UNTRUSTED ||
            spec.governance.trustState != SkillTrustState.TRUSTED
        ) {
            return Tier2AttachmentResult.Rejected(
                skillId = skillId,
                refId = refId,
                code = SkillValidator.CODE_UNTRUSTED_SKILL_FORBIDDEN,
                reason = "Untrusted skill '$skillId' attachment disclosure blocked",
            )
        }
        val attachment = registry.getAttachment(skillId, refId)
            ?: return Tier2AttachmentResult.NotFound(skillId, refId, "Attachment '$refId' not found for skill '$skillId'")
        val check = validator.validateAttachment(attachment)
        if (!check.isValid) {
            val first = check.errors.first()
            return Tier2AttachmentResult.Rejected(skillId, refId, first.code, first.message)
        }
        val actualSha = SkillContentHasher.sha256Hex(attachment.content)
        return Tier2AttachmentResult.Found(
            skillId = skillId,
            refId = refId,
            mediaType = attachment.meta.mediaType,
            sizeBytes = attachment.content.size,
            contentSha256 = actualSha,
            contentText = String(attachment.content, StandardCharsets.UTF_8),
        )
    }

    internal fun isVisibleForCapabilities(
        spec: SkillSpec,
        availableCapabilities: Set<String>,
    ): Boolean {
        if (!validator.isEligibleForActiveCatalog(spec)) return false
        if (!availableCapabilities.containsAll(spec.tier0.requiresCapabilities)) return false
        val primaryCaps = spec.tier0.fallbackFor
        if (primaryCaps.isNotEmpty() && availableCapabilities.containsAll(primaryCaps)) {
            return false
        }
        return true
    }

    companion object {
        const val DEFAULT_MAX_PREFIX_CHARS: Int = 6_000
    }
}
