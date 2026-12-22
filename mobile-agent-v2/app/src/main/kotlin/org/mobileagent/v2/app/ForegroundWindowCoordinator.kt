package org.mobileagent.v2.app

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.mobileagent.v2.spi.WindowSecurityState

internal data class ForegroundWindowBindings(
    val emergencyStopBus: EmergencyStopBus,
    val taskGeneration: Any,
    val postToMain: (() -> Unit) -> Unit,
    val activityIsCurrentAndForeground: () -> Boolean,
    val moveTaskToBack: () -> Boolean,
    val canPerformHomeFallback: () -> Boolean,
    val performHome: () -> Boolean,
    val requireAccessibility: () -> Unit,
    val isAccessibilityConnected: () -> Boolean,
    val observeCapture: () -> Mode1Capture,
    val observeStartCapture: (Boolean, String?) -> Mode1StartCapture<Mode1Capture>,
    val isSandboxTargetReady: (Mode1Capture) -> Boolean,
)

internal class ForegroundWindowCoordinator(
    private val bindings: ForegroundWindowBindings,
    private val nowNanos: () -> Long,
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val onFirstCaptureException: (Exception) -> Unit = {},
    private val onStartFailure: (Mode1StartFailure, Mode1StartPhase, String?) -> Unit = { _, _, _ -> },
) {
    fun releaseForegroundForStart() {
        val moved = CompletableFuture<Boolean>()
        bindings.postToMain {
            val ok = if (!bindings.activityIsCurrentAndForeground()) {
                true
            } else {
                guardedMoveTaskToBack()
            }
            moved.complete(ok)
        }
        val ok = try {
            moved.get(FOREGROUND_RELEASE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) == true
        } catch (e: InterruptedException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!ok && !isStopped() && bindings.canPerformHomeFallback()) {
            bindings.emergencyStopBus.withSyncDispatchGuard(bindings.taskGeneration) { bindings.performHome() }
        }
    }

    fun observeStepCapture(sandbox: Boolean): Mode1Capture {
        bindings.requireAccessibility()
        if (sandbox) return bindings.observeCapture()
        val deadline = nowNanos() + STEP_CAPTURE_RETRY_DEADLINE_NANOS
        while (true) {
            if (isStopped()) throw InterruptedException()
            bindings.requireAccessibility()
            try {
                return bindings.observeCapture()
            } catch (e: IllegalStateException) {
                if (e.message != "No active accessibility window" || nowNanos() >= deadline) throw e
                sleep(STEP_CAPTURE_RETRY_MILLIS)
            }
        }
    }

    fun awaitStartSurface(sandbox: Boolean, preferredPackage: String?): Mode1Capture = awaitMode1StartCapture(
        nowNanos = nowNanos,
        isStopped = ::isStopped,
        isConnected = bindings.isAccessibilityConnected,
        sleep = sleep,
        observe = { phase ->
            if (sandbox) {
                val capture = bindings.observeCapture()
                if (bindings.isSandboxTargetReady(capture)) Mode1StartCapture.Ready(capture)
                else Mode1StartCapture.Waiting(Mode1StartFailure.TARGET_WINDOW_NOT_READY)
            } else {
                bindings.observeStartCapture(
                    phase == Mode1StartPhase.WAITING_FOR_TARGET_WINDOW,
                    preferredPackage,
                )
            }
        },
        onFirstException = onFirstCaptureException,
        onFailure = onStartFailure,
    )

    fun restoreAfterPause(
        pause: Mode1UserPause,
        taskActive: () -> Boolean,
        launch: (Long, String) -> Unit,
    ): Boolean = restoreMode1AfterPause(
        pause = pause,
        taskActive = taskActive,
        observe = bindings.observeCapture,
        nowNanos = nowNanos,
        launch = launch,
        sleep = sleep,
    )

    private fun guardedMoveTaskToBack(): Boolean {
        val outcome = bindings.emergencyStopBus.withSyncDispatchGuard(bindings.taskGeneration) {
            bindings.moveTaskToBack()
        }
        return outcome.value == true && !outcome.interruptedByStop
    }

    private fun isStopped(): Boolean = bindings.emergencyStopBus.isKilled() || Thread.currentThread().isInterrupted
}

private const val FOREGROUND_RELEASE_TIMEOUT_MILLIS = 1_000L
private const val STEP_CAPTURE_RETRY_DEADLINE_NANOS = 2_000_000_000L
private const val STEP_CAPTURE_RETRY_MILLIS = 50L
private const val START_FOREGROUND_RELEASE_NANOS = 2_000_000_000L
private const val START_DEADLINE_NANOS = 10_000_000_000L
private const val PAUSE_RESTORE_DEADLINE_NANOS = 3_000_000_000L
private const val START_POLL_MILLIS = 50L

internal enum class Mode1StartPhase { WAITING_FOR_FOREGROUND_RELEASE, WAITING_FOR_TARGET_WINDOW }

internal enum class Mode1StartFailure(val haltReason: String) {
    ACCESSIBILITY_NOT_CONNECTED(MODE1_ACCESSIBILITY_DISCONNECTED),
    TARGET_WINDOW_FILTERED(MODE1_INITIAL_CAPTURE_UNAVAILABLE),
    TARGET_WINDOW_NOT_READY(MODE1_INITIAL_CAPTURE_UNAVAILABLE),
}

internal sealed interface Mode1StartCapture<out T> {
    data class Ready<T>(val capture: T) : Mode1StartCapture<T>
    data class Waiting(val reason: Mode1StartFailure) : Mode1StartCapture<Nothing>
}

internal fun <T> awaitMode1StartCapture(
    nowNanos: () -> Long,
    isStopped: () -> Boolean,
    isConnected: () -> Boolean,
    sleep: (Long) -> Unit,
    observe: (Mode1StartPhase) -> Mode1StartCapture<T>,
    onFirstException: (Exception) -> Unit,
    onFailure: (Mode1StartFailure, Mode1StartPhase, String?) -> Unit,
): T {
    val startedAt = nowNanos()
    var reason = Mode1StartFailure.TARGET_WINDOW_NOT_READY
    var lastFailureType: String? = null
    while (true) {
        if (isStopped()) throw InterruptedException()
        val elapsed = nowNanos() - startedAt
        val phase = if (elapsed < START_FOREGROUND_RELEASE_NANOS) Mode1StartPhase.WAITING_FOR_FOREGROUND_RELEASE
        else Mode1StartPhase.WAITING_FOR_TARGET_WINDOW
        if (!isConnected() || elapsed >= START_DEADLINE_NANOS) {
            if (!isConnected()) reason = Mode1StartFailure.ACCESSIBILITY_NOT_CONNECTED
            onFailure(reason, phase, lastFailureType)
            throw Mode1TaskOrchestrator.Halt(reason.haltReason)
        }
        val attempt = try {
            observe(phase)
        } catch (error: InterruptedException) {
            throw error
        } catch (error: Exception) {
            val first = lastFailureType == null
            lastFailureType = error.javaClass.simpleName
            if (first) onFirstException(error)
            Mode1StartCapture.Waiting(Mode1StartFailure.TARGET_WINDOW_NOT_READY)
        }
        if (isStopped()) throw InterruptedException()
        when (attempt) {
            is Mode1StartCapture.Ready -> if (isConnected() && nowNanos() - startedAt < START_DEADLINE_NANOS) {
                return attempt.capture
            }
            is Mode1StartCapture.Waiting -> reason = attempt.reason
        }
        val remainingNanos = START_DEADLINE_NANOS - (nowNanos() - startedAt)
        if (remainingNanos > 0) {
            sleep(minOf(START_POLL_MILLIS, (remainingNanos + 999_999L) / 1_000_000L))
        }
    }
}

internal fun restoreMode1AfterPause(
    pause: Mode1UserPause,
    taskActive: () -> Boolean,
    observe: () -> Mode1Capture,
    nowNanos: () -> Long,
    launch: (Long, String) -> Unit,
    sleep: (Long) -> Unit = Thread::sleep,
): Boolean {
    while (taskActive()) {
        val request = pause.awaitUser(taskActive)
        val epoch = request.epoch
        fun current() = taskActive() && pause.isRestoring(epoch)
        if (!current()) return false
        fun restore(capture: Mode1Capture): Boolean {
            val surface = capture.surface
            val permissionStillOpen = request.handoffPackage == surface.packageName &&
                HumanHandoffBlockerDetector.detect(surface) == HumanHandoffBlockerDetector.Type.SYSTEM_PERMISSION
            return (surface.nodes.isNotEmpty() || permissionStillOpen) && current() &&
                pause.restored(epoch, surface.packageName, permissionStillOpen)
        }
        val active = runCatching(observe).getOrNull()
        if (active != null && restore(active)) return true
        val target = request.targetPackage
        // Relaunching while a handoff dialog is open could discard the screen the user needs.
        val canLaunch = request.handoffPackage == null || active?.surface?.let { surface ->
            surface.effectiveWindowSecurityState != WindowSecurityState.SUSPECTED_PROTECTED &&
                !HumanHandoffBlockerDetector.isPermissionWindowPackage(surface.packageName) &&
                HumanHandoffBlockerDetector.detect(surface) == null
        } == true
        if (target != null && canLaunch && current()) launch(epoch, target)
        val deadline = nowNanos() + PAUSE_RESTORE_DEADLINE_NANOS
        while (current() && nowNanos() < deadline) {
            sleep(50)
            val capture = runCatching(observe).getOrNull() ?: continue
            if (restore(capture)) return true
        }
        if (current()) pause.pause(Mode1UserPause.RESTORE_FAILURE)
    }
    return false
}
