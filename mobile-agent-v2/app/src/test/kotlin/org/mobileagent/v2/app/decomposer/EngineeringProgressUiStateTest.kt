package org.mobileagent.v2.app.decomposer

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class EngineeringProgressUiStateTest {
    private fun snapshot(
        taskId: String = "task",
        sessionId: String = "session",
        revision: Int = 1,
        sequence: Long = 1,
        subtasks: List<DecomposerSubtaskProgress>,
    ) = DecomposerProgressSnapshot("plan", taskId, sessionId, revision, sequence, DecomposerProgressPlanStatus.RUNNING,
        DecomposerProgressEvent.SUBTASK_STARTED, subtasks)

    @Test
    fun reducerRejectsOtherTasksSessionsAndOlderSnapshots() {
        val state = EngineeringProgressUiState("task", "session")
            .reduce(snapshot(subtasks = listOf(DecomposerSubtaskProgress("a", "A", emptyList(), DecomposerProgressStatus.RUNNING))))
        assertSame(state, state.reduce(snapshot(taskId = "other", sequence = 2, subtasks = emptyList())))
        assertSame(state, state.reduce(snapshot(sessionId = "other", sequence = 2, subtasks = emptyList())))
        assertSame(state, state.reduce(snapshot(sequence = 1, subtasks = emptyList())))
    }

    @Test
    fun reducerKeepsDagStatesAndCompletedHandoffsAcrossReplan() {
        val completed = DecomposerSubtaskProgress("done", "Inspect", emptyList(), DecomposerProgressStatus.COMPLETED,
            checkpointSummary = "verified")
        val state = EngineeringProgressUiState("task", "session").reduce(snapshot(subtasks = listOf(
            completed,
            DecomposerSubtaskProgress("ready", "Ready", listOf("done"), DecomposerProgressStatus.READY),
            DecomposerSubtaskProgress("blocked", "Blocked", listOf("missing"), DecomposerProgressStatus.BLOCKED),
        )))
        assertEquals(DecomposerProgressStatus.READY, state.snapshot!!.subtasks[1].status)
        assertEquals(DecomposerProgressStatus.BLOCKED, state.snapshot!!.subtasks[2].status)
        val replanned = state.reduce(snapshot(revision = 2, sequence = 2, subtasks = listOf(
            DecomposerSubtaskProgress("replacement", "Run", listOf("done"), DecomposerProgressStatus.WAITING),
        ))).snapshot!!

        assertEquals(listOf("done", "replacement"), replanned.subtasks.map { it.subtaskId })
        assertEquals(DecomposerProgressStatus.COMPLETED, replanned.subtasks.first().status)
        assertEquals("verified", replanned.subtasks.first().checkpointSummary)
        assertEquals(DecomposerProgressStatus.WAITING, replanned.subtasks.last().status)
    }

    @Test
    fun reducerRedactsAndTruncatesCheckpointSummary() {
        val summary = "api_key=sk-test-secret-12345 " + "x".repeat(500)
        val accepted = EngineeringProgressUiState("task", "session").reduce(snapshot(subtasks = listOf(
            DecomposerSubtaskProgress("a", "A", emptyList(), DecomposerProgressStatus.COMPLETED, checkpointSummary = summary),
        ))).snapshot!!.subtasks.single().checkpointSummary!!

        assertFalse("sk-test-secret-12345" in accepted)
        assertTrue(accepted.length <= 240)
    }
}
