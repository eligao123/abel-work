package org.mobileagent.v2.app.ui.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.InsetDrawable
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.MarsExperiencePreferences
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.variant.VariantUiSnapshot

/**
 * Zero-disturbance top-bar badge displaying the active task variant (`通用` / specialized persona),
 * lock glyph, and non-intrusive promotion indicator.
 */
class MarsVariantBadgeView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val elderCare = MarsExperiencePreferences(context).mode == MarsExperienceMode.ELDER_CARE
    private val touchHeight = dp(MarsWorkbenchLayout.touchHeightDp(elderCare))

    private val indicatorView = IndicatorView(context)
    private val labelView = TextView(context)

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var snapshot: VariantUiSnapshot = VariantUiSnapshot()
    private var visualState: VariantBadgeVisualState = VariantBadgePolicy.resolveVisual(
        snapshot.active,
        snapshot.locked,
        snapshot.promotionSuggestion != null,
    )
    private var lastVariantKey: String = ""
    private var embedded = false
    private var transitionAnimator: ValueAnimator? = null

    var onBadgeClick: (() -> Unit)? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = touchHeight
        minimumWidth = touchHeight
        isClickable = true
        isFocusable = true
        setOnClickListener { onBadgeClick?.invoke() }

        addView(
            indicatorView,
            LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(5)
            },
        )
        labelView.apply {
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BADGE_SP, elderCare)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(112)
        }
        addView(labelView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        applyVisuals(animateSwitch = false)
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        applyVisuals(animateSwitch = false)
    }

    fun setMaxLabelWidthPx(maxWidthPx: Int) {
        val target = maxWidthPx.coerceAtLeast(dp(44))
        if (labelView.maxWidth != target) labelView.maxWidth = target
    }

    internal fun setEmbedded(value: Boolean) {
        if (embedded == value) return
        embedded = value
        applyVisuals(animateSwitch = false)
    }

    fun bind(next: VariantUiSnapshot, animate: Boolean = true) {
        val prevKey = lastVariantKey
        snapshot = next
        visualState = VariantBadgePolicy.resolveVisual(
            active = next.active,
            locked = next.locked,
            hasPromotionSuggestion = next.promotionSuggestion != null,
        )
        val nextKey = "${next.active.variantId}:${next.locked}:${visualState.tone}"
        val changed = prevKey.isNotEmpty() && prevKey != nextKey
        lastVariantKey = nextKey
        applyVisuals(animateSwitch = animate && changed)
    }

    private fun applyVisuals(animateSwitch: Boolean) {
        val reducedMotion = isReducedMotion()
        val matte = MarsMatteSurfacePolicy.resolve(
            palette = palette,
            reducedMotion = reducedMotion,
            elderCare = elderCare,
        )
        val colors = VariantBadgePolicy.resolveColors(palette, visualState, matte)

        val insetV = ((touchHeight - dp(MarsDimens.STATUS_CAPSULE_HEIGHT_DP)) / 2).coerceAtLeast(dp(6))
        background = if (embedded) null else InsetDrawable(
            MarsDrawables.matteCapsule(context, colors.fill, colors.border, matte.strokeWidthDp),
            0,
            insetV,
            0,
            insetV,
        )
        setPadding(dp(9), insetV, dp(9), insetV)

        labelView.text = visualState.displayText
        labelView.setTextColor(colors.text)
        indicatorView.configure(
            color = colors.dot,
            locked = visualState.isLocked,
            showIndicator = visualState.isSpecialized || visualState.isLocked || visualState.hasPromotionSuggestion,
        )
        indicatorView.visibility = if (visualState.isSpecialized || visualState.isLocked || visualState.hasPromotionSuggestion) {
            View.VISIBLE
        } else {
            View.GONE
        }
        contentDescription = visualState.contentDescription + "，" +
            VariantSheetFormatter.formatTools(snapshot.active.effectiveTools, snapshot.active.prunedTools)

        if (animateSwitch && !reducedMotion && matte.allowAtmosphericPulse) {
            runSettleAnimation()
        } else {
            transitionAnimator?.cancel()
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
        }
    }

    private fun runSettleAnimation() {
        transitionAnimator?.cancel()
        val easing = MarsEasing.EMPHASIZED_DECELERATE
        transitionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MarsMotion.THEME_CROSSFADE_MS
            interpolator = PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                alpha = 0.72f + 0.28f * p
                val s = 0.94f + 0.06f * p
                scaleX = s
                scaleY = s
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        transitionAnimator?.cancel()
        transitionAnimator = null
        super.onDetachedFromWindow()
    }

    private fun isReducedMotion(): Boolean =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    /** Geometric vector-free canvas indicator (dot when specialized, tiny padlock when locked). */
    private class IndicatorView(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val bodyRect = RectF()
        private val archRect = RectF()
        private var locked = false
        private var showIndicator = false

        fun configure(color: Int, locked: Boolean, showIndicator: Boolean) {
            this.locked = locked
            this.showIndicator = showIndicator
            fillPaint.color = color
            strokePaint.color = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (!showIndicator) return
            val w = width.toFloat()
            val h = height.toFloat()
            if (!locked) {
                canvas.drawCircle(w / 2f, h / 2f, minOf(w, h) * 0.36f, fillPaint)
                return
            }
            strokePaint.strokeWidth = (minOf(w, h) * 0.16f).coerceAtLeast(1.5f)
            archRect.set(w * 0.24f, h * 0.10f, w * 0.76f, h * 0.58f)
            canvas.drawArc(archRect, 180f, 180f, false, strokePaint)
            bodyRect.set(w * 0.16f, h * 0.44f, w * 0.84f, h * 0.90f)
            canvas.drawRoundRect(bodyRect, w * 0.12f, w * 0.12f, fillPaint)
        }
    }
}
