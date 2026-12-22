package org.mobileagent.v2.app.shopping

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CrossModuleActivityBoard.Status

class ShoppingRuntimeModuleTest {
    private fun quote(line: String) = PriceCompareQuoteRow(
        rank = 1,
        platformId = "jd",
        platformName = "京东",
        shopOrChannel = "自营",
        displayPrice = "¥99",
        priceYuan = 99.0,
        rawSpec = "500ml",
        unitPriceLabel = "¥99/L",
        specNeedsVerification = false,
        titleSummary = "测试商品",
        formattedLine = line,
    )

    @Test
    fun `completed comparisons summarize quote count and first line`() {
        val ok = ShoppingStatusMapper.completionSummary(
            PriceCompareUiPhase.COMPLETED,
            quoteCount = 2,
            firstQuoteLine = "京东自营 ¥99",
        )
        assertEquals(Status.SUCCEEDED, ok.status)
        assertEquals("已整理 2 条报价。首条：京东自营 ¥99", ok.summary)

        val empty = ShoppingStatusMapper.completionSummary(PriceCompareUiPhase.COMPLETED, 0, "unused")
        assertEquals(Status.FAILED, empty.status)
        assertEquals("暂无可核验的报价。", empty.summary)

        val missingLine = ShoppingStatusMapper.completionSummary(PriceCompareUiPhase.COMPLETED, 2, null)
        assertEquals(Status.FAILED, missingLine.status)
        assertEquals("暂无可核验的报价。", missingLine.summary)
    }

    @Test
    fun `non completed phases map to deterministic board statuses`() {
        val human = ShoppingStatusMapper.completionSummary(PriceCompareUiPhase.YIELDED_FOR_HUMAN, 0, null)
        assertEquals(Status.PAUSED_FOR_HUMAN, human.status)
        assertEquals("遇到登录或安全确认，需要你在应用里接手。", human.summary)

        val halted = ShoppingStatusMapper.completionSummary(PriceCompareUiPhase.HALTED_EMERGENCY_STOP, 3, "ignored")
        assertEquals(Status.BLOCKED, halted.status)
        assertEquals("急停已触发，比价已中止。", halted.summary)

        for (phase in listOf(
            PriceCompareUiPhase.IDLE,
            PriceCompareUiPhase.RUNNING,
            PriceCompareUiPhase.CANCELLED,
            PriceCompareUiPhase.DEGRADED_GUI_UNAVAILABLE,
            PriceCompareUiPhase.GUI_BUSY,
            PriceCompareUiPhase.NO_INSTALLED_PLATFORMS,
        )) {
            val fallback = ShoppingStatusMapper.completionSummary(phase, 1, "ignored")
            assertEquals(Status.FAILED, fallback.status, phase.name)
            assertEquals("比价未能完成。", fallback.summary, phase.name)
        }
    }

    @Test
    fun `safe summary projects quotes and falls back when provider throws`() {
        val ok = ShoppingStatusMapper.safeCompletionSummary(PriceCompareUiPhase.COMPLETED) {
            listOf(quote("京东自营 ¥99"), quote("天猫旗舰 ¥109"))
        }
        assertEquals(Status.SUCCEEDED, ok.status)
        assertEquals("已整理 2 条报价。首条：京东自营 ¥99", ok.summary)

        val empty = ShoppingStatusMapper.safeCompletionSummary(PriceCompareUiPhase.COMPLETED) { emptyList() }
        assertEquals(Status.FAILED, empty.status)
        assertEquals("暂无可核验的报价。", empty.summary)

        val thrown = ShoppingStatusMapper.safeCompletionSummary(PriceCompareUiPhase.COMPLETED) {
            error("provider failed")
        }
        assertEquals(Status.FAILED, thrown.status)
        assertEquals("比价未能完成。", thrown.summary)

        val thrownOther = ShoppingStatusMapper.safeCompletionSummary(PriceCompareUiPhase.HALTED_EMERGENCY_STOP) {
            error("provider failed")
        }
        assertEquals(Status.FAILED, thrownOther.status)
        assertEquals("比价未能完成。", thrownOther.summary)
    }
}