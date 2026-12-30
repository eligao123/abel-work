package org.mobileagent.v2.app.voice

import org.mobileagent.v2.kernel.SensitiveTextRedactor

data class VoiceMemoryTurn(
    val role: String,
    val content: String,
    val createdAtMs: Long = 0L,
) {
    init {
        require(role == ROLE_USER || role == ROLE_ASSISTANT) { "unsupported voice memory role: $role" }
    }

    companion object {
        const val ROLE_USER: String = "user"
        const val ROLE_ASSISTANT: String = "assistant"
    }
}

/**
 * Bounded per-call sliding-window conversation memory shared across voice engines in
 * [VoiceSessionOrchestrator]. Retains up to [maxTurns] conversational turns (2 messages/turn)
 * and at most [maxTotalChars] characters, stripping XML/accessibility dumps and secrets.
 */
class VoiceConversationMemory(
    private val maxTurns: Int = DEFAULT_MAX_TURNS,
    private val maxTotalChars: Int = DEFAULT_MAX_TOTAL_CHARS,
) {
    init {
        require(maxTurns > 0) { "maxTurns must be positive" }
        require(maxTotalChars > 0) { "maxTotalChars must be positive" }
    }

    private val lock = Any()
    private val entries = ArrayDeque<VoiceMemoryTurn>()
    private var totalCharsCount: Int = 0

    fun appendUser(text: String) = append(VoiceMemoryTurn.ROLE_USER, text)

    fun appendAssistant(text: String) = append(VoiceMemoryTurn.ROLE_ASSISTANT, text)

    fun appendTaskReceipt(goal: String, statusSummary: String) {
        val cleanGoal = sanitize(goal).take(MAX_RECEIPT_SEGMENT_CHARS)
        val cleanStatus = sanitize(statusSummary).take(MAX_RECEIPT_SEGMENT_CHARS)
        if (cleanGoal.isEmpty() && cleanStatus.isEmpty()) return
        val receipt = buildString {
            append("[控机回执] ")
            if (cleanGoal.isNotEmpty()) {
                append("任务「").append(cleanGoal).append("」")
            } else {
                append("设备任务")
            }
            if (cleanStatus.isNotEmpty()) {
                append("结果：").append(cleanStatus)
            }
        }
        append(VoiceMemoryTurn.ROLE_ASSISTANT, receipt)
    }

    fun snapshot(): List<VoiceMemoryTurn> = synchronized(lock) { entries.toList() }

    fun totalChars(): Int = synchronized(lock) { totalCharsCount }

    fun isNotEmpty(): Boolean = synchronized(lock) { entries.isNotEmpty() }

    fun clear() = synchronized(lock) {
        entries.clear()
        totalCharsCount = 0
    }

    private fun append(role: String, rawText: String) {
        val cleaned = sanitize(rawText).take(MAX_SINGLE_MESSAGE_CHARS).trim()
        if (cleaned.isEmpty()) return
        val turn = VoiceMemoryTurn(role, cleaned)
        synchronized(lock) {
            val last = entries.lastOrNull()
            if (last != null && last == turn) return
            entries.addLast(turn)
            totalCharsCount += turn.content.length
            val maxMessages = maxTurns * 2
            while (entries.size > maxMessages || (totalCharsCount > maxTotalChars && entries.size > 1)) {
                val removed = entries.removeFirst()
                totalCharsCount = (totalCharsCount - removed.content.length).coerceAtLeast(0)
            }
            if (totalCharsCount > maxTotalChars && entries.size == 1) {
                val only = entries.removeFirst()
                val trimmed = VoiceMemoryTurn(only.role, only.content.take(maxTotalChars))
                entries.addLast(trimmed)
                totalCharsCount = trimmed.content.length
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_TURNS: Int = 8
        const val DEFAULT_MAX_TOTAL_CHARS: Int = 4_000
        private const val MAX_SINGLE_MESSAGE_CHARS: Int = 1_000
        private const val MAX_RECEIPT_SEGMENT_CHARS: Int = 180

        private const val REDACTED_SURFACE = "[已脱敏界面数据]"
        private val MEMORY_REDACTION = SensitiveTextRedactor.Policy(
            bareKeyReplacement = "[REDACTED_KEY]",
            credentialLabel = SensitiveTextRedactor.CredentialLabel.LOWERCASE_KEY,
            surfaceReplacement = REDACTED_SURFACE,
            legacyVoiceKeyPrefixes = true,
        )
        private val WHITESPACE_PATTERN = Regex("\\s+")

        internal fun sanitize(raw: String): String =
            SensitiveTextRedactor.redact(raw, MEMORY_REDACTION)
                .replace(WHITESPACE_PATTERN, " ")
                .trim()
                .takeUnless { it == REDACTED_SURFACE }
                .orEmpty()
    }
}
