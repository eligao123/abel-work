package org.mobileagent.v2.app

import org.mobileagent.v2.kernel.Gate2VerificationResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.WindowSecurityState

/**
 * Classification result for a [Gate2ActionVerifier] rejection (or missing risk level).
 * Fail-Closed by default: only explicit non-security transient UI drift reasons in
 * [Gate2RejectionClassifier.RECOVERABLE_UI_DRIFT_REASONS] can produce [RecoverableUiDrift].
 */
internal sealed class Gate2RejectionClassification {
    abstract val subCode: String
    abstract val reason: String

    data class RecoverableUiDrift(
        override val subCode: String,
        override val reason: String,
    ) : Gate2RejectionClassification()

    data class NonRecoverable(
        override val subCode: String,
        override val reason: String,
    ) : Gate2RejectionClassification()
}

/**
 * Pure Kotlin Fail-Closed classifier distinguishing transient UI drift / missing node rejections
 * from security, policy, high-risk, or protocol rejections produced by Gate 2.
 */
internal object Gate2RejectionClassifier {

    private val DESTRUCTIVE_ACTION_KINDS = setOf(
        ActionKind.PAY,
        ActionKind.DELETE,
        ActionKind.SEND,
        ActionKind.SUBMIT,
    )

    /**
     * Strict allowlist of non-security transient UI mismatch reasons from `Gate2ActionVerifier`.
     * Anything outside this map defaults to [Gate2RejectionClassification.NonRecoverable].
     */
    private val RECOVERABLE_UI_DRIFT_REASONS: Map<String, String> = mapOf(
        "node does not exist" to "NODE_NOT_FOUND",
        "node id is not unique" to "NODE_ID_NOT_UNIQUE",
        "observed surface expired" to "OBSERVED_SURFACE_EXPIRED",
        "coordinates outside viewport" to "COORDINATES_OUTSIDE_VIEWPORT",
        "coordinates are not sourced from current surface" to "COORDINATES_NOT_ON_SURFACE",
        "coordinates outside target node" to "COORDINATES_OUTSIDE_NODE",
        "swipe endpoint outside viewport" to "SWIPE_ENDPOINT_OUTSIDE_VIEWPORT",
        "swipe endpoint outside target node" to "SWIPE_ENDPOINT_OUTSIDE_NODE",
    )

    private val NON_RECOVERABLE_SUBCODES: Map<String, String> = mapOf(
        "captureId mismatch" to "CAPTURE_ID_MISMATCH",
        "surface fingerprint mismatch" to "SURFACE_FINGERPRINT_MISMATCH",
        "deadline expired" to "DEADLINE_EXPIRED",
        "surface is protected by FLAG_SECURE" to "FLAG_SECURE_PROTECTED",
        "surface capture coverage is incomplete" to "COVERAGE_INCOMPLETE",
        "sensitive input rejected" to "SENSITIVE_INPUT_REJECTED",
        "dangerous text controls rejected" to "DANGEROUS_TEXT_CONTROLS",
        "redacted placeholder rejected" to "REDACTED_PLACEHOLDER",
        "text exceeds maximum length" to "TEXT_TOO_LONG",
        "launch target package is blocked" to "BLOCKED_LAUNCH_PACKAGE",
        "invalid launch packageName" to "INVALID_LAUNCH_PACKAGE",
        "invalid launch target metadata" to "INVALID_LAUNCH_METADATA",
        "text target is not an editable surface node" to "NON_EDITABLE_TARGET",
        "empty text" to "EMPTY_TEXT",
        "unexpected text" to "UNEXPECTED_TEXT",
        "unknown action kind" to "UNKNOWN_ACTION_KIND",
        "invalid action schema" to "INVALID_ACTION_SCHEMA",
        "invalid viewport" to "INVALID_VIEWPORT",
        "missing target" to "MISSING_TARGET",
        "missing destructive target" to "MISSING_DESTRUCTIVE_TARGET",
        "incomplete coordinates" to "INCOMPLETE_COORDINATES",
        "global action must not include a target" to "INVALID_GLOBAL_TARGET",
        "launch_app must not include a node, coordinate, or text target" to "INVALID_LAUNCH_TARGET",
        "launch_app requires packageName or appName" to "MISSING_LAUNCH_TARGET",
        "missing swipe endpoint" to "MISSING_SWIPE_ENDPOINT",
        "missing swipe start coordinates" to "MISSING_SWIPE_START",
        "swipe requires non-zero displacement" to "ZERO_DISPLACEMENT_SWIPE",
    )

    fun classify(
        decision: Gate2VerificationResult,
        proposal: ActionProposal,
        surface: ObservedSurface,
    ): Gate2RejectionClassification {
        if (decision.accepted && decision.effectiveRiskLevel == null) {
            return Gate2RejectionClassification.NonRecoverable(
                subCode = "RISK_LEVEL_MISSING",
                reason = "effectiveRiskLevel is null",
            )
        }
        val rawReason = decision.reason?.trim().orEmpty()
        if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
            return Gate2RejectionClassification.NonRecoverable(
                subCode = "FLAG_SECURE_PROTECTED",
                reason = rawReason.ifEmpty { "surface is protected by FLAG_SECURE" },
            )
        }
        if (decision.effectiveRiskLevel == RiskLevel.L2_HIGH || proposal.actionKind in DESTRUCTIVE_ACTION_KINDS) {
            return Gate2RejectionClassification.NonRecoverable(
                subCode = NON_RECOVERABLE_SUBCODES[rawReason] ?: "HIGH_RISK_OR_DESTRUCTIVE_REJECTED",
                reason = rawReason.ifEmpty { "high-risk action rejected by Gate 2" },
            )
        }
        val recoverableSubCode = RECOVERABLE_UI_DRIFT_REASONS[rawReason]
        if (recoverableSubCode != null) {
            return Gate2RejectionClassification.RecoverableUiDrift(
                subCode = recoverableSubCode,
                reason = if (recoverableSubCode == "COORDINATES_OUTSIDE_NODE") {
                    "$rawReason；优先严格对齐目标节点中心，或重选当前快照中的有效节点"
                } else rawReason,
            )
        }
        return Gate2RejectionClassification.NonRecoverable(
            subCode = NON_RECOVERABLE_SUBCODES[rawReason] ?: "POLICY_OR_SECURITY_REJECTED",
            reason = rawReason.ifEmpty { "gate2 rejected" },
        )
    }

    fun isRecoverableUiDriftReason(reason: String?): Boolean =
        recoverableSubCodeOrNull(reason) != null

    fun recoverableSubCodeOrNull(reason: String?): String? =
        reason?.trim()?.let { RECOVERABLE_UI_DRIFT_REASONS[it] }
}
