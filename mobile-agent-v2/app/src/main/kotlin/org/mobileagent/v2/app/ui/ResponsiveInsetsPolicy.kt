package org.mobileagent.v2.app.ui

/**
 * Safe insets resolved for devices running API 28-29 where edge-to-edge window insets do not
 * expose the API 30+ typed inset buckets. All values are non-negative pixels.
 */
data class LegacySafeInsets(
    val topPx: Int,
    val bottomPx: Int,
    val leftPx: Int,
    val rightPx: Int,
) {
    val top: Int get() = topPx
    val bottom: Int get() = bottomPx
    val left: Int get() = leftPx
    val right: Int get() = rightPx
    val horizontalInsetPx: Int get() = maxOf(leftPx, rightPx)
    val maxHorizontalPx: Int get() = horizontalInsetPx
}

/** Namespace-style access for callers that prefer routing through the policy object. */
object ResponsiveInsetsPolicy {
    /**
     * Resolves safe insets for API 28-29 from cutout, system window insets and resolved system
     * dimension resources. Passing negative or missing measurements is safe and clamps to zero.
     */
    fun resolveLegacySafeInsets(
        cutoutTopPx: Int = 0,
        systemWindowInsetTopPx: Int = 0,
        statusBarDimenPx: Int = 0,
        fallbackTopPx: Int = 0,
        cutoutBottomPx: Int = 0,
        systemWindowInsetBottomPx: Int = 0,
        navBarDimenPxIfPresent: Int = 0,
        fallbackBottomPx: Int = 0,
        cutoutLeftPx: Int = 0,
        cutoutRightPx: Int = 0,
        systemWindowInsetLeftPx: Int = 0,
        systemWindowInsetRightPx: Int = 0,
    ): LegacySafeInsets {
        val top = maxOf(
            cutoutTopPx.coerceAtLeast(0),
            systemWindowInsetTopPx.coerceAtLeast(0),
            statusBarDimenPx.coerceAtLeast(0),
            fallbackTopPx.coerceAtLeast(0),
        )
        val bottom = maxOf(
            cutoutBottomPx.coerceAtLeast(0),
            systemWindowInsetBottomPx.coerceAtLeast(0),
            navBarDimenPxIfPresent.coerceAtLeast(0),
            fallbackBottomPx.coerceAtLeast(0),
        )
        val left = maxOf(
            cutoutLeftPx.coerceAtLeast(0),
            systemWindowInsetLeftPx.coerceAtLeast(0),
        )
        val right = maxOf(
            cutoutRightPx.coerceAtLeast(0),
            systemWindowInsetRightPx.coerceAtLeast(0),
        )
        return LegacySafeInsets(topPx = top, bottomPx = bottom, leftPx = left, rightPx = right)
    }

    /**
     * Shared expanded-overlay height budget for API 28-29 and API 30+. The overlay can grow from
     * [anchorTopPx] down to the screen edge while staying above either the system bars or the IME.
     */
    fun computeExpandedOverlayMaxHeightPx(
        screenHeightPx: Int,
        anchorTopPx: Int = 0,
        systemBarBottomPx: Int = 0,
        imeBottomPx: Int = 0,
        minHeightPx: Int = 0,
    ): Int {
        val safeScreenHeight = screenHeightPx.coerceAtLeast(0)
        val safeAnchorTop = anchorTopPx.coerceAtLeast(0)
        val bottomGuard = maxOf(
            systemBarBottomPx.coerceAtLeast(0),
            imeBottomPx.coerceAtLeast(0),
        )
        val available = (safeScreenHeight - safeAnchorTop - bottomGuard).coerceAtLeast(0)
        return maxOf(available, minHeightPx.coerceAtLeast(0))
    }
}

/** Top-level alias for [ResponsiveInsetsPolicy.resolveLegacySafeInsets]. */
fun resolveLegacySafeInsets(
    cutoutTopPx: Int = 0,
    systemWindowInsetTopPx: Int = 0,
    statusBarDimenPx: Int = 0,
    fallbackTopPx: Int = 0,
    cutoutBottomPx: Int = 0,
    systemWindowInsetBottomPx: Int = 0,
    navBarDimenPxIfPresent: Int = 0,
    fallbackBottomPx: Int = 0,
    cutoutLeftPx: Int = 0,
    cutoutRightPx: Int = 0,
    systemWindowInsetLeftPx: Int = 0,
    systemWindowInsetRightPx: Int = 0,
): LegacySafeInsets = ResponsiveInsetsPolicy.resolveLegacySafeInsets(
    cutoutTopPx = cutoutTopPx,
    systemWindowInsetTopPx = systemWindowInsetTopPx,
    statusBarDimenPx = statusBarDimenPx,
    fallbackTopPx = fallbackTopPx,
    cutoutBottomPx = cutoutBottomPx,
    systemWindowInsetBottomPx = systemWindowInsetBottomPx,
    navBarDimenPxIfPresent = navBarDimenPxIfPresent,
    fallbackBottomPx = fallbackBottomPx,
    cutoutLeftPx = cutoutLeftPx,
    cutoutRightPx = cutoutRightPx,
    systemWindowInsetLeftPx = systemWindowInsetLeftPx,
    systemWindowInsetRightPx = systemWindowInsetRightPx,
)

/** Top-level alias for [ResponsiveInsetsPolicy.computeExpandedOverlayMaxHeightPx]. */
fun computeExpandedOverlayMaxHeightPx(
    screenHeightPx: Int,
    anchorTopPx: Int = 0,
    systemBarBottomPx: Int = 0,
    imeBottomPx: Int = 0,
    minHeightPx: Int = 0,
): Int = ResponsiveInsetsPolicy.computeExpandedOverlayMaxHeightPx(
    screenHeightPx = screenHeightPx,
    anchorTopPx = anchorTopPx,
    systemBarBottomPx = systemBarBottomPx,
    imeBottomPx = imeBottomPx,
    minHeightPx = minHeightPx,
)