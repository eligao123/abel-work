package org.mobileagent.v2.app.ui.widget

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HorizonFeedbackSpecTest {
    @Test fun pcmHasBoundedWindowAndNoDcAtEdges() {
        for (cue in HorizonFeedbackSpec.HorizonCue.entries) {
            val samples = HorizonFeedbackSpec.synthesizePcm16(cue)
            assertTrue(samples.all { it.toInt() in Short.MIN_VALUE..Short.MAX_VALUE })
            if (samples.isNotEmpty()) {
                assertEquals(0, samples.first().toInt())
                assertEquals(0, samples.last().toInt())
                assertTrue(samples.size <= 24_000 * 160 / 1_000)
            }
        }
    }

    @Test fun silentCuesAndReducedMotionRulesAreExplicit() {
        assertEquals(0, HorizonFeedbackSpec.synthesizePcm16(HorizonFeedbackSpec.HorizonCue.IME_SINK).size)
        assertEquals(0, HorizonFeedbackSpec.synthesizePcm16(HorizonFeedbackSpec.HorizonCue.RIPPLE_TOUCH).size)
        assertFalse(HorizonFeedbackSpec.policy(HorizonFeedbackSpec.HorizonCue.PLUS_OPEN, reducedMotion = true).haptic)
        assertTrue(HorizonFeedbackSpec.policy(HorizonFeedbackSpec.HorizonCue.EMERGENCY_STOP, elderCare = true).haptic)
    }
}
