package org.mobileagent.v2.app.video

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * JVM contract tests for VIDEO-BG-POLISH:
 * 1) natural-light NONE rig parsing + early returns,
 * 2) soft feathered golden backlight (zero hard ray lines, scaleAlpha coverage preserved),
 * 3) pure-Kotlin letterbox inset matching the standard frame matte heights,
 * 4) HTML_CANVAS lighting/overlay/letterbox decoupling + native V3 letterbox safe area,
 * 5) director prompt art-direction rules, two-row five-chip style selector and warm-only palette.
 */
class VideoBackgroundLightingPolishTest {

    @Test
    fun noneRigParsesAliasesAndKeepsLegacyDefaults() {
        assertEquals("none", CinematicLightRig.NONE.wireName)
        assertEquals("自然光", CinematicLightRig.NONE.labelZh)
        for (alias in listOf("none", "off", "natural", "clean", "  OFF  ", "Natural")) {
            assertEquals(CinematicLightRig.NONE, CinematicLightRig.parse(alias), "alias=$alias")
        }
        assertEquals(CinematicLightRig.STUDIO_RIM, CinematicLightRig.parse(null))
        assertEquals(CinematicLightRig.STUDIO_RIM, CinematicLightRig.parse(""))
        assertEquals(CinematicLightRig.STUDIO_RIM, CinematicLightRig.parse("not_a_rig"))
        assertEquals(6, CinematicLightRig.entries.size, "legacy six-rig entries contract stays green")
        assertEquals(6, CinematicLightRig.entries.map { it.wireName }.toSet().size)
        assertTrue(CinematicLightRig.all.contains(CinematicLightRig.NONE))
        assertEquals(7, CinematicLightRig.all.size)
        for (rig in CinematicLightRig.all) {
            assertEquals(rig, CinematicLightRig.parse(rig.wireName))
            assertTrue(rig.labelZh.isNotBlank())
            assertFalse(rig.wireName.contains(" "))
        }
    }

    @Test
    fun lightingDrawFunctionsReturnEarlyForNoneRig() {
        val src = source("CinematicLightingEngine.kt")
        val back = src.substringAfter("fun drawBackLighting(").substringBefore("fun drawForeLightingAndOptics(")
        val backEarly = back.indexOf("if (rig == CinematicLightRig.NONE) return")
        assertTrue(backEarly >= 0, "drawBackLighting must early-return for NONE")
        assertTrue(backEarly < back.indexOf("val w = widthPx"), "NONE check must precede drawing setup")

        val fore = src.substringAfter("fun drawForeLightingAndOptics(").substringBefore("val intensity =")
        assertTrue(fore.contains("if (rig == CinematicLightRig.NONE) return"), "drawForeLightingAndOptics must early-return for NONE")

        val foreAll = src.substringAfter("fun drawForeLightingAndOptics(").substringBefore("fun drawLetterboxBars(")
        val golden = foreAll.substringAfter("CinematicLightRig.GOLDEN_BACKLIGHT ->").substringBefore("CinematicLightRig.CANDLE_NOIR ->")
        assertFalse(golden.contains("drawLine(sunX, sunY"), "golden backlight must have no hard ray line")
        assertFalse(Regex("""drawLine\s*\(\s*sunX\s*,\s*sunY""").containsMatchIn(foreAll))
        assertFalse(golden.contains("for (i in 0 until 9)"), "nine-ray fan loop must be gone")
        assertTrue(golden.contains("plume"), "soft atmospheric plumes must replace hard rays")
        assertTrue(golden.contains("drawRimEdgeGlow("))
        assertTrue(golden.contains("drawHalation("))
        assertTrue(Regex("scaleAlpha\\(").findAll(foreAll).count() >= 28, "fore scaleAlpha coverage >= 28")
    }

    @Test
    fun letterboxInsetMatchesStandardFrameMatteHeights() {
        assertEquals(0f, CinematicLightingEngine.letterboxInsetPx(1280, false))
        assertEquals(0f, CinematicLightingEngine.letterboxInsetPx(720, false))
        assertEquals(0f, CinematicLightingEngine.letterboxInsetPx(0, true))
        val landscapeExpected = (720f - 1280f / 2.39f) / 2f
        assertEquals(landscapeExpected, CinematicLightingEngine.letterboxInsetPx(720, true), 0.02f)
        val portraitExpected = 1280f * 0.12f
        assertEquals(portraitExpected, CinematicLightingEngine.letterboxInsetPx(1280, true), 0.02f)
        assertTrue(CinematicLightingEngine.letterboxInsetPx(1080, true) > 0f)
        assertTrue(CinematicLightingEngine.letterboxInsetPx(1280, true) > CinematicLightingEngine.letterboxInsetPx(720, true))
    }

    @Test
    fun rendererDecouplesHtmlCanvasLightingOverlayAndLetterbox() {
        val src = source("VideoSlideCanvasRenderer.kt")
        val tokens = listOf(
            "val explicitSlideLightRig = !slide.lightRig.isNullOrBlank()",
            "val explicitSlideOverlayFx = !slide.overlayFx.isNullOrBlank()",
            "val effectiveLetterbox = if (drewHtmlCanvas) (slide.letterbox == true) else letterboxEnabled",
            "val letterboxInset = CinematicLightingEngine.letterboxInsetPx(heightPx, effectiveLetterbox)",
            "maxOf(scale(if (isLandscape) 64f else 104f), letterboxInset + scale(24f)) + entryOffset",
            "minOf(heightPx - scale(if (isLandscape) 122f else 232f), heightPx - letterboxInset - scale(76f))",
            "minOf(heightPx - scale(if (isLandscape) 128f else 204f), heightPx - letterboxInset - scale(36f)) + popOffset",
            "if (cinemaSpec.overlayFx != VideoOverlayFx.NONE && (!drewHtmlCanvas || explicitSlideOverlayFx))",
            "if (!explicitSlideLightRig) {",
            "if (rig == CinematicLightRig.ANAMORPHIC_FLARE) 0.34f else 0.72f",
            "CinematicLightingEngine.drawLetterboxBars(canvas, widthPx, heightPx, safeProgress, effectiveLetterbox)",
        )
        for (token in tokens) {
            assertTrue(src.contains(token), "VideoSlideCanvasRenderer.kt missing token: $token")
        }
        val htmlStart = src.indexOf("if (drewHtmlCanvas) {")
        assertTrue(htmlStart >= 0)
        val htmlBranchPrefix = src.substring(htmlStart, src.indexOf("} else {", htmlStart))
        assertFalse(htmlBranchPrefix.contains("drawBackLighting"), "HTML_CANVAS branch must skip drawBackLighting")
        val foreIdx = src.indexOf("CinematicLightingEngine.drawForeLightingAndOptics(")
        assertTrue(foreIdx >= 0)
        val foreCall = src.substring(foreIdx, minOf(src.length, foreIdx + 700))
        assertTrue(foreCall.contains("intensityScale = if (drewHtmlCanvas)"))
        assertTrue(foreCall.contains("if (!explicitSlideLightRig)"))
        assertTrue(foreCall.contains("0f"))
        assertTrue(foreCall.contains("if (rig == CinematicLightRig.ANAMORPHIC_FLARE) 0.34f else 0.72f"))
        assertTrue(foreCall.contains("else {\n                1f"))
        val chrome = src.substringAfter("private fun drawMagazineChrome(").substringBefore("private fun drawRegistrationCrosshairs(")
        assertTrue(chrome.contains("letterboxInset + scale(10f)"))
        assertTrue(chrome.contains("maxOf("))
        val crosshairs = src.substringAfter("private fun drawRegistrationCrosshairs(").substringBefore("private fun drawFilmGrain(")
        assertTrue(crosshairs.contains("letterboxInset + scale(10f)"))
        assertTrue(crosshairs.contains("maxOf("))
    }

    @Test
    fun directorPromptAddsAtmosphericBezierAndSelfLuminousDecouplingRules() {
        val guide = VideoDirectorPrompt.buildGuide()
        val htmlSpec = guide["html_canvas_spec"] as String
        val rules = VideoDirectorPrompt.DIRECTOR_RULES.joinToString("\n")
        for (text in listOf(rules, htmlSpec)) {
            for (keyword in listOf(
                "大气透视",
                "贝塞尔",
                "等腰三角形",
                "假水波",
                "贴片太阳",
                "自发光",
                "默认不叠加",
                "light_rig",
                "overlay_fx",
                "letterbox",
            )) {
                assertTrue(text.contains(keyword), "director prompt missing art-direction keyword: $keyword")
            }
        }
        @Suppress("UNCHECKED_CAST")
        val rigs = guide["available_light_rigs"] as List<String>
        assertTrue(rigs.contains("none"))
    }

    @Test
    fun deliveryCardWrapsFiveStyleChipsWithoutRightClipping() {
        val src = source("VideoDeliveryCardView.kt")
        for (label in listOf("暖调纪录", "电影感", "复古胶片", "活力节奏", "纯净")) {
            assertTrue(src.contains("\"$label\""), "missing style chip $label")
        }
        assertTrue(src.contains("val styleRowTop = LinearLayout(context)"))
        assertTrue(src.contains("val styleRowBottom = LinearLayout(context)"))
        assertTrue(src.contains("val styleWrap = LinearLayout(context)"))
        assertTrue(src.contains("if (index < 3) styleRowTop else styleRowBottom"))
        assertTrue(src.contains("LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)"))
        assertTrue(src.contains("minWidth = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        assertTrue(src.contains("minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        assertTrue(src.contains("styleWrap,"))
        assertFalse(src.contains("HorizontalScrollView"), "five style chips must not depend on a clipped scroll row")
    }

    @Test
    fun modifiedSourcesStayWarmPaletteWithoutPureBlackOrWhiteLiterals() {
        val banned = Regex("""Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""", RegexOption.IGNORE_CASE)
        val files = listOf(
            "CinematicLightingEngine.kt",
            "VideoSlideCanvasRenderer.kt",
            "VideoDirectorPrompt.kt",
            "VideoDeliveryCardView.kt",
        )
        for (name in files) {
            val text = source(name)
            assertNotNull(text)
            assertFalse(banned.containsMatchIn(text), "Banned pure black/white literal in $name")
        }
    }

    private fun source(name: String): String = File(videoMainDir(), name).readText()

    private fun videoMainDir(): File =
        sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app/video"),
            File("app/src/main/kotlin/org/mobileagent/v2/app/video"),
        ).first(File::isDirectory)
}