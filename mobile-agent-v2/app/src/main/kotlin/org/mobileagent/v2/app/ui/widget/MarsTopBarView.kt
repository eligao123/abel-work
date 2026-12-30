package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Paint
import android.graphics.drawable.InsetDrawable
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import org.mobileagent.v2.app.R
import android.widget.TextView
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.MarsExperiencePreferences
import org.mobileagent.v2.app.ui.motion.MarsLiquidGlass
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.timeline.EngineStatus
import org.mobileagent.v2.app.ui.timeline.MarsStatusCapsule
import org.mobileagent.v2.app.variant.VariantUiSnapshot

/** Workbench drawer, centered engine status capsule, and zero-disturbance variant badge. */
class MarsTopBarView(context: Context) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val elderCare = MarsExperiencePreferences(context).mode == MarsExperienceMode.ELDER_CARE
    private val touchSize = dp(MarsWorkbenchLayout.touchHeightDp(elderCare))
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val drawerButton = ImageView(context)
    private val centerCluster = LinearLayout(context)
    private val statusContainer = LinearLayout(context)
    private val statusDot = StatusDotView(context)
    private val statusLabel = TextView(context)
    private val variantBadgeView = MarsVariantBadgeView(context)
    private val homeTitle = TextView(context)
    private var homeVisible = false
    private var defaultVariant = true
    private var lastTrailingIconRes = 0
    private val newSessionButton = ImageView(context)
    private val themeButton = ImageView(context)
    private var timelineScrolled = false
    private var immersiveVoiceActive = false

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var currentStatus: EngineStatus = EngineStatus.MODEL_UNCONFIGURED
    private var topicTitle: String? = null

    var onDrawerClick: (() -> Unit)? = null
    var onStatusCapsuleClick: (() -> Unit)? = null
    var onVariantBadgeClick: (() -> Unit)? = null
    var onNewSessionClick: (() -> Unit)? = null
    var onThemeQuickToggle: (() -> Unit)? = null
        set(value) {
            field = value
            bindTrailingActionIcon(animate = false)
        }

    init {
        setWillNotDraw(false)
        minimumHeight = maxOf(dp(MarsDimens.TOP_BAR_HEIGHT_DP), touchSize)
        setPadding(dp(4), 0, dp(4), 0)

        drawerButton.apply {
            scaleType = ImageView.ScaleType.CENTER
            minimumHeight = touchSize
            contentDescription = "会话、搜索与设置抽屉"
            pressFeedback()
            setOnClickListener { onDrawerClick?.invoke() }
        }
        addView(
            drawerButton,
            LayoutParams(touchSize, touchSize, Gravity.START or Gravity.CENTER_VERTICAL),
        )

        val windowWidthDp = (resources.displayMetrics.widthPixels / density).toInt().coerceAtLeast(320)
        val (statusMaxDp, badgeMaxDp) = VariantBadgePolicy.maxLabelWidthsDp(windowWidthDp, elderCare)

        centerCluster.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        statusContainer.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = touchSize
            minimumWidth = touchSize
            setOnClickListener { onStatusCapsuleClick?.invoke() }
        }
        statusContainer.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) })
        statusLabel.apply {
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(statusMaxDp)
        }
        statusContainer.addView(statusLabel, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        centerCluster.addView(statusContainer, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        variantBadgeView.apply {
            setMaxLabelWidthPx(dp(badgeMaxDp))
            onBadgeClick = { onVariantBadgeClick?.invoke() }
        }
        centerCluster.addView(
            variantBadgeView,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            },
        )
        addView(centerCluster, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            val safeMargin = MarsWorkbenchLayout.statusCapsuleMargin(touchSize, dp(MarsWorkbenchLayout.TOP_BAR_GAP_DP))
            leftMargin = safeMargin
            rightMargin = safeMargin
        })

        homeTitle.apply {
            text = "Abel"
            textSize = MarsType.PAGE_TITLE_SP
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = touchSize
            compoundDrawablePadding = dp(4)
            // Counterbalance the 14dp trailing chevron + 4dp gap so "Mars" sits optically centered.
            setPaddingRelative(dp(18), 0, 0, 0)
            contentDescription = "Abel 已就绪，切换助手，长按查看状态"
            pressFeedback()
            setOnClickListener { onVariantBadgeClick?.invoke() }
            setOnLongClickListener { onStatusCapsuleClick?.invoke(); true }
        }
        addView(homeTitle, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        newSessionButton.apply {
            scaleType = ImageView.ScaleType.CENTER
            minimumHeight = touchSize
            contentDescription = "新开对话"
            pressFeedback()
            setOnClickListener {
                if (homeVisible && onThemeQuickToggle != null) {
                    onThemeQuickToggle?.invoke()
                } else {
                    onNewSessionClick?.invoke()
                }
            }
        }
        addView(
            newSessionButton,
            LayoutParams(touchSize, touchSize, Gravity.END or Gravity.CENTER_VERTICAL),
        )

        themeButton.apply {
            scaleType = ImageView.ScaleType.CENTER
            pressFeedback()
            setOnClickListener { onThemeQuickToggle?.invoke() }
        }
        addView(themeButton, LayoutParams(touchSize, touchSize, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = touchSize
        })
        applyPalette(palette)
        setStatus(currentStatus)
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        bindBarSurface()
        updateScrollDivider()
        homeTitle.setTextColor(next.textPrimary)
        homeTitle.setCompoundDrawablesRelative(null, null, context.marsIcon(R.drawable.horizon_chevron_down, next.textPrimary, 14), null)
        drawerButton.setImageDrawable(context.marsIcon(R.drawable.horizon_drawer, next.textPrimary, 22))
        bindTrailingActionIcon(animate = false)
        bindStatusSurface()
        statusLabel.setTextColor(next.textPrimary)
        variantBadgeView.applyPalette(next)
        bindStatusVisual()
        invalidate()
    }

    fun setVariantSnapshot(snapshot: VariantUiSnapshot, animate: Boolean = true) {
        variantBadgeView.bind(snapshot, animate)
        defaultVariant = snapshot.active.isGeneral && !snapshot.locked && snapshot.promotionSuggestion == null &&
            snapshot.active.degradedNotice.isNullOrBlank()
        bindHomeTitle()
    }

    internal fun setHomeVisible(home: Boolean) {
        if (homeVisible == home) return
        homeVisible = home
        bindHomeTitle()
        bindBarSurface()
        bindStatusSurface()
        bindTrailingActionIcon(animate = true)
        requestLayout()
        invalidate()
    }

    internal fun setImmersiveVoiceActive(active: Boolean) {
        val next = active && !elderCare
        if (immersiveVoiceActive == next) return
        immersiveVoiceActive = next
        val chromeAlpha = if (next) 0.28f else 1f
        val interactive = !next
        drawerButton.alpha = chromeAlpha
        drawerButton.isEnabled = interactive
        drawerButton.isClickable = interactive
        newSessionButton.alpha = chromeAlpha
        newSessionButton.isEnabled = interactive
        newSessionButton.isClickable = interactive
        themeButton.alpha = chromeAlpha
        themeButton.isEnabled = interactive
        themeButton.isClickable = interactive
        variantBadgeView.alpha = chromeAlpha
        variantBadgeView.isEnabled = interactive
        variantBadgeView.isClickable = interactive
        homeTitle.alpha = chromeAlpha
        homeTitle.isEnabled = interactive
        homeTitle.isClickable = interactive
        invalidate()
    }

    private fun bindBarSurface() {
        val degraded = MarsPerformanceMode.isDegraded(context, elderCare = elderCare)
        val fused = !homeVisible && !elderCare
        background = if (fused) {
            InsetDrawable(
                MarsLiquidGlass.buildSurfaceDrawable(
                    density = density,
                    palette = palette,
                    cornerRadiusDp = MarsShape.CAPSULE_RADIUS_DP.toFloat(),
                    degraded = degraded,
                ),
                dp(4), dp(2), dp(4), dp(2),
            )
        } else android.graphics.drawable.ColorDrawable(palette.bgCanvas)
        setPadding(dp(4), 0, dp(4), 0)
        variantBadgeView.setEmbedded(fused)
    }

    private fun bindStatusSurface() {
        statusContainer.background = if (homeVisible || elderCare) InsetDrawable(
            MarsDrawables.matteCapsule(context, palette.bgSurfaceAlt, MarsWorkbenchLayout.capsuleBorder(palette), 0.85f),
            0, dp(8), 0, dp(8),
        ) else null
        statusContainer.setPadding(dp(6), 0, dp(6), 0)
    }

    private fun bindTrailingActionIcon(animate: Boolean) {
        val canToggleTheme = onThemeQuickToggle != null
        val themeIcon = if (palette.isDark) R.drawable.horizon_sun else R.drawable.horizon_moon
        themeButton.visibility = if (!homeVisible && canToggleTheme && !elderCare) VISIBLE else GONE
        themeButton.setImageDrawable(context.marsIcon(themeIcon, palette.textPrimary, 20))
        themeButton.contentDescription = if (palette.isDark) "切换护眼浅色模式" else "切换护眼深色模式"
        val showThemeToggle = homeVisible && onThemeQuickToggle != null
        val iconRes = when {
            !showThemeToggle -> R.drawable.horizon_new_chat
            palette.isDark -> R.drawable.horizon_sun
            else -> R.drawable.horizon_moon
        }
        newSessionButton.contentDescription = when {
            !showThemeToggle -> "新开对话"
            palette.isDark -> "切换护眼浅色模式"
            else -> "切换护眼深色模式"
        }
        val iconChanged = lastTrailingIconRes != 0 && lastTrailingIconRes != iconRes
        lastTrailingIconRes = iconRes
        newSessionButton.setImageDrawable(context.marsIcon(iconRes, palette.textPrimary, 22))
        if (animate && iconChanged && isAttachedToWindow && motionEnabled()) {
            newSessionButton.animate().cancel()
            newSessionButton.alpha = 0.55f
            newSessionButton.scaleX = 0.86f
            newSessionButton.scaleY = 0.86f
            newSessionButton.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(MarsMotion.COMPOSER_CROSSFADE_MS)
                .start()
        }
    }

    private fun bindHomeTitle() {
        val show = homeVisible && currentStatus == EngineStatus.READY && defaultVariant && topicTitle == null
        homeTitle.visibility = if (show) VISIBLE else GONE
        centerCluster.visibility = if (show) GONE else VISIBLE
    }

    fun setStatus(status: EngineStatus) {
        currentStatus = status
        bindStatusVisual()
    }

    fun setTopicTitle(title: String?) {
        val clean = title?.trim()?.takeIf { it.isNotEmpty() && it != "新会话" && it != "新对话" }
        if (topicTitle == clean) return
        topicTitle = clean
        bindStatusVisual()
    }

    private fun bindStatusVisual() {
        bindHomeTitle()
        val spec = MarsStatusCapsule.spec(currentStatus)
        val showTopic = currentStatus == EngineStatus.READY && !topicTitle.isNullOrBlank()
        statusLabel.text = if (showTopic) topicTitle else spec.label
        statusContainer.contentDescription = "${statusLabel.text}，点击查看状态"
        statusDot.configure(MarsWorkbenchLayout.statusDotInk(palette, spec.semantic), spec.pulsingDot)
    }

    internal fun setTimelineScrolled(scrolled: Boolean) {
        if (timelineScrolled == scrolled) return
        timelineScrolled = scrolled
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val trailing = if (themeButton.visibility == VISIBLE) 2 * touchSize else touchSize
        val layout = centerCluster.layoutParams as LayoutParams
        val gap = dp(MarsWorkbenchLayout.TOP_BAR_GAP_DP)
        layout.marginStart = touchSize + gap
        layout.marginEnd = trailing + gap
        val centerSpace = (width - paddingStart - paddingEnd - layout.marginStart - layout.marginEnd).coerceAtLeast(0)
        val badgeBudget = (centerSpace * 0.39f).toInt().coerceAtLeast(touchSize)
        variantBadgeView.setMaxLabelWidthPx((badgeBudget - dp(26)).coerceAtLeast(dp(44)))
        val maxStatusWidth = (centerSpace - badgeBudget - dp(33)).coerceAtLeast(dp(28))
        if (statusLabel.maxWidth != maxStatusWidth) statusLabel.maxWidth = maxStatusWidth
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val lp = centerCluster.layoutParams as LayoutParams
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val safeLeft = paddingLeft + if (rtl) lp.marginEnd else lp.marginStart
        val safeRight = width - paddingRight - if (rtl) lp.marginStart else lp.marginEnd
        val desiredLeft = safeLeft + ((safeRight - safeLeft - centerCluster.width) / 2).coerceAtLeast(0)
        centerCluster.offsetLeftAndRight(desiredLeft - centerCluster.left)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) updateScrollDivider()
    }

    private fun updateScrollDivider() {
        if (width <= 0) return
        val ink = palette.borderSubtle
        val edge = MarsColorMath.withAlpha(ink, 0)
        borderPaint.shader = LinearGradient(
            0f, 0f, width.toFloat(), 0f,
            intArrayOf(edge, ink, ink, edge), floatArrayOf(0f, 0.18f, 0.82f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (homeVisible || !timelineScrolled) return
        val strokePx = 0.75f * density
        canvas.drawRect(0f, height - strokePx, width.toFloat(), height.toFloat(), borderPaint)
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private class StatusDotView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private var pulsing = false
        private var startMs = 0L
        private var reducedMotion = false
        private var visibleInWindow = false
        private val pulseTick = Runnable {
            if (pulsing && !reducedMotion && visibleInWindow) invalidate()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            reducedMotion = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
            visibleInWindow = isShown && hasWindowFocus()
        }

        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            visibleInWindow = isVisible && hasWindowFocus()
            if (!visibleInWindow) removeCallbacks(pulseTick) else if (pulsing && !reducedMotion) invalidate()
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            visibleInWindow = isShown && hasWindowFocus
            if (!visibleInWindow) removeCallbacks(pulseTick) else if (pulsing && !reducedMotion) invalidate()
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(pulseTick)
            visibleInWindow = false
            super.onDetachedFromWindow()
        }

        fun configure(color: Int, pulse: Boolean) {
            paint.color = color
            pulsing = pulse
            removeCallbacks(pulseTick)
            if (pulse && startMs == 0L) startMs = SystemClock.uptimeMillis()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val pulse = if (pulsing) {
                MarsMotion.breathingAlpha(SystemClock.uptimeMillis() - startMs, MarsMotion.BREATHING_PERIOD_MS, reducedMotion)
            } else {
                1f
            }
            val r = minOf(width, height) / 2f * (0.5f + 0.5f * pulse)
            canvas.drawCircle(width / 2f, height / 2f, r, paint)
            if (pulsing && !reducedMotion && visibleInWindow) postDelayed(pulseTick, 32L)
        }
    }
}

internal object MarsWorkbenchLayout {
    private const val CARE_TOUCH_HEIGHT_DP = 52
    const val TOP_BAR_GAP_DP = 4
    const val MIN_CONTRAST = 4.5

    /** Minimum boundary contrast for a tappable capsule on the canvas (hairline `borderSubtle` is only ~1.4:1). */
    const val MIN_BOUNDARY_CONTRAST = 1.8

    fun capsuleBorder(palette: MarsPalette): Int =
        if (MarsColorMath.contrastRatio(palette.borderSubtle, palette.bgCanvas) >= MIN_BOUNDARY_CONTRAST) {
            palette.borderSubtle
        } else {
            palette.dropdownColors().fieldBorder
        }

    fun touchHeightDp(elderCare: Boolean): Int =
        if (elderCare) CARE_TOUCH_HEIGHT_DP else MarsDimens.MIN_TOUCH_TARGET_DP

    fun textSizeSp(base: Float, elderCare: Boolean): Float = if (elderCare) maxOf(16f, base + 2f) else base

    fun statusCapsuleMargin(sideButton: Int, gap: Int): Int = sideButton + gap

    fun statusDotInk(palette: MarsPalette, semantic: MarsSemantic): Int {
        val ink = palette.ink(semantic)
        return if (MarsColorMath.contrastRatio(ink, palette.bgSurfaceAlt) >= MIN_CONTRAST) ink else palette.textPrimary
    }
}
