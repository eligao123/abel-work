package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.fastbrain.FastBrainRouteOutcome

class SlowBrainLaunchGuardTest {

    @Test
    fun fastBrainHandoffWithPreLaunchedPackageAllowsSlowBrainTakeoverInBackground() {
        val bus = EmergencyStopBus(monotonicNanos = { 1_000L })

        val decision = SlowBrainLaunchGuard.evaluate(
            routeOutcome = FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN,
            emergencyStopped = bus.isKilled(),
            isActivityForeground = false,
            preLaunchedPackage = "com.sankuai.meituan",
            servicePromoted = true,
            accessibilityConnected = true,
        )

        assertTrue(decision.allowed, "Valid FastBrain pre-launch handoff must proceed even when MainActivity is paused")
        assertEquals(SlowBrainLaunchDecisionKind.ALLOW, decision.kind)
        assertTrue(decision.backgroundHandoffExempted)
        assertNull(decision.failureMessage)
    }

    @Test
    fun normalDirectLaunchWithoutPreLaunchedPackageCancelsWhenActivityLeftForeground() {
        val bus = EmergencyStopBus(monotonicNanos = { 2_000L })

        val directDecision = SlowBrainLaunchGuard.evaluate(
            routeOutcome = FastBrainRouteOutcome.NOT_MATCHED,
            emergencyStopped = bus.isKilled(),
            isActivityForeground = false,
            preLaunchedPackage = null,
            servicePromoted = true,
            accessibilityConnected = true,
        )
        assertFalse(directDecision.allowed)
        assertEquals(SlowBrainLaunchDecisionKind.CANCEL_LEFT_FOREGROUND, directDecision.kind)
        assertFalse(directDecision.backgroundHandoffExempted)
        assertEquals(SlowBrainLaunchGuard.REASON_LEFT_FOREGROUND, directDecision.failureMessage)

        val handoffWithoutPackage = SlowBrainLaunchGuard.evaluate(
            routeOutcome = FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN,
            emergencyStopped = bus.isKilled(),
            isActivityForeground = false,
            preLaunchedPackage = "   ",
            servicePromoted = true,
            accessibilityConnected = true,
        )
        assertFalse(handoffWithoutPackage.allowed, "Blank preLaunchedPackage must NOT bypass foreground protection")
        assertEquals(SlowBrainLaunchDecisionKind.CANCEL_LEFT_FOREGROUND, handoffWithoutPackage.kind)
        assertEquals(SlowBrainLaunchGuard.REASON_LEFT_FOREGROUND, handoffWithoutPackage.failureMessage)
    }

    @Test
    fun emergencyStopAlwaysBlocksEvenWhenFastBrainPreLaunchedPackageIsPresent() {
        val bus = EmergencyStopBus(monotonicNanos = { 3_000L })
        bus.triggerKill(EmergencyStopSource.FLOATING_PILL)

        val decision = SlowBrainLaunchGuard.evaluate(
            routeOutcome = FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN,
            emergencyStopped = bus.isKilled(),
            isActivityForeground = false,
            preLaunchedPackage = "com.sankuai.meituan",
            servicePromoted = true,
            accessibilityConnected = true,
        )

        assertFalse(decision.allowed, "EmergencyStopBus must always override background handoff exemption")
        assertEquals(SlowBrainLaunchDecisionKind.CANCEL_EMERGENCY_STOP, decision.kind)
        assertFalse(decision.backgroundHandoffExempted)
        assertEquals(SlowBrainLaunchGuard.REASON_EMERGENCY_STOP, decision.failureMessage)
    }

    @Test
    fun initialDispatchRequiresForegroundAndNoEmergencyStopBeforeFirstHopRuns() {
        val bus = EmergencyStopBus(monotonicNanos = { 4_000L })

        val backgroundRejected = SlowBrainLaunchGuard.evaluateInitialDispatch(
            emergencyStopped = bus.isKilled(),
            isActivityForeground = false,
        )
        assertFalse(backgroundRejected.allowed)
        assertEquals(SlowBrainLaunchDecisionKind.CANCEL_LEFT_FOREGROUND, backgroundRejected.kind)
        assertEquals(SlowBrainLaunchGuard.REASON_LEFT_FOREGROUND, backgroundRejected.failureMessage)

        val foregroundAllowed = SlowBrainLaunchGuard.evaluateInitialDispatch(
            emergencyStopped = bus.isKilled(),
            isActivityForeground = true,
        )
        assertTrue(foregroundAllowed.allowed)
        assertEquals(SlowBrainLaunchDecisionKind.ALLOW, foregroundAllowed.kind)

        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        val killedRejected = SlowBrainLaunchGuard.evaluateInitialDispatch(
            emergencyStopped = bus.isKilled(),
            isActivityForeground = true,
        )
        assertFalse(killedRejected.allowed)
        assertEquals(SlowBrainLaunchDecisionKind.CANCEL_EMERGENCY_STOP, killedRejected.kind)
        assertEquals(SlowBrainLaunchGuard.REASON_EMERGENCY_STOP_START, killedRejected.failureMessage)
    }

    @Test
    fun overlayAndAccessibilityGuardsRemainEnforcedDuringBackgroundHandoff() {
        val missingOverlay = SlowBrainLaunchGuard.evaluate(
            routeOutcome = FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN,
            emergencyStopped = false,
            isActivityForeground = false,
            preLaunchedPackage = "com.sankuai.meituan",
            servicePromoted = false,
            serviceFailureReason = "FOREGROUND_START_FAILED",
            accessibilityConnected = true,
        )
        assertFalse(missingOverlay.allowed)
        assertEquals(SlowBrainLaunchDecisionKind.CANCEL_OVERLAY_NOT_PROMOTED, missingOverlay.kind)
        assertEquals("前台急停服务启动失败 · FOREGROUND_START_FAILED", missingOverlay.failureMessage)

        val disconnectedA11y = SlowBrainLaunchGuard.evaluate(
            routeOutcome = FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN,
            emergencyStopped = false,
            isActivityForeground = false,
            preLaunchedPackage = "com.sankuai.meituan",
            servicePromoted = true,
            accessibilityConnected = false,
        )
        assertFalse(disconnectedA11y.allowed)
        assertEquals(SlowBrainLaunchDecisionKind.CANCEL_ACCESSIBILITY_DISCONNECTED, disconnectedA11y.kind)
        assertEquals(SlowBrainLaunchGuard.REASON_ACCESSIBILITY_DISCONNECTED, disconnectedA11y.failureMessage)
    }
}
