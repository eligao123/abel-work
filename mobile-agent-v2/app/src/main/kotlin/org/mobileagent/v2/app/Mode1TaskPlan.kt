package org.mobileagent.v2.app

import org.mobileagent.v2.app.fastbrain.PurchasePreparation


enum class Mode1PlanStepStatus {
    PENDING,
    IN_PROGRESS,
    DONE,
    SKIPPED,
}

data class Mode1PlanStep(
    val index: Int,
    val title: String,
    val targetApp: String? = null,
    val status: Mode1PlanStepStatus = Mode1PlanStepStatus.PENDING,
    val note: String? = null,
)

data class Mode1TaskPlan(
    val understoodGoal: String,
    val steps: List<Mode1PlanStep>,
    val clarificationQuestion: String? = null,
    val clarificationOptions: List<String> = emptyList(),
) {
    fun activateFirstPending(): Mode1TaskPlan {
        if (steps.any { it.status == Mode1PlanStepStatus.IN_PROGRESS }) return this
        val firstPending = steps.indexOfFirst { it.status == Mode1PlanStepStatus.PENDING }
        if (firstPending < 0) return this
        return copy(
            steps = steps.mapIndexed { idx, step ->
                if (idx == firstPending) step.copy(status = Mode1PlanStepStatus.IN_PROGRESS) else step
            },
        )
    }

    fun applyProgress(completedStepIndex: Int?, note: String?): Mode1TaskPlan {
        val cleanNote = note
            ?.replace(Regex("[\\r\\n]+"), " ")
            ?.trim()
            ?.take(MAX_PLAN_NOTE_CHARS)
            ?.takeIf { it.isNotEmpty() }
        val validCompleted = completedStepIndex?.takeIf { it in 1..steps.size }
        val currentActiveIdx = steps.indexOfFirst { it.status == Mode1PlanStepStatus.IN_PROGRESS }
            .takeIf { it >= 0 }
        val noteTargetArrayIdx = when {
            validCompleted != null -> validCompleted - 1
            currentActiveIdx != null -> currentActiveIdx
            else -> steps.indexOfFirst { it.status == Mode1PlanStepStatus.PENDING }.takeIf { it >= 0 }
        }

        val updatedSteps = steps.mapIndexed { arrayIdx, step ->
            var nextStatus = step.status
            if (validCompleted != null) {
                val targetArrayIdx = validCompleted - 1
                if (arrayIdx == targetArrayIdx ||
                    (arrayIdx < targetArrayIdx && step.status == Mode1PlanStepStatus.IN_PROGRESS)
                ) {
                    nextStatus = Mode1PlanStepStatus.DONE
                }
            }
            val nextNote = if (cleanNote != null && arrayIdx == noteTargetArrayIdx) cleanNote else step.note
            step.copy(status = nextStatus, note = nextNote)
        }

        val nextActivePlan = copy(steps = updatedSteps)
        return if (validCompleted != null &&
            nextActivePlan.steps.none { it.status == Mode1PlanStepStatus.IN_PROGRESS }
        ) {
            nextActivePlan.activateFirstPending()
        } else {
            nextActivePlan
        }
    }

    fun completeRemainingActive(): Mode1TaskPlan {
        var changed = false
        val updated = steps.map { step ->
            if (step.status == Mode1PlanStepStatus.IN_PROGRESS) {
                changed = true
                step.copy(status = Mode1PlanStepStatus.DONE)
            } else {
                step
            }
        }
        return if (changed) copy(steps = updated) else this
    }

    fun activeStep(): Mode1PlanStep? =
        steps.firstOrNull { it.status == Mode1PlanStepStatus.IN_PROGRESS }
            ?: steps.firstOrNull { it.status == Mode1PlanStepStatus.PENDING }

    fun formatForPrompt(): String = buildString {
        append("goal=").append(understoodGoal)
        for (step in steps) {
            append('\n')
            val marker = when (step.status) {
                Mode1PlanStepStatus.DONE -> "[x]"
                Mode1PlanStepStatus.IN_PROGRESS -> "[>]"
                Mode1PlanStepStatus.PENDING -> "[ ]"
                Mode1PlanStepStatus.SKIPPED -> "[-]"
            }
            append(marker).append(' ').append(step.index).append(". ").append(step.title)
            val extras = buildList {
                step.targetApp?.takeIf { it.isNotBlank() }?.let { add("app=$it") }
                step.note?.takeIf { it.isNotBlank() }?.let { add("note: $it") }
            }
            if (extras.isNotEmpty()) {
                append(" (").append(extras.joinToString("; ")).append(')')
            }
        }
    }

    fun formatVoiceSummary(): String {
        val preview = steps.take(3).joinToString("，") { it.title }
        val base = if (steps.isEmpty()) {
            "我理解您的需求是：$understoodGoal。"
        } else {
            "收到，我已规划 ${steps.size} 步：$preview。"
        }
        return base.take(MAX_VOICE_SUMMARY_CHARS)
    }

    companion object {
        const val MAX_PLAN_NOTE_CHARS = 80
        private const val MAX_VOICE_SUMMARY_CHARS = 96
    }
}

object Mode1TaskPlanningPolicy {
    private val DECOMPOSE_CUES = Regex(
        "(?:比价|所有平台|全网|多平台|对比|最便宜|性价比|然后|并且|接着|再|先.*再|分别|同时|" +
            "下单|购买|找一|挑一|搜索|查询|发微信|发消息|订|点一杯|点一份|点外卖|规划|拆解|计划)",
    )

    fun shouldDecompose(goal: String): Boolean {
        val clean = goal.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return false
        return PurchasePreparation.matches(clean) || clean.length >= 14 || DECOMPOSE_CUES.containsMatchIn(clean)
    }
}
