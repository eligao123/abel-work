package org.mobileagent.v2.app.research

import org.mobileagent.v2.app.fastbrain.SlowBrainHandoffRequest
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationRoute
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.kernel.Gate1TaintScanner

internal object WebResearchAppFallback {
    const val LABEL = "改为打开 App 现查"

    fun dispatch(query: String, sessionId: String, canDispatch: () -> Boolean): OrchestrationDecision.Dispatch? {
        val topic = query.trim()
        if (topic.isEmpty() || topic.length > 2_048 || Gate1TaintScanner.containsTaint(topic) ||
            FinancialActionRisk.requiresApproval(topic) || !canDispatch()
        ) return null
        val goal = "在适合的已安装 App 内搜索并查阅「$topic」的相关资料或实时价格，完成后汇报查询结果。只浏览查询，不下单、不支付、不转账。"
        return OrchestrationDecision.Dispatch(
            OrchestrationRoute.MODE1_GUI,
            OrchestrationTask.Mode1(SlowBrainHandoffRequest(
                originalGoal = topic,
                effectiveGoal = goal,
                fastBrainCapabilitySummary = "",
                chatSessionId = sessionId,
                readOnlyL1 = true,
            )),
            reply = "正在打开 App 查询。",
            usage = null,
            canDispatch = canDispatch,
        )
    }
}
