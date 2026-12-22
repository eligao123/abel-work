package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.AccessibilityTreePruner
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.TaskRuntimeExecutors
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.orchestration.CloudSemanticIntentRouter
import org.mobileagent.v2.app.orchestration.OrchestrationRoute
import org.mobileagent.v2.app.orchestration.SemanticRouteContext
import org.mobileagent.v2.app.orchestration.SemanticRouteResponse
import org.mobileagent.v2.app.orchestration.SemanticRouteResult
import org.mobileagent.v2.app.orchestration.SemanticRoutingOutcome
import org.mobileagent.v2.app.orchestration.TextConversationIntent
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEvent
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceKind
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceStatus
import org.mobileagent.v2.app.ui.timeline.TraceLabel
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class WorkstationModesAndSubagentsTest {

    private fun fakeLlm(
        block: (taskId: String, messages: List<WorkstationLlmMessage>) -> WorkstationLlmReply,
    ): WorkstationLlmClient = object : WorkstationLlmClient {
        override fun complete(
            taskId: String,
            messages: List<WorkstationLlmMessage>,
            deadlineNanos: Long,
            cancelHandle: AtomicReference<(() -> Unit)?>,
        ): WorkstationLlmReply = block(taskId, messages)
    }

    @Test
    fun `extracts valid action JSON even when prose contains malformed braces before it`() {
        val rawAssistantContent = """
            我先查看一下三星 DeX 适配模块，比如 {status: pending, note: 'checking'} 这些配置项。
            接下来输出计划 JSON：
            {"type":"plan","title":"检查 DeX 适配","projectDir":"projects/dex-check","summary":"检查工作站与窗口适配","plannedFiles":["projects/dex-check/report.md"],"todos":[{"id":"1","title":"检查 DeX 布局"},{"id":"2","title":"输出报告"}]}
        """.trimIndent()
        val completionJson = """
            {
              "usage": {"prompt_tokens": 120, "completion_tokens": 80, "total_tokens": 200},
              "choices": [{
                "finish_reason": "stop",
                "message": {"role": "assistant", "content": ${CloudWorkstationLlmClient.quoteJson(rawAssistantContent)}}
              }]
            }
        """.trimIndent()

        val reply = CloudWorkstationLlmClient.parseCompletionResponseJson(completionJson)
        val plan = (reply.action as WorkstationLlmAction.PlanProposal).plan
        assertEquals("检查 DeX 适配", plan.title)
        assertEquals("projects/dex-check", plan.projectDir)
        assertEquals(2, plan.todos.size)
    }

    @Test
    fun `recoverable format error guard catches WorkstationJsonParser expected quote errors`() {
        assertTrue(WorkstationAgentOrchestrator.isRecoverableJsonOrSchemaError(IllegalStateException("IO_FAILED: expected '\"'")))
        assertTrue(WorkstationAgentOrchestrator.isRecoverableJsonOrSchemaError(IllegalArgumentException("unexpected end of JSON")))
        assertTrue(WorkstationAgentOrchestrator.isRecoverableJsonOrSchemaError(IllegalArgumentException("unterminated string")))
        assertTrue(WorkstationAgentOrchestrator.isRecoverableJsonOrSchemaError(IllegalArgumentException("trailing JSON characters")))
        assertFalse(WorkstationAgentOrchestrator.isRecoverableJsonOrSchemaError(IOException("network down")))
    }

    @Test
    fun `semantic router retries once on transient IOException and reports audit on hard error`() {
        val fakeClock = object : Clock {
            override fun monotonicNanos(): Long = System.nanoTime()
        }
        val settings = EncryptedConfigStore.CloudSettings(
            baseUrl = "https://example.invalid/v1/chat/completions",
            model = "gpt-test",
            cascadeModel = "gpt-test",
            apiKey = "sk-test-key",
        )
        val attempts = AtomicInteger(0)
        val routerRecover = CloudSemanticIntentRouter(
            taskId = "route-recover",
            clock = fakeClock,
            settingsProvider = { settings },
            contextProvider = { SemanticRouteContext() },
            transientRetryDelayMs = 1L,
            backendFactory = { _, _, _ ->
                object : SlowBrainBackend {
                    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                        if (attempts.incrementAndGet() == 1) {
                            throw IOException("Connection reset by peer")
                        }
                        return SemanticRouteResponse.encode(
                            SemanticRouteResult(OrchestrationRoute.CHAT, "网络已自动恢复", usage = TokenUsage(10, 5)),
                            surface,
                            deadlineNanos,
                        )
                    }
                }
            },
        )
        val recovered = routerRecover.route("你好", { true })
        assertTrue(recovered is SemanticRoutingOutcome.Routed)
        assertEquals(2, attempts.get())

        val audited = AtomicReference<Pair<String, String>?>(null)
        val routerFail = CloudSemanticIntentRouter(
            taskId = "route-fail",
            clock = fakeClock,
            settingsProvider = { settings },
            contextProvider = { SemanticRouteContext() },
            transientRetryDelayMs = 1L,
            onRouterError = { code, detail -> audited.set(code to detail) },
            backendFactory = { _, _, _ ->
                object : SlowBrainBackend {
                    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                        throw IOException("Proxy unreachable")
                    }
                }
            },
        )
        val refused = routerFail.route("你好", { true })
        assertTrue(refused is SemanticRoutingOutcome.Refused)
        assertEquals("SEMANTIC_ROUTER_UNAVAILABLE", audited.get()?.first)
        assertTrue(audited.get()?.second.orEmpty().contains("Proxy unreachable"))
    }

    @Test
    fun `slash commands extract fast and deep mode goals cleanly`() {
        assertEquals("写个脚本", TextConversationIntent.extractExplicitFastGoal("/fast 写个脚本"))
        assertEquals("做一个完整安卓APK", TextConversationIntent.extractExplicitDeepGoal("/deep 做一个完整安卓APK"))
        assertFalse(TextConversationIntent.matches("/fast 写个脚本"))
        assertFalse(TextConversationIntent.matches("/deep 做一个完整安卓APK"))
    }

    @Test
    fun `policy gate classifies spawn_subagent roles and enforces worker scope`() {
        val root = Files.createTempDirectory("mars-sub-gate").toFile()
        try {
            val gate = WorkstationPolicyGate(root)
            val research = gate.evaluate(
                WorkstationToolCall("spawn_subagent", mapOf("role" to "research", "task" to "inspect codebase")),
            )
            assertEquals(WorkstationRiskTier.L0_READ_ONLY, research.tier)

            val verifier = gate.evaluate(
                WorkstationToolCall("spawn_subagent", mapOf("role" to "verifier", "task" to "run tests")),
            )
            assertEquals(WorkstationRiskTier.L1_SANDBOX_AUTO, verifier.tier)

            val workerMissingScope = gate.evaluate(
                WorkstationToolCall("spawn_subagent", mapOf("role" to "worker", "task" to "edit code")),
            )
            assertEquals(WorkstationRiskTier.HARD_DENY, workerMissingScope.tier)
            assertEquals("WORKER_SCOPE_REQUIRED", workerMissingScope.reasonCode)

            val workerScoped = gate.evaluate(
                WorkstationToolCall(
                    "spawn_subagent",
                    mapOf("role" to "worker", "task" to "implement ui", "scope" to "projects/demo/ui"),
                ),
            )
            assertEquals(WorkstationRiskTier.L1_SANDBOX_AUTO, workerScoped.tier)

            val badRole = gate.evaluate(
                WorkstationToolCall("spawn_subagent", mapOf("role" to "admin", "task" to "anything")),
            )
            assertEquals(WorkstationRiskTier.HARD_DENY, badRole.tier)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `orchestrator autonomously spawns parallel research subagents and merges findings`() {
        val root = Files.createTempDirectory("mars-sub-parallel").toFile()
        File(root, "docs").mkdirs()
        File(root, "docs/a.txt").writeText("ALPHA_FACT_42")
        File(root, "docs/b.txt").writeText("BETA_FACT_99")

        val executors = TaskRuntimeExecutors()
        val bus = EmergencyStopBus()
        val doneLatch = CountDownLatch(1)
        val finalState = AtomicReference<AgentRunState>()
        val parentCallCount = AtomicInteger(0)
        val subCalls = AtomicInteger(0)
        val trace = CopyOnWriteArrayList<Pair<String?, ExecutionTraceEvent>>()

        val llm = fakeLlm { taskId, messages ->
            if (taskId.contains("-sub_")) {
                val n = subCalls.incrementAndGet()
                val userMsg = messages.firstOrNull { it.role == "user" }?.content.orEmpty()
                val hasToolResult = messages.any { it.role == "user" && (it.content.contains("ALPHA_FACT_42") || it.content.contains("BETA_FACT_99")) }
                if (!hasToolResult) {
                    val target = if (userMsg.contains("a.txt")) "docs/a.txt" else "docs/b.txt"
                    WorkstationLlmReply(
                        action = WorkstationLlmAction.ToolInvocation(
                            WorkstationToolCall("read_file", mapOf("path" to target)),
                            thought = "读取目标文件",
                        ),
                        usage = TokenUsage(20, 10),
                    )
                } else {
                    val fact = if (messages.any { it.content.contains("ALPHA_FACT_42") }) "Found ALPHA_FACT_42" else "Found BETA_FACT_99"
                    WorkstationLlmReply(
                        action = WorkstationLlmAction.FinalAnswer(summary = "$fact (step=$n)"),
                        usage = TokenUsage(30, 15),
                    )
                }
            } else {
                when (parentCallCount.incrementAndGet()) {
                    1 -> WorkstationLlmReply(
                        action = WorkstationLlmAction.ToolBatchInvocation(
                            calls = listOf(
                                WorkstationToolCall(
                                    "spawn_subagent",
                                    mapOf("role" to "research", "name" to "scout-a", "task" to "read docs/a.txt"),
                                ),
                                WorkstationToolCall(
                                    "spawn_subagent",
                                    mapOf("role" to "research", "name" to "scout-b", "task" to "read docs/b.txt"),
                                ),
                                WorkstationToolCall(
                                    "spawn_subagent",
                                    mapOf("role" to "research", "name" to "scout-c", "task" to "read docs/a.txt"),
                                ),
                                WorkstationToolCall("read_file", mapOf("path" to "docs/b.txt")),
                            ),
                            thought = "并行派发两个调研子代理",
                        ),
                        usage = TokenUsage(40, 20),
                    )
                    else -> {
                        val merged = messages.last().content
                        assertTrue(merged.contains("ALPHA_FACT_42"), "Expected scout-a finding in parent prompt")
                        assertTrue(merged.contains("BETA_FACT_99"), "Expected scout-b finding in parent prompt")
                        assertTrue(merged.contains("[3:read_file]"))
                        WorkstationLlmReply(
                            action = WorkstationLlmAction.FinalAnswer(summary = "已汇总两路调研结果：ALPHA_FACT_42 + BETA_FACT_99"),
                            usage = TokenUsage(50, 20),
                        )
                    }
                }
            }
        }

        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = root,
            policyGate = WorkstationPolicyGate(root),
            snapshotManager = WorkstationSnapshotManager(File(root, ".snapshots")),
            llmClientProvider = { llm },
            gatewayProvider = { error("no PTY needed") },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = executors.workstationAgentExecutor,
            batchExecutor = executors.workstationBatchExecutor,
            subagentExecutor = executors.workstationSubagentExecutor,
            emergencyStopBus = bus,
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onExecutionTrace(chatSessionId: String?, event: ExecutionTraceEvent) {
                    trace += chatSessionId to event
                }

                override fun onStateChanged(state: AgentRunState, chatItems: List<WorkstationChatItem>) {
                    if (state is AgentRunState.Completed || state is AgentRunState.Failed) {
                        finalState.set(state)
                        doneLatch.countDown()
                    }
                }
            },
        )

        try {
            assertTrue(
                orchestrator.startProjectTask(
                    userPrompt = "调研 docs 下两份文档",
                    requirePlanApproval = false,
                    executionMode = WorkstationExecutionMode.DEEP,
                    chatSessionId = "chat-subagents",
                ),
            )
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
            val completed = finalState.get() as? AgentRunState.Completed
            assertNotNull(completed, "Expected Completed state, got ${finalState.get()}")
            assertTrue(completed!!.summary.contains("ALPHA_FACT_42"))
            assertTrue(completed.totalTokensUsed >= 280L, "Subagent tokens should be accumulated into parent run")
            val childRows = trace.filter { it.second.kind == ExecutionTraceKind.SUBAGENT }
            assertTrue(childRows.all { (session, row) -> session == "chat-subagents" && row.runId == completed.runId })
            val byChild = childRows.map { it.second }.groupBy { requireNotNull(it.subagentId) }
            assertEquals(3, byChild.size)
            for (rows in byChild.values) {
                assertEquals(TraceLabel.SUB_START.title, rows.first().title)
                val thinkers = rows.filter { it.title == TraceLabel.SUB_THINK.title }
                assertEquals(listOf("第 1/", "第 2/"), thinkers.map { it.detail.orEmpty().substringAfter(" · ").take(4) })
                val tool = rows.single { it.title == TraceLabel.SUB_TOOL.title }
                assertTrue(tool.detail.orEmpty().endsWith("read_file"))
                assertTrue(rows.filter { it.title == TraceLabel.SUB_ROUND.title }.all { it.elapsedMs != null })
                assertEquals(2, rows.count { it.title == TraceLabel.SUB_ROUND.title })
                assertEquals(TraceLabel.SUB_DONE.title, rows.last().title)
                assertEquals(ExecutionTraceStatus.OK, rows.last().status)
                assertTrue(rows.last().detail.orEmpty().endsWith("75 tokens"))
                assertNotNull(rows.last().elapsedMs)
            }
            assertTrue(trace.any { it.second.title == TraceLabel.BATCH_DONE.title && it.second.elapsedMs != null })
            assertFalse(trace.any { "FACT" in it.second.detail.orEmpty() || "docs/" in it.second.detail.orEmpty() })
        } finally {
            executors.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun timedOutBatchRemovesQueuedWorkBeforeWorkersBecomeAvailable(@TempDir dir: Path) {
        TaskRuntimeExecutors().use { executors ->
            val workersBusy = CountDownLatch(executors.workstationBatchExecutor.maximumPoolSize)
            val release = CountDownLatch(1)
            repeat(executors.workstationBatchExecutor.maximumPoolSize) {
                executors.workstationBatchExecutor.submit {
                    workersBusy.countDown()
                    release.await()
                }
            }
            try {
                assertTrue(workersBusy.await(2, TimeUnit.SECONDS))
                val calls = AtomicInteger()
                val llm = fakeLlm { _, messages ->
                    val action = if (calls.incrementAndGet() == 1) {
                        WorkstationLlmAction.ToolBatchInvocation(listOf(WorkstationToolCall("list_tree", emptyMap())))
                    } else {
                        assertEquals("BATCH_ITEM_TIMEOUT", messages.last().content)
                        WorkstationLlmAction.FinalAnswer("done")
                    }
                    WorkstationLlmReply(action, TokenUsage(10, 5))
                }
                val root = dir.toFile()
                val orchestrator = WorkstationAgentOrchestrator(
                    workspaceRoot = root,
                    policyGate = WorkstationPolicyGate(root),
                    snapshotManager = WorkstationSnapshotManager(root),
                    llmClientProvider = { llm },
                    gatewayProvider = { error("no PTY needed") },
                    shellEnvProvider = { "/bin/sh" to emptyMap() },
                    ioExecutor = executors.workstationAgentExecutor,
                    batchExecutor = executors.workstationBatchExecutor,
                    subagentExecutor = executors.workstationSubagentExecutor,
                    emergencyStopBus = EmergencyStopBus(),
                    commandTimeoutMillis = 100,
                )
                orchestrator.startTask("inspect")
                executors.workstationAgentExecutor.submit {}.get(2, TimeUnit.SECONDS)
                assertTrue(orchestrator.state() is AgentRunState.Completed)
                assertTrue(executors.workstationBatchExecutor.queue.isEmpty())
                assertFalse(orchestrator.chatItems().any { it is WorkstationChatItem.ReadOnlyGroupCard })
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun productionSingleSubagentReturnsOrCancelsItsWorkerWithinTheParentRun(@TempDir dir: Path) {
        for (scenario in listOf("complete", "timeout", "estop", "batch estop")) {
            TaskRuntimeExecutors().use { executors ->
                val bus = EmergencyStopBus()
                val childEntered = CountDownLatch(1)
                val childInterrupted = CountDownLatch(1)
                val socketCancelled = CountDownLatch(1)
                val release = CountDownLatch(1)
                val parentCalls = AtomicInteger()
                val spawn = WorkstationToolCall("spawn_subagent", mapOf("role" to "research", "task" to "inspect"))
                val llm = object : WorkstationLlmClient {
                    override fun complete(
                        taskId: String,
                        messages: List<WorkstationLlmMessage>,
                        deadlineNanos: Long,
                        cancelHandle: AtomicReference<(() -> Unit)?>,
                    ): WorkstationLlmReply {
                        if (taskId.contains("-sub_")) {
                            assertTrue(Thread.currentThread().isDaemon)
                            assertTrue(Thread.currentThread().name.startsWith("v2-workstation-subagent-"))
                            cancelHandle.set { socketCancelled.countDown() }
                            childEntered.countDown()
                            if (scenario != "complete") {
                                try {
                                    release.await()
                                } catch (e: InterruptedException) {
                                    childInterrupted.countDown()
                                    throw e
                                }
                            }
                            return WorkstationLlmReply(WorkstationLlmAction.FinalAnswer("child finished"), TokenUsage(10, 5))
                        }
                        assertEquals("v2-workstation-agent", Thread.currentThread().name)
                        val action = if (parentCalls.incrementAndGet() == 1) {
                            if (scenario == "batch estop") WorkstationLlmAction.ToolBatchInvocation(listOf(spawn))
                            else WorkstationLlmAction.ToolInvocation(spawn)
                        } else {
                            val feedback = messages.last().content
                            if (scenario == "complete") assertTrue("child finished" in feedback)
                            else assertTrue("state=CANCELLED" in feedback && "总超时" in feedback)
                            WorkstationLlmAction.FinalAnswer("parent finished")
                        }
                        return WorkstationLlmReply(action, TokenUsage(10, 5))
                    }
                }
                val root = dir.toFile()
                val orchestrator = WorkstationAgentOrchestrator(
                    workspaceRoot = root,
                    policyGate = WorkstationPolicyGate(root),
                    snapshotManager = WorkstationSnapshotManager(root),
                    llmClientProvider = { llm },
                    gatewayProvider = { error("no PTY needed") },
                    shellEnvProvider = { "/bin/sh" to emptyMap() },
                    ioExecutor = executors.workstationAgentExecutor,
                    batchExecutor = executors.workstationBatchExecutor,
                    subagentExecutor = executors.workstationSubagentExecutor,
                    emergencyStopBus = bus,
                    subagentTimeoutMillis = if (scenario == "timeout") 500 else 10_000,
                )
                try {
                    orchestrator.startTask("inspect")
                    assertTrue(childEntered.await(2, TimeUnit.SECONDS), scenario)
                    val stopped = scenario.endsWith("estop")
                    if (stopped) bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
                    executors.workstationAgentExecutor.submit {}.get(2, TimeUnit.SECONDS)
                    if (scenario != "complete") {
                        assertTrue(childInterrupted.await(2, TimeUnit.SECONDS), scenario)
                        assertTrue(socketCancelled.await(2, TimeUnit.SECONDS), scenario)
                    }
                    assertEquals(if (stopped) 1 else 2, parentCalls.get(), scenario)
                    assertTrue(
                        if (stopped) orchestrator.state() is AgentRunState.HaltedByEmergencyStop
                        else orchestrator.state() is AgentRunState.Completed,
                        scenario,
                    )
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun `worker subagent writes inside scope and is blocked outside scope or nested spawn`() {
        val root = Files.createTempDirectory("mars-sub-worker").toFile()
        val executor = Executors.newFixedThreadPool(2)
        val bus = EmergencyStopBus()
        val doneLatch = CountDownLatch(1)
        val finalState = AtomicReference<AgentRunState>()
        val parentTurn = AtomicInteger(0)
        val subTurn = AtomicInteger(0)

        val llm = fakeLlm { taskId, messages ->
            if (taskId.contains("-sub_")) {
                when (subTurn.incrementAndGet()) {
                    1 -> WorkstationLlmReply(
                        action = WorkstationLlmAction.ToolInvocation(
                            WorkstationToolCall("spawn_subagent", mapOf("role" to "research", "task" to "nested")),
                        ),
                        usage = TokenUsage(10, 5),
                    )
                    2 -> {
                        assertTrue(messages.last().content.contains("SUBAGENT_DENIED"))
                        WorkstationLlmReply(
                            action = WorkstationLlmAction.ToolInvocation(
                                WorkstationToolCall(
                                    "apply_patch",
                                    mapOf("path" to "projects/demo/core/escape.py", "full_content" to "bad"),
                                ),
                            ),
                            usage = TokenUsage(10, 5),
                        )
                    }
                    3 -> {
                        assertTrue(messages.last().content.contains("SUBAGENT_SCOPE_DENIED"))
                        WorkstationLlmReply(
                            action = WorkstationLlmAction.ToolInvocation(
                                WorkstationToolCall(
                                    "apply_patch",
                                    mapOf("path" to "projects/demo/ui/view.py", "full_content" to "print('ok')\n"),
                                ),
                            ),
                            usage = TokenUsage(10, 5),
                        )
                    }
                    else -> WorkstationLlmReply(
                        action = WorkstationLlmAction.FinalAnswer(summary = "已创建 projects/demo/ui/view.py"),
                        usage = TokenUsage(10, 5),
                    )
                }
            } else {
                when (parentTurn.incrementAndGet()) {
                    1 -> WorkstationLlmReply(
                        action = WorkstationLlmAction.ToolInvocation(
                            WorkstationToolCall(
                                "spawn_subagent",
                                mapOf(
                                    "role" to "worker",
                                    "name" to "ui-coder",
                                    "scope" to "projects/demo/ui",
                                    "task" to "创建 view.py",
                                ),
                            ),
                        ),
                        usage = TokenUsage(20, 10),
                    )
                    else -> WorkstationLlmReply(
                        action = WorkstationLlmAction.FinalAnswer(summary = "UI 模块已由子代理交付"),
                        usage = TokenUsage(20, 10),
                    )
                }
            }
        }

        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = root,
            policyGate = WorkstationPolicyGate(root),
            snapshotManager = WorkstationSnapshotManager(File(root, ".snapshots")),
            llmClientProvider = { llm },
            gatewayProvider = { error("no PTY") },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = executor,
            emergencyStopBus = bus,
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onStateChanged(state: AgentRunState, chatItems: List<WorkstationChatItem>) {
                    if (state is AgentRunState.PendingFinalReview || state is AgentRunState.Completed || state is AgentRunState.Failed) {
                        finalState.set(state)
                        doneLatch.countDown()
                    }
                }
            },
        )

        try {
            assertTrue(
                orchestrator.startProjectTask(
                    userPrompt = "实现 UI 模块",
                    requirePlanApproval = false,
                    executionMode = WorkstationExecutionMode.STANDARD,
                ),
            )
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
            assertTrue(finalState.get() is AgentRunState.PendingFinalReview)
            assertTrue(File(root, "projects/demo/ui/view.py").isFile)
            assertFalse(File(root, "projects/demo/core/escape.py").exists())
        } finally {
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test
    fun `oscillation stall breaker halts alternating A-B-A-B-A-B error loops`() {
        val root = Files.createTempDirectory("mars-osc-stall").toFile()
        val executor = Executors.newSingleThreadExecutor()
        val bus = EmergencyStopBus()
        val doneLatch = CountDownLatch(1)
        val finalState = AtomicReference<AgentRunState>()
        val step = AtomicInteger(0)

        val llm = fakeLlm { _, _ ->
            val n = step.incrementAndGet()
            val path = if (n % 2 == 1) "missing_a.txt" else "missing_b.txt"
            WorkstationLlmReply(
                action = WorkstationLlmAction.ToolInvocation(
                    WorkstationToolCall("read_file", mapOf("path" to path)),
                ),
                usage = TokenUsage(10, 5),
            )
        }

        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = root,
            policyGate = WorkstationPolicyGate(root),
            snapshotManager = WorkstationSnapshotManager(File(root, ".snapshots")),
            llmClientProvider = { llm },
            gatewayProvider = { error("no PTY") },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = executor,
            emergencyStopBus = bus,
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onStateChanged(state: AgentRunState, chatItems: List<WorkstationChatItem>) {
                    if (state is AgentRunState.Failed) {
                        finalState.set(state)
                        doneLatch.countDown()
                    }
                }
            },
        )

        try {
            assertTrue(
                orchestrator.startProjectTask(
                    userPrompt = "测试交替报错熔断",
                    requirePlanApproval = false,
                    executionMode = WorkstationExecutionMode.DEEP,
                ),
            )
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
            val failed = finalState.get() as? AgentRunState.Failed
            assertNotNull(failed)
            assertTrue(failed!!.reason.contains("STALL_CIRCUIT_BREAKER"), "Expected oscillation stall breaker, got ${failed.reason}")
            assertEquals(6, step.get())
        } finally {
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test
    fun `fast mode disables subagents and soft checkpoint asks user and wraps up on stop`() {
        val root = Files.createTempDirectory("mars-fast-checkpoint").toFile()
        File(root, "note.txt").writeText("hello")
        val executor = Executors.newSingleThreadExecutor()
        val bus = EmergencyStopBus()
        val doneLatch = CountDownLatch(1)
        val finalState = AtomicReference<AgentRunState>()
        val checkpointAsked = AtomicInteger(0)
        val turn = AtomicInteger(0)

        val llm = fakeLlm { _, messages ->
            val n = turn.incrementAndGet()
            if (messages.last().content.contains("USER_CHECKPOINT_STOP")) {
                WorkstationLlmReply(
                    action = WorkstationLlmAction.FinalAnswer(summary = "检查点已按要求收尾"),
                    usage = TokenUsage(10, 5),
                )
            } else if (n == 1) {
                WorkstationLlmReply(
                    action = WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("spawn_subagent", mapOf("role" to "research", "task" to "try")),
                    ),
                    usage = TokenUsage(10, 5),
                )
            } else {
                if (n == 2) {
                    assertTrue(messages.last().content.contains("SUBAGENT_DISABLED"))
                }
                WorkstationLlmReply(
                    action = WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("read_file", mapOf("path" to "note.txt")),
                    ),
                    usage = TokenUsage(10, 5),
                )
            }
        }

        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = root,
            policyGate = WorkstationPolicyGate(root),
            snapshotManager = WorkstationSnapshotManager(File(root, ".snapshots")),
            llmClientProvider = { llm },
            gatewayProvider = { error("no PTY") },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = executor,
            emergencyStopBus = bus,
            askUserHandler = { question, _ ->
                if (question.contains("已完成 20 轮")) {
                    checkpointAsked.incrementAndGet()
                    "总结并结束"
                } else {
                    "继续执行"
                }
            },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onStateChanged(state: AgentRunState, chatItems: List<WorkstationChatItem>) {
                    if (state is AgentRunState.Completed || state is AgentRunState.Failed) {
                        finalState.set(state)
                        doneLatch.countDown()
                    }
                }
            },
        )

        try {
            assertTrue(
                orchestrator.startProjectTask(
                    userPrompt = "测试轻量模式与20轮软检查点",
                    requirePlanApproval = false,
                    executionMode = WorkstationExecutionMode.FAST,
                ),
            )
            assertTrue(doneLatch.await(15, TimeUnit.SECONDS))
            assertEquals(1, checkpointAsked.get())
            val completed = finalState.get() as? AgentRunState.Completed
            assertNotNull(completed, "Expected Completed after checkpoint wrap-up, got ${finalState.get()}")
            assertEquals("检查点已按要求收尾", completed!!.summary)
        } finally {
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test
    fun `meituan store menu pruner retains mid-screen 选规格 and + buttons even past maxNodes`() {
        val fillerChildren = (1..130).map { i ->
            AccessibilityTreePruner.Node(
                text = "菜品说明条目 $i",
                bounds = AccessibilityTreePruner.RawBounds(240, 300 + (i % 10) * 80, 760, 360 + (i % 10) * 80),
            )
        }
        val specBtn = AccessibilityTreePruner.Node(
            text = "选规格",
            clickable = true,
            bounds = AccessibilityTreePruner.RawBounds(840, 1020, 1020, 1100),
        )
        val plusBtn = AccessibilityTreePruner.Node(
            contentDescription = "+",
            clickable = true,
            bounds = AccessibilityTreePruner.RawBounds(920, 1260, 1020, 1340),
        )
        val root = AccessibilityTreePruner.Node(
            bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340),
            children = fillerChildren + listOf(specBtn, plusBtn),
        )
        val pruner = AccessibilityTreePruner(maxNodes = 128)
        val result = pruner.prune(
            root = root,
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            packageName = "com.sankuai.meituan",
            shoppingHomepageAdStrip = true,
        )
        assertTrue(result.nodes.any { it.text == "选规格" }, "选规格 button must be whitelisted past maxNodes")
        assertTrue(result.nodes.any { it.contentDescription == "+" }, "+ button must be whitelisted past maxNodes")
    }

    @Test
    fun `semantic router retries once on transient INVALID_JSON and succeeds`() {
        val fakeClock = object : Clock {
            override fun monotonicNanos(): Long = System.nanoTime()
        }
        val settings = EncryptedConfigStore.CloudSettings(
            baseUrl = "https://example.invalid/v1/chat/completions",
            model = "gpt-test",
            cascadeModel = "gpt-test",
            apiKey = "sk-test-key",
        )
        val calls = AtomicInteger(0)
        val router = CloudSemanticIntentRouter(
            taskId = "route-json-retry",
            clock = fakeClock,
            settingsProvider = { settings },
            contextProvider = { SemanticRouteContext() },
            transientRetryDelayMs = 1L,
            backendFactory = { _, _, _ ->
                object : SlowBrainBackend {
                    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                        if (calls.incrementAndGet() == 1) {
                            throw RefusedResponseWithUsageException(
                                TokenUsage(100, 20),
                                "PROTOCOL_ERROR: INVALID_JSON (finish_reason=stop)",
                            )
                        }
                        return SemanticRouteResponse.encode(
                            SemanticRouteResult(OrchestrationRoute.CHAT, "已自动重试并总结完成", usage = TokenUsage(80, 25)),
                            surface,
                            deadlineNanos,
                        )
                    }
                }
            },
        )
        val outcome = router.route("总结一下", { true })
        assertTrue(outcome is SemanticRoutingOutcome.Routed)
        assertEquals(2, calls.get())
    }

    @Test
    fun `semantic router retries raw INVALID_JSON once and returns friendly copy on repeated failure`() {
        val fakeClock = object : Clock {
            override fun monotonicNanos(): Long = System.nanoTime()
        }
        val settings = EncryptedConfigStore.CloudSettings(
            baseUrl = "https://example.invalid/v1/chat/completions",
            model = "gpt-test",
            cascadeModel = "gpt-test",
            apiKey = "sk-test-key",
        )
        val calls = AtomicInteger(0)
        val router = CloudSemanticIntentRouter(
            taskId = "route-json-retry-fails",
            clock = fakeClock,
            settingsProvider = { settings },
            contextProvider = { SemanticRouteContext() },
            transientRetryDelayMs = 1L,
            backendFactory = { _, _, _ ->
                object : SlowBrainBackend {
                    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                        calls.incrementAndGet()
                        throw RefusedResponseWithUsageException(
                            TokenUsage(100, 20),
                            "PROTOCOL_ERROR: INVALID_JSON",
                        )
                    }
                }
            },
        )
        val outcome = router.route("帮我把刚才的内容整理一下", { true })
        assertEquals(2, calls.get())
        assertTrue(outcome is SemanticRoutingOutcome.Refused)
        outcome as SemanticRoutingOutcome.Refused
        assertEquals("SEMANTIC_RESPONSE_INVALID", outcome.reasonCode)
        assertEquals("刚刚理解指令时出了点小状况，请重试或换种说法。", outcome.message)
    }

    @Test
    fun `rg_search skips usr directory and binary files cleanly`() {
        val root = Files.createTempDirectory("mars-rg-skip").toFile()
        File(root, "usr/lib").mkdirs()
        File(root, "usr/lib/needle.txt").writeText("NEEDLE_IN_USR")
        File(root, "projects/app").mkdirs()
        File(root, "projects/app/libfake.so").writeText("NEEDLE_IN_BINARY")
        File(root, "projects/app/main.py").writeText("print('NEEDLE_IN_SOURCE')\n")

        val executor = Executors.newSingleThreadExecutor()
        val bus = EmergencyStopBus()
        val doneLatch = CountDownLatch(1)
        val finalState = AtomicReference<AgentRunState>()
        val turn = AtomicInteger(0)

        val llm = fakeLlm { _, messages ->
            when (turn.incrementAndGet()) {
                1 -> WorkstationLlmReply(
                    action = WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("rg_search", mapOf("query" to "NEEDLE_IN_", "path" to ".")),
                    ),
                    usage = TokenUsage(20, 10),
                )
                else -> {
                    val output = messages.last().content
                    assertTrue(output.contains("NEEDLE_IN_SOURCE"))
                    assertFalse(output.contains("NEEDLE_IN_USR"), "usr/ must be skipped")
                    assertFalse(output.contains("NEEDLE_IN_BINARY"), ".so binary must be skipped")
                    WorkstationLlmReply(
                        action = WorkstationLlmAction.FinalAnswer(summary = "rg_search 过滤正常"),
                        usage = TokenUsage(20, 10),
                    )
                }
            }
        }

        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = root,
            policyGate = WorkstationPolicyGate(root),
            snapshotManager = WorkstationSnapshotManager(File(root, ".snapshots")),
            llmClientProvider = { llm },
            gatewayProvider = { error("no PTY") },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = executor,
            emergencyStopBus = bus,
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onStateChanged(state: AgentRunState, chatItems: List<WorkstationChatItem>) {
                    if (state is AgentRunState.Completed || state is AgentRunState.Failed) {
                        finalState.set(state)
                        doneLatch.countDown()
                    }
                }
            },
        )

        try {
            assertTrue(
                orchestrator.startProjectTask(
                    userPrompt = "搜索源码关键字",
                    requirePlanApproval = false,
                    executionMode = WorkstationExecutionMode.FAST,
                ),
            )
            assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
            assertTrue(finalState.get() is AgentRunState.Completed)
        } finally {
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }
}
