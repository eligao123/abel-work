package org.mobileagent.v2.app.remote.tunnel

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsType
import java.util.Locale

/** Non-developer copy for the docked chat approval/progress card. */
internal object AbelChatHostJobCardCopy {
    const val SUMMARY_MAX_BYTES = 4_096
    const val UNPAIRED_MESSAGE = "还没连接电脑，先完成一次配对就能交给我后台跑"
    const val UNPAIRED_CONNECT_ACTION = "去连接电脑"
    const val CLOSE_ACTION = "关闭"
    const val CONFIRM_TITLE = "确认在电脑上执行"
    const val HIGH_RISK_BADGE = "需验证身份"
    const val COMMAND_LABEL = "将执行的命令"
    const val WORKDIR_LABEL = "执行目录"
    const val CONFIRM_STANDARD_ACTION = "确认并在电脑启动"
    const val CONFIRM_HIGH_RISK_ACTION = "验证并启动"
    const val CANCEL_ACTION = "取消"
    const val EXPIRED_MESSAGE = "本次确认已过期，请重新检查"
    const val REFRESH_EXPIRED_ACTION = "重新检查"
    const val STARTING_MESSAGE = "正在启动…"
    const val VIEW_LOG_ACTION = "查看日志"
    const val STOP_ACTION = "停止任务"
    const val STOPPING_ACTION = "正在停止…"
    const val SUMMARIZE_ACTION = "让 Abel 总结结果"
    const val SUMMARIZING_ACTION = "正在整理…"
    const val PENDING_RECONCILE_MESSAGE = "连接中断，尚未确认任务是否已在电脑启动"
    const val CHECK_PENDING_ACTION = "检查启动状态"
    const val CHECKING_PENDING_ACTION = "正在检查…"
    const val IGNORE_ACTION = "忽略"
    const val CANCELED_MESSAGE = "已取消这次电脑任务请求"
    const val REJECTED_MESSAGE = "这次电脑任务请求未通过，请稍后重试"
    const val FAILED_MESSAGE = "电脑任务未启动，请稍后重试"
    const val FALLBACK_RISK_REASON = "包含需要额外确认的操作"
    const val SUMMARY_HEADER = "请帮我用简洁中文总结下面电脑任务的执行结果"
    const val SUMMARY_TASK_LABEL = "任务："
    const val SUMMARY_STATUS_LABEL = "状态："
    const val SUMMARY_LOG_LABEL = "执行记录："
    const val SUMMARY_EMPTY_TAIL = "暂无更多输出内容"
    const val SUMMARY_FETCH_FAILED_MESSAGE = "暂时无法读取任务结果，请稍后再试"
    const val SUMMARY_SEND_FAILED_MESSAGE = "当前对话暂时无法发送，请先处理当前任务后再试"
    const val STOP_REQUEST_FAILED_MESSAGE = "暂时无法停止任务，请稍后再试"
    const val APPROVAL_LOCAL_ONLY_BADGE = "本地私有"
    const val APPROVAL_CLOUD_BYOK_BADGE = "云端外发"
    const val APPROVAL_UNKNOWN_SCOPE_BADGE = "范围未知"
    const val APPROVAL_WORKSPACE_LABEL = "基线 "
    const val APPROVAL_INTENT_LABEL = "意图 "
    const val APPROVAL_METADATA_SEPARATOR = " · "
    const val APPROVAL_EMPTY_VALUE = "—"

    fun expiryHint(remainingSeconds: Long): String {
        val seconds = remainingSeconds.coerceAtLeast(0L)
        return if (seconds > 0L) {
            "请在 $seconds 秒内确认，超时后需要重新检查"
        } else {
            EXPIRED_MESSAGE
        }
    }

    fun riskReasonsText(reasons: List<String>): String =
        reasons.map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("；")
            .ifBlank { FALLBACK_RISK_REASON }

    fun failureMessage(card: HostJobApprovalCardState): String {
        val statusCopy = when (card.status) {
            HostJobApprovalStatus.CANCELED -> CANCELED_MESSAGE
            HostJobApprovalStatus.REJECTED -> REJECTED_MESSAGE
            else -> FAILED_MESSAGE
        }
        return AbelWorkTunnelCopy.sanitizeDisplayText(card.statusMessage.orEmpty(), 120)
            .ifBlank { statusCopy }
            .let { if (card.status == HostJobApprovalStatus.FAILED) it else statusCopy }
    }

    fun summaryPrompt(jobTitle: String, stateLabel: String, tail: String): String {
        val safeTitle = AbelHostJobCopy.jobTitle(jobTitle)
        val cleanTail = tail.trim()
        return buildString {
            append(SUMMARY_HEADER).append('\n')
            append(SUMMARY_TASK_LABEL).append(safeTitle).append('\n')
            append(SUMMARY_STATUS_LABEL).append(stateLabel).append('\n')
            append(SUMMARY_LOG_LABEL).append('\n')
            append(if (cleanTail.isEmpty()) SUMMARY_EMPTY_TAIL else cleanTail)
        }
    }
}

internal data class AbelApprovalAuditSummary(
    val scopeBadge: String,
    val scopeSemantic: MarsSemantic,
    val metadataText: String,
)

internal fun approvalAuditSummary(card: HostJobApprovalCardState): AbelApprovalAuditSummary? {
    if (
        card.dataEgressScope == null && card.workspaceBaseRev == null &&
        card.intentHash == null && card.ledgerSeqId == null
    ) {
        return null
    }
    val scope = card.dataEgressScope?.trim().orEmpty()
    val (badge, semantic) = when (scope.lowercase(Locale.ROOT)) {
        "local_only" -> AbelChatHostJobCardCopy.APPROVAL_LOCAL_ONLY_BADGE to MarsSemantic.SUCCESS
        "cloud_byok" -> AbelChatHostJobCardCopy.APPROVAL_CLOUD_BYOK_BADGE to MarsSemantic.WARNING
        else -> AbelChatHostJobCardCopy.APPROVAL_UNKNOWN_SCOPE_BADGE to MarsSemantic.DANGER
    }
    val revision = truncateApprovalMetadata(card.workspaceBaseRev, 8)
    val intent = truncateApprovalMetadata(card.intentHash, 12)
    val ledger = card.ledgerSeqId?.let { "#$it" } ?: "#${AbelChatHostJobCardCopy.APPROVAL_EMPTY_VALUE}"
    val metadata = buildString {
        append(AbelChatHostJobCardCopy.APPROVAL_WORKSPACE_LABEL).append(revision)
        append(AbelChatHostJobCardCopy.APPROVAL_METADATA_SEPARATOR)
        append(AbelChatHostJobCardCopy.APPROVAL_INTENT_LABEL).append(intent)
        append(AbelChatHostJobCardCopy.APPROVAL_METADATA_SEPARATOR).append(ledger)
    }
    return AbelApprovalAuditSummary(
        scopeBadge = badge,
        scopeSemantic = semantic,
        metadataText = metadata,
    )
}

internal fun truncateApprovalMetadata(raw: String?, maxChars: Int): String {
    val cleaned = raw.orEmpty().filterNot { it.isISOControl() }.trim()
    if (cleaned.isEmpty()) return AbelChatHostJobCardCopy.APPROVAL_EMPTY_VALUE
    return if (cleaned.length <= maxChars) cleaned else cleaned.take(maxChars)
}

internal data class AbelChatHostJobNotice(
    val title: String,
    val message: String,
)

/** Main-thread callbacks owned by the host Activity; the view never talks to network or stores directly. */
internal interface AbelChatHostJobCardHost {
    fun onOpenWorkTunnel()
    fun onDismissCard(proposalId: String)
    fun onDismissNotice() {}
    fun onConfirmCard(card: HostJobApprovalCardState)
    fun onCancelCard(proposalId: String)
    fun onRefreshExpired(proposalId: String)
    fun onReconcilePending(proposalId: String)
    fun onIgnorePending(proposalId: String)
    fun onOpenJobLog(jobId: String)
    fun onStopJob(jobId: String)
    fun onSummarizeJob(card: HostJobApprovalCardState, jobState: AbelJobState?)
    fun onProposalExpired(proposalId: String)
}

/**
 * Dock-style card above the composer. All surfaces use opaque matte palette tokens, disabled
 * controls swap to disabled palette tokens instead of alpha, and the 1-second expiry ticker lives
 * only on the main looper while a PENDING card is visible.
 */
internal class AbelChatHostJobCardView(
    context: Context,
    palette: MarsPalette,
    private val host: AbelChatHostJobCardHost,
) : LinearLayout(context) {
    private var palette: MarsPalette = palette
    private var currentCard: HostJobApprovalCardState? = null
    private var currentNotice: AbelChatHostJobNotice? = null
    private var currentJob: HostJobCardItem? = null
    private var currentUiState: AbelHostJobUiState = AbelHostJobUiState()
    private var currentBusy: Boolean = false
    private var expiryText: TextView? = null
    private val handler = Handler(Looper.getMainLooper())
    private var countdownScheduled = false
    private val expiryTicker = object : Runnable {
        override fun run() {
            countdownScheduled = false
            tickCountdown()
        }
    }

    private enum class ButtonTone { PRIMARY, SECONDARY, DANGER }

    private fun dp(value: Int): Int = context.dp(value)

    init {
        orientation = VERTICAL
        visibility = View.GONE
        elevation = 0f
        clipToPadding = false
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        val notice = currentNotice
        if (notice != null) {
            renderNoticeContent(notice)
            return
        }
        val card = currentCard ?: return
        renderCardContent(card, currentJob, currentUiState, currentBusy)
    }

    fun render(
        card: HostJobApprovalCardState?,
        job: HostJobCardItem?,
        uiState: AbelHostJobUiState,
        busy: Boolean,
        notice: AbelChatHostJobNotice? = null,
    ) {
        val activeNotice = notice?.takeIf { it.title.isNotBlank() || it.message.isNotBlank() }
        val wantVisible = activeNotice != null || card != null
        val alreadySame = activeNotice == currentNotice &&
            card == currentCard &&
            job == currentJob &&
            uiState == currentUiState &&
            busy == currentBusy &&
            (visibility == View.VISIBLE) == wantVisible
        if (alreadySame && (activeNotice != null || card == null || card.status != HostJobApprovalStatus.PENDING || countdownScheduled)) {
            return
        }
        currentNotice = activeNotice
        currentCard = card
        currentJob = job
        currentUiState = uiState
        currentBusy = busy
        cancelCountdown()
        expiryText = null
        if (activeNotice != null) {
            visibility = View.VISIBLE
            renderNoticeContent(activeNotice)
            return
        }
        if (card == null) {
            visibility = View.GONE
            removeAllViews()
            return
        }
        visibility = View.VISIBLE
        if (card.status == HostJobApprovalStatus.PENDING) {
            val remainingMs = card.expiresAtMs - System.currentTimeMillis()
            if (remainingMs <= 0L) {
                val expired = card.copy(
                    status = HostJobApprovalStatus.EXPIRED,
                    statusMessage = AbelChatHostJobCardCopy.EXPIRED_MESSAGE,
                )
                currentCard = expired
                renderCardContent(expired, job, uiState, busy)
                host.onProposalExpired(card.proposalId)
                return
            }
        }
        renderCardContent(card, job, uiState, busy)
        if (card.status == HostJobApprovalStatus.PENDING) scheduleCountdown()
    }

    fun pauseCountdown() {
        cancelCountdown()
    }

    fun release() {
        cancelCountdown()
        handler.removeCallbacksAndMessages(null)
        currentCard = null
        currentNotice = null
        currentJob = null
        expiryText = null
    }

    override fun onDetachedFromWindow() {
        cancelCountdown()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val card = currentCard
        if (currentNotice == null && card != null && card.status == HostJobApprovalStatus.PENDING && visibility == View.VISIBLE) {
            scheduleCountdown()
        }
    }

    private fun scheduleCountdown() {
        if (countdownScheduled) return
        if (currentNotice != null) return
        val card = currentCard ?: return
        if (card.status != HostJobApprovalStatus.PENDING || visibility != View.VISIBLE) return
        countdownScheduled = true
        handler.postDelayed(expiryTicker, 1_000L)
    }

    private fun cancelCountdown() {
        handler.removeCallbacks(expiryTicker)
        countdownScheduled = false
    }

    private fun tickCountdown() {
        val card = currentCard ?: return
        if (currentNotice != null || visibility != View.VISIBLE || card.status != HostJobApprovalStatus.PENDING) return
        val remainingMs = card.expiresAtMs - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            val expired = card.copy(
                status = HostJobApprovalStatus.EXPIRED,
                statusMessage = AbelChatHostJobCardCopy.EXPIRED_MESSAGE,
            )
            currentCard = expired
            renderCardContent(expired, currentJob, currentUiState, currentBusy)
            host.onProposalExpired(card.proposalId)
        } else {
            expiryText?.text = AbelChatHostJobCardCopy.expiryHint((remainingMs + 999L) / 1_000L)
            scheduleCountdown()
        }
    }

    private fun renderCardContent(
        card: HostJobApprovalCardState,
        job: HostJobCardItem?,
        uiState: AbelHostJobUiState,
        busy: Boolean,
    ) {
        removeAllViews()
        expiryText = null
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = MarsLegacyPanelStyler.rounded(
            context,
            palette.surfaceElevated,
            palette.borderSubtle,
            16,
        )
        when (card.status) {
            HostJobApprovalStatus.UNPAIRED -> renderUnpaired(card)
            HostJobApprovalStatus.PENDING -> renderPending(card, busy)
            HostJobApprovalStatus.EXPIRED -> renderExpired(card, busy)
            HostJobApprovalStatus.STARTING -> renderStarting(card)
            HostJobApprovalStatus.STARTED -> renderStarted(card, job, uiState, busy)
            HostJobApprovalStatus.PENDING_RECONCILE -> renderPendingReconcile(card, uiState, busy)
            HostJobApprovalStatus.CANCELED,
            HostJobApprovalStatus.REJECTED,
            HostJobApprovalStatus.FAILED,
            -> renderStopped(card)
        }
    }

    private fun renderNoticeContent(notice: AbelChatHostJobNotice) {
        removeAllViews()
        expiryText = null
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = MarsLegacyPanelStyler.rounded(
            context,
            palette.surfaceElevated,
            palette.borderSubtle,
            16,
        )
        if (notice.title.isNotBlank()) {
            addView(
                textView(
                    text = notice.title,
                    sizeSp = 15f,
                    color = palette.textPrimary,
                    bold = true,
                ),
            )
        }
        if (notice.message.isNotBlank()) {
            val body = textView(
                text = notice.message,
                sizeSp = 13f,
                color = palette.textPrimary,
            ).apply {
                setLineSpacing(0f, 1.2f)
                setPadding(0, if (notice.title.isNotBlank()) dp(8) else 0, 0, 0)
            }
            addView(body)
        }
        addActionRow(
            listOf(
                actionSpec(
                    text = AbelChatHostJobCardCopy.CLOSE_ACTION,
                    tone = ButtonTone.SECONDARY,
                    enabled = true,
                    weight = 1f,
                ) { host.onDismissNotice() },
            ),
        )
    }

    private fun renderUnpaired(card: HostJobApprovalCardState) {
        addView(messageView(AbelChatHostJobCardCopy.UNPAIRED_MESSAGE, emphasized = true))
        addActionRow(
            listOf(
                actionSpec(
                    text = AbelChatHostJobCardCopy.UNPAIRED_CONNECT_ACTION,
                    tone = ButtonTone.PRIMARY,
                    enabled = true,
                    weight = 1f,
                ) { host.onOpenWorkTunnel() },
                actionSpec(
                    text = AbelChatHostJobCardCopy.CLOSE_ACTION,
                    tone = ButtonTone.SECONDARY,
                    enabled = true,
                    weight = 1f,
                ) { host.onDismissCard(card.proposalId) },
            ),
        )
    }

    private fun renderPending(card: HostJobApprovalCardState, busy: Boolean) {
        val title = textView(
            text = AbelChatHostJobCardCopy.CONFIRM_TITLE,
            sizeSp = 15f,
            color = palette.textPrimary,
            bold = true,
        )
        addView(title)
        val taskName = textView(
            text = AbelHostJobCopy.jobTitle(card.label),
            sizeSp = 14f,
            color = palette.textSecondary,
            bold = true,
        )
        taskName.setPadding(0, dp(4), 0, 0)
        addView(taskName)
        addApprovalAuditSummary(card)
        val highRisk = card.riskTier == HostJobRiskTier.HIGH_RISK
        if (highRisk) {
            val riskRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            val badge = TextView(context).apply {
                text = AbelChatHostJobCardCopy.HIGH_RISK_BADGE
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.inkDanger)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = MarsLegacyPanelStyler.rounded(
                    context,
                    palette.badgeContainer(MarsSemantic.DANGER),
                    palette.accentDanger,
                    12,
                )
            }
            riskRow.addView(badge)
            addView(riskRow)
            val reasons = textView(
                text = AbelChatHostJobCardCopy.riskReasonsText(card.riskReasons),
                sizeSp = 12f,
                color = palette.inkDanger,
            )
            reasons.setPadding(0, dp(6), 0, 0)
            addView(reasons)
        }
        addView(sectionLabel(AbelChatHostJobCardCopy.COMMAND_LABEL))
        addView(monoBlock(card.commandDisplay))
        addView(sectionLabel(AbelChatHostJobCardCopy.WORKDIR_LABEL))
        addView(monoBlock(card.workDirDisplay))
        val remainingSeconds = ((card.expiresAtMs - System.currentTimeMillis() + 999L) / 1_000L)
            .coerceAtLeast(0L)
        val expiry = textView(
            text = AbelChatHostJobCardCopy.expiryHint(remainingSeconds),
            sizeSp = 12f,
            color = palette.textSecondary,
        )
        expiry.setPadding(0, dp(8), 0, 0)
        expiryText = expiry
        addView(expiry)
        val primaryText = when {
            busy -> AbelChatHostJobCardCopy.STARTING_MESSAGE
            highRisk -> AbelChatHostJobCardCopy.CONFIRM_HIGH_RISK_ACTION
            else -> AbelChatHostJobCardCopy.CONFIRM_STANDARD_ACTION
        }
        addActionRow(
            listOf(
                actionSpec(
                    text = primaryText,
                    tone = ButtonTone.PRIMARY,
                    enabled = !busy,
                    weight = 1.45f,
                ) { host.onConfirmCard(card) },
                actionSpec(
                    text = AbelChatHostJobCardCopy.CANCEL_ACTION,
                    tone = ButtonTone.SECONDARY,
                    enabled = !busy,
                    weight = 1f,
                ) { host.onCancelCard(card.proposalId) },
            ),
        )
    }

    private fun renderExpired(card: HostJobApprovalCardState, busy: Boolean) {
        addView(messageView(AbelChatHostJobCardCopy.EXPIRED_MESSAGE, emphasized = true))
        addApprovalAuditSummary(card)
        addActionRow(
            listOf(
                actionSpec(
                    text = if (busy) AbelChatHostJobCardCopy.CHECKING_PENDING_ACTION else AbelChatHostJobCardCopy.REFRESH_EXPIRED_ACTION,
                    tone = ButtonTone.PRIMARY,
                    enabled = !busy,
                    weight = 1.25f,
                ) { host.onRefreshExpired(card.proposalId) },
                actionSpec(
                    text = AbelChatHostJobCardCopy.CLOSE_ACTION,
                    tone = ButtonTone.SECONDARY,
                    enabled = true,
                    weight = 1f,
                ) { host.onDismissCard(card.proposalId) },
            ),
        )
    }

    private fun renderStarting(card: HostJobApprovalCardState) {
        addView(
            textView(
                text = AbelHostJobCopy.jobTitle(card.label),
                sizeSp = 14f,
                color = palette.textPrimary,
                bold = true,
            ),
        )
        addApprovalAuditSummary(card)
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(
            buildActionButton(
                text = AbelChatHostJobCardCopy.STARTING_MESSAGE,
                tone = ButtonTone.PRIMARY,
                enabled = false,
                onClick = {},
            ),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(row)
    }

    private fun renderStarted(
        card: HostJobApprovalCardState,
        job: HostJobCardItem?,
        uiState: AbelHostJobUiState,
        busy: Boolean,
    ) {
        val jobId = card.jobId
        val state = job?.state ?: AbelJobState.STARTING
        val isTerminal = job?.isTerminal == true
        val title = AbelHostJobCopy.jobTitle(job?.label ?: card.label)
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = textView(
            text = title,
            sizeSp = 15f,
            color = palette.textPrimary,
            bold = true,
        )
        header.addView(
            titleView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val badge = TextView(context).apply {
            text = AbelHostJobCopy.stateLabel(state)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(3), dp(8), dp(3))
            setTextColor(palette.ink(semanticForState(state)))
            background = MarsLegacyPanelStyler.rounded(
                context,
                palette.badgeContainer(semanticForState(state)),
                palette.borderSubtle,
                12,
            )
        }
        header.addView(badge)
        addView(header)
        addApprovalAuditSummary(card)
        if (job != null) {
            val subtitle = textView(
                text = AbelHostJobCopy.cardSubtitle(
                    state = job.state,
                    startedAtMs = job.startedAtMs,
                    exitCode = job.exitCode,
                    nowMs = System.currentTimeMillis(),
                ),
                sizeSp = 12f,
                color = palette.textSecondary,
            )
            subtitle.setPadding(0, dp(4), 0, 0)
            addView(subtitle)
        }
        if (isTerminal) {
            addActionRow(
                listOf(
                    actionSpec(
                        text = AbelChatHostJobCardCopy.VIEW_LOG_ACTION,
                        tone = ButtonTone.SECONDARY,
                        enabled = true,
                        weight = 1f,
                    ) {
                        if (jobId != null) host.onOpenJobLog(jobId)
                    },
                    actionSpec(
                        text = if (busy) AbelChatHostJobCardCopy.SUMMARIZING_ACTION else AbelChatHostJobCardCopy.SUMMARIZE_ACTION,
                        tone = ButtonTone.PRIMARY,
                        enabled = !busy,
                        weight = 1.45f,
                    ) { host.onSummarizeJob(card, state) },
                ),
            )
            addActionRow(
                listOf(
                    actionSpec(
                        text = AbelChatHostJobCardCopy.CLOSE_ACTION,
                        tone = ButtonTone.SECONDARY,
                        enabled = true,
                        weight = 1f,
                    ) { host.onDismissCard(card.proposalId) },
                ),
            )
        } else {
            val stopping = busy || state == AbelJobState.CANCELING ||
                (jobId != null && jobId in uiState.cancelingJobIds)
            addActionRow(
                listOf(
                    actionSpec(
                        text = AbelChatHostJobCardCopy.VIEW_LOG_ACTION,
                        tone = ButtonTone.SECONDARY,
                        enabled = true,
                        weight = 1f,
                    ) {
                        if (jobId != null) host.onOpenJobLog(jobId)
                    },
                    actionSpec(
                        text = if (stopping) AbelChatHostJobCardCopy.STOPPING_ACTION else AbelChatHostJobCardCopy.STOP_ACTION,
                        tone = ButtonTone.DANGER,
                        enabled = !stopping && jobId != null,
                        weight = 1.25f,
                    ) {
                        if (jobId != null) host.onStopJob(jobId)
                    },
                ),
            )
        }
    }

    private fun renderPendingReconcile(
        card: HostJobApprovalCardState,
        uiState: AbelHostJobUiState,
        busy: Boolean,
    ) {
        addView(messageView(AbelChatHostJobCardCopy.PENDING_RECONCILE_MESSAGE, emphasized = true))
        val taskName = textView(
            text = AbelHostJobCopy.jobTitle(card.label),
            sizeSp = 12f,
            color = palette.textSecondary,
        )
        taskName.setPadding(0, dp(4), 0, 0)
        addView(taskName)
        addApprovalAuditSummary(card)
        val reconciling = uiState.isReconcilingPending || busy
        addActionRow(
            listOf(
                actionSpec(
                    text = if (reconciling) AbelChatHostJobCardCopy.CHECKING_PENDING_ACTION else AbelChatHostJobCardCopy.CHECK_PENDING_ACTION,
                    tone = ButtonTone.PRIMARY,
                    enabled = !reconciling,
                    weight = 1.35f,
                ) { host.onReconcilePending(card.proposalId) },
                actionSpec(
                    text = AbelChatHostJobCardCopy.IGNORE_ACTION,
                    tone = ButtonTone.SECONDARY,
                    enabled = !reconciling,
                    weight = 1f,
                ) { host.onIgnorePending(card.proposalId) },
            ),
        )
    }

    private fun renderStopped(card: HostJobApprovalCardState) {
        if (card.label.isNotBlank()) {
            addView(
                textView(
                    text = AbelHostJobCopy.jobTitle(card.label),
                    sizeSp = 14f,
                    color = palette.textPrimary,
                    bold = true,
                ),
            )
        }
        val message = messageView(AbelChatHostJobCardCopy.failureMessage(card), emphasized = false)
        message.setPadding(0, dp(6), 0, 0)
        addView(message)
        addApprovalAuditSummary(card)
        addActionRow(
            listOf(
                actionSpec(
                    text = AbelChatHostJobCardCopy.CLOSE_ACTION,
                    tone = ButtonTone.SECONDARY,
                    enabled = true,
                    weight = 1f,
                ) { host.onDismissCard(card.proposalId) },
            ),
        )
    }

    private fun addApprovalAuditSummary(card: HostJobApprovalCardState) {
        val summary = approvalAuditSummary(card) ?: return
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val badge = TextView(context).apply {
            text = summary.scopeBadge
            textSize = MarsType.BADGE_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setTextColor(palette.ink(summary.scopeSemantic))
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = MarsLegacyPanelStyler.rounded(
                context,
                palette.badgeContainer(summary.scopeSemantic),
                palette.accent(summary.scopeSemantic),
                12,
            )
        }
        row.addView(
            badge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        val metadata = TextView(context).apply {
            text = summary.metadataText
            textSize = MarsType.BADGE_SP
            setTextColor(palette.textSecondary)
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
        }
        val metadataParams = LinearLayout.LayoutParams(
            0,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            1f,
        ).apply {
            marginStart = dp(8)
        }
        row.addView(metadata, metadataParams)
        addView(row)
    }

    private data class ActionSpec(
        val text: String,
        val tone: ButtonTone,
        val enabled: Boolean,
        val weight: Float,
        val onClick: () -> Unit,
    )

    private fun actionSpec(
        text: String,
        tone: ButtonTone,
        enabled: Boolean,
        weight: Float,
        onClick: () -> Unit,
    ): ActionSpec = ActionSpec(text, tone, enabled, weight, onClick)

    private fun addActionRow(actions: List<ActionSpec>) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        actions.forEachIndexed { index, spec ->
            val button = buildActionButton(spec.text, spec.tone, spec.enabled, spec.onClick)
            val params = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, spec.weight)
            if (index > 0) params.marginStart = dp(8)
            row.addView(button, params)
        }
        addView(row)
    }

    private fun buildActionButton(
        text: String,
        tone: ButtonTone,
        enabled: Boolean,
        onClick: () -> Unit,
    ): TextView {
        val (fill, stroke, ink) = when {
            !enabled -> Triple(palette.disabledFill, palette.disabledBorder, palette.disabledText)
            tone == ButtonTone.PRIMARY -> Triple(palette.primaryActionFill, palette.borderSubtle, palette.textPrimary)
            tone == ButtonTone.DANGER -> Triple(
                palette.badgeContainer(MarsSemantic.DANGER),
                palette.accentDanger,
                palette.inkDanger,
            )
            else -> Triple(palette.surfaceContainer, palette.borderSubtle, palette.textPrimary)
        }
        return TextView(context).apply {
            this.text = text
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            isSingleLine = true
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setTextColor(ink)
            isEnabled = enabled
            isClickable = enabled
            isFocusable = enabled
            background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsLegacyPanelStyler.rounded(context, fill, stroke, 12),
            )
            if (enabled) setOnClickListener { onClick() } else setOnClickListener(null)
        }
    }

    private fun messageView(text: String, emphasized: Boolean): TextView =
        textView(
            text = text,
            sizeSp = if (emphasized) 14f else 13f,
            color = palette.textPrimary,
            bold = emphasized,
        )

    private fun sectionLabel(text: String): TextView =
        textView(text = text, sizeSp = 12f, color = palette.textHint, bold = true).apply {
            setPadding(0, dp(8), 0, dp(4))
        }

    private fun monoBlock(value: String): TextView =
        TextView(context).apply {
            text = value.ifBlank { "—" }
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(palette.textPrimary)
            setLineSpacing(0f, 1.15f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = MarsLegacyPanelStyler.rounded(
                context,
                palette.surfaceContainer,
                palette.borderSubtle,
                8,
            )
        }

    private fun textView(
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
    ): TextView =
        TextView(context).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun semanticForState(state: AbelJobState): MarsSemantic = when (state) {
        AbelJobState.RUNNING,
        AbelJobState.STARTING,
        -> MarsSemantic.ACCENT
        AbelJobState.SUCCEEDED -> MarsSemantic.SUCCESS
        AbelJobState.CANCELING,
        AbelJobState.TIMED_OUT,
        -> MarsSemantic.WARNING
        AbelJobState.FAILED,
        AbelJobState.KILLED_BY_ESTOP,
        AbelJobState.HOSTD_RESTARTED,
        -> MarsSemantic.DANGER
        AbelJobState.CANCELED -> MarsSemantic.NEUTRAL
    }
}
