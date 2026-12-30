package org.mobileagent.v2.app.ui.memory

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.os.Handler
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import org.mobileagent.v2.app.MainDialogHost
import org.mobileagent.v2.app.TaskRuntime
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.chat.SoulDocumentPartitioner
import org.mobileagent.v2.app.chat.SoulVersion
import org.mobileagent.v2.app.memory.AgentLesson
import org.mobileagent.v2.app.memory.MemoryRuntimeLocator
import org.mobileagent.v2.app.memory.MemoryRuntimeModule
import org.mobileagent.v2.app.memory.SpaceCard
import org.mobileagent.v2.app.memory.SpaceCardKind
import org.mobileagent.v2.app.memory.SpaceCardWriteResult
import org.mobileagent.v2.app.memory.SpaceChecklistItem
import org.mobileagent.v2.app.memory.SpaceChecklistWriteResult
import org.mobileagent.v2.app.memory.SpaceProgress
import org.mobileagent.v2.app.memory.WorkstreamDraft
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.memory.WorkstreamStatus
import org.mobileagent.v2.app.memory.WorkstreamWriteResult
import org.mobileagent.v2.app.proactive.ProactiveWatcherDraft
import org.mobileagent.v2.app.proactive.ProactiveWatcherStore
import org.mobileagent.v2.app.proactive.ProactiveWatcherWriteResult
import org.mobileagent.v2.app.proactive.WatcherKind
import org.mobileagent.v2.app.rag.MemoryRagSearchController
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.app.ui.widget.MarsSegmentedControlView
import org.mobileagent.v2.app.ui.widget.MarsSoulArchiveView

internal fun plainMemoryHubSectionLabel(section: MemoryHubSection): String = when (section) {
    MemoryHubSection.WORKSTREAMS -> "空间"
    MemoryHubSection.IDENTITY -> "偏好"
    MemoryHubSection.LESSONS -> "经验"
    MemoryHubSection.HANDOFF -> "导出"
}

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
    @Volatile private var spaceProgressCache: Map<String, SpaceProgress> = emptyMap()
    private var hubView: MarsSoulArchiveView? = null
    private var hubDialog: AlertDialog? = null
    private var spaceDialog: AlertDialog? = null
    private var spaceView: SpaceDetailSheetView? = null
    private var spaceWatcherIdSequence = 0L

    private data class SpaceBoardContent(
        val checklist: List<SpaceChecklistItem>,
        val cards: List<SpaceCard>,
        val watcherCount: Int,
    )

    private data class SpaceBoardMutationOutcome(
        val rejection: String?,
        val content: SpaceBoardContent,
        val workstreams: List<WorkstreamState>,
        val progress: Map<String, SpaceProgress>,
    )

    private data class WorkstreamSnapshotOutcome(
        val all: List<WorkstreamState>,
        val pinned: List<WorkstreamState>,
        val progress: Map<String, SpaceProgress>,
    )

    private data class SaveWorkstreamOutcome(
        val write: WorkstreamWriteResult,
        val snapshot: WorkstreamSnapshotOutcome,
        val seedRejection: String?,
    )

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
        runtime.runChatIo {
            val prompt = runCatching { buildResumePrompt(state) }.getOrElse { baseResumePrompt(state) }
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
                    spaceDialog?.dismiss()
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
        spaceProgressCache = runCatching {
            module.spaceChecklistStore.progressByWorkstream(workspaceStates.map { it.workstreamId })
        }.getOrDefault(emptyMap())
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
            override fun onSaveWorkstream(draft: WorkstreamDraft) = saveWorkstream(view, draft, null)
            override fun onSaveWorkstream(draft: WorkstreamDraft, template: SpaceTemplate?) =
                saveWorkstream(view, draft, template)
            override fun onResumeWorkstream(state: WorkstreamState) = continueWorkstream(state)
            override fun onTogglePinWorkstream(state: WorkstreamState) = togglePin(view, state)
            override fun onHandoffWorkstream(state: WorkstreamState) {
                hubDialog?.dismiss()
                openHandoffDialog(state)
            }
            override fun onOpenSpaceBoard(state: WorkstreamState) = openSpaceBoard(state)
            override fun onDeleteWorkstream(state: WorkstreamState) = confirmDeleteWorkstream(view, state)
            override fun onDeleteLesson(lessonId: String) = mutateLessons(view) {
                it.agentLessonStore.delete(lessonId)
                "经验已删除"
            }
            override fun onClearLessons() = mutateLessons(view) {
                it.agentLessonStore.clear()
                "自主经验已清空"
            }
            override fun progressForWorkstream(workstreamId: String): SpaceProgress =
                spaceProgressCache[workstreamId] ?: SpaceProgress.EMPTY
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
            developerMode = isDeveloperModeEnabled(),
        )
        applyPlainHubTabLabels(view, elder)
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
            developerMode = view.developerModeEnabled,
        )
        val hubContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(searchSection, LinearLayout.LayoutParams(-1, -2))
            addView(view, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = dialogHost.panelDialog()
            .setTitle("记忆中枢")
            .setView(ScrollView(context).apply {
                clipToPadding = false
                setPadding(0, 0, 0, dp(16))
                addView(hubContent)
            })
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

    /**
     * MarsSoulArchiveView labels its tabs from the shared MemoryHubSection enum. Relabel the
     * segmented control's tab views in place so the hub reads 空间 / 偏好 / 经验 / 导出; the
     * original click wiring still switches panes by index.
     */
    private fun applyPlainHubTabLabels(view: MarsSoulArchiveView, elderCare: Boolean) {
        val segment = view.getChildAt(0) as? MarsSegmentedControlView ?: return
        val sections = MemoryHubUiPolicy.visibleSections(elderCare)
        if (segment.childCount != sections.size) return
        sections.forEachIndexed { index, section ->
            (segment.getChildAt(index) as? TextView)?.text = plainMemoryHubSectionLabel(section)
        }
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
                    host.showToast((it as? IllegalArgumentException)?.message ?: "个人偏好档案暂时无法写入。")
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

    private fun loadWorkstreamSnapshot(module: MemoryRuntimeModule): WorkstreamSnapshotOutcome {
        val all = module.workstreamStore.list()
        val pinned = module.workstreamStore.listPinnedActive(3)
        val progress = module.spaceChecklistStore.progressByWorkstream(all.map { it.workstreamId })
        return WorkstreamSnapshotOutcome(all, pinned, progress)
    }

    private fun saveWorkstream(
        view: MarsSoulArchiveView,
        draft: WorkstreamDraft,
        template: SpaceTemplate?,
    ) {
        view.setSaving(true)
        runtime.runChatIo {
            val result = runCatching {
                val module = currentModule() ?: error("memory runtime unavailable")
                val write = module.workstreamStore.upsert(draft)
                var seedRejection: String? = null
                if (write is WorkstreamWriteResult.Accepted &&
                    template != null &&
                    template.starterChecklist.isNotEmpty()
                ) {
                    val seedResults = module.spaceChecklistStore.seedTemplateItems(
                        draft.workstreamId,
                        template.starterChecklist,
                    )
                    seedRejection = seedResults.filterIsInstance<SpaceChecklistWriteResult.Rejected>()
                        .firstOrNull()?.reason
                }
                SaveWorkstreamOutcome(write, loadWorkstreamSnapshot(module), seedRejection)
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                view.setSaving(false)
                result.onSuccess { outcome ->
                    spaceProgressCache = outcome.snapshot.progress
                    when (val write = outcome.write) {
                        is WorkstreamWriteResult.Accepted -> {
                            view.bindWorkstreams(outcome.snapshot.all)
                            updatePinned(outcome.snapshot.pinned)
                            val seedRejection = outcome.seedRejection
                            host.showToast(
                                if (seedRejection == null) "空间已保存"
                                else "空间已保存，但模板清单未写入：$seedRejection",
                            )
                        }
                        is WorkstreamWriteResult.Rejected -> host.showToast("无法保存空间：${write.reason}")
                    }
                }.onFailure { host.showToast("空间暂时无法保存。") }
            }
        }
    }

    private fun togglePin(view: MarsSoulArchiveView, state: WorkstreamState) {
        runtime.runChatIo {
            val result = runCatching {
                val module = currentModule() ?: error("memory runtime unavailable")
                module.workstreamStore.setPinned(state.workstreamId, !state.pinned)
                loadWorkstreamSnapshot(module) to !state.pinned
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                result.onSuccess { (snapshot, nextPinned) ->
                    spaceProgressCache = snapshot.progress
                    view.bindWorkstreams(snapshot.all)
                    updatePinned(snapshot.pinned)
                    host.showToast(if (nextPinned) "已置顶空间" else "已取消置顶")
                }.onFailure { host.showToast("置顶状态暂时无法更新。") }
            }
        }
    }

    private fun confirmDeleteWorkstream(view: MarsSoulArchiveView, state: WorkstreamState) {
        dialogHost.showThemed(
            dialogHost.panelDialog()
                .setTitle("删除空间")
                .setMessage("确认删除「${state.title}」？该空间账本将被移除，已沉淀经验不受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ ->
                    runtime.runChatIo {
                        val result = runCatching {
                            val module = currentModule() ?: error("memory runtime unavailable")
                            module.workstreamStore.delete(state.workstreamId)
                            module.spaceChecklistStore.deleteForWorkstream(state.workstreamId)
                            module.proactiveWatcherStore.clearWorkstreamLink(state.workstreamId)
                            loadWorkstreamSnapshot(module)
                        }
                        mainHandler.post {
                            if (!host.isUiAlive()) return@post
                            result.onSuccess { snapshot ->
                                spaceProgressCache = snapshot.progress
                                view.bindWorkstreams(snapshot.all)
                                updatePinned(snapshot.pinned)
                                host.showToast("空间已删除")
                            }.onFailure { host.showToast("空间暂时无法删除。") }
                        }
                    }
                },
        )
    }

    private fun loadSpaceBoardContent(
        module: MemoryRuntimeModule,
        workstreamId: String,
    ): SpaceBoardContent = SpaceBoardContent(
        checklist = module.spaceChecklistStore.listChecklist(workstreamId),
        cards = module.spaceChecklistStore.listCards(workstreamId),
        watcherCount = module.proactiveWatcherStore.countForWorkstream(workstreamId),
    )

    private fun openSpaceBoard(state: WorkstreamState) {
        spaceDialog?.dismiss()
        val palette = dialogHost.palette()
        val elder = host.isElderUi()
        lateinit var sheet: SpaceDetailSheetView
        val callbacks = object : SpaceDetailSheetView.Callbacks {
            override fun onToggleChecklistItem(itemId: String, checked: Boolean) =
                mutateSpaceBoard(sheet, state, "已更新清单") { module ->
                    if (module.spaceChecklistStore.setChecklistChecked(itemId, checked)) {
                        null
                    } else {
                        "无法更新清单：清单项不存在"
                    }
                }

            override fun onAddChecklistItem(text: String) =
                mutateSpaceBoard(sheet, state, "已添加清单") { module ->
                    when (val result = module.spaceChecklistStore.addChecklistItem(state.workstreamId, text)) {
                        is SpaceChecklistWriteResult.Accepted -> null
                        is SpaceChecklistWriteResult.Rejected -> "无法添加清单：${result.reason}"
                    }
                }

            override fun onDeleteChecklistItem(itemId: String) =
                mutateSpaceBoard(sheet, state, "清单已删除") { module ->
                    if (module.spaceChecklistStore.deleteChecklistItem(itemId)) {
                        null
                    } else {
                        "无法删除清单：清单项不存在"
                    }
                }

            override fun onAddCard(kind: SpaceCardKind, title: String, detail: String) =
                mutateSpaceBoard(sheet, state, "已添加卡片") { module ->
                    when (
                        val result = module.spaceChecklistStore.upsertCard(
                            workstreamId = state.workstreamId,
                            kind = kind,
                            title = title,
                            detail = detail,
                        )
                    ) {
                        is SpaceCardWriteResult.Accepted -> null
                        is SpaceCardWriteResult.Rejected -> "无法添加卡片：${result.reason}"
                    }
                }

            override fun onDeleteCard(cardId: String) =
                mutateSpaceBoard(sheet, state, "卡片已删除") { module ->
                    if (module.spaceChecklistStore.deleteCard(cardId)) {
                        null
                    } else {
                        "无法删除卡片：卡片不存在"
                    }
                }

            override fun onContinueInChat() {
                spaceDialog?.dismiss()
                continueWorkstream(state)
            }

            override fun onCreateSpaceWatcher() {
                showCreateSpaceWatcherDialog(sheet, state)
            }
        }
        sheet = SpaceDetailSheetView(context, palette, elder, callbacks)
        val scroll = ScrollView(context).apply {
            clipToPadding = false
            setPadding(0, 0, 0, dp(16))
            addView(sheet)
        }
        val dialog = dialogHost.panelDialog()
            .setTitle("空间看板")
            .setView(scroll)
            .setPositiveButton("关闭", null)
        spaceView = sheet
        spaceDialog = dialogHost.showThemed(dialog, onDismiss = {
            if (spaceView === sheet) {
                spaceView = null
                spaceDialog = null
            }
        })
        sheet.renderLoading()
        runtime.runChatIo {
            val loaded = runCatching {
                val module = currentModule() ?: error("memory runtime unavailable")
                loadSpaceBoardContent(module, state.workstreamId)
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                if (spaceView !== sheet) return@post
                loaded.onSuccess { content ->
                    sheet.render(state, content.checklist, content.cards, content.watcherCount)
                }.onFailure { sheet.renderError("暂时无法读取空间看板，请稍后重试。") }
            }
        }
    }

    private fun showCreateSpaceWatcherDialog(
        sheet: SpaceDetailSheetView,
        state: WorkstreamState,
    ) {
        val palette = dialogHost.palette()
        val elder = host.isElderUi()
        fun input(hintText: String, inputType: Int, initial: String = ""): EditText =
            EditText(context).apply {
                hint = hintText
                this.inputType = inputType
                textSize = if (elder) 17f else 15f
                val minPx = dp(48)
                minHeight = minPx
                minimumHeight = minPx
                minimumWidth = minPx
                setTextColor(palette.textPrimary)
                setHintTextColor(palette.textHint)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = MarsDrawables.roundedRect(
                    context,
                    palette.surfaceInput,
                    palette.border,
                    MarsShape.TABLE_RADIUS_DP,
                )
                setText(initial)
            }

        val titleInput = input("守望名称", InputType.TYPE_CLASS_TEXT, state.title.trim())
        val typeLabel = TextView(context).apply {
            text = "守望类型"
            textSize = if (elder) 15f else 13f
            setTextColor(palette.textSecondary)
        }
        val typeGroup = RadioGroup(context).apply {
            orientation = RadioGroup.VERTICAL
        }
        val kindOptions = listOf(
            WatcherKind.REMINDER to "定时提醒",
            WatcherKind.URL_CHANGE to "网页变化追踪",
            WatcherKind.HOST_WATCHER to "宿主机守望",
        )
        val kindButtons = kindOptions.map { (kind, label) ->
            RadioButton(context).apply {
                id = View.generateViewId()
                tag = kind
                text = label
                textSize = if (elder) 17f else 15f
                minimumHeight = dp(48)
                setTextColor(palette.textPrimary)
                buttonTintList = ColorStateList.valueOf(palette.textSecondary)
            }
        }
        kindOptions.indices.forEach { index ->
            typeGroup.addView(
                kindButtons[index],
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        kindButtons.first().isChecked = true
        val targetInput = input(kindTargetHint(WatcherKind.REMINDER), InputType.TYPE_CLASS_TEXT)
        typeGroup.setOnCheckedChangeListener { _, checkedId ->
            val kind = typeGroup.findViewById<RadioButton>(checkedId)?.tag as? WatcherKind
                ?: return@setOnCheckedChangeListener
            targetInput.hint = kindTargetHint(kind)
        }
        val intervalInput = input(
            "间隔（分钟）",
            InputType.TYPE_CLASS_NUMBER,
            ProactiveWatcherStore.DEFAULT_INTERVAL_MINUTES.toString(),
        )
        val errorView = TextView(context).apply {
            textSize = if (elder) 15f else 13f
            setTextColor(palette.inkDanger)
            visibility = View.GONE
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = MarsDrawables.roundedRect(
                context,
                palette.badgeContainer(MarsSemantic.DANGER),
                palette.accentDanger,
                MarsShape.ERROR_BANNER_RADIUS_DP,
            )
        }
        fun showError(message: String) {
            errorView.text = message
            errorView.visibility = View.VISIBLE
        }

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(titleInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                typeLabel,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                },
            )
            addView(typeGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                targetInput,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                },
            )
            addView(
                intervalInput,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                },
            )
            addView(errorView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val scroll = ScrollView(context).apply {
            clipToPadding = false
            setPadding(0, 0, 0, dp(16))
            addView(content)
        }
        val dialog = dialogHost.showThemed(
            dialogHost.panelDialog()
                .setTitle("为此空间新建守望")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null),
        )
        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        var saving = false
        saveButton.setOnClickListener {
            if (saving) return@setOnClickListener
            val title = titleInput.text?.toString()?.trim().orEmpty()
            if (title.isEmpty()) {
                showError("请输入守望名称。")
                return@setOnClickListener
            }
            val checkedKind = typeGroup.findViewById<RadioButton>(typeGroup.checkedRadioButtonId)?.tag as? WatcherKind
            val kind = checkedKind ?: WatcherKind.REMINDER
            val target = targetInput.text?.toString()?.trim().orEmpty()
            val interval = intervalInput.text?.toString()?.trim()?.toIntOrNull()
                ?: ProactiveWatcherStore.DEFAULT_INTERVAL_MINUTES
            val draft = ProactiveWatcherDraft(
                watcherId = newSpaceWatcherId(kind),
                title = title,
                kind = kind,
                target = target,
                intervalMinutes = interval,
                enabled = true,
                workstreamId = state.workstreamId,
            )
            errorView.visibility = View.GONE
            saving = true
            saveButton.isEnabled = false
            runtime.runChatIo {
                val result = runCatching {
                    val module = currentModule() ?: error("memory runtime unavailable")
                    val write = module.proactiveWatcherStore.upsert(draft)
                    val content = if (write is ProactiveWatcherWriteResult.Accepted) {
                        loadSpaceBoardContent(module, state.workstreamId)
                    } else {
                        null
                    }
                    write to content
                }
                mainHandler.post {
                    if (!host.isUiAlive()) return@post
                    result.onSuccess { (write, content) ->
                        when (write) {
                            is ProactiveWatcherWriteResult.Accepted -> {
                                dialog.dismiss()
                                if (spaceView === sheet && content != null) {
                                    sheet.render(state, content.checklist, content.cards, content.watcherCount)
                                }
                                host.showToast("已创建空间守望")
                            }
                            is ProactiveWatcherWriteResult.Rejected -> {
                                saving = false
                                saveButton.isEnabled = true
                                showError("无法保存守望：${spaceWatcherRejectMessage(write.reason)}")
                            }
                        }
                    }.onFailure {
                        saving = false
                        saveButton.isEnabled = true
                        showError("守望暂时无法保存，请稍后重试。")
                    }
                }
            }
        }
    }

    private fun newSpaceWatcherId(kind: WatcherKind): String {
        val prefix = when (kind) {
            WatcherKind.REMINDER -> "rem"
            WatcherKind.URL_CHANGE -> "url"
            WatcherKind.HOST_WATCHER -> "host"
            WatcherKind.DAILY_BRIEF -> "brief"
        }
        spaceWatcherIdSequence += 1L
        return "ws-$prefix-${System.currentTimeMillis().toString(36)}-$spaceWatcherIdSequence"
    }

    private fun kindTargetHint(kind: WatcherKind): String = when (kind) {
        WatcherKind.REMINDER -> "提醒备注（可留空）"
        WatcherKind.URL_CHANGE -> "网页链接（仅支持公网 https://）"
        WatcherKind.HOST_WATCHER -> "宿主机守望编号（可留空）"
        WatcherKind.DAILY_BRIEF -> "每日简报备注（可留空）"
    }

    private fun spaceWatcherRejectMessage(reason: String): String = when (reason) {
        ProactiveWatcherStore.REASON_INVALID_ID -> "守望标识无效，请重试。"
        ProactiveWatcherStore.REASON_INVALID_TITLE -> "守望名称不能为空且不能包含控制字符。"
        ProactiveWatcherStore.REASON_INVALID_TARGET -> "目标格式无效：网页变化追踪仅支持公网 https 链接。"
        ProactiveWatcherStore.REASON_INVALID_WORKSTREAM_ID -> "空间标识无效，无法关联到此空间。"
        ProactiveWatcherStore.REASON_LIMIT_EXCEEDED -> "守望数量已达上限，请先删除不再需要的守望。"
        ProactiveWatcherStore.REASON_TAINTED_CONTENT -> "内容包含不安全指令，已拒绝保存。"
        ProactiveWatcherStore.REASON_SENSITIVE_CONTENT -> "内容包含敏感信息，已拒绝保存。"
        else -> reason
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun mutateSpaceBoard(
        sheet: SpaceDetailSheetView,
        state: WorkstreamState,
        successMessage: String?,
        action: (MemoryRuntimeModule) -> String?,
    ) {
        runtime.runChatIo {
            val result = runCatching {
                val module = currentModule() ?: error("memory runtime unavailable")
                val rejection = action(module)
                val content = loadSpaceBoardContent(module, state.workstreamId)
                val snapshot = loadWorkstreamSnapshot(module)
                SpaceBoardMutationOutcome(
                    rejection = rejection,
                    content = content,
                    workstreams = snapshot.all,
                    progress = snapshot.progress,
                )
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                result.onSuccess { outcome ->
                    spaceProgressCache = outcome.progress
                    hubView?.bindWorkstreams(outcome.workstreams)
                    if (spaceView === sheet) {
                        sheet.render(
                            state,
                            outcome.content.checklist,
                            outcome.content.cards,
                            outcome.content.watcherCount,
                            saving = false,
                            error = outcome.rejection,
                        )
                        if (outcome.rejection == null && successMessage != null) {
                            host.showToast(successMessage)
                        }
                    }
                }.onFailure {
                    if (spaceView === sheet) {
                        sheet.showValidationError("空间看板暂时无法写入，请稍后重试。")
                    }
                }
            }
        }
    }

    private fun updatePinned(pinned: List<WorkstreamState>) {
        val active = pinned.filter { it.pinned && it.status == WorkstreamStatus.ACTIVE }.take(3)
        pinnedCache = active
        host.onPinnedWorkstreamsChanged(active)
    }

    private fun baseResumePrompt(state: WorkstreamState): String = buildString {
        append("继续任务「").append(state.title).append("」（").append(state.workstreamId).append("）\n")
        append("当前坐标：").append(state.currentCheckpoint.ifBlank { "未填写" }).append('\n')
        append("下一步：").append(state.nextAction.ifBlank { "未填写" }).append('\n')
        if (state.hardConstraints.isNotBlank()) append("硬性约束：").append(state.hardConstraints).append('\n')
        append("请先确认当前进度，再接着推进下一步。")
    }

    private fun buildResumePrompt(state: WorkstreamState): String {
        val module = currentModule()
        val additions = if (module == null) {
            ""
        } else {
            runCatching {
                val checklist = module.spaceChecklistStore.listChecklist(state.workstreamId)
                val cards = module.spaceChecklistStore.listCards(state.workstreamId)
                SpaceBoardPolicy.formatResumeAdditions(
                    checklist,
                    cards,
                    SpaceBoardPolicy.DEFAULT_RESUME_CHAR_BUDGET,
                )
            }.getOrDefault("")
        }
        val base = baseResumePrompt(state)
        if (additions.isBlank()) return base
        return base + "\n" + additions
    }

    private fun isDeveloperModeEnabled(): Boolean =
        runCatching { MarsControlPrefsStore.load(context).developerToolsEnabled }.getOrDefault(false)
}
