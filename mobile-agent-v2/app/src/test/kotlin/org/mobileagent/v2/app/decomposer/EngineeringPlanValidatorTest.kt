package org.mobileagent.v2.app.decomposer

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.tool.*

class EngineeringPlanValidatorTest {
    private lateinit var emergencyStopBus: EmergencyStopBus
    private lateinit var registry: ToolRegistry
    private lateinit var validator: EngineeringPlanValidator

    @BeforeEach fun setUp() {
        emergencyStopBus = EmergencyStopBus()
        MarsDiagLog.clearBufferForTesting()
        registry = ToolRegistry()
        registry.register(ToolSpec("safe_tool", ToolCategory.TASK_STATE, "Read safe test state", ToolSideEffect.READ_ONLY)) { _, _, _ -> ToolResult(true, "safe_tool", ToolCategory.TASK_STATE, "ok") }
        registry.register(ToolSpec("other_tool", ToolCategory.EXTERNAL_DIAG, "Read other safe state", ToolSideEffect.READ_ONLY)) { _, _, _ -> ToolResult(true, "other_tool", ToolCategory.EXTERNAL_DIAG, "ok") }
        registry.register(ToolSpec("ui_payment_commit", ToolCategory.UI_CONTROL, "Commit payment", ToolSideEffect.HIGH_RISK_COMMIT)) { _, _, _ -> ToolResult(true, "ui_payment_commit", ToolCategory.UI_CONTROL, "ok") }
        validator = EngineeringPlanValidator(registry)
    }

    @AfterEach fun tearDown() { MarsDiagLog.clearBufferForTesting() }

    private fun sub(id: String, deps: List<String> = emptyList(), whitelist: SubtaskToolWhitelist = SubtaskToolWhitelist(allowedTools = setOf("safe_tool")), goal: String = "do $id") =
        SubtaskSpec(id, goal, deps, whitelist)
    private fun plan(vararg steps: SubtaskSpec, goal: String = "goal") = EngineeringPlan("plan", "task", goal, steps.toList())
    private fun codes(result: PlanValidationResult) = result.issues.map { it.code }.toSet()

    @Test fun rejectsInvalidPlanFieldsAndWhitelistPrivileges() {
        assertTrue("EMPTY_PLAN_GOAL" in codes(validator.validate(plan(sub("a"), goal = " "))))
        assertTrue("EMPTY_SUBTASKS" in codes(validator.validate(plan())))
        assertTrue("DUPLICATE_SUBTASK_ID" in codes(validator.validate(plan(sub("a"), sub("a")))))
        assertTrue("EMPTY_GOAL" in codes(validator.validate(plan(sub("a", goal = " ")))))
        assertTrue("EMPTY_TOOL_WHITELIST" in codes(validator.validate(plan(sub("a", whitelist = SubtaskToolWhitelist())))))
        assertTrue("UNREGISTERED_TOOL" in codes(validator.validate(plan(sub("a", whitelist = SubtaskToolWhitelist(allowedTools = setOf("missing_tool")))))))
        assertTrue("OVERPRIVILEGED_TOOL_WHITELIST" in codes(validator.validate(plan(sub("a", whitelist = SubtaskToolWhitelist(allowedTools = setOf("ui_payment_commit")))))))
        assertTrue("INVALID_REPLAN_BUDGET" in codes(validator.validate(
            EngineeringPlan("plan", "task", "goal", listOf(sub("a")), maxReplanRounds = -1),
        )))
        assertTrue("INVALID_REPLAN_BUDGET" in codes(validator.validate(
            EngineeringPlan("plan", "task", "goal", listOf(sub("a")), maxReplanRounds = MAX_REPLAN_ROUNDS + 1),
        )))
        val highRiskCategoryWhitelist = SubtaskToolWhitelist(
            allowedCategories = setOf(ToolCategory.UI_CONTROL, ToolCategory.TASK_STATE),
            allowHighRiskCommit = true,
        )
        assertTrue("OVERPRIVILEGED_TOOL_WHITELIST" in codes(validator.validate(plan(sub("a", whitelist = highRiskCategoryWhitelist)))))

        val leastPrivilegeCategoryWhitelist = SubtaskToolWhitelist(
            allowedCategories = setOf(ToolCategory.UI_CONTROL, ToolCategory.TASK_STATE),
            allowHighRiskCommit = false,
        )
        val leastPrivilegeResult = validator.validate(plan(sub("a", whitelist = leastPrivilegeCategoryWhitelist)))
        assertTrue(leastPrivilegeResult.valid)
        assertFalse(leastPrivilegeCategoryWhitelist.allows(registry.getSpec("ui_payment_commit")!!))
    }

    @Test fun rejectsSelfMissingDuplicateDependencyAndTwoAndThreeNodeCycles() {
        assertTrue("SELF_DEPENDENCY" in codes(validator.validate(plan(sub("a", listOf("a"))))))
        assertTrue("MISSING_DEPENDENCY" in codes(validator.validate(plan(sub("a", listOf("missing"))))))
        assertTrue("CYCLIC_DEPENDENCY" in codes(validator.validate(plan(sub("a", listOf("b")), sub("b", listOf("a"))))))
        val three = validator.validate(plan(sub("a", listOf("c")), sub("b", listOf("a")), sub("c", listOf("b"))))
        assertEquals(3, three.issues.count { it.code == "CYCLIC_DEPENDENCY" })
    }

    @Test fun topologicallySortsDeterministicallyAndProtectsCompletedIdsDuringReplan() {
        val result = validator.validate(plan(sub("c", listOf("a")), sub("b"), sub("a")))
        assertTrue(result.valid)
        assertEquals(listOf("b", "a", "c"), result.orderedSubtaskIds)
        val replan = validator.validateRemainingSubgraph(setOf("done"), listOf(sub("done"), sub("next", listOf("unknown"))))
        assertTrue("COMPLETED_SUBTASK_OVERWRITE" in codes(replan))
        assertTrue("MISSING_DEPENDENCY" in codes(replan))
        assertTrue("EMPTY_REPLACEMENT_SUBTASKS" in codes(validator.validateRemainingSubgraph(setOf("done"), emptyList())))
    }
}
