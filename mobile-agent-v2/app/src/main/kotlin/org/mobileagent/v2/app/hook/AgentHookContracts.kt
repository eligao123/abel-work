package org.mobileagent.v2.app.hook

import java.util.Locale

/** Lifecycle events where optional hooks may observe or tighten agent behavior. */
enum class AgentHookEvent {
    BEFORE_TOOL_CALL,
    AFTER_TOOL_CALL,
    BEFORE_COMPACTION,
    AFTER_COMPACTION,
    BEFORE_FINAL_ANSWER,
}

/**
 * Failure semantics for a registered hook.
 *
 * [FAIL_CLOSED] is intended for safety/policy hooks: an exception blocks with `HOOK_EXCEPTION:<id>`.
 * [FAIL_OPEN_LOG] is intended for audit/telemetry hooks: an exception is recorded and execution continues.
 */
enum class HookFailurePolicy {
    FAIL_CLOSED,
    FAIL_OPEN_LOG,
}

/**
 * Immutable snapshot passed to hook handlers.
 *
 * Callers must never place raw secrets, credentials, or full tool argument payloads in [metadata];
 * hooks may only tighten or annotate behavior and can never downgrade a policy decision.
 */
data class AgentHookContext(
    val event: AgentHookEvent,
    val domain: String,
    val scopeKey: String,
    val toolName: String? = null,
    val riskTier: String? = null,
    val success: Boolean? = null,
    val containsUntrusted: Boolean = false,
    val metadata: Map<String, String> = emptyMap(),
)

sealed class HookDecision {
    object Allow : HookDecision()

    data class Block(val reasonCode: String, val detail: String) : HookDecision()

    data class Annotate(val note: String) : HookDecision()
}

data class HookChainResult(
    val allowed: Boolean,
    val blockedBy: String? = null,
    val blockReasonCode: String? = null,
    val blockDetail: String? = null,
    val annotations: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
)

fun interface AgentHookHandler {
    fun handle(context: AgentHookContext): HookDecision
}

data class AgentHookRegistration(
    val id: String,
    val events: Set<AgentHookEvent>,
    val priority: Int = 100,
    val failurePolicy: HookFailurePolicy = HookFailurePolicy.FAIL_OPEN_LOG,
    val handler: AgentHookHandler,
)

/**
 * Conservative, pure-Kotlin detector for untrusted output boundary markers.
 * Used only to populate [AgentHookContext.containsUntrusted]; it never authorizes or relaxes access.
 */
fun containsUntrustedHookMarker(text: String): Boolean {
    if (text.isBlank()) return false
    val upper = text.uppercase(Locale.ROOT)
    return upper.contains("<<<UNTRUSTED") ||
        upper.contains("[UNTRUSTED") ||
        upper.contains("<UNTRUSTED_") ||
        upper.contains("UNTRUSTED_TOOL_OUTPUT") ||
        upper.contains("UNTRUSTED_COMMAND_OUTPUT") ||
        upper.contains("UNTRUSTED_SEGMENT=TRUE") ||
        upper.contains("UNTRUSTED_RAG_HITS") ||
        upper.contains("UNTRUSTED_KB_CONTEXT") ||
        upper.contains("EXTERNAL_TOOL_OUTPUT") ||
        upper.contains("SURFACE_DATA_")
}
