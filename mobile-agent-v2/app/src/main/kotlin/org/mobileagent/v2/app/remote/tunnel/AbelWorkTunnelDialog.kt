package org.mobileagent.v2.app.remote.tunnel

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.MarsDrawables

/** Solid matte dialog for pairing and managing direct-linked Abel Work computers. */
internal class AbelWorkTunnelDialog(
    private val activity: Activity,
    private val controller: AbelWorkTunnelController,
    private val palette: MarsPalette,
    private val developerMode: Boolean,
    private val onScanRequested: () -> Unit = {},
    private val onDismissed: () -> Unit = {},
    private val backendIntegration: AbelHostBackendIntegration = AbelHostBackendIntegration(),
    private val initialAgentState: AbelChatHostAgentCardState? = null,
    private val supportedAgentBackendsOverride: List<AbelHostAgentBackend>? = null,
) {
    private enum class AbelWorkHubTab { CODING, TASKS }

    private var dialog: AlertDialog? = null
    private lateinit var statusCard: LinearLayout
    private lateinit var statusHeadlineText: TextView
    private lateinit var feedbackText: TextView
    private lateinit var backendNoticeText: TextView
    private lateinit var dismissPendingNoticeButton: TextView
    private lateinit var estopButton: TextView
    private lateinit var desktopEyeButton: TextView
    private lateinit var desktopEyeHintText: TextView
    private lateinit var hostsCard: LinearLayout
    private lateinit var hostsContainer: LinearLayout
    private lateinit var pairingCard: LinearLayout
    private lateinit var ticketInput: EditText
    private lateinit var deviceNameInput: EditText
    private lateinit var pairButton: TextView
    private lateinit var scanButton: TextView
    private lateinit var manualPairToggle: TextView
    private lateinit var manualPairBody: LinearLayout
    private lateinit var bottomGuideText: TextView
    private var manualPairExpanded = false
    private lateinit var backendHubCard: LinearLayout
    private lateinit var backendHubToggle: TextView
    private lateinit var backendHubBody: LinearLayout
    private lateinit var backendCommandBox: TextView
    private lateinit var backendSummaryText: TextView
    private lateinit var backendCopyFeedbackText: TextView
    private lateinit var backendCopyButton: TextView
    private var backendHubExpanded = false
    private var backendSelection = AbelBackendSelection()
    private lateinit var workHubCard: LinearLayout
    private lateinit var hubCodingTabButton: TextView
    private lateinit var hubTasksTabButton: TextView
    private lateinit var jobsSection: LinearLayout
    private lateinit var jobsPendingContainer: LinearLayout
    private lateinit var jobsBannerText: TextView
    private lateinit var jobsContainer: LinearLayout
    private lateinit var jobsEmptyText: TextView
    private lateinit var jobsRefreshButton: TextView
    private var jobsRefreshRequestedForSession: Boolean = false
    private lateinit var agentSection: LinearLayout
    private var activeHubTab: AbelWorkHubTab = AbelWorkHubTab.CODING
    private val agentBackendButtons = mutableMapOf<AbelHostAgentBackend, TextView>()
    private lateinit var agentBackendRow: LinearLayout
    private lateinit var agentActionsRow: LinearLayout
    private var supportedAgentBackends: List<AbelHostAgentBackend> = emptyList()
    private lateinit var agentPromptInput: EditText
    private lateinit var agentStartButton: TextView
    private lateinit var agentStatusBox: LinearLayout
    private lateinit var agentStatusTitleText: TextView
    private lateinit var agentStatusStatePill: TextView
    private lateinit var agentStatusMetaText: TextView
    private lateinit var agentStatusUsageText: TextView
    private lateinit var agentStatusEventsText: TextView
    private lateinit var agentFeedbackText: TextView
    private lateinit var agentRefreshButton: TextView
    private lateinit var agentCancelButton: TextView
    private var selectedAgentBackend: AbelHostAgentBackend = AbelHostAgentBackend.ABEL
    private var currentAgentSnapshot: AbelHostAgentRunSnapshot? = null
    private var agentFeedbackMessage: String? = null
    private var agentFeedbackIsError: Boolean = false
    private var agentRequestInFlight: Boolean = false
    private var localFeedback: String? = null
    private val stateListener: (AbelWorkTunnelUiState) -> Unit = { state -> render(state) }
    private val jobStateListener: (AbelHostJobUiState) -> Unit = { state -> renderJobs(state) }

    fun dismiss() {
        dialog?.dismiss()
    }

    fun show(): AlertDialog {
        val content = column().apply {
            setPadding(activity.dp(18), activity.dp(6), activity.dp(18), activity.dp(6))
        }
        statusCard = buildStatusCard()
        content.addView(statusCard, spaced(8))
        workHubCard = buildWorkHubCard()
        content.addView(workHubCard, spaced(8))
        hostsCard = buildHostsCard()
        content.addView(hostsCard, spaced(8))
        pairingCard = buildPairingCard()
        content.addView(pairingCard, spaced(8))
        backendHubCard = buildBackendHubCard()
        content.addView(backendHubCard, spaced(8))
        bottomGuideText = label(AbelWorkTunnelCopy.PAIRING_GUIDE, 12f, Role.HINT)
        content.addView(
            bottomGuideText,
            spaced(8),
        )

        val scroll = ScrollView(activity).apply { addView(content) }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle(AbelWorkTunnelCopy.DIALOG_TITLE)
            .setView(scroll)
            .setNegativeButton(AbelWorkTunnelCopy.CLOSE_ACTION, null)
        val created = MarsLegacyPanelStyler.showDialog(builder, palette)
        dialog = created
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) created.dismiss()
        }
        lifecycle?.addObserver(observer)
        created.setOnDismissListener {
            lifecycle?.removeObserver(observer)
            controller.removeListener(stateListener)
            controller.hostJobUiController.removeListener(jobStateListener)
            ticketInput.text.clear()
            if (::agentPromptInput.isInitialized) agentPromptInput.text.clear()
            agentRequestInFlight = false
            agentFeedbackMessage = null
            agentFeedbackIsError = false
            localFeedback = null
            dialog = null
            onDismissed()
        }
        controller.addListener(stateListener)
        controller.hostJobUiController.addListener(jobStateListener)
        applyStaticCardSurfaces()
        initialAgentState?.let { seed ->
            activeHubTab = AbelWorkHubTab.CODING
            selectedAgentBackend = seed.proposal.backend
            currentAgentSnapshot = seed.snapshot
            if (seed.status == HostAgentCardStatus.PROPOSED && ::agentPromptInput.isInitialized) {
                agentPromptInput.setText(seed.proposal.prompt)
            }
        }
        render(controller.state)
        renderJobs(controller.hostJobUiController.state)
        renderAgentCard()
        renderHubTabs(controller.hostJobUiController.state)
        renderBackendHubCard()
        refreshSupportedAgentBackends()
        controller.refresh()
        return created
    }

    private fun buildStatusCard(): LinearLayout = column().apply {
        setPadding(activity.dp(14), activity.dp(12), activity.dp(14), activity.dp(12))
        statusHeadlineText = label(AbelWorkTunnelCopy.UNPAIRED_SUMMARY, 15f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
        }
        addView(statusHeadlineText)
        feedbackText = label("", 13f, Role.SECONDARY_TEXT).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(feedbackText, spaced(4))
        backendNoticeText = label("", 12f, Role.HINT).apply {
            visibility = View.GONE
        }
        addView(backendNoticeText, spaced(4))
        dismissPendingNoticeButton = actionButton(
            AbelWorkTunnelCopy.PENDING_NOTICE_DISMISS_ACTION,
            Role.SECONDARY_ACTION,
        ) {
            localFeedback = null
            controller.dismissPendingStoreNotice()
        }.apply {
            visibility = View.GONE
        }
        addView(dismissPendingNoticeButton, spaced(8))
        estopButton = actionButton(AbelWorkTunnelCopy.ESTOP_ACTION, Role.DANGER_ACTION) {
            localFeedback = null
            showEstopConfirm()
        }.apply {
            visibility = View.GONE
        }
        addView(estopButton, spaced(8))
        desktopEyeButton = actionButton("看电脑屏幕（只读）", Role.SECONDARY_ACTION) {
            val hostId = currentActiveHostId()
            if (hostId == null) {
                localFeedback = AbelDesktopEyeCopy.NO_HOST_HINT
                render(controller.state)
            } else {
                AbelDesktopEyeDialog(
                    activity = activity,
                    controller = controller.desktopEyeController,
                    hostNodeId = hostId,
                    palette = palette,
                ).show()
            }
        }
        addView(desktopEyeButton, spaced(8))
        desktopEyeHintText = label("", 12f, Role.HINT).apply { visibility = View.GONE }
        addView(desktopEyeHintText, spaced(4))
    }

    private fun currentActiveHostId(): String? =
        controller.state.activeHost?.hostNodeId
            ?: controller.state.pairedHosts.firstOrNull { !it.revoked }?.hostNodeId

    private fun buildHostsCard(): LinearLayout = column().apply {
        setPadding(activity.dp(14), activity.dp(10), activity.dp(14), activity.dp(12))
        addView(
            label(AbelWorkTunnelCopy.PAIRED_SECTION_TITLE, 13f, Role.PRIMARY_TEXT).apply {
                typeface = Typeface.DEFAULT_BOLD
            },
        )
        hostsContainer = column()
        addView(hostsContainer, spaced(4))
        visibility = View.GONE
    }

    private fun buildWorkHubCard(): LinearLayout = column().apply {
        setPadding(activity.dp(14), activity.dp(12), activity.dp(14), activity.dp(12))
        val tabRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hubCodingTabButton = actionButton("写代码", Role.SECONDARY_ACTION) {
            activeHubTab = AbelWorkHubTab.CODING
            renderHubTabs(controller.hostJobUiController.state)
        }
        hubTasksTabButton = actionButton("电脑任务", Role.SECONDARY_ACTION) {
            activeHubTab = AbelWorkHubTab.TASKS
            renderHubTabs(controller.hostJobUiController.state)
        }.apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
        }
        tabRow.addView(hubCodingTabButton, LinearLayout.LayoutParams(0, -2, 1f))
        tabRow.addView(
            hubTasksTabButton,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
        )
        addView(tabRow)
        agentSection = buildAgentSection()
        addView(agentSection, spaced(12))
        jobsSection = buildJobsSection()
        addView(jobsSection, spaced(12))
        visibility = View.GONE
    }

    private fun renderHubTabs(jobState: AbelHostJobUiState) {
        if (!::workHubCard.isInitialized || !::hubCodingTabButton.isInitialized || !::hubTasksTabButton.isInitialized) return
        val hosts = controller.state.pairedHosts.filter { !it.revoked }
        val paired = hosts.isNotEmpty()
        workHubCard.visibility = if (paired) View.VISIBLE else View.GONE
        if (!paired) return

        val codingActive = activeHubTab == AbelWorkHubTab.CODING
        val activeJobs = jobState.jobs.count { !it.isTerminal }
        hubTasksTabButton.text = if (activeJobs > 0) "电脑任务 ($activeJobs)" else "电脑任务"

        applyMatteSegmentStyle(hubCodingTabButton, codingActive, true)
        applyMatteSegmentStyle(hubTasksTabButton, !codingActive, true)

        agentSection.visibility = if (codingActive) View.VISIBLE else View.GONE
        jobsSection.visibility = if (!codingActive) View.VISIBLE else View.GONE
    }

    private fun buildJobsSection(): LinearLayout = column().apply {
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = label(AbelHostJobCopy.SECTION_TITLE, 13f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        jobsRefreshButton = actionButton(AbelHostJobCopy.REFRESH_ACTION, Role.SECONDARY_ACTION) {
            controller.hostJobUiController.refreshJobs()
        }
        header.addView(
            jobsRefreshButton,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8) },
        )
        addView(header)
        jobsPendingContainer = column().apply { visibility = View.GONE }
        addView(jobsPendingContainer, spaced(6))
        jobsBannerText = label("", 12f, Role.SECONDARY_TEXT).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(jobsBannerText, spaced(4))
        jobsContainer = column()
        addView(jobsContainer, spaced(6))
        jobsEmptyText = label(AbelHostJobCopy.EMPTY_TEXT, 12f, Role.HINT).apply {
            visibility = View.GONE
            setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10))
        }
        addView(jobsEmptyText, spaced(6))
        visibility = View.GONE
    }

    private fun buildPendingCard(
        pending: PendingHostJobStart,
        jobState: AbelHostJobUiState,
    ): LinearLayout {
        val reconciling = jobState.isReconcilingPending
        val title = label(AbelHostJobCopy.jobTitle(pending.label), 14f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
        }
        val message = label(AbelHostJobCopy.PENDING_MESSAGE, 13f, Role.SECONDARY_TEXT)
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val check = actionButton(
            if (reconciling) AbelHostJobCopy.CHECKING_PENDING_ACTION else AbelHostJobCopy.CHECK_PENDING_ACTION,
            Role.PRIMARY_ACTION,
        ) {
            controller.hostJobUiController.reconcilePendingStart()
        }.apply { isEnabled = !reconciling }
        val ignore = actionButton(AbelHostJobCopy.IGNORE_ACTION, Role.SECONDARY_ACTION) {
            controller.hostJobUiController.dismissPendingStart()
        }.apply { isEnabled = !reconciling }
        actions.addView(check, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(
            ignore,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
        )
        val card = column().apply {
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            addView(title)
            addView(message, spaced(4))
            addView(actions, spaced(8))
        }
        MarsLegacyPanelStyler.apply(card, palette)
        card.background = MarsLegacyPanelStyler.rounded(
            activity,
            palette.surfaceContainer,
            palette.borderSubtle,
            10,
        )
        return card
    }

    private fun buildJobRow(
        item: HostJobCardItem,
        jobState: AbelHostJobUiState,
        nowMs: Long,
    ): LinearLayout {
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = label(AbelHostJobCopy.jobTitle(item.label), 14f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
        }
        headerRow.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        val pill = TextView(activity).apply {
            text = AbelHostJobCopy.stateLabel(item.state)
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 1
            setPaddingRelative(activity.dp(10), activity.dp(4), activity.dp(10), activity.dp(4))
        }
        headerRow.addView(
            pill,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8) },
        )
        val subtitle = label(
            AbelHostJobCopy.cardSubtitle(item.state, item.startedAtMs, item.exitCode, nowMs),
            12f,
            Role.SECONDARY_TEXT,
        )
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val viewLog = actionButton(AbelHostJobCopy.VIEW_LOG_ACTION, Role.SECONDARY_ACTION) {
            AbelHostJobLogDialog(
                activity = activity,
                controller = controller.hostJobUiController,
                jobId = item.jobId,
                palette = palette,
            ).show()
        }
        actions.addView(viewLog, LinearLayout.LayoutParams(0, -2, 1f))
        val stopping = item.jobId in jobState.cancelingJobIds || item.state == AbelJobState.CANCELING
        if (!item.isTerminal) {
            val stop = actionButton(
                if (stopping) AbelHostJobCopy.STOPPING_ACTION else AbelHostJobCopy.STOP_ACTION,
                Role.DANGER_ACTION,
            ) {
                controller.hostJobUiController.cancelJob(item.jobId)
            }.apply {
                isEnabled = !stopping && item.jobId !in jobState.cancelingJobIds
            }
            actions.addView(
                stop,
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
            )
        }
        val row = column().apply {
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            addView(headerRow)
            addView(subtitle, spaced(4))
            addView(actions, spaced(8))
        }
        MarsLegacyPanelStyler.apply(row, palette)
        row.background = MarsLegacyPanelStyler.rounded(
            activity,
            palette.surfaceContainer,
            palette.borderSubtle,
            10,
        )
        val semantic = jobStateSemantic(item.state)
        pill.background = MarsLegacyPanelStyler.rounded(
            activity,
            palette.badgeContainer(semantic),
            palette.borderSubtle,
            24,
        )
        pill.setTextColor(palette.ink(semantic))
        return row
    }

    private fun renderJobs(jobState: AbelHostJobUiState) {
        if (dialog == null || activity.isDestroyed || activity.isFinishing) return
        if (!::workHubCard.isInitialized || !::jobsSection.isInitialized || !::jobsContainer.isInitialized ||
            !::jobsPendingContainer.isInitialized
        ) {
            return
        }
        val hosts = controller.state.pairedHosts.filter { !it.revoked }
        val paired = hosts.isNotEmpty()
        if (!paired) {
            workHubCard.visibility = View.GONE
            jobsRefreshRequestedForSession = false
            return
        }
        renderHubTabs(jobState)
        jobsRefreshButton.isEnabled = !jobState.isSyncingJobs
        jobsPendingContainer.removeAllViews()
        val pending = jobState.pendingStart
        if (pending != null) {
            jobsPendingContainer.visibility = View.VISIBLE
            jobsPendingContainer.addView(buildPendingCard(pending, jobState))
        } else {
            jobsPendingContainer.visibility = View.GONE
        }
        val banner = jobState.bannerMessage.orEmpty()
        val showBanner = banner.isNotBlank() &&
            (pending == null || banner != AbelHostJobCopy.PENDING_MESSAGE)
        jobsBannerText.text = banner
        jobsBannerText.visibility = if (showBanner) View.VISIBLE else View.GONE
        if (showBanner) {
            jobsBannerText.setTextColor(if (jobState.bannerIsError) palette.inkDanger else palette.inkSuccess)
        }
        jobsContainer.removeAllViews()
        val now = System.currentTimeMillis()
        val cards = jobState.jobs.take(5)
        cards.forEach { item ->
            jobsContainer.addView(buildJobRow(item, jobState, now), spaced(6))
        }
        if (cards.isEmpty()) {
            jobsEmptyText.visibility = View.VISIBLE
            jobsEmptyText.background = MarsLegacyPanelStyler.rounded(
                activity,
                palette.surfaceContainer,
                palette.borderSubtle,
                10,
            )
            jobsEmptyText.setTextColor(palette.textHint)
        } else {
            jobsEmptyText.visibility = View.GONE
        }
        if (!jobsRefreshRequestedForSession) {
            jobsRefreshRequestedForSession = true
            controller.hostJobUiController.refreshJobs()
        }
    }

    private fun buildPairingCard(): LinearLayout = column().apply {
        setPadding(activity.dp(14), activity.dp(10), activity.dp(14), activity.dp(12))
        addView(
            label(AbelWorkTunnelCopy.PAIRING_SECTION_TITLE, 13f, Role.PRIMARY_TEXT).apply {
                typeface = Typeface.DEFAULT_BOLD
            },
        )
        scanButton = actionButton("扫码连接电脑", Role.PRIMARY_ACTION) {
            localFeedback = null
            onScanRequested()
        }
        addView(scanButton, spaced(8))
        addView(
            label("1. 在电脑终端运行 abel-hostd up\n2. 点击上方按钮扫码配对", 13f, Role.SECONDARY_TEXT),
            spaced(4),
        )

        manualPairToggle = TextView(activity).apply {
            textSize = 14f
            minHeight = activity.dp(48)
            setPaddingRelative(activity.dp(14), activity.dp(6), activity.dp(14), activity.dp(6))
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            MarsLegacyPanelStyler.mark(this, Role.SECONDARY_ACTION)
            setOnClickListener { toggleManualPairSection() }
        }
        addView(manualPairToggle, spaced(8))
        updateManualPairHeader()

        manualPairBody = column().apply {
            visibility = View.GONE
        }
        addView(manualPairBody, spaced(4))

        ticketInput = EditText(activity).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(false)
            minLines = 4
            maxLines = 6
            minHeight = activity.dp(96)
            textSize = MarsType.BODY_SP
            gravity = Gravity.TOP or Gravity.START
            hint = AbelWorkTunnelCopy.TICKET_HINT
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
        val ticketId = ticketInput.id
        manualPairBody.addView(
            label(AbelWorkTunnelCopy.TICKET_LABEL, 13f, Role.SECONDARY_TEXT).apply { labelFor = ticketId },
            spaced(10),
        )
        manualPairBody.addView(ticketInput, spaced(4))
        deviceNameInput = EditText(activity).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            minHeight = activity.dp(48)
            hint = controller.defaultDeviceLabel
            setText(controller.defaultDeviceLabel)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
        val deviceId = deviceNameInput.id
        manualPairBody.addView(
            label(AbelWorkTunnelCopy.DEVICE_LABEL, 13f, Role.SECONDARY_TEXT).apply { labelFor = deviceId },
            spaced(10),
        )
        manualPairBody.addView(deviceNameInput, spaced(4))
        pairButton = actionButton(AbelWorkTunnelCopy.PAIR_ACTION, Role.SECONDARY_ACTION) {
            val rawTicket = ticketInput.text.toString()
            val deviceLabel = deviceNameInput.text.toString()
            ticketInput.text.clear()
            localFeedback = null
            controller.pairWithTicketJson(rawTicket, deviceLabel)
        }
        manualPairBody.addView(pairButton, spaced(10))
    }

    private fun toggleManualPairSection() {
        manualPairExpanded = !manualPairExpanded
        manualPairBody.visibility = if (manualPairExpanded) View.VISIBLE else View.GONE
        updateManualPairHeader()
    }

    private fun updateManualPairHeader() {
        val arrow = if (manualPairExpanded) "▾" else "▸"
        manualPairToggle.text = "手动粘贴配对码  $arrow"
        manualPairToggle.contentDescription = "手动粘贴配对码，${if (manualPairExpanded) "已展开" else "已收起"}"
    }

    private fun buildBackendHubCard(): LinearLayout = column().apply {
        setPadding(activity.dp(14), activity.dp(8), activity.dp(14), activity.dp(10))
        backendHubToggle = TextView(activity).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            minHeight = activity.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
            setOnClickListener {
                backendHubExpanded = !backendHubExpanded
                backendHubBody.visibility = if (backendHubExpanded) View.VISIBLE else View.GONE
                updateBackendHubHeader()
            }
        }
        addView(backendHubToggle)
        updateBackendHubHeader()

        backendHubBody = column().apply {
            visibility = View.GONE
        }
        addView(backendHubBody, spaced(6))

        backendHubBody.addView(
            label("按需选择电脑端要启动的后台模块（核心直连必选）：", 12f, Role.SECONDARY_TEXT),
        )
        backendHubBody.addView(
            CheckBox(activity).apply {
                text = "${AbelBackendModule.CORE.titleZh}（必选）"
                isChecked = true
                isEnabled = false
                minHeight = activity.dp(48)
                MarsLegacyPanelStyler.mark(this, Role.SECONDARY_TEXT)
            },
            spaced(4),
        )
        val ragCheck = CheckBox(activity).apply {
            text = "${AbelBackendModule.LOCAL_RAG.titleZh} · ${AbelBackendModule.LOCAL_RAG.summaryZh}"
            isChecked = backendSelection.enableRag
            minHeight = activity.dp(48)
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
            setOnCheckedChangeListener { _, checked ->
                backendSelection = backendSelection.copy(enableRag = checked)
                renderBackendHubCard()
            }
        }
        backendHubBody.addView(ragCheck)
        val opsCheck = CheckBox(activity).apply {
            text = "${AbelBackendModule.MARS_OPS.titleZh} · ${AbelBackendModule.MARS_OPS.summaryZh}"
            isChecked = backendSelection.enableOps
            minHeight = activity.dp(48)
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
            setOnCheckedChangeListener { _, checked ->
                backendSelection = backendSelection.copy(enableOps = checked)
                renderBackendHubCard()
            }
        }
        backendHubBody.addView(opsCheck)

        backendSummaryText = label("", 12f, Role.HINT).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
        }
        backendHubBody.addView(backendSummaryText, spaced(4))

        backendCommandBox = TextView(activity).apply {
            textSize = 12f
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
            setTextIsSelectable(true)
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
        }
        backendHubBody.addView(backendCommandBox, spaced(6))

        backendCopyButton = actionButton(AbelBackendDeployCatalog.DEPLOY_COPY_ACTION, Role.SECONDARY_ACTION) {
            copyDeployCommand()
        }
        backendHubBody.addView(backendCopyButton, spaced(8))

        backendCopyFeedbackText = label("", 12f, Role.SUCCESS_TEXT).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        backendHubBody.addView(backendCopyFeedbackText, spaced(4))

        if (backendIntegration.hasOptionalBackends) {
            val divider = View(activity).apply {
                setBackgroundColor(palette.borderSubtle)
            }
            backendHubBody.addView(divider, LinearLayout.LayoutParams(-1, activity.dp(1)).apply {
                topMargin = activity.dp(12)
                bottomMargin = activity.dp(10)
            })
            backendIntegration.onOpenMarsOpsConfig?.let { openOps ->
                backendHubBody.addView(
                    label(AbelBackendDeployCatalog.MARS_OPS_TITLE, 13f, Role.PRIMARY_TEXT).apply {
                        typeface = Typeface.DEFAULT_BOLD
                    },
                )
                val opsSummary = backendIntegration.marsOpsSummary.ifBlank { "未配置（按需开启）" }
                backendHubBody.addView(
                    label(opsSummary, 12f, Role.SECONDARY_TEXT).apply { fontFeatureSettings = MarsType.TABULAR_NUMS },
                    spaced(2),
                )
                backendHubBody.addView(
                    actionButton(AbelBackendDeployCatalog.MARS_OPS_CONFIG_ACTION, Role.SECONDARY_ACTION) {
                        dismiss()
                        openOps()
                    },
                    spaced(6),
                )
            }
            backendIntegration.onOpenAuditedNodeConfig?.let { openNode ->
                backendHubBody.addView(
                    label(AbelBackendDeployCatalog.AUDITED_HOST_TITLE, 13f, Role.PRIMARY_TEXT).apply {
                        typeface = Typeface.DEFAULT_BOLD
                    },
                    spaced(12),
                )
                backendHubBody.addView(
                    label(AbelBackendDeployCatalog.AUDITED_HOST_HINT, 12f, Role.HINT),
                    spaced(2),
                )
                if (backendIntegration.auditedNodeSummary.isNotBlank()) {
                    backendHubBody.addView(
                        label(backendIntegration.auditedNodeSummary, 12f, Role.SECONDARY_TEXT),
                        spaced(2),
                    )
                }
                backendHubBody.addView(
                    actionButton(AbelBackendDeployCatalog.AUDITED_HOST_CONFIG_ACTION, Role.SECONDARY_ACTION) {
                        dismiss()
                        openNode()
                    },
                    spaced(6),
                )
            }
        }
    }

    private fun updateBackendHubHeader() {
        val arrow = if (backendHubExpanded) "▾" else "▸"
        backendHubToggle.text = "${AbelBackendDeployCatalog.SECTION_TITLE_COLLAPSED}  $arrow"
        backendHubToggle.contentDescription =
            "${AbelBackendDeployCatalog.SECTION_TITLE_COLLAPSED}，${if (backendHubExpanded) "已展开" else "已收起"}"
    }

    private fun renderBackendHubCard() {
        if (!::backendCommandBox.isInitialized || !::backendSummaryText.isInitialized) return
        backendSummaryText.text = backendSelection.summaryBadge()
        backendCommandBox.text = "${backendSelection.deployCommand()}\n${backendSelection.hostdPlanCommand()}"
        backendCommandBox.background = MarsLegacyPanelStyler.rounded(
            activity,
            palette.surfaceInput,
            palette.borderSubtle,
            MarsShape.TABLE_RADIUS_DP,
        )
        backendCommandBox.setTextColor(palette.textPrimary)
    }

    private fun copyDeployCommand() {
        val command = backendSelection.deployCommand()
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("abel-deploy-command", command))
        if (::backendCopyFeedbackText.isInitialized) {
            backendCopyFeedbackText.text = AbelBackendDeployCatalog.DEPLOY_COPIED_HINT
            backendCopyFeedbackText.visibility = View.VISIBLE
        }
    }

    internal fun onQrScanResult(rawTicket: String?) {
        if (dialog == null || activity.isDestroyed || activity.isFinishing) return
        if (rawTicket == null) return
        when (val result = AbelQrTicketExtractor.extract(rawTicket)) {
            is AbelQrTicketResult.Success -> {
                localFeedback = null
                ticketInput.setText(result.rawTicket)
                showQrPairConfirm(result)
            }
            AbelQrTicketResult.Invalid -> {
                localFeedback = AbelWorkTunnelCopy.SCAN_INVALID_MESSAGE
                render(controller.state)
            }
        }
    }

    private fun showQrPairConfirm(ticket: AbelQrTicketResult.Success) {
        val message = buildString {
            append(AbelWorkTunnelCopy.SCAN_CONFIRM_HOST_PREFIX)
            append(ticket.hostLabel)
            append('\n')
            append(AbelWorkTunnelCopy.SCAN_CONFIRM_FINGERPRINT_PREFIX)
            append(ticket.fingerprint)
            append('\n')
            append(AbelWorkTunnelCopy.SCAN_CONFIRM_FINGERPRINT_HINT)
        }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle(AbelWorkTunnelCopy.SCAN_CONFIRM_TITLE)
            .setMessage(message)
            .setNegativeButton(AbelWorkTunnelCopy.SCAN_CONFIRM_CANCEL, null)
            .setPositiveButton(AbelWorkTunnelCopy.SCAN_CONFIRM_POSITIVE) { _, _ ->
                val deviceLabel = deviceNameInput.text.toString()
                ticketInput.text.clear()
                localFeedback = null
                controller.pairWithTicketJson(ticket.rawTicket, deviceLabel)
            }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun showEstopConfirm() {
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle(AbelWorkTunnelCopy.ESTOP_CONFIRM_TITLE)
            .setMessage(AbelWorkTunnelCopy.ESTOP_CONFIRM_MESSAGE)
            .setNegativeButton(AbelWorkTunnelCopy.ESTOP_CONFIRM_CANCEL, null)
            .setPositiveButton(AbelWorkTunnelCopy.ESTOP_CONFIRM_POSITIVE) { _, _ ->
                localFeedback = null
                controller.sendEstop()
            }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun buildHostRow(host: PairedHostRecord, state: AbelWorkTunnelUiState, idle: Boolean): LinearLayout {
        val isActive = state.activeHost?.hostNodeId == host.hostNodeId
        val multiHost = state.pairedHosts.count { !it.revoked } > 1
        val titleText = if (multiHost && isActive) {
            "${AbelWorkTunnelCopy.hostTitle(host)} · ${AbelWorkTunnelCopy.ACTIVE_HOST_BADGE}"
        } else {
            AbelWorkTunnelCopy.hostTitle(host)
        }
        val title = label(titleText, 14f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
        }
        val capability = label(
            AbelWorkTunnelCopy.hostCapabilitySummary(host, developerMode),
            12f,
            Role.SECONDARY_TEXT,
        )
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val probe = actionButton(AbelWorkTunnelCopy.PROBE_ACTION, Role.SECONDARY_ACTION) {
            controller.probeActiveHost(host.hostNodeId)
        }.apply {
            isEnabled = idle && state.nativeBackendReady
        }
        val unpairButton = actionButton(AbelWorkTunnelCopy.REVOKE_ACTION, Role.SECONDARY_ACTION) {
            controller.revokeHost(host.hostNodeId)
        }.apply {
            isEnabled = idle
        }
        val setActiveButton = if (multiHost && !isActive) {
            actionButton(AbelWorkTunnelCopy.SET_ACTIVE_ACTION, Role.SECONDARY_ACTION) {
                controller.selectActiveHost(host.hostNodeId)
            }.apply {
                isEnabled = idle
                minWidth = activity.dp(48)
                minimumWidth = activity.dp(48)
                minHeight = activity.dp(48)
                minimumHeight = activity.dp(48)
            }
        } else {
            null
        }
        val actionGap = activity.dp(8)
        actions.addView(probe, LinearLayout.LayoutParams(0, -2, 1f))
        if (setActiveButton != null) {
            actions.addView(
                setActiveButton,
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = actionGap },
            )
        }
        actions.addView(
            unpairButton,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = actionGap },
        )
        val row = column().apply {
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            addView(title)
            addView(capability, spaced(4))
            addView(actions, spaced(8))
        }
        MarsLegacyPanelStyler.apply(row, palette)
        unpairButton.setTextColor(if (unpairButton.isEnabled) palette.inkDanger else palette.disabledText)
        val unpairBg = MarsLegacyPanelStyler.rounded(
            activity,
            if (unpairButton.isEnabled) palette.surfaceContainer else palette.disabledFill,
            if (unpairButton.isEnabled) palette.borderSubtle else palette.disabledBorder,
            12,
        )
        unpairButton.background = if (unpairButton.isEnabled) {
            MarsLegacyPanelStyler.ripple(palette, unpairBg)
        } else {
            unpairBg
        }
        row.background = MarsLegacyPanelStyler.rounded(
            activity,
            palette.surfaceContainer,
            if (multiHost && isActive) palette.accentPrimary else palette.borderSubtle,
            10,
            if (multiHost && isActive) 1.5f else 1f,
        )
        return row
    }

    private fun render(state: AbelWorkTunnelUiState) {
        if (state.busyAction != AbelWorkTunnelBusyAction.IDLE) {
            localFeedback = null
        }
        if (dialog == null || activity.isDestroyed || activity.isFinishing) return
        if (!::statusHeadlineText.isInitialized || !::hostsContainer.isInitialized) return
        val hosts = state.pairedHosts.filter { !it.revoked }
        val headline = AbelWorkTunnelCopy.dialogHeadline(hosts, developerMode)
        statusHeadlineText.text = headline
        val busyText = if (state.busyAction != AbelWorkTunnelBusyAction.IDLE) {
            AbelWorkTunnelCopy.busyMessage(state.busyAction)
        } else {
            ""
        }
        val errorText = state.lastErrorMessage.orEmpty()
        val pendingLocalFeedback = localFeedback
        val feedback = when {
            busyText.isNotBlank() -> busyText
            pendingLocalFeedback != null -> pendingLocalFeedback
            errorText.isNotBlank() -> errorText
            state.lastStatusMessage.isNotBlank() && state.lastStatusMessage != headline -> state.lastStatusMessage
            hosts.isEmpty() -> AbelWorkTunnelCopy.EMPTY_HOST_HINT
            else -> AbelWorkTunnelCopy.hostCapabilitySummary(hosts.first(), developerMode)
        }
        feedbackText.text = feedback
        feedbackText.setTextColor(
            if ((errorText.isNotBlank() || pendingLocalFeedback != null) && busyText.isBlank()) {
                palette.inkDanger
            } else {
                palette.dropdownColors().secondaryLabelText
            },
        )
        val backendNotice = AbelWorkTunnelCopy.nativeBackendNotice(state.nativeBackendReady)
        backendNoticeText.text = backendNotice
        backendNoticeText.visibility = if (backendNotice.isBlank()) View.GONE else View.VISIBLE
        val idle = state.busyAction == AbelWorkTunnelBusyAction.IDLE
        hostsCard.visibility = if (hosts.isEmpty()) View.GONE else View.VISIBLE
        hostsContainer.removeAllViews()
        hosts.forEach { host ->
            hostsContainer.addView(buildHostRow(host, state, idle), spaced(6))
        }
        pairButton.isEnabled = idle && state.nativeBackendReady
        scanButton.isEnabled = idle && state.nativeBackendReady
        val showDismissPendingNotice = state.hasPendingStoreNotice && idle
        dismissPendingNoticeButton.visibility = if (showDismissPendingNotice) View.VISIBLE else View.GONE
        dismissPendingNoticeButton.isEnabled = showDismissPendingNotice
        estopButton.visibility = if (hosts.isEmpty()) View.GONE else View.VISIBLE
        estopButton.isEnabled = idle && state.nativeBackendReady
        val desktopEyeHostId = currentActiveHostId()
        val desktopEyeVisible = hosts.isNotEmpty() && state.nativeBackendReady && desktopEyeHostId != null
        desktopEyeButton.visibility = if (desktopEyeVisible) View.VISIBLE else View.GONE
        desktopEyeButton.isEnabled = desktopEyeVisible && idle
        val desktopEyeHint = when {
            !desktopEyeVisible -> ""
            desktopEyeHostId == null -> AbelDesktopEyeCopy.NO_HOST_HINT
            !state.nativeBackendReady -> AbelDesktopEyeCopy.BACKEND_NOT_READY_HINT
            else -> ""
        }
        desktopEyeHintText.text = desktopEyeHint
        desktopEyeHintText.visibility = if (desktopEyeVisible && desktopEyeHint.isNotBlank()) View.VISIBLE else View.GONE
        bottomGuideText.visibility = if (hosts.isEmpty()) View.GONE else View.VISIBLE
        renderJobs(controller.hostJobUiController.state)
        renderAgentCard()
        renderHubTabs(controller.hostJobUiController.state)
    }

    private fun buildAgentSection(): LinearLayout = column().apply {
        addView(
            label(AbelHostAgentCopy.CARD_TITLE, MarsType.TITLE_SP, Role.PRIMARY_TEXT).apply {
                typeface = Typeface.DEFAULT_BOLD
            },
        )
        addView(
            label(AbelHostAgentCopy.CARD_SUBTITLE, MarsType.CAPTION_SP, Role.SECONDARY_TEXT),
            spaced(4),
        )

        agentBackendRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        AbelHostAgentBackend.entries.forEach { backend ->
            val button = actionButton(backend.label, Role.SECONDARY_ACTION) {
                selectedAgentBackend = backend
                renderAgentCard()
            }
            agentBackendButtons[backend] = button
            agentBackendRow.addView(button, LinearLayout.LayoutParams(0, -2, 1f))
        }
        addView(agentBackendRow, spaced(10))

        agentPromptInput = EditText(activity).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(false)
            minLines = 2
            maxLines = 5
            minHeight = activity.dp(72)
            textSize = MarsType.BODY_SP
            gravity = Gravity.TOP or Gravity.START
            hint = AbelHostAgentCopy.PROMPT_HINT
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
        val promptId = agentPromptInput.id
        addView(
            label(AbelHostAgentCopy.PROMPT_LABEL, MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
                labelFor = promptId
            },
            spaced(10),
        )
        addView(agentPromptInput, spaced(4))

        agentStartButton = actionButton(AbelHostAgentCopy.START_ACTION, Role.PRIMARY_ACTION) {
            onAgentStartClicked()
        }
        addView(agentStartButton, spaced(10))

        agentFeedbackText = label("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(agentFeedbackText, spaced(6))

        agentStatusBox = column().apply {
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
        }
        val statusHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        agentStatusTitleText = label(AbelHostAgentCopy.EMPTY_TEXT, 14f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
        }
        statusHeader.addView(agentStatusTitleText, LinearLayout.LayoutParams(0, -2, 1f))
        agentStatusStatePill = TextView(activity).apply {
            textSize = MarsType.CAPTION_SP
            gravity = Gravity.CENTER
            maxLines = 1
            visibility = View.GONE
            setPaddingRelative(activity.dp(10), activity.dp(4), activity.dp(10), activity.dp(4))
        }
        statusHeader.addView(
            agentStatusStatePill,
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8) },
        )
        agentStatusBox.addView(statusHeader)

        agentStatusMetaText = label("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            visibility = View.GONE
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
        }
        agentStatusBox.addView(agentStatusMetaText, spaced(4))

        agentStatusUsageText = label("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            visibility = View.GONE
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
        }
        agentStatusBox.addView(agentStatusUsageText, spaced(4))

        agentStatusEventsText = label("", MarsType.CAPTION_SP, Role.HINT).apply {
            visibility = View.GONE
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        }
        agentStatusBox.addView(agentStatusEventsText, spaced(6))
        addView(agentStatusBox, spaced(8))

        agentActionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        agentRefreshButton = actionButton(AbelHostAgentCopy.REFRESH_ACTION, Role.SECONDARY_ACTION) {
            onAgentRefreshClicked()
        }
        agentCancelButton = actionButton(AbelHostAgentCopy.CANCEL_ACTION, Role.DANGER_ACTION) {
            onAgentCancelClicked()
        }
        agentActionsRow.addView(agentRefreshButton, LinearLayout.LayoutParams(0, -2, 1f))
        agentActionsRow.addView(
            agentCancelButton,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
        )
        addView(agentActionsRow, spaced(8))
        visibility = View.GONE
    }

    private fun onAgentStartClicked() {
        val rawPrompt = agentPromptInput.text.toString()
        val validatedPrompt = try {
            validateAgentPrompt(rawPrompt)
        } catch (e: AbelTunnelException) {
            agentFeedbackMessage = e.message
            agentFeedbackIsError = true
            renderAgentCard()
            return
        }
        val request = AbelHostAgentRunRequest(
            backend = selectedAgentBackend,
            prompt = validatedPrompt,
        )
        showHostAgentRunConfirm(request)
    }

    private fun showHostAgentRunConfirm(request: AbelHostAgentRunRequest) {
        val promptPreview = sanitizeEventText(request.prompt, 120)
        val message = buildString {
            append("电脑会在隔离目录里开始改代码：\n")
            append("- 使用工具：").append(request.backend.label).append('\n')
            append("- 你的需求：").append(promptPreview)
        }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle(AbelHostAgentCopy.CONFIRM_TITLE)
            .setMessage(message)
            .setNegativeButton(AbelHostAgentCopy.CONFIRM_CANCEL, null)
            .setPositiveButton(AbelHostAgentCopy.CONFIRM_POSITIVE) { _, _ ->
                launchHostAgentRun(request)
            }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun launchHostAgentRun(request: AbelHostAgentRunRequest) {
        if (agentRequestInFlight) return
        agentRequestInFlight = true
        agentFeedbackMessage = AbelHostAgentCopy.STARTING_HINT
        agentFeedbackIsError = false
        renderAgentCard()
        controller.startHostAgentRun(request) { result ->
            if (dialog == null || activity.isDestroyed || activity.isFinishing) return@startHostAgentRun
            agentRequestInFlight = false
            result.onSuccess { snapshot ->
                currentAgentSnapshot = snapshot
                agentFeedbackMessage = "已开始，任务编号 ${snapshot.runId}"
                agentFeedbackIsError = false
                agentPromptInput.text.clear()
            }.onFailure { error ->
                agentFeedbackMessage = agentErrorText(error)
                agentFeedbackIsError = true
            }
            renderAgentCard()
        }
    }

    private fun onAgentRefreshClicked() {
        if (agentRequestInFlight) return
        val existingRunId = currentAgentSnapshot?.runId
        agentRequestInFlight = true
        agentFeedbackMessage = AbelHostAgentCopy.REFRESHING_HINT
        agentFeedbackIsError = false
        renderAgentCard()
        if (existingRunId != null) {
            controller.fetchHostAgentStatus(existingRunId) { result ->
                if (dialog == null || activity.isDestroyed || activity.isFinishing) return@fetchHostAgentStatus
                agentRequestInFlight = false
                result.onSuccess { snapshot ->
                    currentAgentSnapshot = snapshot
                    agentFeedbackMessage = null
                    agentFeedbackIsError = false
                }.onFailure { error ->
                    agentFeedbackMessage = agentErrorText(error)
                    agentFeedbackIsError = true
                }
                renderAgentCard()
            }
        } else {
            controller.listHostAgentRuns { result ->
                if (dialog == null || activity.isDestroyed || activity.isFinishing) return@listHostAgentRuns
                agentRequestInFlight = false
                result.onSuccess { runs ->
                    currentAgentSnapshot = runs.firstOrNull()
                    agentFeedbackMessage = if (runs.isEmpty()) AbelHostAgentCopy.EMPTY_TEXT else null
                    agentFeedbackIsError = false
                }.onFailure { error ->
                    agentFeedbackMessage = agentErrorText(error)
                    agentFeedbackIsError = true
                }
                renderAgentCard()
            }
        }
    }

    private fun onAgentCancelClicked() {
        val runId = currentAgentSnapshot?.runId ?: return
        if (agentRequestInFlight) return
        agentRequestInFlight = true
        agentFeedbackMessage = AbelHostAgentCopy.CANCELLING_HINT
        agentFeedbackIsError = false
        renderAgentCard()
        controller.cancelHostAgentRun(runId) { result ->
            if (dialog == null || activity.isDestroyed || activity.isFinishing) return@cancelHostAgentRun
            agentRequestInFlight = false
            result.onSuccess { snapshot ->
                currentAgentSnapshot = snapshot
                agentFeedbackMessage = "已请求停止：${snapshot.state.labelZh}"
                agentFeedbackIsError = false
            }.onFailure { error ->
                agentFeedbackMessage = agentErrorText(error)
                agentFeedbackIsError = true
            }
            renderAgentCard()
        }
    }

    private fun renderAgentCard() {
        if (dialog == null || activity.isDestroyed || activity.isFinishing) return
        if (!::agentSection.isInitialized || !::workHubCard.isInitialized) return
        val activeHost = controller.state.activeHost
        val showCard = activeHost != null && !activeHost.revoked
        if (!showCard) {
            currentAgentSnapshot = null
            agentSection.visibility = View.GONE
            return
        }
        renderHubTabs(controller.hostJobUiController.state)

        if (::agentBackendRow.isInitialized) {
            agentBackendRow.visibility = if (supportedAgentBackends.size <= 1) View.GONE else View.VISIBLE
        }
        val idle = !agentRequestInFlight
        agentBackendButtons.forEach { (backend, button) ->
            val index = supportedAgentBackends.indexOf(backend)
            button.visibility = if (index >= 0) View.VISIBLE else View.GONE
            (button.layoutParams as LinearLayout.LayoutParams).marginStart = if (index > 0) activity.dp(8) else 0
            applyMatteSegmentStyle(button, selectedAgentBackend == backend, idle)
        }

        val backendReady = controller.state.nativeBackendReady
        agentPromptInput.isEnabled = idle
        agentStartButton.isEnabled = idle && backendReady && selectedAgentBackend in supportedAgentBackends
        agentRefreshButton.isEnabled = idle && backendReady

        val snapshot = currentAgentSnapshot
        val hasTask = snapshot != null
        val activeTask = snapshot != null && !snapshot.state.isTerminal
        agentRefreshButton.visibility = if (hasTask) View.VISIBLE else View.GONE
        agentCancelButton.visibility = if (activeTask) View.VISIBLE else View.GONE
        if (::agentActionsRow.isInitialized) {
            agentActionsRow.visibility = if (hasTask || activeHubTab == AbelWorkHubTab.TASKS) View.VISIBLE else View.GONE
        }
        agentCancelButton.isEnabled = idle && backendReady && activeTask

        val feedback = agentFeedbackMessage?.takeIf { it.isNotBlank() }
            ?: snapshot?.errorMessage?.takeIf { it.isNotBlank() }
        val feedbackErr = agentFeedbackIsError || (agentFeedbackMessage.isNullOrBlank() && !snapshot?.errorMessage.isNullOrBlank())
        agentFeedbackText.text = feedback.orEmpty()
        agentFeedbackText.visibility = if (feedback != null) View.VISIBLE else View.GONE
        if (feedback != null) {
            agentFeedbackText.setTextColor(if (feedbackErr) palette.inkDanger else palette.textSecondary)
        }

        val matte = MarsMatteSurfacePolicy.resolve(palette)
        agentStatusBox.background = MarsLegacyPanelStyler.rounded(
            activity,
            palette.surfaceContainer,
            matte.borderColor,
            MarsShape.TABLE_RADIUS_DP,
            matte.strokeWidthDp,
        )
        if (snapshot == null) {
            agentStatusTitleText.text = AbelHostAgentCopy.EMPTY_TEXT
            agentStatusStatePill.visibility = View.GONE
            agentStatusMetaText.visibility = View.GONE
            agentStatusUsageText.visibility = View.GONE
            agentStatusEventsText.visibility = View.GONE
            return
        }

        agentStatusTitleText.text = snapshot.runId
        val semantic = agentStateSemantic(snapshot.state)
        agentStatusStatePill.text = snapshot.state.labelZh
        agentStatusStatePill.visibility = View.VISIBLE
        agentStatusStatePill.background = MarsLegacyPanelStyler.rounded(
            activity,
            palette.badgeContainer(semantic),
            palette.borderSubtle,
            MarsShape.CHIP_RADIUS_DP,
        )
        agentStatusStatePill.setTextColor(palette.ink(semantic))

        val metaParts = mutableListOf<String>()
        metaParts += "工作分支：${snapshot.branchName.ifBlank { "未建分支" }}"
        snapshot.readback?.let { rb ->
            metaParts += "改动了 ${rb.changedFiles.size} 个文件"
        }
        agentStatusMetaText.text = metaParts.joinToString(" · ")
        agentStatusMetaText.visibility = View.VISIBLE

        val usage = snapshot.usage
        agentStatusUsageText.text =
            "用量：输入 ${usage.inputTokens} / 输出 ${usage.outputTokens} / 缓存读取 ${usage.cacheReadTokens} / 思考 ${usage.reasoningTokens}"
        agentStatusUsageText.visibility = View.VISIBLE

        val tailEvents = snapshot.events.takeLast(3).map { sanitizeEventText(it.summary, 100) }
        if (tailEvents.isEmpty()) {
            agentStatusEventsText.visibility = View.GONE
        } else {
            agentStatusEventsText.text = tailEvents.joinToString("\n") { "• $it" }
            agentStatusEventsText.visibility = View.VISIBLE
        }
    }

    private fun agentStateSemantic(state: AbelHostAgentRunState): MarsSemantic = when (state) {
        AbelHostAgentRunState.QUEUED -> MarsSemantic.NEUTRAL
        AbelHostAgentRunState.RUNNING -> MarsSemantic.ACCENT
        AbelHostAgentRunState.COMPLETED -> MarsSemantic.SUCCESS
        AbelHostAgentRunState.TIMED_OUT,
        AbelHostAgentRunState.CANCELLED -> MarsSemantic.WARNING
        AbelHostAgentRunState.FAILED,
        AbelHostAgentRunState.ESTOP_KILLED -> MarsSemantic.DANGER
    }

    private fun agentErrorText(error: Throwable): String = when (error) {
        is AbelTunnelException -> error.message?.takeIf { it.isNotBlank() }
            ?: agentFriendlyMessage(error.errorCode)
        else -> agentFriendlyMessage(AbelAgentErrors.AGENT_INTERNAL_ERROR)
    }

    private fun applyStaticCardSurfaces() {
        val matte = MarsMatteSurfacePolicy.resolve(palette)
        listOf(statusCard, workHubCard, hostsCard, pairingCard, backendHubCard).forEach { card ->
            card.background = MarsLegacyPanelStyler.rounded(
                activity,
                matte.surfaceColor,
                matte.borderColor,
                MarsShape.CARD_RADIUS_DP,
                matte.strokeWidthDp,
            )
            card.elevation = 0f
        }
    }

    private fun refreshSupportedAgentBackends() {
        val override = supportedAgentBackendsOverride
        if (override != null) {
            applySupportedAgentBackends(override)
            return
        }
        val provider = AbelHostCapabilityBridge.current() ?: return
        Thread {
            val manifest = runCatching { provider.inspectPairedHost()?.manifest }.getOrNull() ?: return@Thread
            val supported = supportedAgentBackendsFromManifest(manifest)
            activity.runOnUiThread {
                if (dialog == null || activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                applySupportedAgentBackends(supported)
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun applySupportedAgentBackends(supported: List<AbelHostAgentBackend>) {
        supportedAgentBackends = supported.distinct()
        if (selectedAgentBackend !in supportedAgentBackends) {
            selectedAgentBackend = supportedAgentBackends.firstOrNull() ?: AbelHostAgentBackend.ABEL
        }
        if (dialog != null && !activity.isDestroyed && !activity.isFinishing) renderAgentCard()
    }

    private fun applyMatteSegmentStyle(button: TextView, selected: Boolean, enabled: Boolean) {
        button.isSelected = selected
        button.isEnabled = enabled
        button.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        button.setTextColor(
            ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(
                    if (selected) palette.textPrimary else palette.textSecondary,
                    palette.disabledText,
                ),
            ),
        )
        button.background = MarsLegacyPanelStyler.ripple(
            palette,
            MarsDrawables.matteCapsule(
                activity,
                if (selected) palette.primaryActionFill else palette.surfaceInput,
                if (selected) palette.accentPrimary else palette.borderSubtle,
                0.85f,
            ),
        )
    }

    private fun label(textValue: String, sp: Float, role: Role): TextView = TextView(activity).apply {
        text = textValue
        textSize = sp
        MarsLegacyPanelStyler.mark(this, role)
    }

    private fun actionButton(textValue: String, role: Role, onClick: () -> Unit): TextView =
        label(textValue, 14f, role).apply {
            gravity = Gravity.CENTER
            minHeight = activity.dp(48)
            setPaddingRelative(activity.dp(12), activity.dp(6), activity.dp(12), activity.dp(6))
            setOnClickListener { onClick() }
        }

    private fun column(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }

    private fun spaced(topDp: Int = 6): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(topDp) }
}

internal fun supportedAgentBackendsFromManifest(manifest: AbelHostManifestSnapshot?): List<AbelHostAgentBackend> {
    if (manifest == null) return emptyList()
    val rpcIds = manifest.rpcs.map { it.toolId }.toSet()
    val agentRunnerMounted = rpcIds.any { it == "agent.run" || it == "agent.list" }
    if (!agentRunnerMounted) return emptyList()
    return manifest.agentBackends?.mapNotNull(AbelHostAgentBackend::fromWire)
        ?: listOf(AbelHostAgentBackend.CLAUDE_CODE, AbelHostAgentBackend.CODEX)
}

internal object AbelDesktopEyeCopy {
    const val NO_HOST_HINT = "看电脑屏幕（只读）：请先配对并连接电脑。"
    const val BACKEND_NOT_READY_HINT = "看电脑屏幕（只读）：远程连接还没准备好。"
}

internal object AbelHostAgentCopy {
    const val CARD_TITLE = "电脑编程"
    const val CARD_SUBTITLE = "输入需求后，电脑会在隔离目录里完成改动，不会弄乱主分支。"
    const val PROMPT_LABEL = "要电脑做的事"
    const val PROMPT_HINT = "例如：帮我查一下测试为什么失败，并修好"
    const val START_ACTION = "让电脑开始做"
    const val REFRESH_ACTION = "刷新进度"
    const val CANCEL_ACTION = "停止任务"
    const val EMPTY_TEXT = "还没有让电脑做过任务"
    const val CONFIRM_TITLE = "确认让电脑开始做？"
    const val CONFIRM_POSITIVE = "开始做"
    const val CONFIRM_CANCEL = "取消"
    const val STARTING_HINT = "正在通知电脑开始…"
    const val REFRESHING_HINT = "正在刷新进度…"
    const val CANCELLING_HINT = "正在通知电脑停止…"
}
