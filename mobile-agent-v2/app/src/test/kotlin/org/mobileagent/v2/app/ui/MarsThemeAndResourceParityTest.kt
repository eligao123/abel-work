package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.edge.EdgePanelSpec
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeMode
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.widget.HorizonParticlePaletteSpec
import java.io.DataInputStream
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

class MarsThemeAndResourceParityTest {

    @Test
    fun palettesNeverContainPureBlackOrPureWhite() {
        val palettes = listOf(
            "EYE_CARE_DARK" to MarsThemeTokens.EYE_CARE_DARK,
            "EYE_CARE_DARK_WARM" to MarsThemeTokens.EYE_CARE_DARK_WARM,
            "EYE_CARE_LIGHT" to MarsThemeTokens.EYE_CARE_LIGHT,
        )
        for ((name, palette) in palettes) {
            for (color in palette.allColors()) {
                val rgb = color and 0xFFFFFF
                assertNotEquals(0x000000, rgb, "$name must never use pure black #000000")
                assertNotEquals(0xFFFFFF, rgb, "$name must never use pure white #FFFFFF")
            }
        }
    }

    @Test
    fun themeAndParticlePalettesKeepNeutralCanvasWithDistinctSemanticAccents() {
        val palettes = listOf(
            "DARK" to MarsThemeTokens.EYE_CARE_DARK,
            "DARK_WARM" to MarsThemeTokens.EYE_CARE_DARK_WARM,
            "LIGHT" to MarsThemeTokens.EYE_CARE_LIGHT,
        )
        for ((name, palette) in palettes) {
            val neutralSlots = listOf(
                palette.bgCanvas, palette.bgSurface, palette.bgSurfaceAlt, palette.bgUserBubble,
                palette.surfaceInput, palette.surfaceElevated, palette.primaryActionFill,
                palette.borderSubtle, palette.border,
                palette.textPrimary, palette.textSecondary, palette.textHint,
                palette.accentPrimary, palette.inkPrimary, palette.accentSecondary, palette.inkSecondary,
                palette.onFill, palette.scrim, palette.disabledFill, palette.disabledBorder, palette.disabledText,
            ) + palette.atmosphereGradient + palette.dropdownColors().allColors()
            for (color in neutralSlots) {
                val rgb = color and 0xFFFFFF
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                val chroma = maxOf(r, g, b) - minOf(r, g, b)
                assertTrue(chroma <= 5, "$name neutral colour ${MarsColorMath.toHex(color)} must stay in the neutral monochrome ramp (chroma=$chroma)")
                assertNotEquals(0, rgb, "$name must never use pure black")
                assertNotEquals(0xFFFFFF, rgb, "$name must never use pure white")
            }
            val semanticSlots = listOf(
                palette.accentSuccess, palette.inkSuccess,
                palette.accentWarning, palette.inkWarning,
                palette.accentDanger, palette.inkDanger, palette.dangerFill,
            )
            for (color in semanticSlots) {
                val rgb = color and 0xFFFFFF
                assertNotEquals(0, rgb, "$name semantic colour must never use pure black")
                assertNotEquals(0xFFFFFF, rgb, "$name semantic colour must never use pure white")
            }
            assertNotEquals(palette.accentSuccess, palette.accentWarning, "$name success and warning must be visually distinct")
            assertNotEquals(palette.accentWarning, palette.accentDanger, "$name warning and danger must be visually distinct")
            assertNotEquals(palette.accentSuccess, palette.accentDanger, "$name success and danger must be visually distinct")
            assertNotEquals(palette.accentSuccess, palette.textPrimary, "$name success accent must differ from textPrimary")
            assertNotEquals(palette.accentWarning, palette.textPrimary, "$name warning accent must differ from textPrimary")
            assertNotEquals(palette.accentDanger, palette.textPrimary, "$name danger accent must differ from textPrimary")

            val spec = HorizonParticlePaletteSpec.resolve(palette)
            val particleColors = listOf(
                spec.farColor, spec.midColor, spec.crestColor, spec.accentColor,
                spec.secondaryColor, spec.warningColor, spec.dangerColor,
            )
            val expectedTiers = if (palette.isDark) {
                HorizonParticlePaletteSpec.DARK_MONOCHROME_TIERS.toSet()
            } else {
                HorizonParticlePaletteSpec.LIGHT_MONOCHROME_TIERS.toSet()
            }
            assertTrue(particleColors.all { it in expectedTiers }, "$name particle palette must use only its 5-tier grayscale ramp")
            for (color in particleColors) {
                val rgb = color and 0xFFFFFF
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                val chroma = maxOf(r, g, b) - minOf(r, g, b)
                assertTrue(chroma <= 8, "$name particle colour must stay in the neutral monochrome ramp (chroma=$chroma)")
                assertNotEquals(0, rgb)
                assertNotEquals(0xFFFFFF, rgb)
            }
        }
    }

    @Test
    fun textAndSemanticInksMeetWcagAaAcrossAllSurfaces() {
        val palettes = listOf(
            "DARK" to MarsThemeTokens.EYE_CARE_DARK,
            "DARK_WARM" to MarsThemeTokens.EYE_CARE_DARK_WARM,
            "LIGHT" to MarsThemeTokens.EYE_CARE_LIGHT,
        )
        for ((name, palette) in palettes) {
            for (surface in palette.surfaces()) {
                val surfaceHex = MarsColorMath.toHex(surface)
                assertTrue(
                    MarsColorMath.contrastRatio(palette.textPrimary, surface) >= 9.0,
                    "$name textPrimary on $surfaceHex must exceed WCAG AAA (7:1) with >= 9:1 eye-care readability",
                )
                assertTrue(
                    MarsColorMath.contrastRatio(palette.textSecondary, surface) >= 4.45,
                    "$name textSecondary on $surfaceHex must meet ~4.5:1",
                )
                for (semantic in listOf(MarsSemantic.ACCENT, MarsSemantic.SUCCESS, MarsSemantic.WARNING, MarsSemantic.DANGER)) {
                    val ink = palette.ink(semantic)
                    val ratio = MarsColorMath.contrastRatio(ink, surface)
                    assertTrue(
                        ratio >= 4.5,
                        "$name ink($semantic)=${MarsColorMath.toHex(ink)} on $surfaceHex was $ratio (< 4.5:1)",
                    )
                }
            }
            // Non-text graphical accents (status rails, waveforms, icons) >= 3.0:1 on primary surfaces.
            for (semantic in listOf(MarsSemantic.ACCENT, MarsSemantic.SUCCESS, MarsSemantic.WARNING, MarsSemantic.DANGER)) {
                val accent = palette.accent(semantic)
                assertTrue(
                    MarsColorMath.contrastRatio(accent, palette.bgSurface) >= 3.0,
                    "$name accent($semantic) must meet 3:1 non-text contrast on bgSurface",
                )
            }
            // Solid emergency-stop capsule label contrast >= 4.5:1.
            assertTrue(
                MarsColorMath.contrastRatio(palette.onFill, palette.dangerFill) >= 4.5,
                "$name onFill on dangerFill must meet WCAG AA 4.5:1",
            )
        }
    }

    @Test
    fun disabledTokensAreSolidMatteNeutralAndLegibleInBothThemes() {
        val palettes = listOf(
            "DARK" to MarsThemeTokens.EYE_CARE_DARK,
            "DARK_WARM" to MarsThemeTokens.EYE_CARE_DARK_WARM,
            "LIGHT" to MarsThemeTokens.EYE_CARE_LIGHT,
        )
        for ((name, palette) in palettes) {
            val tokens = listOf(
                "disabledFill" to palette.disabledFill,
                "disabledBorder" to palette.disabledBorder,
                "disabledText" to palette.disabledText,
            )
            for ((token, color) in tokens) {
                assertEquals(255, MarsColorMath.alpha(color), "$name $token must be a solid alpha=255 matte color")
                val rgb = color and 0xFFFFFF
                assertNotEquals(0x000000, rgb, "$name $token must never use pure black")
                assertNotEquals(0xFFFFFF, rgb, "$name $token must never use pure white")
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                val chroma = maxOf(r, g, b) - minOf(r, g, b)
                assertTrue(chroma <= 8, "$name $token must stay in the neutral monochrome ramp (chroma=$chroma)")
                assertTrue(palette.allColors().contains(color), "$name $token must be covered by allColors() invariants")
            }
            assertTrue(
                MarsColorMath.contrastRatio(palette.disabledFill, palette.bgSurface) >= 1.08,
                "$name disabledFill must remain distinguishable from bgSurface",
            )
            assertTrue(
                MarsColorMath.contrastRatio(palette.disabledBorder, palette.disabledFill) >= 1.2,
                "$name disabledBorder must remain distinguishable on disabledFill",
            )
            assertTrue(
                MarsColorMath.contrastRatio(palette.disabledText, palette.disabledFill) >= 3.0,
                "$name disabledText must remain legible on disabledFill",
            )
        }
    }

    @Test
    fun threeStateThemeCycleAndFallbackAreDeterministic() {
        val m0 = MarsThemeTokens.parseMode(null)
        assertEquals(MarsThemeMode.FOLLOW_SYSTEM, m0)
        assertEquals(MarsThemeMode.FOLLOW_SYSTEM, MarsThemeTokens.parseMode("CORRUPT_VALUE"))

        val m1 = MarsThemeTokens.next(m0)
        val m2 = MarsThemeTokens.next(m1)
        val m3 = MarsThemeTokens.next(m2)
        assertEquals(MarsThemeMode.EYE_CARE_DARK, m1)
        assertEquals(MarsThemeMode.EYE_CARE_LIGHT, m2)
        assertEquals(MarsThemeMode.FOLLOW_SYSTEM, m3)

        assertTrue(MarsThemeTokens.resolve(MarsThemeMode.FOLLOW_SYSTEM, systemIsNight = true).isDark)
        assertFalse(MarsThemeTokens.resolve(MarsThemeMode.FOLLOW_SYSTEM, systemIsNight = false).isDark)
        assertTrue(MarsThemeTokens.resolve(MarsThemeMode.EYE_CARE_DARK, systemIsNight = false).isDark)
        assertFalse(MarsThemeTokens.resolve(MarsThemeMode.EYE_CARE_LIGHT, systemIsNight = true).isDark)
        assertEquals(
            0xE5E5E2,
            MarsThemeTokens.resolve(MarsThemeMode.EYE_CARE_DARK, systemIsNight = true, warmNightText = true).textPrimary and 0xFFFFFF,
        )
    }

    @Test
    fun breathingCurveAndBezierSolverBehaveSmoothly() {
        assertEquals(1f, MarsMotion.breathingAlpha(0L, 2400L, reducedMotion = false), 1e-4f)
        assertEquals(MarsMotion.BREATHING_ALPHA_MIN, MarsMotion.breathingAlpha(1200L, 2400L, reducedMotion = false), 1e-4f)
        assertEquals(1f, MarsMotion.breathingAlpha(2400L, 2400L, reducedMotion = false), 1e-4f)
        assertEquals(1f, MarsMotion.breathingAlpha(1200L, 2400L, reducedMotion = true), 1e-4f)

        val snap = MarsEasing.DAMPED_SNAP
        assertEquals(0f, MarsMotion.ease(snap, 0f), 1e-4f)
        assertEquals(1f, MarsMotion.ease(snap, 1f), 1e-4f)
        // Damped snap has a subtle overshoot (> 1.0) mid-flight before settling cleanly at 1.0.
        val midSamples = (1..99).map { MarsMotion.ease(snap, it / 100f) }
        assertTrue(midSamples.max() > 1.0f && midSamples.max() < 1.08f)
    }

    @Test
    fun xmlColorsDimensMotionAndDrawablesMatchKotlinTokensAndParseCleanly() {
        val resDir = locateResDir()
        val lightColors = parseResourceMap(File(resDir, "values/mars_colors.xml"), "color")
        val darkColors = parseResourceMap(File(resDir, "values-night/mars_colors.xml"), "color")

        assertPaletteMatchesXml(MarsThemeTokens.EYE_CARE_LIGHT, lightColors)
        assertPaletteMatchesXml(MarsThemeTokens.EYE_CARE_DARK, darkColors)

        val dimens = parseResourceMap(File(resDir, "values/mars_dimens.xml"), "dimen")
        assertEquals("${MarsDimens.TOP_BAR_HEIGHT_DP}dp", dimens["mars_top_bar_height"])
        assertEquals("${MarsDimens.COMPOSER_HEIGHT_DP}dp", dimens["mars_composer_height"])
        assertEquals("${MarsDimens.STATUS_BAR_WIDTH_DP}dp", dimens["mars_status_bar_width"])
        assertEquals("${MarsShape.CARD_RADIUS_DP}dp", dimens["mars_card_radius"])
        assertEquals("${MarsShape.BUBBLE_RADIUS_DP}dp", dimens["mars_bubble_radius"])
        assertEquals("${MarsShape.BUBBLE_TAIL_RADIUS_DP}dp", dimens["mars_bubble_tail_radius"])
        assertEquals("${EdgePanelSpec.DOCKED_W_DP}dp", dimens["mars_edge_docked_width"])
        assertEquals("${EdgePanelSpec.BREATHING_W_DP}dp", dimens["mars_edge_breathing_width"])

        val motion = parseResourceMap(File(resDir, "values/mars_motion.xml"), "integer")
        assertEquals(MarsMotion.EDGE_EXPAND_MS.toString(), motion["mars_edge_expand_ms"])
        assertEquals(MarsMotion.EDGE_SNAP_MS.toString(), motion["mars_edge_snap_ms"])
        assertEquals(MarsMotion.EDGE_AUTO_COLLAPSE_MS.toString(), motion["mars_edge_auto_collapse_ms"])
        assertEquals(MarsMotion.COMPOSER_MORPH_MS.toString(), motion["mars_composer_morph_ms"])

        val drawables = File(resDir, "drawable").listFiles { f -> f.extension == "xml" }
            ?.toList().orEmpty()
        assertTrue(drawables.size >= 18, "Expected full drawable suite, found ${drawables.size}")
        val dbf = DocumentBuilderFactory.newInstance()
        for (file in drawables) {
            val raw = file.readText()
            assertFalse(raw.contains("#000000", ignoreCase = true), "${file.name} must not contain #000000")
            assertFalse(raw.contains("#FFFFFF", ignoreCase = true), "${file.name} must not contain #FFFFFF")
            dbf.newDocumentBuilder().parse(file)
        }
    }

    @Test
    fun launcherResourcesContainTheMarsNamesAndAllIconLayers() {
        val res = locateResDir()
        val workstation = res.resolve("../../workstation/res").canonicalFile
        assertEquals("Abel", parseResourceMap(res.resolve("values/strings.xml"), "string")["app_name"])
        assertEquals("Abel Work", parseResourceMap(workstation.resolve("values/strings.xml"), "string")["app_name"])

        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val layers = mapOf(
            "background" to "@drawable/ic_launcher_background",
            "foreground" to "@drawable/ic_launcher_foreground_orbit",
            "monochrome" to "@drawable/ic_launcher_monochrome_orbit",
        )
        for (icon in listOf("ic_launcher", "ic_launcher_round")) {
            val definition = xml.parse(res.resolve("mipmap-anydpi-v26/$icon.xml"))
            assertEquals("adaptive-icon", definition.documentElement.tagName)
            for ((tag, reference) in layers) {
                assertEquals(reference, definition.getElementsByTagName(tag).item(0).attributes.getNamedItem("android:drawable").nodeValue)
            }
        }
        val densities = mapOf(
            "mdpi" to (108 to 48), "hdpi" to (162 to 72), "xhdpi" to (216 to 96),
            "xxhdpi" to (324 to 144), "xxxhdpi" to (432 to 192),
        )
        for ((density, sizes) in densities) {
            val (adaptive, legacy) = sizes
            val icons = mapOf(
                "ic_launcher_foreground" to adaptive, "ic_launcher_monochrome" to adaptive,
                "ic_launcher" to legacy, "ic_launcher_round" to legacy,
            )
            for ((name, size) in icons) {
                val icon = res.resolve("mipmap-$density/$name.png")
                DataInputStream(icon.inputStream().buffered()).use { png ->
                    assertEquals(0x89504E470D0A1A0AuL.toLong(), png.readLong(), icon.path)
                    assertEquals(13, png.readInt(), icon.path)
                    assertEquals(0x49484452, png.readInt(), icon.path)
                    assertEquals(size, png.readInt(), icon.path)
                    assertEquals(size, png.readInt(), icon.path)
                }
            }
        }
    }

    private fun assertPaletteMatchesXml(palette: MarsPalette, xml: Map<String, String>) {
        assertEquals(MarsColorMath.toHex(palette.bgCanvas), xml["mars_bg_canvas"])
        assertEquals(MarsColorMath.toHex(palette.bgSurface), xml["mars_bg_surface"])
        assertEquals(MarsColorMath.toHex(palette.bgSurfaceAlt), xml["mars_bg_surface_alt"])
        assertEquals(MarsColorMath.toHex(palette.bgUserBubble), xml["mars_bg_user_bubble"])
        assertEquals(MarsColorMath.toHex(palette.borderSubtle), xml["mars_border_subtle"])
        assertEquals(MarsColorMath.toHex(palette.textPrimary), xml["mars_text_primary"])
        assertEquals(MarsColorMath.toHex(palette.textSecondary), xml["mars_text_secondary"])
        assertEquals(MarsColorMath.toHex(palette.accentPrimary), xml["mars_accent_primary"])
        assertEquals(MarsColorMath.toHex(palette.accentSuccess), xml["mars_accent_success"])
        assertEquals(MarsColorMath.toHex(palette.accentWarning), xml["mars_accent_warning"])
        assertEquals(MarsColorMath.toHex(palette.accentDanger), xml["mars_accent_danger"])
        assertEquals(MarsColorMath.toHex(palette.onFill), xml["mars_on_fill"])
    }

    private fun parseResourceMap(file: File, tag: String): Map<String, String> {
        assertTrue(file.isFile, "Missing resource file: ${file.absolutePath}")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName(tag)
        val out = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i)
            val name = el.attributes.getNamedItem("name").nodeValue
            out[name] = el.textContent.trim()
        }
        return out
    }

    private fun locateResDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        )
        return candidates.first { it.isDirectory }
    }
}
