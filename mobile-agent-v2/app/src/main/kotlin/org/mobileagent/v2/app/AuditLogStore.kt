package org.mobileagent.v2.app

import org.mobileagent.v2.kernel.LedgerState
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.SqliteStore

/** Durable, local audit trail for task steps. Values are intentionally plain metadata only. */
class AuditLogStore private constructor(
    private val store: SqliteStore,
    private val taskId: String?,
    private val stepOffset: Int,
) {
    constructor(store: SqliteStore) : this(store, null, 0)

    init {
        if (taskId == null) store.transaction { initialize(this) }
    }

    internal fun continueTask(taskId: String, previousAuditStep: Int) =
        AuditLogStore(store, taskId, previousAuditStep)

    data class Record(
        val sessionId: String,
        val step: Int,
        val timestampMs: Long,
        val packageName: String,
        val rawBytes: Int,
        val dehydratedBytes: Int,
        val gate1Status: String,
        val gate1Ms: Long,
        val slowBrainCalled: Boolean,
        val promptTokens: Long? = null,
        val completionTokens: Long? = null,
        val gate2Status: String? = null,
        val riskLevel: RiskLevel? = null,
        val actionId: String? = null,
        val actionSpecHash: String? = null,
        val attestationTier: String? = null,
        val ledgerState: LedgerState? = null,
        val detail: String? = null,
        val actionSummary: String? = null,
    )

    data class Session(
        val sessionId: String,
        val timestampMs: Long,
        val packageName: String,
        val steps: Int,
        val executedActions: Int,
        val status: String,
        val summary: String?,
        val startedAtMs: Long,
        val endedAtMs: Long?,
    )

    fun startSession(sessionId: String, nowMillis: Long) = store.transaction {
        if (taskId != null) {
            execute(
                "UPDATE v2_audit_sessions SET status='RUNNING', ended_at_ms=NULL, timestamp_ms=? WHERE session_id=?",
                listOf(nowMillis, taskId),
            )
            return@transaction
        }
        execute(
            """INSERT INTO v2_audit_sessions (session_id,timestamp_ms,started_at_ms,package_name,steps,executed_actions,status)
               VALUES(?,?,?,'',0,0,'RUNNING')""",
            listOf(sessionId, nowMillis, nowMillis),
        )
        pruneOldSessionsLocked(this, DEFAULT_MAX_SESSIONS)
        Unit
    }

    fun pruneOldSessions(maxSessions: Int = DEFAULT_MAX_SESSIONS): Int {
        require(maxSessions > 0)
        return store.transaction { pruneOldSessionsLocked(this, maxSessions) }
    }

    private fun pruneOldSessionsLocked(tx: org.mobileagent.v2.spi.SqliteTransaction, maxSessions: Int): Int {
        val expiredIds = tx.query(
            """SELECT session_id FROM v2_audit_sessions
               WHERE ended_at_ms IS NOT NULL
               ORDER BY timestamp_ms DESC, rowid DESC
               LIMIT -1 OFFSET ?""",
            listOf(maxSessions),
        ).map { it.text("session_id") }.filter { it.isNotBlank() }
        if (expiredIds.isEmpty()) return 0
        for (id in expiredIds) {
            tx.execute("DELETE FROM v2_audit_log WHERE session_id=?", listOf(id))
            tx.execute("DELETE FROM v2_audit_sessions WHERE session_id=?", listOf(id))
        }
        return expiredIds.size
    }

    /** Called once per process after ledger recovery, before accepting new work. */
    fun recoverInterrupted(nowMillis: Long) = store.transaction {
        // A crash can occur after the ledger commit but before the audit frame is finalized.
        val ledgerAvailable = query(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='action_ledger'",
        ).isNotEmpty()
        if (ledgerAvailable) {
            execute("""UPDATE v2_audit_log SET ledger_state=(
                       SELECT state FROM action_ledger WHERE action_id=v2_audit_log.action_id)
                       WHERE action_id IS NOT NULL AND session_id IN
                       (SELECT session_id FROM v2_audit_sessions WHERE ended_at_ms IS NULL)
                       AND EXISTS(SELECT 1 FROM action_ledger WHERE action_id=v2_audit_log.action_id)""")
            execute("""UPDATE v2_audit_log SET executed=1 WHERE ledger_state='EXECUTED' AND session_id IN
                     (SELECT session_id FROM v2_audit_sessions WHERE ended_at_ms IS NULL)""")
        }
        execute("""UPDATE v2_audit_sessions SET status='INTERRUPTED', ended_at_ms=?, timestamp_ms=?,
                  executed_actions=(SELECT COUNT(*) FROM v2_audit_log WHERE session_id=v2_audit_sessions.session_id AND executed=1)
                  WHERE ended_at_ms IS NULL""", listOf(nowMillis, nowMillis))
    }

    fun append(
        record: Record,
        sessionStatus: String = "RUNNING",
        actionExecuted: Boolean = record.ledgerState == LedgerState.EXECUTED,
        summary: String? = null,
        updatedAtMs: Long = record.timestampMs,
    ) = store.transaction {
        val auditId = taskId ?: record.sessionId
        val auditStep = stepOffset + record.step
        execute(
            """INSERT INTO v2_audit_log(
                session_id,step,timestamp_ms,package_name,raw_bytes,dehydrated_bytes,
                gate1_status,gate1_ms,slow_brain_called,prompt_tokens,completion_tokens,
                gate2_status,risk_level,action_id,action_spec_hash,attestation_tier,ledger_state,detail,executed,
                action_summary
            ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(session_id,step) DO UPDATE SET
                timestamp_ms=excluded.timestamp_ms,
                package_name=excluded.package_name,
                raw_bytes=excluded.raw_bytes,
                dehydrated_bytes=excluded.dehydrated_bytes,
                gate1_status=excluded.gate1_status,
                gate1_ms=excluded.gate1_ms,
                slow_brain_called=excluded.slow_brain_called,
                prompt_tokens=excluded.prompt_tokens,
                completion_tokens=excluded.completion_tokens,
                gate2_status=excluded.gate2_status,
                risk_level=excluded.risk_level,
                action_id=excluded.action_id,
                action_spec_hash=excluded.action_spec_hash,
                attestation_tier=excluded.attestation_tier,
                ledger_state=excluded.ledger_state,
                detail=excluded.detail,
                executed=excluded.executed,
                action_summary=excluded.action_summary""".trimIndent(),
            listOf(
                auditId, auditStep, record.timestampMs, record.packageName,
                record.rawBytes, record.dehydratedBytes, record.gate1Status, record.gate1Ms,
                if (record.slowBrainCalled) 1 else 0, record.promptTokens, record.completionTokens,
                record.gate2Status, record.riskLevel?.name, record.actionId, record.actionSpecHash,
                record.attestationTier, record.ledgerState?.name, record.detail, if (actionExecuted) 1 else 0,
                record.actionSummary,
            ),
        )
        execute(
            """INSERT INTO v2_audit_sessions(session_id,timestamp_ms,package_name,steps,executed_actions,status,summary,started_at_ms,ended_at_ms)
               VALUES(?,?,?,?,?,?,?,?,?)
               ON CONFLICT(session_id) DO UPDATE SET
                  timestamp_ms=excluded.timestamp_ms,package_name=excluded.package_name,steps=excluded.steps,
                  executed_actions=(SELECT COUNT(*) FROM v2_audit_log WHERE session_id=excluded.session_id AND executed=1),
                  status=excluded.status,summary=excluded.summary,ended_at_ms=excluded.ended_at_ms""".trimIndent(),
            listOf(auditId, updatedAtMs, record.packageName, auditStep,
                if (actionExecuted) 1 else 0, sessionStatus, summary, record.timestampMs,
                if (sessionStatus in Mode1HumanIntervention.NON_TERMINAL_AUDIT_STATUSES) null else updatedAtMs),
        )
        Unit
    }

    fun listRecent(limit: Int = 100): List<Record> {
        require(limit > 0)
        return store.transaction {
            query(
                "SELECT * FROM v2_audit_log ORDER BY timestamp_ms DESC, id DESC LIMIT ?",
                listOf(limit),
            ).map(::decode)
        }
    }

    internal fun updateTaskStatus(sessionId: String, status: String, summary: String?, nowMillis: Long) =
        store.transaction {
            execute(
                "UPDATE v2_audit_sessions SET status=?, summary=?, timestamp_ms=?, ended_at_ms=? WHERE session_id=?",
                listOf(status, summary, nowMillis, if (status in Mode1HumanIntervention.NON_TERMINAL_AUDIT_STATUSES) null else nowMillis, taskId ?: sessionId),
            )
        }

    fun forSession(sessionId: String): List<Record> = store.transaction {
        query(
            "SELECT * FROM v2_audit_log WHERE session_id=? ORDER BY step ASC, id ASC",
            listOf(sessionId),
        ).map(::decode)
    }

    internal data class ExportedStep(val record: Record, val executed: Boolean)

    internal fun exportStepsForSessions(sessionIds: List<String>, limit: Int = 2_000): List<ExportedStep> {
        require(limit >= 0)
        if (limit == 0) return emptyList()
        val ids = sessionIds.filterNot(String::isBlank).distinct()
        if (ids.isEmpty()) return emptyList()
        val placeholders = ids.joinToString(",") { "?" }
        return store.transaction {
            query(
                """SELECT * FROM v2_audit_log WHERE session_id IN ($placeholders)
                    ORDER BY timestamp_ms ASC, step ASC, id ASC LIMIT ?""".trimIndent(),
                ids + limit,
            ).map { row -> ExportedStep(decode(row), row.number("executed") != 0L) }
        }
    }

    fun sessions(limit: Int = 100): List<Session> {
        require(limit > 0)
        return store.transaction {
            query(
                "SELECT * FROM v2_audit_sessions ORDER BY timestamp_ms DESC, rowid DESC LIMIT ?",
                listOf(limit),
            ).map { row ->
                Session(
                    sessionId = row.text("session_id"),
                    timestampMs = row.number("timestamp_ms"),
                    packageName = row.text("package_name"),
                    steps = row.number("steps").toInt(),
                    executedActions = row.number("executed_actions").toInt(),
                    status = row.text("status"),
                    summary = row.optionalText("summary"),
                    startedAtMs = row.number("started_at_ms"),
                    endedAtMs = row.optionalNumber("ended_at_ms"),
                )
            }
        }
    }

    fun latestL2(): Record? = store.transaction {
        query(
            "SELECT * FROM v2_audit_log WHERE risk_level=? AND ledger_state=? ORDER BY timestamp_ms DESC, id DESC LIMIT 1",
            listOf(RiskLevel.L2_HIGH.name, LedgerState.EXECUTED.name),
        ).firstOrNull()?.let(::decode)
    }

    private fun initialize(tx: org.mobileagent.v2.spi.SqliteTransaction) {
        tx.execute(
            """CREATE TABLE IF NOT EXISTS v2_audit_sessions (
                session_id TEXT PRIMARY KEY, timestamp_ms INTEGER NOT NULL, package_name TEXT NOT NULL,
                steps INTEGER NOT NULL, executed_actions INTEGER NOT NULL, status TEXT NOT NULL, summary TEXT,
                started_at_ms INTEGER NOT NULL, ended_at_ms INTEGER
            )""".trimIndent(),
        )
        tx.execute(
            """CREATE TABLE IF NOT EXISTS v2_audit_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT NOT NULL,
                step INTEGER NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                package_name TEXT NOT NULL,
                raw_bytes INTEGER NOT NULL,
                dehydrated_bytes INTEGER NOT NULL,
                gate1_status TEXT NOT NULL,
                gate1_ms INTEGER NOT NULL,
                slow_brain_called INTEGER NOT NULL,
                prompt_tokens INTEGER,
                completion_tokens INTEGER,
                gate2_status TEXT,
                risk_level TEXT,
                action_id TEXT,
                action_spec_hash TEXT,
                attestation_tier TEXT,
                ledger_state TEXT,
                detail TEXT, executed INTEGER NOT NULL, action_summary TEXT, UNIQUE(session_id,step)
            )""".trimIndent(),
        )
        if (tx.query("PRAGMA table_info(v2_audit_log)").none { it["name"] == "action_summary" }) {
            tx.execute("ALTER TABLE v2_audit_log ADD COLUMN action_summary TEXT")
        }
        tx.execute("CREATE INDEX IF NOT EXISTS idx_v2_audit_log_time ON v2_audit_log(timestamp_ms DESC, id DESC)")
        tx.execute("CREATE INDEX IF NOT EXISTS idx_v2_audit_log_l2 ON v2_audit_log(risk_level, ledger_state, timestamp_ms DESC, id DESC)")
        tx.execute("CREATE INDEX IF NOT EXISTS idx_v2_audit_sessions_time ON v2_audit_sessions(timestamp_ms DESC)")
        tx.execute("CREATE INDEX IF NOT EXISTS idx_v2_audit_sessions_open ON v2_audit_sessions(ended_at_ms)")
    }

    companion object {
        const val DEFAULT_MAX_SESSIONS = 200
    }

    private fun decode(row: Map<String, Any?>): Record = Record(
        sessionId = row.text("session_id"),
        step = row.number("step").toInt(),
        timestampMs = row.number("timestamp_ms"),
        packageName = row.text("package_name"),
        rawBytes = row.number("raw_bytes").toInt(),
        dehydratedBytes = row.number("dehydrated_bytes").toInt(),
        gate1Status = row.text("gate1_status"),
        gate1Ms = row.number("gate1_ms"),
        slowBrainCalled = row.number("slow_brain_called") != 0L,
        promptTokens = row.optionalNumber("prompt_tokens"),
        completionTokens = row.optionalNumber("completion_tokens"),
        gate2Status = row.optionalText("gate2_status"),
        riskLevel = row.optionalText("risk_level")?.let(RiskLevel::valueOf),
        actionId = row.optionalText("action_id"),
        actionSpecHash = row.optionalText("action_spec_hash"),
        attestationTier = row.optionalText("attestation_tier"),
        ledgerState = row.optionalText("ledger_state")?.let(LedgerState::valueOf),
        detail = row.optionalText("detail"),
        actionSummary = row.optionalText("action_summary"),
    )

    private fun Map<String, Any?>.text(key: String): String = get(key)?.toString() ?: ""
    private fun Map<String, Any?>.optionalText(key: String): String? = get(key)?.toString()
    private fun Map<String, Any?>.number(key: String): Long = (get(key) as? Number)?.toLong() ?: get(key)?.toString()?.toLongOrNull() ?: 0L
    private fun Map<String, Any?>.optionalNumber(key: String): Long? = get(key)?.let { (it as? Number)?.toLong() ?: it.toString().toLongOrNull() }
}
