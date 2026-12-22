package org.mobileagent.v2.app.trajectory

/**
 * Remembers the most recent recorded turn so late feedback (emergency stop, L2, copy/handoff) can be attached to it.
 *
 * Feedback is only attributable while the turn is still inside the T1 window; a stale mark would otherwise
 * penalise (or reward) an unrelated earlier turn when the current turn never reached the recorder.
 */
class TrajectoryLatestTurnTracker(
    private val clock: () -> Long = System::currentTimeMillis,
    private val windowMs: Long = TrajectoryScorer.T1_WINDOW_MS,
) {
    private data class Mark(val turnId: String, val atMs: Long)

    @Volatile private var mark: Mark? = null

    fun mark(turnId: String) {
        mark = Mark(turnId, clock())
    }

    /** Latest turn id, or null when none exists or it is older than the T1 window. */
    fun latestFresh(): String? {
        val current = mark ?: return null
        val age = clock() - current.atMs
        return current.turnId.takeIf { age in 0..windowMs }
    }

    fun clear() {
        mark = null
    }
}
