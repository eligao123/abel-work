package org.mobileagent.v2.app.video

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

/** Exports generated MP4 artifacts to Android MediaStore Gallery or opens them via FileProvider. */
object VideoGalleryExporter {
    fun saveToGallery(context: Context, mp4File: File, title: String): Result<String> = runCatching {
        require(mp4File.isFile && mp4File.length() > 0L) { "视频文件不存在或为空" }
        val safeName = title.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_').take(40).ifEmpty { "abel_video" }
        val displayName = "${safeName}_${System.currentTimeMillis() / 1000}.mp4"
        val resolver = context.applicationContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Abel")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("无法创建相册视频条目")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                mp4File.inputStream().use { input -> input.copyTo(out) }
            } ?: error("无法写入相册输出流")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            "已保存到相册 Movies/Abel/$displayName"
        } catch (err: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw err
        }
    }

    fun openInSystemPlayer(context: Context, mp4File: File): Boolean = runCatching {
        if (!mp4File.isFile || mp4File.length() <= 0L) return false
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            mp4File.canonicalFile,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    /** One-tap share sheet for a rendered MP4 (FileProvider content URI + read permission grant). */
    fun shareVideo(context: Context, mp4File: File, title: String): Boolean = runCatching {
        if (!mp4File.isFile || mp4File.length() <= 0L) return false
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            mp4File.canonicalFile,
        )
        val cleanTitle = title.trim().take(80).ifEmpty { "我的视频" }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, cleanTitle)
            putExtra(Intent.EXTRA_TITLE, cleanTitle)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "分享到").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        true
    }.getOrDefault(false)

    /** Saves a rendered PNG poster frame into the system gallery under Pictures/Abel. */
    fun savePosterToGallery(context: Context, pngFile: File, title: String): Result<String> = runCatching {
        require(pngFile.isFile && pngFile.length() > 0L) { "封面图片不存在或为空" }
        val safeName = title.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_').take(40).ifEmpty { "abel_poster" }
        val displayName = "${safeName}_${System.currentTimeMillis() / 1000}.png"
        val resolver = context.applicationContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Abel")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("无法创建相册图片条目")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                pngFile.inputStream().use { input -> input.copyTo(out) }
            } ?: error("无法写入相册输出流")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            "已保存到相册 Pictures/Abel/$displayName"
        } catch (err: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw err
        }
    }

    fun managedOutputDir(context: Context): File =
        File(context.applicationContext.filesDir, "video_studio").apply { mkdirs() }

    fun displayMeta(payload: VideoDeliveryCardPayload): String = displayMeta(
        durationMs = payload.durationMs,
        widthPx = payload.widthPx,
        heightPx = payload.heightPx,
        hasAudio = payload.hasAudio,
        fileSizeBytes = payload.fileSizeBytes,
    )

    fun displayMeta(
        durationMs: Long,
        widthPx: Int,
        heightPx: Int,
        hasAudio: Boolean,
        fileSizeBytes: Long,
    ): String {
        val parts = buildList {
            add(VideoFormatters.formatDuration(durationMs))
            add("${widthPx}×${heightPx}")
            add(if (hasAudio) "含旁白" else "无旁白")
            if (fileSizeBytes > 0L) add(VideoFormatters.formatBytes(fileSizeBytes))
        }
        return parts.joinToString(" · ")
    }
}
