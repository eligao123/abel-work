package org.mobileagent.v2.app.quant

import android.content.Context
import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.chat.CapabilityCardCodec
import org.mobileagent.v2.app.funnel.CasExperienceDistiller
import org.mobileagent.v2.app.funnel.CloudFlashBackend
import org.mobileagent.v2.app.funnel.FastBrainToolRegistry
import org.mobileagent.v2.app.funnel.LocalEmbeddedModelEngine
import org.mobileagent.v2.app.funnel.LocalIntentSentinel
import org.mobileagent.v2.app.funnel.LocalModelOrchestratorBackend
import org.mobileagent.v2.app.funnel.LocalModelState
import org.mobileagent.v2.app.funnel.MarsSelfStatusSnapshot
import org.mobileagent.v2.app.funnel.MarsSelfStorageInspector
import org.mobileagent.v2.app.funnel.OrchestratorBackend
import org.mobileagent.v2.app.funnel.PathwayExecutionMode
import org.mobileagent.v2.app.funnel.SemanticPathwayStore
import org.mobileagent.v2.app.model.LocalModelCategory
import org.mobileagent.v2.app.model.LocalModelPackageManager
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.offline.llm.OfflineLlmEmbeddedModelAdapter
import org.mobileagent.v2.app.offline.llm.OfflineLlmLifecycleManager
import org.mobileagent.v2.app.offline.llm.toOfflineLlmConfig
import org.mobileagent.v2.app.ui.input.MarsControlConfig
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.SqliteStore
import java.util.concurrent.Executor

internal enum class QuantBackendRoute {
    LOCAL_EMBEDDED,
    CLOUD_FLASH,
    FALLBACK_NONE,
}

/** Pure, Android-free policy decisions for quant backend routing and memory trimming. */
internal object QuantRuntimePolicy {
    const val TRIM_MEMORY_UI_HIDDEN_LEVEL = 20

    fun selectRoute(
        fastOrchestratorEnabled: Boolean,
        preferLocalModel: Boolean,
        localModelReady: Boolean,
        cloudConfigured: Boolean,
    ): QuantBackendRoute = when {
        !fastOrchestratorEnabled -> QuantBackendRoute.FALLBACK_NONE
        preferLocalModel && localModelReady -> QuantBackendRoute.LOCAL_EMBEDDED
        cloudConfigured -> QuantBackendRoute.CLOUD_FLASH
        else -> QuantBackendRoute.FALLBACK_NONE
    }

    fun shouldUnloadLocalModel(level: Int): Boolean = level >= TRIM_MEMORY_UI_HIDDEN_LEVEL
}

/**
 * Runtime module for quant gateway assembly, strategy/MKB lifecycle, L2 backend
 * selection and self-diagnostics helpers. The native gateway is only constructed
 * through its existing Java/Android constructor and is never bypassed here.
 */
internal class QuantRuntimeModule(
    private val appContext: Context,
    private val ioExecutorProvider: () -> Executor,
    private val clock: Clock,
    private val loadSettings: () -> EncryptedConfigStore.CloudSettings,
    private val budgetGuardFor: (EncryptedConfigStore.CloudSettings) -> BudgetAndUsageGuard,
    private val loadControl: () -> MarsControlConfig,
    private val activityBoard: CrossModuleActivityBoard,
    private val activeSessionId: () -> String?,
    private val appendReply: (sessionId: String, text: String, cardJson: String?) -> Unit,
    private val accessibilityConnected: () -> Boolean,
    private val elderCare: () -> Boolean,
    private val activeTaskRunning: () -> Boolean,
    private val isEmergencyStopped: () -> Boolean,
    private val storeProvider: () -> SqliteStore,
    private val auditProvider: () -> AuditLogStore,
) {
    val quantGateway: NativeQuantEngineGateway by lazy { NativeQuantEngineGateway(appContext) }
    val mkbImporter: MkbStreamImporter by lazy { MkbStreamImporter(quantGateway.vaultDir, quantGateway) }
    val strategyVersionStore: StrategyVersionStore by lazy { StrategyVersionStore(appContext) }
    val strategyDiffGenerator: CloudStrategyDiffGenerator by lazy {
        CloudStrategyDiffGenerator(
            sessionProvider = {
                val settings = loadSettings()
                CloudTuningSessionContext(
                    settings = settings,
                    budgetGuard = budgetGuardFor(settings),
                    clock = clock,
                    taskId = "quant-strategy-tuning",
                )
            },
        )
    }
    val strategyTuningOrchestrator: StrategyTuningOrchestrator by lazy {
        StrategyTuningOrchestrator(
            gateway = quantGateway,
            versionStore = strategyVersionStore,
            diffGenerator = strategyDiffGenerator,
        )
    }
    private val quantPanel = lazy {
        QuantPanelController(
            gateway = quantGateway,
            importer = mkbImporter,
            verifier = GoldenParityVerifier(quantGateway),
            ioExecutor = ioExecutorProvider(),
            ensureGoldenDataset = {
                mkbImporter.ensureAssetDataset(
                    assetManager = appContext.assets,
                    assetPath = "quant/golden_ma60.mkb",
                    datasetId = GoldenParityExpected.DATASET_ID,
                )
            },
            loadGoldenScript = {
                appContext.assets.open("quant/ma60.rhai")
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
            },
            versionStore = strategyVersionStore,
            tuningOrchestrator = strategyTuningOrchestrator,
            activityBoard = activityBoard,
            activitySessionId = { activeSessionId() },
            onTuningOutcome = { targetSessionId, state ->
                val sid = targetSessionId ?: activeSessionId() ?: return@QuantPanelController
                when (state) {
                    is TuningState.ReadyForReview -> {
                        val signalText = if (state.candidateSandbox.signalActive) "触发持仓信号" else "空仓/观望"
                        val body = buildString {
                            appendLine("本地 Rhai 策略候选已通过沙盒验测（${state.datasetId} / ${state.symbol}，耗时 ${state.candidateSandbox.elapsedMicros}µs，末根：$signalText）。")
                            appendLine("摘要：${state.summary}")
                            appendLine("```rhai")
                            appendLine(state.candidateScript.trim())
                            appendLine("```")
                            append("点击下方「量化对账面板」可采用或回滚；如需修改条件直接告诉我即可重新调优。")
                        }
                        appendReply(
                            sid,
                            body,
                            CapabilityCardCodec.encodeTimelineCapabilityCards(
                                listOf(MarsCapabilityCard.QUANT_RECONCILE),
                                explicitlyRequested = false,
                            ),
                        )
                    }
                    is TuningState.Failed -> {
                        appendReply(sid, "本地量化策略调优未完成：${state.lastFailureReason}", null)
                    }
                    else -> Unit
                }
            },
            listVaultDatasets = {
                quantGateway.vaultDir.listFiles { f -> f.isFile && f.name.endsWith(".mkb") }
                    .orEmpty()
                    .map { it.name.removeSuffix(".mkb") }
                    .sorted()
            },
        )
    }
    val quantController: QuantPanelController get() = quantPanel.value

    val localEmbeddedModelEngine: LocalEmbeddedModelEngine by lazy {
        val packageManager = LocalModelPackageManager(appContext)
        OfflineLlmEmbeddedModelAdapter(
            manager = OfflineLlmLifecycleManager.shared(appContext),
            modelsDir = java.io.File(appContext.filesDir, "models/llm"),
            activeConfigProvider = {
                packageManager.activeInstalledModel(LocalModelCategory.OFFLINE_LLM)?.toOfflineLlmConfig()
            },
        )
    }

    val selfStorageInspector: MarsSelfStorageInspector by lazy {
        val dbDir = runCatching { appContext.getDatabasePath("v2-kernel.db").parentFile }.getOrNull()
        val prefsDir = runCatching { java.io.File(appContext.applicationInfo.dataDir, "shared_prefs") }.getOrNull()
        MarsSelfStorageInspector(
            filesDir = appContext.filesDir,
            cacheDir = appContext.cacheDir,
            codeCacheDir = runCatching { appContext.codeCacheDir }.getOrNull(),
            databasesDir = dbDir,
            sharedPrefsDir = prefsDir,
            sqliteStore = storeProvider(),
            auditStore = auditProvider(),
        )
    }

    val semanticPathwayStore: SemanticPathwayStore by lazy { SemanticPathwayStore(storeProvider()) }

    val casExperienceDistiller: CasExperienceDistiller by lazy {
        CasExperienceDistiller(
            semanticPathwayStore,
            appVersionProvider = { packageName ->
                runCatching {
                    appContext.packageManager.getPackageInfo(packageName, 0).longVersionCode
                }.getOrDefault(0L)
            },
        )
    }

    fun pathwayExecutionMode(): PathwayExecutionMode =
        runCatching { loadControl().pathwayExecutionMode }
            .getOrDefault(PathwayExecutionMode.ACTIVE)

    fun selfStatusSnapshot(): MarsSelfStatusSnapshot {
        val settings = runCatching { loadSettings() }.getOrDefault(EncryptedConfigStore.CloudSettings())
        val control = runCatching { loadControl() }.getOrDefault(MarsControlConfig())
        val statsSummary = runCatching { semanticPathwayStore.stats().formatCompactLine() }.getOrNull()
        return MarsSelfStatusSnapshot(
            accessibilityConnected = accessibilityConnected(),
            elderCareMode = elderCare(),
            developerToolsEnabled = control.developerToolsEnabled,
            emergencyStopped = isEmergencyStopped(),
            mainModel = settings.model,
            mainEffort = settings.reasoningEffort.name,
            fastOrchestratorEnabled = control.fastOrchestratorEnabled,
            fastModel = settings.resolvedFlashModel(),
            fastEffort = settings.resolvedFlashEffort().name,
            localModelStateLabel = localEmbeddedModelEngine.inspectState().label,
            pathwayModeLabel = control.pathwayExecutionMode.label,
            activeTaskRunning = activeTaskRunning(),
            pathwayStatsSummary = statsSummary,
        )
    }

    val localIntentSentinel: LocalIntentSentinel by lazy {
        LocalIntentSentinel(
            storageInspector = selfStorageInspector,
            statusProvider = ::selfStatusSnapshot,
        )
    }

    val fastBrainToolRegistry: FastBrainToolRegistry by lazy {
        FastBrainToolRegistry(
            storageInspector = selfStorageInspector,
            statusProvider = ::selfStatusSnapshot,
            activityBoard = activityBoard,
        )
    }

    fun resolveL2OrchestratorBackend(
        settings: EncryptedConfigStore.CloudSettings,
        emergencyKilled: () -> Boolean,
        onUsageSnapshot: (TokenUsageSnapshot) -> Unit,
    ): OrchestratorBackend? {
        val control = runCatching { loadControl() }.getOrDefault(MarsControlConfig())
        val apiKey = settings.resolvedFlashApiKey()?.takeIf { it.isNotBlank() }
        val flashModel = settings.resolvedFlashModel().takeIf { it.isNotBlank() }
        val route = QuantRuntimePolicy.selectRoute(
            fastOrchestratorEnabled = control.fastOrchestratorEnabled,
            preferLocalModel = control.preferLocalEmbeddedModel,
            localModelReady = localEmbeddedModelEngine.inspectState() is LocalModelState.Loaded,
            cloudConfigured = apiKey != null && flashModel != null,
        )
        return when (route) {
            QuantBackendRoute.LOCAL_EMBEDDED -> LocalModelOrchestratorBackend(localEmbeddedModelEngine, emergencyKilled)
            QuantBackendRoute.CLOUD_FLASH -> CloudFlashBackend(
                endpointUrl = settings.resolvedFlashBaseUrl(),
                model = flashModel ?: return null,
                apiKey = apiKey ?: return null,
                clock = clock,
                effort = settings.flashReasoningEffort,
                emergencyKilled = emergencyKilled,
                onUsageSnapshot = onUsageSnapshot,
            )
            QuantBackendRoute.FALLBACK_NONE -> null
        }
    }

    fun evictQuantCacheIfCreated() {
        if (quantPanel.isInitialized()) quantPanel.value.evictNativeCache()
    }

    fun trimQuantCacheIfCreated(level: Int) {
        if (quantPanel.isInitialized()) quantPanel.value.onTrimMemory(level)
        if (QuantRuntimePolicy.shouldUnloadLocalModel(level)) {
            runCatching { localEmbeddedModelEngine.unloadModel() }
        }
    }
}