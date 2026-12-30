package org.mobileagent.v2.app.ui

import kotlin.math.roundToInt

/** Material Design 3 adaptive width breakpoints (S24 portrait vs DeX split vs DeX expanded). */
enum class WindowSizeClass { COMPACT, MEDIUM, EXPANDED }

/** Maximum width of the primary chat/content column on wide screens and unfolded foldables. */
const val MAX_CONTENT_WIDTH_DP: Int = 640

/** Horizontal content layout resolved for a given available width. */
data class ContentColumnLayout(
    val contentWidthPx: Int,
    val leftMarginPx: Int,
    val rightMarginPx: Int,
    val availableWidthPx: Int,
)

/** Namespace-style access for callers that prefer routing through the policy object. */
object ResponsiveContentLayoutPolicy {
    const val MAX_CONTENT_WIDTH_DP: Int = 640
    const val MEDIUM_MIN_WIDTH_DP: Int = 600
    const val EXPANDED_MIN_WIDTH_DP: Int = 840

    fun windowSizeClass(availableWidthPx: Int, density: Float): WindowSizeClass {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val widthDp = (availableWidthPx.coerceAtLeast(0) / safeDensity)
        return when {
            widthDp >= EXPANDED_MIN_WIDTH_DP -> WindowSizeClass.EXPANDED
            widthDp >= MEDIUM_MIN_WIDTH_DP -> WindowSizeClass.MEDIUM
            else -> WindowSizeClass.COMPACT
        }
    }

    /**
     * Returns the content column width in pixels. Phone widths up to 640dp remain full-width so
     * there is zero pixel change on regular handsets; wider windows collapse to a centered 640dp
     * column.
     */
    fun resolveContentColumnWidthPx(
        availableWidthPx: Int,
        density: Float,
        maxContentWidthDp: Int = MAX_CONTENT_WIDTH_DP,
    ): Int {
        val safeAvailable = availableWidthPx.coerceAtLeast(0)
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val safeMaxDp = maxContentWidthDp.coerceAtLeast(1)
        val maxWidthPx = (safeMaxDp * safeDensity).roundToInt().coerceAtLeast(1)
        return minOf(safeAvailable, maxWidthPx)
    }

    /**
     * Horizontal side margin for the centered content column. Returns zero when the window
     * already fits within 640dp and a non-negative symmetric margin when the column is capped.
     */
    fun horizontalMarginPx(
        availableWidthPx: Int,
        density: Float,
        maxContentWidthDp: Int = MAX_CONTENT_WIDTH_DP,
    ): Int {
        val safeAvailable = availableWidthPx.coerceAtLeast(0)
        val contentWidth = resolveContentColumnWidthPx(safeAvailable, density, maxContentWidthDp)
        return ((safeAvailable - contentWidth) / 2).coerceAtLeast(0)
    }

    /** Resolves width and both margins so that left + content + right equals the available width. */
    fun resolveContentColumnLayout(
        availableWidthPx: Int,
        density: Float,
        maxContentWidthDp: Int = MAX_CONTENT_WIDTH_DP,
    ): ContentColumnLayout {
        val safeAvailable = availableWidthPx.coerceAtLeast(0)
        val contentWidth = resolveContentColumnWidthPx(safeAvailable, density, maxContentWidthDp)
        val left = ((safeAvailable - contentWidth) / 2).coerceAtLeast(0)
        val right = (safeAvailable - contentWidth - left).coerceAtLeast(0)
        return ContentColumnLayout(
            contentWidthPx = contentWidth,
            leftMarginPx = left,
            rightMarginPx = right,
            availableWidthPx = safeAvailable,
        )
    }
}

/** Top-level alias for [ResponsiveContentLayoutPolicy.resolveContentColumnWidthPx]. */
fun resolveContentColumnWidthPx(
    availableWidthPx: Int,
    density: Float,
    maxContentWidthDp: Int = MAX_CONTENT_WIDTH_DP,
): Int = ResponsiveContentLayoutPolicy.resolveContentColumnWidthPx(
    availableWidthPx = availableWidthPx,
    density = density,
    maxContentWidthDp = maxContentWidthDp,
)

/** Top-level alias for [ResponsiveContentLayoutPolicy.horizontalMarginPx]. */
fun horizontalMarginPx(
    availableWidthPx: Int,
    density: Float,
    maxContentWidthDp: Int = MAX_CONTENT_WIDTH_DP,
): Int = ResponsiveContentLayoutPolicy.horizontalMarginPx(
    availableWidthPx = availableWidthPx,
    density = density,
    maxContentWidthDp = maxContentWidthDp,
)

/** Top-level alias for [ResponsiveContentLayoutPolicy.resolveContentColumnLayout]. */
fun resolveContentColumnLayout(
    availableWidthPx: Int,
    density: Float,
    maxContentWidthDp: Int = MAX_CONTENT_WIDTH_DP,
): ContentColumnLayout = ResponsiveContentLayoutPolicy.resolveContentColumnLayout(
    availableWidthPx = availableWidthPx,
    density = density,
    maxContentWidthDp = maxContentWidthDp,
)