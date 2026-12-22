package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.model.TokenUsageFormatter
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.research.WebResearchAppFallback
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.timeline.MarsTimelineCardSpec
import org.mobileagent.v2.app.ui.timeline.PriceTableViewModel
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind

/**
 * PRICE_TABLE_CARD body: title, horizontally scrollable compact table (sticky-looking first column via
 * stronger weight, tabular numerals, zebra rows, sage "lowest" badge) and a provenance footer.
 */
class MarsPriceTableCardView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val title = TextView(context)
    private val scroller = HorizontalScrollView(context)
    private val table = LinearLayout(context)
    private val footer = TextView(context)
    private val appLookup = TextView(context)
    private val usageView = tokenMetadataView(context)

    init {
        orientation = VERTICAL
        val padH = dp(MarsDimens.CARD_PADDING_H_DP)
        val padV = dp(MarsDimens.CARD_PADDING_V_DP)
        setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)
        title.textSize = MarsType.TITLE_SP
        title.typeface = Typeface.DEFAULT_BOLD
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        table.orientation = VERTICAL
        scroller.isHorizontalScrollBarEnabled = false
        scroller.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        scroller.addView(table, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        addView(usageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        footer.textSize = MarsType.CAPTION_SP
        addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        appLookup.apply {
            text = WebResearchAppFallback.LABEL
            textSize = MarsType.CAPTION_SP
            gravity = Gravity.CENTER
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            visibility = View.GONE
        }
        addView(appLookup, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    fun bind(
        titleText: String,
        model: PriceTableViewModel,
        palette: MarsPalette,
        usage: TokenUsageSnapshot? = null,
        onAppLookup: (() -> Unit)? = null,
    ) {
        background = MarsDrawables.forSpec(context, palette, MarsTimelineCardSpec.forKind(TimelineCardKind.PRICE_TABLE_CARD))
        title.text = titleText
        title.setTextColor(palette.textPrimary)
        usageView.bindTokenMetadata(usage?.let(TokenUsageFormatter::formatTotal), palette)
        scroller.visibility = if (model.rows.isEmpty()) View.GONE else View.VISIBLE
        footer.text = model.footer
        footer.setTextColor(if (model.footerWarning) palette.inkWarning else palette.textSecondary)
        appLookup.visibility = if (onAppLookup != null) View.VISIBLE else View.GONE
        appLookup.setOnClickListener(if (onAppLookup == null) null else View.OnClickListener { onAppLookup() })
        appLookup.setTextColor(palette.ink(MarsSemantic.NEUTRAL))
        appLookup.background = MarsDrawables.badge(context, palette, MarsSemantic.NEUTRAL)

        val rowSpecs = buildList {
            add(RowSpec(model.header, header = true, zebra = false, highlights = emptySet()))
            model.rows.forEach { r ->
                val texts = listOf(r.model) + r.cells.map { it.text } + r.spreadText
                val highlights = r.cells.withIndex().filter { it.value.isLowestInRow }.map { it.index + 1 }.toSet()
                add(RowSpec(texts, header = false, zebra = r.zebra, highlights = highlights))
            }
        }
        while (table.childCount > rowSpecs.size) table.removeViewAt(table.childCount - 1)
        rowSpecs.forEachIndexed { index, spec ->
            val existing = table.getChildAt(index) as? LinearLayout
            val bound = bindRow(existing, spec, palette)
            if (existing == null) table.addView(bound)
        }
        contentDescription = buildString {
            append(titleText).append("。")
            model.rows.forEach { r ->
                append(r.model).append("：")
                model.header.drop(1).dropLast(1).zip(r.cells).forEach { (ch, cell) ->
                    append(ch).append(' ').append(cell.text)
                    if (cell.isLowestInRow) append("（最低）")
                    append("，")
                }
                append("差价 ").append(r.spreadText).append("。")
            }
            append(model.footer)
        }
    }

    private data class RowSpec(
        val texts: List<String>,
        val header: Boolean,
        val zebra: Boolean,
        val highlights: Set<Int>,
    )

    private fun bindRow(existing: LinearLayout?, spec: RowSpec, palette: MarsPalette): LinearLayout {
        val row = existing ?: LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(MarsDimens.TABLE_ROW_HEIGHT_DP)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        if (spec.zebra) row.setBackgroundColor(palette.bgSurfaceAlt) else row.background = null
        while (row.childCount > spec.texts.size) row.removeViewAt(row.childCount - 1)
        spec.texts.forEachIndexed { index, text ->
            val first = index == 0
            val highlighted = index in spec.highlights
            val existingCell = row.getChildAt(index) as? TextView
            val cell = existingCell ?: TextView(context).apply {
                textSize = MarsType.TABLE_SP
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                fontFeatureSettings = MarsType.TABULAR_NUMS
                gravity = if (first) Gravity.START or Gravity.CENTER_VERTICAL else Gravity.END or Gravity.CENTER_VERTICAL
                minWidth = dp(if (first) MarsDimens.TABLE_FIRST_COL_MIN_DP else MarsDimens.TABLE_COL_MIN_DP)
                maxWidth = dp(if (first) 140 else 120)
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            cell.text = text
            cell.gravity = if (first) Gravity.START or Gravity.CENTER_VERTICAL else Gravity.END or Gravity.CENTER_VERTICAL
            cell.minWidth = dp(if (first) MarsDimens.TABLE_FIRST_COL_MIN_DP else MarsDimens.TABLE_COL_MIN_DP)
            cell.maxWidth = dp(if (first) 140 else 120)
            cell.setPadding(dp(8), dp(4), dp(8), dp(4))
            cell.setTextColor(if (spec.header) palette.textSecondary else palette.textPrimary)
            cell.typeface = if (spec.header || first) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            cell.background = null
            if (highlighted) {
                cell.setTextColor(palette.ink(MarsSemantic.SUCCESS))
                cell.typeface = Typeface.DEFAULT_BOLD
                cell.background = MarsDrawables.badge(context, palette, MarsSemantic.SUCCESS)
            }
            val lp = cell.layoutParams as? LayoutParams ?: LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            lp.width = LayoutParams.WRAP_CONTENT
            lp.height = LayoutParams.WRAP_CONTENT
            if (highlighted) lp.setMargins(dp(2), dp(3), dp(2), dp(3)) else lp.setMargins(0, 0, 0, 0)
            if (existingCell == null) row.addView(cell, lp) else cell.layoutParams = lp
        }
        return row
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
