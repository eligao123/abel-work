package org.mobileagent.v2.app.ui.timeline

import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.chat.SoulDiffProposal
import org.mobileagent.v2.app.chat.VoiceCallRecord
import org.mobileagent.v2.app.research.PriceComparisonTable
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Pure-Kotlin bridge mapping Track B1 persistence models ([ChatMessage], [PriceComparisonTable],
 * [SoulDiffProposal], [VoiceCallRecord]) into Mars UI timeline card specs and view models.
 */
data class VoiceSummaryBinding(
    val durationSeconds: Int,
    val summary: String,
    val engineId: String,
    val endReason: String,
)

data class SoulDiffBinding(
    val baseVersion: Long,
    val previousRule: String?,
    val proposedRule: String,
)

object MarsChatTimelineAdapter {
    private val PRICE_REGEX = Regex("""(\d[\d,]*(?:\.\d{1,2})?)""")

    fun cardKindFor(message: ChatMessage): TimelineCardKind = when (message.kind) {
        ChatMessageKind.TEXT, ChatMessageKind.VOICE_TRANSCRIPT ->
            if (message.role == ChatRole.USER) TimelineCardKind.USER_BUBBLE else TimelineCardKind.AGENT_BUBBLE
        ChatMessageKind.VOICE_CALL_SUMMARY -> TimelineCardKind.VOICE_CALL_SUMMARY
        ChatMessageKind.TASK_CARD, ChatMessageKind.WEB_RESEARCH_PROGRESS -> TimelineCardKind.TASK_CARD
        ChatMessageKind.L2_APPROVAL_CARD -> TimelineCardKind.L2_APPROVAL_CARD
        ChatMessageKind.PRICE_TABLE_CARD -> TimelineCardKind.PRICE_TABLE_CARD
        ChatMessageKind.WEB_RESEARCH_REPORT -> TimelineCardKind.WEB_RESEARCH_REPORT
        ChatMessageKind.STEERING_NOTE -> TimelineCardKind.STEERING_NOTE_CHIP
        ChatMessageKind.SOUL_DIFF_CARD -> TimelineCardKind.SOUL_DIFF_CARD
        ChatMessageKind.REMOTE_COMMAND_CONFIRMATION_CARD -> TimelineCardKind.REMOTE_COMMAND_CONFIRMATION_CARD
        ChatMessageKind.WORKSTATION_PLAN_CARD -> TimelineCardKind.WORKSTATION_PLAN_CARD
        ChatMessageKind.WORKSTATION_DELIVERY_CARD -> TimelineCardKind.WORKSTATION_DELIVERY_CARD
        ChatMessageKind.VIDEO_DELIVERY_CARD -> TimelineCardKind.VIDEO_DELIVERY_CARD
    }

    fun visualSpecFor(message: ChatMessage): CardVisualSpec =
        MarsTimelineCardSpec.forKind(cardKindFor(message))

    /**
     * Converts Track B1's [PriceComparisonTable] (`columns` = `[型号, 渠道1, 渠道2, ...]`) into a
     * tabular-numeral [PriceTableViewModel] with exact integer cents, lowest-price highlights, and spread.
     */
    fun toPriceTableViewModel(
        table: PriceComparisonTable, developerMode: Boolean = false, locale: Locale = Locale.CHINA,
    ): PriceTableViewModel {
        val channels = if (table.columns.size > 1) table.columns.drop(1) else emptyList()
        val rows = table.rows.map { rawRow ->
            val modelName = rawRow.firstOrNull()?.takeIf { it.isNotBlank() } ?: PriceTableFormatter.MISSING
            val offers = channels.mapIndexed { idx, channel ->
                val rawCell = rawRow.getOrNull(idx + 1)
                PriceOffer(channel = channel, priceCents = parseYuanToCents(rawCell))
            }
            PriceRow(model = modelName, offers = offers)
        }
        return PriceTableFormatter.format(
            PriceTableInput(
                channels = channels,
                rows = rows,
                sourceCount = table.sources.size,
                gate1BlockedSources = table.taintedSourcesBlocked,
                notes = table.notes,
            ),
            developerMode = developerMode, locale = locale,
        )
    }

    /** Parses strings such as `"¥3,988.00"`, `"3988"`, `"￥1299.5"` into integer cents, or `null` if unavailable. */
    fun parseYuanToCents(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val match = PRICE_REGEX.find(raw) ?: return null
        val cleaned = match.groupValues[1].replace(",", "")
        val yuan = cleaned.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        return (yuan * 100.0).roundToLong()
    }

    fun toVoiceSummaryBinding(record: VoiceCallRecord): VoiceSummaryBinding {
        val elapsedMs = (record.endedAtMs - record.startedAtMs).coerceAtLeast(0L)
        return VoiceSummaryBinding(
            durationSeconds = record.durationSeconds ?: (elapsedMs / 1_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            summary = record.sanitizedSummary,
            engineId = record.engineId,
            endReason = record.endReason,
        )
    }

    fun toSoulDiffBinding(proposal: SoulDiffProposal): SoulDiffBinding = SoulDiffBinding(
        baseVersion = proposal.baseVersion,
        previousRule = proposal.removals.takeIf { it.isNotEmpty() }?.joinToString("；"),
        proposedRule = proposal.additions.joinToString("；").ifBlank { "（无新增规则）" },
    )
}
