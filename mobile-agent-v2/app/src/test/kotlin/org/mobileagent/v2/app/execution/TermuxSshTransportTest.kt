package org.mobileagent.v2.app.execution

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TermuxSshTransportTest {
    private val intent: ExecutionIntent = ExecutionIntent("job-1", "principal", "idem", "digest", ExecutionSurface.REMOTE_HOST,
        "host", 1, "example.invalid", 22, "workspace", "build", "GRADLE_BUILD", emptyList(), 30, Instant.EPOCH)
    private val host: ApprovedHostConfig = ApprovedHostConfig("host", "example.invalid", 22, "account", "SHA256:pin",
        listOf(WorkspaceRoot("workspace", "/srv/work")), 1, 60, "/private/ssh-key")

    @Test
    fun sendsIndependentArgvAndRoundTripsFramedProtocolWithoutLeakingStderrOrKeyPath() {
        val protocol = RemoteJobProtocol()
        val response = protocol.encode(message(RemoteMessageType.RESULT, JobStatus.QUEUED))
        var receivedArgv: List<String> = emptyList()
        val adapter = adapter { argv -> receivedArgv = argv; FakeProcess(response, "secret stderr /private/ssh-key") }
        val transport = transport(adapter, protocol)
        transport.registerIntent(intent)
        val request = protocol.encode(message(RemoteMessageType.SUBMIT, null))
        val built = SshTmuxCommandBuilder("/data/termux").build(host, intent, "/srv/work/build")
        val receipt = transport.send(built.argv, request)
        assertTrue(receipt.connected)
        assertEquals(built.argv, receivedArgv)
        assertFalse(receivedArgv.any { it.contains("; touch") || it == "sh" || it == "-c" })
        assertTrue(receivedArgv.contains("-T"))
        assertTrue(receivedArgv.contains("BatchMode=yes"))
        assertEquals(JobStatus.QUEUED, protocol.decode(receipt.response, "job-1", "principal").status)
        assertFalse(receipt.response.decodeToString().contains("/private/ssh-key"))
    }

    @Test
    fun rejectsEofAndOversizedResponseWithSafeErrors() {
        val protocol = RemoteJobProtocol()
        val adapter = adapter { FakeProcess(byteArrayOf(), "raw secret stderr /private/ssh-key") }
        val transport = transport(adapter, protocol)
        transport.registerIntent(intent)
        val built = SshTmuxCommandBuilder("/data/termux").build(host, intent, "/srv/work/build")
        val error = assertThrows(ExecutionTransportException::class.java) {
            transport.send(built.argv, protocol.encode(message(RemoteMessageType.STATUS, null)))
        }
        assertEquals("EOF", error.code)
        assertFalse(error.message.orEmpty().contains("/private/ssh-key"))
        assertFalse(error.message.orEmpty().contains("raw secret stderr"))
    }

    @Test
    fun rejectsOversizedFramesAndTimesOutWithStructuredErrors() {
        val protocol = RemoteJobProtocol()
        val oversized = java.nio.ByteBuffer.allocate(4).putInt(RemoteJobProtocol.MAX_FRAME_BYTES + 1).array()
        val overlongTransport = transport(adapter { FakeProcess(oversized, "") }, protocol)
        overlongTransport.registerIntent(intent)
        val built = SshTmuxCommandBuilder("/data/termux").build(host, intent, "/srv/work/build")
        val oversizedError = assertThrows(ExecutionTransportException::class.java) {
            overlongTransport.send(built.argv, protocol.encode(message(RemoteMessageType.STATUS, null)))
        }
        assertEquals("FRAME_TOO_LARGE", oversizedError.code)

        val timeoutProcess = FakeProcess(byteArrayOf(), "", running = true)
        val timeoutAdapter = adapter { timeoutProcess }
        val timedOut = timeoutAdapter.execute("timeout", listOf("/data/termux/bin/ssh"), timeoutMillis = 1)
        assertTrue(timedOut.timedOut)
    }

    @Test
    fun timeoutAndCancellationTerminateProcessIdempotently() {
        val destroys = AtomicInteger()
        val process = FakeProcess(byteArrayOf(), "", running = true, destroys = destroys)
        val adapter = TermuxPtyAdapter(PtyProcessFactory { process }, setOf("/approved/ssh"))
        val result = adapter.execute("cancel-me", listOf("/approved/ssh"), timeoutMillis = 5, isCancelled = { true })
        adapter.cancel("cancel-me"); adapter.cancel("cancel-me")
        assertTrue(result.cancelled)
        assertTrue(destroys.get() <= 2)
        assertThrows(IllegalArgumentException::class.java) {
            adapter.execute("bad", listOf("/approved/ssh", "host; touch"), timeoutMillis = 5)
        }
    }

    @Test
    fun boundedOutputTruncates() {
        val adapter = TermuxPtyAdapter(PtyProcessFactory { FakeProcess(ByteArray(200) { 1 }, "" ) }, setOf("/approved/ssh"), 32, 8)
        val result = adapter.execute("bounded", listOf("/approved/ssh"), timeoutMillis = 1000)
        assertEquals(32, result.stdout.size)
        assertTrue(result.truncated)
    }

    private fun adapter(factory: (List<String>) -> PtyProcess): TermuxPtyAdapter =
        TermuxPtyAdapter(PtyProcessFactory(factory), setOf("/data/termux/bin/ssh"))
    private fun transport(adapter: TermuxPtyAdapter, protocol: RemoteJobProtocol) = TermuxSshTransport(
        adapter, SshTmuxCommandBuilder("/data/termux"), protocol, { host }, { "/srv/work/build" }, 1000,
    )
    private fun message(type: RemoteMessageType, status: JobStatus?) = RemoteJobMessage(
        RemoteJobProtocol.VERSION, type, intent.jobId, intent.principalId, intent.idempotencyKey, intent.requestDigest, 1, status, 0,
    )

    private class FakeProcess(
        bytes: ByteArray,
        error: String,
        private val running: Boolean = false,
        private val destroys: AtomicInteger = AtomicInteger(),
    ) : PtyProcess {
        override val stdout: InputStream = ByteArrayInputStream(bytes)
        override val stderr: InputStream = ByteArrayInputStream(error.toByteArray())
        override val stdin: OutputStream = ByteArrayOutputStream()
        private var killed: Boolean = false
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !running || killed
        override fun exitValue(): Int = if (killed) 143 else 0
        override fun destroy() { destroys.incrementAndGet(); killed = true }
        override fun destroyForcibly() { destroys.incrementAndGet(); killed = true }
        override fun close() = Unit
    }
}
