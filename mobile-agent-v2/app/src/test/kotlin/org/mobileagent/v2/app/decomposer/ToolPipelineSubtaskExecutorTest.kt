package org.mobileagent.v2.app.decomposer

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.BackgroundReasoningMode
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.terminal.WorkstationLlmAction
import org.mobileagent.v2.app.terminal.WorkstationLlmClient
import org.mobileagent.v2.app.terminal.WorkstationLlmMessage
import org.mobileagent.v2.app.terminal.WorkstationLlmReply
import org.mobileagent.v2.app.terminal.WorkstationToolCall
import org.mobileagent.v2.app.tool.*
import org.mobileagent.v2.spi.TokenUsage
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean

class ToolPipelineSubtaskExecutorTest {
    @Test
    fun exposesOnlyAllowedToolsDispatchesAndCompletesWithSanitizedOutput() {
        val registry = registry()
        val client = FakeClient(mutableListOf(
            WorkstationLlmAction.ToolInvocation(WorkstationToolCall("safe_read", mapOf("query" to "ok"))),
            WorkstationLlmAction.FinalAnswer("done"),
        ))
        val executor = ToolPipelineSubtaskExecutor(client, registry, EmergencyStopBus())
        val dispatched = mutableListOf<SubtaskToolInvocation>()
        val result = executor.execute(context(listOf("safe_read")), SubtaskToolDispatcher { invocation ->
            dispatched += invocation
            ToolResult(true, invocation.toolName, ToolCategory.PERCEPTION_QUERY, "phone 13812345678")
        })
        assertTrue(client.lastToolsJson.contains("safe_read"))
        assertFalse(client.lastToolsJson.contains("unsafe_write"))
        assertEquals(listOf("safe_read"), dispatched.map { it.toolName })
        assertEquals("done", result.verificationConclusion)
        assertTrue(client.messagesSeen.any { it.content.contains("[REDACTED_PHONE]") })
    }

    @Test
    fun rejectsUnauthorizedAndHighRiskToolCalls() {
        val registry = registry()
        val unauthorized = ToolPipelineSubtaskExecutor(
            FakeClient(mutableListOf(WorkstationLlmAction.ToolInvocation(WorkstationToolCall("unsafe_write")))), registry, EmergencyStopBus(),
        ).execute(context(listOf("safe_read")), SubtaskToolDispatcher { fail("unauthorized call dispatched") })
        assertEquals(ToolErrorCode.BLOCKED_POLICY, unauthorized.lastErrorCode)

        var highRiskDispatched = false
        val highRisk = ToolPipelineSubtaskExecutor(
            FakeClient(mutableListOf(WorkstationLlmAction.ToolInvocation(WorkstationToolCall("high_risk")))), registry, EmergencyStopBus(),
        ).execute(context(listOf("high_risk"), allowHighRisk = true), SubtaskToolDispatcher {
            highRiskDispatched = true
            ToolResult(false, it.toolName, ToolCategory.UI_CONTROL, "blocked", errorCode = ToolErrorCode.BLOCKED_POLICY)
        })
        assertTrue(highRiskDispatched)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, highRisk.lastErrorCode)
    }

    @Test
    fun enforcesStepLimitAndReturnsDispatcherErrorCode() {
        val registry = registry()
        val looping = FakeClient(MutableList(3) { WorkstationLlmAction.ToolInvocation(WorkstationToolCall("safe_read", mapOf("query" to "x"))) })
        val limited = ToolPipelineSubtaskExecutor(looping, registry, EmergencyStopBus(), maxSteps = 1)
            .execute(context(listOf("safe_read")), SubtaskToolDispatcher {
                ToolResult(true, it.toolName, ToolCategory.PERCEPTION_QUERY, "ok")
            })
        assertEquals(ToolErrorCode.BLOCKED_POLICY, limited.lastErrorCode)

        val failed = ToolPipelineSubtaskExecutor(
            FakeClient(mutableListOf(
                WorkstationLlmAction.ToolInvocation(WorkstationToolCall("safe_read", mapOf("query" to "x"))),
                WorkstationLlmAction.FinalAnswer("finished with an error"),
            )),
            registry, EmergencyStopBus(),
        ).execute(context(listOf("safe_read")), SubtaskToolDispatcher {
            ToolResult(false, it.toolName, ToolCategory.PERCEPTION_QUERY, "denied", errorCode = ToolErrorCode.STALE_STATE)
        })
        assertEquals(ToolErrorCode.STALE_STATE, failed.lastErrorCode)
    }

    @Test
    fun emergencyStopCancelsInFlightModelCall() {
        val bus = EmergencyStopBus()
        val client = FakeClient(mutableListOf())
        val cancelled = AtomicBoolean(false)
        client.onCall = { cancel ->
            cancel.set { cancelled.set(true) }
            bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
            assertTrue(cancelled.get())
            WorkstationLlmReply(WorkstationLlmAction.FinalAnswer("should not be accepted"), TokenUsage(0, 0))
        }
        val result = ToolPipelineSubtaskExecutor(client, registry(), bus)
            .execute(context(listOf("safe_read")), SubtaskToolDispatcher { fail("must not dispatch") })
        assertEquals(ToolErrorCode.CANCELLED, result.lastErrorCode)
    }

    @Test
    fun cancelSignalInterruptsInFlightModelCall() {
        val signal = AtomicBoolean(false)
        val modelCancelled = AtomicBoolean(false)
        val client = FakeClient(mutableListOf())
        client.onCall = { cancel ->
            cancel.set { modelCancelled.set(true) }
            signal.set(true)
            Thread.sleep(60)
            WorkstationLlmReply(WorkstationLlmAction.FinalAnswer("late"), TokenUsage(0, 0))
        }
        val result = ToolPipelineSubtaskExecutor(client, registry(), EmergencyStopBus())
            .execute(context(listOf("safe_read")) { signal.get() }, SubtaskToolDispatcher { fail("must not dispatch") })
        assertTrue(modelCancelled.get())
        assertEquals(ToolErrorCode.CANCELLED, result.lastErrorCode)
    }

    @Test
    fun streamingSubtaskPublishesSanitizedReasoningAndCleansTemporaryProgress() {
        val progress = mutableListOf<Triple<ReasoningEffort, String, String>>()
        val finished = mutableListOf<String>()
        val client = object : WorkstationLlmClient {
            override fun complete(
                taskId: String,
                messages: List<WorkstationLlmMessage>,
                deadlineNanos: Long,
                cancelHandle: AtomicReference<(() -> Unit)?>,
            ): WorkstationLlmReply = WorkstationLlmReply(WorkstationLlmAction.FinalAnswer("done"), TokenUsage(0, 0))

            override fun completeWithToolsStreaming(
                taskId: String,
                messages: List<WorkstationLlmMessage>,
                toolsJson: String,
                deadlineNanos: Long,
                cancelHandle: AtomicReference<(() -> Unit)?>,
                reasoningMode: BackgroundReasoningMode,
                onEffortResolved: (ReasoningEffort) -> Unit,
                onReasoningDelta: (String) -> Unit,
                onTextDelta: (String) -> Unit,
                isCancelled: () -> Boolean,
            ): WorkstationLlmReply {
                assertEquals(BackgroundReasoningMode.DEEP, reasoningMode)
                onEffortResolved(ReasoningEffort.HIGH)
                onReasoningDelta("先阅读现有实现，再安全修改。")
                onTextDelta("{\"type\":\"final\",\"summary\":\"不应裸显\"}")
                return WorkstationLlmReply(WorkstationLlmAction.FinalAnswer("done"), TokenUsage(0, 0))
            }
        }
        val executor = ToolPipelineSubtaskExecutor(
            client,
            registry(),
            EmergencyStopBus(),
            onStreamProgress = { _, sessionId, subtaskId, effort, reasoning, text ->
                assertEquals("session-stream", sessionId)
                assertEquals("step", subtaskId)
                progress += Triple(effort, reasoning, text)
            },
            onStreamFinished = { sessionId, subtaskId -> finished += "$sessionId:$subtaskId" },
        )

        val result = executor.execute(
            context(listOf("safe_read")).copy(sessionId = "session-stream"),
            SubtaskToolDispatcher { fail("must not dispatch") },
        )

        assertEquals("done", result.verificationConclusion)
        assertTrue(progress.any { it.first == ReasoningEffort.HIGH && it.second.contains("先阅读现有实现") && it.third.isEmpty() })
        assertTrue(progress.none { it.third.contains("type") || it.third.contains("summary") })
        assertEquals(listOf("session-stream:step"), finished)
    }

    @Test
    fun monitorThreadRestoresInterruptFlagWhenInterrupted() {
        val client = FakeClient(mutableListOf())
        client.onCall = {
            val monitor = Thread.getAllStackTraces().keys.singleOrNull { it.name == "decomposer-cancel-step" }
            assertNotNull(monitor)
            monitor!!.interrupt()
            monitor.join(1_500L)
            assertFalse(monitor.isAlive, "cancel monitor must stop when interrupted")
            assertTrue(monitor.isInterrupted, "interrupt flag must stay restored")
            WorkstationLlmReply(WorkstationLlmAction.FinalAnswer("done"), TokenUsage(0, 0))
        }
        val result = ToolPipelineSubtaskExecutor(client, registry(), EmergencyStopBus())
            .execute(context(listOf("safe_read")), SubtaskToolDispatcher { fail("must not dispatch") })
        assertEquals("done", result.verificationConclusion)
    }

    private fun context(allowed: List<String>, allowHighRisk: Boolean = false,
        cancelSignal: () -> Boolean = { false }): SubtaskContextSlice = SubtaskContextSlice(
        planId = "plan", taskId = "task", planGoal = "goal",
        subtask = SubtaskSpec("step", "inspect", toolWhitelist = SubtaskToolWhitelist(allowed.toSet(), allowHighRiskCommit = allowHighRisk)),
        attempt = 1, upstreamHandoffs = emptyList(), scopedHints = emptyMap(),
        allowedToolNames = allowed, allowedToolPromptIndex = allowed.joinToString(), cancelSignal = cancelSignal,
    )

    private fun registry(): ToolRegistry = ToolRegistry().apply {
        register(ToolSpec("safe_read", ToolCategory.PERCEPTION_QUERY, "Read state", ToolSideEffect.READ_ONLY,
            ToolSchema(listOf(ToolParamSpec("query", ToolParamType.STRING, "Query", required = true))))) { _, _, _ ->
            ToolResult(true, "safe_read", ToolCategory.PERCEPTION_QUERY, "ok")
        }
        register(ToolSpec("unsafe_write", ToolCategory.UI_CONTROL, "Write state", ToolSideEffect.UI_MUTATION)) { _, _, _ ->
            ToolResult(true, "unsafe_write", ToolCategory.UI_CONTROL, "ok")
        }
        register(ToolSpec("high_risk", ToolCategory.UI_CONTROL, "Commit change", ToolSideEffect.HIGH_RISK_COMMIT)) { _, _, _ ->
            ToolResult(true, "high_risk", ToolCategory.UI_CONTROL, "ok")
        }
    }

    private class FakeClient(private val actions: MutableList<WorkstationLlmAction>) : WorkstationLlmClient {
        var lastToolsJson: String = ""
        var messagesSeen: List<WorkstationLlmMessage> = emptyList()
        var onCall: ((AtomicReference<(() -> Unit)?>) -> WorkstationLlmReply)? = null

        override fun complete(taskId: String, messages: List<WorkstationLlmMessage>, deadlineNanos: Long,
            cancelHandle: AtomicReference<(() -> Unit)?>): WorkstationLlmReply = next()

        override fun completeWithTools(taskId: String, messages: List<WorkstationLlmMessage>, toolsJson: String,
            deadlineNanos: Long, cancelHandle: AtomicReference<(() -> Unit)?>): WorkstationLlmReply {
            lastToolsJson = toolsJson
            messagesSeen = messages
            return onCall?.invoke(cancelHandle) ?: next()
        }

        private fun next(): WorkstationLlmReply = WorkstationLlmReply(
            actions.removeAt(0), TokenUsage(0, 0),
        )
    }
}
