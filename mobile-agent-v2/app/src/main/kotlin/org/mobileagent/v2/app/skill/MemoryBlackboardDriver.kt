package org.mobileagent.v2.app.skill

import org.mobileagent.v2.kernel.skill.SkillPromptFreezeBuilder
import org.mobileagent.v2.kernel.skill.Tier1DisclosureResult
import org.mobileagent.v2.kernel.skill.Tier2AttachmentResult
import org.mobileagent.v2.spi.skill.AssertionEvaluation
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.CapabilityDriver
import org.mobileagent.v2.spi.skill.CapabilityExecutionResult
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillStepAssertion
import java.util.Locale

/**
 * [CapabilityDriver] for `domain = "memory"` providing structured cross-step blackboard
 * storage and session-snapshot user note / Tier 1 / Tier 2 tail reads without ever mutating
 * the frozen session System Prompt prefix.
 */
class MemoryBlackboardDriver(
    private val promptFreezeBuilder: SkillPromptFreezeBuilder,
    private val frozenSessionUserNoteProvider: () -> String,
) : CapabilityDriver {

    override val domain: SkillDomain = SkillDomain.GENERAL

    val domainLabel: String = DOMAIN_LABEL

    override val supportedCapabilities: Set<String> = ALL_CAPABILITIES

    private val lock = Any()
    private val blackboard = linkedMapOf<String, String>()

    fun snapshotEntries(): Map<String, String> = synchronized(lock) {
        blackboard.toMap()
    }

    fun clearSessionBlackboard() = synchronized(lock) {
        blackboard.clear()
    }

    override fun execute(call: CapabilityCall): CapabilityExecutionResult = when (call.capability) {
        CAP_WRITE -> executeWrite(call)
        CAP_READ -> executeRead(call)
        CAP_DELETE -> executeDelete(call)
        CAP_READ_USER_NOTE -> executeReadFrozenUserNote()
        CAP_VIEW_TIER1 -> executeViewTier1(call)
        CAP_VIEW_TIER2 -> executeViewTier2(call)
        else -> CapabilityExecutionResult(false, errorCode = "UNKNOWN_MEMORY_CAPABILITY")
    }

    override fun evaluateAssertion(
        assertion: SkillStepAssertion,
        call: CapabilityCall,
        result: CapabilityExecutionResult,
    ): AssertionEvaluation = when (assertion.assertionType) {
        "key_exists" -> {
            val present = synchronized(lock) { assertion.expected in blackboard }
            AssertionEvaluation(present, if (present) "present" else "missing ${assertion.expected}")
        }
        "equals" -> AssertionEvaluation(
            passed = result.success && result.output == assertion.expected,
            detail = "actual=${result.output.take(64)}",
        )
        "contains" -> AssertionEvaluation(
            passed = result.success && result.output.contains(assertion.expected),
            detail = if (result.output.contains(assertion.expected)) "matched" else "missing '${assertion.expected}'",
        )
        "non_empty" -> AssertionEvaluation(
            passed = result.success && result.output.isNotBlank(),
            detail = "len=${result.output.length}",
        )
        else -> AssertionEvaluation(result.success, if (result.success) "OK" else result.errorCode ?: "FAILED")
    }

    private fun executeWrite(call: CapabilityCall): CapabilityExecutionResult {
        val key = call.arguments["key"]?.trim().orEmpty()
        val value = call.arguments["value"].orEmpty()
        if (key.isEmpty()) {
            return CapabilityExecutionResult(false, output = "Blackboard key must not be blank", errorCode = "INVALID_KEY")
        }
        if (isSensitiveKey(key)) {
            return CapabilityExecutionResult(
                success = false,
                output = "Sensitive key '$key' is forbidden on memory blackboard",
                errorCode = "SENSITIVE_KEY_FORBIDDEN",
            )
        }
        if (value.length > MAX_VALUE_CHARS) {
            return CapabilityExecutionResult(
                success = false,
                output = "Blackboard value exceeds $MAX_VALUE_CHARS character cap",
                errorCode = "VALUE_TOO_LARGE",
            )
        }
        synchronized(lock) {
            if (key !in blackboard && blackboard.size >= MAX_BLACKBOARD_KEYS) {
                return CapabilityExecutionResult(
                    success = false,
                    output = "Blackboard key limit ($MAX_BLACKBOARD_KEYS) reached",
                    errorCode = "BLACKBOARD_FULL",
                )
            }
            blackboard[key] = value
        }
        return CapabilityExecutionResult(
            success = true,
            output = "stored:$key",
            metadata = mapOf("key" to key, "length" to value.length.toString()),
        )
    }

    private fun executeRead(call: CapabilityCall): CapabilityExecutionResult {
        val key = call.arguments["key"]?.trim().orEmpty()
        return synchronized(lock) {
            if (key.isEmpty()) {
                val dump = blackboard.entries.joinToString("\n") { "${it.key}=${it.value}" }
                CapabilityExecutionResult(true, output = dump, metadata = mapOf("keys" to blackboard.size.toString()))
            } else {
                val value = blackboard[key]
                if (value == null) {
                    CapabilityExecutionResult(false, output = "Key '$key' not found", errorCode = "KEY_NOT_FOUND")
                } else {
                    CapabilityExecutionResult(true, output = value, metadata = mapOf("key" to key))
                }
            }
        }
    }

    private fun executeDelete(call: CapabilityCall): CapabilityExecutionResult {
        val key = call.arguments["key"]?.trim().orEmpty()
        if (key.isEmpty()) {
            return CapabilityExecutionResult(false, output = "Key must not be blank", errorCode = "INVALID_KEY")
        }
        val removed = synchronized(lock) { blackboard.remove(key) != null }
        return CapabilityExecutionResult(
            success = removed,
            output = if (removed) "deleted:$key" else "Key '$key' not found",
            errorCode = if (removed) null else "KEY_NOT_FOUND",
        )
    }

    private fun executeReadFrozenUserNote(): CapabilityExecutionResult {
        val frozenNote = frozenSessionUserNoteProvider()
        return CapabilityExecutionResult(
            success = true,
            output = frozenNote,
            metadata = mapOf("length" to frozenNote.length.toString()),
        )
    }

    private fun executeViewTier1(call: CapabilityCall): CapabilityExecutionResult {
        val skillId = call.arguments["skill_id"]?.trim().orEmpty()
        return when (val res = promptFreezeBuilder.viewSkillTier1(skillId)) {
            is Tier1DisclosureResult.Found -> CapabilityExecutionResult(
                success = true,
                output = res.renderedTier1,
                metadata = mapOf("skill_id" to res.skillId, "version" to res.version.toString()),
            )
            is Tier1DisclosureResult.NotFound -> CapabilityExecutionResult(
                success = false,
                output = res.reason,
                errorCode = "SKILL_NOT_FOUND",
            )
            is Tier1DisclosureResult.Rejected -> CapabilityExecutionResult(
                success = false,
                output = res.reason,
                errorCode = res.code,
            )
        }
    }

    private fun executeViewTier2(call: CapabilityCall): CapabilityExecutionResult {
        val skillId = call.arguments["skill_id"]?.trim().orEmpty()
        val refId = call.arguments["ref_id"]?.trim().orEmpty()
        return when (val res = promptFreezeBuilder.viewAttachmentTier2(skillId, refId)) {
            is Tier2AttachmentResult.Found -> CapabilityExecutionResult(
                success = true,
                output = res.contentText,
                metadata = mapOf(
                    "skill_id" to res.skillId,
                    "ref_id" to res.refId,
                    "size_bytes" to res.sizeBytes.toString(),
                    "sha256" to res.contentSha256,
                ),
            )
            is Tier2AttachmentResult.NotFound -> CapabilityExecutionResult(
                success = false,
                output = res.reason,
                errorCode = "ATTACHMENT_NOT_FOUND",
            )
            is Tier2AttachmentResult.Rejected -> CapabilityExecutionResult(
                success = false,
                output = res.reason,
                errorCode = res.code,
            )
        }
    }

    private fun isSensitiveKey(key: String): Boolean {
        val lower = key.lowercase(Locale.ROOT)
        return SENSITIVE_KEY_TOKENS.any { lower.contains(it) }
    }

    companion object {
        const val DOMAIN_LABEL: String = "memory"
        const val CAP_WRITE: String = "memory.write"
        const val CAP_READ: String = "memory.read"
        const val CAP_DELETE: String = "memory.delete"
        const val CAP_READ_USER_NOTE: String = "memory.read_user_note"
        const val CAP_VIEW_TIER1: String = "memory.view_skill_tier1"
        const val CAP_VIEW_TIER2: String = "memory.view_attachment_tier2"

        val ALL_CAPABILITIES: Set<String> = setOf(
            CAP_WRITE,
            CAP_READ,
            CAP_DELETE,
            CAP_READ_USER_NOTE,
            CAP_VIEW_TIER1,
            CAP_VIEW_TIER2,
        )

        private const val MAX_VALUE_CHARS = 2_048
        private const val MAX_BLACKBOARD_KEYS = 64
        private val SENSITIVE_KEY_TOKENS = listOf(
            "password", "passwd", "secret", "token", "api_key", "apikey", "otp", "pin", "cvv", "cookie", "auth",
        )
    }
}
