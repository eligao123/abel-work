package org.mobileagent.v2.app.ui.memory

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.UUID
import org.mobileagent.v2.app.memory.AgentLesson
import org.mobileagent.v2.app.memory.LessonScope
import org.mobileagent.v2.app.memory.WorkstreamDraft
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.memory.WorkstreamStatus
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.MarsDrawables

internal interface MemoryHubWorkstreamCallbacks {
    fun onSaveWorkstream(draft: WorkstreamDraft)
    fun onResumeWorkstream(state: WorkstreamState)
    fun onTogglePinWorkstream(state: WorkstreamState)
    fun onHandoffWorkstream(state: WorkstreamState)
    fun onDeleteWorkstream(state: WorkstreamState)
    fun onDeleteLesson(lessonId: String)
    fun onClearLessons()
}

internal object MemoryHubWidgets {
    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun label(
        context: Context,
        palette: MarsPalette,
        value: String,
        size: Float = 14f,
        bold: Boolean = false,
    ): TextView = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(palette.textPrimary)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(context, 4), 0, dp(context, 4))
    }

    fun button(
        context: Context,
        palette: MarsPalette,
        value: String,
        selected: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = value
        textSize = 14f
        minWidth = dp(context, 48)
        minHeight = dp(context, 48)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(context, 12), 0, dp(context, 12), 0)
        setTextColor(if (selected) palette.inkPrimary else palette.textPrimary)
        val fill = if (selected) palette.primaryActionFill else palette.surfaceContainer
        background = MarsDrawables.matteCapsule(context, fill, palette.borderSubtle, 0.85f)
        setOnClickListener { onClick() }
    }

    fun editText(context: Context, palette: MarsPalette, hintText: String, multiline: Boolean = false): EditText =
        EditText(context).apply {
            hint = hintText
            textSize = 15f
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            if (multiline) {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 2
                gravity = Gravity.TOP or Gravity.START
            } else {
                setSingleLine()
            }
            setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
            background = MarsDrawables.roundedRect(
                context, palette.surfaceInput, palette.borderSubtle, MarsShape.TABLE_RADIUS_DP,
            )
        }

    fun cardBackground(context: Context, palette: MarsPalette): android.graphics.drawable.GradientDrawable {
        val matte = MarsMatteSurfacePolicy.resolve(
            palette,
            reducedMotion = !android.animation.ValueAnimator.areAnimatorsEnabled(),
        )
        return MarsDrawables.roundedRect(context, matte.surfaceColor, matte.borderColor, MarsShape.TABLE_RADIUS_DP)
    }
}

internal class MemoryHubWorkstreamPane(
    context: Context,
    private val palette: MarsPalette,
    private val elderCare: Boolean,
    private val callbacks: MemoryHubWorkstreamCallbacks,
    private val newIdProvider: () -> String = {
        "ws-" + UUID.randomUUID().toString().replace("-", "").take(8)
    },
) : LinearLayout(context) {
    private val listHost = LinearLayout(context).apply { orientation = VERTICAL }
    private val editorHost = LinearLayout(context).apply {
        orientation = VERTICAL
        visibility = View.GONE
    }
    private val titleInput = MemoryHubWidgets.editText(context, palette, "标题（必填）")
    private val checkpointInput = MemoryHubWidgets.editText(context, palette, "当前坐标：现在做到哪了", multiline = true)
    private val nextInput = MemoryHubWidgets.editText(context, palette, "下一步：接下来做什么")
    private val advancedHost = LinearLayout(context).apply {
        orientation = VERTICAL
        visibility = View.GONE
    }
    private val goalInput = MemoryHubWidgets.editText(context, palette, "目标摘要（可选）")
    private val constraintsInput = MemoryHubWidgets.editText(context, palette, "硬性约束（可选）", multiline = true)
    private val namespaceInput = MemoryHubWidgets.editText(context, palette, "记忆命名空间（默认 ns_general）")
    private val advancedToggle = MemoryHubWidgets.button(context, palette, "高级约束（可选）") {
        advancedHost.visibility = if (advancedHost.visibility == View.GONE) View.VISIBLE else View.GONE
    }
    private val saveButton = MemoryHubWidgets.button(context, palette, "保存任务") { submitEditor() }
    private val cancelButton = MemoryHubWidgets.button(context, palette, "取消") {
        editorHost.visibility = View.GONE
    }
    private var editing: WorkstreamState? = null

    init {
        orientation = VERTICAL
        setPadding(0, MemoryHubWidgets.dp(context, 6), 0, MemoryHubWidgets.dp(context, 6))
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                MemoryHubWidgets.label(context, palette, if (elderCare) "任务清单" else "当前任务", 16f, bold = true),
                LayoutParams(0, -2, 1f),
            )
            addView(MemoryHubWidgets.button(context, palette, "新建任务") { openEditor(null) })
        }
        addView(header, LayoutParams(-1, -2))
        addView(listHost, LayoutParams(-1, -2))
        editorHost.addView(MemoryHubWidgets.label(context, palette, "任务标题", 13f))
        editorHost.addView(titleInput, LayoutParams(-1, -2))
        editorHost.addView(MemoryHubWidgets.label(context, palette, "当前坐标", 13f))
        editorHost.addView(checkpointInput, LayoutParams(-1, -2))
        editorHost.addView(MemoryHubWidgets.label(context, palette, "下一步", 13f))
        editorHost.addView(nextInput, LayoutParams(-1, -2))
        editorHost.addView(advancedToggle, LayoutParams(-1, -2))
        advancedHost.addView(MemoryHubWidgets.label(context, palette, "目标摘要", 13f))
        advancedHost.addView(goalInput, LayoutParams(-1, -2))
        advancedHost.addView(MemoryHubWidgets.label(context, palette, "硬性约束", 13f))
        advancedHost.addView(constraintsInput, LayoutParams(-1, -2))
        advancedHost.addView(MemoryHubWidgets.label(context, palette, "记忆命名空间", 13f))
        advancedHost.addView(namespaceInput, LayoutParams(-1, -2))
        editorHost.addView(advancedHost, LayoutParams(-1, -2))
        editorHost.addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(saveButton, LayoutParams(0, -2, 1f))
            addView(cancelButton, LayoutParams(0, -2, 1f))
        }, LayoutParams(-1, -2))
        addView(editorHost, LayoutParams(-1, -2))
    }

    fun bind(states: List<WorkstreamState>) {
        listHost.removeAllViews()
        val ordered = MemoryHubUiPolicy.workstreamsForDisplay(states)
        if (ordered.isEmpty()) {
            listHost.addView(
                MemoryHubWidgets.label(context, palette, "暂无任务，点「新建任务」记下跨对话的目标、坐标和下一步。", 14f),
                LayoutParams(-1, -2),
            )
            return
        }
        ordered.forEach { state ->
            listHost.addView(buildCard(state), LayoutParams(-1, -2).apply {
                topMargin = MemoryHubWidgets.dp(context, 8)
                bottomMargin = MemoryHubWidgets.dp(context, 4)
            })
        }
    }

    private fun buildCard(state: WorkstreamState): View {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(
                MemoryHubWidgets.dp(context, 12), MemoryHubWidgets.dp(context, 10),
                MemoryHubWidgets.dp(context, 12), MemoryHubWidgets.dp(context, 10),
            )
            background = MemoryHubWidgets.cardBackground(context, palette)
            contentDescription = "任务卡片：${state.title}"
        }
        val statusText = when (state.status) {
            WorkstreamStatus.ACTIVE -> "进行中"
            WorkstreamStatus.PAUSED -> "已暂停"
            WorkstreamStatus.DONE -> "已完成"
            WorkstreamStatus.ARCHIVED -> "已归档"
        }
        card.addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                MemoryHubWidgets.label(context, palette, state.title, 16f, bold = true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LayoutParams(0, -2, 1f),
            )
            addView(
                MemoryHubWidgets.label(
                    context, palette,
                    if (state.pinned) "$statusText · 已置顶" else statusText, 12f,
                ),
            )
        }, LayoutParams(-1, -2))
        card.addView(
            MemoryHubWidgets.label(
                context, palette,
                "坐标：" + state.currentCheckpoint.ifBlank { "未填写" }, 14f,
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LayoutParams(-1, -2),
        )
        card.addView(
            MemoryHubWidgets.label(
                context, palette,
                "下一步：" + state.nextAction.ifBlank { "未填写" }, 14f,
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LayoutParams(-1, -2),
        )
        val actionGap = MemoryHubWidgets.dp(context, 6)
        val primaryActions = LinearLayout(context).apply { orientation = HORIZONTAL }
        primaryActions.addView(
            MemoryHubWidgets.button(context, palette, "新对话续接") {
                callbacks.onResumeWorkstream(state)
            },
            LayoutParams(0, -2, 1f).apply { marginEnd = actionGap },
        )
        primaryActions.addView(
            MemoryHubWidgets.button(context, palette, if (state.pinned) "取消置顶" else "置顶") {
                callbacks.onTogglePinWorkstream(state)
            },
            LayoutParams(0, -2, 1f).apply { marginEnd = actionGap },
        )
        primaryActions.addView(
            MemoryHubWidgets.button(context, palette, "转嫁") {
                callbacks.onHandoffWorkstream(state)
            },
            LayoutParams(0, -2, 1f),
        )
        val secondaryActions = LinearLayout(context).apply { orientation = HORIZONTAL }
        secondaryActions.addView(
            MemoryHubWidgets.button(context, palette, "编辑") { openEditor(state) },
            LayoutParams(0, -2, 1f).apply { marginEnd = actionGap },
        )
        secondaryActions.addView(
            MemoryHubWidgets.button(context, palette, "删除") {
                callbacks.onDeleteWorkstream(state)
            },
            LayoutParams(0, -2, 1f),
        )
        card.addView(primaryActions, LayoutParams(-1, -2).apply { topMargin = MemoryHubWidgets.dp(context, 6) })
        card.addView(secondaryActions, LayoutParams(-1, -2).apply { topMargin = actionGap })
        return card
    }

    private fun openEditor(state: WorkstreamState?) {
        editing = state
        titleInput.setText(state?.title.orEmpty())
        checkpointInput.setText(state?.currentCheckpoint.orEmpty())
        nextInput.setText(state?.nextAction.orEmpty())
        goalInput.setText(state?.goalSummary.orEmpty())
        constraintsInput.setText(state?.hardConstraints.orEmpty())
        namespaceInput.setText(state?.memoryNamespace ?: WorkstreamDraft.DEFAULT_MEMORY_NAMESPACE)
        advancedHost.visibility = View.GONE
        editorHost.visibility = View.VISIBLE
    }

    private fun submitEditor() {
        val existing = editing
        val draft = WorkstreamDraft(
            workstreamId = existing?.workstreamId ?: newIdProvider(),
            title = titleInput.text?.toString()?.trim().orEmpty(),
            status = existing?.status ?: WorkstreamStatus.ACTIVE,
            pinned = existing?.pinned ?: false,
            goalSummary = goalInput.text?.toString()?.trim().orEmpty(),
            currentCheckpoint = checkpointInput.text?.toString()?.trim().orEmpty(),
            nextAction = nextInput.text?.toString()?.trim().orEmpty(),
            hardConstraints = constraintsInput.text?.toString()?.trim().orEmpty(),
            memoryNamespace = namespaceInput.text?.toString()?.trim().orEmpty()
                .ifBlank { WorkstreamDraft.DEFAULT_MEMORY_NAMESPACE },
        )
        callbacks.onSaveWorkstream(draft)
        editorHost.visibility = View.GONE
    }
}

internal class MemoryHubLessonsPane(
    context: Context,
    private val palette: MarsPalette,
    private val elderCare: Boolean,
    private val callbacks: MemoryHubWorkstreamCallbacks,
) : LinearLayout(context) {
    private val filterHost = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val bodyHost = LinearLayout(context).apply { orientation = VERTICAL }
    private val notesToggle = MemoryHubWidgets.button(context, palette, "命名空间笔记摘要") {
        notesBody.visibility = if (notesBody.visibility == View.GONE) View.VISIBLE else View.GONE
    }
    private val notesBody = LinearLayout(context).apply {
        orientation = VERTICAL
        visibility = View.GONE
    }
    private var scopeFilter: LessonScope? = null
    private var lastLessons: List<AgentLesson> = emptyList()
    private var lastNotes: List<Pair<String, String>> = emptyList()

    init {
        orientation = VERTICAL
        setPadding(0, MemoryHubWidgets.dp(context, 6), 0, MemoryHubWidgets.dp(context, 6))
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                MemoryHubWidgets.label(
                    context, palette,
                    if (elderCare) "常用经验（精简）" else "自主学习经验", 16f, bold = true,
                ),
                LayoutParams(0, -2, 1f),
            )
            if (!elderCare) {
                addView(MemoryHubWidgets.button(context, palette, "清空") { callbacks.onClearLessons() })
            }
        }
        addView(header, LayoutParams(-1, -2))
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(filterHost)
        }, LayoutParams(-1, -2))
        addView(bodyHost, LayoutParams(-1, -2))
        addView(notesToggle, LayoutParams(-1, -2))
        addView(notesBody, LayoutParams(-1, -2))
    }

    fun bind(lessons: List<AgentLesson>, namespaceNotes: List<Pair<String, String>>) {
        lastLessons = lessons
        lastNotes = namespaceNotes
        renderFilters()
        renderLessons()
        renderNotes()
    }

    private fun renderFilters() {
        filterHost.removeAllViews()
        val scopes = listOf<LessonScope?>(null) + LessonScope.values().toList()
        scopes.forEach { scope ->
            val label = when (scope) {
                null -> "全部"
                LessonScope.CHAT -> "对话"
                LessonScope.WORKSTATION -> "工作站"
                LessonScope.GUI -> "控机"
            }
            filterHost.addView(
                MemoryHubWidgets.button(context, palette, label, selected = scope == scopeFilter) {
                    scopeFilter = scope
                    renderFilters()
                    renderLessons()
                }.apply { setPadding(MemoryHubWidgets.dp(context, 8), 0, MemoryHubWidgets.dp(context, 8), 0) },
            )
        }
    }

    private fun renderLessons() {
        bodyHost.removeAllViews()
        val shown = MemoryHubUiPolicy.lessonsForDisplay(lastLessons, scopeFilter, elderCare)
        if (shown.isEmpty()) {
            bodyHost.addView(MemoryHubWidgets.label(context, palette, "暂无匹配的自主学习经验", 14f))
            return
        }
        if (elderCare) {
            bodyHost.addView(
                MemoryHubWidgets.label(context, palette, "精简显示 · 最多 5 条", 12f),
                LayoutParams(-1, -2),
            )
        }
        shown.forEach { lesson ->
            val row = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(0, MemoryHubWidgets.dp(context, 8), 0, MemoryHubWidgets.dp(context, 8))
            }
            val scopeLabel = when (lesson.scope) {
                LessonScope.CHAT -> "对话"
                LessonScope.WORKSTATION -> "工作站"
                LessonScope.GUI -> "控机"
            }
            row.addView(
                MemoryHubWidgets.label(
                    context, palette,
                    "$scopeLabel · ${lesson.appPackage.ifBlank { "通用" }} · 命中 ${lesson.hitCount} · 置信度 ${"%.2f".format(lesson.confidenceScore)}",
                    12f,
                ),
            )
            row.addView(
                MemoryHubWidgets.label(
                    context, palette,
                    "${lesson.triggerPattern}：${lesson.pitfallSummary} → ${lesson.resolutionAdvice}",
                    if (elderCare) 16f else 14f,
                ).apply {
                    maxLines = if (elderCare) 3 else 4
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            row.addView(MemoryHubWidgets.button(context, palette, "删除") {
                callbacks.onDeleteLesson(lesson.lessonId)
            })
            bodyHost.addView(row, LayoutParams(-1, -2))
        }
    }

    private fun renderNotes() {
        notesBody.removeAllViews()
        notesToggle.text = "命名空间笔记摘要（${lastNotes.size}）"
        if (lastNotes.isEmpty()) {
            notesToggle.visibility = View.GONE
            notesBody.visibility = View.GONE
            return
        }
        notesToggle.visibility = View.VISIBLE
        lastNotes.forEach { (namespace, summary) ->
            notesBody.addView(
                MemoryHubWidgets.label(context, palette, "$namespace：$summary", 13f).apply {
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                },
                LayoutParams(-1, -2),
            )
        }
    }
}