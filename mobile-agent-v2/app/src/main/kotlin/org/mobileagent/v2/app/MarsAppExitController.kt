package org.mobileagent.v2.app

/**
 * Pure-Kotlin teardown coordinator for the explicit "完全退出 Mars" action.
 *
 * Ensures running foreground/background tasks, WakeLocks, PTY sessions, foreground services
 * (including `START_STICKY` services), notifications, and optional accessibility service binding
 * are cleanly shut down in deterministic order before removing the task and killing the process.
 */
object MarsAppExitController {
    data class AppExitHooks(
        val cancelForegroundTasks: () -> Unit,
        val shutdownWorkstation: () -> Unit,
        val stopVoiceAndMeeting: () -> Unit,
        val stopBackgroundSubsystems: () -> Unit,
        val clearEphemeralSessionState: () -> Unit,
        val stopForegroundServicesAndNotifications: () -> Unit,
        val disableAccessibilitySelf: () -> Unit,
        val finishActivitiesAndRemoveTask: () -> Unit,
        val scheduleProcessTermination: (delayMs: Long, action: () -> Unit) -> Unit,
        val terminateProcess: () -> Unit,
    )

    fun performFullExit(
        hooks: AppExitHooks,
        disableAccessibility: Boolean,
        terminationDelayMs: Long = DEFAULT_TERMINATION_DELAY_MS,
    ) {
        runCatching { hooks.cancelForegroundTasks() }
        runCatching { hooks.shutdownWorkstation() }
        runCatching { hooks.stopVoiceAndMeeting() }
        runCatching { hooks.stopBackgroundSubsystems() }
        runCatching { hooks.clearEphemeralSessionState() }
        runCatching { hooks.stopForegroundServicesAndNotifications() }
        if (disableAccessibility) {
            runCatching { hooks.disableAccessibilitySelf() }
        }
        runCatching { hooks.finishActivitiesAndRemoveTask() }
        runCatching {
            hooks.scheduleProcessTermination(terminationDelayMs.coerceAtLeast(0L)) {
                runCatching { hooks.terminateProcess() }
            }
        }.onFailure {
            runCatching { hooks.terminateProcess() }
        }
    }

    const val DEFAULT_TERMINATION_DELAY_MS: Long = 180L
}
