package org.mobileagent.v2.app.world

import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale

class WorldTransitionCasStore(private val store: SqliteStore) {
    /**
     * Optional post-append listener invoked by [WorldTransitionRecorder] after a row is committed.
     * Kept on the store so the runtime can feed the in-process micro world model without adding
     * constructor parameters to the frozen orchestrator.
     */
    internal var onRecorded: ((WorldTransitionRecord) -> Unit)? = null

    /** Returns a stateless view over the same SQLite database with [listener] attached. */
    internal fun withOnRecorded(listener: ((WorldTransitionRecord) -> Unit)?): WorldTransitionCasStore =
        WorldTransitionCasStore(store).also { it.onRecorded = listener }

    private val schema by lazy {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS v2_world_transitions (
                    seq INTEGER PRIMARY KEY AUTOINCREMENT,
                    entry_id TEXT NOT NULL UNIQUE,
                    prev_entry_hash TEXT NOT NULL,
                    session_id TEXT NOT NULL,
                    task_id TEXT NOT NULL,
                    step_index INTEGER NOT NULL,
                    recorded_at_ms INTEGER NOT NULL,
                    monotonic_nanos INTEGER NOT NULL,
                    plan_goal_summary TEXT,
                    active_step_index INTEGER,
                    active_step_title TEXT,
                    active_step_status TEXT,
                    active_target_app TEXT,
                    completed_steps INTEGER NOT NULL,
                    total_steps INTEGER NOT NULL,
                    recovery_count INTEGER NOT NULL,
                    last_recovery_reason TEXT,
                    before_package TEXT,
                    before_surface_fingerprint TEXT,
                    before_node_count INTEGER,
                    before_raw_bytes INTEGER,
                    before_dehydrated_bytes INTEGER,
                    before_ui_summary TEXT,
                    action_id TEXT,
                    action_kind TEXT,
                    action_target_summary TEXT,
                    gate1_status TEXT NOT NULL,
                    gate2_status TEXT,
                    risk_level TEXT,
                    prompt_tokens INTEGER,
                    completion_tokens INTEGER,
                    after_package TEXT,
                    after_surface_fingerprint TEXT,
                    after_node_count INTEGER,
                    after_ui_summary TEXT,
                    outcome_code TEXT NOT NULL,
                    surface_changed INTEGER NOT NULL CHECK (surface_changed IN (0, 1)),
                    package_changed INTEGER NOT NULL CHECK (package_changed IN (0, 1)),
                    transition_delta_summary TEXT NOT NULL,
                    tainted INTEGER NOT NULL CHECK (tainted IN (0, 1)),
                    content_hash TEXT NOT NULL UNIQUE
                )""",
            )
            execute("CREATE INDEX IF NOT EXISTS v2_world_transitions_session_step ON $TABLE (session_id, step_index)")
            // The INTEGER PRIMARY KEY already indexes seq.
            Unit
        }
    }

    private fun ensureSchema() = schema

    fun append(record: WorldTransitionRecord): WorldTransitionRecord {
        val sanitized = WorldLedgerSanitizer.sanitize(record)
        ensureSchema()
        return store.transaction {
            val tip = query("SELECT seq, content_hash FROM $TABLE ORDER BY seq DESC LIMIT 1").singleOrNull()
            val previousSeq = tip?.requiredLong("seq") ?: 0L
            check(previousSeq == sequenceWatermark()) { "world transition sequence gap at tip" }
            val chained = sanitized.copy(
                seq = Math.addExact(previousSeq, 1L),
                prevEntryHash = tip?.requiredText("content_hash") ?: GENESIS,
            )
            val fields = chained.hashFields()
            val contentHash = hash(fields.values)
            val placeholders = List(fields.size + 1) { "?" }.joinToString(",")
            check(
                execute(
                    "INSERT INTO $TABLE (${fields.keys.joinToString(",")},content_hash) VALUES ($placeholders)",
                    fields.values.toList() + contentHash,
                ) == 1,
            ) { "world transition insert failed" }
            chained.copy(contentHash = contentHash)
        }
    }

    fun verifyChainIntegrity(): ChainVerificationResult {
        ensureSchema()
        val (rows, watermark) = store.transaction {
            query("SELECT * FROM $TABLE ORDER BY seq") to sequenceWatermark()
        }
        var verified = 0L
        var previousHash = GENESIS
        for (row in rows) {
            val expectedSeq = verified + 1L
            val record = runCatching { row.toRecord() }.getOrElse {
                return ChainVerificationResult(false, verified, row["seq"].asLong() ?: expectedSeq, "invalid row")
            }
            if (record.seq != expectedSeq) {
                return ChainVerificationResult(false, verified, expectedSeq, "missing sequence")
            }
            if (record.prevEntryHash != previousHash) {
                return ChainVerificationResult(false, verified, record.seq, "previous hash mismatch")
            }
            if (record.contentHash != hash(record.hashFields().values)) {
                return ChainVerificationResult(false, verified, record.seq, "content hash mismatch")
            }
            previousHash = record.contentHash
            verified++
        }
        if (watermark != verified) {
            return ChainVerificationResult(false, verified, verified + 1L, "sequence watermark mismatch")
        }
        return ChainVerificationResult(true, verified)
    }

    fun listCleanTriplets(limit: Int, afterSeq: Long = 0): List<WorldTransitionRecord> {
        require(limit >= 0 && afterSeq >= 0)
        ensureSchema()
        return store.transaction {
            query(
                "SELECT * FROM $TABLE WHERE $CLEAN AND seq > ? ORDER BY seq LIMIT ?",
                listOf(afterSeq, limit),
            ).map { it.toRecord() }
        }
    }

    fun listForSessions(sessionIds: List<String>, limit: Int = 500): List<WorldTransitionRecord> {
        require(limit >= 0)
        if (limit == 0) return emptyList()
        val ids = sessionIds.filterNot(String::isBlank).distinct()
        if (ids.isEmpty()) return emptyList()
        val placeholders = ids.joinToString(",") { "?" }
        ensureSchema()
        return store.transaction {
            query(
                "SELECT * FROM (SELECT * FROM $TABLE WHERE session_id IN ($placeholders) ORDER BY seq DESC LIMIT ?) ORDER BY seq ASC",
                ids + limit,
            ).map { it.toRecord() }
        }
    }

    fun countCleanTriplets(): Long {
        ensureSchema()
        return store.transaction {
            query("SELECT COUNT(*) AS count FROM $TABLE WHERE $CLEAN").single().requiredLong("count")
        }
    }

    private fun SqliteTransaction.sequenceWatermark(): Long? {
        val rows = query("SELECT seq FROM sqlite_sequence WHERE name = ?", listOf(TABLE))
        return if (rows.isEmpty()) 0L else rows.singleOrNull()?.get("seq").asLong()
    }

    companion object {
        private const val TABLE = "v2_world_transitions"
        private const val CLEAN = "tainted = 0 AND gate1_status = 'PASS'"
        private const val GENESIS = "GENESIS"
        private const val HASH_VERSION = "v2-world-transition/1"

        /** Fields follow the same order in scripts/export_world_triplets.py. */
        private fun WorldTransitionRecord.hashFields(): Map<String, Any?> = linkedMapOf(
            "seq" to seq,
            "entry_id" to entryId,
            "prev_entry_hash" to prevEntryHash,
            "session_id" to sessionId,
            "task_id" to taskId,
            "step_index" to stepIndex,
            "recorded_at_ms" to recordedAtMs,
            "monotonic_nanos" to monotonicNanos,
            "plan_goal_summary" to taskPlan.planGoalSummary,
            "active_step_index" to taskPlan.activeStepIndex,
            "active_step_title" to taskPlan.activeStepTitle,
            "active_step_status" to taskPlan.activeStepStatus,
            "active_target_app" to taskPlan.activeTargetApp,
            "completed_steps" to taskPlan.completedSteps,
            "total_steps" to taskPlan.totalSteps,
            "recovery_count" to taskPlan.recoveryCount,
            "last_recovery_reason" to taskPlan.lastRecoveryReason,
            "before_package" to beforePackage,
            "before_surface_fingerprint" to beforeSurfaceFingerprint,
            "before_node_count" to beforeNodeCount,
            "before_raw_bytes" to beforeRawBytes,
            "before_dehydrated_bytes" to beforeDehydratedBytes,
            "before_ui_summary" to beforeUiSummary,
            "action_id" to actionId,
            "action_kind" to actionKind,
            "action_target_summary" to actionTargetSummary,
            "gate1_status" to gate1Status,
            "gate2_status" to gate2Status,
            "risk_level" to riskLevel,
            "prompt_tokens" to promptTokens,
            "completion_tokens" to completionTokens,
            "after_package" to afterPackage,
            "after_surface_fingerprint" to afterSurfaceFingerprint,
            "after_node_count" to afterNodeCount,
            "after_ui_summary" to afterUiSummary,
            "outcome_code" to outcomeCode,
            "surface_changed" to surfaceChanged.toInt(),
            "package_changed" to packageChanged.toInt(),
            "transition_delta_summary" to transitionDeltaSummary,
            "tainted" to tainted.toInt(),
        )

        // Version and each non-null value are UTF-8 preceded by a signed 32-bit
        // big-endian byte length. Null is -1. Integers use decimal ASCII.
        private fun hash(fields: Collection<Any?>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val length = ByteBuffer.allocate(Int.SIZE_BYTES)
            for (field in listOf(HASH_VERSION) + fields) {
                val bytes = field?.toString()?.toByteArray(Charsets.UTF_8)
                length.putInt(0, bytes?.size ?: -1)
                digest.update(length.array())
                if (bytes != null) digest.update(bytes)
            }
            return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        private fun Map<String, Any?>.toRecord() = WorldTransitionRecord(
            seq = requiredLong("seq"),
            entryId = requiredText("entry_id"),
            prevEntryHash = requiredText("prev_entry_hash"),
            contentHash = requiredText("content_hash"),
            sessionId = requiredText("session_id"),
            taskId = requiredText("task_id"),
            stepIndex = requiredInt("step_index"),
            recordedAtMs = requiredLong("recorded_at_ms"),
            monotonicNanos = requiredLong("monotonic_nanos"),
            taskPlan = TaskPlanSlice(
                planGoalSummary = text("plan_goal_summary"),
                activeStepIndex = int("active_step_index"),
                activeStepTitle = text("active_step_title"),
                activeStepStatus = text("active_step_status"),
                activeTargetApp = text("active_target_app"),
                completedSteps = requiredInt("completed_steps"),
                totalSteps = requiredInt("total_steps"),
                recoveryCount = requiredInt("recovery_count"),
                lastRecoveryReason = text("last_recovery_reason"),
            ),
            beforePackage = text("before_package"),
            beforeSurfaceFingerprint = text("before_surface_fingerprint"),
            beforeNodeCount = int("before_node_count"),
            beforeRawBytes = int("before_raw_bytes"),
            beforeDehydratedBytes = int("before_dehydrated_bytes"),
            beforeUiSummary = text("before_ui_summary"),
            actionId = text("action_id"),
            actionKind = text("action_kind"),
            actionTargetSummary = text("action_target_summary"),
            gate1Status = requiredText("gate1_status"),
            gate2Status = text("gate2_status"),
            riskLevel = text("risk_level"),
            promptTokens = long("prompt_tokens"),
            completionTokens = long("completion_tokens"),
            afterPackage = text("after_package"),
            afterSurfaceFingerprint = text("after_surface_fingerprint"),
            afterNodeCount = int("after_node_count"),
            afterUiSummary = text("after_ui_summary"),
            outcomeCode = requiredText("outcome_code"),
            surfaceChanged = boolean("surface_changed"),
            packageChanged = boolean("package_changed"),
            transitionDeltaSummary = requiredText("transition_delta_summary"),
            tainted = boolean("tainted"),
        )

        private fun Map<String, Any?>.text(column: String): String? = getValue(column)?.let {
            checkNotNull(it as? String) { "invalid $column" }
        }

        private fun Map<String, Any?>.requiredText(column: String): String = checkNotNull(text(column))

        private fun Any?.asLong(): Long? = when (this) {
            is Long -> this
            is Int -> toLong()
            else -> null
        }

        private fun Map<String, Any?>.long(column: String): Long? = getValue(column)?.let {
            checkNotNull(it.asLong()) { "invalid $column" }
        }

        private fun Map<String, Any?>.requiredLong(column: String): Long = checkNotNull(long(column))

        private fun Map<String, Any?>.int(column: String): Int? = long(column)?.let {
            check(it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "invalid $column" }
            it.toInt()
        }

        private fun Map<String, Any?>.requiredInt(column: String): Int = checkNotNull(int(column))

        private fun Map<String, Any?>.boolean(column: String): Boolean = when (requiredInt(column)) {
            0 -> false
            1 -> true
            else -> error("invalid $column")
        }

        private fun Boolean.toInt(): Int = if (this) 1 else 0
    }
}
