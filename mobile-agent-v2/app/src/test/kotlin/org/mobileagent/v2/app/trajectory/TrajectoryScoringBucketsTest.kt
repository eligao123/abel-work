package org.mobileagent.v2.app.trajectory

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TrajectoryScoringBucketsTest {
    private fun record(outcome: TrajectoryOutcome = TrajectoryOutcome.PAUSED, fault: Boolean = false) =
        (TrajectorySanitizer().sanitize(RawTurnTrajectory("t", "s", 1, TrajectoryChannel.TEXT, 1, "request", "reply", outcome=outcome, toolTraceJson=if (outcome == TrajectoryOutcome.CLEAN_COMPLETION) "[]" else null, facilityFault=fault)) as TrajectorySanitizeResult.Keep).record

    @Test fun assignsAllFourBuckets() {
        assertEquals(TrajectorySampleBucket.HOLD, TrajectoryScorer.finalize(TrajectoryScorer.scoreT0(record()), emptyList()).sampleBucket)
        assertEquals(TrajectorySampleBucket.SFT_GOLD, TrajectoryScorer.finalize(TrajectoryScorer.scoreT0(record(TrajectoryOutcome.CLEAN_COMPLETION)), emptyList()).sampleBucket)
        val correction = TrajectoryFeedbackEvent("e", "t", TrajectoryFeedbackType.MANUAL_VARIANT_OVERRIDE, 2, "variant_safe")
        assertEquals(TrajectorySampleBucket.HARD_NEGATIVE_PAIR, TrajectoryScorer.finalize(TrajectoryScorer.scoreT0(record(TrajectoryOutcome.CLEAN_COMPLETION)), listOf(correction)).sampleBucket)
        assertEquals(TrajectorySampleBucket.DISCARD, TrajectoryScorer.finalize(TrajectoryScorer.scoreT0(record(fault=true)), emptyList()).sampleBucket)
    }
}
