package org.mobileagent.v2.app.remote

import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.terminal.AuditedNodeChatTurn
import org.mobileagent.v2.app.terminal.MappedRemoteNodeEvent
import org.mobileagent.v2.app.terminal.PlanCardPhase
import org.mobileagent.v2.app.terminal.PlannedRemoteCommand
import org.mobileagent.v2.app.terminal.RemoteAuditedCommandPlanner
import org.mobileagent.v2.app.terminal.ProjectExecutionBackend
import org.mobileagent.v2.app.terminal.RemoteAuditedCommandDrafts
import org.mobileagent.v2.app.terminal.RemoteCommandConfirmationCard
import org.mobileagent.v2.app.terminal.RemoteCommandConfirmationState
import org.mobileagent.v2.app.terminal.RemoteNodeConnectionConfig
import org.mobileagent.v2.app.terminal.RemoteProjectExecutionBackend
import org.mobileagent.v2.app.terminal.WorkstationPlanCardPayload
import org.mobileagent.v2.app.terminal.containsRemoteSecret
import org.mobileagent.v2.app.variant.VariantTurnOutcome
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class RemoteAuditedTransition {
    AUTO_SUBMIT,
    ACCEPTED,
    FAILED,
    STOPPED,
    CANCELLED,
    EXPIRED,
}

internal object RemoteAuditedChatPolicy {
    fun initialCardState(automatic: Boolean): RemoteCommandConfirmationState =
        if (automatic) RemoteCommandConfirmationState.AUTO_SUBMITTING else RemoteCommandConfirmationState.PENDING

    fun nextState(
        current: RemoteCommandConfirmationState,
        transition: RemoteAuditedTransition,
    ): RemoteCommandConfirmationState = when (transition) {
        RemoteAuditedTransition.AUTO_SUBMIT -> if (current == RemoteCommandConfirmationState.PENDING) {
            RemoteCommandConfirmationState.AUTO_SUBMITTING
        } else current
        RemoteAuditedTransition.ACCEPTED -> when (current) {
            RemoteCommandConfirmationState.AUTO_SUBMITTING -> RemoteCommandConfirmationState.AUTO_EXECUTED
            RemoteCommandConfirmationState.SUBMITTING -> RemoteCommandConfirmationState.CONFIRMED
            else -> current
        }
        RemoteAuditedTransition.FAILED -> if (current.isLive) RemoteCommandConfirmationState.FAILED else current
        RemoteAuditedTransition.STOPPED -> if (current.isLive) RemoteCommandConfirmationState.STOPPED else current
        RemoteAuditedTransition.CANCELLED -> if (current.isLive) RemoteCommandConfirmationState.CANCELLED else current
        RemoteAuditedTransition.EXPIRED -> if (current.isLive) RemoteCommandConfirmationState.EXPIRED else current
    }

    fun activeCardState(
        messageId: String?,
        cardId: String?,
        automatic: Boolean,
        current: Boolean,
        auditState: RemoteCommandConfirmationState?,
    ): RemoteCommandConfirmationState? =
        auditState?.takeIf { automatic && cardId == messageId && current }

    fun mayResumeSummary(state: RemoteCommandConfirmationState?): Boolean =
        state != RemoteCommandConfirmationState.CANCELLED &&
            state != RemoteCommandConfirmationState.EXPIRED &&
            state != RemoteCommandConfirmationState.STOPPED

    fun failureStatus(accepted: Boolean): String = if (accepted) "tracking_failed" else "submission_failed"

    fun canDispatch(
        elderCare: Boolean,
        activeSessionMatches: Boolean,
        generationMatches: Boolean,
        connectionMatches: Boolean,
    ): Boolean = !elderCare && activeSessionMatches && generationMatches && connectionMatches
}

internal class ConfirmedRemoteSubmissionGate(private val finish: (Boolean) -> Unit) {
    private val completed = AtomicBoolean(false)
    var accepted: Boolean = false
        private set
    var started: Boolean = false
        private set

    fun markAccepted() {
        accepted = true
        started = true
        finishOnce(true)
    }

    fun finishFinally() {
        finishOnce(started)
    }

    private fun finishOnce(flag: Boolean) {
        if (completed.compareAndSet(false, true)) finish(flag)
    }
}

internal class AuditedChat(
    private val owner: RemoteAuditedChatRuntime,
    val sessionId: String,
    val connection: RemoteNodeConnectionConfig,
    val generation: Any,
    val automatic: Boolean,
    val originalCurrent: () -> Boolean,
    val modelKey: String?,
    val variantId: String? = null,
) {
    @Volatile var cardId: String? = null
    // The confirmation/SSE side claims the continuation exactly once.
    val pending = AtomicReference<AuditedNodeChatTurn.Pending?>()
    @Volatile var auditCard: RemoteCommandConfirmationCard? = null
    @Volatile var publishing = false

    fun isCurrent(): Boolean = originalCurrent() && owner.isActiveChat(this) &&
        owner.canDispatchRemote(sessionId, connection, generation) &&
        (!automatic || owner.fullAccessEnabled())

    val turn = AuditedNodeChatTurn(listOfNotNull(connection.bearerToken, modelKey), ::isCurrent) {
        owner.publishAuditedChat(this, it)
    }
}

internal class RemoteAuditedChatRuntime(
    private val postChatIo: (() -> Unit) -> Unit,
    private val postModelIo: (() -> Unit) -> Unit,
    private val postMain: (() -> Unit) -> Unit,
    private val postMainDelayed: (Long, () -> Unit) -> Unit,
    private val nowMs: () -> Long,
    private val isElderCare: () -> Boolean,
    private val activeSessionId: () -> String?,
    private val emergencyGeneration: () -> Any?,
    private val config: () -> EncryptedConfigStore.CloudSettings,
    private val appendChat: (
        String,
        String,
        ChatMessageKind?,
        TokenUsageSnapshot?,
        String?,
        String?,
        ChatRole?,
    ) -> Unit,
    private val saveConfirmationCard: (String, String, RemoteCommandConfirmationCard) -> Boolean,
    private val updateConfirmationCard: (String, String, RemoteCommandConfirmationCard) -> Boolean,
    private val notifyTimelineChanged: (String) -> Unit,
    private val recordVariantOutcome: (String, VariantTurnOutcome) -> Unit,
    private val refreshVariantSession: () -> Unit,
    private val backendFor: (RemoteNodeConnectionConfig) -> ProjectExecutionBackend,
) {
    private val auditLock = Any()
    private val auditedChats = ConcurrentHashMap<String, AuditedChat>()
    private val remoteCommandPlanner = RemoteAuditedCommandPlanner()

    val remoteCommandDrafts = RemoteAuditedCommandDrafts(nowMs) { sessionId, messageId, card ->
        if (card.state == RemoteCommandConfirmationState.CANCELLED ||
            card.state == RemoteCommandConfirmationState.EXPIRED
        ) {
            auditedChats[sessionId]?.takeIf { it.cardId == messageId }?.let { auditedChats.remove(sessionId, it) }
        }
        postChatIo {
            if (updateConfirmationCard(sessionId, messageId, card)) {
                notifyTimelineChanged(sessionId)
            }
        }
    }

    fun isActiveChat(scope: AuditedChat): Boolean = auditedChats[scope.sessionId] === scope

    fun fullAccessEnabled(): Boolean = config().remoteNodeFullAccessEnabled

    fun removeAuditedChat(sessionId: String, scope: AuditedChat): Boolean =
        auditedChats.remove(sessionId, scope)

    fun newAuditedChat(
        sessionId: String,
        connection: RemoteNodeConnectionConfig,
        variantId: String? = null,
        current: () -> Boolean,
    ): AuditedChat? =
        synchronized(auditLock) {
            val generation = emergencyGeneration() ?: return null
            if (!current() || !canDispatchRemote(sessionId, connection, generation)) return null
            // Starting a model turn does not invalidate a manual preview until there is a new approved proposal to show.
            val settings = config()
            AuditedChat(
                owner = this,
                sessionId = sessionId,
                connection = connection,
                generation = generation,
                automatic = settings.remoteNodeFullAccessEnabled,
                originalCurrent = current,
                modelKey = settings.apiKey,
                variantId = variantId,
            ).also { auditedChats[sessionId] = it }
        }

    fun supersedeAuditedChat(sessionId: String) = synchronized(auditLock) {
        val scope = auditedChats.remove(sessionId) ?: return@synchronized
        val cardId = scope.cardId ?: return@synchronized
        if (scope.automatic) updateAutomaticAudit(scope, RemoteCommandConfirmationState.STOPPED)
        else if (!remoteCommandDrafts.cancel(sessionId, cardId)) remoteCommandDrafts.expire(sessionId)
    }

    fun stopAuditedChat(message: ChatMessage): Boolean = synchronized(auditLock) {
        val scope = auditedChats[message.sessionId] ?: return false
        if (!scope.automatic || scope.cardId != message.messageId || activeSessionId() != message.sessionId) return false
        supersedeAuditedChat(message.sessionId)
        true
    }

    fun canStopAuditedChat(message: ChatMessage): Boolean =
        auditedChats[message.sessionId]?.let {
            it.automatic && it.cardId == message.messageId && it.isCurrent()
        } == true

    fun nodeSettingsChanged() {
        synchronized(auditLock) {
            auditedChats.values.filterNot { it.isCurrent() }.forEach { supersedeAuditedChat(it.sessionId) }
        }
        runCatching { refreshVariantSession() }
    }

    fun fullAccessActive(settings: EncryptedConfigStore.CloudSettings): Boolean =
        settings.auditedNodeEnabled && settings.remoteNodeFullAccessEnabled

    internal fun publishAuditedChat(scope: AuditedChat, pending: AuditedNodeChatTurn.Pending): Boolean {
        val sessionId = scope.sessionId
        // All card writes go through chat I/O. There is no authorization until the preview is saved.
        scope.publishing = true
        postChatIo {
            synchronized(auditLock) {
                if (!scope.isCurrent()) {
                    if (auditedChats.remove(sessionId, scope)) {
                        appendChat(sessionId, "远端受审工作站已不可用，命令未提交。", null, null, null, null, null)
                    }
                    return@postChatIo
                }
                if (scope.automatic) {
                    val messageId = UUID.randomUUID().toString()
                    val card = RemoteCommandConfirmationCard(
                        pending.plan,
                        messageId.take(8),
                        RemoteCommandConfirmationState.AUTO_SUBMITTING,
                        automatic = true,
                    )
                    if (scope.turn.secrets.any { containsRemoteSecret(card.encode(), it) } ||
                        !saveRemotePreview(sessionId, messageId, card)
                    ) {
                        auditedChats.remove(sessionId, scope)
                        appendChat(sessionId, "无法保存自动执行审计卡，命令未提交。", null, null, null, null, null)
                        return@postChatIo
                    }
                    scope.cardId = messageId
                    scope.auditCard = card
                    scope.pending.set(pending)
                    notifyTimelineChanged(sessionId)
                    try {
                        postModelIo { startAutomaticAudit(scope, messageId, pending.plan) }
                    } catch (_: RejectedExecutionException) {
                        completeAuditedChat(scope, messageId, AuditedNodeChatTool.Result("submission_failed"), true)
                    }
                } else {
                    val draft = remoteCommandDrafts.begin(sessionId, scope.connection, scope.generation)
                    val saved = remoteCommandDrafts.publish(sessionId, draft, pending.plan) { card ->
                        scope.turn.secrets.none { containsRemoteSecret(card.encode(), it) } &&
                            saveRemotePreview(sessionId, draft.messageId, card)
                    }
                    if (saved) {
                        scope.cardId = draft.messageId
                        scope.pending.set(pending)
                        scheduleRemotePreviewExpiry(sessionId, draft)
                    } else {
                        auditedChats.remove(sessionId, scope)
                        appendChat(sessionId, "无法保存远端命令预览，命令未提交。", null, null, null, null, null)
                    }
                }
            }
        }
        return true
    }

    fun saveRemotePreview(
        sessionId: String,
        messageId: String,
        card: RemoteCommandConfirmationCard,
    ): Boolean = saveConfirmationCard(sessionId, messageId, card)

    fun scheduleRemotePreviewExpiry(sessionId: String, draft: RemoteAuditedCommandDrafts.Draft) {
        postMainDelayed(RemoteAuditedCommandDrafts.CONFIRMATION_TTL_MS) {
            remoteCommandDrafts.expireIfDue(sessionId, draft.messageId)
        }
        notifyTimelineChanged(sessionId)
    }

    private fun updateAutomaticAudit(scope: AuditedChat, state: RemoteCommandConfirmationState) {
        val id = scope.cardId ?: return
        val card = scope.auditCard?.copy(state = state) ?: return
        scope.auditCard = card
        postChatIo {
            if (updateConfirmationCard(scope.sessionId, id, card)) {
                notifyTimelineChanged(scope.sessionId)
            }
        }
    }

    private fun startAutomaticAudit(scope: AuditedChat, messageId: String, plan: PlannedRemoteCommand) {
        var accepted = false
        val started = runCatching {
            startRemoteCommand(
                plan.command, plan.workspace, plan.askUser, scope.sessionId, scope.connection, scope.generation,
                additionalGuard = scope::isCurrent,
                modelKey = scope.modelKey,
                onToolResult = { completeAuditedChat(scope, messageId, it) },
                onAccepted = {
                    accepted = true
                    synchronized(auditLock) {
                        if (scope.isCurrent() && scope.cardId == messageId) {
                            updateAutomaticAudit(scope, RemoteCommandConfirmationState.AUTO_EXECUTED)
                        }
                    }
                    scheduleAuditedResultTimeout(scope, messageId)
                },
            )
        }.getOrDefault(false)
        if (!started) {
            completeAuditedChat(
                scope,
                messageId,
                AuditedNodeChatTool.Result(RemoteAuditedChatPolicy.failureStatus(accepted)),
                true,
            )
        }
    }

    private fun scheduleAuditedResultTimeout(scope: AuditedChat, messageId: String) {
        postMainDelayed(AuditedNodeChatTool.RESULT_WAIT_MS) {
            completeAuditedChat(scope, messageId, AuditedNodeChatTool.Result("terminal_timeout"), true)
        }
    }

    private fun completeAuditedChat(
        scope: AuditedChat,
        messageId: String,
        result: AuditedNodeChatTool.Result,
        forceFinal: Boolean = false,
    ) {
        if (!RemoteAuditedChatPolicy.mayResumeSummary(scope.auditCard?.state)) return
        val pending = synchronized(auditLock) {
            if (scope.cardId != messageId || !scope.isCurrent()) return
            val pending = scope.pending.getAndSet(null) ?: return
            if (scope.automatic && result.failed) {
                updateAutomaticAudit(scope, RemoteCommandConfirmationState.FAILED)
            }
            pending
        }
        if (forceFinal) {
            val explanation = when (result.status) {
                "submission_failed" -> "远端节点未接受命令，请检查节点连接和配置。"
                "tracking_failed" -> "命令已提交，但未能订阅远端执行状态，请检查时间线记录。"
                else -> "等待远端任务终态超时，请检查时间线记录。"
            }
            appendChat(scope.sessionId, explanation, null, null, null, null, null)
        }
        try {
            postModelIo {
                try {
                    if (!scope.isCurrent()) return@postModelIo
                    val outcome = pending.resume(result, forceFinal)
                    if (outcome is AuditedNodeChatTurn.Outcome.Text && scope.isCurrent()) {
                        appendChat(
                            scope.sessionId,
                            outcome.text,
                            null,
                            TokenUsageSnapshot.fromExact(outcome.usage),
                            null,
                            null,
                            null,
                        )
                        scope.variantId?.let { vid ->
                            recordVariantOutcome(
                                vid,
                                if (result.failed) VariantTurnOutcome.TIMEOUT_OR_ERROR
                                else VariantTurnOutcome.CLEAN_COMPLETION,
                            )
                        }
                    }
                    if (outcome is AuditedNodeChatTurn.Outcome.Paused) return@postModelIo
                } catch (_: InterruptedException) {
                    // Superseded, cancelled, or stopped while the text model was responding.
                } catch (_: Exception) {
                    if (scope.isCurrent()) {
                        appendChat(scope.sessionId, "远端结果已记录，文本模型总结暂不可用。", null, null, null, null, null)
                    }
                    scope.variantId?.let { vid ->
                        recordVariantOutcome(vid, VariantTurnOutcome.TIMEOUT_OR_ERROR)
                    }
                }
                if (auditedChats.remove(scope.sessionId, scope)) notifyTimelineChanged(scope.sessionId)
            }
        } catch (_: RejectedExecutionException) {
            if (auditedChats.remove(scope.sessionId, scope)) {
                appendChat(scope.sessionId, "远端结果已记录，暂时无法调度文本总结。", null, null, null, null, null)
            }
        }
    }

    private val remoteQuestions = ConcurrentHashMap<String, RemoteChatQuestion>()

    private class RemoteChatQuestion(
        val sessionId: String,
        val connection: RemoteNodeConnectionConfig,
        val generation: Any,
        val backend: RemoteProjectExecutionBackend,
    )

    fun clearRemoteQuestions() {
        remoteQuestions.clear()
    }

    fun remoteConnection(cloud: EncryptedConfigStore.CloudSettings): RemoteNodeConnectionConfig? {
        if (!cloud.auditedNodeEnabled) return null
        val connection = RemoteNodeConnectionConfig(
            enabled = true,
            endpointUrl = cloud.auditedNodeEndpointUrl.trim(),
            bearerToken = cloud.auditedNodeBearerToken?.trim(),
            nodeId = cloud.auditedNodeId.trim(),
        )
        return connection.takeIf(AuditedNodeChatTool::available)
    }

    fun planRemoteRequest(
        request: String,
        bearerToken: String?,
        complete: (String, String) -> String,
    ): RemoteAuditedCommandPlanner.Result = remoteCommandPlanner.plan(request, bearerToken, complete)

    fun remoteAuditedNodeRouteEnabled(settings: EncryptedConfigStore.CloudSettings): Boolean =
        remoteConnection(settings) != null

    fun canDispatchRemote(
        sessionId: String,
        connection: RemoteNodeConnectionConfig,
        generation: Any,
    ): Boolean = RemoteAuditedChatPolicy.canDispatch(
        elderCare = isElderCare(),
        activeSessionMatches = activeSessionId() == sessionId,
        generationMatches = emergencyGeneration() === generation,
        connectionMatches = remoteConnection(config()) == connection,
    )

    fun confirmRemoteCommand(sessionId: String, code: String, messageId: String? = null): Boolean {
        val connection = remoteConnection(config()) ?: return false
        val generation = emergencyGeneration() ?: return false
        val submission = synchronized(auditLock) {
            if (!canDispatchRemote(sessionId, connection, generation)) return false
            val confirmed = remoteCommandDrafts.confirm(sessionId, code, connection, generation, messageId)
                ?: return false
            confirmed to auditedChats[sessionId]?.takeIf { it.cardId == confirmed.draft.messageId && !it.automatic }
        }
        val (confirmed, scope) = submission
        val gate = ConfirmedRemoteSubmissionGate { started ->
            remoteCommandDrafts.finish(confirmed, started)
        }
        try {
            postModelIo {
                val plan = confirmed.plan
                try {
                    val startedNow = runCatching {
                        startRemoteCommand(
                            plan.command, plan.workspace, plan.askUser, sessionId, connection, generation,
                            additionalGuard = { scope?.isCurrent() != false },
                            modelKey = scope?.modelKey,
                            onToolResult = scope?.let {
                                { result -> completeAuditedChat(it, confirmed.draft.messageId, result) }
                            },
                            onAccepted = {
                                gate.markAccepted()
                                scope?.let { scheduleAuditedResultTimeout(it, confirmed.draft.messageId) }
                            },
                        )
                    }.getOrDefault(false)
                    if (gate.accepted && !startedNow && scope != null) {
                        completeAuditedChat(
                            scope,
                            confirmed.draft.messageId,
                            AuditedNodeChatTool.Result("tracking_failed"),
                            true,
                        )
                    }
                } finally {
                    gate.finishFinally()
                }
            }
        } catch (_: RejectedExecutionException) {
            gate.finishFinally()
        }
        return true
    }

    fun cancelRemoteCommand(sessionId: String, messageId: String? = null): Boolean {
        synchronized(auditLock) {
            if (activeSessionId() != sessionId || !remoteCommandDrafts.cancel(sessionId, messageId)) return false
        }
        if (messageId == null) {
            appendChat(sessionId, "已取消本次远端受审命令规划。", null, null, null, null, null)
        }
        return true
    }

    fun remoteConfirmationState(
        message: ChatMessage,
        state: RemoteCommandConfirmationState,
    ): RemoteCommandConfirmationState {
        if (state == RemoteCommandConfirmationState.AUTO_SUBMITTING) {
            val activeState = synchronized(auditLock) {
                auditedChats[message.sessionId]?.let { scope ->
                    RemoteAuditedChatPolicy.activeCardState(
                        messageId = message.messageId,
                        cardId = scope.cardId,
                        automatic = scope.automatic,
                        current = scope.isCurrent(),
                        auditState = scope.auditCard?.state,
                    )
                }
            }
            if (activeState != null) return activeState
        }
        return remoteCommandDrafts.displayedState(message.sessionId, message.messageId, state)
    }

    fun answerRemoteCommandFromChat(taskId: String, answer: String): String? {
        val question = remoteQuestions[taskId] ?: return "当前对话没有对应的待回答远端任务。"
        if (!canDispatchRemote(question.sessionId, question.connection, question.generation)) {
            return "当前对话没有对应的待回答远端任务。"
        }
        if (answer.length > 500 || containsRemoteSecret(answer, question.connection.bearerToken)) {
            return "回答过长或包含受保护的凭据，未提交。"
        }
        if (!remoteQuestions.remove(taskId, question)) return "该远端任务的回答已在提交。"
        postModelIo {
            if (!canDispatchRemote(question.sessionId, question.connection, question.generation)) return@postModelIo
            val answered = question.backend.answerTask(taskId, answer)
            if (!answered && canDispatchRemote(question.sessionId, question.connection, question.generation)) {
                remoteQuestions.putIfAbsent(taskId, question)
            }
            appendChat(
                question.sessionId,
                if (answered) "已向远端受审任务提交回答。" else "远端回答未能提交，请检查任务状态后重试。",
                null, null, null, null, null,
            )
        }
        return null
    }

    /** Starts a remote audited command with an explicit argv array. */
    fun startRemoteCommand(command: List<String>, workspace: String? = null, askUser: String? = null): Boolean {
        val sessionId = activeSessionId() ?: return false
        val connection = remoteConnection(config()) ?: return false
        val generation = emergencyGeneration() ?: return false
        val result = remoteCommandPlanner.parseAndValidate(
            StrictJsonCodec.encode(
                mapOf("command" to command, "workspace" to workspace, "ask_user" to askUser, "summary" to "confirmed remote command"),
            ),
            connection.bearerToken,
        )
        val plan = (result as? RemoteAuditedCommandPlanner.Result.Ready)?.plan ?: return false
        return startRemoteCommand(plan.command, plan.workspace, plan.askUser, sessionId, connection, generation)
    }

    fun startRemoteCommand(
        command: List<String>,
        workspace: String?,
        askUser: String?,
        sessionId: String,
        connection: RemoteNodeConnectionConfig,
        generation: Any,
        additionalGuard: () -> Boolean = { true },
        onToolResult: ((AuditedNodeChatTool.Result) -> Unit)? = null,
        modelKey: String? = null,
        onAccepted: () -> Unit = {},
    ): Boolean {
        val backend = synchronized(auditLock) {
            if (!canDispatchRemote(sessionId, connection, generation)) return false
            backendFor(connection) as? RemoteProjectExecutionBackend ?: return false
        }
        return backend.startTrackedCommand(
            command, workspace, askUser,
            canStart = { additionalGuard() && canDispatchRemote(sessionId, connection, generation) },
            bearerToken = connection.bearerToken,
            onAccepted = { onAccepted() },
            onToolResult = onToolResult,
            modelKey = modelKey,
        ) { event ->
            when (event) {
                is MappedRemoteNodeEvent.PlanReady -> appendChat(
                    sessionId,
                    "远端节点已接收执行计划。",
                    ChatMessageKind.WORKSTATION_PLAN_CARD,
                    null,
                    WorkstationPlanCardPayload(
                        runId = event.plan.planId,
                        phase = PlanCardPhase.RUNNING,
                        statusLine = "远端计划已提交",
                        plan = event.plan,
                    ).encode(),
                    "ws_plan_${event.plan.planId}",
                    null,
                )
                is MappedRemoteNodeEvent.Progress -> {
                    if (event.status?.isTerminal == true) remoteQuestions.remove(event.taskId)
                    appendChat(
                        sessionId,
                        listOfNotNull(
                            event.status?.wire,
                            event.message.takeIf { it.isNotBlank() },
                        ).joinToString(" · ").ifBlank { "远端任务 ${event.taskId} 正在执行" },
                        null,
                        null,
                        null,
                        null,
                        if (onToolResult == null) ChatRole.ASSISTANT else ChatRole.SYSTEM,
                    )
                }
                is MappedRemoteNodeEvent.AskUser -> {
                    remoteQuestions[event.taskId] = RemoteChatQuestion(sessionId, connection, generation, backend)
                    val question = event.question.ifBlank { "远端节点需要补充信息" }
                    appendChat(
                        sessionId,
                        "$question\n请发送 /remote-answer ${event.taskId} <回答>，请勿输入凭据。",
                        null,
                        null,
                        null,
                        null,
                        if (onToolResult == null) ChatRole.ASSISTANT else ChatRole.SYSTEM,
                    )
                }
                is MappedRemoteNodeEvent.ApprovalNeeded -> appendChat(
                    sessionId,
                    event.card.summary,
                    ChatMessageKind.L2_APPROVAL_CARD,
                    null,
                    event.card.encode(),
                    "l2_${event.card.approvalId}",
                    null,
                )
                is MappedRemoteNodeEvent.DeliveryArtifact -> {
                    remoteQuestions.remove(event.card.runId)
                    appendChat(
                        sessionId,
                        event.card.summary,
                        ChatMessageKind.WORKSTATION_DELIVERY_CARD,
                        null,
                        event.card.encode(),
                        "ws_delivery_${event.card.runId}",
                        null,
                    )
                }
            }
        }
    }
}