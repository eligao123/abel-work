package org.mobileagent.v2.app.video

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Cinematic key/fill/rim light rigs rendered deterministically on top of Abel's warm editorial backdrop.
 * `NONE` is an additive natural-light opt-out for self-luminous HTML_CANVAS scenes; the legacy six-rig
 * `entries` list stays stable for existing storyboard/tooling contracts.
 * Warm obsidian / warm ivory / warm terracotta palette only — never pure black or pure white.
 */
sealed class CinematicLightRig(val wireName: String, val labelZh: String) {
    data object STUDIO_RIM : CinematicLightRig("studio_rim", "演播室轮廓光")
    data object GOD_RAYS : CinematicLightRig("god_rays", "丁达尔体积光")
    data object WINDOW_GOBO : CinematicLightRig("window_gobo", "午后窗影")
    data object ANAMORPHIC_FLARE : CinematicLightRig("anamorphic_flare", "宽银幕光晕")
    data object GOLDEN_BACKLIGHT : CinematicLightRig("golden_backlight", "黄金逆光")
    data object CANDLE_NOIR : CinematicLightRig("candle_noir", "暗调塑形")
    data object NONE : CinematicLightRig("none", "自然光")

    companion object {
        /** Legacy six cinematic rigs; `NONE` is handled separately as an additive natural-light opt-out. */
        val entries: List<CinematicLightRig>
            get() = listOf(
                STUDIO_RIM,
                GOD_RAYS,
                WINDOW_GOBO,
                ANAMORPHIC_FLARE,
                GOLDEN_BACKLIGHT,
                CANDLE_NOIR,
            )

        /** Full rig set including the natural-light opt-out for prompt/tool listings. */
        val all: List<CinematicLightRig>
            get() = entries + NONE

        fun parse(raw: String?): CinematicLightRig = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "none", "off", "natural", "clean" -> NONE
            "god_rays", "god", "rays", "tyndall" -> GOD_RAYS
            "window_gobo", "gobo", "window" -> WINDOW_GOBO
            "anamorphic_flare", "anamorphic", "flare", "lens_flare" -> ANAMORPHIC_FLARE
            "golden_backlight", "golden", "backlight", "golden_backlight_rig" -> GOLDEN_BACKLIGHT
            "candle_noir", "candle", "candlelight", "noir" -> CANDLE_NOIR
            "studio_rim", "studio", "rim", "", null -> STUDIO_RIM
            else -> STUDIO_RIM
        }
    }
}

/** Color-grade looks; `buildColorMatrixValues` is pure Kotlin so it can be unit-tested on the JVM. */
enum class CinematicLookPreset(val wireName: String, val labelZh: String) {
    ABEL_WARM_FILM("abel_warm_film", "暖调胶片"),
    TEAL_AMBER_CINEMA("teal_amber_cinema", "青橙电影"),
    GOLDEN_HOUR("golden_hour", "黄金落日"),
    NOIR_SILVER("noir_silver", "银盐黑白");

    companion object {
        fun parse(raw: String?): CinematicLookPreset = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "teal_amber_cinema", "teal_amber", "teal_orange", "abel_teal_orange", "teal" -> TEAL_AMBER_CINEMA
            "golden_hour", "golden", "abel_golden_sunset", "sunset" -> GOLDEN_HOUR
            "noir_silver", "noir", "silver", "abel_silver_mono", "mono", "bw" -> NOIR_SILVER
            "abel_warm_film", "warm_film", "abel", "warm", "", null -> ABEL_WARM_FILM
            else -> ABEL_WARM_FILM
        }
    }
}

/** Six deterministic virtual camera moves layered on top of the base 2.5D rig. */
enum class CameraShotPreset(val wireName: String, val labelZh: String) {
    DOLLY_IN("dolly_in", "缓推聚焦"),
    PULL_BACK_REVEAL("pull_back_reveal", "拉镜揭晓"),
    TRUCK_PAN("truck_pan", "横移跟拍"),
    HANDHELD_BREATHE("handheld_breathe", "手持呼吸"),
    RACK_FOCUS("rack_focus", "拉焦锐化"),
    DUTCH_SETTLE("dutch_settle", "微倾回正");

    companion object {
        fun parse(raw: String?): CameraShotPreset? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "dolly_in", "dolly", "push_in" -> DOLLY_IN
            "pull_back_reveal", "pull_back", "reveal", "pull" -> PULL_BACK_REVEAL
            "truck_pan", "truck", "pan", "track" -> TRUCK_PAN
            "handheld_breathe", "handheld", "breathe" -> HANDHELD_BREATHE
            "rack_focus", "rack", "focus" -> RACK_FOCUS
            "dutch_settle", "dutch", "dutch_tilt", "tilt" -> DUTCH_SETTLE
            else -> null
        }
    }
}

/** Fully-evaluated, already clamped camera transform for one frame. */
data class CameraFrameTransform(
    val scale: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val rotationDeg: Float = 0f,
    val parallaxBackScale: Float = 1f,
    val parallaxForeShiftX: Float = 0f,
    val parallaxForeShiftY: Float = 0f,
) {
    fun sanitized(widthPx: Float, heightPx: Float): CameraFrameTransform {
        val w = widthPx.takeIf { it.isFinite() && it > 0f } ?: 1f
        val h = heightPx.takeIf { it.isFinite() && it > 0f } ?: 1f
        return CameraFrameTransform(
            scale = scale.takeIf { it.isFinite() }?.coerceIn(0.85f, 1.35f) ?: 1f,
            panX = panX.takeIf { it.isFinite() }?.coerceIn(-w * 0.08f, w * 0.08f) ?: 0f,
            panY = panY.takeIf { it.isFinite() }?.coerceIn(-h * 0.08f, h * 0.08f) ?: 0f,
            rotationDeg = rotationDeg.takeIf { it.isFinite() }?.coerceIn(-4.5f, 4.5f) ?: 0f,
            parallaxBackScale = parallaxBackScale.takeIf { it.isFinite() }?.coerceIn(1f, 1.12f) ?: 1f,
            parallaxForeShiftX = parallaxForeShiftX.takeIf { it.isFinite() }?.coerceIn(-w * 0.06f, w * 0.06f) ?: 0f,
            parallaxForeShiftY = parallaxForeShiftY.takeIf { it.isFinite() }?.coerceIn(-h * 0.06f, h * 0.06f) ?: 0f,
        )
    }
}

/**
 * Video-wide film style bible: one grade, one light rig, one grain / letterbox / outro language
 * shared by native frames, HTML canvas scenes and cloud DP prompt fragments.
 */
data class FilmStyleBible(
    val look: CinematicLookPreset = CinematicLookPreset.ABEL_WARM_FILM,
    val lightRig: CinematicLightRig = CinematicLightRig.STUDIO_RIM,
    val letterboxEnabled: Boolean = false,
    val animatedGrain: Boolean = true,
    val outroFadeSec: Float = 0.8f,
    val keyLightSide: Float = 0.78f,
) {
    /** Short English cinematographer prompt shared by cloud image / video generation to keep one look. */
    fun dpPromptFragment(): String {
        val lookText = when (look) {
            CinematicLookPreset.ABEL_WARM_FILM -> "warm film grade with gentle highlight halation"
            CinematicLookPreset.TEAL_AMBER_CINEMA -> "cinematic teal shadows and amber highlights"
            CinematicLookPreset.GOLDEN_HOUR -> "golden hour amber warmth with soft highlight roll-off"
            CinematicLookPreset.NOIR_SILVER -> "silver-gelatin monochrome with warm silver tint"
        }
        val rigText = when (lightRig) {
            CinematicLightRig.STUDIO_RIM -> "soft studio key light with fine rim light"
            CinematicLightRig.GOD_RAYS -> "volumetric god rays through gentle haze with dust motes"
            CinematicLightRig.WINDOW_GOBO -> "drifting afternoon window gobo shadows"
            CinematicLightRig.ANAMORPHIC_FLARE -> "anamorphic horizontal lens flare with soft bokeh rings"
            CinematicLightRig.GOLDEN_BACKLIGHT -> "golden hour backlight with warm rim glow"
            CinematicLightRig.CANDLE_NOIR -> "low-key candlelight chiaroscuro with soft falloff"
            CinematicLightRig.NONE -> "clean natural ambient light with no added optical overlay"
        }
        val sideText = if (keyLightSide.isFinite() && keyLightSide < 0.5f) {
            "key light from camera left"
        } else {
            "key light from camera right"
        }
        val frameText = if (letterboxEnabled) "2.39:1 anamorphic letterbox framing" else "clean full-frame framing"
        val grainText = if (animatedGrain) "fine 35mm film grain" else "clean digital plate"
        return "Cinematic still, $lookText, $rigText, $sideText, $frameText, $grainText, " +
            "warm obsidian and ivory eye-care palette, no text overlay."
    }
}

/** Per-slide cinematic override; every field falls back to the [FilmStyleBible] when null. */
data class SlideCinemaSpec(
    val lightRig: CinematicLightRig? = null,
    val look: CinematicLookPreset? = null,
    val shotPreset: CameraShotPreset? = null,
    val overlayFx: VideoOverlayFx = VideoOverlayFx.NONE,
    val titleFx: VideoTitleFx = VideoTitleFx.NONE,
    val focalX: Float = 0.5f,
    val focalY: Float = 0.42f,
    val letterbox: Boolean? = null,
)

/**
 * Deterministic film-lighting engine: back light wash, foreground optics (Tyndall beams + in-beam dust,
 * drifting window gobo, key + rim, terracotta halation, anamorphic silk streak + bokeh, candle chiaroscuro),
 * warm-obsidian 2.39:1 letterbox bars and rim highlights. Pure Canvas math, no randomness / clocks.
 */
object CinematicLightingEngine {
    val WARM_OBSIDIAN = 0xFF0E0D0C.toInt()
    val WARM_IVORY = 0xFFF8F4EE.toInt()
    val WARM_TERRACOTTA = 0xFFE48462.toInt()
    val WARM_PAPER = 0xFFF4EEE5.toInt()
    val WARM_GOLD = 0xFFE7B37A.toInt()
    val WARM_PEACH = 0xFFF7D2B2.toInt()

    /**
     * 20-value 4x5 Android color matrix for [look]. Pure Kotlin: black stays warm-lifted (never pure black),
     * white rolls off into warm ivory (never clipped pure white), and all rows are finite.
     */
    fun buildColorMatrixValues(look: CinematicLookPreset): FloatArray = when (look) {
        CinematicLookPreset.ABEL_WARM_FILM -> floatArrayOf(
            0.93f, 0.02f, 0.00f, 0f, 6f,
            0.02f, 0.91f, 0.02f, 0f, 4f,
            0.00f, 0.03f, 0.86f, 0f, 2f,
            0f, 0f, 0f, 1f, 0f,
        )
        CinematicLookPreset.TEAL_AMBER_CINEMA -> floatArrayOf(
            0.95f, 0.03f, -0.02f, 0f, 2f,
            -0.01f, 0.94f, 0.03f, 0f, 5f,
            -0.02f, 0.06f, 0.88f, 0f, 5f,
            0f, 0f, 0f, 1f, 0f,
        )
        CinematicLookPreset.GOLDEN_HOUR -> floatArrayOf(
            0.90f, 0.06f, 0.00f, 0f, 7f,
            0.03f, 0.90f, 0.02f, 0f, 5f,
            0.00f, 0.04f, 0.80f, 0f, 2f,
            0f, 0f, 0f, 1f, 0f,
        )
        CinematicLookPreset.NOIR_SILVER -> floatArrayOf(
            0.32f, 0.53f, 0.09f, 0f, 6f,
            0.25f, 0.57f, 0.12f, 0f, 5f,
            0.21f, 0.56f, 0.17f, 0f, 3f,
            0f, 0f, 0f, 1f, 0f,
        )
    }

    fun buildColorFilter(look: CinematicLookPreset): ColorMatrixColorFilter =
        ColorMatrixColorFilter(buildColorMatrixValues(look))

    /**
     * Deterministic camera-frame solver. `baseRig` supplies the author zoom / pan bounds; the shot preset
     * layers its own move (dolly, reveal pull-back, truck pan, handheld breathe, rack focus, dutch settle)
     * and returns clamped scale / pan / rotation plus the back / mid / fore parallax layers.
     */
    fun evaluateCameraFrame(
        preset: CameraShotPreset,
        baseRig: SceneCameraRig,
        slideProgress: Float,
        globalProgress: Float,
        widthPx: Int,
        heightPx: Int,
        focalX: Float,
        focalY: Float,
    ): CameraFrameTransform {
        val p = clamp01(slideProgress)
        val g = clamp01(globalProgress)
        val w = widthPx.coerceAtLeast(1).toFloat()
        val h = heightPx.coerceAtLeast(1).toFloat()
        val fx = if (focalX.isFinite()) focalX.coerceIn(0f, 1f) else 0.5f
        val fy = if (focalY.isFinite()) focalY.coerceIn(0f, 1f) else 0.42f
        val rig = baseRig.clamped()
        val eased = MotionEasing.EASE_IN_OUT_CUBIC.evaluate(p)
        val baseZoom = (rig.zoomFrom + (rig.zoomTo - rig.zoomFrom) * eased).coerceIn(0.85f, 1.25f)
        val basePanX = (rig.panXFrom + (rig.panXTo - rig.panXFrom) * eased) * (w / 1_000f)
        val basePanY = (rig.panYFrom + (rig.panYTo - rig.panYFrom) * eased) * (h / 1_000f)
        val driftX = (0.5f - fx) * w
        val driftY = (0.5f - fy) * h
        val raw = when (preset) {
            CameraShotPreset.DOLLY_IN -> {
                val e = MotionEasing.EASE_OUT_CUBIC.evaluate(p)
                CameraFrameTransform(
                    scale = baseZoom.coerceAtLeast(1f) * (1f + 0.14f * e),
                    panX = basePanX + driftX * 0.05f * e,
                    panY = basePanY + driftY * 0.04f * e,
                    rotationDeg = 0f,
                    parallaxBackScale = 1f + 0.035f * e,
                    parallaxForeShiftX = driftX * 0.03f * e,
                    parallaxForeShiftY = driftY * 0.025f * e,
                )
            }
            CameraShotPreset.PULL_BACK_REVEAL -> {
                val e = MotionEasing.EASE_OUT_EXPO.evaluate(p)
                val open = 1f - e
                CameraFrameTransform(
                    scale = 1f + (baseZoom - 1f) * 0.5f + 0.18f * open,
                    panX = basePanX + driftX * 0.06f * open,
                    panY = basePanY + driftY * 0.05f * open,
                    rotationDeg = 0f,
                    parallaxBackScale = 1.02f + 0.05f * open,
                    parallaxForeShiftX = -driftX * 0.04f * open,
                    parallaxForeShiftY = -driftY * 0.03f * open,
                )
            }
            CameraShotPreset.TRUCK_PAN -> {
                val sweep = eased * 2f - 1f
                CameraFrameTransform(
                    scale = 1.04f + 0.05f * baseZoom,
                    panX = basePanX - sweep * w * 0.055f,
                    panY = basePanY,
                    rotationDeg = sweep * 0.6f,
                    parallaxBackScale = 1.03f,
                    parallaxForeShiftX = sweep * w * 0.018f,
                    parallaxForeShiftY = 0f,
                )
            }
            CameraShotPreset.HANDHELD_BREATHE -> {
                val phase = (p * 6.0 * PI + g * 2.0 * PI).toFloat()
                val swayX = sin(phase * 0.5f + 0.7f) * 0.005f
                val breathY = sin(phase) * 0.004f
                val rot = sin(phase * 0.75f + 1.3f) * 0.55f
                CameraFrameTransform(
                    scale = 1.02f + 0.012f * sin(phase * 0.5f),
                    panX = basePanX + swayX * w,
                    panY = basePanY + breathY * h,
                    rotationDeg = rot,
                    parallaxBackScale = 1.02f,
                    parallaxForeShiftX = swayX * w * 0.8f,
                    parallaxForeShiftY = breathY * h * 0.8f,
                )
            }
            CameraShotPreset.RACK_FOCUS -> {
                val e = MotionEasing.EASE_OUT_EXPO.evaluate((p / 0.72f).coerceIn(0f, 1f))
                CameraFrameTransform(
                    scale = 1.07f - 0.05f * e + (baseZoom - 1f),
                    panX = basePanX + driftX * 0.03f,
                    panY = basePanY + driftY * 0.02f,
                    rotationDeg = 0f,
                    parallaxBackScale = 1.055f - 0.055f * e,
                    parallaxForeShiftX = (1f - e) * w * 0.008f,
                    parallaxForeShiftY = 0f,
                )
            }
            CameraShotPreset.DUTCH_SETTLE -> {
                val e = MotionEasing.EASE_OUT_EXPO.evaluate(p)
                CameraFrameTransform(
                    scale = 1.03f + 0.02f * (baseZoom - 1f),
                    panX = basePanX,
                    panY = basePanY + driftY * 0.02f,
                    rotationDeg = -4.2f * (1f - e),
                    parallaxBackScale = 1.03f,
                    parallaxForeShiftX = driftX * 0.02f,
                    parallaxForeShiftY = 0f,
                )
            }
        }
        return raw.sanitized(w, h)
    }

    /**
     * Back light wash behind the subject: studio key bloom, god-ray haze, window daylight pool,
     * anamorphic bloom, golden-hour sun wash or candle-darkened periphery.
     */
    fun drawBackLighting(
        canvas: Canvas,
        rig: CinematicLightRig,
        keyLightSide: Float,
        widthPx: Int,
        heightPx: Int,
        slideProgress: Float,
        globalProgress: Float,
        audioRms: Float,
        palette: VideoThemeColors,
    ) {
        if (rig == CinematicLightRig.NONE) return
        val w = widthPx.coerceAtLeast(1).toFloat()
        val h = heightPx.coerceAtLeast(1).toFloat()
        val p = clamp01(slideProgress)
        val g = clamp01(globalProgress)
        val rms = clamp01(audioRms)
        val side = if (keyLightSide.isFinite()) keyLightSide.coerceIn(0f, 1f) else 0.78f
        val minDim = min(w, h)
        val maxDim = maxOf(w, h)
        val beacon = sin((g * 2.0 * PI + p * 1.4).toFloat())
        val pulse = (1f + rms * 0.12f + beacon * 0.03f).coerceIn(0.9f, 1.2f)
        val lightX = w * side
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        when (rig) {
            CinematicLightRig.NONE -> Unit
            CinematicLightRig.STUDIO_RIM -> {
                paint.shader = RadialGradient(
                    lightX, h * 0.04f, maxDim * 0.95f * pulse,
                    intArrayOf(withAlpha(0xFFF3DFCB.toInt(), 0x4A), withAlpha(palette.accent, 0x26), withAlpha(palette.canvas, 0x00)),
                    floatArrayOf(0f, 0.42f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.shader = RadialGradient(
                    w * (1f - side), h * 0.94f, maxDim * 0.55f,
                    intArrayOf(withAlpha(palette.accent, 0x20), withAlpha(palette.canvas, 0x00)),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
            }
            CinematicLightRig.GOD_RAYS -> {
                val hazeAlpha = (0x52 + (rms * 0x1A).toInt()).coerceIn(0, 0xFF)
                paint.shader = RadialGradient(
                    lightX, -h * 0.05f, maxDim * 0.88f * pulse,
                    intArrayOf(withAlpha(WARM_GOLD, hazeAlpha), withAlpha(WARM_TERRACOTTA, 0x22), withAlpha(palette.canvas, 0x00)),
                    floatArrayOf(0f, 0.4f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.shader = LinearGradient(
                    0f, h * 0.55f, 0f, h,
                    intArrayOf(withAlpha(WARM_GOLD, 0x00), withAlpha(WARM_GOLD, 0x16)),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, h * 0.55f, w, h, paint)
            }
            CinematicLightRig.WINDOW_GOBO -> {
                paint.shader = RadialGradient(
                    w * (1f - side * 0.65f), h * 0.62f, maxDim * 0.92f,
                    intArrayOf(withAlpha(WARM_PAPER, 0x3A), withAlpha(WARM_PEACH, 0x1E), withAlpha(palette.canvas, 0x00)),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.shader = LinearGradient(
                    0f, 0f, w, 0f,
                    intArrayOf(withAlpha(WARM_GOLD, 0x14), withAlpha(WARM_GOLD, 0x00), withAlpha(palette.surfaceAlt, 0x22)),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
            }
            CinematicLightRig.ANAMORPHIC_FLARE -> {
                val cy = h * 0.30f
                paint.shader = RadialGradient(
                    lightX, cy, maxDim * 0.55f * pulse,
                    intArrayOf(withAlpha(0xFFF4D8BC.toInt(), 0x44), withAlpha(WARM_TERRACOTTA, 0x22), withAlpha(palette.canvas, 0x00)),
                    floatArrayOf(0f, 0.4f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.shader = LinearGradient(
                    0f, cy - h * 0.10f, 0f, cy + h * 0.10f,
                    intArrayOf(withAlpha(WARM_GOLD, 0x00), withAlpha(WARM_GOLD, 0x30), withAlpha(WARM_GOLD, 0x00)),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, cy - h * 0.10f, w, cy + h * 0.10f, paint)
            }
            CinematicLightRig.GOLDEN_BACKLIGHT -> {
                val sunX = w * (0.15f + side * 0.7f)
                val sunY = h * 0.30f
                paint.shader = RadialGradient(
                    sunX, sunY, maxDim * 0.95f * pulse,
                    intArrayOf(withAlpha(0xFFFFD9A8.toInt(), 0x5C), withAlpha(WARM_TERRACOTTA, 0x30), withAlpha(palette.canvas, 0x00)),
                    floatArrayOf(0f, 0.36f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.shader = LinearGradient(
                    0f, h * 0.45f, 0f, h,
                    intArrayOf(withAlpha(WARM_GOLD, 0x00), withAlpha(0xFFD9A06F.toInt(), 0x28)),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, h * 0.45f, w, h, paint)
            }
            CinematicLightRig.CANDLE_NOIR -> {
                val poolX = w * (0.2f + side * 0.5f)
                val poolY = h * 0.74f
                paint.shader = RadialGradient(
                    poolX, poolY, minDim * 0.78f * pulse,
                    intArrayOf(withAlpha(WARM_GOLD, 0x3A), withAlpha(WARM_TERRACOTTA, 0x1C), withAlpha(palette.canvas, 0x00)),
                    floatArrayOf(0f, 0.46f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.shader = RadialGradient(
                    w * 0.5f, h * 0.5f, maxDim * 0.78f,
                    intArrayOf(withAlpha(WARM_OBSIDIAN, 0x00), withAlpha(WARM_OBSIDIAN, 0x4C), withAlpha(WARM_OBSIDIAN, 0xB0)),
                    floatArrayOf(0f, 0.62f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
            }
        }
    }

    /**
     * Foreground optics: directional key + rim, Tyndall shafts with dust that only lights inside beams,
     * drifting window gobo panes, 35mm terracotta halation, anamorphic silk streak + bokeh rings and
     * candle chiaroscuro — plus gentle audioRms breathing.
     */
    fun drawForeLightingAndOptics(
        canvas: Canvas,
        rig: CinematicLightRig,
        keyLightSide: Float,
        widthPx: Int,
        heightPx: Int,
        slideProgress: Float,
        globalProgress: Float,
        audioRms: Float,
        palette: VideoThemeColors,
        intensityScale: Float = 1f,
    ) {
        if (rig == CinematicLightRig.NONE) return
        val intensity = if (intensityScale.isFinite()) intensityScale.coerceIn(0f, 1f) else 1f
        if (intensity <= 0.005f) return
        val w = widthPx.coerceAtLeast(1).toFloat()
        val h = heightPx.coerceAtLeast(1).toFloat()
        val p = clamp01(slideProgress)
        val g = clamp01(globalProgress)
        val rms = clamp01(audioRms)
        val side = if (keyLightSide.isFinite()) keyLightSide.coerceIn(0f, 1f) else 0.78f
        val minDim = min(w, h)
        val maxDim = maxOf(w, h)
        val lightX = w * side
        val pulse = 1f + rms * 0.14f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        when (rig) {
            CinematicLightRig.NONE -> Unit
            CinematicLightRig.STUDIO_RIM -> {
                drawDirectionalKey(canvas, paint, lightX, w, h, side, palette, pulse, intensity)
                drawHalation(canvas, paint, w * side, h * 0.42f, minDim * 0.30f, 0x30, pulse, intensity)
                // fine rim light hugging the top edge on the key side
                paint.shader = LinearGradient(
                    if (side < 0.5f) 0f else w, 0f,
                    if (side < 0.5f) w * 0.55f else w * 0.45f, h * 0.16f,
                    intArrayOf(
                        withAlpha(WARM_IVORY, scaleAlpha(0x58, intensity)),
                        withAlpha(WARM_GOLD, scaleAlpha(0x22, intensity)),
                        withAlpha(WARM_GOLD, scaleAlpha(0x00, intensity)),
                    ),
                    floatArrayOf(0f, 0.42f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h * 0.16f, paint)
            }
            CinematicLightRig.GOD_RAYS -> {
                drawGodRays(canvas, paint, linePaint, lightX, w, h, p, g, rms, palette, pulse, intensity)
                drawHalation(canvas, paint, lightX, h * 0.06f, minDim * 0.34f, 0x3A, pulse, intensity)
            }
            CinematicLightRig.WINDOW_GOBO -> {
                drawWindowGobo(canvas, paint, w, h, p, g, side, palette, intensity)
                drawDirectionalKey(canvas, paint, lightX, w, h, side, palette, pulse * 0.84f, intensity)
                drawHalation(canvas, paint, lightX, h * 0.30f, minDim * 0.26f, 0x28, pulse, intensity)
            }
            CinematicLightRig.ANAMORPHIC_FLARE -> {
                val cy = h * 0.30f
                // wide horizontal silk light bar
                paint.shader = LinearGradient(
                    0f, cy - h * 0.022f, 0f, cy + h * 0.022f,
                    intArrayOf(
                        withAlpha(WARM_GOLD, scaleAlpha(0x00, intensity)),
                        withAlpha(WARM_PEACH, scaleAlpha(0x9A, intensity)),
                        withAlpha(WARM_IVORY, scaleAlpha(0xE0, intensity)),
                        withAlpha(WARM_PEACH, scaleAlpha(0x9A, intensity)),
                        withAlpha(WARM_GOLD, scaleAlpha(0x00, intensity)),
                    ),
                    floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, cy - h * 0.022f, w, cy + h * 0.022f, paint)
                paint.shader = LinearGradient(
                    lightX - w * 0.46f, 0f, lightX + w * 0.46f, 0f,
                    intArrayOf(
                        withAlpha(0xFFF4D8BC.toInt(), scaleAlpha(0x00, intensity)),
                        withAlpha(WARM_GOLD, scaleAlpha(0xAA, intensity)),
                        withAlpha(0xFFF6E2CC.toInt(), scaleAlpha(0xE0, intensity)),
                        withAlpha(WARM_GOLD, scaleAlpha(0xAA, intensity)),
                        withAlpha(0xFFF4D8BC.toInt(), scaleAlpha(0x00, intensity)),
                    ),
                    floatArrayOf(0f, 0.34f, 0.5f, 0.66f, 1f),
                    Shader.TileMode.CLAMP,
                )
                val bandH = h * 0.012f * pulse
                canvas.drawRect(lightX - w * 0.46f, cy - bandH, lightX + w * 0.46f, cy + bandH, paint)
                // soft source flare core
                paint.shader = RadialGradient(
                    lightX, cy, minDim * 0.20f * pulse,
                    intArrayOf(
                        withAlpha(WARM_PEACH, scaleAlpha(0xAA, intensity)),
                        withAlpha(WARM_TERRACOTTA, scaleAlpha(0x44, intensity)),
                        withAlpha(WARM_TERRACOTTA, scaleAlpha(0x00, intensity)),
                    ),
                    floatArrayOf(0f, 0.4f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(lightX, cy, minDim * 0.20f * pulse, paint)
                // out-of-focus bokeh rings stepping diagonally
                drawBokehRings(canvas, linePaint, paint, lightX, cy, w, h, pulse, palette, intensity)
                drawHalation(canvas, paint, lightX, cy, minDim * 0.32f, 0x30, pulse, intensity)
            }
            CinematicLightRig.GOLDEN_BACKLIGHT -> {
                val sunX = w * (0.15f + side * 0.7f)
                val sunY = h * 0.30f
                // Soft feathered golden-hour core (no hard sun disc or ray strokes).
                paint.shader = RadialGradient(
                    sunX, sunY, minDim * 0.32f * pulse,
                    intArrayOf(
                        withAlpha(0xFFF8DDB8.toInt(), scaleAlpha(0x9A, intensity)),
                        withAlpha(WARM_GOLD, scaleAlpha(0x4A, intensity)),
                        withAlpha(WARM_TERRACOTTA, scaleAlpha(0x00, intensity)),
                    ),
                    floatArrayOf(0f, 0.42f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(sunX, sunY, minDim * 0.32f * pulse, paint)
                // Layered soft atmospheric plumes: feathered radial halos instead of sharp rays.
                for (i in 0 until 4) {
                    val plumeT = i / 3f
                    val plumeX = sunX + (if (i % 2 == 0) w * 0.10f * plumeT else -w * 0.08f * plumeT)
                    val plumeY = sunY + h * (0.02f + 0.08f * plumeT)
                    val plumeR = minDim * (0.46f + 0.16f * plumeT) * pulse
                    paint.shader = RadialGradient(
                        plumeX, plumeY, plumeR,
                        intArrayOf(
                            withAlpha(WARM_IVORY, scaleAlpha(0x22, intensity)),
                            withAlpha(WARM_GOLD, scaleAlpha(0x12, intensity)),
                            withAlpha(WARM_GOLD, scaleAlpha(0x00, intensity)),
                        ),
                        floatArrayOf(0f, 0.5f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    canvas.drawCircle(plumeX, plumeY, plumeR, paint)
                }
                // Gentle warm atmospheric veil across the upper sky.
                paint.shader = LinearGradient(
                    0f, 0f, 0f, h * 0.72f,
                    intArrayOf(
                        withAlpha(WARM_GOLD, scaleAlpha(0x00, intensity)),
                        withAlpha(0xFFF2D6B4.toInt(), scaleAlpha(0x18, intensity)),
                        withAlpha(WARM_TERRACOTTA, scaleAlpha(0x00, intensity)),
                    ),
                    floatArrayOf(0f, 0.36f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h * 0.72f, paint)
                drawRimEdgeGlow(canvas, paint, w, h, side, palette, intensity)
                drawHalation(canvas, paint, sunX, sunY, minDim * 0.38f, 0x34, pulse, intensity)
            }
            CinematicLightRig.CANDLE_NOIR -> {
                val poolX = w * (0.5f + (side - 0.5f) * 0.24f)
                val flicker = (0.86f + 0.08f * sin((p * 26f + sin(g * 9f) * 1.3f).toFloat()) + rms * 0.08f).coerceIn(0.7f, 1.1f)
                val poolR = minDim * 0.55f * flicker
                // soft chiaroscuro spotlight pool
                canvas.save()
                canvas.scale(1f, 0.72f, poolX, h * 0.62f)
                paint.shader = RadialGradient(
                    poolX, h * 0.62f, poolR,
                    intArrayOf(
                        withAlpha(0xFFF2D3AC.toInt(), scaleAlpha(0x58, intensity)),
                        withAlpha(WARM_GOLD, scaleAlpha(0x26, intensity)),
                        withAlpha(WARM_GOLD, scaleAlpha(0x00, intensity)),
                    ),
                    floatArrayOf(0f, 0.44f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(poolX, h * 0.62f, poolR, paint)
                canvas.restore()
                // candle flame core
                paint.shader = RadialGradient(
                    poolX, h * 0.60f, minDim * 0.075f * flicker,
                    intArrayOf(
                        withAlpha(0xFFFFE6BC.toInt(), scaleAlpha(0xE6, intensity)),
                        withAlpha(WARM_GOLD, scaleAlpha(0x80, intensity)),
                        withAlpha(WARM_TERRACOTTA, scaleAlpha(0x00, intensity)),
                    ),
                    floatArrayOf(0f, 0.38f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(poolX, h * 0.60f, minDim * 0.075f * flicker, paint)
                // heavy warm-obsidian vignette (never flat pure black)
                paint.shader = RadialGradient(
                    w * 0.5f, h * 0.52f, maxDim * 0.72f,
                    intArrayOf(
                        withAlpha(WARM_OBSIDIAN, scaleAlpha(0x00, intensity)),
                        withAlpha(WARM_OBSIDIAN, scaleAlpha(0x44, intensity)),
                        withAlpha(WARM_OBSIDIAN, scaleAlpha(0xB8, intensity)),
                    ),
                    floatArrayOf(0f, 0.58f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(0f, 0f, w, h, paint)
                drawHalation(canvas, paint, poolX, h * 0.60f, minDim * 0.22f, 0x3C, pulse, intensity)
            }
        }
    }

    /**
     * Full settled letterbox matte height in px for Abel's standard frames, matching the `fullBar`
     * used by [drawLetterboxBars] for 16:9 landscape (2.39:1 matte) and 9:16 portrait (12% cap).
     * Pure Kotlin so native V3 stage/chrome/subtitle safe-area math is JVM-testable.
     */
    fun letterboxInsetPx(heightPx: Int, letterboxEnabled: Boolean): Float {
        if (!letterboxEnabled || heightPx <= 0) return 0f
        val h = heightPx.toFloat()
        if (heightPx <= 720) {
            // Standard 16:9 landscape: exact 2.39:1 matte bar for width = h * 16 / 9.
            val landscapeW = h * (16f / 9f)
            return ((h - landscapeW / 2.39f) / 2f).coerceAtLeast(0f)
        }
        // Portrait 9:16: tasteful 12% top/bottom cap.
        return h * 0.12f
    }

    /**
     * Warm-obsidian 2.39:1 cinematic letterbox bars. Landscape frames get exact 2.39:1 matte bars;
     * portrait frames cap at a tasteful 12% top/bottom so vertical scenes stay readable.
     */
    fun drawLetterboxBars(
        canvas: Canvas,
        widthPx: Int,
        heightPx: Int,
        slideProgress: Float,
        enabled: Boolean,
    ) {
        if (!enabled) return
        val w = widthPx.coerceAtLeast(1).toFloat()
        val h = heightPx.coerceAtLeast(1).toFloat()
        val p = clamp01(slideProgress)
        val fullBar = if (w > h) {
            ((h - w / 2.39f) / 2f).coerceAtLeast(0f)
        } else {
            h * 0.12f
        }
        if (fullBar <= 0.5f) return
        val settle = MotionEasing.EASE_OUT_CUBIC.evaluate((p / 0.16f).coerceIn(0f, 1f))
        val barH = fullBar * (0.86f + 0.14f * settle)
        val lipH = min(barH * 0.34f, h * 0.03f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val barColor = withAlpha(WARM_OBSIDIAN, 0xF4)
        // top bar + feathered lip
        paint.shader = null
        paint.color = barColor
        canvas.drawRect(0f, 0f, w, barH, paint)
        paint.shader = LinearGradient(
            0f, barH, 0f, barH + lipH,
            intArrayOf(withAlpha(WARM_OBSIDIAN, 0xAA), withAlpha(WARM_OBSIDIAN, 0x00)),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, barH, w, barH + lipH, paint)
        // bottom bar + feathered lip
        paint.shader = null
        paint.color = barColor
        canvas.drawRect(0f, h - barH, w, h, paint)
        paint.shader = LinearGradient(
            0f, h - barH - lipH, 0f, h - barH,
            intArrayOf(withAlpha(WARM_OBSIDIAN, 0x00), withAlpha(WARM_OBSIDIAN, 0xAA)),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, h - barH - lipH, w, h - barH, paint)
        // hair-thin warm ivory matte edge
        paint.shader = null
        paint.color = withAlpha(WARM_IVORY, 0x28)
        canvas.drawRect(0f, barH, w, barH + 1.6f, paint)
        canvas.drawRect(0f, h - barH - 1.6f, w, h - barH, paint)
    }

    /** Warm rim-light hairline for glass cards / photo frames: bright on the key-light side, fading away from it. */
    fun drawRimHighlightRect(
        canvas: Canvas,
        rect: RectF,
        radiusPx: Float,
        keyLightSide: Float,
        accentColor: Int,
        ivoryColor: Int,
        alpha: Int,
    ) {
        val a = alpha.coerceIn(0, 255)
        if (a <= 0 || rect.width() <= 0f || rect.height() <= 0f) return
        val side = if (keyLightSide.isFinite()) keyLightSide.coerceIn(0f, 1f) else 0.78f
        val radius = radiusPx.coerceAtLeast(0f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val short = min(rect.width(), rect.height())
        // Base hairline bordered by ivory → accent diagonal.
        paint.strokeWidth = maxOf(1.2f, short * 0.0022f)
        paint.shader = LinearGradient(
            rect.left, rect.top, rect.right, rect.bottom,
            intArrayOf(withAlpha(ivoryColor, (a * 0.42f).toInt()), withAlpha(accentColor, (a * 0.18f).toInt())),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRoundRect(rect, radius, radius, paint)
        // Key-side rim edge
        val leftHeavy = side < 0.5f
        val sideStrength = if (leftHeavy) 1f - side else side
        val rimW = (rect.width() * 0.04f).coerceAtLeast(4f) * (0.6f + 0.4f * sideStrength)
        paint.strokeWidth = maxOf(1.6f, short * 0.004f)
        paint.shader = LinearGradient(
            if (leftHeavy) rect.left else rect.right - rimW, 0f,
            if (leftHeavy) rect.left + rimW else rect.right, 0f,
            intArrayOf(
                withAlpha(ivoryColor, (a * 0.9f).toInt()),
                withAlpha(accentColor, (a * 0.35f).toInt()),
                withAlpha(accentColor, 0),
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.shader = null
    }

    private fun drawDirectionalKey(
        canvas: Canvas,
        paint: Paint,
        lightX: Float,
        w: Float,
        h: Float,
        side: Float,
        palette: VideoThemeColors,
        pulse: Float,
        intensity: Float = 1f,
    ) {
        val keyTop = RadialGradient(
            lightX, h * 0.02f, maxOf(w, h) * 0.62f * pulse,
            intArrayOf(
                withAlpha(0xFFF3E2CE.toInt(), scaleAlpha(0x3A, intensity)),
                withAlpha(WARM_GOLD, scaleAlpha(0x18, intensity)),
                withAlpha(palette.canvas, scaleAlpha(0x00, intensity)),
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
        paint.shader = keyTop
        canvas.drawRect(0f, 0f, w, h * 0.62f, paint)
        // low fill bounce from the opposite side
        paint.shader = RadialGradient(
            w * (1f - side), h * 0.96f, maxOf(w, h) * 0.42f,
            intArrayOf(
                withAlpha(palette.accent, scaleAlpha(0x1C, intensity)),
                withAlpha(palette.accent, scaleAlpha(0x00, intensity)),
            ),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, h * 0.52f, w, h, paint)
    }

    private fun drawHalation(
        canvas: Canvas,
        paint: Paint,
        cx: Float,
        cy: Float,
        radius: Float,
        maxAlpha: Int,
        pulse: Float,
        intensity: Float = 1f,
    ) {
        val r = radius.coerceAtLeast(1f) * pulse.coerceIn(0.85f, 1.25f)
        paint.shader = RadialGradient(
            cx, cy, r,
            intArrayOf(
                withAlpha(WARM_TERRACOTTA, scaleAlpha(maxAlpha, intensity)),
                withAlpha(0xFFC97F5C.toInt(), scaleAlpha((maxAlpha * 0.55f).toInt(), intensity)),
                withAlpha(WARM_TERRACOTTA, scaleAlpha(0x00, intensity)),
            ),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, r, paint)
    }

    private fun drawRimEdgeGlow(
        canvas: Canvas,
        paint: Paint,
        w: Float,
        h: Float,
        side: Float,
        palette: VideoThemeColors,
        intensity: Float = 1f,
    ) {
        val leftHeavy = side < 0.5f
        paint.shader = LinearGradient(
            if (leftHeavy) 0f else w, 0f,
            if (leftHeavy) w * 0.36f else w * 0.64f, 0f,
            intArrayOf(
                withAlpha(WARM_IVORY, scaleAlpha(0x48, intensity)),
                withAlpha(palette.accent, scaleAlpha(0x20, intensity)),
                withAlpha(palette.accent, scaleAlpha(0x00, intensity)),
            ),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(if (leftHeavy) 0f else w * 0.64f, 0f, if (leftHeavy) w * 0.36f else w, h, paint)
    }

    private fun drawGodRays(
        canvas: Canvas,
        paint: Paint,
        linePaint: Paint,
        lightX: Float,
        w: Float,
        h: Float,
        p: Float,
        g: Float,
        rms: Float,
        palette: VideoThemeColors,
        pulse: Float,
        intensity: Float = 1f,
    ) {
        val originX = lightX
        val originY = -h * 0.04f
        val beamCount = 6
        val strength = (0.78f + 0.34f * rms + 0.06f * sin((g * 2.0 * PI * 0.5).toFloat())).coerceIn(0.6f, 1.25f)
        val spans = FloatArray(beamCount * 2)
        for (i in 0 until beamCount) {
            val center = (i - (beamCount - 1) * 0.5f) * 0.20f + 0.02f * sin((g * 2.0 * PI + i * 0.8).toFloat())
            val half = 0.052f + 0.016f * ((i * 37) % 5) / 5f
            spans[i * 2] = center - half
            spans[i * 2 + 1] = center + half
            // beam wedge
            val farX = originX + sin(center) * h * 1.45f
            val farY = originY + cos(center) * h * 1.45f
            val a = ((0.10f + 0.05f * ((i * 13) % 4) / 4f) * strength * 255f).toInt().coerceIn(0, 255)
            val path = Path().apply {
                moveTo(originX, originY)
                lineTo(farX - cos(center) * h * 0.09f, farY + sin(center) * h * 0.09f)
                lineTo(farX + cos(center) * h * 0.09f, farY - sin(center) * h * 0.09f)
                close()
            }
            paint.shader = LinearGradient(
                originX, originY, farX, farY,
                intArrayOf(
                    withAlpha(WARM_GOLD, scaleAlpha(a, intensity)),
                    withAlpha(WARM_PEACH, scaleAlpha((a * 0.6f).toInt(), intensity)),
                    withAlpha(WARM_TERRACOTTA, scaleAlpha(0x00, intensity)),
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawPath(path, paint)
        }
        // In-beam dust motes: particles only brighten while inside one of the volumetric shafts.
        val moteCount = 34
        for (i in 0 until moteCount) {
            val s1 = seed(i * 5 + 1)
            val s2 = seed(i * 5 + 2)
            val s3 = seed(i * 5 + 3)
            val t = ((p * (0.55f + 0.4f * s3) + s2) % 1f)
            val angle = (s1 - 0.5f) * 1.12f
            val dist = t * h * 1.10f
            val mx = originX + sin(angle) * dist
            val my = originY + cos(angle) * dist
            if (mx < -w * 0.05f || mx > w * 1.05f || my < 0f || my > h) continue
            var inBeam = false
            for (b in 0 until beamCount) {
                if (angle >= spans[b * 2] && angle <= spans[b * 2 + 1]) {
                    inBeam = true
                    break
                }
            }
            if (!inBeam) continue
            val twinkle = 0.55f + 0.45f * sin((p * 14f + s3 * 9f + i).toFloat())
            val radius = (min(w, h) * (0.0022f + 0.0036f * s2) * (0.7f + 0.5f * twinkle)).coerceAtLeast(0.8f)
            val moteAlpha = ((0.34f + 0.40f * s3) * twinkle * strength * 255f).toInt().coerceIn(0, 255)
            paint.shader = RadialGradient(
                mx, my, radius * 3.2f,
                intArrayOf(
                    withAlpha(WARM_IVORY, scaleAlpha(moteAlpha, intensity)),
                    withAlpha(WARM_GOLD, scaleAlpha((moteAlpha * 0.5f).toInt(), intensity)),
                    withAlpha(WARM_GOLD, scaleAlpha(0x00, intensity)),
                ),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(mx, my, radius * 3.2f, paint)
        }
        // warm sun core at the top edge
        paint.shader = RadialGradient(
            originX, originY + h * 0.02f, min(w, h) * 0.22f * pulse,
            intArrayOf(
                withAlpha(0xFFF7E2C2.toInt(), scaleAlpha(0xAA, intensity)),
                withAlpha(WARM_GOLD, scaleAlpha(0x44, intensity)),
                withAlpha(WARM_GOLD, scaleAlpha(0x00, intensity)),
            ),
            floatArrayOf(0f, 0.4f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(originX, originY + h * 0.02f, min(w, h) * 0.22f * pulse, paint)
        linePaint.shader = null
        linePaint.color = withAlpha(WARM_IVORY, scaleAlpha(0x10 + (rms * 0x18).toInt(), intensity))
        linePaint.strokeWidth = 1.2f
        canvas.drawLine(originX, originY + h * 0.02f, originX, h * 0.10f, linePaint)
    }

    private fun drawWindowGobo(
        canvas: Canvas,
        paint: Paint,
        w: Float,
        h: Float,
        p: Float,
        g: Float,
        side: Float,
        palette: VideoThemeColors,
        intensity: Float = 1f,
    ) {
        val drift = sin((g * 2.0 * PI).toFloat()) * w * 0.035f + (0.5f - side) * w * 0.08f
        val tilt = -0.10f + 0.025f * sin((p * 2.0 * PI * 0.5 + g * 2.0 * PI).toFloat())
        val panes = 6
        val paneW = w * 0.17f
        val paneH = h * 0.15f
        val gap = w * 0.022f
        val originX = w * (0.10f + side * 0.42f) + drift
        val originY = h * 0.14f
        val cosT = cos(tilt)
        val sinT = sin(tilt)
        for (i in 0 until panes) {
            val col = i % 2
            val row = i / 2
            val lx = originX + col * (paneW + gap)
            val ly = originY + row * (paneH + gap * 1.4f)
            val path = Path().apply {
                moveTo(lx * cosT - ly * sinT, lx * sinT + ly * cosT)
                lineTo((lx + paneW) * cosT - ly * sinT, (lx + paneW) * sinT + ly * cosT)
                lineTo((lx + paneW) * cosT - (ly + paneH) * sinT, (lx + paneW) * sinT + (ly + paneH) * cosT)
                lineTo(lx * cosT - (ly + paneH) * sinT, lx * sinT + (ly + paneH) * cosT)
                close()
            }
            val a = (0x1E + (i % 3) * 8).coerceIn(0, 0x40)
            paint.shader = LinearGradient(
                lx, ly, lx + paneW, ly + paneH,
                intArrayOf(
                    withAlpha(WARM_PAPER, scaleAlpha(a + 0x10, intensity)),
                    withAlpha(WARM_PEACH, scaleAlpha(a, intensity)),
                    withAlpha(palette.accent, scaleAlpha((a / 2).coerceAtLeast(0), intensity)),
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawPath(path, paint)
        }
        // soft mullion shadows between panes
        paint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(
                withAlpha(WARM_OBSIDIAN, scaleAlpha(0x30, intensity)),
                withAlpha(WARM_OBSIDIAN, scaleAlpha(0x10, intensity)),
                withAlpha(WARM_OBSIDIAN, scaleAlpha(0x28, intensity)),
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)
    }

    private fun drawBokehRings(
        canvas: Canvas,
        linePaint: Paint,
        paint: Paint,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
        pulse: Float,
        palette: VideoThemeColors,
        intensity: Float = 1f,
    ) {
        val rings = 4
        for (i in 0 until rings) {
            val t = (i + 1) / (rings + 0.6f)
            val rx = cx + (if (i % 2 == 0) 1f else -1f) * w * (0.10f + 0.16f * t)
            val ry = cy + h * (0.04f + 0.11f * t) * (if (i % 2 == 0) 1f else -0.6f)
            val radius = min(w, h) * (0.035f + 0.045f * t) * pulse
            linePaint.shader = null
            linePaint.strokeWidth = maxOf(1.2f, radius * 0.06f)
            linePaint.color = withAlpha(
                if (i % 2 == 0) WARM_PEACH else WARM_GOLD,
                scaleAlpha(0x50, intensity),
            )
            canvas.drawCircle(rx, ry, radius, linePaint)
            paint.shader = RadialGradient(
                rx, ry, radius,
                intArrayOf(
                    withAlpha(WARM_GOLD, scaleAlpha(0x1C, intensity)),
                    withAlpha(WARM_GOLD, scaleAlpha(0x08, intensity)),
                    withAlpha(WARM_GOLD, scaleAlpha(0x00, intensity)),
                ),
                floatArrayOf(0f, 0.7f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(rx, ry, radius, paint)
        }
        linePaint.color = withAlpha(palette.accent, scaleAlpha(0x30, intensity))
    }

    /**
     * Uniform alpha multiplier for foreground optics. Values at/above 0.999 (including the default
     * 1f) return the original alpha untouched so the default render path stays pixel-identical.
     */
    internal fun scaleAlpha(baseAlpha: Int, intensity: Float): Int {
        val safe = if (intensity.isFinite()) intensity.coerceIn(0f, 1f) else 1f
        val clampedBase = baseAlpha.coerceIn(0, 255)
        if (safe >= 0.999f) return clampedBase
        return (clampedBase * safe).roundToInt().coerceIn(0, 255)
    }

    private fun clamp01(value: Float): Float = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

    private fun seed(index: Int): Float {
        val x = sin(index * 127.1 + 311.7) * 43758.5453
        return (x - floor(x)).toFloat().coerceIn(0f, 1f)
    }

    private fun mixColor(from: Int, to: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val r = (Color.red(from) * (1f - t) + Color.red(to) * t).toInt().coerceIn(0, 255)
        val g = (Color.green(from) * (1f - t) + Color.green(to) * t).toInt().coerceIn(0, 255)
        val b = (Color.blue(from) * (1f - t) + Color.blue(to) * t).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}