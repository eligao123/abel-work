package org.mobileagent.v2.app.video

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/** Deterministic full-frame overlay effects layered above the composed scene. */
enum class VideoOverlayFx(val wireName: String, val labelZh: String) {
    NONE("none", "无叠加"),
    WARM_BOKEH("warm_bokeh", "暖金光斑"),
    LIGHT_LEAK("light_leak", "电影漏光"),
    FILM_GRAIN_8MM("film_grain_8mm", "复古胶片"),
    BASS_PULSE("bass_pulse", "节奏律动"),
    GLITCH_ACCENT("glitch_accent", "轻量色散"),
    SNOW_PETALS("snow_petals", "星尘飘落"),
    SPEED_LINES("speed_lines", "动感速度线");

    companion object {
        fun parse(raw: String?): VideoOverlayFx = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "warm_bokeh", "bokeh" -> WARM_BOKEH
            "light_leak", "leak", "lightleak", "film_leak" -> LIGHT_LEAK
            "film_grain_8mm", "film_grain", "8mm", "grain", "vintage_film" -> FILM_GRAIN_8MM
            "bass_pulse", "bass", "pulse", "beat", "beat_rhythm" -> BASS_PULSE
            "glitch_accent", "glitch", "chromatic", "chromatic_accent" -> GLITCH_ACCENT
            "snow_petals", "snow", "petals", "stardust", "dust" -> SNOW_PETALS
            "speed_lines", "speed", "lines", "motion_lines" -> SPEED_LINES
            else -> NONE
        }
    }
}

/** Deterministic title motion treatments for cinematic title plates. */
enum class VideoTitleFx(val wireName: String, val labelZh: String) {
    NONE("none", "无动效"),
    SHIMMER("shimmer", "流光扫字"),
    WAVE_POP("wave_pop", "逐字弹入"),
    TYPEWRITER("typewriter", "打字机"),
    NEON_HALATION("neon_halation", "胶片辉光");

    companion object {
        fun parse(raw: String?): VideoTitleFx = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "shimmer", "sweep", "shine" -> SHIMMER
            "wave_pop", "wave", "pop", "bounce" -> WAVE_POP
            "typewriter", "type", "typing", "typer" -> TYPEWRITER
            "neon_halation", "neon", "halation", "glow" -> NEON_HALATION
            else -> NONE
        }
    }
}

/**
 * Deterministic Canvas overlay effects (warm bokeh, film light leak, 8mm grain, bass pulse, chromatic
 * glitch strips, drifting stardust petals, speed lines) and title motion treatments. Zero pure black /
 * pure white, no clocks or randomness — every particle is seeded by index + progress.
 */
object VideoOverlayFxRenderer {

    private const val MAX_BASS_SHAKE_PX = 6f
    private val WARM_OBSIDIAN = 0xFF0E0D0C.toInt()
    private val WARM_IVORY = 0xFFF8F4EE.toInt()
    private val WARM_TERRACOTTA = 0xFFE48462.toInt()
    private val WARM_GOLD = 0xFFE7B37A.toInt()
    private val WARM_PEACH = 0xFFF7D2B2.toInt()
    private val SOFT_SAGE = 0xFF8FB7A8.toInt()

    /**
     * Beat-driven camera shake offset (design pixels at a 720 short edge) for `BASS_PULSE`.
     * Strictly clamped to ±6 px, audioRms clamped to [0..1]; every other overlay returns (0, 0).
     */
    fun computeBassShakeOffset(fx: VideoOverlayFx, audioRms: Float, slideProgress: Float): Pair<Float, Float> {
        if (fx != VideoOverlayFx.BASS_PULSE) return 0f to 0f
        val rms = if (audioRms.isFinite()) audioRms.coerceIn(0f, 1f) else 0f
        if (rms <= 0.001f) return 0f to 0f
        val p = if (slideProgress.isFinite()) slideProgress.coerceIn(0f, 1f) else 0f
        val amp = MAX_BASS_SHAKE_PX * rms
        val x = (sin(p * 2.0 * PI * 6.0) * amp).toFloat().coerceIn(-MAX_BASS_SHAKE_PX, MAX_BASS_SHAKE_PX)
        val y = (cos(p * 2.0 * PI * 4.0) * amp * 0.65f).toFloat().coerceIn(-MAX_BASS_SHAKE_PX, MAX_BASS_SHAKE_PX)
        return x to y
    }

    /**Draws the requested full-frame overlay effect with an automatic enter / exit envelope. */
    fun drawOverlayFx(
        canvas: Canvas,
        fx: VideoOverlayFx,
        widthPx: Int,
        heightPx: Int,
        slideProgress: Float,
        globalProgress: Float,
        audioRms: Float,
        palette: VideoThemeColors,
        alpha: Float = 1f,
    ) {
        if (fx == VideoOverlayFx.NONE) return
        val w = widthPx.coerceAtLeast(1).toFloat()
        val h = heightPx.coerceAtLeast(1).toFloat()
        val p = clamp01(slideProgress)
        val g = clamp01(globalProgress)
        val rms = clamp01(audioRms)
        val env = (clamp01(p / 0.10f) * clamp01((1f - p) / 0.08f)).coerceIn(0f, 1f) * clamp01(alpha)
        if (env <= 0.004f) return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val minDim = min(w, h)
        val maxDim = maxOf(w, h)
        when (fx) {
            VideoOverlayFx.NONE -> Unit
            VideoOverlayFx.WARM_BOKEH -> drawWarmBokeh(canvas, paint, w, h, p, g, rms, env, minDim)
            VideoOverlayFx.LIGHT_LEAK -> drawLightLeak(canvas, paint, w, h, p, g, rms, env, maxDim)
            VideoOverlayFx.FILM_GRAIN_8MM -> drawFilmGrain8mm(canvas, paint, w, h, p, g, rms, env, minDim)
            VideoOverlayFx.BASS_PULSE -> drawBassPulse(canvas, paint, w, h, p, g, rms, env, minDim, palette)
            VideoOverlayFx.GLITCH_ACCENT -> drawGlitchAccent(canvas, paint, w, h, p, g, env, minDim)
            VideoOverlayFx.SNOW_PETALS -> drawSnowPetals(canvas, paint, w, h, p, g, rms, env, minDim)
            VideoOverlayFx.SPEED_LINES -> drawSpeedLines(canvas, paint, w, h, p, g, rms, env, minDim)
        }
        paint.shader = null
    }

    /**
     * Draws [text] with the requested title motion treatment and returns the consumed height.
     * Wraps by character budget across up to 3 lines, deterministic for any progress value.
     */
    fun drawTitleFx(
        canvas: Canvas,
        titleFx: VideoTitleFx,
        text: String,
        left: Float,
        top: Float,
        widthPx: Float,
        textSize: Float,
        slideProgress: Float,
        globalProgress: Float,
        palette: VideoThemeColors,
        alpha: Int = 255,
        serif: Boolean = true,
    ): Float {
        val cleaned = text.trim()
        if (cleaned.isEmpty() || textSize <= 0f || widthPx <= 1f) return 0f
        val p = clamp01(slideProgress)
        val g = clamp01(globalProgress)
        val baseAlpha = alpha.coerceIn(0, 255)
        val safeSize = textSize.coerceIn(12f, 220f)
        val maxChars = (widthPx / (safeSize * 0.98f)).toInt().coerceAtLeast(4)
        val lines = ArrayList<String>(3)
        var cursor = 0
        while (cursor < cleaned.length && lines.size < 3) {
            val end = (cursor + maxChars).coerceAtMost(cleaned.length)
            lines += cleaned.substring(cursor, end)
            cursor = end
        }
        val lineHeight = safeSize * 1.18f
        val totalHeight = lineHeight * lines.size
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = if (serif) Typeface.create(Typeface.SERIF, Typeface.BOLD) else Typeface.DEFAULT_BOLD
            this.textSize = safeSize
            letterSpacing = 0f
            fontFeatureSettings = null
        }
        fun drawAllLines() {
            for ((li, line) in lines.withIndex()) {
                canvas.drawText(line, left, top + li * lineHeight + safeSize * 0.94f, paint)
            }
        }
        when (titleFx) {
            VideoTitleFx.NONE -> {
                paint.color = palette.textPrimary
                paint.alpha = baseAlpha
                drawAllLines()
            }
            VideoTitleFx.SHIMMER -> {
                paint.color = palette.textPrimary
                paint.alpha = baseAlpha
                drawAllLines()
                val sweep = ((g * 1.8f + p * 1.25f) % 1.3f) - 0.15f
                val bandW = maxOf(widthPx * 0.18f, safeSize * 1.9f)
                val centerX = left + sweep * widthPx
                val bandLeft = centerX - bandW / 2f
                val bandRight = centerX + bandW / 2f
                canvas.save()
                canvas.clipRect(bandLeft, top - safeSize * 0.2f, bandRight, top + totalHeight + safeSize * 0.2f)
                paint.color = withAlpha(WARM_IVORY, 255)
                paint.alpha = baseAlpha
                paint.shader = LinearGradient(
                    bandLeft, 0f, bandRight, 0f,
                    intArrayOf(
                        withAlpha(WARM_TERRACOTTA, 255),
                        withAlpha(WARM_IVORY, 255),
                        withAlpha(WARM_TERRACOTTA, 255),
                    ),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
                drawAllLines()
                paint.shader = null
                canvas.restore()
            }
            VideoTitleFx.WAVE_POP -> {
                var charIndex = 0
                for ((li, line) in lines.withIndex()) {
                    var cx = left
                    val baseline = top + li * lineHeight + safeSize * 0.94f
                    for (ch in line) {
                        val localT = ((p - charIndex * 0.035f) / 0.42f).coerceIn(0f, 1f)
                        val eased = MotionEasing.EASE_OUT_BACK.evaluate(localT)
                        val dy = (1f - eased.coerceIn(0f, 1.15f)) * safeSize * 0.62f
                        val charAlpha = (localT * baseAlpha).toInt().coerceIn(0, 255)
                        val glyph = ch.toString()
                        if (charAlpha > 0) {
                            paint.color = if (charIndex % 5 == 4) palette.accent else palette.textPrimary
                            paint.alpha = charAlpha
                            canvas.drawText(glyph, cx, baseline + dy, paint)
                        }
                        cx += paint.measureText(glyph)
                        charIndex++
                    }
                }
            }
            VideoTitleFx.TYPEWRITER -> {
                val totalChars = lines.sumOf { it.length }
                val reveal = (p / 0.58f).coerceIn(0f, 1f)
                val visible = floor(reveal * totalChars).toInt().coerceIn(0, totalChars)
                var budget = visible
                var cursorLine = 0
                var cursorPrefix = 0
                paint.color = palette.textPrimary
                paint.alpha = baseAlpha
                for ((li, line) in lines.withIndex()) {
                    val take = min(budget, line.length)
                    val baseline = top + li * lineHeight + safeSize * 0.94f
                    if (take > 0) {
                        canvas.drawText(line.substring(0, take), left, baseline, paint)
                    }
                    if (budget <= line.length) {
                        cursorLine = li
                        cursorPrefix = take
                    }
                    budget -= take
                }
                if (visible < totalChars || reveal >= 1f) {
                    val blink = 0.45f + 0.55f * (0.5f + 0.5f * sin((g * 2.0 * PI * 7.0).toFloat()))
                    if (reveal < 1f || blink > 0.42f) {
                        val prefixText = lines.getOrNull(cursorLine)?.take(cursorPrefix).orEmpty()
                        val cursorX = left + paint.measureText(prefixText) + safeSize * 0.05f
                        val lineTop = top + cursorLine * lineHeight + safeSize * 0.10f
                        paint.color = palette.accent
                        paint.alpha = (baseAlpha * blink).toInt().coerceIn(0, 255)
                        canvas.drawRect(cursorX, lineTop, cursorX + safeSize * 0.08f, lineTop + safeSize * 0.86f, paint)
                    }
                }
            }
            VideoTitleFx.NEON_HALATION -> {
                paint.color = withAlpha(WARM_TERRACOTTA, 255)
                paint.alpha = baseAlpha
                paint.setShadowLayer(safeSize * 0.30f, 0f, 0f, withAlpha(WARM_TERRACOTTA, (0.62f * baseAlpha).toInt()))
                drawAllLines()
                paint.setShadowLayer(safeSize * 0.12f, 0f, 0f, withAlpha(WARM_GOLD, (0.85f * baseAlpha).toInt()))
                paint.color = withAlpha(WARM_PEACH, 255)
                drawAllLines()
                paint.clearShadowLayer()
                paint.color = palette.textPrimary
                paint.alpha = baseAlpha
                drawAllLines()
            }
        }
        paint.shader = null
        paint.alpha = 255
        return totalHeight
    }

    private fun drawWarmBokeh(
        canvas: Canvas,
        paint: Paint,
        w: Float,
        h: Float,
        p: Float,
        g: Float,
        rms: Float,
        env: Float,
        minDim: Float,
    ) {
        val count = 16
        for (i in 0 until count) {
            val s1 = seed(i * 3 + 1)
            val s2 = seed(i * 3 + 2)
            val s3 = seed(i * 3 + 3)
            val driftX = sin((g * 2.0 * PI + i * 0.9).toFloat()) * w * 0.03f
            val driftY = cos((p * 2.0 * PI * 0.6 + i * 1.3).toFloat()) * h * 0.02f
            val cx = w * (0.08f + 0.84f * s1) + driftX
            val cy = h * (0.10f + 0.80f * s2) + driftY
            val radius = minDim * (0.035f + 0.07f * s3) * (1f + 0.18f * rms)
            val color = when (i % 3) {
                0 -> WARM_IVORY
                1 -> WARM_GOLD
                else -> WARM_TERRACOTTA
            }
            val a = ((0.07f + 0.10f * s3) * env * 255f).toInt().coerceIn(0, 255)
            if (a <= 0) continue
            paint.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(withAlpha(color, a), withAlpha(color, (a * 0.55f).toInt()), withAlpha(color, 0)),
                floatArrayOf(0f, 0.62f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(cx, cy, radius, paint)
        }
    }

    private fun drawLightLeak(
        canvas: Canvas,
        paint: Paint,
        w: Float,
        h: Float,
        p: Float,
        g: Float,
        rms: Float,
        env: Float,
        maxDim: Float,
    ) {
        val boost = 0.72f + 0.28f * rms
        val leakX = w * (1.18f - 0.62f * p + 0.04f * sin((g * 2.0 * PI).toFloat()))
        val leakY = h * (0.18f + 0.10f * sin((g * 2.0 * PI + 1.1).toFloat()))
        val a1 = (0x66 * boost * env).toInt().coerceIn(0, 255)
        val a2 = (0x44 * env).toInt().coerceIn(0, 255)
        paint.shader = RadialGradient(
            leakX, leakY, maxDim * 0.78f,
            intArrayOf(withAlpha(WARM_PEACH, a1), withAlpha(WARM_TERRACOTTA, a2), withAlpha(WARM_TERRACOTTA, 0)),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        // second leak edge bottom-left
        val edgeX = w * (-0.08f + 0.30f * p)
        paint.shader = RadialGradient(
            edgeX, h * 0.92f, maxDim * 0.55f,
            intArrayOf(withAlpha(WARM_GOLD, (0x40 * env).toInt().coerceIn(0, 255)), withAlpha(WARM_TERRACOTTA, 0)),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        // diagonal warm burn streak
        val streakX = w * (0.30f + 0.55f * p)
        paint.shader = LinearGradient(
            streakX - w * 0.10f, 0f, streakX + w * 0.10f, h,
            intArrayOf(
                withAlpha(WARM_TERRACOTTA, 0),
                withAlpha(WARM_TERRACOTTA, (0x50 * boost * env).toInt().coerceIn(0, 255)),
                withAlpha(WARM_PEACH, (0x70 * boost * env).toInt().coerceIn(0, 255)),
                withAlpha(WARM_TERRACOTTA, 0),
            ),
            floatArrayOf(0f, 0.36f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)
    }

    private fun drawFilmGrain8mm(
        canvas: Canvas,
        paint: Paint,
        w: Float,
        h: Float,
        p: Float,
        g: Float,
        rms: Float,
        env: Float,
        minDim: Float,
    ) {
        val frame = (p * 72f).toInt() + (g * 12f).toInt()
        val rnd = Lcg(0x8A5C3D21L + frame * 2654435761L)
        val speckles = 230
        val grainBoost = 0.86f + 0.22f * rms
        for (i in 0 until speckles) {
            val x = rnd.nextFloat() * w
            val y = rnd.nextFloat() * h
            val light = rnd.nextFloat() > 0.46f
            val a = ((0.03f + 0.11f * rnd.nextFloat()) * env * grainBoost * 255f).toInt().coerceIn(0, 255)
            if (a <= 0) continue
            paint.shader = null
            paint.color = withAlpha(if (light) WARM_IVORY else WARM_OBSIDIAN, a)
            val size = (0.6f + rnd.nextFloat() * 2.2f) * (minDim / 720f).coerceAtLeast(0.6f)
            canvas.drawCircle(x, y, size, paint)
        }
        // two vertical film scratches drifting slowly
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = (minDim * 0.0022f).coerceAtLeast(1f)
        for (i in 0 until 2) {
            val sx = w * (((seed(i * 11 + 5) + g * (0.05f + i * 0.03f)) % 1f))
            val topY = h * (0.04f + 0.10f * seed(i * 7 + 2))
            val bottomY = h * (0.62f + 0.30f * seed(i * 7 + 3))
            paint.color = withAlpha(WARM_IVORY, ((0.10f + 0.05f * i) * env * 255f).toInt().coerceIn(0, 255))
            canvas.drawLine(sx, topY, sx + (seed(i + 21) - 0.5f) * w * 0.02f, bottomY, paint)
        }
        paint.style = Paint.Style.FILL
        // flickering warm frame edge
        paint.shader = RadialGradient(
            w * 0.5f, h * 0.5f, maxOf(w, h) * 0.72f,
            intArrayOf(withAlpha(WARM_OBSIDIAN, 0), withAlpha(WARM_OBSIDIAN, (0x34 * env).toInt().coerceIn(0, 255))),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, paint)
    }

    private fun drawBassPulse(
        canvas: Canvas,
        paint: Paint,
        w: Float,
        h: Float,
        p: Float,
        g: Float,
        rms: Float,
        env: Float,
        minDim: Float,
        palette: VideoThemeColors,
    ) {
        val cx = w * 0.5f
        val cy = h * 0.76f
        val baseR = minDim * 0.10f
        paint.style = Paint.Style.STROKE
        for (i in 0 until 3) {
            val phase = ((p * 3f + i * 0.33f) % 1f)
            val radius = baseR * (1f + phase * (1.6f + 1.4f * rms))
            val a = ((1f - phase) * (0.18f + 0.30f * rms) * env * 255f).toInt().coerceIn(0, 255)
            paint.strokeWidth = minDim * 0.006f * (0.7f + rms)
            paint.color = withAlpha(if (i % 2 == 0) WARM_GOLD else palette.accent, a)
            canvas.drawCircle(cx, cy, radius, paint)
        }
        paint.style = Paint.Style.FILL
        // equalizer bars hugging the bottom edge, pulsing with audioRms
        val bars = 18
        val barGap = w * 0.012f
        val totalW = w * 0.72f
        val barW = ((totalW - barGap * (bars - 1)) / bars).coerceAtLeast(2f)
        val barBase = h * 0.93f
        val maxH = h * 0.16f
        for (i in 0 until bars) {
            val wave = 0.30f + 0.40f * (0.5f + 0.5f * sin((p * 2.0 * PI * 3.0 + i * 0.55).toFloat()))
            val level = (wave + rms * 0.55f).coerceIn(0.08f, 1f)
            val bh = maxH * level
            val left = (w - totalW) / 2f + i * (barW + barGap)
            paint.color = withAlpha(
                if (i % 4 == 0) WARM_IVORY else WARM_GOLD,
                ((0.26f + 0.34f * level) * env * 255f).toInt().coerceIn(0, 255),
            )
            canvas.drawRoundRect(left, barBase - bh, left + barW, barBase, barW / 2f, barW / 2f, paint)
        }
        // center core glow
        paint.shader = RadialGradient(
            cx, cy, baseR * (1.4f + 0.8f * rms),
            intArrayOf(
                withAlpha(WARM_GOLD, ((0.24f + 0.30f * rms) * env * 255f).toInt().coerceIn(0, 255)),
                withAlpha(WARM_TERRACOTTA, 0),
            ),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, baseR * (1.4f + 0.8f * rms), paint)
    }

    private fun drawGlitchAccent(
        canvas: Canvas,
        paint: Paint,
        w: Float,
        h: Float,
        p: Float,
        g: Float,
        env: Float,
        minDim: Float,
    ) {
        val frame = (p * 48f).toInt() + (g * 6f).toInt()
        val rnd = Lcg(0x61C7A311L + frame * 977L)
        val slices = 4 + (rnd.nextFloat() * 3f).toInt()
        for (i in 0 until slices) {
            val y = rnd.nextFloat() * h
            val sh = h * (0.012f + 0.03f * rnd.nextFloat())
            val xOff = (rnd.nextFloat() - 0.5f) * w * 0.05f
            val color = if (i % 2 == 0) WARM_TERRACOTTA else WARM_PEACH
            val a = ((0.10f + 0.14f * rnd.nextFloat()) * env * 255f).toInt().coerceIn(0, 255)
            paint.shader = null
            paint.color = withAlpha(color, a)
            val left = (w * 0.02f + xOff).coerceAtLeast(0f)
            val right = (w * 0.98f + xOff).coerceAtMost(w)
            canvas.drawRect(left, y, right, y + sh, paint)
            // thin chromatic fringe lines above/below the glitch strip
            paint.color = withAlpha(SOFT_SAGE, (a * 0.7f).toInt().coerceIn(0, 255))
            canvas.drawRect(left, y - minDim * 0.0022f, right, y, paint)
            paint.color = withAlpha(WARM_TERRACOTTA, (a * 0.9f).toInt().coerceIn(0, 255))
            canvas.drawRect(left, y + sh, right, y + sh + minDim * 0.0022f, paint)
        }
        // faint vertical chromatic edge split
        val edgeW = minDim * 0.006f
        paint.color = withAlpha(WARM_TERRACOTTA, (0x24 * env).toInt().coerceIn(0, 255))
        canvas.drawRect(0f, 0f, edgeW, h, paint)
        paint.color = withAlpha(SOFT_SAGE, (0x1C * env).toInt().coerceIn(0, 255))
        canvas.drawRect(w - edgeW, 0f, w, h, paint)
    }

    private fun drawSnowPetals(
        canvas: Canvas,
        paint: Paint,
        w: Float,
        h: Float,
        p: Float,
        g: Float,
        rms: Float,
        env: Float,
        minDim: Float,
    ) {
        val count = 26
        val rect = RectF()
        for (i in 0 until count) {
            val s1 = seed(i * 5 + 11)
            val s2 = seed(i * 5 + 12)
            val s3 = seed(i * 5 + 13)
            val fall = ((p * (1.05f + s3 * 0.9f) + s2) % 1f)
            val sway = 0.06f * sin((fall * 5f + i).toFloat() * 2f * PI.toFloat())
            val x = w * (0.02f + 0.96f * s1 + sway)
            val y = -h * 0.06f + fall * h * 1.12f
            val size = minDim * (0.008f + 0.014f * s3) * (1f + 0.15f * rms)
            val a = ((0.30f + 0.45f * s2) * env * 255f).toInt().coerceIn(0, 255)
            if (a <= 0) continue
            paint.shader = null
            paint.color = withAlpha(
                when (i % 3) {
                    0 -> WARM_TERRACOTTA
                    1 -> WARM_GOLD
                    else -> WARM_IVORY
                },
                a,
            )
            canvas.save()
            canvas.rotate(fall * 720f + i * 37f, x, y)
            rect.set(x - size, y - size * 0.52f, x + size, y + size * 0.52f)
            canvas.drawOval(rect, paint)
            canvas.restore()
            if (i % 5 == 0) {
                paint.color = withAlpha(WARM_GOLD, (a * 0.35f).toInt().coerceIn(0, 255))
                canvas.drawCircle(x, y, size * 2.2f, paint)
            }
        }
    }

    private fun drawSpeedLines(
        canvas: Canvas,
        paint: Paint,
        w: Float,
        h: Float,
        p: Float,
        g: Float,
        rms: Float,
        env: Float,
        minDim: Float,
    ) {
        val count = 30
        val centerX = w * 0.5f
        val centerY = h * 0.46f
        val burst = (0.35f + 0.45f * rms) * env
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        for (i in 0 until count) {
            val s1 = seed(i * 7 + 3)
            val s2 = seed(i * 7 + 4)
            val angle = s1 * 2f * PI.toFloat() + 0.12f * sin((g * 2.0 * PI + i).toFloat())
            val innerR = minDim * (0.42f + 0.16f * s2 + 0.10f * (1f - burst.coerceIn(0f, 1f)))
            val len = minDim * (0.10f + 0.16f * s1) * (0.6f + 0.8f * burst)
            val x1 = centerX + cos(angle) * innerR
            val y1 = centerY + sin(angle) * innerR
            val x2 = centerX + cos(angle) * (innerR + len)
            val y2 = centerY + sin(angle) * (innerR + len)
            paint.strokeWidth = minDim * (0.003f + 0.004f * s2)
            paint.color = withAlpha(
                if (i % 4 == 0) WARM_TERRACOTTA else WARM_IVORY,
                ((0.12f + 0.18f * s2) * env * 255f).toInt().coerceIn(0, 255),
            )
            canvas.drawLine(x1, y1, x2, y2, paint)
        }
        paint.style = Paint.Style.FILL
        paint.strokeCap = Paint.Cap.BUTT
    }

    private class Lcg(seed: Long) {
        private var state: Long = seed
        fun nextFloat(): Float {
            state = state * 6364136223846793005L + 1442695040888963407L
            val bits = ((state ushr 40).toInt()) and 0xFFFFFF
            return bits / 16777216f
        }
    }

    private fun seed(index: Int): Float {
        val x = sin(index * 127.1 + 311.7) * 43758.5453
        return (x - floor(x)).toFloat().coerceIn(0f, 1f)
    }

    private fun clamp01(value: Float): Float = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}