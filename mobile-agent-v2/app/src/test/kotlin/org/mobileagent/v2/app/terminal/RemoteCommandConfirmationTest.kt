package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.terminal.RemoteCommandConfirmationState.*

class RemoteCommandConfirmationTest {
    private val session = "chat"
    private val connection = RemoteNodeConnectionConfig(true)
    private val generation = Any()
    private val plan = PlannedRemoteCommand(listOf("ls", "-la"), "repo/src", "继续检查？", "列出目录内容")
    private val cards = mutableMapOf<String, RemoteCommandConfirmationCard>()
    private var now = 0L
    private val drafts = RemoteAuditedCommandDrafts({ now }) { _, messageId, card -> cards[messageId] = card }

    private fun preview(): RemoteAuditedCommandDrafts.Draft = drafts.begin(session, connection, generation).also { draft ->
        assertTrue(drafts.publish(session, draft, plan) { card ->
            cards[draft.messageId] = requireNotNull(RemoteCommandConfirmationCard.decode(card.encode()))
            true
        })
    }

    private fun clickConfirm(draft: RemoteAuditedCommandDrafts.Draft) =
        drafts.confirm(session, draft.code, connection, generation, draft.messageId)

    private fun state(draft: RemoteAuditedCommandDrafts.Draft) = cards.getValue(draft.messageId).state

    @Test
    fun previewRoundTripsAllDisplayedFields() {
        val draft = preview()
        val card = cards.getValue(draft.messageId)
        assertEquals(plan, card.plan)
        assertEquals(draft.code, card.confirmCode)
        assertTrue(Regex("[0-9a-f]{8}").matches(card.confirmCode))
        assertEquals(PENDING, card.state)
    }

    @Test
    fun buttonClaimsPreviewBeforeSubmissionAndLocksBothRoutes() {
        val draft = preview()
        val submission = requireNotNull(clickConfirm(draft))
        assertEquals(plan, submission.plan)
        assertEquals(SUBMITTING, state(draft))
        assertNull(clickConfirm(draft))
        assertNull(drafts.confirm(session, draft.code, connection, generation))
        assertFalse(drafts.cancel(session, draft.messageId))
        assertFalse(drafts.cancel(session))
        drafts.finish(submission, started = true)
        assertEquals(CONFIRMED, state(draft))
        assertNull(clickConfirm(draft))
    }

    @Test
    fun failedSubmissionCanBeRetriedOrCancelled() {
        val retry = preview()
        drafts.finish(requireNotNull(clickConfirm(retry)), started = false)
        assertEquals(FAILED, state(retry))
        assertTrue(state(retry).canAct)
        drafts.finish(requireNotNull(clickConfirm(retry)), started = true)
        assertEquals(CONFIRMED, state(retry))

        val cancel = preview()
        drafts.finish(requireNotNull(clickConfirm(cancel)), started = false)
        assertTrue(drafts.cancel(session, cancel.messageId))
        assertEquals(CANCELLED, state(cancel))
        assertNull(clickConfirm(cancel))
    }

    @Test
    fun cancellingPendingCardReleasesManualConfirmation() {
        val draft = preview()
        assertTrue(drafts.cancel(session, draft.messageId))
        assertEquals(CANCELLED, state(draft))
        assertNull(drafts.confirm(session, draft.code, connection, generation))
        assertFalse(drafts.cancel(session))
    }

    @Test
    fun manualRoutesUpdateAndLockTheSameCards() {
        val confirm = preview()
        val route = RemoteAuditedCommandRoutePolicy.parse("/remote-confirm ${confirm.code}", true)
            as RemoteAuditedCommandRoutePolicy.Decision.Confirm
        drafts.finish(requireNotNull(drafts.confirm(session, route.code, connection, generation)), started = true)
        assertEquals(CONFIRMED, state(confirm))
        assertNull(clickConfirm(confirm))

        val cancel = preview()
        assertEquals(RemoteAuditedCommandRoutePolicy.Decision.Cancel, RemoteAuditedCommandRoutePolicy.parse("/remote-cancel", true))
        assertTrue(drafts.cancel(session))
        assertEquals(CANCELLED, state(cancel))
        assertFalse(drafts.cancel(session, cancel.messageId))
        assertNull(clickConfirm(cancel))
    }

    @Test
    fun newPreviewExpiresPendingAndFailedCardsWithoutRevivingEarlierSubmissions() {
        val pending = preview()
        val submitting = preview()
        assertEquals(EXPIRED, state(pending))
        assertFalse(drafts.cancel(session, pending.messageId))
        val submission = requireNotNull(clickConfirm(submitting))
        val failed = preview()
        drafts.finish(submission, started = false)
        assertEquals(EXPIRED, state(submitting))
        drafts.finish(requireNotNull(clickConfirm(failed)), started = false)
        val current = preview()
        assertEquals(EXPIRED, state(failed))
        assertNull(clickConfirm(failed))
        assertEquals(PENDING, state(current))
    }

    @Test
    fun expirationStartsWhenPreviewIsSavedAndMissingDraftDisablesRestoredCard() {
        val draft = drafts.begin(session, connection, generation)
        now += 60_000L
        assertTrue(drafts.publish(session, draft, plan) { true })
        assertEquals(PENDING, drafts.displayedState(session, draft.messageId, PENDING))
        assertEquals(EXPIRED, RemoteAuditedCommandDrafts({ now }).displayedState(session, draft.messageId, PENDING))
        now += RemoteAuditedCommandDrafts.CONFIRMATION_TTL_MS
        assertNull(clickConfirm(draft))
        assertEquals(EXPIRED, state(draft))
    }

    @Test
    fun credentialsAreRejectedBeforeTheCardIsSaved() {
        val syntheticSecret = java.util.UUID.randomUUID().toString()
        val draft = drafts.begin(session, connection.copy(bearerToken = syntheticSecret), generation)
        assertFalse(drafts.publish(session, draft, plan.copy(summary = syntheticSecret)) {
            error("Credential reached the card store")
        })
    }

    @Test
    fun submittingTimeoutRollsBackToRetryableFailedBeforeTtl() {
        val draft = preview()
        val submission = requireNotNull(clickConfirm(draft))
        assertEquals(SUBMITTING, state(draft))
        now += RemoteAuditedCommandDrafts.SUBMITTING_TIMEOUT_MS - 1L
        assertEquals(SUBMITTING, drafts.displayedState(session, draft.messageId, SUBMITTING))
        now += 1L
        assertEquals(FAILED, drafts.displayedState(session, draft.messageId, SUBMITTING))
        assertEquals(FAILED, state(draft))
        assertTrue(state(draft).canAct)
        val retry = requireNotNull(clickConfirm(draft))
        assertTrue(retry !== submission)
        assertEquals(SUBMITTING, state(draft))
    }

    @Test
    fun submittingTimeoutAfterTtlExpiresInsteadOfBecomingRetryable() {
        val draft = preview()
        now = RemoteAuditedCommandDrafts.CONFIRMATION_TTL_MS - 5_000L
        requireNotNull(clickConfirm(draft))
        now += RemoteAuditedCommandDrafts.SUBMITTING_TIMEOUT_MS
        assertEquals(EXPIRED, drafts.displayedState(session, draft.messageId, SUBMITTING))
        assertEquals(EXPIRED, state(draft))
        assertNull(clickConfirm(draft))
    }

    @Test
    fun beginReapsTimedOutSubmissionWithoutWaitingForDisplay() {
        val stale = preview()
        requireNotNull(clickConfirm(stale))
        now += RemoteAuditedCommandDrafts.SUBMITTING_TIMEOUT_MS
        drafts.begin("another-chat", connection, generation)
        assertEquals(FAILED, state(stale))
        assertTrue(state(stale).canAct)
    }

    @Test
    fun confirmReapsTimedOutSubmissionAndAllowsImmediateRetry() {
        val draft = preview()
        val first = requireNotNull(clickConfirm(draft))
        now += RemoteAuditedCommandDrafts.SUBMITTING_TIMEOUT_MS
        val retry = requireNotNull(clickConfirm(draft))
        assertTrue(retry !== first)
        assertEquals(now, retry.submittedAtMs)
        assertEquals(SUBMITTING, state(draft))
    }

    @Test
    fun processRestartReleasesPersistedSubmittingAndAutoSubmittingCards() {
        val fresh = RemoteAuditedCommandDrafts({ now })
        assertEquals(EXPIRED, fresh.displayedState(session, "manual-card", SUBMITTING))
        val automatic = RemoteCommandConfirmationCard(plan, "01234567", AUTO_SUBMITTING, automatic = true)
        val restored = requireNotNull(RemoteCommandConfirmationCard.decode(automatic.encode()))
        assertEquals(AUTO_SUBMITTING, restored.state)
        assertTrue(AUTO_SUBMITTING.isLive)
        assertEquals(EXPIRED, fresh.displayedState(session, "automatic-card", restored.state))
        assertEquals(CONFIRMED, fresh.displayedState(session, "confirmed-card", CONFIRMED))
    }

    @Test
    fun exceptionPathReleasesSubmissionThroughFinallyAndRemainsRetryable() {
        val draft = preview()
        val submission = requireNotNull(clickConfirm(draft))
        var raised = false
        try {
            error("network timeout")
        } catch (_: IllegalStateException) {
            raised = true
        } finally {
            drafts.finish(submission, started = false)
        }
        assertTrue(raised)
        assertEquals(FAILED, state(draft))
        assertEquals(FAILED, drafts.displayedState(session, draft.messageId, SUBMITTING))
        assertTrue(clickConfirm(draft) != null)
    }
}
