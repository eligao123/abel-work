package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceKind
import org.mobileagent.v2.app.ui.timeline.TraceLabel
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.orchestration.TextConversationIntent
import org.mobileagent.v2.spi.TokenUsage
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ProjectExecutionBackendTest {

    @TempDir
    lateinit var tempDir: File

    private val directExecutor = Executor { it.run() }

    @Test
    fun planToDoLifecycleEnforcesReadOnlyPlanningAndUpdatesTodosAndDeliveryCards() {
        val workspace = File(tempDir, "home").apply { mkdirs() }
        val snapshots = WorkstationSnapshotManager(File(tempDir, "snaps"))
        val gate = WorkstationPolicyGate(workspace)
        val bus = EmergencyStopBus()

        val planCards = mutableListOf<WorkstationPlanCardPayload>()
        val deliveries = mutableListOf<WorkstationDeliveryCardPayload>()

        val step = AtomicInteger(0)
        val fakeLlm = object : WorkstationLlmClient {
            override fun complete(
                taskId: String,
                messages: List<WorkstationLlmMessage>,
                deadlineNanos: Long,
                cancelHandle: AtomicReference<(() -> Unit)?>,
            ): WorkstationLlmReply {
                val n = step.incrementAndGet()
                val usage = TokenUsage(100, 50)
                return when (n) {
                    // Attempt mutating tool in planning phase -> must be rejected without touching files
                    1 -> WorkstationLlmReply(
                        WorkstationLlmAction.ToolInvocation(
                            WorkstationToolCall("apply_patch", mapOf("path" to "bad.py", "full_content" to "x=1")),
                        ),
                        usage,
                    )
                    // Produce structured plan
                    2 -> WorkstationLlmReply(
                        WorkstationLlmAction.PlanProposal(
                            WorkstationProjectPlan(
                                planId = "p1",
                                title = "双均线量化回测",
                                projectDir = "projects/quant-ma",
                                summary = "纯标准库 Python 实现双均线回测与单测",
                                plannedFiles = listOf("projects/quant-ma/backtest.py"),
                                verificationCommand = "python3 projects/quant-ma/backtest.py",
                                todos = listOf(
                                    PlanTodoItem("1", "编写回测脚本"),
                                    PlanTodoItem("2", "运行验证"),
                                ),
                            ),
                        ),
                        usage,
                    )
                    // After approvePlan: update_todo -> apply_patch -> update_todo -> final
                    3 -> WorkstationLlmReply(
                        WorkstationLlmAction.ToolInvocation(
                            WorkstationToolCall("update_todo", mapOf("todo_id" to "1", "status" to "in_progress")),
                        ),
                        usage,
                    )
                    4 -> WorkstationLlmReply(
                        WorkstationLlmAction.ToolInvocation(
                            WorkstationToolCall(
                                "apply_patch",
                                mapOf(
                                    "path" to "projects/quant-ma/backtest.py",
                                    "full_content" to "def run():\n    return 42\n",
                                ),
                            ),
                        ),
                        usage,
                    )
                    5 -> WorkstationLlmReply(
                        WorkstationLlmAction.ToolInvocation(
                            WorkstationToolCall("update_todo", mapOf("todo_id" to "1", "status" to "done", "note" to "脚本已写入")),
                        ),
                        usage,
                    )
                    else -> WorkstationLlmReply(
                        WorkstationLlmAction.FinalAnswer("量化回测脚本已创建并验证通过", "python3 projects/quant-ma/backtest.py -> PASS"),
                        usage,
                    )
                }
            }
        }

        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = gate,
            snapshotManager = snapshots,
            llmClientProvider = { fakeLlm },
            gatewayProvider = { error("no PTY needed in this test") },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = directExecutor,
            emergencyStopBus = bus,
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onPlanStateChanged(runId: String, chatSessionId: String?, payload: WorkstationPlanCardPayload) {
                    planCards += payload
                }

                override fun onChatDeliveryReady(runId: String, chatSessionId: String?, payload: WorkstationDeliveryCardPayload) {
                    deliveries += payload
                }
            },
        )

        assertTrue(orchestrator.startProjectTask("帮我写一个双均线量化脚本", chatSessionId = "s1", requirePlanApproval = true))
        // Planning phase must NOT have created bad.py
        assertFalse(File(workspace, "bad.py").exists())
        val awaiting = orchestrator.state() as AgentRunState.AwaitingPlanApproval
        assertEquals("projects/quant-ma", awaiting.plan.projectDir)
        assertEquals(awaiting.runId, orchestrator.pendingPlanRunId("s1"))
        assertEquals(PlanCardPhase.AWAITING_APPROVAL, planCards.last().phase)

        // Approve plan -> autonomous execution runs to PendingFinalReview
        assertTrue(orchestrator.approvePlan(awaiting.runId))
        assertTrue(File(workspace, "projects/quant-ma/backtest.py").isFile)
        val review = orchestrator.state() as AgentRunState.PendingFinalReview
        assertEquals("projects/quant-ma", review.projectDir)
        assertEquals(1, review.diffs.size)
        assertEquals(PlanTodoStatus.DONE, review.plan?.todos?.first()?.status)
        assertEquals(ReviewDecisionStatus.PENDING, deliveries.last().status)
        val pending = planCards.last()
        val archived = requireNotNull(pending.traceV1)
        assertEquals(PlanCardPhase.PENDING_REVIEW, pending.phase)
        assertTrue(archived.any { it.kind == ExecutionTraceKind.DIFF && it.detail.orEmpty().startsWith("+") })
        assertEquals(TraceLabel.REVIEW.title, archived.last().title)
        assertEquals(pending.copy(traceV1 = archived.takeLast(40)), WorkstationPlanCardPayload.decode(pending.encode()))

        // Confirm delivery -> Completed + CONFIRMED delivery card
        orchestrator.confirmFinalReview(review.runId)
        assertTrue(orchestrator.state() is AgentRunState.Completed)
        assertEquals(ReviewDecisionStatus.CONFIRMED, deliveries.last().status)
        val confirmed = planCards.last()
        assertEquals(PlanCardPhase.COMPLETED, confirmed.phase)
        assertEquals(archived, confirmed.traceV1)

        JdbcSqliteStore.open(tempDir.resolve("trace.sqlite").path).use { db ->
            val history = ChatHistoryStore(db)
            val session = history.createSession("工程")
            val messageId = "ws_plan_${confirmed.runId}"
            for (payload in listOf(pending, confirmed)) {
                history.upsertMessage(
                    session.sessionId, ChatRole.ASSISTANT, ChatMessageKind.WORKSTATION_PLAN_CARD,
                    payload.displayStatus(), cardJson = payload.encode(), messageId = messageId,
                )
            }
            val card = history.loadMessages(session.sessionId).single()
            assertEquals(messageId, card.messageId)
            val restored = requireNotNull(WorkstationPlanCardPayload.decode(card.cardJson, card.messageId.removePrefix("ws_plan_")))
            assertEquals(PlanCardPhase.COMPLETED, restored.phase)
            assertEquals(archived.takeLast(40), restored.traceV1)
        }
    }

    @Test
    fun policyGateAllowsUpdateTodoAndWorkspacePythonScriptsWhileBlockingUnsafeFlags() {
        val workspace = File(tempDir, "ws").apply { mkdirs() }
        val gate = WorkstationPolicyGate(workspace)

        assertEquals(
            WorkstationRiskTier.L0_READ_ONLY,
            gate.evaluate(WorkstationToolCall("update_todo", mapOf("todo_id" to "1", "status" to "done"))).tier,
        )
        assertEquals(
            WorkstationRiskTier.L1_SANDBOX_AUTO,
            gate.evaluate(WorkstationToolCall("run_command", mapOf("command" to "python3 projects/quant/backtest.py"))).tier,
        )
        assertEquals(
            WorkstationRiskTier.L1_SANDBOX_AUTO,
            gate.evaluate(WorkstationToolCall("run_command", mapOf("command" to "node projects/web/index.js"))).tier,
        )
        assertEquals(
            WorkstationRiskTier.L2_HUMAN_APPROVAL,
            gate.evaluate(WorkstationToolCall("run_command", mapOf("command" to "python3 -c 'import os'"))).tier,
        )
        assertEquals(
            WorkstationRiskTier.L2_HUMAN_APPROVAL,
            gate.evaluate(WorkstationToolCall("run_command", mapOf("command" to "pip install pandas"))).tier,
        )
        assertEquals(
            WorkstationRiskTier.L2_HUMAN_APPROVAL,
            gate.evaluate(WorkstationToolCall("run_command", mapOf("command" to "python3 ../escape.py"))).tier,
        )
    }

    @Test
    fun llmClientParsesPlanProposalJsonAndCardPayloadsRoundTrip() {
        val json = """
            {
              "usage": {"prompt_tokens": 120, "completion_tokens": 80, "total_tokens": 200},
              "choices": [{
                "finish_reason": "stop",
                "message": {
                  "content": "{\"type\":\"plan\",\"title\":\"量化策略项目\",\"projectDir\":\"quant-demo\",\"summary\":\"双均线回测\",\"plannedFiles\":[\"projects/quant-demo/main.py\"],\"verificationCommand\":\"python3 -m unittest\",\"todos\":[{\"id\":\"1\",\"title\":\"写核心策略\"},{\"id\":\"2\",\"title\":\"跑测试\"}]}"
                }
              }]
            }
        """.trimIndent()
        val reply = CloudWorkstationLlmClient.parseCompletionResponseJson(json)
        val proposal = reply.action as WorkstationLlmAction.PlanProposal
        assertEquals("projects/quant-demo", proposal.plan.projectDir)
        assertEquals(2, proposal.plan.todos.size)

        val planPayload = WorkstationPlanCardPayload("r1", PlanCardPhase.AWAITING_APPROVAL, "待批准", proposal.plan, 0, 20)
        assertEquals(planPayload, WorkstationPlanCardPayload.decode(planPayload.encode()))
        assertFalse(planPayload.encode().contains("traceV1"))
        assertNull(WorkstationPlanCardPayload.decode(planPayload.encode())?.traceV1)

        val delivery = WorkstationDeliveryCardPayload(
            runId = "r1",
            projectDir = "projects/quant-demo",
            summary = "完成",
            verificationNote = "PASS",
            files = listOf(DeliveryFileEntry("projects/quant-demo/main.py", true, 30, 0)),
            status = ReviewDecisionStatus.PENDING,
        )
        assertEquals(delivery, WorkstationDeliveryCardPayload.decode(delivery.encode()))

        val l2 = WorkstationChatL2CardPayload("r1", "l2_1", "run_command", "pip install", "高危命令", "pip install pandas")
        assertEquals(l2, WorkstationChatL2CardPayload.decode(l2.encode()))
    }

    @Test
    fun remoteMarsNodeFrameMapperMirrorsAllFiveDaemonFrameKindsAndRejectsCleartext() {
        assertThrows(IllegalArgumentException::class.java) {
            ProjectExecutionTarget.RemoteMarsNode("pc1", "http://192.168.1.10:8080")
        }
        val target = ProjectExecutionTarget.RemoteMarsNode("pc1", "https://pc1.tailnet.ts.net:8443")

        val planFrame = RemoteNodeEventFrame(
            RemoteNodeFrameKind.PLAN,
            "t1",
            1L,
            1000L,
            """{"title":"Rust 构建","project_dir":"projects/rust-app","summary":"宿主机编译","todos":[{"id":"1","title":"cargo test"}]}""",
            "abc",
        )
        val mappedPlan = RemoteMarsNodeFrameMapper.map(planFrame, target) as MappedRemoteNodeEvent.PlanReady
        assertEquals("REMOTE_MARS_NODE:pc1", mappedPlan.plan.executionTarget)
        assertEquals(1, mappedPlan.plan.todos.size)

        val progressFrame = RemoteNodeEventFrame(
            RemoteNodeFrameKind.PROGRESS, "t1", 2L, 1001L,
            """{"status":"EXECUTING","message":"编译中","todo_id":"1","todo_status":"in_progress"}""", "def",
        )
        val mappedProg = RemoteMarsNodeFrameMapper.map(progressFrame, target) as MappedRemoteNodeEvent.Progress
        assertEquals(RemoteNodeTaskStatus.EXECUTING, mappedProg.status)
        assertEquals(PlanTodoStatus.IN_PROGRESS, mappedProg.todoStatus)

        val askFrame = RemoteNodeEventFrame(
            RemoteNodeFrameKind.ASK_USER, "t1", 3L, 1002L, """{"question":"选择哪个分支？"}""", "ghi",
        )
        val mappedAsk = RemoteMarsNodeFrameMapper.map(askFrame, target) as MappedRemoteNodeEvent.AskUser
        assertEquals("选择哪个分支？", mappedAsk.question)

        val approvalFrame = RemoteNodeEventFrame(
            RemoteNodeFrameKind.APPROVAL_REQ, "t1", 4L, 1003L,
            """{"approval_id":"ap1","tool":"run_command","summary":"docker build","command":"docker build ."}""", "jkl",
        )
        val mappedApproval = RemoteMarsNodeFrameMapper.map(approvalFrame, target) as MappedRemoteNodeEvent.ApprovalNeeded
        assertEquals("ap1", mappedApproval.card.approvalId)

        val artifactFrame = RemoteNodeEventFrame(
            RemoteNodeFrameKind.ARTIFACT, "t1", 5L, 1004L,
            """{"project_dir":"projects/rust-app","summary":"构建完成","files":[{"path":"Cargo.toml","is_new":true,"added":12,"removed":0}]}""",
            "mno",
        )
        val mappedArtifact = RemoteMarsNodeFrameMapper.map(artifactFrame, target) as MappedRemoteNodeEvent.DeliveryArtifact
        assertEquals("REMOTE_MARS_NODE:pc1", mappedArtifact.card.executionTarget)
        assertEquals(1, mappedArtifact.card.files.size)
    }

    @Test
    fun textConversationIntentDistinguishesProjectExecutionAndPlanCommands() {
        assertEquals("做一个量化回测项目", TextConversationIntent.extractExplicitPlanGoal("/plan 做一个量化回测项目"))
        assertTrue(TextConversationIntent.requestsProjectExecution("是的写个量化脚本"))
        assertTrue(TextConversationIntent.requestsProjectExecution("帮我写一个双均线量化回测项目"))
        assertFalse(TextConversationIntent.matches("是的写个量化脚本"))
        assertFalse(TextConversationIntent.matches("/plan 做一个Python项目"))
        assertTrue(TextConversationIntent.isLocalQuantSandboxRequest("帮我做本地量化策略调优"))
        assertFalse(TextConversationIntent.requestsProjectExecution("帮我做本地量化策略调优"))
        assertTrue(TextConversationIntent.matches("写封跟进邮件"))
        assertTrue(TextConversationIntent.isPlanApprovalReply("批准并开始执行"))
        assertTrue(TextConversationIntent.isPlanCancelReply("取消计划"))
    }
}
