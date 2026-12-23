package org.mobileagent.v2.app.rag

import java.util.concurrent.atomic.AtomicLong
import org.mobileagent.v2.kernel.SensitiveTextRedactor

enum class MemoryRagEngineBadge(val label: String) {
    HYBRID("HYBRID"),
    FTS5("FTS5"),
    FALLBACK_LIKE("FALLBACK_LIKE"),
}

data class MemoryRagHitView(
    val sourceType: String,
    val title: String,
    val snippet: String,
    val score: Double,
)

data class MemoryRagSearchUiState(
    val submittedQuery: String = "",
    val loading: Boolean = false,
    val syncing: Boolean = false,
    val hasSearched: Boolean = false,
    val engineBadge: MemoryRagEngineBadge? = null,
    val notice: String? = null,
    val hits: List<MemoryRagHitView> = emptyList(),
    val syncStatus: String? = null,
    val errorMessage: String? = null,
)

/**
 * Pure-JVM state machine for the MemoryHub hybrid search bar.
 * Search and sync callbacks always run through [runBackground]; results are posted through
 * [postMain] and applied only when their atomic generation is still current.
 */
class MemoryRagSearchController(
    private val searchRunner: (String) -> RagSearchResult,
    private val syncRunner: () -> RagSyncSummary,
    private val runBackground: (() -> Unit) -> Unit,
    private val postMain: (() -> Unit) -> Unit,
    private val isUiAlive: () -> Boolean = { true },
    private val onStateChanged: (MemoryRagSearchUiState) -> Unit = {},
    private val topK: Int = DEFAULT_TOP_K,
) {
    private val generation = AtomicLong(0L)
    private var state = MemoryRagSearchUiState()

    val currentState: MemoryRagSearchUiState get() = state

    fun submitQuery(rawQuery: String) {
        val query = rawQuery.trim()
        if (query.isEmpty()) {
            clearQuery()
            return
        }
        val token = generation.incrementAndGet()
        update(
            state.copy(
                submittedQuery = query,
                loading = true,
                syncing = false,
                hasSearched = true,
                engineBadge = null,
                notice = null,
                hits = emptyList(),
                errorMessage = null,
            ),
        )
        val launched = runCatching {
            runBackground {
                val result = runCatching { searchRunner(query) }.getOrElse { failedSearchResult() }
                postMain {
                    if (!isUiAlive() || generation.get() != token) return@postMain
                    applySearchResult(result)
                }
            }
        }
        if (launched.isFailure) {
            postMain {
                if (!isUiAlive() || generation.get() != token) return@postMain
                applySearchResult(failedSearchResult())
            }
        }
    }

    /** Cancels in-flight searches/syncs and restores the original MemoryHub view. */
    fun clearQuery() {
        generation.incrementAndGet()
        update(MemoryRagSearchUiState())
    }

    fun syncIndex() {
        val token = generation.incrementAndGet()
        val wasLoading = state.loading
        update(
            state.copy(
                syncing = true,
                syncStatus = null,
                loading = false,
                hasSearched = if (wasLoading) false else state.hasSearched,
                engineBadge = if (wasLoading) null else state.engineBadge,
                notice = if (wasLoading) null else state.notice,
                hits = if (wasLoading) emptyList() else state.hits,
                errorMessage = if (wasLoading) null else state.errorMessage,
            ),
        )
        val launched = runCatching {
            runBackground {
                val summary = runCatching { syncRunner() }.getOrNull()
                postMain {
                    if (!isUiAlive() || generation.get() != token) return@postMain
                    val nextStatus = summary?.let(::formatSyncSummary) ?: SYNC_FAILED_STATUS
                    update(state.copy(syncing = false, syncStatus = nextStatus))
                }
            }
        }
        if (launched.isFailure) {
            postMain {
                if (!isUiAlive() || generation.get() != token) return@postMain
                update(state.copy(syncing = false, syncStatus = SYNC_FAILED_STATUS))
            }
        }
    }

    private fun applySearchResult(result: RagSearchResult) {
        val badge = badgeFor(result.engine)
        val notice = result.degradedReason?.takeIf(String::isNotBlank)?.let { degradedNotice(badge, it) }
        val error = if (result.degradedReason == "search_failed") SEARCH_FAILED_MESSAGE else null
        val hits = dedupeHits(result.hits)
            .take(topK.coerceIn(0, MAX_TOP_K))
            .map(::toHitView)
        update(
            state.copy(
                loading = false,
                hasSearched = true,
                engineBadge = badge,
                notice = notice,
                hits = hits,
                errorMessage = error,
            ),
        )
    }

    private fun update(next: MemoryRagSearchUiState) {
        state = next
        onStateChanged(next)
    }

    private fun failedSearchResult() =
        RagSearchResult(emptyList(), RagEngine.FTS5, "search_failed")

    private fun dedupeHits(hits: List<RagHit>): List<RagHit> {
        val seen = HashSet<String>()
        val unique = ArrayList<RagHit>(hits.size)
        for (hit in hits) {
            val key = if (hit.docId.isNotBlank()) {
                "${hit.sourceType.name}:${hit.docId}"
            } else {
                hit.chunkKey.ifBlank { "${hit.sourceType.name}:${hit.titleOrPath}" }
            }
            if (seen.add(key)) unique += hit
        }
        return unique
    }

    private fun toHitView(hit: RagHit): MemoryRagHitView = MemoryRagHitView(
        sourceType = hit.sourceType.name,
        title = SensitiveTextRedactor.redact(hit.titleOrPath).take(MAX_TITLE_CHARS),
        snippet = SensitiveTextRedactor.redact(hit.snippet).take(MAX_SNIPPET_CHARS),
        score = if (hit.score.isFinite()) hit.score else 0.0,
    )

    companion object {
        const val DEFAULT_TOP_K = 5
        const val MAX_TOP_K = 5
        const val MAX_TITLE_CHARS = 120
        const val MAX_SNIPPET_CHARS = 240
        const val SYNC_FAILED_STATUS = "索引同步失败，请稍后重试"
        const val SEARCH_FAILED_MESSAGE = "检索暂时不可用，请稍后重试"

        fun badgeFor(engine: RagEngine): MemoryRagEngineBadge = when (engine) {
            RagEngine.HYBRID, RagEngine.VECTOR -> MemoryRagEngineBadge.HYBRID
            RagEngine.FTS5 -> MemoryRagEngineBadge.FTS5
            RagEngine.FALLBACK_LIKE -> MemoryRagEngineBadge.FALLBACK_LIKE
        }

        fun degradedNotice(badge: MemoryRagEngineBadge, reason: String): String {
            val local = if (badge == MemoryRagEngineBadge.FALLBACK_LIKE) "兼容关键词" else "本地 FTS5"
            return when {
                reason.startsWith("provider_failed:") && reason.contains("timeout") ->
                    "向量检索超时，当前使用$local 检索"
                reason == "query_tainted_blocked" ->
                    "查询含敏感信息，已阻止外发；当前使用$local 检索"
                reason == "no_provider" ->
                    "当前使用$local 检索（未启用语义向量）"
                reason == "provider_unavailable:api_key_missing" ->
                    "未配置 Embedding Key，当前使用$local 检索"
                reason == "provider_unavailable:disabled" ->
                    "未启用语义向量检索，当前使用$local 检索"
                reason.startsWith("provider_unavailable:") ->
                    "Embedding 配置不可用，当前使用$local 检索"
                reason.startsWith("provider_failed:") ->
                    "远程向量检索失败，当前使用$local 检索"
                reason == "no_vector_candidates" ->
                    "尚无向量命中，当前使用$local 检索"
                reason == "invalid_query_vector" ->
                    "向量结果无效，当前使用$local 检索"
                else -> "当前使用$local 检索"
            }
        }

        fun formatSyncSummary(summary: RagSyncSummary): String {
            val counts = buildString {
                append("索引已同步：共 ").append(summary.totalChunks).append(" 块")
                append(" · 写入 ").append(summary.writtenChunks)
                append(" · 跳过 ").append(summary.skippedUnchangedChunks)
                append(" · 向量补齐 ").append(summary.embeddedCount)
                if (summary.failed > 0) append(" · 失败 ").append(summary.failed)
                if (summary.removedStaleSources > 0) append(" · 清理 ").append(summary.removedStaleSources)
            }
            val degraded = syncDegradedLabel(summary) ?: return counts
            return "$counts · $degraded"
        }

        private fun syncDegradedLabel(summary: RagSyncSummary): String? {
            val code = summary.degradedReason
                ?: summary.unavailableReason
                ?: summary.failedReason
                ?: return null
            return when (code) {
                "source_partial" -> "降级：部分来源暂不可读"
                "chunking_failed" -> "降级：分块失败"
                "upsert_failed" -> "降级：索引写入失败"
                "embedding_sync_failed", "sync_exception" -> "降级：向量同步失败"
                "sync_failed" -> "降级：同步失败"
                "disabled", "base_url_missing", "model_missing",
                "invalid_provider", "api_key_missing", "insecure_http_endpoint",
                -> "降级：未启用或配置不完整"
                "timeout" -> "降级：向量服务超时"
                "invalid_base_url", "unsupported_scheme" -> "降级：地址配置无效"
                "network_error", "request_failed" -> "降级：向量服务不可用"
                else -> if (code.startsWith("http_")) "降级：向量服务返回错误" else "降级"
            }
        }
    }
}
