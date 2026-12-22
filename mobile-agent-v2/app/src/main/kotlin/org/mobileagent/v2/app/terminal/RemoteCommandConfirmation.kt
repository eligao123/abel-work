package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.UUID

internal enum class RemoteCommandConfirmationState(val label: String) {
    PENDING("待确认"),
    SUBMITTING("提交中"),
    CONFIRMED("已确认"),
    CANCELLED("已取消"),
    EXPIRED("已失效"),
    FAILED("失败"),
    AUTO_SUBMITTING("自动提交中"),
    AUTO_EXECUTED("已自动提交"),
    STOPPED("已停止");

    val canAct: Boolean get() = this == PENDING || this == FAILED
    val isLive: Boolean get() = canAct || this == SUBMITTING || this == AUTO_SUBMITTING
}

/** Only preview data is persisted. The connection and dispatch generation stay in memory. */
internal data class RemoteCommandConfirmationCard(
    val plan: PlannedRemoteCommand,
    val confirmCode: String,
    val state: RemoteCommandConfirmationState = RemoteCommandConfirmationState.PENDING,
    val automatic: Boolean = false,
) {
    val content: String get() = if (automatic) "Full Access · ${state.label}" else "受审命令 · ${state.label}"

    fun encode(): String = StrictJsonCodec.encode(
        mapOf(
            "command" to plan.command, "workspace" to plan.workspace, "ask_user" to plan.askUser,
            "summary" to plan.summary, "confirmCode" to confirmCode, "state" to state.name, "automatic" to automatic,
        ),
    )

    companion object {
        fun decode(raw: String?): RemoteCommandConfirmationCard? {
            if (raw == null) return null
            return runCatching {
                val fields = StrictJsonCodec(maxDepth = 8, rejectDuplicateKeys = true).parseObject(raw)
                val code = fields["confirmCode"] as? String ?: return null
                if (!CODE.matches(code)) return null
                val state = RemoteCommandConfirmationState.valueOf(fields["state"] as? String ?: return null)
                val planFields = fields.filterKeys { it in PLAN_FIELDS }
                val validated = RemoteAuditedCommandPlanner().parseAndValidate(StrictJsonCodec.encode(planFields))
                val plan = (validated as? RemoteAuditedCommandPlanner.Result.Ready)?.plan ?: return null
                RemoteCommandConfirmationCard(plan, code, state, fields["automatic"] == true)
            }.getOrNull()
        }

        private val CODE = Regex("[0-9a-f]{8}")
        private val PLAN_FIELDS = setOf("command", "workspace", "ask_user", "summary")
    }
}

/** The manual route and card buttons claim the same saved preview before any network work is scheduled. */
internal class RemoteAuditedCommandDrafts(
    private val nowMs: () -> Long,
    private val onStateChanged: (String, String, RemoteCommandConfirmationCard) -> Unit = { _, _, _ -> },
) {
    class Draft(val connection: RemoteNodeConnectionConfig, val generation: Any) {
        val messageId = UUID.randomUUID().toString()
        val code = UUID.randomUUID().toString().take(8)
        internal var card: RemoteCommandConfirmationCard? = null
        internal var expiresAtMs: Long = 0
        internal var superseded: Boolean = false
    }

    inner class Submission internal constructor(
        val sessionId: String,
        val draft: Draft,
        val plan: PlannedRemoteCommand,
        val submittedAtMs: Long = nowMs(),
    )

    private val pending = mutableMapOf<String, Draft>()
    private val submitting = mutableMapOf<String, Submission>()

    @Synchronized fun begin(sessionId: String, connection: RemoteNodeConnectionConfig, generation: Any): Draft {
        reapTimedOutSubmissions()
        expire(sessionId)
        return Draft(connection, generation).also { pending[sessionId] = it }
    }

    @Synchronized fun isCurrent(sessionId: String, draft: Draft): Boolean = pending[sessionId] === draft

    @Synchronized fun publish(
        sessionId: String,
        draft: Draft,
        plan: PlannedRemoteCommand,
        save: (RemoteCommandConfirmationCard) -> Boolean,
    ): Boolean {
        if (!isCurrent(sessionId, draft) || draft.card != null) return false
        val card = RemoteCommandConfirmationCard(plan, draft.code)
        if (containsRemoteSecret(card.encode(), draft.connection.bearerToken) || !save(card)) {
            pending.remove(sessionId)
            return false
        }
        draft.card = card
        draft.expiresAtMs = nowMs() + CONFIRMATION_TTL_MS
        return true
    }

    @Synchronized fun confirm(
        sessionId: String,
        code: String,
        connection: RemoteNodeConnectionConfig,
        generation: Any,
        messageId: String? = null,
    ): Submission? {
        reapTimedOutSubmissions()
        val draft = pending[sessionId] ?: return null
        if (expireIfDue(sessionId, draft)) return null
        if (draft.code != code || (messageId != null && draft.messageId != messageId) ||
            draft.connection != connection || draft.generation !== generation
        ) return null
        val card = draft.card?.takeIf { it.state.canAct } ?: return null
        pending.remove(sessionId)
        val submission = Submission(sessionId, draft, card.plan)
        submitting[draft.messageId] = submission
        transition(sessionId, draft, RemoteCommandConfirmationState.SUBMITTING)
        return submission
    }

    @Synchronized fun finish(submission: Submission, started: Boolean) {
        val sessionId = submission.sessionId
        val draft = submission.draft
        if (submitting[draft.messageId] !== submission) return
        submitting.remove(draft.messageId)
        val state = when {
            started -> RemoteCommandConfirmationState.CONFIRMED
            !draft.superseded && pending[sessionId] == null && nowMs() < draft.expiresAtMs -> {
                pending[sessionId] = draft
                RemoteCommandConfirmationState.FAILED
            }
            else -> RemoteCommandConfirmationState.EXPIRED
        }
        transition(sessionId, draft, state)
    }

    @Synchronized fun cancel(sessionId: String, messageId: String? = null): Boolean {
        val draft = pending[sessionId] ?: return false
        if (messageId != null && draft.messageId != messageId) return false
        if (expireIfDue(sessionId, draft)) return false
        pending.remove(sessionId)
        transition(sessionId, draft, RemoteCommandConfirmationState.CANCELLED)
        return true
    }

    @Synchronized fun discardPlanning(sessionId: String, draft: Draft): Boolean {
        if (!isCurrent(sessionId, draft) || draft.card != null) return false
        pending.remove(sessionId)
        return true
    }

    @Synchronized fun expire(sessionId: String) {
        for (submission in submitting.values) {
            if (submission.sessionId == sessionId) submission.draft.superseded = true
        }
        pending.remove(sessionId)?.let { transition(sessionId, it, RemoteCommandConfirmationState.EXPIRED) }
    }

    @Synchronized fun expireIfDue(sessionId: String, messageId: String) {
        pending[sessionId]?.takeIf { it.messageId == messageId }?.let { expireIfDue(sessionId, it) }
    }

    @Synchronized fun displayedState(
        sessionId: String, messageId: String, persisted: RemoteCommandConfirmationState,
    ): RemoteCommandConfirmationState {
        reapTimedOutSubmissions()
        if (!persisted.isLive) return persisted
        val draft = pending[sessionId]
        if (draft != null && draft.messageId == messageId && !expireIfDue(sessionId, draft)) {
            return draft.card?.state ?: RemoteCommandConfirmationState.EXPIRED
        }
        if (submitting[messageId]?.sessionId == sessionId) return RemoteCommandConfirmationState.SUBMITTING
        // The persisted preview may outlive its in-memory authorization, including after process death.
        // AUTO_SUBMITTING is revalidated here too so an interrupted automatic submission never sticks.
        return RemoteCommandConfirmationState.EXPIRED
    }

    private fun reapTimedOutSubmissions() {
        val currentMs = nowMs()
        for (submission in submitting.values.toList()) {
            if (currentMs - submission.submittedAtMs >= SUBMITTING_TIMEOUT_MS) {
                finish(submission, started = false)
            }
        }
    }

    private fun expireIfDue(sessionId: String, draft: Draft): Boolean {
        if (draft.card == null || nowMs() < draft.expiresAtMs) return false
        pending.remove(sessionId)
        transition(sessionId, draft, RemoteCommandConfirmationState.EXPIRED)
        return true
    }

    private fun transition(sessionId: String, draft: Draft, state: RemoteCommandConfirmationState) {
        val card = draft.card?.copy(state = state) ?: return
        draft.card = card
        // Called in transition order. The runtime queues updates on the single chat I/O executor.
        onStateChanged(sessionId, draft.messageId, card)
    }

    companion object {
        const val CONFIRMATION_TTL_MS = 5 * 60_000L
        const val SUBMITTING_TIMEOUT_MS = 20_000L
    }
}
