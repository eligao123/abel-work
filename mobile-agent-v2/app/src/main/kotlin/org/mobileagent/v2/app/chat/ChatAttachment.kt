package org.mobileagent.v2.app.chat

import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Base64

sealed interface ChatAttachment {
    val name: String

    data class Image(override val name: String, val jpeg: ByteArray, val thumbnail: ByteArray) : ChatAttachment
    data class Text(override val name: String, val text: String) : ChatAttachment
}

internal data class ChatAttachmentPreview(val name: String, val thumbnail: ByteArray? = null) {
    fun encode(): String = StrictJsonCodec.encode(buildMap {
        put("attachmentName", name)
        thumbnail?.let { put("thumbnail", Base64.getEncoder().encodeToString(it)) }
    })

    companion object {
        fun from(attachment: ChatAttachment): ChatAttachmentPreview =
            ChatAttachmentPreview(attachment.name, (attachment as? ChatAttachment.Image)?.thumbnail)

        fun decode(raw: String?): ChatAttachmentPreview? = runCatching {
            val fields = StrictJsonCodec().parseObject(requireNotNull(raw))
            val name = fields["attachmentName"] as String
            val thumbnail = (fields["thumbnail"] as? String)?.let { Base64.getDecoder().decode(it) }
            ChatAttachmentPreview(name, thumbnail)
        }.getOrNull()
    }
}
