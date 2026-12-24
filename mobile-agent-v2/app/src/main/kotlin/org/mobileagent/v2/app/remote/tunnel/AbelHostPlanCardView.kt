package org.mobileagent.v2.app.remote.tunnel

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType
import java.util.Locale

internal object AbelHostPlanCardCopy {
    const val CLOUD_BADGE_PREFIX = "多席盲审 · "
    const val CLOUD_BADGE_SUFFIX = " 席完成"
    const val LOCAL_DEGRADED_BADGE = "本地私有隔离 · 已停用云端，仅由本机单模型规划（无异构红队复核）"
    const val LOCAL_BLOCKED_BADGE = "已阻断云端外发 · 未检测到可用本地模型"
    const val UNKNOWN_PRIVACY_BADGE = "等待隐私策略判定"
    const val BLOCKED_RETRY_LOCAL_ACTION = "启动本机模型后重试"
    const val BLOCKED_CLEAN_SESSION_ACTION = "另开干净会话"
    const val EMPTY_TITLE = "还没有规划任务"
    const val EMPTY_DETAIL = "告诉我你的目标，我会先在本机检查上下文，再决定是否交给电脑多席规划。"
    const val EMPTY_ACTION = "开始规划"
    const val LOADING_TITLE = "正在规划"
    const val LOADING_DETAIL = "正在收集上下文并等待隐私闸门判定…"
    const val LOADING_ACTION = "取消规划"
    const val APPROVAL_TITLE = "计划已冻结，等待你的确认"
    const val APPROVAL_DETAIL = "确认后会按下列步骤执行；你可以先检查改动文件、保留分歧和未解缺口。"
    const val APPROVE_ACTION = "批准并执行"
    const val APPROVE_SUBMITTING_ACTION = "正在提交审批…"
    const val APPROVED_EXECUTING_ACTION = "已批准 · 执行中"
    const val DENY_ACTION = "拒绝"
    const val DENIED_ACTION = "已拒绝"
    const val BLOCKED_TITLE = "云端外发已阻断"
    const val BLOCKED_DETAIL = "本机没有可用模型，已阻止把内容发送到云端。请先启动本机模型后重试，或另开干净会话继续。"
    const val ERROR_TITLE = "规划未完成"
    const val ERROR_DETAIL = "规划中断，请稍后重试。"
    const val RETRY_ACTION = "重试"
    const val DISMISS_ACTION = "关闭"
    const val SECTION_STEPS = "执行步骤"
    const val SECTION_FILES = "将改动的文件"
    const val SECTION_DISSENT = "保留的分歧"
    const val SECTION_CAVEATS = "仍未解决的缺口"
    const val SECTION_RISKS = "风险与异议"
    const val NO_SEATS = "等待席位进度"
    const val EMPTY_VALUE = "—"
}

internal enum class HostPlanCardStatus {
    EMPTY,
    LOADING,
    APPROVAL,
    BLOCKED,
    ERROR,
}

internal enum class HostPlanActionKind {
    START_PLAN,
    CANCEL_PLAN,
    APPROVE_PLAN,
    DENY_PLAN,
    RETRY_WITH_LOCAL_MODEL,
    START_CLEAN_SESSION,
    RETRY_PLAN,
    DISMISS,
}

internal enum class HostPlanPrivacyInk {
    NEUTRAL,
    SECONDARY,
    WARNING,
    DANGER,
}

internal enum class HostPlanStageState {
    DONE,
    CURRENT,
    PENDING,
    FAILED,
}

internal data class HostPlanStageItem(
    val stage: PlanStage,
    val label: String,
    val state: HostPlanStageState,
)

internal data class HostPlanSeatItem(
    val role: String,
    val modelId: String,
    val status: PlanSeatStatus,
    val statusLabel: String,
    val elapsedText: String,
)

internal data class HostPlanActionItem(
    val kind: HostPlanActionKind,
    val label: String,
    val enabled: Boolean = true,
)

internal data class HostPlanCardModel(
    val status: HostPlanCardStatus,
    val title: String,
    val detail: String,
    val planId: String,
    val privacyMode: PlanPrivacyMode?,
    val privacyBadgeText: String,
    val privacySemantic: MarsSemantic,
    val privacyInk: HostPlanPrivacyInk,
    val stages: List<HostPlanStageItem>,
    val seats: List<HostPlanSeatItem>,
    val steps: List<String>,
    val touchedFiles: List<String>,
    val risks: List<String>,
    val preservedDissent: List<String>,
    val unresolvedCaveats: List<String>,
    val packSha256Short: String,
    val workspaceRevShort: String,
    val ledgerSeqText: String,
    val metadataText: String,
    val errorCode: String?,
    val degradationReason: String?,
    val actions: List<HostPlanActionItem>,
    val primaryActionLabel: String?,
    val secondaryActionLabel: String?,
    val canApprove: Boolean,
    val canDeny: Boolean,
    val isEmpty: Boolean,
    val isLoading: Boolean,
    val isError: Boolean,
    val isBlocked: Boolean,
    val isFrozen: Boolean,
    val dataTruncated: Boolean,
) {
    val privacyBadgeRole: HostPlanPrivacyInk get() = privacyInk
}

private val PLAN_PROGRESS_STAGES = listOf(
    PlanStage.SCOUTING to "侦察",
    PlanStage.PRIVACY_GATE to "隐私闸门",
    PlanStage.BROADCASTING to "多席广播",
    PlanStage.REFILLING to "补位重询",
    PlanStage.CONVERGING to "汇聚收敛",
    PlanStage.FROZEN to "冻结待审",
)

private const val PLAN_TEXT_MAX_CHARS = 160
private const val PLAN_SECTION_MAX_ITEMS = 8
private const val PLAN_FILE_MAX_ITEMS = 12
private const val PLAN_LIST_ITEM_MAX_CHARS = 96
private const val PLAN_SEAT_MAX_ITEMS = 8

/**
 * Pure JVM card model builder covering all 5 UI states and the 3 privacy modes. No Android
 * imports are touched on this path so it is directly unit-testable offline.
 */
internal fun buildHostPlanCardModel(state: HostPlanProgressUiState): HostPlanCardModel {
    val artifact = state.frozenArtifact
    val planIdDisplay = planText(state.planId, 64)
    val stage = state.stage
    val privacyMode = state.privacyMode ?: artifact?.privacyMode
    val status = when {
        privacyMode == PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND || stage == PlanStage.BLOCKED ->
            HostPlanCardStatus.BLOCKED
        state.planId == null && stage == null && artifact == null -> HostPlanCardStatus.EMPTY
        stage == PlanStage.FAILED || (state.errorCode != null && stage != PlanStage.FROZEN) ->
            HostPlanCardStatus.ERROR
        artifact != null || stage == PlanStage.FROZEN -> HostPlanCardStatus.APPROVAL
        else -> HostPlanCardStatus.LOADING
    }

    var truncated = false

    fun boundedText(raw: String?, maxChars: Int): String {
        val value = raw.orEmpty()
        val clean = AbelWorkTunnelCopy.sanitizeDisplayText(redactFeedbackText(value), maxChars)
        if (value.length > maxChars || clean.any { it.isISOControl() } || clean != value.trim()) {
            truncated = true
        }
        return clean
    }

    fun boundedList(raw: List<String>, maxItems: Int, maxChars: Int): List<String> {
        if (raw.size > maxItems) truncated = true
        return raw.take(maxItems).map { item ->
            val clean = boundedText(item, maxChars)
            clean.ifBlank { AbelHostPlanCardCopy.EMPTY_VALUE }
        }
    }

    val sourceSeats = state.seats
    val artifactSeats = artifact?.activeSeats.orEmpty()
    val totalSeatCount = if (sourceSeats.isNotEmpty()) sourceSeats.size else artifactSeats.size
    val doneSeatCount = if (sourceSeats.isNotEmpty()) {
        sourceSeats.count { it.status == PlanSeatStatus.DONE }
    } else {
        artifactSeats.size
    }
    val badgeText = when (privacyMode) {
        PlanPrivacyMode.CLOUD_MULTI_SEAT ->
            "${AbelHostPlanCardCopy.CLOUD_BADGE_PREFIX}$doneSeatCount/$totalSeatCount" +
                AbelHostPlanCardCopy.CLOUD_BADGE_SUFFIX
        PlanPrivacyMode.LOCAL_DEGRADED_SINGLE -> AbelHostPlanCardCopy.LOCAL_DEGRADED_BADGE
        PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND -> AbelHostPlanCardCopy.LOCAL_BLOCKED_BADGE
        null -> AbelHostPlanCardCopy.UNKNOWN_PRIVACY_BADGE
    }
    val (privacySemantic, privacyInk) = when (privacyMode) {
        PlanPrivacyMode.CLOUD_MULTI_SEAT -> MarsSemantic.NEUTRAL to HostPlanPrivacyInk.SECONDARY
        PlanPrivacyMode.LOCAL_DEGRADED_SINGLE -> MarsSemantic.WARNING to HostPlanPrivacyInk.WARNING
        PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND -> MarsSemantic.DANGER to HostPlanPrivacyInk.DANGER
        null -> MarsSemantic.NEUTRAL to HostPlanPrivacyInk.NEUTRAL
    }

    val stages = buildPlanStageItems(stage)

    if (sourceSeats.size > PLAN_SEAT_MAX_ITEMS) truncated = true
    val seats = if (sourceSeats.isNotEmpty()) {
        sourceSeats.take(PLAN_SEAT_MAX_ITEMS).map { seat ->
            val role = boundedText(seat.role, 32).ifBlank { AbelHostPlanCardCopy.EMPTY_VALUE }
            val model = boundedText(seat.modelId, 48).ifBlank { AbelHostPlanCardCopy.EMPTY_VALUE }
            if (seat.modelId.length > 48 || seat.role.length > 32) truncated = true
            HostPlanSeatItem(
                role = role,
                modelId = model,
                status = seat.status,
                statusLabel = planSeatStatusLabel(seat.status),
                elapsedText = formatPlanElapsed(seat.elapsedMs),
            )
        }
    } else {
        artifactSeats.take(PLAN_SEAT_MAX_ITEMS).map { roleRaw ->
            val role = boundedText(roleRaw, 32).ifBlank { AbelHostPlanCardCopy.EMPTY_VALUE }
            HostPlanSeatItem(
                role = role,
                modelId = AbelHostPlanCardCopy.EMPTY_VALUE,
                status = PlanSeatStatus.DONE,
                statusLabel = planSeatStatusLabel(PlanSeatStatus.DONE),
                elapsedText = AbelHostPlanCardCopy.EMPTY_VALUE,
            )
        }
    }

    val packShort = planMetadataPrefix(artifact?.packSha256 ?: state.packSha256, 12)
    val workspaceShort = planMetadataPrefix(artifact?.workspaceRev ?: state.workspaceRev, 8)
    val ledgerLabel = artifact?.ledgerSeqId?.let { "#$it" } ?: "#${AbelHostPlanCardCopy.EMPTY_VALUE}"
    val metadataText = "包校验 $packShort · 基线 $workspaceShort · 审批 $ledgerLabel"

    val steps = artifact?.planSteps.orEmpty().let { rawSteps ->
        if (rawSteps.size > PLAN_SECTION_MAX_ITEMS) truncated = true
        rawSteps.take(PLAN_SECTION_MAX_ITEMS).mapIndexed { index, step ->
            val title = boundedText(step.title, PLAN_LIST_ITEM_MAX_CHARS - 12)
            val rationale = boundedText(step.rationale, PLAN_LIST_ITEM_MAX_CHARS - 12)
            if (step.title.length > PLAN_LIST_ITEM_MAX_CHARS - 12 ||
                step.rationale.length > PLAN_LIST_ITEM_MAX_CHARS - 12
            ) {
                truncated = true
            }
            if (rationale.isBlank()) "${index + 1}. $title" else "${index + 1}. $title：$rationale"
        }
    }
    val touchedFiles = boundedList(artifact?.touchedFiles.orEmpty(), PLAN_FILE_MAX_ITEMS, PLAN_LIST_ITEM_MAX_CHARS)
    val risks = artifact?.risksAndObjections.orEmpty().let { rawRisks ->
        if (rawRisks.size > PLAN_SECTION_MAX_ITEMS) truncated = true
        rawRisks.take(PLAN_SECTION_MAX_ITEMS).map { risk ->
            val seat = boundedText(risk.seat, 32)
            val severity = boundedText(risk.severity, 24)
            val summary = boundedText(risk.summary, PLAN_LIST_ITEM_MAX_CHARS - 24)
            if (risk.summary.length > PLAN_LIST_ITEM_MAX_CHARS - 24) truncated = true
            "$seat · $severity：$summary"
        }
    }
    val preservedDissent = boundedList(
        artifact?.preservedDissent.orEmpty(),
        PLAN_SECTION_MAX_ITEMS,
        PLAN_LIST_ITEM_MAX_CHARS,
    )
    val unresolvedCaveats = boundedList(
        artifact?.unresolvedCaveats.orEmpty(),
        PLAN_SECTION_MAX_ITEMS,
        PLAN_LIST_ITEM_MAX_CHARS,
    )
    val degradationReason = artifact?.degradationReason?.let { boundedText(it, 120).ifBlank { null } }

    val title: String
    val detail: String
    val actions: List<HostPlanActionItem>
    when (status) {
        HostPlanCardStatus.EMPTY -> {
            title = AbelHostPlanCardCopy.EMPTY_TITLE
            detail = AbelHostPlanCardCopy.EMPTY_DETAIL
            actions = listOf(HostPlanActionItem(HostPlanActionKind.START_PLAN, AbelHostPlanCardCopy.EMPTY_ACTION))
        }
        HostPlanCardStatus.LOADING -> {
            val stageLabel = PLAN_PROGRESS_STAGES.firstOrNull { it.first == stage }?.second
            title = if (stageLabel != null) {
                "${AbelHostPlanCardCopy.LOADING_TITLE} · $stageLabel"
            } else {
                AbelHostPlanCardCopy.LOADING_TITLE
            }
            detail = boundedText(state.detail, PLAN_TEXT_MAX_CHARS)
                .ifBlank { AbelHostPlanCardCopy.LOADING_DETAIL }
            actions = listOf(HostPlanActionItem(HostPlanActionKind.CANCEL_PLAN, AbelHostPlanCardCopy.LOADING_ACTION))
        }
        HostPlanCardStatus.BLOCKED -> {
            title = AbelHostPlanCardCopy.BLOCKED_TITLE
            detail = AbelHostPlanCardCopy.BLOCKED_DETAIL
            actions = listOf(
                HostPlanActionItem(
                    HostPlanActionKind.RETRY_WITH_LOCAL_MODEL,
                    AbelHostPlanCardCopy.BLOCKED_RETRY_LOCAL_ACTION,
                ),
                HostPlanActionItem(
                    HostPlanActionKind.START_CLEAN_SESSION,
                    AbelHostPlanCardCopy.BLOCKED_CLEAN_SESSION_ACTION,
                ),
            )
        }
        HostPlanCardStatus.ERROR -> {
            title = AbelHostPlanCardCopy.ERROR_TITLE
            detail = boundedText(state.detail, PLAN_TEXT_MAX_CHARS)
                .ifBlank { AbelHostPlanCardCopy.ERROR_DETAIL }
            actions = listOf(
                HostPlanActionItem(HostPlanActionKind.RETRY_PLAN, AbelHostPlanCardCopy.RETRY_ACTION),
                HostPlanActionItem(HostPlanActionKind.DISMISS, AbelHostPlanCardCopy.DISMISS_ACTION),
            )
        }
        HostPlanCardStatus.APPROVAL -> {
            title = AbelHostPlanCardCopy.APPROVAL_TITLE
            val stateDetail = boundedText(state.detail, PLAN_TEXT_MAX_CHARS).ifBlank { null }
            val artifactGoal = artifact?.goal?.let { boundedText(it, PLAN_TEXT_MAX_CHARS) }?.ifBlank { null }
            detail = if (state.approvalState != HostPlanApprovalState.PENDING && stateDetail != null) {
                stateDetail
            } else {
                artifactGoal ?: stateDetail ?: AbelHostPlanCardCopy.APPROVAL_DETAIL
            }
            actions = if (artifact != null) {
                when (state.approvalState) {
                    HostPlanApprovalState.PENDING -> listOf(
                        HostPlanActionItem(HostPlanActionKind.APPROVE_PLAN, AbelHostPlanCardCopy.APPROVE_ACTION, enabled = true),
                        HostPlanActionItem(HostPlanActionKind.DENY_PLAN, AbelHostPlanCardCopy.DENY_ACTION, enabled = true),
                    )
                    HostPlanApprovalState.SUBMITTING -> listOf(
                        HostPlanActionItem(HostPlanActionKind.APPROVE_PLAN, AbelHostPlanCardCopy.APPROVE_SUBMITTING_ACTION, enabled = false),
                        HostPlanActionItem(HostPlanActionKind.DENY_PLAN, AbelHostPlanCardCopy.DENY_ACTION, enabled = false),
                    )
                    HostPlanApprovalState.APPROVED_EXECUTING -> listOf(
                        HostPlanActionItem(HostPlanActionKind.APPROVE_PLAN, AbelHostPlanCardCopy.APPROVED_EXECUTING_ACTION, enabled = false),
                        HostPlanActionItem(HostPlanActionKind.DISMISS, AbelHostPlanCardCopy.DISMISS_ACTION, enabled = true),
                    )
                    HostPlanApprovalState.DENIED -> listOf(
                        HostPlanActionItem(HostPlanActionKind.DENY_PLAN, AbelHostPlanCardCopy.DENIED_ACTION, enabled = false),
                        HostPlanActionItem(HostPlanActionKind.DISMISS, AbelHostPlanCardCopy.DISMISS_ACTION, enabled = true),
                    )
                }
            } else {
                listOf(HostPlanActionItem(HostPlanActionKind.CANCEL_PLAN, AbelHostPlanCardCopy.LOADING_ACTION))
            }
        }
    }

    val canApprove = status == HostPlanCardStatus.APPROVAL &&
        artifact != null && privacyMode != PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND &&
        actions.any { it.kind == HostPlanActionKind.APPROVE_PLAN && it.enabled }
    val canDeny = status == HostPlanCardStatus.APPROVAL && artifact != null &&
        actions.any { it.kind == HostPlanActionKind.DENY_PLAN && it.enabled }
    val errorCode = state.errorCode?.let { boundedText(it, 48).ifBlank { null } }

    return HostPlanCardModel(
        status = status,
        title = title,
        detail = detail,
        planId = planIdDisplay,
        privacyMode = privacyMode,
        privacyBadgeText = badgeText,
        privacySemantic = privacySemantic,
        privacyInk = privacyInk,
        stages = stages,
        seats = seats,
        steps = steps,
        touchedFiles = touchedFiles,
        risks = risks,
        preservedDissent = preservedDissent,
        unresolvedCaveats = unresolvedCaveats,
        packSha256Short = packShort,
        workspaceRevShort = workspaceShort,
        ledgerSeqText = ledgerLabel,
        metadataText = metadataText,
        errorCode = errorCode,
        degradationReason = degradationReason,
        actions = actions,
        primaryActionLabel = actions.firstOrNull()?.label,
        secondaryActionLabel = actions.getOrNull(1)?.label,
        canApprove = canApprove,
        canDeny = canDeny,
        isEmpty = status == HostPlanCardStatus.EMPTY,
        isLoading = status == HostPlanCardStatus.LOADING,
        isError = status == HostPlanCardStatus.ERROR,
        isBlocked = status == HostPlanCardStatus.BLOCKED,
        isFrozen = status == HostPlanCardStatus.APPROVAL,
        dataTruncated = truncated,
    )
}

private fun buildPlanStageItems(current: PlanStage?): List<HostPlanStageItem> {
    val currentIndex = PLAN_PROGRESS_STAGES.indexOfFirst { it.first == current }
    return PLAN_PROGRESS_STAGES.mapIndexed { index, (stage, label) ->
        val state = when {
            current == null -> HostPlanStageState.PENDING
            current == PlanStage.BLOCKED ->
                if (stage == PlanStage.PRIVACY_GATE) HostPlanStageState.FAILED else HostPlanStageState.PENDING
            current == PlanStage.FAILED ->
                if (stage == PlanStage.CONVERGING) HostPlanStageState.FAILED else HostPlanStageState.PENDING
            currentIndex < 0 -> HostPlanStageState.PENDING
            index < currentIndex -> HostPlanStageState.DONE
            index == currentIndex -> HostPlanStageState.CURRENT
            else -> HostPlanStageState.PENDING
        }
        HostPlanStageItem(stage = stage, label = label, state = state)
    }
}

private fun planText(raw: String?, maxChars: Int): String =
    AbelWorkTunnelCopy.sanitizeDisplayText(redactFeedbackText(raw.orEmpty()), maxChars)

private fun planMetadataPrefix(raw: String?, maxChars: Int): String {
    val cleaned = raw.orEmpty().filterNot { it.isISOControl() || it.isWhitespace() }
    return if (cleaned.isEmpty()) AbelHostPlanCardCopy.EMPTY_VALUE else cleaned.take(maxChars)
}

private fun planSeatStatusLabel(status: PlanSeatStatus): String = when (status) {
    PlanSeatStatus.PENDING -> "待命"
    PlanSeatStatus.RUNNING -> "进行中"
    PlanSeatStatus.DONE -> "完成"
    PlanSeatStatus.TIMED_OUT -> "超时"
    PlanSeatStatus.PRUNED -> "已裁剪"
}

private fun formatPlanElapsed(elapsedMs: Long): String {
    val safe = elapsedMs.coerceAtLeast(0L)
    return if (safe >= 1_000L) {
        String.format(Locale.ROOT, "%.1fs", safe / 1_000.0)
    } else {
        "$safe ms"
    }
}

/** Main-thread callbacks owned by the host Activity; the card never talks to network or storage. */
internal interface AbelHostPlanCardHost {
    fun onStartPlan()
    fun onCancelPlan()
    fun onApprovePlan(artifact: FrozenPlanArtifact)
    fun onDenyPlan(artifact: FrozenPlanArtifact)
    fun onRetryWithLocalModel()
    fun onStartCleanSession()
    fun onRetryPlan()
    fun onDismissPlan()
}

/**
 * Warm eye-care plan progress and frozen-plan approval card. It renders exclusively from palette
 * tokens (opaque matte surfaces), keeps at most two container layers, uses tabular numerals for
 * timings and hashes, and enforces 48dp touch targets on every action.
 */
internal class AbelHostPlanCardView(
    context: Context,
    palette: MarsPalette,
    private val host: AbelHostPlanCardHost,
) : LinearLayout(context) {
    private var palette: MarsPalette = palette
    private var currentState: HostPlanProgressUiState? = null
    private var currentModel: HostPlanCardModel? = null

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
        currentModel?.let { renderModel(it) }
    }

    fun render(state: HostPlanProgressUiState?) {
        if (state == null) {
            currentState = null
            currentModel = null
            visibility = View.GONE
            removeAllViews()
            return
        }
        currentState = state
        val model = buildHostPlanCardModel(state)
        currentModel = model
        visibility = View.VISIBLE
        renderModel(model)
    }

    fun release() {
        currentState = null
        currentModel = null
        removeAllViews()
    }

    private fun renderModel(model: HostPlanCardModel) {
        removeAllViews()
        val matte = MarsMatteSurfacePolicy.resolve(
            palette = palette,
            reducedMotion = false,
            elderCare = false,
            thirdPartyOverlay = false,
            elevated = false,
        )
        setPadding(
            dp(MarsDimens.CARD_PADDING_H_DP),
            dp(MarsDimens.CARD_PADDING_V_DP),
            dp(MarsDimens.CARD_PADDING_H_DP),
            dp(MarsDimens.CARD_PADDING_V_DP),
        )
        background = MarsLegacyPanelStyler.rounded(
            context,
            matte.surfaceColor,
            matte.borderColor,
            MarsShape.CARD_RADIUS_DP,
            matte.strokeWidthDp,
        )

        val titleColor = when (model.status) {
            HostPlanCardStatus.ERROR -> palette.inkWarning
            HostPlanCardStatus.BLOCKED -> palette.inkDanger
            else -> palette.textPrimary
        }
        addView(
            textView(
                text = model.title,
                sizeSp = MarsType.TITLE_SP,
                color = titleColor,
                bold = true,
            ),
        )
        addView(privacyBadge(model))
        addView(
            textView(
                text = model.detail,
                sizeSp = MarsType.BODY_SP,
                color = palette.textSecondary,
            ).apply {
                maxLines = 4
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(8), 0, 0)
            },
        )

        if (model.status == HostPlanCardStatus.BLOCKED) {
            addActionRow(model)
            return
        }

        if (model.stages.isNotEmpty()) {
            addView(stageProgressRow(model))
        }
        if (model.status == HostPlanCardStatus.APPROVAL || model.status == HostPlanCardStatus.LOADING) {
            addView(sectionHeader("进度与校验"))
            addView(metadataView(model))
            addSeats(model)
        }
        if (model.status == HostPlanCardStatus.APPROVAL) {
            addSection(AbelHostPlanCardCopy.SECTION_STEPS, model.steps, numeric = true)
            addSection(AbelHostPlanCardCopy.SECTION_FILES, model.touchedFiles, numeric = false)
            addSection(AbelHostPlanCardCopy.SECTION_DISSENT, model.preservedDissent, numeric = false)
            addSection(AbelHostPlanCardCopy.SECTION_CAVEATS, model.unresolvedCaveats, numeric = false)
            addSection(AbelHostPlanCardCopy.SECTION_RISKS, model.risks, numeric = false)
            model.degradationReason?.let { reason ->
                addView(
                    textView(
                        text = reason,
                        sizeSp = MarsType.CAPTION_SP,
                        color = palette.inkWarning,
                    ).apply { setPadding(0, dp(8), 0, 0) },
                )
            }
        }
        addActionRow(model)
    }

    private fun privacyBadge(model: HostPlanCardModel): TextView {
        val semantic = when (model.privacyInk) {
            HostPlanPrivacyInk.SECONDARY, HostPlanPrivacyInk.NEUTRAL -> MarsSemantic.NEUTRAL
            HostPlanPrivacyInk.WARNING -> MarsSemantic.WARNING
            HostPlanPrivacyInk.DANGER -> MarsSemantic.DANGER
        }
        val ink = when (model.privacyInk) {
            HostPlanPrivacyInk.SECONDARY -> palette.inkSecondary
            HostPlanPrivacyInk.WARNING -> palette.inkWarning
            HostPlanPrivacyInk.DANGER -> palette.inkDanger
            HostPlanPrivacyInk.NEUTRAL -> palette.textSecondary
        }
        return TextView(context).apply {
            text = model.privacyBadgeText
            textSize = MarsType.CAPTION_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setTextColor(ink)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = MarsLegacyPanelStyler.rounded(
                context,
                palette.badgeContainer(semantic),
                palette.borderSubtle,
                MarsShape.CHIP_RADIUS_DP,
            )
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
    }

    private fun stageProgressRow(model: HostPlanCardModel): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        model.stages.forEachIndexed { index, stage ->
            val color = when (stage.state) {
                HostPlanStageState.DONE -> palette.inkSuccess
                HostPlanStageState.CURRENT -> palette.inkPrimary
                HostPlanStageState.FAILED -> palette.inkDanger
                HostPlanStageState.PENDING -> palette.textHint
            }
            val stageView = textView(
                text = stage.label,
                sizeSp = MarsType.BADGE_SP,
                color = color,
                bold = stage.state == HostPlanStageState.CURRENT || stage.state == HostPlanStageState.FAILED,
            ).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                fontFeatureSettings = MarsType.TABULAR_NUMS
            }
            row.addView(
                stageView,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = dp(2)
                },
            )
        }
        return row
    }

    private fun metadataView(model: HostPlanCardModel): TextView =
        textView(
            text = model.metadataText,
            sizeSp = MarsType.CAPTION_SP,
            color = palette.textSecondary,
        ).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(0, dp(4), 0, dp(6))
        }

    private fun addSeats(model: HostPlanCardModel) {
        if (model.seats.isEmpty()) {
            addView(
                textView(
                    text = AbelHostPlanCardCopy.NO_SEATS,
                    sizeSp = MarsType.CAPTION_SP,
                    color = palette.textHint,
                ),
            )
            return
        }
        model.seats.forEach { seat ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, 0)
            }
            val name = textView(
                text = "${seat.role} · ${seat.modelId}",
                sizeSp = MarsType.CAPTION_SP,
                color = palette.textPrimary,
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            row.addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val status = textView(
                text = "${seat.statusLabel} ${seat.elapsedText}",
                sizeSp = MarsType.CAPTION_SP,
                color = palette.textSecondary,
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                fontFeatureSettings = MarsType.TABULAR_NUMS
                gravity = Gravity.END
            }
            row.addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(row)
        }
    }

    private fun addSection(title: String, items: List<String>, numeric: Boolean) {
        if (items.isEmpty()) return
        addView(sectionHeader(title))
        items.forEach { item ->
            addView(
                textView(
                    text = "• $item",
                    sizeSp = MarsType.TABLE_SP,
                    color = palette.textPrimary,
                ).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                    if (numeric) fontFeatureSettings = MarsType.TABULAR_NUMS
                },
            )
        }
    }

    private fun sectionHeader(text: String): TextView =
        textView(
            text = text,
            sizeSp = MarsType.CAPTION_SP,
            color = palette.textHint,
            bold = true,
        ).apply {
            setPadding(0, dp(10), 0, dp(2))
        }

    private fun addActionRow(model: HostPlanCardModel) {
        if (model.actions.isEmpty()) return
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        model.actions.take(2).forEachIndexed { index, action ->
            val tone = when (action.kind) {
                HostPlanActionKind.DENY_PLAN -> ButtonTone.DANGER
                HostPlanActionKind.APPROVE_PLAN,
                HostPlanActionKind.RETRY_WITH_LOCAL_MODEL,
                HostPlanActionKind.RETRY_PLAN,
                HostPlanActionKind.START_PLAN,
                -> ButtonTone.PRIMARY
                HostPlanActionKind.START_CLEAN_SESSION,
                HostPlanActionKind.CANCEL_PLAN,
                HostPlanActionKind.DISMISS,
                -> ButtonTone.SECONDARY
            }
            val button = buildActionButton(
                text = action.label,
                tone = tone,
                enabled = action.enabled,
            ) { dispatchPlanAction(action.kind) }
            row.addView(
                button,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, if (index == 0) 1.35f else 1f).apply {
                    if (index > 0) marginStart = dp(8)
                },
            )
        }
        addView(row)
    }

    private fun dispatchPlanAction(kind: HostPlanActionKind) {
        when (kind) {
            HostPlanActionKind.START_PLAN -> host.onStartPlan()
            HostPlanActionKind.CANCEL_PLAN -> host.onCancelPlan()
            HostPlanActionKind.APPROVE_PLAN -> currentState?.frozenArtifact?.let { host.onApprovePlan(it) }
            HostPlanActionKind.DENY_PLAN -> currentState?.frozenArtifact?.let { host.onDenyPlan(it) }
            HostPlanActionKind.RETRY_WITH_LOCAL_MODEL -> host.onRetryWithLocalModel()
            HostPlanActionKind.START_CLEAN_SESSION -> host.onStartCleanSession()
            HostPlanActionKind.RETRY_PLAN -> host.onRetryPlan()
            HostPlanActionKind.DISMISS -> host.onDismissPlan()
        }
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
            textSize = MarsType.BODY_SP
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            minimumWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setTextColor(ink)
            isEnabled = enabled
            isClickable = enabled
            isFocusable = enabled
            background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsLegacyPanelStyler.rounded(context, fill, stroke, MarsShape.CHIP_RADIUS_DP),
            )
            if (enabled) setOnClickListener { onClick() } else setOnClickListener(null)
        }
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
}
