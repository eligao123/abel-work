package org.mobileagent.v2.kernel

import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.WindowSecurityState
import java.util.Locale

data class Gate2VerificationResult(
    val accepted: Boolean,
    val effectiveRiskLevel: RiskLevel? = null,
    val reason: String? = null,
)

/** Independent, deterministic post-model action verifier. */
class Gate2ActionVerifier(
    private val clock: Clock,
    private val maxSurfaceAgeNanos: Long = 5_000_000_000L,
    private val maxTextLength: Int = 1024,
) {
    fun verify(surface: ObservedSurface, proposal: ActionProposal): Gate2VerificationResult {
        val now = clock.monotonicNanos()
        if (proposal.actionKind == ActionKind.UNKNOWN) return reject("unknown action kind")
        if (proposal.captureId != surface.captureId) return reject("captureId mismatch")
        val expectedFingerprint = proposal.expectedSurfaceFingerprint
        if (expectedFingerprint.isNullOrBlank() || expectedFingerprint != surface.surfaceFingerprint) {
            return reject("surface fingerprint mismatch")
        }
        if (proposal.monotonicDeadlineNanos <= now) return reject("deadline expired")
        if (surface.monotonicNanos > now || now - surface.monotonicNanos > maxSurfaceAgeNanos) {
            return reject("observed surface expired")
        }
        if (surface.viewportWidthPx <= 0 || surface.viewportHeightPx <= 0) return reject("invalid viewport")
        if (proposal.actionId.isBlank() || proposal.sessionId.isBlank()) return reject("invalid action schema")
        val text = proposal.text
        if (text != null) {
            if (text.length > maxTextLength) return reject("text exceeds maximum length")
            if (containsSensitiveCredential(text)) return reject("sensitive input rejected")
            if (DANGEROUS_FORMAT_PATTERN.containsMatchIn(text)) return reject("dangerous text controls rejected")
            if (REDACTED_PLACEHOLDER_PATTERN.containsMatchIn(text)) return reject("redacted placeholder rejected")
        }

        val matchingIdCount = proposal.nodeId?.let { id -> surface.nodes.count { it.nodeId == id } } ?: 0
        if (proposal.nodeId != null && matchingIdCount == 0) return reject("node does not exist")
        if (proposal.nodeId != null && matchingIdCount != 1) return reject("node id is not unique")
        val node = proposal.nodeId?.let { id -> surface.nodes.firstOrNull { it.nodeId == id } }

        if (proposal.actionKind == ActionKind.OPEN_QUICK_SETTINGS) {
            if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
                return reject("surface is protected by FLAG_SECURE")
            }
            if (node != null || proposal.xPx != null || proposal.yPx != null || text != null) {
                return reject("global action must not include a target")
            }
            return Gate2VerificationResult(true, RiskLevel.L1_LOW)
        }

        if (proposal.actionKind == ActionKind.LAUNCH_APP) {
            if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
                return reject("surface is protected by FLAG_SECURE")
            }
            if (node != null || proposal.xPx != null || proposal.yPx != null || text != null) {
                return reject("launch_app must not include a node, coordinate, or text target")
            }
            val pkg = proposal.metadata["packageName"]?.trim()?.takeIf { it.isNotEmpty() }
            val appName = proposal.metadata["appName"]?.trim()?.takeIf { it.isNotEmpty() }
            if (pkg == null && appName == null) {
                return reject("launch_app requires packageName or appName")
            }
            if (pkg != null) {
                if (pkg.length > MAX_PACKAGE_NAME_LENGTH || !PACKAGE_NAME_PATTERN.matches(pkg)) {
                    return reject("invalid launch packageName")
                }
                if (pkg.lowercase(Locale.ROOT) in BLOCKED_LAUNCH_PACKAGES) {
                    return reject("launch target package is blocked")
                }
            }
            val launchMetaValues = listOfNotNull(pkg, appName)
            if (launchMetaValues.any {
                    it.length > maxTextLength ||
                        containsSensitiveCredential(it) ||
                        DANGEROUS_FORMAT_PATTERN.containsMatchIn(it) ||
                        REDACTED_PLACEHOLDER_PATTERN.containsMatchIn(it)
                }
            ) {
                return reject("invalid launch target metadata")
            }
            return Gate2VerificationResult(true, RiskLevel.L1_LOW)
        }

        val coordinateRequired = proposal.actionKind in setOf(ActionKind.TAP, ActionKind.LONG_PRESS, ActionKind.SWIPE)
        if (coordinateRequired && proposal.xPx == null && proposal.yPx == null && node == null) {
            return reject("missing target")
        }
        if (proposal.actionKind in GESTURE_KINDS && surface.coverageIncomplete) {
            return reject("surface capture coverage is incomplete")
        }
        if ((proposal.xPx == null) != (proposal.yPx == null)) return reject("incomplete coordinates")
        val gestureBounds = node?.bounds?.takeIf { proposal.actionKind in GESTURE_KINDS }
        val xPx = proposal.xPx ?: gestureBounds?.let { it.left + it.width / 2 }
        val yPx = proposal.yPx ?: gestureBounds?.let { it.top + it.height / 2 }
        if (xPx != null && yPx != null && !inViewport(surface, xPx, yPx)) {
            return reject("coordinates outside viewport")
        }
        val isGlobalSwipe = proposal.actionKind == ActionKind.SWIPE && node == null
        if (isGlobalSwipe && surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
            return reject("surface is protected by FLAG_SECURE")
        }
        val visibleCoordinateNodes = if (xPx != null && yPx != null) {
            surface.nodes.filter { it.bounds.contains(xPx, yPx) }
        } else {
            emptyList()
        }
        val prunedCoordinateNodes = if (xPx != null && yPx != null && surface.localRiskNodes.isNotEmpty()) {
            surface.localRiskNodes.filter { it.bounds.contains(xPx, yPx) }
        } else {
            emptyList()
        }
        val coordinateNodes = visibleCoordinateNodes + prunedCoordinateNodes
        if (xPx != null && yPx != null && node == null && !isGlobalSwipe && visibleCoordinateNodes.isEmpty()) {
            return reject("coordinates are not sourced from current surface")
        }
        if (node != null && xPx != null && yPx != null && !node.bounds.contains(xPx, yPx)) {
            return reject("coordinates outside target node")
        }
        if (proposal.actionKind == ActionKind.TYPE_TEXT && text.isNullOrEmpty()) return reject("empty text")
        if (proposal.actionKind == ActionKind.TYPE_TEXT && (node == null || !node.editable)) {
            return reject("text target is not an editable surface node")
        }
        if (proposal.actionKind != ActionKind.TYPE_TEXT && text != null) return reject("unexpected text")
        if (proposal.actionKind in setOf(ActionKind.PAY, ActionKind.SEND, ActionKind.DELETE, ActionKind.SUBMIT) && node == null && xPx == null) {
            return reject("missing destructive target")
        }
        val endNodes = if (proposal.actionKind == ActionKind.SWIPE) {
            val endX = proposal.metadata["endXPx"]?.toIntOrNull() ?: return reject("missing swipe endpoint")
            val endY = proposal.metadata["endYPx"]?.toIntOrNull() ?: return reject("missing swipe endpoint")
            if (!inViewport(surface, endX, endY)) {
                return reject("swipe endpoint outside viewport")
            }
            if (node != null && !node.bounds.contains(endX, endY)) {
                return reject("swipe endpoint outside target node")
            }
            if (xPx == null || yPx == null) {
                return reject("missing swipe start coordinates")
            }
            if (xPx == endX && yPx == endY) {
                return reject("swipe requires non-zero displacement")
            }
            surface.nodes.filter { it.bounds.contains(endX, endY) } +
                surface.localRiskNodes.filter { it.bounds.contains(endX, endY) }
        } else {
            emptyList()
        }
        val effectiveRisk = deterministicRisk(surface, proposal, node, coordinateNodes + endNodes)
        return Gate2VerificationResult(true, effectiveRisk)
    }

    fun verifyAction(surface: ObservedSurface, proposal: ActionProposal): Gate2VerificationResult = verify(surface, proposal)

    private fun deterministicRisk(
        surface: ObservedSurface,
        proposal: ActionProposal,
        targetNode: PrunedNode?,
        coordinateNodes: List<PrunedNode>,
    ): RiskLevel {
        if (proposal.actionKind == ActionKind.PAY) return RiskLevel.L2_HIGH
        if (proposal.actionKind !in GESTURE_KINDS && proposal.actionKind != ActionKind.TYPE_TEXT) {
            return RiskLevel.L1_LOW
        }
        val nodesToInspect = buildList {
            targetNode?.let(::add)
            coordinateNodes.forEach { node -> if (node !in this) add(node) }
        }
        val labels = nodesToInspect.flatMap(::localLabels)
        if (proposal.actionKind in GESTURE_KINDS &&
            (proposal.metadata.values.any(FinancialActionRisk::requiresApproval) ||
                labels.any(FinancialActionRisk::requiresApproval))
        ) return RiskLevel.L2_HIGH

        val surfaceLabels = (surface.nodes.asSequence() + surface.localRiskNodes.asSequence())
            .flatMap { localLabels(it).asSequence() }
        // Entering the last PIN digit can submit a payment without a separate confirmation.
        if ((proposal.actionKind == ActionKind.TYPE_TEXT || labels.any(FinancialActionRisk::isKeypadDigit)) &&
            surfaceLabels.any(FinancialActionRisk::isPaymentCredentialPrompt)
        ) return RiskLevel.L2_HIGH

        val ambiguousCommit = proposal.actionKind in setOf(ActionKind.SEND, ActionKind.SUBMIT) ||
            labels.any(FinancialActionRisk::isConfirmationControl) ||
            nodesToInspect.any { it.sensitive }
        if (ambiguousCommit && surfaceLabels.any(FinancialActionRisk::isPaymentContext)) {
            return RiskLevel.L2_HIGH
        }
        return RiskLevel.L1_LOW
    }

    private fun localLabels(node: PrunedNode): List<String> =
        listOfNotNull(node.text, node.contentDescription, node.semanticRole)

    private fun inViewport(surface: ObservedSurface, x: Int, y: Int) =
        x >= 0 && y >= 0 && x < surface.viewportWidthPx && y < surface.viewportHeightPx

    private fun reject(reason: String) = Gate2VerificationResult(false, null, reason)

    private fun containsSensitiveCredential(text: String): Boolean =
        CARD_PATTERN.containsMatchIn(text) ||
            PHONE_PATTERN.findAll(text).any { !DehydrationFirewall.isNonPhoneDateOrVersion(it.value) } ||
            ID_PATTERN.containsMatchIn(text) ||
            OTP_PATTERN.containsMatchIn(text) ||
            KEYWORD_PATTERN.containsMatchIn(text)

    private companion object {
        private val GESTURE_KINDS = setOf(ActionKind.TAP, ActionKind.LONG_PRESS, ActionKind.SWIPE,
            ActionKind.SUBMIT, ActionKind.SEND, ActionKind.DELETE, ActionKind.PAY)
        private val CARD_PATTERN = Regex("(?<!\\d)(?:\\d[ -]?){13,19}(?!\\d)")
        private val PHONE_PATTERN = Regex("(?<!\\d)\\+?[0-9][0-9 .()\\-]{5,11}[0-9](?!\\d)")
        private val ID_PATTERN = Regex("(?<!\\d)\\d{15}(?:\\d{2}[\\dXx])?(?!\\d)")
        private val OTP_PATTERN = Regex("(?i)(?<![A-Za-z0-9])(?:otp|code|验证码(?:是|为)?|verification\\s*code)\\s*[:：]?\\s*\\d{4,8}(?!\\d)")
        private val KEYWORD_PATTERN = Regex("(?i)\\b(?:password|passcode|cvv|ssn|token|secret)\\b")
        private val REDACTED_PLACEHOLDER_PATTERN = Regex("\\[REDACTED_")
        private val DANGEROUS_FORMAT_PATTERN = Regex("[\\u200B-\\u200F\\uFEFF\\u202A-\\u202E\\u2066-\\u2069]")
        private const val MAX_PACKAGE_NAME_LENGTH = 128
        private val PACKAGE_NAME_PATTERN = Regex("^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+$")
        private val BLOCKED_LAUNCH_PACKAGES = setOf(
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.samsung.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.android.shell",
            "com.android.vpndialogs",
            "com.android.certinstaller",
        )
    }
}
