package org.mobileagent.v2.app.tool.approval.voice

import java.util.concurrent.ConcurrentHashMap

/** Process-local cancellation point for approval attempts invalidated by template or model changes. */
class ApprovalVoiceSessionRegistry {
    private val lock: Any = Any()
    private val cancellations: MutableSet<(ApprovalVoiceRejection) -> Unit> = ConcurrentHashMap.newKeySet()
    private var generation: Long = 0L

    fun track(session: ApprovalVoiceSession): ApprovalVoiceSubscription =
        trackWithReason(session::revoke)

    fun track(cancel: () -> Unit): ApprovalVoiceSubscription = trackWithReason { cancel() }

    fun currentGeneration(): Long = synchronized(lock) { generation }

    internal fun <T> withGenerationGuard(expectedGeneration: Long, action: () -> T): T? = synchronized(lock) {
        if (generation != expectedGeneration) null else action()
    }

    fun track(
        expectedGeneration: Long,
        cancel: (ApprovalVoiceRejection) -> Unit,
    ): ApprovalVoiceSubscription? = synchronized(lock) {
        if (expectedGeneration != generation) return@synchronized null
        cancellations.add(cancel)
        ApprovalVoiceSubscription { synchronized(lock) { cancellations.remove(cancel) } }
    }

    fun cancelAll(reason: ApprovalVoiceRejection = ApprovalVoiceRejection.CONFIGURATION_CHANGED) {
        val active = synchronized(lock) {
            generation += 1L
            cancellations.toList().also { cancellations.clear() }
        }
        active.forEach { cancel ->
            runCatching { cancel(reason) }
        }
    }

    fun activeCount(): Int = synchronized(lock) { cancellations.size }

    private fun trackWithReason(cancel: (ApprovalVoiceRejection) -> Unit): ApprovalVoiceSubscription {
        synchronized(lock) { cancellations.add(cancel) }
        return ApprovalVoiceSubscription { synchronized(lock) { cancellations.remove(cancel) } }
    }
}
