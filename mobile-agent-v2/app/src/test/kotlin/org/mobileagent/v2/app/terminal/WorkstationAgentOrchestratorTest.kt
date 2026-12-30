package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.BackgroundReasoningMode
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.TaskRuntimeExecutors
import org.mobileagent.v2.spi.TokenUsage
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class WorkstationAgentOrchestratorTest {

    private val inlineExecutor = Executor { runnable -> runnable.run() }

    @Test
    fun streamingCallbacksSurfaceReasoningAndEffectiveEffortWithoutLeakingActionJson(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("stream-ws").toFile().apply { mkdirs() }
        val snapshots = mutableListOf<Triple<ReasoningEffort, String, String>>()
        val client = object : WorkstationLlmClient {
            override fun complete(
                taskId: String,
                messages: List<WorkstationLlmMessage>,
                deadlineNanos: Long,
                cancelHandle: AtomicReference<(() -> Unit)?>,
            ): WorkstationLlmReply = finalReply("流式完成")

            override fun completeAttemptStreaming(
                taskId: String,
                messages: List<WorkstationLlmMessage>,
                deadlineNanos: Long,
                cancelHandle: AtomicReference<(() -> Unit)?>,
                attempt: Int,
                reasoningMode: BackgroundReasoningMode,
                onEffortResolved: (ReasoningEffort) -> Unit,
                onReasoningDelta: (String) -> Unit,
                onTextDelta: (String) -> Unit,
                isCancelled: () -> Boolean,
            ): WorkstationLlmReply {
                assertEquals(BackgroundReasoningMode.STANDARD, reasoningMode)
                onEffortResolved(ReasoningEffort.HIGH)
                onReasoningDelta("先检查工作区，再给出结论。")
                onTextDelta("{\"type\":\"final\",\"summary\":\"不应裸显\"}")
                return finalReply("流式完成")
            }
        }
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(tempDir.resolve("stream-files").toFile()),
            llmClientProvider = { client },
            gatewayProvider = { error("Unexpected tool dispatch") },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus(),
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onStreamingProgress(
                    runId: String,
                    chatSessionId: String?,
                    effectiveEffort: ReasoningEffort,
                    reasoningSnapshot: String,
                    textSnapshot: String,
                ) {
                    snapshots += Triple(effectiveEffort, reasoningSnapshot, textSnapshot)
                }
            },
        )

        orchestrator.startTask("输出流式总结", chatSessionId = "chat-stream")

        assertTrue(snapshots.isNotEmpty())
        assertTrue(snapshots.any { it.first == ReasoningEffort.HIGH && it.second.contains("先检查工作区") && it.third.isEmpty() })
        assertTrue(snapshots.none { it.third.contains("type") || it.third.contains("summary") })
    }

    @Test
    fun closedLoopL0AndL1ReachesPendingFinalReviewNotifiesAndFoldsReadOnlyCards(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)

        val llm = ScriptedLlmClient(
            listOf(
                toolReply("list_tree", mapOf("path" to "."), "查看目录"),
                toolReply("read_file", mapOf("path" to "app.py", "start_line" to "1", "end_line" to "50"), "读取源码"),
                toolReply("apply_patch", mapOf("path" to "app.py", "old_text" to "return 1", "new_text" to "return 2"), "修复返回值"),
                toolReply("run_command", mapOf("command" to "python3 -m py_compile app.py"), "运行语法检查"),
                finalReply("已将 val() 修复为返回 2", "py_compile PASS"),
            ),
        )
        val gateway = ScriptedTerminalGateway(exitCode = 0, outputText = "ok")
        val reviewNotified = AtomicInteger(0)
        val wakeLockLeaves = AtomicInteger(0)
        val bus = EmergencyStopBus { 100L }

        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { gateway },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = bus,
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onLeavingRunningState(reason: String) {
                    wakeLockLeaves.incrementAndGet()
                }

                override fun onFinalReviewReady(
                    runId: String,
                    summary: String,
                    fileCount: Int,
                    elapsedMs: Long,
                    isFailure: Boolean,
                ) {
                    assertEquals(1, fileCount)
                    assertFalse(isFailure)
                    reviewNotified.incrementAndGet()
                }
            },
        )

        orchestrator.startTask("把 app.py 的返回值改成 2")

        val finalState = orchestrator.state() as AgentRunState.PendingFinalReview
        assertEquals(1, finalState.diffs.size)
        assertEquals("app.py", finalState.diffs[0].relativePath)
        assertEquals(1, reviewNotified.get())
        assertTrue(wakeLockLeaves.get() >= 1)
        assertTrue(File(workspace, "app.py").readText().contains("return 2"))

        // Consecutive L0 read-only tools (list_tree + read_file) must be merged into a single group card.
        val readOnlyCards = orchestrator.chatItems().filterIsInstance<WorkstationChatItem.ReadOnlyGroupCard>()
        assertEquals(1, readOnlyCards.size)
        assertEquals(2, readOnlyCards[0].entries.size)

        // One-click rollback restores original file
        orchestrator.rollbackFinalReview(finalState.runId)
        assertTrue(orchestrator.state() is AgentRunState.Completed)
        assertTrue(File(workspace, "app.py").readText().contains("return 1"))
    }

    @Test
    fun l2SuspendsNotifiesAndResumesOnApproveOrReplansOnReject(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        val bus = EmergencyStopBus { 200L }

        // 1. Approve flow
        val l2Notified = AtomicReference<PendingL2Request?>()
        val leftRunningOnL2 = AtomicBoolean(false)
        val approveLlm = ScriptedLlmClient(
            listOf(
                toolReply("run_command", mapOf("command" to "rm -rf cache_tmp"), "清理临时目录"),
                finalReply("已按批准完成清理"),
            ),
        )
        val approveGateway = ScriptedTerminalGateway(exitCode = 0, outputText = "cleaned")
        val approveOrch = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { approveLlm },
            gatewayProvider = { approveGateway },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = bus,
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onLeavingRunningState(reason: String) {
                    if (reason == "WAITING_L2_APPROVAL") leftRunningOnL2.set(true)
                }

                override fun onL2ApprovalNeeded(runId: String, pending: PendingL2Request) {
                    l2Notified.set(pending)
                }
            },
        )

        approveOrch.startTask("清理缓存")
        val waiting = approveOrch.state() as AgentRunState.WaitingL2Approval
        assertTrue(leftRunningOnL2.get())
        assertNotNull(l2Notified.get())
        assertEquals(0, approveGateway.spawnCalls)

        approveOrch.approvePendingL2(waiting.pending.ticket.approvalId)
        assertEquals(1, approveGateway.spawnCalls)
        assertTrue(approveOrch.state() is AgentRunState.Completed)

        // 2. Reject flow -> feeds refusal back to LLM to replan without executing rejected command
        val rejectLlm = ScriptedLlmClient(
            listOf(
                toolReply("run_command", mapOf("command" to "git push origin main"), "尝试推送"),
                finalReply("收到拒绝，已保留本地提交未推送"),
            ),
        )
        val rejectGateway = ScriptedTerminalGateway(exitCode = 0, outputText = "")
        val rejectOrch = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { rejectLlm },
            gatewayProvider = { rejectGateway },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = bus,
        )
        rejectOrch.startTask("推送分支")
        val rejectWaiting = rejectOrch.state() as AgentRunState.WaitingL2Approval
        rejectOrch.rejectPendingL2(rejectWaiting.pending.ticket.approvalId, "禁止 push")
        assertEquals(0, rejectGateway.spawnCalls)
        assertTrue(rejectOrch.state() is AgentRunState.Completed)
        assertTrue(rejectLlm.seenUserMessages.any { it.contains("L2_APPROVAL_REJECTED") })
    }

    @Test
    fun l2ExpiryAndEmergencyStopResolveTheOriginalChatCardAndDisableItsTicket(@TempDir dir: Path) {
        for (emergencyStop in listOf(false, true)) {
            TaskRuntimeExecutors().use { executors ->
                val workspace = dir.resolve("workspace-$emergencyStop").toFile().apply { mkdirs() }
                val bus = EmergencyStopBus()
                val waiting = CountDownLatch(1)
                val finished = CountDownLatch(1)
                val pending = AtomicReference<PendingL2Request>()
                val history = java.util.concurrent.CopyOnWriteArrayList<Triple<String?, String, String?>>()
                val gateway = ScriptedTerminalGateway(exitCode = 0, outputText = "ok")
                val llm = ScriptedLlmClient(
                    listOf(toolReply("run_command", mapOf("command" to "rm -rf cache_tmp"), "清理临时目录")),
                )
                val gate = WorkstationPolicyGate(
                    workspace,
                    approvalTtlNanos = TimeUnit.MILLISECONDS.toNanos(if (emergencyStop) 10_000 else 250),
                )
                val orchestrator = WorkstationAgentOrchestrator(
                    workspaceRoot = workspace,
                    policyGate = gate,
                    snapshotManager = WorkstationSnapshotManager(workspace),
                    llmClientProvider = { llm },
                    gatewayProvider = { gateway },
                    shellEnvProvider = { "/bin/sh" to emptyMap() },
                    ioExecutor = executors.workstationAgentExecutor,
                    emergencyStopBus = bus,
                    callbacks = object : WorkstationOrchestratorCallbacks {
                        override fun onChatL2ApprovalChanged(runId: String, chatSessionId: String?, payload: WorkstationChatL2CardPayload) {
                            history.add(Triple(chatSessionId, "ws_l2_${payload.approvalId}", payload.resolution))
                        }

                        override fun onStateChanged(state: AgentRunState, chatItems: List<WorkstationChatItem>) {
                            if (state is AgentRunState.WaitingL2Approval) {
                                pending.set(state.pending)
                                waiting.countDown()
                            }
                            if (state is AgentRunState.Failed || state is AgentRunState.HaltedByEmergencyStop) finished.countDown()
                        }
                    },
                )

                orchestrator.startTask("清理缓存", chatSessionId = "chat-original")
                assertTrue(waiting.await(2, TimeUnit.SECONDS))
                if (emergencyStop) bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
                assertTrue(finished.await(2, TimeUnit.SECONDS))
                val ticket = pending.get()
                val approvalId = ticket.ticket.approvalId
                val resolution = if (emergencyStop) "已取消" else "已过期"
                assertEquals(
                    listOf(Triple("chat-original", "ws_l2_$approvalId", null), Triple("chat-original", "ws_l2_$approvalId", resolution)),
                    history.toList(),
                )
                assertEquals(resolution, orchestrator.chatItems().filterIsInstance<WorkstationChatItem.L2ApprovalCard>().single().resolution)
                assertFalse(gate.consumeL2Ticket(approvalId, ticket.call))
                orchestrator.approvePendingL2(approvalId)
                orchestrator.rejectPendingL2(approvalId)
                executors.workstationAgentExecutor.submit {}.get(2, TimeUnit.SECONDS)
                assertEquals(2, history.size)
                assertEquals(0, gateway.spawnCalls)
            }
        }
    }

    @Test
    fun enforcesStallMaxRoundsBudgetAndEmergencyStopCircuitBreakers(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }

        // 1. Stall breaker: 3 consecutive identical failing tool calls
        val stallLlm = ScriptedLlmClient(
            List(5) { toolReply("run_command", mapOf("command" to "cargo test"), "尝试测试") },
        )
        val failingGateway = ScriptedTerminalGateway(exitCode = 1, outputText = "error[E0425]: missing symbol")
        val stallOrch = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { stallLlm },
            gatewayProvider = { failingGateway },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 1L },
        )
        stallOrch.startTask("修编译错")
        val stallFailed = stallOrch.state() as AgentRunState.Failed
        assertEquals(3, stallFailed.roundsUsed)
        assertTrue(stallFailed.reason.contains("STALL_CIRCUIT_BREAKER"))

        // 2. Max rounds hard cap
        val loopLlm = ScriptedLlmClient(
            (1..50).map { i -> toolReply("list_tree", mapOf("path" to ".", "max_depth" to "${(i % 3) + 1}")) },
        )
        val maxRoundOrch = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { loopLlm },
            gatewayProvider = { ScriptedTerminalGateway() },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 2L },
        )
        maxRoundOrch.startTask("无限探索")
        val capFailed = maxRoundOrch.state() as AgentRunState.Failed
        assertEquals(WorkstationAgentOrchestrator.DEFAULT_MAX_ROUNDS, capFailed.roundsUsed)
        assertTrue(capFailed.reason.contains("${WorkstationAgentOrchestrator.DEFAULT_MAX_ROUNDS}"))

        // 3. Budget exhausted circuit breaker
        val budgetLlm = object : WorkstationLlmClient {
            override fun complete(
                taskId: String,
                messages: List<WorkstationLlmMessage>,
                deadlineNanos: Long,
                cancelHandle: AtomicReference<(() -> Unit)?>,
            ): WorkstationLlmReply {
                throw WorkstationBudgetExhaustedException("daily token budget reached")
            }
        }
        val budgetOrch = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { budgetLlm },
            gatewayProvider = { ScriptedTerminalGateway() },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 3L },
        )
        budgetOrch.startTask("大任务")
        val budgetFailed = budgetOrch.state() as AgentRunState.Failed
        assertTrue(budgetFailed.reason.contains("预算熔断"))

        // 3b. Wall-clock timeout surfaces explicit timeout message distinct from token/step budget exhaustion
        val timeoutLlm = object : WorkstationLlmClient {
            override fun complete(
                taskId: String,
                messages: List<WorkstationLlmMessage>,
                deadlineNanos: Long,
                cancelHandle: AtomicReference<(() -> Unit)?>,
            ): WorkstationLlmReply {
                throw WorkstationTimeoutException(90L, 90L, "请求超时（已等待 90s / 上限 90s）")
            }
        }
        val timeoutOrch = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { timeoutLlm },
            gatewayProvider = { ScriptedTerminalGateway() },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 30L },
        )
        timeoutOrch.startTask("超时任务")
        val timeoutFailed = timeoutOrch.state() as AgentRunState.Failed
        assertTrue(timeoutFailed.reason.contains("请求超时"))
        assertTrue(timeoutFailed.reason.contains("90s"))
        assertFalse(timeoutFailed.reason.contains("预算熔断"))

        // 4. Emergency stop cancels in-flight HTTP request and locks state to HaltedByEmergencyStop
        val estopBus = EmergencyStopBus { 4L }
        val httpCancelled = AtomicBoolean(false)
        val estopLlm = object : WorkstationLlmClient {
            override fun complete(
                taskId: String,
                messages: List<WorkstationLlmMessage>,
                deadlineNanos: Long,
                cancelHandle: AtomicReference<(() -> Unit)?>,
            ): WorkstationLlmReply {
                cancelHandle.set { httpCancelled.set(true) }
                estopBus.triggerKill(EmergencyStopSource.FLOATING_PILL)
                throw IllegalStateException("socket disconnected")
            }
        }
        val estopOrch = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { estopLlm },
            gatewayProvider = { ScriptedTerminalGateway() },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = estopBus,
        )
        estopOrch.startTask("运行中触发急停")
        assertTrue(httpCancelled.get())
        assertTrue(estopOrch.state() is AgentRunState.HaltedByEmergencyStop)
    }

    @Test
    fun outputTruncationKeepsHead2KbAndTail6KbUtf8Safely() {
        val shortText = "short output\nline 2"
        assertEquals(shortText, WorkstationAgentOrchestrator.truncateCommandOutput(shortText))

        val huge = buildString {
            append("HEAD_MARKER_START\n")
            repeat(500) { idx -> append("middle_line_$idx 中文日志内容_0123456789\n") }
            append("TAIL_MARKER_END\n")
        }
        val truncated = WorkstationAgentOrchestrator.truncateCommandOutput(huge)
        assertTrue(truncated.startsWith("HEAD_MARKER_START"))
        assertTrue(truncated.endsWith("TAIL_MARKER_END\n"))
        assertTrue(truncated.contains("输出已截断"))
        assertTrue(truncated.toByteArray(StandardCharsets.UTF_8).size < huge.toByteArray(StandardCharsets.UTF_8).size)
    }

    @Test
    fun controllerDetachAndReattachPreservesChatL2CardDiffReviewDraftAndMode(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "demo.txt").writeText("old\n", StandardCharsets.UTF_8)

        val bus = EmergencyStopBus { 500L }
        val gateway = ScriptedTerminalGateway()
        val llm = ScriptedLlmClient(
            listOf(
                toolReply("apply_patch", mapOf("path" to "demo.txt", "old_text" to "old", "new_text" to "new")),
                toolReply("run_command", mapOf("command" to "rm -f temp.out")),
            ),
        )
        val bootstrap = WorkstationBootstrapManager(
            filesDir = filesDir,
            gateway = gateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            workstationMode = true,
        )
        val controller = WorkstationController(
            gatewayProvider = { gateway },
            bootstrapManager = bootstrap,
            ioExecutor = inlineExecutor,
            workstationMode = true,
            emergencyStopBus = bus,
            enableBackgroundPoller = false,
            workspaceRootProvider = { workspace },
            orchestratorFactory = { cbs ->
                WorkstationAgentOrchestrator(
                    workspaceRoot = workspace,
                    policyGate = WorkstationPolicyGate(workspace),
                    snapshotManager = WorkstationSnapshotManager(filesDir),
                    llmClientProvider = { llm },
                    gatewayProvider = { gateway },
                    shellEnvProvider = { "/bin/sh" to emptyMap() },
                    ioExecutor = inlineExecutor,
                    emergencyStopBus = bus,
                    callbacks = cbs,
                )
            },
        )

        val token1 = controller.attachUi(dispatchUi = { it() }, listener = {})
        controller.submitDualModeInput("修改 demo.txt 并清理 temp.out")
        assertTrue(controller.state().agentState is AgentRunState.WaitingL2Approval)

        // Update draft & switch to SHELL mode + open drawer before simulated rotation
        controller.setInputMode(WorkstationInputMode.SHELL)
        controller.updateInputDraft("git status --short")
        controller.toggleTerminalDrawer()

        controller.detachUi(token1)

        val replayed = mutableListOf<WorkstationUiState>()
        val token2 = controller.attachUi(dispatchUi = { it() }, listener = { replayed.add(it) })
        val restored = replayed.last()
        assertTrue(restored.agentState is AgentRunState.WaitingL2Approval)
        assertTrue(restored.chatItems.any { it is WorkstationChatItem.L2ApprovalCard })
        assertEquals(WorkstationInputMode.SHELL, restored.inputMode)
        assertEquals("git status --short", restored.inputDraft)
        assertTrue(restored.terminalDrawerExpanded)

        controller.detachUi(token2)
    }

    @Test
    fun l2PendingApprovalPreservesFullUntruncatedCommandOver240Chars(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        val bus = EmergencyStopBus { 600L }

        val longCommand =
            "find src/main/kotlin -name '*.kt' -type f | sort | xargs grep -n 'WorkstationPolicyGate' " +
                "| sed 's/^/AUDIT_LINE: /' | tee build/audit_intermediate_stage_01_verbose_output.log " +
                "| awk '{print NR, \$0}' | tail -n 50 > build/final_audit_verification_report_TAIL_MARKER_END_987654.txt"
        assertTrue(longCommand.length > 240, "test command must exceed 240 chars, actual=${longCommand.length}")

        val notified = AtomicReference<PendingL2Request?>()
        val llm = ScriptedLlmClient(
            listOf(
                toolReply("run_command", mapOf("command" to longCommand), "运行长管道审计命令"),
            ),
        )
        val gateway = ScriptedTerminalGateway()
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { gateway },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = bus,
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onL2ApprovalNeeded(runId: String, pending: PendingL2Request) {
                    notified.set(pending)
                }
            },
        )

        orchestrator.startTask("运行长命令")

        val waiting = orchestrator.state() as AgentRunState.WaitingL2Approval
        assertEquals(longCommand, waiting.pending.targetDisplay)
        assertTrue(waiting.pending.targetDisplay.endsWith("TAIL_MARKER_END_987654.txt"))
        assertEquals(longCommand, notified.get()?.targetDisplay)
        val card = orchestrator.chatItems().filterIsInstance<WorkstationChatItem.L2ApprovalCard>().single()
        assertEquals(longCommand, card.pending.targetDisplay)
        assertEquals(0, gateway.spawnCalls)
    }

    @Test
    fun `confirm and rollback final review accept legacy redacted runId and preserve real runId`(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "a.txt").writeText("before-a", StandardCharsets.UTF_8)
        File(workspace, "b.txt").writeText("before-b", StandardCharsets.UTF_8)

        val confirmLlm = ScriptedLlmClient(
            listOf(
                toolReply("apply_patch", mapOf("path" to "a.txt", "old_text" to "before-a", "new_text" to "after-a")),
                finalReply("updated a.txt", "ok"),
            ),
        )
        val confirmOrch = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { confirmLlm },
            gatewayProvider = { ScriptedTerminalGateway() },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 42L },
        )
        confirmOrch.startTask("修改 a.txt")
        val confirmReview = confirmOrch.state() as AgentRunState.PendingFinalReview
        confirmOrch.confirmFinalReview("run_f8f[REDACTED_PHONE]f")
        val confirmed = confirmOrch.state() as AgentRunState.Completed
        assertEquals(confirmReview.runId, confirmed.runId)
        assertEquals("after-a", File(workspace, "a.txt").readText(StandardCharsets.UTF_8))

        val rollbackLlm = ScriptedLlmClient(
            listOf(
                toolReply("apply_patch", mapOf("path" to "b.txt", "old_text" to "before-b", "new_text" to "after-b")),
                finalReply("updated b.txt", "ok"),
            ),
        )
        val rollbackOrch = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { rollbackLlm },
            gatewayProvider = { ScriptedTerminalGateway() },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 43L },
        )
        rollbackOrch.startTask("修改 b.txt")
        val rollbackReview = rollbackOrch.state() as AgentRunState.PendingFinalReview
        rollbackOrch.rollbackFinalReview("run_f8f[REDACTED_PHONE]f")
        val rolledBack = rollbackOrch.state() as AgentRunState.Completed
        assertEquals(rollbackReview.runId, rolledBack.runId)
        assertEquals("before-b", File(workspace, "b.txt").readText(StandardCharsets.UTF_8))
    }

    private fun toolReply(
        tool: String,
        args: Map<String, String>,
        thought: String = "",
    ): WorkstationLlmReply = WorkstationLlmReply(
        action = WorkstationLlmAction.ToolInvocation(WorkstationToolCall(tool, args), thought),
        usage = TokenUsage(promptTokens = 50, completionTokens = 20),
    )

    private fun finalReply(summary: String, verification: String? = null): WorkstationLlmReply =
        WorkstationLlmReply(
            action = WorkstationLlmAction.FinalAnswer(summary, verification),
            usage = TokenUsage(promptTokens = 40, completionTokens = 15),
        )

    private class ScriptedLlmClient(replies: List<WorkstationLlmReply>) : WorkstationLlmClient {
        private val queue = ArrayDeque(replies)
        val seenUserMessages = mutableListOf<String>()

        override fun complete(
            taskId: String,
            messages: List<WorkstationLlmMessage>,
            deadlineNanos: Long,
            cancelHandle: AtomicReference<(() -> Unit)?>,
        ): WorkstationLlmReply {
            messages.lastOrNull { it.role == "user" }?.let { seenUserMessages.add(it.content) }
            return queue.removeFirst()
        }
    }

    private class ScriptedTerminalGateway(
        private val exitCode: Int = 0,
        private val outputText: String = "",
    ) : TerminalEngineGateway {
        var spawnCalls = 0

        override fun spawnSession(config: TerminalSessionConfig): TerminalSessionHandle {
            spawnCalls += 1
            return object : TerminalSessionHandle {
                override val sessionId: String = "scripted_$spawnCalls"
                override fun writeInput(data: ByteArray): Long = data.size.toLong()
                override fun resize(cols: Int, rows: Int) = Unit
                override fun tryWait(): TerminalExitStatus = TerminalExitStatus(exitCode, null, exitCode == 0)
                override fun plainTextSnapshot(maxLines: Int): String = outputText
                override fun screenSnapshot(): TerminalScreenSnapshot =
                    TerminalScreenSnapshot(1L, config.cols, config.rows, emptyList())

                override fun killProcessGroup(): TerminalExitStatus = TerminalExitStatus(null, 9, false)
                override fun close() = Unit
            }
        }

        override fun extractBootstrapZip(zipPath: String, targetUsrDir: String): BootstrapExtractSummary =
            BootstrapExtractSummary(0, 0, 0, 0)

        override fun activeSessionCount(): Int = 0
        override fun killAllActiveSessions(): Int = 0
        override fun close() = Unit
    }
}
