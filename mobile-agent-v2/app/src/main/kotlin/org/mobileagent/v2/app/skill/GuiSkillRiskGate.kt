package org.mobileagent.v2.app.skill

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.PolicyEngine
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.WindowSecurityState
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGateDecision
import org.mobileagent.v2.spi.skill.SkillGateVerdict
import org.mobileagent.v2.spi.skill.SkillRiskGatePort
import org.mobileagent.v2.spi.skill.SkillRiskTier
import java.util.Locale

/**
 * Shared deterministic screen safety detectors for GUI capabilities.
 * Fail-closed on CAPTCHA/anti-bot gates and payment/order confirmation screens
 * so automation never attempts to solve challenges or auto-confirm financial actions.
 */
internal object GuiScreenSafetyDetector {
    private val CAPTCHA_MARKERS = listOf(
        "滑动验证",
        "滑块验证",
        "拖动滑块",
        "向右滑动",
        "拼图验证",
        "安全验证",
        "人机验证",
        "请完成验证",
        "图形验证码",
        "点选验证",
        "captcha",
        "recaptcha",
        "hcaptcha",
        "turnstile",
        "verify you are human",
        "slide to verify",
        "drag the slider",
        "security verification",
        "human verification",
    )

    private val PAYMENT_CONFIRMATION_MARKERS = listOf(
        "确认支付",
        "立即支付",
        "立即付款",
        "确认付款",
        "提交订单",
        "去支付",
        "免密支付",
        "输入支付密码",
        "支付密码",
        "微信支付",
        "支付宝付款",
        "人脸支付",
        "指纹支付",
        "confirm payment",
        "pay now",
        "submit order",
        "place order",
        "complete purchase",
        "authorize payment",
        "checkout confirmation",
    )

    fun isCaptchaOrAntiBotScreen(surface: ObservedSurface): Boolean =
        matchesAnyMarker(surface, CAPTCHA_MARKERS)

    fun isPaymentConfirmationScreen(surface: ObservedSurface): Boolean =
        matchesAnyMarker(surface, PAYMENT_CONFIRMATION_MARKERS)

    private fun matchesAnyMarker(surface: ObservedSurface, markers: List<String>): Boolean {
        val hint = surface.activityHint?.lowercase(Locale.ROOT).orEmpty()
        if (hint.isNotEmpty() && markers.any { hint.contains(it) }) return true
        for (node in surface.nodes) {
            val combined = buildString {
                node.text?.let { append(it).append(' ') }
                node.contentDescription?.let { append(it).append(' ') }
                node.semanticRole?.let { append(it) }
            }.lowercase(Locale.ROOT)
            if (combined.isNotEmpty() && markers.any { combined.contains(it) }) {
                return true
            }
        }
        return false
    }
}

/**
 * Deterministic zero-token matcher for benign popup dismissal controls.
 * Strictly excludes consent, payment, authorization, or destructive buttons.
 */
internal object GuiPopupMatcher {
    private val SAFE_DISMISS_LABELS = setOf(
        "关闭",
        "跳过",
        "跳过广告",
        "稍后再说",
        "以后再说",
        "暂不",
        "暂不需要",
        "取消",
        "我知道了",
        "知道了",
        "不再提示",
        "下次再说",
        "×",
        "✕",
        "close",
        "skip",
        "dismiss",
        "not now",
        "cancel",
        "later",
        "got it",
        "no thanks",
    )

    private val FORBIDDEN_LABEL_TOKENS = listOf(
        "同意",
        "允许",
        "授权",
        "开启",
        "支付",
        "付款",
        "下单",
        "提交订单",
        "确认",
        "删除",
        "发送",
        "转账",
        "agree",
        "allow",
        "accept",
        "grant",
        "pay",
        "checkout",
        "confirm",
        "submit",
        "delete",
        "send",
        "transfer",
    )

    fun isForbiddenLabel(node: PrunedNode): Boolean {
        if (node.sensitive) return true
        val combined = listOfNotNull(node.text, node.contentDescription, node.semanticRole)
            .joinToString(" ")
            .trim()
        if (combined.isEmpty()) return false
        if (Gate1TaintScanner.containsHighRiskKeyword(combined)) return true
        val lower = combined.lowercase(Locale.ROOT)
        return FORBIDDEN_LABEL_TOKENS.any { lower.contains(it) }
    }

    fun isSafeDismissNode(node: PrunedNode): Boolean {
        if (!node.clickable || !node.enabled || node.sensitive) return false
        if (node.bounds.width <= 0 || node.bounds.height <= 0) return false
        if (isForbiddenLabel(node)) return false
        val labels = listOfNotNull(node.text, node.contentDescription)
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        return labels.any { it in SAFE_DISMISS_LABELS }
    }

    fun findSafeDismissCandidate(surface: ObservedSurface): PrunedNode? =
        surface.nodes.firstOrNull(::isSafeDismissNode)
}

/**
 * [SkillRiskGatePort] bridging `domain == SkillDomain.GUI` capability calls strictly through
 * [EmergencyStopBus], [PolicyEngine], [Gate2ActionVerifier], and FLAG_SECURE / CAPTCHA /
 * payment-confirmation screen guards.
 *
 * Fail-closed: never auto-allows L2 high-risk/payment/sensitive actions, protected FLAG_SECURE
 * windows, CAPTCHA gates, or Gate 2 rejections.
 */
class GuiSkillRiskGate(
    private val policyEngineProvider: () -> PolicyEngine = { PolicyEngine() },
    private val gate2: Gate2ActionVerifier,
    private val surfaceProvider: () -> ObservedSurface?,
    private val clock: Clock,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val budgetExhaustedCheck: () -> Boolean = { false },
    private val proposalDeadlineNanos: Long = DEFAULT_PROPOSAL_DEADLINE_NANOS,
) : SkillRiskGatePort {

    override fun check(call: CapabilityCall): SkillGateDecision {
        if (emergencyStopBus.isKilled()) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "HALTED_USER_KILL",
                detail = "Emergency stop is active",
            )
        }
        if (budgetExhaustedCheck()) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "BUDGET_EXHAUSTED",
                detail = "Task or daily budget guard is exhausted",
            )
        }
        if (call.domain != SkillDomain.GUI) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "UNSUPPORTED_DOMAIN",
                detail = "Domain ${call.domain.name} is not handled by GuiSkillRiskGate",
            )
        }

        if (call.capability == GuiCapabilityDriver.CAP_LAUNCH_APP && call.declaredRisk != SkillRiskTier.L2_HIGH) {
            return checkLaunchApp(call, policyEngineProvider())
        }

        val surface = surfaceProvider()
        if (surface != null && surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "SURFACE_BLOCKED_FLAG_SECURE",
                detail = "Protected FLAG_SECURE window blocked (${surface.packageName})",
            )
        }

        if (call.declaredRisk == SkillRiskTier.L2_HIGH || isHighRiskCapability(call.capability)) {
            val secNote = surface?.effectiveWindowSecurityState?.name ?: "UNOBSERVED"
            return SkillGateDecision(
                verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "GUI_L2_HIGH_RISK_ACTION",
                detail = "High-risk GUI capability '${call.capability}' requires explicit L2 approval (windowSecurity=$secNote)",
            )
        }

        if (call.capability !in GuiCapabilityDriver.ALL_CAPABILITIES) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "UNKNOWN_GUI_CAPABILITY",
                detail = "Unknown GUI capability '${call.capability}'",
            )
        }

        val policyEngine = policyEngineProvider()
        return when (call.capability) {
            GuiCapabilityDriver.CAP_EXTRACT_TEXT,
            GuiCapabilityDriver.CAP_COLLECT_QUOTE -> checkReadOnlyCapture(surface)
            GuiCapabilityDriver.CAP_LAUNCH_APP -> checkLaunchApp(call, policyEngine)
            GuiCapabilityDriver.CAP_DISMISS_POPUP -> checkDismissPopup(call, surface, policyEngine)
            GuiCapabilityDriver.CAP_TYPE_EDITABLE -> checkTypeEditable(call, surface, policyEngine)
            else -> SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "UNKNOWN_GUI_CAPABILITY",
                detail = "Unsupported GUI capability '${call.capability}'",
            )
        }
    }

    private fun checkReadOnlyCapture(surface: ObservedSurface?): SkillGateDecision {
        if (surface != null && surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "SURFACE_BLOCKED_FLAG_SECURE",
                detail = "Protected FLAG_SECURE window blocked",
            )
        }
        return SkillGateDecision(
            verdict = SkillGateVerdict.ALLOW,
            effectiveRisk = SkillRiskTier.L0_READ_ONLY,
            reasonCode = "GUI_READ_ONLY_ALLOWED",
            detail = "Read-only GUI text/quote extraction allowed underneath Gate 1 taint scanner",
        )
    }

    private fun checkLaunchApp(
        call: CapabilityCall,
        policyEngine: PolicyEngine,
    ): SkillGateDecision {
        val pkg = call.arguments["package_name"]?.trim().orEmpty()
        val goal = call.arguments["goal"]?.trim().orEmpty()
        if (pkg.isEmpty() && goal.isEmpty()) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "INVALID_LAUNCH_TARGET",
                detail = "gui.launch_app requires non-blank package_name or goal",
            )
        }
        if (Gate1TaintScanner.containsHighRiskKeyword("$pkg $goal")) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "GUI_L2_HIGH_RISK_TARGET",
                detail = "Launch target contains high-risk keyword",
            )
        }
        if (policyEngine.requiresHardwareApproval(RiskLevel.L1_LOW)) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                effectiveRisk = SkillRiskTier.L1_LOW,
                reasonCode = "POLICY_APPROVAL_MODE_REQUIRED",
                detail = "PolicyEngine mode ${policyEngine.currentMode.name} requires approval for L1 navigation",
            )
        }
        return SkillGateDecision(
            verdict = SkillGateVerdict.ALLOW,
            effectiveRisk = SkillRiskTier.L1_LOW,
            reasonCode = "GUI_LAUNCH_APP_ALLOWED",
            detail = "Bounded-auto L1 app launch allowed",
        )
    }

    private fun checkDismissPopup(
        call: CapabilityCall,
        surface: ObservedSurface?,
        policyEngine: PolicyEngine,
    ): SkillGateDecision {
        if (surface == null) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "NO_OBSERVED_SURFACE",
                detail = "No active GUI surface available for popup dismissal",
            )
        }
        screenGuardDecision(surface)?.let { return it }

        val explicitNodeId = call.arguments["node_id"]?.trim()?.takeIf { it.isNotEmpty() }
        val targetNode = if (explicitNodeId != null) {
            surface.nodeById(explicitNodeId) ?: return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "NODE_NOT_FOUND",
                detail = "[NODE_NOT_FOUND] node does not exist ($explicitNodeId)",
            )
        } else {
            GuiPopupMatcher.findSafeDismissCandidate(surface)
        }

        if (targetNode == null) {
            return if (policyEngine.requiresHardwareApproval(RiskLevel.L1_LOW)) {
                SkillGateDecision(
                    verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                    effectiveRisk = SkillRiskTier.L1_LOW,
                    reasonCode = "POLICY_APPROVAL_MODE_REQUIRED",
                    detail = "PolicyEngine mode ${policyEngine.currentMode.name} requires approval",
                )
            } else {
                SkillGateDecision(
                    verdict = SkillGateVerdict.ALLOW,
                    effectiveRisk = SkillRiskTier.L0_READ_ONLY,
                    reasonCode = "GUI_NO_POPUP_PRESENT",
                    detail = "No popup candidate present; zero-gesture no-op",
                )
            }
        }

        if (GuiPopupMatcher.isForbiddenLabel(targetNode)) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "GUI_POPUP_HIGH_RISK_TARGET",
                detail = "Popup target '${targetNode.nodeId}' carries high-risk/consent semantics",
            )
        }

        val proposal = buildProposal(
            call = call,
            surface = surface,
            actionKind = ActionKind.TAP,
            nodeId = targetNode.nodeId,
            text = null,
        )
        return mapGate2Decision(gate2.verify(surface, proposal), policyEngine, "GATE2_DISMISS_POPUP_ALLOWED")
    }

    private fun checkTypeEditable(
        call: CapabilityCall,
        surface: ObservedSurface?,
        policyEngine: PolicyEngine,
    ): SkillGateDecision {
        if (surface == null) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "NO_OBSERVED_SURFACE",
                detail = "No active GUI surface available for text input",
            )
        }
        screenGuardDecision(surface)?.let { return it }

        val nodeId = call.arguments["node_id"]?.trim().orEmpty()
        if (nodeId.isEmpty()) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "MISSING_NODE_ID",
                detail = "gui.type_editable requires non-blank node_id",
            )
        }
        val text = call.arguments["text"]
        val typeProposal = buildProposal(
            call = call,
            surface = surface,
            actionKind = ActionKind.TYPE_TEXT,
            nodeId = nodeId,
            text = text,
        )
        val typeVer = gate2.verify(surface, typeProposal)
        if (typeVer.accepted) {
            return mapGate2Decision(typeVer, policyEngine, "GATE2_TYPE_EDITABLE_ALLOWED")
        }

        // Only consider a legal Gate2-verified focus tap when Gate 2 rejected solely because
        // the target node is not yet editable (never for credentials, empty text, or bounds errors).
        val node = surface.nodeById(nodeId)
        val allowFocusTap = !call.arguments["allow_focus_tap"].equals("false", ignoreCase = true)
        val rejectedForNonEditable = typeVer.reason == NON_EDITABLE_GATE2_REASON
        if (node == null && typeVer.reason == "node does not exist") {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "NODE_NOT_FOUND",
                detail = "[NODE_NOT_FOUND] node does not exist ($nodeId)",
            )
        }
        if (!rejectedForNonEditable || node == null) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "GATE2_REJECTED",
                detail = typeVer.reason ?: "Gate 2 rejected TYPE_TEXT",
            )
        }
        if (node.sensitive || Gate1TaintScanner.containsHighRiskKeyword(
                listOfNotNull(node.text, node.contentDescription, node.semanticRole).joinToString(" "),
            )
        ) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "GATE2_L2_HIGH_RISK",
                detail = "Non-editable target '$nodeId' is sensitive or high-risk",
            )
        }
        if (!allowFocusTap || !node.clickable || !node.enabled) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "GATE2_NON_EDITABLE_TARGET",
                detail = typeVer.reason ?: "text target is not an editable surface node",
            )
        }

        val focusTapProposal = buildProposal(
            call = call,
            surface = surface,
            actionKind = ActionKind.TAP,
            nodeId = node.nodeId,
            text = null,
            actionIdSuffix = "-focus-tap",
        )
        return mapGate2Decision(
            gate2.verify(surface, focusTapProposal),
            policyEngine,
            "GATE2_FOCUS_TAP_THEN_TYPE_ALLOWED",
        )
    }

    private fun screenGuardDecision(surface: ObservedSurface): SkillGateDecision? {
        if (GuiScreenSafetyDetector.isCaptchaOrAntiBotScreen(surface)) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "CAPTCHA_OR_HUMAN_GATE_HANDOFF",
                detail = "CAPTCHA or anti-bot verification screen requires human handoff",
            )
        }
        if (GuiScreenSafetyDetector.isPaymentConfirmationScreen(surface)) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "L2_PAYMENT_CONFIRMATION_REQUIRED",
                detail = "Payment or order confirmation screen requires explicit L2 approval",
            )
        }
        return null
    }

    private fun mapGate2Decision(
        ver: org.mobileagent.v2.kernel.Gate2VerificationResult,
        policyEngine: PolicyEngine,
        allowReasonCode: String,
    ): SkillGateDecision {
        val risk = ver.effectiveRiskLevel
        if (!ver.accepted || risk == null) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "GATE2_REJECTED",
                detail = ver.reason ?: "Gate 2 rejected GUI action",
            )
        }
        if (risk == RiskLevel.L2_HIGH) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "GATE2_L2_HIGH_RISK",
                detail = "Gate 2 classified GUI action as L2_HIGH",
            )
        }
        if (policyEngine.requiresHardwareApproval(risk)) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                effectiveRisk = SkillRiskTier.L1_LOW,
                reasonCode = "POLICY_APPROVAL_MODE_REQUIRED",
                detail = "PolicyEngine mode ${policyEngine.currentMode.name} requires human approval",
            )
        }
        return SkillGateDecision(
            verdict = SkillGateVerdict.ALLOW,
            effectiveRisk = SkillRiskTier.L1_LOW,
            reasonCode = allowReasonCode,
            detail = "Gate 2 verified L1 GUI action under ${policyEngine.currentMode.name}",
        )
    }

    private fun buildProposal(
        call: CapabilityCall,
        surface: ObservedSurface,
        actionKind: ActionKind,
        nodeId: String?,
        text: String?,
        actionIdSuffix: String = "",
    ): ActionProposal = ActionProposal(
        actionId = "${call.callId.ifBlank { "gui-call" }}$actionIdSuffix",
        sessionId = call.skillId?.takeIf { it.isNotBlank() } ?: "gui-skill-session",
        captureId = surface.captureId,
        monotonicDeadlineNanos = clock.monotonicNanos() + proposalDeadlineNanos,
        actionKind = actionKind,
        nodeId = nodeId,
        text = text,
        expectedSurfaceFingerprint = surface.surfaceFingerprint,
    )

    companion object {
        const val DEFAULT_PROPOSAL_DEADLINE_NANOS: Long = 5_000_000_000L
        internal const val NON_EDITABLE_GATE2_REASON: String = "text target is not an editable surface node"

        private val HIGH_RISK_CAPABILITIES = setOf(
            "gui.pay",
            "gui.payment",
            "gui.checkout",
            "gui.submit_order",
            "gui.place_order",
            "gui.transfer",
            "gui.send",
            "gui.delete",
            "gui.confirm_payment",
        )

        private val HIGH_RISK_CAPABILITY_KEYWORDS = listOf(
            "pay",
            "checkout",
            "order",
            "transfer",
            "delete",
            "send",
            "submit",
            "password",
            "credential",
        )

        internal fun isHighRiskCapability(capability: String): Boolean {
            val normalized = capability.trim().lowercase(Locale.ROOT)
            if (normalized in HIGH_RISK_CAPABILITIES) return true
            return HIGH_RISK_CAPABILITY_KEYWORDS.any { normalized.contains(it) }
        }
    }
}
