package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MarsAppExitControllerTest {

    @Test
    fun performFullExitRunsOrderedTeardownWithoutDisablingAccessibilityByDefault() {
        val events = mutableListOf<String>()
        var scheduledDelay: Long? = null

        val hooks = MarsAppExitController.AppExitHooks(
            cancelForegroundTasks = { events += "tasks" },
            shutdownWorkstation = { events += "workstation" },
            stopVoiceAndMeeting = { events += "voice" },
            stopBackgroundSubsystems = { events += "subsystems" },
            clearEphemeralSessionState = { events += "session_state" },
            stopForegroundServicesAndNotifications = { events += "services" },
            disableAccessibilitySelf = { events += "disable_a11y" },
            finishActivitiesAndRemoveTask = { events += "finish_task" },
            scheduleProcessTermination = { delayMs, action ->
                scheduledDelay = delayMs
                events += "schedule_kill"
                action()
            },
            terminateProcess = { events += "kill" },
        )

        MarsAppExitController.performFullExit(hooks, disableAccessibility = false, terminationDelayMs = 150L)

        assertEquals(150L, scheduledDelay)
        assertFalse("disable_a11y" in events)
        assertEquals(
            listOf("tasks", "workstation", "voice", "subsystems", "session_state", "services", "finish_task", "schedule_kill", "kill"),
            events,
        )
    }

    @Test
    fun performFullExitDisablesAccessibilityWhenRequestedAndSurvivesHookExceptions() {
        val events = mutableListOf<String>()
        val hooks = MarsAppExitController.AppExitHooks(
            cancelForegroundTasks = { error("boom in foreground task") },
            shutdownWorkstation = { events += "workstation" },
            stopVoiceAndMeeting = { error("boom in voice") },
            stopBackgroundSubsystems = { events += "subsystems" },
            clearEphemeralSessionState = { events += "session_state" },
            stopForegroundServicesAndNotifications = { events += "services" },
            disableAccessibilitySelf = { events += "disable_a11y" },
            finishActivitiesAndRemoveTask = { events += "finish_task" },
            scheduleProcessTermination = { _, action -> action() },
            terminateProcess = { events += "kill" },
        )

        MarsAppExitController.performFullExit(hooks, disableAccessibility = true)

        assertTrue("disable_a11y" in events)
        assertTrue("services" in events)
        assertTrue("finish_task" in events)
        assertEquals("kill", events.last())
    }
}
