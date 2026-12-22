package org.mobileagent.v2.app.runtime

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import org.mobileagent.v2.app.EmergencyStopForegroundService
import org.mobileagent.v2.app.MarsAppExitController
import org.mobileagent.v2.app.RecoveryLatchCoordinator
import org.mobileagent.v2.app.voice.VoiceSessionForegroundService

/**
 * Coordinates runtime startup recovery, background channel entry points, package-change
 * observation, and deterministic shutdown for explicit app exit.
 *
 * Recovery is delegated to the single [RecoveryLatchCoordinator] implementation so rejected
 * submissions, failures, timeouts, and interrupts can never leave waiters hung.
 */
internal class RuntimeLifecycleCoordinator(
    private val executorOwner: RuntimeExecutorOwner,
    private val elderCare: () -> Boolean = { false },
    private val recoveryWork: () -> Unit = {},
    private val afterRecoveryWork: () -> Unit = {},
    private val appContext: Context? = null,
    private val onPackageChanged: (String) -> Unit = {},
    private val exitHooks: ExitHooks = ExitHooks(),
) {
    data class ExitHooks(
        val cancelForegroundTasks: () -> Unit = {},
        val shutdownWorkstation: () -> Unit = {},
        val stopVoiceAndMeeting: () -> Unit = {},
        val stopBackgroundSubsystems: () -> Unit = {},
        val clearEphemeralSessionState: () -> Unit = {},
        val disableAccessibilitySelf: () -> Unit = {},
        val scheduleOnMain: (delayMs: Long, action: () -> Unit) -> Unit = { _, action -> action() },
    )

    private val recoveryLatch = RecoveryLatchCoordinator()
    private val exitStarted = AtomicBoolean(false)

    fun ensureInitializedAsync() {
        recoveryLatch.start(
            beforeSubmit = { registerPackageChangeReceiverSafely() },
            submit = { backgroundWork -> runIo(backgroundWork) },
        ) {
            try {
                runCatching { recoveryWork() }
            } finally {
                // Preserve the original handoff point: waiters are released after durable recovery
                // but before the metadata-only FastBrain bootstrap begins.
                recoveryLatch.markCompleted()
            }
            runCatching { afterRecoveryWork() }
        }
    }

    private fun registerPackageChangeReceiverSafely() {
        val context = appContext ?: return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val pkg = intent?.data?.schemeSpecificPart?.trim()?.takeIf { it.isNotEmpty() } ?: return
                    runIo {
                        runCatching { onPackageChanged(pkg) }
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
        }
    }

    fun awaitRecovered(timeoutMillis: Long = 10_000L) {
        ensureInitializedAsync()
        recoveryLatch.await(timeoutMillis)
    }

    fun runIo(task: () -> Unit) {
        executorOwner.executors.uiDbExecutor.execute(task)
    }

    fun runQuantIo(task: () -> Unit) {
        executorOwner.executors.quantExecutor.execute(task)
    }

    fun runChatIo(task: () -> Unit) {
        executorOwner.chatIoExecutor.execute(task)
    }

    fun runVoiceIo(task: () -> Unit) {
        executorOwner.voiceExecutor.execute(task)
    }

    fun runAfterVoiceToolReceipt(task: Runnable) {
        val executor: Executor = if (elderCare()) executorOwner.voiceToolExecutor else executorOwner.voiceExecutor
        executor.execute(task)
    }

    fun runModelIo(task: () -> Unit) {
        executorOwner.modelIoExecutor.execute(task)
    }

    fun shutdownAllForAppExit(
        context: Context?,
        disableAccessibility: Boolean,
        finishTask: () -> Unit,
        terminateProcess: () -> Unit,
    ) {
        if (!exitStarted.compareAndSet(false, true)) return
        val hooks = MarsAppExitController.AppExitHooks(
            cancelForegroundTasks = exitHooks.cancelForegroundTasks,
            shutdownWorkstation = exitHooks.shutdownWorkstation,
            stopVoiceAndMeeting = exitHooks.stopVoiceAndMeeting,
            stopBackgroundSubsystems = exitHooks.stopBackgroundSubsystems,
            clearEphemeralSessionState = exitHooks.clearEphemeralSessionState,
            stopForegroundServicesAndNotifications = { stopForegroundServicesAndNotifications(context) },
            disableAccessibilitySelf = exitHooks.disableAccessibilitySelf,
            finishActivitiesAndRemoveTask = finishTask,
            scheduleProcessTermination = { delayMs, action ->
                exitHooks.scheduleOnMain(delayMs) {
                    executorOwner.shutdownAllExecutorsIfCreated()
                    action()
                }
            },
            terminateProcess = {
                executorOwner.shutdownAllExecutorsIfCreated()
                terminateProcess()
            },
        )
        MarsAppExitController.performFullExit(hooks, disableAccessibility = disableAccessibility)
    }

    private fun stopForegroundServicesAndNotifications(context: Context?) {
        if (context == null) return
        EmergencyStopForegroundService.shutdownForAppExit(context)
        VoiceSessionForegroundService.stop(context)
        runCatching {
            context.applicationContext.getSystemService(NotificationManager::class.java)?.cancelAll()
        }
    }
}