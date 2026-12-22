package org.mobileagent.v2.app.chat

import android.app.Activity
import android.os.Handler
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import org.mobileagent.v2.app.TaskRuntime
import org.mobileagent.v2.app.research.PriceComparisonTable
import org.mobileagent.v2.app.research.WebResearchReport
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper

/** Entry point to persisted conversations from the existing task console. */
internal class ChatHistorySection(
    private val activity: Activity,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
) {
    fun buildButton(): View = Button(activity).apply {
        text = "会话与历史"
        setOnClickListener { showSessions() }
    }

    private fun palette(): MarsPalette =
        MarsThemeController(activity).palette(activity.resources.configuration)

    private fun showSessions() = load({
        val selected = runtime.chatSessionId()
        selected to runtime.chatHistory.listSessions()
    }) { (selected, sessions) ->
        val palette = palette()
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette).setTitle("会话")
        MarsLegacyPanelStyler.setMenuItems(
            builder,
            palette,
            sessions.map { if (it.sessionId == selected) "当前 · ${it.title}" else it.title },
        ) { index ->
            val session = sessions[index]
            load({ runtime.selectChatSession(session.sessionId) }) { showTimeline(session) }
        }
        builder
            .setPositiveButton("新会话") { _, _ ->
                edit("会话名称") { title ->
                    load({ runtime.chatHistory.createSession(title).also { runtime.selectChatSession(it.sessionId) } }) {
                        showTimeline(it)
                    }
                }
            }
            .setNeutralButton("搜索") { _, _ -> edit("搜索历史", submit = ::showSearch) }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun showTimeline(session: ChatSession) = load({ runtime.chatHistory.loadMessages(session.sessionId) }) { messages ->
        val palette = palette()
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle(session.title)
            .setPositiveButton("关闭", null)
            .setNeutralButton("会话管理") { _, _ -> manage(session) }
        if (messages.isEmpty()) builder.setMessage("还没有消息。")
        else {
            MarsLegacyPanelStyler.setMenuItems(
                builder,
                palette,
                messages.map { message ->
                    when (message.role) {
                        ChatRole.USER -> "我 · ${message.content}"
                        ChatRole.ASSISTANT -> "Abel · ${message.content}"
                        ChatRole.SYSTEM -> message.content
                    }.take(160)
                },
            ) { index -> showMessage(session, messages[index]) }
        }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun showMessage(session: ChatSession, message: ChatMessage) {
        if (message.kind == ChatMessageKind.SOUL_DIFF_CARD) {
            load({ runtime.chatHistory.loadPendingSoulProposal(session.sessionId, message.messageId) }) { proposal ->
                if (proposal == null) return@load showTimeline(session)
                val diff = (proposal.additions.map { "+ $it" } + proposal.removals.map { "− $it" }).joinToString("\n")
                val palette = palette()
                val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                    .setTitle(message.content)
                    .setMessage(diff)
                    .setPositiveButton("写入 SOUL.md") { _, _ ->
                        load({
                            val written = runtime.soulDocument.confirmSoulUpdate(proposal)
                            runtime.chatHistory.dismissSoulProposal(session.sessionId, message.messageId)
                            written
                        }) {
                            if (!it) showNotice("档案已更新，该提案已失效。")
                            showTimeline(session)
                        }
                    }
                    .setNegativeButton("忽略") { _, _ ->
                        load({ runtime.chatHistory.dismissSoulProposal(session.sessionId, message.messageId) }) {
                            showTimeline(session)
                        }
                    }
                MarsLegacyPanelStyler.showDialog(builder, palette)
            }
            return
        }
        val developerMode = MarsControlPrefsStore.load(activity).developerToolsEnabled
        val detail = runCatching {
            when (message.kind) {
                ChatMessageKind.WEB_RESEARCH_REPORT ->
                    WebResearchReport.fromJson(checkNotNull(message.cardJson)).detailText(developerMode)
                ChatMessageKind.PRICE_TABLE_CARD -> {
                    val table = PriceComparisonTable.fromJson(checkNotNull(message.cardJson))
                    if (!table.isProductPrice) table.asLegacyReport().detailText(developerMode)
                    else buildString {
                        appendLine(table.columns.joinToString("  |  "))
                        table.rows.forEach { row -> appendLine(row.joinToString("  |  ") { it ?: "—" }) }
                        val notes = table.notes.map { HumanReadableCopyMapper.formatWebResearchNote(it, developerMode) }
                        notes.distinct().forEach { appendLine(it) }
                        table.sources.forEach { appendLine(it) }
                        if (table.taintedSourcesBlocked > 0) {
                            val warning = "Gate 1 已拦截 ${table.taintedSourcesBlocked} 个污染来源"
                            append(HumanReadableCopyMapper.formatWebResearchNote(warning, developerMode))
                        }
                    }
                }
                else -> message.content
            }
        }.getOrDefault(message.content)
        val palette = palette()
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle(session.title)
            .setMessage(detail)
            .setPositiveButton("返回") { _, _ -> showTimeline(session) }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun manage(session: ChatSession) {
        val palette = palette()
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette).setTitle(session.title)
        MarsLegacyPanelStyler.setMenuItems(
            builder,
            palette,
            listOf("重命名", if (session.pinned) "取消置顶" else "置顶", "删除会话"),
        ) { index ->
            when (index) {
                0 -> edit("会话名称", session.title) { title ->
                    load({ runtime.chatHistory.renameSession(session.sessionId, title) }) { showSessions() }
                }
                1 -> load({ runtime.chatHistory.setPinned(session.sessionId, !session.pinned) }) { showSessions() }
                2 -> {
                    val deleteBuilder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                        .setTitle("删除会话")
                        .setMessage("将删除这次会话的消息及通话记录。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("删除") { _, _ ->
                            load({
                                runtime.chatHistory.deleteSession(session.sessionId)
                                if (runtime.activeChatSessionId == session.sessionId) runtime.selectChatSession(null)
                            }) { showSessions() }
                        }
                    MarsLegacyPanelStyler.showDialog(deleteBuilder, palette)
                }
            }
        }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun showSearch(keyword: String) = load({
        val sessions = runtime.chatHistory.listSessions().associateBy(ChatSession::sessionId)
        runtime.chatHistory.searchHistory(keyword).mapNotNull { hit -> sessions[hit.sessionId]?.let { it to hit } }
    }) { hits ->
        val palette = palette()
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("搜索历史")
            .setPositiveButton("关闭", null)
        if (hits.isEmpty()) builder.setMessage("没有找到匹配记录。")
        else {
            MarsLegacyPanelStyler.setMenuItems(
                builder,
                palette,
                hits.map { (session, hit) -> "${session.title} · ${hit.snippet}" },
            ) { index ->
                val (session, hit) = hits[index]
                val messageBuilder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                    .setTitle(session.title)
                    .setMessage(hit.snippet)
                    .setPositiveButton("打开会话") { _, _ ->
                        load({ runtime.selectChatSession(session.sessionId) }) { showTimeline(session) }
                    }
                MarsLegacyPanelStyler.showDialog(messageBuilder, palette)
            }
        }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun edit(title: String, initial: String = "", submit: (String) -> Unit) {
        val input = EditText(activity).apply { setSingleLine(); setText(initial) }
        val palette = palette()
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle(title)
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> submit(input.text.toString()) }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun <T> load(block: () -> T, show: (T) -> Unit) {
        runtime.runChatIo {
            val result = runCatching(block)
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                result.onSuccess(show).onFailure { showNotice("无法读取或保存会话，请稍后再试。") }
            }
        }
    }

    private fun showNotice(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
}
