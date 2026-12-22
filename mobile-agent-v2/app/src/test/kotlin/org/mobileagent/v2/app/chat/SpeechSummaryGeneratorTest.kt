package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.ReasoningEffort
import java.util.Locale

class SpeechSummaryGeneratorTest {
    private val locale = Locale.CHINA
    private val longBody = "这是一段需要口语总结的长文本内容。".repeat(10)

    @Test
    fun shortPlainTextSkipsModelCallEntirely() {
        var calls = 0
        val generator = SpeechSummaryGenerator(SpeechSummaryClient { _, _ ->
            calls += 1
            "不应调用"
        })
        val shortText = "字".repeat(120)
        assertFalse(generator.shouldSummarize(shortText))
        assertNull(generator.summarize("short", shortText, locale))
        assertEquals(0, calls)

        assertFalse(generator.shouldSummarize("**重点**：普通短回复。".padEnd(10, '好')))
        assertTrue(generator.shouldSummarize("字".repeat(121)))
        val longText = "字".repeat(121)
        assertEquals("总结结果。", SpeechSummaryGenerator(SpeechSummaryClient { _, _ ->
            calls += 1
            "总结结果。"
        }).summarize("long", longText, locale))
        assertEquals(1, calls)
    }

    @Test
    fun structuredContentTriggersSummaryEvenWhenShort() {
        var calls = 0
        val generator = SpeechSummaryGenerator(SpeechSummaryClient { _, _ ->
            calls += 1
            "表格式总结。"
        })
        val table = "| 方案 | 说明 |\n| --- | --- |\n| A | 稳妥 |"
        val list = "- 第一项\n- 第二项"
        val code = "```kotlin\nval secret = 1\n```"
        assertTrue(generator.shouldSummarize(table))
        assertTrue(generator.shouldSummarize(list))
        assertTrue(generator.shouldSummarize(code))
        assertEquals("表格式总结。", generator.summarize("table", table, locale))
        assertEquals("表格式总结。", generator.summarize("list", list, locale))
        assertEquals("表格式总结。", generator.summarize("code", code, locale))
        assertEquals(3, calls)
    }

    @Test
    fun requestUsesFixedLowBudgetPromptAndSummaryIsSanitized() {
        val requests = mutableListOf<SpeechSummaryRequest>()
        val generator = SpeechSummaryGenerator(SpeechSummaryClient { request, _ ->
            requests += request
            "## 结论\n**先做第一件事**，再做第二件事。\n- 保持简单\n> 不要编造。"
        })
        val spoken = checkNotNull(generator.summarize("budget", longBody, locale))
        val request = requests.single()
        assertEquals(ReasoningEffort.NONE, request.reasoningEffort)
        assertTrue(request.maxTokens in 180..220, "maxTokens=${request.maxTokens}")
        assertEquals(5_000L, request.timeoutMs)
        assertEquals(longBody, request.body)
        assertTrue("2–3 句自然口语" in request.systemPrompt)
        assertTrue("60–120 字" in request.systemPrompt)
        assertTrue("先给核心结论再补 1–2 个关键点" in request.systemPrompt)
        assertTrue("禁止 Markdown 符号、列表符、代码块与生硬字段名" in request.systemPrompt)
        assertTrue("不编造原文没有的事实" in request.systemPrompt)
        assertFalse("##" in spoken, spoken)
        assertFalse("**" in spoken, spoken)
        assertFalse("\n- " in spoken, spoken)
        assertFalse(">" in spoken, spoken)
        assertTrue(spoken.contains("先做第一件事"), spoken)
        assertTrue(spoken.contains("不要编造"), spoken)
    }

    @Test
    fun sameMessageContentAndLocaleReusesCacheWhileDifferentKeysMiss() {
        var calls = 0
        val generator = SpeechSummaryGenerator(SpeechSummaryClient { _, _ ->
            calls += 1
            "缓存总结。"
        })
        assertEquals("缓存总结。", generator.summarize("m1", longBody, locale))
        assertEquals("缓存总结。", generator.summarize("m1", longBody, locale))
        assertEquals(1, calls)
        assertEquals("缓存总结。", generator.summarize("m1", longBody, locale))
        assertEquals(1, calls)

        generator.summarize("m2", longBody, locale)
        assertEquals(2, calls)
        generator.summarize("m1", longBody, Locale.US)
        assertEquals(3, calls)
        generator.summarize("m1", longBody + "补充一段内容。", locale)
        assertEquals(4, calls)
    }

    @Test
    fun cacheKeepsOnlyTheMostRecentThirtyTwoEntries() {
        var calls = 0
        val generator = SpeechSummaryGenerator(SpeechSummaryClient { _, _ ->
            calls += 1
            "LRU 总结。"
        })
        for (index in 0 until 33) {
            generator.summarize("message-$index", longBody, locale)
        }
        assertEquals(33, calls)
        // message-0 was evicted, message-32 is still cached.
        generator.summarize("message-32", longBody, locale)
        assertEquals(33, calls)
        generator.summarize("message-0", longBody, locale)
        assertEquals(34, calls)
    }

    @Test
    fun failuresReturnNullSilentlyAndNeverCache() {
        val failures = listOf<SpeechSummaryClient>(
            SpeechSummaryClient { _, _ -> null },
            SpeechSummaryClient { _, _ -> "   " },
            SpeechSummaryClient { _, _ -> "```\nval only = code\n```" },
            SpeechSummaryClient { _, _ -> throw IllegalStateException("HTTP 502") },
            SpeechSummaryClient { _, _ -> throw RuntimeException("timeout") },
        )
        for (client in failures) {
            val generator = SpeechSummaryGenerator(client)
            assertNull(generator.summarize("fail", longBody, locale))
            assertNull(generator.cachedSummary("fail", longBody, locale))
        }
        var calls = 0
        val generator = SpeechSummaryGenerator(SpeechSummaryClient { _, _ ->
            calls += 1
            "恢复成功。"
        })
        assertNull(generator.summarize("retry", longBody, locale, isCancelled = { true }))
        assertEquals(0, calls)
    }

    @Test
    fun emergencyStopAndCancellationDuringRequestDiscardTheResult() {
        val bus = EmergencyStopBus()
        val generator = SpeechSummaryGenerator(
            client = SpeechSummaryClient { _, isCancelled ->
                bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
                assertTrue(isCancelled())
                "停止后的结果。"
            },
            isEmergencyKilled = bus::isKilled,
        )
        assertNull(generator.summarize("estop", longBody, locale))
        assertNull(generator.cachedSummary("estop", longBody, locale))

        var cancelled = false
        val cancelledGenerator = SpeechSummaryGenerator(SpeechSummaryClient { _, isCancelled ->
            cancelled = true
            assertTrue(isCancelled())
            "取消后的结果。"
        })
        assertNull(cancelledGenerator.summarize("cancel", longBody, locale, isCancelled = { cancelled }))
        assertNull(cancelledGenerator.cachedSummary("cancel", longBody, locale))

        val killedBus = EmergencyStopBus().apply { triggerKill(EmergencyStopSource.ACTIVITY_BUTTON) }
        var calls = 0
        val killedGenerator = SpeechSummaryGenerator(
            client = SpeechSummaryClient { _, _ ->
                calls += 1
                "不应调用"
            },
            isEmergencyKilled = killedBus::isKilled,
        )
        assertNull(killedGenerator.summarize("already-killed", longBody, locale))
        assertEquals(0, calls)
    }

    @Test
    fun cloudFactoryWithoutApiKeyFallsBackSilentlyWithoutThrowing() {
        val generator = SpeechSummaryGenerator.cloud(
            config = { EncryptedConfigStore.CloudSettings(apiKey = null) },
            modelPool = null,
        )
        assertNull(generator.summarize("no-key", longBody, locale))
    }
}