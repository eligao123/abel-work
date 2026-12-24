package org.mobileagent.v2.app.terminal

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import android.widget.Toast
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillProposal
import org.mobileagent.v2.spi.skill.SkillSpec

/**
 * Agent-First Workstation UI for the 6th tab ("工作站") with responsive dual layouts:
 * - Handset (< 720dp): compact top bar -> notification banner -> AI conversation/approval/Diff
 *   feed -> collapsible read-only terminal monitor drawer -> native dual-mode [EditText] bar.
 * - Samsung DeX (>= 720dp): 42% left Agent conversation & dual-mode input column + 58% right
 *   always-visible 60fps [MarsTerminalCanvasView] monitor & red/green Diff inspector tabs.
 */
class WorkstationPanelView(
    private val activity: Activity,
    private val dirtyVersionProvider: () -> Long,
    private val snapshotProvider: (Long) -> TerminalScreenSnapshot?,
    private val onPickBootstrapZip: () -> Unit,
    private val onStartOrRestartShell: (cols: Int, rows: Int) -> Unit,
    private val onEmergencyStop: () -> Unit,
    private val onOpenNotificationSettings: () -> Unit,
    private val onSendInput: (ByteArray) -> Unit,
    private val onResize: (cols: Int, rows: Int) -> Unit,
    private val onFontSizeChanged: (Float) -> Unit,
    private val onViewportVisibilityChanged: (Boolean) -> Unit,
    private val onSubmitDualModeInput: (String) -> Unit,
    private val onInputModeChanged: (WorkstationInputMode) -> Unit,
    private val onInputDraftChanged: (String) -> Unit,
    private val onReuseShellCommand: (String) -> Unit,
    private val onToggleRawTerminalInput: () -> Unit,
    private val onToggleHeaderDetails: () -> Unit,
    private val onToggleTerminalDrawer: () -> Unit,
    private val onDexRightTabChanged: (DexRightTab) -> Unit,
    private val onApproveL2: (String) -> Unit,
    private val onRejectL2: (String) -> Unit,
    private val onConfirmFinalReview: (String) -> Unit,
    private val onRollbackFinalReview: (String) -> Unit,
    private val onToggleReadOnlyGroup: (String) -> Unit,
    private val onToggleSkillPanel: () -> Unit = {},
    private val onApproveSkillProposal: (String) -> Unit = {},
    private val onRejectSkillProposal: (String) -> Unit = {},
    private val onToggleSkillPinned: (String) -> Unit = {},
    private val onToggleSkillLocked: (String) -> Unit = {},
    private val onRollbackOrRestoreSkill: (String) -> Unit = {},
) {
    var palette: MarsPalette = MarsThemeController(activity).palette(activity.resources.configuration)
        private set

    private var rootView: View? = null
    private var topCardView: LinearLayout? = null
    private var notificationBannerText: TextView? = null
    private var terminalPaneView: LinearLayout? = null
    private var dualInputBox: LinearLayout? = null
    private var lastState: WorkstationUiState? = null
    private val trackedButtons = mutableListOf<Pair<Button, Role>>()

    private val modifierState = OneShotModifierState()
    private val isDexWide: Boolean =
        activity.resources.configuration.screenWidthDp >= DEX_WIDE_THRESHOLD_DP

    private var restoringInput: Boolean = false
    private var lastRenderedChatItems: List<WorkstationChatItem>? = null
    private var lastRenderedHistory: List<String>? = null
    private var lastRenderedDiffKey: String? = null
    private var lastRenderedSkillKey: String? = null

    private lateinit var modeBadgeText: TextView
    private lateinit var compactBootstrapText: TextView
    private lateinit var headerToggleButton: Button
    private lateinit var headerDetailsPanel: LinearLayout
    private lateinit var statusLineText: TextView
    private lateinit var workspaceLineText: TextView
    private lateinit var hintOrErrorText: TextView
    private lateinit var importButton: Button
    private lateinit var startShellButton: Button
    private lateinit var skillPanelToggleButton: Button
    private lateinit var skillPanelContainer: LinearLayout
    private lateinit var notificationBanner: LinearLayout

    private lateinit var chatScrollView: ScrollView
    private lateinit var chatFeedContainer: LinearLayout

    private lateinit var terminalCanvas: MarsTerminalCanvasView
    private lateinit var monitorQuickBar: LinearLayout
    private lateinit var rawToggleMonitorBtn: Button
    private lateinit var extraKeysWrapper: LinearLayout
    private lateinit var ctrlKeyButton: Button
    private lateinit var altKeyButton: Button

    // Handset collapsible drawer views
    private var drawerHeaderButton: Button? = null
    private var drawerBody: LinearLayout? = null

    // DeX right pane views
    private var dexTerminalTabBtn: Button? = null
    private var dexDiffTabBtn: Button? = null
    private var dexTerminalContainer: LinearLayout? = null
    private var dexDiffScroll: ScrollView? = null
    private var dexDiffContainer: LinearLayout? = null

    // Native dual-mode input bar
    private lateinit var aiModeBtn: Button
    private lateinit var shellModeBtn: Button
    private lateinit var shellHistoryScroll: HorizontalScrollView
    private lateinit var shellHistoryRow: LinearLayout
    private lateinit var nativeInputEdit: EditText
    private lateinit var sendInputBtn: Button

    fun build(): View {
        trackedButtons.clear()
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.bgCanvas)
        }
        rootView = root

        root.addView(
            buildTopControlBar(),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) },
        )

        notificationBanner = buildNotificationBanner()
        root.addView(
            notificationBanner,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) },
        )

        val agentColumn = buildAgentConversationAndInputColumn()
        val terminalPane = buildTerminalMonitorPane()

        if (isDexWide) {
            val split = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            split.addView(
                agentColumn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.42f).apply {
                    rightMargin = dp(8)
                },
            )
            split.addView(
                buildDexRightPane(terminalPane),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.58f),
            )
            root.addView(
                split,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
            )
        } else {
            // Handset layout: conversation feed (weight 1) + collapsible terminal drawer + bottom native input bar
            val handsetBody = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            handsetBody.addView(
                buildChatScrollView(),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
            )
            handsetBody.addView(
                buildCollapsibleDrawer(terminalPane),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) },
            )
            handsetBody.addView(
                buildNativeDualModeInputBar(),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) },
            )
            root.addView(
                handsetBody,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
            )
        }

        renderModifiers(modifierState.snapshot())
        return root
    }

    fun applyPalette(next: MarsPalette) {
        val changed = next != palette
        palette = next
        if (!::modeBadgeText.isInitialized) return
        if (!changed) {
            renderModifiers(modifierState.snapshot())
            return
        }
        restyleStaticChrome()
        lastRenderedChatItems = null
        lastRenderedHistory = null
        lastRenderedDiffKey = null
        lastRenderedSkillKey = null
        lastState?.let { render(it) }
        renderModifiers(modifierState.snapshot())
    }

    private fun restyleStaticChrome() {
        rootView?.setBackgroundColor(palette.bgCanvas)
        topCardView?.background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
        styleModeBadge(lastState?.workstationMode ?: false)
        compactBootstrapText.setTextColor(palette.textPrimary)
        statusLineText.setTextColor(palette.textPrimary)
        workspaceLineText.setTextColor(palette.textSecondary)
        hintOrErrorText.setTextColor(palette.textSecondary)
        notificationBanner.background = roundedRect(
            palette.badgeContainer(MarsSemantic.WARNING), dp(8).toFloat(), palette.accentWarning,
        )
        notificationBannerText?.setTextColor(palette.inkWarning)
        chatScrollView.background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
        terminalPaneView?.background = roundedRect(palette.surfaceInput, dp(8).toFloat(), palette.borderSubtle)
        monitorQuickBar.setBackgroundColor(palette.bgSurfaceAlt)
        extraKeysWrapper.setBackgroundColor(palette.bgSurfaceAlt)
        dexDiffScroll?.background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
        dualInputBox?.background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
        skillPanelContainer.background = roundedRect(palette.surfaceElevated, dp(6).toFloat(), palette.borderSubtle)
        if (::nativeInputEdit.isInitialized) {
            nativeInputEdit.setTextColor(palette.textPrimary)
            nativeInputEdit.setHintTextColor(palette.textHint)
            nativeInputEdit.background = MarsLegacyPanelStyler.inputBackground(activity, palette)
        }
        trackedButtons.forEach { (button, role) -> styleActionButton(button, role) }
    }

    private fun styleModeBadge(workstationMode: Boolean) {
        val semantic = if (workstationMode) MarsSemantic.ACCENT else MarsSemantic.NEUTRAL
        modeBadgeText.setTextColor(palette.ink(semantic))
        modeBadgeText.background = roundedRect(
            palette.badgeContainer(semantic), dp(4).toFloat(), palette.accent(semantic),
        )
    }

    fun render(state: WorkstationUiState) {
        if (!::modeBadgeText.isInitialized) return
        lastState = state

        modeBadgeText.text = if (state.workstationMode) "WORKSTATION" else "STANDARD"
        styleModeBadge(state.workstationMode)

        val bootstrapShort = when (state.bootstrapState) {
            is WorkstationBootstrapUiState.NotInstalled -> "未安装"
            is WorkstationBootstrapUiState.Installing -> "安装中"
            is WorkstationBootstrapUiState.Ready -> "已就绪"
            is WorkstationBootstrapUiState.Failed -> "异常"
        }
        val agentShortTag = when (val a = state.agentState) {
            is AgentRunState.Planning -> " · 规划中"
            is AgentRunState.AwaitingPlanApproval -> " · 待批计划"
            is AgentRunState.Running -> " · ${a.round}/${a.maxRounds}轮"
            is AgentRunState.WaitingL2Approval -> " · 待L2"
            is AgentRunState.PendingFinalReview -> " · 待验收"
            is AgentRunState.HaltedByEmergencyStop -> " · 已急停"
            is AgentRunState.Failed -> " · 异常"
            else -> if (state.lastError != null) " · 有提示" else ""
        }
        compactBootstrapText.text = "环境:$bootstrapShort$agentShortTag"
        headerToggleButton.text = if (state.headerDetailsExpanded) "收起 ▴" else "展开详情 ▾"
        headerDetailsPanel.visibility = if (state.headerDetailsExpanded) View.VISIBLE else View.GONE

        val bootstrapSummary = when (val b = state.bootstrapState) {
            is WorkstationBootstrapUiState.NotInstalled -> "Bootstrap 未安装"
            is WorkstationBootstrapUiState.Installing -> b.detail
            is WorkstationBootstrapUiState.Ready -> "Bootstrap 就绪 (${b.meta.filesExtracted} 文件)"
            is WorkstationBootstrapUiState.Failed -> "Bootstrap 失败"
        }
        val agentSummary = when (val a = state.agentState) {
            is AgentRunState.Idle -> "Agent 空闲"
            is AgentRunState.Planning -> "正在生成项目计划"
            is AgentRunState.AwaitingPlanApproval -> "计划待批准 (${a.plan.todos.size} 步)"
            is AgentRunState.Running -> "Agent 第 ${a.round}/${a.maxRounds} 轮 · ${a.activeToolName}"
            is AgentRunState.WaitingL2Approval -> "等待 L2 审批"
            is AgentRunState.PendingFinalReview -> "待审查验收 (${a.diffs.size} 文件)"
            is AgentRunState.Completed -> "任务已完结"
            is AgentRunState.HaltedByEmergencyStop -> "已急停熔断"
            is AgentRunState.Failed -> "任务中止"
        }
        val shellSummary = when (val t = state.terminalState) {
            is TerminalRunState.Idle -> "Shell 空闲"
            is TerminalRunState.Running -> t.shellLabel
            is TerminalRunState.Exited -> "Shell 退出(${t.code ?: t.signal ?: 0})"
            is TerminalRunState.HaltedByEmergencyStop -> "Shell 已急停"
        }

        statusLineText.text = "$bootstrapSummary · $agentSummary · $shellSummary"
        workspaceLineText.text = if (state.workspacePath.isNotBlank()) {
            "工作区: ${state.workspacePath} · ${state.cols}x${state.rows}"
        } else {
            "网格: ${state.cols}x${state.rows}"
        }

        val isInstalling = state.bootstrapState is WorkstationBootstrapUiState.Installing
        importButton.isEnabled = !isInstalling
        startShellButton.isEnabled = !isInstalling
        styleActionButton(importButton, Role.SECONDARY_ACTION)
        styleActionButton(startShellButton, Role.PRIMARY_ACTION)

        val compatibilityHint = when (val b = state.bootstrapState) {
            is WorkstationBootstrapUiState.NotInstalled -> b.compatibilityHint
            is WorkstationBootstrapUiState.Ready -> b.compatibilityHint
            is WorkstationBootstrapUiState.Failed -> b.compatibilityHint
            is WorkstationBootstrapUiState.Installing -> null
        }
        val bannerMessage = state.lastError ?: compatibilityHint
        if (bannerMessage.isNullOrBlank()) {
            hintOrErrorText.visibility = View.GONE
        } else {
            hintOrErrorText.visibility = View.VISIBLE
            hintOrErrorText.text = bannerMessage
            hintOrErrorText.setTextColor(
                if (state.lastError != null) palette.inkDanger else palette.textSecondary,
            )
        }

        notificationBanner.visibility =
            if (state.notificationState == NotificationPermissionState.ENABLED) View.GONE else View.VISIBLE

        // Terminal monitor vs manual raw passthrough mode
        terminalCanvas.setRawInputEnabled(state.rawTerminalInputEnabled)
        terminalCanvas.applyExternalFontSizeSp(state.fontSizeSp)
        val hasHardwareKeyboard =
            activity.resources.configuration.keyboard == Configuration.KEYBOARD_QWERTY
        if (state.rawTerminalInputEnabled) {
            monitorQuickBar.visibility = View.GONE
            extraKeysWrapper.visibility = if (hasHardwareKeyboard) View.GONE else View.VISIBLE
        } else {
            monitorQuickBar.visibility = View.VISIBLE
            extraKeysWrapper.visibility = View.GONE
        }

        // Handset drawer state
        drawerHeaderButton?.text = if (state.terminalDrawerExpanded) {
            "终端监控屏（点击收起） ▴"
        } else {
            "终端监控屏（点击展开） ▾"
        }
        drawerBody?.visibility = if (state.terminalDrawerExpanded) View.VISIBLE else View.GONE

        // DeX right pane tab switch
        if (isDexWide) {
            val showTerminal = state.dexRightTab == DexRightTab.TERMINAL
            dexTerminalContainer?.visibility = if (showTerminal) View.VISIBLE else View.GONE
            dexDiffScroll?.visibility = if (showTerminal) View.GONE else View.VISIBLE
            dexTerminalTabBtn?.let { styleTabToggle(it, active = showTerminal) }
            dexDiffTabBtn?.let { styleTabToggle(it, active = !showTerminal) }
            renderDexDiffPane(state)
        }

        // Dual-mode native input bar
        val aiActive = state.inputMode == WorkstationInputMode.AI
        styleModeChip(aiModeBtn, active = aiActive)
        styleModeChip(shellModeBtn, active = !aiActive)
        nativeInputEdit.hint = if (aiActive) {
            "输入自然语言开发任务（AI 后台自动读/改/测）"
        } else {
            "输入 Shell 命令（自动补回车写入 PTY）"
        }
        val agentBusy = state.agentState is AgentRunState.Planning ||
            state.agentState is AgentRunState.AwaitingPlanApproval ||
            state.agentState is AgentRunState.Running ||
            state.agentState is AgentRunState.WaitingL2Approval
        sendInputBtn.isEnabled = if (aiActive) !agentBusy else true
        sendInputBtn.text = if (aiActive) (if (agentBusy) "运行中" else "派发") else "发送"
        styleActionButton(sendInputBtn, Role.PRIMARY_ACTION)

        if (nativeInputEdit.text.toString() != state.inputDraft) {
            restoringInput = true
            try {
                nativeInputEdit.setText(state.inputDraft)
                nativeInputEdit.setSelection(state.inputDraft.length)
            } finally {
                restoringInput = false
            }
        }

        shellHistoryScroll.visibility =
            if (!aiActive && state.recentShellCommands.isNotEmpty()) View.VISIBLE else View.GONE
        if (lastRenderedHistory != state.recentShellCommands) {
            lastRenderedHistory = state.recentShellCommands
            rebuildShellHistoryChips(state.recentShellCommands)
        }

        val pendingCount = state.pendingSkillProposals.size
        skillPanelToggleButton.text = if (pendingCount > 0) "技能($pendingCount)" else "技能库"
        skillPanelContainer.visibility = if (state.skillPanelExpanded) View.VISIBLE else View.GONE
        if (state.skillPanelExpanded) {
            renderSkillGovernancePanel(state)
        }

        if (lastRenderedChatItems != state.chatItems) {
            lastRenderedChatItems = state.chatItems
            rebuildChatFeed(state.chatItems)
        }
    }

    fun setActive(active: Boolean) {
        if (::terminalCanvas.isInitialized) {
            terminalCanvas.setTabActive(active)
        }
    }

    fun release() {
        if (::terminalCanvas.isInitialized) {
            terminalCanvas.release()
        }
    }

    private fun buildTopControlBar(): LinearLayout {
        val topCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
        }
        topCardView = topCard

        // Single-line compact header strip with right-edge breathing room to avoid floating capsule overlap.
        val compactRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val rightReserve = if (isDexWide) 0 else dp(56)
            setPadding(0, 0, rightReserve, 0)
        }
        modeBadgeText = TextView(activity).apply {
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            isSingleLine = true
            setTextColor(palette.ink(MarsSemantic.NEUTRAL))
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        compactBootstrapText = TextView(activity).apply {
            textSize = 11.5f
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(palette.textPrimary)
            setPadding(dp(6), 0, dp(6), 0)
        }
        headerToggleButton = Button(activity).apply {
            text = "展开详情 ▾"
            isAllCaps = false
            textSize = 11f
            maxLines = 1
            isSingleLine = true
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { onToggleHeaderDetails() }
        }
        trackedButtons += headerToggleButton to Role.SECONDARY_ACTION
        styleActionButton(headerToggleButton, Role.SECONDARY_ACTION)
        compactRow.addView(modeBadgeText)
        compactRow.addView(
            compactBootstrapText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        compactRow.addView(
            headerToggleButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        topCard.addView(compactRow)

        headerDetailsPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, dp(2))
        }
        statusLineText = TextView(activity).apply {
            textSize = 11f
            setTextColor(palette.textPrimary)
            setTextIsSelectable(true)
        }
        headerDetailsPanel.addView(statusLineText)

        workspaceLineText = TextView(activity).apply {
            textSize = 10.5f
            setTextColor(palette.textSecondary)
            setPadding(0, dp(2), 0, 0)
            setTextIsSelectable(true)
        }
        headerDetailsPanel.addView(workspaceLineText)

        hintOrErrorText = TextView(activity).apply {
            textSize = 11f
            setPadding(0, dp(2), 0, 0)
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        headerDetailsPanel.addView(hintOrErrorText)

        val buttonRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        importButton = compactButton("导入Zip", Role.SECONDARY_ACTION, track = true) {
            onPickBootstrapZip()
        }
        startShellButton = compactButton("重连Shell", Role.PRIMARY_ACTION, track = true) {
            val (cols, rows) = terminalCanvas.currentViewportGridSize()
            onStartOrRestartShell(cols, rows)
        }
        skillPanelToggleButton = compactButton("技能库", Role.SECONDARY_ACTION, track = true) {
            onToggleSkillPanel()
        }
        val stopButton = compactButton("急停", Role.DANGER_ACTION, track = true) {
            onEmergencyStop()
        }
        buttonRow.addView(importButton, weightedButtonParams(dp(4)))
        buttonRow.addView(startShellButton, weightedButtonParams(dp(4)))
        buttonRow.addView(skillPanelToggleButton, weightedButtonParams(dp(4)))
        buttonRow.addView(stopButton, weightedButtonParams(0))
        headerDetailsPanel.addView(buttonRow)

        skillPanelContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = roundedRect(palette.surfaceElevated, dp(6).toFloat(), palette.borderSubtle)
        }
        headerDetailsPanel.addView(
            skillPanelContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )
        topCard.addView(headerDetailsPanel)
        return topCard
    }

    private fun buildNotificationBanner(): LinearLayout {
        val banner = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundedRect(
                palette.badgeContainer(MarsSemantic.WARNING), dp(8).toFloat(), palette.accentWarning,
            )
            visibility = View.GONE
        }
        val bannerText = TextView(activity).apply {
            text = "系统通知未开启，后台工作站保活、L2 审批提醒与完工通知将受限"
            textSize = 11.5f
            setTextColor(palette.inkWarning)
        }
        notificationBannerText = bannerText
        val openNotifBtn = compactButton("去开启", Role.PRIMARY_ACTION, track = true) {
            onOpenNotificationSettings()
        }
        banner.addView(bannerText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        banner.addView(
            openNotifBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(8) },
        )
        return banner
    }

    private fun buildAgentConversationAndInputColumn(): LinearLayout {
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        col.addView(
            buildChatScrollView(),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        col.addView(
            buildNativeDualModeInputBar(),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )
        return col
    }

    private fun buildChatScrollView(): ScrollView {
        chatFeedContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        chatScrollView = ScrollView(activity).apply {
            background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
            addView(
                chatFeedContainer,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        return chatScrollView
    }

    private fun buildTerminalMonitorPane(): LinearLayout {
        val pane = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(palette.surfaceInput, dp(8).toFloat(), palette.borderSubtle)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        terminalPaneView = pane
        terminalCanvas = MarsTerminalCanvasView(
            context = activity,
            modifierState = modifierState,
            dirtyVersionProvider = dirtyVersionProvider,
            snapshotProvider = snapshotProvider,
            onInputBytes = onSendInput,
            onResizeDebounced = onResize,
            onModifiersChanged = ::renderModifiers,
            onFontSizeChanged = onFontSizeChanged,
            onVisibilityToggled = onViewportVisibilityChanged,
        ).apply {
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        pane.addView(
            terminalCanvas,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        // Monitor-mode compact emergency strip (default when rawInputEnabled = false)
        monitorQuickBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(palette.bgSurfaceAlt)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        monitorQuickBar.addView(extraKeyButton("Ctrl+C") {
            onSendInput(TerminalKeyEncoder.encodeChar('c', ctrl = true))
        })
        monitorQuickBar.addView(extraKeyButton("y") {
            onSendInput(TerminalKeyEncoder.encodeText("y\n"))
        })
        monitorQuickBar.addView(extraKeyButton("n") {
            onSendInput(TerminalKeyEncoder.encodeText("n\n"))
        })
        monitorQuickBar.addView(extraKeyButton("Enter") {
            onSendInput(TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.ENTER))
        })
        rawToggleMonitorBtn = extraKeyButton("手动直通") {
            onToggleRawTerminalInput()
        }
        monitorQuickBar.addView(rawToggleMonitorBtn)
        pane.addView(
            monitorQuickBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        // Full raw extra keys bar (shown only when raw passthrough is explicitly enabled)
        extraKeysWrapper = buildFullExtraKeysBar().apply { visibility = View.GONE }
        pane.addView(
            extraKeysWrapper,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        return pane
    }

    private fun buildCollapsibleDrawer(terminalPane: LinearLayout): LinearLayout {
        val wrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val header = Button(activity).apply {
            text = "终端监控屏（点击展开） ▾"
            isAllCaps = false
            textSize = 11.5f
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onToggleTerminalDrawer() }
        }
        drawerHeaderButton = header
        trackedButtons += header to Role.SECONDARY_ACTION
        styleActionButton(header, Role.SECONDARY_ACTION)
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(
                terminalPane,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(220)),
            )
        }
        drawerBody = body
        wrapper.addView(
            header,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        wrapper.addView(
            body,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) },
        )
        return wrapper
    }

    private fun buildDexRightPane(terminalPane: LinearLayout): LinearLayout {
        val right = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val tabBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(4))
        }
        val termBtn = compactButton("60fps 终端监控", Role.PILL_ACTION, track = true) {
            onDexRightTabChanged(DexRightTab.TERMINAL)
        }
        val diffBtn = compactButton("红绿 Diff / 快照检视", Role.PILL_ACTION, track = true) {
            onDexRightTabChanged(DexRightTab.DIFF)
        }
        dexTerminalTabBtn = termBtn
        dexDiffTabBtn = diffBtn
        tabBar.addView(termBtn, weightedButtonParams(dp(4)))
        tabBar.addView(diffBtn, weightedButtonParams(0))
        right.addView(
            tabBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        dexTerminalContainer = terminalPane
        right.addView(
            terminalPane,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        val diffContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        dexDiffContainer = diffContent
        val diffScroll = ScrollView(activity).apply {
            visibility = View.GONE
            background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
            addView(
                diffContent,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        dexDiffScroll = diffScroll
        right.addView(
            diffScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        return right
    }

    private fun buildNativeDualModeInputBar(): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
        }
        dualInputBox = box

        val modeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        aiModeBtn = compactButton("AI 模式", Role.PILL_ACTION, track = true) {
            onInputModeChanged(WorkstationInputMode.AI)
        }
        shellModeBtn = compactButton("Shell 模式", Role.PILL_ACTION, track = true) {
            onInputModeChanged(WorkstationInputMode.SHELL)
        }
        modeRow.addView(
            aiModeBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) },
        )
        modeRow.addView(
            shellModeBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        box.addView(modeRow)

        shellHistoryRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        shellHistoryScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            setPadding(0, 0, 0, dp(4))
            addView(shellHistoryRow)
        }
        box.addView(shellHistoryScroll)

        val inputRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        nativeInputEdit = EditText(activity).apply {
            hint = "输入自然语言开发任务（AI 后台自动读/改/测）"
            textSize = 13f
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            maxLines = 4
            minLines = 1
            isFocusable = true
            isFocusableInTouchMode = true
            isLongClickable = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = MarsLegacyPanelStyler.inputBackground(activity, palette)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (!restoringInput) {
                        onInputDraftChanged(s?.toString().orEmpty())
                    }
                }
            })
        }
        sendInputBtn = compactButton("派发", Role.PRIMARY_ACTION, track = true) {
            val text = nativeInputEdit.text?.toString().orEmpty()
            if (text.isNotBlank()) {
                onSubmitDualModeInput(text)
            }
        }.apply {
            minWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        }
        inputRow.addView(
            nativeInputEdit,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) },
        )
        inputRow.addView(
            sendInputBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        box.addView(inputRow)
        return box
    }

    private fun buildFullExtraKeysBar(): LinearLayout {
        val wrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(palette.bgSurfaceAlt)
        }
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        fun addSpecialKey(label: String, key: TerminalSpecialKey) {
            bar.addView(extraKeyButton(label) {
                val bytes = modifierState.consumeForSpecialKey(key)
                if (bytes.isNotEmpty()) onSendInput(bytes)
                renderModifiers(modifierState.snapshot())
            })
        }

        fun addCharKey(label: String, ch: Char) {
            bar.addView(extraKeyButton(label) {
                val bytes = modifierState.consumeForChar(ch)
                if (bytes.isNotEmpty()) onSendInput(bytes)
                renderModifiers(modifierState.snapshot())
            })
        }

        addSpecialKey("ESC", TerminalSpecialKey.ESC)
        addSpecialKey("TAB", TerminalSpecialKey.TAB)

        ctrlKeyButton = extraKeyButton("CTRL") {
            renderModifiers(modifierState.toggleCtrl())
        }
        bar.addView(ctrlKeyButton)

        altKeyButton = extraKeyButton("ALT") {
            renderModifiers(modifierState.toggleAlt())
        }
        bar.addView(altKeyButton)

        addSpecialKey("↑", TerminalSpecialKey.UP)
        addSpecialKey("↓", TerminalSpecialKey.DOWN)
        addSpecialKey("←", TerminalSpecialKey.LEFT)
        addSpecialKey("→", TerminalSpecialKey.RIGHT)
        addCharKey("|", '|')
        addCharKey("-", '-')
        addCharKey("/", '/')
        bar.addView(extraKeyButton("退出直通") {
            onToggleRawTerminalInput()
        })

        val scroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(bar)
        }
        wrapper.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        return wrapper
    }

    private fun rebuildShellHistoryChips(commands: List<String>) {
        shellHistoryRow.removeAllViews()
        for (cmd in commands) {
            val chip = Button(activity).apply {
                text = cmd.take(28)
                isAllCaps = false
                textSize = 11f
                maxLines = 1
                isSingleLine = true
                typeface = Typeface.MONOSPACE
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(8), dp(4), dp(8), dp(4))
                styleActionButton(this, Role.PILL_ACTION)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(4) }
                setOnClickListener { onReuseShellCommand(cmd) }
            }
            shellHistoryRow.addView(chip)
        }
    }

    private fun rebuildChatFeed(items: List<WorkstationChatItem>) {
        chatFeedContainer.removeAllViews()
        if (items.isEmpty()) {
            chatFeedContainer.addView(
                TextView(activity).apply {
                    text = "工作站 Agent 就绪：默认处于 AI 模式，直接输入自然语言开发指令即可后台自动探索、修代码、跑单测，并在关键改动处推送红绿 Diff 审查或 L2 审批卡。"
                    textSize = 12f
                    setTextColor(palette.textSecondary)
                    setTextIsSelectable(true)
                    setPadding(dp(8), dp(10), dp(8), dp(10))
                },
            )
            return
        }

        for (item in items) {
            val card = when (item) {
                is WorkstationChatItem.UserPrompt -> buildUserCard(item)
                is WorkstationChatItem.AssistantNote -> buildAssistantCard(item)
                is WorkstationChatItem.ReadOnlyGroupCard -> buildReadOnlyGroupCard(item)
                is WorkstationChatItem.ActionEventCard -> buildActionEventCard(item)
                is WorkstationChatItem.TaintAlertCard -> buildTaintAlertCard(item)
                is WorkstationChatItem.L2ApprovalCard -> buildL2ApprovalCard(item)
                is WorkstationChatItem.FinalDiffReviewCard -> buildFinalDiffReviewCard(item)
                is WorkstationChatItem.PlanCard -> buildAssistantCard(
                    WorkstationChatItem.AssistantNote(
                        id = item.id,
                        text = buildString {
                            append("📋 ${item.plan.title} [${item.phase.label}]\n")
                            append("目录: ${item.plan.projectDir}\n")
                            item.plan.todos.forEach { todo ->
                                append("${todo.status.icon} ${todo.id}. ${todo.title}\n")
                            }
                        }.trim(),
                        timestampMs = System.currentTimeMillis(),
                    ),
                )
            }
            chatFeedContainer.addView(
                card,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) },
            )
        }
        chatScrollView.post { chatScrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun buildUserCard(item: WorkstationChatItem.UserPrompt): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundedRect(
                palette.badgeContainer(MarsSemantic.ACCENT), dp(8).toFloat(), palette.accentPrimary,
            )
        }
        card.addView(
            buildCardHeaderRow(
                title = "你",
                titleColor = palette.inkPrimary,
                onCopy = { copyToClipboard("workstation_user", item.text) },
            ),
        )
        card.addView(
            TextView(activity).apply {
                text = item.text
                textSize = 12.5f
                setTextColor(palette.textPrimary)
                setTextIsSelectable(true)
                setPadding(0, dp(2), 0, 0)
            },
        )
        return card
    }

    private fun buildAssistantCard(item: WorkstationChatItem.AssistantNote): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
        }
        card.addView(
            buildCardHeaderRow(
                title = "Abel",
                titleColor = palette.textPrimary,
                onCopy = { copyToClipboard("workstation_assistant", item.text) },
            ),
        )
        card.addView(
            TextView(activity).apply {
                text = item.text
                textSize = 12.5f
                setTextColor(palette.textPrimary)
                setTextIsSelectable(true)
                setPadding(0, dp(2), 0, 0)
            },
        )
        return card
    }

    private fun buildReadOnlyGroupCard(item: WorkstationChatItem.ReadOnlyGroupCard): View {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
        }
        val arrow = if (item.expanded) "▴" else "▾"
        val copyPayload = item.entries.joinToString("\n") {
            "• ${it.toolName} (${it.target}) → ${it.resultSummary}"
        }
        val headerRow = buildCardHeaderRow(
            title = "L0 只读探查 · 已合并 ${item.entries.size} 次调用 $arrow",
            titleColor = palette.textPrimary,
            onTitleClick = { onToggleReadOnlyGroup(item.id) },
            onCopy = { copyToClipboard("workstation_readonly", copyPayload) },
        )
        container.addView(headerRow)
        if (item.expanded) {
            for (entry in item.entries) {
                container.addView(
                    TextView(activity).apply {
                        text = "• ${entry.toolName} (${entry.target}) → ${entry.resultSummary}"
                        textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setTextColor(palette.textSecondary)
                        setTextIsSelectable(true)
                        setPadding(dp(4), dp(2), 0, 0)
                    },
                )
            }
        }
        return container
    }

    private fun buildActionEventCard(item: WorkstationChatItem.ActionEventCard): View {
        val semantic = when {
            !item.success -> MarsSemantic.DANGER
            item.tier == WorkstationRiskTier.L2_HUMAN_APPROVAL -> MarsSemantic.WARNING
            else -> MarsSemantic.SUCCESS
        }
        val fullText = "[${item.tier.name}] ${item.toolName} · ${item.summary}"
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = roundedRect(
                palette.badgeContainer(semantic), dp(6).toFloat(), palette.accent(semantic),
            )
        }
        card.addView(
            buildCardHeaderRow(
                title = "[${item.tier.name}] ${item.toolName}",
                titleColor = palette.ink(semantic),
                onCopy = { copyToClipboard("workstation_tool_event", fullText) },
            ),
        )
        card.addView(
            TextView(activity).apply {
                text = item.summary
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(palette.textPrimary)
                setTextIsSelectable(true)
                setPadding(0, dp(2), 0, 0)
            },
        )
        return card
    }

    private fun buildTaintAlertCard(item: WorkstationChatItem.TaintAlertCard): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = roundedRect(
                palette.badgeContainer(MarsSemantic.DANGER), dp(8).toFloat(), palette.accentDanger,
            )
        }
        card.addView(
            buildCardHeaderRow(
                title = "安全告警",
                titleColor = palette.inkDanger,
                onCopy = { copyToClipboard("workstation_taint_alert", item.detail) },
            ),
        )
        card.addView(
            TextView(activity).apply {
                text = item.detail
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.inkDanger)
                setTextIsSelectable(true)
                setPadding(0, dp(2), 0, 0)
            },
        )
        return card
    }

    private fun buildL2ApprovalCard(item: WorkstationChatItem.L2ApprovalCard): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = roundedRect(
                palette.badgeContainer(MarsSemantic.WARNING), dp(8).toFloat(), palette.accentWarning,
            )
        }
        val pending = item.pending
        val title = if (pending.ticket.taintEscalated) {
            "L2 高危审批（Gate1 污染锁升）"
        } else {
            "L2 高危审批请求"
        }
        card.addView(
            buildCardHeaderRow(
                title = title,
                titleColor = palette.inkWarning,
                onCopy = { copyToClipboard("workstation_l2_command", pending.targetDisplay) },
            ),
        )
        card.addView(
            TextView(activity).apply {
                text = "工具: ${pending.call.toolName}\n原因: ${pending.ticket.detail}"
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(palette.textPrimary)
                setTextIsSelectable(true)
                setPadding(0, dp(4), 0, dp(4))
            },
        )
        // Bounded scrollable monospace audit box exposing the complete untruncated L2 command.
        val commandScroll = MaxHeightScrollView(activity, dp(L2_COMMAND_MAX_HEIGHT_DP)).apply {
            background = roundedRect(palette.surfaceInput, dp(6).toFloat(), palette.borderSubtle)
            isVerticalScrollBarEnabled = true
            addView(
                TextView(activity).apply {
                    text = pending.targetDisplay
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(palette.textPrimary)
                    setTextIsSelectable(true)
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        card.addView(
            commandScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) },
        )
        if (item.resolution != null) {
            card.addView(
                TextView(activity).apply {
                    text = "审批结果：${item.resolution}"
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(palette.inkWarning)
                    setTextIsSelectable(true)
                },
            )
        } else {
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(
                compactButton("批准继续", Role.PRIMARY_ACTION) {
                    onApproveL2(pending.ticket.approvalId)
                },
                weightedButtonParams(dp(6)),
            )
            row.addView(
                compactButton("拒绝", Role.DANGER_ACTION) {
                    onRejectL2(pending.ticket.approvalId)
                },
                weightedButtonParams(0),
            )
            card.addView(row)
        }
        return card
    }

    private fun buildFinalDiffReviewCard(item: WorkstationChatItem.FinalDiffReviewCard): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = roundedRect(palette.surfaceElevated, dp(8).toFloat(), palette.borderSubtle)
        }
        card.addView(
            buildCardHeaderRow(
                title = "任务完成 · 待审查验收（改动 ${item.diffs.size} 个文件）",
                titleColor = palette.textPrimary,
                onCopy = { copyToClipboard("workstation_diff_review", formatReviewForClipboard(item)) },
            ),
        )
        card.addView(
            TextView(activity).apply {
                text = buildString {
                    append(item.summary)
                    if (!item.verificationNote.isNullOrBlank()) {
                        append("\n验证: ").append(item.verificationNote)
                    }
                }
                textSize = 11.5f
                setTextColor(palette.textPrimary)
                setTextIsSelectable(true)
                setPadding(0, dp(4), 0, dp(6))
            },
        )

        // Inline red/green line-level diff preview
        appendDiffBlocks(card, item.diffs, maxLinesPerFile = 24)

        when (item.status) {
            ReviewDecisionStatus.PENDING -> {
                val actions = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(6), 0, 0)
                }
                actions.addView(
                    compactButton("确认保留", Role.PRIMARY_ACTION) {
                        onConfirmFinalReview(item.runId)
                    },
                    weightedButtonParams(dp(6)),
                )
                actions.addView(
                    compactButton("一键回滚", Role.DANGER_ACTION) {
                        onRollbackFinalReview(item.runId)
                    },
                    weightedButtonParams(0),
                )
                card.addView(actions)
            }
            ReviewDecisionStatus.CONFIRMED -> {
                card.addView(
                    TextView(activity).apply {
                        text = "已确认保留变更（本地前置快照已清理）"
                        textSize = 11.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(palette.inkSuccess)
                        setTextIsSelectable(true)
                        setPadding(0, dp(4), 0, 0)
                    },
                )
            }
            ReviewDecisionStatus.ROLLED_BACK -> {
                card.addView(
                    TextView(activity).apply {
                        text = "已一键完整回滚，工作区已恢复任务前原样"
                        textSize = 11.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(palette.inkWarning)
                        setTextIsSelectable(true)
                        setPadding(0, dp(4), 0, 0)
                    },
                )
            }
        }
        return card
    }

    private fun renderDexDiffPane(state: WorkstationUiState) {
        val container = dexDiffContainer ?: return
        val latestReview = state.chatItems.lastOrNull { it is WorkstationChatItem.FinalDiffReviewCard }
            as? WorkstationChatItem.FinalDiffReviewCard
        val key = latestReview?.let { "${it.runId}:${it.status}:${it.diffs.size}" } ?: "empty"
        if (key == lastRenderedDiffKey) return
        lastRenderedDiffKey = key

        container.removeAllViews()
        if (latestReview == null || latestReview.diffs.isEmpty()) {
            container.addView(
                TextView(activity).apply {
                    text = "暂无待审查的代码变更快照。\n当后台 Agent 完成 L1 补丁后，此处将常驻展示完整红绿行级 Diff 供对照验收。"
                    textSize = 12f
                    setTextColor(palette.textSecondary)
                    setTextIsSelectable(true)
                },
            )
            return
        }
        container.addView(
            buildCardHeaderRow(
                title = "Run ${latestReview.runId} · ${latestReview.diffs.size} 文件变更",
                titleColor = palette.textPrimary,
                onCopy = { copyToClipboard("workstation_dex_diff", formatReviewForClipboard(latestReview)) },
            ).apply { setPadding(0, 0, 0, dp(6)) },
        )
        appendDiffBlocks(container, latestReview.diffs, maxLinesPerFile = 80)
    }

    private fun appendDiffBlocks(
        parent: LinearLayout,
        diffs: List<FileDiffSummary>,
        maxLinesPerFile: Int,
    ) {
        for (diff in diffs) {
            val fileBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6), dp(4), dp(6), dp(4))
                background = roundedRect(palette.surfaceElevated, dp(6).toFloat(), palette.borderSubtle)
            }
            val newBadge = if (diff.isNewFile) " [新建]" else ""
            fileBox.addView(
                TextView(activity).apply {
                    text = "${diff.relativePath}$newBadge (+${diff.addedLines} / -${diff.removedLines})"
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setTextColor(palette.textPrimary)
                    setTextIsSelectable(true)
                    setPadding(0, 0, 0, dp(2))
                },
            )
            val linesToShow = diff.previewLines.take(maxLinesPerFile)
            for (line in linesToShow) {
                val prefix: String
                val fg: Int
                val bg: Int?
                when (line.kind) {
                    DiffLineKind.ADDED -> {
                        prefix = "+"
                        fg = palette.inkSuccess
                        bg = palette.badgeContainer(MarsSemantic.SUCCESS)
                    }
                    DiffLineKind.REMOVED -> {
                        prefix = "-"
                        fg = palette.inkDanger
                        bg = palette.badgeContainer(MarsSemantic.DANGER)
                    }
                    DiffLineKind.CONTEXT -> {
                        prefix = " "
                        fg = palette.textSecondary
                        bg = null
                    }
                }
                fileBox.addView(
                    TextView(activity).apply {
                        text = "$prefix ${line.text}"
                        textSize = 10.5f
                        typeface = Typeface.MONOSPACE
                        setTextColor(fg)
                        when (line.kind) {
                            DiffLineKind.ADDED -> MarsLegacyPanelStyler.mark(this, Role.SUCCESS_TEXT)
                            DiffLineKind.REMOVED -> MarsLegacyPanelStyler.mark(this, Role.DANGER_TEXT)
                            DiffLineKind.CONTEXT -> Unit
                        }
                        setTextIsSelectable(true)
                        if (bg != null) setBackgroundColor(bg)
                        setPadding(dp(4), dp(1), dp(4), dp(1))
                    },
                )
            }
            parent.addView(
                fileBox,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(4) },
            )
        }
    }

    private fun buildCardHeaderRow(
        title: String,
        titleColor: Int,
        onTitleClick: (() -> Unit)? = null,
        onCopy: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(activity).apply {
            text = title
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(titleColor)
            if (onTitleClick != null) {
                setOnClickListener { onTitleClick() }
            }
        }
        row.addView(
            titleView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            },
        )
        row.addView(copyChipButton(onCopy))
        return row
    }

    private fun copyChipButton(onCopy: () -> Unit): Button = Button(activity).apply {
        text = "复制"
        isAllCaps = false
        textSize = 10.5f
        maxLines = 1
        isSingleLine = true
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(6), dp(2), dp(6), dp(2))
        styleActionButton(this, Role.SECONDARY_ACTION)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        setOnClickListener { onCopy() }
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(activity, "已复制", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatReviewForClipboard(item: WorkstationChatItem.FinalDiffReviewCard): String =
        buildString {
            append(item.summary)
            if (!item.verificationNote.isNullOrBlank()) {
                append("\n验证: ").append(item.verificationNote)
            }
            for (diff in item.diffs) {
                append("\n\n=== ").append(diff.relativePath)
                    .append(" (+").append(diff.addedLines).append("/-").append(diff.removedLines).append(") ===\n")
                if (diff.unifiedText.isNotBlank()) {
                    append(diff.unifiedText)
                } else {
                    for (line in diff.previewLines) {
                        val prefix = when (line.kind) {
                            DiffLineKind.ADDED -> "+"
                            DiffLineKind.REMOVED -> "-"
                            DiffLineKind.CONTEXT -> " "
                        }
                        append(prefix).append(' ').append(line.text).append('\n')
                    }
                }
            }
        }

    private fun renderSkillGovernancePanel(state: WorkstationUiState) {
        val key = buildString {
            append(state.skillStatusNote.orEmpty()).append('|')
            state.pendingSkillProposals.forEach { append(it.proposalId).append(':').append(it.status).append(';') }
            append('|')
            state.managedSkills.forEach {
                append(it.skillId).append(':').append(it.governance.version)
                    .append(':').append(it.governance.lifecycle)
                    .append(':').append(it.governance.pinned)
                    .append(':').append(it.governance.locked).append(';')
            }
        }
        if (key == lastRenderedSkillKey) return
        lastRenderedSkillKey = key

        skillPanelContainer.removeAllViews()
        state.skillStatusNote?.takeIf { it.isNotBlank() }?.let { note ->
            skillPanelContainer.addView(
                TextView(activity).apply {
                    text = note
                    textSize = 11f
                    setTextColor(palette.textSecondary)
                    setTextIsSelectable(true)
                    setPadding(0, 0, 0, dp(4))
                },
            )
        }

        if (state.pendingSkillProposals.isNotEmpty()) {
            skillPanelContainer.addView(
                TextView(activity).apply {
                    text = "待审技能提案 (${state.pendingSkillProposals.size})"
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(palette.textPrimary)
                    setPadding(0, 0, 0, dp(4))
                },
            )
            for (proposal in state.pendingSkillProposals) {
                skillPanelContainer.addView(buildSkillProposalRow(proposal))
            }
        }

        skillPanelContainer.addView(
            TextView(activity).apply {
                text = "宿主托管技能 (${state.managedSkills.size})"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.textPrimary)
                setPadding(0, dp(4), 0, dp(4))
            },
        )
        if (state.managedSkills.isEmpty()) {
            skillPanelContainer.addView(
                TextView(activity).apply {
                    text = "暂无已落盘技能（干净任务累计或人工纠偏将自动生成待审提案）"
                    textSize = 11f
                    setTextColor(palette.textSecondary)
                    setTextIsSelectable(true)
                },
            )
        } else {
            for (skill in state.managedSkills) {
                val versions = state.skillVersionCounts[skill.skillId] ?: 1
                skillPanelContainer.addView(buildManagedSkillRow(skill, versions))
            }
        }
    }

    private fun buildSkillProposalRow(proposal: SkillProposal): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = roundedRect(palette.surfaceElevated, dp(6).toFloat(), palette.borderSubtle)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) }
        }
        box.addView(
            TextView(activity).apply {
                text = "[${proposal.kind.name}] ${proposal.targetSkillId} · ${proposal.proposedSpec.tier0.summary}"
                textSize = 11f
                setTextColor(palette.textPrimary)
                setTextIsSelectable(true)
            },
        )
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        actions.addView(
            compactButton("采纳", Role.PRIMARY_ACTION) {
                onApproveSkillProposal(proposal.proposalId)
            },
            weightedButtonParams(dp(4)),
        )
        actions.addView(
            compactButton("拒绝", Role.DANGER_ACTION) {
                onRejectSkillProposal(proposal.proposalId)
            },
            weightedButtonParams(0),
        )
        box.addView(actions)
        return box
    }

    private fun buildManagedSkillRow(skill: SkillSpec, versionCount: Int): LinearLayout {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = roundedRect(palette.surfaceElevated, dp(6).toFloat(), palette.borderSubtle)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) }
        }
        val badges = buildList {
            add("v${skill.governance.version}/$versionCount")
            add(skill.governance.lifecycle.name)
            if (skill.governance.pinned) add("PIN")
            if (skill.governance.locked) add("LOCK")
        }.joinToString(" · ")
        box.addView(
            TextView(activity).apply {
                text = "${skill.skillId} [$badges]"
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(palette.textPrimary)
                setTextIsSelectable(true)
            },
        )
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        val pinLabel = if (skill.governance.pinned) "取消置顶" else "置顶"
        val lockLabel = if (skill.governance.locked) "解锁" else "锁定"
        val rollbackLabel = if (skill.governance.lifecycle == SkillLifecycle.ARCHIVED) "恢复" else "回滚"
        actions.addView(
            compactButton(pinLabel, Role.SECONDARY_ACTION) {
                onToggleSkillPinned(skill.skillId)
            },
            weightedButtonParams(dp(4)),
        )
        actions.addView(
            compactButton(lockLabel, Role.SECONDARY_ACTION) {
                onToggleSkillLocked(skill.skillId)
            },
            weightedButtonParams(dp(4)),
        )
        actions.addView(
            compactButton(rollbackLabel, Role.SECONDARY_ACTION) {
                onRollbackOrRestoreSkill(skill.skillId)
            },
            weightedButtonParams(0),
        )
        box.addView(actions)
        return box
    }

    private fun renderModifiers(snapshot: ModifierSnapshot) {
        if (!::ctrlKeyButton.isInitialized || !::altKeyButton.isInitialized) return
        styleExtraKey(ctrlKeyButton, armed = snapshot.ctrlArmed)
        styleExtraKey(altKeyButton, armed = snapshot.altArmed)
    }

    private fun extraKeyButton(label: String, onClick: () -> Unit): Button = Button(activity).apply {
        text = label
        isAllCaps = false
        textSize = 11.5f
        maxLines = 1
        isSingleLine = true
        typeface = Typeface.MONOSPACE
        minWidth = dp(36)
        minimumWidth = dp(36)
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(8), dp(6), dp(8), dp(6))
        trackedButtons += this to Role.PILL_ACTION
        styleExtraKey(this, armed = false)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { rightMargin = dp(4) }
        setOnClickListener { onClick() }
    }

    private fun styleExtraKey(button: Button, armed: Boolean) {
        button.isSelected = armed
        styleActionButton(button, Role.PILL_ACTION)
    }

    private fun styleModeChip(button: Button, active: Boolean) {
        button.isSelected = active
        styleActionButton(button, Role.PILL_ACTION)
    }

    private fun styleTabToggle(button: Button, active: Boolean) {
        button.isSelected = active
        styleActionButton(button, Role.PILL_ACTION)
    }

    private fun styleActionButton(button: Button, role: Role) {
        val fill: Int
        val stroke: Int
        val ink: Int
        if (!button.isEnabled) {
            fill = palette.disabledFill
            stroke = palette.disabledBorder
            ink = palette.disabledText
        } else if (role == Role.DANGER_ACTION) {
            fill = palette.badgeContainer(MarsSemantic.DANGER)
            stroke = palette.accentDanger
            ink = palette.inkDanger
        } else if (role == Role.PRIMARY_ACTION && button.isSelected) {
            fill = palette.accentPrimary
            stroke = palette.accentPrimary
            ink = palette.onFill
        } else if (role == Role.PILL_ACTION && button.isSelected) {
            fill = palette.accentPrimary
            stroke = palette.accentPrimary
            ink = palette.onFill
        } else if (role == Role.PRIMARY_ACTION) {
            fill = palette.primaryActionFill
            stroke = palette.borderSubtle
            ink = palette.textPrimary
        } else {
            fill = palette.surfaceContainer
            stroke = palette.borderSubtle
            ink = palette.textPrimary
        }
        val radius = if (role == Role.PILL_ACTION) 24 else 12
        button.alpha = 1f
        button.backgroundTintList = null
        button.background = MarsLegacyPanelStyler.ripple(
            palette, MarsLegacyPanelStyler.rounded(activity, fill, stroke, radius),
        )
        button.setTextColor(ink)
    }

    private fun compactButton(
        label: String,
        role: Role,
        track: Boolean = false,
        onClick: () -> Unit,
    ): Button = Button(activity).apply {
        text = label
        isAllCaps = false
        textSize = 11.5f
        maxLines = 1
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        minWidth = 0
        minimumWidth = 0
        minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        styleActionButton(this, role)
        if (track) trackedButtons += this to role
        setOnClickListener { onClick() }
    }

    private fun weightedButtonParams(rightMarginPx: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            0,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            1f,
        ).apply { rightMargin = rightMarginPx }

    private fun roundedRect(fill: Int, radiusPx: Float, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fill)
            if (stroke != null) {
                setStroke(dp(1), stroke)
            }
        }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int,
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val clampedHeightSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, clampedHeightSpec)
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    if (canScrollVertically(1) || canScrollVertically(-1)) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    companion object {
        const val DEX_WIDE_THRESHOLD_DP: Int = 720
        private const val L2_COMMAND_MAX_HEIGHT_DP: Int = 160
    }
}
