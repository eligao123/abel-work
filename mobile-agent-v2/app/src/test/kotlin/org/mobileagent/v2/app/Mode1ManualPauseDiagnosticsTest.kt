package org.mobileagent.v2.app

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Mode1ManualPauseDiagnosticsTest {
    @AfterEach
    fun clearDiagnostics() {
        MarsDiagLog.clearBufferForTesting()
    }

    @Test
    fun manualPauseDiagnosticsCoverEveryTriggerWithoutPackageOrUserContent() {
        val cases = listOf(
            Mode1PauseTrigger.OUTSIDE_TOUCH to Mode1PausePackageCategory.TARGET,
            Mode1PauseTrigger.TOUCH_INTERACTION to Mode1PausePackageCategory.TARGET,
            Mode1PauseTrigger.VIEW_CLICK to Mode1PausePackageCategory.TARGET,
            Mode1PauseTrigger.FOREGROUND_SWITCH to Mode1PausePackageCategory.EXTERNAL,
            Mode1PauseTrigger.EXPLICIT to Mode1PausePackageCategory.MARS,
        )

        cases.forEach { (trigger, category) ->
            MarsDiagLog.clearBufferForTesting()
            val run = run()
            when (trigger) {
                Mode1PauseTrigger.OUTSIDE_TOUCH,
                Mode1PauseTrigger.TOUCH_INTERACTION,
                Mode1PauseTrigger.VIEW_CLICK -> run.touch(false, trigger, "target.app")
                Mode1PauseTrigger.FOREGROUND_SWITCH -> run.foreground("other.app", 2_000L)
                Mode1PauseTrigger.EXPLICIT -> run.pause()
            }

            val entry = MarsDiagLog.recentEntries().single()
            assertEquals("MANUAL_PAUSE", entry.event)
            assertTrue(entry.message.contains("trigger=${trigger.name}"))
            assertTrue(entry.message.contains("packageCategory=${category.wireName}"))
            assertFalse(entry.message.contains("target.app"))
            assertFalse(entry.message.contains("other.app"))
            assertFalse(entry.message.contains("用户"))
        }
    }

    @Test
    fun systemPackageCategoryIsRecordedForUnexpectedSystemForeground() {
        val run = run()
        run.foreground("android.systemui", 2_000L)

        val entry = MarsDiagLog.recentEntries().single()
        assertEquals("MANUAL_PAUSE", entry.event)
        assertTrue(entry.message.contains("trigger=FOREGROUND_SWITCH"))
        assertTrue(entry.message.contains("packageCategory=system"))
    }

    @Test
    fun navigationWindowSuppressesOwnPackageGapUntilItExpiresWithoutChangingTheStateMachine() {
        val run = Mode1UserPause("task", "mars.app", emptySet(), initialTarget = null).apply {
            activate(100L)
        }
        assertTrue(run.submit(0L, 100L, navigation = true, pkg = "target.app") { true })

        run.foreground("mars.app", 100L + Mode1UserPause.NAVIGATION_MILLIS - 1L)
        assertEquals(Mode1UserPause.State.RUNNING, run.snapshot.state)
        assertNull(run.snapshot.foreground)

        run.foreground("mars.app", 100L + Mode1UserPause.NAVIGATION_MILLIS + 1L)
        assertEquals(Mode1UserPause.State.RUNNING, run.snapshot.state)
        assertEquals("mars.app", run.snapshot.foreground)
    }

    private fun run() = Mode1UserPause(
        taskId = "task",
        ownPackage = "mars.app",
        homePackages = setOf("home.app"),
        initialTarget = "target.app",
    ).apply {
        activate(0L)
        foreground("target.app", 0L)
    }
}
