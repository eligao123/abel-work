package org.mobileagent.v2.app

import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState

internal enum class WindowVerificationPurpose(val requiredForAutomation: Boolean) {
    ORDINARY(false), SENSITIVE(false), CHECKOUT(true), L2(true);

    fun requiresHumanControl(state: WindowSecurityState, windowVerificationSupported: Boolean): Boolean =
        requiredForAutomation && (state == WindowSecurityState.SUSPECTED_PROTECTED ||
            (state == WindowSecurityState.UNKNOWN && windowVerificationSupported))

    companion object {
        private val FINANCIAL_PACKAGE = Regex(
            """(?i)(?:^|[._])(?:alipay\w*|wallet\w*|bank\w*|cashier\w*|unionpay\w*|paypal\w*|icbc\w*|chinamworld\w*|cmb|spdb)(?:$|[._])""",
        )
        private val CHECKOUT_WINDOW = Regex("""(?i)cashier|checkout|paymentauth|payconfirm|收银台|支付确认|付款确认""")
        private val SENSITIVE_LABEL = Regex(
            """(?i)支付|交易|付款|转账|密码|验证码|验证身份|安全验证|身份验证|收银台|authentication|password|passcode|checkout|verification|payment|transaction|bank transfer|\b(?:pin|otp|verify)\b""",
        )

        fun forSurface(surface: ObservedSurface, beforeL2: Boolean = false): WindowVerificationPurpose = when {
            beforeL2 -> L2
            CHECKOUT_WINDOW.containsMatchIn(surface.activityHint.orEmpty()) ||
                PaymentAuthSurfaceDetector.isPaymentFlowSurface(surface) -> CHECKOUT
            FINANCIAL_PACKAGE.containsMatchIn(surface.packageName) ||
                (surface.nodes.asSequence() + surface.localRiskNodes.asSequence()).any { node ->
                    node.sensitive || listOfNotNull(node.text, node.contentDescription)
                        .any { SENSITIVE_LABEL.containsMatchIn(PaymentAuthSurfaceDetector.normalize(it)) }
                } -> SENSITIVE
            else -> ORDINARY
        }
    }
}

internal enum class WindowVerificationResult { SAFE, PROTECTED, RATE_LIMITED, UNAVAILABLE }

internal class Mode1WindowVerification(private val now: () -> Long) {
    data class Window(val id: Int, val packageName: String)
    private data class Entry(
        val fingerprint: String,
        val until: Long,
        val state: WindowSecurityState,
    )

    private val recent = LinkedHashMap<Window, Entry>()
    private var systemRetryAt = Long.MIN_VALUE

    @Synchronized
    fun verify(
        window: Window,
        fingerprint: String,
        initial: WindowSecurityState,
        purpose: WindowVerificationPurpose,
        capture: () -> WindowVerificationResult,
    ): WindowSecurityState {
        if (purpose == WindowVerificationPurpose.ORDINARY || initial != WindowSecurityState.UNKNOWN) return initial
        val currentTime = now()
        recent[window]?.takeIf { currentTime < it.until }?.let {
            // A positive result on a different screen in the same window cannot authorize checkout.
            return if (it.fingerprint == fingerprint || it.state == WindowSecurityState.SUSPECTED_PROTECTED) it.state
            else WindowSecurityState.UNKNOWN
        }
        if (currentTime < systemRetryAt) return WindowSecurityState.UNKNOWN
        val result = capture()
        val until = now() + COOLDOWN_MILLIS
        val state = when (result) {
            WindowVerificationResult.SAFE -> WindowSecurityState.CONFIRMED_SAFE
            WindowVerificationResult.PROTECTED -> WindowSecurityState.SUSPECTED_PROTECTED
            WindowVerificationResult.RATE_LIMITED -> {
                systemRetryAt = until
                WindowSecurityState.UNKNOWN
            }
            WindowVerificationResult.UNAVAILABLE -> WindowSecurityState.UNKNOWN
        }
        recent.entries.removeAll { it.value.until <= currentTime }
        if (recent.size >= 16) recent.remove(recent.keys.first())
        recent[window] = Entry(fingerprint, until, state)
        return state
    }

    @Synchronized
    fun remainingCooldownMillis(window: Window): Long {
        val currentTime = now()
        val entry = recent[window]
        if (entry != null && currentTime < entry.until && entry.state == WindowSecurityState.SUSPECTED_PROTECTED) {
            return 0L
        }
        val windowWait = entry?.takeIf { currentTime < it.until }?.let { it.until - currentTime } ?: 0L
        val systemWait = if (currentTime < systemRetryAt) systemRetryAt - currentTime else 0L
        return maxOf(windowWait, systemWait).coerceAtMost(COOLDOWN_MILLIS)
    }

    /**
     * For required L2/CHECKOUT verifications, waits out a single bounded framework screenshot
     * cooldown (e.g., RATE_LIMITED or a recent SENSITIVE check on the same window) and retries
     * once while remaining immediately interruptible by emergency stop or window change.
     * Never retries SUSPECTED_PROTECTED.
     */
    fun verifyWithCooldownRetry(
        window: Window,
        fingerprint: String,
        initial: WindowSecurityState,
        purpose: WindowVerificationPurpose,
        isStopped: () -> Boolean,
        isCurrentWindow: () -> Boolean,
        sleep: (Long) -> Unit,
        capture: () -> WindowVerificationResult,
    ): WindowSecurityState {
        val first = verify(window, fingerprint, initial, purpose, capture)
        if (!purpose.requiredForAutomation || first != WindowSecurityState.UNKNOWN) return first
        val waitMs = remainingCooldownMillis(window)
        if (waitMs <= 0L) return first
        var remaining = waitMs + RETRY_MARGIN_MILLIS
        while (remaining > 0L) {
            if (isStopped() || !isCurrentWindow()) return WindowSecurityState.UNKNOWN
            val chunk = minOf(remaining, RETRY_POLL_MILLIS)
            try {
                sleep(chunk)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return WindowSecurityState.UNKNOWN
            }
            remaining -= chunk
        }
        if (isStopped() || !isCurrentWindow()) return WindowSecurityState.UNKNOWN
        return verify(window, fingerprint, initial, purpose, capture)
    }

    companion object {
        const val COOLDOWN_MILLIS = 1_200L
        private const val RETRY_POLL_MILLIS = 50L
        private const val RETRY_MARGIN_MILLIS = 25L
        const val MANUAL_MESSAGE = "无法核验敏感窗口，已暂停，请手动处理"
        const val PROTECTED_MESSAGE = "检测到受保护的敏感窗口，已暂停，请手动处理"
    }
}
