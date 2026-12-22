package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.MarsAutonomyLevel
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalCredential
import org.mobileagent.v2.spi.voice.VoiceToolParamSpec
import org.mobileagent.v2.spi.voice.VoiceToolSpec
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

enum class ToolCategory { UI_CONTROL, PERCEPTION_QUERY, EXTERNAL_DIAG, TASK_STATE }
enum class ToolSideEffect { READ_ONLY, LOCAL_STATE_WRITE, UI_MUTATION, EXTERNAL_NETWORK, HIGH_RISK_COMMIT }
enum class ToolErrorCode { INVALID_ARGS, CANCELLED, BLOCKED_POLICY, STALE_STATE, TIMEOUT, DEBOUNCED, NOT_FOUND, CONFLICT, TRANSIENT_FAILURE, FATAL_FAILURE, INTERNAL_ERROR }
enum class ToolParamType { STRING, INTEGER, DOUBLE, BOOLEAN, ENUM }

data class ToolParamSpec(
    val name: String,
    val type: ToolParamType,
    val description: String,
    val required: Boolean = false,
    val allowedValues: List<String> = emptyList(),
    val minNumber: Double? = null,
    val maxNumber: Double? = null,
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val allowBlank: Boolean = false,
)

data class ToolSchema(val params: List<ToolParamSpec> = emptyList(), val allowAdditionalParams: Boolean = false) {
    fun paramByName(name: String): ToolParamSpec? = params.firstOrNull { it.name == name }

    fun toOpenAiParametersMap(): Map<String, Any?> {
        val properties = params.sortedBy { it.name }.associate { param ->
            param.name to buildMap<String, Any?> {
                put("type", when (param.type) {
                    ToolParamType.STRING, ToolParamType.ENUM -> "string"
                    ToolParamType.INTEGER -> "integer"
                    ToolParamType.DOUBLE -> "number"
                    ToolParamType.BOOLEAN -> "boolean"
                })
                put("description", param.description)
                if (param.allowedValues.isNotEmpty()) put("enum", param.allowedValues.sorted())
                param.minNumber?.let { put("minimum", it) }
                param.maxNumber?.let { put("maximum", it) }
                param.minLength?.let { put("minLength", it) }
                param.maxLength?.let { put("maxLength", it) }
            }
        }
        return linkedMapOf(
            "type" to "object",
            "properties" to properties,
            "required" to params.filter { it.required }.map { it.name }.sorted(),
            "additionalProperties" to allowAdditionalParams,
        )
    }
}

data class ToolSpec(
    val name: String,
    val category: ToolCategory,
    val description: String,
    val sideEffect: ToolSideEffect,
    val schema: ToolSchema = ToolSchema(),
    val defaultTimeoutMs: Long = 10_000L,
    val maxOutputChars: Int = 2_048,
    val supportsFingerprintCheck: Boolean = false,
    val debounceWindowMs: Long = 0L,
    val requiresApproval: Boolean = sideEffect == ToolSideEffect.HIGH_RISK_COMMIT,
) {
    init {
        require(Regex("^[a-z][a-z0-9_.-]{1,63}$").matches(name))
        require(description.isNotBlank() && description.length <= 140)
        require(defaultTimeoutMs > 0L && maxOutputChars >= 64 && debounceWindowMs >= 0L)
    }

    fun toOpenAiFunctionMap(): Map<String, Any?> = linkedMapOf(
        "type" to "function",
        "function" to linkedMapOf("name" to name, "description" to description, "parameters" to schema.toOpenAiParametersMap()),
    )

    fun toVoiceToolSpec(): VoiceToolSpec = VoiceToolSpec(
        name = name,
        description = description,
        parameters = schema.params.sortedBy { it.name }.map {
            VoiceToolParamSpec(it.name, when (it.type) {
                ToolParamType.INTEGER, ToolParamType.DOUBLE -> "number"
                ToolParamType.BOOLEAN -> "boolean"
                else -> "string"
            }, it.description, it.required)
        },
    )
}

sealed interface ToolPolicyVerdict {
    data object Allow : ToolPolicyVerdict
    data class Deny(val reasonCode: String, val detail: String, val requiresApproval: Boolean = false) : ToolPolicyVerdict
}
fun interface ToolPolicyEvaluator { fun evaluate(spec: ToolSpec, args: Map<String, Any?>, context: ToolCallContext): ToolPolicyVerdict }

class ToolCancelHandle {
    private val reason = AtomicReference<String?>(null)
    private val hooks = CopyOnWriteArrayList<() -> Unit>()
    fun isCancelled(): Boolean = reason.get() != null
    fun cancelReason(): String? = reason.get()
    fun cancel(reason: String) {
        if (this.reason.compareAndSet(null, reason)) hooks.forEach { runCatching(it) }
    }
    fun registerOnCancel(hook: () -> Unit) {
        hooks += hook
        if (isCancelled() && hooks.remove(hook)) runCatching(hook)
    }
    fun throwIfCancelled() { cancelReason()?.let { throw ToolCancelledException(it) } }
}

class ToolCancelledException(val reason: String) : RuntimeException(reason)
class ToolExecutionException(
    val errorCode: ToolErrorCode,
    message: String,
    val retryable: Boolean = errorCode == ToolErrorCode.TRANSIENT_FAILURE || errorCode == ToolErrorCode.TIMEOUT,
    val correctionHint: String? = null,
    val data: Map<String, Any?> = emptyMap(),
    cause: Throwable? = null,
) : RuntimeException(message, cause)

data class ToolCallContext(
    val callId: String = "", val sessionId: String = "default", val taskId: String = "", val caller: String = "unknown",
    val timeoutMs: Long? = null, val expectedFingerprint: String? = null,
    val currentFingerprintProvider: (() -> String?)? = null, val expectedStateVersion: Long? = null,
    val idempotencyKey: String? = null, val autonomyLevel: MarsAutonomyLevel = MarsAutonomyLevel.SUPERVISED,
    val approvalGranted: Boolean = false, val approvalTicketId: String? = null, val tainted: Boolean = false,
    val cancelSignal: () -> Boolean = { false }, val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    val policyOverride: ToolPolicyEvaluator? = null, val metadata: Map<String, String> = emptyMap(),
    val approvalCredential: HighRiskApprovalCredential? = null,
)

data class ToolResult(
    val ok: Boolean, val toolName: String, val category: ToolCategory, val output: String,
    val summary: String? = null, val data: Map<String, Any?> = emptyMap(), val errorCode: ToolErrorCode? = null,
    val errorDetail: String? = null, val correctionHint: String? = null, val retryable: Boolean = false,
    val truncated: Boolean = false, val redacted: Boolean = false, val deduplicated: Boolean = false,
    val durationMs: Long = 0L, val postStateFingerprint: String? = null,
)
fun interface ToolHandler { fun execute(args: Map<String, Any?>, context: ToolCallContext, cancelHandle: ToolCancelHandle): ToolResult }
data class RegisteredTool(val spec: ToolSpec, val handler: ToolHandler)

data class ToolAuditMetrics(
    val toolName: String, val category: ToolCategory, val ok: Boolean, val errorCode: ToolErrorCode?,
    val durationMs: Long, val truncated: Boolean, val timestampMs: Long, val sessionId: String,
) {
    fun toStructuredMap(): Map<String, Any?> = linkedMapOf(
        "tool_name" to toolName, "category" to category.name, "ok" to ok,
        "error_code" to errorCode?.name, "duration_ms" to durationMs, "truncated" to truncated,
    )
}
fun interface ToolAuditSink { fun record(metrics: ToolAuditMetrics) }

object ToolArgCoercer {
    fun fromStringMap(schema: ToolSchema, stringArgs: Map<String, String>): Map<String, Any?> = stringArgs.mapValues { (name, raw) ->
        when (schema.paramByName(name)?.type) {
            ToolParamType.INTEGER -> raw.toLongOrNull() ?: raw
            ToolParamType.DOUBLE -> raw.toDoubleOrNull() ?: raw
            ToolParamType.BOOLEAN -> when (raw.lowercase()) { "true" -> true; "false" -> false; else -> raw }
            else -> raw
        }
    }
}
