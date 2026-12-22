package org.mobileagent.v2.app.runtime

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RuntimeWiringLazyContractTest {
    @Test
    fun uninitializedVoiceInteractionGuardDoesNotConstructAndInitializedGuardForwardsStop() {
        var factoryCalls = 0
        var stopCalls = 0
        val relay = lazy {
            factoryCalls += 1
            object {
                fun stop() {
                    stopCalls += 1
                }
            }
        }
        val guards = LazyFeatureGuards(
            isVoiceInteractionInitialized = { relay.isInitialized() },
            stopOverlayVoiceRelay = { relay.value.stop() },
            isVoiceOrchestratorInitialized = { false },
            stopVoiceOrchestrator = {},
            isWorkstationControllerInitialized = { false },
            shutdownWorkstation = {},
            isTerminalGatewayInitialized = { false },
        )

        guards.stopOverlayVoiceRelayIfInitialized()

        assertEquals(0, factoryCalls)
        assertEquals(0, stopCalls)

        relay.value
        guards.stopOverlayVoiceRelayIfInitialized()
        guards.stopOverlayVoiceRelayIfInitialized()

        assertEquals(1, factoryCalls)
        assertEquals(2, stopCalls)
    }

    @Test
    fun exitAndEmergencyChecksDoNotInstantiateUninitializedOptionalModules() {
        var orchestratorFactory = 0
        var workstationFactory = 0
        var gatewayFactory = 0
        val orchestrator = lazy { orchestratorFactory += 1 }
        val workstation = lazy { workstationFactory += 1 }
        val gateway = lazy { gatewayFactory += 1 }
        val stoppedReasons = mutableListOf<String>()
        var workstationShutdowns = 0
        val guards = LazyFeatureGuards(
            isVoiceInteractionInitialized = { false },
            stopOverlayVoiceRelay = {},
            isVoiceOrchestratorInitialized = { orchestrator.isInitialized() },
            stopVoiceOrchestrator = { reason -> stoppedReasons += reason },
            isWorkstationControllerInitialized = { workstation.isInitialized() },
            shutdownWorkstation = { workstationShutdowns += 1 },
            isTerminalGatewayInitialized = { gateway.isInitialized() },
        )

        guards.stopVoiceOrchestratorIfInitialized("exit")
        guards.shutdownWorkstationIfInitialized()
        assertFalse(guards.terminalGatewayInitialized())

        assertEquals(0, orchestratorFactory)
        assertEquals(0, workstationFactory)
        assertEquals(0, gatewayFactory)
        assertTrue(stoppedReasons.isEmpty())
        assertEquals(0, workstationShutdowns)
    }

    @Test
    fun initializedGuardsForwardToModulesAfterLazyInitialization() {
        val orchestrator = lazy { Unit }
        val workstation = lazy { Unit }
        val gateway = lazy { Unit }
        val stoppedReasons = mutableListOf<String>()
        var workstationShutdowns = 0
        val guards = LazyFeatureGuards(
            isVoiceInteractionInitialized = { false },
            stopOverlayVoiceRelay = {},
            isVoiceOrchestratorInitialized = { orchestrator.isInitialized() },
            stopVoiceOrchestrator = { reason -> stoppedReasons += reason },
            isWorkstationControllerInitialized = { workstation.isInitialized() },
            shutdownWorkstation = { workstationShutdowns += 1 },
            isTerminalGatewayInitialized = { gateway.isInitialized() },
        )
        orchestrator.value
        workstation.value
        gateway.value

        guards.stopVoiceOrchestratorIfInitialized("memory-trim")
        guards.shutdownWorkstationIfInitialized()
        assertTrue(guards.terminalGatewayInitialized())

        assertEquals(listOf("memory-trim"), stoppedReasons)
        assertEquals(1, workstationShutdowns)
    }

    @Test
    fun cleanupSequenceRunsOnlyInitializedModulesInOrderAndIsolatesFailures() {
        val events = mutableListOf<String>()
        val sequence = LazyCleanupSequence(
            listOf(
                LazyCleanupStep("quant-skipped", { false }, { events += "quant-skipped" }),
                LazyCleanupStep("quant", { true }, { events += "quant" }),
                LazyCleanupStep("voice", { true }, {
                    events += "voice"
                    error("boom")
                }),
                LazyCleanupStep("workstation", { true }, { events += "workstation" }),
            ),
        )

        val failed = sequence.runInitialized()

        assertEquals(listOf("quant", "voice", "workstation"), events)
        assertEquals(listOf("voice"), failed)
        assertDoesNotThrow { sequence.runInitialized() }
    }

    @Test
    fun deferredProviderBridgeStaysUnevaluatedUntilConstructedConsumerRequestsIt() {
        var evaluations = 0
        val bridge = DeferredProvider {
            evaluations += 1
            "controller-$evaluations"
        }

        assertFalse(bridge.isInitialized)
        assertNull(bridge.ifInitialized())
        assertEquals(0, evaluations)

        val holder = object {
            val provider: () -> String = { bridge.get() }
        }
        assertEquals(0, evaluations)

        assertEquals("controller-1", holder.provider())
        assertTrue(bridge.isInitialized)
        assertEquals("controller-1", bridge.ifInitialized())
        assertEquals("controller-1", bridge.get())
        assertEquals(1, evaluations)
    }

    @Test
    fun repeatedEmergencyAndExitGateCallsAreIdempotentAndNeverThrow() {
        var exitRuns = 0
        val exitGate = IdempotentActionGate { exitRuns += 1 }
        exitGate.runOnce()
        exitGate.runOnce()
        assertEquals(1, exitRuns)
        assertTrue(exitGate.isCompleted)

        val failingGate = IdempotentActionGate { error("exit hook failure") }
        assertDoesNotThrow { failingGate.runOnce() }
        assertDoesNotThrow { failingGate.runOnce() }
        assertTrue(failingGate.isCompleted)

        val repeatedGuard = LazyFeatureGuards(
            isVoiceInteractionInitialized = { true },
            stopOverlayVoiceRelay = { error("already stopped") },
            isVoiceOrchestratorInitialized = { true },
            stopVoiceOrchestrator = { error("already stopped") },
            isWorkstationControllerInitialized = { true },
            shutdownWorkstation = { error("already shut down") },
            isTerminalGatewayInitialized = { true },
        )
        val guardGate = IdempotentActionGate {
            repeatedGuard.stopOverlayVoiceRelayIfInitialized()
            repeatedGuard.stopVoiceOrchestratorIfInitialized("stop")
            repeatedGuard.shutdownWorkstationIfInitialized()
            assertTrue(repeatedGuard.terminalGatewayInitialized())
        }
        assertDoesNotThrow { guardGate.runOnce() }
        assertDoesNotThrow { guardGate.runOnce() }
    }
}