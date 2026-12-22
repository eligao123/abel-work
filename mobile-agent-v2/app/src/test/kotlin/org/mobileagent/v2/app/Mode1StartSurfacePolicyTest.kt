package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Mode1StartSurfacePolicyTest {
    @Test fun startupWaitUsesForegroundAndTargetWindowPhases() {
        val phases = mutableListOf<Mode1StartPhase>()
        var now = 0L
        val result = awaitMode1StartCapture(
            nowNanos = { now },
            isStopped = { false },
            isConnected = { true },
            sleep = { millis -> now += millis * 1_000_000L },
            observe = { phase ->
                phases += phase
                if (phase == Mode1StartPhase.WAITING_FOR_TARGET_WINDOW) {
                    Mode1StartCapture.Ready("surface")
                } else {
                    Mode1StartCapture.Waiting(Mode1StartFailure.TARGET_WINDOW_FILTERED)
                }
            },
            onFirstException = { error("No exceptions expected") },
            onFailure = { _, _, _ -> error("Capture should succeed") },
        )

        assertEquals("surface", result)
        assertTrue(phases.contains(Mode1StartPhase.WAITING_FOR_FOREGROUND_RELEASE))
        assertTrue(phases.contains(Mode1StartPhase.WAITING_FOR_TARGET_WINDOW))
    }

    @Test fun emergencyStopExitsBeforeAnyCaptureAttempt() {
        var captureAttempts = 0
        val error = assertThrows(InterruptedException::class.java) {
            awaitMode1StartCapture<String>(
                nowNanos = { 0L },
                isStopped = { true },
                isConnected = { true },
                sleep = {},
                observe = {
                    captureAttempts++
                    Mode1StartCapture.Waiting(Mode1StartFailure.TARGET_WINDOW_NOT_READY)
                },
                onFirstException = {},
                onFailure = { _, _, _ -> },
            )
        }
        assertTrue(error is InterruptedException)
        assertEquals(0, captureAttempts)
    }

    @Test fun targetWindowDeadlineIsTenSecondsAndFailureIsReportedOnce() {
        var now = 0L
        var failures = 0
        var firstExceptions = 0
        val error = assertThrows(Mode1TaskOrchestrator.Halt::class.java) {
            awaitMode1StartCapture<String>(
                nowNanos = { now },
                isStopped = { false },
                isConnected = { true },
                sleep = { now += it * 1_000_000L },
                observe = { throw IllegalStateException("not ready") },
                onFirstException = { firstExceptions++ },
                onFailure = { reason, phase, errorType ->
                    failures++
                    assertEquals(Mode1StartFailure.TARGET_WINDOW_NOT_READY, reason)
                    assertEquals(Mode1StartPhase.WAITING_FOR_TARGET_WINDOW, phase)
                    assertEquals("IllegalStateException", errorType)
                },
            )
        }
        assertEquals(MODE1_INITIAL_CAPTURE_UNAVAILABLE, error.reason)
        assertEquals(1, failures)
        assertEquals(1, firstExceptions)
        assertEquals(10_000_000_000L, now)
    }

    @Test fun initialCaptureFailureReasonsRemainDistinct() {
        assertEquals(Mode1StartFailure.ACCESSIBILITY_NOT_CONNECTED, Mode1StartFailure.valueOf("ACCESSIBILITY_NOT_CONNECTED"))
        assertEquals(Mode1StartFailure.TARGET_WINDOW_FILTERED, Mode1StartFailure.valueOf("TARGET_WINDOW_FILTERED"))
        assertEquals(Mode1StartFailure.TARGET_WINDOW_NOT_READY, Mode1StartFailure.valueOf("TARGET_WINDOW_NOT_READY"))
        assertTrue(Mode1StartFailure.TARGET_WINDOW_FILTERED != Mode1StartFailure.TARGET_WINDOW_NOT_READY)
    }

    @Test fun anEarlyDisconnectedServiceFailsWithTheConnectionSpecificHaltReason() {
        var now = 0L
        val error = assertThrows(Mode1TaskOrchestrator.Halt::class.java) {
            awaitMode1StartCapture<String>(
                nowNanos = { now },
                isStopped = { false },
                isConnected = { false },
                sleep = { now += it * 1_000_000L },
                observe = { error("Disconnected service must not be observed") },
                onFirstException = {},
                onFailure = { reason, _, _ -> assertEquals(Mode1StartFailure.ACCESSIBILITY_NOT_CONNECTED, reason) },
            )
        }
        assertEquals(MODE1_ACCESSIBILITY_DISCONNECTED, error.reason)
    }

    @Test fun successfulCaptureIsReturnedByIdentity() {
        val marker = Any()
        val result = awaitMode1StartCapture(
            nowNanos = { 0L },
            isStopped = { false },
            isConnected = { true },
            sleep = {},
            observe = { Mode1StartCapture.Ready(marker) },
            onFirstException = {},
            onFailure = { _, _, _ -> error("Capture should succeed") },
        )
        assertSame(marker, result)
    }
}
