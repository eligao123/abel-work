package org.mobileagent.v2.app.node

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Timeout(10)
class EmbeddedNodeHealthTest {
    @TempDir
    lateinit var filesDir: File

    @Test
    fun sendsBearerToIpv4LoopbackAndChecksHealthOffTheCallingThread() {
        val native = NativeFixture()
        val socket = TestSocket(response(200, """{"status":"ok","version":"0.1.0","running":true}"""))
        val result = client(native) { socket }.healthCheck().get()

        assertEquals(EmbeddedNodeHealthResult.Healthy(9240, "0.1.0"), result)
        assertNotSame(Thread.currentThread(), socket.connectThread)
        assertEquals("127.0.0.1", socket.address.address.hostAddress)
        assertEquals(9240, socket.address.port)
        assertEquals(1_000, socket.connectTimeout)
        assertEquals(2_000, socket.readTimeout)
        val head = socket.written.toString(Charsets.US_ASCII.name()).split("\r\n")
        assertEquals("GET /healthz HTTP/1.1", head.first())
        assertTrue("Authorization: Bearer " + native.token in head)
        assertTrue("Content-Length: 0" in head)
        assertEquals("", head.last())
    }

    @Test
    fun reportsUnavailableNodeAndRefusedConnection() {
        val unavailable = client(NativeFixture(-1)) { error("socket opened before node started") }
        assertEquals(
            EmbeddedNodeHealthResult.Failed(EmbeddedNodeHealthResult.Failure.NODE_UNAVAILABLE),
            unavailable.healthCheck().get(),
        )

        val socket = object : TestSocket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                throw ConnectException("fixture connection refused")
            }
        }
        assertEquals(
            EmbeddedNodeHealthResult.Failed(EmbeddedNodeHealthResult.Failure.IO_ERROR),
            client { socket }.healthCheck().get(),
        )
    }

    @Test
    fun reportsReadAndConnectTimeouts() {
        val readTimeout = 45
        val stalledRead = object : TestSocket() {
            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int = throw SocketTimeoutException("fixture read timed out")
            }
        }
        assertEquals(
            EmbeddedNodeHealthResult.Failed(EmbeddedNodeHealthResult.Failure.TIMEOUT),
            client(timeouts = EmbeddedNodeTimeouts(readMillis = readTimeout)) { stalledRead }.healthCheck().get(),
        )
        assertEquals(readTimeout, stalledRead.readTimeout)

        val stalledConnect = object : TestSocket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                throw SocketTimeoutException("fixture connect timed out")
            }
        }
        assertEquals(
            EmbeddedNodeHealthResult.Failed(EmbeddedNodeHealthResult.Failure.TIMEOUT),
            client { stalledConnect }.healthCheck().get(),
        )
    }

    @Test
    fun closesAStalledWriteAndReportsTimeout() {
        val closed = CountDownLatch(1)
        val socket = object : TestSocket() {
            override fun getOutputStream(): OutputStream = object : OutputStream() {
                override fun write(byte: Int) {
                    closed.await()
                    throw SocketException("fixture socket closed")
                }
            }

            override fun getInputStream(): InputStream = error("read followed a timed-out write")

            override fun close() {
                closed.countDown()
                super.close()
            }
        }
        val result = client(timeouts = EmbeddedNodeTimeouts(writeMillis = 50)) { socket }
            .healthCheck().get(2, TimeUnit.SECONDS)
        assertEquals(EmbeddedNodeHealthResult.Failed(EmbeddedNodeHealthResult.Failure.TIMEOUT), result)
        assertTrue(socket.isClosed)
    }

    @Test
    fun returnsHttpRejectionsAndRejectsInvalidHealthPayloads() {
        val rejected = TestSocket(response(503, """{"error":"starting"}"""))
        assertEquals(EmbeddedNodeHealthResult.Rejected(503, "starting"), client { rejected }.healthCheck().get())

        val invalid = TestSocket(response(200, """{"status":"ok","version":"0.1.0","running":false}"""))
        assertEquals(
            EmbeddedNodeHealthResult.Failed(EmbeddedNodeHealthResult.Failure.INVALID_RESPONSE),
            client { invalid }.healthCheck().get(),
        )
    }

    @Test
    fun retainsTheSessionWhenStopFailsSoCleanupCanRetry() {
        val native = NativeFixture()
        val client = client(native) {
            TestSocket(response(200, """{"status":"ok","version":"0.1.0","running":true}"""))
        }
        assertEquals(EmbeddedNodeHealthResult.Healthy(9240, "0.1.0"), client.healthCheck().get())
        native.allowStop = false
        client.stopIf { true }
        assertTrue(native.isRunning())
        native.allowStop = true
        client.stopIf { true }
        assertFalse(native.isRunning())
    }

    private fun client(
        native: NativeFixture = NativeFixture(),
        timeouts: EmbeddedNodeTimeouts = EmbeddedNodeTimeouts(),
        socketFactory: () -> Socket,
    ) = DefaultEmbeddedNodeClient(filesDir, native, timeouts, socketFactory)

    private fun response(status: Int, body: String): ByteArray {
        val length = body.encodeToByteArray().size
        return "HTTP/1.1 $status Test\r\nContent-Length: $length\r\n\r\n$body".encodeToByteArray()
    }

    private open class TestSocket(private val response: ByteArray = ByteArray(0)) : Socket() {
        val written = ByteArrayOutputStream()
        lateinit var address: InetSocketAddress
        lateinit var connectThread: Thread
        var connectTimeout = 0
        var readTimeout = 0

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            address = endpoint as InetSocketAddress
            connectThread = Thread.currentThread()
            connectTimeout = timeout
        }

        override fun setSoTimeout(timeout: Int) {
            readTimeout = timeout
        }

        override fun getOutputStream(): OutputStream = written
        override fun getInputStream(): InputStream = response.inputStream()
    }

    private class NativeFixture(private val assignedPort: Int = 9240) : EmbeddedNodeNative {
        lateinit var token: String
        var allowStop = true
        private var running = false

        override fun start(dataDir: String, worldModelPath: String, port: Int, token: String): Int {
            this.token = token
            running = assignedPort > 0
            return assignedPort
        }

        override fun stop(): Boolean {
            if (!allowStop) return false
            running = false
            return true
        }

        override fun isRunning(): Boolean = running
    }
}
