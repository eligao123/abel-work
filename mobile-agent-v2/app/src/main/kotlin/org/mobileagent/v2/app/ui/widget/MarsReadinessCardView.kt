package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType

data class MarsReadinessInput(
    val apiKeyConfigured: Boolean,
    val accessibilityEnabled: Boolean,
    val elderCare: Boolean,
    val homeVisible: Boolean,
    val dismissedMissingMask: Int = 0,
)

/** Pure 2-step home readiness policy: model connection + accessibility service. */
object MarsReadinessStateResolver {
    const val STEP_MODEL = 1
    const val STEP_ACCESSIBILITY = 2
    const val HEADLINE_TWO_STEPS = "开始前还差 2 步：① 连接模型 ② 开启无障碍"
    const val HEADLINE_MODEL_ONLY = "开始前还差 1 步：① 连接模型"
    const val HEADLINE_ACCESSIBILITY_ONLY = "开始前还差 1 步：② 开启无障碍"

    fun missingMask(apiKeyConfigured: Boolean, accessibilityEnabled: Boolean): Int =
        (if (apiKeyConfigured) 0 else STEP_MODEL) or (if (accessibilityEnabled) 0 else STEP_ACCESSIBILITY)

    fun shouldShow(input: MarsReadinessInput): Boolean {
        if (input.elderCare || !input.homeVisible) return false
        val mask = missingMask(input.apiKeyConfigured, input.accessibilityEnabled)
        return mask != 0 && mask != input.dismissedMissingMask
    }

    fun headline(missingMask: Int): String = when (missingMask) {
        3 -> HEADLINE_TWO_STEPS
        STEP_MODEL -> HEADLINE_MODEL_ONLY
        STEP_ACCESSIBILITY -> HEADLINE_ACCESSIBILITY_ONLY
        else -> ""
    }
}

/**
 * Gentle 2-step readiness card for normal Home. It stays hidden in elder-care mode, when both
 * steps are complete, or after the user dismisses this exact set of missing steps.
 */
class MarsReadinessCardView(context: Context) : LinearLayout(context) {
    var onOpenModelSettings: (() -> Unit)? = null
    var onOpenAccessibilitySettings: (() -> Unit)? = null
    var onDismissed: (() -> Unit)? = null

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var dismissedMask: Int = prefs.getInt(KEY_DISMISSED_MASK, 0)
    private var currentMask: Int = 0
    private var elderCare: Boolean = false

    private val headlineView: TextView
    private val checklistView: TextView
    private val connectButton: TextView
    private val accessibilityButton: TextView
    private val dismissButton: TextView

    init {
        orientation = VERTICAL
        setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
        visibility = View.GONE

        headlineView = createText(MarsType.BODY_SP, bold = true).apply {
            isAccessibilityHeading = true
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(headlineView)

        checklistView = createText(MarsType.CAPTION_SP, bold = false).apply {
            text = "① 连接模型　② 开启无障碍"
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(checklistView, topMargin(4))

        val actionRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        connectButton = actionButton("连接模型") { onOpenModelSettings?.invoke() }
        accessibilityButton = actionButton("开启无障碍") { onOpenAccessibilitySettings?.invoke() }
        dismissButton = actionButton("先不提醒") { dismissForCurrentSet() }
        actionRow.addView(connectButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
        actionRow.addView(accessibilityButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) })
        actionRow.addView(dismissButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(actionRow, topMargin(10))

        applyPalette(palette)
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        style()
    }

    fun refresh(
        apiKeyConfigured: Boolean,
        accessibilityEnabled: Boolean,
        elderCare: Boolean,
        homeVisible: Boolean,
        palette: MarsPalette,
    ) {
        this.palette = palette
        this.elderCare = elderCare
        currentMask = MarsReadinessStateResolver.missingMask(apiKeyConfigured, accessibilityEnabled)
        if (currentMask == 0 && dismissedMask != 0) {
            dismissedMask = 0
            prefs.edit().remove(KEY_DISMISSED_MASK).apply()
        }
        val show = MarsReadinessStateResolver.shouldShow(
            MarsReadinessInput(
                apiKeyConfigured = apiKeyConfigured,
                accessibilityEnabled = accessibilityEnabled,
                elderCare = elderCare,
                homeVisible = homeVisible,
                dismissedMissingMask = dismissedMask,
            ),
        )
        visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        headlineView.text = MarsReadinessStateResolver.headline(currentMask)
        connectButton.visibility = if (currentMask and MarsReadinessStateResolver.STEP_MODEL != 0) View.VISIBLE else View.GONE
        accessibilityButton.visibility =
            if (currentMask and MarsReadinessStateResolver.STEP_ACCESSIBILITY != 0) View.VISIBLE else View.GONE
        style()
    }

    private fun dismissForCurrentSet() {
        dismissedMask = currentMask
        prefs.edit().putInt(KEY_DISMISSED_MASK, currentMask).apply()
        visibility = View.GONE
        onDismissed?.invoke()
    }

    private fun style() {
        val matte = MarsMatteSurfacePolicy.resolve(
            palette = palette,
            reducedMotion = true,
            elderCare = elderCare,
            elevated = false,
        )
        background = MarsDrawables.roundedRect(
            context,
            matte.surfaceColor,
            matte.borderColor,
            MarsShape.CARD_RADIUS_DP,
        )
        headlineView.setTextColor(palette.textPrimary)
        checklistView.setTextColor(palette.textSecondary)
        styleButton(connectButton, primary = true)
        styleButton(accessibilityButton, primary = true)
        styleButton(dismissButton, primary = false)
    }

    private fun styleButton(button: TextView, primary: Boolean) {
        button.setTextColor(if (primary) palette.onFill else palette.textPrimary)
        val fill = if (primary) palette.accentPrimary else palette.bgSurfaceAlt
        val stroke: Int? = if (primary) null else palette.borderSubtle
        button.background = MarsLegacyPanelStyler.ripple(
            palette,
            MarsDrawables.capsule(context, fill, stroke),
        )
    }

    private fun actionButton(label: String, onClick: () -> Unit): TextView = createText(MarsType.TABLE_SP, bold = true).apply {
        text = label
        contentDescription = label
        gravity = Gravity.CENTER
        minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(context.dp(6), context.dp(8), context.dp(6), context.dp(8))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun createText(sizeSp: Float, bold: Boolean): TextView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        includeFontPadding = false
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        setTextColor(palette.textPrimary)
    }

    private fun topMargin(dp: Int): LayoutParams = LayoutParams(
        LayoutParams.MATCH_PARENT,
        LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = context.dp(dp) }

    private companion object {
        const val PREFS_NAME = "mars_readiness_card"
        const val KEY_DISMISSED_MASK = "dismissed_missing_mask"
    }
}