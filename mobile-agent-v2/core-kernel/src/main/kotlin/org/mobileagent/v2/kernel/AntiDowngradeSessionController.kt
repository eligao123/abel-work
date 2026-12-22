package org.mobileagent.v2.kernel

import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.Mode2Accessory
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PreFlightCheck
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.TerminalHaltReason
import org.mobileagent.v2.spi.WindowSecurityState
import java.util.concurrent.atomic.AtomicReference

/** Lifecycle states. Terminal states cannot transition back to a runnable mode. */
enum class SessionState {
    NEW,
    RUNNING,
    HALTED_USER_KILL,
    HALTED_ACCESSORY_DISCONNECTED,
    BLOCKED_PROMPT_INJECTION,
    USAGE_MISSING_REFUSED,
    BUDGET_EXHAUSTED,
    PREFLIGHT_REJECTED,
    SURFACE_BLOCKED_FLAG_SECURE,
    RECOVERED_UNCERTAIN_HALTED,
    COMPLETED,
    TASK_REFUSED,
}

data class SessionStepResult(
    val executed: Boolean,
    val state: SessionState,
    val haltReason: TerminalHaltReason? = null,
    val surface: ObservedSurface? = null,
    val detail: String? = null,
    val actionResult: ActionExecutionResult? = null,
)

/**
 * Mode-selecting factory and fail-closed lifecycle controller. Mode 2 is
 * represented by a separate implementation whose object graph contains only
 * its pre-flight check, accessory and clock.
 */
abstract class AntiDowngradeSessionController private constructor(
    val mode: ExecutionMode,
) {
    abstract val state: SessionState

    abstract fun start(): SessionStepResult

    abstract fun kill(): SessionStepResult

    abstract fun step(proposal: ActionProposal? = null): SessionStepResult

    abstract fun step(surface: ObservedSurface, proposal: ActionProposal? = null): SessionStepResult

    fun finishMode1(terminal: SessionState): SessionState {
        check(this is Mode1Session)
        require(terminal.isTerminal())
        return finish(terminal)
    }

    companion object {
        fun mode1(
            observer: ScreenObserver,
            actuator: InputActuator,
        ): AntiDowngradeSessionController = Mode1Session(observer, actuator)

        fun createMode1(
            observer: ScreenObserver,
            actuator: InputActuator,
        ): AntiDowngradeSessionController = mode1(observer, actuator)

        fun mode2(
            preFlightCheck: PreFlightCheck,
            accessory: Mode2Accessory,
        ): AntiDowngradeSessionController = Mode2Session(preFlightCheck, accessory)

        fun createMode2(
            preFlightCheck: PreFlightCheck,
            accessory: Mode2Accessory,
        ): AntiDowngradeSessionController = mode2(preFlightCheck, accessory)

        fun forMode(
            mode: ExecutionMode,
            observer: ScreenObserver? = null,
            actuator: InputActuator? = null,
            preFlightCheck: PreFlightCheck? = null,
            accessory: Mode2Accessory? = null,
        ): AntiDowngradeSessionController = when (mode) {
            ExecutionMode.MODE_1_ACCESSIBILITY -> requireNotNull(observer) { "mode 1 requires observer" }
                .let { mode1(it, requireNotNull(actuator) { "mode 1 requires actuator" }) }
            ExecutionMode.MODE_2_STEALTH_HID -> {
                require(observer == null) { "mode 2 must not receive an accessibility observer" }
                require(actuator == null) { "mode 2 must not receive an accessibility actuator" }
                mode2(
                    requireNotNull(preFlightCheck) { "mode 2 requires pre-flight check" },
                    requireNotNull(accessory) { "mode 2 requires accessory" },
                )
            }
        }

        fun create(
            mode: ExecutionMode,
            observer: ScreenObserver? = null,
            actuator: InputActuator? = null,
            preFlightCheck: PreFlightCheck? = null,
            accessory: Mode2Accessory? = null,
        ): AntiDowngradeSessionController = forMode(mode, observer, actuator, preFlightCheck, accessory)
    }

    private class Mode1Session(
        private val observer: ScreenObserver,
        private val actuator: InputActuator,
    ) : AntiDowngradeSessionController(ExecutionMode.MODE_1_ACCESSIBILITY) {
        private val currentState = AtomicReference(SessionState.NEW)

        override val state: SessionState
            get() = currentState.get()

        override fun start(): SessionStepResult {
            currentState.compareAndSet(SessionState.NEW, SessionState.RUNNING)
            return resultForState()
        }

        override fun kill(): SessionStepResult {
            // A synchronous observer or actuator must never hold up the emergency stop.
            currentState.updateAndGet { if (it.isTerminal()) it else SessionState.HALTED_USER_KILL }
            return resultForState()
        }

        fun finish(terminal: SessionState): SessionState =
            currentState.updateAndGet { if (it.isTerminal()) it else terminal }

        @Synchronized
        override fun step(proposal: ActionProposal?): SessionStepResult {
            if (state == SessionState.NEW) start()
            if (state.isTerminal()) return resultForState()
            val surface = runCatching { observer.observe() }.getOrElse { error ->
                // An observer failure is an observation failure. It does not
                // prove that the surface was protected by FLAG_SECURE.
                return resultForState(
                    detail = "observation failed: ${error.message ?: error::class.simpleName}",
                )
            }
            return step(surface, proposal)
        }

        @Synchronized
        override fun step(surface: ObservedSurface, proposal: ActionProposal?): SessionStepResult {
            if (state == SessionState.NEW) start()
            if (state.isTerminal()) return resultForState(surface = surface)
            if (surface.mode != ExecutionMode.MODE_1_ACCESSIBILITY) {
                currentState.compareAndSet(SessionState.RUNNING, SessionState.PREFLIGHT_REJECTED)
                return resultForState(surface = surface, detail = "surface execution mode mismatch")
            }
            if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
                currentState.compareAndSet(SessionState.RUNNING, SessionState.SURFACE_BLOCKED_FLAG_SECURE)
                return resultForState(surface = surface)
            }
            if (proposal == null || state.isTerminal()) return resultForState(surface = surface)
            val execution = runCatching { actuator.execute(proposal) }.getOrElse { error ->
                return resultForState(
                    surface = surface,
                    detail = "input execution failed: ${error.message ?: error::class.simpleName}",
                )
            }
            return resultForState(executed = execution.executed, surface = surface, actionResult = execution)
        }
    }

    private class Mode2Session(
        private val preFlightCheck: PreFlightCheck,
        private val accessory: Mode2Accessory,
    ) : AntiDowngradeSessionController(ExecutionMode.MODE_2_STEALTH_HID) {
        private val currentState = AtomicReference(SessionState.NEW)

        override val state: SessionState
            get() = currentState.get()

        @Synchronized
        override fun start(): SessionStepResult {
            if (state != SessionState.NEW) return resultForState()
            val check = runCatching { preFlightCheck.check() }.getOrNull()
            val accepted = check != null &&
                !check.adbEnabled &&
                !check.accessibilityEnabled &&
                check.accessoryReady &&
                check.accepted &&
                runCatching { accessory.isReady() }.getOrDefault(false) &&
                runCatching { accessory.isConnected() }.getOrDefault(false)
            val nextState = if (accepted) SessionState.RUNNING else SessionState.PREFLIGHT_REJECTED
            currentState.compareAndSet(SessionState.NEW, nextState)
            return resultForState()
        }

        override fun kill(): SessionStepResult {
            currentState.updateAndGet { current ->
                if (current.isTerminal()) current else SessionState.HALTED_USER_KILL
            }
            return resultForState()
        }

        @Synchronized
        override fun step(proposal: ActionProposal?): SessionStepResult {
            if (state == SessionState.NEW) start()
            if (state.isTerminal()) return resultForState()
            if (!runCatching { accessory.isConnected() }.getOrDefault(false)) {
                currentState.compareAndSet(SessionState.RUNNING, SessionState.HALTED_ACCESSORY_DISCONNECTED)
                return resultForState()
            }
            return resultForState(detail = "mode 2 requires an externally supplied surface and actuator")
        }

        @Synchronized
        override fun step(surface: ObservedSurface, proposal: ActionProposal?): SessionStepResult {
            if (state == SessionState.NEW) start()
            if (state.isTerminal()) return resultForState(surface = surface)
            if (!runCatching { accessory.isConnected() }.getOrDefault(false)) {
                currentState.compareAndSet(SessionState.RUNNING, SessionState.HALTED_ACCESSORY_DISCONNECTED)
                return resultForState(surface = surface)
            }
            if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
                currentState.compareAndSet(SessionState.RUNNING, SessionState.SURFACE_BLOCKED_FLAG_SECURE)
                return resultForState(surface = surface)
            }
            if (surface.mode != ExecutionMode.MODE_2_STEALTH_HID) {
                currentState.compareAndSet(SessionState.RUNNING, SessionState.PREFLIGHT_REJECTED)
                return resultForState(surface = surface, detail = "surface execution mode mismatch")
            }
            if (proposal == null || state.isTerminal()) return resultForState(surface = surface)
            val execution = runCatching { accessory.execute(proposal) }.getOrElse { error ->
                currentState.compareAndSet(SessionState.RUNNING, SessionState.HALTED_ACCESSORY_DISCONNECTED)
                return resultForState(
                    surface = surface,
                    detail = "accessory execution failed: ${error.message ?: error::class.simpleName}",
                )
            }
            if (!runCatching { accessory.isConnected() }.getOrDefault(false)) {
                currentState.compareAndSet(SessionState.RUNNING, SessionState.HALTED_ACCESSORY_DISCONNECTED)
                return resultForState(surface = surface, detail = "accessory disconnected during execution")
            }
            return resultForState(
                executed = execution.executed,
                surface = surface,
                detail = execution.detail,
                actionResult = execution,
            )
        }
    }

    protected fun resultForState(
        surface: ObservedSurface? = null,
        detail: String? = null,
        executed: Boolean = false,
        actionResult: ActionExecutionResult? = null,
    ): SessionStepResult {
        val resultState = state
        return SessionStepResult(executed, resultState, resultState.haltReason(), surface, detail, actionResult)
    }

    protected fun SessionState.isTerminal(): Boolean = this != SessionState.NEW && this != SessionState.RUNNING

    protected fun SessionState.haltReason(): TerminalHaltReason? = when (this) {
        SessionState.HALTED_USER_KILL -> TerminalHaltReason.HALTED_USER_KILL
        SessionState.HALTED_ACCESSORY_DISCONNECTED -> TerminalHaltReason.HALTED_ACCESSORY_DISCONNECTED
        SessionState.BLOCKED_PROMPT_INJECTION -> TerminalHaltReason.BLOCKED_PROMPT_INJECTION
        SessionState.USAGE_MISSING_REFUSED -> TerminalHaltReason.USAGE_MISSING_REFUSED
        SessionState.BUDGET_EXHAUSTED -> TerminalHaltReason.BUDGET_EXHAUSTED
        SessionState.PREFLIGHT_REJECTED -> TerminalHaltReason.PREFLIGHT_REJECTED
        SessionState.SURFACE_BLOCKED_FLAG_SECURE -> TerminalHaltReason.SURFACE_BLOCKED_FLAG_SECURE
        SessionState.RECOVERED_UNCERTAIN_HALTED -> TerminalHaltReason.RECOVERED_UNCERTAIN_HALTED
        SessionState.NEW, SessionState.RUNNING, SessionState.COMPLETED, SessionState.TASK_REFUSED -> null
    }
}
