package org.mobileagent.v2.app.trajectory

object TrajectoryScorer {
    const val T1_WINDOW_MS = 120_000L
    fun scoreT0(record: SanitizedTrajectoryRecord): SanitizedTrajectoryRecord {
        var score = 50
        when (record.outcome) {
            TrajectoryOutcome.CLEAN_COMPLETION -> score += 20
            TrajectoryOutcome.PROTOCOL_ERROR -> score -= 35
            TrajectoryOutcome.TIMEOUT, TrajectoryOutcome.NODE_UNREACHABLE, TrajectoryOutcome.CANCELLED -> score = 0
            else -> Unit
        }
        if (record.toolTraceJson != null && record.outcome == TrajectoryOutcome.CLEAN_COMPLETION && !record.dispatchClamped) score += 10
        if (record.taintFlagged) score = 0
        return record.copy(qualityScore = score.coerceIn(0, 100), evalState = TrajectoryEvalState.PENDING_T1, sampleBucket = bucket(record, score, emptyList()))
    }
    fun finalize(record: SanitizedTrajectoryRecord, events: List<TrajectoryFeedbackEvent>): SanitizedTrajectoryRecord {
        var score = record.qualityScore
        var corrected = record.correctedVariantId
        events.forEach { event -> when (event.type) {
            TrajectoryFeedbackType.L2_APPROVED, TrajectoryFeedbackType.COPY_OR_HANDOFF -> score += 15
            TrajectoryFeedbackType.PROMOTION_CONFIRMED -> score += 10
            TrajectoryFeedbackType.MANUAL_VARIANT_OVERRIDE -> { score -= 25; corrected = event.correctedVariantId ?: corrected }
            TrajectoryFeedbackType.REPHRASE_RETRY, TrajectoryFeedbackType.EXPLICIT_CORRECTION -> score -= 30
            TrajectoryFeedbackType.L2_REJECTED, TrajectoryFeedbackType.EMERGENCY_STOP -> score -= 40
        } }
        score = if (record.taintFlagged) 0 else score.coerceIn(0, 100)
        return record.copy(qualityScore = score, correctedVariantId = corrected, evalState = TrajectoryEvalState.FINALIZED, sampleBucket = bucket(record.copy(correctedVariantId = corrected, evalState = TrajectoryEvalState.FINALIZED), score, events))
    }
    private fun bucket(record: SanitizedTrajectoryRecord, score: Int, events: List<TrajectoryFeedbackEvent>): TrajectorySampleBucket = when {
        record.taintFlagged || score < 45 || record.facilityFault || record.outcome in setOf(TrajectoryOutcome.TIMEOUT, TrajectoryOutcome.NODE_UNREACHABLE, TrajectoryOutcome.CANCELLED) -> TrajectorySampleBucket.DISCARD
        record.correctedVariantId != null || events.any { it.type == TrajectoryFeedbackType.MANUAL_VARIANT_OVERRIDE || it.type == TrajectoryFeedbackType.EXPLICIT_CORRECTION || it.type == TrajectoryFeedbackType.REPHRASE_RETRY } -> TrajectorySampleBucket.HARD_NEGATIVE_PAIR
        record.evalState == TrajectoryEvalState.FINALIZED && events.none { it.type in setOf(TrajectoryFeedbackType.L2_REJECTED, TrajectoryFeedbackType.EMERGENCY_STOP, TrajectoryFeedbackType.EXPLICIT_CORRECTION, TrajectoryFeedbackType.REPHRASE_RETRY) } && score >= 75 -> TrajectorySampleBucket.SFT_GOLD
        else -> TrajectorySampleBucket.HOLD
    }
}
