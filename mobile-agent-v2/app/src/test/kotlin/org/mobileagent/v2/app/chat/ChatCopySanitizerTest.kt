package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatCopySanitizerTest {
    @Test
    fun removesVoiceHeaderAndTokenTimestampFooter() {
        val display = "语音 00:09\r\n你好，Mars。\r\n下一行。\r\n↑820 ↓145 ⚡600 · 14:27"
        assertEquals("你好，Mars。\n下一行。", ChatCopySanitizer.plainText(display))
    }

    @Test
    fun removesEstimatedTotalsAndMikaLabel() {
        val display = "价格已确认。\nMika Token：~↑5.8k ↓920 ⚡600 · 6.7k tok · 18:04"
        assertEquals("价格已确认。", ChatCopySanitizer.plainText(display))
    }

    @Test
    fun removesInlineBadgesAndFooter() {
        val display = "[21:00] 【语音 00:07】 正文 ↑820 ↓145 · 21:00"
        assertEquals("正文", ChatCopySanitizer.plainText(display))
        assertEquals("正文", ChatCopySanitizer.plainText("语音 00:07 · 正文 · 21:00"))
        assertEquals("正文", ChatCopySanitizer.plainText("[21:00]正文 (语音 00:07)"))
    }

    @Test
    fun removesStandaloneTimestamp() {
        assertEquals("正文", ChatCopySanitizer.plainText("正文\n09:14"))
    }

    @Test
    fun preservesBodyTimesArrowsIndentationAndLineBreaks() {
        val body = "约 14:25 开会，按 ↑ / ↓ 选择\n\n    [12:00] 这行是示例\n    println(\"语音 00:30\")"
        assertEquals(body, ChatCopySanitizer.plainText(body + "\n↑40 ↓16 · 12:30"))
        assertEquals("会议时间是 12:34", ChatCopySanitizer.plainText("会议时间是 12:34"))
    }

    @Test
    fun metadataOnlyProducesEmptyText() {
        assertEquals("", ChatCopySanitizer.plainText("\n语音 00:00\n↑0 ↓0 · 08:00\n"))
        assertEquals("", ChatCopySanitizer.plainText("  "))
    }

    @Test
    fun persistsOnlyCallsWithFinalizedTranscriptTurns() {
        assertFalse(ChatCopySanitizer.shouldPersistCallSummary(-1))
        assertFalse(ChatCopySanitizer.shouldPersistCallSummary(0))
        assertTrue(ChatCopySanitizer.shouldPersistCallSummary(1))
        assertTrue(ChatCopySanitizer.shouldPersistCallSummary(3))
    }
}
