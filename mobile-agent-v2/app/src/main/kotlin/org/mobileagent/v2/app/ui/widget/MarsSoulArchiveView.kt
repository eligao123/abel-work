package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.graphics.Typeface
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.chat.SoulDocumentPartitioner
import org.mobileagent.v2.app.chat.SoulVersion
import org.mobileagent.v2.app.memory.AgentLesson
import org.mobileagent.v2.app.memory.WorkstreamDraft
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.ui.memory.MemoryHubLessonsPane
import org.mobileagent.v2.app.ui.memory.MemoryHubSection
import org.mobileagent.v2.app.ui.memory.MemoryHubUiPolicy
import org.mobileagent.v2.app.ui.memory.MemoryHubWorkstreamCallbacks
import org.mobileagent.v2.app.ui.memory.MemoryHubWorkstreamPane
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType

internal class MarsSoulArchiveView(
    context: Context,
    private val palette: MarsPalette,
    document: SoulDocumentPartitioner.Document,
    onSave: (String) -> Unit,
    private val onDelete: (String) -> Unit,
    lessons: List<AgentLesson> = emptyList(),
    private val onDeleteLesson: (String) -> Unit = {},
    private val onClearLessons: () -> Unit = {},
    onOpenTeaching: (() -> Unit)? = null,
    private val versions: List<SoulVersion> = emptyList(),
    private val onRollbackVersion: (SoulVersion) -> Unit = {},
    workstreams: List<WorkstreamState> = emptyList(),
    namespaceNotes: List<Pair<String, String>> = emptyList(),
    private val elderCare: Boolean = false,
    initialSection: MemoryHubSection? = null,
    workstreamCallbacks: MemoryHubWorkstreamCallbacks? = null,
    handoffContent: View? = null,
    private val developerMode: Boolean = false,
) : LinearLayout(context) {
    internal val developerModeEnabled: Boolean get() = developerMode
    private val editor = EditText(context)
    private val stats = label("").apply { fontFeatureSettings = MarsType.TABULAR_NUMS }
    private val memory = LinearLayout(context).apply { orientation = VERTICAL }
    private val identityHost = LinearLayout(context).apply { orientation = VERTICAL }
    private val versionHost = LinearLayout(context).apply {
        orientation = VERTICAL
        visibility = View.GONE
    }
    private val saveButton = button("保存") { onSave(editor.text.toString()) }
    private val clearButton = button("恢复空白") { editor.text?.clear() }
    private val versionToggle = button("历史版本回滚（${versions.size}）") {
        versionHost.visibility = if (versionHost.visibility == View.GONE) View.VISIBLE else View.GONE
    }
    private val deleteButtons = mutableListOf<TextView>()
    private val callbacks = workstreamCallbacks ?: NoopWorkstreamCallbacks
    private val workstreamPane = MemoryHubWorkstreamPane(context, palette, elderCare, callbacks)
    private val lessonsPane = MemoryHubLessonsPane(context, palette, elderCare, callbacks, developerMode)
    private val handoffHost = LinearLayout(context).apply {
        orientation = VERTICAL
        handoffContent?.let { addView(it, LayoutParams(-1, -2)) }
    }
    private val sectionOrder = MemoryHubUiPolicy.visibleSections(elderCare)
    private val segment = MarsSegmentedControlView(context)
    private var namespaceNotes = namespaceNotes

    init {
        orientation = VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        val reducedMotion = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
        val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = reducedMotion)
        setBackgroundColor(matte.surfaceColor)
        editor.apply {
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            hint = "写下希望 Abel 长期遵循的偏好"
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP or Gravity.START
            minLines = 4
            filters = arrayOf(InputFilter.LengthFilter(SoulDocumentPartitioner.MAX_USER_EDITABLE_CHARS))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = MarsDrawables.roundedRect(context, palette.surfaceInput, matte.borderColor, MarsShape.TABLE_RADIUS_DP)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val measured = SoulDocumentPartitioner.stats(s.toString())
                    stats.text = "${measured.characters} / ${SoulDocumentPartitioner.MAX_USER_EDITABLE_CHARS} 字 · 约 ${measured.estimatedTokens} Token"
                }
            })
        }
        addView(segment, LayoutParams(-1, -2))
        segment.applyPalette(palette)
        segment.setOptions(sectionOrder.map { it.label }, 0) { index ->
            showSection(sectionOrder.getOrElse(index) { sectionOrder.first() })
        }
        identityHost.addView(editor, LayoutParams(-1, -2))
        identityHost.addView(stats)
        identityHost.addView(LinearLayout(context).apply {
            addView(saveButton)
            addView(clearButton)
        })
        identityHost.addView(label("自动沉淀记忆").apply { setTypeface(typeface, Typeface.BOLD) })
        identityHost.addView(memory, LayoutParams(-1, -2))
        onOpenTeaching?.let { open ->
            identityHost.addView(button("控机示教流程", open).apply { minWidth = dp(48) }, LayoutParams(-1, -2))
        }
        val baseline = label(document.systemBaseline.trim()).apply {
            visibility = View.GONE
            setTextIsSelectable(true)
        }
        identityHost.addView(button("系统基线（只读）") {
            baseline.visibility = if (baseline.visibility == View.GONE) View.VISIBLE else View.GONE
        })
        identityHost.addView(baseline, LayoutParams(-1, -2))
        identityHost.addView(versionToggle)

        rebuildVersionHost()
        identityHost.addView(versionHost, LayoutParams(-1, -2))
        addView(identityHost, LayoutParams(-1, -2))
        addView(workstreamPane, LayoutParams(-1, -2))
        addView(lessonsPane, LayoutParams(-1, -2))
        addView(handoffHost, LayoutParams(-1, -2))
        bindLessons(lessons)
        bindWorkstreams(workstreams)
        bind(document, updateEditor = true)
        showSection(MemoryHubUiPolicy.defaultSection(elderCare, initialSection))
    }

    fun bind(document: SoulDocumentPartitioner.Document, updateEditor: Boolean) {
        if (updateEditor) editor.setText(document.userEditable)
        memory.removeAllViews()
        deleteButtons.clear()
        if (document.autoMemory.isEmpty()) memory.addView(label("暂无记忆"))
        for (entry in document.autoMemory) {
            memory.addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label(entry), LayoutParams(0, -2, 1f))
                val remove = button("删除") { onDelete(entry) }
                deleteButtons.add(remove)
                addView(remove)
            }, LayoutParams(-1, -2))
        }
    }

    fun bindLessons(lessons: List<AgentLesson>, notes: List<Pair<String, String>> = namespaceNotes) {
        namespaceNotes = notes
        lessonsPane.bind(lessons, notes)
    }

    fun bindWorkstreams(workstreams: List<WorkstreamState>) {
        workstreamPane.bind(workstreams)
    }

    fun bindVersions(versions: List<SoulVersion>) {
        versionToggle.text = "历史版本回滚（${versions.size}）"
        rebuildVersionHost(versions)
    }

    private fun rebuildVersionHost(versions: List<SoulVersion> = this.versions) {
        versionHost.removeAllViews()
        if (versions.isEmpty()) {
            versionHost.addView(label("暂无可回滚的历史版本"))
            return
        }
        versions.forEach { version ->
            versionHost.addView(button("v${version.version} · ${version.entries.size} 条偏好") {
                onRollbackVersion(version)
            }, LayoutParams(-1, -2))
        }
    }

    private fun showSection(section: MemoryHubSection) {
        val selected = MemoryHubUiPolicy.defaultSection(elderCare, section)
        identityHost.visibility = if (selected == MemoryHubSection.IDENTITY) View.VISIBLE else View.GONE
        workstreamPane.visibility = if (selected == MemoryHubSection.WORKSTREAMS) View.VISIBLE else View.GONE
        lessonsPane.visibility = if (selected == MemoryHubSection.LESSONS) View.VISIBLE else View.GONE
        handoffHost.visibility = if (selected == MemoryHubSection.HANDOFF) View.VISIBLE else View.GONE
        val index = sectionOrder.indexOf(selected)
        if (index >= 0) segment.select(index)
    }

    fun setSaving(busy: Boolean) {
        saveButton.isEnabled = !busy
        clearButton.isEnabled = !busy
        editor.isEnabled = !busy
        workstreamPane.isEnabled = !busy
        lessonsPane.isEnabled = !busy
        deleteButtons.forEach { it.isEnabled = !busy }
    }

    private fun label(value: String) = TextView(context).apply {
        text = value
        textSize = 14f
        setTextColor(palette.textPrimary)
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun button(value: String, click: () -> Unit) = TextView(context).apply {
        text = value
        textSize = 14f
        minWidth = dp(48)
        minHeight = dp(48)
        gravity = Gravity.CENTER
        setPadding(dp(12), 0, dp(12), 0)
        setTextColor(palette.textPrimary)
        setOnClickListener { click() }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private object NoopWorkstreamCallbacks : MemoryHubWorkstreamCallbacks {
        override fun onSaveWorkstream(draft: WorkstreamDraft) = Unit
        override fun onResumeWorkstream(state: WorkstreamState) = Unit
        override fun onTogglePinWorkstream(state: WorkstreamState) = Unit
        override fun onHandoffWorkstream(state: WorkstreamState) = Unit
        override fun onDeleteWorkstream(state: WorkstreamState) = Unit
        override fun onDeleteLesson(lessonId: String) = Unit
        override fun onClearLessons() = Unit
    }
}