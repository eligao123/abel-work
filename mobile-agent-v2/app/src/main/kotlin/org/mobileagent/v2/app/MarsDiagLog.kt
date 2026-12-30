package org.mobileagent.v2.app

import android.util.Log
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.app.tool.ToolOutputSanitizer
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale

internal enum class ProtocolChannel(val wireName: String) {
    SEMANTIC("semantic"), MODE1("mode1"), WORKSTATION("workstation"), WEB_RESEARCH("web_research"), CHAT("chat"),
}

internal enum class ProtocolLayer { TRANSPORT, HTTP, UTF8, OUTER_JSON, USAGE, INNER_JSON, SCHEMA_FIELD }

internal data class ProtocolFault(
    val layer: ProtocolLayer,
    val issue: ProtocolIssue,
    val field: String? = null,
    val finishReason: String? = null,
    val usage: TokenUsage? = null,
)

internal class ProtocolAttempts {
    var count: Int = 0
        private set

    fun next(): Int = ++count
}

/**
 * Strictly PII-free structured status-code telemetry for real-device diagnostics.
 * Accepts only enums, booleans, counts, and exception simple names — never user text,
 * screen content, URLs, queries, or credentials.
 */
internal object MarsDiagLog {
    internal data class DiagEntry(
        val ts: String,
        val level: String,
        val tag: String,
        val event: String,
        val message: String,
    )

    private const val BUFFER_CAPACITY = 500
    private const val HIGH_FREQUENCY_WINDOW_MS = 60_000L
    private data class SuppressedGroup(
        val featureKey: String,
        val tag: String,
        val level: String,
        val event: String,
        val line: String,
        val windowStartMs: Long,
        var suppressed: Int,
    )
    private val entries = ArrayDeque<DiagEntry>(BUFFER_CAPACITY)
    private val suppressedGroups = HashMap<String, SuppressedGroup>()
    private val timestampFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS", Locale.ROOT)
    private val eventPattern = Regex("""\bevent=([A-Z0-9_]+)""")
    private val volatileDiagFieldPattern = Regex("""\b(?:duration_ms|durationMs|total_ms|ttft_ms|elapsed_ms|elapsedMs|epoch_ms|timestamp|bytesRead|attempt)=\S+""")
    private val errorSignalPattern = Regex("""(?:^|[^A-Za-z0-9])(?:ERROR|FAIL|FAILED|FAILURE|FATAL|EXCEPTION|CRASH|ABORT|ABORTED|FALLBACK|TIMEOUT|502|401|403)(?:$|[^A-Za-z0-9])""")
    /** Per-call telemetry rows that must always be emitted even when numeric fields repeat. */
    private val alwaysRecordEvents = setOf("LLM_STREAM_METRICS", "MODEL_PROBE")

    /** Test seam controlling the suppression window and clock; production uses 60s and wall time. */
    internal var dedupeWindowMillis: Long = HIGH_FREQUENCY_WINDOW_MS
    internal var nowMillisForTesting: (() -> Long)? = null

    internal fun recentEntries(limit: Int = BUFFER_CAPACITY): List<DiagEntry> {
        require(limit >= 0)
        val (flushed, snapshot) = synchronized(entries) {
            val produced = flushExpiredLocked(nowMillis())
            produced to entries.toList().takeLast(limit)
        }
        flushed.forEach(::notifyHooks)
        return snapshot
    }

    internal fun clearBufferForTesting() = synchronized(entries) {
        entries.clear()
        suppressedGroups.clear()
    }

    internal fun flushSuppressedForTesting(): Int {
        val produced = synchronized(entries) { flushAllSuppressedLocked(nowMillis()) }
        produced.forEach(::notifyHooks)
        return produced.size
    }

    @Volatile
    internal var sinkForTesting: ((tag: String, line: String) -> Unit)? = null

    @Volatile
    internal var autoReportHook: ((DiagEntry) -> Unit)? = null

    @Volatile
    internal var localFileHook: ((DiagEntry) -> Unit)? = null

    fun agentHook(event: String, summary: String) {
        val safeEvent = safeDiagValue(event)
        val safeSummary = ToolOutputSanitizer.redact(summary)
            .filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "_,=.:-" }
            .take(240)
            .ifBlank { "UNKNOWN" }
        emit("AgentHooks", "event=AGENT_HOOK hookEvent=$safeEvent summary=$safeSummary")
    }

    fun modelProbe(
        op: String,
        slot: String,
        ok: Boolean,
        latencyMs: Long,
        httpCode: Int? = null,
        errorClass: String? = null,
    ) {
        val statusPart = httpCode?.let { " http_code=$it" }.orEmpty()
        val errorPart = errorClass?.filter { it.isLetterOrDigit() || it == '_' }?.take(48)?.ifBlank { "UNKNOWN" }
            ?.let { " error_class=$it" }.orEmpty()
        emit(
            "ModelProbe",
            "event=MODEL_PROBE op=${safeDiagValue(op)} slot=${safeDiagValue(slot)} ok=$ok " +
                "latency_ms=${latencyMs.coerceAtLeast(0L)}$statusPart$errorPart",
        )
    }

    fun screenRisk(
        tier: String,
        finding: ScreenRiskInspector.Finding,
        highRisk: Boolean,
        refused: Boolean,
        hasQuery: Boolean,
        totalTokens: Long?,
    ) {
        emit(
            "ScreenRisk",
            "tier=$tier finding=${finding.name} highRisk=$highRisk refused=$refused hasQuery=$hasQuery tokens=${totalTokens ?: 0L}",
        )
    }

    fun deceptiveBillingBlocked(risk: DeceptiveBillingGuard.Risk, strict: Boolean) {
        emit("DeceptiveBilling", "verdict=BLOCKED risk=${risk.name} strict=$strict")
    }

    fun stallAskUser(reasonName: String, windowSize: Int, hasShortfall: Boolean) {
        emit("StallGuard", "event=ASK_USER reason=$reasonName window=$windowSize hasShortfall=$hasShortfall")
    }

    fun accessibilityProbe(state: AccessibilityHealthChecker.State) {
        emit("Accessibility", "event=HEALTH_PROBE state=${state.name}")
    }

    fun accessibilityLifecycle(event: String) {
        val safeEvent = event.takeIf { it in setOf("CONNECTED", "DISCONNECTED", "INTERRUPTED") } ?: "UNKNOWN"
        emit("Accessibility", "event=$safeEvent")
    }

    fun accessibilityServiceState(event: String, bound: Boolean, taskActive: Boolean) {
        val safeEvent = event.takeIf {
            it in setOf("CONNECTED", "INTERRUPTED", "UNBINDING", "DISCONNECTED")
        } ?: "UNKNOWN"
        emit("Accessibility", "event=$safeEvent bound=$bound taskActive=$taskActive")
    }

    fun accessibilityLifecycleFailure(stage: String, errorType: String) {
        val safeStage = stage.takeIf {
            it in setOf(
                "CONNECTED", "UNBIND", "CONNECTION_LISTENER", "BINDING_LISTENER", "SETTINGS_OBSERVER",
                "PREFS_LISTENER", "TASK_PAUSE", "PAUSE_RECEIVER", "SCREEN_RECEIVER", "EMERGENCY_LISTENER",
                "THEME_LISTENER", "EXPERIENCE_LISTENER", "TEACHING_OVERLAY", "PAGE_SAFETY", "TASK_OVERLAY", "CAPSULE_HOSTS",
            )
        } ?: "UNKNOWN"
        val safeError = errorType.filter { it.isLetterOrDigit() || it == '_' }.take(48).ifBlank { "UNKNOWN" }
        emitWarn("Accessibility", "event=LIFECYCLE_FAILURE stage=$safeStage errorType=$safeError")
    }

    fun accessibilityEventFailure(eventType: Int, errorType: String) {
        val safeError = errorType.filter { it.isLetterOrDigit() || it == '_' }.take(48).ifBlank { "UNKNOWN" }
        emitWarn("Accessibility", "event=EVENT_FAILURE type=$eventType errorType=$safeError")
    }

    fun accessibilityEventSlow(eventType: Int, durationMs: Long) {
        emitWarn("Accessibility", "event=EVENT_SLOW type=$eventType durationMs=${durationMs.coerceAtLeast(0L)}")
    }

    fun mode1ManualPause(trigger: Mode1PauseTrigger, packageCategory: Mode1PausePackageCategory) {
        emit(
            "V2Mode1Task",
            "event=MANUAL_PAUSE trigger=${trigger.name} packageCategory=${packageCategory.wireName}",
        )
    }

    fun accessibilityCaptureOutcome(outcome: String, durationMs: Long, errorType: String? = null) {
        val safeOutcome = outcome.takeIf {
            it in setOf("FRAME_FAILURE", "FRAME_SLOW", "TREE_DEGRADED", "TREE_CAPTURE_TIMEOUT")
        } ?: "UNKNOWN"
        val safeError = errorType?.filter { it.isLetterOrDigit() || it == '_' }?.take(48)
            ?.ifBlank { "UNKNOWN" }
        val errorPart = safeError?.let { " errorType=$it" }.orEmpty()
        emitWarn(
            "Accessibility",
            "event=$safeOutcome durationMs=${durationMs.coerceAtLeast(0L)}$errorPart",
        )
    }

    fun cascadeConversationFailure(stage: String, durationMs: Long, errorType: String, httpStatus: Int? = null) {
        val safeStage = stage.takeIf { it in setOf("AUDITED_TURN", "CHAT_TURN") } ?: "UNKNOWN"
        val safeError = errorType.filter { it.isLetterOrDigit() || it == '_' }.take(64).ifBlank { "UNKNOWN" }
        val status = httpStatus?.takeIf { it in 100..599 }?.let { " http_status=$it" }.orEmpty()
        emitWarn("CascadeConversation", "event=REQUEST_FAILED stage=$safeStage errorType=$safeError durationMs=${durationMs.coerceAtLeast(0)}$status")
    }

    fun mode1InitialCaptureFailure(reason: Mode1StartFailure, phase: Mode1StartPhase, errorType: String?) {
        val safeError = errorType?.let(::safeDiagValue) ?: "NONE"
        emitWarn(
            "V2Mode1Task",
            "event=INITIAL_CAPTURE_FAILURE reason=${reason.name} phase=${phase.name} errorType=$safeError",
        )
    }

    fun processExitSummary(kind: String, tag: String, batteryIgnored: Boolean) {
        val safeKind = kind.takeIf {
            it in setOf("FORCE_STOPPED", "NATIVE_OR_SELF_EXIT", "LOW_MEMORY", "PACKAGE_UPDATED", "NORMAL_OR_UNKNOWN")
        } ?: "NORMAL_OR_UNKNOWN"
        val safeTag = tag.takeIf {
            it in setOf("RK_ARON", "FORCE_STOP", "EXIT_SELF", "CRASH", "LOW_MEMORY", "PACKAGE_UPDATED", "OTHER")
        } ?: "OTHER"
        emit("ProcessExit", "event=LAST_EXIT kind=$safeKind tag=$safeTag batteryIgnored=$batteryIgnored")
    }

    fun elderCareSwitch(from: MarsExperienceMode, to: MarsExperienceMode) {
        emit("ElderCare", "event=MODE_SWITCH from=${from.name} to=${to.name} snapshotPreserved=true")
    }

    fun activityBoardRecord(
        module: CrossModuleActivityBoard.Module,
        status: CrossModuleActivityBoard.Status,
        tainted: Boolean,
        size: Int,
    ) {
        emit("ActivityBoard", "event=RECORD module=${module.name} status=${status.name} tainted=$tainted size=$size")
    }

    fun activityBoardPrompt(count: Int, dedupedWeb: Int) {
        emit("ActivityBoard", "event=PROMPT_DATA count=$count dedupedWeb=$dedupedWeb")
    }

    fun analystBatch(
        outcome: String,
        requested: Int,
        fetchFailed: Int,
        stale: Int,
        insufficient: Int,
        valid: Int,
        slowBrain: String,
        durationMs: Long? = null,
        rawFallback: Int = 0,
        calibGood: Int = 0,
        calibDegraded: Int = 0,
        calibInsufficient: Int = 0,
        calendarDegraded: Boolean = false,
        regimeTrending: Boolean = false,
    ) {
        val safeOutcome = outcome.takeIf { it in setOf("OK", "PARTIAL", "NO_VALID_DATA", "CANCELLED") } ?: "NO_VALID_DATA"
        val safeSlowBrain = slowBrain.takeIf { it in setOf("USED", "FALLBACK", "SKIPPED", "CANCELLED") } ?: "SKIPPED"
        val safeDuration = durationMs?.coerceAtLeast(0)?.let { " durationMs=$it" } ?: ""
        emit("MarketAnalyst", "event=ANALYST_BATCH outcome=$safeOutcome requested=${requested.coerceAtLeast(0)} " +
            "fetchFailed=${fetchFailed.coerceAtLeast(0)} stale=${stale.coerceAtLeast(0)} " +
            "insufficient=${insufficient.coerceAtLeast(0)} valid=${valid.coerceAtLeast(0)} " +
            "slowBrain=$safeSlowBrain rawFallback=${rawFallback.coerceAtLeast(0)} " +
            "calibGood=${calibGood.coerceAtLeast(0)} calibDegraded=${calibDegraded.coerceAtLeast(0)} " +
            "calibInsufficient=${calibInsufficient.coerceAtLeast(0)} calendarDegraded=$calendarDegraded " +
            "regimeTrending=$regimeTrending$safeDuration")
    }

    fun shellSlashCommand(
        outcome: String,
        exitCode: Int?,
        durationMs: Long,
        outputChars: Int,
        environmentError: String? = null,
    ) {
        val safeOutcome = outcome.takeIf { it in setOf("SUCCEEDED", "FAILED", "TIMED_OUT", "BLOCKED") } ?: "FAILED"
        val safeEnvironmentError = environmentError?.takeIf {
            it in setOf("EMERGENCY_STOP", "BOOTSTRAP_NOT_READY", "NATIVE_LIBRARY_UNAVAILABLE", "PTY_START_FAILED", "BUSY_OR_STOPPED", "INTERRUPTED")
        } ?: "NONE"
        emit(
            "ShellSlashCommand",
            "event=LOCAL_SHELL outcome=$safeOutcome exitCode=${exitCode ?: "unknown"} " +
                "durationMs=${durationMs.coerceAtLeast(0L)} outputChars=${outputChars.coerceAtLeast(0)} environment=$safeEnvironmentError",
        )
    }

    fun mode1UncaughtFailure(errorType: String, steps: Int, auditStatus: String) {
        emitWarn("V2Mode1Task", "event=UNCAUGHT_FAILURE errorType=$errorType steps=$steps auditStatus=$auditStatus")
    }

    fun asrDegraded(
        errorCode: String,
        firstNotice: Boolean,
        kind: String = "UNSPECIFIED",
        networkAvailable: Boolean? = null,
        fallbackOnline: Boolean = false,
    ) {
        emitWarn(
            "VoiceSession",
            "event=ASR_DEGRADED code=$errorCode kind=$kind network=${networkAvailable ?: "unknown"} " +
                "fallbackOnline=$fallbackOnline firstNotice=$firstNotice",
        )
    }

    fun asrLowConfidenceGuard(blockedTarget: String) {
        emitWarn("VoiceSession", "event=LOW_CONFIDENCE_GUARD blocked=$blockedTarget")
    }

    fun asrCallback(
        event: String,
        candidateCount: Int,
        resultLen: Int,
        partialLen: Int,
        usedFallback: Boolean,
        errorCode: Int? = null,
    ) {
        val codePart = errorCode?.let { " code=$it" } ?: ""
        emit(
            "VoiceSession",
            "event=ASR_$event candidates=$candidateCount resultLen=$resultLen partialLen=$partialLen usedFallback=$usedFallback$codePart",
        )
    }

    fun asrLocalTakeover(
        reason: String,
        packId: String,
        routingMode: String,
    ) {
        emit(
            "VoiceSession",
            "event=ASR_SHERPA_LOCAL reason=$reason pack=$packId routing=$routingMode",
        )
    }

    private val protocolFields = setOf(
        "response_format", "choices", "message", "usage", "finish_reason", "tool_calls",
        "content", "route", "reply", "normalizedGoal", "targetApp", "query", "clarificationOptions",
    )
    private val finishReasons = setOf("stop", "length", "tool_calls", "function_call", "content_filter", "missing", "invalid")
    private val mediaTypes = setOf("application/json", "application/problem+json", "text/event-stream", "text/plain", "text/html")
    private val modelFamilies = listOf("gpt", "gemini", "claude", "deepseek", "qwen", "llama", "mistral", "grok", "o1", "o3", "o4")

    fun protocolField(field: String?): String? = field?.takeIf { it in protocolFields }

    fun protocolFailure(
        channel: ProtocolChannel,
        attempt: Int,
        fault: ProtocolFault,
        httpStatus: Int? = null,
        contentType: String? = null,
        bytesRead: Int? = null,
        stage: CloudStage? = null,
        sessionId: String? = null,
        step: Int? = null,
        epochMillis: Long = System.currentTimeMillis(),
        reason: String? = null,
    ) {
        val safeType = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            ?.let { if (it in mediaTypes) it else "other" }
        val safeFinish = fault.finishReason?.let { if (it in finishReasons) it else "other" }
        emitWarn("CloudProtocol", buildString {
            append("event=PROTOCOL_ERROR channel=${channel.wireName} layer=${fault.layer} attempt=$attempt issue=${fault.issue}")
            httpStatus?.let { append(" httpStatus=$it") }
            safeType?.let { append(" contentType=$it") }
            bytesRead?.let { append(" bytesRead=$it") }
            safeFinish?.let { append(" finishReason=$it") }
            protocolField(fault.field)?.let { append(" field=$it") }
            fault.usage?.takeIf(TokenUsage::isExactAndNonNegative)?.totalTokens?.let { append(" usageTokens=$it") }
            stage?.let { append(" stage=$it") }
            reason?.let { append(" reason=$it") }
            sessionId?.let { append(" session_id=$it") }
            step?.let { append(" step=$it") }
            append(" epoch_ms=$epochMillis")
        })
    }

    fun promptBreakdown(
        breakdown: CloudSlowBrainProtocol.StepPromptBreakdown,
        usage: TokenUsage?,
        reqBytes: Int,
        lengthRetries: Int,
        model: String,
    ) {
        val verified = usage?.takeIf(TokenUsage::isExactAndNonNegative)
        val modelId = model.substringAfterLast('/').lowercase(Locale.ROOT)
        val family = modelFamilies.firstOrNull {
            modelId == it || modelId.startsWith("$it-") || modelId.startsWith("$it.")
        } ?: "other"
        emit(
            "V2Mode1Task",
            "event=PROMPT_BREAKDOWN reqBytes=$reqBytes dehydratedBytes=${breakdown.surfaceBytes} " +
                "estSysTok=${breakdown.systemTokens} estHistTok=${breakdown.historyTokens} " +
                "estUiTok=${breakdown.surfaceTokens} estTotalTok=${breakdown.totalEstimatedTokens} " +
                "srvPromptTok=${verified?.promptTokens ?: "unknown"} srvCompletionTok=${verified?.completionTokens ?: "unknown"} " +
                "lengthRetries=$lengthRetries modelFamily=$family",
        )
    }

    fun llmStreamMetrics(
        channel: ProtocolChannel,
        ttftMs: Long?,
        totalMs: Long,
        promptTokens: Int,
        cachedTokens: Int,
        completionTokens: Int,
        streamed: Boolean,
        fallbackNonStream: Boolean,
        effectiveEffort: ReasoningEffort? = null,
        cacheDiag: String? = null,
    ) {
        val ratio = if (promptTokens > 0) cachedTokens.toDouble() / promptTokens else 0.0
        val effort = effectiveEffort?.let { " effective_effort=${it.diagnosticLabel}" }.orEmpty()
        val diag = cacheDiag?.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
        emit("V2Mode1Task", "event=LLM_STREAM_METRICS channel=${channel.wireName} ttft_ms=${ttftMs ?: -1L} " +
            "total_ms=$totalMs prompt_tokens=$promptTokens cached_tokens=$cachedTokens completion_tokens=$completionTokens " +
            "cache_hit_ratio=${String.format(Locale.ROOT, "%.3f", ratio)} streamed=$streamed fallback_non_stream=$fallbackNonStream$effort$diag")
    }

    fun llmEffortRoute(
        task: String,
        configured: ReasoningEffort,
        effective: ReasoningEffort,
        reason: String? = null,
    ) {
        val safeTask = task.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(32).ifEmpty { "unknown" }
        val safeReason = reason?.filter { it.isLetterOrDigit() || it == '_' || it == '-' }?.take(48)
        emit(
            "CloudProtocol",
            "event=LLM_EFFORT_ROUTE task=$safeTask configured=${configured.diagnosticLabel} " +
                "effective=${effective.diagnosticLabel}${safeReason?.let { " reason=$it" } ?: ""}",
        )
    }

    fun autoDiagnosticsUpload(trigger: String, ok: Boolean, reportId: Long? = null) {
        val safeTrigger = trigger.filter { it.isLetterOrDigit() || it == '_' || it == ':' || it == '-' }.take(64)
            .ifEmpty { "AUTO" }
        val reportPart = reportId?.let { " reportId=$it" } ?: ""
        emit("MarsOpsAutoUpload", "event=AUTO_UPLOAD trigger=$safeTrigger ok=$ok$reportPart")
    }

    fun toolExecution(toolName: String, category: String, ok: Boolean, errorCode: String?, durationMs: Long, truncated: Boolean) {
        fun safe(value: String?): String = value.orEmpty().filter { it.isLetterOrDigit() || it in "_.-" }.take(64).ifEmpty { "UNKNOWN" }
        emit("ToolExecution", "event=TOOL_EXEC tool_name=${safe(toolName)} category=${safe(category)} ok=$ok " +
            "error_code=${errorCode?.let(::safe) ?: "NONE"} duration_ms=${durationMs.coerceAtLeast(0)} truncated=$truncated")
    }

    fun decomposerSubtask(
        planId: String, taskId: String, subtaskId: String, status: String, attempt: Int, durationMs: Long,
        errorCode: String?, recoveryAction: String?, totalToolCalls: Int,
    ) {
        emit("EngineeringDecomposer", "event=DECOMPOSER_SUBTASK plan_hash=${hashDiagId(planId)} task_hash=${hashDiagId(taskId)} " +
            "subtask_id=${safeDiagValue(subtaskId)} status=${safeDiagValue(status)} attempt=${attempt.coerceAtLeast(0)} " +
            "duration_ms=${durationMs.coerceAtLeast(0)} error_code=${safeDiagValue(errorCode ?: "NONE")} " +
            "recovery_action=${safeDiagValue(recoveryAction ?: "NONE")} tool_calls=${totalToolCalls.coerceAtLeast(0)}")
    }

    fun decomposerModelRetry(
        taskId: String,
        subtaskId: String,
        retryIndex: Int,
        maxRetries: Int,
        delayMs: Long,
        errorClass: String,
        httpStatus: Int?,
        profileSwitched: Boolean,
    ) {
        val statusPart = httpStatus?.let { " http_status=$it" }.orEmpty()
        emitWarn(
            "EngineeringDecomposer",
            "event=DECOMPOSER_MODEL_RETRY task_hash=${hashDiagId(taskId)} subtask_id=${safeDiagValue(subtaskId)} " +
                "retry=${retryIndex.coerceAtLeast(0)} max_retries=${maxRetries.coerceAtLeast(0)} " +
                "backoff_ms=${delayMs.coerceAtLeast(0L)} error_class=${safeDiagValue(errorClass)}$statusPart " +
                "profile_switched=$profileSwitched",
        )
    }

    fun decomposerModelRecovered(
        taskId: String,
        subtaskId: String,
        retriesUsed: Int,
        errorClass: String,
        httpStatus: Int?,
        profileSwitched: Boolean,
    ) {
        val statusPart = httpStatus?.let { " http_status=$it" }.orEmpty()
        emit(
            "EngineeringDecomposer",
            "event=DECOMPOSER_MODEL_RECOVERED task_hash=${hashDiagId(taskId)} subtask_id=${safeDiagValue(subtaskId)} " +
                "retries=${retriesUsed.coerceAtLeast(0)} final_cause=RECOVERED error_class=${safeDiagValue(errorClass)}$statusPart " +
                "profile_switched=$profileSwitched",
        )
    }

    fun decomposerModelFailure(
        taskId: String,
        subtaskId: String,
        retriesUsed: Int,
        finalCode: String,
        errorClass: String,
        httpStatus: Int?,
        profileSwitched: Boolean,
    ) {
        val statusPart = httpStatus?.let { " http_status=$it" }.orEmpty()
        emitWarn(
            "EngineeringDecomposer",
            "event=DECOMPOSER_MODEL_FAILURE task_hash=${hashDiagId(taskId)} subtask_id=${safeDiagValue(subtaskId)} " +
                "retries=${retriesUsed.coerceAtLeast(0)} final_code=${safeDiagValue(finalCode)} " +
                "error_class=${safeDiagValue(errorClass)}$statusPart profile_switched=$profileSwitched",
        )
    }

    fun decomposerPlan(
        planId: String, taskId: String, status: String, revision: Int, replanCount: Int,
        totalToolCalls: Int, completedCount: Int, reasonCode: String?,
    ) {
        emit("EngineeringDecomposer", "event=DECOMPOSER_PLAN plan_hash=${hashDiagId(planId)} task_hash=${hashDiagId(taskId)} " +
            "status=${safeDiagValue(status)} revision=${revision.coerceAtLeast(0)} replans=${replanCount.coerceAtLeast(0)} " +
            "tool_calls=${totalToolCalls.coerceAtLeast(0)} completed=${completedCount.coerceAtLeast(0)} " +
            "reason_code=${safeDiagValue(reasonCode ?: "NONE")}")
    }

    fun modelPoolEvent(
        event: String,
        slot: String,
        profileId: String,
        failureKind: String? = null,
        httpStatus: Int? = null,
        cooldownMs: Long? = null,
    ) {
        val statusPart = httpStatus?.let { " http_status=$it" }.orEmpty()
        val kindPart = failureKind?.let { " failure=${safeDiagValue(it)}" }.orEmpty()
        val cooldownPart = cooldownMs?.coerceAtLeast(0L)?.let { " cooldown_ms=$it" }.orEmpty()
        val line = "event=${safeDiagValue(event)} slot=${safeDiagValue(slot)} profile_id=${safeDiagValue(profileId)}" +
            "$kindPart$statusPart$cooldownPart"
        if (failureKind != null) emitWarn("ModelPool", line) else emit("ModelPool", line)
    }

    fun variantFastRouterDegraded(reasonCode: String, durationMs: Long) {
        emitWarn(
            "VariantRouter",
            "event=FAST_ROUTER_DEGRADED reason=${safeDiagValue(reasonCode)} duration_ms=${durationMs.coerceAtLeast(0L)}",
        )
    }

    fun semanticFallbackToChat(reasonCode: String, channel: String) {
        emitWarn(
            "SemanticRouter",
            "event=SEMANTIC_FALLBACK_TO_CHAT reason=${safeDiagValue(reasonCode)} channel=${safeDiagValue(channel)}",
        )
    }

    fun swarmEvent(
        event: String,
        roleCount: Int = 0,
        waveCount: Int = 0,
        leaseSwitches: Int = 0,
        degraded: Boolean = false,
        totalLatencyMs: Long = 0L,
        reason: String? = null,
    ) {
        val reasonPart = reason?.let { " reason=${safeDiagValue(it)}" }.orEmpty()
        val line = "event=${safeDiagValue(event)} roleCount=${roleCount.coerceAtLeast(0)} " +
            "waveCount=${waveCount.coerceAtLeast(0)} leaseSwitches=${leaseSwitches.coerceAtLeast(0)} " +
            "degraded=$degraded totalLatencyMs=${totalLatencyMs.coerceAtLeast(0L)}$reasonPart"
        if (degraded) emitWarn("MarsSwarm", line) else emit("MarsSwarm", line)
    }

    private fun safeDiagValue(value: String): String = ToolOutputSanitizer.redact(value)
        .filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "_.-" }
        .take(64).ifBlank { "UNKNOWN" }

    private fun hashDiagId(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).take(6).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun nowMillis(): Long = nowMillisForTesting?.invoke() ?: System.currentTimeMillis()

    private fun emit(tag: String, line: String) {
        record("I", tag, line).forEach { entry ->
            sinkForTesting?.invoke(entry.tag, entry.message)
            runCatching { Log.i(entry.tag, entry.message) }
        }
    }

    private fun emitWarn(tag: String, line: String) {
        record("W", tag, line).forEach { entry ->
            sinkForTesting?.invoke(entry.tag, entry.message)
            runCatching { Log.w(entry.tag, entry.message) }
        }
    }

    private fun record(level: String, tag: String, line: String): List<DiagEntry> {
        val now = nowMillis()
        val event = eventPattern.find(line)?.groupValues?.get(1).orEmpty()
        val errorLike = level == "W" || errorSignalPattern.containsMatchIn(line)
        val bypassDedupe = event.isEmpty() || errorLike || event in alwaysRecordEvents
        val produced = mutableListOf<DiagEntry>()
        synchronized(entries) {
            produced += flushExpiredLocked(now)
            val existing = event.takeIf { it.isNotEmpty() }?.let { suppressedGroups[it] }
            if (bypassDedupe) {
                if (existing != null) {
                    suppressedGroups.remove(event)
                    if (existing.suppressed > 0) appendFlushedSummaryLocked(existing, now, produced)
                }
                val entry = newEntry(level, tag, line, event, now)
                appendLocked(entry)
                produced += entry
            } else {
                val key = featureKey(tag, event, line)
                if (existing != null && existing.featureKey == key) {
                    existing.suppressed++
                } else {
                    if (existing != null) {
                        suppressedGroups.remove(event)
                        if (existing.suppressed > 0) appendFlushedSummaryLocked(existing, now, produced)
                    }
                    val entry = newEntry(level, tag, line, event, now)
                    appendLocked(entry)
                    produced += entry
                    suppressedGroups[event] = SuppressedGroup(key, tag, level, event, line, now, 0)
                }
            }
        }
        produced.forEach(::notifyHooks)
        return produced
    }

    private fun featureKey(tag: String, event: String, line: String): String =
        "$tag|$event|" + volatileDiagFieldPattern.replace(line) { match ->
            match.groupValues[0].substringBefore('=') + "=#"
        }

    private fun newEntry(level: String, tag: String, line: String, event: String, now: Long): DiagEntry =
        DiagEntry(
            ts = LocalDateTime.now().format(timestampFormat),
            level = level,
            tag = tag,
            event = event,
            message = line,
        )

    private fun summaryEntryLocked(group: SuppressedGroup, now: Long): DiagEntry =
        newEntry(
            group.level,
            group.tag,
            "${group.line} suppressed=${group.suppressed}",
            group.event,
            now,
        )

    private fun appendFlushedSummaryLocked(group: SuppressedGroup, now: Long, produced: MutableList<DiagEntry>) {
        val summary = summaryEntryLocked(group, now)
        appendLocked(summary)
        produced += summary
    }

    private fun appendLocked(entry: DiagEntry) {
        if (entries.size >= BUFFER_CAPACITY) entries.removeFirst()
        entries.addLast(entry)
    }

    private fun flushExpiredLocked(now: Long): List<DiagEntry> {
        val window = dedupeWindowMillis.coerceAtLeast(1L)
        val produced = mutableListOf<DiagEntry>()
        val iterator = suppressedGroups.entries.iterator()
        while (iterator.hasNext()) {
            val group = iterator.next().value
            if (now - group.windowStartMs >= window) {
                iterator.remove()
                if (group.suppressed > 0) produced += summaryEntryLocked(group, now)
            }
        }
        produced.forEach(::appendLocked)
        return produced
    }

    private fun flushAllSuppressedLocked(now: Long): List<DiagEntry> {
        val produced = mutableListOf<DiagEntry>()
        suppressedGroups.values.forEach { group ->
            if (group.suppressed > 0) produced += summaryEntryLocked(group, now)
        }
        suppressedGroups.clear()
        produced.forEach(::appendLocked)
        return produced
    }

    private fun notifyHooks(entry: DiagEntry) {
        if (entry.tag != "MarsOpsAutoUpload") {
            runCatching { autoReportHook?.invoke(entry) }
            runCatching { localFileHook?.invoke(entry) }
        }
    }
}
