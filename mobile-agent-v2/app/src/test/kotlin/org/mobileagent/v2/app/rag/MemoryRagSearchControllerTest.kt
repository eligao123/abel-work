package org.mobileagent.v2.app.rag

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MemoryRagSearchControllerTest {
    private fun hit(
        docId: String,
        title: String = docId,
        snippet: String = "片段",
        score: Double = 0.5,
        sourceType: RagSourceType = RagSourceType.LESSON,
        engine: RagEngine = RagEngine.FTS5,
        chunkKey: String = "chunk-$docId",
    ) = RagHit(
        sourceType = sourceType,
        docId = docId,
        titleOrPath = title,
        snippet = snippet,
        score = score,
        engine = engine,
        chunkKey = chunkKey,
    )

    private fun success(query: String, engine: RagEngine = RagEngine.FTS5) = RagSearchResult(
        hits = listOf(hit(docId = "doc-$query", title = query, engine = engine)),
        engine = engine,
        degradedReason = null,
    )

    private fun controller(
        queued: MutableList<() -> Unit>,
        search: (String) -> RagSearchResult = { success(it) },
        sync: () -> RagSyncSummary = { RagSyncSummary() },
        alive: () -> Boolean = { true },
    ) = MemoryRagSearchController(
        searchRunner = search,
        syncRunner = sync,
        runBackground = { task -> queued += task },
        postMain = { task -> task() },
        isUiAlive = alive,
    )

    @Test
    fun `blank query resets state and never invokes search runner`() {
        var searchCalls = 0
        val queued = mutableListOf<() -> Unit>()
        val controller = controller(queued = queued, search = {
            searchCalls += 1
            success(it)
        })

        controller.submitQuery("   ")

        assertEquals(0, searchCalls)
        assertTrue(queued.isEmpty())
        assertEquals(MemoryRagSearchUiState(), controller.currentState)
        assertFalse(controller.currentState.hasSearched)
        assertFalse(controller.currentState.loading)
        assertNull(controller.currentState.engineBadge)
    }

    @Test
    fun `late response from an older query is discarded by generation`() {
        val queued = mutableListOf<() -> Unit>()
        val controller = controller(queued = queued)

        controller.submitQuery("旧查询")
        controller.submitQuery("新查询")
        assertEquals(2, queued.size)
        assertTrue(controller.currentState.loading)

        queued[1]()
        assertEquals("新查询", controller.currentState.submittedQuery)
        assertFalse(controller.currentState.loading)
        assertEquals(listOf("新查询"), controller.currentState.hits.map { it.title })

        queued[0]()
        assertEquals("新查询", controller.currentState.submittedQuery)
        assertEquals(listOf("新查询"), controller.currentState.hits.map { it.title })
        assertEquals(MemoryRagEngineBadge.FTS5, controller.currentState.engineBadge)
    }

    @Test
    fun `clear cancels in flight search and restores the original hub state`() {
        val queued = mutableListOf<() -> Unit>()
        val controller = controller(queued = queued)

        controller.submitQuery("待取消")
        assertEquals(1, queued.size)
        controller.clearQuery()
        queued[0]()

        assertEquals(MemoryRagSearchUiState(), controller.currentState)
        assertTrue(controller.currentState.hits.isEmpty())
        assertFalse(controller.currentState.loading)
        assertNull(controller.currentState.engineBadge)
        assertNull(controller.currentState.notice)
    }

    @Test
    fun `hybrid and fallback degraded results expose badges and deduped hits`() {
        val queued = mutableListOf<() -> Unit>()
        val controller = controller(
            queued = queued,
            search = {
                RagSearchResult(
                    hits = listOf(
                        hit(docId = "same", title = "合并命中", chunkKey = "k1"),
                        hit(docId = "same", title = "重复块", chunkKey = "k2"),
                        hit(docId = "other", title = "另一条", sourceType = RagSourceType.CHAT, chunkKey = "k3"),
                    ),
                    engine = RagEngine.HYBRID,
                    degradedReason = null,
                )
            },
        )
        controller.submitQuery("检索")
        queued.removeAt(0)()

        assertEquals(MemoryRagEngineBadge.HYBRID, controller.currentState.engineBadge)
        assertEquals(listOf("合并命中", "另一条"), controller.currentState.hits.map { it.title })
        assertNull(controller.currentState.notice)

        val fallbackQueued = mutableListOf<() -> Unit>()
        val fallback = controller(
            queued = fallbackQueued,
            search = {
                RagSearchResult(
                    hits = emptyList(),
                    engine = RagEngine.FALLBACK_LIKE,
                    degradedReason = "provider_failed:timeout",
                )
            },
        )
        fallback.submitQuery("检索")
        fallbackQueued.removeAt(0)()

        assertEquals(MemoryRagEngineBadge.FALLBACK_LIKE, fallback.currentState.engineBadge)
        assertTrue(fallback.currentState.notice.orEmpty().contains("超时"))
        assertTrue(fallback.currentState.notice.orEmpty().contains("兼容关键词"))
    }

    @Test
    fun `missing key and provider failure stay on FTS5 and never leak the key`() {
        val secretKey = "unit-test-secret-value-98765"
        val queued = mutableListOf<() -> Unit>()
        val noKey = controller(
            queued = queued,
            search = {
                RagSearchResult(
                    hits = listOf(hit(docId = "local-hit", engine = RagEngine.FTS5)),
                    engine = RagEngine.FTS5,
                    degradedReason = "provider_unavailable:api_key_missing",
                )
            },
        )
        noKey.submitQuery("本地检索")
        queued.removeAt(0)()
        assertEquals(MemoryRagEngineBadge.FTS5, noKey.currentState.engineBadge)
        assertTrue(noKey.currentState.notice.orEmpty().contains("FTS5"))
        assertTrue(noKey.currentState.notice.orEmpty().contains("未配置"))
        assertEquals(1, noKey.currentState.hits.size)
        assertFalse(noKey.currentState.toString().contains(secretKey))

        val failedQueued = mutableListOf<() -> Unit>()
        val failed = controller(
            queued = failedQueued,
            search = { throw IllegalStateException("provider rejected key $secretKey") },
        )
        failed.submitQuery("失败检索")
        failedQueued.removeAt(0)()
        val state = failed.currentState
        assertEquals(MemoryRagEngineBadge.FTS5, state.engineBadge)
        assertTrue(state.notice.orEmpty().contains("FTS5"))
        assertEquals(MemoryRagSearchController.SEARCH_FAILED_MESSAGE, state.errorMessage)
        assertFalse(state.notice.orEmpty().contains(secretKey))
        assertFalse(state.errorMessage.orEmpty().contains(secretKey))
        assertFalse(state.toString().contains(secretKey))
    }

    @Test
    fun `sync summary reports chunk, skip and embedding counts and stale sync is dropped`() {
        val queued = mutableListOf<() -> Unit>()
        val controller = controller(
            queued = queued,
            sync = {
                RagSyncSummary(
                    sourceChunkCounts = mapOf(RagSourceType.LESSON to 5),
                    upsertStats = RagUpsertStats(total = 5, written = 2, skippedUnchanged = 3, taintedFlaggedLocalOnly = 0),
                    embeddingStats = EmbeddingSyncStats(
                        candidates = 2,
                        embedded = 1,
                        skippedLocalOnly = 1,
                        skippedTainted = 0,
                        unavailableReason = "api_key_missing",
                    ),
                    removedStaleSources = 1,
                    durationMs = 12L,
                )
            },
        )

        controller.syncIndex()
        assertTrue(controller.currentState.syncing)
        assertEquals(1, queued.size)
        queued.removeAt(0)()

        val state = controller.currentState
        assertFalse(state.syncing)
        assertTrue(state.syncStatus.orEmpty().contains("共 5 块"))
        assertTrue(state.syncStatus.orEmpty().contains("跳过 3"))
        assertTrue(state.syncStatus.orEmpty().contains("向量补齐 1"))
        assertTrue(state.syncStatus.orEmpty().contains("降级"))
        assertTrue(state.syncStatus.orEmpty().contains("清理 1"))

        controller.syncIndex()
        assertEquals(1, queued.size)
        controller.clearQuery()
        queued.removeAt(0)()
        assertEquals(MemoryRagSearchUiState(), controller.currentState)
    }

    @Test
    fun `superseding search and sync never leave a stuck busy state`() {
        val queued = mutableListOf<() -> Unit>()
        val first = controller(queued = queued)

        first.syncIndex()
        assertTrue(first.currentState.syncing)
        first.submitQuery("新查询")
        assertFalse(first.currentState.syncing)
        assertTrue(first.currentState.loading)
        assertEquals(2, queued.size)

        queued[0]()
        assertTrue(first.currentState.loading)
        queued[1]()
        assertFalse(first.currentState.loading)
        assertEquals(listOf("新查询"), first.currentState.hits.map { it.title })
        assertNull(first.currentState.syncStatus)

        val secondQueue = mutableListOf<() -> Unit>()
        val second = controller(
            queued = secondQueue,
            sync = { RagSyncSummary(upsertStats = RagUpsertStats(1, 1, 0, 0)) },
        )
        second.submitQuery("被同步取消")
        second.syncIndex()
        assertFalse(second.currentState.loading)
        assertTrue(second.currentState.syncing)
        assertEquals(2, secondQueue.size)

        secondQueue[0]()
        assertTrue(second.currentState.syncing)
        secondQueue[1]()
        assertFalse(second.currentState.syncing)
        assertTrue(second.currentState.syncStatus.orEmpty().contains("共 1 块"))
    }

    @Test
    fun `sync exception is mapped to a safe message without raw details`() {
        val secretKey = "unit-test-secret-value-98765"
        val queued = mutableListOf<() -> Unit>()
        val controller = controller(
            queued = queued,
            sync = { throw IllegalStateException("sync failed with $secretKey") },
        )

        controller.syncIndex()
        queued.removeAt(0)()

        assertEquals(MemoryRagSearchController.SYNC_FAILED_STATUS, controller.currentState.syncStatus)
        assertFalse(controller.currentState.syncStatus.orEmpty().contains(secretKey))
        assertFalse(controller.currentState.toString().contains(secretKey))
    }
}
