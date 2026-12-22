package org.mobileagent.v2.app

import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState
import java.text.Normalizer
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/** Audit and pause/handoff status constants shared across Mode 1 HITL flows. */
object Mode1HumanIntervention {
    const val STATUS_WAITING_CLARIFICATION = "WAITING_CLARIFICATION"
    const val STATUS_WAITING_HUMAN_AUTH = "WAITING_HUMAN_AUTH"
    const val STATUS_INTERVENTION_TIMEOUT = "PAUSED_INTERVENTION_TIMEOUT"
    const val STATUS_PAYMENT_AUTH_PENDING = "PAUSED_PAYMENT_AUTH_PENDING"
    const val STATUS_CLARIFICATION_LIMIT = "PAUSED_CLARIFICATION_LIMIT"
    const val STATUS_CANCELLED_BY_USER = "CANCELLED_BY_USER"

    const val DEFAULT_CLARIFICATION_TIMEOUT_SECONDS = 120L
    const val DEFAULT_PAYMENT_AUTH_TIMEOUT_SECONDS = 180L

    val NON_TERMINAL_AUDIT_STATUSES = setOf(
        "RUNNING",
        "WAITING_L2",
        TaskLoopPause.STATUS,
        Mode1UserPause.PAUSED,
        STATUS_WAITING_CLARIFICATION,
        STATUS_WAITING_HUMAN_AUTH,
    )
}

/** Foreground human-in-the-loop request raised by [Mode1TaskOrchestrator]. */
sealed class Mode1InterventionRequest {
    abstract val step: Int
    abstract val targetPackage: String
    abstract val timeoutSeconds: Long

    data class Clarification(
        override val step: Int,
        override val targetPackage: String,
        val question: String,
        val options: List<String>,
        val budgetSummary: String,
        override val timeoutSeconds: Long = Mode1HumanIntervention.DEFAULT_CLARIFICATION_TIMEOUT_SECONDS,
    ) : Mode1InterventionRequest()

    data class PaymentAuthHandoff(
        override val step: Int,
        override val targetPackage: String,
        val reasonSummary: String,
        val actionSummary: String,
        val budgetSummary: String,
        override val timeoutSeconds: Long = Mode1HumanIntervention.DEFAULT_PAYMENT_AUTH_TIMEOUT_SECONDS,
        val checkoutSummary: String? = null,
    ) : Mode1InterventionRequest()

    data class CheckoutReview(
        override val step: Int,
        override val targetPackage: String,
        val summary: String,
        override val timeoutSeconds: Long = Mode1HumanIntervention.DEFAULT_CLARIFICATION_TIMEOUT_SECONDS,
    ) : Mode1InterventionRequest()
}

internal const val ALLOW_ORDER = "允许下单"

internal val Mode1InterventionRequest.checkoutAnnouncement: String?
    get() = when (this) {
        is Mode1InterventionRequest.CheckoutReview -> summary
        is Mode1InterventionRequest.PaymentAuthHandoff -> checkoutSummary
        is Mode1InterventionRequest.Clarification -> null
    }

/** Operator decision returning control back to [Mode1TaskOrchestrator]. */
sealed class Mode1InterventionDecision {
    data class ClarificationAnswer(val answer: String) : Mode1InterventionDecision()
    data object AuthDoneResume : Mode1InterventionDecision()
    data object AuthDoneFinish : Mode1InterventionDecision()
    data object Cancel : Mode1InterventionDecision()
    data object TimedOut : Mode1InterventionDecision()
}

internal class Mode1InterventionCountdown(
    timeoutSeconds: Long,
    private val nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) {
    enum class Emphasis { NORMAL, WARNING, DANGER }

    data class Status(val remainingSeconds: Long, val text: String, val emphasis: Emphasis)

    private val durationMs = TimeUnit.SECONDS.toMillis(timeoutSeconds.coerceAtLeast(0))
    val deadlineElapsedMs = nowMs().let { start ->
        if (start > Long.MAX_VALUE - durationMs) Long.MAX_VALUE else start + durationMs
    }

    fun status(): Status {
        val now = nowMs()
        val remainingMs = if (now >= deadlineElapsedMs) 0L else deadlineElapsedMs - now
        val seconds = remainingMs / 1_000 + if (remainingMs % 1_000 == 0L) 0 else 1
        if (seconds == 0L) return Status(0, "等待已超时，正在安全暂停…", Emphasis.DANGER)
        val time = if (seconds >= 60) {
            "${seconds / 60} 分 ${twoDigits(seconds % 60)} 秒"
        } else {
            "${twoDigits(seconds)} 秒"
        }
        val emphasis = if (seconds <= 30) Emphasis.WARNING else Emphasis.NORMAL
        return Status(seconds, "剩余 ${time}后自动安全暂停", emphasis)
    }

    private fun twoDigits(seconds: Long): String = seconds.toString().padStart(2, '0')

    companion object {
        // A prompt is shared by the worker and both UI surfaces.
        private val waiting = WeakHashMap<Mode1InterventionPrompt, Mode1InterventionCountdown>()

        @Synchronized
        fun start(prompt: Mode1InterventionPrompt) {
            waiting[prompt] = Mode1InterventionCountdown(prompt.request.timeoutSeconds)
        }

        @Synchronized
        fun forPrompt(prompt: Mode1InterventionPrompt): Mode1InterventionCountdown? = waiting[prompt]

        @Synchronized
        fun finish(prompt: Mode1InterventionPrompt) {
            waiting.remove(prompt)
        }
    }
}

/**
 * Pure-Kotlin payment, checkout, biometric, and credential surface detector used to pause
 * automatic clicking and hand final authentication back to the human operator.
 */
object PaymentAuthSurfaceDetector {
    private val FORMAT_CONTROLS = Regex("[\\u200B-\\u200F\\uFEFF\\u202A-\\u202E\\u2066-\\u2069]")

    private val BIOMETRIC_OR_CREDENTIAL_PATTERN = Regex(
        "(?i)(?:指纹(?:验证|支付|识别|付款)|面容(?:验证|支付|识别|付款|ID)|刷脸(?:验证|支付|付款)|" +
            "(?:支付|交易|付款|手势|锁屏|安全)密码|输入密码|验证身份|身份验证|生物识别|滑动(?:确认)?(?:付款|支付)|" +
            "fingerprint|biometric|face\\s*id|verify\\s+(?:identity|payment|it's\\s+you)|" +
            "enter\\s+(?:pin|passcode|password)|payment\\s+(?:pin|password|verification)|" +
            "confirm\\s+with\\s+(?:fingerprint|biometric|face))",
    )

    private val PAYMENT_CONTEXT_PATTERN = Regex(
        "(?i)(?:应付(?:金额)?|实付(?:金额)?|待支付|付款金额|支付金额|收银台|确认付款|立即支付|" +
            "微信支付|支付宝支付|免密支付|确认订单|去支付|提交订单|" +
            "total\\s+due|amount\\s+due|payment\\s+amount|checkout|confirm\\s+payment|pay\\s+now)",
    )

    private val PAYMENT_COMPLETED_PATTERN = Regex(
        "(?i)(?:支付成功|付款成功|下单成功|订单已支付|交易成功|已付款|payment\\s+successful|order\\s+confirmed|paid\\s+successfully)",
    )

    fun normalize(label: String): String =
        Normalizer.normalize(label, Normalizer.Form.NFKC)
            .replace(FORMAT_CONTROLS, "")
            .trim()

    private fun surfaceLabels(surface: ObservedSurface): List<String> = buildList {
        surface.activityHint?.takeIf { it.isNotBlank() }?.let(::add)
        for (node in surface.nodes) {
            node.text?.takeIf { it.isNotBlank() }?.let(::add)
            node.contentDescription?.takeIf { it.isNotBlank() }?.let(::add)
        }
        for (node in surface.localRiskNodes) {
            node.text?.takeIf { it.isNotBlank() }?.let(::add)
            node.contentDescription?.takeIf { it.isNotBlank() }?.let(::add)
        }
    }

    fun isPaymentFlowSurface(surface: ObservedSurface): Boolean {
        val labels = surfaceLabels(surface).map(::normalize).filter { it.isNotEmpty() }
        if (labels.isEmpty()) return false
        if (labels.any { MultilingualSafetyTerms.checkout.containsMatchIn(MultilingualSafetyTerms.normalize(it)) }) return true
        val hasCompletedMarker = labels.any { PAYMENT_COMPLETED_PATTERN.containsMatchIn(it) }
        val hasBiometricMarker = labels.any { BIOMETRIC_OR_CREDENTIAL_PATTERN.containsMatchIn(it) }
        if (hasCompletedMarker && !hasBiometricMarker) return false
        return hasBiometricMarker || labels.any {
            PAYMENT_CONTEXT_PATTERN.containsMatchIn(it) || FinancialActionRisk.requiresApproval(it)
        }
    }

    fun detectAuthSurface(surface: ObservedSurface, inPaymentFlow: Boolean): String? {
        if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
            return if (inPaymentFlow) {
                "支付/认证页面受系统 FLAG_SECURE 安全保护，请您亲自完成验证"
            } else {
                null
            }
        }
        val labels = surfaceLabels(surface).map(::normalize).filter { it.isNotEmpty() }
        if (labels.any { BIOMETRIC_OR_CREDENTIAL_PATTERN.containsMatchIn(it) } ||
            (inPaymentFlow && labels.any { MultilingualSafetyTerms.credential.containsMatchIn(MultilingualSafetyTerms.normalize(it)) })
        ) {
            return "检测到指纹/面容/密码认证界面，请您亲自完成验证"
        }
        return null
    }

    fun isPaymentOrCheckoutAction(
        proposal: ActionProposal,
        surface: ObservedSurface,
        inPaymentFlow: Boolean,
    ): Boolean {
        if (proposal.actionKind == ActionKind.PAY || inPaymentFlow) return true
        val target = proposal.nodeId?.let(surface::nodeById)
        if (target != null) {
            val targetLabels = listOfNotNull(target.text, target.contentDescription)
                .map(::normalize)
                .filter { it.isNotEmpty() }
            if (targetLabels.any {
                    FinancialActionRisk.requiresApproval(it) || BIOMETRIC_OR_CREDENTIAL_PATTERN.containsMatchIn(it) ||
                        MultilingualSafetyTerms.checkout.containsMatchIn(MultilingualSafetyTerms.normalize(it))
                }
            ) {
                return true
            }
        }
        return isPaymentFlowSurface(surface)
    }

    fun isStillOnPaymentOrAuthSurface(surface: ObservedSurface, inPaymentFlow: Boolean): Boolean {
        if (detectAuthSurface(surface, inPaymentFlow) != null) return true
        val labels = surfaceLabels(surface).map(::normalize).filter { it.isNotEmpty() }
        if (labels.any { MultilingualSafetyTerms.checkout.containsMatchIn(MultilingualSafetyTerms.normalize(it)) }) return true
        if (labels.any { PAYMENT_COMPLETED_PATTERN.containsMatchIn(it) }) return false
        return labels.any { FinancialActionRisk.requiresApproval(it) }
    }
}
