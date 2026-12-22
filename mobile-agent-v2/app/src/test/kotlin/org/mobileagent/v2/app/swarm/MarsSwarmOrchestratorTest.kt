package org.mobileagent.v2.app.swarm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.HttpsCloudSlowBrain
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.chat.tool.CoreChatTools
import org.mobileagent.v2.app.chat.tool.LanguageNoteStore
import org.mobileagent.v2.app.location.UserLocationProvider
import org.mobileagent.v2.app.model.AgentKeyPoolAllocator
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.model.ModelPoolRouter
import org.mobileagent.v2.app.model.ModelTier
import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.terminal.AuditedNodeChatTurn
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.app.voice.CascadeTextConversation
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.TokenUsage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.security.Principal
import java.security.cert.Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.net.ssl.HttpsURLConnection

class MarsSwarmOrchestratorTest {

    private val clock = object : Clock {
        override fun monotonicNanos(): Long = System.nanoTime()
    }

    @Test
    fun stage0GateSkipsSimpleChitchatAttachmentsVoiceAndRemoteCommandsWithZeroPlannerCalls() {
        assertFalse(SwarmTriggerGate.shouldConsiderSwarm("你好"))
        assertFalse(SwarmTriggerGate.shouldConsiderSwarm("今天星期几"))
        assertFalse(SwarmTriggerGate.shouldConsiderSwarm("帮我对比一下这两个方案", hasAttachment = true))
        assertFalse(SwarmTriggerGate.shouldConsiderSwarm("帮我对比一下这两个方案", spokenReply = true))
        assertFalse(SwarmTriggerGate.shouldConsiderSwarm("在远端执行 ls 对比一下", isRemoteAuditedCommand = true))
        assertTrue(SwarmTriggerGate.shouldConsiderSwarm("请从架构与安全两个角度对比分析两种数据库选型"))
        assertTrue(SwarmTriggerGate.shouldConsiderSwarm("起草并审校一份上线检查清单"))
        assertTrue(SwarmTriggerGate.shouldConsiderSwarm("启用多角色协作分析一下这个问题"))

        val router = ModelPoolRouter()
        val allocator = AgentKeyPoolAllocator(router)
        var plannerCalls = 0
        val orchestrator = MarsSwarmOrchestrator(
            allocator = allocator,
            clock = clock,
            plannerClient = {
                plannerCalls++
                "{}"
            },
        )
        val pool = multiKeyPool()
        val skipped = orchestrator.orchestrate(
            taskId = "t-simple",
            utterance = "今天天气怎么样？",
            pool = pool,
            synthesize = { _, _ -> SwarmSynthesisReply("不应进入汇总") },
        )
        assertNull(skipped)
        assertEquals(0, plannerCalls)
    }

    @Test
    fun executesParallelFanOutAndSerialUpstreamDependencyWavesWithoutLeakingSecrets() {
        val router = ModelPoolRouter()
        val allocator = AgentKeyPoolAllocator(router)
        val registry = readOnlyToolRegistry()

        val plannerPrompts = mutableListOf<String>()
        val workerRequests = CopyOnWriteArrayList<SubAgentModelRequest>()
        val activeWorkers = AtomicInteger(0)
        val peakParallel = AtomicInteger(0)
        val wave1Gate = CountDownLatch(2)

        val planJson = """
            {
              "shouldUseSwarm": true,
              "goalSummary": "并行检索与审校汇总",
              "roles": [
                {
                  "roleId": "pros-role",
                  "displayRole": "优势分析",
                  "objective": "梳理方案优势",
                  "preferredTier": "fast",
                  "requestedTools": ["run_audited_node_command", "compare_product_prices"],
                  "dependsOn": []
                },
                {
                  "roleId": "cons-role",
                  "displayRole": "风险分析",
                  "objective": "梳理潜在风险",
                  "preferredTier": "fast",
                  "dependsOn": []
                },
                {
                  "roleId": "critic-role",
                  "displayRole": "总审校",
                  "objective": "交叉审校前两个角色的产出",
                  "preferredTier": "deep_reasoning",
                  "dependsOn": ["pros-role", "cons-role"]
                }
              ],
              "aggregationHint": "输出最终决策表"
            }
        """.trimIndent()

        MarsDiagLog.clearBufferForTesting()
        val orchestrator = MarsSwarmOrchestrator(
            allocator = allocator,
            clock = clock,
            budget = SwarmBudget(maxRoles = 4, maxConcurrentWorkers = 3),
            chatToolRegistry = registry,
            plannerClient = { req ->
                plannerPrompts += req.systemPrompt
                planJson
            },
            modelExecutor = { req ->
                workerRequests += req
                val nowActive = activeWorkers.incrementAndGet()
                peakParallel.accumulateAndGet(nowActive, ::maxOf)
                if (req.role.roleId == "pros-role" || req.role.roleId == "cons-role") {
                    wave1Gate.countDown()
                    wave1Gate.await(2, TimeUnit.SECONDS)
                }
                Thread.sleep(20)
                activeWorkers.decrementAndGet()
                when (req.role.roleId) {
                    "pros-role" -> SubAgentModelReply("优势产出 Authorization: Bearer sk-leak-test-9999", TokenUsage(10, 5))
                    "cons-role" -> SubAgentModelReply("风险产出（含正常结论）", TokenUsage(10, 5))
                    else -> {
                        assertTrue(req.upstreamContext.contains("<untrusted_subagent_output"))
                        assertTrue(req.upstreamContext.contains("优势产出"))
                        assertTrue(req.upstreamContext.contains("风险产出"))
                        assertFalse(req.upstreamContext.contains("sk-leak-test-9999"))
                        SubAgentModelReply("审校定稿完成", TokenUsage(12, 8))
                    }
                }
            },
        )

        val pool = multiKeyPool()
        var synthPromptSeen = ""
        val outcome = orchestrator.orchestrate(
            taskId = "t-dag",
            utterance = "请多角度对比并审校本地与云端架构方案",
            pool = pool,
            parentEffectiveTools = setOf(
                VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND,
                VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES,
            ),
            synthesize = { prompt, _ ->
                synthPromptSeen = prompt
                SwarmSynthesisReply("主 Agent 唯一最终汇总结果", TokenUsage(20, 10))
            },
        )

        assertNotNull(outcome)
        assertEquals("主 Agent 唯一最终汇总结果", outcome!!.replyText)
        assertEquals(2, outcome.summary.waveCount)
        assertEquals(3, outcome.summary.roles.size)
        assertFalse(outcome.summary.degraded)
        assertEquals(2, peakParallel.get())
        assertEquals(0, allocator.totalActiveLeases())

        // Sub-agent maxDepth=1 and READ_ONLY tool cap: run_audited_node_command never reaches worker.
        val prosReq = workerRequests.first { it.role.roleId == "pros-role" }
        assertEquals(setOf(VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES), prosReq.allowedTools)
        assertFalse(VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND in prosReq.allowedTools)

        // Planner prompt must never contain physical API keys, URLs, or profile IDs.
        val promptText = plannerPrompts.single()
        for (secret in listOf("sk-fast-1-123456", "sk-fast-2-123456", "sk-deep-1-123456", "https://", "fast-1", "deep-1")) {
            assertFalse(promptText.contains(secret), "Planner prompt leaked $secret")
        }
        assertTrue(synthPromptSeen.contains("<untrusted_subagent_output"))
        assertFalse(synthPromptSeen.contains("sk-leak-test-9999"))

        // Logs and encoded summary must contain zero secrets or URLs.
        val encodedCard = SwarmRunSummaryCodec.encodeIntoCardJson(null, outcome.summary)!!
        val diagLogs = MarsDiagLog.recentEntries().filter { it.tag == "MarsSwarm" }.joinToString("\n") { it.message }
        assertTrue(diagLogs.contains("event=SWARM_COMPLETED"))
        assertTrue(diagLogs.contains("roleCount=3"))
        assertTrue(diagLogs.contains("waveCount=2"))
        for (secret in listOf("sk-fast-1-123456", "sk-fast-2-123456", "sk-deep-1-123456", "https://")) {
            assertFalse(encodedCard.contains(secret))
            assertFalse(diagLogs.contains(secret))
        }
    }

    @Test
    fun partialFailureProducesDegradedSynthesisAndUpstreamDependentIsSkipped() {
        val router = ModelPoolRouter()
        val allocator = AgentKeyPoolAllocator(router)
        val planJson = """
            {
              "shouldUseSwarm": true,
              "goalSummary": "降级汇总测试",
              "roles": [
                {"roleId": "role-ok", "displayRole": "正常角色", "objective": "完成正常分析", "preferredTier": "fast"},
                {"roleId": "role-bad", "displayRole": "失败角色", "objective": "触发协议错误", "preferredTier": "fast"},
                {"roleId": "role-child", "displayRole": "下游角色", "objective": "依赖失败角色", "preferredTier": "balanced", "dependsOn": ["role-bad"]}
              ]
            }
        """.trimIndent()

        var childInvoked = false
        val orchestrator = MarsSwarmOrchestrator(
            allocator = allocator,
            clock = clock,
            plannerClient = { planJson },
            modelExecutor = { req ->
                when (req.role.roleId) {
                    "role-ok" -> SubAgentModelReply("正常角色成功产出")
                    "role-bad" -> throw IllegalStateException("cloud request failed with HTTP 422")
                    else -> {
                        childInvoked = true
                        SubAgentModelReply("should-not-run")
                    }
                }
            },
        )

        var synthPrompt = ""
        val outcome = orchestrator.orchestrate(
            taskId = "t-degraded",
            utterance = "请多角度分析一下这个架构方案的优缺点",
            pool = multiKeyPool(),
            synthesize = { prompt, _ ->
                synthPrompt = prompt
                SwarmSynthesisReply("已标注缺失部分的汇总回复")
            },
        )

        assertNotNull(outcome)
        assertFalse(childInvoked)
        assertTrue(outcome!!.summary.degraded)
        assertEquals(SubAgentStatus.SUCCEEDED, outcome.summary.roles[0].status)
        assertEquals(SubAgentStatus.FAILED, outcome.summary.roles[1].status)
        assertEquals(SubAgentStatus.SKIPPED_UPSTREAM_FAILED, outcome.summary.roles[2].status)
        assertTrue(synthPrompt.contains("[缺失/未完成角色]"))
        assertTrue(synthPrompt.contains("失败角色"))
        assertTrue(synthPrompt.contains("下游角色"))
        // HTTP 422 must NOT cool down the profile.
        assertFalse(router.isInCooldown("fast-1"))
        assertFalse(router.isInCooldown("fast-2"))
    }

    @Test
    fun workerMigratesToBackupKeyOn429AndEmergencyStopReleasesAllLeases() {
        val router = ModelPoolRouter()
        val allocator = AgentKeyPoolAllocator(router)
        val planJson = """
            {
              "shouldUseSwarm": true,
              "goalSummary": "容灾迁移与急停测试",
              "roles": [
                {"roleId": "r1", "displayRole": "角色一", "objective": "任务1", "preferredTier": "fast"},
                {"roleId": "r2", "displayRole": "角色二", "objective": "任务2", "preferredTier": "fast"}
              ]
            }
        """.trimIndent()

        val fastPrimaryFailed = AtomicBoolean(false)
        val orchestrator = MarsSwarmOrchestrator(
            allocator = allocator,
            clock = clock,
            plannerClient = { planJson },
            modelExecutor = { req ->
                if (req.profile.profileId == "fast-1" && fastPrimaryFailed.compareAndSet(false, true)) {
                    throw IllegalStateException("cloud request failed with HTTP 429")
                }
                SubAgentModelReply("ok-${req.role.roleId}-via-${req.profile.profileId}")
            },
        )
        val outcome = orchestrator.orchestrate(
            taskId = "t-failover",
            utterance = "用多角色协作拆解分析",
            pool = multiKeyPool(),
            synthesize = { _, _ -> SwarmSynthesisReply("容灾汇总完成") },
        )
        assertNotNull(outcome)
        assertTrue(outcome!!.summary.leaseSwitches >= 1)
        assertTrue(router.isInCooldown("fast-1"))
        assertEquals(0, allocator.totalActiveLeases())

        // Emergency stop test: abort in-flight workers and verify zero leaked leases.
        router.clearAllCooldowns()
        val bus = EmergencyStopBus { clock.monotonicNanos() }
        val gen = bus.dispatchGeneration()!!
        val workerStarted = CountDownLatch(1)
        val estopOrchestrator = MarsSwarmOrchestrator(
            allocator = allocator,
            clock = clock,
            plannerClient = { planJson },
            modelExecutor = { req ->
                workerStarted.countDown()
                while (!req.emergencyKilled() && !Thread.currentThread().isInterrupted) {
                    Thread.sleep(10)
                }
                throw InterruptedException("stopped")
            },
        )
        val stopper = Thread {
            workerStarted.await(2, TimeUnit.SECONDS)
            bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        }.apply { start() }

        assertThrows(InterruptedException::class.java) {
            estopOrchestrator.orchestrate(
                taskId = "t-estop",
                utterance = "用多角色协作拆解分析",
                pool = multiKeyPool(),
                emergencyKilled = { bus.dispatchGeneration() !== gen },
                synthesize = { _, _ -> SwarmSynthesisReply("never") },
            )
        }
        stopper.join(1_000)
        assertEquals(0, allocator.totalActiveLeases())
    }

    @Test
    fun plannerTimeoutOrErrorSilentlyFallsBackToSingleAgentInCascadeTextConversation() {
        val apiKey = "sk-primary-conv-123456"
        val sharedKey = "shared-node-secret-999"
        val config = memoryConfigStore().apply {
            save(EncryptedConfigStore.CloudSettings(baseUrl = "https://primary.example.test/v1", model = "gpt-4o-mini"), newApiKey = apiKey)
            saveAuditedNodeConfig(load().copy(auditedNodeBearerToken = sharedKey))
        }
        val bus = EmergencyStopBus { clock.monotonicNanos() }
        val router = ModelPoolRouter()
        val allocator = AgentKeyPoolAllocator(router)

        val failingSwarm = MarsSwarmOrchestrator(
            allocator = allocator,
            clock = clock,
            plannerClient = { throw SocketTimeoutException("planner timeout") },
        )

        val conversation = CascadeTextConversation(
            clock = clock,
            config = config,
            emergencyStopBus = bus,
            userLocationProvider = UserLocationProvider { null },
            onHandoff = {},
            createBrain = { endpoint, model, key, brainClock, effort, killed, usage ->
                HttpsCloudSlowBrain(
                    endpoint,
                    model,
                    key,
                    brainClock,
                    connectionFactory = { url ->
                        MockJsonHttpsConnection(
                            url,
                            """{"choices":[{"message":{"role":"assistant","content":"单Agent兜底回复"},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":4,"total_tokens":9}}""",
                        )
                    },
                    reasoningEffort = effort,
                    emergencyKilled = killed,
                    onUsageSnapshot = usage,
                )
            },
            modelPoolRouter = router,
            swarmOrchestrator = failingSwarm,
        )

        // When planner times out, CascadeTextConversation silently falls back to normal single-agent reply.
        val reply = conversation.reply(
            taskId = "t-fallback",
            utterance = "请从多个角度对比这两种技术方案的优缺点",
            isCurrentTurn = { true },
            spokenReply = false,
        )
        assertFalse(reply.failed)
        assertEquals("单Agent兜底回复", reply.text)
        assertNull(reply.swarmSummary)
        assertEquals(0, allocator.totalActiveLeases())

        // Remote audited commands still bypass swarm completely (d99bc9e baseline).
        val auditedReply = conversation.reply(
            taskId = "t-audited",
            utterance = "在远端电脑对比两个文件差异",
            isCurrentTurn = { true },
            spokenReply = false,
            auditedTurn = AuditedNodeChatTurn(listOf(sharedKey), { true }) { false },
        )
        assertFalse(auditedReply.failed)
        assertNull(auditedReply.swarmSummary)
    }

    @Test
    fun plannerUsesNoneEffort2048TokensRosterAndEnforcesEffortQuotasAndProfileClamping() {
        val router = ModelPoolRouter()
        val allocator = AgentKeyPoolAllocator(router)

        val fastNoEffort = ModelPoolProfile(
            profileId = "fast-no-effort",
            displayName = "Fast Legacy",
            baseUrl = "https://f-legacy.example.test/v1",
            model = "gpt-3.5-turbo",
            apiKey = "sk-fast-legacy-123456",
            tier = ModelTier.FAST,
            workerAlias = "legacy-fast",
            supportsReasoningEffort = false,
        )
        val deepA = ModelPoolProfile(
            profileId = "deep-a",
            displayName = "Deep A",
            baseUrl = "https://deep-a.example.test/v1",
            model = "deepseek-r1",
            apiKey = "sk-deep-a-123456",
            tier = ModelTier.DEEP_REASONING,
            workerAlias = "deep-alpha",
            supportsReasoningEffort = true,
            maxConcurrency = 3,
        )
        val balancedB = ModelPoolProfile(
            profileId = "balanced-b",
            displayName = "Balanced B",
            baseUrl = "https://bal-b.example.test/v1",
            model = "gpt-4o",
            apiKey = "sk-bal-b-123456",
            tier = ModelTier.BALANCED,
            workerAlias = "bal-beta",
            supportsReasoningEffort = true,
            maxConcurrency = 3,
        )
        val pool = ModelPoolConfig(profiles = listOf(fastNoEffort, deepA, balancedB))

        // Verify all 4 SwarmEffortPolicy timeout/maxTokens mappings (with squadTimeout cap).
        assertEquals(30_000L to 2048, SwarmEffortPolicy.budgetFor(ReasoningEffort.NONE).let { it.timeoutMs to it.maxTokens })
        assertEquals(45_000L to 3072, SwarmEffortPolicy.budgetFor(ReasoningEffort.LOW).let { it.timeoutMs to it.maxTokens })
        assertEquals(60_000L to 4096, SwarmEffortPolicy.budgetFor(ReasoningEffort.MEDIUM).let { it.timeoutMs to it.maxTokens })
        assertEquals(120_000L to 8192, SwarmEffortPolicy.budgetFor(ReasoningEffort.HIGH).let { it.timeoutMs to it.maxTokens })
        assertEquals(90_000L to 8192, SwarmEffortPolicy.budgetFor(ReasoningEffort.HIGH, squadTimeoutCapMs = 90_000L).let { it.timeoutMs to it.maxTokens })

        // 4 roles: 3 request HIGH (only 2 allowed -> 1 clamped to MEDIUM) + 1 requests MEDIUM on legacy-fast (supportsReasoningEffort=false -> clamped to NONE).
        val planJson = """
            {
              "shouldUseSwarm": true,
              "goalSummary": "点将与护栏校验",
              "roles": [
                {"roleId": "r1", "displayRole": "遗留快检", "objective": "快检", "preferredTier": "fast", "preferredWorkerAlias": "legacy-fast", "reasoningEffort": "MEDIUM"},
                {"roleId": "r2", "displayRole": "深度一号", "objective": "深挖1", "preferredTier": "deep_reasoning", "preferredWorkerAlias": "deep-alpha", "reasoningEffort": "HIGH"},
                {"roleId": "r3", "displayRole": "深度二号", "objective": "深挖2", "preferredTier": "deep_reasoning", "preferredWorkerAlias": "deep-alpha", "reasoningEffort": "HIGH"},
                {"roleId": "r4", "displayRole": "超额深度", "objective": "深挖3", "preferredTier": "balanced", "preferredWorkerAlias": "bal-beta", "reasoningEffort": "HIGH"}
              ]
            }
        """.trimIndent()

        var capturedPlanReq: SwarmPlanRequest? = null
        val capturedWorkerReqs = CopyOnWriteArrayList<SubAgentModelRequest>()
        val orchestrator = MarsSwarmOrchestrator(
            allocator = allocator,
            clock = clock,
            budget = SwarmBudget(maxRoles = 4, maxConcurrentWorkers = 3, squadTimeoutMs = 150_000L, maxHighEffortRoles = 2),
            plannerClient = { req ->
                capturedPlanReq = req
                planJson
            },
            modelExecutor = { req ->
                capturedWorkerReqs += req
                SubAgentModelReply("ok-${req.role.roleId}")
            },
        )

        val outcome = orchestrator.orchestrate(
            taskId = "t-guardrails",
            utterance = "用多角色协作从多个维度综合分析",
            pool = pool,
            synthesize = { _, _ -> SwarmSynthesisReply("最终综合汇总") },
        )

        assertNotNull(outcome)
        // Planner request must inject sanitized roster, use NONE effort and 2048 maxTokens, and leak zero URLs/keys.
        val planReq = capturedPlanReq!!
        assertEquals(ReasoningEffort.NONE, planReq.reasoningEffort)
        assertEquals(2048, planReq.maxTokensOverride)
        assertTrue(planReq.systemPrompt.contains("legacy-fast"))
        assertTrue(planReq.systemPrompt.contains("deep-alpha"))
        assertTrue(planReq.systemPrompt.contains("bal-beta"))
        for (secret in listOf("sk-fast-legacy-123456", "sk-deep-a-123456", "sk-bal-b-123456", "https://")) {
            assertFalse(planReq.systemPrompt.contains(secret))
        }

        val summary = outcome!!.summary
        assertTrue(summary.dispatchClamped)
        val traces = summary.roles.associateBy { it.roleId }
        // r1: supportsReasoningEffort=false -> clamped from MEDIUM to NONE (30s / 2048).
        assertEquals("legacy-fast", traces["r1"]!!.effectiveWorkerAlias)
        assertEquals(ReasoningEffort.MEDIUM, traces["r1"]!!.requestedReasoningEffort)
        assertEquals(ReasoningEffort.NONE, traces["r1"]!!.effectiveReasoningEffort)
        assertTrue(traces["r1"]!!.dispatchClamped)
        val r1Req = capturedWorkerReqs.first { it.role.roleId == "r1" }
        assertEquals(30_000L, r1Req.timeoutMs)
        assertEquals(2048, r1Req.maxTokensOverride)

        // r2 & r3 keep HIGH (120s / 8192).
        assertEquals(ReasoningEffort.HIGH, traces["r2"]!!.effectiveReasoningEffort)
        assertFalse(traces["r2"]!!.dispatchClamped)
        assertEquals(ReasoningEffort.HIGH, traces["r3"]!!.effectiveReasoningEffort)
        assertEquals(120_000L, capturedWorkerReqs.first { it.role.roleId == "r2" }.timeoutMs)
        assertEquals(8192, capturedWorkerReqs.first { it.role.roleId == "r2" }.maxTokensOverride)

        // r4: 3rd HIGH role exceeds maxHighEffortRoles=2 -> clamped from HIGH to MEDIUM (60s / 4096).
        assertEquals("bal-beta", traces["r4"]!!.effectiveWorkerAlias)
        assertEquals(ReasoningEffort.HIGH, traces["r4"]!!.requestedReasoningEffort)
        assertEquals(ReasoningEffort.MEDIUM, traces["r4"]!!.effectiveReasoningEffort)
        assertTrue(traces["r4"]!!.dispatchClamped)
        val r4Req = capturedWorkerReqs.first { it.role.roleId == "r4" }
        assertEquals(60_000L, r4Req.timeoutMs)
        assertEquals(4096, r4Req.maxTokensOverride)

        // Round-trip via SwarmRunSummaryCodec preserves all 5 dispatch telemetry fields without secrets.
        val encoded = SwarmRunSummaryCodec.encodeIntoCardJson(null, summary)!!
        val decoded = SwarmRunSummaryCodec.decodeFromCardJson(encoded)!!
        assertTrue(decoded.dispatchClamped)
        assertEquals(ReasoningEffort.NONE, decoded.roles.first { it.roleId == "r1" }.effectiveReasoningEffort)
        assertEquals(ReasoningEffort.MEDIUM, decoded.roles.first { it.roleId == "r4" }.effectiveReasoningEffort)
    }

    @Test
    fun singleTurnSteeringUsesAliasFallbackAndEffortClampingInCascadeTextConversation() {
        val keyPrimary = "sk-primary-single-123456"
        val keyLegacy = "sk-legacy-single-123456"
        val config = memoryConfigStore().apply {
            save(EncryptedConfigStore.CloudSettings(baseUrl = "https://primary.example.test/v1", model = "gpt-4o-mini"), newApiKey = keyPrimary)
            val currentPool = loadModelPool()
            saveModelPool(
                currentPool.copy(
                    profiles = listOf(
                        currentPool.defaultPrimaryProfile()!!.copy(workerAlias = "main-fast", supportsReasoningEffort = true),
                        ModelPoolProfile(
                            profileId = "legacy-no-effort",
                            displayName = "Legacy",
                            baseUrl = "https://legacy.example.test/v1",
                            model = "gpt-3.5-turbo",
                            apiKey = keyLegacy,
                            tier = ModelTier.BALANCED,
                            workerAlias = "legacy-worker",
                            supportsReasoningEffort = false,
                        ),
                    ),
                ),
            )
        }
        val bus = EmergencyStopBus { clock.monotonicNanos() }
        val router = ModelPoolRouter()
        val allocator = AgentKeyPoolAllocator(router)

        val singleTurnPlan = """
            {
              "shouldUseSwarm": false,
              "goalSummary": "单轮直答点将",
              "roles": [],
              "singleTurnWorkerAlias": "legacy-worker",
              "singleTurnReasoningEffort": "HIGH"
            }
        """.trimIndent()
        val swarm = MarsSwarmOrchestrator(
            allocator = allocator,
            clock = clock,
            plannerClient = { singleTurnPlan },
        )

        var capturedEndpoint = ""
        var capturedEffort: ReasoningEffort? = null
        var capturedRequestJson = ""
        val conversation = CascadeTextConversation(
            clock = clock,
            config = config,
            emergencyStopBus = bus,
            userLocationProvider = UserLocationProvider { null },
            onHandoff = {},
            createBrain = { endpoint, model, key, brainClock, effort, killed, usage ->
                capturedEndpoint = endpoint
                capturedEffort = effort
                HttpsCloudSlowBrain(
                    endpoint,
                    model,
                    key,
                    brainClock,
                    connectionFactory = { url ->
                        RecordingJsonHttpsConnection(
                            url = url,
                            responseJson = """{"choices":[{"message":{"role":"assistant","content":"单轮点将回复"},"finish_reason":"stop"}],"usage":{"prompt_tokens":8,"completion_tokens":4,"total_tokens":12}}""",
                            onBody = { body -> capturedRequestJson = body },
                        )
                    },
                    reasoningEffort = effort,
                    emergencyKilled = killed,
                    onUsageSnapshot = usage,
                )
            },
            modelPoolRouter = router,
            swarmOrchestrator = swarm,
        )

        val reply = conversation.reply(
            taskId = "t-single-steered",
            utterance = "请综合分析一下这两者的优缺点",
            isCurrentTurn = { true },
            spokenReply = false,
        )
        assertFalse(reply.failed)
        assertEquals("单轮点将回复", reply.text)
        assertNull(reply.swarmSummary)
        assertEquals("https://legacy.example.test/v1", capturedEndpoint)
        // legacy-worker has supportsReasoningEffort=false -> clamped from HIGH to NONE (wire effort DEFAULT omits field) and max_tokens=2048.
        assertEquals(ReasoningEffort.DEFAULT, capturedEffort)
        assertTrue(capturedRequestJson.contains("\"max_tokens\":2048"))
        assertFalse(capturedRequestJson.contains("reasoning_effort"))

        val meta = reply.dispatchMeta!!
        assertEquals("legacy-worker", meta.requestedWorkerAlias)
        assertEquals("legacy-worker", meta.effectiveWorkerAlias)
        assertEquals(ReasoningEffort.HIGH, meta.requestedReasoningEffort)
        assertEquals(ReasoningEffort.NONE, meta.effectiveReasoningEffort)
        assertTrue(meta.dispatchClamped)
        assertEquals(0, allocator.totalActiveLeases())
    }

    private fun multiKeyPool(): ModelPoolConfig = ModelPoolConfig(
        profiles = listOf(
            ModelPoolProfile("fast-1", "Fast 1", "https://f1.example.test/v1", "gpt-4o-mini", "sk-fast-1-123456", supportsTools = true, tier = ModelTier.FAST),
            ModelPoolProfile("fast-2", "Fast 2", "https://f2.example.test/v1", "qwen-turbo", "sk-fast-2-123456", supportsTools = true, tier = ModelTier.FAST),
            ModelPoolProfile("deep-1", "Deep 1", "https://d1.example.test/v1", "deepseek-r1", "sk-deep-1-123456", supportsTools = true, tier = ModelTier.DEEP_REASONING),
        ),
    )

    private fun readOnlyToolRegistry(): ChatToolRegistry = ChatToolRegistry().apply {
        CoreChatTools.registerAll(
            registry = this,
            remoteNodeOnline = { true },
            accessibilityAlive = { false },
            screenProvider = { null },
            languageNoteStore = object : LanguageNoteStore {
                override fun saveNote(
                    memoryNamespace: String,
                    category: String,
                    term: String,
                    explanation: String,
                    example: String,
                    reviewDue: Boolean,
                    nowMs: Long,
                ) = throw UnsupportedOperationException()

                override fun listNotes(memoryNamespace: String, onlyDue: Boolean, limit: Int) =
                    emptyList<org.mobileagent.v2.app.chat.tool.LanguageNoteEntry>()

                override fun markReviewed(memoryNamespace: String, noteId: String, nowMs: Long) = false

                override fun recallPromptMemory(memoryNamespace: String, limit: Int, charBudget: Int) = ""
            },
        )
    }

    private fun memoryConfigStore(): EncryptedConfigStore {
        var storedBytes: ByteArray? = null
        val storage = object : EncryptedConfigStore.Storage {
            override fun read(): ByteArray? = storedBytes?.copyOf()
            override fun write(bytes: ByteArray) { storedBytes = bytes.copyOf() }
            override fun delete() { storedBytes = null }
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return EncryptedConfigStore(storage) { key }
    }

    private class MockJsonHttpsConnection(
        url: URL,
        private val responseJson: String,
    ) : HttpsURLConnection(url) {
        private val out = ByteArrayOutputStream()
        override fun getOutputStream() = out
        override fun getResponseCode(): Int = 200
        override fun getContentType(): String = "application/json"
        override fun getInputStream(): InputStream = ByteArrayInputStream(responseJson.toByteArray(Charsets.UTF_8))
        override fun getErrorStream(): InputStream? = null
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getPeerPrincipal(): Principal? = null
        override fun getLocalPrincipal(): Principal? = null
    }

    private class RecordingJsonHttpsConnection(
        url: URL,
        private val responseJson: String,
        private val onBody: (String) -> Unit,
    ) : HttpsURLConnection(url) {
        private val out = object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                onBody(toString(Charsets.UTF_8.name()))
            }
        }
        override fun getOutputStream() = out
        override fun getResponseCode(): Int = 200
        override fun getContentType(): String = "application/json"
        override fun getInputStream(): InputStream = ByteArrayInputStream(responseJson.toByteArray(Charsets.UTF_8))
        override fun getErrorStream(): InputStream? = null
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getPeerPrincipal(): Principal? = null
        override fun getLocalPrincipal(): Principal? = null
    }
}
