package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType

internal const val MARS_SEGMENT_MIN_HEIGHT_DP = 48

/** Native single-selection control with equally sized touch targets. */
internal class MarsSegmentedControlView(context: Context) : LinearLayout(context) {
    private var palette = MarsThemeTokens.EYE_CARE_DARK
    private var model = MarsSegmentedControlModel(1)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
    }

    fun setOptions(options: List<String>, selected: Int, onSelected: (Int) -> Unit) {
        model = MarsSegmentedControlModel(options.size, selected)
        removeAllViews()
        options.forEachIndexed { index, label ->
            addView(TextView(context).apply {
                text = label
                textSize = MarsType.CAPTION_SP
                gravity = Gravity.CENTER
                minHeight = context.dp(MARS_SEGMENT_MIN_HEIGHT_DP)
                setPaddingRelative(context.dp(6), 0, context.dp(6), 0)
                setOnClickListener {
                    if (model.selectedIndex != index) {
                        select(index)
                        onSelected(index)
                    }
                }
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index > 0) marginStart = context.dp(4)
            })
        }
        applyPalette(palette)
    }

    fun select(index: Int) {
        model = model.select(index)
        render()
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        background = MarsDrawables.matteCapsule(context, next.surfaceInput, next.borderSubtle, strokeWidthDp = 0.85f)
        render()
    }

    private fun render() {
        for (index in 0 until childCount) {
            val button = getChildAt(index) as TextView
            val selected = index == model.selectedIndex
            button.isSelected = selected
            button.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            button.setTextColor(if (selected) palette.textPrimary else palette.textSecondary)
            button.background = MarsLegacyPanelStyler.ripple(
                palette,
                if (selected) MarsDrawables.matteCapsule(context, palette.primaryActionFill, palette.accentPrimary, strokeWidthDp = 0.85f)
                else null,
            )
        }
    }
}
