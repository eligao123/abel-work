package org.mobileagent.v2.app.voice

import org.mobileagent.v2.app.ChatImageUnsupported
import org.mobileagent.v2.app.CloudOutputFailure
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.HttpsCloudSlowBrain
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.PersonaPreference
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.chat.tool.ChatToolTurnRunner
import org.mobileagent.v2.app.location.UserLocationProvider
import org.mobileagent.v2.app.model.ModelPoolExhaustedException
import org.mobileagent.v2.app.model.ModelPoolFailureKind
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.model.ModelPoolRouter
import org.mobileagent.v2.app.model.TaskTokenLedger
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.orchestration.invokeConversationModel
import org.mobileagent.v2.app.swarm.MarsSwarmOrchestrator
import org.mobileagent.v2.app.swarm.OrchestrationPlanResult
import org.mobileagent.v2.app.swarm.SwarmLiveProgress
import org.mobileagent.v2.app.swarm.SwarmSynthesisReply
import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.terminal.AuditedNodeChatTurn
import org.mobileagent.v2.app.terminal.RemoteMarsNodeHttpException
import org.mobileagent.v2.app.variant.MarsVariantManifest
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.app.variant.ResolvedVariant
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.app.voice.plugins.CascadeConversationReply
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Text-only conversation using the multi-key model pool, role slots, and dynamic ChatToolRegistry. */
internal class CascadeTextConversation(
    private val clock: Clock,
    private val config: EncryptedConfigStore,
    private val emergencyStopBus: EmergencyStopBus,
    private val historyProvider: () -> List<VoiceMemoryTurn> = { emptyList() },
    private val accessibilityConnected: () -> Boolean = { false },
    private val userLocationProvider: UserLocationProvider,
    private val onHandoff: () -> Unit,
    private val createBrain: (String, String, String, Clock, ReasoningEffort, () -> Boolean, (TokenUsageSnapshot) -> Unit) -> HttpsCloudSlowBrain =
        { endpoint, model, apiKey, clock, effort, cancelled, onUsage ->
            HttpsCloudSlowBrain(
                endpoint,
                model,
                apiKey,
                clock,
                reasoningEffort = effort,
                emergencyKilled = cancelled,
                onUsageSnapshot = onUsage,
            )
        },
    private val modelPoolRouter: ModelPoolRouter = ModelPoolRouter(),
    private val chatToolRegistry: ChatToolRegistry? = null,
    private val swarmOrchestrator: MarsSwarmOrchestrator? = null,
) {
    fun reply(
        taskId: String,
        utterance: String,
        isCurrentTurn: () -> Boolean,
        history: List<VoiceMemoryTurn> = historyProvider(),
        spokenReply: Boolean = true,
        onTextDelta: ((String) -> Unit)? = null,
        attachment: ChatAttachment? = null,
        webResearch: String? = null,
        recentModuleActivity: CrossModuleActivityBoard.PromptData? = null,
        persona: PersonaPreference = PersonaPreference.DEFAULT,
        languageMode: LanguageMode = LanguageMode.AUTO,
        lessonMemory: String? = null,
        auditedTurn: AuditedNodeChatTurn? = null,
        resolvedVariant: ResolvedVariant? = null,
        sessionId: String? = null,
        publishAuditedPending: ((AuditedNodeChatTurn.Pending) -> Boolean)? = null,
        navigationGuide: String = "",
        onSwarmProgress: (SwarmLiveProgress) -> Unit = {},
    ): CascadeConversationReply {
        val generation = emergencyStopBus.dispatchGeneration() ?: throw InterruptedException()
        val cancelled = {
            emergencyStopBus.dispatchGeneration() !== generation ||
                !isCurrentTurn() ||
                auditedTurn?.isCurrent?.invoke() == false
        }
        if (cancelled()) throw InterruptedException()
        val settings = config.load()
        val pool = config.loadModelPool()
        val slot = resolvedVariant?.modelSlot ?: ModelRoleSlot.DEFAULT_CHAT
        val hasAnyKey = !settings.apiKey.isNullOrBlank() ||
            pool.effectiveSlotProfiles(slot).any { it.enabled && it.hasApiKey }
        if (!hasAnyKey) {
            return CascadeConversationReply("尚未配置云端文本模型 API Key，请在「设置与体检」保存。", failed = true)
        }

        val effectiveEffort = resolvedVariant?.reasoningEffort
            ?.takeIf { it != ReasoningEffort.DEFAULT }
            ?: settings.reasoningEffort
        val promptOverlay = listOf(resolvedVariant?.promptOverlay.orEmpty(), navigationGuide)
            .filter { it.isNotBlank() }.joinToString("\n")
        val memoryNamespace = resolvedVariant?.memoryNamespace ?: MarsVariantManifest.DEFAULT_MEMORY_NAMESPACE
        val tokens = TaskTokenLedger()
        val locationLabel = userLocationProvider.getCachedOrCurrentLocationLabel()
        if (cancelled()) throw InterruptedException()
        onHandoff()

        fun buildBrain(profile: ModelPoolProfile): HttpsCloudSlowBrain {
            val baseBrain = createBrain(
                profile.baseUrl,
                profile.model,
                requireNotNull(profile.apiKey),
                clock,
                effectiveEffort,
                cancelled,
                tokens::add,
            )
            return if (profile.timeoutSeconds != ModelPoolProfile.DEFAULT_TIMEOUT_SECONDS) {
                baseBrain.withMaxCallTimeoutNanos(TimeUnit.SECONDS.toNanos(profile.timeoutSeconds.toLong()))
            } else {
                baseBrain
            }
        }

        val allPoolSecrets = (auditedTurn?.secrets.orEmpty() + pool.profiles.mapNotNull { it.apiKey })
            .filter { it.isNotBlank() }
            .distinct()

        // Multi-role swarm orchestration path (Stage 0 skips simple chats & audited remote commands with zero overhead).
        val isRemoteAudited = auditedTurn != null || AuditedNodeChatTool.offerForChat(utterance)
        val requestedTools = buildSet {
            addAll(resolvedVariant?.effectiveTools.orEmpty())
            if (auditedTurn != null) add(AuditedNodeChatTool.NAME)
        }
        val availableSpecs = chatToolRegistry?.specsFor(requestedTools).orEmpty()
        val hasToolCapableProfile = availableSpecs.isNotEmpty() && modelPoolRouter.resolveCapableCandidatesIgnoringCooldown(
            pool, slot, requiresTools = true, requiresVision = attachment is ChatAttachment.Image,
        ).isNotEmpty()

        val textAttachmentSummary = (attachment as? ChatAttachment.Text)?.let { textAtt ->
            "[附件: ${textAtt.name}]\n${textAtt.text.take(4_000)}"
        }
        val swarmAttachmentAllowed = attachment == null || attachment is ChatAttachment.Text
        if (swarmOrchestrator != null && swarmAttachmentAllowed && !spokenReply && !isRemoteAudited) {
            val swarmStartedAt = clock.monotonicNanos()
            try {
                val planResult = swarmOrchestrator.orchestrateWithSteering(
                    taskId = taskId,
                    utterance = utterance,
                    pool = pool,
                    parentEffectiveTools = resolvedVariant?.effectiveTools ?: VariantToolPolicy.READ_ONLY_TOOLS,
                    hasAttachment = attachment != null,
                    spokenReply = false,
                    isRemoteAuditedCommand = false,
                    memoryNamespace = memoryNamespace,
                    secrets = allPoolSecrets,
                    emergencyKilled = cancelled,
                    onUsage = tokens::add,
                    attachmentSummary = textAttachmentSummary,
                    onProgress = onSwarmProgress,
                ) { synthesisPrompt, _ ->
                    val exec = modelPoolRouter.execute(
                        pool = pool,
                        slot = slot,
                        requiresTools = false,
                        requiresVision = false,
                        emergencyKilled = cancelled,
                    ) { profile ->
                        val brain = buildBrain(profile)
                        val backend = brain.voiceConversationBackend(
                            history = history,
                            onTextDelta = onTextDelta,
                            spokenReply = false,
                            accessibilityConnected = accessibilityConnected(),
                            attachment = null,
                            locationLabel = locationLabel,
                            webResearch = webResearch,
                            recentModuleActivity = recentModuleActivity,
                            persona = persona,
                            languageMode = languageMode,
                            lessonMemory = lessonMemory,
                            variantPromptOverlay = promptOverlay,
                        )
                        invokeConversationModel(taskId, clock, synthesisPrompt, backend)
                    }
                    val resp = exec.value
                    SwarmSynthesisReply(checkNotNull(resp.summary), resp.usage)
                }
                when (planResult) {
                    is OrchestrationPlanResult.Swarm -> {
                        if (cancelled()) throw InterruptedException()
                        val outcome = planResult.outcome
                        return CascadeConversationReply(
                            text = outcome.replyText,
                            usage = outcome.usage,
                            displayUsage = tokens.snapshot() ?: TokenUsageSnapshot.fromExact(outcome.usage),
                            swarmSummary = outcome.summary,
                        )
                    }
                    is OrchestrationPlanResult.SingleTurnSteered -> {
                        val (steeredOutcome, meta) = swarmOrchestrator.executeSingleTurnSteered(
                            pool = pool,
                            slot = slot,
                            steering = planResult.steering,
                            defaultEffort = effectiveEffort,
                            requiresTools = hasToolCapableProfile,
                            requiresVision = false,
                            emergencyKilled = cancelled,
                        ) { profile, _, wireEffort, timeoutMs, maxTokensOverride ->
                            val steeredBrain = createBrain(
                                profile.baseUrl,
                                profile.model,
                                requireNotNull(profile.apiKey),
                                clock,
                                wireEffort,
                                cancelled,
                                tokens::add,
                            ).withMaxCallTimeoutNanos(TimeUnit.MILLISECONDS.toNanos(timeoutMs))
                            if (chatToolRegistry != null && hasToolCapableProfile) {
                                val runner = ChatToolTurnRunner(
                                    registry = chatToolRegistry,
                                    allowedTools = availableSpecs.mapTo(linkedSetOf()) { it.name },
                                    context = ChatToolExecutionContext(
                                        sessionId = sessionId,
                                        memoryNamespace = memoryNamespace,
                                        secrets = allPoolSecrets,
                                        isCurrent = { !cancelled() },
                                        publishAuditedPending = publishAuditedPending,
                                    ),
                                )
                                val modelFn = steeredBrain.chatWithToolsModel(
                                    utterance = utterance,
                                    history = history,
                                    accessibilityConnected = accessibilityConnected(),
                                    locationLabel = locationLabel,
                                    webResearch = webResearch,
                                    recentModuleActivity = recentModuleActivity,
                                    persona = persona,
                                    languageMode = languageMode,
                                    lessonMemory = lessonMemory,
                                    secrets = allPoolSecrets,
                                    attachment = null,
                                    spokenReply = false,
                                    variantPromptOverlay = promptOverlay,
                                    maxTokensOverride = maxTokensOverride,
                                )
                                runner.run(modelFn)
                            } else {
                                val backend = steeredBrain.voiceConversationBackend(
                                    history = history,
                                    onTextDelta = onTextDelta,
                                    spokenReply = false,
                                    accessibilityConnected = accessibilityConnected(),
                                    attachment = null,
                                    locationLabel = locationLabel,
                                    webResearch = webResearch,
                                    recentModuleActivity = recentModuleActivity,
                                    persona = persona,
                                    languageMode = languageMode,
                                    lessonMemory = lessonMemory,
                                    variantPromptOverlay = promptOverlay,
                                    maxTokensOverride = maxTokensOverride,
                                )
                                val resp = invokeConversationModel(taskId, clock, utterance, backend)
                                AuditedNodeChatTurn.Outcome.Text(checkNotNull(resp.summary), resp.usage)
                            }
                        }
                        if (cancelled()) throw InterruptedException()
                        return when (steeredOutcome) {
                            is AuditedNodeChatTurn.Outcome.Text -> CascadeConversationReply(
                                text = steeredOutcome.text,
                                usage = steeredOutcome.usage,
                                displayUsage = tokens.snapshot() ?: TokenUsageSnapshot.fromExact(steeredOutcome.usage),
                                dispatchMeta = meta,
                            )
                            AuditedNodeChatTurn.Outcome.Paused ->
                                CascadeConversationReply("", pausedForAudit = true, dispatchMeta = meta)
                        }
                    }
                    null -> Unit
                }
            } catch (error: Exception) {
                if (cancelled() || error is InterruptedException) throw InterruptedException()
                MarsDiagLog.cascadeConversationFailure(
                    "CHAT_TURN", elapsedMillis(swarmStartedAt), error.javaClass.simpleName, httpStatus(error),
                )
                return CascadeConversationReply(
                    failureMessage(error),
                    displayUsage = tokens.snapshot(),
                    failed = true,
                )
            }
        }

        // Legacy direct auditedTurn path (used by existing unit tests without ChatToolRegistry).
        if (auditedTurn != null && chatToolRegistry == null) {
            val startedAt = clock.monotonicNanos()
            val requiresTools = modelPoolRouter.resolveCapableCandidatesIgnoringCooldown(
                pool, slot, requiresTools = true, requiresVision = false,
            ).isNotEmpty()
            try {
                val exec = modelPoolRouter.execute(
                    pool = pool,
                    slot = slot,
                    requiresTools = requiresTools,
                    requiresVision = false,
                    emergencyKilled = cancelled,
                ) { profile ->
                    val brain = buildBrain(profile)
                    auditedTurn.run(
                        brain.auditedChatModel(
                            utterance, history, accessibilityConnected(), locationLabel, webResearch,
                            recentModuleActivity, persona, languageMode, lessonMemory,
                            (auditedTurn.secrets + allPoolSecrets).distinct(),
                        ),
                    )
                }
                return when (val outcome = exec.value) {
                    is AuditedNodeChatTurn.Outcome.Text ->
                        CascadeConversationReply(outcome.text, outcome.usage, tokens.snapshot())
                    AuditedNodeChatTurn.Outcome.Paused ->
                        CascadeConversationReply("", pausedForAudit = true)
                }
            } catch (error: Exception) {
                if (cancelled() || error is InterruptedException) throw InterruptedException()
                MarsDiagLog.cascadeConversationFailure(
                    "AUDITED_TURN", elapsedMillis(startedAt), error.javaClass.simpleName, httpStatus(error),
                )
                return CascadeConversationReply(failureMessage(error), displayUsage = tokens.snapshot(), failed = true)
            }
        }

        // Dynamic ChatToolRegistry path when resolvedVariant or auditedTurn grants tools.

        if (chatToolRegistry != null && availableSpecs.isNotEmpty() && hasToolCapableProfile) {
            val startedAt = clock.monotonicNanos()
            val stageTag = if (AuditedNodeChatTool.NAME in requestedTools) "AUDITED_TURN" else "TOOL_TURN"
            val runner = ChatToolTurnRunner(
                registry = chatToolRegistry,
                allowedTools = availableSpecs.mapTo(linkedSetOf()) { it.name },
                context = ChatToolExecutionContext(
                    sessionId = sessionId,
                    memoryNamespace = memoryNamespace,
                    secrets = allPoolSecrets,
                    isCurrent = { !cancelled() },
                    publishAuditedPending = publishAuditedPending,
                ),
            )
            try {
                val exec = modelPoolRouter.execute(
                    pool = pool,
                    slot = slot,
                    requiresTools = true,
                    requiresVision = attachment is ChatAttachment.Image,
                    emergencyKilled = cancelled,
                ) { profile ->
                    val brain = buildBrain(profile)
                    val modelFn = brain.chatWithToolsModel(
                        utterance = utterance,
                        history = history,
                        accessibilityConnected = accessibilityConnected(),
                        locationLabel = locationLabel,
                        webResearch = webResearch,
                        recentModuleActivity = recentModuleActivity,
                        persona = persona,
                        languageMode = languageMode,
                        lessonMemory = lessonMemory,
                        secrets = allPoolSecrets,
                        attachment = attachment,
                        spokenReply = false,
                        variantPromptOverlay = promptOverlay,
                    )
                    runner.run(modelFn)
                }
                return when (val outcome = exec.value) {
                    is AuditedNodeChatTurn.Outcome.Text ->
                        CascadeConversationReply(outcome.text, outcome.usage, tokens.snapshot())
                    AuditedNodeChatTurn.Outcome.Paused ->
                        CascadeConversationReply("", pausedForAudit = true)
                }
            } catch (error: Exception) {
                if (cancelled() || error is InterruptedException) throw InterruptedException()
                MarsDiagLog.cascadeConversationFailure(
                    stageTag, elapsedMillis(startedAt), error.javaClass.simpleName, httpStatus(error),
                )
                return CascadeConversationReply(failureMessage(error), displayUsage = tokens.snapshot(), failed = true)
            }
        }

        // Standard streaming / voice conversation path via ModelPoolRouter.
        val startedAt = clock.monotonicNanos()
        val needsVision = attachment is ChatAttachment.Image
        try {
            val exec = modelPoolRouter.execute(
                pool = pool,
                slot = slot,
                requiresTools = false,
                requiresVision = needsVision,
                emergencyKilled = cancelled,
            ) { profile ->
                val brain = buildBrain(profile)
                val backend = brain.voiceConversationBackend(
                    history = history,
                    onTextDelta = onTextDelta,
                    spokenReply = spokenReply,
                    accessibilityConnected = accessibilityConnected(),
                    attachment = attachment,
                    locationLabel = locationLabel,
                    webResearch = webResearch,
                    recentModuleActivity = recentModuleActivity,
                    persona = persona,
                    languageMode = languageMode,
                    lessonMemory = lessonMemory,
                    variantPromptOverlay = promptOverlay,
                )
                invokeConversationModel(taskId, clock, utterance, backend)
            }
            if (cancelled()) throw InterruptedException()
            val response = exec.value
            return CascadeConversationReply(
                checkNotNull(response.summary),
                response.usage,
                tokens.snapshot() ?: TokenUsageSnapshot.fromExact(response.usage),
            )
        } catch (error: Exception) {
            if (cancelled() || error is InterruptedException) throw InterruptedException()
            MarsDiagLog.cascadeConversationFailure(
                "CHAT_TURN", elapsedMillis(startedAt), error.javaClass.simpleName, httpStatus(error),
            )
            val usage = (error as? RefusedResponseWithUsageException)?.usage
            val text = when {
                error is ChatImageUnsupported || (needsVision && error is ModelPoolExhaustedException) ->
                    "当前云端模型不支持图片，请在设置中选择支持图片的模型，或改发文字。"
                else -> failureMessage(error)
            }
            return CascadeConversationReply(
                text,
                usage,
                tokens.snapshot() ?: TokenUsageSnapshot.fromExact(usage),
                failed = true,
            )
        }
    }

    private fun failureMessage(error: Throwable): String = when {
        causeChain(error).any { it is SocketTimeoutException } -> "云端文本回复超时，请重试。"
        error is ModelPoolExhaustedException -> error.message ?: "当前角色槽位模型均不可用，请稍后重试。"
        modelPoolRouter.classifyFailure(error).first == ModelPoolFailureKind.AUTH_401_403 ->
            "云端模型鉴权失败（HTTP 401/403），请检查 API Key 是否有效。"
        modelPoolRouter.classifyFailure(error).first == ModelPoolFailureKind.RATE_LIMIT_429 ->
            "云端模型请求触发限流（HTTP 429），请稍后重试或添加备选 Key。"
        CloudOutputFailure.fromDetail(causeChain(error).firstNotNullOfOrNull { it.message }) != null ->
            "云端文本模型没有返回可用的回复，请重试。"
        causeChain(error).any { it is RemoteMarsNodeHttpException } ->
            "远端受审节点暂不可达，请检查宿主机服务与连接状态。"
        causeChain(error).any { it is ConnectException || it is UnknownHostException || it is NoRouteToHostException } ->
            "无法连接云端模型服务，请检查网络或服务地址。"
        else -> "云端文本回复暂不可用，请稍后再试。"
    }

    private fun httpStatus(error: Throwable): Int? = causeChain(error).firstNotNullOfOrNull { cause ->
        Regex("\\bHTTP (\\d{3})\\b").find(cause.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun causeChain(error: Throwable): Sequence<Throwable> = generateSequence(error) { it.cause }.take(8)

    private fun elapsedMillis(startedAt: Long): Long =
        ((clock.monotonicNanos() - startedAt).coerceAtLeast(0L) / 1_000_000L)
}
