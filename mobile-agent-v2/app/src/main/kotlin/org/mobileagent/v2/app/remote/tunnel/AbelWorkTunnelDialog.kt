package org.mobileagent.v2.app.remote.tunnel

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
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
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsType

/** Solid matte dialog for pairing and managing direct-linked Abel Work computers. */
internal class AbelWorkTunnelDialog(
    private val activity: Activity,
    private val controller: AbelWorkTunnelController,
    private val palette: MarsPalette,
    private val developerMode: Boolean,
    private val onScanRequested: () -> Unit = {},
    private val onDismissed: () -> Unit = {},
) {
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
    private lateinit var jobsCard: LinearLayout
    private lateinit var jobsPendingContainer: LinearLayout
    private lateinit var jobsBannerText: TextView
    private lateinit var jobsContainer: LinearLayout
    private lateinit var jobsEmptyText: TextView
    private lateinit var jobsRefreshButton: TextView
    private var jobsRefreshRequestedForSession: Boolean = false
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
        jobsCard = buildJobsCard()
        content.addView(jobsCard, spaced(8))
        hostsCard = buildHostsCard()
        content.addView(hostsCard, spaced(8))
        pairingCard = buildPairingCard()
        content.addView(pairingCard, spaced(8))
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
            localFeedback = null
            dialog = null
            onDismissed()
        }
        controller.addListener(stateListener)
        controller.hostJobUiController.addListener(jobStateListener)
        applyStaticCardSurfaces()
        render(controller.state)
        renderJobs(controller.hostJobUiController.state)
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
        desktopEyeButton = actionButton("桌面只读观测", Role.SECONDARY_ACTION) {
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

    private fun buildJobsCard(): LinearLayout = column().apply {
        setPadding(activity.dp(14), activity.dp(10), activity.dp(14), activity.dp(12))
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
        if (!::jobsCard.isInitialized || !::jobsContainer.isInitialized ||
            !::jobsPendingContainer.isInitialized
        ) {
            return
        }
        val hosts = controller.state.pairedHosts.filter { !it.revoked }
        val paired = hosts.isNotEmpty()
        jobsCard.visibility = if (paired) View.VISIBLE else View.GONE
        if (!paired) {
            jobsRefreshRequestedForSession = false
            return
        }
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
        val title = label(AbelWorkTunnelCopy.hostTitle(host), 14f, Role.PRIMARY_TEXT).apply {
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
        actions.addView(probe, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(
            unpairButton,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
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
            palette.borderSubtle,
            10,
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
        val desktopEyeVisible = hosts.isNotEmpty()
        desktopEyeButton.visibility = if (desktopEyeVisible) View.VISIBLE else View.GONE
        desktopEyeButton.isEnabled = desktopEyeVisible && idle && state.nativeBackendReady && desktopEyeHostId != null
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
    }

    private fun applyStaticCardSurfaces() {
        listOf(statusCard, jobsCard, hostsCard, pairingCard).forEach { card ->
            card.background = MarsLegacyPanelStyler.rounded(
                activity,
                palette.bgSurface,
                palette.borderSubtle,
                12,
            )
            card.elevation = 0f
        }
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

internal object AbelDesktopEyeCopy {
    const val NO_HOST_HINT = "桌面只读观测：请先配对并连接电脑主机。"
    const val BACKEND_NOT_READY_HINT = "桌面只读观测：远程连接组件尚未就绪。"
}
