package org.mobileagent.v2.app.remote.tunnel

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsPalette

/** Non-developer copy and accessibility descriptions for the home host-job capsule. */
internal object AbelHostJobCapsuleCopy {
    const val DISMISS_ACTION = "忽略"
    const val DISMISS_DESCRIPTION = "忽略电脑任务提醒"
    const val PENDING_DESCRIPTION = "有待确认的电脑任务，点此检查"
    const val RUNNING_DESCRIPTION = "电脑任务运行中，点此查看"
    const val TERMINAL_DESCRIPTION = "电脑任务已结束，点此查看"
    const val FALLBACK_PENDING_TEXT = "有待确认的电脑任务 · 点此检查"
    const val FALLBACK_RUNNING_TEXT = "电脑运行中"
    const val FALLBACK_TERMINAL_DONE_TEXT = "电脑任务已完成 · 查看"
    const val FALLBACK_TERMINAL_FAILED_TEXT = "电脑任务未完成 · 查看"
}

/**
 * Solid matte capsule shown just under the top bar. The outer touch container is at least 48dp tall
 * while the visible pill stays 44dp tall; hidden state is GONE with zero layout height.
 */
internal class AbelHostJobCapsuleView(
    context: Context,
    palette: MarsPalette,
    private val onPrimaryClick: (AbelHostJobCapsuleState) -> Unit = {},
    private val onDismissClick: () -> Unit = {},
) : FrameLayout(context) {
    private var palette: MarsPalette = palette
    private var state: AbelHostJobCapsuleState = AbelHostJobCapsuleState()
    private val pill: LinearLayout
    private val label: TextView
    private val dismissButton: TextView

    private fun dp(value: Int): Int = context.dp(value)

    init {
        minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPaddingRelative(dp(16), 0, dp(4), 0)
        }
        addView(
            pill,
            LayoutParams(
                LayoutParams.MATCH_PARENT,
                dp(MarsDimens.MIN_TOUCH_TARGET_DP),
                Gravity.CENTER_VERTICAL,
            ),
        )
        label = TextView(context).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(0, 0, dp(8), 0)
        }
        pill.addView(
            label,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f),
        )
        dismissButton = TextView(context).apply {
            text = AbelHostJobCapsuleCopy.DISMISS_ACTION
            textSize = 13f
            gravity = Gravity.CENTER
            maxLines = 1
            minimumWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPaddingRelative(dp(12), 0, dp(12), 0)
            contentDescription = AbelHostJobCapsuleCopy.DISMISS_DESCRIPTION
            visibility = View.GONE
        }
        pill.addView(
            dismissButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        setOnClickListener {
            val current = state
            if (current.mode != HostJobCapsuleMode.HIDDEN) onPrimaryClick(current)
        }
        dismissButton.setOnClickListener {
            if (state.mode == HostJobCapsuleMode.RECENT_TERMINAL && state.canDismiss) onDismissClick()
        }
        applyPalette(palette)
        render(AbelHostJobCapsuleState())
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        pill.background = MarsLegacyPanelStyler.rounded(
            context,
            next.surfaceElevated,
            next.borderSubtle,
            24,
            0.85f,
        )
        label.setTextColor(next.textPrimary)
        dismissButton.setTextColor(next.textPrimary)
        dismissButton.background = MarsLegacyPanelStyler.ripple(
            next,
            MarsLegacyPanelStyler.rounded(context, next.surfaceContainer, next.borderSubtle, 24, 0.85f),
        )
    }

    fun render(next: AbelHostJobCapsuleState) {
        state = next
        if (next.mode == HostJobCapsuleMode.HIDDEN) {
            visibility = View.GONE
            label.text = ""
            contentDescription = null
            dismissButton.visibility = View.GONE
            isClickable = false
            isFocusable = false
            return
        }
        visibility = View.VISIBLE
        isClickable = true
        isFocusable = true
        label.text = next.text.ifBlank { fallbackText(next.mode) }
        contentDescription = when (next.mode) {
            HostJobCapsuleMode.PENDING_START -> AbelHostJobCapsuleCopy.PENDING_DESCRIPTION
            HostJobCapsuleMode.RUNNING -> AbelHostJobCapsuleCopy.RUNNING_DESCRIPTION
            HostJobCapsuleMode.RECENT_TERMINAL -> AbelHostJobCapsuleCopy.TERMINAL_DESCRIPTION
            HostJobCapsuleMode.HIDDEN -> null
        }
        val showDismiss = next.mode == HostJobCapsuleMode.RECENT_TERMINAL && next.canDismiss
        dismissButton.visibility = if (showDismiss) View.VISIBLE else View.GONE
        dismissButton.isEnabled = showDismiss
    }

    fun release() {
        setOnClickListener(null)
        dismissButton.setOnClickListener(null)
    }

    private fun fallbackText(mode: HostJobCapsuleMode): String = when (mode) {
        HostJobCapsuleMode.PENDING_START -> AbelHostJobCapsuleCopy.FALLBACK_PENDING_TEXT
        HostJobCapsuleMode.RUNNING -> AbelHostJobCapsuleCopy.FALLBACK_RUNNING_TEXT
        HostJobCapsuleMode.RECENT_TERMINAL -> AbelHostJobCapsuleCopy.FALLBACK_TERMINAL_DONE_TEXT
        HostJobCapsuleMode.HIDDEN -> ""
    }
}
