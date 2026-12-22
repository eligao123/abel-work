package org.mobileagent.v2.app.progress

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.progress.TaskProgressTracker.EtaRange
import org.mobileagent.v2.app.progress.TaskProgressTracker.Phase
import org.mobileagent.v2.app.progress.TaskProgressTracker.Template

class TaskProgressTrackerTest {
    private val clock = TestClock()
    private val tracker = TaskProgressTracker(Template.FOOD_ORDER, clock::read)

    @Test
    fun eachBuiltInProvidesAShortLocalPlan() {
        val plans = Template.entries.map { TaskProgressTracker(it, clock::read).snapshot().milestones }

        assertEquals(3, plans.distinct().size)
        assertTrue(plans.all { it.size in 3..5 && it.all(String::isNotBlank) })
        assertTrue(plans[0].any { it.contains("餐品") })
        assertTrue(plans[1].any { it.contains("检索") })
        assertTrue(plans[2].any { it.contains("设备") })
    }

    @Test
    fun acceptsAThreeToFiveMilestonePlan() {
        assertThrows(IllegalArgumentException::class.java) {
            TaskProgressTracker(listOf("一", "二"), clock::read)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TaskProgressTracker(List(6) { "阶段" }, clock::read)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TaskProgressTracker(listOf("一", " ", "三"), clock::read)
        }
        assertEquals(5, TaskProgressTracker(List(5) { "步骤 $it" }, clock::read).snapshot().milestones.size)
    }

    @Test
    fun startsAtZeroWithAnInitialEtaAndNoMeasuredSample() {
        val state = tracker.snapshot()

        assertEquals(Phase.RUNNING, state.phase)
        assertEquals("确认餐品需求", state.currentMilestone)
        assertEquals(0, state.progressPercent)
        assertEquals(0L, state.activeElapsedMillis)
        assertNull(state.emaMilestoneMillis)
        assertEquals("约 32–52 秒", state.etaText)
    }

    @Test
    fun measuresEachCompletedMilestoneAndSmoothsTheEta() {
        clock.advance(10_000)
        val first = tracker.completeMilestone(1)
        clock.advance(20_000)
        val second = tracker.completeMilestone(2)

        assertEquals(10_000.0, first.emaMilestoneMillis)
        assertEquals(14_000.0, second.emaMilestoneMillis)
        assertEquals(30_000L, second.activeElapsedMillis)
        assertEquals(0L, second.currentMilestoneElapsedMillis)
        assertEquals(25, first.progressPercent)
        assertEquals(50, second.progressPercent)
        assertEquals(EtaRange(22, 37), second.eta)
    }

    @Test
    fun ongoingActiveTimeReducesTheCurrentMilestoneEstimate() {
        clock.advance(12_000)
        val baseline = tracker.completeMilestone(1)
        clock.advance(4_000)
        val active = tracker.snapshot()

        assertEquals(4_000L, active.currentMilestoneElapsedMillis)
        assertEquals(16_000L, active.activeElapsedMillis)
        assertEquals(12_000.0, active.emaMilestoneMillis)
        assertEquals(baseline.progressPercent, active.progressPercent)
        assertTrue(active.eta!!.upperSeconds < baseline.eta!!.upperSeconds)
    }

    @Test
    fun freezesEtaAndTimingDuringEachWaitingPhase() {
        clock.advance(2_000)
        for (waiting in listOf(Phase.ASK_USER, Phase.PAUSED_BY_USER, Phase.WAITING_L2)) {
            val paused = tracker.pause(waiting)
            clock.advance(120_000)
            assertEquals(waiting, paused.phase)
            assertEquals(paused, tracker.snapshot())
            assertEquals(paused, tracker.completeMilestone(1))
            assertEquals(2_000L, tracker.resume().currentMilestoneElapsedMillis)
        }
        clock.advance(3_000)
        val first = tracker.completeMilestone(1)
        assertEquals(5_000L, first.activeElapsedMillis)
        assertEquals(5_000.0, first.emaMilestoneMillis)
    }

    @Test
    fun changingAWaitReasonAndRepeatedPauseOrResumeDoNotDoubleCount() {
        clock.advance(4_000)
        tracker.pause(Phase.ASK_USER)
        clock.advance(3_000)
        tracker.pause(Phase.ASK_USER)
        clock.advance(8_000)
        assertEquals(4_000L, tracker.pause(Phase.WAITING_L2).activeElapsedMillis)
        clock.advance(77_000)
        tracker.resume()
        clock.advance(2_000)
        assertEquals(6_000L, tracker.resume().activeElapsedMillis)
        clock.advance(1_000)
        assertEquals(7_000L, tracker.completeMilestone(1).activeElapsedMillis)
    }

    @Test
    fun onlyTheActiveMilestoneCanBeCompletedOnce() {
        clock.advance(5_000)
        assertEquals(0, tracker.completeMilestone(0).completedMilestones)
        assertEquals(0, tracker.completeMilestone(2).completedMilestones)
        val first = tracker.completeMilestone(1)
        assertEquals(first, tracker.completeMilestone(1))
        assertEquals(first, tracker.completeMilestone(10))
        assertThrows(IllegalArgumentException::class.java) { tracker.pause(Phase.RUNNING) }
        assertThrows(IllegalArgumentException::class.java) { tracker.pause(Phase.COMPLETED) }
    }

    @Test
    fun reachesAStableOneHundredPercentAndClearsTheRemainingTime() {
        repeat(3) { index ->
            clock.advance(1_000L)
            tracker.completeMilestone(index + 1)
        }
        assertEquals(75, tracker.snapshot().progressPercent)
        clock.advance(2_000L)
        val completed = tracker.completeMilestone(4)

        assertEquals(100, completed.progressPercent)
        assertEquals(Phase.COMPLETED, completed.phase)
        assertEquals(5_000L, completed.activeElapsedMillis)
        assertNull(completed.eta)
        assertNull(completed.currentMilestone)
        assertEquals("已完成", completed.etaText)
        clock.advance(50_000L)
        assertEquals(completed, tracker.pause(Phase.WAITING_L2))
        assertEquals(completed, tracker.resume())
        assertEquals(completed, tracker.completeMilestone(5))
    }

    @Test
    fun snapshotsAndTheOriginalPlanCannotBeChangedByTheCaller() {
        val original = mutableListOf(" 一 ", "二", "三")
        val custom = TaskProgressTracker(original, clock::read)
        val initial = custom.snapshot()
        original[0] = "四"
        clock.advance(1_234)
        val updated = custom.completeMilestone(1)

        assertEquals(listOf("一", "二", "三"), updated.milestones)
        assertEquals(0, initial.completedMilestones)
        assertEquals(0L, initial.activeElapsedMillis)
        assertNotEquals(initial, updated)
        assertThrows(UnsupportedOperationException::class.java) { (initial.milestones as MutableList).clear() }
    }

    @Test
    fun remainingTimeRangeStaysPositiveForOverrunAndInstantMilestones() {
        tracker.completeMilestone(1)
        tracker.completeMilestone(2)
        tracker.completeMilestone(3)
        clock.advance(10_000_000)
        val range = requireNotNull(tracker.snapshot().eta)

        assertEquals(75, tracker.snapshot().progressPercent)
        assertTrue(range.lowerSeconds > 0 && range.upperSeconds > range.lowerSeconds)
    }

    private class TestClock {
        private var millis = 1_000L
        fun read(): Long = millis
        fun advance(delta: Long) { millis += delta }
    }
}
