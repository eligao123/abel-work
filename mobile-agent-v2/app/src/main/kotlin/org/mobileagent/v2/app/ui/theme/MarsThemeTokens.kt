package org.mobileagent.v2.app.ui.theme

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Mars design tokens (zero Android imports, JVM-testable).
 *
 * Eye-care rules enforced by tests:
 * - stay inside the neutral monochrome ramp and avoid endpoint extremes;
 * - body text >= WCAG AA 4.5:1 on every surface it can sit on;
 * - semantic `*Ink` variants exist because several semantic accents are below 4.5:1 as text —
 *   the raw accent stays for bars, fills, icons and waveforms (>= 3:1 non-text), the ink is for small text.
 */
enum class MarsThemeMode { FOLLOW_SYSTEM, EYE_CARE_DARK, EYE_CARE_LIGHT }

/** Semantic role used by cards, chips, edge handle and status capsule. */
enum class MarsSemantic { NEUTRAL, ACCENT, SUCCESS, WARNING, DANGER }

/** All colors are packed ARGB ints (same layout as `android.graphics.Color`). */
data class MarsPalette(
    val isDark: Boolean,
    val bgCanvas: Int,
    val bgSurface: Int,
    val bgSurfaceAlt: Int,
    val bgUserBubble: Int,
    /** Dark, high-contrast fill used by editable controls. */
    val surfaceInput: Int,
    /** Elevated card and dialog surface. */
    val surfaceElevated: Int,
    val primaryActionFill: Int,
    val borderSubtle: Int,
    /** Elevated card stroke (higher contrast than [borderSubtle] in light mode). */
    val border: Int = borderSubtle,
    val textPrimary: Int,
    val textSecondary: Int,
    /** Hint and supporting copy color. */
    val textHint: Int,
    val accentPrimary: Int,
    val accentSuccess: Int,
    val accentWarning: Int,
    val accentDanger: Int,
    /** Text-safe variants (>= 4.5:1 on canvas/surface/alt/userBubble). */
    val inkPrimary: Int,
    val inkSuccess: Int,
    val inkWarning: Int,
    val inkDanger: Int,
    /** Fill used for the solid emergency-stop capsule; [onFill] text on it is >= 4.5:1. */
    val dangerFill: Int,
    /** Label color on solid accent / danger fills (never pure white or black). */
    val onFill: Int,
    /** Scrim behind drawer / edge panel expansion. */
    val scrim: Int,
    /** Solid matte disabled control fill (alpha 255, low-contrast neutral). */
    val disabledFill: Int = MarsColorMath.compositeOver(MarsColorMath.withAlpha(borderSubtle, 96), bgSurface),
    /** Solid matte disabled control border (alpha 255). */
    val disabledBorder: Int = MarsColorMath.compositeOver(MarsColorMath.withAlpha(textHint, 96), borderSubtle),
    /** Weakened but legible disabled text color (alpha 255). */
    val disabledText: Int = textHint,
    val accentSecondary: Int = accentPrimary,
    val inkSecondary: Int = inkPrimary,
    val atmosphereGradient: List<Int> = MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT,
    /** Translucent frosted glass fill (Liquid Glass, API 31+ standard mode). */
    val glassSurface: Int = MarsColorMath.withAlpha(surfaceElevated, if (isDark) 0xCC else 0xD6),
    /** Subtle top/edge glass stroke. */
    val glassBorder: Int = MarsColorMath.withAlpha(textPrimary, if (isDark) 0x24 else 0x1F),
    /** Subtle top inner bevel sheen on glass overlays. */
    val glassSheen: Int = MarsColorMath.withAlpha(if (isDark) textPrimary else onFill, if (isDark) 0x14 else 0xB8),
) {
    val surfaceContainer: Int get() = bgSurfaceAlt

    fun accent(semantic: MarsSemantic): Int = when (semantic) {
        MarsSemantic.NEUTRAL -> borderSubtle
        MarsSemantic.ACCENT -> accentPrimary
        MarsSemantic.SUCCESS -> accentSuccess
        MarsSemantic.WARNING -> accentWarning
        MarsSemantic.DANGER -> accentDanger
    }

    fun ink(semantic: MarsSemantic): Int = when (semantic) {
        MarsSemantic.NEUTRAL -> textSecondary
        MarsSemantic.ACCENT -> inkPrimary
        MarsSemantic.SUCCESS -> inkSuccess
        MarsSemantic.WARNING -> inkWarning
        MarsSemantic.DANGER -> inkDanger
    }

    /** Low-saturation badge container: accent at [BADGE_TINT_ALPHA] composited over the surface. */
    fun badgeContainer(semantic: MarsSemantic): Int =
        MarsColorMath.compositeOver(MarsColorMath.withAlpha(accent(semantic), BADGE_TINT_ALPHA), bgSurface)

    /** Every slot, for invariant checks. */
    fun allColors(): List<Int> = listOf(
        bgCanvas, bgSurface, bgSurfaceAlt, bgUserBubble, surfaceInput, surfaceElevated, primaryActionFill, borderSubtle,
        textPrimary, textSecondary, textHint,
        accentPrimary, accentSuccess, accentWarning, accentDanger, inkPrimary, inkSuccess, inkWarning, inkDanger,
        dangerFill, onFill, scrim, accentSecondary, inkSecondary,
        disabledFill, disabledBorder, disabledText,
    ) + atmosphereGradient

    fun surfaces(): List<Int> = listOf(
        bgCanvas, bgSurface, surfaceContainer, bgUserBubble, surfaceInput, surfaceElevated, primaryActionFill,
    )

    /** High-contrast dropdown popup, closed Spinner field, and dialog secondary label colors. */
    fun dropdownColors(): MarsDropdownColors = if (isDark) {
        MarsDropdownColors(
            popupSurface = 0xFF292927.toInt(),
            popupBorder = 0xFF7A7A75.toInt(),
            fieldSurface = surfaceInput,
            fieldBorder = 0xFF7A7A75.toInt(),
            itemText = textPrimary,
            secondaryLabelText = 0xFFB3B3AE.toInt(),
            selectedFill = 0xFF343431.toInt(),
            selectedBorder = accentPrimary,
            rowDivider = 0xFF343431.toInt(),
        )
    } else {
        MarsDropdownColors(
            popupSurface = 0xFFE5E5E2.toInt(),
            popupBorder = 0xFF8A8A85.toInt(),
            fieldSurface = surfaceInput,
            fieldBorder = 0xFF8A8A85.toInt(),
            itemText = textPrimary,
            secondaryLabelText = 0xFF5C5C58.toInt(),
            selectedFill = 0xFFD4D4D0.toInt(),
            selectedBorder = accentPrimary,
            rowDivider = 0xFFD4D4D0.toInt(),
        )
    }

    companion object {
        /** ~11% tint keeps badges legible but low-glare on OLED while preserving secondary text AA contrast. */
        const val BADGE_TINT_ALPHA = 28
    }
}

/** Dedicated high-contrast colors for Spinner fields, floating dropdown popups, and dialog labels. */
data class MarsDropdownColors(
    val popupSurface: Int,
    val popupBorder: Int,
    val fieldSurface: Int,
    val fieldBorder: Int,
    val itemText: Int,
    val secondaryLabelText: Int,
    val selectedFill: Int,
    val selectedBorder: Int,
    val rowDivider: Int,
) {
    fun allColors(): List<Int> = listOf(
        popupSurface, popupBorder, fieldSurface, fieldBorder,
        itemText, secondaryLabelText, selectedFill, selectedBorder, rowDivider,
    )
}

object MarsThemeTokens {
    /** Neutral paper label colour for text drawn on solid monochrome fills. */
    val SOLID_FILL_TEXT: Int = rgb(0xF5F5F3)

    val MARS_ATMOSPHERE_GRADIENT = listOf(rgb(0x91918C), rgb(0x63635F), rgb(0x3A3A38))

    val EYE_CARE_DARK = MarsPalette(
        isDark = true,
        bgCanvas = rgb(0x141413), bgSurface = rgb(0x1E1E1C), bgSurfaceAlt = rgb(0x292927),
        bgUserBubble = rgb(0x292927), surfaceInput = rgb(0x1E1E1C), surfaceElevated = rgb(0x1E1E1C),
        primaryActionFill = rgb(0x292927), borderSubtle = rgb(0x343431), border = rgb(0x545450), textPrimary = rgb(0xF2F2EF),
        textSecondary = rgb(0xB3B3AE), textHint = rgb(0x7A7A75), accentPrimary = rgb(0xF2F2EF),
        accentSuccess = rgb(0x6FB889), accentWarning = rgb(0xD9A76C), accentDanger = rgb(0xE07272),
        inkPrimary = rgb(0xF2F2EF), inkSuccess = rgb(0x86CC9F), inkWarning = rgb(0xE4B985),
        inkDanger = rgb(0xEC8E8E), dangerFill = rgb(0xE07272), onFill = rgb(0x161615),
        scrim = argb(0xA6, 0x141413), accentSecondary = rgb(0xB3B3AE), inkSecondary = rgb(0xB3B3AE),
        disabledFill = rgb(0x262624), disabledBorder = rgb(0x454542), disabledText = rgb(0x9E9E99),
        atmosphereGradient = MARS_ATMOSPHERE_GRADIENT,
    )

    /** Night-reading variant: slightly dimmer neutral ink (still monochrome). */
    val EYE_CARE_DARK_WARM = EYE_CARE_DARK.copy(textPrimary = rgb(0xE5E5E2))

    val EYE_CARE_LIGHT = MarsPalette(
        isDark = false,
        bgCanvas = rgb(0xF7F7F5), bgSurface = rgb(0xEFEFED), bgSurfaceAlt = rgb(0xE5E5E2),
        bgUserBubble = rgb(0xE5E5E2), surfaceInput = rgb(0xEFEFED), surfaceElevated = rgb(0xEFEFED),
        primaryActionFill = rgb(0xE5E5E2), borderSubtle = rgb(0xD4D4D0), border = rgb(0xADADAB), textPrimary = rgb(0x181817),
        textSecondary = rgb(0x5C5C58), textHint = rgb(0x8A8A85), accentPrimary = rgb(0x181817),
        accentSuccess = rgb(0x2E7D4F), accentWarning = rgb(0x8C5E22), accentDanger = rgb(0xC63B3B),
        inkPrimary = rgb(0x181817), inkSuccess = rgb(0x21633D), inkWarning = rgb(0x6E4715),
        inkDanger = rgb(0x9E2626), dangerFill = rgb(0xB83232), onFill = rgb(0xF5F5F3),
        scrim = argb(0x66, 0x181817), accentSecondary = rgb(0x5C5C58), inkSecondary = rgb(0x5C5C58),
        disabledFill = rgb(0xE1E1DE), disabledBorder = rgb(0xCCCCC7), disabledText = rgb(0x757570),
        atmosphereGradient = MARS_ATMOSPHERE_GRADIENT,
    )

    /** Warm-paper light canvas dedicated to Elder Care screens (never cold grey-white). */
    val ELDER_CARE_PAPER = EYE_CARE_LIGHT.copy(
        bgCanvas = rgb(0xFAF6F0), bgSurface = rgb(0xF1EAE0), bgSurfaceAlt = rgb(0xE7DDD0),
        bgUserBubble = rgb(0xE7DDD0), surfaceInput = rgb(0xF1EAE0), surfaceElevated = rgb(0xF1EAE0),
        primaryActionFill = rgb(0xE7DDD0), borderSubtle = rgb(0xD3C7B8), border = rgb(0xB6A898),
        textPrimary = rgb(0x1F1A17), textSecondary = rgb(0x5C5148), textHint = rgb(0x8A7E72),
        accentPrimary = rgb(0x1F1A17), accentSuccess = rgb(0x1F1A17), accentWarning = rgb(0x1F1A17),
        accentDanger = rgb(0x1F1A17), inkPrimary = rgb(0x1F1A17), inkSuccess = rgb(0x1F1A17),
        inkWarning = rgb(0x1F1A17), inkDanger = rgb(0x1F1A17), dangerFill = rgb(0x1F1A17),
        onFill = rgb(0xFAF6F0), scrim = argb(0x66, 0x1F1A17),
        accentSecondary = rgb(0x5C5148), inkSecondary = rgb(0x5C5148),
        disabledFill = rgb(0xDFD4C6), disabledBorder = rgb(0xB8A996), disabledText = rgb(0x6E6257),
    )

    fun resolve(mode: MarsThemeMode, systemIsNight: Boolean, warmNightText: Boolean = false): MarsPalette {
        val dark = when (mode) {
            MarsThemeMode.FOLLOW_SYSTEM -> systemIsNight
            MarsThemeMode.EYE_CARE_DARK -> true
            MarsThemeMode.EYE_CARE_LIGHT -> false
        }
        return when {
            !dark -> EYE_CARE_LIGHT
            warmNightText -> EYE_CARE_DARK_WARM
            else -> EYE_CARE_DARK
        }
    }

    /** Cycle order for the drawer's three-state theme chip. */
    fun next(mode: MarsThemeMode): MarsThemeMode = MarsThemeMode.entries[(mode.ordinal + 1) % MarsThemeMode.entries.size]

    /** Persisted-value parser; unknown/corrupt values fall back to FOLLOW_SYSTEM. */
    fun parseMode(raw: String?): MarsThemeMode =
        MarsThemeMode.entries.firstOrNull { it.name == raw } ?: MarsThemeMode.FOLLOW_SYSTEM

    internal fun rgb(hex: Int): Int = (0xFF shl 24) or (hex and 0xFFFFFF)
    internal fun argb(alpha: Int, hex: Int): Int = ((alpha and 0xFF) shl 24) or (hex and 0xFFFFFF)
}

/** Semantic danger red reserved exclusively for E-Stop surfaces (spec §1 dangerFill/onFill). */
object MarsEstopTokens {
    private val DARK_FILL = 0xFFFF6B6B.toInt()
    private val DARK_ON_FILL = 0xFF12100F.toInt()
    private val LIGHT_FILL = 0xFFD32F2F.toInt()
    private val LIGHT_ON_FILL = 0xFFFAF6F0.toInt()

    fun fill(palette: MarsPalette): Int = if (palette.isDark) DARK_FILL else LIGHT_FILL
    fun onFill(palette: MarsPalette): Int = if (palette.isDark) DARK_ON_FILL else LIGHT_ON_FILL
}

enum class MarsMatteLevel { STANDARD, DEGRADED_HIGH_CONTRAST }

data class MarsMatteSurfaceSpec(
    val level: MarsMatteLevel,
    val surfaceColor: Int,
    val borderColor: Int,
    val strokeWidthDp: Float,
    val surfaceAlpha: Int,
    val elevationDp: Float,
    val topBevelAlpha: Int,
    val allowAtmosphericPulse: Boolean,
)

object MarsMatteSurfacePolicy {
    fun resolve(
        palette: MarsPalette,
        reducedMotion: Boolean = false,
        elderCare: Boolean = false,
        thirdPartyOverlay: Boolean = false,
        elevated: Boolean = false,
    ): MarsMatteSurfaceSpec {
        val degraded = reducedMotion || elderCare || thirdPartyOverlay
        val surface = if (elevated) palette.surfaceElevated else palette.bgSurface
        val border = if (elderCare || thirdPartyOverlay) palette.dropdownColors().fieldBorder else palette.border
        return MarsMatteSurfaceSpec(
            level = if (degraded) MarsMatteLevel.DEGRADED_HIGH_CONTRAST else MarsMatteLevel.STANDARD,
            surfaceColor = MarsColorMath.withAlpha(surface, 255),
            borderColor = border,
            strokeWidthDp = if (elderCare || thirdPartyOverlay) 1.25f else if (degraded) 1.0f else 0.85f,
            surfaceAlpha = 255,
            elevationDp = if (thirdPartyOverlay) 6f else if (degraded) 0f else 1.5f,
            topBevelAlpha = if (degraded) 0 else if (palette.isDark) 18 else 22,
            allowAtmosphericPulse = !degraded,
        )
    }
}

/** Dimension tokens in dp / sp. Android code converts with display density. */
object MarsDimens {
    /** Strict 4dp / 8dp spacing scale (MD3 + Fluent 2 + Carbon + Atlassian). */
    const val SPACE_XXS = 4
    const val SPACE_XS = 8
    const val SPACE_SM = 12
    const val SPACE_MD = 16
    const val SPACE_LG = 24
    const val SPACE_XL = 32

    const val TOP_BAR_HEIGHT_DP = 48
    const val COMPOSER_HEIGHT_DP = 56
    const val MIN_TOUCH_TARGET_DP = 48
    const val SCREEN_GUTTER_DP = 16
    const val TIMELINE_ITEM_GAP_DP = 12
    const val CARD_PADDING_H_DP = 16
    const val CARD_PADDING_V_DP = 12
    const val STATUS_BAR_WIDTH_DP = 3
    const val BORDER_WIDTH_DP = 1
    const val BUBBLE_MAX_WIDTH_FRACTION = 0.84f
    const val ESTOP_CAPSULE_HEIGHT_DP = 32
    const val ESTOP_CAPSULE_MIN_WIDTH_DP = 64
    const val STATUS_CAPSULE_HEIGHT_DP = 28
    const val CHIP_HEIGHT_DP = 28
    const val TABLE_ROW_HEIGHT_DP = 36
    const val TABLE_FIRST_COL_MIN_DP = 96
    const val TABLE_COL_MIN_DP = 76
    const val WAVEFORM_BAR_WIDTH_DP = 3
    const val WAVEFORM_BAR_GAP_DP = 3
    const val WAVEFORM_MIN_BAR_DP = 3
}

object MarsShape {
    const val CARD_RADIUS_DP = 16
    const val BUBBLE_RADIUS_DP = 16
    /** Corner on the speaker side ("tail") of a bubble. */
    const val BUBBLE_TAIL_RADIUS_DP = 4
    const val CHIP_RADIUS_DP = 14
    const val CAPSULE_RADIUS_DP = 999
    const val COMPOSER_RADIUS_DP = 28
    const val TABLE_RADIUS_DP = 12
    const val ERROR_BANNER_RADIUS_DP = 8
}

object MarsType {
    const val DISPLAY_SP = 24f
    const val PAGE_TITLE_SP = 18f
    const val TITLE_SP = 16f
    const val BODY_SP = 14f
    const val BODY_LINE_SPACING_MULT = 1.28f
    const val CAPTION_SP = 12f
    const val BADGE_SP = 11f
    const val TABLE_SP = 13f
    /** OpenType feature string for tabular numerals (`Paint#setFontFeatureSettings`). */
    const val TABULAR_NUMS = "tnum"
}

/** Cubic-bezier control points (x1, y1, x2, y2) usable with `PathInterpolator`. */
data class MarsEasing(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
    companion object {
        /** Primary expand / settle curve (precision bezier-easing). */
        val PRIMARY_DECEL = MarsEasing(0.22f, 1f, 0.36f, 1f)
        /** Fast toggle / tab / switch transition curve. */
        val QUICK_SWITCH = MarsEasing(0.4f, 0f, 0.2f, 1f)
        /** One UI–like decelerate for things entering / snapping. */
        val EMPHASIZED_DECELERATE = MarsEasing(0.05f, 0.7f, 0.1f, 1f)
        val STANDARD = MarsEasing(0.2f, 0f, 0f, 1f)
        val ACCELERATE_EXIT = MarsEasing(0.3f, 0f, 0.8f, 0.15f)
        /** Damped snap with a tiny (~2%) overshoot for edge docking. */
        val DAMPED_SNAP = MarsEasing(0.22f, 1.12f, 0.36f, 1f)
    }
}

object MarsMotion {
    const val CARD_ENTER_MS = 220L
    const val CARD_ENTER_TRANSLATE_DP = 12
    const val CARD_EXPAND_MS = 200L
    const val COMPOSER_MORPH_MS = 240L
    const val COMPOSER_CROSSFADE_MS = 120L
    const val EDGE_EXPAND_MS = 160L
    const val EDGE_SNAP_MS = 180L
    const val EDGE_AUTO_COLLAPSE_MS = 18_000L
    const val BREATHING_PERIOD_MS = 2_400L
    const val BREATHING_ALPHA_MIN = 0.55f
    const val BREATHING_ALPHA_MAX = 1f
    const val WARNING_BREATHING_PERIOD_MS = 1_600L
    const val ESTOP_FLASH_MS = 120L
    const val ESTOP_FLASH_COUNT = 3
    const val THEME_CROSSFADE_MS = 180L

    /**
     * Breathing alpha at [elapsedMs] using a raised cosine (smooth at both ends, no visible "tick").
     * Returns [BREATHING_ALPHA_MAX] when [reducedMotion] is true.
     */
    fun breathingAlpha(elapsedMs: Long, periodMs: Long = BREATHING_PERIOD_MS, reducedMotion: Boolean = false): Float {
        if (reducedMotion || periodMs <= 0L) return BREATHING_ALPHA_MAX
        val phase = (Math.floorMod(elapsedMs, periodMs)).toDouble() / periodMs.toDouble()
        val wave = 0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * phase)
        return (BREATHING_ALPHA_MAX - (BREATHING_ALPHA_MAX - BREATHING_ALPHA_MIN) * wave).toFloat()
    }

    /** Evaluate a cubic bezier easing at linear progress [t] (Newton + bisection, pure JVM). */
    fun ease(easing: MarsEasing, t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        if (x == 0f || x == 1f) return x
        fun bez(p1: Float, p2: Float, s: Float): Float {
            val u = 1f - s
            return 3f * u * u * s * p1 + 3f * u * s * s * p2 + s * s * s
        }
        var lo = 0f
        var hi = 1f
        var s = x
        repeat(24) {
            val cx = bez(easing.x1, easing.x2, s)
            if (kotlin.math.abs(cx - x) < 1e-5f) return bez(easing.y1, easing.y2, s)
            if (cx < x) lo = s else hi = s
            s = (lo + hi) / 2f
        }
        return bez(easing.y1, easing.y2, s)
    }
}

/** Pure color helpers (sRGB, WCAG 2.x). */
object MarsColorMath {
    fun alpha(color: Int): Int = (color ushr 24) and 0xFF
    fun red(color: Int): Int = (color shr 16) and 0xFF
    fun green(color: Int): Int = (color shr 8) and 0xFF
    fun blue(color: Int): Int = color and 0xFF

    fun withAlpha(color: Int, alpha: Int): Int = ((alpha.coerceIn(0, 255)) shl 24) or (color and 0xFFFFFF)

    fun compositeOver(foreground: Int, background: Int): Int {
        val a = alpha(foreground) / 255f
        fun ch(f: Int, b: Int) = (f * a + b * (1f - a)).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(red(foreground), red(background)) shl 16) or
            (ch(green(foreground), green(background)) shl 8) or ch(blue(foreground), blue(background))
    }

    /** Linear interpolation in sRGB space (adequate for 180ms theme crossfades). */
    fun lerp(from: Int, to: Int, fraction: Float): Int {
        val f = fraction.coerceIn(0f, 1f)
        fun ch(a: Int, b: Int) = (a + (b - a) * f).roundToInt().coerceIn(0, 255)
        return (ch(alpha(from), alpha(to)) shl 24) or (ch(red(from), red(to)) shl 16) or
            (ch(green(from), green(to)) shl 8) or ch(blue(from), blue(to))
    }

    fun relativeLuminance(color: Int): Double {
        fun lin(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin(red(color)) + 0.7152 * lin(green(color)) + 0.0722 * lin(blue(color))
    }

    fun contrastRatio(a: Int, b: Int): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    fun toHex(color: Int): String = "#%06X".format(color and 0xFFFFFF)
}
