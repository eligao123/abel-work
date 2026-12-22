package org.mobileagent.v2.app.memory

import org.mobileagent.v2.app.ConsumerPreferenceMemory
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction

enum class WorkstreamStatus { ACTIVE, PAUSED, DONE, ARCHIVED }

data class WorkstreamState(
    val workstreamId: String,
    val title: String,
    val status: WorkstreamStatus,
    val pinned: Boolean,
    val goalSummary: String,
    val currentCheckpoint: String,
    val nextAction: String,
    val hardConstraints: String,
    val memoryNamespace: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

data class WorkstreamDraft(
    val workstreamId: String,
    val title: String,
    val status: WorkstreamStatus = WorkstreamStatus.ACTIVE,
    val pinned: Boolean = false,
    val goalSummary: String = "",
    val currentCheckpoint: String = "",
    val nextAction: String = "",
    val hardConstraints: String = "",
    val memoryNamespace: String = DEFAULT_MEMORY_NAMESPACE,
) {
    companion object {
        const val DEFAULT_MEMORY_NAMESPACE = "ns_general"
    }
}

sealed class WorkstreamWriteResult {
    data class Accepted(val state: WorkstreamState) : WorkstreamWriteResult()
    data class Rejected(val reason: String) : WorkstreamWriteResult()
}

/** Durable active-workstream ledger with Fail-Closed field validation. */
class WorkstreamStateStore(
    private val store: SqliteStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    init {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS workstream_states (
                    workstream_id TEXT PRIMARY KEY NOT NULL,
                    title TEXT NOT NULL,
                    status TEXT NOT NULL,
                    pinned INTEGER NOT NULL DEFAULT 0,
                    goal_summary TEXT NOT NULL,
                    current_checkpoint TEXT NOT NULL,
                    next_action TEXT NOT NULL,
                    hard_constraints TEXT NOT NULL,
                    memory_namespace TEXT NOT NULL DEFAULT 'ns_general',
                    created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL
                )""",
            )
            execute(
                """CREATE INDEX IF NOT EXISTS idx_workstream_status_pinned_updated
                   ON workstream_states(status, pinned, updated_at_ms)""",
            )
        }
    }

    fun upsert(draft: WorkstreamDraft): WorkstreamWriteResult {
        val cleaned = sanitize(draft) ?: return WorkstreamWriteResult.Rejected(rejectReason(draft))
        val timestamp = nowMs()
        return store.transaction {
            val existing = query(
                "SELECT * FROM workstream_states WHERE workstream_id = ?",
                listOf(cleaned.workstreamId),
            ).firstOrNull()?.let(::rowToState)
            val state = WorkstreamState(
                workstreamId = cleaned.workstreamId,
                title = cleaned.title,
                status = cleaned.status,
                pinned = cleaned.pinned,
                goalSummary = cleaned.goalSummary,
                currentCheckpoint = cleaned.currentCheckpoint,
                nextAction = cleaned.nextAction,
                hardConstraints = cleaned.hardConstraints,
                memoryNamespace = cleaned.memoryNamespace,
                createdAtMs = existing?.createdAtMs ?: timestamp,
                updatedAtMs = timestamp,
            )
            if (existing == null) {
                execute(
                    """INSERT INTO workstream_states(
                       workstream_id, title, status, pinned, goal_summary, current_checkpoint,
                       next_action, hard_constraints, memory_namespace, created_at_ms, updated_at_ms)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    listOf(
                        state.workstreamId, state.title, state.status.name, if (state.pinned) 1 else 0,
                        state.goalSummary, state.currentCheckpoint, state.nextAction, state.hardConstraints,
                        state.memoryNamespace, state.createdAtMs, state.updatedAtMs,
                    ),
                )
            } else {
                execute(
                    """UPDATE workstream_states SET title = ?, status = ?, pinned = ?, goal_summary = ?,
                       current_checkpoint = ?, next_action = ?, hard_constraints = ?, memory_namespace = ?,
                       updated_at_ms = ? WHERE workstream_id = ?""",
                    listOf(
                        state.title, state.status.name, if (state.pinned) 1 else 0, state.goalSummary,
                        state.currentCheckpoint, state.nextAction, state.hardConstraints,
                        state.memoryNamespace, state.updatedAtMs, state.workstreamId,
                    ),
                )
            }
            WorkstreamWriteResult.Accepted(state)
        }
    }

    fun get(workstreamId: String): WorkstreamState? = store.transaction {
        query("SELECT * FROM workstream_states WHERE workstream_id = ?", listOf(workstreamId))
            .firstOrNull()?.let(::rowToState)
    }

    fun list(status: WorkstreamStatus? = null): List<WorkstreamState> = store.transaction {
        val rows = if (status == null) {
            query("SELECT * FROM workstream_states ORDER BY pinned DESC, updated_at_ms DESC, workstream_id ASC")
        } else {
            query(
                """SELECT * FROM workstream_states WHERE status = ?
                   ORDER BY pinned DESC, updated_at_ms DESC, workstream_id ASC""",
                listOf(status.name),
            )
        }
        rows.map(::rowToState)
    }

    fun listPinnedActive(limit: Int = 3): List<WorkstreamState> =
        if (limit <= 0) emptyList() else list(WorkstreamStatus.ACTIVE).filter { it.pinned }.take(limit)

    fun setPinned(workstreamId: String, pinned: Boolean): Boolean = store.transaction {
        execute(
            "UPDATE workstream_states SET pinned = ?, updated_at_ms = ? WHERE workstream_id = ?",
            listOf(if (pinned) 1 else 0, nowMs(), workstreamId),
        ) > 0
    }

    fun updateStatus(workstreamId: String, status: WorkstreamStatus): Boolean = store.transaction {
        execute(
            "UPDATE workstream_states SET status = ?, updated_at_ms = ? WHERE workstream_id = ?",
            listOf(status.name, nowMs(), workstreamId),
        ) > 0
    }

    fun delete(workstreamId: String): Boolean = store.transaction {
        execute("DELETE FROM workstream_states WHERE workstream_id = ?", listOf(workstreamId)) > 0
    }

    private fun sanitize(draft: WorkstreamDraft): WorkstreamDraft? {
        val id = draft.workstreamId.trim()
        if (!ID_REGEX.matches(id)) return null
        val namespace = draft.memoryNamespace.trim()
        if (!NAMESPACE_REGEX.matches(namespace)) return null
        val fields = listOf(
            draft.title.trim(), draft.goalSummary.trim(), draft.currentCheckpoint.trim(),
            draft.nextAction.trim(), draft.hardConstraints.trim(),
        )
        if (fields[0].isEmpty()) return null
        if (fields[0].length > MAX_TITLE_CHARS || fields[1].length > MAX_GOAL_CHARS ||
            fields[2].length > MAX_CHECKPOINT_CHARS || fields[3].length > MAX_NEXT_ACTION_CHARS ||
            fields[4].length > MAX_CONSTRAINTS_CHARS
        ) return null
        val all = listOf(id, namespace) + fields
        if (all.any { containsUnsafe(it) }) return null
        return draft.copy(
            workstreamId = id,
            title = fields[0],
            goalSummary = fields[1],
            currentCheckpoint = fields[2],
            nextAction = fields[3],
            hardConstraints = fields[4],
            memoryNamespace = namespace,
        )
    }

    private fun rejectReason(draft: WorkstreamDraft): String {
        val id = draft.workstreamId.trim()
        if (!ID_REGEX.matches(id)) return REASON_INVALID_ID
        if (!NAMESPACE_REGEX.matches(draft.memoryNamespace.trim())) return REASON_INVALID_NAMESPACE
        val fields = listOf(
            draft.title.trim(), draft.goalSummary.trim(), draft.currentCheckpoint.trim(),
            draft.nextAction.trim(), draft.hardConstraints.trim(),
        )
        if (fields[0].isEmpty()) return REASON_INVALID_FIELD
        if (fields[0].length > MAX_TITLE_CHARS || fields[1].length > MAX_GOAL_CHARS ||
            fields[2].length > MAX_CHECKPOINT_CHARS || fields[3].length > MAX_NEXT_ACTION_CHARS ||
            fields[4].length > MAX_CONSTRAINTS_CHARS
        ) return REASON_FIELD_TOO_LONG
        val all = listOf(id, draft.memoryNamespace.trim()) + fields
        return when {
            all.any(Gate1TaintScanner::containsTaint) -> REASON_TAINTED_CONTENT
            all.any(ConsumerPreferenceMemory::hasSensitiveOrTaintedContent) -> REASON_SENSITIVE_CONTENT
            all.any { SensitiveTextRedactor.redact(it) != it } -> REASON_SENSITIVE_CONTENT
            else -> REASON_INVALID_FIELD
        }
    }

    private fun containsUnsafe(value: String): Boolean =
        Gate1TaintScanner.containsTaint(value) ||
            ConsumerPreferenceMemory.hasSensitiveOrTaintedContent(value) ||
            SensitiveTextRedactor.redact(value) != value

    private fun rowToState(row: Map<String, Any?>): WorkstreamState = WorkstreamState(
        workstreamId = row["workstream_id"].toString(),
        title = row["title"].toString(),
        status = runCatching { WorkstreamStatus.valueOf(row["status"].toString()) }
            .getOrDefault(WorkstreamStatus.PAUSED),
        pinned = (row["pinned"] as? Number)?.toInt() == 1,
        goalSummary = row["goal_summary"].toString(),
        currentCheckpoint = row["current_checkpoint"].toString(),
        nextAction = row["next_action"].toString(),
        hardConstraints = row["hard_constraints"].toString(),
        memoryNamespace = row["memory_namespace"].toString(),
        createdAtMs = (row["created_at_ms"] as? Number)?.toLong() ?: 0L,
        updatedAtMs = (row["updated_at_ms"] as? Number)?.toLong() ?: 0L,
    )

    companion object {
        const val MAX_TITLE_CHARS = 60
        const val MAX_GOAL_CHARS = 160
        const val MAX_CHECKPOINT_CHARS = 240
        const val MAX_NEXT_ACTION_CHARS = 200
        const val MAX_CONSTRAINTS_CHARS = 240
        const val REASON_INVALID_ID = "INVALID_WORKSTREAM_ID"
        const val REASON_INVALID_NAMESPACE = "INVALID_MEMORY_NAMESPACE"
        const val REASON_INVALID_FIELD = "INVALID_FIELD"
        const val REASON_FIELD_TOO_LONG = "FIELD_TOO_LONG"
        const val REASON_TAINTED_CONTENT = "TAINTED_CONTENT"
        const val REASON_SENSITIVE_CONTENT = "SENSITIVE_CONTENT"
        private val ID_REGEX = Regex("[a-z0-9_-]{2,48}")
        private val NAMESPACE_REGEX = Regex("ns_[a-z0-9_]+")
    }
}