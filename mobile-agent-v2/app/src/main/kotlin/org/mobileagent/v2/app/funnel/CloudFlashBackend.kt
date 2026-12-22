package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.TokenUsage
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * Cloud L2 Fast Orchestrator implementing [OrchestratorBackend].
 * Defaults to reusing the primary configured model with effort=low + static cache prefix
 * (maximizing prompt prefix cache hit rate), or an optional independent Flash override.
 */
class CloudFlashBackend(
    private val endpointUrl: String,
    private val model: String,
    private val apiKey: String,
    private val clock: Clock,
    private val effort: ReasoningEffort = ReasoningEffort.AUTO,
    private val emergencyKilled: () -> Boolean = { false },
    private val onUsageSnapshot: (TokenUsageSnapshot) -> Unit = {},
    private val connectionFactory: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) : OrchestratorBackend {
    override val backendTag: String = BACKEND_TAG

    override fun decide(input: OrchestratorCompactInput, deadlineNanos: Long): OrchestratorDecisionOutput {
        if (emergencyKilled() || Thread.currentThread().isInterrupted) {
            return escalated("EMERGENCY_STOPPED")
        }
        val effectiveEffort = resolveEffectiveEffort(model, effort)
        val payload = buildRequestJson(
            model = model,
            systemPrefix = OrchestratorPromptCodec.STATIC_CACHE_PREFIX,
            userPrompt = OrchestratorPromptCodec.buildDynamicUserPrompt(input),
            effort = effectiveEffort,
            endpointHost = runCatching { CloudSlowBrainProtocol.requireHttpsEndpoint(endpointUrl).host }.getOrNull(),
        ).toByteArray(Charsets.UTF_8)

        val start = clock.monotonicNanos()
        val cap = TimeUnit.SECONDS.toNanos(MAX_FLASH_TIMEOUT_SECONDS)
        val duration = if (deadlineNanos <= 0L) cap else (deadlineNanos - start).coerceAtMost(cap)
        if (duration <= 0L) return escalated("DEADLINE_EXPIRED")
        val deadline = start + duration

        val url = try {
            CloudSlowBrainProtocol.chatCompletionsEndpoint(endpointUrl).toURL()
        } catch (_: Exception) {
            return escalated("INVALID_ENDPOINT")
        }

        val connection = try {
            connectionFactory(url)
        } catch (_: Exception) {
            return escalated("CONNECTION_OPEN_FAILED")
        }
        val cutoff = deadlines.schedule({ runCatching { connection.disconnect() } }, duration, TimeUnit.NANOSECONDS)
        var consumed = false
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(payload.size)
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Authorization", "Bearer $apiKey")
            connection.connectTimeout = timeoutMillis(deadline)
            connection.readTimeout = timeoutMillis(deadline)
            connection.connect()
            checkDeadline(deadline)
            connection.outputStream.use { it.write(payload) }
            connection.readTimeout = timeoutMillis(deadline)
            val status = connection.responseCode
            if (status !in 200..299) {
                runCatching { connection.errorStream?.use { readBounded(it, deadline) } }
                consumed = true
                return escalated("FLASH_HTTP_$status")
            }
            val bytes = connection.inputStream.use { readBounded(it, deadline) }
            consumed = true
            val rawJson = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            return parseCompletionResponse(
                rawJson = rawJson,
                allowedPathwayIds = input.candidatePathways.mapTo(hashSetOf()) { it.pathwayId },
                allowedTools = input.availableTools.toSet(),
            )
        } catch (_: SocketTimeoutException) {
            return escalated("FLASH_TIMEOUT")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return escalated("FLASH_INTERRUPTED")
        } catch (_: Exception) {
            return escalated("FLASH_IO_ERROR")
        } finally {
            cutoff.cancel(false)
            if (!consumed) runCatching { connection.disconnect() }
        }
    }

    internal fun parseCompletionResponse(
        rawJson: String,
        allowedPathwayIds: Set<String> = emptySet(),
        allowedTools: Set<String> = emptySet(),
    ): OrchestratorDecisionOutput {
        val root = runCatching { jsonCodec.parseObject(rawJson) }.getOrNull()
            ?: return escalated("FLASH_INVALID_ENVELOPE")
        val usageMap = root["usage"] as? Map<*, *> ?: return escalated("FLASH_USAGE_MISSING")
        val prompt = (usageMap["prompt_tokens"] as? JsonNumber)?.asLongOrNull()?.takeIf { it >= 0L }
            ?: return escalated("FLASH_USAGE_INVALID")
        val completion = (usageMap["completion_tokens"] as? JsonNumber)?.asLongOrNull()?.takeIf { it >= 0L }
            ?: return escalated("FLASH_USAGE_INVALID")
        val cached = ((usageMap["prompt_tokens_details"] as? Map<*, *>)?.get("cached_tokens") as? JsonNumber)
            ?.asLongOrNull()?.takeIf { it >= 0L }
            ?: (usageMap["prompt_cache_hit_tokens"] as? JsonNumber)?.asLongOrNull()?.takeIf { it >= 0L }
            ?: 0L
        val usage = TokenUsage(prompt, completion)
        if (!usage.isExactAndNonNegative()) return escalated("FLASH_USAGE_OVERFLOW")
        val snapshot = TokenUsageSnapshot(
            promptTokens = prompt.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            completionTokens = completion.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            cachedTokens = cached.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
        runCatching { onUsageSnapshot(snapshot) }

        val choices = root["choices"] as? List<*> ?: return escalated("FLASH_CHOICES_MISSING", usage, snapshot)
        val first = choices.singleOrNull() as? Map<*, *> ?: return escalated("FLASH_CHOICE_INVALID", usage, snapshot)
        if (first["finish_reason"] == "length") return escalated("FLASH_TRUNCATED", usage, snapshot)
        val message = first["message"] as? Map<*, *> ?: return escalated("FLASH_MESSAGE_MISSING", usage, snapshot)
        val content = (message["content"] as? String)?.takeIf { it.isNotBlank() }
            ?: return escalated("FLASH_EMPTY_CONTENT", usage, snapshot)

        return OrchestratorPromptCodec.parseDecisionJson(
            rawContent = content,
            usage = usage,
            displayUsage = snapshot,
            backendTag = backendTag,
            allowedPathwayIds = allowedPathwayIds,
            allowedTools = allowedTools,
        )
    }

    private fun checkDeadline(deadline: Long): Long {
        if (emergencyKilled() || Thread.currentThread().isInterrupted) throw SocketTimeoutException("cancelled")
        val rem = deadline - clock.monotonicNanos()
        if (rem <= 0L) throw SocketTimeoutException("deadline expired")
        return rem
    }

    private fun timeoutMillis(deadline: Long): Int =
        (checkDeadline(deadline) / 1_000_000L).coerceAtLeast(1L).toInt()

    private fun readBounded(input: InputStream, deadline: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            checkDeadline(deadline)
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= MAX_RESPONSE_BYTES) { "flash response exceeds limit" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun escalated(
        reason: String,
        usage: TokenUsage = TokenUsage(0L, 0L),
        displayUsage: TokenUsageSnapshot? = TokenUsageSnapshot.fromExact(usage),
    ) = OrchestratorDecisionOutput(
        decision = OrchestratorDecisionKind.ESCALATE_SLOW_BRAIN,
        escalationReason = reason,
        usage = usage,
        displayUsage = displayUsage,
        backendTag = backendTag,
    )

    companion object {
        const val BACKEND_TAG = "CLOUD_FLASH"
        private const val MAX_FLASH_TIMEOUT_SECONDS = 12L
        private const val MAX_RESPONSE_BYTES = 524_288
        private val jsonCodec = StrictJsonCodec(maxDepth = 24, rejectDuplicateKeys = true, rejectUnescapedControls = true)
        private val deadlines = ScheduledThreadPoolExecutor(1) { r ->
            Thread(r, "mars-flash-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        /**
         * Resolves outbound effort for L2:
         * - AUTO -> LOW on thinking models (saves reasoning tokens/latency while reusing main model),
         *           DEFAULT (field omitted) on non-thinking models so gateways never reject with HTTP 400.
         * - Any explicit user choice (NONE / MINIMAL / LOW / MEDIUM / HIGH / DEFAULT) is honored verbatim.
         */
        fun resolveEffectiveEffort(model: String, configured: ReasoningEffort): ReasoningEffort =
            when (configured) {
                ReasoningEffort.AUTO ->
                    if (CloudSlowBrainProtocol.isThinkingModel(model)) ReasoningEffort.LOW else ReasoningEffort.DEFAULT
                else -> configured
            }

        internal fun buildRequestJson(
            model: String,
            systemPrefix: String,
            userPrompt: String,
            effort: ReasoningEffort,
            endpointHost: String?,
        ): String {
            val effortField = effort.wireValue?.let { ",\"reasoning_effort\":${StrictJsonCodec.quote(it)}" }.orEmpty()
            val maxTokens = when (effort) {
                ReasoningEffort.MEDIUM, ReasoningEffort.HIGH -> 1024
                ReasoningEffort.LOW, ReasoningEffort.MINIMAL -> 512
                else -> 320
            }
            val modelId = model.substringAfterLast('/').lowercase()
            val tokenField = if (endpointHost.equals("api.openai.com", ignoreCase = true) &&
                (modelId.startsWith("gpt-5") || modelId.startsWith("o1") || modelId.startsWith("o3") || modelId.startsWith("o4"))
            ) "max_completion_tokens" else "max_tokens"
            return "{\"model\":${StrictJsonCodec.quote(model)}$effortField,\"$tokenField\":$maxTokens,\"messages\":[" +
                "{\"role\":\"system\",\"content\":${StrictJsonCodec.quote(systemPrefix)}}," +
                "{\"role\":\"user\",\"content\":${StrictJsonCodec.quote(userPrompt)}}]}"
        }
    }
}
