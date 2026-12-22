package org.mobileagent.v2.spi.voice

/** Supported real-time voice engine backends ordered in user-configurable failover chains. */
enum class VoiceEngineKind {
    GEMINI_LIVE,
    OPENAI_REALTIME_COMPAT,
    CASCADE_FALLBACK,
}

/** Deterministic lifecycle state of a real-time full-duplex voice session. */
enum class VoiceSessionState {
    IDLE,
    CONNECTING,
    LISTENING,
    THINKING,
    SPEAKING,
    INTERRUPTED,
    FAILOVER_SWITCHING,
    STOPPED,
    ERROR,
}

/** Flat UniFFI-friendly audio format descriptor (defaults: 16kHz mono uplink, 24kHz mono downlink). */
data class AudioFormatSpec(
    val sampleRateHz: Int,
    val channels: Int = 1,
    val bitsPerSample: Int = 16,
    val frameDurationMs: Int = 20,
) {
    init {
        require(sampleRateHz > 0) { "sampleRateHz must be positive, got $sampleRateHz" }
        require(channels in 1..2) { "channels must be 1 or 2, got $channels" }
        require(bitsPerSample == 16) { "Only 16-bit PCM is supported, got $bitsPerSample" }
        require(frameDurationMs in 10..200) { "frameDurationMs must be within 10..200, got $frameDurationMs" }
    }

    val bytesPerSample: Int get() = (bitsPerSample / 8) * channels
    val bytesPerFrame: Int get() = (sampleRateHz * frameDurationMs / 1000) * bytesPerSample

    companion object {
        val DEFAULT_UPLINK_PCM_16K: AudioFormatSpec = AudioFormatSpec(sampleRateHz = 16_000, channels = 1, bitsPerSample = 16, frameDurationMs = 20)
        val DEFAULT_DOWNLINK_PCM_24K: AudioFormatSpec = AudioFormatSpec(sampleRateHz = 24_000, channels = 1, bitsPerSample = 16, frameDurationMs = 20)
        val DOWNLINK_PCM_16K: AudioFormatSpec = AudioFormatSpec(sampleRateHz = 16_000, channels = 1, bitsPerSample = 16, frameDurationMs = 20)
    }
}

/** Single raw PCM-16 audio frame exchanged between audio hardware and a voice engine. */
data class VoicePcmFrame(
    val pcm16Bytes: ByteArray,
    val sampleRateHz: Int = 16_000,
    val channels: Int = 1,
    val timestampMs: Long = 0L,
) {
    init {
        require(sampleRateHz > 0) { "sampleRateHz must be positive" }
        require(channels in 1..2) { "channels must be 1 or 2" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoicePcmFrame) return false
        return sampleRateHz == other.sampleRateHz &&
            channels == other.channels &&
            timestampMs == other.timestampMs &&
            pcm16Bytes.contentEquals(other.pcm16Bytes)
    }

    override fun hashCode(): Int {
        var result = pcm16Bytes.contentHashCode()
        result = 31 * result + sampleRateHz
        result = 31 * result + channels
        result = 31 * result + timestampMs.hashCode()
        return result
    }
}

/** Optional 1fps JPEG video/screen frame reserved for multimodal real-time voice models. */
data class VoiceVideoFrame(
    val jpegBytes: ByteArray,
    val widthPx: Int,
    val heightPx: Int,
    val mimeType: String = "image/jpeg",
    val timestampMs: Long = 0L,
) {
    init {
        require(widthPx > 0 && heightPx > 0) { "video frame dimensions must be positive" }
        require(mimeType.isNotBlank()) { "mimeType must not be blank" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoiceVideoFrame) return false
        return widthPx == other.widthPx &&
            heightPx == other.heightPx &&
            mimeType == other.mimeType &&
            timestampMs == other.timestampMs &&
            jpegBytes.contentEquals(other.jpegBytes)
    }

    override fun hashCode(): Int {
        var result = jpegBytes.contentHashCode()
        result = 31 * result + widthPx
        result = 31 * result + heightPx
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + timestampMs.hashCode()
        return result
    }
}

/** Flat tool parameter declaration exported to real-time voice backends. */
data class VoiceToolParamSpec(
    val name: String,
    val type: String = "string",
    val description: String,
    val required: Boolean = true,
)

/** Flat UniFFI-friendly tool declaration registered during voice session handshake. */
data class VoiceToolSpec(
    val name: String,
    val description: String,
    val parameters: List<VoiceToolParamSpec> = emptyList(),
)

/** Tool invocation requested by an active voice engine (always routed through fail-closed safety gates). */
data class VoiceToolCallRequest(
    val callId: String,
    val toolName: String,
    val arguments: Map<String, String> = emptyMap(),
    val sourceEngine: VoiceEngineKind,
    val tainted: Boolean = false,
)

/** Structured tool execution result returned back to the voice engine for spoken feedback. */
data class VoiceToolCallResult(
    val callId: String,
    val toolName: String,
    val status: String,
    val ok: Boolean,
    val speechHint: String,
    val payload: Map<String, String> = emptyMap(),
    val errorCode: String? = null,
)

/**
 * Flat UniFFI-friendly endpoint configuration for a single voice engine.
 * Intentionally redacts [apiKey] in [toString] so credentials never leak into logs or stack traces.
 */
data class VoiceEngineEndpointConfig(
    val engineKind: VoiceEngineKind,
    val presetId: String = "",
    val wsUrl: String = "",
    val model: String = "",
    val apiKey: String = "",
    val voiceName: String = "",
    val systemInstruction: String = "",
    val extraHeaders: Map<String, String> = emptyMap(),
    val uplinkFormat: AudioFormatSpec = AudioFormatSpec.DEFAULT_UPLINK_PCM_16K,
    val downlinkFormat: AudioFormatSpec = AudioFormatSpec.DEFAULT_DOWNLINK_PCM_24K,
    val tools: List<VoiceToolSpec> = emptyList(),
) {
    val hasApiKey: Boolean get() = apiKey.isNotBlank()

    override fun toString(): String =
        "VoiceEngineEndpointConfig(engineKind=$engineKind, presetId=$presetId, model=$model, hasApiKey=$hasApiKey)"
}

/** Structured event stream emitted by a [RealtimeVoiceEngine] or session orchestrator. */
sealed class VoiceSessionEvent {
    abstract val timestampMs: Long

    data class StateChanged(
        val state: VoiceSessionState,
        val engineKind: VoiceEngineKind,
        val detail: String = "",
        override val timestampMs: Long = 0L,
    ) : VoiceSessionEvent()

    data class AudioOut(
        val frame: VoicePcmFrame,
        val engineKind: VoiceEngineKind,
        override val timestampMs: Long = frame.timestampMs,
    ) : VoiceSessionEvent()

    data class TranscriptDelta(
        val text: String,
        val isUser: Boolean,
        val isFinal: Boolean,
        val engineKind: VoiceEngineKind,
        override val timestampMs: Long = 0L,
    ) : VoiceSessionEvent()

    data class ToolCall(
        val request: VoiceToolCallRequest,
        override val timestampMs: Long = 0L,
    ) : VoiceSessionEvent()

    data class BargeInDetected(
        val source: String,
        val engineKind: VoiceEngineKind,
        override val timestampMs: Long = 0L,
    ) : VoiceSessionEvent()

    data class EngineSwitched(
        val fromEngine: VoiceEngineKind?,
        val toEngine: VoiceEngineKind,
        val reasonCode: String,
        val userNotice: String,
        override val timestampMs: Long = 0L,
    ) : VoiceSessionEvent()

    data class UsageSnapshot(
        val engineKind: VoiceEngineKind,
        val durationSeconds: Long,
        val estimatedInputAudioTokens: Long,
        val estimatedOutputAudioTokens: Long,
        val reportedPromptTokens: Long = 0L,
        val reportedCompletionTokens: Long = 0L,
        override val timestampMs: Long = 0L,
    ) : VoiceSessionEvent()

    data class SessionError(
        val engineKind: VoiceEngineKind,
        val errorCode: String,
        val message: String,
        val failoverEligible: Boolean = true,
        override val timestampMs: Long = 0L,
    ) : VoiceSessionEvent()
}

/**
 * Pure-Kotlin, zero-Android-dependency real-time voice engine SPI (UniFFI-friendly for future Rust `voice-core`).
 */
interface RealtimeVoiceEngine {
    val engineKind: VoiceEngineKind

    fun connect(
        config: VoiceEngineEndpointConfig,
        onEvent: (VoiceSessionEvent) -> Unit,
    ): Boolean

    fun sendAudioFrame(frame: VoicePcmFrame): Boolean

    fun sendVideoFrame(frame: VoiceVideoFrame): Boolean = false

    fun interrupt(): Boolean

    fun submitToolResult(result: VoiceToolCallResult): Boolean

    fun disconnect(reason: String = "client_disconnect")
}
