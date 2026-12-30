package org.mobileagent.v2.app

import android.content.Context
import android.os.Handler
import org.mobileagent.v2.app.acp.AgyAcpComposerPolicy
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.decomposer.DecomposerProgressSnapshot
import org.mobileagent.v2.app.analyst.AnalystCommand
import org.mobileagent.v2.app.orchestration.ShellSlashCommand
import org.mobileagent.v2.app.remote.tunnel.AbelHostJobChatCommandPolicy
import org.mobileagent.v2.app.remote.tunnel.AbelHostJobChatDecision
import org.mobileagent.v2.app.remote.tunnel.AbelPlanDispatchPolicy
import org.mobileagent.v2.app.remote.tunnel.PlanDispatchTarget
import org.mobileagent.v2.app.decomposer.EngineeringPlanRoutePolicy
import org.mobileagent.v2.app.decomposer.EngineeringTaskDecomposer
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.swarm.SwarmTriggerGate
import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.terminal.WorkstationBootstrapUiState
import org.mobileagent.v2.app.terminal.ProjectExecutionTarget
import org.mobileagent.v2.app.terminal.RemoteAuditedCommandRoutePolicy
import org.mobileagent.v2.app.terminal.WorkstationExecutionMode
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.timeline.MarsWorkbenchStateModel
import org.mobileagent.v2.app.ui.timeline.WorkbenchInputAction
import org.mobileagent.v2.app.ui.widget.ConversationInputGuidance
import org.mobileagent.v2.app.ui.widget.ConversationRetryHandoffs
import org.mobileagent.v2.app.voice.VoiceUiState
import org.mobileagent.v2.kernel.Gate1TaintScanner

private const val ABEL_HOST_JOB_HELP_NOTICE_TITLE = "电脑后台任务用法"
private const val ABEL_HOST_JOB_INVALID_NOTICE_TITLE = "电脑任务指令提示"

internal fun shouldRouteComposerPlanToHost(
    goal: String,
    hasPairedHost: Boolean,
    hasHostPlanCallback: Boolean,
): Boolean =
    hasHostPlanCallback &&
        AbelPlanDispatchPolicy.resolve(goal, hasPairedHost) == PlanDispatchTarget.HOST_GATHER_BROADCAST

internal object ChatComposerPolicy {
    fun nextThinkingMode(current: ReasoningEffort): ReasoningEffort = when (current) {
        ReasoningEffort.DEFAULT, ReasoningEffort.AUTO -> ReasoningEffort.LOW
        ReasoningEffort.NONE, ReasoningEffort.MINIMAL, ReasoningEffort.LOW -> ReasoningEffort.HIGH
        ReasoningEffort.MEDIUM, ReasoningEffort.HIGH -> ReasoningEffort.AUTO
    }

    fun thinkingModeLabel(effort: ReasoningEffort): String = when (effort) {
        ReasoningEffort.NONE -> "思考：关闭"
        ReasoningEffort.MINIMAL, ReasoningEffort.LOW -> "思考：快速"
        ReasoningEffort.MEDIUM, ReasoningEffort.HIGH -> "思考：深度"
        ReasoningEffort.DEFAULT -> "思考：关闭"
        ReasoningEffort.AUTO -> "思考：省心自动"
    }

    fun isDefaultThinkingMode(effort: ReasoningEffort?): Boolean =
        effort == null || effort == ReasoningEffort.AUTO

    fun canBeginThinkingSave(saving: Boolean): Boolean = !saving

    fun shouldBlockSubmit(destroyed: Boolean, guidance: ConversationInputGuidance?): Boolean =
        destroyed || guidance?.blocksSubmit == true

    fun shouldShowGuidance(
        guidance: ConversationInputGuidance?,
        activeTabIsChat: Boolean,
        composerVisible: Boolean,
    ): Boolean = guidance != null && activeTabIsChat && composerVisible

    fun canRouteTimelineRetry(
        emergencyStopped: Boolean,
        mode1Running: Boolean,
        firstHopInFlight: Boolean,
        guiLeaseOwner: GuiExecutionLease.Owner?,
    ): Boolean = !emergencyStopped && !mode1Running && !firstHopInFlight && guiLeaseOwner == null
}

internal object CompilationRoutePolicy {
    sealed interface Decision {
        data object Ignore : Decision
        data class Execute(val goal: String) : Decision
        data class Reply(val text: String) : Decision
    }

    private val explicitCommand = Regex("(?is)^/(?:build|compile)(?:\\s+([\\s\\S]+))?$")
    private val knowledgeQuestion = Regex(
        "(?i)(?:是什么|原理|概念|为什么|为何|解释|介绍|讲解|怎么理解|如何工作|怎么|如何|what is|why|how does|meaning)",
    )
    private val buildVerb = Regex("(?i)(?:编译|构建|\\b(?:build|compile)\\b)")
    private val repairVerb = Regex("(?i)(?:修复|解决).{0,20}(?:报错|错误|失败)")
    private val executionVerb = Regex("(?i)(?:请|帮我|开始|直接|执行|运行|跑一下|\\brun\\b)")
    private val projectTarget = Regex(
        "(?i)(?:项目|工程|代码|仓库|源码|gradle|maven|cargo|cmake|npm|pnpm|yarn|测试|apk|aab)",
    )
    private val compilationContext = Regex("(?i)(?:编译|构建|\\b(?:build|compile)\\b)")

    fun decide(
        input: String,
        elderCare: Boolean,
        emergencyStopped: Boolean,
        tainted: Boolean,
        hasAttachment: Boolean,
    ): Decision {
        val normalized = input.trim()
        val explicit = explicitCommand.matchEntire(normalized)
        val explicitGoal = explicit?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val matchesIntent = explicit != null || isExecutableCompilationIntent(normalized)
        if (!matchesIntent) return Decision.Ignore
        if (emergencyStopped) return Decision.Reply("全局急停已触发，工程构建未启动。")
        if (tainted) return Decision.Reply("安全检查已拦截此工程构建请求。")
        if (elderCare) return Decision.Reply("关怀模式下已锁定工程构建与工作站入口。")
        if (hasAttachment) return Decision.Reply("大型编译暂不支持附带文件，请移除附件后重试。")
        if (explicit != null && explicitGoal.isBlank()) {
            return Decision.Reply("用法：/build <构建目标>，也可以直接说“请编译这个项目”。")
        }
        return Decision.Execute(if (explicit != null) explicitGoal else normalized)
    }

    fun shouldOpenBootstrapPicker(target: ProjectExecutionTarget, bootstrapReady: Boolean?): Boolean =
        target is ProjectExecutionTarget.LocalDevice && bootstrapReady == false

    private fun isExecutableCompilationIntent(input: String): Boolean {
        if (input.isBlank() || knowledgeQuestion.containsMatchIn(input)) return false
        if (repairVerb.containsMatchIn(input)) {
            return projectTarget.containsMatchIn(input) || compilationContext.containsMatchIn(input)
        }
        return buildVerb.containsMatchIn(input) && projectTarget.containsMatchIn(input) &&
            (executionVerb.containsMatchIn(input) || input.contains("构建") || input.contains("编译"))
    }
}

private val abelCodingAddress = Regex(
    """^(?:请?\s*(?:让\s*电脑上的\s*Abel|(?:让|用)\s*Abel\s*在(?:已配对的)?电脑上)|(?:on\s+)?(?:my|the)\s+paired\s+computer\s+(?:please\s+)?use\s+Abel\s+to\b|(?:please\s+)?use\s+Abel\s+on\s+(?:my|the)\s+(?:paired\s+)?computer\s+to\b)\s*[：:,，]?\s*""",
    RegexOption.IGNORE_CASE,
)

internal fun abelCodingGoal(text: String): String? {
    val message = text.trim()
    val address = abelCodingAddress.find(message) ?: return null
    return message.substring(address.range.last + 1).trim().takeIf(String::isNotBlank)
}

internal interface ChatComposerUiHost {
    fun isDestroyed(): Boolean
    fun activeTabIsChat(): Boolean
    fun voiceTimelineState(): VoiceUiState
    fun showToast(message: String)
    fun reloadChatTimelineAsync()
    fun requestCoarseLocation(goal: String?): Boolean
    fun guiRejectionMessage(): String
    fun startCloudTask(goal: String, sandbox: Boolean, attachment: ChatAttachment? = null, retry: ChatMessage? = null)
    fun workstationBootstrapReady(): Boolean?
    fun workstationExecutionTarget(): ProjectExecutionTarget
    fun currentWorkstationExecutionMode(): WorkstationExecutionMode
    fun startProjectTask(userText: String, goal: String, sessionId: String, executionMode: WorkstationExecutionMode): Boolean
    fun openWorkstationBootstrapPicker()
    fun isTimelineReady(): Boolean
    fun inputGuidance(sessionId: String?, retryPending: Boolean): ConversationInputGuidance?
    fun updateComposerGuidance(copy: String, visible: Boolean)
    fun isComposerVisible(): Boolean
    fun updateThinkingMode(label: String, isDefault: Boolean)
    fun setThinkingModeSaving(saving: Boolean)
    fun setAtmosphericGlowActive(streaming: Boolean, voiceActive: Boolean)
    fun refreshRetryActions()
    fun clearEndedTaskGuidance(sessionId: String?)
    fun setEmergencyHalted(detail: String)
    fun incrementSteeringCount()
    fun appendTimelineEvent(message: String)
    fun startEngineeringPlan(taskId: String, goal: String, sessionId: String)
    fun updateEngineeringProgress(progress: DecomposerProgressSnapshot)
    fun renderLiveMessages(sessionId: String, progress: List<ChatMessage>, conversation: List<ChatMessage>)
    fun dispatchTimelineRetryRouted(message: ChatMessage, routed: Boolean)
    fun showAbelHostJobNotice(title: String, message: String) {}
    fun openAbelHostJobTaskList() {}
    fun prepareAbelHostJob(label: String, argv: List<String>, cwd: String, maxRuntimeSec: Int) {}
}

internal class ChatComposerController(
    private val context: Context,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val retryHandoffsProvider: () -> ConversationRetryHandoffs,
    private val host: ChatComposerUiHost,
    private val hasPairedHostProvider: () -> Boolean = { false },
    private val onHostPlanRequested: ((String) -> Unit)? = null,
    private val onAbelCodingRequested: ((userText: String, goal: String) -> Unit)? = null,
) {
    @Volatile var composerThinkingEffort: ReasoningEffort? = null
        private set
    @Volatile var savingComposerThinkingMode: Boolean = false
        private set

    fun refreshComposerGuidance() {
        if (host.isDestroyed()) return
        val guidance = currentInputGuidance()
        val visible = ChatComposerPolicy.shouldShowGuidance(
            guidance,
            host.activeTabIsChat(),
            host.isComposerVisible(),
        )
        host.updateComposerGuidance(guidance?.copy.orEmpty(), visible)
    }

    fun canSubmitConversation(): Boolean {
        if (host.isDestroyed()) return false
        val guidance = currentInputGuidance()
        if (!ChatComposerPolicy.shouldBlockSubmit(destroyed = false, guidance = guidance)) return true
        guidance?.let { host.showToast(it.copy) }
        return false
    }

    fun canRouteTimelineRetry(): Boolean = ChatComposerPolicy.canRouteTimelineRetry(
        emergencyStopped = EmergencyStopBus.GLOBAL.isKilled(),
        mode1Running = runtime.mode1.runningTask,
        firstHopInFlight = runtime.mode1.firstHopInFlight,
        guiLeaseOwner = runtime.guiLease.currentOwner(),
    )

    fun submitTimelineRetry(message: ChatMessage, prompt: String) {
        val sessionId = message.sessionId
        if (host.isDestroyed() || runtime.activeChatSessionId != sessionId) return
        if (!canRouteTimelineRetry()) {
            host.showToast("请先处理当前任务或解除急停，再重新提交。")
            return
        }
        val handoffs = retryHandoffsProvider()
        if (!handoffs.begin(sessionId, message.messageId)) return
        if (!runtime.timelineRetries.begin(message.messageId)) {
            handoffs.routingFinished(sessionId, message.messageId, awaitingReply = false)
            return
        }
        host.refreshRetryActions()
        try {
            runtime.modelPoolRouter.clearAllCooldowns()
            host.startCloudTask(prompt, sandbox = false, retry = message)
        } catch (error: RuntimeException) {
            android.util.Log.w("V2Timeline", "Could not queue the timeline retry", error)
            finishTimelineRetryRouting(message, routed = false)
        }
    }

    fun finishTimelineRetryRouting(message: ChatMessage, routed: Boolean) {
        runtime.timelineRetries.finish(message.messageId, routed)
        val handoffs = retryHandoffsProvider()
        runtime.taskHandler.post {
            handoffs.routingFinished(message.sessionId, message.messageId, awaitingReply = routed)
            handoffs.reconcile(runtime.isAssistantGenerating())
            host.dispatchTimelineRetryRouted(message, routed)
        }
    }

    fun onTimelineRetryRouted(message: ChatMessage, routed: Boolean) {
        if (host.isDestroyed() || runtime.activeChatSessionId != message.sessionId) return
        if (routed) host.clearEndedTaskGuidance(message.sessionId)
        else host.showToast("暂时无法重新提交，请稍后再试。")
        host.refreshRetryActions()
    }

    fun submitComposerText(
        text: String,
        duringLiveCall: Boolean,
        attachment: ChatAttachment?,
        manualComposer: Boolean = false,
    ): Boolean {
        val trimmedSlash = text.trim()
        if (runtime.elderCare && SwarmTriggerGate.isExplicitCommand(trimmedSlash)) {
            host.showToast("关怀模式下已锁定多角色协同。")
            return false
        }
        val codingRequest = onAbelCodingRequested
        if (manualComposer && runtime.activeTab == MainTab.CHAT && codingRequest != null) {
            val goal = abelCodingGoal(text)
            if (goal != null) {
                val blocked = when {
                    duringLiveCall -> "电脑编程任务请在普通文字对话中提交。"
                    attachment != null -> "请移除附件后提交电脑编程任务。"
                    runtime.elderCare -> "关怀模式下已锁定电脑编程入口。"
                    EmergencyStopBus.GLOBAL.isKilled() -> "全局急停已触发，电脑任务未提交。"
                    Gate1TaintScanner.containsTaint(text) -> "安全检查拦截了这个电脑任务。"
                    !canSubmitConversation() -> "请先处理当前对话任务。"
                    else -> null
                }
                if (blocked != null) host.showToast(blocked) else codingRequest(text, goal)
                return true
            }
        }
        if (manualComposer && runtime.activeTab == MainTab.CHAT &&
            RemoteAuditedCommandRoutePolicy.isRemoteDirective(trimmedSlash)
        ) {
            val remoteRoute = RemoteAuditedCommandRoutePolicy.parse(trimmedSlash, runtime.remoteAuditedNodeRouteEnabled())
            if (remoteRoute != RemoteAuditedCommandRoutePolicy.Decision.NotRemote) {
                val blocked = when {
                    duringLiveCall -> "远端受审命令请在普通文字对话中提交。"
                    attachment != null -> "远端受审命令暂不支持附件，请移除附件后重试。"
                    runtime.elderCare -> "关怀模式下已锁定远端受审工作站入口。"
                    EmergencyStopBus.GLOBAL.isKilled() -> "全局急停已触发，远端命令未提交。"
                    Gate1TaintScanner.containsTaint(trimmedSlash) -> "安全检查已拦截此远端工作站请求。"
                    !canSubmitConversation() -> "请先处理当前对话任务，再提交远端命令。"
                    else -> null
                }
                if (blocked != null) {
                    host.appendTimelineEvent(blocked)
                    return true
                }
                val feedback = when (remoteRoute) {
                    is RemoteAuditedCommandRoutePolicy.Decision.Plan -> {
                        host.clearEndedTaskGuidance(runtime.activeChatSessionId)
                        runtime.planRemoteCommandFromChat(remoteRoute.request)
                    }
                    is RemoteAuditedCommandRoutePolicy.Decision.Confirm ->
                        "待确认命令已失效或确认码不匹配。请先发送 /remote <任务描述>。"
                            .takeUnless { runtime.confirmRemoteCommandFromChat(remoteRoute.code) }
                    RemoteAuditedCommandRoutePolicy.Decision.Cancel ->
                        "当前对话没有待取消的远端命令。".takeUnless { runtime.cancelRemoteCommandFromChat() }
                    is RemoteAuditedCommandRoutePolicy.Decision.Answer ->
                        runtime.answerRemoteCommandFromChat(remoteRoute.taskId, remoteRoute.answer)
                    is RemoteAuditedCommandRoutePolicy.Decision.Invalid -> remoteRoute.message
                    RemoteAuditedCommandRoutePolicy.Decision.NotRemote -> null
                }
                feedback?.let(host::appendTimelineEvent)
                return true
            }
        }
        if (manualComposer && runtime.activeTab == MainTab.CHAT &&
            AbelHostJobChatCommandPolicy.isPcDirective(trimmedSlash)
        ) {
            val decision = AbelHostJobChatCommandPolicy.parse(trimmedSlash)
            if (decision != null) {
                val blocked = when {
                    duringLiveCall -> "电脑任务请在普通文字对话中提交。"
                    attachment != null -> "电脑任务暂不支持附件，请移除附件后重试。"
                    runtime.elderCare -> "关怀模式下已锁定电脑任务入口。"
                    EmergencyStopBus.GLOBAL.isKilled() -> "全局急停已触发，电脑任务未提交。"
                    Gate1TaintScanner.containsTaint(trimmedSlash) -> "安全检查已拦截此电脑任务请求。"
                    !canSubmitConversation() -> "请先处理当前对话任务，再提交电脑任务。"
                    else -> null
                }
                if (blocked != null) {
                    host.showAbelHostJobNotice(ABEL_HOST_JOB_INVALID_NOTICE_TITLE, blocked)
                    return true
                }
                when (decision) {
                    AbelHostJobChatDecision.Help -> host.showAbelHostJobNotice(
                        ABEL_HOST_JOB_HELP_NOTICE_TITLE,
                        AbelHostJobChatCommandPolicy.helpText(),
                    )
                    AbelHostJobChatDecision.OpenTaskList -> host.openAbelHostJobTaskList()
                    is AbelHostJobChatDecision.Invalid -> host.showAbelHostJobNotice(
                        ABEL_HOST_JOB_INVALID_NOTICE_TITLE,
                        decision.message,
                    )
                    is AbelHostJobChatDecision.Prepare -> host.prepareAbelHostJob(
                        decision.label,
                        decision.argv,
                        decision.cwd,
                        decision.maxRuntimeSec,
                    )
                }
                return true
            }
        }
        if (!duringLiveCall && runtime.activeTab == MainTab.CHAT && !host.isDestroyed()) {
            runtime.activeChatSessionId?.let(runtime::supersedeAuditedChat)
            if (SwarmTriggerGate.isExplicitCommand(text)) {
                if (!canSubmitConversation()) return false
                if (attachment != null && attachment !is ChatAttachment.Text) {
                    host.showToast("多角色协作支持文字和文档，请移除图片后再试")
                    return false
                }
                host.clearEndedTaskGuidance(runtime.activeChatSessionId)
                host.startCloudTask(text, sandbox = false, attachment = attachment)
                return true
            }
            if (AuditedNodeChatTool.offerForChat(text)) {
                if (!canSubmitConversation()) return false
                if (attachment != null) {
                    host.appendTimelineEvent("远端受审命令暂不支持附件，请移除附件后重试。")
                    return true
                }
                host.clearEndedTaskGuidance(runtime.activeChatSessionId)
                host.startCloudTask(text, sandbox = false, attachment = null)
                return true
            }
        }
        if (AgyAcpComposerPolicy.shouldOverride(
                manualComposer = manualComposer,
                duringLiveCall = duringLiveCall,
                activeChat = runtime.activeTab == MainTab.CHAT,
                text = trimmedSlash,
            ) && runCatching { runtime.loadAgyAcp().enabled }.getOrDefault(false)
        ) {
            if (host.isDestroyed()) return false
            if (EmergencyStopBus.GLOBAL.isKilled()) {
                host.setEmergencyHalted(host.guiRejectionMessage())
                return false
            }
            if (attachment != null) {
                host.showToast("Antigravity ACP 只接收文本，请移除附件后重试。")
                return false
            }
            val sessionId = runtime.activeChatSessionId
            if (sessionId == null || !runtime.submitManualAgyAcp(trimmedSlash, sessionId)) {
                host.showToast("ACP 暂时无法发送，请检查配置或等待当前回复结束。")
                return false
            }
            host.clearEndedTaskGuidance(sessionId)
            return true
        }
        if (!duringLiveCall && runtime.activeTab == MainTab.CHAT && ShellSlashCommand.parse(text) != null) {
            when (val admission = ShellSlashCommand.admit(
                input = text,
                isMainChatText = true,
                emergencyStopped = EmergencyStopBus.GLOBAL.isKilled(),
                tainted = Gate1TaintScanner.containsTaint(text),
                hasAttachment = attachment != null,
                bootstrapReady = host.workstationBootstrapReady(),
                elderCare = runtime.elderCare,
            )) {
                ShellSlashCommand.Admission.Ignore -> Unit
                is ShellSlashCommand.Admission.Reply -> {
                    val sessionId = runtime.activeChatSessionId
                    if (sessionId != null) {
                        runtime.appendShellSlashReply(sessionId, text, admission.text)
                    } else {
                        runtime.runChatIo {
                            runtime.appendShellSlashReply(runtime.chatSessionId(), text, admission.text)
                        }
                    }
                    return true
                }
                is ShellSlashCommand.Admission.Execute -> {
                    val sessionId = runtime.activeChatSessionId
                    if (sessionId != null) {
                        runtime.executeShellSlashCommand(text, admission.command, sessionId)
                    } else {
                        runtime.runChatIo {
                            runtime.executeShellSlashCommand(text, admission.command, runtime.chatSessionId())
                        }
                    }
                    return true
                }
            }
        }
        if (!duringLiveCall) {
            when (val compilation = CompilationRoutePolicy.decide(
                input = text,
                elderCare = runtime.elderCare,
                emergencyStopped = EmergencyStopBus.GLOBAL.isKilled(),
                tainted = Gate1TaintScanner.containsTaint(text),
                hasAttachment = attachment != null,
            )) {
                CompilationRoutePolicy.Decision.Ignore -> Unit
                is CompilationRoutePolicy.Decision.Reply -> {
                    host.appendTimelineEvent(compilation.text)
                    host.showToast(compilation.text)
                    return true
                }
                is CompilationRoutePolicy.Decision.Execute -> {
                    if (CompilationRoutePolicy.shouldOpenBootstrapPicker(
                            host.workstationExecutionTarget(), host.workstationBootstrapReady(),
                        )
                    ) {
                        val message = "本地工作站引导包尚未就绪，已打开导入选择器。导入后再发送构建请求。"
                        host.appendTimelineEvent(message)
                        host.showToast(message)
                        host.openWorkstationBootstrapPicker()
                        return true
                    }
                    val submit = { sessionId: String ->
                        val started = host.startProjectTask(
                            userText = text,
                            goal = compilation.goal,
                            sessionId = sessionId,
                            executionMode = host.currentWorkstationExecutionMode(),
                        )
                        if (!started) host.appendTimelineEvent("当前工作站任务无法启动，请处理正在运行的任务后重试。")
                    }
                    val sessionId = runtime.activeChatSessionId
                    if (sessionId != null) submit(sessionId) else {
                        runtime.runChatIo {
                            val resolved = runtime.chatSessionId()
                            mainHandler.post {
                                if (!host.isDestroyed()) submit(resolved)
                            }
                        }
                    }
                    return true
                }
            }
        }
        if (!duringLiveCall && attachment == null && trimmedSlash.equals("/safe", ignoreCase = true)) {
            MarsControlPrefsStore.setAutonomyLevel(context, MarsAutonomyLevel.SUPERVISED)
            host.showToast("已退回稳健确认模式")
            return true
        }
        if (!duringLiveCall && attachment == null && trimmedSlash.equals("/auto", ignoreCase = true)) {
            if (runtime.elderCare) host.showToast("关怀模式下已锁定稳健确认，不可开启 Auto。")
            else {
                MarsControlPrefsStore.setAutonomyLevel(context, MarsAutonomyLevel.AUTO)
                host.showToast("⚡ 已开启自主自动（Auto）模式（输入 /safe 可随时退回）")
            }
            return true
        }
        if (AnalystCommand.matches(text) && !duringLiveCall && !host.isDestroyed()) {
            host.startCloudTask(text, sandbox = false, attachment = attachment)
            return true
        }
        val engineeringGoal = when (val route = EngineeringPlanRoutePolicy.parseExplicitPlan(text)) {
            EngineeringPlanRoutePolicy.ExplicitPlanResult.NotPlanCommand -> null
            is EngineeringPlanRoutePolicy.ExplicitPlanResult.Goal -> route.text
            is EngineeringPlanRoutePolicy.ExplicitPlanResult.Error -> {
                host.appendTimelineEvent(route.message)
                host.showToast(route.message)
                return true
            }
        }
        if (!canSubmitConversation()) return false
        val submittedSession = runtime.activeChatSessionId
        if (engineeringGoal != null && attachment != null) {
            val message = "当前 /plan 暂不支持附带文件，请移除附件后重试。"
            host.appendTimelineEvent(message)
            host.showToast(message)
            return true
        }
        val hostPlanCallback = onHostPlanRequested
        if (!duringLiveCall && engineeringGoal != null && hostPlanCallback != null &&
            shouldRouteComposerPlanToHost(
                goal = engineeringGoal,
                hasPairedHost = runCatching { hasPairedHostProvider.invoke() }.getOrDefault(false),
                hasHostPlanCallback = true,
            )
        ) {
            host.clearEndedTaskGuidance(submittedSession)
            hostPlanCallback(engineeringGoal)
            return true
        }
        if (attachment != null) {
            host.clearEndedTaskGuidance(submittedSession)
            host.startCloudTask(text, sandbox = false, attachment = attachment)
            return true
        }
        when (MarsWorkbenchStateModel.routeComposerText(
            EmergencyStopBus.GLOBAL.isKilled(), runtime.mode1.runningTask || runtime.mode1.firstHopInFlight,
        )) {
            WorkbenchInputAction.REJECT_EMERGENCY_STOPPED -> {
                host.setEmergencyHalted(host.guiRejectionMessage())
                return false
            }
            WorkbenchInputAction.STEER_ACTIVE_TASK -> {
                runtime.runChatIo {
                    val sessionId = submittedSession
                        ?: runCatching { runtime.chatSessionId() }.getOrNull()
                        ?: return@runChatIo
                    if (runtime.activeChatSessionId != sessionId) return@runChatIo
                    val submission = runtime.activeTaskSteering.tryOffer(sessionId, engineeringGoal ?: text)
                    mainHandler.post {
                        if (host.isDestroyed() || runtime.activeChatSessionId != sessionId) return@post
                        when (submission) {
                            SteeringSubmission.ACCEPTED -> {
                                runtime.emitFeedbackCue(MarsFeedbackCue.ACK_TICK)
                                runtime.mode1.traceSteeringAccepted?.invoke(sessionId)
                                host.incrementSteeringCount()
                                host.reloadChatTimelineAsync()
                            }
                            SteeringSubmission.TAINT_BLOCKED -> {
                                runtime.emitFeedbackCue(MarsFeedbackCue.HARD_STOP)
                                host.appendTimelineEvent("安全检查已拦截")
                            }
                            SteeringSubmission.L2_REQUIRED -> {
                                runtime.emitFeedbackCue(MarsFeedbackCue.ATTENTION_HANDOFF)
                                host.appendTimelineEvent("补充要求涉及高风险操作")
                            }
                            else -> if (engineeringGoal != null) {
                                host.appendTimelineEvent("当前任务未接受补充要求，/plan 未启动。")
                            } else if (canSubmitConversation()) {
                                host.startCloudTask(text, sandbox = false)
                            }
                        }
                    }
                }
            }
            WorkbenchInputAction.SUBMIT_NEW_OR_CHAT -> {
                if (!duringLiveCall && LOCAL_LOCATION_REQUEST.containsMatchIn(text) && host.requestCoarseLocation(text)) {
                    return true
                }
                host.clearEndedTaskGuidance(submittedSession)
                if (duringLiveCall) {
                    runtime.runChatIo {
                        val sessionId = runCatching { runtime.chatSessionId() }.getOrNull() ?: return@runChatIo
                        runtime.chatHistory.appendMessage(sessionId, ChatRole.USER, ChatMessageKind.STEERING_NOTE, text)
                        mainHandler.post { if (!host.isDestroyed()) host.reloadChatTimelineAsync() }
                    }
                }
                when {
                    engineeringGoal != null -> startEngineeringTask(engineeringGoal, submittedSession)
                    EngineeringPlanRoutePolicy.shouldDecompose(text) -> startEngineeringTask(text.trim(), submittedSession)
                    else -> host.startCloudTask(text, sandbox = false)
                }
            }
        }
        return true
    }

    fun startEngineeringTask(goal: String, sessionId: String?) {
        val submittedSession = sessionId ?: runtime.activeChatSessionId ?: return
        val generation = EmergencyStopBus.GLOBAL.dispatchGeneration() ?: run {
            host.appendTimelineEvent(host.guiRejectionMessage())
            return
        }
        val taskId = "engineering_${java.util.UUID.randomUUID()}"
        host.startEngineeringPlan(taskId, goal, submittedSession)
        try {
            runtime.runChatIo {
                val current = {
                    !host.isDestroyed() && EmergencyStopBus.GLOBAL.dispatchGeneration() === generation &&
                        runtime.activeChatSessionId == submittedSession
                }
                val visible = { !host.isDestroyed() && runtime.activeChatSessionId == submittedSession }
                val plan = EngineeringTaskDecomposer.decomposeEngineeringGoal(
                    planId = "plan_$taskId",
                    taskId = taskId,
                    goal = goal,
                    registry = runtime.toolRuntime.pipeline.registry,
                )
                runtime.engineeringDecomposer.execute(
                    plan = plan,
                    executor = runtime.engineeringSubtaskExecutor,
                    sessionId = submittedSession,
                    cancelSignal = { !current() },
                    progressListener = { snapshot ->
                        if (snapshot.taskId == taskId && snapshot.sessionId == submittedSession && visible()) {
                            mainHandler.post { if (visible()) host.updateEngineeringProgress(snapshot) }
                        }
                    },
                )
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            host.appendTimelineEvent("工程计划暂时无法调度，请稍后重试。")
        }
    }

    fun renderLiveConversation(sessionId: String) {
        if (host.isDestroyed() || !host.isTimelineReady() || runtime.activeChatSessionId != sessionId) return
        val voiceState = host.voiceTimelineState()
        val voiceMessages = voiceState.timelineMessages.takeIf { voiceState.chatSessionId == sessionId }.orEmpty()
        host.renderLiveMessages(sessionId, runtime.webResearchProgress(sessionId), voiceMessages + runtime.assistantProgress(sessionId))
        val activeSessionId = runtime.activeChatSessionId
        val streaming = activeSessionId != null &&
            (runtime.assistantProgress(activeSessionId).any { it.isStreaming } || runtime.isAssistantGenerating())
        host.setAtmosphericGlowActive(streaming, runtime.voiceOrchestrator.currentUiState().isActive)
    }

    fun thinkingModeLabelFor(effort: ReasoningEffort): String = ChatComposerPolicy.thinkingModeLabel(effort)

    fun syncThinkingModeFromSettings(settings: EncryptedConfigStore.CloudSettings) {
        if (!ChatComposerPolicy.canBeginThinkingSave(savingComposerThinkingMode)) return
        composerThinkingEffort = settings.reasoningEffort
        host.updateThinkingMode(
            ChatComposerPolicy.thinkingModeLabel(settings.reasoningEffort),
            ChatComposerPolicy.isDefaultThinkingMode(settings.reasoningEffort),
        )
    }

    fun cycleThinkingModeFromComposer() {
        if (!ChatComposerPolicy.canBeginThinkingSave(savingComposerThinkingMode)) return
        savingComposerThinkingMode = true
        host.setThinkingModeSaving(true)
        val shownEffort = composerThinkingEffort
        if (shownEffort != null) {
            host.updateThinkingMode(
                ChatComposerPolicy.thinkingModeLabel(ChatComposerPolicy.nextThinkingMode(shownEffort)),
                ChatComposerPolicy.isDefaultThinkingMode(ChatComposerPolicy.nextThinkingMode(shownEffort)),
            )
        }

        val config = runtime.config
        runtime.runIo {
            var previous = shownEffort
            val result = runCatching {
                val current = config.load()
                previous = current.reasoningEffort
                val next = ChatComposerPolicy.nextThinkingMode(current.reasoningEffort)
                config.save(current.copy(reasoningEffort = next))
                next
            }
            mainHandler.post {
                if (host.isDestroyed()) return@post
                savingComposerThinkingMode = false
                val confirmed = result.getOrNull() ?: previous
                composerThinkingEffort = confirmed
                host.updateThinkingMode(
                    ChatComposerPolicy.thinkingModeLabel(confirmed ?: ReasoningEffort.AUTO),
                    ChatComposerPolicy.isDefaultThinkingMode(confirmed),
                )
                host.setThinkingModeSaving(false)
                if (result.isSuccess) runtime.emitFeedbackCue(MarsFeedbackCue.MICRO_DETENT)
                else host.showToast("思考模式保存失败，已恢复原设置。")
            }
        }
    }

    fun resetThinkingModeFromComposer() {
        if (!ChatComposerPolicy.canBeginThinkingSave(savingComposerThinkingMode)) return
        savingComposerThinkingMode = true
        host.setThinkingModeSaving(true)
        val config = runtime.config
        runtime.runIo {
            val result = runCatching {
                val current = config.load()
                config.save(current.copy(reasoningEffort = ReasoningEffort.AUTO))
            }
            mainHandler.post {
                if (host.isDestroyed()) return@post
                savingComposerThinkingMode = false
                if (result.isSuccess) {
                    composerThinkingEffort = ReasoningEffort.AUTO
                    host.updateThinkingMode(ChatComposerPolicy.thinkingModeLabel(ReasoningEffort.AUTO), isDefault = true)
                } else host.showToast("思考模式保存失败，请稍后重试。")
                host.setThinkingModeSaving(false)
            }
        }
    }

    private fun currentInputGuidance(): ConversationInputGuidance? {
        val sessionId = runtime.activeChatSessionId
        val handoffs = retryHandoffsProvider()
        handoffs.reconcile(runtime.isAssistantGenerating())
        return host.inputGuidance(sessionId, handoffs.isPending(sessionId))
    }

    private companion object {
        val LOCAL_LOCATION_REQUEST = Regex(
            "附近|同城|商圈|美食|离我(?:最近|近)|周边(?:餐馆|餐厅|服务|商家|有)|(?i:\\b(?:near me|nearby)\\b)",
        )
    }
}
