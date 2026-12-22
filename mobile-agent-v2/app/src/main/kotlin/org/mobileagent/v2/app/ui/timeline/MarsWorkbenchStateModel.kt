package org.mobileagent.v2.app.ui.timeline

import org.mobileagent.v2.app.TaskCapsulePhase
import org.mobileagent.v2.app.ui.edge.EdgeActivity

/**
 * Pure-Kotlin state resolvers for the unified Mika-style Mars workbench (zero Android dependencies).
 */
enum class WorkbenchInputAction {
    REJECT_EMERGENCY_STOPPED,
    STEER_ACTIVE_TASK,
    SUBMIT_NEW_OR_CHAT,
}

data class TopBarStatusInputs(
    val emergencyKilled: Boolean = false,
    val backgroundResearchCount: Int = 0,
    val priceCompareRunning: Boolean = false,
    val voiceActive: Boolean = false,
    val foregroundTaskRunning: Boolean = false,
    val modelConfigured: Boolean = true,
    val assistantGenerating: Boolean = false,
    val activeSubagentCount: Int = 0,
) {
    val isSessionActive: Boolean get() = foregroundTaskRunning || voiceActive || backgroundResearchCount > 0 ||
        assistantGenerating || activeSubagentCount > 0
}

internal data class EmergencyStopControls(
    val showComposer: Boolean,
    val composerGapDp: Int = 8,
    val showStopGeneration: Boolean = false,
)

object MarsWorkbenchStateModel {

    internal fun emergencyStopControls(inputs: TopBarStatusInputs): EmergencyStopControls {
        val activeControl = !inputs.emergencyKilled && (
            inputs.foregroundTaskRunning || inputs.voiceActive ||
                inputs.backgroundResearchCount > 0 || inputs.activeSubagentCount > 0
            )
        return EmergencyStopControls(
            showComposer = activeControl,
            showStopGeneration = !inputs.emergencyKilled && !activeControl && inputs.assistantGenerating,
        )
    }

    fun resolveEngineStatus(inputs: TopBarStatusInputs): EngineStatus = when {
        inputs.emergencyKilled -> EngineStatus.EMERGENCY_HALTED
        inputs.isSessionActive || inputs.priceCompareRunning -> EngineStatus.RUNNING
        !inputs.modelConfigured -> EngineStatus.MODEL_UNCONFIGURED
        else -> EngineStatus.READY
    }

    /**
     * Routes text submitted from [MarsDualModeComposerView]:
     * - Killed -> reject fail-closed;
     * - Active foreground device task -> route to [TaskSteeringInbox] without interrupting the task;
     * - Idle -> submit to workbench router / new foreground task.
     */
    fun routeComposerText(emergencyKilled: Boolean, foregroundTaskRunning: Boolean): WorkbenchInputAction = when {
        emergencyKilled -> WorkbenchInputAction.REJECT_EMERGENCY_STOPPED
        foregroundTaskRunning -> WorkbenchInputAction.STEER_ACTIVE_TASK
        else -> WorkbenchInputAction.SUBMIT_NEW_OR_CHAT
    }

    /** Maps task capsule phase + voice state to the One UI edge handle's breathing/color state. */
    fun resolveEdgeActivity(
        phase: TaskCapsulePhase,
        voiceActive: Boolean,
        emergencyKilled: Boolean,
    ): EdgeActivity {
        if (emergencyKilled || phase == TaskCapsulePhase.Halted) return EdgeActivity.HALTED
        return when (phase) {
            is TaskCapsulePhase.AwaitingApproval,
            is TaskCapsulePhase.AwaitingUser,
            is TaskCapsulePhase.Paused,
            -> EdgeActivity.ATTENTION
            is TaskCapsulePhase.Capturing,
            is TaskCapsulePhase.Launching,
            is TaskCapsulePhase.SlowBrain,
            is TaskCapsulePhase.Executing,
            -> EdgeActivity.RUNNING
            TaskCapsulePhase.Idle,
            is TaskCapsulePhase.Finished,
            -> if (voiceActive) EdgeActivity.VOICE_LIVE else EdgeActivity.IDLE
            TaskCapsulePhase.Halted -> EdgeActivity.HALTED
        }
    }
}
