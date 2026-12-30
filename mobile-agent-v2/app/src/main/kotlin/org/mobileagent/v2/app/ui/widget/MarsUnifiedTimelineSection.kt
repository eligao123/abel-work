package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.capability.HorizonTool
import org.mobileagent.v2.app.ui.motion.AmbientSheenDrawable
import org.mobileagent.v2.app.ui.motion.MarsHeadlineReveal
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
import android.app.Activity
import android.animation.ValueAnimator
import android.graphics.Typeface
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.view.ViewGroup
import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.app.CAPABILITY_REQUESTED_FIELD
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.Mode1HumanIntervention
import org.mobileagent.v2.app.Mode1PlanStepStatus
import org.mobileagent.v2.app.Mode1TaskPlan
import org.mobileagent.v2.app.Mode1UserPause
import org.mobileagent.v2.app.TaskLoopDecision
import org.mobileagent.v2.app.TaskLoopPause
import org.mobileagent.v2.app.TaskRuntime
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.chat.ChatAttachmentPreview
import org.mobileagent.v2.app.swarm.SwarmRunSummaryCodec
import org.mobileagent.v2.app.chat.ChatCopySanitizer
import org.mobileagent.v2.app.video.VideoDeliveryCardPayload
import org.mobileagent.v2.app.video.VideoDeliveryCardView
import org.mobileagent.v2.app.video.VideoRenderProgress
import org.mobileagent.v2.app.video.VideoRenderProgressCardView
import org.mobileagent.v2.app.video.VideoGalleryExporter
import org.mobileagent.v2.app.video.VideoPlayerDialog
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatReadAloud
import org.mobileagent.v2.app.orchestration.MarsRootOrchestrator
import org.mobileagent.v2.app.showDeveloperEntries
import org.mobileagent.v2.app.model.TokenUsageFormatter
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.progress.TaskProgressTracker
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.ui.memory.MemoryHubUiPolicy
import org.mobileagent.v2.app.research.PriceComparisonTable
import org.mobileagent.v2.app.research.WebResearchReport
import org.mobileagent.v2.app.terminal.PlanCardPhase
import org.mobileagent.v2.app.terminal.DeliveryFileEntry
import org.mobileagent.v2.app.terminal.RemoteArtifactPreviewPolicy
import org.mobileagent.v2.app.terminal.RemoteCommandConfirmationCard
import org.mobileagent.v2.app.terminal.RemoteCommandConfirmationState
import org.mobileagent.v2.app.terminal.ReviewDecisionStatus
import org.mobileagent.v2.app.terminal.SemanticRouteRetry
import org.mobileagent.v2.app.terminal.TimelineFailureCopy
import org.mobileagent.v2.app.terminal.TimelineRetryState
import org.mobileagent.v2.app.terminal.WorkstationChatL2CardPayload
import org.mobileagent.v2.app.terminal.WorkstationDeliveryCardPayload
import org.mobileagent.v2.app.terminal.WorkstationPlanCardPayload
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.ui.ThemeApplyDecision
import org.mobileagent.v2.app.ui.ThemeBindingPlan
import org.mobileagent.v2.app.ui.ThemeCrossfadePolicy
import org.mobileagent.v2.app.ui.composer.VoiceDuplexLevelArbiter
import org.mobileagent.v2.app.ui.input.MessageActionOverflowPolicy
import org.mobileagent.v2.app.ui.input.TimelineScrollPolicy
import org.mobileagent.v2.app.decomposer.DecomposerProgressEvent
import org.mobileagent.v2.app.decomposer.DecomposerProgressSnapshot
import org.mobileagent.v2.app.decomposer.DecomposerProgressStatus
import org.mobileagent.v2.app.decomposer.DecomposerProgressPlanStatus
import org.mobileagent.v2.app.decomposer.EngineeringProgressUiState
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceArchive
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceDisclosure
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEngine
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceKind
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper
import org.mobileagent.v2.app.ui.timeline.MarsChatTimelineAdapter
import org.mobileagent.v2.app.ui.timeline.MarsTimelineCardSpec
import org.mobileagent.v2.app.ui.timeline.TaskCardPhase
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind
import org.mobileagent.v2.app.ui.timeline.TimelineMessageActionPolicy
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TIMELINE_THEME_CROSSFADE_MS = 180L

internal val STARTER_QUICK_PROMPTS: List<String> = listOf(
    "点外卖 / 比价",
    "帮我操作手机",
    "帮我盯消息提醒",
    "规划一次行程",
)

internal object TimelinePreviewScrollPolicy {
    fun normalizeTargetY(requestedY: Int): Int = requestedY.coerceAtLeast(0)

    fun isLayoutReady(viewportHeight: Int, contentHeight: Int): Boolean =
        viewportHeight > 0 && contentHeight > 0

    fun maxScrollY(viewportHeight: Int, contentHeight: Int): Int =
        (contentHeight - viewportHeight).coerceAtLeast(0)

    fun resolveScrollY(requestedY: Int, viewportHeight: Int, contentHeight: Int): Int =
        normalizeTargetY(requestedY).coerceAtMost(maxScrollY(viewportHeight, contentHeight))
}

internal enum class ConversationInputGuidance(val copy: String, val blocksSubmit: Boolean = true) {
    EMERGENCY_STOPPED("急停已开启。请先解除急停，再发送指令。"),
    RETRYING("正在重新提交任务，请等待本次处理结果。"),
    ENDING("正在结束当前任务，请稍候。"),
    PAGE_LOOP("页面重复，任务已暂停。请在时间线的循环卡选择继续执行或结束任务。"),
    WAITING_FOR_REPLY("任务正在等待您的回复，请在时间线的确认卡中操作。"),
    WAITING_FOR_APPROVAL("任务正在等待确认，请先处理时间线的确认卡。"),
    RESTORING("正在返回目标页面并恢复任务，请稍候。"),
    PAUSED("任务已暂停。请在时间线选择继续任务或结束任务。"),
    PREPARING("正在准备当前任务，请稍候。"),
    RUNNING("任务正在执行，可以补充指令。", blocksSubmit = false),
    ENDED("本次任务已结束，可以发送新指令。", blocksSubmit = false);

    companion object {
        fun resolve(
            phase: TaskCardPhase?,
            emergencyStopped: Boolean = false,
            retrying: Boolean = false,
            ending: Boolean = false,
            loopPaused: Boolean = false,
            restoring: Boolean = false,
            preparing: Boolean = false,
        ): ConversationInputGuidance? = when {
            emergencyStopped -> EMERGENCY_STOPPED
            ending -> ENDING
            loopPaused -> PAGE_LOOP
            phase == TaskCardPhase.HANDOFF_REQUIRED -> WAITING_FOR_REPLY
            phase == TaskCardPhase.AWAITING_L2 -> WAITING_FOR_APPROVAL
            restoring -> RESTORING
            phase == TaskCardPhase.PAUSED -> PAUSED
            retrying -> RETRYING
            preparing -> PREPARING
            phase == TaskCardPhase.RUNNING -> RUNNING
            phase?.isTerminal == true -> ENDED
            else -> null
        }
    }
}

/** Main-thread tracking for card retries while their request moves onto the conversation lane. */
internal class ConversationRetryHandoffs {
    private data class Retry(val messageId: String, val awaitingReply: Boolean = false)
    private val sessions = mutableMapOf<String, Retry>()

    fun begin(sessionId: String, messageId: String): Boolean =
        sessions.putIfAbsent(sessionId, Retry(messageId)) == null

    fun routingFinished(sessionId: String, messageId: String, awaitingReply: Boolean) {
        val retry = sessions[sessionId]?.takeIf { it.messageId == messageId } ?: return
        if (awaitingReply) sessions[sessionId] = retry.copy(awaitingReply = true)
        else sessions.remove(sessionId)
    }

    fun reconcile(assistantBusy: Boolean) {
        if (!assistantBusy) sessions.values.removeAll { it.awaitingReply }
    }

    fun isPending(sessionId: String?): Boolean = sessionId != null && sessions.containsKey(sessionId)
}

internal enum class ConversationTimelineStatus(val copy: String) {
    LOADING_HISTORY("正在加载对话…"),
    EMPTY("说出或输入您想做的事，也可以点下方快速开始。"),
    STREAMING_REPLY("正在生成回复…"),
    FINISHING_REPLY("正在更新回复…");

    companion object {
        fun resolve(
            historyLoaded: Boolean,
            hasMessages: Boolean,
            hasTaskCard: Boolean = false,
            emergencyStopped: Boolean = false,
            streamingReply: Boolean = false,
            finishingReply: Boolean = false,
        ): ConversationTimelineStatus? = when {
            emergencyStopped || hasTaskCard -> null
            streamingReply -> STREAMING_REPLY
            finishingReply -> FINISHING_REPLY
            hasMessages -> null
            !historyLoaded -> LOADING_HISTORY
            else -> EMPTY
        }
    }
}

private fun ChatMessage.isStreamingAssistantReply(): Boolean =
    isStreaming && role == ChatRole.ASSISTANT && kind == ChatMessageKind.TEXT

/** Keep a disappearing reply visible until the next history snapshot replaces or removes it. */
internal fun finishingConversationReplies(
    previous: List<ChatMessage>,
    live: List<ChatMessage>,
    settledIds: Set<String>,
): List<ChatMessage> {
    val liveIds = live.mapTo(hashSetOf(), ChatMessage::messageId)
    return previous.filter {
        it.isStreamingAssistantReply() && it.messageId !in liveIds && it.messageId !in settledIds
    }
}

internal fun visibleTimelineCapabilityCards(
    cards: List<MarsCapabilityCard>,
    reply: ChatMessage,
    preceding: ChatMessage?,
    developerModeEnabled: Boolean,
    elderCare: Boolean,
): List<MarsCapabilityCard> {
    if (elderCare) return emptyList()
    if (developerModeEnabled) return cards
    val explicitlyRequested = reply.cardJson?.let { json ->
        runCatching { StrictJsonCodec().parseObject(json)[CAPABILITY_REQUESTED_FIELD] as? Boolean }.getOrNull()
    }
    if (explicitlyRequested != null) return if (explicitlyRequested) cards else emptyList()

    // Older text replies share the turn timestamp; voice recall follows the user transcript.
    val request = preceding?.takeIf {
        it.role == ChatRole.USER && it.sessionId == reply.sessionId &&
            (it.kind == ChatMessageKind.VOICE_TRANSCRIPT ||
                it.kind == ChatMessageKind.TEXT && it.createdAtMs == reply.createdAtMs)
    } ?: return emptyList()
    val requestedCards = MarsRootOrchestrator.recallCards(request.content)
    return cards.filter(requestedCards::contains)
}

/**
 * Chronological unified timeline rendering persisted [ChatMessage] entries plus live foreground
 * [MarsTaskCardView], human intervention controls, and emergency or L2 inline cards.
 */
internal class MarsUnifiedTimelineSection(
    private val activity: Activity,
    developerModeEnabled: Boolean,
    private val elderCare: Boolean,
    private val interactionLocale: (String?) -> Locale,
    private val onPreviewArtifact: (DeliveryFileEntry) -> Unit,
    private val onAdoptSoulCard: (ChatMessage) -> Unit,
    private val onIgnoreSoulCard: (ChatMessage) -> Unit,
    private val onTriggerL2Biometric: (ChatMessage) -> Unit,
    private val onPauseOrResumeLiveTask: () -> Unit,
    private val onCancelLiveTask: () -> Boolean,
    private val onLoadTaskTrace: (String, (Result<List<AuditLogStore.Record>>) -> Unit) -> Unit,
    private val onResetEmergency: () -> Unit,
    private val onWebResearchAppLookup: (String, String) -> Unit,
    private val onOpenCapability: (MarsCapabilityCard) -> Unit,
    private val onToggleReadAloud: (ChatReadAloud.Item) -> Unit,
    private val onStopReadAloud: () -> Unit,
    private val onSaveToWorkspace: (ChatMessage) -> Unit,
    private val onApproveProjectPlan: (String) -> Unit = {},
    private val onCancelProjectPlan: (String) -> Unit = {},
    private val onApproveWorkstationL2: (String) -> Unit = {},
    private val onRejectWorkstationL2: (String) -> Unit = {},
    private val onConfirmProjectDelivery: (String) -> Unit = {},
    private val onRollbackProjectDelivery: (String) -> Unit = {},
    private val onExportProjectDelivery: (String, String) -> Unit = { _, _ -> },
    private val onOpenTool: (HorizonTool) -> Unit,
    private val onAllTools: () -> Unit,
    private val onHomeChanged: (Boolean) -> Unit,
    private val onRetryPrompt: (ChatMessage, String) -> Unit,
    private val canSubmitFromTimeline: () -> Boolean,
    private val onInputGuidanceChanged: () -> Unit,
    private val onExportOfficeReply: (ChatMessage) -> Unit = {},
    private val onRewriteOfficeReply: (ChatMessage) -> Unit = {},
    private val onPrefillPrompt: (String) -> Unit = {},
    private val onRefillUserPrompt: (String) -> Unit = {},
    private val onFollowUpSuggestionClicked: (String) -> Unit = {},
    private val onAcceptWellnessProposal: (ChatMessage, org.mobileagent.v2.app.chat.UserWellnessProfileStore.WellnessProposal) -> Unit = { _, _ -> },
    private val onTimelineTapDismissKeyboard: () -> Unit = {},
    private val onHapticCue: (MarsFeedbackCue) -> Unit = {},
    private val onHorizonChromeChanged: (HorizonDaypart, Boolean) -> Unit = { _, _ -> },
    private val onTimelineScrolled: (Boolean) -> Unit = {},
    private val pinnedWorkstreamsProvider: () -> List<WorkstreamState> = { emptyList() },
    private val onResumeWorkstream: (WorkstreamState) -> Unit = {},
    private val voiceDuplexArbiter: VoiceDuplexLevelArbiter = VoiceDuplexLevelArbiter(),
    private val onStopVideoRender: () -> Unit = {},
) {
    private var developerMode = showDeveloperEntries(developerModeEnabled, elderCare)
    private val density = activity.resources.displayMetrics.density
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val runtime by lazy { TaskRuntime.get(activity.applicationContext) }

    private val scrollView = ScrollView(activity)
    private val container = LinearLayout(activity)
    private val timelineRoot = object : FrameLayout(activity) {
        private var tracking = false
        private var lastX = 0f
        private var lastY = 0f

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val railHit = !elderCare && starterPillsBox.visibility == View.VISIBLE &&
                event.x >= starterPillsBox.left && event.x <= starterPillsBox.right &&
                event.y >= starterPillsBox.top && event.y <= starterPillsBox.bottom
            if (!railHit && !elderCare && pageVisible && emptyStateBox.visibility == View.VISIBLE) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        tracking = true
                        lastX = event.x
                        lastY = event.y
                        horizon.onSceneTouch(lastX, lastY)
                    }
                    MotionEvent.ACTION_MOVE -> if (tracking) {
                        horizon.onSceneTouch(event.x, event.y, event.x - lastX, event.y - lastY)
                        lastX = event.x
                        lastY = event.y
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> tracking = false
                }
            } else tracking = false
            return super.dispatchTouchEvent(event)
        }
    }
    private val jumpToBottomButton = TextView(activity)
    private val persistedList = LinearLayout(activity)
    private val liveTaskHost = LinearLayout(activity)
    private val liveVideoProgressCard = VideoRenderProgressCardView(activity) { onResetEmergencyStopOrCancelVideo() }
    private fun onResetEmergencyStopOrCancelVideo() = onStopVideoRender()
    private val liveTaskCard = MarsTaskCardView(activity)
    private val liveTimeoutCopy = TextView(activity)
    private val liveTraceDisclosure = ExecutionTraceDisclosure()
    private val liveExecutionTrace = MarsExecutionTraceView(activity, liveTraceDisclosure)
    private val workstationDisclosures = mutableMapOf<String, ExecutionTraceDisclosure>()

    private data class WorkstationTraceBinding(
        val payload: WorkstationPlanCardPayload,
        val trace: MarsExecutionTraceView,
    )
    private val liveLoopHost = LinearLayout(activity)
    private val liveInterventionHost = FrameLayout(activity)
    private val liveEmergencyCard = MarsGateBlockCardView(activity)
    private val resetEmergencyBtn = TextView(activity)
    private val emptyStateBox = LinearLayout(activity)
    private val emptyGreeting = TextView(activity)
    private val emptyHint = TextView(activity)
    private val copyBox = LinearLayout(activity)
    private val horizon = MarsHorizonView(activity) {
        if (!activity.isDestroyed && !activity.isFinishing) bindHorizon()
    }
    private val voiceStageView: MarsVoiceprintStageView? = if (elderCare) null else MarsVoiceprintStageView(
        context = activity,
        arbiter = voiceDuplexArbiter,
    )
    private var immersiveVoiceVisible = false
    private var savedScrollYBeforeImmersive = 0
    private val scene = FrameLayout(activity)
    private var voiceLabel: String? = null
    private var homeCramped = false
    private var imeVisible = false
    private var lastImeBottomInsetPx = 0
    private var homeRailAnchorGapPx = 0
    private val starterPillsBox = LinearLayout(activity)
    private val starterQuickGrid = LinearLayout(activity)
    private val starterQuickChips = mutableListOf<TextView>()
    private val timelineStatus = TextView(activity)
    private val pinnedCapsulesHost = LinearLayout(activity)
    private val pinnedCapsulesScroll = HorizontalScrollView(activity)
    private var pinnedWorkstreamsCache: List<WorkstreamState>? = null
    private var pinnedCapsulesKey: String = ""

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var lastMessages: List<ChatMessage> = emptyList()
    private var currentSessionId: String? = null
    private var historyLoaded = false
    private var boundLocale: Locale? = null
    private var liveMessages: List<ChatMessage> = emptyList()
    private var finishingReplies: List<ChatMessage> = emptyList()
    private val pendingFinals = linkedMapOf<String, ChatMessage>()
    private val renderedMessages = mutableMapOf<String, Pair<ChatMessage, View>>()
    private val pooledMessageViews = mutableListOf<View>()
    private val messageViewRestylers = java.util.IdentityHashMap<View, () -> Unit>()
    private val themeCrossfadePolicy = ThemeCrossfadePolicy()
    private val readAloudButtons = mutableMapOf<String, Pair<ChatReadAloud.Item, TextView>>()
    private val retryButtons = mutableMapOf<String, TextView>()
    private var playingItem: ChatReadAloud.Item? = null
    private var readAloudEnabled = false
    private var pageVisible = true
    private var userScrolledUp = false
    private var pendingAfterLayoutScrollY: Int? = null
    private var afterLayoutScrollListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var horizonBoundsSyncPosted = false
    private var lastHorizonCopyBottomPx = -1
    private var lastHorizonBottomReservedPx = -1
    private var lastHorizonCramped = false

    val hasVisibleConversationContent: Boolean
        get() = renderedMessages.isNotEmpty() || liveTaskActive

    private var liveTaskActive = false
    private var liveTaskId: String? = null
    private var liveTaskSessionId: String? = null
    private var endedTaskGuidance = false
    private var liveTaskTime: String? = null
    private var liveTaskApp = ""
    private var liveTaskGoal = ""
    private var liveTaskStep = 0
    private var liveTaskTotal = 0
    private var liveTaskUsage: TokenUsageSnapshot? = null
    private var mode1Progress: TaskProgressTracker.Snapshot? = null
    private var liveTaskPhase = TaskCardPhase.RUNNING
    private var liveTaskDetail = ""
    private var engineeringProgressState: EngineeringProgressUiState? = null
    private var liveInterventionTimedOut = false
    private var liveEndRequested = false
    private var lastPauseActionAt = -1L
    private val livePauseButton = taskActionButton("", MarsSemantic.NEUTRAL, ::toggleLiveTaskPause)
    private val liveEndButton = taskActionButton("", MarsSemantic.DANGER, ::confirmEndLiveTask)
    private val liveTaskActions = LinearLayout(activity).apply {
        visibility = View.GONE
        orientation = LinearLayout.HORIZONTAL
        addView(livePauseButton, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        addView(liveEndButton, LinearLayout.LayoutParams(0, -2, 1f))
    }
    private var liveSteeringCount = 0
    private var emergencyKilled = EmergencyStopBus.GLOBAL.isKilled()
    private var emergencyDetail = ""

    fun build(): View {
        val gutter = dp(MarsDimens.SCREEN_GUTTER_DP)
        container.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(gutter, dp(10), gutter, dp(14))
        }

        emptyStateBox.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            if (elderCare) setPadding(0, dp(8), 0, dp(8))
            visibility = View.GONE
            setOnClickListener {
                if (!elderCare) horizon.wakeAmbient()
                onTimelineTapDismissKeyboard()
            }
        }
        emptyGreeting.apply {
            gravity = Gravity.START
            setPadding(dp(8), 0, dp(8), 0)
            textSize = if (elderCare) 26f else 28f
            typeface = Typeface.DEFAULT_BOLD
        }
        emptyHint.apply {
            gravity = Gravity.START
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        if (elderCare) {
            emptyStateBox.addView(emptyGreeting, matchWrap())
            emptyStateBox.addView(emptyHint, matchWrap())
        } else {
            copyBox.apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(12))
                addView(emptyGreeting, matchWrap())
                addView(emptyHint, matchWrap())
                buildStarterQuickChips()
                addView(starterQuickGrid, matchWrap().apply { topMargin = dp(12) })
                addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                    if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
                        scheduleSyncHorizonBounds()
                    }
                }
            }
            scene.addView(copyBox, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            pinnedCapsulesScroll.apply {
                isHorizontalScrollBarEnabled = false
                visibility = View.GONE
                addView(pinnedCapsulesHost)
            }
            pinnedCapsulesScroll.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
                    scheduleSyncHorizonBounds()
                }
            }
            scene.addView(pinnedCapsulesScroll, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                leftMargin = dp(16)
                rightMargin = dp(16)
                bottomMargin = dp(14)
            })
            emptyStateBox.addView(scene, matchWrap())
            // Measure actual remaining room, including system insets, font scale and warning bars.
            scrollView.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop) scene.post { fitHomeScene() }
            }
            starterPillsBox.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop) scene.post { fitHomeScene() }
            }
        }
        starterPillsBox.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            if (!elderCare) setPadding(dp(12), dp(2), dp(12), 0)
        }
        if (elderCare) emptyStateBox.addView(starterPillsBox, matchWrap())
        container.addView(emptyStateBox, matchWrap())

        persistedList.orientation = LinearLayout.VERTICAL
        container.addView(persistedList, matchWrap())
        timelineStatus.apply {
            gravity = Gravity.CENTER_HORIZONTAL
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            visibility = View.GONE
        }
        container.addView(timelineStatus, matchWrap())

        // Live video render progress card (shown during active local MP4 render, hidden when delivered/stopped)
        liveVideoProgressCard.visibility = View.GONE
        container.addView(liveVideoProgressCard, matchWrap().apply { topMargin = dp(MarsDimens.TIMELINE_ITEM_GAP_DP) })

        // Live foreground control card (TASK_CARD) + collapsible trace + in-place amber handoff
        liveTaskHost.apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        liveTaskHost.addView(liveTaskCard, matchWrap())
        liveTaskHost.addView(liveTimeoutCopy, matchWrap().apply { topMargin = dp(4) })
        liveTaskHost.addView(liveTaskActions, matchWrap().apply { topMargin = dp(8) })

        liveTaskHost.addView(liveExecutionTrace, matchWrap().apply { topMargin = dp(4) })
        container.addView(liveTaskHost, matchWrap().apply { topMargin = dp(MarsDimens.TIMELINE_ITEM_GAP_DP) })

        liveInterventionHost.visibility = View.GONE
        container.addView(liveInterventionHost, matchWrap().apply { topMargin = dp(8) })

        // Loop pause inline controls
        liveLoopHost.apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        container.addView(liveLoopHost, matchWrap().apply { topMargin = dp(8) })

        // Emergency stop / Gate 1 inline red block card + one-tap reset
        liveEmergencyCard.visibility = View.GONE
        resetEmergencyBtn.apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
            setOnClickListener { onResetEmergency() }
        }
        container.addView(liveEmergencyCard, matchWrap().apply { topMargin = dp(8) })
        container.addView(resetEmergencyBtn, matchWrap().apply { topMargin = dp(6) })

        scrollView.apply {
            isFillViewport = true
            clipToPadding = false
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            setOnScrollChangeListener { _, _, scrollY, _, _ ->
                onTimelineScrolled(scrollY > 0)
                if (!elderCare) horizon.setScrollParallax(scrollY)
                if (!elderCare && emptyStateBox.visibility == View.VISIBLE) horizon.wakeAmbient()
                val distanceFromBottomPx = (container.height - (scrollY + scrollView.height)).coerceAtLeast(0)
                val thresholdPx = dp(TimelineScrollPolicy.JUMP_TO_BOTTOM_THRESHOLD_DP)
                userScrolledUp = distanceFromBottomPx > thresholdPx
                jumpToBottomButton.visibility = if (
                    TimelineScrollPolicy.shouldShowJumpToBottom(
                        distanceFromBottomPx,
                        thresholdPx,
                        hasVisibleConversationContent,
                    )
                ) View.VISIBLE else View.GONE
            }
            addView(container, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        container.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        container.setOnClickListener { onTimelineTapDismissKeyboard() }
        jumpToBottomButton.apply {
            text = "↓ 回到底部"
            gravity = Gravity.CENTER
            minHeight = dp(if (runtime.elderCare) 52 else MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            elevation = dp(4).toFloat()
            visibility = View.GONE
            setOnClickListener {
                userScrolledUp = false
                visibility = View.GONE
                onHapticCue(MarsFeedbackCue.MICRO_DETENT)
                scrollToLatest()
            }
        }
        timelineRoot.setBackgroundColor(palette.bgCanvas)
        if (!elderCare) {
            horizon.isClickable = false
            horizon.isFocusable = false
            timelineRoot.addView(horizon, FrameLayout.LayoutParams(-1, -1))
        }
        timelineRoot.addView(scrollView, FrameLayout.LayoutParams(-1, -1))
        if (!elderCare) {
            timelineRoot.addView(
                starterPillsBox,
                FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                    leftMargin = dp(12)
                    rightMargin = dp(12)
                    bottomMargin = dp(10)
                },
            )
            starterPillsBox.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
                    scheduleSyncHorizonBounds()
                }
            }
            timelineRoot.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
                    scheduleSyncHorizonBounds()
                }
            }
        }
        timelineRoot.addView(
            jumpToBottomButton,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, dp(14), dp(14))
            },
        )
        voiceStageView?.let { stage ->
            stage.visibility = View.GONE
            timelineRoot.addView(stage, FrameLayout.LayoutParams(-1, -1))
        }
        applyPaletteInternal(palette, allowTransition = false)
        return timelineRoot
    }

    internal fun persistentCanvasHost(): View = timelineRoot

    internal fun voiceprintStageView(): MarsVoiceprintStageView? = voiceStageView

    internal fun currentScrollY(): Int = scrollView.scrollY

    internal fun scrollToY(y: Int) {
        scrollView.scrollTo(0, y.coerceAtLeast(0))
    }

    internal fun scrollToYAfterLayout(y: Int) {
        userScrolledUp = true
        pendingAfterLayoutScrollY = TimelinePreviewScrollPolicy.normalizeTargetY(y)
        scheduleAfterLayoutScroll()
    }

    private fun scheduleAfterLayoutScroll() {
        if (pendingAfterLayoutScrollY == null || activity.isDestroyed) return
        clearAfterLayoutScrollListener()
        val observer = scrollView.viewTreeObserver
        if (observer.isAlive) {
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                if (applyPendingAfterLayoutScroll()) {
                    clearAfterLayoutScrollListener()
                }
            }
            afterLayoutScrollListener = listener
            observer.addOnGlobalLayoutListener(listener)
        }
        scrollView.post {
            if (applyPendingAfterLayoutScroll()) {
                clearAfterLayoutScrollListener()
            }
        }
    }

    private fun applyPendingAfterLayoutScroll(): Boolean {
        val pending = pendingAfterLayoutScrollY ?: return true
        if (activity.isDestroyed) {
            pendingAfterLayoutScrollY = null
            return true
        }
        if (!TimelinePreviewScrollPolicy.isLayoutReady(scrollView.height, container.height)) return false
        if (!scrollView.isLaidOut || !container.isLaidOut) return false
        if (scrollView.isLayoutRequested || container.isLayoutRequested) return false
        val target = TimelinePreviewScrollPolicy.resolveScrollY(pending, scrollView.height, container.height)
        scrollView.scrollTo(0, target)
        pendingAfterLayoutScrollY = null
        return true
    }

    private fun clearAfterLayoutScrollListener() {
        val listener = afterLayoutScrollListener ?: return
        afterLayoutScrollListener = null
        val observer = scrollView.viewTreeObserver
        if (observer.isAlive) observer.removeOnGlobalLayoutListener(listener)
    }

    internal fun setImmersiveVoiceVisible(visible: Boolean, preserveScroll: Boolean) {
        if (elderCare) return
        val stage = voiceStageView ?: return
        if (immersiveVoiceVisible == visible) return
        immersiveVoiceVisible = visible
        if (visible) {
            savedScrollYBeforeImmersive = scrollView.scrollY
            scrollView.visibility = View.INVISIBLE
            scrollView.isEnabled = false
            scrollView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            starterPillsBox.visibility = View.GONE
            updateStarterQuickChips()
            jumpToBottomButton.visibility = View.GONE
            horizon.visibility = View.INVISIBLE
            stage.visibility = View.VISIBLE
            stage.setImmersiveActive(true)
        } else {
            stage.setImmersiveActive(false)
            stage.releaseKeepScreenOn()
            stage.visibility = View.GONE
            horizon.visibility = if (pageVisible) View.VISIBLE else View.GONE
            scrollView.visibility = if (pageVisible) View.VISIBLE else View.GONE
            scrollView.isEnabled = true
            scrollView.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            scrollView.alpha = 1f
            updateHomeRailVisibility()
            updateStarterQuickChips()
            if (preserveScroll) {
                val restoreY = savedScrollYBeforeImmersive
                scrollView.post {
                    if (!activity.isDestroyed && !immersiveVoiceVisible) {
                        scrollView.scrollTo(0, restoreY)
                    }
                }
            }
        }
    }

    fun setDrawerSlideOffset(offset: Float) {
        if (!elderCare) horizon.setDrawerSlideOffset(offset)
    }

    fun setPageVisible(visible: Boolean) {
        if (pageVisible == visible) return
        pageVisible = visible
        if (!elderCare) {
            horizon.visibility = if (visible && !immersiveVoiceVisible) View.VISIBLE else if (visible) View.INVISIBLE else View.GONE
            voiceStageView?.visibility = if (visible && immersiveVoiceVisible) View.VISIBLE else View.GONE
            if (!visible) voiceStageView?.setImmersiveActive(false)
            else if (immersiveVoiceVisible) voiceStageView?.setImmersiveActive(true)
        }
        if (!visible) {
            scrollView.visibility = View.GONE
        }
        for ((message, view) in renderedMessages.values) {
            bindCollapsibleCard(message, view)
            if (visible) (view as? TaskReceiptView)?.bindExecutionTrace()
            else (view as? TaskReceiptView)?.hideExecutionTrace()
        }
        rebindLiveTaskCard()
        refreshExecutionTraces()
        rebindEmergencyCard()
        if (visible) {
            scrollView.visibility = if (immersiveVoiceVisible) View.INVISIBLE else View.VISIBLE
        }
        rebindTimelineStatus()
    }

    fun setImeVisible(visible: Boolean, imeBottomInsetPx: Int = 0) {
        if (elderCare || (imeVisible == visible && lastImeBottomInsetPx == imeBottomInsetPx)) return
        imeVisible = visible
        lastImeBottomInsetPx = imeBottomInsetPx
        horizon.setImeVisible(visible, imeBottomInsetPx)
        updateHomeRailVisibility()
        syncHorizonBounds()
    }

    /** Hides the home ambient field underneath the opaque plus-panel overlay. */
    fun setOverlayPanelOpen(open: Boolean) {
        if (!elderCare) horizon.setOverlayPanelOpen(open)
    }

    fun setHomeRailAnchorGap(gapPx: Int) {
        if (elderCare) return
        val next = gapPx.coerceAtLeast(0)
        if (homeRailAnchorGapPx == next) return
        homeRailAnchorGapPx = next
        (starterPillsBox.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            val bottomMargin = next + dp(10)
            if (lp.bottomMargin != bottomMargin) {
                lp.bottomMargin = bottomMargin
                starterPillsBox.layoutParams = lp
            }
        }
        syncHorizonBounds()
    }

    fun applyPalette(next: MarsPalette) {
        scrollView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        container.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        applyPaletteInternal(next, allowTransition = true)
        applyTimelineSurfaceMask(emptyStateBox.visibility == View.VISIBLE)
    }

    private fun applyPaletteInternal(next: MarsPalette, allowTransition: Boolean) {
        val visibleMessages = collectTimelineMessages()
        val plan = themeCrossfadePolicy.applyTheme(
            themeKey = paletteThemeKey(next),
            itemCount = visibleMessages.size,
            existingSlotCount = persistedList.childCount,
            structureKey = timelineStructureKey(visibleMessages),
            reduceMotion = !allowTransition || !ValueAnimator.areAnimatorsEnabled(),
            durationMillis = TIMELINE_THEME_CROSSFADE_MS,
        )
        if (plan.decision == ThemeApplyDecision.NO_OP) return
        palette = next
        pinnedCapsulesKey = ""
        scrollView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        container.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        emptyStateBox.background = null
        if (!elderCare && emptyStateBox.visibility == View.VISIBLE && voiceLabel == null) {
            timelineRoot.background = AmbientSheenDrawable(next, MarsPerformanceMode.isDegraded(activity, elderCare = elderCare))
        } else {
            timelineRoot.setBackgroundColor(next.bgCanvas)
        }
        jumpToBottomButton.setTextColor(next.textPrimary)
        jumpToBottomButton.background = MarsDrawables.matteCapsule(activity, next.surfaceElevated, next.borderSubtle, 1f)
        liveVideoProgressCard.applyPalette(next)
        val statusTextSize = if (runtime.elderCare) 23f else MarsType.BODY_SP
        emptyGreeting.setTextColor(next.textPrimary)
        emptyHint.setTextColor(next.textSecondary)
        emptyHint.textSize = if (elderCare) statusTextSize else 18f
        timelineStatus.setTextColor(next.textSecondary)
        timelineStatus.textSize = statusTextSize
        if (!elderCare) {
            // Favorites sit as a light floating rail above the timeline. The tool rows already
            // carry their own separators and hit targets, so a second rounded tray is redundant.
            starterPillsBox.background = null
        }
        bindStarterPillsInPlace(next)
        if (!elderCare) bindHorizon()
        voiceStageView?.applyPalette(next)
        resetEmergencyBtn.textSize = if (runtime.elderCare) 23f else MarsType.CAPTION_SP
        resetEmergencyBtn.minHeight = dp(if (runtime.elderCare) 52 else MarsDimens.MIN_TOUCH_TARGET_DP)
        resetEmergencyBtn.setTextColor(next.inkPrimary)
        resetEmergencyBtn.background = MarsDrawables.badge(activity, next, MarsSemantic.ACCENT)
        rebindPersistedMessages(themePlan = plan)
        rebindLiveTaskCard()
        bindLiveExecutionTrace()
        rebindEmergencyCard()
        applyThemeTransition(plan)
    }

    private fun applyThemeTransition(plan: ThemeBindingPlan) {
        persistedList.animate().cancel()
        if (!plan.animate) {
            themeCrossfadePolicy.beginTransition(plan.generation, reduceMotion = true, durationMillis = 0L)
            persistedList.alpha = 1f
            return
        }
        val state = themeCrossfadePolicy.beginTransition(
            plan.generation,
            reduceMotion = false,
            durationMillis = plan.durationMillis,
        )
        if (!state.active) {
            persistedList.alpha = 1f
            return
        }
        persistedList.alpha = state.alpha
        val generation = plan.generation
        persistedList.animate()
            .alpha(1f)
            .setDuration(plan.durationMillis)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .setListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    val frame = themeCrossfadePolicy.completeTransition(generation)
                    if (frame.accepted) persistedList.alpha = frame.alpha
                }

                override fun onAnimationCancel(animation: android.animation.Animator) {
                    // The newer generation owns the resting alpha; never settle a cancelled run.
                }
            })
            .start()
    }

    fun updateDeveloperMode(enabled: Boolean) {
        val visible = showDeveloperEntries(enabled, elderCare)
        if (developerMode == visible) return
        developerMode = visible
        for ((message, view) in renderedMessages.values) {
            when (view) {
                is TaskReceiptView -> view.bindCopy()
                is CapabilityReplyView -> view.bindCopy()
                is MarsMessageBubbleView -> if (message.role == ChatRole.ASSISTANT) bindBubble(view, message)
            }
        }
        rebindPersistedMessages(rebindResearchCards = true)
        rebindLiveTaskCard()
    }

    fun renderMessages(sessionId: String, messages: List<ChatMessage>) {
        val sessionChanged = selectSession(sessionId)
        val previousUserIds = lastMessages.filter { it.role == ChatRole.USER }.mapTo(hashSetOf(), ChatMessage::messageId)
        val currentUserIds = messages.filter { it.role == ChatRole.USER }.mapTo(hashSetOf(), ChatMessage::messageId)
        val forceFollow = TimelineScrollPolicy.shouldForceFollowForNewTurn(
            previousUserMessageIds = previousUserIds,
            currentUserMessageIds = currentUserIds,
            previousStreamingReplyIds = emptySet(),
            currentStreamingReplyIds = emptySet(),
        )
        if (forceFollow) {
            userScrolledUp = false
            jumpToBottomButton.visibility = View.GONE
        }
        val followLatest = sessionChanged || forceFollow || TimelineScrollPolicy.shouldAutoFollow(userScrolledUp, sessionChanged)
        lastMessages = messages
        historyLoaded = true
        finishingReplies = emptyList()
        for (message in messages) pendingFinals.remove(message.messageId)
        hideArchivedLiveTask()
        if (sessionChanged) {
            rebindLiveTaskCard()
            bindLiveExecutionTrace()
        }
        rebindPersistedMessages()
        if (followLatest) scrollToLatest()
    }

    fun renderLiveMessages(sessionId: String, progress: List<ChatMessage>, conversation: List<ChatMessage>) {
        val sessionChanged = selectSession(sessionId)
        val previousUserIds = (lastMessages + pendingFinals.values + liveMessages + finishingReplies)
            .filter { it.role == ChatRole.USER }
            .mapTo(hashSetOf(), ChatMessage::messageId)
        val previousStreamingReplyIds = liveMessages
            .filter { it.role == ChatRole.ASSISTANT && it.isStreaming && it.content.isNotBlank() }
            .mapTo(hashSetOf(), ChatMessage::messageId)
        val loadedIds = lastMessages.mapTo(hashSetOf(), ChatMessage::messageId)
        for (message in conversation) {
            if (!message.isStreaming && message.messageId !in loadedIds) pendingFinals[message.messageId] = message
        }
        val next = progress + conversation.filter(ChatMessage::isStreaming)
        val finishing = if (!emergencyKilled && (liveMessages.isNotEmpty() || finishingReplies.isNotEmpty())) {
            finishingConversationReplies(finishingReplies + liveMessages, next, loadedIds + pendingFinals.keys)
        } else emptyList()
        val currentUserIds = (lastMessages + pendingFinals.values + next + finishing)
            .filter { it.role == ChatRole.USER }
            .mapTo(hashSetOf(), ChatMessage::messageId)
        val currentStreamingReplyIds = (next + finishing)
            .filter { it.role == ChatRole.ASSISTANT && it.isStreaming && it.content.isNotBlank() }
            .mapTo(hashSetOf(), ChatMessage::messageId)
        val forceFollow = TimelineScrollPolicy.shouldForceFollowForNewTurn(
            previousUserMessageIds = previousUserIds,
            currentUserMessageIds = currentUserIds,
            previousStreamingReplyIds = previousStreamingReplyIds,
            currentStreamingReplyIds = currentStreamingReplyIds,
        )
        val followLatest = sessionChanged || forceFollow || TimelineScrollPolicy.shouldAutoFollow(userScrolledUp, sessionChanged)
        if (sessionChanged || next != liveMessages || finishing != finishingReplies ||
            pendingFinals.values.any { renderedMessages[it.messageId]?.first != it }
        ) {
            if (forceFollow) {
                userScrolledUp = false
                jumpToBottomButton.visibility = View.GONE
            }
            liveMessages = next
            finishingReplies = finishing
            hideArchivedLiveTask()
            if (sessionChanged) {
                rebindLiveTaskCard()
                bindLiveExecutionTrace()
            }
            rebindPersistedMessages()
            if (followLatest) scrollToLatest()
        }
    }

    private fun selectSession(sessionId: String): Boolean {
        if (currentSessionId == sessionId) return false
        liveExecutionTrace.clearDisplay()
        liveTraceDisclosure.reset()
        renderedMessages.values.forEach { clearExecutionTrace(it.second) }
        workstationDisclosures.clear()
        clearPersistedMessageViews()
        currentSessionId = sessionId
        userScrolledUp = false
        jumpToBottomButton.visibility = View.GONE
        historyLoaded = false
        lastMessages = emptyList()
        liveMessages = emptyList()
        finishingReplies = emptyList()
        pendingFinals.clear()
        return true
    }

    fun startLiveTask(taskId: String, goal: String, targetApp: String, sessionId: String?, totalSteps: Int = 0) {
        liveTaskActive = true
        liveTaskId = taskId
        liveTaskSessionId = sessionId
        endedTaskGuidance = false
        liveTaskTime = timeFormat.format(Date())
        liveTaskApp = targetApp
        liveTaskGoal = goal.take(64)
        liveTaskStep = 0
        liveTaskTotal = totalSteps
        liveTaskUsage = null
        mode1Progress = null
        liveTaskPhase = TaskCardPhase.RUNNING
        liveInterventionTimedOut = false
        liveEndRequested = false
        lastPauseActionAt = -1L
        liveTaskDetail = "正在准备任务…"
        engineeringProgressState = null
        liveSteeringCount = 0
        liveTraceDisclosure.reset()
        rebindLiveTaskCard()
        bindLiveExecutionTrace()
        scrollToLatest()
    }

    fun startEngineeringPlan(taskId: String, goal: String, sessionId: String) {
        startLiveTask(taskId, goal, "Engineering plan", sessionId)
        engineeringProgressState = EngineeringProgressUiState(taskId, sessionId)
        liveTaskDetail = "正在校验工程计划…"
        rebindLiveTaskCard()
    }

    fun updateEngineeringProgress(progress: DecomposerProgressSnapshot) {
        if (!liveTaskActive || liveTaskId != progress.taskId || liveTaskSessionId != progress.sessionId) return
        val currentState = engineeringProgressState ?: return
        val nextState = currentState.reduce(progress)
        if (nextState === currentState || nextState.snapshot === currentState.snapshot) return
        engineeringProgressState = nextState
        val snapshot = nextState.snapshot ?: return
        liveTaskTotal = snapshot.subtasks.size
        val completed = snapshot.subtasks.count { it.status == DecomposerProgressStatus.COMPLETED }
        liveTaskStep = completed.coerceAtMost(liveTaskTotal)
        val active = snapshot.subtasks.firstOrNull { it.status == DecomposerProgressStatus.RUNNING }
        val dagSummary = snapshot.subtasks.take(3).joinToString(" · ") { subtask ->
            val marker = when (subtask.status) {
                DecomposerProgressStatus.WAITING -> "○"
                DecomposerProgressStatus.READY -> "◉"
                DecomposerProgressStatus.RUNNING -> "▶"
                DecomposerProgressStatus.COMPLETED -> "✓"
                DecomposerProgressStatus.BLOCKED -> "!"
                DecomposerProgressStatus.FAILED -> "×"
                DecomposerProgressStatus.CANCELLED -> "‖"
            }
            val dependencies = subtask.dependsOn.take(2).takeIf { it.isNotEmpty() }
                ?.joinToString(prefix = "←", separator = ",") { it.take(12) }.orEmpty()
            val checkpoint = subtask.checkpointSummary?.take(36)?.let { ":$it" }.orEmpty()
            "$marker${subtask.subtaskId}$dependencies$checkpoint"
        }
        liveTaskDetail = when {
            snapshot.event == DecomposerProgressEvent.PLAN_REPLANNED -> "剩余步骤已重排（版本 ${snapshot.revision}）"
            snapshot.event == DecomposerProgressEvent.SUBTASK_RETRYING -> "${snapshot.changedSubtaskId.orEmpty()} 正在重试"
            snapshot.event == DecomposerProgressEvent.PLAN_FINISHED -> when (snapshot.planStatus) {
                DecomposerProgressPlanStatus.COMPLETED -> "工程计划已完成"
                DecomposerProgressPlanStatus.GATE_OR_ABORTED -> "工程计划已停止：${snapshot.detail.orEmpty()}"
                else -> "工程计划未能完成：${snapshot.detail.orEmpty()}"
            }
            active != null -> "执行 ${active?.subtaskId.orEmpty()} · $dagSummary"
            else -> "工程计划 $completed/${snapshot.subtasks.size} · $dagSummary"
        }.take(160)
        if (snapshot.event == DecomposerProgressEvent.PLAN_REPLANNED) appendLiveEvent(liveTaskDetail)
        else if (snapshot.event == DecomposerProgressEvent.SUBTASK_STARTED ||
            snapshot.event == DecomposerProgressEvent.SUBTASK_RETRYING ||
            snapshot.event == DecomposerProgressEvent.SUBTASK_COMPLETED ||
            snapshot.event == DecomposerProgressEvent.SUBTASK_BLOCKED ||
            snapshot.event == DecomposerProgressEvent.SUBTASK_FAILED ||
            snapshot.event == DecomposerProgressEvent.SUBTASK_CANCELLED
        ) appendLiveEvent(liveTaskDetail)
        if (snapshot.event == DecomposerProgressEvent.PLAN_FINISHED) {
            liveTaskPhase = when (snapshot.planStatus) {
                DecomposerProgressPlanStatus.COMPLETED -> TaskCardPhase.COMPLETED
                DecomposerProgressPlanStatus.GATE_OR_ABORTED ->
                    when {
                        snapshot.detail?.contains("EMERGENCY_STOP", ignoreCase = true) == true -> TaskCardPhase.EMERGENCY_STOPPED
                        snapshot.detail?.contains("CANCEL", ignoreCase = true) == true -> TaskCardPhase.CANCELLED
                        else -> TaskCardPhase.FAILED
                    }
                else -> TaskCardPhase.FAILED
            }
        }
        rebindLiveTaskCard()
    }

    fun updateLiveTaskUsage(usage: TokenUsageSnapshot, step: Int? = null) {
        liveTaskUsage = usage
        if (step != null && step > liveTaskStep) liveTaskStep = step
        rebindLiveTaskCard()
    }

    fun updateLiveTaskStep(step: Int) {
        if (!liveTaskActive || step <= liveTaskStep) return
        liveTaskStep = step
        rebindLiveTaskCard()
    }

    fun updateLivePlan(plan: Mode1TaskPlan) {
        if (!liveTaskActive || liveTaskPhase.isTerminal) return
        liveTaskTotal = plan.steps.size
        val nextPending = plan.steps.indexOfFirst {
            it.status != Mode1PlanStepStatus.DONE && it.status != Mode1PlanStepStatus.SKIPPED
        }
        liveTaskStep = if (nextPending < 0) plan.steps.size else nextPending + 1
        liveTaskDetail = when {
            plan.steps.isEmpty() -> "正在准备任务…"
            nextPending < 0 -> "正在核对执行结果…"
            else -> "正在按计划处理…"
        }
        rebindLiveTaskCard()
    }

    fun appendLiveEvent(message: String) {
        val clean = message.trim()
        if (clean.isEmpty()) return
        if (liveTaskActive && !liveTaskPhase.isTerminal && liveTaskSessionId == currentSessionId) {
            liveTaskDetail = clean
            rebindLiveTaskCard()
        }
    }

    fun refreshExecutionTraces() {
        bindLiveExecutionTrace()
        for ((message, view) in renderedMessages.values) {
            bindWorkstationExecutionTrace(message, view)
        }
    }

    private fun bindLiveExecutionTrace() {
        val sameSession = liveTaskSessionId == currentSessionId
        val events = runtime.liveExecutionTrace(liveTaskSessionId, ExecutionTraceEngine.MODE1, liveTaskId)
        liveExecutionTrace.bind(
            events, liveTaskPhase.isTerminal || events.lastOrNull()?.kind == ExecutionTraceKind.DONE,
            sameSession && liveTaskHost.visibility == View.VISIBLE, palette, liveTaskUsage?.totalTokens,
        )
    }

    private fun bindWorkstationExecutionTrace(message: ChatMessage, view: View) {
        val binding = view.tag as? WorkstationTraceBinding ?: return
        val payload = binding.payload
        val events = payload.traceV1
            ?: runtime.liveExecutionTrace(message.sessionId, ExecutionTraceEngine.WORKSTATION, payload.runId)
        binding.trace.bind(
            events, payload.phase.executionFinished || events.lastOrNull()?.kind == ExecutionTraceKind.DONE,
            pageVisible && currentSessionId == message.sessionId, palette, payload.totalTokensUsed,
        )
    }

    private fun clearExecutionTrace(view: View) {
        (view.tag as? WorkstationTraceBinding)?.trace?.clearDisplay()
        (view as? TaskReceiptView)?.hideExecutionTrace()
    }

    fun flashSilentSelfHeal(note: String = "已跳过滚动广告扰动") {
        if (liveTaskActive) liveTaskCard.flashSilentSelfHeal(note)
    }

    fun incrementSteeringCount() {
        if (!liveTaskActive) return
        liveSteeringCount++
        appendLiveEvent("已补充要求")
        rebindLiveTaskCard()
        scrollToLatest()
    }

    fun updateMode1Progress(taskId: String, snapshot: TaskProgressTracker.Snapshot) {
        if (!liveTaskActive || liveTaskId != taskId || liveTaskPhase.isTerminal) return
        mode1Progress = snapshot
        if (liveTaskPhase == TaskCardPhase.RUNNING && snapshot.phase == TaskProgressTracker.Phase.PAUSED_BY_USER) {
            liveTaskPhase = TaskCardPhase.PAUSED
        } else if (liveTaskPhase == TaskCardPhase.PAUSED && snapshot.phase == TaskProgressTracker.Phase.RUNNING) {
            liveTaskPhase = TaskCardPhase.RUNNING
        }
        rebindLiveTaskCard()
    }

    fun isShowingLiveIntervention(): Boolean =
        liveInterventionHost.visibility == View.VISIBLE && liveInterventionHost.childCount > 0

    fun showLiveIntervention(controls: View, checkout: Boolean = false) {
        (controls.parent as? android.view.ViewGroup)?.removeView(controls)
        while (liveInterventionHost.childCount > 0) liveInterventionHost.removeViewAt(liveInterventionHost.childCount - 1)
        liveInterventionHost.addView(controls, FrameLayout.LayoutParams(-1, -2))
        liveInterventionHost.visibility = View.VISIBLE
        if (liveTaskActive && !liveTaskPhase.isTerminal) {
            liveTaskPhase = if (checkout) TaskCardPhase.AWAITING_L2 else TaskCardPhase.HANDOFF_REQUIRED
        }
        rebindLiveTaskCard()
        scrollToLatest()
        liveInterventionHost.post { scrollToLatest() }
    }

    fun clearLiveIntervention(resume: Boolean = true) {
        while (liveInterventionHost.childCount > 0) liveInterventionHost.removeViewAt(liveInterventionHost.childCount - 1)
        liveInterventionHost.visibility = View.GONE
        liveInterventionHost.contentDescription = null
        if (resume && (liveTaskPhase == TaskCardPhase.HANDOFF_REQUIRED || liveTaskPhase == TaskCardPhase.AWAITING_L2)) {
            liveTaskPhase = TaskCardPhase.RUNNING
        }
        rebindLiveTaskCard()
    }

    fun showLiveLoopPause(pause: TaskLoopPause, onDecision: (TaskLoopDecision) -> Unit) {
        while (liveLoopHost.childCount > 0) liveLoopHost.removeViewAt(liveLoopHost.childCount - 1)
        val card = MarsGateBlockCardView(activity).apply {
            bind("检测到重复循环（第 ${pause.steps} 步）", pause.message, palette)
        }
        liveLoopHost.addView(card, matchWrap())
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "继续执行" to TaskLoopDecision.CONTINUE,
            "结束任务" to TaskLoopDecision.END,
        ).forEach { (label, decision) ->
            val semantic = if (decision == TaskLoopDecision.END) MarsSemantic.DANGER else MarsSemantic.ACCENT
            val btn = taskActionButton(label, semantic) { onDecision(decision) }
            row.addView(btn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            })
        }
        liveLoopHost.addView(row, matchWrap().apply { topMargin = dp(6) })
        liveLoopHost.visibility = View.VISIBLE
        rebindTimelineStatus()
        bindLiveTaskActions()
        onInputGuidanceChanged()
        scrollToLatest()
    }

    fun clearLiveLoopPause() {
        while (liveLoopHost.childCount > 0) liveLoopHost.removeViewAt(liveLoopHost.childCount - 1)
        liveLoopHost.visibility = View.GONE
        liveLoopHost.contentDescription = null
        rebindTimelineStatus()
        bindLiveTaskActions()
        onInputGuidanceChanged()
    }

    fun finishLiveTask(
        phase: TaskCardPhase,
        summary: String,
        interventionTimedOut: Boolean = false,
        timeoutSessionId: String? = null,
    ) {
        if (!liveTaskActive) return
        liveTaskPhase = phase
        endedTaskGuidance = phase.isTerminal
        liveInterventionTimedOut = interventionTimedOut
        if (timeoutSessionId != null) liveTaskSessionId = timeoutSessionId
        liveTaskDetail = summary
        clearLiveIntervention(resume = false)
        clearLiveLoopPause()
        bindLiveExecutionTrace()
        hideArchivedLiveTask()
        if (interventionTimedOut) rebindPersistedMessages()
        else rebindTimelineStatus()
    }

    private fun hideArchivedLiveTask() {
        val receipt = liveTaskId?.let(pendingFinals::get)
        if (liveTaskPhase.isTerminal && (receipt?.kind == ChatMessageKind.TASK_CARD ||
                lastMessages.any { it.kind == ChatMessageKind.TASK_CARD && it.messageId == liveTaskId })
        ) {
            liveTaskActive = false
            hideLiveTask()
        }
    }

    fun setEmergencyHalted(killed: Boolean, detail: String = "") {
        emergencyKilled = killed
        emergencyDetail = detail
        if (killed && !liveTaskPhase.isTerminal) finishLiveTask(TaskCardPhase.EMERGENCY_STOPPED, detail)
        if (killed && finishingReplies.isNotEmpty()) {
            finishingReplies = emptyList()
            rebindPersistedMessages()
        }
        rebindEmergencyCard()
        onInputGuidanceChanged()
        if (killed) scrollToLatest()
    }

    fun inputGuidance(sessionId: String?, retryPending: Boolean): ConversationInputGuidance? {
        val pause = currentLivePause()?.snapshot?.state
        val phase = when {
            liveInterventionHost.visibility == View.VISIBLE ->
                if (liveTaskPhase == TaskCardPhase.AWAITING_L2) TaskCardPhase.AWAITING_L2 else TaskCardPhase.HANDOFF_REQUIRED
            liveTaskActive && !liveTaskPhase.isTerminal -> liveTaskPhase
            endedTaskGuidance && liveTaskSessionId == sessionId -> liveTaskPhase
            else -> null
        }
        return ConversationInputGuidance.resolve(
            phase = phase,
            emergencyStopped = EmergencyStopBus.GLOBAL.isKilled(),
            retrying = retryPending || (sessionId == currentSessionId && retryButtons.keys.any {
                runtime.timelineRetries.state(it) == TimelineRetryState.STARTING
            }),
            ending = liveEndRequested && phase != null && !phase.isTerminal,
            loopPaused = liveLoopHost.visibility == View.VISIBLE,
            restoring = pause == Mode1UserPause.State.RESTORING,
            preparing = runtime.mode1.firstHopInFlight,
        )
    }

    fun clearEndedTaskGuidance(sessionId: String?) {
        if (liveTaskSessionId != sessionId || !endedTaskGuidance) return
        endedTaskGuidance = false
        onInputGuidanceChanged()
    }

    fun scrollToLatest() {
        scrollView.post {
            if (!activity.isDestroyed && emptyStateBox.visibility != View.VISIBLE) scrollView.fullScroll(View.FOCUS_DOWN)
        }
    }

    fun renderReadAloud(playing: ChatReadAloud.Item?, enabled: Boolean) {
        playingItem = playing
        readAloudEnabled = enabled
        for ((item, button) in readAloudButtons.values) updateReadAloudButton(item, button)
    }

    private fun bindReadAloud(message: ChatMessage, button: TextView) {
        val item = ChatReadAloud.itemFor(message)
        if (item == null) {
            button.bindOptionalText(null)
            readAloudButtons.remove(message.messageId)
            button.setOnClickListener(null)
            return
        }
        readAloudButtons[message.messageId] = item to button
        button.setOnClickListener { onToggleReadAloud(item) }
        updateReadAloudButton(item, button)
    }

    private fun updateReadAloudButton(item: ChatReadAloud.Item, button: TextView) {
        val playing = item == playingItem
        button.bindOptionalText(if (playing) "停止" else "朗读")
        button.setTextColor(if (playing) palette.inkSecondary else palette.textSecondary)
        button.isEnabled = readAloudEnabled || playing
        button.alpha = if (button.isEnabled) 1f else 0.45f
    }

    private fun rebindTimelineStatus() {
        val status = ConversationTimelineStatus.resolve(
            historyLoaded = historyLoaded,
            hasMessages = renderedMessages.isNotEmpty(),
            hasTaskCard = liveTaskHost.visibility == View.VISIBLE || liveInterventionHost.visibility == View.VISIBLE ||
                liveLoopHost.visibility == View.VISIBLE,
            emergencyStopped = emergencyKilled,
            streamingReply = liveMessages.any {
                it.isStreamingAssistantReply() && renderedMessages[it.messageId]?.first?.isStreaming == true
            },
            finishingReply = finishingReplies.isNotEmpty(),
        )
        val showEmpty = pageVisible && status == ConversationTimelineStatus.EMPTY
        val entering = showEmpty && emptyStateBox.visibility != View.VISIBLE
        val homeToggled = showEmpty != (emptyStateBox.visibility == View.VISIBLE)
        scrollView.isVerticalScrollBarEnabled = !showEmpty
        if (!elderCare && homeToggled) {
            val gutter = dp(MarsDimens.SCREEN_GUTTER_DP)
            if (showEmpty) container.setPadding(0, 0, 0, 0)
            else container.setPadding(gutter, dp(10), gutter, dp(14))
            onHomeChanged(showEmpty)
        }
        emptyStateBox.visibility = if (showEmpty) View.VISIBLE else View.GONE
        applyTimelineSurfaceMask(showEmpty)
        bindPinnedWorkstreamCapsules()
        updateHomeRailVisibility(showEmpty)
        updateStarterQuickChips(showEmpty)
        if (!showEmpty) emptyStateBox.contentDescription = null
        if (elderCare) {
            emptyGreeting.text = "你好，我是 Abel"
            emptyHint.bindOptionalText(ConversationTimelineStatus.EMPTY.copy.takeIf { showEmpty })
        } else if (entering) {
            bindHorizon()
            scrollView.scrollTo(0, 0)
            scene.post {
                fitHomeScene()
                if (!homeCramped && scrollView.scrollY != 0) scrollView.scrollTo(0, 0)
            }
            emptyGreeting.revealChange()
            starterPillsBox.revealChange(1)
        }
        timelineStatus.bindOptionalText(status?.takeIf { pageVisible && it != ConversationTimelineStatus.EMPTY }?.copy)
        if (!elderCare) {
            val activeSwarmNodes = liveMessages.asSequence()
                .mapNotNull { it.swarmProgress }
                .map { progress -> progress.roles.count { it.status == org.mobileagent.v2.app.swarm.SwarmLiveRoleStatus.RUNNING } }
                .maxOrNull() ?: 0
            val decision = MarsFieldChoreographer.resolve(
                pageVisible = pageVisible,
                elderCare = elderCare,
                empty = status == ConversationTimelineStatus.EMPTY,
                loadingHistory = status == ConversationTimelineStatus.LOADING_HISTORY,
                voiceActive = voiceLabel != null,
                taskActive = liveTaskActive && !liveTaskPhase.isTerminal,
                awaitingHumanOrApproval = liveInterventionHost.visibility == View.VISIBLE ||
                    liveLoopHost.visibility == View.VISIBLE || (liveTaskActive && when (liveTaskPhase) {
                        TaskCardPhase.HANDOFF_REQUIRED, TaskCardPhase.AWAITING_L2, TaskCardPhase.PAUSED -> true
                        else -> false
                    }),
                thinking = status == ConversationTimelineStatus.STREAMING_REPLY || status == ConversationTimelineStatus.FINISHING_REPLY,
                swarmNodeCount = activeSwarmNodes,
                emergencyKilled = emergencyKilled,
            )
            horizon.setHomeArtworkVisible(showEmpty)
            horizon.setResponding(status == ConversationTimelineStatus.STREAMING_REPLY || status == ConversationTimelineStatus.FINISHING_REPLY)
            horizon.setFieldStage(decision.stage, decision.semantic, decision.immediate)
            horizon.setSwarmNodeCount(decision.swarmNodeCount)
            syncHorizonBounds()
        }
    }

    private fun collectTimelineMessages(): List<ChatMessage> =
        (lastMessages + pendingFinals.values + liveMessages + finishingReplies).distinctBy(ChatMessage::messageId)
            .filterNot {
                liveTaskActive && !liveTaskPhase.isTerminal && it.messageId == liveTaskId &&
                    extractStringField(it.cardJson, "haltedReason") == Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT
            }
            .filter {
                it.kind != ChatMessageKind.VOICE_CALL_SUMMARY ||
                    ChatCopySanitizer.shouldPersistCallSummary(extractIntField(it.cardJson, "turnCount") ?: 1)
            }
            .sortedBy(ChatMessage::createdAtMs)

    private fun paletteThemeKey(next: MarsPalette): String = next.toString()

    private fun timelineStructureKey(messages: List<ChatMessage>): String =
        (currentSessionId ?: "") + "|" + messages.joinToString("|") {
            "${it.messageId}:${it.kind.name}:${it.isStreaming}"
        }

    private fun clearPersistedMessageViews() {
        while (persistedList.childCount > 0) persistedList.removeViewAt(persistedList.childCount - 1)
        renderedMessages.clear()
        readAloudButtons.clear()
        retryButtons.clear()
        pooledMessageViews.clear()
        messageViewRestylers.clear()
    }

    private fun retireMessageView(view: View) {
        messageViewRestylers.remove(view)
        view.visibility = View.GONE
        val reusable = view is MarsMessageBubbleView || view is MarsVoiceCallSummaryCardView ||
            view is MarsTaskCardView || view is MarsL2ApprovalCardView ||
            view is MarsPriceTableCardView || view is MarsSteeringNoteChipView ||
            view is MarsSoulDiffCardView
        if (!reusable) {
            if (view.parent === persistedList) persistedList.removeView(view)
            return
        }
        if (view.parent === persistedList) {
            persistedList.removeView(view)
            persistedList.addView(view, matchWrap().apply { bottomMargin = dp(MarsDimens.TIMELINE_ITEM_GAP_DP) })
        }
        pooledMessageViews += view
    }

    private fun takePooledMessageView(message: ChatMessage): View? {
        val index = pooledMessageViews.indexOfFirst { canReuseMessageView(message, it) }
        if (index < 0) return null
        return pooledMessageViews.removeAt(index)
    }

    private fun canReuseMessageView(message: ChatMessage, view: View): Boolean = when (view) {
        is MarsMessageBubbleView -> (message.kind == ChatMessageKind.VOICE_TRANSCRIPT ||
            message.kind == ChatMessageKind.TEXT) && !isSemanticFailure(message) && capabilityCards(message).isEmpty()
        is MarsVoiceCallSummaryCardView -> message.kind == ChatMessageKind.VOICE_CALL_SUMMARY
        is MarsTaskCardView -> message.kind == ChatMessageKind.WEB_RESEARCH_PROGRESS
        is MarsL2ApprovalCardView -> message.kind == ChatMessageKind.L2_APPROVAL_CARD &&
            WorkstationChatL2CardPayload.decode(message.cardJson) == null
        is MarsPriceTableCardView -> message.kind == ChatMessageKind.PRICE_TABLE_CARD &&
            decodePriceTable(message)?.isProductPrice == true
        is MarsSteeringNoteChipView -> message.kind == ChatMessageKind.STEERING_NOTE
        is MarsSoulDiffCardView -> message.kind == ChatMessageKind.SOUL_DIFF_CARD
        else -> false
    }

    private var lastLatestCompletedAssistantId: String? = null

    private fun bindReusedMessageView(message: ChatMessage, view: View, isLatestCompletedAssistant: Boolean = false) {
        when (view) {
            is MarsMessageBubbleView -> bindBubble(view, message, isLatestCompletedAssistant)
            is MarsVoiceCallSummaryCardView -> bindVoiceCallSummaryCard(view, message)
            is MarsTaskCardView -> bindResearchProgressCard(view, message)
            is MarsL2ApprovalCardView -> bindL2ApprovalCard(view, message)
            is MarsPriceTableCardView -> decodePriceTable(message)?.let { bindPriceTableCard(view, message, it) }
            is MarsSteeringNoteChipView -> bindCollapsibleCard(message, view)
            is MarsSoulDiffCardView -> {
                view.onAdopt = { onAdoptSoulCard(message) }
                view.onIgnore = { onIgnoreSoulCard(message) }
                bindCollapsibleCard(message, view)
            }
        }
    }

    private fun restyleMessageView(message: ChatMessage, view: View) {
        when (view) {
            is CapabilityReplyView -> view.rebindStyle()
            is TaskReceiptView -> view.rebindStyle()
            else -> {
                val restyler = messageViewRestylers[view]
                if (restyler != null) restyler() else bindReusedMessageView(message, view)
            }
        }
    }

    private fun decodePriceTable(message: ChatMessage): PriceComparisonTable? =
        message.cardJson?.let { json -> runCatching { PriceComparisonTable.fromJson(json) }.getOrNull() }

    private fun rebindPersistedMessages(
        rebindResearchCards: Boolean = false,
        themePlan: ThemeBindingPlan? = null,
    ) {
        val messages = collectTimelineMessages()
        val ids = messages.mapTo(hashSetOf(), ChatMessage::messageId)
        val removed = renderedMessages.keys.filterNot(ids::contains)
        for (id in removed) {
            val bound = renderedMessages.remove(id) ?: continue
            clearExecutionTrace(bound.second)
            workstationDisclosures.remove(id)
            readAloudButtons.remove(id)
            retryButtons.remove(id)
            retireMessageView(bound.second)
        }
        val gap = dp(MarsDimens.TIMELINE_ITEM_GAP_DP)
        val locale = interactionLocale(currentSessionId)
        val localeChanged = boundLocale != locale
        boundLocale = locale
        val themeRebind = themePlan?.decision == ThemeApplyDecision.REBIND_IN_PLACE
        val latestMessage = messages.lastOrNull()
        val latestCompletedAssistantId = latestMessage
            ?.takeIf {
                it.role == ChatRole.ASSISTANT &&
                    it.kind == ChatMessageKind.TEXT &&
                    !it.isStreaming &&
                    it.content.isNotBlank()
            }
            ?.messageId
        val prevLatestId = lastLatestCompletedAssistantId
        lastLatestCompletedAssistantId = latestCompletedAssistantId
        messages.forEachIndexed { index, message ->
            val bound = renderedMessages[message.messageId]
            val existingBubble = bound?.second as? MarsMessageBubbleView
            val latestStatusChanged = (message.messageId == prevLatestId || message.messageId == latestCompletedAssistantId) &&
                prevLatestId != latestCompletedAssistantId
            val rebind = localeChanged || latestStatusChanged || rebindResearchCards && (message.kind == ChatMessageKind.WEB_RESEARCH_REPORT ||
                message.kind == ChatMessageKind.PRICE_TABLE_CARD)
            val isLatestAssistant = message.messageId == latestCompletedAssistantId
            val view = when {
                bound != null && themeRebind && bound.first == message && !rebind -> {
                    restyleMessageView(message, bound.second)
                    bound.second
                }
                bound?.first == message && !rebind -> bound.second
                existingBubble != null && (message.kind == ChatMessageKind.VOICE_TRANSCRIPT || message.kind == ChatMessageKind.TEXT) &&
                    !isSemanticFailure(message) && capabilityCards(message).isEmpty() ->
                    existingBubble.also { bindBubble(it, message, isLatestAssistant) }
                else -> {
                    if (bound != null) {
                        clearExecutionTrace(bound.second)
                        retireMessageView(bound.second)
                    }
                    readAloudButtons.remove(message.messageId)
                    retryButtons.remove(message.messageId)
                    val pooled = takePooledMessageView(message)
                    if (pooled != null) pooled.also {
                        it.visibility = View.VISIBLE
                        bindReusedMessageView(message, it, isLatestAssistant)
                    }
                    else buildViewForMessage(message, isLatestAssistant)
                }
            }
            renderedMessages[message.messageId] = message to view
            retryButtons[message.messageId]?.let {
                if (themeRebind) styleRetryButton(it)
                updateRetryButton(message.messageId, it)
            }
            bindWorkstationExecutionTrace(message, view)
            (view as? TaskReceiptView)?.bindRecovery()
            (view as? CapabilityReplyView)?.bindEntries(messages.getOrNull(index - 1))
            if (persistedList.getChildAt(index) !== view) {
                if (view.parent === persistedList) persistedList.removeView(view)
                persistedList.addView(view, index, matchWrap().apply { bottomMargin = gap })
            }
        }
        for (index in messages.size until persistedList.childCount) {
            val child = persistedList.getChildAt(index)
            if (child.visibility != View.GONE) child.visibility = View.GONE
        }
        rebindTimelineStatus()
        playingItem?.let { if (readAloudButtons[it.messageId]?.first != it) onStopReadAloud() }
        onInputGuidanceChanged()
    }

    private fun bindBubble(bubble: MarsMessageBubbleView, message: ChatMessage, isLatestCompletedAssistant: Boolean = false) {
        val seconds = message.voiceElapsedMs?.let { (it / 1_000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
            ?: extractIntField(message.cardJson, "durationSeconds")
        val text = if (message.role == ChatRole.ASSISTANT && !message.isStreaming) {
            HumanReadableCopyMapper.formatPaymentApproval(message.content, developerMode, interactionLocale(message.sessionId))
        } else message.content
        bubble.bind(
            text = text,
            fromUser = message.role == ChatRole.USER,
            palette = palette,
            voiceDurationSeconds = seconds,
            timestamp = timeFormat.format(Date(message.createdAtMs)),
            usage = message.usage,
            isStreaming = message.isStreaming,
            elderCare = elderCare,
        )
        bubble.bindUserRefill(
            palette,
            if (message.role == ChatRole.USER && message.content.isNotBlank()) {
                { onHapticCue(MarsFeedbackCue.MICRO_DETENT); onRefillUserPrompt(message.content) }
            } else null,
        )
        bubble.onCopyFeedback = { onHapticCue(MarsFeedbackCue.ACK_TICK) }
        bubble.bindAttachment(ChatAttachmentPreview.decode(message.cardJson), palette)
        bubble.bindSwarmTrace(
            progress = message.swarmProgress,
            summary = if (message.role == ChatRole.ASSISTANT) SwarmRunSummaryCodec.decodeFromCardJson(message.cardJson) else null,
            palette = palette,
            elderCare = elderCare,
        )
        val spokenMessage = if (text == message.content) message else message.copy(content = text)
        val actions = TimelineMessageActionPolicy.actions(message)
        if (actions.showReadAloud) {
            bindReadAloud(spokenMessage, bubble.readAloudButton)
        } else {
            bubble.readAloudButton.bindOptionalText(null)
            bubble.readAloudButton.setOnClickListener(null)
            readAloudButtons.remove(message.messageId)
        }
        val canSave = message.role == ChatRole.ASSISTANT && message.kind == ChatMessageKind.TEXT &&
            !message.isStreaming && message.content.isNotBlank() && actions.showOfficeActions
        bubble.bindWorkspaceSave(palette, if (canSave) { { onSaveToWorkspace(message) } } else null)
        bubble.bindOfficeActions(
            palette = palette,
            onExport = if (canSave) { { onExportOfficeReply(message) } } else null,
            onRewrite = if (canSave) { { onRewriteOfficeReply(message) } } else null,
        )
        bubble.bindActionOverflow(palette, elderCare)
        val wellnessProposal = if (message.role == ChatRole.ASSISTANT && message.kind == ChatMessageKind.TEXT && !message.isStreaming) {
            org.mobileagent.v2.app.chat.FollowUpSuggestionsCodec.decodeWellnessProposal(message.cardJson)
        } else null
        bubble.bindWellnessProposal(
            proposal = wellnessProposal,
            palette = palette,
            elderCare = elderCare,
            onAccept = { accepted ->
                onHapticCue(MarsFeedbackCue.ACK_TICK)
                onAcceptWellnessProposal(message, accepted)
            },
        )
        val followUps = if (isLatestCompletedAssistant && message.role == ChatRole.ASSISTANT &&
            message.kind == ChatMessageKind.TEXT && !message.isStreaming
        ) {
            org.mobileagent.v2.app.chat.FollowUpSuggestionsCodec.decodeSuggestions(message.cardJson)
        } else emptyList()
        bubble.bindFollowUpSuggestions(
            suggestions = followUps,
            palette = palette,
            elderCare = elderCare,
            onSelect = { suggestion ->
                onHapticCue(MarsFeedbackCue.MICRO_DETENT)
                onFollowUpSuggestionClicked(suggestion)
            },
        )
        if (actions.showRetry) {
            val prompt = originalPromptForRetry(message)
            bubble.bindRetryAction(palette, prompt?.let { raw -> { retryBubbleMessage(message, raw) } })
            if (prompt != null) {
                retryButtons[message.messageId] = bubble.retryButton
                updateRetryButton(message.messageId, bubble.retryButton)
            } else {
                retryButtons.remove(message.messageId)
            }
        } else {
            retryButtons.remove(message.messageId)
            bubble.bindRetryAction(palette, null)
        }
    }

    private fun originalPromptForRetry(message: ChatMessage): String? {
        SemanticRouteRetry.decode(message.cardJson)?.input?.takeIf { it.isNotBlank() }?.let { return it }
        val messages = collectTimelineMessages()
        val index = messages.indexOfFirst { it.messageId == message.messageId }
        if (index <= 0) return null
        for (i in index - 1 downTo 0) {
            val candidate = messages[i]
            if (candidate.role == ChatRole.USER && candidate.kind == ChatMessageKind.TEXT && candidate.content.isNotBlank()) {
                return candidate.content
            }
        }
        return null
    }

    private fun retryBubbleMessage(message: ChatMessage, prompt: String) {
        if (activity.isDestroyed || currentSessionId != message.sessionId ||
            runtime.activeChatSessionId != message.sessionId
        ) return
        if (!canSubmitFromTimeline()) return
        onRetryPrompt(message, prompt)
        retryButtons[message.messageId]?.let { updateRetryButton(message.messageId, it) }
        onInputGuidanceChanged()
    }

    private fun bindVoiceCallSummaryCard(view: MarsVoiceCallSummaryCardView, message: ChatMessage) {
        val duration = extractIntField(message.cardJson, "durationSeconds")
        val turns = extractIntField(message.cardJson, "turnCount") ?: 1
        view.bind(duration, turns, message.content, palette, message.usage)
        bindReadAloud(message, view.readAloudButton)
    }

    private fun bindResearchProgressCard(view: MarsTaskCardView, message: ChatMessage) {
        view.bind(
            title = message.content, currentStep = 0, totalSteps = 0,
            phase = TaskCardPhase.RUNNING, statusDetail = "",
            palette = palette, usage = message.usage,
        )
    }

    private fun bindL2ApprovalCard(view: MarsL2ApprovalCardView, message: ChatMessage) {
        val pkg = extractStringField(message.cardJson, "packageName") ?: activity.packageName
        view.bind(message.content, pkg, palette)
        view.onApproveWithBiometric = { onTriggerL2Biometric(message) }
        view.onReject = { onCancelLiveTask() }
    }

    private fun bindPriceTableCard(view: MarsPriceTableCardView, message: ChatMessage, parsed: PriceComparisonTable) {
        view.bind(
            titleText = parsed.title.ifBlank { "后台核价对比表" },
            model = MarsChatTimelineAdapter.toPriceTableViewModel(parsed, developerMode, interactionLocale(message.sessionId)),
            palette = palette,
            usage = message.usage,
            onAppLookup = parsed.appLookupQuery?.takeUnless { parsed.hasResult }?.let { topic ->
                { onWebResearchAppLookup(topic, message.sessionId) }
            },
        )
    }

    private fun buildViewForMessage(message: ChatMessage, isLatestCompletedAssistant: Boolean = false): View {
        val timeLabel = runCatching { timeFormat.format(Date(message.createdAtMs)) }.getOrNull()
        if (isSemanticFailure(message)) return buildSemanticFailure(message)
        val cards = capabilityCards(message)
        if (cards.isNotEmpty()) return CapabilityReplyView(message, cards)
        return when (message.kind) {
            ChatMessageKind.TEXT, ChatMessageKind.VOICE_TRANSCRIPT ->
                MarsMessageBubbleView(activity).also { bindBubble(it, message, isLatestCompletedAssistant) }
            ChatMessageKind.VOICE_CALL_SUMMARY -> MarsVoiceCallSummaryCardView(activity).also {
                bindVoiceCallSummaryCard(it, message)
            }
            ChatMessageKind.TASK_CARD -> TaskReceiptView(message, timeLabel)
            ChatMessageKind.WEB_RESEARCH_PROGRESS -> MarsTaskCardView(activity).also {
                bindResearchProgressCard(it, message)
            }
            ChatMessageKind.L2_APPROVAL_CARD -> {
                val wsL2 = WorkstationChatL2CardPayload.decode(message.cardJson)
                if (wsL2 != null) {
                    buildWorkstationL2Card(wsL2)
                } else {
                    MarsL2ApprovalCardView(activity).also { bindL2ApprovalCard(it, message) }
                }
            }
            ChatMessageKind.PRICE_TABLE_CARD -> {
                val parsed = decodePriceTable(message)
                if (parsed == null) {
                    MarsMessageBubbleView(activity).also { bindBubble(it, message) }
                } else if (!parsed.isProductPrice) {
                    buildWebResearchReport(parsed.asLegacyReport(), message.usage, interactionLocale(message.sessionId))
                } else {
                    MarsPriceTableCardView(activity).also { bindPriceTableCard(it, message, parsed) }
                }
            }
            ChatMessageKind.WEB_RESEARCH_REPORT -> {
                val report = message.cardJson?.let { runCatching { WebResearchReport.fromJson(it) }.getOrNull() }
                if (report != null) buildWebResearchReport(report, message.usage, interactionLocale(message.sessionId))
                else MarsMessageBubbleView(activity).also { bindBubble(it, message) }
            }
            ChatMessageKind.STEERING_NOTE -> MarsSteeringNoteChipView(activity).also { bindCollapsibleCard(message, it) }
            ChatMessageKind.SOUL_DIFF_CARD -> MarsSoulDiffCardView(activity).apply {
                onAdopt = { onAdoptSoulCard(message) }
                onIgnore = { onIgnoreSoulCard(message) }
                bindCollapsibleCard(message, this)
            }
            ChatMessageKind.REMOTE_COMMAND_CONFIRMATION_CARD -> {
                val payload = RemoteCommandConfirmationCard.decode(message.cardJson)
                if (payload != null) buildRemoteCommandConfirmationCard(message, payload)
                else buildFailureNotice("受审命令预览暂不可用。")
            }
            ChatMessageKind.WORKSTATION_PLAN_CARD -> {
                val runId = message.messageId.takeIf { it.startsWith("ws_plan_") }?.removePrefix("ws_plan_")
                val payload = WorkstationPlanCardPayload.decode(message.cardJson, runId)
                if (payload != null) buildWorkstationPlanCard(message, payload)
                else buildFailureNotice("工作站任务状态暂不可用。")
            }
            ChatMessageKind.WORKSTATION_DELIVERY_CARD -> {
                val payload = WorkstationDeliveryCardPayload.decode(message.cardJson)
                if (payload != null) buildWorkstationDeliveryCard(payload)
                else buildFailureNotice("工作站交付详情暂不可用。")
            }
            ChatMessageKind.VIDEO_DELIVERY_CARD -> {
                val payload = VideoDeliveryCardPayload.decode(message.cardJson)
                if (payload != null) {
                    VideoDeliveryCardView(
                        context = activity,
                        payload = payload,
                        palette = palette,
                        elderCare = runtime.elderCare,
                        onPlay = { file -> VideoPlayerDialog.show(activity, file, payload.title, palette) },
                        onSaveGallery = { file, title ->
                            val msg = VideoGalleryExporter.saveToGallery(activity, file, title)
                                .getOrElse { "保存失败：${it.message}" }
                            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                        },
                    )
                } else buildFailureNotice("视频卡片暂不可用。")
            }
        }
    }

    private fun bindCollapsibleCard(message: ChatMessage, view: View) {
        when (view) {
            is MarsSteeringNoteChipView -> if (pageVisible) view.bind(message.content, palette)
                else view.bindOptionalText(null)
            is MarsSoulDiffCardView -> if (pageVisible) {
                val additions = extractStringList(message.cardJson, "additions")
                val removals = extractStringList(message.cardJson, "removals")
                view.bind(
                    previousRule = removals.takeIf { it.isNotEmpty() }?.joinToString("；"),
                    proposedRule = additions.joinToString("；").ifBlank { message.content },
                    palette = palette,
                )
            } else view.hide()
        }
    }

    private fun isSemanticFailure(message: ChatMessage): Boolean =
        message.role == ChatRole.ASSISTANT && message.kind == ChatMessageKind.TEXT && !message.isStreaming &&
            (message.content == TimelineFailureCopy.SEMANTIC_MESSAGE ||
                TimelineFailureCopy.historicalSemantic(message.content) || SemanticRouteRetry.decode(message.cardJson) != null)

    private fun buildFailureNotice(detail: String): LinearLayout {
        val detailView = TextView(activity).apply {
            text = detail
            textSize = if (runtime.elderCare) 23f else MarsType.BODY_SP
            setTextColor(palette.textPrimary)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = dp(MarsDimens.CARD_PADDING_H_DP)
            setPadding(padding, padding, padding, padding)
            background = MarsLegacyPanelStyler.rounded(activity, palette.bgSurface, palette.borderSubtle, 14)
            addView(detailView, matchWrap())
        }
        messageViewRestylers[root] = {
            root.background = MarsLegacyPanelStyler.rounded(activity, palette.bgSurface, palette.borderSubtle, 14)
            detailView.setTextColor(palette.textPrimary)
        }
        return root
    }

    private fun buildSemanticFailure(message: ChatMessage): View =
        buildFailureNotice(TimelineFailureCopy.SEMANTIC_MESSAGE).apply {
            val retry = SemanticRouteRetry.decode(message.cardJson)
            if (retry != null) {
                addView(retryButton(message) { onRetryPrompt(message, retry.input) }, matchWrap().apply { topMargin = dp(8) })
            }
        }

    private fun retryButton(message: ChatMessage, onRetry: () -> Unit): TextView =
        cardActionButton(TimelineRetryState.READY.label, MarsSemantic.ACCENT) {
            if (activity.isDestroyed || currentSessionId != message.sessionId ||
                runtime.activeChatSessionId != message.sessionId
            ) return@cardActionButton
            if (!canSubmitFromTimeline()) return@cardActionButton
            onRetry()
            retryButtons[message.messageId]?.let { updateRetryButton(message.messageId, it) }
            onInputGuidanceChanged()
        }.apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            styleRetryButton(this)
            retryButtons[message.messageId] = this
            updateRetryButton(message.messageId, this)
        }

    private fun styleRetryButton(button: TextView) {
        val care = runtime.elderCare
        button.textSize = if (care) 23f else MarsType.BODY_SP
        button.minHeight = kotlin.math.ceil((if (care) 52 else MarsDimens.MIN_TOUCH_TARGET_DP) * density).toInt()
        button.setTextColor(palette.textPrimary)
        button.background = MarsLegacyPanelStyler.ripple(
            palette,
            MarsLegacyPanelStyler.rounded(activity, palette.primaryActionFill, palette.borderSubtle, 14),
        )
    }

    private fun updateRetryButton(messageId: String, button: TextView) {
        val state = runtime.timelineRetries.state(messageId)
        if (button.text != state.label) button.text = state.label
        button.isEnabled = state == TimelineRetryState.READY
        button.alpha = if (button.isEnabled) 1f else 0.85f
    }

    private fun restartTimedOutTask(message: ChatMessage, prompt: String) {
        if (activity.isDestroyed) return
        if (currentSessionId != message.sessionId || runtime.activeChatSessionId != message.sessionId) {
            Toast.makeText(activity, "请回到原会话再重新发起。", Toast.LENGTH_SHORT).show()
            return
        }
        if (canSubmitFromTimeline()) onRetryPrompt(message, prompt)
    }

    fun refreshRetryActions() {
        retryButtons.forEach(::updateRetryButton)
        renderedMessages.values.forEach { (_, view) -> (view as? TaskReceiptView)?.bindRecovery() }
        onInputGuidanceChanged()
    }

    private fun updateTimeoutRecoveryButton(messageId: String, button: TextView) {
        val state = runtime.timelineRetries.state(messageId)
        button.text = when (state) {
            TimelineRetryState.READY -> "按原目标重新发起"
            TimelineRetryState.STARTING -> "正在提交…"
            TimelineRetryState.SUBMITTED -> "已提交重新发起"
        }
        button.isEnabled = state == TimelineRetryState.READY
        styleTaskAction(button, MarsSemantic.ACCENT)
    }

    private fun buildRemoteCommandConfirmationCard(message: ChatMessage, payload: RemoteCommandConfirmationCard): View {
        val root = LinearLayout(activity)
        var currentState = payload.state
        root.apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(MarsDimens.CARD_PADDING_H_DP)
            val padV = dp(MarsDimens.CARD_PADDING_V_DP)
            setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)
            val spec = MarsTimelineCardSpec.forKind(TimelineCardKind.REMOTE_COMMAND_CONFIRMATION_CARD)
            val reducedMotion = !ValueAnimator.areAnimatorsEnabled()
            val title = TextView(activity).apply {
                textSize = MarsType.TITLE_SP
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.textPrimary)
            }
            addView(title, matchWrap())
            val badge = TextView(activity).apply {
                textSize = MarsType.BADGE_SP
                setPadding(dp(8), dp(4), dp(8), dp(4))
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            addView(badge, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

            fun addDetail(value: String, size: Float, color: Int): TextView {
                val detail = TextView(activity).apply {
                    text = value
                    maxLines = 4
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    textSize = size
                    setTextColor(color)
                }
                addView(detail, matchWrap().apply { topMargin = dp(8) })
                return detail
            }
            addDetail(StrictJsonCodec.encode(payload.plan.command), MarsType.BODY_SP, palette.textPrimary)
                .typeface = Typeface.MONOSPACE
            val workspace = payload.plan.workspace ?: "默认受审工作区"
            addDetail("工作区 · $workspace", MarsType.CAPTION_SP, palette.textSecondary)
            addDetail(payload.plan.summary, MarsType.BODY_SP, palette.textPrimary)
            payload.plan.askUser?.let { addDetail("远端确认提示 · $it", MarsType.CAPTION_SP, palette.textSecondary) }
            addDetail("${if (payload.automatic) "审计编号" else "审计确认码"} · ${payload.confirmCode}", MarsType.BADGE_SP, palette.textSecondary)
                .fontFeatureSettings = "tnum"
            val failureCopy = if (payload.automatic) "远端任务未完成，请检查节点连接和执行记录。"
            else "未能启动远端任务。请检查节点连接后重试，或取消本次命令。"
            val error = addDetail(failureCopy, MarsType.CAPTION_SP, palette.textSecondary)

            val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val confirm = taskActionButton("确认执行", MarsSemantic.ACCENT) {}
            val cancel = taskActionButton(if (payload.automatic) "停止" else "取消", MarsSemantic.NEUTRAL) {}
            actions.addView(confirm, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f))
            actions.addView(cancel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
            addView(actions, matchWrap().apply { topMargin = dp(12) })

            fun render(state: RemoteCommandConfirmationState) {
                currentState = state
                val semantic = when (state) {
                    RemoteCommandConfirmationState.PENDING -> MarsSemantic.WARNING
                    RemoteCommandConfirmationState.SUBMITTING -> MarsSemantic.ACCENT
                    RemoteCommandConfirmationState.CONFIRMED, RemoteCommandConfirmationState.AUTO_EXECUTED -> MarsSemantic.SUCCESS
                    RemoteCommandConfirmationState.AUTO_SUBMITTING -> MarsSemantic.WARNING
                    RemoteCommandConfirmationState.FAILED -> MarsSemantic.DANGER
                    else -> MarsSemantic.NEUTRAL
                }
                background = MarsDrawables.matteCard(activity, palette, spec.copy(semantic = semantic), reducedMotion, elderCare)
                title.text = when {
                    payload.automatic -> "对话免确认 · 自动查询"
                    state == RemoteCommandConfirmationState.PENDING -> "远端指令 · 待确认"
                    else -> "受审命令确认"
                }
                title.setTextColor(palette.textPrimary)
                badge.text = state.label
                badge.setTextColor(palette.ink(semantic))
                badge.background = MarsDrawables.badge(activity, palette, semantic)
                val stopped = payload.automatic && state == RemoteCommandConfirmationState.STOPPED
                error.text = if (stopped) "后续自动调用已停止。已提交的任务可能仍在节点执行。" else failureCopy
                error.setTextColor(palette.textSecondary)
                error.visibility = if (state == RemoteCommandConfirmationState.FAILED || stopped) View.VISIBLE else View.GONE
                actions.visibility = if (state.isLive) View.VISIBLE else View.GONE
                confirm.isEnabled = state.canAct && !elderCare
                cancel.isEnabled = state.canAct
                if (payload.automatic) {
                    val canStop = runtime.canStopAuditedChat(message)
                    confirm.visibility = View.GONE
                    actions.visibility = if (canStop) View.VISIBLE else View.GONE
                    cancel.isEnabled = canStop
                }
                styleTaskAction(confirm, MarsSemantic.ACCENT)
                styleTaskAction(cancel, MarsSemantic.NEUTRAL)
            }
            confirm.setOnClickListener {
                if (canSubmitFromTimeline()) {
                    if (runtime.confirmRemoteCommandFromCard(message, payload.confirmCode)) {
                        render(runtime.remoteConfirmationState(message, RemoteCommandConfirmationState.SUBMITTING))
                    } else {
                        val state = runtime.remoteConfirmationState(message, payload.state)
                        render(state)
                        if (state.canAct) {
                            Toast.makeText(activity, "当前无法提交，请检查远端配置和急停状态。", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            cancel.setOnClickListener {
                if (payload.automatic) {
                    if (runtime.stopAuditedChat(message)) render(RemoteCommandConfirmationState.STOPPED)
                } else if (runtime.cancelRemoteCommandFromCard(message)) render(RemoteCommandConfirmationState.CANCELLED)
                else render(runtime.remoteConfirmationState(message, payload.state))
            }
            val resolvedState = runtime.remoteConfirmationState(message, payload.state)
            val state = if (payload.automatic && payload.state == RemoteCommandConfirmationState.AUTO_SUBMITTING &&
                resolvedState != RemoteCommandConfirmationState.AUTO_SUBMITTING
            ) {
                RemoteCommandConfirmationState.STOPPED
            } else resolvedState
            render(state)
            messageViewRestylers[root] = { render(currentState) }
        }
        return root
    }

    private fun buildWorkstationPlanCard(message: ChatMessage, payload: WorkstationPlanCardPayload): View {
        val root = LinearLayout(activity)
        val spec = MarsTimelineCardSpec.forKind(TimelineCardKind.WORKSTATION_PLAN_CARD)
        val textViews = mutableListOf<Pair<TextView, (MarsPalette) -> Int>>()
        val actionButtons = mutableListOf<Pair<TextView, MarsSemantic>>()
        root.apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(MarsDimens.CARD_PADDING_H_DP)
            val padV = dp(MarsDimens.CARD_PADDING_V_DP)
            setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)
            background = MarsDrawables.matteCard(activity, palette, spec)
            elevation = dp(1).toFloat()

            fun addText(
                value: String,
                size: Float,
                color: (MarsPalette) -> Int,
                topMargin: Int = 0,
                bold: Boolean = false,
                mono: Boolean = false,
                selectable: Boolean = false,
                lineSpacingMult: Float? = null,
            ): TextView {
                val view = TextView(activity).apply {
                    text = value
                    textSize = size
                    if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
                    if (mono) typeface = android.graphics.Typeface.MONOSPACE
                    if (selectable) setTextIsSelectable(true)
                    if (lineSpacingMult != null) setLineSpacing(0f, lineSpacingMult)
                    setTextColor(color(palette))
                }
                textViews += view to color
                addView(view, matchWrap().apply { if (topMargin > 0) this.topMargin = topMargin })
                return view
            }

            val plan = payload.plan
            val failed = payload.phase == PlanCardPhase.FAILED
            val headerTitle = if (plan != null) "📋 ${plan.title} · ${payload.phase.label}" else "📋 项目规划 · ${payload.phase.label}"
            addText(headerTitle, MarsType.TITLE_SP, { it.textPrimary }, bold = true)

            if (plan != null && plan.projectDir.isNotBlank()) {
                addText("目录: ${plan.projectDir} · 目标: ${plan.executionTarget}", MarsType.BADGE_SP, { it.textSecondary }, topMargin = dp(4), mono = true)
            }
            if (!failed && plan != null && plan.summary.isNotBlank()) {
                addText(plan.summary, MarsType.CAPTION_SP, { it.textSecondary }, topMargin = dp(4))
            }
            if (!failed && plan != null && plan.todos.isNotEmpty()) {
                val todoText = buildString {
                    for (todo in plan.todos) {
                        append(todo.status.icon).append(' ').append(todo.id).append(". ").append(todo.title)
                        if (!todo.note.isNullOrBlank()) append("（").append(todo.note).append("）")
                        append('\n')
                    }
                }.trimEnd()
                addText(todoText, MarsType.CAPTION_SP, { it.textPrimary }, topMargin = dp(6), selectable = true, lineSpacingMult = 1.3f)
            }
            if (!failed && !plan?.verificationCommand.isNullOrBlank()) {
                addText("验证: ${plan?.verificationCommand}", MarsType.BADGE_SP, { it.textSecondary }, topMargin = dp(4), mono = true)
            }
            if (!failed && !plan?.runtimeNotice.isNullOrBlank()) {
                addText("提示: ${plan?.runtimeNotice}", MarsType.BADGE_SP, { it.inkWarning }, topMargin = dp(4))
            }
            val status = payload.displayStatus()
            if (status.isNotBlank()) {
                val roundSuffix = if (payload.round > 0 && payload.maxRounds > 0) {
                    " · 第 ${payload.round}/${payload.maxRounds} 轮"
                } else ""
                val steps = if (failed && plan != null && plan.todos.isNotEmpty()) {
                    " · 已完成 ${plan.completedCount()}/${plan.todos.size} 步"
                } else ""
                addText(
                    "$status$roundSuffix$steps",
                    if (failed && runtime.elderCare) 23f else MarsType.BADGE_SP,
                    { if (failed) it.inkWarning else it.textSecondary },
                    topMargin = dp(6),
                )
            }
            if (failed && runtime.showsWorkstationRetry(message, payload)) {
                addView(retryButton(message) {
                    runtime.retryWorkstation(message.sessionId, payload.runId, message.messageId)
                }, matchWrap().apply { topMargin = dp(8) })
            }

            val execution = MarsExecutionTraceView(
                activity, workstationDisclosures.getOrPut(message.messageId, ::ExecutionTraceDisclosure),
            )
            tag = WorkstationTraceBinding(payload, execution)
            addView(execution, matchWrap().apply { topMargin = dp(6) })

            if (payload.phase == PlanCardPhase.AWAITING_APPROVAL) {
                val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                val approve = cardActionButton("批准并开始执行", MarsSemantic.ACCENT) {
                    onApproveProjectPlan(payload.runId)
                }
                actionButtons += approve to MarsSemantic.ACCENT
                val cancel = cardActionButton("取消计划", MarsSemantic.NEUTRAL) {
                    onCancelProjectPlan(payload.runId)
                }
                actionButtons += cancel to MarsSemantic.NEUTRAL
                row.addView(approve, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                row.addView(cancel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(row, matchWrap().apply { topMargin = dp(8) })
            }
        }
        messageViewRestylers[root] = {
            root.background = MarsDrawables.matteCard(activity, palette, spec)
            textViews.forEach { (view, color) -> view.setTextColor(color(palette)) }
            actionButtons.forEach { (button, semantic) -> styleCardAction(button, semantic) }
        }
        return root
    }

    private fun buildWorkstationL2Card(payload: WorkstationChatL2CardPayload): View {
        val root = LinearLayout(activity)
        val spec = MarsTimelineCardSpec.forKind(TimelineCardKind.L2_APPROVAL_CARD)
        val textViews = mutableListOf<Pair<TextView, (MarsPalette) -> Int>>()
        val actionButtons = mutableListOf<Pair<TextView, MarsSemantic>>()
        root.apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(MarsDimens.CARD_PADDING_H_DP)
            val padV = dp(MarsDimens.CARD_PADDING_V_DP)
            setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)
            background = MarsDrawables.matteCard(activity, palette, spec)
            elevation = dp(1).toFloat()

            fun addText(
                value: String,
                size: Float,
                color: (MarsPalette) -> Int,
                topMargin: Int = 0,
                bold: Boolean = false,
                mono: Boolean = false,
                selectable: Boolean = false,
            ): TextView {
                val view = TextView(activity).apply {
                    text = value
                    textSize = size
                    if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
                    if (mono) typeface = android.graphics.Typeface.MONOSPACE
                    if (selectable) setTextIsSelectable(true)
                    setTextColor(color(palette))
                }
                textViews += view to color
                addView(view, matchWrap().apply { if (topMargin > 0) this.topMargin = topMargin })
                return view
            }

            addText("⚠ 工程高危操作审批 · ${payload.toolName}", MarsType.TITLE_SP, { it.textPrimary }, bold = true)
            addText(
                listOf(payload.summary, payload.detail).filter(String::isNotBlank).joinToString("\n"),
                MarsType.CAPTION_SP,
                { it.textSecondary },
                topMargin = dp(4),
            )
            if (payload.targetDisplay.isNotBlank()) {
                addText(
                    payload.targetDisplay.take(500),
                    MarsType.BADGE_SP,
                    { it.textPrimary },
                    topMargin = dp(6),
                    mono = true,
                    selectable = true,
                )
            }
            if (payload.resolution != null) {
                addText("处理结果：${payload.resolution}", MarsType.BADGE_SP, { it.textSecondary }, topMargin = dp(6))
            } else {
                val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                val approve = cardActionButton("批准执行", MarsSemantic.WARNING) {
                    onApproveWorkstationL2(payload.approvalId)
                }
                actionButtons += approve to MarsSemantic.WARNING
                val reject = cardActionButton("拒绝", MarsSemantic.NEUTRAL) {
                    onRejectWorkstationL2(payload.approvalId)
                }
                actionButtons += reject to MarsSemantic.NEUTRAL
                row.addView(approve, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                row.addView(reject, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(row, matchWrap().apply { topMargin = dp(8) })
            }
        }
        messageViewRestylers[root] = {
            root.background = MarsDrawables.matteCard(activity, palette, spec)
            textViews.forEach { (view, color) -> view.setTextColor(color(palette)) }
            actionButtons.forEach { (button, semantic) -> styleCardAction(button, semantic) }
        }
        return root
    }

    private fun buildWorkstationDeliveryCard(payload: WorkstationDeliveryCardPayload): View {
        val root = LinearLayout(activity)
        val spec = MarsTimelineCardSpec.forKind(TimelineCardKind.WORKSTATION_DELIVERY_CARD)
        val textViews = mutableListOf<Pair<TextView, (MarsPalette) -> Int>>()
        val previewButtons = mutableListOf<TextView>()
        val actionButtons = mutableListOf<Pair<TextView, MarsSemantic>>()
        root.apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(MarsDimens.CARD_PADDING_H_DP)
            val padV = dp(MarsDimens.CARD_PADDING_V_DP)
            setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)
            background = MarsDrawables.matteCard(activity, palette, spec)
            elevation = dp(1).toFloat()

            fun addText(
                value: String,
                size: Float,
                color: (MarsPalette) -> Int,
                topMargin: Int = 0,
                bold: Boolean = false,
                mono: Boolean = false,
                selectable: Boolean = false,
                maxLineCount: Int? = null,
                tabular: Boolean = false,
            ): TextView {
                val view = TextView(activity).apply {
                    text = value
                    textSize = size
                    if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
                    if (mono) typeface = android.graphics.Typeface.MONOSPACE
                    if (tabular) fontFeatureSettings = MarsType.TABULAR_NUMS
                    if (maxLineCount != null) {
                        maxLines = maxLineCount
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    if (selectable) setTextIsSelectable(true)
                    setTextColor(color(palette))
                }
                textViews += view to color
                addView(view, matchWrap().apply { if (topMargin > 0) this.topMargin = topMargin })
                return view
            }

            val statusLabel = when (payload.status) {
                ReviewDecisionStatus.PENDING -> "待验收"
                ReviewDecisionStatus.CONFIRMED -> "已确认保留"
                ReviewDecisionStatus.ROLLED_BACK -> "已回滚"
            }
            addText("📦 项目交付 · $statusLabel", MarsType.TITLE_SP, { it.textPrimary }, bold = true)
            if (!payload.projectDir.isNullOrBlank()) {
                addText("目录: ${payload.projectDir}", MarsType.BADGE_SP, { it.textSecondary }, topMargin = dp(4), mono = true)
            }
            if (payload.summary.isNotBlank()) {
                addText(
                    TimelineFailureCopy.deliverySummary(payload.summary),
                    MarsType.CAPTION_SP,
                    { it.textPrimary },
                    topMargin = dp(4),
                    selectable = true,
                )
            }
            if (payload.files.isNotEmpty()) {
                val remote = payload.executionTarget.startsWith("REMOTE_MARS_NODE:")
                payload.files.forEach { file ->
                    val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
                    val tag = if (file.isNewFile) "[新建]" else "[修改]"
                    val path = RemoteArtifactPreviewPolicy.safeText(file.relativePath)
                    val fileView = TextView(activity).apply {
                        text = "$tag $path (+${file.addedLines}/-${file.removedLines})"
                        textSize = MarsType.BADGE_SP
                        typeface = android.graphics.Typeface.MONOSPACE
                        fontFeatureSettings = MarsType.TABULAR_NUMS
                        maxLines = 3
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setTextColor(palette.textSecondary)
                        setTextIsSelectable(true)
                    }
                    textViews += fileView to { it.textSecondary }
                    row.addView(fileView, LinearLayout.LayoutParams(0, -2, 1f))
                    if (remote && !elderCare) row.addView(TextView(activity).apply {
                        text = "预览"
                        minWidth = dp(56)
                        minHeight = dp(48)
                        gravity = Gravity.CENTER
                        setTextColor(palette.inkSecondary)
                        background = MarsDrawables.matteCapsule(activity, palette.bgSurface, palette.accentSecondary)
                        setOnClickListener { onPreviewArtifact(file) }
                        pressFeedback()
                    }.also { previewButtons += it })
                    addView(row, matchWrap().apply { topMargin = dp(6) })
                }
            }
            if (!payload.verificationNote.isNullOrBlank()) {
                addText(
                    "验证结果：${TimelineFailureCopy.deliveryVerification(payload.verificationNote)}",
                    MarsType.BADGE_SP,
                    { it.inkSuccess },
                    topMargin = dp(6),
                )
            }
            if (!payload.exportedPath.isNullOrBlank()) {
                addText("已导出：${payload.exportedPath}", MarsType.BADGE_SP, { it.textSecondary }, topMargin = dp(4))
            }

            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            if (payload.status == ReviewDecisionStatus.PENDING) {
                lateinit var confirm: TextView
                lateinit var rollback: TextView
                confirm = cardActionButton("确认保留", MarsSemantic.SUCCESS) {
                    confirm.isEnabled = false
                    rollback.isEnabled = false
                    confirm.text = "确认中…"
                    onConfirmProjectDelivery(payload.runId)
                }
                actionButtons += confirm to MarsSemantic.SUCCESS
                rollback = cardActionButton("一键回滚", MarsSemantic.DANGER) {
                    confirm.isEnabled = false
                    rollback.isEnabled = false
                    rollback.text = "回滚中…"
                    onRollbackProjectDelivery(payload.runId)
                }
                actionButtons += rollback to MarsSemantic.DANGER
                row.addView(confirm, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                row.addView(rollback, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
            }
            val dir = payload.projectDir
            if (!dir.isNullOrBlank() && payload.status != ReviewDecisionStatus.ROLLED_BACK) {
                val export = cardActionButton("导出工作区", MarsSemantic.NEUTRAL) {
                    onExportProjectDelivery(payload.runId, dir)
                }
                actionButtons += export to MarsSemantic.NEUTRAL
                row.addView(export, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            if (row.childCount > 0) {
                addView(row, matchWrap().apply { topMargin = dp(8) })
            }
        }
        messageViewRestylers[root] = {
            root.background = MarsDrawables.matteCard(activity, palette, spec)
            textViews.forEach { (view, color) -> view.setTextColor(color(palette)) }
            previewButtons.forEach { button ->
                button.setTextColor(palette.inkSecondary)
                button.background = MarsDrawables.matteCapsule(activity, palette.bgSurface, palette.accentSecondary)
            }
            actionButtons.forEach { (button, semantic) -> styleCardAction(button, semantic) }
        }
        return root
    }

    private fun cardActionButton(label: String, semantic: MarsSemantic, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            text = label
            textSize = MarsType.CAPTION_SP
            gravity = Gravity.CENTER
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            styleCardAction(this, semantic)
            setOnClickListener { onClick() }
        }

    private fun styleCardAction(button: TextView, semantic: MarsSemantic) {
        button.setTextColor(palette.textPrimary)
        button.background = MarsDrawables.badge(activity, palette, semantic)
    }

    private fun taskActionButton(label: String, semantic: MarsSemantic, onClick: () -> Unit): TextView =
        cardActionButton(label, semantic, onClick).apply { styleTaskAction(this, semantic) }

    private fun styleTaskAction(button: TextView, semantic: MarsSemantic) {
        button.minHeight = dp(if (runtime.elderCare) 52 else maxOf(48, MarsDimens.MIN_TOUCH_TARGET_DP))
        button.textSize = if (runtime.elderCare) 23f else MarsType.CAPTION_SP
        button.setTextColor(palette.ink(semantic))
        button.background = MarsDrawables.badge(activity, palette, semantic)
        button.alpha = if (button.isEnabled) 1f else 0.65f
    }

    private fun buildWebResearchReport(report: WebResearchReport, usage: TokenUsageSnapshot?, locale: Locale): View {
        val spec = MarsTimelineCardSpec.forKind(TimelineCardKind.WEB_RESEARCH_REPORT)
        val titleView = TextView(activity).apply {
            text = report.title
            textSize = MarsType.TITLE_SP
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
        }
        val detailView = TextView(activity).apply {
            text = report.detailText(developerMode, locale)
            textSize = MarsType.CAPTION_SP
            setLineSpacing(0f, MarsType.BODY_LINE_SPACING_MULT)
            setTextColor(palette.textSecondary)
            setTextIsSelectable(true)
        }
        val metadataView = tokenMetadataView(activity).apply {
            bindTokenMetadata(usage?.let(TokenUsageFormatter::formatTotal), palette)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padH = dp(MarsDimens.CARD_PADDING_H_DP)
            val padV = dp(MarsDimens.CARD_PADDING_V_DP)
            setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)
            background = MarsDrawables.matteCard(activity, palette, spec)
            elevation = dp(1).toFloat()
            addView(titleView, matchWrap())
            addView(detailView, matchWrap().apply { topMargin = dp(6) })
            addView(metadataView, matchWrap())
        }
        messageViewRestylers[root] = {
            root.background = MarsDrawables.matteCard(activity, palette, spec)
            titleView.setTextColor(palette.textPrimary)
            detailView.setTextColor(palette.textSecondary)
            metadataView.bindTokenMetadata(usage?.let(TokenUsageFormatter::formatTotal), palette)
        }
        return root
    }

    private fun capabilityCards(message: ChatMessage): List<MarsCapabilityCard> =
        if (message.role == ChatRole.ASSISTANT && message.kind == ChatMessageKind.TEXT && message.cardJson != null) {
            MarsCapabilityCard.decode(message.cardJson)
        } else emptyList()

    private inner class CapabilityReplyView(
        private val message: ChatMessage,
        private val cards: List<MarsCapabilityCard>,
    ) : LinearLayout(activity) {
        private val bubble = MarsMessageBubbleView(activity)
        private val buttons = cards.associateWith { card ->
            TextView(activity).apply {
                setTextColor(palette.textPrimary)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                gravity = Gravity.CENTER_VERTICAL
                background = MarsDrawables.badge(activity, palette, MarsSemantic.NEUTRAL)
                visibility = View.GONE
                setOnClickListener { if (isShown) onOpenCapability(card) }
            }
        }

        init {
            orientation = VERTICAL
            addView(bubble, matchWrap())
            buttons.values.forEach { button ->
                addView(button, LayoutParams(-2, -2).apply { topMargin = dp(4) })
            }
            bindCopy()
        }

        fun bindCopy() = bindBubble(bubble, message)

        fun rebindStyle() {
            bindCopy()
            buttons.values.forEach { button ->
                button.setTextColor(palette.textPrimary)
                button.background = MarsDrawables.badge(activity, palette, MarsSemantic.NEUTRAL)
            }
        }

        fun bindEntries(preceding: ChatMessage?) {
            val visible = visibleTimelineCapabilityCards(cards, message, preceding, developerMode, elderCare)
            buttons.forEach { (card, button) ->
                val label = if (card.requiresConfirmation) "确认进入${card.title}" else "查看${card.title}"
                button.bindOptionalText(label.takeIf { card in visible })
            }
        }
    }

    private inner class TaskReceiptView(
        private val message: ChatMessage,
        private val timeLabel: String?,
    ) : LinearLayout(activity) {
        private val recordedPhase = extractStringField(message.cardJson, "phase")
        private val phase = MarsTimelineCardSpec.receiptPhase(recordedPhase, message.content)
        private val timedOut = phase == TaskCardPhase.FAILED && (
            extractStringField(message.cardJson, "haltedReason") == Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT ||
                message.content.substringBefore(" ·") == Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT
            )
        private val recoveryButton = extractStringField(message.cardJson, "timeoutRecoveryPrompt")
            ?.takeIf { timedOut && it.isNotBlank() }
            ?.let { prompt ->
                taskActionButton("按原目标重新发起", MarsSemantic.ACCENT) {}.apply {
                    setOnClickListener { restartTimedOutTask(message, prompt) }
                }
            }
        private val timeoutCopy = TextView(activity).apply {
            if (timedOut) bindTimeoutCopy(
                view = this,
                copy = if (message.content.substringBefore(" ·") == Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT) {
                    "等待回复超时，设备已安全暂停。本次执行已结束。请核对目标页面后重新输入指令。"
                } else message.content,
            )
        }
        private val steps = extractIntField(message.cardJson, "steps") ?: 0
        private val card = MarsTaskCardView(activity)
        private val archive = ExecutionTraceArchive.readCard(message.cardJson, message.messageId, ExecutionTraceEngine.MODE1)
        private val execution = MarsExecutionTraceView(activity)
        private var traceRecords: List<AuditLogStore.Record>? = null
        private var traceRequested = false
        private var traceLoadFailed = false
        private val trace = TextView(activity).apply {
            visibility = View.GONE
            textSize = MarsType.BADGE_SP
            setTextColor(palette.textSecondary)
            setBackgroundColor(palette.bgSurfaceAlt)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        init {
            orientation = VERTICAL
            addView(card, matchWrap())
            if (timedOut) addView(timeoutCopy, matchWrap().apply { topMargin = dp(4) })
            recoveryButton?.let { addView(it, matchWrap().apply { topMargin = dp(8) }) }
            if (archive != null) addView(execution, matchWrap().apply { topMargin = dp(4) })
            else if (recordedPhase != null) addView(trace, matchWrap().apply { topMargin = dp(4) })
            bindCopy()
        }

        private fun toggleTrace() {
            if (!developerMode) return
            if (trace.visibility == View.VISIBLE) {
                trace.bindOptionalText(null)
                return
            }
            bindTraceCopy(expanded = true)
            if (!traceRequested) {
                traceRequested = true
                onLoadTaskTrace(message.messageId) { result ->
                    result.onSuccess { records ->
                        traceRecords = records.takeLast(40)
                    }.onFailure { traceLoadFailed = true }
                    bindTraceCopy()
                }
            }
        }

        fun bindRecovery() {
            recoveryButton?.let { updateTimeoutRecoveryButton(message.messageId, it) }
        }

        fun rebindStyle() {
            if (timedOut) {
                bindTimeoutCopy(
                    view = timeoutCopy,
                    copy = if (message.content.substringBefore(" ·") == Mode1HumanIntervention.STATUS_INTERVENTION_TIMEOUT) {
                        "等待回复超时，设备已安全暂停。本次执行已结束。请核对目标页面后重新输入指令。"
                    } else message.content,
                )
            }
            trace.setTextColor(palette.textSecondary)
            trace.setBackgroundColor(palette.bgSurfaceAlt)
            bindCopy()
            bindRecovery()
        }

        fun bindCopy() {
            card.onToggleTrace = if (archive == null && developerMode && recordedPhase != null) ::toggleTrace else null
            bindExecutionTrace()
            if (!developerMode) trace.bindOptionalText(null)
            card.bind(
                title = if (timedOut) timeoutTitle(timeLabel) else MarsTimelineCardSpec.controlTitle(timeLabel, phase),
                currentStep = steps,
                totalSteps = if (timedOut) 0 else steps,
                phase = if (timedOut) TaskCardPhase.PAUSED else phase,
                statusDetail = if (timedOut) "" else formatTaskDetail(phase, message.content),
                palette = palette,
                usage = message.usage,
            )
            bindTraceCopy()
        }

        fun bindExecutionTrace() {
            execution.bind(
                archive.orEmpty(), true, pageVisible && message.sessionId == currentSessionId,
                palette, message.usage?.totalTokens,
            )
        }

        fun hideExecutionTrace() {
            execution.clearDisplay()
            trace.bindOptionalText(null)
        }

        private fun bindTraceCopy(expanded: Boolean = trace.visibility == View.VISIBLE) {
            if (!expanded || !pageVisible || message.sessionId != currentSessionId) return
            val copy = traceRecords?.joinToString("\n") { record ->
                val raw = record.actionSummary ?: record.detail ?: record.gate2Status ?: record.gate1Status
                "第 ${record.step} 步 · ${HumanReadableCopyMapper.formatTraceStep(raw, developerMode, interactionLocale(currentSessionId))}"
            }?.ifBlank { "暂无轨迹记录" }
                ?: if (traceLoadFailed) "暂时无法读取轨迹" else "正在读取轨迹…"
            trace.bindOptionalText(copy)
        }
    }

    private fun formatTaskDetail(phase: TaskCardPhase, raw: String): String = when {
        phase == TaskCardPhase.FAILED || phase == TaskCardPhase.EMERGENCY_STOPPED ->
            HumanReadableCopyMapper.formatFailureReason(raw, developerMode, interactionLocale(currentSessionId))
        !phase.isTerminal -> HumanReadableCopyMapper.formatTraceStep(raw, developerMode, interactionLocale(currentSessionId))
        else -> raw
    }

    private fun timeoutTitle(time: String?) =
        listOfNotNull("控机", time, "已安全暂停").joinToString(" · ")

    private fun bindTimeoutCopy(view: TextView, copy: String) {
        view.text = copy
        view.textSize = if (runtime.elderCare) 23f else MarsType.CAPTION_SP
        view.setTextColor(palette.textPrimary)
        view.setPadding(dp(12), dp(8), dp(12), dp(8))
        view.background = MarsDrawables.capsule(activity, palette.surfaceElevated, palette.borderSubtle)
    }

    private fun hideLiveTask() {
        liveTaskHost.visibility = View.GONE
        liveExecutionTrace.clearDisplay()
        liveTaskHost.contentDescription = null
        liveTaskCard.clearHiddenCopy()
        liveTimeoutCopy.bindOptionalText(null)
        bindLiveTaskActions()
    }

    private fun rebindLiveTaskCard() {
        onInputGuidanceChanged()
        val visible = pageVisible && liveTaskActive && (!liveTaskPhase.isTerminal || liveTaskSessionId == currentSessionId)
        if (!visible) {
            hideLiveTask()
            rebindTimelineStatus()
            return
        }
        liveTaskHost.visibility = View.VISIBLE
        rebindTimelineStatus()
        liveTaskCard.bind(
            title = if (liveInterventionTimedOut) timeoutTitle(liveTaskTime)
                else MarsTimelineCardSpec.controlTitle(liveTaskTime, liveTaskPhase),
            currentStep = liveTaskStep,
            totalSteps = if (liveInterventionTimedOut) 0 else liveTaskTotal,
            phase = if (liveInterventionTimedOut) TaskCardPhase.PAUSED else liveTaskPhase,
            statusDetail = if (liveInterventionTimedOut) "" else
                formatTaskDetail(liveTaskPhase, liveTaskDetail).take(if (liveTaskPhase.isTerminal) 160 else 120),
            palette = palette,
            steeringCount = liveSteeringCount,
            usage = liveTaskUsage,
            description = if (liveInterventionTimedOut) "" else
                listOf(liveTaskApp, liveTaskGoal).filter(String::isNotBlank).joinToString(" · "),
            progress = mode1Progress.takeUnless { liveInterventionTimedOut },
        )
        liveTimeoutCopy.visibility = if (liveInterventionTimedOut) View.VISIBLE else View.GONE
        if (liveInterventionTimedOut) bindTimeoutCopy(liveTimeoutCopy, liveTaskDetail)
        else liveTimeoutCopy.clearHiddenText()
        bindLiveTaskActions()
    }

    private fun currentLivePause(): Mode1UserPause? {
        if (!liveTaskActive || (liveTaskPhase != TaskCardPhase.RUNNING && liveTaskPhase != TaskCardPhase.PAUSED) ||
            liveLoopHost.visibility == View.VISIBLE || EmergencyStopBus.GLOBAL.isKilled()
        ) return null
        return runtime.mode1.activeService?.taskPause?.takeIf { it.taskId == liveTaskId }
    }

    private fun bindLiveTaskActions() {
        val snapshot = currentLivePause()?.snapshot
        val state = snapshot?.state
        val show = liveEndRequested || (snapshot?.delegated == false && state != Mode1UserPause.State.ENDED)
        val visible = liveTaskHost.visibility == View.VISIBLE && show && !liveTaskPhase.isTerminal
        liveTaskActions.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            liveTaskActions.contentDescription = null
            livePauseButton.clearHiddenText()
            liveEndButton.clearHiddenText()
            return
        }
        livePauseButton.text = when (state) {
            Mode1UserPause.State.PAUSED_BY_USER -> "继续任务"
            Mode1UserPause.State.RESTORING -> "正在恢复…"
            else -> "暂停任务"
        }
        livePauseButton.isEnabled = !liveEndRequested &&
            (state == Mode1UserPause.State.RUNNING || state == Mode1UserPause.State.PAUSED_BY_USER)
        liveEndButton.text = if (liveEndRequested) "正在结束…" else "结束任务"
        liveEndButton.isEnabled = !liveEndRequested && snapshot != null
        styleTaskAction(livePauseButton, MarsSemantic.NEUTRAL)
        styleTaskAction(liveEndButton, MarsSemantic.DANGER)
    }

    private fun toggleLiveTaskPause() {
        val pause = currentLivePause() ?: return
        val before = pause.snapshot
        if (before.delegated || liveEndRequested ||
            (before.state != Mode1UserPause.State.RUNNING && before.state != Mode1UserPause.State.PAUSED_BY_USER)
        ) return
        val now = SystemClock.uptimeMillis()
        if (lastPauseActionAt >= 0 && now - lastPauseActionAt < ViewConfiguration.getDoubleTapTimeout()) return
        lastPauseActionAt = now
        onPauseOrResumeLiveTask()
        when (pause.snapshot.state) {
            Mode1UserPause.State.PAUSED_BY_USER -> {
                liveTaskPhase = TaskCardPhase.PAUSED
                liveTaskDetail = "任务已暂停。您可以手动操作，再点继续任务。"
            }
            Mode1UserPause.State.RESTORING -> liveTaskDetail = "正在返回目标页面并恢复任务…"
            else -> Unit
        }
        rebindLiveTaskCard()
    }

    private fun confirmEndLiveTask() {
        val pause = currentLivePause() ?: return
        if (liveEndRequested) return
        val dialog = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("结束当前任务？")
            .setMessage("结束后会关闭本次执行。稍后可以重新发起任务。")
            .setNegativeButton("保留任务", null)
            .setPositiveButton("结束任务") { _, _ ->
                if (currentLivePause() === pause && pause.snapshot.state != Mode1UserPause.State.ENDED &&
                    !pause.snapshot.delegated && !liveEndRequested
                ) {
                    liveEndRequested = true
                    bindLiveTaskActions()
                    onInputGuidanceChanged()
                    if (!onCancelLiveTask()) {
                        liveEndRequested = false
                        bindLiveTaskActions()
                        onInputGuidanceChanged()
                        Toast.makeText(activity, "任务状态已更新，请查看时间线。", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        val confirmation = MarsLegacyPanelStyler.showDialog(dialog, palette)
        for (which in listOf(android.content.DialogInterface.BUTTON_POSITIVE, android.content.DialogInterface.BUTTON_NEGATIVE)) {
            val button = confirmation.getButton(which)
            val semantic = if (which == android.content.DialogInterface.BUTTON_POSITIVE) MarsSemantic.DANGER else MarsSemantic.NEUTRAL
            styleTaskAction(button, semantic)
        }
    }

    private fun rebindEmergencyCard() {
        val visible = pageVisible && emergencyKilled
        resetEmergencyBtn.bindOptionalText("解除急停并恢复待命".takeIf { visible })
        if (visible) {
            liveEmergencyCard.visibility = View.VISIBLE
            liveEmergencyCard.bind(
                headline = "已触发全局急停",
                reason = emergencyDetail.ifBlank { "所有控机、语音与后台动作已硬停止。确认安全后点击下方按钮恢复待命。" },
                palette = palette,
            )
        } else liveEmergencyCard.hide()
        rebindTimelineStatus()
    }

    fun updateVoiceHorizon(label: String?) {
        if (elderCare || voiceLabel == label) return
        voiceLabel = label
        rebindTimelineStatus()
        bindHorizon()
    }

    fun pushHorizonVoiceLevel(level: Float) {
        if (!elderCare) horizon.pushVoiceLevel(level)
    }

    fun setHomeCramped(cramped: Boolean) {
        if (elderCare || homeCramped == cramped) return
        homeCramped = cramped
        fitHomeScene()
        if (!cramped) {
            scrollView.post {
                if (!activity.isDestroyed && emptyStateBox.visibility == View.VISIBLE && !homeCramped) {
                    scrollView.scrollTo(0, 0)
                }
            }
        }
        syncHorizonBounds()
    }

    private fun isSceneCramped(availableDp: Int): Boolean =
        homeCramped || emergencyKilled || activity.resources.configuration.fontScale > 1.3f ||
            availableDp < (if (voiceLabel != null) 260 else 190)

    /** Defers horizon bounds sync out of the layout pass so it can never nest a requestLayout() call. */
    private fun scheduleSyncHorizonBounds() {
        if (elderCare || horizonBoundsSyncPosted) return
        horizonBoundsSyncPosted = true
        timelineRoot.post {
            horizonBoundsSyncPosted = false
            if (!activity.isDestroyed) syncHorizonBounds()
        }
    }

    private fun syncHorizonBounds() {
        if (elderCare) return
        // Keep the previous home geometry available while the persistent canvas morphs into chat.
        if (emptyStateBox.visibility != View.VISIBLE) return
        val railVisible = starterPillsBox.visibility == View.VISIBLE
        val tools = if (railVisible) starterPillsBox.height else 0
        val composerReserve = dp(68) + homeRailAnchorGapPx
        val available = ((timelineRoot.height - tools - composerReserve) / density).toInt()
        val cramped = isSceneCramped(available)
        val baseReserve = if (voiceLabel != null) copyBox.height + dp(12) else tools + composerReserve
        val copyBottomPx = copyBottomWithinHorizon()
        val bottomReservedPx = maxOf(baseReserve, pinnedCapsulesReservePx())
        if (copyBottomPx == lastHorizonCopyBottomPx &&
            bottomReservedPx == lastHorizonBottomReservedPx &&
            cramped == lastHorizonCramped
        ) return
        lastHorizonCopyBottomPx = copyBottomPx
        lastHorizonBottomReservedPx = bottomReservedPx
        lastHorizonCramped = cramped
        horizon.updateLayoutBounds(
            copyBottomPx = copyBottomPx,
            bottomReservedPx = bottomReservedPx,
            cramped = cramped,
        )
    }

    private fun pinnedCapsulesReservePx(): Int {
        if (pinnedCapsulesScroll.visibility != View.VISIBLE || pinnedCapsulesScroll.height <= 0) return 0
        if (timelineRoot.height <= 0) return 0
        val capsuleLocation = IntArray(2)
        val rootLocation = IntArray(2)
        pinnedCapsulesScroll.getLocationInWindow(capsuleLocation)
        timelineRoot.getLocationInWindow(rootLocation)
        val capsuleTopInRoot = capsuleLocation[1] - rootLocation[1]
        if (capsuleTopInRoot <= 0) return 0
        return (timelineRoot.height - capsuleTopInRoot + dp(8)).coerceAtLeast(0)
    }

    private fun applyTimelineSurfaceMask(showEmpty: Boolean) {
        if (elderCare) return
        val surfaceColor = if (showEmpty) android.graphics.Color.TRANSPARENT else palette.bgCanvas
        scrollView.setBackgroundColor(surfaceColor)
        container.setBackgroundColor(surfaceColor)
        emptyStateBox.background = null
        if (showEmpty && voiceLabel == null) {
            timelineRoot.background = AmbientSheenDrawable(palette, MarsPerformanceMode.isDegraded(activity, elderCare = elderCare))
        } else {
            timelineRoot.setBackgroundColor(palette.bgCanvas)
        }
    }

    private fun copyBottomWithinHorizon(): Int {
        val copyLocation = IntArray(2)
        val horizonLocation = IntArray(2)
        copyBox.getLocationInWindow(copyLocation)
        horizon.getLocationInWindow(horizonLocation)
        return (copyLocation[1] - horizonLocation[1] + copyBox.height).coerceAtLeast(0)
    }

    fun updatePinnedWorkstreams(items: List<WorkstreamState>) {
        pinnedWorkstreamsCache = items
        bindPinnedWorkstreamCapsules()
    }

    fun updateVideoRenderProgress(progress: VideoRenderProgress?) {
        val wasVisible = liveVideoProgressCard.visibility == View.VISIBLE
        if (progress == null) {
            if (wasVisible) {
                org.mobileagent.v2.app.ui.motion.MarsMotionKit.beginSpringTransition(container)
                liveVideoProgressCard.visibility = View.GONE
            }
            return
        }
        liveVideoProgressCard.bind(progress)
        if (!wasVisible) {
            org.mobileagent.v2.app.ui.motion.MarsMotionKit.beginSpringTransition(container)
            liveVideoProgressCard.visibility = View.VISIBLE
            if (!userScrolledUp) {
                scrollView.post {
                    if (!activity.isDestroyed) scrollView.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
    }

    fun refreshPinnedWorkstreams() {
        pinnedWorkstreamsCache = pinnedWorkstreamsProvider()
        bindPinnedWorkstreamCapsules()
    }

    private fun bindPinnedWorkstreamCapsules() {
        if (elderCare) {
            pinnedCapsulesScroll.visibility = View.GONE
            return
        }
        val states = pinnedWorkstreamsCache ?: pinnedWorkstreamsProvider()
        val messagesEmpty = renderedMessages.isEmpty() && lastMessages.isEmpty() &&
            liveMessages.isEmpty() && finishingReplies.isEmpty() && pendingFinals.isEmpty()
        val capsules = MemoryHubUiPolicy.emptyStateCapsules(messagesEmpty, elderCare, states)
        val show = emptyStateBox.visibility == View.VISIBLE && capsules.isNotEmpty()
        pinnedCapsulesScroll.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) {
            syncHorizonBounds()
            return
        }
        val key = capsules.joinToString("|") { "${it.workstreamId}:${it.title}:${it.updatedAtMs}" }
        if (key == pinnedCapsulesKey) return
        pinnedCapsulesKey = key
        pinnedCapsulesHost.removeAllViews()
        capsules.forEach { state ->
            val capsule = TextView(activity).apply {
                text = state.title
                textSize = 14f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(150)
                minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, dp(12), 0)
                setTextColor(palette.textPrimary)
                background = MarsDrawables.matteCapsule(activity, palette.surfaceContainer, palette.borderSubtle, 0.85f)
                contentDescription = "续接任务：${state.title}"
                setOnClickListener { onResumeWorkstream(state) }
            }
            pinnedCapsulesHost.addView(capsule, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) })
        }
        pinnedCapsulesScroll.post { syncHorizonBounds() }
    }

    private fun updateHomeRailVisibility(showEmpty: Boolean = emptyStateBox.visibility == View.VISIBLE) {
        if (elderCare) return
        val visible = elderCare && showEmpty && pageVisible && voiceLabel == null && !imeVisible
        starterPillsBox.visibility = if (visible) View.VISIBLE else View.GONE
        syncHorizonBounds()
    }

    private fun fitHomeScene() {
        if (elderCare || emptyStateBox.visibility != View.VISIBLE || scrollView.height == 0) return
        if (starterPillsBox.visibility == View.VISIBLE && starterPillsBox.height == 0) {
            return // The tools' height-change listener retries after the first measurement.
        }
        val railVisible = starterPillsBox.visibility == View.VISIBLE
        val tools = if (railVisible) starterPillsBox.height else 0
        val composerReserve = dp(68) + homeRailAnchorGapPx
        val availablePx = timelineRoot.height - tools - composerReserve
        val availableDp = (availablePx / density).toInt()
        val copyDp = (copyBox.height / density).toInt().coerceAtLeast(72)
        val cramped = isSceneCramped(availableDp)
        val adaptivePx = dp(HorizonInteraction.adaptiveSceneHeight(availableDp, copyDp, voiceLabel != null, cramped))
        val target = if (voiceLabel == null && !cramped && availableDp >= 190) {
            minOf(adaptivePx, availablePx.coerceAtLeast(dp(190)))
        } else {
            adaptivePx
        }
        applySceneHeight(target)
        if (!homeCramped && scrollView.scrollY != 0) {
            scrollView.scrollTo(0, 0)
        }
        syncHorizonBounds()
    }

    private fun applySceneHeight(targetPx: Int) {
        val lp = scene.layoutParams as? LinearLayout.LayoutParams ?: return
        if (scene.minimumHeight == targetPx && lp.height == targetPx) return
        if (scene.isInLayout || emptyStateBox.isInLayout || scrollView.isInLayout) {
            scene.post { applySceneHeight(targetPx) }
            return
        }
        scene.minimumHeight = targetPx
        lp.height = targetPx
        scene.layoutParams = lp
    }

    private fun bindHorizon() {
        val voice = voiceLabel
        val (time, ink) = horizon.bind(palette, voice != null)
        onHorizonChromeChanged(time.daypart, voice != null)
        val lp = copyBox.layoutParams as FrameLayout.LayoutParams
        val wantGravity = if (voice != null) Gravity.BOTTOM else Gravity.TOP
        if (lp.gravity != wantGravity) {
            lp.gravity = wantGravity
            copyBox.layoutParams = lp
        }
        if (voice != null) {
            val night = MarsThemeTokens.EYE_CARE_DARK
            copyBox.setPadding(dp(16), dp(8), dp(16), dp(18))
            emptyGreeting.gravity = Gravity.CENTER_HORIZONTAL
            emptyGreeting.setPadding(0, 0, 0, 0)
            emptyGreeting.textSize = 16f
            emptyGreeting.setTextColor(night.inkPrimary)
            emptyHint.gravity = Gravity.CENTER_HORIZONTAL
            emptyHint.setPadding(0, dp(4), 0, 0)
            emptyHint.textSize = 21f
            emptyHint.setTextColor(night.textPrimary)
        } else {
            copyBox.setPadding(dp(16), dp(16), dp(16), dp(12))
            emptyGreeting.gravity = Gravity.CENTER_HORIZONTAL
            emptyGreeting.setPadding(0, 0, 0, 0)
            emptyGreeting.textSize = 28f
            emptyGreeting.setTextColor(ink)
            emptyHint.gravity = Gravity.CENTER_HORIZONTAL
            emptyHint.setPadding(0, dp(4), 0, 0)
            emptyHint.textSize = 18f
            emptyHint.setTextColor(ink)
        }
        val greeting = voice ?: time.greeting
        val hint = if (voice == null) "今天想做点什么？" else "可以随时打字或挂断"
        val degraded = MarsPerformanceMode.isDegraded(activity, elderCare = elderCare)
        emptyStateBox.background = null
        if (!elderCare && voice == null && emptyStateBox.visibility == View.VISIBLE) {
            timelineRoot.background = AmbientSheenDrawable(palette, degraded)
            MarsHeadlineReveal.animate(emptyGreeting, greeting, delayMs = 0L, degraded = degraded)
            MarsHeadlineReveal.animate(emptyHint, hint, delayMs = 90L, degraded = degraded)
        } else {
            timelineRoot.setBackgroundColor(palette.bgCanvas)
            if (emptyGreeting.text != greeting) emptyGreeting.text = greeting
            if (emptyHint.text != hint) emptyHint.text = hint
        }
        if (elderCare) starterPillsBox.visibility = if (voice == null) View.VISIBLE else View.GONE
        else updateHomeRailVisibility()
        updateStarterQuickChips()
        fitHomeScene()
        syncHorizonBounds()
    }

    private fun buildStarterQuickChips() {
        starterQuickGrid.apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        starterQuickGrid.removeAllViews()
        starterQuickChips.clear()
        STARTER_QUICK_PROMPTS.chunked(2).forEachIndexed { rowIndex, rowPrompts ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            rowPrompts.forEachIndexed { columnIndex, prompt ->
                val chip = TextView(activity).apply {
                    text = prompt
                    contentDescription = prompt
                    textSize = 14f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setOnClickListener {
                        onHapticCue(MarsFeedbackCue.MICRO_DETENT)
                        onPrefillPrompt(prompt)
                    }
                }
                starterQuickChips += chip
                row.addView(chip, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (columnIndex > 0) marginStart = dp(8)
                })
            }
            starterQuickGrid.addView(row, matchWrap().apply {
                if (rowIndex > 0) topMargin = dp(8)
            })
        }
        bindStarterQuickChips(palette)
    }

    private fun bindStarterQuickChips(next: MarsPalette) {
        if (elderCare) return
        val reducedMotion = Settings.Global.getFloat(
            activity.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
        val matte = MarsMatteSurfacePolicy.resolve(next, reducedMotion = reducedMotion)
        starterQuickChips.forEach { chip ->
            chip.setTextColor(next.textPrimary)
            chip.background = MarsDrawables.matteCapsule(activity, matte.surfaceColor, matte.borderColor, matte.strokeWidthDp)
        }
    }

    private fun updateStarterQuickChips(showEmpty: Boolean = emptyStateBox.visibility == View.VISIBLE) {
        if (elderCare) return
        val visible = showEmpty && pageVisible && !immersiveVoiceVisible && voiceLabel == null
        val target = if (visible) View.VISIBLE else View.GONE
        if (starterQuickGrid.visibility == target) return
        starterQuickGrid.visibility = target
        if (showEmpty) {
            scheduleSyncHorizonBounds()
            scene.post { fitHomeScene() }
        }
    }

    private fun bindStarterPillsInPlace(next: MarsPalette) {
        if (!elderCare) {
            val existing = starterPillsBox.getChildAt(0) as? HorizonToolSheet.FavoritesRailView
            if (existing != null) {
                existing.applyPalette(next)
            } else {
                while (starterPillsBox.childCount > 0) {
                    starterPillsBox.removeViewAt(starterPillsBox.childCount - 1)
                }
                starterPillsBox.addView(HorizonToolSheet(activity, next).favorites(onOpenTool, onAllTools), matchWrap())
            }
            bindStarterQuickChips(next)
            return
        }
        val prompts = listOf("帮我点一杯咖啡", "帮我查一份资料")
        prompts.forEachIndexed { index, prompt ->
            val existing = starterPillsBox.getChildAt(index) as? TextView
            val pill = existing ?: TextView(activity).also {
                starterPillsBox.addView(it, index, matchWrap().apply { topMargin = dp(8) })
            }
            styleStarterPill(pill, next, prompt)
        }
        while (starterPillsBox.childCount > prompts.size) {
            starterPillsBox.removeViewAt(starterPillsBox.childCount - 1)
        }
    }

    private fun styleStarterPill(pill: TextView, next: MarsPalette, prompt: String) {
        if (pill.text != prompt) pill.text = prompt
        pill.textSize = 23f
        pill.gravity = Gravity.CENTER
        pill.minHeight = dp(HorizonInteraction.touch(true))
        pill.setTextColor(next.textPrimary)
        pill.background = MarsDrawables.matteCapsule(activity, next.bgSurface, next.borderSubtle)
        pill.setOnClickListener { onPrefillPrompt(prompt) }
    }

    private fun extractStringField(json: String?, key: String): String? = runCatching {
        if (json.isNullOrBlank()) return null
        StrictJsonCodec().parseObject(json)[key] as? String
    }.getOrNull()

    private fun extractIntField(json: String?, key: String): Int? = runCatching {
        if (json.isNullOrBlank()) return null
        (StrictJsonCodec().parseObject(json)[key] as? StrictJsonCodec.JsonNumber)?.asIntOrNull()
    }.getOrNull()

    private fun extractStringList(json: String?, key: String): List<String> = runCatching {
        if (json.isNullOrBlank()) return emptyList()
        (StrictJsonCodec().parseObject(json)[key] as? List<*>)?.mapNotNull { it as? String }.orEmpty()
    }.getOrDefault(emptyList())

    private fun matchWrap() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
