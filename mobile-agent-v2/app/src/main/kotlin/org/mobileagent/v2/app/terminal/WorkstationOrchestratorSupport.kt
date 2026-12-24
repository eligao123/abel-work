package org.mobileagent.v2.app.terminal

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEvent

data class PendingL2Request(
    val ticket: L2ApprovalTicket,
    val call: WorkstationToolCall,
    val targetDisplay: String,
)

enum class ReviewDecisionStatus {
    PENDING,
    CONFIRMED,
    ROLLED_BACK,
}

data class ReadOnlyToolEntry(
    val toolName: String,
    val target: String,
    val resultSummary: String,
)

sealed class WorkstationChatItem {
    abstract val id: String

    data class UserPrompt(
        override val id: String,
        val text: String,
        val timestampMs: Long,
    ) : WorkstationChatItem()

    data class AssistantNote(
        override val id: String,
        val text: String,
        val timestampMs: Long,
    ) : WorkstationChatItem()

    data class ReadOnlyGroupCard(
        override val id: String,
        val entries: List<ReadOnlyToolEntry>,
        val expanded: Boolean = false,
    ) : WorkstationChatItem()

    data class ActionEventCard(
        override val id: String,
        val toolName: String,
        val tier: WorkstationRiskTier,
        val summary: String,
        val success: Boolean,
        val timestampMs: Long,
    ) : WorkstationChatItem()

    data class TaintAlertCard(
        override val id: String,
        val detail: String,
        val timestampMs: Long,
    ) : WorkstationChatItem()

    data class L2ApprovalCard(
        override val id: String,
        val pending: PendingL2Request,
        val resolution: String? = null,
    ) : WorkstationChatItem()

    data class FinalDiffReviewCard(
        override val id: String,
        val runId: String,
        val summary: String,
        val verificationNote: String?,
        val diffs: List<FileDiffSummary>,
        val status: ReviewDecisionStatus = ReviewDecisionStatus.PENDING,
    ) : WorkstationChatItem()

    data class PlanCard(
        override val id: String,
        val runId: String,
        val plan: WorkstationProjectPlan,
        val phase: PlanCardPhase,
    ) : WorkstationChatItem()
}

sealed class AgentRunState {
    data object Idle : AgentRunState()

    data class Planning(
        val runId: String,
        val goal: String,
        val statusLine: String,
        val totalTokensUsed: Long,
        val startedAtMs: Long,
    ) : AgentRunState()

    data class AwaitingPlanApproval(
        val runId: String,
        val goal: String,
        val plan: WorkstationProjectPlan,
        val totalTokensUsed: Long,
        val startedAtMs: Long,
    ) : AgentRunState()

    data class Running(
        val runId: String,
        val round: Int,
        val maxRounds: Int,
        val activeToolName: String,
        val statusLine: String,
        val totalTokensUsed: Long,
        val taintLockedToL2: Boolean,
        val startedAtMs: Long,
        val plan: WorkstationProjectPlan? = null,
    ) : AgentRunState()

    data class WaitingL2Approval(
        val runId: String,
        val round: Int,
        val maxRounds: Int,
        val pending: PendingL2Request,
        val totalTokensUsed: Long,
        val taintLockedToL2: Boolean,
        val startedAtMs: Long,
        val plan: WorkstationProjectPlan? = null,
    ) : AgentRunState()

    data class PendingFinalReview(
        val runId: String,
        val summary: String,
        val verificationNote: String?,
        val diffs: List<FileDiffSummary>,
        val roundsUsed: Int,
        val totalTokensUsed: Long,
        val elapsedMs: Long,
        val taintLockedToL2: Boolean,
        val projectDir: String? = null,
        val plan: WorkstationProjectPlan? = null,
        val chatSessionId: String? = null,
        val traceV1: List<ExecutionTraceEvent>? = null,
    ) : AgentRunState()

    data class Completed(
        val runId: String,
        val summary: String,
        val roundsUsed: Int,
        val totalTokensUsed: Long,
        val elapsedMs: Long,
        val projectDir: String? = null,
        val plan: WorkstationProjectPlan? = null,
    ) : AgentRunState()

    data class HaltedByEmergencyStop(
        val runId: String?,
        val reason: String,
    ) : AgentRunState()

    data class Failed(
        val runId: String,
        val reason: String,
        val roundsUsed: Int,
        val totalTokensUsed: Long,
        val plan: WorkstationProjectPlan? = null,
    ) : AgentRunState()
}

interface WorkstationOrchestratorCallbacks {
    fun onStateChanged(state: AgentRunState, chatItems: List<WorkstationChatItem>) = Unit
    fun onRunningProgress(runId: String, round: Int, maxRounds: Int, activeTool: String, totalTokens: Long) = Unit
    fun onLeavingRunningState(reason: String) = Unit
    fun onL2ApprovalNeeded(runId: String, pending: PendingL2Request) = Unit
    fun onFinalReviewReady(runId: String, summary: String, fileCount: Int, elapsedMs: Long, isFailure: Boolean) = Unit
    fun onAuditEvent(eventTag: String, detail: String) = Unit
    fun onExecutionTrace(chatSessionId: String?, event: ExecutionTraceEvent) = Unit
    fun onPlanStateChanged(runId: String, chatSessionId: String?, payload: WorkstationPlanCardPayload) = Unit
    fun onChatL2ApprovalChanged(runId: String, chatSessionId: String?, payload: WorkstationChatL2CardPayload) = Unit
    fun onChatDeliveryReady(runId: String, chatSessionId: String?, payload: WorkstationDeliveryCardPayload) = Unit
    fun onStreamingProgress(
        runId: String,
        chatSessionId: String?,
        effectiveEffort: ReasoningEffort,
        reasoningSnapshot: String,
        textSnapshot: String,
    ) = Unit

    companion object {
        val NO_OP = object : WorkstationOrchestratorCallbacks {}
    }
}

/**
 * Pure-Kotlin formatting/sanitization/prompt helpers extracted from WorkstationAgentOrchestrator.
 * Kept independent of ActiveRun and UI callbacks so H5 can build a prompt pipeline on top.
 */
internal object WorkstationOrchestratorSupport {
    const val MAX_SKILL_PREFIX_INJECT_CHARS: Int = 2_400

    fun sanitize(raw: String): String =
        raw.replace(Regex("[\\u0000-\\u001F\\u007F]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(220)

    fun modelFailureDetail(error: Throwable): String {
        val detail = sanitize(error.message ?: error.javaClass.simpleName)
        return when (error) {
            is WorkstationActionResponseException -> "${error.layer.name}: $detail"
            is WorkstationProtocolException -> "${error.layer.name}: $detail"
            else -> detail
        }
    }

    fun batchResult(task: FutureTask<String>): String = try {
        task.get()
    } catch (_: ExecutionException) {
        "BATCH_ITEM_ERROR"
    } catch (_: CancellationException) {
        "BATCH_ITEM_CANCELLED"
    }

    fun formatFullApprovalTarget(call: WorkstationToolCall): String {
        call.arguments["command"]?.takeIf { it.isNotEmpty() }?.let { return it }
        val path = call.arguments["path"]?.takeIf { it.isNotEmpty() }
        if (path != null) {
            val fullContent = call.arguments["full_content"]
            val oldText = call.arguments["old_text"]
            val newText = call.arguments["new_text"]
            return when {
                fullContent != null -> "$path\n[full_content]\n$fullContent"
                oldText != null || newText != null ->
                    "$path\n[old]\n${oldText.orEmpty()}\n[new]\n${newText.orEmpty()}"
                else -> path
            }
        }
        call.arguments["subcommand"]?.takeIf { it.isNotEmpty() }?.let { sub ->
            val extra = call.arguments["args"].orEmpty()
            return if (extra.isEmpty()) sub else "$sub $extra"
        }
        if (call.arguments.isNotEmpty()) {
            return call.arguments.entries.joinToString("\n") { "${it.key}=${it.value}" }
        }
        return call.toolName
    }

    fun summarizeCallTarget(call: WorkstationToolCall): String {
        val target = call.arguments["command"]
            ?: call.arguments["path"]
            ?: call.arguments["subcommand"]
            ?: call.arguments.entries.joinToString(", ") { "${it.key}=${it.value.take(32)}" }
        return sanitize(target).ifBlank { call.toolName }.take(120)
    }

    fun computeErrorSignatureHash(call: WorkstationToolCall, errorDetail: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(WorkstationPolicyGate.computeCallDigest(call).toByteArray(StandardCharsets.UTF_8))
        md.update(0)
        md.update(sanitize(errorDetail).take(160).toByteArray(StandardCharsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    fun appendEngineeringContext(
        sb: StringBuilder,
        projectDir: String?,
        queryText: String = "",
        skillPrefixProvider: (() -> String?)?,
        projectMemoryStoreProvider: () -> WorkstationProjectMemoryStore,
        policyGate: WorkstationPolicyGate,
        lessonContextProvider: (String?, String) -> String?,
    ) {
        val skillPrefix = runCatching { skillPrefixProvider?.invoke() }.getOrNull()?.trim().orEmpty()
        if (skillPrefix.isNotEmpty()) {
            sb.appendLine("ACTIVE_SKILLS_AND_MEMORY:")
            sb.appendLine(skillPrefix.take(MAX_SKILL_PREFIX_INJECT_CHARS))
        }
        val instructions = runCatching {
            projectMemoryStoreProvider().loadProjectInstructionSnippet(projectDir)
        }.getOrNull()
        if (!instructions.isNullOrBlank()) {
            val scan = policyGate.scanAndWrapUntrustedOutput("project_instructions", instructions)
            sb.appendLine("PROJECT_INSTRUCTIONS:")
            sb.appendLine(scan.wrappedContent)
        }
        val priorMemory = runCatching {
            projectMemoryStoreProvider().loadPromptContext(projectDir)
        }.getOrNull()
        if (!priorMemory.isNullOrBlank()) {
            sb.appendLine(priorMemory)
        }
        val lessons = runCatching { lessonContextProvider(projectDir, queryText) }.getOrNull()?.trim().orEmpty()
        if (lessons.isNotEmpty()) {
            sb.appendLine("AGENT_LESSON_MEMORY:")
            sb.appendLine(lessons.take(1_000))
        }
    }

    fun buildPlanUserPrompt(
        goal: String,
        activeProjectDir: String?,
        runtimeNotice: String?,
        workspaceRootPath: String,
        skillPrefixProvider: (() -> String?)?,
        projectMemoryStoreProvider: () -> WorkstationProjectMemoryStore,
        policyGate: WorkstationPolicyGate,
        lessonContextProvider: (String?, String) -> String?,
    ): String = buildString {
        appendLine("WORKSPACE_ROOT: $workspaceRootPath")
        if (!activeProjectDir.isNullOrBlank()) {
            appendLine("ACTIVE_PROJECT_DIR: $activeProjectDir")
        }
        if (!runtimeNotice.isNullOrBlank()) {
            appendLine("RUNTIME_NOTE: $runtimeNotice")
        }
        appendEngineeringContext(
            sb = this,
            projectDir = activeProjectDir,
            queryText = goal,
            skillPrefixProvider = skillPrefixProvider,
            projectMemoryStoreProvider = projectMemoryStoreProvider,
            policyGate = policyGate,
            lessonContextProvider = lessonContextProvider,
        )
        append("USER_TASK: ").append(goal)
    }

    fun buildExecutionUserPrompt(
        goal: String,
        plan: WorkstationProjectPlan?,
        activeProjectDir: String?,
        runtimeNotice: String?,
        workspaceRootPath: String,
        skillPrefixProvider: (() -> String?)?,
        projectMemoryStoreProvider: () -> WorkstationProjectMemoryStore,
        policyGate: WorkstationPolicyGate,
        lessonContextProvider: (String?, String) -> String?,
    ): String = buildString {
        appendLine("WORKSPACE_ROOT: $workspaceRootPath")
        if (!activeProjectDir.isNullOrBlank()) {
            appendLine("ACTIVE_PROJECT_DIR: $activeProjectDir")
        }
        if (!runtimeNotice.isNullOrBlank()) {
            appendLine("RUNTIME_NOTE: $runtimeNotice")
        }
        appendEngineeringContext(
            sb = this,
            projectDir = activeProjectDir,
            queryText = goal,
            skillPrefixProvider = skillPrefixProvider,
            projectMemoryStoreProvider = projectMemoryStoreProvider,
            policyGate = policyGate,
            lessonContextProvider = lessonContextProvider,
        )
        if (plan != null) {
            appendLine(plan.toPromptSummary())
        }
        append("USER_TASK: ").append(goal)
    }
}
