package org.mobileagent.v2.app.decomposer

import org.mobileagent.v2.app.tool.ToolRegistry
import org.mobileagent.v2.app.tool.ToolSideEffect
import java.util.PriorityQueue

class EngineeringPlanValidator(private val registry: ToolRegistry) {
    fun validate(plan: EngineeringPlan, allowHighRiskTools: Boolean = false): PlanValidationResult {
        val issues = mutableListOf<PlanValidationIssue>()
        fun issue(code: String, id: String? = null, message: String = code) { issues += PlanValidationIssue(code, id, message) }
        if (plan.planId.isBlank()) issue("EMPTY_PLAN_ID")
        if (plan.taskId.isBlank()) issue("EMPTY_TASK_ID")
        if (plan.goal.isBlank()) issue("EMPTY_PLAN_GOAL")
        if (plan.subtasks.isEmpty()) issue("EMPTY_SUBTASKS")
        if (plan.maxReplanRounds !in 0..MAX_REPLAN_ROUNDS) issue("INVALID_REPLAN_BUDGET")
        if (plan.maxTotalToolCalls < 1) issue("INVALID_TOOL_BUDGET")
        validateSubtasks(plan.subtasks, allowHighRiskTools, issues)
        val sorted = topologicalOrder(plan.subtasks, plan.subtasks.mapTo(linkedSetOf()) { it.subtaskId }, issues)
        return PlanValidationResult(issues.isEmpty(), sorted, issues)
    }

    fun validateRemainingSubgraph(
        completedSubtaskIds: Set<String>, replacementSubtasks: List<SubtaskSpec>, allowHighRiskTools: Boolean = false,
    ): PlanValidationResult {
        val issues = mutableListOf<PlanValidationIssue>()
        if (replacementSubtasks.isEmpty()) issues += PlanValidationIssue("EMPTY_REPLACEMENT_SUBTASKS", null, "Replacement subtask list is empty")
        replacementSubtasks.filter { it.subtaskId in completedSubtaskIds }.forEach {
            issues += PlanValidationIssue("COMPLETED_SUBTASK_OVERWRITE", it.subtaskId, "Replacement overwrites a completed subtask")
        }
        validateSubtasks(replacementSubtasks, allowHighRiskTools, issues)
        val validIds = replacementSubtasks.mapTo(linkedSetOf()) { it.subtaskId }
        val ordered = topologicalOrder(replacementSubtasks, validIds, issues, completedSubtaskIds)
        return PlanValidationResult(issues.isEmpty(), ordered, issues)
    }

    private fun validateSubtasks(subtasks: List<SubtaskSpec>, allowHighRiskTools: Boolean, issues: MutableList<PlanValidationIssue>) {
        val idPattern = Regex("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$")
        val ids = mutableSetOf<String>()
        subtasks.forEach { step ->
            if (!idPattern.matches(step.subtaskId)) issues += PlanValidationIssue("INVALID_SUBTASK_ID", step.subtaskId, "Invalid subtask identifier")
            if (!ids.add(step.subtaskId)) issues += PlanValidationIssue("DUPLICATE_SUBTASK_ID", step.subtaskId, "Subtask identifier is duplicated")
            if (step.goal.isBlank()) issues += PlanValidationIssue("EMPTY_GOAL", step.subtaskId, "Subtask goal is empty")
            if (step.maxAttempts !in 1..10) issues += PlanValidationIssue("INVALID_MAX_ATTEMPTS", step.subtaskId, "Attempt count must be between 1 and 10")
            if (step.timeoutMs <= 0L) issues += PlanValidationIssue("INVALID_TIMEOUT", step.subtaskId, "Timeout must be positive")
            val whitelist = step.toolWhitelist
            if (whitelist.isEmpty()) issues += PlanValidationIssue("EMPTY_TOOL_WHITELIST", step.subtaskId, "Tool whitelist is empty")
            if (whitelist.allowHighRiskCommit && !allowHighRiskTools) {
                issues += PlanValidationIssue("OVERPRIVILEGED_TOOL_WHITELIST", step.subtaskId, "High risk tools are disabled")
            }
            whitelist.allowedTools.forEach { name ->
                val spec = registry.getSpec(name)
                if (spec == null) issues += PlanValidationIssue("UNREGISTERED_TOOL", step.subtaskId, "Whitelisted tool is not registered")
                else if ((spec.requiresApproval || spec.sideEffect == ToolSideEffect.HIGH_RISK_COMMIT) && !(whitelist.allowHighRiskCommit && allowHighRiskTools)) {
                    issues += PlanValidationIssue("OVERPRIVILEGED_TOOL_WHITELIST", step.subtaskId, "Explicit tool requires high risk permission")
                }
            }
            if (registry.listSpecs().none(whitelist::allows)) issues += PlanValidationIssue("EMPTY_RESOLVED_TOOLS", step.subtaskId, "Whitelist resolves to no registered tools")
        }
    }

    private fun topologicalOrder(
        subtasks: List<SubtaskSpec>, validIds: Set<String>, issues: MutableList<PlanValidationIssue>,
        satisfiedIds: Set<String> = emptySet(),
    ): List<String> {
        val indexById = subtasks.mapIndexed { index, step -> step.subtaskId to index }.toMap()
        val indegree = IntArray(subtasks.size)
        val outgoing = Array(subtasks.size) { mutableListOf<Int>() }
        subtasks.forEachIndexed { index, step ->
            step.dependsOn.distinct().forEach { dependency ->
                when {
                    dependency == step.subtaskId -> issues += PlanValidationIssue("SELF_DEPENDENCY", step.subtaskId, "Subtask depends on itself")
                    dependency in satisfiedIds -> Unit
                    dependency !in validIds -> issues += PlanValidationIssue("MISSING_DEPENDENCY", step.subtaskId, "Dependency is missing")
                    else -> indexById[dependency]?.let { parent -> indegree[index]++; outgoing[parent] += index }
                }
            }
        }
        val ready = PriorityQueue<Int>()
        indegree.indices.filterTo(ready) { indegree[it] == 0 }
        val ordered = mutableListOf<String>()
        while (ready.isNotEmpty()) {
            val current = ready.remove()
            ordered += subtasks[current].subtaskId
            outgoing[current].forEach { next -> if (--indegree[next] == 0) ready += next }
        }
        if (ordered.size < subtasks.size) {
            val remaining = subtasks.indices.filter { indegree[it] > 0 }.toSet()
            val participants = remaining.filterTo(linkedSetOf()) { start ->
                val visited = mutableSetOf<Int>()
                fun reachesStart(current: Int): Boolean {
                    if (!visited.add(current)) return false
                    return outgoing[current].any { next -> next == start || (next in remaining && reachesStart(next)) }
                }
                reachesStart(start)
            }
            participants.sorted().forEach { index ->
                issues += PlanValidationIssue("CYCLIC_DEPENDENCY", subtasks[index].subtaskId, "Subtask participates in a dependency cycle")
            }
        }
        return ordered
    }
}
