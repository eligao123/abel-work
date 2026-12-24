package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfaceSpec
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.app.variant.MarsVariantManifest
import org.mobileagent.v2.app.variant.PromotedVariantRecord
import org.mobileagent.v2.app.variant.ResolvedVariant
import org.mobileagent.v2.app.variant.VariantOrigin
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.app.variant.VariantUsageStats
import java.util.Locale
import kotlin.math.roundToInt

/** Visual tone for the zero-disturbance top-bar variant badge. */
enum class VariantBadgeTone {
    NEUTRAL_GENERAL,
    SPECIALIZED_SEED,
    SPECIALIZED_AD_HOC,
    SPECIALIZED_PROMOTED,
    DEGRADED_WARNING,
}

data class VariantBadgeVisualState(
    val displayText: String,
    val isSpecialized: Boolean,
    val isLocked: Boolean,
    val hasPromotionSuggestion: Boolean,
    val hasDegradedNotice: Boolean,
    val tone: VariantBadgeTone,
    val contentDescription: String,
)

data class VariantBadgeColors(
    val fill: Int,
    val border: Int,
    val text: Int,
    val dot: Int,
)

/** Pure-JVM visual policy and contrast resolver for [MarsVariantBadgeView]. */
object VariantBadgePolicy {
    private const val MIN_TEXT_CONTRAST = 4.5
    private const val TOP_BAR_SIDE_CHROME_DP = 4
    private const val CENTER_CLUSTER_CHROME_DP = 69

    fun resolveVisual(
        active: ResolvedVariant,
        locked: Boolean,
        hasPromotionSuggestion: Boolean,
    ): VariantBadgeVisualState {
        val rawBadge = VariantSecretGuard.redact(active.displayBadge).trim()
        val display = when {
            active.isGeneral -> "通用"
            active.origin == VariantOrigin.AD_HOC && !rawBadge.startsWith("专精") -> "专精·$rawBadge"
            else -> rawBadge.ifBlank { "专精" }
        }
        val hasDegraded = !active.degradedNotice.isNullOrBlank()
        val tone = when {
            hasDegraded -> VariantBadgeTone.DEGRADED_WARNING
            active.isGeneral -> VariantBadgeTone.NEUTRAL_GENERAL
            active.origin == VariantOrigin.AD_HOC -> VariantBadgeTone.SPECIALIZED_AD_HOC
            active.origin == VariantOrigin.PROMOTED -> VariantBadgeTone.SPECIALIZED_PROMOTED
            else -> VariantBadgeTone.SPECIALIZED_SEED
        }
        val lockText = if (locked) "已锁定" else "自动"
        val suggestionText = if (hasPromotionSuggestion) "，有固化建议" else ""
        val cd = "当前专精：$display，$lockText$suggestionText，点击管理变体"
        return VariantBadgeVisualState(
            displayText = display,
            isSpecialized = !active.isGeneral,
            isLocked = locked,
            hasPromotionSuggestion = hasPromotionSuggestion,
            hasDegradedNotice = hasDegraded,
            tone = tone,
            contentDescription = cd,
        )
    }

    fun resolveColors(
        palette: MarsPalette,
        state: VariantBadgeVisualState,
        matte: MarsMatteSurfaceSpec,
    ): VariantBadgeColors {
        val (fill, border, preferredText, dot) = when (state.tone) {
            VariantBadgeTone.NEUTRAL_GENERAL -> Quad(
                palette.bgSurfaceAlt,
                if (matte.strokeWidthDp >= 1.25f) matte.borderColor else MarsWorkbenchLayout.capsuleBorder(palette),
                palette.textSecondary,
                palette.textHint,
            )
            VariantBadgeTone.SPECIALIZED_SEED -> Quad(
                palette.badgeContainer(MarsSemantic.ACCENT),
                MarsColorMath.withAlpha(palette.accentPrimary, 0x80),
                palette.inkPrimary,
                palette.accentPrimary,
            )
            VariantBadgeTone.SPECIALIZED_AD_HOC -> Quad(
                MarsColorMath.compositeOver(
                    MarsColorMath.withAlpha(palette.accentSecondary, MarsPalette.BADGE_TINT_ALPHA),
                    palette.bgSurface,
                ),
                MarsColorMath.withAlpha(palette.accentSecondary, 0x80),
                palette.inkSecondary,
                palette.accentSecondary,
            )
            VariantBadgeTone.SPECIALIZED_PROMOTED -> Quad(
                palette.badgeContainer(MarsSemantic.SUCCESS),
                MarsColorMath.withAlpha(palette.accentSuccess, 0x80),
                palette.inkSuccess,
                palette.accentSuccess,
            )
            VariantBadgeTone.DEGRADED_WARNING -> Quad(
                palette.badgeContainer(MarsSemantic.WARNING),
                MarsColorMath.withAlpha(palette.accentWarning, 0x80),
                palette.inkWarning,
                palette.accentWarning,
            )
        }
        val safeText = if (MarsColorMath.contrastRatio(preferredText, fill) >= MIN_TEXT_CONTRAST) {
            preferredText
        } else {
            palette.textPrimary
        }
        return VariantBadgeColors(
            fill = fill,
            border = border,
            text = safeText,
            dot = dot,
        )
    }

    /**
     * Computes non-overlapping max label widths (dp) for the centered status label and variant badge
     * across narrow (320dp), standard (360-480dp), tablet (840dp), and elder-care layouts.
     */
    fun maxLabelWidthsDp(windowWidthDp: Int, elderCare: Boolean): Pair<Int, Int> {
        val touchDp = MarsWorkbenchLayout.touchHeightDp(elderCare)
        val marginDp = MarsWorkbenchLayout.statusCapsuleMargin(touchDp, MarsWorkbenchLayout.TOP_BAR_GAP_DP)
        val centerAvailable = (windowWidthDp - 2 * (TOP_BAR_SIDE_CHROME_DP + marginDp)).coerceAtLeast(120)
        val textBudget = (centerAvailable - CENTER_CLUSTER_CHROME_DP).coerceAtLeast(80)
        val statusMax = (textBudget * 0.56f).roundToInt().coerceIn(52, 188)
        val badgeMax = (textBudget - statusMax).coerceIn(44, 136)
        return statusMax to badgeMax
    }

    private data class Quad(val a: Int, val b: Int, val c: Int, val d: Int)
}

/** Pure-JVM formatting helpers for [MarsVariantControlSheetView], enforcing secret redaction. */
object VariantSheetFormatter {
    private fun toolLabel(id: String): String = when (id) {
        VariantToolPolicy.TOOL_SEARCH_KNOWLEDGE_BASE -> "知识库检索"
        VariantToolPolicy.TOOL_READ_WORKSPACE_DOCUMENT -> "工作区只读"
        VariantToolPolicy.TOOL_LIST_GUI_PLAYBOOKS -> "示教列表"
        VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES -> "比价"
        VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN -> "读屏"
        VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE -> "记录语言笔记"
        VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND -> "受审电脑命令"
        VariantToolPolicy.TOOL_MEMORY_SEARCH -> "记忆搜索"
        VariantToolPolicy.TOOL_HOST_RAG_SEARCH -> "宿主机知识检索"
        VariantToolPolicy.TOOL_ACTIVATE_SPECIALIST -> "专精调度"
        VariantToolPolicy.TOOL_DISCOVER_TOOLS -> "工具发现"
        VariantToolPolicy.TOOL_RECALL_MEMORY -> "记忆召回"
        VariantToolPolicy.TOOL_UPSERT_WORKSTREAM -> "任务流更新"
        VariantToolPolicy.TOOL_RECORD_TACTICAL_LESSON -> "经验记录"
        else -> "其他受限工具"
    }

    fun formatOrigin(origin: VariantOrigin): String = origin.labelZh

    fun formatTools(effectiveTools: Set<String>, prunedTools: Set<String>): String {
        val activeText = if (effectiveTools.isEmpty()) {
            "无（纯对话只读）"
        } else {
            effectiveTools.sorted().map(::toolLabel).distinct().joinToString("、")
        }
        return if (prunedTools.isEmpty()) {
            activeText
        } else {
            val prunedText = prunedTools.sorted().map(::toolLabel).distinct().joinToString("、")
            "$activeText（已裁剪：$prunedText）"
        }
    }

    fun formatStats(stats: VariantUsageStats?): String {
        if (stats == null || stats.triggerCount <= 0) {
            return "触发 0 次 · 尚无运行统计"
        }
        val errPct = (stats.errorOrCorrectionRate * 100.0).roundToInt().coerceIn(0, 100)
        return String.format(
            Locale.ROOT,
            "触发 %d 次 · 正常 %d · 异常/纠偏 %d (%d%%)",
            stats.triggerCount,
            stats.cleanCompletionCount,
            stats.errorOrCorrectionCount,
            errPct,
        )
    }

    fun formatPromotedMeta(record: PromotedVariantRecord): String {
        val tools = if (record.manifest.allowedTools.isEmpty()) {
            "纯对话"
        } else {
            "${record.manifest.allowedTools.size} 项只读/受审工具"
        }
        return "v${record.version} · ${record.manifest.modelSlot.labelZh} · $tools · ${record.manifest.memoryNamespace}"
    }

    fun formatSummaryLine(manifest: MarsVariantManifest): String =
        VariantSecretGuard.redact("${manifest.displayBadge} (${manifest.variantId})")

    fun sanitizeCopy(raw: String): String = VariantSecretGuard.redact(raw).trim()
}
