package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.canPresentMarsAlert

class WorkstationNotificationRoutingTest {

    @Test
    fun workstationPostsAndCancelsOnlyItsTaggedIdentities() {
        val expected = listOf("v2_workstation_alert" to 0x5311, "v2_workstation_alert" to 0x5312)
        val notified = mutableListOf<Pair<String, Int>>()
        WorkstationNotificationEvent.entries.forEach { event ->
            WorkstationNotificationPublisher.dispatchAlert(event, postToIsland = { false }) { tag, id ->
                notified += tag to id
            }
        }
        assertEquals(expected, notified)

        val voiceIdentity = null to 0x5301
        val activeNotifications = (listOf(voiceIdentity) + notified).toMutableSet()
        val canceled = mutableListOf<Pair<String, Int>>()
        WorkstationNotificationPublisher.cancelAlerts { tag, id ->
            canceled += tag to id
            activeNotifications.remove(tag to id)
        }
        assertEquals(expected, canceled)
        assertEquals(setOf(voiceIdentity), activeNotifications)
    }

    @Test
    fun workstationSuppressesHighPriorityOnlyWhenIslandConfirmsDelivery() {
        data class State(
            val preferred: Boolean = true,
            val connected: Boolean = true,
            val stopped: Boolean = false,
            val mode1: Boolean = false,
            val preview: Boolean = false,
            val locked: Boolean = false,
            val rendered: Boolean = true,
        )
        val ready = State()
        val fallbackStates = listOf(
            ready.copy(preferred = false),
            ready.copy(connected = false),
            ready.copy(stopped = true),
            ready.copy(mode1 = true),
            ready.copy(preview = true),
            ready.copy(locked = true),
            ready.copy(rendered = false),
        )
        WorkstationNotificationEvent.entries.forEach { event ->
            for (state in listOf(ready) + fallbackStates) {
                var systemAlerts = 0
                WorkstationNotificationPublisher.dispatchAlert(
                    event,
                    postToIsland = {
                        canPresentMarsAlert(
                            state.preferred, state.connected, state.stopped, state.mode1, state.preview, state.locked,
                        ) && state.rendered
                    },
                ) { _, _ -> systemAlerts++ }
                assertEquals(if (state == ready) 0 else 1, systemAlerts, "$event / $state")
            }
            var systemAlertsAfterError = 0
            WorkstationNotificationPublisher.dispatchAlert(event, postToIsland = { error("mount failed") }) { _, _ ->
                systemAlertsAfterError++
            }
            assertEquals(1, systemAlertsAfterError)
        }
    }

    @Test
    fun parsesNotificationRouteExtrasIntoWorkstationTarget() {
        val l2Route = WorkstationNotificationRouter.parseRoute(
            targetTabExtra = WorkstationNotificationRouter.TARGET_TAB_WORKSTATION,
            eventExtra = WorkstationNotificationEvent.L2_APPROVAL.name,
            runIdExtra = "run_abc123",
        )
        assertTrue(l2Route.openWorkstationTab)
        assertEquals(WorkstationNotificationEvent.L2_APPROVAL, l2Route.event)
        assertEquals("run_abc123", l2Route.runId)

        val reviewRoute = WorkstationNotificationRouter.parseRoute(
            targetTabExtra = null,
            eventExtra = WorkstationNotificationEvent.FINAL_REVIEW.name,
            runIdExtra = "run_xyz",
        )
        assertTrue(reviewRoute.openWorkstationTab)
        assertEquals(WorkstationNotificationEvent.FINAL_REVIEW, reviewRoute.event)

        val emptyRoute = WorkstationNotificationRouter.parseRoute(null, null, null)
        assertFalse(emptyRoute.openWorkstationTab)
        assertNull(emptyRoute.event)
        assertNull(emptyRoute.runId)
    }

    @Test
    fun formatsAndSanitizesL2AndFinalReviewNotificationCopies() {
        val l2Body = WorkstationNotificationRouter.formatL2ApprovalBody(
            toolName = "run_command",
            targetDisplay = "curl -H 'Authorization: Bearer sk-secret123456789' https://x\nnewline",
            taintEscalated = true,
        )
        assertTrue(l2Body.contains("[Gate1 锁升 L2]"))
        assertFalse(l2Body.contains('\n'))
        assertFalse(l2Body.contains("sk-secret123456789"))
        assertTrue(l2Body.contains("[REDACTED]"))
        assertTrue(l2Body.length <= 120)

        val reviewBody = WorkstationNotificationRouter.formatFinalReviewBody(
            summary = "已修复单测并提交本地快照\tapi_key=supersecret",
            fileCount = 3,
            elapsedMs = 14_500L,
            isFailure = false,
        )
        assertTrue(reviewBody.contains("改动 3 个文件"))
        assertTrue(reviewBody.contains("14s"))
        assertFalse(reviewBody.contains("supersecret"))
        assertFalse(reviewBody.contains('\t'))
        assertTrue(reviewBody.length <= 120)
    }

    @Test
    fun wakeLockLifecycleAcquiresOnlyDuringRunningAndReleasesOnApprovalReviewOrHalt() {
        val fakeHandle = FakeWakeLockHandle()
        val controller = WorkstationWakeLockController(fakeHandle)

        // Idle -> not held
        controller.syncForState(AgentRunState.Idle)
        assertFalse(fakeHandle.isHeld)
        assertEquals(0, fakeHandle.acquireCount)

        // Running -> acquires with bounded 20-minute timeout
        val running = AgentRunState.Running("r1", 1, 12, "read_file", "reading", 100L, false, 1000L)
        controller.syncForState(running)
        assertTrue(fakeHandle.isHeld)
        assertEquals(1, fakeHandle.acquireCount)
        assertEquals(WorkstationWakeLockPolicy.WAKE_LOCK_TIMEOUT_MS, fakeHandle.lastTimeoutMs)
        assertEquals(20L * 60L * 1000L, fakeHandle.lastTimeoutMs)

        // Transition to WaitingL2Approval -> MUST release immediately (zero battery drain while awaiting human)
        val pending = PendingL2Request(
            ticket = L2ApprovalTicket("l2_1", "digest", "run_command", "rm tmp", "L2", "detail", 999L),
            call = WorkstationToolCall("run_command", mapOf("command" to "rm tmp")),
            targetDisplay = "rm tmp",
        )
        controller.syncForState(AgentRunState.WaitingL2Approval("r1", 1, 12, pending, 100L, false, 1000L))
        assertFalse(fakeHandle.isHeld)
        assertEquals(1, fakeHandle.releaseCount)

        // Resume Running -> re-acquires
        controller.syncForState(running)
        assertTrue(fakeHandle.isHeld)
        assertEquals(2, fakeHandle.acquireCount)

        // Transition to PendingFinalReview -> MUST release immediately
        controller.syncForState(
            AgentRunState.PendingFinalReview("r1", "done", null, emptyList(), 2, 200L, 500L, false),
        )
        assertFalse(fakeHandle.isHeld)
        assertEquals(2, fakeHandle.releaseCount)

        // Re-acquire then halt -> MUST release immediately, double release is idempotent
        controller.syncForState(running)
        assertTrue(fakeHandle.isHeld)
        controller.syncForState(AgentRunState.HaltedByEmergencyStop("r1", "estop"))
        assertFalse(fakeHandle.isHeld)
        controller.syncForState(AgentRunState.Failed("r1", "err", 2, 200L))
        assertFalse(fakeHandle.isHeld)
        assertEquals(3, fakeHandle.releaseCount)
    }

    private class FakeWakeLockHandle : WakeLockHandle {
        override var isHeld: Boolean = false
        var acquireCount: Int = 0
        var releaseCount: Int = 0
        var lastTimeoutMs: Long = 0L

        override fun acquire(timeoutMs: Long) {
            isHeld = true
            acquireCount += 1
            lastTimeoutMs = timeoutMs
        }

        override fun release() {
            isHeld = false
            releaseCount += 1
        }
    }
}
