package org.mobileagent.v2.app.orchestration

import org.mobileagent.v2.app.InterruptibleWait

import android.util.Log
import org.mobileagent.v2.app.CloudOutputFailure
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.HttpsCloudSlowBrain
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.MultilingualSafetyTerms
import org.mobileagent.v2.app.PersonaPreference
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.tool.ToolOutputSanitizer
import org.mobileagent.v2.app.terminal.TimelineFailureCopy
import org.mobileagent.v2.app.ProtocolAttempts
import org.mobileagent.v2.app.ProtocolChannel
import org.mobileagent.v2.app.ProtocolFault
import org.mobileagent.v2.app.ProtocolIssue
import org.mobileagent.v2.app.ProtocolLayer
import org.mobileagent.v2.app.SemanticCloudBackend
import org.mobileagent.v2.app.completionFault
import org.mobileagent.v2.app.combineUsage
import org.mobileagent.v2.app.semanticRouterAuditSessionId
import org.mobileagent.v2.app.model.TaskTokenLedger
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.ModelPoolExhaustedException
import org.mobileagent.v2.app.model.ModelPoolRouter
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.CharacterCodingException
import java.util.UUID
import java.util.concurrent.TimeUnit

fun interface SemanticIntentRouter {
    fun route(utterance: String, isCurrentTurn: () -> Boolean): SemanticRoutingOutcome

    fun route(utterance: String, isCurrentTurn: () -> Boolean, locationLabel: String?): SemanticRoutingOutcome =
        route(utterance, isCurrentTurn)

    companion object {
        private val screenRisk = Regex(
            """(?:这|這|当前|眼前|屏幕|螢幕|页面|頁面|弹窗|彈窗|链接|連結).{0,24}(?:靠[不譜谱]|可信|可靠|诈骗|詐騙|骗人|騙人|骗局|騙局|能点|能點|可以点|安不安全|安全[吗嗎]|真假|有风险)|(?:看屏|屏幕|页面|彈窗).{0,8}(?:防诈|防詐|排雷)|(?:is|does|check|inspect).{0,25}(?:this|current|screen|page|pop.?up).{0,25}(?:scam|safe|legit|fraud|click)""",
            RegexOption.IGNORE_CASE,
        )

        internal fun isScreenRiskRequest(utterance: String): Boolean =
            screenRisk.containsMatchIn(MultilingualSafetyTerms.normalize(utterance))
    }
}

sealed interface SemanticRoutingOutcome {
    data class Routed(val result: SemanticRouteResult) : SemanticRoutingOutcome
    data class Refused(
        val reasonCode: String, val message: String, val usage: TokenUsage? = null,
        val displayUsage: TokenUsageSnapshot? = TokenUsageSnapshot.fromExact(usage),
    ) : SemanticRoutingOutcome
}

internal data class SemanticRouteContext(
    val history: List<VoiceMemoryTurn> = emptyList(),
    val deviceEnvironmentSummary: String? = null,
    val installedApps: List<String> = emptyList(),
    val capabilitiesSummary: String = "",
    val soulProfile: String = "",
    val lessonMemory: String = "",
    val accessibilityConnected: Boolean = false,
    val locationLabel: String? = null,
    val webResearch: String? = null,
    val recentModuleActivity: CrossModuleActivityBoard.PromptData? = null,
    val persona: PersonaPreference = PersonaPreference.DEFAULT,
    val languageMode: LanguageMode = LanguageMode.AUTO,
)

/** Classifies unmatched text and voice turns before task admission. */
internal class CloudSemanticIntentRouter(
    private val taskId: String,
    private val clock: Clock,
    private val settingsProvider: () -> EncryptedConfigStore.CloudSettings,
    private val contextProvider: () -> SemanticRouteContext,
    private val modelPoolProvider: (() -> ModelPoolConfig)? = null,
    private val modelPoolRouter: ModelPoolRouter = ModelPoolRouter(),
    private val onHandoff: () -> Unit = {},
    private val backendFactory: ((
        EncryptedConfigStore.CloudSettings, SemanticRouteContext, () -> Boolean,
    ) -> SlowBrainBackend)? = null,
    private val warnInvalidResponse: (String) -> Unit = { Log.w("MarsSemanticRouter", it) },
    private val onRouterError: (code: String, detail: String) -> Unit = { _, _ -> },
    private val transientRetryDelayMs: Long = 250L,
) : SemanticIntentRouter {
    private fun routeTimeoutSeconds(): Int {
        val pool = modelPoolProvider?.invoke() ?: return DEFAULT_CONVERSATION_TIMEOUT_SECONDS
        val slotTimeout = pool.effectiveSlotProfiles(ModelRoleSlot.FAST_ROUTER)
            .asSequence()
            .filter { it.enabled && it.hasApiKey }
            .maxOfOrNull { it.timeoutSeconds }
            ?: DEFAULT_CONVERSATION_TIMEOUT_SECONDS
        return slotTimeout.coerceIn(MIN_SEMANTIC_TIMEOUT_SECONDS, MAX_CONVERSATION_TIMEOUT_SECONDS)
    }

    private fun cloudBackend(
        settings: EncryptedConfigStore.CloudSettings,
        context: SemanticRouteContext,
        cancelled: () -> Boolean,
        tokens: TaskTokenLedger,
    ): SlowBrainBackend = object : SemanticCloudBackend {
        override fun invokeSemantic(
            surface: ObservedSurface,
            prompt: String,
            deadlineNanos: Long,
            attempts: ProtocolAttempts,
            correctionField: String?,
            diagnosticSessionId: UUID?,
        ): BrainResponse {
            val poolProvider = modelPoolProvider ?: return invokeProfile(
                settings.baseUrl, settings.cascadeModel, checkNotNull(settings.apiKey),
                surface, prompt, deadlineNanos, attempts, correctionField, diagnosticSessionId,
            )
            val pool = poolProvider()
            return modelPoolRouter.execute(
                pool = pool,
                slot = ModelRoleSlot.FAST_ROUTER,
                emergencyKilled = cancelled,
            ) { profile ->
                val profileTimeout = profile.timeoutSeconds
                    .coerceIn(MIN_SEMANTIC_TIMEOUT_SECONDS, MAX_CONVERSATION_TIMEOUT_SECONDS)
                invokeProfile(
                    profile.baseUrl, profile.model, checkNotNull(profile.apiKey),
                    surface, prompt, deadlineNanos, attempts, correctionField, diagnosticSessionId,
                    timeoutSeconds = profileTimeout,
                )
            }.value
        }

        private fun invokeProfile(
            endpoint: String,
            model: String,
            apiKey: String,
            surface: ObservedSurface,
            prompt: String,
            deadlineNanos: Long,
            attempts: ProtocolAttempts,
            correctionField: String?,
            diagnosticSessionId: UUID?,
            timeoutSeconds: Int = DEFAULT_CONVERSATION_TIMEOUT_SECONDS,
        ): BrainResponse {
            val backend = HttpsCloudSlowBrain(
                endpointUrl = endpoint,
                model = model,
                apiKey = apiKey,
                clock = clock,
                reasoningEffort = ReasoningEffort.NONE,
                emergencyKilled = cancelled,
                maxCallTimeoutNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds.toLong()),
                onUsageSnapshot = tokens::add,
            ).semanticRouterBackend(
                context.history, context.deviceEnvironmentSummary, context.installedApps, context.capabilitiesSummary,
                context.soulProfile, context.accessibilityConnected, context.locationLabel, context.webResearch,
                recentModuleActivity = context.recentModuleActivity, persona = context.persona,
                languageMode = context.languageMode, lessonMemory = context.lessonMemory,
            ) as SemanticCloudBackend
            return backend.invokeSemantic(surface, prompt, deadlineNanos, attempts, correctionField, diagnosticSessionId)
        }
    }

    override fun route(utterance: String, isCurrentTurn: () -> Boolean): SemanticRoutingOutcome =
        route(utterance, isCurrentTurn, locationLabel = null)

    override fun route(utterance: String, isCurrentTurn: () -> Boolean, locationLabel: String?): SemanticRoutingOutcome {
        if (!isCurrentTurn()) return cancelled()
        val diagnosticSessionId = UUID.randomUUID()
        val tokens = TaskTokenLedger()
        val attempts = ProtocolAttempts()
        var verifiedUsage: TokenUsage? = null
        var wireBackend = false
        fun account(usage: TokenUsage) {
            if (usage.isExactAndNonNegative()) {
                verifiedUsage = verifiedUsage?.let { combineUsage(it, usage) } ?: usage
            }
        }
        fun display() = tokens.snapshot() ?: TokenUsageSnapshot.fromExact(verifiedUsage)

        try {
            val settings = settingsProvider()
            val hasPoolKey = modelPoolProvider?.invoke()?.effectiveSlotProfiles(ModelRoleSlot.FAST_ROUTER)
                ?.any { it.enabled && it.hasApiKey } == true
            if (settings.apiKey.isNullOrBlank() && !hasPoolKey) return SemanticRoutingOutcome.Refused(
                "SEMANTIC_MODEL_UNCONFIGURED", "尚未配置云端文本模型 API Key，请在「设置与体检」保存。",
            )
            val context = contextProvider().copy(locationLabel = locationLabel)
            val shouldStop = { !isCurrentTurn() }
            val backend = backendFactory?.invoke(settings, context, shouldStop)
                ?: cloudBackend(settings, context, shouldStop, tokens)
            wireBackend = backend is SemanticCloudBackend
            if (!isCurrentTurn()) return cancelled()
            onHandoff()
            val response = invokeConversationModel(taskId, clock, utterance, object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse =
                    invokeWithTransientRetry(
                        surface, prompt, deadlineNanos, backend, attempts, diagnosticSessionId, isCurrentTurn, ::account,
                    )
            }, timeoutSeconds = routeTimeoutSeconds())
            account(response.usage)
            if (!isCurrentTurn() || Thread.currentThread().isInterrupted) return cancelled(verifiedUsage, display())
            val result = SemanticRouteResponse.decode(response)
            if (result != null && result.reply.isNotBlank() &&
                response.usage.isExactAndNonNegative() && verifiedUsage?.isExactAndNonNegative() == true
            ) {
                return SemanticRoutingOutcome.Routed(result.copy(usage = checkNotNull(verifiedUsage), displayUsage = display()))
            }
            val (issue, field) = when {
                !response.usage.isExactAndNonNegative() || verifiedUsage?.isExactAndNonNegative() != true ->
                    ProtocolIssue.INVALID_FIELD to "usage"
                response.summary.isNullOrBlank() -> ProtocolIssue.REQUIRED_FIELD to "reply"
                else -> ProtocolIssue.UNKNOWN_ROUTE to "route"
            }
            val layer = if (field == "usage") ProtocolLayer.USAGE else ProtocolLayer.SCHEMA_FIELD
            runCatching {
                onRouterError("SEMANTIC_RESPONSE_INVALID", "session_id=${semanticRouterAuditSessionId(diagnosticSessionId)} step=1 $layer $issue")
            }
            warn(CloudOutputFailure.PROTOCOL_ERROR, issue, field, response.usage)
            return SemanticRoutingOutcome.Refused(
                "SEMANTIC_RESPONSE_INVALID", TimelineFailureCopy.SEMANTIC_MESSAGE, verifiedUsage ?: response.usage, display(),
            )
        } catch (error: Exception) {
            if (!isCurrentTurn() || error is InterruptedException || Thread.currentThread().isInterrupted) {
                if (attempts.count > 0) runCatching {
                    onRouterError("SEMANTIC_ROUTER_CANCELLED", "session_id=${semanticRouterAuditSessionId(diagnosticSessionId)} step=1 TRANSPORT CANCELLED")
                }
                return cancelled(verifiedUsage, display())
            }
            val causes = generateSequence<Throwable>(error) { it.cause }.take(16).toList()
            val fault = error.completionFault()
            val failure = CloudOutputFailure.fromDetail(error.message)
            val httpStatus = causes.firstNotNullOfOrNull { cause ->
                HTTP_STATUS_REGEX.find(cause.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            }
            val errorClass = sanitizedErrorClass(error)
            val poolExhausted = causes.any { it is ModelPoolExhaustedException }
            val networkUnreachable = causes.any {
                it is ConnectException || it is UnknownHostException || it is NoRouteToHostException
            }
            val (code, message) = when {
                causes.any { it is SocketTimeoutException } ->
                    "SEMANTIC_ROUTER_TIMEOUT" to "语义路由超时，请稍后再试。"
                fault != null || causes.any { it is CharacterCodingException } -> {
                    if (fault != null) {
                        val field = fault.field.takeUnless { fault.issue == ProtocolIssue.INVALID_ENVELOPE }
                        warn(failure ?: CloudOutputFailure.PROTOCOL_ERROR, fault.issue, field, fault.usage)
                    }
                    "SEMANTIC_RESPONSE_INVALID" to TimelineFailureCopy.SEMANTIC_MESSAGE
                }
                poolExhausted ->
                    "SEMANTIC_ROUTER_UPSTREAM" to "云端模型服务暂时波动，请稍后重试。"
                networkUnreachable ->
                    "SEMANTIC_ROUTER_NETWORK" to "无法连接云端模型服务，请检查网络或服务地址。"
                httpStatus == 401 || httpStatus == 403 ->
                    "SEMANTIC_ROUTER_AUTH" to "云端模型鉴权失败，请检查 API Key 或服务商配置。"
                httpStatus == 429 ->
                    "SEMANTIC_ROUTER_RATE_LIMIT" to "云端服务请求过于频繁，请稍后重试。"
                httpStatus != null && httpStatus in 500..599 ->
                    "SEMANTIC_ROUTER_UPSTREAM" to "云端模型服务暂时波动，请稍后重试。"
                else -> "SEMANTIC_ROUTER_UNAVAILABLE" to "语义路由暂不可用，请稍后再试。"
            }
            val diagnostic = when {
                wireBackend -> fault?.let { "${it.layer} ${it.issue}" }
                    ?: buildString {
                        append("errorClass=").append(errorClass)
                        httpStatus?.let { append(" httpStatus=").append(it) }
                    }
                else -> "$errorClass: ${ToolOutputSanitizer.redact(error.message.orEmpty()).take(180)}"
            }
            runCatching { onRouterError(code, "session_id=${semanticRouterAuditSessionId(diagnosticSessionId)} step=1 $diagnostic") }
            return SemanticRoutingOutcome.Refused(code, message, verifiedUsage, display())
        }
    }

    private fun invokeWithTransientRetry(
        surface: ObservedSurface,
        utterance: String,
        deadline: Long,
        backend: SlowBrainBackend,
        attempts: ProtocolAttempts,
        diagnosticSessionId: UUID,
        isCurrentTurn: () -> Boolean,
        account: (TokenUsage) -> Unit,
    ): BrainResponse {
        var retried = false
        var correctionField: String? = null
        while (true) {
            val wireBackend = backend as? SemanticCloudBackend
            var attempt = 0
            try {
                return if (wireBackend != null) {
                    wireBackend.invokeSemantic(surface, utterance, deadline, attempts, correctionField, diagnosticSessionId)
                } else {
                    attempt = attempts.next()
                    backend.invoke(surface, utterance, deadline)
                }
            } catch (error: Exception) {
                val usage = (error as? RefusedResponseWithUsageException)?.usage
                usage?.let(account)
                val fault = error.completionFault()
                val causes = generateSequence<Throwable>(error) { it.cause }
                val timeout = causes.any { it is SocketTimeoutException }
                if (wireBackend == null) {
                    val diagnostic = fault ?: when {
                        timeout -> ProtocolFault(ProtocolLayer.TRANSPORT, ProtocolIssue.TIMEOUT)
                        !isCurrentTurn() || error is InterruptedException ->
                            ProtocolFault(ProtocolLayer.TRANSPORT, ProtocolIssue.CANCELLED)
                        else -> ProtocolFault(ProtocolLayer.TRANSPORT, ProtocolIssue.IO_ERROR)
                    }
                    MarsDiagLog.protocolFailure(ProtocolChannel.SEMANTIC, attempt, diagnostic)
                }

                if (retried || !isCurrentTurn() || Thread.currentThread().isInterrupted || error is InterruptedException) throw error
                val transientIo = usage == null && fault == null && !timeout && causes.any { it is IOException }
                val correctable = !timeout && usage?.isExactAndNonNegative() == true && fault?.finishReason == "stop"
                val rawInvalidJson = fault?.issue == ProtocolIssue.INVALID_JSON ||
                    error.message.orEmpty().contains("INVALID_JSON", ignoreCase = true) ||
                    causes.any { it !== error && it.message.orEmpty().contains("INVALID_JSON", ignoreCase = true) }
                val invalidJson = if (wireBackend == null) {
                    !timeout && rawInvalidJson
                } else {
                    correctable && fault?.layer == ProtocolLayer.INNER_JSON && fault.issue == ProtocolIssue.INVALID_JSON
                }
                correctionField = when {
                    wireBackend == null -> null
                    invalidJson -> "content"
                    correctable && fault?.layer == ProtocolLayer.SCHEMA_FIELD && fault.issue == ProtocolIssue.INVALID_FIELD ->
                        MarsDiagLog.protocolField(fault.field)
                    else -> null
                }

                if (!transientIo && !invalidJson && correctionField == null) throw error
                val delay = if (transientIo) transientRetryDelayMs.coerceAtLeast(0L) else 0L
                if (deadline - clock.monotonicNanos() <= TimeUnit.MILLISECONDS.toNanos(delay)) throw error
                if (delay > 0L &&
                    !InterruptibleWait.sleep(delay, isCancelled = { !isCurrentTurn() })
                ) {
                    if (Thread.currentThread().isInterrupted) {
                        throw InterruptedException("Semantic router retry interrupted")
                    }
                    throw error
                }
                if (!isCurrentTurn() || deadline - clock.monotonicNanos() <= 0L) throw error
                retried = true
            }
        }
    }

    private fun warn(failure: CloudOutputFailure, issue: ProtocolIssue, field: String?, usage: TokenUsage?) {
        val tokens = usage?.takeIf(TokenUsage::isExactAndNonNegative)?.totalTokens
        val fieldDetail = MarsDiagLog.protocolField(field)?.let { " field=$it" }.orEmpty()
        runCatching { warnInvalidResponse("failure=$failure reason=$issue$fieldDetail tokens=${tokens ?: "unknown"}") }
    }

    private fun cancelled(usage: TokenUsage? = null, displayUsage: TokenUsageSnapshot? = TokenUsageSnapshot.fromExact(usage)) =
        SemanticRoutingOutcome.Refused("SEMANTIC_ROUTER_CANCELLED", "请求已取消。", usage, displayUsage)

    private companion object {
        const val MIN_SEMANTIC_TIMEOUT_SECONDS = 4
        val HTTP_STATUS_REGEX = Regex("""\bHTTP(?:\s*STATUS)?[\s_:=-]*(\d{3})\b""", RegexOption.IGNORE_CASE)

        fun sanitizedErrorClass(error: Throwable): String =
            (error::class.simpleName ?: "Exception")
                .filter { it.isLetterOrDigit() || it == '_' || it == '$' }
                .take(64)
                .ifEmpty { "Exception" }
    }
}
