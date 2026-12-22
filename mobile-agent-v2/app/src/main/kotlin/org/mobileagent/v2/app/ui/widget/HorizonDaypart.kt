package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import java.time.LocalTime

internal enum class HorizonDaypart {
    DAWN, DAY, DUSK, NIGHT;

    fun style(palette: MarsPalette, listening: Boolean): HorizonSceneStyle {
        val darkBackdrop = listening || palette.isDark
        val night = MarsThemeTokens.EYE_CARE_DARK
        val sky = if (listening) night else palette
        if (darkBackdrop) {
            val (zenith, halo, starAlpha, warmth) = when (this) {
                DAWN -> listOf(
                    MarsColorMath.withAlpha(night.accentWarning, 18),
                    MarsColorMath.withAlpha(night.accentWarning, 48),
                    0.85f,
                    0.03f,
                )
                DAY -> listOf(
                    MarsColorMath.withAlpha(night.accentSecondary, 16),
                    MarsColorMath.withAlpha(night.accentPrimary, 44),
                    0.90f,
                    0f,
                )
                DUSK -> listOf(
                    MarsColorMath.withAlpha(MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT[2], 22),
                    MarsColorMath.withAlpha(MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT[0], 54),
                    0.95f,
                    0.05f,
                )
                NIGHT -> listOf(
                    MarsColorMath.withAlpha(night.accentSecondary, 20),
                    MarsColorMath.withAlpha(night.accentPrimary, 40),
                    1.0f,
                    -0.02f,
                )
            }
            return HorizonSceneStyle(
                orbit = true,
                darkBackdrop = true,
                sky = sky.bgCanvas,
                ink = sky.textPrimary,
                tint = MarsColorMath.withAlpha(sky.bgCanvas, 0),
                zenithWash = zenith as Int,
                sunHalo = if (listening) MarsColorMath.withAlpha(night.accentPrimary, 62) else halo as Int,
                saturation = 1f,
                warmth = if (listening) 0f else warmth as Float,
                exposure = 1f,
                starAlpha = if (listening) 1f else starAlpha as Float,
            )
        }
        return when (this) {
            DAWN -> HorizonSceneStyle(
                orbit = true,
                darkBackdrop = false,
                sky = sky.bgCanvas,
                ink = sky.textPrimary,
                tint = MarsColorMath.withAlpha(sky.bgCanvas, 0),
                zenithWash = MarsColorMath.withAlpha(MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT[1], 32),
                sunHalo = MarsColorMath.withAlpha(MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT[0], 78),
                saturation = 1.06f,
                warmth = 0.05f,
                exposure = 1.04f,
                starAlpha = 0.42f,
            )
            DAY -> HorizonSceneStyle(
                orbit = true,
                darkBackdrop = false,
                sky = sky.bgCanvas,
                ink = sky.textPrimary,
                tint = MarsColorMath.withAlpha(sky.bgSurface, 18),
                zenithWash = MarsColorMath.withAlpha(palette.accentSecondary, 24),
                sunHalo = MarsColorMath.withAlpha(MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT[1], 72),
                saturation = 0.96f,
                warmth = 0.01f,
                exposure = 1.08f,
                starAlpha = 0.36f,
            )
            DUSK -> HorizonSceneStyle(
                orbit = true,
                darkBackdrop = false,
                sky = sky.bgCanvas,
                ink = sky.textPrimary,
                tint = MarsColorMath.withAlpha(palette.accentPrimary, 20),
                zenithWash = MarsColorMath.withAlpha(MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT[2], 36),
                sunHalo = MarsColorMath.withAlpha(MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT[0], 86),
                saturation = 1.12f,
                warmth = 0.08f,
                exposure = 1.00f,
                starAlpha = 0.56f,
            )
            NIGHT -> HorizonSceneStyle(
                orbit = true,
                darkBackdrop = false,
                sky = sky.bgCanvas,
                ink = sky.textPrimary,
                tint = MarsColorMath.withAlpha(sky.bgSurfaceAlt, 28),
                zenithWash = MarsColorMath.withAlpha(palette.accentSecondary, 30),
                sunHalo = MarsColorMath.withAlpha(MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT[2], 64),
                saturation = 0.92f,
                warmth = -0.03f,
                exposure = 0.98f,
                starAlpha = 0.65f,
            )
        }
    }

    companion object {
        fun at(time: LocalTime) = when (time.hour) {
            in 5..8 -> DAWN
            in 9..16 -> DAY
            in 17..19 -> DUSK
            else -> NIGHT
        }
    }
}

internal data class HorizonSceneStyle(
    val orbit: Boolean,
    val sky: Int,
    val ink: Int,
    val tint: Int,
    val zenithWash: Int = 0,
    val sunHalo: Int = 0,
    val saturation: Float = 1f,
    val warmth: Float = 0f,
    val exposure: Float = 1f,
    val starAlpha: Float = 0f,
    val darkBackdrop: Boolean = false,
)

internal data class HorizonChromeState(
    val topPalette: MarsPalette,
    val bottomPalette: MarsPalette,
)

internal enum class OrbitLayoutTier { FULL, COMPACT, HIDDEN }

internal data class OrbitPlacement(
    val tier: OrbitLayoutTier,
    val centerXFraction: Float,
    val centerY: Float,
    val radiusPx: Float,
    val visible: Boolean = tier != OrbitLayoutTier.HIDDEN,
)

internal object HorizonChromePolicy {
    fun resolveChrome(
        base: MarsPalette,
        homeVisible: Boolean,
        daypart: HorizonDaypart,
        voiceActive: Boolean,
        elderCare: Boolean,
    ): HorizonChromeState {
        if (elderCare || !homeVisible) return HorizonChromeState(base, base)
        return if (voiceActive) {
            HorizonChromeState(MarsThemeTokens.EYE_CARE_DARK, MarsThemeTokens.EYE_CARE_DARK)
        } else {
            HorizonChromeState(base, base)
        }
    }

    fun orbitPlacement(
        widthPx: Float,
        heightPx: Float,
        copyBottomPx: Float,
        bottomReservedPx: Float,
        listening: Boolean,
        density: Float,
        imeOrCramped: Boolean = false,
    ): OrbitPlacement {
        val safeDensity = density.coerceAtLeast(0.5f)
        val widthDp = widthPx / safeDensity
        val safeTop = if (listening) {
            12f * safeDensity
        } else {
            copyBottomPx + 6f * safeDensity
        }
        val safeBottom = if (listening) {
            heightPx - bottomReservedPx
        } else {
            heightPx - bottomReservedPx - 8f * safeDensity
        }
        val bandPx = (safeBottom - safeTop).coerceAtLeast(0f)
        val bandDp = bandPx / safeDensity
        if (bandDp < 72f || widthDp < 240f) {
            return OrbitPlacement(OrbitLayoutTier.HIDDEN, 0.5f, safeTop, 0f, visible = false)
        }
        val centerY = (safeTop + safeBottom) * 0.5f
        val xFraction = 0.50f
        val maxFitRadius = minOf(bandPx * 0.44f, widthPx * 0.34f)
        if (bandDp < 156f || widthDp < 300f || imeOrCramped) {
            val radius = minOf(bandPx * 0.34f, widthPx * 0.16f, maxFitRadius).coerceIn(24f * safeDensity, 52f * safeDensity)
            if (radius * 2f > bandPx) {
                return OrbitPlacement(OrbitLayoutTier.HIDDEN, 0.5f, safeTop, 0f, visible = false)
            }
            return OrbitPlacement(OrbitLayoutTier.COMPACT, xFraction, centerY, radius, visible = true)
        }
        val target = if (listening) {
            minOf(bandPx * 0.36f, widthPx * 0.24f).coerceIn(52f * safeDensity, 88f * safeDensity)
        } else {
            minOf(bandPx * 0.38f, widthPx * 0.21f).coerceIn(48f * safeDensity, 76f * safeDensity)
        }
        val radius = minOf(target, maxFitRadius)
        return OrbitPlacement(OrbitLayoutTier.FULL, xFraction, centerY, radius, visible = true)
    }
}

internal data class HorizonTime(val daypart: HorizonDaypart, val greeting: String) {
    companion object {
        fun at(time: LocalTime): HorizonTime {
            val daypart = HorizonDaypart.at(time)
            val greeting = when (time.hour) {
                in 5..10 -> "早上好。"
                in 11..13 -> "中午好。"
                in 14..17 -> "下午好。"
                else -> "晚上好。"
            }
            return HorizonTime(daypart, greeting)
        }
    }
}
