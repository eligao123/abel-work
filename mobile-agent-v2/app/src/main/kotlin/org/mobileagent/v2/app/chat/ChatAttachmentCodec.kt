package org.mobileagent.v2.app.chat

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.Locale
import kotlin.math.roundToInt

internal object ChatAttachmentCodec {
    const val MAX_TEXT_CHARS = 12_000
    const val MAX_IMAGE_SIDE_PX = 1_280
    const val MAX_JPEG_BYTES = 1_024 * 1_024

    private const val TRUNCATION_SUFFIX = "\n[已截断]"
    private const val INVALID_TEXT = "附件不是有效的 UTF-8 文本，可能是二进制文件。"
    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    private val textExtensions = setOf("txt", "md", "json", "csv", "tsv", "log", "kt", "java", "py", "rs", "xml", "yaml")
    private val officeExtensions = setOf("docx", "xlsx", "pptx", "pdf")

    enum class Kind { IMAGE, TEXT }

    sealed interface TextReadResult {
        data class Success(val text: String, val truncated: Boolean) : TextReadResult
        data class Error(val message: String) : TextReadResult
    }

    data class ImageSize(val width: Int, val height: Int)

    fun isOfficeBinary(displayName: String): Boolean =
        displayName.substringAfterLast('.', "").lowercase(Locale.ROOT) in officeExtensions

    fun kindOf(displayName: String): Kind? = when (displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        in imageExtensions -> Kind.IMAGE
        in textExtensions, in officeExtensions -> Kind.TEXT
        else -> null
    }

    /** Reads a bounded UTF-8 prefix and closes [input], including on failure. */
    fun readText(displayName: String, input: InputStream): TextReadResult = try {
        input.use { stream ->
            if (kindOf(displayName) == Kind.TEXT) {
                val reader = InputStreamReader(stream, Charsets.UTF_8.newDecoder()).buffered()
                readTextPrefix(reader)
            } else {
                TextReadResult.Error("不支持此文本附件的文件后缀。")
            }
        }
    } catch (_: CharacterCodingException) {
        TextReadResult.Error(INVALID_TEXT)
    } catch (_: IOException) {
        TextReadResult.Error("无法读取附件，请重新选择文件。")
    }

    private fun readTextPrefix(reader: BufferedReader): TextReadResult {
        val text = StringBuilder()
        var next = reader.read()
        if (next == 0xFEFF) next = reader.read()
        while (next != -1) {
            val character = next.toChar()
            if (character.isISOControl() && character != '\t' && character != '\r' && character != '\n') {
                return TextReadResult.Error(INVALID_TEXT)
            }
            if (text.length == MAX_TEXT_CHARS) {
                val end = MAX_TEXT_CHARS - TRUNCATION_SUFFIX.length
                text.setLength(if (text[end - 1].isHighSurrogate()) end - 1 else end)
                return TextReadResult.Success(text.append(TRUNCATION_SUFFIX).toString(), truncated = true)
            }
            text.append(character)
            next = reader.read()
        }
        return TextReadResult.Success(text.toString(), truncated = false)
    }

    fun scaledImageSize(width: Int, height: Int, maxSide: Int = MAX_IMAGE_SIDE_PX): ImageSize {
        require(width > 0 && height > 0) { "图片宽高必须大于 0。" }
        val longEdge = maxOf(width, height)
        if (longEdge <= maxSide) return ImageSize(width, height)
        val scale = maxSide.toDouble() / longEdge
        return ImageSize((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
    }

    fun jpegDataUrl(jpegBytes: ByteArray): String {
        checkJpegSize(jpegBytes.size)
        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpegBytes)
    }

    fun checkJpegSize(size: Int) {
        require(size > 0) { "JPEG 图片内容为空。" }
        require(size <= MAX_JPEG_BYTES) { "压缩后的图片超过 1 MiB，请裁剪后重试。" }
    }

    fun textBlock(text: String): Map<String, Any> = mapOf("type" to "text", "text" to text)

    fun imageBlock(jpegBytes: ByteArray): Map<String, Any> =
        mapOf("type" to "image_url", "image_url" to mapOf("url" to jpegDataUrl(jpegBytes)))
}
