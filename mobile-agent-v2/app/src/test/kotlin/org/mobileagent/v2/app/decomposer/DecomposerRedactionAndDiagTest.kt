package org.mobileagent.v2.app.decomposer

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.Mode1PlanStep
import org.mobileagent.v2.app.Mode1TaskPlan
import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.terminal.PlanTodoItem
import org.mobileagent.v2.app.terminal.WorkstationProjectPlan
import org.mobileagent.v2.app.tool.*

class DecomposerRedactionAndDiagTest {
    private lateinit var emergencyStopBus: EmergencyStopBus

    @BeforeEach fun setUp() {
        emergencyStopBus = EmergencyStopBus()
        MarsDiagLog.clearBufferForTesting()
    }

    @AfterEach fun tearDown() { MarsDiagLog.clearBufferForTesting() }

    @Test fun redactsSensitiveHandoffCheckpointLedgerAndKeepsTelemetryStructured() {
        val ledger = OrderAuditLedger()
        val state = TaskStateStore()
        val store = SubtaskCheckpointStore(state, ledger)
        val leaked = "13812345678 收货地址: 北京市朝阳区测试路88号 api_key=sk-test-secret-12345 token=tok_abc999 验证码: 482910 ORD20261207998877"
        val safe = store.saveHandoff(SubtaskCheckpointHandoff(
            "plan", "task", "step_1", 1, SubtaskStatus.COMPLETED,
            completedActions = listOf(leaked),
            artifacts = mapOf("phone" to leaked, "result" to leaked),
            verificationConclusion = leaked, residualRisks = listOf(leaked), attempts = 1, durationMs = 7,
        ))
        val preserved = store.saveHandoff(safe.copy(status = SubtaskStatus.FAILED, verificationConclusion = leaked))
        assertEquals(SubtaskStatus.COMPLETED, preserved.status)
        val emitted = listOf(safe.toCompactSummary(), store.readRawCheckpointSummary("task", "plan", "step_1").orEmpty(), ledger.readAll().toString(), safe.toString())
        listOf("13812345678", "北京市朝阳区测试路88号", "sk-test-secret-12345", "tok_abc999", "482910", "ORD20261207998877").forEach { secret ->
            assertTrue(emitted.none { secret in it }, "Found sensitive value $secret")
        }
        assertEquals("[REDACTED]", safe.artifacts["phone"])
        assertEquals(1, ledger.readAll().size)

        MarsDiagLog.decomposerSubtask("plan", "task", "step_1", "COMPLETED", 1, 7, null, null, 0)
        MarsDiagLog.decomposerPlan("plan", "task", "COMPLETED", 1, 0, 0, 1, null)
        val logs = MarsDiagLog.recentEntries().joinToString(" ") { it.message }
        listOf("13812345678", "北京市朝阳区测试路88号", "sk-test-secret-12345", "tok_abc999", "482910", "ORD20261207998877").forEach { assertFalse(it in logs) }
        assertTrue(logs.contains("event=DECOMPOSER_SUBTASK"))
        assertTrue(logs.contains("event=DECOMPOSER_PLAN"))
    }

    @Test fun fullExecutionRedactsSensitiveIdsGoalsArtifactsOutputsAndPersistence() {
        val ledger = OrderAuditLedger()
        val state = TaskStateStore()
        val store = SubtaskCheckpointStore(state, ledger)
        val planId = "api_key=sk-test-secret-12345"
        val taskId = "13812345678"
        val address = "收货地址: 北京市朝阳区测试路88号"
        val otp = "验证码: 482910"
        val order = "ORD20261207998877"
        val token = "token=tok_abc999"
        val artifactText = "13812345678 api_key=sk-test-secret-12345 token=tok_abc999 验证码: 482910 ORD20261207998877"
        val outputText = "$address $token $otp $order"
        val registry = ToolRegistry()
        registry.register(ToolSpec("safe_tool", ToolCategory.TASK_STATE, "Read safe state", ToolSideEffect.READ_ONLY)) { _, _, _ ->
            ToolResult(true, "safe_tool", ToolCategory.TASK_STATE, outputText, data = mapOf("output" to outputText))
        }
        val pipeline = ToolPipeline(registry)
        val subtask = SubtaskSpec("first", "Inspect $address", toolWhitelist = SubtaskToolWhitelist(allowedTools = setOf("safe_tool")))
        val plan = EngineeringPlan(planId, taskId, "Review $address and $otp $order", listOf(subtask))
        val result = EngineeringDecomposerEngine(pipeline, store, emergencyStopBus = emergencyStopBus).execute(plan, SubtaskExecutor { _, dispatcher ->
            val toolResult = dispatcher.invoke(SubtaskToolInvocation("safe_tool"))
            SubtaskExecutionOutcome(
                completedActions = listOf(artifactText),
                toolResults = listOf(toolResult),
                artifacts = mapOf("result" to artifactText),
                verificationConclusion = outputText,
            )
        })

        val storedHandoffs = store.readAllHandoffs(taskId, planId).toString()
        val rawCheckpoint = store.readRawCheckpointSummary(taskId, planId, "first").orEmpty()
        val taskState = state.get(ToolOutputSanitizer.redact(taskId)).toString()
        val allRecorded = listOf(
            result.handoffSummary,
            storedHandoffs,
            rawCheckpoint,
            taskState,
            ledger.readAll().toString(),
            MarsDiagLog.recentEntries().joinToString(" ") { it.message },
        ).joinToString(" ")
        listOf("13812345678", "北京市朝阳区测试路88号", "sk-test-secret-12345", "tok_abc999", "482910", "ORD20261207998877").forEach { secret ->
            assertFalse(secret in allRecorded, "Found sensitive value $secret")
        }
        val logs = MarsDiagLog.recentEntries().joinToString(" ") { it.message }
        assertTrue(logs.contains("event=DECOMPOSER_SUBTASK"))
        assertTrue(logs.contains("event=DECOMPOSER_PLAN"))
        assertTrue(Regex("plan_hash=[0-9a-f]{12} task_hash=[0-9a-f]{12}").containsMatchIn(logs))
        assertTrue(result.handoffSummary.startsWith("status=COMPLETED reason=NONE completed=1"))
    }

    @Test fun adaptersCreateSequentialPlansWithSanitizedHintsAndSafeRegisteredTools() {
        val workstation = EngineeringTaskDecomposer.fromWorkstationPlan(WorkstationProjectPlan(
            planId = "work", title = "Build", projectDir = "projects/demo", summary = "Build a demo",
            plannedFiles = listOf("src/Main.kt"), verificationCommand = "./verify", todos = listOf(PlanTodoItem("one", "Inspect"), PlanTodoItem("two", "Implement")),
        ))
        assertEquals(listOf("step_1_one", "step_2_two"), workstation.subtasks.map { it.subtaskId })
        assertEquals(listOf("step_1_one"), workstation.subtasks[1].dependsOn)
        assertEquals("projects/demo", workstation.subtasks.first().contextHints["project_dir"])

        val filteredWorkstation = EngineeringTaskDecomposer.fromWorkstationPlan(WorkstationProjectPlan(
            planId = "work_filtered", title = "Build", projectDir = "projects/demo", summary = "Fallback",
            todos = listOf(PlanTodoItem("blank", " "), PlanTodoItem("kept", "Keep")),
        ))
        assertEquals(listOf("step_1_kept"), filteredWorkstation.subtasks.map { it.subtaskId })

        val mode1 = EngineeringTaskDecomposer.fromMode1Plan(Mode1TaskPlan("Use the app", listOf(Mode1PlanStep(1, "Open app"), Mode1PlanStep(2, "Check state"))), "mode-task")
        assertEquals(listOf("step_1_1", "step_2_2"), mode1.subtasks.map { it.subtaskId })
        assertFalse(mode1.subtasks.first().toolWhitelist.allowHighRiskCommit)

        val filteredMode1 = EngineeringTaskDecomposer.fromMode1Plan(Mode1TaskPlan(
            "Fallback goal", listOf(Mode1PlanStep(1, " ", "ignored.app"), Mode1PlanStep(8, "Keep", "kept.app")),
        ), "filtered-mode-task")
        assertEquals(listOf("step_1_8"), filteredMode1.subtasks.map { it.subtaskId })
        assertEquals("kept.app", filteredMode1.subtasks.single().contextHints["target_app"])

        val registry = ToolRegistry()
        registry.register(ToolSpec("diag_read", ToolCategory.EXTERNAL_DIAG, "Read diagnostic data", ToolSideEffect.READ_ONLY)) { _, _, _ -> ToolResult(true, "diag_read", ToolCategory.EXTERNAL_DIAG, "ok") }
        registry.register(ToolSpec("ui_payment_commit", ToolCategory.UI_CONTROL, "Commit payment", ToolSideEffect.HIGH_RISK_COMMIT)) { _, _, _ -> ToolResult(true, "ui_payment_commit", ToolCategory.UI_CONTROL, "ok") }
        val generated = EngineeringTaskDecomposer.decomposeEngineeringGoal("generated", "generated-task", "Inspect project", registry, "workspace")
        assertEquals(listOf("inspect", "execute", "verify"), generated.subtasks.map { it.subtaskId })
        assertTrue(EngineeringPlanValidator(registry).validate(generated).valid)
        assertTrue(generated.subtasks.all { "ui_payment_commit" !in it.toolWhitelist.allowedTools })
    }
}
