package org.mobileagent.v2.app.quant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class StrategyVersionStoreTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `initializes baseline atomically, promotes candidate, rolls back, and cleans stale tmp files`() {
        val root = tempDir.resolve("quant_strategies").toFile()
        val snapshotsDir = File(root, "snapshots").apply { mkdirs() }
        // Plant stray .tmp files to confirm cleanup on init.
        val staleRootTmp = File(root, "active.rhai.tmp").apply { writeText("stale") }
        val staleSnapTmp = File(snapshotsDir, "v0.json.tmp").apply { writeText("stale") }

        var now = 1_700_000_000_000L
        val store = StrategyVersionStore(root) { now }
        val baselineScript = "if bar_count() < 60 { false } else { last_close() > ma(60) }"

        val baseline = store.ensureBaselineInitialized { baselineScript }
        assertEquals(StrategyVersionStore.BASELINE_VERSION_ID, baseline.versionId)
        assertEquals(StrategyVersionStore.BASELINE_VERSION_ID, store.activeVersionId())
        assertEquals(baselineScript, store.activeScript())
        assertNull(store.previousVersionId())
        assertFalse(staleRootTmp.exists())
        assertFalse(staleSnapTmp.exists())
        assertTrue(File(snapshotsDir, "v1_baseline.rhai").isFile)
        assertTrue(File(snapshotsDir, "v1_baseline.json").isFile)

        // Promote a verified candidate.
        now += 5_000L
        val candidateScript = "if bar_count() < 60 { false } else { last_close() > ma(20) && ma(20) > ma(60) }"
        val candidateSandbox = sampleSandboxResult("1".repeat(64))
        val candidateBacktest = sampleBacktestResult("2".repeat(64))
        val promoted = store.promoteCandidate(
            candidateScript = candidateScript,
            summary = "新增 MA20/MA60 双均线确认 \"防抖\"",
            datasetId = "etf_daily_ma60",
            symbol = "510300.SH",
            sandboxResult = candidateSandbox,
            backtestResult = candidateBacktest,
            versionId = "v2_dual_ma",
        )
        assertEquals("v2_dual_ma", promoted.versionId)
        assertEquals("v2_dual_ma", store.activeVersionId())
        assertEquals(candidateScript, store.activeScript())
        assertEquals(StrategyVersionStore.BASELINE_VERSION_ID, store.previousVersionId())
        assertEquals(2, store.listSnapshots().size)

        // Verify metadata JSON persisted accurately and no .tmp files remain.
        val reloaded = store.listSnapshots().first { it.versionId == "v2_dual_ma" }
        assertEquals("新增 MA20/MA60 双均线确认 \"防抖\"", reloaded.summary)
        assertEquals("1".repeat(64), reloaded.sandboxParitySha256)
        assertEquals("2".repeat(64), reloaded.backtestParitySha256)
        assertEquals("etf_daily_ma60", reloaded.datasetId)
        assertTrue(root.walkTopDown().none { it.name.endsWith(".tmp") })

        // Roll back to v1_baseline.
        val rolledBack = store.rollbackTo(StrategyVersionStore.BASELINE_VERSION_ID)
        assertEquals(StrategyVersionStore.BASELINE_VERSION_ID, rolledBack.versionId)
        assertEquals(StrategyVersionStore.BASELINE_VERSION_ID, store.activeVersionId())
        assertEquals(baselineScript, store.activeScript())
        assertEquals("v2_dual_ma", store.previousVersionId())
        assertTrue(root.walkTopDown().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun `rejects invalid version ids and unsafe scripts without corrupting active script`() {
        val root = tempDir.resolve("quant_strategies_guard").toFile()
        val store = StrategyVersionStore(root)
        val baseline = "last_close() > ma(60)"
        store.ensureBaselineInitialized { baseline }

        assertThrows(QuantGatewayException::class.java) {
            store.rollbackTo("../escape")
        }
        assertThrows(QuantGatewayException::class.java) {
            store.rollbackTo("does_not_exist")
        }
        assertThrows(QuantGatewayException::class.java) {
            store.promoteCandidate(
                candidateScript = "eval(\"1+1\")",
                summary = "bad",
                datasetId = "golden_ma60",
                symbol = "510300.SH",
                sandboxResult = sampleSandboxResult("a".repeat(64)),
            )
        }
        assertEquals(baseline, store.activeScript())
        assertEquals(StrategyVersionStore.BASELINE_VERSION_ID, store.activeVersionId())
    }
}
