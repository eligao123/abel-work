package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.StreamingChatRequest
import org.mobileagent.v2.app.orchestration.conversationIdentity
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Base64

class ChatImageAttachmentTest {
    @Test
    fun scalingCapsTheLongestEdgeAndDoesNotUpscaleSmallImages() {
        assertEquals(ChatAttachmentCodec.ImageSize(1_280, 960), ChatAttachmentCodec.scaledImageSize(4_000, 3_000))
        assertEquals(ChatAttachmentCodec.ImageSize(1, 1_280), ChatAttachmentCodec.scaledImageSize(1, 4_000))
        assertEquals(ChatAttachmentCodec.ImageSize(128, 96), ChatAttachmentCodec.scaledImageSize(1_280, 960, 128))
        assertEquals(ChatAttachmentCodec.ImageSize(60, 40), ChatAttachmentCodec.scaledImageSize(60, 40, 128))
    }

    @Test
    fun jpegDataUrlRoundTripsAtTheSizeLimitAndRejectsLargerOrEmptyImages() {
        val maxSize = ChatAttachmentCodec.MAX_JPEG_BYTES
        val bytes = ByteArray(maxSize) { it.toByte() }
        val dataUrl = ChatAttachmentCodec.jpegDataUrl(bytes)
        val prefix = "data:image/jpeg;base64,"
        assertTrue(dataUrl.startsWith(prefix))
        assertEquals(prefix.length + ((maxSize + 2) / 3) * 4, dataUrl.length)
        assertArrayEquals(bytes, Base64.getDecoder().decode(dataUrl.removePrefix(prefix)))
        assertThrows(IllegalArgumentException::class.java) { ChatAttachmentCodec.jpegDataUrl(ByteArray(maxSize + 1)) }
        assertThrows(IllegalArgumentException::class.java) { ChatAttachmentCodec.jpegDataUrl(byteArrayOf()) }
    }

    @Test
    fun conversationSerializesTextAndImageAndKeepsLocationInTheSystemMessage() {
        val input = "这张图里的招牌写了什么？\n请逐字抄出。"
        val raw = CloudSlowBrainProtocol.buildVoiceConversationRequestJson(
            "vision-model", input, ReasoningEffort.DEFAULT, "api.example.test",
            history = listOf(VoiceMemoryTurn(VoiceMemoryTurn.ROLE_USER, "我要看店招")),
            spokenReply = false,
            identity = conversationIdentity(false, input, "天津市滨海新区"),
            attachment = ChatAttachment.Image("photo.jpg", byteArrayOf(1, 2, 3), byteArrayOf(4)),
        )
        val json = StrictJsonCodec()
        val streaming = StreamingChatRequest(raw, hasImage = true) {}
        val messages = json.parseObject(raw)["messages"] as List<*>
        val system = messages[0] as Map<*, *>
        assertEquals("system", system["role"])
        assertTrue((system["content"] as String).contains("当前参考位置：天津市滨海新区"))
        assertTrue((system["content"] as String).contains("禁止再反问用户所在城市或商圈"))
        assertEquals(mapOf("role" to "user", "content" to "我要看店招"), messages[1])
        assertEquals(
            mapOf(
                "role" to "user",
                "content" to listOf(
                    mapOf("type" to "text", "text" to input),
                    mapOf("type" to "image_url", "image_url" to mapOf("url" to "data:image/jpeg;base64,AQID")),
                ),
            ),
            messages[2],
        )
        for (includeUsage in listOf(true, false)) {
            val body = json.parseObject(streaming.body(includeUsage).decodeToString())
            assertEquals(messages, body["messages"])
            assertEquals(true, body["stream"])
            assertEquals(includeUsage, body.containsKey("stream_options"))
        }
    }

    @Test
    fun previewPersistsTheNameAndThumbnailWithoutTheFullImage() {
        val preview = ChatAttachmentPreview.from(ChatAttachment.Image("vision.jpg", byteArrayOf(5, 6, 7), byteArrayOf(4)))
        val serialized = preview.encode()
        val restored = checkNotNull(ChatAttachmentPreview.decode(serialized))
        assertEquals("vision.jpg", restored.name)
        assertArrayEquals(byteArrayOf(4), restored.thumbnail)
        assertFalse(serialized.contains("BQYH"))
    }
}
