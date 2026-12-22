package org.mobileagent.v2.app.execution

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class ExecutionTransportException(val code: String) : IOException("Execution transport failed: $code")

class TermuxSshTransport(
    private val pty: TermuxPtyAdapter,
    private val builder: SshTmuxCommandBuilder,
    private val protocol: RemoteJobProtocol = RemoteJobProtocol(),
    private val hostFor: (ExecutionIntent) -> ApprovedHostConfig?,
    private val pathFor: (ExecutionIntent) -> String?,
    private val timeoutMillis: Long = 20_000,
) : PtySshTransport {
    private val active: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val responseTypes = mapOf(
        RemoteMessageType.SUBMIT to setOf(RemoteMessageType.STATUS, RemoteMessageType.RESULT),
        RemoteMessageType.STATUS to setOf(RemoteMessageType.STATUS, RemoteMessageType.RESULT),
        RemoteMessageType.RESULT to setOf(RemoteMessageType.RESULT),
        RemoteMessageType.CANCEL to setOf(RemoteMessageType.STATUS, RemoteMessageType.RESULT),
        RemoteMessageType.RENEW to setOf(RemoteMessageType.STATUS, RemoteMessageType.RESULT),
    )

    override fun send(argv: List<String>, stdin: ByteArray): TransportReceipt {
        val request = try { protocol.decode(stdin, expectedJobIdFrom(stdin), expectedPrincipalFrom(stdin)) }
        catch (_: Exception) { throw ExecutionTransportException("INVALID_REQUEST") }
        val intent = intents[request.jobId] ?: throw ExecutionTransportException("UNKNOWN_JOB")
        val host = hostFor(intent) ?: throw ExecutionTransportException("UNKNOWN_HOST")
        val cwd = pathFor(intent) ?: throw ExecutionTransportException("INVALID_WORKSPACE")
        val built = try { builder.build(host, intent, cwd) } catch (_: Exception) { throw ExecutionTransportException("INVALID_SSH_CONFIG") }
        if (argv != built.argv) throw ExecutionTransportException("ARGV_MISMATCH")
        val handle = "ssh-${request.jobId}-${System.nanoTime()}"
        active.add(handle)
        try {
            val result = pty.execute(handle, built.argv, stdin, timeoutMillis) { Thread.currentThread().isInterrupted }
            if (result.timedOut) throw ExecutionTransportException("TIMEOUT")
            if (result.cancelled) throw ExecutionTransportException("CANCELLED")
            if (result.exitCode != 0) throw ExecutionTransportException("SSH_EXIT")
            if (result.truncated) throw ExecutionTransportException("FRAME_TOO_LARGE")
            if (result.stdout.size < 4) throw ExecutionTransportException("EOF")
            val declaredLength = java.nio.ByteBuffer.wrap(result.stdout, 0, 4).int
            if (declaredLength > RemoteJobProtocol.MAX_FRAME_BYTES) throw ExecutionTransportException("FRAME_TOO_LARGE")
            val response = try { protocol.decode(result.stdout, request.jobId, request.principalId) }
            catch (_: Exception) { throw ExecutionTransportException("INVALID_RESPONSE") }
            if (response.type !in responseTypes.getValue(request.type)) throw ExecutionTransportException("UNEXPECTED_RESPONSE")
            return TransportReceipt(true, result.exitCode, result.stdout)
        } finally { active.remove(handle) }
    }

    override fun close(jobId: String) { active.filter { it.startsWith("ssh-$jobId-") }.forEach(pty::cancel) }
    fun cancelAll() { active.toList().forEach(pty::cancel) }

    private val intents: MutableMap<String, ExecutionIntent> = ConcurrentHashMap()
    fun registerIntent(intent: ExecutionIntent) { intents[intent.jobId] = intent }
    fun forgetIntent(jobId: String) { intents.remove(jobId) }

    private fun expectedJobIdFrom(frame: ByteArray): String = frame.stringField(0)
    private fun expectedPrincipalFrom(frame: ByteArray): String = frame.stringField(1)
    private fun ByteArray.stringField(index: Int): String = try {
        val input = DataInputStream(ByteArrayInputStream(this))
        val size = input.readInt(); require(size in 1..RemoteJobProtocol.MAX_FRAME_BYTES)
        input.readInt(); input.readUnsignedByte()
        var value = ""
        for (i in 0..index) {
            val n = input.readInt(); require(n in 1..RemoteJobProtocol.MAX_FIELD_BYTES)
            val bytes = ByteArray(n); input.readFully(bytes)
            value = bytes.toString(Charsets.UTF_8)
        }
        value
    } catch (_: Exception) { throw ExecutionTransportException("INVALID_REQUEST") }
}
