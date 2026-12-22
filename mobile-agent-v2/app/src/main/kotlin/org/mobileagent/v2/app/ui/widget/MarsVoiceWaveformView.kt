package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import org.mobileagent.v2.app.ui.composer.WaveformEnvelope
import org.mobileagent.v2.app.ui.theme.MarsDimens

/**
 * Rounded-bar live waveform for the voice bar. Frame-driven by `postInvalidateOnAnimation` only while
 * active or settling, so an idle bar costs zero frames on the 120Hz panel. Honors "remove animations".
 */
class MarsVoiceWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val envelope = WaveformEnvelope()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val density = resources.displayMetrics.density
    private var heights = FloatArray(envelope.barCount) { WaveformEnvelope.MIN_FRACTION }
    private var lastFrameMs = 0L
    private var active = false

    var barColor: Int
        get() = paint.color
        set(value) { paint.color = value; invalidate() }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Feed RMS-normalized level 0..1 from the voice worker (any thread → posted to UI). */
    fun pushLevel(level: Float) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            envelope.push(level)
            kick()
        } else {
            post { envelope.push(level); kick() }
        }
    }

    fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        kick()
    }

    private var reducedMotion = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        reducedMotion = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }

    private fun reducedMotion(): Boolean = reducedMotion

    private fun kick() {
        if (lastFrameMs == 0L) lastFrameMs = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = ((MarsDimens.WAVEFORM_BAR_WIDTH_DP + MarsDimens.WAVEFORM_BAR_GAP_DP) * envelope.barCount * density).toInt()
        val desiredH = (28 * density).toInt()
        setMeasuredDimension(resolveSize(desiredW, widthMeasureSpec), resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 16f else (now - lastFrameMs).toFloat()
        lastFrameMs = now
        heights = if (reducedMotion()) {
            FloatArray(envelope.barCount) { if (active) 0.5f else WaveformEnvelope.MIN_FRACTION }
        } else {
            envelope.step(dt, active)
        }
        val barW = MarsDimens.WAVEFORM_BAR_WIDTH_DP * density
        val gap = MarsDimens.WAVEFORM_BAR_GAP_DP * density
        val total = heights.size * barW + (heights.size - 1) * gap
        var x = (width - total) / 2f
        val cy = height / 2f
        val minH = MarsDimens.WAVEFORM_MIN_BAR_DP * density
        for (h in heights) {
            val barH = (h * height).coerceAtLeast(minH)
            canvas.drawRoundRect(x, cy - barH / 2f, x + barW, cy + barH / 2f, barW / 2f, barW / 2f, paint)
            x += barW + gap
        }
        if (!reducedMotion() && !envelope.isSettled(active)) {
            postInvalidateOnAnimation()
        } else {
            lastFrameMs = 0L
        }
    }
}
