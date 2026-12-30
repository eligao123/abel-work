package org.mobileagent.v2.app.ui.timeline

import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape

/** Inline cards, bubbles, and safety blocks in the unified timeline. */
enum class TimelineCardKind {
    USER_BUBBLE,
    AGENT_BUBBLE,
    VOICE_CALL_SUMMARY,
    TASK_CARD,
    L2_APPROVAL_CARD,
    PRICE_TABLE_CARD,
    STEERING_NOTE_CHIP,
    SOUL_DIFF_CARD,
    GATE_BLOCK_CARD,
    WEB_RESEARCH_REPORT,
    REMOTE_COMMAND_CONFIRMATION_CARD,
    WORKSTATION_PLAN_CARD,
    WORKSTATION_DELIVERY_CARD,
    VIDEO_DELIVERY_CARD,
}

/** Lifecycle of a foreground device-control task card. */
enum class TaskCardPhase(val label: String, val isTerminal: Boolean = false) {
    QUEUED("等待中"),
    RUNNING("运行中"),
    PAUSED("已暂停"),
    HANDOFF_REQUIRED("待确认"),
    AWAITING_L2("待审批"),
    COMPLETED("已完成", isTerminal = true),
    CANCELLED("已取消", isTerminal = true),
    FAILED("已失败", isTerminal = true),
    EMERGENCY_STOPPED("已停止", isTerminal = true),
}

/** Corner radii in dp, clockwise from top-start. */
data class CornerRadii(val topStart: Int, val topEnd: Int, val bottomEnd: Int, val bottomStart: Int) {
    companion object {
        fun all(r: Int) = CornerRadii(r, r, r, r)
    }
}

/** Surface role, resolved against a palette by the Android drawable factory. */
enum class CardSurface { SURFACE, SURFACE_ALT, USER_BUBBLE, TRANSPARENT }

data class CardVisualSpec(
    val surface: CardSurface,
    val semantic: MarsSemantic,
    /** 3dp leading status bar (only cards; bubbles and chips never get one). */
    val showStatusBar: Boolean,
    val showBorder: Boolean,
    val corners: CornerRadii,
    /** Slow alpha breathing on the status bar + badge (handoff / L2 only). */
    val breathing: Boolean,
    val maxWidthFraction: Float,
    /** Feedback cue to emit once when the card first enters this visual state, or null for silent. */
    val entryCue: MarsFeedbackCue?,
)

object MarsTimelineCardSpec {
    internal fun controlTitle(time: String?, phase: TaskCardPhase): String =
        listOfNotNull("控机", time, phase.label).joinToString(" · ")

    internal fun pauseAction(phase: TaskCardPhase, canControlTask: Boolean): String? {
        if (!canControlTask) return null
        return when (phase) {
            TaskCardPhase.RUNNING -> "暂停"
            TaskCardPhase.PAUSED -> "继续"
            else -> null
        }
    }

    internal fun receiptPhase(storedPhase: String?, receipt: String): TaskCardPhase =
        TaskCardPhase.entries.firstOrNull { it.isTerminal && it.name == storedPhase } ?: when {
            "HALTED_USER_KILL" in receipt || "熔断" in receipt || "已停止" in receipt -> TaskCardPhase.EMERGENCY_STOPPED
            "ENDED_BY_USER" in receipt || "CANCELLED_BY_USER" in receipt || "已取消" in receipt || "已结束任务" in receipt ->
                TaskCardPhase.CANCELLED
            "HALTED" in receipt || "失败" in receipt || "拦截" in receipt || "中止" in receipt -> TaskCardPhase.FAILED
            // Older receipts carry the terminal status in the message body.
            HumanReadableCopyMapper.hasLeadingStatusCode(receipt) -> TaskCardPhase.FAILED
            else -> TaskCardPhase.COMPLETED
        }

    /**
     * Corners are expressed in start/end terms, so the Android renderer mirrors them automatically in RTL.
     * User bubbles sit on the end edge with the tight "tail" corner bottom-end; agent bubbles mirror to bottom-start.
     */
    fun forBubble(fromUser: Boolean): CardVisualSpec {
        val r = MarsShape.BUBBLE_RADIUS_DP
        val tail = MarsShape.BUBBLE_TAIL_RADIUS_DP
        val corners = if (fromUser) CornerRadii(r, r, tail, r) else CornerRadii(r, r, r, tail)
        return CardVisualSpec(
            surface = if (fromUser) CardSurface.USER_BUBBLE else CardSurface.SURFACE,
            semantic = MarsSemantic.NEUTRAL,
            showStatusBar = false,
            showBorder = !fromUser,
            corners = corners,
            breathing = false,
            maxWidthFraction = MarsDimens.BUBBLE_MAX_WIDTH_FRACTION,
            entryCue = null,
        )
    }

    fun forTask(phase: TaskCardPhase): CardVisualSpec {
        val (semantic, breathing, cue) = when (phase) {
            TaskCardPhase.QUEUED -> Triple(MarsSemantic.NEUTRAL, false, MarsFeedbackCue.ACK_TICK)
            TaskCardPhase.RUNNING -> Triple(MarsSemantic.ACCENT, false, null)
            TaskCardPhase.PAUSED, TaskCardPhase.CANCELLED -> Triple(MarsSemantic.NEUTRAL, false, null)
            TaskCardPhase.HANDOFF_REQUIRED -> Triple(MarsSemantic.WARNING, true, MarsFeedbackCue.ATTENTION_HANDOFF)
            TaskCardPhase.AWAITING_L2 -> Triple(MarsSemantic.WARNING, true, MarsFeedbackCue.ATTENTION_HANDOFF)
            TaskCardPhase.COMPLETED -> Triple(MarsSemantic.SUCCESS, false, MarsFeedbackCue.TASK_COMPLETE)
            TaskCardPhase.FAILED -> Triple(MarsSemantic.DANGER, false, null)
            TaskCardPhase.EMERGENCY_STOPPED -> Triple(MarsSemantic.DANGER, false, MarsFeedbackCue.HARD_STOP)
        }
        return card(CardSurface.SURFACE, semantic, breathing, cue)
    }

    fun forKind(kind: TimelineCardKind): CardVisualSpec = when (kind) {
        TimelineCardKind.USER_BUBBLE -> forBubble(fromUser = true)
        TimelineCardKind.AGENT_BUBBLE -> forBubble(fromUser = false)
        TimelineCardKind.VOICE_CALL_SUMMARY -> card(CardSurface.SURFACE, MarsSemantic.ACCENT, false, null)
        TimelineCardKind.TASK_CARD -> forTask(TaskCardPhase.RUNNING)
        TimelineCardKind.L2_APPROVAL_CARD -> forTask(TaskCardPhase.AWAITING_L2)
        TimelineCardKind.PRICE_TABLE_CARD, TimelineCardKind.WEB_RESEARCH_REPORT ->
            card(CardSurface.SURFACE, MarsSemantic.SUCCESS, false, MarsFeedbackCue.TASK_COMPLETE)
        TimelineCardKind.STEERING_NOTE_CHIP -> CardVisualSpec(
            surface = CardSurface.SURFACE_ALT,
            semantic = MarsSemantic.ACCENT,
            showStatusBar = false,
            showBorder = true,
            corners = CornerRadii.all(MarsShape.CHIP_RADIUS_DP),
            breathing = false,
            maxWidthFraction = MarsDimens.BUBBLE_MAX_WIDTH_FRACTION,
            entryCue = MarsFeedbackCue.ACK_TICK,
        )
        TimelineCardKind.SOUL_DIFF_CARD -> card(CardSurface.SURFACE, MarsSemantic.ACCENT, false, null)
        TimelineCardKind.REMOTE_COMMAND_CONFIRMATION_CARD,
        TimelineCardKind.WORKSTATION_PLAN_CARD -> card(CardSurface.SURFACE, MarsSemantic.ACCENT, false, null)
        TimelineCardKind.WORKSTATION_DELIVERY_CARD,
        TimelineCardKind.VIDEO_DELIVERY_CARD ->
            card(CardSurface.SURFACE, MarsSemantic.SUCCESS, false, MarsFeedbackCue.TASK_COMPLETE)
        TimelineCardKind.GATE_BLOCK_CARD -> card(CardSurface.SURFACE, MarsSemantic.DANGER, false, MarsFeedbackCue.HARD_STOP)
    }

    private fun card(surface: CardSurface, semantic: MarsSemantic, breathing: Boolean, cue: MarsFeedbackCue?) =
        CardVisualSpec(
            surface = surface,
            semantic = semantic,
            showStatusBar = true,
            showBorder = true,
            corners = CornerRadii.all(MarsShape.CARD_RADIUS_DP),
            breathing = breathing,
            maxWidthFraction = 1f,
            entryCue = cue,
        )
}

enum class EngineStatus { READY, RUNNING, MODEL_UNCONFIGURED, EMERGENCY_HALTED }

data class StatusCapsuleSpec(val label: String, val semantic: MarsSemantic, val pulsingDot: Boolean)

object MarsStatusCapsule {
    fun spec(status: EngineStatus): StatusCapsuleSpec = when (status) {
        EngineStatus.READY -> StatusCapsuleSpec("就绪", MarsSemantic.SUCCESS, false)
        EngineStatus.RUNNING -> StatusCapsuleSpec("运行中", MarsSemantic.ACCENT, true)
        EngineStatus.MODEL_UNCONFIGURED -> StatusCapsuleSpec("未配置模型", MarsSemantic.WARNING, false)
        EngineStatus.EMERGENCY_HALTED -> StatusCapsuleSpec("已急停", MarsSemantic.DANGER, false)
    }
}
