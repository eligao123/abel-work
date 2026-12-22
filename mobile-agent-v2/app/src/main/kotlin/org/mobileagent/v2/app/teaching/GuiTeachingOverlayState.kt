package org.mobileagent.v2.app.teaching

/**
 * Immutable overlay/capsule state snapshot derived from [GuiTeachingRecorder], enabling live
 * step telemetry and one-tap undo inside the cross-app floating edge controls without blind recording.
 */
internal data class GuiTeachingOverlaySnapshot(
    val active: Boolean,
    val phase: GuiTeachingRecorder.Phase,
    val pillLabel: String,
    val stepCount: Int,
    val maxSteps: Int,
    val appPackage: String?,
    val canUndo: Boolean,
    val canFinish: Boolean,
    val recentSteps: List<String>,
    val blockMessage: String?,
)

internal object GuiTeachingOverlayPolicy {
    fun snapshot(
        recorder: GuiTeachingRecorder,
        recentLimit: Int = 3,
    ): GuiTeachingOverlaySnapshot {
        val status = recorder.status()
        val recent = recorder.recentStepSummaries(recentLimit)
        val active = status.phase != GuiTeachingRecorder.Phase.IDLE
        val pillLabel = when (status.phase) {
            GuiTeachingRecorder.Phase.IDLE -> ""
            GuiTeachingRecorder.Phase.RECORDING -> "● 示教 · ${status.steps} 步"
            GuiTeachingRecorder.Phase.REVIEW_READY -> "示教待保存 · ${status.steps} 步"
        }
        val canUndo = status.phase == GuiTeachingRecorder.Phase.RECORDING && status.steps > 0
        val canFinish = status.phase == GuiTeachingRecorder.Phase.RECORDING &&
            status.steps > 0 &&
            !status.appPackage.isNullOrBlank()
        return GuiTeachingOverlaySnapshot(
            active = active,
            phase = status.phase,
            pillLabel = pillLabel,
            stepCount = status.steps,
            maxSteps = GuiTeachingSafety.MAX_STEPS,
            appPackage = status.appPackage,
            canUndo = canUndo,
            canFinish = canFinish,
            recentSteps = recent,
            blockMessage = status.block?.message,
        )
    }
}
