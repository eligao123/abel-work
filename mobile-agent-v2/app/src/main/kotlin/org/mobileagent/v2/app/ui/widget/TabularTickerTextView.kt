package org.mobileagent.v2.app.ui.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import org.mobileagent.v2.app.ui.motion.MarsMotionKit
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
import org.mobileagent.v2.app.ui.theme.MarsType
import kotlin.math.ceil

/** Pure-JVM tokenizer for NumberFlow-style per-digit vertical rolling transitions. */
sealed interface TickerSlot {
    val char: Char

    data class Digit(override val char: Char, val digit: Int) : TickerSlot
    data class Fixed(override val char: Char) : TickerSlot
}

object TabularTickerDiff {
    fun tokenize(text: String): List<TickerSlot> = text.map { ch ->
        if (ch in '0'..'9') TickerSlot.Digit(ch, ch - '0') else TickerSlot.Fixed(ch)
    }

    /** Positive = upward roll (new value larger), negative = downward roll. */
    fun computeRollDirection(previous: String, next: String): Int {
        val prevNum = extractNumber(previous)
        val nextNum = extractNumber(next)
        if (prevNum == null || nextNum == null || prevNum == nextNum) return 1
        return if (nextNum > prevNum) 1 else -1
    }

    private fun extractNumber(text: String): Double? {
        val cleaned = buildString {
            for (ch in text) {
                if (ch in '0'..'9' || ch == '.' || ch == '-') append(ch)
            }
        }
        return cleaned.toDoubleOrNull()
    }
}

/**
 * Native NumberFlow-equivalent View: forces OpenType `tnum` alignment so decimal points, signs,
 * percent signs and units stay anchored while only changed digit slots roll vertically.
 */
class TabularTickerTextView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        fontFeatureSettings = MarsType.TABULAR_NUMS
        typeface = Typeface.MONOSPACE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP, resources.displayMetrics)
    }
    private var currentText: String = ""
    private var previousSlots: List<TickerSlot> = emptyList()
    private var nextSlots: List<TickerSlot> = emptyList()
    private var rollDirection: Int = 1
    private var progress: Float = 1f
    private var animator: ValueAnimator? = null
    private var degradedOverride: Boolean? = null

    fun setDegraded(degraded: Boolean?) {
        degradedOverride = degraded
    }

    fun setTextColor(color: Int) {
        if (paint.color == color) return
        paint.color = color
        invalidate()
    }

    fun setTextSizeSp(sizeSp: Float) {
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, resources.displayMetrics)
        if (paint.textSize == px) return
        paint.textSize = px
        requestLayout()
        invalidate()
    }

    fun setBold(bold: Boolean) {
        paint.typeface = if (bold) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
        requestLayout()
        invalidate()
    }

    fun setText(text: String, animate: Boolean = true) {
        if (text == currentText) return
        val degraded = degradedOverride ?: MarsPerformanceMode.isDegraded(context)
        val old = currentText
        previousSlots = TabularTickerDiff.tokenize(old)
        nextSlots = TabularTickerDiff.tokenize(text)
        currentText = text
        contentDescription = text
        rollDirection = TabularTickerDiff.computeRollDirection(old, text)
        animator?.cancel()
        if (!animate || degraded || old.isEmpty() || previousSlots.size != nextSlots.size || !isAttachedToWindow) {
            progress = 1f
            requestLayout()
            invalidate()
            return
        }
        progress = 0f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MarsMotionKit.DURATION_MAIN_MS
            interpolator = MarsMotionKit.primaryDecelInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
        requestLayout()
    }

    fun getText(): String = currentText

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = ceil(paint.measureText(currentText).toDouble()).toInt() + paddingLeft + paddingRight
        val fm = paint.fontMetrics
        val height = ceil((fm.descent - fm.ascent).toDouble()).toInt() + paddingTop + paddingBottom
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(height, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        if (nextSlots.isEmpty()) return
        val fm = paint.fontMetrics
        val lineHeight = fm.descent - fm.ascent
        val baseline = paddingTop - fm.ascent
        val baseAlpha = (paint.color ushr 24) and 0xFF
        val rgb = paint.color and 0xFFFFFF
        var x = paddingLeft.toFloat()

        canvas.save()
        canvas.clipRect(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)
        for (i in nextSlots.indices) {
            val next = nextSlots[i]
            val prev = previousSlots.getOrNull(i)
            val chStr = next.char.toString()
            val advance = paint.measureText(chStr)
            if (progress >= 1f || prev == null || prev.char == next.char || next is TickerSlot.Fixed || prev is TickerSlot.Fixed) {
                paint.color = (baseAlpha shl 24) or rgb
                canvas.drawText(chStr, x, baseline, paint)
            } else {
                val offset = lineHeight * 0.85f * rollDirection
                // Outgoing digit
                val outAlpha = (baseAlpha * (1f - progress)).toInt().coerceIn(0, 255)
                paint.color = (outAlpha shl 24) or rgb
                canvas.drawText(prev.char.toString(), x, baseline - offset * progress, paint)
                // Incoming digit
                val inAlpha = (baseAlpha * progress).toInt().coerceIn(0, 255)
                paint.color = (inAlpha shl 24) or rgb
                canvas.drawText(chStr, x, baseline + offset * (1f - progress), paint)
            }
            x += advance
        }
        paint.color = (baseAlpha shl 24) or rgb
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }
}
