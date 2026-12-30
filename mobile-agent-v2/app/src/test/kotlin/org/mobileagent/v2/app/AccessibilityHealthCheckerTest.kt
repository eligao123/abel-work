package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AccessibilityHealthCheckerTest {

    @Test
    fun mode1ExecutionIsActiveForWorkerFirstHopOrRunningFlag() {
        assertFalse(isMode1ExecutionActive(false, false, false))
        assertTrue(isMode1ExecutionActive(true, false, false))
        assertTrue(isMode1ExecutionActive(false, true, false))
        assertTrue(isMode1ExecutionActive(false, false, true))
    }

    @Test
    fun probeLogDeduplicatorSuppressesRepeatedIdenticalStatesUntilTransitionOrReset() {
        val dedup = ProbeLogDeduplicator()

        assertTrue(dedup.shouldLog(AccessibilityHealthChecker.State.CONNECTED))
        assertFalse(dedup.shouldLog(AccessibilityHealthChecker.State.CONNECTED))
        assertFalse(dedup.shouldLog(AccessibilityHealthChecker.State.CONNECTED))

        // Transitioning to DISABLED logs immediately
        assertTrue(dedup.shouldLog(AccessibilityHealthChecker.State.DISABLED))
        assertFalse(dedup.shouldLog(AccessibilityHealthChecker.State.DISABLED))

        // Reset clears prior state so identical state logs once more
        dedup.reset()
        assertTrue(dedup.shouldLog(AccessibilityHealthChecker.State.DISABLED))
        assertFalse(dedup.shouldLog(AccessibilityHealthChecker.State.DISABLED))
    }

    @Test
    fun classifyProcessExitDetectsSamsungRkAronAndOtherReasons() {
        val rkAron = AccessibilityHealthChecker.classifyProcessExit(
            reason = 10,
            subreason = 21,
            description = "stop com.termux due to RK-Aron",
            timestampMs = 1234L,
        )
        assertEquals(ProcessExitKind.FORCE_STOPPED, rkAron.kind)
        assertEquals("RK_ARON", rkAron.tag)
        assertEquals(1234L, rkAron.timestampMs)

        // Subreason omitted by some ROMs still matches description
        val rkAronDescOnly = AccessibilityHealthChecker.classifyProcessExit(
            reason = 10,
            subreason = 0,
            description = "stop com.termux due to RK-Aron",
        )
        assertEquals(ProcessExitKind.FORCE_STOPPED, rkAronDescOnly.kind)
        assertEquals("RK_ARON", rkAronDescOnly.tag)

        val pkgUpdated = AccessibilityHealthChecker.classifyProcessExit(16, 0, "KillDueToPackageUpdate")
        assertEquals(ProcessExitKind.PACKAGE_UPDATED, pkgUpdated.kind)

        val lowMem = AccessibilityHealthChecker.classifyProcessExit(3, 0, "low memory")
        assertEquals(ProcessExitKind.LOW_MEMORY, lowMem.kind)
        val userStopped = AccessibilityHealthChecker.classifyProcessExit(11, 0, "user stopped")
        assertEquals(ProcessExitKind.NORMAL_OR_UNKNOWN, userStopped.kind)

        val crash = AccessibilityHealthChecker.classifyProcessExit(4, 0, "fatal crash")
        assertEquals(ProcessExitKind.NATIVE_OR_SELF_EXIT, crash.kind)

        val other = AccessibilityHealthChecker.classifyProcessExit(0, 0, "unknown")
        assertEquals(ProcessExitKind.NORMAL_OR_UNKNOWN, other.kind)
    }

    @Test
    fun recoveryBarShowsOneTapBatteryBannerWhenConnectedWithoutWhitelist() {
        val bar = AccessibilityRecoveryBarState()

        val connectedNoWhitelist = bar.banner(
            state = AccessibilityHealthChecker.State.CONNECTED,
            foreground = true,
            connectionChanged = false,
            batteryOptimizationIgnored = false,
            lastForceStopSuspected = false,
        )
        assertNotNull(connectedNoWhitelist)
        assertEquals(AccessibilityRecoveryBarState.RecoveryAction.BATTERY_KEEP_ALIVE, connectedNoWhitelist!!.action)
        assertTrue(connectedNoWhitelist.text.contains("不受限制"))

        val connectedWhitelisted = bar.banner(
            state = AccessibilityHealthChecker.State.CONNECTED,
            foreground = true,
            connectionChanged = false,
            batteryOptimizationIgnored = true,
            lastForceStopSuspected = false,
        )
        assertNull(connectedWhitelisted)

        val disabledForceStop = bar.banner(
            state = AccessibilityHealthChecker.State.DISABLED,
            foreground = true,
            connectionChanged = true,
            batteryOptimizationIgnored = false,
            lastForceStopSuspected = true,
            previouslyEnabled = true,
        )
        assertNotNull(disabledForceStop)
        assertEquals(AccessibilityRecoveryBarState.RecoveryAction.ACCESSIBILITY_SETTINGS, disabledForceStop!!.action)
        assertTrue(disabledForceStop.text.contains("强停"))
        assertTrue(disabledForceStop.compactText.contains("强停"))
    }

    @Test
    fun disabledBannerAttributesForceStopOnlyWhenAccessibilityWasPreviouslyEnabled() {
        val neverEnabled = AccessibilityRecoveryBarState().banner(
            state = AccessibilityHealthChecker.State.DISABLED,
            foreground = true,
            connectionChanged = true,
            batteryOptimizationIgnored = true,
            lastForceStopSuspected = true,
            previouslyEnabled = false,
        )
        assertNotNull(neverEnabled)
        assertTrue(neverEnabled!!.text.contains("帮您操作其他应用前，需要打开 Abel 无障碍服务。"))
        assertFalse(neverEnabled.text.contains("强停"))
        assertFalse(neverEnabled.compactText.contains("强停"))
        assertEquals("跨应用操作需开启无障碍服务　去设置 ›", neverEnabled.compactText)

        val previouslyEnabled = AccessibilityRecoveryBarState().banner(
            state = AccessibilityHealthChecker.State.DISABLED,
            foreground = true,
            connectionChanged = true,
            batteryOptimizationIgnored = true,
            lastForceStopSuspected = true,
            previouslyEnabled = true,
        )
        assertNotNull(previouslyEnabled)
        assertTrue(previouslyEnabled!!.text.contains("最近一次进程退出记录为强停"))
        assertTrue(previouslyEnabled.compactText.contains("强停"))

        val previouslyEnabledButNotForceStopped = AccessibilityRecoveryBarState().banner(
            state = AccessibilityHealthChecker.State.DISABLED,
            foreground = true,
            connectionChanged = true,
            batteryOptimizationIgnored = true,
            lastForceStopSuspected = false,
            previouslyEnabled = true,
        )
        assertNotNull(previouslyEnabledButNotForceStopped)
        assertFalse(previouslyEnabledButNotForceStopped!!.text.contains("强停"))
    }
}
