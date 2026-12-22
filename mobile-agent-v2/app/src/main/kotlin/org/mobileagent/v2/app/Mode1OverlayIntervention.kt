package org.mobileagent.v2.app

internal object CheckoutSummaryHighlighter {
    private val AMOUNT_PATTERN = Regex(
        """(?:实付|应付|合计|总计)(?:金额)?[：:\s]*¥?\s?\d[\d,]*(?:\.\d{1,2})?\s*元?|¥\s?\d[\d,]*(?:\.\d{1,2})?""",
    )

    fun findPayableAmountRanges(summary: String): List<IntRange> =
        AMOUNT_PATTERN.findAll(summary).map { it.range }.toList()
}

internal sealed interface Mode1OverlayDecisionAction {
    data object NoOp : Mode1OverlayDecisionAction
    data object AcknowledgeCheckout : Mode1OverlayDecisionAction
    data class Submit(
        val decision: Mode1InterventionDecision,
        val returnToBackground: Boolean,
    ) : Mode1OverlayDecisionAction
}

internal object Mode1OverlayInterventionPolicy {
    fun decisionAction(
        prompt: Mode1InterventionPrompt,
        decision: Mode1InterventionDecision?,
        controllerForeground: Boolean,
    ): Mode1OverlayDecisionAction {
        if (prompt.decision.isDone) return Mode1OverlayDecisionAction.NoOp
        if (decision == null) {
            return if (prompt.request is Mode1InterventionRequest.PaymentAuthHandoff) {
                Mode1OverlayDecisionAction.AcknowledgeCheckout
            } else {
                Mode1OverlayDecisionAction.NoOp
            }
        }
        val returnsToTask = !prompt.sandbox && controllerForeground &&
            (decision is Mode1InterventionDecision.ClarificationAnswer || decision == Mode1InterventionDecision.AuthDoneResume)
        return Mode1OverlayDecisionAction.Submit(decision, returnsToTask)
    }
}

internal data class Mode1OverlayIntervention(
    val title: String,
    val explanation: String,
    val choices: List<Choice>,
    val endLabel: String,
) {
    data class Choice(val label: String, val decision: Mode1InterventionDecision?)

    companion object {
        fun allowsFreeText(request: Mode1InterventionRequest): Boolean =
            request is Mode1InterventionRequest.Clarification

        fun forForeground(
            request: Mode1InterventionRequest?,
            externalForeground: Boolean,
            acknowledged: Boolean,
        ): Mode1OverlayIntervention? {
            if (!externalForeground || request == null) return null
            return when (request) {
                is Mode1InterventionRequest.Clarification -> Mode1OverlayIntervention(
                    "等待您的回复", request.question,
                    request.options.filter(String::isNotBlank).distinct().map {
                        Choice(it, Mode1InterventionDecision.ClarificationAnswer(it))
                    },
                    "终止",
                )
                is Mode1InterventionRequest.CheckoutReview -> Mode1OverlayIntervention(
                    "核对订单", request.summary,
                    listOf(Choice(ALLOW_ORDER, Mode1InterventionDecision.ClarificationAnswer(ALLOW_ORDER))),
                    "取消",
                )
                is Mode1InterventionRequest.PaymentAuthHandoff -> {
                    val needsReview = request.checkoutSummary != null && !acknowledged
                    Mode1OverlayIntervention(
                        if (needsReview) "核对订单" else "请本人完成支付／认证",
                        request.checkoutSummary ?: request.reasonSummary,
                        if (needsReview) listOf(Choice(ALLOW_ORDER, null)) else listOf(
                            Choice("已完成，继续检查", Mode1InterventionDecision.AuthDoneResume),
                            Choice("已完成并结束", Mode1InterventionDecision.AuthDoneFinish),
                        ),
                        if (needsReview) "取消" else "终止",
                    )
                }
            }
        }
    }
}

internal class Mode1LoopOverlayContent(pause: TaskLoopPause) {
    val status = "页面重复，已暂停"
    val title = "检测到页面循环（第 ${pause.steps} 步）"
    val reason = pause.reason.description
    val guidance = "您可以先手动点选或滑动目标页面，再点下方继续"
}
