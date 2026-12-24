package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.memory.LessonObservation
import org.mobileagent.v2.app.memory.LessonSource
import org.mobileagent.v2.spi.TokenUsage
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

class WorkstationVerificationGateTest {

    private val inlineExecutor = Executor { runnable -> runnable.run() }

    @Test
    fun allowsFinalDirectlyWhenNoFilesModified() {
        val gate = WorkstationVerificationGate()

        val outcome = gate.decideOnFinal("python3 -m pytest -q", FinalAnswerStatus.COMPLETED)

        assertEquals(VerificationGateDecision.ALLOW, outcome.decision)
        assertFalse(outcome.downgraded)
        assertEquals(VerificationObservedState.NONE, outcome.observedState)
        assertNull(outcome.reportNote)
        assertNull(outcome.correctionMessage)
    }

    @Test
    fun allowsFinalDirectlyWhenVerificationCommandMissingOrBlank() {
        val gate = WorkstationVerificationGate()
        gate.recordFileModification()

        assertEquals(VerificationGateDecision.ALLOW, gate.decideOnFinal(null).decision)
        assertEquals(VerificationGateDecision.ALLOW, gate.decideOnFinal("   ").decision)
        assertTrue(gate.hasModifiedFiles)
        assertEquals(0, gate.rejectionCount)
    }

    @Test
    fun rejectsSuccessFinalUntilVerificationPassesWithExactCommandAndCounter() {
        val gate = WorkstationVerificationGate()
        val command = "python3 -m pytest -q"
        gate.recordFileModification()

        val first = gate.decideOnFinal(command, FinalAnswerStatus.COMPLETED)
        assertEquals(VerificationGateDecision.REJECT_AND_CONTINUE, first.decision)
        assertEquals(1, first.rejectionCount)
        assertEquals(2, first.maxRejections)
        assertEquals(VerificationObservedState.NONE, first.observedState)
        val firstMessage = requireNotNull(first.correctionMessage)
        assertTrue(firstMessage.startsWith("VERIFICATION_REQUIRED:"))
        assertTrue(command in firstMessage)
        assertTrue("rejection=1/2" in firstMessage)
        assertTrue("verificationState=NONE" in firstMessage)
        assertTrue("\"status\":\"blocked\"" in firstMessage)

        val second = gate.decideOnFinal(command, FinalAnswerStatus.COMPLETED)
        assertEquals(VerificationGateDecision.REJECT_AND_CONTINUE, second.decision)
        assertEquals(2, second.rejectionCount)
        val secondMessage = requireNotNull(second.correctionMessage)
        assertTrue(command in secondMessage)
        assertTrue("rejection=2/2" in secondMessage)
        assertEquals(2, gate.rejectionCount)
        assertFalse(gate.verificationGateBypassedAfterCap)
    }

    @Test
    fun allowsFinalAfterVerificationPass() {
        val gate = WorkstationVerificationGate()
        val command = "python3 -m unittest discover -s projects/demo"
        gate.recordFileModification()

        assertEquals(VerificationStatus.NONE, gate.recordVerificationResult("echo unrelated", command, 0))
        assertEquals(VerificationObservedState.NONE, gate.observedState)

        assertEquals(VerificationStatus.PASS, gate.recordVerificationResult(command, command, 0))
        val outcome = gate.decideOnFinal(command, FinalAnswerStatus.COMPLETED)

        assertEquals(VerificationGateDecision.ALLOW, outcome.decision)
        assertEquals(VerificationObservedState.PASS, outcome.observedState)
        assertFalse(outcome.downgraded)
    }

    @Test
    fun stalePassIsInvalidatedBySubsequentFileModification() {
        val gate = WorkstationVerificationGate()
        val command = "python3 -m py_compile app.py"
        gate.recordFileModification()
        gate.recordVerificationResult(command, command, 0)
        assertEquals(VerificationObservedState.PASS, gate.observedState)
        assertEquals(VerificationGateDecision.ALLOW, gate.decideOnFinal(command, FinalAnswerStatus.COMPLETED).decision)

        // A second edit after PASS must invalidate the old PASS immediately.
        gate.recordFileModification()
        assertEquals(VerificationStatus.NONE, gate.lastVerificationStatus)
        assertTrue(gate.verificationDirtySinceLastPass)
        assertEquals(VerificationObservedState.STALE_AFTER_EDIT, gate.observedState)

        val rejected = gate.decideOnFinal(command, FinalAnswerStatus.COMPLETED)
        assertEquals(VerificationGateDecision.REJECT_AND_CONTINUE, rejected.decision)
        assertEquals(1, rejected.rejectionCount)
        assertEquals(VerificationObservedState.STALE_AFTER_EDIT, rejected.observedState)
        assertTrue("verificationState=STALE_AFTER_EDIT" in requireNotNull(rejected.correctionMessage))
        assertTrue(command in requireNotNull(rejected.correctionMessage))

        // Re-running the exact verification command restores PASS and allows completion.
        assertEquals(VerificationStatus.PASS, gate.recordVerificationResult(command, command, 0))
        assertFalse(gate.verificationDirtySinceLastPass)
        val allowed = gate.decideOnFinal(command, FinalAnswerStatus.COMPLETED)
        assertEquals(VerificationGateDecision.ALLOW, allowed.decision)
        assertEquals(VerificationObservedState.PASS, allowed.observedState)
    }

    @Test
    fun explicitBlockedFinalExitsAsBlockedUnverifiedWithoutRejectionLoop() {
        val gate = WorkstationVerificationGate()
        val command = "python3 -m pytest -q"
        gate.recordFileModification()
        assertEquals(VerificationStatus.FAIL, gate.recordVerificationResult(command, command, 1))
        assertEquals(VerificationObservedState.FAIL, gate.observedState)

        val blocked = gate.decideOnFinal(command, FinalAnswerStatus.BLOCKED)

        assertEquals(VerificationGateDecision.ALLOW_AS_BLOCKED_UNVERIFIED, blocked.decision)
        assertTrue(blocked.downgraded)
        assertFalse(blocked.bypassedAfterCap)
        assertEquals(0, blocked.rejectionCount)
        assertEquals(VerificationObservedState.FAIL, blocked.observedState)
        val note = requireNotNull(blocked.reportNote)
        assertTrue(note.startsWith("UNVERIFIED"))
        assertTrue("BLOCKED" in note)
        assertTrue(command in note)
        assertTrue("verificationState=FAIL" in note)
        assertTrue("rejections=0/2" in note)
        assertFalse("verificationGateBypassedAfterCap" in note)
        assertTrue("UNVERIFIED" in requireNotNull(blocked.summaryBanner))
        assertFalse(gate.verificationGateBypassedAfterCap)
    }

    @Test
    fun drainsToDowngradedUnverifiedAfterMaxRejectionsCap() {
        val gate = WorkstationVerificationGate(maxRejections = 2)
        val command = "cargo test --offline"
        gate.recordFileModification()
        assertEquals(VerificationStatus.NONE, gate.recordVerificationResult("echo skip", command, 0))

        assertEquals(VerificationGateDecision.REJECT_AND_CONTINUE, gate.decideOnFinal(command, FinalAnswerStatus.COMPLETED).decision)
        assertEquals(VerificationGateDecision.REJECT_AND_CONTINUE, gate.decideOnFinal(command, FinalAnswerStatus.COMPLETED).decision)
        val downgraded = gate.decideOnFinal(command, FinalAnswerStatus.COMPLETED)

        assertEquals(VerificationGateDecision.ALLOW_DOWNGRADED_UNVERIFIED, downgraded.decision)
        assertTrue(downgraded.downgraded)
        assertTrue(downgraded.bypassedAfterCap)
        assertTrue(gate.verificationGateBypassedAfterCap)
        assertEquals(2, downgraded.rejectionCount)
        assertEquals(2, downgraded.maxRejections)
        val note = requireNotNull(downgraded.reportNote)
        assertTrue(note.startsWith("UNVERIFIED"))
        assertTrue("verificationGateBypassedAfterCap=true" in note)
        assertTrue("rejections=2/2" in note)
        assertTrue(command in note)
        assertTrue("UNVERIFIED" in requireNotNull(downgraded.summaryBanner))

        val singleShot = WorkstationVerificationGate(maxRejections = 1)
        singleShot.recordFileModification()
        assertEquals(VerificationGateDecision.REJECT_AND_CONTINUE, singleShot.decideOnFinal("make test").decision)
        val capped = singleShot.decideOnFinal("make test")
        assertEquals(VerificationGateDecision.ALLOW_DOWNGRADED_UNVERIFIED, capped.decision)
        assertTrue(singleShot.verificationGateBypassedAfterCap)
    }

    @Test
    fun finalStatusParserMapsBlockedAliasesAndDefaultsToCompleted() {
        assertEquals(FinalAnswerStatus.COMPLETED, FinalAnswerStatus.parse(null))
        assertEquals(FinalAnswerStatus.COMPLETED, FinalAnswerStatus.parse("completed"))
        assertEquals(FinalAnswerStatus.COMPLETED, FinalAnswerStatus.parse("success"))
        assertEquals(FinalAnswerStatus.BLOCKED, FinalAnswerStatus.parse("BLOCKED"))
        assertEquals(FinalAnswerStatus.BLOCKED, FinalAnswerStatus.parse("failed"))
        assertEquals(FinalAnswerStatus.BLOCKED, FinalAnswerStatus.parse("error"))
        assertEquals(FinalAnswerStatus.UNVERIFIED, FinalAnswerStatus.parse("unverified"))
    }

    @Test
    fun finalActionParsesOptionalStatusFieldAndKeepsLegacyDefault() {
        val blockedEnvelope = """
            {
              "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15},
              "choices":[{"finish_reason":"stop","message":{
                "content":"{\"type\":\"final\",\"status\":\"blocked\",\"summary\":\"测试无法运行\",\"verification\":\"pytest blocked\"}"
              }}]
            }
        """.trimIndent()
        val blockedReply = CloudWorkstationLlmClient.parseCompletionResponseJson(blockedEnvelope)
        assertEquals(
            WorkstationLlmAction.FinalAnswer("测试无法运行", "pytest blocked", FinalAnswerStatus.BLOCKED),
            blockedReply.action,
        )

        val legacyEnvelope = """
            {
              "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15},
              "choices":[{"finish_reason":"stop","message":{
                "content":"{\"type\":\"final\",\"summary\":\"完成\",\"verification\":\"pytest PASS\"}"
              }}]
            }
        """.trimIndent()
        val legacyReply = CloudWorkstationLlmClient.parseCompletionResponseJson(legacyEnvelope)
        assertEquals(WorkstationLlmAction.FinalAnswer("完成", "pytest PASS"), legacyReply.action)
    }

    @Test
    fun workspaceFingerprintDetectsFileChangesAndIgnoresBuildCaches(@TempDir tempDir: Path) {
        val root = tempDir.resolve("fingerprint-ws").toFile().apply { mkdirs() }
        File(root, "src").mkdirs()
        val app = File(root, "src/app.py").apply { writeText("value = 1\n", StandardCharsets.UTF_8) }
        val before = WorkstationWorkspaceFingerprint.capture(root)
        assertFalse(WorkstationWorkspaceFingerprint.changed(before, root))

        File(root, "__pycache__").mkdirs()
        File(root, "__pycache__/app.cpython-312.pyc").writeBytes(byteArrayOf(1, 2, 3))
        File(root, "build/out").mkdirs()
        File(root, "build/out/result.txt").writeText("artifact", StandardCharsets.UTF_8)
        assertFalse(WorkstationWorkspaceFingerprint.changed(before, root))

        app.writeText("value = 2\n", StandardCharsets.UTF_8)
        assertTrue(WorkstationWorkspaceFingerprint.changed(before, root))

        val afterEdit = WorkstationWorkspaceFingerprint.capture(root)
        File(root, "src/new.py").writeText("print('new')\n", StandardCharsets.UTF_8)
        assertTrue(WorkstationWorkspaceFingerprint.changed(afterEdit, root))

        val withNewFile = WorkstationWorkspaceFingerprint.capture(root)
        File(root, "src/new.py").delete()
        assertTrue(WorkstationWorkspaceFingerprint.changed(withNewFile, root))
    }

    @Test
    fun runCommandWorkspaceChangeIsGatedAndAllowedAfterVerificationPass(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 -m py_compile app.py"
        val plan = WorkstationProjectPlan(
            planId = "plan-cmd-gate",
            title = "Fix app.py via script",
            projectDir = "demo",
            summary = "Run helper script then verify",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(PlanTodoItem("1", "Run helper script that edits app.py")),
        )
        val llm = ScriptedGateLlmClient(
            listOf(
                gateReply(WorkstationLlmAction.PlanProposal(plan)),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to "python3 task_runner.py")),
                    ),
                ),
                gateReply(WorkstationLlmAction.FinalAnswer("已完成修改")),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to verificationCommand)),
                    ),
                ),
                gateReply(WorkstationLlmAction.FinalAnswer("已完成并验证", "py_compile PASS")),
            ),
        )
        val gateway = FakeShellGateway { command ->
            if (command == "python3 task_runner.py") {
                File(workspace, "app.py").writeText("def val():\n    return 42\n", StandardCharsets.UTF_8)
                0
            } else if (command == verificationCommand) {
                0
            } else {
                1
            }
        }
        val audits = mutableListOf<Pair<String, String>>()
        val deliveries = mutableListOf<WorkstationDeliveryCardPayload>()
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { gateway },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 300L },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onAuditEvent(eventType: String, detail: String) {
                    audits += eventType to detail
                }

                override fun onChatDeliveryReady(runId: String, chatSessionId: String?, payload: WorkstationDeliveryCardPayload) {
                    deliveries += payload
                }
            },
        )

        orchestrator.startTask("修复 app.py")

        val completed = orchestrator.state() as AgentRunState.Completed
        assertEquals("已完成并验证", completed.summary)
        assertTrue(File(workspace, "app.py").readText(StandardCharsets.UTF_8).contains("return 42"))
        assertTrue(
            llm.seenUserMessages.any {
                "VERIFICATION_REQUIRED:" in it && verificationCommand in it && "rejection=1/2" in it
            },
        )
        assertTrue(audits.any { it.first == "WORKSTATION_COMMAND_MODIFIED_WORKSPACE" })
        assertTrue(audits.any { it.first == "WORKSTATION_VERIFICATION_GATE_REJECTED" })
        assertTrue(audits.any { it.first == "WORKSTATION_VERIFICATION_RESULT" && "status=PASS" in it.second })
        assertEquals(1, deliveries.size)
        assertEquals("py_compile PASS", deliveries.single().verificationNote)
        assertEquals(ReviewDecisionStatus.CONFIRMED, deliveries.single().status)
    }

    @Test
    fun orchestratorExplicitBlockedFinalEndsAsUnverifiedPendingReview(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 -m py_compile app.py"
        val plan = WorkstationProjectPlan(
            planId = "plan-blocked-exit",
            title = "Fix app.py",
            projectDir = "demo",
            summary = "Patch then verify",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(PlanTodoItem("1", "Patch app.py")),
        )
        val llm = ScriptedGateLlmClient(
            listOf(
                gateReply(WorkstationLlmAction.PlanProposal(plan)),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 1", "new_text" to "return 42"),
                        ),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to verificationCommand)),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.FinalAnswer(
                        summary = "已修改 app.py，但验证命令失败且环境受阻",
                        verificationNote = "py_compile FAIL",
                        status = FinalAnswerStatus.BLOCKED,
                    ),
                ),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { FakeShellGateway { 1 } },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 301L },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onAuditEvent(eventType: String, detail: String) {
                    audits += eventType to detail
                }
            },
        )

        orchestrator.startTask("修复 app.py 并验证")

        val review = orchestrator.state() as AgentRunState.PendingFinalReview
        assertEquals(1, review.diffs.size)
        assertTrue("UNVERIFIED" in review.summary)
        assertTrue("BLOCKED" in review.summary)
        val note = requireNotNull(review.verificationNote)
        assertTrue(note.startsWith("UNVERIFIED"))
        assertTrue("BLOCKED" in note)
        assertTrue("verificationCommand=`$verificationCommand`" in note)
        assertTrue("verificationState=FAIL" in note)
        assertTrue("rejections=0/2" in note)
        assertTrue("模型说明" in note)
        assertTrue(audits.any { it.first == "WORKSTATION_VERIFICATION_RESULT" && "status=FAIL" in it.second })
        assertTrue(audits.any { it.first == "WORKSTATION_VERIFICATION_GATE_BLOCKED_EXIT" })
        assertFalse(audits.any { it.first == "WORKSTATION_VERIFICATION_GATE_REJECTED" })
    }

    @Test
    fun orchestratorCapDowngradeFinishesUnverifiedWithBypassFlag(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 -m py_compile app.py"
        val plan = WorkstationProjectPlan(
            planId = "plan-cap-downgrade",
            title = "Fix app.py",
            projectDir = "demo",
            summary = "Patch then never verify",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(PlanTodoItem("1", "Patch app.py")),
        )
        val llm = ScriptedGateLlmClient(
            listOf(
                gateReply(WorkstationLlmAction.PlanProposal(plan)),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 1", "new_text" to "return 42"),
                        ),
                    ),
                ),
                gateReply(WorkstationLlmAction.FinalAnswer("完成，已验证")),
                gateReply(WorkstationLlmAction.FinalAnswer("完成，验证通过")),
                gateReply(WorkstationLlmAction.FinalAnswer("全部完成")),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val planCards = mutableListOf<WorkstationPlanCardPayload>()
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { FakeShellGateway { 1 } },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 302L },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onAuditEvent(eventType: String, detail: String) {
                    audits += eventType to detail
                }

                override fun onPlanStateChanged(runId: String, chatSessionId: String?, payload: WorkstationPlanCardPayload) {
                    planCards += payload
                }
            },
        )

        orchestrator.startTask("修复 app.py")

        val review = orchestrator.state() as AgentRunState.PendingFinalReview
        assertTrue("UNVERIFIED" in review.summary)
        val note = requireNotNull(review.verificationNote)
        assertTrue(note.startsWith("UNVERIFIED"))
        assertTrue("verificationGateBypassedAfterCap=true" in note)
        assertTrue("rejections=2/2" in note)
        assertTrue("verificationCommand=`$verificationCommand`" in note)
        assertEquals(2, audits.count { it.first == "WORKSTATION_VERIFICATION_GATE_REJECTED" })
        assertTrue(
            audits.any {
                it.first == "WORKSTATION_VERIFICATION_GATE_BYPASSED_AFTER_CAP" &&
                    "verificationGateBypassedAfterCap=true" in it.second
            },
        )
        assertTrue(llm.seenUserMessages.any { "rejection=1/2" in it && verificationCommand in it })
        assertTrue(llm.seenUserMessages.any { "rejection=2/2" in it && verificationCommand in it })
        assertEquals(PlanCardPhase.PENDING_REVIEW, planCards.last().phase)
        assertTrue("UNVERIFIED" in planCards.last().statusLine)
    }

    @Test
    fun orchestratorStalePassAfterSecondPatchRejectsWithStaleStateAndRecoversAfterReverify(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 -m py_compile app.py"
        val plan = WorkstationProjectPlan(
            planId = "plan-stale-pass",
            title = "Fix app.py twice",
            projectDir = "demo",
            summary = "Patch, verify, edit again, then re-verify",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(PlanTodoItem("1", "Patch app.py", PlanTodoStatus.IN_PROGRESS)),
        )
        val llm = ScriptedGateLlmClient(
            listOf(
                gateReply(WorkstationLlmAction.PlanProposal(plan)),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 1", "new_text" to "return 42"),
                        ),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to verificationCommand)),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 42", "new_text" to "return 99"),
                        ),
                    ),
                ),
                gateReply(WorkstationLlmAction.FinalAnswer("已完成修改")),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to verificationCommand)),
                    ),
                ),
                gateReply(WorkstationLlmAction.FinalAnswer("已二次修改并重新验证")),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val deliveries = mutableListOf<WorkstationDeliveryCardPayload>()
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { FakeShellGateway { command -> if (command == verificationCommand) 0 else 1 } },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 303L },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onAuditEvent(eventType: String, detail: String) {
                    audits += eventType to detail
                }

                override fun onChatDeliveryReady(runId: String, chatSessionId: String?, payload: WorkstationDeliveryCardPayload) {
                    deliveries += payload
                }
            },
        )

        orchestrator.startTask("修复 app.py 并二次验证")

        val review = orchestrator.state() as AgentRunState.PendingFinalReview
        assertEquals("已二次修改并重新验证", review.summary)
        assertTrue(File(workspace, "app.py").readText(StandardCharsets.UTF_8).contains("return 99"))
        val staleCorrection = llm.seenUserMessages.single { "VERIFICATION_REQUIRED:" in it }
        assertTrue(verificationCommand in staleCorrection)
        assertTrue("rejection=1/2" in staleCorrection)
        assertTrue("verificationState=STALE_AFTER_EDIT" in staleCorrection)
        assertEquals(
            1,
            audits.count {
                it.first == "WORKSTATION_VERIFICATION_GATE_REJECTED" && "state=STALE_AFTER_EDIT" in it.second
            },
        )
        assertEquals(2, audits.count { it.first == "WORKSTATION_VERIFICATION_RESULT" && "status=PASS" in it.second })
        assertEquals(1, deliveries.size)
        assertEquals("${verificationCommand.take(64)} → PASS", deliveries.single().verificationNote)
        assertEquals(ReviewDecisionStatus.PENDING, deliveries.single().status)
        assertEquals("${verificationCommand.take(64)} → PASS", requireNotNull(review.verificationNote))
    }

    @Test
    fun orchestratorSecondPatchClearsStaleVerificationNoteBeforeCircuitBreaker(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 -m py_compile app.py"
        val plan = WorkstationProjectPlan(
            planId = "plan-stale-note-breaker",
            title = "Fix app.py then crash",
            projectDir = "demo",
            summary = "Patch, verify, edit again, then LLM failure",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(PlanTodoItem("1", "Patch app.py", PlanTodoStatus.IN_PROGRESS)),
        )
        val llm = ThrowingGateLlmClient(
            listOf(
                gateReply(WorkstationLlmAction.PlanProposal(plan)),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 1", "new_text" to "return 42"),
                        ),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to verificationCommand)),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 42", "new_text" to "return 99"),
                        ),
                    ),
                ),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { FakeShellGateway { command -> if (command == verificationCommand) 0 else 1 } },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 304L },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onAuditEvent(eventType: String, detail: String) {
                    audits += eventType to detail
                }
            },
        )

        orchestrator.startTask("修复 app.py 后熔断")

        val review = orchestrator.state() as AgentRunState.PendingFinalReview
        assertNull(review.verificationNote)
        assertTrue(audits.any { it.first == "WORKSTATION_CIRCUIT_BREAKER" })
        assertTrue(File(workspace, "app.py").readText(StandardCharsets.UTF_8).contains("return 99"))
    }

    @Test
    fun declaredVerificationCommandIgnoresUnrelatedCommandExitZero(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 -m py_compile app.py"
        val plan = WorkstationProjectPlan(
            planId = "plan-unrelated-cmd",
            title = "Fix app.py",
            projectDir = "demo",
            summary = "Patch then run unrelated command",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(PlanTodoItem("1", "Patch app.py", PlanTodoStatus.IN_PROGRESS)),
        )
        val llm = ThrowingGateLlmClient(
            listOf(
                gateReply(WorkstationLlmAction.PlanProposal(plan)),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 1", "new_text" to "return 42"),
                        ),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to "python3 task_runner.py")),
                    ),
                ),
                gateReply(WorkstationLlmAction.FinalAnswer("已完成")),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { FakeShellGateway { command -> if (command == "python3 task_runner.py") 0 else 1 } },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 305L },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onAuditEvent(eventType: String, detail: String) {
                    audits += eventType to detail
                }
            },
        )

        orchestrator.startTask("修复 app.py")

        val review = orchestrator.state() as AgentRunState.PendingFinalReview
        assertTrue(
            llm.seenUserMessages.any {
                "VERIFICATION_REQUIRED:" in it && "rejection=1/2" in it && "verificationState=NONE" in it
            },
        )
        assertTrue(audits.any { it.first == "WORKSTATION_VERIFICATION_GATE_REJECTED" })
        assertNull(review.verificationNote)
        assertTrue(audits.any { it.first == "WORKSTATION_CIRCUIT_BREAKER" })
    }

    @Test
    fun l0ReadOnlyVerificationCommandRecordsPassNoteAndAllowsFinal(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 --version"
        val plan = WorkstationProjectPlan(
            planId = "plan-l0-verification",
            title = "Fix app.py",
            projectDir = "demo",
            summary = "Patch then L0 verification command",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(PlanTodoItem("1", "Patch app.py", PlanTodoStatus.IN_PROGRESS)),
        )
        val llm = ScriptedGateLlmClient(
            listOf(
                gateReply(WorkstationLlmAction.PlanProposal(plan)),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 1", "new_text" to "return 42"),
                        ),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to verificationCommand)),
                    ),
                ),
                gateReply(WorkstationLlmAction.FinalAnswer("已完成")),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { FakeShellGateway { command -> if (command == verificationCommand) 0 else 1 } },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 306L },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onAuditEvent(eventType: String, detail: String) {
                    audits += eventType to detail
                }
            },
        )

        orchestrator.startTask("修复 app.py")

        val review = orchestrator.state() as AgentRunState.PendingFinalReview
        assertEquals("${verificationCommand.take(64)} → PASS", review.verificationNote)
        assertTrue(
            audits.any {
                it.first == "WORKSTATION_VERIFICATION_RESULT" && "status=PASS" in it.second &&
                    verificationCommand in it.second
            },
        )
        assertTrue(audits.any { it.first == "WORKSTATION_COMMAND_RUN" && "tier=L0_READ_ONLY" in it.second })
    }

    @Test
    fun blockedUnverifiedExitKeepsTodoInProgressAndSkipsTaskSuccessLesson(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 -m py_compile app.py"
        val plan = WorkstationProjectPlan(
            planId = "plan-lesson-blocked",
            title = "Fix app.py",
            projectDir = "demo",
            summary = "Patch then verify",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(
                PlanTodoItem("1", "Patch app.py", PlanTodoStatus.IN_PROGRESS),
                PlanTodoItem("2", "Run verification", PlanTodoStatus.PENDING),
            ),
        )
        val llm = ScriptedGateLlmClient(
            listOf(
                gateReply(WorkstationLlmAction.PlanProposal(plan)),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 1", "new_text" to "return 42"),
                        ),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to verificationCommand)),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.FinalAnswer(
                        summary = "已修改 app.py，但验证失败且受阻",
                        verificationNote = "py_compile FAIL",
                        status = FinalAnswerStatus.BLOCKED,
                    ),
                ),
            ),
        )
        val observations = mutableListOf<LessonObservation>()
        val planCards = mutableListOf<WorkstationPlanCardPayload>()
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { FakeShellGateway { 1 } },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 307L },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onPlanStateChanged(runId: String, chatSessionId: String?, payload: WorkstationPlanCardPayload) {
                    planCards += payload
                }
            },
            onLessonObservation = { observations += it },
        )

        orchestrator.startTask("修复 app.py 并验证")

        val review = orchestrator.state() as AgentRunState.PendingFinalReview
        assertEquals(0, observations.count { it.source == LessonSource.TASK_SUCCESS })
        val todos = requireNotNull(review.plan).todos
        assertEquals(PlanTodoStatus.IN_PROGRESS, todos[0].status)
        assertEquals(PlanTodoStatus.PENDING, todos[1].status)
        val cardTodos = requireNotNull(planCards.last().plan).todos
        assertEquals(PlanTodoStatus.IN_PROGRESS, cardTodos[0].status)
        assertEquals(PlanTodoStatus.PENDING, cardTodos[1].status)
        assertEquals(PlanCardPhase.PENDING_REVIEW, planCards.last().phase)
    }

    @Test
    fun capDowngradedUnverifiedExitKeepsTodoInProgressAndSkipsTaskSuccessLesson(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 -m py_compile app.py"
        val plan = WorkstationProjectPlan(
            planId = "plan-lesson-cap",
            title = "Fix app.py",
            projectDir = "demo",
            summary = "Patch then never verify",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(
                PlanTodoItem("1", "Patch app.py", PlanTodoStatus.IN_PROGRESS),
                PlanTodoItem("2", "Run verification", PlanTodoStatus.PENDING),
            ),
        )
        val llm = ScriptedGateLlmClient(
            listOf(
                gateReply(WorkstationLlmAction.PlanProposal(plan)),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 1", "new_text" to "return 42"),
                        ),
                    ),
                ),
                gateReply(WorkstationLlmAction.FinalAnswer("完成，已验证")),
                gateReply(WorkstationLlmAction.FinalAnswer("完成，验证通过")),
                gateReply(WorkstationLlmAction.FinalAnswer("全部完成")),
            ),
        )
        val observations = mutableListOf<LessonObservation>()
        val planCards = mutableListOf<WorkstationPlanCardPayload>()
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { FakeShellGateway { 1 } },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 308L },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onPlanStateChanged(runId: String, chatSessionId: String?, payload: WorkstationPlanCardPayload) {
                    planCards += payload
                }
            },
            onLessonObservation = { observations += it },
        )

        orchestrator.startTask("修复 app.py")

        val review = orchestrator.state() as AgentRunState.PendingFinalReview
        assertTrue("verificationGateBypassedAfterCap=true" in requireNotNull(review.verificationNote))
        assertEquals(0, observations.count { it.source == LessonSource.TASK_SUCCESS })
        val todos = requireNotNull(review.plan).todos
        assertEquals(PlanTodoStatus.IN_PROGRESS, todos[0].status)
        assertEquals(PlanTodoStatus.PENDING, todos[1].status)
        val cardTodos = requireNotNull(planCards.last().plan).todos
        assertEquals(PlanTodoStatus.IN_PROGRESS, cardTodos[0].status)
        assertEquals(PlanTodoStatus.PENDING, cardTodos[1].status)
        assertEquals(PlanCardPhase.PENDING_REVIEW, planCards.last().phase)
    }

    @Test
    fun noSnapshotCommandChangeUnverifiedExitUsesCommandDiffCopy(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 -m py_compile app.py"
        val plan = WorkstationProjectPlan(
            planId = "plan-command-copy",
            title = "Fix app.py via script",
            projectDir = "demo",
            summary = "Run helper script that edits app.py",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(PlanTodoItem("1", "Run helper script", PlanTodoStatus.IN_PROGRESS)),
        )
        val llm = ScriptedGateLlmClient(
            listOf(
                gateReply(WorkstationLlmAction.PlanProposal(plan)),
                gateReply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to "python3 task_runner.py")),
                    ),
                ),
                gateReply(
                    WorkstationLlmAction.FinalAnswer(
                        summary = "脚本已修改工作区但验证受阻",
                        verificationNote = "blocked",
                        status = FinalAnswerStatus.BLOCKED,
                    ),
                ),
            ),
        )
        val planCards = mutableListOf<WorkstationPlanCardPayload>()
        val gateway = FakeShellGateway { command ->
            if (command == "python3 task_runner.py") {
                File(workspace, "app.py").writeText("def val():\n    return 42\n", StandardCharsets.UTF_8)
                0
            } else {
                1
            }
        }
        val orchestrator = WorkstationAgentOrchestrator(
            workspaceRoot = workspace,
            policyGate = WorkstationPolicyGate(workspace),
            snapshotManager = WorkstationSnapshotManager(filesDir),
            llmClientProvider = { llm },
            gatewayProvider = { gateway },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = inlineExecutor,
            emergencyStopBus = EmergencyStopBus { 309L },
            callbacks = object : WorkstationOrchestratorCallbacks {
                override fun onPlanStateChanged(runId: String, chatSessionId: String?, payload: WorkstationPlanCardPayload) {
                    planCards += payload
                }
            },
        )

        orchestrator.startTask("修复 app.py")

        val review = orchestrator.state() as AgentRunState.PendingFinalReview
        assertTrue(review.diffs.isEmpty())
        val payload = planCards.last()
        assertEquals(PlanCardPhase.PENDING_REVIEW, payload.phase)
        assertTrue("UNVERIFIED" in payload.statusLine)
        assertFalse("共变更 0 个文件" in payload.statusLine)
        assertTrue("工作区存在命令变更（无快照 diff）" in payload.statusLine)
    }

    private fun gateReply(action: WorkstationLlmAction): WorkstationLlmReply =
        WorkstationLlmReply(action, TokenUsage(promptTokens = 30, completionTokens = 12))

    private class ScriptedGateLlmClient(replies: List<WorkstationLlmReply>) : WorkstationLlmClient {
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

    private class ThrowingGateLlmClient(replies: List<WorkstationLlmReply>) : WorkstationLlmClient {
        private val queue = ArrayDeque(replies)
        val seenUserMessages = mutableListOf<String>()

        override fun complete(
            taskId: String,
            messages: List<WorkstationLlmMessage>,
            deadlineNanos: Long,
            cancelHandle: AtomicReference<(() -> Unit)?>,
        ): WorkstationLlmReply {
            messages.lastOrNull { it.role == "user" }?.let { seenUserMessages.add(it.content) }
            if (queue.isEmpty()) throw IllegalStateException("synthetic llm failure")
            return queue.removeFirst()
        }
    }

    private class FakeShellGateway(
        private val onCommand: (String) -> Int,
    ) : TerminalEngineGateway {
        override fun spawnSession(config: TerminalSessionConfig): TerminalSessionHandle {
            val command = config.args.lastOrNull().orEmpty()
            val exitCode = onCommand(command)
            return object : TerminalSessionHandle {
                override val sessionId: String = "fake-shell"
                override fun writeInput(data: ByteArray): Long = data.size.toLong()
                override fun resize(cols: Int, rows: Int) = Unit
                override fun tryWait(): TerminalExitStatus = TerminalExitStatus(exitCode, null, exitCode == 0)
                override fun plainTextSnapshot(maxLines: Int): String = "ok"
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
