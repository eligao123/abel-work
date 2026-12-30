package org.mobileagent.v2.app.chat

import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.SqliteStore
import java.util.UUID

/**
 * Pure Kotlin SQLite store for explicit, user-confirmed wellness & dietary constraints.
 *
 * - Never written silently: callers only call [save] after a 1-tap user confirmation (`[记住]`).
 * - Stores concise, de-identified actionable constraints (no medical diagnosis or raw records).
 * - Supports both permanent (`expiresAtMs == 0L`) and temporary constraints (e.g. 7-day recovery).
 */
class UserWellnessProfileStore(
    private val store: SqliteStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    enum class WellnessSeverity { HARD_AVOID, SOFT_PREFER }

    data class WellnessConstraint(
        val id: String,
        val severity: WellnessSeverity,
        val constraintText: String,
        val expiresAtMs: Long,
        val enabled: Boolean,
        val createdAtMs: Long,
    )

    data class WellnessProposal(
        val severity: WellnessSeverity,
        val constraintText: String,
        val ttlDays: Int? = null,
        val accepted: Boolean = false,
    )

    init {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS user_wellness_constraints (
                   id TEXT PRIMARY KEY,
                   severity TEXT NOT NULL,
                   constraint_text TEXT NOT NULL,
                   expires_at_ms INTEGER NOT NULL DEFAULT 0,
                   enabled INTEGER NOT NULL DEFAULT 1,
                   created_at_ms INTEGER NOT NULL)""",
            )
        }
    }

    fun save(proposal: WellnessProposal): WellnessConstraint? {
        val cleaned = ChatHistoryStore.clean(proposal.constraintText)
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_CONSTRAINT_CHARS)
        if (cleaned.length < 2 || Gate1TaintScanner.containsTaint(cleaned)) return null
        val now = nowMs()
        val expiresAt = proposal.ttlDays?.takeIf { it > 0 }?.let { now + it * DAY_MS } ?: 0L
        val normalizedKey = cleaned.lowercase()
        return store.transaction {
            val existingRows = query("SELECT * FROM user_wellness_constraints")
            val match = existingRows.firstOrNull { (it["constraint_text"] as? String)?.trim()?.lowercase() == normalizedKey }
            if (match != null) {
                val id = match["id"] as String
                execute(
                    """UPDATE user_wellness_constraints
                       SET severity = ?, constraint_text = ?, expires_at_ms = ?, enabled = 1, created_at_ms = ?
                       WHERE id = ?""",
                    listOf(proposal.severity.name, cleaned, expiresAt, now, id),
                )
                return@transaction WellnessConstraint(id, proposal.severity, cleaned, expiresAt, true, now)
            }
            val active = existingRows
                .map(::decode)
                .filter { it.enabled && (it.expiresAtMs == 0L || it.expiresAtMs > now) }
                .sortedBy { it.createdAtMs }
            if (active.size >= MAX_ACTIVE_CONSTRAINTS) {
                val dropCount = active.size - MAX_ACTIVE_CONSTRAINTS + 1
                active.take(dropCount).forEach { old ->
                    execute("DELETE FROM user_wellness_constraints WHERE id = ?", listOf(old.id))
                }
            }
            val id = UUID.randomUUID().toString()
            execute(
                """INSERT INTO user_wellness_constraints
                   (id, severity, constraint_text, expires_at_ms, enabled, created_at_ms)
                   VALUES (?, ?, ?, ?, 1, ?)""",
                listOf(id, proposal.severity.name, cleaned, expiresAt, now),
            )
            WellnessConstraint(id, proposal.severity, cleaned, expiresAt, true, now)
        }
    }

    fun listActive(): List<WellnessConstraint> {
        val now = nowMs()
        return store.transaction {
            query(
                """SELECT * FROM user_wellness_constraints
                   WHERE enabled = 1 AND (expires_at_ms = 0 OR expires_at_ms > ?)
                   ORDER BY CASE severity WHEN 'HARD_AVOID' THEN 0 ELSE 1 END ASC, created_at_ms DESC""",
                listOf(now),
            ).map(::decode)
        }
    }

    fun listAll(): List<WellnessConstraint> = store.transaction {
        query(
            """SELECT * FROM user_wellness_constraints
               ORDER BY CASE severity WHEN 'HARD_AVOID' THEN 0 ELSE 1 END ASC, created_at_ms DESC""",
        ).map(::decode)
    }

    fun setEnabled(id: String, enabled: Boolean): Boolean = store.transaction {
        execute(
            "UPDATE user_wellness_constraints SET enabled = ? WHERE id = ?",
            listOf(if (enabled) 1 else 0, id),
        ) == 1
    }

    fun delete(id: String): Boolean = store.transaction {
        execute("DELETE FROM user_wellness_constraints WHERE id = ?", listOf(id)) == 1
    }

    fun formatPromptContext(maxChars: Int = DEFAULT_PROMPT_MAX_CHARS): String? {
        val active = listActive()
        if (active.isEmpty()) return null
        val hard = active.filter { it.severity == WellnessSeverity.HARD_AVOID }.map { it.constraintText }
        val soft = active.filter { it.severity == WellnessSeverity.SOFT_PREFER }.map { it.constraintText }
        val parts = buildList {
            if (hard.isNotEmpty()) add("硬禁忌：${hard.joinToString("、")}")
            if (soft.isNotEmpty()) add("偏好：${soft.joinToString("、")}")
        }
        val text = "$PROMPT_HEADER${parts.joinToString("；")}"
        return if (text.length <= maxChars) text else text.take(maxChars).trimEnd('、', '；', ' ')
    }

    private fun decode(row: Map<String, Any?>): WellnessConstraint {
        val severity = runCatching { WellnessSeverity.valueOf(row["severity"] as String) }
            .getOrDefault(WellnessSeverity.SOFT_PREFER)
        return WellnessConstraint(
            id = row["id"] as String,
            severity = severity,
            constraintText = row["constraint_text"] as String,
            expiresAtMs = (row["expires_at_ms"] as Number).toLong(),
            enabled = (row["enabled"] as Number).toInt() != 0,
            createdAtMs = (row["created_at_ms"] as Number).toLong(),
        )
    }

    companion object {
        const val MAX_ACTIVE_CONSTRAINTS = 12
        const val MAX_CONSTRAINT_CHARS = 36
        const val DEFAULT_PROMPT_MAX_CHARS = 180
        private const val DAY_MS = 86_400_000L
        private const val PROMPT_HEADER = "健康与饮食偏好（仅作日常饮食与选品参考，硬禁忌优先避开；不替代医疗建议）："
    }
}
