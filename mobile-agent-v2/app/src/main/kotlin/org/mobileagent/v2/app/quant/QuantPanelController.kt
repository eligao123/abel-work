package org.mobileagent.v2.app.quant

import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.CrossModuleActivityBoard.Module.BACKGROUND_CAPABILITY
import org.mobileagent.v2.app.CrossModuleActivityBoard.Status
import java.io.InputStream
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong

data class QuantPanelState(
    val parityRunning: Boolean = false,
    val parityReport: GoldenParityReport? = null,
    val parityError: String? = null,
    val importRunning: Boolean = false,
    val activeDatasetId: String = GoldenParityExpected.DATASET_ID,
    val activeSymbol: String = GoldenParityExpected.SYMBOL,
    val availableDatasets: List<String> = listOf(GoldenParityExpected.DATASET_ID),
    val datasetMeta: DatasetMeta? = null,
    val importError: String? = null,
    val sandboxRunning: Boolean = false,
    val localBacktestResult: QuantBacktestResult? = null,
    val localElapsedMs: Long? = null,
    val sandboxResult: QuantSandboxResult? = null,
    val sandboxError: String? = null,
    val cacheStatus: String? = null,
    val activeVersionId: String = StrategyVersionStore.BASELINE_VERSION_ID,
    val activeStrategyScript: String? = null,
    val snapshotCount: Int = 0,
    val previousVersionId: String? = null,
    val tuningState: TuningState = TuningState.Idle,
    val tuningNotice: String? = null,
    val tuningGoalDraft: String = "",
    val rhaiDraft: String = DEFAULT_RHAI_SCRIPT,
    val localDatasetIdDraft: String = "etf_daily_ma60",
    val localSymbolDraft: String = GoldenParityExpected.SYMBOL,
    val selectedTuningDatasetId: String = GoldenParityExpected.DATASET_ID,
) {
    companion object {
        const val DEFAULT_RHAI_SCRIPT =
            "if bar_count() < 60 {\n    false\n} else {\n    last_close() > ma(60)\n}"
    }
}

/**
 * Pure Kotlin state machine & async coordinator for the on-device Quant, Golden Parity,
 * and AI Strategy Diff -> Rhai Sandbox Verification UI.
 *
 * Lives inside `TaskRuntime` so in-flight tuning and `ReadyForReview` candidates survive
 * Android screen rotation without leaking any `Activity` reference.
 */
class QuantPanelController(
    private val gateway: QuantEngineGateway,
    private val importer: MkbStreamImporter,
    private val verifier: GoldenParityVerifier,
    private val ioExecutor: Executor,
    dispatchUi: (() -> Unit) -> Unit = { it() },
    private val ensureGoldenDataset: () -> DatasetMeta,
    private val loadGoldenScript: () -> String,
    onStateChanged: (QuantPanelState) -> Unit = {},
    private val versionStore: StrategyVersionStore? = null,
    private val tuningOrchestrator: StrategyTuningOrchestrator? = null,
    private val listVaultDatasets: () -> List<String> = { emptyList() },
    private val activityBoard: CrossModuleActivityBoard? = null,
    private val activitySessionId: () -> String? = { null },
    private val onTuningOutcome: ((sessionId: String?, state: TuningState) -> Unit)? = null,
) {
    private data class UiBinding(
        val token: Long,
        val dispatchUi: (() -> Unit) -> Unit,
        val listener: (QuantPanelState) -> Unit,
    )

    private val stateLock = Any()
    private val bindingTokens = AtomicLong(1L)
    @Volatile
    private var uiBinding: UiBinding? = UiBinding(1L, dispatchUi, onStateChanged)
    @Volatile
    private var current = QuantPanelState()

    fun state(): QuantPanelState = current

    /** Attaches a UI view listener (e.g. from `MainActivity.onCreate`) and immediately replays latest state. */
    fun attachUi(
        dispatchUi: (() -> Unit) -> Unit,
        listener: (QuantPanelState) -> Unit,
    ): Long {
        val token = bindingTokens.incrementAndGet()
        uiBinding = UiBinding(token, dispatchUi, listener)
        val snapshot = current
        dispatchUi { listener(snapshot) }
        return token
    }

    /** Detaches a UI listener on `Activity.onDestroy` so rotated activities are never retained. */
    fun detachUi(token: Long) {
        val currentBinding = uiBinding
        if (currentBinding != null && currentBinding.token == token) {
            uiBinding = null
        }
    }

    private fun updateState(transform: (QuantPanelState) -> QuantPanelState) {
        val next = synchronized(stateLock) {
            transform(current).also { current = it }
        }
        publishState(next)
    }

    private fun publishState(next: QuantPanelState) {
        val binding = uiBinding ?: return
        binding.dispatchUi { binding.listener(next) }
    }

    /** Updates draft/selection fields synchronously without echoing back into active inputs. */
    private fun updateDraftOnly(transform: (QuantPanelState) -> QuantPanelState) {
        synchronized(stateLock) {
            current = transform(current)
        }
    }

    fun updateTuningGoalDraft(draft: String) {
        updateDraftOnly { if (it.tuningGoalDraft == draft) it else it.copy(tuningGoalDraft = draft) }
    }

    fun updateRhaiDraft(draft: String) {
        updateDraftOnly { if (it.rhaiDraft == draft) it else it.copy(rhaiDraft = draft) }
    }

    fun updateLocalDatasetIdDraft(draft: String) {
        updateDraftOnly { if (it.localDatasetIdDraft == draft) it else it.copy(localDatasetIdDraft = draft) }
    }

    fun updateLocalSymbolDraft(draft: String) {
        updateDraftOnly { if (it.localSymbolDraft == draft) it else it.copy(localSymbolDraft = draft) }
    }

    fun updateSelectedTuningDataset(datasetId: String) {
        val clean = datasetId.trim()
        if (!DatasetIdValidator.isValid(clean)) return
        updateDraftOnly { state ->
            val merged = mergeDatasets(state.availableDatasets, listOf(clean))
            if (state.selectedTuningDatasetId == clean && state.availableDatasets == merged) state
            else state.copy(availableDatasets = merged, selectedTuningDatasetId = clean)
        }
    }

    /** Background bootstrap: initializes `v1_baseline` and discovers existing vault `.mkb` datasets. */
    fun initializeStrategyStoreAsync() {
        ioExecutor.execute {
            val discovered = runCatching { listVaultDatasets() }.getOrDefault(emptyList())
            val store = versionStore
            if (store == null) {
                if (discovered.isNotEmpty()) {
                    updateState { it.copy(availableDatasets = mergeDatasets(it.availableDatasets, discovered)) }
                }
                return@execute
            }
            runCatching {
                store.ensureBaselineInitialized(loadGoldenScript)
                val activeId = store.activeVersionId()
                val activeScript = store.activeScript()
                val snapshots = store.listSnapshots()
                val prevId = store.previousVersionId()
                updateState {
                    it.copy(
                        availableDatasets = mergeDatasets(it.availableDatasets, discovered),
                        activeVersionId = activeId,
                        activeStrategyScript = activeScript,
                        rhaiDraft = if (it.activeStrategyScript == null && it.rhaiDraft == QuantPanelState.DEFAULT_RHAI_SCRIPT) {
                            activeScript
                        } else {
                            it.rhaiDraft
                        },
                        snapshotCount = snapshots.size,
                        previousVersionId = prevId,
                    )
                }
            }.onFailure { err ->
                updateState { it.copy(tuningNotice = "策略库初始化异常 · ${formatSanitizedError(err)}") }
            }
        }
    }

    fun runGoldenParityCheck() {
        val sessionId = activitySessionId()
        updateState { it.copy(parityRunning = true, parityError = null) }
        ioExecutor.execute {
            try {
                val meta = ensureGoldenDataset()
                val script = loadGoldenScript()
                val report = verifier.verify(script = script)
                activityBoard?.record(
                    BACKGROUND_CAPABILITY, if (report.passed) Status.SUCCEEDED else Status.FAILED, "量化对账",
                    if (report.passed) "回测与沙盒结果均和基准一致。" else "回测或沙盒结果与基准存在差异。", sessionId,
                )
                updateState {
                    it.copy(
                        parityRunning = false,
                        parityReport = report,
                        parityError = null,
                        activeDatasetId = meta.datasetId,
                        activeSymbol = meta.symbols.firstOrNull() ?: GoldenParityExpected.SYMBOL,
                        availableDatasets = mergeDatasets(it.availableDatasets, listOf(meta.datasetId)),
                        datasetMeta = meta,
                        importError = null,
                    )
                }
            } catch (t: Throwable) {
                activityBoard?.record(BACKGROUND_CAPABILITY, Status.FAILED, "量化对账", "暂时无法完成对账。", sessionId)
                updateState {
                    it.copy(
                        parityRunning = false,
                        parityReport = null,
                        parityError = formatSanitizedError(t),
                    )
                }
            }
        }
    }

    fun importLocalDataset(datasetId: String, openStream: () -> InputStream) {
        updateState { it.copy(importRunning = true, importError = null) }
        ioExecutor.execute {
            try {
                val meta = openStream().use { stream ->
                    importer.importStream(stream, datasetId)
                }
                updateState {
                    it.copy(
                        importRunning = false,
                        activeDatasetId = meta.datasetId,
                        activeSymbol = meta.symbols.firstOrNull() ?: it.activeSymbol,
                        availableDatasets = mergeDatasets(it.availableDatasets, listOf(meta.datasetId)),
                        datasetMeta = meta,
                        importError = null,
                    )
                }
            } catch (t: Throwable) {
                updateState {
                    it.copy(
                        importRunning = false,
                        importError = formatSanitizedError(t),
                    )
                }
            }
        }
    }

    fun runRhaiSandbox(
        datasetId: String,
        symbol: String,
        script: String,
        maxOps: Long = GoldenParityExpected.MAX_OPS,
    ) {
        val sessionId = activitySessionId()
        val title = "策略沙盒 $symbol"
        updateState { it.copy(sandboxRunning = true, sandboxError = null) }
        ioExecutor.execute {
            try {
                val result = gateway.runRhaiOnDataset(datasetId, symbol, script, maxOps)
                activityBoard?.record(
                    BACKGROUND_CAPABILITY, Status.SUCCEEDED, title,
                    if (result.signalActive) "策略验证完成，最后一根行情触发信号。" else "策略验证完成，最后一根行情未触发信号。",
                    sessionId,
                )
                updateState {
                    it.copy(
                        sandboxRunning = false,
                        sandboxResult = result,
                        sandboxError = null,
                    )
                }
            } catch (t: Throwable) {
                activityBoard?.record(BACKGROUND_CAPABILITY, Status.FAILED, title, "策略未能通过沙盒运行。", sessionId)
                updateState {
                    it.copy(
                        sandboxRunning = false,
                        sandboxResult = null,
                        sandboxError = formatSanitizedError(t),
                    )
                }
            }
        }
    }

    /** Runs standard MA60 backtest + Rhai sandbox on an imported dataset to expose both 64-char parity digests. */
    fun runLocalDualParity(
        datasetId: String,
        symbol: String,
        script: String,
        maxOps: Long = GoldenParityExpected.MAX_OPS,
    ) {
        val sessionId = activitySessionId()
        val title = "量化双路对账 $symbol"
        updateState { it.copy(sandboxRunning = true, sandboxError = null) }
        ioExecutor.execute {
            try {
                val started = System.nanoTime()
                val backtest = gateway.runMa60Backtest(
                    datasetId = datasetId,
                    symbol = symbol,
                    params = GoldenParityExpected.STANDARD_PARAMS,
                )
                val sandbox = gateway.runRhaiOnDataset(
                    datasetId = datasetId,
                    symbol = symbol,
                    script = script,
                    maxOps = maxOps,
                )
                val elapsedMs = ((System.nanoTime() - started).coerceAtLeast(0L)) / 1_000_000L
                activityBoard?.record(
                    BACKGROUND_CAPABILITY, Status.SUCCEEDED, title, "回测和沙盒均已完成，共处理 ${backtest.barsEvaluated} 条行情。",
                    sessionId,
                )
                updateState {
                    it.copy(
                        sandboxRunning = false,
                        localBacktestResult = backtest,
                        localElapsedMs = elapsedMs,
                        sandboxResult = sandbox,
                        sandboxError = null,
                    )
                }
            } catch (t: Throwable) {
                activityBoard?.record(BACKGROUND_CAPABILITY, Status.FAILED, title, "回测或沙盒运行失败。", sessionId)
                updateState {
                    it.copy(
                        sandboxRunning = false,
                        localBacktestResult = null,
                        localElapsedMs = null,
                        sandboxResult = null,
                        sandboxError = formatSanitizedError(t),
                    )
                }
            }
        }
    }

    /** Executes the AI diff generation + Rhai sandbox auto-verification loop on [ioExecutor]. */
    fun startAiTuning(userGoal: String, datasetId: String, symbol: String) {
        startTuning(userGoal, datasetId, symbol)
    }

    internal fun startVoiceTuning(
        goal: String,
        canStart: () -> Boolean,
        canContinue: () -> Boolean,
        sessionId: String? = null,
    ): Boolean {
        val state = current
        return startTuning(goal, state.selectedTuningDatasetId, state.localSymbolDraft, canStart, canContinue, sessionId)
    }

    private fun startTuning(
        userGoal: String,
        datasetId: String,
        symbol: String,
        voiceAdmission: (() -> Boolean)? = null,
        canContinue: () -> Boolean = { true },
        sessionId: String? = activitySessionId(),
    ): Boolean {
        val orchestrator = tuningOrchestrator
        val store = versionStore
        if (orchestrator == null || store == null) {
            updateState {
                it.copy(
                    tuningState = TuningState.Failed(0, StrategyTuningOrchestrator.DEFAULT_MAX_ATTEMPTS, "策略调优引擎未配置", emptyList()),
                )
            }
            return false
        }
        val running = synchronized(stateLock) {
            if (current.tuningState is TuningState.Running ||
                (voiceAdmission != null && (!voiceAdmission() || !canContinue()))
            ) return false
            current.copy(
                tuningState = TuningState.Running(
                    attempt = 1,
                    maxAttempts = StrategyTuningOrchestrator.DEFAULT_MAX_ATTEMPTS,
                    phase = "正在准备策略基线与验证数据集…",
                ),
                tuningNotice = null,
            ).also { current = it }
        }
        publishState(running)
        val worker = Runnable {
            try {
                check(canContinue()) { "策略调优已急停" }
                store.ensureBaselineInitialized(loadGoldenScript)
                val targetDataset = datasetId.trim().ifEmpty { GoldenParityExpected.DATASET_ID }
                val targetMeta = if (targetDataset == GoldenParityExpected.DATASET_ID) {
                    ensureGoldenDataset()
                } else {
                    gateway.registerExisting(targetDataset)
                }
                val resolvedSymbol = symbol.trim().ifEmpty {
                    targetMeta.symbols.firstOrNull() ?: GoldenParityExpected.SYMBOL
                }
                updateState {
                    it.copy(
                        availableDatasets = mergeDatasets(it.availableDatasets, listOf(targetMeta.datasetId)),
                        activeVersionId = store.activeVersionId(),
                        activeStrategyScript = store.activeScript(),
                        snapshotCount = store.listSnapshots().size,
                        previousVersionId = store.previousVersionId(),
                    )
                }
                orchestrator.tune(
                    userGoal = userGoal,
                    datasetId = targetMeta.datasetId,
                    symbol = resolvedSymbol,
                ) { nextTuningState ->
                    check(canContinue()) { "策略调优已急停" }
                    updateState { it.copy(tuningState = nextTuningState) }
                    when (nextTuningState) {
                        is TuningState.ReadyForReview -> {
                            activityBoard?.record(
                                BACKGROUND_CAPABILITY, Status.PAUSED_FOR_HUMAN, userGoal,
                                "候选策略已通过沙盒验证，等你审阅。\n${nextTuningState.summary}", sessionId,
                            )
                            onTuningOutcome?.invoke(sessionId, nextTuningState)
                        }
                        is TuningState.Failed -> {
                            activityBoard?.record(
                                BACKGROUND_CAPABILITY, Status.FAILED, userGoal,
                                if (nextTuningState.budgetExhausted) "预算用完，策略未完成验证。" else "未得到通过验证的候选策略。",
                                sessionId,
                            )
                            onTuningOutcome?.invoke(sessionId, nextTuningState)
                        }
                        else -> Unit
                    }
                }
            } catch (t: Throwable) {
                val stopped = !canContinue()
                activityBoard?.record(
                    BACKGROUND_CAPABILITY, if (stopped) Status.BLOCKED else Status.FAILED, userGoal,
                    if (stopped) "策略调优已停止。" else "策略调优未能完成。", sessionId,
                )
                val reason = formatSanitizedError(t)
                val failed = TuningState.Failed(
                    attemptsTried = 0,
                    maxAttempts = StrategyTuningOrchestrator.DEFAULT_MAX_ATTEMPTS,
                    lastFailureReason = reason,
                    history = listOf(reason),
                )
                updateState {
                    it.copy(tuningState = failed)
                }
                if (!stopped) onTuningOutcome?.invoke(sessionId, failed)
            }
        }
        return try {
            ioExecutor.execute(worker)
            true
        } catch (_: RejectedExecutionException) {
            activityBoard?.record(BACKGROUND_CAPABILITY, Status.FAILED, userGoal, "策略调优未能启动。", sessionId)
            updateState {
                it.copy(tuningState = TuningState.Failed(
                    0, StrategyTuningOrchestrator.DEFAULT_MAX_ATTEMPTS, "策略调优后台任务无法启动", emptyList(),
                ))
            }
            false
        }
    }

    /** Human-approved promotion: writes candidate snapshot and atomically updates `active.rhai`. */
    fun promoteReviewedCandidate() {
        val review = current.tuningState as? TuningState.ReadyForReview ?: return
        val orchestrator = tuningOrchestrator ?: return
        val store = versionStore ?: return
        ioExecutor.execute {
            try {
                val promoted = orchestrator.promoteApprovedCandidate(review)
                val snapshots = store.listSnapshots()
                val prevId = store.previousVersionId()
                updateState {
                    it.copy(
                        activeVersionId = promoted.versionId,
                        activeStrategyScript = review.candidateScript,
                        rhaiDraft = review.candidateScript,
                        snapshotCount = snapshots.size,
                        previousVersionId = prevId,
                        tuningState = TuningState.Idle,
                        tuningNotice = "已采用并晋级为激活策略 ${promoted.versionId}（sandbox=${promoted.sandboxParitySha256?.take(12)}…）",
                    )
                }
            } catch (t: Throwable) {
                updateState { it.copy(tuningNotice = "晋级失败 · ${formatSanitizedError(t)}") }
            }
        }
    }

    /** Discards the current candidate or failure view without modifying `active.rhai`. */
    fun discardReviewedCandidate() {
        updateState {
            it.copy(
                tuningState = TuningState.Idle,
                tuningNotice = "已丢弃候选策略，当前激活版本保持 ${it.activeVersionId}",
            )
        }
    }

    /** Atomically rolls back `active.rhai` to the most recent prior snapshot. */
    fun rollbackToPreviousVersion() {
        val orchestrator = tuningOrchestrator ?: return
        val store = versionStore ?: return
        ioExecutor.execute {
            try {
                val prevId = store.previousVersionId()
                if (prevId == null) {
                    updateState { it.copy(tuningNotice = "暂无可回退的历史版本") }
                    return@execute
                }
                val restored = orchestrator.rollbackTo(prevId)
                val restoredScript = store.activeScript()
                val snapshots = store.listSnapshots()
                val nextPrev = store.previousVersionId()
                updateState {
                    it.copy(
                        activeVersionId = restored.versionId,
                        activeStrategyScript = restoredScript,
                        rhaiDraft = restoredScript,
                        snapshotCount = snapshots.size,
                        previousVersionId = nextPrev,
                        tuningState = TuningState.Idle,
                        tuningNotice = "已原子回退至历史版本 ${restored.versionId}",
                    )
                }
            } catch (t: Throwable) {
                updateState { it.copy(tuningNotice = "回退失败 · ${formatSanitizedError(t)}") }
            }
        }
    }

    fun evictNativeCache(reason: String = "已手动释放 Rust 原生内存缓存") {
        ioExecutor.execute {
            runCatching { gateway.evictCache() }
            updateState { it.copy(cacheStatus = reason) }
        }
    }

    /**
     * Responds to Android `ComponentCallbacks2.onTrimMemory(level)`.
     * Evicts the native Rust heap cache whenever `level >= TRIM_MEMORY_RUNNING_LOW (10)`
     * (which includes `TRIM_MEMORY_RUNNING_LOW`, `TRIM_MEMORY_RUNNING_CRITICAL`,
     * `TRIM_MEMORY_UI_HIDDEN`, and background trim levels).
     */
    fun onTrimMemory(level: Int) {
        if (level >= TRIM_MEMORY_EVICT_THRESHOLD) {
            evictNativeCache("系统内存回收 (level=$level)，已释放 Rust 原生缓存")
        }
    }

    private fun mergeDatasets(existing: List<String>, additions: List<String>): List<String> =
        (existing + additions)
            .filter { DatasetIdValidator.isValid(it) }
            .distinct()

    companion object {
        /** Matches `ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW` (10) and covers `TRIM_MEMORY_UI_HIDDEN` (20). */
        const val TRIM_MEMORY_EVICT_THRESHOLD = 10

        fun formatSanitizedError(error: Throwable): String = when (error) {
            is QuantGatewayException -> "${error.code.name} · ${error.userMessage}"
            is BudgetExhaustedTuningException -> "BUDGET_EXHAUSTED · ${error.detail}"
            else -> {
                val kind = error::class.simpleName ?: "Error"
                val detail = error.message
                    ?.replace(Regex("/[^\\s:]+"), "[PATH]")
                    ?.replace(Regex("[\\r\\n\\t]+"), " ")
                    ?.trim()
                    ?.take(120)
                    .orEmpty()
                if (detail.isBlank()) kind else "$kind · $detail"
            }
        }
    }
}
