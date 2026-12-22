package org.mobileagent.v2.app.voice

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber

/** Events delivered by a [VoiceWebSocketClient] transport to voice protocol plugins. */
interface VoiceWebSocketListener {
    fun onOpen()
    fun onTextMessage(text: String)
    fun onBinaryMessage(bytes: ByteArray) = Unit
    fun onClosed(code: Int, reason: String)
    fun onFailure(errorCode: String, message: String, httpStatus: Int? = null)
}

/** Injectable pure-JVM testable WebSocket client contract. */
interface VoiceWebSocketClient {
    fun isOpen(): Boolean
    fun connect(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int = 8_000,
        listener: VoiceWebSocketListener,
    ): Boolean

    fun sendText(text: String): Boolean
    fun sendBinary(bytes: ByteArray): Boolean
    fun close(code: Int = 1000, reason: String = "normal")
}

/** Result of a lightweight WSS handshake probe for the Settings "测试实时连接" button. */
data class VoiceHandshakeProbeResult(
    val ok: Boolean,
    val httpStatus: Int? = null,
    val latencyMs: Long = 0L,
    val detail: String,
)

/** Factory creating [VoiceWebSocketClient] instances (injectable in pure-JVM tests). */
fun interface VoiceWebSocketFactory {
    fun create(): VoiceWebSocketClient
}

/**
 * Zero-external-dependency pure-JDK RFC 6455 WSS (`wss://`) client over [SSLSocket].
 *
 * Implements:
 * - Strict TLS (`wss://` only) with HTTPS endpoint hostname verification (`HTTPS` algorithm)
 * - RFC 6455 HTTP/1.1 Upgrade handshake with `Sec-WebSocket-Key` / `Sec-WebSocket-Accept` validation
 * - Masked client text/binary/pong/close frames + fragmented server frame reassembly
 * - Automatic Pong reply on inbound Ping frames
 * - Sanitized error reporting (never echoes API keys or `Authorization` headers)
 */
class JdkWssWebSocketClient(
    private val sslSocketFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
) : VoiceWebSocketClient {
    private val writeLock = Any()
    private val open = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val random = SecureRandom()

    @Volatile
    private var socket: SSLSocket? = null
    @Volatile
    private var outStream: OutputStream? = null
    @Volatile
    private var readerThread: Thread? = null

    override fun isOpen(): Boolean = open.get() && !closed.get()

    override fun connect(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        listener: VoiceWebSocketListener,
    ): Boolean {
        val uri = try {
            validateWssUri(url)
        } catch (err: IllegalArgumentException) {
            listener.onFailure("INVALID_WS_URL", err.message ?: "invalid wss url", null)
            return false
        }

        val host = uri.host
        val port = if (uri.port > 0) uri.port else 443
        val rawPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val pathWithQuery = if (!uri.rawQuery.isNullOrEmpty()) "$rawPath?${uri.rawQuery}" else rawPath
        val hostHeader = if (uri.port > 0 && uri.port != 443) "$host:$port" else host
        val apiKeys = credentialValues(headers)

        val keyBytes = ByteArray(16).also(random::nextBytes)
        val wsKey = Base64.getEncoder().encodeToString(keyBytes)
        val expectedAccept = computeWebSocketAccept(wsKey)

        var tlsSocket: SSLSocket? = null
        try {
            tlsSocket = (sslSocketFactory.createSocket() as SSLSocket).apply {
                soTimeout = connectTimeoutMs.coerceAtLeast(1_000)
                val params: SSLParameters = sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                sslParameters = params
                connect(InetSocketAddress(host, port), connectTimeoutMs.coerceAtLeast(1_000))
                startHandshake()
            }

            val input = BufferedInputStream(tlsSocket.inputStream, 16_384)
            val output = tlsSocket.outputStream

            val handshake = buildString {
                append("GET ").append(pathWithQuery).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                for ((k, v) in headers) {
                    if (k.isBlank() || k.contains('\r') || k.contains('\n') || v.contains('\r') || v.contains('\n')) continue
                    append(k).append(": ").append(v).append("\r\n")
                }
                append("\r\n")
            }
            output.write(handshake.toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()

            val responseHead = readHttpHeaderBlock(input)
            val statusLine = responseHead.firstOrNull().orEmpty().trim().split(HTTP_WHITESPACE, limit = 3)
            val statusCode = statusLine.getOrNull(1)
                ?.takeIf { it.length == 3 }
                ?.toIntOrNull()
                ?.takeIf { it in 100..599 }
            if (statusCode != 101) {
                val detail = statusLine.getOrNull(2)?.let { sanitizeTransportError(it, *apiKeys) }
                    ?: "WebSocket 握手失败"
                runCatching { tlsSocket.close() }
                listener.onFailure(classifyHttpFailureCode(statusCode), detail, statusCode)
                return false
            }

            val respHeaders = parseHeaders(responseHead.drop(1))
            val accept = respHeaders["sec-websocket-accept"]?.trim()
            if (accept != expectedAccept) {
                runCatching { tlsSocket.close() }
                listener.onFailure("WS_HANDSHAKE_INVALID", "WebSocket Sec-WebSocket-Accept 校验失败", 101)
                return false
            }

            // Switch to continuous read mode after handshake succeeds.
            tlsSocket.soTimeout = 0
            socket = tlsSocket
            outStream = output
            closed.set(false)
            open.set(true)
            listener.onOpen()

            readerThread = Thread({
                readLoop(input, listener, apiKeys)
            }, "v2-voice-wss-read").apply {
                isDaemon = true
                start()
            }
            return true
        } catch (err: Exception) {
            runCatching { tlsSocket?.close() }
            val safeMsg = sanitizeTransportError(err.message ?: err::class.simpleName.orEmpty(), *apiKeys)
            listener.onFailure("WS_CONNECT_FAILED", safeMsg, null)
            return false
        }
    }

    override fun sendText(text: String): Boolean =
        sendFrame(OPCODE_TEXT, text.toByteArray(StandardCharsets.UTF_8))

    override fun sendBinary(bytes: ByteArray): Boolean =
        sendFrame(OPCODE_BINARY, bytes)

    override fun close(code: Int, reason: String) {
        if (!closed.compareAndSet(false, true)) return
        open.set(false)
        runCatching {
            val reasonBytes = reason.toByteArray(StandardCharsets.UTF_8).take(120).toByteArray()
            val payload = ByteArray(2 + reasonBytes.size)
            payload[0] = ((code ushr 8) and 0xFF).toByte()
            payload[1] = (code and 0xFF).toByte()
            System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
            writeFrameInternal(OPCODE_CLOSE, payload)
        }
        runCatching { socket?.close() }
        readerThread?.interrupt()
        socket = null
        outStream = null
    }

    private fun readLoop(input: InputStream, listener: VoiceWebSocketListener, apiKeys: Array<String>) {
        val textAssembler = ByteArrayOutputStream()
        val binaryAssembler = ByteArrayOutputStream()
        var currentDataOpcode = -1
        try {
            while (!closed.get() && !Thread.currentThread().isInterrupted) {
                val b0 = input.read()
                if (b0 < 0) break
                val b1 = input.read()
                if (b1 < 0) break

                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var payloadLen = (b1 and 0x7F).toLong()
                when (payloadLen) {
                    126L -> {
                        val hi = readExactByte(input)
                        val lo = readExactByte(input)
                        payloadLen = ((hi shl 8) or lo).toLong()
                    }
                    127L -> {
                        var len = 0L
                        repeat(8) {
                            len = (len shl 8) or readExactByte(input).toLong()
                        }
                        payloadLen = len
                    }
                }
                if (payloadLen < 0L || payloadLen > MAX_FRAME_BYTES) {
                    throw IOException("WebSocket frame exceeds limit: $payloadLen")
                }
                val maskKey = if (masked) readExactBytes(input, 4) else null
                val payload = readExactBytes(input, payloadLen.toInt())
                if (maskKey != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                    }
                }

                when (opcode) {
                    OPCODE_PING -> {
                        runCatching { writeFrameInternal(OPCODE_PONG, payload) }
                    }
                    OPCODE_PONG -> Unit
                    OPCODE_CLOSE -> {
                        val closeCode = if (payload.size >= 2) {
                            ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                        } else {
                            1000
                        }
                        val closeReason = if (payload.size > 2) {
                            String(payload, 2, payload.size - 2, StandardCharsets.UTF_8)
                        } else {
                            ""
                        }
                        closed.set(true)
                        open.set(false)
                        runCatching { socket?.close() }
                        listener.onClosed(closeCode, closeReason.takeIf(String::isNotBlank)?.let {
                            sanitizeTransportError(it, *apiKeys)
                        }.orEmpty())
                        return
                    }
                    OPCODE_TEXT, OPCODE_BINARY -> {
                        if (fin) {
                            if (opcode == OPCODE_TEXT) {
                                listener.onTextMessage(String(payload, StandardCharsets.UTF_8))
                            } else {
                                listener.onBinaryMessage(payload)
                            }
                        } else {
                            currentDataOpcode = opcode
                            textAssembler.reset()
                            binaryAssembler.reset()
                            if (opcode == OPCODE_TEXT) textAssembler.write(payload) else binaryAssembler.write(payload)
                        }
                    }
                    OPCODE_CONTINUATION -> {
                        when (currentDataOpcode) {
                            OPCODE_TEXT -> {
                                textAssembler.write(payload)
                                if (fin) {
                                    listener.onTextMessage(textAssembler.toString(StandardCharsets.UTF_8.name()))
                                    textAssembler.reset()
                                    currentDataOpcode = -1
                                }
                            }
                            OPCODE_BINARY -> {
                                binaryAssembler.write(payload)
                                if (fin) {
                                    listener.onBinaryMessage(binaryAssembler.toByteArray())
                                    binaryAssembler.reset()
                                    currentDataOpcode = -1
                                }
                            }
                        }
                    }
                }
            }
            if (!closed.getAndSet(true)) {
                open.set(false)
                listener.onFailure("WS_DISCONNECTED", "WebSocket 连接意外断开", null)
            }
        } catch (err: Exception) {
            if (!closed.getAndSet(true)) {
                open.set(false)
                val safeMsg = sanitizeTransportError(err.message ?: err::class.simpleName.orEmpty(), *apiKeys)
                listener.onFailure("WS_IO_ERROR", safeMsg, null)
            }
        } finally {
            open.set(false)
            runCatching { socket?.close() }
        }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray): Boolean {
        if (!isOpen()) return false
        return runCatching {
            writeFrameInternal(opcode, payload)
            true
        }.getOrDefault(false)
    }

    private fun writeFrameInternal(opcode: Int, payload: ByteArray) {
        synchronized(writeLock) {
            val out = outStream ?: throw IOException("WebSocket output stream closed")
            val mask = ByteArray(4).also(random::nextBytes)
            val header = ByteArrayOutputStream(14)
            header.write(0x80 or (opcode and 0x0F))
            val len = payload.size
            when {
                len <= 125 -> header.write(0x80 or len)
                len <= 65_535 -> {
                    header.write(0x80 or 126)
                    header.write((len ushr 8) and 0xFF)
                    header.write(len and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    val len64 = len.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((len64 ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            header.write(mask)
            val maskedPayload = ByteArray(len)
            for (i in 0 until len) {
                maskedPayload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            out.write(header.toByteArray())
            out.write(maskedPayload)
            out.flush()
        }
    }

    companion object {
        private const val OPCODE_CONTINUATION = 0x0
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_BINARY = 0x2
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA
        private const val WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_FRAME_BYTES = 4 * 1024 * 1024L

        fun validateWssUri(url: String): URI {
            val trimmed = url.trim()
            val uri = runCatching { URI(trimmed) }.getOrElse {
                throw IllegalArgumentException("无效的 WebSocket 地址")
            }
            require(uri.scheme.equals("wss", ignoreCase = true)) {
                "实时语音仅允许 wss:// 加密连接"
            }
            require(!uri.host.isNullOrBlank()) { "WebSocket 主机名不能为空" }
            require(uri.userInfo == null) { "WebSocket 地址不允许包含 userInfo" }
            return uri
        }

        internal fun computeWebSocketAccept(secWebSocketKey: String): String {
            val digest = MessageDigest.getInstance("SHA-1")
                .digest((secWebSocketKey + WS_MAGIC_GUID).toByteArray(StandardCharsets.ISO_8859_1))
            return Base64.getEncoder().encodeToString(digest)
        }

        internal fun classifyHttpFailureCode(statusCode: Int?): String = when (statusCode) {
            429 -> "HTTP_429_RATE_LIMIT"
            401, 403 -> "HTTP_${statusCode}_AUTH_FAILED"
            402 -> "HTTP_402_QUOTA_EXCEEDED"
            null -> "WS_HANDSHAKE_FAILED"
            else -> "HTTP_$statusCode"
        }

        private val ERROR_REDACTION = SensitiveTextRedactor.Policy(
            surfaceReplacement = "[REDACTED_SURFACE]",
        )
        private val HTTP_WHITESPACE = Regex("\\s+")
        private val ERROR_CONTROLS = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+")
        private val BEARER_ASSIGNMENT = Regex("""(?i)\bbearer\s*[:=：]\s*""")
        private val ERROR_CREDENTIALS = Regex(
            """(?i)(?:authorization|x-goog-api-key|bearer)(?:["']?\s*[:=：]\s*(?:"[^"]*"|'[^']*'|[^\s,;&"']+))?|(?:sk-|AIza)[A-Za-z0-9_-]*""",
        )
        private val ERROR_CODE = Regex("[A-Za-z0-9_.-]{1,80}")
        private val ERROR_SEPARATORS = Regex("[\\s_-]+")
        private val FAILOVER_MARKERS = listOf(
            "429", "401", "403", "quota", "ratelimit", "insufficient", "resourceexhausted",
            "invalidapikey", "auth", "disconnect", "timeout", "invalidparameter", "invalidargument",
            "invalidrequest", "modelnotfound", "unsupported", "accessdenied", "permissiondenied",
            "arrearage", "badrequest",
        )

        internal fun sanitizeTransportError(raw: String, vararg apiKeys: String): String {
            val withoutKeys = apiKeys.filter(String::isNotBlank).sortedByDescending(String::length)
                .fold(raw) { text, key -> text.replace(key, "[REDACTED]") }
            val normalized = BEARER_ASSIGNMENT.replace(ERROR_CONTROLS.replace(withoutKeys, " "), "Bearer ")
            return SensitiveTextRedactor.redact(normalized, ERROR_REDACTION)
                .replace(ERROR_CREDENTIALS, "[REDACTED]")
                .trim()
                .take(180)
                .ifEmpty { "transport error" }
        }

        internal fun sanitizeTransportErrorCode(raw: String, fallback: String, vararg apiKeys: String): String =
            sanitizeTransportError(raw, *apiKeys).takeIf(ERROR_CODE::matches) ?: fallback

        internal fun isFailoverError(code: String, message: String): Boolean {
            val combined = ERROR_SEPARATORS.replace("$code $message".lowercase(Locale.ROOT), "")
            return FAILOVER_MARKERS.any(combined::contains)
        }

        private fun credentialValues(headers: Map<String, String>): Array<String> =
            headers.mapNotNull { (name, value) ->
                when (name.lowercase(Locale.ROOT)) {
                    "authorization" -> value.trim().let { it.substringAfter(' ', it).trim() }
                    "x-goog-api-key", "x-api-key", "api-key" -> value.trim()
                    else -> null
                }
            }.toTypedArray()

        /** Performs a quick TLS + RFC 6455 handshake test and immediately closes cleanly. */
        fun probeHandshake(
            url: String,
            headers: Map<String, String> = emptyMap(),
            factory: VoiceWebSocketFactory = VoiceWebSocketFactory { JdkWssWebSocketClient() },
            timeoutMs: Int = 6_000,
        ): VoiceHandshakeProbeResult {
            val start = System.currentTimeMillis()
            val client = factory.create()
            val apiKeys = credentialValues(headers)
            var ok = false
            var status: Int? = null
            var detail = "WSS 握手失败"
            val connected = client.connect(
                url = url,
                headers = headers,
                connectTimeoutMs = timeoutMs,
                listener = object : VoiceWebSocketListener {
                    override fun onOpen() {
                        ok = true
                        status = 101
                        detail = "WSS 握手成功 (HTTP 101)"
                    }

                    override fun onTextMessage(text: String) = Unit
                    override fun onClosed(code: Int, reason: String) = Unit
                    override fun onFailure(errorCode: String, message: String, httpStatus: Int?) {
                        if (ok) return
                        status = httpStatus
                        val code = sanitizeTransportErrorCode(errorCode, "WS_HANDSHAKE_FAILED", *apiKeys)
                        detail = "$code · ${sanitizeTransportError(message, *apiKeys)}"
                    }
                },
            )
            if (connected) {
                client.close(1000, "probe_done")
            }
            val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(0L)
            return VoiceHandshakeProbeResult(
                ok = connected && ok,
                httpStatus = status,
                latencyMs = elapsed,
                detail = detail,
            )
        }

        private fun readHttpHeaderBlock(input: InputStream): List<String> {
            val lines = mutableListOf<String>()
            val lineBuf = ByteArrayOutputStream()
            var total = 0
            while (total < 16_384) {
                val b = input.read()
                if (b < 0) throw EOFException("Unexpected EOF during WebSocket handshake")
                total++
                if (b == '\n'.code) {
                    val line = lineBuf.toString(StandardCharsets.ISO_8859_1.name()).trimEnd('\r')
                    lineBuf.reset()
                    if (line.isEmpty()) break
                    lines += line
                } else {
                    lineBuf.write(b)
                }
            }
            return lines
        }

        private fun parseHeaders(lines: List<String>): Map<String, String> = buildMap {
            for (line in lines) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                put(line.substring(0, idx).trim().lowercase(Locale.ROOT), line.substring(idx + 1).trim())
            }
        }

        private fun readExactByte(input: InputStream): Int {
            val b = input.read()
            if (b < 0) throw EOFException("Unexpected EOF in WebSocket frame")
            return b
        }

        private fun readExactBytes(input: InputStream, count: Int): ByteArray {
            val buf = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(buf, offset, count - offset)
                if (read < 0) throw EOFException("Unexpected EOF in WebSocket payload")
                offset += read
            }
            return buf
        }
    }
}

/** JSON helpers used by the realtime voice protocol plugins. */
internal object VoiceJson {
    private val jsonCodec = StrictJsonCodec(maxDepth = 48)

    fun quote(value: String): String = StrictJsonCodec.quote(value)
    fun encodeValue(value: Any?): String = StrictJsonCodec.encode(value)
    fun parseObject(json: String): Map<String, Any?>? =
        runCatching { jsonCodec.parseObject(json) }.getOrNull()

    fun Map<*, *>.str(key: String): String? = this[key] as? String
    fun Map<*, *>.bool(key: String): Boolean? = this[key] as? Boolean
    fun Map<*, *>.longVal(key: String): Long? = when (val v = this[key]) {
        is JsonNumber -> v.asLongOrNull()
        is String -> v.toLongOrNull()
        else -> null
    }
    fun Map<*, *>.obj(key: String): Map<*, *>? = this[key] as? Map<*, *>
    fun Map<*, *>.arr(key: String): List<*>? = this[key] as? List<*>
}
