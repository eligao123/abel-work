package org.mobileagent.v2.app.ui.memory

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.widget.LinearLayout
import android.widget.ScrollView
import org.mobileagent.v2.app.MainDialogHost
import org.mobileagent.v2.app.TaskRuntime
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.chat.SoulDocumentPartitioner
import org.mobileagent.v2.app.chat.SoulVersion
import org.mobileagent.v2.app.memory.AgentLesson
import org.mobileagent.v2.app.memory.MemoryRuntimeLocator
import org.mobileagent.v2.app.memory.MemoryRuntimeModule
import org.mobileagent.v2.app.memory.WorkstreamDraft
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.memory.WorkstreamStatus
import org.mobileagent.v2.app.memory.WorkstreamWriteResult
import org.mobileagent.v2.app.rag.MemoryRagSearchController
import org.mobileagent.v2.app.ui.widget.MarsSoulArchiveView

internal interface MemoryHubUiHost {
    fun isUiAlive(): Boolean
    fun isElderUi(): Boolean
    fun showToast(message: String)
    fun onContinueWorkstream(sessionId: String, prompt: String)
    fun onPinnedWorkstreamsChanged(pinned: List<WorkstreamState>)
    fun openGuiTeaching()
}

/** Coordinates the four-pane memory hub, pinned capsules and coordinator delegation. */
internal class MemoryHubUiController(
    private val context: Context,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val dialogHost: MainDialogHost,
    private val host: MemoryHubUiHost,
) {
    private var uiState = MemoryHubUiState()
    private var pinnedCache: List<WorkstreamState> = emptyList()
    private var hubView: MarsSoulArchiveView? = null
    private var hubDialog: AlertDialog? = null

    private val importHost = object : MemoryHubImportHost {
        override fun isUiAlive(): Boolean = host.isUiAlive()

        override fun showToast(message: String) = host.showToast(message)

        override fun loadSnapshot(): MemoryHubSnapshot = this@MemoryHubUiController.loadSnapshot()

        override fun currentUiState(): MemoryHubUiState = uiState

        override fun updateUiState(state: MemoryHubUiState) {
            uiState = state
        }

        override fun onPinnedSnapshotsRefreshed(pinned: List<WorkstreamState>) = updatePinned(pinned)

        override fun onImportDialogClosed() = refreshPinnedWorkstreams()
    }

    private val importCoordinator = MemoryHubImportCoordinator(
        context, runtime, mainHandler, dialogHost, importHost,
    )

    private val handoffCoordinator = MemoryHubHandoffCoordinator(
        context, runtime, mainHandler, dialogHost, host,
        snapshotLoader = { loadSnapshot() },
        uiStateProvider = { uiState },
        onTemplateSelected = { template -> uiState = uiState.selectHandoffTemplate(template) },
        onOpenImportDialog = { importCoordinator.openImportDialog() },
    )

    val pinnedWorkstreamsSnapshot: List<WorkstreamState> get() = pinnedCache

    fun openSoulArchiveDialog() = openMemoryHub()

    fun openMemoryHub(initialSection: MemoryHubSection? = null) {
        runtime.runChatIo {
            val loaded = runCatching { loadSnapshot() }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                loaded.onSuccess { snapshot -> showHubDialog(snapshot, initialSection) }
                    .onFailure { host.showToast("暂时无法读取记忆中枢。") }
            }
        }
    }

    fun refreshPinnedWorkstreams() {
        runtime.runChatIo {
            val loaded = runCatching { currentModule()?.workstreamStore?.listPinnedActive(3).orEmpty() }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                loaded.onSuccess { pinned ->
                    pinnedCache = pinned
                    host.onPinnedWorkstreamsChanged(pinned)
                }
            }
        }
    }

    fun continueWorkstream(state: WorkstreamState) {
        val prompt = buildResumePrompt(state)
        runtime.runChatIo {
            val created = runCatching {
                runtime.chatHistory.createSession(state.title.take(40).ifBlank { "续接任务" }).also {
                    runtime.selectChatSession(it.sessionId)
                }
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                created.onSuccess { session ->
                    handoffCoordinator.bindSession(session.sessionId, state.workstreamId)
                    hubDialog?.dismiss()
                    handoffCoordinator.dismissDialog()
                    importCoordinator.dismissDialog()
                    host.onContinueWorkstream(session.sessionId, prompt)
                    host.showToast("已在新对话续接「${state.title}」")
                }.onFailure { host.showToast("暂时无法新建续接对话。") }
            }
        }
    }

    fun openHandoffDialog(initialWorkstream: WorkstreamState? = null) =
        handoffCoordinator.openHandoffDialog(initialWorkstream)

    fun openImportDialog() = importCoordinator.openImportDialog()

    private fun loadSnapshot(): MemoryHubSnapshot {
        val module = currentModule() ?: error("memory runtime unavailable")
        val workspaceStates = module.workstreamStore.list()
        val document = module.soulDocument.document()
        val versions = module.soulDocument.versions()
        val lessons = module.agentLessonStore.list()
        val temporary = buildTemporarySnapshot()
        return MemoryHubSnapshot(
            module = module,
            systemBaseline = document.systemBaseline,
            userEditable = document.userEditable,
            autoMemory = document.autoMemory,
            versions = versions,
            lessons = lessons,
            workstreams = workspaceStates,
            namespaceNotes = loadNamespaceNotes(module, workspaceStates),
            temporarySnapshot = temporary,
        )
    }

    private fun currentModule(): MemoryRuntimeModule? {
        runCatching { runtime.soulDocument }
        return MemoryRuntimeLocator.current()
    }

    private fun loadNamespaceNotes(
        module: MemoryRuntimeModule,
        workstreams: List<WorkstreamState>,
    ): List<Pair<String, String>> {
        val namespaces = (workstreams.map { it.memoryNamespace } + "ns_general").distinct()
        return namespaces.mapNotNull { namespace ->
            val summary = runCatching {
                runtime.languageNoteStore.listNotes(namespace, limit = 5)
                    .joinToString("；") { it.term.ifBlank { it.explanation } }
            }.getOrDefault("").ifBlank {
                runCatching { runtime.languageNoteStore.recallPromptMemory(namespace, limit = 5, charBudget = 300) }
                    .getOrDefault("")
            }
            summary.trim().takeIf(String::isNotEmpty)?.let { namespace to it.take(160) }
        }
    }

    private fun buildTemporarySnapshot(): WorkstreamState? {
        val sessionId = runtime.activeChatSessionId ?: return null
        val session = runCatching {
            runtime.chatHistory.listSessions().firstOrNull { it.sessionId == sessionId }
        }.getOrNull()
        val messages = runCatching { runtime.chatHistory.loadMessages(sessionId, limit = 12) }.getOrNull().orEmpty()
        if (messages.isEmpty()) return null
        val lastUser = messages.firstOrNull { it.role == ChatRole.USER }?.content?.trim()?.take(120).orEmpty()
        val rawId = "session-" + sessionId.lowercase().replace(Regex("[^a-z0-9_-]"), "-")
        val safeId = rawId.take(48).trim('-').takeIf(MemoryHubUiPolicy::isValidWorkstreamId) ?: "session-temp"
        val now = System.currentTimeMillis()
        return WorkstreamState(
            workstreamId = safeId,
            title = session?.title?.ifBlank { "当前对话" } ?: "当前对话",
            status = WorkstreamStatus.ACTIVE,
            pinned = false,
            goalSummary = "",
            currentCheckpoint = lastUser.ifBlank { "当前对话进行中" },
            nextAction = "继续当前对话",
            hardConstraints = "",
            memoryNamespace = WorkstreamDraft.DEFAULT_MEMORY_NAMESPACE,
            createdAtMs = session?.createdAtMs ?: now,
            updatedAtMs = session?.updatedAtMs ?: now,
        )
    }

    private fun showHubDialog(snapshot: MemoryHubSnapshot, initialSection: MemoryHubSection?) {
        hubDialog?.dismiss()
        val palette = dialogHost.palette()
        val elder = host.isElderUi()
        uiState = uiState.copy(elderCare = elder, section = MemoryHubUiPolicy.defaultSection(elder, initialSection))
        val handoffView = handoffCoordinator.createEmbeddedView(palette, snapshot) { hubDialog?.dismiss() }
        lateinit var view: MarsSoulArchiveView
        val workstreamCallbacks = object : MemoryHubWorkstreamCallbacks {
            override fun onSaveWorkstream(draft: WorkstreamDraft) = saveWorkstream(view, draft)
            override fun onResumeWorkstream(state: WorkstreamState) = continueWorkstream(state)
            override fun onTogglePinWorkstream(state: WorkstreamState) = togglePin(view, state)
            override fun onHandoffWorkstream(state: WorkstreamState) {
                hubDialog?.dismiss()
                openHandoffDialog(state)
            }
            override fun onDeleteWorkstream(state: WorkstreamState) = confirmDeleteWorkstream(view, state)
            override fun onDeleteLesson(lessonId: String) = mutateLessons(view) {
                it.agentLessonStore.delete(lessonId)
                "经验已删除"
            }
            override fun onClearLessons() = mutateLessons(view) {
                it.agentLessonStore.clear()
                "自主经验已清空"
            }
        }
        view = MarsSoulArchiveView(
            context, palette, snapshot.document(),
            onSave = { text -> mutateSoul(view, "偏好已保存") { it.soulDocument.saveEditable(text) } },
            onDelete = { entry -> mutateSoul(view, "记忆已删除") { it.soulDocument.deleteAutoMemory(entry) } },
            lessons = snapshot.lessons,
            onDeleteLesson = { lessonId -> mutateLessons(view) {
                it.agentLessonStore.delete(lessonId)
                "经验已删除"
            } },
            onClearLessons = { mutateLessons(view) {
                it.agentLessonStore.clear()
                "自主经验已清空"
            } },
            onOpenTeaching = {
                hubDialog?.dismiss()
                host.openGuiTeaching()
            },
            versions = snapshot.versions,
            onRollbackVersion = { version -> rollbackSoul(view, version) },
            workstreams = snapshot.workstreams,
            namespaceNotes = snapshot.namespaceNotes,
            elderCare = elder,
            initialSection = uiState.section,
            workstreamCallbacks = workstreamCallbacks,
            handoffContent = handoffView,
        )
        val searchSection = MemoryRagSearchSection(
            context = context,
            palette = palette,
            searchRunner = { query ->
                val module = currentModule() ?: error("memory runtime unavailable")
                module.memoryRagIndexService.search(
                    query = query,
                    provider = module.currentEmbeddingProvider(),
                    topK = MemoryRagSearchController.DEFAULT_TOP_K,
                )
            },
            syncRunner = {
                val module = currentModule() ?: error("memory runtime unavailable")
                module.memoryRagIndexService.syncIndex(provider = module.currentEmbeddingProvider())
            },
            runBackground = { task -> runtime.runChatIo(task) },
            postMain = { task -> mainHandler.post { task() } },
            isUiAlive = { host.isUiAlive() && hubDialog?.isShowing == true },
        )
        val hubContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(searchSection, LinearLayout.LayoutParams(-1, -2))
            addView(view, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = dialogHost.panelDialog()
            .setTitle("记忆中枢")
            .setView(ScrollView(context).apply { addView(hubContent) })
            .setPositiveButton("关闭", null)
        hubView = view
        hubDialog = dialogHost.showThemed(dialog, onDismiss = {
            if (hubView === view) {
                hubView = null
                hubDialog = null
            }
        })
        updatePinned(snapshot.workstreams.filter { it.pinned && it.status == WorkstreamStatus.ACTIVE })
    }

    private fun mutateSoul(
        view: MarsSoulArchiveView,
        successMessage: String,
        action: (MemoryRuntimeModule) -> Unit,
    ) {
        view.setSaving(true)
        runtime.runChatIo {
            val result = runCatching {
                val module = currentModule() ?: error("memory runtime unavailable")
                action(module)
                Triple(module.soulDocument.document(), module.soulDocument.versions(), module.agentLessonStore.list())
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                view.setSaving(false)
                result.onSuccess { (document, versions, lessons) ->
                    view.bind(document, updateEditor = true)
                    view.bindVersions(versions)
                    view.bindLessons(lessons)
                }.onFailure {
                    host.showToast((it as? IllegalArgumentException)?.message ?: "偏好档案暂时无法写入。")
                }
                if (result.isSuccess) host.showToast(successMessage)
            }
        }
    }

    private fun rollbackSoul(view: MarsSoulArchiveView, version: SoulVersion) {
        view.setSaving(true)
        runtime.runChatIo {
            val result = runCatching {
                val module = currentModule() ?: error("memory runtime unavailable")
                if (!module.soulDocument.rollbackToVersion(version.version)) error("rollback failed")
                val document = module.soulDocument.document()
                val versions = module.soulDocument.versions()
                val lessons = module.agentLessonStore.list()
                Triple(document, versions, lessons)
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                view.setSaving(false)
                result.onSuccess { (document, versions, lessons) ->
                    view.bind(document, updateEditor = true)
                    view.bindVersions(versions)
                    view.bindLessons(lessons)
                    host.showToast("已回滚至 v${version.version}")
                }.onFailure {
                    host.showToast("回滚失败")
                }
            }
        }
    }

    private fun mutateLessons(
        view: MarsSoulArchiveView,
        action: (MemoryRuntimeModule) -> String,
    ) {
        view.setSaving(true)
        runtime.runChatIo {
            val result = runCatching {
                val module = currentModule() ?: error("memory runtime unavailable")
                val message = action(module)
                val lessons = module.agentLessonStore.list()
                val workstreams = module.workstreamStore.list()
                Triple(message, lessons, loadNamespaceNotes(module, workstreams))
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                view.setSaving(false)
                result.onSuccess { (message, lessons, notes) ->
                    view.bindLessons(lessons, notes)
                    host.showToast(message)
                }.onFailure { host.showToast("自主经验暂时无法写入。") }
            }
        }
    }

    private fun saveWorkstream(view: MarsSoulArchiveView, draft: WorkstreamDraft) {
        view.setSaving(true)
        runtime.runChatIo {
            val result = runCatching {
                val module = currentModule() ?: error("memory runtime unavailable")
                val write = module.workstreamStore.upsert(draft)
                Triple(write, module.workstreamStore.list(), module.workstreamStore.listPinnedActive(3))
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                view.setSaving(false)
                result.onSuccess { (write, all, pinned) ->
                    when (write) {
                        is WorkstreamWriteResult.Accepted -> {
                            view.bindWorkstreams(all)
                            updatePinned(pinned)
                            host.showToast("任务已保存")
                        }
                        is WorkstreamWriteResult.Rejected -> host.showToast("无法保存任务：${write.reason}")
                    }
                }.onFailure { host.showToast("任务暂时无法保存。") }
            }
        }
    }

    private fun togglePin(view: MarsSoulArchiveView, state: WorkstreamState) {
        runtime.runChatIo {
            val result = runCatching {
                val module = currentModule() ?: error("memory runtime unavailable")
                module.workstreamStore.setPinned(state.workstreamId, !state.pinned)
                Triple(module.workstreamStore.list(), module.workstreamStore.listPinnedActive(3), !state.pinned)
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                result.onSuccess { (all, pinned, nextPinned) ->
                    view.bindWorkstreams(all)
                    updatePinned(pinned)
                    host.showToast(if (nextPinned) "已置顶任务" else "已取消置顶")
                }.onFailure { host.showToast("置顶状态暂时无法更新。") }
            }
        }
    }

    private fun confirmDeleteWorkstream(view: MarsSoulArchiveView, state: WorkstreamState) {
        dialogHost.showThemed(
            dialogHost.panelDialog()
                .setTitle("删除任务")
                .setMessage("确认删除「${state.title}」？该任务账本将被移除，已沉淀经验不受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ ->
                    runtime.runChatIo {
                        val result = runCatching {
                            val module = currentModule() ?: error("memory runtime unavailable")
                            module.workstreamStore.delete(state.workstreamId)
                            Triple(module.workstreamStore.list(), module.workstreamStore.listPinnedActive(3), true)
                        }
                        mainHandler.post {
                            if (!host.isUiAlive()) return@post
                            result.onSuccess { (all, pinned, _) ->
                                view.bindWorkstreams(all)
                                updatePinned(pinned)
                                host.showToast("任务已删除")
                            }.onFailure { host.showToast("任务暂时无法删除。") }
                        }
                    }
                },
        )
    }

    private fun updatePinned(pinned: List<WorkstreamState>) {
        val active = pinned.filter { it.pinned && it.status == WorkstreamStatus.ACTIVE }.take(3)
        pinnedCache = active
        host.onPinnedWorkstreamsChanged(active)
    }

    private fun buildResumePrompt(state: WorkstreamState): String = buildString {
        append("继续任务「").append(state.title).append("」（").append(state.workstreamId).append("）\n")
        append("当前坐标：").append(state.currentCheckpoint.ifBlank { "未填写" }).append('\n')
        append("下一步：").append(state.nextAction.ifBlank { "未填写" }).append('\n')
        if (state.hardConstraints.isNotBlank()) append("硬性约束：").append(state.hardConstraints).append('\n')
        append("请先确认当前进度，再接着推进下一步。")
    }
}
