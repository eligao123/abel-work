package org.mobileagent.v2.app

import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.fastbrain.PurchasePreparation


import android.util.Log

import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.tool.ChatToolAnswer
import org.mobileagent.v2.app.chat.tool.ChatToolCompletion
import org.mobileagent.v2.app.chat.tool.ChatToolExchange
import org.mobileagent.v2.app.chat.tool.ChatToolProtocol
import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.orchestration.conversationIdentity
import org.mobileagent.v2.app.fastbrain.DeviceEnvironmentProfile
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.cloud.CacheProtocolDialect
import org.mobileagent.v2.app.cloud.CacheExtensionField
import org.mobileagent.v2.app.cloud.EndpointCapabilityCache
import org.mobileagent.v2.app.cloud.EndpointCacheCapabilities
import org.mobileagent.v2.app.cloud.NativeModelWebSearchPolicy
import org.mobileagent.v2.app.cloud.PromptPrefixCacheGovernor
import org.mobileagent.v2.app.cloud.CanonicalJsonSerializer
import org.mobileagent.v2.app.cloud.endpointCapabilityKey
import org.mobileagent.v2.app.memory.PromptTimelineFormatter
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.app.research.WebResearchEvidence
import org.mobileagent.v2.app.research.WebResearchPlan
import org.mobileagent.v2.app.orchestration.SemanticRouteResponse
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** App-internal extension allowing PolicyEngine to route per-step reasoning effort without altering SPI. */
internal interface EffortAwareSlowBrainBackend : SlowBrainBackend {
    fun withReasoningEffort(effort: ReasoningEffort): SlowBrainBackend
}

internal interface SemanticCloudBackend : SlowBrainBackend {
    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse =
        invokeSemantic(surface, prompt, deadlineNanos, ProtocolAttempts(), correctionField = null)

    fun invokeSemantic(
        surface: ObservedSurface,
        prompt: String,
        deadlineNanos: Long,
        attempts: ProtocolAttempts,
        correctionField: String?,
        diagnosticSessionId: UUID? = null,
    ): BrainResponse
}

internal class ChatImageUnsupported : IllegalArgumentException()

/** A bounded HTTPS POST backend for one budget reservation with transient stream-drop retry. */
class HttpsCloudSlowBrain(
    private val endpointUrl: String,
    private val model: String,
    private val apiKey: String,
    private val clock: Clock = object : Clock { override fun monotonicNanos(): Long = System.nanoTime() },
    private val connectionFactory: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    private val reasoningEffort: ReasoningEffort = ReasoningEffort.DEFAULT,
    private val emergencyKilled: () -> Boolean = { false },
    private val maxStreamDisconnectRetries: Int = DEFAULT_MAX_STREAM_DISCONNECT_RETRIES,
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
    private val canRetryAfterUsage: (TokenUsage) -> Boolean = { true },
    private val maxCallTimeoutNanos: Long = DEFAULT_MAX_CALL_TIMEOUT_NANOS,
    private val stepDiagnostics: ((String) -> Unit)? = null,
    private val onUsageSnapshot: ((TokenUsageSnapshot) -> Unit)? = null,
    private val emergencyStopBus: EmergencyStopBus? = null,
    private val prefixGovernor: PromptPrefixCacheGovernor? = null,
    private val onFirstStreamDelta: (() -> Unit)? = null,
    private val onTextDelta: ((String) -> Unit)? = null,
    private val onReasoningDelta: ((String) -> Unit)? = null,
    private val enableMode1Streaming: Boolean = true,
    private val localTeachingContext: ((ObservedSurface) -> String?)? = null,
    private val visualFallbackAttachment: ((ObservedSurface, String) -> ChatAttachment.Image?)? = null,
) : EffortAwareSlowBrainBackend {
    constructor(
        endpointUrl: String,
        model: String,
        apiKey: String,
        clock: Clock,
        connectionFactory: (URL) -> HttpsURLConnection,
    ) : this(endpointUrl, model, apiKey, clock, connectionFactory, ReasoningEffort.DEFAULT)

    constructor(
        endpointUrl: String,
        model: String,
        apiKey: String,
        clock: Clock,
        connectionFactory: (URL) -> HttpsURLConnection,
        reasoningEffort: ReasoningEffort,
        emergencyKilled: () -> Boolean,
        maxStreamDisconnectRetries: Int,
        sleepMillis: (Long) -> Unit,
        canRetryAfterUsage: (TokenUsage) -> Boolean,
    ) : this(endpointUrl, model, apiKey, clock, connectionFactory, reasoningEffort, emergencyKilled,
        maxStreamDisconnectRetries, sleepMillis, canRetryAfterUsage, DEFAULT_MAX_CALL_TIMEOUT_NANOS)

    override fun withReasoningEffort(effort: ReasoningEffort): SlowBrainBackend =
        if (effort == reasoningEffort) this
        else HttpsCloudSlowBrain(
            endpointUrl = endpointUrl,
            model = model,
            apiKey = apiKey,
            clock = clock,
            connectionFactory = connectionFactory,
            reasoningEffort = effort,
            emergencyKilled = emergencyKilled,
            maxStreamDisconnectRetries = maxStreamDisconnectRetries,
            sleepMillis = sleepMillis,
            canRetryAfterUsage = canRetryAfterUsage,
            maxCallTimeoutNanos = maxCallTimeoutNanos,
            stepDiagnostics = stepDiagnostics,
            onUsageSnapshot = onUsageSnapshot,
            emergencyStopBus = emergencyStopBus,
            prefixGovernor = prefixGovernor,
            onFirstStreamDelta = onFirstStreamDelta,
            onTextDelta = onTextDelta,
            onReasoningDelta = onReasoningDelta,
            enableMode1Streaming = enableMode1Streaming,
            localTeachingContext = localTeachingContext,
            visualFallbackAttachment = visualFallbackAttachment,
        )

    internal fun withCanRetryAfterUsage(
        usageListener: ((TokenUsageSnapshot) -> Unit)? = onUsageSnapshot,
        stopped: () -> Boolean = { false },
        check: (TokenUsage) -> Boolean,
    ): HttpsCloudSlowBrain =
        HttpsCloudSlowBrain(
            endpointUrl = endpointUrl,
            model = model,
            apiKey = apiKey,
            clock = clock,
            connectionFactory = connectionFactory,
            reasoningEffort = reasoningEffort,
            emergencyKilled = { emergencyKilled() || stopped() },
            maxStreamDisconnectRetries = maxStreamDisconnectRetries,
            sleepMillis = sleepMillis,
            canRetryAfterUsage = check,
            maxCallTimeoutNanos = maxCallTimeoutNanos,
            stepDiagnostics = stepDiagnostics,
            onUsageSnapshot = usageListener,
            emergencyStopBus = emergencyStopBus,
            prefixGovernor = prefixGovernor,
            onFirstStreamDelta = onFirstStreamDelta,
            onTextDelta = onTextDelta,
            onReasoningDelta = onReasoningDelta,
            enableMode1Streaming = enableMode1Streaming,
            localTeachingContext = localTeachingContext,
            visualFallbackAttachment = visualFallbackAttachment,
        )

    internal fun withMaxCallTimeoutNanos(timeoutNanos: Long): HttpsCloudSlowBrain =
        if (timeoutNanos == maxCallTimeoutNanos) this
        else HttpsCloudSlowBrain(
            endpointUrl = endpointUrl,
            model = model,
            apiKey = apiKey,
            clock = clock,
            connectionFactory = connectionFactory,
            reasoningEffort = reasoningEffort,
            emergencyKilled = emergencyKilled,
            maxStreamDisconnectRetries = maxStreamDisconnectRetries,
            sleepMillis = sleepMillis,
            canRetryAfterUsage = canRetryAfterUsage,
            maxCallTimeoutNanos = timeoutNanos,
            stepDiagnostics = stepDiagnostics,
            onUsageSnapshot = onUsageSnapshot,
            emergencyStopBus = emergencyStopBus,
            prefixGovernor = prefixGovernor,
            onFirstStreamDelta = onFirstStreamDelta,
            onTextDelta = onTextDelta,
            onReasoningDelta = onReasoningDelta,
            enableMode1Streaming = enableMode1Streaming,
            localTeachingContext = localTeachingContext,
            visualFallbackAttachment = visualFallbackAttachment,
        )

    internal fun withTaskSession(
        sessionId: String,
        emergencyStopBus: EmergencyStopBus,
        onFirstStreamDelta: (() -> Unit)? = null,
        onTextDelta: ((String) -> Unit)? = null,
        onReasoningDelta: ((String) -> Unit)? = null,
        dialect: CacheProtocolDialect = CacheProtocolDialect.detect(endpoint),
        localTeachingContext: ((ObservedSurface) -> String?)? = this.localTeachingContext,
        visualFallbackAttachment: ((ObservedSurface, String) -> ChatAttachment.Image?)? = this.visualFallbackAttachment,
    ): HttpsCloudSlowBrain = HttpsCloudSlowBrain(
        endpointUrl = endpointUrl, model = model, apiKey = apiKey, clock = clock, connectionFactory = connectionFactory,
        reasoningEffort = reasoningEffort, emergencyKilled = emergencyKilled, maxStreamDisconnectRetries = maxStreamDisconnectRetries,
        sleepMillis = sleepMillis, canRetryAfterUsage = canRetryAfterUsage, maxCallTimeoutNanos = maxCallTimeoutNanos,
        stepDiagnostics = stepDiagnostics, onUsageSnapshot = onUsageSnapshot, emergencyStopBus = emergencyStopBus,
        prefixGovernor = PromptPrefixCacheGovernor(sessionId, model, dialect), onFirstStreamDelta = onFirstStreamDelta,
        onTextDelta = onTextDelta, onReasoningDelta = onReasoningDelta,
        enableMode1Streaming = enableMode1Streaming,
        localTeachingContext = localTeachingContext,
        visualFallbackAttachment = visualFallbackAttachment,
    )

    private val endpoint = CloudSlowBrainProtocol.chatCompletionsEndpoint(endpointUrl).toURL()
    private val endpointKey = endpointCapabilityKey(endpoint, model)

    init {
        require(model.isNotBlank()) { "model must not be blank" }
        require(apiKey.isNotBlank()) { "api key must not be blank" }
        require(maxStreamDisconnectRetries >= 0) { "maxStreamDisconnectRetries must be non-negative" }
        require(maxCallTimeoutNanos > 0) { "maxCallTimeoutNanos must be positive" }
    }

    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
        val teaching by lazy { localTeachingContext?.invoke(surface) }
        val visualAttachment: ChatAttachment.Image? = if (unsupportedVisualFallback[endpointKey] == null) {
            runCatching { visualFallbackAttachment?.invoke(surface, prompt) }.getOrNull()
        } else {
            null
        }
        val stableMode1MaxTokens = if (prefixGovernor != null && !CloudSlowBrainProtocol.isThinkingModel(model)) 2048 else null
        fun runInvoke(att: ChatAttachment.Image?): BrainResponse = invokeWithLengthRetry(
            isVoiceConversation = false,
            prompt = prompt,
            deadlineNanos = deadlineNanos,
            buildRequest = { promptText, maxTokensOverride, includeResponseFormat ->
                CloudSlowBrainProtocol.buildChatRequestJson(
                    model = model,
                    userContent = promptText,
                    reasoningEffort = reasoningEffort,
                    endpointHost = endpoint.host,
                    maxTokensOverride = maxTokensOverride ?: stableMode1MaxTokens,
                    responseFormat = includeResponseFormat,
                    localTeachingPlaybook = teaching,
                    attachment = att,
                )
            },
            parse = { raw ->
                CloudSlowBrainProtocol.parseResponseJson(raw) {
                    runCatching { Log.i("CloudProtocol", "event=INNER_JSON_RECOVERED channel=mode1 layer=INNER_JSON") }
                }.toBrainResponse(surface, deadlineNanos)
            },
            channel = ProtocolChannel.MODE1,
            responseFormat = true,
            lengthRetryInitialTokens = stableMode1MaxTokens,
            attachment = att,
            localTeachingPlaybook = teaching,
            onTextDelta = onTextDelta,
            onReasoningDelta = onReasoningDelta,
        )
        return try {
            runInvoke(visualAttachment)
        } catch (err: ChatImageUnsupported) {
            if (visualAttachment == null) throw err
            unsupportedVisualFallback[endpointKey] = Unit
            runCatching {
                Log.w("V2Mode1Task", "event=MODE1_VISUAL_FALLBACK_UNSUPPORTED fallback=text_only")
            }
            runInvoke(null)
        }
    }

    internal fun taskPlannerBackend(
        installedApps: List<String> = emptyList(),
        environmentProfile: DeviceEnvironmentProfile? = null,
        userGoal: String? = null,
        soulProfile: () -> String = { "" },
        persona: () -> PersonaPreference = { PersonaPreference.DEFAULT },
        recentModuleActivity: () -> CrossModuleActivityBoard.PromptData? = { null },
        languageMode: LanguageMode = LanguageMode.AUTO,
        teachingSurface: ObservedSurface? = null,
    ): SlowBrainBackend =
        object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                val teaching by lazy { teachingSurface?.let { localTeachingContext?.invoke(it) } }
                val consumerGoal = PurchasePreparation.matches(userGoal ?: prompt)
                val preferences = if (consumerGoal) {
                    ConsumerPreferenceMemory.formatForPrompt(ConsumerPreferenceMemory.extractFromProfile(soulProfile()))
                } else ""
                val style = persona()
                val activity = recentModuleActivity()
                return invokeWithLengthRetry(
                    isVoiceConversation = false,
                    prompt = prompt,
                    deadlineNanos = deadlineNanos,
                    buildRequest = { goalText, maxTokensOverride, _ ->
                        CloudSlowBrainProtocol.buildTaskPlanRequestJson(
                            model = model,
                            taskGoal = goalText,
                            installedApps = installedApps,
                            reasoningEffort = reasoningEffort,
                            endpointHost = endpoint.host,
                            maxTokensOverride = maxTokensOverride,
                            environmentProfile = environmentProfile,
                            consumerGoal = consumerGoal, consumerPreferences = preferences,
                            localTeachingPlaybook = teaching,
                            persona = style, recentModuleActivity = activity, languageMode = languageMode,
                        )
                    },
                    parse = { raw ->
                        CloudSlowBrainProtocol.parseTaskPlanResponseJson(raw).toBrainResponse(surface, deadlineNanos)
                    },
                )
            }
        }

    internal fun voiceConversationBackend(
        history: List<VoiceMemoryTurn> = emptyList(),
        onTextDelta: ((String) -> Unit)? = null,
        spokenReply: Boolean = true,
        accessibilityConnected: Boolean = false,
        attachment: ChatAttachment? = null,
        locationLabel: String? = null,
        webResearch: String? = null,
        recentModuleActivity: CrossModuleActivityBoard.PromptData? = null,
        persona: PersonaPreference = PersonaPreference.DEFAULT,
        languageMode: LanguageMode = LanguageMode.AUTO,
        lessonMemory: String? = null,
        variantPromptOverlay: String = "",
        maxTokensOverride: Int? = null,
        sessionId: String? = null,
        allowNativeWebSearch: Boolean = false,
    ): SlowBrainBackend =
        object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                val rawRequest = CloudSlowBrainProtocol.buildVoiceConversationRequestJson(
                    model, prompt, reasoningEffort, endpoint.host, history, spokenReply,
                    conversationIdentity(accessibilityConnected, prompt, locationLabel),
                    attachment = attachment,
                    webResearch = webResearch,
                    recentModuleActivity = recentModuleActivity,
                    persona = persona, languageMode = languageMode,
                    lessonMemory = lessonMemory.orEmpty(),
                    variantPromptOverlay = variantPromptOverlay,
                    maxTokensOverride = maxTokensOverride,
                    temporalAnchor = PromptTimelineFormatter.formatCurrentTimeAnchor(),
                )
                val capabilities = EndpointCapabilityCache.get(endpointKey)
                val fields = StrictJsonCodec().parseObject(rawRequest).toMutableMap()
                if (!capabilities.supportsResponseFormat) fields.remove("response_format")
                if (!capabilities.supportsReasoningEffort) fields.remove("reasoning_effort")
                if (sessionId != null && capabilities.supportsPromptCacheKey) {
                    fields["prompt_cache_key"] = PromptPrefixCacheGovernor(sessionId, model).promptCacheKey
                }
                if (allowNativeWebSearch && webResearch.isNullOrBlank()) {
                    NativeModelWebSearchPolicy.applyToRequestFields(
                        fields = fields,
                        endpointUrl = endpointUrl,
                        model = model,
                        enabled = true,
                        supportsNativeWebSearch = capabilities.supportsNativeWebSearch,
                    )
                }
                val request = CanonicalJsonSerializer.encode(fields)
                // Plain chat/preflight replies always use SSE first, even when the caller does not
                // render deltas (for example semantic-router fallbacks). invokeCompletion falls back
                // to requestBytes once if an OpenAI-compatible endpoint rejects stream=true, and
                // readAutoDetect already accepts a complete JSON response returned to a stream request.
                val stream = StreamingChatRequest(
                    request,
                    hasImage = attachment is ChatAttachment.Image,
                    onTextDelta = onTextDelta ?: {},
                    onFirstDelta = onFirstStreamDelta,
                    isCancelled = { emergencyKilled() || emergencyStopBus?.isKilled() == true || Thread.currentThread().isInterrupted },
                )
                if (!capabilities.supportsStreamOptions) stream.removeExtension("stream_options")
                val deadline = minOf(deadlineNanos, clock.monotonicNanos() + maxCallTimeoutNanos)
                fun nonStreamBody(): ByteArray = CanonicalJsonSerializer.encode(fields).toByteArray(Charsets.UTF_8)
                return invokeCompletion(
                    stream.body(capabilities.supportsStreamOptions),
                    deadline,
                    { raw ->
                        val reply = CloudSlowBrainProtocol.parseVoiceConversationResponseJson(raw)
                        BrainResponse(
                            proposal = ActionProposal(
                                actionId = UUID.randomUUID().toString(),
                                sessionId = surface.captureId,
                                captureId = surface.captureId,
                                monotonicDeadlineNanos = deadlineNanos,
                                actionKind = ActionKind.UNKNOWN,
                                expectedSurfaceFingerprint = surface.surfaceFingerprint,
                            ),
                            usage = reply.usage,
                            done = true,
                            summary = reply.text,
                        )
                    },
                    stream = stream,
                    rebuildBody = { field ->
                        if (field == CacheExtensionField.NATIVE_WEB_SEARCH) {
                            NativeModelWebSearchPolicy.stripFromFields(fields)
                        } else {
                            fields.remove(field.name.lowercase(Locale.ROOT))
                        }
                        CanonicalJsonSerializer.encode(fields).toByteArray(Charsets.UTF_8)
                    },
                    nonStreamBody = ::nonStreamBody,
                    chatMetrics = true,
                )
            }
        }

    internal fun chatWithToolsModel(
        utterance: String,
        history: List<VoiceMemoryTurn>,
        accessibilityConnected: Boolean,
        locationLabel: String?,
        webResearch: String?,
        recentModuleActivity: CrossModuleActivityBoard.PromptData?,
        persona: PersonaPreference,
        languageMode: LanguageMode,
        lessonMemory: String?,
        secrets: List<String>,
        attachment: ChatAttachment? = null,
        spokenReply: Boolean = false,
        variantPromptOverlay: String = "",
        maxTokensOverride: Int? = null,
        onTextDelta: ((String) -> Unit)? = null,
        onReasoningDelta: ((String) -> Unit)? = null,
        sessionId: String? = null,
    ): (List<ChatToolExchange>, List<ChatToolSpec>) -> ChatToolCompletion {
        val base = CloudSlowBrainProtocol.buildVoiceConversationRequestJson(
            model, utterance, reasoningEffort, endpoint.host, history, spokenReply,
            conversationIdentity(accessibilityConnected, utterance, locationLabel),
            attachment = attachment,
            webResearch = webResearch,
            recentModuleActivity = recentModuleActivity,
            persona = persona,
            languageMode = languageMode,
            lessonMemory = lessonMemory.orEmpty(),
            variantPromptOverlay = variantPromptOverlay,
            maxTokensOverride = maxTokensOverride,
            temporalAnchor = PromptTimelineFormatter.formatCurrentTimeAnchor(),
        )
        val promptCacheKey = sessionId?.let { PromptPrefixCacheGovernor(it, model).promptCacheKey }
        var emittedAnyText = false
        var emittedThisRound = false
        return { exchanges, specs ->
            fun complete(activeSpecs: List<ChatToolSpec>): ChatToolCompletion {
                emittedThisRound = false
                val rawRequest = ChatToolProtocol.buildRequestJson(base, exchanges, activeSpecs, secrets + apiKey)
                val capabilities = EndpointCapabilityCache.get(endpointKey)
                val fields = StrictJsonCodec().parseObject(rawRequest).toMutableMap()
                if (!capabilities.supportsResponseFormat) fields.remove("response_format")
                if (!capabilities.supportsReasoningEffort) fields.remove("reasoning_effort")
                if (promptCacheKey != null && capabilities.supportsPromptCacheKey) {
                    fields["prompt_cache_key"] = promptCacheKey
                }
                val request = CanonicalJsonSerializer.encode(fields)
                val stream = StreamingChatRequest(
                    request,
                    hasImage = attachment is ChatAttachment.Image,
                    onTextDelta = { delta ->
                        if (delta.isNotEmpty()) {
                            if (exchanges.isNotEmpty() && emittedAnyText && !emittedThisRound) {
                                runCatching { onTextDelta?.invoke("\n\n") }
                            }
                            runCatching { onTextDelta?.invoke(delta) }
                            emittedAnyText = true
                            emittedThisRound = true
                        }
                    },
                    onReasoningDelta = { delta -> runCatching { onReasoningDelta?.invoke(delta) } },
                    onFirstDelta = onFirstStreamDelta,
                    isCancelled = { emergencyKilled() || emergencyStopBus?.isKilled() == true || Thread.currentThread().isInterrupted },
                )
                if (!capabilities.supportsStreamOptions) stream.removeExtension("stream_options")
                val deadline = clock.monotonicNanos() + minOf(maxCallTimeoutNanos, AUDITED_CHAT_MAX_TIMEOUT_NANOS)
                lateinit var completion: ChatToolCompletion
                fun nonStreamBody(): ByteArray = CanonicalJsonSerializer.encode(fields).toByteArray(Charsets.UTF_8)
                invokeCompletion(
                    stream.body(capabilities.supportsStreamOptions),
                    deadline,
                    { raw ->
                        completion = CloudSlowBrainProtocol.parseChatToolCompletion(raw)
                        BrainResponse(
                            ActionProposal(UUID.randomUUID().toString(), "audited-chat", "audited-chat", deadline,
                                ActionKind.UNKNOWN, ""),
                            usage = completion.usage, done = true, summary = completion.text,
                        )
                    },
                    stream = stream,
                    rebuildBody = { field ->
                        if (field == CacheExtensionField.NATIVE_WEB_SEARCH) {
                            NativeModelWebSearchPolicy.stripFromFields(fields)
                        } else {
                            fields.remove(field.name.lowercase(Locale.ROOT))
                        }
                        CanonicalJsonSerializer.encode(fields).toByteArray(Charsets.UTF_8)
                    },
                    nonStreamBody = ::nonStreamBody,
                    chatMetrics = true,
                )
                return completion
            }
            try {
                complete(specs)
            } catch (error: Exception) {
                if (emergencyKilled()) throw InterruptedException()
                val protocolRejected = error is IllegalArgumentException ||
                    CloudOutputFailure.fromDetail(error.message) == CloudOutputFailure.PROTOCOL_ERROR ||
                    error.message in setOf("cloud request failed with HTTP 400", "cloud request failed with HTTP 422")
                if (!protocolRejected) throw error
                if (specs.isNotEmpty() && exchanges.isEmpty()) {
                    val fallback = complete(emptyList())
                    val noticePrefix = if (specs.any { !it.readOnly }) {
                        "当前文本模型接口未能处理受审工具请求。\n\n"
                    } else {
                        "当前文本模型接口不支持工具调用，已切换纯文本回复。\n\n"
                    }
                    fallback.copy(text = "$noticePrefix${fallback.text}", calls = emptyList())
                } else {
                    ChatToolCompletion("当前文本模型接口未能处理工具调用结果，请查看时间线中的执行记录。", TokenUsage(0, 0))
                }
            }
        }
    }

    internal fun auditedChatModel(
        utterance: String,
        history: List<VoiceMemoryTurn>,
        accessibilityConnected: Boolean,
        locationLabel: String?,
        webResearch: String?,
        recentModuleActivity: CrossModuleActivityBoard.PromptData?,
        persona: PersonaPreference,
        languageMode: LanguageMode,
        lessonMemory: String?,
        secrets: List<String>,
    ): (List<AuditedNodeChatTool.Exchange>, Boolean) -> AuditedNodeChatTool.Completion {
        val delegate = chatWithToolsModel(
            utterance = utterance,
            history = history,
            accessibilityConnected = accessibilityConnected,
            locationLabel = locationLabel,
            webResearch = webResearch,
            recentModuleActivity = recentModuleActivity,
            persona = persona,
            languageMode = languageMode,
            lessonMemory = lessonMemory,
            secrets = secrets,
        )
        return { exchanges, offerTool ->
            val mapped = exchanges.map { exchange ->
                ChatToolExchange(exchange.answers.map { ChatToolAnswer(it.id, it.name, it.arguments, it.result) })
            }
            val result = delegate(mapped, if (offerTool) listOf(AuditedNodeChatTool.spec) else emptyList())
            AuditedNodeChatTool.Completion(
                text = result.text,
                usage = result.usage,
                calls = result.calls.map { AuditedNodeChatTool.Call(it.id, it.name, it.arguments) },
            )
        }
    }

    internal fun completeStructuredReadOnly(
        system: String,
        data: String,
        timeoutNanos: Long = maxCallTimeoutNanos,
        effort: ReasoningEffort = ReasoningEffort.DEFAULT,
        maxTokensOverride: Int = 768,
    ): CloudSlowBrainProtocol.TextCompletion {
        val deadline = clock.monotonicNanos() + minOf(maxCallTimeoutNanos, timeoutNanos).coerceAtLeast(1_000_000L)
        val body = CloudSlowBrainProtocol.buildStructuredReadOnlyRequestJson(
            model = model,
            system = system,
            data = data,
            endpointHost = endpoint.host,
            reasoningEffort = effort,
            maxTokensOverride = maxTokensOverride,
        )
        val response = invokeSingleAttempt(body.encodeToByteArray(), deadline, { raw ->
            val reply = CloudSlowBrainProtocol.parseStructuredReadOnlyCompletion(raw)
            BrainResponse(
                proposal = ActionProposal(
                    actionId = UUID.randomUUID().toString(), sessionId = "read-only", captureId = "read-only",
                    monotonicDeadlineNanos = deadline, actionKind = ActionKind.UNKNOWN, expectedSurfaceFingerprint = "",
                ),
                usage = reply.usage, done = true, summary = reply.text,
            )
        }, stream = null, includeUsage = false)
        return CloudSlowBrainProtocol.TextCompletion(checkNotNull(response.summary), response.usage)
    }

    internal fun semanticRouterBackend(
        history: List<VoiceMemoryTurn>,
        deviceEnvironmentSummary: String?,
        installedApps: List<String>,
        capabilitiesSummary: String,
        soulProfile: String = "",
        accessibilityConnected: Boolean = false,
        locationLabel: String? = null,
        webResearch: String? = null,
        recentModuleActivity: CrossModuleActivityBoard.PromptData? = null,
        persona: PersonaPreference = PersonaPreference.DEFAULT,
        languageMode: LanguageMode = LanguageMode.AUTO,
        lessonMemory: String = "",
    ): SlowBrainBackend = semanticRouterBackend(
        history, deviceEnvironmentSummary, installedApps, capabilitiesSummary, soulProfile, accessibilityConnected,
        locationLabel, webResearch, recentModuleActivity, persona, languageMode, lessonMemory, responseFormat = true,
    )

    internal fun semanticRouterBackend(
        history: List<VoiceMemoryTurn>,
        deviceEnvironmentSummary: String?,
        installedApps: List<String>,
        capabilitiesSummary: String,
        soulProfile: String = "",
        accessibilityConnected: Boolean = false,
        locationLabel: String? = null,
        webResearch: String? = null,
        recentModuleActivity: CrossModuleActivityBoard.PromptData? = null,
        persona: PersonaPreference = PersonaPreference.DEFAULT,
        languageMode: LanguageMode = LanguageMode.AUTO,
        lessonMemory: String = "",
        responseFormat: Boolean,
    ): SlowBrainBackend {
        val labels = CloudSlowBrainProtocol.semanticAppLabels(installedApps)
        return object : SemanticCloudBackend {
            override fun invokeSemantic(
                surface: ObservedSurface,
                prompt: String,
                deadlineNanos: Long,
                attempts: ProtocolAttempts,
                correctionField: String?,
                diagnosticSessionId: UUID?,
            ): BrainResponse =
                invokeWithLengthRetry(
                    isVoiceConversation = true,
                    prompt = prompt,
                    deadlineNanos = deadlineNanos,
                    buildRequest = { utterance, maxTokensOverride, includeResponseFormat ->
                        val built = CloudSlowBrainProtocol.buildSemanticRouteRequestJson(
                            model = model,
                            utterance = utterance,
                            history = history,
                            deviceEnvironmentSummary = deviceEnvironmentSummary,
                            installedApps = labels,
                            capabilitiesSummary = capabilitiesSummary,
                            soulProfile = soulProfile,
                            identity = conversationIdentity(accessibilityConnected, utterance, locationLabel),
                            // Semantic route responses are parsed as JSON; sending reasoning_effort adds
                            // non-portable provider fields without helping a short classification call.
                            reasoningEffort = ReasoningEffort.DEFAULT,
                            endpointHost = endpoint.host,
                            maxTokensOverride = maxTokensOverride,
                            webResearch = webResearch,
                            recentModuleActivity = recentModuleActivity,
                            persona = persona, languageMode = languageMode,
                            lessonMemory = lessonMemory,
                            responseFormat = includeResponseFormat,
                            correctionField = correctionField,
                            temporalAnchor = PromptTimelineFormatter.formatCurrentTimeAnchor(),
                        )
                        val fields = StrictJsonCodec().parseObject(built).toMutableMap()
                        fields.remove("reasoning_effort")
                        val capabilities = EndpointCapabilityCache.get(endpointKey)
                        if (capabilities.supportsPromptCacheKey) {
                            val semanticSession = diagnosticSessionId?.let { "semantic:$it" } ?: "semantic:default"
                            fields["prompt_cache_key"] = PromptPrefixCacheGovernor(semanticSession, model).promptCacheKey
                        }
                        CanonicalJsonSerializer.encode(fields)
                    },
                    parse = { json ->
                        val route = CloudSlowBrainProtocol.parseSemanticRouteResponseJson(json, labels)
                        SemanticRouteResponse.encode(route, surface, deadlineNanos)
                    },
                    channel = ProtocolChannel.SEMANTIC,
                    attempts = attempts,
                    responseFormat = responseFormat,
                    allowLengthRetry = true,
                    lengthRetryInitialTokens = CloudSlowBrainProtocol.SEMANTIC_ROUTE_MAX_TOKENS,
                    lengthRetryMaxTokens = CloudSlowBrainProtocol.SEMANTIC_ROUTE_RETRY_MAX_TOKENS,
                    diagnosticSessionId = diagnosticSessionId,
                    enableStreaming = enableMode1Streaming,
                )
        }
    }

    internal fun webResearchBackend(
        plan: WebResearchPlan,
        evidence: List<WebResearchEvidence>,
        taintedSourcesBlocked: Int,
        onTextDelta: ((String) -> Unit)? = null,
        onReasoningDelta: ((String) -> Unit)? = null,
    ): SlowBrainBackend = object : SlowBrainBackend {
        override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse =
            invokeWithLengthRetry(
                isVoiceConversation = false,
                prompt = prompt,
                deadlineNanos = deadlineNanos,
                buildRequest = { request, maxTokensOverride, _ ->
                    CloudSlowBrainProtocol.buildWebResearchRequestJson(
                        model, request, evidence, plan, reasoningEffort, endpoint.host, maxTokensOverride,
                    )
                },
                parse = { json ->
                    val completion = CloudSlowBrainProtocol.parseWebResearchResponseJson(
                        json, evidence.map(WebResearchEvidence::source), taintedSourcesBlocked, plan,
                    )
                    BrainResponse(
                        proposal = ActionProposal(
                            actionId = surface.captureId,
                            sessionId = surface.captureId,
                            captureId = surface.captureId,
                            monotonicDeadlineNanos = deadlineNanos,
                            actionKind = ActionKind.UNKNOWN,
                            expectedSurfaceFingerprint = surface.surfaceFingerprint,
                        ),
                        usage = completion.usage,
                        done = true,
                        summary = completion.cardJson,
                    )
                },
                enableStreaming = true,
                onTextDelta = onTextDelta,
                onReasoningDelta = onReasoningDelta,
            )
    }

    private fun invokeWithLengthRetry(
        isVoiceConversation: Boolean,
        prompt: String,
        deadlineNanos: Long,
        buildRequest: (promptText: String, maxTokensOverride: Int?, responseFormat: Boolean) -> String,
        parse: (String) -> BrainResponse,
        channel: ProtocolChannel? = null,
        attempts: ProtocolAttempts = ProtocolAttempts(),
        responseFormat: Boolean = false,
        allowLengthRetry: Boolean = true,
        lengthRetryInitialTokens: Int? = null,
        lengthRetryMaxTokens: Int? = null,
        diagnosticSessionId: UUID? = null,
        enableStreaming: Boolean = channel == ProtocolChannel.MODE1 && enableMode1Streaming,
        attachment: ChatAttachment? = null,
        localTeachingPlaybook: String? = null,
        onTextDelta: ((String) -> Unit)? = null,
        onReasoningDelta: ((String) -> Unit)? = null,
    ): BrainResponse {
        val start = clock.monotonicNanos()
        val duration = (deadlineNanos - start).coerceAtMost(maxCallTimeoutNanos)
        if (duration <= 0) {
            val error = SocketTimeoutException("cloud deadline expired")
            if (channel != null) MarsDiagLog.protocolFailure(
                channel, attempts.next(), transportFault(error, deadlineNanos), bytesRead = 0,
                stage = CloudStage.BEFORE_CONNECTION,
                sessionId = diagnosticSessionId?.let(::semanticRouterAuditSessionId),
                step = diagnosticSessionId?.let { 1 },
            )
            throw error
        }
        val callDeadline = start + duration
        fun complete(promptText: String, maxTokensOverride: Int?): BrainResponse {
            fun send(includeFormat: Boolean): BrainResponse {
                val built = buildRequest(promptText, maxTokensOverride, includeFormat)
                val capabilities = EndpointCapabilityCache.get(endpointKey)
                val fields = StrictJsonCodec().parseObject(built).toMutableMap()
                if (!capabilities.supportsResponseFormat) fields.remove("response_format")
                if (!capabilities.supportsReasoningEffort) fields.remove("reasoning_effort")
                val requestJson = if (enableStreaming && channel == ProtocolChannel.MODE1 && prefixGovernor != null) {
                    fields["messages"] = prefixGovernor.buildMessages(
                        systemPrompt = CloudSlowBrainProtocol.stepSystemPrompt(promptText),
                        stepPrompt = promptText,
                        attachment = attachment,
                        localTeachingPlaybook = localTeachingPlaybook,
                    )
                    prefixGovernor.applyCacheProtocol(fields, capabilities, true)
                } else if (enableStreaming) {
                    fields["stream"] = true
                    if (capabilities.supportsStreamOptions) fields["stream_options"] = mapOf("include_usage" to true)
                    StrictJsonCodec.encode(fields)
                } else StrictJsonCodec.encode(fields)
                val stream = if (enableStreaming) StreamingChatRequest(
                    requestJson,
                    hasImage = attachment is ChatAttachment.Image,
                    onTextDelta = { delta -> runCatching { onTextDelta?.invoke(delta) } },
                    onReasoningDelta = { delta -> runCatching { onReasoningDelta?.invoke(delta) } },
                    onFirstDelta = onFirstStreamDelta,
                    isCancelled = { emergencyKilled() || emergencyStopBus?.isKilled() == true || Thread.currentThread().isInterrupted },
                ) else null
                if (stream != null && !capabilities.supportsStreamOptions) stream.removeExtension("stream_options")
                val body = stream?.body(capabilities.supportsStreamOptions) ?: requestJson.encodeToByteArray()
                val cacheDiagBase = if (channel == ProtocolChannel.MODE1) {
                    buildMode1CacheDiag(body, promptText)
                } else null
                fun nonStreamBody(): ByteArray {
                    val fallback = LinkedHashMap(fields)
                    fallback.remove("stream")
                    fallback.remove("stream_options")
                    return StrictJsonCodec.encode(fallback).toByteArray(Charsets.UTF_8)
                }
                val breakdown = if (channel == ProtocolChannel.MODE1) {
                    CloudSlowBrainProtocol.analyzeStepPromptBreakdown(promptText)
                } else null
                var usage: TokenUsage? = null
                return try {
                    invokeCompletion(
                        body, callDeadline, parse, stream = stream, channel = channel, attempts = attempts,
                        includeResponseFormat = includeFormat, diagnosticSessionId = diagnosticSessionId,
                        rebuildBody = { field ->
                            fields.remove(field.name.lowercase(Locale.ROOT))
                            StrictJsonCodec.encode(fields).encodeToByteArray()
                        },
                        nonStreamBody = ::nonStreamBody,
                        cacheDiagBase = cacheDiagBase,
                    ).also {
                        usage = it.usage
                        if (prefixGovernor != null && channel == ProtocolChannel.MODE1 &&
                            !emergencyKilled() && emergencyStopBus?.isKilled() != true && !Thread.currentThread().isInterrupted
                        ) {
                            val stepSummary = formatMode1TurnSummary(it, prefixGovernor)
                            val outcome = if (it.done) "completed" else "ok"
                            prefixGovernor.recordCompletedTurn(stepSummary, outcome)
                        }
                    }
                } catch (error: RefusedResponseWithUsageException) {
                    usage = error.usage
                    throw error
                } finally {
                    if (breakdown != null) {
                        val lengthRetries = if (maxTokensOverride == null) 0 else 1
                        MarsDiagLog.promptBreakdown(breakdown, usage, body.size, lengthRetries, model)
                        val measured = usage
                        if (measured != null) stepDiagnostics?.let { sink ->
                            runCatching {
                                sink("reqBytes=${body.size} estInTok=${breakdown.totalEstimatedTokens} " +
                                    "srvInTok=${measured.promptTokens} dehydratedBytes=${breakdown.surfaceBytes}")
                            }
                        }
                    }
                }
            }
            return try {
                send(responseFormat && unsupportedResponseFormat[endpointKey] == null)
            } catch (_: ResponseFormatRejected) {
                unsupportedResponseFormat[endpointKey] = Unit
                send(false)
            }
        }
        return try {
            complete(prompt, null)
        } catch (firstErr: RefusedResponseWithUsageException) {
            val remainingMs = (callDeadline - clock.monotonicNanos()) / 1_000_000L
            val retryLength = allowLengthRetry && isLengthTruncated(firstErr)
            // Mode1's outer loop already retries a rejected action once with corrective history.
            val retryJson = channel == ProtocolChannel.MODE1 &&
                !CloudSlowBrainProtocol.hasActionJsonCorrection(prompt) &&
                firstErr is ActionProtocolInvalidException &&
                firstErr.completionFault()?.issue == ProtocolIssue.INVALID_JSON
            val eligible = (retryLength || retryJson) &&
                firstErr.usage.isExactAndNonNegative() &&
                !emergencyKilled() &&
                !Thread.currentThread().isInterrupted &&
                remainingMs > MIN_RETRY_REMAINING_MS &&
                canRetryAfterUsage(firstErr.usage)
            if (!eligible) throw firstErr

            val expanded = if (retryLength) {
                val initial = lengthRetryInitialTokens
                    ?: CloudSlowBrainProtocol.defaultMaxTokens(model, reasoningEffort, isVoiceConversation)
                val cap = lengthRetryMaxTokens
                    ?: CloudSlowBrainProtocol.retryMaxTokensCap(model, reasoningEffort)
                (initial * 2).coerceAtMost(cap)
            } else null
            val retryPrompt = if (retryLength) prompt + CloudSlowBrainProtocol.LENGTH_RETRY_HINT
                else CloudSlowBrainProtocol.ACTION_JSON_CORRECTION_HEADER + prompt
            try {
                val second = complete(retryPrompt, expanded)
                second.copy(usage = combineUsage(firstErr.usage, second.usage))
            } catch (secondErr: RefusedResponseWithUsageException) {
                throw RefusedResponseWithUsageException(
                    usage = combineUsage(firstErr.usage, secondErr.usage),
                    message = secondErr.message ?: firstErr.message ?: "cloud length retry failed",
                    cause = secondErr,
                )
            } catch (secondErr: Exception) {
                throw RefusedResponseWithUsageException(
                    usage = firstErr.usage,
                    message = secondErr.message ?: "cloud length retry failed",
                    cause = secondErr,
                )
            }
        }
    }

    private fun invokeCompletion(
        initialBody: ByteArray,
        deadline: Long,
        parse: (String) -> BrainResponse,
        stream: StreamingChatRequest? = null,
        channel: ProtocolChannel? = null,
        attempts: ProtocolAttempts = ProtocolAttempts(),
        includeResponseFormat: Boolean = false,
        diagnosticSessionId: UUID? = null,
        rebuildBody: ((CacheExtensionField) -> ByteArray)? = null,
        nonStreamBody: (() -> ByteArray)? = null,
        chatMetrics: Boolean = false,
        cacheDiagBase: String? = null,
    ): BrainResponse {
        var attempt = 0
        var activeStream = stream
        var includeUsage = activeStream != null
        var body = initialBody
        var streamFallbackUsed = false
        val removedExtensions = mutableSetOf<CacheExtensionField>()
        while (true) {
            try {
                val requestBody = activeStream?.body(includeUsage) ?: body
                return invokeSingleAttempt(
                    requestBody, deadline, parse, activeStream, includeUsage, channel,
                    if (channel != null) attempts.next() else 0, includeResponseFormat, diagnosticSessionId,
                    chatMetrics = chatMetrics, chatNonStreamFallback = streamFallbackUsed,
                    cacheDiagBase = cacheDiagBase,
                )
            } catch (error: StreamUnsupported) {
                if (activeStream == null) throw error
                val fallback = nonStreamBody?.invoke() ?: throw error
                activeStream = null
                body = fallback
                includeUsage = false
                streamFallbackUsed = true
            } catch (error: StreamOptionsRejected) {
                if (activeStream == null || !includeUsage) throw error
                EndpointCapabilityCache.markUnsupported(endpointKey, CacheExtensionField.STREAM_OPTIONS)
                activeStream.removeExtension("stream_options")
                includeUsage = false
            } catch (error: CacheExtensionRejected) {
                if (!removedExtensions.add(error.field)) throw error
                EndpointCapabilityCache.markUnsupported(endpointKey, error.field)
                if (activeStream != null) {
                    if (error.field == CacheExtensionField.NATIVE_WEB_SEARCH) {
                        NativeModelWebSearchPolicy.ALL_WIRE_FIELD_NAMES.forEach { activeStream.removeExtension(it) }
                    } else {
                        activeStream.removeExtension(error.field.name.lowercase(Locale.ROOT))
                    }
                } else {
                    body = rebuildBody?.invoke(error.field) ?: throw error
                }
            } catch (error: IOException) {
                if (error !is SocketTimeoutException && deadline - clock.monotonicNanos() <= 0) {
                    throw SocketTimeoutException("cloud deadline expired").apply { initCause(error) }
                }
                val canRetry = attempt < maxStreamDisconnectRetries &&
                    activeStream?.publishedText != true &&
                    isTransientStreamDisconnect(error) &&
                    !emergencyKilled() &&
                    !Thread.currentThread().isInterrupted
                if (!canRetry) throw error
                val remainingMs = (deadline - clock.monotonicNanos()) / 1_000_000L
                if (remainingMs <= MIN_RETRY_REMAINING_MS) throw error
                val backoffMs = minOf(
                    RETRY_BASE_BACKOFF_MS * (attempt + 1),
                    remainingMs - RETRY_HEADROOM_MS,
                ).coerceAtLeast(1L)
                try {
                    sleepMillis(backoffMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw SocketTimeoutException("cloud request stopped")
                }
                attempt += 1
            }
        }
    }

    private fun invokeSingleAttempt(
        body: ByteArray,
        deadline: Long,
        parse: (String) -> BrainResponse,
        stream: StreamingChatRequest?,
        includeUsage: Boolean,
        channel: ProtocolChannel? = null,
        attempt: Int = 0,
        includeResponseFormat: Boolean = false,
        diagnosticSessionId: UUID? = null,
        chatMetrics: Boolean = false,
        chatNonStreamFallback: Boolean = false,
        cacheDiagBase: String? = null,
    ): BrainResponse {
        val requestStartedNanos = clock.monotonicNanos()
        var status: Int? = null
        var contentType: String? = null
        var bytesRead = 0
        var httpFault: ProtocolFault? = null
        var stage = CloudStage.BEFORE_CONNECTION
        var streamReadResult: StreamReadResult? = null
        fun readBody(input: InputStream): String {
            val bytes = readResponse(input, deadline) { bytesRead += it }
            return decodeResponse(bytes)
        }

        try {
            remainingNanos(deadline)
            stage = CloudStage.CONNECTION
            val connection = connectionFactory(endpoint)
            val requestThread = Thread.currentThread()
            // Socket idle timeouts alone cannot bound a blocked write or a trickling response.
            val cutoff = deadlines.schedule(connection::disconnect, remainingNanos(deadline), TimeUnit.NANOSECONDS)
            var disconnected = false
            val cancellation = deadlines.scheduleWithFixedDelay({
                if (!disconnected && (emergencyKilled() || requestThread.isInterrupted)) {
                    disconnected = true
                    connection.disconnect()
                }
            }, 100L, 100L, TimeUnit.MILLISECONDS)
            val killHook: (EmergencyStopSource) -> Unit = {
                runCatching { connection.disconnect() }
                requestThread.interrupt()
            }
            emergencyStopBus?.addKillHook(killHook)
            var responseConsumed = false
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setRequestProperty("Authorization", "Bearer $apiKey")
                connection.connectTimeout = timeoutMillis(deadline)
                connection.readTimeout = timeoutMillis(deadline)
                connection.connect()
                remainingNanos(deadline)
                stage = CloudStage.REQUEST_BODY
                connection.outputStream.use { it.write(body) }
                stage = CloudStage.RESPONSE_HEADERS
                connection.readTimeout = timeoutMillis(deadline)
                val code = connection.responseCode
                status = code
                if (channel != null || stream != null) contentType = connection.contentType
                if (code !in 200..299) {
                    stage = CloudStage.RESPONSE_BODY
                    httpFault = ProtocolFault(ProtocolLayer.HTTP, ProtocolIssue.HTTP_ERROR)
                    val errorBody = if (code in setOf(400, 415, 422)) {
                        val bytes = connection.errorStream?.use { input ->
                            readResponse(input, deadline) { bytesRead += it }
                        }
                        responseConsumed = bytes != null
                        try {
                            bytes?.let(::decodeResponse)
                        } catch (_: CharacterCodingException) {
                            null
                        }
                    } else null
                    val rejectedExtension = (prefixGovernor ?: PromptPrefixCacheGovernor("", model))
                        .detectUnsupportedExtension(code, errorBody)
                    if (rejectedExtension != null && rejectedExtension != CacheExtensionField.RESPONSE_FORMAT) {
                        EndpointCapabilityCache.markUnsupported(endpointKey, rejectedExtension)
                        throw CacheExtensionRejected(rejectedExtension)
                    }
                    if (includeResponseFormat && code in setOf(400, 422)) {
                        if (errorBody != null && explicitlyRejectsResponseFormat(errorBody)) {
                            EndpointCapabilityCache.markUnsupported(endpointKey, CacheExtensionField.RESPONSE_FORMAT)
                            httpFault = ProtocolFault(ProtocolLayer.HTTP, ProtocolIssue.RESPONSE_FORMAT_UNSUPPORTED, "response_format")
                            throw ResponseFormatRejected()
                        }
                    } else if (code in setOf(400, 415, 422) && (includeUsage || stream?.hasImage == true)) {
                        if (includeUsage && errorBody?.let(StreamingChatRequest::unsupportedUsageOption) == true) {
                            throw StreamOptionsRejected()
                        }
                        if (stream?.hasImage == true && (code == 415 || errorBody?.let(StreamingChatRequest::unsupportedImage) == true)) {
                            throw ChatImageUnsupported()
                        }
                    } else if (!responseConsumed) {
                        responseConsumed = drainFailure(connection, code, deadline) { bytesRead += it }
                    }
                    if (stream != null && code in setOf(400, 415, 422) && explicitlyRejectsStream(errorBody)) {
                        throw StreamUnsupported()
                    }
                    remainingNanos(deadline)
                    throw IllegalStateException("cloud request failed with HTTP $code")
                }
                stage = CloudStage.RESPONSE_BODY
                val raw = if (stream != null) {
                    connection.inputStream.use { input ->
                        streamReadResult = stream.readAutoDetect(
                            boundedStream(input, deadline), contentType, { clock.monotonicNanos() }, clock.monotonicNanos(),
                        ) { fallback -> readBody(fallback) }
                        streamReadResult!!.rawJson.also {
                            if (channel != null && it.isEmpty()) throw EmptyResponseBody()
                        }
                    }
                } else if (channel != null) {
                    val bytes = connection.inputStream.use { input ->
                        readResponse(input, deadline) { bytesRead += it }
                    }
                    if (bytes.isEmpty()) throw EmptyResponseBody()
                    stage = CloudStage.DECODE
                    decodeResponse(bytes)
                } else connection.inputStream.use(::readBody)
                responseConsumed = true
                stage = CloudStage.COMPLETION
                if (emergencyKilled() || emergencyStopBus?.isKilled() == true || Thread.currentThread().isInterrupted) {
                    throw SocketTimeoutException("cloud request stopped")
                }
                val result = if (channel == null) parseWithDisplayUsage(raw, body, stream, parse)
                else parseWithVerifiedUsage(raw, parse)
                if (stream != null || (chatMetrics && chatNonStreamFallback)) {
                    val rawUsage = runCatching { StrictJsonCodec().parseObject(raw)["usage"] }.getOrNull()
                    val usage = runCatching { TokenUsageSnapshot.fromProvider(rawUsage) }.getOrNull()
                    val metrics = streamReadResult
                    val ttftMs = metrics?.ttftNanos?.div(1_000_000L)
                    val totalMs = (clock.monotonicNanos() - requestStartedNanos).coerceAtLeast(0L) / 1_000_000L
                    val promptTokens = usage?.promptTokens ?: result.usage.promptTokens?.toInt()?.coerceAtLeast(0) ?: 0
                    val cachedTokens = usage?.cachedTokens ?: 0
                    val completionTokens = usage?.completionTokens ?: result.usage.completionTokens?.toInt()?.coerceAtLeast(0) ?: 0
                    val streamed = stream != null && metrics?.usedSse == true
                    val fallbackNonStream = chatNonStreamFallback || (stream != null && metrics?.usedSse == false)
                    val cacheDiag = if (channel == ProtocolChannel.MODE1 && cacheDiagBase != null) {
                        val usageMap = rawUsage as? Map<*, *>
                        val usageKeys = usageMap?.keys?.map { it.toString() }?.sorted()?.joinToString(",").orEmpty().ifEmpty { "none" }
                        val ptdMap = usageMap?.get("prompt_tokens_details") as? Map<*, *>
                        val ptdSuffix = ptdMap?.keys?.map { it.toString() }?.sorted()?.joinToString(",")
                            ?.takeIf { it.isNotEmpty() }?.let { " ptd_keys=$it" }.orEmpty()
                        "$cacheDiagBase usage_keys=$usageKeys$ptdSuffix"
                    } else null
                    if (channel != null) {
                        MarsDiagLog.llmStreamMetrics(
                            channel, ttftMs, totalMs, promptTokens, cachedTokens, completionTokens,
                            streamed, fallbackNonStream, reasoningEffort, cacheDiag = cacheDiag,
                        )
                    } else if (chatMetrics) {
                        runCatching {
                            MarsDiagLog.llmStreamMetrics(
                                ProtocolChannel.CHAT, ttftMs, totalMs, promptTokens, cachedTokens, completionTokens,
                                streamed, fallbackNonStream, reasoningEffort,
                            )
                        }
                    }
                }
                stage = CloudStage.AFTER_COMPLETION
                try {
                    remainingNanos(deadline)
                } catch (error: SocketTimeoutException) {
                    if (channel == ProtocolChannel.SEMANTIC && result.usage.isExactAndNonNegative()) {
                        throw RefusedResponseWithUsageException(result.usage, "cloud request stopped or expired", error)
                    }
                    throw error
                }
                return result
            } finally {
                    emergencyStopBus?.removeKillHook(killHook)
                cancellation.cancel(false)
                cutoff.cancel(false)
                if (!responseConsumed) connection.disconnect()
            }
        } catch (error: Exception) {
            if (channel != null) {
                val transport = transportFault(error, deadline)
                val fault = if (transport.issue == ProtocolIssue.CANCELLED) transport
                else error.completionFault() ?: httpFault ?: transport
                MarsDiagLog.protocolFailure(
                    channel, attempt, fault, status, contentType, bytesRead, stage,
                    diagnosticSessionId?.let(::semanticRouterAuditSessionId), step = diagnosticSessionId?.let { 1 },
                    reason = if (error is EmptyResponseBody) "EMPTY_BODY" else null,
                )
            }
            throw error
        }
    }

    private fun formatMode1TurnSummary(response: BrainResponse, governor: PromptPrefixCacheGovernor): String {
        if (response.done && !response.summary.isNullOrBlank()) {
            return response.summary.orEmpty().take(240)
        }
        if (CloudSlowBrainProtocol.extractClarification(response) != null) {
            return "step=${governor.nextTurnSequence()} CLARIFY"
        }
        val p = response.proposal
        val target = when {
            p.actionKind == org.mobileagent.v2.spi.ActionKind.TYPE_TEXT ->
                (p.nodeId?.let { " $it" }.orEmpty()) + " TEXT(len=${p.text?.length ?: 0})"
            p.nodeId != null -> " ${p.nodeId}"
            p.xPx != null && p.yPx != null -> " (${p.xPx},${p.yPx})"
            else -> ""
        }
        return "step=${governor.nextTurnSequence()} ${p.actionKind.name}$target"
    }

    private fun buildMode1CacheDiag(body: ByteArray, promptText: String): String = runCatching {
        val wire = StrictJsonCodec().parseObject(body.decodeToString())
        val messages = wire["messages"] as? List<*>
        val msgCnt = messages?.size ?: 0
        val sysContent = ((messages?.firstOrNull() as? Map<*, *>)?.get("content") as? String).orEmpty()
        val stablePrefix = prefixGovernor?.splitMode1Prompt(promptText)?.stablePrefix
        val sysSha = shortSha8(sysContent)
        val preSha = if (stablePrefix != null) shortSha8(stablePrefix) else "none"
        val preChars = sysContent.length + (stablePrefix?.length ?: 0)
        val maxTok = wire["max_tokens"]?.toString() ?: wire["max_completion_tokens"]?.toString() ?: "none"
        val ck = if (wire.containsKey("prompt_cache_key")) 1 else 0
        "msg_cnt=$msgCnt sys_sha=$sysSha pre_sha=$preSha pre_chars=$preChars max_tok=$maxTok ck=$ck"
    }.getOrDefault("msg_cnt=err")

    private fun shortSha8(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .take(4)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun transportFault(error: Exception, deadline: Long): ProtocolFault {
        val issue = when {
            emergencyKilled() || Thread.currentThread().isInterrupted -> ProtocolIssue.CANCELLED
            error is CharacterCodingException -> return ProtocolFault(ProtocolLayer.UTF8, ProtocolIssue.INVALID_UTF8)
            error is ResponseTooLarge -> ProtocolIssue.RESPONSE_TOO_LARGE
            deadline - clock.monotonicNanos() <= 0L ||
                generateSequence<Throwable>(error) { it.cause }.any { it is SocketTimeoutException } -> ProtocolIssue.TIMEOUT
            else -> ProtocolIssue.IO_ERROR
        }
        return ProtocolFault(ProtocolLayer.TRANSPORT, issue, usage = (error as? RefusedResponseWithUsageException)?.usage)
    }

    private fun parseWithVerifiedUsage(raw: String, parse: (String) -> BrainResponse): BrainResponse {
        val listener = onUsageSnapshot ?: return parse(raw)
        fun report(usage: TokenUsage) {
            if (!usage.isExactAndNonNegative()) return
            val fields = StrictJsonCodec().parseObject(raw)
            val display = TokenUsageSnapshot.fromProvider(fields["usage"]) ?: TokenUsageSnapshot.fromExact(usage)
            if (display != null) runCatching { listener(display) }
        }
        return try {
            parse(raw).also { report(it.usage) }
        } catch (error: RefusedResponseWithUsageException) {
            report(error.usage)
            throw error
        }
    }

    private fun parseWithDisplayUsage(
        raw: String,
        body: ByteArray,
        stream: StreamingChatRequest?,
        parse: (String) -> BrainResponse,
    ): BrainResponse {
        if (onUsageSnapshot == null && stream == null) return parse(raw)
        val fields = StrictJsonCodec().parseObject(raw).toMutableMap()
        val providerUsage = TokenUsageSnapshot.fromProvider(fields["usage"])
        val estimated = if (fields["usage"] == null) {
            val messages = StrictJsonCodec().parseObject(body.toString(Charsets.UTF_8))["messages"] as? List<*>
            val prompt = messages.orEmpty().flatMap { message ->
                when (val content = (message as? Map<*, *>)?.get("content")) {
                    is String -> listOf(content)
                    is List<*> -> content.mapNotNull { block -> (block as? Map<*, *>)?.get("text") as? String }
                    else -> emptyList()
                }
            }.joinToString("\n")
            val choice = (fields["choices"] as? List<*>)?.firstOrNull() as? Map<*, *>
            val text = (choice?.get("message") as? Map<*, *>)?.get("content") as? String
            TokenUsageSnapshot.estimate(prompt, text.orEmpty())
        } else null
        val display = providerUsage ?: estimated
        if (display != null) onUsageSnapshot?.let { listener -> runCatching { listener(display) } }

        // Plain chat can settle with an estimate. Structured action responses still require verified usage.
        if (stream != null && estimated != null) {
            fields["usage"] = mapOf("prompt_tokens" to estimated.promptTokens, "completion_tokens" to estimated.completionTokens)
            return parse(StrictJsonCodec.encode(fields))
        }
        return parse(raw)
    }

    private fun boundedStream(input: InputStream, deadline: Long): InputStream = object : FilterInputStream(input) {
        private var consumed = 0
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            remainingNanos(deadline)
            val count = super.read(buffer, offset, length)
            if (count > 0) {
                consumed += count
                require(consumed <= MAX_RESPONSE_BYTES) { "cloud response exceeds size limit" }
            }
            return count
        }
    }

    private class ResponseFormatRejected : IllegalStateException("cloud endpoint rejected response_format")
    private class ResponseTooLarge : IllegalArgumentException("cloud response exceeds size limit")

    private class StreamOptionsRejected : IllegalStateException("cloud endpoint rejected stream_options")
    private class StreamUnsupported : IllegalStateException("cloud endpoint rejected stream")
    private class CacheExtensionRejected(val field: org.mobileagent.v2.app.cloud.CacheExtensionField) : IllegalStateException("cloud endpoint rejected cache extension")

    private fun explicitlyRejectsStream(errorBody: String?): Boolean {
        val text = errorBody?.lowercase(Locale.ROOT) ?: return false
        if ("stream_options" in text || "include_usage" in text) return false
        val mentionsStream = Regex("""\bstream\b""").containsMatchIn(text) ||
            "event-stream" in text || "sse" in text || "流式" in text
        val rejected = listOf(
            "unsupported", "not support", "not supported", "not allowed", "unknown",
            "unrecognized", "unexpected", "invalid", "disabled", "不支持", "未知", "不允许",
        ).any(text::contains)
        return mentionsStream && rejected
    }

    fun fetchModels(): List<String> {
        val deadline = clock.monotonicNanos() + TimeUnit.SECONDS.toNanos(10)
        val connection = connectionFactory(CloudSlowBrainProtocol.modelsEndpoint(endpoint.toString()).toURL())
        val cutoff = deadlines.schedule(connection::disconnect, remainingNanos(deadline), TimeUnit.NANOSECONDS)
        var responseConsumed = false
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.doOutput = false
            connection.setRequestProperty("Authorization", "Bearer $apiKey")
            connection.connectTimeout = timeoutMillis(deadline)
            connection.readTimeout = timeoutMillis(deadline)
            connection.connect()
            connection.readTimeout = timeoutMillis(deadline)
            val code = connection.responseCode
            if (code !in 200..299) {
                responseConsumed = drainFailure(connection, code, deadline)
                throw IllegalStateException("models request failed with HTTP $code")
            }
            val bytes = connection.inputStream.use { readResponse(it, deadline) }
            responseConsumed = true
            val result = CloudSlowBrainProtocol.parseModelsResponseJson(decodeResponse(bytes))
            remainingNanos(deadline)
            return result
        } finally {
            cutoff.cancel(false)
            if (!responseConsumed) connection.disconnect()
        }
    }

    private fun remainingNanos(deadline: Long): Long {
        val remaining = deadline - clock.monotonicNanos()
        if (remaining <= 0) {
            throw SocketTimeoutException("cloud deadline expired")
        }
        if (emergencyKilled() || Thread.currentThread().isInterrupted) {
            throw SocketTimeoutException("cloud request stopped")
        }
        return remaining
    }

    private fun timeoutMillis(deadline: Long): Int =
        (remainingNanos(deadline) / 1_000_000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

    private fun drainFailure(
        connection: HttpsURLConnection,
        status: Int,
        deadline: Long,
        onBytesRead: (Int) -> Unit = {},
    ): Boolean = try {
        val stream = connection.errorStream ?: if (status in 300..399) connection.inputStream else null
        if (stream == null) false
        else {
            stream.use { consumeResponse(it, deadline, onBytesRead) { _, _ -> } }
            true
        }
    } catch (_: Exception) {
        // The HTTP status is preserved and a response that could not be drained is disconnected.
        false
    }

    private fun readResponse(input: InputStream, deadline: Long, onBytesRead: (Int) -> Unit = {}): ByteArray {
        val output = ByteArrayOutputStream()
        consumeResponse(input, deadline, onBytesRead) { buffer, count -> output.write(buffer, 0, count) }
        return output.toByteArray()
    }

    private fun decodeResponse(bytes: ByteArray): String =
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()

    private inline fun consumeResponse(
        input: InputStream,
        deadline: Long,
        onBytesRead: (Int) -> Unit,
        consume: (ByteArray, Int) -> Unit,
    ) {
        val buffer = ByteArray(8192)
        var consumed = 0
        while (true) {
            remainingNanos(deadline)
            val count = input.read(buffer)
            if (count < 0) break
            consumed += count
            onBytesRead(count)
            if (consumed > MAX_RESPONSE_BYTES) throw ResponseTooLarge()
            consume(buffer, count)
        }
        remainingNanos(deadline)
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 1_048_576
        const val AUDITED_CHAT_MAX_TIMEOUT_NANOS = 120_000_000_000L
        const val DEFAULT_MAX_CALL_TIMEOUT_NANOS = 90_000_000_000L
        const val DEFAULT_MAX_STREAM_DISCONNECT_RETRIES = 2
        const val RETRY_BASE_BACKOFF_MS = 150L
        const val MIN_RETRY_REMAINING_MS = 250L
        const val RETRY_HEADROOM_MS = 100L

        private val unsupportedResponseFormat = Collections.synchronizedMap(
            object : LinkedHashMap<Triple<String, Int, String>, Unit>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<String, Int, String>, Unit>?) =
                    size > 128
            },
        )
        private val unsupportedVisualFallback = Collections.synchronizedMap(
            object : LinkedHashMap<Triple<String, Int, String>, Unit>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<String, Int, String>, Unit>?) =
                    size > 128
            },
        )
        private val responseFormatParameters = setOf("response_format", "response_format.type")
        private val unsupportedFormatCodes = setOf(
            "unsupported_parameter", "unknown_parameter", "unrecognized_parameter", "unsupported_value",
            "not_supported", "extra_forbidden",
        )
        private val unsupportedFormatMessage = Regex(
            """(?:\bresponse_format\b['"`]?\s*(?:parameter |field )?(?:is |are )?(?:not supported|unsupported|unknown|unrecognized|not allowed|不支持)""" +
                """|(?:does not support|unsupported|unknown|unrecognized|unexpected|不支持) +""" +
                """(?:(?:request )?(?:parameter|field|argument)(?: supplied)?[: ]+)?['"`]?\bresponse_format\b)""",
        )

        private fun explicitlyRejectsResponseFormat(body: String): Boolean {
            val text = body.trim()
            if (!text.startsWith('{')) return unsupportedFormatMessage.containsMatchIn(text.lowercase(Locale.ROOT))
            val root = try {
                StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true).parseObject(text)
            } catch (_: IllegalArgumentException) {
                return false
            }
            val validationErrors = root["detail"] as? List<*>
            if (validationErrors.orEmpty().filterIsInstance<Map<*, *>>().any { error ->
                error["type"] in unsupportedFormatCodes &&
                    (error["loc"] as? List<*>)?.dropWhile { it == "body" }?.firstOrNull() == "response_format"
            }) return true
            val error = (root["error"] as? Map<*, *>) ?: root
            val param = error["param"] as? String
            if (param != null && param !in responseFormatParameters) return false
            if (param != null && (error["code"] in unsupportedFormatCodes || error["type"] in unsupportedFormatCodes)) return true
            val message = (error["message"] as? String ?: root["error"] as? String ?: root["detail"] as? String)
                ?.lowercase(Locale.ROOT) ?: return false
            return unsupportedFormatMessage.containsMatchIn(message) ||
                (param != null && ("not supported" in message || "unsupported" in message || "不支持" in message))
        }

        private val TRANSIENT_STREAM_MARKERS = listOf(
            "unexpected end of stream",
            "end of stream",
            "connection reset",
            "broken pipe",
            "premature eof",
            "unexpected eof",
            "stream was reset",
            "connection abort",
        )

        fun isTransientStreamDisconnect(error: IOException): Boolean {
            if (error is InterruptedIOException) return false
            if (error is SSLHandshakeException || error is SSLPeerUnverifiedException) return false
            val chain = generateSequence<Throwable>(error) { it.cause }
            for (cause in chain) {
                if (cause is InterruptedIOException) return false
                if (cause is SSLHandshakeException || cause is SSLPeerUnverifiedException) return false
                if (cause is EOFException || cause is SocketException) return true
                val msg = cause.message?.lowercase(Locale.ROOT).orEmpty()
                if (cause is ProtocolException && msg.contains("unexpected end")) return true
                if (cause is SSLException &&
                    (msg.contains("read error") || msg.contains("eof") || msg.contains("reset") || msg.contains("broken pipe"))
                ) {
                    return true
                }
                if (TRANSIENT_STREAM_MARKERS.any { msg.contains(it) }) return true
            }
            return false
        }

        val deadlines = ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "cloud-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        private fun isLengthTruncated(error: RefusedResponseWithUsageException): Boolean =
            error.message?.contains("(finish_reason=length)") == true
    }
}


private class EmptyResponseBody : IOException("cloud response body is empty")

internal enum class CloudStage {
    BEFORE_CONNECTION, CONNECTION, REQUEST_BODY, RESPONSE_HEADERS, RESPONSE_BODY, DECODE, COMPLETION, AFTER_COMPLETION,
}

internal fun semanticRouterAuditSessionId(id: UUID): String = "semantic-router-$id"
