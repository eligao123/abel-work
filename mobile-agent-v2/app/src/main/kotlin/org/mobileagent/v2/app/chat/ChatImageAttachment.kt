package org.mobileagent.v2.app.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File

internal object ChatImageAttachment {
    private const val MAX_SOURCE_BYTES = 32L * 1_024 * 1_024
    private const val MAX_SOURCE_PIXELS = 100_000_000L
    private const val JPEG_QUALITY = 80
    private const val THUMBNAIL_EDGE = 128

    fun read(context: Context, uri: Uri, name: String): ChatAttachment.Image {
        val source = File.createTempFile("mars-photo-", ".tmp", context.cacheDir)
        try {
            val stream = requireNotNull(context.contentResolver.openInputStream(uri)) { "无法打开图片。" }
            stream.use { input ->
                source.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val length = input.read(buffer)
                        if (length < 0) break
                        total += length
                        require(total <= MAX_SOURCE_BYTES) { "原图超过 32 MiB，请裁剪后重试。" }
                        output.write(buffer, 0, length)
                    }
                }
            }
            return decode(source, name)
        } finally {
            source.delete()
        }
    }

    private fun decode(source: File, name: String): ChatAttachment.Image {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
            val width = info.size.width
            val height = info.size.height
            require(width.toLong() * height <= MAX_SOURCE_PIXELS) { "原图像素过多，请裁剪后重试。" }
            val size = ChatAttachmentCodec.scaledImageSize(width, height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(size.width, size.height)
        }
        try {
            val jpeg = encodeJpeg(bitmap)
            val size = ChatAttachmentCodec.scaledImageSize(bitmap.width, bitmap.height, THUMBNAIL_EDGE)
            val thumbnail = Bitmap.createScaledBitmap(bitmap, size.width, size.height, true)
            try {
                return ChatAttachment.Image(name, jpeg, encodeJpeg(thumbnail))
            } finally {
                if (thumbnail !== bitmap) thumbnail.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun encodeThumbnailJpeg(jpegBytes: ByteArray): ByteArray = runCatching {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(jpegBytes)) { decoder, info, _ ->
            val size = ChatAttachmentCodec.scaledImageSize(info.size.width, info.size.height, THUMBNAIL_EDGE)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(size.width, size.height)
        }
        try {
            encodeJpeg(bitmap)
        } finally {
            bitmap.recycle()
        }
    }.getOrDefault(ByteArray(0))

    private fun encodeJpeg(bitmap: Bitmap): ByteArray {
        val output = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) { "图片压缩失败。" }
        ChatAttachmentCodec.checkJpegSize(output.size())
        return output.toByteArray()
    }
}
