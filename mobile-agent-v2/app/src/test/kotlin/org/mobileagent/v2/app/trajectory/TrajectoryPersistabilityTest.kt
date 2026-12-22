package org.mobileagent.v2.app.trajectory

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.JdbcSqliteStore
import java.nio.file.Files

class TrajectoryPersistabilityTest {
    private fun record(user: String = "question") = SanitizedTrajectoryRecord(
        turnId = "turn", sessionId = "session", sequence = 1,
        channel = TrajectoryChannel.TEXT, createdAtMs = 1,
        userInput = user, assistantReply = "answer",
    )

    @Test fun boundaryRejectsCredentialAndEndpointEvenWhenCallerOmitsRuntimeSecrets() {
        assertFalse(TrajectoryPersistability.isSafe(record("apiKey=opaqueCredentialValue")))
        assertFalse(TrajectoryPersistability.isSafe(record("shared_key=opaqueNodeSecret")))
        assertFalse(TrajectoryPersistability.isSafe(record("Authorization: Bearer opaqueNodeSecret")))
        assertFalse(TrajectoryPersistability.isSafe(record("connect https://private-node.example/path")))
    }

    @Test fun storeAndPreviewRecheckRowsAgainstConfiguredRuntimeSecrets() {
        val file = Files.createTempFile("trajectory-boundary", ".db")
        val jdbc = JdbcSqliteStore.open(file.toString())
        try {
            val store = SqliteTrajectoryStore(jdbc, { 10L }, { listOf("opaque-current-key", "https://physical-node.example/v1") })
            store.insert(record("opaque-current-key"))
            store.insert(record("https://physical-node.example/v1"))
            assertTrue(store.rows().isEmpty())
            val preview = TrajectoryJsonlExporter(store, { 10L }, { listOf("opaque-current-key", "https://physical-node.example/v1") }).preview()
            assertTrue(preview.samples.isEmpty())
            assertFalse(preview.toString().contains("opaque-current-key"))
            assertFalse(preview.toString().contains("physical-node.example"))
        } finally {
            jdbc.close()
            Files.deleteIfExists(file)
        }
    }

    @Test fun exporterSkipsAStoredRowThatFailsItsOwnBoundaryCheck() {
        val file = Files.createTempFile("trajectory-export-boundary", ".db")
        val jdbc = JdbcSqliteStore.open(file.toString())
        try {
            val store = SqliteTrajectoryStore(jdbc)
            val safe = record().copy(sampleBucket = TrajectorySampleBucket.SFT_GOLD)
            store.insert(safe)
            // A legacy or externally modified row must never be previewed/exported verbatim.
            jdbc.transaction {
                execute("UPDATE trajectory_turns SET user_input=? WHERE turn_id=?", listOf("Authorization: Bearer opaqueNodeSecret", "turn"))
            }
            val exporter = TrajectoryJsonlExporter(store)
            assertTrue(exporter.preview().samples.isEmpty())
            assertFalse(exporter.export().jsonl.contains("opaqueNodeSecret"))
        } finally {
            jdbc.close()
            Files.deleteIfExists(file)
        }
    }
}
