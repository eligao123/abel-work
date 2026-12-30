package org.mobileagent.v2.app.rag

const val RAG_SOURCE_PHONE_MEMORY = "phone_memory"
const val RAG_SOURCE_HOST_LOCAL_RAG = "host_local_rag"

enum class RagSourceType {
    LESSON,
    WORKSTREAM,
    SOUL,
    CHAT,
    VARIANT_NOTE,
    KB,
}

enum class RagEngine {
    HYBRID,
    FTS5,
    VECTOR,
    FALLBACK_LIKE,
}

data class RagChunk(
    val chunkKey: String,
    val sourceType: RagSourceType,
    val sourceId: String,
    val title: String,
    val text: String,
    val chunkIndex: Int = 0,
    val localOnly: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
)

data class RagHit(
    val source: String = RAG_SOURCE_PHONE_MEMORY,
    val sourceType: RagSourceType,
    val docId: String,
    val titleOrPath: String,
    val snippet: String,
    val score: Double,
    val engine: RagEngine,
    val chunkKey: String = docId,
    val updatedAtMs: Long = 0L,
) {
    companion object {
        const val SOURCE_PHONE_MEMORY = RAG_SOURCE_PHONE_MEMORY
        const val SOURCE_HOST_LOCAL_RAG = RAG_SOURCE_HOST_LOCAL_RAG
    }
}

data class RagSearchResult(
    val hits: List<RagHit>,
    val engine: RagEngine,
    val degradedReason: String? = null,
)

data class RagUpsertStats(
    val total: Int,
    val written: Int,
    val skippedUnchanged: Int,
    val taintedFlaggedLocalOnly: Int,
)

data class EmbeddingSyncStats(
    val candidates: Int,
    val embedded: Int,
    val skippedLocalOnly: Int,
    val skippedTainted: Int,
    val failed: Int = 0,
    val unavailableReason: String? = null,
    val failedReason: String? = null,
) {
    val hasFailure: Boolean
        get() = unavailableReason != null || failedReason != null
}
