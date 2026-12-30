package org.mobileagent.v2.app.ui.widget

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.TextView
import org.mobileagent.v2.app.ui.motion.MarsMotionKit
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
import org.mobileagent.v2.app.ui.motion.attachSpringPress
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens

/**
 * Magic UI–style progress bar with a restrained diagonal shimmer sweep.
 * Automatically flattens to a static solid progress bar in degraded mode.
 */
class ShimmerProgressBarView(context: Context) : View(context) {
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val clipPath = Path()
    private val fillRect = RectF()
    private var fraction = 0f
    private var startMs = SystemClock.uptimeMillis()

    fun configure(trackColor: Int, fillColor: Int, progress: Float) {
        trackPaint.color = trackColor
        fillPaint.color = fillColor
        fraction = progress.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
        val fillW = w * fraction
        if (fillW <= 0f) return
        fillRect.set(0f, 0f, fillW, h)
        canvas.drawRoundRect(fillRect, r, r, fillPaint)

        val degraded = MarsPerformanceMode.isDegraded(context)
        if (!degraded && fraction < 1f && isAttachedToWindow && isShown && hasWindowFocus()) {
            val phase = ((SystemClock.uptimeMillis() - startMs) % SWEEP_PERIOD_MS) / SWEEP_PERIOD_MS.toFloat()
            val bandW = (fillW * 0.45f).coerceAtLeast(24f * resources.displayMetrics.density)
            val startX = -bandW + (fillW + bandW * 2f) * phase
            sheenPaint.shader = LinearGradient(
                startX, 0f, startX + bandW, 0f,
                intArrayOf(
                    0,
                    MarsColorMath.withAlpha(MarsThemeTokens.SOLID_FILL_TEXT, 108),
                    0,
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
            clipPath.reset()
            clipPath.addRoundRect(fillRect, r, r, Path.Direction.CW)
            val save = canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawRect(fillRect, sheenPaint)
            canvas.restoreToCount(save)
            postInvalidateOnAnimation()
        }
    }

    private companion object {
        const val SWEEP_PERIOD_MS = 1600L
    }
}

/**
 * Magic UI–style one-click copy helper: copies text, switches label to checkmark + "已复制"
 * with success ink tint, triggers light detent haptic, and restores cleanly after 1400ms.
 */
object MarsCopyFeedback {
    fun bind(
        target: TextView,
        clipLabel: String,
        textProvider: () -> String,
        palette: MarsPalette,
        idleLabel: String = "复制",
        copiedLabel: String = "✓ 已复制",
        onCopied: (() -> Unit)? = null,
    ) {
        val originalColor = palette.textPrimary
        target.text = idleLabel
        target.setTextColor(originalColor)
        target.attachSpringPress(MarsMotionKit.PRESS_SCALE_DOWN)
        var resetTask: Runnable? = null
        target.setOnClickListener {
            val payload = textProvider()
            if (payload.isEmpty()) return@setOnClickListener
            val clipboard = target.context.getSystemService(ClipboardManager::class.java) ?: return@setOnClickListener
            clipboard.setPrimaryClip(ClipData.newPlainText(clipLabel, payload))
            if (!MarsPerformanceMode.isDegraded(target.context)) {
                target.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            target.text = copiedLabel
            target.setTextColor(palette.inkSuccess)
            onCopied?.invoke()
            resetTask?.let { target.removeCallbacks(it) }
            val nextReset = Runnable {
                target.text = idleLabel
                target.setTextColor(originalColor)
            }
            resetTask = nextReset
            target.postDelayed(nextReset, 1_400L)
        }
    }
}
