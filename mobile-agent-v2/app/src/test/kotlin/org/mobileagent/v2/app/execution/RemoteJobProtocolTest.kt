package org.mobileagent.v2.app.execution

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RemoteJobProtocolTest {
    private val protocol = RemoteJobProtocol()
    private val message = RemoteJobMessage(1, RemoteMessageType.SUBMIT, "job-1", "principal-1", "idem", "digest",
        4, JobStatus.QUEUED, 1234)

    @Test
    fun roundTripsVersionedLengthFramedMessages() {
        val decoded = protocol.decode(protocol.encode(message), "job-1", "principal-1")
        assertEquals(message, decoded)
    }

    @Test
    fun rejectsInvalidLengthUnknownVersionWrongJobAndCrossPrincipal() {
        assertThrows(IllegalArgumentException::class.java) { protocol.decode(byteArrayOf(0, 0, 0, 99), "job-1", "principal-1") }
        val encoded = protocol.encode(message)
        val unknownVersion = encoded.copyOf().also { it[7] = 9 }
        assertThrows(IllegalArgumentException::class.java) { protocol.decode(unknownVersion, "job-1", "principal-1") }
        assertThrows(IllegalArgumentException::class.java) { protocol.decode(encoded, "other", "principal-1") }
        assertThrows(IllegalArgumentException::class.java) { protocol.decode(encoded, "job-1", "other") }
    }
}
