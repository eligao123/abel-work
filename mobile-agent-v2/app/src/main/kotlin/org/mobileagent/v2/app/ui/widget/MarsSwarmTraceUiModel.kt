package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.swarm.SubAgentStatus
import org.mobileagent.v2.app.swarm.SwarmEffortPolicy
import org.mobileagent.v2.app.swarm.SwarmLiveProgress
import org.mobileagent.v2.app.swarm.SwarmLiveRoleStatus
import org.mobileagent.v2.app.swarm.SwarmRunSummary
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfaceSpec
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.variant.VariantSecretGuard
import java.util.Locale

/** Pure-JVM row model for one sub-agent inside the collapsible swarm trajectory card. */
data class SwarmTraceRoleUiRow(
    val displayRole: String,
    val tierLabel: String,
    val reasoningEffortText: String,
    val statusLabel: String,
    val semantic: MarsSemantic,
    val durationText: String,
)

/** Pure-JVM display model for [MarsSwarmTraceCardView], enforcing secret redaction and tabular timing text. */
data class SwarmTraceCardUiState(
    val collapsedSummary: String,
    val goalSubtitle: String,
    val metaLine: String,
    val toggleHintCollapsed: String,
    val toggleHintExpanded: String,
    val headerSemantic: MarsSemantic,
    val degradedNotice: String?,
    val roleRows: List<SwarmTraceRoleUiRow>,
    val contentDescription: String,
)

data class SwarmTraceColors(
    val containerFill: Int,
    val containerBorder: Int,
    val titleText: Int,
    val secondaryText: Int,
    val statusBarColor: Int,
    val badgeFill: Int,
    val badgeBorder: Int,
    val badgeText: Int,
)

object MarsSwarmTraceUiFormatter {
    private const val MIN_TEXT_CONTRAST = 4.5
    private val URL_REGEX = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)

    fun format(summary: SwarmRunSummary?): SwarmTraceCardUiState? {
        if (summary == null || !summary.usedSwarm || summary.roles.isEmpty()) return null

        val duration = formatDuration(summary.totalLatencyMs)
        val prefix = if (summary.degraded) "多角色协作（部分降级）" else "多角色协作"
        val collapsedSummary = "$prefix · ${summary.roles.size} 个角色 · $duration"

        val goalSubtitle = sanitize(summary.goalSummary, 60)
        val metaParts = buildList {
            if (summary.waveCount > 0) add("${summary.waveCount} 波次")
            if (summary.leaseSwitches > 0) add("容灾切换 ${summary.leaseSwitches} 次")
        }
        val metaLine = metaParts.joinToString(" · ")
        val degradedNotice = summary.degradedReason?.let { sanitize(it, 60) }?.takeIf { summary.degraded && it.isNotBlank() }

        val headerSemantic = when {
            summary.roles.all { it.status == SubAgentStatus.FAILED || it.status == SubAgentStatus.CANCELLED } ->
                MarsSemantic.DANGER
            summary.degraded || summary.roles.any { it.status != SubAgentStatus.SUCCEEDED } ->
                MarsSemantic.WARNING
            else -> MarsSemantic.ACCENT
        }

        val roleRows = summary.roles.map { trace ->
            val semantic = when (trace.status) {
                SubAgentStatus.SUCCEEDED -> MarsSemantic.SUCCESS
                SubAgentStatus.FAILED -> MarsSemantic.DANGER
                SubAgentStatus.SKIPPED_UPSTREAM_FAILED -> MarsSemantic.WARNING
                SubAgentStatus.CANCELLED -> MarsSemantic.NEUTRAL
            }
            SwarmTraceRoleUiRow(
                displayRole = sanitize(trace.displayRole, 24).ifEmpty { "子角色" },
                tierLabel = sanitize(trace.tierLabel, 12).ifEmpty { "均衡" },
                reasoningEffortText = "推理: ${SwarmEffortPolicy.shortLabelZh(trace.effectiveReasoningEffort)}" + alias(trace.effectiveWorkerAlias),
                statusLabel = trace.status.labelZh,
                semantic = semantic,
                durationText = formatDuration(trace.elapsedMs),
            )
        }

        val cd = buildString {
            append(collapsedSummary)
            if (goalSubtitle.isNotEmpty()) append("，目标：").append(goalSubtitle)
            append("，点击展开或收起各角色详情")
        }

        return SwarmTraceCardUiState(
            collapsedSummary = collapsedSummary,
            goalSubtitle = goalSubtitle,
            metaLine = metaLine,
            toggleHintCollapsed = "展开",
            toggleHintExpanded = "收起",
            headerSemantic = headerSemantic,
            degradedNotice = degradedNotice,
            roleRows = roleRows,
            contentDescription = cd,
        )
    }

    /** Formats an in-flight [SwarmLiveProgress] snapshot into the shared card UI state. */
    fun formatLiveProgress(progress: SwarmLiveProgress): SwarmTraceCardUiState {
        val duration = formatDuration(progress.elapsedMs)
        val attachTag = if (progress.hasAttachmentContext) "（含附件）" else ""
        val collapsedSummary = "多角色协作中$attachTag · ${progress.completedRoles}/${progress.totalRoles} 完成 · $duration"
        val goalSubtitle = sanitize(progress.goalSummary, 60)
        val metaLine = if (progress.totalWaves > 0) "第 ${progress.waveIndex}/${progress.totalWaves} 波次" else ""
        val rows = progress.roles.map { role ->
            val semantic = when (role.status) {
                SwarmLiveRoleStatus.SUCCEEDED -> MarsSemantic.SUCCESS
                SwarmLiveRoleStatus.FAILED -> MarsSemantic.DANGER
                SwarmLiveRoleStatus.RUNNING -> MarsSemantic.ACCENT
                SwarmLiveRoleStatus.SKIPPED -> MarsSemantic.WARNING
                SwarmLiveRoleStatus.QUEUED,
                SwarmLiveRoleStatus.CANCELLED,
                -> MarsSemantic.NEUTRAL
            }
            SwarmTraceRoleUiRow(
                displayRole = sanitize(role.displayRole, 24).ifEmpty { "子角色" },
                tierLabel = sanitize(role.tierLabel, 12).ifEmpty { "均衡" },
                reasoningEffortText = "推理: ${SwarmEffortPolicy.shortLabelZh(role.effectiveReasoningEffort)}" + alias(role.effectiveWorkerAlias),
                statusLabel = role.status.labelZh,
                semantic = semantic,
                durationText = if (role.elapsedMs > 0L) formatDuration(role.elapsedMs) else "--",
            )
        }
        return SwarmTraceCardUiState(
            collapsedSummary = collapsedSummary,
            goalSubtitle = goalSubtitle,
            metaLine = metaLine,
            toggleHintCollapsed = "展开",
            toggleHintExpanded = "收起",
            headerSemantic = MarsSemantic.ACCENT,
            degradedNotice = if (rows.any { it.semantic == MarsSemantic.DANGER }) "部分角色未完成，正在汇总可用结果" else null,
            roleRows = rows,
            contentDescription = "$collapsedSummary，$goalSubtitle",
        )
    }

    private fun alias(value: String?): String = value?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,24}")) }
        ?.let { " · @${sanitize(it, 24)}" }.orEmpty()

    fun formatDuration(elapsedMs: Long): String {
        val safe = elapsedMs.coerceAtLeast(0L)
        return if (safe < 1_000L) {
            "${safe}ms"
        } else {
            String.format(Locale.ROOT, "%.1fs", safe / 1_000.0)
        }
    }

    fun resolveCardColors(
        palette: MarsPalette,
        matte: MarsMatteSurfaceSpec,
        semantic: MarsSemantic,
    ): SwarmTraceColors {
        val fill = matte.surfaceColor
        val badgeFill = palette.badgeContainer(semantic)
        val badgeTextCandidate = palette.ink(semantic)
        val safeBadgeText = if (MarsColorMath.contrastRatio(badgeTextCandidate, badgeFill) >= MIN_TEXT_CONTRAST) {
            badgeTextCandidate
        } else {
            palette.textPrimary
        }
        val safeTitle = if (MarsColorMath.contrastRatio(palette.textPrimary, fill) >= MIN_TEXT_CONTRAST) {
            palette.textPrimary
        } else {
            palette.textPrimary
        }
        val safeSecondary = if (MarsColorMath.contrastRatio(palette.textSecondary, fill) >= MIN_TEXT_CONTRAST) {
            palette.textSecondary
        } else {
            palette.textPrimary
        }
        return SwarmTraceColors(
            containerFill = fill,
            containerBorder = matte.borderColor,
            titleText = safeTitle,
            secondaryText = safeSecondary,
            statusBarColor = palette.accent(semantic),
            badgeFill = badgeFill,
            badgeBorder = MarsColorMath.withAlpha(palette.accent(semantic), 0x80),
            badgeText = safeBadgeText,
        )
    }

    fun resolveRoleBadgeColors(
        palette: MarsPalette,
        semantic: MarsSemantic,
    ): Triple<Int, Int, Int> {
        val fill = palette.badgeContainer(semantic)
        val border = MarsColorMath.withAlpha(palette.accent(semantic), 0x80)
        val preferred = palette.ink(semantic)
        val text = if (MarsColorMath.contrastRatio(preferred, fill) >= MIN_TEXT_CONTRAST) {
            preferred
        } else {
            palette.textPrimary
        }
        return Triple(fill, border, text)
    }

    private fun sanitize(raw: String, maxChars: Int): String =
        VariantSecretGuard.redact(raw)
            .replace(URL_REGEX, "[URL]")
            .trim()
            .take(maxChars)
}
