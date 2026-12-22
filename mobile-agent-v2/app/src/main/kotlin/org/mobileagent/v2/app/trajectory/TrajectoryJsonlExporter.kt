package org.mobileagent.v2.app.trajectory

import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.UUID

class TrajectoryJsonlExporter(private val store: SqliteTrajectoryStore, private val now: () -> Long = System::currentTimeMillis, private val runtimeSensitiveValues: () -> List<String> = { emptyList() }) {
    fun preview(): TrajectoryExportPreview {
        val secrets = runCatching(runtimeSensitiveValues).getOrDefault(emptyList())
        val rows = store.rows().filter { TrajectoryPersistability.isSafeExportRow(it, secrets) }
        val counts = TrajectorySampleBucket.entries.associateWith { b -> rows.count { it["sample_bucket"] == b.name } }
        val flags = mutableMapOf<String,Int>()
        rows.forEach { (it["redaction_flags"]?.toString() ?: "").split(',').filter(String::isNotBlank).forEach { f -> flags[f]=(flags[f]?:0)+1 } }
        val candidates = rows.filter { it["sample_bucket"] in setOf(TrajectorySampleBucket.SFT_GOLD.name,TrajectorySampleBucket.HARD_NEGATIVE_PAIR.name) }.shuffled().take(2).map { "${it["user_input"]} → ${it["assistant_reply"]}" }
        return TrajectoryExportPreview(rows.size,(rows.minOfOrNull { (it["created_at_ms"] as Number).toLong() }),(rows.maxOfOrNull { (it["created_at_ms"] as Number).toLong() }),counts,flags,candidates)
    }
    /**
     * [persist] runs before rows are marked exported: if the file cannot be written the exception propagates and the
     * rows stay exportable instead of being silently lost.
     */
    fun export(persist: ((TrajectoryExportBatch) -> Unit)? = null): TrajectoryExportBatch {
        val secrets = runCatching(runtimeSensitiveValues).getOrDefault(emptyList())
        val rows = store.rows().filter { TrajectoryPersistability.isSafeExportRow(it, secrets) && it["sample_bucket"] in setOf("SFT_GOLD","HARD_NEGATIVE_PAIR") && it["exported_batch_id"] == null }
        val lines = rows.map { row ->
            val dispatch = mapOf("modelSlot" to row["model_slot"], "requestedWorkerAlias" to row["requested_worker_alias"], "effectiveWorkerAlias" to row["effective_worker_alias"], "requestedReasoningEffort" to row["requested_reasoning_effort"], "effectiveReasoningEffort" to row["reasoning_effort"], "dispatchClamped" to ((row["dispatch_clamped"] as? Number)?.toInt()==1), "workerDispatches" to (StrictJsonCodec().parse(row["worker_dispatch_json"]?.toString() ?: "[]") as? List<*> ?: emptyList<Any>()))
            StrictJsonCodec.encode(mapOf("turnId" to row["turn_id"],"sequence" to row["sequence"],"channel" to row["channel"],"createdAtMs" to row["created_at_ms"],"userInput" to row["user_input"],"assistantReply" to row["assistant_reply"],"outcome" to row["outcome"],"qualityScore" to row["quality_score"],"sampleBucket" to row["sample_bucket"],"dispatch" to dispatch))
        }
        val jsonl=lines.joinToString("\n")
        val batch=TrajectoryExportBatch(UUID.randomUUID().toString(),now(),rows.size,SqliteTrajectoryStore.sha256(jsonl),jsonl)
        if(rows.isNotEmpty()) persist?.invoke(batch)
        if(rows.isNotEmpty()) store.markExported(batch,rows.map { it.getValue("turn_id").toString() })
        return batch
    }
}
