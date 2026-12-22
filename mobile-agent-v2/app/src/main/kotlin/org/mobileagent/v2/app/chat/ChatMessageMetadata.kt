package org.mobileagent.v2.app.chat

import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.kernel.StrictJsonCodec

/** Optional message metadata is stored alongside the existing card payload. */
internal data class ChatMessageMetadata(val usage: TokenUsageSnapshot?, val voiceElapsedMs: Long?) {
    companion object {
        private val json = StrictJsonCodec()

        fun encode(message: ChatMessage): String? {
            if (message.usage == null && message.voiceElapsedMs == null) return message.cardJson
            val fields = message.cardJson?.let(json::parseObject).orEmpty().toMutableMap()
            message.usage?.let { fields["usage"] = it.fields() }
            message.voiceElapsedMs?.let { fields["voiceElapsedMs"] = it }
            return StrictJsonCodec.encode(fields)
        }

        fun decode(raw: String?): ChatMessageMetadata {
            val fields = raw?.let { runCatching { json.parseObject(it) }.getOrNull() }.orEmpty()
            val elapsed = (fields["voiceElapsedMs"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull()?.takeIf { it >= 0 }
            return ChatMessageMetadata(TokenUsageSnapshot.fromFields(fields["usage"]), elapsed)
        }
    }
}
