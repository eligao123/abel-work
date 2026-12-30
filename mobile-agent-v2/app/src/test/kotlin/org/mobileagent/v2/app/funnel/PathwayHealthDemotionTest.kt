package org.mobileagent.v2.app.funnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.ActionKind

class PathwayHealthDemotionTest {
    private val anchor = PathwayAnchorSignature(
        semanticRole = "button",
        sanitizedLabel = "立即查看",
        clickable = true,
        viewportBucketX = 500,
        viewportBucketY = 500,
    )
    private val tokens = setOf("button|c|1|1|立即查看")
    private val pageHash = "c".repeat(32)

    private fun seedPromoted(
        store: SemanticPathwayStore,
        pkg: String = "com.example.shop",
        fp: String = "fp-health",
    ): SemanticPathwayEdge {
        var last: SemanticPathwayEdge? = null
        for (idx in 1..3) {
            last = store.recordCleanObservation(
                sessionId = "$pkg-s-$idx",
                packageName = pkg,
                fromSurfaceFp = "$fp-$idx",
                subgoalTag = "OPEN_ITEM",
                actionType = ActionKind.TAP,
                anchor = anchor,
                expectedNextFp = "fp-next-$idx",
                fromSkeletonFp = "sk-health",
                expectedNextSkeletonFp = "sk-next",
                anchorTokens = tokens,
                fromSemanticAnchorHash = pageHash,
            )
        }
        val edge = last!!
        assertEquals(3, edge.cleanStreak)
        assertEquals(PathwayStatus.PROMOTED, edge.status)
        assertEquals(1, store.findPromoted(pkg, "$fp-3", "sk-health", tokens, 0L, pageHash).size)
        return edge
    }

    @Test
    fun fiveHitsWithThreeFailuresAndLowSuccessRateAutoDemotes() {
        var now = 1_700_000_000_000L
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = SemanticPathwayStore(sqlite) { now }
            val edge = seedPromoted(store)
            assertEquals(PathwayHealthMetrics(), store.getHealthMetrics(edge.pathwayId))
            assertEquals(1.0, store.getHealthMetrics(edge.pathwayId)!!.successRate)

            // fail, success, fail, success, fail => successRate 2/5 = 0.4; consecutiveFailures never reaches 3.
            val outcomes = listOf(false, true, false, true, false)
            var latest: SemanticPathwayEdge? = null
            outcomes.forEachIndexed { index, succeeded ->
                now += 1_000L
                latest = store.recordExecutionOutcome(
                    pathwayId = edge.pathwayId,
                    succeeded = succeeded,
                    drifted = !succeeded && index == 0,
                )
                val health = latest!!.health
                assertEquals(index + 1, health.hitCount)
                if (index < 4) {
                    assertEquals(PathwayStatus.PROMOTED, latest!!.status)
                    assertEquals(
                        1,
                        store.findPromoted("com.example.shop", "fp-health-3", "sk-health", tokens, 0L, pageHash).size,
                    )
                }
            }
            val metrics = store.getHealthMetrics(edge.pathwayId)!!
            assertEquals(5, metrics.hitCount)
            assertEquals(2, metrics.successCount)
            assertEquals(1, metrics.consecutiveFailures)
            assertEquals(0.4, metrics.successRate, 1e-9)
            assertEquals(1_700_000_001_000L, metrics.lastDriftTimeMs)
            assertEquals(PathwayStatus.DEMOTED, latest!!.status)
            assertEquals(0, latest!!.cleanStreak)
            assertTrue(
                store.findPromoted("com.example.shop", "fp-health-3", "sk-health", tokens, 0L, pageHash).isEmpty(),
            )
            assertTrue(
                store.findCandidatesAndPromoted(
                    "com.example.shop", "fp-health-3", "sk-health", tokens, 0L, pageHash,
                ).isEmpty(),
            )
            assertEquals(PathwayStatus.DEMOTED, store.getById(edge.pathwayId)?.status)
            assertEquals(1, store.stats().demotedEdges)
        }
    }

    @Test
    fun threeConsecutiveFailuresAutoDemote() {
        var now = 1_700_000_000_000L
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = SemanticPathwayStore(sqlite) { now }
            val edge = seedPromoted(store, pkg = "com.example.three", fp = "fp-three")
            repeat(2) { step ->
                now += 1_000L
                val updated = store.recordExecutionOutcome(edge.pathwayId, succeeded = false)
                assertEquals(PathwayStatus.PROMOTED, updated?.status)
                assertEquals(step + 1, updated?.health?.consecutiveFailures)
                assertEquals(
                    1,
                    store.findPromoted("com.example.three", "fp-three-3", "sk-health", tokens, 0L, pageHash).size,
                )
            }
            now += 1_000L
            val demoted = store.recordExecutionOutcome(edge.pathwayId, succeeded = false, drifted = true)
            assertEquals(PathwayStatus.DEMOTED, demoted?.status)
            assertEquals(3, demoted?.health?.consecutiveFailures)
            assertEquals(now, demoted?.health?.lastDriftTimeMs)
            assertEquals(0, demoted?.cleanStreak)
            assertTrue(
                store.findPromoted("com.example.three", "fp-three-3", "sk-health", tokens, 0L, pageHash).isEmpty(),
            )
        }
    }

    @Test
    fun successResetsConsecutiveFailuresAndDriftUpdatesTimestampAndLegacySignalsStayLinked() {
        var now = 1_000L
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = SemanticPathwayStore(sqlite) { now }
            val edge = seedPromoted(store, pkg = "com.example.timeline", fp = "fp-timeline")

            now = 2_000L
            val f1 = store.recordExecutionOutcome(edge.pathwayId, succeeded = false, drifted = true)!!
            assertEquals(1, f1.health.hitCount)
            assertEquals(0, f1.health.successCount)
            assertEquals(1, f1.health.consecutiveFailures)
            assertEquals(2_000L, f1.health.lastDriftTimeMs)

            now = 3_000L
            val f2 = store.recordExecutionOutcome(edge.pathwayId, succeeded = false, drifted = false)!!
            assertEquals(2, f2.health.hitCount)
            assertEquals(2, f2.health.consecutiveFailures)
            assertEquals(2_000L, f2.health.lastDriftTimeMs)
            assertEquals(PathwayStatus.PROMOTED, f2.status)

            now = 4_000L
            val s1 = store.recordExecutionOutcome(edge.pathwayId, succeeded = true)!!
            assertEquals(3, s1.health.hitCount)
            assertEquals(1, s1.health.successCount)
            assertEquals(0, s1.health.consecutiveFailures)
            assertEquals(2_000L, s1.health.lastDriftTimeMs)
            assertEquals(PathwayStatus.PROMOTED, s1.status)

            now = 5_000L
            val f3 = store.recordExecutionOutcome(edge.pathwayId, succeeded = false, drifted = true)!!
            assertEquals(4, f3.health.hitCount)
            assertEquals(1, f3.health.successCount)
            assertEquals(1, f3.health.consecutiveFailures)
            assertEquals(5_000L, f3.health.lastDriftTimeMs)
            assertEquals(PathwayStatus.PROMOTED, f3.status)

            // recordActiveHitVerified / recordSurprise fold into health metrics without breaking legacy assertions.
            val linked = seedPromoted(store, pkg = "com.example.link", fp = "fp-link")
            now = 6_000L
            store.recordActiveHitVerified(linked.pathwayId)
            val afterHit = store.getHealthMetrics(linked.pathwayId)!!
            assertEquals(1, afterHit.hitCount)
            assertEquals(1, afterHit.successCount)
            assertEquals(0, afterHit.consecutiveFailures)
            assertEquals(0L, afterHit.lastDriftTimeMs)
            assertEquals(0, store.getById(linked.pathwayId)?.surpriseCount)

            now = 7_000L
            val afterSurprise = store.recordSurprise(linked.pathwayId)!!
            assertEquals(PathwayStatus.PROMOTED, afterSurprise.status)
            assertEquals(1, afterSurprise.surpriseCount)
            assertEquals(2, afterSurprise.health.hitCount)
            assertEquals(1, afterSurprise.health.successCount)
            assertEquals(1, afterSurprise.health.consecutiveFailures)
            assertEquals(7_000L, afterSurprise.health.lastDriftTimeMs)

            now = 8_000L
            store.recordActiveHitVerified(linked.pathwayId)
            val reset = store.getHealthMetrics(linked.pathwayId)!!
            assertEquals(3, reset.hitCount)
            assertEquals(2, reset.successCount)
            assertEquals(0, reset.consecutiveFailures)
            assertEquals(7_000L, reset.lastDriftTimeMs)
            assertEquals(0, store.getById(linked.pathwayId)?.surpriseCount)
            assertEquals(PathwayStatus.PROMOTED, store.getById(linked.pathwayId)?.status)
            assertEquals(
                1,
                store.findPromoted("com.example.link", "fp-link-3", "sk-health", tokens, 0L, pageHash).size,
            )
        }
    }

    @Test
    fun legacyPathwayTableAddsSemanticAnchorAndHealthColumnsIdempotently() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            sqlite.transaction {
                execute(
                    """CREATE TABLE ${SemanticPathwayStore.TABLE_PATHWAYS} (
                        pathway_id TEXT PRIMARY KEY,
                        pkg_name TEXT NOT NULL,
                        from_surface_fp TEXT NOT NULL,
                        subgoal_tag TEXT NOT NULL,
                        action_type TEXT NOT NULL,
                        anchor_signature_json TEXT NOT NULL,
                        expected_next_fp TEXT NOT NULL,
                        status TEXT NOT NULL,
                        clean_streak INTEGER NOT NULL DEFAULT 0,
                        surprise_count INTEGER NOT NULL DEFAULT 0,
                        last_session_id TEXT NOT NULL,
                        distinct_sessions_json TEXT NOT NULL,
                        total_hits INTEGER NOT NULL DEFAULT 0,
                        updated_at_ms INTEGER NOT NULL
                    )""".trimIndent(),
                )
            }
            val store = SemanticPathwayStore(sqlite) { 1_700_000_000_000L }
            val edge = store.recordCleanObservation(
                sessionId = "mig-1",
                packageName = "com.example.migrate",
                fromSurfaceFp = "fp-mig-1",
                subgoalTag = "OPEN_ITEM",
                actionType = ActionKind.TAP,
                anchor = anchor,
                expectedNextFp = "fp-next-1",
                fromSkeletonFp = "sk-mig",
                anchorTokens = tokens,
                fromSemanticAnchorHash = pageHash,
            )
            val columns = sqlite.transaction {
                query("PRAGMA table_info(${SemanticPathwayStore.TABLE_PATHWAYS})")
            }.mapNotNull { it["name"]?.toString() }.toSet()
            assertTrue(
                columns.containsAll(
                    setOf(
                        "from_semantic_anchor_hash",
                        "expected_next_semantic_anchor_hash",
                        "health_hit_count",
                        "health_success_count",
                        "consecutive_failures",
                        "last_drift_time_ms",
                    ),
                ),
            )
            assertEquals(pageHash, edge.fromSemanticAnchorHash)
            assertEquals(0, store.getHealthMetrics(edge.pathwayId)?.hitCount)

            // Re-instantiating on the migrated DB is idempotent.
            val reopened = SemanticPathwayStore(sqlite) { 1_700_000_000_000L }
            assertNotNull(reopened.getById(edge.pathwayId))
            assertEquals(PathwayHealthMetrics(), reopened.getHealthMetrics(edge.pathwayId))
        }
    }
}