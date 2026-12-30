package org.mobileagent.v2.app.remote.tunnel

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType

internal interface AbelChatHostAgentCardHost {
    fun onConfirmAgentProposal(proposal: AbelHostAgentProposal)
    fun onCancelAgentProposal(proposalId: String)
    fun onRefreshAgentRun(runId: String)
    fun onCancelAgentRun(runId: String)
    fun onSummarizeAgentRun(state: AbelChatHostAgentCardState)
    fun onOpenWorkTunnelForAgent(state: AbelChatHostAgentCardState)
    fun onDismissAgentCard(proposalId: String)
}

/**
 * Docked in-chat approval and live progress card for Abel Work remote coding.
 * Keeps at most 2 container levels (outer matte card + single inner detail box)
 * and enforces >= 48dp touch targets and tabular numerals for token/file counts.
 */
internal class AbelChatHostAgentCardView(
    context: Context,
    private var palette: MarsPalette,
    private val host: AbelChatHostAgentCardHost,
) : LinearLayout(context) {

    private var currentState: AbelChatHostAgentCardState? = null

    private val titleView: TextView
    private val badgeView: TextView
    private val detailBox: LinearLayout
    private val promptView: TextView
    private val metaView: TextView
    private val usageView: TextView
    private val eventsView: TextView
    private val errorView: TextView
    private val primaryRow: LinearLayout
    private val secondaryRow: LinearLayout
    private val primaryButton: TextView
    private val secondaryButton: TextView
    private val workbenchButton: TextView

    init {
        orientation = VERTICAL
        val padH = context.dp(14)
        val padV = context.dp(12)
        setPadding(padH, padV, padH, padV)
        elevation = 0f
        visibility = View.GONE

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleView = TextView(context).apply {
            textSize = MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
        }
        header.addView(titleView, LayoutParams(0, -2, 1f))
        badgeView = TextView(context).apply {
            textSize = MarsType.BADGE_SP
            gravity = Gravity.CENTER
            maxLines = 1
            setPaddingRelative(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
        }
        header.addView(
            badgeView,
            LayoutParams(-2, -2).apply { marginStart = context.dp(8) },
        )
        addView(header, LayoutParams(-1, -2))

        detailBox = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }
        promptView = TextView(context).apply {
            textSize = MarsType.BODY_SP
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
        }
        detailBox.addView(promptView, LayoutParams(-1, -2))

        metaView = TextView(context).apply {
            textSize = MarsType.CAPTION_SP
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
            MarsLegacyPanelStyler.mark(this, Role.SECONDARY_TEXT)
        }
        detailBox.addView(metaView, spaced(4))

        usageView = TextView(context).apply {
            textSize = MarsType.CAPTION_SP
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
            MarsLegacyPanelStyler.mark(this, Role.SECONDARY_TEXT)
        }
        detailBox.addView(usageView, spaced(4))

        eventsView = TextView(context).apply {
            textSize = MarsType.CAPTION_SP
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            MarsLegacyPanelStyler.mark(this, Role.HINT)
        }
        detailBox.addView(eventsView, spaced(4))
        addView(detailBox, spaced(8))

        errorView = TextView(context).apply {
            textSize = MarsType.CAPTION_SP
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        addView(errorView, spaced(6))

        primaryRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        primaryButton = actionButton(Role.PRIMARY_ACTION)
        secondaryButton = actionButton(Role.SECONDARY_ACTION)
        primaryRow.addView(primaryButton, LayoutParams(0, -2, 1f))
        primaryRow.addView(
            secondaryButton,
            LayoutParams(0, -2, 1f).apply { marginStart = context.dp(8) },
        )
        addView(primaryRow, spaced(10))

        secondaryRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
            visibility = View.GONE
        }
        workbenchButton = actionButton(Role.SECONDARY_ACTION).apply {
            text = AbelChatHostAgentCopy.WORKBENCH_ACTION
        }
        secondaryRow.addView(workbenchButton, LayoutParams(-1, -2))
        addView(secondaryRow, spaced(6))

        applySurfaces()
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        applySurfaces()
        render(currentState)
    }

    fun release() {
        currentState = null
        primaryButton.setOnClickListener(null)
        secondaryButton.setOnClickListener(null)
        workbenchButton.setOnClickListener(null)
        visibility = View.GONE
    }

    fun render(state: AbelChatHostAgentCardState?) {
        currentState = state
        if (state == null) {
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE
        applySurfaces()

        val (title, badgeText, semantic) = when (state.status) {
            HostAgentCardStatus.PROPOSED -> Triple(
                AbelChatHostAgentCopy.TITLE_PROPOSED,
                "${state.proposal.backend.label} · 待确认",
                MarsSemantic.WARNING,
            )
            HostAgentCardStatus.STARTING -> Triple(
                AbelChatHostAgentCopy.TITLE_STARTING,
                "${state.proposal.backend.label} · 启动中",
                MarsSemantic.ACCENT,
            )
            HostAgentCardStatus.RUNNING -> Triple(
                AbelChatHostAgentCopy.TITLE_RUNNING,
                state.snapshot?.state?.labelZh ?: "运行中",
                MarsSemantic.ACCENT,
            )
            HostAgentCardStatus.COMPLETED -> Triple(
                AbelChatHostAgentCopy.TITLE_COMPLETED,
                "已完成",
                MarsSemantic.SUCCESS,
            )
            HostAgentCardStatus.FAILED -> Triple(
                AbelChatHostAgentCopy.TITLE_FAILED,
                state.snapshot?.state?.labelZh ?: "未完成",
                MarsSemantic.DANGER,
            )
        }
        titleView.text = title
        badgeView.text = badgeText
        badgeView.background = MarsLegacyPanelStyler.rounded(
            context,
            palette.badgeContainer(semantic),
            palette.borderSubtle,
            MarsShape.CHIP_RADIUS_DP,
        )
        badgeView.setTextColor(palette.ink(semantic))

        val snapshot = state.snapshot
        val preview = sanitizeEventText(state.proposal.prompt, 180)
        if (snapshot == null) {
            promptView.text = preview
            promptView.visibility = View.VISIBLE
            metaView.text = AbelChatHostAgentCopy.ISOLATION_HINT
            metaView.visibility = View.VISIBLE
            usageView.visibility = View.GONE
            eventsView.visibility = View.GONE
        } else {
            promptView.text = preview
            promptView.visibility = View.VISIBLE
            val metaParts = mutableListOf<String>()
            metaParts += "分支：${snapshot.branchName.ifBlank { "未建分支" }}"
            snapshot.readback?.let { rb -> metaParts += "改动 ${rb.changedFiles.size} 个文件" }
            metaView.text = metaParts.joinToString(" · ")
            metaView.visibility = View.VISIBLE

            val usage = snapshot.usage
            usageView.text = "用量：输入 ${usage.inputTokens} / 输出 ${usage.outputTokens} / 缓存 ${usage.cacheReadTokens} / 思考 ${usage.reasoningTokens}"
            usageView.visibility = View.VISIBLE

            val tail = snapshot.events.takeLast(3).map { "• ${sanitizeEventText(it.summary, 96)}" }
            if (tail.isEmpty()) {
                eventsView.visibility = View.GONE
            } else {
                eventsView.text = tail.joinToString("\n")
                eventsView.visibility = View.VISIBLE
            }
        }

        val err = state.errorMessage?.takeIf { it.isNotBlank() }
        errorView.text = err.orEmpty()
        errorView.visibility = if (err != null) View.VISIBLE else View.GONE
        if (err != null) errorView.setTextColor(palette.inkDanger)

        val busy = state.busy
        when (state.status) {
            HostAgentCardStatus.PROPOSED -> {
                configureButton(primaryButton, AbelChatHostAgentCopy.CONFIRM_ACTION, Role.PRIMARY_ACTION, !busy) {
                    host.onConfirmAgentProposal(state.proposal)
                }
                configureButton(secondaryButton, AbelChatHostAgentCopy.CANCEL_ACTION, Role.SECONDARY_ACTION, !busy) {
                    host.onCancelAgentProposal(state.proposal.proposalId)
                }
                secondaryRow.visibility = View.VISIBLE
                workbenchButton.isEnabled = !busy
                workbenchButton.setOnClickListener { host.onOpenWorkTunnelForAgent(state) }
            }
            HostAgentCardStatus.STARTING -> {
                configureButton(primaryButton, AbelChatHostAgentCopy.STARTING_ACTION, Role.PRIMARY_ACTION, false) {}
                configureButton(secondaryButton, AbelChatHostAgentCopy.CANCEL_ACTION, Role.SECONDARY_ACTION, true) {
                    host.onCancelAgentProposal(state.proposal.proposalId)
                }
                secondaryRow.visibility = View.GONE
            }
            HostAgentCardStatus.RUNNING -> {
                val runId = state.runId
                configureButton(primaryButton, AbelChatHostAgentCopy.REFRESH_ACTION, Role.SECONDARY_ACTION, !busy && runId != null) {
                    if (runId != null) host.onRefreshAgentRun(runId)
                }
                configureButton(secondaryButton, AbelChatHostAgentCopy.STOP_ACTION, Role.DANGER_ACTION, !busy && runId != null) {
                    if (runId != null) host.onCancelAgentRun(runId)
                }
                secondaryRow.visibility = View.GONE
            }
            HostAgentCardStatus.COMPLETED -> {
                configureButton(primaryButton, AbelChatHostAgentCopy.SUMMARIZE_ACTION, Role.PRIMARY_ACTION, !busy && snapshot != null) {
                    host.onSummarizeAgentRun(state)
                }
                configureButton(secondaryButton, AbelChatHostAgentCopy.DISMISS_ACTION, Role.SECONDARY_ACTION, !busy) {
                    host.onDismissAgentCard(state.proposal.proposalId)
                }
                secondaryRow.visibility = View.GONE
            }
            HostAgentCardStatus.FAILED -> {
                configureButton(primaryButton, AbelChatHostAgentCopy.WORKBENCH_ACTION, Role.SECONDARY_ACTION, !busy) {
                    host.onOpenWorkTunnelForAgent(state)
                }
                configureButton(secondaryButton, AbelChatHostAgentCopy.DISMISS_ACTION, Role.SECONDARY_ACTION, !busy) {
                    host.onDismissAgentCard(state.proposal.proposalId)
                }
                secondaryRow.visibility = View.GONE
            }
        }
    }

    private fun applySurfaces() {
        val matte = MarsMatteSurfacePolicy.resolve(palette)
        background = MarsLegacyPanelStyler.rounded(
            context,
            matte.surfaceColor,
            matte.borderColor,
            MarsShape.CARD_RADIUS_DP,
            matte.strokeWidthDp,
        )
        detailBox.background = MarsLegacyPanelStyler.rounded(
            context,
            palette.surfaceContainer,
            palette.borderSubtle,
            MarsShape.TABLE_RADIUS_DP,
        )
        MarsLegacyPanelStyler.apply(this, palette)
    }

    private fun configureButton(
        button: TextView,
        labelText: String,
        role: Role,
        enabled: Boolean,
        onClick: () -> Unit,
    ) {
        button.text = labelText
        button.isEnabled = enabled
        MarsLegacyPanelStyler.mark(button, role)
        MarsLegacyPanelStyler.apply(button, palette)
        button.setOnClickListener { if (button.isEnabled) onClick() }
    }

    private fun actionButton(role: Role): TextView = TextView(context).apply {
        textSize = 14f
        gravity = Gravity.CENTER
        minHeight = context.dp(48)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPaddingRelative(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
        MarsLegacyPanelStyler.mark(this, role)
    }

    private fun spaced(topDp: Int): LayoutParams =
        LayoutParams(-1, -2).apply { topMargin = context.dp(topDp) }
}
