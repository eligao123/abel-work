package org.mobileagent.v2.app.managed

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import org.mobileagent.v2.app.DynamicIslandNotification
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.TaskRuntime
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dialog host for [ManagedPhonePanelView]. Uses only the shared panel dialog builder so the
 * sheet inherits the app's eye-care dialog styling for both dark and warm-light palettes.
 */
internal class ManagedPhoneDialogController(
    private val context: Context,
    private val paletteProvider: () -> MarsPalette,
    private val snapshotProvider: () -> ManagedPhonePanelSnapshot,
    private val onSelectTier: (ManagedPhoneTier) -> Unit,
    private val onSelectDuration: (Long) -> Unit,
    private val onTogglePackage: (String) -> Unit,
    private val onToggleAction: (ManagedActionKind) -> Unit,
    private val onHandover: () -> Unit,
    private val onEnqueueTask: (String) -> Unit,
    private val onClearQueue: () -> Unit,
    private val onCancelTask: (String) -> Unit,
    private val onEmergencyStop: () -> Unit,
) {
    private var dialog: AlertDialog? = null
    private var panel: ManagedPhonePanelView? = null

    fun show() {
        val existing = dialog
        if (existing != null && existing.isShowing) {
            refresh()
            return
        }
        val palette = paletteProvider()
        val view = ManagedPhonePanelView(
            context = context,
            onSelectTier = onSelectTier,
            onSelectDuration = onSelectDuration,
            onTogglePackage = onTogglePackage,
            onToggleAction = onToggleAction,
            onHandover = onHandover,
            onEnqueueTask = onEnqueueTask,
            onClearQueue = onClearQueue,
            onCancelTask = onCancelTask,
            onEmergencyStop = onEmergencyStop,
        )
        view.render(snapshotProvider())
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(0, 0, 0, context.dp(16))
            addView(view)
        }
        val builder = MarsLegacyPanelStyler.dialogBuilder(context, palette)
            .setView(scroll)
            .setNegativeButton("完成", null)
        val shown = MarsLegacyPanelStyler.showDialog(builder, palette)
        // Re-apply palette after showDialog so MarsLegacyPanelStyler cannot overwrite onFill/disabledText.
        view.applyPalette(palette)
        shown.setOnDismissListener {
            if (dialog === shown) {
                dialog = null
                panel = null
            }
        }
        dialog = shown
        panel = view
    }

    fun refresh() {
        panel?.render(snapshotProvider())
    }

    fun applyPalette(palette: MarsPalette) {
        dialog?.let { MarsLegacyPanelStyler.styleDialog(it, palette) }
        panel?.applyPalette(palette)
    }

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
        panel = null
    }

    fun isShowing(): Boolean = dialog?.isShowing == true
}

/**
 * Ultra-thin MainActivity bridge for managed phone mode: owns orchestrator/store/triage
 * lifecycle, the top-bar status capsule, the settings dialog and the mutual exclusions
 * (EmergencyStopBus instant disarm + Elder Care hard lock). MainActivity only calls
 * attach / onResume / onPause / onUserTouch / applyPalette / close / openDialog.
 */
internal class ManagedPhoneUiController private constructor(
    private val context: Context,
    private val hostColumn: LinearLayout,
    private val anchorView: View,
    private val badgeView: ManagedPhoneStatusCapsuleView,
    private val orchestrator: ManagedPhoneOrchestrator,
    private val store: ManagedPhoneStore?,
    private val triageEngine: ManagedNotificationTriageEngine,
    private val mainHandler: Handler,
    private val paletteProvider: () -> MarsPalette,
    private val runtime: TaskRuntime,
    private val ioExecutor: ExecutorService,
) : AutoCloseable {
    private val prefs = context.applicationContext.getSharedPreferences(
        ManagedPhonePrefsStore.PREFS_NAME,
        Context.MODE_PRIVATE,
    )
    private val experiencePrefs = context.applicationContext.getSharedPreferences(
        ManagedPhonePrefsStore.EXPERIENCE_PREFS_NAME,
        Context.MODE_PRIVATE,
    )

    @Volatile
    private var config: ManagedPhoneConfig = ManagedPhoneConfig.SAFE_DEFAULT

    @Volatile
    private var lastTriageSummary: String? = null

    @Volatile
    private var timelineCache: List<String> = emptyList()

    private val auditRefreshPending = AtomicBoolean(false)

    @Volatile
    private var closed: Boolean = false

    private var dialogController: ManagedPhoneDialogController? = null
    private var lastTouchDispatchUptimeMs: Long = 0L
    private val refreshPending = AtomicBoolean(false)

    private val refreshRunnable = Runnable {
        refreshPending.set(false)
        refreshUi()
    }

    private val notificationListener: (DynamicIslandNotification) -> Unit = listener@{ notification ->
        if (closed) return@listener
        val result = triageEngine.triage(notification)
        lastTriageSummary = result.summaryZh
        val tier = orchestrator.snapshot().tier
        val auditRecord = ManagedAuditRecord(
            timestampMs = result.timestampMs,
            eventType = ManagedAuditEventType.NOTIFICATION_TRIAGED,
            tier = tier,
            targetPackage = result.packageName,
            reasonCode = result.category.name,
        )
        store?.let { managedStore ->
            runCatching {
                ioExecutor.execute { runCatching { managedStore.appendAudit(auditRecord) } }
            }
        }
        scheduleRefresh()
    }

    private val orchestratorListener: () -> Unit = {
        if (!closed) scheduleRefresh()
    }

    private val experienceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "mode") enforceElderCareMutualExclusion()
        }

    private val ticker = object : Runnable {
        override fun run() {
            if (closed) return
            refreshUi()
            mainHandler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    init {
        val anchorIndex = hostColumn.indexOfChild(anchorView)
        val index = if (anchorIndex >= 0) anchorIndex + 1 else hostColumn.childCount
        hostColumn.addView(
            badgeView,
            index,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = context.dp(4)
                bottomMargin = context.dp(2)
            },
        )
        badgeView.onOpenPanel = { openDialog() }
        ManagedPhoneNotificationBus.addListener(notificationListener)
        orchestrator.addListener(orchestratorListener)
        experiencePrefs.registerOnSharedPreferenceChangeListener(experienceListener)

        val loaded = ManagedPhonePrefsStore.load(context)
        val applied = orchestrator.applyConfig(loaded)
        config = applied
        if (applied != loaded) ManagedPhonePrefsStore.save(context, applied)
        ManagedPhoneNotificationBus.setActive(applied.tier.isActive && !runtime.elderCare)
        refreshUi()
        mainHandler.postDelayed(ticker, REFRESH_INTERVAL_MS)
    }

    fun openDialog() {
        if (closed) return
        val controller = dialogController ?: ManagedPhoneDialogController(
            context = context,
            paletteProvider = paletteProvider,
            snapshotProvider = { buildPanelSnapshot() },
            onSelectTier = ::selectTier,
            onSelectDuration = ::selectDuration,
            onTogglePackage = ::togglePackage,
            onToggleAction = ::toggleAction,
            onHandover = ::handoverToAi,
            onEnqueueTask = ::enqueueTask,
            onClearQueue = ::clearQueue,
            onCancelTask = ::cancelTask,
            onEmergencyStop = ::emergencyStopAndExit,
        ).also { dialogController = it }
        runCatching { controller.applyPalette(paletteProvider()) }
        controller.show()
        refreshAuditTimeline()
    }

    fun applyPalette(palette: MarsPalette) {
        if (closed) return
        badgeView.applyPalette(palette)
        badgeView.render(buildPanelSnapshot())
        dialogController?.applyPalette(palette)
    }

    fun onResume() {
        if (closed) return
        orchestrator.onUserTouch()
        refreshUi()
    }

    fun onPause() {
        if (closed) return
        orchestrator.onUserTouch()
    }

    fun onUserTouch() {
        if (closed) return
        // Throttle guard refreshes during drags; a single touch already yields for the grace window.
        val now = SystemClock.uptimeMillis()
        if (now - lastTouchDispatchUptimeMs < TOUCH_THROTTLE_MS) return
        lastTouchDispatchUptimeMs = now
        orchestrator.onUserTouch()
    }

    override fun close() {
        if (closed) return
        closed = true
        mainHandler.removeCallbacks(ticker)
        mainHandler.removeCallbacks(refreshRunnable)
        refreshPending.set(false)
        runCatching { experiencePrefs.unregisterOnSharedPreferenceChangeListener(experienceListener) }
        ManagedPhoneNotificationBus.removeListener(notificationListener)
        ManagedPhoneNotificationBus.setActive(false)
        orchestrator.removeListener(orchestratorListener)
        runCatching { orchestrator.close() }
        runCatching { dialogController?.dismiss() }
        dialogController = null
        runCatching { hostColumn.removeView(badgeView) }
        runCatching { ioExecutor.shutdownNow() }
        runCatching { store?.close() }
    }

    private fun scheduleRefresh() {
        if (refreshPending.compareAndSet(false, true)) {
            mainHandler.post(refreshRunnable)
        }
    }

    private fun refreshUi() {
        if (closed) return
        val snapshot = buildPanelSnapshot()
        val palette = runCatching { paletteProvider() }.getOrDefault(MarsThemeTokens.EYE_CARE_DARK)
        badgeView.applyPalette(palette)
        badgeView.render(snapshot)
        dialogController?.refresh()
        refreshAuditTimeline()
    }

    private fun buildPanelSnapshot(): ManagedPhonePanelSnapshot {
        val snapshot = orchestrator.snapshot()
        return ManagedPhonePanelSnapshot(
            tier = snapshot.tier,
            remainingMs = snapshot.remainingMs,
            allowedPackages = snapshot.allowedPackages,
            allowedActions = snapshot.allowedActions,
            enabledReadOnlyActions = snapshot.enabledReadOnlyActions,
            queuedCount = snapshot.queuedCount,
            queuedTaskIds = snapshot.queuedTaskIds,
            queuedTaskLabels = snapshot.queuedTaskLabels,
            runningLabel = snapshot.runningTaskLabel,
            timeline = timelineCache,
            lastTriageSummary = lastTriageSummary,
            lastReason = snapshot.lastReason,
            consecutiveFailures = snapshot.consecutiveFailures,
            circuitBreakerOpen = snapshot.circuitBreakerOpen,
            emergencyStopped = snapshot.emergencyStopped,
            elderCareLocked = snapshot.elderCareLocked,
            sessionExpired = snapshot.sessionExpired,
            taintLocked = snapshot.taintLocked,
            completedCount = snapshot.completedCount,
            failedCount = snapshot.failedCount,
            humanTakeoverState = snapshot.humanTakeoverState,
        )
    }

    private fun applyConfigAndPersist(next: ManagedPhoneConfig) {
        val applied = orchestrator.applyConfig(next)
        config = applied
        ManagedPhonePrefsStore.save(context, applied)
        ManagedPhoneNotificationBus.setActive(applied.tier.isActive && !runtime.elderCare)
    }

    private fun selectTier(tier: ManagedPhoneTier) {
        if (closed) return
        if (runtime.elderCare && tier.isActive) {
            refreshUi()
            return
        }
        val now = System.currentTimeMillis()
        val current = config
        val next = when (tier) {
            ManagedPhoneTier.OFF -> current.copy(tier = ManagedPhoneTier.OFF, expiresAtMs = 0L)
            ManagedPhoneTier.L0_READ_ONLY_BUTLER,
            ManagedPhoneTier.L1_WHITELIST_AGENT,
            -> {
                val stillFresh = current.tier == tier && current.expiresAtMs > now
                current.copy(
                    tier = tier,
                    expiresAtMs = if (stillFresh) current.expiresAtMs else now + DEFAULT_SESSION_TTL_MS,
                )
            }
        }
        applyConfigAndPersist(next)
        refreshUi()
    }

    private fun selectDuration(durationMs: Long) {
        if (closed) return
        if (runtime.elderCare && config.tier.isActive) {
            refreshUi()
            return
        }
        val next = ManagedPhonePresets.withDuration(config, durationMs, System.currentTimeMillis())
        if (next == config) {
            refreshUi()
            return
        }
        applyConfigAndPersist(next)
        refreshUi()
    }

    private fun togglePackage(packageName: String) {
        if (closed) return
        if (runtime.elderCare && config.tier.isActive) {
            refreshUi()
            return
        }
        val next = ManagedPhonePresets.togglePackage(config, packageName)
        if (next != config) applyConfigAndPersist(next)
        refreshUi()
    }

    private fun toggleAction(actionKind: ManagedActionKind) {
        if (closed) return
        if (runtime.elderCare && config.tier.isActive) {
            refreshUi()
            return
        }
        val next = ManagedPhonePresets.toggleAction(config, actionKind)
        if (next != config) applyConfigAndPersist(next)
        refreshUi()
    }

    private fun handoverToAi() {
        if (closed) return
        orchestrator.requestExplicitHandover()
        refreshUi()
    }

    private fun enqueueTask(text: String) {
        if (closed) return
        if (runtime.elderCare && config.tier.isActive) {
            refreshUi()
            return
        }
        val before = orchestrator.snapshot().queuedCount
        orchestrator.enqueueTask(text)
        if (orchestrator.snapshot().queuedCount > before) refreshAuditTimeline()
        refreshUi()
    }

    private fun clearQueue() {
        if (closed) return
        if (orchestrator.clearQueue() > 0) refreshAuditTimeline()
        refreshUi()
    }

    private fun cancelTask(taskId: String) {
        if (closed) return
        if (orchestrator.cancelTask(taskId)) refreshAuditTimeline()
        refreshUi()
    }

    private fun refreshAuditTimeline() {
        val managedStore = store ?: return
        if (closed || !auditRefreshPending.compareAndSet(false, true)) return
        runCatching {
            ioExecutor.execute {
                val items = runCatching { managedStore.listAudit(TIMELINE_LIMIT) }
                    .getOrDefault(emptyList())
                    .map(ManagedPhoneCopy::timelineEntry)
                mainHandler.post {
                    auditRefreshPending.set(false)
                    if (closed || items == timelineCache) return@post
                    timelineCache = items
                    refreshUi()
                }
            }
        }.onFailure { auditRefreshPending.set(false) }
    }

    private fun emergencyStopAndExit() {
        if (closed) return
        orchestrator.emergencyStopAndExit()
        config = ManagedPhoneConfig.SAFE_DEFAULT
        ManagedPhonePrefsStore.save(context, config)
        ManagedPhoneNotificationBus.setActive(false)
        refreshUi()
    }

    private fun enforceElderCareMutualExclusion() {
        if (closed) return
        if (!runtime.elderCare) {
            refreshUi()
            return
        }
        val applied = orchestrator.applyConfig(config)
        if (applied != config) {
            config = applied
            ManagedPhonePrefsStore.save(context, applied)
        }
        ManagedPhoneNotificationBus.setActive(false)
        refreshUi()
    }

    companion object {
        private const val DEFAULT_SESSION_TTL_MS = 30L * 60_000L
        private const val REFRESH_INTERVAL_MS = 30_000L
        private const val TOUCH_THROTTLE_MS = 250L
        private const val TIMELINE_LIMIT = 5

        fun attach(
            context: Context,
            hostColumn: LinearLayout,
            afterView: View,
            runtime: TaskRuntime,
            mainHandler: Handler,
            paletteProvider: () -> MarsPalette,
            executor: ManagedTaskExecutor = ManagedTaskExecutor { _, _ ->
                ManagedStepResult(ManagedStepOutcome.NEEDS_HUMAN_APPROVAL, reasonCode = "EXECUTOR_NOT_ATTACHED")
            },
        ): ManagedPhoneUiController {
            val store = runCatching { ManagedPhoneStore.open(context.applicationContext) }.getOrNull()
            val orchestrator = ManagedPhoneOrchestrator(
                bus = EmergencyStopBus.GLOBAL,
                store = store,
                executor = executor,
                guard = HumanTakeoverGuard(),
                elderCareProvider = { runtime.elderCare },
                taintLockedProvider = { false },
            )
            val triageEngine = ManagedNotificationTriageEngine()
            val badgeView = ManagedPhoneStatusCapsuleView(context)
            val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "managed-phone-io").apply { isDaemon = true }
            }
            return ManagedPhoneUiController(
                context = context,
                hostColumn = hostColumn,
                anchorView = afterView,
                badgeView = badgeView,
                orchestrator = orchestrator,
                store = store,
                triageEngine = triageEngine,
                mainHandler = mainHandler,
                paletteProvider = paletteProvider,
                runtime = runtime,
                ioExecutor = ioExecutor,
            )
        }
    }
}