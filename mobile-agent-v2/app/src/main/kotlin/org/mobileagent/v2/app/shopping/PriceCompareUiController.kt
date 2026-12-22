package org.mobileagent.v2.app.shopping

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.GuiExecutionLease
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** High-level execution phase projected to the parallel price-comparison UI card. */
enum class PriceCompareUiPhase {
    IDLE,
    RUNNING,
    COMPLETED,
    YIELDED_FOR_HUMAN,
    CANCELLED,
    HALTED_EMERGENCY_STOP,
    DEGRADED_GUI_UNAVAILABLE,
    GUI_BUSY,
    NO_INSTALLED_PLATFORMS,
}

/** UI badge snapshot for a single shopping platform. */
data class PlatformStatusBadge(
    val platformId: String,
    val platformName: String,
    val status: PlatformStatus,
    val badgeText: String,
    val stepsUsed: Int,
    val quoteCount: Int,
    val statusNote: String,
)

/** Projected quote row ready for rendering in the comparison blackboard card. */
data class PriceCompareQuoteRow(
    val rank: Int,
    val platformId: String,
    val platformName: String,
    val shopOrChannel: String,
    val displayPrice: String,
    val priceYuan: Double,
    val rawSpec: String,
    val unitPriceLabel: String?,
    val specNeedsVerification: Boolean,
    val titleSummary: String,
    val formattedLine: String,
)

/** Explicit human handoff / fail-closed barrier prompt projected to the user. */
data class PriceCompareBarrierNotice(
    val platformId: String,
    val platformName: String,
    val barrier: ShoppingBarrierKind,
    val verdict: ShoppingPolicyVerdict,
    val reasonCode: String,
    val userPrompt: String,
)

/** Immutable UI state snapshot emitted by [PriceCompareUiController]. */
data class PriceCompareUiState(
    val phase: PriceCompareUiPhase = PriceCompareUiPhase.IDLE,
    val isRunning: Boolean = false,
    val query: String = "",
    val queryDraft: String = "",
    val isCardExpanded: Boolean = false,
    val selectedPlatformIds: Set<String> = emptySet(),
    val statusLine: String = "未启动平行比价（仅只读比价，绝不自动下单或付款）",
    val completedPlatformCount: Int = 0,
    val totalPlatformCount: Int = 0,
    val platformBadges: List<PlatformStatusBadge> = emptyList(),
    val rankedQuotes: List<PriceCompareQuoteRow> = emptyList(),
    val unverifiedSpecCount: Int = 0,
    val barrierNotices: List<PriceCompareBarrierNotice> = emptyList(),
    val requiresHumanHandoff: Boolean = false,
    val sessionTainted: Boolean = false,
    val taintedIsolatedCount: Int = 0,
    val summaryMarkdown: String = "",
)

/**
 * Pure-Kotlin, thread-safe UI state controller driving [ParallelPriceCompareRunner] asynchronously
 * in the background, projecting live [PriceCompareBlackboard] progress, unit-price-sorted quotes,
 * `[规格待核对]` labels, and explicit CAPTCHA / login-wall / checkout handoff prompts.
 *
 * Strictly read-only price comparison: supports cancellation and [EmergencyStopBus] halt at any
 * time and never autonomously places orders or submits payments.
 */
class PriceCompareUiController(
    private val runner: ParallelPriceCompareRunner,
    private val ioExecutor: Executor,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    val availablePlatforms: List<PriceComparePlatformTarget> = DEFAULT_PLATFORMS,
    private val progressPollIntervalMs: Long = DEFAULT_PROGRESS_POLL_INTERVAL_MS,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val guiLease: GuiExecutionLease = GuiExecutionLease(),
    private val isPlatformInstalled: (PriceComparePlatformTarget) -> Boolean = { true },
) {
    private data class UiSubscriber(
        val token: Long,
        val dispatchUi: (() -> Unit) -> Unit,
        val listener: (PriceCompareUiState) -> Unit,
    )

    private val lock = Any()
    private val nextToken = AtomicLong(1L)
    private val runGeneration = AtomicLong(0L)
    private val subscribers = linkedMapOf<Long, UiSubscriber>()

    @Volatile
    private var activeWorkerThread: Thread? = null

    @Volatile
    private var activePollerStopFlag: AtomicBoolean? = null

    private var activeLease: GuiExecutionLease.Token? = null

    private var state: PriceCompareUiState = PriceCompareUiState(
        selectedPlatformIds = availablePlatforms.map { it.platformId }.toSet(),
    )

    private val emergencyListener: () -> Unit = {
        if (emergencyStopBus.isKilled()) {
            handleExternalEmergencyStop()
        }
    }

    init {
        emergencyStopBus.addListener(emergencyListener)
    }

    /** Returns the latest immutable UI snapshot. */
    fun currentState(): PriceCompareUiState = synchronized(lock) { state }

    /** Attaches a UI observer and delivers the current snapshot immediately. */
    fun attachUi(
        dispatchUi: (() -> Unit) -> Unit,
        listener: (PriceCompareUiState) -> Unit,
    ): Long {
        val token = nextToken.getAndIncrement()
        val snapshot = synchronized(lock) {
            subscribers[token] = UiSubscriber(token, dispatchUi, listener)
            state
        }
        dispatchUi { listener(snapshot) }
        return token
    }

    fun detachUi(token: Long) {
        synchronized(lock) {
            subscribers.remove(token)
        }
    }

    fun release() {
        emergencyStopBus.removeListener(emergencyListener)
        cancelComparison(triggerEmergencyStop = false)
        synchronized(lock) {
            subscribers.clear()
        }
    }

    fun togglePlatformSelection(platformId: String, selected: Boolean) {
        val updated = synchronized(lock) {
            val next = state.selectedPlatformIds.toMutableSet()
            if (selected) next.add(platformId) else next.remove(platformId)
            state = state.copy(selectedPlatformIds = next)
            state
        }
        notifySubscribers(updated)
    }

    /** Persists the user's product query draft across Activity configuration changes / DeX docking. */
    fun updateQueryDraft(draft: String) {
        synchronized(lock) {
            if (state.queryDraft == draft) return
            state = state.copy(queryDraft = draft)
        }
    }

    /** Persists collapsible card expansion state across Activity configuration changes / DeX docking. */
    fun setCardExpanded(expanded: Boolean) {
        val updated = synchronized(lock) {
            if (state.isCardExpanded == expanded) return
            state = state.copy(isCardExpanded = expanded)
            state
        }
        notifySubscribers(updated)
    }

    /**
     * Starts an asynchronous multi-platform price comparison session on [ioExecutor].
     * Returns `false` if input is invalid, another run is active, or emergency stop is engaged.
     */
    fun startComparison(
        query: String,
        platforms: List<PriceComparePlatformTarget>? = null,
        budget: PriceCompareBudgetConfig = PriceCompareBudgetConfig(),
        canStart: () -> Boolean = { true },
    ): Boolean {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return refuseStart(cleanQuery, "请输入要比价的商品名称")
        if (!canStart()) return false
        if (emergencyStopBus.isKilled()) return refuseEmergencyStart(cleanQuery)

        val targets = synchronized(lock) {
            if (state.isRunning) return false
            platforms?.takeIf { it.isNotEmpty() }
                ?: availablePlatforms.filter { it.platformId in state.selectedPlatformIds }.ifEmpty { availablePlatforms }
        }.distinctBy { it.platformId }
        if (targets.isEmpty()) return refuseStart(cleanQuery, "请至少选择一个电商平台")

        val sessionId = "pc-${UUID.randomUUID().toString().take(8)}"
        val lease = guiLease.tryAcquire(GuiExecutionLease.Owner.PRICE_COMPARE, sessionId)
            ?: return if (emergencyStopBus.isKilled()) refuseEmergencyStart(cleanQuery)
            else refuseStart(cleanQuery, GuiExecutionLease.BUSY_MESSAGE, PriceCompareUiPhase.GUI_BUSY)
        var submitted = false
        try {
            if (!runner.isGuiAvailable()) {
                if (emergencyStopBus.isKilled()) return refuseEmergencyStart(cleanQuery)
                return refuseStart(cleanQuery, GUI_UNAVAILABLE_MESSAGE, PriceCompareUiPhase.DEGRADED_GUI_UNAVAILABLE)
            }

            val uninstalled = targets.filterNot(isPlatformInstalled).mapTo(mutableSetOf()) { it.platformId }
            val runnableCount = targets.size - uninstalled.size
            val badges = targets.map { target ->
                val skipped = target.platformId in uninstalled
                val status = if (skipped) PlatformStatus.SKIPPED_NOT_INSTALLED else PlatformStatus.PENDING
                PlatformStatusBadge(
                    platformId = target.platformId,
                    platformName = target.platformName,
                    status = status,
                    badgeText = formatPlatformBadge(target.platformName, status, 0, 0),
                    stepsUsed = 0,
                    quoteCount = 0,
                    statusNote = if (skipped) "未安装跳过" else "等待排队",
                )
            }
            if (emergencyStopBus.isKilled() || !guiLease.isHeld(lease)) return refuseEmergencyStart(cleanQuery)
            if (runnableCount == 0) {
                return refuseStart(
                    cleanQuery, "所选平台均未安装，请安装电商应用或更换平台",
                    PriceCompareUiPhase.NO_INSTALLED_PLATFORMS, badges,
                )
            }

            val request = PriceCompareRequest(
                sessionId = sessionId,
                query = cleanQuery,
                platforms = targets,
                budget = budget,
                nowEpochMs = nowEpochMs(),
                uninstalledPlatformIds = uninstalled,
            )
            val (gen, runningState) = synchronized(lock) {
                if (emergencyStopBus.isKilled() || !guiLease.isHeld(lease) || state.isRunning || !canStart()) return false
                activeLease = lease
                state = PriceCompareUiState(
                    phase = PriceCompareUiPhase.RUNNING,
                    isRunning = true,
                    query = cleanQuery,
                    queryDraft = cleanQuery,
                    isCardExpanded = state.isCardExpanded,
                    selectedPlatformIds = targets.map { it.platformId }.toSet(),
                    statusLine = "正在后台平行比价「$cleanQuery」（0/$runnableCount 平台完成）" + skippedNote(badges),
                    totalPlatformCount = runnableCount,
                    platformBadges = badges,
                )
                runGeneration.incrementAndGet() to state
            }
            notifySubscribers(runningState)
            ioExecutor.execute { runComparison(request, gen, lease) }
            submitted = true
            return true
        } catch (_: Exception) {
            val failed = synchronized(lock) {
                if (activeLease === lease) activeLease = null
                if (!guiLease.isHeld(lease) || emergencyStopBus.isKilled()) return false
                state = state.copy(
                    phase = PriceCompareUiPhase.CANCELLED,
                    isRunning = false,
                    statusLine = "启动平行比价失败，请稍后重试",
                )
                state
            }
            notifySubscribers(failed)
            return false
        } finally {
            if (!submitted) guiLease.release(lease)
        }
    }

    private fun runComparison(request: PriceCompareRequest, gen: Long, lease: GuiExecutionLease.Token) {
        val stopPolling = AtomicBoolean(false)
        var poller: Thread? = null
        fun canContinue(): Boolean = runGeneration.get() == gen && guiLease.isHeld(lease) && !emergencyStopBus.isKilled()
        try {
            synchronized(lock) {
                if (!canContinue()) return
                activeWorkerThread = Thread.currentThread()
                activePollerStopFlag = stopPolling
            }
            poller = startProgressPollerIfEnabled(gen, request.sessionId, stopPolling)
            val result = guiLease.withToken(lease) { runner.run(request, ::canContinue) }
            val projected = projectFinalResult(request.query, request.platforms, result)
            val finalState = synchronized(lock) {
                if (!canContinue()) return@synchronized null
                state = projected.copy(
                    queryDraft = state.queryDraft.ifEmpty { request.query },
                    isCardExpanded = state.isCardExpanded,
                )
                state
            }
            finalState?.let(::notifySubscribers)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            applyCancellationStateIfCurrent(gen, request, emergencyStopBus.isKilled())
        } catch (error: Exception) {
            val errState = synchronized(lock) {
                if (!canContinue()) return@synchronized null
                state = state.copy(
                    phase = PriceCompareUiPhase.CANCELLED,
                    isRunning = false,
                    statusLine = "平行比价异常中止（${error::class.simpleName}）",
                )
                state
            }
            errState?.let(::notifySubscribers)
        } finally {
            stopPolling.set(true)
            poller?.interrupt()
            synchronized(lock) {
                if (activePollerStopFlag === stopPolling) activePollerStopFlag = null
                if (activeWorkerThread === Thread.currentThread()) activeWorkerThread = null
                if (activeLease === lease) activeLease = null
            }
            guiLease.release(lease)
        }
    }

    private fun refuseEmergencyStart(query: String): Boolean =
        refuseStart(query, "急停已激活（HALTED_USER_KILL），拒绝启动平行比价", PriceCompareUiPhase.HALTED_EMERGENCY_STOP)

    private fun refuseStart(
        query: String,
        message: String,
        phase: PriceCompareUiPhase? = null,
        badges: List<PlatformStatusBadge> = emptyList(),
    ): Boolean {
        val updated = synchronized(lock) {
            if (state.isRunning) return false
            state = if (phase == null) state.copy(statusLine = message) else PriceCompareUiState(
                phase = phase,
                query = query,
                queryDraft = query,
                isCardExpanded = state.isCardExpanded,
                selectedPlatformIds = state.selectedPlatformIds,
                statusLine = message + skippedNote(badges),
                platformBadges = badges,
            )
            state
        }
        notifySubscribers(updated)
        return false
    }

    /**
     * Projects the current thread-safe [PriceCompareBlackboard] snapshot into UI state while a run
     * is in progress (useful for live UI updates and deterministic unit testing).
     */
    fun refreshProgressFromBlackboard(): PriceCompareUiState {
        val liveSummary = runner.blackboard.buildSummary()
        val updated = synchronized(lock) {
            if (!state.isRunning || liveSummary.sessionId != activeLease?.sessionId) return@synchronized state
            val projected = projectLiveSummary(
                current = state,
                summary = liveSummary,
            )
            if (projected == state) return@synchronized state
            state = projected
            state
        }
        notifySubscribers(updated)
        return updated
    }

    /**
     * Cancels any active parallel price-comparison session cleanly while preserving clean quotes
     * already collected on the blackboard. Optionally fires global [EmergencyStopBus].
     */
    fun cancelComparison(triggerEmergencyStop: Boolean = false) {
        if (triggerEmergencyStop) emergencyStopBus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        val updated = synchronized(lock) {
            runGeneration.incrementAndGet()
            activePollerStopFlag?.set(true)
            activeWorkerThread?.interrupt()
            val liveSummary = runCatching { runner.blackboard.buildSummary() }.getOrNull()
                ?.takeIf { it.sessionId == activeLease?.sessionId }
            if (activeWorkerThread == null) {
                activeLease?.let(guiLease::release)
                activeLease = null
            }
            val phase = if (triggerEmergencyStop || emergencyStopBus.isKilled()) {
                PriceCompareUiPhase.HALTED_EMERGENCY_STOP
            } else {
                PriceCompareUiPhase.CANCELLED
            }
            val quotes = liveSummary?.let { projectQuotes(it.rankedCleanQuotes) } ?: state.rankedQuotes
            val badges = liveSummary?.takeIf { it.platformSnapshots.isNotEmpty() }
                ?.let { projectPlatformBadges(it.platformSnapshots) }
                ?: state.platformBadges
            val completed = completedCount(badges)
            state = state.copy(
                phase = phase,
                isRunning = false,
                completedPlatformCount = completed,
                platformBadges = badges,
                rankedQuotes = quotes,
                unverifiedSpecCount = quotes.count { it.specNeedsVerification },
                summaryMarkdown = liveSummary?.renderedMarkdown ?: state.summaryMarkdown,
                statusLine = if (phase == PriceCompareUiPhase.HALTED_EMERGENCY_STOP) {
                    "平行比价已急停（HALTED_USER_KILL · 零自动下单）"
                } else {
                    "已停止平行比价（已收集 ${quotes.size} 条清洁报价 · 零自动下单）"
                },
            )
            state
        }
        notifySubscribers(updated)
    }

    private fun handleExternalEmergencyStop() {
        val running = synchronized(lock) { state.isRunning }
        if (running) {
            cancelComparison(triggerEmergencyStop = false)
        } else {
            val updated = synchronized(lock) {
                if (state.phase == PriceCompareUiPhase.HALTED_EMERGENCY_STOP) return@synchronized null
                state = state.copy(
                    phase = PriceCompareUiPhase.HALTED_EMERGENCY_STOP,
                    isRunning = false,
                    statusLine = "全局急停已激活（HALTED_USER_KILL）",
                )
                state
            }
            if (updated != null) notifySubscribers(updated)
        }
    }

    private fun applyCancellationStateIfCurrent(
        gen: Long,
        request: PriceCompareRequest,
        killed: Boolean,
    ) {
        val summary = runCatching { runner.blackboard.buildSummary() }.getOrNull()
            ?.takeIf { it.sessionId == request.sessionId }
        val updated = synchronized(lock) {
            if (runGeneration.get() != gen) return@synchronized null
            val badges = summary?.takeIf { it.platformSnapshots.isNotEmpty() }
                ?.let { projectPlatformBadges(it.platformSnapshots) }
                ?: state.platformBadges
            val quotes = summary?.let { projectQuotes(it.rankedCleanQuotes) } ?: state.rankedQuotes
            val phase = if (killed) PriceCompareUiPhase.HALTED_EMERGENCY_STOP else PriceCompareUiPhase.CANCELLED
            state = state.copy(
                phase = phase,
                isRunning = false,
                completedPlatformCount = completedCount(badges),
                platformBadges = badges,
                rankedQuotes = quotes,
                unverifiedSpecCount = quotes.count { it.specNeedsVerification },
                summaryMarkdown = summary?.renderedMarkdown ?: state.summaryMarkdown,
                statusLine = if (killed) "平行比价已急停（HALTED_USER_KILL）" else "平行比价已取消",
            )
            state
        }
        if (updated != null) notifySubscribers(updated)
    }

    private fun startProgressPollerIfEnabled(
        gen: Long,
        sessionId: String,
        stopFlag: AtomicBoolean,
    ): Thread? {
        if (progressPollIntervalMs <= 0L) return null
        return Thread({
            while (!stopFlag.get() && runGeneration.get() == gen && !Thread.currentThread().isInterrupted) {
                try {
                    Thread.sleep(progressPollIntervalMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (stopFlag.get() || runGeneration.get() != gen) break
                val liveSummary = runCatching { runner.blackboard.buildSummary() }.getOrNull() ?: continue
                if (liveSummary.sessionId != sessionId || liveSummary.platformSnapshots.isEmpty()) continue
                val changed = synchronized(lock) {
                    if (!state.isRunning || runGeneration.get() != gen) return@synchronized null
                    val next = projectLiveSummary(state, liveSummary)
                    if (next == state) return@synchronized null
                    state = next
                    state
                }
                if (changed != null) {
                    notifySubscribers(changed)
                }
            }
        }, "v2-price-compare-progress").apply {
            isDaemon = true
            start()
        }
    }

    private fun projectLiveSummary(
        current: PriceCompareUiState,
        summary: PriceCompareSummary,
    ): PriceCompareUiState {
        val badges = projectPlatformBadges(summary.platformSnapshots)
        val quotes = projectQuotes(summary.rankedCleanQuotes)
        val completed = completedCount(badges)
        val total = current.totalPlatformCount
        val notices = deriveBarrierNoticesFromSnapshots(summary.platformSnapshots)
        val statusText = "正在后台平行比价「${current.query}」（$completed/$total 平台完成，已采 ${quotes.size} 条报价）"
        return current.copy(
            completedPlatformCount = completed,
            totalPlatformCount = total,
            platformBadges = badges,
            rankedQuotes = quotes,
            unverifiedSpecCount = quotes.count { it.specNeedsVerification },
            barrierNotices = notices,
            requiresHumanHandoff = notices.isNotEmpty(),
            sessionTainted = summary.taintedIsolatedCount > 0,
            taintedIsolatedCount = summary.taintedIsolatedCount,
            summaryMarkdown = summary.renderedMarkdown,
            statusLine = statusText + skippedNote(badges),
        )
    }

    private fun projectFinalResult(
        query: String,
        platforms: List<PriceComparePlatformTarget>,
        result: PriceCompareRunResult,
    ): PriceCompareUiState {
        val platformNames = platforms.associate { it.platformId to it.platformName }
        val badges = projectPlatformBadges(result.summary.platformSnapshots)
        val quotes = projectQuotes(result.summary.rankedCleanQuotes)
        val notices = projectBarrierNotices(result.barrierEvents, result.summary.platformSnapshots, platformNames)
        val completed = completedCount(badges)
        val total = badges.count { it.status != PlatformStatus.SKIPPED_NOT_INSTALLED }
        val phase = when (result.status) {
            PriceCompareRunStatus.COMPLETED -> PriceCompareUiPhase.COMPLETED
            PriceCompareRunStatus.YIELDED_FOR_HUMAN -> PriceCompareUiPhase.YIELDED_FOR_HUMAN
            PriceCompareRunStatus.HALTED_EMERGENCY_STOP -> PriceCompareUiPhase.HALTED_EMERGENCY_STOP
            PriceCompareRunStatus.DEGRADED_GUI_UNAVAILABLE -> PriceCompareUiPhase.DEGRADED_GUI_UNAVAILABLE
        }
        val statusLine = when (phase) {
            PriceCompareUiPhase.COMPLETED -> {
                val unverifiedNote = if (result.summary.unverifiedSpecQuotes.isNotEmpty()) {
                    " · ${result.summary.unverifiedSpecQuotes.size} 条[规格待核对]"
                } else {
                    ""
                }
                val noticeNote = if (notices.isNotEmpty()) " · ${notices.size} 项需人工留意" else ""
                "比价完成「$query」：共 ${quotes.size} 条清洁报价（$completed/$total 平台）$unverifiedNote$noticeNote"
            }
            PriceCompareUiPhase.YIELDED_FOR_HUMAN ->
                "遇人工接管/风控拦截（滑块/登录墙/结算页），已立即停手等待人工处理（零自动下单）"
            PriceCompareUiPhase.HALTED_EMERGENCY_STOP ->
                "平行比价已急停（HALTED_USER_KILL · 零自动下单）"
            PriceCompareUiPhase.DEGRADED_GUI_UNAVAILABLE ->
                GUI_UNAVAILABLE_MESSAGE
            else -> "比价状态更新"
        }
        return PriceCompareUiState(
            phase = phase,
            isRunning = false,
            query = query,
            selectedPlatformIds = platforms.map { it.platformId }.toSet(),
            statusLine = statusLine + skippedNote(badges),
            completedPlatformCount = completed,
            totalPlatformCount = total,
            platformBadges = badges,
            rankedQuotes = quotes,
            unverifiedSpecCount = quotes.count { it.specNeedsVerification },
            barrierNotices = notices,
            requiresHumanHandoff = notices.isNotEmpty() || phase == PriceCompareUiPhase.YIELDED_FOR_HUMAN,
            sessionTainted = result.sessionTainted,
            taintedIsolatedCount = result.summary.taintedIsolatedCount,
            summaryMarkdown = result.summary.renderedMarkdown,
        )
    }

    private fun projectPlatformBadges(snapshots: List<PlatformRunSnapshot>): List<PlatformStatusBadge> =
        snapshots.map { snap ->
            PlatformStatusBadge(
                platformId = snap.platformId,
                platformName = snap.platformName,
                status = snap.status,
                badgeText = formatPlatformBadge(snap.platformName, snap.status, snap.stepsUsed, snap.quotes.size),
                stepsUsed = snap.stepsUsed,
                quoteCount = snap.quotes.size,
                statusNote = snap.statusNote,
            )
        }

    private fun projectQuotes(quotes: List<QuoteCandidate>): List<PriceCompareQuoteRow> =
        quotes.mapIndexed { idx, q ->
            val specPart = buildString {
                if (q.specNormalization.rawSpec.isNotBlank()) append(q.specNormalization.rawSpec)
                q.specNormalization.unitPriceLabel?.let { unit ->
                    if (isNotEmpty()) append(" · ")
                    append("折算 ").append(unit)
                }
                if (q.specNeedsVerification) {
                    if (isNotEmpty()) append(' ')
                    append("[规格待核对]")
                }
            }.ifBlank { "[规格待核对]" }
            val line = "${idx + 1}. ${q.platformName}（${q.shopOrChannel}） ${q.displayPrice} · $specPart · ${q.titleSummary}"
            PriceCompareQuoteRow(
                rank = idx + 1,
                platformId = q.platformId,
                platformName = q.platformName,
                shopOrChannel = q.shopOrChannel,
                displayPrice = q.displayPrice,
                priceYuan = q.priceYuan,
                rawSpec = q.specNormalization.rawSpec,
                unitPriceLabel = q.specNormalization.unitPriceLabel,
                specNeedsVerification = q.specNeedsVerification,
                titleSummary = q.titleSummary,
                formattedLine = line,
            )
        }

    private fun projectBarrierNotices(
        events: List<PlatformBarrierEvent>,
        snapshots: List<PlatformRunSnapshot>,
        platformNames: Map<String, String>,
    ): List<PriceCompareBarrierNotice> {
        val notices = mutableListOf<PriceCompareBarrierNotice>()
        val coveredPlatforms = mutableSetOf<String>()
        for (ev in events) {
            val name = platformNames[ev.platformId] ?: ev.platformId
            coveredPlatforms += ev.platformId
            val prompt = when (ev.barrier) {
                ShoppingBarrierKind.CAPTCHA_OR_SLIDER ->
                    "【$name】检测到滑块/验证码，已停手等待人工验证（严禁自动拖动滑块）"
                ShoppingBarrierKind.LOGIN_WALL ->
                    "【$name】遇到登录墙，已自动跳过该平台（不代填账号密码，需人工登录后重试）"
                ShoppingBarrierKind.PAYMENT_OR_CHECKOUT ->
                    "【$name】拦截到结算/支付确认页，已硬停让权（严禁自动下单或付款）"
                ShoppingBarrierKind.FLAG_SECURE_PROTECTED ->
                    "【$name】命中 FLAG_SECURE 受保护窗口，已安全让权"
                ShoppingBarrierKind.STAGNATION_LOOP ->
                    "【$name】页面无变化触发防死循环跳过"
                ShoppingBarrierKind.BENIGN_POPUP, ShoppingBarrierKind.NONE ->
                    "【$name】触发安全策略让权：${ev.detail}"
            }
            notices += PriceCompareBarrierNotice(
                platformId = ev.platformId,
                platformName = name,
                barrier = ev.barrier,
                verdict = ev.verdict,
                reasonCode = ev.reasonCode,
                userPrompt = prompt,
            )
        }
        for (snap in snapshots) {
            if (snap.platformId in coveredPlatforms) continue
            when (snap.status) {
                PlatformStatus.SKIPPED_CAPTCHA -> notices += PriceCompareBarrierNotice(
                    platformId = snap.platformId,
                    platformName = snap.platformName,
                    barrier = ShoppingBarrierKind.CAPTCHA_OR_SLIDER,
                    verdict = ShoppingPolicyVerdict.YIELD_TO_USER,
                    reasonCode = snap.statusNote.ifBlank { "CAPTCHA_OR_SLIDER_YIELD" },
                    userPrompt = "【${snap.platformName}】检测到滑块/验证码，已停手等待人工接管",
                )
                PlatformStatus.SKIPPED_LOGIN_WALL -> notices += PriceCompareBarrierNotice(
                    platformId = snap.platformId,
                    platformName = snap.platformName,
                    barrier = ShoppingBarrierKind.LOGIN_WALL,
                    verdict = ShoppingPolicyVerdict.SKIP_PLATFORM,
                    reasonCode = snap.statusNote.ifBlank { "LOGIN_WALL_DETECTED" },
                    userPrompt = "【${snap.platformName}】遇到登录墙，已跳过该平台",
                )
                else -> Unit
            }
        }
        return notices
    }

    private fun deriveBarrierNoticesFromSnapshots(snapshots: List<PlatformRunSnapshot>): List<PriceCompareBarrierNotice> =
        projectBarrierNotices(emptyList(), snapshots, snapshots.associate { it.platformId to it.platformName })

    private fun completedCount(badges: List<PlatformStatusBadge>): Int =
        badges.count { it.status != PlatformStatus.PENDING && it.status != PlatformStatus.SKIPPED_NOT_INSTALLED }

    private fun skippedNote(badges: List<PlatformStatusBadge>): String {
        val skipped = badges.count { it.status == PlatformStatus.SKIPPED_NOT_INSTALLED }
        return if (skipped == 0) "" else " · $skipped 个平台未安装跳过"
    }

    private fun notifySubscribers(snapshot: PriceCompareUiState) {
        val currentSubs = synchronized(lock) { subscribers.values.toList() }
        for (sub in currentSubs) {
            sub.dispatchUi { sub.listener(snapshot) }
        }
    }

    companion object {
        private const val GUI_UNAVAILABLE_MESSAGE = "DEGRADED_GUI_UNAVAILABLE · 请先在系统设置中开启 V2 无障碍服务后重试"

        const val DEFAULT_PROGRESS_POLL_INTERVAL_MS: Long = 150L

        val DEFAULT_PLATFORMS: List<PriceComparePlatformTarget> = listOf(
            PriceComparePlatformTarget("jd", "京东", "com.jingdong.app.mall", "京东"),
            PriceComparePlatformTarget("taobao", "淘宝", "com.taobao.taobao", "淘宝"),
            PriceComparePlatformTarget("pdd", "拼多多", "com.xunmeng.pinduoduo", "拼多多"),
            PriceComparePlatformTarget("meituan", "美团", "com.sankuai.meituan", "美团"),
        )

        fun formatPlatformBadge(
            platformName: String,
            status: PlatformStatus,
            stepsUsed: Int,
            quoteCount: Int,
        ): String {
            val tag = when (status) {
                PlatformStatus.PENDING -> "等待/进行中"
                PlatformStatus.COLLECTED -> "已采集($quoteCount)"
                PlatformStatus.SKIPPED_CAPTCHA -> "滑块让权"
                PlatformStatus.SKIPPED_LOGIN_WALL -> "登录墙跳过"
                PlatformStatus.SKIPPED_NOT_INSTALLED -> "未安装跳过"
                PlatformStatus.SKIPPED_NO_RESULT -> "无报价/已拦截"
                PlatformStatus.TAINTED_ISOLATED -> "污染已隔离"
                PlatformStatus.STEP_BUDGET_EXHAUSTED -> "步数上限"
            }
            return "$platformName[$tag${if (stepsUsed > 0) "·${stepsUsed}步" else ""}]"
        }
    }
}
