package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx

class UiStateDiffTrackerViewportTest {

    private fun surface(
        captureId: String,
        widthPx: Int,
        heightPx: Int,
        withSearch: Boolean = false,
    ): ObservedSurface {
        val nodes = buildList {
            if (withSearch) {
                add(
                    PrunedNode(
                        nodeId = "search",
                        text = "搜索",
                        bounds = RectPx(100, 40, widthPx - 100, 160),
                        clickable = true,
                        editable = true,
                    ),
                )
            }
            if (heightPx > 0) {
                val top = (heightPx / 3).coerceAtLeast(200)
                add(PrunedNode(nodeId = "card", text = "商品 ¥12", bounds = RectPx(100, top, widthPx - 100, top + 200)))
            }
        }
        return ObservedSurface(
            captureId = captureId,
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.example.shop",
            viewportWidthPx = widthPx,
            viewportHeightPx = heightPx,
            isSecureFlagSuspected = false,
            nodes = nodes,
            surfaceFingerprint = captureId,
        )
    }

    @Test
    fun `unobserved tracker uses neutral positive baseline instead of s24 height`() {
        val tracker = UiStateDiffTracker()
        assertFalse(tracker.hasObservedViewportHeight())
        assertEquals(UiStateDiffTracker.DEFAULT_VIEWPORT_HEIGHT_PX, tracker.effectiveViewportHeightPx())
        assertTrue(tracker.effectiveViewportHeightPx() > 0)
        assertNotEquals(2340, tracker.effectiveViewportHeightPx())
    }

    @Test
    fun `first frame updates effective viewport to 720p height`() {
        val tracker = UiStateDiffTracker()
        tracker.onBeforeSlowBrain(surface("720p", 720, 1280, withSearch = true))
        assertTrue(tracker.hasObservedViewportHeight())
        assertEquals(1280, tracker.effectiveViewportHeightPx())
    }

    @Test
    fun `dynamic switch to 2400px 1080p viewport updates without stale baseline`() {
        val tracker = UiStateDiffTracker()
        tracker.onBeforeSlowBrain(surface("720p-first", 720, 1280))
        tracker.onBeforeSlowBrain(surface("1080p", 1080, 2400, withSearch = true))
        assertTrue(tracker.hasObservedViewportHeight())
        assertEquals(2400, tracker.effectiveViewportHeightPx())
    }

    @Test
    fun `foldable wide viewport switches repeatedly without residual 2340px contamination`() {
        val tracker = UiStateDiffTracker()
        tracker.onBeforeSlowBrain(surface("foldable-1", 1768, 2208, withSearch = true))
        assertEquals(2208, tracker.effectiveViewportHeightPx())

        tracker.onBeforeSlowBrain(surface("foldable-rotated", 2208, 1768))
        assertEquals(1768, tracker.effectiveViewportHeightPx())

        tracker.onBeforeSlowBrain(surface("phone", 1080, 2400))
        assertEquals(2400, tracker.effectiveViewportHeightPx())

        tracker.onBeforeSlowBrain(surface("compact", 720, 1280))
        assertEquals(1280, tracker.effectiveViewportHeightPx())
        assertNotEquals(2340, tracker.effectiveViewportHeightPx())
    }

    @Test
    fun `zero height frame keeps safe positive baseline and never throws`() {
        val tracker = UiStateDiffTracker()
        tracker.onBeforeSlowBrain(surface("zero-height", 1080, 0))
        assertFalse(tracker.hasObservedViewportHeight())
        assertEquals(UiStateDiffTracker.DEFAULT_VIEWPORT_HEIGHT_PX, tracker.effectiveViewportHeightPx())
        assertTrue(tracker.effectiveViewportHeightPx() > 0)
    }

    @Test
    fun `independent trackers keep their own observed viewport heights`() {
        val phone = UiStateDiffTracker()
        val tablet = UiStateDiffTracker()
        phone.onBeforeSlowBrain(surface("phone-only", 1080, 2400))
        tablet.onBeforeSlowBrain(surface("tablet-only", 1600, 2560))
        assertEquals(2400, phone.effectiveViewportHeightPx())
        assertEquals(2560, tablet.effectiveViewportHeightPx())
    }
}
