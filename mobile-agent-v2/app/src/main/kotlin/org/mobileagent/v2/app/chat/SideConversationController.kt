package org.mobileagent.v2.app.chat

import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.model.TaskTokenLedger
import org.mobileagent.v2.app.model.TokenUsageSnapshot

/** 旁路回复执行器的可插拔抽象：JVM 单测可替换；Android 端接只读 HttpsCloudSlowBrain + 过滤后的 ChatToolRegistry。 */
fun interface SideConversationReplyExecutor {
    fun reply(request: SideConversationRequest): SideConversationReply
}

data class SideConversationRequest(
    val sideSessionId: String,
    val parentSessionId: String,
    val question: String,
    val systemPrompt: String,
    val contextText: String,
    val allowedTools: List<String> = emptyList(),
    /** 旁路回合与长期记忆硬隔离：绝不写入 AgentLessonStore / SoulDocumentStore / 长期 RAG 记忆。 */
    val sideSessionIsolated: Boolean = true,
)

data class SideConversationReply(
    val text: String,
    val usage: TokenUsageSnapshot? = null,
)

/** 主线快照提供者：主线最近消息、活动板、主线任务标题/状态与只读能力清单。 */
internal fun interface SideConversationSnapshotProvider {
    fun snapshot(): SideConversationSnapshot
}

internal data class SideConversationSnapshot(
    val mainTaskLabel: String = "",
    val mainTaskTitle: String = "",
    val mainTaskStatus: String = "",
    val recentMainMessages: List<ChatMessage> = emptyList(),
    val activity: CrossModuleActivityBoard.PromptData? = null,
    val allowedToolNames: List<String> = SideConversationToolPolicy.ALLOWED_READ_ONLY_TOOLS.toList(),
)

data class SideConversationUiState(
    val sessionId: String? = null,
    val parentSessionId: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val mainTaskLabel: String = "",
    val answering: Boolean = false,
    val pendingActionPrompt: String? = null,
    val totalTokens: Long = 0L,
    val errorMessage: String? = null,
    val broughtBack: Boolean = false,
)

/**
 * 「顺便问」单次临时旁路会话控制器。
 * - 打开时自动清理过期 SIDE 会话；
 * - 严格共享 [EmergencyStopBus]：急停时立即拒绝并给出白话提示；
 * - 写操作/控机意图绝不调用执行器，只让用户二选一；
 * - 旁路回合只写临时 SIDE 会话，绝不触碰 AgentLessonStore / SoulDocumentStore / 长期 RAG 记忆。
 */
internal class SideConversationController(
    private val chatHistoryStore: ChatHistoryStore,
    private val snapshotProvider: SideConversationSnapshotProvider,
    private val replyExecutor: SideConversationReplyExecutor,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val onQueueAfterMain: (parentSessionId: String, prompt: String) -> Unit = { _, _ -> },
    private val onPauseMainAndRun: (parentSessionId: String, prompt: String) -> Unit = { _, _ -> },
    private val onBroughtBackToMain: (summary: String) -> Unit = {},
    private val onDismissRequested: () -> Unit = {},
    private val onStateChanged: (SideConversationUiState) -> Unit = {},
    private val runInBackground: (() -> Unit) -> Unit = { it() },
    private val postToMain: (() -> Unit) -> Unit = { it() },
    private val sideTtlMs: Long = ChatHistoryStore.DEFAULT_SIDE_TTL_MS,
) {
    private val lock = Any()
    private val usageLedger = TaskTokenLedger()
    @Volatile
    private var state = SideConversationUiState()
    private var sideSession: ChatSession? = null

    val uiState: SideConversationUiState get() = state

    /** 打开旁路面板：先清过期旁路记录，再建一条全新 24h 临时 SIDE 会话。 */
    fun open(parentSessionId: String, mainTaskLabel: String = ""): SideConversationUiState {
        chatHistoryStore.pruneExpiredSideSessions()
        val session = chatHistoryStore.createSideSession(parentSessionId, ttlMs = sideTtlMs)
        synchronized(lock) {
            sideSession = session
            state = SideConversationUiState(
                sessionId = session.sessionId,
                parentSessionId = parentSessionId,
                mainTaskLabel = mainTaskLabel.trim(),
            )
        }
        publishState()
        return state
    }

    fun submitQuestion(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) {
            updateState { it.copy(errorMessage = EMPTY_INPUT_NOTICE) }
            return
        }
        if (emergencyStopBus.isKilled()) {
            updateState { it.copy(answering = false, errorMessage = EMERGENCY_STOPPED_NOTICE) }
            return
        }
        val session = sideSession
        if (session == null) {
            updateState { it.copy(errorMessage = NOT_OPENED_NOTICE) }
            return
        }
        if (SideConversationPolicy.detectWriteOrControlIntent(text)) {
            // 写操作/控机意图：绝不调用任何工具或执行器，等待用户二选一。
            updateState {
                it.copy(pendingActionPrompt = text, answering = false, errorMessage = null)
            }
            return
        }
        val question = chatHistoryStore.appendMessage(
            session.sessionId, ChatRole.USER, ChatMessageKind.TEXT, text,
        )
        if (question == null) {
            updateState { it.copy(errorMessage = APPEND_FAILED_NOTICE) }
            return
        }
        updateState {
            it.copy(
                messages = it.messages + question,
                answering = true,
                pendingActionPrompt = null,
                errorMessage = null,
            )
        }
        val snapshot = snapshotProvider.snapshot()
        if (snapshot.mainTaskLabel.isNotBlank() && state.mainTaskLabel.isBlank()) {
            updateState { it.copy(mainTaskLabel = snapshot.mainTaskLabel.trim()) }
        }
        val context = SideConversationContextBuilder.build(
            recentMessages = snapshot.recentMainMessages,
            activity = snapshot.activity,
            mainTaskTitle = snapshot.mainTaskTitle,
            mainTaskStatus = snapshot.mainTaskStatus,
            allowedToolNames = snapshot.allowedToolNames,
        )
        val request = SideConversationRequest(
            sideSessionId = session.sessionId,
            parentSessionId = session.parentSessionId.orEmpty(),
            question = text,
            systemPrompt = context.systemPrompt,
            contextText = context.contextText,
            allowedTools = snapshot.allowedToolNames.filter { SideConversationToolPolicy.isToolAllowed(it) },
            sideSessionIsolated = true,
        )
        runInBackground {
            if (emergencyStopBus.isKilled()) {
                postToMain { updateState { it.copy(answering = false, errorMessage = EMERGENCY_STOPPED_NOTICE) } }
                return@runInBackground
            }
            val reply = runCatching { replyExecutor.reply(request) }.getOrElse {
                postToMain { updateState { it.copy(answering = false, errorMessage = REPLY_FAILED_NOTICE) } }
                return@runInBackground
            }
            postToMain {
                if (emergencyStopBus.isKilled()) {
                    updateState { it.copy(answering = false, errorMessage = EMERGENCY_STOPPED_NOTICE) }
                    return@postToMain
                }
                val cleaned = ChatHistoryStore.clean(reply.text).trim()
                if (cleaned.isEmpty()) {
                    updateState { it.copy(answering = false, errorMessage = REPLY_FAILED_NOTICE) }
                    return@postToMain
                }
                val answer = chatHistoryStore.appendMessage(
                    session.sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT, cleaned, usage = reply.usage,
                )
                val total = reply.usage?.let { usageLedger.add(it) }?.totalTokens
                    ?: usageLedger.snapshot()?.totalTokens
                    ?: 0L
                updateState { current ->
                    current.copy(
                        messages = if (answer != null) current.messages + answer else current.messages,
                        answering = false,
                        errorMessage = null,
                        totalTokens = total,
                    )
                }
            }
        }
    }

    fun chooseAction(decision: SideActionDecision) {
        val pending = state.pendingActionPrompt ?: return
        val parentId = state.parentSessionId ?: sideSession?.parentSessionId ?: return
        when (decision) {
            SideActionDecision.QUEUE_AFTER_MAIN -> {
                onQueueAfterMain(parentId, pending)
                val notice = sideSession?.let { session ->
                    chatHistoryStore.appendMessage(
                        session.sessionId, ChatRole.ASSISTANT, ChatMessageKind.STEERING_NOTE, QUEUE_CONFIRMATION,
                    )
                }
                updateState { current ->
                    current.copy(
                        pendingActionPrompt = null,
                        messages = if (notice != null) current.messages + notice else current.messages,
                    )
                }
            }
            SideActionDecision.PAUSE_MAIN_AND_RUN -> {
                onPauseMainAndRun(parentId, pending)
                updateState { it.copy(pendingActionPrompt = null) }
                onDismissRequested()
            }
        }
    }

    /** 生成摘要并注入主线会话；无可带回内容或已带回时返回 null。 */
    fun bringBackToMain(): String? {
        val current = state
        if (current.broughtBack) return null
        val parentId = current.parentSessionId ?: return null
        val summary = SideConversationPolicy.buildBringBackSummary(buildTurns(current.messages))
        if (summary.isBlank()) return null
        chatHistoryStore.appendSideSummaryToParent(parentId, summary) ?: return null
        updateState { it.copy(broughtBack = true) }
        onBroughtBackToMain(summary)
        return summary
    }

    private fun buildTurns(messages: List<ChatMessage>): List<Pair<String, String>> {
        val turns = mutableListOf<Pair<String, String>>()
        var pendingQuestion: String? = null
        for (message in messages) {
            when (message.role) {
                ChatRole.USER -> {
                    pendingQuestion?.let { turns += it to "" }
                    pendingQuestion = message.content
                }
                ChatRole.ASSISTANT -> {
                    if (pendingQuestion != null) {
                        turns += pendingQuestion to message.content
                        pendingQuestion = null
                    } else if (message.kind == ChatMessageKind.TEXT) {
                        turns += "" to message.content
                    }
                }
                ChatRole.SYSTEM -> Unit
            }
        }
        pendingQuestion?.let { turns += it to "" }
        return turns
    }

    private fun updateState(transform: (SideConversationUiState) -> SideConversationUiState) {
        synchronized(lock) { state = transform(state) }
        publishState()
    }

    private fun publishState() {
        runCatching { onStateChanged(state) }
    }

    companion object {
        const val EMERGENCY_STOPPED_NOTICE = "已急停，旁路问答已暂停。"
        const val QUEUE_CONFIRMATION = "已排到主线后面，当前任务完成后会提示你。"
        const val EMPTY_INPUT_NOTICE = "先写一句想问的话。"
        const val NOT_OPENED_NOTICE = "旁路问答还没打开，请先点一下「顺便问」。"
        const val APPEND_FAILED_NOTICE = "暂时没能记下问题，请稍后再试。"
        const val REPLY_FAILED_NOTICE = "暂时没答上来，请稍后再试。"
    }
}