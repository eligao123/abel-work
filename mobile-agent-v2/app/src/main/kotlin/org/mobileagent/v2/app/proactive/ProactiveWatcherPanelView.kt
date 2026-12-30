package org.mobileagent.v2.app.proactive

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Native eye-care panel for proactive watchers. Uses only MarsPalette semantic slots,
 * MarsMatteSurfacePolicy-resolved card surfaces, MarsDrawables, tabular numerals and
 * >= 48dp touch targets. All clickable controls are content-sized (minHeight, not fixed
 * height) so elder-care font scaling never clips a hot zone.
 */
class ProactiveWatcherPanelView(
    context: Context,
    private val palette: MarsPalette,
    private val callbacks: Callbacks,
    private val elderCare: Boolean = false,
) : LinearLayout(context) {

    interface Callbacks {
        fun onQuickCreate(kind: WatcherKind)
        fun onToggleWatcher(watcherId: String, enabled: Boolean)
        fun onDeleteWatcher(watcherId: String)
        fun onCheckNow(watcherId: String)
    }

    private val bannerView: TextView
    private val checkingRow: LinearLayout
    private val watchersBox: LinearLayout
    private val alertsTitle: TextView
    private val alertsBox: LinearLayout

    init {
        orientation = VERTICAL
        setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))

        // Dialog title already carries "主动守望与定时任务"; keep only the concise subtitle here.
        addView(
            styledText("本机只读检查 · 变化时才提醒 · 急停时全部跳过", sp(12f), Role.HINT),
            topMargin(4),
        )

        addView(styledText("一键创建", sp(12f), Role.SECONDARY_TEXT, bold = true), topMargin(12))
        val quickRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val quickKinds = listOf(WatcherKind.DAILY_BRIEF, WatcherKind.REMINDER, WatcherKind.URL_CHANGE)
        quickKinds.forEachIndexed { index, kind ->
            val button = TextView(context).apply {
                text = kind.labelZh
                textSize = sp(13f)
                gravity = Gravity.CENTER
                includeFontPadding = false
                isSingleLine = false
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                setPadding(context.dp(6), context.dp(6), context.dp(6), context.dp(6))
                MarsLegacyPanelStyler.mark(this, Role.PILL_ACTION)
                MarsLegacyPanelStyler.apply(this, palette)
                setOnClickListener { callbacks.onQuickCreate(kind) }
            }
            quickRow.addView(
                button,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index < quickKinds.lastIndex) marginEnd = context.dp(6)
                },
            )
        }
        addView(quickRow, topMargin(6))

        bannerView = styledText("", sp(12f), Role.DANGER_TEXT).apply {
            visibility = View.GONE
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            background = MarsDrawables.roundedRect(
                context,
                palette.badgeContainer(MarsSemantic.DANGER),
                palette.accentDanger,
                MarsShape.ERROR_BANNER_RADIUS_DP,
            )
        }
        addView(bannerView, topMargin(8))

        checkingRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            val progress = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(palette.textSecondary)
            }
            addView(progress, LinearLayout.LayoutParams(context.dp(16), context.dp(16)))
            val label = styledText("正在检查…", sp(12f), Role.SECONDARY_TEXT).apply {
                fontFeatureSettings = MarsType.TABULAR_NUMS
                setPadding(context.dp(8), 0, 0, 0)
            }
            addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        addView(checkingRow, topMargin(6))

        watchersBox = LinearLayout(context).apply { orientation = VERTICAL }
        addView(watchersBox, topMargin(10))

        alertsTitle = styledText("最近提醒", sp(15f), Role.PRIMARY_TEXT, bold = true).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            isAccessibilityHeading = true
        }
        addView(alertsTitle, topMargin(12))

        alertsBox = LinearLayout(context).apply { orientation = VERTICAL }
        addView(alertsBox, topMargin(6))
    }

    /**
     * Renders all five states: normal, empty guidance, checking, error banner, and long-text
     * truncation. [busyWatcherId] marks the watcher whose manual check is currently running.
     */
    fun render(
        watchers: List<ProactiveWatcher>,
        alerts: List<ProactiveAlert>,
        busyWatcherId: String? = null,
        banner: String? = null,
        checking: Boolean = false,
    ) {
        bannerView.text = banner?.trim().orEmpty()
        bannerView.visibility = if (bannerView.text.isNullOrBlank()) View.GONE else View.VISIBLE
        checkingRow.visibility = if (checking || busyWatcherId != null) View.VISIBLE else View.GONE

        watchersBox.removeAllViews()
        if (watchers.isEmpty()) {
            watchersBox.addView(
                emptyCard("还没有守望项。点上方「每日简报」「定时提醒」或「网页变化追踪」一键创建；首次检查只建立基线，不会打扰你。"),
            )
        } else {
            watchers.forEach { watcher ->
                watchersBox.addView(
                    watcherCard(watcher, busyWatcherId),
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = context.dp(10) },
                )
            }
        }

        val recent = alerts.take(MAX_RECENT_ALERTS)
        alertsTitle.text = "最近提醒 · ${recent.size} 条"
        alertsBox.removeAllViews()
        if (recent.isEmpty()) {
            alertsBox.addView(emptyCard("暂无提醒。首次检查会先建立基线，只有检测到变化时才提醒你。"))
        } else {
            recent.forEach { alert ->
                alertsBox.addView(
                    alertCard(alert, ProactiveWatcherCopy.readableSourceLabel(alert, watchers)),
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = context.dp(8) },
                )
            }
        }
    }

    private fun watcherCard(watcher: ProactiveWatcher, busyWatcherId: String?): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(
                context.dp(MarsDimens.CARD_PADDING_H_DP),
                context.dp(MarsDimens.CARD_PADDING_V_DP),
                context.dp(MarsDimens.CARD_PADDING_H_DP),
                context.dp(MarsDimens.CARD_PADDING_V_DP),
            )
        }
        val headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = styledText(watcher.title, sp(15f), Role.PRIMARY_TEXT, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        headerRow.addView(
            titleView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = context.dp(8)
            },
        )
        val kindChip = styledText(watcher.kind.labelZh, sp(MarsType.BADGE_SP), Role.SECONDARY_TEXT).apply {
            maxLines = 1
            includeFontPadding = false
            setPadding(context.dp(8), context.dp(3), context.dp(8), context.dp(3))
            background = MarsDrawables.matteCapsule(
                context,
                palette.badgeContainer(MarsSemantic.NEUTRAL),
                palette.border,
            )
        }
        headerRow.addView(kindChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        card.addView(headerRow)

        if (watcher.target.isNotBlank()) {
            val targetView = styledText(watcher.target, sp(MarsType.CAPTION_SP), Role.HINT).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            card.addView(targetView, topMargin(4))
        }

        val statusView = styledText(ProactiveWatcherCopy.statusLine(watcher, ::formatTimestamp), sp(MarsType.CAPTION_SP), Role.SECONDARY_TEXT).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            includeFontPadding = false
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(statusView, topMargin(6))

        val summaryView = styledText(watcher.lastSummary.ifBlank { "首次检查后显示摘要" }, sp(13f), Role.SECONDARY_TEXT).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(summaryView, topMargin(4))

        val toggle = Switch(context).apply {
            text = if (watcher.enabled) "已启用" else "已停用"
            textSize = sp(14f)
            isChecked = watcher.enabled
            minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumWidth = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
            MarsLegacyPanelStyler.apply(this, palette)
            setOnCheckedChangeListener { _, isChecked -> callbacks.onToggleWatcher(watcher.watcherId, isChecked) }
        }
        card.addView(
            toggle,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8)
            },
        )

        val actionRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val busy = busyWatcherId == watcher.watcherId
        val checkButton = actionButton(
            label = if (busy) "检查中…" else "立即检查",
            role = Role.PILL_ACTION,
            enabled = !busy,
        ) { callbacks.onCheckNow(watcher.watcherId) }
        val deleteButton = actionButton("删除", Role.DANGER_ACTION, enabled = true) {
            callbacks.onDeleteWatcher(watcher.watcherId)
        }
        actionRow.addView(
            checkButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) },
        )
        actionRow.addView(
            deleteButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        card.addView(actionRow, topMargin(8))

        card.background = matteCardBackground()
        return card
    }

    private fun alertCard(alert: ProactiveAlert, sourceLabel: String): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(
                context.dp(MarsDimens.CARD_PADDING_H_DP),
                context.dp(MarsDimens.CARD_PADDING_V_DP),
                context.dp(MarsDimens.CARD_PADDING_H_DP),
                context.dp(MarsDimens.CARD_PADDING_V_DP),
            )
        }
        val titleView = styledText(alert.title, sp(14f), Role.PRIMARY_TEXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(titleView)
        val summaryView = styledText(alert.summary.ifBlank { "（无摘要）" }, sp(13f), Role.SECONDARY_TEXT).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(summaryView, topMargin(4))
        val timeView = styledText(
            "${formatTimestamp(alert.createdAtMs)} · 来源 $sourceLabel",
            sp(MarsType.CAPTION_SP),
            Role.HINT,
        ).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(timeView, topMargin(4))
        card.background = matteCardBackground()
        return card
    }

    private fun emptyCard(message: String): TextView =
        styledText(message, sp(13f), Role.SECONDARY_TEXT).apply {
            setPadding(
                context.dp(MarsDimens.CARD_PADDING_H_DP),
                context.dp(MarsDimens.CARD_PADDING_V_DP),
                context.dp(MarsDimens.CARD_PADDING_H_DP),
                context.dp(MarsDimens.CARD_PADDING_V_DP),
            )
            background = matteCardBackground()
        }

    private fun actionButton(label: String, role: Role, enabled: Boolean, click: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = sp(14f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = false
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumWidth = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPaddingRelative(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
            MarsLegacyPanelStyler.mark(this, role)
            MarsLegacyPanelStyler.apply(this, palette)
            isEnabled = enabled
            if (enabled) setOnClickListener { click() }
        }

    private fun styledText(label: String, sp: Float, role: Role, bold: Boolean = false): TextView =
        TextView(context).apply {
            text = label
            textSize = sp
            includeFontPadding = false
            if (bold) typeface = Typeface.DEFAULT_BOLD
            MarsLegacyPanelStyler.mark(this, role)
            MarsLegacyPanelStyler.apply(this, palette)
        }

    private fun matteCardBackground(): GradientDrawable {
        val spec = MarsMatteSurfacePolicy.resolve(palette)
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = MarsShape.CARD_RADIUS_DP * density
            setColor(spec.surfaceColor)
            setStroke((spec.strokeWidthDp * density).toInt().coerceAtLeast(1), spec.borderColor)
        }
    }

    private fun sp(base: Float): Float = if (elderCare) (base * 1.25f).coerceAtLeast(base + 3f) else base

    private fun formatTimestamp(ms: Long): String {
        if (ms <= 0L) return "—"
        return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
    }

    private fun topMargin(topDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = context.dp(topDp) }

    companion object {
        const val MAX_RECENT_ALERTS = 10
    }
}

/** Pure copy helpers for watcher metadata: single "尚未检查" and human-readable alert sources. */
internal object ProactiveWatcherCopy {
    fun statusLine(watcher: ProactiveWatcher, formatTimestamp: (Long) -> String): String {
        val enabledLabel = if (watcher.enabled) "运行中" else "已停用"
        val statusLabel = when (watcher.lastStatus.uppercase(Locale.ROOT)) {
            "BASELINE" -> "已建立基线"
            "UNCHANGED" -> "无变化"
            "CHANGED" -> "有变化"
            "REMINDER" -> "已提醒"
            "BRIEF" -> "已生成简报"
            "HOST_ALERT" -> "宿主机告警"
            "FAILED" -> "检查失败"
            "BLOCKED" -> "已拦截"
            "SKIPPED_ESTOP" -> "急停跳过"
            "SKIPPED_RUNNING" -> "正在检查"
            else -> "尚未检查"
        }
        val checkedAt = watcher.lastCheckedAtMs?.takeIf { it > 0L }?.let(formatTimestamp).orEmpty()
        val parts = mutableListOf("每 ${watcher.intervalMinutes} 分钟", enabledLabel)
        if (statusLabel != "尚未检查" || checkedAt.isEmpty()) parts += statusLabel
        if (checkedAt.isNotEmpty()) parts += checkedAt
        val failures = if (watcher.consecutiveFailures > 0) " · 连续失败 ${watcher.consecutiveFailures}" else ""
        return parts.joinToString(" · ") + failures
    }

    fun readableSourceLabel(alert: ProactiveAlert, watchers: List<ProactiveWatcher>): String {
        val matched = watchers.firstOrNull { it.watcherId == alert.watcherId }
        if (matched != null) return "${matched.kind.labelZh} · ${matched.title}"
        val id = alert.watcherId.lowercase(Locale.ROOT)
        return when {
            "url" in id || "web" in id -> "网页变化追踪"
            "host" in id -> "宿主机守望"
            "brief" in id -> "每日简报"
            "remind" in id || "rem" in id -> "定时提醒"
            else -> "守望提醒"
        }
    }
}