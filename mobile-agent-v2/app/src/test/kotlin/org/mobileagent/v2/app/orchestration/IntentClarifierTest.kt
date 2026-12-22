package org.mobileagent.v2.app.orchestration

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.orchestration.IntentClarifier.Result
import java.util.Locale

class IntentClarifierTest {
    @Test fun travelClarifiesDestinationAndTransport() {
        val clarifier = IntentClarifier()
        assertInstanceOf(Result.Prompt::class.java, clarifier.advance("打车", scope = "travel"))
        val ready = assertInstanceOf(Result.Ready::class.java, clarifier.advance("北京站", scope = "travel"))
        assertTrue(ready.goal.contains("北京站"))
    }

    @Test fun focusAndReminderClarifyTheirMissingSlot() {
        val clarifier = IntentClarifier()
        assertInstanceOf(Result.Prompt::class.java, clarifier.advance("开启专注计时", scope = "focus"))
        assertTrue(assertInstanceOf(Result.Ready::class.java, clarifier.advance("25分钟", scope = "focus")).goal.contains("25分钟"))
        assertInstanceOf(Result.Prompt::class.java, clarifier.advance("提醒我带伞", scope = "reminder"))
        assertTrue(assertInstanceOf(Result.Ready::class.java, clarifier.advance("今晚", scope = "reminder")).goal.contains("今晚"))
    }

    @Test fun purchaseAndFoodCommandsPassThroughWithoutDomainSpecificClarification() {
        for (input in listOf("点一杯咖啡", "在美团点一份外卖", "买一箱牛奶")) {
            assertEquals(Result.PassThrough, IntentClarifier().advance(input))
        }
    }

    @Test fun directFinancialAndOutOfScopeInputsStillPassThrough() {
        for (input in listOf("直接付款", "查一下最新价格")) {
            assertEquals(Result.PassThrough, IntentClarifier().advance(input, locale = Locale.US))
        }
    }
}
