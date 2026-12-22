package org.mobileagent.v2.app.voice

import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import org.mobileagent.v2.spi.voice.VoiceSessionEvent

data class VoiceUsageDetails(val usage: TokenUsageSnapshot, val forUser: Boolean)

interface VoiceUsageSource {
    fun usageFor(event: VoiceSessionEvent.UsageSnapshot): VoiceUsageDetails?
}

/** Carries provider metadata through the synchronous callback while retaining the existing SPI event. */
internal class VoiceUsageEvents : VoiceUsageSource {
    private val current = ThreadLocal<Pair<VoiceSessionEvent.UsageSnapshot, VoiceUsageDetails>>()

    override fun usageFor(event: VoiceSessionEvent.UsageSnapshot): VoiceUsageDetails? =
        current.get()?.takeIf { it.first === event }?.second

    fun emit(
        usage: TokenUsageSnapshot,
        engine: VoiceEngineKind,
        timestampMs: Long,
        forUser: Boolean = false,
        deliver: (VoiceSessionEvent) -> Unit,
    ) {
        val event = VoiceSessionEvent.UsageSnapshot(
            engine, 0L, 0L, 0L, usage.promptTokens.toLong(), usage.completionTokens.toLong(), timestampMs,
        )
        val previous = current.get()
        current.set(event to VoiceUsageDetails(usage, forUser))
        try {
            deliver(event)
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }
}
