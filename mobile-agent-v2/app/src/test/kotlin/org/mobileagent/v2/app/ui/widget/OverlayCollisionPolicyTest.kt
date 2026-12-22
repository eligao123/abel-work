package org.mobileagent.v2.app.ui.widget

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OverlayCollisionPolicyTest {
    @Test fun tapNearOverlayMovesItAndClearTargetKeepsIt() {
        val overlay = OverlayCollisionPolicy.Rect(0f, 0f, 100f, 100f)
        assertEquals(OverlayCollisionPolicy.Action.MOVE_TO_OPPOSITE_CORNER,
            OverlayCollisionPolicy.decide(OverlayCollisionPolicy.Rect(108f, 20f, 120f, 40f), overlay, 16f))
        assertEquals(OverlayCollisionPolicy.Action.KEEP,
            OverlayCollisionPolicy.decide(OverlayCollisionPolicy.Rect(200f, 20f, 220f, 40f), overlay, 16f))
    }

    @Test fun aLongGestureCrossingTheOverlayRequiresPassThrough() {
        assertTrue(OverlayCollisionPolicy.pathRequiresHide(120f, 50f, 320f, 50f,
            OverlayCollisionPolicy.Rect(180f, 20f, 240f, 80f), 16f))
        assertEquals(OverlayCollisionPolicy.Action.HIDE_DURING_GESTURE,
            OverlayCollisionPolicy.decide(OverlayCollisionPolicy.Rect(190f, 40f, 200f, 50f),
                OverlayCollisionPolicy.Rect(180f, 20f, 240f, 80f), 16f, longPath = true))
    }
}
