package org.mobileagent.v2.app.ui

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.view.WindowInsets
import kotlin.math.roundToInt

/**
 * Thin Android adapter around the pure-Kotlin [ResponsiveInsetsPolicy]. Only used on API 28-29
 * fallback branches; API 30+ keeps using typed WindowInsets buckets.
 */
object ResponsiveInsetsAndroidAdapter {
    fun resolveLegacySafeInsets(
        context: Context,
        insets: WindowInsets?,
    ): LegacySafeInsets {
        val density = context.resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val threeButton = isThreeButtonNavigation(context)
        val statusBarHeight = resolveDimensionPx(context, "status_bar_height")
        val navigationBarHeight = if (threeButton) resolveDimensionPx(context, "navigation_bar_height") else 0
        val fallbackTop = (24f * density).roundToInt().coerceAtLeast(0)
        val fallbackBottom = if (threeButton) (24f * density).roundToInt().coerceAtLeast(0) else 0
        if (insets == null) {
            return resolveLegacySafeInsets(
                statusBarDimenPx = statusBarHeight,
                fallbackTopPx = fallbackTop,
                navBarDimenPxIfPresent = navigationBarHeight,
                fallbackBottomPx = fallbackBottom,
            )
        }
        @Suppress("DEPRECATION")
        val systemTop = insets.systemWindowInsetTop
        @Suppress("DEPRECATION")
        val systemBottom = insets.systemWindowInsetBottom
        @Suppress("DEPRECATION")
        val stableBottom = runCatching { insets.stableInsetBottom }.getOrDefault(0)
        @Suppress("DEPRECATION")
        val systemLeft = insets.systemWindowInsetLeft
        @Suppress("DEPRECATION")
        val systemRight = insets.systemWindowInsetRight
        val cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) insets.displayCutout else null
        val cutoutTop = cutout?.safeInsetTop ?: 0
        val cutoutBottom = cutout?.safeInsetBottom ?: 0
        val cutoutLeft = cutout?.safeInsetLeft ?: 0
        val cutoutRight = cutout?.safeInsetRight ?: 0
        return resolveLegacySafeInsets(
            cutoutTopPx = cutoutTop,
            systemWindowInsetTopPx = systemTop,
            statusBarDimenPx = statusBarHeight,
            fallbackTopPx = fallbackTop,
            cutoutBottomPx = cutoutBottom,
            systemWindowInsetBottomPx = maxOf(systemBottom, stableBottom),
            navBarDimenPxIfPresent = navigationBarHeight,
            fallbackBottomPx = fallbackBottom,
            cutoutLeftPx = cutoutLeft,
            cutoutRightPx = cutoutRight,
            systemWindowInsetLeftPx = systemLeft,
            systemWindowInsetRightPx = systemRight,
        )
    }

    private fun isThreeButtonNavigation(context: Context): Boolean =
        runCatching {
            Settings.Secure.getInt(context.contentResolver, "navigation_mode", 0) == 0
        }.getOrDefault(true)

    private fun resolveDimensionPx(context: Context, name: String): Int =
        runCatching {
            val id = context.resources.getIdentifier(name, "dimen", "android")
            if (id == 0) 0 else context.resources.getDimensionPixelSize(id)
        }.getOrDefault(0).coerceAtLeast(0)
}