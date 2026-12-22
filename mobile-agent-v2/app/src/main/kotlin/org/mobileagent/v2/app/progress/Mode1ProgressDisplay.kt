package org.mobileagent.v2.app.progress

import org.mobileagent.v2.app.ui.timeline.TaskCardPhase
import org.mobileagent.v2.app.ui.timeline.TraceLabel
import org.mobileagent.v2.spi.ActionKind

internal fun TaskProgressTracker.Snapshot.statusText(): String = listOfNotNull(
    currentMilestone,
    when (phase) {
        TaskProgressTracker.Phase.ASK_USER -> "等待回复"
        TaskProgressTracker.Phase.PAUSED_BY_USER -> "已暂停"
        TaskProgressTracker.Phase.WAITING_L2 -> "等待审批"
        else -> null
    },
    etaText,
).joinToString(" · ")

internal fun ActionKind.traceActionLabel(): TraceLabel = when (this) {
    ActionKind.TAP, ActionKind.LONG_PRESS -> TraceLabel.TAP
    ActionKind.SWIPE -> TraceLabel.SWIPE
    ActionKind.TYPE_TEXT -> TraceLabel.INPUT
    ActionKind.BACK -> TraceLabel.BACK
    ActionKind.LAUNCH_APP -> TraceLabel.LAUNCH
    else -> TraceLabel.ACTION
}

internal fun TaskCardPhase.traceTerminalLabel(): TraceLabel = when (this) {
    TaskCardPhase.COMPLETED -> TraceLabel.COMPLETED
    TaskCardPhase.CANCELLED -> TraceLabel.CANCELLED
    TaskCardPhase.EMERGENCY_STOPPED -> TraceLabel.STOPPED
    else -> TraceLabel.FAILED
}
