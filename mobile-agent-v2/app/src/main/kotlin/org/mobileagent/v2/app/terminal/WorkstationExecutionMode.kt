package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.app.BackgroundReasoningMode

/**
 * Execution profile for the Mars Workstation LLM Orchestrator.
 *
 * Replaces a rigid low round-cap failure with mode-appropriate guardrails:
 * - [FAST]: skip Plan approval, 20-round soft checkpoint, 40-round safety ceiling.
 * - [STANDARD]: Plan-to-Do approval, 30-round soft checkpoint continuation, 90-round safety ceiling,
 *   model-driven subagents enabled.
 * - [DEEP]: Plan-to-Do approval, no soft checkpoint interruption, 100-round safety ceiling guarded by
 *   token budget + stall/oscillation detection + context compaction, model-driven subagents enabled.
 */
enum class WorkstationExecutionMode(
    val wireId: String,
    val labelZh: String,
    val shortDescriptionZh: String,
    val defaultRequirePlanApproval: Boolean,
    val checkpointIntervalRounds: Int?,
    val hardCapRounds: Int,
    val subagentsEnabled: Boolean,
    val autoCompactAfterMessages: Int,
) {
    FAST(
        wireId = "fast",
        labelZh = "轻量模式",
        shortDescriptionZh = "免规划直跑 · 每 20 轮软检查点",
        defaultRequirePlanApproval = false,
        checkpointIntervalRounds = 20,
        hardCapRounds = 40,
        subagentsEnabled = false,
        autoCompactAfterMessages = 20,
    ),
    STANDARD(
        wireId = "standard",
        labelZh = "标准模式",
        shortDescriptionZh = "先规划再执行 · 每 30 轮续跑确认 · 支持子代理",
        defaultRequirePlanApproval = true,
        checkpointIntervalRounds = 30,
        hardCapRounds = 90,
        subagentsEnabled = true,
        autoCompactAfterMessages = 24,
    ),
    DEEP(
        wireId = "deep",
        labelZh = "深度自主模式",
        shortDescriptionZh = "大项目长跑 · 无轮次中断(预算+停滞兜底) · 并行子代理",
        defaultRequirePlanApproval = true,
        checkpointIntervalRounds = null,
        hardCapRounds = 100,
        subagentsEnabled = true,
        autoCompactAfterMessages = 24,
    );

    companion object {
        fun fromWire(value: String?): WorkstationExecutionMode =
            entries.firstOrNull { it.wireId.equals(value?.trim(), ignoreCase = true) } ?: STANDARD
    }

    fun reasoningMode(): BackgroundReasoningMode = when (this) {
        FAST -> BackgroundReasoningMode.FAST
        STANDARD -> BackgroundReasoningMode.STANDARD
        DEEP -> BackgroundReasoningMode.DEEP
    }
}
