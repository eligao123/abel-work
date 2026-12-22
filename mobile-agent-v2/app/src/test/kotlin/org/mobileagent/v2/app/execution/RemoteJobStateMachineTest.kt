package org.mobileagent.v2.app.execution

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Instant

class RemoteJobStateMachineTest {
    private val intent = ExecutionIntent("job-1", "principal", "idem", "digest", ExecutionSurface.REMOTE_HOST, "host", 1, "host.example", 22, "workspace", "app",
        "template", emptyList(), 60, Instant.ofEpochMilli(10_000))

    @Test
    fun persistsIntentBeforeSubmitAndReusesOriginalJobForIdempotentRetry() {
        val store = MemoryStore()
        var sends = 0
        val machine = machine(store, sender = { command, bytes ->
            assertNotNull(store.load("job-1"), "intent must be durable before transport send")
            sends++
            response(command, bytes, JobStatus.QUEUED, 1)
        })
        assertEquals(JobStatus.QUEUED, machine.submit(intent).status)
        assertEquals(JobStatus.QUEUED, machine.submit(intent.copy(jobId = "different-job")).status)
        assertEquals(1, sends)
        assertEquals("job-1", store.load("job-1")?.intent?.jobId)
    }

    @Test
    fun rejectsSameKeyDifferentDigestAndIgnoresOutOfOrderAndTerminalRegression() {
        val store = MemoryStore()
        val machine = machine(store, sender = { command, bytes -> response(command, bytes, JobStatus.RUNNING, 2) })
        machine.submit(intent)
        assertEquals(JobStatus.CONFLICT, machine.submit(intent.copy(jobId = "job-2", requestDigest = "other")).status)
        val terminal = machine.applyRemoteUpdate(remote(JobStatus.SUCCEEDED, 3))
        assertEquals(JobStatus.SUCCEEDED, terminal?.status)
        assertEquals(JobStatus.SUCCEEDED, machine.applyRemoteUpdate(remote(JobStatus.RUNNING, 2))?.status)
    }

    @Test
    fun preservesUnknownStopStateAcrossDisconnectAndMarksRemoteRestartLost() {
        val store = MemoryStore()
        val machine = machine(store, sender = { _, _ -> TransportReceipt(false, null) })
        assertEquals(JobStatus.SUBMIT_UNKNOWN, machine.submit(intent).status)
        assertEquals(JobStatus.DISCONNECTED, machine.onDisconnected("job-1")?.status)
        val lost = machine.onRemoteRestart("job-1")
        assertEquals(JobStatus.LOST, lost?.status)
        assertEquals(JobStatus.LOST, machine.applyRemoteUpdate(remote(JobStatus.RUNNING, 5))?.status)
    }

    @Test
    fun cancelAndHardDeadlineRemainUnconfirmedUntilRemoteTerminalReceipt() {
        val store = MemoryStore()
        var scheduled: (() -> Unit)? = null
        val machine = machine(
            store,
            sender = { _, _ -> TransportReceipt(false, null) },
            schedule = { _, action -> scheduled = action },
        )
        machine.submit(intent)
        assertEquals(JobStatus.STOP_REQUESTED_UNCONFIRMED, machine.cancel("job-1")?.status)
        scheduled?.invoke()
        assertEquals(JobStatus.STOP_REQUESTED_UNCONFIRMED, store.load("job-1")?.result?.status)
    }

    private fun machine(
        store: MemoryStore,
        sender: (List<String>, ByteArray) -> TransportReceipt,
        schedule: (Long, () -> Unit) -> Unit = { _, _ -> },
    ): RemoteJobStateMachine {
        val protocol = RemoteJobProtocol()
        return RemoteJobStateMachine(store, ExecutionClock { Instant.ofEpochMilli(10_000) },
            ExecutionScheduler { delay, action -> schedule(delay, action); CancelHandle {} },
            object : PtySshTransport {
                override fun send(argv: List<String>, stdin: ByteArray): TransportReceipt = sender(argv, stdin)
                override fun close(jobId: String) = Unit
            }, protocol, { listOf("ssh", it.jobId) })
    }

    private fun response(command: List<String>, bytes: ByteArray, status: JobStatus, version: Long): TransportReceipt {
        val request = RemoteJobProtocol().decode(bytes, command.last(), "principal")
        return TransportReceipt(true, 0, RemoteJobProtocol().encode(request.copy(type = RemoteMessageType.RESULT, status = status, stateVersion = version)))
    }

    private fun remote(status: JobStatus, version: Long): RemoteJobMessage = RemoteJobMessage(
        1, RemoteMessageType.RESULT, intent.jobId, intent.principalId, intent.idempotencyKey, intent.requestDigest, version, status, 0,
    )

    private class MemoryStore : ExecutionStore {
        private val records: MutableMap<String, StoredExecution> = mutableMapOf()
        override fun findByIdempotencyKey(principalId: String, key: String): StoredExecution? =
            records.values.firstOrNull { it.intent.principalId == principalId && it.intent.idempotencyKey == key }
        override fun saveIntent(intent: ExecutionIntent): Boolean { records[intent.jobId] = StoredExecution(intent, null); return true }
        override fun saveState(result: StructuredExecutionResult): Boolean {
            val current = records[result.jobId] ?: return false
            records[result.jobId] = current.copy(result = result)
            return true
        }
        override fun load(jobId: String): StoredExecution? = records[jobId]
    }
}
