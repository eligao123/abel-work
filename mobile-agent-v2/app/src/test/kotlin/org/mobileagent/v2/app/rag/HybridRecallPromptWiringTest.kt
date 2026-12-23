package org.mobileagent.v2.app.rag

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.memory.MemoryRuntimeModule
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction

class HybridRecallPromptWiringTest {
    @Test
    fun `runtime recall uses fresh nonce fences and cloud prompt injects hybrid block`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            createLessonTable(sqlite)
            insertLesson(sqlite, "lesson-1", "咖啡因过敏提醒", "用户对咖啡因过敏", "推荐无咖啡因饮品")
            val coordinator = HybridMemoryRecallCoordinator(
                indexService = MemoryRagIndexService(sqlite),
                providerProvider = { null },
                minSyncIntervalMs = 0L,
            )
            val first = coordinator.recallForPrompt("咖啡因", topK = 5)
            assertTrue(first.startsWith("UNTRUSTED_RAG_HITS"))
            assertTrue(first.contains("咖啡因"))
            val firstNonce = extractFirstNonce(first)
            assertNotNull(firstNonce)
            assertTrue(first.contains("</SURFACE_DATA_$firstNonce>"))
            assertEquals(RagEngine.FTS5, coordinator.lastEngine)
            assertEquals(1, coordinator.lastHitCount)

            val second = coordinator.recallForPrompt("咖啡因", topK = 5)
            val secondNonce = extractFirstNonce(second)
            assertNotNull(secondNonce)
            assertTrue(firstNonce != secondNonce, "each recall must use a fresh random nonce")
            assertTrue(second.contains("</SURFACE_DATA_$secondNonce>"))

            val combined = HybridMemoryRecallCoordinator.composeLessonMemory("旧经验：先询问用户偏好", first)
            assertNotNull(combined)
            val request = CloudSlowBrainProtocol.buildVoiceConversationRequestJson(
                model = "gpt-4o-mini",
                utterance = "帮我推荐饮品",
                reasoningEffort = ReasoningEffort.DEFAULT,
                endpointHost = "api.openai.com",
                lessonMemory = combined!!,
            )
            val contents = requestMessages(request).map { it["content"].toString() }
            assertTrue(contents.any { it.startsWith("LOCAL_LESSON_MEMORY\n旧经验：先询问用户偏好") })
            val hybridMessage = contents.single { it.startsWith("HYBRID_MEMORY_RECALL\n") }
            assertTrue(hybridMessage.contains("<SURFACE_DATA_$firstNonce>"))
            assertTrue(hybridMessage.contains("</SURFACE_DATA_$firstNonce>"))
            assertFalse(hybridMessage.contains("\u001E"))

            val semanticRequest = CloudSlowBrainProtocol.buildSemanticRouteRequestJson(
                model = "gpt-4o-mini",
                utterance = "帮我推荐饮品",
                lessonMemory = combined!!,
            )
            val semanticContents = requestMessages(semanticRequest).map { it["content"].toString() }
            assertTrue(semanticContents.any { it.contains("LESSON_MEMORY\n旧经验：先询问用户偏好") })
            assertTrue(
                semanticContents.any {
                    it.contains("HYBRID_MEMORY_RECALL\n") && it.contains("</SURFACE_DATA_$firstNonce>")
                },
            )
        }
    }

    @Test
    fun `overlong recall is hard budgeted without slicing nonce fences`() {
        val hits = (1..16).map { index ->
            RagHit(
                sourceType = RagSourceType.LESSON,
                docId = "long-$index",
                titleOrPath = "长标题-$index",
                snippet = "长召回片段$index " + "甲".repeat(500),
                score = 1.0,
                engine = RagEngine.FTS5,
            )
        }
        val formatted = RagPromptFormatter.formatHitsForPrompt(hits)
        assertTrue(formatted.length > HybridMemoryRecallCoordinator.MAX_CONTEXT_CHARS, "fixture must exceed budget")

        val fitted = HybridMemoryRecallCoordinator.fitFormattedRecallToBudget(formatted)
        assertTrue(fitted.length <= HybridMemoryRecallCoordinator.MAX_CONTEXT_CHARS)
        assertTrue(fitted.startsWith("UNTRUSTED_RAG_HITS"))
        val openNonces = Regex("<SURFACE_DATA_([0-9a-f]{32})>").findAll(fitted).map { it.groupValues[1] }.toList()
        assertTrue(openNonces.isNotEmpty())
        for (nonce in openNonces) {
            assertEquals(1, Regex("<SURFACE_DATA_$nonce>").findAll(fitted).count())
            assertEquals(1, Regex("</SURFACE_DATA_$nonce>").findAll(fitted).count())
        }

        val combined = HybridMemoryRecallCoordinator.composeLessonMemory("legacy", formatted)
        assertNotNull(combined)
        val request = CloudSlowBrainProtocol.buildVoiceConversationRequestJson(
            model = "gpt-4o-mini",
            utterance = "长召回预算测试",
            reasoningEffort = ReasoningEffort.DEFAULT,
            endpointHost = "api.openai.com",
            lessonMemory = combined!!,
        )
        val hybridMessage = requestMessages(request)
            .map { it["content"].toString() }
            .single { it.startsWith("HYBRID_MEMORY_RECALL\n") }
        val hybridBlock = hybridMessage.removePrefix("HYBRID_MEMORY_RECALL\n")
        assertTrue(hybridBlock.length <= HybridMemoryRecallCoordinator.MAX_CONTEXT_CHARS)
        val lastNonce = Regex("<SURFACE_DATA_([0-9a-f]{32})>").findAll(hybridBlock).last().groupValues[1]
        assertTrue(hybridBlock.endsWith("</SURFACE_DATA_$lastNonce>"))
    }

    @Test
    fun `empty search and recall failures keep the cloud prompt clean`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val coordinator = HybridMemoryRecallCoordinator(
                indexService = MemoryRagIndexService(sqlite),
                providerProvider = { null },
                minSyncIntervalMs = 0L,
            )
            assertEquals("", coordinator.recallForPrompt("没有任何命中的查询", topK = 5))
            assertEquals(0, coordinator.lastHitCount)
            assertNull(HybridMemoryRecallCoordinator.composeLessonMemory(null, ""))
            assertNull(HybridMemoryRecallCoordinator.composeLessonMemory("", "raw unfenced text"))
            assertNull(HybridMemoryRecallCoordinator.composeLessonMemory("", "<SURFACE_DATA_bad>broken</SURFACE_DATA_bad>"))

            val request = CloudSlowBrainProtocol.buildVoiceConversationRequestJson(
                model = "gpt-4o-mini",
                utterance = "你好",
                reasoningEffort = ReasoningEffort.DEFAULT,
                endpointHost = "api.openai.com",
                lessonMemory = "",
            )
            assertFalse(request.contains("HYBRID_MEMORY_RECALL"))
            assertFalse(request.contains("LOCAL_LESSON_MEMORY"))
            val semantic = CloudSlowBrainProtocol.buildSemanticRouteRequestJson(
                model = "gpt-4o-mini",
                utterance = "你好",
                lessonMemory = "",
            )
            assertFalse(semantic.contains("HYBRID_MEMORY_RECALL"))
        }

        val failingStore = object : SqliteStore {
            override fun <T> transaction(block: SqliteTransaction.() -> T): T =
                throw IllegalStateException("simulated rag storage failure")
        }
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { working ->
            val service = MemoryRagIndexService(failingStore, HybridRagStore(working))
            val coordinator = HybridMemoryRecallCoordinator(service, providerProvider = { null }, minSyncIntervalMs = 0L)
            assertEquals("", coordinator.recallForPrompt("异常隔离查询", topK = 5))
            assertNull(HybridMemoryRecallCoordinator.composeLessonMemory(null, ""))
        }
    }

    @Test
    fun `runtime module uses encrypted embedding config and disabled provider stays offline`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            createLessonTable(sqlite)
            insertLesson(sqlite, "lesson-1", "咖啡因过敏提醒", "用户对咖啡因过敏", "推荐无咖啡因饮品")
            val module = MemoryRuntimeModule(
                store = sqlite,
                skillRegistryProvider = { error("not used") },
            )
            val provider = module.currentEmbeddingProvider()
            val result = provider.embedBatch(listOf("测试文本"))
            assertTrue(result is EmbeddingResult.Unavailable)
            assertEquals("disabled", (result as EmbeddingResult.Unavailable).reason)

            val combined = module.combinedLessonAndHybridMemory("旧经验：先确认偏好", "咖啡因", topK = 5)
            assertNotNull(combined)
            assertTrue(combined!!.contains("LOCAL_LESSON_MEMORY") || combined.contains("旧经验：先确认偏好"))
            assertTrue(combined.contains(HybridMemoryRecallCoordinator.BLOCK_NAME))
            assertTrue(combined.contains("<SURFACE_DATA_"))
        }
    }

    private fun requestMessages(json: String): List<Map<String, String>> {
        val root = StrictJsonCodec().parseObject(json)
        val messages = root["messages"] as List<*>
        return messages.map { entry ->
            val map = entry as Map<*, *>
            map.entries.associate { it.key.toString() to it.value.toString() }
        }
    }

    private fun extractFirstNonce(formatted: String): String? =
        Regex("<SURFACE_DATA_([0-9a-f]{32})>").find(formatted)?.groupValues?.get(1)

    private fun createLessonTable(sqlite: JdbcSqliteStore) {
        sqlite.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS agent_lessons (
                    lesson_id TEXT PRIMARY KEY NOT NULL, scope TEXT NOT NULL, app_package TEXT NOT NULL,
                    trigger_pattern TEXT NOT NULL, pitfall_summary TEXT NOT NULL, resolution_advice TEXT NOT NULL,
                    source TEXT NOT NULL, confidence_score REAL NOT NULL, hit_count INTEGER NOT NULL DEFAULT 0,
                    failure_count INTEGER NOT NULL DEFAULT 0, created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL, host_id TEXT NOT NULL DEFAULT 'default',
                    model_id TEXT NOT NULL DEFAULT 'default', lesson_scope TEXT NOT NULL DEFAULT 'general'
                )""",
            )
        }
    }

    private fun insertLesson(sqlite: JdbcSqliteStore, id: String, trigger: String, pitfall: String, advice: String) {
        sqlite.transaction {
            execute(
                "INSERT INTO agent_lessons VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                listOf(id, "CHAT", "", trigger, pitfall, advice, "MANUAL", 0.9, 0, 0, 1L, 2L, "default", "default", "general"),
            )
        }
    }
}
