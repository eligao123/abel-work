package org.mobileagent.v2.app.rag

import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.spi.SqliteStore
import java.security.MessageDigest
import java.util.Locale

/**
 * Side-car hybrid retrieval index reusing the existing SqliteStore / v2-kernel.db.
 * It never changes the database schema version; all DDL is idempotent.
 */
class HybridRagStore(
    private val store: SqliteStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
    enableFts5: Boolean = true,
) {
    var fts5Available: Boolean = false
        private set

    init {
        // Base tables must commit independently: older SQLite builds without FTS5 reject the
        // virtual-table DDL, and rolling the whole transaction back would leave RAG unusable.
        store.transaction {
            execute(CREATE_CHUNKS_TABLE)
            execute(CREATE_CHUNKS_SOURCE_INDEX)
            execute(CREATE_EMBEDDINGS_TABLE)
        }
        if (enableFts5) {
            // Probe the SQLite compile options first so devices without FTS5 never execute the
            // virtual-table DDL (which would emit "E SQLiteLog: no such module: fts5").
            val compileOptionEnabled = try {
                store.transaction {
                    query(FTS5_COMPILE_OPTION_SQL)
                        .firstOrNull()
                        ?.values
                        ?.firstOrNull()
                        .asLongValue() == 1L
                }
            } catch (_: Exception) {
                false
            }
            fts5Available = if (!compileOptionEnabled) {
                false
            } else {
                try {
                    store.transaction {
                        execute(CREATE_FTS_TABLE)
                        query("SELECT chunk_key FROM rag_chunks_fts LIMIT 0")
                    }
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    fun upsertChunks(chunks: List<RagChunk>): RagUpsertStats {
        if (chunks.isEmpty()) return RagUpsertStats(0, 0, 0, 0)
        var written = 0
        var skipped = 0
        var taintedFlagged = 0
        store.transaction {
            for (chunk in chunks) {
                val redactedTitle = SensitiveTextRedactor.redact(chunk.title)
                val redactedText = SensitiveTextRedactor.redact(chunk.text)
                val tainted = Gate1TaintScanner.containsTaint(redactedTitle) ||
                    Gate1TaintScanner.containsTaint(redactedText)
                if (tainted) taintedFlagged += 1
                val localOnly = chunk.localOnly || tainted
                val contentHash = sha256Hex(redactedTitle + "\n" + redactedText)
                val existing = query(
                    "SELECT content_hash, local_only FROM rag_chunks WHERE chunk_key = ?",
                    listOf(chunk.chunkKey),
                ).firstOrNull()
                val existingLocalOnly = existing?.get("local_only").asBooleanValue()
                val existingHash = existing?.get("content_hash") as? String
                if (existing != null && existingHash == contentHash && existingLocalOnly == localOnly) {
                    skipped += 1
                    continue
                }

                val updatedAt = if (chunk.updatedAt > 0L) chunk.updatedAt else clock()
                val cjkTokens = CjkTokenizer.tokenize(redactedTitle + "\n" + redactedText)
                execute(
                    UPSERT_CHUNK_SQL,
                    listOf(
                        chunk.chunkKey,
                        chunk.sourceType.name,
                        chunk.sourceId,
                        chunk.chunkIndex,
                        redactedTitle,
                        redactedText,
                        cjkTokens,
                        contentHash,
                        if (localOnly) 1 else 0,
                        updatedAt,
                    ),
                )
                if (fts5Available) {
                    try {
                        execute("DELETE FROM rag_chunks_fts WHERE chunk_key = ?", listOf(chunk.chunkKey))
                        execute(
                            "INSERT INTO rag_chunks_fts(chunk_key, title, cjk_tokens) VALUES (?, ?, ?)",
                            listOf(chunk.chunkKey, redactedTitle, cjkTokens),
                        )
                    } catch (_: Exception) {
                        fts5Available = false
                    }
                }
                execute("DELETE FROM rag_embeddings WHERE chunk_key = ?", listOf(chunk.chunkKey))
                written += 1
            }
        }
        return RagUpsertStats(
            total = chunks.size,
            written = written,
            skippedUnchanged = skipped,
            taintedFlaggedLocalOnly = taintedFlagged,
        )
    }

    fun deleteBySource(sourceType: RagSourceType, sourceId: String): Int {
        return store.transaction {
            val keys = query(
                "SELECT chunk_key FROM rag_chunks WHERE source_type = ? AND source_id = ?",
                listOf(sourceType.name, sourceId),
            ).mapNotNull { it["chunk_key"] as? String }
            for (key in keys) {
                if (fts5Available) {
                    try {
                        execute("DELETE FROM rag_chunks_fts WHERE chunk_key = ?", listOf(key))
                    } catch (_: Exception) {
                        fts5Available = false
                    }
                }
                execute("DELETE FROM rag_embeddings WHERE chunk_key = ?", listOf(key))
            }
            execute(
                "DELETE FROM rag_chunks WHERE source_type = ? AND source_id = ?",
                listOf(sourceType.name, sourceId),
            )
            keys.size
        }
    }

    fun syncPendingEmbeddings(
        provider: EmbeddingProvider,
        maxItems: Int = DEFAULT_SYNC_MAX_ITEMS,
    ): EmbeddingSyncStats {
        if (maxItems <= 0) return EmbeddingSyncStats(0, 0, 0, 0)
        val modelId = provider.modelId.trim()
        val providerDim = provider.dim.coerceAtLeast(0)
        if (modelId.isBlank()) {
            return EmbeddingSyncStats(0, 0, 0, 0, unavailableReason = "invalid_provider")
        }

        val skippedLocalOnly = if (!provider.isOffline) {
            store.transaction {
                query(COUNT_PENDING_LOCAL_ONLY_SQL, listOf(modelId, providerDim))
                    .firstOrNull()?.get("cnt").asLongValue().toInt()
            }
        } else {
            0
        }

        val pendingRows = store.transaction {
            val args = ArrayList<Any?>()
            args.add(modelId)
            args.add(providerDim)
            val sql = StringBuilder()
            sql.append("SELECT c.chunk_key, c.title, c.redacted_text, c.content_hash, c.local_only ")
            sql.append("FROM rag_chunks c LEFT JOIN rag_embeddings e ")
            sql.append("ON e.chunk_key = c.chunk_key AND e.model_id = ? AND e.dim = ? ")
            sql.append("WHERE (e.chunk_key IS NULL OR e.content_hash != c.content_hash) ")
            if (!provider.isOffline) sql.append("AND c.local_only = 0 ")
            sql.append("ORDER BY c.updated_at ASC, c.chunk_key ASC LIMIT ?")
            args.add(maxItems)
            query(sql.toString(), args).mapNotNull { map ->
                val chunkKey = map["chunk_key"] as? String ?: return@mapNotNull null
                PendingEmbedding(
                    chunkKey = chunkKey,
                    title = map["title"] as? String ?: "",
                    text = map["redacted_text"] as? String ?: "",
                    contentHash = map["content_hash"] as? String ?: "",
                    localOnly = map["local_only"].asBooleanValue(),
                )
            }
        }

        var skippedTainted = 0
        val selected = ArrayList<PendingEmbedding>()
        for (row in pendingRows) {
            if (!provider.isOffline && row.localOnly) continue
            if (Gate1TaintScanner.containsTaint(row.title) || Gate1TaintScanner.containsTaint(row.text)) {
                skippedTainted += 1
                continue
            }
            selected.add(row)
        }
        if (selected.isEmpty()) {
            return EmbeddingSyncStats(
                candidates = pendingRows.size,
                embedded = 0,
                skippedLocalOnly = skippedLocalOnly,
                skippedTainted = skippedTainted,
            )
        }

        val maxChars = provider.maxChars.coerceAtLeast(1)
        val inputs = selected.map { it.text.take(maxChars) }
        val result = try {
            provider.embedBatch(inputs)
        } catch (_: Exception) {
            EmbeddingResult.Failed("provider_exception")
        }

        when (result) {
            is EmbeddingResult.Unavailable -> return EmbeddingSyncStats(
                candidates = selected.size,
                embedded = 0,
                skippedLocalOnly = skippedLocalOnly,
                skippedTainted = skippedTainted,
                unavailableReason = result.reason,
            )
            is EmbeddingResult.Failed -> return EmbeddingSyncStats(
                candidates = selected.size,
                embedded = 0,
                skippedLocalOnly = skippedLocalOnly,
                skippedTainted = skippedTainted,
                failed = selected.size,
                failedReason = result.reason,
            )
            is EmbeddingResult.Success -> {
                val resultDim = result.dim
                if (resultDim <= 0 || (providerDim > 0 && resultDim != providerDim)) {
                    return EmbeddingSyncStats(
                        candidates = selected.size,
                        embedded = 0,
                        skippedLocalOnly = skippedLocalOnly,
                        skippedTainted = skippedTainted,
                        failed = selected.size,
                        failedReason = "dimension_mismatch",
                    )
                }
                if (result.vectors.size != selected.size) {
                    return EmbeddingSyncStats(
                        candidates = selected.size,
                        embedded = 0,
                        skippedLocalOnly = skippedLocalOnly,
                        skippedTainted = skippedTainted,
                        failed = selected.size,
                        failedReason = "vector_count_mismatch",
                    )
                }
                val normalized = ArrayList<FloatArray>(result.vectors.size)
                for (vector in result.vectors) {
                    if (vector.size != resultDim) {
                        return EmbeddingSyncStats(
                            candidates = selected.size,
                            embedded = 0,
                            skippedLocalOnly = skippedLocalOnly,
                            skippedTainted = skippedTainted,
                            failed = selected.size,
                            failedReason = "dimension_mismatch",
                        )
                    }
                    val unit = try {
                        l2Normalize(vector)
                    } catch (_: IllegalArgumentException) {
                        return EmbeddingSyncStats(
                            candidates = selected.size,
                            embedded = 0,
                            skippedLocalOnly = skippedLocalOnly,
                            skippedTainted = skippedTainted,
                            failed = selected.size,
                            failedReason = "invalid_vector",
                        )
                    }
                    normalized.add(unit)
                }
                val now = clock()
                store.transaction {
                    for (index in selected.indices) {
                        val row = selected[index]
                        val blob = encodeFloat32LE(normalized[index])
                        execute(
                            UPSERT_EMBEDDING_SQL,
                            listOf(
                                row.chunkKey,
                                modelId,
                                resultDim,
                                blob,
                                row.contentHash,
                                now,
                            ),
                        )
                    }
                }
                return EmbeddingSyncStats(
                    candidates = selected.size,
                    embedded = selected.size,
                    skippedLocalOnly = skippedLocalOnly,
                    skippedTainted = skippedTainted,
                )
            }
        }
    }

    fun search(
        query: String,
        provider: EmbeddingProvider? = null,
        topK: Int = 10,
        sourceTypes: Set<RagSourceType>? = null,
        includeLocalOnly: Boolean = true,
        localPrivateOnly: Boolean = false,
    ): RagSearchResult {
        val initialEngine = if (fts5Available) RagEngine.FTS5 else RagEngine.FALLBACK_LIKE
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty() || topK <= 0) {
            return RagSearchResult(
                hits = emptyList(),
                engine = initialEngine,
                degradedReason = if (provider == null) "no_provider" else null,
            )
        }
        val limit = topK.coerceAtMost(MAX_TOP_K)
        val outcome = searchLexical(
            query = trimmedQuery,
            topK = limit,
            sourceTypes = sourceTypes,
            includeLocalOnly = includeLocalOnly,
            localPrivateOnly = localPrivateOnly,
            preferredEngine = initialEngine,
        )
        val lexicalHits = outcome.hits
        val lexicalEngine = outcome.engine
        if (provider == null) {
            return degradedResult(lexicalHits, limit, lexicalEngine, "no_provider")
        }
        if (localPrivateOnly && !provider.isOffline) {
            return degradedResult(lexicalHits, limit, lexicalEngine, "local_private_fts_only")
        }
        val requestedIncludeLocalOnly = includeLocalOnly || localPrivateOnly
        val effectiveVectorIncludeLocalOnly = requestedIncludeLocalOnly && provider.isOffline

        val safeQuery = SensitiveTextRedactor.redact(trimmedQuery)
            .take(provider.maxChars.coerceAtLeast(1))
        if (!provider.isOffline &&
            (Gate1TaintScanner.containsTaint(trimmedQuery) || Gate1TaintScanner.containsTaint(safeQuery))
        ) {
            return degradedResult(lexicalHits, limit, lexicalEngine, "query_tainted_blocked")
        }

        val embeddingResult = try {
            provider.embedBatch(listOf(safeQuery))
        } catch (_: Exception) {
            EmbeddingResult.Failed("provider_exception")
        }
        when (embeddingResult) {
            is EmbeddingResult.Unavailable -> return degradedResult(
                lexicalHits,
                limit,
                lexicalEngine,
                "provider_unavailable:${sanitizeReason(embeddingResult.reason)}",
            )
            is EmbeddingResult.Failed -> return degradedResult(
                lexicalHits,
                limit,
                lexicalEngine,
                "provider_failed:${sanitizeReason(embeddingResult.reason)}",
            )
            is EmbeddingResult.Success -> {
                val resultDim = embeddingResult.dim
                val providerDim = provider.dim
                if (resultDim <= 0 ||
                    (providerDim > 0 && resultDim != providerDim) ||
                    embeddingResult.vectors.size != 1
                ) {
                    return degradedResult(lexicalHits, limit, lexicalEngine, "invalid_query_vector")
                }
                val rawVector = embeddingResult.vectors.firstOrNull()
                    ?: return degradedResult(lexicalHits, limit, lexicalEngine, "invalid_query_vector")
                if (rawVector.size != resultDim || rawVector.any { !it.isFinite() }) {
                    return degradedResult(lexicalHits, limit, lexicalEngine, "invalid_query_vector")
                }
                val queryVector = try {
                    l2Normalize(rawVector)
                } catch (_: IllegalArgumentException) {
                    return degradedResult(lexicalHits, limit, lexicalEngine, "invalid_query_vector")
                }
                if (queryVector.all { it == 0f }) {
                    return degradedResult(lexicalHits, limit, lexicalEngine, "invalid_query_vector")
                }

                val vectorHits = searchVector(
                    queryVector = queryVector,
                    dim = resultDim,
                    modelId = provider.modelId.trim(),
                    topK = limit,
                    sourceTypes = sourceTypes,
                    includeLocalOnly = effectiveVectorIncludeLocalOnly,
                    localPrivateOnly = localPrivateOnly,
                )
                if (vectorHits.isEmpty()) {
                    return degradedResult(lexicalHits, limit, lexicalEngine, "no_vector_candidates")
                }
                if (lexicalHits.isEmpty()) {
                    return RagSearchResult(
                        hits = vectorHits.take(limit).map {
                            toRagHit(it.chunk, it.score, RagEngine.VECTOR)
                        },
                        engine = RagEngine.VECTOR,
                        degradedReason = null,
                    )
                }
                val fused = rrfFuse(
                    bm25Ranked = lexicalHits.map { it.chunk.chunkKey },
                    vecRanked = vectorHits.map { it.chunk.chunkKey },
                    k = RRF_DEFAULT_K,
                    topK = limit,
                    lexicalEngine = lexicalEngine,
                )
                val chunksByKey = HashMap<String, StoredChunk>()
                lexicalHits.forEach { chunksByKey[it.chunk.chunkKey] = it.chunk }
                vectorHits.forEach { chunksByKey[it.chunk.chunkKey] = it.chunk }
                val hits = fused.mapNotNull { item ->
                    val chunk = chunksByKey[item.chunkKey] ?: return@mapNotNull null
                    toRagHit(chunk, item.score, item.engine)
                }
                return RagSearchResult(
                    hits = hits,
                    engine = RagEngine.HYBRID,
                    degradedReason = null,
                )
            }
        }
    }

    private data class LexicalSearchOutcome(
        val hits: List<LexicalHit>,
        val engine: RagEngine,
    )

    private fun searchLexical(
        query: String,
        topK: Int,
        sourceTypes: Set<RagSourceType>?,
        includeLocalOnly: Boolean,
        localPrivateOnly: Boolean,
        preferredEngine: RagEngine,
    ): LexicalSearchOutcome {
        if (preferredEngine != RagEngine.FTS5 || !fts5Available) {
            return LexicalSearchOutcome(
                searchFallbackLike(query, topK, sourceTypes, includeLocalOnly, localPrivateOnly),
                RagEngine.FALLBACK_LIKE,
            )
        }
        val tokens = CjkTokenizer.tokenizeTokens(query, MAX_QUERY_TOKENS)
        if (tokens.isEmpty()) return LexicalSearchOutcome(emptyList(), RagEngine.FTS5)
        val matchExpression = tokens.joinToString(" OR ") { token ->
            "\"" + token.replace("\"", "\"\"") + "\""
        }
        val args = ArrayList<Any?>()
        args.add(matchExpression)
        val sql = StringBuilder()
        sql.append("SELECT c.chunk_key, c.source_type, c.source_id, c.title, c.redacted_text, c.local_only, c.updated_at, ")
        sql.append("bm25(rag_chunks_fts) AS lexical_score ")
        sql.append("FROM rag_chunks_fts JOIN rag_chunks c ON c.chunk_key = rag_chunks_fts.chunk_key ")
        sql.append("WHERE rag_chunks_fts MATCH ? ")
        appendChunkFilters(sql, args, sourceTypes, includeLocalOnly, localPrivateOnly)
        sql.append("ORDER BY lexical_score ASC, c.chunk_key ASC LIMIT ?")
        val candidateLimit = candidateLimit(topK)
        args.add(candidateLimit)
        val rows = try {
            store.transaction { query(sql.toString(), args) }
        } catch (_: Exception) {
            fts5Available = false
            return LexicalSearchOutcome(
                searchFallbackLike(query, topK, sourceTypes, includeLocalOnly, localPrivateOnly),
                RagEngine.FALLBACK_LIKE,
            )
        }
        val hits = rows.mapNotNull { map ->
            val chunk = map.toStoredChunk() ?: return@mapNotNull null
            val bm25 = map["lexical_score"].asDoubleValue()
            val score = if (bm25.isFinite()) -bm25 else 0.0
            LexicalHit(chunk, score)
        }.sortedWith(compareByDescending<LexicalHit> { it.score }.thenBy { it.chunk.chunkKey })
            .take(candidateLimit)
        return LexicalSearchOutcome(hits, RagEngine.FTS5)
    }

    private fun searchFallbackLike(
        query: String,
        topK: Int,
        sourceTypes: Set<RagSourceType>?,
        includeLocalOnly: Boolean,
        localPrivateOnly: Boolean,
    ): List<LexicalHit> {
        val tokens = CjkTokenizer.tokenizeTokens(query, MAX_QUERY_TOKENS)
        if (tokens.isEmpty()) return emptyList()
        val args = ArrayList<Any?>()
        val sql = StringBuilder()
        sql.append("SELECT c.chunk_key, c.source_type, c.source_id, c.title, c.redacted_text, c.local_only, c.updated_at ")
        sql.append("FROM rag_chunks c WHERE 1 = 1 ")
        appendChunkFilters(sql, args, sourceTypes, includeLocalOnly, localPrivateOnly)
        sql.append("AND (")
        tokens.forEachIndexed { index, token ->
            if (index > 0) sql.append(" OR ")
            val pattern = "%" + escapeLike(token) + "%"
            sql.append("(lower(c.title) LIKE ? ESCAPE '\\' OR lower(c.redacted_text) LIKE ? ESCAPE '\\')")
            args.add(pattern)
            args.add(pattern)
        }
        sql.append(") ORDER BY c.updated_at DESC, c.chunk_key ASC LIMIT ?")
        val candidateLimit = candidateLimit(topK)
        args.add(candidateLimit * 4)
        val rows = store.transaction { query(sql.toString(), args) }
        return rows.mapNotNull { map ->
            val chunk = map.toStoredChunk() ?: return@mapNotNull null
            val lowerTitle = chunk.title.lowercase(Locale.ROOT)
            val lowerText = chunk.redactedText.lowercase(Locale.ROOT)
            var score = 0.0
            for (token in tokens) {
                if (lowerTitle.contains(token)) score += 2.0
                if (lowerText.contains(token)) score += 1.0
            }
            if (score <= 0.0) null else LexicalHit(chunk, score)
        }.sortedWith(compareByDescending<LexicalHit> { it.score }.thenBy { it.chunk.chunkKey })
            .take(candidateLimit)
    }

    private fun searchVector(
        queryVector: FloatArray,
        dim: Int,
        modelId: String,
        topK: Int,
        sourceTypes: Set<RagSourceType>?,
        includeLocalOnly: Boolean,
        localPrivateOnly: Boolean,
    ): List<VectorHit> {
        if (modelId.isBlank()) return emptyList()
        val args = ArrayList<Any?>()
        args.add(modelId)
        args.add(dim)
        val sql = StringBuilder()
        sql.append("SELECT c.chunk_key, c.source_type, c.source_id, c.title, c.redacted_text, c.local_only, c.updated_at, ")
        sql.append("e.vec_blob, e.dim ")
        sql.append("FROM rag_embeddings e JOIN rag_chunks c ON c.chunk_key = e.chunk_key ")
        sql.append("WHERE e.model_id = ? AND e.dim = ? ")
        appendChunkFilters(sql, args, sourceTypes, includeLocalOnly, localPrivateOnly)
        val rows = store.transaction { query(sql.toString(), args) }
        val hits = ArrayList<VectorHit>()
        for (map in rows) {
            val chunk = map.toStoredChunk() ?: continue
            val blob = map["vec_blob"] as? ByteArray ?: continue
            val rowDim = map["dim"].asLongValue().toInt()
            if (rowDim != dim || blob.size != dim * 4) continue
            val vector = decodeFloat32LE(blob, dim) ?: continue
            val score = dotProduct(queryVector, vector)
            if (!score.isFinite() || score <= 0f) continue
            hits.add(VectorHit(chunk, score.toDouble()))
        }
        val candidateLimit = candidateLimit(topK)
        return hits.sortedWith(compareByDescending<VectorHit> { it.score }.thenBy { it.chunk.chunkKey })
            .take(candidateLimit)
    }

    private fun appendChunkFilters(
        sql: StringBuilder,
        args: MutableList<Any?>,
        sourceTypes: Set<RagSourceType>?,
        includeLocalOnly: Boolean,
        localPrivateOnly: Boolean = false,
    ) {
        if (!sourceTypes.isNullOrEmpty()) {
            sql.append("AND c.source_type IN (")
            sourceTypes.forEachIndexed { index, type ->
                if (index > 0) sql.append(", ")
                sql.append("?")
                args.add(type.name)
            }
            sql.append(") ")
        }
        when {
            localPrivateOnly -> sql.append("AND c.local_only = 1 ")
            !includeLocalOnly -> sql.append("AND c.local_only = 0 ")
        }
    }

    private fun degradedResult(
        lexicalHits: List<LexicalHit>,
        limit: Int,
        lexicalEngine: RagEngine,
        reason: String,
    ): RagSearchResult = RagSearchResult(
        hits = lexicalHits.take(limit).map { toRagHit(it.chunk, it.score, lexicalEngine) },
        engine = lexicalEngine,
        degradedReason = reason,
    )

    private fun toRagHit(chunk: StoredChunk, score: Double, engine: RagEngine): RagHit = RagHit(
        source = RAG_SOURCE_PHONE_MEMORY,
        sourceType = chunk.sourceType,
        docId = chunk.sourceId,
        titleOrPath = chunk.title,
        snippet = snippetOf(chunk.redactedText),
        score = score,
        engine = engine,
        chunkKey = chunk.chunkKey,
        updatedAtMs = chunk.updatedAt,
    )

    private fun snippetOf(text: String): String =
        WHITESPACE_REGEX.replace(text, " ").trim().take(SNIPPET_MAX_CHARS)

    private fun candidateLimit(topK: Int): Int =
        (topK * 3).coerceAtLeast(20).coerceAtMost(200)

    private fun sanitizeReason(reason: String): String =
        SensitiveTextRedactor.redact(reason)
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
            .take(160)

    private fun Map<String, Any?>.toStoredChunk(): StoredChunk? {
        val chunkKey = this["chunk_key"] as? String ?: return null
        val sourceType = runCatching {
            RagSourceType.valueOf(this["source_type"] as? String ?: "")
        }.getOrNull() ?: return null
        return StoredChunk(
            chunkKey = chunkKey,
            sourceType = sourceType,
            sourceId = this["source_id"] as? String ?: "",
            title = this["title"] as? String ?: "",
            redactedText = this["redacted_text"] as? String ?: "",
            localOnly = this["local_only"].asBooleanValue(),
            updatedAt = this["updated_at"].asLongValue(),
        )
    }

    private data class PendingEmbedding(
        val chunkKey: String,
        val title: String,
        val text: String,
        val contentHash: String,
        val localOnly: Boolean,
    )

    private data class StoredChunk(
        val chunkKey: String,
        val sourceType: RagSourceType,
        val sourceId: String,
        val title: String,
        val redactedText: String,
        val localOnly: Boolean,
        val updatedAt: Long = 0L,
    )

    private data class LexicalHit(val chunk: StoredChunk, val score: Double)

    private data class VectorHit(val chunk: StoredChunk, val score: Double)

    companion object {
        const val DEFAULT_SYNC_MAX_ITEMS = 64
        private const val MAX_TOP_K = 100
        private const val MAX_QUERY_TOKENS = 32
        private const val SNIPPET_MAX_CHARS = 220

        private const val CREATE_CHUNKS_TABLE =
            "CREATE TABLE IF NOT EXISTS rag_chunks (" +
                "chunk_key TEXT PRIMARY KEY, " +
                "source_type TEXT NOT NULL, " +
                "source_id TEXT NOT NULL, " +
                "chunk_index INTEGER NOT NULL, " +
                "title TEXT NOT NULL, " +
                "redacted_text TEXT NOT NULL, " +
                "cjk_tokens TEXT NOT NULL, " +
                "content_hash TEXT NOT NULL, " +
                "local_only INTEGER NOT NULL DEFAULT 0, " +
                "updated_at INTEGER NOT NULL)"

        private const val CREATE_CHUNKS_SOURCE_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_rag_chunks_source ON rag_chunks(source_type, source_id)"

        private const val CREATE_EMBEDDINGS_TABLE =
            "CREATE TABLE IF NOT EXISTS rag_embeddings (" +
                "chunk_key TEXT NOT NULL, " +
                "model_id TEXT NOT NULL, " +
                "dim INTEGER NOT NULL, " +
                "vec_blob BLOB NOT NULL, " +
                "content_hash TEXT NOT NULL, " +
                "updated_at INTEGER NOT NULL, " +
                "PRIMARY KEY (chunk_key, model_id, dim))"

        private const val FTS5_COMPILE_OPTION_SQL =
            "SELECT sqlite_compileoption_used('ENABLE_FTS5') AS fts5_enabled"
        private const val CREATE_FTS_TABLE =
            "CREATE VIRTUAL TABLE IF NOT EXISTS rag_chunks_fts USING fts5(" +
                "chunk_key UNINDEXED, title, cjk_tokens)"

        private const val UPSERT_CHUNK_SQL =
            "INSERT INTO rag_chunks(" +
                "chunk_key, source_type, source_id, chunk_index, title, redacted_text, cjk_tokens, " +
                "content_hash, local_only, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(chunk_key) DO UPDATE SET " +
                "source_type = excluded.source_type, source_id = excluded.source_id, " +
                "chunk_index = excluded.chunk_index, title = excluded.title, " +
                "redacted_text = excluded.redacted_text, cjk_tokens = excluded.cjk_tokens, " +
                "content_hash = excluded.content_hash, local_only = excluded.local_only, " +
                "updated_at = excluded.updated_at"

        private const val UPSERT_EMBEDDING_SQL =
            "INSERT INTO rag_embeddings(chunk_key, model_id, dim, vec_blob, content_hash, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(chunk_key, model_id, dim) DO UPDATE SET " +
                "vec_blob = excluded.vec_blob, content_hash = excluded.content_hash, " +
                "updated_at = excluded.updated_at"

        private const val COUNT_PENDING_LOCAL_ONLY_SQL =
            "SELECT COUNT(*) AS cnt FROM rag_chunks c " +
                "LEFT JOIN rag_embeddings e ON e.chunk_key = c.chunk_key " +
                "AND e.model_id = ? AND e.dim = ? " +
                "WHERE c.local_only = 1 AND (e.chunk_key IS NULL OR e.content_hash != c.content_hash)"

        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}

private fun escapeLike(value: String): String =
    value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

private fun sha256Hex(text: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val hex = "0123456789abcdef"
    val out = StringBuilder(bytes.size * 2)
    for (byte in bytes) {
        val value = byte.toInt() and 0xFF
        out.append(hex[value ushr 4])
        out.append(hex[value and 0x0F])
    }
    return out.toString()
}

private fun Any?.asBooleanValue(): Boolean = when (this) {
    is Boolean -> this
    is Number -> this.toLong() != 0L
    is String -> this == "1" || this.equals("true", ignoreCase = true)
    else -> false
}

private fun Any?.asLongValue(): Long = when (this) {
    is Number -> this.toLong()
    is String -> this.toLongOrNull() ?: 0L
    else -> 0L
}

private fun Any?.asDoubleValue(): Double {
    val value = when (this) {
        is Number -> this.toDouble()
        is String -> this.toDoubleOrNull() ?: return 0.0
        else -> return 0.0
    }
    return if (value.isFinite()) value else 0.0
}
