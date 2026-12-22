package org.mobileagent.v2.app.voice.plugins

import org.mobileagent.v2.app.voice.JdkWssWebSocketClient
import org.mobileagent.v2.app.voice.VoiceJson
import org.mobileagent.v2.app.voice.VoiceJson.arr
import org.mobileagent.v2.app.voice.VoiceJson.longVal
import org.mobileagent.v2.app.voice.VoiceJson.obj
import org.mobileagent.v2.app.voice.VoiceJson.str
import org.mobileagent.v2.app.voice.VoiceUserSettings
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
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Out-of-the-box endpoint presets for OpenAI Realtime compatible providers (Alibaba DashScope Qwen-Omni & OpenAI). */
object OpenAiRealtimePresets {
    fun dashscopeQwenOmni(
        apiKey: String = "",
        model: String = VoiceUserSettings.DASHSCOPE_QWEN_OMNI_MODEL,
        wsUrl: String = VoiceUserSettings.DASHSCOPE_QWEN_OMNI_URL,
        extraHeaders: Map<String, String> = emptyMap(),
        tools: List<VoiceToolSpec> = emptyList(),
    ): VoiceEngineEndpointConfig = VoiceEngineEndpointConfig(
        engineKind = VoiceEngineKind.OPENAI_REALTIME_COMPAT,
        presetId = VoiceUserSettings.PRESET_DASHSCOPE_QWEN_OMNI,
        wsUrl = wsUrl,
        model = model,
        apiKey = apiKey,
        systemInstruction = VoiceUserSettings.DEFAULT_VOICE_SYSTEM_INSTRUCTION,
        extraHeaders = extraHeaders,
        tools = tools,
    )

    fun openAiRealtime(
        apiKey: String = "",
        model: String = VoiceUserSettings.OPENAI_REALTIME_MODEL,
        wsUrl: String = VoiceUserSettings.OPENAI_REALTIME_URL,
        extraHeaders: Map<String, String> = mapOf("OpenAI-Beta" to "realtime=v1"),
        tools: List<VoiceToolSpec> = emptyList(),
    ): VoiceEngineEndpointConfig = VoiceEngineEndpointConfig(
        engineKind = VoiceEngineKind.OPENAI_REALTIME_COMPAT,
        presetId = VoiceUserSettings.PRESET_OPENAI_REALTIME,
        wsUrl = wsUrl,
        model = model,
        apiKey = apiKey,
        voiceName = if (isDashScopeEndpoint(VoiceUserSettings.PRESET_OPENAI_REALTIME, wsUrl)) "" else "alloy",
        systemInstruction = VoiceUserSettings.DEFAULT_VOICE_SYSTEM_INSTRUCTION,
        extraHeaders = extraHeaders,
        tools = tools,
    )
}

internal fun isDashScopeEndpoint(config: VoiceEngineEndpointConfig): Boolean =
    isDashScopeEndpoint(config.presetId, config.wsUrl)

internal fun isDashScopeEndpoint(presetId: String, wsUrl: String): Boolean {
    if (presetId == VoiceUserSettings.PRESET_DASHSCOPE_QWEN_OMNI) return true
    val host = runCatching { URI(wsUrl.trim()).host?.lowercase(Locale.ROOT)?.trimEnd('.') }.getOrNull()
    return host == "dashscope.aliyuncs.com" || host == "dashscope-intl.aliyuncs.com" ||
        host?.endsWith(".maas.aliyuncs.com") == true
}

/**
 * OpenAI Realtime compatible WebSocket plugin supporting both Alibaba DashScope Qwen-Omni-Realtime
 * and standard OpenAI Realtime endpoints (plus any custom OpenAI-compatible `wss://` endpoint).
 *
 * Implements `session.update`, `input_audio_buffer.append`, `input_audio_buffer.clear`,
 * `response.cancel` on Barge-in, `response.audio.delta` / `response.audio_transcript.delta`,
 * and `function_call` -> `function_call_output` + `response.create` closed loop (zero `org.json`).
 */
class OpenAiRealtimeVoicePlugin(
    private val webSocketFactory: VoiceWebSocketFactory = VoiceWebSocketFactory { JdkWssWebSocketClient() },
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
) : RealtimeVoiceEngine, VoiceUsageSource {
    override val engineKind: VoiceEngineKind = VoiceEngineKind.OPENAI_REALTIME_COMPAT

    private class Connection(
        val socket: VoiceWebSocketClient,
        val config: VoiceEngineEndpointConfig,
        val dashScope: Boolean,
        val emit: (VoiceSessionEvent) -> Unit,
        var pendingSessionUpdate: String?,
    ) {
        var ready = false
        var closed = false
        val dispatchedCallIds = mutableSetOf<String>()
        val pendingTranscripts = linkedMapOf<String, String>()
    }

    private val lock = Any()
    private val usageEvents = VoiceUsageEvents()
    override fun usageFor(event: VoiceSessionEvent.UsageSnapshot) = usageEvents.usageFor(event)
    private val eventSequence = AtomicLong()
    private var connection: Connection? = null

    override fun connect(
        config: VoiceEngineEndpointConfig,
        onEvent: (VoiceSessionEvent) -> Unit,
    ): Boolean {
        if (config.apiKey.isBlank()) {
            onEvent(
                VoiceSessionEvent.SessionError(
                    engineKind = engineKind,
                    errorCode = "MISSING_API_KEY",
                    message = "OpenAI/百炼 Realtime 未配置 API Key",
                    failoverEligible = true,
                    timestampMs = nowEpochMs(),
                ),
            )
            return false
        }
        val resolvedUrl = resolveRealtimeWsUrl(config.wsUrl, config.model)
        val endpoint = config.copy(wsUrl = resolvedUrl)
        val dashScope = isDashScopeEndpoint(endpoint)
        val active = Connection(
            socket = webSocketFactory.create(),
            config = endpoint,
            dashScope = dashScope,
            emit = onEvent,
            pendingSessionUpdate = buildSessionUpdateJson(endpoint, if (dashScope) nextEventId() else null),
        )
        val previous = synchronized(lock) { connection.also { connection = active } }
        runCatching { previous?.socket?.close(1000, "reconnect") }
        onEvent(VoiceSessionEvent.StateChanged(VoiceSessionState.CONNECTING, engineKind, "正在连接 Realtime 语音引擎", nowEpochMs()))

        val opened = active.socket.connect(
            url = resolvedUrl,
            headers = buildConnectionHeaders(endpoint),
            listener = object : VoiceWebSocketListener {
                override fun onOpen() {
                    if (synchronized(lock) { connection !== active }) {
                        active.socket.close(1000, "session_closed")
                        return
                    }
                    if (!dashScope) sendSessionUpdate(active)
                }

                override fun onTextMessage(text: String) {
                    handleInboundJson(active, text)
                }

                override fun onClosed(code: Int, reason: String) {
                    if (!markClosed(active)) return
                    val detail = reason.takeIf(String::isNotBlank)?.let {
                        JdkWssWebSocketClient.sanitizeTransportError(it, config.apiKey)
                    }.orEmpty()
                    if (code == 1000) {
                        onEvent(VoiceSessionEvent.StateChanged(VoiceSessionState.STOPPED, engineKind, detail, nowEpochMs()))
                    } else {
                        val message = "Realtime WebSocket 关闭 ($code)" + detail.takeIf(String::isNotEmpty)
                            ?.let { " · $it" }.orEmpty()
                        onEvent(VoiceSessionEvent.SessionError(engineKind, "WS_CLOSED_$code", message, timestampMs = nowEpochMs()))
                    }
                }

                override fun onFailure(errorCode: String, message: String, httpStatus: Int?) {
                    if (!markClosed(active)) return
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
        if (!opened) markClosed(active)
        return opened
    }

    override fun sendAudioFrame(frame: VoicePcmFrame): Boolean {
        if (frame.pcm16Bytes.isEmpty()) return false
        val active = readyConnection() ?: return false
        val eventId = if (active.dashScope) nextEventId() else null
        return active.socket.sendText(buildAudioAppendJson(frame.pcm16Bytes, eventId))
    }

    fun clearInputAudioBuffer(): Boolean {
        val ws = readyConnection()?.socket ?: return false
        return ws.sendText("{\"type\":\"input_audio_buffer.clear\"}")
    }

    override fun interrupt(): Boolean {
        val active = readyConnection() ?: return false
        val ok = active.socket.sendText("{\"type\":\"response.cancel\"}")
        active.emit(
            VoiceSessionEvent.StateChanged(VoiceSessionState.INTERRUPTED, engineKind, "已发送 response.cancel 打断", nowEpochMs()),
        )
        return ok
    }

    override fun submitToolResult(result: VoiceToolCallResult): Boolean {
        val ws = readyConnection()?.socket ?: return false
        val itemOk = ws.sendText(buildFunctionCallOutputJson(result))
        if (!itemOk) return false
        return ws.sendText("{\"type\":\"response.create\"}")
    }

    override fun disconnect(reason: String) {
        val active = synchronized(lock) { connection.also { connection = null } }
        runCatching { active?.socket?.close(1000, reason) }
    }

    private fun readyConnection(): Connection? = synchronized(lock) {
        connection?.takeIf { it.ready && !it.closed && it.socket.isOpen() }
    }

    private fun markClosed(active: Connection): Boolean = synchronized(lock) {
        if (connection !== active || active.closed) return false
        active.closed = true
        active.pendingSessionUpdate = null
        true
    }

    private fun sendSessionUpdate(active: Connection): Boolean {
        val payload = synchronized(lock) {
            if (connection !== active || active.closed) return false
            val pending = active.pendingSessionUpdate ?: return false
            active.pendingSessionUpdate = null
            pending
        }
        val sent = active.socket.sendText(payload)
        synchronized(lock) {
            if (connection !== active || active.closed) return false
            active.ready = sent
        }
        if (!sent) {
            active.emit(VoiceSessionEvent.SessionError(engineKind, "WS_IO_ERROR", "发送 Realtime 会话配置失败", timestampMs = nowEpochMs()))
        }
        return sent
    }

    private fun nextEventId(): String = "event_${nowEpochMs()}_${eventSequence.incrementAndGet()}"

    private fun handleInboundJson(active: Connection, rawJson: String) {
        val root = VoiceJson.parseObject(rawJson) ?: return
        if (!synchronized(lock) { connection === active && !active.closed }) return
        val emit = active.emit
        val now = nowEpochMs()
        val type = root.str("type").orEmpty()

        when (type) {
            "session.created", "session.updated" -> {
                if (active.dashScope) {
                    val ready = if (type == "session.created") sendSessionUpdate(active) else readyConnection() === active
                    if (!ready) return
                }
                emit(VoiceSessionEvent.StateChanged(VoiceSessionState.LISTENING, engineKind, "会话参数已同步", now))
            }
            "input_audio_buffer.speech_started" -> {
                emit(VoiceSessionEvent.BargeInDetected("server_vad", engineKind, now))
            }
            "input_audio_buffer.speech_stopped" -> {
                emit(VoiceSessionEvent.StateChanged(VoiceSessionState.THINKING, engineKind, "语音输入完成，思考中", now))
            }
            "conversation.item.input_audio_transcription.delta" -> {
                root.str("delta")?.takeIf(String::isNotEmpty)?.let { delta ->
                    emit(VoiceSessionEvent.TranscriptDelta(delta, isUser = true, isFinal = false, engineKind = engineKind, timestampMs = now))
                }
            }
            "conversation.item.input_audio_transcription.completed" -> {
                reportUsage(root.obj("usage"), now, emit, forUser = true)
                root.str("transcript")?.takeIf { it.isNotBlank() }?.let { transcript ->
                    emit(VoiceSessionEvent.TranscriptDelta(transcript, isUser = true, isFinal = true, engineKind = engineKind, timestampMs = now))
                }
            }
            "response.audio.delta", "response.output_audio.delta" -> {
                val b64 = root.str("delta").orEmpty()
                if (b64.isNotEmpty()) {
                    val pcm = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                    if (pcm != null && pcm.isNotEmpty()) {
                        emit(VoiceSessionEvent.StateChanged(VoiceSessionState.SPEAKING, engineKind, "实时语音播报中", now))
                        emit(
                            VoiceSessionEvent.AudioOut(
                                frame = VoicePcmFrame(pcm16Bytes = pcm, sampleRateHz = active.config.downlinkFormat.sampleRateHz, channels = 1, timestampMs = now),
                                engineKind = engineKind,
                                timestampMs = now,
                            ),
                        )
                    }
                }
            }
            "response.audio_transcript.delta", "response.text.delta",
            "response.output_audio_transcript.delta", "response.output_text.delta" -> {
                root.str("delta")?.takeIf { it.isNotEmpty() }?.let { delta ->
                    emit(VoiceSessionEvent.TranscriptDelta(delta, isUser = false, isFinal = false, engineKind = engineKind, timestampMs = now))
                }
            }
            "response.audio_transcript.done", "response.text.done",
            "response.output_audio_transcript.done", "response.output_text.done" -> {
                val full = (root.str("transcript") ?: root.str("text"))?.take(4_000)
                if (!full.isNullOrBlank()) {
                    val responseId = root.str("response_id")
                    if (responseId.isNullOrBlank()) {
                        emit(VoiceSessionEvent.TranscriptDelta(full, isUser = false, isFinal = true, engineKind = engineKind, timestampMs = now))
                    } else {
                        if (root.str("transcript") != null) active.pendingTranscripts[responseId] = full
                        else active.pendingTranscripts.putIfAbsent(responseId, full)
                        if (active.pendingTranscripts.size > 8) active.pendingTranscripts.remove(active.pendingTranscripts.keys.first())
                    }
                }
            }
            "response.function_call_arguments.done" -> {
                val callId = root.str("call_id")?.takeIf { it.isNotBlank() } ?: "oai-call-$now"
                val name = root.str("name")?.takeIf { it.isNotBlank() } ?: return
                val argsRaw = root.str("arguments").orEmpty()
                dispatchFunctionCallOnce(active, callId, name, argsRaw, now)
            }
            "response.output_item.done" -> {
                val item = root.obj("item") ?: return
                if (item.str("type") == "function_call") {
                    val callId = item.str("call_id")?.takeIf { it.isNotBlank() } ?: "oai-call-$now"
                    val name = item.str("name")?.takeIf { it.isNotBlank() } ?: return
                    val argsRaw = item.str("arguments").orEmpty()
                    dispatchFunctionCallOnce(active, callId, name, argsRaw, now)
                }
            }
            "response.done" -> {
                root.obj("response")?.let { response ->
                    reportUsage(response.obj("usage"), now, emit)
                    val pending = active.pendingTranscripts.remove(response.str("id")).orEmpty()
                    val status = response.str("status")
                    if (status == "completed" || status == null) {
                        val final = completedTranscript(response).ifBlank { pending }
                        if (final.isNotBlank()) {
                            emit(VoiceSessionEvent.TranscriptDelta(final, isUser = false, isFinal = true, engineKind = engineKind, timestampMs = now))
                        }
                    } else {
                        emit(VoiceSessionEvent.StateChanged(VoiceSessionState.INTERRUPTED, engineKind, "本轮回复已中止", now))
                    }
                }
                emit(VoiceSessionEvent.StateChanged(VoiceSessionState.LISTENING, engineKind, "本轮回复结束", now))
            }
            "error" -> {
                val errObj = root.obj("error")
                val rawCode = errObj?.str("code")?.takeIf(String::isNotBlank)
                    ?: errObj?.longVal("code")?.toString()
                    ?: errObj?.str("type").orEmpty()
                val code = JdkWssWebSocketClient.sanitizeTransportErrorCode(rawCode, "REALTIME_ERROR", active.config.apiKey)
                val msg = JdkWssWebSocketClient.sanitizeTransportError(
                    errObj?.str("message") ?: "Realtime 引擎错误",
                    active.config.apiKey,
                )
                emit(
                    VoiceSessionEvent.SessionError(
                        engineKind = engineKind,
                        errorCode = code,
                        message = msg,
                        failoverEligible = JdkWssWebSocketClient.isFailoverError(rawCode, msg),
                        timestampMs = now,
                    ),
                )
            }
        }
    }

    private fun completedTranscript(response: Map<*, *>): String {
        val parts = response.arr("output").orEmpty()
            .filterIsInstance<Map<*, *>>()
            .filter { it.str("type") == "message" && it.str("role") == "assistant" }
            .flatMap { it.arr("content").orEmpty().filterIsInstance<Map<*, *>>() }
        val audioTranscripts = parts.mapNotNull { it.str("transcript")?.takeIf(String::isNotBlank) }
        return audioTranscripts.ifEmpty { parts.mapNotNull { it.str("text")?.takeIf(String::isNotBlank) } }
            .joinToString("\n").take(4_000)
    }

    private fun reportUsage(usage: Map<*, *>?, now: Long, emit: (VoiceSessionEvent) -> Unit, forUser: Boolean = false) {
        TokenUsageSnapshot.fromProvider(usage)?.let { usageEvents.emit(it, engineKind, now, forUser, emit) }
    }

    private fun dispatchFunctionCallOnce(
        active: Connection,
        callId: String,
        name: String,
        argsRawJson: String,
        now: Long,
    ) {
        val shouldDispatch = synchronized(lock) {
            connection === active && !active.closed && active.dispatchedCallIds.add(callId)
        }
        if (!shouldDispatch) return
        val parsedArgs = VoiceJson.parseObject(argsRawJson).orEmpty()
        val flatArgs = buildMap {
            parsedArgs.forEach { (k, v) ->
                if (v != null) put(k, v.toString())
            }
        }
        active.emit(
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

    companion object {
        internal fun resolveRealtimeWsUrl(rawUrl: String, model: String): String {
            val base = rawUrl.trim().ifEmpty { VoiceUserSettings.DASHSCOPE_QWEN_OMNI_URL }
            val cleanModel = model.trim()
            if (cleanModel.isEmpty() || base.contains("model=", ignoreCase = true)) {
                return base
            }
            val encodedModel = URLEncoder.encode(cleanModel, StandardCharsets.UTF_8.name())
            val sep = if ('?' in base) '&' else '?'
            return "$base${sep}model=$encodedModel"
        }

        internal fun buildConnectionHeaders(config: VoiceEngineEndpointConfig): Map<String, String> = buildMap {
            val dashScope = isDashScopeEndpoint(config)
            config.extraHeaders.forEach { (name, value) ->
                if (!name.equals("Authorization", ignoreCase = true) &&
                    !(dashScope && name.equals("OpenAI-Beta", ignoreCase = true))
                ) {
                    put(name, value)
                }
            }
            put("Authorization", "Bearer ${config.apiKey}")
        }

        internal fun buildSessionUpdateJson(config: VoiceEngineEndpointConfig, eventId: String? = null): String {
            val dashScope = isDashScopeEndpoint(config)
            val ga = !dashScope && config.presetId == VoiceUserSettings.PRESET_OPENAI_REALTIME_GA
            val model = config.model.trim().lowercase(Locale.ROOT)
            val dashScopeTurbo = dashScope && model.startsWith("qwen-omni-turbo-realtime")
            val dashScopeQwen3Omni = dashScope && model.startsWith("qwen3") && "omni" in model
            val openAiHost = runCatching { URI(config.wsUrl).host }.getOrNull().equals("api.openai.com", ignoreCase = true)
            val transcriptionModel = when {
                dashScopeTurbo || dashScopeQwen3Omni -> "gummy-realtime-v1"
                openAiHost && !dashScope -> "whisper-1"
                else -> null
            }
            val pcm = mapOf("type" to "audio/pcm", "rate" to 24_000)
            val session = if (ga) linkedMapOf<String, Any?>(
                "type" to "realtime",
                "output_modalities" to listOf("audio"),
                "audio" to mapOf(
                    "input" to buildMap {
                        put("format", pcm)
                        put("turn_detection", mapOf("type" to "server_vad"))
                        transcriptionModel?.let { put("transcription", mapOf("model" to it)) }
                    },
                    "output" to mapOf("format" to pcm, "voice" to config.voiceName.ifBlank { "alloy" }),
                ),
            ) else linkedMapOf<String, Any?>(
                "modalities" to listOf("text", "audio"),
                "input_audio_format" to if (dashScope) "pcm" else "pcm16",
                "output_audio_format" to if (dashScope) "pcm" else "pcm16",
                "turn_detection" to if (dashScope) {
                    mapOf("type" to "server_vad", "threshold" to 0.5, "silence_duration_ms" to 800)
                } else {
                    mapOf("type" to "server_vad")
                },
            )
            if (config.systemInstruction.isNotBlank()) {
                session["instructions"] = config.systemInstruction
            }
            if (!ga) {
                transcriptionModel?.let { session["input_audio_transcription"] = mapOf("model" to it) }
                val voice = config.voiceName.ifBlank {
                    when {
                        dashScopeTurbo -> "Chelsie"
                        dashScopeQwen3Omni -> "Cherry"
                        dashScope && !model.startsWith("qwen-audio") -> "Cherry"
                        else -> ""
                    }
                }
                if (voice.isNotBlank()) session["voice"] = voice
            }
            if (config.tools.isNotEmpty() && !dashScopeTurbo && !dashScopeQwen3Omni) {
                session["tools"] = config.tools.map(::encodeToolSpec)
                session["tool_choice"] = "auto"
            }
            return VoiceJson.encodeValue(buildMap {
                put("type", "session.update")
                if (dashScope && eventId != null) put("event_id", eventId)
                put("session", session)
            })
        }

        internal fun buildAudioAppendJson(pcmBytes: ByteArray, eventId: String? = null): String =
            VoiceJson.encodeValue(buildMap {
                put("type", "input_audio_buffer.append")
                if (eventId != null) put("event_id", eventId)
                put("audio", Base64.getEncoder().encodeToString(pcmBytes))
            })

        internal fun buildFunctionCallOutputJson(result: VoiceToolCallResult): String {
            val outputPayload = linkedMapOf<String, Any?>(
                "status" to result.status,
                "ok" to result.ok,
                "speechHint" to result.realtimeSpeechHint(),
            )
            result.errorCode?.let { outputPayload["errorCode"] = it }
            if (result.payload.isNotEmpty()) outputPayload["payload"] = result.payload
            val encodedOutput = VoiceJson.encodeValue(outputPayload)
            return VoiceJson.encodeValue(
                mapOf(
                    "type" to "conversation.item.create",
                    "item" to mapOf(
                        "type" to "function_call_output",
                        "call_id" to result.callId,
                        "output" to encodedOutput,
                    ),
                ),
            )
        }

        private fun encodeToolSpec(spec: VoiceToolSpec): Map<String, Any?> {
            val props = linkedMapOf<String, Any?>()
            val req = mutableListOf<String>()
            for (p in spec.parameters) {
                props[p.name] = mapOf("type" to p.type.lowercase(Locale.ROOT), "description" to p.description)
                if (p.required) req += p.name
            }
            return mapOf(
                "type" to "function",
                "name" to spec.name,
                "description" to spec.description,
                "parameters" to mapOf(
                    "type" to "object",
                    "properties" to props,
                    "required" to req,
                ),
            )
        }
    }
}
