package org.mobileagent.v2.app.voice.plugins

import org.mobileagent.v2.app.voice.JdkWssWebSocketClient
import org.mobileagent.v2.app.voice.VoiceJson
import org.mobileagent.v2.app.voice.VoiceJson.arr
import org.mobileagent.v2.app.voice.VoiceJson.bool
import org.mobileagent.v2.app.voice.VoiceJson.longVal
import org.mobileagent.v2.app.voice.VoiceJson.obj
import org.mobileagent.v2.app.voice.VoiceJson.str
import org.mobileagent.v2.app.voice.VoiceWebSocketClient
import org.mobileagent.v2.app.voice.VoiceWebSocketFactory
import org.mobileagent.v2.app.voice.VoiceWebSocketListener
import org.mobileagent.v2.spi.voice.RealtimeVoiceEngine
import org.mobileagent.v2.spi.voice.VoiceEngineEndpointConfig
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import org.mobileagent.v2.spi.voice.VoicePcmFrame
import org.mobileagent.v2.spi.voice.VoiceSessionEvent
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.voice.VoiceUsageEvents
import org.mobileagent.v2.app.voice.VoiceUsageSource
import org.mobileagent.v2.app.voice.realtimeSpeechHint
import org.mobileagent.v2.spi.voice.VoiceSessionState
import org.mobileagent.v2.spi.voice.VoiceToolCallRequest
import org.mobileagent.v2.spi.voice.VoiceToolCallResult
import org.mobileagent.v2.spi.voice.VoiceToolSpec
import org.mobileagent.v2.spi.voice.VoiceVideoFrame
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Gemini Live `BidiGenerateContent` real-time multimodal WebSocket voice plugin.
 *
 * Implements:
 * - Initial `setup` handshake registering model, audio voice config, system instruction, and Mars tools
 * - `realtimeInput` uplink Base64 16kHz PCM audio chunks and optional 1fps JPEG video frames
 * - `serverContent` downlink 24kHz PCM audio chunks, text/transcript deltas, and `interrupted` signals
 * - `toolCall` -> `VoiceToolBridge` -> `toolResponse` closed loop
 * - Zero `org.json` dependency and strict API key redaction
 */
class GeminiLiveVoicePlugin(
    private val webSocketFactory: VoiceWebSocketFactory = VoiceWebSocketFactory { JdkWssWebSocketClient() },
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) : RealtimeVoiceEngine, VoiceUsageSource {
    override val engineKind: VoiceEngineKind = VoiceEngineKind.GEMINI_LIVE

    private val lock = Any()
    private val usageEvents = VoiceUsageEvents()
    override fun usageFor(event: VoiceSessionEvent.UsageSnapshot) = usageEvents.usageFor(event)
    private val connectedFlag = AtomicBoolean(false)
    private var client: VoiceWebSocketClient? = null
    private var eventCallback: ((VoiceSessionEvent) -> Unit)? = null

    override fun connect(
        config: VoiceEngineEndpointConfig,
        onEvent: (VoiceSessionEvent) -> Unit,
    ): Boolean {
        if (config.apiKey.isBlank()) {
            onEvent(
                VoiceSessionEvent.SessionError(
                    engineKind = engineKind,
                    errorCode = "MISSING_API_KEY",
                    message = "Gemini Live 未配置 API Key",
                    failoverEligible = true,
                    timestampMs = nowEpochMs(),
                ),
            )
            return false
        }
        val wsUrl = config.wsUrl.trim().ifEmpty { DEFAULT_WS_URL }
        val wsClient = webSocketFactory.create()
        val transcripts = LiveTranscripts()
        synchronized(lock) {
            client = wsClient
            connectedFlag.set(false)
            eventCallback = onEvent
        }
        onEvent(VoiceSessionEvent.StateChanged(VoiceSessionState.CONNECTING, engineKind, "正在连接 Gemini Live", nowEpochMs()))

        val headers = buildMap {
            putAll(config.extraHeaders)
            put("x-goog-api-key", config.apiKey)
        }
        return wsClient.connect(
            url = wsUrl,
            headers = headers,
            listener = object : VoiceWebSocketListener {
                override fun onOpen() {
                    val current = synchronized(lock) {
                        (client === wsClient).also { if (it) connectedFlag.set(true) }
                    }
                    if (!current) {
                        wsClient.close(1000, "session_closed")
                        return
                    }
                    val setupJson = buildSetupJson(config)
                    wsClient.sendText(setupJson)
                }

                override fun onTextMessage(text: String) {
                    if (synchronized(lock) { client === wsClient && connectedFlag.get() }) {
                        handleInboundJson(text, config.apiKey, transcripts, onEvent)
                    }
                }

                override fun onClosed(code: Int, reason: String) {
                    if (!synchronized(lock) { client === wsClient && connectedFlag.getAndSet(false) }) return
                    val detail = reason.takeIf(String::isNotBlank)?.let {
                        JdkWssWebSocketClient.sanitizeTransportError(it, config.apiKey)
                    }.orEmpty()
                    if (code == 1000) {
                        onEvent(VoiceSessionEvent.StateChanged(VoiceSessionState.STOPPED, engineKind, detail, nowEpochMs()))
                    } else {
                        val message = "Gemini Live 连接关闭 ($code)" + detail.takeIf(String::isNotEmpty)
                            ?.let { " · $it" }.orEmpty()
                        onEvent(VoiceSessionEvent.SessionError(engineKind, "WS_CLOSED_$code", message, timestampMs = nowEpochMs()))
                    }
                }

                override fun onFailure(errorCode: String, message: String, httpStatus: Int?) {
                    synchronized(lock) {
                        if (client !== wsClient) return
                        connectedFlag.set(false)
                    }
                    onEvent(
                        VoiceSessionEvent.SessionError(
                            engineKind = engineKind,
                            errorCode = JdkWssWebSocketClient.sanitizeTransportErrorCode(errorCode, "WS_TRANSPORT_ERROR", config.apiKey),
                            message = JdkWssWebSocketClient.sanitizeTransportError(message, config.apiKey),
                            timestampMs = nowEpochMs(),
                        ),
                    )
                }
            },
        )
    }

    override fun sendAudioFrame(frame: VoicePcmFrame): Boolean {
        val ws = synchronized(lock) { client } ?: return false
        if (!connectedFlag.get() || !ws.isOpen() || frame.pcm16Bytes.isEmpty()) return false
        return ws.sendText(buildRealtimeAudioJson(frame))
    }

    override fun sendVideoFrame(frame: VoiceVideoFrame): Boolean {
        val ws = synchronized(lock) { client } ?: return false
        if (!connectedFlag.get() || !ws.isOpen() || frame.jpegBytes.isEmpty()) return false
        return ws.sendText(buildRealtimeVideoJson(frame))
    }

    override fun interrupt(): Boolean {
        val ws = synchronized(lock) { client } ?: return false
        if (!connectedFlag.get() || !ws.isOpen()) return false
        val ok = ws.sendText("{\"clientContent\":{\"turnComplete\":true}}")
        eventCallback?.invoke(
            VoiceSessionEvent.StateChanged(VoiceSessionState.INTERRUPTED, engineKind, "用户插话打断", nowEpochMs()),
        )
        return ok
    }

    override fun submitToolResult(result: VoiceToolCallResult): Boolean {
        val ws = synchronized(lock) { client } ?: return false
        if (!connectedFlag.get() || !ws.isOpen()) return false
        return ws.sendText(buildToolResponseJson(result))
    }

    override fun disconnect(reason: String) {
        val ws = synchronized(lock) {
            val prev = client
            client = null
            eventCallback = null
            connectedFlag.set(false)
            prev
        }
        runCatching { ws?.close(1000, reason) }
    }

    private fun handleInboundJson(
        rawJson: String,
        apiKey: String,
        transcripts: LiveTranscripts,
        emit: (VoiceSessionEvent) -> Unit,
    ) {
        val root = VoiceJson.parseObject(rawJson) ?: return
        val now = nowEpochMs()

        root.obj("error")?.let { err ->
            val status = err.str("status").orEmpty()
            val codeNum = err.longVal("code")?.toString()
            val code = JdkWssWebSocketClient.sanitizeTransportErrorCode(status.ifBlank { codeNum.orEmpty() }, "GEMINI_ERROR", apiKey)
            val msg = JdkWssWebSocketClient.sanitizeTransportError(err.str("message") ?: "Gemini Live 错误", apiKey)
            emit(
                VoiceSessionEvent.SessionError(
                    engineKind = engineKind,
                    errorCode = code,
                    message = msg,
                    failoverEligible = JdkWssWebSocketClient.isFailoverError(status, msg) ||
                        JdkWssWebSocketClient.isFailoverError(codeNum.orEmpty(), ""),
                    timestampMs = now,
                ),
            )
            return
        }

        if (root.containsKey("setupComplete")) {
            emit(VoiceSessionEvent.StateChanged(VoiceSessionState.LISTENING, engineKind, "Gemini Live 握手完成", now))
        }

        TokenUsageSnapshot.fromProvider(root.obj("usageMetadata"))?.let {
            usageEvents.emit(it, engineKind, now, deliver = emit)
        }

        root.obj("toolCall")?.arr("functionCalls")?.forEach { entry ->
            val fn = entry as? Map<*, *> ?: return@forEach
            val callId = fn.str("id")?.takeIf { it.isNotBlank() } ?: "gemini-call-$now"
            val name = fn.str("name")?.takeIf { it.isNotBlank() } ?: return@forEach
            val rawArgs = fn.obj("args").orEmpty()
            val flatArgs = buildMap {
                rawArgs.forEach { (k, v) ->
                    if (k != null && v != null) put(k.toString(), v.toString())
                }
            }
            emit(
                VoiceSessionEvent.ToolCall(
                    request = VoiceToolCallRequest(
                        callId = callId,
                        toolName = name,
                        arguments = flatArgs,
                        sourceEngine = engineKind,
                    ),
                    timestampMs = now,
                ),
            )
        }

        root.obj("serverContent")?.let { content ->
            val interrupted = content.bool("interrupted") == true
            if (interrupted) {
                transcripts.clearOutput()
                transcripts.outputInterrupted = true
                emit(VoiceSessionEvent.BargeInDetected("server_interrupted", engineKind, now))
                emit(VoiceSessionEvent.StateChanged(VoiceSessionState.INTERRUPTED, engineKind, "服务端打断信号", now))
            }

            fun transcript(text: String, user: Boolean, final: Boolean) {
                if (text.isNotBlank()) emit(VoiceSessionEvent.TranscriptDelta(text, user, final, engineKind, now))
            }

            fun collect(segment: Map<*, *>, buffer: TranscriptBuffer, user: Boolean) {
                val piece = segment.str("text").orEmpty()
                when (segment.bool("finished")) {
                    true -> {
                        if (piece.startsWith(buffer.text)) buffer.text.clear()
                        appendTranscript(buffer.text, piece)
                        transcript(buffer.finish(), user, final = true)
                    }
                    false, null -> {
                        if (segment.bool("finished") == false) buffer.waitingForFinal = true
                        appendTranscript(buffer.text, piece)
                        transcript(piece, user, final = false)
                    }
                }
            }

            content.obj("inputTranscription")?.let { collect(it, transcripts.input, user = true) }
            if (!transcripts.outputInterrupted) content.obj("outputTranscription")?.let { output ->
                transcripts.hasOutputTranscription = true
                collect(output, transcripts.output, user = false)
            }

            content.obj("modelTurn")?.arr("parts")?.forEach { partAny ->
                if (transcripts.outputInterrupted) return@forEach
                val part = partAny as? Map<*, *> ?: return@forEach
                if (part.bool("thought") != true && !transcripts.hasAudio && !transcripts.hasOutputTranscription) {
                    part.str("text")?.let { text ->
                        appendTranscript(transcripts.modelText, text)
                        transcript(text, user = false, final = false)
                    }
                }
                part.obj("inlineData")?.let { inline ->
                    val mime = inline.str("mimeType").orEmpty()
                    val b64 = inline.str("data").orEmpty()
                    if (mime.startsWith("audio/pcm", ignoreCase = true) && b64.isNotEmpty()) {
                        val pcm = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                        if (pcm != null && pcm.isNotEmpty()) {
                            transcripts.hasAudio = true
                            val rate = parseSampleRateFromMime(mime, defaultRate = 24_000)
                            emit(VoiceSessionEvent.StateChanged(VoiceSessionState.SPEAKING, engineKind, "Gemini 语音播报中", now))
                            emit(
                                VoiceSessionEvent.AudioOut(
                                    frame = VoicePcmFrame(pcm16Bytes = pcm, sampleRateHz = rate, channels = 1, timestampMs = now),
                                    engineKind = engineKind,
                                    timestampMs = now,
                                ),
                            )
                        }
                    }
                }
            }

            if (content.bool("turnComplete") == true) {
                if (!transcripts.outputInterrupted) {
                    if (!transcripts.input.waitingForFinal) transcript(transcripts.input.finish(), user = true, final = true)
                    if (!transcripts.output.waitingForFinal) {
                        val text = if (transcripts.hasAudio || transcripts.hasOutputTranscription) transcripts.output.finish()
                            else transcripts.modelText.toString()
                        transcript(text, user = false, final = true)
                    }
                }
                transcripts.resetTurn()
                emit(VoiceSessionEvent.StateChanged(VoiceSessionState.LISTENING, engineKind, "等待下一轮语音输入", now))
            }
        }
    }

    private class TranscriptBuffer {
        val text = StringBuilder()
        var waitingForFinal = false

        fun finish(): String = text.toString().also {
            text.clear()
            waitingForFinal = false
        }
    }

    private class LiveTranscripts {
        val input = TranscriptBuffer()
        val output = TranscriptBuffer()
        val modelText = StringBuilder()
        var hasAudio = false
        var hasOutputTranscription = false
        var outputInterrupted = false

        fun clearOutput() {
            output.finish()
            resetTurn()
        }

        fun resetTurn() {
            modelText.clear()
            hasAudio = false
            hasOutputTranscription = false
            outputInterrupted = false
        }
    }

    companion object {
        const val DEFAULT_WS_URL: String =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val DEFAULT_MODEL: String = "models/gemini-2.0-flash-live-001"
        private const val MAX_TRANSCRIPT_CHARS = 4_000

        private fun appendTranscript(target: StringBuilder, piece: String) {
            target.append(piece, 0, minOf(piece.length, MAX_TRANSCRIPT_CHARS - target.length))
        }

        internal fun buildSetupJson(config: VoiceEngineEndpointConfig): String {
            val rawModel = config.model.trim().ifEmpty { DEFAULT_MODEL }
            val modelPath = if (rawModel.startsWith("models/")) rawModel else "models/$rawModel"
            val voiceName = config.voiceName.trim().ifEmpty { "Aoede" }
            val setupObj = linkedMapOf<String, Any?>(
                "model" to modelPath,
                "inputAudioTranscription" to emptyMap<String, Any>(),
                "outputAudioTranscription" to emptyMap<String, Any>(),
                "generationConfig" to mapOf(
                    "responseModalities" to listOf("AUDIO"),
                    "speechConfig" to mapOf(
                        "voiceConfig" to mapOf(
                            "prebuiltVoiceConfig" to mapOf("voiceName" to voiceName),
                        ),
                    ),
                ),
            )
            if (config.systemInstruction.isNotBlank()) {
                setupObj["systemInstruction"] = mapOf(
                    "parts" to listOf(mapOf("text" to config.systemInstruction)),
                )
            }
            if (config.tools.isNotEmpty()) {
                setupObj["tools"] = listOf(
                    mapOf("functionDeclarations" to config.tools.map(::encodeToolSpec)),
                )
            }
            return VoiceJson.encodeValue(mapOf("setup" to setupObj))
        }

        internal fun buildRealtimeAudioJson(frame: VoicePcmFrame): String {
            val encoded = Base64.getEncoder().encodeToString(frame.pcm16Bytes)
            return VoiceJson.encodeValue(
                mapOf(
                    "realtimeInput" to mapOf(
                        "mediaChunks" to listOf(
                            mapOf(
                                "mimeType" to "audio/pcm;rate=${frame.sampleRateHz}",
                                "data" to encoded,
                            ),
                        ),
                    ),
                ),
            )
        }

        internal fun buildRealtimeVideoJson(frame: VoiceVideoFrame): String {
            val encoded = Base64.getEncoder().encodeToString(frame.jpegBytes)
            return VoiceJson.encodeValue(
                mapOf(
                    "realtimeInput" to mapOf(
                        "mediaChunks" to listOf(
                            mapOf(
                                "mimeType" to frame.mimeType,
                                "data" to encoded,
                            ),
                        ),
                    ),
                ),
            )
        }

        internal fun buildToolResponseJson(result: VoiceToolCallResult): String {
            val respObj = linkedMapOf<String, Any?>(
                "status" to result.status,
                "ok" to result.ok,
                "speechHint" to result.realtimeSpeechHint(),
            )
            result.errorCode?.let { respObj["errorCode"] = it }
            if (result.payload.isNotEmpty()) respObj["payload"] = result.payload
            return VoiceJson.encodeValue(
                mapOf(
                    "toolResponse" to mapOf(
                        "functionResponses" to listOf(
                            mapOf(
                                "id" to result.callId,
                                "name" to result.toolName,
                                "response" to respObj,
                            ),
                        ),
                    ),
                ),
            )
        }

        private fun encodeToolSpec(spec: VoiceToolSpec): Map<String, Any?> {
            val props = linkedMapOf<String, Any?>()
            val req = mutableListOf<String>()
            for (p in spec.parameters) {
                props[p.name] = mapOf("type" to p.type.uppercase(Locale.ROOT), "description" to p.description)
                if (p.required) req += p.name
            }
            return buildMap {
                put("name", spec.name)
                put("description", spec.description)
                if (props.isNotEmpty()) put("parameters", mapOf(
                    "type" to "OBJECT",
                    "properties" to props,
                    "required" to req,
                ))
            }
        }

        private fun parseSampleRateFromMime(mime: String, defaultRate: Int): Int {
            val match = Regex("rate=(\\d+)", RegexOption.IGNORE_CASE).find(mime)
            return match?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 8_000..48_000 } ?: defaultRate
        }
    }
}
