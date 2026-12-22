package org.mobileagent.v2.app.ui.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.swarm.SwarmRunSummary
import org.mobileagent.v2.app.swarm.SwarmLiveProgress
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

/**
 * Compact collapsible swarm collaboration trajectory card.
 *
 * Defaults to a single-line summary (`多角色协作 · 3 个角色 · 4.2s`) with >= 48dp touch height,
 * expanding smoothly (or in zero frames when `ANIMATOR_DURATION_SCALE == 0f`) to show each
 * role's display name, abstract capability tier, status badge, and tabular duration.
 */
class MarsSwarmTraceCardView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val headerRow = LinearLayout(context)
    private val summaryView = TextView(context)
    private val toggleView = TextView(context)
    private val bodyContainer = LinearLayout(context)
    private val goalView = TextView(context)
    private val metaView = TextView(context)
    private val degradedView = TextView(context)
    private val rolesContainer = LinearLayout(context)
    private val progressLine = View(context).apply { pivotX = 0f; scaleX = 0f }
    private val progressTrack = android.widget.FrameLayout(context).apply {
        addView(progressLine, -1, -1)
    }

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var elderCare = false
    private var uiState: SwarmTraceCardUiState? = null
    private var expanded = false
    private var expandAnimator: ValueAnimator? = null

    init {
        orientation = VERTICAL
        visibility = View.GONE

        headerRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleExpanded() }
        }
        summaryView.apply {
            textSize = MarsType.CAPTION_SP
            typeface = Typeface.DEFAULT_BOLD
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        toggleView.apply {
            textSize = MarsType.BADGE_SP
            maxLines = 1
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        headerRow.addView(summaryView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(
            toggleView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            },
        )
        addView(headerRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        addView(progressTrack, LayoutParams(LayoutParams.MATCH_PARENT, dp(2)))
        bodyContainer.apply {
            orientation = VERTICAL
            visibility = View.GONE
        }
        goalView.apply {
            textSize = MarsType.CAPTION_SP
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        metaView.apply {
            textSize = MarsType.BADGE_SP
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        degradedView.apply {
            textSize = MarsType.BADGE_SP
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        rolesContainer.apply {
            orientation = VERTICAL
        }
        bodyContainer.addView(goalView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        bodyContainer.addView(metaView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        bodyContainer.addView(degradedView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        bodyContainer.addView(rolesContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        addView(bodyContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun bind(summary: SwarmRunSummary?, palette: MarsPalette, elderCare: Boolean = false) {
        val nextState = MarsSwarmTraceUiFormatter.format(summary)
        if (nextState == null) {
            hide()
            return
        }
        bindState(nextState, palette, elderCare)
        showProgress(1f, palette.accent(nextState.headerSemantic))
    }

    fun bindLiveProgress(progress: SwarmLiveProgress, palette: MarsPalette = this.palette, elderCare: Boolean = this.elderCare) {
        bindState(MarsSwarmTraceUiFormatter.formatLiveProgress(progress), palette, elderCare)
        showProgress(progress.completedRoles.toFloat() / progress.totalRoles.coerceAtLeast(1), palette.accentPrimary)
    }

    private fun showProgress(fraction: Float, color: Int) {
        progressTrack.background = MarsDrawables.matteCapsule(context, palette.borderSubtle)
        progressLine.background = MarsDrawables.matteCapsule(context, color)
        val target = fraction.coerceIn(0f, 1f)
        if (progressLine.tag == target && !isReducedMotion() && !elderCare) return
        progressLine.tag = target
        progressLine.animate().cancel()
        if (elderCare || isReducedMotion() || !isAttachedToWindow) {
            progressLine.scaleX = target
        } else {
            progressLine.animate().scaleX(target).setDuration(MarsMotion.CARD_EXPAND_MS).start()
        }
    }

    private fun bindState(nextState: SwarmTraceCardUiState, palette: MarsPalette, elderCare: Boolean) {
        val stateChanged = uiState != nextState
        // Timeline refreshes re-bind the same summary; skip the full child rebuild when nothing visible changed.
        if (!stateChanged && visibility == View.VISIBLE && this.palette == palette && this.elderCare == elderCare) return
        if (uiState != null && stateChanged && !elderCare) summaryView.revealChange(compact = true)
        this.uiState = nextState
        this.palette = palette
        this.elderCare = elderCare
        // The owning bubble is keyed by message id. Preserve disclosure through settlement.
        render(animateBody = false)
    }

    fun isExpanded(): Boolean = expanded

    internal fun hide() {
        expandAnimator?.cancel()
        expandAnimator = null
        progressLine.animate().cancel()
        progressLine.tag = null
        progressLine.scaleX = 0f
        uiState = null
        expanded = false
        visibility = View.GONE
        contentDescription = null
        summaryView.clearHiddenText()
        toggleView.clearHiddenText()
        goalView.clearHiddenText()
        metaView.clearHiddenText()
        degradedView.clearHiddenText()
        rolesContainer.removeAllViews()
    }

    private fun toggleExpanded() {
        if (uiState == null) return
        expanded = !expanded
        render(animateBody = true)
    }

    private fun render(animateBody: Boolean) {
        val state = uiState ?: return
        visibility = View.VISIBLE

        val reducedMotion = isReducedMotion()
        val matte = MarsMatteSurfacePolicy.resolve(
            palette = palette,
            reducedMotion = reducedMotion,
            elderCare = elderCare,
        )
        val colors = MarsSwarmTraceUiFormatter.resolveCardColors(palette, matte, state.headerSemantic)
        val touchDp = MarsWorkbenchLayout.touchHeightDp(elderCare)
        val padH = dp(MarsDimens.CARD_PADDING_H_DP)
        val padV = dp(4)
        setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)

        background = MarsCardDrawable(
            density = density,
            surfaceColor = colors.containerFill,
            borderColor = colors.containerBorder,
            railColor = colors.statusBarColor,
            corners = CornerRadii.all(MarsShape.CARD_RADIUS_DP),
            matteSpec = matte,
        )
        elevation = dp(matte.elevationDp.toInt()).toFloat()

        headerRow.minimumHeight = dp(touchDp)
        headerRow.contentDescription = state.contentDescription
        summaryView.apply {
            text = state.collapsedSummary
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            setTextColor(colors.titleText)
        }
        toggleView.apply {
            text = if (expanded) state.toggleHintExpanded else state.toggleHintCollapsed
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BADGE_SP, elderCare)
            setTextColor(colors.badgeText)
            background = MarsDrawables.matteCapsule(context, colors.badgeFill, colors.badgeBorder, matte.strokeWidthDp)
        }

        goalView.apply {
            val copy = state.goalSubtitle.takeIf { it.isNotEmpty() }
            bindOptionalText(copy)
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            setTextColor(colors.secondaryText)
        }
        metaView.apply {
            val copy = state.metaLine.takeIf { it.isNotEmpty() }
            bindOptionalText(copy)
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BADGE_SP, elderCare)
            setTextColor(colors.secondaryText)
        }
        degradedView.apply {
            val copy = state.degradedNotice
            bindOptionalText(copy)
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BADGE_SP, elderCare)
            setTextColor(palette.inkWarning)
        }

        while (rolesContainer.childCount > state.roleRows.size) rolesContainer.removeViewAt(rolesContainer.childCount - 1)
        state.roleRows.forEachIndexed { idx, row ->
            val key = Triple(row, palette, elderCare)
            if (rolesContainer.getChildAt(idx)?.tag == key) return@forEachIndexed
            if (idx < rolesContainer.childCount) rolesContainer.removeViewAt(idx)
            rolesContainer.addView(
                buildRoleRowView(row).apply {
                    tag = key
                    if (expanded && !elderCare) revealChange(idx, compact = true)
                }, idx,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = dp(4)
                },
            )
        }

        applyExpandedVisibility(animateBody && !reducedMotion && matte.allowAtmosphericPulse)
    }

    /**
     * Two-line row: the role name keeps the full first line next to status and duration, while the capability tier
     * and reasoning chips move to a second line so narrow screens and large fonts never squeeze the name away.
     */
    private fun buildRoleRowView(row: SwarmTraceRoleUiRow): View {
        val container = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(3), 0, dp(3))
        }
        val line = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val roleTitle = TextView(context).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            text = row.displayRole
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            setTextColor(palette.textPrimary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val (badgeFill, badgeBorder, badgeText) = MarsSwarmTraceUiFormatter.resolveRoleBadgeColors(palette, row.semantic)
        val statusChip = TextView(context).apply {
            text = row.statusLabel
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BADGE_SP, elderCare)
            setTextColor(badgeText)
            background = MarsDrawables.matteCapsule(context, badgeFill, badgeBorder)
            maxLines = 1
            setPadding(dp(7), dp(1), dp(7), dp(1))
        }
        val durationText = TextView(context).apply {
            text = row.durationText
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BADGE_SP, elderCare)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setTextColor(palette.textSecondary)
            maxLines = 1
            gravity = Gravity.END
        }
        line.addView(roleTitle, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        line.addView(statusChip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        line.addView(durationText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        container.addView(line, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val meta = TextView(context).apply {
            text = "${row.tierLabel} · ${row.reasoningEffortText}"
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BADGE_SP, elderCare)
            setTextColor(palette.textSecondary)
            fontFeatureSettings = MarsType.TABULAR_NUMS
        }
        container.addView(meta, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(1) })
        return container
    }

    private fun applyExpandedVisibility(animate: Boolean) {
        expandAnimator?.cancel()
        expandAnimator = null
        if (!expanded) {
            bodyContainer.visibility = View.GONE
            bodyContainer.alpha = 1f
            return
        }
        bodyContainer.visibility = View.VISIBLE
        if (!animate) {
            bodyContainer.alpha = 1f
            return
        }
        val easing = MarsEasing.EMPHASIZED_DECELERATE
        bodyContainer.alpha = 0f
        expandAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MarsMotion.CARD_EXPAND_MS
            interpolator = PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)
            addUpdateListener { anim ->
                bodyContainer.alpha = anim.animatedValue as Float
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        expandAnimator?.cancel()
        expandAnimator = null
        super.onDetachedFromWindow()
    }

    private fun isReducedMotion(): Boolean =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
