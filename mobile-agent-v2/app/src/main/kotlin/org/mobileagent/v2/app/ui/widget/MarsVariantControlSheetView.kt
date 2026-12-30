package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Typeface
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.MarsExperiencePreferences
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.variant.MarsSeedVariants
import org.mobileagent.v2.app.variant.MarsVariantManifest
import org.mobileagent.v2.app.variant.PromotedVariantRecord
import org.mobileagent.v2.app.variant.VariantPromotionSuggestion
import org.mobileagent.v2.app.variant.VariantResolutionReason
import org.mobileagent.v2.app.variant.VariantRiskCap
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.app.variant.VariantUiSnapshot

/**
 * Compact control sheet rendered inside the top-bar variant popup.
 *
 * Strictly follows Mars matte surface rules:
 * - Max 2 surface layers (elevated matte container + `bgSurfaceAlt` detail strips + 1dp hairline dividers).
 * - Never uses pure black/white hex literals or atmospheric gradients.
 * - Minimum 48dp (52dp in elderCare) touch targets on all actions and `tnum` on numeric metrics.
 * - Explicit coverage of Normal, Empty, Loading, Error/Degraded, and Extreme Data states.
 */
class MarsVariantControlSheetView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val elderCare = MarsExperiencePreferences(context).mode == MarsExperienceMode.ELDER_CARE
    private val touchMinHeight = dp(MarsWorkbenchLayout.touchHeightDp(elderCare))

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var snapshot: VariantUiSnapshot = VariantUiSnapshot()

    var onResetToGeneral: (() -> Unit)? = null
    var onToggleLock: ((Boolean) -> Unit)? = null
    var onConfirmPromotion: ((VariantPromotionSuggestion) -> Unit)? = null
    var onDismissPromotion: ((String) -> Unit)? = null
    var onSelectSeedVariant: ((String) -> Unit)? = null
    var onRollbackPromoted: ((String) -> Unit)? = null
    var onDeletePromoted: ((String) -> Unit)? = null
    var onRetryRefresh: (() -> Unit)? = null

    private val titleView = TextView(context)
    private val subtitleView = TextView(context)
    private val originBadgeView = TextView(context)
    private val loadingView = TextView(context)
    private val errorContainer = LinearLayout(context)
    private val errorTextView = TextView(context)
    private val retryButton = TextView(context)

    private val degradedBanner = TextView(context)
    private val detailBlock = LinearLayout(context)
    private val detailRowsView = TextView(context)
    private val primaryActionsRow = LinearLayout(context)
    private val lockToggleButton = TextView(context)
    private val resetGeneralButton = TextView(context)

    private val quickSeedSectionTitle = TextView(context)
    private val quickSeedRow = LinearLayout(context)

    private val suggestionBlock = LinearLayout(context)
    private val suggestionTitle = TextView(context)
    private val suggestionBody = TextView(context)
    private val suggestionActionsRow = LinearLayout(context)
    private val confirmPromotionButton = TextView(context)
    private val dismissPromotionButton = TextView(context)

    private val promotedHeaderView = TextView(context)
    private val promotedEmptyView = TextView(context)
    private val promotedListContainer = LinearLayout(context)

    init {
        orientation = VERTICAL
        setPadding(
            dp(MarsDimens.CARD_PADDING_H_DP),
            dp(MarsDimens.CARD_PADDING_V_DP),
            dp(MarsDimens.CARD_PADDING_H_DP),
            dp(MarsDimens.CARD_PADDING_V_DP),
        )

        val headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleView.apply {
            textSize = if (elderCare) 19f else MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        originBadgeView.apply {
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BADGE_SP, elderCare)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            maxLines = 1
        }
        headerRow.addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(originBadgeView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
        })
        addView(headerRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        subtitleView.apply {
            text = "按你当前要做的事，自动匹配最顺手的工具和安全范围"
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
        }
        addView(subtitleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })

        loadingView.apply {
            text = "正在读取助手模式…"
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BODY_SP, elderCare)
            setPadding(0, dp(10), 0, dp(10))
            visibility = View.GONE
        }
        addView(loadingView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        errorContainer.apply {
            orientation = VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
        }
        errorTextView.apply {
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BODY_SP, elderCare)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        retryButton.apply {
            text = "重试"
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = touchMinHeight
            minWidth = touchMinHeight
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onRetryRefresh?.invoke() }
        }
        errorContainer.addView(errorTextView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        errorContainer.addView(retryButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        addView(errorContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        degradedBanner.apply {
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
            visibility = View.GONE
        }
        addView(degradedBanner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        detailBlock.apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        detailRowsView.apply {
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BODY_SP, elderCare)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
        }
        detailBlock.addView(detailRowsView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(detailBlock, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        primaryActionsRow.apply {
            orientation = if (elderCare) VERTICAL else HORIZONTAL
            gravity = if (elderCare) Gravity.FILL_HORIZONTAL else Gravity.START or Gravity.CENTER_VERTICAL
        }
        lockToggleButton.apply {
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = touchMinHeight
            minWidth = touchMinHeight
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { onToggleLock?.invoke(!snapshot.locked) }
        }
        resetGeneralButton.apply {
            text = "恢复通用"
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = touchMinHeight
            minWidth = touchMinHeight
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { onResetToGeneral?.invoke() }
        }
        primaryActionsRow.addView(lockToggleButton, actionButtonLp(startMargin = false))
        primaryActionsRow.addView(resetGeneralButton, actionButtonLp(startMargin = true))
        addView(primaryActionsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        suggestionBlock.apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        suggestionTitle.apply {
            textSize = if (elderCare) 18f else MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        suggestionBody.apply {
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
        }
        suggestionActionsRow.apply {
            orientation = if (elderCare) VERTICAL else HORIZONTAL
            gravity = if (elderCare) Gravity.FILL_HORIZONTAL else Gravity.END or Gravity.CENTER_VERTICAL
        }
        confirmPromotionButton.apply {
            text = "保存为常用模式"
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = touchMinHeight
            minWidth = touchMinHeight
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { snapshot.promotionSuggestion?.let { onConfirmPromotion?.invoke(it) } }
        }
        dismissPromotionButton.apply {
            text = "暂不保存"
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            gravity = Gravity.CENTER
            minHeight = touchMinHeight
            minWidth = touchMinHeight
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                snapshot.promotionSuggestion?.let { onDismissPromotion?.invoke(it.candidateManifest.variantId) }
            }
        }
        suggestionActionsRow.addView(confirmPromotionButton, actionButtonLp(startMargin = false))
        suggestionActionsRow.addView(dismissPromotionButton, actionButtonLp(startMargin = true))
        suggestionBlock.addView(suggestionTitle, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        suggestionBlock.addView(suggestionBody, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })
        suggestionBlock.addView(suggestionActionsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        addView(suggestionBlock, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })

        quickSeedSectionTitle.apply {
            text = "一键切换场景"
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            typeface = Typeface.DEFAULT_BOLD
        }
        addView(quickSeedSectionTitle, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })
        quickSeedRow.apply {
            orientation = if (elderCare) VERTICAL else HORIZONTAL
            setPaddingRelative(0, 0, dp(8), 0)
        }
        val seedContainer = if (elderCare) quickSeedRow else android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            addView(quickSeedRow)
        }
        addView(seedContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })

        promotedHeaderView.apply {
            text = "常用固定模式"
            textSize = if (elderCare) 18f else MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
        }
        addView(promotedHeaderView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })
        promotedEmptyView.apply {
            text = "高频使用某个场景后，会自动收藏在这里方便一键切换。"
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
        }
        addView(promotedEmptyView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        promotedListContainer.orientation = VERTICAL
        addView(promotedListContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })

        render(snapshot, palette)
    }

    fun applyPalette(next: MarsPalette) {
        render(snapshot, next)
    }

    fun render(nextSnapshot: VariantUiSnapshot, nextPalette: MarsPalette = palette) {
        snapshot = nextSnapshot
        palette = nextPalette

        val reducedMotion = isReducedMotion()
        val matte = MarsMatteSurfacePolicy.resolve(
            palette = palette,
            reducedMotion = reducedMotion,
            elderCare = elderCare,
            elevated = true,
        )
        background = MarsDrawables.roundedRect(
            context = context,
            fill = matte.surfaceColor,
            stroke = matte.borderColor,
            radiusDp = MarsShape.CARD_RADIUS_DP,
        )

        val active = snapshot.active
        val visual = VariantBadgePolicy.resolveVisual(
            active = active,
            locked = snapshot.locked,
            hasPromotionSuggestion = snapshot.promotionSuggestion != null,
        )
        val badgeColors = VariantBadgePolicy.resolveColors(palette, visual, matte)

        titleView.text = "助手模式"
        titleView.setTextColor(palette.textPrimary)
        subtitleView.setTextColor(palette.textSecondary)

        originBadgeView.text = friendlyBadge(active.manifest)
        originBadgeView.setTextColor(badgeColors.text)
        originBadgeView.background = MarsDrawables.matteCapsule(context, badgeColors.fill, badgeColors.border, matte.strokeWidthDp)

        loadingView.setTextColor(palette.textSecondary)
        loadingView.visibility = if (snapshot.isLoading) View.VISIBLE else View.GONE

        val errorMsg = snapshot.errorMessage?.let(VariantSecretGuard::redact)?.takeIf { it.isNotBlank() }
        if (errorMsg != null) {
            errorContainer.visibility = View.VISIBLE
            errorContainer.background = MarsDrawables.roundedRect(
                context,
                fill = palette.bgSurfaceAlt,
                stroke = palette.accentDanger,
                radiusDp = MarsShape.TABLE_RADIUS_DP,
            )
            errorTextView.text = errorMsg
            errorTextView.setTextColor(palette.inkDanger)
            retryButton.setTextColor(palette.inkPrimary)
            retryButton.background = MarsDrawables.roundedRect(
                context,
                fill = palette.primaryActionFill,
                stroke = matte.borderColor,
                radiusDp = MarsShape.CHIP_RADIUS_DP,
            )
        } else {
            errorContainer.visibility = View.GONE
        }

        val degradedNotice = active.degradedNotice?.let(VariantSecretGuard::redact)?.takeIf { it.isNotBlank() }
        if (degradedNotice != null) {
            degradedBanner.visibility = View.VISIBLE
            degradedBanner.text = degradedNotice
            degradedBanner.setTextColor(palette.inkWarning)
            degradedBanner.background = MarsDrawables.roundedRect(
                context,
                fill = palette.bgSurfaceAlt,
                stroke = palette.accentWarning,
                radiusDp = MarsShape.TABLE_RADIUS_DP,
            )
        } else {
            degradedBanner.visibility = View.GONE
        }

        detailBlock.background = MarsDrawables.roundedRect(
            context,
            fill = palette.bgSurfaceAlt,
            stroke = palette.borderSubtle,
            radiusDp = MarsShape.TABLE_RADIUS_DP,
        )
        val detailText = buildString {
            append("自动切换：").append(plainVariantResolutionReason(active.resolutionReason)).append('\n')
            append("模式策略：").append(active.modelSlot.labelZh)
            append(" · 思考强度：").append(active.reasoningEffort.displayLabel).append('\n')
            append("安全范围：").append(plainVariantRiskCap(active.maxRiskCap)).append('\n')
            append("可用能力：").append(plainVariantTools(VariantSheetFormatter.formatTools(active.effectiveTools, active.prunedTools))).append('\n')
            append("记忆分组：").append(plainVariantNamespace(active.memoryNamespace)).append('\n')
            append("使用情况：").append(plainVariantStats(VariantSheetFormatter.formatStats(snapshot.activeStats)))
        }
        detailRowsView.text = detailText
        detailRowsView.setTextColor(palette.textPrimary)

        val interactive = !snapshot.isLoading
        val canReset = interactive && (!active.isGeneral || snapshot.locked)
        lockToggleButton.isEnabled = interactive
        resetGeneralButton.isEnabled = canReset

        lockToggleButton.text = if (snapshot.locked) "取消固定" else "固定此模式"
        lockToggleButton.setTextColor(if (snapshot.locked) palette.inkPrimary else palette.textPrimary)
        lockToggleButton.background = MarsDrawables.roundedRect(
            context,
            fill = palette.primaryActionFill,
            stroke = matte.borderColor,
            radiusDp = MarsShape.CHIP_RADIUS_DP,
        )

        resetGeneralButton.alpha = if (canReset) 1f else 0.45f
        resetGeneralButton.setTextColor(
            if (canReset) palette.textPrimary else palette.textHint,
        )
        resetGeneralButton.background = MarsDrawables.roundedRect(
            context,
            fill = palette.bgSurfaceAlt,
            stroke = palette.borderSubtle,
            radiusDp = MarsShape.CHIP_RADIUS_DP,
        )

        renderSuggestion(snapshot.promotionSuggestion, matte.borderColor, interactive)
        renderQuickSeeds(active.variantId, matte.borderColor, interactive)
        renderPromotedList(snapshot.promotedVariants, matte.borderColor, interactive)
    }

    private fun renderSuggestion(
        suggestion: VariantPromotionSuggestion?,
        borderColor: Int,
        interactive: Boolean,
    ) {
        if (suggestion == null) {
            suggestionBlock.visibility = View.GONE
            return
        }
        suggestionBlock.visibility = View.VISIBLE
        suggestionBlock.background = MarsDrawables.roundedRect(
            context,
            fill = palette.bgSurfaceAlt,
            stroke = palette.accentSuccess,
            radiusDp = MarsShape.TABLE_RADIUS_DP,
        )
        suggestionTitle.text = "固定建议：${friendlyBadge(suggestion.candidateManifest)}"
        suggestionTitle.setTextColor(palette.inkSuccess)
        suggestionBody.text = VariantSheetFormatter.sanitizeCopy(suggestion.rationaleZh)
        suggestionBody.setTextColor(palette.textSecondary)

        confirmPromotionButton.isEnabled = interactive
        dismissPromotionButton.isEnabled = interactive
        confirmPromotionButton.setTextColor(palette.inkSuccess)
        confirmPromotionButton.background = MarsDrawables.roundedRect(
            context,
            fill = palette.primaryActionFill,
            stroke = borderColor,
            radiusDp = MarsShape.CHIP_RADIUS_DP,
        )
        dismissPromotionButton.setTextColor(palette.textSecondary)
        dismissPromotionButton.background = null
    }

    private fun renderQuickSeeds(activeId: String, borderColor: Int, interactive: Boolean) {
        quickSeedSectionTitle.setTextColor(palette.textSecondary)
        quickSeedRow.removeAllViews()
        for ((index, seed) in MarsSeedVariants.SPECIALIZED_SEEDS.withIndex()) {
            val selected = seed.variantId == activeId
            val chip = TextView(context).apply {
                text = seed.displayBadge
                contentDescription = "${seed.displayBadge}，${VariantSheetFormatter.formatTools(seed.allowedTools, emptySet())}"
                textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                minHeight = touchMinHeight
                minWidth = touchMinHeight
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                isEnabled = interactive
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setTextColor(if (selected) palette.inkPrimary else palette.textPrimary)
                background = MarsDrawables.roundedRect(
                    context,
                    fill = if (selected) palette.primaryActionFill else palette.bgSurfaceAlt,
                    stroke = if (selected) palette.accentPrimary else borderColor,
                    radiusDp = MarsShape.CHIP_RADIUS_DP,
                )
                if (!elderCare && interactive) {
                    pressFeedback()
                    if (selected) revealChange(compact = true)
                }
                setOnClickListener { onSelectSeedVariant?.invoke(seed.variantId) }
            }
            val lp = if (elderCare) {
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) topMargin = dp(6)
                }
            } else {
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) marginStart = dp(6)
                }
            }
            quickSeedRow.addView(chip, lp)
        }
    }

    private fun renderPromotedList(
        records: List<PromotedVariantRecord>,
        borderColor: Int,
        interactive: Boolean,
    ) {
        promotedHeaderView.setTextColor(palette.textPrimary)
        promotedListContainer.removeAllViews()
        if (records.isEmpty()) {
            promotedEmptyView.visibility = View.VISIBLE
            promotedEmptyView.setTextColor(palette.textSecondary)
            return
        }
        promotedEmptyView.visibility = View.GONE
        for ((index, record) in records.withIndex()) {
            if (index > 0) {
                val divider = View(context).apply {
                    setBackgroundColor(palette.borderSubtle)
                }
                promotedListContainer.addView(divider, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)).apply {
                    topMargin = dp(6)
                    bottomMargin = dp(6)
                })
            }
            promotedListContainer.addView(
                buildPromotedRow(record, borderColor, interactive),
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
        }
    }

    private fun buildPromotedRow(
        record: PromotedVariantRecord,
        borderColor: Int,
        interactive: Boolean,
    ): View {
        val row = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val title = TextView(context).apply {
            text = friendlyBadge(record.manifest)
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.BODY_SP, elderCare)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(palette.textPrimary)
        }
        val meta = TextView(context).apply {
            text = friendlyPromotedMeta(record)
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(palette.textSecondary)
        }
        val actions = LinearLayout(context).apply {
            orientation = if (elderCare) VERTICAL else HORIZONTAL
            gravity = if (elderCare) Gravity.FILL_HORIZONTAL else Gravity.END or Gravity.CENTER_VERTICAL
        }
        if (record.canRollback) {
            val rollbackBtn = TextView(context).apply {
                text = "恢复到上一版"
                textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
                gravity = Gravity.CENTER
                minHeight = touchMinHeight
                minWidth = touchMinHeight
                isEnabled = interactive
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setTextColor(palette.inkSecondary)
                background = MarsDrawables.roundedRect(context, palette.bgSurfaceAlt, borderColor, MarsShape.CHIP_RADIUS_DP)
                setOnClickListener { onRollbackPromoted?.invoke(record.manifest.variantId) }
            }
            actions.addView(rollbackBtn, actionButtonLp(startMargin = false))
        }
        val deleteBtn = TextView(context).apply {
            text = "删除"
            textSize = MarsWorkbenchLayout.textSizeSp(MarsType.CAPTION_SP, elderCare)
            gravity = Gravity.CENTER
            minHeight = touchMinHeight
            minWidth = touchMinHeight
            isEnabled = interactive
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setTextColor(palette.inkDanger)
            background = MarsDrawables.roundedRect(context, palette.bgSurfaceAlt, palette.accentDanger, MarsShape.CHIP_RADIUS_DP)
            setOnClickListener { onDeletePromoted?.invoke(record.manifest.variantId) }
        }
        actions.addView(deleteBtn, actionButtonLp(startMargin = record.canRollback))

        row.addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        row.addView(meta, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        row.addView(actions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })
        return row
    }

    private fun actionButtonLp(startMargin: Boolean): LayoutParams = if (elderCare) {
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            if (startMargin) topMargin = dp(6)
        }
    } else {
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            if (startMargin) marginStart = dp(8)
        }
    }

    private fun friendlyBadge(manifest: MarsVariantManifest): String =
        VariantSheetFormatter.sanitizeCopy(manifest.displayBadge).ifBlank { "通用" }

    private fun friendlyPromotedMeta(record: PromotedVariantRecord): String = plainPromotedVariantMeta(record)

    private fun isReducedMotion(): Boolean =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}

internal fun plainVariantResolutionReason(reason: VariantResolutionReason): String = when (reason) {
    VariantResolutionReason.GENERAL_DEFAULT -> "默认通用模式"
    VariantResolutionReason.USER_LOCKED -> "已固定为你选的模式"
    VariantResolutionReason.USER_RESET_GENERAL -> "已恢复通用模式"
    VariantResolutionReason.IDLE_RESET_GENERAL -> "闲置后已自动恢复通用模式"
    VariantResolutionReason.NEW_SESSION_RESET -> "新对话已自动恢复通用模式"
    VariantResolutionReason.SEED_MATCH -> "已匹配到合适的内置场景"
    VariantResolutionReason.PROMOTED_MATCH -> "已匹配到常用固定模式"
    VariantResolutionReason.STICKY_FOLLOW_UP -> "继续沿用当前模式"
    VariantResolutionReason.DOMAIN_DRIFT_SWITCH -> "话题变了，已自动切换模式"
    VariantResolutionReason.AD_HOC_SYNTHESIZED -> "已按当前任务临时匹配"
    VariantResolutionReason.AD_HOC_FALLBACK_GENERAL -> "已回退到通用模式"
    VariantResolutionReason.AUTONOMOUS_ACTIVATION -> "已自动启用合适模式"
}

internal fun plainVariantRiskCap(cap: VariantRiskCap): String = when (cap) {
    VariantRiskCap.READ_ONLY -> "只读，不会改动数据"
    VariantRiskCap.AUDITED_EXTERNAL -> "外部操作会留下记录"
}

internal fun plainVariantTools(text: String): String = text
    .replace("无（纯对话只读）", "仅对话，不改动手机")
    .replace("（已裁剪：", "（本模式未启用：")

internal fun plainVariantStats(text: String): String = if (text.contains("尚无运行统计")) {
    "还没用过"
} else {
    text.replace("触发 ", "使用 ").replace("异常/纠偏", "需纠正")
}

internal fun plainVariantNamespace(raw: String): String {
    val cleaned = VariantSheetFormatter.sanitizeCopy(raw)
    return if (cleaned.isBlank() || cleaned.equals("ns_general", ignoreCase = true)) "通用" else cleaned
}

internal fun plainPromotedVariantMeta(record: PromotedVariantRecord): String =
    VariantSheetFormatter.sanitizeCopy(VariantSheetFormatter.formatPromotedMeta(record))
        .replace("ns_general", "通用")
