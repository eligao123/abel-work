package org.mobileagent.v2.app.terminal

import android.content.Context
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.hook.AgentHookRegistry
import org.mobileagent.v2.spi.Clock
import java.util.concurrent.atomic.AtomicInteger

class WorkstationRuntimeModuleTest {
    @Test
    fun startRejectionCoversElderCareSessionCancelAndTaint() {
        assertNull(WorkstationRetryPolicy.startRejection(false, true, false, true, false, AgentRunState.Idle))
        assertEquals(
            "ELDER_CARE_TOOL_UNAVAILABLE",
            WorkstationRetryPolicy.startRejection(true, true, false, true, false, AgentRunState.Idle)?.code,
        )
        assertEquals(
            "WORKSTATION_SESSION_CHANGED",
            WorkstationRetryPolicy.startRejection(false, false, false, true, false, AgentRunState.Idle)?.code,
        )
        assertEquals(
            "HALTED_USER_KILL",
            WorkstationRetryPolicy.startRejection(false, true, true, true, false, AgentRunState.Idle)?.code,
        )
        assertEquals(
            "HALTED_USER_KILL",
            WorkstationRetryPolicy.startRejection(false, true, false, false, false, AgentRunState.Idle)?.code,
        )
        assertEquals(
            "GATE1_BLOCKED",
            WorkstationRetryPolicy.startRejection(false, true, false, true, true, AgentRunState.Idle)?.code,
        )
        assertFalse(WorkstationRetryPolicy.canStartProject(false, true, true, true, false, AgentRunState.Idle))
    }

    @Test
    fun startRejectionCoversPlanBusyReviewAndIdleStates() {
        val planning = AgentRunState.Planning("r1", "goal", "planning", 10, 100)
        val running = AgentRunState.Running("r1", 1, 5, "tool", "running", 20, false, 100)
        val review = pendingReview("r1")
        val failed = AgentRunState.Failed("r1", "boom", 2, 30)
        assertEquals(
            "WORKSTATION_PLAN_PENDING",
            WorkstationRetryPolicy.startRejection(false, true, false, true, false, planning)?.code,
        )
        assertEquals(
            "WORKSTATION_BUSY",
            WorkstationRetryPolicy.startRejection(false, true, false, true, false, running)?.code,
        )
        assertEquals(
            "WORKSTATION_REVIEW_PENDING",
            WorkstationRetryPolicy.startRejection(false, true, false, true, false, review)?.code,
        )
        assertNull(WorkstationRetryPolicy.startRejection(false, true, false, true, false, failed))
        assertNull(WorkstationRetryPolicy.startRejection(false, true, false, true, false, AgentRunState.Completed("r1", "ok", 1, 1, 1)))
        assertTrue(WorkstationRetryPolicy.canStartProject(false, true, false, true, false, failed))
    }

    @Test
    fun retryBlockRejectsEmergencyElderCareStateChangeAndSnapshot() {
        assertEquals(
            WorkstationRetryBlock.EMERGENCY_STOPPED,
            WorkstationRetryPolicy.retryBlock(false, false, true, true, false),
        )
        assertEquals(
            WorkstationRetryBlock.ELDER_CARE,
            WorkstationRetryPolicy.retryBlock(true, true, true, true, false),
        )
        assertEquals(
            WorkstationRetryBlock.STATE_CHANGED,
            WorkstationRetryPolicy.retryBlock(true, false, false, true, false),
        )
        assertEquals(
            WorkstationRetryBlock.STATE_CHANGED,
            WorkstationRetryPolicy.retryBlock(true, false, true, false, false),
        )
        assertEquals(
            WorkstationRetryBlock.SNAPSHOT_PRESENT,
            WorkstationRetryPolicy.retryBlock(true, false, true, true, true),
        )
        assertNull(WorkstationRetryPolicy.retryBlock(true, false, true, true, false))
    }

    @Test
    fun showsRetryRequiresFailedReadyCardAndMatchingActiveRun() {
        val failed = PlanCardPhase.FAILED
        assertFalse(WorkstationRetryPolicy.showsRetry(failed, true, "ws_plan_r1", "r1", TimelineRetryState.READY, null, null, "s1"))
        assertFalse(WorkstationRetryPolicy.showsRetry(PlanCardPhase.COMPLETED, true, "ws_plan_r1", "r1", TimelineRetryState.READY, null, null, "s1"))
        assertFalse(WorkstationRetryPolicy.showsRetry(failed, false, "ws_plan_r1", "r1", TimelineRetryState.READY, null, null, "s1"))
        assertFalse(WorkstationRetryPolicy.showsRetry(failed, true, "ws_plan_other", "r1", TimelineRetryState.READY, null, null, "s1"))
        assertTrue(WorkstationRetryPolicy.showsRetry(failed, true, "ws_plan_r1", "r1", TimelineRetryState.STARTING, null, null, "s1"))
        assertTrue(WorkstationRetryPolicy.showsRetry(failed, true, "ws_plan_r1", "r1", TimelineRetryState.SUBMITTED, null, null, "s1"))
        assertTrue(WorkstationRetryPolicy.showsRetry(failed, true, "ws_plan_r1", "r1", TimelineRetryState.SUBMITTED, "r2", "s1", "s1"))
        assertTrue(WorkstationRetryPolicy.showsRetry(failed, true, "ws_plan_r1", "r1", TimelineRetryState.READY, "r1", "s1", "s1"))
        assertFalse(WorkstationRetryPolicy.showsRetry(failed, true, "ws_plan_r1", "r1", TimelineRetryState.READY, "r1", "s2", "s1"))
    }

    @Test
    fun finalReviewConfirmationRequiresMatchingRunAndBlocksVoiceAdmission() {
        val review = pendingReview("run-review")
        assertTrue(WorkstationRetryPolicy.finalReviewConfirmationRequired(review))
        assertFalse(WorkstationRetryPolicy.finalReviewConfirmationRequired(AgentRunState.Idle))
        assertTrue(WorkstationRetryPolicy.canConfirmFinalReview(review, "run-review"))
        assertFalse(WorkstationRetryPolicy.canConfirmFinalReview(review, "run-other"))
        assertFalse(WorkstationRetryPolicy.canConfirmFinalReview(AgentRunState.Idle, "run-review"))
        assertFalse(WorkstationRetryPolicy.admitsVoiceStart(review, true))
        assertTrue(WorkstationRetryPolicy.admitsVoiceStart(AgentRunState.Idle, true))
        assertFalse(WorkstationRetryPolicy.admitsVoiceStart(AgentRunState.Idle, false))
    }

    @Test
    fun retryAttemptStateMachineIsIdempotentAndRecoversAfterFailedRetry() {
        val attempts = TimelineRetryAttempts()
        val messageId = "ws_plan_r1"
        assertEquals(TimelineRetryState.READY, attempts.state(messageId))
        assertTrue(attempts.begin(messageId))
        assertFalse(attempts.begin(messageId))
        assertEquals(TimelineRetryState.STARTING, attempts.state(messageId))
        attempts.finish(messageId, submitted = false)
        assertEquals(TimelineRetryState.READY, attempts.state(messageId))
        assertTrue(attempts.begin(messageId))
        attempts.finish(messageId, submitted = true)
        assertEquals(TimelineRetryState.SUBMITTED, attempts.state(messageId))
        assertFalse(attempts.begin(messageId))
        attempts.finish(messageId, submitted = false)
        assertEquals(TimelineRetryState.SUBMITTED, attempts.state(messageId))
    }

    @Test
    fun workstationModuleConstructionAndExitQueryNeverTriggerGatewayOrControllerProviders() {
        val touched = AtomicInteger()
        val sharedHooks = AgentHookRegistry()
        val module = WorkstationRuntimeModule(
            agentHookRegistry = sharedHooks,
            appContext = allocateContext(),
            clock = object : Clock {
                override fun monotonicNanos(): Long = 0L
            },
            guiLease = GuiExecutionLease(),
            activityBoard = CrossModuleActivityBoard(),
            storeProvider = { touched.incrementAndGet(); error("store provider must stay lazy") },
            configProvider = { touched.incrementAndGet(); error("config provider must stay lazy") },
            budgetGuardProvider = { touched.incrementAndGet(); error("budget provider must stay lazy") },
            executorsProvider = { touched.incrementAndGet(); error("executors provider must stay lazy") },
            deviceControlRejection = { touched.incrementAndGet(); null },
            emitFirstHopFeedback = { touched.incrementAndGet() },
            effectiveAutonomyLevel = { touched.incrementAndGet(); error("autonomy provider must stay lazy") },
            lessonContext = { _, _ -> touched.incrementAndGet(); "" },
            onLessonObservation = { touched.incrementAndGet() },
            webToolsProvider = { touched.incrementAndGet(); error("web tools must stay lazy") },
            auditProvider = { touched.incrementAndGet(); error("audit provider must stay lazy") },
            chatHistory = { touched.incrementAndGet(); error("chat history must stay lazy") },
            activeChatSessionId = { touched.incrementAndGet(); null },
            elderCare = { touched.incrementAndGet(); false },
            emergencyKilled = { touched.incrementAndGet(); false },
            runIo = { touched.incrementAndGet() },
            runChatIo = { touched.incrementAndGet() },
            runModelIo = { touched.incrementAndGet() },
            appendChatReply = { _, _ -> touched.incrementAndGet() },
            notifyTimelineChanged = { touched.incrementAndGet() },
            isActivityDestroyed = { touched.incrementAndGet(); false },
            updateAssistantStream = { _, _, _ -> touched.incrementAndGet() },
            clearTransientAssistantStreams = { touched.incrementAndGet() },
            publishExecutionTrace = { _, _ -> touched.incrementAndGet() },
            liveExecutionTrace = { _, _, _ -> touched.incrementAndGet(); emptyList() },
            projectExecutionBackendProvider = { touched.incrementAndGet(); error("project backend must stay lazy") },
            timelineRetries = TimelineRetryAttempts(),
            ensurePosixWorkspaceRoot = { touched.incrementAndGet(); error("workspace root must stay lazy") },
        )

        assertFalse(module.isWorkstationControllerInitialized())
        assertNull(module.terminalGatewayIfInitialized())
        module.shutdownForAppExitIfInitialized()
        assertFalse(module.isWorkstationControllerInitialized())
        assertNull(module.terminalGatewayIfInitialized())
        assertEquals(0, touched.get(), "constructing/querying the module must not touch any dependency")
        assertTrue(module.agentHookRegistryForTesting() === sharedHooks)
    }

    private fun pendingReview(runId: String) = AgentRunState.PendingFinalReview(
        runId = runId,
        summary = "summary",
        verificationNote = null,
        diffs = emptyList(),
        roundsUsed = 1,
        totalTokensUsed = 10L,
        elapsedMs = 100L,
        taintLockedToL2 = false,
    )

    private fun allocateContext(): Context {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null)
        val allocator = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocator.invoke(unsafe, android.content.ContextWrapper::class.java) as Context
    }
}
