package org.mobileagent.v2.app.ui.memory

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import org.mobileagent.v2.app.rag.MemoryRagHitView
import org.mobileagent.v2.app.rag.MemoryRagSearchController
import org.mobileagent.v2.app.rag.MemoryRagSearchUiState
import org.mobileagent.v2.app.rag.RagSearchResult
import org.mobileagent.v2.app.rag.RagSyncSummary
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.MarsDrawables

/** Compact hybrid-search bar mounted above the existing MemoryHub content. */
internal class MemoryRagSearchSection(
    context: Context,
    private val palette: MarsPalette,
    searchRunner: (String) -> RagSearchResult,
    syncRunner: () -> RagSyncSummary,
    runBackground: (() -> Unit) -> Unit,
    postMain: (() -> Unit) -> Unit,
    isUiAlive: () -> Boolean,
    private val developerMode: Boolean = false,
) : LinearLayout(context) {
    private lateinit var controller: MemoryRagSearchController

    private val input: EditText = MemoryHubWidgets.editText(context, palette, "搜索记忆（支持语义与关键词）").apply {
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = EditorInfo.IME_ACTION_SEARCH
    }
    private val searchButton = MemoryHubWidgets.button(context, palette, "搜索", selected = true) { submit() }
    private val clearButton = MemoryHubWidgets.button(context, palette, "清空") { clearSearch() }
    private val syncButton = MemoryHubWidgets.button(context, palette, "同步索引") {
        controller.syncIndex()
    }
    private val actionRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
    }
    private val syncStatusView = MemoryHubWidgets.label(context, palette, "", 12f).apply {
        visibility = View.GONE
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(palette.textSecondary)
    }
    private val resultsHost = LinearLayout(context).apply {
        orientation = VERTICAL
        visibility = View.GONE
    }
    private val resultHeader = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val badgeView = TextView(context).apply {
        textSize = 12f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        fontFeatureSettings = MarsType.TABULAR_NUMS
        setTextColor(palette.onFill)
        setPadding(dp(9), dp(3), dp(9), dp(3))
        background = MarsDrawables.matteCapsule(context, palette.primaryActionFill)
        visibility = View.GONE
    }
    private val noticeView = MemoryHubWidgets.label(context, palette, "", 12f).apply {
        visibility = View.GONE
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(palette.textHint)
    }
    private val loadingView = MemoryHubWidgets.label(context, palette, "正在检索…", 13f).apply {
        visibility = View.GONE
    }
    private val hitsHost = LinearLayout(context).apply { orientation = VERTICAL }
    private val emptyView = MemoryHubWidgets.label(context, palette, "未找到匹配的记忆，试试更简短的关键词。", 14f).apply {
        visibility = View.GONE
    }
    private val errorView = MemoryHubWidgets.label(context, palette, "", 13f).apply {
        visibility = View.GONE
        setTextColor(palette.inkDanger)
    }

    init {
        orientation = VERTICAL
        setPadding(dp(4), dp(4), dp(4), dp(6))
        background = MemoryHubWidgets.cardBackground(context, palette)

        val inputRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LayoutParams(0, -2, 1f))
            addView(searchButton, LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }
        actionRow.addView(clearButton, LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        actionRow.addView(syncButton, LayoutParams(0, -2, 1f))
        resultHeader.addView(badgeView)
        resultHeader.addView(noticeView, LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        resultsHost.addView(resultHeader, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        resultsHost.addView(loadingView, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        resultsHost.addView(hitsHost, LayoutParams(-1, -2))
        resultsHost.addView(emptyView, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        resultsHost.addView(errorView, LayoutParams(-1, -2).apply { topMargin = dp(6) })

        addView(inputRow, LayoutParams(-1, -2))
        addView(actionRow, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        addView(syncStatusView, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        addView(resultsHost, LayoutParams(-1, -2))

        controller = MemoryRagSearchController(
            searchRunner = searchRunner,
            syncRunner = syncRunner,
            runBackground = runBackground,
            postMain = postMain,
            isUiAlive = isUiAlive,
            onStateChanged = { state -> render(state) },
        )
        input.setOnEditorActionListener { _, actionId, event ->
            val enterDown = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || enterDown) {
                submit()
                true
            } else {
                false
            }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (s.isNullOrEmpty()) controller.clearQuery()
                render(controller.currentState)
            }
        })
        render(controller.currentState)
    }

    private fun submit() {
        val raw = input.text?.toString().orEmpty()
        if (raw.isBlank()) {
            input.text?.clear()
            controller.clearQuery()
            return
        }
        controller.submitQuery(raw)
    }

    private fun clearSearch() {
        if (input.text.isNullOrEmpty()) {
            controller.clearQuery()
        } else {
            input.text?.clear()
        }
    }

    private fun render(state: MemoryRagSearchUiState) {
        syncButton.isEnabled = !state.syncing
        syncButton.text = if (state.syncing) "同步中…" else "同步索引"
        syncButton.visibility = if (developerMode) View.VISIBLE else View.GONE
        val syncLine = when {
            state.syncing -> "正在同步索引…"
            !state.syncStatus.isNullOrBlank() -> state.syncStatus
            else -> ""
        }
        syncStatusView.text = syncLine
        syncStatusView.visibility = if (developerMode && syncLine.isNotBlank()) View.VISIBLE else View.GONE

        val showResults = state.hasSearched || state.loading
        val showClear = !input.text.isNullOrBlank() || showResults
        clearButton.visibility = if (showClear) View.VISIBLE else View.GONE
        actionRow.visibility = if (showClear || developerMode) View.VISIBLE else View.GONE
        resultsHost.visibility = if (showResults) View.VISIBLE else View.GONE
        if (!showResults) {
            hitsHost.removeAllViews()
            return
        }

        loadingView.visibility = if (state.loading) View.VISIBLE else View.GONE
        val badge = state.engineBadge
        badgeView.text = badge?.label.orEmpty()
        badgeView.visibility = if (!state.loading && badge != null) View.VISIBLE else View.GONE
        noticeView.text = state.notice.orEmpty()
        noticeView.visibility = if (!state.loading && !state.notice.isNullOrBlank()) View.VISIBLE else View.GONE

        hitsHost.removeAllViews()
        if (state.loading) {
            emptyView.visibility = View.GONE
            errorView.visibility = View.GONE
            return
        }
        state.hits.forEach { hit ->
            hitsHost.addView(buildHitView(hit), LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
        val error = state.errorMessage
        errorView.text = error.orEmpty()
        errorView.visibility = if (!error.isNullOrBlank()) View.VISIBLE else View.GONE
        emptyView.visibility = if (state.hits.isEmpty() && error.isNullOrBlank()) View.VISIBLE else View.GONE
    }

    private fun buildHitView(hit: MemoryRagHitView): View {
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = MemoryHubWidgets.cardBackground(context, palette)
            contentDescription = "记忆命中：${hit.title}"
        }
        val top = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sourceTag = TextView(context).apply {
            text = hit.sourceType
            textSize = 11f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(palette.textSecondary)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = MarsDrawables.roundedRect(
                context, palette.surfaceContainer, palette.borderSubtle, MarsShape.TABLE_RADIUS_DP,
            )
        }
        val title = MemoryHubWidgets.label(context, palette, hit.title, 14f, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val score = MemoryHubWidgets.label(context, palette, formatScore(hit.score), 12f).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setTextColor(palette.textHint)
        }
        top.addView(sourceTag)
        top.addView(title, LayoutParams(0, -2, 1f).apply {
            marginStart = dp(6)
            marginEnd = dp(6)
        })
        top.addView(score)
        card.addView(top, LayoutParams(-1, -2))
        card.addView(
            MemoryHubWidgets.label(context, palette, hit.snippet, 13f).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            },
            LayoutParams(-1, -2).apply { topMargin = dp(2) },
        )
        return card
    }

    private fun formatScore(score: Double): String =
        String.format(Locale.ROOT, "%.3f", if (score.isFinite()) score else 0.0)

    private fun dp(value: Int): Int = MemoryHubWidgets.dp(context, value)
}
