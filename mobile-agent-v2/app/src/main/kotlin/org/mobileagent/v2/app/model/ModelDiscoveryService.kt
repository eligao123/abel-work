package org.mobileagent.v2.app.model

import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.voice.JdkWssWebSocketClient
import org.mobileagent.v2.app.voice.VoiceHandshakeProbeResult
import org.mobileagent.v2.app.voice.plugins.OpenAiRealtimeVoicePlugin
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.HttpsURLConnection

data class ModelDiscoveryResult(val candidates: ModelCandidates? = null, val hint: String? = null)

data class ModelHealthResult(
    val slot: ModelSlot,
    val firstPacketMillis: Long? = null,
    val validUsage: Boolean? = null,
    val validContent: Boolean? = null,
    val status: String? = null,
) {
    fun label(): String = buildList {
        add(slot.label)
        status?.let(::add)
        firstPacketMillis?.let { add(if (slot == ModelSlot.REALTIME) "${it}ms" else "首包 ${it}ms") }
        validUsage?.let { add(if (it) "usage 合法" else "usage 无效（USAGE_MISSING_REFUSED）") }
        validContent?.let { add("content ${if (it) "可解析" else "无效"}") }
    }.joinToString(" · ")
}

class ModelDiscoveryService(
    private val connectionFactory: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    private val probeHandshake: (String, Map<String, String>, Int) -> VoiceHandshakeProbeResult = { url, headers, timeout ->
        JdkWssWebSocketClient.probeHandshake(url, headers, timeoutMs = timeout)
    },
) {
    fun discover(settings: ProviderModelSettings): ModelDiscoveryResult {
        val key = settings.apiKey?.takeIf(::isValidKey)
            ?: return ModelDiscoveryResult(hint = "请输入有效的 API Key")
        val startedNanos = System.nanoTime()
        val worker = submit {
            val endpoint = settings.provider.modelsEndpoint(settings.baseUrl)
            val response = request(endpoint, key, settings.provider.discoveryHeaders(key), DISCOVERY_TIMEOUT_MS)
            val elapsedMs = elapsedMillis(startedNanos)
            when {
                settings.provider == ModelProviderPreset.CUSTOM && response.code in setOf(403, 404) -> {
                    MarsDiagLog.modelProbe("discover", "models", ok = false, latencyMs = elapsedMs, httpCode = response.code)
                    ModelDiscoveryResult(hint = "该中转未开放模型列表，可直接手动填写模型 ID")
                }
                response.code !in 200..299 -> {
                    MarsDiagLog.modelProbe("discover", "models", ok = false, latencyMs = elapsedMs, httpCode = response.code)
                    ModelDiscoveryResult(hint = "模型探查失败 · HTTP ${response.code}")
                }
                else -> {
                    // The provider can reflect credentials in either model IDs or metadata.
                    val models = ModelCapabilityClassifier.parse(settings.provider, response.body)
                        .filterNot { it.id.contains(key) }
                        .map { model ->
                            model.copy(supportedGenerationMethods = model.supportedGenerationMethods.filterNot { it.contains(key) }.toSet())
                        }
                    val candidates = ModelCapabilityClassifier.classify(settings.provider, models)
                    val count = candidates.slowBrain.size + candidates.realtime.count { item ->
                        candidates.slowBrain.none { it.id == item.id }
                    }
                    MarsDiagLog.modelProbe("discover", "models", ok = true, latencyMs = elapsedMs, httpCode = response.code)
                    ModelDiscoveryResult(candidates, if (count == 0) "未找到可用模型，可手动填写模型 ID" else "已找到 $count 个候选模型")
                }
            }
        }
        return await(worker, deadline(DISCOVERY_TIMEOUT_MS)) { timedOut, errorClass ->
            MarsDiagLog.modelProbe(
                "discover", "models", ok = false, latencyMs = elapsedMillis(startedNanos), errorClass = errorClass,
            )
            ModelDiscoveryResult(
                hint = when {
                    timedOut -> "模型探查超时（8 秒）"
                    errorClass != null -> "模型探查失败（$errorClass），请检查地址或连接"
                    else -> "模型探查失败，请检查地址或连接"
                },
            )
        }
    }

    fun check(settings: ProviderModelSettings): List<ModelHealthResult> {
        val key = settings.apiKey?.takeIf(::isValidKey)
        val startedNanos = System.nanoTime()
        val deadline = deadline(HEALTH_TIMEOUT_MS)
        val jobs = ModelSlot.entries.map { slot -> slot to submit { checkSlot(settings, slot, key) } }
        return jobs.map { (slot, job) ->
            await(job, deadline) { timedOut, errorClass ->
                MarsDiagLog.modelProbe(
                    "health", slot.name, ok = false, latencyMs = elapsedMillis(startedNanos), errorClass = errorClass,
                )
                ModelHealthResult(
                    slot,
                    status = when {
                        timedOut -> "超时（8 秒）"
                        errorClass != null -> "连接失败（$errorClass）"
                        else -> "连接失败"
                    },
                )
            }
        }
    }

    private fun checkSlot(settings: ProviderModelSettings, slot: ModelSlot, key: String?): ModelHealthResult {
        val startedNanos = System.nanoTime()
        fun finish(result: ModelHealthResult, ok: Boolean, httpCode: Int? = null, errorClass: String? = null): ModelHealthResult {
            MarsDiagLog.modelProbe("health", slot.name, ok, elapsedMillis(startedNanos), httpCode, errorClass)
            return result
        }
        if (slot == ModelSlot.REALTIME && settings.provider.realtimeWsUrl == null) {
            return finish(
                ModelHealthResult(slot, status = ModelProviderPreset.NO_REALTIME_ENDPOINT_HINT),
                ok = false,
                errorClass = "NO_REALTIME_ENDPOINT",
            )
        }
        val model = when (slot) {
            ModelSlot.SLOW_BRAIN -> settings.slowModel
            ModelSlot.CASCADE -> settings.cascadeModel
            ModelSlot.REALTIME -> settings.realtimeModel
        }
        if (key == null) return finish(ModelHealthResult(slot, status = "请先填写 API Key"), ok = false)
        if (!ModelCapabilityClassifier.isModelId(model) || model.contains(key)) {
            return finish(ModelHealthResult(slot, status = "请填写有效的模型 ID"), ok = false)
        }
        if (slot == ModelSlot.REALTIME) {
            val base = checkNotNull(settings.provider.realtimeWsUrl)
            val gemini = settings.provider == ModelProviderPreset.GEMINI
            val url = if (gemini) base else OpenAiRealtimeVoicePlugin.resolveRealtimeWsUrl(base, model)
            requireNoKeyInEndpoint(URI(url), key)
            val probe = probeHandshake(url, settings.provider.discoveryHeaders(key), HEALTH_TIMEOUT_MS)
            return finish(
                ModelHealthResult(
                    slot, probe.latencyMs,
                    status = if (probe.ok) "WSS 握手成功" else "WSS 握手失败" + (probe.httpStatus?.let { " HTTP $it" } ?: ""),
                ),
                ok = probe.ok,
                httpCode = probe.httpStatus,
            )
        }
        val endpoint = CloudSlowBrainProtocol.chatCompletionsEndpoint(settings.baseUrl)
        val response = request(
            endpoint, key, ModelProviderPreset.bearerHeaders(key), HEALTH_TIMEOUT_MS,
            CloudSlowBrainProtocol.buildHealthRequestJson(model, endpoint.host),
        )
        if (response.code !in 200..299) {
            return finish(
                ModelHealthResult(slot, response.firstPacketMillis, status = "HTTP ${response.code}"),
                ok = false,
                httpCode = response.code,
            )
        }
        val checks = CloudSlowBrainProtocol.inspectHealthFields(response.body)
        return finish(
            ModelHealthResult(slot, response.firstPacketMillis, checks.validUsage, checks.validContent),
            ok = true,
            httpCode = response.code,
        )
    }

    private data class HttpResult(val code: Int, val firstPacketMillis: Long, val body: String)

    private fun request(
        endpoint: URI,
        key: String,
        headers: Map<String, String>,
        timeoutMs: Int,
        body: String? = null,
    ): HttpResult {
        requireNoKeyInEndpoint(endpoint, key)
        val started = System.nanoTime()
        val deadline = started + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        val connection = connectionFactory(endpoint.toURL())
        try {
            connection.requestMethod = if (body == null) "GET" else "POST"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Accept", "application/json")
            headers.forEach(connection::setRequestProperty)
            if (body != null) {
                val bytes = body.encodeToByteArray()
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            connection.readTimeout = remainingMillis(deadline)
            val code = connection.responseCode
            val latency = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            val resultBody = if (code in 200..299) {
                connection.inputStream.use { stream ->
                    val buffer = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    while (true) {
                        remainingMillis(deadline)
                        val count = stream.read(chunk)
                        if (count < 0) break
                        require(buffer.size() + count <= MAX_RESPONSE_BYTES)
                        buffer.write(chunk, 0, count)
                    }
                    buffer.toByteArray().decodeToString()
                }
            } else ""
            return HttpResult(code, latency, resultBody)
        } finally {
            connection.disconnect()
        }
    }

    private fun <T> submit(block: () -> T): Future<T>? = try {
        workers.submit<T>(block)
    } catch (_: RejectedExecutionException) {
        null
    }

    private fun <T> await(worker: Future<T>?, deadline: Long, failure: (Boolean, String?) -> T): T {
        if (worker == null) return failure(false, "RejectedExecutionException")
        return try {
            worker.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            worker.cancel(true)
            failure(true, "TimeoutException")
        } catch (_: InterruptedException) {
            worker.cancel(true)
            Thread.currentThread().interrupt()
            failure(false, "InterruptedException")
        } catch (error: java.util.concurrent.ExecutionException) {
            val cause = error.cause
            failure(cause is SocketTimeoutException, sanitizeErrorClass(cause))
        }
    }

    companion object {
        private const val DISCOVERY_TIMEOUT_MS = 8_000
        private const val HEALTH_TIMEOUT_MS = 8_000
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private val workers = ThreadPoolExecutor(
            4, 4, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(12),
            { runnable -> Thread(runnable, "v2-model-probe").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }

        internal fun isValidKey(key: String): Boolean =
            key.isNotBlank() && key.all { it in '!'..'~' }

        internal fun requireNoKeyInEndpoint(endpoint: URI, key: String) {
            val urlParts = listOf(endpoint.toASCIIString(), endpoint.path, endpoint.query)
            require(endpoint.host?.contains(key, ignoreCase = true) != true &&
                urlParts.none { it?.contains(key) == true }) { "invalid endpoint" }
        }

        private fun deadline(timeoutMs: Int) = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())

        private fun remainingMillis(deadline: Long): Int {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0 || Thread.currentThread().isInterrupted) throw SocketTimeoutException("probe timed out")
            return TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1).toInt()
        }

        private fun sanitizeErrorClass(error: Throwable?): String? =
            error?.javaClass?.simpleName
                ?.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }
                ?.take(48)
                ?.ifBlank { null }

        private fun elapsedMillis(startedNanos: Long): Long =
            TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startedNanos).coerceAtLeast(0L))
    }
}
