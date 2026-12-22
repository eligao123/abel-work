package org.mobileagent.v2.app.trajectory

import org.mobileagent.v2.app.variant.ModelRoleSlot

 enum class TrajectoryChannel { TEXT, VOICE, EDGE_SCREEN }
enum class TrajectoryOutcome { CLEAN_COMPLETION, PAUSED, TIMEOUT, PROTOCOL_ERROR, NODE_UNREACHABLE, CANCELLED }
enum class TrajectoryEvalState { PENDING_T1, FINALIZED }
enum class TrajectorySampleBucket { SFT_GOLD, HARD_NEGATIVE_PAIR, HOLD, DISCARD }
enum class TrajectoryFeedbackType { MANUAL_VARIANT_OVERRIDE, REPHRASE_RETRY, EXPLICIT_CORRECTION, EMERGENCY_STOP, L2_APPROVED, L2_REJECTED, COPY_OR_HANDOFF, PROMOTION_CONFIRMED }

data class TrajectoryWorkerDispatch(
    val roleId: String,
    val tier: String,
    val requestedWorkerAlias: String? = null,
    val effectiveWorkerAlias: String? = null,
    val requestedReasoningEffort: String? = null,
    val effectiveReasoningEffort: String? = null,
    val status: String,
    val latencyMs: Long = 0L,
)

data class RawTurnTrajectory(
    val turnId: String, val sessionId: String, val sequence: Long,
    val channel: TrajectoryChannel, val createdAtMs: Long,
    val userInput: String, val assistantReply: String,
    val outcome: TrajectoryOutcome = TrajectoryOutcome.CLEAN_COMPLETION,
    val screenJsx: String? = null, val toolTraceJson: String? = null,
    val compactIrJson: String? = null, val modelSlot: ModelRoleSlot = ModelRoleSlot.DEFAULT_CHAT,
    val secureWindowTouched: Boolean = false, val containsPasswordField: Boolean = false,
    val toolCalls: Boolean = false, val dispatchDegraded: Boolean = false,
    val facilityFault: Boolean = false,
    val requestedWorkerAlias: String? = null, val effectiveWorkerAlias: String? = null,
    val requestedReasoningEffort: String? = null, val reasoningEffort: String? = null,
    val dispatchClamped: Boolean = false, val workerDispatches: List<TrajectoryWorkerDispatch> = emptyList(),
)

data class SanitizedTrajectoryRecord(
    val turnId: String, val sessionId: String, val sequence: Long,
    val channel: TrajectoryChannel, val createdAtMs: Long,
    val userInput: String, val assistantReply: String,
    val outcome: TrajectoryOutcome = TrajectoryOutcome.CLEAN_COMPLETION,
    val screenJsx: String? = null, val toolTraceJson: String? = null,
    val compactIrJson: String? = null, val modelSlot: ModelRoleSlot = ModelRoleSlot.DEFAULT_CHAT,
    val redactionFlags: Set<String> = emptySet(), val taintFlagged: Boolean = false,
    val qualityScore: Int = 50, val evalState: TrajectoryEvalState = TrajectoryEvalState.PENDING_T1,
    val sampleBucket: TrajectorySampleBucket = TrajectorySampleBucket.HOLD,
    val facilityFault: Boolean = false, val correctedVariantId: String? = null,
    val requestedWorkerAlias: String? = null, val effectiveWorkerAlias: String? = null,
    val requestedReasoningEffort: String? = null, val reasoningEffort: String? = null,
    val dispatchClamped: Boolean = false, val workerDispatches: List<TrajectoryWorkerDispatch> = emptyList(),
    val workerDispatchJson: String = "[]", val exportedBatchId: String? = null,
) {
    val dispatchWasClamped: Boolean get() = dispatchClamped ||
        (requestedWorkerAlias != null && requestedWorkerAlias != effectiveWorkerAlias) ||
        (requestedReasoningEffort != null && requestedReasoningEffort != reasoningEffort)
}

data class TrajectoryFeedbackEvent(val eventId: String, val turnId: String, val type: TrajectoryFeedbackType, val createdAtMs: Long, val correctedVariantId: String? = null)
data class TrajectoryExportBatch(val batchId: String, val createdAtMs: Long, val rowCount: Int, val sha256: String, val jsonl: String)
data class TrajectoryExportPreview(val count: Int, val fromMs: Long?, val toMs: Long?, val bucketCounts: Map<TrajectorySampleBucket, Int>, val redactionCounts: Map<String, Int>, val samples: List<String>)
data class TrajectoryRetentionPolicy(val maxRecords: Int = 5_000, val discardRetentionMs: Long = 7L * 24 * 60 * 60 * 1000, val exportedRetentionMs: Long = 30L * 24 * 60 * 60 * 1000)

sealed interface TrajectorySanitizeResult { data class Keep(val record: SanitizedTrajectoryRecord) : TrajectorySanitizeResult; data class Drop(val reason: String) : TrajectorySanitizeResult }

interface TrajectoryRecorder { fun record(turn: RawTurnTrajectory, runtimeSecrets: List<String> = emptyList()) }
fun interface TrajectoryFeedbackSink { fun submit(event: TrajectoryFeedbackEvent) }
