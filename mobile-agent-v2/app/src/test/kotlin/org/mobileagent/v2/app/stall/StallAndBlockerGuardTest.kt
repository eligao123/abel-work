package org.mobileagent.v2.app.stall

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.stall.StallAndBlockerGuard.Reason
import org.mobileagent.v2.app.stall.StallAndBlockerGuard.Step

class StallAndBlockerGuardTest {
    private val guard = StallAndBlockerGuard()

    @Test
    fun blockerNeedsTwoStepsOutsideCheckoutAndUsesTheVisibleDifference() {
        assertNull(guard.record(step("store", "商品列表")))
        val decision = requireNotNull(guard.record(step("cart", "起送价 ¥20，商品小计 ¥14.50，距起送还差 ￥５．５０ 元")))

        assertEquals("ASK_USER", decision.kind)
        assertEquals(Reason.MINIMUM_ORDER, decision.reason)
        assertEquals("5.50", decision.shortfallYuan)
        assertTrue(decision.question.contains("还差5.50元"))
        assertEquals(listOf("加同店热门凑单", "换一家无起送限制", "我手动选完继续", "结束任务"), decision.options)
    }

    @Test
    fun recognizesEveryBlockerPhraseWithActionableOptions() {
        val cases = mapOf(
            "差 3 元起送" to Reason.MINIMUM_ORDER,
            "还差 3 元" to Reason.MINIMUM_ORDER,
            "未满起送" to Reason.MINIMUM_ORDER,
            "去凑单" to Reason.MINIMUM_ORDER,
            "起送价" to Reason.MINIMUM_ORDER,
            "已售罄" to Reason.SOLD_OUT,
            "必选" to Reason.REQUIRED_SELECTION,
        )
        for ((text, reason) in cases) {
            guard.reset()
            assertNull(guard.record(step("one", text)))
            val decision = requireNotNull(guard.record(step("two", text)))
            assertEquals(reason, decision.reason, text)
            assertEquals("ASK_USER", decision.kind)
            assertTrue(decision.options.size in 3..4)
            assertTrue(decision.options.contains("结束任务"))
        }
    }

    @Test
    fun splitShortfallNodesAndCurrencySignsAreRecognized() {
        guard.record(step("store"))
        assertEquals(
            "3.20",
            guard.record(step("cart", "距离起送", "还差", "¥ 3.20", "元"))?.shortfallYuan,
        )
    }

    @Test
    fun totalsAndThresholdsDoNotBecomeAnInventedDifference() {
        guard.record(step("store"))
        val decision = requireNotNull(guard.record(step("cart", "起送价 ¥20", "商品小计 ¥10", "满30元减3元")))

        assertNull(decision.shortfallYuan)
        assertFalse(decision.question.any(Char::isDigit))
    }

    @Test
    fun ambiguousOrInvalidDifferencesAreOmitted() {
        val cases = listOf(
            "还差3元，还差5元", "还差3元–5元", "还差¥3.333元", "还差0元",
            "还差2份，满15元起送", "还差¥3万元起送", "还差¥3/份",
        )
        for (text in cases) {
            guard.reset()
            guard.record(step("store"))
            val decision = requireNotNull(guard.record(step("cart", text, "起送价")))
            assertNull(decision.shortfallYuan, text)
        }
    }

    @Test
    fun reachingCheckoutResetsTheBlockerCounter() {
        assertNull(guard.record(step("store")))
        assertNull(guard.record(step("cart", "确认订单", "去凑单", "还差¥5元起送")))
        assertNull(guard.record(step("new-store", "去凑单")))
        assertEquals(Reason.MINIMUM_ORDER, guard.record(step("new-cart", "起送价 ¥5"))?.reason)
    }

    @Test
    fun callerCanSupplyVerifiedCheckoutStateAndGoCheckoutRemainsPrecheckout() {
        guard.record(step("store"))
        assertNull(guard.record(step("cart", "去凑单"), isCheckoutPage = true))
        assertNull(guard.record(step("store2", "去结算")))
        assertEquals(
            Reason.MINIMUM_ORDER,
            guard.record(step("cart2", "确认订单", "去凑单"), isCheckoutPage = false)?.reason,
        )
    }

    @Test
    fun sameFingerprintPausesOnTheThirdStepEvenWithDifferentActions() {
        assertNull(guard.record(Step("A", listOf("菜单"), "点击菜品")))
        assertNull(guard.record(Step(" A ", listOf("菜单"), "下滑")))
        val decision = requireNotNull(guard.record(Step("A\t", listOf("菜单"), "上滑")))

        assertEquals(Reason.UNCHANGED_SURFACE, decision.reason)
        assertEquals("加购或规格页面几次操作后仍没有变化。您想怎么继续？", decision.question)
        assertNull(decision.shortfallYuan)
        assertEquals(listOf("我来手动点一下", "换个商品或店家", "结束任务"), decision.options)
    }

    @Test
    fun navigationBreaksTheUnchangedSurfaceStreak() {
        for (fingerprint in listOf("A", "A", "B", "A", "A")) {
            assertNull(guard.record(step(fingerprint)))
        }
        assertEquals(Reason.UNCHANGED_SURFACE, guard.record(step("A"))?.reason)
        assertNull(guard.record(step("C")))
    }

    @Test
    fun otherwiseDistinctPagesAndEmptyFingerprintsDoNotCountAsStall() {
        for (fingerprint in listOf("page1", "", " ", "\t", "page2", "page3", "page4", "page5")) {
            assertNull(guard.record(step(fingerprint)))
        }
    }

    @Test
    fun detectsSixStepAlternationAndEvictsItWithTheWindow() {
        for (fingerprint in listOf("A", "B", " A ", "B", "A")) {
            assertNull(guard.record(step(fingerprint)))
        }
        assertEquals(Reason.OSCILLATION, guard.record(step(" B "))?.reason)
        assertNull(guard.record(step("C")))
        assertEquals(listOf("B", "A", "B", "A", "B", "C"), guard.recentSteps().map(Step::surfaceFingerprint))
    }

    @Test
    fun navigationBreaksTheAlternationStreak() {
        for (fingerprint in listOf("A", "B", "A", "B", "C", "A", "B", "A", "B", "A")) {
            assertNull(guard.record(step(fingerprint)))
        }
        assertEquals(Reason.OSCILLATION, guard.record(step("B"))?.reason)
    }

    @Test
    fun alternatingWithAnEmptyFingerprintDoesNotPause() {
        for (fingerprint in listOf("", "A", " ", "A", "\t", "A")) {
            assertNull(guard.record(step(fingerprint)))
        }
    }

    @Test
    fun nonAlternatingReturnsToAPageDoNotPause() {
        for (fingerprint in listOf("A", "B", "A", "C", "A", "D")) {
            assertNull(guard.record(step(fingerprint)))
        }
    }

    @Test
    fun windowSnapshotsPreserveTextsAndActionsIndependentlyOfTheCaller() {
        val texts = mutableListOf("initial label")
        guard.record(Step("A", texts, "open cart"))
        val history = guard.recentSteps()
        texts.clear()
        guard.record(step("B"))

        assertEquals(listOf(Step("A", listOf("initial label"), "open cart")), history)
        assertThrows(UnsupportedOperationException::class.java) { (history as MutableList).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (history.single().pageTexts as MutableList).clear() }
    }

    @Test
    fun resetClearsStaleFingerprintsAndBlockerStepCount() {
        guard.record(step("cart", "去凑单"))
        guard.reset()
        assertTrue(guard.recentSteps().isEmpty())
        assertNull(guard.record(step("cart", "去凑单")))
    }

    private fun step(fingerprint: String, vararg texts: String): Step = Step(fingerprint, texts.toList(), "继续")
}
