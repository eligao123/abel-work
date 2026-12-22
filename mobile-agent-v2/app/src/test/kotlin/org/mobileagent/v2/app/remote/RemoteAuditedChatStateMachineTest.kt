package org.mobileagent.v2.app.remote

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.terminal.PlannedRemoteCommand
import org.mobileagent.v2.app.terminal.RemoteAuditedCommandDrafts
import org.mobileagent.v2.app.terminal.RemoteCommandConfirmationState
import org.mobileagent.v2.app.terminal.RemoteNodeConnectionConfig

class RemoteAuditedChatStateMachineTest {
    private val connection = RemoteNodeConnectionConfig(
        enabled = true,
        endpointUrl = "https://node.example.test",
        bearerToken = "test-token",
        nodeId = "node-a",
    )
    private val plan = PlannedRemoteCommand(
        command = listOf("git", "status"),
        workspace = null,
        askUser = null,
        summary = "check status",
    )

    @Test
    fun `initial card state distinguishes manual and automatic previews`() {
        assertEquals(RemoteCommandConfirmationState.PENDING, RemoteAuditedChatPolicy.initialCardState(automatic = false))
        assertEquals(RemoteCommandConfirmationState.AUTO_SUBMITTING, RemoteAuditedChatPolicy.initialCardState(automatic = true))
    }

    @Test
    fun `pending moves through auto submitting to auto executed`() {
        val pending = RemoteAuditedChatPolicy.initialCardState(automatic = false)
        val submitting = RemoteAuditedChatPolicy.nextState(pending, RemoteAuditedTransition.AUTO_SUBMIT)
        assertEquals(RemoteCommandConfirmationState.AUTO_SUBMITTING, submitting)
        val executed = RemoteAuditedChatPolicy.nextState(submitting, RemoteAuditedTransition.ACCEPTED)
        assertEquals(RemoteCommandConfirmationState.AUTO_EXECUTED, executed)
    }

    @Test
    fun `submitting accepted confirms and pending accepted stays pending`() {
        assertEquals(
            RemoteCommandConfirmationState.CONFIRMED,
            RemoteAuditedChatPolicy.nextState(RemoteCommandConfirmationState.SUBMITTING, RemoteAuditedTransition.ACCEPTED),
        )
        assertEquals(
            RemoteCommandConfirmationState.PENDING,
            RemoteAuditedChatPolicy.nextState(RemoteCommandConfirmationState.PENDING, RemoteAuditedTransition.ACCEPTED),
        )
        assertEquals(
            RemoteCommandConfirmationState.AUTO_SUBMITTING,
            RemoteAuditedChatPolicy.nextState(RemoteCommandConfirmationState.AUTO_SUBMITTING, RemoteAuditedTransition.AUTO_SUBMIT),
        )
    }

    @Test
    fun `live states transition to failed stopped cancelled and expired`() {
        val liveStates = listOf(
            RemoteCommandConfirmationState.PENDING,
            RemoteCommandConfirmationState.FAILED,
            RemoteCommandConfirmationState.SUBMITTING,
            RemoteCommandConfirmationState.AUTO_SUBMITTING,
        )
        val transitions = mapOf(
            RemoteAuditedTransition.FAILED to RemoteCommandConfirmationState.FAILED,
            RemoteAuditedTransition.STOPPED to RemoteCommandConfirmationState.STOPPED,
            RemoteAuditedTransition.CANCELLED to RemoteCommandConfirmationState.CANCELLED,
            RemoteAuditedTransition.EXPIRED to RemoteCommandConfirmationState.EXPIRED,
        )
        transitions.forEach { (transition, expected) ->
            liveStates.forEach { state ->
                assertEquals(expected, RemoteAuditedChatPolicy.nextState(state, transition), "$state -> $transition")
            }
        }
    }

    @Test
    fun `terminal states never transition again`() {
        val terminalStates = listOf(
            RemoteCommandConfirmationState.CONFIRMED,
            RemoteCommandConfirmationState.CANCELLED,
            RemoteCommandConfirmationState.EXPIRED,
            RemoteCommandConfirmationState.AUTO_EXECUTED,
            RemoteCommandConfirmationState.STOPPED,
        )
        val transitions = listOf(
            RemoteAuditedTransition.ACCEPTED,
            RemoteAuditedTransition.FAILED,
            RemoteAuditedTransition.STOPPED,
            RemoteAuditedTransition.CANCELLED,
            RemoteAuditedTransition.EXPIRED,
        )
        terminalStates.forEach { state ->
            transitions.forEach { transition ->
                assertEquals(state, RemoteAuditedChatPolicy.nextState(state, transition), "$state -> $transition")
            }
        }
    }

    @Test
    fun `automatic active card requires matching message current scope and audit state`() {
        val state = RemoteCommandConfirmationState.AUTO_SUBMITTING
        assertEquals(
            state,
            RemoteAuditedChatPolicy.activeCardState("msg-1", "msg-1", automatic = true, current = true, auditState = state),
        )
        assertNull(RemoteAuditedChatPolicy.activeCardState("msg-1", "msg-2", automatic = true, current = true, auditState = state))
        assertNull(RemoteAuditedChatPolicy.activeCardState("msg-1", "msg-1", automatic = false, current = true, auditState = state))
        assertNull(RemoteAuditedChatPolicy.activeCardState("msg-1", "msg-1", automatic = true, current = false, auditState = state))
        assertNull(RemoteAuditedChatPolicy.activeCardState("msg-1", "msg-1", automatic = true, current = true, auditState = null))
    }

    @Test
    fun `dispatch is invalidated by emergency generation changes and guards`() {
        assertTrue(RemoteAuditedChatPolicy.canDispatch(elderCare = false, activeSessionMatches = true, generationMatches = true, connectionMatches = true))
        assertFalse(RemoteAuditedChatPolicy.canDispatch(elderCare = false, activeSessionMatches = true, generationMatches = false, connectionMatches = true))
        assertFalse(RemoteAuditedChatPolicy.canDispatch(elderCare = true, activeSessionMatches = true, generationMatches = true, connectionMatches = true))
        assertFalse(RemoteAuditedChatPolicy.canDispatch(elderCare = false, activeSessionMatches = false, generationMatches = true, connectionMatches = true))
        assertFalse(RemoteAuditedChatPolicy.canDispatch(elderCare = false, activeSessionMatches = true, generationMatches = true, connectionMatches = false))
    }

    @Test
    fun `cancelled and expired previews never resume model summary`() {
        assertFalse(RemoteAuditedChatPolicy.mayResumeSummary(RemoteCommandConfirmationState.CANCELLED))
        assertFalse(RemoteAuditedChatPolicy.mayResumeSummary(RemoteCommandConfirmationState.EXPIRED))
        assertFalse(RemoteAuditedChatPolicy.mayResumeSummary(RemoteCommandConfirmationState.STOPPED))
        assertTrue(RemoteAuditedChatPolicy.mayResumeSummary(RemoteCommandConfirmationState.PENDING))
        assertTrue(RemoteAuditedChatPolicy.mayResumeSummary(RemoteCommandConfirmationState.AUTO_SUBMITTING))
        assertTrue(RemoteAuditedChatPolicy.mayResumeSummary(RemoteCommandConfirmationState.AUTO_EXECUTED))
        assertTrue(RemoteAuditedChatPolicy.mayResumeSummary(null))
        assertEquals("submission_failed", RemoteAuditedChatPolicy.failureStatus(accepted = false))
        assertEquals("tracking_failed", RemoteAuditedChatPolicy.failureStatus(accepted = true))
    }

    @Test
    fun `cancel and expiry make the draft unconfirmable and terminal`() {
        var now = 0L
        val states = mutableListOf<RemoteCommandConfirmationState>()
        val drafts = RemoteAuditedCommandDrafts({ now }) { _, _, card -> states += card.state }
        val generation = Any()
        val first = drafts.begin("s1", connection, generation)
        assertTrue(drafts.publish("s1", first, plan) { true })
        assertTrue(drafts.cancel("s1", first.messageId))
        assertEquals(RemoteCommandConfirmationState.CANCELLED, states.last())
        assertFalse(RemoteAuditedChatPolicy.mayResumeSummary(states.last()))
        assertNull(drafts.confirm("s1", first.code, connection, generation))

        val second = drafts.begin("s2", connection, generation)
        assertTrue(drafts.publish("s2", second, plan) { true })
        now = RemoteAuditedCommandDrafts.CONFIRMATION_TTL_MS
        assertNull(drafts.confirm("s2", second.code, connection, generation))
        assertEquals(RemoteCommandConfirmationState.EXPIRED, states.last())
        assertFalse(RemoteAuditedChatPolicy.mayResumeSummary(states.last()))
    }

    @Test
    fun `confirm exception converges finally without duplicate submission`() {
        val states = mutableListOf<RemoteCommandConfirmationState>()
        val drafts = RemoteAuditedCommandDrafts({ 0L }) { _, _, card -> states += card.state }
        val generation = Any()
        val draft = drafts.begin("s1", connection, generation)
        assertTrue(drafts.publish("s1", draft, plan) { true })
        val submission = drafts.confirm("s1", draft.code, connection, generation)
        assertNotNull(submission)
        assertEquals(RemoteCommandConfirmationState.SUBMITTING, states.last())

        var finishCalls = 0
        var finishedStarted: Boolean? = null
        val gate = ConfirmedRemoteSubmissionGate { flag ->
            finishCalls++
            finishedStarted = flag
        }
        val error = runCatching {
            try {
                throw IllegalStateException("network down")
            } finally {
                gate.finishFinally()
                drafts.finish(submission!!, gate.started)
            }
        }.exceptionOrNull()
        assertNotNull(error)
        assertFalse(gate.started)
        assertFalse(gate.accepted)
        assertEquals(1, finishCalls)
        assertEquals(false, finishedStarted)
        assertEquals(RemoteCommandConfirmationState.FAILED, states.last())

        states.clear()
        drafts.finish(submission!!, started = true)
        assertTrue(states.isEmpty())
        val retry = drafts.confirm("s1", draft.code, connection, generation)
        assertNotNull(retry)
        assertEquals(RemoteCommandConfirmationState.SUBMITTING, states.last())
        drafts.finish(retry!!, started = true)
        assertEquals(RemoteCommandConfirmationState.CONFIRMED, states.last())
    }

    @Test
    fun `accepted gate emits finish exactly once`() {
        var finishCalls = 0
        var finishedStarted: Boolean? = null
        val gate = ConfirmedRemoteSubmissionGate { flag ->
            finishCalls++
            finishedStarted = flag
        }
        gate.markAccepted()
        gate.finishFinally()
        gate.finishFinally()
        assertTrue(gate.accepted)
        assertTrue(gate.started)
        assertEquals(1, finishCalls)
        assertEquals(true, finishedStarted)
    }
}