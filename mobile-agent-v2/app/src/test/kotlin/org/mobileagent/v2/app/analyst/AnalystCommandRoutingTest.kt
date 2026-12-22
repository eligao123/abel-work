package org.mobileagent.v2.app.analyst

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.orchestration.MarsRootOrchestrator
import org.mobileagent.v2.app.orchestration.MarsRootOrchestratorTest
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationRequest
import org.mobileagent.v2.app.orchestration.SemanticIntentRouter
import org.mobileagent.v2.app.orchestration.routeCatalog
import org.mobileagent.v2.spi.TokenUsage

class AnalystCommandRoutingTest {
    @Test
    fun explicitAnalystCommandUsesReadonlyCallbackAndNeverDispatchesGuiOrSemanticRoute() {
        val bus = EmergencyStopBus()
        val executor = MarsRootOrchestratorTest.RecordingExecutor()
        val coordinator = Mode1FastBrainFirstHopCoordinator(
            FastBrainPrimitiveRouter(routeCatalog(), executor, bus), bus,
        )
        var analyses = 0
        var semanticCalls = 0
        var readinessChecks = 0
        val root = MarsRootOrchestrator(
            firstHopCoordinator = coordinator,
            semanticRouter = SemanticIntentRouter { _, _ ->
                semanticCalls++
                error("explicit analyst command must not reach semantic routing")
            },
            checkReadiness = { _, _ ->
                readinessChecks++
                null
            },
            emergencyStopBus = bus,
            marketAnalyst = { symbols, isCurrent ->
                analyses++
                assertEquals(listOf("sh510300"), symbols)
                assertTrue(isCurrent())
                OrchestrationDecision.DirectReply(
                    reply = "sh510300 · INSUFFICIENT_DATA\n只读行情分析",
                    usage = TokenUsage(8, 3),
                    displayUsage = org.mobileagent.v2.app.model.TokenUsageSnapshot(8, 3),
                )
            },
        )

        val result = root.routeWorkbenchInput(OrchestrationRequest("/analyst sh510300"))

        assertEquals("sh510300 · INSUFFICIENT_DATA\n只读行情分析", (result as OrchestrationDecision.DirectReply).reply)
        assertEquals(TokenUsage(8, 3), result.usage)
        assertEquals(1, analyses)
        assertEquals(0, semanticCalls)
        assertEquals(0, readinessChecks)
        assertTrue(executor.actions.isEmpty())
    }

    @Test
    fun analystWithoutReadonlyCallbackReturnsUnavailableReplyWithoutRoutingElsewhere() {
        val bus = EmergencyStopBus()
        val executor = MarsRootOrchestratorTest.RecordingExecutor()
        val coordinator = Mode1FastBrainFirstHopCoordinator(
            FastBrainPrimitiveRouter(routeCatalog(), executor, bus), bus,
        )
        var semanticCalls = 0
        val root = MarsRootOrchestrator(
            firstHopCoordinator = coordinator,
            semanticRouter = SemanticIntentRouter { _, _ ->
                semanticCalls++
                error("analyst fallback must remain local and readonly")
            },
            checkReadiness = { _, _ -> error("analyst fallback must not request task readiness") },
            emergencyStopBus = bus,
        )

        val result = root.routeWorkbenchInput(OrchestrationRequest("/analyst sh510300"))

        assertEquals("只读行情分析暂不可用。", (result as OrchestrationDecision.DirectReply).reply)
        assertEquals(0, semanticCalls)
        assertTrue(executor.actions.isEmpty())
    }
}
