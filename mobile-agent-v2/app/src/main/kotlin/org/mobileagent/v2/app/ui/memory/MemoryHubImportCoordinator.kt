package org.mobileagent.v2.app.ui.memory

import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.widget.ScrollView
import org.mobileagent.v2.app.MainDialogHost
import org.mobileagent.v2.app.TaskRuntime
import org.mobileagent.v2.app.memory.HandoffApplyResult
import org.mobileagent.v2.app.memory.HandoffParseResult
import org.mobileagent.v2.app.memory.HandoffReturnDraft
import org.mobileagent.v2.app.memory.WorkstreamDraft
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.memory.WorkstreamStatus
import org.mobileagent.v2.app.memory.WorkstreamWriteResult

internal interface MemoryHubImportHost {
    fun isUiAlive(): Boolean
    fun showToast(message: String)
    fun loadSnapshot(): MemoryHubSnapshot
    fun currentUiState(): MemoryHubUiState
    fun updateUiState(state: MemoryHubUiState)
    fun onPinnedSnapshotsRefreshed(pinned: List<WorkstreamState>)
    fun onImportDialogClosed()
}

internal class MemoryHubImportCoordinator(
    private val context: Context,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val dialogHost: MainDialogHost,
    private val host: MemoryHubImportHost,
) {
    private var importView: MemoryHubImportView? = null
    private var importDialog: AlertDialog? = null
    private var importSnapshot: MemoryHubSnapshot? = null
    private var importDraft: HandoffReturnDraft? = null
    private var importExistingIds: Set<String> = emptySet()
    private var importResultMessage: String? = null

    fun dismissDialog() {
        importDialog?.dismiss()
    }

    fun openImportDialog() {
        runtime.runChatIo {
            val loaded = runCatching { host.loadSnapshot() }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                loaded.onSuccess { snapshot ->
                    importSnapshot = snapshot
                    importDraft = null
                    importExistingIds = snapshot.workstreams.mapTo(hashSetOf()) { it.workstreamId }
                    importResultMessage = null
                    host.updateUiState(host.currentUiState().resetImport())
                    showImportDialog()
                }.onFailure { host.showToast("暂时无法读取回流账本。") }
            }
        }
    }

    private fun showImportDialog() {
        importDialog?.dismiss()
        val view = MemoryHubImportView(
            context, dialogHost.palette(),
            object : MemoryHubImportCallbacks {
                override fun onImportReadClipboard() {
                    val text = readClipboardText()
                    if (text.isBlank()) {
                        host.showToast("剪贴板没有可用文本")
                        return
                    }
                    host.updateUiState(
                        host.currentUiState().copy(importStep = MemoryHubImportStep.PASTE, importRawText = text),
                    )
                    renderImportView()
                }

                override fun onImportParse(raw: String) = parseImport(raw)

                override fun onImportBindingChanged(binding: MemoryHubImportBinding, targetId: String) =
                    updateImportOwnership(binding, targetId)

                override fun onImportConfirm() = confirmImport()

                override fun onImportBackToPaste() {
                    host.updateUiState(
                        host.currentUiState().copy(
                            importStep = MemoryHubImportStep.PASTE,
                            importBinding = null,
                            importTargetId = "",
                            importDiff = null,
                        ),
                    )
                    renderImportView()
                }

                override fun onImportFinish() {
                    importDialog?.dismiss()
                }
            },
        )
        importView = view
        renderImportView()
        val dialog = dialogHost.panelDialog()
            .setTitle("导入外部回流")
            .setView(ScrollView(context).apply { addView(view) })
            .setPositiveButton("关闭", null)
        importDialog = dialogHost.showThemed(dialog, onDismiss = {
            importDialog = null
            importView = null
            importSnapshot = null
            importDraft = null
            host.onImportDialogClosed()
        })
    }

    private fun renderImportView() {
        val state = host.currentUiState()
        val snapshot = importSnapshot
        importView?.bind(
            MemoryHubImportRenderState(
                step = state.importStep,
                rawText = state.importRawText,
                diff = state.importDiff,
                candidates = snapshot?.workstreams.orEmpty(),
                resultMessage = importResultMessage,
            ),
        )
    }

    private fun readClipboardText(): String {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val clip = clipboard.primaryClip ?: return ""
        if (clip.itemCount <= 0) return ""
        return runCatching { clip.getItemAt(0).coerceToText(context)?.toString().orEmpty() }.getOrDefault("")
    }

    private fun parseImport(raw: String) {
        val snapshot = importSnapshot ?: return
        if (raw.isBlank()) {
            host.showToast("请先粘贴外部回传内容")
            return
        }
        val module = snapshot.module
        val draft = (module.handoffImporter.parse(raw) as? HandoffParseResult.Parsed)?.draft
        importExistingIds = snapshot.workstreams.mapTo(hashSetOf()) { it.workstreamId }
        importResultMessage = null
        if (draft == null) {
            val preview = module.handoffImporter.preview(raw)
            val diff = MemoryHubUiPolicy.buildImportDiff(
                preview = preview, binding = null, targetWorkstreamId = preview.workstreamId,
                existingWorkstreamIds = importExistingIds,
            )
            importDraft = null
            host.updateUiState(
                host.currentUiState().copy(
                    importStep = MemoryHubImportStep.PREVIEW,
                    importRawText = raw,
                    importBinding = null,
                    importTargetId = preview.workstreamId,
                    importDiff = diff,
                ),
            )
            renderImportView()
            return
        }
        importDraft = draft
        val sourceId = draft.workstreamId.trim()
        val known = sourceId in importExistingIds
        val targetId = when {
            known -> sourceId
            MemoryHubUiPolicy.isValidWorkstreamId(sourceId) -> sourceId
            else -> "ws-import-" + System.currentTimeMillis().toString().takeLast(6)
        }
        val binding = if (known) MemoryHubImportBinding.BIND_EXISTING else null
        val preview = module.handoffImporter.preview(draft.copy(workstreamId = targetId))
        val diff = MemoryHubUiPolicy.buildImportDiff(
            preview = preview, binding = binding, targetWorkstreamId = targetId,
            existingWorkstreamIds = importExistingIds, proposedTitle = "外部回流任务",
        )
        host.updateUiState(
            host.currentUiState().copy(
                importStep = MemoryHubImportStep.PREVIEW,
                importRawText = raw,
                importBinding = binding,
                importTargetId = targetId,
                importDiff = diff,
            ),
        )
        renderImportView()
    }

    private fun updateImportOwnership(binding: MemoryHubImportBinding, targetId: String) {
        val snapshot = importSnapshot ?: return
        val draft = importDraft ?: return
        val id = targetId.trim()
        val preview = snapshot.module.handoffImporter.preview(draft.copy(workstreamId = id))
        val diff = MemoryHubUiPolicy.buildImportDiff(
            preview = preview, binding = binding, targetWorkstreamId = id,
            existingWorkstreamIds = importExistingIds, proposedTitle = "外部回流任务",
        )
        host.updateUiState(
            host.currentUiState().copy(
                importStep = MemoryHubImportStep.PREVIEW,
                importBinding = binding,
                importTargetId = id,
                importDiff = diff,
            ),
        )
        renderImportView()
    }

    private fun confirmImport() {
        val snapshot = importSnapshot ?: return
        val draft = importDraft ?: return
        val diff = host.currentUiState().importDiff ?: return
        val binding = diff.binding
        if (!diff.canApply || binding == null) {
            host.showToast("请先显式选择绑定已有任务或新建任务")
            return
        }
        val targetId = diff.targetWorkstreamId
        runtime.runChatIo {
            val result = runCatching {
                val module = snapshot.module
                if (binding == MemoryHubImportBinding.CREATE_NEW) {
                    val createdPreview = module.handoffImporter.preview(draft.copy(workstreamId = targetId))
                    val created = module.workstreamStore.upsert(
                        WorkstreamDraft(
                            workstreamId = targetId,
                            title = "外部回流任务",
                            status = createdPreview.status ?: WorkstreamStatus.ACTIVE,
                            pinned = false,
                            goalSummary = "",
                            currentCheckpoint = createdPreview.checkpoint,
                            nextAction = createdPreview.nextAction,
                            hardConstraints = createdPreview.newConstraints,
                            memoryNamespace = WorkstreamDraft.DEFAULT_MEMORY_NAMESPACE,
                        ),
                    )
                    if (created is WorkstreamWriteResult.Rejected) error(created.reason)
                }
                val preview = module.handoffImporter.preview(draft.copy(workstreamId = targetId))
                val applied = module.handoffImporter.apply(preview)
                val pinned = module.workstreamStore.listPinnedActive(3)
                applied to pinned
            }
            mainHandler.post {
                if (!host.isUiAlive()) return@post
                result.onSuccess { (applied, pinned) ->
                    when (applied) {
                        is HandoffApplyResult.Applied -> {
                            host.onPinnedSnapshotsRefreshed(pinned)
                            importResultMessage = "已记账：任务「${applied.workstream.title}」已更新，" +
                                "写入经验 ${applied.writtenLessons} 条，拦截 ${applied.rejectedLessons} 条。\n" +
                                "声明：本次回流未修改 SOUL.md。"
                            host.updateUiState(host.currentUiState().withImportApplied(true))
                            renderImportView()
                            host.showToast("外部回流已记账")
                        }
                        is HandoffApplyResult.Rejected -> host.showToast("回流未记账：${applied.reason}")
                    }
                }.onFailure { host.showToast("回流记账失败：${it.message ?: "请重试"}") }
            }
        }
    }
}
