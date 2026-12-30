package org.mobileagent.v2.app.video

import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/** Inter-slide transition style rendered across a 0.38s double-buffered composite overlap. */
enum class VideoTransitionKind(val wireName: String, val labelZh: String) {
    CROSSFADE("CROSSFADE", "柔和淡化"),
    SLIDE_UP("SLIDE_UP", "上推切镜"),
    ZOOM_DISSOLVE("ZOOM_DISSOLVE", "推进溶解"),
    WIPE_UP("WIPE_UP", "幕布拉升"),
    PUSH_LEFT("PUSH_LEFT", "杂志翻页"),
    WARM_FLASH("WARM_FLASH", "暖光闪切"),
    WHIP_ZOOM("WHIP_ZOOM", "甩镜推进"),
    LIGHT_LEAK_CUT("LIGHT_LEAK_CUT", "漏光溶镜"),
    SHUTTER_WIPE("SHUTTER_WIPE", "几何快门");

    companion object {
        fun parse(raw: String?): VideoTransitionKind = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "SLIDE_UP", "SLIDE", "PUSH_UP" -> SLIDE_UP
            "ZOOM_DISSOLVE", "ZOOM", "DISSOLVE" -> ZOOM_DISSOLVE
            "WIPE_UP", "WIPE", "CURTAIN" -> WIPE_UP
            "PUSH_LEFT", "PUSH", "PAGE", "FLIP" -> PUSH_LEFT
            "WARM_FLASH", "FLASH", "WARM_FLASH_CUT", "LIGHT_FLASH" -> WARM_FLASH
            "WHIP_ZOOM", "WHIP", "ZOOM_WHIP", "WHIP_PAN" -> WHIP_ZOOM
            "LIGHT_LEAK_CUT", "LIGHT_LEAK", "LEAK", "LEAK_CUT" -> LIGHT_LEAK_CUT
            "SHUTTER_WIPE", "SHUTTER", "IRIS", "APERTURE" -> SHUTTER_WIPE
            else -> CROSSFADE
        }
    }
}

/** Pure-Kotlin procedural warm background music moods (low-pass filtered, zero harsh waves). */
enum class VideoBgmMood(val wireName: String, val labelZh: String) {
    LOFI_RHODES("lofi_rhodes", "暖调 Lo-Fi"),
    WARM_PIANO("warm_piano", "毛毡钢琴"),
    TECH_PULSE("tech_pulse", "柔和律动"),
    NONE("none", "无背景乐");

    companion object {
        fun parse(raw: String?): VideoBgmMood = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "lofi_rhodes", "lofi", "rhodes", "warm_lofi", null, "" -> LOFI_RHODES
            "warm_piano", "piano", "felt_piano" -> WARM_PIANO
            "tech_pulse", "tech", "pulse", "ambient" -> TECH_PULSE
            "none", "off", "silent" -> NONE
            else -> LOFI_RHODES
        }
    }
}

/** Voice narration style mapped to both BYOK `/v1/audio/speech` voices and local TTS prosody. */
enum class VideoVoiceStyle(
    val wireName: String,
    val labelZh: String,
    val openAiVoice: String,
    val localSpeechRate: Float,
    val localPitch: Float,
) {
    WARM_NARRATOR("warm_narrator", "温暖讲述", "coral", 1.04f, 0.96f),
    CRISP_HOST("crisp_host", "利落主持", "alloy", 1.12f, 1.02f),
    CALM_STORY("calm_story", "沉稳电台", "sage", 0.96f, 0.92f),
    ENERGETIC("energetic", "轻快节奏", "nova", 1.16f, 1.06f),
    SILENT("silent", "纯画面无旁白", "alloy", 1.0f, 1.0f);

    companion object {
        fun parse(raw: String?): VideoVoiceStyle = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "warm_narrator", "warm", "narrator", null, "" -> WARM_NARRATOR
            "crisp_host", "host", "crisp" -> CRISP_HOST
            "calm_story", "calm", "story", "radio" -> CALM_STORY
            "energetic", "fast", "upbeat" -> ENERGETIC
            "silent", "none", "off" -> SILENT
            else -> WARM_NARRATOR
        }
    }
}

/** Deterministic easing curves for keyframes, SVG stroke draw-on, counters, and transitions. */
enum class MotionEasing {
    LINEAR,
    EASE_OUT_CUBIC,
    EASE_IN_OUT_CUBIC,
    EASE_OUT_BACK,
    SPRING,
    EASE_OUT_EXPO;

    fun evaluate(rawT: Float): Float {
        val t = rawT.coerceIn(0f, 1f)
        return when (this) {
            LINEAR -> t
            EASE_OUT_CUBIC -> 1f - (1f - t).pow(3)
            EASE_IN_OUT_CUBIC -> if (t < 0.5f) {
                4f * t * t * t
            } else {
                1f - (-2f * t + 2f).pow(3) / 2f
            }
            EASE_OUT_BACK -> {
                val c1 = 1.70158f
                val c3 = c1 + 1f
                1f + c3 * (t - 1f).pow(3) + c1 * (t - 1f).pow(2)
            }
            SPRING -> {
                if (t == 0f || t == 1f) t
                else {
                    val decay = kotlin.math.exp(-6.2 * t)
                    (1.0 - decay * cos(11.5 * t)).toFloat()
                }
            }
            EASE_OUT_EXPO -> if (t >= 1f) 1f else 1f - 2f.pow(-10f * t)
        }
    }

    companion object {
        fun parse(raw: String?): MotionEasing = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "LINEAR" -> LINEAR
            "EASE_IN_OUT_CUBIC", "EASE_IN_OUT" -> EASE_IN_OUT_CUBIC
            "EASE_OUT_BACK", "BACK" -> EASE_OUT_BACK
            "SPRING" -> SPRING
            "EASE_OUT_EXPO", "EXPO" -> EASE_OUT_EXPO
            else -> EASE_OUT_CUBIC
        }
    }
}

enum class MotionLayerKind {
    SVG_PATH,
    TEXT,
    CIRCLE,
    ROUND_RECT,
    LINE,
    RING_PROGRESS,
    BADGE;

    companion object {
        fun parse(raw: String?): MotionLayerKind? = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "SVG_PATH", "PATH", "SVG" -> SVG_PATH
            "TEXT", "TITLE", "LABEL", "COUNTER" -> TEXT
            "CIRCLE", "DOT" -> CIRCLE
            "ROUND_RECT", "RECT", "CARD" -> ROUND_RECT
            "LINE", "RULE" -> LINE
            "RING_PROGRESS", "RING", "GAUGE" -> RING_PROGRESS
            "BADGE", "PILL", "TAG" -> BADGE
            else -> null
        }
    }
}

/** Semantic color roles strictly mapped onto Abel's warm eye-care palette (never arbitrary hex). */
enum class MotionColorRole {
    ACCENT,
    TEXT_PRIMARY,
    TEXT_SECONDARY,
    SURFACE,
    SURFACE_ALT,
    BORDER;

    companion object {
        fun parse(raw: String?): MotionColorRole = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "ACCENT", "PRIMARY", "TERRACOTTA", "AMBER" -> ACCENT
            "TEXT_PRIMARY", "INK" -> TEXT_PRIMARY
            "TEXT_SECONDARY", "MUTED" -> TEXT_SECONDARY
            "SURFACE" -> SURFACE
            "SURFACE_ALT", "ALT" -> SURFACE_ALT
            "BORDER", "HAIRLINE" -> BORDER
            else -> ACCENT
        }
    }
}

/** Virtual 2.5D camera rig smoothly interpolated across each scene. */
data class SceneCameraRig(
    val zoomFrom: Float = 1.0f,
    val zoomTo: Float = 1.04f,
    val panXFrom: Float = 0f,
    val panXTo: Float = 0f,
    val panYFrom: Float = 0f,
    val panYTo: Float = 0f,
    val shotPreset: String? = null,
) {
    fun clamped(): SceneCameraRig = SceneCameraRig(
        zoomFrom = zoomFrom.takeIf { it.isFinite() }?.coerceIn(0.85f, 1.25f) ?: 1.0f,
        zoomTo = zoomTo.takeIf { it.isFinite() }?.coerceIn(0.85f, 1.25f) ?: 1.04f,
        panXFrom = panXFrom.takeIf { it.isFinite() }?.coerceIn(-120f, 120f) ?: 0f,
        panXTo = panXTo.takeIf { it.isFinite() }?.coerceIn(-120f, 120f) ?: 0f,
        panYFrom = panYFrom.takeIf { it.isFinite() }?.coerceIn(-120f, 120f) ?: 0f,
        panYTo = panYTo.takeIf { it.isFinite() }?.coerceIn(-120f, 120f) ?: 0f,
        shotPreset = shotPreset?.trim()?.takeIf { it.isNotEmpty() },
    )
}

/** Single quantitative metric entry for `BAR_CHART` / `KPI_HERO` layouts. */
data class VideoMetricItem(
    val label: String,
    val value: Double,
    val displayText: String = "",
    val unit: String = "",
)

/** One side of a `COMPARE_SPLIT` editorial comparison slide. */
data class VideoCompareSide(
    val heading: String,
    val points: List<String> = emptyList(),
    val highlight: Boolean = false,
    val imagePath: String? = null,
)

/**
 * Free-canvas programmatic motion layer in normalized [0..1000] coordinates.
 * Powers `VECTOR_CANVAS` scenes and overlays on top of photography/editorial slides.
 */
data class MotionLayer(
    val kind: MotionLayerKind,
    val pathData: String? = null,
    val text: String? = null,
    val fromX: Float = 500f,
    val toX: Float = 500f,
    val fromY: Float = 500f,
    val toY: Float = 500f,
    val w: Float = 240f,
    val h: Float = 120f,
    val fontSizeSp: Float = 38f,
    val bold: Boolean = true,
    val strokeWidth: Float = 6f,
    val filled: Boolean = false,
    val colorRole: MotionColorRole = MotionColorRole.ACCENT,
    val enterAt: Float = 0.05f,
    val duration: Float = 0.45f,
    val fromScale: Float = 0.92f,
    val toScale: Float = 1.0f,
    val fromAlpha: Float = 0f,
    val toAlpha: Float = 1.0f,
    val fromRotationDeg: Float = 0f,
    val toRotationDeg: Float = 0f,
    val easing: MotionEasing = MotionEasing.EASE_OUT_CUBIC,
    val animateStroke: Boolean = true,
    val progressTo: Float = 0.85f,
    val countFrom: Double? = null,
    val countTo: Double? = null,
    val countSuffix: String = "",
    val loopFloatAmp: Float = 0f,
) {
    /** Evaluates normalized local progress in [0..1] for this layer at `slideProgress`. */
    fun localProgress(slideProgress: Float): Float {
        val safeEnter = enterAt.coerceIn(0f, 0.95f)
        val safeDuration = duration.coerceIn(0.05f, 1.0f)
        return ((slideProgress - safeEnter) / safeDuration).coerceIn(0f, 1f)
    }

    fun floatOffsetNorm(globalProgress: Float, phaseIndex: Int): Float {
        val amp = loopFloatAmp.takeIf { it.isFinite() }?.coerceIn(0f, 24f) ?: 0f
        if (amp <= 0.01f) return 0f
        return (sin((globalProgress * 4.0 * PI) + phaseIndex * 1.1) * amp).toFloat()
    }
}

object MotionSceneLimits {
    const val MAX_MOTION_LAYERS = 24
    const val MAX_METRICS = 5
    const val MAX_COMPARE_POINTS = 3
    const val MAX_LAYER_TEXT_CHARS = 80
    const val MAX_VISUAL_PROMPT_CHARS = 240
    const val TRANSITION_WINDOW_MS = 380L
}

object MotionNumberFormatter {
    fun formatAnimatedValue(value: Double, reference: Double, suffix: String): String {
        val showOneDecimal = (kotlin.math.abs(reference) < 20.0 && reference % 1.0 != 0.0) ||
            (kotlin.math.abs(value - kotlin.math.round(value)) > 0.05 && kotlin.math.abs(reference) < 100.0)
        val core = if (showOneDecimal) {
            String.format(Locale.ROOT, "%.1f", value)
        } else {
            String.format(Locale.ROOT, "%.0f", value)
        }
        return core + suffix
    }
}
