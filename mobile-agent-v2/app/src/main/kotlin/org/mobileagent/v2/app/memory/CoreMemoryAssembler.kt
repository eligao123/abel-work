package org.mobileagent.v2.app.memory

import org.mobileagent.v2.app.chat.SoulDocumentPartitioner
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor

/** Pure deterministic cold-start and workstream-resume memory assembly under strict char budgets. */
class CoreMemoryAssembler {
    internal fun buildColdStartBlock(
        soulDoc: SoulDocumentPartitioner.Document,
        pinnedWorkstreams: List<WorkstreamState>,
        charBudget: Int = DEFAULT_COLD_START_BUDGET,
    ): String {
        if (charBudget <= 0) return ""
        val identity = sanitizeText(soulDoc.userEditable)
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.contains(FAMILY_DICTIONARY_TOKEN, ignoreCase = true) }
            .joinToString("\n")
            .take(MAX_IDENTITY_CHARS)
        val active = pinnedWorkstreams.asSequence()
            .filter { it.pinned && it.status == WorkstreamStatus.ACTIVE }
            .distinctBy { it.workstreamId }
            .sortedBy { it.workstreamId }
            .take(MAX_NAV_WORKSTREAMS)
            .map { state ->
                val title = oneLine(state.title).take(60)
                val checkpoint = oneLine(state.currentCheckpoint).take(120)
                val dateTag = PromptTimelineFormatter.formatDateTag(state.updatedAtMs)
                if (dateTag.isNotEmpty()) "[${state.workstreamId}] $title ($dateTag) | $checkpoint"
                else "[${state.workstreamId}] $title | $checkpoint"
            }
            .joinToString("\n")
            .take(MAX_NAV_CHARS)
        if (identity.isBlank() && active.isBlank()) return ""
        val sections = buildList {
            if (identity.isNotBlank()) {
                add("身份切片：")
                add(identity)
            }
            if (active.isNotBlank()) {
                add("活跃任务：")
                add(active)
            }
        }.joinToString("\n")
        return sections.take(charBudget.coerceAtLeast(0))
    }

    fun buildWorkstreamResumeContext(
        workstream: WorkstreamState,
        domainLessons: String,
        namespaceNotes: String,
        charBudget: Int = DEFAULT_RESUME_BUDGET,
        spaceChecklistSummary: String = "",
    ): String {
        if (charBudget <= 0) return ""
        val lessons = sanitizeText(domainLessons).lines().map(::oneLine)
            .filter(String::isNotBlank).take(MAX_RESUME_LESSONS)
        val notes = sanitizeText(namespaceNotes).lines().map(::oneLine)
            .filter(String::isNotBlank).take(MAX_RESUME_NOTES)
        val spaceBoard = sanitizeText(spaceChecklistSummary)
            .take(MAX_SPACE_BOARD_CHARS)
            .trim()
        val dateTag = PromptTimelineFormatter.formatDateTag(workstream.updatedAtMs)
        val updatedSuffix = if (dateTag.isNotEmpty()) " | 更新于 $dateTag" else ""
        val text = buildString {
            appendLine("[工作流续接] ${workstream.workstreamId} | ${oneLine(workstream.title)} | ${workstream.status.name}$updatedSuffix")
            appendLine("目标：${oneLine(workstream.goalSummary)}")
            appendLine("当前坐标：${oneLine(workstream.currentCheckpoint)}")
            appendLine("下一步：${oneLine(workstream.nextAction)}")
            appendLine("硬红线：${oneLine(workstream.hardConstraints).ifBlank { "无" }}")
            if (lessons.isNotEmpty()) {
                appendLine("同领域经验：")
                lessons.forEach { appendLine("- $it") }
            }
            if (notes.isNotEmpty()) {
                appendLine("命名空间笔记（${workstream.memoryNamespace}）：")
                notes.forEach { appendLine("- $it") }
            }
            if (spaceBoard.isNotEmpty()) {
                appendLine("空间看板：")
                appendLine(spaceBoard)
            }
        }.trimEnd()
        return text.take(charBudget.coerceAtLeast(0))
    }

    /**
     * Convenience entry for unified fixed-state + dynamic-recall prompt assembly.
     * Existing [buildColdStartBlock] and [buildWorkstreamResumeContext] remain unchanged.
     */
    fun assembleUnifiedPrompt(
        soulDocument: String? = null,
        workstreamState: String? = null,
        coreInvariants: String? = null,
        lessons: String? = null,
        hybridRecall: String? = null,
        projectMemory: String? = null,
        policy: PromptAssemblyBudgetPolicy = PromptAssemblyBudgetPolicy(),
        nonceGenerator: (() -> String)? = null,
        includeSlotLabels: Boolean = true,
    ): AssembledPromptResult {
        fun labelOf(id: PromptSlotId): String = if (includeSlotLabels) id.name else ""
        val slots = listOf(
            PromptSlotInput(
                id = PromptSlotId.SOUL_DOCUMENT,
                kind = PromptSlotKind.FIXED_STATE,
                label = labelOf(PromptSlotId.SOUL_DOCUMENT),
                content = soulDocument.orEmpty(),
            ),
            PromptSlotInput(
                id = PromptSlotId.WORKSTREAM_STATE,
                kind = PromptSlotKind.FIXED_STATE,
                label = labelOf(PromptSlotId.WORKSTREAM_STATE),
                content = workstreamState.orEmpty(),
            ),
            PromptSlotInput(
                id = PromptSlotId.CORE_INVARIANTS,
                kind = PromptSlotKind.FIXED_STATE,
                label = labelOf(PromptSlotId.CORE_INVARIANTS),
                content = coreInvariants.orEmpty(),
            ),
            PromptSlotInput(
                id = PromptSlotId.AGENT_LESSONS,
                kind = PromptSlotKind.DYNAMIC_RECALL,
                label = labelOf(PromptSlotId.AGENT_LESSONS),
                content = lessons.orEmpty(),
            ),
            PromptSlotInput(
                id = PromptSlotId.HYBRID_RECALL,
                kind = PromptSlotKind.DYNAMIC_RECALL,
                label = labelOf(PromptSlotId.HYBRID_RECALL),
                content = hybridRecall.orEmpty(),
            ),
            PromptSlotInput(
                id = PromptSlotId.PROJECT_MEMORY,
                kind = PromptSlotKind.DYNAMIC_RECALL,
                label = labelOf(PromptSlotId.PROJECT_MEMORY),
                content = projectMemory.orEmpty(),
            ),
        )
        val pipeline = if (nonceGenerator == null) {
            PromptAssemblyPipeline(policy)
        } else {
            PromptAssemblyPipeline(policy, nonceGenerator)
        }
        return pipeline.assemble(slots)
    }

    private fun sanitizeText(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.replace("\r\n", "\n").replace('\r', '\n')
            .lineSequence()
            .filterNot { line ->
                Gate1TaintScanner.containsTaint(line) ||
                    line.contains(FAMILY_DICTIONARY_TOKEN, ignoreCase = true)
            }
            .joinToString("\n") { SensitiveTextRedactor.redact(it).trim() }
            .trim()
    }

    private fun oneLine(raw: String): String = raw
        .replace(Regex("[\\r\\n\\t]+"), " ")
        .filter { !it.isISOControl() }
        .replace(Regex("\\s+"), " ")
        .trim()

    companion object {
        const val DEFAULT_COLD_START_BUDGET = 600
        const val DEFAULT_RESUME_BUDGET = 1_100
        const val MAX_IDENTITY_CHARS = 300
        const val MAX_NAV_CHARS = 240
        const val MAX_NAV_WORKSTREAMS = 3
        const val MAX_RESUME_LESSONS = 5
        const val MAX_RESUME_NOTES = 4
        const val MAX_SPACE_BOARD_CHARS = 500
        private const val FAMILY_DICTIONARY_TOKEN = "soul_family_dictionary"
    }
}
