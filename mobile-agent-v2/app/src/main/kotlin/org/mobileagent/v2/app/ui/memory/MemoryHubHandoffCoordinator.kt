package org.mobileagent.v2.app.ui.memory

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.widget.ScrollView
import org.mobileagent.v2.app.MainDialogHost
import org.mobileagent.v2.app.TaskRuntime
import org.mobileagent.v2.app.memory.AgentLesson
import org.mobileagent.v2.app.chat.SoulDocumentPartitioner
import org.mobileagent.v2.app.chat.SoulVersion
import org.mobileagent.v2.app.memory.HandoffCompileResult
import org.mobileagent.v2.app.memory.MemoryRuntimeModule
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType
import org.mobileagent.v2.app.ui.theme.MarsPalette

internal fun memoryHubHandoffTargetLabel(workstreamTitle: String?, workstreamId: String?): String {
    val title = workstreamTitle?.trim().orEmpty()
    val id = workstreamId?.trim().orEmpty()
    return if (title.isEmpty() || id.isEmpty()) "未选择任务" else "$title（$id）"
}

internal class MemoryHubSnapshot internal constructor(
    internal val module: MemoryRuntimeModule,
    internal val systemBaseline: String,
    internal val userEditable: String,
    internal val autoMemory: List<String>,
    internal val versions: List<SoulVersion>,
    internal val lessons: List<AgentLesson>,
    internal val workstreams: List<WorkstreamState>,
    internal val namespaceNotes: List<Pair<String, String>>,
    internal val temporarySnapshot: WorkstreamState?,
) {
    internal fun document(): SoulDocumentPartitioner.Document =
        SoulDocumentPartitioner.Document(systemBaseline, userEditable, autoMemory)
}

internal class MemoryHubHandoffCoordinator(
    private val context: Context,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val dialogHost: MainDialogHost,
    private val host: MemoryHubUiHost,
    private val snapshotLoader: () -> MemoryHubSnapshot,
    private val uiStateProvider: () -> MemoryHubUiState,
    private val onTemplateSelected: (MemoryHubHandoffTemplate) -> Unit,
    private val onOpenImportDialog: () -> Unit,
) {
    private data class CompiledHandoff(
        val target: WorkstreamState?,
        val template: MemoryHubHandoffTemplate,
        val markdown: String?,
        val blockedReason: String?,
        val redactionCount: Int,
    )

    private val sessionBindings = mutableMapOf<String, String>()
    private var handoffDialog: AlertDialog? = null

    fun bindSession(sessionId: String, workstreamId: String) {
        sessionBindings[sessionId] = workstreamId
    }

    fun dismissDialog() {
        handoffDialog?.dismiss()
    }

    fun openHandoffDialog(initialWorkstream: WorkstreamState? = null) {
        runtime.runChatIo {
            val loaded = runCatching { snapshotLoader() }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                loaded.onSuccess { snapshot ->
                    val target = if (initialWorkstream != null) {
                        MemoryHubHandoffTarget(initialWorkstream, HandoffTargetSource.SESSION_BINDING)
                    } else {
                        MemoryHubUiPolicy.selectDefaultHandoffTarget(
                            activeSessionBinding(), snapshot.workstreams, snapshot.temporarySnapshot,
                        )
                    }
                    showHandoffDialog(snapshot, target, uiStateProvider().handoffTemplate)
                }.onFailure { host.showToast("暂时无法准备导出交接。") }
            }
        }
    }

    fun createEmbeddedView(
        palette: MarsPalette,
        snapshot: MemoryHubSnapshot,
        beforeOpenImport: () -> Unit,
    ): MemoryHubHandoffView {
        val defaultTarget = MemoryHubUiPolicy.selectDefaultHandoffTarget(
            activeSessionBinding(), snapshot.workstreams, snapshot.temporarySnapshot,
        )
        val targetOptions = memoryHubHandoffTargetOptions(
            activeSessionBinding(), snapshot.workstreams, snapshot.temporarySnapshot,
        )
        var activeTarget = defaultTarget?.workstream
        var compiled = compileHandoff(snapshot, activeTarget, uiStateProvider().handoffTemplate)
        lateinit var handoffView: MemoryHubHandoffView
        handoffView = MemoryHubHandoffView(
            context, palette,
            object : MemoryHubHandoffCallbacks {
                override fun onHandoffTargetSelected(workstreamId: String) {
                    activeTarget = targetOptions.firstOrNull { it.workstream.workstreamId == workstreamId }?.workstream ?: activeTarget
                    compiled = compileHandoff(snapshot, activeTarget, uiStateProvider().handoffTemplate)
                    handoffView.bind(renderState(compiled, targetOptions))
                }

                override fun onHandoffTemplateSelected(template: MemoryHubHandoffTemplate) {
                    onTemplateSelected(template)
                    compiled = compileHandoff(snapshot, activeTarget, template)
                    handoffView.bind(renderState(compiled, targetOptions))
                }

                override fun onHandoffCopy() = copyCompiled(compiled)

                override fun onHandoffShare() = shareCompiled(compiled)

                override fun onHandoffOpenImport() {
                    beforeOpenImport()
                    onOpenImportDialog()
                }
            },
        )
        handoffView.bind(renderState(compiled, targetOptions))
        return handoffView
    }

    private fun activeSessionBinding(): String? =
        runtime.activeChatSessionId?.let { sessionBindings[it] }

    private fun compileHandoff(
        snapshot: MemoryHubSnapshot,
        target: WorkstreamState?,
        template: MemoryHubHandoffTemplate,
    ): CompiledHandoff {
        if (target == null) {
            return CompiledHandoff(
                null, template, null, "暂无可导出的空间，请先创建或置顶一个空间", 0,
            )
        }
        return when (
            val result = snapshot.module.handoffCompiler.compile(
                workstream = target,
                soulDocument = snapshot.document(),
                lessons = snapshot.lessons,
                targetProfile = template.profile,
            )
        ) {
            is HandoffCompileResult.Accepted -> CompiledHandoff(
                target, template, result.markdown, null, result.redactionCount,
            )
            is HandoffCompileResult.Blocked -> CompiledHandoff(
                target, template, null, result.reason, result.redactionCount,
            )
        }
    }

    private fun renderState(
        model: CompiledHandoff,
        targets: List<MemoryHubHandoffTargetOption> = emptyList(),
    ): MemoryHubHandoffRenderState {
        val target = model.target
        val targetId = target?.workstreamId?.trim().orEmpty()
        val targetTitle = target?.title?.trim().orEmpty()
        val hasTarget = targetId.isNotEmpty() && targetTitle.isNotEmpty()
        return MemoryHubHandoffRenderState(
            workstreamId = if (hasTarget) targetId else "",
            workstreamTitle = if (hasTarget) targetTitle else "未选择任务",
            template = model.template,
            markdown = model.markdown,
            blockedReason = model.blockedReason,
            redactionCount = model.redactionCount,
            targets = targets,
        )
    }

    private fun sourceLabel(target: MemoryHubHandoffTarget?): String = when (target?.source) {
        HandoffTargetSource.SESSION_BINDING -> "当前任务"
        HandoffTargetSource.PINNED_ACTIVE -> "置顶活跃任务"
        HandoffTargetSource.SESSION_TEMPORARY -> "当前会话临时快照"
        null -> "未选择"
    }

    private fun showHandoffDialog(
        snapshot: MemoryHubSnapshot,
        initialTarget: MemoryHubHandoffTarget?,
        template: MemoryHubHandoffTemplate,
    ) {
        handoffDialog?.dismiss()
        val baseOptions = memoryHubHandoffTargetOptions(
            activeSessionBinding(), snapshot.workstreams, snapshot.temporarySnapshot,
        )
        val missingInitial = initialTarget?.takeIf { target ->
            baseOptions.none { it.workstream.workstreamId == target.workstream.workstreamId }
        }
        val targetOptions = if (missingInitial != null) {
            listOf(MemoryHubHandoffTargetOption(missingInitial.workstream, sourceLabel(missingInitial))) + baseOptions
        } else baseOptions
        var activeTarget = initialTarget?.workstream
        var currentModel = compileHandoff(snapshot, activeTarget, template)
        lateinit var content: MemoryHubHandoffDialog
        val callbacks = object : MemoryHubHandoffCallbacks {
            override fun onHandoffTargetSelected(workstreamId: String) {
                activeTarget = targetOptions.firstOrNull { it.workstream.workstreamId == workstreamId }?.workstream ?: activeTarget
                currentModel = compileHandoff(snapshot, activeTarget, uiStateProvider().handoffTemplate)
                content.bind(renderState(currentModel, targetOptions))
            }

            override fun onHandoffTemplateSelected(next: MemoryHubHandoffTemplate) {
                onTemplateSelected(next)
                currentModel = compileHandoff(snapshot, activeTarget, next)
                content.bind(renderState(currentModel, targetOptions))
            }

            override fun onHandoffCopy() = copyCompiled(currentModel)

            override fun onHandoffShare() = shareCompiled(currentModel)

            override fun onHandoffOpenImport() {
                handoffDialog?.dismiss()
                onOpenImportDialog()
            }
        }
        content = MemoryHubHandoffDialog(context, dialogHost.palette(), callbacks)
        content.bind(renderState(currentModel, targetOptions))
        val source = sourceLabel(initialTarget)
        val scroll = ScrollView(context).apply { addView(content.content) }
        val builder = dialogHost.panelDialog()
            .setTitle("导出交接 · $source")
            .setView(scroll)
            .setPositiveButton("关闭", null)
        handoffDialog = dialogHost.showThemed(builder, onDismiss = {
            handoffDialog = null
        })
    }

    private fun copyCompiled(model: CompiledHandoff) {
        val markdown = model.markdown
        if (markdown.isNullOrBlank()) {
            host.showToast(model.blockedReason ?: "当前空间暂不可导出交接")
            return
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            host.showToast("剪贴板不可用")
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("HANDOFF.md", markdown))
        runCatching { runtime.submitLatestTrajectoryFeedback(TrajectoryFeedbackType.COPY_OR_HANDOFF) }
        host.showToast("已复制交接文档，已静默记录反馈")
    }

    private fun shareCompiled(model: CompiledHandoff) {
        val markdown = model.markdown
        if (markdown.isNullOrBlank()) {
            host.showToast(model.blockedReason ?: "当前空间暂不可导出交接")
            return
        }
        val title = model.target?.title ?: "任务"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "导出交接：$title")
            putExtra(Intent.EXTRA_TEXT, markdown)
        }
        val chooser = Intent.createChooser(intent, "分享交接文档").apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(chooser) }
            .onFailure { host.showToast("暂时无法打开系统分享") }
    }
}
