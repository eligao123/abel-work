package org.mobileagent.v2.app.model

import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.TokenUsage
import java.util.Locale

data class TokenUsageSnapshot(
    val promptTokens: Int,
    val completionTokens: Int,
    val cachedTokens: Int = 0,
    val estimated: Boolean = false,
) {
    val totalTokens: Long get() = promptTokens.toLong() + completionTokens

    internal operator fun plus(other: TokenUsageSnapshot): TokenUsageSnapshot = TokenUsageSnapshot(
        sum(promptTokens, other.promptTokens),
        sum(completionTokens, other.completionTokens),
        sum(cachedTokens, other.cachedTokens),
        estimated || other.estimated,
    )

    private fun sum(left: Int, right: Int): Int =
        (left.toLong() + right).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    internal fun fields(): Map<String, Any> = mapOf(
        "promptTokens" to promptTokens,
        "completionTokens" to completionTokens,
        "cachedTokens" to cachedTokens,
        "estimated" to estimated,
    )

    companion object {
        internal fun fromFields(raw: Any?): TokenUsageSnapshot? {
            val fields = raw as? Map<*, *> ?: return null
            val prompt = tokenCount(fields["promptTokens"]) ?: return null
            val completion = tokenCount(fields["completionTokens"]) ?: return null
            return TokenUsageSnapshot(
                prompt, completion, (tokenCount(fields["cachedTokens"]) ?: 0).coerceAtMost(prompt),
                fields["estimated"] == true,
            )
        }

        internal fun fromProvider(raw: Any?): TokenUsageSnapshot? {
            val fields = raw as? Map<*, *> ?: return null
            val prompt = tokenCount(fields["prompt_tokens"] ?: fields["input_tokens"] ?: fields["promptTokenCount"])
                ?: return null
            val completion = tokenCount(fields["completion_tokens"] ?: fields["output_tokens"] ?: fields["candidatesTokenCount"] ?: fields["responseTokenCount"])
                ?: return null
            val details = (fields["prompt_tokens_details"]
                ?: fields["input_tokens_details"]
                ?: fields["input_token_details"]) as? Map<*, *>
            val cached = tokenCount(
                details?.get("cached_tokens")
                    ?: fields["prompt_cache_hit_tokens"]
                    ?: fields["cache_read_input_tokens"]
                    ?: fields["cachedContentTokenCount"],
            ) ?: 0
            return TokenUsageSnapshot(prompt, completion, cached.coerceAtMost(prompt))
        }

        internal fun fromExact(usage: TokenUsage?): TokenUsageSnapshot? {
            val prompt = tokenCount(usage?.promptTokens) ?: return null
            val completion = tokenCount(usage?.completionTokens) ?: return null
            return TokenUsageSnapshot(prompt, completion)
        }

        internal fun estimate(input: String, output: String): TokenUsageSnapshot =
            TokenUsageSnapshot(estimateTokens(input), estimateTokens(output), estimated = true)

        private fun estimateTokens(text: String): Int {
            var weight = 0L
            for (character in text) {
                if (!character.isWhitespace() && !Character.isLowSurrogate(character)) {
                    weight += if (character.code < 0x80) 1 else 4
                }
            }
            return ((weight + 3) / 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        private fun tokenCount(raw: Any?): Int? {
            val number = when (raw) {
                is StrictJsonCodec.JsonNumber -> raw.asLongOrNull()
                is Long -> raw
                is Int -> raw.toLong()
                else -> null
            }
            return number?.takeIf { it >= 0L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
        }
    }
}

class TaskTokenLedger {
    private var total: TokenUsageSnapshot? = null

    @Synchronized
    fun add(usage: TokenUsageSnapshot): TokenUsageSnapshot {
        val next = total?.plus(usage) ?: usage
        total = next
        return next
    }

    @Synchronized
    fun snapshot(): TokenUsageSnapshot? = total
}

object TokenUsageFormatter {
    fun format(usage: TokenUsageSnapshot): String = buildString {
        if (usage.estimated) append('~')
        append('↑').append(compact(usage.promptTokens.toLong()))
        append(" ↓").append(compact(usage.completionTokens.toLong()))
        if (usage.cachedTokens > 0) append(" ⚡").append(compact(usage.cachedTokens.toLong()))
    }

    fun formatTotal(usage: TokenUsageSnapshot): String =
        format(usage) + " · " + compact(usage.totalTokens) + " tok"

    private fun compact(tokens: Long): String = if (tokens < 1_000) tokens.toString() else
        String.format(Locale.ROOT, "%.1f", tokens / 1_000.0).removeSuffix(".0") + "k"
}
