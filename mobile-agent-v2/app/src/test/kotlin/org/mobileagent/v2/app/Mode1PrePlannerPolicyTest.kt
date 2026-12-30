package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Mode1PrePlannerPolicyTest {

    @Test
    fun `skips pre-planner for explicit single-app rule-guided Meituan order prompt`() {
        val prompt = "在美团外卖选一杯普通美式咖啡。选品规则：直接搜美式咖啡，选现在能送达、满足起送且价格最便宜的有货普通美式，规格选最便宜默认项，不用追问。加入该店购物车后点去结算进入确认订单页，到了立刻停下，报告店名、商品、数量和预计应付金额。不要提交订单，不要付款。"
        assertTrue(Mode1PrePlannerPolicy.shouldSkipPrePlanner(prompt, "com.sankuai.meituan", hasFastAppTarget = true))
        assertTrue(Mode1PrePlannerPolicy.shouldSkipPrePlanner(prompt, null, hasFastAppTarget = true))
    }

    @Test
    fun `keeps pre-planner for ambiguous goals, missing target app, or multi-app comparisons`() {
        val prompt = "在美团外卖选一杯普通美式咖啡。选品规则：直接搜美式咖啡，不用追问。"
        assertFalse(Mode1PrePlannerPolicy.shouldSkipPrePlanner(prompt, null, hasFastAppTarget = false))
        assertFalse(
            Mode1PrePlannerPolicy.shouldSkipPrePlanner(
                "帮我对比美团和饿了么的美式咖啡哪家更便宜，直接搜",
                "com.sankuai.meituan",
                hasFastAppTarget = true,
            ),
        )
        assertFalse(
            Mode1PrePlannerPolicy.shouldSkipPrePlanner(
                "帮我看看附近有什么好吃的",
                "com.sankuai.meituan",
                hasFastAppTarget = true,
            ),
        )
        assertFalse(Mode1PrePlannerPolicy.shouldSkipPrePlanner("   ", "com.sankuai.meituan", hasFastAppTarget = true))
    }
}
