package org.mobileagent.v2.app

import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState

internal class MeituanSearchVerification private constructor(private val query: String) {
    private var typedQuery = false

    fun noteInput(packageName: String?, text: String?) {
        if (isMeituan(packageName)) typedQuery = text?.trim() == query
    }

    fun verify(surface: ObservedSurface, windowActivity: String?): Boolean =
        typedQuery && isMeituan(surface.packageName) && windowActivity == RESULT_ACTIVITY &&
            !surface.coverageIncomplete && !surface.isSecureFlagSuspected && surface.hiddenNodeBlockDetail == null &&
            surface.effectiveWindowSecurityState != WindowSecurityState.SUSPECTED_PROTECTED &&
            surface.viewportWidthPx > 0 && surface.viewportHeightPx > 0 &&
            (surface.nodes.asSequence() + surface.localRiskNodes.asSequence()).any { node ->
                node.enabled && !node.sensitive && node.bounds.top >= 0 && node.bounds.height > 0 &&
                    node.bounds.bottom <= surface.viewportHeightPx / 5 &&
                    node.bounds.width >= surface.viewportWidthPx / 4 &&
                    (node.editable || node.clickable || node.contentDescription?.trim() == "搜索框") &&
                    node.text?.trim() == query
            }

    companion object {
        const val UNVERIFIED = "MEITUAN_SEARCH_UNVERIFIED"
        const val UNVERIFIED_MESSAGE = "未能核实美团已显示原关键词的搜索结果。请检查当前页面后重试。"
        const val VERIFIED_MESSAGE = "已核实美团显示原关键词的搜索结果。"
        private const val RESULT_ACTIVITY = "com.sankuai.meituan.search.result.SearchResultActivity"
        private val searchOnly = Regex(
            """(?:请)?(?:(?:帮我|只)(?:在)?|在)?美团(?:外卖)?(?:里|中|上)?\s*搜索\s*[「“"]?([\p{L}\p{N}][\p{L}\p{N}· +_-]{0,39}?)[」”"]?(?:[，,]?(?:显示搜索结果后停止|只看搜索结果))?[。.!！]?""",
        )
        private val otherAction = Regex("下单|结算|提交|支付|付款|购物车|对比|并|然后|之后|购买|打开|查找|查看|选择")

        fun isMeituan(packageName: String?): Boolean =
            packageName == "com.sankuai.meituan" || packageName == "com.sankuai.meituan.takeoutnew"

        fun forGoal(goal: String): MeituanSearchVerification? {
            val query = searchOnly.matchEntire(goal.trim())?.groupValues?.get(1)?.trim() ?: return null
            return query.takeUnless(otherAction::containsMatchIn)?.let(::MeituanSearchVerification)
        }
    }
}
