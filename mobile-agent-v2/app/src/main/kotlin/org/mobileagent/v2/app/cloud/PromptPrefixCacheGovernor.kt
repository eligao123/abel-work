package org.mobileagent.v2.app.cloud

import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.net.URL
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.Locale

enum class CacheProtocolDialect {
    OPENAI_COMPATIBLE, ANTHROPIC_COMPATIBLE;

    companion object {
        fun detect(endpoint: URL): CacheProtocolDialect = if (
            endpoint.host.contains("anthropic", true) || endpoint.path.endsWith("/messages")
        ) ANTHROPIC_COMPATIBLE else OPENAI_COMPATIBLE
    }
}

enum class CacheExtensionField {
    PROMPT_CACHE_KEY, CACHE_CONTROL, STREAM_OPTIONS, RESPONSE_FORMAT, REASONING_EFFORT,
}

data class EndpointCacheCapabilities(
    val supportsPromptCacheKey: Boolean = true,
    val supportsCacheControl: Boolean = true,
    val supportsStreamOptions: Boolean = true,
    val supportsResponseFormat: Boolean = true,
    val supportsReasoningEffort: Boolean = true,
)

internal fun endpointCapabilityKey(endpoint: URL, model: String): Triple<String, Int, String> = Triple(
    endpoint.host.lowercase(Locale.ROOT),
    endpoint.port.takeIf { it != -1 } ?: 443,
    "${endpoint.path}\u0000${model.trim().lowercase(Locale.ROOT)}",
)

object EndpointCapabilityCache {
    private const val MAX_ENTRIES = 128
    private val entries = object : LinkedHashMap<Triple<String, Int, String>, EndpointCacheCapabilities>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<String, Int, String>, EndpointCacheCapabilities>?) = size > MAX_ENTRIES
    }

    @Synchronized fun get(key: Triple<String, Int, String>): EndpointCacheCapabilities = entries[key] ?: EndpointCacheCapabilities()

    @Synchronized fun markUnsupported(key: Triple<String, Int, String>, field: CacheExtensionField) {
        val old = get(key)
        entries[key] = when (field) {
            CacheExtensionField.PROMPT_CACHE_KEY -> old.copy(supportsPromptCacheKey = false)
            CacheExtensionField.CACHE_CONTROL -> old.copy(supportsCacheControl = false)
            CacheExtensionField.STREAM_OPTIONS -> old.copy(supportsStreamOptions = false)
            CacheExtensionField.RESPONSE_FORMAT -> old.copy(supportsResponseFormat = false)
            CacheExtensionField.REASONING_EFFORT -> old.copy(supportsReasoningEffort = false)
        }
    }

    @Synchronized fun clearForTesting() = entries.clear()
}

object CanonicalJsonSerializer {
    fun encode(value: Any?): String = StrictJsonCodec.encode(canonical(value))

    private fun canonical(value: Any?): Any? = when (value) {
        is Map<*, *> -> value.entries.sortedBy { it.key.toString() }.associateTo(LinkedHashMap()) { it.key.toString() to canonical(it.value) }
        is List<*> -> value.map(::canonical)
        is Array<*> -> value.map(::canonical)
        else -> value
    }
}

class PromptPrefixCacheGovernor(
    sessionId: String,
    model: String,
    val dialect: CacheProtocolDialect = CacheProtocolDialect.OPENAI_COMPATIBLE,
    private val epochCompactionThresholdTokens: Int = 1_400,
    private val maxEpochTurns: Int = 8,
) {
    data class HistoryTurn(val assistantContent: String, val userOutcome: String)
    data class SplitStepPrompt(val stablePrefix: String, val dynamicTail: String, val actionJsonCorrection: Boolean)

    val promptCacheKey: String = "mars_" + MessageDigest.getInstance("SHA-256")
        .digest("$sessionId:$model".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(24)

    private var frozenPrefix: String? = null
    private val history = mutableListOf<HistoryTurn>()
    var epoch: Int = 0
        private set
    var epochCheckpoint: String? = null
        private set

    @Synchronized fun splitMode1Prompt(prompt: String): SplitStepPrompt {
        val markers = listOf("TASK_PLAN\n", "EARLIER_SUMMARY\n", "RECENT_ACTION_HISTORY\n", "SURFACE_META ", "GUARDRAIL_META ", "STATE_DIFF_RECEIPT\n", "<SURFACE_DATA_")
        val start = markers.map { prompt.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: prompt.length
        val rawStable = prompt.substring(0, start)
        val correction = prompt.contains(CloudSlowBrainProtocol.ACTION_JSON_CORRECTION_HEADER) ||
            prompt.contains(CloudSlowBrainProtocol.ACTION_JSON_CORRECTION)
        val stable = rawStable.replace(CloudSlowBrainProtocol.ACTION_JSON_CORRECTION_HEADER, "")
        if (frozenPrefix != stable) {
            frozenPrefix = stable
            history.clear()
            epochCheckpoint = null
        }
        val tail = prompt.substring(start).let { rest ->
            val cleanTail = rest.replace(CloudSlowBrainProtocol.ACTION_JSON_CORRECTION_HEADER, "")
                .replace(CloudSlowBrainProtocol.ACTION_JSON_CORRECTION, "")
                .trimEnd()
            if (correction) cleanTail + "\n" + CloudSlowBrainProtocol.ACTION_JSON_CORRECTION else cleanTail
        }
        return SplitStepPrompt(frozenPrefix!!, tail, correction)
    }

    @Synchronized fun recordCompletedTurn(assistantSummary: String, userOutcome: String) {
        val summary = assistantSummary.trim()
        val outcome = userOutcome.trim()
        if (summary.isEmpty()) return
        val turn = HistoryTurn(summary, outcome)
        if (history.lastOrNull() == turn) return
        history += turn
        val tokenEstimate = history.sumOf { (it.assistantContent.length + it.userOutcome.length + 3) / 4 }
        if (tokenEstimate > epochCompactionThresholdTokens || history.size > maxEpochTurns) {
            epoch++
            val compacted = history.joinToString(" ") { "${it.assistantContent} ${it.userOutcome}" }.take(1_200)
            epochCheckpoint = "EPOCH_CHECKPOINT epoch=$epoch $compacted"
            history.clear()
        }
    }

    @Synchronized fun buildMessages(systemPrompt: String, stepPrompt: String): List<Map<String, Any?>> {
        val split = splitMode1Prompt(stepPrompt)
        return buildList {
            add(mapOf("role" to "system", "content" to systemPrompt))
            add(mapOf("role" to "user", "content" to split.stablePrefix))
            epochCheckpoint?.let { add(mapOf("role" to "user", "content" to it)) }
            history.forEach { turn ->
                add(mapOf("role" to "assistant", "content" to turn.assistantContent))
                add(mapOf("role" to "user", "content" to turn.userOutcome))
            }
            add(mapOf("role" to "user", "content" to split.dynamicTail))
        }
    }

    fun applyCacheProtocol(baseRequestFields: Map<String, Any?>, capabilities: EndpointCacheCapabilities, streaming: Boolean): String {
        val fields = LinkedHashMap(baseRequestFields)
        if (!capabilities.supportsResponseFormat) fields.remove("response_format")
        if (dialect == CacheProtocolDialect.OPENAI_COMPATIBLE) {
            if (capabilities.supportsPromptCacheKey) fields["prompt_cache_key"] = promptCacheKey
            if (streaming && capabilities.supportsStreamOptions) fields["stream_options"] = mapOf("include_usage" to true)
        } else if (capabilities.supportsCacheControl) {
            var messages = fields["messages"] as? List<*> ?: emptyList<Any?>()
            val systemMessage = (messages.firstOrNull() as? Map<*, *>)?.takeIf { it["role"] == "system" }
            if (systemMessage != null) {
                fields["system"] = listOf(mapOf("type" to "text", "text" to systemMessage["content"], "cache_control" to mapOf("type" to "ephemeral")))
                messages = messages.drop(1)
            } else if (fields["system"] is String) {
                fields["system"] = listOf(mapOf("type" to "text", "text" to fields["system"], "cache_control" to mapOf("type" to "ephemeral")))
            }
            val stableIndex = (messages.size - 2).coerceAtLeast(0)
            fields["messages"] = messages.mapIndexed { index, value ->
                if (index != stableIndex || value !is Map<*, *>) value else value.toMutableMap().also {
                    it["cache_control"] = mapOf("type" to "ephemeral")
                }
            }
        }
        if (streaming) fields["stream"] = true
        return CanonicalJsonSerializer.encode(fields)
    }

    fun detectUnsupportedExtension(statusCode: Int, errorBody: String?): CacheExtensionField? {
        if (statusCode !in setOf(400, 422)) return null
        val text = errorBody?.lowercase() ?: return null
        val rejected = listOf("unsupported", "not supported", "unknown", "unrecognized", "unexpected", "invalid", "extra_forbidden", "不支持", "未知").any(text::contains)
        if (!rejected) return null
        return when {
            "reasoning_effort" in text || "reasoning effort" in text -> CacheExtensionField.REASONING_EFFORT
            "prompt_cache_key" in text -> CacheExtensionField.PROMPT_CACHE_KEY
            "cache_control" in text -> CacheExtensionField.CACHE_CONTROL
            "stream_options" in text || "include_usage" in text -> CacheExtensionField.STREAM_OPTIONS
            "response_format" in text -> CacheExtensionField.RESPONSE_FORMAT
            else -> null
        }
    }
}
