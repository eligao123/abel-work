package org.mobileagent.v2.app

import android.content.res.Configuration
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsEstopTokens
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.app.ui.widget.marsIcon

internal enum class ElderQuickAction(val label: String, val question: String? = null, val prefix: String = "") {
    RIDE("打车", "您想打车去哪儿？", "帮我打车去"),
    SHOP("买菜买药", "您想买什么菜或药？", "帮我在购物或买药应用里找"),
    REVIEW("看这页靠不靠谱"),
    FAMILY("找家人", "家人的微信备注叫什么？", "帮我在微信里找到");

    fun select(onScreenReview: () -> Unit, onQuickAction: (ElderQuickAction) -> Unit) {
        if (this == REVIEW) onScreenReview() else onQuickAction(this)
    }
}

internal object ElderCareLayoutPolicy {
    const val MIN_TOUCH_DP = 52
    const val MIN_BUTTON_HEIGHT_DP = 56
    const val MAX_BUTTON_LINES = 2
    const val STACK_ACTION_ROW_WIDTH_DP = 320f
    const val WARM_PAPER_CANVAS = 0xFFFAF6F0.toInt()
    const val ESTOP_STOP_HINT = "停止后需请家人解除，别担心"

    fun shouldStackQuickActionRow(availableWidthDp: Float, fontScale: Float): Boolean =
        availableWidthDp < STACK_ACTION_ROW_WIDTH_DP && fontScale >= 1.5f

    fun resolveButtonMinHeightDp(elderCare: Boolean, fontScale: Float): Int =
        if (!elderCare) MIN_TOUCH_DP else if (fontScale >= 1.5f) 64 else MIN_BUTTON_HEIGHT_DP
}

/** Bounded ASR retry contract: stop after 2 consecutive unavailable errors and surface plain copy. */
internal object ElderVoiceRetryPolicy {
    const val MAX_CONSECUTIVE_UNAVAILABLE = 2
    const val BASE_RETRY_DELAY_MS = 3_500L
    const val MAX_RETRY_DELAY_MS = 14_000L
    const val UNAVAILABLE_COPY = "语音暂不可用 · 点此重试或文字对话"
    private val unavailableMarkers = listOf(
        "ASR_SERVICE_UNAVAILABLE", "ASR_ERR_5", "ASR_ERR_3", "ASR_ERR_8",
        "语音暂不可用", "暂时无法连接", "语音引擎不可用",
    )

    fun isUnavailableError(error: String?): Boolean {
        val text = error.orEmpty()
        return unavailableMarkers.any { text.contains(it, ignoreCase = true) }
    }

    fun shouldRetry(consecutiveUnavailable: Int, error: String?): Boolean =
        consecutiveUnavailable < MAX_CONSECUTIVE_UNAVAILABLE

    /** Exponential backoff (3.5s -> 7s -> 14s cap) so a dead service is not hammered. */
    fun retryDelayMs(attempt: Int): Long {
        val shift = attempt.coerceIn(0, 2)
        return minOf(MAX_RETRY_DELAY_MS, BASE_RETRY_DELAY_MS shl shift)
    }

    fun micLabel(active: Boolean, notice: String): String = when {
        active -> "正在听，点此停止"
        isUnavailableError(notice) -> UNAVAILABLE_COPY
        else -> "点我说话"
    }
}

internal class ElderCareHomeView(
    private val activity: MainActivity,
    onMic: () -> Unit,
    onQuickAction: (ElderQuickAction) -> Unit,
    onScreenReview: () -> Unit,
    onChildSettings: () -> Unit,
    onToggleChat: () -> Unit,
    onStop: () -> Unit,
    onResetStop: () -> Unit,
) {
    private enum class ButtonRole { PRIMARY, SURFACE, STOP }

    private var palette: MarsPalette = MarsThemeTokens.ELDER_CARE_PAPER
    private val mic = button("点我说话", 25f, ButtonRole.PRIMARY, onMic).apply {
        minimumHeight = activity.dp(144)
        minWidth = activity.dp(188)
    }
    private val caption = text("", 19f, secondary = true).apply {
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    val home = ScrollView(activity).apply {
        isFillViewport = true
        addView(column().apply {
            gravity = Gravity.CENTER
            setPadding(activity.dp(12), activity.dp(8), activity.dp(12), activity.dp(8))
            addView(mic, LinearLayout.LayoutParams(-2, -2))
            addView(caption, spaced(6))
            ElderQuickAction.entries.chunked(2).forEach { actions ->
                addView(QuickActionRow().apply {
                    actions.forEach { action ->
                        addView(button(action.label, 23f) {
                            action.select(onScreenReview, onQuickAction)
                        }.apply {
                            minimumHeight = activity.dp(88)
                        }, actionLayout(stacked = false, index = childCount))
                    }
                }, spaced(8))
            }
        }, FrameLayout.LayoutParams(-1, -2))
    }
    private val chat = button("文字对话", 19f, onClick = onToggleChat)
    val header = row().apply {
        setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(8))
        addView(chat, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = activity.dp(8) })
        addView(button("子女配置", 19f, onClick = onChildSettings), LinearLayout.LayoutParams(0, -2, 1f))
    }
    private val stop = button("紧急停止", 25f, ButtonRole.STOP, onStop)
    private val stopHint = text(ElderCareLayoutPolicy.ESTOP_STOP_HINT, 19f, secondary = true).apply {
        gravity = Gravity.CENTER
        visibility = View.GONE
    }
    private val reset = button("解除急停", 19f, onClick = onResetStop).apply { visibility = View.GONE }
    val footer = column().apply {
        setPadding(activity.dp(10), activity.dp(2), activity.dp(10), activity.dp(8))
        addView(reset, spaced(4))
        addView(stop, spaced(4))
        addView(stopHint, spaced(4))
    }
    val confirmation = column().apply { visibility = View.GONE }
    val quickPrompt = column().apply { visibility = View.GONE }
    val handoff = column().apply { visibility = View.GONE }
    private var handoffSnapshot: Mode1UserPause.Snapshot? = null

    init {
        applyPalette(palette)
    }

    fun applyPalette(next: MarsPalette) {
        // Elder Care always lands on warm paper in light mode; dark mode keeps the night palette.
        val resolved = if (next.isDark) next else MarsThemeTokens.ELDER_CARE_PAPER
        palette = resolved
        for (view in listOf(home, header, footer)) view.setBackgroundColor(resolved.bgCanvas)
        for (view in listOf(confirmation, quickPrompt, handoff)) view.setBackgroundColor(resolved.bgSurface)
        for (view in listOf(home, header, footer, confirmation, quickPrompt, handoff)) styleContents(view)
        mic.setCompoundDrawablesRelative(null, activity.marsIcon(R.drawable.ic_mars_mic, resolved.onFill, 54), null, null)
    }

    fun showingConversation(showing: Boolean) {
        chat.text = if (showing) "返回关怀主页" else "文字对话"
        home.visibility = if (showing) View.GONE else View.VISIBLE
    }

    fun renderVoice(active: Boolean, notice: String) {
        mic.text = ElderVoiceRetryPolicy.micLabel(active, notice)
        showCaption(notice)
    }

    fun showCaption(message: String) {
        caption.text = message
        caption.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
    }

    fun renderEmergency(stopped: Boolean) {
        stop.text = if (stopped) "已紧急停止" else "紧急停止"
        reset.visibility = if (stopped) View.VISIBLE else View.GONE
        stopHint.visibility = if (stopped) View.VISIBLE else View.GONE
    }

    fun renderConfirmation(request: ElderCareConfirmation?, voiceStatus: String? = null) {
        confirmation.removeAllViews()
        confirmation.visibility = if (request == null) View.GONE else View.VISIBLE
        if (request == null) return
        confirmation.addView(object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cap = activity.dp(144)
                val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap
                    else minOf(MeasureSpec.getSize(heightMeasureSpec), cap)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }.apply {
            addView(text("请确认刚才的话\n" + request.text, 23f).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, FrameLayout.LayoutParams(-1, -2))
        }, spaced())
        if (!voiceStatus.isNullOrBlank()) {
            confirmation.addView(text(voiceStatus, 19f, secondary = true).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, spaced(2))
        }
        confirmation.addView(row().apply {
            addView(button("对", 25f, ButtonRole.PRIMARY) { request.respond(true) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(button("不对", 25f) { request.respond(false) }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = activity.dp(8)
            })
        }, spaced(4))
    }

    fun renderQuickActionPrompt(
        title: String?,
        question: String?,
        status: String?,
        onSwitchToText: () -> Unit,
        onCancel: () -> Unit,
    ) {
        quickPrompt.removeAllViews()
        val visible = !question.isNullOrBlank()
        quickPrompt.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        val header = if (title.isNullOrBlank()) question.orEmpty() else "$title：$question"
        quickPrompt.addView(text(header, 23f).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, spaced())
        if (!status.isNullOrBlank()) {
            quickPrompt.addView(text(status, 19f, secondary = true).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, spaced(2))
        }
        quickPrompt.addView(row().apply {
            addView(button("改用打字", 21f, ButtonRole.PRIMARY, onSwitchToText), LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginEnd = activity.dp(8)
            })
            addView(button("取消", 21f, onClick = onCancel), LinearLayout.LayoutParams(0, -2, 1f))
        }, spaced(4))
    }

    fun renderHandoff(pause: Mode1UserPause?) {
        val snapshot = pause?.snapshot?.takeIf {
            it.state == Mode1UserPause.State.PAUSED_BY_USER && it.handoffType != null
        }
        if (snapshot == handoffSnapshot) return
        handoffSnapshot = snapshot
        handoff.removeAllViews()
        handoff.visibility = if (snapshot == null) View.GONE else View.VISIBLE
        val type = snapshot?.handoffType ?: return
        handoff.addView(text(ElderCareHandoffCopy.instruction(type), 25f).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }, spaced())
        handoff.addView(button("复制卡点发给家人", 21f) {
            ElderCareHandoffCopy.copyToClipboard(activity, type)
        }, spaced(4))
        handoff.addView(button("我已完成，继续", 21f, ButtonRole.PRIMARY) {
            if (pause.snapshot.epoch == snapshot.epoch) {
                activity.moveTaskToBack(true)
                pause.requestResume(snapshot.epoch)
            }
        }, spaced(4))
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    private fun spaced(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(top) }

    private inner class QuickActionRow : LinearLayout(activity) {
        fun actionLayout(stacked: Boolean, index: Int): LayoutParams =
            if (stacked) {
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) topMargin = activity.dp(8)
                }
            } else {
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = activity.dp(8)
                }
            }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val availableWidthDp = MeasureSpec.getSize(widthMeasureSpec) / resources.displayMetrics.density
            val stacked = ElderCareLayoutPolicy.shouldStackQuickActionRow(availableWidthDp, resources.configuration.fontScale)
            val nextOrientation = if (stacked) VERTICAL else HORIZONTAL
            if (orientation != nextOrientation) {
                orientation = nextOrientation
                for (index in 0 until childCount) getChildAt(index).layoutParams = actionLayout(stacked, index)
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    private fun text(label: String, size: Float, secondary: Boolean = false) = TextView(activity).apply {
        text = label
        textSize = size
        tag = secondary
        setTextColor(if (secondary) palette.textSecondary else palette.textPrimary)
        setPadding(activity.dp(10), activity.dp(6), activity.dp(10), activity.dp(6))
    }

    private fun button(label: String, size: Float, role: ButtonRole = ButtonRole.SURFACE, onClick: () -> Unit) =
        object : Button(activity) {
            override fun onConfigurationChanged(newConfig: Configuration) {
                super.onConfigurationChanged(newConfig)
                minHeight = activity.dp(ElderCareLayoutPolicy.resolveButtonMinHeightDp(true, newConfig.fontScale))
            }
        }.apply {
            text = label
            isAllCaps = false
            textSize = size
            isSingleLine = false
            maxLines = ElderCareLayoutPolicy.MAX_BUTTON_LINES
            minHeight = activity.dp(ElderCareLayoutPolicy.resolveButtonMinHeightDp(true, activity.resources.configuration.fontScale))
            typeface = Typeface.DEFAULT_BOLD
            tag = role
            styleButton(this, role)
            setOnClickListener { onClick() }
        }

    private fun styleContents(view: View) {
        when (view) {
            is Button -> styleButton(view, view.tag as ButtonRole)
            is TextView -> view.setTextColor(if (view.tag == true) palette.textSecondary else palette.textPrimary)
            is ViewGroup -> for (index in 0 until view.childCount) styleContents(view.getChildAt(index))
        }
    }

    private fun styleButton(button: Button, role: ButtonRole) {
        val fill = when (role) {
            ButtonRole.PRIMARY -> palette.accentPrimary
            ButtonRole.SURFACE -> palette.bgSurface
            ButtonRole.STOP -> MarsEstopTokens.fill(palette)
        }
        val stroke = when (role) {
            ButtonRole.STOP -> MarsEstopTokens.fill(palette)
            else -> palette.border
        }
        button.backgroundTintList = null
        button.background = MarsLegacyPanelStyler.ripple(palette, MarsDrawables.roundedRect(activity, fill, stroke, 18))
        button.setTextColor(
            when (role) {
                ButtonRole.SURFACE -> palette.textPrimary
                ButtonRole.STOP -> MarsEstopTokens.onFill(palette)
                ButtonRole.PRIMARY -> palette.onFill
            },
        )
        button.setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(8))
    }
}
