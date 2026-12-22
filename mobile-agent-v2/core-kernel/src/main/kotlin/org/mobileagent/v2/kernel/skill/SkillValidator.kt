package org.mobileagent.v2.kernel.skill

import org.mobileagent.v2.spi.skill.DistillSourcePolicy
import org.mobileagent.v2.spi.skill.SkillAttachment
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.UserMemorySnapshot
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/** Deterministic SHA-256 content-addressing helper for skills, memories, and frozen prompt snapshots. */
object SkillContentHasher {
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(StandardCharsets.UTF_8))

    fun hashUserMemory(content: String): String = sha256Hex(content)

    /**
     * Computes a canonical content-addressed SHA-256 over the immutable behavioral specification
     * (`schemaVersion`, `tier0`, `tier1`, `safetyInvariants`) independent of mutable runtime telemetry.
     */
    fun hashSkillSpec(spec: SkillSpec): String {
        val canonical = buildString {
            append("schema=").append(spec.schemaVersion).append('\n')
            append("id=").append(spec.tier0.skillId).append('\n')
            append("title=").append(spec.tier0.title).append('\n')
            append("domain=").append(spec.tier0.domain.name).append('\n')
            append("level=").append(spec.tier0.level.name).append('\n')
            append("summary=").append(spec.tier0.summary).append('\n')
            append("keywords=").append(spec.tier0.triggerKeywords.sorted().joinToString("\u001F")).append('\n')
            append("hints=").append(spec.tier0.contextHints.sorted().joinToString("\u001F")).append('\n')
            append("requires=").append(spec.tier0.requiresCapabilities.sorted().joinToString("\u001F")).append('\n')
            append("fallbackFor=").append(spec.tier0.fallbackFor.sorted().joinToString("\u001F")).append('\n')
            append("instructions=").append(spec.tier1.instructions).append('\n')
            for (slot in spec.tier1.slots.sortedBy { it.name }) {
                append("slot=").append(slot.name)
                    .append('|').append(slot.description)
                    .append('|').append(slot.required)
                    .append('|').append(slot.sensitive)
                    .append('|').append(if (slot.sensitive) "" else slot.defaultValue.orEmpty())
                    .append('\n')
            }
            for (pref in spec.tier1.preferences.sortedBy { it.key }) {
                append("pref=").append(pref.key)
                    .append('|').append(pref.rule)
                    .append('|').append(pref.rationale)
                    .append('\n')
            }
            for (step in spec.tier1.skeleton) {
                append("step=").append(step.stepId)
                    .append('|').append(step.domain.name)
                    .append('|').append(step.capability)
                    .append('|').append(step.declaredRisk.name)
                    .append('|').append(step.onMismatch.name)
                val sortedArgs = step.arguments.entries.sortedBy { it.key }
                    .joinToString("\u001F") { "${it.key}=${it.value}" }
                append('|').append(sortedArgs)
                step.assertion?.let { a ->
                    val sortedParams = a.params.entries.sortedBy { it.key }
                        .joinToString("\u001F") { "${it.key}=${it.value}" }
                    append("|assert=").append(a.assertionType)
                        .append(':').append(a.expected)
                        .append(':').append(sortedParams)
                }
                append('\n')
            }
            for (att in spec.tier1.attachments.sortedBy { it.refId }) {
                append("att=").append(att.refId)
                    .append('|').append(att.mediaType)
                    .append('|').append(att.sizeBytes)
                    .append('|').append(att.contentSha256)
                    .append('\n')
            }
            append("inv=").append(spec.safetyInvariants.neverBypassGate)
                .append('|').append(spec.safetyInvariants.maxAutoRisk.name)
                .append('|').append(spec.safetyInvariants.distillSourcePolicy.name)
                .append('\n')
        }
        return sha256Hex(canonical)
    }
}

/** Structured fail-closed validation failure returned by [SkillValidator]. */
data class SkillValidationError(
    val code: String,
    val field: String,
    val message: String,
)

/** Validation outcome; [isValid] is true only when [errors] is empty. */
data class SkillValidationResult(
    val errors: List<SkillValidationError>,
) {
    val isValid: Boolean get() = errors.isEmpty()

    companion object {
        val OK: SkillValidationResult = SkillValidationResult(emptyList())
    }
}

/**
 * Kernel-level fail-closed validator enforcing all SkillSpec 1.1 safety invariants,
 * user memory bounds, Tier 2 attachment limits, and trust boundaries.
 */
class SkillValidator {

    fun validateSkill(
        spec: SkillSpec,
        requireActiveEligible: Boolean = false,
    ): SkillValidationResult {
        val errors = mutableListOf<SkillValidationError>()

        if (spec.schemaVersion != SkillSpec.SCHEMA_VERSION_1_1) {
            errors += SkillValidationError(
                code = CODE_UNSUPPORTED_SCHEMA,
                field = "schemaVersion",
                message = "Unsupported schemaVersion '${spec.schemaVersion}'; expected '${SkillSpec.SCHEMA_VERSION_1_1}'",
            )
        }
        if (spec.tier0.skillId.isBlank() || !SKILL_ID_PATTERN.matches(spec.tier0.skillId)) {
            errors += SkillValidationError(
                code = CODE_INVALID_SKILL_ID,
                field = "tier0.skillId",
                message = "skillId must be a non-blank safe identifier matching [a-zA-Z0-9._-]+",
            )
        }
        if (spec.tier0.title.isBlank()) {
            errors += SkillValidationError(
                code = CODE_EMPTY_TITLE,
                field = "tier0.title",
                message = "tier0.title must not be blank",
            )
        }
        if (spec.tier0.summary.isBlank()) {
            errors += SkillValidationError(
                code = CODE_EMPTY_SUMMARY,
                field = "tier0.summary",
                message = "tier0.summary must not be blank",
            )
        }

        // Mandatory safety invariants (fail-closed)
        if (!spec.safetyInvariants.neverBypassGate) {
            errors += SkillValidationError(
                code = CODE_SAFETY_BYPASS_FORBIDDEN,
                field = "safetyInvariants.neverBypassGate",
                message = "Skill must declare safetyInvariants.neverBypassGate == true",
            )
        }
        if (spec.safetyInvariants.maxAutoRisk.exceedsL1()) {
            errors += SkillValidationError(
                code = CODE_AUTO_L2_FORBIDDEN,
                field = "safetyInvariants.maxAutoRisk",
                message = "Skill cannot declare maxAutoRisk > L1_LOW (attempted ${spec.safetyInvariants.maxAutoRisk.name})",
            )
        }
        if (spec.safetyInvariants.distillSourcePolicy != DistillSourcePolicy.CLEAN_TRACES_ONLY) {
            errors += SkillValidationError(
                code = CODE_TAINTED_DISTILL_POLICY_FORBIDDEN,
                field = "safetyInvariants.distillSourcePolicy",
                message = "Skill must declare distillSourcePolicy == CLEAN_TRACES_ONLY",
            )
        }

        // Trust boundary: untrusted external skills may never enter active/stale catalogs
        val entersActiveCatalog = requireActiveEligible ||
            spec.governance.lifecycle == SkillLifecycle.ACTIVE ||
            spec.governance.lifecycle == SkillLifecycle.STALE
        if (entersActiveCatalog &&
            (spec.governance.origin == SkillOrigin.EXTERNAL_UNTRUSTED ||
                spec.governance.trustState != SkillTrustState.TRUSTED)
        ) {
            errors += SkillValidationError(
                code = CODE_UNTRUSTED_SKILL_FORBIDDEN,
                field = "governance.trustState",
                message = "Untrusted or EXTERNAL_UNTRUSTED skill '${spec.skillId}' is forbidden in active catalog",
            )
        }

        // Slot validation: no duplicate names, and sensitive slots must never carry default values
        val seenSlots = mutableSetOf<String>()
        for (slot in spec.tier1.slots) {
            if (slot.name.isBlank()) {
                errors += SkillValidationError(
                    code = CODE_INVALID_SLOT,
                    field = "tier1.slots",
                    message = "Slot name must not be blank",
                )
            } else if (!seenSlots.add(slot.name)) {
                errors += SkillValidationError(
                    code = CODE_DUPLICATE_SLOT,
                    field = "tier1.slots.${slot.name}",
                    message = "Duplicate slot name '${slot.name}'",
                )
            }
            if (slot.sensitive && slot.defaultValue != null) {
                errors += SkillValidationError(
                    code = CODE_SENSITIVE_SLOT_DEFAULT_FORBIDDEN,
                    field = "tier1.slots.${slot.name}.defaultValue",
                    message = "Sensitive slot '${slot.name}' must not declare a defaultValue",
                )
            }
        }

        // Attachment metadata size bounds (<= 8 KB per attachment)
        val seenRefs = mutableSetOf<String>()
        for (att in spec.tier1.attachments) {
            if (att.refId.isBlank() || !seenRefs.add(att.refId)) {
                errors += SkillValidationError(
                    code = CODE_INVALID_ATTACHMENT_META,
                    field = "tier1.attachments.${att.refId}",
                    message = "Attachment refId must be non-blank and unique",
                )
            }
            if (att.sizeBytes < 0 || att.sizeBytes > MAX_ATTACHMENT_BYTES) {
                errors += SkillValidationError(
                    code = CODE_ATTACHMENT_TOO_LARGE,
                    field = "tier1.attachments.${att.refId}.sizeBytes",
                    message = "Attachment '${att.refId}' size ${att.sizeBytes} bytes exceeds $MAX_ATTACHMENT_BYTES byte limit",
                )
            }
        }

        return SkillValidationResult(errors)
    }

    fun validateUserMemory(snapshot: UserMemorySnapshot): SkillValidationResult {
        if (snapshot.content.length > MAX_USER_MEMORY_CHARS) {
            return SkillValidationResult(
                listOf(
                    SkillValidationError(
                        code = CODE_USER_MEMORY_TOO_LONG,
                        field = "userMemory.content",
                        message = "User memory length ${snapshot.content.length} exceeds hard cap of $MAX_USER_MEMORY_CHARS chars; please compress or merge entries before saving.",
                    ),
                ),
            )
        }
        return SkillValidationResult.OK
    }

    fun validateAttachment(attachment: SkillAttachment): SkillValidationResult {
        val errors = mutableListOf<SkillValidationError>()
        if (attachment.meta.refId.isBlank()) {
            errors += SkillValidationError(
                code = CODE_INVALID_ATTACHMENT_META,
                field = "meta.refId",
                message = "Attachment refId must not be blank",
            )
        }
        if (attachment.content.size > MAX_ATTACHMENT_BYTES || attachment.meta.sizeBytes > MAX_ATTACHMENT_BYTES) {
            errors += SkillValidationError(
                code = CODE_ATTACHMENT_TOO_LARGE,
                field = "content",
                message = "Attachment '${attachment.meta.refId}' size ${attachment.content.size} bytes exceeds hard cap of $MAX_ATTACHMENT_BYTES bytes",
            )
        }
        if (attachment.content.size != attachment.meta.sizeBytes) {
            errors += SkillValidationError(
                code = CODE_ATTACHMENT_SIZE_MISMATCH,
                field = "meta.sizeBytes",
                message = "Attachment metadata sizeBytes (${attachment.meta.sizeBytes}) does not match actual payload (${attachment.content.size})",
            )
        }
        if (attachment.meta.contentSha256.isNotBlank()) {
            val actual = SkillContentHasher.sha256Hex(attachment.content)
            if (!actual.equals(attachment.meta.contentSha256, ignoreCase = true)) {
                errors += SkillValidationError(
                    code = CODE_ATTACHMENT_HASH_MISMATCH,
                    field = "meta.contentSha256",
                    message = "Attachment '${attachment.meta.refId}' SHA-256 mismatch",
                )
            }
        }
        return SkillValidationResult(errors)
    }

    /** True only when the skill passes all safety invariants, is trusted, and is in ACTIVE/STALE lifecycle. */
    fun isEligibleForActiveCatalog(spec: SkillSpec): Boolean {
        if (spec.governance.lifecycle != SkillLifecycle.ACTIVE &&
            spec.governance.lifecycle != SkillLifecycle.STALE
        ) {
            return false
        }
        if (spec.governance.origin == SkillOrigin.EXTERNAL_UNTRUSTED ||
            spec.governance.trustState != SkillTrustState.TRUSTED
        ) {
            return false
        }
        return validateSkill(spec, requireActiveEligible = true).isValid
    }

    companion object {
        const val MAX_USER_MEMORY_CHARS: Int = 1_800
        const val MAX_ATTACHMENT_BYTES: Int = 8_192

        const val CODE_UNSUPPORTED_SCHEMA: String = "UNSUPPORTED_SCHEMA"
        const val CODE_INVALID_SKILL_ID: String = "INVALID_SKILL_ID"
        const val CODE_EMPTY_TITLE: String = "EMPTY_TITLE"
        const val CODE_EMPTY_SUMMARY: String = "EMPTY_SUMMARY"
        const val CODE_SAFETY_BYPASS_FORBIDDEN: String = "SAFETY_BYPASS_FORBIDDEN"
        const val CODE_AUTO_L2_FORBIDDEN: String = "AUTO_L2_FORBIDDEN"
        const val CODE_TAINTED_DISTILL_POLICY_FORBIDDEN: String = "TAINTED_DISTILL_POLICY_FORBIDDEN"
        const val CODE_UNTRUSTED_SKILL_FORBIDDEN: String = "UNTRUSTED_SKILL_FORBIDDEN"
        const val CODE_INVALID_SLOT: String = "INVALID_SLOT"
        const val CODE_DUPLICATE_SLOT: String = "DUPLICATE_SLOT"
        const val CODE_SENSITIVE_SLOT_DEFAULT_FORBIDDEN: String = "SENSITIVE_SLOT_DEFAULT_FORBIDDEN"
        const val CODE_INVALID_ATTACHMENT_META: String = "INVALID_ATTACHMENT_META"
        const val CODE_ATTACHMENT_TOO_LARGE: String = "ATTACHMENT_TOO_LARGE"
        const val CODE_ATTACHMENT_SIZE_MISMATCH: String = "ATTACHMENT_SIZE_MISMATCH"
        const val CODE_ATTACHMENT_HASH_MISMATCH: String = "ATTACHMENT_HASH_MISMATCH"
        const val CODE_USER_MEMORY_TOO_LONG: String = "USER_MEMORY_TOO_LONG"

        private val SKILL_ID_PATTERN = Regex("^[a-zA-Z0-9._-]+$")
    }
}
