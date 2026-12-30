package org.mobileagent.v2.app.chat

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.ext.SdkExtensions
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ThreadLocalRandom
import org.mobileagent.v2.app.office.AndroidOfficePdfBridge
import org.mobileagent.v2.app.office.OfficeDocumentReader
import org.mobileagent.v2.app.office.OfficeFileFormat
import org.mobileagent.v2.app.office.OfficeReadResult

internal enum class ChatAttachmentPicker(val label: String, private val kind: ChatAttachmentCodec.Kind) {
    CAMERA("拍照", ChatAttachmentCodec.Kind.IMAGE),
    IMAGE("选择图片", ChatAttachmentCodec.Kind.IMAGE),
    FILE("选择文件", ChatAttachmentCodec.Kind.TEXT);

    fun accepts(name: String): Boolean = ChatAttachmentCodec.kindOf(name) == kind

    fun intent(): Intent = when (this) {
        CAMERA -> Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        IMAGE -> if (canUsePhotoPicker()) {
            Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
        } else {
            imageFallbackIntent()
        }
        FILE -> Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "text/*", "application/json", "application/xml", "application/yaml", "application/x-yaml",
                "application/pdf",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                "application/octet-stream",
            ))
        }
    }

    fun read(context: Context, uri: Uri): ChatAttachment {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "请通过系统文件选择器选择附件。" }
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment.orEmpty().substringAfterLast('/')
        val displayName = ChatHistoryStore.clean(name).take(160)
        return when (kind) {
            ChatAttachmentCodec.Kind.TEXT -> {
                require(accepts(name)) { "仅支持 txt、md、json、csv、tsv、docx、xlsx、pptx、pdf 及常见代码文件。" }
                if (ChatAttachmentCodec.isOfficeBinary(name)) {
                    val input = requireNotNull(resolver.openInputStream(uri)) { "无法打开办公文档。" }
                    when (val result = OfficeDocumentReader.read(name, input)) {
                        is OfficeReadResult.Error -> throw IllegalArgumentException(result.message)
                        is OfficeReadResult.Success -> {
                            if (result.tainted) {
                                throw IllegalArgumentException("文档包含疑似提示词注入内容，已由 Gate 1 安全拦截。")
                            }
                            if (result.format == OfficeFileFormat.PDF && result.needsVisualFallback) {
                                AndroidOfficePdfBridge.renderScannedPdfFirstPage(context, uri, displayName.ifBlank { "PDF" })
                                    ?.let { return it }
                            }
                            val header = "[${result.summaryLine}]\n"
                            ChatAttachment.Text(displayName.ifBlank { "办公文档" }, header + result.text)
                        }
                    }
                } else {
                    val input = requireNotNull(resolver.openInputStream(uri)) { "无法打开附件。" }
                    when (val result = ChatAttachmentCodec.readText(name, input)) {
                        is ChatAttachmentCodec.TextReadResult.Error -> throw IllegalArgumentException(result.message)
                        is ChatAttachmentCodec.TextReadResult.Success -> ChatAttachment.Text(displayName.ifBlank { "附件" }, result.text)
                    }
                }
            }
            ChatAttachmentCodec.Kind.IMAGE -> ChatImageAttachment.read(context, uri, displayName.ifBlank { "图片" })
        }
    }

    companion object {
        private fun canUsePhotoPicker(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2)

        fun imageFallbackIntent(): Intent = Intent(Intent.ACTION_GET_CONTENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/*")

        fun buildCameraFilename(
            nowMs: Long = System.currentTimeMillis(),
            randomLetters: String = buildString {
                val rng = ThreadLocalRandom.current()
                repeat(4) { append(('a' + rng.nextInt(26))) }
            },
        ): String {
            val stamp = SimpleDateFormat("HHmm", Locale.US).format(Date(nowMs))
            val suffix = randomLetters.lowercase(Locale.ROOT).filter { it in 'a'..'z' }.padEnd(4, 'x').take(4)
            return "photo-$suffix-$stamp.jpg"
        }

        fun createCameraCaptureTarget(context: Context): Pair<File, Uri> {
            val dir = File(context.cacheDir, "camera").apply { mkdirs() }
            val file = File(dir, buildCameraFilename())
            if (!file.exists()) file.createNewFile()
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            return file to uri
        }

        fun cameraIntent(outputUri: Uri): Intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, outputUri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
