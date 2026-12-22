package org.mobileagent.v2.app.ops

import org.mobileagent.v2.app.MarsDiagLog
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Controlled, rate-limited background diagnostics auto-uploader for real-device self-iteration.
 * Never uploads unless explicitly enabled by user (`marsOpsAutoUpload`) with a configured token,
 * enforces rolling anomaly thresholds and cooldown throttling, and sends only sanitized PII-free notes.
 */
internal class MarsOpsAutoDiagnosticsReporter(
    private val loadConfig: () -> ConfigSnapshot,
    private val upload: (baseUrl: String, token: String, userNote: String) -> MarsOpsDiagnosticsUploader.Result,
    private val dispatch: (() -> Unit) -> Unit,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val anomalyWindowMs: Long = DEFAULT_ANOMALY_WINDOW_MS,
    private val asrThreshold: Int = DEFAULT_ASR_THRESHOLD,
    private val protocolThreshold: Int = DEFAULT_PROTOCOL_THRESHOLD,
    private val onOutcome: (trigger: String, ok: Boolean, reportId: Long?) -> Unit = MarsDiagLog::autoDiagnosticsUpload,
) {
    data class ConfigSnapshot(
        val baseUrl: String,
        val token: String?,
        val autoUploadEnabled: Boolean,
    )

    private val lock = Any()
    private val inFlight = AtomicBoolean(false)
    private var lastAttemptMs: Long = -1L
    private val asrTimestamps = ArrayDeque<Long>()
    private val protocolTimestamps = ArrayDeque<Long>()

    fun reportGuiFailure(haltedReason: String?): Boolean {
        val normalized = haltedReason?.trim()?.uppercase().orEmpty()
        if (normalized in IGNORED_GUI_REASONS || normalized.startsWith("CANCELLED")) {
            return false
        }
        val safeReason = sanitizeTag(haltedReason, "GUI_FAILED")
        return scheduleUpload("gui_failure", "auto:gui_failure:$safeReason")
    }

    fun reportAsrAnomaly(kind: String): Boolean {
        val safeKind = sanitizeTag(kind, "ASR_DEGRADED")
        val triggerNow = synchronized(lock) {
            recordInWindow(asrTimestamps, nowMillis(), asrThreshold)
        }
        return if (triggerNow) {
            scheduleUpload("asr_anomaly", "auto:asr_anomaly:$safeKind")
        } else {
            false
        }
    }

    fun reportProtocolAnomaly(issue: String): Boolean {
        val safeIssue = sanitizeTag(issue, "PROTOCOL_ERROR")
        val triggerNow = synchronized(lock) {
            recordInWindow(protocolTimestamps, nowMillis(), protocolThreshold)
        }
        return if (triggerNow) {
            scheduleUpload("cloud_protocol", "auto:cloud_protocol:$safeIssue")
        } else {
            false
        }
    }

    fun reportAnalystAnomaly(outcome: String): Boolean {
        val clean = outcome.trim().uppercase()
        if (clean != "PARTIAL" && clean != "NO_VALID_DATA") return false
        return scheduleUpload("analyst_batch", "auto:analyst_batch:$clean")
    }

    fun observeDiagEntry(entry: MarsDiagLog.DiagEntry) {
        when (entry.tag) {
            "VoiceSession" -> {
                if (entry.event in ASR_TRIGGER_EVENTS) {
                    reportAsrAnomaly(entry.event)
                }
            }
            "CloudProtocol" -> {
                if (entry.event == "PROTOCOL_ERROR") {
                    val issue = extractField(entry.message, "issue")
                    if (issue != "CANCELLED") {
                        reportProtocolAnomaly(issue ?: "PROTOCOL_ERROR")
                    }
                }
            }
            "MarketAnalyst" -> {
                if (entry.event == "ANALYST_BATCH") {
                    val outcome = extractField(entry.message, "outcome")
                    if (outcome != null) {
                        reportAnalystAnomaly(outcome)
                    }
                }
            }
        }
    }

    private fun recordInWindow(queue: ArrayDeque<Long>, now: Long, threshold: Int): Boolean {
        while (queue.isNotEmpty() && now - queue.first > anomalyWindowMs) {
            queue.removeFirst()
        }
        queue.addLast(now)
        if (queue.size >= threshold) {
            queue.clear()
            return true
        }
        return false
    }

    private fun scheduleUpload(trigger: String, userNote: String): Boolean {
        val config = runCatching { loadConfig() }.getOrNull() ?: return false
        if (!config.autoUploadEnabled) return false
        val token = config.token?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) } ?: return false
        if (config.baseUrl.isBlank()) return false

        val now = nowMillis()
        synchronized(lock) {
            if (lastAttemptMs >= 0L && now - lastAttemptMs < cooldownMs) {
                return false
            }
            if (!inFlight.compareAndSet(false, true)) {
                return false
            }
            lastAttemptMs = now
        }

        val dispatched = runCatching {
            dispatch {
                try {
                    val result = runCatching { upload(config.baseUrl, token, userNote) }.getOrNull()
                    if (result is MarsOpsDiagnosticsUploader.Result.Success) {
                        onOutcome(trigger, true, result.reportId)
                    } else {
                        onOutcome(trigger, false, null)
                    }
                } finally {
                    inFlight.set(false)
                }
            }
        }.isSuccess

        if (!dispatched) {
            inFlight.set(false)
        }
        return dispatched
    }

    private fun extractField(message: String, key: String): String? {
        val prefix = "$key="
        return message.split(' ').firstOrNull { it.startsWith(prefix) }?.substring(prefix.length)
    }

    private fun sanitizeTag(raw: String?, fallback: String): String =
        raw?.trim()?.filter { it.isLetterOrDigit() || it == '_' }?.take(40)?.ifEmpty { fallback } ?: fallback

    companion object {
        const val DEFAULT_COOLDOWN_MS = 15 * 60 * 1000L
        const val DEFAULT_ANOMALY_WINDOW_MS = 10 * 60 * 1000L
        const val DEFAULT_ASR_THRESHOLD = 2
        const val DEFAULT_PROTOCOL_THRESHOLD = 2

        private val IGNORED_GUI_REASONS = setOf(
            "HALTED_USER_KILL",
            "ENDED",
            "CANCELLED",
            "COMPLETED",
            "SUCCEEDED",
        )
        private val ASR_TRIGGER_EVENTS = setOf(
            "ASR_DEGRADED",
            "LOW_CONFIDENCE_GUARD",
            "ASR_ERROR",
            "ASR_TIMEOUT",
        )
    }
}
