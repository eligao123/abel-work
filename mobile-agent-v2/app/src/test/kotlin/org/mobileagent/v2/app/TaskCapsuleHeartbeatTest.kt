package org.mobileagent.v2.app

import android.view.WindowManager.LayoutParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TaskCapsuleHeartbeatTest {
    @Test
    fun `accessibility service takes over the only capsule and fallback replays state after unbind`() {
        var now = 100L
        val state = TaskCapsuleState { now }
        val accessibility = Any()
        val foreground = Any()
        var existing: TaskCapsuleHost<Any>? = null
        var pending: Runnable? = null
        var label = ""
        var flags = 0
        val baseFlags = LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val operations = mutableListOf<String>()
        val heartbeat = TaskCapsuleHeartbeat(
            nowMillis = { now },
            schedule = { callback, _ ->
                assertNull(pending)
                pending = callback
            },
            cancel = { pending = null },
            render = { _, text -> label = text },
        )
        val hosts = TaskCapsuleHosts<Any>(
            attach = { host, snapshot ->
                assertNull(existing)
                existing = host
                operations += "attach ${host.windowType}"
                label = snapshot.phase.label()
                flags = taskWindowFlags(baseFlags, snapshot.keepScreenOn)
            },
            detach = {
                operations += "detach ${checkNotNull(existing).windowType}"
                existing = null
                flags = 0
                heartbeat.stop()
            },
            replay = { snapshot ->
                flags = taskWindowFlags(baseFlags, snapshot.keepScreenOn)
                true
            },
        )
        fun render(access: Any?, fallback: Any?): Boolean {
            val snapshot = state.snapshot(killed = false)
            val attached = hosts.reconcile(snapshot, access, fallback)
            if (attached) heartbeat.show(snapshot.phase, snapshot.startedAtMillis)
            return attached
        }

        state.setVisible(true)
        assertTrue(render(null, foreground))
        assertSame(foreground, existing?.owner)
        assertEquals(LayoutParams.TYPE_APPLICATION_OVERLAY, existing?.windowType)
        assertEquals("待命 · 急停", label)

        state.setKeepScreenOn(enabled = true, killed = false)
        state.publish(TaskCapsulePhase.SlowBrain(2))
        now += 2_300L
        assertTrue(render(accessibility, foreground))
        assertSame(accessibility, existing?.owner)
        assertEquals(LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, existing?.windowType)
        assertEquals("S2 慢脑中 2s · 急停", label)
        assertEquals(baseFlags or LayoutParams.FLAG_KEEP_SCREEN_ON, flags)
        assertTrue(render(accessibility, null))
        assertEquals(3, operations.size)

        state.publish(TaskCapsulePhase.Executing(2, "CLICK(42,17)"))
        state.setKeepScreenOn(enabled = false, killed = false)
        assertTrue(render(null, foreground))
        assertSame(foreground, existing?.owner)
        assertEquals("S2 CLICK(42,17) · 急停", label)
        assertEquals(baseFlags, flags)
        assertNull(pending)

        assertFalse(render(null, null))
        assertFalse(render(null, null))
        assertNull(existing)
        assertNull(pending)
        assertEquals(
            listOf("attach 2038", "detach 2038", "attach 2032", "detach 2032", "attach 2038", "detach 2038"),
            operations,
        )
    }

    @Test
    fun `a failed detach cannot attach a second capsule`() {
        val oldHost = Any()
        val newHost = Any()
        val attached = mutableListOf<Any>()
        var detachFails = true
        val hosts = TaskCapsuleHosts<Any>(
            attach = { host, _ -> attached += host.owner },
            detach = {
                check(!detachFails) { "Window still attached" }
                attached.clear()
            },
            replay = { true },
        )
        val state = TaskCapsuleSnapshot(visible = true)
        assertTrue(hosts.reconcile(state, null, oldHost))
        assertThrows(IllegalStateException::class.java) { hosts.reconcile(state, newHost, oldHost) }
        assertEquals(listOf(oldHost), attached)
        detachFails = false
        assertTrue(hosts.reconcile(state, newHost, oldHost))
        assertEquals(listOf(newHost), attached)
    }

    @Test
    fun `late attachment replays the latest stage elapsed time and keep screen request`() {
        var now = 100L
        val taskState = TaskCapsuleState { now }
        taskState.setVisible(true)
        taskState.publish(TaskCapsulePhase.Capturing(2))
        taskState.setKeepScreenOn(enabled = true, killed = false)
        now = 1_000L
        taskState.publish(TaskCapsulePhase.SlowBrain(2))
        now = 3_300L
        taskState.publish(TaskCapsulePhase.SlowBrain(2))

        val attached = taskState.snapshot(killed = false)
        var label = ""
        val heartbeat = TaskCapsuleHeartbeat(
            nowMillis = { now },
            schedule = { _, delay -> assertEquals(700L, delay) },
            cancel = {},
            render = { _, text -> label = text },
        )
        heartbeat.show(attached.phase, attached.startedAtMillis)
        assertEquals("S2 慢脑中 2s · 急停", label)
        assertTrue(attached.visible)
        assertEquals(LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_KEEP_SCREEN_ON,
            taskWindowFlags(LayoutParams.FLAG_NOT_FOCUSABLE, attached.keepScreenOn))

        val killedBeforeAttach = taskState.snapshot(killed = true)
        heartbeat.show(killedBeforeAttach.phase, killedBeforeAttach.startedAtMillis)
        assertEquals("已急停 · 需重置", label)
        assertFalse(killedBeforeAttach.keepScreenOn)
        taskState.setKeepScreenOn(enabled = false, killed = true)
        taskState.setVisible(false)
        assertFalse(taskState.snapshot(killed = false).keepScreenOn)
        assertFalse(taskState.snapshot(killed = false).visible)
    }

    @Test
    fun `capsule displays each task stage and final outcome`() {
        assertEquals("待命 · 急停", TaskCapsulePhase.Idle.label())
        assertEquals("S1 采集中 · 急停", TaskCapsulePhase.Capturing(1).label())
        assertEquals("S1 直达启动 · 急停", TaskCapsulePhase.Launching(1).label())
        assertEquals("S2 CLICK(540,1180) · 急停", TaskCapsulePhase.Executing(2, "CLICK(540,1180)").label())
        assertEquals("S3 待指纹审批 · 急停", TaskCapsulePhase.AwaitingApproval(3).label())
        assertEquals("已完成 · 急停", TaskCapsulePhase.Finished(taskCapsuleOutcome(false, true)).label())
        assertEquals("已拦截 · 急停", TaskCapsulePhase.Finished(taskCapsuleOutcome(false, false)).label())
        assertEquals("已停止 · 急停", TaskCapsulePhase.Finished(taskCapsuleOutcome(true, true)).label())
    }

    @Test
    fun `slow brain refreshes every second and cancels its timer on response error and stop`() {
        val endings = listOf(
            TaskCapsulePhase.Capturing(1) to "S1 采集中 · 急停",
            TaskCapsulePhase.Finished(TaskCapsulePhase.Outcome.BLOCKED) to "已拦截 · 急停",
            TaskCapsulePhase.Halted to "已急停 · 需重置",
        )
        for ((ending, expected) in endings) {
            var clock = 100L
            var pending: Runnable? = null
            var label = ""
            val heartbeat = TaskCapsuleHeartbeat(
                nowMillis = { clock },
                schedule = { runnable, delay ->
                    assertEquals(1_000L, delay)
                    assertNull(pending)
                    pending = runnable
                },
                cancel = { runnable -> if (pending === runnable) pending = null },
                render = { _, text -> label = text },
            )

            heartbeat.show(TaskCapsulePhase.SlowBrain(1))
            assertEquals("S1 慢脑中 0s · 急停", label)
            val tick = checkNotNull(pending)
            pending = null
            clock += 1_000L
            tick.run()
            assertEquals("S1 慢脑中 1s · 急停", label)

            heartbeat.show(ending)
            assertEquals(expected, label)
            assertNull(pending)
            tick.run()
            assertEquals(expected, label)
            assertNull(pending)

            heartbeat.show(TaskCapsulePhase.SlowBrain(2))
            heartbeat.stop()
            assertNull(pending)
        }
    }

    @Test
    fun `bus hides pending task updates until reset returns the capsule to idle`() {
        val bus = EmergencyStopBus()
        val state = TaskCapsuleState { 500L }
        bus.addListener(state::clearTask)
        state.publish(TaskCapsulePhase.SlowBrain(2))
        bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
        state.publish(TaskCapsulePhase.Idle)
        assertEquals(TaskCapsulePhase.Halted, state.snapshot(bus.isKilled()).phase)
        assertEquals("已急停 · 需重置", state.snapshot(bus.isKilled()).phase.label())
        bus.reset()
        assertEquals(TaskCapsulePhase.Idle, state.snapshot(bus.isKilled()).phase)
        assertEquals("待命 · 急停", state.snapshot(bus.isKilled()).phase.label())
    }

    @Test
    fun `window keep awake flag is cleared on normal return and preserves non-focusable overlay`() {
        val original = LayoutParams.FLAG_NOT_FOCUSABLE
        var flags = original
        withTaskScreenOn({ flags = taskWindowFlags(flags, it) }) {
            assertEquals(original or LayoutParams.FLAG_KEEP_SCREEN_ON, flags)
        }
        assertEquals(original, flags)
    }

    @Test
    fun `window keep awake fallback is cleared on error and emergency interruption`() {
        var flags = 0
        val update = { enabled: Boolean -> flags = taskWindowFlags(flags, enabled) }
        assertThrows(IllegalStateException::class.java) {
            withTaskScreenOn(update) { error("task failed") }
        }
        assertEquals(0, flags)

        val bus = EmergencyStopBus()
        assertThrows(InterruptedException::class.java) {
            withTaskScreenOn(update) {
                assertFalse(bus.isKilled())
                bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
                if (bus.isKilled()) throw InterruptedException("task stopped")
            }
        }
        assertEquals(0, flags)
    }

    @Test
    fun `non-security failures do not show blocked while l2 blocks and estop remain strict`() {
        assertEquals(
            "待命 · 急停",
            taskCapsuleFinalPhase(false, false, haltedReason = "APP_NOT_INSTALLED · 未找到应用").label(),
        )
        assertEquals(
            "待命 · 急停",
            taskCapsuleFinalPhase(false, false, haltedReason = "SURFACE_CHANGED", securityBlocked = false).label(),
        )
        assertEquals(
            "待命 · 急停",
            taskCapsuleFinalPhase(false, false, haltedReason = "STEP_BUDGET_EXHAUSTED").label(),
        )
        assertEquals(
            "已暂停 · 急停",
            taskCapsuleFinalPhase(false, false, haltedReason = TaskLoopPause.STATUS).label(),
        )

        for (securityReason in listOf(
            "L2_APPROVAL_REFUSED · USER_CANCELLED",
            "APPROVED_SURFACE_CHANGED",
            "BLOCKED_PROMPT_INJECTION",
            "GATE2_REJECTED · missing target",
            "SURFACE_BLOCKED_FLAG_SECURE",
            "REPLAY_DENIED",
            "ACTION_EXECUTION_REFUSED",
        )) {
            assertEquals(
                "已拦截 · 急停",
                taskCapsuleFinalPhase(false, false, haltedReason = securityReason).label(),
                securityReason,
            )
        }
        assertEquals(
            "已拦截 · 急停",
            taskCapsuleFinalPhase(false, false, haltedReason = "SURFACE_CHANGED", securityBlocked = true).label(),
        )

        val state = TaskCapsuleState { 1_000L }
        state.publish(taskCapsuleFinalPhase(false, false, haltedReason = "APP_NOT_INSTALLED"))
        assertEquals("待命 · 急停", state.snapshot(killed = false).phase.label())
        assertEquals("已急停 · 需重置", state.snapshot(killed = true).phase.label())
    }

    @Test
    fun `detachFailureStillClearsHostReferenceAndNextReattaches`() {
        val oldOwner = Any()
        val newOwner = Any()
        val attachedOwners = mutableListOf<Any>()
        var detachFails = true
        val hosts = TaskCapsuleHosts<Any>(
            attach = { host, _ -> attachedOwners += host.owner },
            detach = {
                check(!detachFails) { "detach failed" }
                attachedOwners.clear()
            },
            replay = { true },
        )
        val visible = TaskCapsuleSnapshot(visible = true)

        assertTrue(hosts.reconcile(visible, null, oldOwner))
        assertEquals(listOf(oldOwner), attachedOwners)

        assertThrows(IllegalStateException::class.java) {
            hosts.reconcile(visible, newOwner, oldOwner)
        }
        assertEquals(listOf(oldOwner), attachedOwners)

        // The old host reference was cleared before detach threw, so a matching desired
        // owner cannot be replayed as attached; detach must be retried instead.
        assertThrows(IllegalStateException::class.java) {
            hosts.reconcile(visible, null, oldOwner)
        }
        assertEquals(listOf(oldOwner), attachedOwners)

        detachFails = false
        assertTrue(hosts.reconcile(visible, newOwner, oldOwner))
        assertEquals(listOf(newOwner), attachedOwners)
    }

    @Test
    fun `visibleFalseReconcileDetachesWithoutAttach`() {
        val owner = Any()
        var attachCalls = 0
        var detachCalls = 0
        val hosts = TaskCapsuleHosts<Any>(
            attach = { _, _ -> attachCalls++ },
            detach = { detachCalls++ },
            replay = { false },
        )

        assertTrue(hosts.reconcile(TaskCapsuleSnapshot(visible = true), owner, null))
        assertEquals(1, attachCalls)

        assertFalse(hosts.reconcile(TaskCapsuleSnapshot(visible = false), null, null))
        assertEquals(1, detachCalls)
        assertEquals(1, attachCalls)

        assertFalse(hosts.reconcile(TaskCapsuleSnapshot(visible = false), null, null))
        assertEquals(1, detachCalls)
        assertEquals(1, attachCalls)
    }
}
