package org.mobileagent.v2.app.chat

/**
 * Pure Kotlin, in-memory short-term cache of the most recent user-uploaded image per chat session.
 *
 * Keeps visual follow-up questions (e.g., "那下边有行小字", "菜单上边", "我不知道这个地址在哪里")
 * grounded in the just-shared image for up to [maxFollowUpTurns] subsequent turns within [ttlMs].
 * Never persisted to disk and cleared on explicit [clear] / [clearAll].
 */
internal class SessionVisualContextCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxFollowUpTurns: Int = DEFAULT_MAX_FOLLOWUP_TURNS,
) {
    private data class Entry(
        val image: ChatAttachment.Image,
        val capturedAtMs: Long,
        var turnsSinceAttach: Int = 0,
    )

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun record(sessionId: String, image: ChatAttachment.Image, nowMs: Long) {
        if (sessionId.isBlank()) return
        entries[sessionId] = Entry(image = image, capturedAtMs = nowMs, turnsSinceAttach = 0)
    }

    @Synchronized
    fun resolveForTurn(
        sessionId: String,
        currentAttachment: ChatAttachment?,
        userText: String,
        nowMs: Long,
    ): ChatAttachment? {
        if (currentAttachment is ChatAttachment.Image) {
            record(sessionId, currentAttachment, nowMs)
            return currentAttachment
        }
        if (currentAttachment != null) {
            return currentAttachment
        }
        val entry = entries[sessionId] ?: return null
        val age = nowMs - entry.capturedAtMs
        if (age < 0L || age > ttlMs || entry.turnsSinceAttach >= maxFollowUpTurns) {
            entries.remove(sessionId)
            return null
        }
        entry.turnsSinceAttach += 1
        return if (isVisualFollowUp(userText)) entry.image else null
    }

    /** Returns the unexpired latest image for [sessionId] without consuming a follow-up turn slot. */
    @Synchronized
    fun peekLatest(sessionId: String, nowMs: Long): ChatAttachment.Image? {
        if (sessionId.isBlank()) return null
        val entry = entries[sessionId] ?: return null
        val age = nowMs - entry.capturedAtMs
        if (age < 0L || age > ttlMs) {
            entries.remove(sessionId)
            return null
        }
        return entry.image
    }

    @Synchronized
    fun clear(sessionId: String) {
        entries.remove(sessionId)
    }

    @Synchronized
    fun clearAll() {
        entries.clear()
    }

    companion object {
        const val DEFAULT_TTL_MS = 10L * 60_000L
        const val DEFAULT_MAX_FOLLOWUP_TURNS = 3
        private val VISUAL_FOLLOWUP_CUE = Regex(
            "(?:这|那|图|照片|截图|上边|上面|下边|下面|底|顶|小字|菜单|地址|店名|里面|写|看|推荐|哪个|价格|多少|字|生成|画|改图|修图|风格|海报|重绘|变|换背景|P图)",
        )

        internal fun isVisualFollowUp(text: String): Boolean =
            text.isNotBlank() && VISUAL_FOLLOWUP_CUE.containsMatchIn(text)
    }
}
