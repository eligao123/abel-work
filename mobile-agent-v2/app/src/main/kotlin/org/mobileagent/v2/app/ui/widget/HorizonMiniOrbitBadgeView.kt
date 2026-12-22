package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.provider.Settings
import android.view.View
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens

/** Compact 42-point orbit mark for drawer and overlay headers. */
internal class HorizonMiniOrbitBadgeView(context: Context) : View(context) {
    private val points = FloatArray(42)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var pointColor = HorizonParticlePaletteSpec.resolve(palette).crestColor
    private var phase = 0f
    private var running = false
    private var danger = false

    init { isClickable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun applyPalette(value: MarsPalette) { palette = value; pointColor = HorizonParticlePaletteSpec.resolve(value).crestColor; invalidate() }

    fun setDanger(value: Boolean) { danger = value; invalidate() }

    fun setActive(active: Boolean) {
        val shouldRun = active && isAttachedToWindow && isShown && motionEnabled()
        if (running == shouldRun) return
        running = shouldRun
        if (shouldRun) postInvalidateOnAnimation() else invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running && isShown && motionEnabled()) postInvalidateOnAnimation() else running = false
    }

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * .5f
        val cy = height * .5f
        val radius = minOf(width, height) * .39f
        for (i in 0 until 42) {
            val angle = i * 2.3999632f + phase
            val depth = .66f + .34f * kotlin.math.sin(i * .57f + phase)
            points[i] = radius * depth
            paint.color = if (danger) palette.accentDanger else pointColor
            paint.alpha = (95 + depth * 145).toInt().coerceIn(0, 255)
            val size = if (i % 7 == 0) 1.8f else 1.15f
            canvas.drawCircle(cx + kotlin.math.cos(angle) * points[i], cy + kotlin.math.sin(angle) * points[i], size * resources.displayMetrics.density, paint)
        }
        if (running && isAttachedToWindow && isShown && motionEnabled()) {
            phase += .008f
            postInvalidateOnAnimation()
        } else if (running) {
            running = false
        }
    }

    private fun motionEnabled(): Boolean = Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    ) > 0f
}
