package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.hypot
import kotlin.random.Random

class HumanizedGesturePlannerTest {
    private val planner = HumanizedGesturePlanner(100, 80, Random(7))

    @Test
    fun `tap and long press remain in viewport and have nonzero duration`() {
        val tap = planner.planTap(-20, 200)
        val longPress = planner.planLongPress(150, -20)
        assertTrue(tap.durationMillis in 55L..120L)
        assertTrue(longPress.durationMillis >= 535L)
        for (path in listOf(tap, longPress)) {
            assertTrue(path.durationMillis > 0)
            assertTrue(path.points.all { it.x in 0f..99f && it.y in 0f..79f })
        }
    }

    @Test
    fun `swipe has bounded multi point nonlinear trajectory`() {
        val path = planner.planSwipe(0, 0, 99, 79)
        assertTrue(path.durationMillis in 240L..420L)
        assertTrue(path.points.size >= 7)
        assertTrue(path.points.all { it.x in 0f..99f && it.y in 0f..79f })
        assertTrue(path.points.zipWithNext().all { (a, b) -> b.timeMillis > a.timeMillis })
        val linearMidY = 79f / 2f
        assertTrue(kotlin.math.abs(path.points[path.points.size / 2].y - linearMidY) > 0.01f)
    }

    @Test
    fun `swipe starts and ends slower than its midpoint`() {
        val path = planner.planSwipe(5, 10, 94, 70)
        val speeds = path.points.zipWithNext { start, end ->
            hypot((end.x - start.x).toDouble(), (end.y - start.y).toDouble()) /
                (end.timeMillis - start.timeMillis)
        }
        assertTrue(speeds.first() < speeds[speeds.size / 2])
        assertTrue(speeds.last() < speeds[speeds.size / 2])
    }

    @Test
    fun `swipe duration increases with distance and caps at 550 milliseconds`() {
        val planner = HumanizedGesturePlanner(1080, 2400, Random(7))
        assertEquals(350L, planner.planSwipe(540, 2040, 540, 2039).durationMillis)
        assertEquals(450L, planner.planSwipe(540, 2040, 540, 1240).durationMillis)
        assertEquals(550L, planner.planSwipe(540, 2040, 540, 440).durationMillis)
        assertEquals(550L, planner.planSwipe(540, 2040, 540, 420).durationMillis)
    }

    @Test
    fun `long press exceeds the configured system timeout`() {
        val path = HumanizedGesturePlanner(100, 80, Random(7), longPressTimeoutMillis = 1_000)
            .planLongPress(30, 30)
        assertTrue(path.durationMillis > 1_000L)
    }
}
