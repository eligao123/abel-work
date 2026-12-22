package org.mobileagent.v2.app

import java.util.Locale
import org.mobileagent.v2.app.order.CheckoutOrderVerifier
import org.mobileagent.v2.app.order.CheckoutSummary
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.app.stall.StallAndBlockerGuard
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState

/** Adapts a local blocker to the existing slow-brain clarification response. */
internal class Mode1StallPlanner {
    private val guard = StallAndBlockerGuard()
    private var action: String? = null
    private var hasObservation = false
    private var previousBusinessState: OrderingSurfaceState? = null
    private var pendingBlocker: Pair<String, StallAndBlockerGuard.AskUser>? = null
    private var stallClarificationReady = false
    private var stallRecoveryAttempts = 0

    fun consumeStallClarification(): Boolean = stallClarificationReady.also { stallClarificationReady = false }

    fun noteExecuted(summary: String) {
        action = summary
    }

    fun noteStallRecoveryReply() {
        stallRecoveryAttempts = (stallRecoveryAttempts + 1).coerceAtMost(2)
        action = null
        hasObservation = false
        previousBusinessState = null
        pendingBlocker = null
        stallClarificationReady = false
        guard.reset()
    }

    fun reset() {
        action = null
        hasObservation = false
        previousBusinessState = null
        pendingBlocker = null
        stallClarificationReady = false
        stallRecoveryAttempts = 0
        guard.reset()
    }

    fun invoke(backend: SlowBrainBackend, surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
        val clarification = clarify(surface, prompt, deadlineNanos)
        if (clarification != null) return clarification
        stallClarificationReady = false
        return backend.invoke(surface, prompt, deadlineNanos)
    }

    private fun clarify(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse? {
        if (surface.nodes.isEmpty() || surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) return null
        val businessState = OrderingSurfaceState.from(surface)
        if (previousBusinessState?.fingerprint != null && previousBusinessState?.fingerprint != businessState?.fingerprint) {
            stallRecoveryAttempts = 0
        }
        val stalledState = businessState?.fingerprint ?: "${surface.packageName}:${surface.surfaceFingerprint}"
        val summary = action ?: if (hasObservation) {
            val pending = pendingBlocker ?: return null
            if (pending.first == stalledState) {
                stallClarificationReady = true
                return clarificationResponse(recoveryAsk(pending.second), surface, deadlineNanos)
            }
            pendingBlocker = null
            return null
        } else "初始页面"
        action = null
        hasObservation = true
        pendingBlocker = null
        val labels = (surface.localRiskNodes + surface.nodes).filterNot { it.sensitive }
            .flatMap { listOfNotNull(it.text, it.contentDescription) }.distinct()
        val step = StallAndBlockerGuard.Step(
            "${surface.packageName}:${surface.surfaceFingerprint}",
            labels,
            summary,
            businessFingerprint = businessState?.fingerprint,
            businessClick = StallAndBlockerGuard.clickPoint(summary)?.let { (x, y) ->
                previousBusinessState?.controls?.any { it.contains(x, y) }
            } == true,
            orderingContext = businessState != null,
            dismissibleOverlay = surface.nodes.any { node ->
                node.enabled && node.clickable && !node.sensitive && node.bounds.width > 0 && node.bounds.height > 0 &&
                    listOfNotNull(node.text, node.contentDescription).any { dismissLabel.matches(it.trim()) }
            },
        )
        previousBusinessState = businessState
        // A cart can show a disabled checkout button while the minimum order remains unmet.
        val atCheckout = labels.any { it == "确认订单" || it == "订单确认" || it == "收银台" }
        val ask = guard.record(step, isCheckoutPage = atCheckout) ?: return null
        if (step.orderingContext == true && !atCheckout) pendingBlocker = stalledState to ask
        stallClarificationReady = true
        return clarificationResponse(recoveryAsk(ask), surface, deadlineNanos)
    }

    private fun recoveryAsk(ask: StallAndBlockerGuard.AskUser): StallAndBlockerGuard.AskUser =
        if (stallRecoveryAttempts == 0) ask else ask.copy(
            question = "加购或规格页继续没有变化，请手动点选必选项或底部确认按钮后继续，也可以说结束任务。",
            options = listOf("我手动点选后继续", "换个商品或店家", "结束任务"),
        )

    companion object {
        private val dismissLabel = Regex(
            "关闭(?:广告|弹窗|浮层)|跳过广告|暂不(?:开启|授权|使用)定位|暂不|以后再说|关闭|close|dismiss|[×✕✖]",
            RegexOption.IGNORE_CASE,
        )

        fun clarificationResponse(
            ask: StallAndBlockerGuard.AskUser, surface: ObservedSurface, deadlineNanos: Long,
        ): BrainResponse = CloudSlowBrainProtocol.ParsedResponse(
            actionKind = ActionKind.UNKNOWN,
            nodeId = null, xPx = null, yPx = null, endXPx = null, endYPx = null, text = null,
            done = false, summary = null, usage = TokenUsage(0, 0),
            clarificationQuestion = ask.question,
            clarificationOptions = ask.options.filterNot { it == "结束任务" }.take(CloudSlowBrainProtocol.MAX_CLARIFICATION_OPTIONS),
        ).toBrainResponse(surface, deadlineNanos)
    }
}

internal fun checkoutSummary(surface: ObservedSurface?): CheckoutSummary {
    val visible = surface?.takeUnless { it.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED }
    return CheckoutOrderVerifier.summary(
        visible?.nodes.orEmpty().flatMap { listOfNotNull(it.text, it.contentDescription).distinct() },
        visible?.localRiskNodes.orEmpty().map { CheckoutOrderVerifier.NodeText(it.text, it.contentDescription) },
    )
}

internal fun checkoutVoiceCopy(summary: CheckoutSummary?, locale: Locale): String {
    val merchant = summary?.merchantOrItem?.takeUnless(Gate1TaintScanner::containsTaint)
        ?.let { ScreenPrivacy.redact(it) }?.takeUnless { "[REDACTED" in it }
    return listOfNotNull(merchant, summary?.amount, MarsLocalizedCopy.text(MarsLocalizedCopy.Line.PAYMENT, locale))
        .joinToString(if (locale.language in setOf("zh", "cmn", "yue")) "，" else ", ")
}
