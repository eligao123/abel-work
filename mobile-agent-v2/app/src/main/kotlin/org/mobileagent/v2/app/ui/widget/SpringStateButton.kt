package org.mobileagent.v2.app.ui.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.motion.MarsMotionKit
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
import org.mobileagent.v2.app.ui.motion.attachSpringPress
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType

enum class ButtonState { IDLE, LOADING, SUCCESS }

/**
 * Animate UI–style 3-state button (IDLE -> LOADING spinner arc -> SUCCESS drawn checkmark).
 * Enforces >= 48dp touch height and spring press feedback; snaps instantly in degraded mode.
 */
class SpringStateButton(context: Context) : FrameLayout(context) {
    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }
    private val indicator = StateIndicatorView(context)
    private val labelView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.BODY_SP)
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
    }

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var primary: Boolean = true
    private var idleText: String = ""
    private var loadingText: String = "处理中…"
    private var successText: String = "已完成"
    private var state: ButtonState = ButtonState.IDLE
    private var resetRunnable: Runnable? = null

    init {
        minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minimumWidth = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(context.dp(MarsDimens.SPACE_MD), context.dp(MarsDimens.SPACE_XS), context.dp(MarsDimens.SPACE_MD), context.dp(MarsDimens.SPACE_XS))
        isClickable = true
        isFocusable = true

        row.addView(indicator, LinearLayout.LayoutParams(context.dp(18), context.dp(18)).apply {
            marginEnd = context.dp(6)
        })
        row.addView(labelView, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        attachSpringPress(MarsMotionKit.PRESS_SCALE_DOWN)
        render()
    }

    fun configure(
        idle: String,
        loading: String = "处理中…",
        success: String = "已完成",
        palette: MarsPalette = this.palette,
        primary: Boolean = true,
    ) {
        idleText = idle
        loadingText = loading
        successText = success
        this.palette = palette
        this.primary = primary
        render()
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        render()
    }

    fun currentState(): ButtonState = state

    fun setState(next: ButtonState, customLabel: String? = null, autoResetMs: Long = 0L) {
        resetRunnable?.let { removeCallbacks(it) }
        resetRunnable = null
        state = next
        isEnabled = next != ButtonState.LOADING
        render(customLabel)
        if (autoResetMs > 0L && next == ButtonState.SUCCESS) {
            val task = Runnable {
                if (state == ButtonState.SUCCESS) setState(ButtonState.IDLE)
            }
            resetRunnable = task
            postDelayed(task, autoResetMs)
        }
    }

    private fun render(customLabel: String? = null) {
        val degraded = MarsPerformanceMode.isDegraded(context)
        val (bg, fg, stroke) = when {
            state == ButtonState.SUCCESS -> Triple(palette.accentSuccess, palette.onFill, null)
            primary -> Triple(palette.textPrimary, palette.onFill, null)
            else -> Triple(palette.surfaceContainer, palette.textPrimary, palette.borderSubtle)
        }
        background = MarsDrawables.roundedRect(context, bg, stroke, MarsShape.CAPSULE_RADIUS_DP)
        labelView.setTextColor(fg)
        labelView.text = customLabel ?: when (state) {
            ButtonState.IDLE -> idleText
            ButtonState.LOADING -> loadingText
            ButtonState.SUCCESS -> successText
        }
        contentDescription = labelView.text
        when (state) {
            ButtonState.IDLE -> {
                indicator.visibility = View.GONE
                indicator.stop()
            }
            ButtonState.LOADING -> {
                indicator.visibility = View.VISIBLE
                indicator.showSpinner(fg, degraded)
            }
            ButtonState.SUCCESS -> {
                indicator.visibility = View.VISIBLE
                indicator.showCheck(fg, degraded)
            }
        }
    }

    override fun onDetachedFromWindow() {
        resetRunnable?.let { removeCallbacks(it) }
        resetRunnable = null
        indicator.stop()
        super.onDetachedFromWindow()
    }

    private class StateIndicatorView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val arcRect = RectF()
        private val checkPath = Path()
        private val drawnPath = Path()
        private var mode: ButtonState = ButtonState.IDLE
        private var angle = 0f
        private var checkFraction = 1f
        private var animator: ValueAnimator? = null

        fun showSpinner(color: Int, degraded: Boolean) {
            mode = ButtonState.LOADING
            paint.color = color
            animator?.cancel()
            if (degraded) {
                angle = 45f
                invalidate()
                return
            }
            animator = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 720L
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener {
                    angle = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun showCheck(color: Int, degraded: Boolean) {
            mode = ButtonState.SUCCESS
            paint.color = color
            animator?.cancel()
            if (degraded) {
                checkFraction = 1f
                invalidate()
                return
            }
            checkFraction = 0f
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = MarsMotionKit.DURATION_QUICK_MS
                interpolator = MarsMotionKit.primaryDecelInterpolator()
                addUpdateListener {
                    checkFraction = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stop() {
            animator?.cancel()
            animator = null
        }

        override fun onDraw(canvas: Canvas) {
            val pad = paint.strokeWidth
            when (mode) {
                ButtonState.IDLE -> Unit
                ButtonState.LOADING -> {
                    arcRect.set(pad, pad, width - pad, height - pad)
                    canvas.drawArc(arcRect, angle, 270f, false, paint)
                }
                ButtonState.SUCCESS -> {
                    checkPath.reset()
                    checkPath.moveTo(width * 0.18f, height * 0.54f)
                    checkPath.lineTo(width * 0.42f, height * 0.78f)
                    checkPath.lineTo(width * 0.84f, height * 0.28f)
                    drawnPath.reset()
                    val pm = PathMeasure(checkPath, false)
                    pm.getSegment(0f, pm.length * checkFraction, drawnPath, true)
                    canvas.drawPath(drawnPath, paint)
                }
            }
        }
    }
}
