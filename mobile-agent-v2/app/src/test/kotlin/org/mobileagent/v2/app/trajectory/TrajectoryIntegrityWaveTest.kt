package org.mobileagent.v2.app.trajectory

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.JdbcSqliteStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Wave 1 (P0): trajectory attribution, off-thread secret resolution, export atomicity and wiring coverage. */
class TrajectoryIntegrityWaveTest {

    @Test
    fun latestTurnTrackerOnlyAttributesFeedbackInsideTheT1Window() {
        var now = 1_000L
        val tracker = TrajectoryLatestTurnTracker({ now }, windowMs = 120_000L)
        assertNull(tracker.latestFresh())
        tracker.mark("turn-a")
        now += 119_999L
        assertEquals("turn-a", tracker.latestFresh())
        now += 2L
        assertNull(tracker.latestFresh(), "stale turn must not receive feedback meant for a later, unrecorded turn")
        tracker.mark("turn-b")
        assertEquals("turn-b", tracker.latestFresh())
        now -= 5_000L
        assertNull(tracker.latestFresh(), "a clock that moved backwards is not trusted")
        tracker.clear()
        now += 5_000L
        assertNull(tracker.latestFresh())
    }

    @Test
    fun secretsAreResolvedOnTheCollectorThreadAndFailClosed() {
        val resolvedOn = AtomicReference<String>()
        val kept = CountDownLatch(1)
        val collector = TrajectoryCollector(TrajectorySanitizer()) { kept.countDown() }
        collector.recordWithSecrets(RawTurnTrajectory("t1", "s", 1, TrajectoryChannel.TEXT, 1, "hello", "world")) {
            resolvedOn.set(Thread.currentThread().name)
            listOf("opaque-secret")
        }
        assertTrue(kept.await(2, TimeUnit.SECONDS))
        assertEquals("mars-trajectory", resolvedOn.get())

        val leaked = CountDownLatch(1)
        val strict = TrajectoryCollector(TrajectorySanitizer()) { leaked.countDown() }
        strict.recordWithSecrets(RawTurnTrajectory("t2", "s", 2, TrajectoryChannel.TEXT, 2, "contains opaque-secret", "reply")) { listOf("opaque-secret") }
        assertFalse(leaked.await(300, TimeUnit.MILLISECONDS), "turn containing a runtime secret must be dropped")

        val failing = TrajectoryCollector(TrajectorySanitizer()) { leaked.countDown() }
        failing.recordWithSecrets(RawTurnTrajectory("t3", "s", 3, TrajectoryChannel.TEXT, 3, "hello", "world")) { error("decrypt failed") }
        Thread.sleep(200)
        assertFalse(leaked.await(100, TimeUnit.MILLISECONDS), "unresolvable secrets must fail closed")
        assertEquals(1L, failing.droppedCount)
        collector.close(); strict.close(); failing.close()
    }

    @Test
    fun existsProbeAvoidsFullTableScansAndExportWritesBeforeMarking() {
        val file = Files.createTempFile("trajectory-wave1", ".db")
        val jdbc = JdbcSqliteStore.open(file.toString())
        try {
            val store = SqliteTrajectoryStore(jdbc, { 1_000_000L })
            assertFalse(store.exists("turn"))
            val record = (TrajectorySanitizer().sanitize(
                RawTurnTrajectory("turn", "s", 1, TrajectoryChannel.TEXT, 900_000, "question", "answer", toolTraceJson = "[]"),
            ) as TrajectorySanitizeResult.Keep).record
            store.insert(record)
            assertTrue(store.exists("turn"))
            assertFalse(store.exists("other"))
            store.submit(TrajectoryFeedbackEvent("f", "turn", TrajectoryFeedbackType.L2_APPROVED, 900_001))
            assertEquals(1, store.exportableCount())

            val exporter = TrajectoryJsonlExporter(store)
            assertThrows(IllegalStateException::class.java) { exporter.export { error("disk full") } }
            assertEquals(1, store.exportableCount(), "failed file write must leave the sample exportable")

            val written = AtomicReference<TrajectoryExportBatch>()
            val batch = exporter.export { written.set(it) }
            assertEquals(1, batch.rowCount)
            assertEquals(batch.batchId, written.get().batchId)
            assertEquals(0, store.exportableCount())
        } finally {
            jdbc.close(); Files.deleteIfExists(file)
        }
    }

    @Test
    fun statsCopyReportsDropsWithoutRowContent() {
        assertEquals("本地 3 条 · 可导出 1 条（优质样本与纠偏对）", TrajectoryStatsFormatter.format(3, 1, 0))
        assertTrue(TrajectoryStatsFormatter.format(3, 1, 7).endsWith("队列繁忙已跳过 7 条"))
    }

    @Test
    fun everyTextAndVoiceChatPathRecordsTrajectoryAndSettingsIoStaysOffTheMainThread() {
        val runtime = source("TaskRuntime.kt")
        val callSites = Regex("""\n\s+recordTrajectory\(""").findAll(runtime).count()
        assertTrue(callSites >= 4, "general+variant text and general+variant voice paths must all record (found $callSites)")
        assertEquals(2, Regex("""modelSlot = resolvedVariant\.modelSlot""").findAll(runtime).count())
        val feedback = runtime.substringAfter("internal fun submitTrajectoryFeedback(").substringBefore("internal fun submitLatestTrajectoryFeedback")
        assertFalse(feedback.contains("trajectoryStore.rows()"), "feedback must not poll the whole table")
        assertTrue(feedback.contains("trajectoryStore.exists(turnId)"))
        assertFalse(runtime.contains("trajectoryCollector.record(raw, trajectoryRuntimeSecrets())"))
        assertFalse(runtime.contains("trajectoryCollector.record(turn, trajectoryRuntimeSecrets())"))

        val settings = source("SettingsPanelSection.kt")
        val card = settings.substringAfter("private fun refreshTrajectoryStats()").substringBefore("Level 2 - Section 5")
        for (call in listOf("trajectoryStore.count()", "trajectoryStore.clearAll()", "trajectoryExporter.preview()", "trajectoryExporter.export")) {
            val index = card.indexOf(call)
            assertTrue(index >= 0, call)
            assertTrue(card.lastIndexOf("runtime.runIo", index) >= 0, "$call must run inside runtime.runIo")
        }
        val toggle = settings.substringAfter("启用本地脱敏轨迹采集").substringBefore("trajectorySwitch = collectionSwitch")
        assertTrue(toggle.indexOf("runtime.runIo") in 0 until toggle.indexOf("setTrajectoryCollectionEnabled"))
    }

    @Test
    fun multipleAndDuplicateFeedbackEventsNeverDoubleScore() {
        val file = Files.createTempFile("trajectory-double-score", ".db")
        val jdbc = JdbcSqliteStore.open(file.toString())
        try {
            val store = SqliteTrajectoryStore(jdbc, { 1_000_000L })
            val record = (TrajectorySanitizer().sanitize(
                RawTurnTrajectory("turn-multi", "s", 1, TrajectoryChannel.TEXT, 900_000, "question", "answer"),
            ) as TrajectorySanitizeResult.Keep).record
            store.insert(record)
            // T0 baseline for CLEAN_COMPLETION without toolTraceJson is 50 + 20 = 70 (HOLD).
            assertEquals(70, (store.rows().single()["quality_score"] as Number).toInt())

            // Submit L2_APPROVED (+15 -> 85), then COPY_OR_HANDOFF (+15 -> 100), then duplicate COPY_OR_HANDOFF eventId.
            store.submit(TrajectoryFeedbackEvent("e1", "turn-multi", TrajectoryFeedbackType.L2_APPROVED, 900_001))
            assertEquals(85, (store.rows().single()["quality_score"] as Number).toInt())
            assertEquals(TrajectorySampleBucket.SFT_GOLD.name, store.rows().single()["sample_bucket"])

            store.submit(TrajectoryFeedbackEvent("e2", "turn-multi", TrajectoryFeedbackType.COPY_OR_HANDOFF, 900_002))
            assertEquals(100, (store.rows().single()["quality_score"] as Number).toInt())

            // Now add MANUAL_VARIANT_OVERRIDE (-25 -> 75, HARD_NEGATIVE_PAIR) and resubmit duplicate e2.
            store.submit(TrajectoryFeedbackEvent("e3", "turn-multi", TrajectoryFeedbackType.MANUAL_VARIANT_OVERRIDE, 900_003, "ops-engineer"))
            store.submit(TrajectoryFeedbackEvent("e2", "turn-multi", TrajectoryFeedbackType.COPY_OR_HANDOFF, 900_002))
            val row = store.rows().single()
            assertEquals(75, (row["quality_score"] as Number).toInt(), "re-submitting or stacking feedback must score exactly from T0")
            assertEquals(TrajectorySampleBucket.HARD_NEGATIVE_PAIR.name, row["sample_bucket"])
            assertEquals("ops-engineer", row["corrected_variant_id"])
        } finally {
            jdbc.close(); Files.deleteIfExists(file)
        }
    }

    @Test
    fun edgeScreenTrajectoryUsesPresetPromptAndMapsFailureOutcome() {
        val runtime = source("TaskRuntime.kt")
        val fn = runtime.substringAfter("internal fun recordEdgeScreenTrajectory(").substringBefore("internal val autoDiagnosticsReporter")
        assertTrue(fn.contains("outcome: TrajectoryOutcome = TrajectoryOutcome.CLEAN_COMPLETION"))
        assertTrue(fn.contains("outcome = outcome"))

        val overlay = source("ui/widget/MarsEdgePanelOverlayView.kt")
        val handler = overlay.substringAfter("private fun onScreenAnalysisCompleted(").substringBefore("private fun openMainChatWithScreenContext(")
        assertTrue(handler.contains("completed.preset.labelZh"))
        assertFalse(handler.contains("resultText, resultText"))
        assertTrue(handler.contains("TrajectoryOutcome.PROTOCOL_ERROR"))
        assertTrue(handler.contains("TrajectoryOutcome.CANCELLED"))
    }

    private fun source(name: String): String {
        val root = sequenceOf(File("src/main/kotlin/org/mobileagent/v2/app"), File("app/src/main/kotlin/org/mobileagent/v2/app")).first(File::isDirectory)
        return File(root, name).readText()
    }
}
