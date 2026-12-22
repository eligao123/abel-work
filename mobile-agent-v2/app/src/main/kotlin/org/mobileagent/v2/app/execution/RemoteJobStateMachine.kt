package org.mobileagent.v2.app.execution

import java.time.Duration
import java.time.Instant

class RemoteJobStateMachine(
    private val store: ExecutionStore,
    private val clock: ExecutionClock,
    private val scheduler: ExecutionScheduler,
    private val transport: PtySshTransport,
    private val protocol: RemoteJobProtocol,
    private val commandFor: (ExecutionIntent) -> List<String>,
) {
    private val deadlineHandles: MutableMap<String, CancelHandle> = mutableMapOf()

    fun submit(intent: ExecutionIntent): StructuredExecutionResult {
        val prior = store.findByIdempotencyKey(intent.principalId, intent.idempotencyKey)
        if (prior != null) {
            if (prior.intent.requestDigest != intent.requestDigest) return persist(intent, JobStatus.CONFLICT, 0, "idempotency conflict")
            return prior.result ?: result(intent, JobStatus.SUBMIT_UNKNOWN, 0, "submission outcome unknown")
        }
        val initial = StructuredExecutionResult(intent.jobId, JobStatus.INTENT_PERSISTED, 0, updatedAt = clock.now())
        require(store.saveIntent(intent) && store.saveState(initial)) { "execution intent persistence failed" }
        val hardDeadline = intent.createdAt.plusSeconds(intent.timeoutSeconds)
        val delay = Duration.between(clock.now(), hardDeadline).toMillis().coerceAtLeast(0)
        deadlineHandles[intent.jobId] = scheduler.schedule(delay) { onHardDeadline(intent.jobId) }
        return send(intent, RemoteMessageType.SUBMIT, JobStatus.SUBMIT_UNKNOWN)
    }

    fun query(jobId: String): StructuredExecutionResult? {
        val stored = store.load(jobId) ?: return null
        return send(stored.intent, RemoteMessageType.STATUS, JobStatus.DISCONNECTED)
    }

    fun fetchResult(jobId: String): StructuredExecutionResult? {
        val stored = store.load(jobId) ?: return null
        return send(stored.intent, RemoteMessageType.RESULT, JobStatus.DISCONNECTED)
    }

    fun cancel(jobId: String): StructuredExecutionResult? {
        val stored = store.load(jobId) ?: return null
        val current = stored.result ?: result(stored.intent, JobStatus.INTENT_PERSISTED, 0, "")
        if (isTerminal(current.status)) return current
        persist(stored.intent, JobStatus.STOP_REQUESTED_UNCONFIRMED, current.stateVersion, "stop request awaiting confirmation")
        return send(stored.intent, RemoteMessageType.CANCEL, JobStatus.STOP_REQUESTED_UNCONFIRMED)
    }

    fun renew(jobId: String, leaseExpiresAtEpochMillis: Long): StructuredExecutionResult? {
        val stored = store.load(jobId) ?: return null
        val now = clock.now().toEpochMilli()
        val hardDeadline = stored.intent.createdAt.plusSeconds(stored.intent.timeoutSeconds).toEpochMilli()
        if (now >= hardDeadline) {
            return onHardDeadline(jobId)
        }
        if (leaseExpiresAtEpochMillis <= now || leaseExpiresAtEpochMillis > hardDeadline) return stored.result
        return send(stored.intent, RemoteMessageType.RENEW, JobStatus.DISCONNECTED, leaseExpiresAtEpochMillis)
    }

    fun onDisconnected(jobId: String): StructuredExecutionResult? {
        val stored = store.load(jobId) ?: return null
        val old = stored.result
        val status = if (old?.status == JobStatus.STOP_REQUESTED_UNCONFIRMED) JobStatus.STOP_REQUESTED_UNCONFIRMED else JobStatus.DISCONNECTED
        return persist(stored.intent, status, old?.stateVersion ?: 0, "connection lost")
    }

    fun onRemoteRestart(jobId: String): StructuredExecutionResult? {
        val stored = store.load(jobId) ?: return null
        val old = stored.result ?: return persist(stored.intent, JobStatus.LOST, 0, "remote job unavailable after restart")
        if (isTerminal(old.status)) return old
        return persist(stored.intent, JobStatus.LOST, old.stateVersion + 1, "remote job unavailable after restart")
    }

    fun applyRemoteUpdate(message: RemoteJobMessage): StructuredExecutionResult? {
        val stored = store.load(message.jobId) ?: return null
        if (stored.intent.principalId != message.principalId || stored.intent.jobId != message.jobId) return null
        if (stored.intent.idempotencyKey != message.idempotencyKey || stored.intent.requestDigest != message.requestDigest) return null
        val current = stored.result
        if (current != null && (message.stateVersion <= current.stateVersion || isTerminal(current.status))) return current
        val nextStatus = message.status ?: return current
        val now = clock.now().toEpochMilli()
        val hardDeadline = stored.intent.createdAt.plusSeconds(stored.intent.timeoutSeconds).toEpochMilli()
        val leaseDeadline = current?.leaseExpiresAtEpochMillis?.takeIf { it > 0 }
        if (!isTerminal(nextStatus) && current?.status == JobStatus.STOP_REQUESTED_UNCONFIRMED) return current
        if (!isTerminal(nextStatus) && (now >= hardDeadline || leaseDeadline != null && now >= leaseDeadline)) {
            return onHardDeadline(message.jobId)
        }
        if (!isAllowedTransition(current?.status, nextStatus)) return current
        val leaseExpiry = message.leaseExpiresAtEpochMillis.takeIf { it > 0 }?.let { minOf(it, hardDeadline) }
            ?: current?.leaseExpiresAtEpochMillis ?: 0
        val updated = StructuredExecutionResult(message.jobId, nextStatus, message.stateVersion,
            leaseExpiresAtEpochMillis = leaseExpiry, updatedAt = clock.now())
        store.saveState(updated)
        if (isTerminal(nextStatus)) deadlineHandles.remove(message.jobId)?.cancel()
        return updated
    }

    private fun send(
        intent: ExecutionIntent,
        type: RemoteMessageType,
        fallback: JobStatus,
        leaseExpiresAtEpochMillis: Long = 0,
    ): StructuredExecutionResult {
        val message = RemoteJobMessage(
            RemoteJobProtocol.VERSION, type, intent.jobId, intent.principalId, intent.idempotencyKey,
            intent.requestDigest, store.load(intent.jobId)?.result?.stateVersion ?: 0, null, leaseExpiresAtEpochMillis,
        )
        return try {
            val receipt = transport.send(commandFor(intent), protocol.encode(message))
            if (!receipt.connected) return persist(intent, fallback, message.stateVersion, "transport unavailable")
            val response = protocol.decode(receipt.response, intent.jobId, intent.principalId)
            applyRemoteUpdate(response) ?: persist(intent, fallback, message.stateVersion, "remote response unavailable")
        } catch (_: Exception) {
            val safe = if (type == RemoteMessageType.CANCEL) JobStatus.STOP_REQUESTED_UNCONFIRMED else fallback
            persist(intent, safe, message.stateVersion, "transport operation failed")
        }
    }

    private fun onHardDeadline(jobId: String): StructuredExecutionResult {
        val stored = requireNotNull(store.load(jobId))
        val current = stored.result
        if (current != null && isTerminal(current.status)) return current
        if (current?.status == JobStatus.STOP_REQUESTED_UNCONFIRMED) return current
        persist(stored.intent, JobStatus.STOP_REQUESTED_UNCONFIRMED, current?.stateVersion ?: 0, "hard deadline reached")
        return send(stored.intent, RemoteMessageType.CANCEL, JobStatus.STOP_REQUESTED_UNCONFIRMED)
    }

    private fun persist(intent: ExecutionIntent, status: JobStatus, version: Long, safeSummary: String): StructuredExecutionResult {
        val updated = result(intent, status, version, safeSummary)
        store.saveState(updated)
        return updated
    }

    private fun result(intent: ExecutionIntent, status: JobStatus, version: Long, summary: String): StructuredExecutionResult =
        StructuredExecutionResult(intent.jobId, status, version, summary = summary,
            leaseExpiresAtEpochMillis = store.load(intent.jobId)?.result?.leaseExpiresAtEpochMillis ?: 0,
            updatedAt = clock.now())

    private fun isTerminal(status: JobStatus): Boolean = status in setOf(JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED, JobStatus.LOST, JobStatus.CONFLICT)

    private fun isAllowedTransition(from: JobStatus?, to: JobStatus): Boolean = when (from) {
        null, JobStatus.INTENT_PERSISTED, JobStatus.SUBMIT_UNKNOWN, JobStatus.DISCONNECTED -> to in setOf(JobStatus.QUEUED, JobStatus.RUNNING, JobStatus.CANCELLING, JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED, JobStatus.LOST)
        JobStatus.QUEUED -> to in setOf(JobStatus.RUNNING, JobStatus.CANCELLING, JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED, JobStatus.LOST)
        JobStatus.RUNNING -> to in setOf(JobStatus.CANCELLING, JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED, JobStatus.LOST)
        JobStatus.CANCELLING, JobStatus.STOP_REQUESTED_UNCONFIRMED -> to in setOf(JobStatus.CANCELLING, JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED, JobStatus.LOST)
        else -> false
    }
}
