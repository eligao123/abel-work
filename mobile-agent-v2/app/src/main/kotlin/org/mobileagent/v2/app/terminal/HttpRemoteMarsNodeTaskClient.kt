package org.mobileagent.v2.app.terminal

import android.util.Log
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

/** HTTP + SSE transport for the audited mars-node-daemon task API. */
class HttpRemoteMarsNodeTaskClient(
    private val config: RemoteNodeConnectionConfig,
    private val connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    private val sseReadTimeoutMs: Int = SSE_READ_TIMEOUT_MS,
    private val initialRetryDelayMs: Long = INITIAL_RETRY_DELAY_MS,
    private val maxRetryDelayMs: Long = MAX_RETRY_DELAY_MS,
    private val sleeper: (Long) -> Unit = { delayMs -> Thread.sleep(delayMs) },
) : RemoteMarsNodeTaskClient, AutoCloseable {
    private val endpoint = ProjectExecutionTarget.RemoteMarsNode(config.nodeId, config.endpointUrl).endpointUrl.trimEnd('/')
    private val token = config.bearerToken?.trim().orEmpty()
    private val json = StrictJsonCodec()
    private val streamLock = Any()
    private val streams = mutableMapOf<String, Subscription>()
    private var closed = false
    private val executor = Executors.newCachedThreadPool { task ->
        Thread(task, "mars-node-sse").apply { isDaemon = true }
    }

    init {
        require(
            connectTimeoutMs > 0 && readTimeoutMs > 0 && sseReadTimeoutMs > 0 &&
                initialRetryDelayMs > 0 && maxRetryDelayMs > 0,
        )
    }

    fun checkHealth(): Boolean = request("GET", "/healthz", authenticated = false)?.status in 200..299

    /** Performs an authenticated lightweight task API request to distinguish a healthy but unauthorized node. */
    fun checkAuthentication(): Boolean = request("GET", "/v1/tasks/__mars_auth_probe__")?.let {
        it.status in 200..299 || it.status == 404
    } ?: false

    override fun submitTask(command: List<String>, workspace: String?, askUser: String?): String {
        require(command.isNotEmpty() && command.all { it.isNotBlank() }) { "command must contain non-blank arguments" }
        val body = linkedMapOf<String, Any?>("command" to command)
        workspace?.takeIf { it.isNotBlank() }?.let { body["workspace"] = it }
        askUser?.takeIf { it.isNotBlank() }?.let { body["ask_user"] = it }
        val response = requireSuccess("POST", "/v1/tasks", StrictJsonCodec.encode(body))
        return json.parseObject(response.body)["task_id"] as? String
            ?: throw RemoteMarsNodeHttpException("Mars Node returned no task_id")
    }

    override fun getTaskStatus(taskId: String): RemoteNodeTaskStatus? {
        val response = request("GET", taskPath(taskId)) ?: return null
        if (response.status !in 200..299) return null
        return runCatching {
            RemoteNodeTaskStatus.fromWire(json.parseObject(response.body)["status"] as? String)
        }.getOrNull()
    }

    /** Starts SSE consumption on a daemon worker and returns immediately. A later stream for the task replaces it. */
    override fun streamEvents(taskId: String, lastSeq: Long, onFrame: (RemoteNodeEventFrame) -> Unit) {
        require(lastSeq >= 0)
        val subscription = Subscription(taskId, taskPath(taskId), lastSeq, onFrame)
        synchronized(streamLock) {
            check(!closed) { "Mars Node client is closed" }
            streams.put(taskId, subscription)?.stopLocked()
            executor.execute(subscription.worker)
        }
    }

    override fun answer(taskId: String, answer: String): Boolean = accepted(taskPath(taskId) + "/answer", mapOf("answer" to answer))

    override fun approve(taskId: String, approved: Boolean): Boolean = accepted(taskPath(taskId) + "/approve", mapOf("approved" to approved))

    override fun cancel(taskId: String): Boolean {
        closeStream(taskId)
        return accepted(taskPath(taskId) + "/cancel", emptyMap())
    }

    fun closeStream(taskId: String) {
        synchronized(streamLock) { streams.remove(taskId)?.stopLocked() }
    }

    override fun close() {
        synchronized(streamLock) {
            if (closed) return
            closed = true
            streams.values.forEach(Subscription::stopLocked)
            streams.clear()
            executor.shutdown()
        }
    }

    private inner class Subscription(
        val taskId: String,
        val path: String,
        var lastDeliveredSeq: Long,
        val onFrame: (RemoteNodeEventFrame) -> Unit,
    ) {
        val worker = FutureTask<Unit> {
            try {
                reconnect()
            } finally {
                synchronized(streamLock) { streams.remove(taskId, this) }
            }
        }
        private var connection: HttpURLConnection? = null // Guarded by streamLock.
        private val logTaskId = taskId.takeIf {
            !(token.isNotEmpty() && token in it) && LOG_TASK_ID.matches(it)
        } ?: "[redacted]"

        // Called with streamLock held after replacement/removal, or as the client closes.
        fun stopLocked() {
            worker.cancel(true)
            val current = connection ?: return
            // Some HTTP implementations wait for a pending read during disconnect. Keep control calls responsive.
            executor.execute { runCatching { current.disconnect() } }
        }

        private fun isActive(): Boolean = synchronized(streamLock) {
            streams[taskId] === this && !Thread.currentThread().isInterrupted
        }

        private fun reconnect() {
            var attempt = 1L
            var delayMs = initialRetryDelayMs
            while (isActive()) {
                val requestedSeq = lastDeliveredSeq
                val reason = try {
                    withConnection("$path/events?last_seq=$requestedSeq", sse = true) { current ->
                        current.setRequestProperty("Last-Event-ID", requestedSeq.toString())
                        val status = current.responseCode
                        when (status) {
                            401, 403, 404 -> {
                                log("stopped", attempt, "http=$status", warning = true)
                                null
                            }
                            in 200..299 -> {
                                log("subscribed", attempt, "http=$status")
                                // The tracked connection owns the stream, including when a terminal frame arrives
                                // before the peer closes the response.
                                consumeSse(current.inputStream.bufferedReader(StandardCharsets.UTF_8), attempt)
                            }
                            else -> "http=$status"
                        }
                    } ?: return
                } catch (error: IOException) {
                    "exception=${error.javaClass.simpleName}"
                }
                if (!isActive()) return

                // An empty replay can mean the task ended without another durable frame.
                if (reason == EARLY_EOF && lastDeliveredSeq == requestedSeq && terminalSnapshot(attempt)) return
                if (!isActive()) return
                if (lastDeliveredSeq > requestedSeq) delayMs = initialRetryDelayMs
                log("reconnect", attempt, "$reason delayMs=$delayMs", warning = true)
                try {
                    sleeper(delayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                delayMs = (delayMs * 2).coerceAtMost(maxRetryDelayMs)
                attempt++
            }
        }

        private fun terminalSnapshot(attempt: Long): Boolean = try {
            withConnection(path, sse = false) { current ->
                when (val status = current.responseCode) {
                    401, 403, 404 -> {
                        log("stopped", attempt, "http=$status source=status", warning = true)
                        true
                    }
                    in 200..299 -> {
                        val body = current.inputStream.bufferedReader(StandardCharsets.UTF_8).use(BufferedReader::readText)
                        val snapshot = runCatching { json.parseObject(body) }.getOrNull()
                        val taskStatus = RemoteNodeTaskStatus.fromWire(snapshot?.get("status") as? String)
                        val frames = snapshot?.get("frames") as? List<*>
                        // A terminal status alone does not prove that the final events reached the subscriber.
                        val caughtUp = frames?.all { entry ->
                            val seq = ((entry as? Map<*, *>)?.get("seq") as? StrictJsonCodec.JsonNumber)?.asLongOrNull()
                            seq != null && seq in 1..lastDeliveredSeq
                        } == true
                        (taskStatus?.isTerminal == true && caughtUp).also { finished ->
                            if (finished) log("terminal_status", attempt, "status=${taskStatus?.wire}")
                        }
                    }
                    else -> false
                }
            } ?: false
        } catch (_: IOException) {
            false
        }

        private fun <T> withConnection(path: String, sse: Boolean, block: (HttpURLConnection) -> T): T? {
            val current = open("GET", path, authenticated = true)
            if (sse) {
                current.readTimeout = sseReadTimeoutMs
                current.setRequestProperty("Accept", "text/event-stream")
                current.instanceFollowRedirects = false
            }
            val registered = synchronized(streamLock) {
                if (streams[taskId] !== this) false else {
                    connection = current
                    true
                }
            }
            if (!registered) {
                current.disconnect()
                return null
            }
            try {
                return if (isActive()) block(current) else null
            } finally {
                synchronized(streamLock) { connection = null }
                // Also disconnect here in case cancellation raced with the lazy network connect.
                runCatching { current.disconnect() }
            }
        }

        private fun consumeSse(reader: BufferedReader, attempt: Long): String? {
            var id: String? = null
            var event: String? = null
            val data = StringBuilder()
            var firstFrame = true
            while (isActive()) {
                val line = reader.readLine() ?: return EARLY_EOF
                if (line.isEmpty()) {
                    val frame = decodeFrame(id, event, data.toString(), taskId, lastDeliveredSeq)
                    id = null
                    event = null
                    data.setLength(0)
                    if (frame == null) continue
                    if (!isActive()) return null
                    val terminal = frame.isTerminal()
                    try {
                        onFrame(frame)
                    } catch (error: Exception) {
                        log("delivery_failed", attempt, "exception=${error.javaClass.simpleName}", warning = true)
                        return null
                    }
                    lastDeliveredSeq = frame.seq
                    if (firstFrame) {
                        log("first_frame", attempt, "kind=${frame.kind.wire}")
                        firstFrame = false
                    }
                    if (terminal) {
                        log("terminal_frame", attempt, "kind=${frame.kind.wire}")
                        return null
                    }
                    continue
                }
                if (line.startsWith(':')) continue
                val field = line.substringBefore(':')
                val value = line.substringAfter(':', "").removePrefix(" ")
                when (field) {
                    "id" -> id = value
                    "event" -> event = value
                    "data" -> data.append(value).append('\n')
                }
            }
            return null
        }

        private fun log(event: String, attempt: Long, detail: String, warning: Boolean = false) {
            val message = "event=$event taskId=$logTaskId lastSeq=$lastDeliveredSeq attempt=$attempt $detail"
            // Local JVM unit tests use the Android Log stub.
            runCatching { if (warning) Log.w(LOG_TAG, message) else Log.i(LOG_TAG, message) }
        }
    }

    private fun accepted(path: String, body: Map<String, Any?>): Boolean =
        runCatching { request("POST", path, StrictJsonCodec.encode(body))?.status in 200..299 }.getOrDefault(false)

    private fun requireSuccess(method: String, path: String, body: String? = null): HttpResponse {
        val response = request(method, path, body) ?: throw RemoteMarsNodeHttpException("Mars Node request failed")
        if (response.status !in 200..299) throw RemoteMarsNodeHttpException("Mars Node request failed (HTTP ${response.status})")
        return response
    }

    private fun request(method: String, path: String, body: String? = null, authenticated: Boolean = true): HttpResponse? =
        runCatching {
            val connection = open(method, path, authenticated)
            try {
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
                }
                val status = connection.responseCode
                val input = if (status >= 400) connection.errorStream else connection.inputStream
                val text = input?.bufferedReader(StandardCharsets.UTF_8)?.use(BufferedReader::readText).orEmpty()
                HttpResponse(status, text)
            } finally {
                connection.disconnect()
            }
        }.getOrNull()

    private fun open(method: String, path: String, authenticated: Boolean): HttpURLConnection {
        val connection = URL(endpoint + path).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.setRequestProperty("Accept", "application/json")
        if (authenticated) {
            require(token.isNotBlank()) { "Mars Node shared_key is not configured" }
            connection.setRequestProperty("Authorization", "Bearer $token")
        }
        return connection
    }

    private fun taskPath(taskId: String): String {
        require(taskId.isNotBlank()) { "taskId must not be blank" }
        return "/v1/tasks/" + java.net.URLEncoder.encode(taskId, StandardCharsets.UTF_8).replace("+", "%20")
    }

    private fun decodeFrame(
        id: String?,
        event: String?,
        data: String,
        taskId: String,
        lastDeliveredSeq: Long,
    ): RemoteNodeEventFrame? {
        val seq = id?.toLongOrNull()?.takeIf { it > lastDeliveredSeq } ?: return null
        val kind = RemoteNodeFrameKind.fromWire(event) ?: return null
        val parsed = runCatching { json.parseObject(data.removeSuffix("\n")) }.getOrNull() ?: return null
        if (parsed.containsKey("task_id") && parsed["task_id"] != taskId) return null
        if (parsed.containsKey("seq") && (parsed["seq"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull() != seq) return null
        val timestamp = (parsed["timestamp_ms"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull()
            ?: (parsed["timestamp"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull() ?: 0L
        return RemoteNodeEventFrame(
            kind = kind,
            taskId = taskId,
            seq = seq,
            timestampMs = timestamp,
            payloadJson = when (val payload = parsed["payload"]) {
                is String -> payload
                null -> "{}"
                else -> StrictJsonCodec.encode(payload)
            },
            sha256 = parsed["sha256"] as? String ?: "",
        )
    }

    private fun RemoteNodeEventFrame.isTerminal(): Boolean {
        // The daemon emits ARTIFACT on success and PROGRESS for failures and cancellations.
        if (kind == RemoteNodeFrameKind.ARTIFACT) return true
        if (kind != RemoteNodeFrameKind.PROGRESS) return false
        val payload = runCatching { json.parseObject(payloadJson) }.getOrNull() ?: return false
        return RemoteNodeTaskStatus.fromWire(payload["status"] as? String)?.isTerminal == true ||
            payload["phase"] == "failed" || (payload["phase"] == null && payload["message"] == "task cancelled")
    }

    private data class HttpResponse(val status: Int, val body: String)

    companion object {
        const val DEFAULT_TIMEOUT_MS = 10_000
        // The daemon sends a keep-alive every 15 seconds while the task is idle.
        private const val SSE_READ_TIMEOUT_MS = 60_000
        private const val INITIAL_RETRY_DELAY_MS = 500L
        private const val MAX_RETRY_DELAY_MS = 5_000L
        private const val EARLY_EOF = "reason=early_eof"
        private const val LOG_TAG = "MarsNodeSse"
        private val LOG_TASK_ID = Regex("[a-zA-Z0-9._-]{1,96}")
    }
}

class RemoteMarsNodeHttpException(message: String) : IllegalStateException(message)
