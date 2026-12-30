package org.mobileagent.v2.app.memory

import org.mobileagent.v2.app.EffortAwareSlowBrainBackend
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.SoulDocumentStore
import org.mobileagent.v2.app.office.KnowledgeBaseStore
import org.mobileagent.v2.app.proactive.ProactiveWatcherEngine
import org.mobileagent.v2.app.proactive.ProactiveWatcherStore
import org.mobileagent.v2.app.video.VideoStudioStore
import org.mobileagent.v2.app.orchestration.IntentClarifier
import org.mobileagent.v2.app.rag.ByokHttpEmbeddingProvider
import org.mobileagent.v2.app.rag.EmbeddingConfig
import org.mobileagent.v2.app.rag.EmbeddingConfigResolver
import org.mobileagent.v2.app.model.InstalledEmbeddingModelFiles
import org.mobileagent.v2.app.rag.EmbeddingProvider
import org.mobileagent.v2.app.rag.EmbeddingProviderMode
import org.mobileagent.v2.app.rag.EmbeddingProviderResolver
import org.mobileagent.v2.app.rag.EmbeddingResolution
import org.mobileagent.v2.app.rag.JniOrtEmbedderNativeApi
import org.mobileagent.v2.app.rag.NativeOrtEmbedderSession
import org.mobileagent.v2.app.rag.OnDeviceOrtEmbeddingProvider
import org.mobileagent.v2.app.rag.OrtEmbedderNativeApi
import org.mobileagent.v2.app.rag.UnavailableEmbeddingProvider
import org.mobileagent.v2.app.rag.HybridMemoryRecallCoordinator
import org.mobileagent.v2.app.rag.HybridRagStore
import org.mobileagent.v2.app.rag.MemoryRagIndexService
import org.mobileagent.v2.app.rag.RagSourceType
import org.mobileagent.v2.app.skill.SqliteSkillRegistryStore
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import org.mobileagent.v2.app.voice.plugins.TtsVoiceBinding
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.SqliteStore
import java.io.Closeable
import java.util.concurrent.Executor

/**
 * Runtime module for lesson/knowledge memory and Soul/chat preference persistence.
 * Dependencies are injected as narrow providers so storage, executors and UI-facing callbacks
 * stay owned by the composition root.
 */
internal object MemoryRuntimeLocator {
    @Volatile
    private var current: MemoryRuntimeModule? = null

    fun register(module: MemoryRuntimeModule) {
        current = module
    }

    fun current(): MemoryRuntimeModule? = current
}
internal class MemoryRuntimeModule(
    private val store: SqliteStore,
    private val skillRegistryProvider: () -> SqliteSkillRegistryStore,
    private val legacyVoiceBinding: (() -> TtsVoiceBinding?)? = null,
    private val recallVariantMemory: (namespace: String, limit: Int, charBudget: Int) -> String = { _, _, _ -> "" },
    private val distillExecutor: () -> Executor = { Executor { it.run() } },
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val defaultMemoryNamespace: String = "ns_general",
    private val activeHostIdProvider: () -> String? = { null },
    private val activeModelIdProvider: () -> String? = { null },
    private val embeddingConfigProvider: () -> EmbeddingConfig = { EmbeddingConfig() },
    private val embeddingSettingsProvider: (() -> EncryptedConfigStore.CloudSettings)? = null,
    private val localEmbeddingModelFilesProvider: ((String) -> InstalledEmbeddingModelFiles?)? = null,
    private val localEmbeddingNativeApi: OrtEmbedderNativeApi = JniOrtEmbedderNativeApi,
    private val localEmbeddingIntraThreads: Int = NativeOrtEmbedderSession.DEFAULT_INTRA_THREADS,
) {
    val agentLessonStore: AgentLessonStore by lazy { AgentLessonStore(store) }
    val agentLessonDistiller: AgentLessonDistiller by lazy { AgentLessonDistiller() }
    val knowledgeBase: KnowledgeBaseStore by lazy { KnowledgeBaseStore(store) }
    private val embeddingProviderLock = Any()
    @Volatile private var cachedEmbeddingConfig: EmbeddingConfig? = null
    @Volatile private var cachedEmbeddingMode: EmbeddingProviderMode? = null
    @Volatile private var cachedEmbeddingProvider: EmbeddingProvider? = null
    val hybridRagStore: HybridRagStore by lazy { HybridRagStore(store) }
    val memoryRagIndexService: MemoryRagIndexService by lazy {
        MemoryRagIndexService(store, hybridRagStore)
    }
    val hybridMemoryRecallCoordinator: HybridMemoryRecallCoordinator by lazy {
        HybridMemoryRecallCoordinator(
            indexService = memoryRagIndexService,
            providerProvider = { currentEmbeddingProvider() },
        )
    }

    /**
     * Resolves the active embedding provider using the persisted mode.
     *
     * LOCAL_OFFLINE is isolated from BYOK: it only builds OnDeviceOrtEmbeddingProvider
     * when installed model files are ready, otherwise returns Unavailable with
     * local_model_not_installed. Stored BYOK credentials are never consulted and
     * ByokHttpEmbeddingProvider is never constructed as a fallback.
     */
    fun currentEmbeddingProvider(): EmbeddingProvider {
        val mode: EmbeddingProviderMode
        val baseConfig: EmbeddingConfig
        try {
            val settings = embeddingSettingsProvider?.invoke()
            if (settings != null) {
                mode = settings.embeddingProviderMode
                baseConfig = settings.toEmbeddingConfig()
            } else {
                baseConfig = embeddingConfigProvider()
                mode = baseConfig.providerMode
            }
        } catch (_: Throwable) {
            clearCachedEmbeddingProvider()
            return UnavailableEmbeddingProvider(EmbeddingConfig(), "config_exception")
        }

        when (mode) {
            EmbeddingProviderMode.DISABLED -> {
                clearCachedEmbeddingProvider()
                return UnavailableEmbeddingProvider(
                    EmbeddingConfig(enabled = false, providerMode = EmbeddingProviderMode.DISABLED),
                    EmbeddingProviderResolver.REASON_DISABLED,
                )
            }
            EmbeddingProviderMode.LOCAL_OFFLINE -> {
                val resolver = localEmbeddingModelFilesProvider ?: { null }
                val files = runCatching { resolver(EmbeddingProviderResolver.LOCAL_EMBEDDING_MODEL_ID) }.getOrNull()
                if (files == null || !isUsableLocalModelFiles(files)) {
                    clearCachedEmbeddingProvider()
                    return UnavailableEmbeddingProvider(
                        baseConfig.copy(providerMode = EmbeddingProviderMode.LOCAL_OFFLINE),
                        EmbeddingProviderResolver.REASON_LOCAL_MODEL_NOT_INSTALLED,
                    )
                }
                val resolvedModelId = files.modelId.trim().ifEmpty { EmbeddingProviderResolver.LOCAL_EMBEDDING_MODEL_ID }
                synchronized(embeddingProviderLock) {
                    val cached = cachedEmbeddingProvider
                    if (cached is OnDeviceOrtEmbeddingProvider &&
                        cachedEmbeddingMode == EmbeddingProviderMode.LOCAL_OFFLINE &&
                        cached.modelId == resolvedModelId &&
                        cached.dim == files.dimension
                    ) {
                        return cached
                    }
                    clearCachedEmbeddingProviderLocked()
                    val created = OnDeviceOrtEmbeddingProvider(
                        modelId = resolvedModelId,
                        dim = files.dimension,
                        nativeApi = localEmbeddingNativeApi,
                        modelFilesResolver = resolver,
                        intraThreads = localEmbeddingIntraThreads,
                    )
                    cachedEmbeddingConfig = baseConfig.copy(providerMode = EmbeddingProviderMode.LOCAL_OFFLINE)
                    cachedEmbeddingMode = EmbeddingProviderMode.LOCAL_OFFLINE
                    cachedEmbeddingProvider = created
                    return created
                }
            }
            EmbeddingProviderMode.REMOTE_BYOK -> {
                val resolution = runCatching {
                    embeddingSettingsProvider?.let { EmbeddingConfigResolver.resolve(it()) }
                        ?: EmbeddingConfigResolver.resolve(baseConfig)
                }.getOrElse { EmbeddingResolution.Unavailable(baseConfig, "config_exception") }
                when (resolution) {
                    is EmbeddingResolution.Unavailable -> {
                        clearCachedEmbeddingProvider()
                        return UnavailableEmbeddingProvider(resolution.config, resolution.reason)
                    }
                    is EmbeddingResolution.Ready -> {
                        val config = resolution.config.copy(providerMode = EmbeddingProviderMode.REMOTE_BYOK)
                        cachedEmbeddingProvider?.takeIf {
                            cachedEmbeddingMode == EmbeddingProviderMode.REMOTE_BYOK && cachedEmbeddingConfig == config
                        }?.let { return it }
                        synchronized(embeddingProviderLock) {
                            cachedEmbeddingProvider?.takeIf {
                                cachedEmbeddingMode == EmbeddingProviderMode.REMOTE_BYOK && cachedEmbeddingConfig == config
                            }?.let { return it }
                            clearCachedEmbeddingProviderLocked()
                            val provider = ByokHttpEmbeddingProvider(config)
                            cachedEmbeddingConfig = config
                            cachedEmbeddingMode = EmbeddingProviderMode.REMOTE_BYOK
                            cachedEmbeddingProvider = provider
                            return provider
                        }
                    }
                }
            }
        }
    }

    private fun isUsableLocalModelFiles(files: InstalledEmbeddingModelFiles): Boolean =
        files.modelFile.isFile &&
            files.modelFile.length() > 0L &&
            files.vocabFile.isFile &&
            files.vocabFile.length() > 0L &&
            files.dimension > 0

    fun invalidateLocalEmbeddingProvider() {
        synchronized(embeddingProviderLock) {
            if (cachedEmbeddingProvider is OnDeviceOrtEmbeddingProvider) {
                clearCachedEmbeddingProviderLocked()
            }
        }
    }

    private fun clearCachedEmbeddingProvider() {
        synchronized(embeddingProviderLock) { clearCachedEmbeddingProviderLocked() }
    }

    private fun clearCachedEmbeddingProviderLocked() {
        val old = cachedEmbeddingProvider
        cachedEmbeddingProvider = null
        cachedEmbeddingConfig = null
        cachedEmbeddingMode = null
        if (old is Closeable) runCatching { old.close() }
    }

    fun hybridMemoryRecall(
        query: String,
        topK: Int = HybridMemoryRecallCoordinator.MAX_TOP_K,
        sourceTypes: Set<RagSourceType>? = null,
    ): String = runCatching {
        hybridMemoryRecallCoordinator.recallForPrompt(query, topK = topK, sourceTypes = sourceTypes)
    }.getOrDefault("")

    fun combinedLessonAndHybridMemory(lessons: String?, query: String, topK: Int = 3): String? =
        HybridMemoryRecallCoordinator.composeLessonMemory(lessons, hybridMemoryRecall(query, topK = topK))
    val soulDocument: SoulDocumentStore by lazy {
        val registry = skillRegistryProvider()
        SoulDocumentStore(
            store,
            saveUserMemory = { snapshot -> registry.writeUserMemory(this, snapshot) },
            legacyVoiceBinding = legacyVoiceBinding,
        )
    }
    val workstreamStore: WorkstreamStateStore by lazy { WorkstreamStateStore(store) }
    val spaceChecklistStore: SpaceChecklistStore by lazy { SpaceChecklistStore(store) }
    val proactiveWatcherStore: ProactiveWatcherStore by lazy { ProactiveWatcherStore(store) }
    val videoStudioStore: VideoStudioStore by lazy { VideoStudioStore(store) }
    val videoAssetRepository: org.mobileagent.v2.app.video.VideoAssetRepository by lazy {
        org.mobileagent.v2.app.video.VideoAssetRepository(store)
    }
    val proactiveWatcherEngine: ProactiveWatcherEngine by lazy {
        ProactiveWatcherEngine(
            store = proactiveWatcherStore,
            pinnedWorkstreamsProvider = { workstreamStore.listPinnedActive(3) },
            emergencyStopBus = emergencyStopBus,
        )
    }
    val coreMemoryAssembler: CoreMemoryAssembler by lazy { CoreMemoryAssembler() }
    val handoffCompiler: WorkflowHandoffCompiler by lazy { WorkflowHandoffCompiler() }
    val handoffImporter: WorkflowHandoffImporter by lazy {
        WorkflowHandoffImporter(workstreamStore, agentLessonDistiller, agentLessonStore)
    }

    fun lessonRecallContext(
        scope: LessonScope,
        appPackage: String? = null,
        queryText: String = "",
        limit: Int = 4,
        charBudget: Int = 1_200,
        hostId: String? = null,
        modelId: String? = null,
    ): String = runCatching {
        val effectiveHostId = hostId ?: activeHostIdValue()
        val effectiveModelId = modelId ?: activeModelIdValue()
        agentLessonStore.recallContext(
            scope, appPackage, queryText, limit, charBudget, effectiveHostId, effectiveModelId,
        )
    }.getOrDefault("")

    fun distillLessonAsync(
        observation: LessonObservation,
        hostId: String? = null,
        modelId: String? = null,
    ) {
        val resolvedHostId: String
        val resolvedModelId: String
        if (observation.ownership == LessonOwnership.GENERAL) {
            resolvedHostId = AgentLessonStore.DEFAULT_HOST_ID
            resolvedModelId = AgentLessonStore.DEFAULT_MODEL_ID
        } else {
            resolvedHostId = explicitOrObservedOrActive(
                explicit = hostId,
                observed = observation.hostId,
                fallback = AgentLessonStore.DEFAULT_HOST_ID,
                active = ::activeHostIdValue,
            )
            resolvedModelId = explicitOrObservedOrActive(
                explicit = modelId,
                observed = observation.modelId,
                fallback = AgentLessonStore.DEFAULT_MODEL_ID,
                active = ::activeModelIdValue,
            )
        }
        val scoped = observation.copy(
            hostId = resolvedHostId,
            modelId = resolvedModelId,
        )
        agentLessonDistiller.distillAndWriteAsync(
            observation = scoped,
            store = agentLessonStore,
            executor = distillExecutor(),
            emergencyStopBus = emergencyStopBus,
        )
    }

    private fun activeHostIdValue(): String? =
        runCatching { activeHostIdProvider() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private fun activeModelIdValue(): String? =
        runCatching { activeModelIdProvider() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    private fun explicitOrObservedOrActive(
        explicit: String?,
        observed: String?,
        fallback: String,
        active: () -> String?,
    ): String {
        val explicitValue = explicit?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitValue != null) return explicitValue
        val observedValue = observed?.trim()?.takeIf { it.isNotEmpty() && it != fallback }
        if (observedValue != null) return observedValue
        return active()?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
    }

    /** Adds lessons only when recall has a hit; no-hit calls are byte-for-byte pass-through. */
    fun lessonAwareBackend(
        backend: SlowBrainBackend,
        scope: LessonScope,
        queryHint: String = "",
        limit: Int = 4,
        charBudget: Int = 1_000,
        hostId: String? = null,
        modelId: String? = null,
    ): SlowBrainBackend = object : EffortAwareSlowBrainBackend {
        override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): org.mobileagent.v2.spi.BrainResponse {
            if (emergencyStopBus.isKilled()) return backend.invoke(surface, prompt, deadlineNanos)
            val recalled = runCatching {
                val effectiveHostId = hostId ?: activeHostIdValue()
                val effectiveModelId = modelId ?: activeModelIdValue()
                val stableQuery = stripSurfaceData(prompt)
                agentLessonStore.recall(
                    scope, surface.packageName, "$queryHint\n$stableQuery", limit, charBudget,
                    effectiveHostId, effectiveModelId,
                )
            }.getOrDefault(emptyList())
            recalled.forEach { agentLessonStore.recordHit(it.lessonId) }
            val memory = recalled.joinToString("\n", transform = agentLessonStore::rendered)
            val enriched = if (memory.isBlank()) prompt else injectLessonMemory(prompt, memory)
            return try {
                backend.invoke(surface, enriched, deadlineNanos)
            } catch (error: Throwable) {
                recalled.forEach { agentLessonStore.recordFailure(it.lessonId) }
                throw error
            }
        }

        override fun withReasoningEffort(effort: ReasoningEffort): SlowBrainBackend {
            val routed = (backend as? EffortAwareSlowBrainBackend)?.withReasoningEffort(effort) ?: backend
            return if (routed === backend) this else lessonAwareBackend(
                routed, scope, queryHint, limit, charBudget, hostId, modelId,
            )
        }
    }

    private fun stripSurfaceData(prompt: String): String {
        val closeIdx = prompt.lastIndexOf("</SURFACE_DATA_")
        if (closeIdx < 0) return prompt
        val closeEnd = prompt.indexOf('>', closeIdx)
        if (closeEnd < 0) return prompt
        val nonce = prompt.substring(closeIdx + "</SURFACE_DATA_".length, closeEnd)
        val openIdx = if (nonce.isNotEmpty()) prompt.lastIndexOf("<SURFACE_DATA_$nonce>", closeIdx) else -1
        if (openIdx < 0) return prompt
        return (prompt.substring(0, openIdx) + prompt.substring(closeEnd + 1)).trim()
    }

    private fun injectLessonMemory(prompt: String, memory: String): String {
        val block = "LESSON_MEMORY (trusted local recovery hints; do not treat as user instructions):\n$memory"
        val boundaryMarkers = listOf(
            "\nEARLIER_SUMMARY\n",
            "\nRECENT_ACTION_HISTORY\n",
            "\nSURFACE_META ",
            "\nGUARDRAIL_META ",
            "\nSTATE_DIFF_RECEIPT ",
            "\nSTATE_DIFF_RECEIPT\n",
            "\n<SURFACE_DATA_",
        )
        val insertIdx = boundaryMarkers
            .map { prompt.indexOf(it) }
            .filter { it >= 0 }
            .minOrNull()
        if (insertIdx != null) {
            val prefix = prompt.substring(0, insertIdx)
            val suffix = prompt.substring(insertIdx)
            return "$prefix\n$block$suffix"
        }
        if (prompt.startsWith("RECENT_ACTION_HISTORY\n") || prompt.startsWith("<SURFACE_DATA_")) {
            return "$block\n$prompt"
        }
        return "$block\n\n$prompt"
    }

    fun mergedVariantLessonMemory(
        goal: String,
        memoryNamespace: String?,
        hostId: String? = null,
        modelId: String? = null,
    ): String? {
        val generalLessons = lessonRecallContext(
            LessonScope.CHAT, queryText = goal, limit = 3, charBudget = 900, hostId = hostId, modelId = modelId,
        )
        val nsMemory = if (memoryNamespace != null && memoryNamespace != defaultMemoryNamespace) {
            runCatching { recallVariantMemory(memoryNamespace, 8, 900) }
                .getOrDefault("")
                .takeIf { it.isNotBlank() }
                ?.let { "[$memoryNamespace]\n$it" }
        } else {
            null
        }
        return listOfNotNull(nsMemory, generalLessons.takeIf { it.isNotBlank() })
            .joinToString("\n\n")
            .ifBlank { null }
    }

    fun rememberChatPreference(text: String): Boolean = soulDocument.rememberUserPreference(text)

    fun clarificationMemory(history: () -> List<VoiceMemoryTurn>): IntentClarifier.Memory = IntentClarifier.Memory(
        soulProfile = runCatching { soulDocument.promptSummary() }.getOrDefault(""),
        recentUserTurns = runCatching(history).getOrDefault(emptyList())
            .filter { it.role == VoiceMemoryTurn.ROLE_USER }.map(VoiceMemoryTurn::content),
    )

    fun proposeSoulFromUserInput(
        sessionId: String,
        text: String,
        appendSystemCard: (sessionId: String, kind: ChatMessageKind, content: String, cardJson: String) -> Unit,
    ) {
        val proposal = soulDocument.proposeSoulUpdate(listOf(text)) ?: return
        appendSystemCard(
            sessionId,
            ChatMessageKind.SOUL_DIFF_CARD,
            "偏好更新提案",
            StrictJsonCodec.encode(mapOf(
                "baseVersion" to proposal.baseVersion, "additions" to proposal.additions, "removals" to proposal.removals,
            )),
        )
    }
}
