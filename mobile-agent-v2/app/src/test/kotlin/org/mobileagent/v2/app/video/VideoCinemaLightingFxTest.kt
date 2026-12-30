package org.mobileagent.v2.app.video

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * JVM-only contract tests for the VIDEO-CINEMA-FX pipeline: lighting rigs / looks / camera shot presets,
 * pure color-grade matrices, overlay FX enums + bass shake clamping, the 4 new transitions, the new HTML
 * scene templates (sanitizer-safe, bounded, no clocks / randomness / external resources) and source-level
 * wiring contracts for the renderer + offscreen WebView bridge.
 */
class VideoCinemaLightingFxTest {

    @Test
    fun lightRigsAndLookPresetsParseWithAliases() {
        assertEquals(6, CinematicLightRig.entries.size)
        assertEquals(6, CinematicLightRig.entries.map { it.wireName }.toSet().size)
        for (rig in CinematicLightRig.entries) {
            assertEquals(rig, CinematicLightRig.parse(rig.wireName))
            assertEquals(rig, CinematicLightRig.parse("  ${rig.wireName.uppercase()}  "))
            assertTrue(rig.labelZh.isNotBlank())
            assertFalse(rig.wireName.contains(" "))
        }
        assertEquals(CinematicLightRig.STUDIO_RIM, CinematicLightRig.parse(null))
        assertEquals(CinematicLightRig.STUDIO_RIM, CinematicLightRig.parse(""))
        assertEquals(CinematicLightRig.STUDIO_RIM, CinematicLightRig.parse("not_a_rig"))
        assertEquals(CinematicLightRig.GOD_RAYS, CinematicLightRig.parse("rays"))
        assertEquals(CinematicLightRig.GOD_RAYS, CinematicLightRig.parse("tyndall"))
        assertEquals(CinematicLightRig.WINDOW_GOBO, CinematicLightRig.parse("gobo"))
        assertEquals(CinematicLightRig.ANAMORPHIC_FLARE, CinematicLightRig.parse("lens_flare"))
        assertEquals(CinematicLightRig.GOLDEN_BACKLIGHT, CinematicLightRig.parse("golden"))
        assertEquals(CinematicLightRig.CANDLE_NOIR, CinematicLightRig.parse("candlelight"))

        assertEquals(4, CinematicLookPreset.entries.size)
        for (look in CinematicLookPreset.entries) {
            assertEquals(look, CinematicLookPreset.parse(look.wireName))
            assertEquals(look, CinematicLookPreset.parse(look.wireName.uppercase()))
            assertTrue(look.labelZh.isNotBlank())
        }
        assertEquals(CinematicLookPreset.ABEL_WARM_FILM, CinematicLookPreset.parse(null))
        assertEquals(CinematicLookPreset.ABEL_WARM_FILM, CinematicLookPreset.parse(""))
        assertEquals(CinematicLookPreset.ABEL_WARM_FILM, CinematicLookPreset.parse("unknown_look"))
        assertEquals(CinematicLookPreset.TEAL_AMBER_CINEMA, CinematicLookPreset.parse("teal"))
        assertEquals(CinematicLookPreset.GOLDEN_HOUR, CinematicLookPreset.parse("sunset"))
        assertEquals(CinematicLookPreset.NOIR_SILVER, CinematicLookPreset.parse("mono"))
    }

    @Test
    fun cameraShotPresetsParseAndUnknownIsNull() {
        assertEquals(6, CameraShotPreset.entries.size)
        for (preset in CameraShotPreset.entries) {
            assertEquals(preset, CameraShotPreset.parse(preset.wireName))
            assertEquals(preset, CameraShotPreset.parse("  ${preset.wireName.uppercase()} "))
            assertTrue(preset.labelZh.isNotBlank())
        }
        assertEquals(CameraShotPreset.DOLLY_IN, CameraShotPreset.parse("dolly"))
        assertEquals(CameraShotPreset.DOLLY_IN, CameraShotPreset.parse("push_in"))
        assertEquals(CameraShotPreset.PULL_BACK_REVEAL, CameraShotPreset.parse("reveal"))
        assertEquals(CameraShotPreset.TRUCK_PAN, CameraShotPreset.parse("track"))
        assertEquals(CameraShotPreset.HANDHELD_BREATHE, CameraShotPreset.parse("breathe"))
        assertEquals(CameraShotPreset.RACK_FOCUS, CameraShotPreset.parse("rack"))
        assertEquals(CameraShotPreset.DUTCH_SETTLE, CameraShotPreset.parse("tilt"))
        assertNull(CameraShotPreset.parse(null))
        assertNull(CameraShotPreset.parse(""))
        assertNull(CameraShotPreset.parse("unknown_shot"))
    }

    @Test
    fun sceneCameraRigShotPresetDefaultsAndClamps() {
        assertNull(SceneCameraRig().shotPreset)
        assertNull(SceneCameraRig(shotPreset = "   ").clamped().shotPreset)
        assertEquals("dolly_in", SceneCameraRig(shotPreset = "  dolly_in  ").clamped().shotPreset)
        val preset = CameraShotPreset.parse(SceneCameraRig(shotPreset = "dutch_settle").clamped().shotPreset)
        assertEquals(CameraShotPreset.DUTCH_SETTLE, preset)
        assertEquals(1.25f, SceneCameraRig(zoomFrom = 99f).clamped().zoomFrom, 0.0001f)
    }

    @Test
    fun cameraFrameSanitizedClampsAllDimensions() {
        val wild = CameraFrameTransform(
            scale = 9f,
            panX = 9_999f,
            panY = -9_999f,
            rotationDeg = 88f,
            parallaxBackScale = 5f,
            parallaxForeShiftX = 9_999f,
            parallaxForeShiftY = -9_999f,
        )
        val s = wild.sanitized(1_000f, 500f)
        assertEquals(1.35f, s.scale, 0.0001f)
        assertEquals(80f, s.panX, 0.01f)
        assertEquals(-40f, s.panY, 0.01f)
        assertEquals(4.5f, s.rotationDeg, 0.001f)
        assertEquals(1.12f, s.parallaxBackScale, 0.0001f)
        assertEquals(60f, s.parallaxForeShiftX, 0.01f)
        assertEquals(-30f, s.parallaxForeShiftY, 0.01f)

        val low = CameraFrameTransform(
            scale = 0.1f,
            panX = -9_999f,
            panY = 9_999f,
            rotationDeg = -88f,
            parallaxBackScale = 0.2f,
            parallaxForeShiftX = -9_999f,
            parallaxForeShiftY = 9_999f,
        ).sanitized(1_000f, 500f)
        assertEquals(0.85f, low.scale, 0.0001f)
        assertEquals(-80f, low.panX, 0.01f)
        assertEquals(40f, low.panY, 0.01f)
        assertEquals(-4.5f, low.rotationDeg, 0.001f)
        assertEquals(1f, low.parallaxBackScale, 0.0001f)

        val nan = CameraFrameTransform(
            scale = Float.NaN,
            panX = Float.NaN,
            panY = Float.NaN,
            rotationDeg = Float.NaN,
            parallaxBackScale = Float.NaN,
            parallaxForeShiftX = Float.NaN,
            parallaxForeShiftY = Float.NaN,
        ).sanitized(0f, -1f)
        assertEquals(1f, nan.scale, 0.0001f)
        assertEquals(0f, nan.panX, 0.0001f)
        assertEquals(0f, nan.panY, 0.0001f)
        assertEquals(0f, nan.rotationDeg, 0.0001f)
        assertEquals(1f, nan.parallaxBackScale, 0.0001f)
        assertEquals(0f, nan.parallaxForeShiftX, 0.0001f)
        assertEquals(0f, nan.parallaxForeShiftY, 0.0001f)

        val defaults = CameraFrameTransform()
        assertEquals(1f, defaults.scale, 0.0001f)
        assertEquals(0f, defaults.panX, 0.0001f)
        assertEquals(0f, defaults.panY, 0.0001f)
        assertEquals(0f, defaults.rotationDeg, 0.0001f)
        assertEquals(1f, defaults.parallaxBackScale, 0.0001f)
        assertEquals(0f, defaults.parallaxForeShiftX, 0.0001f)
        assertEquals(0f, defaults.parallaxForeShiftY, 0.0001f)
    }

    @Test
    fun colorMatrixGradingIsFiniteAndWarm() {
        for (look in CinematicLookPreset.entries) {
            val matrix = CinematicLightingEngine.buildColorMatrixValues(look)
            assertEquals(20, matrix.size, "$look matrix size")
            assertTrue(matrix.all { it.isFinite() }, "$look has non-finite matrix entries")
            // Alpha row stays identity: [0, 0, 0, 1, 0]
            assertEquals(0f, matrix[15], 0.0001f)
            assertEquals(0f, matrix[16], 0.0001f)
            assertEquals(0f, matrix[17], 0.0001f)
            assertEquals(1f, matrix[18], 0.0001f)
            assertEquals(0f, matrix[19], 0.0001f)
        }

        fun apply(matrix: FloatArray, r: Float, g: Float, b: Float): FloatArray {
            val out = FloatArray(3)
            out[0] = matrix[0] * r + matrix[1] * g + matrix[2] * b + matrix[4]
            out[1] = matrix[5] * r + matrix[6] * g + matrix[7] * b + matrix[9]
            out[2] = matrix[10] * r + matrix[11] * g + matrix[12] * b + matrix[14]
            return out
        }

        val warm = CinematicLightingEngine.buildColorMatrixValues(CinematicLookPreset.ABEL_WARM_FILM)
        val black = apply(warm, 0f, 0f, 0f)
        assertTrue(black.all { it > 0f && it < 12f }, "warm black is lifted, never pure black: ${black.toList()}")
        assertTrue(black[0] > black[2], "warm black leans terracotta: ${black.toList()}")
        val white = apply(warm, 255f, 255f, 255f)
        assertTrue(white.all { it in 215f..254f }, "highlight roll-off must not clip pure white: ${white.toList()}")
        assertTrue(white[0] > white[2], "warm white leans ivory: ${white.toList()}")
        val mid = apply(warm, 128f, 128f, 128f)
        assertTrue(mid.all { it in 100f..160f }, "midtone stays in range: ${mid.toList()}")
        assertTrue(mid[0] > mid[2], "midtone leans warm: ${mid.toList()}")

        val noir = CinematicLightingEngine.buildColorMatrixValues(CinematicLookPreset.NOIR_SILVER)
        for (row in 0 until 3) {
            val sum = noir[row * 5] + noir[row * 5 + 1] + noir[row * 5 + 2]
            assertEquals(0.94f, sum, 0.02f, "noir row $row weight sum")
        }
        val noirGray = apply(noir, 128f, 128f, 128f)
        assertTrue(
            abs(noirGray[0] - noirGray[1]) <= 3.5f && abs(noirGray[1] - noirGray[2]) <= 3.5f,
            "noir gray should read as warm silver: ${noirGray.toList()}",
        )
        val noirBlack = apply(noir, 0f, 0f, 0f)
        assertTrue(noirBlack.all { it > 0f && it < 12f }, "noir black is lifted: ${noirBlack.toList()}")
        val noirWhite = apply(noir, 255f, 255f, 255f)
        assertTrue(noirWhite.all { it in 215f..254f }, "noir white rolls off: ${noirWhite.toList()}")

        val teal = CinematicLightingEngine.buildColorMatrixValues(CinematicLookPreset.TEAL_AMBER_CINEMA)
        val tealBlack = apply(teal, 0f, 0f, 0f)
        assertTrue(tealBlack[2] >= tealBlack[0], "teal shadows lean cool: ${tealBlack.toList()}")
        val tealWhite = apply(teal, 255f, 255f, 255f)
        assertTrue(tealWhite[0] > tealWhite[2], "teal-amber highlights lean amber: ${tealWhite.toList()}")
        assertTrue(tealWhite.all { it in 200f..254f }, "teal highlights roll off: ${tealWhite.toList()}")

        val golden = CinematicLightingEngine.buildColorMatrixValues(CinematicLookPreset.GOLDEN_HOUR)
        val goldenWhite = apply(golden, 255f, 255f, 255f)
        assertTrue(goldenWhite[0] > goldenWhite[2] + 20f, "golden hour highlights lean amber: ${goldenWhite.toList()}")
        assertTrue(goldenWhite.all { it in 200f..254f }, "golden hour white rolls off: ${goldenWhite.toList()}")
    }

    @Test
    fun filmStyleBibleDefaultsAndDpPromptFragment() {
        val bible = FilmStyleBible()
        assertEquals(CinematicLookPreset.ABEL_WARM_FILM, bible.look)
        assertEquals(CinematicLightRig.STUDIO_RIM, bible.lightRig)
        assertFalse(bible.letterboxEnabled)
        assertTrue(bible.animatedGrain)
        assertEquals(0.8f, bible.outroFadeSec, 0.0001f)
        assertEquals(0.78f, bible.keyLightSide, 0.0001f)

        val fragment = bible.dpPromptFragment()
        assertTrue(fragment.isNotBlank())
        assertTrue(fragment.contains("warm film grade"), fragment)
        assertTrue(fragment.contains("studio key light"), fragment)
        assertTrue(fragment.contains("camera right"), fragment)
        assertTrue(fragment.contains("film grain"), fragment)
        assertFalse(fragment.contains("2.39:1"), fragment)

        val cinematic = FilmStyleBible(
            look = CinematicLookPreset.NOIR_SILVER,
            lightRig = CinematicLightRig.GOD_RAYS,
            letterboxEnabled = true,
            animatedGrain = false,
            keyLightSide = 0.2f,
        ).dpPromptFragment()
        assertTrue(cinematic.contains("silver-gelatin"), cinematic)
        assertTrue(cinematic.contains("god rays"), cinematic)
        assertTrue(cinematic.contains("camera left"), cinematic)
        assertTrue(cinematic.contains("2.39:1"), cinematic)
        assertTrue(cinematic.contains("clean digital plate"), cinematic)

        for (look in CinematicLookPreset.entries) {
            for (rig in CinematicLightRig.entries) {
                val text = FilmStyleBible(look = look, lightRig = rig).dpPromptFragment()
                assertTrue(text.startsWith("Cinematic still"), text)
                assertTrue(text.contains("no text overlay"), text)
                assertTrue(text.length in 80..400, "fragment length=${text.length}")
            }
        }

        val spec = SlideCinemaSpec()
        assertNull(spec.lightRig)
        assertNull(spec.look)
        assertNull(spec.shotPreset)
        assertEquals(VideoOverlayFx.NONE, spec.overlayFx)
        assertEquals(VideoTitleFx.NONE, spec.titleFx)
        assertEquals(0.5f, spec.focalX, 0.0001f)
        assertEquals(0.42f, spec.focalY, 0.0001f)
        assertNull(spec.letterbox)
    }

    @Test
    fun cameraFrameSolverIsDeterministicAndBounded() {
        val rig = SceneCameraRig()
        for (preset in CameraShotPreset.entries) {
            val first = CinematicLightingEngine.evaluateCameraFrame(preset, rig, 0.5f, 0.25f, 1080, 1920, 0.5f, 0.42f)
            val second = CinematicLightingEngine.evaluateCameraFrame(preset, rig, 0.5f, 0.25f, 1080, 1920, 0.5f, 0.42f)
            assertEquals(first, second, "deterministic $preset")
            assertFrameBounded(preset, first, 1080f, 1920f)
            for (p in listOf(-1f, 0f, 0.33f, 1f, 2f, Float.NaN)) {
                val t = CinematicLightingEngine.evaluateCameraFrame(preset, rig, p, 0.4f, 1080, 1920, 0.5f, 0.42f)
                assertFrameBounded(preset, t, 1080f, 1920f)
            }
            for (g in listOf(-0.5f, 0f, 1f, 3f, Float.NaN)) {
                val t = CinematicLightingEngine.evaluateCameraFrame(preset, rig, 0.6f, g, 720, 1280, Float.NaN, Float.NaN)
                assertFrameBounded(preset, t, 720f, 1280f)
            }
        }

        val dollyStart = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.DOLLY_IN, rig, 0f, 0f, 1080, 1920, 0.5f, 0.42f)
        val dollyEnd = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.DOLLY_IN, rig, 1f, 0f, 1080, 1920, 0.5f, 0.42f)
        assertTrue(dollyEnd.scale > dollyStart.scale, "dolly in pushes toward the subject")
        assertTrue(dollyEnd.parallaxBackScale >= dollyStart.parallaxBackScale, "dolly in grows the back plane")

        val pullStart = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.PULL_BACK_REVEAL, rig, 0f, 0f, 1080, 1920, 0.5f, 0.42f)
        val pullEnd = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.PULL_BACK_REVEAL, rig, 1f, 0f, 1080, 1920, 0.5f, 0.42f)
        assertTrue(pullStart.scale > pullEnd.scale, "pull back reveal eases out from close-up")

        val truckStart = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.TRUCK_PAN, rig, 0f, 0f, 1080, 1920, 0.5f, 0.42f)
        val truckEnd = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.TRUCK_PAN, rig, 1f, 0f, 1080, 1920, 0.5f, 0.42f)
        assertTrue(truckEnd.panX < truckStart.panX, "truck pan sweeps across the scene")

        val dutchStart = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.DUTCH_SETTLE, rig, 0.02f, 0f, 1080, 1920, 0.5f, 0.42f)
        val dutchEnd = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.DUTCH_SETTLE, rig, 1f, 0f, 1080, 1920, 0.5f, 0.42f)
        assertTrue(abs(dutchStart.rotationDeg) > 1f, "dutch settle enters tilted: ${dutchStart.rotationDeg}")
        assertTrue(abs(dutchEnd.rotationDeg) < 0.6f, "dutch settle levels out: ${dutchEnd.rotationDeg}")

        val handheldA = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.HANDHELD_BREATHE, rig, 0.2f, 0.1f, 1080, 1920, 0.5f, 0.42f)
        val handheldB = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.HANDHELD_BREATHE, rig, 0.2f, 0.4f, 1080, 1920, 0.5f, 0.42f)
        assertTrue(handheldA != handheldB, "handheld breathe varies with global progress")

        val rackA = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.RACK_FOCUS, rig, 0f, 0f, 1080, 1920, 0.5f, 0.42f)
        val rackB = CinematicLightingEngine.evaluateCameraFrame(CameraShotPreset.RACK_FOCUS, rig, 1f, 0f, 1080, 1920, 0.5f, 0.42f)
        assertTrue(rackA.parallaxBackScale > rackB.parallaxBackScale, "rack focus settles the back plane")

        val frames = CameraShotPreset.entries.map {
            CinematicLightingEngine.evaluateCameraFrame(it, rig, 0.37f, 0.2f, 1080, 1920, 0.5f, 0.42f)
        }
        assertTrue(frames.toSet().size >= 5, "shot presets should read as distinct moves: $frames")
    }

    private fun assertFrameBounded(preset: CameraShotPreset, frame: CameraFrameTransform, width: Float, height: Float) {
        assertTrue(frame.scale.isFinite() && frame.scale in 0.85f..1.35f, "$preset scale=${frame.scale}")
        assertTrue(frame.panX.isFinite() && abs(frame.panX) <= width * 0.08f + 0.01f, "$preset panX=${frame.panX}")
        assertTrue(frame.panY.isFinite() && abs(frame.panY) <= height * 0.08f + 0.01f, "$preset panY=${frame.panY}")
        assertTrue(frame.rotationDeg.isFinite() && abs(frame.rotationDeg) <= 4.5f + 0.01f, "$preset rotation=${frame.rotationDeg}")
        assertTrue(
            frame.parallaxBackScale.isFinite() && frame.parallaxBackScale in 1f..1.12f,
            "$preset backScale=${frame.parallaxBackScale}",
        )
        assertTrue(
            frame.parallaxForeShiftX.isFinite() && abs(frame.parallaxForeShiftX) <= width * 0.06f + 0.01f,
            "$preset foreX=${frame.parallaxForeShiftX}",
        )
        assertTrue(
            frame.parallaxForeShiftY.isFinite() && abs(frame.parallaxForeShiftY) <= height * 0.06f + 0.01f,
            "$preset foreY=${frame.parallaxForeShiftY}",
        )
    }

    @Test
    fun overlayFxAndTitleFxParseWithAliases() {
        assertEquals(8, VideoOverlayFx.entries.size)
        for (fx in VideoOverlayFx.entries) {
            assertEquals(fx, VideoOverlayFx.parse(fx.wireName))
            assertEquals(fx, VideoOverlayFx.parse(fx.wireName.uppercase()))
            assertTrue(fx.labelZh.isNotBlank())
            assertTrue(fx.wireName == fx.wireName.lowercase())
        }
        assertEquals(VideoOverlayFx.NONE, VideoOverlayFx.parse(null))
        assertEquals(VideoOverlayFx.NONE, VideoOverlayFx.parse(""))
        assertEquals(VideoOverlayFx.NONE, VideoOverlayFx.parse("not_an_fx"))
        assertEquals(VideoOverlayFx.WARM_BOKEH, VideoOverlayFx.parse("bokeh"))
        assertEquals(VideoOverlayFx.LIGHT_LEAK, VideoOverlayFx.parse("leak"))
        assertEquals(VideoOverlayFx.FILM_GRAIN_8MM, VideoOverlayFx.parse("8mm"))
        assertEquals(VideoOverlayFx.FILM_GRAIN_8MM, VideoOverlayFx.parse("grain"))
        assertEquals(VideoOverlayFx.BASS_PULSE, VideoOverlayFx.parse("beat"))
        assertEquals(VideoOverlayFx.GLITCH_ACCENT, VideoOverlayFx.parse("chromatic"))
        assertEquals(VideoOverlayFx.SNOW_PETALS, VideoOverlayFx.parse("dust"))
        assertEquals(VideoOverlayFx.SPEED_LINES, VideoOverlayFx.parse("speed"))

        assertEquals(5, VideoTitleFx.entries.size)
        for (fx in VideoTitleFx.entries) {
            assertEquals(fx, VideoTitleFx.parse(fx.wireName))
            assertTrue(fx.labelZh.isNotBlank())
        }
        assertEquals(VideoTitleFx.NONE, VideoTitleFx.parse(null))
        assertEquals(VideoTitleFx.NONE, VideoTitleFx.parse("unknown_title_fx"))
        assertEquals(VideoTitleFx.SHIMMER, VideoTitleFx.parse("sweep"))
        assertEquals(VideoTitleFx.WAVE_POP, VideoTitleFx.parse("wave"))
        assertEquals(VideoTitleFx.TYPEWRITER, VideoTitleFx.parse("type"))
        assertEquals(VideoTitleFx.NEON_HALATION, VideoTitleFx.parse("glow"))
    }

    @Test
    fun bassShakeOffsetIsClampedAndLimitedToBassPulse() {
        for (fx in VideoOverlayFx.entries) {
            if (fx == VideoOverlayFx.BASS_PULSE) continue
            for (p in listOf(0f, 0.25f, 0.5f, 1f, -1f, Float.NaN)) {
                val (x, y) = VideoOverlayFxRenderer.computeBassShakeOffset(fx, 0.9f, p)
                assertEquals(0f, x, 0f, "$fx x@$p")
                assertEquals(0f, y, 0f, "$fx y@$p")
            }
        }
        for (p in listOf(-1f, 0f, 0.13f, 0.5f, 0.87f, 1f, 2f)) {
            val (x, y) = VideoOverlayFxRenderer.computeBassShakeOffset(VideoOverlayFx.BASS_PULSE, 99f, p)
            assertTrue(x.isFinite() && y.isFinite())
            assertTrue(abs(x) <= 6f + 0.0001f, "x=$x @$p")
            assertTrue(abs(y) <= 6f + 0.0001f, "y=$y @$p")
        }
        assertEquals(0f, VideoOverlayFxRenderer.computeBassShakeOffset(VideoOverlayFx.BASS_PULSE, 0f, 0.3f).first, 0f)
        assertEquals(0f, VideoOverlayFxRenderer.computeBassShakeOffset(VideoOverlayFx.BASS_PULSE, 0.0001f, 0.3f).second, 0f)
        val nanRms = VideoOverlayFxRenderer.computeBassShakeOffset(VideoOverlayFx.BASS_PULSE, Float.NaN, 0.3f)
        assertEquals(0f, nanRms.first, 0f)
        assertEquals(0f, nanRms.second, 0f)
        // Deterministic + monotonic amplitude in rms
        val soft = VideoOverlayFxRenderer.computeBassShakeOffset(VideoOverlayFx.BASS_PULSE, 0.25f, 0.21f)
        val loud = VideoOverlayFxRenderer.computeBassShakeOffset(VideoOverlayFx.BASS_PULSE, 1.0f, 0.21f)
        assertEquals(soft, VideoOverlayFxRenderer.computeBassShakeOffset(VideoOverlayFx.BASS_PULSE, 0.25f, 0.21f))
        assertTrue(abs(loud.first) >= abs(soft.first) - 0.0001f)
        val nanP = VideoOverlayFxRenderer.computeBassShakeOffset(VideoOverlayFx.BASS_PULSE, 0.8f, Float.NaN)
        assertTrue(nanP.first.isFinite() && nanP.second.isFinite())
    }

    @Test
    fun cinemaTemplatesAreSanitizerSafeAndDeterministic() {
        assertEquals(5, HtmlSceneTemplates.ALL_TEMPLATE_IDS.size)
        assertEquals(5, HtmlSceneTemplates.ALL_TEMPLATE_IDS.toSet().size)
        val banned = Regex("""Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""", RegexOption.IGNORE_CASE)
        val templates = linkedMapOf(
            "kinetic_editorial_demo" to HtmlSceneTemplates.buildKineticEditorialDemoHtml(),
            "cinema_title_card" to HtmlSceneTemplates.buildCinemaTitleCardHtml(),
            "glass_3d_metrics" to HtmlSceneTemplates.buildGlass3dMetricsHtml(),
            "film_gallery_reel" to HtmlSceneTemplates.buildFilmGalleryReelHtml(),
            "audio_pulse_spectrum" to HtmlSceneTemplates.buildAudioPulseSpectrumHtml(),
        )
        assertEquals(HtmlSceneTemplates.ALL_TEMPLATE_IDS, templates.keys.toList())
        for ((id, html) in templates) {
            val result = HtmlSceneSanitizer.sanitize(html)
            assertTrue(result is HtmlSanitizeResult.Safe, "$id rejected: ${(result as? HtmlSanitizeResult.Rejected)?.reason}")
            val bytes = html.toByteArray(Charsets.UTF_8).size
            assertTrue(bytes in 1..HtmlSceneSanitizer.MAX_HTML_BYTES, "$id bytes=$bytes")
            assertTrue(html.contains("__renderAt"), "$id missing __renderAt")
            assertFalse(html.contains("Math.random"), "$id uses Math.random")
            assertFalse(html.contains("Date.now"), "$id uses Date.now")
            assertFalse(html.contains("requestAnimationFrame"), "$id uses requestAnimationFrame")
            assertFalse(html.contains("fetch("), "$id uses fetch")
            assertFalse(banned.containsMatchIn(html), "$id has pure black/white literal")
            val external = html.replace("http://www.w3.org/2000/svg", "")
            assertFalse(
                Regex("""(?:https?|file|content)://""", RegexOption.IGNORE_CASE).containsMatchIn(external),
                "$id references external scheme",
            )
            assertEquals(html, HtmlSceneTemplates.templateById(id))
        }
        // film_gallery_reel consumes injected photo assets, audio_pulse_spectrum consumes audioRms
        assertTrue(templates.getValue("film_gallery_reel").contains("__assets"))
        assertTrue(templates.getValue("film_gallery_reel").contains("data:image/"))
        assertTrue(templates.getValue("audio_pulse_spectrum").contains("audioRms"))

        // Alias table + unknown ids
        assertEquals(templates.getValue("kinetic_editorial_demo"), HtmlSceneTemplates.templateById("demo"))
        assertEquals(templates.getValue("cinema_title_card"), HtmlSceneTemplates.templateById(" CINEMA "))
        assertEquals(templates.getValue("cinema_title_card"), HtmlSceneTemplates.templateById("title_card"))
        assertEquals(templates.getValue("glass_3d_metrics"), HtmlSceneTemplates.templateById("glass"))
        assertEquals(templates.getValue("glass_3d_metrics"), HtmlSceneTemplates.templateById("3d_metrics"))
        assertEquals(templates.getValue("film_gallery_reel"), HtmlSceneTemplates.templateById("gallery"))
        assertEquals(templates.getValue("film_gallery_reel"), HtmlSceneTemplates.templateById("reel"))
        assertEquals(templates.getValue("audio_pulse_spectrum"), HtmlSceneTemplates.templateById("spectrum"))
        assertEquals(templates.getValue("audio_pulse_spectrum"), HtmlSceneTemplates.templateById("audio"))
        assertNull(HtmlSceneTemplates.templateById("missing_template"))
        assertNull(HtmlSceneTemplates.templateById(""))
    }

    @Test
    fun rendererSourceWiresCinemaPipelineAndPreservesLegacyContracts() {
        val src = File(videoMainDir(), "VideoSlideCanvasRenderer.kt").readText()
        val expectedTokens = listOf(
            // Backward-compatible constructor additions (all defaulted)
            "htmlFrameProvider: HtmlFrameProvider? = null",
            "filmStyleBible: FilmStyleBible = FilmStyleBible()",
            "slideCinemaSpecs: Map<Int, SlideCinemaSpec> = emptyMap()",
            "audioRmsProvider: ((slideIndex: Int, slideProgress: Float) -> Float)? = null",
            "videoClipFrameProvider: ((slideIndex: Int, slideProgress: Float) -> Bitmap?)? = null",
            // Cinematic lighting engine wiring
            "CinematicLightingEngine.buildColorFilter(",
            "CinematicLightingEngine.evaluateCameraFrame(",
            "CinematicLightingEngine.drawBackLighting(",
            "CinematicLightingEngine.drawForeLightingAndOptics(",
            "CinematicLightingEngine.drawLetterboxBars(",
            "CinematicLightingEngine.drawRimHighlightRect(",
            // Overlay FX + title FX wiring
            "VideoOverlayFxRenderer.drawOverlayFx(",
            "VideoOverlayFxRenderer.drawTitleFx(",
            "VideoOverlayFxRenderer.computeBassShakeOffset(",
            // Parallax layers + animated grain
            "parallaxBackScale",
            "parallaxForeShiftX",
            "parallaxForeShiftY",
            "NOISE_TILE_SIZE",
            "animatedGrain",
            "outroFadeSec",
            // Adjacent HTML_CANVAS last-frame cache
            "cachedPrevSlideIndex",
            "cachedPrevBitmap",
            // Storyboard contact sheet + poster cover
            "fun renderPreviewStripPng(outputFile: File): Boolean",
            "fun savePosterCoverPng(outputFile: File): Boolean",
            "posterCoverMode",
            // 4 new transitions actually rendered
            "VideoTransitionKind.WARM_FLASH",
            "VideoTransitionKind.WHIP_ZOOM",
            "VideoTransitionKind.LIGHT_LEAK_CUT",
            "VideoTransitionKind.SHUTTER_WIPE",
            // Legacy contracts
            "renderSlideFrame(slideIndex, html, localTimeSec, slideProgress)",
            "slideProgress.coerceIn(0f, 1f) * slide.durationMs / 1000.0",
            "VideoSlideLayout.HTML_CANVAS -> drawTitleLayout",
            "canvas.drawBitmap(htmlFrame",
            "drawMagazineChrome(canvas, slideIndex, pad, globalProgress)",
            "drawFloatingSubtitle(canvas, activeText, pad, subtitleY, contentWidth, chunkAlpha)",
            "BitmapShader",
            "Typeface.SERIF",
            "drawFilmGrain",
            "drawRegistrationCrosshairs",
            "drawGlassCard",
            "VideoTransitionKind.WIPE_UP",
            "VideoTransitionKind.PUSH_LEFT",
            "MotionEasing.EASE_OUT_EXPO",
        )
        for (token in expectedTokens) {
            assertTrue(src.contains(token), "VideoSlideCanvasRenderer.kt missing token: $token")
        }
        assertFalse(src.contains("ABEL MOTION"), "PPT brand header shell must be removed")
        assertFalse(src.contains("%02d / %02d"), "PPT page header shell must be removed")
        assertBannedFree(src, "VideoSlideCanvasRenderer.kt")
        assertFalse(src.contains("addJavascript" + "Interface("), "JS bridge must never be exposed")
    }

    @Test
    fun offscreenRendererSourceInjectsAssetsAndAudioRmsWithinSandbox() {
        val src = File(videoMainDir(), "OffscreenWebViewFrameRenderer.kt").readText()
        val expectedTokens = listOf(
            "interface HtmlFrameProvider : AutoCloseable",
            "fun renderSlideFrame(",
            "audioRms: Float",
            "assetDataUris: Map<String, String>",
            "window.__assets",
            "window.__renderAt",
            "data:image/",
            "MAX_ASSET_DATA_URI_BYTES",
            "512",
            "audioRms",
            // Sandbox hardening that must survive the injection change
            "WebView.enableSlowWholeDocumentDraw()",
            "setLayerType(View.LAYER_TYPE_SOFTWARE, null)",
            "View.MeasureSpec.EXACTLY",
            "javaScriptEnabled = true",
            "allowFileAccess = false",
            "allowContentAccess = false",
            "domStorageEnabled = false",
            "databaseEnabled = false",
            "blockNetworkLoads = true",
            "blockNetworkImage = true",
            "shouldInterceptRequest",
            "403",
            "loadDataWithBaseURL(null, sanitizedHtml, \"text/html\", \"UTF-8\", null)",
            "evaluateJavascript(script",
            "3_000L",
            "500L",
            "value.contains(\"OK\")",
            "allowNextMainDocLoad",
            "compareAndSet(true, false)",
            "slice(0,40)",
            "emergencyStopBus.isKilled()",
            "frames_ok=",
            "view.stopLoading()",
            "view.webChromeClient = null",
            "view.removeAllViews()",
            "view.destroy()",
            "bitmap.recycle()",
        )
        for (token in expectedTokens) {
            assertTrue(src.contains(token), "OffscreenWebViewFrameRenderer.kt missing token: $token")
        }
        assertBannedFree(src, "OffscreenWebViewFrameRenderer.kt")
        assertFalse(src.contains("addJavascript" + "Interface("), "WebView JS interface is forbidden")
    }

    @Test
    fun cinemaPipelineSourcesStayWarmPaletteAndZeroExternalLinks() {
        val banned = Regex("""Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""", RegexOption.IGNORE_CASE)
        val files = listOf(
            "CinematicLightingEngine.kt",
            "VideoOverlayFxRenderer.kt",
            "MotionSceneDsl.kt",
            "VideoSlideCanvasRenderer.kt",
            "OffscreenWebViewFrameRenderer.kt",
            "HtmlSceneTemplates.kt",
            "VideoStudioModels.kt",
            "AndroidNativeVideoRenderer.kt",
            "VideoDirectorPrompt.kt",
            "VideoStudioChatTools.kt",
            "HtmlSceneSanitizer.kt",
        )
        for (name in files) {
            val text = File(videoMainDir(), name).readText()
            assertFalse(banned.containsMatchIn(text), "Banned pure black/white literal in $name")
            assertFalse(text.contains("addJavascript" + "Interface("), "addJavascriptInterface in $name")
            assertNotNull(text)
        }
        val engine = File(videoMainDir(), "CinematicLightingEngine.kt").readText()
        for (token in listOf(
            "fun buildColorMatrixValues(",
            "fun buildColorFilter(",
            "fun evaluateCameraFrame(",
            "fun drawBackLighting(",
            "fun drawForeLightingAndOptics(",
            "fun drawLetterboxBars(",
            "fun drawRimHighlightRect(",
        )) {
            assertTrue(engine.contains(token), "CinematicLightingEngine.kt missing $token")
        }
        val overlay = File(videoMainDir(), "VideoOverlayFxRenderer.kt").readText()
        for (token in listOf(
            "fun computeBassShakeOffset(",
            "fun drawOverlayFx(",
            "fun drawTitleFx(",
        )) {
            assertTrue(overlay.contains(token), "VideoOverlayFxRenderer.kt missing $token")
        }
        val templates = File(videoMainDir(), "HtmlSceneTemplates.kt").readText()
        for (token in listOf(
            "fun templateById(id: String): String?",
            "fun buildCinemaTitleCardHtml()",
            "fun buildGlass3dMetricsHtml()",
            "fun buildFilmGalleryReelHtml()",
            "fun buildAudioPulseSpectrumHtml()",
        )) {
            assertTrue(templates.contains(token), "HtmlSceneTemplates.kt missing $token")
        }
    }

    private fun assertBannedFree(text: String, fileName: String) {
        val banned = Regex("""Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""", RegexOption.IGNORE_CASE)
        assertFalse(banned.containsMatchIn(text), "Banned pure black/white literal in $fileName")
    }

    private fun videoMainDir(): File =
        sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app/video"),
            File("app/src/main/kotlin/org/mobileagent/v2/app/video"),
        ).first(File::isDirectory)
}