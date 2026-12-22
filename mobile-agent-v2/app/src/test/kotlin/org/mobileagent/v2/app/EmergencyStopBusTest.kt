package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.SessionState
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.RectPx
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class EmergencyStopBusTest {
    @Test
    fun `single volume down does not trigger`() {
        var triggered = 0
        val detector = VolumeDownDoubleTapDetector { triggered++ }
        assertFalse(detector.onKeyDown(VolumeDownDoubleTapDetector.KEYCODE_VOLUME_DOWN, 100L))
        assertEquals(0, triggered)
    }

    @Test
    fun `volume down double tap within 450 milliseconds triggers immediately`() {
        var triggered = 0
        val detector = VolumeDownDoubleTapDetector { triggered++ }
        detector.onKeyDown(VolumeDownDoubleTapDetector.KEYCODE_VOLUME_DOWN, 100L)
        detector.onKeyDown(VolumeDownDoubleTapDetector.KEYCODE_VOLUME_DOWN, 550L)
        assertEquals(1, triggered)
    }

    @Test
    fun `volume down taps beyond window do not trigger`() {
        var triggered = 0
        val detector = VolumeDownDoubleTapDetector { triggered++ }
        detector.onKeyDown(VolumeDownDoubleTapDetector.KEYCODE_VOLUME_DOWN, 100L)
        detector.onKeyDown(VolumeDownDoubleTapDetector.KEYCODE_VOLUME_DOWN, 551L)
        assertEquals(0, triggered)
    }

    @Test
    fun `another thread can reset the detector during the double tap callback`() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            var resetCompleted = false
            lateinit var detector: VolumeDownDoubleTapDetector
            detector = VolumeDownDoubleTapDetector {
                executor.submit { detector.reset() }.get(2, TimeUnit.SECONDS)
                resetCompleted = true
            }
            detector.onKeyDown(VolumeDownDoubleTapDetector.KEYCODE_VOLUME_DOWN, 100L)
            detector.onKeyDown(VolumeDownDoubleTapDetector.KEYCODE_VOLUME_DOWN, 200L)
            assertTrue(resetCompleted)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `reset discards a pending volume down tap`() {
        var triggered = 0
        val detector = VolumeDownDoubleTapDetector { triggered++ }
        detector.onKeyDown(VolumeDownDoubleTapDetector.KEYCODE_VOLUME_DOWN, 100L)
        detector.reset()
        detector.onKeyDown(VolumeDownDoubleTapDetector.KEYCODE_VOLUME_DOWN, 200L)
        assertEquals(0, triggered)
        detector.onKeyDown(VolumeDownDoubleTapDetector.KEYCODE_VOLUME_DOWN, 300L)
        assertEquals(1, triggered)
    }

    @Test
    fun `trigger kills bound session and records source`() {
        val controller = AntiDowngradeSessionController.mode1(
            observer = object : ScreenObserver {
                override fun observe() = surface()
            },
            actuator = object : InputActuator {
                override fun execute(proposal: ActionProposal) = ActionExecutionResult(true)
            },
        )
        controller.start()
        val bus = EmergencyStopBus { 123_456L }
        bus.bindSession(controller)
        val snapshot = bus.triggerKill(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP)
        assertTrue(bus.isKilled())
        assertEquals(SessionState.HALTED_USER_KILL, controller.state)
        assertEquals(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP, snapshot.source)
        assertEquals(123_456L, snapshot.triggeredAtNanos)
    }

    @Test
    fun `binding a session after kill immediately kills it`() {
        val bus = EmergencyStopBus { 10L }
        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        val controller = AntiDowngradeSessionController.mode1(
            observer = object : ScreenObserver {
                override fun observe() = surface()
            },
            actuator = object : InputActuator {
                override fun execute(proposal: ActionProposal) = ActionExecutionResult(true)
            },
        )
        controller.start()
        bus.bindSession(controller)
        assertEquals(SessionState.HALTED_USER_KILL, controller.state)
        assertNotNull(bus.snapshot().source)
    }

    @Test
    fun `reset only permits dispatches from the new generation`() {
        val bus = EmergencyStopBus()
        val previous = bus.dispatchGeneration()
        assertNotNull(previous)
        bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
        assertNull(bus.dispatchGeneration())
        bus.reset()
        val current = bus.dispatchGeneration()
        assertNotNull(current)
        assertNotSame(previous, current)
    }

    @Test
    fun `activity emergency listener interrupts a waiting run before refreshing status`() {
        val bus = EmergencyStopBus()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val worker = Thread {
            entered.countDown()
            try {
                release.await()
            } catch (_: InterruptedException) {
                interrupted.countDown()
            }
        }
        var statusRefreshed = false
        val listener = emergencyRunListener(bus, { worker }) {
            statusRefreshed = interrupted.await(1, TimeUnit.SECONDS)
        }
        bus.addListener(listener)
        worker.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
            assertTrue(statusRefreshed)
        } finally {
            release.countDown()
            worker.join(2_000)
            bus.removeListener(listener)
        }
    }

    @Test
    fun `emergency stop reaches terminal state while a platform call is blocked`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val controller = AntiDowngradeSessionController.mode1(
            observer = object : ScreenObserver {
                override fun observe() = surface()
            },
            actuator = object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return ActionExecutionResult(true)
                }
            },
        )
        val bus = EmergencyStopBus()
        bus.bindSession(controller)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val proposal = ActionProposal("action", "session", "capture", Long.MAX_VALUE, ActionKind.TAP)
            val step = executor.submit { controller.step(surface(), proposal) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            executor.submit { bus.triggerKill(EmergencyStopSource.FLOATING_PILL) }.get(1, TimeUnit.SECONDS)
            assertEquals(SessionState.HALTED_USER_KILL, controller.state)
            assertFalse(step.isDone)
            release.countDown()
            step.get(2, TimeUnit.SECONDS)
            bus.reset()
            assertFalse(bus.isKilled())
            assertEquals(SessionState.HALTED_USER_KILL, controller.start().state)
            assertFalse(controller.step(surface(), proposal).executed)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `emergency stop critical section blocks new submissions after kill without deadlocking in-flight gesture wait`() {
        val bus = EmergencyStopBus()
        val generation = requireNotNull(bus.dispatchGeneration())
        val gestureSubmitted = CountDownLatch(1)
        val killReturned = AtomicBoolean(false)
        val submittedAfterKill = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(5)
        try {
            // Worker A submits an OS gesture and then waits for callback outside the dispatch lock.
            val inFlightGesture = pool.submit<ActionExecutionResult> {
                awaitGestureResult(bus, generation, Long.MAX_VALUE, { 0L }) {
                    gestureSubmitted.countDown()
                    true
                }
            }
            assertTrue(gestureSubmitted.await(2, TimeUnit.SECONDS))

            // Concurrent submitters attempt dispatch while triggerKill fires.
            val stopLoad = AtomicBoolean(false)
            val submitters = List(3) {
                pool.submit {
                    while (!stopLoad.get()) {
                        bus.withDispatchGuard(generation) {
                            if (killReturned.get()) {
                                submittedAfterKill.incrementAndGet()
                            }
                            true
                        }
                    }
                }
            }

            // triggerKill must not deadlock against Worker A's callback wait.
            pool.submit { bus.triggerKill(EmergencyStopSource.FLOATING_PILL) }.get(2, TimeUnit.SECONDS)
            killReturned.set(true)

            // No further OS submission may succeed once triggerKill has returned.
            repeat(50) {
                val allowed = bus.withDispatchGuard(generation) {
                    submittedAfterKill.incrementAndGet()
                    true
                }
                assertNull(allowed)
            }
            stopLoad.set(true)
            submitters.forEach { it.get(2, TimeUnit.SECONDS) }

            val outcome = inFlightGesture.get(2, TimeUnit.SECONDS)
            assertFalse(outcome.executed)
            assertTrue(outcome.outcomeUnknown)
            assertEquals(0, submittedAfterKill.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `triggerKill completes immediately while a synchronous dispatch call is blocked`() {
        val bus = EmergencyStopBus()
        val generation = requireNotNull(bus.dispatchGeneration())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val syncCall = pool.submit<EmergencyStopBus.SyncDispatchOutcome<Boolean>> {
                bus.withSyncDispatchGuard(generation) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    true
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(1, bus.inFlightSyncDispatchCount())

            // triggerKill must NOT wait for the blocked synchronous IPC to return.
            val snapshot = pool.submit<EmergencyStopSnapshot> {
                bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
            }.get(1, TimeUnit.SECONDS)
            assertTrue(snapshot.killed)
            assertTrue(bus.isKilled())
            assertFalse(syncCall.isDone)

            // New sync calls for the killed generation are refused immediately.
            val refused = bus.withSyncDispatchGuard(generation) { error("must not run after kill") }
            assertFalse(refused.admitted)

            release.countDown()
            val outcome = syncCall.get(2, TimeUnit.SECONDS)
            assertTrue(outcome.admitted)
            assertTrue(outcome.interruptedByStop)
            assertEquals(0, bus.inFlightSyncDispatchCount())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `fast app launcher bound to task dispatch generation rejects post-kill and post-reset calls`() {
        val bus = EmergencyStopBus()
        val taskGeneration = requireNotNull(bus.dispatchGeneration())
        val target = FastAppLauncher.Target("com.android.settings", "Settings", "Settings", settings = true)
        var starts = 0
        val launcher = FastAppLauncher(
            ownPackageName = "org.mobileagent.v2.app",
            settingsTarget = { target },
            installedTargets = { emptyList() },
            emergencyKilled = { bus.dispatchGeneration() !== taskGeneration },
            dispatchGuard = { submit ->
                val outcome = bus.withSyncDispatchGuard(taskGeneration, submit)
                outcome.admitted && outcome.value == true && !outcome.interruptedByStop
            },
            start = {
                starts++
                true
            },
        )
        assertTrue(launcher.launch(target))
        assertEquals(1, starts)

        bus.triggerKill(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP)
        assertFalse(launcher.launch(target))
        assertEquals(1, starts)

        // Even after bus.reset(), the stale taskGeneration remains permanently rejected.
        bus.reset()
        assertFalse(launcher.launch(target))
        assertEquals(1, starts)
    }

    private fun surface() = ObservedSurface(
        captureId = "capture",
        monotonicNanos = 1L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = "org.mobileagent.v2.app",
        viewportWidthPx = 100,
        viewportHeightPx = 100,
        isSecureFlagSuspected = false,
        nodes = listOf(org.mobileagent.v2.spi.PrunedNode("n0", bounds = RectPx(0, 0, 20, 20))),
        surfaceFingerprint = "fp",
    )
}
