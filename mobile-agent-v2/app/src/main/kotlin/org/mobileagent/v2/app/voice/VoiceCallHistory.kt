package org.mobileagent.v2.app.voice

import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.model.TaskTokenLedger
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.app.chat.VoiceCallRecord
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import java.util.UUID

/** Per-call data owned by the voice session lock. Only sanitized final turns contribute to the summary. */
internal class VoiceCallHistory(
    val sessionId: String,
    private val startedAtMs: Long,
    private val startingUsage: Map<VoiceEngineKind, VoiceEngineUsageRecord>,
    private val clock: Clock,
) {
    private val callId = UUID.randomUUID().toString()
    private val recentLines = ArrayDeque<String>()
    private data class Draft(val id: String, val text: String, val message: ChatMessage)
    private val drafts = linkedMapOf<ChatRole, Draft>()
    private val finalMessages = ArrayDeque<ChatMessage>()
    private val tokens = TaskTokenLedger()
    private val pendingUsage = mutableMapOf<ChatRole, TokenUsageSnapshot>()
    private var sessionStartElapsedMs: Long? = null
    private var turnCount = 0
    private var assistantSinceUser = false
    private var lastUserText = ""
    var engine: VoiceEngineKind? = null

    fun markConnected() {
        if (sessionStartElapsedMs == null) sessionStartElapsedMs = clock.monotonicNanos() / 1_000_000
    }

    fun messages(): List<ChatMessage> = finalMessages.toList() + drafts.values.map(Draft::message)

    fun usage(): TokenUsageSnapshot? = tokens.snapshot()

    fun clearDrafts() {
        drafts.clear()
        pendingUsage.clear()
    }

    fun clearAssistantDraft() {
        drafts.remove(ChatRole.ASSISTANT)
        pendingUsage.remove(ChatRole.ASSISTANT)
    }

    fun recordUsage(usage: TokenUsageSnapshot, forUser: Boolean) {
        tokens.add(usage)
        val role = if (forUser) ChatRole.USER else ChatRole.ASSISTANT
        val previous = pendingUsage[role]
        pendingUsage[role] = previous?.plus(usage) ?: usage
    }

    fun recordTranscript(
        isUser: Boolean,
        rawText: String,
        isFinal: Boolean,
        replacePartial: Boolean,
        nowMs: Long,
    ): ChatMessage? {
        val role = if (isUser) ChatRole.USER else ChatRole.ASSISTANT
        val draft = drafts[role]
        if (isFinal || rawText.isBlank() && replacePartial) drafts.remove(role)
        val fullText = if (isFinal || replacePartial) rawText else draft?.text.orEmpty() + rawText
        val clean = ChatHistoryStore.clean(fullText.take(MAX_TRANSCRIPT_CHARS))
        val exact = if (isFinal) pendingUsage.remove(role) else pendingUsage[role]
        if (clean.isBlank()) return null
        val usage = exact ?: if (isFinal && !isUser && engine != VoiceEngineKind.CASCADE_FALLBACK) {
            TokenUsageSnapshot.estimate(lastUserText, clean).also(tokens::add)
        } else null
        val message = ChatMessage(
            draft?.id ?: UUID.randomUUID().toString(), sessionId, role, ChatMessageKind.VOICE_TRANSCRIPT,
            clean, null, draft?.message?.createdAtMs ?: nowMs, usage, elapsedMs(), isStreaming = !isFinal,
        )
        if (!isFinal) {
            drafts[role] = Draft(message.messageId, fullText.take(MAX_TRANSCRIPT_CHARS), message)
            return null
        }
        if (isUser) {
            if (turnCount == 0 || assistantSinceUser) turnCount++
            assistantSinceUser = false
            lastUserText = clean
        } else {
            if (turnCount == 0) turnCount++
            assistantSinceUser = true
        }
        if (!Gate1TaintScanner.containsTaint(clean)) {
            if (recentLines.size >= MAX_SUMMARY_LINES) recentLines.removeFirst()
            val prefix = if (isUser) "我：" else "Abel："
            recentLines.addLast(prefix + clean.replace(Regex("\\s+"), " ").take(140))
        }
        if (finalMessages.size >= MAX_VISIBLE_FINALS) finalMessages.removeFirst()
        finalMessages.addLast(message)
        return message
    }

    private fun elapsedMs(): Long? = sessionStartElapsedMs?.let { start ->
        (clock.monotonicNanos() / 1_000_000 - start).coerceAtLeast(0L)
    }

    fun finish(reason: String, nowMs: Long, usage: Map<VoiceEngineKind, VoiceEngineUsageRecord>): VoiceCallRecord {
        val byEngine = usage.mapNotNull { (kind, after) ->
            val before = startingUsage.getValue(kind)
            val deltas = mapOf(
                "durationSeconds" to delta(after.durationSeconds, before.durationSeconds),
                "estimatedInputAudioTokens" to delta(after.estimatedInputAudioTokens, before.estimatedInputAudioTokens),
                "estimatedOutputAudioTokens" to delta(after.estimatedOutputAudioTokens, before.estimatedOutputAudioTokens),
                "promptTokens" to delta(after.reportedPromptTokens, before.reportedPromptTokens),
                "completionTokens" to delta(after.reportedCompletionTokens, before.reportedCompletionTokens),
                "failovers" to delta(after.failoverCount.toLong(), before.failoverCount.toLong()),
            )
            if (deltas.values.all { it == 0L }) null else kind.name to deltas
        }.toMap()
        val summary = buildString {
            if (recentLines.isEmpty()) append("本次通话没有定稿转写。")
            else append(recentLines.joinToString("\n"))
        }
        val lastMessageAtMs = finalMessages.maxOfOrNull(ChatMessage::createdAtMs) ?: startedAtMs
        return VoiceCallRecord(
            callId, sessionId, engine?.name ?: "UNAVAILABLE", startedAtMs, maxOf(nowMs, startedAtMs, lastMessageAtMs),
            reason, summary, StrictJsonCodec.encode(byEngine),
            elapsedMs()?.let { (it / 1_000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }, turnCount, usage(),
        )
    }

    private fun delta(after: Long, before: Long): Long = (after - before).coerceAtLeast(0L)

    private companion object {
        const val MAX_SUMMARY_LINES = 4
        const val MAX_TRANSCRIPT_CHARS = 4_000
        const val MAX_VISIBLE_FINALS = 32
    }
}
