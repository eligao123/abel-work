package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.chat.SideActionDecision
import org.mobileagent.v2.app.chat.SideConversationUiState
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import java.util.Locale

/**
 * 极致简约半屏哑光底部面板：「顺便问」只读旁路对话。
 *
 * 视觉纪律：
 * - 哑光表面来自 [MarsMatteSurfacePolicy.resolve]，零纯黑/纯白字面量，无内嵌浏览器，无氛围渐变；
 * - 容器嵌套 <= 2 层（面板底 + 内联消息/二选一卡），所有按钮/输入热区 >= 48dp；
 * - 额度数字使用 [MarsType.TABULAR_NUMS]，普通模式只显示白话「已用额度」，仅开发者模式显示英文额度计数标签；
 * - 底部固定操作栏仅保留「带回主线」与「关闭」两个按钮。
 */
class SideConversationSheetView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var lastState: SideConversationUiState = SideConversationUiState()
    private var developerMode: Boolean = false

    var onSend: ((String) -> Unit)? = null
    var onChooseAction: ((SideActionDecision) -> Unit)? = null
    var onBringBackToMain: (() -> Unit)? = null
    var onClose: (() -> Unit)? = null

    private val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = false
        max = 100
        minimumHeight = dp(3)
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(3))
    }
    private val statusView = TextView(context)
    private val quotaView = TextView(context)
    private val messageScroll = ScrollView(context)
    private val messageList = LinearLayout(context)
    private val inputView = EditText(context)
    private val sendButton = TextView(context)
    private val bottomBar = LinearLayout(context)
    private val bringBackButton = TextView(context)
    private val closeButton = TextView(context)

    init {
        orientation = VERTICAL
        setPadding(
            dp(MarsDimens.SCREEN_GUTTER_DP),
            dp(MarsDimens.CARD_PADDING_V_DP),
            dp(MarsDimens.SCREEN_GUTTER_DP),
            dp(MarsDimens.CARD_PADDING_V_DP),
        )

        addView(progressBar)

        val statusRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        statusView.apply {
            textSize = MarsType.CAPTION_SP
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setSingleLine(true)
        }
        quotaView.apply {
            textSize = MarsType.CAPTION_SP
            maxLines = 1
            gravity = Gravity.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setSingleLine(true)
            setPadding(dp(8), 0, 0, 0)
        }
        statusRow.addView(statusView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        statusRow.addView(quotaView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(statusRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        messageScroll.isFillViewport = false
        messageList.orientation = VERTICAL
        messageList.setPadding(0, dp(4), 0, dp(8))
        messageScroll.addView(messageList, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(messageScroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        val inputRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        inputView.apply {
            hint = HINT_INPUT
            textSize = MarsType.BODY_SP
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minLines = 1
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitTypedQuestion()
                    true
                } else {
                    false
                }
            }
        }
        sendButton.apply {
            text = LABEL_SEND
            textSize = MarsType.BODY_SP
            gravity = Gravity.CENTER
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener { submitTypedQuestion() }
        }
        inputRow.addView(inputView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(sendButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
        })
        addView(inputRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })

        bottomBar.orientation = HORIZONTAL
        bottomBar.gravity = Gravity.CENTER_VERTICAL
        bringBackButton.apply {
            text = LABEL_BRING_BACK
            textSize = MarsType.BODY_SP
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { onBringBackToMain?.invoke() }
        }
        closeButton.apply {
            text = LABEL_CLOSE
            textSize = MarsType.BODY_SP
            gravity = Gravity.CENTER
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { onClose?.invoke() }
        }
        bottomBar.addView(bringBackButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        bottomBar.addView(closeButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        addView(bottomBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        render(lastState, palette, developerMode)
    }

    fun applyPalette(next: MarsPalette, developer: Boolean = developerMode) {
        render(lastState, next, developer)
    }

    fun render(
        state: SideConversationUiState,
        nextPalette: MarsPalette = palette,
        developer: Boolean = developerMode,
    ) {
        lastState = state
        palette = nextPalette
        developerMode = developer

        val reducedMotion = Settings.Global.getFloat(
            context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f,
        ) == 0f
        val matte = MarsMatteSurfacePolicy.resolve(
            palette = palette,
            reducedMotion = reducedMotion,
            elderCare = false,
            elevated = true,
        )
        background = MarsDrawables.roundedRect(
            context = context,
            fill = matte.surfaceColor,
            stroke = matte.borderColor,
            radiusDp = MarsShape.CARD_RADIUS_DP,
        )
        progressBar.progressTintList = ColorStateList.valueOf(palette.accentPrimary)
        progressBar.progressBackgroundTintList = ColorStateList.valueOf(palette.bgSurfaceAlt)
        progressBar.progress = if (state.answering) 60 else 100

        statusView.text = sideConversationStatusLine(state.mainTaskLabel)
        statusView.setTextColor(palette.textSecondary)
        quotaView.text = sideQuotaLabel(state.totalTokens, developer)
        quotaView.setTextColor(palette.textHint)
        quotaView.fontFeatureSettings = MarsType.TABULAR_NUMS

        inputView.setTextColor(palette.textPrimary)
        inputView.setHintTextColor(palette.textHint)
        inputView.background = MarsDrawables.roundedRect(
            context, palette.surfaceInput, palette.borderSubtle, MarsShape.CARD_RADIUS_DP,
        )
        sendButton.setTextColor(palette.inkPrimary)
        sendButton.background = MarsDrawables.matteCapsule(context, palette.bgSurfaceAlt, palette.borderSubtle)

        bringBackButton.setTextColor(palette.onFill)
        bringBackButton.background = MarsDrawables.roundedRect(
            context, palette.accentPrimary, null, MarsShape.CARD_RADIUS_DP,
        )
        closeButton.setTextColor(palette.textSecondary)
        closeButton.background = MarsDrawables.roundedRect(
            context, palette.bgSurfaceAlt, palette.borderSubtle, MarsShape.CARD_RADIUS_DP,
        )
        val canBringBack = !state.broughtBack && state.messages.any { it.role == ChatRole.ASSISTANT }
        bringBackButton.isEnabled = canBringBack
        bringBackButton.alpha = if (canBringBack) 1f else 0.55f

        renderMessages(state)
    }

    private fun renderMessages(state: SideConversationUiState) {
        messageList.removeAllViews()
        if (state.messages.isEmpty() && state.pendingActionPrompt == null) {
            messageList.addView(TextView(context).apply {
                text = EMPTY_TIP
                textSize = MarsType.BODY_SP
                setTextColor(palette.textHint)
                setPadding(0, dp(12), 0, dp(12))
            })
            return
        }
        for (message in state.messages) {
            val isUser = message.role == ChatRole.USER
            messageList.addView(TextView(context).apply {
                text = message.content
                textSize = MarsType.BODY_SP
                setTextColor(palette.textPrimary)
                setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = MarsDrawables.roundedRect(
                    context,
                    if (isUser) palette.bgUserBubble else palette.bgSurfaceAlt,
                    palette.borderSubtle,
                    MarsShape.BUBBLE_RADIUS_DP,
                )
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }
        state.pendingActionPrompt?.let { pending ->
            messageList.addView(buildPendingActionCard(pending))
        }
        if (state.answering) {
            messageList.addView(TextView(context).apply {
                text = ANSWERING_TIP
                textSize = MarsType.CAPTION_SP
                setTextColor(palette.textSecondary)
                setPadding(0, dp(4), 0, dp(4))
            })
        }
        state.errorMessage?.takeIf(String::isNotBlank)?.let { error ->
            messageList.addView(TextView(context).apply {
                text = error
                textSize = MarsType.BODY_SP
                setTextColor(palette.inkDanger)
                setPadding(0, dp(2), 0, dp(6))
            })
        }
        if (state.broughtBack) {
            messageList.addView(TextView(context).apply {
                text = BROUGHT_BACK_TIP
                textSize = MarsType.CAPTION_SP
                setTextColor(palette.inkSuccess)
                setPadding(0, dp(2), 0, dp(4))
            })
        }
    }

    private fun buildPendingActionCard(pendingText: String): LinearLayout = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = MarsDrawables.roundedRect(
            context, palette.bgSurfaceAlt, palette.borderSubtle, MarsShape.CARD_RADIUS_DP,
        )
        addView(TextView(context).apply {
            text = pendingText
            textSize = MarsType.BODY_SP
            setTextColor(palette.textPrimary)
            setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val queueButton = pendingButton(LABEL_QUEUE_AFTER_MAIN, palette.inkPrimary)
        queueButton.setOnClickListener { onChooseAction?.invoke(SideActionDecision.QUEUE_AFTER_MAIN) }
        val pauseButton = pendingButton(LABEL_PAUSE_MAIN_AND_RUN, palette.inkSecondary)
        pauseButton.setOnClickListener { onChooseAction?.invoke(SideActionDecision.PAUSE_MAIN_AND_RUN) }
        actions.addView(queueButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(pauseButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        addView(actions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
    }

    private fun pendingButton(label: String, textColor: Int): TextView = TextView(context).apply {
        text = label
        textSize = MarsType.CAPTION_SP
        gravity = Gravity.CENTER
        minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(dp(8), 0, dp(8), 0)
        setTextColor(textColor)
        background = MarsDrawables.matteCapsule(context, palette.bgSurface, palette.borderSubtle)
    }

    private fun submitTypedQuestion() {
        val text = inputView.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        inputView.setText("")
        onSend?.invoke(text)
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    companion object {
        const val HINT_INPUT = "顺便问一句，不会打断主线…"
        const val EMPTY_TIP = "顺便问一句，不会打断主线。"
        const val ANSWERING_TIP = "正在帮你看…"
        const val BROUGHT_BACK_TIP = "已带回主线，下一轮就会看到。"
        const val LABEL_SEND = "发送"
        const val LABEL_BRING_BACK = "带回主线"
        const val LABEL_CLOSE = "关闭"
        const val LABEL_QUEUE_AFTER_MAIN = "排到主线后面"
        const val LABEL_PAUSE_MAIN_AND_RUN = "暂停主线再做"
        const val STATUS_PREFIX = "主线仍在运行"
        const val QUOTA_PREFIX = "已用额度"
        const val DEVELOPER_QUOTA_LABEL = "tokens"
    }
}

internal fun sideConversationStatusLine(mainTaskLabel: String): String {
    val label = mainTaskLabel.trim()
    return if (label.isEmpty()) SideConversationSheetView.STATUS_PREFIX
    else "${SideConversationSheetView.STATUS_PREFIX} · $label"
}

internal fun sideQuotaNumber(total: Long): String =
    String.format(Locale.ROOT, "%,d", total.coerceAtLeast(0L))

internal fun sideQuotaLabel(total: Long, developerMode: Boolean): String =
    if (developerMode) "${SideConversationSheetView.DEVELOPER_QUOTA_LABEL} · ${sideQuotaNumber(total)}"
    else "${SideConversationSheetView.QUOTA_PREFIX} · ${sideQuotaNumber(total)}"