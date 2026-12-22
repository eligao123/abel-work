package org.mobileagent.v2.app.ui.memory

import org.mobileagent.v2.app.memory.AgentLesson
import org.mobileagent.v2.app.memory.HandoffPreview
import org.mobileagent.v2.app.memory.HandoffTargetProfile
import org.mobileagent.v2.app.memory.LessonScope
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.memory.WorkstreamStatus

enum class MemoryHubSection(val label: String) {
    WORKSTREAMS("任务"),
    IDENTITY("身份"),
    LESSONS("经验"),
    HANDOFF("转嫁"),
}

enum class MemoryHubHandoffTemplate(
    val label: String,
    val charBudget: Int,
    val profile: HandoffTargetProfile,
) {
    CODING("编码代理", MemoryHubUiPolicy.CODING_BUDGET, HandoffTargetProfile.TARGET_CODING_AGENT),
    GENERAL("通用代理", MemoryHubUiPolicy.GENERAL_BUDGET, HandoffTargetProfile.TARGET_GENERAL_AGENT),
}

enum class HandoffTargetSource { SESSION_BINDING, PINNED_ACTIVE, SESSION_TEMPORARY }

data class MemoryHubHandoffTarget(
    val workstream: WorkstreamState,
    val source: HandoffTargetSource,
)

enum class MemoryHubImportBinding { BIND_EXISTING, CREATE_NEW }

enum class MemoryHubImportStep { PASTE, PREVIEW, CONFIRM }

data class MemoryHubFieldDiff(val before: String, val after: String) {
    val changed: Boolean get() = before != after
}

data class MemoryHubLessonDiff(
    val index: Int,
    val trigger: String,
    val pitfall: String,
    val resolution: String,
    val accepted: Boolean,
    val rejectionReason: String?,
)

data class MemoryHubImportDiff(
    val sourceWorkstreamId: String,
    val targetWorkstreamId: String,
    val targetExists: Boolean,
    val binding: MemoryHubImportBinding?,
    val status: WorkstreamStatus?,
    val checkpoint: MemoryHubFieldDiff,
    val nextAction: MemoryHubFieldDiff,
    val newConstraints: String,
    val lessons: List<MemoryHubLessonDiff>,
    val acceptedLessonCount: Int,
    val blockedLessonCount: Int,
    val canApply: Boolean,
    val proposedTitle: String = "",
    val soulDocumentUnchanged: Boolean = true,
    val parseRejectedReason: String? = null,
)

data class MemoryHubUiState(
    val elderCare: Boolean = false,
    val section: MemoryHubSection = if (elderCare) MemoryHubSection.IDENTITY else MemoryHubSection.WORKSTREAMS,
    val selectedWorkstreamId: String? = null,
    val handoffTemplate: MemoryHubHandoffTemplate = MemoryHubHandoffTemplate.CODING,
    val handoffTarget: MemoryHubHandoffTarget? = null,
    val importStep: MemoryHubImportStep = MemoryHubImportStep.PASTE,
    val importRawText: String = "",
    val importBinding: MemoryHubImportBinding? = null,
    val importTargetId: String = "",
    val importDiff: MemoryHubImportDiff? = null,
) {
    val visibleSections: List<MemoryHubSection> get() = MemoryHubUiPolicy.visibleSections(elderCare)
    val lessonsCompact: Boolean get() = MemoryHubUiPolicy.lessonsCompact(elderCare)

    fun selectSection(next: MemoryHubSection): MemoryHubUiState =
        copy(section = MemoryHubUiPolicy.defaultSection(elderCare, next))

    fun selectHandoffTemplate(next: MemoryHubHandoffTemplate): MemoryHubUiState = copy(handoffTemplate = next)

    fun withImportPreview(text: String, binding: MemoryHubImportBinding?, targetId: String, diff: MemoryHubImportDiff?): MemoryHubUiState =
        copy(
            importStep = MemoryHubImportStep.PREVIEW,
            importRawText = text,
            importBinding = binding,
            importTargetId = targetId,
            importDiff = diff,
        )

    fun withImportApplied(applied: Boolean): MemoryHubUiState =
        copy(importStep = if (applied) MemoryHubImportStep.CONFIRM else MemoryHubImportStep.PREVIEW)

    fun resetImport(): MemoryHubUiState = copy(
        importStep = MemoryHubImportStep.PASTE,
        importRawText = "",
        importBinding = null,
        importTargetId = "",
        importDiff = null,
    )
}

/** Pure-JVM policy for the four-pane memory hub, handoff target selection and import diffs. */
object MemoryHubUiPolicy {
    const val EMPTY_CAPSULE_LIMIT = 3
    const val CODING_BUDGET = 2_400
    const val GENERAL_BUDGET = 1_400

    private val WORKSTREAM_ID_REGEX = Regex("[a-z0-9_-]{2,48}")

    fun visibleSections(elderCare: Boolean): List<MemoryHubSection> =
        if (elderCare) listOf(MemoryHubSection.IDENTITY, MemoryHubSection.LESSONS)
        else MemoryHubSection.values().toList()

    fun defaultSection(elderCare: Boolean, requested: MemoryHubSection? = null): MemoryHubSection {
        val sections = visibleSections(elderCare)
        return requested?.takeIf { it in sections }
            ?: if (elderCare) MemoryHubSection.IDENTITY else MemoryHubSection.WORKSTREAMS
    }

    fun lessonsCompact(elderCare: Boolean): Boolean = elderCare

    fun workstreamsForDisplay(states: List<WorkstreamState>): List<WorkstreamState> = states.sortedWith(
        compareByDescending<WorkstreamState> { it.pinned }
            .thenByDescending { it.updatedAtMs }
            .thenBy { it.workstreamId },
    )

    fun lessonsForDisplay(
        lessons: List<AgentLesson>,
        scope: LessonScope? = null,
        elderCare: Boolean = false,
    ): List<AgentLesson> {
        val scoped = lessons.filter { scope == null || it.scope == scope }
        val ordered = scoped.sortedWith(
            compareByDescending<AgentLesson> { it.confidenceScore }
                .thenByDescending { it.hitCount }
                .thenBy { it.lessonId },
        )
        return if (elderCare) ordered.take(5) else ordered.take(200)
    }

    fun handoffBudget(template: MemoryHubHandoffTemplate): Int = template.charBudget

    fun emptyStateCapsules(
        messagesEmpty: Boolean,
        elderCare: Boolean,
        pinnedWorkstreams: List<WorkstreamState>,
    ): List<WorkstreamState> {
        if (!messagesEmpty || elderCare) return emptyList()
        return workstreamsForDisplay(pinnedWorkstreams)
            .filter { it.pinned && it.status == WorkstreamStatus.ACTIVE }
            .take(EMPTY_CAPSULE_LIMIT)
    }

    fun selectDefaultHandoffTarget(
        sessionBoundWorkstreamId: String?,
        workstreams: List<WorkstreamState>,
        temporarySnapshot: WorkstreamState?,
    ): MemoryHubHandoffTarget? {
        val boundId = sessionBoundWorkstreamId?.trim()?.takeIf(String::isNotEmpty)
        if (boundId != null) {
            val bound = workstreams.firstOrNull { it.workstreamId == boundId }
                ?: temporarySnapshot?.takeIf { it.workstreamId == boundId }
            if (bound != null) return MemoryHubHandoffTarget(bound, HandoffTargetSource.SESSION_BINDING)
        }
        val pinned = workstreamsForDisplay(workstreams).firstOrNull {
            it.pinned && it.status == WorkstreamStatus.ACTIVE
        }
        if (pinned != null) return MemoryHubHandoffTarget(pinned, HandoffTargetSource.PINNED_ACTIVE)
        return temporarySnapshot?.let { MemoryHubHandoffTarget(it, HandoffTargetSource.SESSION_TEMPORARY) }
    }

    fun defaultImportBinding(
        existingWorkstreamIds: Set<String>,
        sourceWorkstreamId: String,
        preferredTargetId: String? = null,
    ): MemoryHubImportBinding =
        if ((preferredTargetId ?: sourceWorkstreamId).trim() in existingWorkstreamIds) {
            MemoryHubImportBinding.BIND_EXISTING
        } else {
            MemoryHubImportBinding.CREATE_NEW
        }

    fun buildImportDiff(
        preview: HandoffPreview,
        binding: MemoryHubImportBinding? = null,
        targetWorkstreamId: String = preview.workstreamId,
        existingWorkstreamIds: Set<String> = if (preview.targetExists) setOf(preview.workstreamId) else emptySet(),
        proposedTitle: String = "",
    ): MemoryHubImportDiff {
        val target = targetWorkstreamId.trim()
        val targetExists = target in existingWorkstreamIds
        val chosen = binding ?: if (preview.workstreamId.trim() in existingWorkstreamIds && target == preview.workstreamId.trim()) {
            MemoryHubImportBinding.BIND_EXISTING
        } else {
            null
        }
        val ownershipValid = when (chosen) {
            MemoryHubImportBinding.BIND_EXISTING -> targetExists
            MemoryHubImportBinding.CREATE_NEW -> WORKSTREAM_ID_REGEX.matches(target) && !targetExists
            null -> false
        }
        val canApply = preview.parseRejectedReason == null && ownershipValid
        val lessons = preview.lessons.map {
            MemoryHubLessonDiff(
                index = it.index,
                trigger = it.lesson.trigger,
                pitfall = it.lesson.pitfall,
                resolution = it.lesson.resolution,
                accepted = it.accepted,
                rejectionReason = it.rejectionReason,
            )
        }
        return MemoryHubImportDiff(
            sourceWorkstreamId = preview.workstreamId,
            targetWorkstreamId = target,
            targetExists = targetExists,
            binding = chosen,
            status = preview.status,
            checkpoint = MemoryHubFieldDiff(preview.existingCheckpoint.orEmpty(), preview.checkpoint),
            nextAction = MemoryHubFieldDiff(preview.existingNextAction.orEmpty(), preview.nextAction),
            newConstraints = preview.newConstraints,
            lessons = lessons,
            acceptedLessonCount = lessons.count { it.accepted },
            blockedLessonCount = lessons.count { !it.accepted },
            canApply = canApply,
            proposedTitle = proposedTitle,
            soulDocumentUnchanged = true,
            parseRejectedReason = preview.parseRejectedReason,
        )
    }

    fun isValidWorkstreamId(value: String): Boolean = WORKSTREAM_ID_REGEX.matches(value.trim())
}