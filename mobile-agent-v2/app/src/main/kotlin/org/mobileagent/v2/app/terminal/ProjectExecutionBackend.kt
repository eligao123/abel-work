package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.kernel.StrictJsonCodec

/** Execution target for Plan-to-Do engineering projects (on-device S24 vs remote host mars-node-daemon). */
sealed interface ProjectExecutionTarget {
    val id: String

    data object LocalDevice : ProjectExecutionTarget {
        override val id: String = LOCAL_DEVICE_ID
    }

    data class RemoteMarsNode(
        val nodeId: String,
        val endpointUrl: String,
    ) : ProjectExecutionTarget {
        init {
            require(nodeId.isNotBlank()) { "remote nodeId must not be blank" }
            val uri = runCatching { java.net.URI(endpointUrl) }.getOrNull()
            val scheme = uri?.scheme
            val host = uri?.host
            val secure = scheme.equals("https", ignoreCase = true) && !host.isNullOrBlank()
            val loopbackHttp = scheme.equals("http", ignoreCase = true) &&
                host.equals("127.0.0.1", ignoreCase = true).or(host.equals("localhost", ignoreCase = true))
            require(
                uri != null && (secure || loopbackHttp) && uri.userInfo == null &&
                    uri.rawQuery == null && uri.rawFragment == null,
            ) { "remote node endpoint must use HTTPS or http://127.0.0.1 / http://localhost" }
        }

        override val id: String = "REMOTE_MARS_NODE:$nodeId"
    }

    companion object {
        const val LOCAL_DEVICE_ID = "LOCAL_DEVICE"
    }
}

/** 1:1 mirror of `mars-node-daemon/src/protocol.rs` FrameKind. */
enum class RemoteNodeFrameKind(val wire: String) {
    PLAN("PLAN"),
    PROGRESS("PROGRESS"),
    ASK_USER("ASK_USER"),
    APPROVAL_REQ("APPROVAL_REQ"),
    ARTIFACT("ARTIFACT");

    companion object {
        fun fromWire(value: String?): RemoteNodeFrameKind? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
    }
}

/** 1:1 mirror of `mars-node-daemon/src/protocol.rs` TaskStatus. */
enum class RemoteNodeTaskStatus(val wire: String) {
    QUEUED("QUEUED"),
    PLANNING("PLANNING"),
    EXECUTING("EXECUTING"),
    VERIFYING("VERIFYING"),
    WAITING_USER("WAITING_USER"),
    WAITING_APPROVAL("WAITING_APPROVAL"),
    COMPLETED("COMPLETED"),
    FAILED("FAILED"),
    CANCELLED("CANCELLED");

    val isTerminal: Boolean get() = this == COMPLETED || this == FAILED || this == CANCELLED

    companion object {
        fun fromWire(value: String?): RemoteNodeTaskStatus? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
    }
}

/** 1:1 mirror of `mars-node-daemon/src/protocol.rs` EventFrame. */
data class RemoteNodeEventFrame(
    val kind: RemoteNodeFrameKind,
    val taskId: String,
    val seq: Long,
    val timestampMs: Long,
    val payloadJson: String,
    val sha256: String,
)

/** Unified project execution contract shared by on-device Workstation and Phase-4 remote mars-node-daemon. */
interface ProjectExecutionBackend {
    val target: ProjectExecutionTarget

    fun startCommand(
        command: List<String>,
        workspace: String? = null,
        askUser: String? = null,
        canStart: () -> Boolean = { true },
    ): Boolean = false

    fun startProject(
        goal: String,
        chatSessionId: String?,
        requirePlanApproval: Boolean = true,
        activeProjectDir: String? = null,
        canStart: () -> Boolean = { true },
        executionMode: WorkstationExecutionMode? = null,
    ): Boolean

    fun approvePlan(runId: String): Boolean
    fun revisePlan(runId: String, feedback: String): Boolean
    fun cancelPlan(runId: String): Boolean
    fun approveL2(approvalId: String)
    fun rejectL2(approvalId: String, reason: String = "用户拒绝执行此高危操作")
    fun confirmDelivery(runId: String)
    fun rollbackDelivery(runId: String)
}

/**
 * Reserved Phase-4 wire client matching `mars-node-daemon/src/server.rs` `/v1/tasks` REST + SSE routes:
 * - `POST /v1/tasks`
 * - `GET /v1/tasks/{task_id}`
 * - `GET /v1/tasks/{task_id}/events` (with `last_seq` / `Last-Event-ID`)
 * - `POST /v1/tasks/{task_id}/answer`
 * - `POST /v1/tasks/{task_id}/approve`
 * - `POST /v1/tasks/{task_id}/cancel`
 */
interface RemoteMarsNodeTaskClient {
    fun submitTask(command: List<String>, workspace: String? = null, askUser: String? = null): String
    fun getTaskStatus(taskId: String): RemoteNodeTaskStatus?
    fun streamEvents(taskId: String, lastSeq: Long, onFrame: (RemoteNodeEventFrame) -> Unit)
    fun answer(taskId: String, answer: String): Boolean
    fun approve(taskId: String, approved: Boolean): Boolean
    fun cancel(taskId: String): Boolean
}

/** Local S24 execution backend delegating to [WorkstationController]. */
class LocalProjectExecutionBackend(
    private val controller: WorkstationController,
) : ProjectExecutionBackend {
    override val target: ProjectExecutionTarget = ProjectExecutionTarget.LocalDevice

    override fun startProject(
        goal: String,
        chatSessionId: String?,
        requirePlanApproval: Boolean,
        activeProjectDir: String?,
        canStart: () -> Boolean,
        executionMode: WorkstationExecutionMode?,
    ): Boolean = controller.startProjectTask(
        goal = goal,
        canStart = canStart,
        sessionId = chatSessionId,
        requirePlanApproval = requirePlanApproval,
        activeProjectDir = activeProjectDir,
        executionMode = executionMode,
    )

    override fun approvePlan(runId: String) = controller.approvePlan(runId)

    override fun revisePlan(runId: String, feedback: String) = controller.revisePlan(runId, feedback)

    override fun cancelPlan(runId: String) = controller.cancelPlan(runId)

    override fun approveL2(approvalId: String) = controller.approvePendingL2(approvalId)

    override fun rejectL2(approvalId: String, reason: String) = controller.rejectPendingL2(approvalId, reason)

    override fun confirmDelivery(runId: String) = controller.confirmFinalReview(runId)

    override fun rollbackDelivery(runId: String) = controller.rollbackFinalReview(runId)
}

/** Mapped UI/domain event produced from a [RemoteNodeEventFrame] so remote tasks reuse the exact chat cards. */
sealed interface MappedRemoteNodeEvent {
    data class PlanReady(val plan: WorkstationProjectPlan) : MappedRemoteNodeEvent
    data class Progress(
        val taskId: String,
        val status: RemoteNodeTaskStatus?,
        val message: String,
        val todoId: String? = null,
        val todoStatus: PlanTodoStatus? = null,
    ) : MappedRemoteNodeEvent

    data class AskUser(val taskId: String, val question: String) : MappedRemoteNodeEvent
    data class ApprovalNeeded(val card: WorkstationChatL2CardPayload) : MappedRemoteNodeEvent
    data class DeliveryArtifact(val card: WorkstationDeliveryCardPayload) : MappedRemoteNodeEvent
}

/** Pure mapper converting `mars-node-daemon` event frames into Mars timeline models. */
object RemoteMarsNodeFrameMapper {
    private val codec = StrictJsonCodec()

    fun map(
        frame: RemoteNodeEventFrame,
        target: ProjectExecutionTarget.RemoteMarsNode,
        bearerToken: String? = null,
    ): MappedRemoteNodeEvent? = mapWithSecrets(frame, target, listOfNotNull(bearerToken))

    internal fun mapWithSecrets(
        frame: RemoteNodeEventFrame,
        target: ProjectExecutionTarget.RemoteMarsNode,
        secrets: List<String>,
    ): MappedRemoteNodeEvent? {
        val payload = runCatching { codec.parseObject(frame.payloadJson) }.getOrNull() ?: return null
        if (containsRemoteSecret(payload, null) || containsRemoteSecret(frame.taskId, null) ||
            secrets.any { containsRemoteSecret(payload, it) || containsRemoteSecret(frame.taskId, it) }) return null
        return when (frame.kind) {
            RemoteNodeFrameKind.PLAN -> {
                val title = (payload["title"] as? String)?.trim().orEmpty().ifBlank { "宿主机项目计划" }
                val projectDir = (payload["project_dir"] as? String ?: payload["workspace"] as? String).orEmpty()
                val summary = (payload["summary"] as? String ?: payload["message"] as? String).orEmpty()
                val files = (payload["planned_files"] as? List<*>).orEmpty().mapNotNull { it as? String }
                val verify = payload["verification_command"] as? String
                val rawTodos = (payload["todos"] as? List<*> ?: payload["steps"] as? List<*>).orEmpty()
                val todos = rawTodos.mapIndexedNotNull { idx, entry ->
                    when (entry) {
                        is String -> entry.trim().takeIf { it.isNotEmpty() }?.let {
                            PlanTodoItem(id = "${idx + 1}", title = it)
                        }
                        is Map<*, *> -> {
                            val t = (entry["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                                ?: return@mapIndexedNotNull null
                            val id = (entry["id"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "${idx + 1}"
                            val st = PlanTodoStatus.parse(entry["status"] as? String)
                            PlanTodoItem(id = id, title = t, status = st, note = entry["note"] as? String)
                        }
                        else -> null
                    }
                }
                MappedRemoteNodeEvent.PlanReady(
                    WorkstationProjectPlan(
                        planId = "remote-${frame.taskId}-${frame.seq}",
                        title = title,
                        projectDir = projectDir,
                        summary = summary,
                        plannedFiles = files,
                        verificationCommand = verify,
                        todos = todos,
                        executionTarget = target.id,
                    ),
                )
            }
            RemoteNodeFrameKind.PROGRESS -> MappedRemoteNodeEvent.Progress(
                taskId = frame.taskId,
                status = RemoteNodeTaskStatus.fromWire(payload["status"] as? String),
                message = (payload["message"] as? String ?: payload["detail"] as? String).orEmpty(),
                todoId = payload["todo_id"] as? String,
                todoStatus = (payload["todo_status"] as? String)?.let(PlanTodoStatus::parse),
            )
            RemoteNodeFrameKind.ASK_USER -> MappedRemoteNodeEvent.AskUser(
                taskId = frame.taskId,
                question = (payload["question"] as? String ?: payload["message"] as? String).orEmpty(),
            )
            RemoteNodeFrameKind.APPROVAL_REQ -> MappedRemoteNodeEvent.ApprovalNeeded(
                WorkstationChatL2CardPayload(
                    runId = frame.taskId,
                    approvalId = (payload["approval_id"] as? String).orEmpty().ifBlank { "${frame.taskId}-${frame.seq}" },
                    toolName = (payload["tool"] as? String).orEmpty().ifBlank { "remote_command" },
                    summary = (payload["summary"] as? String ?: payload["message"] as? String).orEmpty()
                        .ifBlank { "宿主机节点请求高危操作确认" },
                    detail = (payload["detail"] as? String ?: payload["reason"] as? String).orEmpty(),
                    targetDisplay = (payload["command"] as? String ?: payload["target"] as? String).orEmpty(),
                ),
            )
            RemoteNodeFrameKind.ARTIFACT -> {
                var previewBudget = 32_000
                val files = (payload["files"] as? List<*>).orEmpty().mapNotNull { entry ->
                    when (entry) {
                        is String -> DeliveryFileEntry(RemoteArtifactPreviewPolicy.safeText(entry), isNewFile = false, addedLines = 0, removedLines = 0)
                        is Map<*, *> -> {
                            val path = entry["path"] as? String ?: return@mapNotNull null
                            val content = (entry["preview"] ?: entry["content"]) as? String
                            val model = RemoteArtifactPreviewPolicy.format(path, rawContent = content)
                            val snippet = model.previewText?.takeIf { it.length <= previewBudget }
                            previewBudget -= snippet?.length ?: 0
                            DeliveryFileEntry(
                                relativePath = model.displayPath,
                                previewText = snippet,
                                sizeBytes = (entry["size_bytes"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull(),
                                sha256 = (entry["sha256"] as? String)?.takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) },
                                previewRedacted = model.redacted || path != model.displayPath,
                                previewTruncated = model.truncated || entry["truncated"] == true,
                                previewBlocked = model.blockedReason != null || (model.previewText != null && snippet == null),
                                isNewFile = entry["is_new"] as? Boolean ?: false,
                                addedLines = (entry["added"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull()?.toInt() ?: 0,
                                removedLines = (entry["removed"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull()?.toInt() ?: 0,
                            )
                        }
                        else -> null
                    }
                }
                MappedRemoteNodeEvent.DeliveryArtifact(
                    WorkstationDeliveryCardPayload(
                        runId = frame.taskId,
                        projectDir = (payload["project_dir"] as? String)?.let(RemoteArtifactPreviewPolicy::safeText),
                        summary = (payload["summary"] as? String ?: payload["message"] as? String).orEmpty()
                            .ifBlank { "宿主机项目产物已生成" }.let(RemoteArtifactPreviewPolicy::safeText),
                        verificationNote = (payload["verification"] as? String)?.let(RemoteArtifactPreviewPolicy::safeText),
                        files = files,
                        status = ReviewDecisionStatus.CONFIRMED,
                        executionTarget = target.id,
                    ),
                )
            }
        }
    }
}

data class RemoteNodeConnectionConfig(
    val enabled: Boolean = false,
    val endpointUrl: String = DEFAULT_ENDPOINT_URL,
    val bearerToken: String? = null,
    val nodeId: String = DEFAULT_NODE_ID,
) {
    fun validatedTarget(): ProjectExecutionTarget.RemoteMarsNode? = runCatching {
        ProjectExecutionTarget.RemoteMarsNode(nodeId.trim(), endpointUrl.trim())
    }.getOrNull()?.takeIf { bearerToken?.isNotBlank() == true }

    companion object {
        const val DEFAULT_ENDPOINT_URL = "http://127.0.0.1:9420"
        const val DEFAULT_NODE_ID = "wsl-audited-node"
    }
}

/**
 * Reserved Phase-2B backend adapter bridging [ProjectExecutionBackend] to [RemoteMarsNodeTaskClient].
 * Plugs cleanly into a concrete HTTPS + SSE transport in Phase 2B without modifying UI or chat cards.
 */
class RemoteProjectExecutionBackend(
    override val target: ProjectExecutionTarget.RemoteMarsNode,
    private val client: RemoteMarsNodeTaskClient,
    private val onEvent: (MappedRemoteNodeEvent) -> Unit = {},
) : ProjectExecutionBackend, AutoCloseable {
    private val activeTaskIds = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val planTaskIds = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val approvalTaskIds = java.util.concurrent.ConcurrentHashMap<String, String>()

    override fun startProject(
        goal: String,
        chatSessionId: String?,
        requirePlanApproval: Boolean,
        activeProjectDir: String?,
        canStart: () -> Boolean,
        executionMode: WorkstationExecutionMode?,
    ): Boolean = false

    override fun startCommand(
        command: List<String>,
        workspace: String?,
        askUser: String?,
        canStart: () -> Boolean,
    ): Boolean = startTrackedCommand(command, workspace, askUser, canStart, onTrackedEvent = onEvent)

    internal fun startTrackedCommand(
        command: List<String>,
        workspace: String?,
        askUser: String?,
        canStart: () -> Boolean,
        bearerToken: String? = null,
        onAccepted: (String) -> Unit = {},
        onToolResult: ((AuditedNodeChatTool.Result) -> Unit)? = null,
        modelKey: String? = null,
        onTrackedEvent: (MappedRemoteNodeEvent) -> Unit,
    ): Boolean {
        if (command.isEmpty() || command.any { it.isBlank() } || !canStart()) return false
        val taskId = runCatching { client.submitTask(command, workspace, askUser) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return false
        activeTaskIds[taskId] = taskId
        runCatching { onAccepted(taskId) }
        val secrets = listOfNotNull(bearerToken, modelKey)
        val started = runCatching {
            if (!canStart()) return@runCatching false
            client.streamEvents(taskId, 0L) { frame ->
                if (frame.taskId != taskId) return@streamEvents
                try {
                    val event = RemoteMarsNodeFrameMapper.mapWithSecrets(frame, target, secrets) ?: return@streamEvents
                    when (event) {
                        is MappedRemoteNodeEvent.PlanReady -> planTaskIds[event.plan.planId] = frame.taskId
                        is MappedRemoteNodeEvent.ApprovalNeeded -> approvalTaskIds[event.card.approvalId] = frame.taskId
                        else -> Unit
                    }
                    onTrackedEvent(event)
                } finally {
                    if (onToolResult != null) AuditedNodeChatTool.terminalResult(frame, secrets)?.let(onToolResult)
                }
            }
            true
        }.getOrDefault(false)
        if (!started) {
            activeTaskIds.remove(taskId)
            runCatching { client.cancel(taskId) }
        }
        return started
    }

    internal fun answerTask(taskId: String, answer: String): Boolean =
        taskId in activeTaskIds.keys && runCatching { client.answer(taskId, answer) }.getOrDefault(false)

    private fun taskIdForPlan(runId: String): String = planTaskIds[runId] ?: activeTaskIds[runId] ?: runId

    override fun approvePlan(runId: String): Boolean = client.approve(taskIdForPlan(runId), true)

    override fun revisePlan(runId: String, feedback: String): Boolean = client.answer(taskIdForPlan(runId), feedback)

    override fun cancelPlan(runId: String): Boolean = client.cancel(taskIdForPlan(runId))

    override fun approveL2(approvalId: String) {
        client.approve(approvalTaskIds[approvalId] ?: approvalId, true)
    }

    override fun rejectL2(approvalId: String, reason: String) {
        client.approve(approvalTaskIds[approvalId] ?: approvalId, false)
    }

    override fun confirmDelivery(runId: String) = Unit

    override fun rollbackDelivery(runId: String) = Unit

    override fun close() {
        (client as? AutoCloseable)?.close()
        activeTaskIds.clear()
        planTaskIds.clear()
        approvalTaskIds.clear()
    }
}
