package org.mobileagent.v2.app.acp

import java.io.InputStream
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

internal interface AgyAcpTransport {
    fun <T> request(
        method: String,
        path: String,
        body: String? = null,
        abort: AgyAcpAbort? = null,
        read: (status: Int, type: String?, input: () -> InputStream) -> T,
    ): T
}

internal class AgyAcpAbort {
    private var aborted = false
    private var closeSocket: (() -> Unit)? = null

    @Synchronized fun check() {
        if (aborted) throw InterruptedIOException()
    }

    fun attach(close: () -> Unit) {
        synchronized(this) {
            if (!aborted) {
                closeSocket = close
                return
            }
        }
        runCatching(close)
        throw InterruptedIOException()
    }

    fun closeCurrentSocket() = closeSocket(markAborted = false)

    fun abort() = closeSocket(markAborted = true)

    private fun closeSocket(markAborted: Boolean) {
        val close = synchronized(this) {
            if (markAborted) aborted = true
            closeSocket.also { closeSocket = null }
        }
        close?.let { runCatching(it) }
    }
}

internal class AgyAcpHttpsTransport(
    private val settings: AgyAcpBridgeSettings,
    private val open: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
) : AgyAcpTransport {
    override fun <T> request(
        method: String,
        path: String,
        body: String?,
        abort: AgyAcpAbort?,
        read: (Int, String?, () -> InputStream) -> T,
    ): T {
        if (!settings.configured) throw AgyAcpException(AgyAcpFailure.AUTH)
        abort?.check()
        val connection = try {
            open(URI.create(settings.baseUrl + path))
        } catch (_: Exception) {
            throw AgyAcpException(AgyAcpFailure.CONNECTION)
        }
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 8_000
            connection.readTimeout = when {
                abort != null -> 45_000 // Bridge pings every 15 seconds while a turn is active.
                method == "POST" && path == "/acp/sessions" -> 50_000 // initialize (20 s) + session/new (25 s).
                else -> 8_000
            }
            connection.requestMethod = method
            if (abort != null) connection.sslSocketFactory = AbortableTlsFactory(connection.sslSocketFactory, abort)
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty("Authorization", "Bearer ${settings.token}")
            connection.setRequestProperty("Accept", if (abort == null) "application/json" else "text/event-stream")
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            abort?.check()
            val status = connection.responseCode
            return read(status, connection.contentType) { connection.inputStream }
        } catch (_: InterruptedIOException) {
            throw AgyAcpException(AgyAcpFailure.CONNECTION)
        } catch (safe: AgyAcpException) {
            throw safe
        } catch (_: Exception) {
            // Some platform exceptions include URLs or HTTP headers. Do not retain their causes.
            throw AgyAcpException(AgyAcpFailure.CONNECTION)
        } finally {
            abort?.closeCurrentSocket()
            runCatching { connection.disconnect() }
        }
    }
}

/** Closing the underlying socket wakes a blocked SSE read without waiting on URLConnection's read lock. */
private class AbortableTlsFactory(
    private val delegate: SSLSocketFactory,
    private val abort: AgyAcpAbort,
) : SSLSocketFactory() {
    private fun Socket.track(): Socket = apply { abort.attach(::close) }
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    override fun createSocket(): Socket = delegate.createSocket().track()
    override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        delegate.createSocket(socket, host, port, autoClose).apply { abort.attach(socket::close) }
    override fun createSocket(host: String, port: Int): Socket = delegate.createSocket(host, port).track()
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        delegate.createSocket(host, port, local, localPort).track()
    override fun createSocket(host: InetAddress, port: Int): Socket = delegate.createSocket(host, port).track()
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        delegate.createSocket(host, port, local, localPort).track()
}
