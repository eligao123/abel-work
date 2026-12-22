package org.mobileagent.v2.app.ui.edge

import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.screen.AnalysisTrack
import org.mobileagent.v2.app.screen.EdgeScreenAnalysisCompleted
import org.mobileagent.v2.app.screen.ScreenAnalysisPreset
import org.mobileagent.v2.app.screen.ScreenAnalysisPromptBuilder
import org.mobileagent.v2.app.screen.ScreenAnalysisResult
import org.mobileagent.v2.app.screen.ScreenCaptureMode
import org.mobileagent.v2.app.voice.VoiceEstopBadgeState
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import kotlin.math.abs

/**
 * One UI–style free-drag edge handle — pure geometry, gesture classification and state machine.
 * Android views only render [EdgePanelRender] and forward pointer events; every decision lives here.
 */
enum class EdgeSide { LEFT, RIGHT }

data class EdgeDock(val side: EdgeSide, val yFraction: Float) {
    init {
        require(yFraction.isFinite() && yFraction in 0f..1f) { "yFraction must be within 0..1" }
    }

    fun encode(): String = "${side.name}:${"%.4f".format(java.util.Locale.ROOT, yFraction)}"

    companion object {
        /** Lower-right thumb arc on a 6.2" phone; keeps clear of the OS side panel default (0.30-0.45). */
        val DEFAULT = EdgeDock(EdgeSide.RIGHT, 0.64f)

        /** Corrupt / foreign persisted values fall back to [DEFAULT] instead of throwing. */
        fun decode(raw: String?): EdgeDock {
            val parts = raw?.split(':') ?: return DEFAULT
            if (parts.size != 2) return DEFAULT
            val side = EdgeSide.entries.firstOrNull { it.name == parts[0] } ?: return DEFAULT
            val y = parts[1].toFloatOrNull()?.takeIf { it.isFinite() && it in 0f..1f } ?: return DEFAULT
            return EdgeDock(side, y)
        }
    }
}

/** What the runtime is doing; drives breathing color and whether the handle may hide. */
enum class EdgeActivity { IDLE, RUNNING, VOICE_LIVE, ATTENTION, HALTED }

enum class EdgeVisual { HIDDEN, DOCKED, BREATHING, DRAGGING, EXPANDED }

enum class EdgeAction { EMERGENCY_STOP, CANCEL_TASK, TOGGLE_VOICE, DISPATCH_TASK, OPEN_MARS }

enum class EdgeAnalysisPhase { IDLE, ANALYZING, RESULT, ERROR }

data class EdgeAnalysisCardState(
    val phase: EdgeAnalysisPhase = EdgeAnalysisPhase.IDLE,
    val preset: ScreenAnalysisPreset = ScreenAnalysisPreset.GENERAL,
    val captureMode: ScreenCaptureMode = ScreenCaptureMode.AUTO,
    val requestId: Long = 0L,
    val title: String = "",
    val summary: String = "",
    val badgeLabel: String? = null,
    val notice: String? = null,
    val semantic: MarsSemantic = MarsSemantic.NEUTRAL,
    val elapsedMs: Long = 0L,
    val handoffContext: String? = null,
    val canCopy: Boolean = false,
    val canSendToMainChat: Boolean = false,
    val followUps: List<org.mobileagent.v2.app.screen.ScreenFollowUpAction> = emptyList(),
    val stitchLabel: String? = null,
)

object EdgeHandleStepFormatter {
    private val STEP_TAG = Regex("""\bS[0-9]\b""")

    fun compactStepTag(orderStepBadge: String?): String? {
        val badge = orderStepBadge?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return STEP_TAG.find(badge)?.value
            ?: badge.substringBefore(" ·").trim().takeIf { it.length in 1..3 }
    }
}

object EdgeVoiceEstopIndicator {
    fun dotColor(palette: MarsPalette, state: VoiceEstopBadgeState): Int? = when (state) {
        VoiceEstopBadgeState.ARMED_READY -> palette.accentSuccess
        VoiceEstopBadgeState.DEGRADED_OFFLINE -> palette.textHint
        VoiceEstopBadgeState.DISARMED -> null
    }
}

/** Presentation and availability of the ordinary task-end action. */
enum class EdgeTaskEndState(val label: String, val enabled: Boolean) {
    UNAVAILABLE("无可结束的任务", false),
    READY("结束当前任务", true),
    CONFIRM("确认结束任务", true),
    ENDING("正在结束任务…", false),
}

enum class ExpandDirection { TOWARD_LEFT, TOWARD_RIGHT }

object EdgePanelSpec {
    const val DOCKED_W_DP = 4
    const val DOCKED_H_DP = 56
    const val BREATHING_W_DP = 8
    const val BREATHING_H_DP = 64
    const val DRAGGING_W_DP = 10
    const val DRAGGING_H_DP = 64
    /** Invisible hit target; deliberately narrow so the system back-gesture strip stays usable. */
    const val HIT_W_DP = 24
    const val HIT_H_DP = 72
    const val DRAG_SLOP_DP = 8f
    const val INWARD_SWIPE_DP = 18f
    const val LONG_PRESS_DRAG_MS = 400L
    /** Horizontal fling projection window used to pick the docking side. */
    const val FLING_PROJECTION_S = 0.12f
    const val EXPANDED_W_DP = 56
    const val EXPANDED_ITEM_DP = 52
    const val CONFIRM_END_MIN_MS = 350L
    const val CONFIRM_END_TIMEOUT_MS = 6_000L
    const val ACTION_DEBOUNCE_MS = 600L
    const val EXPANDED_PADDING_DP = 8
    const val EDGE_SAFE_MARGIN_DP = 16
    const val DOCKED_IDLE_ALPHA = 0.45f

    /** Top-to-bottom order; e-stop first and visually separated by a divider. */
    val ACTIONS: List<EdgeAction> = listOf(
        EdgeAction.EMERGENCY_STOP,
        EdgeAction.CANCEL_TASK,
        EdgeAction.TOGGLE_VOICE,
        EdgeAction.DISPATCH_TASK,
        EdgeAction.OPEN_MARS,
    )

    fun expandedHeightDp(): Int = ACTIONS.size * EXPANDED_ITEM_DP + 2 * EXPANDED_PADDING_DP
}

/** Screen geometry in px; `safeTopPx` / `safeBottomPx` already include status bar / gesture bar insets. */
data class EdgeScreen(
    val widthPx: Int,
    val heightPx: Int,
    val safeTopPx: Int,
    val safeBottomPx: Int,
    val density: Float,
) {
    init {
        require(widthPx > 0 && heightPx > 0) { "screen must be non-empty" }
        require(density > 0f && density.isFinite()) { "density must be positive" }
        require(safeTopPx >= 0 && safeBottomPx >= 0) { "insets must be non-negative" }
    }

    fun px(dp: Float): Float = dp * density
    fun px(dp: Int): Int = (dp * density + 0.5f).toInt()

    /** Usable vertical band for the handle/capsule top edge. */
    fun topRange(itemHeightPx: Int): IntRange {
        val margin = px(EdgePanelSpec.EDGE_SAFE_MARGIN_DP)
        val min = safeTopPx + margin
        val max = (heightPx - safeBottomPx - margin - itemHeightPx).coerceAtLeast(min)
        return min..max
    }
}

data class EdgeSnapTarget(val dock: EdgeDock, val xPx: Int, val yPx: Int)

object EdgeSnapGeometry {

    /**
     * Picks the nearest edge for a released handle (optionally projected by horizontal fling velocity)
     * and converts the vertical position into a persisted fraction of the safe band.
     */
    fun snap(
        screen: EdgeScreen,
        handleLeftPx: Float,
        handleTopPx: Float,
        handleWidthPx: Int,
        handleHeightPx: Int,
        velocityXPxPerS: Float = 0f,
    ): EdgeSnapTarget {
        val centerX = handleLeftPx + handleWidthPx / 2f
        val projected = centerX + (if (velocityXPxPerS.isFinite()) velocityXPxPerS else 0f) * EdgePanelSpec.FLING_PROJECTION_S
        val side = if (projected < screen.widthPx / 2f) EdgeSide.LEFT else EdgeSide.RIGHT
        val range = screen.topRange(handleHeightPx)
        val top = handleTopPx.coerceIn(range.first.toFloat(), range.last.toFloat())
        val span = (range.last - range.first).toFloat()
        val fraction = if (span <= 0f) 0f else ((top - range.first) / span).coerceIn(0f, 1f)
        val dock = EdgeDock(side, fraction)
        return EdgeSnapTarget(dock, xFor(screen, side, handleWidthPx), topFor(screen, dock, handleHeightPx))
    }

    fun xFor(screen: EdgeScreen, side: EdgeSide, widthPx: Int): Int =
        if (side == EdgeSide.LEFT) 0 else (screen.widthPx - widthPx).coerceAtLeast(0)

    fun topFor(screen: EdgeScreen, dock: EdgeDock, heightPx: Int): Int {
        val range = screen.topRange(heightPx)
        return range.first + ((range.last - range.first) * dock.yFraction + 0.5f).toInt()
    }

    /** Keeps a dragged handle fully on-screen and out of status/gesture bars. */
    fun clampDrag(screen: EdgeScreen, leftPx: Float, topPx: Float, widthPx: Int, heightPx: Int): Pair<Float, Float> {
        val range = screen.topRange(heightPx)
        val maxLeft = (screen.widthPx - widthPx).coerceAtLeast(0).toFloat()
        return leftPx.coerceIn(0f, maxLeft) to topPx.coerceIn(range.first.toFloat(), range.last.toFloat())
    }

    /** Re-centers the expanded capsule on the handle while keeping it inside the safe band. */
    fun expandedTop(
        screen: EdgeScreen,
        dock: EdgeDock,
        handleHeightPx: Int,
        capsuleHeightPx: Int = screen.px(EdgePanelSpec.expandedHeightDp()),
    ): Int {
        val handleCenter = topFor(screen, dock, handleHeightPx) + handleHeightPx / 2
        val range = screen.topRange(capsuleHeightPx)
        return (handleCenter - capsuleHeightPx / 2).coerceIn(range.first, range.last)
    }

    fun expandDirection(side: EdgeSide): ExpandDirection =
        if (side == EdgeSide.RIGHT) ExpandDirection.TOWARD_LEFT else ExpandDirection.TOWARD_RIGHT

    /** Linear interpolation of the snap animation at eased progress (for JVM-verifiable trajectories). */
    fun snapFrame(fromX: Float, fromY: Float, target: EdgeSnapTarget, linearProgress: Float): Pair<Float, Float> {
        val e = MarsMotion.ease(org.mobileagent.v2.app.ui.theme.MarsEasing.DAMPED_SNAP, linearProgress)
        return (fromX + (target.xPx - fromX) * e) to (fromY + (target.yPx - fromY) * e)
    }
}

data class EdgeRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun overlaps(other: EdgeRect, marginPx: Int = 0): Boolean =
        left - marginPx < other.right && right + marginPx > other.left &&
            top - marginPx < other.bottom && bottom + marginPx > other.top
}

object EdgeGestureSafety {
    fun exclusionBounds(width: Int, height: Int): EdgeRect =
        EdgeRect(0, 0, width.coerceAtLeast(0), height.coerceAtLeast(0))

    fun shouldFlip(target: EdgeRect, handle: EdgeRect, safetyMarginPx: Int): Boolean =
        target.overlaps(handle, safetyMarginPx.coerceAtLeast(0))

    fun <T> dispatchWithTouchableRestore(setTouchable: (Boolean) -> Unit, dispatch: () -> T): T {
        setTouchable(false)
        return try {
            dispatch()
        } finally {
            setTouchable(true)
        }
    }
}

/** Gesture signals emitted by [EdgeGestureTracker]. */
sealed interface EdgeGestureSignal {
    data object Tap : EdgeGestureSignal
    data object InwardSwipe : EdgeGestureSignal
    data object DragStarted : EdgeGestureSignal
    data object EmergencyStop : EdgeGestureSignal
    data class DragMoved(val dxPx: Float, val dyPx: Float) : EdgeGestureSignal
    data class DragReleased(val dxPx: Float, val dyPx: Float, val velocityXPxPerS: Float) : EdgeGestureSignal
    data object Cancelled : EdgeGestureSignal
}

/**
 * Disambiguates tap / inward swipe (>= 18dp) / free drag (> 8dp) and long-press E-stop.
 * Inward-dominant motion is treated as a swipe.
 */
class EdgeGestureTracker(private val density: Float, private val side: () -> EdgeSide) {
    private enum class Phase { IDLE, PENDING, SWIPE_PENDING, SWIPED, DRAGGING }

    private var phase = Phase.IDLE
    private var downX = 0f
    private var downY = 0f
    private var downAtMs = 0L

    val isDragging: Boolean get() = phase == Phase.DRAGGING

    fun down(x: Float, y: Float, atMs: Long) {
        phase = Phase.PENDING
        downX = x
        downY = y
        downAtMs = atMs
    }

    /** A sustained press on the visible handle is a fast emergency stop. */
    fun longPressCheck(atMs: Long): EdgeGestureSignal? {
        if (phase == Phase.PENDING && atMs - downAtMs >= EdgePanelSpec.LONG_PRESS_DRAG_MS) {
            phase = Phase.SWIPED
            return EdgeGestureSignal.EmergencyStop
        }
        return null
    }

    fun move(x: Float, y: Float, atMs: Long): EdgeGestureSignal? {
        val dx = x - downX
        val dy = y - downY
        val inward = if (side() == EdgeSide.RIGHT) -dx else dx
        val slop = EdgePanelSpec.DRAG_SLOP_DP * density
        return when (phase) {
            Phase.IDLE, Phase.SWIPED -> null
            Phase.PENDING -> {
                longPressCheck(atMs)?.let { return it }
                if (abs(dx) <= slop && abs(dy) <= slop) return null
                if (inward > 0f && abs(dx) >= 1.5f * abs(dy)) {
                    phase = Phase.SWIPE_PENDING
                    swipeIfReached(inward)
                } else {
                    phase = Phase.DRAGGING
                    EdgeGestureSignal.DragStarted
                }
            }
            Phase.SWIPE_PENDING -> if (abs(dy) > abs(inward)) {
                // Turned into a vertical relocation; hand over to drag.
                phase = Phase.DRAGGING
                EdgeGestureSignal.DragStarted
            } else {
                swipeIfReached(inward)
            }
            Phase.DRAGGING -> EdgeGestureSignal.DragMoved(dx, dy)
        }
    }

    fun up(x: Float, y: Float, velocityXPxPerS: Float): EdgeGestureSignal? {
        val result = when (phase) {
            Phase.PENDING, Phase.SWIPE_PENDING -> EdgeGestureSignal.Tap
            Phase.DRAGGING -> EdgeGestureSignal.DragReleased(x - downX, y - downY, velocityXPxPerS)
            Phase.SWIPED, Phase.IDLE -> null
        }
        phase = Phase.IDLE
        return result
    }

    fun cancel(): EdgeGestureSignal? {
        val wasDragging = phase == Phase.DRAGGING
        phase = Phase.IDLE
        return if (wasDragging) EdgeGestureSignal.Cancelled else null
    }

    private fun swipeIfReached(inward: Float): EdgeGestureSignal? {
        if (inward >= EdgePanelSpec.INWARD_SWIPE_DP * density) {
            phase = Phase.SWIPED
            return EdgeGestureSignal.InwardSwipe
        }
        return null
    }
}

data class EdgePanelConfig(
    /** Only honored when a hardware-key cancel/stop binding is active (fail-closed: a stop path must stay visible). */
    val hideWhenIdle: Boolean = false,
    val hardwareKeyBindingActive: Boolean = false,
    val orderStepBadge: String? = null,
    val orderAttentionDetail: String? = null,
    val voiceEstopState: VoiceEstopBadgeState = VoiceEstopBadgeState.DISARMED,
    val elderCare: Boolean = false,
) {
    val effectiveHideWhenIdle: Boolean get() = hideWhenIdle && hardwareKeyBindingActive
}

data class EdgePanelRender(
    val visual: EdgeVisual,
    val dock: EdgeDock,
    val widthDp: Int,
    val heightDp: Int,
    val semantic: MarsSemantic,
    val breathing: Boolean,
    val idleAlpha: Float,
    val expandDirection: ExpandDirection,
    val actions: List<EdgeAction>,
    /** Toggle-voice label flips while a call is live. */
    val voiceLive: Boolean,
    val taskEnd: EdgeTaskEndState,
    val orderStepBadge: String? = null,
    val orderAttentionDetail: String? = null,
    val voiceEstopState: VoiceEstopBadgeState = VoiceEstopBadgeState.DISARMED,
    val analysisState: EdgeAnalysisCardState = EdgeAnalysisCardState(),
    val selectedAnalysisPreset: ScreenAnalysisPreset = ScreenAnalysisPreset.GENERAL,
    val selectedCaptureMode: ScreenCaptureMode = ScreenCaptureMode.AUTO,
    val analyzingPulse: Boolean = false,
)

sealed interface EdgeEffect {
    data class Cue(val cue: MarsFeedbackCue) : EdgeEffect
    data class PersistDock(val dock: EdgeDock) : EdgeEffect
    data class Perform(val action: EdgeAction, val taskId: String? = null, val text: String? = null) : EdgeEffect
    /** Schedule [EdgePanelStateMachine.onTick] at or after this monotonic time. */
    data class ScheduleCollapse(val atMs: Long) : EdgeEffect
    data class StartScreenAnalysis(
        val preset: ScreenAnalysisPreset,
        val captureMode: ScreenCaptureMode,
        val requestId: Long,
    ) : EdgeEffect
    data object CancelScreenAnalysis : EdgeEffect
    data class CopyAnalysisSummary(val text: String) : EdgeEffect
    data class OpenMainChatWithContext(val contextText: String) : EdgeEffect
}

internal data class EdgeTaskInputTransition(
    val focusable: Boolean,
    val clearDraft: Boolean,
    val collapsePanel: Boolean,
)

internal object EdgeTaskInputPolicy {
    fun opened() = EdgeTaskInputTransition(focusable = true, clearDraft = false, collapsePanel = false)

    fun closed() = EdgeTaskInputTransition(focusable = false, clearDraft = false, collapsePanel = false)

    fun submitted(rawText: String): EdgeTaskInputTransition? {
        if (rawText.trim().isEmpty()) return null
        return EdgeTaskInputTransition(focusable = false, clearDraft = true, collapsePanel = true)
    }
}

/** Single-threaded (main looper) controller for visual state; time is injected for JVM tests. */
class EdgePanelStateMachine(
    initialDock: EdgeDock = EdgeDock.DEFAULT,
    private var config: EdgePanelConfig = EdgePanelConfig(),
) {
    var dock: EdgeDock = initialDock
        private set
    var activity: EdgeActivity = EdgeActivity.IDLE
        private set
    private var expanded = false
    private var dragging = false
    private var collapseAtMs: Long? = null
    private var voiceLive = false
    private var taskId: String? = null
    private var confirmEndAtMs: Long? = null
    private var endingTask = false
    private val lastTapMs = mutableMapOf<EdgeAction, Long>()
    private var selectedPreset = ScreenAnalysisPreset.GENERAL
    private var selectedCaptureMode = ScreenCaptureMode.AUTO
    private var analysisRequestSeq = 0L
    private var lastAnalyzeTapMs: Long? = null
    private var analysisState = EdgeAnalysisCardState()

    fun updateConfig(next: EdgePanelConfig) {
        config = next
    }

    fun updateOrderStatus(stepBadge: String?, attentionDetail: String?) {
        config = config.copy(orderStepBadge = stepBadge, orderAttentionDetail = attentionDetail)
    }

    fun updateVoiceEstopState(state: VoiceEstopBadgeState) {
        config = config.copy(voiceEstopState = state)
    }

    fun onActivity(next: EdgeActivity, voiceLive: Boolean = next == EdgeActivity.VOICE_LIVE, nowMs: Long = 0L) {
        activity = next
        this.voiceLive = voiceLive
        when (next) {
            EdgeActivity.RUNNING, EdgeActivity.VOICE_LIVE -> collapse()
            EdgeActivity.ATTENTION -> expand(nowMs)
            EdgeActivity.HALTED -> {
                updateTask(null)
                if (analysisState.phase != EdgeAnalysisPhase.IDLE) {
                    analysisState = EdgeAnalysisCardState()
                }
            }
            EdgeActivity.IDLE -> Unit
        }
    }

    fun updateTask(nextId: String?) {
        if (nextId == taskId) return
        taskId = nextId
        confirmEndAtMs = null
        endingTask = false
    }

    fun onTaskEndRejected(requestedTaskId: String) {
        if (taskId == requestedTaskId) endingTask = false
    }

    fun resetToDocked() {
        dragging = false
        analysisState = EdgeAnalysisCardState()
        collapse()
    }

    fun onGesture(signal: EdgeGestureSignal, nowMs: Long): List<EdgeEffect> = when (signal) {
        EdgeGestureSignal.Tap -> if (expanded) collapse() else expand(nowMs)
        EdgeGestureSignal.InwardSwipe -> if (expanded) emptyList() else expand(nowMs)
        EdgeGestureSignal.EmergencyStop -> listOf(EdgeEffect.Perform(EdgeAction.EMERGENCY_STOP))
        EdgeGestureSignal.DragStarted -> {
            dragging = true
            collapse()
            listOf(EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT))
        }
        is EdgeGestureSignal.DragMoved -> emptyList()
        is EdgeGestureSignal.DragReleased, EdgeGestureSignal.Cancelled -> {
            dragging = false
            emptyList()
        }
    }

    /** Call after the 180ms snap animation lands. */
    fun onSnapped(target: EdgeDock): List<EdgeEffect> {
        dragging = false
        dock = target
        return listOf(EdgeEffect.PersistDock(target), EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT))
    }

    fun onActionTapped(action: EdgeAction, nowMs: Long): List<EdgeEffect> {
        if (!expanded) return emptyList()
        if (action == EdgeAction.CANCEL_TASK) return onEndTaskTapped(nowMs)
        if (action != EdgeAction.EMERGENCY_STOP) {
            val last = lastTapMs[action]
            if (last != null && nowMs - last < EdgePanelSpec.ACTION_DEBOUNCE_MS) return emptyList()
            lastTapMs[action] = nowMs
        }
        if (action != EdgeAction.DISPATCH_TASK) collapse()
        return listOf(EdgeEffect.Perform(action))
    }

    /** Submitting the inline task closes the input expansion and emits exactly one dispatch. */
    fun onTaskInputSubmitted(rawText: String): List<EdgeEffect> {
        if (!expanded) return emptyList()
        val text = rawText.trim()
        if (text.isEmpty()) return emptyList()
        collapse()
        return listOf(EdgeEffect.Perform(EdgeAction.DISPATCH_TASK, text = text))
    }

    fun onSelectAnalysisPreset(preset: ScreenAnalysisPreset, nowMs: Long): List<EdgeEffect> {
        selectedPreset = preset
        return listOf(EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT)) + onInteraction(nowMs)
    }

    fun onToggleCaptureMode(nowMs: Long): List<EdgeEffect> {
        selectedCaptureMode = if (selectedCaptureMode == ScreenCaptureMode.AUTO) {
            ScreenCaptureMode.VISUAL
        } else {
            ScreenCaptureMode.AUTO
        }
        return listOf(EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT)) + onInteraction(nowMs)
    }

    /**
     * Trigger-and-collapse entry for read-only current-screen analysis.
     * Immediately retracts the expanded panel into a narrow breathing capsule without leaving the foreground app.
     */
    fun onAnalyzeScreenTapped(
        nowMs: Long,
        preset: ScreenAnalysisPreset = selectedPreset,
        captureMode: ScreenCaptureMode = selectedCaptureMode,
    ): List<EdgeEffect> {
        if (!expanded) return emptyList()
        val last = lastAnalyzeTapMs
        if (last != null && nowMs - last < EdgePanelSpec.ACTION_DEBOUNCE_MS) return emptyList()
        lastAnalyzeTapMs = nowMs
        selectedPreset = preset
        selectedCaptureMode = captureMode
        val requestId = ++analysisRequestSeq
        analysisState = EdgeAnalysisCardState(
            phase = EdgeAnalysisPhase.ANALYZING,
            preset = preset,
            captureMode = captureMode,
            requestId = requestId,
            title = preset.labelZh,
            semantic = MarsSemantic.ACCENT,
        )
        collapse()
        return listOf(
            EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT),
            EdgeEffect.StartScreenAnalysis(preset = preset, captureMode = captureMode, requestId = requestId),
        )
    }

    fun onScreenAnalysisCompleted(completed: EdgeScreenAnalysisCompleted): List<EdgeEffect> {
        if (analysisState.phase != EdgeAnalysisPhase.ANALYZING || completed.requestId != analysisState.requestId) {
            return emptyList()
        }
        val rep = completed.representation
        analysisState = when (val res = completed.result) {
            is ScreenAnalysisResult.Success -> {
                val trackLabel = when (res.actualTrack) {
                    AnalysisTrack.JSX_ONLY -> "伪JSX分析"
                    AnalysisTrack.MULTIMODAL -> "视觉+伪JSX"
                }
                val hasSummary = res.summary.isNotBlank()
                val handoff = if (hasSummary && rep != null) {
                    ScreenAnalysisPromptBuilder.formatChatHandoff(res.preset, res.summary, rep)
                } else {
                    null
                }
                EdgeAnalysisCardState(
                    phase = EdgeAnalysisPhase.RESULT,
                    preset = res.preset,
                    captureMode = completed.captureMode,
                    requestId = completed.requestId,
                    title = res.preset.labelZh,
                    summary = res.summary.ifBlank { "当前页面未提取到有效摘要，可切换「视觉识图」重试。" },
                    badgeLabel = trackLabel,
                    stitchLabel = completed.stitchLabel,
                    followUps = org.mobileagent.v2.app.screen.ScreenAnalysisFollowUpPolicy.recommend(completed, config.elderCare),
                    notice = res.degradedNotice,
                    semantic = if (res.degradedNotice != null) MarsSemantic.WARNING else MarsSemantic.SUCCESS,
                    elapsedMs = res.elapsedMs,
                    handoffContext = handoff,
                    canCopy = hasSummary,
                    canSendToMainChat = handoff != null,
                )
            }
            is ScreenAnalysisResult.ProtectedSkipped -> EdgeAnalysisCardState(
                phase = EdgeAnalysisPhase.RESULT,
                preset = res.preset,
                captureMode = completed.captureMode,
                requestId = completed.requestId,
                title = res.preset.labelZh,
                summary = "当前页面已开启系统隐私保护，未采集画面内容。",
                badgeLabel = "隐私保护",
                notice = res.notice,
                semantic = MarsSemantic.WARNING,
                elapsedMs = res.elapsedMs,
                handoffContext = null,
                canCopy = false,
                canSendToMainChat = false,
            )
            is ScreenAnalysisResult.Failure -> EdgeAnalysisCardState(
                phase = EdgeAnalysisPhase.ERROR,
                preset = res.preset,
                captureMode = completed.captureMode,
                requestId = completed.requestId,
                title = "${res.preset.shortLabelZh}未完成",
                summary = res.userMessage,
                badgeLabel = "可重试",
                notice = null,
                semantic = MarsSemantic.WARNING,
                elapsedMs = res.elapsedMs,
                handoffContext = null,
                canCopy = false,
                canSendToMainChat = false,
            )
        }
        return listOf(EdgeEffect.Cue(MarsFeedbackCue.ACK_TICK))
    }

    fun onAnalysisDismissed(): List<EdgeEffect> {
        val wasAnalyzing = analysisState.phase == EdgeAnalysisPhase.ANALYZING
        analysisState = EdgeAnalysisCardState()
        return if (wasAnalyzing) listOf(EdgeEffect.CancelScreenAnalysis) else emptyList()
    }

    fun onAnalysisCopyTapped(): List<EdgeEffect> {
        val text = analysisState.summary.trim()
        if (!analysisState.canCopy || text.isEmpty()) return emptyList()
        return listOf(
            EdgeEffect.CopyAnalysisSummary(text),
            EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT),
        )
    }

    fun onAnalysisSendToChatTapped(): List<EdgeEffect> {
        val handoff = analysisState.handoffContext?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        if (!analysisState.canSendToMainChat) return emptyList()
        analysisState = EdgeAnalysisCardState()
        return listOf(
            EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT),
            EdgeEffect.OpenMainChatWithContext(handoff),
        )
    }

    private fun onEndTaskTapped(nowMs: Long): List<EdgeEffect> {
        val id = taskId ?: return emptyList()
        if (endingTask || activity == EdgeActivity.HALTED) return emptyList()
        val firstTap = confirmEndAtMs
        if (firstTap == null) {
            confirmEndAtMs = nowMs
            return listOf(EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT)) + onInteraction(nowMs)
        }
        if (nowMs - firstTap < EdgePanelSpec.CONFIRM_END_MIN_MS) return emptyList()
        endingTask = true
        collapse()
        return listOf(EdgeEffect.Perform(EdgeAction.CANCEL_TASK, id))
    }

    /** Any touch inside the expanded capsule postpones auto-collapse. */
    fun onInteraction(nowMs: Long): List<EdgeEffect> {
        if (!expanded) return emptyList()
        val delay = if (activity == EdgeActivity.ATTENTION || confirmEndAtMs != null) {
            EdgePanelSpec.CONFIRM_END_TIMEOUT_MS
        } else {
            MarsMotion.EDGE_AUTO_COLLAPSE_MS
        }
        val at = nowMs + delay
        collapseAtMs = at
        return listOf(EdgeEffect.ScheduleCollapse(at))
    }

    fun onTick(nowMs: Long): List<EdgeEffect> {
        val at = collapseAtMs ?: return emptyList()
        if (expanded && nowMs >= at) return collapse()
        return emptyList()
    }

    fun render(): EdgePanelRender {
        val analyzing = analysisState.phase == EdgeAnalysisPhase.ANALYZING
        val semantic = when {
            activity == EdgeActivity.HALTED -> MarsSemantic.DANGER
            activity == EdgeActivity.ATTENTION -> MarsSemantic.WARNING
            activity == EdgeActivity.RUNNING || activity == EdgeActivity.VOICE_LIVE -> MarsSemantic.SUCCESS
            analyzing -> MarsSemantic.ACCENT
            else -> MarsSemantic.NEUTRAL
        }
        val visual = when {
            dragging -> EdgeVisual.DRAGGING
            expanded -> EdgeVisual.EXPANDED
            analyzing -> EdgeVisual.BREATHING
            activity == EdgeActivity.IDLE && config.effectiveHideWhenIdle -> EdgeVisual.HIDDEN
            activity == EdgeActivity.IDLE -> EdgeVisual.DOCKED
            else -> EdgeVisual.BREATHING
        }
        val (w, h) = when (visual) {
            EdgeVisual.HIDDEN -> 0 to 0
            EdgeVisual.DOCKED -> EdgePanelSpec.DOCKED_W_DP to EdgePanelSpec.DOCKED_H_DP
            EdgeVisual.BREATHING -> EdgePanelSpec.BREATHING_W_DP to EdgePanelSpec.BREATHING_H_DP
            EdgeVisual.DRAGGING -> EdgePanelSpec.DRAGGING_W_DP to EdgePanelSpec.DRAGGING_H_DP
            EdgeVisual.EXPANDED -> EdgePanelSpec.EXPANDED_W_DP to EdgePanelSpec.expandedHeightDp()
        }
        return EdgePanelRender(
            visual = visual,
            dock = dock,
            widthDp = w,
            heightDp = h,
            semantic = semantic,
            // HALTED stays solid (no breathing) so the stopped state reads as final, not "working".
            breathing = visual == EdgeVisual.BREATHING && activity != EdgeActivity.HALTED,
            idleAlpha = if (visual == EdgeVisual.DOCKED) EdgePanelSpec.DOCKED_IDLE_ALPHA else 1f,
            expandDirection = EdgeSnapGeometry.expandDirection(dock.side),
            actions = if (config.elderCare) {
                EdgePanelSpec.ACTIONS.filterNot { it == EdgeAction.DISPATCH_TASK }
            } else {
                EdgePanelSpec.ACTIONS
            },
            voiceLive = voiceLive,
            taskEnd = when {
                taskId == null || activity == EdgeActivity.HALTED -> EdgeTaskEndState.UNAVAILABLE
                endingTask -> EdgeTaskEndState.ENDING
                confirmEndAtMs != null -> EdgeTaskEndState.CONFIRM
                else -> EdgeTaskEndState.READY
            },
            orderStepBadge = config.orderStepBadge,
            orderAttentionDetail = config.orderAttentionDetail,
            voiceEstopState = config.voiceEstopState,
            analysisState = analysisState,
            selectedAnalysisPreset = selectedPreset,
            selectedCaptureMode = selectedCaptureMode,
            analyzingPulse = analyzing && activity != EdgeActivity.HALTED,
        )
    }

    fun breathingPeriodMs(): Long =
        if (activity == EdgeActivity.ATTENTION) MarsMotion.WARNING_BREATHING_PERIOD_MS else MarsMotion.BREATHING_PERIOD_MS

    private fun expand(nowMs: Long): List<EdgeEffect> {
        expanded = true
        val at = nowMs + MarsMotion.EDGE_AUTO_COLLAPSE_MS
        collapseAtMs = at
        return listOf(EdgeEffect.Cue(MarsFeedbackCue.MICRO_DETENT), EdgeEffect.ScheduleCollapse(at))
    }

    private fun collapse(): List<EdgeEffect> {
        expanded = false
        collapseAtMs = null
        confirmEndAtMs = null
        return emptyList()
    }
}
