package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.chat.ChatAttachmentCodec.ImageSize
import org.mobileagent.v2.app.chat.ChatAttachmentCodec.Kind
import org.mobileagent.v2.app.chat.ChatAttachmentCodec.TextReadResult
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class ChatAttachmentCodecTest {
    @Test
    fun usesCaseInsensitiveExtensionAllowlists() {
        for (extension in listOf("txt", "md", "json", "csv", "log", "kt", "java", "py", "rs", "xml", "yaml")) {
            assertEquals(Kind.TEXT, ChatAttachmentCodec.kindOf("file.$extension"))
        }
        for (extension in listOf("JPG", "JPEG", "PNG", "WEBP", "GIF", "BMP", "HEIC", "HEIF")) {
            assertEquals(Kind.IMAGE, ChatAttachmentCodec.kindOf("file.$extension"))
        }
        listOf("file", "photo.jpg.exe", "archive.zip", "image.svg", "source.sh").forEach { name ->
            assertNull(ChatAttachmentCodec.kindOf(name), name)
        }
    }

    @Test
    fun readsUtf8AndStripsOnlyTheLeadingBom() {
        val body = "中文🙂\r\n\tval x = 1"
        assertEquals(TextReadResult.Success(body, false), read("\uFEFF$body"))
        assertEquals(TextReadResult.Success("", false), read(""))
    }

    @Test
    fun keepsExactLimitAndCountsTruncationMarkerInOutputLimit() {
        val limit = ChatAttachmentCodec.MAX_TEXT_CHARS
        val text = "文".repeat(limit)
        assertEquals(TextReadResult.Success(text, false), read(text))
        val truncated = assertInstanceOf(TextReadResult.Success::class.java, read(text + "尾"))
        assertTrue(truncated.truncated)
        assertEquals(limit, truncated.text.length)
        assertEquals("文".repeat(limit - "\n[已截断]".length) + "\n[已截断]", truncated.text)
    }

    @Test
    fun doesNotSplitSurrogatePairsAtTheTruncationBoundary() {
        val prefix = "x".repeat(ChatAttachmentCodec.MAX_TEXT_CHARS - "\n[已截断]".length - 1)
        val truncated = read(prefix + "🙂" + "x".repeat(20))
        assertEquals(TextReadResult.Success("$prefix\n[已截断]", true), truncated)
    }

    @Test
    fun rejectsMalformedUtf8AndBinaryControlCharacters() {
        val binary = listOf(byteArrayOf(0xc3.toByte(), 0x28), byteArrayOf(0x50, 0, 0x4b))
        binary.forEach { bytes ->
            val error = assertInstanceOf(
                TextReadResult.Error::class.java,
                ChatAttachmentCodec.readText("fake.txt", bytes.inputStream()),
            )
            assertTrue(error.message.contains("UTF-8"))
        }
    }

    @Test
    fun rejectsUnsupportedTextExtensionsAndClosesTheStream() {
        var closed = false
        val input = object : ByteArrayInputStream("合法文本".toByteArray()) {
            override fun close() {
                closed = true
            }
        }
        val error = assertInstanceOf(TextReadResult.Error::class.java, ChatAttachmentCodec.readText("data.exe", input))
        assertTrue(error.message.contains("后缀"))
        assertTrue(closed)
    }

    @Test
    fun returnsReadableIoError() {
        val input = object : InputStream() {
            override fun read(): Int = throw IOException("provider details")
        }
        val error = assertInstanceOf(TextReadResult.Error::class.java, ChatAttachmentCodec.readText("data.txt", input))
        assertTrue(error.message.contains("无法读取附件"))
        assertFalse(error.message.contains("provider details"))
    }

    @Test
    fun readsOnlyABoundedPrefix() {
        var bytesRead = 0
        val input = object : InputStream() {
            override fun read(): Int {
                bytesRead++
                return 'a'.code
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                buffer.fill('a'.code.toByte(), offset, offset + length)
                bytesRead += length
                return length
            }
        }
        val text = assertInstanceOf(TextReadResult.Success::class.java, ChatAttachmentCodec.readText("large.log", input))
        assertTrue(text.truncated)
        assertTrue(bytesRead < 32_768, "Read $bytesRead bytes")
    }

    @Test
    fun scalesDownWithoutUpscalingOrProducingZeroDimensions() {
        assertEquals(ImageSize(640, 480), ChatAttachmentCodec.scaledImageSize(640, 480))
        assertEquals(ImageSize(1_280, 960), ChatAttachmentCodec.scaledImageSize(4_000, 3_000))
        assertEquals(ImageSize(960, 1_280), ChatAttachmentCodec.scaledImageSize(3_000, 4_000))
        assertEquals(ImageSize(1, 1_280), ChatAttachmentCodec.scaledImageSize(1, Int.MAX_VALUE))
        assertThrows(IllegalArgumentException::class.java) { ChatAttachmentCodec.scaledImageSize(0, 200) }
    }

    @Test
    fun constructsChatCompletionsContentBlocksWithStandardBase64() {
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
        val dataUrl = "data:image/jpeg;base64,/9j/2Q=="
        assertEquals(dataUrl, ChatAttachmentCodec.jpegDataUrl(jpeg))
        assertEquals(mapOf("type" to "text", "text" to "请查看附件"), ChatAttachmentCodec.textBlock("请查看附件"))
        assertEquals(
            mapOf("type" to "image_url", "image_url" to mapOf("url" to dataUrl)),
            ChatAttachmentCodec.imageBlock(jpeg),
        )
    }

    private fun read(text: String) = ChatAttachmentCodec.readText("note.KT", text.byteInputStream())
}
