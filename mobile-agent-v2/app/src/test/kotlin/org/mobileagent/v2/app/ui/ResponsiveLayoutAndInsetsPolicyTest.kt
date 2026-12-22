package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ResponsiveLayoutAndInsetsPolicyTest {

    @Test
    fun `api 28 three button navigation uses real status and navigation bar heights`() {
        val insets = resolveLegacySafeInsets(
            cutoutTopPx = 0,
            systemWindowInsetTopPx = 63,
            statusBarDimenPx = 72,
            fallbackTopPx = 72,
            cutoutBottomPx = 0,
            systemWindowInsetBottomPx = 0,
            navBarDimenPxIfPresent = 126,
            fallbackBottomPx = 72,
        )
        assertEquals(72, insets.topPx)
        assertEquals(126, insets.bottomPx)
        assertEquals(0, insets.leftPx)
        assertEquals(0, insets.rightPx)
    }

    @Test
    fun `api 28 gesture navigation does not force oversized bottom whitespace`() {
        val insets = resolveLegacySafeInsets(
            systemWindowInsetTopPx = 60,
            statusBarDimenPx = 60,
            systemWindowInsetBottomPx = 24,
            navBarDimenPxIfPresent = 0,
            fallbackBottomPx = 0,
        )
        assertEquals(24, insets.bottomPx)
        assertEquals(24, insets.bottom)
    }

    @Test
    fun `api 28 cutout taller than status bar wins for top safe inset`() {
        val insets = resolveLegacySafeInsets(
            cutoutTopPx = 108,
            systemWindowInsetTopPx = 60,
            statusBarDimenPx = 72,
            fallbackTopPx = 72,
        )
        assertEquals(108, insets.topPx)
    }

    @Test
    fun `api 28 landscape asymmetric cutout protects both horizontal sides`() {
        val insets = resolveLegacySafeInsets(
            cutoutLeftPx = 110,
            cutoutRightPx = 18,
            systemWindowInsetLeftPx = 40,
            systemWindowInsetRightPx = 24,
        )
        assertEquals(110, insets.leftPx)
        assertEquals(24, insets.rightPx)
        assertEquals(110, insets.horizontalInsetPx)
        assertEquals(110, insets.maxHorizontalPx)
    }

    @Test
    fun `legacy safe insets clamp zero and negative abnormal inputs to zero`() {
        val insets = resolveLegacySafeInsets(
            cutoutTopPx = -1,
            systemWindowInsetTopPx = -20,
            statusBarDimenPx = -30,
            fallbackTopPx = -40,
            cutoutBottomPx = -5,
            systemWindowInsetBottomPx = -6,
            navBarDimenPxIfPresent = -7,
            fallbackBottomPx = -8,
            cutoutLeftPx = -9,
            cutoutRightPx = -10,
            systemWindowInsetLeftPx = -11,
            systemWindowInsetRightPx = -12,
        )
        assertEquals(LegacySafeInsets(0, 0, 0, 0), insets)
    }

    @Test
    fun `legacy safe insets honor fallback only when no measured value is larger`() {
        val insets = resolveLegacySafeInsets(
            cutoutTopPx = 10,
            systemWindowInsetTopPx = 20,
            statusBarDimenPx = 30,
            fallbackTopPx = 96,
            cutoutBottomPx = 4,
            systemWindowInsetBottomPx = 8,
            navBarDimenPxIfPresent = 12,
            fallbackBottomPx = 48,
        )
        assertEquals(96, insets.topPx)
        assertEquals(48, insets.bottomPx)
    }

    @Test
    fun `expanded overlay max height without keyboard uses system bar bottom`() {
        assertEquals(
            2196,
            computeExpandedOverlayMaxHeightPx(
                screenHeightPx = 2400,
                anchorTopPx = 120,
                systemBarBottomPx = 84,
                imeBottomPx = 0,
                minHeightPx = 120,
            ),
        )
    }

    @Test
    fun `expanded overlay max height with keyboard reserves ime instead of stacking bars`() {
        assertEquals(
            1400,
            computeExpandedOverlayMaxHeightPx(
                screenHeightPx = 2400,
                anchorTopPx = 100,
                systemBarBottomPx = 84,
                imeBottomPx = 900,
                minHeightPx = 120,
            ),
        )
    }

    @Test
    fun `expanded overlay max height preserves min height on tiny screens`() {
        assertEquals(
            180,
            computeExpandedOverlayMaxHeightPx(
                screenHeightPx = 300,
                anchorTopPx = 200,
                systemBarBottomPx = 120,
                imeBottomPx = 200,
                minHeightPx = 180,
            ),
        )
    }

    @Test
    fun `expanded overlay max height handles landscape boundaries and negative inputs`() {
        assertEquals(
            1032,
            ResponsiveInsetsPolicy.computeExpandedOverlayMaxHeightPx(
                screenHeightPx = 1080,
                anchorTopPx = 0,
                systemBarBottomPx = 48,
                imeBottomPx = 0,
                minHeightPx = 96,
            ),
        )
        assertEquals(
            96,
            computeExpandedOverlayMaxHeightPx(1080, 1040, 48, 0, 96),
        )
        assertEquals(0, computeExpandedOverlayMaxHeightPx(-100, -20, -30, -40, 0))
    }

    @Test
    fun `phone 360dp width keeps full width with zero horizontal margin`() {
        assertEquals(1080, resolveContentColumnWidthPx(1080, 3f))
        assertEquals(0, horizontalMarginPx(1080, 3f))
        assertEquals(1080, ResponsiveContentLayoutPolicy.resolveContentColumnWidthPx(1080, 3f))
    }

    @Test
    fun `phone 412dp width keeps full width with zero horizontal margin`() {
        val available = 1080
        val density = 2.625f
        assertEquals(available, resolveContentColumnWidthPx(available, density))
        assertEquals(0, horizontalMarginPx(available, density))
    }

    @Test
    fun `phone 430dp width keeps full width with zero horizontal margin`() {
        val available = 1080
        val density = 2.5f
        assertEquals(available, resolveContentColumnWidthPx(available, density))
        assertEquals(0, horizontalMarginPx(available, density))
    }

    @Test
    fun `exact 640dp boundary stays full width with zero margin`() {
        val available = 1920
        assertEquals(MAX_CONTENT_WIDTH_DP, 640)
        assertEquals(available, resolveContentColumnWidthPx(available, 3f))
        assertEquals(0, horizontalMarginPx(available, 3f))
        val layout = resolveContentColumnLayout(available, 3f)
        assertEquals(0, layout.leftMarginPx)
        assertEquals(0, layout.rightMarginPx)
        assertEquals(available, layout.contentWidthPx)
    }

    @Test
    fun `unfolded foldable 720dp collapses to centered 640dp column`() {
        val available = 1440
        val width = resolveContentColumnWidthPx(available, 2f)
        val margin = horizontalMarginPx(available, 2f)
        assertEquals(1280, width)
        assertEquals(80, margin)
        val layout = resolveContentColumnLayout(available, 2f)
        assertEquals(1280, layout.contentWidthPx)
        assertEquals(80, layout.leftMarginPx)
        assertEquals(80, layout.rightMarginPx)
        assertEquals(available, layout.leftMarginPx + layout.contentWidthPx + layout.rightMarginPx)
    }

    @Test
    fun `unfolded foldable 852dp uses symmetric margins around capped column`() {
        val available = 1812
        val density = 2.125f
        val width = ResponsiveContentLayoutPolicy.resolveContentColumnWidthPx(available, density)
        val margin = ResponsiveContentLayoutPolicy.horizontalMarginPx(available, density)
        assertEquals(1360, width)
        assertEquals(226, margin)
        assertEquals(226, (available - width) / 2)
        val layout = ResponsiveContentLayoutPolicy.resolveContentColumnLayout(available, density)
        assertEquals(226, layout.leftMarginPx)
        assertEquals(226, layout.rightMarginPx)
        assertEquals(1812, layout.leftMarginPx + layout.contentWidthPx + layout.rightMarginPx)
    }

    @Test
    fun `tablet 1024dp collapses to centered 640dp column with symmetric margins`() {
        val available = 2048
        assertEquals(1280, resolveContentColumnWidthPx(available, 2f))
        assertEquals(384, horizontalMarginPx(available, 2f))
        val layout = resolveContentColumnLayout(available, 2f)
        assertEquals(384, layout.leftMarginPx)
        assertEquals(384, layout.rightMarginPx)
        assertEquals(1280, layout.contentWidthPx)
        assertEquals(available, layout.leftMarginPx + layout.contentWidthPx + layout.rightMarginPx)
    }

    @Test
    fun `invalid width density and custom max width stay safe and deterministic`() {
        assertEquals(0, resolveContentColumnWidthPx(-120, 2f))
        assertEquals(0, horizontalMarginPx(-120, 2f))
        assertEquals(640, resolveContentColumnWidthPx(1000, 0f))
        assertEquals(640, resolveContentColumnWidthPx(1000, Float.NaN))
        assertEquals(180, horizontalMarginPx(1000, 0f))
        assertEquals(1000, resolveContentColumnWidthPx(1200, 2f, maxContentWidthDp = 500))
        assertEquals(100, horizontalMarginPx(1200, 2f, maxContentWidthDp = 500))
        assertTrue(MAX_CONTENT_WIDTH_DP == ResponsiveContentLayoutPolicy.MAX_CONTENT_WIDTH_DP)
    }
}