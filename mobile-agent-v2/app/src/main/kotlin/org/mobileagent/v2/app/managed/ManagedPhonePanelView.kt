package org.mobileagent.v2.app.managed

import android.content.Context
import android.graphics.Typeface
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.app.ui.theme.MarsEstopTokens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType

/** The five mandatory visual states for the managed phone sheet. */
enum class ManagedPhonePanelState {
    NORMAL,
    EMPTY,
    RUNNING,
    BLOCKED,
    EXTREME,
}

/** UI projection of orchestrator + triage state. Never contains raw notification copy. */
data class ManagedPhonePanelSnapshot(
    val tier: ManagedPhoneTier = ManagedPhoneTier.OFF,
    val remainingMs: Long = 0L,
    val allowedPackages: Set<String> = emptySet(),
    val allowedActions: Set<ManagedActionKind> = emptySet(),
    val enabledReadOnlyActions: Set<ManagedActionKind> = ManagedActionKind.readOnlyKinds,
    val queuedCount: Int = 0,
    val queuedTaskIds: List<String> = emptyList(),
    val queuedTaskLabels: List<String> = emptyList(),
    val runningLabel: String? = null,
    val timeline: List<String> = emptyList(),
    val lastTriageSummary: String? = null,
    val lastReason: ManagedGateReason? = null,
    val consecutiveFailures: Int = 0,
    val circuitBreakerOpen: Boolean = false,
    val emergencyStopped: Boolean = false,
    val elderCareLocked: Boolean = false,
    val sessionExpired: Boolean = false,
    val taintLocked: Boolean = false,
    val completedCount: Int = 0,
    val failedCount: Int = 0,
    val humanTakeoverState: HumanTakeoverState = HumanTakeoverState.READY_FOR_AI,
)

/** Deterministic 5-state resolver (blocked > running > extreme > empty > normal). */
object ManagedPhonePanelStateResolver {
    private val BLOCKING_REASONS = setOf(
        ManagedGateReason.ELDER_CARE_LOCKED,
        ManagedGateReason.ESTOP_KILLED,
        ManagedGateReason.CIRCUIT_BREAKER_OPEN,
        ManagedGateReason.SESSION_EXPIRED,
        ManagedGateReason.GATE1_TAINT_LOCKED,
    )

    fun resolve(snapshot: ManagedPhonePanelSnapshot): ManagedPhonePanelState {
        val reason = snapshot.lastReason
        if (snapshot.emergencyStopped || snapshot.elderCareLocked || snapshot.circuitBreakerOpen ||
            snapshot.sessionExpired || snapshot.taintLocked || (reason != null && reason in BLOCKING_REASONS)
        ) {
            return ManagedPhonePanelState.BLOCKED
        }
        if (snapshot.queuedCount > 0 || snapshot.runningLabel != null) {
            return ManagedPhonePanelState.RUNNING
        }
        val hasHistory = snapshot.completedCount > 0 || snapshot.failedCount > 0 ||
            !snapshot.lastTriageSummary.isNullOrBlank()
        if (hasHistory && isExtreme(snapshot)) return ManagedPhonePanelState.EXTREME
        if (!hasHistory) return ManagedPhonePanelState.EMPTY
        return ManagedPhonePanelState.NORMAL
    }

    fun isExtreme(snapshot: ManagedPhonePanelSnapshot): Boolean =
        snapshot.queuedCount > EXTREME_QUEUE_THRESHOLD ||
            snapshot.completedCount > EXTREME_COUNT_THRESHOLD ||
            snapshot.failedCount > EXTREME_COUNT_THRESHOLD ||
            snapshot.allowedPackages.size > EXTREME_PACKAGE_THRESHOLD ||
            (snapshot.runningLabel?.length ?: 0) > EXTREME_TEXT_LENGTH ||
            (snapshot.lastTriageSummary?.length ?: 0) > EXTREME_TEXT_LENGTH

    const val EXTREME_QUEUE_THRESHOLD = 99
    const val EXTREME_COUNT_THRESHOLD = 999
    const val EXTREME_PACKAGE_THRESHOLD = 12
    const val EXTREME_TEXT_LENGTH = 64
}

/**
 * Eye-care matte sheet for managed phone mode (see MARS_UI_VISUAL_AND_MOTION_SPEC.md §1/§6).
 *
 * - Colors come only from [MarsPalette] semantic slots, [MarsEstopTokens] and
 *   [MarsMatteSurfacePolicy]-resolved surfaces; no hard-coded color literals.
 * - Card nesting is capped at two layers (sheet card + inner summary strip); every control is
 *   content-sized with a >= 48dp touch target; numeric readouts use [MarsType.TABULAR_NUMS].
 * - Covers all five states (normal / empty / running / blocked-error / extreme data) and
 *   degrades running breathing to a static frame when the animator scale is 0f.
 */
class ManagedPhonePanelView(
    context: Context,
    private val onSelectTier: (ManagedPhoneTier) -> Unit = {},
    private val onSelectDuration: (Long) -> Unit = {},
    private val onTogglePackage: (String) -> Unit = {},
    private val onToggleAction: (ManagedActionKind) -> Unit = {},
    private val onHandover: () -> Unit = {},
    private val onEnqueueTask: (String) -> Unit = {},
    private val onClearQueue: () -> Unit = {},
    private val onCancelTask: (String) -> Unit = {},
    private val onEmergencyStop: () -> Unit = {},
) : LinearLayout(context) {

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK
    private var snapshot: ManagedPhonePanelSnapshot = ManagedPhonePanelSnapshot()
    private var uiState: ManagedPhonePanelState = ManagedPhonePanelState.EMPTY
    private var selectedTier: ManagedPhoneTier? = null
    private var selectedDuration: Long? = null
    private var lastRenderedTier: ManagedPhoneTier? = null

    private val titleView: TextView
    private val subtitleView: TextView
    private val statusBadge: TextView
    private val tierChips: Map<ManagedPhoneTier, TextView>
    private val durationChips: Map<Long, TextView>
    private val summaryStrip: LinearLayout
    private val whitelistView: TextView
    private val statsView: TextView
    private val runningView: TextView
    private val triageView: TextView
    private val queueInput: EditText
    private val enqueueButton: TextView
    private val queueEmptyView: TextView
    private val clearQueueButton: TextView
    private val queueRows: List<LinearLayout>
    private val queueLabels: List<TextView>
    private val queueCancelButtons: List<TextView>
    private val blockedBanner: TextView
    private val guideView: TextView
    private val appChips: Map<String, TextView>
    private val appHintView: TextView
    private val actionChips: Map<ManagedActionKind, TextView>
    private val actionHintView: TextView
    private val handoverButton: TextView
    private val handoverHint: TextView
    private val timelineEmpty: TextView
    private val timelineRows: List<TextView>
    private val estopButton: TextView
    private val estopHintView: TextView
    private val sectionLabels = mutableListOf<TextView>()

    private val reducedMotion: Boolean
        get() = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(true)

    private val breathingRunnable = object : Runnable {
        override fun run() {
            if (uiState != ManagedPhonePanelState.RUNNING || reducedMotion) {
                runningView.alpha = 1f
                return
            }
            val elapsed = SystemClock.uptimeMillis()
            runningView.alpha = MarsMotion.breathingAlpha(
                elapsedMs = elapsed,
                periodMs = MarsMotion.BREATHING_PERIOD_MS,
                reducedMotion = false,
            )
            postDelayed(this, BREATHING_TICK_MS)
        }
    }

    init {
        orientation = VERTICAL
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))

        titleView = createText(MarsType.TITLE_SP, bold = true).apply {
            text = ManagedPhoneCopy.SHEET_TITLE
            isAccessibilityHeading = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(titleView)

        subtitleView = createText(MarsType.CAPTION_SP, bold = false).apply {
            text = ManagedPhoneCopy.SHEET_SUBTITLE
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(subtitleView, topMargin(4))

        statusBadge = createText(MarsType.BADGE_SP, bold = true).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
        }
        addView(statusBadge, topMargin(10))

        addView(sectionLabel("托管到哪一步"), topMargin(12))
        val tierRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val tierMap = linkedMapOf<ManagedPhoneTier, TextView>()
        ManagedPhoneTier.entries.forEachIndexed { index, tier ->
            val chip = createText(MarsType.TABLE_SP, bold = true).apply {
                text = tier.plainLabelZh
                gravity = Gravity.CENTER
                minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                setPadding(context.dp(6), context.dp(8), context.dp(6), context.dp(8))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedTier = tier
                    onSelectTier(tier)
                    renderChipsAndActions()
                }
            }
            tierMap[tier] = chip
            tierRow.addView(
                chip,
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index < ManagedPhoneTier.entries.lastIndex) marginEnd = context.dp(6)
                },
            )
        }
        tierChips = tierMap
        addView(tierRow, topMargin(4))

        addView(sectionLabel("托管多久"), topMargin(10))
        val durationRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val durationMap = linkedMapOf<Long, TextView>()
        ManagedPhonePresets.durations.forEachIndexed { index, (durationMs, label) ->
            val chip = createText(MarsType.TABLE_SP, bold = true).apply {
                text = label
                gravity = Gravity.CENTER
                fontFeatureSettings = MarsType.TABULAR_NUMS
                minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                setPadding(context.dp(6), context.dp(8), context.dp(6), context.dp(8))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedDuration = durationMs
                    onSelectDuration(durationMs)
                    renderChipsAndActions()
                }
            }
            durationMap[durationMs] = chip
            durationRow.addView(
                chip,
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index < ManagedPhonePresets.durations.lastIndex) marginEnd = context.dp(6)
                },
            )
        }
        durationChips = durationMap
        addView(durationRow, topMargin(4))

        summaryStrip = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }
        whitelistView = createText(MarsType.CAPTION_SP, bold = false).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        statsView = createText(MarsType.TABLE_SP, bold = false).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        runningView = createText(MarsType.CAPTION_SP, bold = true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        triageView = createText(MarsType.CAPTION_SP, bold = false).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        summaryStrip.addView(whitelistView)
        summaryStrip.addView(statsView, topMargin(4))
        summaryStrip.addView(runningView, topMargin(4))
        summaryStrip.addView(triageView, topMargin(4))
        addView(summaryStrip, topMargin(10))

        handoverButton = createText(MarsType.BODY_SP, bold = true).apply {
            text = ManagedPhoneCopy.HANDOVER_ACTION
            contentDescription = ManagedPhoneCopy.HANDOVER_ACTION
            gravity = Gravity.CENTER
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isClickable = true
            isFocusable = true
            setOnClickListener { onHandover() }
        }
        addView(handoverButton, topMargin(8))
        handoverHint = createText(MarsType.CAPTION_SP, bold = false).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(handoverHint, topMargin(4))

        addView(sectionLabel("交办一件事"), topMargin(12))
        queueInput = EditText(context).apply {
            hint = "输入要交给 AI 排队办的事..."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP)
            includeFontPadding = false
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
        }
        addView(queueInput, topMargin(4))
        enqueueButton = createText(MarsType.BODY_SP, bold = true).apply {
            text = "加入队列"
            contentDescription = "加入队列"
            gravity = Gravity.CENTER
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            maxLines = 1
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val taskText = queueInput.text?.toString()?.trim().orEmpty()
                if (taskText.isNotEmpty()) {
                    onEnqueueTask(taskText)
                    queueInput.setText("")
                }
            }
        }
        addView(enqueueButton, topMargin(6))
        queueEmptyView = createText(MarsType.CAPTION_SP, bold = false).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(queueEmptyView, topMargin(6))
        val rowViews = mutableListOf<LinearLayout>()
        val labelViews = mutableListOf<TextView>()
        val cancelViews = mutableListOf<TextView>()
        List(QUEUE_ROWS) { index ->
            val label = createText(MarsType.CAPTION_SP, bold = false).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val cancel = createText(MarsType.BADGE_SP, bold = true).apply {
                text = "取消"
                contentDescription = "取消这项排队任务"
                gravity = Gravity.CENTER
                minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                minWidth = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    snapshot.queuedTaskIds.getOrNull(index)?.let(onCancelTask)
                }
            }
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    label,
                    LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) },
                )
                addView(cancel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            }
            row.visibility = View.GONE
            rowViews += row
            labelViews += label
            cancelViews += cancel
            addView(row, topMargin(3))
        }
        queueRows = rowViews
        queueLabels = labelViews
        queueCancelButtons = cancelViews
        clearQueueButton = createText(MarsType.BADGE_SP, bold = true).apply {
            text = "清空队列"
            contentDescription = "清空队列"
            gravity = Gravity.CENTER
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            maxLines = 1
            isClickable = true
            isFocusable = true
            setOnClickListener { onClearQueue() }
        }
        addView(clearQueueButton, topMargin(4))

        blockedBanner = createText(MarsType.CAPTION_SP, bold = true).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
        }
        addView(blockedBanner, topMargin(8))

        guideView = createText(MarsType.CAPTION_SP, bold = false).apply {
            text = ManagedPhoneCopy.EMPTY_GUIDE
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(guideView, topMargin(8))

        addView(sectionLabel("只在哪些应用里帮忙"), topMargin(12))
        appHintView = createText(MarsType.CAPTION_SP, bold = false).apply {
            text = "不选也能只看消息；名单外的应用会先问你。"
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(appHintView, topMargin(2))
        val appMap = linkedMapOf<String, TextView>()
        ManagedPhonePresets.starterApps.chunked(2).forEach { pair ->
            val appRow = LinearLayout(context).apply { orientation = HORIZONTAL }
            pair.forEachIndexed { index, preset ->
                val chip = createText(MarsType.TABLE_SP, bold = true).apply {
                    text = preset.labelZh
                    gravity = Gravity.CENTER
                    minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                    minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                    setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        onTogglePackage(preset.packageName)
                        renderChipsAndActions()
                    }
                }
                appMap[preset.packageName] = chip
                appRow.addView(
                    chip,
                    LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (index < pair.lastIndex) marginEnd = context.dp(6)
                    },
                )
            }
            if (pair.size == 1) {
                appRow.addView(View(context), LayoutParams(0, 1, 1f).apply { marginStart = context.dp(6) })
            }
            addView(appRow, topMargin(6))
        }
        appChips = appMap

        addView(sectionLabel("允许它做什么"), topMargin(12))
        actionHintView = createText(MarsType.CAPTION_SP, bold = false).apply {
            text = "这些动作只在「白名单代办」下生效；支付、验证码永远不代办。"
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(actionHintView, topMargin(2))
        val actionMap = linkedMapOf<ManagedActionKind, TextView>()
        ManagedPhonePresets.actionToggles.forEach { preset ->
            val chip = createText(MarsType.TABLE_SP, bold = true).apply {
                text = preset.labelZh
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    onToggleAction(preset.actionKind)
                    renderChipsAndActions()
                }
            }
            actionMap[preset.actionKind] = chip
            addView(chip, topMargin(6))
        }
        actionChips = actionMap

        addView(sectionLabel("托管战报"), topMargin(12))
        timelineEmpty = createText(MarsType.CAPTION_SP, bold = false).apply {
            text = "还没有战报，开启后这里会记下每一步。"
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(timelineEmpty, topMargin(2))
        timelineRows = List(TIMELINE_ROWS) {
            createText(MarsType.CAPTION_SP, bold = false).apply {
                fontFeatureSettings = MarsType.TABULAR_NUMS
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        }
        timelineRows.forEach { row -> addView(row, topMargin(3)) }

        estopButton = createText(MarsType.BODY_SP, bold = true).apply {
            text = ManagedPhoneCopy.ESTOP_LABEL
            contentDescription = ManagedPhoneCopy.ESTOP_LABEL
            gravity = Gravity.CENTER
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            isClickable = true
            isFocusable = true
            setOnClickListener { onEmergencyStop() }
        }
        addView(estopButton, topMargin(14))

        estopHintView = createText(MarsType.BADGE_SP, bold = false).apply {
            text = ManagedPhoneCopy.ESTOP_HINT
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(estopHintView, topMargin(4))
        applyPalette(palette)
        render(snapshot)
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        applyPaletteInternal()
    }

    fun render(next: ManagedPhonePanelSnapshot) {
        snapshot = next
        uiState = ManagedPhonePanelStateResolver.resolve(next)
        if (lastRenderedTier != null && lastRenderedTier != next.tier) {
            selectedTier = next.tier
            selectedDuration = null
        }
        if (selectedTier == null) selectedTier = next.tier
        lastRenderedTier = next.tier

        val extreme = uiState == ManagedPhonePanelState.EXTREME
        val semantic = statusSemantic(next)
        statusBadge.text = statusText(next)
        statusBadge.background = MarsDrawables.badge(context, palette, semantic)
        statusBadge.setTextColor(palette.ink(semantic))

        whitelistView.text = ManagedPhoneCopy.plainWhitelistSummary(
            next.allowedPackages,
            next.allowedActions,
            next.enabledReadOnlyActions,
        )
        statsView.text = "队列 ${ManagedPhoneCopy.countLabel(next.queuedCount)} · 完成 ${ManagedPhoneCopy.countLabel(next.completedCount)} · " +
            "失败 ${ManagedPhoneCopy.countLabel(next.failedCount)} · 连续失败 ${ManagedPhoneCopy.countLabel(next.consecutiveFailures)}"
        statsView.maxLines = if (extreme) 1 else 2

        val runningText = runningText(next)
        runningView.text = runningText
        runningView.visibility = if (runningText.isEmpty()) View.GONE else View.VISIBLE
        runningView.maxLines = if (extreme) 1 else 2
        val emptyQueueText = queueEmptyText(next)
        queueEmptyView.text = emptyQueueText
        queueEmptyView.visibility = if (emptyQueueText.isEmpty()) View.GONE else View.VISIBLE
        queueRows.forEachIndexed { index, row ->
            val id = next.queuedTaskIds.getOrNull(index)
            val label = next.queuedTaskLabels.getOrNull(index)
            if (id != null && label != null) {
                queueLabels[index].text = label
                row.visibility = View.VISIBLE
            } else {
                queueLabels[index].text = ""
                row.visibility = View.GONE
            }
        }
        clearQueueButton.visibility = if (next.queuedCount > 0) View.VISIBLE else View.GONE

        val triageText = next.lastTriageSummary?.takeIf { it.isNotBlank() }?.let { "最近分拣：$it" }.orEmpty()
        triageView.text = triageText
        triageView.visibility = if (triageText.isEmpty()) View.GONE else View.VISIBLE
        triageView.maxLines = if (extreme) 1 else 2

        blockedBanner.visibility = if (uiState == ManagedPhonePanelState.BLOCKED) View.VISIBLE else View.GONE
        blockedBanner.text = if (uiState == ManagedPhonePanelState.BLOCKED) blockedText(next) else ""
        guideView.visibility = if (uiState == ManagedPhonePanelState.EMPTY) View.VISIBLE else View.GONE

        timelineEmpty.visibility = if (next.timeline.isEmpty()) View.VISIBLE else View.GONE
        timelineRows.forEachIndexed { index, row ->
            val line = next.timeline.getOrNull(index)
            row.text = line.orEmpty()
            row.visibility = if (line == null) View.GONE else View.VISIBLE
        }

        renderChipsAndActions()
        restartBreathing()
    }

    val currentState: ManagedPhonePanelState get() = uiState

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(breathingRunnable)
        runningView.alpha = 1f
    }

    private fun applyPaletteInternal() {
        val matte = MarsMatteSurfacePolicy.resolve(
            palette = palette,
            reducedMotion = reducedMotion,
            elderCare = snapshot.elderCareLocked,
            elevated = true,
        )
        background = MarsDrawables.roundedRect(
            context,
            matte.surfaceColor,
            matte.borderColor,
            MarsShape.CARD_RADIUS_DP,
        )
        titleView.setTextColor(palette.textPrimary)
        subtitleView.setTextColor(palette.textSecondary)
        summaryStrip.background = MarsDrawables.roundedRect(
            context,
            palette.bgSurfaceAlt,
            matte.borderColor,
            MarsShape.CARD_RADIUS_DP,
        )
        whitelistView.setTextColor(palette.textSecondary)
        statsView.setTextColor(palette.textPrimary)
        runningView.setTextColor(palette.inkPrimary)
        queueInput.setTextColor(palette.textPrimary)
        queueInput.setHintTextColor(palette.textHint)
        queueInput.background = MarsDrawables.roundedRect(
            context,
            palette.bgSurfaceAlt,
            matte.borderColor,
            MarsShape.TABLE_RADIUS_DP,
        )
        queueEmptyView.setTextColor(palette.textSecondary)
        queueLabels.forEach { it.setTextColor(palette.textPrimary) }
        queueCancelButtons.forEach { it.setTextColor(palette.textSecondary) }
        clearQueueButton.setTextColor(palette.textSecondary)
        triageView.setTextColor(palette.textSecondary)
        blockedBanner.background = MarsDrawables.roundedRect(
            context,
            palette.badgeContainer(MarsSemantic.DANGER),
            palette.accentDanger,
            MarsShape.ERROR_BANNER_RADIUS_DP,
        )
        blockedBanner.setTextColor(palette.inkDanger)
        guideView.setTextColor(palette.textSecondary)
        appHintView.setTextColor(palette.textSecondary)
        actionHintView.setTextColor(palette.textSecondary)
        handoverHint.setTextColor(palette.textSecondary)
        timelineEmpty.setTextColor(palette.textHint)
        timelineRows.forEach { it.setTextColor(palette.textSecondary) }
        estopHintView.setTextColor(palette.textSecondary)
        sectionLabels.forEach { it.setTextColor(palette.textSecondary) }
        render(snapshot)
    }

    private fun renderChipsAndActions() {
        val pending = selectedTier ?: snapshot.tier
        tierChips.forEach { (tier, chip) ->
            val enabled = !snapshot.elderCareLocked || tier == ManagedPhoneTier.OFF
            styleChoiceChip(chip, selected = tier == pending, enabled = enabled, strong = true)
        }
        val durationActive = snapshot.tier.isActive && snapshot.remainingMs > 0L &&
            !snapshot.elderCareLocked && !snapshot.emergencyStopped
        val selectedDurationMs = selectedDuration ?: if (snapshot.tier.isActive && snapshot.remainingMs > 0L) {
            ManagedPhonePresets.selectedDurationMs(snapshot.remainingMs)
        } else {
            null
        }
        durationChips.forEach { (durationMs, chip) ->
            styleChoiceChip(chip, selected = durationMs == selectedDurationMs, enabled = durationActive, strong = true)
        }
        appChips.forEach { (packageName, chip) ->
            val selected = packageName in snapshot.allowedPackages
            chip.contentDescription = "${chip.text}${if (selected) "，已加入" else "，未加入"}"
            styleChoiceChip(chip, selected = selected, enabled = !snapshot.elderCareLocked, strong = false)
        }
        actionChips.forEach { (kind, chip) ->
            val selected = if (kind.readOnly) {
                kind in snapshot.enabledReadOnlyActions
            } else {
                kind in snapshot.allowedActions
            }
            chip.contentDescription = "${chip.text}${if (selected) "，已开启" else "，已关闭"}"
            styleChoiceChip(chip, selected = selected, enabled = !snapshot.elderCareLocked, strong = false)
        }

        val handoverVisible = snapshot.tier.isActive || snapshot.queuedCount > 0 || snapshot.runningLabel != null ||
            snapshot.humanTakeoverState.yielded
        handoverButton.visibility = if (handoverVisible) View.VISIBLE else View.GONE
        handoverHint.visibility = handoverButton.visibility
        val handoverEnabled = snapshot.tier.isActive && !snapshot.elderCareLocked && !snapshot.emergencyStopped
        val yielded = snapshot.humanTakeoverState == HumanTakeoverState.YIELDED_USER_ACTIVE
        handoverButton.isEnabled = handoverEnabled
        handoverButton.setTextColor(
            when {
                !handoverEnabled -> palette.disabledText
                yielded -> palette.onFill
                else -> palette.textPrimary
            },
        )
        handoverButton.background = MarsLegacyPanelStyler.ripple(
            palette,
            if (handoverEnabled && yielded) {
                MarsDrawables.capsule(context, palette.accentPrimary)
            } else {
                MarsDrawables.capsule(
                    context,
                    if (handoverEnabled) palette.bgSurfaceAlt else palette.disabledFill,
                    if (handoverEnabled) palette.borderSubtle else palette.disabledBorder,
                )
            },
        )
        handoverHint.text = handoverHintText(snapshot.humanTakeoverState)

        val queueEditable = !snapshot.elderCareLocked && !snapshot.emergencyStopped
        val enqueueEnabled = snapshot.tier.isActive && queueEditable
        queueInput.isEnabled = queueEditable
        queueInput.background = MarsDrawables.roundedRect(
            context,
            if (queueEditable) palette.bgSurfaceAlt else palette.disabledFill,
            if (queueEditable) palette.borderSubtle else palette.disabledBorder,
            MarsShape.TABLE_RADIUS_DP,
        )
        enqueueButton.isEnabled = enqueueEnabled
        enqueueButton.setTextColor(
            when {
                !enqueueEnabled -> palette.disabledText
                else -> palette.onFill
            },
        )
        enqueueButton.background = MarsLegacyPanelStyler.ripple(
            palette,
            if (enqueueEnabled) {
                MarsDrawables.roundedRect(
                    context,
                    palette.accentPrimary,
                    palette.accentPrimary,
                    MarsShape.CHIP_RADIUS_DP,
                )
            } else {
                MarsDrawables.roundedRect(
                    context,
                    palette.disabledFill,
                    palette.disabledBorder,
                    MarsShape.CHIP_RADIUS_DP,
                )
            },
        )
        val clearEnabled = snapshot.queuedCount > 0 && queueEditable
        clearQueueButton.isEnabled = clearEnabled
        clearQueueButton.setTextColor(if (clearEnabled) palette.textPrimary else palette.disabledText)
        clearQueueButton.background = MarsLegacyPanelStyler.ripple(
            palette,
            MarsDrawables.roundedRect(
                context,
                if (clearEnabled) palette.bgSurfaceAlt else palette.disabledFill,
                if (clearEnabled) palette.borderSubtle else palette.disabledBorder,
                MarsShape.CHIP_RADIUS_DP,
            ),
        )
        queueCancelButtons.forEach { button ->
            button.isEnabled = queueEditable
            button.setTextColor(if (queueEditable) palette.textSecondary else palette.disabledText)
            button.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.roundedRect(
                    context,
                    if (queueEditable) palette.bgSurfaceAlt else palette.disabledFill,
                    if (queueEditable) palette.borderSubtle else palette.disabledBorder,
                    MarsShape.CHIP_RADIUS_DP,
                ),
            )
        }

        val estopEnabled = snapshot.tier.isActive || snapshot.queuedCount > 0 || snapshot.runningLabel != null
        estopButton.isEnabled = estopEnabled
        estopButton.setTextColor(if (estopEnabled) MarsEstopTokens.onFill(palette) else palette.disabledText)
        estopButton.background = MarsLegacyPanelStyler.ripple(
            palette,
            if (estopEnabled) {
                MarsDrawables.capsule(context, MarsEstopTokens.fill(palette))
            } else {
                MarsDrawables.capsule(context, palette.disabledFill, palette.disabledBorder)
            },
        )
    }

    private fun styleChoiceChip(chip: TextView, selected: Boolean, enabled: Boolean, strong: Boolean) {
        chip.isEnabled = enabled
        chip.setTextColor(
            when {
                !enabled -> palette.disabledText
                selected -> palette.onFill
                else -> palette.textPrimary
            },
        )
        val fill = when {
            !enabled -> palette.disabledFill
            selected -> palette.accentPrimary
            else -> palette.bgSurfaceAlt
        }
        val stroke = when {
            !enabled -> palette.disabledBorder
            selected -> palette.accentPrimary
            else -> palette.borderSubtle
        }
        val radius = if (strong) MarsShape.CHIP_RADIUS_DP else MarsShape.TABLE_RADIUS_DP
        chip.background = MarsLegacyPanelStyler.ripple(
            palette,
            MarsDrawables.roundedRect(context, fill, stroke, radius),
        )
    }

    private fun restartBreathing() {
        removeCallbacks(breathingRunnable)
        if (uiState == ManagedPhonePanelState.RUNNING && !reducedMotion) {
            postDelayed(breathingRunnable, BREATHING_TICK_MS)
        } else {
            runningView.alpha = 1f
        }
    }

    private fun statusSemantic(next: ManagedPhonePanelSnapshot): MarsSemantic = when {
        uiState == ManagedPhonePanelState.BLOCKED -> MarsSemantic.DANGER
        next.tier.isActive -> MarsSemantic.ACCENT
        else -> MarsSemantic.NEUTRAL
    }

    private fun statusText(next: ManagedPhonePanelSnapshot): String = when {
        next.elderCareLocked -> "关怀模式锁定"
        next.emergencyStopped -> "急停已触发"
        next.tier == ManagedPhoneTier.OFF -> "已关闭"
        else -> "${next.tier.plainLabelZh} · ${ManagedPhoneCopy.formatRemaining(next.remainingMs)}"
    }

    private fun blockedText(next: ManagedPhonePanelSnapshot): String = when {
        next.elderCareLocked -> "关怀模式中已锁定：和 AI 全托管手机模式不能同时开。"
        next.emergencyStopped -> "已急停：托管停止，队列已清空。"
        next.circuitBreakerOpen -> "连续没办成 ${next.consecutiveFailures} 次，已暂停；人工重置后再继续。"
        next.sessionExpired -> "托管时间到了，请重新选时长。"
        next.taintLocked -> "检测到敏感内容，先交给你处理。"
        else -> next.lastReason?.let(ManagedPhoneCopy::reasonLabel) ?: "托管已先停下。"
    }

    private fun runningText(next: ManagedPhonePanelSnapshot): String {
        val label = next.runningLabel
        val base = when {
            label != null -> "正在办：$label"
            next.queuedCount > 0 -> "排队中 ${ManagedPhoneCopy.countLabel(next.queuedCount)} 项，等着开始"
            else -> ""
        }
        if (base.isEmpty()) return ""
        val takeover = takeoverText(next.humanTakeoverState)
        return if (takeover.isEmpty()) base else "$base · $takeover"
    }

    private fun queueEmptyText(next: ManagedPhonePanelSnapshot): String = when {
        next.queuedTaskIds.isNotEmpty() -> ""
        next.queuedCount > 0 -> "排队中 ${ManagedPhoneCopy.countLabel(next.queuedCount)} 项"
        next.tier.isActive -> "队列空着，随时可以交办。"
        else -> "还没有事项在排队。"
    }

    private fun handoverHintText(state: HumanTakeoverState): String = when (state) {
        HumanTakeoverState.READY_FOR_AI -> "想让 AI 接手时，点一下「交给你办」。"
        HumanTakeoverState.YIELDED_USER_ACTIVE -> "你碰过手机，代办先让给你；点「交给你办」继续。"
        HumanTakeoverState.YIELDED_PHONE_CALL -> "正在通话，结束后再交给你办。"
        HumanTakeoverState.YIELDED_SECURE_WINDOW -> "当前是安全页面，离开后再继续。"
        HumanTakeoverState.PAUSED_ESTOP -> "急停中，解除后才能继续。"
    }

    private fun takeoverText(state: HumanTakeoverState): String = when (state) {
        HumanTakeoverState.READY_FOR_AI -> ""
        HumanTakeoverState.YIELDED_USER_ACTIVE -> "已让给人工"
        HumanTakeoverState.YIELDED_PHONE_CALL -> "通话中，已让给人工"
        HumanTakeoverState.YIELDED_SECURE_WINDOW -> "安全页面，已让给人工"
        HumanTakeoverState.PAUSED_ESTOP -> "急停暂停"
    }

    private fun sectionLabel(label: String): TextView = createText(MarsType.CAPTION_SP, bold = true).apply {
        text = label
        isAccessibilityHeading = true
        sectionLabels += this
    }

    private fun createText(sizeSp: Float, bold: Boolean): TextView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        includeFontPadding = false
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        setTextColor(palette.textPrimary)
    }

    private fun topMargin(dp: Int): LayoutParams = LayoutParams(
        LayoutParams.MATCH_PARENT,
        LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = context.dp(dp) }

    companion object {
        private const val BREATHING_TICK_MS = 48L
        private const val TIMELINE_ROWS = 5
        private const val QUEUE_ROWS = 5
    }
}

/**
 * Compact status capsule shown at the top of the main column while managed mode is active.
 * A single tap opens [ManagedPhoneDialogController]; visual height stays capsule-sized while
 * the touch target is >= 48dp.
 */
internal class ManagedPhoneStatusCapsuleView(context: Context) : TextView(context) {
    var onOpenPanel: (() -> Unit)? = null

    private var palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK

    init {
        gravity = Gravity.CENTER
        minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(context.dp(12), context.dp(3), context.dp(12), context.dp(3))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.BADGE_SP)
        includeFontPadding = false
        typeface = Typeface.DEFAULT_BOLD
        fontFeatureSettings = MarsType.TABULAR_NUMS
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        setOnClickListener { onOpenPanel?.invoke() }
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
    }

    fun render(snapshot: ManagedPhonePanelSnapshot) {
        if (snapshot.tier == ManagedPhoneTier.OFF && !snapshot.emergencyStopped) {
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE
        val semantic = when {
            snapshot.emergencyStopped || snapshot.elderCareLocked || snapshot.circuitBreakerOpen -> MarsSemantic.DANGER
            snapshot.sessionExpired || snapshot.taintLocked -> MarsSemantic.WARNING
            snapshot.tier.isActive -> MarsSemantic.ACCENT
            else -> MarsSemantic.NEUTRAL
        }
        text = when {
            snapshot.emergencyStopped -> "托管 · 急停"
            snapshot.elderCareLocked -> "托管 · 关怀锁定"
            snapshot.circuitBreakerOpen -> "托管 · 熔断"
            snapshot.sessionExpired -> "托管 ${snapshot.tier.shortLabelZh} · 已过期"
            snapshot.tier.isActive -> "托管 ${snapshot.tier.shortLabelZh} · ${ManagedPhoneCopy.formatRemaining(snapshot.remainingMs)}"
            else -> "托管"
        }
        setTextColor(palette.ink(semantic))
        background = MarsLegacyPanelStyler.ripple(
            palette,
            MarsDrawables.badge(context, palette, semantic),
        )
        contentDescription = "$text，点击打开全托管面板"
    }
}