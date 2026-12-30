package org.mobileagent.v2.app.rag

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.kernel.JdbcSqliteStore

class PrimaryChatAutoRecallTest {

    @Test
    fun `blank and trimmed short queries skip recall without calling backend`() {
        var calls = 0
        val helper = PrimaryChatRagRecallHelper { _, _ ->
            calls += 1
            sampleFormatted("alpha", "alpha memory")
        }
        assertEquals("", helper.recallForChat(""))
        assertEquals("", helper.recallForChat("   "))
        assertEquals("", helper.recallForChat(" a "))
        assertEquals(0, calls)
        // Security upgrade (H6.3): even legacy lesson text must receive a fresh nonce fence.
        val fencedLegacy = helper.recallForChat("x", "legacy lesson")
        assertTrue(fencedLegacy.contains("UNTRUSTED_MEMORY_RECALL_"))
        assertTrue(fencedLegacy.contains("legacy lesson"))
        assertEquals(0, calls)
    }

    @Test
    fun `miss malformed output and exception return empty without empty hybrid block`() {
        val miss = PrimaryChatRagRecallHelper { _, _ -> "" }
        assertEquals("", miss.recallForChat("正常对话查询"))
        assertFalse(miss.recallForChat("正常对话查询").contains("HYBRID_MEMORY_RECALL"))

        val malformed = PrimaryChatRagRecallHelper { _, _ -> "raw unfenced text <SURFACE_DATA_bad>broken" }
        assertEquals("", malformed.recallForChat("正常对话查询"))

        var calls = 0
        val failing = PrimaryChatRagRecallHelper { _, _ ->
            calls += 1
            throw IllegalStateException("simulated recall failure")
        }
        assertEquals("", failing.recallForChat("会抛异常的记忆查询"))
        assertEquals(1, calls)
    }

    @Test
    fun `normal chat recalls fresh nonce fenced hybrid block and respects hard budget`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val ragStore = HybridRagStore(sqlite)
            ragStore.upsertChunks(
                listOf(
                    RagChunk(
                        chunkKey = "chat-recall-1",
                        sourceType = RagSourceType.LESSON,
                        sourceId = "lesson-chat",
                        title = "咖啡因过敏提醒",
                        text = "用户对咖啡因过敏，推荐无咖啡因饮品",
                        updatedAt = 10L,
                    ),
                ),
            )
            val coordinator = HybridMemoryRecallCoordinator(
                indexService = MemoryRagIndexService(sqlite, ragStore),
                providerProvider = { null },
                clock = { 1_000L },
                minSyncIntervalMs = 60_000L,
            )
            val helper = PrimaryChatRagRecallHelper { query, topK -> coordinator.recallForPrompt(query, topK = topK) }
            val first = helper.recallForChat("帮我推荐饮品 咖啡因")
            assertTrue(first.contains(HybridMemoryRecallCoordinator.BLOCK_NAME))
            assertTrue(first.contains(HybridMemoryRecallCoordinator.COMBINED_MARKER))
            assertTrue(first.contains("咖啡因过敏提醒"))
            val firstNonce = regexNonce(first)
            assertTrue(first.contains("</SURFACE_DATA_$firstNonce>"))
            assertTrue(first.length <= PrimaryChatRagRecallHelper.MAX_RECALL_CHARS)

            val second = helper.recallForChat("帮我推荐饮品 咖啡因")
            val secondNonce = regexNonce(second)
            assertTrue(firstNonce != secondNonce, "each auto recall must use a fresh random nonce")
            assertTrue(second.contains("</SURFACE_DATA_$secondNonce>"))
            assertTrue(second.length <= PrimaryChatRagRecallHelper.MAX_RECALL_CHARS)

            val combined = helper.recallForChat("帮我推荐饮品 咖啡因", "旧经验：先询问偏好")
            // Security upgrade (H6.3): lessons are now nonce-fenced instead of injected raw.
            assertTrue(combined.startsWith("<<<UNTRUSTED_MEMORY_RECALL_"))
            assertTrue(combined.contains("旧经验：先询问偏好"))
            assertTrue(combined.contains(HybridMemoryRecallCoordinator.BLOCK_NAME))
            assertTrue(combined.length <= PrimaryChatRagRecallHelper.MAX_RECALL_CHARS)
        }

        val longHits = (1..16).map { index ->
            RagHit(
                sourceType = RagSourceType.LESSON,
                docId = "budget-$index",
                titleOrPath = "长标题-$index",
                snippet = "长片段-$index " + "乙".repeat(500),
                score = 1.0,
                engine = RagEngine.FTS5,
            )
        }
        val longFormatted = RagPromptFormatter.formatHitsForPrompt(longHits)
        assertTrue(longFormatted.length > PrimaryChatRagRecallHelper.MAX_RECALL_CHARS)
        val budgetHelper = PrimaryChatRagRecallHelper { _, _ -> longFormatted }
        val bounded = budgetHelper.recallForChat("需要长记忆的查询")
        assertTrue(bounded.length <= PrimaryChatRagRecallHelper.MAX_RECALL_CHARS)
        assertTrue(bounded.contains(HybridMemoryRecallCoordinator.BLOCK_NAME))
        val nonces = Regex("<SURFACE_DATA_([0-9a-f]{32})>").findAll(bounded).map { it.groupValues[1] }.toList()
        assertTrue(nonces.isNotEmpty())
        for (nonce in nonces) {
            assertEquals(1, Regex("<SURFACE_DATA_$nonce>").findAll(bounded).count())
            assertEquals(1, Regex("</SURFACE_DATA_$nonce>").findAll(bounded).count())
        }
    }

    @Test
    fun `auto recall never writes injected block into chat_messages`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val history = ChatHistoryStore(sqlite, nowMs = { 1_000L })
            val session = history.createSession("日常对话")
            val ragStore = HybridRagStore(sqlite)
            ragStore.upsertChunks(
                listOf(
                    RagChunk(
                        chunkKey = "persist-1",
                        sourceType = RagSourceType.LESSON,
                        sourceId = "lesson-persist",
                        title = "薄荷偏好",
                        text = "用户喜欢薄荷口味",
                        updatedAt = 1L,
                    ),
                ),
            )
            val coordinator = HybridMemoryRecallCoordinator(
                indexService = MemoryRagIndexService(sqlite, ragStore),
                providerProvider = { null },
                minSyncIntervalMs = 60_000L,
            )
            val helper = PrimaryChatRagRecallHelper { query, topK -> coordinator.recallForPrompt(query, topK = topK) }
            val userQuery = "推荐薄荷口味饮品"
            val injected = helper.recallForChat(userQuery)
            assertTrue(injected.contains("SURFACE_DATA_"))
            assertTrue(history.loadMessages(session.sessionId).isEmpty(), "auto recall must not insert a chat message")

            history.appendMessage(session.sessionId, ChatRole.USER, ChatMessageKind.TEXT, userQuery)
            history.appendMessage(session.sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT, "可以试试薄荷茶。")
            val stored = history.loadMessages(session.sessionId)
            assertEquals(2, stored.size)
            assertEquals(userQuery, stored.first().content)
            val allContent = stored.joinToString("\n") { it.content + it.cardJson.orEmpty() }
            assertFalse(allContent.contains(HybridMemoryRecallCoordinator.BLOCK_NAME))
            assertFalse(allContent.contains("SURFACE_DATA_"))
            assertFalse(allContent.contains("薄荷偏好"))
        }
    }

    private fun sampleFormatted(token: String, title: String): String =
        RagPromptFormatter.formatHitsForPrompt(
            listOf(
                RagHit(
                    sourceType = RagSourceType.LESSON,
                    docId = "doc-$token",
                    titleOrPath = title,
                    snippet = "snippet $token",
                    score = 0.9,
                    engine = RagEngine.FTS5,
                ),
            ),
        )

    @Test
    fun `plain lessons receive a fresh random nonce fence while valid surface fences are not double wrapped`() {
        val helper = PrimaryChatRagRecallHelper { _, _ -> "" }
        val first = helper.recallForChat("x", "旧经验：先询问偏好")
        val second = helper.recallForChat("x", "旧经验：先询问偏好")
        val firstNonce = Regex("<<<UNTRUSTED_MEMORY_RECALL_([A-Za-z0-9_-]+)>>>").find(first)?.groupValues?.get(1)
        val secondNonce = Regex("<<<UNTRUSTED_MEMORY_RECALL_([A-Za-z0-9_-]+)>>>").find(second)?.groupValues?.get(1)
        assertTrue(firstNonce != null && secondNonce != null)
        assertTrue(firstNonce != secondNonce, "each lessons injection must use a fresh random nonce")
        assertTrue(first.contains("旧经验：先询问偏好"))
        assertTrue(second.contains("旧经验：先询问偏好"))

        val validNonce = "0123456789abcdef0123456789abcdef"
        val alreadyFenced = "<SURFACE_DATA_$validNonce>已有合法围栏数据</SURFACE_DATA_$validNonce>"
        val preserved = helper.recallForChat("x", alreadyFenced)
        assertEquals(alreadyFenced, preserved)
        assertFalse(preserved.contains("UNTRUSTED_MEMORY_RECALL_"))
        assertEquals(1, Regex("<SURFACE_DATA_$validNonce>").findAll(preserved).count())
    }

    @Test
    fun `deictic follow-up skips cross-session recall and non-task queries strip TASK_CARD hits`() {
        var calls = 0
        val helper = PrimaryChatRagRecallHelper { _, _ ->
            calls++
            RagPromptFormatter.formatHitsForPrompt(
                listOf(
                    RagHit(
                        sourceType = RagSourceType.CHAT,
                        docId = "c1",
                        titleOrPath = "美团回执",
                        snippet = "[ASSISTANT/TASK_CARD] 当前页面没有显示配送地址",
                        score = 0.9,
                        engine = RagEngine.FTS5,
                    ),
                    RagHit(
                        sourceType = RagSourceType.CHAT,
                        docId = "c2",
                        titleOrPath = "普通笔记",
                        snippet = "[USER/TEXT] 记得保存拉面店地址",
                        score = 0.8,
                        engine = RagEngine.FTS5,
                    ),
                ),
            )
        }
        assertEquals("", helper.recallForChat("我不知道这个地址在哪里", hasRecentConversation = true))
        assertEquals(0, calls)

        assertEquals("", helper.recallForChat("那下边有行小字", hasRecentConversation = true))
        assertEquals(0, calls)

        // Explicit query still calls recall, but strips [ASSISTANT/TASK_CARD] noise when not asking about tasks.
        val explicit = helper.recallForChat("拉面店地址笔记在哪里", hasRecentConversation = true)
        assertEquals(1, calls)
        assertFalse("[ASSISTANT/TASK_CARD]" in explicit)
        assertTrue("记得保存拉面店地址" in explicit)

        // Explicit task query keeps TASK_CARD hits.
        val taskQuery = helper.recallForChat("上次美团外卖订单配送地址是什么", hasRecentConversation = true)
        assertEquals(2, calls)
        assertTrue("[ASSISTANT/TASK_CARD]" in taskQuery)
    }

    private fun regexNonce(text: String): String =
        Regex("<SURFACE_DATA_([0-9a-f]{32})>").find(text)?.groupValues?.get(1)
            ?: error("missing nonce fence")
}
