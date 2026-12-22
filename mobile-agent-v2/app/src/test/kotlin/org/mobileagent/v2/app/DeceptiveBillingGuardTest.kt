package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.WindowSecurityState

class DeceptiveBillingGuardTest {
    @Test
    fun blocksDeceptiveActionsInBothModesWithoutDriftRetry() {
        val scenarios = listOf(
            Triple("0元开通月卡", "次月起19元/月", DeceptiveBillingGuard.Risk.RENEWAL),
            Triple("继续", "默认勾选延保保险", DeceptiveBillingGuard.Risk.ADD_ON),
            Triple("先用后付签约", "", DeceptiveBillingGuard.Risk.PAY_LATER),
            Triple("领取红包", "请下载未知来源APK", DeceptiveBillingGuard.Risk.APK),
        )
        for (strict in listOf(false, true)) {
            for ((action, label, expected) in scenarios) {
                val surface = surface(node("action", action, 100, true), node("notice", label, 145))
                val risk = DeceptiveBillingGuard.evaluate(surface, proposal(), strict)
                assertEquals(expected, risk, action)
                val result = DeceptiveBillingGuard.blockedResult(checkNotNull(risk))
                assertFalse(result.executed)
                assertTrue(isSecurityBlockReason(result.detail))
                assertFalse(Mode1TransientDriftRetry(650).awaitRetry(
                    TaskRunResult("test", false, result.detail), targetDrift = true, remainingSteps = 2,
                    canContinue = { error("billing block cannot retry") }, onRetry = { error("billing block cannot retry") },
                ))
            }
        }
    }

    @Test
    fun checkoutStaysL2EvenWithNearbyOptionalChargesAndAllowsSafeUntick() {
        val gate2 = Gate2ActionVerifier(object : Clock { override fun monotonicNanos() = 0L })
        val renewal = node("renew", "默认勾选自动续费", 145).copy(checkable = true, checked = true)
        for (label in listOf("提交订单", "立即付款", "确认支付", "去结算")) {
            val surface = surface(node("action", label, 100, true), renewal)
            for (strict in listOf(false, true)) {
                assertNull(DeceptiveBillingGuard.evaluate(surface, proposal(), strict), label)
                assertNull(DeceptiveBillingGuard.evaluate(surface, proposal().copy(nodeId = "renew"), strict))
                assertEquals(
                    DeceptiveBillingGuard.Risk.RENEWAL,
                    DeceptiveBillingGuard.evaluate(surface, proposal().copy(nodeId = "renew"), strict, liveChecked = false),
                )
            }
            assertNull(HumanHandoffBlockerDetector.detect(surface))
            // The navigation-only checkout label follows the verifier's existing risk level.
            if (label != "去结算") assertEquals(RiskLevel.L2_HIGH, gate2.verify(surface, proposal()).effectiveRiskLevel, label)
        }
    }

    @Test
    fun allVisibleBillingSignalsSurviveDepthAndCountPruningAndDehydration() {
        val terms = listOf("自动续费", "次月起", "元/月", "先用后付", "免密", "搭售", "延保", "默认勾选", "已同意")
        val bounds = AccessibilityTreePruner.RawBounds(10, 10, 120, 60)
        val children = terms.map { AccessibilityTreePruner.Node(text = "说明".repeat(300) + it, bounds = bounds) } +
            listOf(
                AccessibilityTreePruner.Node(bounds = bounds, checkable = true),
                AccessibilityTreePruner.Node(bounds = bounds, checked = true),
                AccessibilityTreePruner.Node(bounds = bounds, text = "普通内容"),
            )
        val tree = AccessibilityTreePruner(maxDepth = 0, maxNodes = 1).prune(
            AccessibilityTreePruner.Node(bounds = bounds, children = children), 300, 500,
        )
        val data = DehydrationFirewall().dehydrate(surface(*tree.nodes.toTypedArray()))
        assertTrue(terms.all(data.payload::contains))
        assertTrue("checked=true" in data.payload)
        assertTrue("checked=false" in data.payload)
        assertFalse("普通内容" in data.payload)
    }

    private fun proposal() = ActionProposal(
        "action-id", "test", "capture", 1_000_000L, ActionKind.TAP, "action", expectedSurfaceFingerprint = "fingerprint",
    )

    private fun node(id: String, text: String, top: Int, clickable: Boolean = false) =
        PrunedNode(id, text, bounds = RectPx(10, top, 120, top + 36), clickable = clickable)

    private fun surface(vararg nodes: PrunedNode) = ObservedSurface(
        "capture", 0L, ExecutionMode.MODE_1_ACCESSIBILITY, "test.fixture", viewportWidthPx = 300,
        viewportHeightPx = 500, isSecureFlagSuspected = false, nodes = nodes.toList(),
        surfaceFingerprint = "fingerprint", windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
    )
}
