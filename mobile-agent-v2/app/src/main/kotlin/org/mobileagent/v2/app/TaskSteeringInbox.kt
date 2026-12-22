package org.mobileagent.v2.app

import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec

enum class SteeringSubmission {
    ACCEPTED, INACTIVE, WINDOW_CLOSED, FULL, INVALID, TAINT_BLOCKED, L2_REQUIRED, STORAGE_UNAVAILABLE,
}

class TaskSteeringInbox(
    private val canContinue: () -> Boolean = { true },
    private val requiresL2: (String) -> Boolean = FinancialActionRisk::requiresApproval,
    private val saveUserNote: (String) -> Boolean = { true },
) {
    private val pending = ArrayDeque<String>()
    private var closed = false
    private var accepting = true

    /** Only direct user input should reach this entry point. */
    fun offerUserSupplement(input: String): SteeringSubmission = synchronized(this) {
        if (!isActive()) return SteeringSubmission.INACTIVE
        if (!accepting) return SteeringSubmission.WINDOW_CLOSED
        val clean = ChatHistoryStore.clean(input).replace(WHITESPACE, " ").trim()
        val refusal = refusal(input, clean)
        if (refusal != null) return refusal
        if (pending.size >= CAPACITY) return SteeringSubmission.FULL
        if (!runCatching { saveUserNote(clean) }.getOrDefault(false)) return SteeringSubmission.STORAGE_UNAVAILABLE
        if (!isActive()) return SteeringSubmission.INACTIVE
        pending.addLast(clean)
        SteeringSubmission.ACCEPTED
    }

    fun drainSupplements(): List<String> = synchronized(this) {
        if (!isActive()) {
            pending.clear()
            return emptyList()
        }
        val accepted = pending.mapNotNull { value ->
            val clean = ChatHistoryStore.clean(value).replace(WHITESPACE, " ").trim()
            clean.takeIf { refusal(value, clean) == null }
        }
        pending.clear()
        accepted
    }

    /** Take the last batch and close admission while the final operation is still running. */
    internal fun sealAndDrainSupplements(): List<String> = synchronized(this) {
        accepting = false
        drainSupplements()
    }

    internal fun close() = synchronized(this) {
        closed = true
        pending.clear()
    }

    private fun isActive(): Boolean = !closed && canContinue()

    private fun refusal(raw: String, clean: String): SteeringSubmission? = when {
        Gate1TaintScanner.containsTaint(raw) || Gate1TaintScanner.containsTaint(clean) -> SteeringSubmission.TAINT_BLOCKED
        FinancialActionRisk.requiresApproval(raw) || FinancialActionRisk.requiresApproval(clean) ||
            requiresL2(raw) || requiresL2(clean) -> SteeringSubmission.L2_REQUIRED
        clean.isBlank() || clean.length > MAX_CHARS -> SteeringSubmission.INVALID
        else -> null
    }

    companion object {
        internal const val CAPACITY = 8
        private const val MAX_CHARS = 160
        private val WHITESPACE = Regex("[\\s\\p{Z}\\p{Cc}]+")
        private val SUPPLEMENT_PREFIX = Regex(
            "^(?:(?:嗯|对了|请(?:再)?)[，, ]*)?(?:顺便|顺带|另外|还有|补充|加上|加个|只看|只选|只要|" +
                "优先|限定|不要|别选|改成|换成|再加|再选|还要|预算(?:控制|不超过|上限))",
        )

        internal fun isSupplement(input: String): Boolean =
            "急停" !in input && "紧急停止" !in input && SUPPLEMENT_PREFIX.containsMatchIn(input.trim())
    }
}

internal class ActiveTaskSteering(
    private val history: ChatHistoryStore,
    private val requiresL2: (String) -> Boolean,
) {
    private val active = linkedMapOf<String, Registration>()

    inner class Registration internal constructor(
        val sessionId: String,
        val taskId: String,
        val inbox: TaskSteeringInbox,
    ) : AutoCloseable {
        override fun close() {
            inbox.close()
            synchronized(active) { active.remove(taskId, this) }
        }
    }

    fun register(sessionId: String, taskId: String, canContinue: () -> Boolean): Registration {
        val inbox = TaskSteeringInbox(canContinue, requiresL2) { note ->
            history.appendMessage(
                sessionId, ChatRole.USER, ChatMessageKind.STEERING_NOTE, note,
                StrictJsonCodec.encode(mapOf("taskId" to taskId)),
            ) != null
        }
        return Registration(sessionId, taskId, inbox).also { registration ->
            synchronized(active) { check(active.putIfAbsent(taskId, registration) == null) }
        }
    }

    fun tryOffer(sessionId: String, userText: String): SteeringSubmission? {
        if (!TaskSteeringInbox.isSupplement(userText)) return null
        val candidates = synchronized(active) { active.values.filter { it.sessionId == sessionId }.asReversed() }
        for (task in candidates) {
            val result = task.inbox.offerUserSupplement(userText)
            if (result != SteeringSubmission.INACTIVE) return result
        }
        return null
    }
}
