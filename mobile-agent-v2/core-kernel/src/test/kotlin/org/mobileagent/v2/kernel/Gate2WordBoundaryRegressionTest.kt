package org.mobileagent.v2.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.RiskLevel

class Gate2WordBoundaryRegressionTest {
    @Test
    fun `ascii high risk words require boundaries while chinese stays substring matched`() {
        val verifier = Gate2ActionVerifier(FixedClock(100))
        listOf("display", "poster", "compass", "send", "delete", "立即发送", "永久删除", "加入购物车",
            "去结算", "支付方式", "转账记录", "充值中心", "拨号", "发送消息").forEach { text ->
            val result = verifier.verify(surface(text), proposal())
            assertTrue(result.accepted)
            assertEquals(RiskLevel.L1_LOW, result.effectiveRiskLevel, text)
        }
        listOf(ActionKind.PAY, ActionKind.SEND, ActionKind.DELETE).forEach { kind ->
            val result = verifier.verify(surface("ordinary"), proposal(kind = kind))
            assertEquals(if (kind == ActionKind.PAY) RiskLevel.L2_HIGH else RiskLevel.L1_LOW, result.effectiveRiskLevel, kind.name)
        }
        listOf("pay", "Click PAY!", "确认支付", "立即付款", "转账", "确认转账", "充值", "确认扣款",
            "开通免密支付", "自动扣款签约", "确认自动续费", "立即续订", "提交订单",
            "支付 ¥19.90", "¥9.90/月 订阅", "确认 并 支付", "Pay now", "Confirm transfer", "转\u200B账").forEach { text ->
            val result = verifier.verify(surface(text), proposal())
            assertEquals(RiskLevel.L2_HIGH, result.effectiveRiskLevel, text)
        }
    }

    @Test
    fun `generic confirmation on a financial screen requires l2`() {
        val verifier = Gate2ActionVerifier(FixedClock(100))
        val screen = surface("确认").copy(
            localRiskNodes = listOf(PrunedNode("amount", text = "转账金额", bounds = RectPx(50, 0, 100, 30))),
        )
        assertEquals(RiskLevel.L2_HIGH, verifier.verify(screen, proposal()).effectiveRiskLevel)
        assertEquals(RiskLevel.L1_LOW, verifier.verify(surface("确认"), proposal()).effectiveRiskLevel)
    }

    @Test
    fun `node-only tap is verified at the node center`() {
        val verifier = Gate2ActionVerifier(FixedClock(100))
        val ordinary = surface("ordinary")
        val hiddenTarget = PrunedNode("overlap", text = "pay", bounds = RectPx(25, 25, 27, 28), clickable = true)
        val overlapping = ordinary.copy(nodes = ordinary.nodes + hiddenTarget)
        val tap = proposal().copy(xPx = null, yPx = null)
        val result = verifier.verify(ordinary, tap)
        assertTrue(result.accepted)
        assertEquals(RiskLevel.L1_LOW, result.effectiveRiskLevel)
        assertEquals(RiskLevel.L2_HIGH, verifier.verify(overlapping, tap).effectiveRiskLevel)
        assertEquals(RiskLevel.L1_LOW, verifier.verify(overlapping, proposal()).effectiveRiskLevel)
    }

    @Test
    fun `swipe endpoint must remain inside the verified target node`() {
        val verifier = Gate2ActionVerifier(FixedClock(100))
        val valid = ActionProposal(
            "action", "session", "capture", 200, ActionKind.SWIPE,
            nodeId = "target", xPx = 2, yPx = 2,
            metadata = mapOf("endXPx" to "40", "endYPx" to "40"),
            expectedSurfaceFingerprint = "fp",
        )
        val invalid = valid.copy(metadata = mapOf("endXPx" to "90", "endYPx" to "90"))
        assertTrue(verifier.verify(surface("ordinary"), valid).accepted)
        assertFalse(verifier.verify(surface("ordinary"), invalid).accepted)
        // Node-less global swipe is permitted strictly within viewport with non-zero displacement,
        // while missing start/end, zero displacement, or out-of-viewport endpoints remain rejected.
        assertTrue(verifier.verify(surface("ordinary"), valid.copy(nodeId = null)).accepted)
        assertFalse(verifier.verify(surface("ordinary"), valid.copy(nodeId = null, xPx = null, yPx = null)).accepted)
        assertFalse(verifier.verify(surface("ordinary"), valid.copy(nodeId = null, metadata = mapOf("endXPx" to "2", "endYPx" to "2"))).accepted)
        assertFalse(verifier.verify(surface("ordinary"), valid.copy(nodeId = null, metadata = mapOf("endXPx" to "120", "endYPx" to "40"))).accepted)
        assertFalse(verifier.verify(surface("ordinary"), valid.copy(metadata = emptyMap())).accepted)
        val ordinary = surface("ordinary")
        val overlap = PrunedNode("overlap", text = "pay", bounds = RectPx(40, 40, 42, 42))
        assertEquals(RiskLevel.L2_HIGH, verifier.verify(ordinary.copy(nodes = ordinary.nodes + overlap), valid).effectiveRiskLevel)
        assertEquals(RiskLevel.L2_HIGH, verifier.verify(ordinary.copy(nodes = ordinary.nodes + overlap), valid.copy(nodeId = null)).effectiveRiskLevel)
    }

    @Test
    fun `pruned local risk nodes escalate parent taps and incomplete coverage rejects gestures`() {
        val verifier = Gate2ActionVerifier(FixedClock(100))
        val parentOnly = surface("Container").copy(
            treeTruncated = true,
            localRiskNodes = listOf(
                PrunedNode("pruned#200", text = "确认支付", bounds = RectPx(20, 20, 40, 40), clickable = true),
            ),
        )
        val centerTap = proposal().copy(xPx = null, yPx = null)
        val centerResult = verifier.verify(parentOnly, centerTap)
        assertTrue(centerResult.accepted)
        assertEquals(RiskLevel.L2_HIGH, centerResult.effectiveRiskLevel)

        val coordTap = proposal().copy(xPx = 25, yPx = 25)
        val coordResult = verifier.verify(parentOnly, coordTap)
        assertTrue(coordResult.accepted)
        assertEquals(RiskLevel.L2_HIGH, coordResult.effectiveRiskLevel)

        val incomplete = parentOnly.copy(coverageIncomplete = true)
        assertFalse(verifier.verify(incomplete, coordTap).accepted)
    }

    @Test
    fun `type text accepts iso dates and versions while still rejecting phone numbers`() {
        val verifier = Gate2ActionVerifier(FixedClock(100))
        val editableSurface = ObservedSurface(
            captureId = "capture",
            monotonicNanos = 90,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "pkg",
            viewportWidthPx = 100,
            viewportHeightPx = 100,
            isSecureFlagSuspected = false,
            nodes = listOf(PrunedNode("edit", text = "Search", bounds = RectPx(0, 0, 50, 50), editable = true)),
            surfaceFingerprint = "fp",
        )
        fun typeProposal(value: String) = ActionProposal(
            "action", "session", "capture", 200, ActionKind.TYPE_TEXT,
            nodeId = "edit", text = value, expectedSurfaceFingerprint = "fp",
        )
        assertTrue(verifier.verify(editableSurface, typeProposal("2026-11-27")).accepted)
        assertTrue(verifier.verify(editableSurface, typeProposal("version 1.2.3.4")).accepted)
        assertFalse(verifier.verify(editableSurface, typeProposal("13800138000")).accepted)
    }

    @Test
    fun paymentPinKeypadRequiresL2() {
        val verifier = Gate2ActionVerifier(FixedClock(100))
        val pinPrompt = PrunedNode("prompt", text = "请输入支付密码", bounds = RectPx(50, 0, 100, 30))
        val keypad = surface("１").copy(localRiskNodes = listOf(pinPrompt))
        assertEquals(RiskLevel.L2_HIGH, verifier.verify(keypad, proposal()).effectiveRiskLevel)
        assertEquals(RiskLevel.L1_LOW, verifier.verify(surface("１"), proposal()).effectiveRiskLevel)
    }

    private class FixedClock(private val now: Long) : Clock { override fun monotonicNanos() = now }
    private fun surface(text: String) = ObservedSurface("capture", 90, ExecutionMode.MODE_1_ACCESSIBILITY, "pkg", viewportWidthPx = 100, viewportHeightPx = 100, isSecureFlagSuspected = false, nodes = listOf(PrunedNode("target", text = text, bounds = RectPx(0, 0, 50, 50), clickable = true)), surfaceFingerprint = "fp")
    private fun proposal(kind: ActionKind = ActionKind.TAP) = ActionProposal("action", "session", "capture", 200, kind, nodeId = "target", xPx = 1, yPx = 1, expectedSurfaceFingerprint = "fp")
}
