package org.mobileagent.v2.app.variant

import android.content.Context
import org.mobileagent.v2.app.AndroidSqliteStore
import org.mobileagent.v2.app.chat.tool.LanguageNoteStore
import org.mobileagent.v2.app.chat.tool.SqliteLanguageNoteStore
import org.mobileagent.v2.app.cognitive.CognitivePruningFlags
import org.mobileagent.v2.app.cognitive.CognitiveSkillDirectory
import org.mobileagent.v2.app.cognitive.ProgressiveSkillTools
import java.util.concurrent.CopyOnWriteArrayList

/** Read-only UI snapshot emitted by [VariantSessionController]. */
data class VariantUiSnapshot(
    val active: ResolvedVariant = ResolvedVariant(MarsSeedVariants.GENERAL, emptySet()),
    val locked: Boolean = false,
    val promotedVariants: List<PromotedVariantRecord> = emptyList(),
    val activeStats: VariantUsageStats? = null,
    val promotionSuggestion: VariantPromotionSuggestion? = null,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
)

/**
 * Clean session controller seam for UI + line-4A execution/model-pool wiring.
 * Keeps UI decoupled from TaskRuntime and multi-key slow-brain internals.
 */
interface VariantSessionController {
    fun currentSnapshot(): VariantUiSnapshot
    fun addListener(listener: (VariantUiSnapshot) -> Unit): () -> Unit

    fun routeTurn(
        userInput: String,
        context: VariantRoutingContext = VariantRoutingContext(),
    ): ResolvedVariant

    fun setLocked(locked: Boolean, nowMs: Long = System.currentTimeMillis()): VariantUiSnapshot
    fun resetToGeneral(
        reason: VariantResolutionReason = VariantResolutionReason.USER_RESET_GENERAL,
        nowMs: Long = System.currentTimeMillis(),
    ): VariantUiSnapshot

    fun selectVariant(
        variantId: String,
        lock: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): VariantUiSnapshot

    fun activateAutonomously(
        variantId: String,
        reason: String,
        nowMs: Long = System.currentTimeMillis(),
    ): VariantUiSnapshot = selectVariant(variantId, lock = false, nowMs = nowMs)

    fun applyAutonomousVariant(
        resolved: ResolvedVariant,
        reason: String,
        nowMs: Long = System.currentTimeMillis(),
    ): VariantUiSnapshot = selectVariant(resolved.variantId, lock = false, nowMs = nowMs)

    fun onNewSession(sessionId: String?, nowMs: Long = System.currentTimeMillis()): VariantUiSnapshot

    fun recordTurnOutcome(
        variantId: String,
        outcome: VariantTurnOutcome,
        nowMs: Long = System.currentTimeMillis(),
    ): VariantUiSnapshot

    fun confirmPromotion(
        suggestion: VariantPromotionSuggestion,
        nowMs: Long = System.currentTimeMillis(),
    ): VariantUiSnapshot

    fun dismissPromotion(variantId: String): VariantUiSnapshot
    fun rollbackPromotedVariant(
        variantId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): VariantUiSnapshot

    fun deletePromotedVariant(variantId: String): VariantUiSnapshot
    fun refresh(nowMs: Long = System.currentTimeMillis()): VariantUiSnapshot
}

/** Thread-safe default implementation backed by [MarsVariantOrchestrator] and [MarsVariantStore]. */
class DefaultVariantSessionController(
    private val orchestrator: MarsVariantOrchestrator,
    private val store: MarsVariantStore? = null,
    private val capabilityProvider: VariantCapabilityProvider = DefaultReadOnlyCapabilityProvider,
    private val promotionPolicy: VariantPromotionPolicy = VariantPromotionPolicy(),
    private val cognitiveFlagsProvider: () -> CognitivePruningFlags = { CognitivePruningFlags() },
    private val cognitiveCandidateProvider: (() -> List<MarsVariantManifest>)? = null,
) : VariantSessionController {
    private val lockObj = Any()
    private val listeners = CopyOnWriteArrayList<(VariantUiSnapshot) -> Unit>()
    private var sessionState = VariantSessionState()
    private var lastSnapshot = buildSnapshotLocked(isLoading = false, errorMessage = null)

    override fun currentSnapshot(): VariantUiSnapshot = synchronized(lockObj) { lastSnapshot }

    override fun addListener(listener: (VariantUiSnapshot) -> Unit): () -> Unit {
        listeners += listener
        listener(currentSnapshot())
        return { listeners.remove(listener) }
    }

    override fun routeTurn(userInput: String, context: VariantRoutingContext): ResolvedVariant {
        val snapshot = synchronized(lockObj) {
            val capabilities = safeCapabilities()
            val output = orchestrator.resolve(userInput, context, sessionState, capabilities)
            var nextSession = output.nextSession

            val variantStore = store
            var error: String? = null
            if (!output.resolved.isGeneral && variantStore != null) {
                runCatching {
                    variantStore.recordTrigger(output.resolved.manifest, context.nowMs)
                    val suggestion = if (output.resolved.origin == VariantOrigin.AD_HOC) {
                        variantStore.evaluatePromotionSuggestion(output.resolved.variantId, promotionPolicy)
                    } else {
                        null
                    }
                    nextSession = nextSession.copy(pendingSuggestion = suggestion)
                }.onFailure { err ->
                    error = VariantSecretGuard.redact(err.message ?: "变体指标写入失败")
                }
            }
            sessionState = nextSession
            lastSnapshot = buildSnapshotLocked(isLoading = false, errorMessage = error)
            lastSnapshot
        }
        notifyListeners(snapshot)
        return snapshot.active
    }

    override fun setLocked(locked: Boolean, nowMs: Long): VariantUiSnapshot = updateAndNotify {
        val capabilities = safeCapabilities()
        val resolved = orchestrator.intersectCapabilities(
            manifest = sessionState.activeVariant.manifest,
            capabilities = capabilities,
            locked = locked,
            reason = if (locked) VariantResolutionReason.USER_LOCKED else sessionState.activeVariant.resolutionReason,
            nowMs = nowMs,
        )
        sessionState = sessionState.copy(
            activeVariant = resolved,
            locked = locked,
            lastActivityAtMs = nowMs,
        )
        buildSnapshotLocked(isLoading = false, errorMessage = null)
    }

    override fun resetToGeneral(reason: VariantResolutionReason, nowMs: Long): VariantUiSnapshot = updateAndNotify {
        val capabilities = safeCapabilities()
        val resolved = orchestrator.intersectCapabilities(
            manifest = MarsSeedVariants.GENERAL,
            capabilities = capabilities,
            locked = false,
            reason = reason,
            nowMs = nowMs,
        )
        sessionState = VariantSessionState(
            sessionId = sessionState.sessionId,
            activeVariant = resolved,
            locked = false,
            lastActivityAtMs = nowMs,
            pendingSuggestion = null,
        )
        buildSnapshotLocked(isLoading = false, errorMessage = null)
    }

    override fun selectVariant(variantId: String, lock: Boolean, nowMs: Long): VariantUiSnapshot = updateAndNotify {
        val manifest = MarsSeedVariants.byId(variantId)
            ?: store?.getPromoted(variantId)?.manifest
            ?: return@updateAndNotify buildSnapshotLocked(
                isLoading = false,
                errorMessage = "未找到变体：$variantId",
            )
        val reason = when {
            manifest.isGeneral -> VariantResolutionReason.USER_RESET_GENERAL
            lock -> VariantResolutionReason.USER_LOCKED
            manifest.origin == VariantOrigin.PROMOTED -> VariantResolutionReason.PROMOTED_MATCH
            else -> VariantResolutionReason.SEED_MATCH
        }
        val capabilities = safeCapabilities()
        val resolved = orchestrator.intersectCapabilities(
            manifest = manifest,
            capabilities = capabilities,
            locked = lock && !manifest.isGeneral,
            reason = reason,
            nowMs = nowMs,
        )
        sessionState = sessionState.copy(
            activeVariant = resolved,
            locked = lock && !manifest.isGeneral,
            lastActivityAtMs = nowMs,
            pendingSuggestion = null,
        )
        buildSnapshotLocked(isLoading = false, errorMessage = null)
    }

    override fun activateAutonomously(
        variantId: String,
        reason: String,
        nowMs: Long,
    ): VariantUiSnapshot = updateAndNotify {
        if (variantId == MarsSeedVariants.ID_GENERAL) {
            return@updateAndNotify resetSessionToGeneral(VariantResolutionReason.USER_RESET_GENERAL, nowMs)
        }
        val manifest = MarsSeedVariants.byId(variantId)?.takeUnless { it.isGeneral }
            ?: store?.getPromoted(variantId)?.manifest
            ?: return@updateAndNotify buildSnapshotLocked(
                isLoading = false,
                errorMessage = "未找到变体：$variantId",
            )
        val resolved = orchestrator.intersectCapabilities(
            manifest = manifest,
            capabilities = safeCapabilities(),
            locked = false,
            reason = VariantResolutionReason.AUTONOMOUS_ACTIVATION,
            nowMs = nowMs,
        )
        sessionState = sessionState.copy(
            activeVariant = resolved,
            locked = false,
            lastActivityAtMs = nowMs,
            pendingSuggestion = null,
        )
        buildSnapshotLocked(isLoading = false, errorMessage = null)
    }

    override fun applyAutonomousVariant(
        resolved: ResolvedVariant,
        reason: String,
        nowMs: Long,
    ): VariantUiSnapshot = updateAndNotify {
        if (resolved.manifest.isGeneral) {
            return@updateAndNotify resetSessionToGeneral(VariantResolutionReason.USER_RESET_GENERAL, nowMs)
        }
        sessionState = sessionState.copy(
            activeVariant = resolved.copy(
                locked = false,
                resolutionReason = VariantResolutionReason.AUTONOMOUS_ACTIVATION,
                resolvedAtMs = nowMs,
            ),
            locked = false,
            lastActivityAtMs = nowMs,
            pendingSuggestion = null,
        )
        buildSnapshotLocked(isLoading = false, errorMessage = null)
    }

    private fun resetSessionToGeneral(reason: VariantResolutionReason, nowMs: Long): VariantUiSnapshot {
        val resolved = orchestrator.intersectCapabilities(
            manifest = MarsSeedVariants.GENERAL,
            capabilities = safeCapabilities(),
            locked = false,
            reason = reason,
            nowMs = nowMs,
        )
        sessionState = VariantSessionState(
            sessionId = sessionState.sessionId,
            activeVariant = resolved,
            locked = false,
            lastActivityAtMs = nowMs,
            pendingSuggestion = null,
        )
        return buildSnapshotLocked(isLoading = false, errorMessage = null)
    }

    override fun onNewSession(sessionId: String?, nowMs: Long): VariantUiSnapshot = updateAndNotify {
        val capabilities = safeCapabilities()
        val resolved = orchestrator.intersectCapabilities(
            manifest = MarsSeedVariants.GENERAL,
            capabilities = capabilities,
            locked = false,
            reason = VariantResolutionReason.NEW_SESSION_RESET,
            nowMs = nowMs,
        )
        sessionState = VariantSessionState(
            sessionId = sessionId,
            activeVariant = resolved,
            locked = false,
            lastActivityAtMs = nowMs,
            pendingSuggestion = null,
        )
        buildSnapshotLocked(isLoading = false, errorMessage = null)
    }

    override fun recordTurnOutcome(
        variantId: String,
        outcome: VariantTurnOutcome,
        nowMs: Long,
    ): VariantUiSnapshot = updateAndNotify {
        val variantStore = store
        var error: String? = null
        if (variantStore != null) {
            runCatching {
                variantStore.recordOutcome(variantId, outcome, nowMs)
                if (sessionState.activeVariant.variantId == variantId &&
                    sessionState.activeVariant.origin == VariantOrigin.AD_HOC
                ) {
                    val suggestion = variantStore.evaluatePromotionSuggestion(variantId, promotionPolicy)
                    sessionState = sessionState.copy(pendingSuggestion = suggestion)
                }
            }.onFailure { err ->
                error = VariantSecretGuard.redact(err.message ?: "记录运行指标失败")
            }
        }
        buildSnapshotLocked(isLoading = false, errorMessage = error)
    }

    override fun confirmPromotion(
        suggestion: VariantPromotionSuggestion,
        nowMs: Long,
    ): VariantUiSnapshot = updateAndNotify {
        val variantStore = store
            ?: return@updateAndNotify buildSnapshotLocked(isLoading = false, errorMessage = "持久化存储未就绪")
        var error: String? = null
        runCatching {
            val record = variantStore.promote(suggestion.candidateManifest, nowMs)
            if (sessionState.activeVariant.variantId == record.manifest.variantId) {
                val resolved = orchestrator.intersectCapabilities(
                    manifest = record.manifest,
                    capabilities = safeCapabilities(),
                    locked = sessionState.locked,
                    reason = VariantResolutionReason.PROMOTED_MATCH,
                    nowMs = nowMs,
                )
                sessionState = sessionState.copy(
                    activeVariant = resolved,
                    pendingSuggestion = null,
                )
            } else {
                sessionState = sessionState.copy(pendingSuggestion = null)
            }
        }.onFailure { err ->
            error = VariantSecretGuard.redact(err.message ?: "固化变体失败")
        }
        buildSnapshotLocked(isLoading = false, errorMessage = error)
    }

    override fun dismissPromotion(variantId: String): VariantUiSnapshot = updateAndNotify {
        runCatching { store?.dismissPromotionSuggestion(variantId) }
        if (sessionState.pendingSuggestion?.candidateManifest?.variantId == variantId) {
            sessionState = sessionState.copy(pendingSuggestion = null)
        }
        buildSnapshotLocked(isLoading = false, errorMessage = null)
    }

    override fun rollbackPromotedVariant(variantId: String, nowMs: Long): VariantUiSnapshot = updateAndNotify {
        val variantStore = store
            ?: return@updateAndNotify buildSnapshotLocked(isLoading = false, errorMessage = "持久化存储未就绪")
        var error: String? = null
        runCatching {
            val rolledBack = variantStore.rollbackPromoted(variantId, nowMs)
            if (rolledBack == null) {
                error = "当前变体暂无可回滚的历史版本"
            } else if (sessionState.activeVariant.variantId == variantId) {
                val resolved = orchestrator.intersectCapabilities(
                    manifest = rolledBack.manifest,
                    capabilities = safeCapabilities(),
                    locked = sessionState.locked,
                    reason = VariantResolutionReason.PROMOTED_MATCH,
                    nowMs = nowMs,
                )
                sessionState = sessionState.copy(activeVariant = resolved)
            }
        }.onFailure { err ->
            error = VariantSecretGuard.redact(err.message ?: "回滚失败")
        }
        buildSnapshotLocked(isLoading = false, errorMessage = error)
    }

    override fun deletePromotedVariant(variantId: String): VariantUiSnapshot = updateAndNotify {
        val variantStore = store
            ?: return@updateAndNotify buildSnapshotLocked(isLoading = false, errorMessage = "持久化存储未就绪")
        var error: String? = null
        runCatching {
            variantStore.deletePromoted(variantId)
            if (sessionState.activeVariant.variantId == variantId) {
                val resolved = orchestrator.intersectCapabilities(
                    manifest = MarsSeedVariants.GENERAL,
                    capabilities = safeCapabilities(),
                    locked = false,
                    reason = VariantResolutionReason.USER_RESET_GENERAL,
                )
                sessionState = sessionState.copy(
                    activeVariant = resolved,
                    locked = false,
                    pendingSuggestion = null,
                )
            }
        }.onFailure { err ->
            error = VariantSecretGuard.redact(err.message ?: "删除失败")
        }
        buildSnapshotLocked(isLoading = false, errorMessage = error)
    }

    override fun refresh(nowMs: Long): VariantUiSnapshot = updateAndNotify {
        val resolved = orchestrator.intersectCapabilities(
            manifest = sessionState.activeVariant.manifest,
            capabilities = safeCapabilities(),
            locked = sessionState.locked,
            reason = sessionState.activeVariant.resolutionReason,
            nowMs = nowMs,
        )
        sessionState = sessionState.copy(activeVariant = resolved)
        buildSnapshotLocked(isLoading = false, errorMessage = null)
    }

    private fun updateAndNotify(block: () -> VariantUiSnapshot): VariantUiSnapshot {
        val snapshot = synchronized(lockObj) {
            lastSnapshot = block()
            lastSnapshot
        }
        notifyListeners(snapshot)
        return snapshot
    }

    private fun buildSnapshotLocked(isLoading: Boolean, errorMessage: String?): VariantUiSnapshot {
        val promoted = runCatching { store?.listPromoted().orEmpty() }.getOrDefault(emptyList())
        val stats = runCatching { store?.getStats(sessionState.activeVariant.variantId) }.getOrNull()
        return VariantUiSnapshot(
            active = decorateActiveVariant(sessionState.activeVariant, promoted),
            locked = sessionState.locked,
            promotedVariants = promoted,
            activeStats = stats,
            promotionSuggestion = sessionState.pendingSuggestion,
            isLoading = isLoading,
            errorMessage = errorMessage,
        )
    }

    private fun decorateActiveVariant(
        active: ResolvedVariant,
        promoted: List<PromotedVariantRecord>,
    ): ResolvedVariant {
        val candidates = runCatching {
            cognitiveCandidateProvider?.invoke()
                ?: (MarsSeedVariants.SPECIALIZED_SEEDS + promoted.map { it.manifest })
        }.getOrNull() ?: return active
        val flags = runCatching { cognitiveFlagsProvider() }.getOrDefault(CognitivePruningFlags())
        val catalog = runCatching {
            CognitiveSkillDirectory.renderCompactCatalog(candidates, safeCapabilities(), flags)
        }.getOrNull().orEmpty()
        if (catalog.isEmpty()) return active
        val overlay = CognitiveSkillDirectory.appendCatalogToOverlay(active.manifest.promptOverlay, catalog)
        val decoratedManifest = if (overlay == active.manifest.promptOverlay) {
            active.manifest
        } else {
            active.manifest.copy(promptOverlay = overlay)
        }
        return active.copy(
            manifest = decoratedManifest,
            effectiveTools = active.effectiveTools + ProgressiveSkillTools.META_TOOL_NAMES,
        )
    }

    private fun safeCapabilities(): RuntimeCapabilitySnapshot =
        runCatching { capabilityProvider.snapshot() }
            .getOrDefault(DefaultReadOnlyCapabilityProvider.snapshot())

    private fun notifyListeners(snapshot: VariantUiSnapshot) {
        for (listener in listeners) {
            runCatching { listener(snapshot) }
        }
    }
}

/**
 * Process-scoped Android runtime holder for [VariantSessionController] using an isolated
 * SQLite database (`v2-variants.db`) so `TaskRuntime.kt` remains untouched until line 4A wiring.
 */
object MarsVariantRuntime {
    private const val VARIANT_DB_NAME = "v2-variants.db"

    @Volatile
    private var fastRouterClient: VariantFastRouterClient = NoOpVariantFastRouterClient

    @Volatile
    private var capabilityProvider: VariantCapabilityProvider = DefaultReadOnlyCapabilityProvider

    @Volatile
    private var cognitiveFlagsProvider: () -> CognitivePruningFlags = { CognitivePruningFlags() }

    @Volatile
    private var controller: VariantSessionController? = null

    private var appSqlite: AndroidSqliteStore? = null
    private var appStore: SqliteVariantStore? = null
    private var appNoteStore: LanguageNoteStore? = null

    @Synchronized
    fun configure(
        fastRouterClient: VariantFastRouterClient? = null,
        capabilityProvider: VariantCapabilityProvider? = null,
        cognitiveFlagsProvider: (() -> CognitivePruningFlags)? = null,
    ) {
        if (fastRouterClient != null) this.fastRouterClient = fastRouterClient
        if (capabilityProvider != null) this.capabilityProvider = capabilityProvider
        if (cognitiveFlagsProvider != null) this.cognitiveFlagsProvider = cognitiveFlagsProvider
        controller?.refresh()
    }

    @Synchronized
    fun sessionController(context: Context): VariantSessionController {
        controller?.let { return it }
        val sqlite = ensureSqlite(context)
        val store = appStore ?: SqliteVariantStore(sqlite).also { appStore = it }
        return createController(store).also { controller = it }
    }

    @Synchronized
    fun languageNoteStore(context: Context): LanguageNoteStore {
        appNoteStore?.let { return it }
        val sqlite = ensureSqlite(context)
        return SqliteLanguageNoteStore(sqlite).also { appNoteStore = it }
    }

    private fun ensureSqlite(context: Context): AndroidSqliteStore {
        appSqlite?.let { return it }
        return AndroidSqliteStore(context.applicationContext, VARIANT_DB_NAME).also { appSqlite = it }
    }

    private fun createController(store: MarsVariantStore): VariantSessionController {
        val orchestrator = MarsVariantOrchestrator(
            variantStore = store,
            fastRouterClient = VariantFastRouterClient { fastRouterClient.synthesizeAdHoc(it) },
            capabilityProvider = VariantCapabilityProvider { capabilityProvider.snapshot() },
        )
        return DefaultVariantSessionController(
            orchestrator = orchestrator,
            store = store,
            capabilityProvider = VariantCapabilityProvider { capabilityProvider.snapshot() },
            cognitiveFlagsProvider = { cognitiveFlagsProvider() },
        )
    }
}
