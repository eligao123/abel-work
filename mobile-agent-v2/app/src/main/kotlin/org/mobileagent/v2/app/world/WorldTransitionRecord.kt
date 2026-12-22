package org.mobileagent.v2.app.world

import java.util.UUID

data class TaskPlanSlice(
    val planGoalSummary: String? = null,
    val activeStepIndex: Int? = null,
    val activeStepTitle: String? = null,
    val activeStepStatus: String? = null,
    val activeTargetApp: String? = null,
    val completedSteps: Int = 0,
    val totalSteps: Int = 0,
    val recoveryCount: Int = 0,
    val lastRecoveryReason: String? = null,
)

data class WorldTransitionRecord(
    val sessionId: String,
    val taskId: String,
    val stepIndex: Int,
    val recordedAtMs: Long,
    val monotonicNanos: Long,
    val outcomeCode: String,
    val seq: Long = 0,
    val entryId: String = UUID.randomUUID().toString(),
    val contentHash: String = "",
    val prevEntryHash: String = "",
    val taskPlan: TaskPlanSlice = TaskPlanSlice(),
    val beforePackage: String? = null,
    val beforeSurfaceFingerprint: String? = null,
    val beforeNodeCount: Int? = null,
    val beforeRawBytes: Int? = null,
    val beforeDehydratedBytes: Int? = null,
    val beforeUiSummary: String? = null,
    val actionId: String? = null,
    val actionKind: String? = null,
    val actionTargetSummary: String? = null,
    val gate1Status: String = "NOT_RUN",
    val gate2Status: String? = null,
    val riskLevel: String? = null,
    val promptTokens: Long? = null,
    val completionTokens: Long? = null,
    val afterPackage: String? = null,
    val afterSurfaceFingerprint: String? = null,
    val afterNodeCount: Int? = null,
    val afterUiSummary: String? = null,
    val surfaceChanged: Boolean = false,
    val packageChanged: Boolean = false,
    val transitionDeltaSummary: String = "",
    val tainted: Boolean = false,
)

data class ChainVerificationResult(
    val valid: Boolean,
    val verifiedCount: Long,
    val damagedSeq: Long? = null,
    val reason: String? = null,
)
