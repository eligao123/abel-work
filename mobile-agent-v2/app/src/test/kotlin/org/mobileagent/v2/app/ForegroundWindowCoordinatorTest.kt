package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx

class ForegroundWindowCoordinatorTest {
    @Test
    fun releaseFallsBackHomeOnlyWithinTheCurrentGeneration() {
        val fallbackBus = EmergencyStopBus()
        var moved = 0
        var homed = 0
        coordinator(
            bus = fallbackBus,
            moveTaskToBack = { moved++; false },
            performHome = { homed++; true },
        ).releaseForegroundForStart()
        assertEquals(1, moved)
        assertEquals(1, homed)

        val generationBus = EmergencyStopBus()
        val generation = requireNotNull(generationBus.dispatchGeneration())
        var guardedMoves = 0
        var guardedHomes = 0
        val guarded = coordinator(
            bus = generationBus,
            generation = generation,
            moveTaskToBack = { guardedMoves++; false },
            performHome = { guardedHomes++; true },
        )
        guarded.releaseForegroundForStart()
        assertEquals(1, guardedMoves)
        assertEquals(1, guardedHomes)

        generationBus.reset()
        guarded.releaseForegroundForStart()
        assertEquals(1, guardedMoves)
        assertEquals(1, guardedHomes)

        val stoppedBus = EmergencyStopBus()
        val stoppedGeneration = requireNotNull(stoppedBus.dispatchGeneration())
        var stoppedMoves = 0
        var stoppedHomes = 0
        val stopped = coordinator(
            bus = stoppedBus,
            generation = stoppedGeneration,
            moveTaskToBack = { stoppedMoves++; false },
            performHome = { stoppedHomes++; true },
        )
        stoppedBus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        stopped.releaseForegroundForStart()
        assertEquals(0, stoppedMoves)
        assertEquals(0, stoppedHomes)
    }

    @Test
    fun observeStepCaptureRetriesOnlyMissingActiveWindowAndChecksStopFirst() {
        var attempts = 0
        val expected = capture("target.app")
        val result = coordinator(
            observeCapture = {
                attempts++
                if (attempts == 1) throw IllegalStateException("No active accessibility window")
                expected
            },
        ).observeStepCapture(sandbox = false)

        assertTrue(result === expected)
        assertEquals(2, attempts)

        val stoppedBus = EmergencyStopBus()
        val stopped = coordinator(bus = stoppedBus)
        stoppedBus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        assertThrows(InterruptedException::class.java) { stopped.observeStepCapture(sandbox = false) }
    }

    @Test
    fun awaitStartSurfaceKeepsFallbackDisabledUntilForegroundReleaseWindowEnds() {
        var now = 0L
        val fallbackFlags = mutableListOf<Boolean>()
        val expected = capture("target.app")
        val result = coordinator(
            nowNanos = { now },
            sleep = { now += 1_000_000_000L },
            observeStartCapture = { allowTopApplicationFallback, preferredPackage ->
                fallbackFlags += allowTopApplicationFallback
                assertEquals("target.app", preferredPackage)
                if (allowTopApplicationFallback) Mode1StartCapture.Ready(expected)
                else Mode1StartCapture.Waiting(Mode1StartFailure.TARGET_WINDOW_NOT_READY)
            },
        ).awaitStartSurface(sandbox = false, preferredPackage = "target.app")

        assertTrue(result === expected)
        assertEquals(listOf(false, false, true), fallbackFlags)
    }

    @Test
    fun restoreAfterPauseUsesTheCoordinatorCaptureWithoutRelaunching() {
        val pause = Mode1UserPause("task", "mars.app", emptySet(), "target.app")
        pause.activate(0L)
        val epoch = requireNotNull(pause.pauseForHumanHandoff("permission", "target.app", pause.snapshot.epoch))
        pause.requestResume(epoch)

        val restored = coordinator(observeCapture = { capture("target.app") }).restoreAfterPause(
            pause = pause,
            taskActive = { true },
            launch = { _, _ -> error("the restored target surface must not relaunch the app") },
        )

        assertTrue(restored)
        assertEquals(Mode1UserPause.State.RUNNING, pause.snapshot.state)
    }

    private fun coordinator(
        bus: EmergencyStopBus = EmergencyStopBus(),
        generation: Any = requireNotNull(bus.dispatchGeneration()),
        postToMain: (() -> Unit) -> Unit = { it() },
        activityIsCurrentAndForeground: () -> Boolean = { true },
        moveTaskToBack: () -> Boolean = { true },
        canPerformHomeFallback: () -> Boolean = { true },
        performHome: () -> Boolean = { true },
        requireAccessibility: () -> Unit = {},
        isAccessibilityConnected: () -> Boolean = { true },
        observeCapture: () -> Mode1Capture = { capture("target.app") },
        observeStartCapture: (Boolean, String?) -> Mode1StartCapture<Mode1Capture> = { _, _ ->
            Mode1StartCapture.Ready(capture("target.app"))
        },
        isSandboxTargetReady: (Mode1Capture) -> Boolean = { true },
        nowNanos: () -> Long = { 0L },
        sleep: (Long) -> Unit = {},
    ): ForegroundWindowCoordinator = ForegroundWindowCoordinator(
        bindings = ForegroundWindowBindings(
            emergencyStopBus = bus,
            taskGeneration = generation,
            postToMain = postToMain,
            activityIsCurrentAndForeground = activityIsCurrentAndForeground,
            moveTaskToBack = moveTaskToBack,
            canPerformHomeFallback = canPerformHomeFallback,
            performHome = performHome,
            requireAccessibility = requireAccessibility,
            isAccessibilityConnected = isAccessibilityConnected,
            observeCapture = observeCapture,
            observeStartCapture = observeStartCapture,
            isSandboxTargetReady = isSandboxTargetReady,
        ),
        nowNanos = nowNanos,
        sleep = sleep,
    )

    private fun capture(packageName: String): Mode1Capture = Mode1Capture(
        ObservedSurface(
            captureId = "capture-$packageName",
            monotonicNanos = 0L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = packageName,
            viewportWidthPx = 200,
            viewportHeightPx = 200,
            isSecureFlagSuspected = false,
            nodes = listOf(PrunedNode("target", text = "target", bounds = RectPx(0, 0, 40, 40), clickable = true)),
            surfaceFingerprint = "surface-$packageName",
        ),
        rawTextBytes = ByteArray(0),
    )
}
