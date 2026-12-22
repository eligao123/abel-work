package org.mobileagent.v2.app.decomposer

import org.mobileagent.v2.app.Mode1TaskPlan
import org.mobileagent.v2.app.Mode1PlanStep
import org.mobileagent.v2.app.terminal.PlanTodoItem
import org.mobileagent.v2.app.terminal.WorkstationProjectPlan
import org.mobileagent.v2.app.tool.ToolRegistry
import org.mobileagent.v2.app.tool.ToolSideEffect
import org.mobileagent.v2.app.tool.ToolCategory
import org.mobileagent.v2.app.tool.ToolSpec
import org.mobileagent.v2.app.tool.ToolOutputSanitizer

object EngineeringTaskDecomposer {
    fun fromSpecs(
        planId: String, taskId: String, goal: String, subtasks: List<SubtaskSpec>,
        maxReplanRounds: Int = DEFAULT_MAX_REPLAN_ROUNDS, maxTotalToolCalls: Int = 32,
    ): EngineeringPlan = EngineeringPlan(planId, taskId, goal, subtasks, maxReplanRounds, maxTotalToolCalls)

    fun fromWorkstationPlan(
        plan: WorkstationProjectPlan, taskId: String = plan.planId,
        defaultWhitelist: SubtaskToolWhitelist = SubtaskToolWhitelist(allowedCategories = setOf(ToolCategory.EXTERNAL_DIAG, ToolCategory.TASK_STATE)),
        maxAttemptsPerStep: Int = 2,
    ): EngineeringPlan {
        val validTodos = plan.todos.filter { it.title.isNotBlank() }
            .ifEmpty { listOf(PlanTodoItem("1", plan.summary.ifBlank { plan.title })) }
        val specs = validTodos.mapIndexed { index, todo ->
            val goal = todo.title
            val id = "step_${index + 1}_${safeId(todo.id)}"
            val hints = buildMap {
                put("project_dir", cleanHint(plan.projectDir))
                if (plan.plannedFiles.isNotEmpty()) put("planned_files", cleanHint(plan.plannedFiles.joinToString(", ")))
                plan.verificationCommand?.let { put("verification_command", cleanHint(it)) }
            }
            SubtaskSpec(id, ToolOutputSanitizer.redact(goal), if (index == 0) emptyList() else listOf("step_${index}_${safeId(validTodos[index - 1].id)}"),
                defaultWhitelist, maxAttempts = maxAttemptsPerStep, contextHints = hints)
        }
        return EngineeringPlan(plan.planId, taskId, ToolOutputSanitizer.redact(plan.summary.ifBlank { plan.title }), specs)
    }

    fun fromMode1Plan(plan: Mode1TaskPlan, taskId: String, planId: String = "mode1_$taskId", maxAttemptsPerStep: Int = 2): EngineeringPlan {
        val validSteps = plan.steps.filter { it.title.isNotBlank() }
            .ifEmpty { listOf(Mode1PlanStep(1, plan.understoodGoal)) }
        val whitelist = SubtaskToolWhitelist(allowedCategories = setOf(ToolCategory.PERCEPTION_QUERY, ToolCategory.UI_CONTROL, ToolCategory.TASK_STATE))
        val specs = validSteps.mapIndexed { index, step ->
            val id = "step_${index + 1}_${safeId(step.index.toString())}"
            val parent = if (index == 0) emptyList() else listOf("step_${index}_${safeId(validSteps[index - 1].index.toString())}")
            val hints = step.targetApp?.let { mapOf("target_app" to cleanHint(it)) }.orEmpty()
            SubtaskSpec(id, ToolOutputSanitizer.redact(step.title), parent, whitelist, maxAttempts = maxAttemptsPerStep, contextHints = hints)
        }
        return EngineeringPlan(planId, taskId, ToolOutputSanitizer.redact(plan.understoodGoal), specs)
    }

    fun decomposeEngineeringGoal(planId: String, taskId: String, goal: String, registry: ToolRegistry, workspacePath: String = "."): EngineeringPlan {
        val safe = registry.listSpecs().filter(::safeTool)
        val readOnly = safe.filter { it.sideEffect == ToolSideEffect.READ_ONLY }
        val preferredInspectNames = setOf("workspace_query_files", "diag_collect_logs")
        val preferredInspect = readOnly.filter { it.name in preferredInspectNames }
        val inspect = preferredInspect.ifEmpty { choose(readOnly, setOf(ToolCategory.EXTERNAL_DIAG, ToolCategory.PERCEPTION_QUERY)) }
        val execute = choose(safe, setOf(ToolCategory.UI_CONTROL, ToolCategory.EXTERNAL_DIAG, ToolCategory.PERCEPTION_QUERY, ToolCategory.TASK_STATE))
        val verify = choose(safe, setOf(ToolCategory.TASK_STATE, ToolCategory.EXTERNAL_DIAG))
        val inspection = inspect.ifEmpty { readOnly }.ifEmpty { safe }
        val execution = execute.ifEmpty { inspection }
        val verification = verify.ifEmpty { inspection }
        val steps = listOf(
            SubtaskSpec("inspect", "Inspect the workspace and gather relevant context for the requested goal", toolWhitelist = whitelist(inspection), contextHints = mapOf("workspace_path" to cleanHint(workspacePath))),
            SubtaskSpec("execute", ToolOutputSanitizer.redact(goal), dependsOn = listOf("inspect"), toolWhitelist = whitelist(execution), contextHints = mapOf("workspace_path" to cleanHint(workspacePath))),
            SubtaskSpec("verify", "Verify the completed work and record a concise checkpoint", dependsOn = listOf("execute"), toolWhitelist = whitelist(verification)),
        )
        return EngineeringPlan(planId, taskId, ToolOutputSanitizer.redact(goal), steps)
    }

    private fun safeTool(spec: ToolSpec): Boolean = !spec.requiresApproval && spec.sideEffect != ToolSideEffect.HIGH_RISK_COMMIT
    private fun choose(specs: List<ToolSpec>, categories: Set<ToolCategory>): List<ToolSpec> = specs.filter { it.category in categories }
    private fun whitelist(specs: List<ToolSpec>) = SubtaskToolWhitelist(allowedTools = specs.mapTo(linkedSetOf()) { it.name })
    private fun cleanHint(value: String): String = ToolOutputSanitizer.redact(value).take(240)
    private fun safeId(value: String): String = value.lowercase().replace(Regex("[^a-z0-9_.-]+"), "_").trim('_', '.', '-').take(48).ifBlank { "task" }
}
