package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.JdbcSqliteStore

class SessionVisualContextCacheTest {

    @Test
    fun `reuses recent session image for visual follow-ups up to 3 turns within 10 minutes`() {
        val cache = SessionVisualContextCache()
        val menuImage = ChatAttachment.Image("menu.jpg", byteArrayOf(1, 2, 3), byteArrayOf())

        assertSame(menuImage, cache.resolveForTurn("s1", menuImage, "你觉得我点那个更好", nowMs = 1_000L))
        assertSame(menuImage, cache.resolveForTurn("s1", null, "那下边有行小字", nowMs = 60_000L))
        assertSame(menuImage, cache.resolveForTurn("s1", null, "菜单上边", nowMs = 90_000L))
        assertSame(menuImage, cache.resolveForTurn("s1", null, "我不知道这个地址在哪里", nowMs = 120_000L))
        // 4th follow-up exceeds maxFollowUpTurns=3.
        assertNull(cache.resolveForTurn("s1", null, "这个价格多少", nowMs = 150_000L))

        // Different session does not leak image.
        cache.record("s2", menuImage, nowMs = 1_000L)
        assertNull(cache.resolveForTurn("s3", null, "那下边有行小字", nowMs = 2_000L))

        // Expired after 10 minutes.
        assertNull(cache.resolveForTurn("s2", null, "那下边有行小字", nowMs = 1_000L + SessionVisualContextCache.DEFAULT_TTL_MS + 1L))

        // Non-visual turn consumes slot without attaching.
        cache.record("s4", menuImage, nowMs = 1_000L)
        assertNull(cache.resolveForTurn("s4", null, "嗯嗯好的谢谢", nowMs = 2_000L))
        assertNotNull(cache.resolveForTurn("s4", null, "菜单地址在哪", nowMs = 3_000L))
        cache.clear("s4")
        assertNull(cache.resolveForTurn("s4", null, "菜单地址在哪", nowMs = 4_000L))
    }

    @Test
    fun `peekLatest does not consume follow-up turns and generation cues match`() {
        val cache = SessionVisualContextCache()
        val photo = ChatAttachment.Image("cat.jpg", byteArrayOf(5, 6), byteArrayOf())
        cache.record("s-gen", photo, nowMs = 1_000L)
        assertSame(photo, cache.peekLatest("s-gen", nowMs = 2_000L))
        assertSame(photo, cache.peekLatest("s-gen", nowMs = 3_000L))
        assertTrue(SessionVisualContextCache.isVisualFollowUp("把这张照片改成宫崎骏风格"))
        assertTrue(SessionVisualContextCache.isVisualFollowUp("帮我做成海报"))
        assertSame(photo, cache.resolveForTurn("s-gen", null, "把这张照片改成宫崎骏风格", nowMs = 4_000L))
        assertNull(cache.peekLatest("s-gen", nowMs = 1_000L + SessionVisualContextCache.DEFAULT_TTL_MS + 1L))
    }

    @Test
    fun `conversationHistoryForChat drops superseded TASK_CARD turns after new topic dialogue`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = ChatHistoryStore(sqlite)
            val sid = store.createSession("拉面与美团").sessionId
            store.appendMessage(sid, ChatRole.USER, ChatMessageKind.TEXT, "帮我在美团外卖点美式咖啡", createdAtMs = 1L)
            store.appendMessage(sid, ChatRole.ASSISTANT, ChatMessageKind.TASK_CARD, "急停已触发，设备任务已停止。", createdAtMs = 2L)
            store.appendMessage(sid, ChatRole.USER, ChatMessageKind.TEXT, "你觉得我点那个拉面更好", createdAtMs = 3L)
            store.appendMessage(sid, ChatRole.ASSISTANT, ChatMessageKind.TEXT, "我会点北海道味噌拉面", createdAtMs = 4L)
            store.appendMessage(sid, ChatRole.USER, ChatMessageKind.TEXT, "那下边有行小字", createdAtMs = 5L)
            store.appendMessage(sid, ChatRole.ASSISTANT, ChatMessageKind.TEXT, "看到了推销话术", createdAtMs = 6L)

            val filtered = store.conversationHistoryForChat(sid, 12, currentUserText = "我不知道这个地址在哪里")
            assertEquals(4, filtered.trailingNonTaskTextTurnsAfterTask)
            assertTrue(filtered.turns.none { "美团" in it.content || "急停" in it.content })
            assertTrue(filtered.turns.any { "北海道味噌拉面" in it.content })

            // Explicit mention of past task preserves full history.
            val explicit = store.conversationHistoryForChat(sid, 12, currentUserText = "刚才美团任务怎么急停了")
            assertTrue(explicit.turns.any { "急停" in it.content })
        }
    }
}
