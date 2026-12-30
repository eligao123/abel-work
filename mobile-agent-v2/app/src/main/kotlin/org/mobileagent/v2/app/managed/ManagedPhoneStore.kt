package org.mobileagent.v2.app.managed

import android.content.Context
import android.content.SharedPreferences
import org.mobileagent.v2.app.AndroidSqliteStore
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction

/**
 * SQLite WAL-backed store for managed tasks and the bounded audit log.
 *
 * "Zero secrets" is enforced by the schema: there is no free-text column. Task rows carry
 * structured enums plus a validated package name; audit rows carry an enum event type and an
 * allow-listed reason code only. Raw notification copy / OTP codes / balances are never stored.
 */
class ManagedPhoneStore(
    private val store: SqliteStore,
    private val maxTasks: Int = DEFAULT_MAX_TASKS,
    private val maxAuditRows: Int = DEFAULT_MAX_AUDIT_ROWS,
) : AutoCloseable {
    init {
        require(maxTasks >= 1) { "maxTasks must be positive" }
        require(maxAuditRows >= 1) { "maxAuditRows must be positive" }
        store.transaction {
            execute(CREATE_TASKS_SQL)
            execute(CREATE_AUDIT_SQL)
        }
    }

    fun insertTask(task: ManagedTaskRecord): Boolean {
        val taskId = sanitizeCode(task.taskId, MAX_TASK_ID_LENGTH) ?: return false
        val targetPackage = ManagedPackageClassifier.normalizePackageName(task.targetPackage) ?: return false
        val errorCode = sanitizeCode(task.errorCode, MAX_REASON_LENGTH)
        val inserted = store.transaction {
            execute(
                "INSERT OR REPLACE INTO $TABLE_TASKS " +
                    "(task_id, created_at_ms, updated_at_ms, scheduled_at_ms, tier, action_kind, target_package, status, attempts, tokens_used, error_code) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                listOf(
                    taskId,
                    task.createdAtMs.coerceAtLeast(0L),
                    task.updatedAtMs.coerceAtLeast(0L),
                    task.scheduledAtMs.coerceAtLeast(0L),
                    task.tier.name,
                    task.actionKind.name,
                    targetPackage,
                    task.status.name,
                    task.attempts.coerceAtLeast(0),
                    task.tokensUsed.coerceAtLeast(0),
                    errorCode,
                ),
            )
            pruneLocked()
            query(
                "SELECT 1 AS ok FROM $TABLE_TASKS WHERE task_id = ?",
                listOf(taskId),
            ).isNotEmpty()
        }
        return inserted
    }

    fun updateTask(
        taskId: String,
        status: ManagedTaskStatus,
        updatedAtMs: Long,
        attempts: Int,
        tokensUsed: Int,
        errorCode: String?,
    ): Boolean {
        val id = sanitizeCode(taskId, MAX_TASK_ID_LENGTH) ?: return false
        return store.transaction {
            execute(
                "UPDATE $TABLE_TASKS SET status = ?, updated_at_ms = ?, attempts = ?, tokens_used = ?, error_code = ? WHERE task_id = ?",
                listOf(
                    status.name,
                    updatedAtMs.coerceAtLeast(0L),
                    attempts.coerceAtLeast(0),
                    tokensUsed.coerceAtLeast(0),
                    sanitizeCode(errorCode, MAX_REASON_LENGTH),
                    id,
                ),
            ) > 0
        }
    }

    fun getTask(taskId: String): ManagedTaskRecord? {
        val id = sanitizeCode(taskId, MAX_TASK_ID_LENGTH) ?: return null
        val rows = store.transaction {
            query("SELECT * FROM $TABLE_TASKS WHERE task_id = ?", listOf(id))
        }
        return rows.firstNotNullOfOrNull(::toTaskRecord)
    }

    fun listTasks(limit: Int = maxTasks): List<ManagedTaskRecord> {
        val take = limit.coerceAtLeast(0)
        if (take == 0) return emptyList()
        val rows = store.transaction {
            query(
                "SELECT * FROM $TABLE_TASKS ORDER BY updated_at_ms DESC, created_at_ms DESC, task_id ASC LIMIT ?",
                listOf(take),
            )
        }
        return rows.mapNotNull(::toTaskRecord)
    }

    fun appendAudit(event: ManagedAuditRecord): Long = store.transaction {
        execute(
            "INSERT INTO $TABLE_AUDIT (timestamp_ms, event_type, tier, task_id, action_kind, target_package, reason_code) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            listOf(
                event.timestampMs.coerceAtLeast(0L),
                event.eventType.name,
                event.tier.name,
                sanitizeCode(event.taskId, MAX_TASK_ID_LENGTH),
                event.actionKind?.name,
                event.targetPackage?.let(ManagedPackageClassifier::normalizePackageName),
                sanitizeCode(event.reasonCode, MAX_REASON_LENGTH),
            ),
        )
        pruneAuditLocked()
        val inserted = query("SELECT last_insert_rowid() AS id").firstOrNull()?.get("id").asLongOrZero()
        inserted
    }

    fun listAudit(limit: Int = DEFAULT_LIST_LIMIT): List<ManagedAuditRecord> {
        val take = limit.coerceAtLeast(0)
        if (take == 0) return emptyList()
        val rows = store.transaction {
            query("SELECT * FROM $TABLE_AUDIT ORDER BY id DESC LIMIT ?", listOf(take))
        }
        return rows.mapNotNull(::toAuditRecord)
    }

    fun countTasks(): Int = store.transaction {
        query("SELECT COUNT(*) AS c FROM $TABLE_TASKS").firstOrNull()?.get("c").asLongOrZero().toInt()
    }

    fun countAudit(): Int = store.transaction {
        query("SELECT COUNT(*) AS c FROM $TABLE_AUDIT").firstOrNull()?.get("c").asLongOrZero().toInt()
    }

    /** Applies bounded retention for both tables. Returns the number of pruned rows. */
    fun prune(): Int = store.transaction { pruneLocked() + pruneAuditLocked() }

    fun clearAll() {
        store.transaction {
            execute("DELETE FROM $TABLE_TASKS")
            execute("DELETE FROM $TABLE_AUDIT")
        }
    }

    override fun close() {
        (store as? AutoCloseable)?.let { runCatching { it.close() } }
    }

    private fun SqliteTransaction.pruneLocked(): Int {
        val count = query("SELECT COUNT(*) AS c FROM $TABLE_TASKS").firstOrNull()?.get("c").asLongOrZero().toInt()
        val excess = count - maxTasks
        if (excess <= 0) return 0
        return execute(
            "DELETE FROM $TABLE_TASKS WHERE task_id IN (" +
                "SELECT task_id FROM $TABLE_TASKS ORDER BY updated_at_ms ASC, created_at_ms ASC, task_id ASC LIMIT ?)",
            listOf(excess),
        )
    }

    private fun SqliteTransaction.pruneAuditLocked(): Int {
        val count = query("SELECT COUNT(*) AS c FROM $TABLE_AUDIT").firstOrNull()?.get("c").asLongOrZero().toInt()
        val excess = count - maxAuditRows
        if (excess <= 0) return 0
        return execute(
            "DELETE FROM $TABLE_AUDIT WHERE id IN (SELECT id FROM $TABLE_AUDIT ORDER BY id ASC LIMIT ?)",
            listOf(excess),
        )
    }

    private fun toTaskRecord(row: Map<String, Any?>): ManagedTaskRecord? {
        val taskId = sanitizeCode(row["task_id"] as? String, MAX_TASK_ID_LENGTH) ?: return null
        val actionKind = ManagedActionKind.fromStoredValue(row["action_kind"] as? String) ?: return null
        val status = ManagedTaskStatus.entries.firstOrNull { it.name == row["status"] } ?: return null
        val targetPackage = ManagedPackageClassifier.normalizePackageName(row["target_package"] as? String ?: "") ?: return null
        return ManagedTaskRecord(
            taskId = taskId,
            createdAtMs = row["created_at_ms"].asLongOrZero(),
            updatedAtMs = row["updated_at_ms"].asLongOrZero(),
            scheduledAtMs = row["scheduled_at_ms"].asLongOrZero(),
            tier = ManagedPhoneTier.fromStoredValue(row["tier"] as? String),
            actionKind = actionKind,
            targetPackage = targetPackage,
            status = status,
            attempts = row["attempts"].asLongOrZero().toInt(),
            tokensUsed = row["tokens_used"].asLongOrZero().toInt(),
            errorCode = sanitizeCode(row["error_code"] as? String, MAX_REASON_LENGTH),
        )
    }

    private fun toAuditRecord(row: Map<String, Any?>): ManagedAuditRecord? {
        val eventType = ManagedAuditEventType.entries.firstOrNull { it.name == row["event_type"] }
            ?: return null
        return ManagedAuditRecord(
            id = row["id"].asLongOrZero(),
            timestampMs = row["timestamp_ms"].asLongOrZero(),
            eventType = eventType,
            tier = ManagedPhoneTier.fromStoredValue(row["tier"] as? String),
            taskId = sanitizeCode(row["task_id"] as? String, MAX_TASK_ID_LENGTH),
            actionKind = ManagedActionKind.fromStoredValue(row["action_kind"] as? String),
            targetPackage = (row["target_package"] as? String)?.let(ManagedPackageClassifier::normalizePackageName),
            reasonCode = sanitizeCode(row["reason_code"] as? String, MAX_REASON_LENGTH),
        )
    }

    private fun Any?.asLongOrZero(): Long = (this as? Number)?.toLong() ?: 0L

    companion object {
        const val DB_NAME = "managed-phone.db"
        const val TABLE_TASKS = "managed_tasks"
        const val TABLE_AUDIT = "managed_audit_log"
        const val DEFAULT_MAX_TASKS = 60
        const val DEFAULT_MAX_AUDIT_ROWS = 400
        const val DEFAULT_LIST_LIMIT = 60
        private const val MAX_TASK_ID_LENGTH = 64
        private const val MAX_REASON_LENGTH = 48

        private val SAFE_CODE = Regex("""^[A-Za-z0-9_.:\-]+$""")

        private const val CREATE_TASKS_SQL =
            "CREATE TABLE IF NOT EXISTS $TABLE_TASKS (" +
                "task_id TEXT PRIMARY KEY NOT NULL, " +
                "created_at_ms INTEGER NOT NULL, " +
                "updated_at_ms INTEGER NOT NULL, " +
                "scheduled_at_ms INTEGER NOT NULL, " +
                "tier TEXT NOT NULL, " +
                "action_kind TEXT NOT NULL, " +
                "target_package TEXT NOT NULL, " +
                "status TEXT NOT NULL, " +
                "attempts INTEGER NOT NULL, " +
                "tokens_used INTEGER NOT NULL, " +
                "error_code TEXT)"

        private const val CREATE_AUDIT_SQL =
            "CREATE TABLE IF NOT EXISTS $TABLE_AUDIT (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "timestamp_ms INTEGER NOT NULL, " +
                "event_type TEXT NOT NULL, " +
                "tier TEXT NOT NULL, " +
                "task_id TEXT, " +
                "action_kind TEXT, " +
                "target_package TEXT, " +
                "reason_code TEXT)"

        /** Android entry point: AndroidSqliteStore enforces WAL (`isWriteAheadLoggingEnabled`). */
        fun open(context: Context): ManagedPhoneStore =
            ManagedPhoneStore(AndroidSqliteStore(context.applicationContext, DB_NAME))

        /** Allow-lists structured codes only; anything else is dropped (zero secrets). */
        fun sanitizeCode(raw: String?, maxLength: Int = MAX_REASON_LENGTH): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.length > maxLength) return null
            if (!SAFE_CODE.matches(trimmed)) return null
            return trimmed
        }
    }
}

/**
 * SharedPreferences configuration store for managed phone mode. Every load normalizes the
 * config (invalid packages dropped, prohibited action kinds stripped) so persisted state can
 * never widen the fail-closed policy.
 */
object ManagedPhonePrefsStore {
    const val PREFS_NAME = "mars_managed_phone"
    const val EXPERIENCE_PREFS_NAME = "mars_experience"

    private const val KEY_TIER = "tier"
    private const val KEY_EXPIRES_AT_MS = "expires_at_ms"
    private const val KEY_ALLOWED_PACKAGES = "allowed_packages"
    private const val KEY_ALLOWED_ACTIONS = "allowed_actions"
    private const val KEY_ENABLED_READ_ONLY_ACTIONS = "enabled_read_only_actions"

    fun load(context: Context): ManagedPhoneConfig =
        readFrom(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    fun save(context: Context, config: ManagedPhoneConfig): ManagedPhoneConfig {
        val normalized = config.normalized()
        writeTo(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit(),
            normalized,
        ).apply()
        return normalized
    }

    internal fun readFrom(prefs: SharedPreferences): ManagedPhoneConfig {
        val tier = ManagedPhoneTier.fromStoredValue(
            runCatching { prefs.getString(KEY_TIER, null) }.getOrNull(),
        )
        val expiresAtMs = runCatching { prefs.getLong(KEY_EXPIRES_AT_MS, 0L) }.getOrDefault(0L)
        val packages = runCatching { prefs.getStringSet(KEY_ALLOWED_PACKAGES, null) }
            .getOrNull()
            .orEmpty()
            .filterIsInstance<String>()
            .toSet()
        val actions = runCatching { prefs.getStringSet(KEY_ALLOWED_ACTIONS, null) }
            .getOrNull()
            .orEmpty()
            .filterIsInstance<String>()
            .mapNotNull(ManagedActionKind::fromStoredValue)
            .toSet()
        val storedReadOnlyActions = runCatching { prefs.getStringSet(KEY_ENABLED_READ_ONLY_ACTIONS, null) }
            .getOrNull()
        val readOnlyActions = storedReadOnlyActions?.filterIsInstance<String>()
            ?.mapNotNull(ManagedActionKind::fromStoredValue)
            ?.toSet()
            ?: ManagedActionKind.readOnlyKinds
        return ManagedPhoneConfig(
            tier = tier,
            expiresAtMs = expiresAtMs,
            allowedPackages = packages,
            allowedActions = actions,
            enabledReadOnlyActions = readOnlyActions,
        ).normalized()
    }

    internal fun writeTo(editor: SharedPreferences.Editor, config: ManagedPhoneConfig): SharedPreferences.Editor {
        val normalized = config.normalized()
        return editor
            .putString(KEY_TIER, normalized.tier.name)
            .putLong(KEY_EXPIRES_AT_MS, normalized.expiresAtMs)
            .putStringSet(KEY_ALLOWED_PACKAGES, normalized.allowedPackages.toSet())
            .putStringSet(KEY_ALLOWED_ACTIONS, normalized.allowedActions.map { it.name }.toSet())
            .putStringSet(KEY_ENABLED_READ_ONLY_ACTIONS, normalized.enabledReadOnlyActions.map { it.name }.toSet())
    }
}