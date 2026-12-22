package org.mobileagent.v2.app.tool.approval

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.cloud.CanonicalJsonSerializer
import org.mobileagent.v2.spi.SignedActionToken
import org.mobileagent.v2.spi.TokenSignatureVerifier
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

enum class ApprovalHardwareTier { STRONGBOX, TEE, SOFTWARE, UNAVAILABLE }

data class HighRiskApprovalBinding(
    val toolName: String,
    val argsSha256: String,
    val expectedFingerprint: String,
    val captureId: String,
    val planId: String,
    val subtaskId: String,
    val callId: String,
    val deadlineMs: Long,
) {
    fun canonicalPayload(): ByteArray = CanonicalJsonSerializer.encode(
        linkedMapOf(
            "tool_name" to toolName.trim().lowercase(),
            "args_sha256" to argsSha256.lowercase(),
            "expected_fingerprint" to expectedFingerprint,
            "capture_id" to captureId,
            "plan_id" to planId,
            "subtask_id" to subtaskId,
            "call_id" to callId,
            "deadline_ms" to deadlineMs,
        ),
    ).toByteArray(Charsets.UTF_8)

    fun bindingDigestSha256(): String = OneTimeHighRiskApprovalVerifier.sha256(canonicalPayload())

    fun isValid(): Boolean = toolName.matches(Regex("^[a-z][a-z0-9_.-]{1,63}$")) &&
        argsSha256.matches(Regex("^[a-fA-F0-9]{64}$")) && expectedFingerprint.isNotBlank() &&
        captureId.isNotBlank() && planId.isNotBlank() && subtaskId.isNotBlank() && callId.isNotBlank() && deadlineMs >= 0L
}

data class HighRiskApprovalCredential(
    val binding: HighRiskApprovalBinding,
    val token: SignedActionToken,
    val hardwareTier: ApprovalHardwareTier,
    val hardwareMetadata: Map<String, String> = emptyMap(),
)

/** Trusted dispatcher adapter. User refusal, cancellation, or timeout must return null. */
fun interface HighRiskApprovalBroker {
    fun request(binding: HighRiskApprovalBinding): HighRiskApprovalCredential?
}

class OneTimeHighRiskApprovalVerifier(
    private val signatureVerifier: TokenSignatureVerifier,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val consumed = ConcurrentHashMap.newKeySet<String>()

    fun consume(credential: HighRiskApprovalCredential, expected: HighRiskApprovalBinding): Boolean {
        val binding = credential.binding
        if (credential.hardwareTier != ApprovalHardwareTier.STRONGBOX || !binding.isValid() || !expected.isValid()) return false
        if (!binding.canonicalPayload().contentEquals(expected.canonicalPayload())) return false
        if (!credential.token.payload.contentEquals(expected.canonicalPayload())) return false
        if (emergencyStopBus.isKilled() || runCatching(nowMs).getOrElse { return false } > binding.deadlineMs) return false
        if (!runCatching { signatureVerifier.verify(credential.token.payload, credential.token.signature) }.getOrDefault(false)) return false
        if (emergencyStopBus.isKilled() || runCatching(nowMs).getOrElse { return false } > binding.deadlineMs) return false
        val key = "${binding.callId}:${sha256(credential.token.payload + credential.token.signature)}"
        val generation = emergencyStopBus.dispatchGeneration() ?: return false
        return emergencyStopBus.withDispatchGuard(generation) {
            val finalNow = runCatching(nowMs).getOrNull()
            finalNow != null && finalNow <= binding.deadlineMs && consumed.add(key)
        } == true
    }

    companion object {
        fun sha256(value: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(value).joinToString("") { "%02x".format(it) }

        fun bindingFor(
            toolName: String,
            args: Map<String, Any?>,
            expectedFingerprint: String?,
            captureId: String?,
            planId: String?,
            subtaskId: String?,
            callId: String,
            deadlineMs: Long,
        ): HighRiskApprovalBinding? {
            val fingerprint = expectedFingerprint?.takeIf(String::isNotBlank) ?: return null
            val capture = captureId?.takeIf(String::isNotBlank) ?: return null
            val plan = planId?.takeIf(String::isNotBlank) ?: return null
            val subtask = subtaskId?.takeIf(String::isNotBlank) ?: return null
            return HighRiskApprovalBinding(
                toolName.trim().lowercase(), sha256(CanonicalJsonSerializer.encode(args).toByteArray(Charsets.UTF_8)),
                fingerprint, capture, plan, subtask, callId, deadlineMs,
            ).takeIf(HighRiskApprovalBinding::isValid)
        }
    }
}
