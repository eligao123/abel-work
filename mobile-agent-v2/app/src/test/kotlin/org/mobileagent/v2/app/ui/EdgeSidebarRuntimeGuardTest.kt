package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.edge.*

class EdgeSidebarRuntimeGuardTest {
    @Test fun activityAttentionExpandsAndResumeCollapses() {
        val machine = EdgePanelStateMachine()
        machine.onActivity(EdgeActivity.ATTENTION, nowMs = 1)
        assertEquals(EdgeVisual.EXPANDED, machine.render().visual)
        machine.onActivity(EdgeActivity.RUNNING, nowMs = 2)
        assertNotEquals(EdgeVisual.EXPANDED, machine.render().visual)
        val tracker = EdgeGestureTracker(1f) { EdgeSide.RIGHT }
        tracker.down(0f, 0f, 10L)
        assertEquals(EdgeGestureSignal.EmergencyStop, tracker.longPressCheck(500L))
    }

    @Test fun orderStepAndHandoffDetailsReachDockedAndExpandedRender() {
        val machine = EdgePanelStateMachine(
            config = EdgePanelConfig(
                orderStepBadge = "S5 · 3/10",
                orderAttentionDetail = "S8 approval required",
            ),
        )
        val docked = machine.render()
        assertEquals("S5 · 3/10", docked.orderStepBadge)
        assertEquals("S8 approval required", docked.orderAttentionDetail)
        machine.updateOrderStatus("S8 · 6/10", "HANDOFF_TO_USER · complete payment in the app")
        val attention = machine.render()
        assertEquals("S8 · 6/10", attention.orderStepBadge)
        assertTrue(attention.orderAttentionDetail!!.contains("HANDOFF_TO_USER"))
    }

    @Test fun collisionAndTouchabilityRestorationCoverAllThrowingPaths() {
        val handle = EdgeRect(0, 100, 20, 180)
        assertFalse(EdgeGestureSafety.shouldFlip(EdgeRect(40, 100, 80, 140), handle, 5))
        assertTrue(EdgeGestureSafety.shouldFlip(EdgeRect(20, 130, 30, 150), handle, 5))
        for (throws in listOf(false, true)) {
            var touchable = true
            if (throws) assertThrows(IllegalStateException::class.java) {
                EdgeGestureSafety.dispatchWithTouchableRestore({ touchable = it }) { error("dispatch failed") }
            } else assertEquals("done", EdgeGestureSafety.dispatchWithTouchableRestore({ touchable = it }) { "done" })
            assertTrue(touchable)
        }
        assertEquals(EdgeRect(0, 0, 24, 72), EdgeGestureSafety.exclusionBounds(24, 72))
    }
}
