package org.mobileagent.v2.app.world

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.JdbcSqliteStore
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WorldTransitionRecorderTest {
    @Test
    fun flushPendingWaitsForAsyncTransitionWrite() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val world = WorldTransitionCasStore(sqlite)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val recorder = recorder(world, executor)
                recorder.finish(step(), frame(), null, false, awaitNextObservation = false)

                assertTrue(WorldTransitionRecorder.flushPending(500))
                assertEquals("session", world.listForSessions(listOf("session")).single().sessionId)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun storageFailureIsCountedAndLaterWritesStillSucceed() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            sqlite.transaction { execute("CREATE TABLE v2_world_transitions (broken TEXT)") }
            val warnings = mutableListOf<String>()
            val world = WorldTransitionCasStore(sqlite)
            val recorder = recorder(world, Executor(Runnable::run), warnings::add)

            recorder.finish(step(), frame(), null, false, awaitNextObservation = false)

            assertEquals(1L, recorder.failedWriteCount)
            assertTrue(warnings.single().contains("error=SQLiteException"))
            assertTrue(warnings.single().contains("failed_count=1"))
            sqlite.transaction { execute("DROP TABLE v2_world_transitions") }
            WorldTransitionCasStore(sqlite).append(
                WorldTransitionCasStoreTest.fixture().copy(sessionId = "session"),
            )

            recorder.finish(step(), frame(), null, false, awaitNextObservation = false)
            assertEquals(1L, recorder.failedWriteCount)
            assertEquals(2, world.listForSessions(listOf("session")).size)
        }
    }

    @Test
    fun onTransitionRecordedReceivesSavedRowAndCallbackFailureDoesNotAffectLedger() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val world = WorldTransitionCasStore(sqlite)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val delivered = java.util.concurrent.LinkedBlockingQueue<WorldTransitionRecord>()
                val warnings = mutableListOf<String>()
                val recorder = WorldTransitionRecorder(
                    world, executor, "session", "task",
                    Gate1TaintScanner(), DehydrationFirewall(), warnings::add,
                    onTransitionRecorded = { record ->
                        delivered.offer(record)
                        throw IllegalStateException("callback boom")
                    },
                )
                recorder.finish(step(), frame(), null, false, awaitNextObservation = false)

                assertTrue(WorldTransitionRecorder.flushPending(2_000))
                val saved = delivered.poll(2, TimeUnit.SECONDS)
                assertTrue(saved != null)
                assertEquals("session", saved!!.sessionId)
                assertEquals(0L, recorder.failedWriteCount)
                assertTrue(warnings.isEmpty())
                assertEquals(saved, world.listForSessions(listOf("session")).single())
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun storeAttachedListenerIsUsedWhenRecorderCallbackIsAbsent() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val base = WorldTransitionCasStore(sqlite)
            val delivered = mutableListOf<WorldTransitionRecord>()
            val wired = base.withOnRecorded { delivered += it }
            val recorder = WorldTransitionRecorder(
                wired, Executor(Runnable::run), "session", "task",
                Gate1TaintScanner(), DehydrationFirewall(), {},
            )
            recorder.finish(step(), frame(), null, false, awaitNextObservation = false)
            assertEquals(1, delivered.size)
            assertEquals("session", delivered.single().sessionId)
            assertEquals(1, base.listForSessions(listOf("session")).size)
        }
    }

    private fun recorder(
        store: WorldTransitionCasStore,
        executor: Executor,
        warning: (String) -> Unit = {},
    ) = WorldTransitionRecorder(
        store, executor, "session", "task", Gate1TaintScanner(), DehydrationFirewall(), warning,
    )

    private fun step() = WorldTransitionRecorder.Step(1, 100)

    private fun frame() = AuditLogStore.Record(
        "session", 1, 200, "org.example", 10, 5, "PASS", 1, true,
    )
}
