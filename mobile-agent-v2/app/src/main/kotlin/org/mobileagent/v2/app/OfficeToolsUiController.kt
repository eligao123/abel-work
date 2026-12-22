package org.mobileagent.v2.app

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.provider.OpenableColumns
import android.widget.EditText
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.SessionTopicClassifier
import org.mobileagent.v2.app.office.AndroidOfficePdfBridge
import org.mobileagent.v2.app.office.CalendarActionBridge
import org.mobileagent.v2.app.office.CalendarActionItem
import org.mobileagent.v2.app.office.OfficeDocumentExporter
import org.mobileagent.v2.app.office.OfficeDocumentReader
import org.mobileagent.v2.app.office.OfficeReadResult
import org.mobileagent.v2.app.office.OfficeRewriteStyle
import org.mobileagent.v2.app.office.WebhookSendResult
import org.mobileagent.v2.app.office.WeeklyReportGenerator
import org.mobileagent.v2.app.storage.AndroidWorkspaceStorageManager

internal enum class OfficeExportFormat(val extension: String?) {
    DOCX("docx"),
    XLSX("xlsx"),
    PDF("pdf"),
    CALENDAR(null),
    EMAIL(null),
    WEBHOOK(null),
}

internal data class OfficeExportOption(val label: String, val format: OfficeExportFormat)

internal enum class OfficeWebhookAction { IGNORE, CONFIGURE, SEND }
internal enum class KnowledgeBaseSelectionAction { IMPORT, DOCUMENT, IGNORE }
internal enum class MeetingMinutesAction { START, FINISH }

internal object OfficeToolsUiPolicy {
    private val fileFormats = setOf("docx", "xlsx", "pdf")
    private val baseExportOptions = listOf(
        OfficeExportOption("导出 Word (.docx)", OfficeExportFormat.DOCX),
        OfficeExportOption("导出 Excel (.xlsx)", OfficeExportFormat.XLSX),
        OfficeExportOption("导出 PDF (.pdf)", OfficeExportFormat.PDF),
        OfficeExportOption("加入系统日历（提取待办）", OfficeExportFormat.CALENDAR),
        OfficeExportOption("转邮件草稿", OfficeExportFormat.EMAIL),
    )
    private val webhookOption = OfficeExportOption("推送到飞书/钉钉/企微", OfficeExportFormat.WEBHOOK)

    fun exportOptions(developerShortcutsEnabled: Boolean): List<OfficeExportOption> =
        if (developerShortcutsEnabled) baseExportOptions + webhookOption else baseExportOptions

    fun exportRelativePath(messageId: String, format: OfficeExportFormat): String? {
        val extension = format.extension ?: return null
        val stem = messageId.take(8)
            .map { ch -> if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_' }
            .joinToString("")
            .trim('_', '-')
            .ifBlank { "reply" }
        return "exports/mars-$stem.$extension"
    }

    fun isSafeExportRelativePath(path: String): Boolean {
        if (!path.startsWith("exports/mars-") || path.contains("..")) return false
        return path.substringAfterLast('.', "").lowercase() in fileFormats
    }

    fun webhookAction(url: String, developerShortcutsEnabled: Boolean): OfficeWebhookAction = when {
        !developerShortcutsEnabled -> OfficeWebhookAction.IGNORE
        url.isBlank() -> OfficeWebhookAction.CONFIGURE
        else -> OfficeWebhookAction.SEND
    }

    fun knowledgeBaseSelection(index: Int, documentCount: Int): KnowledgeBaseSelectionAction = when {
        index == 0 -> KnowledgeBaseSelectionAction.IMPORT
        index in 1..documentCount -> KnowledgeBaseSelectionAction.DOCUMENT
        else -> KnowledgeBaseSelectionAction.IGNORE
    }

    fun meetingMinutesAction(active: Boolean): MeetingMinutesAction =
        if (active) MeetingMinutesAction.FINISH else MeetingMinutesAction.START
}

internal interface OfficeToolsUiHost {
    fun isDestroyed(): Boolean
    fun developerShortcutsEnabled(): Boolean
    fun launchKnowledgeBasePicker(mimeTypes: Array<String>)
    fun submitRewritePrompt(prompt: String)
    fun reloadChatTimelineAsync()
    fun appendTimelineEvent(message: String)
}

internal class OfficeToolsUiController(
    private val context: Context,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val dialogHost: MainDialogHost,
    private val host: OfficeToolsUiHost,
) {
    fun showOfficeRewriteDialog(message: ChatMessage) {
        val styles = OfficeRewriteStyle.entries
        dialogHost.panelDialog()
            .setTitle("润色这段回复")
            .setThemedItems(styles.map { it.labelZh }) { index ->
                host.submitRewritePrompt(styles[index].buildPrompt(message.content))
            }
            .let { dialogHost.showThemed(it) }
    }

    fun showOfficeExportDialog(message: ChatMessage) {
        val title = officeTitle(message)
        val options = OfficeToolsUiPolicy.exportOptions(host.developerShortcutsEnabled())
        dialogHost.panelDialog()
            .setTitle("导出与办公交付")
            .setThemedItems(options.map { it.label }) { index ->
                when (options.getOrNull(index)?.format ?: return@setThemedItems) {
                    OfficeExportFormat.DOCX -> exportOfficeFileAsync(
                        OfficeToolsUiPolicy.exportRelativePath(message.messageId, OfficeExportFormat.DOCX)!!,
                    ) { OfficeDocumentExporter.exportDocx(title, message.content) }
                    OfficeExportFormat.XLSX -> exportOfficeFileAsync(
                        OfficeToolsUiPolicy.exportRelativePath(message.messageId, OfficeExportFormat.XLSX)!!,
                    ) { OfficeDocumentExporter.exportMarkdownToXlsx(title, message.content) }
                    OfficeExportFormat.PDF -> exportOfficeFileAsync(
                        OfficeToolsUiPolicy.exportRelativePath(message.messageId, OfficeExportFormat.PDF)!!,
                    ) { AndroidOfficePdfBridge.exportPdfBytes(title, message.content) }
                    OfficeExportFormat.CALENDAR -> {
                        val items = CalendarActionBridge.extractActionItems(message.content)
                        val first = items.firstOrNull() ?: CalendarActionItem(
                            title = title,
                            startEpochMs = System.currentTimeMillis() + 3_600_000L,
                            endEpochMs = System.currentTimeMillis() + 6_300_000L,
                            notes = message.content.take(400),
                        )
                        runCatching { context.startActivity(CalendarActionBridge.buildInsertCalendarIntent(first)) }
                            .onFailure {
                                dialogHost.panelDialog().setTitle("无法打开日历").setMessage("未找到系统日历应用。")
                                    .setPositiveButton("确定", null).let { dialogHost.showThemed(it) }
                            }
                    }
                    OfficeExportFormat.EMAIL -> {
                        runCatching { context.startActivity(CalendarActionBridge.buildEmailDraftIntent(title, message.content)) }
                            .onFailure {
                                dialogHost.panelDialog().setTitle("无法打开邮件").setMessage("未找到已安装的邮件客户端。")
                                    .setPositiveButton("确定", null).let { dialogHost.showThemed(it) }
                            }
                    }
                    OfficeExportFormat.WEBHOOK -> confirmAndPushWebhook(title, message.content)
                }
            }
            .let { dialogHost.showThemed(it, developerSensitive = true) }
    }

    fun toggleMeetingMinutesFromMenu() {
        when (OfficeToolsUiPolicy.meetingMinutesAction(runtime.meetingMinutes.snapshot().isActive)) {
            MeetingMinutesAction.FINISH -> finishMeetingMinutes()
            MeetingMinutesAction.START -> showStartMeetingMinutesDialog()
        }
    }

    fun showKnowledgeBaseDialog() {
        runtime.runChatIo {
            val docs = runCatching { runtime.knowledgeBase.listDocuments() }.getOrDefault(emptyList())
            mainHandler.post {
                if (host.isDestroyed()) return@post
                val labels = buildList {
                    add("+ 导入文档到知识库（PDF / Word / Excel / PPT / MD）")
                    docs.forEach { doc -> add("📄 ${doc.title}（${doc.topicCategory.labelZh} · ${doc.chunkCount}段）") }
                }
                dialogHost.panelDialog()
                    .setTitle("本地资料知识库（${docs.size} 份）")
                    .setThemedItems(labels) { index ->
                        when (OfficeToolsUiPolicy.knowledgeBaseSelection(index, docs.size)) {
                            KnowledgeBaseSelectionAction.IMPORT -> host.launchKnowledgeBasePicker(
                                arrayOf(
                                    "application/pdf",
                                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                                    "text/*",
                                    "application/octet-stream",
                                ),
                            )
                            KnowledgeBaseSelectionAction.DOCUMENT -> {
                                val picked = docs.getOrNull(index - 1) ?: return@setThemedItems
                                dialogHost.panelDialog()
                                    .setTitle(picked.title)
                                    .setMessage("分类：${picked.topicCategory.labelZh}\n已切片：${picked.chunkCount} 段\n提问时 Abel 会自动检索相关段落并附出处。")
                                    .setNegativeButton("关闭", null)
                                    .setPositiveButton("移出知识库") { _, _ ->
                                        runtime.runChatIo { runtime.knowledgeBase.deleteDocument(picked.docId) }
                                    }
                                    .let { dialogHost.showThemed(it) }
                            }
                            KnowledgeBaseSelectionAction.IGNORE -> Unit
                        }
                    }
                    .let { dialogHost.showThemed(it) }
            }
        }
    }

    fun importDocumentToKnowledgeBaseAsync(uri: Uri) {
        runtime.runIo {
            val imported = runCatching {
                val name = contentResolverName(uri)
                val input = checkNotNull(context.contentResolver.openInputStream(uri)) { "无法读取所选文档" }
                val text = if (OfficeDocumentReader.isOfficeDocument(name)) {
                    when (val result = OfficeDocumentReader.read(name, input)) {
                        is OfficeReadResult.Error -> error(result.message)
                        is OfficeReadResult.Success -> {
                            if (result.tainted) error("文档命中 Gate 1 安全拦截，未入库")
                            result.text
                        }
                    }
                } else {
                    input.bufferedReader(Charsets.UTF_8).use { it.readText().take(24_000) }
                }
                val extension = name.substringAfterLast('.', "txt")
                val category = SessionTopicClassifier.classifyCategory(name + " " + text.take(400))
                runtime.knowledgeBase.ingestDocument(name, text, category, extension)
            }
            mainHandler.post {
                if (host.isDestroyed()) return@post
                imported.onSuccess { document ->
                    dialogHost.panelDialog()
                        .setTitle("已加入本地知识库")
                        .setMessage("「${document.title}」已切分为 ${document.chunkCount} 段（归类：${document.topicCategory.labelZh}）。后续在对话中提问时会自动引用原文。")
                        .setPositiveButton("好的", null)
                        .let { dialogHost.showThemed(it) }
                }.onFailure { error ->
                    dialogHost.panelDialog()
                        .setTitle("资料导入失败")
                        .setMessage(error.message ?: "请确认文档格式为 PDF/Word/Excel/PPT/Markdown/TXT。")
                        .setPositiveButton("确定", null)
                        .let { dialogHost.showThemed(it) }
                }
            }
        }
    }

    fun generateWeeklyReportAsync() {
        runtime.runChatIo {
            val sessionId = runtime.chatSessionId()
            val sessions = runtime.chatHistory.listSessions()
            val draft = WeeklyReportGenerator.generateFromSessions(sessions)
            runtime.appendChatReply(sessionId, draft.markdown)
            mainHandler.post { if (!host.isDestroyed()) host.reloadChatTimelineAsync() }
        }
    }

    fun showWebhookConfigDialog() {
        if (!host.developerShortcutsEnabled()) return
        val input = EditText(context).apply {
            setSingleLine()
            hint = "https://open.feishu.cn/open-apis/bot/v2/hook/..."
            setText(runtime.savedOfficeWebhookUrl())
        }
        dialogHost.panelDialog()
            .setTitle("配置办公群机器人 Webhook")
            .setMessage("支持飞书、钉钉、企业微信或通用公网 HTTPS Webhook。每次外发前都会弹出人工确认。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                if (host.developerShortcutsEnabled()) runtime.saveOfficeWebhookUrl(input.text?.toString().orEmpty())
            }
            .let { dialogHost.showThemed(it, developerSensitive = true) }
    }

    fun confirmAndPushWebhook(title: String, content: String) {
        val url = runtime.savedOfficeWebhookUrl()
        when (OfficeToolsUiPolicy.webhookAction(url, host.developerShortcutsEnabled())) {
            OfficeWebhookAction.IGNORE -> return
            OfficeWebhookAction.CONFIGURE -> {
                showWebhookConfigDialog()
                return
            }
            OfficeWebhookAction.SEND -> Unit
        }
        dialogHost.panelDialog()
            .setTitle("L2 确认：外发办公消息")
            .setMessage("目标地址：\n${url.take(80)}\n\n标题：$title\n内容预览：\n${content.take(240)}")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认发送") { _, _ ->
                if (!host.developerShortcutsEnabled()) return@setPositiveButton
                runtime.runIo {
                    val result = runtime.officeWebhook.send(url, title, content, userApproved = true)
                    mainHandler.post {
                        if (host.isDestroyed()) return@post
                        val message = when (result) {
                            is WebhookSendResult.Sent -> "已成功推送到 ${result.platform.labelZh}（HTTP ${result.httpStatus}）。"
                            is WebhookSendResult.Blocked -> "发送被拦截或失败：${result.message}"
                        }
                        dialogHost.panelDialog().setTitle("办公推送结果").setMessage(message)
                            .setPositiveButton("好的", null).let { dialogHost.showThemed(it) }
                    }
                }
            }
            .let { dialogHost.showThemed(it, developerSensitive = true) }
    }

    private fun exportOfficeFileAsync(relativePath: String, buildBytes: () -> ByteArray) {
        if (!OfficeToolsUiPolicy.isSafeExportRelativePath(relativePath)) return
        runtime.runIo {
            val saved = runCatching {
                val bytes = buildBytes()
                AndroidWorkspaceStorageManager(context).writeFile(relativePath, bytes)
            }
            mainHandler.post {
                if (host.isDestroyed()) return@post
                saved.onSuccess { fullPath ->
                    dialogHost.panelDialog()
                        .setTitle("已导出办公文档")
                        .setMessage("保存位置：\n$fullPath\n\n可直接用手机文件管理、WPS 或微信发送。")
                        .setPositiveButton("好的", null)
                        .let { dialogHost.showThemed(it) }
                }.onFailure { error ->
                    dialogHost.panelDialog()
                        .setTitle("导出失败")
                        .setMessage(error.message ?: "请检查存储空间或文件权限。")
                        .setPositiveButton("确定", null)
                        .let { dialogHost.showThemed(it) }
                }
            }
        }
    }

    private fun finishMeetingMinutes() {
        runtime.runChatIo {
            val sessionId = runtime.chatSessionId()
            val report = runtime.finishSilentMeetingCapture(sessionId)
            mainHandler.post {
                if (host.isDestroyed()) return@post
                if (report != null) {
                    host.reloadChatTimelineAsync()
                    dialogHost.panelDialog()
                        .setTitle("会议纪要已生成")
                        .setMessage("共整理 ${report.actionItems.size} 条待办事项，已写入当前对话，可直接点击「导出」生成 Word/PDF 或加入日历。")
                        .setPositiveButton("查看", null)
                        .let { dialogHost.showThemed(it) }
                }
            }
        }
    }

    private fun showStartMeetingMinutesDialog() {
        val input = EditText(context).apply {
            setSingleLine()
            hint = "例如：产品周会 / 客户需求对齐"
            setText("会议纪要")
        }
        dialogHost.panelDialog()
            .setTitle("开始随身会议纪要")
            .setMessage("全程静音转写不外放语音。结束时点击「/ 快捷 → 结束会议录音」即可自动汇总纪要与待办。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("开始录音") { _, _ ->
                val title = input.text?.toString()?.trim().orEmpty().ifBlank { "会议纪要" }
                if (!runtime.startSilentMeetingCapture(title)) {
                    dialogHost.panelDialog()
                        .setTitle("需要麦克风权限")
                        .setMessage("请先授予麦克风权限后再开始会议转写。")
                        .setPositiveButton("好的", null)
                        .let { dialogHost.showThemed(it) }
                } else {
                    host.appendTimelineEvent("会议转写已启动：$title（静音模式）")
                }
            }
            .let { dialogHost.showThemed(it) }
    }

    private fun contentResolverName(uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment.orEmpty().substringAfterLast('/').ifBlank { "办公资料.txt" }

    private fun officeTitle(message: ChatMessage): String = message.content.lineSequence()
        .firstOrNull { it.isNotBlank() }
        ?.trimStart('#', '-', '*', ' ')
        ?.take(28)
        .orEmpty()
        .ifBlank { "Abel办公文档" }

    private fun AlertDialog.Builder.setThemedItems(
        labels: List<String>,
        onClick: (Int) -> Unit,
    ): AlertDialog.Builder = dialogHost.setThemedItems(this, labels, onClick)
}
