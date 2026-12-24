package org.mobileagent.v2.app.rag

import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.spi.SqliteStore

/** Aggregate outcome of one memory-to-RAG synchronization pass. */
data class RagSyncSummary(
    val sourceChunkCounts: Map<RagSourceType, Int> = emptyMap(),
    val upsertStats: RagUpsertStats = RagUpsertStats(0, 0, 0, 0),
    val embeddingStats: EmbeddingSyncStats? = null,
    val removedStaleSources: Int = 0,
    val degradedReason: String? = null,
    val durationMs: Long = 0L,
) {
    val totalChunks: Int get() = upsertStats.total
    val writtenChunks: Int get() = upsertStats.written
    val skippedUnchangedChunks: Int get() = upsertStats.skippedUnchanged
    val embeddedCount: Int get() = embeddingStats?.embedded ?: 0
    val total: Int get() = upsertStats.total
    val written: Int get() = upsertStats.written
    val skippedUnchanged: Int get() = upsertStats.skippedUnchanged
    val embedded: Int get() = embeddingStats?.embedded ?: 0
    val failed: Int get() = embeddingStats?.failed ?: 0
    val unavailableReason: String? get() = embeddingStats?.unavailableReason
    val failedReason: String? get() = embeddingStats?.failedReason
    val upsert: RagUpsertStats get() = upsertStats
    val embedding: EmbeddingSyncStats? get() = embeddingStats
}

/**
 * Defensively mirrors the existing phone memory tables into [HybridRagStore].
 * Source tables are optional: missing or malformed tables are skipped without breaking
 * recall, and all text is redacted before it reaches the RAG index.
 */
class MemoryRagIndexService(
    private val store: SqliteStore,
    private val ragStore: HybridRagStore = HybridRagStore(store),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxItemsPerSource: Int = DEFAULT_MAX_ITEMS_PER_SOURCE,
    private val chunkWindowChars: Int = DEFAULT_CHUNK_WINDOW_CHARS,
    private val chunkOverlapChars: Int = DEFAULT_CHUNK_OVERLAP_CHARS,
    private val lessonLocalOnly: Boolean = false,
    private val workstreamLocalOnly: Boolean = false,
    private val soulLocalOnly: Boolean = true,
    private val chatLocalOnly: Boolean = true,
    private val variantNoteLocalOnly: Boolean = false,
    private val kbLocalOnly: Boolean = false,
) {
    @Synchronized
    fun syncIndex(provider: EmbeddingProvider? = null, maxEmbeddingItems: Int = 32): RagSyncSummary {
        val startedAt = clock()
        var total = 0
        var written = 0
        var skipped = 0
        var tainted = 0
        var removed = 0
        var degraded: String? = null
        val counts = LinkedHashMap<RagSourceType, Int>()
        var embeddingStats: EmbeddingSyncStats? = null
        try {
            val batches = linkedMapOf(
                RagSourceType.LESSON to loadSingleSource(
                    RagSourceType.LESSON, "agent_lessons", "updated_at_ms DESC, lesson_id ASC", ::mapLesson,
                ),
                RagSourceType.WORKSTREAM to loadSingleSource(
                    RagSourceType.WORKSTREAM, "workstream_states", "updated_at_ms DESC, workstream_id ASC", ::mapWorkstream,
                ),
                RagSourceType.SOUL to mergeBatches(
                    listOf(
                        loadSingleSource(RagSourceType.SOUL, "soul_versions", "version DESC", ::mapSoulVersion),
                        loadSingleSource(RagSourceType.SOUL, "soul_conversation_style", null, ::mapSoulStyle),
                        loadSingleSource(RagSourceType.SOUL, "soul_persona_bindings", "style ASC", ::mapSoulPersona),
                        loadSingleSource(RagSourceType.SOUL, "soul_family_dictionary", "kind ASC, term ASC", ::mapSoulDictionary),
                    ),
                ),
                RagSourceType.CHAT to mergeBatches(
                    listOf(
                        loadSingleSource(RagSourceType.CHAT, "chat_sessions", "updated_at_ms DESC, session_id ASC", ::mapChatSession),
                        loadSingleSource(RagSourceType.CHAT, "chat_messages", "created_at_ms DESC, message_id ASC", ::mapChatMessage),
                        loadSingleSource(RagSourceType.CHAT, "voice_call_records", "started_at_ms DESC, call_id ASC", ::mapVoiceCall),
                    ),
                ),
                RagSourceType.VARIANT_NOTE to loadSingleSource(
                    RagSourceType.VARIANT_NOTE,
                    "variant_language_notes",
                    "updated_at_ms DESC, memory_namespace ASC, note_id ASC",
                    ::mapVariantNote,
                ),
                RagSourceType.KB to loadKnowledgeBase(),
            )
            for ((type, batch) in batches) {
                if (batch.error) {
                    degraded = "source_partial"
                    continue
                }
                if (!batch.available) continue
                var chunkCount = 0
                for (doc in batch.docs) {
                    val chunks = runCatching { buildChunks(doc) }.getOrElse {
                        degraded = "chunking_failed"
                        emptyList()
                    }
                    if (chunks.isEmpty()) {
                        runCatching { ragStore.deleteBySource(type, doc.sourceId) }
                        continue
                    }
                    val oldKeys = existingChunkKeys(type, doc.sourceId)
                    val newKeys = chunks.map { it.chunkKey }.toSet()
                    if (oldKeys.isNotEmpty() && oldKeys != newKeys) {
                        runCatching { ragStore.deleteBySource(type, doc.sourceId) }
                    }
                    val stats = runCatching { ragStore.upsertChunks(chunks) }.getOrElse {
                        degraded = "upsert_failed"
                        null
                    } ?: continue
                    total += stats.total
                    written += stats.written
                    skipped += stats.skippedUnchanged
                    tainted += stats.taintedFlaggedLocalOnly
                    chunkCount += chunks.size
                }
                if (batch.complete) {
                    val currentIds = batch.docs.map { it.sourceId }.toSet()
                    for (staleId in existingSourceIds(type) - currentIds) {
                        if (runCatching { ragStore.deleteBySource(type, staleId) }.isSuccess) removed += 1
                    }
                }
                counts[type] = chunkCount
            }
            if (provider != null) {
                embeddingStats = runCatching {
                    ragStore.syncPendingEmbeddings(provider, maxEmbeddingItems.coerceAtLeast(0))
                }.getOrElse {
                    degraded = "embedding_sync_failed"
                    EmbeddingSyncStats(0, 0, 0, 0, unavailableReason = "sync_exception")
                }
            }
        } catch (_: Throwable) {
            degraded = "sync_failed"
        }
        val elapsed = (clock() - startedAt).coerceAtLeast(0L)
        return RagSyncSummary(
            sourceChunkCounts = counts,
            upsertStats = RagUpsertStats(total, written, skipped, tainted),
            embeddingStats = embeddingStats,
            removedStaleSources = removed,
            degradedReason = degraded,
            durationMs = elapsed,
        )
    }

    fun search(
        query: String,
        provider: EmbeddingProvider? = null,
        topK: Int = DEFAULT_SEARCH_TOP_K,
        sourceTypes: Set<RagSourceType>? = null,
        includeLocalOnly: Boolean = true,
        localPrivateOnly: Boolean = false,
    ): RagSearchResult {
        val limit = topK.coerceIn(0, MAX_SEARCH_TOP_K)
        val lexicalEngine = if (ragStore.fts5Available) RagEngine.FTS5 else RagEngine.FALLBACK_LIKE
        if (query.isBlank() || limit == 0) {
            return RagSearchResult(
                hits = emptyList(),
                engine = lexicalEngine,
                degradedReason = if (provider == null) "no_provider" else null,
            )
        }
        return runCatching {
            ragStore.search(
                query = query,
                provider = provider,
                topK = limit,
                sourceTypes = sourceTypes,
                includeLocalOnly = includeLocalOnly,
                localPrivateOnly = localPrivateOnly,
            )
        }.getOrElse {
            RagSearchResult(emptyList(), lexicalEngine, "search_failed")
        }
    }

    private data class SourceDoc(
        val type: RagSourceType,
        val sourceId: String,
        val title: String,
        val text: String,
        val updatedAt: Long,
        val localOnly: Boolean,
    )

    private data class SourceBatch(
        val available: Boolean,
        val complete: Boolean,
        val docs: List<SourceDoc>,
        val error: Boolean = false,
    )

    private data class LimitedRows(val rows: List<Map<String, Any?>>, val truncated: Boolean)

    private fun loadSingleSource(
        type: RagSourceType,
        table: String,
        orderBy: String?,
        mapper: (Map<String, Any?>) -> SourceDoc?,
    ): SourceBatch {
        if (!tableExists(table)) return SourceBatch(available = false, complete = true, docs = emptyList())
        return try {
            val loaded = loadLimited(table, orderBy)
                ?: return SourceBatch(available = false, complete = true, docs = emptyList())
            val docs = loaded.rows.mapNotNull { row -> runCatching { mapper(row) }.getOrNull() }
            SourceBatch(available = true, complete = !loaded.truncated, docs = docs)
        } catch (_: Throwable) {
            SourceBatch(available = false, complete = false, docs = emptyList(), error = true)
        }
    }

    private fun mergeBatches(batches: List<SourceBatch>): SourceBatch {
        val available = batches.any { it.available }
        val error = batches.any { it.error }
        val complete = !error && batches.filter { it.available }.all { it.complete }
        return SourceBatch(
            available = available,
            complete = complete,
            docs = batches.flatMap { it.docs },
            error = error,
        )
    }

    private fun loadLimited(table: String, orderBy: String?): LimitedRows? {
        val limit = maxItemsPerSource.coerceAtLeast(1)
        val sql = if (orderBy.isNullOrBlank()) {
            "SELECT * FROM $table LIMIT ?"
        } else {
            "SELECT * FROM $table ORDER BY $orderBy LIMIT ?"
        }
        val rows = store.transaction { query(sql, listOf(limit + 1)) }
        return LimitedRows(rows = rows.take(limit), truncated = rows.size > limit)
    }

    private fun tableExists(table: String): Boolean = runCatching {
        store.transaction {
            query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?", listOf(table)).isNotEmpty()
        }
    }.getOrDefault(false)

    private fun mapLesson(row: Map<String, Any?>): SourceDoc? {
        val id = row.textColumn("lesson_id").trim()
        if (id.isEmpty()) return null
        val trigger = row.textColumn("trigger_pattern")
        val text = buildString {
            appendLine("trigger=${row.textColumn("trigger_pattern")}")
            appendLine("pitfall=${row.textColumn("pitfall_summary")}")
            appendLine("resolution=${row.textColumn("resolution_advice")}")
            appendLine("scope=${row.textColumn("scope")}")
            appendLine("appPackage=${row.textColumn("app_package")}")
            appendLine("lessonScope=${row.textColumn("lesson_scope")}")
        }.trim()
        if (text.isBlank()) return null
        return SourceDoc(
            type = RagSourceType.LESSON,
            sourceId = id,
            title = trigger.ifBlank { "Lesson $id" },
            text = text,
            updatedAt = row.longColumn("updated_at_ms"),
            localOnly = lessonLocalOnly,
        )
    }

    private fun mapWorkstream(row: Map<String, Any?>): SourceDoc? {
        val id = row.textColumn("workstream_id").trim()
        if (id.isEmpty()) return null
        val title = row.textColumn("title").ifBlank { "Workstream $id" }
        val text = buildString {
            appendLine("title=$title")
            appendLine("status=${row.textColumn("status")}")
            appendLine("goal=${row.textColumn("goal_summary")}")
            appendLine("checkpoint=${row.textColumn("current_checkpoint")}")
            appendLine("next=${row.textColumn("next_action")}")
            appendLine("constraints=${row.textColumn("hard_constraints")}")
            appendLine("namespace=${row.textColumn("memory_namespace")}")
        }.trim()
        if (text.isBlank()) return null
        return SourceDoc(
            type = RagSourceType.WORKSTREAM,
            sourceId = id,
            title = title,
            text = text,
            updatedAt = row.longColumn("updated_at_ms"),
            localOnly = workstreamLocalOnly,
        )
    }

    private fun mapSoulVersion(row: Map<String, Any?>): SourceDoc? {
        val version = row.textColumn("version").trim().ifEmpty { "0" }
        val entries = row.textColumn("entries_json").trim()
        if (entries.isEmpty()) return null
        return SourceDoc(
            type = RagSourceType.SOUL,
            sourceId = "version:$version",
            title = "Soul version $version",
            text = entries,
            updatedAt = row.longColumn("updated_at_ms"),
            localOnly = soulLocalOnly,
        )
    }

    private fun mapSoulStyle(row: Map<String, Any?>): SourceDoc? {
        val style = row.textColumn("style").trim()
        val custom = row.textColumn("custom_text").trim()
        val text = listOf(style, custom).filter { it.isNotEmpty() }.joinToString("\n")
        if (text.isEmpty()) return null
        return SourceDoc(
            type = RagSourceType.SOUL,
            sourceId = "style",
            title = "Soul conversation style",
            text = text,
            updatedAt = 0L,
            localOnly = soulLocalOnly,
        )
    }

    private fun mapSoulPersona(row: Map<String, Any?>): SourceDoc? {
        val style = row.textColumn("style").trim().ifEmpty { "unknown" }
        val config = row.textColumn("config_json").trim()
        if (config.isEmpty()) return null
        return SourceDoc(
            type = RagSourceType.SOUL,
            sourceId = "persona:$style",
            title = "Soul persona $style",
            text = config,
            updatedAt = 0L,
            localOnly = soulLocalOnly,
        )
    }

    private fun mapSoulDictionary(row: Map<String, Any?>): SourceDoc? {
        val kind = row.textColumn("kind").trim().ifEmpty { "term" }
        val term = row.textColumn("term").trim()
        if (term.isEmpty()) return null
        return SourceDoc(
            type = RagSourceType.SOUL,
            sourceId = "dictionary:$kind:$term",
            title = "Family dictionary $kind",
            text = term,
            updatedAt = 0L,
            localOnly = soulLocalOnly,
        )
    }

    private fun mapChatSession(row: Map<String, Any?>): SourceDoc? {
        val id = row.textColumn("session_id").trim()
        if (id.isEmpty()) return null
        val title = row.textColumn("title").ifBlank { "Chat session $id" }
        val text = buildString {
            appendLine("title=$title")
            appendLine("channel=${row.textColumn("channel_origin")}")
            appendLine("category=${row.textColumn("topic_category")}")
            appendLine("summary=${row.textColumn("topic_summary")}")
        }.trim()
        return SourceDoc(
            type = RagSourceType.CHAT,
            sourceId = id,
            title = title,
            text = text,
            updatedAt = row.longColumn("updated_at_ms"),
            localOnly = chatLocalOnly,
        )
    }

    private fun mapChatMessage(row: Map<String, Any?>): SourceDoc? {
        val id = row.textColumn("message_id").trim()
        val content = row.textColumn("content").trim()
        if (id.isEmpty() || content.isEmpty()) return null
        val sessionId = row.textColumn("session_id")
        val role = row.textColumn("role")
        val kind = row.textColumn("kind")
        return SourceDoc(
            type = RagSourceType.CHAT,
            sourceId = id,
            title = "Chat message $sessionId",
            text = "[$role/$kind] $content",
            updatedAt = row.longColumn("created_at_ms"),
            localOnly = chatLocalOnly,
        )
    }

    private fun mapVoiceCall(row: Map<String, Any?>): SourceDoc? {
        val id = row.textColumn("call_id").trim()
        if (id.isEmpty()) return null
        val summary = row.textColumn("sanitized_summary").trim()
        val sessionId = row.textColumn("session_id")
        val text = buildString {
            if (summary.isNotEmpty()) appendLine(summary)
            appendLine("engine=${row.textColumn("engine_id")}")
            appendLine("endReason=${row.textColumn("end_reason")}")
        }.trim()
        if (text.isBlank()) return null
        val endedAt = row.longColumn("ended_at_ms")
        return SourceDoc(
            type = RagSourceType.CHAT,
            sourceId = id,
            title = "Voice call $sessionId",
            text = text,
            updatedAt = endedAt.takeIf { it > 0 } ?: row.longColumn("started_at_ms"),
            localOnly = chatLocalOnly,
        )
    }

    private fun mapVariantNote(row: Map<String, Any?>): SourceDoc? {
        val noteId = row.textColumn("note_id").trim()
        if (noteId.isEmpty()) return null
        val namespace = row.textColumn("memory_namespace").trim().ifEmpty { "ns_general" }
        val term = row.textColumn("term").trim()
        val explanation = row.textColumn("explanation").trim()
        val example = row.textColumn("example").trim()
        val text = buildString {
            appendLine("category=${row.textColumn("category")}")
            appendLine("term=$term")
            appendLine("explanation=$explanation")
            if (example.isNotEmpty()) appendLine("example=$example")
        }.trim()
        if (text.isBlank()) return null
        return SourceDoc(
            type = RagSourceType.VARIANT_NOTE,
            sourceId = "$namespace:$noteId",
            title = term.ifBlank { "Language note $noteId" },
            text = text,
            updatedAt = row.longColumn("updated_at_ms"),
            localOnly = variantNoteLocalOnly,
        )
    }

    private fun loadKnowledgeBase(): SourceBatch {
        if (!tableExists("kb_documents")) return SourceBatch(available = false, complete = true, docs = emptyList())
        return try {
            val loaded = loadLimited("kb_documents", "created_at_ms DESC, doc_id ASC")
                ?: return SourceBatch(available = false, complete = true, docs = emptyList())
            val hasChunksTable = tableExists("kb_chunks")
            val docs = loaded.rows.mapNotNull { row ->
                val docId = row.textColumn("doc_id").trim()
                if (docId.isEmpty()) return@mapNotNull null
                val title = row.textColumn("title").trim().ifBlank { "Document $docId" }
                val text = buildString {
                    appendLine("title=$title")
                    appendLine("category=${row.textColumn("topic_category")}")
                    appendLine("format=${row.textColumn("source_format")}")
                    if (hasChunksTable) {
                        val chunkRows = runCatching {
                            store.transaction {
                                query(
                                    "SELECT * FROM kb_chunks WHERE doc_id = ? ORDER BY chunk_index ASC LIMIT ?",
                                    listOf(docId, MAX_KB_CHUNKS_PER_DOC),
                                )
                            }
                        }.getOrDefault(emptyList())
                        for (chunk in chunkRows) {
                            val label = chunk.textColumn("section_label").trim()
                            val content = chunk.textColumn("content").trim()
                            if (content.isEmpty()) continue
                            if (label.isNotEmpty()) appendLine("section=$label")
                            appendLine(content)
                        }
                    }
                }.trim()
                SourceDoc(
                    type = RagSourceType.KB,
                    sourceId = docId,
                    title = title,
                    text = text,
                    updatedAt = row.longColumn("created_at_ms"),
                    localOnly = kbLocalOnly,
                )
            }
            SourceBatch(available = true, complete = !loaded.truncated, docs = docs)
        } catch (_: Throwable) {
            SourceBatch(available = false, complete = false, docs = emptyList(), error = true)
        }
    }

    private fun buildChunks(doc: SourceDoc): List<RagChunk> {
        val title = SensitiveTextRedactor.redact(doc.title).ifBlank { doc.sourceId }.take(MAX_TITLE_CHARS)
        val redacted = SensitiveTextRedactor.redact(doc.text.take(MAX_RECORD_TEXT_CHARS)).trim()
        if (redacted.isEmpty()) return emptyList()
        val pieces = chunkText(redacted, chunkWindowChars, chunkOverlapChars)
        val updatedAt = doc.updatedAt.takeIf { it > 0L } ?: clock()
        return pieces.mapIndexed { index, piece ->
            RagChunk(
                chunkKey = "${doc.type.name}:${doc.sourceId}:$index",
                sourceType = doc.type,
                sourceId = doc.sourceId,
                title = title,
                text = piece,
                chunkIndex = index,
                localOnly = doc.localOnly,
                updatedAt = updatedAt,
            )
        }
    }

    private fun chunkText(text: String, windowChars: Int, overlapChars: Int): List<String> {
        val window = windowChars.coerceIn(MIN_CHUNK_WINDOW_CHARS, MAX_CHUNK_WINDOW_CHARS)
        val overlap = overlapChars.coerceIn(0, window / 2)
        val result = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + window, text.length)
            if (end < text.length &&
                Character.isHighSurrogate(text[end - 1]) &&
                Character.isLowSurrogate(text[end])
            ) {
                end -= 1
            }
            if (end <= start) break
            val piece = text.substring(start, end).trim()
            if (piece.isNotEmpty()) result.add(piece)
            if (end >= text.length) break
            var next = end - overlap
            if (next <= start) next = end
            if (next > 0 && next < text.length &&
                Character.isLowSurrogate(text[next]) &&
                Character.isHighSurrogate(text[next - 1])
            ) {
                next -= 1
            }
            start = if (next <= start) end else next
        }
        return result
    }

    private fun existingChunkKeys(type: RagSourceType, sourceId: String): Set<String> = runCatching {
        store.transaction {
            query(
                "SELECT chunk_key FROM rag_chunks WHERE source_type = ? AND source_id = ?",
                listOf(type.name, sourceId),
            ).mapNotNull { it.textColumn("chunk_key").takeIf(String::isNotEmpty) }.toSet()
        }
    }.getOrDefault(emptySet())

    private fun existingSourceIds(type: RagSourceType): Set<String> = runCatching {
        store.transaction {
            query(
                "SELECT DISTINCT source_id FROM rag_chunks WHERE source_type = ?",
                listOf(type.name),
            ).mapNotNull { it.textColumn("source_id").takeIf(String::isNotEmpty) }.toSet()
        }
    }.getOrDefault(emptySet())

    private fun Map<String, Any?>.textColumn(name: String): String {
        val value = this[name] ?: entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        return value?.toString().orEmpty()
    }

    private fun Map<String, Any?>.longColumn(name: String): Long {
        val value = this[name] ?: entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        return when (value) {
            is Number -> value.toLong()
            null -> 0L
            else -> value.toString().toLongOrNull() ?: 0L
        }
    }

    companion object {
        const val DEFAULT_MAX_ITEMS_PER_SOURCE = 200
        const val DEFAULT_CHUNK_WINDOW_CHARS = 700
        const val DEFAULT_CHUNK_OVERLAP_CHARS = 80
        const val MIN_CHUNK_WINDOW_CHARS = 600
        const val MAX_CHUNK_WINDOW_CHARS = 800
        const val MAX_TITLE_CHARS = 160
        const val MAX_RECORD_TEXT_CHARS = 16_000
        const val MAX_KB_CHUNKS_PER_DOC = 64
        const val DEFAULT_SEARCH_TOP_K = 5
        const val MAX_SEARCH_TOP_K = 5
    }
}
