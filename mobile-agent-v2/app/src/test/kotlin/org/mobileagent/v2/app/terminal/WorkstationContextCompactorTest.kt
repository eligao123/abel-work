package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WorkstationContextCompactorTest {

    private fun messages(count: Int): List<WorkstationLlmMessage> =
        (0 until count).map { idx -> WorkstationLlmMessage(if (idx == 0) "system" else "user", "msg-$idx") }

    private fun fullContext(round: Int = 7) = WorkstationCompactionContext(
        round = round,
        planTodoDone = 1,
        planTodoTotal = 3,
        projectDir = "proj",
        touchedFiles = listOf("a.kt", "b.kt"),
        lastVerificationNote = "./gradlew test → PASS",
        consecutiveSameError = 2,
        hasLastErrorHash = true,
    )

    @Test
    fun constantsKeepLegacyValues() {
        assertEquals(24, WorkstationContextCompactor.DEFAULT_COMPACT_AFTER_MESSAGES)
        assertEquals(10, WorkstationContextCompactor.COMPACT_PRESERVE_RECENT_MESSAGES)
        assertEquals(450, WorkstationContextCompactor.COMPACT_MAX_OLD_USER_CHARS)
        assertEquals(220, WorkstationContextCompactor.COMPACT_HEAD_CHARS)
        assertEquals("[WORKING_MEMORY_COMPACTION]", WorkstationContextCompactor.COMPACTED_MARKER)
    }

    @Test
    fun doesNotCompactWhenMessageCountEqualsThreshold() {
        val input = messages(24)

        val result = WorkstationContextCompactor.compactIfNeeded(
            messages = input,
            threshold = 24,
            context = fullContext(),
            preserveRecent = 10,
        )

        assertFalse(result.compacted)
        assertEquals(0, result.foldedMessageCount)
        assertTrue(result.foldedMessages.isEmpty())
        assertNull(result.summaryMessage)
        assertEquals(input, result.messages)
    }

    @Test
    fun compactsWhenMessageCountExceedsThresholdAndPreservesHeadTwoTailTen() {
        val input = messages(25)

        val result = WorkstationContextCompactor.compactIfNeeded(
            messages = input,
            threshold = 24,
            context = fullContext(),
            preserveRecent = 10,
        )

        assertTrue(result.compacted)
        assertEquals(13, result.foldedMessageCount)
        assertEquals(input.subList(2, 15), result.foldedMessages)
        assertEquals(13, result.foldedMessages.size)
        assertEquals(13, result.messages.size)
        assertEquals(input[0], result.messages[0])
        assertEquals(input[1], result.messages[1])
        assertEquals(result.summaryMessage, result.messages[2])
        assertEquals(input.subList(15, 25), result.messages.subList(3, 13))
        assertEquals("user", result.summaryMessage?.role)
    }

    @Test
    fun doesNotCompactWhenCompactEndExclusiveIsAtMostThree() {
        val input = messages(5)

        val resultAtBoundary = WorkstationContextCompactor.compactIfNeeded(
            messages = input,
            threshold = 2,
            context = fullContext(),
            preserveRecent = 2,
        )
        assertFalse(resultAtBoundary.compacted)
        assertEquals(input, resultAtBoundary.messages)

        val resultCoercedToTwo = WorkstationContextCompactor.compactIfNeeded(
            messages = messages(4),
            threshold = 2,
            context = fullContext(),
            preserveRecent = 5,
        )
        assertFalse(resultCoercedToTwo.compacted)
        assertTrue(resultCoercedToTwo.foldedMessages.isEmpty())
    }

    @Test
    fun compactsOnceCompactEndExclusiveExceedsThree() {
        val input = messages(6)

        val result = WorkstationContextCompactor.compactIfNeeded(
            messages = input,
            threshold = 2,
            context = fullContext(round = 2),
            preserveRecent = 2,
        )

        assertTrue(result.compacted)
        assertEquals(2, result.foldedMessageCount)
        assertEquals(input.subList(2, 4), result.foldedMessages)
        assertEquals(input.subList(4, 6), result.messages.subList(3, 5))
    }

    @Test
    fun summaryFormatIncludesAllContextFieldsExactly() {
        val input = messages(25)

        val result = WorkstationContextCompactor.compactIfNeeded(
            messages = input,
            threshold = 24,
            context = fullContext(round = 7),
            preserveRecent = 10,
        )

        val expected = listOf(
            "[WORKING_MEMORY_COMPACTION] (folded=13 msgs, round=7):",
            "- Todos: 1/3 done | projectDir=proj",
            "- Modified files: a.kt, b.kt",
            "- Latest verification: ./gradlew test → PASS",
            "- Consecutive identical failures: 2",
        ).joinToString("\n")
        assertEquals(expected, result.summaryMessage?.content)
        assertEquals(expected, result.messages[2].content)
    }

    @Test
    fun summaryOmitsAbsentOrBlankFields() {
        val input = messages(6)

        val result = WorkstationContextCompactor.compactIfNeeded(
            messages = input,
            threshold = 2,
            context = WorkstationCompactionContext(
                round = 3,
                planTodoDone = null,
                planTodoTotal = null,
                projectDir = null,
                touchedFiles = emptyList(),
                lastVerificationNote = "   ",
                consecutiveSameError = 4,
                hasLastErrorHash = false,
            ),
            preserveRecent = 2,
        )

        assertEquals("[WORKING_MEMORY_COMPACTION] (folded=2 msgs, round=3):", result.summaryMessage?.content)
    }
}
