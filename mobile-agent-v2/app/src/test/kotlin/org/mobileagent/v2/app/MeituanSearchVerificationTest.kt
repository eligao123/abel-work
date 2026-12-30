package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx

class MeituanSearchVerificationTest {
    private val pkg = "com.sankuai.meituan"
    private val resultActivity = "com.sankuai.meituan.search.result.SearchResultActivity"
    private val searchBar = PrunedNode("search", "咖啡", bounds = RectPx(60, 80, 650, 150), clickable = true)
    private val surface = ObservedSurface(
        "result", 1, ExecutionMode.MODE_1_ACCESSIBILITY, pkg,
        viewportWidthPx = 720, viewportHeightPx = 1600, isSecureFlagSuspected = false,
        nodes = listOf(searchBar), surfaceFingerprint = "result",
    )

    @Test
    fun `only explicit search goals are eligible`() {
        assertNotNull(MeituanSearchVerification.forGoal("帮我在美团外卖搜索「咖啡」，只看搜索结果。"))
        assertNotNull(MeituanSearchVerification.forGoal("美团搜索咖啡"))
        assertNull(MeituanSearchVerification.forGoal("在淘宝搜索咖啡"))
        assertNull(MeituanSearchVerification.forGoal("打开美团"))
        assertNull(MeituanSearchVerification.forGoal("在美团搜索咖啡并提交订单"))
        assertNull(MeituanSearchVerification.forGoal("在美团搜索咖啡，然后下单"))
    }

    @Test
    fun `actual typing and exact search bar query are both required`() {
        val verification = requireNotNull(MeituanSearchVerification.forGoal("在美团搜索咖啡"))
        assertFalse(verification.verify(surface, resultActivity))
        verification.noteInput("app.other", "咖啡")
        assertFalse(verification.verify(surface, resultActivity))
        verification.noteInput(pkg, "咖啡")
        assertTrue(verification.verify(surface, resultActivity))
        assertFalse(verification.verify(surface.copy(nodes = listOf(searchBar.copy(text = "咖啡冰美式"))), resultActivity))
        assertFalse(verification.verify(surface.copy(nodes = listOf(
            searchBar.copy(bounds = RectPx(60, 410, 650, 480)),
        )), resultActivity))
        verification.noteInput(pkg, "咖啡冰美式")
        assertFalse(verification.verify(surface, resultActivity))
    }

    @Test
    fun `wrong window and unsafe captures do not confirm completion`() {
        val verification = requireNotNull(MeituanSearchVerification.forGoal("在美团搜索咖啡"))
        verification.noteInput(pkg, "咖啡")
        assertFalse(verification.verify(surface, "com.meituan.sankuai.map.unity.lib.modules.unitymap.UnityMapActivity"))
        assertFalse(verification.verify(surface, null))
        assertFalse(verification.verify(surface.copy(packageName = "app.other"), resultActivity))
        assertFalse(verification.verify(surface.copy(isSecureFlagSuspected = true), resultActivity))
        assertFalse(verification.verify(surface.copy(hiddenNodeBlockDetail = "hidden"), resultActivity))
        assertFalse(verification.verify(surface.copy(coverageIncomplete = true), resultActivity))
    }
}
