package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.widget.TimelinePreviewScrollPolicy

class TimelinePreviewScrollPolicyTest {
    @Test
    fun previewScrollWaitsForMeasuredViewportAndContent() {
        assertFalse(TimelinePreviewScrollPolicy.isLayoutReady(0, 1200))
        assertFalse(TimelinePreviewScrollPolicy.isLayoutReady(800, 0))
        assertTrue(TimelinePreviewScrollPolicy.isLayoutReady(800, 1200))
    }

    @Test
    fun previewScrollTargetIsClampedToAvailableRangeWithoutNegativeOffsets() {
        assertEquals(600, TimelinePreviewScrollPolicy.resolveScrollY(600, 800, 3200))
        assertEquals(2400, TimelinePreviewScrollPolicy.resolveScrollY(5000, 800, 3200))
        assertEquals(0, TimelinePreviewScrollPolicy.resolveScrollY(600, 800, 600))
        assertEquals(0, TimelinePreviewScrollPolicy.resolveScrollY(-20, 800, 3200))
        assertEquals(0, TimelinePreviewScrollPolicy.maxScrollY(800, 600))
        assertEquals(600, TimelinePreviewScrollPolicy.normalizeTargetY(600))
        assertEquals(0, TimelinePreviewScrollPolicy.normalizeTargetY(-20))
    }
}
