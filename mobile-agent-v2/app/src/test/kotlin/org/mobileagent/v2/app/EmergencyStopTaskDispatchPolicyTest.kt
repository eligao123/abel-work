package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.terminal.AgentRunState
import org.mobileagent.v2.app.terminal.L2ApprovalTicket
import org.mobileagent.v2.app.terminal.PendingL2Request
import org.mobileagent.v2.app.terminal.WorkstationProjectPlan
import org.mobileagent.v2.app.terminal.WorkstationToolCall

class EmergencyStopTaskDispatchPolicyTest {
    @Test
    fun terminalAndIdleWorkstationStatesAllowANewEdgeTask() {
        val allowed = listOf(
            AgentRunState.Idle,
            AgentRunState.Completed("run", "done", roundsUsed = 1, totalTokensUsed = 10L, elapsedMs = 20L),
            AgentRunState.Failed("run", "failed", roundsUsed = 1, totalTokensUsed = 10L),
            AgentRunState.HaltedByEmergencyStop("run", "halted"),
        )

        allowed.forEach { state ->
            assertFalse(EmergencyStopTaskDispatchPolicy.isWorkstationRunning(state), state::class.simpleName)
        }
    }

    @Test
    fun onlyActiveWorkstationStatesBlockANewEdgeTask() {
        val plan = WorkstationProjectPlan(
            planId = "plan",
            title = "title",
            projectDir = "/tmp/project",
            summary = "summary",
        )
        val pendingL2 = PendingL2Request(
            ticket = L2ApprovalTicket("l2", "digest", "tool", "target", "L2", "detail", 1L),
            call = WorkstationToolCall("tool", emptyMap()),
            targetDisplay = "target",
        )
        val running = listOf(
            AgentRunState.Planning("run", "goal", "planning", 10L, 20L),
            AgentRunState.AwaitingPlanApproval("run", "goal", plan, 10L, 20L),
            AgentRunState.Running("run", 1, 4, "tool", "running", 10L, false, 20L),
            AgentRunState.WaitingL2Approval("run", 1, 4, pendingL2, 10L, false, 20L),
            AgentRunState.PendingFinalReview("run", "done", null, emptyList(), 1, 10L, 20L, false),
        )

        running.forEach { state ->
            assertTrue(EmergencyStopTaskDispatchPolicy.isWorkstationRunning(state), state::class.simpleName)
        }
    }
}
