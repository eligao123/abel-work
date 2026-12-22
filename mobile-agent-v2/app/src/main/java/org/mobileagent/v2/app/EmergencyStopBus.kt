package org.mobileagent.v2.app

import org.mobileagent.v2.app.terminal.TerminalEngineGateway
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/** Sources that can request the global emergency stop. */
enum class EmergencyStopSource {
    FLOATING_PILL,
    NOTIFICATION_ACTION,
    VOLUME_DOWN_DOUBLE_TAP,
    VOLUME_DOWN_TRIPLE_TAP,
    MEDIA_SHORTCUT,
    ACTIVITY_BUTTON,
    VOICE_ESTOP,
}

fun EmergencyStopSource.auditTriggerSource(): String = when (this) {
    EmergencyStopSource.VOICE_ESTOP -> "VOICE_ESTOP"
    EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP,
    EmergencyStopSource.VOLUME_DOWN_TRIPLE_TAP -> "VOLUME_KEY_ESTOP"
    EmergencyStopSource.FLOATING_PILL,
    EmergencyStopSource.ACTIVITY_BUTTON,
    EmergencyStopSource.NOTIFICATION_ACTION,
    EmergencyStopSource.MEDIA_SHORTCUT -> "UI_ESTOP"
}

data class EmergencyStopSnapshot(
    val killed: Boolean,
    val source: EmergencyStopSource? = null,
    val triggeredAtNanos: Long? = null,
    val latencyNanos: Long? = null,
)

/**
 * Process-local emergency stop bus. A stop request is idempotent for the bus,
 * while every request records the most recent trigger source and timestamp.
 */
class EmergencyStopBus(
    private val monotonicNanos: () -> Long = { System.nanoTime() },
) {
    private data class BusState(
        val trigger: TriggerRecord? = null,
        val session: AntiDowngradeSessionController? = null,
        val dispatchGeneration: Any = Any(),
    )

    internal data class SyncDispatchOutcome<T>(
        val admitted: Boolean,
        val value: T? = null,
        val interruptedByStop: Boolean = false,
    )

    private val state = AtomicReference(BusState())
    private val dispatchLock = ReentrantReadWriteLock()
    private val inFlightSyncDispatches = AtomicInteger(0)
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val killHooks = CopyOnWriteArraySet<(EmergencyStopSource) -> Unit>()

    private data class TriggerRecord(
        val source: EmergencyStopSource,
        val triggeredAtNanos: Long,
        val latencyNanos: Long? = null,
    )

    fun isKilled(): Boolean = state.get().trigger != null

    fun inFlightSyncDispatchCount(): Int = inFlightSyncDispatches.get()

    internal fun dispatchGeneration(): Any? = state.get().let {
        if (it.trigger == null) it.dispatchGeneration else null
    }

    /**
     * Critical section ordering emergency stop against instantaneous async OS action submission
     * (such as AccessibilityService.dispatchGesture). Callers must NEVER run blocking synchronous
     * IPC inside [submit]; use [withSyncDispatchGuard] for blocking calls.
     */
    internal inline fun <T> withDispatchGuard(generation: Any, submit: () -> T): T? {
        val lock = dispatchLock.readLock()
        lock.lock()
        return try {
            if (Thread.currentThread().isInterrupted || dispatchGeneration() !== generation) {
                null
            } else {
                submit()
            }
        } finally {
            lock.unlock()
        }
    }

    /**
     * Non-blocking admission gate for potentially blocking synchronous OS IPC
     * (such as node.performAction, performGlobalAction, or startActivity).
     * Admission is synchronized with [dispatchLock], then the lock is released BEFORE
     * invoking [submit] so a slow or hung target app can never delay [triggerKill].
     */
    internal inline fun <T> withSyncDispatchGuard(generation: Any, submit: () -> T): SyncDispatchOutcome<T> {
        val admitted = dispatchLock.readLock().withLock {
            if (Thread.currentThread().isInterrupted || dispatchGeneration() !== generation) {
                false
            } else {
                inFlightSyncDispatches.incrementAndGet()
                true
            }
        }
        if (!admitted) return SyncDispatchOutcome(admitted = false)
        return try {
            if (Thread.currentThread().isInterrupted || dispatchGeneration() !== generation) {
                SyncDispatchOutcome(admitted = false)
            } else {
                val value = submit()
                val killedDuring = Thread.currentThread().isInterrupted || dispatchGeneration() !== generation
                SyncDispatchOutcome(admitted = true, value = value, interruptedByStop = killedDuring)
            }
        } finally {
            inFlightSyncDispatches.decrementAndGet()
        }
    }

    fun snapshot(): EmergencyStopSnapshot = state.get().trigger.asSnapshot()

    private fun TriggerRecord?.asSnapshot(): EmergencyStopSnapshot =
        EmergencyStopSnapshot(
            killed = this != null,
            source = this?.source,
            triggeredAtNanos = this?.triggeredAtNanos,
            latencyNanos = this?.latencyNanos,
        )

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /** Registers a lightweight kill-only hook invoked strictly on [triggerKill] (never on [reset]). */
    fun addKillHook(hook: (EmergencyStopSource) -> Unit) {
        killHooks.add(hook)
    }

    fun removeKillHook(hook: (EmergencyStopSource) -> Unit) {
        killHooks.remove(hook)
    }

    /** Binds the active session and immediately kills it if the bus is already halted. */
    fun bindSession(controller: AntiDowngradeSessionController) {
        val current = state.updateAndGet { it.copy(session = controller) }
        if (current.trigger != null) controller.kill()
    }

    fun unbindSession(controller: AntiDowngradeSessionController) {
        state.updateAndGet { current ->
            if (current.session === controller) current.copy(session = null) else current
        }
    }

    /**
     * Atomically records the stop and kills the currently bound session before fencing
     * instantaneous async submissions. Because blocking sync IPC uses [withSyncDispatchGuard]
     * and never holds [dispatchLock] across the IPC, stop registration and notification are
     * never delayed by a hung target window.
     */
    fun triggerKill(source: EmergencyStopSource, triggeredAtNanos: Long = monotonicNanos()): EmergencyStopSnapshot {
        val trigger = TriggerRecord(source, triggeredAtNanos)
        val current = dispatchLock.writeLock().withLock {
            state.updateAndGet { it.copy(trigger = trigger) }.also { it.session?.kill() }
        }
        val completed = trigger.copy(latencyNanos = (monotonicNanos() - triggeredAtNanos).coerceAtLeast(0L))
        state.updateAndGet { latest ->
            if (latest.trigger === trigger) latest.copy(trigger = completed) else latest
        }
        notifyKillHooks(source)
        notifyListeners()
        return completed.asSnapshot()
    }

    /** Terminates the bound session before clearing the bus for a new session. */
    fun reset() {
        dispatchLock.writeLock().withLock {
            do {
                val current = state.get()
                current.session?.kill()
            } while (!state.compareAndSet(current, BusState()))
        }
        notifyListeners()
    }

    private fun notifyKillHooks(source: EmergencyStopSource) {
        killHooks.forEach { hook -> runCatching { hook(source) } }
    }

    private fun notifyListeners() {
        listeners.forEach { listener -> runCatching(listener) }
    }

    companion object {
        @JvmField
        val GLOBAL: EmergencyStopBus = EmergencyStopBus()
    }
}

/** Pure logic detector for volume-down ACTION_DOWN events. */
class VolumeDownDoubleTapDetector(
    private val windowMillis: Long = 450L,
    private val onDoubleTap: () -> Unit,
) {
    constructor(onDoubleTap: () -> Unit, windowMillis: Long) : this(windowMillis, onDoubleTap)

    constructor(onDoubleTap: () -> Unit) : this(450L, onDoubleTap)

    init {
        require(windowMillis >= 0) { "windowMillis must be non-negative" }
    }

    private var previousDownMillis: Long? = null

    /**
     * Returns false so accessibility key events continue to the normal volume
     * handler. A qualifying pair still triggers the emergency stop callback.
     */
    fun onKeyDown(keyCode: Int, eventTimeMillis: Long): Boolean {
        if (keyCode != KEYCODE_VOLUME_DOWN) return false
        val doubleTap = synchronized(this) {
            val previous = previousDownMillis
            val withinWindow = previous != null && eventTimeMillis >= previous &&
                eventTimeMillis - previous <= windowMillis
            previousDownMillis = if (withinWindow) null else eventTimeMillis
            withinWindow
        }
        if (doubleTap) onDoubleTap()
        return false
    }

    @Synchronized
    fun reset() {
        previousDownMillis = null
    }

    companion object {
        const val KEYCODE_VOLUME_DOWN: Int = 25
    }
}

/**
 * Pure-Kotlin binder connecting [EmergencyStopBus] to a lazy [TerminalEngineGateway] on a
 * dedicated non-UI executor. If the terminal engine has never been initialized (`gatewayProvider`
 * returns null), emergency stop stays idempotent and never triggers `.so` loading.
 */
object TerminalEmergencyStopBinder {
    fun bind(
        bus: EmergencyStopBus,
        gatewayProvider: () -> TerminalEngineGateway?,
        executor: Executor,
        onSessionsTerminated: (source: EmergencyStopSource, killedCount: Int) -> Unit = { _, _ -> },
        onError: (source: EmergencyStopSource, sanitizedError: String) -> Unit = { _, _ -> },
    ): (EmergencyStopSource) -> Unit {
        val hook: (EmergencyStopSource) -> Unit = { source ->
            val gateway = runCatching { gatewayProvider() }.getOrElse { error ->
                runCatching { onError(source, sanitizeError(error)) }
                null
            }
            if (gateway != null) {
                runCatching {
                    executor.execute {
                        try {
                            val killed = gateway.killAllActiveSessions()
                            if (killed > 0) {
                                runCatching { onSessionsTerminated(source, killed) }
                            }
                        } catch (error: Throwable) {
                            runCatching { onError(source, sanitizeError(error)) }
                        }
                    }
                }.onFailure { error ->
                    runCatching { onError(source, sanitizeError(error)) }
                }
            }
        }
        bus.addKillHook(hook)
        return hook
    }

    internal fun sanitizeError(error: Throwable): String {
        val simpleName = error::class.simpleName ?: "Throwable"
        return "TERMINAL_ESTOP_ERROR($simpleName)"
    }
}
