package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.capability.HorizonTool

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import org.mobileagent.v2.app.terminal.RemoteWorkstationQuickOps
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.PopupWindow
import android.widget.TextView
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.R
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.ChatAttachmentPreview
import org.mobileagent.v2.app.ui.composer.ComposerDraftLayoutPolicy
import org.mobileagent.v2.app.ui.composer.ComposerEffect
import org.mobileagent.v2.app.ui.composer.ComposerErrorColors
import org.mobileagent.v2.app.ui.composer.ComposerEvent
import org.mobileagent.v2.app.ui.composer.ComposerLayout
import org.mobileagent.v2.app.ui.composer.ComposerMiniBadge
import org.mobileagent.v2.app.ui.composer.ComposerMiniBadgeKind
import org.mobileagent.v2.app.ui.composer.ComposerMiniBadgePolicy
import org.mobileagent.v2.app.ui.composer.ComposerMode
import org.mobileagent.v2.app.ui.composer.ComposerMorphMachine
import org.mobileagent.v2.app.ui.composer.ComposerState
import org.mobileagent.v2.app.ui.composer.SlashTriggerDetector
import org.mobileagent.v2.app.ui.input.SlashPrefixParser
import org.mobileagent.v2.app.ui.composer.TrailingAction
import org.mobileagent.v2.app.ui.composer.TypingControl
import org.mobileagent.v2.app.ui.composer.TypingStopAction
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsEstopTokens
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType

/**
 * Gemini Live–style 56dp bottom thumb dock (Section 3.3).
 *
 * Smoothly morphs in place between:
 * - [ComposerMode.TYPING]: add button, edit field and microphone/send icon
 * - [ComposerMode.VOICE_CONNECTING] / [ComposerMode.VOICE_LIVE]: `[静音] (( waveform + live caption )) [键盘] [挂断]`
 * - [ComposerMode.VOICE_LIVE_KEYPAD]: keeps the realtime voice session alive while exposing an inline text input row
 *   so the user can submit steering notes or clarification text without dropping the call.
 */
class MarsDualModeComposerView(context: Context, elderCare: Boolean = false) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val sizing = ComposerLayout(elderCare)
    private val touchTarget = dp(maxOf(sizing.touchDp, MarsDimens.MIN_TOUCH_TARGET_DP))
    private val pillContainer = LinearLayout(context)
    private val remoteRow = LinearLayout(context)
    private val remoteStrip = HorizontalScrollView(context).apply {
        visibility = View.GONE
        isHorizontalScrollBarEnabled = false
        addView(remoteRow)
    }
    private val miniBadgeScroll = HorizontalScrollView(context)
    private val miniBadgeRow = LinearLayout(context)
    private val plusActionPanel = LinearLayout(context)
    private val quickToolsGrid = GridLayout(context).apply { columnCount = 2 }
    private val plusScroll = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val height = dp((resources.configuration.screenHeightDp / 2).coerceIn(160, 480))
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
        }
    }
    private val slashSuggestionPanel = LinearLayout(context)
    private val slashSuggestionScroll = object : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = View.MeasureSpec.makeMeasureSpec(dp(220), View.MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, cap)
        }
    }
    private val thinkingModeAction = TextView(context)
    private val planModeAction = TextView(context)
    private val toolsAction = TextView(context)
    internal var onAllToolsClick: (() -> Unit)? = null
    private val slashQuickAction = TextView(context)
    private val autonomyAction = TextView(context)
    private val attachmentAction = TextView(context)
    private val quickToolRows = mutableListOf<View>()
    private val voicePanel = LinearLayout(context)
    private val voiceRow = LinearLayout(context)
    private val centerVoiceBox = LinearLayout(context)
    private val typingRow = LinearLayout(context)
    private val stackedTypingActions = LinearLayout(context)
    private val homeThinking = TextView(context)
    private val homeThinkingSpacer = View(context)
    private var homeVisible = false
    internal var onRemoteContextChanged: (() -> Unit)? = null
    internal var remoteContextVisible = false
        private set
    private val voiceErrorRow = LinearLayout(context)
    private val voiceErrorText = TextView(context)
    private val dismissVoiceError = actionIcon(R.drawable.horizon_close, "关闭语音错误提示") { dispatch(ComposerEvent.DismissVoiceError) }
    private val attachmentRow = LinearLayout(context)
    private val attachmentBadge = MarsAttachmentBadge(context)
    private val attachmentStatus = TextView(context)
    private val removeAttachmentButton = actionIcon(R.drawable.horizon_close, "移除附件") { setAttachment(null) }

    private val plusButton = ImageView(context)
    private val inputField = EditText(context)
    private val dictateButton = ImageView(context)
    private val trailingButton = ImageView(context)
    private val typingStop = emergencyStopButton()
    private val clearDraftButton = actionIcon(R.drawable.horizon_close, "清空草稿") {
        hideInlineSlashSuggestions()
        dispatch(ComposerEvent.DraftChanged(""))
        onFeedbackCue?.invoke(MarsFeedbackCue.MICRO_DETENT)
    }
    private val voiceStop = emergencyStopButton()

    private val muteButton = TextView(context)
    private val waveformView = MarsVoiceWaveformView(context)
    private val liveCaptionView = TextView(context)
    private val keypadButton = actionIcon(R.drawable.horizon_keyboard, "打字") { dispatch(ComposerEvent.ToggleKeypad) }
    private val keypadLabel = TextView(context)
    private val keypadControl = LinearLayout(context)
    private val hangUpButton = TextView(context)

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private val pillRing = MarsAtmosphericRingDrawable(
        density, palette.bgSurface, palette.borderSubtle, palette.atmosphereGradient,
        cornerRadiusDp = MarsShape.COMPOSER_RADIUS_DP.toFloat(),
        strokeWidthDp = 0.85f,
    )
    private var state: ComposerState = ComposerState()
    private var suppressWatcher = false
    private var showEmergencyStop = false
    private var showStopGeneration = false
    private var stopGapDp = 8
    private var typingStacked = false
    private var voiceCaptionStacked = false
    private var morphAnimator: ValueAnimator? = null
    private var streaming = false
    private var voiceListening = false
    private var glowActive = false
    private var glowStartedAt: Long? = null
    private var lastGlowAlphaByte = -1
    private val glowFrame = Runnable { animateGlowFrame() }
    private var keypadImePending = false
    private val showKeypadIme = Runnable {
        if (keypadImePending && state.mode == ComposerMode.VOICE_LIVE_KEYPAD &&
            isAttachedToWindow && isShown && hasWindowFocus() && inputField.requestFocus()
        ) {
            keypadImePending = false
            context.getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(inputField, InputMethodManager.SHOW_IMPLICIT)
        }
    }
    private var attachment: ChatAttachment? = null
    private var attachmentLoading = false
    private var dictationActive = false
    private var dictationStatusHint: String? = null
    private var canFitDictate = true
    private var liveCaption: String? = null
    private var thinkingModeLabel: String = "思考：省心自动"
    private var isNonDefaultThinkingMode = false
    private var thinkingModeSaving = false
    private var planFirstEnabled: Boolean = false
    private var autonomyBadgeLabel: String? = null
    private var autonomyWarningTone: Boolean = false
    private var autonomyModeSummary = "稳健确认"
    private var renderedMiniBadges = emptyList<ComposerMiniBadge>()
    private var renderedPalette: MarsPalette? = null
    private var renderedMuted: Boolean? = null
    private var renderedTrailing: TrailingAction? = null
    private var renderedTrailingDisabled: Boolean? = null
    private var renderedTrailingInitialized = false
    private var renderedShowVoiceBar: Boolean? = null
    private var renderedShowTextField: Boolean? = null

    var onPlusClick: (() -> Unit)? = null
    internal var onQuickToolsRequested: (() -> List<HorizonTool>)? = null
    internal var onQuickToolClick: ((HorizonTool) -> Unit)? = null
    var onDictateClick: (() -> Unit)? = null
    var onStartVoiceSession: (() -> Unit)? = null
    var onStopVoiceSession: (() -> Unit)? = null
    var onEmergencyStopClick: (() -> Unit)? = null
    var onStopGenerationClick: (() -> Unit)? = null
    var onMuteChanged: ((Boolean) -> Unit)? = null
    var onSubmitText: ((text: String, duringLiveCall: Boolean, attachment: ChatAttachment?) -> Unit)? = null
    var onAttachmentChanged: ((ChatAttachment?) -> Unit)? = null
    var onFeedbackCue: ((MarsFeedbackCue) -> Unit)? = null
    var onCycleThinkingMode: (() -> Unit)? = null
    var onPlanModeToggled: ((Boolean) -> Unit)? = null
    var onSlashQuickClick: (() -> Unit)? = null
    var onAutonomyBadgeClick: (() -> Unit)? = null
    var onResetAutonomyToDefault: (() -> Unit)? = null
    var onResetThinkingModeToDefault: (() -> Unit)? = null
    var onPlusPanelRequested: ((Boolean) -> Unit)? = null
    var onSlashQueryChanged: ((String?) -> Unit)? = null

    val isPlanFirstEnabled: Boolean get() = planFirstEnabled
    private var plusPanelOpenState = false
    val isPlusPanelOpen: Boolean get() = plusPanelOpenState
    val thinkingModePanelSummary: String get() = thinkingModeLabel.removePrefix("思考：")
    val autonomyModePanelSummary: String get() = autonomyModeSummary
    val isInlineSlashPanelOpen: Boolean get() = slashSuggestionPanel.visibility == View.VISIBLE

    val currentState: ComposerState get() = state

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        isFocusableInTouchMode = true
        setPadding(dp(16), dp(2), dp(16), dp(2))

        pillContainer.apply {
            orientation = VERTICAL
            minimumHeight = dp(ComposerDraftLayoutPolicy.MIN_CAPSULE_HEIGHT_DP)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = pillRing
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, MarsShape.COMPOSER_RADIUS_DP * density)
                }
            }
        }

        voicePanel.orientation = VERTICAL
        voiceRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = touchTarget
        }
        muteButton.apply {
            textSize = sizing.controlSp
            gravity = Gravity.CENTER
            minWidth = touchTarget
            minHeight = touchTarget
            setOnClickListener { dispatch(ComposerEvent.ToggleMute) }
        }
        voiceRow.addView(muteButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        centerVoiceBox.apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(6), 0, dp(6), 0)
        }
        centerVoiceBox.addView(waveformView, LayoutParams(LayoutParams.MATCH_PARENT, dp(22)))
        liveCaptionView.apply {
            textSize = if (elderCare) sizing.bodySp else MarsType.CAPTION_SP
            gravity = Gravity.CENTER
        }
        centerVoiceBox.addView(liveCaptionView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        voiceRow.addView(centerVoiceBox, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        keypadControl.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumWidth = touchTarget
            minimumHeight = touchTarget
            isClickable = true
            isFocusable = true
            contentDescription = "打字"
            pressFeedback()
            setOnClickListener { dispatch(ComposerEvent.ToggleKeypad) }
        }
        keypadButton.apply {
            minimumWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        keypadLabel.apply {
            text = "打字"
            textSize = if (elderCare) sizing.bodySp else MarsType.TABLE_SP
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            setPadding(dp(2), 0, dp(4), 0)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        keypadControl.addView(keypadButton, LayoutParams(dp(40), LayoutParams.MATCH_PARENT))
        keypadControl.addView(keypadLabel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        voiceRow.addView(keypadControl, LayoutParams(LayoutParams.WRAP_CONTENT, touchTarget))

        hangUpButton.apply {
            text = "挂断"
            textSize = sizing.controlSp
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(56)
            minHeight = touchTarget
            contentDescription = "结束实时通话"
            setOnClickListener { dispatch(ComposerEvent.HangUp) }
        }
        voiceRow.addView(voiceStop, LayoutParams(touchTarget, touchTarget).apply { marginEnd = dp(stopGapDp) })
        voiceRow.addView(hangUpButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        voicePanel.addView(voiceRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        typingRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = touchTarget
        }
        stackedTypingActions.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            visibility = View.GONE
        }
        homeThinking.apply {
            textSize = MarsType.CAPTION_SP
            gravity = Gravity.CENTER_VERTICAL
            minHeight = touchTarget
            compoundDrawablePadding = dp(5)
            setPaddingRelative(dp(10), 0, dp(10), 0)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            pressFeedback()
            setOnClickListener { showComposerModeMenu() }
        }
        stackedTypingActions.addView(homeThinking, LayoutParams(LayoutParams.WRAP_CONTENT, touchTarget))
        stackedTypingActions.addView(homeThinkingSpacer, LayoutParams(0, 1, 1f))
        plusButton.apply {
            contentDescription = "展开输入选项"
            scaleType = ImageView.ScaleType.CENTER
            setOnClickListener { setPlusPanelOpen(!isPlusPanelOpen) }
        }
        typingRow.addView(plusButton, LayoutParams(touchTarget, touchTarget))

        inputField.apply {
            background = null
            textSize = sizing.bodySp
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = ComposerDraftLayoutPolicy.MAX_VISIBLE_LINES
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setHorizontallyScrolling(false)
            isVerticalScrollBarEnabled = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isScrollContainer = true
            minHeight = touchTarget
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(6), dp(2), dp(6), dp(2))
            addTextChangedListener(object : TextWatcher {
                private var previousDraft = ""

                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    previousDraft = s?.toString().orEmpty()
                }

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

                override fun afterTextChanged(s: Editable?) {
                    val nextDraft = s?.toString().orEmpty()
                    val triggerSlash = SlashTriggerDetector.shouldTrigger(previousDraft, nextDraft, state.mode, suppressWatcher)
                    if (suppressWatcher) return
                    dispatch(ComposerEvent.DraftChanged(nextDraft))
                    if (state.mode == ComposerMode.TYPING && onSlashQueryChanged != null) {
                        val query = SlashPrefixParser.extractQuery(nextDraft)
                        if (query != null) {
                            setPlusPanelOpen(false)
                            onSlashQueryChanged?.invoke(query)
                        } else {
                            onSlashQueryChanged?.invoke(null)
                        }
                    } else if (triggerSlash) {
                        setPlusPanelOpen(false)
                        onSlashQuickClick?.invoke()
                    }
                }
            })
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    dispatch(ComposerEvent.TapTrailing)
                    true
                } else {
                    false
                }
            }
        }
        typingRow.addView(inputField, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        typingRow.addView(clearDraftButton, LayoutParams(touchTarget, touchTarget))

        dictateButton.apply {
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = "语音听写转文字"
            pressFeedback()
            setOnClickListener { onDictateClick?.invoke() }
        }
        typingRow.addView(dictateButton, LayoutParams(touchTarget, touchTarget))

        trailingButton.apply {
            scaleType = ImageView.ScaleType.CENTER
            setOnClickListener { dispatch(ComposerEvent.TapTrailing) }
        }
        for (control in ComposerMorphMachine.typingControls(showEmergencyStop = true)) {
            val button = when (control) {
                TypingControl.EMERGENCY_STOP -> typingStop
                TypingControl.VOICE_OR_SEND -> trailingButton
            }
            typingRow.addView(button, LayoutParams(touchTarget, touchTarget).apply {
                if (button === typingStop) marginEnd = dp(stopGapDp)
            })
        }

        pillContainer.addView(voicePanel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        voiceErrorRow.apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPaddingRelative(dp(10), 0, 0, 0)
            voiceErrorText.apply {
                textSize = sizing.errorSp
                accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
                setPaddingRelative(0, dp(6), 0, dp(6))
            }
            addView(voiceErrorText, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(dismissVoiceError, LayoutParams(touchTarget, touchTarget))
        }
        pillContainer.addView(voiceErrorRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        attachmentRow.apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(4), 0)
            addView(attachmentBadge, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            attachmentStatus.apply {
                text = "正在读取附件…"
                textSize = sizing.controlSp
                accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            }
            addView(attachmentStatus, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(removeAttachmentButton, LayoutParams(touchTarget, touchTarget))
        }
        pillContainer.addView(attachmentRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        pillContainer.addView(typingRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        pillContainer.addView(stackedTypingActions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        plusActionPanel.apply {
            orientation = VERTICAL
            setPaddingRelative(dp(6), dp(4), dp(6), dp(4))
        }
        addPlusAction(attachmentAction) {
            setPlusPanelOpen(false)
            onPlusClick?.invoke()
        }
        attachmentAction.text = "添加图片或文件"
        plusActionPanel.addView(quickToolsGrid, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (!sizing.elderCare) {
            toolsAction.text = "全部工具"
            addPlusAction(toolsAction) {
                setPlusPanelOpen(false)
                onAllToolsClick?.invoke()
            }
        }
        plusScroll.addView(plusActionPanel)
        plusScroll.visibility = View.GONE
        plusScroll.apply {
            isFillViewport = false
            clipToPadding = true
            isVerticalScrollBarEnabled = true
        }
        addView(plusScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        miniBadgeRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(2), 0, dp(2), 0)
        }
        miniBadgeScroll.apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            addView(miniBadgeRow, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        addView(miniBadgeScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        slashSuggestionPanel.apply {
            orientation = VERTICAL
            visibility = View.GONE
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        slashSuggestionScroll.apply {
            isVerticalScrollBarEnabled = false
            addView(slashSuggestionPanel, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            visibility = View.GONE
            elevation = dp(4).toFloat()
        }
        addView(slashSuggestionScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        addView(remoteStrip, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(pillContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        applyPalette(palette)
        renderState(animate = false)
    }

    internal fun clearInputFocus() {
        if (inputField.hasFocus()) {
            inputField.clearFocus()
            requestFocus()
        }
    }

    internal fun setHomeVisible(home: Boolean) {
        if (homeVisible == home || sizing.elderCare) return
        homeVisible = home
        val sidePad = if (home) dp(10) else dp(6)
        inputField.setPadding(sidePad, dp(2), sidePad, dp(2))
        if (home && state.draft.isEmpty() && inputField.hasFocus()) {
            inputField.clearFocus()
        }
        updateRingPalette()
        renderState(animate = false)
        requestLayout()
    }

    fun setThinkingModeLabel(label: String) {
        thinkingModeLabel = label
        renderPlusActions()
        renderMiniBadges()
    }

    fun setThinkingModeIsDefault(isDefault: Boolean) {
        isNonDefaultThinkingMode = !isDefault
        renderPlusActions()
        renderMiniBadges()
    }

    internal fun setThinkingModeSaving(saving: Boolean) {
        thinkingModeSaving = saving
        homeThinking.isEnabled = !saving
        thinkingModeAction.isEnabled = !saving
        applyThinkingModeActionAppearance()
        renderMiniBadges(force = true)
    }

    private fun applyThinkingModeActionAppearance() {
        thinkingModeAction.alpha = 1f
        if (thinkingModeSaving) {
            thinkingModeAction.setTextColor(palette.disabledText)
            thinkingModeAction.background = MarsDrawables.matteCapsule(
                context, palette.disabledFill, palette.disabledBorder, 0.85f,
            )
        } else {
            thinkingModeAction.setTextColor(palette.textPrimary)
            thinkingModeAction.background = null
        }
    }

    fun setPlanFirstEnabled(enabled: Boolean) {
        planFirstEnabled = enabled
        renderPlusActions()
        renderMiniBadges()
    }

    fun setAutonomyBadge(label: String?, warningTone: Boolean = false) {
        autonomyBadgeLabel = label
        autonomyWarningTone = warningTone
        renderMiniBadges()
    }

    fun setAutonomyModeSummary(label: String) {
        if (autonomyModeSummary == label) return
        autonomyModeSummary = label
        renderPlusActions()
    }

    fun clearStandaloneSlashDraft() {
        if (state.draft.startsWith("/") && !state.draft.contains(' ') && !state.draft.contains('\n')) {
            dispatch(ComposerEvent.DraftChanged(""))
        }
    }

    fun showInlineSlashSuggestions(items: List<Pair<String, (() -> Unit)?>>) {
        setPlusPanelOpen(false)
        val opening = !isInlineSlashPanelOpen
        slashSuggestionPanel.removeAllViews()
        items.forEachIndexed { index, (label, action) ->
            slashSuggestionPanel.addView(TextView(context).apply {
                text = label
                textSize = sizing.controlSp
                setTextColor(palette.textPrimary)
                gravity = Gravity.CENTER_VERTICAL
                minHeight = touchTarget
                isEnabled = action != null
                alpha = if (isEnabled) 1f else 0.4f
                setPadding(dp(12), dp(6), dp(12), dp(6))
                if (action != null) {
                    if (!sizing.elderCare) {
                        if (opening) revealChange(index)
                        pressFeedback()
                    }
                    setOnClickListener { action() }
                }
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) topMargin = dp(2)
            })
        }
        val visible = items.isNotEmpty()
        slashSuggestionScroll.visibility = if (visible) View.VISIBLE else View.GONE
        slashSuggestionPanel.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun hideInlineSlashSuggestions() {
        slashSuggestionPanel.visibility = View.GONE
        slashSuggestionScroll.visibility = View.GONE
        refreshRemoteStrip()
    }

    fun closePlusPanel(): Boolean {
        if (!isPlusPanelOpen) return false
        setPlusPanelOpen(false)
        return true
    }

    fun closeInlineSlashPanel(): Boolean {
        if (!isInlineSlashPanelOpen) return false
        hideInlineSlashSuggestions()
        return true
    }

    fun prefillDraft(text: String, requestFocus: Boolean = true) {
        suppressWatcher = true
        dispatch(ComposerEvent.DraftChanged(text))
        inputField.setText(state.draft)
        inputField.setSelection(state.draft.length)
        suppressWatcher = false
        hideInlineSlashSuggestions()
        setPlusPanelOpen(false)
        if (requestFocus) {
            inputField.requestFocus()
            context.getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(inputField, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun setPlusActionPanelVisible(visible: Boolean) = setPlusPanelOpen(visible)

    fun requestAttachmentFromPanel() = onPlusClick?.invoke()
    fun requestCycleThinkingModeFromPanel(): String {
        onCycleThinkingMode?.invoke()
        renderPlusActions()
        return thinkingModePanelSummary
    }
    fun togglePlanFirstFromPanel(): Boolean {
        setPlanFirstEnabled(!planFirstEnabled)
        onPlanModeToggled?.invoke(planFirstEnabled)
        return planFirstEnabled
    }
    fun requestQuickSlashFromPanel() = onSlashQuickClick?.invoke()
    fun requestAutonomyFromPanel() = onAutonomyBadgeClick?.invoke()

    fun setAtmosphericGlowActive(streaming: Boolean, voiceListening: Boolean) {
        if (voiceListening && !this.voiceListening) setPlusPanelOpen(false)
        this.streaming = streaming
        this.voiceListening = voiceListening
        updateGlow(ComposerMorphMachine.visual(state).showVoiceBar)
    }

    private fun updateGlow(showVoiceBar: Boolean) {
        val active = streaming || voiceListening || showVoiceBar
        if (glowActive != active) {
            glowActive = active
            pillRing.setActive(active)
            updateRingPalette()
        }
        val reducedMotion = isReducedMotion()
        pillContainer.elevation = if (reducedMotion) 0f else dp(3).toFloat()
        if (glowActive && !reducedMotion && isAttachedToWindow && isShown && hasWindowFocus()) {
            if (glowStartedAt == null) {
                glowStartedAt = SystemClock.uptimeMillis()
                lastGlowAlphaByte = -1
                postDelayed(glowFrame, 32L)
            }
        } else {
            stopGlowFrames()
        }
    }

    private fun animateGlowFrame() {
        val startedAt = glowStartedAt ?: return
        val reducedMotion = isReducedMotion()
        if (!glowActive || reducedMotion || !isAttachedToWindow || !isShown || !hasWindowFocus()) {
            updateGlow(ComposerMorphMachine.visual(state).showVoiceBar)
            return
        }
        val elapsed = SystemClock.uptimeMillis() - startedAt
        val alpha = MarsMotion.breathingAlpha(elapsed, MarsMotion.BREATHING_PERIOD_MS, reducedMotion)
        val alphaByte = (alpha * 255f).toInt()
        if (alphaByte != lastGlowAlphaByte) {
            lastGlowAlphaByte = alphaByte
            pillRing.setGlowAlpha(alpha)
        }
        postDelayed(glowFrame, 32L)
    }

    private fun stopGlowFrames() {
        if (glowStartedAt == null) return
        removeCallbacks(glowFrame)
        glowStartedAt = null
        lastGlowAlphaByte = -1
        pillRing.setGlowAlpha(1f)
    }

    private fun addPlusAction(row: TextView, onClick: () -> Unit) {
        row.apply {
            textSize = if (sizing.elderCare) sizing.controlSp else MarsType.BODY_SP
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = touchTarget
            isFocusable = true
            setPaddingRelative(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { onClick() }
        }
        plusActionPanel.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun renderQuickToolActions() {
        quickToolRows.forEach(quickToolsGrid::removeView)
        quickToolRows.clear()
        if (sizing.elderCare) return
        val tools = onQuickToolsRequested?.invoke().orEmpty()
        val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = isReducedMotion(), elderCare = sizing.elderCare)
        quickToolsGrid.removeAllViews()
        tools.forEachIndexed { index, tool ->
            val icon = when (tool) {
                HorizonTool.SCREEN -> R.drawable.horizon_search
                HorizonTool.FILES -> R.drawable.horizon_file
                HorizonTool.NOTES -> R.drawable.horizon_phone_wave
                HorizonTool.REMOTE, HorizonTool.WORKSTATION -> R.drawable.horizon_workstation
                HorizonTool.REPORT -> R.drawable.horizon_report
                HorizonTool.TEACH -> R.drawable.horizon_fingerprint
                HorizonTool.SHORTCUTS -> R.drawable.horizon_command
                HorizonTool.SAFETY -> R.drawable.horizon_shield
                HorizonTool.SETTINGS -> R.drawable.horizon_keyboard
                else -> R.drawable.horizon_pin
            }
            val row = TextView(context).apply {
                text = tool.title
                textSize = MarsType.CAPTION_SP
                gravity = Gravity.CENTER
                minHeight = dp(68)
                minWidth = touchTarget
                maxLines = 1
                isSingleLine = true
                includeFontPadding = false
                ellipsize = android.text.TextUtils.TruncateAt.END
                compoundDrawablePadding = dp(6)
                setCompoundDrawablesRelativeWithIntrinsicBounds(null, context.marsIcon(icon, palette.textPrimary, 21), null, null)
                setPaddingRelative(dp(4), dp(10), dp(4), dp(10))
                setTextColor(palette.textPrimary)
                background = MarsDrawables.roundedRect(
                    context,
                    org.mobileagent.v2.app.ui.theme.MarsColorMath.withAlpha(matte.surfaceColor, 255),
                    matte.borderColor,
                    12,
                )
                isFocusable = true
                setOnClickListener {
                    setPlusPanelOpen(false)
                    onQuickToolClick?.invoke(tool)
                }
            }
            quickToolsGrid.addView(row, GridLayout.LayoutParams(
                GridLayout.spec(index / 2, 1f),
                GridLayout.spec(index % 2, 1f),
            ).apply {
                width = 0
                height = LayoutParams.WRAP_CONTENT
                setMargins(dp(3), dp(3), dp(3), dp(3))
            })
            quickToolRows += row
        }
    }

    private fun showComposerModeMenu() {
        val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = isReducedMotion(), elderCare = sizing.elderCare)
        val menu = LinearLayout(context).apply {
            orientation = VERTICAL
            background = MarsDrawables.roundedRect(
                context,
                org.mobileagent.v2.app.ui.theme.MarsColorMath.withAlpha(palette.bgSurface, 255),
                matte.borderColor,
                16,
            )
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        var popup: PopupWindow? = null
        fun option(label: String, click: () -> Unit) {
            menu.addView(TextView(context).apply {
                text = label
                textSize = MarsType.BODY_SP
                gravity = Gravity.CENTER_VERTICAL
                minHeight = touchTarget
                setPaddingRelative(dp(12), 0, dp(12), 0)
                setTextColor(palette.textPrimary)
                isFocusable = true
                setOnClickListener {
                    click()
                    popup?.dismiss()
                }
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        option("思考模式 · ${thinkingModeLabel.removePrefix("思考：")}") {
            onCycleThinkingMode?.invoke()
            renderPlusActions()
        }
        option(if (planFirstEnabled) "先出计划 · 开启" else "先出计划 · 关闭") {
            setPlanFirstEnabled(!planFirstEnabled)
            onPlanModeToggled?.invoke(planFirstEnabled)
        }
        option("自主权限 · $autonomyModeSummary") { onAutonomyBadgeClick?.invoke() }
        popup = PopupWindow(menu, dp(256), LayoutParams.WRAP_CONTENT, true).apply {
            elevation = dp(4).toFloat()
            setBackgroundDrawable(MarsDrawables.roundedRect(context, palette.bgSurface, matte.borderColor, 16))
            setOnDismissListener { homeThinking.isSelected = false }
            showAsDropDown(homeThinking, 0, -homeThinking.height - dp(8))
            homeThinking.isSelected = true
        }
    }

    private fun renderPlusActions() {
        homeThinking.text = thinkingModeLabel.removePrefix("思考：")
        homeThinking.contentDescription = "$thinkingModeLabel，点击切换思考模式"
        val iconTint = if (isNonDefaultThinkingMode) palette.inkPrimary else palette.textSecondary
        homeThinking.setCompoundDrawablesRelative(
            context.marsIcon(R.drawable.horizon_thinking, iconTint, 16),
            null,
            context.marsIcon(R.drawable.horizon_chevron_down, iconTint, 14),
            null,
        )
        thinkingModeAction.text = "思考模式 · ${thinkingModeLabel.removePrefix("思考：")}"
        planModeAction.text = if (planFirstEnabled) "先出计划 · 开启" else "先出计划 · 关闭"
        autonomyAction.text = "自主权限 · $autonomyModeSummary"
    }

    fun setPlusPanelOpen(open: Boolean) {
        if (open) hideInlineSlashSuggestions()
        if (plusPanelOpenState == open) return
        plusPanelOpenState = open
        org.mobileagent.v2.app.ui.motion.MarsMotionKit.beginSpringTransition(pillContainer)
        if (open) {
            context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(windowToken, 0)
            renderPlusActions()
        }
        refreshRemoteStrip()
        plusButton.contentDescription = if (open) "收起输入选项" else "展开输入选项"
        val rotation = if (open) 45f else 0f
        plusButton.animate().cancel()
        if (isReducedMotion() || !isAttachedToWindow) {
            plusButton.rotation = rotation
        } else {
            plusButton.animate().rotation(rotation).setDuration(160L).start()
        }
        onPlusPanelRequested?.invoke(open)
    }

    private fun renderMiniBadges(force: Boolean = false) {
        val badges = ComposerMiniBadgePolicy.resolve(
            planFirstEnabled, autonomyBadgeLabel, autonomyWarningTone, thinkingModeLabel,
            isNonDefaultThinkingMode, state.mode, sizing.elderCare,
        )
        if (!force && badges == renderedMiniBadges) return
        renderedMiniBadges = badges
        miniBadgeScroll.visibility = if (badges.isEmpty()) View.GONE else View.VISIBLE
        miniBadgeRow.removeAllViews()
        for (badge in badges) {
            val chip = TextView(context).apply {
                tag = badge.kind
                text = badge.label
                textSize = sizing.controlSp
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = touchTarget
                minWidth = touchTarget
                isSingleLine = true
                isFocusable = true
                setTextColor(if (badge.dangerTone) palette.onFill else palette.textPrimary)
                val capsule = when {
                    badge.atmosphericStroke -> MarsAtmosphericRingDrawable(
                        density, palette.primaryActionFill, palette.borderSubtle, palette.atmosphereGradient,
                        cornerRadiusDp = MarsShape.CAPSULE_RADIUS_DP.toFloat(),
                    ).apply { setActive(true) }
                    badge.dangerTone -> MarsDrawables.matteCapsule(context, palette.dangerFill)
                    else -> MarsDrawables.matteCapsule(context, palette.primaryActionFill, palette.accentPrimary, 0.85f)
                }
                applyPillBackground(this, capsule)
                setOnClickListener { resetMiniBadge(badge.kind) }
                if (badge.kind == ComposerMiniBadgeKind.THINKING_MODE && thinkingModeSaving) {
                    isEnabled = false
                    alpha = 1f
                    setTextColor(palette.disabledText)
                    applyPillBackground(
                        this,
                        MarsDrawables.matteCapsule(context, palette.disabledFill, palette.disabledBorder, 0.85f),
                    )
                }
            }
            miniBadgeRow.addView(chip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
        }
    }

    private fun resetMiniBadge(kind: ComposerMiniBadgeKind) {
        when (kind) {
            ComposerMiniBadgeKind.PLAN_FIRST -> {
                setPlanFirstEnabled(false)
                onPlanModeToggled?.invoke(false)
            }
            ComposerMiniBadgeKind.AUTONOMY_AUTO, ComposerMiniBadgeKind.AUTONOMY_FULL ->
                (onResetAutonomyToDefault ?: onAutonomyBadgeClick)?.invoke()
            ComposerMiniBadgeKind.THINKING_MODE -> (onResetThinkingModeToDefault ?: onCycleThinkingMode)?.invoke()
        }
    }

    private fun stylePill(label: TextView, fill: Int, stroke: Int? = null) =
        applyPillBackground(label, MarsDrawables.capsule(context, fill, stroke))

    private fun applyPillBackground(label: TextView, capsule: Drawable) {
        val inset = (sizing.touchDp - MarsDimens.CHIP_HEIGHT_DP) / 2
        label.background = InsetDrawable(capsule, 0, dp(inset), 0, dp(inset))
        val verticalPadding = dp(inset + 4)
        label.setPaddingRelative(dp(10), verticalPadding, dp(10), verticalPadding)
    }

    internal fun bindRemoteTemplates(nodeReady: Boolean, onPreview: (RemoteWorkstationQuickOps.QuickOpTemplate) -> Unit) {
        val templates = RemoteWorkstationQuickOps.availableTemplates(nodeReady, sizing.elderCare)
        remoteRow.removeAllViews()
        templates.forEachIndexed { index, template ->
            remoteRow.addView(TextView(context).apply {
                text = "预览 · ${template.labelZh}"
                contentDescription = "${template.labelZh}，${template.descriptionZh}，预览后确认"
                textSize = MarsType.CAPTION_SP
                minHeight = dp(48)
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener {
                    setPlusPanelOpen(false)
                    onPreview(template)
                }
                revealChange(index)
            }, LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
        refreshRemoteStrip()
        tintRemoteTemplates(palette)
    }

    private fun refreshRemoteStrip() {
        val relevant = !sizing.elderCare && HorizonInteraction.remoteContext(
            state.mode == ComposerMode.TYPING, isPlusPanelOpen, isInlineSlashPanelOpen, state.draft,
        )
        remoteStrip.visibility = if (relevant && remoteRow.childCount > 0 && !isPlusPanelOpen) View.VISIBLE else View.GONE
        if (remoteContextVisible != relevant) {
            remoteContextVisible = relevant
            onRemoteContextChanged?.invoke()
        }
    }

    private fun tintRemoteTemplates(colors: MarsPalette) {
        val matte = MarsMatteSurfacePolicy.resolve(colors, reducedMotion = isReducedMotion())
        repeat(remoteRow.childCount) { index ->
            (remoteRow.getChildAt(index) as TextView).apply {
                setTextColor(colors.inkSecondary)
                background = android.graphics.drawable.InsetDrawable(
                    MarsDrawables.matteCapsule(context, matte.surfaceColor, colors.accentSecondary), 0, dp(6), 0, dp(6),
                )
                pressFeedback()
            }
        }
    }

    private fun updateRingPalette() {
        val fill = if (homeVisible && !glowActive) palette.surfaceInput else palette.bgSurface
        pillRing.setPalette(fill, palette.borderSubtle, palette.atmosphereGradient)
    }

    internal fun applyChromeCanvas(canvasColor: Int) {
        setBackgroundColor(canvasColor)
    }

    fun applyPalette(next: MarsPalette) {
        tintRemoteTemplates(next)
        palette = next
        setBackgroundColor(next.bgCanvas)
        val matte = MarsMatteSurfacePolicy.resolve(
            palette = next,
            reducedMotion = isReducedMotion(),
            elderCare = sizing.elderCare,
            elevated = true,
        )
        updateRingPalette()
        plusActionPanel.background = MarsDrawables.matteCapsule(context, matte.surfaceColor, matte.borderColor, matte.strokeWidthDp).apply {
            cornerRadius = 18f * density
        }
        plusActionPanel.elevation = if (matte.elevationDp <= 0f) 0f else dp(4).toFloat()
        slashSuggestionPanel.background = MarsDrawables.matteCapsule(context, matte.surfaceColor, matte.borderColor, matte.strokeWidthDp).apply {
            cornerRadius = 16f * density
        }
        slashSuggestionPanel.elevation = if (matte.elevationDp <= 0f) 0f else dp(4).toFloat()
        for (i in 0 until slashSuggestionPanel.childCount) {
            (slashSuggestionPanel.getChildAt(i) as? TextView)?.setTextColor(next.textPrimary)
        }
        homeThinking.setTextColor(next.textSecondary)
        homeThinking.background = InsetDrawable(
            MarsDrawables.matteCapsule(context, next.bgSurfaceAlt, MarsWorkbenchLayout.capsuleBorder(next), 0.85f),
            0, dp(8), 0, dp(8),
        )
        homeThinking.setPaddingRelative(dp(10), 0, dp(10), 0)
        clearDraftButton.imageTintList = android.content.res.ColorStateList.valueOf(next.textSecondary)
        removeAttachmentButton.imageTintList = android.content.res.ColorStateList.valueOf(next.textPrimary)
        for (row in listOf(toolsAction, planModeAction, slashQuickAction, autonomyAction, attachmentAction)) {
            row.setTextColor(next.textPrimary)
        }
        applyThinkingModeActionAppearance()
        plusButton.setImageDrawable(
            context.marsIcon(R.drawable.horizon_plus, next.textSecondary),
        )
        renderDictationButton()
        attachmentRow.background = MarsDrawables.capsule(context, next.bgSurface)
        attachmentBadge.bind(attachment?.let(ChatAttachmentPreview::from), next)
        attachmentStatus.setTextColor(next.textSecondary)
        inputField.setTextColor(next.textPrimary)
        inputField.setHintTextColor(next.textHint)
        waveformView.barColor = next.accentPrimary
        liveCaptionView.setTextColor(next.textSecondary)
        keypadButton.imageTintList = android.content.res.ColorStateList.valueOf(next.textSecondary)
        keypadLabel.setTextColor(next.textSecondary)
        stylePill(hangUpButton, next.dangerFill)
        hangUpButton.setTextColor(next.onFill)
        for (button in listOf(typingStop, voiceStop)) {
            val icon = button.getChildAt(0) as ImageView
            icon.background = MarsDrawables.estopCapsule(context, next)
            icon.setImageDrawable(context.marsIcon(R.drawable.horizon_stop, MarsEstopTokens.onFill(next), 18))
        }
        val errorColors = ComposerErrorColors.from(next)
        voiceErrorRow.background = MarsDrawables.roundedRect(context, errorColors.fill, next.accentDanger)
        voiceErrorText.setTextColor(errorColors.ink)
        dismissVoiceError.imageTintList = android.content.res.ColorStateList.valueOf(errorColors.ink)
        renderPlusActions()
        renderMiniBadges(force = true)
        renderState(animate = false)
    }

    fun dispatch(event: ComposerEvent) {
        if (attachmentLoading && event == ComposerEvent.TapTrailing) return
        val previousMode = state.mode
        val keypadHadFocus = previousMode == ComposerMode.VOICE_LIVE_KEYPAD && inputField.hasFocus()
        val transition = ComposerMorphMachine.reduce(state, event)
        state = transition.state
        if (event == ComposerEvent.EmergencyStop || state.mode != ComposerMode.TYPING) {
            hideInlineSlashSuggestions()
            setPlusPanelOpen(false)
        }
        if (state.mode != previousMode && (state.mode == ComposerMode.VOICE_CONNECTING || state.mode == ComposerMode.TYPING)) {
            liveCaption = null
        }
        var morphAnimated = false
        for (effect in transition.effects) {
            when (effect) {
                ComposerEffect.StartVoiceSession -> onStartVoiceSession?.invoke()
                ComposerEffect.StopVoiceSession -> onStopVoiceSession?.invoke()
                is ComposerEffect.SetMicMuted -> onMuteChanged?.invoke(effect.muted)
                is ComposerEffect.SubmitText -> {
                    hideInlineSlashSuggestions()
                    setPlusPanelOpen(false)
                    val sentAttachment = attachment
                    setAttachment(null)
                    onSubmitText?.invoke(effect.text, effect.duringLiveCall, sentAttachment)
                }
                is ComposerEffect.Cue -> onFeedbackCue?.invoke(effect.cue)
                is ComposerEffect.Morph -> morphAnimated = effect.animate
            }
        }
        renderState(animate = morphAnimated && previousMode != state.mode)
        if (previousMode != state.mode) {
            if (state.mode == ComposerMode.VOICE_LIVE_KEYPAD) {
                keypadImePending = true
                inputField.requestFocus()
                postKeypadIme()
            } else if (previousMode == ComposerMode.VOICE_LIVE_KEYPAD) {
                cancelKeypadIme()
                if (keypadHadFocus) {
                    inputField.windowToken?.let { token ->
                        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(token, 0)
                    }
                    inputField.clearFocus()
                }
            }
        }
    }

    fun setAttachment(next: ChatAttachment?) {
        attachment = next
        attachmentLoading = false
        state = state.copy(hasAttachment = next != null)
        attachmentBadge.bind(next?.let(ChatAttachmentPreview::from), palette)
        onAttachmentChanged?.invoke(next)
        renderState(animate = false)
    }

    internal fun setAttachmentLoading(loading: Boolean) {
        attachmentLoading = loading
        renderState(animate = false)
    }

    internal fun setDictationActive(active: Boolean) = setDictationState(active, null)

    internal fun setDictationState(active: Boolean, statusHint: String? = null) {
        if (dictationActive == active && dictationStatusHint == statusHint) return
        dictationActive = active
        dictationStatusHint = statusHint
        inputField.hint = typingHint(ComposerMorphMachine.visual(state).hint)
        renderDictationButton()
    }

    private fun renderDictationButton() {
        val visible = !sizing.elderCare && state.mode == ComposerMode.TYPING && !showEmergencyStop && !showStopGeneration &&
            (dictationActive || state.draft.isBlank()) && canFitDictate
        dictateButton.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        if (dictationActive) {
            dictateButton.contentDescription = "停止语音听写"
            dictateButton.background = InsetDrawable(
                MarsDrawables.badge(context, palette, MarsSemantic.ACCENT),
                dp(4),
            )
            dictateButton.setImageDrawable(context.marsIcon(R.drawable.horizon_mic, palette.inkPrimary, 22))
        } else {
            dictateButton.contentDescription = "语音听写转文字"
            dictateButton.background = null
            dictateButton.setImageDrawable(context.marsIcon(R.drawable.horizon_mic, palette.textSecondary, 22))
        }
    }

    fun setEmergencyStopVisible(visible: Boolean, gapDp: Int) {
        showEmergencyStop = visible
        stopGapDp = gapDp
        renderEmergencyStop()
        renderDictationButton()
        val nextHint = typingHint(ComposerMorphMachine.visual(state).hint)
        if (inputField.hint?.toString() != nextHint) {
            inputField.hint = nextHint
        }
        for (button in listOf(typingStop, voiceStop)) {
            val params = button.layoutParams as LayoutParams
            if (params.marginEnd != dp(gapDp)) {
                params.marginEnd = dp(gapDp)
                button.layoutParams = params
            }
        }
    }

    fun setStopGenerationVisible(visible: Boolean) {
        if (showStopGeneration == visible) return
        showStopGeneration = visible
        renderEmergencyStop()
        renderDictationButton()
        val nextHint = typingHint(ComposerMorphMachine.visual(state).hint)
        if (inputField.hint?.toString() != nextHint) {
            inputField.hint = nextHint
        }
    }

    private fun renderEmergencyStop() {
        val typing = ComposerMorphMachine.visual(state).showTextField
        val typingControls = ComposerMorphMachine.typingControls(showEmergencyStop, showStopGeneration)
        typingStop.visibility = if (TypingControl.EMERGENCY_STOP in typingControls && typing) View.VISIBLE else View.GONE
        voiceStop.visibility = if (showEmergencyStop && !typing && !sizing.elderCare) View.VISIBLE else View.GONE
        when (ComposerMorphMachine.typingStopAction(showEmergencyStop, showStopGeneration)) {
            TypingStopAction.STOP_GENERATION -> {
                typingStop.contentDescription = "停止生成"
                typingStop.setOnClickListener { onStopGenerationClick?.invoke() }
            }
            TypingStopAction.EMERGENCY_STOP -> {
                typingStop.contentDescription = "全局急停"
                typingStop.setOnClickListener { onEmergencyStopClick?.invoke() }
            }
            null -> {
                typingStop.contentDescription = "全局急停"
                typingStop.setOnClickListener { onEmergencyStopClick?.invoke() }
            }
        }
    }

    /** Feed normalized audio RMS (0..1) into the voice waveform. */
    fun pushVoiceLevel(level: Float) = waveformView.pushLevel(level)

    /** Update real-time ASR / TTS subtitle preview inside the voice bar. */
    fun setLiveCaption(caption: String?) {
        liveCaption = caption?.takeIf { it.isNotBlank() }
        liveCaptionView.text = liveCaption ?: ComposerMorphMachine.visual(state).hint
    }

    private fun typingHint(default: String) = when {
        dictationActive -> dictationStatusHint?.takeIf { it.isNotBlank() } ?: "正在听写…"
        homeVisible && state.mode == ComposerMode.TYPING && !showEmergencyStop -> "发消息给 Abel"
        showEmergencyStop && state.mode == ComposerMode.TYPING -> "补充指令…"
        else -> default
    }

    private fun renderState(animate: Boolean) {
        val visual = ComposerMorphMachine.visual(state)
        pillContainer.minimumHeight = dp(ComposerDraftLayoutPolicy.MIN_CAPSULE_HEIGHT_DP)
        inputField.maxLines = ComposerDraftLayoutPolicy.MAX_VISIBLE_LINES
        inputField.overScrollMode = if (ComposerDraftLayoutPolicy.needsInternalScroll(state.draft)) {
            View.OVER_SCROLL_IF_CONTENT_SCROLLS
        } else {
            View.OVER_SCROLL_NEVER
        }
        renderEmergencyStop()
        clearDraftButton.visibility = if (visual.showTextField && state.draft.length >= 18) View.VISIBLE else View.GONE
        voiceErrorRow.visibility = if (state.lastError != null) View.VISIBLE else View.GONE
        if (voiceErrorText.text.toString() != state.lastError.orEmpty()) {
            voiceErrorText.text = state.lastError.orEmpty()
        }
        if (inputField.text?.toString() != state.draft) {
            suppressWatcher = true
            inputField.setText(state.draft)
            inputField.setSelection(state.draft.length)
            suppressWatcher = false
        }
        val nextHint = typingHint(visual.hint)
        if (inputField.hint?.toString() != nextHint) {
            inputField.hint = nextHint
        }

        val paletteChanged = renderedPalette != palette
        renderedPalette = palette

        if (paletteChanged || renderedMuted != state.muted) {
            renderedMuted = state.muted
            muteButton.text = if (state.muted) "已静音" else "静音"
            muteButton.setTextColor(if (state.muted) palette.inkWarning else palette.textPrimary)
            val semantic = if (state.muted) MarsSemantic.WARNING else MarsSemantic.NEUTRAL
            stylePill(muteButton, palette.badgeContainer(semantic), palette.accent(semantic))
        }
        muteButton.isEnabled = state.mode != ComposerMode.VOICE_CONNECTING

        keypadControl.visibility = if (visual.showKeypadToggle) View.VISIBLE else View.GONE
        keypadButton.imageTintList = android.content.res.ColorStateList.valueOf(
            if (state.mode == ComposerMode.VOICE_LIVE_KEYPAD) palette.inkPrimary else palette.textSecondary,
        )
        keypadLabel.setTextColor(if (state.mode == ComposerMode.VOICE_LIVE_KEYPAD) palette.inkPrimary else palette.textSecondary)
        refreshRemoteStrip()
        plusButton.visibility = if (state.mode == ComposerMode.TYPING) View.VISIBLE else View.GONE
        renderDictationButton()
        renderMiniBadges()
        plusButton.isEnabled = !attachmentLoading
        dictateButton.isEnabled = !attachmentLoading
        trailingButton.isEnabled = !attachmentLoading
        trailingButton.alpha = 1f
        attachmentRow.visibility = if (visual.showTextField && (attachment != null || attachmentLoading)) View.VISIBLE else View.GONE
        attachmentBadge.visibility = if (attachment != null && !attachmentLoading) View.VISIBLE else View.GONE
        attachmentStatus.visibility = if (attachmentLoading) View.VISIBLE else View.GONE

        if (
            paletteChanged || !renderedTrailingInitialized || renderedTrailing != visual.trailing ||
            renderedTrailingDisabled != attachmentLoading
        ) {
            renderedTrailingInitialized = true
            renderedTrailing = visual.trailing
            renderedTrailingDisabled = attachmentLoading
            when (visual.trailing) {
                TrailingAction.VOICE -> {
                    trailingButton.visibility = View.VISIBLE
                    trailingButton.contentDescription = "开启实时语音通话"
                    if (attachmentLoading) {
                        trailingButton.background = InsetDrawable(
                            MarsDrawables.capsule(context, palette.disabledFill, palette.disabledBorder), dp(5),
                        )
                        trailingButton.setImageDrawable(context.marsIcon(R.drawable.horizon_phone_wave, palette.disabledText, 20))
                    } else {
                        trailingButton.background = InsetDrawable(MarsDrawables.capsule(context, palette.accentPrimary), dp(5))
                        trailingButton.setImageDrawable(context.marsIcon(R.drawable.horizon_phone_wave, palette.onFill, 20))
                    }
                }
                TrailingAction.SEND -> {
                    trailingButton.visibility = View.VISIBLE
                    trailingButton.contentDescription = "发送指令"
                    if (attachmentLoading) {
                        trailingButton.background = InsetDrawable(
                            MarsDrawables.capsule(context, palette.disabledFill, palette.disabledBorder), dp(5),
                        )
                        trailingButton.setImageDrawable(context.marsIcon(R.drawable.horizon_send, palette.disabledText, 20))
                    } else {
                        trailingButton.background = InsetDrawable(MarsDrawables.capsule(context, palette.primaryActionFill), dp(5))
                        trailingButton.setImageDrawable(context.marsIcon(R.drawable.horizon_send, palette.textPrimary, 20))
                    }
                }
                null -> trailingButton.visibility = View.GONE
            }
        }

        waveformView.setActive(visual.waveformActive)
        val caption = if (state.mode == ComposerMode.VOICE_CONNECTING) visual.hint else liveCaption ?: visual.hint
        if (liveCaptionView.text.toString() != caption) liveCaptionView.text = caption

        updateGlow(visual.showVoiceBar)

        val layoutChanged = renderedShowVoiceBar != visual.showVoiceBar || renderedShowTextField != visual.showTextField
        if (!layoutChanged && !animate) return
        renderedShowVoiceBar = visual.showVoiceBar
        renderedShowTextField = visual.showTextField

        cancelMorph()
        voicePanel.visibility = if (visual.showVoiceBar) View.VISIBLE else View.GONE
        typingRow.visibility = if (visual.showTextField) View.VISIBLE else View.GONE
        updateStackedActionsVisibility()
        if (!animate || !isAttachedToWindow || isReducedMotion()) {
            return
        }

        val activeTarget = if (visual.showVoiceBar) voicePanel else typingRow
        activeTarget.alpha = 0f
        if (!visual.showVoiceBar) stackedTypingActions.alpha = 0f
        pillContainer.scaleX = 0.97f
        val easing = MarsEasing.STANDARD
        morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MarsMotion.COMPOSER_MORPH_MS
            interpolator = PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                pillContainer.scaleX = 0.97f + 0.03f * p
                val fade = (p * (MarsMotion.COMPOSER_MORPH_MS.toFloat() / MarsMotion.COMPOSER_CROSSFADE_MS.toFloat()))
                    .coerceIn(0f, 1f)
                activeTarget.alpha = fade
                if (!visual.showVoiceBar) stackedTypingActions.alpha = fade
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val contentWidthDp = if (View.MeasureSpec.getMode(widthMeasureSpec) == View.MeasureSpec.UNSPECIFIED) {
            Float.POSITIVE_INFINITY
        } else {
            (View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight -
                pillContainer.paddingLeft - pillContainer.paddingRight) / density
        }
        val stackActions = sizing.elderCare || sizing.stackTypingActions(contentWidthDp, stopGapDp)
        homeThinking.visibility = if (homeVisible && stackActions && state.mode == ComposerMode.TYPING &&
            contentWidthDp >= sizing.touchDp * (if (showEmergencyStop || showStopGeneration) 5 else 4)) View.VISIBLE else View.GONE
        val nextCanFitDictate = contentWidthDp >= sizing.touchDp * 4.5f
        if (canFitDictate != nextCanFitDictate) {
            canFitDictate = nextCanFitDictate
            renderDictationButton()
        }
        if (stackActions != typingStacked) {
            val source = if (stackActions) typingRow else stackedTypingActions
            val target = if (stackActions) stackedTypingActions else typingRow
            for (button in listOf(plusButton, dictateButton, typingStop, trailingButton)) {
                val params = button.layoutParams
                source.removeView(button)
                if (button === plusButton) target.addView(button, 0, params) else target.addView(button, params)
            }
            typingStacked = stackActions
            updateStackedActionsVisibility()
        }
        val stackCaption = sizing.elderCare || stackActions || resources.configuration.fontScale > 1.25f
        if (stackCaption != voiceCaptionStacked) {
            if (stackCaption) {
                voiceRow.removeView(centerVoiceBox)
                voicePanel.addView(centerVoiceBox, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            } else {
                voicePanel.removeView(centerVoiceBox)
                voiceRow.addView(centerVoiceBox, 1, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
            for (button in listOf(muteButton, hangUpButton)) {
                button.layoutParams = if (stackCaption) {
                    LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                } else {
                    LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                }
            }
            voiceCaptionStacked = stackCaption
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun updateStackedActionsVisibility() {
        stackedTypingActions.visibility = if (typingStacked) typingRow.visibility else View.GONE
    }

    private fun postKeypadIme() {
        if (keypadImePending && isAttachedToWindow && hasWindowFocus()) {
            removeCallbacks(showKeypadIme)
            post(showKeypadIme)
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) {
            updateGlow(ComposerMorphMachine.visual(state).showVoiceBar)
        } else {
            stopGlowFrames()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) {
            postKeypadIme()
            updateGlow(ComposerMorphMachine.visual(state).showVoiceBar)
        } else {
            stopGlowFrames()
        }
    }

    private fun cancelKeypadIme() {
        keypadImePending = false
        removeCallbacks(showKeypadIme)
    }

    private fun cancelMorph() {
        morphAnimator?.cancel()
        morphAnimator = null
        pillContainer.scaleX = 1f
        voicePanel.alpha = 1f
        typingRow.alpha = 1f
        stackedTypingActions.alpha = 1f
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateGlow(ComposerMorphMachine.visual(state).showVoiceBar)
    }

    override fun onDetachedFromWindow() {
        cancelKeypadIme()
        cancelMorph()
        stopGlowFrames()
        plusButton.animate().cancel()
        plusButton.rotation = if (plusPanelOpenState) 45f else 0f
        super.onDetachedFromWindow()
    }

    private fun emergencyStopButton(): FrameLayout = FrameLayout(context).apply {
        visibility = View.GONE
        contentDescription = "全局急停"
        isFocusable = true
        setOnClickListener { onEmergencyStopClick?.invoke() }
        addView(ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER))
    }

    private fun actionIcon(resource: Int, description: String, onClick: () -> Unit): ImageView =
        ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER
            setImageResource(resource)
            val minTouch = maxOf(touchTarget, dp(MarsDimens.MIN_TOUCH_TARGET_DP))
            minimumWidth = minTouch
            minimumHeight = minTouch
            contentDescription = description
            isFocusable = true
            pressFeedback()
            setOnClickListener { onClick() }
        }

    private fun isReducedMotion(): Boolean = !ValueAnimator.areAnimatorsEnabled()

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
