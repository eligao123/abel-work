package org.mobileagent.v2.app.screen

import android.content.Context
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.StreamingChatRequest
import org.mobileagent.v2.app.chat.ChatAttachmentCodec
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

data class ScreenAnalysisEndpointConfig(
    val baseUrl: String,
    val model: String,
    val apiKey: String,
) {
    override fun toString(): String =
        "ScreenAnalysisEndpointConfig(baseUrl=$baseUrl, model=$model, keyPresent=${apiKey.isNotBlank()})"

    companion object {
        fun fromConfigStore(context: Context): ScreenAnalysisEndpointConfig? {
            val settings = runCatching { EncryptedConfigStore(context.applicationContext).load() }.getOrNull() ?: return null
            val key = settings.apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val model = settings.primaryModel.trim().ifEmpty { settings.model.trim() }
            if (model.isBlank() || settings.baseUrl.isBlank()) return null
            return ScreenAnalysisEndpointConfig(
                baseUrl = settings.baseUrl.trim(),
                model = model,
                apiKey = key,
            )
        }
    }
}

data class ScreenAnalysisRequest(
    val preset: ScreenAnalysisPreset,
    val representation: ScreenRepresentation,
    val jpegBytes: ByteArray? = null,
    val requestedTrack: AnalysisTrack = representation.suggestedTrack,
    val preNotice: String? = null,
)

sealed interface ScreenAnalysisResult {
    val preset: ScreenAnalysisPreset
    val elapsedMs: Long

    data class Success(
        override val preset: ScreenAnalysisPreset,
        val summary: String,
        val rawText: String,
        val actualTrack: AnalysisTrack,
        val degradedNotice: String? = null,
        val extractedProduct: ExtractedProductInfo? = null,
        override val elapsedMs: Long = 0L,
    ) : ScreenAnalysisResult

    data class ProtectedSkipped(
        override val preset: ScreenAnalysisPreset,
        val notice: String,
        override val elapsedMs: Long = 0L,
    ) : ScreenAnalysisResult

    data class Failure(
        override val preset: ScreenAnalysisPreset,
        val userMessage: String,
        val recoverable: Boolean = true,
        override val elapsedMs: Long = 0L,
    ) : ScreenAnalysisResult
}

interface ScreenAnalysisTransport {
    fun analyze(request: ScreenAnalysisRequest): ScreenAnalysisResult
}

/**
 * Thin standalone OpenAI-compatible HTTPS adapter for edge screen analysis.
 * Reuses the user's configured endpoint/model/key without mutating the global slow-brain pool.
 * Supports automatic HTTP 400 multimodal -> pure pseudo-JSX text fallback.
 */
class ScreenAnalysisCloudClient(
    private val endpointConfigProvider: () -> ScreenAnalysisEndpointConfig?,
    private val connectionFactory: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    private val clockNanos: () -> Long = System::nanoTime,
    private val isCancelled: () -> Boolean = { false },
    private val timeoutMillis: Int = DEFAULT_TIMEOUT_MS,
) : ScreenAnalysisTransport {

    override fun analyze(request: ScreenAnalysisRequest): ScreenAnalysisResult {
        val startedNanos = clockNanos()
        fun elapsedMs(): Long = ((clockNanos() - startedNanos).coerceAtLeast(0L)) / 1_000_000L

        val config = endpointConfigProvider()
            ?: return ScreenAnalysisResult.Failure(
                preset = request.preset,
                userMessage = "未配置云端模型或 API Key，请先在设置中完成配置",
                recoverable = true,
                elapsedMs = elapsedMs(),
            )
        if (isCancelled()) {
            return ScreenAnalysisResult.Failure(request.preset, "界面分析已取消", recoverable = true, elapsedMs = elapsedMs())
        }

        val endpointUrl = runCatching {
            CloudSlowBrainProtocol.chatCompletionsEndpoint(config.baseUrl).toURL()
        }.getOrElse {
            return ScreenAnalysisResult.Failure(
                preset = request.preset,
                userMessage = "模型服务地址配置无效，请检查设置",
                recoverable = true,
                elapsedMs = elapsedMs(),
            )
        }

        val wantsMultimodal = request.requestedTrack == AnalysisTrack.MULTIMODAL && request.jpegBytes != null
        if (!wantsMultimodal) {
            return executeSingleTrack(
                config = config,
                endpointUrl = endpointUrl,
                request = request,
                withImage = false,
                notice = request.preNotice,
                elapsedMs = ::elapsedMs,
            )
        }

        val multimodalAttempt = attemptHttp(config, endpointUrl, request, withImage = true)
        return when (multimodalAttempt) {
            is HttpOutcome.Success -> buildSuccess(
                preset = request.preset,
                rawContent = multimodalAttempt.content,
                actualTrack = AnalysisTrack.MULTIMODAL,
                degradedNotice = request.preNotice,
                elapsedMs = elapsedMs(),
            )
            is HttpOutcome.HttpError -> {
                val shouldFallbackToText = multimodalAttempt.status == 400 ||
                    (multimodalAttempt.status in setOf(415, 422) &&
                        multimodalAttempt.errorBody?.let(StreamingChatRequest::unsupportedImage) == true)
                if (!shouldFallbackToText || isCancelled()) {
                    ScreenAnalysisResult.Failure(
                        preset = request.preset,
                        userMessage = sanitizeMessage("云端分析失败（HTTP ${multimodalAttempt.status}）", config.apiKey),
                        recoverable = true,
                        elapsedMs = elapsedMs(),
                    )
                } else {
                    val notice = combineNotices(request.preNotice, MULTIMODAL_FALLBACK_NOTICE)
                    executeSingleTrack(
                        config = config,
                        endpointUrl = endpointUrl,
                        request = request,
                        withImage = false,
                        notice = notice,
                        elapsedMs = ::elapsedMs,
                    )
                }
            }
            is HttpOutcome.TransportError -> ScreenAnalysisResult.Failure(
                preset = request.preset,
                userMessage = sanitizeMessage(multimodalAttempt.userMessage, config.apiKey),
                recoverable = true,
                elapsedMs = elapsedMs(),
            )
        }
    }

    private fun executeSingleTrack(
        config: ScreenAnalysisEndpointConfig,
        endpointUrl: URL,
        request: ScreenAnalysisRequest,
        withImage: Boolean,
        notice: String?,
        elapsedMs: () -> Long,
    ): ScreenAnalysisResult = when (val outcome = attemptHttp(config, endpointUrl, request, withImage)) {
        is HttpOutcome.Success -> buildSuccess(
            preset = request.preset,
            rawContent = outcome.content,
            actualTrack = if (withImage) AnalysisTrack.MULTIMODAL else AnalysisTrack.JSX_ONLY,
            degradedNotice = notice,
            elapsedMs = elapsedMs(),
        )
        is HttpOutcome.HttpError -> ScreenAnalysisResult.Failure(
            preset = request.preset,
            userMessage = sanitizeMessage("云端分析失败（HTTP ${outcome.status}）", config.apiKey),
            recoverable = true,
            elapsedMs = elapsedMs(),
        )
        is HttpOutcome.TransportError -> ScreenAnalysisResult.Failure(
            preset = request.preset,
            userMessage = sanitizeMessage(outcome.userMessage, config.apiKey),
            recoverable = true,
            elapsedMs = elapsedMs(),
        )
    }

    private fun buildSuccess(
        preset: ScreenAnalysisPreset,
        rawContent: String,
        actualTrack: AnalysisTrack,
        degradedNotice: String?,
        elapsedMs: Long,
    ): ScreenAnalysisResult {
        val trimmed = rawContent.trim()
        val extracted = if (preset == ScreenAnalysisPreset.PRODUCT_EXTRACT) {
            ExtractedProductInfo.parse(trimmed)
        } else {
            null
        }
        val summary = when {
            extracted != null -> extracted.toReadableSummary()
            trimmed.isNotEmpty() -> trimmed
            else -> "模型未返回有效分析内容"
        }
        return ScreenAnalysisResult.Success(
            preset = preset,
            summary = summary,
            rawText = trimmed,
            actualTrack = actualTrack,
            degradedNotice = degradedNotice,
            extractedProduct = extracted,
            elapsedMs = elapsedMs,
        )
    }

    private fun attemptHttp(
        config: ScreenAnalysisEndpointConfig,
        endpointUrl: URL,
        request: ScreenAnalysisRequest,
        withImage: Boolean,
    ): HttpOutcome {
        if (isCancelled()) return HttpOutcome.TransportError("界面分析已取消")
        val bodyBytes = buildRequestBody(config, endpointUrl.host, request, withImage).toByteArray(Charsets.UTF_8)
        var connection: HttpsURLConnection? = null
        return try {
            val conn = connectionFactory(endpointUrl).also { connection = it }
            conn.requestMethod = "POST"
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(bodyBytes.size)
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
            conn.connectTimeout = timeoutMillis
            conn.readTimeout = timeoutMillis
            conn.connect()
            if (isCancelled()) return HttpOutcome.TransportError("界面分析已取消")
            conn.outputStream.use { it.write(bodyBytes) }
            val status = conn.responseCode
            if (status !in 200..299) {
                val errBody = runCatching {
                    conn.errorStream?.use { decodeBounded(readBounded(it)) }
                }.getOrNull()
                return HttpOutcome.HttpError(status, errBody)
            }
            val rawResponse = conn.inputStream.use { decodeBounded(readBounded(it)) }
            val text = parseAssistantText(rawResponse)
                ?: return HttpOutcome.TransportError("模型返回格式异常，请稍后重试")
            HttpOutcome.Success(text)
        } catch (_: SocketTimeoutException) {
            HttpOutcome.TransportError("分析请求超时，请稍后重试")
        } catch (_: CharacterCodingException) {
            HttpOutcome.TransportError("模型响应编码异常，请稍后重试")
        } catch (error: IOException) {
            HttpOutcome.TransportError("网络请求失败：${error.message ?: error.javaClass.simpleName}")
        } catch (_: RuntimeException) {
            HttpOutcome.TransportError("无法连接云端模型服务")
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun readBounded(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            if (isCancelled()) throw SocketTimeoutException("cancelled")
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= MAX_RESPONSE_BYTES) { "response exceeds limit" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeBounded(bytes: ByteArray): String =
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()

    internal fun buildRequestBody(
        config: ScreenAnalysisEndpointConfig,
        endpointHost: String,
        request: ScreenAnalysisRequest,
        withImage: Boolean,
    ): String {
        val systemPrompt = ScreenAnalysisPromptBuilder.buildSystemPrompt(request.preset)
        val userPrompt = ScreenAnalysisPromptBuilder.buildUserTextPrompt(
            preset = request.preset,
            representation = request.representation,
            hasScreenshot = withImage && request.jpegBytes != null,
        )
        val userContent: Any = if (withImage && request.jpegBytes != null) {
            listOf(
                ChatAttachmentCodec.textBlock(userPrompt),
                ChatAttachmentCodec.imageBlock(request.jpegBytes),
            )
        } else {
            userPrompt
        }

        val modelId = config.model.substringAfterLast('/').lowercase(Locale.ROOT)
        val useCompletionTokens = endpointHost.equals("api.openai.com", ignoreCase = true) &&
            (modelId.startsWith("o1") || modelId.startsWith("o3") || modelId.startsWith("o4") || modelId.startsWith("gpt-5"))
        val tokenKey = if (useCompletionTokens) "max_completion_tokens" else "max_tokens"

        val payload = linkedMapOf<String, Any?>(
            "model" to config.model,
            "stream" to false,
            tokenKey to DEFAULT_MAX_OUTPUT_TOKENS,
            "messages" to listOf(
                mapOf("role" to "system", "content" to systemPrompt),
                mapOf("role" to "user", "content" to userContent),
            ),
        )
        return StrictJsonCodec.encode(payload)
    }

    internal fun parseAssistantText(rawJson: String): String? {
        val root = runCatching { StrictJsonCodec(maxDepth = 16).parseObject(rawJson) }.getOrNull() ?: return null
        val choices = root["choices"] as? List<*> ?: return null
        val first = choices.firstOrNull() as? Map<*, *> ?: return null
        val message = first["message"] as? Map<*, *> ?: return null
        return when (val content = message["content"]) {
            is String -> content.trim().takeIf { it.isNotEmpty() }
            is List<*> -> content.mapNotNull { part ->
                val block = part as? Map<*, *> ?: return@mapNotNull null
                (block["text"] as? String)?.takeIf { it.isNotBlank() }
            }.joinToString("\n").trim().takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    private sealed interface HttpOutcome {
        data class Success(val content: String) : HttpOutcome
        data class HttpError(val status: Int, val errorBody: String?) : HttpOutcome
        data class TransportError(val userMessage: String) : HttpOutcome
    }

    companion object {
        const val MULTIMODAL_FALLBACK_NOTICE = "当前模型不支持识图，已自动降级为界面文本分析"
        private const val DEFAULT_TIMEOUT_MS = 25_000
        private const val DEFAULT_MAX_OUTPUT_TOKENS = 700
        private const val MAX_RESPONSE_BYTES = 512 * 1024

        private val BEARER_TOKEN_REGEX = Regex("Bearer\\s+[A-Za-z0-9._\\-+/=]+", RegexOption.IGNORE_CASE)

        fun combineNotices(first: String?, second: String?): String? =
            listOfNotNull(first?.trim()?.takeIf { it.isNotEmpty() }, second?.trim()?.takeIf { it.isNotEmpty() })
                .distinct()
                .joinToString("；")
                .takeIf { it.isNotEmpty() }

        fun sanitizeMessage(raw: String, apiKey: String): String {
            var cleaned = BEARER_TOKEN_REGEX.replace(raw, "Bearer [REDACTED]")
            if (apiKey.isNotBlank()) {
                cleaned = cleaned.replace(apiKey, "[REDACTED]")
            }
            return cleaned
        }
    }
}
