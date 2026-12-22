package org.mobileagent.v2.app

import android.app.Activity
import android.content.res.ColorStateList
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.shopping.PriceCompareUiController
import org.mobileagent.v2.app.shopping.PriceCompareUiState
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.widget.MarsDrawables

internal class PriceCompareCardSection(
    private val activity: Activity,
    private val priceCompareController: PriceCompareUiController,
    private val priceComparisonEnabled: () -> Boolean,
) {
    private var palette: MarsPalette = MarsThemeController(activity).palette(activity.resources.configuration)
    private lateinit var priceCompareCard: LinearLayout
    private lateinit var priceCompareToggleBtn: Button
    private lateinit var priceCompareBody: LinearLayout
    private lateinit var priceCompareHintText: TextView
    private lateinit var priceCompareQueryInput: EditText
    private lateinit var priceComparePlatformRow: LinearLayout
    private lateinit var priceCompareStartBtn: Button
    private lateinit var priceCompareStopBtn: Button
    private lateinit var priceCompareStatusText: TextView
    private lateinit var priceCompareBadgesText: TextView
    private lateinit var priceCompareAlertText: TextView
    private lateinit var priceCompareResultText: TextView

    fun buildPriceCompareCard(): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
        }
        priceCompareCard = card
        priceCompareToggleBtn = activity.button("平行比价黑板 · 展开 ▾") {
            priceCompareController.setCardExpanded(!priceCompareController.currentState().isCardExpanded)
        }.apply {
            textSize = 13f
            minHeight = activity.dp(36)
            minimumHeight = activity.dp(36)
        }
        card.addView(priceCompareToggleBtn)

        val initialState = priceCompareController.currentState()
        priceCompareBody = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (initialState.isCardExpanded) View.VISIBLE else View.GONE
            setPadding(0, activity.dp(6), 0, 0)
        }
        priceCompareHintText = activity.label("多平台只读平行比价 · 0-Token 清弹窗 · 遇滑块/登录/结算自动让权（绝不自动下单）", 12f)
        priceCompareBody.addView(priceCompareHintText)
        priceCompareQueryInput = EditText(activity).apply {
            hint = "输入比价商品名，如：冰美式 / 抽纸"
            setSingleLine(true)
            if (initialState.queryDraft.isNotEmpty()) {
                setText(initialState.queryDraft)
                setSelection(initialState.queryDraft.length)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    priceCompareController.updateQueryDraft(s?.toString().orEmpty())
                }
            })
        }
        priceCompareBody.addView(priceCompareQueryInput)

        val platformRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        priceComparePlatformRow = platformRow
        val selectedIds = priceCompareController.currentState().selectedPlatformIds
        priceCompareController.availablePlatforms.forEach { target ->
            val box = CheckBox(activity).apply {
                text = target.platformName
                textSize = 12f
                isChecked = target.platformId in selectedIds
                setOnCheckedChangeListener { _, checked ->
                    priceCompareController.togglePlatformSelection(target.platformId, checked)
                }
            }
            platformRow.addView(box)
        }
        priceCompareBody.addView(
            HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(platformRow)
            },
        )

        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        priceCompareStartBtn = activity.button("启动平行比价") {
            val query = priceCompareQueryInput.text.toString().trim()
            if (query.isEmpty()) {
                priceCompareQueryInput.error = "请输入比价商品名"
            } else {
                activity.hideSoftKeyboard()
                priceCompareController.startComparison(query, canStart = priceComparisonEnabled)
            }
        }
        priceCompareStopBtn = activity.button("停止比价") {
            priceCompareController.cancelComparison(triggerEmergencyStop = false)
        }
        btnRow.addView(priceCompareStartBtn, LinearLayout.LayoutParams(0, -2, 1f))
        btnRow.addView(priceCompareStopBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = activity.dp(6) })
        priceCompareBody.addView(btnRow)

        priceCompareStatusText = activity.label("未启动平行比价", 13f).apply {
            setPadding(activity.dp(2), activity.dp(6), activity.dp(2), activity.dp(2))
        }
        priceCompareBody.addView(priceCompareStatusText)

        priceCompareBadgesText = activity.label("", 12f).apply {
            setPadding(activity.dp(2), activity.dp(2), activity.dp(2), activity.dp(2))
            visibility = View.GONE
        }
        priceCompareBody.addView(priceCompareBadgesText)

        priceCompareAlertText = activity.label("", 12f).apply {
            setPadding(activity.dp(8), activity.dp(6), activity.dp(8), activity.dp(6))
            visibility = View.GONE
        }
        priceCompareBody.addView(
            priceCompareAlertText,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(4) },
        )

        priceCompareResultText = activity.label("", 13f).apply {
            setPadding(activity.dp(6), activity.dp(6), activity.dp(6), activity.dp(6))
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        priceCompareBody.addView(
            priceCompareResultText,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(4) },
        )

        card.addView(priceCompareBody)
        applyPalette(palette)
        return card
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        if (!::priceCompareCard.isInitialized) return
        priceCompareCard.background = MarsDrawables.roundedRect(
            activity, next.surfaceElevated, next.borderSubtle, 6,
        )
        priceCompareHintText.setTextColor(next.textSecondary)
        priceCompareQueryInput.setTextColor(next.textPrimary)
        priceCompareQueryInput.setHintTextColor(next.textHint)
        priceCompareQueryInput.background = MarsLegacyPanelStyler.inputBackground(activity, next)
        for (index in 0 until priceComparePlatformRow.childCount) {
            val box = priceComparePlatformRow.getChildAt(index) as? CheckBox ?: continue
            box.setTextColor(next.textPrimary)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            box.buttonTintList = ColorStateList(states, intArrayOf(next.accentPrimary, next.textHint))
        }
        priceCompareStatusText.setTextColor(next.textPrimary)
        priceCompareBadgesText.setTextColor(next.textSecondary)
        priceCompareAlertText.setTextColor(next.inkWarning)
        priceCompareAlertText.background = MarsDrawables.roundedRect(
            activity, next.badgeContainer(MarsSemantic.WARNING), next.accentWarning, 4,
        )
        priceCompareResultText.setTextColor(next.textPrimary)
        priceCompareResultText.background = MarsDrawables.roundedRect(
            activity, next.bgSurfaceAlt, next.borderSubtle, 4,
        )
        styleActionButtons()
    }

    private fun styleActionButtons() {
        styleActionButton(priceCompareToggleBtn, MarsLegacyPanelStyler.Role.SECONDARY_ACTION)
        styleActionButton(priceCompareStartBtn, MarsLegacyPanelStyler.Role.PRIMARY_ACTION)
        styleActionButton(priceCompareStopBtn, MarsLegacyPanelStyler.Role.DANGER_ACTION)
    }

    private fun styleActionButton(button: Button, role: MarsLegacyPanelStyler.Role) {
        val enabled = button.isEnabled
        val fill: Int
        val stroke: Int
        val ink: Int
        if (!enabled) {
            fill = palette.disabledFill
            stroke = palette.disabledBorder
            ink = palette.disabledText
        } else if (role == MarsLegacyPanelStyler.Role.DANGER_ACTION) {
            fill = palette.badgeContainer(MarsSemantic.DANGER)
            stroke = palette.accentDanger
            ink = palette.inkDanger
        } else if (role == MarsLegacyPanelStyler.Role.PRIMARY_ACTION) {
            fill = palette.primaryActionFill
            stroke = palette.borderSubtle
            ink = palette.textPrimary
        } else {
            fill = palette.surfaceContainer
            stroke = palette.borderSubtle
            ink = palette.textPrimary
        }
        button.alpha = 1f
        button.background = MarsLegacyPanelStyler.ripple(
            palette, MarsLegacyPanelStyler.rounded(activity, fill, stroke, 12),
        )
        button.setTextColor(ink)
    }

    private fun updatePriceCompareVisibility(state: PriceCompareUiState) {
        if (!::priceCompareBody.isInitialized) return
        priceCompareBody.visibility = if (state.isCardExpanded) View.VISIBLE else View.GONE
        val stateSuffix = when {
            state.isRunning -> "（进行中 ${state.completedPlatformCount}/${state.totalPlatformCount}）"
            state.requiresHumanHandoff -> "（需人工接管）"
            state.rankedQuotes.isNotEmpty() -> "（${state.rankedQuotes.size} 条报价）"
            else -> ""
        }
        priceCompareToggleBtn.text = if (state.isCardExpanded) {
            "平行比价黑板$stateSuffix · 收起 ▴"
        } else {
            "平行比价黑板$stateSuffix · 展开 ▾"
        }
    }

    fun renderPriceCompareState(state: PriceCompareUiState) {
        if (!::priceCompareStatusText.isInitialized) return
        updatePriceCompareVisibility(state)
        priceCompareStartBtn.isEnabled = !state.isRunning
        priceCompareStopBtn.isEnabled = state.isRunning
        styleActionButtons()
        priceCompareStatusText.text = state.statusLine
        if (state.platformBadges.isNotEmpty()) {
            priceCompareBadgesText.visibility = View.VISIBLE
            priceCompareBadgesText.text = "平台进度：${state.platformBadges.joinToString("  ") { it.badgeText }}"
        } else {
            priceCompareBadgesText.visibility = View.GONE
        }
        val alerts = buildList {
            state.barrierNotices.forEach { add(it.userPrompt) }
            if (state.sessionTainted) {
                add("Gate 1 已隔离 ${state.taintedIsolatedCount} 条可疑污染页面记录（未纳入排序与蒸馏）")
            }
        }
        if (alerts.isNotEmpty()) {
            priceCompareAlertText.visibility = View.VISIBLE
            priceCompareAlertText.text = alerts.joinToString("\n")
        } else {
            priceCompareAlertText.visibility = View.GONE
        }
        if (state.rankedQuotes.isNotEmpty() || state.summaryMarkdown.isNotBlank()) {
            priceCompareResultText.visibility = View.VISIBLE
            priceCompareResultText.text = if (state.rankedQuotes.isNotEmpty()) {
                buildString {
                    append("黑板对比结果（按折算单价优先升序）：\n")
                    state.rankedQuotes.forEach { row ->
                        append(row.formattedLine).append('\n')
                    }
                    if (state.unverifiedSpecCount > 0) {
                        append("提示：含 ").append(state.unverifiedSpecCount).append(" 条 [规格待核对] 报价，下单前请人工复核净含量与装量。")
                    }
                }.trimEnd()
            } else {
                state.summaryMarkdown.trim()
            }
        } else {
            priceCompareResultText.visibility = View.GONE
        }
    }
}
