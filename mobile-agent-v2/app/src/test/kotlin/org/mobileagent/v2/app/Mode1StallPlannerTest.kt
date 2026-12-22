package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage

class Mode1StallPlannerTest {
    @Test
    fun `sort and filter controls establish ordering context`() {
        val surface = ObservedSurface(
            captureId = "results",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.example.shop",
            viewportWidthPx = 200,
            viewportHeightPx = 400,
            isSecureFlagSuspected = false,
            nodes = listOf(
                PrunedNode("sort", "价格排序", bounds = RectPx(0, 20, 90, 64), clickable = true),
                PrunedNode("filter", "筛选条件", bounds = RectPx(100, 20, 190, 64), clickable = true),
                PrunedNode("result", "商品列表", bounds = RectPx(0, 70, 200, 360)),
            ),
            surfaceFingerprint = "results",
        )

        assertNotNull(OrderingSurfaceState.from(surface))
    }

    @Test
    fun `ordering context turns repeated SKU page actions into a clear clarification`() {
        val planner = Mode1StallPlanner()
        val surface = ObservedSurface(
            captureId = "sku-page",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.example.shop",
            viewportWidthPx = 200,
            viewportHeightPx = 400,
            isSecureFlagSuspected = false,
            nodes = listOf(
                PrunedNode("sku", "选择规格 必选", bounds = RectPx(0, 40, 180, 240)),
                PrunedNode(
                    "cart",
                    "加入购物车",
                    bounds = RectPx(20, 340, 180, 390),
                    clickable = true,
                ),
                PrunedNode("confirm", "确定", bounds = RectPx(100, 260, 180, 300)),
            ),
            surfaceFingerprint = "sku-page",
        )
        var backendCalls = 0
        val backend = object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                backendCalls++
                return BrainResponse(
                    ActionProposal("fixture", "task", surface.captureId, deadlineNanos, ActionKind.TAP),
                    TokenUsage(1, 1),
                )
            }
        }

        planner.invoke(backend, surface, "选择商品", 10)
        planner.noteExecuted("滑动")
        planner.invoke(backend, surface, "选择商品", 10)
        planner.noteExecuted("滑动")
        val response = planner.invoke(backend, surface, "选择商品", 10)

        val clarification = CloudSlowBrainProtocol.extractClarification(response)
        assertNotNull(clarification)
        assertTrue(clarification!!.question.contains("规格页"))
        assertTrue(clarification.options.isNotEmpty())
        assertEquals(2, backendCalls)
        assertTrue(planner.consumeStallClarification())
    }
}
