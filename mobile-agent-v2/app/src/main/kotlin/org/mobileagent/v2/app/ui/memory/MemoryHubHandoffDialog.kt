package org.mobileagent.v2.app.ui.memory

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.memory.WorkstreamStatus
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.app.ui.widget.MarsSegmentedControlView

internal data class MemoryHubHandoffTargetOption(
    val workstream: WorkstreamState,
    val label: String,
)

internal data class MemoryHubHandoffRenderState(
    val workstreamId: String,
    val workstreamTitle: String,
    val template: MemoryHubHandoffTemplate,
    val markdown: String? = null,
    val blockedReason: String? = null,
    val redactionCount: Int = 0,
    val targets: List<MemoryHubHandoffTargetOption> = emptyList(),
)

internal interface MemoryHubHandoffCallbacks {
    fun onHandoffTargetSelected(workstreamId: String)
    fun onHandoffTemplateSelected(template: MemoryHubHandoffTemplate)
    fun onHandoffCopy()
    fun onHandoffShare()
    fun onHandoffOpenImport()
}

internal class MemoryHubHandoffView(
    context: Context,
    private val palette: MarsPalette,
    private val callbacks: MemoryHubHandoffCallbacks,
) : LinearLayout(context) {
    private val targetLabel = MemoryHubWidgets.label(context, palette, "", 15f, bold = true)
    private val targetHost = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val templateControl = MarsSegmentedControlView(context)
    private val statusLabel = MemoryHubWidgets.label(context, palette, "", 12f)
    private val preview = TextView(context).apply {
        textSize = 13f
        setTextColor(palette.textPrimary)
        setTextIsSelectable(true)
        setPadding(
            MemoryHubWidgets.dp(context, 10), MemoryHubWidgets.dp(context, 8),
            MemoryHubWidgets.dp(context, 10), MemoryHubWidgets.dp(context, 8),
        )
        background = MarsDrawables.roundedRect(
            context, palette.surfaceInput, palette.borderSubtle, MarsShape.TABLE_RADIUS_DP,
        )
    }
    private val copyButton = MemoryHubWidgets.button(context, palette, "一键复制") { callbacks.onHandoffCopy() }
    private val shareButton = MemoryHubWidgets.button(context, palette, "系统分享") { callbacks.onHandoffShare() }
    private val importLink = MemoryHubWidgets.button(context, palette, "导入回流 ›") {
        callbacks.onHandoffOpenImport()
    }

    init {
        orientation = VERTICAL
        setPadding(
            MemoryHubWidgets.dp(context, 4), MemoryHubWidgets.dp(context, 6),
            MemoryHubWidgets.dp(context, 4), MemoryHubWidgets.dp(context, 6),
        )
        addView(targetLabel, LayoutParams(-1, -2))
        addView(MemoryHubWidgets.label(context, palette, "切换转嫁目标", 13f), LayoutParams(-1, -2))
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(targetHost)
        }, LayoutParams(-1, -2))
        addView(MemoryHubWidgets.label(context, palette, "目标模板", 13f), LayoutParams(-1, -2))
        templateControl.applyPalette(palette)
        templateControl.setOptions(MemoryHubHandoffTemplate.values().map { it.label }, 0) { index ->
            callbacks.onHandoffTemplateSelected(MemoryHubHandoffTemplate.values()[index])
        }
        addView(templateControl, LayoutParams(-1, -2))
        addView(statusLabel, LayoutParams(-1, -2))
        addView(ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(preview, LayoutParams(-1, -2))
        }, LayoutParams(-1, MemoryHubWidgets.dp(context, 240)))
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(copyButton, LayoutParams(0, -2, 1f))
            addView(shareButton, LayoutParams(0, -2, 1f))
        }, LayoutParams(-1, -2))
        addView(importLink, LayoutParams(-1, -2))
    }

    fun bind(state: MemoryHubHandoffRenderState) {
        targetLabel.text = "当前任务：${memoryHubHandoffTargetLabel(state.workstreamTitle, state.workstreamId)}"
        targetHost.removeAllViews()
        state.targets.forEach { option ->
            val selected = option.workstream.workstreamId == state.workstreamId
            targetHost.addView(
                MemoryHubWidgets.button(context, palette, "${option.workstream.title} · ${option.label}", selected = selected) {
                    callbacks.onHandoffTargetSelected(option.workstream.workstreamId)
                },
            )
        }
        templateControl.select(state.template.ordinal)
        val budget = MemoryHubUiPolicy.handoffBudget(state.template)
        statusLabel.text = when {
            state.blockedReason != null -> "预算上限 $budget 字 · 已拦截：${state.blockedReason}"
            else -> "预算上限 $budget 字 · 已脱敏 ${state.redactionCount} 处 · 只读预览"
        }
        preview.text = state.blockedReason?.let { "无法生成转嫁文档：$it" }
            ?: state.markdown.orEmpty().ifBlank { "暂无可转嫁的任务内容" }
    }
}

internal fun memoryHubHandoffTargetOptions(
    sessionBoundWorkstreamId: String?,
    workstreams: List<WorkstreamState>,
    temporarySnapshot: WorkstreamState?,
): List<MemoryHubHandoffTargetOption> {
    val options = LinkedHashMap<String, MemoryHubHandoffTargetOption>()
    val boundId = sessionBoundWorkstreamId?.trim()?.takeIf(String::isNotEmpty)
    if (boundId != null) {
        val bound = workstreams.firstOrNull { it.workstreamId == boundId }
            ?: temporarySnapshot?.takeIf { it.workstreamId == boundId }
        if (bound != null) {
            options[bound.workstreamId] = MemoryHubHandoffTargetOption(bound, "当前任务")
        }
    }
    MemoryHubUiPolicy.workstreamsForDisplay(workstreams).forEach { state ->
        if (!options.containsKey(state.workstreamId)) {
            val label = if (state.pinned && state.status == WorkstreamStatus.ACTIVE) {
                "置顶活跃"
            } else {
                when (state.status) {
                    WorkstreamStatus.ACTIVE -> "进行中"
                    WorkstreamStatus.PAUSED -> "已暂停"
                    WorkstreamStatus.DONE -> "已完成"
                    WorkstreamStatus.ARCHIVED -> "已归档"
                }
            }
            options[state.workstreamId] = MemoryHubHandoffTargetOption(state, label)
        }
    }
    temporarySnapshot?.let { state ->
        options.putIfAbsent(state.workstreamId, MemoryHubHandoffTargetOption(state, "当前会话临时快照"))
    }
    return options.values.toList()
}
internal data class MemoryHubImportRenderState(
    val step: MemoryHubImportStep,
    val rawText: String = "",
    val diff: MemoryHubImportDiff? = null,
    val candidates: List<WorkstreamState> = emptyList(),
    val resultMessage: String? = null,
)

internal interface MemoryHubImportCallbacks {
    fun onImportReadClipboard()
    fun onImportParse(raw: String)
    fun onImportBindingChanged(binding: MemoryHubImportBinding, targetId: String)
    fun onImportConfirm()
    fun onImportBackToPaste()
    fun onImportFinish()
}

internal class MemoryHubImportView(
    context: Context,
    private val palette: MarsPalette,
    private val callbacks: MemoryHubImportCallbacks,
) : LinearLayout(context) {
    private val stepLabel = MemoryHubWidgets.label(context, palette, "", 16f, bold = true)
    private val pasteHost = LinearLayout(context).apply { orientation = VERTICAL }
    private val rawInput = MemoryHubWidgets.editText(context, palette, "粘贴外部 HANDOFF.md 或四行回传内容", multiline = true).apply {
        minLines = 6
        gravity = Gravity.TOP or Gravity.START
    }
    private val previewHost = LinearLayout(context).apply {
        orientation = VERTICAL
        visibility = View.GONE
    }
    private val bindingHost = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val candidateHost = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val targetInput = MemoryHubWidgets.editText(context, palette, "目标任务 ID")
    private val diffText = MemoryHubWidgets.label(context, palette, "", 14f)
    private val confirmHost = LinearLayout(context).apply {
        orientation = VERTICAL
        visibility = View.GONE
    }
    private val confirmResult = MemoryHubWidgets.label(context, palette, "", 15f)
    private var bindingChoice: MemoryHubImportBinding? = null
    private var targetId: String = ""
    private val bindButton = MemoryHubWidgets.button(context, palette, "绑定已有任务") {
        bindingChoice = MemoryHubImportBinding.BIND_EXISTING
        val candidate = lastCandidates.firstOrNull()?.workstreamId ?: targetId
        callbacks.onImportBindingChanged(MemoryHubImportBinding.BIND_EXISTING, candidate)
    }
    private val createButton = MemoryHubWidgets.button(context, palette, "新建任务") {
        bindingChoice = MemoryHubImportBinding.CREATE_NEW
        val candidate = targetId.ifBlank { "ws-import-" + System.currentTimeMillis().toString().takeLast(6) }
        callbacks.onImportBindingChanged(MemoryHubImportBinding.CREATE_NEW, candidate)
    }
    private val updatePreviewButton = MemoryHubWidgets.button(context, palette, "更新预览") {
        val binding = bindingChoice ?: MemoryHubImportBinding.CREATE_NEW
        callbacks.onImportBindingChanged(binding, targetInput.text?.toString()?.trim().orEmpty())
    }
    private val backButton = MemoryHubWidgets.button(context, palette, "返回修改") { callbacks.onImportBackToPaste() }
    private val confirmButton = MemoryHubWidgets.button(context, palette, "确认记账") { callbacks.onImportConfirm() }
    private val finishButton = MemoryHubWidgets.button(context, palette, "完成") { callbacks.onImportFinish() }
    private var lastCandidates: List<WorkstreamState> = emptyList()

    init {
        orientation = VERTICAL
        setPadding(
            MemoryHubWidgets.dp(context, 4), MemoryHubWidgets.dp(context, 6),
            MemoryHubWidgets.dp(context, 4), MemoryHubWidgets.dp(context, 6),
        )
        addView(stepLabel, LayoutParams(-1, -2))
        val pasteButtons = LinearLayout(context).apply {
            orientation = HORIZONTAL
            val buttonGap = MemoryHubWidgets.dp(context, 8)
            addView(
                MemoryHubWidgets.button(context, palette, "读取剪贴板") { callbacks.onImportReadClipboard() },
                LayoutParams(0, -2, 1f).apply { marginEnd = buttonGap / 2 },
            )
            addView(
                MemoryHubWidgets.button(context, palette, "解析预览") {
                    callbacks.onImportParse(rawInput.text?.toString().orEmpty())
                },
                LayoutParams(0, -2, 1f).apply { marginStart = buttonGap / 2 },
            )
        }
        pasteHost.addView(rawInput, LayoutParams(-1, -2))
        pasteHost.addView(
            MemoryHubWidgets.label(context, palette, "第一步：粘贴或读取剪贴板。预览阶段不会写入任何账本，也不会修改 SOUL.md。", 12f),
            LayoutParams(-1, -2),
        )
        pasteHost.addView(pasteButtons, LayoutParams(-1, -2).apply { topMargin = MemoryHubWidgets.dp(context, 6) })
        addView(pasteHost, LayoutParams(-1, -2))

        previewHost.addView(MemoryHubWidgets.label(context, palette, "归属选择", 13f), LayoutParams(-1, -2))
        bindingHost.addView(bindButton, LayoutParams(0, -2, 1f))
        bindingHost.addView(createButton, LayoutParams(0, -2, 1f))
        previewHost.addView(bindingHost, LayoutParams(-1, -2))
        previewHost.addView(MemoryHubWidgets.label(context, palette, "已有任务（点选绑定）", 12f), LayoutParams(-1, -2))
        previewHost.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(candidateHost)
        }, LayoutParams(-1, -2))
        previewHost.addView(targetInput, LayoutParams(-1, -2))
        previewHost.addView(updatePreviewButton, LayoutParams(-1, -2))
        previewHost.addView(diffText, LayoutParams(-1, -2))
        previewHost.addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(backButton, LayoutParams(0, -2, 1f))
            addView(confirmButton, LayoutParams(0, -2, 1f))
        }, LayoutParams(-1, -2))
        addView(previewHost, LayoutParams(-1, -2))

        confirmHost.addView(confirmResult, LayoutParams(-1, -2))
        confirmHost.addView(finishButton, LayoutParams(-1, -2))
        addView(confirmHost, LayoutParams(-1, -2))
    }

    fun bind(state: MemoryHubImportRenderState) {
        stepLabel.text = when (state.step) {
            MemoryHubImportStep.PASTE -> "导入外部回流 · 1 / 3 粘贴或读取"
            MemoryHubImportStep.PREVIEW -> "导入外部回流 · 2 / 3 确认 Diff 与归属"
            MemoryHubImportStep.CONFIRM -> "导入外部回流 · 3 / 3 已确认记账"
        }
        pasteHost.visibility = if (state.step == MemoryHubImportStep.PASTE) View.VISIBLE else View.GONE
        previewHost.visibility = if (state.step == MemoryHubImportStep.PREVIEW) View.VISIBLE else View.GONE
        confirmHost.visibility = if (state.step == MemoryHubImportStep.CONFIRM) View.VISIBLE else View.GONE
        if (state.step == MemoryHubImportStep.PASTE) {
            if (rawInput.text?.toString() != state.rawText) rawInput.setText(state.rawText)
        }
        if (state.step == MemoryHubImportStep.PREVIEW) bindPreview(state)
        if (state.step == MemoryHubImportStep.CONFIRM) {
            confirmResult.text = state.resultMessage ?: "回流已记账。"
        }
    }

    private fun bindPreview(state: MemoryHubImportRenderState) {
        val diff = state.diff
        lastCandidates = state.candidates
        bindingChoice = diff?.binding ?: bindingChoice
        bindButton.isSelected = bindingChoice == MemoryHubImportBinding.BIND_EXISTING
        createButton.isSelected = bindingChoice == MemoryHubImportBinding.CREATE_NEW
        bindButton.background = MarsDrawables.matteCapsule(
            context,
            if (bindButton.isSelected) palette.primaryActionFill else palette.surfaceContainer,
            palette.borderSubtle,
        )
        createButton.background = MarsDrawables.matteCapsule(
            context,
            if (createButton.isSelected) palette.primaryActionFill else palette.surfaceContainer,
            palette.borderSubtle,
        )
        val target = diff?.targetWorkstreamId.orEmpty()
        if (targetInput.text?.toString() != target) targetInput.setText(target)
        targetId = target
        candidateHost.removeAllViews()
        lastCandidates.forEach { candidate ->
            candidateHost.addView(
                MemoryHubWidgets.button(context, palette, "${candidate.title} · ${candidate.workstreamId}") {
                    bindingChoice = MemoryHubImportBinding.BIND_EXISTING
                    callbacks.onImportBindingChanged(MemoryHubImportBinding.BIND_EXISTING, candidate.workstreamId)
                },
            )
        }
        diffText.text = formatDiff(diff)
        val confirmEnabled = diff?.canApply == true && diff.parseRejectedReason == null
        confirmButton.isEnabled = confirmEnabled
        confirmButton.alpha = 1f
        confirmButton.setTextColor(if (confirmEnabled) palette.textPrimary else palette.disabledText)
        confirmButton.background = MarsDrawables.matteCapsule(
            context,
            if (confirmEnabled) palette.surfaceContainer else palette.disabledFill,
            if (confirmEnabled) palette.borderSubtle else palette.disabledBorder,
            0.85f,
        )
    }

    private fun formatDiff(diff: MemoryHubImportDiff?): String {
        if (diff == null) return "没有可预览的回流。"
        if (diff.parseRejectedReason != null) {
            return "无法解析回传内容：${diff.parseRejectedReason}\n请返回修改后重试。"
        }
        val lines = mutableListOf<String>()
        lines += "来源工作流：${diff.sourceWorkstreamId.ifBlank { "（未声明）" }}"
        val ownership = when (diff.binding) {
            MemoryHubImportBinding.BIND_EXISTING -> "绑定已有任务"
            MemoryHubImportBinding.CREATE_NEW -> "新建任务"
            null -> "未选择（请显式绑定已有任务或新建）"
        }
        lines += "归属目标：${diff.targetWorkstreamId.ifBlank { "（请选择或新建）" }} · $ownership"
        lines += "任务状态：${diff.status?.name ?: "保持不变"}"
        lines += "当前坐标：${diff.checkpoint.before.ifBlank { "（空）" }} → ${diff.checkpoint.after.ifBlank { "（保持原值）" }}"
        lines += "下一步：${diff.nextAction.before.ifBlank { "（空）" }} → ${diff.nextAction.after.ifBlank { "（保持原值）" }}"
        lines += "新增约束：${diff.newConstraints.ifBlank { "（无）" }}"
        lines += "经验：可入库 ${diff.acceptedLessonCount} 条 · 拦截 ${diff.blockedLessonCount} 条"
        diff.lessons.forEach { lesson ->
            val status = if (lesson.accepted) "✓ 可入库" else "✕ 拦截：${lesson.rejectionReason.orEmpty()}"
            lines += "  [$status] ${lesson.trigger}：${lesson.pitfall} → ${lesson.resolution}"
        }
        lines += if (diff.canApply) "归属校验通过，需要确认后才会记账。" else "归属校验未通过：请先选择已有任务，或确认新建任务 ID。"
        lines += "声明：本次回流只更新任务账本与经验库，不会修改 SOUL.md。"
        return lines.joinToString("\n")
    }
}

internal class MemoryHubHandoffDialog(
    context: Context,
    palette: MarsPalette,
    callbacks: MemoryHubHandoffCallbacks,
) {
    val content = MemoryHubHandoffView(context, palette, callbacks)

    fun bind(state: MemoryHubHandoffRenderState) = content.bind(state)
}
