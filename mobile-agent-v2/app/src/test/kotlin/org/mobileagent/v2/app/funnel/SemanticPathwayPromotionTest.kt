package org.mobileagent.v2.app.funnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
import org.mobileagent.v2.app.world.SqliteMicroWorldModel
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.ActionKind

class SemanticPathwayPromotionTest {
    private val anchor = PathwayAnchorSignature(
        semanticRole = "button",
        sanitizedLabel = "立即查看",
        clickable = true,
        viewportBucketX = 500,
        viewportBucketY = 500,
    )
    private val tokens = setOf("button|c|2|2|立即查看", "button|c|0|0|首页")
    private val hashA = "a".repeat(32)
    private val hashB = "b".repeat(32)

    @Test
    fun semanticAnchorHashMismatchNeverHitsPromoted() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = SemanticPathwayStore(sqlite) { 1_700_000_000_000L }
            var promotedId = ""
            for (idx in 1..3) {
                val edge = store.recordCleanObservation(
                    sessionId = "s-$idx",
                    packageName = "com.example.shop",
                    fromSurfaceFp = "fp-a-$idx",
                    subgoalTag = "OPEN_PRODUCT",
                    actionType = ActionKind.TAP,
                    anchor = anchor,
                    expectedNextFp = "fp-next-$idx",
                    fromSkeletonFp = "sk-list",
                    expectedNextSkeletonFp = "sk-detail",
                    anchorTokens = tokens,
                    fromSemanticAnchorHash = hashA,
                )
                assertEquals(idx, edge.cleanStreak)
                promotedId = edge.pathwayId
            }
            assertEquals(PathwayStatus.PROMOTED, store.getById(promotedId)?.status)

            // Matching semantic anchor hits L1.
            assertEquals(
                1,
                store.findPromoted(
                    "com.example.shop", "fp-a-3", "sk-list", tokens, 0L, hashA,
                ).size,
            )
            // Exact fp but different semantic anchor -> must NOT hit L1.
            assertTrue(
                store.findPromoted(
                    "com.example.shop", "fp-a-3", "sk-list", tokens, 0L, hashB,
                ).isEmpty(),
            )
            // Skeleton fallback with different semantic anchor -> must NOT hit L1.
            assertTrue(
                store.findPromoted(
                    "com.example.shop", "fp-brand-new", "sk-list", tokens, 0L, hashB,
                ).isEmpty(),
            )
            // Candidate/promoted lookup shares the same semantic fork guard.
            assertTrue(
                store.findCandidatesAndPromoted(
                    "com.example.shop", "fp-brand-new", "sk-list", tokens, 0L, hashB,
                ).isEmpty(),
            )
            // A mismatched semantic anchor never counts as WEAK_MATCH (both sides are known).
            assertEquals(0L, store.weakMatchCount)
        }
    }

    @Test
    fun crossSemanticForkStreakDoesNotMergeOrPromote() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = SemanticPathwayStore(sqlite) { 1_700_000_000_000L }
            val firstB = store.recordCleanObservation(
                sessionId = "s-b-1",
                packageName = "com.example.shop",
                fromSurfaceFp = "fp-fork-shared",
                subgoalTag = "OPEN_PRODUCT",
                actionType = ActionKind.TAP,
                anchor = anchor,
                expectedNextFp = "fp-next-b-1",
                fromSkeletonFp = "sk-list",
                expectedNextSkeletonFp = "sk-detail",
                anchorTokens = tokens,
                fromSemanticAnchorHash = hashB,
            )
            assertEquals(PathwayStatus.CANDIDATE, firstB.status)
            assertEquals(1, firstB.cleanStreak)

            // Same fingerprint + skeleton + tokens, but a different semantic anchor: fresh streak, no merge.
            val firstA = store.recordCleanObservation(
                sessionId = "s-a-1",
                packageName = "com.example.shop",
                fromSurfaceFp = "fp-fork-shared",
                subgoalTag = "OPEN_PRODUCT",
                actionType = ActionKind.TAP,
                anchor = anchor,
                expectedNextFp = "fp-next-a-1",
                fromSkeletonFp = "sk-list",
                expectedNextSkeletonFp = "sk-detail",
                anchorTokens = tokens,
                fromSemanticAnchorHash = hashA,
            )
            assertEquals(PathwayStatus.CANDIDATE, firstA.status)
            assertEquals(1, firstA.cleanStreak)
            assertNotEquals(firstB.pathwayId, firstA.pathwayId)

            // Only A accumulates across sessions and reaches PROMOTED.
            val secondA = store.recordCleanObservation(
                sessionId = "s-a-2",
                packageName = "com.example.shop",
                fromSurfaceFp = "fp-a-2",
                subgoalTag = "OPEN_PRODUCT",
                actionType = ActionKind.TAP,
                anchor = anchor,
                expectedNextFp = "fp-next-a-2",
                fromSkeletonFp = "sk-list",
                expectedNextSkeletonFp = "sk-detail",
                anchorTokens = tokens,
                fromSemanticAnchorHash = hashA,
            )
            assertEquals(2, secondA.cleanStreak)
            assertEquals(PathwayStatus.CANDIDATE, secondA.status)
            val thirdA = store.recordCleanObservation(
                sessionId = "s-a-3",
                packageName = "com.example.shop",
                fromSurfaceFp = "fp-a-3",
                subgoalTag = "OPEN_PRODUCT",
                actionType = ActionKind.TAP,
                anchor = anchor,
                expectedNextFp = "fp-next-a-3",
                fromSkeletonFp = "sk-list",
                expectedNextSkeletonFp = "sk-detail",
                anchorTokens = tokens,
                fromSemanticAnchorHash = hashA,
            )
            assertEquals(3, thirdA.cleanStreak)
            assertEquals(PathwayStatus.PROMOTED, thirdA.status)
            assertEquals(firstA.pathwayId, thirdA.pathwayId)

            // B stayed isolated at streak 1 / CANDIDATE.
            val stillB = store.getById(firstB.pathwayId)!!
            assertEquals(PathwayStatus.CANDIDATE, stillB.status)
            assertEquals(1, stillB.cleanStreak)
            assertEquals(1, store.findPromoted("com.example.shop", "fp-a-3", "sk-list", tokens, 0L, hashA).size)
            assertTrue(store.findPromoted("com.example.shop", "fp-fork-shared", "sk-list", tokens, 0L, hashB).isEmpty())
        }
    }

    @Test
    fun legacyBlankSemanticAnchorFallsBackAsWeakMatchAndCounts() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = SemanticPathwayStore(sqlite) { 1_700_000_000_000L }
            val events = mutableListOf<WeakMatchRecord>()
            store.onWeakMatch = { events += it }

            for (idx in 1..3) {
                store.recordCleanObservation(
                    sessionId = "legacy-$idx",
                    packageName = "com.example.legacy",
                    fromSurfaceFp = "fp-legacy-$idx",
                    subgoalTag = "OPEN_PRODUCT",
                    actionType = ActionKind.TAP,
                    anchor = anchor,
                    expectedNextFp = "fp-next-$idx",
                    fromSkeletonFp = "sk-legacy",
                    expectedNextSkeletonFp = "sk-next",
                    anchorTokens = tokens,
                )
            }
            assertEquals(0L, store.weakMatchCount)

            // Query with non-blank semantic anchor still falls back to the historical blank row.
            val weakExact = store.findPromoted(
                "com.example.legacy", "fp-legacy-3", "sk-legacy", tokens, 0L, hashA,
            )
            assertEquals(1, weakExact.size)
            assertEquals("", weakExact.single().fromSemanticAnchorHash)
            assertEquals(1L, store.weakMatchCount)
            assertEquals(1, events.size)
            assertEquals("WEAK_MATCH", events.single().reason)
            assertEquals("EXACT_FP", events.single().matchSource)
            assertEquals(hashA, events.single().querySemanticAnchorHash)
            assertEquals("", events.single().edgeSemanticAnchorHash)

            // Legacy caller with blank query anchor also degrades to weak skeleton fallback and is counted.
            val weakLegacy = store.findPromoted("com.example.legacy", "fp-brand-new", "sk-legacy", tokens)
            assertEquals(1, weakLegacy.size)
            assertEquals(2L, store.weakMatchCount)
            assertEquals("SKELETON_FALLBACK", events.last().matchSource)
            assertEquals("", events.last().querySemanticAnchorHash)
        }
    }

    @Test
    fun sqliteMicroWorldModelIsolatesTransitionsBySemanticAnchorAndMigratesIdempotently() {
        val now = 1_700_000_000_000L
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val model = SqliteMicroWorldModel(sqlite) { now }
            val nextA = "next-sk-a"
            val nextB = "next-sk-b"
            val destA = "dest-$hashA"
            val destB = "dest-$hashB"
            repeat(3) {
                model.recordDecision(
                    CasDecisionTriple(
                        stateHash = "sk-list",
                        userAction = "查看商品",
                        deltaNextStateHash = nextA,
                        timestampMs = now,
                        appVersionCode = 0L,
                        surfaceChanged = true,
                    ),
                    fromSemanticAnchorHash = hashA,
                    toSemanticAnchorHash = destA,
                )
                model.recordDecision(
                    CasDecisionTriple(
                        stateHash = "sk-list",
                        userAction = "查看商品",
                        deltaNextStateHash = nextB,
                        timestampMs = now,
                        appVersionCode = 0L,
                        surfaceChanged = true,
                    ),
                    fromSemanticAnchorHash = hashB,
                    toSemanticAnchorHash = destB,
                )
            }
            val rows = sqlite.transaction {
                query("SELECT * FROM ${SqliteMicroWorldModel.TABLE_EDGES} ORDER BY from_semantic_anchor_hash")
            }
            assertEquals(2, rows.size)
            assertEquals(hashA, rows[0]["from_semantic_anchor_hash"])
            assertEquals(nextA, rows[0]["next_state_hash"])
            assertEquals(destA, rows[0]["to_semantic_anchor_hash"])
            assertEquals(hashB, rows[1]["from_semantic_anchor_hash"])
            assertEquals(nextB, rows[1]["next_state_hash"])
            assertEquals(destB, rows[1]["to_semantic_anchor_hash"])

            // Same next skeleton but mismatched destination semantic anchor => surprise 1.0.
            val forkSurprise = model.advise(
                stateHash = nextA,
                candidateOptions = listOf("查看商品", "返回"),
                lastStateHash = "sk-list",
                lastAction = "查看商品",
                appVersionCode = 0L,
                semanticAnchorHash = destB,
                lastSemanticAnchorHash = hashA,
            )
            assertEquals(1f, forkSurprise.surpriseScore)
            // Matching destination anchor on the same transition => no surprise.
            val sameAnchor = model.advise(
                stateHash = nextA,
                candidateOptions = listOf("查看商品", "返回"),
                lastStateHash = "sk-list",
                lastAction = "查看商品",
                appVersionCode = 0L,
                semanticAnchorHash = destA,
                lastSemanticAnchorHash = hashA,
            )
            assertEquals(0f, sameAnchor.surpriseScore)
            // Different source semantic anchor selects the B transition (destined for nextB).
            val wrongSource = model.advise(
                stateHash = nextA,
                candidateOptions = listOf("查看商品", "返回"),
                lastStateHash = "sk-list",
                lastAction = "查看商品",
                appVersionCode = 0L,
                semanticAnchorHash = destA,
                lastSemanticAnchorHash = hashB,
            )
            assertEquals(1f, wrongSource.surpriseScore)
        }
    }

    @Test
    fun legacyWorldModelTableMigratesColumnsAndPrimaryKeyIdempotently() {
        val now = 1_700_000_000_000L
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            sqlite.transaction {
                execute(
                    """CREATE TABLE ${SqliteMicroWorldModel.TABLE_EDGES} (
                        state_hash TEXT NOT NULL,
                        action_key TEXT NOT NULL,
                        next_state_hash TEXT NOT NULL,
                        app_version_code INTEGER NOT NULL,
                        ewma_weight REAL NOT NULL DEFAULT 0,
                        no_change_weight REAL NOT NULL DEFAULT 0,
                        highest_risk TEXT NOT NULL DEFAULT 'LOW',
                        updated_at_ms INTEGER NOT NULL,
                        PRIMARY KEY (state_hash, action_key, next_state_hash, app_version_code)
                    )""".trimIndent(),
                )
                execute(
                    "INSERT INTO ${SqliteMicroWorldModel.TABLE_EDGES} VALUES(?,?,?,?,?,?,?,?)",
                    listOf("legacy-state", "打开", "legacy-next", 0L, 3.0, 0.0, "LOW", now),
                )
            }
            val model = SqliteMicroWorldModel(sqlite) { now }
            // First call triggers lazy schema + PRAGMA table_info migration.
            assertTrue(model.advise("legacy-state", listOf("打开", "返回")).isDeterministicSkip)

            val columns = sqlite.transaction {
                query("PRAGMA table_info(${SqliteMicroWorldModel.TABLE_EDGES})")
            }
            val names = columns.mapNotNull { it["name"]?.toString() }
            assertTrue("from_semantic_anchor_hash" in names)
            assertTrue("to_semantic_anchor_hash" in names)
            val pkNames = columns
                .filter { ((it["pk"] as? Number)?.toInt() ?: 0) > 0 }
                .sortedBy { (it["pk"] as? Number)?.toInt() ?: 0 }
                .mapNotNull { it["name"]?.toString() }
            assertEquals(
                listOf(
                    "state_hash", "from_semantic_anchor_hash", "action_key",
                    "next_state_hash", "to_semantic_anchor_hash", "app_version_code",
                ),
                pkNames,
            )
            val migratedRow = sqlite.transaction {
                query(
                    "SELECT * FROM ${SqliteMicroWorldModel.TABLE_EDGES} WHERE state_hash=?",
                    listOf("legacy-state"),
                ).single()
            }
            assertEquals("", migratedRow["from_semantic_anchor_hash"])
            assertEquals("", migratedRow["to_semantic_anchor_hash"])
            assertEquals(3.0, (migratedRow["ewma_weight"] as Number).toDouble(), 1e-6)

            // Re-instantiating runs the PRAGMA migration idempotently: row preserved, legacy blank anchor matches.
            val reopened = SqliteMicroWorldModel(sqlite) { now }
            assertTrue(reopened.advise("legacy-state", listOf("打开", "返回")).isDeterministicSkip)
            assertTrue(
                reopened.advise(
                    stateHash = "legacy-state",
                    candidateOptions = listOf("打开", "返回"),
                    lastStateHash = null,
                    lastAction = null,
                    appVersionCode = 0L,
                    semanticAnchorHash = "any-new-anchor",
                ).isDeterministicSkip,
            )
            assertEquals(1L, countRows(sqlite, SqliteMicroWorldModel.TABLE_EDGES))

            // New semantic-anchor rows coexist as distinct transition keys on the migrated table.
            reopened.recordDecision(
                CasDecisionTriple(
                    stateHash = "legacy-state",
                    userAction = "打开",
                    deltaNextStateHash = "new-next",
                    timestampMs = now,
                    appVersionCode = 0L,
                    surfaceChanged = true,
                ),
                fromSemanticAnchorHash = hashA,
                toSemanticAnchorHash = hashB,
            )
            assertEquals(2L, countRows(sqlite, SqliteMicroWorldModel.TABLE_EDGES))
        }
    }

    private fun countRows(sqlite: JdbcSqliteStore, table: String): Long =
        sqlite.transaction {
            (query("SELECT COUNT(*) AS cnt FROM $table").single()["cnt"] as Number).toLong()
        }
}