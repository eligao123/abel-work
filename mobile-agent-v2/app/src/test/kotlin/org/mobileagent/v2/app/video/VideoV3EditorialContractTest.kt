package org.mobileagent.v2.app.video

import java.io.File
import kotlin.math.pow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VideoV3EditorialContractTest {
    @Test
    fun newTransitionsAliasesAndEaseOutExpoContract() {
        assertEquals(VideoTransitionKind.WIPE_UP, VideoTransitionKind.parse("WIPE_UP"))
        assertEquals("幕布拉升", VideoTransitionKind.WIPE_UP.labelZh)
        assertEquals(VideoTransitionKind.WIPE_UP, VideoTransitionKind.parse("wipe"))
        assertEquals(VideoTransitionKind.WIPE_UP, VideoTransitionKind.parse("curtain"))
        assertEquals(VideoTransitionKind.PUSH_LEFT, VideoTransitionKind.parse("PUSH_LEFT"))
        assertEquals("杂志翻页", VideoTransitionKind.PUSH_LEFT.labelZh)
        assertEquals(VideoTransitionKind.PUSH_LEFT, VideoTransitionKind.parse(" push "))
        assertEquals(VideoTransitionKind.PUSH_LEFT, VideoTransitionKind.parse("PAGE"))
        assertEquals(VideoTransitionKind.PUSH_LEFT, VideoTransitionKind.parse("flip"))

        // Backwards-compatible parse aliases
        assertEquals(VideoTransitionKind.SLIDE_UP, VideoTransitionKind.parse("SLIDE"))
        assertEquals(VideoTransitionKind.SLIDE_UP, VideoTransitionKind.parse("PUSH_UP"))
        assertEquals(VideoTransitionKind.ZOOM_DISSOLVE, VideoTransitionKind.parse("ZOOM"))
        assertEquals(VideoTransitionKind.ZOOM_DISSOLVE, VideoTransitionKind.parse("DISSOLVE"))
        assertEquals(VideoTransitionKind.CROSSFADE, VideoTransitionKind.parse(null))
        assertEquals(9, VideoTransitionKind.entries.size)

        // Cinema FX transitions (4 new high-energy cuts) + aliases
        assertEquals("暖光闪切", VideoTransitionKind.WARM_FLASH.labelZh)
        assertEquals(VideoTransitionKind.WARM_FLASH, VideoTransitionKind.parse("WARM_FLASH"))
        assertEquals(VideoTransitionKind.WARM_FLASH, VideoTransitionKind.parse("warm_flash"))
        assertEquals(VideoTransitionKind.WARM_FLASH, VideoTransitionKind.parse("flash"))
        assertEquals(VideoTransitionKind.WARM_FLASH, VideoTransitionKind.parse("warm_flash_cut"))
        assertEquals(VideoTransitionKind.WARM_FLASH, VideoTransitionKind.parse("light_flash"))
        assertEquals("甩镜推进", VideoTransitionKind.WHIP_ZOOM.labelZh)
        assertEquals(VideoTransitionKind.WHIP_ZOOM, VideoTransitionKind.parse("WHIP_ZOOM"))
        assertEquals(VideoTransitionKind.WHIP_ZOOM, VideoTransitionKind.parse("whip"))
        assertEquals(VideoTransitionKind.WHIP_ZOOM, VideoTransitionKind.parse("zoom_whip"))
        assertEquals(VideoTransitionKind.WHIP_ZOOM, VideoTransitionKind.parse("whip_pan"))
        assertEquals("漏光溶镜", VideoTransitionKind.LIGHT_LEAK_CUT.labelZh)
        assertEquals(VideoTransitionKind.LIGHT_LEAK_CUT, VideoTransitionKind.parse("LIGHT_LEAK_CUT"))
        assertEquals(VideoTransitionKind.LIGHT_LEAK_CUT, VideoTransitionKind.parse("light_leak"))
        assertEquals(VideoTransitionKind.LIGHT_LEAK_CUT, VideoTransitionKind.parse("leak"))
        assertEquals(VideoTransitionKind.LIGHT_LEAK_CUT, VideoTransitionKind.parse("leak_cut"))
        assertEquals("几何快门", VideoTransitionKind.SHUTTER_WIPE.labelZh)
        assertEquals(VideoTransitionKind.SHUTTER_WIPE, VideoTransitionKind.parse("SHUTTER_WIPE"))
        assertEquals(VideoTransitionKind.SHUTTER_WIPE, VideoTransitionKind.parse("shutter"))
        assertEquals(VideoTransitionKind.SHUTTER_WIPE, VideoTransitionKind.parse("iris"))
        assertEquals(VideoTransitionKind.SHUTTER_WIPE, VideoTransitionKind.parse("aperture"))
        assertEquals(VideoTransitionKind.CROSSFADE, VideoTransitionKind.parse("unknown_cut"))

        assertEquals(MotionEasing.EASE_OUT_EXPO, MotionEasing.parse("EASE_OUT_EXPO"))
        assertEquals(MotionEasing.EASE_OUT_EXPO, MotionEasing.parse("expo"))
        assertEquals(0f, MotionEasing.EASE_OUT_EXPO.evaluate(0f), 0.0001f)
        assertEquals(1f, MotionEasing.EASE_OUT_EXPO.evaluate(1f), 0.0001f)
        assertEquals(1f, MotionEasing.EASE_OUT_EXPO.evaluate(2f), 0.0001f)
        assertEquals(1f - 2f.pow(-5f), MotionEasing.EASE_OUT_EXPO.evaluate(0.5f), 0.0001f)
        assertEquals(0.75f, MotionEasing.EASE_OUT_EXPO.evaluate(0.2f), 0.0001f)
        assertTrue(
            MotionEasing.EASE_OUT_EXPO.evaluate(0.25f) > MotionEasing.EASE_OUT_CUBIC.evaluate(0.25f),
            "Ease-out-expo should snap faster than ease-out-cubic",
        )
    }

    @Test
    fun swissContrastPaletteRulesAndWarmColorRedlines() {
        assertEquals(0xFFF4EEE5.toInt(), VideoEditorialPalette.PAPER_CONTRAST.canvas)
        assertEquals(0xFF161311.toInt(), VideoEditorialPalette.PAPER_CONTRAST.textPrimary)
        assertEquals(0xFF0E0D0C.toInt(), VideoEditorialPalette.OBSIDIAN_CONTRAST.canvas)
        assertEquals(0xFFF8F4EE.toInt(), VideoEditorialPalette.OBSIDIAN_CONTRAST.textPrimary)

        val darkTheme = VideoThemePalette.colorsFor(VideoVisualTheme.WARM_DARK)
        assertFalse(VideoEditorialPalette.isLightCanvas(darkTheme))
        assertEquals(VideoEditorialPalette.PAPER_CONTRAST, VideoEditorialPalette.contrastFor(darkTheme))
        val paperTheme = VideoThemePalette.colorsFor(VideoVisualTheme.WARM_PAPER)
        assertTrue(VideoEditorialPalette.isLightCanvas(paperTheme))
        assertEquals(VideoEditorialPalette.OBSIDIAN_CONTRAST, VideoEditorialPalette.contrastFor(paperTheme))

        val quote = VideoSlideSpec(layout = VideoSlideLayout.QUOTE, title = "收束", body = "金句")
        val timeline = VideoSlideSpec(layout = VideoSlideLayout.TIMELINE_STEPS, title = "步骤", bullets = listOf("一"))
        val kpi = VideoSlideSpec(layout = VideoSlideLayout.KPI_HERO, title = "数字")
        assertTrue(VideoEditorialPalette.usesContrastPalette(quote, slideIndex = 2, slideCount = 4, hasFullBleedPhoto = false))
        assertTrue(VideoEditorialPalette.usesContrastPalette(timeline, slideIndex = 1, slideCount = 4, hasFullBleedPhoto = false))
        assertFalse(VideoEditorialPalette.usesContrastPalette(timeline, slideIndex = 2, slideCount = 4, hasFullBleedPhoto = false))
        assertFalse(VideoEditorialPalette.usesContrastPalette(timeline, slideIndex = 1, slideCount = 2, hasFullBleedPhoto = false))
        assertFalse(VideoEditorialPalette.usesContrastPalette(quote, slideIndex = 2, slideCount = 4, hasFullBleedPhoto = true))
        assertFalse(VideoEditorialPalette.usesContrastPalette(kpi, slideIndex = 1, slideCount = 4, hasFullBleedPhoto = false))

        val banned = Regex("""Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""", RegexOption.IGNORE_CASE)
        for (palette in listOf(VideoEditorialPalette.PAPER_CONTRAST, VideoEditorialPalette.OBSIDIAN_CONTRAST)) {
            val colors = listOf(
                palette.canvas, palette.surface, palette.surfaceAlt, palette.border,
                palette.textPrimary, palette.textSecondary, palette.accent, palette.subtitleBg, palette.subtitleText,
            )
            assertTrue(colors.none { ((it ushr 16) and 0xFF) == 0 && ((it ushr 8) and 0xFF) == 0 && (it and 0xFF) == 0 })
            assertTrue(colors.none { ((it ushr 16) and 0xFF) == 255 && ((it ushr 8) and 0xFF) == 255 && (it and 0xFF) == 255 })
        }
        for (name in listOf("MotionSceneDsl.kt", "VideoSlideCanvasRenderer.kt", "VideoDirectorPrompt.kt", "VideoStudioChatTools.kt")) {
            val text = File(videoMainDir(), name).readText()
            assertFalse(banned.containsMatchIn(text), "Banned pure black/white literal in $name")
        }

        val rendererSource = File(videoMainDir(), "VideoSlideCanvasRenderer.kt").readText()
        assertTrue(rendererSource.contains("BitmapShader"))
        assertTrue(rendererSource.contains("Typeface.SERIF"))
        assertTrue(rendererSource.contains("drawFilmGrain"))
        assertTrue(rendererSource.contains("drawRegistrationCrosshairs"))
        assertTrue(rendererSource.contains("drawGlassCard"))
        assertTrue(rendererSource.contains("VideoTransitionKind.WIPE_UP"))
        assertTrue(rendererSource.contains("VideoTransitionKind.PUSH_LEFT"))
        assertTrue(rendererSource.contains("MotionEasing.EASE_OUT_EXPO"))
        assertFalse(rendererSource.contains("ABEL MOTION"), "PPT brand header shell must be removed")
        assertFalse(rendererSource.contains("%02d / %02d"), "PPT page header shell must be removed")
    }

    @Test
    fun sampleStoryboardV3UsesThreeTrackLayoutsAndCrispTransitions() {
        val sample = VideoStudioChatTools.createSampleStoryboard(videoId = "vid_v3_demo")
        assertEquals(
            listOf(
                VideoSlideLayout.KPI_HERO,
                VideoSlideLayout.TIMELINE_STEPS,
                VideoSlideLayout.HTML_CANVAS,
                VideoSlideLayout.QUOTE,
            ),
            sample.slides.map { it.layout },
        )
        assertEquals(
            listOf(
                VideoTransitionKind.CROSSFADE,
                VideoTransitionKind.WIPE_UP,
                VideoTransitionKind.PUSH_LEFT,
                VideoTransitionKind.WIPE_UP,
            ),
            sample.slides.map { it.transition },
        )
        assertEquals(3.6, sample.slides[0].heroNumber)
        assertEquals("×", sample.slides[0].heroUnit)
        assertTrue(VideoStoryboardPolicy.validate(sample) is VideoValidationResult.Valid)
        val report = VideoLayoutInspector.inspect(sample)
        assertTrue(report.readyToRender, "issues=${report.issues}")
        assertEquals(100, report.qualityScore, "issues=${report.issues}")
        assertTrue(report.issues.isEmpty(), "issues=${report.issues}")
    }

    @Test
    fun directorGuidePromotesThreeTrackTransitionsAndExamplesUseThem() {
        assertTrue(VideoDirectorPrompt.DIRECTOR_RULES.any { it.contains("三轨") })
        assertTrue(VideoDirectorPrompt.DIRECTOR_RULES.any { it.contains("WIPE_UP") && it.contains("PUSH_LEFT") })
        @Suppress("UNCHECKED_CAST")
        for (style in VideoDirectorStyle.entries) {
            val guide = VideoDirectorPrompt.buildGuide(style, VideoAspectRatio.PORTRAIT_9_16)
            val transitions = guide["available_transitions"] as List<String>
            assertTrue(
                transitions.containsAll(listOf("WIPE_UP", "PUSH_LEFT", "CROSSFADE", "SLIDE_UP", "ZOOM_DISSOLVE")),
                "transitions=$transitions",
            )
            assertTrue(transitions.indexOf("WIPE_UP") < transitions.indexOf("CROSSFADE"))
            assertTrue(transitions.indexOf("PUSH_LEFT") < transitions.indexOf("CROSSFADE"))

            val req = VideoDirectorPrompt.exampleStoryboardRequest(style, VideoAspectRatio.PORTRAIT_9_16)
            assertTrue(req.slides.any { it.transition == VideoTransitionKind.WIPE_UP }, "$style missing WIPE_UP")
            assertTrue(req.slides.any { it.transition == VideoTransitionKind.PUSH_LEFT }, "$style missing PUSH_LEFT")
            val report = VideoLayoutInspector.inspect(req)
            assertTrue(report.readyToRender && report.issues.isEmpty(), "$style issues=${report.issues}")

            val example = guide["example_storyboard"] as Map<String, Any?>
            val exampleSlides = example["slides"] as List<Map<String, Any?>>
            assertTrue(exampleSlides.any { it["transition"] == "WIPE_UP" }, "$style map missing WIPE_UP")
            assertTrue(exampleSlides.any { it["transition"] == "PUSH_LEFT" }, "$style map missing PUSH_LEFT")
        }
    }

    private fun videoMainDir(): File =
        sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app/video"),
            File("app/src/main/kotlin/org/mobileagent/v2/app/video"),
        ).first(File::isDirectory)
}