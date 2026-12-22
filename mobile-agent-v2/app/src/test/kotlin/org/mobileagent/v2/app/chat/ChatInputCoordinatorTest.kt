package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.PersonaPreference
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.fastbrain.FastBrainRiskLevel
import org.mobileagent.v2.app.fastbrain.FastBrainRouteOutcome
import org.mobileagent.v2.app.fastbrain.FastBrainRouteResult
import org.mobileagent.v2.app.fastbrain.FirstHopPlan
import org.mobileagent.v2.app.fastbrain.SlowBrainHandoffRequest
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.app.terminal.AgentRunState
import org.mobileagent.v2.app.voice.VoiceDispatchAttempt
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ChatInputCoordinatorTest {
    @Test
    fun analystCommandRoutesToWebResearchAndOthersToModelIo() {
        assertEquals(ChatInputLane.WEB_RESEARCH, ChatInputPolicy.routeLane("/analyst"))
        assertEquals(ChatInputLane.WEB_RESEARCH, ChatInputPolicy.routeLane("  /ANALYST sh510300"))
        assertEquals(ChatInputLane.MODEL_IO, ChatInputPolicy.routeLane("/analystic question"))
        assertEquals(ChatInputLane.MODEL_IO, ChatInputPolicy.routeLane("普通问题"))
        assertEquals(ChatInputLane.MODEL_IO, ChatInputPolicy.routeLane(""))
    }

    @Test
    fun protectedCredentialInterceptionBlocksConfiguredSecretAndBearerLiteral() {
        assertTrue(ChatInputPolicy.containsProtectedCredential("use top-secret-value here", listOf(null, "top-secret-value")))
        assertFalse(ChatInputPolicy.containsProtectedCredential("use another value here", listOf("top-secret-value")))
        assertTrue(ChatInputPolicy.containsProtectedCredential("Authorization: Bearer abc123", emptyList()))
        assertTrue(ChatInputPolicy.containsProtectedCredential("shared_key=xyz", listOf(null)))
        assertFalse(ChatInputPolicy.containsProtectedCredential("clean prompt", listOf(null, "  ")))
    }

    @Test
    fun semanticContextAssemblyPreservesInputsAndCapabilityFlags() {
        val history = listOf(VoiceMemoryTurn("user", "你好"), VoiceMemoryTurn("assistant", "在的"))
        val output = ChatInputPolicy.semanticContext(
            SemanticContextInputs(
                history = history,
                webResearch = "web",
                activity = null,
                persona = PersonaPreference.DEFAULT,
                languageMode = LanguageMode.Fixed(Locale.US),
                deviceEnvironmentSummary = "env-line",
                installedApps = listOf("app-a"),
                guiAvailable = true,
                mode1Available = false,
                workstationAvailable = true,
                quantAvailable = false,
                quantPendingReview = true,
                priceCompareAvailable = false,
                soulProfile = "soul",
                lessonMemory = "lessons",
                accessibilityConnected = true,
            ),
        )
        assertEquals(history, output.history)
        assertEquals("web", output.webResearch)
        assertNull(output.recentModuleActivity)
        assertEquals(PersonaPreference.DEFAULT, output.persona)
        assertEquals(LanguageMode.Fixed(Locale.US), output.languageMode)
        assertEquals("env-line", output.deviceEnvironmentSummary)
        assertEquals(listOf("app-a"), output.installedApps)
        assertTrue(output.capabilitiesSummary.contains("gui_available=true"))
        assertTrue(output.capabilitiesSummary.contains("mode1_available=false"))
        assertTrue(output.capabilitiesSummary.contains("workstation_available=true"))
        assertTrue(output.capabilitiesSummary.contains("quant_available=false"))
        assertTrue(output.capabilitiesSummary.contains("quant_pending_review=true"))
        assertTrue(output.capabilitiesSummary.contains("price_compare_available=false"))
        assertEquals("soul", output.soulProfile)
        assertEquals("lessons", output.lessonMemory)
        assertTrue(output.accessibilityConnected)

        val empty = ChatInputPolicy.semanticContext(
            SemanticContextInputs(
                history = emptyList(),
                webResearch = null,
                activity = null,
                persona = PersonaPreference.DEFAULT,
                languageMode = LanguageMode.AUTO,
                deviceEnvironmentSummary = null,
                installedApps = emptyList(),
                guiAvailable = false,
                mode1Available = false,
                workstationAvailable = false,
                quantAvailable = false,
                quantPendingReview = false,
                priceCompareAvailable = false,
                soulProfile = "",
                lessonMemory = "",
                accessibilityConnected = false,
            ),
        )
        assertTrue(empty.history.isEmpty())
        assertNull(empty.webResearch)
        assertFalse(empty.accessibilityConnected)
        assertTrue(empty.capabilitiesSummary.contains("gui_available=false"))
    }

    @Test
    fun developerCareAndPriceCompareChannelPolicyIsFailClosed() {
        assertFalse(ChannelAdmissionPolicy.exposeDeveloperCapabilities(elderCare = true))
        assertTrue(ChannelAdmissionPolicy.exposeDeveloperCapabilities(elderCare = false))
        assertFalse(ChannelAdmissionPolicy.developerToolsEnabled(elderCare = true, preferenceEnabled = true))
        assertFalse(ChannelAdmissionPolicy.developerToolsEnabled(elderCare = false, preferenceEnabled = false))
        assertTrue(ChannelAdmissionPolicy.developerToolsEnabled(elderCare = false, preferenceEnabled = true))
        assertFalse(ChannelAdmissionPolicy.priceComparisonEnabled(elderCare = true, canUsePriceComparison = true))
        assertFalse(ChannelAdmissionPolicy.priceComparisonEnabled(elderCare = false, canUsePriceComparison = false))
        assertTrue(ChannelAdmissionPolicy.priceComparisonEnabled(elderCare = false, canUsePriceComparison = true))
    }

    @Test
    fun workstationAndQuantChannelPolicyRejectsBusyAndCareStates() {
        val planning = AgentRunState.Planning("r1", "goal", "planning", 1, 1)
        val running = AgentRunState.Running("r1", 1, 3, "tool", "running", 1, false, 1)
        val review = AgentRunState.PendingFinalReview("r1", "s", null, emptyList(), 1, 1, 1, false)
        assertNull(ChannelAdmissionPolicy.workstationRejection(false, AgentRunState.Idle))
        assertEquals("ELDER_CARE_TOOL_UNAVAILABLE", ChannelAdmissionPolicy.workstationRejection(true, AgentRunState.Idle)?.code)
        assertEquals("WORKSTATION_PLAN_PENDING", ChannelAdmissionPolicy.workstationRejection(false, planning)?.code)
        assertEquals("WORKSTATION_BUSY", ChannelAdmissionPolicy.workstationRejection(false, running)?.code)
        assertEquals("WORKSTATION_REVIEW_PENDING", ChannelAdmissionPolicy.workstationRejection(false, review)?.code)
        assertNull(ChannelAdmissionPolicy.quantRejection(elderCare = false, busy = false, datasetReady = true))
        assertEquals("ELDER_CARE_TOOL_UNAVAILABLE", ChannelAdmissionPolicy.quantRejection(true, false, true)?.code)
        assertEquals("QUANT_BUSY", ChannelAdmissionPolicy.quantRejection(false, true, true)?.code)
        assertEquals("QUANT_DATASET_UNAVAILABLE", ChannelAdmissionPolicy.quantRejection(false, false, false)?.code)
    }

    @Test
    fun voiceChannelRejectionChecksCancellationElderCareSettingsAndTaskChannels() {
        val settings = EncryptedConfigStore.CloudSettings(apiKey = "key", model = "model", cascadeModel = "cascade")
        val missingKey = EncryptedConfigStore.CloudSettings(apiKey = null, model = "model", cascadeModel = "cascade")
        val noBudget = EncryptedConfigStore.CloudSettings(apiKey = "key", model = "model", cascadeModel = "cascade", taskStepLimit = 0L)
        fun reject(
            task: OrchestrationTask,
            canStart: Boolean = true,
            elder: Boolean = false,
            price: Boolean = true,
            cloud: EncryptedConfigStore.CloudSettings = settings,
            workstation: String? = null,
            quant: String? = null,
        ) = ChannelAdmissionPolicy.voiceChannelRejection(
            task = task,
            canStart = canStart,
            elderCare = elder,
            priceComparisonEnabled = price,
            settings = cloud,
            deviceRejection = { null },
            guiRejection = { null },
            workstationRejection = { workstation?.let { org.mobileagent.v2.app.orchestration.OrchestrationRejection(it, it) } },
            quantRejection = { quant?.let { org.mobileagent.v2.app.orchestration.OrchestrationRejection(it, it) } },
            voiceAdmission = { VoiceDispatchAttempt.ACCEPTED },
        )

        val workstationTask = OrchestrationTask.Workstation("build", planFirst = true)
        val quantTask = OrchestrationTask.Quant("backtest")
        assertEquals("HALTED_USER_KILL", reject(workstationTask, canStart = false)?.code)
        assertNull(reject(workstationTask))
        assertEquals("ELDER_CARE_TOOL_UNAVAILABLE", reject(workstationTask, elder = true, workstation = "ELDER_CARE_TOOL_UNAVAILABLE")?.code)
        assertEquals("WORKSTATION_BUSY", reject(workstationTask, workstation = "WORKSTATION_BUSY")?.code)
        assertEquals("QUANT_BUSY", reject(quantTask, quant = "QUANT_BUSY")?.code)
        assertEquals("PRICE_COMPARE_DISABLED", reject(OrchestrationTask.PriceCompare("price"), price = false)?.code)
        assertNull(reject(OrchestrationTask.PriceCompare("price"), price = true, cloud = missingKey))
        assertEquals("TASK_MODEL_UNCONFIGURED", reject(workstationTask, cloud = missingKey)?.code)
        assertEquals("TASK_MODEL_UNCONFIGURED", reject(OrchestrationTask.WebResearch("news", "s1"), cloud = missingKey)?.code)
        assertEquals("STEP_BUDGET_EXHAUSTED", reject(workstationTask, cloud = noBudget)?.code)
    }

    @Test
    fun recordDeviceFirstHopPolicyRecordsCompletedAndBlockedAndSkipsSlowBrain() {
        val completed = ChatInputPolicy.firstHopActivity(
            "打开微信",
            FirstHopPlan.CompletedZeroToken(route(), "tier0", "已打开微信"),
        )
        assertNotNull(completed)
        assertEquals(org.mobileagent.v2.app.CrossModuleActivityBoard.Module.MODE1_GUI, completed?.module)
        assertEquals(org.mobileagent.v2.app.CrossModuleActivityBoard.Status.SUCCEEDED, completed?.status)
        assertEquals("已打开微信", completed?.summary)

        val l2 = ChatInputPolicy.firstHopActivity(
            "支付",
            FirstHopPlan.BlockedHardStop(route(), "tier0", requiresL2Approval = true, reasonCode = "L2", blockMessage = "需确认"),
        )
        assertEquals(org.mobileagent.v2.app.CrossModuleActivityBoard.Status.BLOCKED, l2?.status)
        assertEquals("这一步需要你亲自确认，我先替你把关。", l2?.summary)

        val killed = ChatInputPolicy.firstHopActivity(
            "打开设置",
            FirstHopPlan.BlockedHardStop(route(), "tier0", requiresL2Approval = false, reasonCode = "HALTED_USER_KILL", blockMessage = "stop"),
        )
        assertEquals("急停已触发，操作已停止。", killed?.summary)

        val blocked = ChatInputPolicy.firstHopActivity(
            "点击按钮",
            FirstHopPlan.BlockedHardStop(route(), "tier0", requiresL2Approval = false, reasonCode = "TAINT", blockMessage = "blocked"),
        )
        assertEquals("这一步没通过安全检查，操作未执行。", blocked?.summary)

        val handoff = ChatInputPolicy.firstHopActivity(
            "复杂任务",
            FirstHopPlan.ProceedToSlowBrain(route(), "tier0", SlowBrainHandoffRequest("g", "g", "cap"), false),
        )
        assertNull(handoff)
    }

    @Test
    fun capabilityCardSummaryPrefersDecisionCardsAndFallsBack() {
        val summary: (MarsCapabilityCard) -> String = { "card:${it.id}" }
        val decision = OrchestrationDecision.DirectReply(
            reply = "ok",
            capabilityCards = listOf(MarsCapabilityCard.QUANT_RECONCILE, MarsCapabilityCard.HASH_AUDIT),
        )
        assertEquals("card:quant_reconcile\ncard:hash_audit", ChatInputPolicy.capabilityCardSummary(decision, "fallback", summary))
        assertEquals(
            "fallback",
            ChatInputPolicy.capabilityCardSummary(OrchestrationDecision.DirectReply(reply = "ok"), "fallback", summary),
        )
        assertEquals(
            "fallback",
            ChatInputPolicy.capabilityCardSummary(OrchestrationDecision.Blocked("CODE", "msg"), "fallback", summary),
        )
    }

    @Test
    fun chatSessionLockSelectionAndCreationRemainConsistent() {
        val state = ChatSessionState()
        val hookCalls = mutableListOf<String?>()
        assertNull(state.activeSessionId)
        assertNull(state.clarifierFor("s1"))

        val first = state.select("s1") { hookCalls.add(it) }
        assertTrue(first.changed)
        assertNull(first.previous)
        assertEquals(listOf<String?>(null), hookCalls)
        assertEquals("s1", state.activeSessionId)
        val clarifier1 = state.clarifierFor("s1")
        assertNotNull(clarifier1)
        assertSame(clarifier1, state.clarifierFor("s1"))
        assertNull(state.clarifierFor("s2"))

        val same = state.select("s1") { hookCalls.add(it) }
        assertFalse(same.changed)
        assertEquals(1, hookCalls.size)
        assertSame(clarifier1, state.clarifierFor("s1"))

        val switched = state.select("s2") { hookCalls.add(it) }
        assertTrue(switched.changed)
        assertEquals("s1", switched.previous)
        assertEquals(listOf<String?>(null, "s1"), hookCalls)
        val clarifier2 = state.clarifierFor("s2")
        assertNotNull(clarifier2)
        assertNotSame(clarifier1, clarifier2)
        assertNull(state.clarifierFor("s1"))

        state.select(null) { hookCalls.add(it) }
        val created = AtomicInteger()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..4).map {
                pool.submit<String> {
                    start.await()
                    state.ensure(
                        create = {
                            Thread.sleep(10)
                            created.incrementAndGet()
                            "created-session"
                        },
                        onChanged = { hookCalls.add(it) },
                    )
                }
            }
            start.countDown()
            val ids = futures.map { it.get(2, TimeUnit.SECONDS) }
            assertEquals(setOf("created-session"), ids.toSet())
            assertEquals(1, created.get())
            assertEquals("created-session", state.activeSessionId)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun route() = FastBrainRouteResult(
        outcome = FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN,
        action = null,
        riskLevel = FastBrainRiskLevel.L1,
        reasonCode = "TEST",
        message = "test",
    )
}
