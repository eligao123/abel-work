package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.app.PaymentAuthSurfaceDetector
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState
import java.text.Normalizer

/** Four hard surprise interrupts governing L1 fast-pathway abort & L2/L3 escalation. */
enum class SurpriseKind(val label: String) {
    /** Actual next-hop surface fingerprint diverged from expected_next_fp. */
    S1_DRIFT("S1_DRIFT"),

    /** Target semantic anchor missing, occluded, sensitive, or ambiguous in pruned tree. */
    S2_ANCHOR_MISSING("S2_ANCHOR_MISSING"),

    /** Semantic fork requiring trade-off or clarification (min-order gap, multi-SKU specs, ad modal). */
    S3_SEMANTIC_FORK("S3_SEMANTIC_FORK"),

    /** Transaction, payment, ride-call, login, OTP, or FLAG_SECURE gate boundary -> force L3 + Gate 2. */
    S4_GATE_BOUNDARY("S4_GATE_BOUNDARY"),
}

data class SurpriseInterrupt(
    val kind: SurpriseKind,
    val detail: String,
    val pathwayId: String? = null,
    val forceSlowBrainL3: Boolean = (kind == SurpriseKind.S4_GATE_BOUNDARY),
)

data class PendingL1Execution(
    val pathwayId: String,
    val expectedNextFp: String,
    val subgoalTag: String,
    val expectedNextSkeletonFp: String = "",
    val expectedPackageName: String = "",
    val expectedNextSemanticAnchorHash: String = "",
)

/**
 * Hard surprise detector enforced on every step before L1 or L2 takes action.
 * Priority order: S4_GATE_BOUNDARY > S1_DRIFT > S3_SEMANTIC_FORK (S2 checked during anchor matching).
 */
object SurpriseDetector {
    private val SEMANTIC_FORK_REGEX = Regex(
        """(?i)(?:还差\s*[¥￥]?\s*\d|差\s*[¥￥]?\s*\d.{0,4}起送|未满起送|满减凑单|凑单|选规格|选择规格|规格选择|选择口味|糖度|甜度|冰度|温度|加料|杯型|份量|尺码|颜色分类|选择车型|特惠快车|经济型|舒适型|拼车|限时优惠|跳过广告|关闭广告)""",
    )

    fun detectPreDecision(
        surface: ObservedSurface,
        pendingL1: PendingL1Execution?,
        expectedSemanticAnchorHash: String = "",
        actualSemanticAnchorHash: String = "",
    ): SurpriseInterrupt? {
        // 1. S4_GATE_BOUNDARY (Highest priority: ALWAYS bypasses L1 & L2 straight to L3 + Gate 2)
        if (surface.isSecureFlagSuspected ||
            surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED
        ) {
            return SurpriseInterrupt(
                kind = SurpriseKind.S4_GATE_BOUNDARY,
                detail = "FLAG_SECURE_OR_PROTECTED_WINDOW",
                pathwayId = pendingL1?.pathwayId,
                forceSlowBrainL3 = true,
            )
        }
        val authReason = PaymentAuthSurfaceDetector.detectAuthSurface(surface, inPaymentFlow = false)
        if (authReason != null) {
            return SurpriseInterrupt(
                kind = SurpriseKind.S4_GATE_BOUNDARY,
                detail = "PAYMENT_OR_AUTH_SURFACE:$authReason",
                pathwayId = pendingL1?.pathwayId,
                forceSlowBrainL3 = true,
            )
        }
        val forbiddenCta = surface.nodes.firstOrNull { node ->
            node.sensitive || (node.clickable && PathwaySafetyBlacklist.isNodeForbidden(node))
        }
        if (forbiddenCta != null) {
            return SurpriseInterrupt(
                kind = SurpriseKind.S4_GATE_BOUNDARY,
                detail = "HIGH_RISK_CTA_ON_SURFACE:${forbiddenCta.nodeId}",
                pathwayId = pendingL1?.pathwayId,
                forceSlowBrainL3 = true,
            )
        }

        // 2. S1_DRIFT / S3_SEMANTIC_FORK (Verify previous L1 pathway step landed on expected_next_fp)
        val resolvedExpectedAnchor = expectedSemanticAnchorHash.ifBlank {
            pendingL1?.expectedNextSemanticAnchorHash.orEmpty()
        }
        val fpMismatch = pendingL1 != null &&
            pendingL1.expectedNextFp.isNotBlank() &&
            surface.surfaceFingerprint != pendingL1.expectedNextFp
        val expectedSkeleton = pendingL1?.expectedNextSkeletonFp.orEmpty()
        val skeletonMatchesExpectedNext = pendingL1 != null &&
            expectedSkeleton.isNotBlank() &&
            pendingL1.expectedPackageName == surface.packageName &&
            SurfaceSkeletonFingerprint.extract(surface).skeletonFingerprint == expectedSkeleton
        val semanticFork = resolvedExpectedAnchor.isNotBlank() &&
            actualSemanticAnchorHash.isNotBlank() &&
            resolvedExpectedAnchor != actualSemanticAnchorHash &&
            (fpMismatch || skeletonMatchesExpectedNext)
        if (semanticFork) {
            // Same 5x5 skeleton (or a would-be S1 drift) but the interactive semantic anchors
            // diverged (e.g. product A vs product B): never let L1 continue silently.
            return SurpriseInterrupt(
                kind = SurpriseKind.S3_SEMANTIC_FORK,
                detail = "SEMANTIC_ANCHOR_FORK(expected=${resolvedExpectedAnchor.take(12)},actual=${actualSemanticAnchorHash.take(12)},skeletonSame=$skeletonMatchesExpectedNext)",
                pathwayId = pendingL1?.pathwayId,
                forceSlowBrainL3 = false,
            )
        }
        if (fpMismatch) {
            // Anti-false-positive for dynamic pages: a pure dynamic refresh (clock/price/badge)
            // keeps the same structural skeleton even though the raw fingerprint changed.
            if (!skeletonMatchesExpectedNext) {
                return SurpriseInterrupt(
                    kind = SurpriseKind.S1_DRIFT,
                    detail = "NEXT_FP_MISMATCH(expected=${pendingL1!!.expectedNextFp.take(12)},actual=${surface.surfaceFingerprint.take(12)})",
                    pathwayId = pendingL1.pathwayId,
                    forceSlowBrainL3 = false,
                )
            }
        }

        // 3. S3_SEMANTIC_FORK (Minimum order shortfall, multi-SKU specs, ride-tier choice, or ad modal)
        val forkNode = surface.nodes.firstOrNull { node ->
            val combined = listOfNotNull(node.text, node.contentDescription).joinToString(" ")
            combined.isNotBlank() && SEMANTIC_FORK_REGEX.containsMatchIn(
                Normalizer.normalize(combined, Normalizer.Form.NFKC),
            )
        }
        if (forkNode != null) {
            return SurpriseInterrupt(
                kind = SurpriseKind.S3_SEMANTIC_FORK,
                detail = "SEMANTIC_FORK_DETECTED:${forkNode.nodeId}",
                pathwayId = pendingL1?.pathwayId,
                forceSlowBrainL3 = false,
            )
        }

        return null
    }
}
