package org.mobileagent.v2.app.voice

/** Streaming, allocation-light phrase matcher. It accepts ASR prefixes without waiting for EOS. */
class VoiceEmergencyStopMatcher(
    private val debounceMs: Long = 1_500L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Match(val phrase: String, val matchedAtMs: Long)

    private var lastMatchMs = Long.MIN_VALUE

    @Synchronized
    fun match(partial: String): Match? {
        val text = partial.filterNot(Char::isWhitespace).lowercase()
        if (text.isEmpty() || hasExcludedContext(text)) return null
        val phrase = when {
            exactPhrases.any(text::contains) -> exactPhrases.first(text::contains)
            text.length <= 4 || urgentTrailingFragments.any(text::endsWith) ->
                phoneticPhrases.firstOrNull(text::contains)
            else -> null
        } ?: return null
        val now = nowMs()
        if (lastMatchMs != Long.MIN_VALUE && now - lastMatchMs < debounceMs) return null
        lastMatchMs = now
        return Match(phrase, now)
    }

    @Synchronized
    fun reset() { lastMatchMs = Long.MIN_VALUE }

    private fun hasExcludedContext(text: String): Boolean = exclusions.any(text::contains)

    companion object {
        val exactPhrases = listOf("急停", "别动", "停下", "停止", "停一下", "别点了")
        private val phoneticPhrases = listOf(
            "几停", "极停", "记停", "别懂", "别冻", "听下", "停滞", "听止", "听一下", "别电了", "别垫了",
        )
        private val urgentTrailingFragments = listOf("几停", "极停", "记停", "别懂", "别冻", "听下", "停滞", "听止", "别电了", "别垫了")
        private val exclusions = listOf(
            "停车场", "停靠", "暂停营业", "不停", "停留", "停电", "停水", "停机", "停业",
            "帮我听", "听一下这首歌", "这首歌", "点杯", "生椰拿铁",
        )
    }
}

enum class S8VoiceDecision { FORBIDDEN_APPROVAL, CANCEL_OR_ESTOP, IGNORE }

object S8VoiceActionPolicy {
    private val approvals = setOf("确认支付", "同意", "付款", "好的", "买吧", "确认")
    private val cancels = setOf("取消", "拒绝", "不要了", "急停", "别动", "停下")

    fun decide(text: String): S8VoiceDecision {
        val normalized = text.filterNot(Char::isWhitespace)
        return when {
            approvals.any(normalized::contains) -> S8VoiceDecision.FORBIDDEN_APPROVAL
            cancels.any(normalized::contains) -> S8VoiceDecision.CANCEL_OR_ESTOP
            else -> S8VoiceDecision.IGNORE
        }
    }
}

/** Pure Kotlin silence/dead-frame monitor for continuous microphone health. */
class VoiceEstopAudioHealthMonitor(private val deadFrameLimit: Int = 8) {
    private var consecutiveDeadFrames = 0

    fun onPcmFrame(samples: ShortArray, count: Int = samples.size): String? {
        val alive = (0 until count.coerceIn(0, samples.size)).any { samples[it].toInt() != 0 }
        consecutiveDeadFrames = if (alive) 0 else consecutiveDeadFrames + 1
        return if (consecutiveDeadFrames >= deadFrameLimit) "AUDIO_SILENCE" else null
    }

    fun onDegradation(reason: String): String = reason
    fun reset() { consecutiveDeadFrames = 0 }
}
