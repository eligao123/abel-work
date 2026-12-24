package org.mobileagent.v2.app.core

import android.content.Context
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import org.mobileagent.v2.app.AndroidSqliteStore
import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.app.BuildConfig
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.app.acp.AgyAcpBridgeClient
import org.mobileagent.v2.app.acp.AgyAcpBridgeSettings
import org.mobileagent.v2.app.acp.AgyAcpTurnPresentation
import org.mobileagent.v2.app.acp.AgyAcpTurnResult
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.chat.tool.CoreChatTools
import org.mobileagent.v2.app.chat.tool.GuiPlaybookToolItem
import org.mobileagent.v2.app.chat.tool.KnowledgeBaseToolMatch
import org.mobileagent.v2.app.chat.tool.LanguageNoteStore
import org.mobileagent.v2.app.compaction.CompactedSegmentStore
import org.mobileagent.v2.app.compaction.CompactedSegmentTool
import org.mobileagent.v2.app.compaction.InMemoryCompactedSegmentStore
import org.mobileagent.v2.app.compaction.SqliteCompactedSegmentStore
import org.mobileagent.v2.app.execution.ExecutionTools
import org.mobileagent.v2.app.execution.FileRemoteJobStore
import org.mobileagent.v2.app.execution.TrustedHostConfigStore
import org.mobileagent.v2.app.hook.AgentHookRegistry
import org.mobileagent.v2.app.hook.BuiltInAgentHooks
import org.mobileagent.v2.app.location.UserLocationProvider
import org.mobileagent.v2.app.model.AgentKeyPoolAllocator
import org.mobileagent.v2.app.model.LocalModelCategory
import org.mobileagent.v2.app.model.LocalModelPackageManager
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.ModelPoolRouter
import org.mobileagent.v2.app.model.ModelProviderPreset
import org.mobileagent.v2.app.model.ProviderModelSettings
import org.mobileagent.v2.app.office.KnowledgeBaseStore
import org.mobileagent.v2.app.offline.llm.OfflineLlmLifecycleManager
import org.mobileagent.v2.app.offline.llm.OfflineLocalChatFallback
import org.mobileagent.v2.app.offline.llm.toOfflineLlmConfig
import org.mobileagent.v2.app.research.HeadlessWebFetcher
import org.mobileagent.v2.app.runtime.RuntimeExecutorOwner
import org.mobileagent.v2.app.screen.AndroidScreenCaptureBridge
import org.mobileagent.v2.app.screen.ScreenCaptureMode
import org.mobileagent.v2.app.storage.AndroidWorkspaceStorageManager
import org.mobileagent.v2.app.swarm.MarsSwarmOrchestrator
import org.mobileagent.v2.app.teaching.GuiTeachingBlock
import org.mobileagent.v2.app.teaching.GuiTeachingRecorder
import org.mobileagent.v2.app.teaching.GuiTeachingStore
import org.mobileagent.v2.app.teaching.GuiTeachingTaskRecall
import org.mobileagent.v2.app.terminal.SearchProviderConfig
import org.mobileagent.v2.app.terminal.WorkstationWebTools
import org.mobileagent.v2.app.ui.input.LocalChatFallbackMode
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.variant.MarsVariantRuntime
import org.mobileagent.v2.app.variant.ModelPoolVariantFastRouterClient
import org.mobileagent.v2.app.variant.VariantSessionController
import org.mobileagent.v2.app.voice.CascadeTextConversation
import org.mobileagent.v2.app.world.WorldTransitionCasStore
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.SqliteStore

/** Pure, injectable helpers extracted from service assembly so they can be unit-tested without Android. */
internal object RuntimeServiceRules {
    data class SemanticAuditRecord(val record: AuditLogStore.Record, val sessionStatus: String)

    fun resolveModelKey(
        settings: ProviderModelSettings,
        storedProvider: (ModelProviderPreset) -> ProviderModelSettings?,
    ): ProviderModelSettings {
        if (settings.apiKey != null) return settings
        val stored = runCatching { storedProvider(settings.provider) }.getOrNull()
        return settings.copy(apiKey = stored?.takeIf { it.baseUrl == settings.baseUrl }?.apiKey)
    }

    fun saveModelPool(
        pool: ModelPoolConfig,
        save: (ModelPoolConfig) -> ModelPoolConfig,
        clearCooldowns: () -> Unit,
    ): ModelPoolConfig = save(pool).also { clearCooldowns() }

    fun shouldReleaseAgyAcpChat(previous: AgyAcpBridgeSettings, next: AgyAcpBridgeSettings): Boolean =
        next.enabled != previous.enabled || !next.sameConfiguration(previous)

    fun semanticRouterErrorAudit(
        code: String,
        detail: String,
        nowMs: Long,
        packageName: String,
    ): SemanticAuditRecord {
        val sessionId = Regex("""session_id=([a-zA-Z0-9-]{36})""")
            .find(detail)?.groupValues?.get(1) ?: "semantic-router-$nowMs"
        return SemanticAuditRecord(
            record = AuditLogStore.Record(
                sessionId = sessionId,
                step = 1,
                timestampMs = nowMs,
                packageName = packageName,
                rawBytes = 0,
                dehydratedBytes = 0,
                gate1Status = "SEMANTIC_ROUTER_ERROR",
                gate1Ms = 0L,
                slowBrainCalled = true,
                detail = "$code · ${detail.take(160)}",
                actionSummary = "SEMANTIC_ROUTER_ERROR · $code",
            ),
            sessionStatus = if (code == "SEMANTIC_ROUTER_CANCELLED") "CANCELLED" else "FAILED",
        )
    }
}

/**
 * Owns lazily-created stores, configuration, platform service adapters, and manual ACP bridge
 * state used by the runtime facade. All dependencies are injected as narrow providers/callbacks.
 */
internal class RuntimeServiceRegistry(
    private val appContext: Context?,
    private val executorOwner: RuntimeExecutorOwner,
    private val clock: Clock,
    private val elderCare: () -> Boolean = { false },
    private val remoteNodeOnline: () -> Boolean = { false },
    private val accessibilityAlive: () -> Boolean = { false },
    private val knowledgeBaseProvider: () -> KnowledgeBaseStore = { error("knowledgeBase unavailable") },
    private val userLocationProvider: () -> UserLocationProvider = { error("userLocationProvider unavailable") },
    private val activeSessionId: () -> String? = { null },
    private val assistantJobsProvider: () -> ConcurrentHashMap<String, ChatMessage> = { ConcurrentHashMap() },
    private val postToMain: (() -> Unit) -> Unit = { it() },
    private val renderLiveConversation: (String) -> Unit = {},
    private val appendChatReply: (String, String, String) -> Unit = { _, _, _ -> },
    private val notifyTimelineChanged: (String) -> Unit = {},
    private val auditProvider: () -> AuditLogStore = { error("audit unavailable") },
    private val emergencyKilled: () -> Boolean = { EmergencyStopBus.GLOBAL.isKilled() },
    private val agyAcpWorkerProvider: () -> Executor = { executorOwner.agyAcpWorker },
    private val agyAcpCleanupProvider: () -> Executor = { executorOwner.agyAcpCleanup },
    private val guiLease: GuiExecutionLease? = null,
    private val launcherPackages: () -> Set<String> = { emptySet() },
    private val configOverride: EncryptedConfigStore? = null,
    private val storeOverride: SqliteStore? = null,
) {
    val config: EncryptedConfigStore = configOverride ?: EncryptedConfigStore(appContext ?: error("appContext required"))

    /** Shared lifecycle hook registry for chat tools and workstation runs; audit output is sanitized. */
    val agentHookRegistry: AgentHookRegistry = BuiltInAgentHooks.defaultRegistry { event, summary ->
        MarsDiagLog.agentHook(event, summary)
    }

    val store: SqliteStore by lazy {
        storeOverride ?: AndroidSqliteStore(appContext ?: error("appContext required"))
    }

    val chatHistory by lazy { ChatHistoryStore(store) }
    val worldTransitions by lazy { WorldTransitionCasStore(store) }
    val guiTeachingStore by lazy { GuiTeachingStore(store) }
    val compactedSegmentStore: CompactedSegmentStore by lazy {
        appContext?.let { SqliteCompactedSegmentStore(it) } ?: InMemoryCompactedSegmentStore()
    }
    private val teachingRecorder = lazy { GuiTeachingRecorder(EmergencyStopBus.GLOBAL, android.os.SystemClock::uptimeMillis) }
    val guiTeachingRecorder get() = teachingRecorder.value

    fun guiTeachingRecall(goal: String): GuiTeachingTaskRecall =
        GuiTeachingTaskRecall(appContext?.packageName.orEmpty(), goal) { guiTeachingStore }

    fun cancelTeachingForTask() {
        if (teachingRecorder.isInitialized() && teachingRecorder.value.hasDraft) {
            teachingRecorder.value.abort(GuiTeachingBlock.BUSY)
        }
    }

    fun startGuiTeaching(goal: String): GuiTeachingBlock? {
        val service = Mode1AccessibilityService.current?.takeIf { it.isBound } ?: return GuiTeachingBlock.DISCONNECTED
        val lease = guiLease
        if (lease?.currentOwner() != null || service.taskPause != null) return GuiTeachingBlock.BUSY
        guiTeachingRecorder.start(title = goal, intentPattern = goal)?.let { return it }
        if (lease?.currentOwner() != null || service.taskPause != null || !service.isBound) {
            val reason = if (service.isBound) GuiTeachingBlock.BUSY else GuiTeachingBlock.DISCONNECTED
            guiTeachingRecorder.abort(reason)
            return reason
        }
        service.attachTeaching(guiTeachingRecorder, launcherPackages())
        return null
    }

    val trustedHostConfigStore: TrustedHostConfigStore by lazy {
        TrustedHostConfigStore(appContext ?: error("appContext required"))
    }
    val remoteJobStore: FileRemoteJobStore by lazy {
        val context = appContext ?: error("appContext required")
        FileRemoteJobStore(context.noBackupFilesDir.toPath().resolve("execution-jobs"))
    }

    private val executionToolsRef = java.util.concurrent.atomic.AtomicReference<ExecutionTools?>(null)
    val executionToolsInstance: ExecutionTools
        get() = executionToolsRef.get() ?: error("executionToolsInstance has not been initialized")
    fun setExecutionToolsInstance(tools: ExecutionTools) {
        executionToolsRef.set(tools)
    }

    val webFetcher: HeadlessWebFetcher =
        HeadlessWebFetcher(allowVpnFakeIp = { HeadlessWebFetcher.isVpnActive(appContext ?: error("appContext required")) })
    val workstationWebTools by lazy {
        WorkstationWebTools(
            fetcher = webFetcher,
            searchConfigProvider = {
                val s = config.load()
                SearchProviderConfig(s.webSearchProvider, s.webSearchBaseUrl, s.webSearchApiKey)
            },
        )
    }
    val modelPoolRouter = ModelPoolRouter()
    val languageNoteStore: LanguageNoteStore by lazy {
        MarsVariantRuntime.languageNoteStore(appContext ?: error("appContext required"))
    }
    internal fun newChatToolRegistry(): ChatToolRegistry = ChatToolRegistry(hookRegistry = agentHookRegistry)

    val chatToolRegistry: ChatToolRegistry by lazy {
        val context = appContext ?: error("appContext required")
        newChatToolRegistry().also { reg ->
            CoreChatTools.registerAll(
                registry = reg,
                remoteNodeOnline = remoteNodeOnline,
                accessibilityAlive = accessibilityAlive,
                screenProvider = { maxChars ->
                    Mode1AccessibilityService.current?.let { svc ->
                        val own = setOf(BuildConfig.APPLICATION_ID, context.packageName, svc.packageName)
                        AndroidScreenCaptureBridge.captureRepresentation(svc, ScreenCaptureMode.AUTO, ownPackages = own)?.let { rep ->
                            if (rep.pseudoJsx.length > maxChars) {
                                rep.copy(pseudoJsx = rep.pseudoJsx.take(maxChars), truncated = true)
                            } else {
                                rep
                            }
                        }
                    }
                },
                languageNoteStore = languageNoteStore,
                knowledgeBaseSearcher = { query, limit ->
                    knowledgeBaseProvider().search(queryText = query, topK = limit).map { hit ->
                        KnowledgeBaseToolMatch(
                            docTitle = hit.docTitle,
                            sectionLabel = hit.sectionLabel,
                            excerpt = hit.excerpt,
                            score = hit.score,
                        )
                    }
                },
                workspaceReader = { relPath, maxChars ->
                    AndroidWorkspaceStorageManager(context).readFile(relPath).bufferedReader().use { reader ->
                        val buf = CharArray(maxChars)
                        val count = reader.read(buf)
                        if (count <= 0) "" else String(buf, 0, count)
                    }
                },
                playbookLister = { query, limit ->
                    val q = query?.trim()?.lowercase()
                    guiTeachingStore.list()
                        .asSequence()
                        .filter { pb ->
                            q == null ||
                                pb.draft.title.lowercase().contains(q) ||
                                pb.draft.appPackage.lowercase().contains(q)
                        }
                        .take(limit)
                        .map { pb ->
                            GuiPlaybookToolItem(
                                playbookId = pb.playbookId,
                                title = pb.draft.title,
                                appPackage = pb.draft.appPackage,
                                stepCount = pb.draft.steps.size,
                                usageCount = pb.usageCount,
                            )
                        }
                        .toList()
                },
            )
            CompactedSegmentTool.register(reg, compactedSegmentStore)
        }
    }
    val variantFastRouterClient: ModelPoolVariantFastRouterClient by lazy {
        ModelPoolVariantFastRouterClient(
            poolProvider = config::loadModelPool,
            modelPoolRouter = modelPoolRouter,
            clock = clock,
            emergencyKilled = EmergencyStopBus.GLOBAL::isKilled,
        )
    }
    val variantSessionController: VariantSessionController by lazy {
        MarsVariantRuntime.sessionController(appContext ?: error("appContext required"))
    }

    fun loadModelPool(): ModelPoolConfig = config.loadModelPool()

    fun saveModelPool(pool: ModelPoolConfig): ModelPoolConfig =
        RuntimeServiceRules.saveModelPool(
            pool = pool,
            save = config::saveModelPool,
            clearCooldowns = modelPoolRouter::clearAllCooldowns,
        )

    val keyPoolAllocator: AgentKeyPoolAllocator by lazy {
        AgentKeyPoolAllocator(router = modelPoolRouter)
    }

    val swarmOrchestrator: MarsSwarmOrchestrator by lazy {
        MarsSwarmOrchestrator(
            allocator = keyPoolAllocator,
            clock = clock,
            chatToolRegistry = chatToolRegistry,
        )
    }

    val textConversation: CascadeTextConversation by lazy {
        val context = appContext
        val localLlmFallback = context?.let { ctx ->
            val appCtx = ctx.applicationContext ?: ctx
            val packageManager = LocalModelPackageManager(appCtx)
            val lifecycleManager = OfflineLlmLifecycleManager.shared(appCtx)
            OfflineLocalChatFallback(
                manager = lifecycleManager,
                configProvider = {
                    packageManager.activeInstalledModel(LocalModelCategory.OFFLINE_LLM)?.toOfflineLlmConfig()
                },
            )
        }
        val fallbackModeProvider: () -> LocalChatFallbackMode = if (context != null) {
            val appCtx = context.applicationContext ?: context
            { MarsControlPrefsStore.load(appCtx).offlineAsr.localChatFallbackMode }
        } else {
            { LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK }
        }
        CascadeTextConversation(
            clock, config, EmergencyStopBus.GLOBAL,
            accessibilityConnected = accessibilityAlive,
            userLocationProvider = userLocationProvider(),
            onHandoff = {},
            modelPoolRouter = modelPoolRouter,
            chatToolRegistry = chatToolRegistry,
            swarmOrchestrator = swarmOrchestrator,
            compactedSegmentStore = compactedSegmentStore,
            localLlmFallback = localLlmFallback,
            fallbackModeProvider = fallbackModeProvider,
        )
    }

    fun resolveModelKey(settings: ProviderModelSettings): ProviderModelSettings =
        RuntimeServiceRules.resolveModelKey(settings, config::loadProvider)

    private val agyAcpLock = Any()
    private var agyAcpSettings: AgyAcpBridgeSettings? = null
    private var agyAcpChat: AgyAcpBridgeClient? = null

    fun loadAgyAcp(): AgyAcpBridgeSettings = synchronized(agyAcpLock) {
        agyAcpSettings ?: config.loadAgyAcp().also { agyAcpSettings = it }
    }

    fun saveAgyAcp(settings: AgyAcpBridgeSettings) {
        synchronized(agyAcpLock) {
            val previous = loadAgyAcp()
            config.saveAgyAcp(settings)
            agyAcpSettings = settings
            if (RuntimeServiceRules.shouldReleaseAgyAcpChat(previous, settings)) releaseAgyAcpChatLocked()
        }
    }

    fun releaseAgyAcpChat() {
        synchronized(agyAcpLock) { releaseAgyAcpChatLocked() }
    }

    private fun releaseAgyAcpChatLocked() {
        agyAcpChat?.release()
        agyAcpChat = null
    }

    fun stopCurrentAgyAcpTurn(): Boolean = synchronized(agyAcpLock) {
        agyAcpChat?.stopCurrentTurn() == true
    }

    fun submitManualAgyAcp(text: String, sessionId: String): Boolean = synchronized(agyAcpLock) {
        val settings = runCatching(::loadAgyAcp).getOrNull() ?: return false
        if (!settings.enabled || activeSessionId() != sessionId || emergencyKilled()) return false
        if (text.contains(settings.token)) return false
        val client = agyAcpChat ?: AgyAcpBridgeClient(
            settings, EmergencyStopBus.GLOBAL, agyAcpWorkerProvider(), agyAcpCleanupProvider(),
        ).also { agyAcpChat = it }
        val id = UUID.randomUUID().toString()
        val draft = ChatMessage(
            id, sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT, "", null,
            System.currentTimeMillis(), isStreaming = true,
        )
        val reply = StringBuilder()
        val jobs = assistantJobsProvider()
        jobs[id] = draft
        val accepted = client.submit(text,
            beforePrompt = {
                checkNotNull(chatHistory.appendMessage(sessionId, ChatRole.USER, ChatMessageKind.TEXT, text))
                notifyTimelineChanged(sessionId)
            },
            onText = { delta ->
                val previousLength = reply.length
                if (previousLength < 24_000) reply.append(delta.take(24_000 - previousLength))
                if (previousLength < 4_000) {
                    val live = jobs.computeIfPresent(id) { _, current ->
                        current.copy(content = ChatHistoryStore.clean(reply.take(4_000).toString()))
                    }
                    if (live != null) postToMain { renderLiveConversation(sessionId) }
                }
            },
            onFinished = { result ->
                try {
                    when (result) {
                        is AgyAcpTurnResult.Done -> chatHistory.appendMessage(
                            sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT,
                            AgyAcpTurnPresentation.replyOrNotice(reply.toString()), messageId = id, usage = result.usage,
                        )
                        is AgyAcpTurnResult.Failed -> appendChatReply(sessionId, result.failure.message, id)
                        AgyAcpTurnResult.Stopped -> Unit
                    }
                } finally {
                    jobs.remove(id)
                    notifyTimelineChanged(sessionId)
                }
            },
        )
        if (!accepted) jobs.remove(id)
        else notifyTimelineChanged(sessionId)
        return accepted
    }

    fun recordSemanticRouterErrorAudit(code: String, detail: String) {
        val nowMs = System.currentTimeMillis()
        val auditRecord = RuntimeServiceRules.semanticRouterErrorAudit(
            code = code,
            detail = detail,
            nowMs = nowMs,
            packageName = appContext?.packageName.orEmpty(),
        )
        executorOwner.executors.uiDbExecutor.execute {
            runCatching {
                auditProvider().append(
                    record = auditRecord.record,
                    sessionStatus = auditRecord.sessionStatus,
                    actionExecuted = false,
                    summary = code,
                    updatedAtMs = nowMs,
                )
            }
        }
    }
}
