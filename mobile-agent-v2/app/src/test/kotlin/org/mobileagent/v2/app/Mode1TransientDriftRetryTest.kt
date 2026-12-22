package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.spi.*

class Mode1TransientDriftRetryTest {
    @ParameterizedTest
    @ValueSource(ints = [1, 2, 3])
    fun replansOnAFreshCaptureAtMostTwice(refusals: Int) {
        val retry = Mode1TransientDriftRetry(delayMs = 0L)
        val clock = object : Clock { override fun monotonicNanos() = 100L }
        val store = TaskBudgetStore()
        val budget = taskBudgetGuard(store, EncryptedConfigStore.CloudSettings(), clock)
        val plannedPages = mutableListOf<String>()
        var calls = 0
        var continuations = 0

        for (attempt in 0..2) {
            val page = ObservedSurface(
                captureId = "capture-$attempt", monotonicNanos = 100L,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY, packageName = "target.app",
                viewportWidthPx = 200, viewportHeightPx = 200, isSecureFlagSuspected = false,
                nodes = listOf(PrunedNode("search", text = "搜索", bounds = RectPx(0, 0, 40, 40), clickable = true)),
                surfaceFingerprint = "page-$attempt",
            )
            val observer = object : ScreenObserver { override fun observe() = page }
            var targetDrift = false
            val actuator = object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult {
                    calls++
                    return executeWithVerifiedTarget(
                        nativeNode = "stale-target",
                        refresh = { false },
                        isVisible = { true },
                        matches = { true },
                        findReplacement = { null },
                        onTargetChanged = { reason -> targetDrift = reason == "refresh_failed_unresolved" },
                        dispatch = { fail("stale target must be refused before dispatch") },
                    )
                }
            }
            val orchestrator = Mode1TaskOrchestrator(
                captureProvider = SurfaceCaptureProvider { Mode1Capture(observer.observe(), ByteArray(0)) },
                slowBrain = object : SlowBrainBackend {
                    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                        plannedPages += surface.surfaceFingerprint
                        val done = attempt == refusals
                        return BrainResponse(
                            ActionProposal(
                                "action-$attempt", "segment-$attempt", surface.captureId, deadlineNanos,
                                if (done) ActionKind.UNKNOWN else ActionKind.TAP,
                                nodeId = "search", expectedSurfaceFingerprint = surface.surfaceFingerprint,
                            ),
                            TokenUsage(3, 2), done = done, summary = "已阅读页面".takeIf { done },
                        )
                    }
                },
                budgetGuard = budget,
                session = AntiDowngradeSessionController.mode1(observer, actuator),
                ledger = DurableActionLedger(store, clock),
                gate2 = Gate2ActionVerifier(clock),
                approval = L2ApprovalProvider { _, _, _, _ -> fail("unexpected approval") },
                clock = clock,
            )
            val outcome = orchestrator.run("task", "打开搜索", maxSteps = 3, sessionId = "segment-$attempt")
            if (outcome.completed) {
                assertEquals(refusals, attempt)
                assertFalse(targetDrift)
                break
            }
            assertEquals(ACTION_EXECUTION_REFUSED, outcome.haltedReason)
            assertFalse(outcome.securityBlocked)
            assertTrue(targetDrift)
            val allowed = retry.awaitRetry(outcome, targetDrift, 3, { true }) { continuations++ }
            assertEquals(attempt < 2, allowed)
        }

        assertEquals(refusals, calls)
        assertEquals(minOf(refusals, 2), continuations)
        assertEquals((0..continuations).map { "page-$it" }, plannedPages)
    }

    @Test
    fun nonTransientSecurityAndBudgetStopsCannotRetryEvenWithADriftSignal() {
        val retry = Mode1TransientDriftRetry(delayMs = 0L)
        val refusal = TaskRunResult("run", false, ACTION_EXECUTION_REFUSED)
        val onRetry = { fail<Unit>("must not schedule a new segment") }
        assertFalse(retry.awaitRetry(refusal.copy(securityBlocked = true), true, 3, { true }, onRetry))
        assertFalse(retry.awaitRetry(refusal.copy(haltedReason = "GATE2_REJECTED"), true, 3, { true }, onRetry))
        assertFalse(retry.awaitRetry(refusal.copy(haltedReason = "HALTED_USER_KILL"), true, 3, { true }, onRetry))
        assertFalse(retry.awaitRetry(refusal, false, 3, { true }, onRetry))
        assertFalse(retry.awaitRetry(refusal, true, 0, { true }, onRetry))
    }

    @Test
    fun emergencyStopAndManualPauseOrEndPreventTheNextSegment() {
        val refusal = TaskRunResult("run", false, ACTION_EXECUTION_REFUSED)
        for (interruptRun in listOf<(EmergencyStopBus, Mode1UserPause) -> Unit>(
            { bus, _ -> bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON) },
            { _, pause -> pause.pause() },
            { _, pause -> pause.end() },
        )) {
            val bus = EmergencyStopBus()
            val generation = bus.dispatchGeneration()
            val pause = Mode1UserPause("task", "mars.app", emptySet(), "target.app")
            val retry = Mode1TransientDriftRetry(delayMs = 0L)
            val canContinue = { bus.dispatchGeneration() === generation && pause.isCurrent(0L) }
            assertTrue(canContinue())
            assertFalse(retry.awaitRetry(refusal, true, 3, canContinue) { interruptRun(bus, pause) })
            assertFalse(canContinue())
            assertFalse(retry.awaitRetry(refusal, true, 3, canContinue) { fail<Unit>("control was lost") })
        }
    }
}
