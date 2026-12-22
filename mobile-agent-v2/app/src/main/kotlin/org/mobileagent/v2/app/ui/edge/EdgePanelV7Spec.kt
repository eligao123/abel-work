package org.mobileagent.v2.app.ui.edge

import org.mobileagent.v2.app.screen.ScreenAnalysisPreset
import org.mobileagent.v2.app.screen.ScreenCaptureMode
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsPalette

/** Visible entry inventory for the v7 minimal sidebar. */
enum class EdgePanelEntryId {
    EMERGENCY_STOP,
    TASK_INPUT,
    ANALYZE_PAGE,
    MULTI_SCREEN,
    TASK_STATUS_END,
    TOGGLE_VOICE,
    DISPATCH_TASK,
    OPEN_MARS,
}

data class EdgePanelEntry(val id: EdgePanelEntryId, val labelZh: String)

object EdgePanelEntrySpec {
    val visibleEntries: List<EdgePanelEntry> = listOf(
        EdgePanelEntry(EdgePanelEntryId.EMERGENCY_STOP, "物理急停"),
        EdgePanelEntry(EdgePanelEntryId.TASK_INPUT, EdgeTaskInputLayoutSpec.HINT_ZH),
        EdgePanelEntry(EdgePanelEntryId.ANALYZE_PAGE, "分析当前页"),
        EdgePanelEntry(EdgePanelEntryId.MULTI_SCREEN, "拼多屏（最多 4 屏）"),
        EdgePanelEntry(EdgePanelEntryId.TASK_STATUS_END, "结束当前任务"),
        EdgePanelEntry(EdgePanelEntryId.TOGGLE_VOICE, "切换实时通话"),
        EdgePanelEntry(EdgePanelEntryId.DISPATCH_TASK, "发任务"),
        EdgePanelEntry(EdgePanelEntryId.OPEN_MARS, "回到 Abel 对话"),
    )

    /** Manual mode switches retired from the sidebar; kept only as backend capabilities. */
    val hiddenManualControlLabels: Set<String> = setOf("通用分析", "法语精讲", "智能双轨")

    val defaultAnalysisPreset: ScreenAnalysisPreset = ScreenAnalysisPreset.GENERAL
    val defaultCaptureMode: ScreenCaptureMode = ScreenCaptureMode.AUTO

    fun isVisibleLabel(labelZh: String): Boolean = visibleEntries.any { it.labelZh == labelZh }

    fun isManualModeControlVisible(labelZh: String): Boolean = labelZh !in hiddenManualControlLabels
}

/** Pure layout contract for the two-row sidebar task input. */
object EdgeTaskInputLayoutSpec {
    const val HINT_ZH = "输入任务..."
    const val MIN_LINES = 2
    const val MAX_LINES = 4
    const val FULL_WIDTH_INPUT = true
    const val VERTICAL_SCROLL = true
    const val TWO_ROW_LAYOUT = true
    const val ACTION_ROW_RIGHT_ALIGNED = true
    const val ACTION_GAP_DP = 8
    const val CANCEL_LABEL = "收起"
    const val SEND_LABEL = "发送"
    const val IME_ACTION = "IME_ACTION_SEND"
    const val ROOT_SCROLLABLE = true
    const val SEND_INVERSE_FILL = true
    val actionRowLabels: List<String> = listOf(CANCEL_LABEL, SEND_LABEL)
}

/** Monochrome v7 sidebar/overlay palette mapped from MarsThemeTokens. */
data class EdgePanelChromePalette(
    val isDark: Boolean,
    val surface: Int,
    val control: Int,
    val border: Int,
    val primaryText: Int,
    val primaryFill: Int,
    val inverseText: Int,
    val secondaryText: Int,
    val hintText: Int,
) {
    val allColors: List<Int>
        get() = listOf(surface, control, border, primaryText, primaryFill, inverseText, secondaryText, hintText)
}

object EdgePanelChromePolicy {
    fun resolve(palette: MarsPalette): EdgePanelChromePalette = EdgePanelChromePalette(
        isDark = palette.isDark,
        surface = MarsColorMath.withAlpha(palette.bgSurface, 255),
        control = MarsColorMath.withAlpha(palette.bgSurfaceAlt, 255),
        border = palette.borderSubtle,
        primaryText = palette.textPrimary,
        primaryFill = palette.accentPrimary,
        inverseText = palette.onFill,
        secondaryText = palette.textSecondary,
        hintText = palette.textHint,
    )

    fun alpha(color: Int): Int = MarsColorMath.alpha(color)

    fun chroma(color: Int): Int {
        val r = MarsColorMath.red(color)
        val g = MarsColorMath.green(color)
        val b = MarsColorMath.blue(color)
        return maxOf(r, g, b) - minOf(r, g, b)
    }

    fun isPureBlackOrWhite(color: Int): Boolean {
        val rgb = color and 0xFFFFFF
        return rgb == 0 || rgb == 0xFFFFFF
    }

    fun isMonochromeOpaque(color: Int, requireOpaque: Boolean = false): Boolean {
        if (requireOpaque && alpha(color) != 255) return false
        return !isPureBlackOrWhite(color) && chroma(color) <= 8
    }
}

/** Pure WindowManager focus-flag transition used while the task input raises or hides the IME. */
object EdgePanelFocusPolicy {
    fun applyFocusable(
        baseFlags: Int,
        focusable: Boolean,
        notFocusableFlag: Int,
        notTouchModalFlag: Int,
    ): Int = if (focusable) {
        (baseFlags and notFocusableFlag.inv()) or notTouchModalFlag
    } else {
        (baseFlags or notFocusableFlag) and notTouchModalFlag.inv()
    }
}