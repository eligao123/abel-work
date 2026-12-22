package org.mobileagent.v2.app.terminal

internal data class WorkstationStartRejection(
    val code: String,
    val message: String,
)

internal enum class WorkstationRetryBlock {
    ELDER_CARE,
    EMERGENCY_STOPPED,
    STATE_CHANGED,
    SNAPSHOT_PRESENT,
}

/** Pure state admission, retry and final-review policy for chat/voice Workstation starts. */
internal object WorkstationRetryPolicy {
    fun startRejection(
        elderCare: Boolean,
        sessionMatches: Boolean,
        emergencyKilled: Boolean,
        generationMatches: Boolean,
        tainted: Boolean,
        agentState: AgentRunState,
    ): WorkstationStartRejection? {
        if (elderCare) {
            return WorkstationStartRejection("ELDER_CARE_TOOL_UNAVAILABLE", "关怀模式下不可用。")
        }
        if (!sessionMatches) {
            return WorkstationStartRejection("WORKSTATION_SESSION_CHANGED", "当前会话已切换，工作站任务未启动。")
        }
        if (emergencyKilled || !generationMatches) {
            return WorkstationStartRejection("HALTED_USER_KILL", "急停已开启，请解除急停后重试。")
        }
        if (tainted) {
            return WorkstationStartRejection("GATE1_BLOCKED", "请求未通过安全检查，工作站任务未启动。")
        }
        return when (agentState) {
            is AgentRunState.Planning, is AgentRunState.AwaitingPlanApproval ->
                WorkstationStartRejection("WORKSTATION_PLAN_PENDING", "当前已有项目计划正在制定或等待批准，请先确认或取消。")
            is AgentRunState.Running, is AgentRunState.WaitingL2Approval ->
                WorkstationStartRejection("WORKSTATION_BUSY", "工作站正在执行项目任务或等待 L2 审批，请先处理后再试。")
            is AgentRunState.PendingFinalReview ->
                WorkstationStartRejection("WORKSTATION_REVIEW_PENDING", "工作站还有待验收的变更，请先确认保留或回滚。")
            else -> null
        }
    }

    fun canStartProject(
        elderCare: Boolean,
        sessionMatches: Boolean,
        emergencyKilled: Boolean,
        generationMatches: Boolean,
        tainted: Boolean,
        agentState: AgentRunState,
    ): Boolean = startRejection(elderCare, sessionMatches, emergencyKilled, generationMatches, tainted, agentState) == null

    fun showsRetry(
        phase: PlanCardPhase,
        retryAvailable: Boolean,
        messageId: String,
        runId: String,
        retryState: TimelineRetryState,
        activeRunId: String?,
        activeRunSessionId: String?,
        messageSessionId: String,
    ): Boolean {
        if (phase != PlanCardPhase.FAILED || !retryAvailable || messageId != "ws_plan_$runId") return false
        return retryState != TimelineRetryState.READY ||
            (activeRunId == runId && activeRunSessionId == messageSessionId)
    }

    fun retryBlock(
        generationAvailable: Boolean,
        elderCare: Boolean,
        requestMatches: Boolean,
        current: Boolean,
        hasSnapshot: Boolean,
    ): WorkstationRetryBlock? = when {
        !generationAvailable -> WorkstationRetryBlock.EMERGENCY_STOPPED
        elderCare -> WorkstationRetryBlock.ELDER_CARE
        !requestMatches || !current -> WorkstationRetryBlock.STATE_CHANGED
        hasSnapshot -> WorkstationRetryBlock.SNAPSHOT_PRESENT
        else -> null
    }

    fun finalReviewConfirmationRequired(state: AgentRunState): Boolean = state is AgentRunState.PendingFinalReview

    fun canConfirmFinalReview(state: AgentRunState, runId: String): Boolean =
        state is AgentRunState.PendingFinalReview && state.runId == runId

    fun admitsVoiceStart(state: AgentRunState, admit: Boolean): Boolean =
        admit && !finalReviewConfirmationRequired(state)
}
