package org.mobileagent.v2.app.ui.widget

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.InputType
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import org.mobileagent.v2.app.MainActivity
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.app.TaskRuntime
import org.mobileagent.v2.app.teaching.GuiTeachingOverlaySnapshot
import org.mobileagent.v2.app.teaching.GuiTeachingRecorder
import org.mobileagent.v2.app.teaching.GuiTeachingOverlayPolicy
import org.mobileagent.v2.app.screen.ScreenFollowUpKind
import org.mobileagent.v2.app.screen.ScreenFollowUpAction
import org.mobileagent.v2.app.screen.EdgeScreenAnalysisCompleted
import org.mobileagent.v2.app.screen.EdgeScreenAnalysisController
import org.mobileagent.v2.app.screen.ScreenCaptureMode
import org.mobileagent.v2.app.screen.ScreenshotOutcome
import org.mobileagent.v2.app.ui.edge.EdgeAction
import org.mobileagent.v2.app.ui.edge.EdgeActivity
import org.mobileagent.v2.app.ui.edge.EdgeAnalysisPhase
import org.mobileagent.v2.app.ui.edge.EdgeDock
import org.mobileagent.v2.app.ui.edge.EdgeEffect
import org.mobileagent.v2.app.ui.edge.EdgeGestureSignal
import org.mobileagent.v2.app.ui.edge.EdgeGestureTracker
import org.mobileagent.v2.app.ui.edge.EdgeHandleStepFormatter
import org.mobileagent.v2.app.ui.edge.EdgePanelChromePolicy
import org.mobileagent.v2.app.ui.edge.EdgePanelConfig
import org.mobileagent.v2.app.ui.edge.EdgePanelEntrySpec
import org.mobileagent.v2.app.ui.edge.EdgePanelRender
import org.mobileagent.v2.app.ui.edge.EdgePanelSpec
import org.mobileagent.v2.app.ui.edge.EdgePanelStateMachine
import org.mobileagent.v2.app.ui.edge.EdgeScreen
import org.mobileagent.v2.app.ui.edge.EdgeSide
import org.mobileagent.v2.app.ui.edge.EdgeSnapGeometry
import org.mobileagent.v2.app.ui.edge.EdgeTaskInputLayoutSpec
import org.mobileagent.v2.app.ui.edge.EdgeTaskInputPolicy
import org.mobileagent.v2.app.ui.edge.EdgeTaskEndState
import org.mobileagent.v2.app.ui.edge.EdgeVisual
import org.mobileagent.v2.app.ui.edge.EdgeVoiceEstopIndicator
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsEstopTokens
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.timeline.CornerRadii
import org.mobileagent.v2.app.voice.VoiceEstopBadgeState
import org.mobileagent.v2.kernel.Gate1TaintScanner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Optional bridge used when [MarsEdgePanelOverlayView] is hosted inside a compact [android.view.WindowManager]
 * overlay window rather than a full-screen Activity root container. Keeps the overlay window shrunk to the
 * handle or expanded capsule bounds so underlying apps receive normal touches and system back gestures.
 */
interface EdgeOverlayWindowAdapter {
    fun screenMetrics(): EdgeScreen?
    fun currentWindowOrigin(): Pair<Float, Float>
    fun updateWindow(
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
        watchOutsideTouch: Boolean,
        focusable: Boolean = false,
    )
}

/**
 * One UI–style free-drag + magnetic snap + mirrored expansion Edge Panel host view (Section 4.1).
 *
 * Can be mounted either inside an Activity root FrameLayout or inside a WindowManager overlay container
 * (via [overlayWindowAdapter]); all geometry, gesture disambiguation, and auto-collapse timing live in
 * pure-Kotlin models.
 */
class MarsEdgePanelOverlayView(
    context: Context,
    initialDock: EdgeDock? = null,
    private val overlayWindowAdapter: EdgeOverlayWindowAdapter? = null,
    private val currentTaskId: () -> String? = { null },
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val machine = EdgePanelStateMachine(
        initialDock = initialDock ?: EdgeDock.decode(prefs.getString(KEY_DOCK, null)),
    )
    private val gestureTracker = EdgeGestureTracker(density) { machine.dock.side }
    private var currentActivity = EdgeActivity.IDLE
    private var activityAllowsAtmospherePulse = false

    private val handleTouchBox = FrameLayout(context)
    private val handleBar = HandlePillView(context)
    private val expandedCapsule = object : LinearLayout(context) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE) {
                handleEffects(machine.onInteraction(SystemClock.uptimeMillis()))
            }
            return super.dispatchTouchEvent(ev)
        }
    }
    private val expandedScroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        visibility = View.GONE
        setOnTouchListener { _, event ->
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                handleEffects(machine.onInteraction(SystemClock.uptimeMillis()))
            }
            false
        }
    }
    private val orbitBadge = HorizonMiniOrbitBadgeView(context)
    private val actionButtons = LinkedHashMap<EdgeAction, TextView>()
    private val taskInput = EditText(context).apply {
        hint = EdgeTaskInputLayoutSpec.HINT_ZH
        minLines = EdgeTaskInputLayoutSpec.MIN_LINES
        maxLines = EdgeTaskInputLayoutSpec.MAX_LINES
        setSingleLine(false)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        imeOptions = EditorInfo.IME_ACTION_SEND
        setHorizontallyScrolling(false)
        isVerticalScrollBarEnabled = EdgeTaskInputLayoutSpec.VERTICAL_SCROLL
        gravity = Gravity.TOP or Gravity.START
        textSize = MarsType.BODY_SP
        minHeight = dp(EdgePanelSpec.EXPANDED_ITEM_DP)
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }
    private val taskSend = TextView(context)
    private val taskCancel = TextView(context)
    private val taskActionRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
    }
    private val taskInputRow = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    private val orderStatusLabel = TextView(context).apply {
        textSize = MarsType.CAPTION_SP
        visibility = View.GONE
        setPadding(dp(12), dp(6), dp(12), dp(6))
    }
    private val analyzeScreenButton = TextView(context)
    private val stitchToggle = android.widget.CheckBox(context).apply {
        text = "多图对比"
        fontFeatureSettings = MarsType.TABULAR_NUMS
        minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        textSize = MarsType.CAPTION_SP
    }
    private val resultOverlay by lazy {
        MarsScreenAnalysisResultOverlay(context).apply {
            onFollowUp = ::followUp
            onCopySummary = {
                runCatching { org.mobileagent.v2.app.TaskRuntime.get(context.applicationContext).submitLatestTrajectoryFeedback(org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType.COPY_OR_HANDOFF) }
                handleEffects(machine.onAnalysisCopyTapped())
            }
            onSendToMainChat = {
                runCatching { org.mobileagent.v2.app.TaskRuntime.get(context.applicationContext).submitLatestTrajectoryFeedback(org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType.COPY_OR_HANDOFF) }
                handleEffects(machine.onAnalysisSendToChatTapped())
                syncVisuals(animateExpand = false)
            }
            onDismissed = {
                handleEffects(machine.onAnalysisDismissed())
                syncVisuals(animateExpand = false)
            }
        }
    }
    private val analysisController by lazy {
        EdgeScreenAnalysisController.createDefault(
            context = context,
            withOverlayHiddenForScreenshot = ::runWithOverlaysHiddenForScreenshot,
            deliverResult = ::onScreenAnalysisCompleted,
            isCancelled = { org.mobileagent.v2.app.EmergencyStopBus.GLOBAL.isKilled() },
        )
    }

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var elderCare = false
    private var showingExpanded = false
    private var animateNextExpansion = false
    private var orderStepBadge: String? = null
    private var orderAttentionDetail: String? = null
    private var streamingActive = false
    private var voiceEstopState = VoiceEstopBadgeState.DISARMED
    private val syncRunnable = Runnable { syncVisuals(animateExpand = false) }
    private val placeExpandedRunnable = Runnable { placeExpandedCapsule() }
    private var safeTopPx = 0
    private var safeBottomPx = 0
    private var dragOriginLeft = 0f
    private var dragOriginTop = 0f
    private var velocityTracker: VelocityTracker? = null
    private var snapAnimator: ValueAnimator? = null
    private var expandAnimator: ValueAnimator? = null
    private var taskInputActive = false

    private val longPressRunnable = Runnable {
        val signal = gestureTracker.longPressCheck(SystemClock.uptimeMillis()) ?: return@Runnable
        handleEffects(machine.onGesture(signal, SystemClock.uptimeMillis()))
        syncVisuals(animateExpand = false)
    }
    private val autoCollapseRunnable = Runnable {
        handleEffects(machine.onTick(SystemClock.uptimeMillis()))
        syncVisuals(animateExpand = true)
    }

    var onActionSelected: ((EdgeEffect.Perform) -> Unit)? = null
    var onFeedbackCue: ((MarsFeedbackCue) -> Unit)? = null
    var onDockChanged: ((EdgeDock) -> Unit)? = null
    var onOpenMainChatWithContext: ((String) -> Unit)? = null

    val currentDock: EdgeDock get() = machine.dock

    private val teaching = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    init {
        clipChildren = false
        clipToPadding = false

        handleTouchBox.apply {
            contentDescription = "Abel 侧边快捷手柄：点按或向内滑动展开，上下拖动调整位置，按住约 0.4 秒触发紧急停止"
            addView(handleBar, LayoutParams(dp(EdgePanelSpec.DOCKED_W_DP), dp(EdgePanelSpec.DOCKED_H_DP)))
            setOnTouchListener(::onHandleTouch)
            addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    view.systemGestureExclusionRects = listOf(Rect(0, 0, view.width, view.height))
                }
            }
        }
        addView(handleTouchBox, LayoutParams(dp(EdgePanelSpec.HIT_W_DP), dp(EdgePanelSpec.HIT_H_DP)))

        expandedCapsule.apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(EdgePanelSpec.EXPANDED_PADDING_DP)
            setPadding(pad, pad, pad, pad)
            minimumWidth = dp(220)
            visibility = View.VISIBLE
        }
        expandedScroll.addView(expandedCapsule, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ))
        buildExpandedActions()
        addView(expandedScroll, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        applyPalette(palette)
    }

    fun applyPalette(next: MarsPalette, elderCare: Boolean = this.elderCare) {
        palette = next
        orbitBadge.applyPalette(next)
        if (this.elderCare != elderCare) {
            this.elderCare = elderCare
            actionButtons.values.forEach { it.textSize = if (elderCare) 23f else MarsType.CAPTION_SP }
            analyzeScreenButton.textSize = if (elderCare) 20f else MarsType.CAPTION_SP
        }
        bindTeaching(GuiTeachingOverlayPolicy.snapshot(TaskRuntime.get(context.applicationContext).guiTeachingRecorder, 2))
        resultOverlay.applyAppearance(next, elderCare)
        syncVisuals(animateExpand = false)
    }

    fun setActivity(activity: EdgeActivity, voiceLive: Boolean = activity == EdgeActivity.VOICE_LIVE) {
        currentActivity = activity
        activityAllowsAtmospherePulse = activity == EdgeActivity.RUNNING || activity == EdgeActivity.ATTENTION || voiceLive
        machine.onActivity(activity, voiceLive, SystemClock.uptimeMillis())
        if (activity == EdgeActivity.RUNNING || activity == EdgeActivity.ATTENTION) {
            if (machine.render().visual == EdgeVisual.EXPANDED) {
                handleEffects(machine.onGesture(EdgeGestureSignal.Tap, SystemClock.uptimeMillis()))
            }
            setWindowFocusable(false)
        }
        orbitBadge.setDanger(activity == EdgeActivity.HALTED)
        syncVisuals(animateExpand = false)
    }

    fun onTaskEndRejected(taskId: String) {
        machine.onTaskEndRejected(taskId)
        syncVisuals(animateExpand = false)
    }

    fun setConfig(config: EdgePanelConfig) {
        machine.updateConfig(
            config.copy(
                orderStepBadge = orderStepBadge,
                orderAttentionDetail = orderAttentionDetail,
                voiceEstopState = voiceEstopState,
            ),
        )
        syncVisuals(animateExpand = false)
    }

    fun setOrderStatus(stepBadge: String?, attentionDetail: String?) {
        orderStepBadge = stepBadge
        orderAttentionDetail = attentionDetail
        machine.updateOrderStatus(stepBadge, attentionDetail)
        syncVisuals(animateExpand = false)
    }

    fun setStreamingActive(streaming: Boolean) {
        if (streamingActive == streaming) return
        streamingActive = streaming
        syncVisuals(animateExpand = false)
    }

    fun setVoiceEstopState(state: VoiceEstopBadgeState) {
        voiceEstopState = state
        machine.updateVoiceEstopState(state)
        syncVisuals(animateExpand = false)
    }

    /** Collapses expanded capsule / active drag immediately (e.g. after emergency stop or key cancel). */
    fun resetToDockedState() {
        mainHandler.removeCallbacks(longPressRunnable)
        mainHandler.removeCallbacks(autoCollapseRunnable)
        snapAnimator?.removeAllListeners()
        snapAnimator?.cancel()
        expandAnimator?.cancel()
        recycleVelocity()
        gestureTracker.cancel()
        analysisController.cancel()
        resultOverlay.dismissImmediate()
        machine.resetToDocked()
        syncVisuals(animateExpand = false)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val sys = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsets.Type.ime())
            safeTopPx = sys.top
            safeBottomPx = maxOf(sys.bottom, ime.bottom)
        } else {
            @Suppress("DEPRECATION")
            safeTopPx = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            safeBottomPx = insets.systemWindowInsetBottom
        }
        scheduleVisualSync()
        return super.onApplyWindowInsets(insets)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) scheduleVisualSync()
    }

    private fun scheduleVisualSync() {
        removeCallbacks(syncRunnable)
        post(syncRunnable)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Tapping outside the expanded capsule dismisses it cleanly without stealing touches when collapsed.
        if (machine.render().visual == EdgeVisual.EXPANDED &&
            (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_OUTSIDE)
        ) {
            hideTaskInput()
            handleEffects(machine.onGesture(EdgeGestureSignal.Tap, SystemClock.uptimeMillis()))
            syncVisuals(animateExpand = true)
            return true
        }
        return false
    }


    internal fun openReaderPanel(): Boolean {
        if (elderCare || teaching.visibility == View.VISIBLE || !isAttachedToWindow) return false
        if (machine.render().visual != EdgeVisual.EXPANDED) togglePanel()
        return machine.render().visual == EdgeVisual.EXPANDED && analyzeScreenButton.visibility == View.VISIBLE
    }

    internal fun togglePanel(): Boolean {
        if (!isAttachedToWindow || machine.render().visual == EdgeVisual.HIDDEN) return false
        handleEffects(machine.onGesture(EdgeGestureSignal.Tap, SystemClock.uptimeMillis()))
        syncVisuals(animateExpand = false)
        return true
    }

    internal fun bindTeaching(snapshot: GuiTeachingOverlaySnapshot) {
        if (teaching.tag == (snapshot to palette)) return
        teaching.tag = snapshot to palette
        val recording = snapshot.phase == GuiTeachingRecorder.Phase.RECORDING
        teaching.visibility = if (recording) View.VISIBLE else View.GONE
        teaching.removeAllViews()
        if (recording) {
            val recorder = TaskRuntime.get(context.applicationContext).guiTeachingRecorder
            fun line(label: String, color: Int, enabled: Boolean = true, action: (() -> Unit)? = null) {
                teaching.addView(TextView(context).apply {
                    text = label
                    textSize = MarsType.CAPTION_SP
                    fontFeatureSettings = MarsType.TABULAR_NUMS
                    setTextColor(color)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    if (action == null) {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        maxWidth = dp(260)
                    } else {
                        minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                        gravity = Gravity.CENTER
                        isEnabled = enabled
                        alpha = if (enabled) 1f else 0.4f
                        if (enabled) pressFeedback()
                        if (enabled) setOnClickListener {
                            if (recorder.isRecording) action()
                            Mode1AccessibilityService.current?.refreshTeaching()
                        }
                    }
                })
            }
            line("${snapshot.stepCount} / ${snapshot.maxSteps} · ${snapshot.appPackage ?: "等待目标应用"}", palette.textPrimary)
            snapshot.recentSteps.takeLast(2).forEach { line(it, palette.textSecondary) }
            if (isShown) teaching.getChildAt(teaching.childCount - 1).revealChange(compact = true)
            line("撤销上一步", palette.textPrimary, snapshot.canUndo) {
                if (recorder.undoLastStep()) onFeedbackCue?.invoke(MarsFeedbackCue.MICRO_DETENT)
            }
            line("结束并保存", palette.textPrimary, snapshot.canFinish) { recorder.finish() }
            teaching.getChildAt(teaching.childCount - 1).background = MarsDrawables.matteCapsule(
                context, palette.primaryActionFill, palette.borderSubtle,
            )
            line("取消示教", palette.inkDanger) { recorder.abort() }
        }
        if (isAttachedToWindow) scheduleVisualSync()
    }

    private fun buildExpandedActions() {
        expandedCapsule.removeAllViews()
        actionButtons.clear()
        expandedCapsule.addView(teaching)
        expandedCapsule.addView(orbitBadge, LinearLayout.LayoutParams(dp(28), dp(28)).apply { bottomMargin = dp(4) })
        bindTeaching(GuiTeachingOverlayPolicy.snapshot(TaskRuntime.get(context.applicationContext).guiTeachingRecorder, 2))
        expandedCapsule.addView(
            orderStatusLabel,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            },
        )
        taskSend.text = EdgeTaskInputLayoutSpec.SEND_LABEL
        taskCancel.text = EdgeTaskInputLayoutSpec.CANCEL_LABEL
        for (button in listOf(taskSend, taskCancel)) {
            button.gravity = Gravity.CENTER
            button.setSingleLine(true)
            button.minWidth = dp(56)
            button.minHeight = dp(EdgePanelSpec.EXPANDED_ITEM_DP)
            button.setPadding(dp(14), dp(4), dp(14), dp(4))
        }
        taskInput.setOnFocusChangeListener { _, focused -> if (focused) setWindowFocusable(true) }
        taskInput.setOnClickListener { requestTaskInputFocus() }
        taskInput.setOnEditorActionListener { _, actionId, event ->
            val enterDown = event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN && !event.isShiftPressed
            if (actionId == EditorInfo.IME_ACTION_SEND || enterDown) {
                submitTaskInput()
                true
            } else {
                false
            }
        }
        taskSend.setOnClickListener { submitTaskInput() }
        taskCancel.setOnClickListener { hideTaskInput() }
        taskInputRow.addView(
            taskInput,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        taskActionRow.removeAllViews()
        taskActionRow.addView(taskCancel, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        taskActionRow.addView(
            taskSend,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(EdgeTaskInputLayoutSpec.ACTION_GAP_DP)
            },
        )
        taskInputRow.addView(
            taskActionRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(EdgeTaskInputLayoutSpec.ACTION_GAP_DP)
            },
        )
        expandedCapsule.addView(taskInputRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(5)
        })
        bindTaskInputChrome(EdgePanelChromePolicy.resolve(palette))
        EdgePanelSpec.ACTIONS.forEachIndexed { index, action ->
            val btn = TextView(context).apply {
                textSize = MarsType.CAPTION_SP
                minHeight = dp(EdgePanelSpec.EXPANDED_ITEM_DP)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                if (action == EdgeAction.EMERGENCY_STOP) typeface = Typeface.DEFAULT_BOLD
                if (action == EdgeAction.CANCEL_TASK) accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                setOnClickListener {
                    val effects = machine.onActionTapped(action, SystemClock.uptimeMillis())
                    if (effects.isNotEmpty()) {
                        if (effects.any { it is EdgeEffect.Perform }) mainHandler.removeCallbacks(autoCollapseRunnable)
                        handleEffects(effects)
                        syncVisuals(animateExpand = false)
                    }
                }
            }
            actionButtons[action] = btn
            if (action == EdgeAction.DISPATCH_TASK) btn.visibility = if (elderCare) View.GONE else View.VISIBLE
            expandedCapsule.addView(
                btn,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
            if (index == 0) {
                val divider = View(context).apply { tag = TAG_DIVIDER }
                expandedCapsule.addView(
                    divider,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(MarsDimens.BORDER_WIDTH_DP)).apply {
                        topMargin = dp(2)
                        bottomMargin = dp(2)
                    },
                )
                buildScreenAnalysisControls()
            }
        }
    }

    private fun submitTaskInput() {
        val text = taskInput.text?.toString()?.trim().orEmpty()
        val transition = EdgeTaskInputPolicy.submitted(text)
        when {
            elderCare -> hideTaskInput()
            transition == null -> Toast.makeText(context, "请输入任务", Toast.LENGTH_SHORT).show()
            org.mobileagent.v2.kernel.Gate1TaintScanner.containsTaint(text) ->
                Toast.makeText(context, "安全检查已拦截这条任务", Toast.LENGTH_SHORT).show()
            else -> {
                if (transition.clearDraft) taskInput.text?.clear()
                hideTaskInput()
                if (transition.collapsePanel) handleEffects(machine.onTaskInputSubmitted(text))
                syncVisuals(animateExpand = true)
            }
        }
    }

    private fun requestTaskInputFocus() {
        setWindowFocusable(true)
        taskInput.requestFocus()
        mainHandler.post {
            if (!taskInputActive) return@post
            context.getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(taskInput, InputMethodManager.SHOW_IMPLICIT)
            if (expandedScroll.visibility == View.VISIBLE) {
                expandedScroll.post {
                    expandedScroll.smoothScrollTo(0, taskInputRow.top.coerceAtLeast(0))
                }
            }
        }
    }

    private fun bindTaskInputChrome(chrome: org.mobileagent.v2.app.ui.edge.EdgePanelChromePalette) {
        taskInput.background = MarsDrawables.roundedRect(context, chrome.control, chrome.border, 12)
        taskInput.setTextColor(chrome.primaryText)
        taskInput.setHintTextColor(chrome.hintText)
        taskSend.setTextColor(chrome.inverseText)
        taskSend.background = MarsDrawables.roundedRect(
            context,
            fill = chrome.primaryFill,
            stroke = chrome.border,
            radiusDp = MarsShape.CHIP_RADIUS_DP,
        )
        taskCancel.setTextColor(chrome.secondaryText)
        taskCancel.background = null
    }

    private fun buildScreenAnalysisControls() {
        analyzeScreenButton.apply {
            text = "看懂当前页"
            textSize = if (elderCare) 20f else MarsType.CAPTION_SP
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(EdgePanelSpec.EXPANDED_ITEM_DP)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                if (elderCare) {
                    val service = Mode1AccessibilityService.current
                    if (service?.isBound == true) service.pageSafety.inspect()
                    else android.widget.Toast.makeText(context, "请先开启无障碍服务，再查看页面。", android.widget.Toast.LENGTH_LONG).show()
                    togglePanel()
                    return@setOnClickListener
                }
                val effects = machine.onAnalyzeScreenTapped(
                    nowMs = SystemClock.uptimeMillis(),
                    preset = EdgePanelEntrySpec.defaultAnalysisPreset,
                    captureMode = EdgePanelEntrySpec.defaultCaptureMode,
                )
                if (effects.isNotEmpty()) {
                    mainHandler.removeCallbacks(autoCollapseRunnable)
                    hideTaskInput()
                    handleEffects(effects)
                    syncVisuals(animateExpand = true)
                }
            }
        }
        expandedCapsule.addView(
            analyzeScreenButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
                bottomMargin = dp(2)
            },
        )

        expandedCapsule.addView(stitchToggle)
        val divider = View(context).apply { tag = TAG_DIVIDER }
        expandedCapsule.addView(
            divider,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(MarsDimens.BORDER_WIDTH_DP)).apply {
                topMargin = dp(2)
                bottomMargin = dp(2)
            },
        )
    }

    private fun setWindowFocusable(focusable: Boolean) {
        taskInputActive = focusable
        expandedScroll.requestLayout()
        removeCallbacks(placeExpandedRunnable)
        if (isAttachedToWindow && expandedScroll.visibility == View.VISIBLE &&
            machine.render().visual == EdgeVisual.EXPANDED
        ) {
            placeExpandedCapsule()
        }
    }

    private fun hideTaskInput() {
        val transition = EdgeTaskInputPolicy.closed()
        taskInput.clearFocus()
        taskInputActive = false
        context.getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(taskInput.windowToken, 0)
        taskInputRow.visibility = View.GONE
        expandedScroll.scrollTo(0, 0)
        setWindowFocusable(transition.focusable)
    }

    private fun showTaskInput() {
        if (elderCare) return
        val transition = EdgeTaskInputPolicy.opened()
        mainHandler.removeCallbacks(autoCollapseRunnable)
        taskInputRow.visibility = View.VISIBLE
        setWindowFocusable(transition.focusable)
        taskInput.requestFocus()
        mainHandler.post {
            if (!taskInputActive) return@post
            context.getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(taskInput, InputMethodManager.SHOW_IMPLICIT)
            if (expandedScroll.visibility == View.VISIBLE) {
                expandedScroll.post {
                    expandedScroll.smoothScrollTo(0, taskInputRow.top.coerceAtLeast(0))
                }
            }
        }
    }

    private fun onHandleTouch(view: View, event: MotionEvent): Boolean {
        val screen = currentScreen() ?: return false
        val now = SystemClock.uptimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                snapAnimator?.cancel()
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                val origin = overlayWindowAdapter?.currentWindowOrigin() ?: (handleTouchBox.x to handleTouchBox.y)
                dragOriginLeft = origin.first
                dragOriginTop = origin.second
                gestureTracker.down(event.rawX, event.rawY, now)
                mainHandler.removeCallbacks(longPressRunnable)
                mainHandler.postDelayed(longPressRunnable, EdgePanelSpec.LONG_PRESS_DRAG_MS)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val wasDragging = gestureTracker.isDragging
                val signal = gestureTracker.move(event.rawX, event.rawY, now)
                if (signal != null) {
                    mainHandler.removeCallbacks(longPressRunnable)
                    handleEffects(machine.onGesture(signal, now))
                    when (signal) {
                        EdgeGestureSignal.DragStarted -> {
                            val origin = overlayWindowAdapter?.currentWindowOrigin() ?: (handleTouchBox.x to handleTouchBox.y)
                            dragOriginLeft = origin.first
                            dragOriginTop = origin.second
                            syncVisuals(animateExpand = false)
                        }
                        is EdgeGestureSignal.DragMoved -> {
                            val boxW = dp(EdgePanelSpec.HIT_W_DP)
                            val boxH = dp(EdgePanelSpec.HIT_H_DP)
                            val (clampedX, clampedY) = EdgeSnapGeometry.clampDrag(
                                screen = screen,
                                leftPx = dragOriginLeft + signal.dxPx,
                                topPx = dragOriginTop + signal.dyPx,
                                widthPx = boxW,
                                heightPx = boxH,
                            )
                            if (overlayWindowAdapter != null) {
                                handleTouchBox.x = 0f
                                handleTouchBox.y = 0f
                                overlayWindowAdapter.updateWindow(clampedX.toInt(), clampedY.toInt(), boxW, boxH, false)
                            } else {
                                handleTouchBox.x = clampedX
                                handleTouchBox.y = clampedY
                            }
                        }
                        EdgeGestureSignal.InwardSwipe -> syncVisuals(animateExpand = true)
                        else -> if (!wasDragging) syncVisuals(animateExpand = false)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                recycleVelocity()
                val signal = gestureTracker.up(event.rawX, event.rawY, vx)
                if (signal != null) {
                    handleEffects(machine.onGesture(signal, now))
                    when (signal) {
                        EdgeGestureSignal.Tap -> {
                            view.performClick()
                            syncVisuals(animateExpand = true)
                        }
                        is EdgeGestureSignal.DragReleased -> animateSnapToEdge(screen, vx)
                        else -> syncVisuals(animateExpand = false)
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                recycleVelocity()
                gestureTracker.cancel()?.let { handleEffects(machine.onGesture(it, now)) }
                animateSnapToEdge(screen, 0f)
                return true
            }
        }
        return false
    }

    private fun animateSnapToEdge(screen: EdgeScreen, velocityXPxPerS: Float) {
        val boxW = dp(EdgePanelSpec.HIT_W_DP)
        val boxH = dp(EdgePanelSpec.HIT_H_DP)
        val (startX, startY) = overlayWindowAdapter?.currentWindowOrigin() ?: (handleTouchBox.x to handleTouchBox.y)
        val target = EdgeSnapGeometry.snap(
            screen = screen,
            handleLeftPx = startX,
            handleTopPx = startY,
            handleWidthPx = boxW,
            handleHeightPx = boxH,
            velocityXPxPerS = velocityXPxPerS,
        )
        snapAnimator?.cancel()
        if (isReducedMotion()) {
            if (overlayWindowAdapter != null) {
                overlayWindowAdapter.updateWindow(target.xPx, target.yPx, boxW, boxH, false)
            } else {
                handleTouchBox.x = target.xPx.toFloat()
                handleTouchBox.y = target.yPx.toFloat()
            }
            handleEffects(machine.onSnapped(target.dock))
            syncVisuals(animateExpand = false)
            return
        }
        val easing = MarsEasing.DAMPED_SNAP
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MarsMotion.EDGE_SNAP_MS
            interpolator = PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                val curX = startX + (target.xPx - startX) * p
                val curY = startY + (target.yPx - startY) * p
                if (overlayWindowAdapter != null) {
                    overlayWindowAdapter.updateWindow(curX.toInt(), curY.toInt(), boxW, boxH, false)
                } else {
                    handleTouchBox.x = curX
                    handleTouchBox.y = curY
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    handleEffects(machine.onSnapped(target.dock))
                    syncVisuals(animateExpand = false)
                }
            })
            start()
        }
    }

    private fun syncVisuals(animateExpand: Boolean) {
        if (machine.render().visual == EdgeVisual.EXPANDED) machine.updateTask(currentTaskId())
        val render = machine.render()
        val screen = currentScreen()
        bindActionLabelsAndColors(render)

        when (render.visual) {
            EdgeVisual.HIDDEN -> {
                hideTaskInput()
                handleTouchBox.visibility = View.GONE
                hideExpandedCapsule(animate = false)
                overlayWindowAdapter?.updateWindow(0, 0, 0, 0, false)
            }
            EdgeVisual.EXPANDED -> {
                handleTouchBox.visibility = View.GONE
                showExpandedCapsule(animateExpand)
            }
            EdgeVisual.DOCKED, EdgeVisual.BREATHING, EdgeVisual.DRAGGING -> {
                hideExpandedCapsule(animateExpand)
                handleTouchBox.visibility = View.VISIBLE
                val stepTag = EdgeHandleStepFormatter.compactStepTag(render.orderStepBadge)
                val barW = dp(if (stepTag == null) render.widthDp else 20)
                val barH = dp(if (stepTag == null) render.heightDp else maxOf(render.heightDp, 64))
                val lp = handleBar.layoutParams as LayoutParams
                val gravity = Gravity.CENTER_VERTICAL or
                    if (render.dock.side == EdgeSide.RIGHT) Gravity.RIGHT else Gravity.LEFT
                if (lp.width != barW || lp.height != barH || lp.gravity != gravity) {
                    lp.width = barW
                    lp.height = barH
                    lp.gravity = gravity
                    lp.leftMargin = dp(1)
                    lp.rightMargin = dp(1)
                    handleBar.layoutParams = lp
                }
                val halted = render.semantic == MarsSemantic.DANGER
                handleBar.configure(
                    stepTag = stepTag,
                    palette = palette,
                    semantic = render.semantic,
                    baseAlpha = render.idleAlpha,
                    atmospherePulse = !halted && activityAllowsAtmospherePulse && !isReducedMotion() &&
                        (render.breathing || render.analyzingPulse || streamingActive),
                    periodMs = machine.breathingPeriodMs(),
                    indicatorColor = EdgeVoiceEstopIndicator.dotColor(palette, render.voiceEstopState),
                )
                if (render.visual != EdgeVisual.DRAGGING && screen != null && snapAnimator?.isRunning != true) {
                    val boxW = dp(EdgePanelSpec.HIT_W_DP)
                    val boxH = dp(EdgePanelSpec.HIT_H_DP)
                    val dockX = EdgeSnapGeometry.xFor(screen, render.dock.side, boxW)
                    val dockY = EdgeSnapGeometry.topFor(screen, render.dock, boxH)
                    if (overlayWindowAdapter != null) {
                        handleTouchBox.x = 0f
                        handleTouchBox.y = 0f
                        overlayWindowAdapter.updateWindow(dockX, dockY, boxW, boxH, false)
                    } else {
                        handleTouchBox.x = dockX.toFloat()
                        handleTouchBox.y = dockY.toFloat()
                    }
                }
            }
        }
        syncAnalysisOverlay(render)
    }

    private fun syncAnalysisOverlay(render: EdgePanelRender) {
        val state = render.analysisState
        if (state.phase == EdgeAnalysisPhase.RESULT || state.phase == EdgeAnalysisPhase.ERROR) {
            resultOverlay.applyAppearance(palette, elderCare)
            resultOverlay.showOrUpdate(state, render.dock.side)
        } else {
            resultOverlay.dismiss(animate = false)
        }
    }

    private fun showExpandedCapsule(animate: Boolean) {
        val reducedMotion = isReducedMotion()
        val spec = MarsMatteSurfacePolicy.resolve(
            palette, reducedMotion = reducedMotion, elderCare = elderCare, thirdPartyOverlay = true,
        )
        expandedScroll.background = MarsCardDrawable(
            density, spec.surfaceColor, spec.borderColor, railColor = null,
            corners = CornerRadii.all(20), matteSpec = spec,
        )
        expandedScroll.elevation = if (reducedMotion) 0f else dp(6).toFloat()
        for (i in 0 until expandedCapsule.childCount) {
            val child = expandedCapsule.getChildAt(i)
            if (child.tag == TAG_DIVIDER) child.setBackgroundColor(palette.borderSubtle)
        }
        if (!showingExpanded) {
            expandAnimator?.removeAllListeners()
            expandAnimator?.cancel()
            animateNextExpansion = animate
            showingExpanded = true
        }
        expandedScroll.visibility = View.VISIBLE
        expandedScroll.requestLayout()
        orbitBadge.setActive(
            currentActivity != EdgeActivity.IDLE && currentActivity != EdgeActivity.HALTED && !elderCare && !isReducedMotion(),
        )
        removeCallbacks(placeExpandedRunnable)
        post(placeExpandedRunnable)
    }

    private fun placeExpandedCapsule() {
        val render = machine.render()
        if (!isAttachedToWindow || render.visual != EdgeVisual.EXPANDED) return
        val screen = currentScreen() ?: return
        val margin = dp(8)
        val maxWidth = (screen.widthPx - 2 * margin).coerceAtLeast(1)
        val maxHeight = (screen.heightPx - screen.safeTopPx - screen.safeBottomPx - 2 * margin).coerceAtLeast(1)
        expandedScroll.measure(
            MeasureSpec.makeMeasureSpec(maxWidth, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST),
        )
        val capW = expandedScroll.measuredWidth
        val capH = expandedScroll.measuredHeight
        val targetX = if (render.dock.side == EdgeSide.RIGHT) screen.widthPx - capW - margin else margin
        val targetY = EdgeSnapGeometry.expandedTop(screen, render.dock, dp(EdgePanelSpec.HIT_H_DP), capH)
        if (overlayWindowAdapter != null) {
            expandedScroll.x = 0f
            expandedScroll.y = 0f
            overlayWindowAdapter.updateWindow(targetX, targetY, capW, capH, true, taskInputActive)
        } else {
            expandedScroll.x = targetX.toFloat()
            expandedScroll.y = targetY.toFloat()
        }
        expandedScroll.pivotX = if (render.dock.side == EdgeSide.RIGHT) capW.toFloat() else 0f
        expandedScroll.pivotY = capH / 2f

        val animate = animateNextExpansion
        animateNextExpansion = false
        if (!animate && expandAnimator?.isRunning == true) return
        expandAnimator?.cancel()
        if (!animate || isReducedMotion()) {
            expandedScroll.scaleX = 1f
            expandedScroll.scaleY = 1f
            return
        }
        expandedScroll.scaleX = 0.86f
        expandedScroll.scaleY = 0.92f
        val easing = MarsEasing.EMPHASIZED_DECELERATE
        expandAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MarsMotion.EDGE_EXPAND_MS
            interpolator = PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                expandedScroll.scaleX = 0.86f + 0.14f * p
                expandedScroll.scaleY = 0.92f + 0.08f * p
            }
            start()
        }
    }

    private fun hideExpandedCapsule(animate: Boolean) {
        orbitBadge.setActive(false)
        hideTaskInput()
        removeCallbacks(placeExpandedRunnable)
        animateNextExpansion = false
        showingExpanded = false
        if (expandedScroll.visibility != View.VISIBLE) return
        expandAnimator?.cancel()
        if (!animate || isReducedMotion()) {
            expandedScroll.visibility = View.GONE
            return
        }
        val easing = MarsEasing.ACCELERATE_EXIT
        expandAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 120L
            interpolator = PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2)
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                expandedScroll.scaleX = 0.88f + 0.12f * p
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    expandedScroll.visibility = View.GONE
                }
            })
            start()
        }
    }

    private fun bindActionLabelsAndColors(render: EdgePanelRender) {
        val chrome = EdgePanelChromePolicy.resolve(palette)
        bindTaskInputChrome(chrome)
        val alignGravity = if (render.dock.side == EdgeSide.LEFT) {
            Gravity.START or Gravity.CENTER_VERTICAL
        } else {
            Gravity.END or Gravity.CENTER_VERTICAL
        }
        actionButtons.forEach { (action, btn) ->
            btn.gravity = alignGravity
            when (action) {
                EdgeAction.EMERGENCY_STOP -> {
                    val halted = currentActivity == EdgeActivity.HALTED ||
                        org.mobileagent.v2.app.EmergencyStopBus.GLOBAL.isKilled()
                    btn.text = if (halted) "已急停" else "立即急停"
                    btn.typeface = Typeface.DEFAULT_BOLD
                    btn.setTextColor(MarsEstopTokens.onFill(palette))
                    btn.background = MarsDrawables.estopCapsule(context, palette)
                }
                EdgeAction.CANCEL_TASK -> {
                    val state = render.taskEnd
                    val label = if (state.enabled) "× ${state.label}" else state.label
                    if (btn.text != label) btn.text = label
                    if (btn.contentDescription != state.label) btn.contentDescription = state.label
                    btn.isEnabled = state.enabled
                    btn.setTextColor(if (state.enabled) chrome.primaryText else chrome.secondaryText)
                    btn.background = if (state == EdgeTaskEndState.CONFIRM) {
                        MarsDrawables.badge(context, palette, MarsSemantic.DANGER)
                    } else null
                }
                EdgeAction.TOGGLE_VOICE -> {
                    btn.text = if (render.voiceLive) "结束实时语音" else "实时语音"
                    btn.setTextColor(chrome.primaryText)
                    btn.background = null
                }
                EdgeAction.DISPATCH_TASK -> {
                    btn.text = if (machine.render().taskEnd.enabled) "发补充任务" else "发任务"
                    btn.setTextColor(chrome.primaryText)
                    btn.background = null
                    btn.visibility = if (elderCare) View.GONE else View.VISIBLE
                }
                EdgeAction.OPEN_MARS -> {
                    btn.text = "回到对话"
                    btn.setTextColor(chrome.primaryText)
                    btn.background = null
                }
            }
        }
        analyzeScreenButton.gravity = alignGravity
        analyzeScreenButton.minHeight = dp(if (elderCare) 56 else EdgePanelSpec.EXPANDED_ITEM_DP)
        analyzeScreenButton.text = if (elderCare) "看这页靠不靠谱" else if (render.analyzingPulse) "正在看懂当前页…" else "看懂当前页"
        analyzeScreenButton.setTextColor(chrome.primaryText)
        analyzeScreenButton.background = MarsDrawables.roundedRect(
            context,
            fill = chrome.control,
            stroke = chrome.border,
            radiusDp = MarsShape.CHIP_RADIUS_DP,
        )
        val visualMode = render.selectedCaptureMode == ScreenCaptureMode.VISUAL
        val voiceStatus = when (render.voiceEstopState) {
            VoiceEstopBadgeState.ARMED_READY -> "语音急停就绪"
            VoiceEstopBadgeState.DEGRADED_OFFLINE -> "语音急停离线"
            VoiceEstopBadgeState.DISARMED -> null
        }
        val orderDetails = listOfNotNull(
            voiceStatus?.let {
                it to if (render.voiceEstopState == VoiceEstopBadgeState.ARMED_READY) palette.inkSuccess else palette.textHint
            },
            render.orderStepBadge?.takeIf(String::isNotBlank)?.let { it to palette.inkPrimary },
            render.orderAttentionDetail?.takeIf(String::isNotBlank)?.let { it to palette.textPrimary },
        )
        val baseHandleLabel = if (render.analyzingPulse) "Abel 正在分析当前界面" else "Abel"
        handleBar.contentDescription = (listOf(baseHandleLabel) + orderDetails.map { it.first }).joinToString("，")
        orderStatusLabel.visibility = if (orderDetails.isEmpty()) View.GONE else View.VISIBLE
        stitchToggle.setTextColor(chrome.primaryText)
        stitchToggle.buttonTintList = android.content.res.ColorStateList.valueOf(chrome.primaryText)
        stitchToggle.visibility = if (elderCare || teaching.visibility == View.VISIBLE || visualMode) View.GONE else View.VISIBLE
        if (teaching.visibility == View.VISIBLE) {
            orderStatusLabel.visibility = View.GONE
            actionButtons.filterKeys { it != EdgeAction.EMERGENCY_STOP }.values.forEach { it.visibility = View.GONE }
            analyzeScreenButton.visibility = View.GONE
        } else {
            actionButtons.forEach { (action, button) ->
                button.visibility = if (elderCare && action == EdgeAction.DISPATCH_TASK) View.GONE else View.VISIBLE
            }
            analyzeScreenButton.visibility = View.VISIBLE
        }
        if (orderDetails.isEmpty()) return
        orderStatusLabel.background = MarsDrawables.roundedRect(context, chrome.surface, chrome.border, 12)
        orderStatusLabel.text = SpannableStringBuilder().apply {
            for ((line, color) in orderDetails) {
                if (isNotEmpty()) append('\n')
                val start = length
                append(line)
                setSpan(ForegroundColorSpan(color), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (line == render.orderStepBadge) {
                    setSpan(StyleSpan(Typeface.BOLD), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
    }

    private fun handleEffects(effects: List<EdgeEffect>) {
        for (effect in effects) {
            when (effect) {
                is EdgeEffect.Cue -> onFeedbackCue?.invoke(effect.cue)
                is EdgeEffect.PersistDock -> {
                    prefs.edit().putString(KEY_DOCK, effect.dock.encode()).apply()
                    onDockChanged?.invoke(effect.dock)
                }
                is EdgeEffect.Perform -> if (effect.action == EdgeAction.DISPATCH_TASK && effect.text == null) {
                    showTaskInput()
                } else {
                    onActionSelected?.invoke(effect)
                }
                is EdgeEffect.ScheduleCollapse -> {
                    mainHandler.removeCallbacks(autoCollapseRunnable)
                    if (!taskInputActive) {
                        val delay = (effect.atMs - SystemClock.uptimeMillis()).coerceAtLeast(0L)
                        mainHandler.postDelayed(autoCollapseRunnable, delay)
                    }
                }
                is EdgeEffect.StartScreenAnalysis -> {
                    resultOverlay.dismissImmediate()
                    analysisController.startAnalysis(effect.requestId, effect.preset, effect.captureMode,
                        stitch = stitchToggle.visibility == View.VISIBLE && stitchToggle.isChecked)
                }
                EdgeEffect.CancelScreenAnalysis -> {
                    analysisController.cancel()
                    resultOverlay.dismiss(animate = true)
                }
                is EdgeEffect.CopyAnalysisSummary -> {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Abel 界面分析", effect.text))
                    Toast.makeText(context, "已复制分析摘要", Toast.LENGTH_SHORT).show()
                }
                is EdgeEffect.OpenMainChatWithContext -> {
                    resultOverlay.dismissImmediate()
                    openMainChatWithScreenContext(effect.contextText)
                }
            }
        }
    }

    private fun onScreenAnalysisCompleted(completed: EdgeScreenAnalysisCompleted) {
        val active = machine.render().analysisState
        if (!isAttachedToWindow || active.phase != EdgeAnalysisPhase.ANALYZING || active.requestId != completed.requestId) return
        val resultText = when (val result = completed.result) {
            is org.mobileagent.v2.app.screen.ScreenAnalysisResult.Success -> result.summary
            is org.mobileagent.v2.app.screen.ScreenAnalysisResult.Failure -> result.userMessage
            is org.mobileagent.v2.app.screen.ScreenAnalysisResult.ProtectedSkipped -> result.notice
        }
        val outcome = when (completed.result) {
            is org.mobileagent.v2.app.screen.ScreenAnalysisResult.Success ->
                org.mobileagent.v2.app.trajectory.TrajectoryOutcome.CLEAN_COMPLETION
            is org.mobileagent.v2.app.screen.ScreenAnalysisResult.ProtectedSkipped ->
                org.mobileagent.v2.app.trajectory.TrajectoryOutcome.CANCELLED
            is org.mobileagent.v2.app.screen.ScreenAnalysisResult.Failure ->
                org.mobileagent.v2.app.trajectory.TrajectoryOutcome.PROTOCOL_ERROR
        }
        val promptInput = "${completed.preset.labelZh} (${completed.captureMode.name})"
        val protected = completed.result is org.mobileagent.v2.app.screen.ScreenAnalysisResult.ProtectedSkipped
        val passwordField = (completed.representation?.passwordRedactedCount ?: 0) > 0
        runCatching {
            org.mobileagent.v2.app.TaskRuntime.get(context.applicationContext).recordEdgeScreenTrajectory(
                currentTaskId() ?: "edge-screen", promptInput, resultText,
                completed.representation?.pseudoJsx, protected, passwordField,
                outcome = outcome,
            )
        }
        val effects = machine.onScreenAnalysisCompleted(completed)
        if (effects.isNotEmpty()) {
            handleEffects(effects)
            syncVisuals(animateExpand = false)
        }
    }

    private fun followUp(action: ScreenFollowUpAction) {
        val runtime = TaskRuntime.get(context.applicationContext)
        val payload = action.promptOrPayload
        fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        if (payload.isBlank() || Gate1TaintScanner.containsTaint(payload)) return toast("内容不可用，请重新读屏")
        if (action !in machine.render().analysisState.followUps) return
        when (action.kind) {
            ScreenFollowUpKind.COMPARE_PRICES, ScreenFollowUpKind.HANDOFF_TO_CHAT -> {
                openMainChatWithScreenContext(payload)
                handleEffects(machine.onAnalysisDismissed())
                syncVisuals(false)
            }
            ScreenFollowUpKind.COPY_SUMMARY -> {
                context.getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("读屏摘要", payload))
                toast("已复制摘要")
            }
            ScreenFollowUpKind.READ_ALOUD -> if (!runtime.speakOverlayText(payload)) toast("收音中，请稍后再听")
            else -> {
                toast("正在保存…")
                runtime.runChatIo {
                    val saved = runCatching {
                        when (action.kind) {
                            ScreenFollowUpKind.SAVE_LANGUAGE_NOTE -> {
                                val note = payload.substringAfter('：')
                                runtime.languageNoteStore.saveNote(org.mobileagent.v2.app.variant.MarsSeedVariants.FRENCH_TUTOR.memoryNamespace,
                                    "review", note.take(40), note)
                                "已收入法语笔记"
                            }
                            ScreenFollowUpKind.ADD_CALENDAR_REMINDER -> {
                                runtime.knowledgeBase.ingestDocument("读屏待办", payload.substringAfter('：'))
                                "已存入知识库待办，尚未设置系统提醒"
                            }
                            else -> {
                                runtime.knowledgeBase.ingestDocument("读屏摘要", payload)
                                "已存入知识库"
                            }
                        }
                    }.getOrDefault("保存失败，请重试")
                    post { if (isAttachedToWindow) toast(saved) }
                }
            }
        }
    }

    private fun openMainChatWithScreenContext(contextText: String) {
        if (Gate1TaintScanner.containsTaint(contextText)) {
            Toast.makeText(context, "安全检查已拦截异常页面内容", Toast.LENGTH_SHORT).show()
            return
        }
        onOpenMainChatWithContext?.let { callback ->
            callback(contextText)
            return
        }
        val appContext = context.applicationContext
        runCatching {
            val intent = Intent(appContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                putExtra(MainActivity.EXTRA_EDGE_TASK_TEXT, contextText)
            }
            appContext.startActivity(intent)
        }.onFailure {
            Toast.makeText(context, "暂时无法打开 Abel 对话，请手动进入", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Momentarily hides Mars's own overlay views for 1-2 frames ONLY during silent screenshot capture,
     * then restores visibility unconditionally in `finally`.
     */
    private fun runWithOverlaysHiddenForScreenshot(block: () -> ScreenshotOutcome): ScreenshotOutcome {
        if (Looper.myLooper() === Looper.getMainLooper()) {
            val prevVisibility = visibility
            visibility = View.INVISIBLE
            resultOverlay.setTemporarilyHidden(true)
            return try {
                block()
            } finally {
                visibility = prevVisibility
                resultOverlay.setTemporarilyHidden(false)
            }
        }
        val hiddenLatch = CountDownLatch(1)
        var prevVisibility = View.VISIBLE
        mainHandler.post {
            prevVisibility = visibility
            visibility = View.INVISIBLE
            resultOverlay.setTemporarilyHidden(true)
            if (isAttachedToWindow) {
                var remainingFrames = 2
                val frameCallback = object : Choreographer.FrameCallback {
                    override fun doFrame(frameTimeNanos: Long) {
                        if (--remainingFrames <= 0) {
                            hiddenLatch.countDown()
                        } else {
                            Choreographer.getInstance().postFrameCallback(this)
                        }
                    }
                }
                Choreographer.getInstance().postFrameCallback(frameCallback)
            } else {
                hiddenLatch.countDown()
            }
        }
        hiddenLatch.await(80L, TimeUnit.MILLISECONDS)
        return try {
            block()
        } finally {
            mainHandler.post {
                visibility = prevVisibility
                resultOverlay.setTemporarilyHidden(false)
            }
        }
    }

    private fun currentScreen(): EdgeScreen? {
        overlayWindowAdapter?.screenMetrics()?.let { return it }
        val w = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels.takeIf { it > 0 } ?: return null
        val h = height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels.takeIf { it > 0 } ?: return null
        return EdgeScreen(w, h, safeTopPx, safeBottomPx, density)
    }

    private fun recycleVelocity() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    override fun onDetachedFromWindow() {
        hideTaskInput()
        mainHandler.removeCallbacks(autoCollapseRunnable)
        removeCallbacks(placeExpandedRunnable)
        mainHandler.removeCallbacks(longPressRunnable)
        removeCallbacks(syncRunnable)
        snapAnimator?.removeAllListeners()
        snapAnimator?.cancel()
        expandAnimator?.cancel()
        recycleVelocity()
        gestureTracker.cancel()
        analysisController.cancel()
        resultOverlay.dismissImmediate()
        machine.resetToDocked()
        showingExpanded = false
        animateNextExpansion = false
        super.onDetachedFromWindow()
    }

    private fun isReducedMotion(): Boolean =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private class HandlePillView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
            textSize = 10f * density
        }
        private var palette = MarsThemeTokens.EYE_CARE_DARK
        private var stepTag: String? = null
        private var semantic = MarsSemantic.NEUTRAL
        private var baseAlpha = 1f
        private var atmospherePulse = false
        private var periodMs = MarsMotion.BREATHING_PERIOD_MS
        private var startMs = 0L
        private var indicatorColor: Int? = null
        private var halo: Shader? = null

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateHalo()
        }

        fun configure(
            stepTag: String?,
            palette: MarsPalette,
            semantic: MarsSemantic,
            baseAlpha: Float,
            atmospherePulse: Boolean,
            periodMs: Long,
            indicatorColor: Int?,
        ) {
            val gradientChanged = this.palette.atmosphereGradient != palette.atmosphereGradient
            this.stepTag = stepTag
            this.palette = palette
            this.semantic = semantic
            this.baseAlpha = baseAlpha
            this.periodMs = periodMs
            this.indicatorColor = indicatorColor
            if (atmospherePulse && !this.atmospherePulse) startMs = SystemClock.uptimeMillis()
            this.atmospherePulse = atmospherePulse
            if (gradientChanged) updateHalo()
            invalidate()
        }

        private fun updateHalo() {
            halo = if (height > 0) {
                LinearGradient(0f, 0f, 0f, height.toFloat(), palette.atmosphereGradient.toIntArray(), null, Shader.TileMode.CLAMP)
            } else null
        }

        override fun onDraw(canvas: Canvas) {
            if (atmospherePulse && Settings.Global.getFloat(
                    context.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                ) <= 0f
            ) atmospherePulse = false
            val centerX = width / 2f
            val centerY = height / 2f
            val radius = minOf(centerX, centerY)
            val halted = semantic == MarsSemantic.DANGER
            val showBorder = !halted && (stepTag != null || atmospherePulse)
            paint.style = Paint.Style.FILL
            paint.color = when {
                halted -> palette.accentDanger
                showBorder -> palette.bgSurface
                semantic == MarsSemantic.NEUTRAL -> palette.textSecondary
                else -> palette.accent(semantic)
            }
            if (!halted && !showBorder) paint.alpha = (baseAlpha * 255f).toInt()
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, paint)

            if (showBorder) {
                val inset = 0.5f * density
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2 * inset
                paint.color = palette.borderSubtle
                val innerRadius = (radius - inset).coerceAtLeast(0f)
                canvas.drawRoundRect(inset, inset, width - inset, height - inset, innerRadius, innerRadius, paint)
                if (atmospherePulse) {
                    paint.shader = halo
                    paint.alpha = (MarsMotion.breathingAlpha(SystemClock.uptimeMillis() - startMs, periodMs) * 255f).toInt()
                    canvas.drawRoundRect(inset, inset, width - inset, height - inset, innerRadius, innerRadius, paint)
                    paint.shader = null
                }
            }

            stepTag?.let { tag ->
                textPaint.color = if (halted) palette.onFill else palette.textPrimary
                textPaint.textScaleX = 1f
                val available = (width - 4 * density).coerceAtLeast(1f)
                textPaint.textScaleX = (available / textPaint.measureText(tag)).coerceAtMost(1f)
                val baseline = centerY - (textPaint.ascent() + textPaint.descent()) / 2f
                canvas.drawText(tag, centerX, baseline, textPaint)
            }
            indicatorColor?.let {
                paint.style = Paint.Style.FILL
                paint.color = it
                val dotRadius = minOf(2f * density, radius * 0.55f)
                canvas.drawCircle(centerX, height - radius - 4f * density, dotRadius, paint)
            }
            if (atmospherePulse) postInvalidateOnAnimation()
        }
    }

    private companion object {
        const val PREFS_NAME = "mars_edge_panel_prefs"
        const val KEY_DOCK = "edge_dock"
        const val TAG_DIVIDER = "mars_edge_divider"
    }
}
