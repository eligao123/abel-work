package org.mobileagent.v2.app.node

import androidx.annotation.WorkerThread
import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
import org.mobileagent.v2.app.agent.contracts.TransitionRisk
import org.mobileagent.v2.app.agent.contracts.WorldModelAdvice
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.CharacterCodingException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun interface EmbeddedNodeClient {
    @WorkerThread
    fun research(query: String, urls: List<String>, limit: Int): EmbeddedResearchResult

    @WorkerThread
    fun adviseWorldModel(
        stateHash: String,
        candidateOptions: List<String>,
        lastStateHash: String? = null,
        lastAction: String? = null,
    ): WorldModelAdvice? = null

    @WorkerThread
    fun recordWorldDecision(triple: CasDecisionTriple): Boolean = false
}

internal data class EmbeddedResearchPage(val url: String, val title: String, val summary: String)

internal sealed interface EmbeddedResearchResult {
    data class Success(val pages: List<EmbeddedResearchPage>) : EmbeddedResearchResult
    data class Rejected(val status: Int, val error: String?) : EmbeddedResearchResult
    data object Unavailable : EmbeddedResearchResult
}

internal sealed interface EmbeddedNodeHealthResult {
    data class Healthy(val port: Int, val version: String) : EmbeddedNodeHealthResult
    data class Rejected(val status: Int, val error: String?) : EmbeddedNodeHealthResult
    data class Failed(val reason: Failure) : EmbeddedNodeHealthResult

    enum class Failure { NODE_UNAVAILABLE, TIMEOUT, IO_ERROR, INVALID_RESPONSE }
}

internal data class EmbeddedNodeTimeouts(
    val connectMillis: Int = 1_000,
    val readMillis: Int = 25_000,
    val writeMillis: Int = 2_000,
) {
    init {
        require(connectMillis > 0 && readMillis > 0 && writeMillis > 0)
    }
}

/** Owns the credentials for the process-wide native listener. */
internal class DefaultEmbeddedNodeClient(
    filesDir: File,
    private val native: EmbeddedNodeNative = EmbeddedNodeBridge,
    private val timeouts: EmbeddedNodeTimeouts = EmbeddedNodeTimeouts(),
    private val socketFactory: () -> Socket = { Socket(Proxy.NO_PROXY) },
) : EmbeddedNodeClient {
    private class Session(val port: Int, val token: String)
    private data class Response(val status: Int, val fields: Map<String, Any?>?) {
        val successful: Boolean get() = status in 200..299
        val error: String? get() = fields?.get("error") as? String
    }

    private val dataDir = File(filesDir, "mars-node")
    private val worldModelPath = File(filesDir, "mars_world_model_cas.jsonl")
    private val random by lazy { SecureRandom() }
    private val json = StrictJsonCodec()
    private var session: Session? = null

    @WorkerThread
    override fun research(query: String, urls: List<String>, limit: Int): EmbeddedResearchResult {
        val active = getOrStart() ?: return EmbeddedResearchResult.Unavailable
        val body = StrictJsonCodec.encode(mapOf("query" to query, "urls" to urls, "limit" to limit))
        val response = try {
            request(active, "POST", "/v1/research", body.encodeToByteArray(), timeouts.readMillis)
        } catch (_: IOException) {
            return EmbeddedResearchResult.Unavailable
        }
        return decodeResearch(response, limit)
    }

    @WorkerThread
    override fun adviseWorldModel(
        stateHash: String,
        candidateOptions: List<String>,
        lastStateHash: String?,
        lastAction: String?,
    ): WorldModelAdvice? {
        val active = getOrStart() ?: return null
        val body = StrictJsonCodec.encode(
            buildMap<String, Any?> {
                put("state_hash", stateHash)
                put("candidate_options", candidateOptions)
                if (!lastStateHash.isNullOrBlank()) put("last_state_hash", lastStateHash)
                if (!lastAction.isNullOrBlank()) put("last_action", lastAction)
            },
        )
        val response = try {
            request(
                active,
                "POST",
                "/v1/world/advise",
                body.encodeToByteArray(),
                WORLD_MODEL_TIMEOUT_MS,
                connectTimeout = WORLD_MODEL_TIMEOUT_MS,
                writeTimeout = WORLD_MODEL_TIMEOUT_MS,
            )
        } catch (_: IOException) {
            return null
        }
        return decodeWorldAdvice(response)
    }

    @WorkerThread
    override fun recordWorldDecision(triple: CasDecisionTriple): Boolean {
        val active = getOrStart() ?: return false
        val body = StrictJsonCodec.encode(
            mapOf(
                "state_hash" to triple.stateHash,
                "user_action" to triple.userAction,
                "delta_next_state_hash" to triple.deltaNextStateHash,
                "timestamp_ms" to triple.timestampMs,
                "risk_tag" to triple.riskTag.name,
            ),
        )
        val response = try {
            request(
                active,
                "POST",
                "/v1/world/record",
                body.encodeToByteArray(),
                WORLD_MODEL_TIMEOUT_MS,
                connectTimeout = WORLD_MODEL_TIMEOUT_MS,
                writeTimeout = WORLD_MODEL_TIMEOUT_MS,
            )
        } catch (_: IOException) {
            return false
        }
        return response.successful && response.fields?.get("ok") == true
    }

    fun healthCheck(): CompletableFuture<EmbeddedNodeHealthResult> =
        CompletableFuture.supplyAsync(::checkHealth, healthWorker)

    private fun checkHealth(): EmbeddedNodeHealthResult {
        val active = getOrStart()
            ?: return EmbeddedNodeHealthResult.Failed(EmbeddedNodeHealthResult.Failure.NODE_UNAVAILABLE)
        val response = try {
            request(active, "GET", "/healthz", ByteArray(0), minOf(timeouts.readMillis, HEALTH_READ_TIMEOUT_MS))
        } catch (_: SocketTimeoutException) {
            return EmbeddedNodeHealthResult.Failed(EmbeddedNodeHealthResult.Failure.TIMEOUT)
        } catch (_: IOException) {
            return EmbeddedNodeHealthResult.Failed(EmbeddedNodeHealthResult.Failure.IO_ERROR)
        }
        if (!response.successful) return EmbeddedNodeHealthResult.Rejected(response.status, response.error)
        val fields = response.fields.orEmpty()
        val version = fields["version"] as? String
        if (version.isNullOrBlank() || fields["status"] != "ok" || fields["running"] != true) {
            return EmbeddedNodeHealthResult.Failed(EmbeddedNodeHealthResult.Failure.INVALID_RESPONSE)
        }
        return EmbeddedNodeHealthResult.Healthy(active.port, version)
    }

    @Synchronized
    private fun getOrStart(): Session? {
        session?.let { if (native.isRunning()) return it }
        session = null
        val bytes = ByteArray(32).also(random::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val port = native.start(dataDir.absolutePath, worldModelPath.absolutePath, 0, token)
        if (port !in 1..65535) return null
        return Session(port, token).also { session = it }
    }

    @Synchronized
    @WorkerThread
    fun stopIf(shouldStop: () -> Boolean) {
        if (session != null && shouldStop() && native.stop()) session = null
    }

    private fun request(
        active: Session,
        method: String,
        path: String,
        body: ByteArray,
        readTimeout: Int,
        connectTimeout: Int = timeouts.connectMillis,
        writeTimeout: Int = timeouts.writeMillis,
    ): Response =
        socketFactory().use { socket ->
            // Keep this raw HTTP transport pinned to IPv4 loopback with no proxy or redirects.
            socket.connect(InetSocketAddress(loopback, active.port), connectTimeout)
            socket.soTimeout = readTimeout
            val headers = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:${active.port}\r\n")
                append("Authorization: Bearer ${active.token}\r\n")
                if (body.isNotEmpty()) append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${body.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            writeRequest(socket, headers.toByteArray(Charsets.US_ASCII), body, writeTimeout)

            val input = socket.getInputStream().buffered()
            val (status, length) = readResponseHeaders(input)
            val response = ByteArray(length)
            DataInputStream(input).readFully(response)
            Response(status, parseResponse(response))
        }

    private fun writeRequest(socket: Socket, headers: ByteArray, body: ByteArray, timeoutMillis: Int) {
        // Socket.soTimeout applies to reads. Closing the socket unblocks a stalled write.
        val finished = AtomicBoolean()
        val timeout = writeTimer.schedule({
            if (finished.compareAndSet(false, true)) socket.close()
        }, timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        try {
            val output = socket.getOutputStream().buffered()
            output.write(headers)
            output.write(body)
            output.flush()
        } finally {
            val timedOut = finished.getAndSet(true)
            timeout.cancel(false)
            if (timedOut) throw SocketTimeoutException("embedded node write timed out")
        }
    }

    private fun readResponseHeaders(input: InputStream): Pair<Int, Int> {
        val header = ByteArrayOutputStream()
        var tail = 0
        while (tail != HEADER_END) {
            if (header.size() == MAX_HEADER_BYTES) throw IOException("embedded node headers too large")
            val byte = input.read()
            if (byte < 0) throw IOException("incomplete embedded node headers")
            header.write(byte)
            tail = (tail shl 8) or byte
        }
        val lines = header.toString(Charsets.US_ASCII.name()).removeSuffix("\r\n\r\n").split("\r\n")
        val statusLine = lines.first().split(' ', limit = 3)
        val status = statusLine.getOrNull(1)?.toIntOrNull()
        if (statusLine.first() !in HTTP_VERSIONS || status == null || status !in 200..599) {
            throw IOException("invalid embedded node status line")
        }
        var length: Int? = null
        for (line in lines.drop(1)) {
            val name = line.substringBefore(':')
            if (name.equals("Transfer-Encoding", ignoreCase = true)) throw IOException("unsupported embedded node framing")
            if (name.equals("Content-Length", ignoreCase = true)) {
                if (length != null) throw IOException("duplicate embedded node content length")
                length = line.substringAfter(':', "").trim().toIntOrNull()?.takeIf { it in 0..MAX_BODY_BYTES }
                    ?: throw IOException("invalid embedded node content length")
            }
        }
        return status to (length ?: throw IOException("missing embedded node content length"))
    }

    private fun parseResponse(body: ByteArray): Map<String, Any?>? = try {
        json.parseObject(body.decodeToString(throwOnInvalidSequence = true))
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: CharacterCodingException) {
        null
    }

    private fun decodeResearch(response: Response, limit: Int): EmbeddedResearchResult {
        if (!response.successful) return EmbeddedResearchResult.Rejected(response.status, response.error)
        val results = response.fields?.get("results") as? List<*> ?: return EmbeddedResearchResult.Unavailable
        if (results.size > limit) return EmbeddedResearchResult.Unavailable
        val pages = results.map { value ->
            val page = value as? Map<*, *> ?: return EmbeddedResearchResult.Unavailable
            EmbeddedResearchPage(
                url = page["url"] as? String ?: return EmbeddedResearchResult.Unavailable,
                title = page["title"] as? String ?: return EmbeddedResearchResult.Unavailable,
                summary = page["summary"] as? String ?: return EmbeddedResearchResult.Unavailable,
            )
        }
        return EmbeddedResearchResult.Success(pages)
    }

    private fun decodeWorldAdvice(response: Response): WorldModelAdvice? {
        if (!response.successful) return null
        val fields = response.fields ?: return null
        val deterministicSkip = fields["is_deterministic_skip"] as? Boolean ?: return null
        val surpriseScore = (fields["surprise_score"] as? StrictJsonCodec.JsonNumber)
            ?.asDoubleOrNull()
            ?.takeIf { it in 0.0..1.0 }
            ?.toFloat()
            ?: return null
        val risk = when (fields["predicted_risk"] as? String) {
            "LOW" -> TransitionRisk.LOW
            "HIGH_RISK_GATE2" -> TransitionRisk.HIGH_RISK_GATE2
            "UNEXPECTED_POPUP" -> TransitionRisk.UNEXPECTED_POPUP
            else -> return null
        }
        val hint = when (val value = fields["short_hint"]) {
            null -> null
            is String -> value.takeIf { it.length <= 15 } ?: return null
            else -> return null
        }
        return WorldModelAdvice(deterministicSkip, surpriseScore, risk, hint)
    }

    companion object {
        private const val WORLD_MODEL_TIMEOUT_MS = 400
        private const val HEALTH_READ_TIMEOUT_MS = 2_000
        private const val MAX_HEADER_BYTES = 8 * 1024
        private const val MAX_BODY_BYTES = 128 * 1024
        private const val HEADER_END = 0x0d0a0d0a // CRLF CRLF
        private val HTTP_VERSIONS = setOf("HTTP/1.0", "HTTP/1.1")
        private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private val healthWorker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "mars-node-health").apply { isDaemon = true }
        }
        private val writeTimer = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "mars-node-write-timeout").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
