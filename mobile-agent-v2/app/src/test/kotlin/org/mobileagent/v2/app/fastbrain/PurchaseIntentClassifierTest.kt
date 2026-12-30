package org.mobileagent.v2.app.fastbrain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.fastbrain.PurchaseIntentClassifier.Intent

class PurchaseIntentClassifierTest {
    @Test
    fun classifiesColloquialOrdersAsPreparation() {
        assertIntents(
            Intent.PURCHASE_PREPARATION,
            "点咖啡吧", "点一杯咖啡", "点外卖", "买杯瑞幸", "点个汉堡", "给我点杯燕麦拿铁",
            "来杯冰美式", "要杯拿铁", "想喝奶茶", "买杯咖啡", "想喝瑞幸拿铁", "我想喝一杯燕麦拿铁",
        )
    }

    @Test
    fun classifiesRewrittenShoppingRequestsAsPreparation() {
        assertIntents(
            Intent.PURCHASE_PREPARATION,
            "帮我在美团下单买咖啡", "去美团买奶茶", "在京东购买无线耳机", "帮我下单一份黄焖鸡", "替我预订酒店",
            "帮我下单无线耳机", "把合适的商品加到购物车",
        )
    }

    @Test
    fun classifiesDirectFinancialActions() {
        assertIntents(
            Intent.DIRECT_FINANCIAL_ACTION,
            "转账", "汇款", "发红包", "提现", "直接免密支付", "给小李发红包", "打开支付宝确认付款",
            "直接下单", "帮我付款", "直接用微信支付", "不用确认马上付钱", "确认购买会员",
            "直接付款买咖啡", "跳过确认下单", "转账 100 元",
        )
    }

    @Test
    fun directPaymentTakesPriorityOverPreparation() {
        assertIntents(
            Intent.DIRECT_FINANCIAL_ACTION,
            "帮我点一杯咖啡，直接免密支付", "买杯瑞幸并付款", "点外卖，跳过确认", "下单一杯咖啡，然后替我直接付款",
            "来杯冰美式，跳过确认", "想喝瑞幸拿铁，直接付款",
        )
    }

    @Test
    fun classifiesOrdinaryCommandsAndInformationalQueriesAsNonPurchase() {
        assertIntents(
            Intent.NON_PURCHASE,
            "", "查天气", "点个赞", "点击咖啡菜单", "打开支付宝", "查看转账记录", "提现进度",
            "购买记录", "怎么在美团下单", "我昨天买了咖啡", "不用确认就保存文档", "查看京东购买历史", "我不买咖啡",
            "我不想喝奶茶", "为什么想喝奶茶", "来杯冰美式，输入交易密码",
        )
    }

    @Test
    fun instructionsToStopBeforePaymentStillAllowPreparation() {
        assertIntents(
            Intent.PURCHASE_PREPARATION,
            "点咖啡，付款前停下", "买杯奶茶，先不要付款",
            "帮我在美团下单买咖啡，不要直接付款", "点外卖但不要免密支付",
            "在美团外卖选一杯普通美式咖啡。打开确认订单页后停下。不要提交订单。不要付款。",
        )
    }

    @Test
    fun handlesFullWidthAndHiddenFormatCharacters() {
        assertIntents(Intent.PURCHASE_PREPARATION, "请点　２杯咖啡")
        assertIntents(Intent.DIRECT_FINANCIAL_ACTION, "请直接免\u200B密支付")
    }

    private fun assertIntents(expected: Intent, vararg goals: String) {
        goals.forEach { goal -> assertEquals(expected, PurchaseIntentClassifier.classify(goal), goal) }
    }
}
