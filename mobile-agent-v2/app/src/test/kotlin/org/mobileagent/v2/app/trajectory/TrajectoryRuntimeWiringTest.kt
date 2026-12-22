package org.mobileagent.v2.app.trajectory

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.JdbcSqliteStore
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TrajectoryRuntimeWiringTest {
 @Test fun collectionGateDispatchFeedbackAndExportRemainSanitizedEndToEnd() {
  val file=Files.createTempFile("trajectory-wiring", ".db"); val jdbc=JdbcSqliteStore.open(file.toString())
  try {
   val store=SqliteTrajectoryStore(jdbc)
   val enabled=java.util.concurrent.atomic.AtomicBoolean(false)
   val collector=TrajectoryCollector(TrajectorySanitizer(enabled={enabled.get()})) { store.insert(it) }
   val secrets=listOf("opaque-current-key", "https://private-node.example/v1")
   val blocked=CountDownLatch(1)
   collector.record(RawTurnTrajectory("disabled","s",1,TrajectoryChannel.TEXT,1,"safe request","safe reply"),secrets)
   Thread.sleep(80)
   assertEquals(0,store.count())
   enabled.set(true)
   val dispatch=TrajectoryWorkerDispatch("planner","DEEP_REASONING","fast","worker", "LOW","HIGH","OK",12)
   collector.record(RawTurnTrajectory("wire-turn","session-secret-id",2,TrajectoryChannel.TEXT,2,"safe request","safe reply",requestedWorkerAlias="fast",effectiveWorkerAlias="worker",requestedReasoningEffort="LOW",reasoningEffort="HIGH",workerDispatches=listOf(dispatch)),secrets)
   repeat(100) { if(store.count()==1) blocked.countDown() else Thread.sleep(10) }
   assertTrue(blocked.await(1,TimeUnit.SECONDS))
   var row=store.rows().single()
   assertEquals("worker",row["effective_worker_alias"])
   assertEquals(1,(row["dispatch_clamped"] as Number).toInt())
   assertTrue(row["worker_dispatch_json"].toString().contains("planner"))
   assertFalse(row.toString().contains("session-secret-id"))
   store.submit(TrajectoryFeedbackEvent("wire-feedback","wire-turn",TrajectoryFeedbackType.L2_APPROVED,3))
   row=store.rows().single(); assertEquals(TrajectoryEvalState.FINALIZED.name,row["eval_state"]); assertEquals(TrajectorySampleBucket.SFT_GOLD.name,row["sample_bucket"])
   collector.record(RawTurnTrajectory("key-turn","s2",3,TrajectoryChannel.TEXT,3,"opaque-current-key","safe reply"),secrets)
   collector.record(RawTurnTrajectory("private-turn","s3",4,TrajectoryChannel.EDGE_SCREEN,4,"safe","safe",secureWindowTouched=true),secrets)
   Thread.sleep(100)
   assertEquals(1,store.count())
   val exporter=TrajectoryJsonlExporter(store,runtimeSensitiveValues={secrets})
   val preview=exporter.preview(); val batch=exporter.export()
   assertEquals(1,preview.count); assertEquals(1,batch.rowCount)
   assertTrue(batch.jsonl.contains("\"dispatch\"")); assertFalse(batch.jsonl.contains("opaque-current-key")); assertFalse(batch.jsonl.contains("private-node.example")); assertFalse(preview.toString().contains("session-secret-id"))
   collector.close()
  } finally { jdbc.close(); Files.deleteIfExists(file) }
 }
}
