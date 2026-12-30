package org.mobileagent.v2.app.ui.motion

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.util.Property
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.TextView
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-JVM performance degradation resolver: any active constraint forces zero blur, zero springs,
 * and instant state settlement.
 */
object MarsPerformanceMode {
    fun resolveDegraded(
        userDegraded: Boolean,
        animatorsEnabled: Boolean,
        elderCare: Boolean = false,
        powerSaveMode: Boolean = false,
    ): Boolean = userDegraded || !animatorsEnabled || elderCare || powerSaveMode

    fun isDegraded(context: Context, elderCare: Boolean = false): Boolean {
        val userDegraded = runCatching {
            MarsControlPrefsStore.load(context).performanceDegradedMode
        }.getOrDefault(false)
        val animators = runCatching {
            ValueAnimator.areAnimatorsEnabled() &&
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
        }.getOrDefault(true)
        val powerSave = runCatching {
            context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        }.getOrDefault(false)
        return resolveDegraded(userDegraded, animators, elderCare, powerSave)
    }
}

/** Pure-JVM damped harmonic oscillator for velocity-preserving native spring animations. */
data class MarsSpringState(val value: Float, val velocity: Float)

class MarsSpringPhysics(
    val stiffness: Float = DEFAULT_STIFFNESS,
    val dampingRatio: Float = DEFAULT_DAMPING_RATIO,
) {
    private val omega = kotlin.math.sqrt(stiffness.coerceAtLeast(1f))
    private val damping = 2f * dampingRatio.coerceIn(0.1f, 2f) * omega

    fun step(
        value: Float,
        velocity: Float,
        target: Float,
        dtSec: Float,
    ): MarsSpringState {
        val dt = dtSec.coerceIn(0f, MAX_DT_SEC)
        if (dt == 0f) return MarsSpringState(value, velocity)
        // Sub-step for numerical stability across 60Hz / 120Hz / slow frames.
        val steps = if (dt > 0.012f) 2 else 1
        val h = dt / steps
        var x = value
        var v = velocity
        repeat(steps) {
            val force = -stiffness * (x - target) - damping * v
            v += force * h
            x += v * h
        }
        return MarsSpringState(x, v)
    }

    fun isSettled(
        value: Float,
        velocity: Float,
        target: Float,
        valueTolerance: Float = 0.002f,
        velocityTolerance: Float = 0.01f,
    ): Boolean = abs(value - target) <= valueTolerance && abs(velocity) <= velocityTolerance

    companion object {
        const val DEFAULT_STIFFNESS = 380f
        const val DEFAULT_DAMPING_RATIO = 0.78f
        const val MAX_DT_SEC = 0.05f
    }
}

/** Precision Bézier interpolators shared across Abel Android UI. */
object MarsMotionKit {
    const val DURATION_MAIN_MS = 260L
    const val DURATION_QUICK_MS = 160L
    const val PRESS_SCALE_DOWN = 0.96f

    fun primaryDecelInterpolator(): PathInterpolator {
        val e = MarsEasing.PRIMARY_DECEL
        return PathInterpolator(e.x1, e.y1, e.x2, e.y2)
    }

    fun quickSwitchInterpolator(): PathInterpolator {
        val e = MarsEasing.QUICK_SWITCH
        return PathInterpolator(e.x1, e.y1, e.x2, e.y2)
    }

    /** Smooth sibling layout yield transition; no-op when [degraded] is true. */
    fun beginSpringTransition(
        container: ViewGroup,
        durationMs: Long = DURATION_MAIN_MS,
        degraded: Boolean = MarsPerformanceMode.isDegraded(container.context),
    ) {
        if (degraded || !container.isAttachedToWindow) return
        val set = TransitionSet().apply {
            ordering = TransitionSet.ORDERING_TOGETHER
            duration = durationMs
            interpolator = primaryDecelInterpolator()
            addTransition(ChangeBounds())
            addTransition(Fade(Fade.IN or Fade.OUT).apply { duration = (durationMs * 0.72f).toLong() })
        }
        runCatching { TransitionManager.beginDelayedTransition(container, set) }
    }
}

/**
 * Velocity-preserving Choreographer-driven spring animator for View properties (zero AndroidX dependency).
 */
class MarsSpringAnimator(
    private val view: View,
    private val property: Property<View, Float>,
    private val physics: MarsSpringPhysics = MarsSpringPhysics(),
) {
    private var velocity = 0f
    private var target = property.get(view)
    private var running = false
    private var lastFrameNanos = 0L
    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (!view.isAttachedToWindow) {
                cancel()
                property.set(view, target)
                return
            }
            val dt = if (lastFrameNanos == 0L) 1f / 60f else (frameTimeNanos - lastFrameNanos) / 1_000_000_000f
            lastFrameNanos = frameTimeNanos
            val current = property.get(view)
            val next = physics.step(current, velocity, target, dt)
            velocity = next.velocity
            if (physics.isSettled(next.value, next.velocity, target)) {
                property.set(view, target)
                velocity = 0f
                running = false
                lastFrameNanos = 0L
                return
            }
            property.set(view, next.value)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun animateTo(newTarget: Float, degraded: Boolean = MarsPerformanceMode.isDegraded(view.context)) {
        target = newTarget
        if (degraded || !view.isAttachedToWindow) {
            cancel()
            velocity = 0f
            property.set(view, newTarget)
            return
        }
        if (!running) {
            running = true
            lastFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(callback)
        }
    }

    fun cancel() {
        if (!running) return
        running = false
        lastFrameNanos = 0L
        Choreographer.getInstance().removeFrameCallback(callback)
    }
}

/**
 * Animate UI–style spring press scale (0.96 -> 1.0) that never swallows existing click listeners.
 */
fun View.attachSpringPress(scaleDown: Float = MarsMotionKit.PRESS_SCALE_DOWN) {
    stateListAnimator = null
    scaleX = 1f
    scaleY = 1f
    val springX = MarsSpringAnimator(this, View.SCALE_X)
    val springY = MarsSpringAnimator(this, View.SCALE_Y)
    setOnTouchListener { v, event ->
        if (!v.isEnabled) return@setOnTouchListener false
        val degraded = MarsPerformanceMode.isDegraded(v.context)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                springX.animateTo(scaleDown, degraded)
                springY.animateTo(scaleDown, degraded)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                springX.animateTo(1f, degraded)
                springY.animateTo(1f, degraded)
            }
        }
        false
    }
}

/**
 * Liquid Glass surface helper: translucent frosted fill + top inner sheen + optional RenderEffect
 * backdrop blur on Android 12+ (API 31+); clean solid matte fallback on API < 31 or degraded mode.
 */
object MarsLiquidGlass {
    fun buildSurfaceDrawable(
        density: Float,
        palette: MarsPalette,
        cornerRadiusDp: Float,
        degraded: Boolean,
        strokeWidthDp: Float = 0.85f,
    ): Drawable = if (degraded) {
        val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = true, elevated = true)
        GlassCardDrawable(
            density = density,
            fillColor = matte.surfaceColor,
            borderColor = matte.borderColor,
            sheenColor = 0,
            cornerRadiusDp = cornerRadiusDp,
            strokeWidthDp = matte.strokeWidthDp,
        )
    } else {
        GlassCardDrawable(
            density = density,
            fillColor = palette.glassSurface,
            borderColor = palette.glassBorder,
            sheenColor = palette.glassSheen,
            cornerRadiusDp = cornerRadiusDp,
            strokeWidthDp = strokeWidthDp,
        )
    }

    /** Apply frosted blur effect to a dedicated *backdrop* view (never a text container). */
    fun applyBackdropBlur(backdropView: View, blurRadiusDp: Float = 16f, degraded: Boolean = false) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (degraded || blurRadiusDp <= 0f) {
                backdropView.setRenderEffect(null)
            } else {
                val px = blurRadiusDp * backdropView.resources.displayMetrics.density
                backdropView.setRenderEffect(RenderEffect.createBlurEffect(px, px, Shader.TileMode.CLAMP))
            }
        }
    }

    private class GlassCardDrawable(
        private val density: Float,
        private val fillColor: Int,
        private val borderColor: Int,
        private val sheenColor: Int,
        private val cornerRadiusDp: Float,
        private val strokeWidthDp: Float,
    ) : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (1f * density).coerceAtLeast(1f)
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (strokeWidthDp * density).coerceAtLeast(1f)
            color = borderColor
        }
        private val rect = RectF()

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            val inset = borderPaint.strokeWidth / 2f
            rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
            if (MarsColorMath.alpha(sheenColor) > 0) {
                sheenPaint.shader = LinearGradient(
                    rect.left, rect.top, rect.left, rect.top + (rect.height() * 0.45f).coerceAtLeast(1f),
                    sheenColor, MarsColorMath.withAlpha(sheenColor, 0), Shader.TileMode.CLAMP,
                )
            } else {
                sheenPaint.shader = null
            }
        }

        override fun draw(canvas: Canvas) {
            val r = cornerRadiusDp * density
            canvas.drawRoundRect(rect, r, r, fillPaint)
            if (sheenPaint.shader != null) {
                val y = rect.top + sheenPaint.strokeWidth * 0.7f
                canvas.drawLine(rect.left + r * 0.65f, y, rect.right - r * 0.65f, y, sheenPaint)
            }
            if (MarsColorMath.alpha(borderColor) > 0) {
                canvas.drawRoundRect(rect, r, r, borderPaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            borderPaint.alpha = alpha
            sheenPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            borderPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}

/** React Bits–style restrained headline entrance (fade + gentle lift; instant in degraded mode). */
object MarsHeadlineReveal {
    fun animate(
        view: TextView,
        nextText: CharSequence,
        delayMs: Long = 0L,
        degraded: Boolean = MarsPerformanceMode.isDegraded(view.context),
    ) {
        if (view.text == nextText && view.alpha == 1f && view.translationY == 0f) return
        view.animate().cancel()
        view.text = nextText
        if (degraded || !view.isAttachedToWindow) {
            view.alpha = 1f
            view.translationY = 0f
            return
        }
        val lift = 10f * view.resources.displayMetrics.density
        view.alpha = 0f
        view.translationY = lift
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setStartDelay(delayMs)
            .setDuration(380L)
            .setInterpolator(MarsMotionKit.primaryDecelInterpolator())
            .start()
    }
}

/**
 * React Bits–style ultra-low-power ambient micro-gradient backdrop (zero particles).
 * Renders a completely flat [MarsPalette.bgCanvas] when [degraded] is true.
 */
class AmbientSheenDrawable(
    private var palette: MarsPalette,
    private var degraded: Boolean = false,
) : Drawable() {
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaintA = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaintB = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var startTimeMs = SystemClock.uptimeMillis()

    fun update(nextPalette: MarsPalette, nextDegraded: Boolean) {
        palette = nextPalette
        degraded = nextDegraded
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        basePaint.color = palette.bgCanvas
        canvas.drawRect(b, basePaint)
        if (degraded) return

        val phase = ((SystemClock.uptimeMillis() - startTimeMs) % 9000L) / 9000.0 * Math.PI * 2.0
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        val cxA = b.left + w * (0.20f + 0.06f * sin(phase).toFloat())
        val cyA = b.top + h * (0.14f + 0.04f * cos(phase).toFloat())
        val alphaA = if (palette.isDark) 20 else 16
        glowPaintA.shader = RadialGradient(
            cxA, cyA, w * 0.72f,
            MarsColorMath.withAlpha(palette.accentSuccess, alphaA),
            MarsColorMath.withAlpha(palette.accentSuccess, 0),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(b, glowPaintA)

        val cxB = b.left + w * (0.82f - 0.06f * cos(phase).toFloat())
        val cyB = b.top + h * (0.28f + 0.05f * sin(phase).toFloat())
        val alphaB = if (palette.isDark) 18 else 14
        glowPaintB.shader = RadialGradient(
            cxB, cyB, w * 0.65f,
            MarsColorMath.withAlpha(palette.accentWarning, alphaB),
            MarsColorMath.withAlpha(palette.accentWarning, 0),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(b, glowPaintB)
    }

    override fun setAlpha(alpha: Int) {
        basePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        basePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
