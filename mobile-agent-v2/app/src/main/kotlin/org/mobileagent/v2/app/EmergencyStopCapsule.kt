package org.mobileagent.v2.app

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.MainThread
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.terminal.AgentRunState
import org.mobileagent.v2.app.ui.ResponsiveInsetsAndroidAdapter
import org.mobileagent.v2.app.ui.edge.EdgeAction
import org.mobileagent.v2.app.ui.edge.EdgeEffect
import org.mobileagent.v2.app.ui.edge.EdgePanelFocusPolicy
import org.mobileagent.v2.app.ui.edge.EdgePanelSpec
import org.mobileagent.v2.app.ui.edge.EdgeScreen
import org.mobileagent.v2.app.ui.edge.EdgeSnapGeometry
import org.mobileagent.v2.app.ui.input.MarsControlConfig
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.spi.RectPx
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.mobileagent.v2.app.ui.timeline.MarsWorkbenchStateModel
import org.mobileagent.v2.app.ui.widget.EdgeOverlayWindowAdapter
import org.mobileagent.v2.app.ui.widget.MarsEdgePanelOverlayView
import org.mobileagent.v2.app.voice.VoiceEstopBadgeState
import org.mobileagent.v2.kernel.Gate1TaintScanner

/**
 * Owns a system-style free-drag magnetic Edge Panel overlay window and replays task / voice /
 * emergency state when its host service changes (Track B2-3).
 */
@MainThread
internal object EmergencyStopCapsule {
    private val taskState = TaskCapsuleState(SystemClock::elapsedRealtime)
    private val bus = EmergencyStopBus.GLOBAL
    private val mainHandler = Handler(Looper.getMainLooper())
    private val heartbeat = TaskCapsuleHeartbeat(
        nowMillis = SystemClock::elapsedRealtime,
        schedule = { callback, delay -> mainHandler.postDelayed(callback, delay) },
        cancel = mainHandler::removeCallbacks,
        render = ::renderPhase,
    )
    private val hosts = TaskCapsuleHosts<Context>(::addEdgeOverlay, ::removeEdgeOverlay, ::replayFlags)

    private data class AttachedEdge(
        val view: MarsEdgePanelOverlayView,
        val manager: WindowManager,
        val params: WindowManager.LayoutParams,
        val experience: MarsExperiencePreferences,
    )

    private var attached: AttachedEdge? = null
    private var voiceActive: Boolean = false
    private var orderStepBadge: String? = null
    private var orderAttentionDetail: String? = null
    private var voiceEstopState = VoiceEstopBadgeState.DISARMED
    private var activePalette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var controlConfigListenerRegistered = false
    private val controlConfigListener: (MarsControlConfig) -> Unit = { config ->
        mainHandler.post {
            attached?.let { current ->
                current.view.setConfig(
                    config.toEdgePanelConfig().copy(elderCare = current.experience.mode == MarsExperienceMode.ELDER_CARE),
                )
            }
        }
    }

    fun publish(phase: TaskCapsulePhase) = taskState.publish(phase)
    fun setVisible(visible: Boolean) = taskState.setVisible(visible)
    fun clearTask() = taskState.clearTask()
    fun setKeepScreenOn(enabled: Boolean) = taskState.setKeepScreenOn(enabled, bus.isKilled())
    fun snapshot(): TaskCapsuleSnapshot = taskState.snapshot(bus.isKilled())

    /** Temporarily removes the sidebar window from hit testing while an accessibility gesture runs. */
    fun <T> withGesturePassThrough(
        target: RectPx?, deadlineNanos: Long,
        gestureStart: Pair<Float, Float>? = null,
        gestureEnd: Pair<Float, Float>? = null,
        dispatch: () -> T,
    ): T? {
        val ready = CompletableFuture<Boolean>()
        mainHandler.post {
            if (ready.isCancelled) return@post
            val current = attached
            if (current == null) {
                ready.complete(true)
                return@post
            }
            val previousX = current.params.x
            val previousFlags = current.params.flags
            val width = current.params.width
            val height = current.params.height
            val screen = readScreenMetrics(current.view.context, current.manager)
            val handle = android.graphics.Rect(previousX, current.params.y, previousX + width, current.params.y + height)
            val safeMarginPx = 16f * current.view.resources.displayMetrics.density
            val targetRect = target?.let { android.graphics.Rect(it.left, it.top, it.right, it.bottom) }
            val overlayRect = org.mobileagent.v2.app.ui.widget.OverlayCollisionPolicy.Rect(
                handle.left.toFloat(), handle.top.toFloat(), handle.right.toFloat(), handle.bottom.toFloat(),
            )
            val targetPolicyRect = targetRect?.let { org.mobileagent.v2.app.ui.widget.OverlayCollisionPolicy.Rect(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat()) }
            val targetCollision = targetPolicyRect?.let {
                org.mobileagent.v2.app.ui.widget.OverlayCollisionPolicy.decide(it, overlayRect, safeMarginPx) != org.mobileagent.v2.app.ui.widget.OverlayCollisionPolicy.Action.KEEP
            } == true
            val pathCollision = gestureStart != null && gestureEnd != null &&
                org.mobileagent.v2.app.ui.widget.OverlayCollisionPolicy.pathRequiresHide(
                    gestureStart.first, gestureStart.second, gestureEnd.first, gestureEnd.second, overlayRect, safeMarginPx,
                )
            if (!targetCollision && !pathCollision) {
                ready.complete(true)
                return@post
            }
            if (targetCollision || pathCollision) {
                current.params.x = if (previousX <= screen.widthPx / 2) screen.widthPx - width else 0
                current.params.flags = current.params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            if (!updateWindowLayout(current)) {
                current.params.x = previousX
                current.params.flags = previousFlags
                ready.complete(false)
            } else {
                current.view.setTag(R.id.emergency_stop_capsule, intArrayOf(previousX, previousFlags))
                if (!ready.complete(true)) {
                    current.params.x = previousX
                    current.params.flags = previousFlags
                    updateWindowLayout(current)
                    current.view.setTag(R.id.emergency_stop_capsule, null)
                }
            }
        }
        val prepared = try {
            val remaining = (deadlineNanos - SystemClock.elapsedRealtimeNanos()).coerceAtLeast(0L)
            ready.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(250)), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            false
        } catch (_: InterruptedException) {
            ready.cancel(false)
            Thread.currentThread().interrupt()
            false
        }
        if (!prepared) {
            ready.cancel(false)
            return null
        }
        return try {
            dispatch()
        } finally {
            mainHandler.post {
                val current = attached
                val previous = current?.view?.getTag(R.id.emergency_stop_capsule) as? IntArray ?: return@post
                current.params.x = previous[0]
                current.params.flags = previous[1]
                updateWindowLayout(current)
                current.view.setTag(R.id.emergency_stop_capsule, null)
            }
        }
    }

    fun applyPalette(palette: MarsPalette) {
        activePalette = palette
        attached?.let { it.view.applyPalette(palette, it.experience.mode == MarsExperienceMode.ELDER_CARE) }
    }

    fun setVoiceActive(active: Boolean) {
        if (voiceActive == active) return
        voiceActive = active
        syncActivity(snapshot().phase)
    }

    fun setOrderStatus(stepBadge: String?, attentionDetail: String?) {
        orderStepBadge = stepBadge
        orderAttentionDetail = attentionDetail
        val update = {
            attached?.view?.apply {
                setOrderStatus(stepBadge, attentionDetail)
                setStreamingActive(attentionDetail?.contains("模型生成中") == true)
            }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) update() else mainHandler.post(update)
    }

    fun setVoiceEstopState(state: VoiceEstopBadgeState) {
        voiceEstopState = state
        val update = { attached?.view?.setVoiceEstopState(state); Unit }
        if (Looper.myLooper() == Looper.getMainLooper()) update() else mainHandler.post(update)
    }

    /** Collapses expanded capsule / active drag immediately (e.g., on emergency stop or hardware key trigger). */
    fun bindTeaching(snapshot: org.mobileagent.v2.app.teaching.GuiTeachingOverlaySnapshot) {
        attached?.view?.bindTeaching(snapshot)
    }

    fun openReaderPanel(): Boolean = attached?.view?.openReaderPanel() == true

    fun toggleTeaching(): Boolean = attached?.view?.togglePanel() == true

    fun resetPanel() {
        val run = {
            attached?.view?.resetToDockedState()
            syncActivity(snapshot().phase)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else mainHandler.post(run)
    }

    fun reconcile(accessibility: Mode1AccessibilityService?, foreground: EmergencyStopForegroundService?): OverlayStatus {
        val snapshot = snapshot()
        val isAttached = try {
            val fallback = if (snapshot.visible && accessibility == null) {
                foreground?.takeIf { Settings.canDrawOverlays(it) }
            } else null
            hosts.reconcile(snapshot, accessibility, fallback)
        } catch (error: RuntimeException) {
            EmergencyStopForegroundService.reportDiagnostic("OVERLAY_ATTACH_FAILED", error)
            return OverlayStatus(OverlayReadyState.UNAVAILABLE, "OVERLAY_ATTACH_FAILED", foreground != null)
        }
        if (isAttached) {
            heartbeat.show(snapshot.phase, snapshot.startedAtMillis)
            syncActivity(snapshot.phase)
            return OverlayStatus(OverlayReadyState.ATTACHED, servicePromoted = foreground != null)
        }
        if (!snapshot.visible) return OverlayStatus(OverlayReadyState.STOPPED, servicePromoted = foreground != null)
        return OverlayStatus(OverlayReadyState.UNAVAILABLE, "OVERLAY_PERMISSION_REQUIRED", foreground != null)
    }

    private fun addEdgeOverlay(host: TaskCapsuleHost<Context>, snapshot: TaskCapsuleSnapshot) {
        val context = if (host.windowType == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R
        ) {
            host.owner
        } else {
            val display = checkNotNull(host.owner.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY))
            host.owner.createDisplayContext(display).createWindowContext(host.windowType, null)
        }
        val appContext = host.owner.applicationContext
        val manager = context.getSystemService(WindowManager::class.java)
        val screen = readScreenMetrics(context, manager)
        val boxW = screen.px(EdgePanelSpec.HIT_W_DP)
        val boxH = screen.px(EdgePanelSpec.HIT_H_DP)
        val params = WindowManager.LayoutParams(
            boxW,
            boxH,
            host.windowType,
            taskWindowFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                snapshot.keepScreenOn,
            ),
            PixelFormat.TRANSLUCENT,
        ).apply {
            setTitle("Abel Edge Panel")
            gravity = Gravity.TOP or Gravity.LEFT
            x = EdgeSnapGeometry.xFor(screen, org.mobileagent.v2.app.ui.edge.EdgeDock.DEFAULT.side, boxW)
            y = EdgeSnapGeometry.topFor(screen, org.mobileagent.v2.app.ui.edge.EdgeDock.DEFAULT, boxH)
        }

        val adapter = object : EdgeOverlayWindowAdapter {
            override fun screenMetrics(): EdgeScreen = readScreenMetrics(context, manager)
            override fun currentWindowOrigin(): Pair<Float, Float> = params.x.toFloat() to params.y.toFloat()
            override fun updateWindow(
                xPx: Int,
                yPx: Int,
                widthPx: Int,
                heightPx: Int,
                watchOutsideTouch: Boolean,
                focusable: Boolean,
            ) {
                val current = attached?.takeIf { it.params === params } ?: return
                current.params.x = xPx
                current.params.y = yPx
                current.params.width = widthPx
                current.params.height = heightPx
                val watchFlag = WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                current.params.flags = if (watchOutsideTouch) {
                    current.params.flags or watchFlag
                } else {
                    current.params.flags and watchFlag.inv()
                }
                current.params.flags = EdgePanelFocusPolicy.applyFocusable(
                    baseFlags = current.params.flags,
                    focusable = focusable,
                    notFocusableFlag = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    notTouchModalFlag = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                )
                current.params.softInputMode = if (focusable) {
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                } else {
                    0
                }
                updateWindowLayout(current)
            }
        }

        val resolvedPalette = runCatching { MarsThemeController(appContext).palette() }.getOrDefault(activePalette)
        activePalette = resolvedPalette
        val controlConfig = MarsControlPrefsStore.load(appContext)
        val experience = MarsExperiencePreferences(appContext)
        val edgeView = MarsEdgePanelOverlayView(
            context,
            overlayWindowAdapter = adapter,
            currentTaskId = { if (bus.isKilled()) null else TaskRuntime.get(appContext).edgeTaskId() },
        ).apply {
            id = R.id.emergency_stop_capsule
            setOrderStatus(orderStepBadge, orderAttentionDetail)
            setStreamingActive(orderAttentionDetail?.contains("模型生成中") == true)
            setVoiceEstopState(voiceEstopState)
            applyPalette(resolvedPalette, experience.mode == MarsExperienceMode.ELDER_CARE)
            setConfig(controlConfig.toEdgePanelConfig().copy(elderCare = experience.mode == MarsExperienceMode.ELDER_CARE))
            onFeedbackCue = { cue ->
                runCatching { TaskRuntime.get(appContext).emitFeedbackCue(cue) }
            }
            onActionSelected = { request -> handleEdgeAction(appContext, request) }
        }
        val initialDock = edgeView.currentDock
        params.x = EdgeSnapGeometry.xFor(screen, initialDock.side, boxW)
        params.y = EdgeSnapGeometry.topFor(screen, initialDock, boxH)

        manager.addView(edgeView, params)
        val created = AttachedEdge(edgeView, manager, params, experience)
        attached = created
        if (!controlConfigListenerRegistered) {
            MarsControlPrefsStore.addListener(controlConfigListener)
            controlConfigListenerRegistered = true
        }
        syncActivity(snapshot.phase)
    }

    private fun removeEdgeOverlay() {
        val current = attached
        attached = null
        try {
            heartbeat.stop()
            if (current != null) {
                try {
                    current.manager.removeViewImmediate(current.view)
                } catch (_: Exception) {
                    // WindowManager may reject a stale token/display during teardown. Always finish
                    // best-effort removal and static cleanup instead of leaving the old service
                    // context, view, or preference listener attached.
                    runCatching { current.manager.removeView(current.view) }
                }
            }
        } finally {
            attached = null
            runCatching { MarsControlPrefsStore.removeListener(controlConfigListener) }
            controlConfigListenerRegistered = false
        }
    }

    private fun replayFlags(snapshot: TaskCapsuleSnapshot): Boolean {
        val current = checkNotNull(attached)
        val previous = current.params.flags
        val flags = taskWindowFlags(previous, snapshot.keepScreenOn)
        if (flags == previous) return true
        current.params.flags = flags
        if (updateWindowLayout(current)) return true
        current.params.flags = previous
        return false
    }

    private fun renderPhase(phase: TaskCapsulePhase, @Suppress("UNUSED_PARAMETER") label: String) {
        syncActivity(phase)
    }

    private fun syncActivity(phase: TaskCapsulePhase) {
        val current = attached ?: return
        val edgeActivity = MarsWorkbenchStateModel.resolveEdgeActivity(
            phase = phase,
            voiceActive = voiceActive,
            emergencyKilled = bus.isKilled(),
        )
        current.view.setActivity(edgeActivity, voiceLive = voiceActive)
    }

    private fun TaskRuntime.edgeTaskId(): String? =
        (mode1.runLease ?: mode1.firstHopLease.get())?.takeIf(guiLease::isHeld)?.sessionId

    private fun handleEdgeAction(appContext: Context, request: EdgeEffect.Perform) {
        when (request.action) {
            EdgeAction.EMERGENCY_STOP -> {
                bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
                resetPanel()
                showKilledReceiptToast(appContext)
            }
            EdgeAction.CANCEL_TASK -> {
                val taskId = request.taskId ?: return
                val runtime = TaskRuntime.get(appContext)
                val accepted = !bus.isKilled() && runtime.edgeTaskId() == taskId && runtime.cancelActiveForegroundTask()
                val message = if (accepted) {
                    runtime.emitFeedbackCue(MarsFeedbackCue.MICRO_DETENT)
                    "已请求结束当前任务"
                } else {
                    attached?.view?.onTaskEndRejected(taskId)
                    "任务已结束或已切换"
                }
                Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
            }
            EdgeAction.TOGGLE_VOICE -> {
                val runtime = TaskRuntime.get(appContext)
                if (runtime.voiceOrchestrator.currentUiState().isActive) {
                    runtime.runVoiceIo { runtime.voiceOrchestrator.stopSession("edge_panel_toggle") }
                } else {
                    launchMainActivity(appContext, toggleVoice = true)
                }
            }
            EdgeAction.DISPATCH_TASK -> dispatchTaskFromEdge(appContext, request.text)
            EdgeAction.OPEN_MARS -> launchMainActivity(appContext, toggleVoice = false)
        }
    }

    private fun dispatchTaskFromEdge(appContext: Context, rawText: String?) {
        val text = rawText?.trim().orEmpty()
        if (text.isBlank() || bus.isKilled()) return
        val runtime = TaskRuntime.get(appContext)
        if (runtime.elderCare) {
            Toast.makeText(appContext, "关怀模式下暂不支持侧边发任务", Toast.LENGTH_SHORT).show()
            return
        }
        if (Gate1TaintScanner.containsTaint(text)) {
            runtime.emitFeedbackCue(MarsFeedbackCue.HARD_STOP)
            Toast.makeText(appContext, "安全检查已拦截这条任务", Toast.LENGTH_SHORT).show()
            return
        }
        if (runtime.mode1.runningTask || runtime.mode1.firstHopInFlight) {
            submitEdgeSteeringWhenSessionAvailable(appContext, runtime, text)
            return
        }
        dispatchNewTaskFromEdge(appContext, runtime, text)
    }

    private fun submitEdgeSteeringWhenSessionAvailable(appContext: Context, runtime: TaskRuntime, text: String) {
        val activeSessionId = runtime.activeChatSessionId
        if (activeSessionId != null) {
            submitEdgeSteering(appContext, runtime, activeSessionId, text)
            return
        }
        runtime.runChatIo {
            val sessionId = runCatching { runtime.chatSessionId() }.getOrNull()
            mainHandler.post {
                if (bus.isKilled()) return@post
                if (sessionId == null) {
                    Toast.makeText(appContext, "当前会话暂不可用", Toast.LENGTH_SHORT).show()
                    return@post
                }
                if (!runtime.mode1.runningTask && !runtime.mode1.firstHopInFlight) {
                    dispatchNewTaskFromEdge(appContext, runtime, text)
                    return@post
                }
                submitEdgeSteering(appContext, runtime, sessionId, text)
            }
        }
    }

    private fun submitEdgeSteering(appContext: Context, runtime: TaskRuntime, sessionId: String, text: String) {
        if (bus.isKilled()) return
        when (runtime.activeTaskSteering.tryOffer(sessionId, text)) {
            SteeringSubmission.ACCEPTED -> {
                runtime.emitFeedbackCue(MarsFeedbackCue.ACK_TICK)
                runtime.mode1.traceSteeringAccepted?.invoke(sessionId)
                Toast.makeText(appContext, "已补充到当前控机任务", Toast.LENGTH_SHORT).show()
            }
            SteeringSubmission.TAINT_BLOCKED -> Toast.makeText(appContext, "安全检查已拦截补充要求", Toast.LENGTH_SHORT).show()
            SteeringSubmission.L2_REQUIRED -> Toast.makeText(appContext, "补充要求需要在 Abel 中完成高风险审批", Toast.LENGTH_SHORT).show()
            else -> Toast.makeText(appContext, "当前控机任务未接受补充要求", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dispatchNewTaskFromEdge(appContext: Context, runtime: TaskRuntime, text: String) {
        if (bus.isKilled()) return
        val workstationState = runtime.workstationController.state().agentState
        if (EmergencyStopTaskDispatchPolicy.isWorkstationRunning(workstationState)) {
            Toast.makeText(appContext, "当前工作站任务正在运行，请稍后再发新任务", Toast.LENGTH_SHORT).show()
            return
        }
        mainHandler.post {
            if (bus.isKilled()) return@post
            val activity = runtime.mode1.activity?.takeUnless { it.isDestroyed }
            if (activity?.dispatchEdgeTaskText(text) != true) {
                launchMainActivity(appContext, toggleVoice = false, taskText = text)
            }
        }
    }

    private fun launchMainActivity(appContext: Context, toggleVoice: Boolean, taskText: String? = null) {
        try {
            val intent = Intent(appContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                if (toggleVoice) putExtra(MainActivity.EXTRA_TOGGLE_VOICE, true)
                taskText?.let { putExtra(MainActivity.EXTRA_EDGE_TASK_TEXT, it) }
            }
            appContext.startActivity(intent)
        } catch (error: RuntimeException) {
            EmergencyStopForegroundService.reportDiagnostic("EDGE_OPEN_MARS_FAILED", error)
            Toast.makeText(appContext, "暂时无法打开 Abel，请从桌面进入。", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateWindowLayout(current: AttachedEdge): Boolean = try {
        current.manager.updateViewLayout(current.view, current.params)
        true
    } catch (error: RuntimeException) {
        EmergencyStopForegroundService.reportDiagnostic("OVERLAY_UPDATE_FAILED", error)
        false
    }

    private fun readScreenMetrics(context: Context, manager: WindowManager): EdgeScreen {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = manager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            return EdgeScreen(
                widthPx = metrics.bounds.width().coerceAtLeast(1),
                heightPx = metrics.bounds.height().coerceAtLeast(1),
                safeTopPx = insets.top.coerceAtLeast(0),
                safeBottomPx = insets.bottom.coerceAtLeast(0),
                density = density,
            )
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        manager.defaultDisplay.getMetrics(dm)
        val rootInsets = attached?.view?.takeIf { it.isAttachedToWindow }?.rootWindowInsets
        val legacy = ResponsiveInsetsAndroidAdapter.resolveLegacySafeInsets(context, rootInsets)
        return EdgeScreen(
            widthPx = dm.widthPixels.coerceAtLeast(1),
            heightPx = dm.heightPixels.coerceAtLeast(1),
            safeTopPx = legacy.topPx,
            safeBottomPx = legacy.bottomPx,
            density = density,
        )
    }
}

internal const val ESTOP_RECEIPT_TOAST = "已物理急停 · 所有控机与语音任务已中止"
internal const val ESTOP_RECEIPT_THROTTLE_MS = 1_500L

@Volatile
private var lastEstopReceiptToastAtMs: Long = Long.MIN_VALUE

internal fun estopReceiptToastDue(nowMs: Long, lastMs: Long): Boolean =
    lastMs == Long.MIN_VALUE || nowMs - lastMs >= ESTOP_RECEIPT_THROTTLE_MS

/** One clear receipt for the E-Stop tap; throttled so overlay + activity paths never double-toast. */
internal fun showKilledReceiptToast(context: Context, nowMs: Long = SystemClock.elapsedRealtime()) {
    if (!estopReceiptToastDue(nowMs, lastEstopReceiptToastAtMs)) return
    lastEstopReceiptToastAtMs = nowMs
    runCatching { Toast.makeText(context.applicationContext, ESTOP_RECEIPT_TOAST, Toast.LENGTH_LONG).show() }
}

internal object EmergencyStopTaskDispatchPolicy {
    fun isWorkstationRunning(state: AgentRunState): Boolean = when (state) {
        is AgentRunState.Planning,
        is AgentRunState.AwaitingPlanApproval,
        is AgentRunState.Running,
        is AgentRunState.WaitingL2Approval,
        is AgentRunState.PendingFinalReview,
        -> true
        is AgentRunState.Idle,
        is AgentRunState.Completed,
        is AgentRunState.HaltedByEmergencyStop,
        is AgentRunState.Failed,
        -> false
    }
}

internal fun taskWindowFlags(flags: Int, keepScreenOn: Boolean): Int {
    val keepScreenOnFlag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
    return if (keepScreenOn) flags or keepScreenOnFlag else flags and keepScreenOnFlag.inv()
}
