package org.mobileagent.v2.app.runtime

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Side-effect-free guard facade for optional lazy feature modules.
 *
 * Every guard checks an external initialization predicate before touching the module accessor,
 * so exit, emergency-stop and memory-trim paths never construct a feature lazily.
 */
internal class LazyFeatureGuards(
    private val isVoiceInteractionInitialized: () -> Boolean,
    private val stopOverlayVoiceRelay: () -> Unit,
    private val isVoiceOrchestratorInitialized: () -> Boolean,
    private val stopVoiceOrchestrator: (String) -> Unit,
    private val isWorkstationControllerInitialized: () -> Boolean,
    private val shutdownWorkstation: () -> Unit,
    private val isTerminalGatewayInitialized: () -> Boolean,
    private val cancelPendingVoiceToolConfirmation: () -> Unit = {},
) {
    fun stopOverlayVoiceRelayIfInitialized() {
        if (isVoiceInteractionInitialized()) stopOverlayVoiceRelay()
    }

    fun stopVoiceOrchestratorIfInitialized(reason: String) {
        if (isVoiceOrchestratorInitialized()) stopVoiceOrchestrator(reason)
    }

    fun shutdownWorkstationIfInitialized() {
        if (isWorkstationControllerInitialized()) shutdownWorkstation()
    }

    fun cancelPendingVoiceConfirmationIfInitialized() {
        if (isVoiceInteractionInitialized()) cancelPendingVoiceToolConfirmation()
    }

    fun terminalGatewayInitialized(): Boolean = isTerminalGatewayInitialized()
}

/**
 * Deferred provider whose factory is not evaluated until the first [get] call.
 * Used to bridge lazy controller accessors into constructors without eager initialization.
 */
internal class DeferredProvider<T>(private val factory: () -> T) {
    private val deferred = lazy(factory)

    val isInitialized: Boolean get() = deferred.isInitialized()

    fun get(): T = deferred.value

    fun ifInitialized(): T? = if (deferred.isInitialized()) deferred.value else null
}

internal class LazyCleanupStep(
    val name: String,
    val isInitialized: () -> Boolean,
    val cleanup: () -> Unit,
)

/**
 * Runs cleanup steps only for initialized modules, in order, and isolates each step's failure
 * so a failing subsystem never prevents later cleanup.
 */
internal class LazyCleanupSequence(
    private val steps: List<LazyCleanupStep>,
) {
    fun runInitialized(): List<String> {
        val failed = mutableListOf<String>()
        for (step in steps) {
            if (!step.isInitialized()) continue
            runCatching { step.cleanup() }.onFailure { failed += step.name }
        }
        return failed
    }
}

/** Idempotent one-shot gate for emergency/exit actions, independent of Android runtime types. */
internal class IdempotentActionGate(
    private val action: () -> Unit,
) {
    private val completed = AtomicBoolean(false)

    fun runOnce() {
        if (!completed.compareAndSet(false, true)) return
        runCatching { action() }
    }

    val isCompleted: Boolean get() = completed.get()
}