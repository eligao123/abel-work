package org.mobileagent.v2.app

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.kernel.LedgerState
import org.mobileagent.v2.spi.RiskLevel

class AuditLogStoreTest {
    @Test
    fun `records survive a store reopen and retain all audit columns`(@TempDir directory: Path) {
        val database = directory.resolve("audit.sqlite").toString()
        JdbcSqliteStore.open(database).use { store ->
            AuditLogStore(store).append(
                AuditLogStore.Record(
                    sessionId = "session-1",
                    step = 2,
                    timestampMs = 1234L,
                    packageName = "org.example.target",
                    rawBytes = 900,
                    dehydratedBytes = 240,
                    gate1Status = "PASS",
                    gate1Ms = 3,
                    slowBrainCalled = true,
                    promptTokens = 17,
                    completionTokens = 8,
                    gate2Status = "ACCEPTED",
                    riskLevel = RiskLevel.L2_HIGH,
                    actionId = "action-1",
                    actionSpecHash = "hash-1",
                    attestationTier = "TEE",
                    ledgerState = LedgerState.EXECUTED,
                    detail = "executed",
                    actionSummary = "CLICK(540,1180)",
                ),
            )
        }

        JdbcSqliteStore.open(database).use { store ->
            val audit = AuditLogStore(store)
            val record = audit.forSession("session-1").single()
            assertEquals(2, record.step)
            assertEquals(900, record.rawBytes)
            assertEquals(240, record.dehydratedBytes)
            assertEquals(17L, record.promptTokens)
            assertEquals(8L, record.completionTokens)
            assertEquals(RiskLevel.L2_HIGH, record.riskLevel)
            assertEquals("hash-1", record.actionSpecHash)
            assertEquals("TEE", record.attestationTier)
            assertEquals(LedgerState.EXECUTED, record.ledgerState)
            assertEquals("executed", record.detail)
            assertEquals("CLICK(540,1180)", record.actionSummary)
            assertNotNull(audit.latestL2())
            assertEquals(1, audit.sessions().single().executedActions)
        }
    }

    @Test
    fun `old audit table gains an optional action summary without losing existing records`(@TempDir directory: Path) {
        val database = directory.resolve("legacy-audit.sqlite").toString()
        val record = AuditLogStore.Record("session-1", 1, 100L, "pkg", 10, 5, "PASS", 1L, true)
        JdbcSqliteStore.open(database).use { store ->
            AuditLogStore(store).append(record)
            store.transaction { execute("ALTER TABLE v2_audit_log DROP COLUMN action_summary") }
        }
        JdbcSqliteStore.open(database).use { store ->
            val audit = AuditLogStore(store)
            assertNull(audit.forSession("session-1").single().actionSummary)
            audit.append(record.copy(step = 2, actionSummary = "BACK"))
            assertEquals(listOf(null, "BACK"), audit.forSession("session-1").map { it.actionSummary })
        }
    }

    @Test
    fun `unfinished session is recovered as interrupted after restart`(@TempDir directory: Path) {
        val database = directory.resolve("recovery.sqlite").toString()
        val clock = object : Clock { override fun monotonicNanos() = 100L }
        JdbcSqliteStore.open(database).use { store ->
            val ledger = DurableActionLedger(store, clock)
            val audit = AuditLogStore(store)
            audit.startSession("crashed-session", 10L)
            ledger.putPending("crashed-session", "pending", "fp", 200L, "hash")
            audit.append(AuditLogStore.Record("crashed-session", 1, 11L, "pkg", 10, 5, "PASS", 1, true,
                actionId = "pending", ledgerState = LedgerState.PENDING_APPROVAL), "WAITING_L2")
        }
        JdbcSqliteStore.open(database).use { store ->
            DurableActionLedger(store, clock).recoverPendingOrReady()
            val audit = AuditLogStore(store)
            audit.recoverInterrupted(99L)
            val session = audit.sessions().single()
            assertEquals("INTERRUPTED", session.status)
            assertEquals(99L, session.endedAtMs)
            assertEquals(10L, session.startedAtMs)
            assertEquals(LedgerState.ABORTED, audit.forSession("crashed-session").single().ledgerState)
        }
    }

    @Test
    fun `pruneOldSessions drops oldest ended sessions while keeping active ones`(@TempDir directory: Path) {
        val database = directory.resolve("prune.sqlite").toString()
        JdbcSqliteStore.open(database).use { store ->
            val audit = AuditLogStore(store)
            for (i in 1..4) {
                audit.startSession("done-$i", i * 10L)
                audit.append(
                    AuditLogStore.Record("done-$i", 1, i * 10L, "pkg", 10, 5, "PASS", 1, false),
                    sessionStatus = "COMPLETED",
                    updatedAtMs = i * 10L + 1,
                )
            }
            audit.startSession("running-now", 100L)
            val pruned = audit.pruneOldSessions(maxSessions = 2)
            assertEquals(2, pruned)
            val remaining = audit.sessions().map { it.sessionId }.toSet()
            assertEquals(setOf("running-now", "done-4", "done-3"), remaining)
            assertEquals(0, audit.forSession("done-1").size)
            assertEquals(0, audit.forSession("done-2").size)
        }
    }
}
