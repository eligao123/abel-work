package org.mobileagent.v2.app.mode1

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.FastAppLauncher
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.MainActivity
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.app.Mode1InterventionDecision
import org.mobileagent.v2.app.Mode1InterventionRequest
import org.mobileagent.v2.app.TaskLoopDecision
import org.mobileagent.v2.app.TaskLoopPause
import org.mobileagent.v2.app.progress.TaskProgressTracker
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

internal class Mode1LoopPrompt(val pause: TaskLoopPause, val sandbox: Boolean) {
    val decision = CompletableFuture<TaskLoopDecision>()
}

internal class Mode1InterventionPrompt(val request: Mode1InterventionRequest, val sandbox: Boolean) {
    val decision = CompletableFuture<Mode1InterventionDecision>()
    var checkoutAcknowledged = false
        private set

    fun acknowledgeCheckout() {
        if (!decision.isDone && request is Mode1InterventionRequest.PaymentAuthHandoff) checkoutAcknowledged = true
    }
}

internal class Mode1RunState {
    @Volatile var runThread: Thread? = null
    val firstHopLease = AtomicReference<GuiExecutionLease.Token?>(null)
    val firstHopInFlight: Boolean get() = firstHopLease.get() != null
    @Volatile var runLease: GuiExecutionLease.Token? = null
    var cancelPendingRun: (() -> Unit)? = null
    @Volatile var pendingLoop: Mode1LoopPrompt? = null
    @Volatile var pendingIntervention: Mode1InterventionPrompt? = null
    @Volatile var progress: TaskProgressTracker? = null
    var timelineTask: Mode1TimelineTask? = null
    @Volatile var traceSteeringAccepted: ((String) -> Unit)? = null
    @Volatile var currentStep: Int = 0
    @Volatile var activity: MainActivity? = null
    @Volatile var activeSession: AntiDowngradeSessionController? = null
    var activeService: Mode1AccessibilityService? = null
    @Volatile var runningTask = false
    var lastTaskId = ""
}

internal data class Mode1TimelineTask(val id: String, val goal: String, val targetApp: String, val sessionId: String?)

internal object Mode1RuntimeState {
    fun isExecutionActive(runThreadPresent: Boolean, firstHopInFlight: Boolean, runningTask: Boolean): Boolean =
        runThreadPresent || firstHopInFlight || runningTask

    fun launcherPackages(context: Context): Set<String> = context.packageManager.queryIntentActivities(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY,
    ).mapNotNullTo(mutableSetOf()) { match ->
        val activity = match.activityInfo ?: return@mapNotNullTo null
        FastAppLauncher.launcherPackageForHomeActivity(activity.packageName, activity.targetActivity ?: activity.name)
    }

    fun emergencyListener(
        bus: EmergencyStopBus,
        runThread: () -> Thread?,
        refreshStatus: () -> Unit,
    ): () -> Unit = {
        if (bus.isKilled()) runThread()?.interrupt()
        refreshStatus()
    }

    fun cancelForeground(
        state: Mode1RunState,
        stopAgyAcpTurn: () -> Boolean,
        releaseLease: (GuiExecutionLease.Token) -> Unit,
        stopActiveVoice: () -> Boolean,
    ): Boolean {
        var cancelled = stopAgyAcpTurn()
        state.activeService?.taskPause?.end()
        state.pendingLoop?.decision?.complete(TaskLoopDecision.END)?.also { if (it) cancelled = true }
        state.pendingIntervention?.decision?.complete(Mode1InterventionDecision.Cancel)?.also { if (it) cancelled = true }
        state.cancelPendingRun?.invoke()
        state.runThread?.let { thread ->
            thread.interrupt()
            cancelled = true
        }
        state.firstHopLease.getAndSet(null)?.let { lease ->
            releaseLease(lease)
            cancelled = true
        }
        if (stopActiveVoice()) cancelled = true
        return cancelled
    }
}

internal fun isMode1ExecutionActive(
    runThreadPresent: Boolean,
    firstHopInFlight: Boolean,
    runningTask: Boolean,
): Boolean = Mode1RuntimeState.isExecutionActive(runThreadPresent, firstHopInFlight, runningTask)

internal fun emergencyRunListener(
    bus: EmergencyStopBus,
    runThread: () -> Thread?,
    refreshStatus: () -> Unit,
): () -> Unit = Mode1RuntimeState.emergencyListener(bus, runThread, refreshStatus)