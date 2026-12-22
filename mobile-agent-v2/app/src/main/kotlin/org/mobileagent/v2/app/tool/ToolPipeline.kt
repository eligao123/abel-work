package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalBinding
import org.mobileagent.v2.app.tool.approval.OneTimeHighRiskApprovalVerifier
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

interface ToolInterceptor { val name: String }
class SchemaValidationInterceptor : ToolInterceptor { override val name = "schema_validation" }
class SafetyPolicyGateInterceptor : ToolInterceptor { override val name = "estop_policy_gate" }
class DebounceAndFingerprintInterceptor : ToolInterceptor { override val name = "debounce_fingerprint" }
class TimeoutAndExecutionInterceptor : ToolInterceptor { override val name = "timeout_execution" }
class PostProcessAndAuditInterceptor : ToolInterceptor { override val name = "post_trim_redact_audit" }

class ToolPipeline(
    val registry: ToolRegistry,
    private val policyEvaluator: ToolPolicyEvaluator? = null,
    private val auditSink: ToolAuditSink = ToolAuditSink {},
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val idempotencyTtlMs: Long = 60_000L,
    private val highRiskApprovalVerifier: OneTimeHighRiskApprovalVerifier? = null,
) {
    val interceptors: List<ToolInterceptor> = listOf(
        SchemaValidationInterceptor(), SafetyPolicyGateInterceptor(), DebounceAndFingerprintInterceptor(),
        TimeoutAndExecutionInterceptor(), PostProcessAndAuditInterceptor(),
    )
    val interceptorNames: List<String> get() = interceptors.map { it.name }
    private data class Cached(val atMs: Long, val result: ToolResult)
    private val cache = ConcurrentHashMap<String, Cached>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    fun execute(toolName: String, args: Map<String, Any?> = emptyMap(), context: ToolCallContext = ToolCallContext()): ToolResult {
        val start = nowMs()
        val registered = registry.get(toolName)
        val spec = registered?.spec
        val cancel = ToolCancelHandle()
        var result = when {
            registered == null -> failure(toolName, ToolCategory.TASK_STATE, ToolErrorCode.NOT_FOUND, "Tool is not registered")
            else -> validate(spec!!, args)
        }
        if (result == null) result = safety(spec!!, args, context)
        var reservation: String? = null
        if (result == null) result = fingerprint(spec!!, context)
        if (result == null) result = approvalAndPolicy(spec!!, args, context)
        if (result == null) {
            val toolSpec = spec!!
            val explicitKey = context.idempotencyKey?.let { "id:${context.sessionId}:${toolSpec.name}:$it" }
            val debounced = toolSpec.debounceWindowMs > 0 && toolSpec.sideEffect != ToolSideEffect.READ_ONLY
            val key = explicitKey ?: if (debounced) {
                "db:${context.sessionId}:${toolSpec.name}:${canonicalHash(args)}:${context.expectedFingerprint.orEmpty()}"
            } else null
            if (key != null) {
                if (!inFlight.add(key)) {
                    result = failure(toolSpec.name, toolSpec.category, ToolErrorCode.DEBOUNCED, "Matching operation is still running", retryable = true)
                } else {
                    val cached = cache[key]
                    val ttl = if (explicitKey != null) idempotencyTtlMs else toolSpec.debounceWindowMs
                    if (cached != null && nowMs() - cached.atMs <= ttl) {
                        val data = if (debounced) cached.result.data + ("debounced" to true) else cached.result.data
                        result = cached.result.copy(deduplicated = true, data = data)
                        inFlight.remove(key)
                    } else {
                        reservation = key
                    }
                }
            }
        }
        if (result == null) {
            try {
                val executed = executeWithTimeout(registered!!, args, context, cancel)
                if (reservation != null && (executed.ok ||
                        (reservation.startsWith("id:") && executed.errorCode !in setOf(
                            ToolErrorCode.CANCELLED, ToolErrorCode.TIMEOUT, ToolErrorCode.DEBOUNCED,
                        )))
                ) {
                    synchronized(cache) {
                        val cachedAt = nowMs()
                        if (cache.size >= 512) {
                            val expirationAge = maxOf(idempotencyTtlMs, 60_000L)
                            cache.entries.removeIf { cachedAt - it.value.atMs > expirationAge }
                        }
                        if (cache.size >= 512) {
                            cache.entries.minByOrNull { it.value.atMs }?.let { cache.remove(it.key, it.value) }
                        }
                        cache[reservation] = Cached(cachedAt, executed)
                    }
                }
                result = executed
            } finally {
                reservation?.let(inFlight::remove)
            }
        }
        val duration = (nowMs() - start).coerceAtLeast(0L)
        val finalResult = postProcess(result!!.copy(toolName = spec?.name ?: toolName, category = spec?.category ?: result!!.category, durationMs = duration), spec)
        val metrics = ToolAuditMetrics(spec?.name ?: "unknown_tool", finalResult.category, finalResult.ok, finalResult.errorCode,
            finalResult.durationMs, finalResult.truncated, nowMs(), context.sessionId)
        runCatching { auditSink.record(metrics) }
        runCatching { MarsDiagLog.toolExecution(metrics.toolName, metrics.category.name, metrics.ok, metrics.errorCode?.name, metrics.durationMs, metrics.truncated) }
        return finalResult
    }

    private fun validate(spec: ToolSpec, args: Map<String, Any?>): ToolResult? {
        val errors = mutableListOf<String>()
        spec.schema.params.forEach { p ->
            val value = args[p.name]
            if (value == null) {
                if (p.required) errors += "${p.name}: required"
                return@forEach
            }
            when (p.type) {
                ToolParamType.STRING -> if (value !is String) errors += "${p.name}: expected string" else {
                    if (!p.allowBlank && value.isBlank()) errors += "${p.name}: must not be blank"
                    if (p.minLength != null && value.length < p.minLength) errors += "${p.name}: too short"
                    if (p.maxLength != null && value.length > p.maxLength) errors += "${p.name}: too long"
                }
                ToolParamType.INTEGER -> if (value !is Byte && value !is Short && value !is Int && value !is Long) errors += "${p.name}: expected integer" else {
                    val n = (value as Number).toDouble(); if (p.minNumber != null && n < p.minNumber || p.maxNumber != null && n > p.maxNumber) errors += "${p.name}: out of range"
                }
                ToolParamType.DOUBLE -> if (value !is Number || !value.toDouble().isFinite()) errors += "${p.name}: expected finite number" else if (p.minNumber != null && value.toDouble() < p.minNumber || p.maxNumber != null && value.toDouble() > p.maxNumber) errors += "${p.name}: out of range"
                ToolParamType.BOOLEAN -> if (value !is Boolean) errors += "${p.name}: expected boolean"
                ToolParamType.ENUM -> if (value !is String || value !in p.allowedValues) errors += "${p.name}: expected one of ${p.allowedValues.sorted().joinToString()}"
            }
        }
        if (!spec.schema.allowAdditionalParams) args.keys.filter { spec.schema.paramByName(it) == null }.sorted().forEach { errors += "$it: unknown parameter" }
        return if (errors.isEmpty()) null else ToolResult(false, spec.name, spec.category, "Invalid tool arguments", errorCode = ToolErrorCode.INVALID_ARGS,
            errorDetail = errors.joinToString("; "), correctionHint = errors.joinToString("\n"), data = mapOf("validation_errors" to errors))
    }

    private fun safety(spec: ToolSpec, args: Map<String, Any?>, context: ToolCallContext): ToolResult? {
        if (context.emergencyStopBus.isKilled() || runCatching(context.cancelSignal).getOrDefault(false) || Thread.currentThread().isInterrupted)
            return failure(spec.name, spec.category, ToolErrorCode.CANCELLED, "Execution cancelled")
        if (context.tainted || (spec.sideEffect != ToolSideEffect.READ_ONLY && args.values.any { Gate1TaintScanner.containsTaint(it.toString()) }))
            return failure(spec.name, spec.category, ToolErrorCode.BLOCKED_POLICY, "Tainted input rejected")
        return null
    }

    private fun approvalAndPolicy(spec: ToolSpec, args: Map<String, Any?>, context: ToolCallContext): ToolResult? {
        if (spec.requiresApproval || spec.sideEffect == ToolSideEffect.HIGH_RISK_COMMIT) {
            if (spec.name == "ui_payment_commit") {
                val contextTicket = context.approvalTicketId?.trim().orEmpty()
                val argumentTicket = args["approval_ticket_id"] as? String
                if (contextTicket.isEmpty() || contextTicket != argumentTicket) return approvalBlocked(spec)
            } else {
                val credential = context.approvalCredential ?: return approvalBlocked(spec)
                val binding = HighRiskApprovalBinding(
                    toolName = spec.name,
                    argsSha256 = canonicalHash(args),
                    expectedFingerprint = context.expectedFingerprint.orEmpty(),
                    captureId = context.metadata["capture_id"].orEmpty(),
                    planId = context.metadata["plan_id"].orEmpty(),
                    subtaskId = context.metadata["subtask_id"].orEmpty(),
                    callId = context.callId,
                    deadlineMs = credential.binding.deadlineMs,
                )
                if (highRiskApprovalVerifier?.consume(credential, binding) != true) return approvalBlocked(spec)
            }
        }
        for (evaluator in listOfNotNull(context.policyOverride, policyEvaluator)) {
            when (val verdict = runCatching { evaluator.evaluate(spec, args, context) }.getOrElse { ToolPolicyVerdict.Deny("POLICY_ERROR", "Policy evaluation failed") }) {
                ToolPolicyVerdict.Allow -> Unit
                is ToolPolicyVerdict.Deny -> return ToolResult(false, spec.name, spec.category, verdict.detail, errorCode = ToolErrorCode.BLOCKED_POLICY,
                    errorDetail = verdict.detail, data = mapOf("reason_code" to verdict.reasonCode, "requires_approval" to verdict.requiresApproval))
            }
        }
        return null
    }

    private fun fingerprint(spec: ToolSpec, context: ToolCallContext): ToolResult? {
        if ((spec.supportsFingerprintCheck || context.expectedFingerprint != null) && context.expectedFingerprint != null && context.currentFingerprintProvider != null) {
            val current = runCatching(context.currentFingerprintProvider).getOrNull()
            if (current != context.expectedFingerprint) return failure(spec.name, spec.category, ToolErrorCode.STALE_STATE, "Surface fingerprint changed", retryable = true)
        }
        return null
    }

    private fun executeWithTimeout(tool: RegisteredTool, args: Map<String, Any?>, context: ToolCallContext, cancel: ToolCancelHandle): ToolResult {
        val timeout = (context.timeoutMs ?: tool.spec.defaultTimeoutMs).coerceAtLeast(1L)
        val future: Future<ToolResult> = SHARED_EXECUTOR.submit<ToolResult> {
            if (context.emergencyStopBus.isKilled()) cancel.cancel("EMERGENCY_STOP")
            cancel.throwIfCancelled()
            tool.handler.execute(args, context, cancel)
        }
        val estop: () -> Unit = {
            if (context.emergencyStopBus.isKilled()) {
                cancel.cancel("EMERGENCY_STOP")
                future.cancel(true)
            }
        }
        context.emergencyStopBus.addListener(estop)
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout)
            while (true) {
                if (context.emergencyStopBus.isKilled()) {
                    cancel.cancel("EMERGENCY_STOP")
                    future.cancel(true)
                    return failure(tool.spec.name, tool.spec.category, ToolErrorCode.CANCELLED, "Emergency stop", retryable = false)
                }
                if (runCatching(context.cancelSignal).getOrDefault(false)) {
                    cancel.cancel("CANCELLED"); future.cancel(true)
                    return failure(tool.spec.name, tool.spec.category, ToolErrorCode.CANCELLED, "Execution cancelled")
                }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) {
                    cancel.cancel("TIMEOUT"); future.cancel(true)
                    return failure(tool.spec.name, tool.spec.category, ToolErrorCode.TIMEOUT, "Tool timed out", retryable = true)
                }
                try { return future.get(minOf(15L, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L)), TimeUnit.MILLISECONDS) }
                catch (_: TimeoutException) { }
                catch (_: CancellationException) {
                    return failure(tool.spec.name, tool.spec.category, ToolErrorCode.CANCELLED, "Execution cancelled")
                }
                catch (e: ExecutionException) { return mapException(tool.spec, e.cause ?: e) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); cancel.cancel("CANCELLED"); future.cancel(true); return failure(tool.spec.name, tool.spec.category, ToolErrorCode.CANCELLED, "Execution interrupted") }
            }
        } finally { context.emergencyStopBus.removeListener(estop) }
    }

    private fun mapException(spec: ToolSpec, error: Throwable): ToolResult {
        val cause = if (error is ToolCancelledException) error else error
        val code = when (cause) {
            is ToolCancelledException -> ToolErrorCode.CANCELLED
            is SocketTimeoutException -> ToolErrorCode.TIMEOUT
            is ToolExecutionException -> cause.errorCode
            is UnknownHostException, is ConnectException, is IOException -> ToolErrorCode.TRANSIENT_FAILURE
            is IllegalArgumentException -> ToolErrorCode.INVALID_ARGS
            is SecurityException -> ToolErrorCode.BLOCKED_POLICY
            else -> ToolErrorCode.FATAL_FAILURE
        }
        return ToolResult(false, spec.name, spec.category, "Tool execution failed", errorCode = code,
            errorDetail = (cause as? ToolExecutionException)?.message ?: code.name,
            correctionHint = (cause as? ToolExecutionException)?.correctionHint,
            retryable = (cause as? ToolExecutionException)?.retryable ?: (code == ToolErrorCode.TIMEOUT || code == ToolErrorCode.TRANSIENT_FAILURE),
            data = (cause as? ToolExecutionException)?.data.orEmpty())
    }

    private fun postProcess(result: ToolResult, spec: ToolSpec?): ToolResult {
        val clean = ToolOutputSanitizer.sanitize(result).result
        if (spec == null) return clean
        val (output, truncated) = ToolOutputSanitizer.truncateOutput(clean.output, spec.maxOutputChars)
        return clean.copy(output = output, summary = ToolOutputSanitizer.distillSummary(output, clean.summary), truncated = clean.truncated || truncated)
    }

    private fun canonicalHash(args: Map<String, Any?>): String = MessageDigest.getInstance("SHA-256")
        .digest(org.mobileagent.v2.app.cloud.CanonicalJsonSerializer.encode(args).toByteArray()).joinToString("") { "%02x".format(it) }

    private fun failure(name: String, category: ToolCategory, code: ToolErrorCode, detail: String, retryable: Boolean = false) =
        ToolResult(false, name, category, detail, errorCode = code, errorDetail = detail, retryable = retryable)

    private fun approvalBlocked(spec: ToolSpec) = ToolResult(false, spec.name, spec.category, "Approval required",
        errorCode = ToolErrorCode.BLOCKED_POLICY, errorDetail = "A valid one-time StrongBox approval is required",
        data = mapOf("requires_approval" to true))

    companion object {
        private val SHARED_EXECUTOR = Executors.newCachedThreadPool { task ->
            Thread(task, "mars-tool-worker").apply { isDaemon = true }
        }
    }
}
