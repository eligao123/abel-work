package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.model.TaskTokenLedger
import org.mobileagent.v2.app.model.TokenUsageFormatter
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import java.nio.file.Path

class ChatTokenUsageTest {
    @Test
    fun oldRowsAndCardPayloadsRemainReadableAlongsideTokenMetadata(@TempDir directory: Path) {
        val path = directory.resolve("chat.json")
        val store = ChatHistoryStore(JvmChatStore(path))
        val session = store.createSession("测试会话")
        store.appendMessage(session.sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT, "旧消息", createdAtMs = 1L)
        store.appendMessage(
            session.sessionId, ChatRole.ASSISTANT, ChatMessageKind.TASK_CARD, "旧卡片",
            cardJson = """{"steps":4}""", createdAtMs = 2L,
        )
        val usage = TokenUsageSnapshot(820, 145, 600)
        store.appendMessage(
            session.sessionId, ChatRole.ASSISTANT, ChatMessageKind.VOICE_TRANSCRIPT, "新消息",
            createdAtMs = 3L, usage = usage, voiceElapsedMs = 12_000L,
        )

        val (oldMessage, oldCard, newMessage) = ChatHistoryStore(JvmChatStore(path)).loadMessages(session.sessionId)
        assertNull(oldMessage.usage)
        assertNull(oldMessage.voiceElapsedMs)
        assertNull(oldCard.usage)
        assertEquals("""{"steps":4}""", oldCard.cardJson)
        assertEquals(usage, newMessage.usage)
        assertEquals(12_000L, newMessage.voiceElapsedMs)
        assertEquals("↑820 ↓145 ⚡600", TokenUsageFormatter.format(usage))
    }

    @Test
    fun cumulativeUsageIncludesAllRequestsAndMarksAnyEstimate() {
        val ledger = TaskTokenLedger()
        assertNull(ledger.snapshot())
        ledger.add(TokenUsageSnapshot(5_000, 700, 600))
        val total = ledger.add(TokenUsageSnapshot(800, 220, estimated = true))
        assertEquals(total, ledger.snapshot())
        assertEquals("~↑5.8k ↓920 ⚡600 · 6.7k tok", TokenUsageFormatter.formatTotal(total))
    }
}
