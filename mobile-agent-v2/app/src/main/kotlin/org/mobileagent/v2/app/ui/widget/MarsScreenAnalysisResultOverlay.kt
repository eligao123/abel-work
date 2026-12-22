package org.mobileagent.v2.app.ui.widget

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.mobileagent.v2.app.ui.ResponsiveInsetsAndroidAdapter
import org.mobileagent.v2.app.ui.edge.EdgeAnalysisCardState
import org.mobileagent.v2.app.ui.edge.EdgePanelChromePolicy
import org.mobileagent.v2.app.ui.edge.EdgeAnalysisPhase
import org.mobileagent.v2.app.ui.edge.EdgeScreen
import org.mobileagent.v2.app.ui.edge.EdgeSide
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.timeline.CornerRadii
import java.util.Locale
import kotlin.math.abs

/**
 * Pure-JVM layout & swipe-dismiss geometry for [MarsScreenAnalysisResultOverlay].
 * Guarantees compact non-MATCH_PARENT bounds and non-blocking WindowManager flags.
 */
object ScreenAnalysisResultLayout {
    const val FLAG_NOT_FOCUSABLE_BIT = 0x00000008
    const val FLAG_NOT_TOUCH_MODAL_BIT = 0x00000020
    const val FLAG_LAYOUT_IN_SCREEN_BIT = 0x00000100

    private const val MAX_CARD_WIDTH_DP = 356
    private const val HORIZONTAL_MARGIN_DP = 12
    private const val TOP_MARGIN_DP = 8
    private const val MAX_BODY_HEIGHT_DP = 260
    private const val SWIPE_DISMISS_FRACTION = 0.28f
    private const val SWIPE_MIN_DP = 72f
    private const val SWIPE_FLING_DP_PER_S = 600f

    fun requiredWindowFlags(): Int =
        FLAG_NOT_FOCUSABLE_BIT or FLAG_NOT_TOUCH_MODAL_BIT or FLAG_LAYOUT_IN_SCREEN_BIT

    fun compactCardWidthPx(screen: EdgeScreen): Int {
        val margin = screen.px(HORIZONTAL_MARGIN_DP)
        val available = (screen.widthPx - 2 * margin).coerceAtLeast(1)
        return minOf(available, screen.px(MAX_CARD_WIDTH_DP))
    }

    fun maxBodyHeightPx(screen: EdgeScreen): Int =
        minOf((screen.heightPx * 0.34f).toInt().coerceAtLeast(1), screen.px(MAX_BODY_HEIGHT_DP))

    fun windowOrigin(screen: EdgeScreen, dockSide: EdgeSide, cardWidthPx: Int): Pair<Int, Int> {
        val margin = screen.px(HORIZONTAL_MARGIN_DP)
        val x = when (dockSide) {
            EdgeSide.LEFT -> margin
            EdgeSide.RIGHT -> (screen.widthPx - cardWidthPx - margin).coerceAtLeast(margin)
        }
        val y = screen.safeTopPx + screen.px(TOP_MARGIN_DP)
        return x to y
    }

    fun shouldDismissSwipe(
        dxPx: Float,
        velocityXPxPerS: Float,
        cardWidthPx: Int,
        density: Float,
    ): Boolean {
        val distThreshold = maxOf(cardWidthPx * SWIPE_DISMISS_FRACTION, SWIPE_MIN_DP * density)
        val velThreshold = SWIPE_FLING_DP_PER_S * density
        return abs(dxPx) >= distThreshold ||
            (abs(velocityXPxPerS) >= velThreshold && dxPx * velocityXPxPerS >= 0f && abs(dxPx) >= 16f * density)
    }
}

/**
 * Compact translucent floating card showing edge screen-analysis results without stealing focus
 * or blocking touches outside its bounds. Supports left/right horizontal swipe-to-dismiss.
 */
class MarsScreenAnalysisResultOverlay(context: Context) {
    private val windowType: Int = resolveWindowType(context)
    private val hostContext: Context = createOverlayContext(context, windowType)
    private val windowManager: WindowManager = hostContext.getSystemService(WindowManager::class.java)
    private val density: Float = hostContext.resources.displayMetrics.density.coerceAtLeast(1f)
    private val touchSlop: Int = ViewConfiguration.get(hostContext).scaledTouchSlop

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var elderCare: Boolean = false
    private var dockSide: EdgeSide = EdgeSide.RIGHT
    private var currentState: EdgeAnalysisCardState = EdgeAnalysisCardState()
    private var temporarilyHidden: Boolean = false

    private var cardRoot: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var enterAnimator: ValueAnimator? = null
    private var dismissAnimator: ValueAnimator? = null
    private var velocityTracker: VelocityTracker? = null
    private var orbitBadge: HorizonMiniOrbitBadgeView? = null

    var onFollowUp: ((org.mobileagent.v2.app.screen.ScreenFollowUpAction) -> Unit)? = null
    var onCopySummary: (() -> Unit)? = null
    var onSendToMainChat: (() -> Unit)? = null
    var onDismissed: (() -> Unit)? = null

    val isShowing: Boolean get() = cardRoot?.isAttachedToWindow == true

    fun applyAppearance(nextPalette: MarsPalette, elderCare: Boolean) {
        this.palette = nextPalette
        this.elderCare = elderCare
        orbitBadge?.applyPalette(nextPalette)
        if (cardRoot != null && currentState.phase in setOf(EdgeAnalysisPhase.RESULT, EdgeAnalysisPhase.ERROR)) {
            bindState(currentState)
        }
    }

    fun showOrUpdate(state: EdgeAnalysisCardState, dockSide: EdgeSide) {
        this.dockSide = dockSide
        this.currentState = state
        if (state.phase != EdgeAnalysisPhase.RESULT && state.phase != EdgeAnalysisPhase.ERROR) {
            dismiss(animate = true)
            return
        }
        val wasShowing = cardRoot != null
        val root = cardRoot ?: buildCardView().also { cardRoot = it }
        bindState(state)
        val screen = readScreenMetrics()
        val widthPx = ScreenAnalysisResultLayout.compactCardWidthPx(screen)
        val (originX, originY) = ScreenAnalysisResultLayout.windowOrigin(screen, dockSide, widthPx)

        val params = layoutParams ?: WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            ScreenAnalysisResultLayout.requiredWindowFlags(),
            PixelFormat.TRANSLUCENT,
        ).apply {
            setTitle("Abel screen analysis card")
            gravity = Gravity.TOP or Gravity.LEFT
        }.also { layoutParams = it }

        params.width = widthPx
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.x = originX
        params.y = originY
        params.flags = ScreenAnalysisResultLayout.requiredWindowFlags()

        root.visibility = if (temporarilyHidden) View.INVISIBLE else View.VISIBLE
        if (!wasShowing) {
            runCatching { windowManager.addView(root, params) }
                .onFailure {
                    cardRoot = null
                    layoutParams = null
                    return
                }
            animateEnter(root)
        } else {
            runCatching { windowManager.updateViewLayout(root, params) }
        }
    }

    fun setTemporarilyHidden(hidden: Boolean) {
        temporarilyHidden = hidden
        cardRoot?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    fun dismiss(animate: Boolean = true) {
        val root = cardRoot ?: return
        enterAnimator?.cancel()
        dismissAnimator?.cancel()
        if (!animate || isReducedMotion() || !root.isAttachedToWindow) {
            removeRootImmediately(root)
            return
        }
        val easing = MarsEasing.ACCELERATE_EXIT
        val startAlpha = root.alpha
        val startY = root.translationY
        dismissAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 140L
            interpolator = PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                root.alpha = startAlpha * (1f - p)
                root.translationY = startY - dp(12) * p
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    removeRootImmediately(root)
                }
            })
            start()
        }
    }

    fun dismissImmediate() = dismiss(animate = false)

    private fun removeRootImmediately(root: LinearLayout) {
        recycleVelocity()
        if (cardRoot === root) {
            cardRoot = null
            layoutParams = null
        }
        runCatching {
            if (root.isAttachedToWindow) windowManager.removeViewImmediate(root)
        }
    }

    private fun animateEnter(root: View) {
        enterAnimator?.cancel()
        if (isReducedMotion()) {
            root.alpha = 1f
            root.translationX = 0f
            root.translationY = 0f
            return
        }
        root.alpha = 0f
        root.translationY = -dp(MarsMotion.CARD_ENTER_TRANSLATE_DP).toFloat()
        val easing = MarsEasing.EMPHASIZED_DECELERATE
        enterAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MarsMotion.CARD_ENTER_MS
            interpolator = PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                root.alpha = p
                root.translationY = -dp(MarsMotion.CARD_ENTER_TRANSLATE_DP) * (1f - p)
            }
            start()
        }
    }

    private lateinit var stitchView: TextView
    private lateinit var titleView: TextView
    private lateinit var badgeView: TextView
    private lateinit var metaView: TextView
    private lateinit var noticeView: TextView
    private lateinit var bodyScroll: ScrollView
    private lateinit var bodyView: TextView
    private lateinit var chips: LinearLayout
    private lateinit var actionRow: LinearLayout
    private lateinit var copyButton: TextView
    private lateinit var handoffButton: TextView
    private lateinit var closeButton: TextView

    @SuppressLint("ClickableViewAccessibility")
    private fun buildCardView(): LinearLayout {
        var downX = 0f
        var downY = 0f
        var swiping = false

        val container = object : LinearLayout(hostContext) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.rawX
                        downY = ev.rawY
                        swiping = false
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(ev)
                        val dx = ev.rawX - downX
                        val dy = ev.rawY - downY
                        if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.25f) {
                            swiping = true
                            return true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!swiping) recycleVelocity()
                    }
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(event)
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (!swiping && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.25f) {
                            swiping = true
                        }
                        if (swiping) {
                            translationX = dx
                            val width = width.coerceAtLeast(dp(240)).toFloat()
                            alpha = (1f - (abs(dx) / width) * 0.7f).coerceIn(0.25f, 1f)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        velocityTracker?.addMovement(event)
                        velocityTracker?.computeCurrentVelocity(1000)
                        val vx = velocityTracker?.xVelocity ?: 0f
                        recycleVelocity()
                        val dx = event.rawX - downX
                        val width = width.coerceAtLeast(dp(240))
                        if (swiping && ScreenAnalysisResultLayout.shouldDismissSwipe(dx, vx, width, density)) {
                            swipeOutAndDismiss(if (dx >= 0f) 1f else -1f)
                        } else {
                            snapBackCard()
                        }
                        swiping = false
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        recycleVelocity()
                        snapBackCard()
                        swiping = false
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }

        container.orientation = LinearLayout.VERTICAL
        container.setPadding(dp(MarsDimens.CARD_PADDING_H_DP), dp(MarsDimens.CARD_PADDING_V_DP), dp(MarsDimens.CARD_PADDING_H_DP), dp(MarsDimens.CARD_PADDING_V_DP))

        val header = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val particleBadge = HorizonMiniOrbitBadgeView(hostContext).apply { applyPalette(palette) }
        orbitBadge = particleBadge
        titleView = TextView(hostContext).apply {
            textSize = if (elderCare) 19f else MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        badgeView = TextView(hostContext).apply {
            textSize = MarsType.BADGE_SP
            setPadding(dp(8), dp(2), dp(8), dp(2))
            maxLines = 1
        }
        metaView = TextView(hostContext).apply {
            textSize = MarsType.CAPTION_SP
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 1
        }
        header.addView(particleBadge, LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(6) })
        header.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(badgeView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
        })
        header.addView(metaView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        container.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        stitchView = TextView(hostContext).apply {
            textSize = MarsType.CAPTION_SP
            fontFeatureSettings = MarsType.TABULAR_NUMS
        }
        container.addView(stitchView)
        noticeView = TextView(hostContext).apply {
            textSize = MarsType.CAPTION_SP
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
            visibility = View.GONE
        }
        container.addView(
            noticeView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )

        bodyView = TextView(hostContext).apply {
            textSize = if (elderCare) 19f else MarsType.BODY_SP
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
            setTextIsSelectable(false)
        }
        bodyScroll = ScrollView(hostContext).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(bodyView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        container.addView(
            bodyScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )

        chips = LinearLayout(hostContext)
        container.addView(android.widget.HorizontalScrollView(hostContext).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        })
        actionRow = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        copyButton = createActionButton("复制摘要") { onCopySummary?.invoke() }
        handoffButton = createActionButton("带上下文进主对话") { onSendToMainChat?.invoke() }
        closeButton = createActionButton("收起") {
            dismiss(animate = true)
            onDismissed?.invoke()
        }
        actionRow.addView(copyButton)
        actionRow.addView(handoffButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        actionRow.addView(closeButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        container.addView(
            actionRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            },
        )

        return container
    }

    private fun createActionButton(label: String, onClick: () -> Unit): TextView =
        TextView(hostContext).apply {
            text = label
            textSize = if (elderCare) 16f else MarsType.CAPTION_SP
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minHeight = dp(if (elderCare) 52 else MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onClick() }
        }

    private fun bindFollowUps(state: EdgeAnalysisCardState) {
        val chrome = EdgePanelChromePolicy.resolve(palette)
        val key = Triple(state.followUps, palette, elderCare)
        if (chips.tag == key) return
        chips.tag = key
        chips.removeAllViews()
        for ((index, action) in state.followUps.take(3).withIndex()) {
            chips.addView(createActionButton(action.labelZh) { onFollowUp?.invoke(action) }.apply {
                setTextColor(chrome.primaryText)
                background = android.graphics.drawable.InsetDrawable(MarsDrawables.matteCapsule(
                    hostContext, if (action.primary) chrome.surface else chrome.control,
                    if (action.primary) org.mobileagent.v2.app.ui.theme.MarsColorMath.withAlpha(chrome.primaryText, 77)
                    else chrome.border,
                ), 0, dp(7), 0, dp(7))
                if (!elderCare) {
                    revealChange(index)
                    pressFeedback()
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
    }

    private fun bindState(state: EdgeAnalysisCardState) {
        val root = cardRoot ?: return
        val chrome = EdgePanelChromePolicy.resolve(palette)
        val reducedMotion = isReducedMotion()
        val matte = MarsMatteSurfacePolicy.resolve(
            palette = palette,
            reducedMotion = reducedMotion,
            elderCare = elderCare,
            thirdPartyOverlay = true,
            elevated = true,
        )
        val railColor = if (state.semantic == MarsSemantic.NEUTRAL) null else palette.accent(state.semantic)
        root.background = MarsCardDrawable(
            density = density,
            surfaceColor = matte.surfaceColor,
            borderColor = matte.borderColor,
            railColor = railColor,
            corners = CornerRadii.all(MarsShape.CARD_RADIUS_DP),
            matteSpec = matte,
        )
        root.elevation = if (reducedMotion) 0f else dp(matte.elevationDp.toInt()).toFloat()

        titleView.fontFeatureSettings = MarsType.TABULAR_NUMS
        titleView.text = state.title.ifBlank { state.preset.labelZh }
        stitchView.text = state.stitchLabel
        stitchView.setTextColor(chrome.secondaryText)
        stitchView.visibility = if (state.stitchLabel == null) View.GONE else View.VISIBLE
        bindFollowUps(state)
        titleView.setTextColor(chrome.primaryText)
        titleView.textSize = if (elderCare) 19f else MarsType.TITLE_SP

        val badge = state.badgeLabel?.takeIf { it.isNotBlank() }
        if (badge != null) {
            badgeView.visibility = View.VISIBLE
            badgeView.text = badge
            badgeView.setTextColor(palette.ink(state.semantic))
            badgeView.background = MarsDrawables.badge(hostContext, palette, state.semantic)
        } else {
            badgeView.visibility = View.GONE
        }

        if (state.elapsedMs > 0L) {
            metaView.visibility = View.VISIBLE
            metaView.text = String.format(Locale.ROOT, "%.1fs", state.elapsedMs / 1000.0)
            metaView.setTextColor(chrome.secondaryText)
        } else {
            metaView.visibility = View.GONE
        }

        val notice = state.notice?.takeIf { it.isNotBlank() }
        if (notice != null) {
            noticeView.visibility = View.VISIBLE
            noticeView.text = notice
            noticeView.setTextColor(chrome.primaryText)
            noticeView.background = MarsDrawables.roundedRect(
                hostContext,
                fill = chrome.control,
                stroke = chrome.border,
                radiusDp = MarsShape.TABLE_RADIUS_DP,
            )
        } else {
            noticeView.visibility = View.GONE
        }

        bodyView.text = state.summary
        bodyView.setTextColor(chrome.primaryText)
        bodyView.textSize = if (elderCare) 19f else MarsType.BODY_SP

        val maxBodyPx = ScreenAnalysisResultLayout.maxBodyHeightPx(readScreenMetrics())
        bodyView.measure(
            View.MeasureSpec.makeMeasureSpec(ScreenAnalysisResultLayout.compactCardWidthPx(readScreenMetrics()) - dp(28), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val scrollLp = bodyScroll.layoutParams as LinearLayout.LayoutParams
        scrollLp.height = if (bodyView.measuredHeight > maxBodyPx) maxBodyPx else LinearLayout.LayoutParams.WRAP_CONTENT
        bodyScroll.layoutParams = scrollLp

        val minTouchPx = dp(if (elderCare) 52 else MarsDimens.MIN_TOUCH_TARGET_DP)
        copyButton.minHeight = minTouchPx
        handoffButton.minHeight = minTouchPx
        closeButton.minHeight = minTouchPx
        val actionTextSp = if (elderCare) 16f else MarsType.CAPTION_SP
        copyButton.textSize = actionTextSp
        handoffButton.textSize = actionTextSp
        closeButton.textSize = actionTextSp

        if (elderCare) {
            actionRow.orientation = LinearLayout.VERTICAL
            actionRow.gravity = Gravity.FILL_HORIZONTAL
            val stackedParams = { topSpace: Int ->
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(topSpace)
                    marginStart = 0
                }
            }
            copyButton.layoutParams = stackedParams(0)
            handoffButton.layoutParams = stackedParams(6)
            closeButton.layoutParams = stackedParams(6)
        } else {
            actionRow.orientation = LinearLayout.HORIZONTAL
            actionRow.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            val inlineParams = { startSpace: Int ->
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = 0
                    marginStart = dp(startSpace)
                }
            }
            copyButton.layoutParams = inlineParams(0)
            handoffButton.layoutParams = inlineParams(6)
            closeButton.layoutParams = inlineParams(6)
        }

        copyButton.visibility = if (state.canCopy && state.followUps.isEmpty()) View.VISIBLE else View.GONE
        copyButton.setTextColor(chrome.inverseText)
        copyButton.background = MarsDrawables.roundedRect(hostContext, chrome.primaryFill, chrome.border, MarsShape.CHIP_RADIUS_DP)

        handoffButton.visibility = if (state.canSendToMainChat && state.followUps.isEmpty()) View.VISIBLE else View.GONE
        handoffButton.setTextColor(chrome.primaryText)
        handoffButton.background = MarsDrawables.roundedRect(hostContext, chrome.control, chrome.border, MarsShape.CHIP_RADIUS_DP)

        closeButton.setTextColor(chrome.secondaryText)
        closeButton.background = null
    }

    private fun swipeOutAndDismiss(directionSign: Float) {
        val root = cardRoot ?: return
        dismissAnimator?.cancel()
        if (isReducedMotion()) {
            removeRootImmediately(root)
            onDismissed?.invoke()
            return
        }
        val startX = root.translationX
        val startAlpha = root.alpha
        val targetX = directionSign * (root.width.coerceAtLeast(dp(260)) + dp(32))
        val easing = MarsEasing.ACCELERATE_EXIT
        dismissAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 150L
            interpolator = PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                root.translationX = startX + (targetX - startX) * p
                root.alpha = startAlpha * (1f - p)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    removeRootImmediately(root)
                    onDismissed?.invoke()
                }
            })
            start()
        }
    }

    private fun snapBackCard() {
        val root = cardRoot ?: return
        if (isReducedMotion()) {
            root.translationX = 0f
            root.alpha = 1f
            return
        }
        val startX = root.translationX
        val startAlpha = root.alpha
        val easing = MarsEasing.DAMPED_SNAP
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MarsMotion.EDGE_SNAP_MS
            interpolator = PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                root.translationX = startX * (1f - p)
                root.alpha = startAlpha + (1f - startAlpha) * p
            }
            start()
        }
    }

    private fun createOverlayContext(source: Context, type: Int): Context {
        if (type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY ||
            source is AccessibilityService ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R
        ) {
            return source
        }
        val display = source.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return source
        return runCatching { source.createDisplayContext(display).createWindowContext(type, null) }.getOrDefault(source)
    }

    private fun resolveWindowType(source: Context): Int = when {
        source is AccessibilityService -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        Settings.canDrawOverlays(source.applicationContext) -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    }

    private fun readScreenMetrics(): EdgeScreen {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            return EdgeScreen(
                widthPx = metrics.bounds.width().coerceAtLeast(1),
                heightPx = metrics.bounds.height().coerceAtLeast(1),
                safeTopPx = insets.top.coerceAtLeast(0),
                safeBottomPx = insets.bottom.coerceAtLeast(0),
                density = density,
            )
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getMetrics(dm)
        val rootInsets = cardRoot?.takeIf { it.isAttachedToWindow }?.rootWindowInsets
        val legacy = ResponsiveInsetsAndroidAdapter.resolveLegacySafeInsets(hostContext, rootInsets)
        return EdgeScreen(
            widthPx = dm.widthPixels.coerceAtLeast(1),
            heightPx = dm.heightPixels.coerceAtLeast(1),
            safeTopPx = legacy.topPx,
            safeBottomPx = legacy.bottomPx,
            density = density,
        )
    }

    private fun recycleVelocity() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun isReducedMotion(): Boolean =
        Settings.Global.getFloat(hostContext.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
