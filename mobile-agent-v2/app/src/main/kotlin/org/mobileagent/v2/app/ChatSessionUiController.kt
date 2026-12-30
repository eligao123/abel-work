package org.mobileagent.v2.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.app.AlertDialog
import android.os.Handler
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Toast
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatSearchHit
import org.mobileagent.v2.app.chat.ChatSession
import org.mobileagent.v2.app.chat.ChatTopicCategory
import org.mobileagent.v2.app.chat.SoulDocumentPartitioner
import org.mobileagent.v2.app.ui.input.NewSessionDedupPolicy
import org.mobileagent.v2.app.teaching.GuiTeachingWrite
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.widget.GuiTeachingPanel
import org.mobileagent.v2.app.ui.widget.MarsSoulArchiveView

internal enum class ChatSessionSelectionAction { KEEP_ACTIVE, CLEAR_ACTIVE }

internal object ChatSessionUiPolicy {
    fun isLoadedSessionActive(loadedSessionId: String, activeSessionId: String?): Boolean =
        loadedSessionId == activeSessionId

    fun selectionAfterDelete(deletedSessionId: String, activeSessionId: String?): ChatSessionSelectionAction =
        if (deletedSessionId == activeSessionId) ChatSessionSelectionAction.CLEAR_ACTIVE
        else ChatSessionSelectionAction.KEEP_ACTIVE
}

internal interface ChatSessionUiHost {
    fun isUiAlive(): Boolean
    fun isTimelineReady(): Boolean
    fun isDrawerReady(): Boolean
    fun isDrawerOpen(): Boolean
    fun closeDrawer()
    fun hasVisibleConversationContent(): Boolean
    fun isChatTabActive(): Boolean
    fun hasLiveTask(): Boolean
    fun isElderUi(): Boolean
    fun composerDraft(): String
    fun prefillComposerDraft(draft: String)
    fun showToast(message: String)
    fun showChatPage()
    fun setTopicTitle(title: String?)
    fun refreshHeaderStatus()
    fun renderTimeline(sessionId: String, messages: List<ChatMessage>)
    fun renderLiveConversation(sessionId: String)
    fun renderDrawerSessions(activeSessionId: String, sessions: List<ChatSession>)
    fun renderSearchResults(keyword: String, hits: List<ChatSearchHit>)
    fun onSessionChanged(sessionId: String?) {}
}

internal class ChatSessionUiController(
    private val context: Context,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val dialogHost: MainDialogHost,
    private val host: ChatSessionUiHost,
) {
    fun reloadChatTimelineAsync() {
        runtime.activeChatSessionId?.let(host::renderLiveConversation)
        runtime.runChatIo {
            val loaded = runCatching {
                val sessionId = runtime.chatSessionId()
                val sessions = runtime.chatHistory.listSessions()
                val title = sessions.firstOrNull { it.sessionId == sessionId }?.title
                TimelineLoad(sessionId, runtime.chatHistory.loadMessages(sessionId, limit = 120), title)
            }
            mainHandler.post {
                if (!host.isUiAlive() || !host.isTimelineReady()) return@post
                loaded.onSuccess { timeline ->
                    if (ChatSessionUiPolicy.isLoadedSessionActive(timeline.sessionId, runtime.activeChatSessionId)) {
                        host.setTopicTitle(timeline.title)
                        host.refreshHeaderStatus()
                        host.renderTimeline(timeline.sessionId, timeline.messages)
                        host.renderLiveConversation(timeline.sessionId)
                    }
                }
            }
        }
    }

    fun refreshDrawerSessionsAsync() {
        runtime.runChatIo {
            val loaded = runCatching {
                runCatching { runtime.chatHistory.backfillUncategorizedTopics() }
                SessionListLoad(runtime.chatSessionId(), runtime.chatHistory.listSessions())
            }
            mainHandler.post {
                if (!host.isUiAlive() || !host.isDrawerReady()) return@post
                loaded.onSuccess { load -> host.renderDrawerSessions(load.activeSessionId, load.sessions) }
            }
        }
    }

    fun createInstantNewChatSession() {
        if (NewSessionDedupPolicy.shouldReuseEmptySession(
                hasMessages = host.hasVisibleConversationContent(),
                hasLiveTask = host.hasLiveTask(),
                activeTabIsChat = host.isChatTabActive(),
            )
        ) {
            if (host.isDrawerOpen()) host.closeDrawer()
            if (!host.isElderUi()) host.prefillComposerDraft(host.composerDraft())
            host.showToast("当前已是新对话")
            return
        }
        runtime.runChatIo {
            val created = runtime.chatHistory.createSession("新对话")
            runtime.selectChatSession(created.sessionId)
            mainHandler.post {
                if (host.isUiAlive()) {
                    if (host.isDrawerOpen()) host.closeDrawer()
                    host.onSessionChanged(created.sessionId)
                    host.setTopicTitle(null)
                    host.showChatPage()
                    reloadChatTimelineAsync()
                }
            }
        }
    }

    fun searchChatHistoryInDrawerAsync(keyword: String) {
        if (keyword.isBlank()) {
            if (host.isDrawerReady()) host.renderSearchResults("", emptyList())
            return
        }
        runtime.runChatIo {
            val hits = runCatching { runtime.chatHistory.searchHistory(keyword) }.getOrDefault(emptyList())
            mainHandler.post {
                if (host.isUiAlive() && host.isDrawerReady()) host.renderSearchResults(keyword, hits)
            }
        }
    }

    fun promptCreateChatSession() {
        val input = EditText(context).apply {
            setSingleLine()
            minHeight = context.dp(48)
            hint = "会话名称"
        }
        dialogHost.panelDialog()
            .setTitle("新建会话")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建") { _, _ ->
                val title = input.text?.toString()?.trim().orEmpty().ifBlank { "新对话" }
                runtime.runChatIo {
                    val created = runtime.chatHistory.createSession(title)
                    runtime.selectChatSession(created.sessionId)
                    mainHandler.post {
                        if (host.isUiAlive()) {
                            host.closeDrawer()
                            host.onSessionChanged(created.sessionId)
                            host.showChatPage()
                            reloadChatTimelineAsync()
                        }
                    }
                }
            }
            .let { dialogHost.showThemed(it) }
    }

    fun showManageSessionDialog(session: ChatSession) {
        dialogHost.panelDialog()
            .setTitle("${session.title}\nID: ${session.sessionId.take(12)}…")
            .setThemedItems(
                listOf(
                    "复制对话 ID",
                    "新对话继承此对话",
                    "重命名",
                    "更改 Topic 分类",
                    if (session.pinned) "取消置顶" else "置顶",
                    "删除会话",
                ),
            ) { which ->
                when (which) {
                    0 -> {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Abel Conversation ID", session.sessionId))
                        host.showToast("已复制对话 ID：${session.sessionId.take(8)}…")
                    }
                    1 -> inheritSessionAsync(session.sessionId)
                    2 -> showRenameSessionDialog(session)
                    3 -> showSessionTopicDialog(session)
                    4 -> runtime.runChatIo {
                        runtime.chatHistory.setPinned(session.sessionId, !session.pinned)
                        mainHandler.post { if (host.isUiAlive()) refreshDrawerSessionsAsync() }
                    }
                    5 -> showDeleteSessionDialog(session)
                }
            }
            .let { dialogHost.showThemed(it) }
    }

    fun promptInheritSessionById() {
        val clipText = (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
            ?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
        val prefill = if (Regex("^(?:conversation://)?[0-9a-fA-F-]{6,}$").matches(clipText)) clipText else ""
        val input = EditText(context).apply {
            setSingleLine()
            minHeight = context.dp(48)
            hint = "粘贴对话 ID（或前 6 位以上）"
            if (prefill.isNotEmpty()) {
                setText(prefill)
                setSelection(prefill.length)
            }
        }
        dialogHost.panelDialog()
            .setTitle("按 ID 继承旧对话")
            .setMessage("新建对话并自动带入旧对话的标题、来源 ID 与近期上下文摘要（原对话保留不动）。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("新建并继承") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.length < 6) {
                    host.showToast("请输入至少 6 位对话 ID")
                } else {
                    inheritSessionAsync(raw)
                }
            }
            .let { dialogHost.showThemed(it) }
    }

    private fun inheritSessionAsync(sourceIdOrPrefix: String) {
        runtime.runChatIo {
            val pair = runCatching { runtime.chatHistory.createInheritedSession(sourceIdOrPrefix) }.getOrNull()
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                if (pair == null) {
                    host.showToast("未找到对应对话 ID")
                    return@post
                }
                val (created, source) = pair
                runtime.selectChatSession(created.sessionId)
                if (host.isDrawerOpen()) host.closeDrawer()
                host.onSessionChanged(created.sessionId)
                host.setTopicTitle(created.title)
                host.showChatPage()
                host.showToast("已继承「${source.title.take(12)}」")
                reloadChatTimelineAsync()
            }
        }
    }

    fun adoptSoulCardAsync(message: ChatMessage) {
        runtime.runChatIo {
            val proposal = runtime.chatHistory.loadPendingSoulProposal(message.sessionId, message.messageId)
            val written = if (proposal != null) {
                val ok = runtime.soulDocument.confirmSoulUpdate(proposal)
                runtime.chatHistory.dismissSoulProposal(message.sessionId, message.messageId)
                ok
            } else false
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                host.showToast(if (written) "已写入 SOUL.md 偏好档案" else "该偏好提案已失效或重复")
                reloadChatTimelineAsync()
            }
        }
    }

    fun ignoreSoulCardAsync(message: ChatMessage) {
        runtime.runChatIo {
            runtime.chatHistory.dismissSoulProposal(message.sessionId, message.messageId)
            mainHandler.post { if (host.isUiAlive()) reloadChatTimelineAsync() }
        }
    }

    private var memoryHubOpener: (() -> Unit)? = null

    fun attachMemoryHubOpener(opener: () -> Unit) {
        memoryHubOpener = opener
    }

    fun openSoulArchiveDialog() {
        val opener = memoryHubOpener
        if (opener != null) opener() else openLegacySoulArchiveDialog()
    }

    private fun openLegacySoulArchiveDialog() {
        runtime.runChatIo {
            val loaded = runCatching {
                Triple(runtime.soulDocument.document(), runtime.soulDocument.versions(), runtime.agentLessonStore.list())
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                loaded.onSuccess { (document, versions, lessons) ->
                    lateinit var editor: MarsSoulArchiveView
                    fun update(savedText: Boolean, action: () -> SoulDocumentPartitioner.Document) {
                        editor.setSaving(true)
                        runtime.runChatIo {
                            val result = runCatching(action)
                            mainHandler.post {
                                if (!host.isUiAlive()) return@post
                                result.onSuccess { editor.bind(it, updateEditor = savedText) }
                                editor.setSaving(false)
                                val message = result.fold(
                                    { if (savedText) "偏好已保存" else "记忆已删除" },
                                    { (it as? IllegalArgumentException)?.message ?: "偏好档案暂时无法写入。" },
                                )
                                host.showToast(message)
                            }
                        }
                    }
                    fun updateLessons(action: () -> Unit) {
                        editor.setSaving(true)
                        runtime.runChatIo {
                            val result = runCatching {
                                action()
                                runtime.agentLessonStore.list()
                            }
                            mainHandler.post {
                                if (!host.isUiAlive()) return@post
                                result.onSuccess(editor::bindLessons)
                                editor.setSaving(false)
                                host.showToast(result.fold({ "自主经验已更新" }, { "自主经验暂时无法写入。" }))
                            }
                        }
                    }
                    lateinit var archiveDialog: android.app.AlertDialog
                    editor = MarsSoulArchiveView(
                        context, dialogHost.palette(), document,
                        onSave = { text -> update(true) { runtime.soulDocument.saveEditable(text) } },
                        onDelete = { entry -> update(false) { runtime.soulDocument.deleteAutoMemory(entry) } },
                        lessons = lessons,
                        onDeleteLesson = { lessonId -> updateLessons { runtime.agentLessonStore.delete(lessonId) } },
                        onClearLessons = { updateLessons { runtime.agentLessonStore.clear() } },
                        onOpenTeaching = {
                            archiveDialog.dismiss()
                            openGuiTeachingDialog()
                        },
                    )
                    val dialog = dialogHost.panelDialog()
                        .setTitle("SOUL.md 偏好与自主经验")
                        .setView(ScrollView(context).apply { addView(editor) })
                        .setPositiveButton("关闭", null)
                    if (versions.size > 1) {
                        dialog.setNeutralButton("版本回滚") { _, _ ->
                            val labels = versions.map { version -> "v${version.version} · ${version.entries.size} 条偏好" }
                            dialogHost.panelDialog()
                                .setTitle("选择回滚版本")
                                .setThemedItems(labels) { index ->
                                    val target = versions[index]
                                    runtime.runChatIo {
                                        val ok = runtime.soulDocument.rollbackToVersion(target.version)
                                        mainHandler.post {
                                            if (host.isUiAlive()) {
                                                host.showToast(if (ok) "已回滚至 v${target.version}" else "回滚失败")
                                            }
                                        }
                                    }
                                }
                                .let { dialogHost.showThemed(it) }
                        }
                    }
                    archiveDialog = dialogHost.showThemed(dialog)
                }.onFailure { host.showToast("暂时无法读取偏好档案。") }
            }
        }
    }

    fun openGuiTeachingDialog() {
        val recorder = runtime.guiTeachingRecorder
        lateinit var panel: GuiTeachingPanel
        lateinit var dialog: android.app.AlertDialog
        fun refresh(change: () -> String? = { null }) {
            panel.setBusy(true)
            runtime.runChatIo {
                val changed = runCatching(change)
                val rows = runCatching { runtime.guiTeachingStore.list() }.getOrNull()
                mainHandler.post {
                    if (!host.isUiAlive() || !dialog.isShowing) return@post
                    panel.bind(rows)
                    changed.fold({ it?.let(host::showToast) }, { host.showToast("无法更新示教流程，请重试。") })
                }
            }
        }
        fun confirm(title: String, onConfirm: () -> Unit) {
            dialogHost.showThemed(
                dialogHost.panelDialog().setTitle(title).setNegativeButton("取消", null)
                    .setPositiveButton("确认删除") { _, _ -> onConfirm() },
            )
        }
        panel = GuiTeachingPanel(
            context, dialogHost.palette(), host.isElderUi(), recorder,
            onStart = { goal ->
                val blocked = runtime.startGuiTeaching(goal)
                if (blocked == null) {
                    dialog.dismiss()
                    host.showToast("已开始录制。切换到目标应用操作，完成后返回控机示教流程。")
                } else host.showToast(blocked.message)
            },
            onSave = {
                refresh {
                    when (val result = recorder.save(runtime.guiTeachingStore)) {
                        is GuiTeachingWrite.Accepted -> if (result.merged) "已更新同一任务的示教流程" else "已保存示教流程"
                        is GuiTeachingWrite.Rejected -> result.reason.message
                    }
                }
            },
            onRetry = { refresh() },
            onDelete = { playbook -> confirm("删除这条示教流程？") {
                refresh { runtime.guiTeachingStore.delete(playbook.playbookId); null }
            } },
            onClear = { confirm("清空全部示教流程？") {
                refresh { runtime.guiTeachingStore.clear(); null }
            } },
        )
        dialog = dialogHost.showThemed(dialogHost.panelDialog().setTitle("控机示教流程")
            .setView(ScrollView(context).apply { addView(panel) }).setPositiveButton("关闭", null))
        refresh()
    }

    private fun showRenameSessionDialog(session: ChatSession) {
        val input = EditText(context).apply {
            setSingleLine()
            minHeight = context.dp(48)
            setText(session.title)
        }
        dialogHost.panelDialog().setTitle("重命名会话").setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val nextTitle = input.text.toString().trim()
                runtime.runChatIo {
                    val renamed = runtime.chatHistory.renameSession(session.sessionId, nextTitle)
                    val resolvedTitle = if (renamed && session.sessionId == runtime.activeChatSessionId) {
                        runtime.chatHistory.listSessions().firstOrNull { it.sessionId == session.sessionId }?.title
                            ?: nextTitle.ifBlank { null }
                    } else null
                    mainHandler.post {
                        if (host.isUiAlive()) {
                            if (renamed && session.sessionId == runtime.activeChatSessionId) {
                                host.setTopicTitle(resolvedTitle)
                            }
                            refreshDrawerSessionsAsync()
                        }
                    }
                }
            }
            .let { dialogHost.showThemed(it) }
    }

    private fun showSessionTopicDialog(session: ChatSession) {
        val categories = ChatTopicCategory.entries
        dialogHost.panelDialog()
            .setTitle("选择 Topic 分类")
            .setThemedItems(categories.map { it.labelZh }) { index ->
                val picked = categories[index]
                runtime.runChatIo {
                    runtime.chatHistory.setManualTopicCategory(session.sessionId, picked)
                    mainHandler.post { if (host.isUiAlive()) refreshDrawerSessionsAsync() }
                }
            }
            .let { dialogHost.showThemed(it) }
    }

    private fun showDeleteSessionDialog(session: ChatSession) {
        dialogHost.panelDialog().setTitle("删除会话")
            .setMessage("将永久删除该会话下的消息和通话摘要。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                runtime.runChatIo {
                    runtime.chatHistory.deleteSession(session.sessionId)
                    val clearedActive = ChatSessionUiPolicy.selectionAfterDelete(
                        session.sessionId,
                        runtime.activeChatSessionId,
                    ) == ChatSessionSelectionAction.CLEAR_ACTIVE
                    if (clearedActive) {
                        runtime.selectChatSession(null)
                    }
                    mainHandler.post {
                        if (host.isUiAlive()) {
                            if (clearedActive) host.onSessionChanged(null)
                            refreshDrawerSessionsAsync()
                            reloadChatTimelineAsync()
                        }
                    }
                }
            }
            .let { dialogHost.showThemed(it) }
    }

    private fun AlertDialog.Builder.setThemedItems(
        labels: List<String>,
        onClick: (Int) -> Unit,
    ): AlertDialog.Builder = dialogHost.setThemedItems(this, labels, onClick)

    private data class TimelineLoad(val sessionId: String, val messages: List<ChatMessage>, val title: String?)
    private data class SessionListLoad(val activeSessionId: String, val sessions: List<ChatSession>)
}
