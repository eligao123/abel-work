package org.mobileagent.v2.app.ui.timeline

import java.util.Locale

/**
 * Pure model for the horizontally scrollable WEB_RESEARCH comparison table.
 * Prices are integer cents to avoid floating-point drift; all money columns render with tabular numerals.
 */
data class PriceOffer(val channel: String, val priceCents: Long?)

data class PriceRow(val model: String, val offers: List<PriceOffer>)

data class PriceTableInput(
    val channels: List<String>,
    val rows: List<PriceRow>,
    val sourceCount: Int,
    val gate1BlockedSources: Int,
    val notes: List<String> = emptyList(),
)

data class PriceCell(val text: String, val isLowestInRow: Boolean, val isGlobalLowest: Boolean, val missing: Boolean)

data class PriceTableRowView(val model: String, val cells: List<PriceCell>, val spreadText: String, val zebra: Boolean)

data class PriceTableViewModel(
    val header: List<String>,
    val rows: List<PriceTableRowView>,
    val footer: String,
    /** Gate 1 polluted sources were excluded → footer should use the warning ink. */
    val footerWarning: Boolean,
)

object PriceTableFormatter {
    const val SPREAD_HEADER = "到手差价"
    const val MODEL_HEADER = "型号"
    const val MISSING = "—"
    const val MAX_CHANNELS = 6
    const val MAX_ROWS = 20

    fun format(input: PriceTableInput, developerMode: Boolean = false, locale: Locale = Locale.CHINA): PriceTableViewModel {
        val channels = input.channels.take(MAX_CHANNELS)
        val rows = input.rows.take(MAX_ROWS)
        val globalLowest = rows.flatMap { row -> row.offers.filter { it.channel in channels }.mapNotNull { it.priceCents } }
            .filter { it >= 0 }
            .minOrNull()
        val rendered = rows.mapIndexed { index, row ->
            val byChannel = row.offers.filter { it.priceCents != null && it.priceCents >= 0 }.associateBy { it.channel }
            val present = channels.mapNotNull { byChannel[it]?.priceCents }
            val rowLowest = present.minOrNull()
            val cells = channels.map { channel ->
                val price = byChannel[channel]?.priceCents
                if (price == null) {
                    PriceCell(MISSING, isLowestInRow = false, isGlobalLowest = false, missing = true)
                } else {
                    PriceCell(
                        text = yuan(price),
                        // Highlight only when there is something to compare against.
                        isLowestInRow = present.size > 1 && price == rowLowest,
                        isGlobalLowest = price == globalLowest,
                        missing = false,
                    )
                }
            }
            val spread = if (present.size > 1) yuan(present.max() - present.min()) else MISSING
            PriceTableRowView(row.model, cells, spread, zebra = index % 2 == 1)
        }
        val blocked = input.gate1BlockedSources.coerceAtLeast(0)
        val footer = buildString {
            append("来源 ").append(input.sourceCount.coerceAtLeast(0)).append(" 个")
            if (blocked > 0) {
                append(" · ").append(HumanReadableCopyMapper.formatWebResearchNote("Gate 1 已拦截污染源 $blocked 个", developerMode))
            }
            if (globalLowest == null) {
                val notes = input.notes.map { HumanReadableCopyMapper.formatWebResearchNote(it, developerMode, locale) }
                for (note in notes.distinct()) append('\n').append(note)
            }
        }
        return PriceTableViewModel(
            header = listOf(MODEL_HEADER) + channels + SPREAD_HEADER,
            rows = rendered,
            footer = footer,
            footerWarning = blocked > 0,
        )
    }

    /** `¥1,299.00` with fixed two decimals so tabular numerals line up on the decimal point. */
    fun yuan(cents: Long): String {
        val negative = cents < 0
        val abs = if (negative) -cents else cents
        val integer = abs / 100
        val fraction = abs % 100
        val grouped = integer.toString().reversed().chunked(3).joinToString(",").reversed()
        return (if (negative) "-¥" else "¥") + grouped + "." + fraction.toString().padStart(2, '0')
    }
}
