package org.mobileagent.v2.app.storage

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.graphics.Typeface
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import java.io.InputStreamReader

internal class WorkspacePanelSection(
    private val activity: ComponentActivity,
    private val theme: MarsThemeController,
    private val runIo: (() -> Unit) -> Unit,
) {
    private var afterSettings: (() -> Unit)? = null
    private val permissionSettings = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val resume = afterSettings
        afterSettings = null
        resume?.invoke()
    }

    fun browse() = withWorkspace { workspace -> showDirectory(workspace, "") }

    fun saveReply(messageId: String, content: String) {
        val drafts = WorkspaceDraft.fromReply(content, "mars-${messageId.take(8)}")
        if (drafts.size == 1) {
            saveDraft(drafts.single())
        } else {
            showDialog(
                dialog().setTitle("保存到工作区")
                    .setNegativeButton("取消", null)
                    .withItems(drafts.map(WorkspaceDraft::fileName)) { saveDraft(drafts[it]) },
            )
        }
    }

    private fun saveDraft(draft: WorkspaceDraft) = withWorkspace { workspace ->
        val filename = EditText(activity).apply {
            isSingleLine = true
            hint = "相对路径"
            setText(draft.fileName)
            setSelection(text.length)
        }
        val editor = showDialog(
            dialog().setTitle("保存到工作区").setMessage(workspace.displayRoot)
                .setView(FrameLayout(activity).apply {
                    setPadding(activity.dp(20), 0, activity.dp(20), 0)
                    addView(filename, FrameLayout.LayoutParams(-1, -2))
                })
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null),
        )
        val save = editor.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val path = filename.text.toString().trim()
            save.isEnabled = false
            load({ workspace.writeFile(path, draft.text.toByteArray(Charsets.UTF_8)) }) { result ->
                if (!editor.isShowing) return@load
                result.onSuccess {
                    editor.dismiss()
                    showDialog(dialog().setTitle("已保存到工作区").setMessage(it).setPositiveButton("关闭", null))
                }.onFailure {
                    filename.error = (it as? IllegalArgumentException)?.message ?: "保存失败，请检查目录与存储空间。"
                    save.isEnabled = true
                }
            }
        }
    }

    private fun showDirectory(workspace: WorkspaceStorageManager, directory: String) {
        load({ workspace.listDirectory(directory) }) { result ->
            val title = workspace.displayRoot + directory.takeIf(String::isNotEmpty)?.let { "/$it" }.orEmpty()
            val builder = dialog().setTitle(title).setPositiveButton("关闭", null)
            if (directory.isNotEmpty()) {
                builder.setNegativeButton("上一级") { _, _ -> showDirectory(workspace, directory.substringBeforeLast('/', "")) }
            }
            result.onSuccess { entries ->
                if (entries.isEmpty()) {
                    builder.setMessage("目录为空。")
                } else {
                    builder.withItems(entries.map { if (it.isDirectory) "${it.name}/" else it.name }) { index ->
                        val entry = entries[index]
                        val path = if (directory.isEmpty()) entry.name else "$directory/${entry.name}"
                        if (entry.isDirectory) showDirectory(workspace, path)
                        else showFile(workspace, directory, path)
                    }
                }
            }.onFailure { builder.setMessage("无法读取工作区目录。") }
            showDialog(builder)
        }
    }

    private fun showFile(workspace: WorkspaceStorageManager, directory: String, path: String) {
        load({ workspace.readFile(path).use { readPreview(InputStreamReader(it, Charsets.UTF_8.newDecoder())) } }) { result ->
            val preview = TextView(activity).apply {
                text = result.getOrDefault("此文件无法以 UTF-8 文本预览。")
                setTextColor(theme.palette().textPrimary)
                setTextIsSelectable(result.isSuccess)
                typeface = Typeface.MONOSPACE
                setPadding(activity.dp(20), activity.dp(8), activity.dp(20), activity.dp(8))
            }
            showDialog(
                dialog().setTitle(path)
                    .setView(ScrollView(activity).apply { addView(preview) })
                    .setNegativeButton("返回目录") { _, _ -> showDirectory(workspace, directory) }
                    .setPositiveButton("关闭", null),
            )
        }
    }

    private fun readPreview(reader: InputStreamReader): String {
        val buffer = CharArray(16_000)
        var length = 0
        while (length < buffer.size) {
            val count = reader.read(buffer, length, buffer.size - length)
            if (count < 0) break
            length += count
        }
        val text = String(buffer, 0, length)
        require(text.none { it.isISOControl() && it != '\t' && it != '\n' && it != '\r' }) { "文件包含二进制内容。" }
        return if (reader.read() < 0) text else text.trimEnd { it.isHighSurrogate() } + "\n\n[预览已截断]"
    }

    private fun withWorkspace(action: (WorkspaceStorageManager) -> Unit) {
        val proceed = { action(AndroidWorkspaceStorageManager(activity)) }
        val intent = AndroidWorkspaceStorageManager.permissionSettings(activity)
        if (intent == null) {
            proceed()
            return
        }
        showDialog(
            dialog().setTitle("Abel 工作区")
                .setMessage("授权「所有文件访问」后即可使用 /sdcard/MarsWorkspace。也可以使用 App 私有目录。")
                .setNegativeButton("取消", null)
                .setNeutralButton("使用私有目录") { _, _ -> proceed() }
                .setPositiveButton("去授权") { _, _ ->
                    afterSettings = proceed
                    try {
                        permissionSettings.launch(intent)
                    } catch (_: ActivityNotFoundException) {
                        afterSettings = null
                        proceed()
                    } catch (_: SecurityException) {
                        afterSettings = null
                        proceed()
                    }
                },
        )
    }

    private fun <T> load(read: () -> T, show: (Result<T>) -> Unit) {
        runIo {
            val result = runCatching(read)
            activity.runOnUiThread {
                if (!activity.isDestroyed && !activity.isFinishing) show(result)
            }
        }
    }

    private fun dialog() = MarsLegacyPanelStyler.dialogBuilder(activity, theme.palette())

    private fun AlertDialog.Builder.withItems(labels: List<String>, click: (Int) -> Unit) =
        MarsLegacyPanelStyler.setMenuItems(this, theme.palette(), labels, click)

    private fun showDialog(builder: AlertDialog.Builder) = MarsLegacyPanelStyler.showDialog(builder, theme.palette())
}
