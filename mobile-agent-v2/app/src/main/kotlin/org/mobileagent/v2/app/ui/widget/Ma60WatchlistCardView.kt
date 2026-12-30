package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.motion.MarsMotionKit
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
import org.mobileagent.v2.app.ui.motion.attachSpringPress
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import java.util.Locale

data class Ma60WatchlistEntry(
    val symbol: String,
    val displayName: String,
    val price: Double,
    val deviationPct: Double,
    val regimeLabel: String,
)

/**
 * MA60 watchlist observation card combining:
 * - NumberFlow-style [TabularTickerTextView] (anchored decimals/% + vertical digit roll, `tnum`)
 * - dnd-kit-style [MarsDragSortController] (long-press lift + proactive sibling yield + haptic)
 * - Strict 4dp/8dp MD3 spacing and Apple HIG typography hierarchy.
 */
class Ma60WatchlistCardView(context: Context) : LinearLayout(context) {
    private val headerRow = LinearLayout(context)
    private val titleView = TextView(context)
    private val hintView = TextView(context)
    private val listBox = LinearLayout(context).apply { orientation = VERTICAL }
    private val tickers = mutableMapOf<String, Pair<TabularTickerTextView, TabularTickerTextView>>()
    private val entries = mutableListOf<Ma60WatchlistEntry>()
    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK

    var onOrderChanged: ((List<String>) -> Unit)? = null
    var onSymbolClicked: ((Ma60WatchlistEntry) -> Unit)? = null

    init {
        orientation = VERTICAL
        setPadding(
            context.dp(MarsDimens.CARD_PADDING_H_DP),
            context.dp(MarsDimens.CARD_PADDING_V_DP),
            context.dp(MarsDimens.CARD_PADDING_H_DP),
            context.dp(MarsDimens.CARD_PADDING_V_DP),
        )
        headerRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleView.apply {
            text = "MA60 行情观察"
            textSize = MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
        }
        hintView.apply {
            text = "长按拖动排序"
            textSize = MarsType.CAPTION_SP
        }
        headerRow.addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(hintView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(headerRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(MarsDimens.SPACE_XS)
        })
        addView(listBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        applyPalette(palette)
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        val degraded = MarsPerformanceMode.isDegraded(context)
        val matte = MarsMatteSurfacePolicy.resolve(next, reducedMotion = degraded)
        background = MarsDrawables.roundedRect(context, matte.surfaceColor, matte.borderColor, MarsShape.CARD_RADIUS_DP)
        titleView.setTextColor(next.textPrimary)
        hintView.setTextColor(next.textSecondary)
        rebuildRows()
    }

    fun submitEntries(nextEntries: List<Ma60WatchlistEntry>, animate: Boolean = true) {
        val sameOrder = entries.size == nextEntries.size &&
            entries.indices.all { entries[it].symbol == nextEntries[it].symbol }
        entries.clear()
        entries.addAll(nextEntries)
        if (sameOrder && tickers.isNotEmpty()) {
            val degraded = MarsPerformanceMode.isDegraded(context)
            nextEntries.forEach { item ->
                val pair = tickers[item.symbol] ?: return@forEach
                pair.first.setText(formatPrice(item.price), animate && !degraded)
                pair.second.setText(formatDeviation(item.deviationPct), animate && !degraded)
                pair.second.setTextColor(if (item.deviationPct >= 0.0) palette.inkSuccess else palette.inkDanger)
            }
            return
        }
        rebuildRows()
    }

    private fun rebuildRows() {
        listBox.removeAllViews()
        tickers.clear()
        val degraded = MarsPerformanceMode.isDegraded(context)
        entries.forEachIndexed { index, item ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                setPadding(
                    context.dp(MarsDimens.SPACE_SM),
                    context.dp(MarsDimens.SPACE_XS),
                    context.dp(MarsDimens.SPACE_SM),
                    context.dp(MarsDimens.SPACE_XS),
                )
                background = MarsDrawables.roundedRect(context, palette.bgSurfaceAlt, palette.borderSubtle, MarsShape.TABLE_RADIUS_DP)
                contentDescription = "${item.displayName} ${item.symbol}，${formatPrice(item.price)}，偏离 ${formatDeviation(item.deviationPct)}"
                attachSpringPress(MarsMotionKit.PRESS_SCALE_DOWN)
                setOnClickListener { onSymbolClicked?.invoke(item) }
            }
            val leftCol = LinearLayout(context).apply { orientation = VERTICAL }
            leftCol.addView(TextView(context).apply {
                text = item.displayName
                textSize = MarsType.BODY_SP
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(palette.textPrimary)
            })
            leftCol.addView(TextView(context).apply {
                text = "${item.symbol} · ${item.regimeLabel}"
                textSize = MarsType.CAPTION_SP
                fontFeatureSettings = MarsType.TABULAR_NUMS
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(palette.textSecondary)
            })

            val rightCol = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.END
            }
            val priceTicker = TabularTickerTextView(context).apply {
                setDegraded(degraded)
                setTextSizeSp(MarsType.BODY_SP)
                setBold(true)
                setTextColor(palette.textPrimary)
                setText(formatPrice(item.price), animate = false)
            }
            val devTicker = TabularTickerTextView(context).apply {
                setDegraded(degraded)
                setTextSizeSp(MarsType.CAPTION_SP)
                setTextColor(if (item.deviationPct >= 0.0) palette.inkSuccess else palette.inkDanger)
                setText(formatDeviation(item.deviationPct), animate = false)
            }
            rightCol.addView(priceTicker, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            rightCol.addView(devTicker, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            tickers[item.symbol] = priceTicker to devTicker

            row.addView(leftCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            row.addView(rightCol, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            listBox.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) topMargin = context.dp(MarsDimens.SPACE_XS)
            })
        }
        MarsDragSortController.attach(listBox) { from, to ->
            val reordered = DragSortGeometry.reorder(entries.toList(), from, to)
            entries.clear()
            entries.addAll(reordered)
            onOrderChanged?.invoke(reordered.map { it.symbol })
        }
    }

    private fun formatPrice(value: Double): String = String.format(Locale.US, "%.3f", value)
    private fun formatDeviation(pct: Double): String = String.format(Locale.US, "%+.2f%%", pct)
}
