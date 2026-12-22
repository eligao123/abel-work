package org.mobileagent.v2.app.execution

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets

enum class RemoteMessageType { SUBMIT, STATUS, RESULT, CANCEL, RENEW }

data class RemoteJobMessage(
    val version: Int,
    val type: RemoteMessageType,
    val jobId: String,
    val principalId: String,
    val idempotencyKey: String,
    val requestDigest: String,
    val stateVersion: Long,
    val status: JobStatus?,
    val leaseExpiresAtEpochMillis: Long,
)

class RemoteJobProtocol(
    private val expectedVersion: Int = VERSION,
    private val maxFrameBytes: Int = MAX_FRAME_BYTES,
) {
    fun encode(message: RemoteJobMessage): ByteArray {
        require(message.version == expectedVersion) { "unsupported protocol version" }
        require(message.jobId.isNotBlank() && message.principalId.isNotBlank()) { "missing message identity" }
        val bodyBytes = ByteArrayOutputStream()
        DataOutputStream(bodyBytes).use { out ->
            out.writeInt(message.version)
            out.writeByte(message.type.ordinal)
            out.writeString(message.jobId)
            out.writeString(message.principalId)
            out.writeString(message.idempotencyKey)
            out.writeString(message.requestDigest)
            out.writeLong(message.stateVersion)
            out.writeInt(message.status?.ordinal ?: -1)
            out.writeLong(message.leaseExpiresAtEpochMillis)
        }
        val body = bodyBytes.toByteArray()
        require(body.size <= maxFrameBytes) { "frame too large" }
        val frame = ByteArrayOutputStream()
        DataOutputStream(frame).use { out -> out.writeInt(body.size); out.write(body) }
        return frame.toByteArray()
    }

    fun decode(frame: ByteArray, expectedJobId: String, expectedPrincipalId: String): RemoteJobMessage {
        require(frame.size >= 4) { "truncated frame header" }
        val input = DataInputStream(ByteArrayInputStream(frame))
        val length = input.readInt()
        require(length in 1..maxFrameBytes && length == frame.size - 4) { "invalid frame length" }
        val body = ByteArray(length)
        input.readFully(body)
        val message = DataInputStream(ByteArrayInputStream(body)).use { data ->
            val version = data.readInt()
            require(version == expectedVersion) { "unsupported protocol version" }
            val typeOrdinal = data.readUnsignedByte()
            require(typeOrdinal in RemoteMessageType.entries.indices) { "unknown message type" }
            val jobId = data.readString()
            val principal = data.readString()
            val key = data.readString()
            val digest = data.readString()
            val stateVersion = data.readLong()
            val statusOrdinal = data.readInt()
            val status = if (statusOrdinal == -1) null else JobStatus.entries.getOrNull(statusOrdinal)
                ?: throw IllegalArgumentException("unknown job status")
            val lease = data.readLong()
            require(data.available() == 0) { "trailing frame bytes" }
            RemoteJobMessage(version, RemoteMessageType.entries[typeOrdinal], jobId, principal, key, digest, stateVersion, status, lease)
        }
        require(message.jobId.isNotBlank() && message.principalId.isNotBlank()) { "missing message identity" }
        require(message.jobId == expectedJobId) { "job id mismatch" }
        require(message.principalId == expectedPrincipalId) { "principal mismatch" }
        return message
    }

    private fun DataOutputStream.writeString(value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= MAX_FIELD_BYTES) { "field too large" }
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readString(): String {
        val length = readInt()
        require(length in 0..MAX_FIELD_BYTES && length <= available()) { "invalid field length" }
        val bytes = ByteArray(length)
        readFully(bytes)
        val decoder = StandardCharsets.UTF_8.newDecoder()
        return decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }

    companion object {
        const val VERSION: Int = 1
        const val MAX_FRAME_BYTES: Int = 65_536
        const val MAX_FIELD_BYTES: Int = 8_192
    }
}
