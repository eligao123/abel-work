package org.mobileagent.v2.app.hook

import java.util.concurrent.CancellationException

/**
 * Thread-safe, deterministic lifecycle hook registry.
 *
 * Dispatch order is always `(priority asc, registrationOrder asc)`. The first [HookDecision.Block]
 * short-circuits immediately. Hooks can only observe, annotate, or block; they can never loosen a
 * policy, approval, or verification decision made by the caller.
 */
class AgentHookRegistry {
    private data class Entry(
        val registration: AgentHookRegistration,
        val order: Long,
    )

    private val lock = Any()
    private val entries = mutableListOf<Entry>()
    private var nextOrder: Long = 0L

    fun register(registration: AgentHookRegistration) {
        require(ID_REGEX.matches(registration.id)) {
            "INVALID_HOOK_ID: hook id must match ^[A-Za-z0-9._-]{2,80}$"
        }
        synchronized(lock) {
            require(entries.none { it.registration.id == registration.id }) {
                "DUPLICATE_HOOK_ID: hook '${registration.id}' is already registered"
            }
            entries += Entry(registration, nextOrder++)
        }
    }

    fun unregister(id: String): Boolean = synchronized(lock) {
        entries.removeAll { it.registration.id == id }
    }

    fun list(): List<AgentHookRegistration> = synchronized(lock) {
        entries.sortedWith(compareBy<Entry> { it.registration.priority }.thenBy { it.order })
            .map { it.registration }
    }

    fun dispatch(event: AgentHookEvent, context: AgentHookContext): HookChainResult {
        val snapshot = synchronized(lock) {
            entries.asSequence()
                .filter { event in it.registration.events }
                .sortedWith(compareBy<Entry> { it.registration.priority }.thenBy { it.order })
                .map { it.registration }
                .toList()
        }
        val annotations = mutableListOf<String>()
        val errors = mutableListOf<String>()
        for (registration in snapshot) {
            val decision = try {
                registration.handler.handle(context)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val errorKind = t::class.simpleName ?: "error"
                when (registration.failurePolicy) {
                    HookFailurePolicy.FAIL_CLOSED -> {
                        errors += "${registration.id}:FAIL_CLOSED:$errorKind"
                        return HookChainResult(
                            allowed = false,
                            blockedBy = registration.id,
                            blockReasonCode = "HOOK_EXCEPTION:${registration.id}",
                            blockDetail = "hook failed closed ($errorKind)",
                            annotations = annotations.toList(),
                            errors = errors.toList(),
                        )
                    }
                    HookFailurePolicy.FAIL_OPEN_LOG -> {
                        errors += "${registration.id}:FAIL_OPEN_LOG:$errorKind"
                        continue
                    }
                }
            }
            when (decision) {
                HookDecision.Allow -> Unit
                is HookDecision.Block -> {
                    return HookChainResult(
                        allowed = false,
                        blockedBy = registration.id,
                        blockReasonCode = decision.reasonCode,
                        blockDetail = decision.detail,
                        annotations = annotations.toList(),
                        errors = errors.toList(),
                    )
                }
                is HookDecision.Annotate -> {
                    val normalized = normalizeAnnotation(decision.note)
                    if (normalized.isNotEmpty()) annotations += normalized
                }
            }
        }
        return HookChainResult(
            allowed = true,
            annotations = annotations.toList(),
            errors = errors.toList(),
        )
    }

    private fun normalizeAnnotation(note: String): String =
        note.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(MAX_ANNOTATION_CHARS)

    companion object {
        const val MAX_ANNOTATION_CHARS: Int = 240
        private val ID_REGEX = Regex("^[A-Za-z0-9._-]{2,80}$")
    }
}

/** Built-in safe hooks that only annotate or emit sanitized audit summaries. */
object BuiltInAgentHooks {
    const val UNTRUSTED_DATA_OBSERVED: String = "UNTRUSTED_DATA_OBSERVED"
    const val UNTRUSTED_OUTPUT_HOOK_ID: String = "builtin.untrusted_output_annotation"
    const val AUDIT_CALLBACK_HOOK_ID: String = "builtin.audit_callback"

    fun untrustedOutputAnnotationHook(): AgentHookRegistration = AgentHookRegistration(
        id = UNTRUSTED_OUTPUT_HOOK_ID,
        events = setOf(AgentHookEvent.AFTER_TOOL_CALL, AgentHookEvent.AFTER_COMPACTION),
        priority = 50,
        failurePolicy = HookFailurePolicy.FAIL_OPEN_LOG,
        handler = AgentHookHandler { context ->
            if (context.containsUntrusted) {
                HookDecision.Annotate(UNTRUSTED_DATA_OBSERVED)
            } else {
                HookDecision.Allow
            }
        },
    )

    /**
     * Emits a sanitized summary for every lifecycle event. Tool arguments and metadata values are
     * deliberately excluded so credentials or user payloads cannot leak through audit logging.
     */
    fun auditCallbackHook(onAudit: (String, String) -> Unit): AgentHookRegistration = AgentHookRegistration(
        id = AUDIT_CALLBACK_HOOK_ID,
        events = AgentHookEvent.values().toSet(),
        priority = 200,
        failurePolicy = HookFailurePolicy.FAIL_OPEN_LOG,
        handler = AgentHookHandler { context ->
            onAudit(context.event.name, sanitizedAuditSummary(context))
            HookDecision.Allow
        },
    )

    fun defaultRegistry(onAudit: ((String, String) -> Unit)? = null): AgentHookRegistry =
        AgentHookRegistry().also { registry ->
            registry.register(untrustedOutputAnnotationHook())
            if (onAudit != null) registry.register(auditCallbackHook(onAudit))
        }

    private fun sanitizedAuditSummary(context: AgentHookContext): String = buildString {
        append("event=").append(context.event.name)
        append(",domain=").append(safeToken(context.domain))
        append(",scopeKey=").append(safeToken(context.scopeKey))
        append(",toolName=").append(safeToken(context.toolName ?: "-"))
        append(",riskTier=").append(safeToken(context.riskTier ?: "-"))
        append(",success=").append(context.success?.toString() ?: "-")
        append(",containsUntrusted=").append(context.containsUntrusted)
    }

    private fun safeToken(raw: String): String =
        raw.filter { !it.isISOControl() && it != ',' && it != '=' && !it.isWhitespace() }
            .take(80)
            .ifEmpty { "-" }
}
