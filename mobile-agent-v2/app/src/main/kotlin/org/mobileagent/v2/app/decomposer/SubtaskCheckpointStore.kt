package org.mobileagent.v2.app.decomposer

import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.tool.TaskStateStore
import org.mobileagent.v2.app.tool.ToolOutputSanitizer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

class SubtaskCheckpointStore(private val taskStateStore: TaskStateStore, private val orderAuditLedger: OrderAuditLedger? = null) {
    private val handoffs = ConcurrentHashMap<String, MutableMap<String, SubtaskCheckpointHandoff>>()
    private val sensitiveArtifactKey = Regex("(?i)(password|passwd|secret|token|api[_ -]?key|otp|pin|cvv|cookie|auth|phone|mobile|address|收货地址|配送地址|地址|订单号|order_id|order_no|trade_no|验证码)")
    private val sensitiveCheckpointKey = Regex("(?i)(password|passwd|secret|token|api[_-]?key|otp|pin|cvv|cookie|auth)")

    fun sanitizeHandoff(handoff: SubtaskCheckpointHandoff): SubtaskCheckpointHandoff = handoff.copy(
        planId = safeStoredId(handoff.planId),
        taskId = safeStoredId(handoff.taskId),
        subtaskId = safeStoredId(handoff.subtaskId),
        completedActions = handoff.completedActions.take(12).map { ToolOutputSanitizer.redact(it).take(160) },
        artifacts = handoff.artifacts.entries.take(16).associate { (key, value) ->
            ToolOutputSanitizer.redact(key).take(80) to if (sensitiveArtifactKey.containsMatchIn(key)) "[REDACTED]" else ToolOutputSanitizer.redact(value).take(240)
        },
        postStateFingerprint = handoff.postStateFingerprint?.let { ToolOutputSanitizer.redact(it).take(240) },
        verificationConclusion = ToolOutputSanitizer.redact(handoff.verificationConclusion).take(240),
        residualRisks = handoff.residualRisks.take(8).map { ToolOutputSanitizer.redact(it).take(160) },
    )

    fun saveHandoff(handoff: SubtaskCheckpointHandoff): SubtaskCheckpointHandoff {
        val safe = sanitizeHandoff(handoff)
        val key = planKey(safe.taskId, safe.planId)
        val planMap = handoffs.computeIfAbsent(key) { ConcurrentHashMap<String, SubtaskCheckpointHandoff>() }
        synchronized(planMap) {
            val previous = planMap[safe.subtaskId]
            if (previous?.status == SubtaskStatus.COMPLETED && safe.status != SubtaskStatus.COMPLETED) return previous
            taskStateStore.writeCheckpoint(safe.taskId, checkpointKey(safe.planId, safe.subtaskId), safe.toCompactSummary(512))
            runCatching { orderAuditLedger?.append(safe.taskId, "DECOMPOSER_SUBTASK_CHECKPOINT", mapOf(
                "plan_id" to safeKey(safe.planId), "subtask_id" to safeKey(safe.subtaskId), "status" to safe.status.name,
                "plan_revision" to safe.planRevision.toString(), "attempts" to safe.attempts.toString(),
                "duration_ms" to safe.durationMs.coerceAtLeast(0L).toString(), "error_code" to (safe.lastErrorCode?.name ?: "NONE"),
                "action_count" to safe.completedActions.size.toString(),
            )) }
            planMap[safe.subtaskId] = safe
        }
        return safe
    }

    fun readHandoff(taskId: String, planId: String, subtaskId: String): SubtaskCheckpointHandoff? =
        handoffs[planKey(safeStoredId(taskId), safeStoredId(planId))]?.let { synchronized(it) { it[safeStoredId(subtaskId)] } }

    fun readAllHandoffs(taskId: String, planId: String): Map<String, SubtaskCheckpointHandoff> =
        handoffs[planKey(safeStoredId(taskId), safeStoredId(planId))]?.let { synchronized(it) { it.toMap() } }.orEmpty()

    fun readCompletedHandoffs(taskId: String, planId: String): Map<String, SubtaskCheckpointHandoff> =
        readAllHandoffs(taskId, planId).filterValues { it.status == SubtaskStatus.COMPLETED }

    fun readRawCheckpointSummary(taskId: String, planId: String, subtaskId: String): String? =
        taskStateStore.readCheckpoint(safeStoredId(taskId), checkpointKey(safeStoredId(planId), safeStoredId(subtaskId))) as? String

    fun savePlanManifest(taskId: String, planId: String, revision: Int, status: String, completedSubtaskIds: List<String>) {
        val safeStatus = status.filter { it.isLetterOrDigit() || it in "_.-" }.take(32)
        val safeIds = completedSubtaskIds.map(::safeKey).take(64)
        taskStateStore.writeCheckpoint(safeStoredId(taskId), "decomposer_plan_${safeKey(planId)}_manifest", "revision=$revision status=$safeStatus completed=${safeIds.joinToString(",")}")
    }

    fun transitionTaskStateSafely(taskId: String, targetState: String) {
        val safeTaskId = safeStoredId(taskId)
        val current = taskStateStore.get(safeTaskId)
        if (current == null || (current.state != targetState && current.state !in setOf("COMPLETED", "FAILED", "CANCELLED"))) {
            runCatching { taskStateStore.transition(safeTaskId, targetState, current?.version) }
        }
    }

    private fun checkpointKey(planId: String, subtaskId: String) = "decomposer_plan_${safeKey(planId)}_step_${safeKey(subtaskId)}"
    private fun planKey(taskId: String, planId: String) = "$taskId::$planId"
    private fun safeStoredId(value: String): String = ToolOutputSanitizer.redact(value).ifBlank { "unknown" }
    private fun safeKey(value: String): String {
        val clean = ToolOutputSanitizer.redact(value)
            .filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "_.-" }
            .take(64).ifBlank { "unknown" }
        if (!sensitiveCheckpointKey.containsMatchIn(clean)) return clean
        return MessageDigest.getInstance("SHA-256").digest(clean.toByteArray())
            .take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
