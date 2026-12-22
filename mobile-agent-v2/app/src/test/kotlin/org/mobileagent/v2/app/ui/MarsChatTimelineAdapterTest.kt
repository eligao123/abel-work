package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.chat.VoiceCallRecord
import org.mobileagent.v2.app.research.PriceComparisonTable
import org.mobileagent.v2.app.terminal.PlanCardPhase
import org.mobileagent.v2.app.terminal.SemanticRouteRetry
import org.mobileagent.v2.app.terminal.TimelineFailureCopy
import org.mobileagent.v2.app.terminal.TimelineRetryAttempts
import org.mobileagent.v2.app.terminal.TimelineRetryState
import org.mobileagent.v2.app.terminal.WorkstationPlanCardPayload
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceBuffer
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceDisclosure
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEngine
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceKind
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceRefresh
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceStatus
import org.mobileagent.v2.app.ui.timeline.TraceLabel
import org.mobileagent.v2.app.ui.timeline.MarsChatTimelineAdapter
import org.mobileagent.v2.app.ui.timeline.TaskCardPhase
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind
import org.mobileagent.v2.app.ui.widget.ConversationInputGuidance
import org.mobileagent.v2.app.ui.widget.ConversationRetryHandoffs
import org.mobileagent.v2.app.ui.widget.ConversationTimelineStatus
import org.mobileagent.v2.app.ui.widget.finishingConversationReplies

class MarsChatTimelineAdapterTest {

    @Test
    fun activityTraceShowsNewestRowsWhileRunningAndCollapsesAtTheTerminalTransition() {
        val buffer = ExecutionTraceBuffer("mode1", ExecutionTraceEngine.MODE1)
        repeat(12) { buffer.record(ExecutionTraceKind.OBSERVE, ExecutionTraceStatus.OK, TraceLabel.OBSERVED) }
        val events = buffer.snapshot()
        val disclosure = ExecutionTraceDisclosure()
        assertTrue(disclosure.isExpanded)
        assertEquals(events.takeLast(8), disclosure.visibleEvents(events, hostVisible = true))
        disclosure.toggle()
        assertEquals(emptyList<Any>(), disclosure.visibleEvents(events, hostVisible = true))
        disclosure.toggle()
        disclosure.bind(isTerminal = true)
        assertFalse(disclosure.isExpanded)
        assertEquals(emptyList<Any>(), disclosure.visibleEvents(events, hostVisible = true))
        disclosure.toggle()
        assertEquals(events, disclosure.visibleEvents(events, hostVisible = true))
        assertEquals(emptyList<Any>(), disclosure.visibleEvents(events, hostVisible = false))
    }

    @Test
    fun activityTraceCoalescesUpdatesAndSchedulesAnotherRefreshAfterTheFirstRuns() {
        val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
        var refreshes = 0
        val refresh = ExecutionTraceRefresh(
            schedule = { delay, callback -> scheduled.addLast(delay to callback) },
            refresh = { refreshes++ },
        )
        repeat(25) { refresh.request() }
        assertEquals(1, scheduled.size)
        assertEquals(120L, scheduled.first().first)
        assertEquals(0, refreshes)
        scheduled.removeFirst().second()
        repeat(12) { refresh.request() }
        assertEquals(1, scheduled.size)
        scheduled.removeFirst().second()
        assertEquals(2, refreshes)
    }

    @Test
    fun timelineShowsEmptyGuidanceOnlyAfterAnEmptyHistoryLoads() {
        val loading = ConversationTimelineStatus.resolve(historyLoaded = false, hasMessages = false)
        assertEquals(ConversationTimelineStatus.LOADING_HISTORY, loading)
        assertEquals("正在加载对话…", loading?.copy)
        val empty = ConversationTimelineStatus.resolve(historyLoaded = true, hasMessages = false)
        assertEquals(ConversationTimelineStatus.EMPTY, empty)
        assertTrue(requireNotNull(empty).copy.contains("快速开始"))
        assertNull(ConversationTimelineStatus.resolve(historyLoaded = false, hasMessages = true))
        assertNull(ConversationTimelineStatus.resolve(historyLoaded = true, hasMessages = true))
    }

    @Test
    fun timelinePrioritizesTaskCardsAndEmergencyStopOverLoadingAndEmptyGuidance() {
        for (historyLoaded in listOf(false, true)) {
            assertNull(
                ConversationTimelineStatus.resolve(historyLoaded, hasMessages = false, hasTaskCard = true),
            )
            assertNull(
                ConversationTimelineStatus.resolve(historyLoaded, hasMessages = false, emergencyStopped = true),
            )
        }
        assertNull(
            ConversationTimelineStatus.resolve(
                historyLoaded = true, hasMessages = true, emergencyStopped = true, finishingReply = true,
            ),
        )
    }

    @Test
    fun timelineMovesFromStreamingToFinishingToTheFinalReply() {
        val streaming = ConversationTimelineStatus.resolve(
            historyLoaded = false, hasMessages = true, streamingReply = true, finishingReply = true,
        )
        assertEquals(ConversationTimelineStatus.STREAMING_REPLY, streaming)
        assertEquals("正在生成回复…", streaming?.copy)
        val finishing = ConversationTimelineStatus.resolve(
            historyLoaded = true, hasMessages = true, finishingReply = true,
        )
        assertEquals(ConversationTimelineStatus.FINISHING_REPLY, finishing)
        assertEquals("正在更新回复…", finishing?.copy)
        assertNull(ConversationTimelineStatus.resolve(historyLoaded = true, hasMessages = true))
    }

    @Test
    fun finishingRepliesKeepOnlyDisappearedAssistantTextDraftsWithoutAFinalMessage() {
        val reply = ChatMessage("reply", "s1", ChatRole.ASSISTANT, ChatMessageKind.TEXT, "部分回复", null, 1L,
            isStreaming = true)
        val active = reply.copy(messageId = "active")
        val settled = reply.copy(messageId = "settled")
        val voice = reply.copy(messageId = "voice", kind = ChatMessageKind.VOICE_TRANSCRIPT)
        val user = reply.copy(messageId = "user", role = ChatRole.USER)
        val final = reply.copy(messageId = "final", isStreaming = false)

        assertEquals(
            listOf(reply),
            finishingConversationReplies(
                previous = listOf(reply, active, settled, voice, user, final),
                live = listOf(active.copy(content = "部分回复增加")),
                settledIds = setOf(settled.messageId),
            ),
        )
        assertEquals(emptyList<ChatMessage>(), finishingConversationReplies(listOf(reply), emptyList(), setOf(reply.messageId)))
    }

    @Test
    fun conversationInputGuidanceDistinguishesWaitingPausedAndEndedTasks() {
        fun state(phase: TaskCardPhase) = requireNotNull(ConversationInputGuidance.resolve(phase))

        val waiting = state(TaskCardPhase.HANDOFF_REQUIRED)
        assertEquals(ConversationInputGuidance.WAITING_FOR_REPLY, waiting)
        assertTrue(waiting.copy.contains("确认卡"))
        assertTrue(waiting.blocksSubmit)
        assertEquals(ConversationInputGuidance.WAITING_FOR_APPROVAL, state(TaskCardPhase.AWAITING_L2))

        val paused = state(TaskCardPhase.PAUSED)
        assertEquals(ConversationInputGuidance.PAUSED, paused)
        assertTrue(paused.copy.contains("继续任务"))
        assertTrue(paused.blocksSubmit)
        assertEquals(
            ConversationInputGuidance.PAGE_LOOP,
            ConversationInputGuidance.resolve(TaskCardPhase.RUNNING, loopPaused = true),
        )
        assertEquals(
            ConversationInputGuidance.RESTORING,
            ConversationInputGuidance.resolve(TaskCardPhase.PAUSED, restoring = true),
        )
        assertEquals(
            ConversationInputGuidance.ENDING,
            ConversationInputGuidance.resolve(TaskCardPhase.PAUSED, ending = true),
        )
        assertFalse(state(TaskCardPhase.RUNNING).blocksSubmit)
        for (phase in listOf(TaskCardPhase.CANCELLED, TaskCardPhase.COMPLETED, TaskCardPhase.FAILED, TaskCardPhase.EMERGENCY_STOPPED)) {
            assertEquals(ConversationInputGuidance.ENDED, state(phase))
            assertFalse(state(phase).blocksSubmit)
        }
        assertNull(ConversationInputGuidance.resolve(null))
    }

    @Test
    fun retryGuidanceBlocksNewSubmissionsButYieldsToTaskControlsAndEmergencyStop() {
        val retrying = requireNotNull(ConversationInputGuidance.resolve(TaskCardPhase.COMPLETED, retrying = true))
        assertEquals(ConversationInputGuidance.RETRYING, retrying)
        assertTrue(retrying.copy.contains("正在重新提交"))
        assertTrue(retrying.blocksSubmit)
        assertEquals(
            ConversationInputGuidance.WAITING_FOR_REPLY,
            ConversationInputGuidance.resolve(TaskCardPhase.HANDOFF_REQUIRED, retrying = true),
        )
        assertEquals(
            ConversationInputGuidance.EMERGENCY_STOPPED,
            ConversationInputGuidance.resolve(TaskCardPhase.PAUSED, emergencyStopped = true, retrying = true),
        )
        assertEquals(
            ConversationInputGuidance.PREPARING,
            ConversationInputGuidance.resolve(null, preparing = true),
        )
    }

    @Test
    fun retryHandoffRejectsSecondCardForSameSessionAndReleasesAfterRoutingSettles() {
        val handoffs = ConversationRetryHandoffs()
        assertFalse(handoffs.isPending(null))
        assertTrue(handoffs.begin("first", "retry-a"))
        assertFalse(handoffs.begin("first", "retry-b"))
        assertFalse(handoffs.isPending("second"))
        handoffs.reconcile(assistantBusy = false)
        assertTrue(handoffs.isPending("first"))
        handoffs.routingFinished("first", "retry-b", awaitingReply = false)
        assertTrue(handoffs.isPending("first"))
        handoffs.routingFinished("first", "retry-a", awaitingReply = true)
        handoffs.reconcile(assistantBusy = true)
        assertTrue(handoffs.isPending("first"))
        assertTrue(handoffs.begin("second", "retry-c"))
        handoffs.routingFinished("second", "retry-c", awaitingReply = false)
        assertFalse(handoffs.isPending("second"))
        handoffs.reconcile(assistantBusy = false)
        assertFalse(handoffs.isPending("first"))
        assertTrue(handoffs.begin("first", "retry-b"))
    }

    @Test
    fun translatesSemanticAndWorkstationFailuresWithoutReturningModelDetails() {
        assertEquals("刚刚理解指令时出了点小状况，请重试或换种说法。", TimelineFailureCopy.semantic("SEMANTIC_RESPONSE_INVALID"))
        assertNull(TimelineFailureCopy.semantic("SEMANTIC_ROUTER_TIMEOUT"))
        assertTrue(TimelineFailureCopy.historicalSemantic("云端返回的语义路由结果无效，请重试。"))
        assertFalse(TimelineFailureCopy.historicalSemantic("请解释 SEMANTIC_RESPONSE_INVALID"))
        assertEquals(
            "暂时无法连接模型服务，已安全停止。",
            TimelineFailureCopy.workstation("模型调用异常 · IO_FAILED: java.io.IOException at a.b"),
        )
        for (code in listOf("PROTOCOL_ERROR", "INVALID_JSON", "INVALID_FIELD")) {
            val detail = "模型调用异常 · $code: at java.lang.Exception"
            val expected = "模型返回格式异常，已安全停止。"
            assertEquals(expected, TimelineFailureCopy.workstation(detail))
            assertEquals(expected, TimelineFailureCopy.deliverySummary("任务因熔断提前停止：$detail"))
            assertEquals("验证未能完成。", TimelineFailureCopy.deliveryVerification(detail))
        }
        assertEquals(
            "任务达到最大执行轮次，已安全停止。",
            TimelineFailureCopy.workstation("已达单任务安全保护轮次上限 (40 轮)"),
        )
        assertEquals("完成工作区导出", TimelineFailureCopy.deliverySummary("完成工作区导出"))
        assertEquals(
            "验证未能完成。",
            TimelineFailureCopy.deliveryVerification("java.lang.IllegalStateException\n  at org.example.Runner.run(Runner.kt:10)"),
        )
    }

    @Test
    fun tracksRetriesIndependentlyAndAllowsAnotherClickOnlyAfterStartFailure() {
        val attempts = TimelineRetryAttempts()
        val semantic = SemanticRouteRetry("整理今天的待办")
        val failedPlan = WorkstationPlanCardPayload(
            "run_demo", PlanCardPhase.FAILED, "PROTOCOL_ERROR", plan = null, retryAvailable = true,
        )
        assertEquals(semantic, SemanticRouteRetry.decode(semantic.encode()))
        assertEquals(failedPlan, WorkstationPlanCardPayload.decode(failedPlan.encode()))
        assertFalse(requireNotNull(WorkstationPlanCardPayload.decode(failedPlan.copy(retryAvailable = false).encode())).retryAvailable)
        assertNull(SemanticRouteRetry.decode(failedPlan.encode()))
        assertTrue(failedPlan.withRetryAvailability(true, false, false).retryAvailable)
        assertFalse(failedPlan.withRetryAvailability(true, true, false).retryAvailable)
        assertFalse(failedPlan.withRetryAvailability(true, false, true).retryAvailable)
        assertFalse(failedPlan.withRetryAvailability(false, false, false).retryAvailable)
        assertFalse(failedPlan.copy(phase = PlanCardPhase.PENDING_REVIEW).withRetryAvailability(true, false, false).retryAvailable)

        assertEquals(TimelineRetryState.READY, attempts.state("semantic"))
        assertTrue(attempts.begin("semantic"))
        assertEquals(TimelineRetryState.STARTING, attempts.state("semantic"))
        assertFalse(attempts.begin("semantic"))
        assertTrue(attempts.begin("ws_plan_run_demo"))
        assertFalse(attempts.begin("ws_plan_run_demo"))
        attempts.finish("semantic", submitted = true)
        attempts.finish("ws_plan_run_demo", submitted = false)
        assertEquals(TimelineRetryState.SUBMITTED, attempts.state("semantic"))
        assertFalse(attempts.begin("semantic"))
        assertEquals(TimelineRetryState.READY, attempts.state("ws_plan_run_demo"))
        assertTrue(attempts.begin("ws_plan_run_demo"))
        attempts.finish("ws_plan_run_demo", submitted = true)
        assertFalse(attempts.begin("ws_plan_run_demo"))
    }

    @Test
    fun mapsAllTrackB1ChatMessageKindsToMarsTimelineCardKinds() {
        fun msg(role: ChatRole, kind: ChatMessageKind) = ChatMessage(
            messageId = "m1",
            sessionId = "s1",
            role = role,
            kind = kind,
            content = "hello",
            cardJson = null,
            createdAtMs = 1_000L,
        )

        assertEquals(TimelineCardKind.USER_BUBBLE, MarsChatTimelineAdapter.cardKindFor(msg(ChatRole.USER, ChatMessageKind.TEXT)))
        assertEquals(TimelineCardKind.USER_BUBBLE, MarsChatTimelineAdapter.cardKindFor(msg(ChatRole.USER, ChatMessageKind.VOICE_TRANSCRIPT)))
        assertEquals(TimelineCardKind.AGENT_BUBBLE, MarsChatTimelineAdapter.cardKindFor(msg(ChatRole.ASSISTANT, ChatMessageKind.TEXT)))
        assertEquals(TimelineCardKind.VOICE_CALL_SUMMARY, MarsChatTimelineAdapter.cardKindFor(msg(ChatRole.SYSTEM, ChatMessageKind.VOICE_CALL_SUMMARY)))
        assertEquals(TimelineCardKind.TASK_CARD, MarsChatTimelineAdapter.cardKindFor(msg(ChatRole.ASSISTANT, ChatMessageKind.TASK_CARD)))
        assertEquals(TimelineCardKind.L2_APPROVAL_CARD, MarsChatTimelineAdapter.cardKindFor(msg(ChatRole.SYSTEM, ChatMessageKind.L2_APPROVAL_CARD)))
        assertEquals(TimelineCardKind.PRICE_TABLE_CARD, MarsChatTimelineAdapter.cardKindFor(msg(ChatRole.ASSISTANT, ChatMessageKind.PRICE_TABLE_CARD)))
        assertEquals(TimelineCardKind.STEERING_NOTE_CHIP, MarsChatTimelineAdapter.cardKindFor(msg(ChatRole.USER, ChatMessageKind.STEERING_NOTE)))
        assertEquals(TimelineCardKind.SOUL_DIFF_CARD, MarsChatTimelineAdapter.cardKindFor(msg(ChatRole.SYSTEM, ChatMessageKind.SOUL_DIFF_CARD)))
    }

    @Test
    fun convertsWebResearchPriceComparisonTableAndVoiceCallRecordCleanly() {
        assertEquals(398_800L, MarsChatTimelineAdapter.parseYuanToCents("¥3,988.00"))
        assertEquals(129_950L, MarsChatTimelineAdapter.parseYuanToCents("到手 1299.5 元"))
        assertNull(MarsChatTimelineAdapter.parseYuanToCents("无货"))

        val table = PriceComparisonTable(
            title = "Galaxy S24 比价",
            columns = listOf("型号", "京东自营", "拼多多"),
            rows = listOf(listOf("12+256G", "¥4,499", "¥3,988.00")),
            sources = listOf("https://jd.example", "https://pdd.example", "https://tmall.example"),
            notes = listOf("含百亿补贴"),
            taintedSourcesBlocked = 1,
        )
        val vm = MarsChatTimelineAdapter.toPriceTableViewModel(table)
        assertEquals(listOf("型号", "京东自营", "拼多多", "到手差价"), vm.header)
        assertEquals("¥3,988.00", vm.rows[0].cells[1].text)
        assertTrue(vm.rows[0].cells[1].isLowestInRow)
        assertEquals("¥511.00", vm.rows[0].spreadText)
        assertTrue(vm.footerWarning)
        assertEquals("来源 3 个 · 已跳过 1 个不安全来源", vm.footer)
        assertEquals("来源 3 个 · Gate 1 已拦截污染源 1 个",
            MarsChatTimelineAdapter.toPriceTableViewModel(table, developerMode = true).footer)

        val voiceBinding = MarsChatTimelineAdapter.toVoiceSummaryBinding(
            VoiceCallRecord(
                callId = "c1",
                sessionId = "s1",
                engineId = "dashscope_realtime",
                startedAtMs = 10_000L,
                endedAtMs = 74_500L,
                endReason = "USER_HANGUP",
                sanitizedSummary = "确认了美团咖啡比价并下发后台核价",
            ),
        )
        assertEquals(64, voiceBinding.durationSeconds)
        assertEquals("dashscope_realtime", voiceBinding.engineId)
    }
}
