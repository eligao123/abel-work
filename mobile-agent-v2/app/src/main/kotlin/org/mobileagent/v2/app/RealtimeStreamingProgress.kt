package org.mobileagent.v2.app

import org.mobileagent.v2.app.tool.ToolOutputSanitizer
import org.mobileagent.v2.kernel.ReasoningRouteDecision

/** Coalesces provider deltas into bounded, redacted snapshots safe for live timeline rendering. */
internal class SanitizedStreamRelay(
    private val minChunkChars: Int = 18,
    private val minIntervalMs: Long = 160L,
    private val maxVisibleChars: Int = 600,
    private val maxRawChars: Int = 4_096,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val onSnapshot: (String) -> Unit,
) {
    private val raw = StringBuilder()
    private val pending = StringBuilder()
    private var lastEmitMs = Long.MIN_VALUE

    fun onDelta(delta: String) {
        if (delta.isEmpty()) return
        pending.append(delta)
        val now = clockMs()
        if (pending.length >= minChunkChars || lastEmitMs == Long.MIN_VALUE ||
            now - lastEmitMs >= minIntervalMs
        ) {
            flush(now)
        }
    }

    fun flush() = flush(clockMs())

    private fun flush(nowMs: Long) {
        if (pending.isEmpty()) return
        if (raw.length < maxRawChars) raw.append(pending.toString().take(maxRawChars - raw.length))
        pending.clear()
        val snapshot = sanitizeStreamingSnapshot(raw.toString(), maxVisibleChars)
        if (snapshot.isEmpty()) return
        lastEmitMs = nowMs
        runCatching { onSnapshot(snapshot) }
    }

    companion object {
        fun sanitizeStreamingSnapshot(raw: String, maxChars: Int = 600): String {
            require(maxChars > 0)
            var text = raw
                .replace("```", " ")
                .replace("<<<UNTRUSTED_TOOL_OUTPUT>>>", " ")
                .replace("<<<END_UNTRUSTED_TOOL_OUTPUT>>>", " ")
            text = ToolOutputSanitizer.redact(text)
            text = text.replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (text.isEmpty()) return ""
            val lower = text.lowercase()
            val looksLikeActionJson = text.startsWith('{') || text.startsWith('[') ||
                listOf(
                    "\"type\":", "\"tool\":", "\"tool_calls\":", "\"args\":", "\"calls\":",
                    "\"actionkind\":", "\"action\":", "\"final\":", "\"summary\":",
                ).any(lower::contains)
            if (looksLikeActionJson) return ""
            return text.take(maxChars)
        }
    }
}

internal object Mode1ReasoningEffortFeedback {
    fun traceDetail(decision: ReasoningRouteDecision, effective: ReasoningEffort): String = buildString {
        append("effort=").append(effective.diagnosticLabel)
        append(" context=").append(decision.context.name.lowercase())
        if (decision.cappedByBudgetWarning) append(" cap=budget_warning")
        if (decision.cappedByHighUseLimit) append(" cap=high_use_limit")
    }

    fun statusLine(decision: ReasoningRouteDecision, effective: ReasoningEffort): String = buildString {
        append("思考强度 · ").append(effective.displayLabel)
        when {
            decision.cappedByBudgetWarning -> append("（预算 75% 限流）")
            decision.cappedByHighUseLimit -> append("（本任务高思考次数已限流）")
        }
    }
}
