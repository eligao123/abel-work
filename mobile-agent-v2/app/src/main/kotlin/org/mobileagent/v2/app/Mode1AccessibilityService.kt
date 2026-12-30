package org.mobileagent.v2.app

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.ui.input.DynamicIslandConfig
import org.mobileagent.v2.app.ui.input.HardwareKeyChordDetector
import org.mobileagent.v2.app.ui.input.KeyBindingAction
import org.mobileagent.v2.app.ui.input.MarsControlConfig
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.teaching.GuiTeachingOverlayPolicy
import org.mobileagent.v2.app.teaching.GuiTeachingAction
import org.mobileagent.v2.app.teaching.GuiTeachingBlock
import org.mobileagent.v2.app.teaching.GuiTeachingRecorder

class Mode1AccessibilityService : AccessibilityService() {
    private val emergencyStopBus = EmergencyStopBus.GLOBAL
    private val main = Handler(Looper.getMainLooper())
    internal val pageSafety by lazy { ElderPageSafetyUi(this) { isBound } }
    private val overlay by lazy { Mode1TaskOverlay(this) }
    private val taskForeground = Mode1TaskForeground()
    private val notificationQueue = DynamicIslandNotificationQueue()
    @Volatile private var islandConfig: DynamicIslandConfig = DynamicIslandConfig()
    @Volatile private var islandPreviewEnabled = false
    @Volatile private var islandPreviewExpanded = false
    @Volatile private var connected = false
    internal val isBound: Boolean get() = connected && current === this
    private val windowEventThrottle = Mode1WindowEventThrottle()
    @Volatile internal var taskPause: Mode1UserPause? = null
        private set
    private val syntheticInput = Mode1SyntheticInput()
    private var teachingRecorder: GuiTeachingRecorder? = null
    private var lastTeachingContentAtMs = 0L
    private var teachingLauncherPackages: Set<String> = emptySet()

    internal fun attachTeaching(recorder: GuiTeachingRecorder, launcherPackages: Set<String>) {
        teachingRecorder = recorder
        teachingLauncherPackages = launcherPackages
        lastTeachingContentAtMs = 0L
        EmergencyStopForegroundService.ensureVisible(applicationContext)
        refreshTeaching()
    }

    internal fun refreshTeaching() {
        if (!isBound) return
        val recorder = teachingRecorder ?: return
        val snapshot = GuiTeachingOverlayPolicy.snapshot(recorder, recentLimit = 2)
        EmergencyStopCapsule.bindTeaching(snapshot)
        overlay.bindTeaching(snapshot) {
            if (!EmergencyStopCapsule.toggleTeaching()) reviewTeaching()
        }
        if (snapshot.phase != GuiTeachingRecorder.Phase.RECORDING) {
            teachingRecorder = null
            if (snapshot.phase == GuiTeachingRecorder.Phase.REVIEW_READY) reviewTeaching()
        }
    }

    private fun reviewTeaching() {
        runCatching {
            startActivity(Intent(this, MainActivity::class.java).putExtra(TEACHING_REVIEW, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }.onFailure { android.widget.Toast.makeText(this, "请返回 Abel 审校示教步骤", android.widget.Toast.LENGTH_LONG).show() }
    }
    private val inputAttempt = ThreadLocal<Pair<Mode1UserPause, Long>>()
    private val emergencyListener: () -> Unit = ::refreshTaskOverlay
    // The Activity and service have separate theme controllers. The persisted settings are shared.
    private val themePrefs by lazy { applicationContext.getSharedPreferences("mars_theme_prefs", Context.MODE_PRIVATE) }
    private val experiencePrefs by lazy { applicationContext.getSharedPreferences("mars_experience", Context.MODE_PRIVATE) }
    private val appearanceListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        val appearanceChanged = key == null || if (prefs === themePrefs) {
            key == "theme_mode" || key == "warm_night_text"
        } else {
            key == "mode"
        }
        if (connected && appearanceChanged) refreshOverlayAppearance()
    }
    private val pauseActions = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = overlay.handleAction(taskPause, intent)
    }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            teachingRecorder?.abort(GuiTeachingBlock.PROTECTED)
            refreshTeaching()
            if (notificationQueue.removeMarsAlerts()) renderTaskOverlay()
        }
    }
    private val volumeEmergencyStop = VolumeDownEmergencyStop(emergencyStopBus, ::confirmVolumeStop)
    private val keyChordDetector = HardwareKeyChordDetector()
    private val controlListener: (MarsControlConfig) -> Unit = { config ->
        keyChordDetector.bindings = config.bindings
        islandConfig = config.dynamicIsland
        main.post {
            if (!connected) return@post
            val currentConfig = islandConfig
            overlay.applyIslandConfig(currentConfig)
            if (!currentConfig.notificationsEnabled) notificationQueue.removeMirroredNotifications()
            if (!currentConfig.preferIslandForMarsAlerts) notificationQueue.removeMarsAlerts()
            renderTaskOverlay()
        }
    }

    val screenObserver by lazy { Mode1AccessibilityObserver(this) }
    internal val strictBillingPolicy: Boolean get() = TaskRuntime.get(applicationContext).strictBillingPolicy
    val inputActuator by lazy { Mode1GestureActuator(this, screenObserver, emergencyStopBus) { strictBillingPolicy } }

    override fun onServiceConnected() {
        runCatching { super.onServiceConnected() }
            .onFailure { MarsDiagLog.accessibilityLifecycleFailure("CONNECTED", it.javaClass.simpleName) }
        if (!connected) {
            ContextCompat.registerReceiver(
                this, pauseActions, Mode1TaskOverlay.actionFilter(this), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            ContextCompat.registerReceiver(
                this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            emergencyStopBus.addListener(emergencyListener)
            themePrefs.registerOnSharedPreferenceChangeListener(appearanceListener)
            experiencePrefs.registerOnSharedPreferenceChangeListener(appearanceListener)
            connected = true
        }
        current = this
        val initialControl = MarsControlPrefsStore.load(applicationContext)
        keyChordDetector.bindings = initialControl.bindings
        islandConfig = initialControl.dynamicIsland
        overlay.applyIslandConfig(initialControl.dynamicIsland)
        MarsControlPrefsStore.addListener(controlListener)
        refreshOverlayAppearance()
        EmergencyStopForegroundService.refreshCapsuleHosts()
        MarsDiagLog.accessibilityServiceState("CONNECTED", bound = true, taskActive = taskPause != null)
        connectionListeners.forEach { listener ->
            runCatching { listener() }
                .onFailure { MarsDiagLog.accessibilityLifecycleFailure("CONNECTION_LISTENER", it.javaClass.simpleName) }
        }
        notifyBindingListeners()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val startedAt = SystemClock.uptimeMillis()
        val eventType = event.eventType
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            screenObserver.noteSearchWindowEvent(event)
        }
        teachingRecorder?.takeIf { it.isRecording }?.let { recordTeachingEvent(it, event); refreshTeaching() }
        runCatching {
            val run = taskPause ?: return
            val eventTime = event.eventTime
            val synthetic = syntheticInput.contains(eventTime)
            when (eventType) {
                AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> {
                    // The callback must not query the accessibility window tree.
                    if (!overlay.isAttached && event.packageName?.toString() != packageName) {
                        run.touch(
                            synthetic,
                            trigger = Mode1PauseTrigger.TOUCH_INTERACTION,
                            packageName = event.packageName?.toString(),
                        )
                    }
                }
                AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
                AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                    if (!Mode1AccessibilityEventPolicy.shouldRouteViewTouch(eventType)) return@runCatching
                    val eventPackage = event.packageName?.toString()
                    if (!overlay.isAttached && eventPackage != packageName && eventPackage == run.snapshot.foreground) {
                        run.touch(
                            synthetic,
                            trigger = Mode1PauseTrigger.VIEW_CLICK,
                            packageName = eventPackage,
                        )
                    }
                }
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                    val foreground = event.packageName?.toString()
                    if (foreground != null && isApplicationWindowEvent(event, foreground) &&
                        windowEventThrottle.shouldProcess(eventType, foreground, eventTime)
                    ) {
                        taskForeground.resolve(run, foreground)
                        run.foreground(foreground, eventTime, synthetic)
                    }
                }
                // Content-change events can arrive in bursts. Mode 1 captures the tree on its worker.
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> Unit
            }
        }.onFailure { error ->
            MarsDiagLog.accessibilityEventFailure(eventType, error.javaClass.simpleName)
        }
        val durationMs = SystemClock.uptimeMillis() - startedAt
        if (durationMs >= ACCESSIBILITY_EVENT_SLOW_MS) {
            MarsDiagLog.accessibilityEventSlow(eventType, durationMs)
        }
    }

    private fun recordTeachingEvent(recorder: GuiTeachingRecorder, event: AccessibilityEvent) {
        if (guiBusyForTeaching()) return recorder.abort(GuiTeachingBlock.BUSY)
        val atMs = event.eventTime
        if (!recorder.acceptsEvent(atMs) || syntheticInput.contains(atMs)) return
        if (event.packageName?.toString() == packageName) return
        if (event.isPassword) return recorder.abort(GuiTeachingBlock.SENSITIVE)
        val action = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> GuiTeachingAction.CLICK
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> GuiTeachingAction.LONG_CLICK
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> GuiTeachingAction.SCROLL
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> GuiTeachingAction.INPUT_SLOT
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED -> null
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (atMs - lastTeachingContentAtMs < 350) return
                lastTeachingContentAtMs = atMs
                null
            }
            else -> return
        }
        screenObserver.observeTeaching(recorder, event, action, atMs, teachingLauncherPackages)
    }

    private fun guiBusyForTeaching() = taskPause != null || TaskRuntime.get(applicationContext).guiLease.currentOwner() != null

    /** ACTION_OUTSIDE carries the initial pointer down; use it to avoid classifying later inertia as synthetic. */
    internal fun observeOutsideTouch(downTime: Long) {
        taskPause?.touch(
            syntheticInput.containsPointerDown(downTime),
            trigger = Mode1PauseTrigger.OUTSIDE_TOUCH,
            packageName = taskPause?.snapshot?.foreground,
        )
    }

    internal fun isSyntheticPointerDown(downTime: Long): Boolean = syntheticInput.containsPointerDown(downTime)

    private fun activeApplicationPackage(): String? = runCatching {
        val active = rootInActiveWindow
        if (active?.window?.type == AccessibilityWindowInfo.TYPE_APPLICATION) return@runCatching active.packageName?.toString()
        windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
            ?.root?.packageName?.toString()
    }.getOrNull()

    private fun isApplicationWindowEvent(event: AccessibilityEvent, eventPackage: String): Boolean {
        val sourceType = runCatching { event.source?.window?.type }.getOrNull()
        if (sourceType != null) return Mode1AccessibilityEventPolicy.isApplicationWindow(sourceType, false)
        val matchingApplicationWindow = runCatching {
            windows.any { window ->
                (event.windowId < 0 || window.id == event.windowId) &&
                window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    window.root?.packageName?.toString() == eventPackage
            }
        }.getOrDefault(false)
        return Mode1AccessibilityEventPolicy.isApplicationWindow(null, matchingApplicationWindow)
    }

    @Synchronized
    internal fun attachTaskPause(run: Mode1UserPause) {
        if (current !== this) return
        run.activate(SystemClock.uptimeMillis())
        taskPause = run
        refreshTaskOverlay()
    }

    @Synchronized
    internal fun detachTaskPause(run: Mode1UserPause) {
        if (taskPause === run) {
            taskPause = null
            val mode1 = TaskRuntime.get(applicationContext).mode1
            if (mode1.runLease?.sessionId == run.taskId) {
                mode1.pendingLoop?.decision?.complete(TaskLoopDecision.END)
            }
        }
        run.end()
        refreshTaskOverlay()
    }

    internal fun setIslandPreview(enabled: Boolean, expanded: Boolean = false) {
        islandPreviewEnabled = enabled
        islandPreviewExpanded = enabled && expanded
        refreshTaskOverlay()
    }

    internal fun postIslandNotification(item: DynamicIslandNotification) {
        if (!connected || !islandConfig.notificationsEnabled || emergencyStopBus.isKilled()) return
        main.post {
            if (!connected || !islandConfig.notificationsEnabled || emergencyStopBus.isKilled()) return@post
            // Option 2A: never interrupt an active Mode 1 control session.
            val activeTask = taskPause?.takeIf { it.snapshot.state != Mode1UserPause.State.ENDED }
            if (activeTask != null) return@post
            if (notificationQueue.enqueue(item)) {
                renderTaskOverlay()
            }
        }
    }

    private fun canShowMarsAlert(): Boolean {
        if (!islandConfig.preferIslandForMarsAlerts || !connected || current !== this) return false
        val keyguard = getSystemService(KeyguardManager::class.java)
        return canPresentMarsAlert(
            preferred = islandConfig.preferIslandForMarsAlerts,
            connected = connected,
            emergencyStopped = emergencyStopBus.isKilled(),
            mode1OccupiesIsland = taskPause != null || TaskRuntime.get(applicationContext).mode1.runLease != null,
            previewEnabled = islandPreviewEnabled,
            deviceLocked = keyguard == null || keyguard.isKeyguardLocked || keyguard.isDeviceLocked ||
                getSystemService(PowerManager::class.java)?.isInteractive != true,
        )
    }

    private fun deliverMarsAlert(item: DynamicIslandNotification): Boolean {
        if (!islandConfig.preferIslandForMarsAlerts) return false
        val result = CompletableFuture<Boolean>()
        val deliver = Runnable {
            if (result.isDone) return@Runnable
            var attemptedRender = false
            val accepted = runCatching {
                if (!canShowMarsAlert() || result.isDone) return@runCatching false
                notificationQueue.offerMarsAlert(item) {
                    attemptedRender = true
                    renderIslandNotification(item) && canShowMarsAlert() && result.complete(true)
                }
            }.getOrDefault(false)
            // A timed-out caller already chose the system route. Restore the previous card in this turn.
            if (!accepted && attemptedRender) runCatching { renderTaskOverlay() }
            result.complete(false)
        }
        if (Looper.myLooper() === Looper.getMainLooper()) {
            deliver.run()
        } else if (main.post(deliver)) {
            try {
                return result.get(MARS_ALERT_DELIVERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Claim the fallback before a late handler invocation can accept the alert.
                result.complete(false)
            } catch (_: InterruptedException) {
                result.complete(false)
                Thread.currentThread().interrupt()
            }
            main.removeCallbacks(deliver)
        }
        return result.getNow(false)
    }

    internal fun removeIslandNotification(key: String) {
        main.post {
            if (notificationQueue.removeByKey(key)) {
                renderTaskOverlay()
            }
        }
    }

    internal fun refreshTaskOverlay() {
        if (Looper.myLooper() === Looper.getMainLooper()) renderTaskOverlay()
        else main.post { renderTaskOverlay() }
    }

    internal fun clearTaskOverlayForInitialCapture() {
        if (Looper.myLooper() === Looper.getMainLooper()) overlay.clear()
        else main.post { overlay.clear() }
    }

    private fun renderTaskOverlay(observedApplicationPackage: String? = null) {
        if (!connected) return overlay.clear()
        if (emergencyStopBus.isKilled()) pageSafety.clear()
        refreshTeaching()
        val run = taskPause
        if (run != null) {
            if (emergencyStopBus.isKilled() || run.snapshot.state == Mode1UserPause.State.ENDED) {
                return overlay.clear()
            }
            val runtime = TaskRuntime.get(applicationContext)
            val mode1 = runtime.mode1
            val foreground = resolveTaskForeground(run, observedApplicationPackage)
            val externalForeground = foreground != null && run.isExternalPackage(foreground)
            val pendingIntervention = mode1.pendingIntervention?.takeIf { !it.sandbox && !it.decision.isDone }
            val pendingLoop = mode1.pendingLoop?.takeIf { !it.sandbox && !it.decision.isDone }
            if (!externalForeground || (pendingIntervention == null && pendingLoop == null)) {
                // Keep the target app's top edge clear during ordinary execution. Mars renders the
                // same pending prompt in its own timeline when the user is already in Mars.
                return overlay.clear()
            }
            val activity = mode1.activity?.takeUnless { it.isDestroyed }
            val controller = activity?.mode1RunController
            overlay.render(
                run = run,
                snapshot = mode1.progress?.snapshot(),
                pending = pendingIntervention,
                externalForeground = true,
                pendingLoop = pendingLoop,
                loopForeground = pendingLoop != null && run.isLoopTargetForeground(foreground),
                voiceRelayUi = runtime.overlayVoiceUiState(),
                onVoiceMicClick = runtime.overlayVoiceRelay::retryManualListen,
                onLoopDecision = { prompt, choice ->
                    val lease = mode1.runLease ?: return@render
                    if (choice == TaskLoopDecision.CONTINUE) {
                        if (!canUseLoopAction(run, requireTarget = true)) return@render
                        if (controller?.isActivityForeground() == true) runCatching { activity?.moveTaskToBack(true) }
                    }
                    if (mode1.submitLoopDecision(lease.sessionId, prompt, choice, emergencyStopBus)) {
                        controller?.clearLoopPause()
                        refreshTaskOverlay()
                    }
                },
                onOpenLoopChat = { openLoopChat() },
                respond = respond@{ prompt, decision ->
                    if (controller != null) {
                        return@respond controller.submitInterventionDecisionFromOverlay(prompt, decision)
                    }
                    if (mode1.pendingIntervention !== prompt || prompt.decision.isDone || emergencyStopBus.isKilled()) {
                        return@respond false
                    }
                    when (val action = Mode1OverlayInterventionPolicy.decisionAction(
                        prompt = prompt,
                        decision = decision,
                        controllerForeground = false,
                    )) {
                        Mode1OverlayDecisionAction.NoOp -> false
                        Mode1OverlayDecisionAction.AcknowledgeCheckout -> {
                            prompt.acknowledgeCheckout()
                            refreshTaskOverlay()
                            true
                        }
                        is Mode1OverlayDecisionAction.Submit -> {
                            val accepted = prompt.decision.complete(action.decision)
                            if (accepted) refreshTaskOverlay()
                            accepted
                        }
                    }
                },
            )
            return
        }
        if (islandPreviewEnabled) {
            overlay.renderPreview(expanded = islandPreviewExpanded)
            return
        }
        if (notificationQueue.current?.isMarsAlert == true && !canShowMarsAlert()) {
            notificationQueue.removeMarsAlerts()
        }
        val activeNotif = notificationQueue.current
        if (!emergencyStopBus.isKilled() && activeNotif != null &&
            (activeNotif.isMarsAlert || islandConfig.notificationsEnabled)
        ) {
            renderIslandNotification(activeNotif)
            return
        }
        overlay.clear()
    }

    private fun renderIslandNotification(item: DynamicIslandNotification): Boolean =
        overlay.renderNotification(
            item = if (item.isMarsAlert) {
                item.copy(body = NotificationPrivacyFilter.marsAlertBody(item, islandConfig.hideSensitiveBody))
            } else {
                item
            },
            onDismissLocal = {
                notificationQueue.removeByKey(item.key)
                renderTaskOverlay()
            },
            onDismissSystem = { key ->
                notificationQueue.removeByKey(key)
                if (!item.isMarsAlert) DynamicIslandNotificationListenerService.dismissSystemNotification(key)
                renderTaskOverlay()
            },
        )

    private fun resolveTaskForeground(run: Mode1UserPause, observedApplicationPackage: String? = null): String? =
        taskForeground.resolve(run, observedApplicationPackage ?: activeApplicationPackage())

    private fun canUseLoopAction(run: Mode1UserPause, requireTarget: Boolean): Boolean {
        val foreground = resolveTaskForeground(run)
        val allowed = run.canUseLoopAction(foreground, packageName, requireTarget)
        if (!allowed && requireTarget && foreground != packageName) {
            Toast.makeText(this, "请回到当前任务的 App 后继续", Toast.LENGTH_SHORT).show()
        }
        return allowed
    }

    private fun openLoopChat() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(Mode1InterventionNotificationRouter.EXTRA_MODE1_INTERVENTION, true)
        }
        try {
            startActivity(intent)
        } catch (error: SecurityException) {
            Log.w("V2Mode1Task", "Unable to open the Mars loop pause card", error)
            Toast.makeText(this, "无法打开 Abel，请手动返回重试", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (connected) refreshOverlayAppearance()
    }

    private fun refreshOverlayAppearance() {
        val colors = MarsThemeController(this).palette(resources.configuration)
        val mode = MarsExperiencePreferences(experiencePrefs).mode
        if (mode != MarsExperienceMode.ELDER_CARE) pageSafety.clear()
        overlay.applyAppearance(colors, Mode1OverlayControls(mode))
        renderTaskOverlay()
    }

    internal fun <T> withTaskInput(run: Mode1UserPause?, epoch: Long, action: () -> T): T {
        if (run == null) return action()
        inputAttempt.set(run to epoch)
        try {
            return action()
        } finally {
            inputAttempt.remove()
        }
    }

    internal fun submitInput(navigation: Boolean = false, pkg: String? = null, action: () -> Boolean): Boolean {
        val attempt = inputAttempt.get()
        val now = SystemClock.uptimeMillis()
        val submit = {
            if (!isBound) {
                false
            } else {
                val marker = syntheticInput.begin(now)
                var sent = false
                try {
                    action().also { sent = it }
                } finally {
                    syntheticInput.finish(marker, SystemClock.uptimeMillis(), sent)
                }
            }
        }
        return if (attempt != null) attempt.first.submit(attempt.second, now, navigation, pkg, submit) else submit()
    }

    internal fun beginSyntheticGesture(duration: Long) = syntheticInput.begin(SystemClock.uptimeMillis(), duration)

    internal fun finishSyntheticGesture(gesture: Mode1SyntheticInput.Gesture, sent: Boolean = true) =
        syntheticInput.finish(gesture, SystemClock.uptimeMillis(), sent)

    // The actuator calls this on its worker before entering the pause and emergency dispatch guards.
    internal fun <T> withBannerGesturePassThrough(x: Int, y: Int, deadlineNanos: Long, dispatch: () -> T): T? {
        if (taskPause == null && !overlay.isAttached) return dispatch()
        val ready = CompletableFuture<Boolean>()
        main.post { overlay.prepareGesture(x, y, ready) }
        try {
            val waitNanos = minOf(deadlineNanos - SystemClock.elapsedRealtimeNanos(), TimeUnit.MILLISECONDS.toNanos(250))
            val prepared = try {
                ready.get(waitNanos.coerceAtLeast(0L), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                false
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            return if (prepared) dispatch() else null
        } finally {
            ready.cancel(false)
            main.post { overlay.finishGesture(ready) }
        }
    }

    internal fun noteObservedForeground(pkg: String) {
        val now = SystemClock.uptimeMillis()
        taskPause?.foreground(pkg, now, syntheticInput.contains(now))
    }

    override fun onInterrupt() {
        teachingRecorder?.abort(GuiTeachingBlock.DISCONNECTED)
        refreshTeaching()
        runCatching { keyChordDetector.reset() }
        runCatching { volumeEmergencyStop.reset() }
        MarsDiagLog.accessibilityServiceState("INTERRUPTED", bound = isBound, taskActive = taskPause != null)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        MarsDiagLog.accessibilityServiceState("UNBINDING", bound = false, taskActive = taskPause != null)
        releaseCapsuleHost()
        runCatching { keyChordDetector.reset() }
        return runCatching { super.onUnbind(intent) }
            .onFailure { MarsDiagLog.accessibilityLifecycleFailure("UNBIND", it.javaClass.simpleName) }
            .getOrDefault(false)
    }

    override fun onDestroy() {
        releaseCapsuleHost()
        super.onDestroy()
    }

    private fun releaseCapsuleHost() {
        // Invalidate the execution channel before views and other resources are detached.
        val wasConnected = connected
        val wasCurrent = current === this
        connected = false
        if (wasCurrent) current = null
        if (wasConnected) {
            MarsDiagLog.accessibilityServiceState("DISCONNECTED", bound = false, taskActive = taskPause != null)
        }
        fun cleanup(stage: String, action: () -> Unit) {
            runCatching(action).onFailure { MarsDiagLog.accessibilityLifecycleFailure(stage, it.javaClass.simpleName) }
        }
        cleanup("PREFS_LISTENER") { MarsControlPrefsStore.removeListener(controlListener) }
        teachingRecorder?.abort(GuiTeachingBlock.DISCONNECTED)
        teachingRecorder = null
        cleanup("TASK_PAUSE") { taskPause?.let(::detachTaskPause) }
        if (wasConnected) {
            cleanup("PAUSE_RECEIVER") { unregisterReceiver(pauseActions) }
            cleanup("SCREEN_RECEIVER") { unregisterReceiver(screenOff) }
            cleanup("EMERGENCY_LISTENER") { emergencyStopBus.removeListener(emergencyListener) }
            cleanup("THEME_LISTENER") { themePrefs.unregisterOnSharedPreferenceChangeListener(appearanceListener) }
            cleanup("EXPERIENCE_LISTENER") { experiencePrefs.unregisterOnSharedPreferenceChangeListener(appearanceListener) }
        }
        cleanup("TEACHING_OVERLAY") { overlay.clearTeaching() }
        cleanup("PAGE_SAFETY") { pageSafety.clear() }
        cleanup("TASK_OVERLAY") {
            notificationQueue.removeMarsAlerts()
            overlay.clear()
        }
        if (wasCurrent) {
            cleanup("CAPSULE_HOSTS") { EmergencyStopForegroundService.refreshCapsuleHosts() }
            dispatchBindingListenersSafely(connectionListeners) {
                MarsDiagLog.accessibilityLifecycleFailure("CONNECTION_LISTENER", it.javaClass.simpleName)
            }
        }
        if (wasConnected || wasCurrent) notifyBindingListeners()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.repeatCount == 0) {
            teachingRecorder?.takeIf { it.acceptsEvent(event.eventTime) }?.let {
                if (guiBusyForTeaching()) it.abort(GuiTeachingBlock.BUSY)
                else screenObserver.observeTeaching(it, null, GuiTeachingAction.BACK, event.eventTime, teachingLauncherPackages)
                refreshTeaching()
            }
        }
        val volumeConsumed = volumeEmergencyStop.onKeyDown(event.keyCode, event.eventTime, event.repeatCount)
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) return volumeConsumed
        val result = keyChordDetector.onKeyDown(
            keyCode = event.keyCode,
            nowMs = event.eventTime,
            voiceCallLive = false,
            repeatCount = event.repeatCount,
        )
        when (result.action) {
            KeyBindingAction.EMERGENCY_STOP -> {
                emergencyStopBus.triggerKill(EmergencyStopSource.MEDIA_SHORTCUT)
                runCatching { TaskRuntime.get(applicationContext).emitFeedbackCue(MarsFeedbackCue.HARD_STOP) }
                EmergencyStopCapsule.resetPanel()
            }
            KeyBindingAction.CANCEL_TASK -> {
                runCatching {
                    val runtime = TaskRuntime.get(applicationContext)
                    runtime.cancelActiveForegroundTask()
                    runtime.emitFeedbackCue(MarsFeedbackCue.HARD_STOP)
                }
                EmergencyStopCapsule.resetPanel()
            }
            KeyBindingAction.NONE -> Unit
        }
        return result.consume
    }

    @Suppress("DEPRECATION")
    private fun confirmVolumeStop() {
        runCatching { (getSystemService(VIBRATOR_SERVICE) as? Vibrator)?.vibrate(VibrationEffect.createOneShot(55L, 180)) }
        EmergencyStopCapsule.resetPanel()
    }

    companion object {
        private const val MARS_ALERT_DELIVERY_TIMEOUT_MS = 250L
        private const val ACCESSIBILITY_EVENT_SLOW_MS = 100L

        internal fun postMarsAlertToIsland(key: String, title: String, body: String, openIntent: Intent): Boolean {
            val service = current ?: return false
            if (openIntent.component?.className != MainActivity::class.java.name ||
                openIntent.component?.packageName != service.packageName
            ) return false
            return service.deliverMarsAlert(
                DynamicIslandNotification(
                    key = "mars:$key",
                    packageName = service.packageName,
                    appLabel = "Abel",
                    title = title,
                    body = body,
                    timestampMs = SystemClock.uptimeMillis(),
                    openMarsAlert = {
                        if (service.canShowMarsAlert()) {
                            service.startActivity(openIntent)
                            true
                        } else {
                            false
                        }
                    },
                ),
            )
        }

        internal val connectionListeners = CopyOnWriteArraySet<() -> Unit>()
        private val bindingListeners = CopyOnWriteArraySet<() -> Unit>()

        internal fun addBindingListener(listener: () -> Unit) {
            bindingListeners.add(listener)
        }

        internal fun removeBindingListener(listener: () -> Unit) {
            bindingListeners.remove(listener)
        }

        private fun notifyBindingListeners() {
            dispatchBindingListenersSafely(bindingListeners) { error ->
                MarsDiagLog.accessibilityLifecycleFailure("BINDING_LISTENER", error.javaClass.simpleName)
            }
        }

        @Volatile
        var current: Mode1AccessibilityService? = null
            private set
    }
}

internal fun dispatchBindingListenersSafely(
    listeners: Collection<() -> Unit>,
    onFailure: (Throwable) -> Unit = {},
) {
    for (listener in listeners) {
        runCatching { listener() }.onFailure(onFailure)
    }
}

internal class Mode1WindowEventThrottle(
    private val duplicateWindowMs: Long = 80L,
) {
    private var lastWindowEventType: Int = -1
    private var lastPackage: String? = null
    private var lastEventTime: Long = Long.MIN_VALUE

    @Synchronized
    fun shouldProcess(eventType: Int, packageName: String, eventTime: Long): Boolean {
        val duplicate = eventType == lastWindowEventType && packageName == lastPackage &&
            eventTime >= lastEventTime && eventTime - lastEventTime < duplicateWindowMs
        if (!duplicate) {
            lastWindowEventType = eventType
            lastPackage = packageName
            lastEventTime = eventTime
        }
        return !duplicate
    }
}

internal object Mode1AccessibilityEventPolicy {
    fun isApplicationWindow(sourceType: Int?, matchingApplicationWindow: Boolean): Boolean =
        sourceType == AccessibilityWindowInfo.TYPE_APPLICATION ||
            (sourceType == null && matchingApplicationWindow)

    fun shouldRouteViewTouch(eventType: Int): Boolean =
        eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
}

/** Keeps the last confirmed application through transient gaps in accessibility window data. */
internal class Mode1TaskForeground {
    private var lastObserved: Pair<String, String>? = null

    fun resolve(run: Mode1UserPause, observedPackage: String?): String? {
        if (observedPackage != null) lastObserved = run.taskId to observedPackage
        return lastObserved?.takeIf { it.first == run.taskId }?.second ?: run.snapshot.foreground
    }
}

internal fun Mode1UserPause.isLoopTargetForeground(pkg: String?): Boolean {
    val state = snapshot
    return pkg != null && isExternalPackage(pkg) && pkg == (state.targetPackage ?: state.foreground)
}

internal fun Mode1UserPause.canUseLoopAction(foreground: String?, marsPackage: String, requireTarget: Boolean): Boolean =
    foreground != marsPackage && (!requireTarget || isLoopTargetForeground(foreground))
