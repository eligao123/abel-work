package org.mobileagent.v2.app.ui.theme

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckedTextView
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ListView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import org.mobileagent.v2.app.R
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.widget.MarsSegmentedControlView
import kotlin.math.roundToInt

/** Applies the current palette to the native and legacy controls in a panel. */
internal object MarsLegacyPanelStyler {
    enum class Role {
        PRIMARY_TEXT, SECONDARY_TEXT, HINT, SUCCESS_TEXT, DANGER_TEXT,
        PRIMARY_ACTION, SECONDARY_ACTION, DANGER_ACTION, PILL_ACTION,
    }

    /** Theme-aware replacement for hard-coded white card fills in legacy panels (re-skinned again by [apply]). */
    fun neutralSurface(context: Context): Int = MarsThemeController(context).palette().surfaceElevated

    fun mark(view: View, role: Role) = view.setTag(R.id.mars_panel_role, role)

    fun apply(root: View, palette: MarsPalette) {
        if (root is MarsSegmentedControlView) {
            root.applyPalette(palette)
            return
        }
        val context = root.context
        val role = root.getTag(R.id.mars_panel_role) as? Role
        when (root) {
            is EditText -> {
                val start = root.paddingStart
                val top = root.paddingTop
                val end = root.paddingEnd
                val bottom = root.paddingBottom
                root.setTextColor(palette.textPrimary)
                root.setHintTextColor(palette.textHint)
                root.backgroundTintList = null
                root.background = inputBackground(context, palette)
                root.setPaddingRelative(
                    start.coerceAtLeast(context.dp(12)), top.coerceAtLeast(context.dp(8)),
                    end.coerceAtLeast(context.dp(12)), bottom.coerceAtLeast(context.dp(8)),
                )
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    root.textCursorDrawable = root.textCursorDrawable?.mutate()?.apply { setTint(palette.inkPrimary) }
                }
            }
            is CompoundButton -> {
                root.setTextColor(palette.textPrimary)
                val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                val tint = ColorStateList(states, intArrayOf(palette.accentPrimary, palette.textHint))
                if (root is Switch) {
                    root.thumbTintList = tint
                    root.trackTintList = ColorStateList(states, intArrayOf(palette.accentPrimary, palette.borderSubtle))
                } else {
                    root.buttonTintList = tint
                }
            }
            is Button -> styleButton(root, palette, role ?: legacyButtonRole(root))
            is Spinner -> {
                val colors = palette.dropdownColors()
                root.minimumHeight = context.dp(48)
                root.backgroundTintList = ColorStateList.valueOf(colors.itemText)
                root.setPopupBackgroundDrawable(dropdownPopupBackground(context, palette))
                (root.adapter as? MarsThemedSpinnerAdapter<*>)?.applyPalette(palette)
            }
            is ListView -> {
                val colors = palette.dropdownColors()
                root.setBackgroundColor(colors.popupSurface)
                root.divider = ColorDrawable(colors.rowDivider)
                root.dividerHeight = context.dp(1)
                (root.adapter as? MarsThemedSpinnerAdapter<*>)?.applyPalette(palette)
            }
            is TextView -> {
                if (role in ACTION_ROLES) {
                    styleButton(root, palette, checkNotNull(role))
                } else {
                    styleSurface(root, palette)
                    val colors = palette.dropdownColors()
                    val color = when {
                        role == Role.HINT -> palette.textHint
                        role == Role.SECONDARY_TEXT -> colors.secondaryLabelText
                        role == Role.SUCCESS_TEXT -> palette.inkSuccess
                        role == Role.DANGER_TEXT -> palette.inkDanger
                        role == Role.PRIMARY_TEXT || root.hasOnClickListeners() || root.typeface?.isBold == true -> palette.textPrimary
                        root.textSize <= TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, root.resources.displayMetrics) ->
                            colors.secondaryLabelText
                        else -> palette.textPrimary
                    }
                    root.setTextColor(color)
                }
            }
            else -> styleSurface(root, palette)
        }
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) apply(root.getChildAt(index), palette)
        }
    }

    private fun styleSurface(view: View, palette: MarsPalette) {
        when (val background = view.background) {
            is GradientDrawable -> if (background.color?.defaultColor?.let(MarsColorMath::alpha) == 255) {
                (background.mutate() as GradientDrawable).apply {
                    setColor(palette.surfaceElevated)
                    setStroke(strokePx(view.context, 0.85f), palette.borderSubtle)
                }
            }
            is ColorDrawable -> if (MarsColorMath.alpha(background.color) == 255) {
                (background.mutate() as ColorDrawable).color = palette.surfaceElevated
            }
        }
    }

    fun inputBackground(context: Context, palette: MarsPalette): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rounded(context, palette.surfaceInput, palette.accentPrimary, 12))
        addState(intArrayOf(), rounded(context, palette.surfaceInput, palette.borderSubtle, 12))
    }

    fun dropdownPopupBackground(context: Context, palette: MarsPalette): GradientDrawable {
        val colors = palette.dropdownColors()
        return GradientDrawable().apply {
            cornerRadius = context.dp(12).toFloat()
            setColor(colors.popupSurface)
            setStroke(context.dp(2).coerceAtLeast(2), colors.popupBorder)
        }
    }

    fun rounded(
        context: Context,
        fill: Int,
        stroke: Int,
        radiusDp: Int,
        strokeWidthDp: Float = 1f,
    ): GradientDrawable = GradientDrawable().apply {
        cornerRadius = radiusDp * context.resources.displayMetrics.density
        setColor(fill)
        setStroke(strokePx(context, strokeWidthDp), stroke)
    }

    private fun strokePx(context: Context, widthDp: Float): Int =
        (widthDp * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)

    fun ripple(palette: MarsPalette, background: GradientDrawable? = null): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(MarsColorMath.withAlpha(palette.accentPrimary, 42)),
            background,
            if (background == null) ColorDrawable(palette.accentPrimary) else null,
        )

    fun dialogBuilder(context: Context, palette: MarsPalette): AlertDialog.Builder = AlertDialog.Builder(
        context,
        if (palette.isDark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert,
    )

    fun showDialog(builder: AlertDialog.Builder, palette: MarsPalette): AlertDialog =
        builder.show().also { styleDialog(it, palette) }

    fun setMenuItems(
        builder: AlertDialog.Builder,
        palette: MarsPalette,
        items: List<String>,
        onClick: (Int) -> Unit,
    ): AlertDialog.Builder =
        builder.setAdapter(MarsThemedSpinnerAdapter(builder.context, items, palette = palette)) { _, index ->
            onClick(index)
        }

    fun styleDialog(dialog: AlertDialog, palette: MarsPalette) {
        val decor = dialog.window?.decorView ?: return
        val colors = palette.dropdownColors()
        dialog.window?.setBackgroundDrawable(
            InsetDrawable(rounded(decor.context, palette.surfaceElevated, colors.fieldBorder, 16), decor.context.dp(12)),
        )
        decor.findViewById<TextView>(android.R.id.message)?.let { mark(it, Role.SECONDARY_TEXT) }
        for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            dialog.getButton(which)?.let { button ->
                val role = when {
                    DANGER_WORDS.any(button.text.toString()::contains) -> Role.DANGER_ACTION
                    which == AlertDialog.BUTTON_POSITIVE -> Role.PRIMARY_ACTION
                    else -> Role.SECONDARY_ACTION
                }
                mark(button, role)
            }
        }
        apply(decor, palette)
    }

    fun showSingleChoice(
        context: Context,
        palette: MarsPalette,
        title: String,
        options: List<String>,
        selected: Int,
        onSelected: (Int) -> Unit,
    ) {
        val builder = dialogBuilder(context, palette)
        val adapter = MarsThemedSpinnerAdapter(
            builder.context, options, palette = palette, selectedIndex = { selected }, dialogRows = true,
        )
        builder.setTitle(title)
            .setSingleChoiceItems(adapter, selected) { dialog, index ->
                dialog.dismiss()
                onSelected(index)
            }
            .setNegativeButton("取消", null)
        showDialog(builder, palette)
    }

    private fun styleButton(button: TextView, palette: MarsPalette, role: Role) {
        val (fill, stroke, ink) = when (role) {
            Role.DANGER_ACTION -> Triple(palette.badgeContainer(MarsSemantic.DANGER), palette.accentDanger, palette.inkDanger)
            Role.PRIMARY_ACTION -> if (button.isSelected) {
                Triple(palette.accentPrimary, palette.accentPrimary, palette.onFill)
            } else {
                Triple(palette.primaryActionFill, palette.borderSubtle, palette.textPrimary)
            }
            Role.PILL_ACTION -> Triple(palette.primaryActionFill, palette.borderSubtle, palette.textPrimary)
            else -> Triple(palette.surfaceContainer, palette.borderSubtle, palette.textPrimary)
        }
        val radiusDp = if (role == Role.PILL_ACTION) 24 else 12
        val padding = intArrayOf(button.paddingStart, button.paddingTop, button.paddingEnd, button.paddingBottom)
        button.backgroundTintList = null
        button.background = StateListDrawable().apply {
            addState(
                intArrayOf(-android.R.attr.state_enabled),
                rounded(button.context, palette.disabledFill, palette.disabledBorder, radiusDp),
            )
            addState(
                intArrayOf(),
                ripple(palette, rounded(button.context, fill, stroke, radiusDp)),
            )
        }
        button.setPaddingRelative(padding[0], padding[1], padding[2], padding[3])
        button.setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(palette.disabledText, ink),
            ),
        )
        button.setAllCaps(false)
        if (role == Role.DANGER_ACTION || role == Role.PRIMARY_ACTION) {
            button.setTypeface(button.typeface, Typeface.BOLD)
        }
    }

    private fun legacyButtonRole(button: Button): Role {
        val text = button.text?.toString().orEmpty()
        return when {
            DANGER_WORDS.any(text::contains) -> Role.DANGER_ACTION
            button.isSelected || PRIMARY_WORDS.any(text::contains) -> Role.PRIMARY_ACTION
            else -> Role.SECONDARY_ACTION
        }
    }

    private val ACTION_ROLES = setOf(Role.PRIMARY_ACTION, Role.SECONDARY_ACTION, Role.DANGER_ACTION, Role.PILL_ACTION)
    private val PRIMARY_WORDS = listOf("保存", "检测", "确认", "发送", "创建", "继续", "提交", "启动")
    private val DANGER_WORDS = listOf("删除", "清除", "急停", "停止", "取消", "拒绝")
}

/** Native Spinner rows and single-choice dialog rows share the same palette. */
internal class MarsThemedSpinnerAdapter<T>(
    private val context: Context,
    private val values: List<T>,
    private val labelOf: (T) -> String = { it.toString() },
    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK,
    private val selectedIndex: () -> Int = { -1 },
    private val dialogRows: Boolean = false,
) : BaseAdapter() {
    fun applyPalette(next: MarsPalette) {
        if (palette == next) return
        palette = next
        notifyDataSetChanged()
    }

    override fun getCount(): Int = values.size
    override fun getItem(position: Int): T = values[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
        row(position, convertView, popup = dialogRows)

    override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
        row(position, convertView, popup = true)

    private fun row(position: Int, convertView: View?, popup: Boolean): View =
        (convertView as? TextView ?: if (dialogRows) CheckedTextView(context) else TextView(context)).apply {
            val colors = palette.dropdownColors()
            val selected = popup && position == selectedIndex()
            if (this is CheckedTextView) isChecked = selected
            text = labelOf(getItem(position))
            textSize = MarsType.BODY_SP
            typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setTextColor(colors.itemText)
            gravity = Gravity.CENTER_VERTICAL
            isSingleLine = !popup
            maxLines = if (popup) 3 else 1
            ellipsize = TextUtils.TruncateAt.END
            minHeight = context.dp(52)
            setPaddingRelative(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
            val fill = when {
                selected -> colors.selectedFill
                popup -> colors.popupSurface
                else -> colors.fieldSurface
            }
            val stroke = when {
                selected -> colors.selectedBorder
                popup -> colors.rowDivider
                else -> colors.fieldBorder
            }
            background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsLegacyPanelStyler.rounded(context, fill, stroke, 10),
            )
        }
}
