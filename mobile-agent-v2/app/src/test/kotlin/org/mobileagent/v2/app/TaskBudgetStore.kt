package org.mobileagent.v2.app

import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction

/** In-memory budget, audit and pending approval writes for single-task JVM fixtures. */
internal class TaskBudgetStore : SqliteStore {
    data class AuditWrite(val step: Int, val detail: String?, val executed: Boolean)

    val auditWrites = mutableListOf<AuditWrite>()
    private val row = linkedMapOf<String, Any?>()
    private val pending = mutableMapOf<String, MutableMap<String, Any?>>()
    private val tx = object : SqliteTransaction {
        override fun execute(sql: String, args: List<Any?>): Int = when {
            sql.startsWith("CREATE ") || sql.startsWith("ALTER ") ||
                sql.startsWith("UPDATE action_ledger SET state = 'RECOVERED_UNCERTAIN_HALTED'") -> 0
            sql.startsWith("INSERT OR IGNORE INTO action_ledger") -> {
                val columns = listOf(
                    "action_id", "session_id", "capture_fingerprint", "action_spec_hash", "monotonic_deadline_nanos", "state",
                )
                if (pending.putIfAbsent(args.first() as String, columns.zip(args).toMap().toMutableMap()) == null) 1 else 0
            }
            sql.startsWith("UPDATE action_ledger SET state=?,payload=?,signature=?") -> {
                val action = pending[args[3]]
                val boundFields = listOf(
                    "session_id", "capture_fingerprint", "action_spec_hash", "monotonic_deadline_nanos", "state",
                )
                if (action != null && boundFields.map(action::get) == args.drop(4)) {
                    action["state"] = args[0]
                    1
                } else 0
            }
            sql == "UPDATE action_ledger SET state=? WHERE action_id=? AND state IN (?,?)" -> {
                val action = pending[args[1]]
                if (action != null && action["state"] in args.drop(2)) {
                    action["state"] = args[0]
                    1
                } else 0
            }
            sql.startsWith("INSERT INTO v2_audit_sessions") -> 1
            sql.startsWith("INSERT INTO v2_audit_log") -> {
                auditWrites += AuditWrite(args[1] as Int, args[17] as String?, args[18] == 1)
                1
            }
            sql.startsWith("INSERT INTO v2_budget(") -> {
                row.putAll(mapOf("task_steps" to 1L, "daily_steps" to 1L, "task_tokens" to 0L, "daily_tokens" to 0L))
                1
            }
            sql.startsWith("UPDATE v2_budget SET task_steps") -> update("task_steps", "daily_steps", args)
            sql.startsWith("UPDATE v2_budget SET task_tokens") -> update("task_tokens", "daily_tokens", args)
            else -> error("Unexpected write: $sql")
        }

        override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> = when {
            sql == "PRAGMA table_info(v2_audit_log)" || "FROM v2_audit_sessions" in sql -> emptyList()
            "FROM v2_budget_flags" in sql -> emptyList()
            "FROM v2_budget " in sql -> if (row.isEmpty()) emptyList() else listOf(row.toMap())
            "FROM action_ledger WHERE action_id=?" in sql -> listOfNotNull(pending[args.single()]?.toMap())
            else -> error("Unexpected query: $sql")
        }
    }

    override fun <T> transaction(block: SqliteTransaction.() -> T): T = tx.block()

    private fun update(taskKey: String, dailyKey: String, args: List<Any?>): Int {
        row[taskKey] = args[0]
        row[dailyKey] = args[1]
        return 1
    }
}
