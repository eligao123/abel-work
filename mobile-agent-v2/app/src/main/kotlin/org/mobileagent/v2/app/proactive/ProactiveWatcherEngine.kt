package org.mobileagent.v2.app.proactive

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.kernel.Gate1TaintScanner
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection

data class ProactiveHttpResponse(
    val statusCode: Int,
    val body: ByteArray? = null,
    val finalUrl: String = "",
    val error: String? = null,
    val contentType: String? = null,
)

data class ProactiveCheckResult(
    val watcherId: String,
    val status: ProactiveCheckStatus,
    val summary: String,
    val changed: Boolean,
    val baselineSha256: String?,
    val alert: ProactiveAlert?,
    val checkedAtMs: Long,
)

enum class ProactiveCheckStatus {
    BASELINE,
    UNCHANGED,
    CHANGED,
    REMINDER,
    BRIEF,
    HOST_ALERT,
    FAILED,
    BLOCKED,
    SKIPPED_ESTOP,
    SKIPPED_RUNNING,
}

data class HostAlertSnapshot(
    val hostAlertId: String,
    val title: String,
    val summary: String,
    val createdAtMs: Long = 0L,
)

/** Bounded, read-only HTTPS GET implementation with manual SSRF-checked redirect handling. */
object ProactiveFetcher {
    const val MAX_BODY_BYTES = 64 * 1024
    const val TIMEOUT_MS = 10_000
    const val MAX_REDIRECTS = 3
    const val ERROR_URL_BLOCKED = "URL_BLOCKED"

    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    fun fetchHttps(url: String): ProactiveHttpResponse {
        if (!ProactiveUrlPolicy.isAllowedHttpsUrl(url)) {
            return ProactiveHttpResponse(0, null, url, ERROR_URL_BLOCKED)
        }
        var current = url
        var redirects = 0
        while (true) {
            val connection = runCatching {
                URI(current).toURL().openConnection() as? HttpsURLConnection
            }.getOrNull() ?: return ProactiveHttpResponse(0, null, current, "CONNECT_FAILED")
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Accept", "text/html,text/plain;q=0.9,*/*;q=0.1")
                connection.setRequestProperty("User-Agent", "AbelProactiveWatcher/1.0")
                val code = connection.responseCode
                if (code in REDIRECT_CODES) {
                    val location = connection.getHeaderField("Location")?.trim().orEmpty()
                    if (location.isEmpty()) {
                        return ProactiveHttpResponse(code, null, current, "REDIRECT_NO_LOCATION")
                    }
                    val next = runCatching { URI(current).resolve(location).toString() }.getOrNull()
                        ?: return ProactiveHttpResponse(code, null, current, "REDIRECT_INVALID")
                    if (!ProactiveUrlPolicy.isAllowedHttpsUrl(next)) {
                        return ProactiveHttpResponse(code, null, current, "REDIRECT_BLOCKED")
                    }
                    redirects += 1
                    if (redirects > MAX_REDIRECTS) {
                        return ProactiveHttpResponse(code, null, current, "TOO_MANY_REDIRECTS")
                    }
                    current = next
                    continue
                }
                if (code !in 200..299) {
                    return ProactiveHttpResponse(code, null, current, "HTTP_$code", connection.contentType)
                }
                val stream = connection.inputStream
                    ?: return ProactiveHttpResponse(code, null, current, "EMPTY_RESPONSE", connection.contentType)
                val body = runCatching { readBounded(stream, MAX_BODY_BYTES) }.getOrNull()
                    ?: return ProactiveHttpResponse(code, null, current, "READ_FAILED", connection.contentType)
                return ProactiveHttpResponse(code, body, current, null, connection.contentType)
            } catch (_: Exception) {
                return ProactiveHttpResponse(0, null, current, "NETWORK_ERROR")
            } finally {
                runCatching { connection.disconnect() }
            }
        }
    }

    internal fun readBounded(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        stream.use { input ->
            while (total < maxBytes) {
                val read = input.read(buffer, 0, minOf(buffer.size, maxBytes - total))
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
        }
        return out.toByteArray()
    }
}

/**
 * Pure-Kotlin L0 read-only proactive evaluator. It never performs OS control actions,
 * payments or any outbound writes; the only outbound operation is the optional bounded
 * HTTPS GET for [WatcherKind.URL_CHANGE].
 */
class ProactiveWatcherEngine(
    private val store: ProactiveWatcherStore,
    private val fetcher: (String) -> ProactiveHttpResponse = ProactiveFetcher::fetchHttps,
    private val pinnedWorkstreamsProvider: () -> List<WorkstreamState> = { emptyList() },
    onAlertEmitted: (ProactiveAlert) -> Unit = {},
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val gate1: Gate1TaintScanner = Gate1TaintScanner(),
) {
    @Volatile
    private var alertListener: (ProactiveAlert) -> Unit = onAlertEmitted

    @Volatile
    private var hostWatcherSyncer: ((ProactiveWatcher) -> Int)? = null

    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    /** Replaces the alert listener when the UI layer attaches a dynamic-island / notification sink. */
    fun setOnAlertEmitted(listener: (ProactiveAlert) -> Unit) {
        alertListener = listener
    }

    /** Optional host-side watcher alert syncer; `null` restores the snapshot-only placeholder. */
    fun setHostWatcherSyncer(syncer: ((ProactiveWatcher) -> Int)?) {
        hostWatcherSyncer = syncer
    }

    fun listWatchers(): List<ProactiveWatcher> = store.list()

    fun latestAlerts(limit: Int = 10): List<ProactiveAlert> = store.listAlerts(limit)

    fun upsertWatcher(draft: ProactiveWatcherDraft): ProactiveWatcherWriteResult = store.upsert(draft)

    fun setEnabled(watcherId: String, enabled: Boolean): Boolean = store.setEnabled(watcherId, enabled)

    fun deleteWatcher(watcherId: String): Boolean = store.delete(watcherId)

    /** Runs due enabled watchers in order; skipped entirely (zero work) when emergency stop is active. */
    fun runDue(nowMs: Long = this.nowMs()): List<ProactiveCheckResult> {
        if (emergencyStopBus.isKilled()) return emptyList()
        return store.list()
            .filter { it.enabled && isDue(it, nowMs) }
            .map { runWatcher(it.watcherId, nowMs) }
    }

    fun checkDue(nowMs: Long = this.nowMs()): List<ProactiveCheckResult> = runDue(nowMs)

    fun isDue(watcher: ProactiveWatcher, nowMs: Long): Boolean {
        if (!watcher.enabled) return false
        val last = watcher.lastCheckedAtMs ?: return true
        return nowMs - last >= watcher.intervalMinutes * 60_000L
    }

    fun runWatcher(watcherId: String, atMs: Long = nowMs()): ProactiveCheckResult {
        val id = watcherId.trim()
        if (emergencyStopBus.isKilled()) {
            return ProactiveCheckResult(
                watcherId = id,
                status = ProactiveCheckStatus.SKIPPED_ESTOP,
                summary = "已急停，跳过检查",
                changed = false,
                baselineSha256 = null,
                alert = null,
                checkedAtMs = atMs,
            )
        }
        val watcher = store.get(id) ?: return ProactiveCheckResult(
            watcherId = id,
            status = ProactiveCheckStatus.FAILED,
            summary = "守望项不存在",
            changed = false,
            baselineSha256 = null,
            alert = null,
            checkedAtMs = atMs,
        )
        if (!inFlight.add(id)) {
            return ProactiveCheckResult(
                watcherId = id,
                status = ProactiveCheckStatus.SKIPPED_RUNNING,
                summary = "上一次检查尚未结束",
                changed = false,
                baselineSha256 = watcher.baselineSha256,
                alert = null,
                checkedAtMs = atMs,
            )
        }
        return try {
            when (watcher.kind) {
                WatcherKind.REMINDER -> runReminder(watcher, atMs)
                WatcherKind.DAILY_BRIEF -> runDailyBrief(watcher, atMs)
                WatcherKind.URL_CHANGE -> runUrlChange(watcher, atMs)
                WatcherKind.HOST_WATCHER -> runHostWatcher(watcher, atMs)
            }
        } catch (_: Exception) {
            recordFailure(watcher, atMs, "检查失败 · INTERNAL_ERROR")
        } finally {
            inFlight.remove(id)
        }
    }

    /**
     * Receives a host-side watcher alert snapshot, sanitizes and dedupes it by [HostAlertSnapshot.hostAlertId].
     * Returns the stored alert only when it was newly written; emergency stop blocks it completely.
     */
    fun ingestHostAlert(watcherId: String, snapshot: HostAlertSnapshot): ProactiveAlert? {
        if (emergencyStopBus.isKilled()) return null
        val watcher = store.get(watcherId.trim()) ?: return null
        if (watcher.kind != WatcherKind.HOST_WATCHER) return null
        val title = ProactiveWatcherStore.sanitizeAlertTitle(snapshot.title.ifBlank { watcher.title })
        val summary = ProactiveWatcherStore.sanitizeSummary(snapshot.summary).ifEmpty { "宿主机告警（无摘要）" }
        val hostAlertId = snapshot.hostAlertId.trim().take(80)
            .ifEmpty { ProactiveDigest.sha256Hex("$title:$summary").take(24) }
        val dedupeKey = "${watcher.watcherId}:host:$hostAlertId"
        val atMs = if (snapshot.createdAtMs > 0L) snapshot.createdAtMs else nowMs()
        val alert = ProactiveAlert(
            alertId = alertIdFor(dedupeKey),
            watcherId = watcher.watcherId,
            title = title,
            summary = summary,
            createdAtMs = atMs,
            dedupeKey = dedupeKey,
        )
        if (!store.recordAlert(alert)) return null
        store.markRun(
            watcher.watcherId,
            atMs,
            ProactiveCheckStatus.HOST_ALERT.name,
            summary,
            ProactiveDigest.sha256Hex(summary),
            atMs,
            0,
        )
        emitAlert(alert)
        return alert
    }

    private fun runReminder(watcher: ProactiveWatcher, atMs: Long): ProactiveCheckResult {
        val note = watcher.target.trim()
        val body = if (note.isEmpty()) "提醒：${watcher.title}" else "提醒：${watcher.title} · $note"
        val summary = ProactiveWatcherStore.sanitizeSummary(body)
        val dedupeKey = "${watcher.watcherId}:reminder:$atMs"
        val alert = ProactiveAlert(
            alertId = alertIdFor(dedupeKey),
            watcherId = watcher.watcherId,
            title = watcher.title,
            summary = summary,
            createdAtMs = atMs,
            dedupeKey = dedupeKey,
        )
        val inserted = store.recordAlert(alert)
        val stored = if (inserted) alert else null
        if (inserted) emitAlert(alert)
        store.markRun(
            watcher.watcherId,
            atMs,
            ProactiveCheckStatus.REMINDER.name,
            summary,
            watcher.baselineSha256,
            if (inserted) atMs else watcher.lastAlertAtMs,
            0,
        )
        return ProactiveCheckResult(
            watcherId = watcher.watcherId,
            status = ProactiveCheckStatus.REMINDER,
            summary = summary,
            changed = true,
            baselineSha256 = watcher.baselineSha256,
            alert = stored,
            checkedAtMs = atMs,
        )
    }

    private fun runDailyBrief(watcher: ProactiveWatcher, atMs: Long): ProactiveCheckResult {
        val pinned = runCatching { pinnedWorkstreamsProvider() }.getOrDefault(emptyList()).take(MAX_BRIEF_ITEMS)
        val body = if (pinned.isEmpty()) {
            "今日简报：暂无置顶任务，可在任务面板置顶 1–3 个进行中任务。"
        } else {
            "今日简报：" + pinned.joinToString("；") { state ->
                val checkpoint = state.currentCheckpoint.trim().ifEmpty { "尚未记录检查点" }
                val next = state.nextAction.trim().ifEmpty { "尚未记录下一步" }
                "${state.title.trim().ifEmpty { "未命名任务" }}（检查点：$checkpoint · 下一步：$next）"
            }
        }
        val summary = ProactiveWatcherStore.sanitizeSummary(body)
        val dayIndex = atMs / DAY_MS
        val digest = ProactiveDigest.sha256Hex(summary).take(16)
        val dedupeKey = "${watcher.watcherId}:brief:$dayIndex:$digest"
        val alert = ProactiveAlert(
            alertId = alertIdFor(dedupeKey),
            watcherId = watcher.watcherId,
            title = watcher.title,
            summary = summary,
            createdAtMs = atMs,
            dedupeKey = dedupeKey,
        )
        val inserted = store.recordAlert(alert)
        val stored = if (inserted) alert else null
        if (inserted) emitAlert(alert)
        store.markRun(
            watcher.watcherId,
            atMs,
            ProactiveCheckStatus.BRIEF.name,
            summary,
            watcher.baselineSha256,
            if (inserted) atMs else watcher.lastAlertAtMs,
            0,
        )
        return ProactiveCheckResult(
            watcherId = watcher.watcherId,
            status = ProactiveCheckStatus.BRIEF,
            summary = summary,
            changed = true,
            baselineSha256 = watcher.baselineSha256,
            alert = stored,
            checkedAtMs = atMs,
        )
    }

    private fun runUrlChange(watcher: ProactiveWatcher, atMs: Long): ProactiveCheckResult {
        val response = runCatching { fetcher(watcher.target) }
            .getOrElse { ProactiveHttpResponse(0, null, watcher.target, "FETCH_EXCEPTION") }
        if (response.error != null || response.statusCode !in 200..299 || response.body == null) {
            val reason = response.error
                ?: if (response.statusCode !in 200..299) "HTTP_${response.statusCode}" else "EMPTY_RESPONSE"
            return recordFailure(watcher, atMs, "检查失败 · $reason")
        }
        val finalUrl = response.finalUrl.trim()
        if (finalUrl.isNotEmpty() && finalUrl != watcher.target && !ProactiveUrlPolicy.isAllowedHttpsUrl(finalUrl)) {
            return recordFailure(watcher, atMs, "检查失败 · REDIRECT_BLOCKED")
        }
        val decoded = String(response.body, Charsets.UTF_8).trimEnd('\uFFFD')
        val readable = extractReadableText(decoded)
        if (gate1.scanRawText(readable).terminalReason != null || Gate1TaintScanner.containsTaint(readable)) {
            return recordBlocked(watcher, atMs, "内容安全扫描已阻断 · 未更新基线")
        }
        val digest = ProactiveDigest.sha256Hex(readable)
        val display = readable.ifEmpty { "（无文本内容）" }
        val previous = watcher.baselineSha256
        if (previous == null) {
            val summary = ProactiveWatcherStore.sanitizeSummary("已建立基线 · $display")
            store.markRun(
                watcher.watcherId,
                atMs,
                ProactiveCheckStatus.BASELINE.name,
                summary,
                digest,
                watcher.lastAlertAtMs,
                0,
            )
            return ProactiveCheckResult(
                watcherId = watcher.watcherId,
                status = ProactiveCheckStatus.BASELINE,
                summary = summary,
                changed = false,
                baselineSha256 = digest,
                alert = null,
                checkedAtMs = atMs,
            )
        }
        if (previous == digest) {
            val summary = ProactiveWatcherStore.sanitizeSummary("内容未变化 · $display")
            store.markRun(
                watcher.watcherId,
                atMs,
                ProactiveCheckStatus.UNCHANGED.name,
                summary,
                digest,
                watcher.lastAlertAtMs,
                0,
            )
            return ProactiveCheckResult(
                watcherId = watcher.watcherId,
                status = ProactiveCheckStatus.UNCHANGED,
                summary = summary,
                changed = false,
                baselineSha256 = digest,
                alert = null,
                checkedAtMs = atMs,
            )
        }
        val summary = ProactiveWatcherStore.sanitizeSummary("检测到网页变化 · $display")
        val dedupeKey = "${watcher.watcherId}:url:$digest"
        val alert = ProactiveAlert(
            alertId = alertIdFor(dedupeKey),
            watcherId = watcher.watcherId,
            title = watcher.title,
            summary = summary,
            createdAtMs = atMs,
            dedupeKey = dedupeKey,
        )
        val inserted = store.recordAlert(alert)
        val stored = if (inserted) alert else null
        if (inserted) emitAlert(alert)
        store.markRun(
            watcher.watcherId,
            atMs,
            ProactiveCheckStatus.CHANGED.name,
            summary,
            digest,
            if (inserted) atMs else watcher.lastAlertAtMs,
            0,
        )
        return ProactiveCheckResult(
            watcherId = watcher.watcherId,
            status = ProactiveCheckStatus.CHANGED,
            summary = summary,
            changed = true,
            baselineSha256 = digest,
            alert = stored,
            checkedAtMs = atMs,
        )
    }

    private fun runHostWatcher(watcher: ProactiveWatcher, atMs: Long): ProactiveCheckResult {
        val syncer = hostWatcherSyncer
        if (syncer == null) {
            val summary = ProactiveWatcherStore.sanitizeSummary("宿主机守望：等待宿主机告警快照")
            store.markRun(
                watcher.watcherId,
                atMs,
                ProactiveCheckStatus.UNCHANGED.name,
                summary,
                watcher.baselineSha256,
                watcher.lastAlertAtMs,
                0,
            )
            return ProactiveCheckResult(
                watcherId = watcher.watcherId,
                status = ProactiveCheckStatus.UNCHANGED,
                summary = summary,
                changed = false,
                baselineSha256 = watcher.baselineSha256,
                alert = null,
                checkedAtMs = atMs,
            )
        }

        val before = store.get(watcher.watcherId) ?: watcher
        val syncResult = runCatching { syncer(watcher) }
        if (syncResult.isFailure) {
            val summary = ProactiveWatcherStore.sanitizeSummary("宿主机守望：同步失败")
            val failures = before.consecutiveFailures + 1
            store.markRun(
                watcher.watcherId,
                atMs,
                ProactiveCheckStatus.FAILED.name,
                summary,
                before.baselineSha256,
                before.lastAlertAtMs,
                failures,
            )
            return ProactiveCheckResult(
                watcherId = watcher.watcherId,
                status = ProactiveCheckStatus.FAILED,
                summary = summary,
                changed = false,
                baselineSha256 = before.baselineSha256,
                alert = null,
                checkedAtMs = atMs,
            )
        }

        val synced = (syncResult.getOrNull() ?: 0).coerceAtLeast(0)
        val after = store.get(watcher.watcherId) ?: before
        val changedDuringSync = after.lastSummary != before.lastSummary ||
            after.lastStatus != before.lastStatus ||
            after.lastAlertAtMs != before.lastAlertAtMs ||
            after.lastCheckedAtMs != before.lastCheckedAtMs
        val freshHostAlert = after.lastStatus == ProactiveCheckStatus.HOST_ALERT.name &&
            after.lastSummary.isNotBlank() &&
            after.lastCheckedAtMs != null &&
            after.lastCheckedAtMs == after.lastAlertAtMs
        if (synced > 0 || changedDuringSync || freshHostAlert) {
            val syncedSummary = ProactiveWatcherStore.sanitizeSummary(
                "宿主机守望：已同步 $synced 条新告警",
            )
            val storedSummary = after.lastSummary.trim().ifEmpty { syncedSummary }
            val alertAtMs = after.lastAlertAtMs ?: atMs
            val baseline = after.baselineSha256 ?: before.baselineSha256
            store.markRun(
                watcher.watcherId,
                atMs,
                ProactiveCheckStatus.HOST_ALERT.name,
                storedSummary,
                baseline,
                alertAtMs,
                0,
            )
            return ProactiveCheckResult(
                watcherId = watcher.watcherId,
                status = ProactiveCheckStatus.HOST_ALERT,
                summary = if (synced > 0) syncedSummary else storedSummary,
                changed = true,
                baselineSha256 = baseline,
                alert = null,
                checkedAtMs = atMs,
            )
        }

        val summary = ProactiveWatcherStore.sanitizeSummary("宿主机守望：暂无新告警")
        store.markRun(
            watcher.watcherId,
            atMs,
            ProactiveCheckStatus.UNCHANGED.name,
            summary,
            after.baselineSha256 ?: before.baselineSha256,
            after.lastAlertAtMs,
            after.consecutiveFailures,
        )
        return ProactiveCheckResult(
            watcherId = watcher.watcherId,
            status = ProactiveCheckStatus.UNCHANGED,
            summary = summary,
            changed = false,
            baselineSha256 = after.baselineSha256 ?: before.baselineSha256,
            alert = null,
            checkedAtMs = atMs,
        )
    }

    private fun recordFailure(watcher: ProactiveWatcher, atMs: Long, message: String): ProactiveCheckResult {
        val summary = ProactiveWatcherStore.sanitizeSummary(message)
        val failures = watcher.consecutiveFailures + 1
        store.markRun(
            watcher.watcherId,
            atMs,
            ProactiveCheckStatus.FAILED.name,
            summary,
            watcher.baselineSha256,
            watcher.lastAlertAtMs,
            failures,
        )
        return ProactiveCheckResult(
            watcherId = watcher.watcherId,
            status = ProactiveCheckStatus.FAILED,
            summary = summary,
            changed = false,
            baselineSha256 = watcher.baselineSha256,
            alert = null,
            checkedAtMs = atMs,
        )
    }

    private fun recordBlocked(watcher: ProactiveWatcher, atMs: Long, message: String): ProactiveCheckResult {
        val summary = ProactiveWatcherStore.sanitizeSummary(message)
        val failures = watcher.consecutiveFailures + 1
        store.markRun(
            watcher.watcherId,
            atMs,
            ProactiveCheckStatus.BLOCKED.name,
            summary,
            watcher.baselineSha256,
            watcher.lastAlertAtMs,
            failures,
        )
        return ProactiveCheckResult(
            watcherId = watcher.watcherId,
            status = ProactiveCheckStatus.BLOCKED,
            summary = summary,
            changed = false,
            baselineSha256 = watcher.baselineSha256,
            alert = null,
            checkedAtMs = atMs,
        )
    }

    private fun emitAlert(alert: ProactiveAlert) {
        runCatching { alertListener(alert) }
    }

    companion object {
        const val MAX_BRIEF_ITEMS = 3
        const val DAY_MS = 86_400_000L

        private val SCRIPT_REGEX = Regex("(?is)<script\\b[^>]*>.*?</script\\s*>")
        private val STYLE_REGEX = Regex("(?is)<style\\b[^>]*>.*?</style\\s*>")
        private val TAG_REGEX = Regex("(?is)<[^>]*>")
        private val WHITESPACE_REGEX = Regex("\\s+")

        /** Strips script/style blocks and HTML tags, unescapes basic entities, and normalizes whitespace. */
        fun extractReadableText(raw: String): String {
            var text = SCRIPT_REGEX.replace(raw, " ")
            text = STYLE_REGEX.replace(text, " ")
            text = TAG_REGEX.replace(text, " ")
            text = text
                .replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&amp;", "&")
            return WHITESPACE_REGEX.replace(text, " ").trim()
        }

        fun sha256Hex(value: String): String = ProactiveDigest.sha256Hex(value)

        fun alertIdFor(dedupeKey: String): String =
            "pa_" + ProactiveDigest.sha256Hex(dedupeKey).take(24)
    }
}