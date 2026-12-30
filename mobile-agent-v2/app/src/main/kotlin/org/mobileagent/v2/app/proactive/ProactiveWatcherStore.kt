package org.mobileagent.v2.app.proactive

import org.mobileagent.v2.app.ConsumerPreferenceMemory
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.spi.SqliteStore
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

enum class WatcherKind {
    DAILY_BRIEF,
    REMINDER,
    URL_CHANGE,
    HOST_WATCHER;

    val labelZh: String
        get() = when (this) {
            DAILY_BRIEF -> "每日简报"
            REMINDER -> "定时提醒"
            URL_CHANGE -> "网页变化追踪"
            HOST_WATCHER -> "宿主机守望"
        }
}

data class ProactiveWatcher(
    val watcherId: String,
    val title: String,
    val kind: WatcherKind,
    val target: String,
    val intervalMinutes: Int,
    val enabled: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastCheckedAtMs: Long? = null,
    val lastStatus: String = "",
    val lastSummary: String = "",
    val lastAlertAtMs: Long? = null,
    val consecutiveFailures: Int = 0,
    val baselineSha256: String? = null,
    val workstreamId: String? = null,
)

data class ProactiveWatcherDraft(
    val watcherId: String,
    val title: String,
    val kind: WatcherKind,
    val target: String = "",
    val intervalMinutes: Int = ProactiveWatcherStore.DEFAULT_INTERVAL_MINUTES,
    val enabled: Boolean = true,
    val workstreamId: String? = null,
)

data class ProactiveAlert(
    val alertId: String,
    val watcherId: String,
    val title: String,
    val summary: String,
    val createdAtMs: Long,
    val dedupeKey: String,
)

sealed class ProactiveWatcherWriteResult {
    data class Accepted(val watcher: ProactiveWatcher) : ProactiveWatcherWriteResult()
    data class Rejected(val reason: String) : ProactiveWatcherWriteResult()
}

object ProactiveDigest {
    fun sha256Hex(value: String): String = sha256Hex(value.toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
    }
}

/**
 * Strict Fail-Closed URL policy for read-only URL watchers.
 * Only absolute https URLs without userinfo or private/local targets are allowed.
 */
object ProactiveUrlPolicy {
    fun isAllowedHttpsUrl(raw: String): Boolean {
        val value = raw.trim()
        if (value.isEmpty() || value.length > ProactiveWatcherStore.MAX_TARGET_CHARS) return false
        if (value.any { Character.isISOControl(it) || it.isWhitespace() }) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (!uri.isAbsolute || !uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.rawUserInfo != null) return false
        val authority = uri.rawAuthority ?: return false
        if (authority.contains("@")) return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (host.isEmpty()) return false
        if (uri.port != -1 && (uri.port < 1 || uri.port > 65535)) return false
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return false
        if (host.startsWith("[") && host.endsWith("]")) {
            return isAllowedIpv6Literal(host.substring(1, host.length - 1))
        }
        if (host.contains(':')) return isAllowedIpv6Literal(host)
        if (host.all { it.isDigit() || it == '.' }) return isAllowedIpv4Literal(host)
        if (host.contains("0x")) return false
        if (!host.contains('.')) return false
        return host.matches(Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$"))
    }

    private fun isAllowedIpv4Literal(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (index in 0 until 4) {
            val part = parts[index]
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part.startsWith('0')) return false
            if (!part.all(Char::isDigit)) return false
            val value = part.toIntOrNull() ?: return false
            if (value !in 0..255) return false
            octets[index] = value
        }
        val a = octets[0]
        val b = octets[1]
        val c = octets[2]
        if (a == 0 || a == 10 || a == 127) return false
        if (a == 169 && b == 254) return false
        if (a == 172 && b in 16..31) return false
        if (a == 192 && b == 168) return false
        if (a == 100 && b in 64..127) return false
        if (a == 192 && b == 0 && c == 0) return false
        if (a == 198 && (b == 18 || b == 19)) return false
        if (a >= 224) return false
        return true
    }

    private fun isAllowedIpv6Literal(literal: String): Boolean {
        if (literal.isEmpty() || literal.contains('%')) return false
        val address = runCatching { InetAddress.getByName(literal) }.getOrNull() ?: return false
        if (address !is Inet6Address) return false
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        val bytes = address.address
        val first = bytes[0].toInt() and 0xFF
        if ((first and 0xFE) == 0xFC) return false
        if (first == 0xFE && ((bytes[1].toInt() and 0xC0) == 0x80)) return false
        val mapped = (0..9).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF
        if (mapped) {
            val a = bytes[12].toInt() and 0xFF
            val b = bytes[13].toInt() and 0xFF
            val c = bytes[14].toInt() and 0xFF
            val d = bytes[15].toInt() and 0xFF
            return isAllowedIpv4Literal("$a.$b.$c.$d")
        }
        return true
    }
}

/** SQLite-backed proactive watcher ledger with Fail-Closed input validation and alert dedupe. */
class ProactiveWatcherStore(
    private val store: SqliteStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    private var onWatchersChanged: ((List<ProactiveWatcher>) -> Unit)? = null

    fun setOnWatchersChangedListener(listener: ((List<ProactiveWatcher>) -> Unit)?) {
        onWatchersChanged = listener
    }

    private fun notifyWatchersChanged() {
        val listener = onWatchersChanged ?: return
        runCatching { listener(list()) }
    }

    init {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS proactive_watchers (
                    watcher_id TEXT PRIMARY KEY NOT NULL,
                    title TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    target TEXT NOT NULL,
                    interval_minutes INTEGER NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL,
                    last_checked_at_ms INTEGER,
                    last_status TEXT NOT NULL DEFAULT '',
                    last_summary TEXT NOT NULL DEFAULT '',
                    last_alert_at_ms INTEGER,
                    consecutive_failures INTEGER NOT NULL DEFAULT 0,
                    baseline_sha256 TEXT,
                    workstream_id TEXT
                )""",
            )
            val watcherColumns = query("PRAGMA table_info(proactive_watchers)")
                .mapNotNull { it["name"]?.toString() }
                .toSet()
            if ("workstream_id" !in watcherColumns) {
                execute("ALTER TABLE proactive_watchers ADD COLUMN workstream_id TEXT")
            }
            execute(
                """CREATE INDEX IF NOT EXISTS idx_proactive_watchers_workstream
                   ON proactive_watchers(workstream_id)""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS proactive_alerts (
                    alert_id TEXT PRIMARY KEY NOT NULL,
                    watcher_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    summary TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    dedupe_key TEXT NOT NULL
                )""",
            )
            execute(
                """CREATE UNIQUE INDEX IF NOT EXISTS idx_proactive_alerts_dedupe
                   ON proactive_alerts(dedupe_key)""",
            )
            execute(
                """CREATE INDEX IF NOT EXISTS idx_proactive_alerts_created
                   ON proactive_alerts(created_at_ms DESC)""",
            )
        }
    }

    fun upsert(draft: ProactiveWatcherDraft): ProactiveWatcherWriteResult {
        validateDraft(draft)?.let { return ProactiveWatcherWriteResult.Rejected(it) }
        val cleaned = sanitize(draft)
        val timestamp = nowMs()
        val result = store.transaction {
            val existing = query(
                "SELECT * FROM proactive_watchers WHERE watcher_id = ?",
                listOf(cleaned.watcherId),
            ).firstOrNull()?.let(::rowToWatcher)
            if (existing == null) {
                val count = (query("SELECT COUNT(*) AS c FROM proactive_watchers")
                    .firstOrNull()?.get("c") as? Number)?.toInt() ?: 0
                if (count >= MAX_WATCHERS) {
                    return@transaction ProactiveWatcherWriteResult.Rejected(REASON_LIMIT_EXCEEDED)
                }
            }
            val state = if (existing == null) {
                ProactiveWatcher(
                    watcherId = cleaned.watcherId,
                    title = cleaned.title,
                    kind = cleaned.kind,
                    target = cleaned.target,
                    intervalMinutes = cleaned.intervalMinutes,
                    enabled = cleaned.enabled,
                    createdAtMs = timestamp,
                    updatedAtMs = timestamp,
                    workstreamId = cleaned.workstreamId,
                )
            } else {
                val targetChanged = existing.kind != cleaned.kind || existing.target != cleaned.target
                existing.copy(
                    title = cleaned.title,
                    kind = cleaned.kind,
                    target = cleaned.target,
                    intervalMinutes = cleaned.intervalMinutes,
                    enabled = cleaned.enabled,
                    updatedAtMs = timestamp,
                    lastCheckedAtMs = if (targetChanged) null else existing.lastCheckedAtMs,
                    lastStatus = if (targetChanged) "" else existing.lastStatus,
                    lastSummary = if (targetChanged) "" else existing.lastSummary,
                    lastAlertAtMs = if (targetChanged) null else existing.lastAlertAtMs,
                    consecutiveFailures = if (targetChanged) 0 else existing.consecutiveFailures,
                    baselineSha256 = if (targetChanged) null else existing.baselineSha256,
                    workstreamId = cleaned.workstreamId,
                )
            }
            if (existing == null) {
                execute(
                    """INSERT INTO proactive_watchers(
                       watcher_id, title, kind, target, interval_minutes, enabled, created_at_ms, updated_at_ms,
                       last_checked_at_ms, last_status, last_summary, last_alert_at_ms, consecutive_failures,
                       baseline_sha256, workstream_id)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    listOf(
                        state.watcherId, state.title, state.kind.name, state.target, state.intervalMinutes,
                        if (state.enabled) 1 else 0, state.createdAtMs, state.updatedAtMs, state.lastCheckedAtMs,
                        state.lastStatus, state.lastSummary, state.lastAlertAtMs, state.consecutiveFailures,
                        state.baselineSha256, state.workstreamId,
                    ),
                )
            } else {
                execute(
                    """UPDATE proactive_watchers SET title = ?, kind = ?, target = ?, interval_minutes = ?,
                       enabled = ?, updated_at_ms = ?, last_checked_at_ms = ?, last_status = ?, last_summary = ?,
                       last_alert_at_ms = ?, consecutive_failures = ?, baseline_sha256 = ?, workstream_id = ?
                       WHERE watcher_id = ?""",
                    listOf(
                        state.title, state.kind.name, state.target, state.intervalMinutes,
                        if (state.enabled) 1 else 0, state.updatedAtMs, state.lastCheckedAtMs, state.lastStatus,
                        state.lastSummary, state.lastAlertAtMs, state.consecutiveFailures, state.baselineSha256,
                        state.workstreamId, state.watcherId,
                    ),
                )
            }
            ProactiveWatcherWriteResult.Accepted(state)
        }
        if (result is ProactiveWatcherWriteResult.Accepted) {
            notifyWatchersChanged()
        }
        return result
    }

    fun get(watcherId: String): ProactiveWatcher? {
        val id = watcherId.trim()
        if (!ID_REGEX.matches(id)) return null
        return store.transaction {
            query("SELECT * FROM proactive_watchers WHERE watcher_id = ?", listOf(id))
                .firstOrNull()?.let(::rowToWatcher)
        }
    }

    fun list(): List<ProactiveWatcher> = store.transaction {
        query("SELECT * FROM proactive_watchers ORDER BY created_at_ms DESC, watcher_id ASC")
            .map(::rowToWatcher)
    }

    fun listForWorkstream(workstreamId: String): List<ProactiveWatcher> {
        val id = workstreamId.trim()
        if (!WORKSTREAM_ID_REGEX.matches(id)) return emptyList()
        return store.transaction {
            query(
                """SELECT * FROM proactive_watchers WHERE workstream_id = ?
                   ORDER BY created_at_ms DESC, watcher_id ASC""",
                listOf(id),
            ).map(::rowToWatcher)
        }
    }

    fun countForWorkstream(workstreamId: String): Int {
        val id = workstreamId.trim()
        if (!WORKSTREAM_ID_REGEX.matches(id)) return 0
        return store.transaction {
            (query(
                "SELECT COUNT(*) AS c FROM proactive_watchers WHERE workstream_id = ?",
                listOf(id),
            ).firstOrNull()?.get("c") as? Number)?.toInt() ?: 0
        }
    }

    fun clearWorkstreamLink(workstreamId: String): Int {
        val id = workstreamId.trim()
        if (!WORKSTREAM_ID_REGEX.matches(id)) return 0
        return store.transaction {
            execute(
                "UPDATE proactive_watchers SET workstream_id = NULL WHERE workstream_id = ?",
                listOf(id),
            )
        }
    }

    fun setEnabled(watcherId: String, enabled: Boolean): Boolean {
        val id = watcherId.trim()
        if (!ID_REGEX.matches(id)) return false
        val updated = store.transaction {
            execute(
                "UPDATE proactive_watchers SET enabled = ?, updated_at_ms = ? WHERE watcher_id = ?",
                listOf(if (enabled) 1 else 0, nowMs(), id),
            ) > 0
        }
        if (updated) notifyWatchersChanged()
        return updated
    }

    fun delete(watcherId: String): Boolean {
        val id = watcherId.trim()
        if (!ID_REGEX.matches(id)) return false
        val deleted = store.transaction {
            val removed = execute("DELETE FROM proactive_watchers WHERE watcher_id = ?", listOf(id)) > 0
            if (removed) execute("DELETE FROM proactive_alerts WHERE watcher_id = ?", listOf(id))
            removed
        }
        if (deleted) notifyWatchersChanged()
        return deleted
    }

    /**
     * Inserts a sanitized alert unless its dedupe key was already recorded.
     * Returns true only when a new alert row was written; evicts oldest rows beyond [MAX_ALERTS].
     */
    fun recordAlert(alert: ProactiveAlert): Boolean {
        val watcherId = alert.watcherId.trim()
        if (!ID_REGEX.matches(watcherId)) return false
        val title = sanitizeAlertTitle(alert.title)
        val summary = sanitizeSummary(alert.summary).ifEmpty { "（无摘要）" }
        val dedupeKey = collapse(alert.dedupeKey).take(MAX_DEDUPE_KEY_CHARS)
            .ifEmpty { "$watcherId:${alert.createdAtMs}" }
        val alertId = collapse(alert.alertId).take(64).ifEmpty { "pa_" + ProactiveDigest.sha256Hex(dedupeKey).take(24) }
        return store.transaction {
            val inserted = execute(
                """INSERT OR IGNORE INTO proactive_alerts(
                   alert_id, watcher_id, title, summary, created_at_ms, dedupe_key)
                   VALUES (?, ?, ?, ?, ?, ?)""",
                listOf(alertId, watcherId, title, summary, alert.createdAtMs, dedupeKey),
            )
            if (inserted > 0) {
                execute(
                    """DELETE FROM proactive_alerts WHERE alert_id NOT IN (
                       SELECT alert_id FROM proactive_alerts
                       ORDER BY created_at_ms DESC, alert_id DESC LIMIT $MAX_ALERTS)""",
                )
            }
            inserted > 0
        }
    }

    fun listAlerts(limit: Int = MAX_ALERTS): List<ProactiveAlert> {
        if (limit <= 0) return emptyList()
        val bounded = limit.coerceAtMost(MAX_ALERTS)
        return store.transaction {
            query(
                """SELECT * FROM proactive_alerts
                   ORDER BY created_at_ms DESC, alert_id DESC LIMIT ?""",
                listOf(bounded),
            ).map(::rowToAlert)
        }
    }

    /**
     * Replaces the run snapshot fields for [watcherId]. Callers pass the complete new baseline and
     * alert timestamp explicitly (read the watcher first) so stale values are never silently kept.
     */
    fun markRun(
        watcherId: String,
        checkedAtMs: Long,
        status: String,
        summary: String,
        baselineSha256: String? = null,
        alertAtMs: Long? = null,
        consecutiveFailures: Int = 0,
    ): ProactiveWatcher? {
        val id = watcherId.trim()
        if (!ID_REGEX.matches(id)) return null
        val cleanStatus = collapse(status).uppercase(Locale.ROOT).take(32)
        val cleanSummary = sanitizeSummary(summary).take(MAX_SUMMARY_CHARS)
        val cleanBaseline = baselineSha256?.trim()?.lowercase(Locale.ROOT)?.takeIf(::isSha256Hex)
        val failures = consecutiveFailures.coerceAtLeast(0)
        return store.transaction {
            val existing = query("SELECT * FROM proactive_watchers WHERE watcher_id = ?", listOf(id))
                .firstOrNull()?.let(::rowToWatcher) ?: return@transaction null
            val updated = existing.copy(
                lastCheckedAtMs = checkedAtMs,
                lastStatus = cleanStatus,
                lastSummary = cleanSummary,
                lastAlertAtMs = alertAtMs,
                consecutiveFailures = failures,
                baselineSha256 = cleanBaseline,
                updatedAtMs = maxOf(existing.updatedAtMs, checkedAtMs),
            )
            execute(
                """UPDATE proactive_watchers SET last_checked_at_ms = ?, last_status = ?, last_summary = ?,
                   last_alert_at_ms = ?, consecutive_failures = ?, baseline_sha256 = ?, updated_at_ms = ?
                   WHERE watcher_id = ?""",
                listOf(
                    updated.lastCheckedAtMs, updated.lastStatus, updated.lastSummary, updated.lastAlertAtMs,
                    updated.consecutiveFailures, updated.baselineSha256, updated.updatedAtMs, updated.watcherId,
                ),
            )
            updated
        }
    }

    private fun sanitize(draft: ProactiveWatcherDraft): ProactiveWatcherDraft {
        val interval = if (draft.intervalMinutes <= 0) {
            DEFAULT_INTERVAL_MINUTES
        } else {
            draft.intervalMinutes.coerceIn(MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES)
        }
        val normalizedWorkstream = draft.workstreamId?.trim()?.takeIf { it.isNotEmpty() }
        return draft.copy(
            watcherId = draft.watcherId.trim(),
            title = draft.title.trim(),
            target = draft.target.trim(),
            intervalMinutes = interval,
            workstreamId = normalizedWorkstream,
        )
    }

    private fun validateDraft(draft: ProactiveWatcherDraft): String? {
        val id = draft.watcherId.trim()
        if (!ID_REGEX.matches(id)) return REASON_INVALID_ID
        val workstreamId = draft.workstreamId?.trim()
        if (!workstreamId.isNullOrEmpty() && !WORKSTREAM_ID_REGEX.matches(workstreamId)) {
            return REASON_INVALID_WORKSTREAM_ID
        }
        val title = draft.title.trim()
        if (title.isEmpty() || title.length > MAX_TITLE_CHARS || title.any(Character::isISOControl)) {
            return REASON_INVALID_TITLE
        }
        val target = draft.target.trim()
        if (target.length > MAX_TARGET_CHARS || target.any(Character::isISOControl)) return REASON_INVALID_TARGET
        val fields = listOf(title, target)
        if (fields.any { Gate1TaintScanner.containsTaint(it) }) return REASON_TAINTED_CONTENT
        if (fields.any { ConsumerPreferenceMemory.hasSensitiveOrTaintedContent(it) }) return REASON_SENSITIVE_CONTENT
        if (fields.any { SensitiveTextRedactor.redact(it) != it }) return REASON_SENSITIVE_CONTENT
        if (draft.kind == WatcherKind.URL_CHANGE && !ProactiveUrlPolicy.isAllowedHttpsUrl(target)) {
            return REASON_INVALID_TARGET
        }
        return null
    }

    private fun rowToWatcher(row: Map<String, Any?>): ProactiveWatcher = ProactiveWatcher(
        watcherId = row["watcher_id"].toString(),
        title = row["title"].toString(),
        kind = runCatching { WatcherKind.valueOf(row["kind"].toString()) }.getOrDefault(WatcherKind.REMINDER),
        target = row["target"]?.toString().orEmpty(),
        intervalMinutes = (row["interval_minutes"] as? Number)?.toInt() ?: DEFAULT_INTERVAL_MINUTES,
        enabled = (row["enabled"] as? Number)?.toInt() == 1,
        createdAtMs = (row["created_at_ms"] as? Number)?.toLong() ?: 0L,
        updatedAtMs = (row["updated_at_ms"] as? Number)?.toLong() ?: 0L,
        lastCheckedAtMs = (row["last_checked_at_ms"] as? Number)?.toLong(),
        lastStatus = row["last_status"]?.toString().orEmpty(),
        lastSummary = row["last_summary"]?.toString().orEmpty(),
        lastAlertAtMs = (row["last_alert_at_ms"] as? Number)?.toLong(),
        consecutiveFailures = (row["consecutive_failures"] as? Number)?.toInt() ?: 0,
        baselineSha256 = row["baseline_sha256"]?.toString()?.takeIf(::isSha256Hex),
        workstreamId = row["workstream_id"]?.toString()?.trim()?.takeIf {
            it.isNotEmpty() && WORKSTREAM_ID_REGEX.matches(it)
        },
    )

    private fun rowToAlert(row: Map<String, Any?>): ProactiveAlert = ProactiveAlert(
        alertId = row["alert_id"].toString(),
        watcherId = row["watcher_id"].toString(),
        title = row["title"]?.toString().orEmpty(),
        summary = row["summary"]?.toString().orEmpty(),
        createdAtMs = (row["created_at_ms"] as? Number)?.toLong() ?: 0L,
        dedupeKey = row["dedupe_key"]?.toString().orEmpty(),
    )

    companion object {
        const val MAX_WATCHERS = 20
        const val MAX_ALERTS = 50
        const val MAX_TITLE_CHARS = 60
        const val MAX_TARGET_CHARS = 512
        const val MAX_SUMMARY_CHARS = 240
        const val MAX_ALERT_TITLE_CHARS = 60
        const val MAX_DEDUPE_KEY_CHARS = 200
        const val DEFAULT_INTERVAL_MINUTES = 60
        const val MIN_INTERVAL_MINUTES = 15
        const val MAX_INTERVAL_MINUTES = 1440
        const val REASON_INVALID_ID = "INVALID_WATCHER_ID"
        const val REASON_INVALID_TITLE = "INVALID_TITLE"
        const val REASON_INVALID_TARGET = "INVALID_TARGET"
        const val REASON_INVALID_WORKSTREAM_ID = "INVALID_WORKSTREAM_ID"
        const val REASON_LIMIT_EXCEEDED = "WATCHER_LIMIT_EXCEEDED"
        const val REASON_TAINTED_CONTENT = "TAINTED_CONTENT"
        const val REASON_SENSITIVE_CONTENT = "SENSITIVE_CONTENT"
        const val SAFE_SUMMARY_PLACEHOLDER = "内容已脱敏（含敏感或污点信息）"

        private val ID_REGEX = Regex("^[a-z0-9_-]{2,48}$")
        private val WORKSTREAM_ID_REGEX = Regex("^[a-z0-9_-]{2,48}$")
        private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")
        private val WHITESPACE = Regex("\\s+")

        private fun isSha256Hex(value: String): Boolean = SHA256_REGEX.matches(value)

        private fun collapse(raw: String): String {
            val mapped = buildString(raw.length) {
                raw.forEach { ch -> if (Character.isISOControl(ch)) append(' ') else append(ch) }
            }
            return WHITESPACE.replace(mapped, " ").trim()
        }

        /** Sanitizes an alert title: strips control chars, redacts secrets, never keeps tainted text. */
        fun sanitizeAlertTitle(raw: String): String {
            val cleaned = collapse(raw)
            if (cleaned.isEmpty() || Gate1TaintScanner.containsTaint(cleaned)) return "主动守望提醒"
            val redacted = SensitiveTextRedactor.redact(cleaned)
            if (Gate1TaintScanner.containsTaint(redacted)) return "主动守望提醒"
            return redacted.take(MAX_ALERT_TITLE_CHARS)
        }

        /** Sanitizes a summary: strips control chars, hides tainted text, redacts secrets before truncation. */
        fun sanitizeSummary(raw: String, maxChars: Int = MAX_SUMMARY_CHARS): String {
            val cleaned = collapse(raw)
            if (cleaned.isEmpty()) return ""
            if (Gate1TaintScanner.containsTaint(cleaned)) return SAFE_SUMMARY_PLACEHOLDER
            val redacted = SensitiveTextRedactor.redact(cleaned)
            if (Gate1TaintScanner.containsTaint(redacted)) return SAFE_SUMMARY_PLACEHOLDER
            return redacted.take(maxChars)
        }
    }
}