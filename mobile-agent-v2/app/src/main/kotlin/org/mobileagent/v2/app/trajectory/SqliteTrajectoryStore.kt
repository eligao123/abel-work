package org.mobileagent.v2.app.trajectory

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class ReflectionTrajectoryTurn(
    val turnId: String,
    val createdAtMs: Long,
    val channel: TrajectoryChannel,
    val userInput: String,
    val assistantReply: String,
    val correctedVariantId: String?,
    val feedbackTypes: Set<TrajectoryFeedbackType>,
)

class SqliteTrajectoryStore(
    private val store: SqliteStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val runtimeSensitiveValues: () -> List<String> = { emptyList() },
) : TrajectoryFeedbackSink, AutoCloseable {
    constructor(context: Context, runtimeSensitiveValues: () -> List<String> = { emptyList() }) :
        this(AndroidTrajectorySqliteStore(context), System::currentTimeMillis, runtimeSensitiveValues)
    override fun close() { (store as? AutoCloseable)?.close() }
    init { initialize() }
    private fun initialize() = store.transaction {
        execute("PRAGMA foreign_keys = ON")
        execute("CREATE TABLE IF NOT EXISTS trajectory_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        execute("CREATE TABLE IF NOT EXISTS trajectory_turns (turn_id TEXT PRIMARY KEY, session_hash TEXT NOT NULL, sequence INTEGER NOT NULL, channel TEXT NOT NULL, created_at_ms INTEGER NOT NULL, user_input TEXT NOT NULL, assistant_reply TEXT NOT NULL, outcome TEXT NOT NULL, screen_jsx TEXT, tool_trace_json TEXT, compact_ir_json TEXT, model_slot TEXT NOT NULL, redaction_flags TEXT NOT NULL, taint_flagged INTEGER NOT NULL, quality_score INTEGER NOT NULL, eval_state TEXT NOT NULL, sample_bucket TEXT NOT NULL, facility_fault INTEGER NOT NULL, corrected_variant_id TEXT, exported_batch_id TEXT)")
        execute("CREATE TABLE IF NOT EXISTS trajectory_feedback_events (event_id TEXT PRIMARY KEY, turn_id TEXT NOT NULL REFERENCES trajectory_turns(turn_id) ON DELETE CASCADE, type TEXT NOT NULL, created_at_ms INTEGER NOT NULL, corrected_variant_id TEXT)")
        // Keep cascade semantics in host JDBC tests too, where PRAGMA foreign_keys may be fixed off per connection.
        execute("CREATE TRIGGER IF NOT EXISTS trajectory_feedback_delete_cascade AFTER DELETE ON trajectory_turns BEGIN DELETE FROM trajectory_feedback_events WHERE turn_id = OLD.turn_id; END")
        execute("CREATE TABLE IF NOT EXISTS trajectory_export_batches (batch_id TEXT PRIMARY KEY, created_at_ms INTEGER NOT NULL, row_count INTEGER NOT NULL, sha256 TEXT NOT NULL)")
        val cols = query("PRAGMA table_info(trajectory_turns)").mapNotNull { it["name"]?.toString() }.toSet()
        val migrations = listOf("requested_worker_alias TEXT", "effective_worker_alias TEXT", "requested_reasoning_effort TEXT", "reasoning_effort TEXT", "dispatch_clamped INTEGER NOT NULL DEFAULT 0", "worker_dispatch_json TEXT NOT NULL DEFAULT '[]'")
        migrations.forEach { def -> val name = def.substringBefore(' '); if (name !in cols) execute("ALTER TABLE trajectory_turns ADD COLUMN $def") }
        execute("CREATE INDEX IF NOT EXISTS idx_turns_session_seq ON trajectory_turns(session_hash, sequence)")
        execute("CREATE INDEX IF NOT EXISTS idx_turns_bucket_export ON trajectory_turns(sample_bucket, exported_batch_id)")
        execute("CREATE INDEX IF NOT EXISTS idx_turns_created ON trajectory_turns(created_at_ms)")
        execute("CREATE INDEX IF NOT EXISTS idx_turns_dispatch_eval ON trajectory_turns(effective_worker_alias, reasoning_effort, sample_bucket)")
        if (query("SELECT value FROM trajectory_meta WHERE key = 'local_salt'").isEmpty()) {
            val salt = ByteArray(32).also(SecureRandom()::nextBytes)
            execute("INSERT INTO trajectory_meta(key,value) VALUES('local_salt',?)", listOf(Base64.getEncoder().encodeToString(salt)))
        }
    }
    fun insert(record: SanitizedTrajectoryRecord) {
        // The collector is not the trust boundary: every write is checked again here.
        if (!TrajectoryPersistability.isSafe(record, runCatching(runtimeSensitiveValues).getOrDefault(emptyList()))) return
        store.transaction {
        val scored = TrajectoryScorer.scoreT0(record)
        val salt = query("SELECT value FROM trajectory_meta WHERE key='local_salt'").single().getValue("value").toString()
        val hash = sha256(record.sessionId + salt)
        execute("""INSERT OR REPLACE INTO trajectory_turns(turn_id,session_hash,sequence,channel,created_at_ms,user_input,assistant_reply,outcome,screen_jsx,tool_trace_json,compact_ir_json,model_slot,redaction_flags,taint_flagged,quality_score,eval_state,sample_bucket,facility_fault,corrected_variant_id,exported_batch_id,requested_worker_alias,effective_worker_alias,requested_reasoning_effort,reasoning_effort,dispatch_clamped,worker_dispatch_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", listOf(scored.turnId,hash,scored.sequence,scored.channel.name,scored.createdAtMs,scored.userInput,scored.assistantReply,scored.outcome.name,scored.screenJsx,scored.toolTraceJson,scored.compactIrJson,scored.modelSlot.wireValue,scored.redactionFlags.sorted().joinToString(","),scored.taintFlagged,scored.qualityScore,scored.evalState.name,scored.sampleBucket.name,scored.facilityFault,scored.correctedVariantId,scored.exportedBatchId,scored.requestedWorkerAlias,scored.effectiveWorkerAlias,scored.requestedReasoningEffort,scored.reasoningEffort,scored.dispatchWasClamped,scored.workerDispatchJson))
        }
    }
    override fun submit(event: TrajectoryFeedbackEvent) { store.transaction { execute("INSERT OR IGNORE INTO trajectory_feedback_events(event_id,turn_id,type,created_at_ms,corrected_variant_id) VALUES(?,?,?,?,?)", listOf(event.eventId,event.turnId,event.type.name,event.createdAtMs,event.correctedVariantId)); recalculate(event.turnId) } }
    private fun SqliteTransaction.recalculate(id: String) {
        val row = query("SELECT * FROM trajectory_turns WHERE turn_id=?", listOf(id)).singleOrNull() ?: return
        val events = query("SELECT * FROM trajectory_feedback_events WHERE turn_id=? ORDER BY created_at_ms,event_id", listOf(id)).map { TrajectoryFeedbackEvent(it.getValue("event_id").toString(), id, TrajectoryFeedbackType.valueOf(it.getValue("type").toString()), (it["created_at_ms"] as Number).toLong(), it["corrected_variant_id"]?.toString()) }
        // Recompute from the T0 baseline so multiple or repeated feedback submissions never double-apply deltas.
        val base = TrajectoryScorer.scoreT0(row.toRecord().copy(correctedVariantId = null))
        val final = TrajectoryScorer.finalize(base, events)
        execute("UPDATE trajectory_turns SET quality_score=?,eval_state=?,sample_bucket=?,corrected_variant_id=? WHERE turn_id=?",listOf(final.qualityScore,final.evalState.name,final.sampleBucket.name,final.correctedVariantId,id))
    }
    fun finalizePendingTurns(nowMs: Long = clock()): Int = store.transaction {
        val ids=query("SELECT turn_id FROM trajectory_turns WHERE eval_state=? AND created_at_ms<=?",listOf(TrajectoryEvalState.PENDING_T1.name,nowMs-TrajectoryScorer.T1_WINDOW_MS)).map { it.getValue("turn_id").toString() }
        ids.forEach { recalculate(it) }; ids.size
    }
    fun finalizePendingTurnsBefore(createdAtMs: Long): Int = store.transaction {
        val ids=query("SELECT turn_id FROM trajectory_turns WHERE eval_state=? AND created_at_ms<?",listOf(TrajectoryEvalState.PENDING_T1.name,createdAtMs)).map { it.getValue("turn_id").toString() }
        ids.forEach { recalculate(it) }; ids.size
    }
    fun cleanup(policy: TrajectoryRetentionPolicy = TrajectoryRetentionPolicy(), nowMs: Long = clock()): Int = store.transaction {
        val a=execute("DELETE FROM trajectory_turns WHERE sample_bucket=? AND created_at_ms<?",listOf(TrajectorySampleBucket.DISCARD.name,nowMs-policy.discardRetentionMs))
        val b=execute("DELETE FROM trajectory_turns WHERE exported_batch_id IS NOT NULL AND created_at_ms<?",listOf(nowMs-policy.exportedRetentionMs))
        val extra=(query("SELECT turn_id FROM trajectory_turns ORDER BY created_at_ms DESC LIMIT -1 OFFSET ?",listOf(policy.maxRecords)).map { it.getValue("turn_id").toString() })
        extra.forEach { execute("DELETE FROM trajectory_turns WHERE turn_id=?",listOf(it)) }; a+b+extra.size
    }
    fun rows(): List<Map<String,Any?>> = store.transaction { query("SELECT * FROM trajectory_turns ORDER BY created_at_ms,sequence") }
    /** Cheap primary-key probe; callers must not scan [rows] just to learn whether a turn has landed. */
    fun exists(turnId: String): Boolean = store.transaction { query("SELECT 1 AS n FROM trajectory_turns WHERE turn_id=? LIMIT 1", listOf(turnId)).isNotEmpty() }
    fun getMeta(key: String): String? = store.transaction { query("SELECT value FROM trajectory_meta WHERE key=?", listOf(key)).firstOrNull()?.get("value")?.toString() }
    fun putMeta(key: String, value: String) = store.transaction { execute("INSERT OR REPLACE INTO trajectory_meta(key,value) VALUES(?,?)", listOf(key,value)) }
    fun queryReflectionCandidates(cursorMs: Long, limit: Int): List<ReflectionTrajectoryTurn> = store.transaction {
        val types = listOf(TrajectoryFeedbackType.MANUAL_VARIANT_OVERRIDE.name, TrajectoryFeedbackType.EXPLICIT_CORRECTION.name, TrajectoryFeedbackType.REPHRASE_RETRY.name)
        val rows = query("SELECT * FROM trajectory_turns t WHERE t.created_at_ms > ? AND t.eval_state = ? AND t.taint_flagged = 0 AND EXISTS (SELECT 1 FROM trajectory_feedback_events e WHERE e.turn_id = t.turn_id AND e.type IN (?,?,?)) ORDER BY t.created_at_ms ASC, t.sequence ASC, t.turn_id ASC LIMIT ?", listOf(cursorMs, TrajectoryEvalState.FINALIZED.name) + types + listOf(limit.coerceIn(1, 50)))
        rows.map { row ->
            val id = row.getValue("turn_id").toString()
            val events = query("SELECT type FROM trajectory_feedback_events WHERE turn_id=?", listOf(id)).mapNotNull { entry ->
                runCatching { TrajectoryFeedbackType.valueOf(entry.getValue("type").toString()) }.getOrNull()
            }.toSet()
            ReflectionTrajectoryTurn(id, (row.getValue("created_at_ms") as Number).toLong(), TrajectoryChannel.valueOf(row.getValue("channel").toString()), row.getValue("user_input").toString(), row.getValue("assistant_reply").toString(), row["corrected_variant_id"]?.toString(), events)
        }
    }
    fun count(): Int = store.transaction { query("SELECT COUNT(*) AS n FROM trajectory_turns").firstOrNull()?.get("n").let { (it as? Number)?.toInt() ?: 0 } }
    fun exportableCount(): Int = store.transaction { query("SELECT COUNT(*) AS n FROM trajectory_turns WHERE sample_bucket IN ('SFT_GOLD','HARD_NEGATIVE_PAIR') AND exported_batch_id IS NULL").firstOrNull()?.get("n").let { (it as? Number)?.toInt() ?: 0 } }
    fun clearAll(): Int = store.transaction {
        val removed = execute("DELETE FROM trajectory_turns")
        execute("DELETE FROM trajectory_export_batches")
        removed
    }
    fun markExported(batch: TrajectoryExportBatch, turnIds: List<String>) = store.transaction {
        execute("INSERT INTO trajectory_export_batches(batch_id,created_at_ms,row_count,sha256) VALUES(?,?,?,?)",listOf(batch.batchId,batch.createdAtMs,batch.rowCount,batch.sha256))
        turnIds.forEach { execute("UPDATE trajectory_turns SET exported_batch_id=? WHERE turn_id=?",listOf(batch.batchId,it)) }
    }
    private fun Map<String,Any?>.toRecord() = SanitizedTrajectoryRecord(turnId=getValue("turn_id").toString(),sessionId="",sequence=(getValue("sequence") as Number).toLong(),channel=TrajectoryChannel.valueOf(getValue("channel").toString()),createdAtMs=(getValue("created_at_ms") as Number).toLong(),userInput=getValue("user_input").toString(),assistantReply=getValue("assistant_reply").toString(),outcome=TrajectoryOutcome.valueOf(getValue("outcome").toString()),screenJsx=this["screen_jsx"]?.toString(),toolTraceJson=this["tool_trace_json"]?.toString(),compactIrJson=this["compact_ir_json"]?.toString(),modelSlot=ModelRoleSlot.fromWire(getValue("model_slot").toString()) ?: ModelRoleSlot.DEFAULT_CHAT,taintFlagged=(getValue("taint_flagged") as Number).toInt()!=0,facilityFault=(getValue("facility_fault") as Number).toInt()!=0,correctedVariantId=this["corrected_variant_id"]?.toString(),requestedWorkerAlias=this["requested_worker_alias"]?.toString(),effectiveWorkerAlias=this["effective_worker_alias"]?.toString(),requestedReasoningEffort=this["requested_reasoning_effort"]?.toString(),reasoningEffort=this["reasoning_effort"]?.toString(),dispatchClamped=(this["dispatch_clamped"] as? Number)?.toInt()==1,workerDispatchJson=this["worker_dispatch_json"]?.toString()?:"[]")
    companion object { fun sha256(value:String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) } }
}


private class AndroidTrajectorySqliteStore(context: Context) : SqliteStore, AutoCloseable {
    private val helper = object : SQLiteOpenHelper(context.applicationContext, "v2-trajectories.db", null, 1) {
        override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
        override fun onCreate(db: SQLiteDatabase) = Unit
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }.apply { setWriteAheadLoggingEnabled(true) }
    private val db = helper.writableDatabase
    init { check(db.isWriteAheadLoggingEnabled); check(db.rawQuery("PRAGMA foreign_keys", null).use { it.moveToFirst() && it.getInt(0) == 1 }) }
    override fun <T> transaction(block: SqliteTransaction.() -> T): T = synchronized(db) {
        check(!db.inTransaction()); db.beginTransactionNonExclusive()
        try { val result = AndroidTrajectoryTransaction(db).block(); db.setTransactionSuccessful(); result } finally { db.endTransaction() }
    }
    override fun close() { helper.close() }
    private class AndroidTrajectoryTransaction(private val db: SQLiteDatabase) : SqliteTransaction {
        override fun execute(sql: String, args: List<Any?>): Int = db.compileStatement(sql).use { s ->
            args.forEachIndexed { i, value -> val n=i+1; when(value) { null -> s.bindNull(n); is ByteArray -> s.bindBlob(n,value); is Number -> s.bindLong(n,value.toLong()); is Boolean -> s.bindLong(n,if(value) 1 else 0); else -> s.bindString(n,value.toString()) } }
            val verb=sql.trimStart().takeWhile(Char::isLetter).uppercase()
            if(verb in setOf("INSERT","UPDATE","DELETE","REPLACE")) s.executeUpdateDelete() else { s.execute(); 0 }
        }
        override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> = db.rawQuery(sql,args.map { it?.toString() }.toTypedArray()).use { c ->
            val out=mutableListOf<Map<String,Any?>>()
            while(c.moveToNext()) { val row=linkedMapOf<String,Any?>(); for(i in 0 until c.columnCount) row[c.getColumnName(i)]=when(c.getType(i)){Cursor.FIELD_TYPE_NULL->null;Cursor.FIELD_TYPE_INTEGER->c.getLong(i);Cursor.FIELD_TYPE_FLOAT->c.getDouble(i);Cursor.FIELD_TYPE_BLOB->c.getBlob(i);else->c.getString(i)}; out+=row }; out
        }
    }
}
