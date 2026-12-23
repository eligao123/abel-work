package org.mobileagent.v2.app.rag

import java.util.Collections
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.SqliteStore

class MemoryRagIndexServiceTest {
    @Test
    fun `sync mirrors all memory tables idempotently and updates or removes stale sources`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            createProductionSchema(sqlite)
            insertAllSourceSamples(sqlite)
            val ragStore = HybridRagStore(sqlite)
            assertTrue(ragStore.fts5Available)
            val service = MemoryRagIndexService(sqlite, ragStore)

            val first = service.syncIndex(provider = null)
            assertTrue(first.upsertStats.total >= 11, "all source types should produce chunks")
            assertTrue(first.upsertStats.written > 0)
            assertEquals(
                RagSourceType.entries.toSet(),
                first.sourceChunkCounts.filterValues { it > 0 }.keys,
            )
            assertEquals(null, first.degradedReason)

            val lessonHits = service.search("咖啡因", provider = null, topK = 5)
            assertEquals(RagEngine.FTS5, lessonHits.engine)
            assertEquals("no_provider", lessonHits.degradedReason)
            assertTrue(lessonHits.hits.any { it.sourceType == RagSourceType.LESSON && it.docId == "lesson-1" })
            assertTrue(service.search("乌龙茶", provider = null).hits.any { it.sourceType == RagSourceType.CHAT })
            assertTrue(service.search("难波", provider = null).hits.any { it.sourceType == RagSourceType.KB })
            assertTrue(service.search("关西机场", provider = null).hits.any { it.sourceType == RagSourceType.KB })
            assertTrue(service.search("冰美式", provider = null).hits.any { it.sourceType == RagSourceType.VARIANT_NOTE })
            assertTrue(service.search("大阪三日游", provider = null).hits.any { it.sourceType == RagSourceType.WORKSTREAM })
            assertTrue(service.search("简洁回答", provider = null).hits.any { it.sourceType == RagSourceType.SOUL })

            val second = service.syncIndex(provider = null)
            assertEquals(first.upsertStats.total, second.upsertStats.total)
            assertEquals(0, second.upsertStats.written)
            assertEquals(second.upsertStats.total, second.upsertStats.skippedUnchanged)
            assertEquals(0, second.removedStaleSources)

            sqlite.exec(
                "UPDATE agent_lessons SET resolution_advice = ? WHERE lesson_id = ?",
                listOf("改用燕麦拿铁替代方案", "lesson-1"),
            )
            sqlite.exec("DELETE FROM workstream_states WHERE workstream_id = ?", listOf("ws-1"))
            val third = service.syncIndex(provider = null)
            assertTrue(third.upsertStats.written >= 1)
            assertEquals(1, third.removedStaleSources)
            assertTrue(service.search("燕麦拿铁", provider = null).hits.any { it.sourceType == RagSourceType.LESSON })
            assertTrue(service.search("乌龙特调", provider = null).hits.none { it.sourceType == RagSourceType.LESSON })
            assertTrue(service.search("大阪三日游", provider = null).hits.none { it.sourceType == RagSourceType.WORKSTREAM })
        }
    }

    @Test
    fun `missing source tables are skipped without crashing`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val service = MemoryRagIndexService(sqlite)
            val emptySummary = service.syncIndex(provider = null)
            assertEquals(RagUpsertStats(0, 0, 0, 0), emptySummary.upsertStats)
            assertEquals(null, emptySummary.degradedReason)
            assertTrue(emptySummary.sourceChunkCounts.isEmpty())
            assertTrue(service.search("没有数据", provider = null).hits.isEmpty())

            sqlite.exec(
                """CREATE TABLE agent_lessons (
                    lesson_id TEXT PRIMARY KEY NOT NULL, scope TEXT NOT NULL, app_package TEXT NOT NULL,
                    trigger_pattern TEXT NOT NULL, pitfall_summary TEXT NOT NULL, resolution_advice TEXT NOT NULL,
                    source TEXT NOT NULL, confidence_score REAL NOT NULL, hit_count INTEGER NOT NULL DEFAULT 0,
                    failure_count INTEGER NOT NULL DEFAULT 0, created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL, host_id TEXT NOT NULL DEFAULT 'default',
                    model_id TEXT NOT NULL DEFAULT 'default', lesson_scope TEXT NOT NULL DEFAULT 'general'
                )""",
            )
            sqlite.exec(
                "INSERT INTO agent_lessons VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                listOf(
                    "only-lesson", "CHAT", "", "只有一张表", "缺少其他源表", "仍然可以同步", "MANUAL",
                    0.8, 0, 0, 1L, 2L, "default", "default", "general",
                ),
            )
            val partial = service.syncIndex(provider = null)
            assertEquals(1, partial.upsertStats.total)
            assertEquals(setOf(RagSourceType.LESSON), partial.sourceChunkCounts.filterValues { it > 0 }.keys)
            assertEquals(null, partial.degradedReason)
            assertTrue(service.search("只有一张表", provider = null).hits.any { it.docId == "only-lesson" })
        }
    }

    @Test
    fun `long records are split into stable bounded overlapping chunks`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            createProductionSchema(sqlite)
            val longText = buildString {
                repeat(180) { append("咖啡因过敏需要选择无咖啡因饮品，") }
            }
            sqlite.exec(
                "INSERT INTO agent_lessons VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                listOf(
                    "long-1", "CHAT", "", "长文档", longText, longText, "MANUAL",
                    0.9, 0, 0, 1L, 2L, "default", "default", "general",
                ),
            )
            val service = MemoryRagIndexService(sqlite, chunkWindowChars = 700, chunkOverlapChars = 80)
            val summary = service.syncIndex(provider = null)
            val chunks = sqlite.queryRows(
                "SELECT chunk_key, redacted_text FROM rag_chunks WHERE source_type = ? AND source_id = ? ORDER BY chunk_index ASC",
                listOf(RagSourceType.LESSON.name, "long-1"),
            )
            assertTrue(chunks.size >= 3)
            assertTrue(summary.upsertStats.total >= 3)
            assertEquals("LESSON:long-1:0", chunks.first()["chunk_key"])
            for ((index, row) in chunks.withIndex()) {
                val text = row["redacted_text"].toString()
                if (index < chunks.lastIndex) {
                    assertTrue(text.length in 600..800, "chunk length=${text.length}")
                } else {
                    assertTrue(text.length in 1..800, "tail chunk length=${text.length}")
                }
                assertTrue(text.startsWith("trigger=长文档") || text.contains("咖啡因"))
            }
            val second = service.syncIndex(provider = null)
            assertEquals(0, second.upsertStats.written)
            assertEquals(second.upsertStats.total, second.upsertStats.skippedUnchanged)
        }
    }

    @Test
    fun `localOnly entries stay local while offline provider enables hybrid fusion`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            createProductionSchema(sqlite)
            sqlite.exec(
                "INSERT INTO agent_lessons VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                listOf(
                    "lesson-1", "CHAT", "", "运行日志定位崩溃", "adb logcat 抓取崩溃栈", "先看 FATAL EXCEPTION",
                    "MANUAL", 0.9, 0, 0, 1L, 2L, "default", "default", "general",
                ),
            )
            sqlite.exec(
                "INSERT INTO soul_versions(updated_at_ms, entries_json) VALUES (?, ?)",
                listOf(10L, "用户隐私偏好：不要上传到云端"),
            )
            sqlite.exec(
                "INSERT INTO chat_messages VALUES (?,?,?,?,?,?,?)",
                listOf("msg-private", "session-1", "user", "TEXT", "私人聊天：家庭住址不要外传", null, 20L),
            )
            val cloud = RecordingEmbeddingProvider(modelId = "cloud-model", isOffline = false)
            val service = MemoryRagIndexService(sqlite)
            val cloudSync = service.syncIndex(cloud, maxEmbeddingItems = 32)
            assertEquals(1, cloudSync.embeddingStats?.embedded)
            assertTrue((cloudSync.embeddingStats?.skippedLocalOnly ?: 0) >= 2)
            assertFalse(cloud.inputs.any { it.contains("隐私偏好") || it.contains("家庭住址") })
            assertFalse(cloud.inputs.any { it.contains("不要上传") || it.contains("私人聊天") })

            val localOnlyFlags = sqlite.queryRows("SELECT source_type, local_only FROM rag_chunks").associate {
                it["source_type"].toString() to (it["local_only"].toString().toIntOrNull() ?: -1)
            }
            assertEquals(1, localOnlyFlags["SOUL"])
            assertEquals(1, localOnlyFlags["CHAT"])
            assertEquals(0, localOnlyFlags["LESSON"])
            val noProvider = service.search("崩溃", provider = null, topK = 5)
            assertTrue(noProvider.hits.isNotEmpty())
            assertEquals("no_provider", noProvider.degradedReason)

            val local = RecordingEmbeddingProvider(modelId = "local-model", isOffline = true)
            val localSync = service.syncIndex(local, maxEmbeddingItems = 32)
            assertTrue((localSync.embeddingStats?.embedded ?: 0) >= 2)
            assertTrue(local.inputs.any { it.contains("隐私偏好") || it.contains("不要上传") })
            val hybrid = service.search("崩溃日志", provider = local, topK = 5)
            assertEquals(RagEngine.HYBRID, hybrid.engine)
            assertEquals(null, hybrid.degradedReason)
            assertTrue(hybrid.hits.any { it.sourceType == RagSourceType.LESSON })
        }
    }

    private class RecordingEmbeddingProvider(
        override val modelId: String,
        override val isOffline: Boolean,
        override val dim: Int = 3,
        override val maxChars: Int = 2_000,
        override val providerId: String = if (isOffline) "offline_mock" else "cloud_mock",
    ) : EmbeddingProvider {
        val inputs: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun embedBatch(texts: List<String>): EmbeddingResult {
            inputs.addAll(texts)
            val vector = if (isOffline) floatArrayOf(1f, 0.1f, 0.2f) else floatArrayOf(0.2f, 1f, 0.1f)
            return EmbeddingResult.Success(texts.map { vector.copyOf() }, dim)
        }
    }

    private fun insertAllSourceSamples(sqlite: JdbcSqliteStore) {
        sqlite.exec(
            "INSERT INTO agent_lessons VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            listOf(
                "lesson-1", "CHAT", "", "咖啡因过敏提醒", "用户对咖啡因过敏", "推荐低因乌龙特调",
                "MANUAL", 0.9, 0, 0, 1L, 2L, "default", "default", "general",
            ),
        )
        sqlite.exec(
            "INSERT INTO workstream_states VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            listOf("ws-1", "大阪旅行计划", "ACTIVE", 1, "安排大阪三日游", "已订机票", "订酒店", "预算以内", "ns_trip", 1L, 2L),
        )
        sqlite.exec("INSERT INTO soul_versions(updated_at_ms, entries_json) VALUES (?, ?)", listOf(1L, "用户偏好简洁回答"))
        sqlite.exec("INSERT INTO soul_conversation_style VALUES (1, ?, ?)", listOf("CONCISE", "先给结论"))
        sqlite.exec("INSERT INTO soul_persona_bindings VALUES (?, ?)", listOf("CONCISE", "{\"style\":\"CONCISE\"}"))
        sqlite.exec("INSERT INTO soul_family_dictionary VALUES (?, ?)", listOf("称呼", "妈妈"))
        sqlite.exec(
            "INSERT INTO chat_sessions VALUES (?,?,?,?,?,?,?,?,?)",
            listOf("session-1", "饮品聊天", "TEXT", 1L, 2L, 0, "GENERAL_CHAT", "聊饮品", 0),
        )
        sqlite.exec(
            "INSERT INTO chat_messages VALUES (?,?,?,?,?,?,?)",
            listOf("msg-1", "session-1", "user", "TEXT", "我更喜欢喝乌龙茶", null, 3L),
        )
        sqlite.exec(
            "INSERT INTO voice_call_records VALUES (?,?,?,?,?,?,?,?)",
            listOf("call-1", "session-1", "engine", 1L, 2L, "completed", "语音提到桂花乌龙", null),
        )
        sqlite.exec(
            "INSERT INTO variant_language_notes VALUES (?,?,?,?,?,?,?,?,?)",
            listOf("note-1", "ns_general", "PREFERENCE", "冰美式", "用户偏好冰美式", "来杯冰美式", 0, 1L, 2L),
        )
        sqlite.exec(
            "INSERT INTO kb_documents VALUES (?,?,?,?,?,?)",
            listOf("doc-1", "关西交通指南", "RESEARCH", "txt", 2, 10L),
        )
        sqlite.exec(
            "INSERT INTO kb_chunks VALUES (?,?,?,?,?)",
            listOf("chunk-1", "doc-1", 0, "机场交通", "关西机场到难波可乘坐南海电铁"),
        )
        sqlite.exec(
            "INSERT INTO kb_chunks VALUES (?,?,?,?,?)",
            listOf("chunk-2", "doc-1", 1, "市内交通", "大阪市内可购买地铁一日券"),
        )
    }

    private fun createProductionSchema(store: SqliteStore) {
        store.transaction {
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
            execute(
                """CREATE TABLE IF NOT EXISTS workstream_states (
                    workstream_id TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL, status TEXT NOT NULL,
                    pinned INTEGER NOT NULL DEFAULT 0, goal_summary TEXT NOT NULL, current_checkpoint TEXT NOT NULL,
                    next_action TEXT NOT NULL, hard_constraints TEXT NOT NULL,
                    memory_namespace TEXT NOT NULL DEFAULT 'ns_general', created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL
                )""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS soul_versions (
                    version INTEGER PRIMARY KEY AUTOINCREMENT, updated_at_ms INTEGER NOT NULL,
                    entries_json TEXT NOT NULL
                )""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS soul_conversation_style (
                    singleton INTEGER PRIMARY KEY CHECK (singleton = 1), style TEXT NOT NULL, custom_text TEXT NOT NULL
                )""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS soul_persona_bindings (
                    style TEXT PRIMARY KEY NOT NULL, config_json TEXT NOT NULL
                )""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS soul_family_dictionary (
                    kind TEXT NOT NULL, term TEXT NOT NULL, PRIMARY KEY (kind, term)
                )""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS chat_sessions (
                    session_id TEXT PRIMARY KEY, title TEXT NOT NULL, channel_origin TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL, pinned INTEGER NOT NULL DEFAULT 0,
                    topic_category TEXT NOT NULL DEFAULT 'GENERAL_CHAT', topic_summary TEXT NOT NULL DEFAULT '',
                    topic_locked INTEGER NOT NULL DEFAULT 0
                )""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS chat_messages (
                    message_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, role TEXT NOT NULL, kind TEXT NOT NULL,
                    content TEXT NOT NULL, card_json TEXT, created_at_ms INTEGER NOT NULL
                )""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS voice_call_records (
                    call_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, engine_id TEXT NOT NULL,
                    started_at_ms INTEGER NOT NULL, ended_at_ms INTEGER NOT NULL, end_reason TEXT NOT NULL,
                    sanitized_summary TEXT NOT NULL, usage_json TEXT
                )""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS variant_language_notes (
                    note_id TEXT NOT NULL, memory_namespace TEXT NOT NULL, category TEXT NOT NULL,
                    term TEXT NOT NULL, explanation TEXT NOT NULL, example TEXT NOT NULL DEFAULT '',
                    review_due INTEGER NOT NULL DEFAULT 1, created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL, PRIMARY KEY(memory_namespace, note_id)
                )""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS kb_documents (
                    doc_id TEXT PRIMARY KEY, title TEXT NOT NULL,
                    topic_category TEXT NOT NULL DEFAULT 'GENERAL_CHAT',
                    source_format TEXT NOT NULL DEFAULT 'txt', chunk_count INTEGER NOT NULL DEFAULT 0,
                    created_at_ms INTEGER NOT NULL
                )""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS kb_chunks (
                    chunk_id TEXT PRIMARY KEY, doc_id TEXT NOT NULL, chunk_index INTEGER NOT NULL,
                    section_label TEXT NOT NULL, content TEXT NOT NULL
                )""",
            )
        }
    }

    private fun JdbcSqliteStore.exec(sql: String, args: List<Any?> = emptyList()) {
        transaction { execute(sql, args) }
    }

    private fun JdbcSqliteStore.queryRows(sql: String, args: List<Any?> = emptyList()): List<Map<String, Any?>> =
        transaction { query(sql, args) }
}
