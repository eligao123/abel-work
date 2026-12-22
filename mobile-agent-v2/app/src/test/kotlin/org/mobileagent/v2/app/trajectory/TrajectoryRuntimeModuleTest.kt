package org.mobileagent.v2.app.trajectory

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction

class TrajectoryRuntimeModuleTest {
    private class RecordingSqliteStore(private val delegate: SqliteStore) : SqliteStore {
        val queries = CopyOnWriteArrayList<String>()
        override fun <T> transaction(block: SqliteTransaction.() -> T): T = delegate.transaction {
            val base = this
            val recorder = object : SqliteTransaction {
                override fun execute(sql: String, args: List<Any?>): Int {
                    queries += sql
                    return base.execute(sql, args)
                }

                override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> {
                    queries += sql
                    return base.query(sql, args)
                }
            }
            recorder.block()
        }
    }

    private fun directExecutor() = Executor { it.run() }

    private fun module(
        store: SqliteTrajectoryStore,
        executor: Executor = directExecutor(),
        scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
        emergencyStopped: () -> Boolean = { false },
        clock: () -> Long = { 1_000L },
    ) = TrajectoryRuntimeModule(
        trajectoryStore = store,
        trajectoryCollectionEnabled = { true },
        runtimeSensitiveValues = { emptyList() },
        feedbackExecutor = { executor },
        maintenanceScheduler = { scheduler },
        isEmergencyStopped = emergencyStopped,
        clock = clock,
    )

    @Test
    fun `delegated feedback wait completes on the third poll`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { jdbc ->
            val scheduler = Executors.newSingleThreadScheduledExecutor()
            val store = SqliteTrajectoryStore(jdbc, { 1_000L })
            val runtime = module(store, scheduler = scheduler)
            try {
                val polls = AtomicInteger()
                val started = System.nanoTime()
                assertTrue(runtime.awaitFeedbackRecord(
                    exists = { polls.incrementAndGet() >= 3 },
                    isCancelled = { false },
                ))
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                assertEquals(3, polls.get())
                assertTrue(elapsedMs < 500L, "third poll should finish quickly, took $elapsedMs ms")
            } finally {
                scheduler.shutdownNow()
            }
        }
    }

    @Test
    fun `delegated feedback wait exits on interrupt and restores the interrupt flag`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { jdbc ->
            val scheduler = Executors.newSingleThreadScheduledExecutor()
            val runtime = module(SqliteTrajectoryStore(jdbc, { 1_000L }), scheduler = scheduler)
            try {
                val entered = CountDownLatch(1)
                val result = AtomicBoolean(true)
                val flagAfter = AtomicBoolean(false)
                val elapsed = AtomicInteger()
                val worker = Thread {
                    val started = System.nanoTime()
                    result.set(runtime.awaitFeedbackRecord(
                        exists = { entered.countDown(); false },
                        isCancelled = { false },
                    ))
                    elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).toInt())
                    flagAfter.set(Thread.currentThread().isInterrupted)
                }
                worker.start()
                assertTrue(entered.await(1, TimeUnit.SECONDS))
                worker.interrupt()
                worker.join(1_000L)
                assertFalse(worker.isAlive)
                assertFalse(result.get())
                assertTrue(flagAfter.get(), "interrupt flag must stay restored")
                assertTrue(elapsed.get() < 500, "interrupt must abort wait promptly, took ${elapsed.get()} ms")
            } finally {
                scheduler.shutdownNow()
            }
        }
    }

    @Test
    fun `delegated feedback wait exits early when emergency stop flips`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { jdbc ->
            val scheduler = Executors.newSingleThreadScheduledExecutor()
            val runtime = module(SqliteTrajectoryStore(jdbc, { 1_000L }), scheduler = scheduler)
            try {
                val entered = CountDownLatch(1)
                val cancelled = AtomicBoolean(false)
                val result = AtomicBoolean(true)
                val elapsed = AtomicInteger()
                val worker = Thread {
                    val started = System.nanoTime()
                    result.set(runtime.awaitFeedbackRecord(
                        exists = { entered.countDown(); false },
                        isCancelled = { cancelled.get() },
                    ))
                    elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).toInt())
                }
                worker.start()
                assertTrue(entered.await(1, TimeUnit.SECONDS))
                cancelled.set(true)
                worker.join(1_000L)
                assertFalse(worker.isAlive)
                assertFalse(result.get())
                assertTrue(elapsed.get() < 500, "cancel should abort wait promptly, took ${elapsed.get()} ms")
            } finally {
                scheduler.shutdownNow()
            }
        }
    }

    @Test
    fun `exists probe path never scans full trajectory rows`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { jdbc ->
            val scheduler = Executors.newSingleThreadScheduledExecutor()
            val recording = RecordingSqliteStore(jdbc)
            val store = SqliteTrajectoryStore(recording, { 1_000L })
            val runtime = module(store, scheduler = scheduler)
            val events = mutableListOf<TrajectoryFeedbackEvent>()
            try {
                recording.queries.clear()
                runtime.submitFeedback(
                    turnId = "missing-turn",
                    type = TrajectoryFeedbackType.COPY_OR_HANDOFF,
                    exists = { store.exists("missing-turn") },
                    sink = { events += it },
                    executor = directExecutor(),
                    eventId = { "e-miss" },
                    nowMs = { 1_001L },
                )
                assertTrue(events.isEmpty())
                assertTrue(recording.queries.any { it.contains("SELECT 1 AS n FROM trajectory_turns WHERE turn_id=? LIMIT 1") })
                assertFalse(recording.queries.any { it.contains("SELECT * FROM trajectory_turns") })
                assertFalse(recording.queries.any { it.contains("SELECT * FROM trajectory_feedback_events") })

                val record = (TrajectorySanitizer().sanitize(
                    RawTurnTrajectory("hit-turn", "s", 1, TrajectoryChannel.TEXT, 900L, "question", "answer"),
                ) as TrajectorySanitizeResult.Keep).record
                store.insert(record)
                recording.queries.clear()
                runtime.submitFeedback(
                    turnId = "hit-turn",
                    type = TrajectoryFeedbackType.REPHRASE_RETRY,
                    exists = { store.exists("hit-turn") },
                    sink = { events += it },
                    executor = directExecutor(),
                    eventId = { "e-hit" },
                    nowMs = { 1_002L },
                )
                val event = events.single()
                assertEquals("e-hit", event.eventId)
                assertEquals("hit-turn", event.turnId)
                assertEquals(TrajectoryFeedbackType.REPHRASE_RETRY, event.type)
                assertEquals(1_002L, event.createdAtMs)
                assertTrue(recording.queries.any { it.contains("SELECT 1 AS n FROM trajectory_turns WHERE turn_id=? LIMIT 1") })
                assertFalse(recording.queries.any { it.contains("SELECT * FROM trajectory_turns") })
            } finally {
                scheduler.shutdownNow()
            }
        }
    }

    @Test
    fun `edge screen trajectory records turn and latest feedback resolves it`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { jdbc ->
            val scheduler = Executors.newSingleThreadScheduledExecutor()
            val store = SqliteTrajectoryStore(jdbc, { 1_000L })
            val runtime = module(store, scheduler = scheduler)
            try {
                runtime.recordEdgeScreenTrajectory(
                    sessionId = "edge-session",
                    input = "screen input",
                    reply = "screen reply",
                    screenJsx = null,
                    secureWindowTouched = false,
                    containsPasswordField = false,
                    outcome = TrajectoryOutcome.CANCELLED,
                )
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (store.count() == 0 && System.nanoTime() < deadline) Thread.sleep(10L)
                assertEquals(1, store.count())
                val row = store.rows().single()
                assertEquals(TrajectoryChannel.EDGE_SCREEN.name, row["channel"])
                assertEquals(TrajectoryOutcome.CANCELLED.name, row["outcome"])

                val events = mutableListOf<TrajectoryFeedbackEvent>()
                runtime.submitLatestFeedback(
                    type = TrajectoryFeedbackType.COPY_OR_HANDOFF,
                    existsFor = { turnId -> store.exists(turnId) },
                    sink = { events += it },
                    executor = directExecutor(),
                )
                assertEquals(1, events.size)
                assertEquals(row["turn_id"], events.single().turnId)
            } finally {
                runtime.collector.close()
                scheduler.shutdownNow()
            }
        }
    }
}