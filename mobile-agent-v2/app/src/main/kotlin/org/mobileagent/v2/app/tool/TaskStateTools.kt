package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.order.OrderOfflineReplay
import org.mobileagent.v2.app.order.OrderState
import org.mobileagent.v2.app.world.WorldTransitionCasStore
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class TaskStateSnapshot(val taskId: String, val state: String, val version: Long, val stateFingerprint: String)

class TaskStateStore {
    private val lock = Any()
    private val tasks = mutableMapOf<String, TaskStateSnapshot>()
    private val checkpoints = ConcurrentHashMap<Pair<String, String>, Any?>()

    fun get(taskId: String): TaskStateSnapshot? = synchronized(lock) { tasks[taskId] }

    fun transition(taskId: String, nextState: String, expectedVersion: Long?): TaskStateSnapshot {
        synchronized(lock) {
            val current = tasks[taskId] ?: snapshot(taskId, "NEW", 0L)
            if (expectedVersion != null && expectedVersion != current.version) throw ToolExecutionException(ToolErrorCode.CONFLICT, "Task state version changed", retryable = true)
            if (!isAllowed(current.state, nextState)) throw ToolExecutionException(ToolErrorCode.BLOCKED_POLICY, "Illegal task state transition")
            return snapshot(taskId, nextState, current.version + 1).also { tasks[taskId] = it }
        }
    }

    fun writeCheckpoint(taskId: String, key: String, value: Any?) {
        if (SENSITIVE_KEY.containsMatchIn(key)) throw ToolExecutionException(ToolErrorCode.BLOCKED_POLICY, "Sensitive checkpoint key rejected")
        checkpoints[taskId to key] = value
    }
    fun readCheckpoint(taskId: String, key: String): Any? = checkpoints[taskId to key]

    private fun isAllowed(from: String, to: String): Boolean {
        val orderFrom = runCatching { OrderState.valueOf(from) }.getOrNull()
        val orderTo = runCatching { OrderState.valueOf(to) }.getOrNull()
        if (orderFrom != null && orderTo != null) {
            return orderTo in when (orderFrom) {
                OrderState.S0_SELECT_APP -> setOf(OrderState.S1_OPEN_APP_AND_STORE, OrderState.ABORTED)
                OrderState.S1_OPEN_APP_AND_STORE -> setOf(OrderState.S2_SEARCH_AND_BROWSE, OrderState.HANDOFF_TO_USER, OrderState.PAUSED, OrderState.ABORTED)
                OrderState.S2_SEARCH_AND_BROWSE -> setOf(OrderState.S3_CART_AND_VERIFY, OrderState.PAUSED, OrderState.ABORTED)
                OrderState.S3_CART_AND_VERIFY -> setOf(OrderState.S4_ENTER_CHECKOUT, OrderState.PAUSED, OrderState.ABORTED)
                OrderState.S4_ENTER_CHECKOUT -> setOf(OrderState.S5_SELECT_BEST_COUPON, OrderState.PAUSED, OrderState.ABORTED)
                OrderState.S5_SELECT_BEST_COUPON -> setOf(OrderState.S6_VERIFY_ORDER_SUMMARY, OrderState.PAUSED)
                OrderState.S6_VERIFY_ORDER_SUMMARY -> setOf(OrderState.S7_CLICK_PAY_SEMANTIC_B, OrderState.S8_APPROVAL_STOP, OrderState.PAUSED)
                OrderState.S7_CLICK_PAY_SEMANTIC_B -> setOf(OrderState.S9_VERIFY_PAYMENT_RESULT, OrderState.PAUSED)
                OrderState.S8_APPROVAL_STOP -> setOf(OrderState.S9_VERIFY_PAYMENT_RESULT, OrderState.PAUSED)
                OrderState.S9_VERIFY_PAYMENT_RESULT -> setOf(OrderState.COMPLETED, OrderState.PAUSED)
                OrderState.PAUSED, OrderState.HANDOFF_TO_USER -> setOf(OrderState.S1_OPEN_APP_AND_STORE, OrderState.S2_SEARCH_AND_BROWSE, OrderState.ABORTED)
                else -> emptySet()
            }
        }
        return from == "NEW" || to in setOf("RUNNING", "PAUSED", "COMPLETED", "FAILED", "CANCELLED") && from !in setOf("COMPLETED", "FAILED", "CANCELLED")
    }

    private fun snapshot(id: String, state: String, version: Long): TaskStateSnapshot {
        val fp = MessageDigest.getInstance("SHA-256").digest("$id:$state:$version".toByteArray()).joinToString("") { "%02x".format(it) }
        return TaskStateSnapshot(id, state, version, fp)
    }

    companion object { private val SENSITIVE_KEY = Regex("(?i)(password|passwd|secret|token|api[_-]?key|otp|pin|cvv|cookie|auth)") }
}

class TaskStateToolDependencies(
    val store: TaskStateStore,
    val orderAuditLedger: OrderAuditLedger? = null,
    val orderOfflineReplay: OrderOfflineReplay? = null,
    val worldTransitionStore: WorldTransitionCasStore? = null,
)

object TaskStateTools {
    fun register(registry: ToolRegistry, dependencies: TaskStateToolDependencies) {
        val taskId = ToolParamSpec("task_id", ToolParamType.STRING, "Task identifier", required = true)
        registry.register(ToolSpec("task_transition_state", ToolCategory.TASK_STATE, "Transition a task state with version check", ToolSideEffect.LOCAL_STATE_WRITE,
            ToolSchema(listOf(taskId, ToolParamSpec("state", ToolParamType.STRING, "New state", required = true), ToolParamSpec("expected_version", ToolParamType.INTEGER, "Expected state version"))))) { a, c, cancel ->
            cancel.throwIfCancelled(); val id = a["task_id"] as String
            val expected = (a["expected_version"] as? Number)?.toLong() ?: c.expectedStateVersion
            val state = dependencies.store.transition(id, a["state"] as String, expected)
            ToolResult(true, "task_transition_state", ToolCategory.TASK_STATE, "State updated", data = mapOf("state" to state.state, "version" to state.version, "state_fingerprint" to state.stateFingerprint))
        }
        registry.register(ToolSpec("task_checkpoint_write", ToolCategory.TASK_STATE, "Write a task checkpoint value", ToolSideEffect.LOCAL_STATE_WRITE,
            ToolSchema(listOf(taskId, ToolParamSpec("key", ToolParamType.STRING, "Checkpoint key", required = true), ToolParamSpec("value", ToolParamType.STRING, "Checkpoint value", required = true))))) { a, _, c -> c.throwIfCancelled(); dependencies.store.writeCheckpoint(a["task_id"] as String, a["key"] as String, a["value"]); ToolResult(true, "task_checkpoint_write", ToolCategory.TASK_STATE, "Checkpoint stored") }
        registry.register(ToolSpec("task_checkpoint_read", ToolCategory.TASK_STATE, "Read a task checkpoint value", ToolSideEffect.READ_ONLY,
            ToolSchema(listOf(taskId, ToolParamSpec("key", ToolParamType.STRING, "Checkpoint key", required = true))))) { a, _, c -> c.throwIfCancelled(); val value = dependencies.store.readCheckpoint(a["task_id"] as String, a["key"] as String); ToolResult(true, "task_checkpoint_read", ToolCategory.TASK_STATE, "Checkpoint read", data = mapOf("value" to value)) }
        registry.register(ToolSpec("task_ledger_write", ToolCategory.TASK_STATE, "Append a task audit event", ToolSideEffect.LOCAL_STATE_WRITE,
            ToolSchema(listOf(taskId, ToolParamSpec("type", ToolParamType.STRING, "Event type", required = true))))) { a, _, c -> c.throwIfCancelled(); val event = dependencies.orderAuditLedger?.append(a["task_id"] as String, a["type"] as String); ToolResult(true, "task_ledger_write", ToolCategory.TASK_STATE, "Ledger event appended", data = mapOf("sequence" to event?.sequence)) }
        registry.register(ToolSpec("task_ledger_read", ToolCategory.TASK_STATE, "Read task audit events", ToolSideEffect.READ_ONLY,
            ToolSchema(listOf(taskId)))) { a, _, c -> c.throwIfCancelled(); val events = dependencies.orderAuditLedger?.readForSession(a["task_id"] as String).orEmpty(); ToolResult(true, "task_ledger_read", ToolCategory.TASK_STATE, "Ledger events", data = mapOf("events" to events.map { mapOf("sequence" to it.sequence, "session_id" to it.sessionId, "type" to it.type, "fields" to it.fields) })) }
        registry.register(ToolSpec("task_replay_state", ToolCategory.TASK_STATE, "Replay a sequence of order states", ToolSideEffect.READ_ONLY,
            ToolSchema(listOf(ToolParamSpec("states", ToolParamType.STRING, "Comma separated order states", required = true))))) { a, _, c ->
            c.throwIfCancelled(); val states = (a["states"] as String).split(',').map { OrderState.valueOf(it.trim()) }
            val replayed = dependencies.orderOfflineReplay?.replay(states).orEmpty()
            ToolResult(true, "task_replay_state", ToolCategory.TASK_STATE, "State replay complete", data = mapOf("states" to replayed.map { it.name }, "world_store_available" to (dependencies.worldTransitionStore != null)))
        }
    }
}
