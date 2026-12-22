package org.mobileagent.v2.app

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Mode1WindowEventThrottleTest {
    @Test
    fun coalescesRapidDuplicateWindowEventsButKeepsNewWindowChanges() {
        val throttle = Mode1WindowEventThrottle(duplicateWindowMs = 80L)

        assertTrue(throttle.shouldProcess(AccessibilityEvent.TYPE_WINDOWS_CHANGED, "shop", 100L))
        assertFalse(throttle.shouldProcess(AccessibilityEvent.TYPE_WINDOWS_CHANGED, "shop", 120L))
        assertTrue(throttle.shouldProcess(AccessibilityEvent.TYPE_WINDOWS_CHANGED, "settings", 125L))
        assertTrue(throttle.shouldProcess(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "settings", 130L))
        assertTrue(throttle.shouldProcess(AccessibilityEvent.TYPE_WINDOWS_CHANGED, "shop", 220L))
    }

    @Test
    fun onlyApplicationWindowsCanUpdateForegroundAndTransientMissingSourceNeedsAnAppMatch() {
        assertTrue(Mode1AccessibilityEventPolicy.isApplicationWindow(AccessibilityWindowInfo.TYPE_APPLICATION, false))
        assertFalse(Mode1AccessibilityEventPolicy.isApplicationWindow(AccessibilityWindowInfo.TYPE_INPUT_METHOD, true))
        assertFalse(Mode1AccessibilityEventPolicy.isApplicationWindow(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, true))
        assertTrue(Mode1AccessibilityEventPolicy.isApplicationWindow(null, true))
        assertFalse(Mode1AccessibilityEventPolicy.isApplicationWindow(null, false))
    }

    @Test
    fun scrollingIsNotDirectTouchEvidence() {
        assertTrue(Mode1AccessibilityEventPolicy.shouldRouteViewTouch(AccessibilityEvent.TYPE_VIEW_CLICKED))
        assertTrue(Mode1AccessibilityEventPolicy.shouldRouteViewTouch(AccessibilityEvent.TYPE_VIEW_LONG_CLICKED))
        assertFalse(Mode1AccessibilityEventPolicy.shouldRouteViewTouch(AccessibilityEvent.TYPE_VIEW_SCROLLED))
    }
}
