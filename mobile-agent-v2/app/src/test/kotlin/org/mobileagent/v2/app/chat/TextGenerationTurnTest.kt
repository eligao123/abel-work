package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TextGenerationTurnTest {
    private fun turn(
        partial: String = "已经输出的前半段",
        cancelled: MutableList<String> = mutableListOf(),
    ) = TextGenerationTurn(
        sessionId = "chat-1",
        messageId = "assistant-1",
        userMessageId = "user-1",
        userText = "帮我总结",
        createdAtMs = 100L,
        partial = { partial },
        onCancel = { cancelled += it },
    )

    @Test
    fun cancelWinsOnceAndPreservesOnlyTheStreamedPrefix() {
        val cancelled = mutableListOf<String>()
        val turn = turn(cancelled = cancelled)
        assertTrue(turn.cancel())
        assertFalse(turn.cancel())
        assertFalse(turn.tryCommit())
        assertEquals(listOf("已经输出的前半段"), cancelled)
    }

    @Test
    fun commitBlocksLateCancelSoFinalAnswerIsNeverDuplicated() {
        val cancelled = mutableListOf<String>()
        val turn = turn(cancelled = cancelled)
        assertTrue(turn.tryCommit())
        assertFalse(turn.cancel())
        assertTrue(cancelled.isEmpty())
    }

    @Test
    fun discardOrBlankPartialNeverEmitsPartialText() {
        val cancelled = mutableListOf<String>()
        val discarded = turn(cancelled = cancelled)
        assertTrue(discarded.discard())
        assertFalse(discarded.cancel())

        val blank = turn(partial = "   ", cancelled = cancelled)
        assertTrue(blank.cancel())
        assertEquals(listOf(""), cancelled)
    }
}
