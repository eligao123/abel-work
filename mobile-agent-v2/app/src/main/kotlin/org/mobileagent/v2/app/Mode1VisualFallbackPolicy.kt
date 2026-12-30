package org.mobileagent.v2.app

import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState

/**
 * Pure Kotlin fail-closed policy deciding when Mode 1 should attach a silent in-memory
 * screenshot alongside the dehydrated accessibility tree.
 */
internal object Mode1VisualFallbackPolicy {
    enum class Mode {
        FALLBACK_ONLY,
        ALWAYS_ON,
    }

    enum class Trigger {
        NONE,
        ALWAYS_ON,
        MODAL_OVERLAY,
        SPARSE_TEXT_SURFACE,
        STALL_OR_RETRY,
    }

    private val SENSITIVE_AUTH_OR_PAYMENT_REGEX = Regex(
        "支付密码|输入密码|请输入密码|短信验证码|获取验证码|验证码|刷脸支付|指纹支付|人脸验证|安全验证|身份验证|银行卡号|收银台|" +
            "\\b(?:password|passcode|otp|cvv|pin\\s*code)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val STALL_PROMPT_MARKER_REGEX = Regex(
        "DEAD_TAP_BLOCKED|NO_PROGRESS|in_store_no_match_cycles|LOOP_GUARD|SURFACE_CHANGED",
    )

    fun evaluate(
        surface: ObservedSurface,
        prompt: String,
        ownPackageName: String? = null,
        mode: Mode = Mode.FALLBACK_ONLY,
    ): Trigger {
        if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED ||
            surface.isSecureFlagSuspected
        ) {
            return Trigger.NONE
        }
        if (ownPackageName != null && surface.packageName == ownPackageName) {
            return Trigger.NONE
        }
        val allNodes = surface.nodes + surface.localRiskNodes
        if (allNodes.any { it.sensitive }) {
            return Trigger.NONE
        }
        for (node in allNodes) {
            val text = node.text
            if (!text.isNullOrBlank() && SENSITIVE_AUTH_OR_PAYMENT_REGEX.containsMatchIn(text)) {
                return Trigger.NONE
            }
            val desc = node.contentDescription
            if (!desc.isNullOrBlank() && SENSITIVE_AUTH_OR_PAYMENT_REGEX.containsMatchIn(desc)) {
                return Trigger.NONE
            }
        }
        if (surface.viewportWidthPx > 0 &&
            surface.viewportHeightPx > 0 &&
            surface.nodes.isNotEmpty() &&
            UiCardClusterer.clusterPrunedNodes(
                surface.nodes,
                surface.viewportWidthPx,
                surface.viewportHeightPx,
            ).overlayDetected
        ) {
            return Trigger.MODAL_OVERLAY
        }
        if (STALL_PROMPT_MARKER_REGEX.containsMatchIn(prompt)) {
            return Trigger.STALL_OR_RETRY
        }
        if (surface.nodes.size >= 16) {
            val labeledCount = surface.nodes.count { n ->
                !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank()
            }
            if (labeledCount < 12 || (labeledCount * 100) / surface.nodes.size < 28) {
                return Trigger.SPARSE_TEXT_SURFACE
            }
        }
        return if (mode == Mode.ALWAYS_ON) Trigger.ALWAYS_ON else Trigger.NONE
    }
}
