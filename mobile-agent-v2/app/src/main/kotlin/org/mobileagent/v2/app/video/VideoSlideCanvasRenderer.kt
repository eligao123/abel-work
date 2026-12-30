package org.mobileagent.v2.app.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Three-track editorial palette math shared by the canvas renderer and unit tests.
 *
 * - Warm obsidian `0xFF0E0D0C` for deep stages, warm archival paper `0xFFF4EEE5` for Swiss contrast
 * - Warm ivory `0xFFF8F4EE` for bright type, ink `0xFF161311` for paper contrast type
 * - Never pure black or pure white anywhere in the video pipeline
 */
internal object VideoEditorialPalette {
    val WARM_OBSIDIAN = 0xFF0E0D0C.toInt()
    val ARCHIVAL_PAPER = 0xFFF4EEE5.toInt()
    val WARM_IVORY = 0xFFF8F4EE.toInt()
    val INK_BLACK = 0xFF161311.toInt()

    val PAPER_CONTRAST = VideoThemeColors(
        canvas = ARCHIVAL_PAPER,
        surface = 0xFFEBE2D6.toInt(),
        surfaceAlt = 0xFFE2D6C6.toInt(),
        border = 0xFFCDBEAC.toInt(),
        textPrimary = INK_BLACK,
        textSecondary = 0xFF5B5046.toInt(),
        accent = 0xFFA8553E.toInt(),
        subtitleBg = 0xCC0E0D0C.toInt(),
        subtitleText = WARM_IVORY,
    )

    val OBSIDIAN_CONTRAST = VideoThemeColors(
        canvas = WARM_OBSIDIAN,
        surface = 0xFF191715.toInt(),
        surfaceAlt = 0xFF24211E.toInt(),
        border = 0xFF3B3531.toInt(),
        textPrimary = WARM_IVORY,
        textSecondary = 0xFFB7ADA2.toInt(),
        accent = 0xFFD88A72.toInt(),
        subtitleBg = 0xCC0E0D0C.toInt(),
        subtitleText = WARM_IVORY,
    )

    fun isLightCanvas(colors: VideoThemeColors): Boolean {
        val c = colors.canvas
        val r = (c ushr 16) and 0xFF
        val g = (c ushr 8) and 0xFF
        val b = c and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000 >= 128
    }

    /** Dark-based themes flip to warm archival paper; light-based themes flip to deep obsidian. */
    fun contrastFor(base: VideoThemeColors): VideoThemeColors =
        if (isLightCanvas(base)) OBSIDIAN_CONTRAST else PAPER_CONTRAST

    /**
     * Swiss magazine brightness rhythm: for 3+ scene videos without full-bleed photography,
     * `QUOTE` and odd-indexed `TIMELINE_STEPS` switch to the high-contrast companion palette.
     */
    fun usesContrastPalette(
        slide: VideoSlideSpec,
        slideIndex: Int,
        slideCount: Int,
        hasFullBleedPhoto: Boolean,
    ): Boolean {
        if (slideCount < 3 || hasFullBleedPhoto) return false
        return when (slide.layout) {
            VideoSlideLayout.QUOTE -> true
            VideoSlideLayout.TIMELINE_STEPS -> slideIndex % 2 == 1
            else -> false
        }
    }
}

/**
 * Free-canvas programmatic motion graphics renderer for Abel's three-track editorial system:
 * - Keynote / Linear tech depth: studio spotlight + diagonal light shaft + bottom vignette + film grain
 * - Swiss magazine contrast: archival-paper / obsidian companion palettes on QUOTE & odd TIMELINE_STEPS
 * - Cinematic full-bleed photography with velvet vignette + frameless lower-third captions
 *
 * Supports:
 * - Frameless editorial layouts (`KPI_HERO`, `BAR_CHART`, `COMPARE_SPLIT`, `TIMELINE_STEPS`, `VECTOR_CANVAS`)
 *   plus full backwards compatibility with `TITLE`, `BULLETS`, `QUOTE`, `IMAGE_CAPTION`
 * - Arbitrary 0..1000 `MotionLayer` overlays with `PathMeasure` SVG stroke draw-on, animated counters,
 *   progress rings, easing curves, and gentle ambient float
 * - Double-buffered 0.38s inter-slide transitions (`CROSSFADE`, `SLIDE_UP`, `ZOOM_DISSOLVE`, `WIPE_UP`, `PUSH_LEFT`)
 * - Direct `drawCompositeFrame(canvas, ...)` entry point for zero-copy `MediaCodec.createInputSurface()`
 */
class VideoSlideCanvasRenderer(
    private val widthPx: Int,
    private val heightPx: Int,
    private val theme: VideoVisualTheme,
    private val slides: List<VideoSlideSpec>,
    private val htmlFrameProvider: HtmlFrameProvider? = null,
    private val filmStyleBible: FilmStyleBible = FilmStyleBible(),
    private val slideCinemaSpecs: Map<Int, SlideCinemaSpec> = emptyMap(),
    private val audioRmsProvider: ((slideIndex: Int, slideProgress: Float) -> Float)? = null,
    private val videoClipFrameProvider: ((slideIndex: Int, slideProgress: Float) -> Bitmap?)? = null,
) : AutoCloseable {
    private val baseColors = VideoThemePalette.colorsFor(theme)
    private var palette: VideoThemeColors = baseColors
    private val mainBitmap: Bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    private val mainCanvas: Canvas = Canvas(mainBitmap)
    private val prevBitmap: Bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    private val prevCanvas: Canvas = Canvas(prevBitmap)
    private val currBitmap: Bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    private val currCanvas: Canvas = Canvas(currBitmap)
    private val argbBuffer = IntArray(widthPx * heightPx)

    private val decodedImages = HashMap<Int, Bitmap?>()
    private val compareLeftImages = HashMap<Int, Bitmap?>()
    private val compareRightImages = HashMap<Int, Bitmap?>()
    private val parsedSvgPaths = HashMap<String, List<SvgPathCommand>?>()

    // Adjacent HTML_CANVAS -> HTML_CANVAS transition cache: keeps the previous slide's final composite
    // frame so WebView is not re-rendered on every transition frame. Recycled in close().
    private var cachedPrevSlideIndex: Int = -1
    private var cachedPrevBitmap: Bitmap? = null
    private var posterCoverMode: Boolean = false
    private var activeTitleFx: VideoTitleFx = VideoTitleFx.NONE
    private var currentDrawGlobalProgress: Float = 0f
    private var activeLetterboxInset: Float = 0f

    private val noiseBitmap: Bitmap = createFilmGrainNoiseBitmap()
    private val noisePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = BitmapShader(noiseBitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        alpha = NOISE_OVERLAY_ALPHA
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val partialPath = Path()
    private val pathMeasure = PathMeasure()
    private val rect = RectF()
    private val isLandscape = widthPx > heightPx

    init {
        slides.forEachIndexed { idx, slide ->
            slide.imagePath?.takeIf { it.isNotBlank() }?.let { path ->
                decodedImages[idx] = decodeBoundedBitmap(path, widthPx, heightPx)
            }
            slide.compareLeft?.imagePath?.takeIf { it.isNotBlank() }?.let { path ->
                compareLeftImages[idx] = decodeBoundedBitmap(path, widthPx, heightPx / 2)
            }
            slide.compareRight?.imagePath?.takeIf { it.isNotBlank() }?.let { path ->
                compareRightImages[idx] = decodeBoundedBitmap(path, widthPx, heightPx / 2)
            }
            slide.motionLayers.forEach { layer ->
                if (layer.kind == MotionLayerKind.SVG_PATH && !layer.pathData.isNullOrBlank()) {
                    parsedSvgPaths.getOrPut(layer.pathData) { SvgPathParser.parseNormalized(layer.pathData) }
                }
            }
        }
    }

    /** Software YUV fallback entry point returning ARGB pixels for the composed frame. */
    fun renderFrame(
        slideIndex: Int,
        slideProgress: Float,
        globalProgress: Float,
        prevSlideIndex: Int? = null,
        transitionProgress: Float = 1f,
        transitionKind: VideoTransitionKind = VideoTransitionKind.CROSSFADE,
    ): IntArray {
        drawCompositeFrame(
            target = mainCanvas,
            slideIndex = slideIndex,
            slideProgress = slideProgress,
            globalProgress = globalProgress,
            prevSlideIndex = prevSlideIndex,
            transitionProgress = transitionProgress,
            transitionKind = transitionKind,
        )
        mainBitmap.getPixels(argbBuffer, 0, widthPx, 0, 0, widthPx, heightPx)
        return argbBuffer
    }

    /** Direct Canvas entry point used by both `InputSurface` hardware encoding and software fallback. */
    fun drawCompositeFrame(
        target: Canvas,
        slideIndex: Int,
        slideProgress: Float,
        globalProgress: Float,
        prevSlideIndex: Int? = null,
        transitionProgress: Float = 1f,
        transitionKind: VideoTransitionKind = VideoTransitionKind.CROSSFADE,
    ) {
        val t = transitionProgress.coerceIn(0f, 1f)
        if (prevSlideIndex == null || t >= 0.999f || prevSlideIndex == slideIndex || prevSlideIndex !in slides.indices) {
            drawSingleSlide(target, slideIndex, slideProgress, globalProgress)
            return
        }

        val prevIsHtmlCanvas = slides[prevSlideIndex].layout == VideoSlideLayout.HTML_CANVAS &&
            !slides[prevSlideIndex].htmlContent.isNullOrBlank()
        if (prevIsHtmlCanvas && htmlFrameProvider != null) {
            // Any transition leaving an HTML_CANVAS slide (to a Skia slide or another HTML_CANVAS
            // slide): reuse the cached last frame of the previous scene instead of driving the
            // offscreen WebView again on every transition frame (~9 redundant renders in 0.38s).
            var cached = cachedPrevBitmap
            if (cachedPrevSlideIndex != prevSlideIndex || cached == null || cached.isRecycled) {
                if (cached != null && !cached.isRecycled) cached.recycle()
                val fresh = runCatching { Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888) }.getOrNull()
                if (fresh != null) {
                    val freshCanvas = Canvas(fresh)
                    drawSingleSlide(freshCanvas, prevSlideIndex, 1f, (globalProgress - 0.02f).coerceIn(0f, 1f))
                    cachedPrevBitmap = fresh
                    cachedPrevSlideIndex = prevSlideIndex
                    cached = fresh
                } else {
                    cachedPrevBitmap = null
                    cachedPrevSlideIndex = -1
                    cached = null
                }
            }
            if (cached != null && !cached.isRecycled) {
                prevCanvas.drawColor(baseColors.canvas)
                bitmapPaint.colorFilter = null
                bitmapPaint.alpha = 255
                prevCanvas.drawBitmap(cached, 0f, 0f, bitmapPaint)
            } else {
                drawSingleSlide(prevCanvas, prevSlideIndex, 1f, (globalProgress - 0.02f).coerceIn(0f, 1f))
            }
        } else {
            drawSingleSlide(prevCanvas, prevSlideIndex, 1f, (globalProgress - 0.02f).coerceIn(0f, 1f))
        }
        drawSingleSlide(currCanvas, slideIndex, slideProgress, globalProgress)

        val eased = when (transitionKind) {
            VideoTransitionKind.CROSSFADE,
            VideoTransitionKind.WARM_FLASH,
            -> MotionEasing.EASE_IN_OUT_CUBIC.evaluate(t)
            VideoTransitionKind.SLIDE_UP,
            VideoTransitionKind.ZOOM_DISSOLVE,
            VideoTransitionKind.WIPE_UP,
            VideoTransitionKind.PUSH_LEFT,
            VideoTransitionKind.WHIP_ZOOM,
            VideoTransitionKind.LIGHT_LEAK_CUT,
            VideoTransitionKind.SHUTTER_WIPE,
            -> MotionEasing.EASE_OUT_EXPO.evaluate(t)
        }
        target.drawColor(baseColors.canvas)
        when (transitionKind) {
            VideoTransitionKind.CROSSFADE -> {
                bitmapPaint.alpha = ((1f - eased) * 255f).toInt().coerceIn(0, 255)
                target.drawBitmap(prevBitmap, 0f, 0f, bitmapPaint)
                bitmapPaint.alpha = (eased * 255f).toInt().coerceIn(0, 255)
                target.drawBitmap(currBitmap, 0f, 0f, bitmapPaint)
            }
            VideoTransitionKind.SLIDE_UP -> {
                val offset = (1f - eased) * heightPx * 0.24f
                bitmapPaint.alpha = ((1f - eased * 0.7f) * 255f).toInt().coerceIn(0, 255)
                target.save()
                target.translate(0f, -eased * heightPx * 0.14f)
                target.drawBitmap(prevBitmap, 0f, 0f, bitmapPaint)
                target.restore()

                bitmapPaint.alpha = (eased * 255f).toInt().coerceIn(0, 255)
                target.save()
                target.translate(0f, offset)
                target.drawBitmap(currBitmap, 0f, 0f, bitmapPaint)
                target.restore()
            }
            VideoTransitionKind.ZOOM_DISSOLVE -> {
                val prevScale = 1f + eased * 0.08f
                bitmapPaint.alpha = ((1f - eased) * 255f).toInt().coerceIn(0, 255)
                target.save()
                target.scale(prevScale, prevScale, widthPx / 2f, heightPx / 2f)
                target.drawBitmap(prevBitmap, 0f, 0f, bitmapPaint)
                target.restore()

                val currScale = 0.94f + eased * 0.06f
                bitmapPaint.alpha = (eased * 255f).toInt().coerceIn(0, 255)
                target.save()
                target.scale(currScale, currScale, widthPx / 2f, heightPx / 2f)
                target.drawBitmap(currBitmap, 0f, 0f, bitmapPaint)
                target.restore()
            }
            VideoTransitionKind.WIPE_UP -> {
                // Crisp curtain wipe: the new scene is revealed upward from the bottom edge.
                bitmapPaint.alpha = 255
                target.drawBitmap(prevBitmap, 0f, 0f, bitmapPaint)
                val revealTop = heightPx * (1f - eased)
                target.save()
                target.clipRect(0f, revealTop, widthPx.toFloat(), heightPx.toFloat())
                target.drawBitmap(currBitmap, 0f, 0f, bitmapPaint)
                target.restore()

                // Soft shadow just above the curtain seam
                val seamW = scale(30f)
                bgPaint.shader = LinearGradient(
                    0f, revealTop - seamW, 0f, revealTop,
                    intArrayOf(
                        withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0x00),
                        withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0x70),
                    ),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
                bgPaint.alpha = 255
                target.drawRect(0f, revealTop - seamW, widthPx.toFloat(), revealTop, bgPaint)

                // Glowing accent halo hugging the cut edge
                val glowH = scale(11f)
                bgPaint.shader = LinearGradient(
                    0f, revealTop - glowH, 0f, revealTop + glowH,
                    intArrayOf(
                        withAlpha(palette.accent, 0x00),
                        withAlpha(palette.accent, 0x55),
                        withAlpha(palette.accent, 0x00),
                    ),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
                target.drawRect(0f, revealTop - glowH, widthPx.toFloat(), revealTop + glowH, bgPaint)

                // Razor-thin warm ivory glint on the seam
                bgPaint.shader = LinearGradient(
                    0f, 0f, widthPx.toFloat(), 0f,
                    intArrayOf(
                        withAlpha(VideoEditorialPalette.WARM_IVORY, 0x00),
                        withAlpha(VideoEditorialPalette.WARM_IVORY, 0xD0),
                        withAlpha(VideoEditorialPalette.WARM_IVORY, 0x00),
                    ),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
                target.drawRect(0f, revealTop - scale(1.3f), widthPx.toFloat(), revealTop + scale(1.3f), bgPaint)
                bgPaint.shader = null
            }
            VideoTransitionKind.PUSH_LEFT -> {
                // Horizontal magazine page turn: previous scene pushes off left, next enters from right.
                val prevX = -eased * widthPx
                val currX = widthPx - eased * widthPx
                bitmapPaint.alpha = 255
                target.save()
                target.translate(prevX, 0f)
                target.drawBitmap(prevBitmap, 0f, 0f, bitmapPaint)
                target.restore()
                target.save()
                target.translate(currX, 0f)
                target.drawBitmap(currBitmap, 0f, 0f, bitmapPaint)
                target.restore()
                if (currX > 0f && currX < widthPx) {
                    val shadowW = scale(46f)
                    bgPaint.shader = LinearGradient(
                        currX - shadowW, 0f, currX, 0f,
                        intArrayOf(
                            withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0x00),
                            withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0x80),
                        ),
                        floatArrayOf(0f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    bgPaint.alpha = 255
                    target.drawRect(currX - shadowW, 0f, currX, heightPx.toFloat(), bgPaint)
                    val innerShadowW = shadowW * 0.6f
                    bgPaint.shader = LinearGradient(
                        currX, 0f, currX + innerShadowW, 0f,
                        intArrayOf(
                            withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0x60),
                            withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0x00),
                        ),
                        floatArrayOf(0f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    target.drawRect(currX, 0f, currX + innerShadowW, heightPx.toFloat(), bgPaint)
                    bgPaint.shader = LinearGradient(
                        0f, 0f, 0f, heightPx.toFloat(),
                        intArrayOf(
                            withAlpha(VideoEditorialPalette.WARM_IVORY, 0x00),
                            withAlpha(VideoEditorialPalette.WARM_IVORY, 0x90),
                            withAlpha(VideoEditorialPalette.WARM_IVORY, 0x00),
                        ),
                        floatArrayOf(0f, 0.5f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    target.drawRect(currX - scale(1.2f), 0f, currX + scale(1.2f), heightPx.toFloat(), bgPaint)
                    bgPaint.shader = null
                }
            }
            VideoTransitionKind.WARM_FLASH -> {
                // Warm light flash cut: a soft ivory-terracotta flash peaks mid-cut while the next scene snaps in.
                bitmapPaint.alpha = ((1f - eased) * 255f).toInt().coerceIn(0, 255)
                target.drawBitmap(prevBitmap, 0f, 0f, bitmapPaint)
                val flash = sin(t * PI).toFloat().coerceIn(0f, 1f)
                val currScale = 1f + 0.035f * eased
                bitmapPaint.alpha = (eased * 255f).toInt().coerceIn(0, 255)
                target.save()
                target.scale(currScale, currScale, widthPx / 2f, heightPx / 2f)
                target.drawBitmap(currBitmap, 0f, 0f, bitmapPaint)
                target.restore()
                if (flash > 0.01f) {
                    bgPaint.shader = RadialGradient(
                        widthPx * 0.5f, heightPx * 0.42f, maxOf(widthPx, heightPx) * 0.78f,
                        intArrayOf(
                            withAlpha(0xFFF3DCC6.toInt(), (flash * 0xD8).toInt().coerceIn(0, 255)),
                            withAlpha(0xFFE48462.toInt(), (flash * 0x8C).toInt().coerceIn(0, 255)),
                            withAlpha(0xFFE48462.toInt(), 0x00),
                        ),
                        floatArrayOf(0f, 0.46f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    bgPaint.alpha = 255
                    target.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), bgPaint)
                    bgPaint.shader = null
                }
            }
            VideoTransitionKind.WHIP_ZOOM -> {
                // Whip pan + punch-in: the previous scene whips off left while the next snaps in from the right.
                val prevScale = 1f + eased * 0.30f
                val prevShift = -eased * widthPx * 0.55f
                bitmapPaint.alpha = ((1f - eased * 0.85f) * 255f).toInt().coerceIn(0, 255)
                target.save()
                target.translate(prevShift, 0f)
                target.scale(prevScale, prevScale, widthPx / 2f, heightPx / 2f)
                target.drawBitmap(prevBitmap, 0f, 0f, bitmapPaint)
                target.restore()

                val currScale = 0.80f + 0.20f * eased
                val currShift = (1f - eased) * widthPx * 0.42f
                bitmapPaint.alpha = (eased * 255f).toInt().coerceIn(0, 255)
                target.save()
                target.translate(currShift, 0f)
                target.scale(currScale, currScale, widthPx / 2f, heightPx / 2f)
                target.drawBitmap(currBitmap, 0f, 0f, bitmapPaint)
                target.restore()
                bitmapPaint.alpha = 255

                // Horizontal motion-whip streaks (warm ivory, low alpha)
                val streakAlpha = (sin(t * PI).toFloat().coerceIn(0f, 1f) * 0x66).toInt().coerceIn(0, 255)
                if (streakAlpha > 0) {
                    bgPaint.shader = null
                    bgPaint.color = withAlpha(VideoEditorialPalette.WARM_IVORY, streakAlpha)
                    val streakH = scale(2.2f)
                    for (i in 0 until 14) {
                        val frac = ((i * 37) % 100) / 100f
                        val sy = heightPx * frac
                        val len = widthPx * (0.18f + 0.30f * (((i * 53) % 100) / 100f))
                        val sx = if (i % 2 == 0) {
                            -len * 0.4f - eased * widthPx * 0.3f
                        } else {
                            widthPx - len * 0.6f + eased * widthPx * 0.3f
                        }
                        target.drawRoundRect(sx, sy, sx + len, sy + streakH, streakH, streakH, bgPaint)
                    }
                }
            }
            VideoTransitionKind.LIGHT_LEAK_CUT -> {
                // Warm film light-leak seam sweeps diagonally across the cut, dissolving into the next scene.
                bitmapPaint.alpha = 255
                target.drawBitmap(prevBitmap, 0f, 0f, bitmapPaint)
                val slant = heightPx * 0.42f
                val front = -slant * 0.35f + eased * (widthPx + slant * 1.35f)
                target.save()
                clipPath.reset()
                clipPath.moveTo(0f, 0f)
                clipPath.lineTo(front, 0f)
                clipPath.lineTo(front - slant, heightPx.toFloat())
                clipPath.lineTo(0f, heightPx.toFloat())
                clipPath.close()
                target.clipPath(clipPath)
                bitmapPaint.alpha = 255
                target.drawBitmap(currBitmap, 0f, 0f, bitmapPaint)
                target.restore()

                val seamAlpha = (sin(t * PI).toFloat().coerceIn(0f, 1f) * 0.9f + 0.1f).coerceIn(0f, 1f)
                if (front > -slant && front < widthPx + slant) {
                    strokePaint.shader = null
                    strokePaint.alpha = 255
                    val passes = arrayOf(
                        scale(240f) to withAlpha(0xFFE48462.toInt(), (0x30 * seamAlpha).toInt().coerceIn(0, 255)),
                        scale(132f) to withAlpha(0xFFE7B37A.toInt(), (0x66 * seamAlpha).toInt().coerceIn(0, 255)),
                        scale(52f) to withAlpha(0xFFF7D2B2.toInt(), (0xAA * seamAlpha).toInt().coerceIn(0, 255)),
                        scale(12f) to withAlpha(VideoEditorialPalette.WARM_IVORY, (0xE0 * seamAlpha).toInt().coerceIn(0, 255)),
                    )
                    for ((lineWidth, lineColor) in passes) {
                        strokePaint.color = lineColor
                        strokePaint.strokeWidth = lineWidth
                        target.drawLine(front, 0f, front - slant, heightPx.toFloat(), strokePaint)
                    }
                    strokePaint.alpha = 255
                }
            }
            VideoTransitionKind.SHUTTER_WIPE -> {
                // Geometric aperture shutter: warm-glowing blades part from the center to reveal the next scene.
                bitmapPaint.alpha = 255
                target.drawBitmap(prevBitmap, 0f, 0f, bitmapPaint)
                val centerX = widthPx / 2f
                val apertureW = widthPx * 0.5f * eased
                target.save()
                target.clipRect(centerX - apertureW, 0f, centerX + apertureW, heightPx.toFloat())
                target.drawBitmap(currBitmap, 0f, 0f, bitmapPaint)
                target.restore()

                val slatCount = 6
                val slatH = heightPx.toFloat() / slatCount
                val slatAlpha = (0x88 * (1f - eased)).toInt().coerceIn(0, 255)
                if (slatAlpha > 0) {
                    bgPaint.shader = null
                    bgPaint.color = withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, slatAlpha)
                    for (i in 1 until slatCount) {
                        val slatY = i * slatH
                        target.drawRect(centerX - apertureW, slatY - scale(1.2f), centerX + apertureW, slatY + scale(1.2f), bgPaint)
                    }
                }
                if (eased < 0.995f) {
                    val edgeW = scale(2.4f)
                    val glowW = scale(26f)
                    val edgeAlpha = (0xCC * (1f - eased * 0.4f)).toInt().coerceIn(0, 255)
                    for (edgeX in floatArrayOf(centerX - apertureW, centerX + apertureW)) {
                        if (edgeX <= 0f || edgeX >= widthPx) continue
                        bgPaint.shader = null
                        bgPaint.color = withAlpha(VideoEditorialPalette.WARM_IVORY, edgeAlpha)
                        target.drawRect(edgeX - edgeW, 0f, edgeX + edgeW, heightPx.toFloat(), bgPaint)
                        bgPaint.shader = LinearGradient(
                            edgeX - glowW, 0f, edgeX + glowW, 0f,
                            intArrayOf(
                                withAlpha(palette.accent, 0x00),
                                withAlpha(palette.accent, 0x66),
                                withAlpha(palette.accent, 0x00),
                            ),
                            floatArrayOf(0f, 0.5f, 1f),
                            Shader.TileMode.CLAMP,
                        )
                        bgPaint.alpha = 255
                        target.drawRect(edgeX - glowW, 0f, edgeX + glowW, heightPx.toFloat(), bgPaint)
                        bgPaint.shader = null
                    }
                }
            }
        }
        bitmapPaint.alpha = 255
    }

    fun saveThumbnailPng(outputFile: File): Boolean {
        drawSingleSlide(mainCanvas, 0, slideProgress = 0.74f, globalProgress = 0.12f)
        return runCatching {
            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { out ->
                mainBitmap.compress(Bitmap.CompressFormat.PNG, 92, out)
            }
            outputFile.isFile && outputFile.length() > 0L
        }.getOrDefault(false)
    }

    /** 2x2 keyframe storyboard wall sampled at slideProgress = 0.55, saved as a PNG contact sheet. */
    fun renderPreviewStripPng(outputFile: File): Boolean {
        if (slides.isEmpty()) return false
        val cellW = (widthPx / 2).coerceAtLeast(1)
        val cellH = (heightPx / 2).coerceAtLeast(1)
        val stripW = cellW * 2
        val stripH = cellH * 2
        var strip: Bitmap? = null
        var scratch: Bitmap? = null
        val ok = runCatching {
            strip = Bitmap.createBitmap(stripW, stripH, Bitmap.Config.ARGB_8888)
            scratch = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
            val stripCanvas = Canvas(strip!!)
            val scratchCanvas = Canvas(scratch!!)
            stripCanvas.drawColor(VideoEditorialPalette.WARM_OBSIDIAN)
            val count = slides.size
            val indices = if (count <= 4) {
                (0 until count).toList()
            } else {
                listOf(0, count / 3, (count * 2) / 3, count - 1).distinct()
            }
            val gap = (min(widthPx, heightPx) * 0.012f).toInt().coerceAtLeast(2)
            val slots = arrayOf(0 to 0, 1 to 0, 0 to 1, 1 to 1)
            indices.take(4).forEachIndexed { slot, slideIdx ->
                val globalP = ((slideIdx + 0.55f) / count.coerceAtLeast(1)).coerceIn(0f, 1f)
                drawSingleSlide(scratchCanvas, slideIdx, 0.55f, globalP)
                val cellX = slots[slot].first * cellW
                val cellY = slots[slot].second * cellH
                val dst = RectF(
                    (cellX + gap).toFloat(),
                    (cellY + gap).toFloat(),
                    (cellX + cellW - gap).toFloat(),
                    (cellY + cellH - gap).toFloat(),
                )
                bitmapPaint.colorFilter = null
                bitmapPaint.alpha = 255
                stripCanvas.drawBitmap(scratch!!, null, dst, bitmapPaint)
            }
            strokePaint.shader = null
            strokePaint.color = withAlpha(VideoEditorialPalette.WARM_IVORY, 0x55)
            strokePaint.alpha = 255
            strokePaint.strokeWidth = gap.toFloat()
            stripCanvas.drawLine(cellW.toFloat(), 0f, cellW.toFloat(), stripH.toFloat(), strokePaint)
            stripCanvas.drawLine(0f, cellH.toFloat(), stripW.toFloat(), cellH.toFloat(), strokePaint)
            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { out ->
                strip!!.compress(Bitmap.CompressFormat.PNG, 92, out)
            }
            outputFile.isFile && outputFile.length() > 0L
        }.getOrDefault(false)
        strip?.let { bmp -> if (!bmp.isRecycled) bmp.recycle() }
        scratch?.let { bmp -> if (!bmp.isRecycled) bmp.recycle() }
        return ok
    }

    /** Subtitle-free cinematic poster cover rendered from the most photographic slide (or slide 0). */
    fun savePosterCoverPng(outputFile: File): Boolean {
        if (slides.isEmpty()) return false
        val coverIndex = slides.indexOfFirst { candidate ->
            !candidate.imagePath.isNullOrBlank() ||
                !candidate.videoClipPath.isNullOrBlank() ||
                candidate.layout == VideoSlideLayout.IMAGE_CAPTION ||
                candidate.layout == VideoSlideLayout.VIDEO_CLIP
        }.let { found -> if (found >= 0) found else 0 }
        return runCatching {
            posterCoverMode = true
            try {
                val globalP = ((coverIndex + 0.58f) / slides.size.coerceAtLeast(1)).coerceIn(0f, 1f)
                drawSingleSlide(mainCanvas, coverIndex, 0.58f, globalP)
            } finally {
                posterCoverMode = false
            }
            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { out ->
                mainBitmap.compress(Bitmap.CompressFormat.PNG, 94, out)
            }
            outputFile.isFile && outputFile.length() > 0L
        }.getOrDefault(false)
    }

    override fun close() {
        listOf(decodedImages, compareLeftImages, compareRightImages).forEach { map ->
            map.values.forEach { bmp -> if (bmp != null && !bmp.isRecycled) bmp.recycle() }
            map.clear()
        }
        cachedPrevBitmap?.let { bmp -> if (!bmp.isRecycled) bmp.recycle() }
        cachedPrevBitmap = null
        cachedPrevSlideIndex = -1
        noisePaint.shader = null
        if (!noiseBitmap.isRecycled) noiseBitmap.recycle()
        listOf(mainBitmap, prevBitmap, currBitmap).forEach { bmp ->
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun resolveSlidePalette(slideIndex: Int): VideoThemeColors {
        val slide = slides.getOrNull(slideIndex) ?: return baseColors
        val photo = decodedImages[slideIndex]
        val hasPhoto = photo != null && !photo.isRecycled
        return if (VideoEditorialPalette.usesContrastPalette(slide, slideIndex, slides.size, hasPhoto)) {
            VideoEditorialPalette.contrastFor(baseColors)
        } else {
            baseColors
        }
    }

    private fun renderHtmlCanvasFrame(
        slide: VideoSlideSpec,
        slideIndex: Int,
        slideProgress: Float,
    ): Bitmap? {
        if (slide.layout != VideoSlideLayout.HTML_CANVAS) return null
        val html = slide.htmlContent?.takeIf { it.isNotBlank() } ?: return null
        val provider = htmlFrameProvider ?: return null
        val localTimeSec = slideProgress.coerceIn(0f, 1f) * slide.durationMs / 1000.0
        val safeProgress = slideProgress.coerceIn(0f, 1f)
        val audioRms = resolveAudioRms(slideIndex, safeProgress)
        val assets = buildHtmlAssetDataUris(slideIndex)
        return try {
            if (audioRms > 0f || assets.isNotEmpty()) {
                provider.renderSlideFrame(slideIndex, html, localTimeSec, safeProgress, audioRms, assets)
            } else {
                provider.renderSlideFrame(slideIndex, html, localTimeSec, slideProgress)
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun resolveAudioRms(slideIndex: Int, slideProgress: Float): Float {
        val provider = audioRmsProvider ?: return 0f
        val raw = try {
            provider.invoke(slideIndex, slideProgress)
        } catch (_: Throwable) {
            Float.NaN
        }
        return if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
    }

    /** Encodes the slide's photo as a bounded data:image/jpeg URI for `window.__assets.bg` injection. */
    private fun buildHtmlAssetDataUris(slideIndex: Int): Map<String, String> {
        val bmp = decodedImages[slideIndex]?.takeIf { !it.isRecycled } ?: return emptyMap()
        return try {
            val out = java.io.ByteArrayOutputStream()
            if (bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)) {
                val bytes = out.toByteArray()
                if (bytes.isNotEmpty() && bytes.size <= 384 * 1024) {
                    mapOf(
                        "bg" to "data:image/jpeg;base64," +
                            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP),
                    )
                } else {
                    emptyMap()
                }
            } else {
                emptyMap()
            }
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun resolveCameraFrame(
        slide: VideoSlideSpec,
        shotPreset: CameraShotPreset?,
        cinemaSpec: SlideCinemaSpec,
        slideProgress: Float,
        globalProgress: Float,
    ): CameraFrameTransform {
        val cam = slide.camera.clamped()
        if (shotPreset != null) {
            return CinematicLightingEngine.evaluateCameraFrame(
                preset = shotPreset,
                baseRig = cam,
                slideProgress = slideProgress,
                globalProgress = globalProgress,
                widthPx = widthPx,
                heightPx = heightPx,
                focalX = cinemaSpec.focalX,
                focalY = cinemaSpec.focalY,
            )
        }
        val camT = MotionEasing.EASE_IN_OUT_CUBIC.evaluate(slideProgress.coerceIn(0f, 1f))
        val camZoom = cam.zoomFrom + (cam.zoomTo - cam.zoomFrom) * camT
        val camPanX = (cam.panXFrom + (cam.panXTo - cam.panXFrom) * camT) * (widthPx / 1_000f)
        val camPanY = (cam.panYFrom + (cam.panYTo - cam.panYFrom) * camT) * (heightPx / 1_000f)
        return CameraFrameTransform(scale = camZoom, panX = camPanX, panY = camPanY)
    }

    private fun drawSingleSlide(canvas: Canvas, slideIndex: Int, slideProgress: Float, globalProgress: Float) {
        val slide = slides[slideIndex]
        palette = resolveSlidePalette(slideIndex)
        currentDrawGlobalProgress = globalProgress
        val cinemaSpec = slideCinemaSpecs[slideIndex] ?: SlideCinemaSpec()
        activeTitleFx = cinemaSpec.titleFx
        val rig = cinemaSpec.lightRig ?: filmStyleBible.lightRig
        val look = cinemaSpec.look ?: filmStyleBible.look
        val letterboxEnabled = cinemaSpec.letterbox ?: filmStyleBible.letterboxEnabled
        val safeProgress = if (slideProgress.isFinite()) slideProgress.coerceIn(0f, 1f) else 0f
        val audioRms = resolveAudioRms(slideIndex, safeProgress)
        val pad = scale(if (isLandscape) 64f else 56f)
        val entryEased = MotionEasing.EASE_OUT_CUBIC.evaluate((slideProgress / 0.22f).coerceIn(0f, 1f))
        val entryAlpha = (entryEased * 255f).toInt().coerceIn(0, 255)
        val entryOffset = (1f - entryEased) * scale(24f)
        val contentWidth = (widthPx - pad * 2f).toInt().coerceAtLeast(100)

        // 0. Cinematic virtual camera: shot preset (or legacy rig interpolation) + optional bass pulse shake.
        val shotPreset = cinemaSpec.shotPreset
            ?: slide.camera.shotPreset?.let { CameraShotPreset.parse(it) }
        val frame = resolveCameraFrame(slide, shotPreset, cinemaSpec, slideProgress, globalProgress)
        val focusX = (cinemaSpec.focalX.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f) * widthPx
        val focusY = (cinemaSpec.focalY.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.42f) * heightPx
        val bassShake = VideoOverlayFxRenderer.computeBassShakeOffset(cinemaSpec.overlayFx, audioRms, safeProgress)
        val bassShiftX = scale(bassShake.first)
        val bassShiftY = scale(bassShake.second)

        // 1. Studio-lit / archival-paper backdrop (no PPT chrome, no flat grid)
        drawAmbientBackdrop(canvas, globalProgress, slideIndex)

        // 1b. Optional offscreen WebView full-bleed HTML_CANVAS frame (falls back to drawTitleLayout).
        val htmlFrame = renderHtmlCanvasFrame(slide, slideIndex, slideProgress)
        val drewHtmlCanvas = htmlFrame != null && !htmlFrame.isRecycled
        val explicitSlideLightRig = !slide.lightRig.isNullOrBlank()
        val explicitSlideOverlayFx = !slide.overlayFx.isNullOrBlank()
        val effectiveLetterbox = if (drewHtmlCanvas) (slide.letterbox == true) else letterboxEnabled
        val letterboxInset = CinematicLightingEngine.letterboxInsetPx(heightPx, effectiveLetterbox)
        activeLetterboxInset = letterboxInset
        val clipFrame = runCatching { videoClipFrameProvider?.invoke(slideIndex, safeProgress) }
            .getOrNull()
            ?.takeIf { !it.isRecycled }
        if (drewHtmlCanvas) {
            // Self-luminous HTML_CANVAS frames are full-bleed with their own baked lighting; skip the
            // outer back-light wash so no global studio/golden wash bleeds over canvas pixels.
            // Full-frame bitmap bypasses the 2.5D camera stage so WebView pixels stay pixel-exact;
            // chapter chrome, frameless subtitle and film grain are still overlaid below.
            if (htmlFrame.width == widthPx && htmlFrame.height == heightPx) {
                canvas.drawBitmap(htmlFrame, 0f, 0f, bitmapPaint)
            } else {
                val dst = RectF(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
                canvas.drawBitmap(htmlFrame, null, dst, bitmapPaint)
            }
        } else {
            val bgPhoto = decodedImages[slideIndex]?.takeIf { !it.isRecycled }
            val hasMedia = clipFrame != null || bgPhoto != null

            // 2. Optional full-bleed video clip frame (graded) or Ken Burns photography behind typography
            if (clipFrame != null) {
                drawGradedClipFrame(
                    canvas = canvas,
                    frameBitmap = clipFrame,
                    cameraFrame = frame,
                    look = look,
                    alpha = 255,
                    vignetteStrength = if (slide.layout == VideoSlideLayout.IMAGE_CAPTION) 1.08f else 0.80f,
                    darkScrim = slide.layout == VideoSlideLayout.IMAGE_CAPTION,
                )
            } else if (bgPhoto != null) {
                if (slide.layout == VideoSlideLayout.IMAGE_CAPTION) {
                    drawKenBurnsPhoto(
                        canvas = canvas,
                        photo = bgPhoto,
                        slideProgress = slideProgress,
                        alpha = 255,
                        vignetteStrength = 1.08f,
                        darkScrim = true,
                        cameraFrame = if (shotPreset != null) frame else null,
                        look = look,
                    )
                } else {
                    drawKenBurnsPhoto(
                        canvas = canvas,
                        photo = bgPhoto,
                        slideProgress = slideProgress,
                        alpha = 215,
                        vignetteStrength = 0.80f,
                        darkScrim = false,
                        cameraFrame = if (shotPreset != null) frame else null,
                        look = look,
                    )
                }
            }

            // 2b. Cinematic back light wash (studio rim / god rays / gobo / anamorphic / golden / candle)
            CinematicLightingEngine.drawBackLighting(
                canvas,
                rig,
                filmStyleBible.keyLightSide,
                widthPx,
                heightPx,
                safeProgress,
                globalProgress,
                audioRms,
                palette,
            )
            if (hasMedia) {
                rect.set(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
                CinematicLightingEngine.drawRimHighlightRect(
                    canvas,
                    rect,
                    0f,
                    filmStyleBible.keyLightSide,
                    palette.accent,
                    VideoEditorialPalette.WARM_IVORY,
                    0x5C,
                )
            }

            // 3. Apply 2.5D virtual camera rig (mid parallax layer) to the main visual stage.
            // Keep native V3 typography/chrome inside the letterbox safe area when matte bars are active.
            val contentLeft = pad
            val stageTop = if (effectiveLetterbox) {
                maxOf(scale(if (isLandscape) 64f else 104f), letterboxInset + scale(24f)) + entryOffset
            } else {
                scale(if (isLandscape) 64f else 104f) + entryOffset
            }
            val stageBottom = if (effectiveLetterbox) {
                minOf(heightPx - scale(if (isLandscape) 122f else 232f), heightPx - letterboxInset - scale(76f))
            } else {
                heightPx - scale(if (isLandscape) 122f else 232f)
            }
            val stageHeight = (stageBottom - stageTop).coerceAtLeast(160f)

            canvas.save()
            canvas.translate(frame.panX + bassShiftX, frame.panY + bassShiftY)
            if (frame.rotationDeg != 0f) {
                canvas.rotate(frame.rotationDeg, focusX, focusY)
            }
            canvas.scale(frame.scale, frame.scale, focusX, focusY)

            when (slide.layout) {
                VideoSlideLayout.KPI_HERO -> drawKpiHeroLayout(canvas, slide, contentLeft, stageTop, contentWidth, stageHeight, slideProgress, entryAlpha)
                VideoSlideLayout.BAR_CHART -> drawBarChartLayout(canvas, slide, contentLeft, stageTop, contentWidth, stageHeight, slideProgress, entryAlpha)
                VideoSlideLayout.COMPARE_SPLIT -> drawCompareSplitLayout(canvas, slideIndex, slide, contentLeft, stageTop, contentWidth, stageHeight, slideProgress, entryAlpha)
                VideoSlideLayout.TIMELINE_STEPS -> drawTimelineStepsLayout(canvas, slide, contentLeft, stageTop, contentWidth, stageHeight, slideProgress, entryAlpha)
                VideoSlideLayout.VECTOR_CANVAS -> drawVectorCanvasLayout(canvas, slide, contentLeft, stageTop, contentWidth, slideHeight = stageHeight, slideProgress = slideProgress, globalProgress = globalProgress, entryAlpha = entryAlpha)
                VideoSlideLayout.TITLE -> drawTitleLayout(canvas, slide, contentLeft, stageTop, contentWidth, stageHeight, slideProgress, entryAlpha)
                VideoSlideLayout.BULLETS -> drawBulletsLayout(canvas, slide, contentLeft, stageTop, contentWidth, slideProgress, entryAlpha)
                VideoSlideLayout.QUOTE -> drawQuoteLayout(canvas, slide, contentLeft, stageTop, contentWidth, stageHeight, slideProgress, entryAlpha)
                VideoSlideLayout.IMAGE_CAPTION -> drawImageCaptionLayout(canvas, slideIndex, slide, contentLeft, stageTop, contentWidth, stageHeight, slideProgress, entryAlpha)
                VideoSlideLayout.VIDEO_CLIP -> drawImageCaptionLayout(canvas, slideIndex, slide, contentLeft, stageTop, contentWidth, stageHeight, slideProgress, entryAlpha)
                VideoSlideLayout.HTML_CANVAS -> drawTitleLayout(canvas, slide, contentLeft, stageTop, contentWidth, stageHeight, slideProgress, entryAlpha)
            }

            // Overlay free-canvas motion layers on any layout (except VECTOR_CANVAS which already drew them).
            if (slide.layout != VideoSlideLayout.VECTOR_CANVAS && slide.motionLayers.isNotEmpty()) {
                drawMotionLayers(canvas, slide.motionLayers, slideProgress, globalProgress)
            }

            canvas.restore()
        }

        if (!posterCoverMode) {
            // 4. Minimal Swiss registration crosshairs only on data/vector scenes
            if (slide.layout == VideoSlideLayout.KPI_HERO ||
                slide.layout == VideoSlideLayout.BAR_CHART ||
                slide.layout == VideoSlideLayout.VECTOR_CANVAS
            ) {
                drawRegistrationCrosshairs(canvas, pad)
            }

            // 5. Razor-thin segmented chapter progress bar + tiny monospace page number
            drawMagazineChrome(canvas, slideIndex, pad, globalProgress)

            // 6. Frameless cinematic subtitle over a soft dark scrim (fore parallax layer)
            val chunks = VideoSubtitleChunker.splitIntoChunks(slide.narration)
            if (chunks.isNotEmpty()) {
                val activeText = VideoSubtitleChunker.activeChunk(chunks, slideProgress)
                val localP = VideoSubtitleChunker.activeChunkLocalProgress(chunks, slideProgress)
                val chunkAlpha = if (chunks.size == 1) {
                    entryAlpha
                } else {
                    (((localP / 0.16f).coerceIn(0.25f, 1f)) * entryAlpha).toInt().coerceIn(0, 255)
                }
                val popOffset = if (chunks.size == 1) 0f else (1f - MotionEasing.EASE_OUT_CUBIC.evaluate((localP / 0.22f).coerceIn(0f, 1f))) * scale(14f)
                val subtitleY = if (effectiveLetterbox) {
                    minOf(heightPx - scale(if (isLandscape) 128f else 204f), heightPx - letterboxInset - scale(36f)) + popOffset
                } else {
                    heightPx - scale(if (isLandscape) 128f else 204f) + popOffset
                }
                canvas.save()
                canvas.translate(
                    frame.parallaxForeShiftX + bassShiftX * 0.5f,
                    frame.parallaxForeShiftY + bassShiftY * 0.5f,
                )
                drawFloatingSubtitle(canvas, activeText, pad, subtitleY, contentWidth, chunkAlpha)
                canvas.restore()
            }
        }

        // 7. Dynamic overlay FX layer (warm bokeh / light leak / 8mm grain / bass pulse / glitch / petals / speed lines).
        // HTML_CANVAS is self-luminous: only honor a per-slide explicit overlayFx, never a global inherited FX.
        if (cinemaSpec.overlayFx != VideoOverlayFx.NONE && (!drewHtmlCanvas || explicitSlideOverlayFx)) {
            VideoOverlayFxRenderer.drawOverlayFx(
                canvas = canvas,
                fx = cinemaSpec.overlayFx,
                widthPx = widthPx,
                heightPx = heightPx,
                slideProgress = safeProgress,
                globalProgress = globalProgress,
                audioRms = audioRms,
                palette = palette,
                alpha = 1f,
            )
        }

        // 8. Foreground optics: direction key + rim, Tyndall beams + in-beam dust, drifting gobo, anamorphic streak, candle pool.
        // HTML_CANVAS softens explicit per-slide optics and passes 0f when the rig is merely global-inherited
        // (zero fake sun / rays / hard patches over self-luminous canvas pixels); native slides keep full 1f.
        CinematicLightingEngine.drawForeLightingAndOptics(
            canvas,
            rig,
            filmStyleBible.keyLightSide,
            widthPx,
            heightPx,
            safeProgress,
            globalProgress,
            audioRms,
            palette,
            intensityScale = if (drewHtmlCanvas) {
                if (!explicitSlideLightRig) {
                    0f
                } else if (rig == CinematicLightRig.ANAMORPHIC_FLARE) 0.34f else 0.72f
            } else {
                1f
            },
        )

        // 9. Warm-obsidian 2.39:1 cinematic letterbox matte (HTML_CANVAS only when explicitly opted in).
        CinematicLightingEngine.drawLetterboxBars(canvas, widthPx, heightPx, safeProgress, effectiveLetterbox)

        // 10. Outro fade to warm obsidian across the tail of the whole video
        drawOutroFade(canvas, globalProgress)

        // 11. Deterministic animated film grain overlay (per-frame matrix offset) to kill flat fills
        drawFilmGrain(canvas, slideIndex, globalProgress, look)
    }

    private fun drawOutroFade(canvas: Canvas, globalProgress: Float) {
        val fadeSec = filmStyleBible.outroFadeSec.takeIf { it.isFinite() }?.coerceIn(0f, 10f) ?: 0f
        if (fadeSec <= 0.01f) return
        val totalMs = slides.sumOf { it.durationMs.coerceAtLeast(1L) }.coerceAtLeast(1L)
        val fadeFraction = (fadeSec * 1000f / totalMs).coerceIn(0.001f, 0.9f)
        val remaining = ((1f - globalProgress.coerceIn(0f, 1f)) / fadeFraction).coerceIn(0f, 1f)
        if (remaining >= 0.999f) return
        bgPaint.shader = null
        bgPaint.color = VideoEditorialPalette.WARM_OBSIDIAN
        bgPaint.alpha = ((1f - remaining) * 255f).toInt().coerceIn(0, 255)
        canvas.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), bgPaint)
        bgPaint.alpha = 255
    }

    private fun drawAmbientBackdrop(canvas: Canvas, globalProgress: Float, slideIndex: Int) {
        val dark = isDarkPalette(palette)
        val bgFill = if (dark && theme == VideoVisualTheme.WARM_DARK) VideoEditorialPalette.WARM_OBSIDIAN else palette.canvas
        canvas.drawColor(bgFill)
        val maxDim = maxOf(widthPx, heightPx).toFloat()

        if (dark) {
            // Studio spotlight anchored top-right, breathing gently with progress
            val breath = 0.5f + 0.5f * sin((globalProgress * Math.PI * 2.0 + slideIndex * 0.7).toFloat())
            val spotX = widthPx * (0.85f + 0.025f * breath)
            val spotY = heightPx * (0.05f + 0.015f * breath)
            val spotRadius = maxDim * (0.88f + 0.05f * breath)
            bgPaint.shader = RadialGradient(
                spotX,
                spotY,
                spotRadius,
                intArrayOf(
                    withAlpha(0xFFF3DFCB.toInt(), 0x3A),
                    withAlpha(palette.accent, 0x20),
                    withAlpha(bgFill, 0x00),
                ),
                floatArrayOf(0f, 0.42f, 1f),
                Shader.TileMode.CLAMP,
            )
            bgPaint.alpha = 255
            canvas.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), bgPaint)
            bgPaint.shader = null

            // Ultra-faint diagonal studio shaft: perpendicular three-stop feather (transparent -> ~5% warm glow -> transparent)
            canvas.save()
            val drift = (globalProgress - 0.5f) * scale(26f)
            val axisX = -widthPx * 0.56f
            val axisY = heightPx * 1.16f
            val axisLen = kotlin.math.hypot(axisX.toDouble(), axisY.toDouble()).toFloat().coerceAtLeast(1f)
            val perpX = axisY / axisLen
            val perpY = -axisX / axisLen
            val beamCenterX = widthPx * 0.69f + drift
            val beamCenterY = -heightPx * 0.08f
            val halfSpan = widthPx * 0.19f * perpX * 1.35f
            val beamGlow = mixColor(0xFFF2E2D1.toInt(), palette.accent, 0.25f)
            bgPaint.shader = LinearGradient(
                beamCenterX - halfSpan * perpX,
                beamCenterY - halfSpan * perpY,
                beamCenterX + halfSpan * perpX,
                beamCenterY + halfSpan * perpY,
                intArrayOf(
                    withAlpha(beamGlow, 0x00),
                    withAlpha(beamGlow, 0x0D),
                    withAlpha(beamGlow, 0x00),
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
            bgPaint.alpha = 255
            rect.set(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
            canvas.drawRect(rect, bgPaint)
            bgPaint.shader = null
            canvas.restore()

            // Bottom dark vignette to anchor the poster frame
            bgPaint.shader = LinearGradient(
                0f, heightPx * 0.50f, 0f, heightPx.toFloat(),
                intArrayOf(
                    withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0x00),
                    withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0x70),
                    withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0xD8),
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
            bgPaint.alpha = 255
            canvas.drawRect(0f, heightPx * 0.48f, widthPx.toFloat(), heightPx.toFloat(), bgPaint)
            bgPaint.shader = null
        } else {
            // Archival paper: soft sunlit pool top-left + gentle warm edge falloff
            val phase = globalProgress * Math.PI * 2.0 + slideIndex * 1.1
            val hx = widthPx * (0.20f + 0.05f * sin(phase).toFloat())
            val hy = heightPx * (0.12f + 0.04f * cos(phase).toFloat())
            bgPaint.shader = RadialGradient(
                hx,
                hy,
                maxDim * 0.86f,
                intArrayOf(withAlpha(0xFFFBF8F3.toInt(), 0x9A), withAlpha(palette.canvas, 0x00)),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
            bgPaint.alpha = 255
            canvas.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), bgPaint)
            bgPaint.shader = null

            bgPaint.shader = LinearGradient(
                0f, heightPx * 0.62f, 0f, heightPx.toFloat(),
                intArrayOf(withAlpha(0xFF7E6B58.toInt(), 0x00), withAlpha(0xFF7E6B58.toInt(), 0x24)),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
            bgPaint.alpha = 255
            canvas.drawRect(0f, heightPx * 0.60f, widthPx.toFloat(), heightPx.toFloat(), bgPaint)
            bgPaint.shader = null
        }
    }

    private fun drawKenBurnsPhoto(
        canvas: Canvas,
        photo: Bitmap,
        slideProgress: Float,
        alpha: Int,
        vignetteStrength: Float,
        darkScrim: Boolean = false,
        cameraFrame: CameraFrameTransform? = null,
        look: CinematicLookPreset = CinematicLookPreset.ABEL_WARM_FILM,
    ) {
        // Film-look color grade applied only while blitting the photo, then cleared.
        bitmapPaint.colorFilter = CinematicLightingEngine.buildColorFilter(look)
        canvas.save()
        if (cameraFrame != null) {
            // Back parallax layer: slower pan + counter-zoom against the focal plane.
            val backScale = cameraFrame.parallaxBackScale.coerceAtLeast(1f)
            canvas.translate(cameraFrame.panX * 0.35f, cameraFrame.panY * 0.35f)
            if (cameraFrame.rotationDeg != 0f) {
                canvas.rotate(cameraFrame.rotationDeg * 0.4f, widthPx / 2f, heightPx / 2f)
            }
            canvas.scale(backScale, backScale, widthPx / 2f, heightPx / 2f)
        } else {
            val zoom = 1.0f + 0.09f * MotionEasing.EASE_IN_OUT_CUBIC.evaluate(slideProgress)
            val panX = (slideProgress - 0.5f) * scale(24f)
            canvas.translate(panX, 0f)
            canvas.scale(zoom, zoom, widthPx / 2f, heightPx / 2f)
        }
        rect.set(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
        drawCenterCrop(canvas, photo, rect, alpha)
        canvas.restore()
        bitmapPaint.colorFilter = null

        // Three-stop velvet vignette (top / mid / bottom)
        drawMediaVignette(canvas, vignetteStrength, darkScrim)
    }

    private fun drawGradedClipFrame(
        canvas: Canvas,
        frameBitmap: Bitmap,
        cameraFrame: CameraFrameTransform,
        look: CinematicLookPreset,
        alpha: Int,
        vignetteStrength: Float,
        darkScrim: Boolean,
    ) {
        // Live video clip frames share the same film grade + back parallax plane as still photography.
        bitmapPaint.colorFilter = CinematicLightingEngine.buildColorFilter(look)
        canvas.save()
        val backScale = cameraFrame.parallaxBackScale.coerceAtLeast(1f)
        canvas.translate(cameraFrame.panX * 0.35f, cameraFrame.panY * 0.35f)
        if (cameraFrame.rotationDeg != 0f) {
            canvas.rotate(cameraFrame.rotationDeg * 0.4f, widthPx / 2f, heightPx / 2f)
        }
        canvas.scale(backScale, backScale, widthPx / 2f, heightPx / 2f)
        rect.set(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
        drawCenterCrop(canvas, frameBitmap, rect, alpha)
        canvas.restore()
        bitmapPaint.colorFilter = null
        drawMediaVignette(canvas, vignetteStrength, darkScrim)
    }

    private fun drawMediaVignette(canvas: Canvas, vignetteStrength: Float, darkScrim: Boolean) {
        val scrimBase = if (darkScrim) VideoEditorialPalette.WARM_OBSIDIAN else palette.canvas
        val scrimTop = withAlpha(scrimBase, (0x88 * vignetteStrength).toInt())
        val scrimMid = withAlpha(scrimBase, (0x55 * vignetteStrength).toInt())
        val scrimBot = withAlpha(scrimBase, (0xE8 * vignetteStrength).toInt())
        bgPaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            heightPx.toFloat(),
            intArrayOf(scrimTop, scrimMid, scrimBot),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP,
        )
        bgPaint.alpha = 255
        canvas.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), bgPaint)
        bgPaint.shader = null
    }

    /** Ultra-thin segmented chapter progress bar + tiny monospace page index (no header rule / brand). */
    private fun drawMagazineChrome(canvas: Canvas, slideIndex: Int, pad: Float, globalProgress: Float) {
        val letterboxInset = activeLetterboxInset
        val topInset = maxOf(scale(if (isLandscape) 32f else 44f), letterboxInset + scale(10f))
        val barHeight = scale(3.5f)
        val gap = scale(8f)
        val count = slides.size.coerceAtLeast(1)
        val totalWidth = widthPx - pad * 2f
        val segWidth = ((totalWidth - gap * (count - 1)) / count).coerceAtLeast(6f)
        val progressPos = globalProgress.coerceIn(0f, 1f) * count
        for (i in 0 until count) {
            val segLeft = pad + i * (segWidth + gap)
            rect.set(segLeft, topInset, segLeft + segWidth, topInset + barHeight)
            bgPaint.shader = null
            bgPaint.color = withAlpha(palette.textSecondary, if (isDarkPalette(palette)) 0x3C else 0x30)
            bgPaint.alpha = 255
            canvas.drawRoundRect(rect, barHeight / 2f, barHeight / 2f, bgPaint)
            val fillRatio = (progressPos - i).coerceIn(0f, 1f)
            if (fillRatio > 0.001f) {
                rect.right = rect.left + segWidth * fillRatio
                bgPaint.color = withAlpha(palette.accent, if (i == slideIndex) 0xFF else 0xB0)
                canvas.drawRoundRect(rect, barHeight / 2f, barHeight / 2f, bgPaint)
            }
        }

        textPaint.typeface = Typeface.MONOSPACE
        textPaint.textSize = scale(if (isLandscape) 15f else 17f)
        textPaint.color = palette.textSecondary
        textPaint.alpha = 205
        textPaint.fontFeatureSettings = "tnum"
        textPaint.letterSpacing = 0f
        val pageLabel = String.format(Locale.ROOT, "%02d", slideIndex + 1)
        val pageWidth = textPaint.measureText(pageLabel)
        val pageBaseline = if (letterboxInset > 0f) {
            topInset + scale(if (isLandscape) 30f else 48f)
        } else {
            topInset - scale(9f)
        }
        canvas.drawText(pageLabel, widthPx - pad - pageWidth, pageBaseline, textPaint)
        textPaint.fontFeatureSettings = null
    }

    /** Minimal Swiss registration crosshairs tucked in the four poster corners. */
    private fun drawRegistrationCrosshairs(canvas: Canvas, pad: Float) {
        val arm = scale(10f)
        val sw = scale(1.2f)
        val color = withAlpha(palette.textSecondary, if (isDarkPalette(palette)) 0x66 else 0x55)
        strokePaint.shader = null
        strokePaint.color = color
        strokePaint.alpha = 255
        strokePaint.strokeWidth = sw
        val leftX = pad
        val rightX = widthPx - pad
        val topXs = floatArrayOf(leftX - scale(8f), rightX + scale(8f))
        val letterboxInset = activeLetterboxInset
        val topY = maxOf(scale(if (isLandscape) 58f else 70f), letterboxInset + scale(10f))
        val bottomY = heightPx - scale(if (isLandscape) 58f else 60f)
        for (x in topXs) {
            canvas.drawLine(x - arm, topY, x + arm, topY, strokePaint)
            canvas.drawLine(x, topY - arm, x, topY + arm, strokePaint)
        }
        for (x in floatArrayOf(leftX, rightX)) {
            canvas.drawLine(x - arm, bottomY, x + arm, bottomY, strokePaint)
            canvas.drawLine(x, bottomY - arm, x, bottomY + arm, strokePaint)
        }
    }

    private fun drawFilmGrain(
        canvas: Canvas,
        slideIndex: Int = 0,
        globalProgress: Float = 0f,
        look: CinematicLookPreset = CinematicLookPreset.ABEL_WARM_FILM,
    ) {
        val grainAlpha = when (look) {
            CinematicLookPreset.NOIR_SILVER -> 16
            CinematicLookPreset.TEAL_AMBER_CINEMA -> 12
            CinematicLookPreset.GOLDEN_HOUR -> 10
            CinematicLookPreset.ABEL_WARM_FILM -> NOISE_OVERLAY_ALPHA
        }
        noisePaint.alpha = grainAlpha
        if (!filmStyleBible.animatedGrain) {
            canvas.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), noisePaint)
            return
        }
        // Deterministic per-frame tile offset derived from the 24fps frame cursor + slide index.
        val totalMs = slides.sumOf { it.durationMs.coerceAtLeast(1L) }.coerceAtLeast(1L)
        val frameIndex = (globalProgress.coerceIn(0f, 1f) * totalMs / 1000f * 24f).toInt()
        val hash = ((frameIndex * 73856093) xor (slideIndex * 19349663)) and 0x7FFFFFFF
        val offsetX = hash % NOISE_TILE_SIZE
        val offsetY = (hash ushr 8) % NOISE_TILE_SIZE
        canvas.save()
        canvas.translate(-offsetX.toFloat(), -offsetY.toFloat())
        canvas.drawRect(
            offsetX.toFloat(),
            offsetY.toFloat(),
            offsetX + widthPx.toFloat(),
            offsetY + heightPx.toFloat(),
            noisePaint,
        )
        canvas.restore()
    }

    /** Keynote / Linear hero KPI: oversized bleeding watermark, tight-tracked numeral, vertical tick, glowing bar. */
    private fun drawKpiHeroLayout(
        canvas: Canvas,
        slide: VideoSlideSpec,
        left: Float,
        top: Float,
        width: Int,
        height: Float,
        slideProgress: Float,
        alpha: Int,
    ) {
        val countEased = MotionEasing.EASE_OUT_CUBIC.evaluate((slideProgress / 0.58f).coerceIn(0f, 1f))
        val heroText = when {
            slide.heroNumber != null -> MotionNumberFormatter.formatAnimatedValue(
                value = slide.heroNumber * countEased,
                reference = slide.heroNumber,
                suffix = slide.heroUnit,
            )
            slide.heroValue.isNotBlank() -> slide.heroValue
            else -> "100%"
        }
        val centerY = top + height * 0.30f
        val heroSize = scale(if (isLandscape) 118f else 136f)

        // 1. Oversized 2.2x watermark numeral bleeding off the right edge, drifting with progress
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.textSize = heroSize * 2.2f
        textPaint.letterSpacing = -0.04f
        textPaint.fontFeatureSettings = "tnum"
        textPaint.color = palette.textPrimary
        textPaint.alpha = (0x1C * (alpha / 255f)).toInt().coerceIn(0, 255)
        val markWidth = textPaint.measureText(heroText)
        val markDriftX = -slideProgress * scale(26f)
        val markDriftY = -slideProgress * scale(12f)
        val markX = widthPx - markWidth * 0.70f + markDriftX
        val markBaselineY = centerY + heroSize * 1.70f + markDriftY
        canvas.drawText(heroText, markX, markBaselineY, textPaint)
        textPaint.letterSpacing = 0f

        // 2. Editorial accent tag pill
        val tag = slide.title.ifBlank { "核心指标" }
        textPaint.textSize = scale(if (isLandscape) 22f else 24f)
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.fontFeatureSettings = null
        val tagW = textPaint.measureText(tag) + scale(36f)
        val tagH = scale(44f)
        val tagTop = centerY - scale(84f)
        rect.set(left, tagTop, left + tagW, tagTop + tagH)
        bgPaint.shader = null
        bgPaint.color = withAlpha(palette.accent, (0x28 * (alpha / 255f)).toInt())
        canvas.drawRoundRect(rect, tagH / 2f, tagH / 2f, bgPaint)
        strokePaint.shader = null
        strokePaint.color = withAlpha(palette.accent, (0x99 * (alpha / 255f)).toInt())
        strokePaint.strokeWidth = scale(1.6f)
        canvas.drawRoundRect(rect, tagH / 2f, tagH / 2f, strokePaint)
        textPaint.color = palette.accent
        textPaint.alpha = alpha
        canvas.drawText(tag, left + scale(18f), rect.centerY() + scale(8f), textPaint)
        textPaint.alpha = 255

        // 3. Tight-tracked hero numeral with a short vertical accent tick on its left
        val heroLeft = left + scale(24f)
        val heroMaxWidth = width - scale(24f)
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.fontFeatureSettings = "tnum"
        textPaint.letterSpacing = -0.04f
        var fittedSize = heroSize
        textPaint.textSize = fittedSize
        val measured = textPaint.measureText(heroText)
        if (measured > heroMaxWidth && measured > 0f) {
            fittedSize = heroSize * (heroMaxWidth / measured)
            textPaint.textSize = fittedSize
        }
        val heroTop = centerY - scale(14f)
        val heroBaseline = heroTop + fittedSize * 0.84f
        textPaint.color = palette.textPrimary
        textPaint.alpha = alpha
        canvas.drawText(heroText, heroLeft, heroBaseline, textPaint)
        textPaint.letterSpacing = 0f
        textPaint.fontFeatureSettings = null

        val tickGrow = MotionEasing.EASE_OUT_EXPO.evaluate((slideProgress / 0.42f).coerceIn(0f, 1f))
        val tickTop = heroTop + scale(16f)
        val tickBottom = tickTop + (fittedSize * 0.70f) * tickGrow.coerceAtLeast(0.08f)
        rect.set(left, tickTop, left + scale(7f), tickBottom)
        bgPaint.shader = LinearGradient(
            0f, tickTop, 0f, tickBottom.coerceAtLeast(tickTop + 1f),
            intArrayOf(palette.accent, withAlpha(palette.accent, 0x66)),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        bgPaint.alpha = alpha
        canvas.drawRoundRect(rect, scale(3.5f), scale(3.5f), bgPaint)
        bgPaint.shader = null
        bgPaint.alpha = 255

        // 4. Horizontal gradient glowing bar
        val barTop = heroBaseline + scale(20f)
        val barHeight = scale(6f)
        val ruleWidth = (heroMaxWidth * 0.58f * countEased).coerceAtLeast(1f)
        val barLeft = heroLeft
        val barRight = barLeft + ruleWidth
        rect.set(barLeft, barTop - scale(5f), barRight, barTop + barHeight + scale(5f))
        bgPaint.shader = LinearGradient(
            barLeft, 0f, barRight.coerceAtLeast(barLeft + 1f), 0f,
            intArrayOf(withAlpha(palette.accent, (0x55 * (alpha / 255f)).toInt()), withAlpha(palette.accent, 0x00)),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRoundRect(rect, scale(8f), scale(8f), bgPaint)
        rect.set(barLeft, barTop, barRight, barTop + barHeight)
        bgPaint.shader = LinearGradient(
            barLeft, 0f, barRight.coerceAtLeast(barLeft + 1f), 0f,
            intArrayOf(
                palette.accent,
                mixColor(palette.accent, VideoEditorialPalette.WARM_IVORY, 0.55f),
                withAlpha(palette.accent, 0x30),
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        bgPaint.alpha = 255
        canvas.drawRoundRect(rect, barHeight / 2f, barHeight / 2f, bgPaint)
        bgPaint.shader = null

        if (slide.body.isNotBlank()) {
            drawWrappedText(
                canvas = canvas,
                text = slide.body,
                left = heroLeft,
                top = barTop + scale(34f),
                width = heroMaxWidth.toInt().coerceAtLeast(80),
                textSize = scale(if (isLandscape) 30f else 34f),
                color = palette.textSecondary,
                alpha = alpha,
                bold = false,
                maxLines = 3,
            )
        }
    }

    /** Frameless animated bar chart with monospace row indices, gradient fills, and a glowing peak head. */
    private fun drawBarChartLayout(
        canvas: Canvas,
        slide: VideoSlideSpec,
        left: Float,
        top: Float,
        width: Int,
        height: Float,
        slideProgress: Float,
        alpha: Int,
    ) {
        // Leave clear air below the enlarged top registration crosshair.
        var y = top + scale(30f)
        y += drawWrappedText(
            canvas = canvas,
            text = slide.title,
            left = left,
            top = y,
            width = width,
            textSize = scale(if (isLandscape) 42f else 48f),
            color = palette.textPrimary,
            alpha = alpha,
            bold = true,
            maxLines = 2,
        )
        if (slide.body.isNotBlank()) {
            y += scale(12f)
            y += drawWrappedText(
                canvas = canvas,
                text = slide.body,
                left = left,
                top = y,
                width = width,
                textSize = scale(if (isLandscape) 24f else 26f),
                color = palette.textSecondary,
                alpha = alpha,
                bold = false,
                maxLines = 2,
            )
        }
        y += scale(if (isLandscape) 34f else 56f)

        val metrics = slide.metrics.ifEmpty {
            listOf(
                VideoMetricItem("效率", 85.0, "85", "%"),
                VideoMetricItem("流畅", 92.0, "92", "%"),
                VideoMetricItem("质感", 96.0, "96", "%"),
            )
        }
        val maxVal = metrics.maxOfOrNull { kotlin.math.abs(it.value) }?.takeIf { it > 0.0 } ?: 1.0
        val peakIndex = metrics.indices.maxByOrNull { metrics[it].value } ?: 0
        val trackHeight = scale(if (isLandscape) 38f else 44f)
        val rowGap = scale(if (isLandscape) 28f else 46f)
        val indexColumn = scale(50f)
        val rowLeft = left + indexColumn
        val rowWidth = (width - indexColumn).coerceAtLeast(80f)

        metrics.forEachIndexed { idx, item ->
            val enterStart = 0.08f + idx * 0.11f
            val localP = ((slideProgress - enterStart) / 0.42f).coerceIn(0f, 1f)
            val eased = MotionEasing.EASE_OUT_CUBIC.evaluate(localP)
            val itemAlpha = (eased * 255f).toInt().coerceIn(0, 255)
            if (itemAlpha <= 0) return@forEachIndexed

            val isPeak = idx == peakIndex
            // Monospace row index (01 / 02 / 03)
            textPaint.typeface = Typeface.MONOSPACE
            textPaint.textSize = scale(if (isLandscape) 20f else 22f)
            textPaint.fontFeatureSettings = "tnum"
            textPaint.letterSpacing = 0f
            textPaint.color = if (isPeak) palette.accent else palette.textSecondary
            textPaint.alpha = (itemAlpha * 0.92f).toInt().coerceIn(0, 255)
            canvas.drawText(String.format(Locale.ROOT, "%02d", idx + 1), left, y + scale(24f), textPaint)
            textPaint.fontFeatureSettings = null

            // Label + live animated value
            textPaint.textSize = scale(if (isLandscape) 26f else 28f)
            textPaint.typeface = if (isPeak) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            textPaint.color = if (isPeak) palette.textPrimary else palette.textSecondary
            textPaint.alpha = itemAlpha
            canvas.drawText(item.label, rowLeft, y + scale(24f), textPaint)

            textPaint.fontFeatureSettings = "tnum"
            val displayStr = item.displayText.ifBlank {
                MotionNumberFormatter.formatAnimatedValue(item.value * eased, item.value, item.unit)
            }
            textPaint.color = if (isPeak) palette.accent else palette.textPrimary
            textPaint.typeface = Typeface.DEFAULT_BOLD
            val valW = textPaint.measureText(displayStr)
            canvas.drawText(displayStr, left + width - valW, y + scale(24f), textPaint)
            textPaint.fontFeatureSettings = null

            // Bar track + animated gradient fill
            val barTop = y + scale(38f)
            rect.set(rowLeft, barTop, rowLeft + rowWidth, barTop + trackHeight)
            bgPaint.shader = null
            bgPaint.color = withAlpha(palette.surfaceAlt, (0xCC * (itemAlpha / 255f)).toInt())
            bgPaint.alpha = 255
            canvas.drawRoundRect(rect, trackHeight / 2f, trackHeight / 2f, bgPaint)

            val ratio = (kotlin.math.abs(item.value) / maxVal).toFloat().coerceIn(0.06f, 1f)
            val fillW = (rowWidth * ratio * eased).coerceAtLeast(trackHeight * 0.6f)
            val fillRight = rowLeft + fillW
            rect.right = fillRight
            val fillStart = if (isPeak) {
                withAlpha(palette.accent, itemAlpha)
            } else {
                withAlpha(palette.textSecondary, (0xCC * (itemAlpha / 255f)).toInt())
            }
            val fillEnd = if (isPeak) {
                withAlpha(mixColor(palette.accent, VideoEditorialPalette.WARM_IVORY, 0.52f), itemAlpha)
            } else {
                withAlpha(palette.accent, (0xAA * (itemAlpha / 255f)).toInt())
            }
            bgPaint.shader = LinearGradient(
                rowLeft, 0f, fillRight.coerceAtLeast(rowLeft + 1f), 0f,
                intArrayOf(fillStart, fillEnd),
                null,
                Shader.TileMode.CLAMP,
            )
            canvas.drawRoundRect(rect, trackHeight / 2f, trackHeight / 2f, bgPaint)
            bgPaint.shader = null

            // Peak bar head: soft glow halo + bright warm ivory dot
            if (isPeak) {
                val headX = fillRight - trackHeight * 0.30f
                val headY = barTop + trackHeight / 2f
                val dotRadius = trackHeight * 0.30f
                bgPaint.shader = RadialGradient(
                    headX, headY, dotRadius * 2.4f,
                    intArrayOf(
                        withAlpha(palette.accent, (0x90 * (itemAlpha / 255f)).toInt()),
                        withAlpha(palette.accent, 0x00),
                    ),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
                bgPaint.alpha = 255
                canvas.drawCircle(headX, headY, dotRadius * 2.4f, bgPaint)
                bgPaint.shader = null
                bgPaint.color = mixColor(VideoEditorialPalette.WARM_IVORY, palette.accent, 0.25f)
                bgPaint.alpha = itemAlpha
                canvas.drawCircle(headX, headY, dotRadius * 0.72f, bgPaint)
                bgPaint.alpha = 255
            }

            y = barTop + trackHeight + rowGap
        }
    }

    /** Editorial split comparison (vertical on 9:16 portrait, horizontal on 16:9 landscape). */
    private fun drawCompareSplitLayout(
        canvas: Canvas,
        slideIndex: Int,
        slide: VideoSlideSpec,
        left: Float,
        top: Float,
        width: Int,
        height: Float,
        slideProgress: Float,
        alpha: Int,
    ) {
        val headerH = drawWrappedText(
            canvas = canvas,
            text = slide.title,
            left = left,
            top = top + scale(8f),
            width = width,
            textSize = scale(if (isLandscape) 40f else 46f),
            color = palette.textPrimary,
            alpha = alpha,
            bold = true,
            maxLines = 2,
        )
        val areaTop = top + headerH + scale(34f)
        val areaHeight = (height - headerH - scale(48f)).coerceAtLeast(180f)
        val leftSide = slide.compareLeft ?: VideoCompareSide("旧方式", listOf("固定方框", "干念字幕"))
        val rightSide = slide.compareRight ?: VideoCompareSide("Abel V2", listOf("自由矢量", "压声配乐"), highlight = true)

        val p1 = MotionEasing.EASE_OUT_CUBIC.evaluate((slideProgress / 0.34f).coerceIn(0f, 1f))
        val p2 = MotionEasing.EASE_OUT_CUBIC.evaluate(((slideProgress - 0.14f) / 0.36f).coerceIn(0f, 1f))

        if (isLandscape) {
            val gap = scale(28f)
            val cardW = (width - gap) / 2f
            drawComparePanel(canvas, leftSide, compareLeftImages[slideIndex], left, areaTop, cardW, areaHeight, p1)
            drawComparePanel(canvas, rightSide, compareRightImages[slideIndex], left + cardW + gap, areaTop, cardW, areaHeight, p2)
            // Dynamic vertical divider wipe
            val divX = left + cardW + gap / 2f
            strokePaint.shader = null
            strokePaint.color = withAlpha(palette.accent, 0x99)
            strokePaint.alpha = 255
            strokePaint.strokeWidth = scale(2f)
            canvas.drawLine(divX, areaTop, divX, areaTop + areaHeight * p2, strokePaint)
        } else {
            val gap = scale(28f)
            val cardH = (areaHeight - gap) / 2f
            drawComparePanel(canvas, leftSide, compareLeftImages[slideIndex], left, areaTop, width.toFloat(), cardH, p1)
            drawComparePanel(canvas, rightSide, compareRightImages[slideIndex], left, areaTop + cardH + gap, width.toFloat(), cardH, p2)
            // Dynamic horizontal divider wipe
            val divY = areaTop + cardH + gap / 2f
            strokePaint.shader = null
            strokePaint.color = withAlpha(palette.accent, 0x99)
            strokePaint.alpha = 255
            strokePaint.strokeWidth = scale(2f)
            canvas.drawLine(left, divY, left + width * p2, divY, strokePaint)
        }
    }

    private fun drawComparePanel(
        canvas: Canvas,
        side: VideoCompareSide,
        image: Bitmap?,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        progress: Float,
    ) {
        val alpha = (progress * 255f).toInt().coerceIn(0, 255)
        if (alpha <= 0) return
        val slideOffset = (1f - progress) * scale(22f)
        rect.set(x, y + slideOffset, x + w, y + h + slideOffset)
        val radius = scale(20f)
        val fill = if (side.highlight) {
            withAlpha(palette.accent, (0x22 * (alpha / 255f)).toInt())
        } else {
            withAlpha(palette.surface, (0xD8 * (alpha / 255f)).toInt())
        }
        drawGlassCard(canvas, rect, radius, fill, side.highlight, alpha)

        if (image != null && !image.isRecycled) {
            canvas.save()
            clipPath.reset()
            clipPath.addRoundRect(rect, radius, radius, Path.Direction.CW)
            canvas.clipPath(clipPath)
            drawCenterCrop(canvas, image, rect, (alpha * 0.45f).toInt())
            canvas.restore()
        }

        val innerX = x + scale(28f)
        val innerW = (w - scale(56f)).toInt().coerceAtLeast(80)
        var cursorY = y + slideOffset + scale(28f)
        if (side.highlight) {
            textPaint.typeface = Typeface.DEFAULT_BOLD
            textPaint.textSize = scale(18f)
            textPaint.color = palette.accent
            textPaint.alpha = alpha
            canvas.drawText("推荐方案", innerX, cursorY + scale(14f), textPaint)
            cursorY += scale(28f)
        }
        cursorY += drawWrappedText(
            canvas = canvas,
            text = side.heading,
            left = innerX,
            top = cursorY,
            width = innerW,
            textSize = scale(if (isLandscape) 34f else 36f),
            color = if (side.highlight) palette.textPrimary else palette.textSecondary,
            alpha = alpha,
            bold = true,
            maxLines = 1,
        )
        cursorY += scale(20f)
        side.points.forEach { pt ->
            val hText = drawWrappedText(
                canvas = canvas,
                text = "· $pt",
                left = innerX,
                top = cursorY,
                width = innerW,
                textSize = scale(if (isLandscape) 24f else 26f),
                color = palette.textPrimary,
                alpha = alpha,
                bold = false,
                maxLines = 2,
            )
            cursorY += hText + scale(14f)
        }
    }

    /** Glassmorphic card: translucent fill + top-edge highlight gradient + vertical gradient hairline border. */
    private fun drawGlassCard(
        canvas: Canvas,
        bounds: RectF,
        radius: Float,
        fillColor: Int,
        accentBorder: Boolean,
        alpha: Int,
    ) {
        bgPaint.shader = null
        bgPaint.color = fillColor
        bgPaint.alpha = 255
        canvas.drawRoundRect(bounds, radius, radius, bgPaint)

        // Top specular highlight ramp clipped inside the rounded card
        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(bounds, radius, radius, Path.Direction.CW)
        canvas.clipPath(clipPath)
        val highlightBottom = bounds.top + bounds.height() * 0.52f
        bgPaint.shader = LinearGradient(
            0f, bounds.top, 0f, highlightBottom.coerceAtLeast(bounds.top + 1f),
            intArrayOf(
                withAlpha(palette.textPrimary, (0x30 * (alpha / 255f)).toInt()),
                withAlpha(palette.textPrimary, 0x00),
            ),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        bgPaint.alpha = 255
        canvas.drawRect(bounds.left, bounds.top, bounds.right, highlightBottom, bgPaint)
        bgPaint.shader = null
        canvas.restore()

        // Gradient glass border: bright top edge fading into a quiet base hairline
        val topEdge = if (accentBorder) palette.accent else mixColor(palette.textPrimary, palette.border, 0.35f)
        val bottomEdge = if (accentBorder) withAlpha(palette.accent, 0xB0) else withAlpha(palette.border, 0x99)
        strokePaint.shader = LinearGradient(
            0f, bounds.top, 0f, bounds.bottom,
            intArrayOf(
                withAlpha(topEdge, (0xE6 * (alpha / 255f)).toInt()),
                withAlpha(bottomEdge, (0x80 * (alpha / 255f)).toInt()),
            ),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
        strokePaint.strokeWidth = scale(if (accentBorder) 2.2f else 1.4f)
        canvas.drawRoundRect(bounds, radius, radius, strokePaint)
        strokePaint.shader = null
        strokePaint.alpha = 255
    }

    /** PathMeasure-animated vertical timeline steps. */
    private fun drawTimelineStepsLayout(
        canvas: Canvas,
        slide: VideoSlideSpec,
        left: Float,
        top: Float,
        width: Int,
        height: Float,
        slideProgress: Float,
        alpha: Int,
    ) {
        var y = top + scale(12f)
        y += drawWrappedText(
            canvas = canvas,
            text = slide.title,
            left = left,
            top = y,
            width = width,
            textSize = scale(if (isLandscape) 40f else 46f),
            color = palette.textPrimary,
            alpha = alpha,
            bold = true,
            maxLines = 2,
        )
        y += scale(42f)

        val steps = slide.bullets.ifEmpty { listOfNotNull(slide.body.takeIf { it.isNotBlank() }) }
        if (steps.isEmpty()) return
        val railX = left + scale(22f)
        val stepGap = ((height - (y - top) - scale(30f)) / steps.size.coerceAtLeast(1)).coerceAtLeast(scale(90f))
        val lineEnd = y + stepGap * (steps.size - 1)
        val drawP = MotionEasing.EASE_OUT_CUBIC.evaluate((slideProgress / 0.72f).coerceIn(0f, 1f))

        strokePaint.shader = null
        strokePaint.color = withAlpha(palette.border, 0x99)
        strokePaint.alpha = 255
        strokePaint.strokeWidth = scale(3f)
        canvas.drawLine(railX, y + scale(12f), railX, lineEnd + scale(12f), strokePaint)
        strokePaint.color = palette.accent
        strokePaint.strokeWidth = scale(4f)
        canvas.drawLine(railX, y + scale(12f), railX, y + scale(12f) + (lineEnd - y) * drawP, strokePaint)
        strokePaint.alpha = 255

        steps.forEachIndexed { idx, step ->
            val p = MotionEasing.SPRING.evaluate(((slideProgress - idx * 0.14f) / 0.36f).coerceIn(0f, 1f))
            val itemAlpha = (p.coerceIn(0f, 1f) * 255f).toInt()
            if (itemAlpha <= 0) return@forEachIndexed
            val cy = y + idx * stepGap + scale(12f)

            bgPaint.shader = null
            bgPaint.color = palette.canvas
            bgPaint.alpha = 255
            canvas.drawCircle(railX, cy, scale(15f), bgPaint)
            bgPaint.color = palette.accent
            bgPaint.alpha = itemAlpha
            canvas.drawCircle(railX, cy, scale(10f) * p.coerceIn(0.4f, 1.15f), bgPaint)
            bgPaint.alpha = 255

            drawWrappedText(
                canvas = canvas,
                text = step,
                left = railX + scale(38f),
                top = cy - scale(20f),
                width = (width - scale(64f)).toInt().coerceAtLeast(80),
                textSize = scale(if (isLandscape) 28f else 32f),
                color = palette.textPrimary,
                alpha = itemAlpha,
                bold = idx == steps.lastIndex,
                maxLines = 2,
            )
        }
    }

    /** Completely frameless Text-AGI free-canvas stage driven by `motionLayers`. */
    private fun drawVectorCanvasLayout(
        canvas: Canvas,
        slide: VideoSlideSpec,
        left: Float,
        top: Float,
        width: Int,
        slideHeight: Float,
        slideProgress: Float,
        globalProgress: Float,
        entryAlpha: Int,
    ) {
        if (slide.title.isNotBlank()) {
            val th = drawWrappedText(
                canvas = canvas,
                text = slide.title,
                left = left,
                top = top,
                width = width,
                textSize = scale(if (isLandscape) 38f else 44f),
                color = palette.textPrimary,
                alpha = entryAlpha,
                bold = true,
                maxLines = 1,
            )
            if (slide.body.isNotBlank()) {
                drawWrappedText(
                    canvas = canvas,
                    text = slide.body,
                    left = left,
                    top = top + th + scale(8f),
                    width = width,
                    textSize = scale(if (isLandscape) 22f else 24f),
                    color = palette.textSecondary,
                    alpha = entryAlpha,
                    bold = false,
                    maxLines = 1,
                )
            }
        }
        drawMotionLayers(canvas, slide.motionLayers, slideProgress, globalProgress)
    }

    /** Renders free-canvas 0..1000 programmatic layers with keyframes, stroke draw-on, and ambient float. */
    private fun drawMotionLayers(
        canvas: Canvas,
        layers: List<MotionLayer>,
        slideProgress: Float,
        globalProgress: Float,
    ) {
        val darkStage = isDarkPalette(palette)
        layers.forEachIndexed { idx, layer ->
            val rawLocal = layer.localProgress(slideProgress)
            if (rawLocal <= 0f && layer.fromAlpha <= 0.01f) return@forEachIndexed
            val eased = layer.easing.evaluate(rawLocal)
            val clampedEased = eased.coerceIn(0f, 1.3f)

            val cxNorm = layer.fromX + (layer.toX - layer.fromX) * eased
            val cyNorm = layer.fromY + (layer.toY - layer.fromY) * eased + layer.floatOffsetNorm(globalProgress, idx)
            val cx = cxNorm * (widthPx / 1_000f)
            val cy = cyNorm * (heightPx / 1_000f)
            val lw = layer.w * (widthPx / 1_000f)
            val lh = layer.h * (heightPx / 1_000f)
            val sc = layer.fromScale + (layer.toScale - layer.fromScale) * clampedEased
            val rot = layer.fromRotationDeg + (layer.toRotationDeg - layer.fromRotationDeg) * eased
            val alphaFloat = (layer.fromAlpha + (layer.toAlpha - layer.fromAlpha) * eased.coerceIn(0f, 1f)).coerceIn(0f, 1f)
            val alpha = (alphaFloat * 255f).toInt().coerceIn(0, 255)
            if (alpha <= 0) return@forEachIndexed

            val roleColor = resolveColorRole(layer.colorRole)

            canvas.save()
            if (layer.kind != MotionLayerKind.SVG_PATH && layer.kind != MotionLayerKind.LINE) {
                canvas.translate(cx, cy)
                canvas.rotate(rot)
                canvas.scale(sc, sc)
            }

            when (layer.kind) {
                MotionLayerKind.SVG_PATH -> {
                    val commands = layer.pathData?.let { d ->
                        parsedSvgPaths.getOrPut(d) { SvgPathParser.parseNormalized(d) }
                    }
                    if (commands != null) {
                        val fullPath = SvgPathParser.toAndroidPath(commands, widthPx.toFloat(), heightPx.toFloat())
                        if (layer.filled && rawLocal >= 0.45f) {
                            bgPaint.shader = null
                            bgPaint.color = withAlpha(roleColor, (alpha * 0.22f).toInt())
                            canvas.drawPath(fullPath, bgPaint)
                        }
                        val sw = scale(layer.strokeWidth.coerceIn(1f, 24f))
                        if (darkStage) {
                            // Soft outer glow halo on dark stages
                            strokePaint.shader = null
                            strokePaint.color = roleColor
                            strokePaint.alpha = (alpha * 0.20f).toInt().coerceIn(0, 255)
                            strokePaint.strokeWidth = sw * 3.2f
                            strokeSvgPath(canvas, fullPath, rawLocal, layer.animateStroke)
                        }
                        strokePaint.shader = null
                        strokePaint.color = roleColor
                        strokePaint.alpha = alpha
                        strokePaint.strokeWidth = sw
                        strokeSvgPath(canvas, fullPath, rawLocal, layer.animateStroke)
                        strokePaint.alpha = 255
                    }
                }
                MotionLayerKind.CIRCLE -> {
                    val radius = min(lw, lh) / 2f
                    if (layer.filled) {
                        bgPaint.shader = null
                        bgPaint.color = roleColor
                        bgPaint.alpha = alpha
                        canvas.drawCircle(0f, 0f, radius, bgPaint)
                        bgPaint.alpha = 255
                    } else {
                        strokePaint.shader = null
                        strokePaint.color = roleColor
                        strokePaint.alpha = alpha
                        strokePaint.strokeWidth = scale(layer.strokeWidth.coerceIn(1f, 24f))
                        canvas.drawCircle(0f, 0f, radius, strokePaint)
                        strokePaint.alpha = 255
                    }
                }
                MotionLayerKind.ROUND_RECT -> {
                    rect.set(-lw / 2f, -lh / 2f, lw / 2f, lh / 2f)
                    val radius = min(scale(22f), min(lw, lh) / 3f)
                    if (layer.filled) {
                        bgPaint.shader = null
                        bgPaint.color = roleColor
                        bgPaint.alpha = alpha
                        canvas.drawRoundRect(rect, radius, radius, bgPaint)
                        bgPaint.alpha = 255
                    } else {
                        strokePaint.shader = null
                        strokePaint.color = roleColor
                        strokePaint.alpha = alpha
                        strokePaint.strokeWidth = scale(layer.strokeWidth.coerceIn(1f, 20f))
                        canvas.drawRoundRect(rect, radius, radius, strokePaint)
                        strokePaint.alpha = 255
                    }
                }
                MotionLayerKind.LINE -> {
                    val x1 = layer.fromX * (widthPx / 1_000f)
                    val y1 = layer.fromY * (heightPx / 1_000f)
                    val x2 = layer.toX * (widthPx / 1_000f)
                    val y2 = layer.toY * (heightPx / 1_000f)
                    val drawT = rawLocal.coerceIn(0f, 1f)
                    strokePaint.shader = null
                    strokePaint.color = roleColor
                    strokePaint.alpha = alpha
                    strokePaint.strokeWidth = scale(layer.strokeWidth.coerceIn(1f, 20f))
                    canvas.drawLine(x1, y1, x1 + (x2 - x1) * drawT, y1 + (y2 - y1) * drawT, strokePaint)
                    strokePaint.alpha = 255
                }
                MotionLayerKind.RING_PROGRESS -> {
                    val radius = min(lw, lh) / 2f
                    rect.set(-radius, -radius, radius, radius)
                    val sw = scale(layer.strokeWidth.coerceIn(4f, 36f))
                    val sweep = 360f * layer.progressTo.coerceIn(0.05f, 1f) * eased.coerceIn(0f, 1f)
                    if (darkStage && sweep > 0.5f) {
                        strokePaint.shader = null
                        strokePaint.color = roleColor
                        strokePaint.alpha = (alpha * 0.18f).toInt().coerceIn(0, 255)
                        strokePaint.strokeWidth = sw * 2.6f
                        canvas.drawArc(rect, -90f, sweep, false, strokePaint)
                    }
                    strokePaint.shader = null
                    strokePaint.strokeWidth = sw
                    strokePaint.color = withAlpha(palette.surfaceAlt, (alpha * 0.9f).toInt())
                    strokePaint.alpha = 255
                    canvas.drawArc(rect, 0f, 360f, false, strokePaint)
                    strokePaint.color = roleColor
                    strokePaint.alpha = alpha
                    canvas.drawArc(rect, -90f, sweep, false, strokePaint)
                    strokePaint.alpha = 255
                    val pctText = if (!layer.text.isNullOrBlank()) layer.text else "${(layer.progressTo * 100f * eased.coerceIn(0f, 1f)).toInt()}%"
                    textPaint.fontFeatureSettings = "tnum"
                    textPaint.textSize = scale(layer.fontSizeSp.coerceIn(18f, 72f))
                    textPaint.typeface = Typeface.DEFAULT_BOLD
                    textPaint.letterSpacing = 0f
                    textPaint.color = palette.textPrimary
                    textPaint.alpha = alpha
                    val tw = textPaint.measureText(pctText)
                    canvas.drawText(pctText, -tw / 2f, textPaint.textSize * 0.34f, textPaint)
                    textPaint.fontFeatureSettings = null
                }
                MotionLayerKind.BADGE -> {
                    val label = layer.text.orEmpty()
                    textPaint.fontFeatureSettings = null
                    textPaint.letterSpacing = 0f
                    textPaint.textSize = scale(layer.fontSizeSp.coerceIn(16f, 38f))
                    textPaint.typeface = if (layer.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    val padH = scale(24f)
                    val tw = textPaint.measureText(label)
                    val bw = maxOf(tw + padH * 2f, scale(96f))
                    val bh = scale(layer.fontSizeSp.coerceIn(16f, 38f) * 2.0f)
                    rect.set(-bw / 2f, -bh / 2f, bw / 2f, bh / 2f)
                    bgPaint.shader = null
                    bgPaint.color = withAlpha(palette.surfaceAlt, (alpha * 0.94f).toInt())
                    bgPaint.alpha = 255
                    canvas.drawRoundRect(rect, bh / 2f, bh / 2f, bgPaint)
                    strokePaint.shader = null
                    strokePaint.color = roleColor
                    strokePaint.alpha = alpha
                    strokePaint.strokeWidth = scale(2f)
                    canvas.drawRoundRect(rect, bh / 2f, bh / 2f, strokePaint)
                    strokePaint.alpha = 255
                    textPaint.color = if (layer.colorRole == MotionColorRole.ACCENT) palette.accent else palette.textPrimary
                    textPaint.alpha = alpha
                    canvas.drawText(label, -tw / 2f, textPaint.textSize * 0.34f, textPaint)
                }
                MotionLayerKind.TEXT -> {
                    val content = when {
                        layer.countTo != null -> {
                            val from = layer.countFrom ?: 0.0
                            val cur = from + (layer.countTo - from) * eased.coerceIn(0f, 1f)
                            MotionNumberFormatter.formatAnimatedValue(cur, layer.countTo, layer.countSuffix)
                        }
                        else -> layer.text.orEmpty()
                    }
                    if (content.isNotEmpty()) {
                        textPaint.fontFeatureSettings = if (layer.countTo != null) "tnum" else null
                        textPaint.letterSpacing = 0f
                        textPaint.textSize = scale(layer.fontSizeSp.coerceIn(14f, 110f))
                        textPaint.typeface = if (layer.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        textPaint.color = roleColor
                        textPaint.alpha = alpha
                        val tw = textPaint.measureText(content)
                        canvas.drawText(content, -tw / 2f, textPaint.textSize * 0.34f, textPaint)
                        textPaint.fontFeatureSettings = null
                    }
                }
            }
            canvas.restore()
        }
    }

    private fun strokeSvgPath(canvas: Canvas, fullPath: Path, rawLocal: Float, animateStroke: Boolean) {
        if (animateStroke) {
            pathMeasure.setPath(fullPath, false)
            var hasSegment = false
            do {
                val len = pathMeasure.length
                if (len > 0f) {
                    partialPath.reset()
                    pathMeasure.getSegment(0f, len * rawLocal.coerceIn(0f, 1f), partialPath, true)
                    canvas.drawPath(partialPath, strokePaint)
                    hasSegment = true
                }
            } while (pathMeasure.nextContour())
            if (!hasSegment) canvas.drawPath(fullPath, strokePaint)
        } else {
            canvas.drawPath(fullPath, strokePaint)
        }
    }

    /** Backwards-compatible frameless editorial TITLE layout. */
    private fun drawTitleLayout(
        canvas: Canvas,
        slide: VideoSlideSpec,
        left: Float,
        top: Float,
        width: Int,
        height: Float,
        slideProgress: Float,
        alpha: Int,
    ) {
        val centerY = top + height * 0.34f
        val lineGrow = MotionEasing.EASE_OUT_CUBIC.evaluate((slideProgress / 0.35f).coerceIn(0f, 1f))
        bgPaint.shader = null
        bgPaint.color = palette.accent
        bgPaint.alpha = alpha
        rect.set(left, centerY - scale(36f), left + scale(84f) * lineGrow, centerY - scale(28f))
        canvas.drawRoundRect(rect, scale(4f), scale(4f), bgPaint)
        bgPaint.alpha = 255

        val titleHeight = if (activeTitleFx != VideoTitleFx.NONE && slide.title.isNotBlank() && !posterCoverMode) {
            VideoOverlayFxRenderer.drawTitleFx(
                canvas = canvas,
                titleFx = activeTitleFx,
                text = slide.title,
                left = left,
                top = centerY,
                widthPx = width.toFloat(),
                textSize = scale(if (isLandscape) 56f else 64f),
                slideProgress = slideProgress,
                globalProgress = currentDrawGlobalProgress,
                palette = palette,
                alpha = alpha,
                serif = true,
            )
        } else {
            drawWrappedText(
                canvas = canvas,
                text = slide.title,
                left = left,
                top = centerY,
                width = width,
                textSize = scale(if (isLandscape) 56f else 64f),
                color = palette.textPrimary,
                alpha = alpha,
                bold = true,
                maxLines = 4,
            )
        }
        if (slide.body.isNotBlank()) {
            drawWrappedText(
                canvas = canvas,
                text = slide.body,
                left = left,
                top = centerY + titleHeight + scale(28f),
                width = width,
                textSize = scale(if (isLandscape) 28f else 32f),
                color = palette.textSecondary,
                alpha = alpha,
                bold = false,
                maxLines = 4,
            )
        }
    }

    private fun drawBulletsLayout(
        canvas: Canvas,
        slide: VideoSlideSpec,
        left: Float,
        top: Float,
        width: Int,
        progress: Float,
        alpha: Int,
    ) {
        var y = top
        y += drawWrappedText(
            canvas = canvas,
            text = slide.title,
            left = left,
            top = y,
            width = width,
            textSize = scale(if (isLandscape) 42f else 48f),
            color = palette.textPrimary,
            alpha = alpha,
            bold = true,
            maxLines = 2,
        )
        y += scale(28f)
        bgPaint.shader = null
        bgPaint.color = palette.accent
        bgPaint.alpha = alpha
        rect.set(left, y, left + scale(54f), y + scale(5f))
        canvas.drawRoundRect(rect, scale(2.5f), scale(2.5f), bgPaint)
        bgPaint.alpha = 255
        y += scale(38f)

        val items = if (slide.bullets.isNotEmpty()) slide.bullets else listOfNotNull(slide.body.takeIf { it.isNotBlank() })
        items.forEachIndexed { idx, bullet ->
            val appearStart = 0.08f + idx * 0.14f
            val localP = MotionEasing.EASE_OUT_CUBIC.evaluate(((progress - appearStart) / 0.24f).coerceIn(0f, 1f))
            val itemAlpha = (localP * 255f).toInt().coerceIn(0, 255)
            if (itemAlpha <= 0) return@forEachIndexed
            val shift = (1f - localP) * scale(20f)
            val textWidth = (width - scale(64f)).toInt().coerceAtLeast(80)
            val layout = buildStaticLayout(bullet, textWidth, scale(if (isLandscape) 28f else 32f), palette.textPrimary, itemAlpha, false, 3)
            val itemHeight = layout.height + scale(32f)

            rect.set(left + shift, y, left + width + shift, y + itemHeight)
            val fill = withAlpha(palette.surfaceAlt, (0xB4 * (itemAlpha / 255f)).toInt())
            drawGlassCard(canvas, rect, scale(16f), fill, idx == 0, itemAlpha)
            bgPaint.shader = null
            bgPaint.color = palette.accent
            bgPaint.alpha = itemAlpha
            canvas.drawCircle(left + shift + scale(26f), y + itemHeight / 2f, scale(6f), bgPaint)
            bgPaint.alpha = 255

            canvas.save()
            canvas.translate(left + shift + scale(46f), y + scale(16f))
            layout.draw(canvas)
            canvas.restore()
            y += itemHeight + scale(22f)
        }
    }

    private fun drawQuoteLayout(
        canvas: Canvas,
        slide: VideoSlideSpec,
        left: Float,
        top: Float,
        width: Int,
        height: Float,
        progress: Float,
        alpha: Int,
    ) {
        val barGrow = MotionEasing.EASE_OUT_CUBIC.evaluate((progress / 0.38f).coerceIn(0f, 1f))
        val innerTop = top + height * 0.20f
        val bodyText = slide.body.ifBlank { slide.title }

        // Oversized decorative opening quotation mark (serif, low opacity) top-left
        val quoteEase = MotionEasing.EASE_OUT_EXPO.evaluate((progress / 0.40f).coerceIn(0f, 1f))
        textPaint.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        textPaint.textSize = scale(if (isLandscape) 152f else 188f)
        textPaint.letterSpacing = 0f
        textPaint.fontFeatureSettings = null
        textPaint.color = palette.textPrimary
        textPaint.alpha = (0x2C * (alpha / 255f) * quoteEase).toInt().coerceIn(0, 255)
        canvas.drawText("“", left - scale(6f), top + scale(if (isLandscape) 112f else 144f), textPaint)

        val textLayout = buildStaticLayout(
            bodyText,
            (width - scale(44f)).toInt().coerceAtLeast(80),
            scale(if (isLandscape) 42f else 50f),
            palette.textPrimary,
            alpha,
            true,
            6,
            serif = true,
        )
        bgPaint.shader = null
        bgPaint.color = palette.accent
        bgPaint.alpha = alpha
        rect.set(left, innerTop, left + scale(8f), innerTop + (textLayout.height + scale(12f)) * barGrow)
        canvas.drawRoundRect(rect, scale(4f), scale(4f), bgPaint)
        bgPaint.alpha = 255

        canvas.save()
        canvas.translate(left + scale(30f), innerTop + scale(6f))
        textLayout.draw(canvas)
        canvas.restore()

        if (slide.title.isNotBlank() && slide.body.isNotBlank()) {
            drawWrappedText(
                canvas = canvas,
                text = "— ${slide.title}",
                left = left + scale(30f),
                top = innerTop + textLayout.height + scale(34f),
                width = (width - scale(44f)).toInt().coerceAtLeast(80),
                textSize = scale(26f),
                color = palette.textSecondary,
                alpha = alpha,
                bold = false,
                maxLines = 2,
            )
        }
    }

    private fun drawImageCaptionLayout(
        canvas: Canvas,
        slideIndex: Int,
        slide: VideoSlideSpec,
        left: Float,
        top: Float,
        width: Int,
        height: Float,
        slideProgress: Float,
        alpha: Int,
    ) {
        val img = decodedImages[slideIndex]
        if (img != null && !img.isRecycled) {
            // Full-bleed Ken Burns + velvet vignette already painted behind the camera stage.
            // Typography lives frameless in the lower third (no rounded news-card frame).
            val lowerTop = top + height * 0.60f
            val ruleGrow = MotionEasing.EASE_OUT_EXPO.evaluate((slideProgress / 0.42f).coerceIn(0f, 1f))
            bgPaint.shader = null
            bgPaint.color = palette.accent
            bgPaint.alpha = alpha
            rect.set(left, lowerTop, left + (scale(64f) * ruleGrow).coerceAtLeast(scale(8f)), lowerTop + scale(5f))
            canvas.drawRoundRect(rect, scale(2.5f), scale(2.5f), bgPaint)
            bgPaint.alpha = 255

            var y = lowerTop + scale(26f)
            y += drawWrappedText(
                canvas = canvas,
                text = slide.title,
                left = left,
                top = y,
                width = width,
                textSize = scale(if (isLandscape) 44f else 54f),
                color = VideoEditorialPalette.WARM_IVORY,
                alpha = alpha,
                bold = true,
                maxLines = 2,
            )
            if (slide.body.isNotBlank()) {
                drawWrappedText(
                    canvas = canvas,
                    text = slide.body,
                    left = left,
                    top = y + scale(10f),
                    width = width,
                    textSize = scale(if (isLandscape) 26f else 30f),
                    color = withAlpha(VideoEditorialPalette.WARM_IVORY, 0xDD),
                    alpha = alpha,
                    bold = false,
                    maxLines = 3,
                )
            }
            return
        }

        // Fallback when no photo asset is available
        val imgHeight = height * 0.64f
        rect.set(left, top, left + width, top + imgHeight)
        val radius = scale(22f)
        bgPaint.shader = null
        bgPaint.color = palette.surfaceAlt
        bgPaint.alpha = alpha
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
        bgPaint.alpha = 255
        drawWrappedText(
            canvas = canvas,
            text = slide.title.ifBlank { "图文分镜" },
            left = left + scale(24f),
            top = top + imgHeight * 0.42f,
            width = (width - scale(48f)).toInt().coerceAtLeast(80),
            textSize = scale(34f),
            color = palette.textSecondary,
            alpha = alpha,
            bold = true,
            maxLines = 2,
        )
        val captionTop = top + imgHeight + scale(28f)
        val h = drawWrappedText(
            canvas = canvas,
            text = slide.title,
            left = left,
            top = captionTop,
            width = width,
            textSize = scale(38f),
            color = palette.textPrimary,
            alpha = alpha,
            bold = true,
            maxLines = 2,
        )
        if (slide.body.isNotBlank()) {
            drawWrappedText(
                canvas = canvas,
                text = slide.body,
                left = left,
                top = captionTop + h + scale(12f),
                width = width,
                textSize = scale(26f),
                color = palette.textSecondary,
                alpha = alpha,
                bold = false,
                maxLines = 3,
            )
        }
    }

    /** Frameless cinematic subtitle: dark scenes keep the feathered obsidian scrim + light shadow; light paper scenes drop the scrim and set ink text directly on paper. */
    private fun drawFloatingSubtitle(
        canvas: Canvas,
        text: String,
        left: Float,
        top: Float,
        width: Int,
        alpha: Int,
    ) {
        val lightPaper = !isDarkPalette(palette)
        val textSize = scale(if (isLandscape) 28f else 34f)
        val innerWidth = (width - scale(48f)).toInt().coerceAtLeast(80)
        val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.textSize = textSize
            typeface = Typeface.DEFAULT_BOLD
            if (lightPaper) {
                color = palette.textPrimary
                this.alpha = alpha
            } else {
                color = VideoEditorialPalette.WARM_IVORY
                this.alpha = alpha
                setShadowLayer(scale(5f), 0f, scale(2f), withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, (alpha * 0.85f).toInt()))
            }
        }
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, subtitlePaint, innerWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(scale(4f), 1.06f)
            .setMaxLines(2)
            .build()

        if (!lightPaper) {
            val maxLineW = (0 until layout.lineCount).maxOfOrNull { layout.getLineWidth(it) } ?: innerWidth.toFloat()
            val scrimHeight = layout.height + scale(16f)
            val scrimWidth = minOf(widthPx.toFloat() + scale(24f), maxLineW + scale(120f))
            val scrimLeft = widthPx / 2f - scrimWidth / 2f
            val scrimTop = top - scale(8f)
            val scrimAlpha = (0xA4 * (alpha / 255f)).toInt().coerceIn(0, 255)
            bgPaint.shader = LinearGradient(
                scrimLeft, 0f, scrimLeft + scrimWidth.coerceAtLeast(1f), 0f,
                intArrayOf(
                    withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0x00),
                    withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, scrimAlpha),
                    withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, scrimAlpha),
                    withAlpha(VideoEditorialPalette.WARM_OBSIDIAN, 0x00),
                ),
                floatArrayOf(0f, 0.16f, 0.84f, 1f),
                Shader.TileMode.CLAMP,
            )
            bgPaint.alpha = 255
            rect.set(scrimLeft, scrimTop, scrimLeft + scrimWidth, scrimTop + scrimHeight)
            canvas.drawRoundRect(rect, scale(10f), scale(10f), bgPaint)
            bgPaint.shader = null
        }

        canvas.save()
        canvas.translate(left + (width - innerWidth) / 2f, top)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun resolveColorRole(role: MotionColorRole): Int = when (role) {
        MotionColorRole.ACCENT -> palette.accent
        MotionColorRole.TEXT_PRIMARY -> palette.textPrimary
        MotionColorRole.TEXT_SECONDARY -> palette.textSecondary
        MotionColorRole.SURFACE -> palette.surface
        MotionColorRole.SURFACE_ALT -> palette.surfaceAlt
        MotionColorRole.BORDER -> palette.border
    }

    private fun isDarkPalette(colors: VideoThemeColors): Boolean = !VideoEditorialPalette.isLightCanvas(colors)

    private fun mixColor(from: Int, to: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val r = (Color.red(from) * (1f - t) + Color.red(to) * t).toInt().coerceIn(0, 255)
        val g = (Color.green(from) * (1f - t) + Color.green(to) * t).toInt().coerceIn(0, 255)
        val b = (Color.blue(from) * (1f - t) + Color.blue(to) * t).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun drawCenterCrop(canvas: Canvas, src: Bitmap, dst: RectF, alpha: Int) {
        val srcRatio = src.width.toFloat() / src.height.toFloat().coerceAtLeast(1f)
        val dstRatio = dst.width() / dst.height().coerceAtLeast(1f)
        val drawRect = RectF(dst)
        if (srcRatio > dstRatio) {
            val scaledW = dst.height() * srcRatio
            val dx = (scaledW - dst.width()) / 2f
            drawRect.left -= dx
            drawRect.right += dx
        } else {
            val scaledH = dst.width() / srcRatio
            val dy = (scaledH - dst.height()) / 2f
            drawRect.top -= dy
            drawRect.bottom += dy
        }
        bitmapPaint.alpha = alpha
        canvas.drawBitmap(src, null, drawRect, bitmapPaint)
        bitmapPaint.alpha = 255
    }

    private fun drawWrappedText(
        canvas: Canvas,
        text: String,
        left: Float,
        top: Float,
        width: Int,
        textSize: Float,
        color: Int,
        alpha: Int,
        bold: Boolean,
        maxLines: Int,
        serif: Boolean = false,
    ): Float {
        val layout = buildStaticLayout(text, width, textSize, color, alpha, bold, maxLines, serif = serif)
        canvas.save()
        canvas.translate(left, top)
        layout.draw(canvas)
        canvas.restore()
        return layout.height.toFloat()
    }

    private fun buildStaticLayout(
        text: String,
        width: Int,
        textSize: Float,
        color: Int,
        alpha: Int,
        bold: Boolean,
        maxLines: Int,
        serif: Boolean = false,
    ): StaticLayout {
        val paint = TextPaint(textPaint).apply {
            this.color = color
            this.alpha = alpha
            this.textSize = textSize
            letterSpacing = 0f
            fontFeatureSettings = null
            typeface = when {
                serif -> Typeface.create(Typeface.SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
                bold -> Typeface.DEFAULT_BOLD
                else -> Typeface.DEFAULT
            }
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(scale(6f), 1.08f)
            .setMaxLines(maxLines)
            .build()
    }

    private fun scale(basePxAt720: Float): Float {
        val shortSide = min(widthPx, heightPx).toFloat()
        return basePxAt720 * (shortSide / 720f)
    }

    private fun decodeBoundedBitmap(path: String, reqW: Int, reqH: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= reqW && bounds.outHeight / (sample * 2) >= reqH) {
            sample *= 2
        }
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    private companion object {
        /** 4.3% film grain overlay (within the 3.5%–5% spec window). */
        const val NOISE_OVERLAY_ALPHA = 11

        /** Edge size of the repeating film-grain tile (animated grain offsets within this matrix). */
        const val NOISE_TILE_SIZE = 96

        /** Deterministic 96x96 monochrome micro-grain tile (values clamped to 48..207, never pure black/white). */
        fun createFilmGrainNoiseBitmap(): Bitmap {
            val size = 96
            val pixels = IntArray(size * size)
            var seed = 0x5EED1234L
            for (i in pixels.indices) {
                seed = seed * 6364136223846793005L + 1442695040888963407L
                val v = 48 + ((seed ushr 33).toInt() and 0xFF) % 160
                pixels[i] = Color.argb(255, v, v, v)
            }
            return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        }
    }
}