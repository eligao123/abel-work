package org.mobileagent.v2.app.shopping

import org.mobileagent.v2.app.skill.GuiPopupMatcher
import org.mobileagent.v2.app.skill.GuiScreenSafetyDetector
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState
import java.util.Locale

/** Deterministic zero-token policy verdict for shopping overlays, barriers, and stagnation. */
enum class ShoppingPolicyVerdict {
    PROCEED,
    DISMISS_POPUP_ZERO_TOKEN,
    YIELD_TO_USER,
    SKIP_PLATFORM,
    BLOCK_PAYMENT,
}

/** Root barrier classification reported by [ShoppingPopupAndAntiBotPolicy]. */
enum class ShoppingBarrierKind {
    NONE,
    BENIGN_POPUP,
    CAPTCHA_OR_SLIDER,
    LOGIN_WALL,
    PAYMENT_OR_CHECKOUT,
    FLAG_SECURE_PROTECTED,
    STAGNATION_LOOP,
}

/** Structured decision returned by [ShoppingPopupAndAntiBotPolicy.evaluate]. */
data class ShoppingScreenDecision(
    val verdict: ShoppingPolicyVerdict,
    val barrier: ShoppingBarrierKind,
    val reasonCode: String,
    val detail: String,
    val dismissNodeId: String? = null,
    val dismissLabel: String? = null,
    val recommendedPlatformStatus: PlatformStatus? = null,
)

/**
 * Deterministic 0-Token shopping overlay classifier and fail-closed anti-bot / checkout guard.
 *
 * - Benign dismiss/skip/later overlays -> [ShoppingPolicyVerdict.DISMISS_POPUP_ZERO_TOKEN]
 * - Checkout / order / payment confirmation screens -> [ShoppingPolicyVerdict.BLOCK_PAYMENT]
 * - Slider / CAPTCHA / anti-bot gates -> [ShoppingPolicyVerdict.YIELD_TO_USER] (never drags slider)
 * - Login walls -> [ShoppingPolicyVerdict.SKIP_PLATFORM] (or [ShoppingPolicyVerdict.YIELD_TO_USER])
 * - Consecutive unchanged screen fingerprints -> [ShoppingPolicyVerdict.SKIP_PLATFORM]
 */
class ShoppingPopupAndAntiBotPolicy(
    private val maxConsecutiveSameFingerprint: Int = DEFAULT_MAX_CONSECUTIVE_SAME_FINGERPRINT,
    private val yieldOnLoginWall: Boolean = false,
) {
    private var lastObservedFingerprint: String? = null
    private var consecutiveSameCount: Int = 0

    init {
        require(maxConsecutiveSameFingerprint >= 2) { "maxConsecutiveSameFingerprint must be >= 2" }
    }

    /** Resets same-screen stagnation tracking when switching to a different platform. */
    fun resetStagnation() {
        lastObservedFingerprint = null
        consecutiveSameCount = 0
    }

    /** Evaluates [surface] with zero LLM tokens and strict fail-closed priority ordering. */
    fun evaluate(surface: ObservedSurface): ShoppingScreenDecision {
        // 1. Protected FLAG_SECURE window -> immediate yield
        if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
            return ShoppingScreenDecision(
                verdict = ShoppingPolicyVerdict.YIELD_TO_USER,
                barrier = ShoppingBarrierKind.FLAG_SECURE_PROTECTED,
                reasonCode = "SURFACE_BLOCKED_FLAG_SECURE",
                detail = "Protected FLAG_SECURE window (${surface.packageName}) requires user handoff",
                recommendedPlatformStatus = PlatformStatus.SKIPPED_NO_RESULT,
            )
        }

        // 2. Checkout / Order Submit / Payment Confirmation -> strict BLOCK_PAYMENT (never auto-pay)
        if (isCheckoutOrPaymentScreen(surface)) {
            return ShoppingScreenDecision(
                verdict = ShoppingPolicyVerdict.BLOCK_PAYMENT,
                barrier = ShoppingBarrierKind.PAYMENT_OR_CHECKOUT,
                reasonCode = "PAYMENT_OR_CHECKOUT_BLOCKED",
                detail = "Checkout or payment confirmation screen blocked; autonomous ordering/payment is forbidden",
                recommendedPlatformStatus = PlatformStatus.SKIPPED_NO_RESULT,
            )
        }

        // 3. CAPTCHA / Slider / Anti-Bot verification -> strict YIELD_TO_USER (never drag slider)
        if (isCaptchaOrSliderScreen(surface)) {
            return ShoppingScreenDecision(
                verdict = ShoppingPolicyVerdict.YIELD_TO_USER,
                barrier = ShoppingBarrierKind.CAPTCHA_OR_SLIDER,
                reasonCode = "CAPTCHA_OR_SLIDER_YIELD",
                detail = "Slider/CAPTCHA verification detected; yielding immediately without dispatching gestures",
                recommendedPlatformStatus = PlatformStatus.SKIPPED_CAPTCHA,
            )
        }

        // 4. Login wall -> SKIP_PLATFORM (or YIELD_TO_USER if configured)
        if (isLoginWallScreen(surface)) {
            return ShoppingScreenDecision(
                verdict = if (yieldOnLoginWall) ShoppingPolicyVerdict.YIELD_TO_USER else ShoppingPolicyVerdict.SKIP_PLATFORM,
                barrier = ShoppingBarrierKind.LOGIN_WALL,
                reasonCode = "LOGIN_WALL_DETECTED",
                detail = "Login wall detected on ${surface.packageName}; skipping platform without credential entry",
                recommendedPlatformStatus = PlatformStatus.SKIPPED_LOGIN_WALL,
            )
        }

        // 5. Same-screen stagnation anti-loop guard
        if (surface.surfaceFingerprint == lastObservedFingerprint) {
            consecutiveSameCount += 1
        } else {
            lastObservedFingerprint = surface.surfaceFingerprint
            consecutiveSameCount = 1
        }
        if (consecutiveSameCount >= maxConsecutiveSameFingerprint) {
            return ShoppingScreenDecision(
                verdict = ShoppingPolicyVerdict.SKIP_PLATFORM,
                barrier = ShoppingBarrierKind.STAGNATION_LOOP,
                reasonCode = "SAME_SCREEN_STAGNATION",
                detail = "Surface fingerprint unchanged for $consecutiveSameCount consecutive steps; breaking loop",
                recommendedPlatformStatus = PlatformStatus.STEP_BUDGET_EXHAUSTED,
            )
        }

        // 6. Benign zero-token popup overlay (strictly excludes consent/payment/destructive targets)
        val dismissCandidate = GuiPopupMatcher.findSafeDismissCandidate(surface)
        if (dismissCandidate != null) {
            val label = dismissCandidate.text?.takeIf { it.isNotBlank() }
                ?: dismissCandidate.contentDescription.orEmpty()
            return ShoppingScreenDecision(
                verdict = ShoppingPolicyVerdict.DISMISS_POPUP_ZERO_TOKEN,
                barrier = ShoppingBarrierKind.BENIGN_POPUP,
                reasonCode = "BENIGN_POPUP_DISMISS",
                detail = "Benign popup dismiss control detected (${dismissCandidate.nodeId}: '$label')",
                dismissNodeId = dismissCandidate.nodeId,
                dismissLabel = label,
            )
        }

        return ShoppingScreenDecision(
            verdict = ShoppingPolicyVerdict.PROCEED,
            barrier = ShoppingBarrierKind.NONE,
            reasonCode = "SHOPPING_SURFACE_READY",
            detail = "Clean shopping surface ready for quote extraction",
        )
    }

    private fun isCheckoutOrPaymentScreen(surface: ObservedSurface): Boolean {
        if (GuiScreenSafetyDetector.isPaymentConfirmationScreen(surface)) return true
        return matchesAnyMarker(surface, EXTRA_CHECKOUT_MARKERS)
    }

    private fun isCaptchaOrSliderScreen(surface: ObservedSurface): Boolean {
        if (GuiScreenSafetyDetector.isCaptchaOrAntiBotScreen(surface)) return true
        return matchesAnyMarker(surface, EXTRA_CAPTCHA_MARKERS)
    }

    private fun isLoginWallScreen(surface: ObservedSurface): Boolean =
        matchesAnyMarker(surface, LOGIN_WALL_MARKERS)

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

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_SAME_FINGERPRINT: Int = 2

        private val EXTRA_CHECKOUT_MARKERS = listOf(
            "确认订单",
            "去结算",
            "结算页",
            "立即下单",
            "确认下单",
            "收银台",
            "选择支付方式",
            "实付款",
            "order confirmation",
            "checkout",
        )

        private val EXTRA_CAPTCHA_MARKERS = listOf(
            "按住滑块",
            "拖动下方滑块",
            "请按顺序点击",
            "行为验证",
            "访问过于频繁",
            "风险验证",
            "slide to continue",
        )

        private val LOGIN_WALL_MARKERS = listOf(
            "请登录",
            "立即登录",
            "登录/注册",
            "注册/登录",
            "手机号登录",
            "本机号码一键登录",
            "一键登录",
            "验证码登录",
            "密码登录",
            "微信一键登录",
            "登录后查看",
            "登录后继续",
            "账号登录",
            "sign in",
            "log in",
            "login required",
            "phone login",
        )
    }
}
