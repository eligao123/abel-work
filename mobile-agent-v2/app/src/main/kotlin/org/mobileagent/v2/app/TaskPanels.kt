package org.mobileagent.v2.app

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import java.lang.ref.WeakReference
import java.text.DateFormat
import java.util.Date

class TaskPanels(
    private val activity: Activity,
    private val onStart: (String, Boolean) -> Unit,
    private val onStop: () -> Unit,
    private val onReset: () -> Unit,
    private val onReplayAsync: ((String) -> Unit) -> Unit,
    private val onLoadAuditSessionsAsync: ((Result<List<AuditLogStore.Session>>) -> Unit) -> Unit,
    private val onLoadAuditStepsAsync: (String, (Result<List<AuditLogStore.Record>>) -> Unit) -> Unit,
    private val initialGoalDraft: String = "",
    private val onGoalDraftChanged: (String) -> Unit = {},
) {
    private var palette: MarsPalette = MarsThemeController(activity).palette(activity.resources.configuration)
    private val timeline = column()
    private val planCard = column().apply { visibility = View.GONE }
    private val loopControls = column().apply { visibility = View.GONE }
    private val interventionControls = column().apply { visibility = View.GONE }
    private var interventionCountdown: Mode1InterventionCountdownView? = null
    private var checkoutSummaryView: TextView? = null
    private var chatRoot: View? = null
    private var auditRoot: View? = null
    private var goalInput: EditText? = null
    private var boundaryLabel: TextView? = null
    private var loopWarningLabel: TextView? = null
    private var chatFooter: LinearLayout? = null
    private var auditFeedback: TextView? = null
    private val sourceRadios = mutableListOf<RadioButton>()
    private val styledButtons = mutableListOf<Button>()
    private val auditSessions = column()
    private val budgetBars = mutableListOf<Pair<TextView, ProgressBar>>()
    private var expandedSession: String? = null
    private var auditLoadGeneration = 0L

    fun chat(): View {
        val body = column()
        body.addView(heading("任务目标"))
        val goal = EditText(activity).apply {
            hint = "例如：打开设置查看关于手机"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 3
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            background = MarsLegacyPanelStyler.inputBackground(activity, palette)
            if (initialGoalDraft.isNotEmpty()) {
                setText(initialGoalDraft)
                setSelection(initialGoalDraft.length)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    onGoalDraftChanged(s?.toString().orEmpty())
                }
            })
        }
        goalInput = goal
        body.addView(goal)
        val sources = RadioGroup(activity).apply { orientation = RadioGroup.HORIZONTAL }
        sourceRadios.clear()
        fun source(name: String) = RadioButton(activity).apply {
            id = View.generateViewId()
            text = name
            setTextColor(palette.textPrimary)
            sources.addView(this)
            sourceRadios += this
            styleRadio(this)
        }
        val desktop = source("从桌面开始")
        val sandbox = source("从靶场开始")
        sources.check(desktop.id)
        body.addView(sources)
        boundaryLabel = label("安全边界：外部应用窗口无法核验 FLAG_SECURE 时，Mode 1 默认拦截 L2 高危动作。", 12f).apply {
            setTextColor(palette.inkWarning)
        }
        body.addView(boundaryLabel)
        val commands = LinearLayout(activity)
        commands.addView(button("启动任务", Role.PRIMARY_ACTION) {
            val task = goal.text.toString().trim()
            if (task.isEmpty()) goal.error = "请输入任务目标" else onStart(task, sandbox.isChecked)
        }, share())
        commands.addView(button("急停", Role.DANGER_ACTION, onStop), share())
        commands.addView(button("重置急停", Role.SECONDARY_ACTION, onReset), share())
        body.addView(commands)
        body.addView(planCard)
        body.addView(loopControls)
        body.addView(heading("任务时间轴"))
        body.addView(timeline)
        clearTimeline()
        val page = column()
        chatRoot = page
        page.addView(ScrollView(activity).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val footer = column()
        chatFooter = footer
        footer.background = MarsDrawables.roundedRect(activity, palette.surfaceElevated, palette.borderSubtle, 10)
        footer.setPadding(dp(8), dp(4), dp(8), dp(4))
        listOf("单任务 Token", "单任务步数", "当日 Token", "当日步数").forEach { name ->
            val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            val meter = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progressTintList = ColorStateList.valueOf(palette.accentSuccess)
                contentDescription = name
            }
            val value = label("$name   ·   —", 12f)
            row.addView(value, LinearLayout.LayoutParams(0, -2, 1.35f))
            row.addView(meter, LinearLayout.LayoutParams(0, dp(8), 1f))
            footer.addView(row)
            budgetBars.add(value to meter)
        }
        page.addView(footer)
        return page
    }

    internal fun showInterventionFeedback(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    fun showEvent(message: String) = showEvent(message, interventionTimedOut = false, elderCare = false)

    internal fun showEvent(message: String, interventionTimedOut: Boolean, elderCare: Boolean) {
        if (timeline.tag == "empty") timeline.removeAllViews()
        timeline.tag = null
        val semantic = when {
            interventionTimedOut -> MarsSemantic.WARNING
            listOf("熔断", "拦截", "拒", "失败", "HALTED", "BLOCKED", "ABORTED").any { it in message } -> MarsSemantic.DANGER
            "审批" in message || "L2" in message -> MarsSemantic.WARNING
            "慢脑" in message -> MarsSemantic.ACCENT
            else -> MarsSemantic.SUCCESS
        }
        val card = label(message, if (interventionTimedOut && elderCare) 23f else 14f).apply {
            tag = semantic
            styleEventCard(this, semantic)
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        timeline.addView(card, 0, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        while (timeline.childCount > MAX_TIMELINE_CARDS) {
            timeline.removeViewAt(timeline.childCount - 1)
        }
    }

    private fun styleEventCard(card: TextView, semantic: MarsSemantic) {
        card.setTextColor(palette.ink(semantic))
        card.background = MarsDrawables.roundedRect(activity, palette.surfaceElevated, palette.borderSubtle, 5)
    }

    fun clearTimeline() {
        clearPlan()
        clearLoopPause()
        clearIntervention()
        timeline.removeAllViews()
        timeline.tag = "empty"
        timeline.addView(label("尚未启动任务").apply { setTextColor(palette.textSecondary) })
    }

    fun showPlan(plan: Mode1TaskPlan) {
        clearPlan()
        planCard.tag = plan
        val cardPalette = palette
        planCard.setPadding(dp(10), dp(8), dp(10), dp(8))
        planCard.background = MarsDrawables.roundedRect(activity, cardPalette.bgSurface, cardPalette.borderSubtle, 6)
        planCard.addView(label("任务理解与执行计划", 15f).apply {
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(cardPalette.inkPrimary)
        })
        planCard.addView(label(plan.understoodGoal, 14f).apply {
            setTextColor(cardPalette.textPrimary)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        })
        for (step in plan.steps) {
            val (icon, color) = when (step.status) {
                Mode1PlanStepStatus.DONE -> "✓" to cardPalette.inkSuccess
                Mode1PlanStepStatus.IN_PROGRESS -> "▶" to cardPalette.inkPrimary
                Mode1PlanStepStatus.PENDING -> "○" to cardPalette.textSecondary
                Mode1PlanStepStatus.SKIPPED -> "–" to cardPalette.inkWarning
            }
            val appSuffix = step.targetApp?.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
            val noteSuffix = step.note?.takeIf { it.isNotBlank() }?.let { "\n   备注：$it" }.orEmpty()
            val row = label("$icon ${step.index}. ${step.title}$appSuffix$noteSuffix", 13f).apply {
                setTextColor(color)
                if (step.status == Mode1PlanStepStatus.IN_PROGRESS) {
                    setTypeface(typeface, Typeface.BOLD)
                }
            }
            planCard.addView(row)
        }
        planCard.visibility = View.VISIBLE
    }

    fun clearPlan() {
        planCard.tag = null
        planCard.visibility = View.GONE
        planCard.removeAllViews()
        planCard.background = null
        planCard.setPadding(0, 0, 0, 0)
    }

    fun showLoopPause(pause: TaskLoopPause, onChoice: (TaskLoopDecision) -> Unit, elderCare: Boolean = false) {
        clearLoopPause()
        loopWarningLabel = label(pause.message, 14f).apply {
            setTextColor(palette.inkWarning)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        loopControls.addView(loopWarningLabel)
        val buttons = LinearLayout(activity)
        buttons.addView(button("继续尝试", Role.PRIMARY_ACTION) { onChoice(TaskLoopDecision.CONTINUE) }, share())
        buttons.addView(button("结束任务", Role.DANGER_ACTION) { onChoice(TaskLoopDecision.END) }, share())
        if (elderCare) {
            for (i in 0 until buttons.childCount) {
                (buttons.getChildAt(i) as Button).apply {
                    minHeight = dp(52)
                    textSize = 23f
                }
            }
        }
        MarsLegacyPanelStyler.apply(buttons, palette)
        loopControls.addView(buttons)
        loopControls.visibility = View.VISIBLE
    }

    fun clearLoopPause() {
        loopWarningLabel = null
        loopControls.visibility = View.GONE
        loopControls.removeAllViews()
    }

    private fun showCheckoutSummary(summary: String) {
        val view = label(summary, 17f).apply {
            text = highlightedCheckoutText(summary, palette)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        checkoutSummaryView = view
        interventionControls.addView(view)
    }

    internal fun showIntervention(
        pending: Mode1InterventionPrompt,
        onOpenTargetApp: () -> Unit,
        onDecision: (Mode1InterventionDecision) -> Unit,
        checkoutAcknowledged: Boolean = false,
    ): View {
        clearIntervention()
        interventionControls.setPadding(dp(10), dp(8), dp(10), dp(8))
        val countdown = Mode1InterventionCountdown.forPrompt(pending)?.let {
            Mode1InterventionCountdownView(activity, pending, it, palette, 14f)
        }
        interventionCountdown = countdown
        when (val request = pending.request) {
            is Mode1InterventionRequest.Clarification -> {
                interventionControls.addView(label("需要您的确认（第 ${request.step} 步）", 15f).apply {
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.inkPrimary)
                })
                countdown?.let { interventionControls.addView(it) }
                interventionControls.addView(label(request.question, 14f).apply {
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                })
                interventionControls.addView(label(request.budgetSummary, 12f).apply {
                    setTextColor(palette.textSecondary)
                    MarsLegacyPanelStyler.mark(this, MarsLegacyPanelStyler.Role.SECONDARY_TEXT)
                })
                for (option in request.options) {
                    interventionControls.addView(button(option, Role.SECONDARY_ACTION) {
                        onDecision(Mode1InterventionDecision.ClarificationAnswer(option))
                    })
                }
                val freeReply = EditText(activity).apply {
                    hint = "或输入您的自定义回复"
                    contentDescription = "自定义回复输入框"
                    inputType = InputType.TYPE_CLASS_TEXT
                    imeOptions = EditorInfo.IME_ACTION_SEND
                    setSingleLine()
                    minimumHeight = dp(48)
                    setTextColor(palette.textPrimary)
                    setHintTextColor(palette.textHint)
                    background = MarsLegacyPanelStyler.inputBackground(activity, palette)
                }
                val submitFreeReply = {
                    val reply = freeReply.text.toString().trim()
                    if (reply.isEmpty()) {
                        freeReply.error = "请填写或选择一个选项"
                    } else {
                        onDecision(Mode1InterventionDecision.ClarificationAnswer(reply))
                    }
                }
                freeReply.setOnEditorActionListener { _, actionId, event ->
                    val isSend = actionId == EditorInfo.IME_ACTION_SEND ||
                        actionId == EditorInfo.IME_ACTION_DONE ||
                        (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                    if (isSend) {
                        submitFreeReply()
                        true
                    } else {
                        false
                    }
                }
                interventionControls.addView(freeReply)
                val actions = column()
                actions.addView(button("提交回复", Role.PRIMARY_ACTION) {
                    submitFreeReply()
                })
                actions.addView(interventionEndButton(onDecision))
                interventionControls.addView(actions)
                if (request.options.isNotEmpty()) {
                    interventionControls.isFocusable = true
                    interventionControls.isFocusableInTouchMode = true
                    interventionControls.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
                    freeReply.clearFocus()
                    interventionControls.requestFocus()
                    interventionControls.post {
                        activity.getSystemService(InputMethodManager::class.java)
                            ?.hideSoftInputFromWindow(
                                interventionControls.windowToken ?: activity.window?.decorView?.windowToken,
                                0,
                            )
                    }
                }
            }
            is Mode1InterventionRequest.PaymentAuthHandoff -> {
                request.checkoutSummary?.let(::showCheckoutSummary)
                interventionControls.addView(label("请本人完成支付/认证（第 ${request.step} 步）", 15f).apply {
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.inkWarning)
                })
                countdown?.let { interventionControls.addView(it) }
                interventionControls.addView(
                    label(
                        "目标应用：${request.targetPackage}\n${request.reasonSummary}\n待确认动作：${request.actionSummary}\n${request.budgetSummary}",
                        14f,
                    ).apply {
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    },
                )
                val needsReview = request.checkoutSummary != null && !checkoutAcknowledged
                interventionControls.addView(
                    button(if (needsReview) ALLOW_ORDER else "去目标 App 完成验证", Role.PRIMARY_ACTION, onOpenTargetApp)
                        .apply { if (needsReview) markCheckoutConfirm(this) },
                )
                val resumeRow = column()
                resumeRow.addView(button("已完成验证，继续检查", Role.PRIMARY_ACTION) {
                    onDecision(Mode1InterventionDecision.AuthDoneResume)
                })
                resumeRow.addView(button("已完成支付，结束任务", Role.DANGER_ACTION) {
                    onDecision(Mode1InterventionDecision.AuthDoneFinish)
                })
                if (!needsReview) interventionControls.addView(resumeRow)
                interventionControls.addView(interventionEndButton(onDecision))
            }
            is Mode1InterventionRequest.CheckoutReview -> {
                showCheckoutSummary(request.summary)
                countdown?.let { interventionControls.addView(it) }
                interventionControls.addView(button(ALLOW_ORDER, Role.PRIMARY_ACTION) {
                    onDecision(Mode1InterventionDecision.ClarificationAnswer(ALLOW_ORDER))
                }.apply { markCheckoutConfirm(this) })
                interventionControls.addView(interventionEndButton(onDecision))
            }
        }
        interventionControls.visibility = View.VISIBLE
        applyPalette(palette)
        return interventionControls
    }

    private fun markCheckoutConfirm(button: Button) {
        MarsLegacyPanelStyler.mark(button, Role.PRIMARY_ACTION)
        button.isSelected = true
        styleTaskButton(button)
    }

    private fun interventionEndButton(onDecision: (Mode1InterventionDecision) -> Unit) =
        button("结束任务", Role.DANGER_ACTION) { onDecision(Mode1InterventionDecision.Cancel) }

    fun applyPalette(next: MarsPalette) {
        val paletteChanged = next != palette
        palette = next
        if (paletteChanged) {
            restylePageContent()
            for (index in 0 until timeline.childCount) {
                val card = timeline.getChildAt(index) as? TextView ?: continue
                val semantic = card.tag as? MarsSemantic
                if (semantic != null) styleEventCard(card, semantic)
                else card.setTextColor(next.textSecondary)
            }
            (planCard.tag as? Mode1TaskPlan)?.let(::showPlan)
        }
        if (interventionControls.visibility != View.VISIBLE) return
        MarsLegacyPanelStyler.apply(interventionControls, next)
        interventionControls.background = MarsLegacyPanelStyler.rounded(activity, next.bgSurface, next.borderSubtle, 12)
        checkoutSummaryView?.apply {
            if (paletteChanged) text = highlightedCheckoutText(text.toString(), next)
            setTextColor(next.textPrimary)
            background = MarsLegacyPanelStyler.rounded(activity, next.surfaceElevated, next.accentWarning, 14, 1.25f)
        }
        interventionCountdown?.applyPalette(next)
    }

    internal fun applyInterventionPalette(next: MarsPalette) = applyPalette(next)

    private fun restylePageContent() {
        val skip = setOf<View>(timeline, planCard, loopControls)
        chatRoot?.let { restyleGenericText(it, skip) }
        auditRoot?.let { restyleGenericText(it, emptySet()) }
        goalInput?.let { input ->
            input.setTextColor(palette.textPrimary)
            input.setHintTextColor(palette.textHint)
            input.background = MarsLegacyPanelStyler.inputBackground(activity, palette)
        }
        sourceRadios.forEach(::styleRadio)
        boundaryLabel?.setTextColor(palette.inkWarning)
        loopWarningLabel?.setTextColor(palette.inkWarning)
        chatFooter?.background = MarsDrawables.roundedRect(activity, palette.surfaceElevated, palette.borderSubtle, 10)
        budgetBars.forEach { (text, meter) ->
            text.setTextColor(palette.textPrimary)
            meter.progressTintList = ColorStateList.valueOf(
                if (meter.max > 0 && meter.progress >= meter.max) palette.accentDanger else palette.accentSuccess,
            )
        }
        styledButtons.forEach(::styleTaskButton)
        auditFeedback?.setTextColor(palette.textPrimary)
    }

    private fun restyleGenericText(view: View, skip: Set<View>) {
        if (view in skip) return
        when (view) {
            is RadioButton, is Button, is EditText -> return
            is TextView -> view.setTextColor(palette.textPrimary)
        }
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) restyleGenericText(view.getChildAt(index), skip)
        }
    }

    private fun styleRadio(radio: RadioButton) {
        radio.setTextColor(palette.textPrimary)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        radio.buttonTintList = ColorStateList(states, intArrayOf(palette.accentPrimary, palette.textHint))
    }

    private fun styleTaskButton(button: Button) {
        val role = button.getTag(R.id.mars_panel_role) as? Role ?: Role.SECONDARY_ACTION
        val fill: Int
        val stroke: Int
        val ink: Int
        if (!button.isEnabled) {
            fill = palette.disabledFill
            stroke = palette.disabledBorder
            ink = palette.disabledText
        } else if (role == Role.DANGER_ACTION) {
            fill = palette.badgeContainer(MarsSemantic.DANGER)
            stroke = palette.accentDanger
            ink = palette.inkDanger
        } else if (role == Role.PRIMARY_ACTION && button.isSelected) {
            fill = palette.accentPrimary
            stroke = palette.accentPrimary
            ink = palette.onFill
        } else if (role == Role.PRIMARY_ACTION) {
            fill = palette.primaryActionFill
            stroke = palette.borderSubtle
            ink = palette.textPrimary
        } else {
            fill = palette.surfaceContainer
            stroke = palette.borderSubtle
            ink = palette.textPrimary
        }
        button.alpha = 1f
        button.backgroundTintList = null
        button.background = MarsLegacyPanelStyler.ripple(
            palette, MarsLegacyPanelStyler.rounded(activity, fill, stroke, 12),
        )
        button.setTextColor(ink)
        if (role == Role.DANGER_ACTION || role == Role.PRIMARY_ACTION) {
            button.setTypeface(button.typeface, Typeface.BOLD)
        }
    }

    fun clearIntervention() {
        interventionCountdown?.dispose()
        interventionCountdown = null
        checkoutSummaryView = null
        interventionControls.visibility = View.GONE
        interventionControls.removeAllViews()
        interventionControls.background = null
        interventionControls.setPadding(0, 0, 0, 0)
    }

    fun refreshBudget(settings: EncryptedConfigStore.CloudSettings, snapshot: BudgetAndUsageGuard.BudgetSnapshot) {
        val totals = listOf(snapshot.taskTokens to settings.perTaskTokenBudget.toLong(), snapshot.taskSteps to settings.taskStepLimit,
            snapshot.dailyTokens to settings.dailyTokenLimit, snapshot.dailySteps to settings.dailyStepLimit)
        budgetBars.zip(totals).forEach { (views, amounts) ->
            val (text, meter) = views
            val (used, limit) = amounts
            text.text = "${meter.contentDescription}   $used / $limit"
            text.setTextColor(palette.textPrimary)
            meter.progress = if (limit == 0L) meter.max else (used.toDouble() / limit * meter.max).toInt().coerceIn(0, meter.max)
            meter.progressTintList = ColorStateList.valueOf(if (used >= limit) palette.accentDanger else palette.accentSuccess)
        }
    }

    fun auditPage(): View {
        val page = column()
        auditRoot = page
        val feedback = label("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        auditFeedback = feedback
        page.addView(button("测试重放最近 L2 令牌", Role.SECONDARY_ACTION) {
            feedback.text = "正在校验最近 L2 令牌…"
            onReplayAsync { result -> feedback.text = result }
        })
        page.addView(feedback)
        page.addView(ScrollView(activity).apply { addView(auditSessions) }, LinearLayout.LayoutParams(-1, 0, 1f))
        auditSessions.addView(label("正在加载审计记录…"))
        return page
    }

    fun refreshAudit() {
        val generation = ++auditLoadGeneration
        auditSessions.removeAllViews()
        auditSessions.addView(label("正在加载审计记录…"))
        onLoadAuditSessionsAsync { result ->
            if (generation != auditLoadGeneration) return@onLoadAuditSessionsAsync
            auditSessions.removeAllViews()
            val sessions = result.getOrElse {
                auditSessions.addView(label("读取审计记录失败"))
                return@onLoadAuditSessionsAsync
            }
            if (sessions.isEmpty()) {
                auditSessions.addView(label("尚无任务审计记录"))
                return@onLoadAuditSessionsAsync
            }
            val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
            sessions.forEach { session ->
                val expanded = expandedSession == session.sessionId
                val detailsContainer = column()
                val row = button(buildString {
                    append(date.format(Date(session.timestampMs))).append("  ·  ").append(session.status)
                    append("\n").append(session.packageName.ifBlank { "等待采集" }).append("  ·  ").append(session.steps).append(" 步")
                    append(if (expanded) "   ▴" else "   ▾")
                }, Role.SECONDARY_ACTION) {
                    expandedSession = if (expandedSession == session.sessionId) null else session.sessionId
                    refreshAudit()
                }
                row.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                auditSessions.addView(row)
                auditSessions.addView(detailsContainer)
                if (expanded) {
                    detailsContainer.addView(label("会话  ${session.sessionId}", 13f))
                    session.summary?.let { detailsContainer.addView(label(it)) }
                    detailsContainer.addView(label("正在加载步骤明细…", 13f))
                    onLoadAuditStepsAsync(session.sessionId) { stepsResult ->
                        if (generation != auditLoadGeneration || expandedSession != session.sessionId) {
                            return@onLoadAuditStepsAsync
                        }
                        detailsContainer.removeAllViews()
                        detailsContainer.addView(label("会话  ${session.sessionId}", 13f))
                        session.summary?.let { detailsContainer.addView(label(it)) }
                        val steps = stepsResult.getOrElse {
                            detailsContainer.addView(label("读取步骤明细失败", 13f))
                            return@onLoadAuditStepsAsync
                        }
                        steps.forEach { step ->
                            val record = buildString {
                                append("步骤 ${step.step}  ·  ${date.format(Date(step.timestampMs))}\n${step.packageName}")
                                append("\n原文 ${step.rawBytes} B  →  脱水 ${step.dehydratedBytes} B")
                                append("\nGate 1  ${step.gate1Status}  ·  ${step.gate1Ms} ms  ·  0 Token")
                                if (step.slowBrainCalled || step.promptTokens != null || step.completionTokens != null) {
                                    if (!step.slowBrainCalled) append("\n慢脑  未调用")
                                    append("\n慢脑  输入 ${step.promptTokens ?: "未知"} / 输出 ${step.completionTokens ?: "未知"} Token")
                                } else append("\n慢脑  未调用")
                                append("\nGate 2  ${step.gate2Status ?: "未执行"}")
                                step.riskLevel?.let { append("  ·  ").append(it.name) }
                                step.actionId?.let { append("\nactionId  ").append(it) }
                                step.actionSpecHash?.let { append("\nactionSpecHash  ").append(it) }
                                step.attestationTier?.let { append("\n签名密钥  ").append(it) }
                                step.ledgerState?.let { append("\n校验账本  ").append(it.name) }
                                step.actionSummary?.let { action ->
                                    if (step.detail?.startsWith("EXECUTED · $action") != true && step.detail != action) {
                                        append("\n动作  ").append(action)
                                    }
                                }
                                step.detail?.let { append('\n').append(it) }
                            }
                            detailsContainer.addView(label(record, 14f).apply {
                                setPadding(dp(10), dp(8), dp(6), dp(8))
                                setTextIsSelectable(true)
                            })
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val MAX_TIMELINE_CARDS = 100
    }


    private fun label(value: String, size: Float = 15f) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(palette.textPrimary)
        setPadding(dp(2), dp(2), dp(2), dp(2))
    }

    private fun heading(value: String) = label(value, 18f).apply {
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(8), 0, dp(5))
    }

    private fun button(title: String, role: Role = Role.SECONDARY_ACTION, action: () -> Unit) = Button(activity).apply {
        text = title
        isAllCaps = false
        minHeight = dp(48)
        MarsLegacyPanelStyler.mark(this, role)
        styledButtons += this
        styleTaskButton(this)
        setOnClickListener { action() }
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun share() = LinearLayout.LayoutParams(0, -2, 1f)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
}

internal class Mode1InterventionCountdownView(
    context: Context,
    private val prompt: Mode1InterventionPrompt,
    val countdown: Mode1InterventionCountdown,
    private var palette: MarsPalette,
    sizeSp: Float,
) : TextView(context) {
    private val main = Handler(Looper.getMainLooper())
    private val lifecycle = (context as? LifecycleOwner)?.lifecycle
    private val tick = Runnable { refresh() }
    private val lifecycleObserver = LifecycleEventObserver { _, _ -> refresh() }
    private var aggregatedVisible = false
    private var disposed = false

    init {
        textSize = sizeSp
        val view = WeakReference(this)
        val handler = main
        prompt.decision.whenComplete { _, _ ->
            if (Looper.myLooper() == handler.looper) view.get()?.dispose()
            else handler.post { view.get()?.dispose() }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!disposed) lifecycle?.addObserver(lifecycleObserver)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        aggregatedVisible = isVisible
        refresh()
    }

    override fun onDetachedFromWindow() {
        aggregatedVisible = false
        lifecycle?.removeObserver(lifecycleObserver)
        main.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    fun applyPalette(value: MarsPalette) {
        palette = value
        refresh()
    }

    fun dispose() {
        disposed = true
        lifecycle?.removeObserver(lifecycleObserver)
        main.removeCallbacks(tick)
    }

    private fun refresh() {
        main.removeCallbacks(tick)
        if (disposed || prompt.decision.isDone || EmergencyStopBus.GLOBAL.isKilled() ||
            !isAttachedToWindow || !aggregatedVisible ||
            lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == false
        ) return
        val status = countdown.status()
        if (text.toString() != status.text) text = status.text
        val ink = when (status.emphasis) {
            Mode1InterventionCountdown.Emphasis.NORMAL -> palette.textSecondary
            Mode1InterventionCountdown.Emphasis.WARNING -> palette.inkWarning
            Mode1InterventionCountdown.Emphasis.DANGER -> palette.inkDanger
        }
        if (currentTextColor != ink) setTextColor(ink)
        if (status.remainingSeconds > 0) main.postDelayed(tick, 1_000L)
    }
}
