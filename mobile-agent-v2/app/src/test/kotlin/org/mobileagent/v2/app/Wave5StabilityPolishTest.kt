package org.mobileagent.v2.app

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.decomposer.FailureRecoveryAction
import org.mobileagent.v2.app.decomposer.SubtaskContextSlice
import org.mobileagent.v2.app.decomposer.SubtaskExecutionOutcome
import org.mobileagent.v2.app.decomposer.SubtaskFailureRouter
import org.mobileagent.v2.app.decomposer.SubtaskSpec
import org.mobileagent.v2.app.decomposer.SubtaskToolDispatcher
import org.mobileagent.v2.app.decomposer.SubtaskToolWhitelist
import org.mobileagent.v2.app.decomposer.ToolPipelineSubtaskExecutor
import org.mobileagent.v2.app.decomposer.WorkstationTransientFailureKind
import org.mobileagent.v2.app.decomposer.WorkstationTransientRetryPolicy
import org.mobileagent.v2.app.model.ModelPoolExhaustedException
import org.mobileagent.v2.app.model.ModelPoolFailureKind
import org.mobileagent.v2.app.terminal.TerminalErrorCode
import org.mobileagent.v2.app.terminal.TerminalGatewayException
import org.mobileagent.v2.app.terminal.WorkstationLlmAction
import org.mobileagent.v2.app.terminal.WorkstationLlmClient
import org.mobileagent.v2.app.terminal.WorkstationLlmMessage
import org.mobileagent.v2.app.terminal.WorkstationLlmReply
import org.mobileagent.v2.app.terminal.WorkstationProtocolException
import org.mobileagent.v2.app.terminal.WorkstationResponseError
import org.mobileagent.v2.app.terminal.WorkstationTimeoutException
import org.mobileagent.v2.app.tool.ToolErrorCode
import org.mobileagent.v2.app.tool.ToolRegistry
import org.mobileagent.v2.app.ui.input.MarsSettingsPresentation
import org.mobileagent.v2.app.ui.input.MarsSettingsSection
import org.mobileagent.v2.app.ui.input.ModelOrchestrationCopy
import org.mobileagent.v2.app.ui.widget.MarkdownTableLayoutPolicy
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.spi.TokenUsage
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class Wave5StabilityPolishTest {
    @AfterEach
    fun cleanUpDiagState() {
        MarsDiagLog.nowMillisForTesting = null
        MarsDiagLog.dedupeWindowMillis = 60_000L
        MarsDiagLog.sinkForTesting = null
        MarsDiagLog.autoReportHook = null
        MarsDiagLog.localFileHook = null
        MarsDiagLog.clearBufferForTesting()
    }

    @Test
    fun transient502RecoversInStepBySwitchingToFallbackProfileWithoutError() {
        MarsDiagLog.clearBufferForTesting()
        val primary = ScriptedClient { throw WorkstationProtocolException(WorkstationResponseError.HTTP, "工作站模型 HTTP 502 Bearer sk-secret-token", httpStatus = 502) }
        val backup = ScriptedClient { WorkstationLlmReply(WorkstationLlmAction.FinalAnswer("recovered"), TokenUsage(0, 0)) }
        val executor = ToolPipelineSubtaskExecutor(
            llmClient = primary,
            registry = ToolRegistry(),
            emergencyStopBus = EmergencyStopBus(),
            fallbackClientsProvider = { listOf(backup) },
            retryDelaysMs = listOf(0L, 0L),
        )

        val result = executor.execute(context(), SubtaskToolDispatcher { error("no tool expected") })

        assertEquals("recovered", result.verificationConclusion)
        assertEquals(1, primary.calls.get())
        assertEquals(1, backup.calls.get())
        val messages = MarsDiagLog.recentEntries().map { it.message }
        assertTrue(messages.any { it.contains("event=DECOMPOSER_MODEL_RETRY") && it.contains("retry=1") && it.contains("http_status=502") })
        assertTrue(messages.any { it.contains("event=DECOMPOSER_MODEL_RECOVERED") && it.contains("profile_switched=true") })
        assertTrue(messages.none { it.contains("sk-secret") || it.contains("Bearer") }, "diagnostics must stay credential-free")
    }

    @Test
    fun timeoutAlsoRetriesInStepAndRecovers() {
        val primary = ScriptedClient { throw WorkstationTimeoutException(30, 30, "request timeout") }
        val backup = ScriptedClient { WorkstationLlmReply(WorkstationLlmAction.FinalAnswer("timeout-recovered"), TokenUsage(0, 0)) }
        val executor = ToolPipelineSubtaskExecutor(
            llmClient = primary,
            registry = ToolRegistry(),
            emergencyStopBus = EmergencyStopBus(),
            fallbackClientsProvider = { listOf(backup) },
            retryDelaysMs = listOf(0L, 0L),
        )
        val result = executor.execute(context(), SubtaskToolDispatcher { error("no tool expected") })
        assertEquals("timeout-recovered", result.verificationConclusion)
        assertEquals(1, primary.calls.get())
        assertEquals(1, backup.calls.get())
    }

    @Test
    fun exhaustedTransientFailureRoutesToStepRetryWithoutBurningReplanBudget() {
        val primary = ScriptedClient { throw WorkstationProtocolException(WorkstationResponseError.HTTP, "工作站模型 HTTP 502", httpStatus = 502) }
        val backup = ScriptedClient { throw WorkstationProtocolException(WorkstationResponseError.HTTP, "工作站模型 HTTP 503", httpStatus = 503) }
        val executor = ToolPipelineSubtaskExecutor(
            llmClient = primary,
            registry = ToolRegistry(),
            emergencyStopBus = EmergencyStopBus(),
            fallbackClientsProvider = { listOf(backup) },
            retryDelaysMs = listOf(0L, 0L),
        )
        val result = executor.execute(context(), SubtaskToolDispatcher { error("no tool expected") })
        assertEquals(ToolErrorCode.TRANSIENT_FAILURE, result.lastErrorCode)
        assertTrue(result.retryableFailure)
        assertEquals(1, primary.calls.get())
        assertEquals(2, backup.calls.get())

        val decision = SubtaskFailureRouter().route(
            subtask = SubtaskSpec("step", "inspect", toolWhitelist = SubtaskToolWhitelist(emptySet()), maxAttempts = 2),
            attempt = 1,
            outcome = result,
            criteriaPassed = false,
            emergencyStopped = false,
            cancelled = false,
            replanCount = 0,
            maxReplanRounds = 1,
            hasReplanner = true,
            totalToolCalls = 0,
            maxTotalToolCalls = 32,
        )
        assertEquals(FailureRecoveryAction.RETRY_STEP, decision.action)
        assertEquals("TRANSIENT_FAILURE", decision.reasonCode)
    }

    @Test
    fun authConfigCancellationAndLogicalErrorsFailClosedWithoutRetry() {
        val authPrimary = ScriptedClient { throw WorkstationProtocolException(WorkstationResponseError.HTTP, "工作站模型 HTTP 401", httpStatus = 401) }
        val fallbackCalls = AtomicInteger(0)
        val authResult = ToolPipelineSubtaskExecutor(
            llmClient = authPrimary,
            registry = ToolRegistry(),
            emergencyStopBus = EmergencyStopBus(),
            fallbackClientsProvider = { listOf(ScriptedClient { fallbackCalls.incrementAndGet(); error("must not fallback on auth failure") }) },
            retryDelaysMs = listOf(0L, 0L),
        ).execute(context(), SubtaskToolDispatcher { error("no tool expected") })
        assertEquals(ToolErrorCode.FATAL_FAILURE, authResult.lastErrorCode)
        assertFalse(authResult.retryableFailure)
        assertEquals(1, authPrimary.calls.get())
        assertEquals(0, fallbackCalls.get())

        val configPrimary = ScriptedClient { throw TerminalGatewayException(TerminalErrorCode.INVALID_CONFIG, "missing API key") }
        val configResult = ToolPipelineSubtaskExecutor(
            llmClient = configPrimary,
            registry = ToolRegistry(),
            emergencyStopBus = EmergencyStopBus(),
            retryDelaysMs = listOf(0L, 0L),
        ).execute(context(), SubtaskToolDispatcher { error("no tool expected") })
        assertEquals(ToolErrorCode.FATAL_FAILURE, configResult.lastErrorCode)
        assertEquals(1, configPrimary.calls.get())

        val logicalPrimary = ScriptedClient { throw WorkstationProtocolException(WorkstationResponseError.HTTP, "工作站模型 HTTP 400", httpStatus = 400) }
        val logicalResult = ToolPipelineSubtaskExecutor(
            llmClient = logicalPrimary,
            registry = ToolRegistry(),
            emergencyStopBus = EmergencyStopBus(),
            retryDelaysMs = listOf(0L, 0L),
        ).execute(context(), SubtaskToolDispatcher { error("no tool expected") })
        assertEquals(ToolErrorCode.FATAL_FAILURE, logicalResult.lastErrorCode)
        assertEquals(1, logicalPrimary.calls.get())

        val cancelledSignal = AtomicBoolean(false)
        val cancelledPrimary = ScriptedClient {
            cancelledSignal.set(true)
            throw IOException("request cancelled")
        }
        val cancelledResult = ToolPipelineSubtaskExecutor(
            llmClient = cancelledPrimary,
            registry = ToolRegistry(),
            emergencyStopBus = EmergencyStopBus(),
            retryDelaysMs = listOf(0L, 0L),
        ).execute(context { cancelledSignal.get() }, SubtaskToolDispatcher { error("no tool expected") })
        assertEquals(ToolErrorCode.CANCELLED, cancelledResult.lastErrorCode)
        assertEquals(1, cancelledPrimary.calls.get())
    }

    @Test
    fun retryPolicyClassifiesTransientAuthConfigCancelAndLogicalFailures() {
        assertEquals(
            WorkstationTransientFailureKind.RETRYABLE,
            WorkstationTransientRetryPolicy.classify(WorkstationProtocolException(WorkstationResponseError.HTTP, "工作站模型 HTTP 502", httpStatus = 502)),
        )
        assertEquals(
            WorkstationTransientFailureKind.RETRYABLE,
            WorkstationTransientRetryPolicy.classify(WorkstationProtocolException(WorkstationResponseError.TRANSPORT, "connection reset")),
        )
        assertEquals(
            WorkstationTransientFailureKind.RETRYABLE,
            WorkstationTransientRetryPolicy.classify(WorkstationTimeoutException(30, 30, "timeout")),
        )
        assertEquals(
            WorkstationTransientFailureKind.AUTH,
            WorkstationTransientRetryPolicy.classify(WorkstationProtocolException(WorkstationResponseError.HTTP, "工作站模型 HTTP 403", httpStatus = 403)),
        )
        assertEquals(
            WorkstationTransientFailureKind.CONFIG_MISSING,
            WorkstationTransientRetryPolicy.classify(TerminalGatewayException(TerminalErrorCode.INVALID_CONFIG, "missing key")),
        )
        assertEquals(
            WorkstationTransientFailureKind.CANCELLED,
            WorkstationTransientRetryPolicy.classify(IOException("cancelled by user")),
        )
        assertEquals(
            WorkstationTransientFailureKind.LOGICAL,
            WorkstationTransientRetryPolicy.classify(WorkstationProtocolException(WorkstationResponseError.HTTP, "工作站模型 HTTP 400", httpStatus = 400)),
        )
        assertEquals(
            WorkstationTransientFailureKind.RETRYABLE,
            WorkstationTransientRetryPolicy.classify(
                ModelPoolExhaustedException(ModelRoleSlot.TOOL_RELIABLE, ModelPoolFailureKind.SERVER_ERROR_5XX, "pool exhausted"),
            ),
        )
        assertEquals(
            WorkstationTransientFailureKind.AUTH,
            WorkstationTransientRetryPolicy.classify(
                ModelPoolExhaustedException(ModelRoleSlot.TOOL_RELIABLE, ModelPoolFailureKind.AUTH_401_403, "auth"),
            ),
        )
    }

    @Test
    fun diagDeduplicatesHighFrequencyEventWithinWindowAndFlushesSuppressedSummary() {
        MarsDiagLog.clearBufferForTesting()
        var now = 1_000L
        MarsDiagLog.nowMillisForTesting = { now }
        MarsDiagLog.dedupeWindowMillis = 60_000L
        repeat(5) { MarsDiagLog.asrLocalTakeover("timeout", "pack-1", "LOCAL") }
        assertEquals(1, MarsDiagLog.recentEntries().size)

        now += 60_001L
        val entries = MarsDiagLog.recentEntries()
        assertEquals(2, entries.size)
        val summary = entries.last()
        assertEquals("ASR_SHERPA_LOCAL", summary.event)
        assertEquals("I", summary.level)
        assertTrue(summary.message.contains("suppressed=4"), summary.message)
        assertEquals("VoiceSession", summary.tag)
    }

    @Test
    fun diagStateChangeFlushesSummaryAndRecordsNewState() {
        MarsDiagLog.clearBufferForTesting()
        var now = 5_000L
        MarsDiagLog.nowMillisForTesting = { now }
        MarsDiagLog.accessibilityProbe(AccessibilityHealthChecker.State.CONNECTED)
        MarsDiagLog.accessibilityProbe(AccessibilityHealthChecker.State.CONNECTED)
        MarsDiagLog.accessibilityProbe(AccessibilityHealthChecker.State.CONNECTED)
        now += 1_000L
        MarsDiagLog.accessibilityProbe(AccessibilityHealthChecker.State.DISABLED)

        val entries = MarsDiagLog.recentEntries()
        assertEquals(3, entries.size)
        assertTrue(entries[1].message.contains("state=CONNECTED") && entries[1].message.contains("suppressed=2"), entries[1].message)
        assertTrue(entries[2].message.contains("state=DISABLED") && !entries[2].message.contains("suppressed="))
    }

    @Test
    fun diagNeverThrottlesErrorLevelOrErrorTokenEvents() {
        MarsDiagLog.clearBufferForTesting()
        var now = 10_000L
        MarsDiagLog.nowMillisForTesting = { now }
        val fault = ProtocolFault(ProtocolLayer.HTTP, ProtocolIssue.HTTP_ERROR)
        repeat(3) {
            now += 100L
            MarsDiagLog.protocolFailure(ProtocolChannel.WORKSTATION, 1, fault, httpStatus = 502)
        }
        val warnEntries = MarsDiagLog.recentEntries().filter { it.event == "PROTOCOL_ERROR" }
        assertEquals(3, warnEntries.size)
        assertTrue(warnEntries.all { it.level == "W" && it.message.contains("httpStatus=502") })

        MarsDiagLog.clearBufferForTesting()
        repeat(2) { MarsDiagLog.decomposerSubtask("plan", "task", "step", "FAILED", 1, 10L, "ERROR", "GATE", 0) }
        val errorTokenEntries = MarsDiagLog.recentEntries().filter { it.event == "DECOMPOSER_SUBTASK" }
        assertEquals(2, errorTokenEntries.size, "I-level line carrying ERROR token must bypass throttling")
    }

    @Test
    fun diagLocalHookReceivesSuppressedSummaryWithJsonlCompatibleFields() {
        MarsDiagLog.clearBufferForTesting()
        var now = 20_000L
        MarsDiagLog.nowMillisForTesting = { now }
        val captured = mutableListOf<MarsDiagLog.DiagEntry>()
        MarsDiagLog.localFileHook = { captured += it }
        MarsDiagLog.asrLocalTakeover("timeout", "pack-2", "LOCAL")
        MarsDiagLog.asrLocalTakeover("timeout", "pack-2", "LOCAL")
        MarsDiagLog.asrLocalTakeover("timeout", "pack-2", "LOCAL")
        now += 60_001L
        MarsDiagLog.recentEntries()

        assertEquals(2, captured.size)
        val summary = captured.last()
        assertEquals("VoiceSession", summary.tag)
        assertEquals("I", summary.level)
        assertEquals("ASR_SHERPA_LOCAL", summary.event)
        assertTrue(summary.ts.isNotBlank())
        assertTrue(summary.message.contains("suppressed=2"))
    }

    @Test
    fun markdownNarrowTableFrameHugsContentWhileWideTableStillScrolls() {
        val narrow = MarkdownTableLayoutPolicy.resolve(
            headers = listOf("项", "状态"),
            rows = listOf(listOf("检查", "通过")),
            viewportWidthDp = 360,
        )
        assertEquals(2, narrow.columnWidthsDp.size)
        assertEquals(144, narrow.totalWidthDp)
        assertTrue(narrow.compactFrame)
        assertFalse(narrow.stretchAllColumns)
        assertFalse(narrow.requiresHorizontalScroll)
        assertTrue(narrow.columnWidthsDp.all { it in 72..180 })

        val headers = List(8) { "列$it" }
        val wide = MarkdownTableLayoutPolicy.resolve(
            headers = headers,
            rows = listOf(List(8) { "这是一段较长的单元格内容$it" }),
            viewportWidthDp = 360,
        )
        assertEquals(8, wide.columnWidthsDp.size)
        assertTrue(wide.totalWidthDp > 360)
        assertTrue(wide.compactFrame)
        assertFalse(wide.stretchAllColumns)
        assertTrue(wide.requiresHorizontalScroll)
        assertTrue(wide.columnWidthsDp.all { it in 72..180 })
    }

    @Test
    fun compactBannerBottomMarginIsWithinSixToEightDp() {
        assertTrue(AccessibilityRecoveryBarState.COMPACT_BANNER_BOTTOM_MARGIN_DP in 6..8)
        assertEquals(7, AccessibilityRecoveryBarState.COMPACT_BANNER_BOTTOM_MARGIN_DP)
    }

    @Test
    fun settingsModelOrchestrationSubtitleUsesNaturalLanguageOutsideDeveloperMode() {
        val description = MarsSettingsPresentation.sectionDescription(MarsSettingsSection.MODEL_ORCHESTRATION, developerMode = false)
        assertFalse(description.contains("L3"))
        assertFalse(description.contains("L2"))
        assertFalse(description.contains("L1"))
        assertFalse(description.contains("影子验证"))
        assertTrue(description.contains("自动路由") && description.contains("智能编排"))

        val natural = MarsSettingsPresentation.modelOrchestrationSummary(
            modelShort = "gpt-5",
            l3Label = "自动策略",
            l2Label = "旧版默认（关闭）",
            fastOrchestratorEnabled = true,
            pathwayModeName = "SHADOW",
            pathwayLabel = "影子验证",
            developerMode = false,
        )
        assertFalse(natural.contains("L3"))
        assertFalse(natural.contains("L2"))
        assertFalse(natural.contains("影子验证"))
        assertTrue(natural.contains("自动编排已开启"))
        assertTrue(natural.contains("智能辅助路由试运行"))
        assertTrue(natural.startsWith("gpt-5"))

        val off = MarsSettingsPresentation.modelOrchestrationSummary(
            modelShort = "gpt-5",
            l3Label = "自动策略",
            l2Label = "L2关",
            fastOrchestratorEnabled = false,
            pathwayModeName = "OFF",
            pathwayLabel = "关闭",
            developerMode = false,
        )
        assertTrue(off.contains("自动编排已关闭") && off.contains("标准逐步执行"))

        val developer = MarsSettingsPresentation.modelOrchestrationSummary(
            modelShort = "gpt-5",
            l3Label = "自动策略",
            l2Label = "L2旧版默认（关闭）",
            fastOrchestratorEnabled = false,
            pathwayModeName = "SHADOW",
            pathwayLabel = "影子验证",
            developerMode = true,
        )
        assertTrue(developer.contains("L3自动策略"))
        assertTrue(developer.contains("L2旧版默认（关闭）"))
        assertTrue(developer.contains("影子验证"))
        assertEquals(
            MarsSettingsSection.VOICE_PERSONA.description,
            MarsSettingsPresentation.sectionDescription(MarsSettingsSection.VOICE_PERSONA, developerMode = false),
        )
    }

    @Test
    fun modelOrchestrationCopyHidesInternalTermsOutsideDeveloperMode() {
        val nonDeveloperCopy = listOf(
            ModelOrchestrationCopy.effortRowTitle(false),
            ModelOrchestrationCopy.flashEffortRowTitle(false),
            ModelOrchestrationCopy.orchestrationHint(false),
            ModelOrchestrationCopy.fastOrchestratorSwitchTitle(false),
            ModelOrchestrationCopy.chooseEffortDialogTitle(false),
            ModelOrchestrationCopy.chooseFlashEffortDialogTitle(false),
            ModelOrchestrationCopy.flashModelRowTitle(false),
            ModelOrchestrationCopy.flashModelDialogTitle(false),
            ModelOrchestrationCopy.pathwayModeRowTitle(false),
            ModelOrchestrationCopy.pathwayModeDialogTitle(false),
            ModelOrchestrationCopy.pathwayModeLabel("SHADOW", "影子验证", false),
            ModelOrchestrationCopy.pathwayModeLabel("ACTIVE", "正式直通", false),
            ModelOrchestrationCopy.pathwayModeLabel("OFF", "关闭", false),
            ModelOrchestrationCopy.pathwayStatsText(
                "L1直通 2 | L2快编排 3 | L3慢脑 1 | 影子一致率 95% | 影子样本 20",
                developerMode = false,
            ),
        )
        nonDeveloperCopy.forEach { copy ->
            assertFalse(copy.contains("L3"), "leaked L3 in: $copy")
            assertFalse(copy.contains("L2"), "leaked L2 in: $copy")
            assertFalse(copy.contains("L1"), "leaked L1 in: $copy")
            assertFalse(copy.contains("影子"), "leaked shadow wording in: $copy")
            assertFalse(copy.contains("CAS"), "leaked CAS in: $copy")
        }
        assertEquals("主模型思考程度（复杂推理）", ModelOrchestrationCopy.effortRowTitle(false))
        assertEquals("快速编排思考程度", ModelOrchestrationCopy.flashEffortRowTitle(false))
        assertEquals("启用快速编排（默认复用主模型）", ModelOrchestrationCopy.fastOrchestratorSwitchTitle(false))
        assertEquals("主模型思考程度", ModelOrchestrationCopy.chooseEffortDialogTitle(false))
        assertEquals("快速编排思考程度", ModelOrchestrationCopy.chooseFlashEffortDialogTitle(false))
        assertEquals("快速编排模型覆写", ModelOrchestrationCopy.flashModelRowTitle(false))
        assertEquals("快速编排模型覆盖（可选）", ModelOrchestrationCopy.flashModelDialogTitle(false))
        assertEquals("符号通路模式", ModelOrchestrationCopy.pathwayModeRowTitle(false))
        assertEquals("符号通路模式", ModelOrchestrationCopy.pathwayModeDialogTitle(false))
        assertEquals("智能辅助路由试运行", ModelOrchestrationCopy.pathwayModeLabel("SHADOW", "影子验证", false))
        assertEquals("智能辅助路由已启用", ModelOrchestrationCopy.pathwayModeLabel("ACTIVE", "正式直通", false))
        assertEquals("关闭", ModelOrchestrationCopy.pathwayModeLabel("OFF", "关闭", false))
        assertTrue(ModelOrchestrationCopy.orchestrationHint(false).contains("快速编排"))
    }

    @Test
    fun modelOrchestrationCopyKeepsDeveloperLabelsInDeveloperMode() {
        assertEquals("L3 主模型思考程度（复杂推理）", ModelOrchestrationCopy.effortRowTitle(true))
        assertEquals("L2 快编排思考程度（Orchestration）", ModelOrchestrationCopy.flashEffortRowTitle(true))
        assertEquals(
            "L3 负责多规格澄清、异常弹窗与结算核验；L2 负责快编排与常规步（默认自动低耗 + 前缀缓存）。",
            ModelOrchestrationCopy.orchestrationHint(true),
        )
        assertEquals("启用 L2 快编排（默认复用主模型）", ModelOrchestrationCopy.fastOrchestratorSwitchTitle(true))
        assertEquals("L3 主模型思考程度", ModelOrchestrationCopy.chooseEffortDialogTitle(true))
        assertEquals("L2 快编排思考程度", ModelOrchestrationCopy.chooseFlashEffortDialogTitle(true))
        assertEquals("L2 快编排模型覆写", ModelOrchestrationCopy.flashModelRowTitle(true))
        assertEquals("L2 快编排模型覆盖（可选）", ModelOrchestrationCopy.flashModelDialogTitle(true))
        assertEquals("L1 符号通路模式", ModelOrchestrationCopy.pathwayModeRowTitle(true))
        assertEquals("L1 符号通路模式", ModelOrchestrationCopy.pathwayModeDialogTitle(true))
        assertEquals("影子验证", ModelOrchestrationCopy.pathwayModeLabel("SHADOW", "影子验证", true))
        assertEquals(
            "符号通路统计：L1直通 2 | L2快编排 3 | L3慢脑 1 | 影子一致率 95%",
            ModelOrchestrationCopy.pathwayStatsText(
                "L1直通 2 | L2快编排 3 | L3慢脑 1 | 影子一致率 95%",
                developerMode = true,
            ),
        )
    }

    private fun context(cancelSignal: () -> Boolean = { false }): SubtaskContextSlice =
        SubtaskContextSlice(
            planId = "plan",
            taskId = "task",
            planGoal = "goal",
            subtask = SubtaskSpec(
                subtaskId = "step",
                goal = "inspect",
                toolWhitelist = SubtaskToolWhitelist(allowedTools = emptySet()),
                maxAttempts = 2,
                timeoutMs = 30_000L,
            ),
            attempt = 1,
            upstreamHandoffs = emptyList(),
            scopedHints = emptyMap(),
            allowedToolNames = emptyList(),
            allowedToolPromptIndex = "",
            cancelSignal = cancelSignal,
        )

    private class ScriptedClient(
        private val block: (Int) -> WorkstationLlmReply,
    ) : WorkstationLlmClient {
        val calls = AtomicInteger(0)

        override fun complete(
            taskId: String,
            messages: List<WorkstationLlmMessage>,
            deadlineNanos: Long,
            cancelHandle: AtomicReference<(() -> Unit)?>,
        ): WorkstationLlmReply = next()

        override fun completeWithTools(
            taskId: String,
            messages: List<WorkstationLlmMessage>,
            toolsJson: String,
            deadlineNanos: Long,
            cancelHandle: AtomicReference<(() -> Unit)?>,
        ): WorkstationLlmReply = next()

        private fun next(): WorkstationLlmReply {
            val attempt = calls.incrementAndGet()
            return block(attempt)
        }
    }
}
