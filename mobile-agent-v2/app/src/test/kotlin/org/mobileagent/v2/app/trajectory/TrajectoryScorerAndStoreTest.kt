package org.mobileagent.v2.app.trajectory

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.JdbcSqliteStore
import java.nio.file.Files
import java.util.UUID

class TrajectoryScorerAndStoreTest {
 @Test fun scoresAndPersistsUsingSaltedHashAndExport() {
  val p=Files.createTempFile("trajectory",".db"); val jdbc=JdbcSqliteStore.open(p.toString())
  try {
   val store=SqliteTrajectoryStore(jdbc,{1_000_000L})
   val rec=(TrajectorySanitizer().sanitize(RawTurnTrajectory("turn","private-session",1,TrajectoryChannel.TEXT,900_000,"question","answer",workerDispatches=listOf(TrajectoryWorkerDispatch("primary","DEEP_REASONING","fast","worker","LOW","HIGH","OK",25)))) as TrajectorySanitizeResult.Keep).record
   store.insert(rec)
   var row=store.rows().single(); assertFalse(row["session_hash"].toString().contains("private-session")); assertEquals(70,(row["quality_score"] as Number).toInt())
   store.submit(TrajectoryFeedbackEvent("f","turn",TrajectoryFeedbackType.L2_APPROVED,900_001))
   row=store.rows().single(); assertEquals("SFT_GOLD",row["sample_bucket"])
   val batch=TrajectoryJsonlExporter(store).export(); assertTrue(batch.jsonl.contains("\"dispatch\"")); assertTrue(batch.jsonl.contains("\"roleId\":\"primary\"")); assertEquals(64,batch.sha256.length)
  } finally { jdbc.close(); Files.deleteIfExists(p) }
 }

 @Test fun migratesOldDispatchColumnsIdempotentlyAndCascadesFeedback() {
  val p=Files.createTempFile("trajectory-migration", ".db"); val jdbc=JdbcSqliteStore.open(p.toString())
  try {
   jdbc.transaction {
    execute("CREATE TABLE trajectory_turns(turn_id TEXT PRIMARY KEY, session_hash TEXT NOT NULL, sequence INTEGER NOT NULL, channel TEXT NOT NULL, created_at_ms INTEGER NOT NULL, user_input TEXT NOT NULL, assistant_reply TEXT NOT NULL, outcome TEXT NOT NULL, screen_jsx TEXT, tool_trace_json TEXT, compact_ir_json TEXT, model_slot TEXT NOT NULL, redaction_flags TEXT NOT NULL, taint_flagged INTEGER NOT NULL, quality_score INTEGER NOT NULL, eval_state TEXT NOT NULL, sample_bucket TEXT NOT NULL, facility_fault INTEGER NOT NULL, corrected_variant_id TEXT, exported_batch_id TEXT)")
   }
   val store=SqliteTrajectoryStore(jdbc,{100_000L})
   SqliteTrajectoryStore(jdbc,{100_000L})
   val columns=jdbc.transaction { query("PRAGMA table_info(trajectory_turns)").map { it["name"].toString() }.toSet() }
   assertTrue(columns.containsAll(setOf("requested_worker_alias","effective_worker_alias","requested_reasoning_effort","reasoning_effort","dispatch_clamped","worker_dispatch_json")))
   store.insert((TrajectorySanitizer().sanitize(RawTurnTrajectory("cascade","s",1,TrajectoryChannel.TEXT,1,"u","a")) as TrajectorySanitizeResult.Keep).record)
   store.submit(TrajectoryFeedbackEvent("cascade-event","cascade",TrajectoryFeedbackType.L2_APPROVED,2))
   jdbc.transaction { execute("DELETE FROM trajectory_turns WHERE turn_id=?",listOf("cascade")) }
   assertEquals(0,jdbc.transaction { query("SELECT COUNT(*) n FROM trajectory_feedback_events").single()["n"].toString().toInt() })
  } finally { jdbc.close(); Files.deleteIfExists(p) }
 }

 @Test fun cleanupHonorsDiscardExportAgeAndMaximumCount() {
  val p=Files.createTempFile("trajectory-retention", ".db"); val jdbc=JdbcSqliteStore.open(p.toString())
  try {
   val now=1_000_000_000L; val store=SqliteTrajectoryStore(jdbc,{now})
   fun add(id:String, at:Long, outcome:TrajectoryOutcome=TrajectoryOutcome.CLEAN_COMPLETION) {
    val record=(TrajectorySanitizer().sanitize(RawTurnTrajectory(id,"s-$id",at,TrajectoryChannel.TEXT,at,"u","a",outcome=outcome)) as TrajectorySanitizeResult.Keep).record
    store.insert(record)
   }
   add("old-discard",now-TrajectoryRetentionPolicy().discardRetentionMs-1,TrajectoryOutcome.TIMEOUT)
   add("boundary-discard",now-TrajectoryRetentionPolicy().discardRetentionMs,TrajectoryOutcome.TIMEOUT)
   add("old-export",now-TrajectoryRetentionPolicy().exportedRetentionMs-1)
   add("recent-export",now-10)
   store.markExported(TrajectoryExportBatch("batch",now,2,"hash",""),listOf("old-export","recent-export"))
   add("newest-a",now-2); add("newest-b",now-1)
   store.cleanup(TrajectoryRetentionPolicy(maxRecords=4),now)
   val ids=store.rows().map { it["turn_id"].toString() }.toSet()
   assertFalse("old-discard" in ids); assertFalse("old-export" in ids)
   assertTrue("boundary-discard" in ids); assertTrue("recent-export" in ids)
   assertEquals(4,ids.size)
  } finally { jdbc.close(); Files.deleteIfExists(p) }
 }

}
