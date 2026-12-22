package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.fastbrain.SlowBrainHandoffRequest
import org.mobileagent.v2.app.orchestration.OrchestrationRejection
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.app.voice.VoiceDispatchAttempt

class MainTaskDispatchCoordinatorTest {
    @Test
    fun guiOwnerAndLeaseRejectionPreserveSandboxAndEmergencyBoundaries() {
        assertEquals(GuiExecutionLease.Owner.SANDBOX_DEMO, MainTaskDispatchPolicy.guiOwner(sandbox = true))
        assertEquals(GuiExecutionLease.Owner.MODE1_TASK, MainTaskDispatchPolicy.guiOwner(sandbox = false))
        assertEquals(GuiExecutionLease.BUSY_MESSAGE, MainTaskDispatchPolicy.guiRejectionMessage(emergencyStopped = false))
        assertEquals("HALTED_USER_KILL · 请先重置急停", MainTaskDispatchPolicy.guiRejectionMessage(emergencyStopped = true))

        val bus = EmergencyStopBus()
        val lease = GuiExecutionLease(bus)
        val token = requireNotNull(lease.tryAcquire(GuiExecutionLease.Owner.MODE1_TASK, "session-a"))
        assertEquals(GuiExecutionLease.Owner.MODE1_TASK, lease.currentOwner())
        assertNull(lease.tryAcquire(GuiExecutionLease.Owner.SANDBOX_DEMO, "session-b"))
        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        assertNull(lease.currentOwner())
        assertFalse(lease.isHeld(token))
    }

    @Test
    fun voiceReadinessAcceptsOnlyClearCurrentChannelAndRejectsBusyOrStoppedStates() {
        val ready = voiceInput()
        assertEquals(VoiceDispatchAttempt.ACCEPTED, MainTaskDispatchPolicy.voiceTaskReadiness(ready))
        assertEquals(
            VoiceDispatchAttempt.EMERGENCY_STOPPED,
            MainTaskDispatchPolicy.voiceTaskReadiness(ready.copy(emergencyStopped = true)),
        )
        assertEquals(
            VoiceDispatchAttempt.CHANNEL_UNAVAILABLE,
            MainTaskDispatchPolicy.voiceTaskReadiness(ready.copy(dispatcherCurrent = false)),
        )
        assertEquals(
            VoiceDispatchAttempt.CHANNEL_UNAVAILABLE,
            MainTaskDispatchPolicy.voiceTaskReadiness(ready.copy(accessibilityConnected = false)),
        )
        assertEquals(
            VoiceDispatchAttempt.CHANNEL_UNAVAILABLE,
            MainTaskDispatchPolicy.voiceTaskReadiness(ready.copy(activityResumed = false)),
        )
        assertEquals(
            VoiceDispatchAttempt.ACCEPTED,
            MainTaskDispatchPolicy.voiceTaskReadiness(ready.copy(activityResumed = false, preLaunchedPackage = "shop.app")),
        )
        assertEquals(
            VoiceDispatchAttempt.TASK_BUSY,
            MainTaskDispatchPolicy.voiceTaskReadiness(ready.copy(guiLeaseOwner = GuiExecutionLease.Owner.PRICE_COMPARE)),
        )
        assertEquals(
            VoiceDispatchAttempt.TASK_BUSY,
            MainTaskDispatchPolicy.voiceTaskReadiness(ready.copy(sandboxScanning = true)),
        )
    }

    @Test
    fun workbenchRoutingSelectsFastFirstHopDeviceAndBackgroundChannels() {
        val handoff = handoffRequest()
        assertEquals(
            WorkbenchTaskRoute.MODE1_FAST_FIRST_HOP,
            MainTaskDispatchPolicy.workbenchRoute(OrchestrationTask.Mode1(handoff, runFastBrainFirstHop = true)),
        )
        assertEquals(
            WorkbenchTaskRoute.MODE1_DEVICE_DISPATCH,
            MainTaskDispatchPolicy.workbenchRoute(OrchestrationTask.Mode1(handoff, runFastBrainFirstHop = false)),
        )
        assertEquals(
            WorkbenchTaskRoute.BACKGROUND_TASK,
            MainTaskDispatchPolicy.workbenchRoute(OrchestrationTask.WebResearch("mars", "session-a")),
        )
        assertEquals(
            WorkbenchTaskRoute.BACKGROUND_TASK,
            MainTaskDispatchPolicy.workbenchRoute(OrchestrationTask.PriceCompare("coffee")),
        )
    }

    @Test
    fun slowBrainPreparationBlocksCancellationDeviceRejectionAndUnsafeForeground() {
        val rejection = OrchestrationRejection("MODE1_CHANNEL_UNAVAILABLE", "accessibility unavailable")
        assertEquals(
            PrepareLaunchGate.CANCELLED,
            MainTaskDispatchPolicy.prepareLaunchGate(
                false, sandbox = false, emergencyStopped = false, deviceControlRejection = null,
            ),
        )
        assertEquals(
            PrepareLaunchGate.DEVICE_CONTROL_BLOCKED,
            MainTaskDispatchPolicy.prepareLaunchGate(
                true, sandbox = false, emergencyStopped = false, deviceControlRejection = rejection,
            ),
        )
        assertEquals(
            PrepareLaunchGate.PROCEED,
            MainTaskDispatchPolicy.prepareLaunchGate(
                true, sandbox = true, emergencyStopped = false, deviceControlRejection = rejection,
            ),
        )
        assertEquals(
            PrepareLaunchGate.PROCEED,
            MainTaskDispatchPolicy.prepareLaunchGate(
                true, sandbox = false, emergencyStopped = true, deviceControlRejection = rejection,
            ),
        )

        assertEquals(
            SlowBrainLaunchDecisionKind.CANCEL_EMERGENCY_STOP,
            MainTaskDispatchPolicy.initialLaunchDecision(emergencyStopped = true, activityResumed = true).kind,
        )
        assertEquals(
            SlowBrainLaunchDecisionKind.CANCEL_LEFT_FOREGROUND,
            MainTaskDispatchPolicy.initialLaunchDecision(emergencyStopped = false, activityResumed = false).kind,
        )
        assertTrue(MainTaskDispatchPolicy.initialLaunchDecision(false, true).allowed)
    }

    private fun voiceInput() = VoiceTaskReadinessInput(
        emergencyStopped = false,
        dispatcherCurrent = true,
        callCurrent = true,
        accessibilityConnected = true,
        activityResumed = true,
        preLaunchedPackage = null,
        mode1FirstHopInFlight = false,
        mode1RunThreadActive = false,
        sandboxScanning = false,
        guiLeaseOwner = null,
    )

    private fun handoffRequest() = SlowBrainHandoffRequest(
        originalGoal = "open shop",
        effectiveGoal = "open shop",
        fastBrainCapabilitySummary = "capabilities",
    )
}
