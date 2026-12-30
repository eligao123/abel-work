package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.provider.Settings
import android.text.InputFilter
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.teaching.GuiTeachingBlock
import org.mobileagent.v2.app.teaching.GuiTeachingPlaybook
import org.mobileagent.v2.app.teaching.GuiTeachingRecorder
import org.mobileagent.v2.app.teaching.GuiTeachingSafety
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsType

internal class GuiTeachingPanel(
    context: Context,
    private val palette: MarsPalette,
    elderCare: Boolean,
    private val recorder: GuiTeachingRecorder,
    onStart: (String) -> Unit,
    onSave: () -> Unit,
    onRetry: () -> Unit,
    private val onDelete: (GuiTeachingPlaybook) -> Unit,
    onClear: () -> Unit,
) : LinearLayout(context) {
    private val statusLabel = label(MarsType.BODY_SP, Role.SECONDARY_TEXT).apply { minHeight = context.dp(64) }
    private val reviewSteps = label(MarsType.BODY_SP, Role.PRIMARY_TEXT)
    private val reviewHint = label(MarsType.CAPTION_SP, Role.SECONDARY_TEXT)
    private val goal = EditText(context).apply {
        hint = "任务名称，例如：打开应用里的收藏列表"
        setSingleLine()
        minHeight = context.dp(48)
        filters = arrayOf(InputFilter.LengthFilter(GuiTeachingSafety.META_CHARS))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    }
    private val start = button("开始示教", Role.PRIMARY_ACTION) { onStart(goal.text.toString()) }
    private val finish = button("结束录制并检查", Role.PRIMARY_ACTION) { recorder.finish(); refreshOverlay() }
    private val save = button("完成保存", Role.PRIMARY_ACTION, onSave)
    private val cancel = button("取消示教", Role.SECONDARY_ACTION) { recorder.abort(); refreshOverlay() }
    private val items = LinearLayout(context).apply { orientation = VERTICAL }
    private val retry = button("重新加载", Role.SECONDARY_ACTION, onRetry)
    private val clear = button("清空示教流程", Role.DANGER_ACTION, onClear)
    private var busy = true
    private var playbooks: List<GuiTeachingPlaybook>? = null
    private var loadFailed = false
    private var previousStatus: GuiTeachingRecorder.Status? = null
    private val statusRefresh = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            if (previousStatus != recorder.status()) showStatus()
            postDelayed(this, 750L)
        }
    }

    init {
        orientation = VERTICAL
        isFocusableInTouchMode = true
        val margin = context.dp(16)
        setPadding(margin, margin, margin, margin)
        val matte = MarsMatteSurfacePolicy.resolve(
            palette,
            reducedMotion = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f,
            elderCare = elderCare,
        )
        background = InsetDrawable(GradientDrawable().apply {
            setColor(matte.surfaceColor)
            setStroke((matte.strokeWidthDp * resources.displayMetrics.density).toInt().coerceAtLeast(1), matte.borderColor)
            cornerRadius = context.dp(MarsShape.CARD_RADIUS_DP).toFloat()
        }, 0)
        addView(statusLabel)
        addView(goal)
        addView(reviewSteps, spacedRow())
        addView(reviewHint, spacedRow())
        listOf(start, finish, save, cancel).forEach { addView(it, spacedRow()) }
        addView(label(MarsType.TITLE_SP, Role.PRIMARY_TEXT).apply {
            text = "已保存流程"
            setTypeface(typeface, Typeface.BOLD)
        }, spacedRow())
        addView(items)
        addView(retry, spacedRow())
        addView(clear, spacedRow())
        renderList()
        showStatus()
    }

    fun setBusy(value: Boolean) {
        busy = value
        renderList()
        showStatus()
    }

    fun bind(playbooks: List<GuiTeachingPlaybook>?) {
        this.playbooks = playbooks
        loadFailed = playbooks == null
        setBusy(false)
    }

    private fun refreshOverlay() {
        org.mobileagent.v2.app.Mode1AccessibilityService.current?.refreshTeaching()
        showStatus()
    }

    fun showStatus() {
        val status = recorder.status()
        previousStatus = status
        statusLabel.text = status.block?.message ?: when (status.phase) {
            GuiTeachingRecorder.Phase.IDLE -> "填写任务名称后开始。示教只保留操作特征，输入值会替换为槽位。"
            GuiTeachingRecorder.Phase.RECORDING -> "录制中 · ${status.steps} 步\n切换到目标应用手动操作，再回到此处结束。"
            GuiTeachingRecorder.Phase.REVIEW_READY -> "${status.appPackage} · ${status.steps} 步\n确认后保存，或取消清除。"
        }
        statusLabel.setTextColor(when (status.block) {
            GuiTeachingBlock.SENSITIVE, GuiTeachingBlock.TAINT, GuiTeachingBlock.STOPPED -> palette.inkDanger
            null -> palette.textSecondary
            else -> palette.inkWarning
        })
        val phase = status.phase
        val reviewing = phase == GuiTeachingRecorder.Phase.REVIEW_READY
        reviewSteps.visibility = visible(reviewing)
        reviewSteps.text = if (reviewing) {
            recorder.recentStepSummaries(GuiTeachingSafety.MAX_STEPS)
                .mapIndexed { index, step -> "${index + 1}. $step" }.joinToString("\n")
        } else ""
        reviewHint.visibility = visible(reviewing && status.reviewHint != null)
        reviewHint.text = status.reviewHint.orEmpty()
        reviewHint.setTextColor(palette.inkWarning)
        goal.visibility = visible(phase == GuiTeachingRecorder.Phase.IDLE)
        start.visibility = goal.visibility
        finish.visibility = visible(phase == GuiTeachingRecorder.Phase.RECORDING)
        save.visibility = visible(reviewing)
        cancel.visibility = visible(phase != GuiTeachingRecorder.Phase.IDLE)
        listOf(goal, start, finish, save).forEach { it.isEnabled = !busy }
    }

    private fun renderList() {
        items.removeAllViews()
        val rows = playbooks.orEmpty()
        retry.visibility = visible(loadFailed && !busy)
        clear.visibility = visible(rows.isNotEmpty())
        clear.isEnabled = !busy
        when {
            busy -> items.addView(label(MarsType.BODY_SP, Role.SECONDARY_TEXT).apply { text = "正在读取或更新流程…" })
            loadFailed -> items.addView(label(MarsType.BODY_SP, Role.DANGER_TEXT).apply { text = "无法读取示教流程。" })
            rows.isEmpty() -> items.addView(label(MarsType.BODY_SP, Role.SECONDARY_TEXT).apply { text = "暂无流程。开始示教以添加。" })
            else -> rows.forEach { playbook ->
                items.addView(LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(label(MarsType.TITLE_SP, Role.PRIMARY_TEXT).apply {
                        text = playbook.draft.title
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setTypeface(typeface, Typeface.BOLD)
                    })
                    addView(label(MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
                        text = "${playbook.draft.appPackage} · ${playbook.draft.steps.size} 步"
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(button("删除", Role.SECONDARY_ACTION) { onDelete(playbook) }.apply {
                        contentDescription = "删除示教流程 ${playbook.draft.title}"
                    })
                }, spacedRow())
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
        post(statusRefresh)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(statusRefresh)
        super.onDetachedFromWindow()
    }

    private fun label(size: Float, role: Role) = TextView(context).apply {
        textSize = size
        fontFeatureSettings = MarsType.TABULAR_NUMS
        MarsLegacyPanelStyler.mark(this, role)
        MarsLegacyPanelStyler.apply(this, palette)
    }

    private fun button(title: String, role: Role, action: () -> Unit) = Button(context).apply {
        text = title
        minHeight = context.dp(48)
        minWidth = context.dp(48)
        setOnClickListener { action() }
        MarsLegacyPanelStyler.mark(this, role)
        MarsLegacyPanelStyler.apply(this, palette)
    }

    private fun spacedRow() = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        topMargin = context.dp(8)
    }

    private fun visible(show: Boolean) = if (show) View.VISIBLE else View.GONE
}
