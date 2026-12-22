package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.MarsWorkbenchLayout

class MarsTopBarAndDrawerLayoutTest {
    @Test
    fun longTitlesHaveTheirOwnTouchRegionInNarrowAndWideWindows() {
        for (window in listOf(320, 480, 840)) {
            for (elderCare in listOf(false, true)) {
                val edge = 4
                val button = MarsWorkbenchLayout.touchHeightDp(elderCare)
                val margin = MarsWorkbenchLayout.statusCapsuleMargin(button, MarsWorkbenchLayout.TOP_BAR_GAP_DP)
                val leftButtonEnd = edge + button
                val capsuleStart = edge + margin
                val capsuleEnd = window - edge - margin
                val rightButtonStart = window - edge - button
                assertTrue(capsuleStart > leftButtonEnd)
                assertTrue(capsuleEnd < rightButtonStart)
                assertTrue(capsuleEnd - capsuleStart >= button)
            }
        }
    }

    @Test
    fun drawerTouchTargetsAndCareTextMeetMinimums() {
        assertTrue(MarsWorkbenchLayout.touchHeightDp(elderCare = false) >= 48)
        assertTrue(MarsWorkbenchLayout.touchHeightDp(elderCare = true) >= 52)
        for (baseSize in listOf(MarsType.CAPTION_SP, MarsType.BADGE_SP)) {
            val standard = MarsWorkbenchLayout.textSizeSp(baseSize, elderCare = false)
            val care = MarsWorkbenchLayout.textSizeSp(baseSize, elderCare = true)
            assertTrue(care > standard && care >= 16f)
        }
    }

    @Test
    fun keyForegroundsMeetContrastOnDarkWarmAndLightSurfaces() {
        val palettes = mapOf(
            "dark" to MarsThemeTokens.EYE_CARE_DARK,
            "warm" to MarsThemeTokens.EYE_CARE_DARK_WARM,
            "light" to MarsThemeTokens.EYE_CARE_LIGHT,
        )
        for ((name, palette) in palettes) {
            fun checkContrast(control: String, ink: Int, fill: Int, minimum: Double = 4.5) {
                val ratio = MarsColorMath.contrastRatio(ink, fill)
                assertTrue(ratio >= minimum, "$name $control: $ratio")
            }
            with(palette) {
                val selected = badgeContainer(MarsSemantic.ACCENT)
                checkContrast("top bar buttons", textPrimary, bgCanvas)
                checkContrast("status title", textPrimary, bgSurfaceAlt)
                for (semantic in MarsSemantic.entries) {
                    checkContrast("status dot $semantic", MarsWorkbenchLayout.statusDotInk(this, semantic), bgSurfaceAlt)
                }
                checkContrast("drawer search text", textPrimary, surfaceInput)
                checkContrast("drawer search hint", textHint, surfaceInput, minimum = 2.75)
                checkContrast("drawer search button", inkPrimary, bgSurface)
                checkContrast("drawer clear and unselected session title", textPrimary, bgSurface)
                checkContrast("drawer supporting text", textSecondary, bgSurface)
                checkContrast("drawer group and unselected filter", textSecondary, surfaceContainer)
                checkContrast("drawer new session and selected filter", textPrimary, primaryActionFill)
                checkContrast("drawer selected session title", textPrimary, selected)
                checkContrast("drawer selected session summary", textSecondary, selected)
                checkContrast("drawer search results", textPrimary, badgeContainer(MarsSemantic.NEUTRAL))
                checkContrast("drawer settings", inkPrimary, selected)
                checkContrast("drawer archive", textPrimary, surfaceContainer)
            }
        }
    }
}
