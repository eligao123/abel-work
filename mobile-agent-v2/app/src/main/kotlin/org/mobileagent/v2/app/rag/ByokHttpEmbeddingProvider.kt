package org.mobileagent.v2.app.rag

import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.Locale

/**
 * BYOK OpenAI-compatible /v1/embeddings client.
 * - HTTPS is mandatory for remote hosts; only loopback hosts may use plain HTTP.
 * - apiKey and Authorization headers are never included in reasons or logs.
 * - All network/parsing failures are mapped to EmbeddingResult values.
 */
class ByokHttpEmbeddingProvider(
    private val config: EmbeddingConfig,
    private val connectionFactory: (URL) -> HttpURLConnection = { url ->
        url.openConnection() as HttpURLConnection
    },
    initialDim: Int = 0,
    override val maxChars: Int = DEFAULT_MAX_CHARS,
    override val providerId: String = DEFAULT_PROVIDER_ID,
    private val cooldown: EmbeddingEndpointCooldown = EmbeddingEndpointCooldown.GLOBAL,
) : EmbeddingProvider {
    override val modelId: String
        get() = config.model.trim()

    override var dim: Int = initialDim.coerceAtLeast(0)
        private set

    /** Loopback endpoints (local Ollama / LM Studio) are treated as offline/local. */
    override val isOffline: Boolean
        get() = isLoopbackBaseUrl(config.baseUrl)

    override fun embedBatch(texts: List<String>): EmbeddingResult {
        val endpointCheck = resolveEndpoint()
        val endpoint = endpointCheck.endpoint
            ?: return EmbeddingResult.Unavailable(endpointCheck.unavailableReason ?: "unavailable")
        if (texts.isEmpty()) return EmbeddingResult.Success(emptyList(), dim)

        val batchSize = config.effectiveMaxBatchSize
        val timeoutMs = config.effectiveTimeoutMs
        val maxInputChars = maxChars.coerceAtLeast(1)
        val allVectors = ArrayList<FloatArray>(texts.size)
        var resultDim = dim

        for (batch in texts.chunked(batchSize)) {
            val processed = batch.map { SensitiveTextRedactor.redact(it).take(maxInputChars) }
            val requestBody = try {
                StrictJsonCodec.encode(
                    mapOf(
                        "model" to config.model.trim(),
                        "input" to processed,
                    ),
                )
            } catch (_: Exception) {
                return EmbeddingResult.Failed("invalid_request")
            }
            val outcome = executeRequest(endpoint, requestBody, timeoutMs)
            val vectors = when (outcome) {
                is BatchOutcome.Failed -> return EmbeddingResult.Failed(outcome.reason)
                is BatchOutcome.Success -> outcome.vectors
            }
            for (vector in vectors) {
                if (vector.any { !it.isFinite() }) return EmbeddingResult.Failed("invalid_vector")
                val expectedDim = if (resultDim > 0) resultDim else vector.size
                if (expectedDim <= 0 || vector.size != expectedDim) {
                    return EmbeddingResult.Failed("dimension_mismatch")
                }
                resultDim = expectedDim
                allVectors.add(vector.copyOf())
            }
        }
        if (resultDim <= 0 && allVectors.isNotEmpty()) {
            return EmbeddingResult.Failed("dimension_mismatch")
        }
        dim = resultDim
        return EmbeddingResult.Success(allVectors, resultDim)
    }

    private fun resolveEndpoint(): EndpointCheck {
        if (!config.enabled) return EndpointCheck(unavailableReason = "disabled")
        val rawBase = EmbeddingConfigResolver.normalizeBaseUrl(config.baseUrl)
        if (rawBase.isEmpty()) return EndpointCheck(unavailableReason = "base_url_missing")
        if (config.model.trim().isEmpty()) return EndpointCheck(unavailableReason = "model_missing")
        val uri = try {
            URI(rawBase)
        } catch (_: Exception) {
            return EndpointCheck(unavailableReason = "invalid_base_url")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
            ?: return EndpointCheck(unavailableReason = "invalid_base_url")
        val rawHost = uri.host?.takeIf { it.isNotBlank() }
            ?: return EndpointCheck(unavailableReason = "invalid_base_url")
        if (!uri.userInfo.isNullOrEmpty()) {
            return EndpointCheck(unavailableReason = "invalid_base_url")
        }
        if (scheme != "https" && scheme != "http") {
            return EndpointCheck(unavailableReason = "unsupported_scheme")
        }
        val loopback = isLoopbackHost(rawHost)
        if (scheme == "http" && !loopback) {
            return EndpointCheck(unavailableReason = "insecure_http_endpoint")
        }
        if (!loopback && config.apiKey.isBlank()) {
            return EndpointCheck(unavailableReason = "api_key_missing")
        }
        if (cooldown.isCooling(rawBase, config.model)) {
            return EndpointCheck(unavailableReason = EmbeddingConfigResolver.COOLDOWN_REASON)
        }
        val rawPath = (uri.rawPath ?: "").replace(Regex("/{2,}"), "/").trimEnd('/')
        val path = when {
            rawPath.endsWith("/embeddings") -> rawPath
            rawPath.isEmpty() -> "/v1/embeddings"
            rawPath.endsWith("/v1") -> "$rawPath/embeddings"
            else -> "$rawPath/v1/embeddings"
        }
        val cleanHost = rawHost.trimStart('[').trimEnd(']')
        val hostForUrl = if (cleanHost.contains(':')) "[$cleanHost]" else cleanHost
        val portPart = if (uri.port >= 0) ":${uri.port}" else ""
        val queryPart = if (!uri.rawQuery.isNullOrEmpty()) "?${uri.rawQuery}" else ""
        return EndpointCheck(endpoint = "$scheme://$hostForUrl$portPart$path$queryPart")
    }

    private fun executeRequest(
        endpoint: String,
        requestBody: String,
        timeoutMs: Int,
    ): BatchOutcome {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(endpoint)
            val conn = connectionFactory(url)
            connection = conn
            conn.requestMethod = "POST"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.doInput = true
            conn.doOutput = true
            conn.useCaches = false
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json")
            val apiKey = config.apiKey.trim()
            if (apiKey.isNotEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer $apiKey")
            }
            val bytes = requestBody.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code !in 200..299) {
                runCatching { conn.errorStream?.close() }
                if (code == 404 || code == 405 || code == 501) {
                    cooldown.record(config.baseUrl, config.model)
                }
                return BatchOutcome.Failed("http_$code")
            }
            val responseBytes = conn.inputStream.use { stream ->
                readBounded(stream, MAX_RESPONSE_BYTES)
            } ?: return BatchOutcome.Failed("response_too_large")
            val vectors = parseResponse(responseBytes.toString(Charsets.UTF_8))
                ?: return BatchOutcome.Failed("invalid_response")
            return BatchOutcome.Success(vectors)
        } catch (_: SocketTimeoutException) {
            return BatchOutcome.Failed("timeout")
        } catch (_: IOException) {
            return BatchOutcome.Failed("network_error")
        } catch (_: Exception) {
            return BatchOutcome.Failed("request_failed")
        } finally {
            connection?.disconnect()
        }
    }

    private fun parseResponse(responseText: String): List<FloatArray>? {
        val root = try {
            StrictJsonCodec().parseObject(responseText)
        } catch (_: Exception) {
            return null
        }
        val data = root["data"] as? List<*> ?: return null
        if (data.isEmpty()) return null
        val indexed = ArrayList<IndexedVector>(data.size)
        for (rawItem in data) {
            val item = rawItem as? Map<*, *> ?: return null
            val index = when (val rawIndex = item["index"]) {
                is StrictJsonCodec.JsonNumber -> rawIndex.asIntOrNull() ?: return null
                is Number -> rawIndex.toInt()
                else -> return null
            }
            val embedding = item["embedding"] as? List<*> ?: return null
            if (embedding.isEmpty()) return null
            val vector = FloatArray(embedding.size)
            for (i in embedding.indices) {
                val value = when (val rawValue = embedding[i]) {
                    is StrictJsonCodec.JsonNumber -> rawValue.asDoubleOrNull()
                    is Number -> rawValue.toDouble().takeIf { it.isFinite() }
                    else -> null
                } ?: return null
                if (!value.isFinite()) return null
                vector[i] = value.toFloat()
                if (!vector[i].isFinite()) return null
            }
            indexed.add(IndexedVector(index, vector))
        }
        val sorted = indexed.sortedBy { it.index }
        if (sorted.size != data.size) return null
        for (i in sorted.indices) {
            if (sorted[i].index != i) return null
        }
        return sorted.map { it.vector }
    }

    private fun readBounded(stream: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (out.size() + read > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private data class IndexedVector(val index: Int, val vector: FloatArray)

    private data class EndpointCheck(
        val endpoint: String? = null,
        val unavailableReason: String? = null,
    )

    private sealed class BatchOutcome {
        data class Success(val vectors: List<FloatArray>) : BatchOutcome()
        data class Failed(val reason: String) : BatchOutcome()
    }

    companion object {
        const val DEFAULT_MAX_CHARS = 8000
        const val DEFAULT_PROVIDER_ID = "byok_http"
        private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
    }
}

private fun isLoopbackHost(host: String): Boolean {
    val normalized = host.trim().trimStart('[').trimEnd(']').lowercase(Locale.ROOT)
    return normalized == "127.0.0.1" || normalized == "localhost" || normalized == "::1"
}

private fun isLoopbackBaseUrl(baseUrl: String): Boolean {
    return try {
        val uri = URI(baseUrl.trim())
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val host = uri.host
        (scheme == "http" || scheme == "https") && host != null && isLoopbackHost(host)
    } catch (_: Exception) {
        false
    }
}
