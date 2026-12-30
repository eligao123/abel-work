package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import kotlin.math.pow

/** Pure Kotlin color and alpha budget for the Horizon particle field. */
internal data class HorizonParticlePaletteSpec(
    val isDark: Boolean,
    val canvasBg: Int,
    val farColor: Int,
    val midColor: Int,
    val crestColor: Int,
    val accentColor: Int,
    val secondaryColor: Int,
    val warningColor: Int,
    val dangerColor: Int,
    val farReadingCap: Float,
    val midReadingCap: Float,
    val crestReadingCap: Float,
    val semanticReadingCap: Float,
    val farFocusCap: Float,
    val midFocusCap: Float,
    val crestFocusCap: Float,
    val semanticFocusCap: Float,
    val readingZoneFade: Float,
    val useAdditiveBlend: Boolean = false,
) {
    /** Keep the endpoints inside the requested intervals after truncation to Android's 8-bit alpha. */
    fun focusAlpha(sphere: Boolean, orbit: Boolean, depth: Float, size: Float, voice: Float): Float {
        if (!sphere) {
            val depthAlpha = 0.55f + (depth + 1f) * 0.185f
            return (depthAlpha + voice * 0.08f).coerceIn(141f / 255f, 0.85f)
        }
        return when {
            orbit -> (0.82f + size * 0.16f).coerceIn(210f / 255f, 0.98f)
            depth >= 0f -> (0.72f + depth * 0.23f).coerceIn(184f / 255f, 0.95f)
            else -> (0.22f + (depth + 1f) * 0.16f).coerceIn(57f / 255f, 0.38f)
        }
    }

    fun protectedAlpha(focus: Float, readingCap: Float, readingZone: Float): Float {
        val zoneFade = 1f - readingZoneFade * readingZone
        return focus * (1f - readingZone) + minOf(focus * zoneFade, readingCap) * readingZone
    }

    companion object {
        fun resolve(
            palette: MarsPalette,
            minReadingContrast: Double = 12.0,
            overlapLayers: Int = 2,
        ): HorizonParticlePaletteSpec {
            val dark = palette.isDark
            // Compare the text slot so copies with custom accents keep the night budget.
            val warm = dark && palette.textPrimary == MarsThemeTokens.EYE_CARE_DARK_WARM.textPrimary
            fun readingLimit(light: Float, charcoal: Float, night: Float) = when {
                warm -> night
                dark -> charcoal
                else -> light
            }

            fun safe(color: Int, contrast: Double) =
                maxSafeAlpha(color, palette.bgCanvas, palette.textPrimary, contrast, overlapLayers)

            fun reading(color: Int, limit: Float) = minOf(limit, safe(color, minReadingContrast))

            val lightFar = LIGHT_MONOCHROME_TIERS[4] // #BDBDB8
            val lightMid = LIGHT_MONOCHROME_TIERS[3] // #91918C
            val lightSecondary = LIGHT_MONOCHROME_TIERS[2] // #63635F
            val lightAccent = LIGHT_MONOCHROME_TIERS[1] // #3A3A38
            val lightCrest = LIGHT_MONOCHROME_TIERS[0] // #161615
            val darkFar = DARK_MONOCHROME_TIERS[4] // #40403D
            val darkMid = DARK_MONOCHROME_TIERS[3] // #6B6B66
            val darkSecondary = DARK_MONOCHROME_TIERS[2] // #9E9E98
            val darkAccent = DARK_MONOCHROME_TIERS[1] // #D1D1CC
            val darkCrest = DARK_MONOCHROME_TIERS[0] // #F2F2EF
            val farColor = if (dark) darkFar else lightFar
            val midColor = if (dark) darkMid else lightMid
            val crestColor = if (dark) darkCrest else lightCrest
            val accentColor = if (dark) darkAccent else lightAccent
            val secondaryColor = if (dark) darkSecondary else lightSecondary
            val warningColor = accentColor
            val dangerColor = crestColor
            val semanticColors = listOf(
                accentColor,
                secondaryColor,
                warningColor,
                dangerColor,
            )
            return HorizonParticlePaletteSpec(
                isDark = palette.isDark,
                canvasBg = palette.bgCanvas,
                farColor = farColor,
                midColor = midColor,
                crestColor = crestColor,
                accentColor = accentColor,
                secondaryColor = secondaryColor,
                warningColor = warningColor,
                dangerColor = dangerColor,
                farReadingCap = reading(farColor, readingLimit(0.36f, 0.38f, 0.14f)),
                midReadingCap = reading(midColor, readingLimit(0.10f, 0.09f, 0.04f)),
                crestReadingCap = reading(crestColor, readingLimit(0.09f, 0.07f, 0.035f)),
                semanticReadingCap = minOf(
                    readingLimit(0.10f, 0.09f, 0.04f),
                    semanticColors.minOf { safe(it, minReadingContrast) },
                ),
                // These focus ceilings apply only outside the protected reading band.
                // Text contrast remains governed by the per-color safe-alpha solver above.
                farFocusCap = if (dark) 0.42f else 0.40f,
                midFocusCap = if (dark) 0.88f else 0.85f,
                crestFocusCap = if (dark) 0.96f else 0.95f,
                semanticFocusCap = if (dark) 0.96f else 0.95f,
                readingZoneFade = readingLimit(0.40f, 0.45f, 0.40f),
                useAdditiveBlend = false,
            )
        }

        /**
         * Finds the largest per-layer alpha that preserves [minContrast] after [overlapLayers]
         * identical SRC_OVER particles. The search first solves the equivalent total opacity,
         * then converts it to a per-layer opacity and rounds down to a safe 8-bit alpha.
         * Returns zero when even the unobstructed canvas cannot meet the requested contrast.
         */
        fun maxSafeAlpha(
            particleColor: Int,
            canvasBg: Int,
            textColor: Int,
            minContrast: Double,
            overlapLayers: Int = 2,
        ): Float {
            if (overlapLayers <= 0 || minContrast <= 1.0) return 0f
            if (MarsColorMath.contrastRatio(textColor, canvasBg) + CONTRAST_EPSILON < minContrast) return 0f

            var low = 0f
            var high = 1f
            repeat(24) {
                val candidate = (low + high) * 0.5f
                val composed = MarsColorMath.compositeOver(
                    MarsColorMath.withAlpha(particleColor, (candidate * 255f).toInt()),
                    canvasBg,
                )
                if (MarsColorMath.contrastRatio(textColor, composed) + CONTRAST_EPSILON >= minContrast) {
                    low = candidate
                } else {
                    high = candidate
                }
            }

            val perLayer = (1.0 - (1.0 - low.toDouble()).pow(1.0 / overlapLayers)).toFloat()
            var alphaByte = (perLayer * 255f).toInt().coerceIn(0, 255)
            while (alphaByte > 0 && !layersMeetContrast(particleColor, canvasBg, textColor, minContrast, overlapLayers, alphaByte)) {
                alphaByte--
            }
            return alphaByte / 255f
        }

        private fun layersMeetContrast(
            color: Int,
            background: Int,
            text: Int,
            minimum: Double,
            layers: Int,
            alphaByte: Int,
        ): Boolean {
            val foreground = MarsColorMath.withAlpha(color, alphaByte)
            var result = background
            repeat(layers) { result = MarsColorMath.compositeOver(foreground, result) }
            return MarsColorMath.contrastRatio(text, result) + CONTRAST_EPSILON >= minimum
        }

        private const val CONTRAST_EPSILON = 1e-9

        /** Light-mode ink-grey ramp, highlight/darkest first. */
        internal val LIGHT_MONOCHROME_TIERS = intArrayOf(
            0xFF161615.toInt(), 0xFF3A3A38.toInt(), 0xFF63635F.toInt(),
            0xFF91918C.toInt(), 0xFFBDBDB8.toInt(),
        )

        /** Dark-mode silver-grey ramp, highlight/brightest first. */
        internal val DARK_MONOCHROME_TIERS = intArrayOf(
            0xFFF2F2EF.toInt(), 0xFFD1D1CC.toInt(), 0xFF9E9E98.toInt(),
            0xFF6B6B66.toInt(), 0xFF40403D.toInt(),
        )
    }
}
