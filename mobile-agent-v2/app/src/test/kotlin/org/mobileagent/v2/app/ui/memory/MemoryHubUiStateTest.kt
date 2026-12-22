package org.mobileagent.v2.app.ui.memory

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.memory.AgentLesson
import org.mobileagent.v2.app.memory.HandoffLessonInput
import org.mobileagent.v2.app.memory.HandoffLessonPreview
import org.mobileagent.v2.app.memory.HandoffPreview
import org.mobileagent.v2.app.memory.LessonScope
import org.mobileagent.v2.app.memory.LessonSource
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.memory.WorkstreamStatus

class MemoryHubUiStateTest {
    private fun state(
        id: String,
        title: String = id,
        status: WorkstreamStatus = WorkstreamStatus.ACTIVE,
        pinned: Boolean = false,
        updatedAtMs: Long = 100L,
    ) = WorkstreamState(
        workstreamId = id,
        title = title,
        status = status,
        pinned = pinned,
        goalSummary = "goal",
        currentCheckpoint = "checkpoint",
        nextAction = "next",
        hardConstraints = "constraints",
        memoryNamespace = "ns_general",
        createdAtMs = 1L,
        updatedAtMs = updatedAtMs,
    )

    private fun lesson(
        id: String,
        scope: LessonScope = LessonScope.CHAT,
        confidence: Double = 0.5,
        hits: Int = 0,
    ) = AgentLesson(
        lessonId = id,
        scope = scope,
        appPackage = "",
        triggerPattern = "trigger",
        pitfallSummary = "pitfall",
        resolutionAdvice = "resolution",
        source = LessonSource.MANUAL,
        confidenceScore = confidence,
        hitCount = hits,
        failureCount = 0,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    private fun preview(
        workstreamId: String = "ws-unknown",
        targetExists: Boolean = false,
        lessons: List<HandoffLessonPreview> = emptyList(),
        rejected: String? = null,
    ) = HandoffPreview(
        workstreamId = workstreamId,
        targetExists = targetExists,
        fallbackMode = false,
        status = WorkstreamStatus.ACTIVE,
        checkpoint = "new checkpoint",
        nextAction = "new next",
        newConstraints = "keep scope",
        existingCheckpoint = "old checkpoint",
        existingNextAction = "old next",
        lessons = lessons,
        parseRejectedReason = rejected,
    )

    @Test
    fun fourSectionsArePrunedForElderCare() {
        assertEquals(
            listOf(
                MemoryHubSection.WORKSTREAMS,
                MemoryHubSection.IDENTITY,
                MemoryHubSection.LESSONS,
                MemoryHubSection.HANDOFF,
            ),
            MemoryHubUiPolicy.visibleSections(elderCare = false),
        )
        assertEquals(
            listOf(MemoryHubSection.IDENTITY, MemoryHubSection.LESSONS),
            MemoryHubUiPolicy.visibleSections(elderCare = true),
        )
        assertTrue(MemoryHubUiPolicy.lessonsCompact(elderCare = true))
        assertFalse(MemoryHubUiPolicy.lessonsCompact(elderCare = false))
        val elderState = MemoryHubUiState(elderCare = true).selectSection(MemoryHubSection.WORKSTREAMS)
        assertEquals(MemoryHubSection.IDENTITY, elderState.section)
        val normalState = MemoryHubUiState().selectSection(MemoryHubSection.HANDOFF)
        assertEquals(MemoryHubSection.HANDOFF, normalState.section)
    }

    @Test
    fun emptyStateCapsulesFollowVisibilityAndPriorityRules() {
        val pinnedOld = state("ws-old", pinned = true, updatedAtMs = 10L)
        val pinnedNew = state("ws-new", pinned = true, updatedAtMs = 30L)
        val pinnedMid = state("ws-mid", pinned = true, updatedAtMs = 20L)
        val pinnedExtra = state("ws-extra", pinned = true, updatedAtMs = 40L)
        val unpinned = state("ws-plain", updatedAtMs = 50L)
        val paused = state("ws-paused", status = WorkstreamStatus.PAUSED, pinned = true, updatedAtMs = 60L)

        val capsules = MemoryHubUiPolicy.emptyStateCapsules(
            messagesEmpty = true,
            elderCare = false,
            pinnedWorkstreams = listOf(pinnedOld, unpinned, pinnedNew, paused, pinnedMid, pinnedExtra),
        )
        assertEquals(listOf("ws-extra", "ws-new", "ws-mid"), capsules.map { it.workstreamId })
        assertTrue(
            MemoryHubUiPolicy.emptyStateCapsules(false, false, listOf(pinnedNew)).isEmpty(),
        )
        assertTrue(
            MemoryHubUiPolicy.emptyStateCapsules(true, true, listOf(pinnedNew)).isEmpty(),
        )
        assertTrue(
            MemoryHubUiPolicy.emptyStateCapsules(true, false, listOf(unpinned, paused)).isEmpty(),
        )
    }

    @Test
    fun handoffDefaultTargetPrefersSessionThenPinnedThenTemporary() {
        val bound = state("ws-bound", pinned = false, updatedAtMs = 5L)
        val pinned = state("ws-pinned", pinned = true, updatedAtMs = 10L)
        val temporary = state("session-temp", pinned = false, updatedAtMs = 99L)

        val fromSession = MemoryHubUiPolicy.selectDefaultHandoffTarget(
            sessionBoundWorkstreamId = "ws-bound",
            workstreams = listOf(pinned, bound),
            temporarySnapshot = temporary,
        )
        assertEquals("ws-bound", fromSession?.workstream?.workstreamId)
        assertEquals(HandoffTargetSource.SESSION_BINDING, fromSession?.source)

        val fromPinned = MemoryHubUiPolicy.selectDefaultHandoffTarget(
            sessionBoundWorkstreamId = null,
            workstreams = listOf(state("ws-paused", status = WorkstreamStatus.PAUSED, pinned = true), pinned),
            temporarySnapshot = temporary,
        )
        assertEquals("ws-pinned", fromPinned?.workstream?.workstreamId)
        assertEquals(HandoffTargetSource.PINNED_ACTIVE, fromPinned?.source)

        val fromTemporary = MemoryHubUiPolicy.selectDefaultHandoffTarget(
            sessionBoundWorkstreamId = "session-temp",
            workstreams = emptyList(),
            temporarySnapshot = temporary,
        )
        assertEquals("session-temp", fromTemporary?.workstream?.workstreamId)
        assertEquals(HandoffTargetSource.SESSION_BINDING, fromTemporary?.source)

        val onlyTemporary = MemoryHubUiPolicy.selectDefaultHandoffTarget(
            sessionBoundWorkstreamId = null,
            workstreams = emptyList(),
            temporarySnapshot = temporary,
        )
        assertEquals(HandoffTargetSource.SESSION_TEMPORARY, onlyTemporary?.source)
        assertNull(MemoryHubUiPolicy.selectDefaultHandoffTarget(null, emptyList(), null))
    }

    @Test
    fun handoffTemplatesKeepDualBudgetCaps() {
        assertEquals(2_400, MemoryHubHandoffTemplate.CODING.charBudget)
        assertEquals(1_400, MemoryHubHandoffTemplate.GENERAL.charBudget)
        val switched = MemoryHubUiState().selectHandoffTemplate(MemoryHubHandoffTemplate.GENERAL)
        assertEquals(MemoryHubHandoffTemplate.GENERAL, switched.handoffTemplate)
        assertEquals(1_400, MemoryHubUiPolicy.handoffBudget(switched.handoffTemplate))
    }

    @Test
    fun displayOrderingPutsPinnedFirstAndFiltersLessons() {
        val states = listOf(
            state("ws-b", pinned = false, updatedAtMs = 50L),
            state("ws-c", pinned = true, updatedAtMs = 5L),
            state("ws-a", pinned = false, updatedAtMs = 50L),
        )
        assertEquals(listOf("ws-c", "ws-a", "ws-b"), MemoryHubUiPolicy.workstreamsForDisplay(states).map { it.workstreamId })

        val lessons = listOf(
            lesson("l-gui", LessonScope.GUI, 0.9, 2),
            lesson("l-chat-low", LessonScope.CHAT, 0.4, 10),
            lesson("l-chat-high", LessonScope.CHAT, 0.8, 1),
            lesson("l-ws", LessonScope.WORKSTATION, 0.7, 3),
        )
        val chat = MemoryHubUiPolicy.lessonsForDisplay(lessons, LessonScope.CHAT, elderCare = false)
        assertEquals(listOf("l-chat-high", "l-chat-low"), chat.map { it.lessonId })
        val elder = MemoryHubUiPolicy.lessonsForDisplay(
            (1..7).map { lesson("l-$it", confidence = it.toDouble() / 10.0) },
            scope = null,
            elderCare = true,
        )
        assertEquals(5, elder.size)
        assertEquals("l-7", elder.first().lessonId)
    }

    @Test
    fun importDiffRequiresExplicitBindingForUnknownWorkstream() {
        val unknown = preview(workstreamId = "ws-unknown", targetExists = false)
        val unbound = MemoryHubUiPolicy.buildImportDiff(
            preview = unknown,
            binding = null,
            targetWorkstreamId = "ws-unknown",
            existingWorkstreamIds = setOf("ws-existing"),
        )
        assertNull(unbound.binding)
        assertFalse(unbound.canApply)
        assertTrue(unbound.soulDocumentUnchanged)

        val bindExisting = MemoryHubUiPolicy.buildImportDiff(
            preview = unknown,
            binding = MemoryHubImportBinding.BIND_EXISTING,
            targetWorkstreamId = "ws-existing",
            existingWorkstreamIds = setOf("ws-existing"),
        )
        assertEquals(MemoryHubImportBinding.BIND_EXISTING, bindExisting.binding)
        assertTrue(bindExisting.targetExists)
        assertTrue(bindExisting.canApply)

        val bindMissing = MemoryHubUiPolicy.buildImportDiff(
            preview = unknown,
            binding = MemoryHubImportBinding.BIND_EXISTING,
            targetWorkstreamId = "ws-missing",
            existingWorkstreamIds = setOf("ws-existing"),
        )
        assertFalse(bindMissing.canApply)

        val createNew = MemoryHubUiPolicy.buildImportDiff(
            preview = unknown,
            binding = MemoryHubImportBinding.CREATE_NEW,
            targetWorkstreamId = "ws_created-1",
            existingWorkstreamIds = setOf("ws-existing"),
            proposedTitle = "回流任务",
        )
        assertEquals(MemoryHubImportBinding.CREATE_NEW, createNew.binding)
        assertFalse(createNew.targetExists)
        assertTrue(createNew.canApply)
        assertEquals("回流任务", createNew.proposedTitle)

        val createExisting = MemoryHubUiPolicy.buildImportDiff(
            preview = unknown,
            binding = MemoryHubImportBinding.CREATE_NEW,
            targetWorkstreamId = "ws-existing",
            existingWorkstreamIds = setOf("ws-existing"),
        )
        assertFalse(createExisting.canApply)

        val createInvalid = MemoryHubUiPolicy.buildImportDiff(
            preview = unknown,
            binding = MemoryHubImportBinding.CREATE_NEW,
            targetWorkstreamId = "BAD ID",
            existingWorkstreamIds = emptySet(),
        )
        assertFalse(createInvalid.canApply)
        assertFalse(MemoryHubUiPolicy.isValidWorkstreamId("BAD ID"))
        assertTrue(MemoryHubUiPolicy.isValidWorkstreamId("ws_created-1"))

        val existing = preview(workstreamId = "ws-existing", targetExists = true)
        val autoBound = MemoryHubUiPolicy.buildImportDiff(
            preview = existing,
            binding = null,
            targetWorkstreamId = "ws-existing",
            existingWorkstreamIds = setOf("ws-existing"),
        )
        assertEquals(MemoryHubImportBinding.BIND_EXISTING, autoBound.binding)
        assertTrue(autoBound.canApply)
        assertEquals("old checkpoint", autoBound.checkpoint.before)
        assertEquals("new checkpoint", autoBound.checkpoint.after)
        assertTrue(autoBound.checkpoint.changed)
        assertTrue(autoBound.nextAction.changed)
    }

    @Test
    fun importDiffCountsLessonsAndBlocksRejectedParse() {
        val accepted = HandoffLessonPreview(
            index = 0,
            lesson = HandoffLessonInput("trigger", "pitfall", "resolution"),
            accepted = true,
            rejectionReason = null,
        )
        val blocked = HandoffLessonPreview(
            index = 1,
            lesson = HandoffLessonInput("trigger2", "pitfall2", "resolution2"),
            accepted = false,
            rejectionReason = "sensitive_content",
        )
        val diff = MemoryHubUiPolicy.buildImportDiff(
            preview = preview(workstreamId = "ws-existing", targetExists = true, lessons = listOf(accepted, blocked)),
            binding = MemoryHubImportBinding.BIND_EXISTING,
            targetWorkstreamId = "ws-existing",
            existingWorkstreamIds = setOf("ws-existing"),
        )
        assertEquals(1, diff.acceptedLessonCount)
        assertEquals(1, diff.blockedLessonCount)
        assertEquals("sensitive_content", diff.lessons[1].rejectionReason)
        assertTrue(diff.canApply)
        assertTrue(diff.soulDocumentUnchanged)

        val rejected = MemoryHubUiPolicy.buildImportDiff(
            preview = preview(rejected = "malformed payload"),
            binding = MemoryHubImportBinding.CREATE_NEW,
            targetWorkstreamId = "ws-new",
            existingWorkstreamIds = emptySet(),
        )
        assertFalse(rejected.canApply)
        assertTrue(rejected.soulDocumentUnchanged)
        assertEquals("malformed payload", rejected.parseRejectedReason)
    }

    @Test
    fun importStateTransitionsResetCleanly() {
        val base = MemoryHubUiState()
        val previewState = base.withImportPreview(
            text = "raw",
            binding = MemoryHubImportBinding.CREATE_NEW,
            targetId = "ws-new",
            diff = MemoryHubUiPolicy.buildImportDiff(
                preview = preview(),
                binding = MemoryHubImportBinding.CREATE_NEW,
                targetWorkstreamId = "ws-new",
                existingWorkstreamIds = emptySet(),
            ),
        )
        assertEquals(MemoryHubImportStep.PREVIEW, previewState.importStep)
        assertEquals(MemoryHubImportBinding.CREATE_NEW, previewState.importBinding)
        assertEquals(MemoryHubImportStep.CONFIRM, previewState.withImportApplied(true).importStep)
        assertEquals(MemoryHubImportStep.PREVIEW, previewState.withImportApplied(false).importStep)
        val reset = previewState.resetImport()
        assertEquals(MemoryHubImportStep.PASTE, reset.importStep)
        assertEquals("", reset.importRawText)
        assertNull(reset.importDiff)
        assertNull(reset.importBinding)
    }

    @Test
    fun handoffTargetLabelOmitsEmptyParenthesesWhenNoTargetSelected() {
        assertEquals("未选择任务", memoryHubHandoffTargetLabel("未选择任务", ""))
        assertEquals("未选择任务", memoryHubHandoffTargetLabel("", "ws-1"))
        assertEquals("未选择任务", memoryHubHandoffTargetLabel("   ", "ws-1"))
        assertEquals("未选择任务", memoryHubHandoffTargetLabel("整理发布清单", "   "))
        assertEquals("未选择任务", memoryHubHandoffTargetLabel(null, null))
        assertEquals("整理发布清单（ws-release）", memoryHubHandoffTargetLabel(" 整理发布清单 ", " ws-release "))
    }

    @Test
    fun defaultImportBindingUsesSourceThenPreferredTarget() {
        assertEquals(
            MemoryHubImportBinding.BIND_EXISTING,
            MemoryHubUiPolicy.defaultImportBinding(setOf("ws-a"), "ws-a"),
        )
        assertEquals(
            MemoryHubImportBinding.CREATE_NEW,
            MemoryHubUiPolicy.defaultImportBinding(setOf("ws-a"), "ws-b"),
        )
        assertEquals(
            MemoryHubImportBinding.BIND_EXISTING,
            MemoryHubUiPolicy.defaultImportBinding(setOf("ws-a"), "ws-b", preferredTargetId = "ws-a"),
        )
    }
}
